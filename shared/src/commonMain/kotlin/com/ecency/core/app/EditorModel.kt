package com.ecency.core.app

import com.ecency.core.api.ChainContent
import com.ecency.core.api.EcencyHttpException
import com.ecency.core.api.broadcast.BroadcastException
import com.ecency.core.api.broadcast.Comments
import com.ecency.core.api.broadcast.OperationJson
import com.ecency.core.api.ecency.RemoteDraft
import com.ecency.core.api.model.JsValue
import com.ecency.core.api.model.Post
import com.ecency.core.api.model.PostKey
import com.ecency.core.api.model.PostMetadata
import com.ecency.core.api.model.arr
import com.ecency.core.api.model.obj
import com.ecency.core.api.model.str
import com.ecency.core.api.model.stringList
import com.ecency.core.auth.AuthException
import com.ecency.core.editor.BeneficiaryRoute
import com.ecency.core.editor.BodyMerge
import com.ecency.core.editor.EditorFormats
import com.ecency.core.editor.EditorMeta
import com.ecency.core.editor.EditorTags
import com.ecency.core.editor.LinkedPost
import com.ecency.core.editor.MediaInsert
import com.ecency.core.editor.PollDraft
import com.ecency.core.editor.RewardType
import com.ecency.core.editor.Slug
import com.ecency.core.editor.TextEdit
import com.ecency.core.editor.TextSelection
import com.ecency.core.hive.ChainTime
import com.ecency.core.hive.Comment
import com.ecency.core.hive.Operation
import com.ecency.core.l10n.L
import com.ecency.core.l10n.LocaleFormat
import com.ecency.core.render.RenderHelper
import com.ecency.core.render.blocks.Block
import com.ecency.core.render.blocks.BlockParts
import com.ecency.core.render.blocks.SafeTarget
import com.ecency.core.render.js.Js
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.put
import kotlin.coroutines.cancellation.CancellationException

/** What the editor is writing (RN route params `isReply`, `isEdit`, `draftId`). */
enum class EditorKind { NEW_POST, EDIT_POST, REPLY, EDIT_REPLY }

/** How an editor session ended; the UI navigates on it. */
sealed interface EditorDone {
    /** A new post went out. [draftId] is the saved draft it came from (RN then offers to delete it). */
    data class Published(val author: String, val permlink: String, val draftId: String?) : EditorDone

    /** RN opens the drafts screen on its Schedules tab. */
    data object Scheduled : EditorDone

    data class Edited(val key: PostKey) : EditorDone

    data class Replied(val key: PostKey) : EditorDone
}

/** The community a post goes to (first tag), with what RN's posting restriction needs. */
data class EditorCommunity(val name: String, val title: String, val typeId: Int = 1, val role: String = "guest") {
    /** RN _checkCanPostToCommunity: journals (2) and councils (3) take posts from members only; guests may reply in journals. */
    fun canPost(isReply: Boolean): Boolean = when (typeId) {
        2 -> isReply || role != "guest"
        3 -> role != "guest"
        else -> true
    }
}

/** The publish button while a draft save runs. */
val SAVING_DRAFT: String get() = L.native.editor.savingDraft

data class EditorState(
    val kind: EditorKind,
    /** The account this editor belongs to; null until the session was read. It never changes afterwards. */
    val owner: String? = null,
    val loading: Boolean = true,
    val title: String = "",
    val body: String = "",
    val selection: TextSelection = TextSelection(0),
    /** Goes up whenever the model (not the keyboard) rewrote [body] or [selection]: the text field takes them over. */
    val bodyRevision: Int = 0,
    val tags: List<String> = emptyList(),
    val tagInput: String = "",
    val tagWarning: String? = null,
    val community: EditorCommunity? = null,
    val isPreview: Boolean = false,
    val preview: List<Block>? = null,
    val reward: RewardType = RewardType.DEFAULT,
    val isDefaultReward: Boolean = false,
    /** RN `moment(date).format()`, null for "Immediate". */
    val scheduledFor: String? = null,
    val reblog: Boolean = false,
    val thumbUrl: String = "",
    val description: String = "",
    /** Without the author's own row. */
    val beneficiaries: List<BeneficiaryRoute> = emptyList(),
    /** The author set the list (RN: a key in beneficiariesMap); only then is it published as is. */
    val beneficiariesExplicit: Boolean = false,
    /** The account's saved "Support Ecency" percent; null while it is not known (not read yet, or the read failed). */
    val supportPercent: Double? = null,
    val poll: PollDraft? = null,
    val draftId: String? = null,
    val isDraftSaved: Boolean = false,
    /** The server draft this editor opened could not be read, and the device had no copy of it ([showsLoadError]). */
    val draftLoadFailed: Boolean = false,
    val isDraftSaving: Boolean = false,
    val isSending: Boolean = false,
    /** Uploads still running; publishing waits for them (RN isUploading). */
    val uploading: Int = 0,
    val wordsCount: Int = 0,
    /** RN's floating "DRAFT" button: a recent remote draft can be loaded into the empty editor. */
    val recentDraftAvailable: Boolean = false,
    /** RN videoThumbs: thumbnails of the videos uploaded here, by embed address. */
    val videoThumbs: List<com.ecency.core.editor.VideoThumb> = emptyList(),
    /** A reply's parent summary, shown above the field. */
    val parentSummary: String? = null,
    /** The post being edited or replied to could not be loaded. */
    val error: AppError? = null,
    /**
     * The post was already published by an earlier attempt and the text changed since: the UI asks "Update it, or
     * publish this as a new post?" and answers with [EditorModel.resolvePublishConflict].
     */
    val publishConflict: Boolean = false,
    /** With [publishConflict]: what is on chain under that link is not what was sent from here (edited elsewhere). */
    val conflictChangedElsewhere: Boolean = false,
    /**
     * Scheduling needs ecency.app in the account's posting authority and it is not there: the UI asks before the
     * app changes the account ([EditorModel.confirmPostingGrant]); the grant then needs the active key.
     */
    val grantPrompt: Boolean = false,
    /**
     * RN RcPrecheckBanner: the account's resource credits look too low for what is written ("This post may be too
     * large to publish"). Advice only: it never blocks the submit, and a tap opens the same offer a failed
     * broadcast raises ([EditorModel.showRcOffer], [RcOfferModel]).
     */
    val rcWarning: Boolean = false,
    /** RN's quest chip above the toolbar of a new post ("Daily post 0/1 ..."); null when there is none to show. */
    val questChip: String? = null,
    /**
     * RN's "Enable Faster Posting" prompt before a wallet or token account publishes without ecency.app in its
     * posting authority; answered with [EditorModel.answerAuthorityPrompt].
     */
    val authorityPrompt: Boolean = false,
    /**
     * The poll would be over when the post goes out (a template's or an old draft's, or one planned for later): nothing
     * is sent, the UI says so and opens the poll sheet with [pollToEdit].
     */
    val pollEnded: Boolean = false,
    /** Nothing uploads any more, but the text still holds an "Uploading..." where a picture was to go: publishing asks. */
    val uploadUnfinished: Boolean = false,
    /** An edit has an unsaved copy made from an older version of the post: the UI asks "Restore unsaved changes?". */
    val recoveryAvailable: Boolean = false,
    /** The device refused to store the local draft: the text only lives in memory right now. */
    val localSaveFailed: Boolean = false,
    val done: EditorDone? = null,
) {
    val isReply: Boolean get() = kind == EditorKind.REPLY || kind == EditorKind.EDIT_REPLY
    val isEdit: Boolean get() = kind == EditorKind.EDIT_POST || kind == EditorKind.EDIT_REPLY

    val canPostToCommunity: Boolean get() = community?.canPost(isReply) != false

    /** RN _handleIsFormValid. */
    val isFormValid: Boolean
        get() = if (isReply) {
            canPostToCommunity && body.isNotEmpty()
        } else {
            canPostToCommunity && title.isNotEmpty() && title.length < 255 && body.isNotEmpty() && tags.size <= EditorTags.MAX_TAGS
        }

    /**
     * Not while a draft save is in flight (RN #3527): a server draft created after the publish would outlive it,
     * so publishing waits for the save to land (the save itself is refused while sending).
     */
    /** The editor's load failed: the screen shows the error with Retry ([EditorModel.retryLoad]) in place of the editor. */
    val showsLoadError: Boolean get() = error != null && owner != null && body.isEmpty() && (kind != EditorKind.NEW_POST || draftLoadFailed)

    val canSubmit: Boolean get() = isFormValid && !isSending && !isDraftSaving && uploading == 0 && !loading && owner != null

    /** When the post goes out: the planned time, else [nowMillis]. */
    private fun publishMillis(nowMillis: Long): Long = scheduledFor?.let(EditorMeta::isoMillis) ?: nowMillis

    /** The attached poll (one without a question is not published) would be over when the post goes out. */
    internal fun pollIsOver(nowMillis: Long): Boolean = poll?.let { it.title.isNotEmpty() && it.isOverAt(publishMillis(nowMillis)) } == true

    /** What the poll sheet opens with: the attached poll, with a new end when it would be over by the time the post goes out. */
    fun pollToEdit(nowMillis: Long): PollDraft? = poll?.renewed(publishMillis(nowMillis))

    /** RN basic_header.update / reply / schedule / publish. */
    val submitLabel: String
        get() = when {
            // the button waits for a draft save in flight (canSubmit): it says why (review L9)
            isDraftSaving && !isSending -> SAVING_DRAFT
            isEdit -> L.newsletter.update
            isReply -> L.chats.reply
            scheduledFor != null -> L.transfer.schedule
            else -> L.editor.publish
        }

    /**
     * Who gets a share of the reward beside the author: what Post options shows, prices and publishes. [beneficiaries]
     * with the video service's share of a body with its video, and the saved Ecency support while the author set no list
     * (RN showed only the list and added the two when publishing).
     */
    val routes: List<BeneficiaryRoute>
        get() {
            val list = EditorMeta.enforceThreeSpeakBeneficiary(beneficiaries, body)
            return if (beneficiariesExplicit || owner == EditorMeta.ECENCY_SUPPORT_ACCOUNT) list else EditorMeta.injectEcencySupport(list, supportPercent ?: 0.0)
        }

    /** The list the author's own change starts from: what is shown, without a share that only the video in the body asks for. */
    internal val ownRoutes: List<BeneficiaryRoute>
        get() = routes.filter { it.account != EditorMeta.THREESPEAK_ACCOUNT || beneficiaries.any { own -> own.account == it.account } }

    /** 10000 minus the others (RN's "weight correction"). */
    val authorWeight: Int get() = (EditorMeta.MAX_TOTAL_WEIGHT - routes.sumOf { it.weight }).coerceAtLeast(0)

    /** Image urls of the body, for the thumbnail row. */
    val images: List<String> get() = (EditorMeta.extractImageUrls(body) + videoThumbUrls).distinct()

    /** What the thumbnail row draws for [address], one of [images]: the image server's small picture of it. */
    fun thumbPicture(address: String, proxyBase: String): String? = SafeTarget.proxify(address, proxyBase, 288, 288)

    /** RN collectVideoThumbUrls: thumbnails of the videos that are still in the body. */
    val videoThumbUrls: List<String> get() = EditorMeta.collectVideoThumbUrls(videoThumbs, body)

    val supportsEcency: Boolean get() = routes.any { EditorMeta.isEcencySupport(it.account) }

    /** RN: a reply (not an edit) too short to earn points shows the hint under the field. */
    val showsShortReplyHint: Boolean get() = kind == EditorKind.REPLY && Quests.showsShortHint(owner, false, body)
}

object EditorLoadCopy {
    /** The button under a post or reply the editor could not load (RN alert.retry). */
    val RETRY: String get() = L.dappBrowser.retry
}

/** What opens an editor. Only plain ids: the saved navigation never carries a title or a body. */
data class EditorArgs(
    val kind: EditorKind,
    /** The post to edit, or the parent of a reply. */
    val author: String = "",
    val permlink: String = "",
    val draftId: String = "",
    /** A template draft to start a new post from. */
    val templateId: String = "",
    val community: String = "",
    val tags: List<String> = emptyList(),
    /** The discussion a reply shows in (the parent itself when empty). */
    val rootAuthor: String = "",
    val rootPermlink: String = "",
    /**
     * A new post started from staged content (the year recap's Publish, [AppEnvironment.stagePostPrefill]): its own
     * draft slot ([LocalDrafts.STAGED]), also after process death, when the staged content was taken long ago.
     */
    val staged: Boolean = false,
)

/**
 * The RN editor (screens/editor) as one state holder: new post, edit, reply, edit reply.
 *
 * - It belongs to the account that opened it ([EditorState.owner]). Every save and broadcast names that
 *   account, and [submit] refuses when another account is signed in by then.
 * - Text is never lost: every change lands in [LocalDrafts] 300 ms later and at once in [flush] (background,
 *   leaving); a failed publish keeps everything.
 * - A publish is sent once: the permlink of the first attempt is kept (also on disk) with a hash of what was
 *   sent ([PendingPublish]), and a retry first asks the chain for that post ([PendingCheck]). On chain and the
 *   same as the editor: published, nothing is sent. On chain and the editor holds something else: the user is
 *   asked whether to update that post or publish a new one; it is never edited silently. A post under that
 *   permlink whose content was not sent from here is left alone. Clearing the editor, opening another draft or
 *   a day passing forgets the pending publish.
 */
