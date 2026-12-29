package com.ecency.core.app

import com.ecency.core.api.ecency.AccountRecap
import com.ecency.core.api.ecency.AccountRecapResult
import com.ecency.core.api.ecency.OwnerRecapResult
import com.ecency.core.api.ecency.CommunityRecapResult
import com.ecency.core.api.ecency.RecapApi
import com.ecency.core.api.ecency.RecapMeta
import com.ecency.core.api.ecency.RecapRewards
import com.ecency.core.api.ecency.RecapUnavailableReason
import com.ecency.core.l10n.LocaleFormatter
import com.ecency.core.render.blocks.SafeTarget
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException

/**
 * Which recap years exist and when the season is on (web season.ts). A year's recap opens on 15 December (the year so
 * far) and is the latest until the next one opens; the feed banner shows from then to 15 January. Dates are UTC.
 */

object RecapSeason {
    /** The first recap year: Hive's first (it started on 20 March 2020). */
    const val FIRST_YEAR = 2020

    private const val DAY = 86_400_000L

    private fun utc(nowMillis: Long): Triple<Int, Int, Int> = LocaleFormatter.civil(nowMillis.floorDiv(DAY)).let { (y, m, d) -> Triple(y.toInt(), m, d) }

    fun latestYear(nowMillis: Long): Int {
        val (y, m, d) = utc(nowMillis)
        return if (m == 12 && d >= 15) y else y - 1
    }

    /** Newest first. */
    fun years(nowMillis: Long): List<Int> = (latestYear(nowMillis) downTo FIRST_YEAR).toList()

    /** Newest first, from the year [created] (an ISO date: an account's `created`, a community's `created_at`). */
    fun yearsSince(created: String, nowMillis: Long): List<Int> {
        val all = years(nowMillis)
        val from = created.take(4).toIntOrNull() ?: return all
        // nothing left (a clock behind the account): the latest year still shows
        return all.filter { it >= from }.ifEmpty { all.take(1) }
    }

    fun isSeason(nowMillis: Long): Boolean {
        val (_, m, d) = utc(nowMillis)
        return (m == 12 && d >= 15) || (m == 1 && d <= 15)
    }
}

/** The chapters of an account's recap, in the order the story plays them. */
enum class RecapChapter { INTRO, YEAR, WRITING, PEOPLE, REWARDS, PERSONA, SHARE }

/** The story's page turns (web recap-story.tsx): it stops at both ends and never advances by itself. */
object RecapStory {
    fun next(index: Int, count: Int): Int = (clamp(index, count) + 1).coerceAtMost((count - 1).coerceAtLeast(0))

    fun previous(index: Int, count: Int): Int = (clamp(index, count) - 1).coerceAtLeast(0)

    /** The chapters can change under the story (the rewards chapter goes with the session): stay on one that exists. */
    fun clamp(index: Int, count: Int): Int = index.coerceIn(0, (count - 1).coerceAtLeast(0))
}

data class YearRecapState(
    val account: String = "",
    /** Newest first ([RecapSeason.years]). */
    val years: List<Int> = emptyList(),
    val year: Int = 0,
    /** The signed-in account is [account]: its own answer (rewards, Points, the hide switch) is read. */
    val isOwner: Boolean = false,
    val isLoading: Boolean = false,
    val error: AppError? = null,
    val meta: RecapMeta? = null,
    val recap: AccountRecap? = null,
    /** The owner's own; never set for anyone else. */
    val rewards: RecapRewards? = null,
    /** The owner hid this year's recap from visitors. */
    val hidden: Boolean = false,
    val unavailable: RecapUnavailableReason? = null,
    val savingVisibility: Boolean = false,
    val visibilityFailed: Boolean = false,
) {
    val chapters: List<RecapChapter>
        get() {
            val r = recap ?: return emptyList()
            val money = if (isOwner && rewards != null) listOf(RecapChapter.REWARDS) else emptyList()
            return if (r.light) {
                listOf(RecapChapter.YEAR) + money + RecapChapter.SHARE
            } else {
                listOf(RecapChapter.INTRO, RecapChapter.WRITING, RecapChapter.PEOPLE) + money + listOf(RecapChapter.PERSONA, RecapChapter.SHARE)
            }
        }

    /** The pages to draw, built now in the app language. */
    val pages: List<RecapPage>
        get() {
            val r = recap ?: return emptyList()
            return chapters.mapNotNull { RecapPages.build(it, r, rewards, isOwner, hidden) }.map {
                // a hide on its way may already be saved: no post whose picture may be gone (its card)
                if (it is RecapPage.Share && savingVisibility) it.copy(canPublish = false) else it
            }
        }

    val voice: RecapVoice get() = RecapVoice(isOwner)

    /** "The year so far, updated every night." until the year is final. */
    val yearSoFar: Boolean get() = meta?.final == false

    /** Title and text of the "no recap" card. */
    val unavailableText: Pair<String, String>?
        get() = unavailable?.let { RecapText.unavailable(it, account, year, null, community = false) }
}

