package com.ecency.core.app

import com.ecency.core.api.HiveApi
import com.ecency.core.api.AccountPostsSort
import com.ecency.core.api.broadcast.CommentDraft
import com.ecency.core.api.broadcast.OperationJson
import com.ecency.core.api.model.Post
import com.ecency.core.api.model.PostKey
import com.ecency.core.api.model.PostMetadata
import com.ecency.core.api.waves.ShortVideo
import com.ecency.core.api.waves.WaveEntry
import com.ecency.core.api.waves.WavePublish
import com.ecency.core.api.waves.Waves
import com.ecency.core.api.waves.WavesApi
import com.ecency.core.api.waves.WavesFeedParams
import com.ecency.core.api.waves.WavesPager
import com.ecency.core.editor.PollDraft
import com.ecency.core.editor.VideoThumb
import com.ecency.core.hive.ChainTime
import com.ecency.core.l10n.L
import com.ecency.core.render.blocks.SafeTarget
import com.ecency.core.render.js.Js
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlin.coroutines.cancellation.CancellationException

/** Where the composer's image comes from. */
/** Where a wave's image comes from; CLIPBOARD: RN's "Image in clipboard · Paste image" chip. */
/** Where a wave's image comes from. [FILES]: the system's file picker, for images stored outside the gallery (RN #3561). */
enum class WaveImageSource {
    GALLERY, CAMERA, CLIPBOARD, FILES;

    companion object {
        /** The attach behind a tile of the image sheet ([MediaSourceMenus.editorUploads]); null for a link, which it never shows. */
        fun of(source: MediaSource): WaveImageSource? = when (source) {
            MediaSource.LIBRARY -> GALLERY
            MediaSource.CAMERA -> CAMERA
            MediaSource.FILES -> FILES
            MediaSource.PASTE -> CLIPBOARD
            MediaSource.LINK -> null
        }
    }
}

object WaveComposeCopy {
    /** The poll button's name for TalkBack and VoiceOver (the composer's tools are icons). */
    val ADD_POLL: String get() = L.native.waveCompose.addPoll
    val EDIT_POLL: String get() = L.native.waveCompose.editPoll

    /** The video button's name for TalkBack and VoiceOver. */
    val ADD_VIDEO: String get() = L.native.waveCompose.addVideo

    /** RN editor.clipboard_image_detected and editor.paste_image, as RN joins them on the chip. */
    val CLIPBOARD_CHIP: String get() = L.native.waveCompose.clipboardChip

    /** RN alert.cancel: the chip's close button. */
    val CLIPBOARD_DISMISS: String get() = L.alert.cancel

    /** RN editor.clipboard_no_image */
    val CLIPBOARD_EMPTY: String get() = L.editor.clipboardNoImage

    /** The dictation button's label (RN's microphone with the "AI" badge). */
    val DICTATE: String get() = L.dictation.title

    /** The AI assist button's label (RN's AI assist icon). */
    val AI_ASSIST: String get() = L.aiAssist.title
}

/**
 * The composer's image attach, as one small seam: the platform picks an image, uploads it for [username] and
 * returns its URL (null when the user cancelled). The base has no uploader yet, so the apps leave
 * [WavesService.attacher] unset until the editor's upload is wired in; tests use a fake.
 */
interface WaveImageAttacher {
    @Throws(Exception::class)
    suspend fun attach(username: String, source: WaveImageSource): String?

    /** As [attach]; a photo the camera just took goes through [taken] before its upload ([KeptPhotos]). */
    @Throws(Exception::class)
    suspend fun attach(username: String, source: WaveImageSource, taken: suspend (PickedImage) -> Unit): String? = attach(username, source)
}

/** Width / height of an image, for RN's `image_ratios` metadata; null when it cannot be read. */
fun interface WaveImageRatios {
    suspend fun ratio(url: String): Double?
}

/**
 * The composer's image attach over the editor's upload: the platform shows its picker ([onPick]) and hands back one
 * prepared image ([picked]: metadata stripped, resized, off the main thread, as for the editor; null when the user
 * cancelled), which is uploaded for the composer's owner through [ImageUploads] (signed for that account, size
 * guard, retries, stall timeout, checked answer). One image a wave, as RN. [install] wires it into an environment.
 */
class WaveUploadAttacher internal constructor(private val env: AppEnvironment) : WaveImageAttacher {
    /** One composer's picker while it is on screen ([offerPicker]). */
    private class Offer(val open: (WaveImageSource) -> Unit)

    /** The pickers of the composers on screen, newest last: the newest one opens. */
    private val offers = mutableListOf<Offer>()

    /**
     * The picker that opens for the next attach: the newest composer's on screen. Setting it (tests) replaces them
     * all. Main thread.
     */
    var onPick: ((WaveImageSource) -> Unit)?
        get() = offers.lastOrNull()?.open
        internal set(value) {
            offers.clear()
            if (value != null) offers += Offer(value)
        }

    /**
     * A composer on screen offers its picker (the gallery, camera, files or clipboard) and gets its own handle: the
     * picker reports through it ([WavePickerOffer.picked]) and takes it back when the composer leaves
     * ([WavePickerOffer.withdraw]). Several composers can be up at once (a wave composer and a reply sheet, a screen
     * under the one on top): one leaving must not take the picker from the one that stays (Sentry
     * ECENCY-MOBILE-3YZ, "Image upload is not available" on a composer on screen). A waiting pick is filled or
     * cancelled only through the handle of the composer that opened it, so a late result or sheet dismissal from a
     * composer that left never reaches another's pick. Main thread.
     */
    fun offerPicker(open: (WaveImageSource) -> Unit): WavePickerOffer {
        val offer = Offer(open)
        offers += offer
        return WavePickerOffer(
            picked = { prepare -> openedBy === offer && waiting?.complete(prepare) == true },
            withdraw = {
                offers.remove(offer)
                if (openedBy === offer) picked(null)
            },
        )
    }

    /** The open pick, answered with what prepares the picture, or null when nothing was picked. */
    private var waiting: kotlinx.coroutines.CompletableDeferred<(suspend () -> PickedImage?)?>? = null

    /** The composer whose picker the waiting pick was opened in. */
    private var openedBy: Offer? = null

    /** True while a picker is open for the composer. */
    val isPicking: Boolean get() = waiting != null

    /** The waiting pick ends: with the prepared image, or null when nothing was picked. Tests; apps use their offer. */
    internal fun picked(image: PickedImage?) {
        waiting?.complete(image?.let { { it } })
    }

    override suspend fun attach(username: String, source: WaveImageSource): String? = attach(username, source) {}

    override suspend fun attach(username: String, source: WaveImageSource, taken: suspend (PickedImage) -> Unit): String? {
        val offer = offers.lastOrNull() ?: throw AppException(AppError(ErrorKind.INVALID_INPUT, WaveComposeModel.NO_UPLOAD, false))
        // a picker left over from an earlier request counts as cancelled
        waiting?.complete(null)
        val request = kotlinx.coroutines.CompletableDeferred<(suspend () -> PickedImage?)?>()
        waiting = request
        openedBy = offer
        val prepare = try {
            offer.open(source)
            request.await()
        } finally {
            if (waiting === request) {
                waiting = null
                openedBy = null
            }
        }
        return ArrivedImage(env, prepare ?: return null).attach(username, source, taken)
    }

    companion object {
        /**
         * Gives [env]'s wave composer the editor's upload and its image ratios (known from the upload itself, as
         * the editor uses them). Each app calls it once; each composer screen then offers its picker ([offerPicker]).
         */
        fun install(env: AppEnvironment): WaveUploadAttacher {
            val attacher = WaveUploadAttacher(env)
            env.waves.attacher = attacher
            env.waves.imageRatios = WaveImageRatios { env.imageRatios(it) }
            return attacher
        }
    }
}

/**
 * A picture that is here already, for a composer's one image attach. Android ends an app in the background when memory is
 * short, most of all behind the camera: the picture then comes to a composer that never asked for it.
 */
