package com.ecency.core.app

import com.ecency.core.api.ownVote
import com.ecency.core.api.model.Post
import com.ecency.core.api.model.PostKey
import com.ecency.core.api.repository.CommentSort
import com.ecency.core.api.repository.Discussion
import com.ecency.core.l10n.L
import com.ecency.core.render.blocks.Block
import com.ecency.core.render.methods.orFallback
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException

/** One row of the comment list: a comment at [level] 1..3 with its rendered body. */
data class CommentItem(
    val post: Post,
    val level: Int,
    /** Replies exist below level 3: show "more replies" (opens [Route.Post] for this comment). */
    val hasHiddenReplies: Boolean,
    /** Just posted from this device, not yet indexed by the API. */
    val isLocal: Boolean,
    /** Header data (author, avatar, reputation, payout, votes); summary and image are empty. */
    val card: PostCard,
    val blocks: List<Block>,
    /** [isLocal] and not seen on chain yet: "sending to the chain". Once the chain holds it, it shows as posted. */
    val isSending: Boolean = false,
) {
    val key: PostKey get() = post.key
}

data class PostState(
    val key: PostKey,
    val post: Post? = null,
    /** Header data for the post itself (title, author, payout, votes...). */
    val card: PostCard? = null,
    /** Null until rendered (off the main thread); then the body blocks, possibly empty. */
    val body: List<Block>? = null,
    val isLoading: Boolean = false,
    val isRefreshing: Boolean = false,
    val notFound: Boolean = false,
    /** With [notFound]: nothing under the author's name is shown ([com.ecency.core.api.ecency.Takedowns.hidesAccount]). */
    val takenDown: Boolean = false,
    /** Loading the post failed. */
    val error: AppError? = null,
    val comments: List<CommentItem> = emptyList(),
    val commentsLoading: Boolean = false,
    /** Loading the discussion failed (the post itself may be fine). */
    val commentsError: AppError? = null,
    val commentSort: CommentSort = CommentSort.TRENDING,
    /** RN parentPost: the parent of a comment opened on its own (not for waves). */
    val parent: Post? = null,
    /** The parent's plain summary (RN parseSummary). */
    val parentSummary: String = "",
    /** Top-level comments by known bots (RN BotCommentsPreview / botComments screen), rendered like [comments]. */
    val botComments: List<CommentItem> = emptyList(),
    /** RN postReadingMetadata (words, minutes, speech text); null until computed. */
    val reading: ReadingInfo? = null,
    /** RN postDisplayView footer `<Tags>`: the category and tags, community titles filled in as they are looked up. */
    val tags: List<PostTag> = emptyList(),
    /**
     * The post or comment opened itself, covered: its author is on a moderation list or muted by the reader (never the
     * reader's own). The screen shows this card's hint in place of the body until revealed ([MutedReveals]); null shows it.
     */
    val bodyCover: PostCard? = null,
) {
    /** What a screen without a post says ([notFound]). */
    val missingText: String get() = if (takenDown) L.native.reading.postTakenDown else ReadingUiCopy.THIS_POST_DOES_NOT
}

/**
 * A post and its discussion. The post usually comes from the feed's cache at once; its body is
 * rendered on [AppDispatchers.render] and cached per post and last update, so reopening it is
 * instant. Comments are sorted by [CommentSort] with the pinned reply first and replies posted
 * from this device on top, nested to level 3.
 */
