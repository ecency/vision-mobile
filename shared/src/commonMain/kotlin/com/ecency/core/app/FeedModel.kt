package com.ecency.core.app

import com.ecency.core.api.AccountPostsSort
import com.ecency.core.api.community.CommunityNames
import com.ecency.core.api.model.Post
import com.ecency.core.api.model.PostKey
import com.ecency.core.api.repository.FeedPager
import com.ecency.core.api.repository.FeedSource
import com.ecency.core.api.rpc.RpcErrorException
import com.ecency.core.l10n.L
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException

data class FeedState(
    val items: List<PostCard> = emptyList(),
    /** First page loading (no items yet). */
    val isLoading: Boolean = false,
    /** Pull to refresh in progress (items stay visible). */
    val isRefreshing: Boolean = false,
    val isLoadingMore: Boolean = false,
    val endReached: Boolean = false,
    /** The last load failed: full-screen when [items] is empty, a footer with retry otherwise. */
    val error: AppError? = null,
    /** At least one page arrived since the last refresh. */
    val loaded: Boolean = false,
    /**
     * Pages loaded since the last refresh, counting pages that added nothing new (all duplicates).
     * UIs key their "near the end, load more" check on it, not on [items] size, so such a page does
     * not stall paging.
     */
    val pages: Int = 0,
    /** The tag or community of a ranked feed does not exist (the bridge said so): not an error, nothing to retry. */
    val notFound: FeedNotFound? = null,
) {
    /** What an empty, loaded feed says. */
    val emptyText: String get() = when (notFound) {
        FeedNotFound.TAG -> FeedCopy.TAG_HAS_NO_POSTS
        FeedNotFound.COMMUNITY -> FeedCopy.COMMUNITY_NOT_FOUND
        null -> ReadingUiCopy.NOTHING_HERE_YET
    }
}

/** Which of a ranked feed's tag or community the bridge did not know. */
enum class FeedNotFound { TAG, COMMUNITY }

object FeedCopy {
    val TAG_HAS_NO_POSTS: String get() = L.native.feed.tagHasNoPosts
    val COMMUNITY_NOT_FOUND: String get() = L.native.community.communityNotFound
}

/**
 * One feed screen: ranked (trending/hot/new, optionally a tag or community) or an account's
 * blog/feed. Cards are built on [AppDispatchers.render]; the observer is the signed-in account
 * at the time of [start] / [refresh].
 */
