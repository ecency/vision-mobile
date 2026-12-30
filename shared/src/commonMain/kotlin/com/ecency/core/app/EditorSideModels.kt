package com.ecency.core.app

import com.ecency.core.api.EcencyHttpException
import com.ecency.core.api.community.CommunitySort
import com.ecency.core.api.ecency.GalleryImage
import com.ecency.core.api.ecency.ImageSigning
import com.ecency.core.api.ecency.ImageUploader
import com.ecency.core.api.ecency.RemoteDraft
import com.ecency.core.api.ecency.ScheduledPost
import com.ecency.core.api.ecency.Snippet
import com.ecency.core.api.ecency.UploadFile
import com.ecency.core.auth.AuthException
import com.ecency.core.editor.MediaInsert
import com.ecency.core.editor.MediaInsertStatus
import com.ecency.core.l10n.L
import com.ecency.core.render.RenderHelper
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlin.coroutines.cancellation.CancellationException

// ---- drafts, schedules, templates (RN screens/drafts) ----

/** A new post that is only on this device (RN "Unsynced Draft"): its [slot] in [LocalDrafts], and what opens its editor. */
data class UnsyncedDraft(val slot: String, val draft: LocalDraft, val args: EditorArgs)

data class DraftsState(
    val username: String? = null,
    /** 0 drafts, 1 schedules, 2 templates. */
    val tab: Int = 0,
    val drafts: List<RemoteDraft> = emptyList(),
    val templates: List<RemoteDraft> = emptyList(),
    val schedules: List<ScheduledPost> = emptyList(),
    /** The new posts that are only on this device, the last changed first; shown above the saved drafts. */
    val unsynced: List<UnsyncedDraft> = emptyList(),
    val loadingDrafts: Boolean = false,
    val loadingSchedules: Boolean = false,
    val loaded: Boolean = false,
    val refreshing: Boolean = false,
    val draftsEnd: Boolean = false,
    val schedulesEnd: Boolean = false,
    /** Long-pressed rows: draft and template ids, and schedule ids, kept apart as in RN. */
    val selectedDrafts: Set<String> = emptySet(),
    val selectedSchedules: Set<String> = emptySet(),
    /** Rows with a request running (clone, delete, move). */
    val busy: Set<String> = emptySet(),
    val error: AppError? = null,
    /** The last load of the drafts list (drafts and templates), or of the schedules, failed: it pages again after Retry. */
    val draftsFailed: Boolean = false,
    val schedulesFailed: Boolean = false,
    /** Each row's summary by its body: RN's plain text of 100 characters, cut at a word. */
    val summaries: Map<String, String> = emptyMap(),
) {
    val hasSelection: Boolean get() = if (tab == 1) selectedSchedules.isNotEmpty() else selectedDrafts.isNotEmpty()
    /** The shown tab's list stopped paging for its own failed load (#3782: the list pages as it scrolls, never in a loop). */
    val loadFailed: Boolean get() = if (tab == 1) schedulesFailed else draftsFailed

    /** The shown tab has nothing to list: known only from a load that went through, a failed one says so instead. */
    val showsEmpty: Boolean get() = loaded && !loadFailed && when (tab) {
        0 -> !loadingDrafts && drafts.isEmpty() && unsynced.isEmpty()
        1 -> !loadingSchedules && schedules.isEmpty()
        else -> !loadingDrafts && templates.isEmpty()
    }
}

/**
 * Where an offset list goes on ([next]; null: at its end). A row deleted here moves every row behind it up by one on
 * the server, so the next page starts one row earlier for each, or it would skip as many others. Pages and deletions
 * take [turn], one after the other: an offset means what it meant when it was worked out.
 */
private class PageCursor {
    val turn = Mutex()
    var next: Int? = 0

    /** Offsets asked for since the first page: one offered again ends the list (#3782 review). */
    private val asked = mutableSetOf<Int>()

    fun reset() {
        next = 0
        asked.clear()
    }

    fun asking(offset: Int) {
        asked += offset
    }

    fun offered(offset: Int?): Int? = offset?.takeIf { it !in asked }

    fun deleted() {
        val back = ((next ?: return) - 1).coerceAtLeast(0)
        next = back
        asked.removeAll { it > back }
    }
}