internal class ArrivedImage(private val env: AppEnvironment, private val prepare: suspend () -> PickedImage?) : WaveImageAttacher {
    override suspend fun attach(username: String, source: WaveImageSource): String? = attach(username, source) {}

    override suspend fun attach(username: String, source: WaveImageSource, taken: suspend (PickedImage) -> Unit): String? {
        val image = prepare() ?: return null
        if (source == WaveImageSource.CAMERA) taken(image)
        return ImageUploads.uploadOrKeep(env, username, image)
    }
}

/** One composer's picker offer ([WaveUploadAttacher.offerPicker]). Main thread. */
class WavePickerOffer internal constructor(private val picked: ((suspend () -> PickedImage?)?) -> Boolean, private val withdraw: () -> Unit) {
    /** This composer's picker closed: with the prepared image, or null when nothing was picked. */
    fun picked(image: PickedImage?) {
        picked.invoke(image?.let { { it } })
    }

    /**
     * This composer's picker closed with a picture that [prepare] still has to read (null: it could not). It is prepared
     * by the attach, not by the screen: the app lock may take the composer off the screen meanwhile, and a photo from
     * the camera app exists nowhere else. False when no pick of this composer waits for it: the one that opened the
     * picker is gone, and the picture is still to be attached ([WaveComposeModel.attachArrived]).
     */
    fun chosen(prepare: suspend () -> PickedImage?): Boolean = picked.invoke(prepare)

    /** The composer left: its picker is no longer offered, and a pick it opened is cancelled. */
    fun withdraw() = withdraw.invoke()
}

/**
 * What the waves screens share: the API, the waves just published from this device (shown on top of For you
 * until the feed has them), a share link's text waiting for the composer, and the composer itself. One per app.
 */
class WavesService internal constructor(private val env: AppEnvironment) {
    /** Replaceable in tests (a delayed or failing fake). */
    var api: WavesApi = WavesApi(env.auth.http, env.auth.tokenHost, env.dispatchers.render)

    /** Set by the platform once image upload exists; null hides the attach buttons' effect (a notice instead). */
    var attacher: WaveImageAttacher? = null

    /** Set by the platform (its image pipeline); null writes RN's "could not measure" (`null`) ratios. */
    var imageRatios: WaveImageRatios? = null

    private data class Local(val owner: String, val item: WaveItem, val at: Long)

    private var local: List<Local> = emptyList()

    /** [owner]'s waves published here and not yet in the feed, newest first. Main thread. */
    internal fun localItems(owner: String?): List<WaveItem> {
        val now = env.nowMillis()
        local = local.filter { now - it.at < LOCAL_MILLIS }
        return local.filter { it.owner == owner }.map { it.item }
    }

    internal fun addLocal(owner: String, item: WaveItem) {
        markWaves(listOf(item.key))
        local = listOf(Local(owner, item, env.nowMillis())) + local.filter { it.item.key != item.key }
    }

    /** The feed returned these waves: their local copies are no longer needed. */
    internal fun forgetIndexed(keys: List<PostKey>) {
        if (local.isEmpty()) return
        val set = keys.toHashSet()
        local = local.filter { it.item.key !in set }
    }

    internal fun updateLocal(changed: Set<PostKey>, update: (WaveItem) -> WaveItem?) {
        if (local.none { it.item.key in changed }) return
        local = local.map { l -> if (l.item.key in changed) l.copy(item = update(l.item) ?: l.item) else l }
    }

    /** The account changed: local waves and the open composer belonged to the previous one. Main thread. */
    internal fun reset() {
        local = emptyList()
        // a share link's text is not account data: it waits through the login it may have asked for
        composer?.dispose()
        composer = null
    }

    // ---- RN waveUpvotePercent: the vote sheet remembers its last weight for waves apart from posts ----

    private val waveKeys = LinkedHashSet<PostKey>()

    /** [keys] are waves (list rows, an opened thread). Main thread; the newest [KNOWN_WAVES] are remembered. */
    internal fun markWaves(keys: Collection<PostKey>) {
        for (key in keys) {
            waveKeys.remove(key)
            waveKeys.add(key)
        }
        while (waveKeys.size > KNOWN_WAVES) waveKeys.remove(waveKeys.first())
    }

    /** Whether [key] is a wave the app has shown (the vote sheet then uses the wave weight memory). */
    fun isWave(key: PostKey): Boolean = key in waveKeys

    /** The last weight a wave was voted with, in percent (1..100); RN starts at 100. */
    var voteWeightPercent: Double
        get() = env.prefs.getString(VOTE_WEIGHT_KEY)?.toDoubleOrNull()?.takeIf { it > 0 && it <= 100 } ?: 100.0
        set(value) {
            if (value > 0 && value <= 100) env.prefs.putString(VOTE_WEIGHT_KEY, value.toString())
        }

    /**
     * RN `ecency.com/waves?text=...`: text the Waves tab opens its composer with, once ([takeComposeText]). It
     * belongs to whoever was signed in when the link arrived (nobody: to the account that signs in next), and it
     * does not wait forever: after [COMPOSE_TEXT_MILLIS], a logout, an account switch, a wipe or a login the user
     * backed out of ([dropComposeText]) it is gone, so it never surfaces later in someone else's composer.
     */
    var pendingComposeText: String? = null
        private set
    private var composeTextFor: String? = null
    private var composeTextAt = 0L

    fun requestCompose(text: String) {
        pendingComposeText = text
        composeTextFor = env.session.current.username
        composeTextAt = env.nowMillis()
        env.emit(AppEvent.WaveComposeRequested)
    }

    /** A link the app was opened with: `ecency.com/waves?text=...` asks for the composer with that text. */
    fun openLink(url: String) {
        Waves.composeText(url)?.takeIf { it.isNotEmpty() }?.let(::requestCompose)
    }

    /**
     * The waiting share text, once, and only for a signed-in reader: signed out it stays, so it is still there
     * after the login the Waves tab sends them to.
     */
    fun takeComposeText(): String? {
        expireComposeText()
        if (env.session.current.username == null) return null
        // whose it is was settled when the account changed ([accountChanging]): what is still here is this account's
        return pendingComposeText.also { dropComposeText() }
    }

    private fun expireComposeText() {
        if (pendingComposeText != null && env.nowMillis() - composeTextAt !in 0..COMPOSE_TEXT_MILLIS) dropComposeText()
    }

    /** Forgets the waiting share text: the account changed or left, or the user closed the login it waited for. */
    fun dropComposeText() {
        pendingComposeText = null
        composeTextFor = null
    }

    /**
     * The session's account is about to change from [previous] ([AppEnvironment.forgetSessionState]). A text that
     * arrived while signed out waits for exactly this first sign-in; in every other case it belonged to
     * [previous] and goes.
     */
    internal fun accountChanging(previous: String?) {
        if (previous != null || composeTextFor != null) dropComposeText()
    }

    private val linkedVideos = LinkedHashSet<PostKey>()

    /**
     * RN `linkVideoToHive` after a published wave that embeds a 3Speak video: tells 3Speak (through Ecency's
     * proxy, with [owner]'s session) which wave carries the video, so it shows in 3Speak's own feeds. The wave is
     * already published and stays so: this runs apart from the publish, shows nothing, and never fails it. One
     * call per wave from this run of the app; a lost answer, a 5xx or a 429 is tried again ([LINK_DELAYS]), which
     * is safe because the request names the same video and the same wave. RN tries once.
     */
    internal fun linkVideo(owner: String, wavePermlink: String, body: String, tags: List<String>) {
        val video = WavePublish.videoLinkPermlink(body)?.takeIf(com.ecency.core.api.speak.SpeakApi::isPermlink) ?: return
        val key = PostKey(owner, wavePermlink)
        if (!linkedVideos.add(key)) return
        while (linkedVideos.size > KNOWN_WAVES) linkedVideos.remove(linkedVideos.first())
        env.background.launch {
            for (wait in LINK_DELAYS) {
                delay(wait)
                val status = env.speakApi.linkHive(owner, video, wavePermlink, tags)
                if (status in 200..299 || (status in 400..499 && status != 408 && status != 429)) return@launch
            }
        }
    }