/**
 * One account's recap of a year, for whoever is looking (web recap-page.tsx). The owner gets their own answer
 * (rewards, the Points split, the hidden flag, and the recap even when they hid it) through their session; everyone
 * else the public one. A session change drops the owner's data at once and reads again, and an answer that arrives
 * for a year or a session no longer shown is dropped.
 */
class YearRecapModel internal constructor(private val env: AppEnvironment, account: String, year: Int) :
    StateModel<YearRecapState>(initial(env, account, year), env.dispatchers) {
    private var job: Job? = null
    private var visibilityJob: Job? = null
    private var started = false

    fun start() {
        if (started) return
        started = true
        scope.launch { narrowYears { env.api.hive.accounts(listOf(current.account)).firstOrNull()?.created.orEmpty() } }
        scope.launch {
            env.events.collect { event ->
                if (event is AppEvent.SessionChanged) {
                    visibilityJob?.cancel()
                    // the owner's rewards never outlive their session
                    setState { it.copy(isOwner = false, rewards = null, hidden = false, meta = null, recap = null, unavailable = null, savingVisibility = false, visibilityFailed = false) }
                    load()
                }
            }
        }
        load()
    }

    fun selectYear(year: Int) {
        if (year == current.year || year !in current.years) return
        visibilityJob?.cancel()
        setState { it.copy(year = year, meta = null, recap = null, rewards = null, hidden = false, unavailable = null, savingVisibility = false, visibilityFailed = false) }
        load()
    }

    fun retry() = load()

    /**
     * "Show on my profile": [visible] false hides the year's recap from visitors. The switch shows the saved state:
     * it flips only when the API confirms, and a failed save leaves it as it was with [YearRecapState.visibilityFailed].
     */
    fun setVisible(visible: Boolean) {
        val s = current
        if (s.recap == null || s.savingVisibility || !owns(s.account)) return
        val year = s.year
        setState { it.copy(savingVisibility = true, visibilityFailed = false) }
        visibilityJob = scope.launch {
            try {
                val hidden = env.recapApi.setHidden(year, !visible, s.account)
                if (current.year == year && owns(s.account)) setState { it.copy(hidden = hidden, savingVisibility = false) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReports.handled(e, "recap.visibility")
                if (current.year == year) setState { it.copy(savingVisibility = false, visibilityFailed = true) }
            }
        }
    }

    /** Stages the post about this year for the editor ([AppEnvironment.takePostPrefill]) and gives its screen; null for a visitor. */
    fun publish(): AppScreen? {
        val s = current
        val recap = s.recap ?: return null
        if (!s.isOwner || s.hidden || s.savingVisibility || !owns(s.account)) return null
        val draft = RecapPublish.draft(recap)
        env.stagePostPrefill(s.account, draft.title, draft.body, draft.tags)
        return AppScreen.Editor(EditorArgs(EditorKind.NEW_POST, staged = true))
    }

    private fun owns(account: String) = env.session.current.username == account

    /**
     * No chips for years before the account was created; a year shown from before then (a link) moves to the latest.
     * A creation date that cannot be read keeps every year.
     */
    private suspend fun narrowYears(created: suspend () -> String) {
        val years = RecapSeason.yearsSince(readCreated(created), env.nowMillis())
        if (years == current.years) return
        val moved = current.year !in years
        setState { it.copy(years = years, year = if (moved) years.first() else it.year) }
        if (moved) {
            visibilityJob?.cancel()
            setState { it.copy(meta = null, recap = null, rewards = null, hidden = false, unavailable = null, savingVisibility = false, visibilityFailed = false) }
            load()
        }
    }

    private fun load() {
        job?.cancel()
        val year = current.year
        val account = current.account
        setState { it.copy(isLoading = true, error = null) }
        job = scope.launch {
            env.session.awaitLoaded()
            val owner = owns(account)
            try {
                if (owner) {
                    val r = env.recapApi.owner(year, account)
                    // a switch cancels this read (the event collector reloads); this check covers the moment between
                    if (current.year != year || !owns(account)) return@launch
                    setState {
                        when (r) {
                            is OwnerRecapResult.Ok -> r.recap.let { o -> it.copy(isOwner = true, isLoading = false, meta = o.meta, recap = shown(o.recap), rewards = o.rewards, hidden = o.hidden, unavailable = null) }
                            // a year with no recap of the owner's (not found, not eligible: no post, comment or wave that year): no Retry, no report
                            is OwnerRecapResult.Unavailable -> it.copy(isOwner = true, isLoading = false, meta = null, recap = null, rewards = null, hidden = false, unavailable = r.reason)
                        }
                    }
                } else {
                    val r = env.recapApi.account(year, account)
                    if (current.year != year || owns(account)) return@launch
                    setState {
                        when (r) {
                            is AccountRecapResult.Ok -> it.copy(isOwner = false, isLoading = false, meta = r.meta, recap = shown(r.recap), rewards = null, hidden = false, unavailable = null)
                            is AccountRecapResult.Unavailable -> it.copy(isOwner = false, isLoading = false, meta = null, recap = null, rewards = null, hidden = false, unavailable = r.reason)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // the owner never falls back to the public answer: for a hidden recap that would leave them unable to unhide it
                if (current.year == year && owns(account) == owner) {
                    setState { it.copy(isOwner = owner, isLoading = false, error = AppError.from(e, "recap.load")) }
                }
            }
        }
    }

    private fun shown(recap: AccountRecap) = recap.copy(topPosts = recap.topPosts.map { it.copy(image = env.recapPicture(it.image)) })

    private companion object {
        fun initial(env: AppEnvironment, account: String, year: Int): YearRecapState {
            val years = RecapSeason.years(env.nowMillis())
            val name = RecapApi.normalize(account)
            return YearRecapState(account = name, years = years, year = if (year in years) year else years.firstOrNull() ?: RecapSeason.FIRST_YEAR)
        }
    }
}

/** A post's picture in a recap, which has the address its author wrote: from the image server, at the size of the post's card. */
private fun AppEnvironment.recapPicture(address: String?): String? = SafeTarget.proxify(address, proxyBase, 600, 500)

/** A creation date, or "" when it cannot be read (every year then shows). */
private suspend fun readCreated(read: suspend () -> String): String = try {
    read()
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    // not reported: without the date every recap year shows, as before it was known
    ""
}

/** What a new post editor of [owner] starts with (a recap post), taken once within [TTL_MILLIS] ([createdMillis] monotonic). */
data class PostPrefill(val owner: String, val title: String, val body: String, val tags: List<String>, val createdMillis: Long) {
    companion object {
        const val TTL_MILLIS = 10 * 60_000L
    }
}

data class CommunityRecapState(
    val community: String = "",
    val years: List<Int> = emptyList(),
    val year: Int = 0,
    val isLoading: Boolean = false,
    val error: AppError? = null,
    val view: CommunityRecapView? = null,
    val unavailable: RecapUnavailableReason? = null,
    /** The year's post count when it had too few for a recap. */
    val posts: Long? = null,
) {
    val unavailableText: Pair<String, String>?
        get() = unavailable?.let { RecapText.unavailable(it, community, year, posts, community = true) }
}

/** A community's year (web community-recap.tsx), the newest year first. */
class CommunityRecapModel internal constructor(private val env: AppEnvironment, community: String) :
    StateModel<CommunityRecapState>(
        RecapSeason.years(env.nowMillis()).let { CommunityRecapState(RecapApi.normalize(community), it, it.firstOrNull() ?: RecapSeason.FIRST_YEAR) },
        env.dispatchers,
    ) {
    private var job: Job? = null
    private var started = false

    fun start() {
        if (started) return
        started = true
        scope.launch {
            // no chips for years before the community was created
            val years = RecapSeason.yearsSince(readCreated { env.communityApi.community(current.community)?.createdAt.orEmpty() }, env.nowMillis())
            if (years == current.years) return@launch
            val moved = current.year !in years
            // a moved year drops the earlier year's figures at once, as a picked one does ([selectYear])
            setState { if (moved) it.copy(years = years, year = years.first(), view = null, unavailable = null, posts = null) else it.copy(years = years) }
            if (moved) load()
        }
        load()
    }

    fun selectYear(year: Int) {
        if (year == current.year || year !in current.years) return
        setState { it.copy(year = year, view = null, unavailable = null, posts = null) }
        load()
    }

    fun retry() = load()

    private fun load() {
        job?.cancel()
        val year = current.year
        setState { it.copy(isLoading = true, error = null) }
        job = scope.launch {
            try {
                val r = env.recapApi.community(year, current.community)
                if (current.year != year) return@launch
                setState {
                    when (r) {
                        is CommunityRecapResult.Ok -> {
                            val shown = r.recap.copy(topPosts = r.recap.topPosts.map { p -> p.copy(image = env.recapPicture(p.image)) })
                            it.copy(isLoading = false, view = CommunityRecapView.of(shown), unavailable = null, posts = null)
                        }
                        is CommunityRecapResult.Unavailable -> it.copy(isLoading = false, view = null, unavailable = r.reason, posts = r.posts)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (current.year == year) setState { it.copy(isLoading = false, error = AppError.from(e, "recap.community")) }
            }
        }
    }
}

data class RecapBannerState(
    /** The year the banner offers, for [account]; null: no banner. */
    val year: Int? = null,
    val account: String? = null,
) {
    val title: String? get() = year?.let(RecapText::bannerTitle)
}

/**
 * "Your year is ready", above the feed for the signed-in reader, from the season's opening to mid January (web
 * recap-banner.tsx), only when they have a recap (a hidden one counts: it is still theirs to open). Closing it hides
 * it for that year, for that account only; the choice is wiped with the account's other settings ([AccountPrefs]).
 */
class RecapBannerModel internal constructor(private val env: AppEnvironment) : StateModel<RecapBannerState>(RecapBannerState(), env.dispatchers) {
    private var job: Job? = null
    private var started = false

    fun start() {
        if (started) return
        started = true
        scope.launch {
            env.events.collect { event -> if (event is AppEvent.SessionChanged) refresh() }
        }
        refresh()
    }

    /** Checks again (the app came back: the season may have opened, or the reader dismissed it elsewhere). */
    fun refresh() {
        job?.cancel()
        job = scope.launch {
            env.session.awaitLoaded()
            val user = env.session.current.username
            val now = env.nowMillis()
            val year = RecapSeason.latestYear(now)
            if (user == null || !RecapSeason.isSeason(now) || env.prefs.getString(key(user)) == year.toString()) {
                setState { RecapBannerState() }
                return@launch
            }
            // the last account's banner never shows for this one while its own answer is on the way
            if (current.account != user) setState { RecapBannerState() }
            try {
                val r = env.recapApi.account(year, user)
                // another account now (closing it cancels this read: [dismiss])
                if (env.session.current.username != user) return@launch
                // the season may have ended while it read (asked just before midnight UTC of its last day)
                val later = env.nowMillis()
                if (!RecapSeason.isSeason(later) || RecapSeason.latestYear(later) != year) {
                    setState { RecapBannerState() }
                    return@launch
                }
                val has = r is AccountRecapResult.Ok || (r is AccountRecapResult.Unavailable && r.reason == RecapUnavailableReason.HIDDEN)
                setState { if (has) RecapBannerState(year, user) else RecapBannerState() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // not reported: the banner is an offer; without an answer it is simply not shown
                setState { RecapBannerState() }
            }
        }
    }

    fun dismiss() {
        val s = current
        val user = s.account ?: return
        val year = s.year ?: return
        // a read in flight (a refresh on return) must not bring it back
        job?.cancel()
        env.prefs.putString(key(user), year.toString())
        setState { RecapBannerState() }
    }

    companion object {
        const val KEY_PREFIX = "recap.banner_closed."

        fun key(username: String): String = "$KEY_PREFIX$username"
    }
}