class PostModel internal constructor(
    private val env: AppEnvironment,
    val key: PostKey,
) : StateModel<PostState>(PostState(key), env.dispatchers) {

    private var postJob: Job? = null
    private var commentsJob: Job? = null

    /**
     * Watches the moderation read ([ModeratedAuthors]) apart from the comment loads, so a reload that fails or replaces
     * another never drops it: its names cover the shown thread when they land, also after [MODERATION_WAIT_MILLIS].
     */
    private var moderationJob: Job? = null

    /** The last discussion read, split with [readBots] only; the moderation names split it again in memory. */
    private var read: Discussion? = null
    private var readBots: Set<String> = emptySet()

    /**
     * Post reads answered ([postReads]), and how many had when [read] answered ([readAfterPostReads]): a post read
     * answering after the discussion is the fresher copy of the post, also when its `updated` is the same (votes).
     */
    private var postReads = 0
    private var readAfterPostReads = 0

    /** The bots the shown split used: [readBots] without the flagged ones. */
    private var splitBots: Set<String>? = null

    /**
     * Comment loads started ([loads]) and the one whose discussion [read] holds ([readLoad]): while the running load has
     * not read yet, it uses the names that land meanwhile itself. A counter, not a flag: a replaced load's late end
     * cannot mark the newer one done.
     */
    private var loads = 0
    private var readLoad = 0
    private var discussion: Discussion? = null
    private var localKeys: Set<PostKey> = emptySet()

    /**
     * Comments deleted from this device while this screen is open: a comments load that was already reading or
     * building when the delete landed leaves them out (its answer is from before the delete).
     */
    private val deletedHere = mutableSetOf<PostKey>()

    private fun notDeleted(items: List<CommentItem>) = if (deletedHere.isEmpty()) items else items.filter { it.key !in deletedHere }

    init {
        scope.launch {
            var previous = env.localVotes.state.value
            env.localVotes.state.drop(1).collect { local ->
                val changed = Cards.changedKeys(previous, local)
                previous = local
                if (changed.isNotEmpty()) applyVotes(changed)
            }
        }
        scope.launch {
            env.events.collect { event ->
                // a comments load already running may answer with it: it is left out when that answer is shown
                if (event is AppEvent.PostDeleted) deletedHere += event.key
                // a wave published again with the same text has the deleted one's key: it is that wave, back
                if (event is AppEvent.WavePosted) deletedHere -= event.key
                when {
                    event is AppEvent.CommentPosted && event.root == key -> loadComments(refresh = false)
                    // RN commentView reads the account's mutes on every render: a mute or unmute covers or uncovers at once
                    event is AppEvent.AuthorMuted -> coverAgain { it == event.author }
                    event is AppEvent.AuthorUnmuted -> coverAgain { it == event.author }
                    event is AppEvent.MutesLoaded -> coverAgain { true }
                    // the menu changed this post (pin, mute, reblog) or one of its comments
                    event is AppEvent.PostChanged && event.key == key && current.post != null -> {
                        // an edit made here shows at once, also when the reads below fail
                        current.post?.let { shown ->
                            val edited = env.api.posts.withEdit(shown)
                            if (edited !== shown) showPost(edited)
                        }
                        refresh()
                    }
                    (event is AppEvent.PostChanged && current.comments.any { it.key == event.key }) ||
                        (event is AppEvent.PostDeleted && (current.comments.any { it.key == event.key } || current.botComments.any { it.key == event.key })) ->
                        loadComments(refresh = true)
                    // another observer: votes on the post and its comments differ, so fetch both again in place
                    event is AppEvent.SessionChanged && (current.post != null || postJob?.isActive == true) -> {
                        // the shown rows are covered for the new reader at once (their own replies are not), read or not
                        coverAgain { true }
                        refresh()
                    }
                }
            }
        }
    }

    /** Loads the post and comments unless already loaded or loading. */
    fun start() {
        if (current.post != null || postJob?.isActive == true) {
            // a screen returned to: another screen may have read the moderation names since (they notify no one), so the
            // post and its comments are covered again from the latest ones, read again when due
            if (current.post != null) watchModeration()
            return
        }
        loadPost(refresh = false)
        loadComments(refresh = false)
    }

    /** Fetches both again, bypassing caches. */
    fun refresh() = refresh(pulled = false)

    private fun refresh(pulled: Boolean) {
        loadPost(refresh = true, pulled)
        loadComments(refresh = true)
    }

    /**
     * [refresh], then suspends until the post and its comments finished loading (or failed): for pull
     * to refresh. A post that could not be read again stays, and a toast says so. Cancelled when the
     * model is closed. Call on the main thread.
     */
    @Throws(CancellationException::class)
    suspend fun refreshAndWait() {
        refresh(pulled = true)
        // waits in the model's scope, so closing the model ends the wait instead of leaving it hanging
        scope.async { state.first { !it.isLoading && !it.isRefreshing && !it.commentsLoading } }.await()
    }

    fun retry() {
        if (current.post == null || current.error != null) loadPost(refresh = true)
        if (current.commentsError != null || discussion == null) loadComments(refresh = true)
    }

    fun setCommentSort(sort: CommentSort) {
        if (sort == current.commentSort) return
        setState { it.copy(commentSort = sort) }
        loadComments(refresh = false)
    }

    private fun loadPost(refresh: Boolean, pulled: Boolean = false) {
        postLoads++
        postJob?.cancel()
        if (env.takedowns.hidesAccount(key.author)) return showMissing(takenDown = true)
        setState { it.copy(isLoading = it.post == null, isRefreshing = refresh && it.post != null, error = null) }
        postJob = scope.launch {
            try {
                val post = env.api.posts.getPostVerified(key.author, key.permlink, env.session.current.username, refresh)
                if (post == null) {
                    showMissing(takenDown = false)
                    return@launch
                }
                postReads++
                showPost(post)
                setState { it.copy(isLoading = false, isRefreshing = false) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val error = AppError.from(e, "post.loadPost")
                setState { it.copy(isLoading = false, isRefreshing = false, error = error) }
                if (pulled && current.post != null) env.ui.toast(error)
            }
        }
    }

    /** Deleted or taken down while open: only the notice shows, never the old post under it (#3704). */
    private fun showMissing(takenDown: Boolean) {
        commentsJob?.cancel()
        moderationJob?.cancel()
        read = null
        bodyJob?.cancel()
        setState { PostState(key = it.key, notFound = true, takenDown = takenDown, commentSort = it.commentSort) }
    }

    /** The account, post and load last looked up: one lookup per load of the post, a refresh asks again. */
    private var voteAsked: Triple<String, PostKey, Int>? = null
    private var postLoads = 0

    /** The chain lookup in flight; a read that knows the vote cancels it, so its answer never lands over the read's. */
    private var voteLookup: Job? = null

    /**
     * When the post's read does not say whether the account voted (SDK normalizeEntry "unknown": a node without bridge
     * v2 whose voter list stops at 1000 rows, or a v1 row with rshares 0 and no percent, which a weightless vote of an
     * account with little HP and a removed vote both give), the chain is asked once per load of the post in the
     * background (`database_api.list_votes`, SDK getEntryVote). A vote is then shown as this device's own votes are
     * ([LocalVotes]), and taken back when a later load knows the vote itself or finds it removed. A vote made on this
     * device always wins. Not RN.
     */
    private fun resolveUnknownVote(post: Post) {
        val me = env.session.current.username ?: return
        if (!isChainRead(env.localVotes.get(post.key))) return
        if (post.knowsVoteOf(me)) {
            // the read itself answers: it stands, over a lookup still on its way
            voteLookup?.cancel()
            voteAsked = null
            if (env.localVotes.get(post.key)?.fromChain == true) env.localVotes.remove(post.key)
            return
        }
        val ask = Triple(me, post.key, postLoads)
        if (voteAsked == ask) return
        voteAsked = ask
        voteLookup?.cancel()
        voteLookup = scope.launch {
            try {
                val vote = env.api.hive.ownVote(post.author, post.permlink, me)
                // another account, a vote made here meanwhile, a newer load of the post, or a read that knows decides
                if (env.session.current.username != me || postLoads != ask.third || voteAsked != ask || !isChainRead(env.localVotes.get(post.key))) return@launch
                if (vote == null) {
                    if (env.localVotes.get(post.key)?.fromChain == true) env.localVotes.remove(post.key)
                } else {
                    // its rshares are in the post's payout: a later change of the vote here takes them off first
                    env.localVotes.set(post.key, LocalVote(vote.percent ?: 0, pending = false, fromChain = true, earlierRshares = vote.rshares))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // the post shows as the bridge has it; the next load asks again
                if (voteAsked == ask) voteAsked = null
                ErrorReports.quiet(e, "post.ownVote")
            }
        }
    }

    /**
     * No vote of this device for the post, or one read from the chain by any post screen ([LocalVote.fromChain]): it
     * is checked again on every load, also on a screen opened later. A vote made on this device always wins.
     */
    private fun isChainRead(local: LocalVote?): Boolean = local == null || local.fromChain

    /** Shows [post]; renders its body only when it is new or was updated. */
    private suspend fun showPost(post: Post) {
        val previous = current.post
        val card = card(post, withSummary = false)
        setState { it.copy(post = post, card = card, notFound = false, tags = PostTags.of(post, tagTitles), bodyCover = bodyCoverOf(card)) }
        lookUpTagTitles(post)
        env.localVotes.retireConfirmed(listOf(post), env.session.current.username)
        resolveUnknownVote(post)
        // RN usePlausibleTracker: one pageview per post screen, when its post first loads
        if (!pageviewRecorded) {
            pageviewRecorded = true
            env.analytics.pageview(post.url)
        }
        // a wave opened as its own thread votes with the wave weight memory too (RN isWavePost)
        if (post.parentAuthor in WAVES_HOSTS) env.waves.markWaves(listOf(post.key))
        if (previous != null && previous.updated == post.updated && current.body != null) return
        // one render per version, even when the post and the discussion arrive together
        if (renderingVersion == post.updated && bodyJob?.isActive == true) return
        bodyJob?.cancel()
        renderingVersion = post.updated
        if (post.depth > 0 && !post.parentAuthor.isNullOrEmpty() && current.parent == null) loadParent(post)
        scope.launch {
            val reading = kotlinx.coroutines.withContext(env.dispatchers.render) { ReadingInfo.of(post) }
            if (current.post?.updated == post.updated) setState { it.copy(reading = reading) }
        }
        bodyJob = scope.launch {
            val blocks = env.renderBody(post)
            // the opened item's own cover is known before its body shows, as the comments wait for the names (at most
            // MODERATION_WAIT_MILLIS; names that land later cover it then)
            // once per screen: a body the comments' load already waited for (its only copy) does not wait again
            if (!namesWaited) kotlinx.coroutines.withTimeoutOrNull(MODERATION_WAIT_MILLIS) { watchModeration().join() }
            namesWaited = true
            if (current.post?.updated == post.updated) {
                setState { it.copy(body = blocks, bodyCover = it.card?.let(::bodyCoverOf)) }
                PerfMarks.mark(PerfEvent.POST_BODY_READY)
            }
        }
    }

    private var bodyJob: Job? = null

    /** The names were waited for once on this screen ([MODERATION_WAIT_MILLIS]): later bodies show at once. */
    private var namesWaited = false

    /** Community titles of the post's tags (RN tagContainer getCommunity): a title, or null for no such community. */
    private val tagTitles = mutableMapOf<String, String?>()
    private val tagLookups = mutableSetOf<String>()

    private fun lookUpTagTitles(post: Post) {
        for (name in PostTags.lookups(post)) {
            if (!tagLookups.add(name)) continue // once per screen, even when the post comes again
            scope.launch {
                val title = try {
                    env.communityApi.community(name)?.title.orEmpty()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // not reported: optional community title, RN falls back to the name
                    return@launch // RN's fallback: the name, still a community
                }
                tagTitles[name] = title.ifBlank { null }
                current.post?.let { p -> setState { it.copy(tags = PostTags.of(p, tagTitles)) } }
            }
        }
    }

    private var pageviewRecorded = false

    private fun loadParent(post: Post) {
        // RN skips waves (their parent is a container post of the host account)
        if (post.parentAuthor in WAVES_HOSTS) return
        scope.launch {
            val parent = try {
                env.api.posts.getPost(post.parentAuthor!!, post.parentPermlink.orEmpty(), env.session.current.username)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReports.quiet(e, "post.parent")
                null
            } ?: return@launch
            val summary = kotlinx.coroutines.withContext(env.dispatchers.render) { env.renderer.summary(parent) }
            // the post was found gone meanwhile: "not found" shows alone (#3704)
            setState { if (it.notFound) it else it.copy(parent = parent, parentSummary = summary) }
        }
    }
    private var renderingVersion: String? = null

    private fun loadComments(refresh: Boolean) {
        commentsJob?.cancel()
        if (env.takedowns.hidesAccount(key.author)) return
        setState { it.copy(commentsLoading = true, commentsError = null) }
        val moderation = watchModeration()
        val load = ++loads
        commentsJob = scope.launch {
            try {
                // web #2255: the moderation lists are read beside the discussion and the thread waits for them (at most
                // MODERATION_WAIT_MILLIS, then the last names known; the names that land later cover it then)
                val botNames = env.botAuthors()
                val fetched = env.api.posts.getDiscussion(
                    key.author, key.permlink, env.session.current.username, current.commentSort, botNames, refresh = refresh,
                )
                read = fetched
                readAfterPostReads = postReads
                readBots = botNames
                readLoad = load
                if (kotlinx.coroutines.withTimeoutOrNull(MODERATION_WAIT_MILLIS) { moderation.join() } == null) {
                    coverNames = env.moderatedAuthors.last
                }
                namesWaited = true
                show(fetched, botNames)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // names that landed while this read ran left the split to it ([watchModeration]): the read still
                // shown takes it now, before the comments say they are loaded
                resplitShown()
                setState { it.copy(commentsLoading = false, commentsError = AppError.from(e, "post.comments")) }
            }
        }
    }

    /** The last read discussion shown again when the names split its bots otherwise than shown; nothing read. */
    private suspend fun resplitShown() {
        val last = read ?: return
        if (readBots - coverNames == splitBots) return
        try {
            show(last, readBots)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            setState { it.copy(commentsLoading = false, commentsError = AppError.from(e, "post.comments")) }
        }
    }

    /** The running moderation watch, else a new one ([moderationJob]). */
    private fun watchModeration(): Job = moderationJob?.takeIf { it.isActive } ?: scope.launch {
        val names = env.moderatedAuthors.names()
        if (names == coverNames) {
            // the comments' split stands; the opened post's cover follows every completed read (it may have come from
            // the names last read elsewhere, which this read has replaced)
            setState { it.copy(bodyCover = it.card?.let(::bodyCoverOf)) }
            return@launch
        }
        coverNames = names
        coverAgain { true }
        // the bots these names flag or delist move between the lists: split again from the read already made (a load
        // still reading the discussion uses the names itself)
        if (read == null || (commentsJob?.isActive == true && readLoad != loads) || readBots - names == splitBots) return@launch
        commentsJob?.cancel()
        commentsJob = scope.launch { resplitShown() }
    }.also { moderationJob = it }

    /**
     * [fetched] split again with [botNames] less the flagged ones ([coverNames]), rendered and shown. Its copy of the
     * post is shown unless the shown one is fresher: updated later, or as recent and read after it ([postReads]).
     */
    private suspend fun show(fetched: Discussion, botNames: Set<String>) {
        // a flagged account is never a bot (the bot list shows replies in full)
        val split = botNames - coverNames
        val d = if (split == botNames) fetched else Discussion.build(key, fetched.entries.values, fetched.sort, split, onTop = fetched.pending)
            .copy(sending = fetched.sending)
        discussion = d
        // the discussion carries a fresh copy of the post (votes, payout)
        d.root?.let { root ->
            val shown = current.post
            if (shown == null || root.updated > shown.updated || (root.updated == shown.updated && postReads == readAfterPostReads)) showPost(root)
        }
        localKeys = d.pending
        // the body comes first: comment bodies render only once it is ready (they are below it)
        bodyJob?.join()
        // votes made while the items render are applied again before the final list replaces the state
        val votesAtBuild = env.localVotes.state.value
        val nodes = flatten(d)
        // each reply on its own: one that cannot be made is left out, never the whole discussion
        suspend fun item(node: Triple<Post, Int, Boolean>): CommentItem? = orFallback(null, "post.comment") {
            val (post, level, hidden) = node
            CommentItem(post, level, hidden, post.key in localKeys, covered(card(post, withSummary = false), coverNames), env.renderBody(post), isSending = post.key in d.sending)
        }
        // every list is covered again as it is shown: mutes and names that landed while it rendered
        val bots = d.botThreads.mapNotNull { item(Triple(it.comment, 1, false)) }
        setState { it.copy(botComments = notDeleted(coveredNow(bots))) }
        // A long discussion shows its first screens at once and the rest when rendered. Only on a
        // first load: a reload keeps the list the reader may be scrolled into until the new one is complete.
        if (current.comments.isEmpty() && nodes.size > FIRST_COMMENTS) {
            val first = nodes.subList(0, FIRST_COMMENTS).mapNotNull { item(it) }
            setState { it.copy(comments = notDeleted(coveredNow(first))) }
            val rest = nodes.subList(FIRST_COMMENTS, nodes.size).mapNotNull { item(it) }
            setState { it.copy(comments = notDeleted(coveredNow(withVotesSince(first + rest, votesAtBuild))), commentsLoading = false) }
        } else {
            val items = nodes.mapNotNull { item(it) }
            setState { it.copy(comments = notDeleted(coveredNow(withVotesSince(items, votesAtBuild))), commentsLoading = false) }
        }
        // the split shown (a show cancelled before this never counts as shown)
        splitBots = split
        env.localVotes.retireConfirmed(nodes.map { it.first }, env.session.current.username)
        if (d.sending.isNotEmpty()) watchSending(d.sending)
    }

    private var sendingJob: Job? = null

    /**
     * Live test: a reply said "sending to the chain" for over 75 s after it landed, until hivemind returned it. The
     * chain itself (`database_api.find_comments`, [com.ecency.core.api.HiveApi.content]) is asked every
     * [SENDING_CHECK_MILLIS] for the replies still sending; one it holds shows as posted at once, and its local copy
     * stays on top until the discussion has it. Asked [SENDING_CHECKS] times at most after the last reply that started
     * sending (a transaction expires after 60 s): a reply sent while another one is watched gets its own time.
     */
    private fun watchSending(sending: Set<PostKey>) {
        if (!watchedSending.containsAll(sending) || sendingJob?.isActive != true) sendingChecksLeft = SENDING_CHECKS
        watchedSending = watchedSending + sending
        if (sendingJob?.isActive == true) return
        sendingJob = scope.launch {
            while (sendingChecksLeft > 0) {
                sendingChecksLeft--
                kotlinx.coroutines.delay(SENDING_CHECK_MILLIS)
                val sending = current.comments.filter { it.isSending }.map { it.key }
                if (sending.isEmpty()) return@launch
                val landed = sending.filter { k ->
                    try {
                        env.api.hive.content(k.author, k.permlink) != null
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        ErrorReports.quiet(e, "post.replyOnChain")
                        false
                    }
                }
                if (landed.isNotEmpty()) {
                    landed.forEach { env.api.posts.confirmLocalComment(it) }
                    // the discussion from the cache with the local copies again, now posted; a read already running
                    // (a pull to refresh) is never cancelled for it: it shows the confirmed copies itself, and a copy
                    // it missed is found again on the next check
                    if (commentsJob?.isActive != true) loadComments(refresh = false)
                }
            }
        }
    }

    /** Replies [watchSending] has seen sending, and the checks left before it stops. */
    private var watchedSending: Set<PostKey> = emptySet()
    private var sendingChecksLeft = 0

    private fun flatten(d: Discussion): List<Triple<Post, Int, Boolean>> = d.threads.flatMap { thread ->
        listOf(Triple(thread.comment, 1, false)) + thread.replies.map { Triple(it.comment, it.level, it.hasHiddenReplies) }
    }

    private fun card(post: Post, withSummary: Boolean): PostCard {
        val user = env.session.current.username
        val local = env.localVotes.get(post.key)
        return Cards.of(post, if (withSummary) env.renderer else NoSummary, user, local, env.proxyBase)
    }

    /** The moderation names the shown comments were covered with ([covered]). */
    private var coverNames: Set<String> = emptySet()

    /** The shown comments by [authors] covered again from their posts (the reader's mutes changed); no read. */
    private fun coverAgain(authors: (String) -> Boolean) {
        setState {
            it.copy(
                comments = coveredNow(it.comments, authors), botComments = coveredNow(it.botComments, authors),
                bodyCover = it.card?.let(::bodyCoverOf),
            )
        }
    }

    /**
     * [PostState.bodyCover]: the post or comment opened itself, by a flagged account or one the reader muted, waits
     * behind the hint as its replies do; it is often reached from a reply notification, not chosen (web #2255 covers
     * only the discussion's items). The names last read anywhere decide (the newest; a failed read keeps the earlier ones). A post
     * only the moderation rules mute keeps the screen it had; one of a flagged or muted author is covered also when the
     * rules mute it too (downvoted or low-trust lures are the likely ones).
     */
    private fun bodyCoverOf(card: PostCard): PostCard? = when {
        card.author == env.session.current.username -> null
        card.author in env.moderatedAuthors.last -> card.copy(isMuted = true, mutedText = L.native.reading.flaggedAccountWarning)
        // the reader's own mute names its cause even where the moderation rules mute the post too
        card.author in env.mutedAuthors -> card.copy(isMuted = true, mutedText = UiCopy.MUTED)
        else -> null
    }

    /** [items] by [authors] covered from their posts with the mutes and [coverNames] now; unchanged rows keep their instances. */
    private fun coveredNow(items: List<CommentItem>, authors: (String) -> Boolean = { true }): List<CommentItem> = items.map { item ->
        if (!authors(item.post.author)) return@map item
        val card = covered(card(item.post, withSummary = false), coverNames)
        if (card == item.card) item else item.copy(card = card)
    }

    /**
     * A comment's [card] covered behind the muted hint until revealed: by an account on a moderation list ([moderated],
     * web #2255's warning; never the reader's own), or by an author the reader muted (RN CommentView hideContent). A
     * comment the moderation rules mute already comes covered from [Cards.of], with its reason.
     */
    private fun covered(card: PostCard, moderated: Set<String>): PostCard = when {
        card.author in moderated && card.author != env.session.current.username ->
            card.copy(isMuted = true, mutedText = L.native.reading.flaggedAccountWarning)
        !card.isMuted && card.author in env.mutedAuthors -> card.copy(isMuted = true, mutedText = UiCopy.MUTED)
        else -> card
    }

    /** [items] with the local votes that changed after [since] applied; the other rows keep their instances. */
    private fun withVotesSince(items: List<CommentItem>, since: Map<PostKey, LocalVote>): List<CommentItem> {
        val local = env.localVotes.state.value
        val changed = Cards.changedKeys(since, local)
        if (changed.isEmpty()) return items
        val user = env.session.current.username
        return Cards.replaceChanged(items, changed, { it.key }) { it.copy(card = Cards.withVote(it.card, it.post, user, local[it.key])) }
    }

    /** Re-applies votes to the post and the comments in [changed] only; other rows keep their instances. */
    private fun applyVotes(changed: Set<PostKey>) {
        val user = env.session.current.username
        val local = env.localVotes.state.value
        setState { s ->
            val card = s.card?.let { c -> s.post?.takeIf { it.key in changed }?.let { Cards.withVote(c, it, user, local[it.key]) } ?: c }
            val comments = Cards.replaceChanged(s.comments, changed, { it.key }) {
                it.copy(card = Cards.withVote(it.card, it.post, user, local[it.key]))
            }
            if (card == s.card && comments === s.comments) s else s.copy(card = card, comments = comments)
        }
    }

    companion object {
        /** The longest the comments wait for the moderation lists; then they show with the last names known. */
        const val MODERATION_WAIT_MILLIS = 5_000L

        /** RN src/constants/waves.ts hosts: their entries are waves, shown without a parent box. */
        private val WAVES_HOSTS: Set<String> = com.ecency.core.api.waves.Waves.CONTAINER_HOSTS.toSet()

        /** Comments rendered and shown before the rest of a long discussion (about two screens). */
        private const val FIRST_COMMENTS = 12

        /** Between chain checks of a reply still sending (a block is 3 s). */
        private const val SENDING_CHECK_MILLIS = 3_000L

        /** Chain checks of a reply still sending: 75 s, past the 60 s a transaction can still land in. */
        private const val SENDING_CHECKS = 25
    }

    /** Post headers need no summary or card image; skip that work. */
    private object NoSummary : PostBodyRenderer {
        override fun blocks(post: Post): List<Block> = emptyList()
        override fun summary(post: Post): String = ""
        override fun cardImage(post: Post): String? = null
    }
}