    /** A deleted wave's local copy goes with it. */
    internal fun forget(key: PostKey) = forgetIndexed(listOf(key))

    private var composer: WaveComposeModel? = null

    /**
     * The wave composer of the signed-in account: one for the app, so the draft is still there when the sheet
     * is opened again and a send outlives the sheet. A composer never changes hands: after an account change
     * this returns a new one, with that account's own draft ([LocalDrafts.WAVE]).
     */
    fun composer(): WaveComposeModel {
        val user = env.session.current.username
        composer?.let { if (it.owner == user) return it else it.dispose() }
        return WaveComposeModel(env, user).also { composer = it }
    }

    internal fun sent(model: WaveComposeModel) {
        if (composer === model) composer = null
    }

    /**
     * RN fetchLatestWavesContainer([hive.flow, ecency.waves]): the newest post of the first host that has one
     * (`bridge.get_account_posts`, sort posts, limit 1). A host that fails is skipped; with no container at all
     * the last failure is thrown.
     */
    @Throws(Exception::class)
    suspend fun latestContainer(hive: HiveApi = env.api.hive): Post {
        var last: Exception? = null
        for (host in Waves.HOSTS) {
            val post = try {
                hive.accountPosts(host, AccountPostsSort.POSTS, limit = 1).firstOrNull()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // not reported: the retry loop keeps last and reports later
                last = e
                null
            }
            // only the host's own root post is a container: a reblog row, a comment or a wrong node answer
            // must never become the parent a wave is signed under
            if (post != null && isContainer(post, host)) return post
        }
        throw last ?: AppException(AppError(ErrorKind.NETWORK, NO_CONTAINER, true))
    }

    companion object {
        val NO_CONTAINER: String get() = L.native.waveCompose.noContainer

        /** [post] is a root post written by [host] itself, with a well-formed permlink. */
        internal fun isContainer(post: Post, host: String): Boolean =
            post.author == host && post.depth == 0 && post.parentAuthor.isNullOrEmpty() &&
                com.ecency.core.render.blocks.SafeTarget.permlink(post.permlink) != null

        /** Waits before each try of the video link call: at once, then twice more. */
        val LINK_DELAYS = listOf(0L, 3_000L, 10_000L)

        const val VOTE_WEIGHT_KEY = "waves.voteWeightPercent"
        const val KNOWN_WAVES = 2000

        /** How long a published wave stays on top without the feed confirming it. */
        const val LOCAL_MILLIS = 10 * 60 * 1000L

        /** How long a share link's text waits for the composer (a login in between included). */
        const val COMPOSE_TEXT_MILLIS = 5 * 60 * 1000L
    }
}

data class WaveComposeState(
    val text: String = "",
    /** The attached image's URL (RN keeps one). */
    val imageUrl: String? = null,
    val isAttaching: Boolean = false,
    val isSending: Boolean = false,
    /** RN shows failures in an alert: [errorTitle] ("Something went wrong" or "Fail") over the message. */
    val error: AppError? = null,
    val errorTitle: String = "",
    /** Set after a successful publish; the UI closes the sheet. */
    val sent: PostKey? = null,
    val username: String? = null,
    /** Bumped when the model changed the text (a share, the kept draft, an assistant): a UI that keeps its own editor text takes it then. */
    val prefillSeq: Int = 0,
    /**
     * RN hasClipboardImage: the clipboard holds an image, so the "Paste image" chip shows. Once the chip was used
     * or closed it stays closed for this composer (RN dismissedClipboardRef).
     */
    val clipboardChip: Boolean = false,
    /** RN: the poll attached through the poll wizard (the editor's poll model), published with the wave. */
    val poll: com.ecency.core.editor.PollDraft? = null,
    /** RN videoEmbedUrl: the uploaded 3Speak video's embed address; it goes after the text and replaces the image. */
    val videoEmbedUrl: String? = null,
    /** RN videoThumbUrl: the video's uploaded thumbnail, for `json_metadata.image`. */
    val videoThumbUrl: String? = null,
    /** RN isVideoUploading: PUBLISH and the video button wait for it. */
    val isVideoUploading: Boolean = false,
    /**
     * RN POSTING_AUTHORITY_PROMPT after an `unauthorized_client` publish error: the UI shows "Enable Faster
     * Posting" and answers with [WaveComposeModel.answerAuthorityPrompt].
     */
    val authorityPrompt: Boolean = false,
    /** The picture [error] is about, when it may still get through ([WaveComposeModel.retryImage]). */
    internal val unsentImage: PickedImage? = null,
) {
    /** The error offers "Try again" for the picture; closing it gives the picture up. */
    val canRetryImage: Boolean get() = error != null && unsentImage != null

    /** Without the prefill counter (Swift sees no default arguments; keeps earlier callers compiling). */
    constructor(text: String, imageUrl: String?, isAttaching: Boolean, isSending: Boolean, error: AppError?, errorTitle: String, sent: PostKey?, username: String?) :
        this(text, imageUrl, isAttaching, isSending, error, errorTitle, sent, username, 0)

    /** As [ReplyState.isKept]: the composer is one for the app and keeps what is in it, on the device too. */
    val isKept: Boolean get() = !isAttaching && !isVideoUploading && !isSending && unsentImage == null

    /** RN: the video button is off while a video is attached or on its way. */
    val canAddVideo: Boolean get() = videoEmbedUrl == null && !isVideoUploading && !isSending

    /** RN counter: UTF-16 units of the typed text. */
    val length: Int get() = text.length

    val lengthExceeded: Boolean get() = length > Waves.MAX_BODY_LENGTH

    val counter: String get() = "$length/${Waves.MAX_BODY_LENGTH}"

    /** RN PUBLISH isDisable. */
    val canPublish: Boolean get() = !isAttaching && !isVideoUploading && !lengthExceeded && !isSending

    /** Something to publish: text that is not only spaces, an image or a video. A poll alone is not: [WaveComposeModel.send] refuses an empty body, as RN. */
    val hasContent: Boolean get() = Js.trim(text).isNotEmpty() || imageUrl != null || videoEmbedUrl != null

    /**
     * What the PUBLISH button shows and takes (not RN, whose button looks ready over an empty composer and then
     * refuses): off while [canPublish] is false and while there is nothing to publish, so it looks disabled
     * whenever a tap would do nothing.
     */
    val publishEnabled: Boolean get() = canPublish && hasContent

    /** RN "Too short to earn points (25 characters or fewer, links excluded)". */
    val showsShortHint: Boolean get() = WavePublish.showsShortContentHint(username, text)
}

/**
 * The wave composer (RN quick post modal in wave mode over usePostSubmitter). It belongs to [owner], the
 * account that opened it, and never sends as anyone else: a sheet left open across an account switch or a link
 * login refuses, and the environment disposes it on the session change.
 *
 * The first [send] of a text fixes the wave (container, permlink, metadata); a failed send keeps it, so a retry
 * broadcasts the same operations again and a key account resends the same transaction.
 *
 * What is being written (text, picture, video, poll) is kept on the device under the rules of the reply drafts
 * ([LocalDrafts.WAVE]: per account, gone with its sign-out, a wipe and the sent wave).
 */
