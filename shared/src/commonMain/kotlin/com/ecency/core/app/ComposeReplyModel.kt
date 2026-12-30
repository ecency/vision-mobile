package com.ecency.core.app

import com.ecency.core.api.broadcast.CommentDraft
import com.ecency.core.api.broadcast.Comments
import com.ecency.core.api.broadcast.OperationJson
import com.ecency.core.l10n.L
import kotlinx.serialization.json.JsonArray
import com.ecency.core.api.broadcast.PayoutType
import com.ecency.core.api.model.Post
import com.ecency.core.api.model.PostKey
import com.ecency.core.api.model.PostMetadata
import com.ecency.core.hive.ChainTime
import com.ecency.core.hive.CommentOptions
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException

data class ReplyState(
    val text: String = "",
    val isSending: Boolean = false,
    val error: AppError? = null,
    /** Permlink of the draft being sent; kept across failed attempts. */
    val draftPermlink: String? = null,
    /** Set after a successful send (the text is cleared then). */
    val sent: PostKey? = null,
    /**
     * An earlier attempt already posted this reply and the text changed since: the UI asks "Update it, or post
     * this as a new reply?" and answers with [ComposeReplyModel.resolveConflict].
     */
    val conflict: Boolean = false,
    /**
     * RN POSTING_AUTHORITY_PROMPT after an `unauthorized_client` publish error: the UI shows "Enable Faster
     * Posting" and answers with [ComposeReplyModel.answerAuthorityPrompt].
     */
    val authorityPrompt: Boolean = false,
    /** RN quick reply's one image ([ComposeReplyModel.attach]), sent after the text as ` ![](url)`. */
    val imageUrl: String? = null,
    /** The image is being picked or uploaded: Reply waits for it. */
    val isAttaching: Boolean = false,
    /** RN "Image in clipboard · Paste image" chip. */
    val clipboardChip: Boolean = false,
    /** Bumped when the model replaced the text (dictation, AI assist, expand): the text field takes it. */
    val prefillSeq: Int = 0,
    /** The device refused to keep the text: it is only in memory, and the sheet says so (the editor's `localSaveFailed`). */
    val notKept: Boolean = false,
    /** The picture [error] is about, when it may still get through ([ComposeReplyModel.retryImage]). */
    internal val unsentImage: PickedImage? = null,
) {
    /** The error offers "Try again" for the picture, not for the reply. */
    val canRetryImage: Boolean get() = error != null && unsentImage != null

    /** As [TipState.unsent]. */
    val unsent: Boolean get() = text.isNotBlank() || imageUrl != null || isAttaching || isSending || unsentImage != null

    /** All of it is there again the next time this reply is opened: a screen the user chose at a question of the app may close the composer. */
    val isKept: Boolean get() = !notKept && !isAttaching && !isSending && unsentImage == null

    /** RN: an image alone is a reply too (its body is the image line). */
    val canSend: Boolean get() = (text.isNotBlank() || imageUrl != null) && !isSending && !isAttaching
}

/**
 * Reply composer for [parent]. The first [send] fixes the reply's permlink and remembers a hash of what was
 * sent ([PendingPublish], also in the local draft). A retry asks the chain first ([PendingCheck]): the reply is
 * there and the text is the same, it counts as sent; it is there and the text changed, the user chooses between
 * updating it and posting a new reply (never a silent edit); it is not there, the same permlink goes out again
 * (the same signed transaction while the text is unchanged, so Hive dedupes it).
 *
 * The draft lives in the same local slot, in the same format, as the editor's reply mode ([LocalDrafts.reply]):
 * either surface continues what the other wrote, pending publish included.
 *
 * Owned by [AppEnvironment] (one per parent, see [AppEnvironment.replyModel]), not by a screen: a send
 * keeps running when the post screen goes away, the draft is there again when the user comes back,
 * and the result still reaches every open discussion through [AppEvent.CommentPosted]. [close] is
 * therefore a no-op; the environment drops drafts on a session change.
 */