class EditorModel internal constructor(private val env: AppEnvironment, val args: EditorArgs) :
    StateModel<EditorState>(EditorState(args.kind), env.dispatchers), AiTextTarget {

    override val aiOwner: String? get() = current.owner

    override val aiText: String get() = current.body

    override val aiActions: List<String> get() = AiAssistModel.ACTIONS

    override val tagsFull: Boolean get() = current.tags.size >= EditorTags.MAX_TAGS


    /** The post being edited, or a reply's parent. */
    private var post: Post? = null
    private var recentDraft: RemoteDraft? = null
    private var saveJob: Job? = null
    private var previewJob: Job? = null
    private var dirty = false

    /** This editor's local save is being written ([saveLocal] cleared [dirty] before it). */
    private var savingLocal = false

    /** Sends this editor started: a draft read again during one is not applied. */
    private var sendsStarted = 0

    /** An edit left without saving ([leave]): its recovery copy is deleted and never written again. */
    private var discarded = false
    private var published = false
    private var pending: PendingPublish? = null

    /** The answer to [EditorState.publishConflict] for the submit that follows: true update, false publish as new. */
    private var conflictChoice: Boolean? = null
    private var recoveryCopy: LocalDraft? = null
    private var draftMeta: JsonObject? = null

    /** RN fields.aiTools: disclosures earned in this editor; only ever added to. */
    private var aiTools = setOf<String>()

    /** RN cleanAiTools({...base, ...fields.aiTools}): what [base] (a draft's or the post's own) discloses plus this session's. */
    private fun aiToolsValue(base: JsValue?): JsValue.Obj? {
        val merged = (EditorMeta.cleanAiTools(base) ?: JsValue.Obj())
        aiTools.forEach { merged[it] = JsValue.Bool(true) }
        return EditorMeta.cleanAiTools(merged)
    }

    /**
     * Which editor a paid request belongs to: the place of its text (a staged post's is its own). When a new post
     * becomes a saved draft its requests go along ([PaidIntents.move]), so the draft opened again finds them.
     */
    override val paidScope: String get() = slot

    /** The photos taken here that are not in the text yet ([KeptPhotos]): leaving without them gives them up. */
    internal val unsentPhotos = mutableSetOf<String>()

    /** Those whose address (the value) got into the text: they go once a text with it is kept, on the device or on chain. */
    internal val placedPhotos = mutableMapOf<String, String>()

    private fun textKept(owner: String, body: String) {
        val inIt = placedPhotos.filterValues { it in body }.keys.toSet()
        placedPhotos -= inIt
        env.keptPhotos.dropLater(owner, inIt)
    }

    private fun hasText(s: EditorState): Boolean =
        s.owner != null && !s.loading && !s.draftLoadFailed && !s.recoveryAvailable && (args.kind == EditorKind.NEW_POST || post != null)

    /** The text to write in was read and nothing is asked about it ("Restore ...?"): what is put in now stays in. */
    internal val hasItsText: Boolean get() = hasText(current)

    /** Waits for [hasItsText]; the account whose text it is. */
    internal suspend fun textIsThere(): String = state.first(::hasText).owner!!

    /** What opens this editor again where it is now, after the process ended: a new post that was saved opens as its draft. */
    val reopenArgs: EditorArgs
        get() = current.draftId?.takeIf { it != args.draftId }?.let { EditorArgs(EditorKind.NEW_POST, draftId = it) } ?: args

    /** RN _handleAiToolUsed. */
    private fun aiToolUsed(key: String) {
        if (key in LocalDraft.AI_TOOLS) aiTools = aiTools + key
    }

    /** The disclosures that would be published right now (tests, the UI's note). */
    val disclosedAiTools: Set<String> get() = aiTools
    private var started = false
    private var originalTitle = ""
    private var originalBody = ""

    /** Started from staged content ([LocalDrafts.STAGED]): set as [start] takes it, never changed after. */
    private var staged = false

    /** A staged editor that opened its slot's unconfirmed publish instead of the staged content ([loadNewPost]). */
    private var stagedReopened = false

    /** [edits] once the staged content was in: while they are the same, the author changed nothing ([LocalDraft.asStaged]). */
    private var stagedEdits = -1

    /** [start] took staged content now (false: a staged editor restored after process death, nothing staged any more). */
    private var took = false

    /** The staged content [start] took, kept for "Retry" after its slot could not be read (it is taken only once). */
    private var prefillTaken: PostPrefill? = null

    /** [start] asked for staged content: Retry asks no more, so it never takes what was staged for another editor. */
    private var prefillAsked = false

    /**
     * The id-less new post's slot: the unfinished post's, or its own of a staged post, one started from a template, or
     * one written after [clear] emptied the editor of a saved draft.
     */
    private val newSlot: String
        get() = when {
            staged -> LocalDrafts.STAGED
            args.templateId.isNotEmpty() -> LocalDrafts.template(args.templateId)
            args.draftId.isNotEmpty() -> LocalDrafts.cleared(args.draftId)
            else -> LocalDrafts.NEW_POST
        }

    private val slot: String
        get() = when (args.kind) {
            EditorKind.NEW_POST -> current.draftId?.let(LocalDrafts::draft) ?: newSlot
            EditorKind.REPLY -> LocalDrafts.reply(args.author, args.permlink)
            EditorKind.EDIT_POST, EditorKind.EDIT_REPLY -> LocalDrafts.edit(args.author, args.permlink)
        }

    /** The running load of [start] (a [retryLoad] never overlaps it). */
    private var loadJob: Job? = null

    fun start() {
        if (started) {
            // its screen shows again (a screen it opened, such as a post from its preview, was closed)
            readReplyAgain()
            return
        }
        started = true
        // a staged post (a recap) goes to a plain new post only, never a saved draft or a template, and is taken now
        val prefill = if (prefillAsked) {
            prefillTaken
        } else if (args.kind == EditorKind.NEW_POST && args.draftId.isEmpty() && args.templateId.isEmpty()) {
            env.takePostPrefill(env.session.current.username)
        } else {
            null
        }
        prefillAsked = true
        prefillTaken = prefill
        // set here, before anything can read the slot or [paidScope]: a clean editor of its own, the unfinished new
        // post stays as it is for the next plain one
        staged = args.staged || prefill != null
        took = prefill != null
        loadJob = scope.launch {
            env.session.awaitLoaded()
            // at the first start the default reward may still be on its way from the RN app
            env.settings.awaitLegacyImport()
            val owner = env.session.current.username
            if (owner == null) {
                setState { it.copy(loading = false, error = AppError(ErrorKind.AUTH, L.native.editor.pleaseSignInFirst, false)) }
                return@launch
            }
            setState { it.copy(owner = owner, reward = defaultReward() ?: RewardType.DEFAULT, isDefaultReward = defaultReward() != null) }
            try {
                when (args.kind) {
                    EditorKind.NEW_POST -> {
                        loadNewPost(owner)
                        if (!stagedReopened) prefill?.takeIf { it.owner == owner }?.let {
                            applyPrefill(it)
                            stagedEdits = edits
                        }
                    }
                    EditorKind.EDIT_POST, EditorKind.EDIT_REPLY -> loadEdit(owner)
                    EditorKind.REPLY -> loadReply(owner)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                setState { it.copy(error = AppError.from(e, "editor.start")) }
            }
            setState { s -> s.copy(loading = false, wordsCount = EditorMeta.wordsCount(s.body), tagWarning = EditorTags.warning(s.tags)) }
            loadSupportPercent(owner)
            loadQuestChip(owner)
            loadRc(owner)
        }
    }

    /**
     * One composer per reply (#3755): a reply editor whose screen shows again reads the shared draft again, so a
     * quick reply saved while it was under another screen is what it continues, and its next save never writes its
     * older copy over that. Typing here not saved yet is kept, as are a load, a send or an upload under way.
     */
    private fun readReplyAgain() {
        if (args.kind != EditorKind.REPLY) return
        val owner = current.owner ?: return
        scope.launch {
            if (!mayReadReplyAgain()) return@launch
            val before = current.body
            val pendingBefore = pending
            val sendsBefore = sendsStarted
            // a read that failed is no deleted draft: what is shown, and its pending send, stay
            val local = env.localDrafts.read(owner, slot).getOrElse { return@launch }
            // typing or a send may have started during the read, or typing saved by its autosave meanwhile, or a send
            // that ran and failed meanwhile left its permlink (never replaced by the older read; counted, since a send of the
            // same text again keeps the same pending record)
            if (!mayReadReplyAgain() || current.body != before || pending !== pendingBefore || sendsStarted != sendsBefore) return@launch
            pending = local?.pending
            val body = local?.let { com.ecency.core.api.waves.WavePublish.body(it.body, it.replyImage) }.orEmpty()
            if (body == current.body) return@launch
            setState { it.copy(body = body, selection = TextSelection(body.length), bodyRevision = rewriting(it), wordsCount = EditorMeta.wordsCount(body)) }
            if (current.isPreview) setPreview(true)
        }
    }

    private fun mayReadReplyAgain(): Boolean {
        val s = current
        return !s.loading && !s.isSending && s.uploading == 0 && s.error == null && !published && !dirty && !savingLocal
    }

    /** "Retry" after the post or reply to load could not be read: the editor loads again (nothing was shown yet). */
    fun retryLoad() {
        val s = current
        if (s.loading || s.error == null || s.body.isNotEmpty() || (s.kind == EditorKind.NEW_POST && !s.draftLoadFailed)) return
        // the editor's account only (another one signed in meanwhile: the screen goes with the account change)
        if (s.owner == null || env.session.current.username != s.owner) return
        // what the failed load still runs (its side reads) ends first: two loads never overlap
        loadJob?.cancel()
        started = false
        setState { it.copy(error = null, loading = true, draftLoadFailed = false) }
        start()
    }

    // ---- loading ----

    /**
     * A device copy as [loadNewPost] and [loadReply] open it: one the storage could not read may hold a publish record,
     * so it is the load error with Retry ([draftLoadFailed]: nothing saved over it), never an empty editor that
     * autosaves over it; one that holds no draft (a corrupt file) counts as none, or Retry would fail for good.
     */
    private suspend fun readOrFail(owner: String, slot: String): LocalDraft? =
        env.localDrafts.readRaw(owner, slot).getOrElse { e ->
            setState { it.copy(draftLoadFailed = true) }
            throw e
        }?.let(LocalDraft::decode)

    private suspend fun loadNewPost(owner: String) {
        if (args.draftId.isNotEmpty() || args.templateId.isNotEmpty()) {
            // what was written from the template, or after the draft's editor was cleared, and is not saved online yet
            // comes first: the screen was built again (the app lock, a new process), or that post was left without a
            // connection. RN and web start over
            val written = readOrFail(owner, newSlot)?.takeIf { it.hasContent }
            if (written != null) {
                applyLocal(written)
                return
            }
        }
        if (args.draftId.isNotEmpty()) {
            setState { it.copy(draftId = args.draftId) }
            // a device copy the storage could not read may hold a publish record: the load error with Retry, never the
            // server text over it; one that holds no draft (a corrupt file) counts as none, or Retry would fail for good
            val local = readOrFail(owner, LocalDrafts.draft(args.draftId))
            val remote = try {
                env.editorApi.draftById(owner, args.draftId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReports.quiet(e, "editor.loadDraft")
                // #3802: nothing to show (no device copy with a body): the load error with Retry, never an empty
                // editor that leaving saves over the draft; and never a copy that lacks its shares and poll ([applyLocalOver])
                if (local == null || local.body.isEmpty() || local.draftId == null) {
                    setState { it.copy(draftLoadFailed = true) }
                    throw e
                }
                null
            }
            // RN _getStorageDraft: the local copy wins when it is newer than the remote draft and has a body
            val remoteMillis = remote?.let { EditorMeta.isoMillis(it.modified) ?: EditorMeta.isoMillis(it.modified + "Z") } ?: 0
            if (local != null && localWins(local, remoteMillis)) applyLocalOver(remote, owner, local) else if (remote != null) applyRemoteKeepingPending(remote, owner, local)
            return
        }
        if (args.templateId.isNotEmpty()) {
            val template = try {
                env.editorApi.allDrafts(owner).firstOrNull { it.id == args.templateId }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReports.quiet(e, "editor.loadTemplate")
                null
            }
            if (template != null) {
                // a template starts a NEW post: no draft id, and its template marks stay behind
                // not kept on the device before something is changed: until then it is the template, not a post
                applyRemote(template, owner, asTemplate = true)
                env.ui.toast(L.templates.applied)
            } else {
                env.ui.toast(L.alert.fail)
            }
            return
        }
        // staged content starts clean: no unfinished post restored, no recent draft offered. Unless its own slot holds a
        // publish that may have gone out: that post opens again, so a retry finds it instead of sending it twice; or a
        // text its author worked on that never reached the server: that is what goes on
        // A staged editor restored after process death (nothing staged now) opens its slot as it was left.
        if (staged) {
            // a read the storage refused is no empty slot: the load error with Retry, never the staged text (and its
            // autosave) over a publish that may have gone out. What is stored but no draft holds no record either: the
            // staged text replaces it, or Retry would fail the same way for good.
            val own = readOrFail(owner, LocalDrafts.STAGED)?.takeIf { it.hasContent }
            val unconfirmed = own?.pending?.isFresh(env.nowMillis()) == true
            val unsaved = own != null && own.pending == null && !own.asStaged
            if (own != null && (!took || unconfirmed || unsaved)) {
                applyLocal(own)
                if (own.asStaged) stagedEdits = edits
                stagedReopened = true
            } else if (!took) {
                // restored with its slot gone (it was saved as a draft, and the route has no draft id): the latest draft
                // is offered, as for a plain new post
                offerRecentDraft(owner)
            }
            return
        }
        val local = readOrFail(owner, LocalDrafts.NEW_POST)
        if (local != null && local.updated > 0 && local.hasContent) {
            applyLocal(local)
            return
        }
        val tags = (listOfNotNull(args.community.takeIf { it.isNotEmpty() }) + args.tags).distinct()
        setState { it.copy(tags = tags) }
        tags.firstOrNull()?.takeIf(EditorTags::isCommunity)?.let { loadCommunity(it, owner) }
        offerRecentDraft(owner)
    }

    /** RN _fetchDraftsForComparison: offer the most recent remote draft (never a template) to the empty editor. */
    private fun offerRecentDraft(owner: String) {
        scope.launch {
            val drafts = try {
                env.editorApi.allDrafts(owner).filterNot { it.isTemplate }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReports.quiet(e, "drafts.recent")
                emptyList()
            }
            recentDraft = drafts.maxByOrNull { EditorMeta.isoMillis(it.modified) ?: EditorMeta.isoMillis(it.modified + "Z") ?: 0 }
            if (recentDraft != null) setState { s -> s.copy(recentDraftAvailable = s.title.isEmpty() && s.body.isEmpty() && s.tags.isEmpty()) }
        }
    }

    /** RN's "DRAFT" button: the most recent remote draft goes into the still empty editor. */
    fun loadRecentDraft() {
        val draft = recentDraft ?: return
        val owner = current.owner ?: return
        if (!current.recentDraftAvailable) return
        pending = null
        setState { it.copy(recentDraftAvailable = false) }
        val editsBefore = edits
        scope.launch {
            // a device copy the storage could not read may hold a publish record: never the server text over it; the
            // draft stays offered (one that holds no draft counts as none)
            val local = env.localDrafts.readRaw(owner, LocalDrafts.draft(draft.id)).getOrElse {
                // not that draft's editor (an edit meanwhile is no edit of it, and saves as a new one); offered again
                // only to the editor not edited meanwhile
                setState { s -> s.copy(recentDraftAvailable = edits == editsBefore) }
                env.ui.toast(L.alert.fail)
                return@launch
            }?.let(LocalDraft::decode)
            // edited meanwhile (a word, a half typed tag, text typed and deleted): that stays, as a post of its own, and
            // the draft goes into no editor over it
            if (edits != editsBefore) return@launch
            // that draft's editor from here on (not before: an autosave during the read wrote no copy of it)
            setState { it.copy(draftId = draft.id) }
            val remoteMillis = EditorMeta.isoMillis(draft.modified) ?: EditorMeta.isoMillis(draft.modified + "Z") ?: 0
            if (local != null && localWins(local, remoteMillis)) applyLocalOver(draft, owner, local) else applyRemoteKeepingPending(draft, owner, local)
        }
    }

    /**
     * The server draft over an older device copy, keeping that copy's record of a publish that may have gone out: the
     * draft was saved from the editor that sent it ([saveRemote] keeps the record with it), and the server's time says
     * nothing about it (a phone clock behind the server's). The pending check compares what the chain holds.
     */
    private suspend fun applyRemoteKeepingPending(draft: RemoteDraft, owner: String, local: LocalDraft?) {
        applyRemote(draft, owner, keepPending = local?.pending?.takeIf { it.isFresh(env.nowMillis()) })
    }

    /**
     * RN _getStorageDraft: the device copy of a server draft wins when it has a body and is newer; one a save answered
     * behind ([LocalDraft.aheadOfServer], #3802) wins whatever it holds (cleared included) and whatever the clocks say.
     */
    private fun localWins(local: LocalDraft, remoteMillis: Long): Boolean =
        local.aheadOfServer || (local.body.isNotEmpty() && remoteMillis < local.updated)

    /**
     * The newer device copy over its server draft ([draft], null when it is gone). A copy of the RN app says nothing of
     * the AI help the draft discloses; one brought over before its shares and poll came along ([LocalDraft.draftId] is
     * null) nothing of those either: the server draft's stand, or publishing would pay the author alone.
     */
    private suspend fun applyLocalOver(draft: RemoteDraft?, owner: String, local: LocalDraft) {
        val meta = draft?.let(::metaOf)
        draftMeta = meta
        applyLocal(
            if (local.draftId != null) local
            else local.copy(beneficiaries = local.beneficiaries ?: LocalDraft.routesOf(meta, owner).ifEmpty { null }, poll = local.poll ?: meta?.get("poll").obj()?.let(LocalDraft::pollOf)),
        )
    }

    private fun metaOf(draft: RemoteDraft): JsonObject? = runCatching { Json.parseToJsonElement(draft.metaJson) }.getOrNull().obj()

    private suspend fun applyLocal(local: LocalDraft) {
        aheadOfServer = local.aheadOfServer
        val (body, caret) = EditorFormats.sweepPlaceholders(local.body, local.caret)
        pending = local.pending
        aiTools = local.aiTools.toSet()
        setState { s ->
            s.copy(
                title = local.title, body = body, tags = local.tags, selection = TextSelection((caret ?: body.length).coerceIn(0, body.length)),
                bodyRevision = rewriting(s), reward = local.reward ?: s.reward, description = local.description, thumbUrl = local.thumbUrl,
                beneficiaries = local.beneficiaries.orEmpty(), beneficiariesExplicit = local.beneficiaries != null, poll = local.poll,
                scheduledFor = local.scheduledFor, reblog = local.reblog, draftId = local.draftId ?: s.draftId, videoThumbs = local.videoThumbs,
            )
        }
        local.tags.firstOrNull()?.takeIf(EditorTags::isCommunity)?.let { loadCommunity(it, current.owner ?: return) }
    }

    /** RN _getStorageDraft + _loadMeta (and _applyTemplateDraft): a server draft into the editor. */
    private suspend fun applyRemote(draft: RemoteDraft, owner: String, asTemplate: Boolean = false, keepPending: PendingPublish? = null) {
        val meta = metaOf(draft)
        draftMeta = meta
        // a server draft is other content than whatever was sent from this editor before, unless its device copy kept
        // that record ([applyRemoteKeepingPending]); set before the text shows and anything here waits
        pending = keepPending
        val (body, _) = EditorFormats.sweepPlaceholders(draft.body, null)
        val routes = LocalDraft.routesOf(meta, owner)
        setState { s ->
            s.copy(
                title = draft.title, body = body, tags = draft.tags, selection = TextSelection(body.length), bodyRevision = rewriting(s),
                draftId = if (asTemplate) null else draft.id,
                thumbUrl = meta?.get("image").stringList().firstOrNull().orEmpty(),
                reward = meta?.str("rewardType")?.let(RewardType::ofKey) ?: s.reward,
                description = meta?.str("description").orEmpty(),
                beneficiaries = routes, beneficiariesExplicit = routes.isNotEmpty(),
                poll = meta?.get("poll").obj()?.let(LocalDraft::pollOf)?.let { poll ->
                    if (asTemplate) poll.startedAgain(EditorMeta.isoMillis(draft.created) ?: EditorMeta.isoMillis(draft.created + "Z"), env.nowMillis()) else poll
                },
                isDraftSaved = !asTemplate,
                videoThumbs = EditorMeta.restoreVideoThumbs(body, meta?.get("image").stringList()),
            )
        }
        draft.tags.firstOrNull()?.takeIf(EditorTags::isCommunity)?.let { loadCommunity(it, owner) }
    }

    /** The post being edited came from this device's copy of a just-published or just-edited post ([loadEdit]). */
    private var openedFromLocal = false

    private suspend fun loadEdit(owner: String) {
        val p = env.api.posts.getPost(args.author, args.permlink, owner, refresh = true)
            ?: throw AppException(AppError(ErrorKind.NOT_FOUND, L.native.editor.fetchFailed, true))
        if (p.author != owner) throw AppException(AppError(ErrorKind.AUTH, L.native.editor.youCanOnlyEdit, false))
        // the notice that stands for its text would be saved over it
        if (p.isTakenDown) throw AppException(AppError(ErrorKind.NOT_FOUND, L.native.reading.postTakenDown, false))
        post = p
        openedFromLocal = env.api.posts.localPost(p.key)?.let { it.updated == p.updated } == true || env.api.posts.isEditedCopy(p)
        if (p.depth > 0) setState { it.copy(kind = EditorKind.EDIT_REPLY) }
        originalTitle = p.title
        originalBody = p.body
        setState { s ->
            s.copy(
                title = p.title, body = p.body, tags = p.metadata.tags, selection = TextSelection(p.body.length), bodyRevision = rewriting(s),
                thumbUrl = p.metadata.images.firstOrNull().orEmpty(),
            )
        }
        // a recovery copy (the app died mid-edit) that actually differs from the post
        val recovery = env.localDrafts.load(owner, slot)?.takeIf { it.body.isNotEmpty() && (it.body != p.body || (p.depth == 0 && it.title != p.title)) } ?: return
        recoveryCopy = recovery
        // made from this very version of the post: it is the user's own unfinished edit. Made from an older
        // version (the post was edited elsewhere since): never applied silently, it would revert those edits.
        if (recovery.baseUpdated == p.updated) restoreRecovery() else setState { it.copy(recoveryAvailable = true) }
    }

    /** "Restore unsaved changes?" answered yes (or the copy was made from this version of the post). */
    fun restoreRecovery() {
        val copy = recoveryCopy ?: return
        recoveryCopy = null
        change { s ->
            s.copy(
                title = if (s.kind == EditorKind.EDIT_POST) copy.title else s.title, body = copy.body, tags = copy.tags.ifEmpty { s.tags },
                selection = TextSelection(copy.body.length), bodyRevision = rewriting(s), wordsCount = EditorMeta.wordsCount(copy.body), recoveryAvailable = false,
            )
        }
    }

    /** "Restore unsaved changes?" answered no: the copy is dropped. */
    fun discardRecovery() {
        recoveryCopy = null
        setState { it.copy(recoveryAvailable = false) }
        val owner = current.owner ?: return
        val key = slot
        if (!dirty) env.background.launch { env.localDrafts.delete(owner, key) }
    }

    /**
     * The text the reply editor's account tile carried here ([ReplyAccountHandoff]): taken once, before anything
     * can fail, and kept by this editor only, so a load that failed and is retried ([retryLoad]) still has it while
     * no other editor can ever take it.
     */
    private var carried: String? = null
    private var carriedTaken = false

    private suspend fun loadReply(owner: String) {
        if (!carriedTaken) {
            carriedTaken = true
            carried = env.replyHandoff.takeBody(args)
        }
        val p = env.api.posts.getPost(args.author, args.permlink, owner)
            ?: throw AppException(AppError(ErrorKind.NOT_FOUND, L.native.editor.fetchFailed, true))
        post = p
        val summary = withContext(dispatchers.render) { RenderHelper(env.proxyBase).postBodySummary(p.body, 150) }
        val local = readOrFail(owner, slot)
        pending = local?.pending
        // the reply editor's account tile switched accounts: the text carries over, unless this account has its own draft
        val handed = carried?.takeIf { local?.body.isNullOrEmpty() }
        carried = null
        // the quick reply's image (kept apart in the shared slot) continues in the body, as its expand writes it
        val body = handed ?: local?.let { com.ecency.core.api.waves.WavePublish.body(it.body, it.replyImage) }.orEmpty()
        setState { s -> s.copy(parentSummary = summary, body = body, selection = TextSelection(body.length), bodyRevision = rewriting(s)) }
        if (handed != null) markChanged()
    }

    private suspend fun loadCommunity(name: String, owner: String) {
        val c = try {
            env.communityApi.community(name, owner)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ErrorReports.quiet(e, "editor.community")
            null
        } ?: return
        setState { s -> if (s.tags.firstOrNull() == name) s.copy(community = EditorCommunity(c.name, c.title, c.typeId, c.observerRole ?: "guest")) else s }
    }

    private suspend fun loadSupportPercent(owner: String) {
        if (current.isReply || current.isEdit || owner == EditorMeta.ECENCY_SUPPORT_ACCOUNT) return
        val percent = try {
            env.editorApi.supportSettings(owner)?.beneficiaryPercent
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ErrorReports.quiet(e, "editor.supportPercent")
            null
        } ?: return
        setState { it.copy(supportPercent = percent) }
    }

    /** RN: the quests query runs for new posts only; the chip stays away once closed in this run of the app. */
    private suspend fun loadQuestChip(owner: String) {
        if (args.kind != EditorKind.NEW_POST || owner in env.dismissedQuestChips) return
        val chip = QuestChip.load(env, owner)?.takeIf { it.visible } ?: return
        setState { if (owner in env.dismissedQuestChips) it else it.copy(questChip = chip.text) }
    }

    fun dismissQuestChip() {
        current.owner?.let { env.dismissedQuestChips += it }
        setState { it.copy(questChip = null) }
    }

    private var authorityAnswered = false
    private var authorityGrant = false

    /** "Grant Permission" ([grant]) or "Skip for Now": either way the submit runs again; a skip remembers nothing (RN). */
    fun answerAuthorityPrompt(grant: Boolean) {
        if (!current.authorityPrompt) return
        authorityAnswered = true
        authorityGrant = grant
        setState { it.copy(authorityPrompt = false) }
        submit()
    }

    /** The prompt was closed without an answer: RN continues the submit as with a skip. */
    fun dismissAuthorityPrompt() = answerAuthorityPrompt(false)

    private class AuthorityPromptNeeded : Exception()

    /** RN shouldPromptPostingAuthority, asked once per submit; a failed lookup never blocks publishing. */
    private suspend fun postingAuthorityStep(owner: String) {
        val answered = authorityAnswered
        val grant = authorityGrant
        authorityAnswered = false
        authorityGrant = false
        if (answered && !grant) return
        val account = env.accounts.vaultAccount(owner) ?: return
        if (!PostingAuthorityPrompt.usesWalletOrToken(account)) return
        val authorities = try {
            env.chain.authorities(owner)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ErrorReports.quiet(e, "editor.authorities")
            null
        } ?: return
        if (authorities.grantsPostingTo()) return
        if (!answered) throw AuthorityPromptNeeded()
        // RN onError: a failed grant aborts this submit
        grantPostingAuthority(owner, authorities)
        env.ui.toast(PostingAuthorityPrompt.GRANTED)
    }

    private fun defaultReward(): RewardType? = env.prefs.getString(PREF_DEFAULT_REWARD)?.let(RewardType::ofKey)

    // ---- fields ----

    private fun change(transform: (EditorState) -> EditorState) {
        // nothing is written while a draft that could not be read is on its load error (#3802)
        if (current.isSending || current.draftLoadFailed) return
        setState { transform(it).copy(isDraftSaved = false, recentDraftAvailable = false) }
        markChanged()
    }

    // ---- resource credit precheck (RN RcPrecheckBanner, SDK estimateRcPrecheck) ----

    private var rcAccount: JsonObject? = null
    private var rcStats: JsonObject? = null
    private var rcJob: Job? = null
    private var rcReplyPermlink: String? = null

    /** `rc_api.find_rc_accounts` and `get_rc_stats` once per editor, the curve parameters once a day per app. */
    private suspend fun loadRc(owner: String) {
        suspend fun read(method: String, params: JsonObject): JsonObject? = try {
            env.api.client.call(method, params) as? JsonObject
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ErrorReports.quiet(e, "editor.rcAccount")
            null
        }
        rcAccount = (read("rc_api.find_rc_accounts", kotlinx.serialization.json.buildJsonObject { put("accounts", kotlinx.serialization.json.buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive(owner)) }) })
            ?.get("rc_accounts") as? JsonArray)?.firstOrNull() as? JsonObject
        rcStats = read("rc_api.get_rc_stats", JsonObject(emptyMap()))?.get("rc_stats") as? JsonObject
        val cached = env.rcParams?.takeIf { env.nowMillis() - env.rcParamsAtMillis in 0..RC_PARAMS_MAX_AGE_MILLIS }
        if (cached == null) {
            read("rc_api.get_resource_params", JsonObject(emptyMap()))?.let {
                env.rcParams = it
                env.rcParamsAtMillis = env.nowMillis()
            }
        }
        scheduleRcCheck()
    }

    /** RN BUILD_DEBOUNCE_MS: the draft is costed on a pause in typing, not on every keystroke. */
    private fun scheduleRcCheck() {
        rcJob?.cancel()
        rcJob = scope.launch {
            delay(RC_DEBOUNCE_MILLIS)
            val s = current
            val warn = try {
                rcPayload(s)?.let { (op, options) -> com.ecency.core.hive.RcCost.precheck(rcAccount, rcStats, env.rcParams, op, options, env.nowMillis()) }?.let { it.ready && it.willLikelyFail } == true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReports.quiet(e, "editor.rcWarning")
                // an estimate is a courtesy: a draft that cannot be costed says nothing
                false
            }
            if (current.rcWarning != warn) setState { it.copy(rcWarning = warn) }
            // counted once per account and op a day (#3727)
            if (warn) s.owner?.let { RcShortfall.precheck(env.prefs, env.nowMillis(), it, if (s.isReply) RcShortfall.OP_COMMENT else RcShortfall.OP_POST) }
        }
    }

    /**
     * RN buildEditorRcPayload: the operation the submit would broadcast right now, in its three shapes (a new post
     * with its comment_options, a reply, an edit with its patch). Image ratios are left out, as in RN: they
     * would mean requests on every pause and can only make the estimate lower.
     */
    private suspend fun rcPayload(s: EditorState): Pair<com.ecency.core.hive.RcComment, com.ecency.core.hive.RcCommentOptions?>? {
        val owner = s.owner ?: return null
        if (s.body.isEmpty() || s.loading) return null
        val tags = EditorMeta.publishTags(s.tags)
        if (s.isEdit) {
            val p = post ?: return null
            val old = JsValue.parse(p.metadata.rawJson) as? JsValue.Obj
            val meta = EditorMeta.extractMetadata(
                s.body, s.thumbUrl, videoThumbUrls = s.videoThumbUrls, fetchRatios = false,
                postType = (old?.get("type") as? JsValue.Str)?.value, contentType = (old?.get("content_type") as? JsValue.Str)?.value, linkedPost = ::linkedPost,
            )
            aiToolsValue(old?.get("ai_tools"))?.let { meta["ai_tools"] = it }
            val json = EditorMeta.makeJsonMetadataForUpdate(old?.let { EditorMeta.withoutRemovedImages(it, p.body, s.body) }, meta, tags) ?: EditorMeta.makeJsonMetadata(meta, tags)
            val isReply = !p.parentAuthor.isNullOrEmpty()
            return com.ecency.core.hive.RcComment(owner, p.permlink, p.parentAuthor.orEmpty(), p.parentPermlink.orEmpty(), if (isReply) "" else s.title, EditorMeta.editBody(p.body, s.body), EditorMeta.stringify(json)) to null
        }
        if (s.kind == EditorKind.REPLY) {
            val parent = post ?: return null
            val meta = EditorMeta.extractMetadata(s.body, s.thumbUrl, videoThumbUrls = s.videoThumbUrls, fetchRatios = false, postType = "comment", linkedPost = ::linkedPost)
            aiToolsValue(null)?.let { meta["ai_tools"] = it }
            // time-derived: only its length reaches the estimate, so one is made per editor
            val permlink = rcReplyPermlink ?: Comments.replyPermlink(parent.author, env.nowMillis()).also { rcReplyPermlink = it }
            val json = EditorMeta.makeJsonMetadata(meta, parent.metadata.tags.ifEmpty { listOf("ecency") })
            return com.ecency.core.hive.RcComment(owner, permlink, parent.author, parent.permlink, "", s.body, EditorMeta.stringify(json)) to null
        }
        val meta = EditorMeta.extractMetadata(s.body, s.thumbUrl, videoThumbUrls = s.videoThumbUrls, fetchRatios = false, poll = s.poll, linkedPost = ::linkedPost)
        aiToolsValue(draftMeta?.get("ai_tools")?.let(JsValue::from))?.let { meta["ai_tools"] = it }
        val permlink = Slug.generatePermlink(s.title, false, env.randomString)
        val json = EditorMeta.makeJsonMetadata(meta, tags)
        // a post always sends comment_options beside the comment; RN's makeOptions gives none without a permlink
        val options = if (permlink.isEmpty()) null else com.ecency.core.hive.RcCommentOptions(s.routes.takeIf { it.isNotEmpty() }?.map { it.account to it.weight })
        return com.ecency.core.hive.RcComment(owner, permlink, "", tags.firstOrNull() ?: EditorMeta.DEFAULT_PARENT_PERMLINK, s.title, s.body, EditorMeta.stringify(json)) to options
    }

    /** A tap on the banner: RN opens the offer a failed broadcast raises (top up with Points, or boost). */
    fun showRcOffer() = env.rcOffer.raise()

    /** Edits so far ([markChanged]): a read that began before one of them applies nothing over it ([loadRecentDraft]). */
    private var edits = 0

    private fun markChanged() {
        edits++
        scheduleRcCheck()
        dirty = true
        saveJob?.cancel()
        saveJob = scope.launch {
            delay(LOCAL_SAVE_DELAY_MILLIS)
            saveLocal()
        }
    }

    /** RN _handleChangeTitle: the first newline becomes a space; 250 characters at most. */
    fun setTitle(text: String) = change { it.copy(title = text.replaceFirst("\n", " ").take(MAX_TITLE_LENGTH)) }

    /**
     * For a field that is behind, by the [EditorState.bodyRevision] it shows: its text, then the body after every change
     * the model made since, without the last one (that is [EditorState.body]).
     */
    private val shownBodies = mutableMapOf<Int, List<String>>()

    /** The revision the field showed at its last change: it never shows an earlier one again. */
    private var fieldRevision = 0

    /** The revision of a body the model writes over [s]; what the field shows until it took it over is kept ([setBody]). */
    private fun rewriting(s: EditorState): Int {
        shownBodies.keys.toList().forEach { shownBodies[it] = shownBodies.getValue(it) + s.body }
        shownBodies[s.bodyRevision] = listOf(s.body)
        shownBodies.keys.filter { it < fieldRevision || (it <= s.bodyRevision - SHOWN_BODIES && it != fieldRevision) }.forEach(shownBodies::remove)
        return s.bodyRevision + 1
    }

    /**
     * The text field changed (typing, cut, paste) or its caret moved. [revision] is the [EditorState.bodyRevision] it
     * shows: a key can come before the field took over what the model just wrote (a finished upload), and then both
     * changes stay. Each change of the model is merged on its own: what is typed between two pictures stays there.
     */
    fun setBody(text: String, selection: TextSelection, revision: Int = current.bodyRevision) {
        if (current.isSending) return
        val s = current
        fieldRevision = revision
        if (revision != s.bodyRevision) {
            val steps = (shownBodies[revision] ?: return) + s.body
            val typed = steps.zipWithNext().runningFold(TextEdit(text, selection)) { own, (before, after) -> BodyMerge.merge(before, own.text, own.selection, after) }
            val both = typed.last()
            if (both.text != s.body) applyEdit(both) else if (both.selection != s.selection) setState { it.copy(selection = both.selection, bodyRevision = rewriting(it)) }
            shownBodies[revision] = typed.dropLast(1).map { it.text }
            return
        }
        if (s.body == text) {
            if (s.selection != selection) setState { it.copy(selection = selection.clamped(text.length)) }
            return
        }
        change { it.copy(body = text, selection = selection.clamped(text.length), wordsCount = EditorMeta.wordsCount(text)) }
    }

    fun setSelection(selection: TextSelection) = setState { it.copy(selection = selection.clamped(it.body.length)) }

    private fun applyEdit(edit: TextEdit?) {
        val e = edit?.clamped ?: return
        change { it.copy(body = e.text, selection = e.selection, bodyRevision = rewriting(it), wordsCount = EditorMeta.wordsCount(e.text)) }
    }

    fun bold() = applyEdit(EditorFormats.wrap(current.body, current.selection, EditorFormats.BOLD))

    fun italic() = applyEdit(EditorFormats.wrap(current.body, current.selection, EditorFormats.ITALIC))

    fun table() = applyEdit(EditorFormats.list(current.body, current.selection, EditorFormats.TABLE))

    /** The format row's link button: placeholders around the selection. */
    fun wrapLink() = applyEdit(EditorFormats.webLink(current.body, current.selection))

    /** RN's insert link sheet. False when [url] is not a web link ("Please insert valid url"). */
    fun insertLink(label: String, url: String, type: EditorFormats.LinkType): Boolean {
        val u = url.trim()
        if (!EditorFormats.isWebLink(u)) return false
        insertAtCaret(EditorFormats.linkSnippet(label, u, type))
        return true
    }

    /**
     * RN _showTranslateModal's onApply: [appendix] goes to the end of the body with the caret after it, and
     * [titleMarker] to the end of the title. False when the editor cannot change right now.
     */
    fun applyTranslation(appendix: String, titleMarker: String?): Boolean {
        if (current.isSending || current.owner == null) return false
        change { s ->
            val body = s.body + appendix
            s.copy(
                body = body, selection = TextSelection(body.length), bodyRevision = rewriting(s), wordsCount = EditorMeta.wordsCount(body),
                title = if (titleMarker != null) (s.title + titleMarker).take(MAX_TITLE_LENGTH) else s.title,
            )
        }
        return true
    }

    /**
     * RN _handleAiAssistResult: a body action replaces the whole body and sets the `writing_edit` disclosure,
     * a title is set, tags join the ones there (through the tag field's own rules, the answer is not trusted).
     * RN replaced the tags, which took a community's post out of its community.
     * A Recap is never applied (RN replaced the body with it, #3599; it is copy only here).
     * False when the editor cannot change right now or belongs to another account than the one signed in.
     */
    override fun applyAiResult(action: String, text: String, tags: List<String>): Boolean {
        if (!acceptsAiWrite()) return false
        when (action) {
            "improve", "check_grammar" -> {
                aiToolUsed("writing_edit")
                change { it.copy(body = text, selection = TextSelection(text.length), bodyRevision = rewriting(it), wordsCount = EditorMeta.wordsCount(text)) }
            }
            "generate_title" -> setTitle(text)
            "suggest_tags" -> if (tags.isNotEmpty()) {
                if (tagsFull) return false
                // one tag at a time through the field's rules (lowercase, no separators inside, no duplicates), ten at
                // most; which community a post goes to is the author's choice
                var all = current.tags
                for (tag in tags.take(50)) {
                    if (all.size >= EditorTags.MAX_TAGS) break
                    val more = EditorTags.input(all, tag.take(EditorTags.MAX_INPUT_LENGTH - 1) + " ").tags - all.toSet()
                    all = (all + more.filterNot(EditorTags::isCommunity)).take(EditorTags.MAX_TAGS)
                }
                applyTags(com.ecency.core.editor.TagInputResult(all, current.tagInput))
            }
            else -> return false
        }
        return true
    }

    /** RN's generator onInsert: the image at the caret and the `media_generation` disclosure. */
    fun insertAiImage(url: String): Boolean {
        if (!acceptsAiWrite() || !UploadNames.isSafeUrl(url, env.imageHost)) return false
        aiToolUsed("media_generation")
        insertMedia(listOf(MediaInsert(url = url, status = com.ecency.core.editor.MediaInsertStatus.READY)))
        return true
    }

    /**
     * RN _handleDictationResult: the transcript replaces the selection, after one space unless the text before
     * it is empty or already ends in whitespace; the caret ends up behind it.
     */
    override fun insertDictation(text: String): Boolean {
        if (!acceptsAiWrite() || text.isEmpty()) return false
        change { s ->
            val sel = s.selection.clamped(s.body.length)
            val before = s.body.substring(0, sel.start)
            val insertion = (if (before.isEmpty() || Js.isSpace(before.last())) "" else " ") + text
            val body = before + insertion + s.body.substring(sel.end)
            val caret = sel.start + insertion.length
            s.copy(body = body, selection = TextSelection(caret), bodyRevision = rewriting(s), wordsCount = EditorMeta.wordsCount(body))
        }
        return true
    }

    /**
     * RN onVideoUploaded: the embed address on a line of its own at the caret (the renderer finds the 3Speak
     * embed by its bare url), and its thumbnail remembered for `meta.image` while the address stays in the body.
     * Only 3Speak's own embed addresses are taken, one video a post, and only for the editor's owner.
     */
    fun insertVideo(embedUrl: String, thumbUrl: String?): Boolean {
        if (!acceptsAiWrite() || !com.ecency.core.api.speak.SpeakApi.isEmbedUrl(embedUrl) || EditorMeta.hasThreeSpeakEmbed(current.body)) return false
        insertMedia(listOf(MediaInsert(url = embedUrl, status = com.ecency.core.editor.MediaInsertStatus.READY, isVideo = true)))
        val thumb = thumbUrl?.takeIf { UploadNames.isSafeUrl(it, env.imageHost) }
        if (thumb != null) change { s -> if (s.videoThumbs.any { it.embedUrl == embedUrl }) s else s.copy(videoThumbs = s.videoThumbs + com.ecency.core.editor.VideoThumb(embedUrl, thumb)) }
        return true
    }

    /** A paid result only goes into the editor of the account that paid, while that account is signed in. */
    private fun acceptsAiWrite(): Boolean {
        val owner = current.owner ?: return false
        return !current.isSending && env.session.current.username == owner
    }

    /**
     * A staged post (the year recap's, [AppEnvironment.postPrefill]): its title where the draft has none, its body at
     * the caret (a draft in progress keeps its text) and its tags through the field's rules. Nothing is sent.
     */
    private fun applyPrefill(p: PostPrefill) {
        if (current.title.isBlank()) setTitle(p.title)
        if (current.body.isBlank()) {
            change { it.copy(body = p.body, selection = TextSelection(p.body.length), bodyRevision = rewriting(it), wordsCount = EditorMeta.wordsCount(p.body)) }
        } else {
            insertSnippet(p.body)
        }
        var result = com.ecency.core.editor.TagInputResult(current.tags, current.tagInput)
        for (tag in p.tags) {
            if (result.tags.size >= EditorTags.MAX_TAGS) break
            val r = EditorTags.input(result.tags, "$tag ")
            result = com.ecency.core.editor.TagInputResult(r.tags.take(EditorTags.MAX_TAGS), result.rest, communitySelected = r.communitySelected ?: result.communitySelected)
        }
        applyTags(result)
    }

    /** A snippet (or shared text) over the selection, on lines of its own. */
    fun insertSnippet(text: String) = insertAtCaret("\n$text\n")

    /**
     * [text] over the selection (RN applySnippet), with the caret after it. RN left it selected, so the next insert
     * (a gallery image, another snippet) replaced it while the field was not even focused to show the selection.
     */
    private fun insertAtCaret(text: String) {
        val edit = EditorFormats.snippet(current.body, current.selection, text)
        applyEdit(edit.copy(selection = TextSelection(edit.selection.end)))
    }

    fun insertUsername(username: String) = applyEdit(EditorFormats.username(current.body, current.selection, username))

    /** The word at the caret when it is a mention being typed ("@al"), for the username suggestions. */
    val mentionQuery: String?
        get() = EditorFormats.wordAt(current.body, current.selection.start).takeIf { it.startsWith("@") && it.length >= 3 }?.drop(1)

    /** Uploads report here: placeholders in, urls in, failed ones out (RN applyMediaLink). */
    fun insertMedia(items: List<MediaInsert>, otherPending: List<String> = emptyList()) =
        applyEdit(EditorFormats.media(current.body, current.selection, items, otherPending))

    internal fun uploadsChanged(delta: Int) = setState { it.copy(uploading = (it.uploading + delta).coerceAtLeast(0)) }

    /**
     * RN's trash button, after its confirm: the editor as a new one opens, and no local draft. RN emptied the title, the
     * text and the tags only, so the next post went out with the old one's beneficiaries, poll, time and reward; and it
     * wrote the next post over a saved draft that was open. That draft stays as it was saved ([newSlot]).
     */
    fun clear() {
        if (current.isSending) return
        val owner = current.owner ?: return
        val old = listOfNotNull(slot, staleSlot)
        consumedTagText = ""
        setState {
            EditorState(
                kind = it.kind, owner = it.owner, loading = it.loading, bodyRevision = rewriting(it), reward = defaultReward() ?: RewardType.DEFAULT,
                isDefaultReward = defaultReward() != null, supportPercent = it.supportPercent, uploading = it.uploading, parentSummary = it.parentSummary, questChip = it.questChip,
            )
        }
        dirty = false
        saveJob?.cancel()
        previewJob?.cancel()
        // what is written next is a new post, whatever was sent or saved from here before (a save still running too)
        pending = null
        conflictChoice = null
        aiTools = emptySet()
        draftMeta = null
        aheadOfServer = false
        staleSlot = null
        remoteSaveSent = null
        scope.launch { old.forEach { env.localDrafts.delete(owner, it) } }
    }

    // ---- tags and community ----

    private fun applyTags(result: com.ecency.core.editor.TagInputResult) {
        result.toasts.forEach { env.ui.toast(it) }
        change { s ->
            // RN _handleOnTagAdded: without a community first, the post goes to the author's blog
            val community = s.community?.takeIf { result.tags.firstOrNull() == it.name }
            s.copy(tags = result.tags, tagInput = result.rest, tagWarning = EditorTags.warning(result.tags), community = community)
        }
        result.communitySelected?.let { name -> current.owner?.let { owner -> communityLoad = scope.launch { loadCommunity(name, owner) } } }
    }

    /** The text that last became chips, which the field may still show for a frame (EditorTags.input). */
    private var consumedTagText = ""

    fun setTagInput(text: String) {
        val result = EditorTags.input(current.tags, text, consumedTagText)
        consumedTagText = result.consumed
        if (result.tags == current.tags && result.toasts.isEmpty()) {
            // the field's text is saved with the draft as a tag (#3802), so typing in it is a change of the draft
            if (result.rest != current.tagInput) change { it.copy(tagInput = result.rest) }
        } else {
            applyTags(result)
        }
    }

    /**
     * The tag field now shows [text]. Once it shows the model's text, nothing it sends can be the stale text any
     * more: the consumed text is forgotten, so typing or pasting a tag that is already a chip is a real duplicate
     * (RN's toast) and never dropped quietly. Android calls it after each composition, iOS after the field is set.
     */
    fun tagFieldShown(text: String) {
        if (text == current.tagInput) consumedTagText = ""
    }

    fun endTagEditing() {
        consumedTagText = ""
        val result = EditorTags.endEditing(current.tags, current.tagInput)
        if (result.tags != current.tags || result.toasts.isNotEmpty()) applyTags(result)
    }

    fun removeTag(tag: String) {
        consumedTagText = "" // a removed tag typed (or pasted) again is a new tag
        applyTags(com.ecency.core.editor.TagInputResult(current.tags - tag, current.tagInput))
    }

    /** RN _handlePressCommunity: the community is the first tag; null is "My Blog". */
    fun selectCommunity(community: EditorCommunity?) = change { s ->
        val rest = if (s.community != null) s.tags.drop(1) else s.tags
        val tags = (listOfNotNull(community?.name) + rest.filter { it != community?.name })
        s.copy(tags = tags, community = community, tagWarning = EditorTags.warning(tags), reblog = s.reblog && community != null)
    }

    // ---- options ----

    fun setReward(reward: RewardType) = change { it.copy(reward = reward, isDefaultReward = defaultReward() == reward) }

    /** RN "Set Default": the current reward is the default for new posts, or none. */
    fun setDefaultReward(on: Boolean) {
        env.prefs.putString(PREF_DEFAULT_REWARD, if (on) current.reward.key else null)
        setState { it.copy(isDefaultReward = on) }
    }

    fun setSchedule(dateTime: String?) = change { it.copy(scheduledFor = dateTime?.takeIf { d -> d.isNotEmpty() }) }

    fun setReblog(on: Boolean) = change { it.copy(reblog = on && it.community != null) }

    fun setThumb(url: String) = change { it.copy(thumbUrl = url) }

    fun setDescription(text: String) = change { it.copy(description = text.take(MAX_DESCRIPTION_LENGTH)) }

    fun setPoll(poll: PollDraft?) = change { it.copy(poll = poll) }

    /**
     * RN beneficiarySelectionContent: [percent] of the reward to [account]. Null when added, else why not. The
     * account must exist; whole percents from 1 (RN also takes 0, which the chain refuses).
     */
    suspend fun addBeneficiary(account: String, percent: Int): String? {
        val name = account.trim().removePrefix("@").lowercase()
        val weight = percent * 100
        fun problem(s: EditorState): String? = when {
            name.isEmpty() -> L.auth.invalidUsername
            percent < 1 || weight > s.authorWeight -> L.native.editor.invalidPercent
            name == s.owner || s.routes.any { it.account == name } -> L.native.editor.beneficiaryExistsAlready
            else -> null
        }
        problem(current)?.let { return it }
        if (!accountExists(name)) return L.auth.invalidUsername
        // the list may have changed while the account was looked up (the button tapped twice)
        problem(current)?.let { return it }
        change { it.copy(beneficiaries = it.ownRoutes + BeneficiaryRoute(name, weight), beneficiariesExplicit = true) }
        return null
    }

    private suspend fun accountExists(name: String): Boolean = try {
        name in env.communityApi.lookupAccounts(name, 50)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ErrorReports.quiet(e, "editor.accountExists")
        false
    }

    /** Removing a row makes the list the author's own, even when it ends up empty (RN: `[]` is an explicit "none"). */
    fun removeBeneficiary(account: String) {
        if (account == EditorMeta.THREESPEAK_ACCOUNT && EditorMeta.hasThreeSpeakEmbed(current.body)) return
        change { it.copy(beneficiaries = it.ownRoutes.filter { b -> b.account != account }, beneficiariesExplicit = true) }
    }

    /** RN's "Support Ecency {percent}%" chip. */
    val supportChipPercent: Int
        get() = current.routes.firstOrNull { EditorMeta.isEcencySupport(it.account) }?.let { it.weight / 100 }
            ?: (current.supportPercent ?: 0.0).toInt().takeIf { it > 0 } ?: EditorMeta.DEFAULT_SUPPORT_PERCENT

    fun toggleSupport() {
        val s = current
        val owner = s.owner ?: return
        // nothing changes on a draft's load error, the account's support default included (#3802)
        if (s.draftLoadFailed) return
        val on = !s.supportsEcency
        val percent = supportChipPercent
        if (on) {
            val weight = percent * 100
            if (s.authorWeight < weight || s.routes.size >= EditorMeta.MAX_BENEFICIARY_ROUTES) {
                env.ui.toast(L.alert.fail)
                return
            }
            change { it.copy(beneficiaries = it.ownRoutes + BeneficiaryRoute(EditorMeta.ECENCY_SUPPORT_ACCOUNT, weight), beneficiariesExplicit = true) }
        } else {
            change { it.copy(beneficiaries = it.ownRoutes.filterNot { b -> EditorMeta.isEcencySupport(b.account) }, beneficiariesExplicit = true) }
        }
        // the preference follows the chip (RN _persistSupportPreference), best effort
        env.background.launch {
            try {
                val settings = env.editorApi.supportSettings(owner) ?: return@launch
                env.editorApi.updateSupportSettings(owner, if (on) percent.toDouble() else 0.0, settings.curationPercent)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReports.handled(e, "editor.supportSave")
                withContext(dispatchers.main) { env.ui.toast(L.alert.fail) }
            }
        }
        setState { it.copy(supportPercent = if (on) percent.toDouble() else 0.0) }
    }

    // ---- preview ----

    fun setPreview(on: Boolean) {
        previewJob?.cancel()
        setState { it.copy(isPreview = on, preview = if (on) it.preview else null) }
        if (!on) return
        val body = current.body.ifEmpty { "..." }
        val owner = current.owner.orEmpty()
        previewJob = scope.launch {
            val blocks = withContext(dispatchers.render) { BlockParts.of(env.renderer.blocks(Post(author = owner, permlink = "preview", body = body))) }
            setState { if (it.isPreview) it.copy(preview = blocks) else it }
        }
    }

    // ---- local draft ----

    /**
     * The tags a draft saves: the chips and the text still in the tag field (#3802; RN committed it when the field lost
     * focus, and a tap on Save or Back does not take the focus here). Nothing on screen changes.
     */
    private fun draftTags(s: EditorState): List<String> = EditorTags.finish(s.tags, s.tagInput).tags

    /** The device copy holds words a save answered behind ([LocalDraft.aheadOfServer]). */
    private var aheadOfServer = false

    /** A device slot a refused move left behind (the id-less copy): removed by the next save that answers in step. */
    private var staleSlot: String? = null

    private fun localDraft(s: EditorState) = LocalDraft(
        title = s.title, body = s.body, tags = draftTags(s), updated = env.nowMillis(), aheadOfServer = aheadOfServer, caret = s.selection.start, reward = s.reward,
        description = s.description, thumbUrl = s.thumbUrl, beneficiaries = s.beneficiaries.takeIf { s.beneficiariesExplicit }, poll = s.poll,
        scheduledFor = s.scheduledFor, reblog = s.reblog, draftId = s.draftId, pending = pending,
        // what the opened draft or template disclosed too: this copy may be all the next editor reads
        baseUpdated = post?.updated?.takeIf { s.isEdit }, aiTools = aiToolsValue(draftMeta?.get("ai_tools")?.let(JsValue::from))?.keys.orEmpty().toList(), videoThumbs = s.videoThumbs,
        asStaged = edits == stagedEdits,
    )

    /** Writes the text to the device now; false when it is not kept there. */
    internal suspend fun saveLocal(): Boolean {
        val s = current
        val owner = s.owner ?: return false
        // RN _saveCurrentDraft: nothing after a publish, so a late save cannot bring a published post back as a draft
        if (published || s.loading || s.draftLoadFailed) return false
        dirty = false
        savingLocal = true
        val key = slot
        val draft = localDraft(s)
        val ok = try {
            env.localDrafts.save(owner, key, draft)
        } finally {
            savingLocal = false
        }
        // a save that answered in step cleared the flag while this older copy waited for the write lock: cleared on the
        // device too, or that copy would hide later edits made to the draft elsewhere
        if (ok && draft.aheadOfServer && !aheadOfServer) {
            env.localDrafts.update(owner, key) { it.takeIf(LocalDraft::aheadOfServer)?.copy(aheadOfServer = false) }
        }
        if (ok && args.kind == EditorKind.REPLY) env.replyDraftWrittenElsewhere(PostKey(args.author, args.permlink))
        localSaved(ok, owner, draft)
        return ok
    }

    /** How a write of the text to the device ended. */
    private fun localSaved(ok: Boolean, owner: String, draft: LocalDraft) {
        if (ok) textKept(owner, draft.body)
        // a save refused because the account left the device (logout, wipe) is the teardown at work, not a failure to report
        val failed = !ok && !env.localDrafts.hasLeft(owner)
        // the text is still only in memory: typing not saved yet, written on leaving
        if (failed) dirty = true
        if (current.localSaveFailed != failed) setState { it.copy(localSaveFailed = failed) }
    }

    /**
     * Writes the local draft now (app to background, screen leaving). Runs in the environment's scope, so it
     * finishes even when the screen and this model are gone.
     */
    fun flush() {
        saveJob?.cancel()
        // an autosave cancelled here may not have written yet (it cleared dirty first): written now
        if (discarded || (!dirty && !savingLocal)) return
        val s = current
        val owner = s.owner ?: return
        if (published || s.loading || s.draftLoadFailed) return
        dirty = false
        val draft = localDraft(s)
        val key = slot
        // a reply only: an edit of one writes its own slot
        val reply = if (args.kind == EditorKind.REPLY) PostKey(args.author, args.permlink) else null
        env.background.launch {
            val ok = env.localDrafts.save(owner, key, draft)
            localSaved(ok, owner, draft)
            if (ok && reply != null) env.replyDraftWrittenElsewhere(reply)
        }
    }

    /** Whatever removes the screen (back, an account change, the activity finishing), the text is written first. */
    override fun close() {
        flush()
        super.close()
    }

    /** True when leaving would throw changes away: only an edit, which is never saved as a draft (RN drops it silently). */
    val leavingLosesChanges: Boolean
        get() = current.isEdit && !published && !current.loading && (current.body != originalBody || (current.kind == EditorKind.EDIT_POST && current.title != originalTitle))

    /**
     * What is not in the text yet and goes with the editor: the question to ask before leaving, or null. [uploads] and
     * [video] are this editor's. RN left at once and let a running upload finish in the background.
     */
    fun leavingQuestion(uploads: UploadsModel, video: VideoUploadModel): String? = when {
        published || current.isSending -> null
        current.uploading > 0 -> L.native.ui.editor.leaveUploading
        uploads.current.canRetry || video.current.leavingLosesIt -> L.native.ui.editor.leaveNotUploaded
        else -> null
    }

    /**
     * The user left the editor (RN componentWillUnmount). A new post with a title or body is saved as a server
     * draft, as RN does; a reply stays a local draft; an edit's recovery copy is dropped.
     */
    fun leave() {
        val s = current
        val owner = s.owner ?: return
        if (published) return
        env.keptPhotos.dropLater(owner, unsentPhotos.toSet())
        when {
            s.isEdit -> {
                saveJob?.cancel()
                dirty = false
                // discarded: a later flush (the screen closing during an autosave's write) writes nothing back
                discarded = true
                val key = slot
                env.background.launch { env.localDrafts.delete(owner, key) }
            }
            s.isReply -> flush()
            else -> {
                flush()
                val inFlight = remoteSave?.takeIf { it.isActive }
                if (inFlight != null) {
                    // a save is running: wait for it, then update the draft it made only when needed
                    env.background.launch {
                        inFlight.join()
                        val sent = remoteSaveSent
                        val (id, saved) = withContext(dispatchers.main) { current.draftId to current.isDraftSaved }
                        // cleared meanwhile, or never saved, and nothing written since: no empty draft
                        if (id == null && nothingToSave(s)) return@launch
                        // the save failed (nothing on the server yet), or the text changed after it was sent
                        if (!published && (!saved || sent == null || draftPayload(sent) != draftPayload(s))) {
                            saveRemote(owner, s.copy(draftId = id ?: s.draftId), saveAsNew = false, fromModel = false)
                        }
                    }
                } else if (!nothingToSave(s) && !s.isDraftSaved && !s.loading && !s.isSending) {
                    env.background.launch { saveRemote(owner, s, saveAsNew = false, fromModel = false) }
                }
            }
        }
    }

    // ---- server draft ----

    /** The body a server draft stores: "Uploading..." is this editor's own, the web and the next opening would show it. */
    private fun savedBody(s: EditorState): String = EditorFormats.sweepPlaceholders(s.body).first

    /** No title and no body, or nothing in the body but a placeholder and the blanks around it. */
    private fun nothingToSave(s: EditorState): Boolean {
        val body = savedBody(s)
        return s.title.isEmpty() && (body.isEmpty() || body != s.body && body.isBlank())
    }

    /** RN's save button: update the open draft, or (with [saveAsNew], or without one) create a draft. */
    fun saveDraft(saveAsNew: Boolean = false) {
        val s = current
        val owner = s.owner ?: return
        if (s.isReply || s.isEdit || s.isDraftSaving || s.isSending || nothingToSave(s)) return
        setState { it.copy(isDraftSaving = true) }
        // in the environment's scope, and known to [leave]: leaving while it runs never starts a second save that
        // would create a second server draft (review M4)
        remoteSave = env.background.launch {
            val sent = withContext(dispatchers.main) {
                saveLocal()
                // cleared before the save began: nothing is left to save
                current.takeIf { it.isDraftSaving }?.also { remoteSaveSent = it }
            } ?: return@launch
            saveRemote(owner, sent, saveAsNew, fromModel = true)
        }
    }

    /** Everything a server draft stores (body, title, tags and the meta), for "did it change since it was sent". */
    private fun draftPayload(s: EditorState): List<Any?> = listOf(
        s.title, s.body, draftTags(s), s.beneficiaries, s.beneficiariesExplicit, s.poll, s.reward, s.description,
        s.thumbUrl, s.videoThumbs, s.videoThumbUrls,
    )

    /** The explicit save running now, and what it sent (null once [clear] made the editor another post). */
    private var remoteSave: Job? = null
    private var remoteSaveSent: EditorState? = null

    /** RN "Save as template": a new draft marked as a template; the draft being written is left alone. */
    fun saveAsTemplate(name: String) {
        val s = current
        val owner = s.owner ?: return
        if (s.isReply || s.isEdit || nothingToSave(s) || name.isBlank()) return
        env.background.launch {
            val ok = try {
                val meta = draftMetaJson(s, owner, template = name.trim())
                env.editorApi.addDraft(owner, s.title, savedBody(s), draftTags(s).joinToString(" "), meta)
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReports.handled(e, "editor.saveTemplate")
                false
            }
            withContext(dispatchers.main) { env.ui.toast(if (ok) L.templates.saved else L.editor.draftSaveFail) }
        }
    }

    /** RN _saveDraftToDB's meta: the extracted metadata plus tags (as one string), beneficiaries, poll, reward and description. */
    private suspend fun draftMetaJson(s: EditorState, owner: String, template: String? = null): JsonElement {
        val tagString = draftTags(s).joinToString(" ")
        val body = savedBody(s)
        val summary = withContext(dispatchers.render) { RenderHelper(env.proxyBase).postBodySummary(body, 200) }
        val meta = EditorMeta.extractMetadata(body, s.thumbUrl, videoThumbUrls = s.videoThumbUrls, fetchRatios = false, linkedPost = ::linkedPost)
        meta["tags"] = JsValue.Str(tagString)
        meta["beneficiaries"] = JsValue.Arr(
            s.beneficiaries.filter { it.account != owner }.map { b ->
                JsValue.Obj().apply { set("account", JsValue.Str(b.account)); set("weight", JsValue.Num(b.weight.toDouble())) }
            },
        )
        meta["poll"] = s.poll?.let { JsValue.from(LocalDraft.pollJson(it)) } ?: JsValue.Undefined
        meta["rewardType"] = JsValue.Str(s.reward.key)
        meta["description"] = JsValue.Str(s.description.ifEmpty { summary })
        if (template != null) {
            meta["postTemplate"] = JsValue.Bool(true)
            meta["templateName"] = JsValue.Str(template)
        }
        aiToolsValue(draftMeta?.get("ai_tools")?.let(JsValue::from))?.let { meta["ai_tools"] = it }
        meta["tags"] = JsValue.Str(tagString)
        meta["app"] = JsValue.Str(EditorMeta.appString())
        meta["format"] = JsValue.Str("markdown+html")
        return Json.parseToJsonElement(EditorMeta.stringify(meta))
    }

    /** A publish that may have gone out (under a day old): its record is kept with the device copy until it is settled. */
    private fun pendingFresh(): Boolean = pending?.isFresh(env.nowMillis()) == true

    private suspend fun saveRemote(owner: String, s: EditorState, saveAsNew: Boolean, fromModel: Boolean) {
        suspend fun onMain(block: () -> Unit) = withContext(dispatchers.main) { block() }
        // cleared while it ran: the draft holds what was sent, and the editor, its flags and its device copy are another post's
        fun cleared() = fromModel && remoteSaveSent !== s
        try {
            if (published) return
            val meta = draftMetaJson(s, owner)
            val tags = draftTags(s).joinToString(" ")
            // RN re-checks right before the request: a save that started before a publish must not recreate the draft
            if (published) return
            val id = s.draftId
            // Sentry ECENCY-MOBILE-3R2: the draft was deleted elsewhere (the web, another phone) and the update answers
            // 404 every time; the text is saved as a new draft instead (RN only failed). Any other failure stays one,
            // and a failed replacement is tried again by the next save (the id stays the gone one until it succeeds).
            val updated = id != null && !saveAsNew && try {
                env.editorApi.updateDraft(owner, id, s.title, savedBody(s), tags, meta)
                true
            } catch (e: EcencyHttpException) {
                // a 404 names no cause: replace the draft only when the drafts list confirms it is gone (a broken
                // route with the draft still there fails instead of making a second draft; a failed list read too)
                if (e.status != 404 || env.editorApi.hasDraft(owner, id)) throw e
                false
            }
            // #3802: text changed while the request ran is not on the server: the editor stays unsaved and its local
            // copy stays (RN kept the cache after an update), so the next save or leaving sends it. The comparison and
            // the delete run in one step on the main thread, where the autosave runs: a later autosave writes after it.
            if (updated) {
                withContext(dispatchers.main) {
                    if (cleared()) return@withContext
                    val same = draftPayload(current) == draftPayload(s)
                    if (fromModel) setState { it.copy(isDraftSaved = same || it.isDraftSaved, isDraftSaving = false) }
                    if (same) {
                        aheadOfServer = false
                        // a publish that may have gone out keeps its record (the device copy) until it is settled, so
                        // the draft opened again finds that post instead of sending it twice
                        if (!pendingFresh()) {
                            env.localDrafts.delete(owner, LocalDrafts.draft(id!!))
                            staleSlot?.let { env.localDrafts.delete(owner, it) }
                            staleSlot = null
                        } else {
                            // the kept copy is no longer ahead of the server: so marked, or it would hide edits made
                            // to the draft elsewhere later. Only the flag: its time, options and record stay as stored
                            // (an autosave meanwhile included)
                            env.localDrafts.update(owner, LocalDrafts.draft(id!!)) { it.takeIf(LocalDraft::aheadOfServer)?.copy(aheadOfServer = false) }
                        }
                    } else {
                        // the device copy is ahead of the server: marked, so it wins when the draft opens again
                        aheadOfServer = true
                        saveLocal()
                    }
                }
            } else {
                if (published) return
                val created = env.editorApi.addDraft(owner, s.title, savedBody(s), tags, meta) ?: throw IllegalStateException("newly saved draft not returned in response")
                withContext(dispatchers.main) {
                    if (cleared()) return@withContext
                    val same = draftPayload(current) == draftPayload(s)
                    if (fromModel) setState { it.copy(isDraftSaved = same || it.isDraftSaved, isDraftSaving = false, draftId = created.id) }
                    aheadOfServer = fromModel && !same
                    // the newer text moves to the new draft's local slot before the id-less copy (or the gone draft's)
                    // goes; a move the device refused keeps the old copy, which the next save in step removes
                    val oldSlot = if (id != null) LocalDrafts.draft(id) else newSlot
                    // a publish that may have gone out moves with it (its record is in the device copy), never dropped
                    val moved = when {
                        !pendingFresh() -> !fromModel || same || run { saveLocal(); !current.localSaveFailed }
                        fromModel -> run { saveLocal(); !current.localSaveFailed }
                        // leaving: the editor no longer shows this draft, so its copy is written as it was sent
                        else -> env.localDrafts.save(owner, LocalDrafts.draft(created.id), localDraft(s.copy(draftId = created.id)))
                    }
                    if (moved) env.localDrafts.delete(owner, oldSlot) else staleSlot = oldSlot
                    env.paidIntents.move(owner, oldSlot, LocalDrafts.draft(created.id))
                    env.keptPhotos.move(owner, oldSlot, LocalDrafts.draft(created.id))
                }
            }
            onMain {
                env.ui.toast(L.editor.draftSaveSuccess)
                env.emit(AppEvent.DraftsChanged(owner))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onMain {
                if (fromModel && !cleared()) setState { it.copy(isDraftSaved = false, isDraftSaving = false) }
                // the account left the device (logout) while it ran: the teardown at work, not a failure to report
                if (!env.localDrafts.hasLeft(owner)) {
                    ErrorReports.handled(e, "editor.saveDraft")
                    env.ui.toast(L.editor.draftSaveFail)
                }
            }
        }
    }

    /** After a publish from a saved draft: RN's "Post published" prompt answered with Delete. */
    fun deletePublishedDraft() {
        val done = current.done as? EditorDone.Published ?: return
        val id = done.draftId ?: return
        env.background.launch {
            runCatching { env.editorApi.deleteDraft(done.author, id) }
            withContext(dispatchers.main) { env.emit(AppEvent.DraftsChanged(done.author)) }
        }
    }

    // ---- publishing ----

    private suspend fun linkedPost(author: String, permlink: String): LinkedPost? =
        env.api.posts.getPost(author, permlink, "")?.let { LinkedPost(it.title) }

    private suspend fun imageRatio(url: String): Double? = env.imageRatios(url)

    /**
     * Publish, schedule, update or reply (after the UI's "Are you sure?"). Everything stays as it is on a
     * failure; calling again retries without posting twice.
     */
    /** The community read of the first tag, in flight: Publish waits for it, so the community's rules apply. */
    private var communityLoad: Job? = null

    fun submit() {
        // the field's text becomes a tag as the draft saves it (one letter too)
        if (!current.isSending && current.tagInput.isNotBlank()) {
            consumedTagText = ""
            applyTags(EditorTags.finish(current.tags, current.tagInput))
        }
        communityLoad?.takeIf { it.isActive }?.let { load ->
            // what the reader confirmed is what goes: an edit while the community is read cancels this Publish
            fun asked(s: EditorState) = draftPayload(s) + listOf(s.scheduledFor, s.reblog)
            val confirmed = asked(current)
            scope.launch {
                load.join()
                if (asked(current) == confirmed) submit()
            }
            return
        }
        val s = current
        val owner = s.owner ?: return
        if (!s.canSubmit) return
        // the editor belongs to the account that opened it: never publish as whoever is signed in now
        if (env.session.current.username != owner) {
            env.ui.toast(L.native.editor.thisDraftBelongsTo(owner = owner))
            return
        }
        if (s.scheduledFor != null && !s.isEdit && !s.isReply && (s.title.isEmpty() || s.body.isEmpty())) {
            env.ui.toast(L.alert.canNotBeEmpty)
            return
        }
        // hived counts the title in bytes (an emoji is 4): say so here rather than send what it refuses (#3660)
        val titleBytes = if (s.isReply) 0 else s.title.encodeToByteArray().size
        if (titleBytes > EditorMeta.MAX_TITLE_BYTES) {
            env.ui.toast(
                L.native.chainRefusal.titleBytes(
                    size = LocaleFormat.integer(titleBytes.toLong()),
                    max = LocaleFormat.integer(EditorMeta.MAX_TITLE_BYTES.toLong()),
                ),
            )
            return
        }
        // a new post's first tag goes out as its parent_permlink, which hived takes as a-z, 0-9 and "-" only; the
        // warning under the tags already says so (RN), and the chain's "Invalid permlink character" says nothing.
        // After a lost answer the post may be out already (an update keeps the chain's parent): submitPost checks it
        // only when it builds a new post ([FirstTagRefused])
        if (!s.isEdit && !s.isReply && (pending == null || s.scheduledFor != null) && !firstTagFits(s)) {
            env.ui.toast(L.editor.limitedCharacters)
            return
        }
        // an upload's placeholder that nothing resolves any more would go out as a broken picture (RN sent it)
        if (EditorFormats.placeholderNames(s.body).isNotEmpty()) {
            setState { it.copy(uploadUnfinished = true) }
            return
        }
        // nor a poll that is over by then: nobody could vote, and an edit cannot give it a new end (RN published it)
        if (!s.isEdit && !s.isReply && (pending == null || s.scheduledFor != null) && s.pollIsOver(env.nowMillis())) {
            setState { it.copy(pollEnded = true) }
            return
        }
        saveJob?.cancel()
        sendsStarted++
        setState { it.copy(isSending = true, publishConflict = false, conflictChangedElsewhere = false, grantPrompt = false) }
        scope.launch {
            try {
                saveLocal()
                // scheduling has its own authority step (Ecency itself posts later); a new post takes it in submitPost,
                // once the chain said what will be sent (a retry may find the post out already, or a first tag that
                // rules out a new one: no grant is offered for a post that is never sent)
                if (s.isEdit || s.isReply) postingAuthorityStep(owner)
                val done = when {
                    s.kind == EditorKind.REPLY -> submitReply(owner, s)
                    s.isEdit -> submitEdit(owner, s)
                    s.scheduledFor != null -> submitSchedule(owner, s)
                    else -> submitPost(owner, s)
                }
                published = true
                env.localDrafts.delete(owner, slot)
                textKept(owner, s.body)
                // a post saved as a draft from here leaves nothing in its first slot. The unfinished new post is not this
                // editor's when it was opened with a saved draft (RN deleted it)
                if (s.kind == EditorKind.NEW_POST) {
                    env.localDrafts.delete(owner, newSlot)
                    // a recording, a paid answer or a photo that was not used is offered in the next new post, never lost with this one
                    env.paidIntents.move(owner, slot, LocalDrafts.NEW_POST)
                    env.keptPhotos.move(owner, slot, LocalDrafts.NEW_POST)
                }
                setState { it.copy(isSending = false, done = done) }
            } catch (e: CancellationException) {
                setState { it.copy(isSending = false) }
                throw e
            } catch (e: AuthorityPromptNeeded) {
                setState { it.copy(isSending = false, authorityPrompt = true) }
            } catch (e: GrantNeeded) {
                setState { it.copy(isSending = false, grantPrompt = true) }
            } catch (e: FirstTagRefused) {
                setState { it.copy(isSending = false) }
                env.ui.toast(L.editor.limitedCharacters)
            } catch (e: PollIsOver) {
                setState { it.copy(isSending = false, pollEnded = true) }
            } catch (e: PublishConflict) {
                // already published, and the text changed since: nothing is sent until the user chose
                env.localDrafts.save(owner, slot, localDraft(current))
                setState { it.copy(isSending = false, publishConflict = true, conflictChangedElsewhere = e.changedElsewhere) }
            } catch (e: Exception) {
                // the permlink that may have gone out is remembered on disk too
                env.localDrafts.save(owner, slot, localDraft(current))
                val error = AppError.fromBroadcast(e, submitWhere(s))
                // RN: out of resource credits is an offer (top up or boost), not a dead-end toast
                val outOfRc = RcErrors.isInsufficientRc(e)
                setState { it.copy(isSending = false) }
                // the app-wide offer (RcOfferModel), as every other broadcast that ran out
                if (outOfRc) env.rcOffer.raise()
                // what went wrong and what to do, once, with the report's code when it has one (#3660); a closed
                // signing prompt says nothing
                if (!outOfRc && error.kind != ErrorKind.CANCELLED) env.ui.toast(error)
            }
        }
    }

    /** Where a failed [submit] is reported (ErrorReports): what the user was sending. */
    private fun submitWhere(s: EditorState): String = when {
        // a reply's edit apart from a post's, so an out-of-RC count names a comment (#3727)
        s.isEdit -> if (s.isReply) "editor.updateReply" else "editor.update"
        s.isReply -> "editor.reply"
        s.scheduledFor != null -> "editor.schedule"
        else -> "editor.publish"
    }

    private class PublishConflict(val changedElsewhere: Boolean = false) : Exception()

    private class GrantNeeded : Exception()

    private var grantApproved = false

    /** "Grant posting authority to ecency.app?" answered yes: the schedule runs again and makes the grant first. */
    fun confirmPostingGrant() {
        if (!current.grantPrompt) return
        grantApproved = true
        setState { it.copy(grantPrompt = false) }
        submit()
    }

    /** The question about the poll's end was closed: everything stays as it is. */
    fun dismissPollEnded() = setState { it.copy(pollEnded = false) }

    fun dismissUploadUnfinished() = setState { it.copy(uploadUnfinished = false) }

    /** "Publish without it": the leftover goes out of the text, and the text goes out. */
    fun publishWithoutUpload() {
        dismissUploadUnfinished()
        val (body, caret) = EditorFormats.sweepPlaceholders(current.body, current.selection.start)
        applyEdit(TextEdit(body, TextSelection(caret ?: body.length)))
        submit()
    }

    fun dismissPostingGrant() = setState { it.copy(grantPrompt = false) }

    /** The guarded grant ([PostingAuthorityFlow.grant]), shared with the quick post surfaces. */
    private suspend fun grantPostingAuthority(owner: String, known: com.ecency.core.auth.ChainAuthorities) = PostingAuthorityFlow.grant(env, owner, known)

    /**
     * The answer to [EditorState.publishConflict]: [update] edits the post that is already on chain, otherwise this
     * text goes out as a new post (or reply) under a new permlink. Then the submit runs again.
     */
    fun resolvePublishConflict(update: Boolean) {
        if (!current.publishConflict) return
        conflictChoice = update
        setState { it.copy(publishConflict = false) }
        submit()
    }

    /** The question was closed without an answer: nothing is sent, everything stays. */
    fun dismissPublishConflict() = setState { it.copy(publishConflict = false) }

    /** [activity]: the points earning report a new post or reply makes (SDK useComment); none for an edit. */
    private suspend fun broadcast(owner: String, ops: List<Operation>, activity: Int? = null) {
        val signed = env.signing.broadcast(owner, JsonArray(ops.map(OperationJson::encode)))
        env.pointActivities.recordBroadcast(owner, activity, signed)
    }

    /** RN _submitPost's beneficiaries: what Post options shows ([EditorState.routes]). */
    private suspend fun publishBeneficiaries(owner: String, s: EditorState): List<BeneficiaryRoute> {
        var list = s.routes
        if (s.supportPercent == null && !s.beneficiariesExplicit && owner != EditorMeta.ECENCY_SUPPORT_ACCOUNT) {
            // the saved support could not be read so far: asked now, as RN does on every publish. Fails open: a slow or
            // failed lookup publishes without the route
            val percent = withTimeoutOrNull(SUPPORT_SETTINGS_TIMEOUT_MILLIS) {
                try {
                    env.editorApi.supportSettings(owner)?.beneficiaryPercent
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    ErrorReports.quiet(e, "editor.supportBeneficiary")
                    null
                }
            } ?: 0.0
            list = EditorMeta.injectEcencySupport(list, percent)
        }
        EditorMeta.beneficiaryProblem(list, owner)?.let { throw AppException(AppError(ErrorKind.INVALID_INPUT, it, false)) }
        return list
    }

    private suspend fun postMetadata(s: EditorState): JsValue.Obj {
        val meta = EditorMeta.extractMetadata(s.body, s.thumbUrl, videoThumbUrls = s.videoThumbUrls, fetchRatios = true, poll = s.poll, linkedPost = ::linkedPost, imageRatio = ::imageRatio)
        aiToolsValue(draftMeta?.get("ai_tools")?.let(JsValue::from))?.let { meta["ai_tools"] = it }
        return EditorMeta.makeJsonMetadata(meta, EditorMeta.publishTags(s.tags))
    }

    /** The pending record after sending [hash] under [permlink] now. */
    private suspend fun remember(owner: String, permlink: String, hash: String) {
        val now = env.nowMillis()
        pending = pending?.takeIf { it.permlink == permlink }?.alsoSent(hash, now) ?: PendingPublish(permlink, listOf(hash), now)
        val saved = env.localDrafts.save(owner, slot, localDraft(current))
        // the quick reply sheet learns the permlink before the broadcast, so a retry there asks the chain first
        if (saved && args.kind == EditorKind.REPLY) env.replyDraftWrittenElsewhere(PostKey(args.author, args.permlink))
    }

    /**
     * A permlink for a new post from [title] (RN: the slug, with a random suffix when the author already has that
     * permlink). Taken is decided by the chain itself, never by hivemind, which lags behind a post that just
     * landed; and it is never [avoid], the permlink of a pending publish the user chose not to touch. A [scheduled]
     * post always gets the suffix (RN did not): neither the chain nor this device knows what the account's other
     * planned posts are called, or what it publishes before the planned time.
     */
    private suspend fun newPermlink(owner: String, title: String, avoid: String?, scheduled: Boolean = false): String {
        var permlink = Slug.generatePermlink(title, scheduled, env.randomString)
        var tries = 0
        // a permlink that is taken is never returned: publishing under it would edit the post that has it. One deleted
        // here a moment ago counts as taken too: hivemind and this device still show the deleted post under it. Read
        // after the lookup, so a delete recorded while the lookup was out counts
        while (permlink == avoid || env.api.hive.content(owner, permlink) != null || deletedHere(owner, permlink)) {
            if (tries++ >= 5) throw AppException(AppError(ErrorKind.INVALID_INPUT, L.native.editor.couldNotMakeA, false))
            permlink = Slug.generatePermlink(title, true, env.randomString)
        }
        return permlink
    }

    /** [permlink] of [owner] was deleted from this device lately: hivemind and this device still show the deleted post. */
    private fun deletedHere(owner: String, permlink: String) = PostKey(owner, permlink) in env.api.posts.deletedRecently()

    /** The owner's post count before this editor's first publish attempt (RN's cached `post_count`); read once. */
    private var postCountBefore: Int? = null
    private var postCountRead = false

    /** The first tag, a new post's parent_permlink, is one hived takes (none: the default parent). */
    private fun firstTagFits(s: EditorState): Boolean =
        EditorMeta.publishTags(s.tags).firstOrNull()?.let { EditorMeta.isChainPermlink(it) } ?: true

    /** [postingAuthorityStep] for a new post; when it asks, the answer runs the submit again with the same [choice]. */
    private suspend fun authorityStepKeeping(owner: String, choice: Boolean?) {
        try {
            postingAuthorityStep(owner)
        } catch (e: AuthorityPromptNeeded) {
            conflictChoice = choice
            throw e
        }
    }

    /** A new post's first tag is one the chain refuses as a parent_permlink: nothing is signed. */
    private class FirstTagRefused : Exception()

    /** A new post's poll would be over already: nothing is signed ([EditorState.pollEnded]). */
    private class PollIsOver : Exception()

    /** What [submit] leaves to a publish that may be out already: checked once the chain said that a post is still to be made. */
    private fun refuseUnfit(s: EditorState) {
        if (!firstTagFits(s)) throw FirstTagRefused()
        if (s.pollIsOver(env.nowMillis())) throw PollIsOver()
    }

    private suspend fun submitPost(owner: String, s: EditorState): EditorDone {
        // RN first publish digest offer: whether this is the account's first post is asked before anything is sent
        // (a retry keeps the first answer: the post of a lost answer would already count)
        if (!postCountRead) {
            postCountRead = true
            postCountBefore = env.digest.postCountBeforePublish(owner)
        }
        val beneficiaries = publishBeneficiaries(owner, s)
        val json = EditorMeta.stringify(postMetadata(s))
        val hash = PendingPublish.hashOf("", "", s.title, s.body, EditorMeta.publishTags(s.tags))
        // the json_metadata the chain holds, when the check reads it: a post found already published keeps it for its
        // local copy, never metadata made again here (it can differ, e.g. an image ratio not known after a restart)
        var chainJson: String? = null
        var chainParent: String? = null
        val chainHash = { c: com.ecency.core.api.ChainContent ->
            chainJson = c.metadata?.toString()
            chainParent = c.parentPermlink.ifEmpty { null }
            PendingPublish.hashOf("", "", c.title, c.body, c.tags)
        }
        val choice = conflictChoice
        conflictChoice = null
        val was = pending
        var permlink: String? = null
        var authorized = false
        val verdict = PendingCheck.verdict(env, owner, was, hash, chainHash)
        when (verdict) {
            PendingVerdict.PUBLISHED -> return finishPost(owner, was!!.permlink, s, chainJson ?: json, chainParent)
            PendingVerdict.CONFLICT, PendingVerdict.CONFLICT_CHANGED_ELSEWHERE -> when (choice) {
                null -> throw PublishConflict(verdict == PendingVerdict.CONFLICT_CHANGED_ELSEWHERE)
                true -> {
                    authorityStepKeeping(owner, choice)
                    // the user chose to update the post that is already out (comment_options is create-only)
                    // the parent the chain holds (an edit cannot move the post): as the check read it, else read again;
                    // the first tag only when the chain says nothing and the chain could take it as a parent
                    val parent = chainParent ?: env.api.hive.content(owner, was!!.permlink)?.parentPermlink.orEmpty()
                        .ifEmpty { EditorMeta.publishTags(s.tags).firstOrNull()?.takeIf { EditorMeta.isChainPermlink(it) } ?: EditorMeta.DEFAULT_PARENT_PERMLINK }
                    remember(owner, was!!.permlink, hash)
                    broadcast(owner, EditorMeta.editOperations(owner, was.permlink, "", parent, s.title, s.body, json))
                    return finishPost(owner, was.permlink, s, json, parent)
                }
                false -> {
                    // a new post: checked, and its grant asked for, while the post already out is still known, so a
                    // submit the grant prompt runs again avoids that permlink too
                    refuseUnfit(s)
                    authorityStepKeeping(owner, choice)
                    authorized = true
                    pending = null // a new permlink below
                }
            }
            // the chain does not hold it: the first send never landed (the same permlink, so a late landing stays one
            // post), or it landed and was deleted here since; then this is a new post, under another permlink
            PendingVerdict.RESEND -> if (deletedHere(owner, was!!.permlink)) pending = null else permlink = was.permlink
            PendingVerdict.FRESH -> pending = null
        }
        // a resend with other content than was sent before, while the first transaction can still land
        val racing = permlink != null && was != null && hash !in was.hashes
        refuseUnfit(s)
        if (!authorized) authorityStepKeeping(owner, choice)
        if (permlink == null) permlink = newPermlink(owner, s.title, avoid = was?.permlink)
        remember(owner, permlink, hash)
        broadcast(owner, EditorMeta.newPostOperations(owner, permlink, s.title, s.body, s.tags, json, s.reward, beneficiaries), PointActivity.POST)
        if (racing) {
            // both transactions may have landed, in either order: what the chain holds now decides
            val now = env.api.hive.content(owner, permlink)
            if (now != null && chainHash(now) != hash) {
                env.ui.toast(L.native.editor.anEarlierAttemptWas)
                throw PublishConflict()
            }
        }
        return finishPost(owner, permlink, s, json)
    }

    private suspend fun finishPost(owner: String, permlink: String, s: EditorState, json: String, parent: String? = null): EditorDone {
        // hivemind lags the chain: the author's own lists show the post from here until it lists it (live test:
        // the profile opened after a publish showed only older posts, also after two pulls)
        env.api.posts.addLocalPost(localPost(owner, permlink, s, json, parent))
        env.ui.toast(L.alert.successShared)
        // RN maybeRequestReview: publishing is the moment the store rating prompt may be asked for, once
        env.maybeRequestReview()
        // RN maybeOfferFirstPublishDigest: once, after the account's first post, apart from the publish
        env.digest.maybeOfferFirstPublish(owner, postCountBefore)
        if (s.reblog && s.community != null) {
            // RN: best effort after the post is out
            env.background.launch {
                try {
                    val signed = env.signing.broadcast(owner, com.ecency.core.api.broadcast.PostActionOps.reblog(owner, owner, permlink, false))
                    withContext(dispatchers.main) {
                        env.recentPostChanges.reblogged(owner, PostKey(owner, permlink), reblogged = true)
                        env.pointActivities.recordBroadcast(owner, PointActivity.REBLOG, signed)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    ErrorReports.handled(e, "editor.reblog")
                    withContext(dispatchers.main) { env.ui.toast(L.alert.fail) }
                }
            }
        }
        env.emit(AppEvent.PostChanged(PostKey(owner, permlink)))
        return EditorDone.Published(owner, permlink, s.draftId)
    }

    /** A new post as the chain holds it after the publish ([json] as sent), for [PostRepository.addLocalPost]. */
    private fun localPost(owner: String, permlink: String, s: EditorState, json: String, parent: String? = null): Post {
        val now = ChainTime.fromEpochSeconds(env.nowMillis() / 1000)
        // the parent permlink [EditorMeta.newPostOperations] sends, or the one an update of a post already out kept
        val category = parent ?: EditorMeta.publishTags(s.tags).firstOrNull() ?: EditorMeta.DEFAULT_PARENT_PERMLINK
        return Post(
            author = owner, permlink = permlink, category = category, title = s.title, body = s.body,
            metadata = PostMetadata.parse(Json.parseToJsonElement(json)), created = now, updated = now, parentAuthor = "", parentPermlink = category,
        )
    }

    private suspend fun submitSchedule(owner: String, s: EditorState): EditorDone {
        // Ecency posts for the account at the scheduled time: it needs the posting authority (RN grants it here)
        val authorities = try {
            env.chain.authorities(owner)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ErrorReports.quiet(e, "editor.authorities")
            null
        } ?: throw AppException(AppError(ErrorKind.AUTH, L.native.editor.couldNotCheckYour, true))
        if (!authorities.grantsPostingTo()) {
            // the account is changed only after the user said yes to exactly that
            if (!grantApproved) throw GrantNeeded()
            grantApproved = false
            grantPostingAuthority(owner, authorities)
        }
        grantApproved = false
        val beneficiaries = publishBeneficiaries(owner, s)
        val meta = postMetadata(s)
        val permlink = newPermlink(owner, s.title, avoid = null, scheduled = true)
        val options = OperationJson.encode(EditorMeta.commentOptions(owner, permlink, s.reward, beneficiaries))[1]
        env.editorApi.addSchedule(owner, permlink, s.title, s.body, Json.parseToJsonElement(EditorMeta.stringify(meta)), options, s.scheduledFor.orEmpty())
        env.emit(AppEvent.DraftsChanged(owner))
        return EditorDone.Scheduled
    }

    /**
     * An edit that went out from here without an answer: what its author [wrote], the [edit] that makes, and the [body]
     * sent for it (a patch or the whole text). [resumes]: signed here, so the same operations again are the same transaction.
     */
    private class UnansweredEdit(val wrote: List<Any?>, val edit: Comment, val body: String, val resumes: Boolean)

    /**
     * The chain may hold any of these or the text before. A patch is made for one text and garbles another, so another
     * edit goes whole, and only over one of these texts.
     */
    private val unanswered = mutableListOf<UnansweredEdit>()

    private suspend fun submitEdit(owner: String, s: EditorState): EditorDone {
        val p = post ?: throw AppException(AppError(ErrorKind.NOT_FOUND, L.native.editor.fetchFailed, true))
        val wrote = listOf(s.title, s.body, s.tags, s.thumbUrl, s.videoThumbUrls, aiTools)
        // nothing changed since: the edit is what was sent, to the letter (the title of a post it links to may be readable only now)
        val again = unanswered.lastOrNull()?.takeIf { it.wrote == wrote }
        val edit = again?.edit ?: editOf(owner, p, s)
        // the text as the chain keeps it: the next edit's patch starts from it
        var text = if (unanswered.isEmpty()) {
            // the patch is made against the version loaded here: if the post changed on chain since, it would revert that,
            // unless it changed into this very edit (sent before by an editor that is gone): nothing is left to send
            if (changedSinceOpened(owner, p)) env.api.hive.content(owner, p.permlink)?.takeIf { it.holds(edit) }?.body ?: throw changedElsewhere() else null
        } else {
            alreadyIn(owner, p, edit)
        }
        if (text == null) {
            val sent = when {
                // the same transaction; one signed elsewhere would be another, and its patch applied twice
                again?.resumes == true -> again.body
                unanswered.isEmpty() -> EditorMeta.editBody(p.body, s.body)
                else -> s.body
            }
            try {
                broadcast(owner, EditorMeta.editOperations(owner, p.permlink, edit.parentAuthor, edit.parentPermlink, edit.title, sent, edit.jsonMetadata))
            } catch (e: Exception) {
                if (mayBeOut(e)) {
                    again?.let { unanswered -= it }
                    unanswered += UnansweredEdit(wrote, edit, sent, resumes = (e as? BroadcastException.Network)?.pending != null)
                }
                throw e
            }
            text = if (sent == s.body) s.body else Js.trim(s.body)
        }
        unanswered.clear()
        val now = ChainTime.fromEpochSeconds(env.nowMillis() / 1000)
        val edited = p.copy(title = edit.title, body = text, metadata = PostMetadata.parse(Json.parseToJsonElement(edit.jsonMetadata)), updated = now)
        // hivemind has the edit a moment later: until then its own screen, the thread and the next editor show it all the
        // same, and so does a post still shown from its local copy (hivemind has not listed it yet)
        env.api.posts.edited(edited, was = p)
        if (s.kind != EditorKind.EDIT_REPLY) env.api.posts.updateLocalPost(edited)
        env.emit(AppEvent.PostChanged(p.key))
        return EditorDone.Edited(p.key)
    }

    /** The edit of [p] the editor holds, with its whole text. */
    private suspend fun editOf(owner: String, p: Post, s: EditorState): Comment {
        val old = JsValue.parse(p.metadata.rawJson) as? JsValue.Obj
        val meta = EditorMeta.extractMetadata(
            s.body, s.thumbUrl, videoThumbUrls = s.videoThumbUrls, fetchRatios = true,
            postType = (old?.get("type") as? JsValue.Str)?.value, contentType = (old?.get("content_type") as? JsValue.Str)?.value,
            linkedPost = ::linkedPost, imageRatio = ::imageRatio,
        )
        aiToolsValue(old?.get("ai_tools"))?.let { meta["ai_tools"] = it }
        val json = EditorMeta.makeJsonMetadataForUpdate(old?.let { EditorMeta.withoutRemovedImages(it, p.body, s.body) }, meta, s.tags) ?: EditorMeta.makeJsonMetadata(meta, s.tags)
        val title = if (s.kind == EditorKind.EDIT_REPLY) "" else s.title
        return Comment(p.parentAuthor.orEmpty(), p.parentPermlink.orEmpty().ifEmpty { p.category }, owner, p.permlink, title, s.body, EditorMeta.stringify(json))
    }

    /**
     * After a lost answer, before [edit] goes: its text on chain when it is in already, null when it may go. The chain itself
     * is asked, since hivemind is behind it: the edit replaces only the text this editor opened or one it sent itself. A
     * text from elsewhere is never replaced, and nothing goes while nobody can say what is there.
     */
    private suspend fun alreadyIn(owner: String, p: Post, edit: Comment): String? {
        fun unknown() = AppException(AppError(ErrorKind.NETWORK, L.native.editor.couldNotCheckWhether, true, undecided = true))
        val chain: ChainContent
        // hivemind may know of a change that the server asked for the chain has not seen yet
        val listed: Post?
        try {
            chain = env.api.hive.content(owner, p.permlink) ?: throw unknown()
            listed = if (openedFromLocal) null else env.api.posts.getPost(owner, p.permlink, owner, refresh = true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ErrorReports.quiet(e, "editor.lastUpdate")
            throw unknown()
        }
        val sent = unanswered.map { it.edit }
        fun Post.reads(title: String, body: String) = (depth > 0 || this.title == title) && Js.trim(this.body) == Js.trim(body)
        return when {
            chain.holds(edit) -> chain.body
            !chain.isAsOpened(p) && sent.none { chain.holds(it) } -> throw changedElsewhere()
            listed != null && !listed.reads(p.title, p.body) && sent.none { listed.reads(it.title, it.body) } -> throw unknown()
            else -> null
        }
    }

    private fun changedElsewhere() = AppException(AppError(ErrorKind.INVALID_INPUT, L.native.editor.thisPostWasChanged, false))

    /** Whether an edit that failed with [e] may be on chain all the same: not what a node refused or never got, nor one whose signing its author closed. */
    private fun mayBeOut(e: Exception): Boolean = when (e) {
        is BroadcastException.Network -> e.undecided || e.pending?.mayHaveLanded != false
        is BroadcastException.Unconfirmed -> true
        is BroadcastException -> false
        is AuthException.Cancelled -> e.mayHaveSigned
        else -> env.walletSends.mayHaveReachedSigner(e)
    }

    /** The chain shows what [edit] makes of the post; a patch leads to the trimmed text. */
    private fun ChainContent.holds(edit: Comment): Boolean = isAsSetBy(edit) || isAsSetBy(edit.copy(body = Js.trim(edit.body)))

    /**
     * The chain shows [p] as this editor opened it: the whole json_metadata, tags included, as the chain keeps it (the parsed
     * tags drop repeats). A reply has no title of its own; hivemind may name it after its post.
     */
    private fun ChainContent.isAsOpened(p: Post): Boolean =
        (p.depth > 0 || title == p.title) && body == p.body && (metadata == null || metadata == com.ecency.core.api.json.SafeJson.parseOrNull(p.metadata.rawJson))

    /** [p] is not what the chain holds any more: it was edited after this editor opened it. */
    private suspend fun changedSinceOpened(owner: String, p: Post): Boolean {
        if (!openedFromLocal) return env.api.posts.getPost(owner, p.permlink, owner, refresh = true).let { it != null && it.updated != p.updated }
        // opened from this device's copy of a just-published post: hivemind's copy (when it arrives) carries the
        // block's time, never this device's, so the chain itself says whether the text or metadata changed elsewhere
        val chain = env.api.hive.content(owner, p.permlink) ?: return false
        return !chain.isAsOpened(p)
    }

    private suspend fun submitReply(owner: String, s: EditorState): EditorDone {
        val parent = post ?: throw AppException(AppError(ErrorKind.NOT_FOUND, L.native.editor.fetchFailed, true))
        val json = EditorMeta.stringify(EditorModels.replyMetadata(env, s.body, parent.metadata.tags))
        val hash = PendingPublish.hashOf(parent.author, parent.permlink, "", s.body)
        val choice = conflictChoice
        conflictChoice = null
        val was = pending
        var permlink: String? = null
        var send = true
        val verdict = PendingCheck.verdict(env, owner, was, hash) { PendingPublish.hashOf(it.parentAuthor, it.parentPermlink, "", it.body) }
        when (verdict) {
            PendingVerdict.PUBLISHED -> {
                permlink = was!!.permlink
                send = false
            }
            PendingVerdict.CONFLICT, PendingVerdict.CONFLICT_CHANGED_ELSEWHERE -> when (choice) {
                null -> throw PublishConflict(verdict == PendingVerdict.CONFLICT_CHANGED_ELSEWHERE)
                true -> permlink = was!!.permlink
                false -> pending = null
            }
            PendingVerdict.RESEND -> if (deletedHere(owner, was!!.permlink)) pending = null else permlink = was.permlink
            PendingVerdict.FRESH -> pending = null
        }
        // a new reply never reuses the permlink of the one that is out (same millisecond on a coarse clock)
        if (permlink == null) permlink = Comments.replyPermlink(parent.author, env.nowMillis()).let { if (it == was?.permlink) Comments.replyPermlink(parent.author, env.nowMillis() + 1) else it }
        if (send) {
            remember(owner, permlink, hash)
            broadcast(owner, EditorMeta.editOperations(owner, permlink, parent.author, parent.permlink, "", s.body, json), PointActivity.COMMENT)
        }
        val now = ChainTime.fromEpochSeconds(env.nowMillis() / 1000)
        val local = Post(
            author = owner, permlink = permlink, category = parent.category, body = s.body, metadata = PostMetadata(tags = parent.metadata.tags),
            created = now, updated = now, depth = parent.depth + 1, parentAuthor = parent.author, parentPermlink = parent.permlink,
        )
        val root = if (args.rootAuthor.isNotEmpty() && args.rootPermlink.isNotEmpty()) PostKey(args.rootAuthor, args.rootPermlink) else parent.key
        env.api.posts.addLocalComment(root, local)
        env.replyPostedElsewhere(parent.key)
        env.emit(AppEvent.CommentPosted(root, local.key))
        return EditorDone.Replied(local.key)
    }

    companion object {
        /** RN's form timer: the local draft is written this long after the last change. */
        const val LOCAL_SAVE_DELAY_MILLIS = 300L

        /** How many of the model's own edits the text field may be behind: one a frame at most, a burst of uploads. */
        private const val SHOWN_BODIES = 16
        const val MAX_TITLE_LENGTH = 250
        const val MAX_DESCRIPTION_LENGTH = 255

        /** RN SUPPORT_SETTINGS_FETCH_TIMEOUT_MS. */
        const val SUPPORT_SETTINGS_TIMEOUT_MILLIS = 4000L
        const val PREF_DEFAULT_REWARD = "editor.defaultRewardType"

        /** RN BUILD_DEBOUNCE_MS. */
        const val RC_DEBOUNCE_MILLIS = 800L

        /** The SDK's staleTime for the curve parameters: they change at a hardfork only. */
        const val RC_PARAMS_MAX_AGE_MILLIS = 24L * 60 * 60 * 1000
        val RC_PRECHECK_TITLE: String get() = L.alert.rcPrecheckTitle
        val RC_PRECHECK_BODY: String get() = L.alert.rcPrecheckBody
    }
}

/** Helpers the editor shares with the quick reply sheet. */
object EditorModels {
    /** RN _submitReply's json_metadata: extracted links and images, type "comment", the parent's tags (or "ecency"). */
    suspend fun replyMetadata(env: AppEnvironment, body: String, parentTags: List<String>): JsValue.Obj {
        val meta = EditorMeta.extractMetadata(
            body, fetchRatios = true, postType = "comment",
            linkedPost = { a, p -> env.api.posts.getPost(a, p, "")?.let { LinkedPost(it.title) } },
            imageRatio = { env.imageRatios(it) },
        )
        return EditorMeta.makeJsonMetadata(meta, parentTags.ifEmpty { listOf("ecency") })
    }
}