class WaveComposeModel internal constructor(
    private val env: AppEnvironment,
    val owner: String?,
) : StateModel<WaveComposeState>(WaveComposeState(username = owner), env.dispatchers), AiTextTarget {

    // ---- RN quick post dictation and AI assist (the editor's models, over this composer) ----

    override val aiOwner: String? get() = owner

    /** One composer per account: its paid requests are found again when it opens again. */
    override val paidScope: String get() = PAID_SCOPE

    override val aiText: String get() = current.text

    /** RN quick post: `supportedActions: ['improve', 'check_grammar', 'summarize']`. */
    override val aiActions: List<String> get() = AI_ACTIONS

    /** A paid result only goes into the composer of the account that paid, while signed in and not sending. */
    private fun acceptsAiWrite(): Boolean = owner != null && env.session.current.username == owner && !current.isSending

    /**
     * RN onApply: the output replaces the whole text (the screen's own text field takes it, [WaveComposeState.prefillSeq]).
     * A Recap is copy only (RN replaced the text with it, #3599).
     */
    override fun applyAiResult(action: String, text: String, tags: List<String>): Boolean {
        if (action !in AI_ACTIONS || action == AiAssistModel.RECAP_ACTION || !acceptsAiWrite()) return false
        setState { it.copy(text = text, sent = null, prefillSeq = it.prefillSeq + 1) }
        return true
    }

    /**
     * RN _handleDictationResult: the transcript after one space unless the text is empty or already ends in
     * whitespace. At the end of the text: the composer does not report its caret (deliberate difference).
     */
    override fun insertDictation(text: String): Boolean {
        if (text.isEmpty() || !acceptsAiWrite()) return false
        setState { s ->
            val sep = if (s.text.isEmpty() || Js.isSpace(s.text.last())) "" else " "
            s.copy(text = s.text + sep + text, sent = null, prefillSeq = s.prefillSeq + 1)
        }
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
     * the chip's paste, the others the wave's one image attach.
     */
    fun attachFrom(source: MediaSource) {
        val mapped = WaveImageSource.of(source) ?: return
        if (mapped == WaveImageSource.CLIPBOARD) pasteClipboardImage() else attach(mapped)
    }

    /** The attached image when it was taken here: it stays on the device until its address is kept with the wave ([store]). */
    private var attachedPhoto: String? = null

    // ---- the wave being written, on the device (RN quickPostModalContent kept it in its replyCache; the rules are the reply composer's) ----

    /** What the device holds, without its time; an empty one: nothing. */
    private var stored = LocalDraft()

    /** The wave that was sent last and may be out although no answer said so. */
    private var pending: PendingPublish? = null

    private val storing = Mutex()
    private var saver: Job? = null

    /** The kept draft was read, or there is none: nothing is stored over it, and it is not deleted, before. */
    private var isRead = false
    private val reading = Mutex()

    init {
        scope.launch {
            readDraft()
            if (owner != null) {
                saver = scope.launch {
                    // not only the last of many changes: whoever writes on and on loses a moment, not a page
                    state.map(::draftOf).distinctUntilChanged().conflate().collect {
                        delay(EditorModel.LOCAL_SAVE_DELAY_MILLIS)
                        store()
                    }
                }
            }
            offerKept()
        }
    }

    /**
     * The kept draft goes before what came while it was read (a share that opened the app); a picture that came meanwhile
     * is the wave's one. A device that refuses to read it is asked again with the next change ([store]) and send.
     */
    private suspend fun readDraft() = reading.withLock {
        val user = owner ?: return@withLock
        if (isRead || current.isSending) return@withLock
        val kept = env.localDrafts.readRaw(user, LocalDrafts.WAVE).getOrElse { return@withLock }
        isRead = true
        val local = LocalDraft.decode(kept) ?: return@withLock
        stored = local.copy(updated = 0)
        pending = local.pending
        val video = local.videoThumbs.firstOrNull()
        setState { s ->
            val text = joined(local.body, s.text)
            s.copy(
                text = text,
                prefillSeq = if (text == s.text) s.prefillSeq else s.prefillSeq + 1,
                imageUrl = s.imageUrl ?: local.replyImage,
                poll = s.poll ?: local.poll,
                videoEmbedUrl = s.videoEmbedUrl ?: video?.embedUrl,
                videoThumbUrl = if (s.videoEmbedUrl != null) s.videoThumbUrl else video?.thumbUrl?.ifEmpty { null },
            )
        }
    }

    /** What of the wave is kept: nothing that is still on its way. */
    private fun draftOf(s: WaveComposeState) = LocalDraft(
        body = s.text,
        poll = s.poll,
        replyImage = s.imageUrl,
        videoThumbs = listOfNotNull(s.videoEmbedUrl?.let { VideoThumb(it, s.videoThumbUrl.orEmpty()) }),
    )

    /** The device holds what the composer shows. A refused write is tried again with the next change. */
    private suspend fun store() {
        val user = owner ?: return
        readDraft()
        if (!isRead) return
        storing.withLock {
            val content = draftOf(current)
            val next = if (content == LocalDraft()) content else content.copy(pending = pending)
            if (next != stored) {
                if (next == LocalDraft()) {
                    env.localDrafts.delete(user, LocalDrafts.WAVE)
                } else if (!env.localDrafts.save(user, LocalDrafts.WAVE, next.copy(updated = env.nowMillis()))) {
                    return
                }
                stored = next
            }
            // the picture's address is on the device now: the photo may go
            if (next.replyImage != null && next.replyImage == current.imageUrl) {
                giveUpPhoto(attachedPhoto)
                attachedPhoto = null
            }
        }
    }

    /** The wave is out: nothing of it stays on the device, and nothing is stored any more. A kept wave nobody has seen stays. */
    private suspend fun forgetDraft(user: String) {
        saver?.cancelAndJoin()
        if (isRead) storing.withLock { env.localDrafts.delete(user, LocalDrafts.WAVE) }
        stored = LocalDraft()
        pending = null
    }

    /**
     * The send of exactly this wave that nobody answered, also one from before the app was closed. However long ago: the
     * text waits as long as the wave is not known to be out.
     */
    private fun sentBefore(body: String, poll: PollDraft?): PendingPublish? =
        pending?.takeIf { hashOf(body, poll) in it.hashes }

    private fun hashOf(body: String, poll: PollDraft?) = PendingPublish.hashOf("", "", WavePublish.pollKey(poll), body)

    /** [text], then [more] in a paragraph of its own; one that is blank gives way to the other. */
    private fun joined(text: String, more: String): String = when {
        Js.trim(more).isEmpty() -> text
        Js.trim(text).isEmpty() -> more
        else -> "$text\n\n$more"
    }

    /**
     * A photo taken for a wave that waits ([KeptPhotos]) is offered while the wave has no picture and nothing else is
     * said; until then, and after this wave went out, it stays: only its user gives it up.
     */
    private suspend fun offerKept() {
        val waiting = env.keptPhotos.of(owner ?: return, PAID_SCOPE).lastOrNull { it.kept != attachedPhoto } ?: return
        val s = current
        if (s.isAttaching || s.isSending || s.imageUrl != null || s.videoEmbedUrl != null || s.error != null || s.authorityPrompt || s.sent != null) return
        attachFailed(AppError(ErrorKind.NETWORK, UploadsCopy.PHOTO_WAITS, true), waiting)
    }

    private fun giveUpPhoto(vararg photos: String?) {
        env.keptPhotos.dropLater(owner ?: return, photos.filterNotNull())
    }

    /** [url] is the wave's image now, [photo] when it was taken here; the one it takes the place of goes, one that waits does not. */
    private fun attached(url: String, photo: String?) {
        giveUpPhoto(attachedPhoto.takeIf { it != photo })
        attachedPhoto = photo
        setState { it.copy(isAttaching = false, imageUrl = url) }
    }

    private var draft: CommentDraft? = null
    private var draftBody: String? = null
    private var draftContainer: Post? = null
    private var draftPoll: com.ecency.core.editor.PollDraft? = null

    /** The current draft was broadcast at least once: the wave may exist although the answer was lost. */
    private var attempted = false

    /** Screens do not own this model. */
    override fun close() {}

    internal fun dispose() {
        videoModel?.close()
        videoModel = null
        super.close()
    }

    // ---- RN quick post video: SpeakUploaderModal with isShort, onVideoUploaded, _handleRemoveVideo ----

    private var videoModel: VideoUploadModel? = null

    /**
     * The composer's video upload (RN `SpeakUploaderModal isShort`): the editor's upload model, for this
     * composer's [owner]. It lives as long as the composer, so a failed upload can be continued after its sheet
     * was closed, and it goes with the composer on an account change.
     */
    fun video(): VideoUploadModel = videoModel ?: VideoUploadModel(
        env,
        object : VideoUploadTarget {
            override val owner: String? get() = this@WaveComposeModel.owner
            override fun refusal(): String? =
                VideoUploadModel.ONE_PER_POST.takeIf { current.videoEmbedUrl != null || WavePublish.hasThreeSpeakEmbed(current.text) }
            override fun uploadsChanged(delta: Int) {
                videoUploads = (videoUploads + delta).coerceAtLeast(0)
                setState { it.copy(isVideoUploading = videoUploads > 0) }
            }
            override fun insertVideo(embedUrl: String, thumbUrl: String?): Boolean = attachVideo(embedUrl, thumbUrl)
        },
        isShort = true,
    ).also { videoModel = it }

    private var videoUploads = 0

    /**
     * RN _handleVideoUploaded: only for the owner while signed in, only 3Speak's own embed address, one video a
     * wave; the thumbnail only as a clean address on the image host.
     */
    private fun attachVideo(embedUrl: String, thumbUrl: String?): Boolean {
        if (owner == null || env.session.current.username != owner || current.isSending) return false
        if (!com.ecency.core.api.speak.SpeakApi.isEmbedUrl(embedUrl) || current.videoEmbedUrl != null) return false
        val thumb = thumbUrl?.takeIf { UploadNames.isSafeUrl(it, env.imageHost) }
        setState { it.copy(videoEmbedUrl = embedUrl, videoThumbUrl = thumb, sent = null) }
        return true
    }

    /**
     * The uploaded video's embed address, or null to take the video off (RN _handleRemoveVideo). An address that
     * is not a 3Speak embed is ignored; the thumbnail goes with the video it belonged to.
     */
    fun setVideoEmbed(url: String?) {
        if (current.isSending) return
        // attaching is the owner's alone, while signed in (as the image and the poll's upload paths); removing is always allowed
        if (url != null && (!com.ecency.core.api.speak.SpeakApi.isEmbedUrl(url) || refuseOtherAccount())) return
        setState { if (it.videoEmbedUrl == url) it else it.copy(videoEmbedUrl = url, videoThumbUrl = null, sent = null) }
        if (url == null) videoModel?.reset()
    }

    fun removeVideo() = setVideoEmbed(null)

    fun setText(text: String) = setState { if (it.text == text) it else it.copy(text = text, sent = null) }

    /**
     * RN share link and share sheet: the composer opens with this text. It goes after a draft that is there (kept on
     * the device, it may be one of days ago), so neither is lost. False while the wave is on its way.
     */
    fun prefill(text: String): Boolean {
        if (current.isSending) return false
        setState {
            val next = joined(it.text, text)
            if (next == it.text) it else it.copy(text = next, sent = null, prefillSeq = it.prefillSeq + 1)
        }
        return true
    }

    fun removeImage() {
        giveUpPhoto(attachedPhoto)
        attachedPhoto = null
        setState { it.copy(imageUrl = null) }
        scope.launch { offerKept() }
    }

    /** The platform's reading of a shared picture ([attachPrepared]): it ends with the composer, not with the screen that opened it. */
    fun launch(block: suspend () -> Unit) {
        scope.launch { block() }
    }

    /**
     * The poll being written, before it is attached. On iOS the app lock closes the composer and its sheets: the poll
     * sheet opened next goes on with it (Android keeps the sheet itself).
     */
    var pollInWork: com.ecency.core.editor.PollDraft? = null
        private set

    fun pollTyped(poll: com.ecency.core.editor.PollDraft) {
        pollInWork = poll
    }

    /** The poll sheet closed: by its user, unless the app is locked. */
    fun pollClosed() {
        if (!env.appLock.current.hidesContent) pollInWork = null
    }

    /**
     * RN's poll button: attach, update (the wizard's result) or remove (null) the wave's poll. Only a valid poll
     * is attached (a question and no empty choice, the wizard's own rule).
     */
    fun setPoll(poll: com.ecency.core.editor.PollDraft?) {
        if (current.isSending) return
        if (poll != null && !poll.isValid) return
        setState { it.copy(poll = poll, sent = null) }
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
        if (current.isAttaching || current.isSending || refuseOtherAccount()) return
        upload(image)
    }

    private fun refuseOtherAccount(): Boolean {
        if (owner != null && env.session.current.username == owner) return false
        setState { it.copy(error = AppError(ErrorKind.AUTH, if (owner == null) L.native.waveCompose.pleaseSignInFirst else ACCOUNT_CHANGED, false), errorTitle = SOMETHING_WRONG) }
        return true
    }

    /** RN image button: pick, upload, attach one image. */
    fun attach(source: WaveImageSource) = attach(source, env.waves.attacher)

    /** A picture picked or taken for this wave whose picker's composer is gone ([WavePickerOffer.chosen]): attached all the same. */
    fun attachArrived(source: WaveImageSource, prepare: suspend () -> PickedImage?) = attach(source, ArrivedImage(env, prepare))

    private fun attach(source: WaveImageSource, attacher: WaveImageAttacher?) {
        val s = current
        if (s.isAttaching || s.isSending) return
        if (refuseOtherAccount()) return
        if (attacher == null) {
            setState { it.copy(error = AppError(ErrorKind.INVALID_INPUT, NO_UPLOAD, false), errorTitle = SOMETHING_WRONG) }
            return
        }
        val user = owner ?: return
        setState { it.copy(isAttaching = true, error = null, unsentImage = null) }
        scope.launch {
            var photo: String? = null
            try {
                val url = attacher.attach(user, source) { image ->
                    photo = env.keptPhotos.mark(image)
                    env.keptPhotos.keep(user, image) { PAID_SCOPE }
                }
                // uploaded for [owner]: an account change meanwhile disposed this model, so nothing lands.
                // Nothing picked: a picture that waits for "Try again" still does
                if (url != null) attached(url, photo) else setState { it.copy(isAttaching = false, error = s.error, unsentImage = s.unsentImage) }
                offerKept()
            } catch (e: CancellationException) {
                setState { it.copy(isAttaching = false) }
                throw e
            } catch (e: Exception) {
                val unsent = e as? ImageNotSent
                if (unsent == null) giveUpPhoto(photo)
                attachFailed(AppError.from(unsent?.cause ?: e, "waveCompose.attach"), unsent?.image)
            }
        }
    }

    /**
     * RN quick post's UploadsGalleryModal (`allowMultiple={false}`): an image the account uploaded before
     * ([UploadsModel] over `env.uploadsModel(null)`) becomes the wave's one image, nothing is uploaded. The same
     * guards as [attach], and only a clean https address (any host: older uploads may sit on another one). Its ratio is unknown unless it was uploaded
     * in this session (RN writes `null` when it cannot measure).
     */
    fun pickUploaded(url: String) {
        val s = current
        if (s.isAttaching || s.isSending) return
        if (refuseOtherAccount()) return
        if (!UploadNames.isClean(url)) return
        attached(url, null)
        setState { it.copy(sent = null, error = null, unsentImage = null) }
    }

    /**
     * A shared image ([ShareModel]), prepared by the platform like a picked one (metadata stripped, resized):
     * uploaded for [owner], it takes the place of an image that is there (RN), unless a video is or a send runs.
     */
    fun attachPrepared(image: PickedImage) {
        val s = current
        if (s.isAttaching || s.isSending || s.videoEmbedUrl != null) return
        if (refuseOtherAccount()) return
        upload(image)
    }

    private fun upload(image: PickedImage) {
        val user = owner ?: return
        setState { it.copy(isAttaching = true, error = null, unsentImage = null) }
        scope.launch {
            try {
                env.keptPhotos.keep(user, image) { PAID_SCOPE }
                attached(ImageUploads.uploadOrKeep(env, user, image), image.kept)
            } catch (e: CancellationException) {
                setState { it.copy(isAttaching = false) }
                throw e
            } catch (e: Exception) {
                val unsent = e as? ImageNotSent
                if (unsent == null) giveUpPhoto(image.kept)
                attachFailed(AppError.from(unsent?.cause ?: e, "waveCompose.attachPrepared"), unsent?.image)
            }
        }
    }

    private fun attachFailed(error: AppError, unsent: PickedImage?) =
        setState { it.copy(isAttaching = false, error = error, errorTitle = SOMETHING_WRONG, unsentImage = unsent) }

    fun send() {
        if (isRead || owner == null) {
            publish()
            return
        }
        // a wave the device kept has just joined what is on the screen: its writer sees it before it goes out
        scope.launch {
            readDraft()
            if (stored == LocalDraft()) publish()
        }
    }

    private fun publish() {
        val state = current
        if (!state.canPublish) return
        val body = WavePublish.body(state.text, state.imageUrl, state.videoEmbedUrl)
        val videoThumb = state.videoThumbUrl?.takeIf { state.videoEmbedUrl != null }
        // RN posts nothing for an empty body; a body of only spaces is refused here too
        if (Js.trim(body).isEmpty()) {
            setState { it.copy(error = AppError(ErrorKind.INVALID_INPUT, L.native.waveCompose.writeSomethingFirst, false), errorTitle = SOMETHING_WRONG) }
            return
        }
        // a poll that is over already takes no votes; a wave that may be out already is looked for first
        fun pollIsOver() = state.poll?.isOverAt(env.nowMillis()) == true
        fun refusePoll() = setState { it.copy(isSending = false, error = AppError(ErrorKind.INVALID_INPUT, L.native.ui.editor.pollEndedBody, false), errorTitle = SOMETHING_WRONG) }
        if (!attempted && sentBefore(body, state.poll) == null && pollIsOver()) {
            refusePoll()
            return
        }
        if (refuseOtherAccount()) return
        val author = owner ?: return
        setState { it.copy(isSending = true, error = null, sent = null, authorityPrompt = false) }
        val authorityRetry = authority.takeRetry()
        scope.launch {
            try {
                val container = try {
                    containerFor(author, body, state.poll)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    setState { it.copy(isSending = false, error = AppError.from(e, "waveCompose.send"), errorTitle = FAIL) }
                    return@launch
                }
                val wave = draftFor(author, container, body, state.poll, videoThumb)
                // A retry: the earlier broadcast may have landed with its answer lost. The chain itself says
                // (find_comments, the chain state, not hivemind): the same body is the wave, published; another body is an edit,
                // which must go without comment_options (write-once: resending them fails forever).
                val onChain = if (attempted) env.api.hive.content(author, wave.permlink)?.body else null
                // the first try is not out, or the text changed since (that is another wave): asked again before this one goes
                if (onChain == null && pollIsOver()) {
                    refusePoll()
                    return@launch
                }
                attempted = true
                if (onChain != body) {
                    // on the device before it is sent: opened again after a lost answer, the app looks for it first
                    pending = PendingPublish(wave.permlink, listOf(hashOf(body, state.poll)), env.nowMillis())
                    store()
                    val operations = if (onChain == null) wave.operations else wave.operations.filterNot { it is com.ecency.core.hive.CommentOptions }
                    // the same draft gives the same operations, so a key account's retry resends the same transaction
                    val signed = env.signing.broadcast(author, JsonArray(operations.map(OperationJson::encode)))
                    // a wave is a reply (SDK useComment: 110); an edit of one that is out earns nothing
                    env.pointActivities.recordBroadcast(author, PointActivity.content(container.author, isUpdate = onChain != null), signed)
                }
                val item = localItem(wave, container, body)
                forgetDraft(author)
                env.waves.addLocal(author, item)
                // a wave's permlink is a hash of its text: published again after a delete, it is the deleted copy itself
                env.api.posts.published(item.key)
                // RN linkVideoToHive, fire and forget: the wave is published whatever becomes of this call
                env.waves.linkVideo(author, wave.permlink, body, WavePublish.tags(WavePublish.containerTags(container.metadata.rawJson), body))
                videoModel?.close()
                videoModel = null
                draft = null
                draftBody = null
                draftContainer = null
                draftPoll = null
                attempted = false
                giveUpPhoto(attachedPhoto)
                attachedPhoto = null
                setState { WaveComposeState(username = owner, sent = item.key) }
                env.waves.sent(this@WaveComposeModel)
                env.ui.toast(SUCCESS)
                env.emit(AppEvent.WavePosted(item.key))
            } catch (e: CancellationException) {
                setState { it.copy(isSending = false) }
                throw e
            } catch (e: Exception) {
                // RN: a missing ecency.app posting authority opens the grant prompt instead of the raw error
                if (authority.asks(e, authorityRetry)) {
                    setState { it.copy(isSending = false, authorityPrompt = true) }
                    return@launch
                }
                val error = AppError.fromBroadcast(e, "waveCompose.send")
                // out of RC: the app-wide offer (top up or boost) instead of the error; the draft stays
                val offered = error.kind != ErrorKind.CANCELLED && env.offerRcIfShort(e)
                setState { it.copy(isSending = false, error = error.takeIf { err -> err.kind != ErrorKind.CANCELLED && !offered }, errorTitle = SOMETHING_WRONG) }
                offerKept()
            }
        }
    }

    private val authority = AuthorityRecovery(env)

    /**
     * The answer to [WaveComposeState.authorityPrompt]. [grant]: the guarded grant (active authority), then the
     * wave is sent once more. Otherwise ("Skip for Now", or the prompt closed) nothing is sent and the draft stays.
     */
    fun answerAuthorityPrompt(grant: Boolean) {
        if (!current.authorityPrompt) return
        setState { it.copy(authorityPrompt = false) }
        if (!grant || refuseOtherAccount()) return
        val author = owner ?: return
        setState { it.copy(isSending = true) }
        scope.launch {
            try {
                authority.grant(author)
            } catch (e: CancellationException) {
                setState { it.copy(isSending = false) }
                throw e
            } catch (e: Exception) {
                val error = AppError.fromBroadcast(e, "waveCompose.answerAuthorityPrompt")
                setState { it.copy(isSending = false, error = error.takeIf { err -> err.kind != ErrorKind.CANCELLED }, errorTitle = SOMETHING_WRONG) }
                return@launch
            }
            setState { it.copy(isSending = false) }
            send()
        }
    }

    /**
     * The container of the kept draft while the body is unchanged, that of the same wave when it is out from before the
     * app was closed (its permlink holds the container's: under the newest one it would be another wave), else the newest one.
     */
    private suspend fun containerFor(author: String, body: String, poll: PollDraft?): Post {
        // nor for one of days ago, whose container is no longer read: as after a start, it is looked for and else made anew
        if (pending?.isFresh(env.nowMillis()) == false) draft = null
        draftContainer?.let { if (draftBody == body && draft != null && draftPoll == poll) return it }
        sentBefore(body, poll)?.let { env.api.hive.content(author, it.permlink) }?.let { out ->
            return env.api.hive.post(out.parentAuthor, out.parentPermlink) ?: Post(author = out.parentAuthor, permlink = out.parentPermlink)
        }
        return env.waves.latestContainer()
    }

    private suspend fun draftFor(author: String, container: Post, body: String, poll: com.ecency.core.editor.PollDraft?, videoThumb: String?): CommentDraft {
        // RN leaves the video's thumbnail out of what identifies a wave (the poll is part of it): the kept draft is resent as it was built
        draft?.let { if (draftBody == body && draftPoll == poll && it.author == author) return it }
        val linked = mutableMapOf<String, String?>()
        for (link in WavePublish.postLinks(body)) {
            linked[link.url] = try {
                env.api.hive.post(link.author, link.permlink)?.title
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReports.quiet(e, "waveCompose.linkTitle")
                null
            }
        }
        val ratios = mutableMapOf<String, Double>()
        env.waves.imageRatios?.let { probe ->
            for (url in (WavePublish.imageUrls(WavePublish.extractUrls(body)) + listOfNotNull(videoThumb)).take(5)) {
                try {
                    probe.ratio(url)?.let { ratios[url] = it }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // not reported: an image that cannot be probed has no ratio
                    // RN resolves NaN: the ratio is written as null
                }
            }
        }
        return WavePublish.draft(
            author, container.author, container.permlink, WavePublish.containerTags(container.metadata.rawJson), body, linked, ratios,
            poll = poll, videoThumbs = listOfNotNull(videoThumb),
        ).also {
            attempted = it.permlink == sentBefore(body, poll)?.permlink
            draft = it
            draftBody = body
            draftPoll = poll
            draftContainer = container
        }
    }

    private suspend fun localItem(wave: CommentDraft, container: Post, body: String): WaveItem {
        val now = ChainTime.fromEpochSeconds(env.nowMillis() / 1000)
        val post = Post(
            author = wave.author,
            permlink = wave.permlink,
            category = container.category,
            body = body,
            metadata = PostMetadata(tags = WavePublish.tags(WavePublish.containerTags(container.metadata.rawJson), body), app = "ecency/${com.ecency.core.EcencyCore.VERSION}-mobile"),
            created = now,
            updated = now,
            depth = 1,
            parentAuthor = wave.parentAuthor,
            parentPermlink = wave.parentPermlink,
        )
        val entry = WaveEntry(post, container.author, null, now, 0, 0, hasActiveVotes = true, hasReputation = false)
        val warn = NsfwMode.of(env.prefs) == NsfwMode.WARN
        return withContext(dispatchers.render) { WaveItems.build(env, entry, wave.author, promoted = false, local = true, nsfwWarn = warn) }
    }

    companion object {
        /** [paidScope] of the wave composer. */
        const val PAID_SCOPE = "wave"

        /** RN quick post supportedActions. */
        val AI_ACTIONS = listOf("improve", "check_grammar", "summarize")
        val ACCOUNT_CHANGED: String get() = L.native.waveCompose.accountChanged
        val NO_UPLOAD: String get() = L.native.waveCompose.noUpload

        /** RN alert.success, alert.something_wrong, and the literal 'Fail' of `_submitWave`. */
        val SUCCESS: String get() = L.alert.success
        val SOMETHING_WRONG: String get() = L.alert.somethingWrong
        val FAIL: String get() = L.native.waveCompose.fail
    }
}

/** How a reel plays. */
sealed interface ShortPlayback {
    /** Not resolved yet: the poster shows. */
    data object Loading : ShortPlayback

    /** The 3Speak HLS manifest, for the platform player. */
    data class Stream(val url: String) : ShortPlayback

    /** RN's fallback: 3Speak's web player (an allowlisted embed) when the stream cannot be resolved or played. */
    data class Web(val url: String) : ShortPlayback
}

/** One reel (RN wavesReelItem). */
data class ShortItem(
    val post: Post,
    val card: PostCard,
    val video: ShortVideo,
    /** RN buildReelCaption: the human text of the title, else the body, at most 140 UTF-16 units. */
    val caption: String,
    /** The poster, or null for a plain dark frame. */
    val thumbnailUrl: String?,
) {
    val key: PostKey get() = post.key
}

data class ShortsState(
    val items: List<ShortItem> = emptyList(),
    val isLoading: Boolean = false,
    val isRefreshing: Boolean = false,
    val isLoadingMore: Boolean = false,
    val endReached: Boolean = false,
    val error: AppError? = null,
    val loaded: Boolean = false,
    val pages: Int = 0,
    /** The reel in view; the only one that may play. */
    val activeKey: PostKey? = null,
    /** The Shorts tab is the one on screen and the app is in front (RN `focused`). */
    val focused: Boolean = false,
    val playback: Map<PostKey, ShortPlayback> = emptyMap(),
    /** RN's mute button, kept for the session. */
    val muted: Boolean = false,
    /** The covered posts the reader chose to see ([MutedReveals]). */
    val revealed: Set<PostKey> = emptySet(),
) {
    /** The one reel that plays right now, or null: nothing plays off screen, nor behind its cover. */
    val playingKey: PostKey? get() = activeKey?.takeIf { key -> focused && items.none { it.key == key && isCovered(it) } }

    fun playbackOf(key: PostKey): ShortPlayback = playback[key] ?: ShortPlayback.Loading

    /**
     * An explicit reel under "Always warn": "NSFW Tap to reveal" is in place of its picture and its video, as in the
     * waves lists (RN's reels know no such setting).
     */
    fun isCovered(item: ShortItem): Boolean = item.card.isNsfw && item.key !in revealed

    /** A page follows the last reel: the next ones are on their way, or did not load. */
    val hasMorePage: Boolean get() = items.isNotEmpty() && (isLoadingMore || error != null)
}

/** RN wavesReelItem sanitizeCaptionText / buildReelCaption (golden against the RN source). */
object ShortCaption {
    private val SPEAK = Regex("""(?:[hH][tT][tT][pP][sS]?://)?(?:[pP][lL][aA][yY]\.)?3[sS][pP][eE][aA][kK]""")

    fun sanitize(value: String): String {
        var s = MarkupScan.links(value, "![") { " " }
        s = MarkupScan.links(s, address = SPEAK) { " " }
        s = MarkupScan.links(s) { it }
        s = MarkupScan.spans(s, "<", ">", " ", min = 1)
        s = stripUrls(s)
        s = s.replace("▶️", " ").replace("▶", " ")
        return Js.trim(collapse(s))
    }

    /** `/https?:\/\/\S+/gi` to a space. */
    private fun stripUrls(s: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
            val skip = when {
                Js.regionMatchesLower(s, i, "https://") -> 8
                Js.regionMatchesLower(s, i, "http://") -> 7
                else -> 0
            }
            if (skip > 0 && i + skip < s.length && !Js.isSpace(s[i + skip])) {
                i += skip
                while (i < s.length && !Js.isSpace(s[i])) i++
                sb.append(' ')
            } else {
                sb.append(s[i])
                i++
            }
        }
        return sb.toString()
    }

    /** `/\s+/g` to one space (JS whitespace). */
    private fun collapse(s: String): String {
        val sb = StringBuilder()
        var inSpace = false
        for (c in s) {
            if (Js.isSpace(c)) {
                if (!inSpace) sb.append(' ')
                inSpace = true
            } else {
                sb.append(c)
                inSpace = false
            }
        }
        return sb.toString()
    }

    fun of(title: String?, body: String?): String =
        sanitize(title.orEmpty()).ifEmpty { sanitize(body.orEmpty()) }.take(140)
}