class ComposeReplyModel internal constructor(
    private val env: AppEnvironment,
    val root: PostKey,
    val parent: Post,
    private val payout: PayoutType = PayoutType.DEFAULT,
) : StateModel<ReplyState>(ReplyState(), env.dispatchers), AiTextTarget {

    private var pending: PendingPublish? = null

    /** Sends started (main thread): a reload that read the draft before one ran does not apply its older record. */
    private var sends = 0
    private var conflictChoice: Boolean? = null

    // ---- RN quick reply's toolbar: dictation and AI assist (the editor's models), image and clipboard (the wave composer's upload) ----

    override val aiOwner: String? get() = owner

    /** The editor's reply mode pays in the same scope: both write the same reply. */
    override val paidScope: String get() = slot

    override val aiText: String get() = current.text

    /** RN quick reply: `supportedActions: ['improve', 'check_grammar', 'summarize']`, as the wave composer. */
    override val aiActions: List<String> get() = WaveComposeModel.AI_ACTIONS

    private fun acceptsAiWrite(): Boolean = owner != null && env.session.current.username == owner && !current.isSending

    /** RN onApply: the output replaces the text. A Recap is copy only (#3599). */
    override fun applyAiResult(action: String, text: String, tags: List<String>): Boolean {
        if (action !in aiActions || action == AiAssistModel.RECAP_ACTION || !acceptsAiWrite()) return false
        setText(text)
        setState { it.copy(prefillSeq = it.prefillSeq + 1) }
        return true
    }

    /** RN _handleDictationResult: the transcript after one space unless the text is empty or ends in whitespace. */
    override fun insertDictation(text: String): Boolean {
        if (text.isEmpty() || !acceptsAiWrite()) return false
        val now = current.text
        val sep = if (now.isEmpty() || com.ecency.core.render.js.Js.isSpace(now.last())) "" else " "
        setText(now + sep + text)
        setState { it.copy(prefillSeq = it.prefillSeq + 1) }
        return true
    }

    private var clipboardDismissed = false

    /** The platform's clipboard check (on open and whenever the app comes back to the front). */
    fun setClipboardHasImage(has: Boolean) {
        if (clipboardDismissed) return
        setState { if (it.clipboardChip == has) it else it.copy(clipboardChip = has) }
    }

    /** The chip's close button. */
    fun dismissClipboardChip() {
        clipboardDismissed = true
        setState { it.copy(clipboardChip = false) }
    }

    /** RN _handlePasteImageBtn: the chip goes for good and the clipboard's image is attached like a picked one. */
    fun pasteClipboardImage() {
        dismissClipboardChip()
        attach(WaveImageSource.CLIPBOARD)
    }

    /**
     * A tile of the composer's image sheet, the editor's uploads sheet ([MediaSourceMenus.editorUploads]): paste is
     * the chip's paste, the others the reply's one image attach.
     */
    fun attachFrom(source: MediaSource) {
        val mapped = WaveImageSource.of(source) ?: return
        if (mapped == WaveImageSource.CLIPBOARD) pasteClipboardImage() else attach(mapped)
    }

    /**
     * RN's image button (UploadsGalleryModal, `allowMultiple={false}`): pick, upload for [owner] through the app's
     * image upload (the wave composer's [WaveImageAttacher]), attach one image; a second one replaces it, as RN.
     * Saved with the draft, apart from the text, as RN's reply cache kept it.
     */
    fun attach(source: WaveImageSource) = attaching { user, attacher, keep ->
        attacher.attach(user, source) { image ->
            env.keptPhotos.mark(image)
            keep(image)
        }
    }

    /** A picture picked or taken for this reply whose picker's composer is gone ([WavePickerOffer.chosen]): attached all the same. */
    fun attachArrived(source: WaveImageSource, prepare: suspend () -> PickedImage?) = attaching { user, _, keep ->
        ArrivedImage(env, prepare).attach(user, source) { image ->
            env.keptPhotos.mark(image)
            keep(image)
        }
    }

    /** The photo behind [ReplyState.imageUrl], until its address is kept with the draft ([KeptPhotos]); never one that is still on its way. */
    private var attachedPhoto: String? = null

    private fun giveUpPhoto(id: String?) {
        env.keptPhotos.dropLater(owner ?: return, listOfNotNull(id))
    }

    /** The attached photo's address is kept, or its user took it off: the photo may go. */
    private fun letGo() {
        giveUpPhoto(attachedPhoto)
        attachedPhoto = null
    }

    /** The message was read; a picture it was about is given up, and another one that waits is offered. */
    fun clearError() {
        giveUpPhoto(current.unsentImage?.kept)
        setState { it.copy(error = null, unsentImage = null) }
        scope.launch { offerKept() }
    }

    /** "Try again" on a picture that did not get through (RN had none: one taken in the app was gone). */
    fun retryImage() {
        val image = current.unsentImage ?: return
        attaching { user, _, keep ->
            keep(image)
            ImageUploads.uploadOrKeep(env, user, image)
        }
    }

    private fun attaching(upload: suspend (user: String, attacher: WaveImageAttacher, keep: suspend (PickedImage) -> Unit) -> String?) {
        val s = current
        if (s.isAttaching || s.isSending) return
        val user = owner
        if (user == null || env.session.current.username != user) {
            setState { it.copy(error = AppError(ErrorKind.AUTH, if (user == null) L.native.composeReply.pleaseSignInFirst else ACCOUNT_CHANGED, false)) }
            return
        }
        val attacher = env.waves.attacher
        if (attacher == null) {
            setState { it.copy(error = AppError(ErrorKind.INVALID_INPUT, WaveComposeModel.NO_UPLOAD, false)) }
            return
        }
        setState { it.copy(isAttaching = true, error = null, unsentImage = null) }
        scope.launch {
            // the photo on its way: the attached one stays that until this one is there
            var photo: String? = null
            try {
                val url = upload(user, attacher) { image ->
                    photo = image.kept
                    env.keptPhotos.keep(user, image) { slot }
                }
                if (url != null) {
                    letGo()
                    attachedPhoto = photo
                    setState { it.copy(isAttaching = false, imageUrl = url, sent = null) }
                    saveNow()
                } else {
                    // nothing picked: a picture that waits for "Try again" still does
                    setState { it.copy(isAttaching = false, error = s.error, unsentImage = s.unsentImage, sent = null) }
                }
                offerKept()
            } catch (e: CancellationException) {
                setState { it.copy(isAttaching = false) }
                throw e
            } catch (e: Exception) {
                val unsent = e as? ImageNotSent
                if (unsent == null) giveUpPhoto(photo)
                setState { it.copy(isAttaching = false, error = AppError.from(unsent?.cause ?: e, "composeReply.attach"), unsentImage = unsent?.image) }
            }
        }
    }

    /**
     * RN quick reply's UploadsGalleryModal (`allowMultiple={false}`, `_handleMediaInsert`): an image the account
     * uploaded before ([UploadsModel] over `env.uploadsModel(null)`) becomes the reply's one image, nothing is
     * uploaded. The same guards as [attach]: not while attaching or sending, only for [owner] while signed in, and
     * only a clean https address (any host: older uploads may sit on another one). Saved with the draft at once, as RN's `_addQuickCommentIntoCache`.
     */
    fun pickUploaded(url: String) {
        val s = current
        if (s.isAttaching || s.isSending) return
        val user = owner
        if (user == null || env.session.current.username != user) {
            setState { it.copy(error = AppError(ErrorKind.AUTH, if (user == null) L.native.composeReply.pleaseSignInFirst else ACCOUNT_CHANGED, false)) }
            return
        }
        if (!UploadNames.isClean(url)) return
        letGo()
        setState { it.copy(imageUrl = url, sent = null, error = null, unsentImage = null) }
        saveNow()
        scope.launch { offerKept() }
    }

    /** RN: a tap on the thumbnail takes the image off. */
    fun removeImage() {
        if (current.isSending) return
        letGo()
        setState { it.copy(imageUrl = null) }
        saveNow()
    }

    /** What goes on chain: RN _submitPost's `text\n\n ![](url)` with an image. */
    private fun bodyOf(s: ReplyState): String = com.ecency.core.api.waves.WavePublish.body(s.text, s.imageUrl)

    companion object {
        val ACCOUNT_CHANGED: String get() = L.native.composeReply.accountChanged
        val NOT_KEPT: String get() = L.native.composeReply.notKept
    }

    /** Screens do not own this model; it lives as long as the environment keeps the draft. */
    override fun close() {}

    /** Cancels a running send and stops the model (sign-out, wipe). */
    internal fun dispose() = super.close()

    /**
     * The account the composer was opened by (bound once the session is read, or at the first send when it was
     * opened signed out). A draft is never sent, loaded or stored as anyone else: a sheet left open across a switch
     * or a link login refuses.
     */
    private var owner: String? = env.session.current.username
    private var saveJob: kotlinx.coroutines.Job? = null
    private val slot = LocalDrafts.reply(parent.author, parent.permlink)

    /** The saved draft was read (or there was none): a quote waits for it. */
    private val draftRead = kotlinx.coroutines.CompletableDeferred<Unit>()

    init {
        // RN replyCache: a reply draft survives the app being closed, per account and parent (shared with the editor)
        scope.launch {
            try {
                readDraft()
            } finally {
                draftRead.complete(Unit)
            }
            offerKept()
        }
    }

    /**
     * A photo taken for this reply that waits ([KeptPhotos]: its upload ended with the app, or another picture or a send
     * came in between) is offered, unless another message stands or the reply is on its way: only its user gives it up.
     */
    private suspend fun offerKept() {
        val waiting = env.keptPhotos.of(owner ?: return, slot).lastOrNull { it.kept != attachedPhoto } ?: return
        val s = current
        if (s.isAttaching || s.isSending || s.error != null || s.conflict || s.authorityPrompt || s.sent != null) return
        setState { it.copy(error = AppError(ErrorKind.NETWORK, UploadsCopy.PHOTO_WAITS, true), unsentImage = waiting) }
    }

    private suspend fun readDraft() {
        env.session.awaitLoaded()
        if (owner == null) owner = env.session.current.username
        val user = owner ?: return
        val local = env.localDrafts.load(user, slot) ?: return
        if (pending == null) pending = local.pending
        if (current.isSending) return
        if (local.body.isNotEmpty() && current.text.isEmpty()) setState { it.copy(text = local.body, draftPermlink = local.pending?.permlink) }
        if (local.replyImage != null && current.imageUrl == null && !current.isAttaching) setState { it.copy(imageUrl = local.replyImage) }
    }

    /**
     * The editor's reply mode saved this reply's slot: the text, image and pending publish are read from it again, so
     * the sheet continues the editor's text instead of writing its older copy over it. Not while this composer sends
     * or attaches, nor while a change typed here waits to be saved (two composers written at once on a two pane
     * window: the later save wins, as before).
     */
    internal fun draftChangedElsewhere() {
        val s = current
        if (s.isSending || s.isAttaching || saveJob?.isActive == true) return
        val user = owner ?: return
        scope.launch {
            // after the first read, which would otherwise put its older text back over this one
            draftRead.await()
            val sendsBefore = sends
            // the editor just saved it: none read back is a read that failed, and the sheet keeps what it shows
            val local = env.localDrafts.load(user, slot) ?: return@launch
            // checked again after the load: a keystroke meanwhile started a save (setText), a send or an upload began, or a
            // send ran and ended (its newer pending record is not replaced by this older read)
            if (sends != sendsBefore || current.isSending || current.isAttaching || saveJob?.isActive == true) return@launch
            // a permlink a failed send left is kept until a send settles it: a read from before it was saved has none
            pending = local.pending ?: pending
            // the photo behind another picture than the draft's is not in it
            if (local.replyImage != current.imageUrl) attachedPhoto = null
            setState {
                it.copy(text = local.body, imageUrl = local.replyImage, draftPermlink = pending?.permlink, sent = null, error = it.error.takeIf { _ -> it.unsentImage != null }, notKept = false, prefillSeq = it.prefillSeq + 1)
            }
        }
    }

    /** The slot's draft with [text] and [image] (the attached one); the pending publish is always carried along. */
    private suspend fun store(user: String, text: String, image: String?): Boolean {
        val base = env.localDrafts.load(user, slot)
        // the editor's reply mode may have sent this reply since the sheet read the slot (its permlink is saved before
        // the broadcast): kept, so a lost answer is asked about from here too and never sent twice
        if (pending == null) pending = base?.pending
        if (text.isEmpty() && image == null && pending == null) {
            env.localDrafts.delete(user, slot)
            if (current.notKept) setState { it.copy(notKept = false) }
            return true
        }
        val saved = env.localDrafts.save(user, slot, (base ?: LocalDraft()).copy(body = text, updated = env.nowMillis(), pending = pending, replyImage = image))
        // the address is on the device now: the photo may go
        if (saved && image != null && image == current.imageUrl) letGo()
        // refused because the account left the device: the teardown at work, nothing to say
        val notKept = !saved && !env.localDrafts.hasLeft(user)
        if (current.notKept != notKept) setState { it.copy(notKept = notKept) }
        return saved
    }

    /** The image changed: the draft is written at once, with the latest text. */
    private fun saveNow() {
        val user = owner ?: return
        saveJob?.cancel()
        saveJob = scope.launch { store(user, current.text, current.imageUrl) }
    }

    /**
     * Quote from a body selection (#3699): the selection as a markdown quote after the draft. Applied once the saved
     * draft was read, so a quote made as the composer opens adds to that draft instead of hiding it. False when
     * nothing but whitespace was selected, or while the reply is on its way (the composer that opens shows that send;
     * after it this model is done, see [AppEnvironment.replySent]).
     */
    fun quote(selection: String): Boolean {
        if (BodySelection.quote(selection) == null || current.isSending) return false
        scope.launch {
            draftRead.await()
            if (current.isSending) return@launch
            val text = BodySelection.appendQuote(current.text, selection) ?: return@launch
            setText(text)
            setState { it.copy(prefillSeq = it.prefillSeq + 1) }
        }
        return true
    }

    fun setText(text: String) {
        // the same text (iOS echoes a text the model set, prefillSeq): nothing typed, nothing to save over another writer
        if (text == current.text) return
        setState { it.copy(text = text, sent = null) }
        val user = owner ?: return
        saveJob?.cancel()
        saveJob = scope.launch {
            kotlinx.coroutines.delay(EditorModel.LOCAL_SAVE_DELAY_MILLIS)
            store(user, text, current.imageUrl)
        }
    }

    /**
     * RN's quick reply "expand" button: the full editor continues this reply. The text is written to the shared
     * slot first, then [onReady] gets the editor's arguments (main thread). Nothing happens while an image is
     * being picked or uploaded, nor when the device does not keep the text: the editor would open without it.
     */
    fun expand(onReady: (EditorArgs) -> Unit) {
        if (current.isAttaching) return
        val user = owner
        // RN editorContainer: the quick reply's image (replyMediaUrls) continues in the editor's body
        val s = current
        val text = bodyOf(s)
        // a photo that waits is offered by the editor, which reads the same place
        val waits = s.unsentImage?.kept != null
        if (s.imageUrl != null || waits) setState {
            it.copy(text = text, imageUrl = null, prefillSeq = it.prefillSeq + 1, error = it.error.takeUnless { waits }, unsentImage = it.unsentImage.takeUnless { waits })
        }
        scope.launch {
            saveJob?.cancel()
            if (user != null && !store(user, text, null)) {
                // the photo is not handed over either: it is offered here again
                if (waits) setState { it.copy(error = s.error, unsentImage = s.unsentImage) }
                return@launch
            }
            if (user != null && s.imageUrl != null) letGo()
            onReady(EditorArgs(EditorKind.REPLY, parent.author, parent.permlink, rootAuthor = root.author, rootPermlink = root.permlink))
        }
    }

    /** The answer to [ReplyState.conflict]: [update] edits the reply that is already out, otherwise a new reply is posted. */
    fun resolveConflict(update: Boolean) {
        if (!current.conflict) return
        conflictChoice = update
        setState { it.copy(conflict = false) }
        send()
    }

    fun dismissConflict() {
        setState { it.copy(conflict = false) }
        scope.launch { offerKept() }
    }

    fun send() {
        val state = current
        if (state.isSending || state.isAttaching) return
        if (state.text.isBlank() && state.imageUrl == null) {
            setState { it.copy(error = AppError(ErrorKind.INVALID_INPUT, L.native.composeReply.writeSomethingFirst, false)) }
            return
        }
        // signed by the account signed in at the tap (a session change disposes this model and its sends)
        val signedInAs = env.session.current.username
        if (owner == null) owner = signedInAs
        if (signedInAs != owner) {
            setState { it.copy(error = AppError(ErrorKind.AUTH, ACCOUNT_CHANGED, false)) }
            return
        }
        sends++
        setState { it.copy(isSending = true, error = null, sent = null, conflict = false, authorityPrompt = false, unsentImage = null) }
        val authorityRetry = authority.takeRetry()
        val text = bodyOf(state)
        val choice = conflictChoice
        conflictChoice = null
        scope.launch {
            try {
                val author = signedInAs ?: throw AppException(AppError(ErrorKind.AUTH, L.native.composeReply.pleaseSignInFirst, false))
                saveJob?.cancel()
                val hash = PendingPublish.hashOf(parent.author, parent.permlink, "", text)
                // the editor's reply mode may have sent this reply under a permlink the sheet has not read yet (its own
                // save was still waiting): asked about first, so a lost answer is never sent twice under a new one
                if (pending == null) pending = env.localDrafts.load(author, slot)?.pending
                val was = pending
                var permlink: String? = null
                var create = true
                var send = true
                when (PendingCheck.verdict(env, author, was, hash) { PendingPublish.hashOf(it.parentAuthor, it.parentPermlink, "", it.body) }) {
                    PendingVerdict.PUBLISHED -> {
                        permlink = was!!.permlink
                        send = false
                    }
                    PendingVerdict.CONFLICT, PendingVerdict.CONFLICT_CHANGED_ELSEWHERE -> when (choice) {
                        null -> {
                            setState { it.copy(isSending = false, conflict = true) }
                            return@launch
                        }
                        true -> {
                            // an edit of the reply that is out: comment_options is write-once on chain
                            permlink = was!!.permlink
                            create = false
                        }
                        false -> pending = null
                    }
                    // not on chain: the first send never landed (same permlink, so a late landing stays one reply), or it
                    // landed and was deleted here since; then this is a new reply under another permlink (as the editor)
                    PendingVerdict.RESEND ->
                        if (PostKey(author, was!!.permlink) in env.api.posts.deletedRecently()) pending = null else permlink = was.permlink
                    PendingVerdict.FRESH -> pending = null
                }
                val now = env.nowMillis()
                // a new reply never reuses the permlink of the one that is out (same millisecond on a coarse clock)
                val link = permlink ?: Comments.replyPermlink(parent.author, now).let { if (it == was?.permlink) Comments.replyPermlink(parent.author, now + 1) else it }
                setState { it.copy(draftPermlink = link) }
                if (send) {
                    // the metadata the RN editor writes for a reply (links, images, type "comment"), shared with the editor
                    val json = com.ecency.core.editor.EditorMeta.stringify(EditorModels.replyMetadata(env, text, parent.metadata.tags))
                    val ops = buildList<com.ecency.core.hive.Operation> {
                        add(com.ecency.core.hive.Comment(parent.author, parent.permlink, author, link, "", text, json))
                        if (create && payout != PayoutType.DEFAULT) {
                            val reward = if (payout == PayoutType.DECLINE) com.ecency.core.editor.RewardType.DECLINE else com.ecency.core.editor.RewardType.POWER_UP
                            add(com.ecency.core.editor.EditorMeta.commentOptions(author, link, reward, emptyList()))
                        }
                    }
                    pending = pending?.takeIf { it.permlink == link }?.alsoSent(hash, now) ?: PendingPublish(link, listOf(hash), now)
                    // the body as sent (the image in it), so the editor's reply mode sees what the pending hash covers
                    store(author, text, null)
                    // the same text gives the same operations, so a key account's retry resends the same transaction
                    val signed = env.signing.broadcast(author, JsonArray(ops.map(OperationJson::encode)))
                    // SDK useComment: a new reply earns points, an edit of the one that is out does not
                    env.pointActivities.recordBroadcast(author, PointActivity.content(parent.author, isUpdate = !create), signed)
                }
                val local = localPost(author, link, text)
                env.api.posts.addLocalComment(root, local)
                pending = null
                env.localDrafts.delete(author, slot)
                letGo()
                setState { ReplyState(sent = local.key) }
                env.replySent(this@ComposeReplyModel)
                env.emit(AppEvent.CommentPosted(root, local.key))
            } catch (e: CancellationException) {
                setState { it.copy(isSending = false) }
                throw e
            } catch (e: Exception) {
                // RN: a missing ecency.app posting authority opens the grant prompt instead of the raw error
                if (authority.asks(e, authorityRetry)) {
                    setState { it.copy(isSending = false, authorityPrompt = true) }
                    return@launch
                }
                val error = AppError.fromBroadcast(e, "composeReply.send")
                // out of RC: the app-wide offer (top up or boost) instead of the error; the draft stays
                val offered = error.kind != ErrorKind.CANCELLED && env.offerRcIfShort(e)
                setState { it.copy(isSending = false, error = error.takeIf { err -> err.kind != ErrorKind.CANCELLED && !offered }) }
                offerKept()
            }
        }
    }

    private val authority = AuthorityRecovery(env)

    /**
     * The answer to [ReplyState.authorityPrompt]. [grant]: the guarded grant (active authority), then the reply
     * is sent once more. Otherwise ("Skip for Now", or the prompt closed) nothing is sent and the draft stays.
     */
    fun answerAuthorityPrompt(grant: Boolean) {
        if (!current.authorityPrompt) return
        setState { it.copy(authorityPrompt = false) }
        if (!grant) {
            scope.launch { offerKept() }
            return
        }
        val author = owner
        if (author == null || env.session.current.username != author) {
            setState { it.copy(error = AppError(ErrorKind.AUTH, ACCOUNT_CHANGED, false)) }
            return
        }
        setState { it.copy(isSending = true) }
        scope.launch {
            try {
                authority.grant(author)
            } catch (e: CancellationException) {
                setState { it.copy(isSending = false) }
                throw e
            } catch (e: Exception) {
                val error = AppError.fromBroadcast(e, "composeReply.answerAuthorityPrompt")
                setState { it.copy(isSending = false, error = error.takeIf { err -> err.kind != ErrorKind.CANCELLED }) }
                return@launch
            }
            setState { it.copy(isSending = false) }
            send()
        }
    }

    private fun localPost(author: String, permlink: String, body: String): Post {
        val now = ChainTime.fromEpochSeconds(env.nowMillis() / 1000)
        return Post(
            author = author,
            permlink = permlink,
            category = parent.category,
            body = body,
            metadata = PostMetadata(tags = parent.metadata.tags),
            created = now,
            updated = now,
            depth = parent.depth + 1,
            parentAuthor = parent.author,
            parentPermlink = parent.permlink,
        )
    }
}