class DraftsModel internal constructor(private val env: AppEnvironment, tab: Int) :
    StateModel<DraftsState>(DraftsState(tab = tab.coerceIn(0, 2)), env.dispatchers) {

    private var all: List<RemoteDraft> = emptyList()
    private val draftPages = PageCursor()
    private val schedulePages = PageCursor()
    private var draftsJob: Job? = null
    private var schedulesJob: Job? = null
    private var started = false

    fun start() {
        if (started) return
        started = true
        scope.launch {
            env.session.awaitLoaded()
            reload()
        }
        // RN draftsScreen.tsx: each row shows postBodySummary(item, 100), worked out off the main thread
        scope.launch {
            state.map { s -> (s.drafts + s.templates).map { it.body }.toSet() + s.schedules.map { it.body } + s.unsynced.map { it.draft.body } }
                .distinctUntilChanged()
                .collect { bodies ->
                    val missing = bodies - current.summaries.keys
                    val platform = (env.renderer as? RenderHelperPostBodyRenderer)?.platform ?: RenderHelper.Platform.ANDROID
                    val made = withContext(env.dispatchers.render) {
                        val helper = RenderHelper(env.proxyBase)
                        missing.associateWith { helper.postBodySummary(it, SUMMARY_LENGTH, platform) }
                    }
                    setState { it.copy(summaries = it.summaries.filterKeys { k -> k in bodies } + made) }
                }
        }
        scope.launch {
            env.events.collect { e ->
                when (e) {
                    is AppEvent.SessionChanged -> reload()
                    is AppEvent.DraftsChanged -> if (e.username == current.username) reload(keep = true)
                    else -> {}
                }
            }
        }
    }

    fun setTab(tab: Int) = setState { it.copy(tab = tab.coerceIn(0, 2)) }

    /** Pull to refresh: both lists again. */
    fun refresh() {
        setState { it.copy(refreshing = true) }
        reload(keep = true)
    }

    private fun reload(keep: Boolean = false) {
        val user = env.session.current.username
        draftsJob?.cancel()
        schedulesJob?.cancel()
        all = if (keep && user == current.username) all else emptyList()
        draftPages.reset()
        schedulePages.reset()
        // another account's rows never stay on screen
        setState { s -> if (keep && user == s.username) s.copy(error = null, draftsFailed = false, schedulesFailed = false) else DraftsState(username = user, tab = s.tab) }
        if (user == null) return
        loadDrafts(user, reset = true)
        loadSchedules(user, reset = true)
        refreshLocalDraft()
    }

    /** The list's end came into view. */
    fun loadMore() {
        val user = current.username ?: return
        if (current.tab == 1) loadSchedules(user, reset = false) else loadDrafts(user, reset = false)
    }

    private fun publishDrafts(s: DraftsState) = s.copy(drafts = all.filterNot { it.isTemplate }, templates = all.filter { it.isTemplate })

    private fun loadDrafts(user: String, reset: Boolean) {
        if (draftsJob?.isActive == true) return
        if (draftPages.next == null) return
        setState { it.copy(loadingDrafts = true) }
        draftsJob = scope.launch {
            try {
                draftPages.turn.withLock { readDrafts(user, reset) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                setState { it.copy(loadingDrafts = false, loaded = true, refreshing = false, error = AppError.from(e, "drafts.loadDrafts"), draftsFailed = true) }
            }
        }
    }

    private suspend fun readDrafts(user: String, reset: Boolean) {
        var next: Int? = draftPages.next
        var pages = 0
        var fresh = if (reset) emptyList() else all
        // RN: a tab that is still empty (only templates so far, or none) keeps loading, 5 pages at most
        do {
            val asking = next ?: break
            draftPages.asking(asking)
            val before = fresh.size
            val page = env.editorApi.drafts(user, asking)
            fresh = (fresh + page.items).distinctBy { it.id }
            // the list pages by itself while its end is in view: a page that brings nothing new, or a cursor
            // already asked for, is its end, never a loop over the same rows
            next = draftPages.offered(page.nextOffset)?.takeIf { fresh.size > before }
            pages++
            val shown = if (current.tab == 2) fresh.count { it.isTemplate } else fresh.count { !it.isTemplate }
        } while (next != null && shown == 0 && pages < AUTO_FETCH_PAGE_BUDGET)
        all = fresh
        draftPages.next = next
        setState { publishDrafts(it).copy(loadingDrafts = false, loaded = true, refreshing = false, draftsEnd = next == null, draftsFailed = false,
            // the schedules list's failure keeps its message and Retry
            error = if (it.schedulesFailed) it.error else null) }
    }

    private fun loadSchedules(user: String, reset: Boolean) {
        if (schedulesJob?.isActive == true) return
        if (schedulePages.next == null) return
        setState { it.copy(loadingSchedules = true) }
        schedulesJob = scope.launch {
            try {
                schedulePages.turn.withLock {
                    val offset = schedulePages.next ?: 0
                    schedulePages.asking(offset)
                    val known = if (reset) emptySet() else current.schedules.map { it.id }.toSet()
                    val page = env.editorApi.schedules(user, offset)
                    // as the drafts: nothing new, or a cursor already asked for, ends the list
                    schedulePages.next = schedulePages.offered(page.nextOffset)?.takeIf { page.items.any { it.id !in known } }
                    setState { s ->
                        val list = ((if (reset) emptyList() else s.schedules) + page.items).distinctBy { it.id }
                        s.copy(schedules = list, loadingSchedules = false, schedulesEnd = schedulePages.next == null, schedulesFailed = false)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                setState { it.copy(loadingSchedules = false, error = AppError.from(e, "drafts.loadSchedules"), schedulesFailed = true) }
            }
        }
    }

    /** Long press, or a tap while a selection is open. */
    fun toggleSelected(id: String) = setState { s ->
        if (s.tab == 1) s.copy(selectedSchedules = s.selectedSchedules.toggle(id)) else s.copy(selectedDrafts = s.selectedDrafts.toggle(id))
    }

    private fun Set<String>.toggle(id: String) = if (id in this) this - id else this + id

    fun clearSelection() = setState { it.copy(selectedDrafts = emptySet(), selectedSchedules = emptySet()) }

    private fun act(id: String, done: () -> Unit = {}, block: suspend (user: String) -> Unit) {
        val user = current.username ?: return
        if (id in current.busy) return
        setState { it.copy(busy = it.busy + id) }
        scope.launch {
            try {
                block(user)
                done()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReports.handled(e, "drafts.action")
                env.ui.toast(L.alert.fail)
            } finally {
                setState { it.copy(busy = it.busy - id) }
            }
        }
    }

    /** After the UI's confirm ("Are you sure you want to remove?"). */
    fun deleteDraft(id: String) = act(id) { user ->
        remove(user, id, schedule = false)
        fillEmptyList()
    }

    private suspend fun remove(user: String, id: String, schedule: Boolean) = (if (schedule) schedulePages else draftPages).turn.withLock {
        if (schedule) {
            env.editorApi.deleteSchedule(user, id)
            schedulePages.deleted()
            setState { it.copy(schedules = it.schedules.filter { s -> s.id != id }, selectedSchedules = it.selectedSchedules - id) }
        } else {
            env.editorApi.deleteDraft(user, id)
            draftPages.deleted()
            // its device copy too (one kept for a publish that may have gone out has no draft left to open it)
            env.localDrafts.delete(user, LocalDrafts.draft(id))
            env.keptPhotos.dropAll(user, LocalDrafts.draft(id))
            all = all.filter { it.id != id }
            setState { publishDrafts(it).copy(selectedDrafts = it.selectedDrafts - id) }
        }
    }

    /** Everything shown was deleted and there is more behind it: no row is left whose end would ask for it. */
    private fun fillEmptyList() {
        val s = current
        val rows = if (s.tab == 1) s.schedules else if (s.tab == 2) s.templates else s.drafts
        if (rows.isEmpty() && !(if (s.tab == 1) s.schedulesEnd else s.draftsEnd)) loadMore()
    }

    /** RN clone: a new draft titled "Copy of <title>". */
    fun cloneDraft(id: String) {
        val draft = all.firstOrNull { it.id == id } ?: return
        act(id) { user ->
            val meta = runCatching { Json.parseToJsonElement(draft.metaJson) }.getOrNull() ?: kotlinx.serialization.json.JsonObject(emptyMap())
            env.editorApi.addDraft(user, L.native.editorSide.copyOf(title = draft.title), draft.body, draft.tags.joinToString(" "), meta)
            reload(keep = true)
        }
    }

    fun deleteSchedule(id: String) = act(id) { user ->
        remove(user, id, schedule = true)
        fillEmptyList()
    }

    /** After the UI's "Are you sure to move to drafts?". */
    fun moveScheduleToDrafts(id: String) = act(id, done = { env.ui.toast(L.alert.successMoved) }) { user ->
        env.editorApi.moveScheduleToDrafts(user, id)
        reload(keep = true)
    }

    /** After the UI's "Are you sure you want to remove all selected items?": RN's toast for all, none or some failing. */
    fun deleteSelected() {
        val user = current.username ?: return
        val schedules = current.tab == 1
        val ids = (if (schedules) current.selectedSchedules else current.selectedDrafts).toList()
        if (ids.isEmpty()) return
        setState { it.copy(busy = it.busy + ids) }
        scope.launch {
            var failed = 0
            for (id in ids) {
                try {
                    remove(user, id, schedules)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    ErrorReports.handled(e, "drafts.delete")
                    failed++
                }
            }
            env.ui.toast(
                when (failed) {
                    0 -> L.alert.success
                    ids.size -> L.alert.fail
                    else -> L.native.editorSide.deletionsFailed(failed = failed.toString(), total = ids.size)
                },
            )
            setState { it.copy(busy = it.busy - ids.toSet(), selectedDrafts = emptySet(), selectedSchedules = emptySet()) }
            fillEmptyList()
        }
    }

    /** The new posts kept on this device are read again: one may have been written, saved or cleared elsewhere. */
    fun refreshLocalDraft() {
        val user = current.username ?: return
        scope.launch {
            val unsynced = env.localDrafts.unsynced(user)
            setState { if (it.username == user) it.copy(unsynced = unsynced) else it }
        }
    }

    companion object {
        /** RN AUTO_FETCH_PAGE_BUDGET. */
        const val AUTO_FETCH_PAGE_BUDGET = 5

        /** RN draftsScreen.tsx: a row's summary is 100 characters. */
        const val SUMMARY_LENGTH = 100
    }
}

// ---- image gallery and uploads (RN uploadsGalleryModal) ----

/**
 * The one signed image upload of the app (the editor's uploads, a wave's image): [file] goes to the image host for
 * [user], signed with that account's key or token whoever is signed in by the time it runs. The size guard, the
 * retries and the stall timeout are [ImageUploader]'s; the address the host answers with is accepted only when it
 * is a clean https url on the image host, and the image's ratio is remembered for `image_ratios`.
 */
internal object ImageUploads {
    suspend fun upload(env: AppEnvironment, user: String, file: PickedImage, onProgress: (sent: Long, total: Long) -> Unit = { _, _ -> }): String {
        val account = env.accounts.vaultAccount(user) ?: throw AuthException.NotSignedIn()
        // signing is crypto: never on the main thread
        val token = kotlinx.coroutines.withContext(env.dispatchers.io) { ImageSigning.token(account, env.nowMillis()) }
        val url = ImageUploader(env.imageTransport, env.imageHost, env.uploadRetryDelay).upload(UploadFile(file.bytes, file.name, file.mime), token, onProgress)
        // what the host answered goes into a post body: only a clean https url on the image host is accepted
        if (!UploadNames.isSafeUrl(url, env.imageHost)) throw EcencyHttpException(200, "The image host returned an unexpected address.")
        if (file.width > 0 && file.height > 0) env.knownImageRatios[url] = file.width.toDouble() / file.height
        return url
    }

    /** For a composer's one picture: [ImageNotSent] when it may still get through later. */
    suspend fun uploadOrKeep(env: AppEnvironment, user: String, image: PickedImage): String = try {
        upload(env, user, image)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw if (ImageUploader.mayPassLater(e)) ImageNotSent(image, e) else e
    }
}

/** An upload that did not get through but may later: the composer keeps [image] for "Try again" (one taken in the app is nowhere else). */
internal class ImageNotSent(val image: PickedImage, override val cause: Exception) : Exception(cause.message, cause)

object UploadsCopy {
    /** A photo taken in the app before it was closed, offered with "Try again" ([KeptPhotos]). */
    val PHOTO_WAITS: String get() = L.native.ui.editor.photoWaits

    /** RN uploads gallery "+" pill: images go into the gallery, not into the body. */
    val ADD_TO_GALLERY: String get() = L.native.uploads.addToGallery

    /** RN uploadsGalleryContent's empty list. */
    val NO_IMAGES: String get() = L.uploadsModal.labelNoImages

    /** RN uploadsGalleryContent's question before the marked images leave the uploads. */
    val DELETE_CONFIRM: String get() = L.uploadsModal.confirmDelete
}

/** An image the platform picked and prepared (HEIC converted, resized to 1920 px, off the main thread). */
class PickedImage(val bytes: ByteArray, val name: String, val mime: String, val width: Int = 0, val height: Int = 0) {
    /** Its id among the photos taken in the app ([KeptPhotos.mark]); null for one that is in a library or elsewhere too. */
    internal var kept: String? = null
}

data class UploadsState(
    val username: String? = null,
    val images: List<GalleryImage> = emptyList(),
    val loading: Boolean = false,
    val loaded: Boolean = false,
    val endReached: Boolean = false,
    /** Uploads running now. */
    val uploading: Int = 0,
    /** 0..1 over the running uploads, null when none run. */
    val progress: Float? = null,
    /** Gallery rows picked for delete (RN's delete mode). */
    val selected: Set<String> = emptySet(),
    /** The picked rows are being deleted ([UploadsModel.deleteSelected]): no second delete until it ended. */
    val deleting: Boolean = false,
    /** RN's "Fail!" alert body after uploads failed; the UI shows it once and calls [UploadsModel.clearAlert]. */
    val alert: String? = null,
    /** Pictures of [alert] wait for "Try again" ([UploadsModel.retry]). */
    val canRetry: Boolean = false,
    val error: AppError? = null,
) {
    /** The last load failed: its error, with a retry ([UploadsModel.refresh]); images already shown stay under it. */
    val showsError: Boolean get() = loaded && error != null

    /** The account has no uploads (RN's "No Existing Uploads..."). */
    val showsEmpty: Boolean get() = loaded && error == null && images.isEmpty() && endReached

    /** More pages to load; not while an error shows (its retry starts over). */
    val showsLoadMore: Boolean get() = loaded && !endReached && !showsError
}

/**
 * Uploads for one editor and the account's image gallery. An upload belongs to the account that owns the
 * editor: it is signed with that account's key or token even when another account is signed in by the time it
 * runs. Nothing here touches the main thread with image bytes; the platform hands over prepared files.
 */
class UploadsModel internal constructor(private val env: AppEnvironment, private val editor: EditorModel?) :
    StateModel<UploadsState>(UploadsState(), env.dispatchers) {

    private val pages = PageCursor()
    private var listJob: Job? = null
    private val uploadJobs = mutableListOf<Job>()

    /** Filenames whose "Uploading..." placeholder is in the body and not resolved yet (RN prepareInsertDispatch). */
    private val inFlight = mutableSetOf<String>()
    private val sent = mutableMapOf<String, Long>()
    private val totals = mutableMapOf<String, Long>()

    private fun owner(): String? = editor?.current?.owner ?: env.session.current.username

    fun start() {
        if (current.loaded || current.loading) return
        refresh()
    }

    fun refresh() {
        val user = owner() ?: return
        listJob?.cancel()
        pages.reset()
        setState { it.copy(username = user, loading = false) }
        load(reset = true)
    }

    fun loadMore() = load(reset = false)

    private fun load(reset: Boolean) {
        val user = owner() ?: return
        if (listJob?.isActive == true || pages.next == null) return
        setState { it.copy(loading = true) }
        listJob = scope.launch {
            try {
                pages.turn.withLock {
                    val page = env.editorApi.images(user, pages.next ?: 0)
                    pages.next = page.nextOffset
                    setState { s ->
                        s.copy(images = ((if (reset) emptyList() else s.images) + page.items).distinctBy { it.id.ifEmpty { it.url } }, loading = false, loaded = true, endReached = page.nextOffset == null, error = null)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                setState { it.copy(loading = false, loaded = true, error = AppError.from(e, "uploads.load")) }
            }
        }
    }

    /** Pictures whose upload failed and could still pass, each with its `insert`: one taken here is nowhere else. */
    private val failed = mutableListOf<Pair<PickedImage, Boolean>>()

    init {
        if (editor != null) scope.launch { offerKept(editor) }
    }

    /** The photos taken for this text whose upload ended with the app, once the text is there ("Restore ...?" first). */
    private suspend fun offerKept(editor: EditorModel) {
        val owner = editor.textIsThere()
        val waiting = env.keptPhotos.of(owner, editor.paidScope).filter { it.kept !in editor.unsentPhotos }
        if (waiting.isEmpty()) return
        editor.unsentPhotos += waiting.mapNotNull { it.kept }
        failed += waiting.map { it to true }
        setState { it.copy(alert = it.alert ?: UploadsCopy.PHOTO_WAITS, canRetry = true) }
    }

    /** The message was read; the pictures it was about are given up. */
    fun clearAlert() {
        giveUp(failed.mapNotNull { it.first.kept })
        failed.clear()
        setState { it.copy(alert = null, canRetry = false) }
    }

    /** Photos taken here ([PickedImage.kept]) that nobody wants any more, or that no server takes. */
    private fun giveUp(photos: List<String>) {
        val owner = owner() ?: return
        editor?.unsentPhotos?.removeAll(photos.toSet())
        env.keptPhotos.dropLater(owner, photos)
    }

    /** "Try again" on the message (RN had none: a picture taken in the app was gone). */
    fun retry() {
        val again = failed.toList()
        failed.clear()
        setState { it.copy(alert = null, canRetry = false) }
        again.groupBy({ it.second }, { it.first }).forEach { (insert, files) -> upload(files, insert) }
    }

    /**
     * Preparing picked files: it belongs to these uploads and must not stop when the screen leaves composition. The post
     * waits for it as for the upload that follows, or it could go out without the picture.
     */
    fun launch(block: suspend () -> Unit) {
        scope.launch {
            editor?.uploadsChanged(1)
            try {
                block()
            } finally {
                editor?.uploadsChanged(-1)
            }
        }
    }

    /**
     * [launch] for the iPhone, whose pickers read the chosen files themselves: the post waits until the returned
     * [Closeable] is closed.
     */
    fun reading(): Closeable {
        editor?.uploadsChanged(1)
        return Closeable(Job().also { job -> job.invokeOnCompletion { editor?.uploadsChanged(-1) } })
    }

    private fun dispatch(items: List<MediaInsert>) {
        val model = editor ?: return
        // RN prepareInsertDispatch: uploads of other batches that still own a placeholder must not be touched
        val names = items.mapNotNull { it.filename?.takeIf { n -> n.isNotEmpty() } }.toSet()
        val others = inFlight.filter { it !in names }
        items.forEach { item ->
            val name = item.filename?.takeIf { it.isNotEmpty() } ?: return@forEach
            if (item.status == MediaInsertStatus.UPLOADING) inFlight += name else inFlight -= name
        }
        model.insertMedia(items, others)
    }

    /** Gallery taps: the chosen images go in at the caret. */
    fun insert(urls: List<String>) = dispatch(urls.map { MediaInsert(url = it, status = MediaInsertStatus.READY) })

    /**
     * Uploads [files]. With [insert] each gets an "Uploading..." placeholder at the caret that becomes the image
     * (or disappears when its upload fails); without, the images are only added to the gallery (RN addToUploads).
     */
    fun upload(files: List<PickedImage>, insert: Boolean) {
        if (insert && editor != null && !editor.hasItsText) {
            uploadOnceTextIsThere(files, editor)
            return
        }
        val user = owner() ?: return
        val sized = files.filter { it.bytes.size <= ImageUploader.MAX_BYTES }
        if (sized.size < files.size) setState { it.copy(alert = TOO_LARGE) }
        // the name goes into the body as "(Uploading... NAME)": only harmless characters, and unique among running uploads
        val taken = inFlight.toMutableSet()
        val accepted = sized.map { file ->
            var name = UploadNames.safe(file.name)
            var n = 2
            while (name in taken) name = UploadNames.numbered(UploadNames.safe(file.name), n++)
            taken += name
            if (name == file.name) file else PickedImage(file.bytes, name, file.mime, file.width, file.height).also { it.kept = file.kept }
        }
        if (accepted.isEmpty()) return
        if (insert) dispatch(accepted.map { MediaInsert(filename = it.name, status = MediaInsertStatus.UPLOADING) })
        setState { it.copy(uploading = it.uploading + accepted.size, progress = it.progress ?: 0f) }
        editor?.uploadsChanged(accepted.size)
        val job = scope.launch {
            val failures = mutableListOf<Throwable>()
            try {
                coroutineScope {
                    accepted.mapIndexed { index, file ->
                        val id = "${file.name}#$index#${env.nowMillis()}"
                        async {
                            try {
                                if (editor != null) env.keptPhotos.keep(user, file) { editor.paidScope }
                                val url = uploadOne(user, file, id)
                                if (insert) dispatch(listOf(MediaInsert(url = url, filename = file.name, status = MediaInsertStatus.READY))) else addToGallery(user, url)
                                if (editor != null) file.kept?.let { arrived(editor, file, it, url) }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                ErrorReports.quiet(e, "uploads.upload")
                                failures += e
                                if (ImageUploader.mayPassLater(e)) failed += file to insert else giveUp(listOfNotNull(file.kept))
                                if (insert) dispatch(listOf(MediaInsert(filename = file.name, status = MediaInsertStatus.FAILED)))
                            } finally {
                                sent.remove(id)
                                totals.remove(id)
                                setState { s -> (s.uploading - 1).coerceAtLeast(0).let { left -> s.copy(uploading = left, progress = if (left == 0) null else s.progress) } }
                                editor?.uploadsChanged(-1)
                            }
                        }
                    }.awaitAll()
                }
            } catch (e: CancellationException) {
                // cancelled by the user: nothing of these uploads stays in the body
                if (insert) dispatch(accepted.filter { it.name in inFlight }.map { MediaInsert(filename = it.name, status = MediaInsertStatus.FAILED) })
                throw e
            }
            if (failures.isNotEmpty()) {
                val messages = failures.map { ImageUploader.message(it) }.distinct()
                val text = if (failures.size > 1) L.native.editorSide.uploadsFailed(count = failures.size, messages = messages.joinToString("\n")) else messages.first()
                setState { it.copy(alert = text, canRetry = failed.isNotEmpty()) }
            }
            if (!insert) refresh()
        }
        running(job)
    }

    private fun running(job: Job) {
        uploadJobs += job
        job.invokeOnCompletion { uploadJobs -= job }
    }

    /**
     * The text is still read (the system may end the app behind the camera, whose photo then comes first), or asked about:
     * it would replace what is put in now. The photos taken here are on the device meanwhile.
     */
    private fun uploadOnceTextIsThere(files: List<PickedImage>, editor: EditorModel) {
        editor.uploadsChanged(1)
        running(
            scope.launch {
                try {
                    val owner = editor.state.first { it.owner != null }.owner!!
                    files.forEach { env.keptPhotos.keep(owner, it) { editor.paidScope } }
                    editor.textIsThere()
                    upload(files, insert = true)
                } finally {
                    editor.uploadsChanged(-1)
                }
            },
        )
    }

    /** [files] were just taken with the camera, for the text: they stay on the device until they are in it ([KeptPhotos]). */
    fun uploadTaken(files: List<PickedImage>) {
        files.forEach { editor?.unsentPhotos?.add(env.keptPhotos.mark(it)) }
        upload(files, insert = true)
    }

    /**
     * [file] got through as [url]: the photo [id] goes with the next save of the text that has the address
     * ([EditorModel.placedPhotos]). Its place in the text can be gone by now (the writer took it out, or wrote the text
     * anew): then it is offered again.
     */
    private suspend fun arrived(editor: EditorModel, file: PickedImage, id: String, url: String) {
        if (url !in editor.current.body) {
            failed += file to true
            setState { it.copy(alert = it.alert ?: UploadsCopy.PHOTO_WAITS, canRetry = true) }
            return
        }
        editor.unsentPhotos -= id
        editor.placedPhotos[id] = url
        withContext(NonCancellable) { editor.saveLocal() }
    }

    private suspend fun uploadOne(user: String, file: PickedImage, id: String): String =
        ImageUploads.upload(env, user, file) { done, total ->
            // called from the transport's thread: hop to main before touching state
            scope.launch {
                sent[id] = done
                totals[id] = total
                val all = totals.values.sum()
                if (all > 0) setState { it.copy(progress = if (it.uploading == 0) null else (sent.values.sum().toFloat() / all).coerceIn(0f, 1f)) }
            }
        }

    private suspend fun addToGallery(user: String, url: String) {
        try {
            env.editorApi.addImage(user, url)
        } catch (e: CancellationException) {
            throw e
        } catch (e: EcencyHttpException) {
            // 409: the image is in the gallery already (RN refreshes instead of failing)
            if (e.status != 409) env.ui.toast(L.alert.fail)
        }
    }

    /** Stops every running upload; their placeholders leave the body. */
    fun cancelUploads() {
        uploadJobs.toList().forEach { it.cancel() }
        val waiting = failed.mapNotNull { it.first.kept }
        giveUp(editor?.unsentPhotos.orEmpty().filter { it !in waiting })
    }

    fun toggleSelected(id: String) = setState { it.copy(selected = if (id in it.selected) it.selected - id else it.selected + id) }

    fun clearSelection() = setState { it.copy(selected = emptySet()) }

    /** RN useMediaDeleteMutation: the selected gallery images, one request each, after the UI's [UploadsCopy.DELETE_CONFIRM]. */
    fun deleteSelected() {
        val user = owner() ?: return
        val ids = current.selected.toList()
        if (ids.isEmpty() || current.deleting) return
        setState { it.copy(deleting = true) }
        scope.launch {
            try {
                for (id in ids) {
                    pages.turn.withLock {
                        env.editorApi.deleteImage(user, id)
                        pages.deleted()
                        setState { it.copy(images = it.images.filter { img -> img.id != id }, selected = it.selected - id) }
                    }
                }
                setState { it.copy(deleting = false) }
                if (current.images.isEmpty() && !current.endReached) loadMore()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReports.handled(e, "uploads.delete")
                env.ui.toast(L.native.editorSide.failedToDelete)
                setState { it.copy(deleting = false) }
                refresh()
            }
        }
    }

    override fun close() {
        // uploads for an editor keep running while its screen is covered; they stop with the editor itself
        super.close()
    }

    companion object {
        val TOO_LARGE: String get() = L.alert.payloadTooLarge
    }
}

// ---- snippets (RN snippetsModal) ----

data class SnippetsState(
    val snippets: List<Snippet> = emptyList(),
    /** A snippet is on its way to the server: its window stays, with the text ([SnippetsModel.save]). */
    val saving: Boolean = false,
    val loading: Boolean = false,
    val loaded: Boolean = false,
    val endReached: Boolean = false,
    val error: AppError? = null,
) {
    /** The last load failed: its error, with a retry ([SnippetsModel.refresh]); snippets already shown stay. */
    val showsError: Boolean get() = loaded && error != null

    /** The account has no snippets. */
    val showsEmpty: Boolean get() = loaded && error == null && snippets.isEmpty() && endReached

    /** More pages to load; not while an error shows (its retry starts over). */
    val showsLoadMore: Boolean get() = loaded && !endReached && !showsError
}

class SnippetsModel internal constructor(private val env: AppEnvironment) : StateModel<SnippetsState>(SnippetsState(), env.dispatchers) {
    private val pages = PageCursor()
    private var job: Job? = null

    fun start() {
        if (!current.loaded && !current.loading) refresh()
    }

    fun refresh() {
        job?.cancel()
        pages.reset()
        load(reset = true)
    }

    fun loadMore() = load(reset = false)

    private fun load(reset: Boolean) {
        val user = env.session.current.username ?: return
        if (job?.isActive == true) return
        if (pages.next == null) return
        setState { it.copy(loading = true) }
        job = scope.launch {
            try {
                pages.turn.withLock {
                    val page = env.editorApi.snippets(user, pages.next ?: 0)
                    pages.next = page.nextOffset
                    setState { s -> s.copy(snippets = ((if (reset) emptyList() else s.snippets) + page.items).distinctBy { it.id }, loading = false, loaded = true, endReached = page.nextOffset == null, error = null) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                setState { it.copy(loading = false, loaded = true, error = AppError.from(e, "snippets.load")) }
            }
        }
    }

    /**
     * Add ([id] null) or edit. False when the title or body is empty ("Please add title and body for snippet"). The
     * window closes with [onSaved], once the server took the text: after a save that failed it is only there (RN closed
     * the window with the tap, and the text was gone).
     */
    fun save(id: String?, title: String, body: String, onSaved: () -> Unit): Boolean {
        val user = env.session.current.username ?: return false
        if (title.isEmpty() || body.isEmpty()) return false
        if (current.saving) return true
        setState { it.copy(saving = true) }
        scope.launch {
            val saved = try {
                if (id != null) env.editorApi.updateSnippet(user, id, title, body) else env.editorApi.addSnippet(user, title, body)
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReports.handled(e, "snippets.save")
                env.ui.toast(L.snippets.messageFailed)
                false
            }
            setState { s ->
                val item = Snippet(id ?: "", title, body)
                val list = if (!saved) s.snippets else if (id != null) s.snippets.map { if (it.id == id) item else it } else listOf(item) + s.snippets
                s.copy(snippets = list, saving = false)
            }
            if (saved) onSaved()
            refresh()
        }
        return true
    }

    /** After the UI's "Are you sure you want to delete this snippet?". */
    fun delete(id: String) {
        val user = env.session.current.username ?: return
        scope.launch {
            try {
                pages.turn.withLock {
                    env.editorApi.deleteSnippet(user, id)
                    pages.deleted()
                    setState { it.copy(snippets = it.snippets.filter { s -> s.id != id }) }
                }
                if (current.snippets.isEmpty() && !current.endReached) loadMore()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReports.handled(e, "snippets.delete")
                env.ui.toast(L.alert.fail)
            }
        }
    }
}

// ---- community picker (RN selectCommunityModal) ----

data class CommunityPickerState(
    val subscribed: List<EditorCommunity> = emptyList(),
    val top: List<EditorCommunity> = emptyList(),
    val query: String = "",
    /** Null while the sections show (fewer than 3 characters typed). */
    val results: List<EditorCommunity>? = null,
    val loading: Boolean = false,
)

class CommunityPickerModel internal constructor(private val env: AppEnvironment) :
    StateModel<CommunityPickerState>(CommunityPickerState(), env.dispatchers) {
    private var searchJob: Job? = null
    private var started = false

    fun start() {
        if (started) return
        started = true
        val user = env.session.current.username ?: return
        setState { it.copy(loading = true) }
        scope.launch {
            val subs = runCatchingCancellable { env.communityApi.subscriptions(user) }.orEmpty().sortedBy { it.title.lowercase() }
            setState { it.copy(subscribed = subs.map { s -> EditorCommunity(s.community, s.title, role = s.role) }) }
        }
        scope.launch {
            val top = runCatchingCancellable { env.communityApi.communities(CommunitySort.RANK, null, 15, user) }.orEmpty()
            setState { it.copy(top = top.map { c -> EditorCommunity(c.name, c.title, c.typeId, c.observerRole ?: "guest") }, loading = false) }
        }
    }

    private suspend fun <T> runCatchingCancellable(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ErrorReports.quiet(e, "editorCommunity.load")
        null
    }

    /** RN: search from 3 characters, 500 ms after the last keystroke; fewer shows the sections again. */
    fun setQuery(text: String) {
        searchJob?.cancel()
        setState { it.copy(query = text, results = if (text.length >= 3) it.results else null) }
        if (text.length < 3) return
        val user = env.session.current.username
        searchJob = scope.launch {
            delay(500)
            val found = runCatchingCancellable { env.communityApi.communities(CommunitySort.RANK, text, 15, user) }.orEmpty()
            setState { it.copy(results = found.map { c -> EditorCommunity(c.name, c.title, c.typeId, c.observerRole ?: "guest") }) }
        }
    }

    /** The full community for a tapped row (its type and the account's role decide whether posting is allowed). */
    suspend fun resolve(choice: EditorCommunity): EditorCommunity {
        val user = env.session.current.username
        val c = runCatchingCancellable { env.communityApi.community(choice.name, user) } ?: return choice
        return EditorCommunity(c.name, c.title, c.typeId, c.observerRole ?: choice.role)
    }
}

/** What may go into a post body from an upload: the placeholder's file name and the url the host answered with. */
object UploadNames {
    /**
     * https on any host, no whitespace, parentheses, brackets, quotes or control characters, no user or port: safe to
     * write as `![](url)`. An image from the account's own uploads gallery may sit on an older host, as the editor
     * inserts it.
     */
    fun isClean(url: String): Boolean {
        if (!url.startsWith("https://") || url.length > 2048) return false
        if (url.any { it <= ' ' || it == '(' || it == ')' || it == '[' || it == ']' || it == '<' || it == '>' || it == '"' || it == '\\' || it.code == 0x7f }) return false
        val host = url.removePrefix("https://").substringBefore('/').substringBefore('?').substringBefore('#')
        return host.isNotEmpty() && !host.contains('@') && !host.contains(':')
    }

    private val HOSTS = setOf("images.ecency.com", "i.ecency.com", "img.ecency.com")

    /** Letters, digits, dot, dash and underscore; anything else (spaces, parentheses, brackets, line breaks) becomes "_". 80 characters at most. */
    fun safe(name: String): String {
        val cleaned = name.map { if (it.isLetterOrDigit() || it == '.' || it == '-' || it == '_') it else '_' }.joinToString("").takeLast(80)
        return cleaned.ifEmpty { "image.jpg" }
    }

    fun numbered(name: String, n: Int): String {
        val dot = name.lastIndexOf('.')
        return if (dot <= 0) "$name-$n" else name.substring(0, dot) + "-$n" + name.substring(dot)
    }

    /** https, on Ecency's image hosts or [imageHost], and [isClean]. */
    fun isSafeUrl(url: String, imageHost: String): Boolean {
        if (!isClean(url)) return false
        val host = url.removePrefix("https://").substringBefore('/').substringBefore('?').substringBefore('#')
        val configured = imageHost.removePrefix("https://").substringBefore('/')
        return host.lowercase() in HOSTS || (imageHost.startsWith("https://") && host.equals(configured, ignoreCase = true))
    }
}