/**
 * The Shorts reels (RN wavesReelsView over useShortsQuery): waves that embed a 3Speak video, from
 * `waves/shorts`, with RN's visibility filter and the NSFW setting of the waves lists. Exactly one reel may play,
 * [ShortsState.playingKey]: the one in view while the tab is focused, unless it is covered. The stream of a reel is
 * resolved when it becomes active, and that of a covered one when it is revealed.
 *
 * Like the waves lists it belongs to the account that loaded it and starts empty after an account change.
 */
class ShortsModel internal constructor(private val env: AppEnvironment) : StateModel<ShortsState>(ShortsState(), env.dispatchers) {
    private var pager: WavesPager? = null
    private var job: Job? = null
    private val nextPage = NextPage(scope, ::loadMore)
    private var pollJob: Job? = null
    private var generation = 0
    private var started = false
    private val resolving = mutableSetOf<PostKey>()

    fun post(key: PostKey): Post? = current.items.firstOrNull { it.key == key }?.post

    init {
        scope.launch {
            env.mutedReveals.keys.collect { keys ->
                setState { it.copy(revealed = keys) }
                current.playingKey?.let(::resolve)
            }
        }
        scope.launch {
            var previous = env.localVotes.state.value
            env.localVotes.state.drop(1).collect { local ->
                val changed = Cards.changedKeys(previous, local)
                previous = local
                if (changed.isEmpty()) return@collect
                val user = env.session.current.username
                setState { s ->
                    val items = Cards.replaceChanged(s.items, changed, { it.key }) { item ->
                        item.copy(card = Cards.withVote(item.card, item.post, user, local[item.key]))
                    }
                    if (items === s.items) s else s.copy(items = items)
                }
            }
        }
        scope.launch {
            env.events.collect { event ->
                when (event) {
                    is AppEvent.SessionChanged, AppEvent.DataWiped -> {
                        generation++
                        job?.cancel()
                        job = null
                        pager = null
                        resolving.clear()
                        setState { ShortsState(focused = it.focused, muted = it.muted, revealed = it.revealed) }
                        if (started) load(reset = true, refreshing = false)
                    }
                    is AppEvent.AuthorMuted, AppEvent.MutesLoaded ->
                        setState { s -> s.copy(items = s.items.filter { it.post.author !in env.mutedAuthors }).let(::withActive) }
                    is AppEvent.PostDeleted -> setState { s -> s.copy(items = s.items.filter { it.key != event.key }).let(::withActive) }
                    else -> {}
                }
            }
        }
    }