class FeedModel internal constructor(
    private val env: AppEnvironment,
    val source: FeedSource,
    /** RN injects promoted entries on the home feed and the tag screen. */
    private val withPromoted: Boolean = false,
) : StateModel<FeedState>(FeedState(), env.dispatchers) {

    private var pager: FeedPager? = null

    /** The feed's own cards; [FeedState.items] is these with the promoted cards injected. */
    private var base: List<PostCard> = emptyList()
    private var promotedCards: List<PostCard> = emptyList()
    private var promotedPosts: Map<PostKey, Post> = emptyMap()

    /** The entry this feed holds for [card] (for the options menu): a cross-post with its original in it. */
    fun post(card: PostCard): Post? = card.rowKey.let { key -> pinnedPost?.takeIf { it.key == key } ?: posts[key] ?: promotedPosts[key] }

    /** The post whose payout [card] shows, for the breakdown. */
    fun payoutPost(card: PostCard): Post? = post(card)?.subject

    /** An account's pinned post ([pin]): first, marked pinned, its copy in the pages dropped. */
    private var pinnedPermlink: String? = null
    private var pinnedPost: Post? = null
    private var pinnedCard: PostCard? = null
    private var pinJob: Job? = null

    /**
     * Posts deleted on this device while this feed lives (RN feedQueries `deletedPostKeys`): a page, a refresh or a
     * pinned fetch that was already running when the delete landed may still answer with one, and it never shows.
     */
    private val deleted = mutableSetOf<PostKey>()

    /**
     * The account whose own new posts lead this list until hivemind lists them ([PostRepository.localPosts]): its blog
     * and posts lists; null for every other feed.
     */
    private val localAuthor: String? = (source as? FeedSource.Account)
        ?.takeIf { it.sort == AccountPostsSort.BLOG || it.sort == AccountPostsSort.POSTS }?.account

    /**
     * Pages read by themselves in the current chain of loads that nobody asked for: the reads past empty pages and the
     * reads after a page a delete emptied while it rendered, one budget of [MAX_AUTO_ADVANCE]. A load the user or the
     * screen asked for starts a new chain.
     */
    private var autoReads = 0

    /** The local posts [base] leads with now. */
    private var localKeys: Set<PostKey> = emptySet()

    /**
     * [read] (from the top when [top]) with the author's local posts hivemind did not list yet in front; those it did
     * list are forgotten. A later page only forgets: its copy replaces the local one where it is.
     */
    private suspend fun withLocal(read: List<Post>, nsfw: NsfwMode, top: Boolean): List<Post> {
        val author = localAuthor ?: return read
        val locals = shown(env.api.posts.localPosts(author, read.map { it.key }), nsfw)
        localKeys = if (top) locals.mapTo(HashSet()) { it.key } else localKeys - read.map { it.key }.toSet()
        return if (top) locals + read else read
    }

    /** A post of this list's account changed here (just published, or edited): its local copy shows at once. */
    private fun showLocal() {
        val author = localAuthor ?: return
        scope.launch {
            val nsfw = NsfwMode.of(env.prefs)
            val listed = posts.keys - localKeys
            val locals = shown(env.api.posts.localPosts(author, listed), nsfw).filter { it.key !in listed }
            if (locals.isEmpty() && localKeys.isEmpty()) return@launch
            val cards = cards(locals, nsfw)
            val gone = localKeys + locals.map { it.key }
            posts = posts.filterKeys { it !in gone } + locals.associateBy { it.key }
            base = cards + base.filter { it.rowKey !in gone }
            localKeys = locals.mapTo(HashSet()) { it.key }
            moderate()
            redisplay()
        }
    }

    /**
     * What a moderator muted or pinned here moments ago, or took back, over the posts this list holds and their cards: at
     * once when it is done, and again after every read, which may have been asked for before it.
     */
    private fun moderate() {
        val recent = env.recentPostChanges
        val changed = recent.moderated()
        if (changed.isEmpty()) return
        // a cross-post's row changes with the post it shares too: that one is what its card shows and its menu acts on
        fun isChanged(post: Post) = post.key in changed || post.crossPostOriginal?.key in changed
        fun rows(posts: Map<PostKey, Post>) = posts.filterValues(::isChanged)
        fun set(posts: Map<PostKey, Post>) = posts + rows(posts).mapValues { recent.over(it.value) }
        fun set(card: PostCard, post: Post?): PostCard = if (post == null) card else post.moderated.let {
            card.copy(
                isPinned = post.stats.isPinned,
                isMuted = it.isMuted,
                mutedText = if (it.isMuted) MutedReveals.text(it.moderationReason, it.community) else null,
            )
        }
        posts = set(posts)
        promotedPosts = set(promotedPosts)
        pinnedPost = pinnedPost?.let(recent::over)
        base = Cards.replaceChanged(base, rows(posts).keys, { it.rowKey }) { set(it, posts[it.rowKey]) }
        promotedCards = Cards.replaceChanged(promotedCards, rows(promotedPosts).keys, { it.rowKey }) { set(it, promotedPosts[it.rowKey]) }
        pinnedCard = pinnedCard?.let { card -> if (pinnedPost?.let(::isChanged) == true) set(card, pinnedPost) else card }
    }

    /** A reblog this list's account took back here moments ago: it leaves the account's own blog, also when a node still lists it. */
    private fun isUndoneReblog(key: PostKey): Boolean {
        val blog = (source as? FeedSource.Account)?.takeIf { it.sort == AccountPostsSort.BLOG }?.account ?: return false
        return key.author != blog && env.recentPostChanges.isReblogged(blog, key) == false
    }

    private fun display(): List<PostCard> {
        // a pin the viewer muted since it loaded is hidden like the author's other cards
        val pin = pinnedCard?.takeIf { !it.isByMuted() }
        val own = if (pin == null) base else listOf(pin) + base.filter { it.rowKey != pin.rowKey }
        // deleted here (Sentry ECENCY-MOBILE-3YS): also before this list opened while hivemind still lists it, a promoted
        // entry, and a page whose cards were made before the delete landed
        val gone = deleted + env.api.posts.deletedRecently()
        // a promoted cross-post is the sharer's card, its row in the list the original's: the same row must not come twice
        val rows = own.mapTo(HashSet()) { it.rowKey }
        return Promoted.inject(own.filter { !it.isOneOf(gone) }, promotedCards, { it.key }) { it.isByMuted() || it.isOneOf(gone) || it.rowKey in rows }
    }

    /** The author of the post shown, or who shared it, is on the reader's mute list: a cross-post brings neither back. */
    private fun PostCard.isByMuted() = author in env.mutedAuthors || crossPostAuthor in env.mutedAuthors

    /** One of [keys] is the card's post or, for a cross-post, the row itself (RN matches a delete on the post shown). */
    private fun PostCard.isOneOf(keys: Set<PostKey>) = key in keys || rowKey in keys

    /**
     * RN feedQueries `pinnedPermlink`: the account's pinned post (profile metadata `pinned`) is fetched on its own
     * and leads this account feed, marked pinned (RN `is_pinned_blog`). Null takes it away (an unpin). Only for an
     * account's own feed; a post the feed would hide (muted, nsfw hidden) stays hidden.
     */
    fun pin(permlink: String?) {
        if (source !is FeedSource.Account || permlink == pinnedPermlink) return
        pinnedPermlink = permlink
        // a changed pin: the old one leaves at once (the new one shows when it arrived)
        pinnedPost = null
        pinnedCard = null
        if (current.loaded) redisplay()
        loadPin()
    }

    /** Fetches [pinnedPermlink] again: on [pin], and with every load from the top (votes, stats, a failed try). */
    private fun loadPin() {
        val account = (source as? FeedSource.Account)?.account ?: return
        val permlink = pinnedPermlink
        pinJob?.cancel()
        if (permlink == null) return
        pinJob = scope.launch {
            try {
                val nsfw = NsfwMode.of(env.prefs)
                val observer = env.session.current.username
                val found = env.api.feeds.resolved(env.api.posts.getPost(account, permlink, observer) ?: return@launch, observer)
                val post = found.copy(stats = found.stats.copy(isPinnedBlog = true))
                if (post.author != account || shown(listOf(post), nsfw).isEmpty()) return@launch
                if (permlink != pinnedPermlink) return@launch
                pinnedPost = post
                pinnedCard = cards(listOf(post), nsfw).firstOrNull()
                moderate()
                if (current.loaded) redisplay()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReports.quiet(e, "feed.pinned")
                // the feed shows without it, as RN's failed pinned query; the next refresh tries again
            }
        }
    }

    /** The items again after [base] or the promoted cards changed (deleted, muted, votes). */
    private fun redisplay() {
        val next = display()
        setState { if (next == it.items) it else it.copy(items = next) }
    }
    private var job: Job? = null
    private val nextPage = NextPage(scope, ::loadMore)
    private var posts: Map<PostKey, Post> = emptyMap()

    /** When the shown cards began to be read ([Freshness.stamp]); a long trip away since makes them stale. */
    private var readAt = Long.MIN_VALUE

    init {
        // votes made anywhere show on these cards at once; only the cards whose vote changed are rebuilt
        scope.launch {
            var previous = env.localVotes.state.value
            env.localVotes.state.drop(1).collect { local ->
                val changed = Cards.changedKeys(previous, local)
                previous = local
                if (changed.isEmpty()) return@collect
                val user = env.session.current.username
                base = Cards.replaceChanged(base, changed, { it.key }) { c -> posts[c.rowKey]?.let { Cards.withVote(c, it, user, local[c.key]) } }
                pinnedCard = pinnedCard?.let { c -> if (c.key in changed) pinnedPost?.let { Cards.withVote(c, it, user, local[c.key]) } ?: c else c }
                promotedCards = Cards.replaceChanged(promotedCards, changed, { it.key }) { c -> promotedPosts[c.rowKey]?.let { Cards.withVote(c, it, user, local[c.key]) } }
                setState { s ->
                    val items = Cards.replaceChanged(s.items, changed, { it.key }) { c ->
                        (posts[c.rowKey] ?: pinnedPost?.takeIf { it.key == c.rowKey } ?: promotedPosts[c.rowKey])?.let { Cards.withVote(c, it, user, local[c.key]) }
                    }
                    if (items === s.items) s else s.copy(items = items)
                }
            }
        }
        // the observer changed: votes and muted state differ per account, so load again in place
        scope.launch {
            env.events.collect { event ->
                if (event is AppEvent.SessionChanged && (current.loaded || job?.isActive == true)) refresh()
                if (event is AppEvent.PostChanged && event.key.author == localAuthor && current.loaded) {
                    // a load running now may have read the local posts before this one: once it is in, it shows too
                    val running = job?.takeIf { it.isActive }
                    if (running == null) showLocal() else scope.launch { running.join(); showLocal() }
                }
                if (event is AppEvent.PostChanged) {
                    if (event.key in env.recentPostChanges.moderated()) {
                        moderate()
                        redisplay()
                    }
                    if (isUndoneReblog(event.key) && base.any { it.rowKey == event.key }) {
                        base = base.filter { it.rowKey != event.key }
                        posts = posts - event.key
                        redisplay()
                    }
                }
                // deleted from this device: the card goes at once (RN removes it from the list cache)
                if (event is AppEvent.PostDeleted) deleted += event.key
                // a wave published again with the same text has the deleted one's key: it is that wave, back
                if (event is AppEvent.WavePosted) deleted -= event.key
                // the pinned post, also while its fetch is still running (that answer is dropped with the key)
                if (event is AppEvent.PostDeleted && (pinnedPost?.key == event.key ||
                        (source as? FeedSource.Account)?.let { PostKey(it.account, pinnedPermlink ?: "") } == event.key)) {
                    pinJob?.cancel()
                    pinnedPost = null
                    pinnedCard = null
                    if (current.loaded) redisplay()
                }
                // what this feed holds, not what it shows: display() hides a deleted key at once, so the pin's
                // redisplay above has already taken the card off the screen
                if (event is AppEvent.PostDeleted && (event.key in posts || base.any { it.isOneOf(setOf(event.key)) } || promotedCards.any { it.key == event.key })) {
                    base = base.filter { !it.isOneOf(setOf(event.key)) }
                    posts = posts.filterValues { it.key != event.key && it.subject.key != event.key }
                    promotedCards = promotedCards.filter { it.key != event.key }
                    promotedPosts = promotedPosts - event.key
                    redisplay()
                }
                // RN drops a muted author's posts from the list at once (the author is in the mute list by now)
                if (event is AppEvent.MutesLoaded || event is AppEvent.AuthorMuted) {
                    base = base.filter { !it.isByMuted() }
                    redisplay()
                }
            }
        }
    }

    /**
     * The feed is shown (the apps call it on show and on every return to the foreground): loads the first page unless
     * already loaded or loading, and refreshes quietly when the cards predate a long trip away (README "Foreground refresh").
     */
    fun start() {
        if (job?.isActive == true) return
        if (!current.loaded) load(reset = true, refreshing = false)
        else if (env.freshness.isStale(readAt)) refreshQuietly()
    }

    /** Drops everything and loads the first page again; cancels a running load. */
    fun refresh() = load(reset = true, refreshing = current.items.isNotEmpty())

    /**
     * [refresh], then suspends until it finished (or failed): for pull to refresh, which keeps its
     * spinner until then. Cancelled when the model is closed. Call on the main thread.
     */
    @Throws(CancellationException::class)
    suspend fun refreshAndWait() {
        refresh()
        // waits in the model's scope, so closing the model ends the wait instead of leaving it hanging
        scope.async { state.first { !it.isRefreshing && !it.isLoading } }.await()
    }

    /** Next page; no-op while one is on its way, at the end, or after an error (use [retry]). */
    fun loadMore() {
        val s = current
        if (nextPage.mustWait(job, reload = !s.isLoadingMore && s.items.isNotEmpty()) || s.endReached || s.error != null || !s.loaded) return
        load(reset = false, refreshing = false)
    }

    /** Repeats whatever failed: the first page when nothing is shown, else the next page. */
    fun retry() {
        if (job?.isActive == true) return
        // a failed first page or refresh drops the pager: start over, keeping visible cards
        val reset = !current.loaded || pager == null
        load(reset = reset, refreshing = reset && current.items.isNotEmpty())
    }

    /** RN usePromotedPostsQuery: fetched with the first page (and on refresh); a failure shows none. */
    /** The promoted read in flight: a newer one replaces it, so an older answer never lands last. */
    private var promotedJob: Job? = null

    private fun loadPromoted(nsfw: NsfwMode) {
        promotedJob?.cancel()
        // read for this account: an answer for another one (the session changed meanwhile) is dropped
        val observer = env.session.current.username
        promotedJob = scope.launch {
            val list = try {
                env.rest.promotedEntries(observer.orEmpty())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReports.quiet(e, "feed.promoted")
                return@launch
            }.filter { nsfw != NsfwMode.HIDE || !NsfwMode.isNsfw(it) }.distinctBy { it.key }
            val user = env.session.current.username
            if (user != observer) return@launch
            val local = env.localVotes.state.value
            val cards = dispatchers.rows(list, "feed.card") {
                Cards.of(it, env.renderer, user, local[it.subject.key], env.proxyBase, promoted = true, nsfwWarn = nsfw == NsfwMode.WARN)
            }
            // the account may have changed while the cards rendered
            if (env.session.current.username != observer) return@launch
            promotedPosts = list.associateBy { it.key }
            promotedCards = cards
            moderate()
            redisplay()
            env.localVotes.retireConfirmed(list, user)
        }
    }

    /**
     * The communities feed ("my") is the observer's subscriptions: with no one signed in (a logout while it was open
     * reloads it on SessionChanged) there is nothing to ask, and the bridge refuses "invalid account (not specified)"
     * (Sentry ECENCY-MOBILE-3X2). It shows an empty list instead.
     */
    private fun needsObserverMissing(): Boolean =
        (source as? FeedSource.Ranked)?.tag == FeedSource.myCommunities().tag && env.session.current.username == null

    private fun showNothingToAsk() {
        job?.cancel()
        pager = null
        // and nothing kept to show again: a later redisplay (a mute) must not bring the earlier account's cards back
        base = emptyList()
        pinnedPost = null
        pinnedCard = null
        promotedCards = emptyList()
        promotedPosts = emptyMap()
        setState { it.copy(isLoading = false, isRefreshing = false, isLoadingMore = false, error = null, notFound = null, items = emptyList(), loaded = true, endReached = true) }
    }

    private fun load(reset: Boolean, refreshing: Boolean, chained: Boolean = false) {
        if (needsObserverMissing()) return showNothingToAsk()
        // what this chain of loads nobody asked for has read by itself so far ([autoReads])
        val autoBefore = if (chained) autoReads else 0
        job?.cancel()
        if (reset) loadPin()
        if (reset) pager = env.api.feeds.pager(source, env.session.current.username)
        val stamp = env.freshness.stamp()
        val activePager = pager ?: env.api.feeds.pager(source, env.session.current.username).also { pager = it }
        setState {
            it.copy(
                isLoading = reset && !refreshing,
                isRefreshing = refreshing,
                isLoadingMore = !reset,
                error = null,
                notFound = null,
                items = if (reset && !refreshing) emptyList() else it.items,
            )
        }
        job = scope.launch {
            try {
                val nsfw = NsfwMode.of(env.prefs)
                var fresh = shown(activePager.loadMore(), nsfw)
                var read = 1
                // nothing to show yet is not the end: the lists only ask for more from a card on screen. Capped, so a
                // feed filtered almost whole (an nsfw tag under "Always hide") shows its empty state with load more
                while (fresh.isEmpty() && (reset || base.isEmpty()) && !activePager.isEndReached && autoBefore + read <= MAX_AUTO_ADVANCE) {
                    fresh = shown(activePager.loadMore(), nsfw)
                    read++
                }
                val all = withLocal(fresh, nsfw, top = reset)
                val cards = cards(all, nsfw)
                posts = (if (reset) emptyMap() else posts) + all.associateBy { it.key }
                // a later page holding a post shown from its local copy: the page's copy, once
                base = if (reset) cards else base.filter { c -> fresh.none { it.key == c.rowKey } } + cards
                moderate()
                if (reset) readAt = stamp
                if (reset && withPromoted) loadPromoted(nsfw)
                setState {
                    it.copy(
                        items = display(),
                        isLoading = false,
                        isRefreshing = false,
                        isLoadingMore = false,
                        endReached = activePager.isEndReached,
                        loaded = true,
                        // every page read, skipped ones too: the quiet refresh reads this many again
                        pages = (if (reset) 0 else it.pages) + read,
                    )
                }
                env.localVotes.retireConfirmed(fresh, env.session.current.username)
                PerfMarks.markOnce(PerfEvent.FEED_FIRST_PAGE)
                // the page had cards to show until a delete landed while they were made: nothing is left on screen to
                // ask for more, so the next page is read by itself (once this load has ended)
                // within the one budget of the reads of empty pages above
                autoReads = autoBefore + (read - 1)
                if (fresh.isNotEmpty() && current.items.isEmpty() && !activePager.isEndReached && autoReads < MAX_AUTO_ADVANCE) {
                    autoReads++
                    val ending = currentCoroutineContext()[Job]
                    scope.launch {
                        ending?.join()
                        val s = current
                        if (job?.isActive != true && !s.endReached && s.error == null && s.loaded) load(reset = false, refreshing = false, chained = true)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (reset) pager = null
                // the bridge does not know the feed's tag or community: shown as such, not an error (issue #3701)
                val missing = if (reset) notFound(e) else null
                if (missing != null) {
                    posts = emptyMap()
                    base = emptyList()
                    setState { it.copy(items = emptyList(), isLoading = false, isRefreshing = false, isLoadingMore = false, loaded = true, endReached = true, notFound = missing) }
                } else {
                    setState { it.copy(isLoading = false, isRefreshing = false, isLoadingMore = false, error = AppError.from(e, "feed.load")) }
                }
            }
        }
    }

    /**
     * README "Foreground refresh": the pages shown are read again from the top in the background (RN refetches every
     * page of the infinite query) and replace the cards at once when all arrived: no spinner, no skeleton, the list
     * stays. A failure keeps the cards and says nothing; the next show tries again.
     */
    private fun refreshQuietly() {
        if (needsObserverMissing()) return showNothingToAsk()
        loadPin()
        val stamp = env.freshness.stamp()
        val loaded = current.pages.coerceAtLeast(1)
        // the first pages only (#3704): a feed scrolled far is not read again page after page
        val wanted = minOf(loaded, MAX_QUIET_PAGES)
        val fresh = env.api.feeds.pager(source, env.session.current.username)
        job = scope.launch {
            try {
                val nsfw = NsfwMode.of(env.prefs)
                val read = mutableListOf<Post>()
                var pages = 0
                // as many pages as were loaded, up to the cap; with nothing to show, on to the first load's cap at most
                while (!fresh.isEndReached && (pages < wanted || (read.isEmpty() && pages <= MAX_AUTO_ADVANCE))) {
                    read += shown(fresh.loadMore(), nsfw)
                    pages++
                }
                // fewer pages read than were loaded: the rows the reader had stay after the fresh ones, and paging goes on
                // from where it was (an old pager at the feed's end is not kept: the feed may go on further now)
                val old = pager
                val kept = old != null && !old.isEndReached && loaded > pages && !fresh.isEndReached
                val fresher = withLocal(read, nsfw, top = true)
                val all = if (kept && old != null) {
                    // by post, not by page: whatever is shown now (rows an earlier quiet refresh brought included) that the
                    // fresh pages did not bring back, in its order, filtered as shown
                    val got = fresher.map { it.key }.toSet()
                    old.markSeen(got)
                    fresher + shown(posts.values.toList(), nsfw).filter { it.key !in got }
                } else {
                    fresher
                }
                val cards = cards(all, nsfw)
                val next = if (kept && old != null) old else fresh
                pager = next
                posts = all.associateBy { it.key }
                base = cards
                moderate()
                readAt = stamp
                if (withPromoted) loadPromoted(nsfw)
                setState { it.copy(items = display(), endReached = next.isEndReached, loaded = true, error = null, notFound = null, pages = if (kept) loaded else pages) }
                env.localVotes.retireConfirmed(read, env.session.current.username)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReports.quiet(e, "feed.refresh")
                // the cards on screen stay as they are
            }
        }
    }

    /**
     * A ranked feed of a tag or community the bridge says does not exist ("Tag x does not exist", "Community x does
     * not exist"); null otherwise. Only the first page: a later page's "Post a/b does not exist" (its start post was
     * deleted) is an error with retry, never the end of the feed.
     */
    private fun notFound(e: Throwable): FeedNotFound? {
        val ranked = source as? FeedSource.Ranked ?: return null
        if (ranked.tag.isEmpty() || ranked.tag == FeedSource.myCommunities().tag) return null
        val rpc = generateSequence(e) { it.cause }.take(8).filterIsInstance<RpcErrorException>().firstOrNull() ?: return null
        if (!MISSING_TAG.containsMatchIn(rpc.rpcMessage) && !INVALID_TAG.containsMatchIn(rpc.rpcMessage)) return null
        return if (CommunityNames.isCommunity(ranked.tag)) FeedNotFound.COMMUNITY else FeedNotFound.TAG
    }

    /**
     * RN filterNsfwPost ("Always hide") and the account's mutes, and what was deleted here: a page of only those is
     * empty, so the next one is read by itself ([display] filters again for a delete that lands after this).
     */
    private fun shown(posts: List<Post>, nsfw: NsfwMode): List<Post> {
        val deletedHere = env.api.posts.deletedRecently()
        return posts.filter {
            (nsfw != NsfwMode.HIDE || !NsfwMode.isNsfw(it.crossPostOriginal ?: it)) &&
                it.author !in env.mutedAuthors && it.subject.author !in env.mutedAuthors && !isUndoneReblog(it.key) &&
                listOf(it.key, it.subject.key).none { key -> key in deleted || key in deletedHere }
        }
    }

    private suspend fun cards(posts: List<Post>, nsfw: NsfwMode): List<PostCard> {
        val user = env.session.current.username
        val local = env.localVotes.state.value
        return dispatchers.rows(posts, "feed.card") {
            Cards.of(it, env.renderer, user, local[it.subject.key], env.proxyBase, nsfwWarn = nsfw == NsfwMode.WARN)
        }
    }

    companion object {
        private val MISSING_TAG = Regex("""\b(tag|community)\b[^\n]*\bdoes not exist""", RegexOption.IGNORE_CASE)

        /** The node's answer for a tag it can never hold (a comma, a capital, a letter outside a to z): no posts either. */
        private val INVALID_TAG = Regex("""\binvalid tag\b""", RegexOption.IGNORE_CASE)

        /** Pages read by themselves after one that filtered down to nothing (as [AssetDetailsModel.MAX_AUTO_ADVANCE]). */
        const val MAX_AUTO_ADVANCE = 5

        /** Pages a quiet refresh reads again at most (#3704); the rows loaded after them stay. */
        const val MAX_QUIET_PAGES = 3
    }
}
