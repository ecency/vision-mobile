package com.ecency.core.app

import com.ecency.core.api.broadcast.NotificationOps
import com.ecency.core.api.ecency.LeaderboardEntry
import com.ecency.core.api.model.obj
import com.ecency.core.api.model.str
import com.ecency.core.l10n.L
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException

data class NotificationsState(
    /** The account every row and the count belong to. UIs draw them only while it is the signed-in account. */
    val account: String? = null,
    val filter: NotificationFilter = NotificationFilter.ACTIVITIES,
    val items: List<NotificationRow> = emptyList(),
    /** The first page is loading with nothing to show (RN's placeholder). */
    val isLoading: Boolean = false,
    /** A reload over rows already shown (pull to refresh, new activity). */
    val isRefreshing: Boolean = false,
    val isLoadingMore: Boolean = false,
    val loaded: Boolean = false,
    /** The list did not load and has nothing to show: a refresh that fails over rows keeps them and says nothing. */
    val error: AppError? = null,
    val endReached: Boolean = false,
    val pages: Int = 0,
    val unread: Int = 0,
    /** RN "Show Images" (`hidePostsThumbnails` inverted): off hides the post thumbnails of the rows. */
    val showImages: Boolean = true,
    /** The Unread chip: only unread rows are shown, whatever the menu filter. */
    val unreadOnly: Boolean = false,
    /** The next page did not load: said below the rows, and it waits for Retry. */
    val moreError: AppError? = null,
) {
    /** The rows to draw: every row, or with the Unread chip the unread ones (a row marked read leaves at once). */
    val shown: List<NotificationRow> get() = if (unreadOnly) items.filter { !it.read } else items

    /** Nothing to show yet: the list, or with the Unread chip a further page, is on its way. */
    val isWaiting: Boolean get() = shown.isEmpty() && (!loaded || isLoading || isRefreshing || isLoadingMore)

    /** Nothing to show, and what holds some did not load: the list, or a further page while the count says that rows are unread. */
    val hasFailed: Boolean get() = shown.isEmpty() && !isWaiting && (error != null || moreError != null && unread > 0)

    /** RN "No recent activity" (with the Unread chip: no unread row). */
    val isEmpty: Boolean get() = shown.isEmpty() && !isWaiting && !hasFailed

    /** What an empty list says: RN's "No recent activity", or "No unread notifications" with the Unread chip. */
    val emptyText: String get() = if (unreadOnly) ReadingUiCopy.NO_UNREAD_NOTIFICATIONS else ReadingUiCopy.NO_RECENT_ACTIVITY
}

/**
 * RN "Show Images" (`hidePostsThumbnails`), read in one place: notification rows, post, comment and wave bodies,
 * similar entries and the image viewer. Off: an image is a placeholder and its
 * bytes are not requested until it is tapped; the viewer pages through the revealed ones only.
 */
object ContentImages {
    fun shown(prefs: Prefs): Boolean = prefs.getString(NotificationsModel.KEY_SHOW_IMAGES) != "0"

    /** What the image viewer may page through: every image with the setting on, else the ones tapped open. */
    fun viewable(all: List<String>, showImages: Boolean, revealed: (String) -> Boolean): List<String> =
        if (showImages) all else all.filter(revealed)
}

/**
 * The signed-in account's notifications and unread count (RN notificationContainer, useNotificationsQuery,
 * useNotificationReadMutation and the unread count refreshes of applicationContainer). One per app.
 *
 * Nothing is requested while signed out or while the app lock hides content. Every request belongs to the
 * account it was started for: an account change drops the rows, the count and the badge at once and the answer
 * of a request still in flight is ignored.
 */