    /** The active reel left the list: none is active until the UI reports the one in view. */
    private fun withActive(s: ShortsState): ShortsState =
        if (s.activeKey != null && s.items.none { it.key == s.activeKey }) s.copy(activeKey = null) else s

    fun start() {
        started = true
        if (current.loaded || job?.isActive == true) return
        load(reset = true, refreshing = false)
    }

    fun refresh() {
        started = true
        load(reset = true, refreshing = current.items.isNotEmpty())
    }

    @Throws(CancellationException::class)
    suspend fun refreshAndWait() {
        refresh()
        scope.async { state.first { !it.isRefreshing && !it.isLoading } }.await()
    }

    fun loadMore() {
        val s = current
        if (nextPage.mustWait(job, reload = !s.isLoadingMore && s.items.isNotEmpty()) || s.endReached || s.error != null || !s.loaded) return
        load(reset = false, refreshing = false)
    }

    fun retry() {
        if (job?.isActive == true) return
        val reset = !current.loaded || pager == null
        load(reset = reset, refreshing = reset && current.items.isNotEmpty())
    }

    /**
     * The tab came on screen with the app in front ([focused]) or left it (another tab, another screen, the app
     * in the background or locked). Nothing plays while not focused. RN refetches every minute while mounted;
     * here only while focused.
     */
    fun setFocused(focused: Boolean) {
        setState { if (it.focused == focused) it else it.copy(focused = focused) }
        if (!focused) {
            pollJob?.cancel()
            pollJob = null
        } else {
            current.activeKey?.let(::resolve)
            if (pollJob?.isActive != true) {
                pollJob = scope.launch {
                    while (true) {
                        delay(WavesFeedModel.REFETCH_MILLIS)
                        refetchFirstPage()
                    }
                }
            }
        }
    }

    /** The reel that covers the viewport (RN: 80% visible). Its stream is resolved now. */
    fun setActive(key: PostKey?) {
        if (key != null && current.items.none { it.key == key }) return
        setState { if (it.activeKey == key) it else it.copy(activeKey = key) }
        if (key != null && current.focused) resolve(key)
    }

    /** A tap on a covered reel: it is shown here and in the lists, for this session. */
    fun reveal(key: PostKey) = env.mutedReveals.reveal(key)

    fun toggleMute() = setState { it.copy(muted = !it.muted) }

    /** The platform player could not play [key]'s stream: RN falls back to 3Speak's web player. */
    fun playbackFailed(key: PostKey) {
        val item = current.items.firstOrNull { it.key == key } ?: return
        setState { it.copy(playback = it.playback + (key to web(item))) }
    }

    private fun web(item: ShortItem): ShortPlayback = ShortPlayback.Web(WavesApi.threeSpeakWatchUrl(item.video.author, item.video.permlink))

    private fun resolve(key: PostKey) {
        val item = current.items.firstOrNull { it.key == key }?.takeUnless(current::isCovered) ?: return
        if (current.playback[key].let { it != null && it != ShortPlayback.Loading } || !resolving.add(key)) return
        val startedIn = generation
        scope.launch {
            try {
                val url = env.waves.api.threeSpeakStream(item.video.author, item.video.permlink)
                if (startedIn != generation) return@launch
                setState { it.copy(playback = it.playback + (key to (url?.let(ShortPlayback::Stream) ?: web(item)))) }
            } finally {
                resolving -= key
            }
        }
    }