class NotificationsModel internal constructor(private val env: AppEnvironment) :
    StateModel<NotificationsState>(NotificationsState(), env.dispatchers) {

    private var listJob: Job? = null
    private var unreadJob: Job? = null

    /** Bumped on every account change; results carrying an older value are dropped. */
    private var generation = 0
    private var started = false

    /** Signed in and not hidden by the lock: requests may run. */
    private var active = false

    /** The notifications tab was shown: the list loads as soon as it may. */
    private var wanted = false
    private var hivePerMVests = 0.0

    /** Row counts of the pages in memory, oldest-loaded first (the window RN's `maxPages` keeps). */
    private val pageSizes = ArrayDeque<Int>()

    /** How many pages in a row, up to the last one loaded, brought no unread row. */
    private var pagesWithoutUnread = 0

    /** Every id loaded since the last reload, rows that left the window included: a server that starts over cannot page forever. */
    private val seenIds = mutableSetOf<String>()

    /** When the rows on screen began to be read ([Freshness.stamp]). */
    private var readAt = Long.MIN_VALUE
    private val nextPage = NextPage(scope, ::loadMore)

    /** Call once at app start (with [SessionModel.start] and [AppLockModel.start]); safe to call again. */
    fun start() {
        if (started) return
        started = true
        setState { it.copy(showImages = ContentImages.shown(env.prefs)) }
        scope.launch {
            combine(env.session.state, env.appLock.state) { s, l -> Triple(s.isLoading, s.username, l.hidesContent) }
                .distinctUntilChanged()
                .collect { sync() }
        }
    }

    /**
     * Brings the model in line with the session and the lock as they are right now: another account drops
     * everything, and becoming active (signed in, not hidden) reads the count and loads a list that was asked for.
     * Every entry point runs it first, so none depends on the order in which collectors were told about a change.
     */
    private fun sync() {
        if (!started) return
        val session = env.session.current
        if (session.isLoading) return
        val user = session.username
        if (user != current.account) reset(user)
        val nowActive = user != null && !env.appLock.current.hidesContent
        val becameActive = nowActive && !active
        active = nowActive
        if (becameActive) {
            // back from the lock after a long trip: the rows refresh too (README "Foreground refresh")
            refreshIfStale()
            refreshUnread()
            if (wanted && !current.loaded) load(reset = true)
        }
    }

    /**
     * The account is about to change ([AppEnvironment.forgetSessionState], before the session shows the new one):
     * rows, count and badge go now, so no frame ever shows them next to another account.
     */
    internal fun forgetAccount() = reset(current.account)

    private fun reset(user: String?) {
        generation++
        active = false
        listJob?.cancel()
        unreadJob?.cancel()
        listJob = null
        unreadJob = null
        pageSizes.clear()
        seenIds.clear()
        readLate.clear()
        marking.clear()
        setState { NotificationsState(account = user, filter = it.filter, showImages = it.showImages, unreadOnly = it.unreadOnly) }
        env.badges.setNotifications(0)
    }

    // ---- settings ----

    /** The preference changed outside [setShowImages] (the RN settings import). Main thread. */
    internal fun reloadShowImages() = setState { it.copy(showImages = ContentImages.shown(env.prefs)) }

    /** RN settings "Show Images": kept on the device; off hides the rows' post thumbnails. */
    fun setShowImages(show: Boolean) {
        env.prefs.putString(KEY_SHOW_IMAGES, if (show) null else "0")
        setState { it.copy(showImages = show) }
    }

    // ---- list ----

    /** The notifications tab is on screen: loads the first page unless it is there already. */
    fun show() {
        wanted = true
        sync()
        if (active && !current.loaded && listJob?.isActive != true) load(reset = true)
    }

    fun selectFilter(filter: NotificationFilter) {
        sync()
        if (filter == current.filter) return
        listJob?.cancel()
        pageSizes.clear()
        seenIds.clear()
        setState { NotificationsState(account = it.account, filter = filter, unread = it.unread, showImages = it.showImages, unreadOnly = it.unreadOnly) }
        if (active) load(reset = true)
    }

    /**
     * A quick chip next to the filter menu (Replies, Mentions): the same as choosing that filter in the menu, and
     * a tap on the chip already selected goes back to every activity.
     */
    fun toggleQuickFilter(filter: NotificationFilter) =
        selectFilter(if (filter == current.filter) NotificationFilter.ACTIVITIES else filter)

    /**
     * The Unread chip (issue #2686): only unread rows, on top of the menu filter (a quick chip or the menu keeps it).
     * The API has no unread parameter (SDK `getNotificationsInfiniteQueryOptions`; web's Unread view filters the
     * loaded pages too), so the rows in memory are filtered and the paging stays the API's ([fillUnread]).
     */
    fun toggleUnreadOnly() {
        sync()
        setState { it.copy(unreadOnly = !it.unreadOnly) }
        if (current.shown.isEmpty()) fillUnread()
    }

    /**
     * With the Unread chip, a page that brought no unread row (or an empty view) is followed by the next page by
     * itself, since nothing on screen would ask for it. It stops at the end, once the unread rows shown reach the
     * server's unread count, and after [WINDOW_PAGES] pages in a row without an unread row.
     */
    private fun fillUnread() {
        val s = current
        if (!s.unreadOnly || !active || listJob?.isActive == true || !s.loaded || s.error != null || s.moreError != null || s.endReached || s.items.isEmpty()) return
        if (pagesWithoutUnread >= WINDOW_PAGES || s.shown.size >= s.unread) return
        load(reset = false)
    }

    /** Pull to refresh: the first page again, and the badge with it (RN `_refreshUnreadCount`). */
    fun refresh() {
        sync()
        if (!active) return
        load(reset = true)
        refreshUnread()
    }

    /** [refresh], then suspends until the list settled (the pull-to-refresh indicator). */
    @Throws(CancellationException::class)
    suspend fun refreshAndWait() {
        refresh()
        state.first { !it.isLoading && !it.isRefreshing }
    }

    /** Asks again for what failed: the list from its start, or its next page. */
    fun retry() {
        sync()
        val s = current
        if (!active) return
        if (s.error != null) refresh() else if (s.moreError != null && !s.isRefreshing) load(reset = false)
    }

    fun loadMore() {
        sync()
        val s = current
        if (!active || !s.loaded || s.items.isEmpty() || nextPage.mustWait(listJob, reload = !s.isLoadingMore) || s.endReached || s.moreError != null) return
        // with the Unread chip the end of the list may be on screen all the time: nothing more is asked once every
        // unread row is shown (a count of 0 beside unread rows was not read), nor after a window of pages without one
        if (s.unreadOnly && (s.unread in 1..s.shown.size || pagesWithoutUnread >= WINDOW_PAGES)) return
        load(reset = false)
    }

    private fun load(reset: Boolean) {
        val user = current.account ?: return
        val gen = generation
        val filter = current.filter
        val since = if (reset) "" else current.items.lastOrNull()?.id ?: return
        listJob?.cancel()
        markedMeanwhile.clear()
        if (reset) {
            readAt = env.freshness.stamp()
            readLate.clear()
        }
        setState {
            it.copy(
                isLoading = reset && it.items.isEmpty(), isRefreshing = reset && it.items.isNotEmpty(), isLoadingMore = !reset,
                error = null, moreError = if (reset) it.moreError else null,
            )
        }
        listJob = scope.launch {
            try {
                val page = env.notificationsApi.notifications(user, filter.apiValue, since)
                val rate = if (page.any { it.type == "delegations" && "VESTS" in it.amount }) hivePerMVests() else 0.0
                if (gen != generation || filter != current.filter) return@launch
                val rows = page.map { asMarked(NotificationFormat.row(it, rate, env.proxyBase)) }
                // computed once, outside the state update (it changes the window's bookkeeping)
                if (reset) {
                    pageSizes.clear()
                    seenIds.clear()
                }
                val fresh = rows.distinctBy { it.id }.filter { seenIds.add(it.id) }
                if (fresh.isNotEmpty()) pageSizes.addLast(fresh.size)
                pagesWithoutUnread = if (fresh.any { !it.read }) 0 else if (reset) 1 else pagesWithoutUnread + 1
                var dropCount = 0
                // RN `maxPages`: older pages keep coming, the page loaded first leaves memory
                while (pageSizes.size > WINDOW_PAGES) dropCount += pageSizes.removeFirst()
                // with the Unread chip only its read rows leave: an unread one would be gone from the view
                val staying = if (current.unreadOnly) current.items.take(dropCount).filter { !it.read } else emptyList()
                if (staying.isNotEmpty()) pageSizes[0] += staying.size
                setState { s ->
                    s.copy(
                        items = if (reset) fresh else staying + (s.items + fresh).drop(dropCount),
                        isLoading = false, isRefreshing = false, isLoadingMore = false, loaded = true, error = null, moreError = null,
                        // only an empty page, or one of rows already seen, is the end (RN asks for the first page again there)
                        endReached = fresh.isEmpty(),
                        pages = if (reset) 1 else s.pages + 1,
                    )
                }
                // the Unread chip: a page without unread rows is followed by the next one (once this job ended)
                if (current.unreadOnly && fresh.none { !it.read }) scope.launch { if (gen == generation) fillUnread() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (gen != generation || filter != current.filter) return@launch
                val quiet = reset && current.shown.isNotEmpty()
                if (quiet) ErrorReports.quiet(e, "notifications.load")
                val error = if (quiet) null else AppError.from(e, "notifications.load")
                setState { s ->
                    s.copy(
                        isLoading = false, isRefreshing = false, isLoadingMore = false, loaded = true,
                        error = error.takeIf { reset }, moreError = if (reset) s.moreError else error,
                    )
                }
            }
        }
    }

    /** RN `globalProps.hivePerMVests`, for delegation amounts in HP. Read once; 0 while it could not be read. */
    private suspend fun hivePerMVests(): Double {
        if (hivePerMVests > 0) return hivePerMVests
        return try {
            val props = env.api.client.call("condenser_api.get_dynamic_global_properties").obj()
            val fund = NotificationFormat.leadingNumber(props?.str("total_vesting_fund_hive").orEmpty())
            val shares = NotificationFormat.leadingNumber(props?.str("total_vesting_shares").orEmpty())
            (if (shares > 0) fund / shares * 1e6 else 0.0).also { hivePerMVests = it }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ErrorReports.quiet(e, "notifications.hivePerMVests")
            0.0
        }
    }

    // ---- unread count ----

    /**
     * Asks the server for the unread count (RN `fetchUnreadActivityCount` with `force`): after the account was
     * read, on foreground, after a push or websocket event, on pull to refresh. Overlapping calls share one
     * request; a failure keeps the last known count. When the count grew, the list reloads.
     */
    fun refreshUnread() {
        sync()
        if (!active || unreadJob?.isActive == true) return
        val user = current.account ?: return
        val gen = generation
        unreadJob = scope.launch {
            val count = try {
                env.notificationsApi.unreadCount(user)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReports.quiet(e, "notifications.unreadCount")
                return@launch
            }
            if (gen != generation) return@launch
            val before = current.unread
            setUnread(count)
            val s = current
            if (count > before && s.loaded && listJob?.isActive != true) load(reset = true)
        }
    }

    /** Back in front (RN `_handleAppStateChange`): the count, and after a long trip the rows (README "Foreground refresh"). */
    fun onForeground() {
        sync()
        refreshIfStale()
        refreshUnread()
    }

    private fun refreshIfStale() {
        if (active && current.loaded && listJob?.isActive != true && env.freshness.isStale(readAt)) refreshQuietly()
    }

    /**
     * The pages shown read again from the first (at most the window RN keeps), swapped in when all arrived: no spinner,
     * the list stays; a failure keeps the rows and says nothing.
     */
    private fun refreshQuietly() {
        val user = current.account ?: return
        val gen = generation
        val filter = current.filter
        val wanted = current.pages.coerceIn(1, WINDOW_PAGES)
        // the Unread view had read on below them: it looks there again
        val further = current.pages > WINDOW_PAGES
        val stamp = env.freshness.stamp()
        markedMeanwhile.clear()
        listJob = scope.launch {
            try {
                val sizes = ArrayDeque<Int>()
                val seen = mutableSetOf<String>()
                val rows = mutableListOf<NotificationRow>()
                var pages = 0
                var withoutUnread = 0
                var end = false
                while (pages < wanted) {
                    val page = env.notificationsApi.notifications(user, filter.apiValue, rows.lastOrNull()?.id.orEmpty())
                    val rate = if (page.any { it.type == "delegations" && "VESTS" in it.amount }) hivePerMVests() else 0.0
                    if (gen != generation || filter != current.filter) return@launch
                    val fresh = page.map { NotificationFormat.row(it, rate, env.proxyBase) }.distinctBy { it.id }.filter { seen.add(it.id) }
                    pages++
                    if (fresh.isEmpty()) {
                        end = true
                        break
                    }
                    sizes.addLast(fresh.size)
                    withoutUnread = if (fresh.any { !it.read }) 0 else withoutUnread + 1
                    rows += fresh
                }
                pageSizes.clear()
                pageSizes.addAll(sizes)
                pagesWithoutUnread = if (further) 0 else withoutUnread
                seenIds.clear()
                seenIds.addAll(seen)
                readAt = stamp
                // by the marks of now: one may have been refused since the first page
                val marked = rows.map(::asMarked)
                setState { it.copy(items = marked, endReached = end, pages = pages, loaded = true, error = null, moreError = null) }
                // the Unread chip: no unread row left in the pages read again, so the next ones follow (once this job ended)
                if (current.unreadOnly && (further || current.shown.isEmpty())) scope.launch { if (gen == generation) fillUnread() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReports.quiet(e, "notifications.refresh")
                // the rows on screen stay as they are
            }
        }
    }

    private fun setUnread(count: Int) {
        setState { it.copy(unread = count.coerceAtLeast(0)) }
        env.badges.setNotifications(count)
    }

    // ---- mark as read ----

    /** What was marked read (null: everything) since the rows that are on their way were asked for: they still say unread. */
    private val markedMeanwhile = mutableSetOf<String?>()

    /** The marks the server has not answered yet. */
    private val marking = mutableListOf<String?>()

    /** The rows [asMarked] showed as read, and for which of [marking]: a refused one gives them back. */
    private val readLate = mutableMapOf<String, String?>()

    private fun asMarked(row: NotificationRow): NotificationRow {
        if (row.read || (null !in markedMeanwhile && row.id !in markedMeanwhile)) return row
        val by = if (null in markedMeanwhile) null else row.id
        if (by in marking) readLate[row.id] = by
        return row.copy(read = true)
    }

    /**
     * The swipe on a row (and its accessibility action): marks one unread row read without opening it (SDK
     * useMarkNotificationsRead with an id). False when the row is not there or already read.
     */
    fun markRead(id: String): Boolean {
        sync()
        val row = current.items.firstOrNull { it.id == id } ?: return false
        return !row.read && mark(row.id)
    }

    /** A row was tapped: marks it read when it was not, and returns where the tap goes (null: nowhere). */
    fun open(id: String): NavEntry? {
        sync()
        val row = current.items.firstOrNull { it.id == id } ?: return null
        if (!row.read) mark(row.id)
        return row.target
    }

    /** RN `_readAllNotification`: nothing while offline. Also writes `setLastRead` on chain, as RN does. */
    fun markAllRead() {
        if (!env.connectivity.current.online) return
        if (!mark(null)) return
        val user = current.account ?: return
        scope.launch {
            try {
                env.signing.broadcast(user, NotificationOps.setLastRead(user, env.nowMillis()))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReports.quiet(e, "notifications.setLastRead")
                // the Ecency side is marked; the chain marker is retried by the next "mark all"
            }
        }
    }

    /**
     * A tapped push carried [id] (id-shaped, and addressed to the signed-in account: [PushModel] checked both).
     * The server only marks the caller's own unread rows, so the id goes straight to `notifications/mark`,
     * however far back the notification is; a row already known to be read is skipped.
     */
    internal fun markFromPush(id: String) {
        sync()
        if (!active || id.isEmpty()) return
        if (current.items.any { it.id == id && it.read }) return
        mark(id)
    }

    /**
     * SDK useMarkNotificationsRead: rows and the count change at once, the server's count replaces the guess, a
     * failure puts both back and shows RN's "Fail!". False when nobody is signed in.
     */
    private fun mark(id: String?): Boolean {
        sync()
        val user = current.account
        if (user == null || !active) {
            env.ui.toast(L.alert.fail)
            return false
        }
        val gen = generation
        val before = current
        val wasUnread = before.items.filter { !it.read && (id == null || it.id == id) }.map { it.id }.toSet()
        val guess = when {
            id == null -> 0
            wasUnread.isNotEmpty() && before.unread > 0 -> before.unread - 1
            else -> before.unread
        }
        setState { s -> s.copy(items = s.items.map { if (it.id in wasUnread) it.copy(read = true) else it }) }
        setUnread(guess)
        // the Unread chip: the last unread row on screen was read, more may wait further down
        if (current.unreadOnly && current.shown.isEmpty()) fillUnread()
        markedMeanwhile += id
        marking += id
        scope.launch {
            try {
                val result = env.notificationsApi.markRead(user, id)
                if (gen != generation) return@launch
                marking -= id
                readLate -= readLate.filterValues { it == id }.keys
                result.unread?.let { setUnread(it) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReports.handled(e, "notifications.markRead")
                if (gen != generation) return@launch
                markedMeanwhile -= id
                marking -= id
                val back = wasUnread + readLate.filterValues { it == id }.keys
                readLate -= back
                setState { s -> s.copy(items = s.items.map { if (it.id in back) it.copy(read = false) else it }) }
                setUnread(before.unread)
                env.ui.toast(L.alert.fail)
                refreshUnread()
            }
        }
        return true
    }

    companion object {
        /** RN `maxPages`: the last 10 pages (of the API's fixed page size) stay in memory. */
        const val WINDOW_PAGES = 10

        internal const val KEY_SHOW_IMAGES = "content.showImages"
    }
}

/** RN leaderboard durations (constants/options/leaderboard.ts). */
enum class LeaderboardDuration(val apiValue: String, private val labelText: () -> String) {
    DAY("day", { L.leaderboard.daily }),
    WEEK("week", { L.leaderboard.weekly }),
    MONTH("month", { L.leaderboard.monthly }),
    ;

    val label: String get() = labelText()
}

data class LeaderboardState(
    val duration: LeaderboardDuration = LeaderboardDuration.DAY,
    val users: List<LeaderboardEntry> = emptyList(),
    val isLoading: Boolean = false,
    val loaded: Boolean = false,
    /** The read of a board with nothing to show failed. */
    val error: AppError? = null,
) {
    /** The board was read and nobody is on it. */
    val isEmpty: Boolean get() = loaded && !isLoading && users.isEmpty() && error == null

    /** The daily board shows a check for users who finished their quests instead of the rank. */
    val showsQuestCheck: Boolean get() = duration == LeaderboardDuration.DAY

    /** The daily board's reset line (00:00 UTC); null on the weekly and monthly boards. */
    fun resetLine(nowMillis: Long): String? = if (duration == LeaderboardDuration.DAY) DailyReset.todayLine(nowMillis) else null
}

/** RN leaderboardContainer: the top users by points for a day, week or month. Public data, no account needed. */
class LeaderboardModel internal constructor(private val env: AppEnvironment) : StateModel<LeaderboardState>(LeaderboardState(), env.dispatchers) {
    private var job: Job? = null

    /** The UTC day (days since the epoch) of the last daily read that answered (a weekly or monthly one never counts). */
    private var loadedDay = Long.MIN_VALUE

    /** When the last read failed: the daily tick tries again [RETRY_MILLIS] later. */
    private var failedAt = Long.MIN_VALUE

    fun start() {
        if (!current.loaded && job?.isActive != true) load()
    }

    fun select(duration: LeaderboardDuration) {
        if (duration == current.duration) return
        setState { LeaderboardState(duration = duration) }
        load()
    }

    fun refresh() = load()

    /** Asks again after [LeaderboardState.error]. */
    fun retry() {
        if (current.error != null) load()
    }

    /**
     * The daily line's minute tick while the board is shown (each UI calls it from its reset line): once the 00:00 UTC
     * reset passed since the daily board was read, it is read again, once (issue #3612). Weekly and monthly do not
     * reset at midnight.
     */
    fun tick() {
        if (current.duration != LeaderboardDuration.DAY || !current.loaded || job?.isActive == true) return
        val now = env.nowMillis()
        val failed = failedAt != Long.MIN_VALUE
        // a new UTC day, or a failed read of the board shown (also one from before the reset), retried RETRY_MILLIS later
        if ((now.floorDiv(DailyReset.DAY_MILLIS) > loadedDay || failed) && (!failed || now - failedAt >= RETRY_MILLIS)) load(quiet = true)
    }

    /** RN's tooltip on a row's reward (`leaderboard.tooltip_earn`), shown through the toast channel. */
    fun showEarnHint() {
        env.ui.toast(L.leaderboard.tooltipEarn)
    }

    @Throws(CancellationException::class)
    suspend fun refreshAndWait() {
        load()
        state.first { !it.isLoading }
    }

    /** [quiet]: the tick's read, which keeps the board and says nothing when it fails. */
    private fun load(quiet: Boolean = false) {
        val duration = current.duration
        val day = env.nowMillis().floorDiv(DailyReset.DAY_MILLIS)
        job?.cancel()
        setState { it.copy(isLoading = true, error = if (quiet) it.error else null) }
        job = scope.launch {
            try {
                val users = env.notificationsApi.leaderboard(duration.apiValue)
                // daily: users who finished their quests first, each group in its own order (a stable partition)
                val ordered = if (duration == LeaderboardDuration.DAY) users.filter { it.questsDone } + users.filter { !it.questsDone } else users
                if (duration == LeaderboardDuration.DAY) loadedDay = day
                failedAt = Long.MIN_VALUE
                setState { it.copy(users = ordered, isLoading = false, loaded = true, error = null) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failedAt = env.nowMillis()
                if (quiet) {
                    ErrorReports.quiet(e, "leaderboard.refresh")
                } else {
                    val error = AppError.from(e, "leaderboard.load")
                    if (current.users.isEmpty()) setState { it.copy(error = error) } else env.ui.toast(error)
                }
                setState { it.copy(isLoading = false, loaded = true) }
            }
        }
    }

    companion object {
        /** A failed read after the reset is tried again by the tick this much later. */
        const val RETRY_MILLIS = 5 * 60_000L
    }
}