    private suspend fun visible(entries: List<WaveEntry>): List<WaveEntry> {
        val bots = env.botAuthors()
        val nsfw = NsfwMode.of(env.prefs)
        val viewer = env.session.current.username
        return entries.filter { e ->
            e.video != null && e.post.author !in env.mutedAuthors && !e.post.isMuted && e.post.author !in bots &&
                !WaveNsfw.isHidden(e, nsfw, viewer) && (nsfw != NsfwMode.HIDE || !NsfwMode.isNsfw(e.post))
        }
    }

    private suspend fun build(entries: List<WaveEntry>, user: String?): List<ShortItem> {
        val warn = NsfwMode.of(env.prefs) == NsfwMode.WARN
        return dispatchers.rows(entries.distinctBy { it.post.key }, "shorts.item") { e ->
            e.video?.let { video ->
                val post = WaveItems.post(e)
                ShortItem(
                    post = post,
                    card = WaveItems.card(env, e, post, user, promoted = false, nsfwWarn = warn),
                    video = video,
                    caption = ShortCaption.of(post.title, post.body),
                    thumbnailUrl = SafeTarget.proxify(video.thumbnailUrl, env.proxyBase),
                )
            }
        }
    }

    /**
     * Reads the newest reels again, until a page holds one of the list (as [WavesFeedModel]'s refetch, and as many pages
     * at most), so that none posted in between is left out.
     */
    private suspend fun refetchFirstPage() {
        if (!current.loaded || job?.isActive == true) return
        val user = env.session.current.username
        val startedIn = generation
        val newest = WavesPager { cursor -> env.waves.api.shorts(WavesFeedParams(observer = user), cursor) }
        val shown = current.items.map { it.key }.toHashSet()
        val fresh = try {
            val read = mutableListOf<WaveEntry>()
            var pages = 0
            do {
                val page = newest.loadMore()
                read += page
                pages++
            } while (shown.isNotEmpty() && page.none { it.post.key in shown } && !newest.isEndReached && pages < WavesFeedModel.MAX_REFETCH_PAGES)
            build(visible(read), user)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ErrorReports.quiet(e, "shorts.refresh")
            return
        }
        if (startedIn != generation || job?.isActive == true) return
        val byKey = fresh.associateBy { it.key }
        setState { s ->
            val known = s.items.map { it.key }.toHashSet()
            // new reels go below the one being watched, never above it: the pager must not jump
            s.copy(items = s.items.map { byKey[it.key] ?: it } + fresh.filter { it.key !in known })
        }
        env.localVotes.retireConfirmed(fresh.map { it.post }, user)
    }

    private fun load(reset: Boolean, refreshing: Boolean) {
        job?.cancel()
        val user = env.session.current.username
        val params = WavesFeedParams(observer = user)
        if (reset) pager = null
        val activePager = pager ?: WavesPager { cursor -> env.waves.api.shorts(params, cursor) }.also { pager = it }
        setState {
            it.copy(
                isLoading = reset && !refreshing, isRefreshing = refreshing, isLoadingMore = !reset, error = null,
                items = if (reset && !refreshing) emptyList() else it.items,
            )
        }
        val startedIn = generation
        job = scope.launch {
            try {
                val items = build(visible(activePager.loadMore()), user)
                if (startedIn != generation) return@launch
                env.waves.markWaves(items.map { it.key })
                setState { s ->
                    val known = if (reset) emptySet() else s.items.map { it.key }.toHashSet()
                    val next = if (reset) items else s.items + items.filter { it.key !in known }
                    withActive(
                        s.copy(
                            items = next, isLoading = false, isRefreshing = false, isLoadingMore = false,
                            endReached = activePager.isEndReached, loaded = true, pages = if (reset) 1 else s.pages + 1,
                            playback = if (reset) emptyMap() else s.playback,
                        ),
                    )
                }
                env.localVotes.retireConfirmed(items.map { it.post }, user)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (startedIn != generation) return@launch
                if (reset) pager = null
                setState { it.copy(isLoading = false, isRefreshing = false, isLoadingMore = false, error = AppError.from(e, "shorts.load")) }
            }
        }
    }

    companion object {
        val EMPTY: String get() = L.waves.shortsEmpty
    }
}
