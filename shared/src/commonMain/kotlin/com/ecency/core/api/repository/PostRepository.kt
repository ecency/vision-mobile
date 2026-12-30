package com.ecency.core.api.repository

import com.ecency.core.api.EcencyException
import com.ecency.core.api.HiveApi
import com.ecency.core.api.guarded
import com.ecency.core.api.model.Post
import com.ecency.core.api.model.PostKey
import com.ecency.core.api.rpc.HiveApiException
import com.ecency.core.api.rpc.HiveRpcClient
import com.ecency.core.api.rpc.RpcErrorException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.concurrent.Volatile
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/** Comment orders offered by the app's comment filter ("top", "reputation", "votes", "time"). */
enum class CommentSort { TRENDING, REPUTATION, VOTES, AGE }

/** One comment in a flattened reply thread. [level] 1 is a direct reply to the post. */
data class CommentNode(
    val comment: Post,
    val level: Int,
    /** Replies exist below this node but were cut at [Discussion.MAX_THREAD_LEVEL]: show "more replies". */
    val hasHiddenReplies: Boolean,
)

/** A top-level comment and its replies, flattened depth-first (levels 2..MAX_THREAD_LEVEL). */
data class CommentThread(val comment: Post, val replies: List<CommentNode>)

/**
 * A post's comment section, shaped like the app's useDiscussionQuery + sortComments:
 * top-level comments sorted by [sort] (pinned reply first), each with its replies in the
 * bridge's order down to [MAX_THREAD_LEVEL]. Comments by [botAuthors] go to [botThreads].
 */
data class Discussion(
    val root: Post?,
    val threads: List<CommentThread>,
    val botThreads: List<CommentThread>,
    /** Every entry the bridge returned (root included), by key. */
    val entries: Map<PostKey, Post>,
    val sort: CommentSort,
    /** Local comments not yet returned by the bridge (shown on top). */
    val pending: Set<PostKey> = emptySet(),
    /** Those of [pending] not seen on chain yet ([PostRepository.confirmLocalComment]): still "sending to the chain". */
    val sending: Set<PostKey> = emptySet(),
) {
    /** The thread under any comment, for "more replies" navigation (that comment becomes level 1). */
    fun threadFrom(key: PostKey): CommentThread? {
        val comment = entries[key] ?: return null
        return CommentThread(comment, flatten(entries, comment.replies, 2))
    }

    companion object {
        /** The app's MAX_THREAD_LEVEL. */
        const val MAX_THREAD_LEVEL = 3

        fun build(
            rootKey: PostKey,
            entries: Collection<Post>,
            sort: CommentSort = CommentSort.TRENDING,
            botAuthors: Set<String> = emptySet(),
            /** Just-posted local comments: shown first, like the app's renderOnTop. */
            onTop: Set<PostKey> = emptySet(),
        ): Discussion {
            val byKey = LinkedHashMap<PostKey, Post>()
            entries.forEach { byKey[it.key] = it }
            val root = byKey[rootKey]
            val topLevel = byKey.values.filter {
                it.parentAuthor == rootKey.author && it.parentPermlink == rootKey.permlink
            }
            val ordered = sortComments(topLevel, sort, root?.metadata?.pinnedReply, onTop)
            val threads = ordered.map { CommentThread(it, flatten(byKey, it.replies, 2)) }
            val (bots, users) = threads.partition { it.comment.author in botAuthors }
            return Discussion(root, users, bots, byKey, sort, onTop.filterTo(HashSet()) { it in byKey })
        }

        private fun flatten(byKey: Map<PostKey, Post>, keys: List<PostKey>, level: Int): List<CommentNode> {
            if (level > MAX_THREAD_LEVEL) return emptyList()
            val out = mutableListOf<CommentNode>()
            for (key in keys.distinct()) {
                val comment = byKey[key] ?: continue
                val cut = level == MAX_THREAD_LEVEL && (comment.replies.isNotEmpty() || comment.children > 0)
                out += CommentNode(comment, level, hasHiddenReplies = cut)
                out += flatten(byKey, comment.replies, level + 1)
            }
            return out
        }

        /**
         * The app's comparators, made consistent: the JS versions answer "a after b" for two
         * downvoted comments both ways, which JS tolerates but a JVM sort may reject. Here
         * downvoted comments go last and keep their relative order. The base order before the
         * chosen sort is the SDK's "created" order, as the app requests it.
         */
        fun sortComments(
            comments: List<Post>,
            sort: CommentSort,
            pinnedReply: PostKey?,
            onTop: Set<PostKey> = emptySet(),
        ): List<Post> {
            val negativeLast = compareBy<Post> { it.isDownvoted }
            val base = comments.sortedWith(negativeLast.thenByDescending { it.created })
            val sorted = when (sort) {
                CommentSort.TRENDING -> base.sortedWith(negativeLast.thenByDescending { it.totalPayout })
                CommentSort.REPUTATION -> base.sortedByDescending { it.authorReputation }
                // the vote count; a voter list may be cut at 1000 and v2 entries carry none
                CommentSort.VOTES -> base.sortedByDescending { it.stats.totalVotes }
                CommentSort.AGE -> base
            }
            // renderOnTop beats the sort; the pinned reply is then moved in front of everything.
            val (top, rest) = sorted.partition { it.key in onTop }
            val withTop = top + rest
            val pinnedIndex = withTop.indexOfFirst { it.key == pinnedReply }
            if (pinnedIndex <= 0) return withTop
            return listOf(withTop[pinnedIndex]) + withTop.filterIndexed { i, _ -> i != pinnedIndex }
        }
    }
}

/**
 * Single posts and discussions with a small in-memory cache (entries expire after [ttlMillis]).
 *
 * Comments the user just broadcast can be added with [addLocalComment]: they are shown at the
 * top of the discussion (the app's renderOnTop) until the bridge returns them (hivemind indexes
 * a few seconds behind the chain), and are dropped after [localCommentTtlMillis] if it never
 * does (the broadcast most likely did not land).
 *
 * New posts work the same way ([addLocalPost]): one just published leads its author's own blog and posts lists
 * ([localPosts]) and stands in for `bridge.get_post` until hivemind has it, for the same time at most.
 */
@OptIn(ExperimentalTime::class)
class PostRepository(
    private val api: HiveApi,
    ttlMillis: Long = 60_000,
    maxPosts: Int = 500,
    maxDiscussions: Int = 20,
    /** The SDK's CONFIG.defaultObserver, used for discussions when nobody is logged in. */
    private val defaultObserver: String = "ecency",
    private val localCommentTtlMillis: Long = 5 * 60_000,
    private val nowMillis: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    private data class CacheKey(val key: PostKey, val observer: String)

    private class LocalComment(val post: Post, val addedAt: Long, val onChain: Boolean = false)

    private val posts = MemoryCache<CacheKey, Post>(maxPosts, ttlMillis, nowMillis)
    private val discussions = MemoryCache<CacheKey, List<Post>>(maxDiscussions, ttlMillis, nowMillis)
    private val localMutex = Mutex()
    private val local = mutableMapOf<PostKey, List<LocalComment>>()

    /** Just-published posts by author, newest first. */
    private val localPosts = mutableMapOf<String, List<LocalComment>>()

    /**
     * Posts and comments deleted from this device ([forgetLocal]), with when: hivemind lists them a while longer.
     * Replaced whole under [localMutex], so lists read it from any thread ([deletedRecently]).
     */
    @Volatile
    private var deletedHere: Map<PostKey, Long> = emptyMap()

    /**
     * [post] as an edit from this device left it, the [Post.updated] the chain gave it [before], and the texts the edits
     * made here took out of it ([replaced]).
     */
    private class Edit(val post: Post, val before: String, val replaced: Set<Text>, val editedAt: Long)

    private data class Text(val title: String, val body: String)

    private fun textOf(post: Post) = Text(post.title, post.body.trim())

    /**
     * Posts and comments edited here ([edited]), for the local copies' time. Replaced whole under [localMutex], so any
     * thread reads it ([withEdit]).
     */
    @Volatile
    private var edits: Map<PostKey, Edit> = emptyMap()

    /** What was deleted from this device in the local copies' time ([localCommentTtlMillis]): lists leave it out. */
    fun deletedRecently(): Set<PostKey> {
        val now = nowMillis()
        return deletedHere.filterValues { now - it <= localCommentTtlMillis }.keys
    }

    /** `bridge.get_post`, served from cache unless [refresh]. Null when the post does not exist. */
    @Throws(EcencyException::class, CancellationException::class)
    suspend fun getPost(author: String, permlink: String, observer: String? = null, refresh: Boolean = false): Post? =
        read(author, permlink, observer, refresh, verify = false)

    /**
     * [getPost] for the post screen: a "not found" is double-checked on other nodes first ([HiveApi.postVerified],
     * #3712). When that check reaches no node, a post published here a moment ago still shows its local copy.
     */
    @Throws(EcencyException::class, CancellationException::class)
    suspend fun getPostVerified(author: String, permlink: String, observer: String? = null, refresh: Boolean = false): Post? =
        read(author, permlink, observer, refresh, verify = true)

    private suspend fun read(author: String, permlink: String, observer: String?, refresh: Boolean, verify: Boolean): Post? = guarded {
        val key = PostKey(author, permlink)
        // deleted here a moment ago: hivemind may still answer with it, and its screen would offer the delete again
        if (key in deletedRecently()) return@guarded null
        val cacheKey = CacheKey(key, observer.orEmpty())
        // a delete may land while the cache is read
        if (!refresh) posts.get(cacheKey)?.let { return@guarded if (key in deletedRecently()) null else withEdit(api.shown(it)) }
        // hivemind lags a post published here a moment ago: its local copy stands in meanwhile
        val post = if (!verify) api.post(author, permlink, observer) else try {
            api.postVerified(author, permlink, observer)
        } catch (e: HiveApiException) {
            // no node could be asked; a request a node refused stays an error. The copy is shown, never kept as the post
            if (e is RpcErrorException && !HiveRpcClient.isNodeLevelError(e.code, e.rpcMessage)) throw e
            return@guarded localPost(key) ?: throw e
        }
        if (post == null) return@guarded localPost(key)
        // deleted while this read was out: its answer is from before the delete
        if (key in deletedRecently()) return@guarded null
        posts.put(cacheKey, post)
        withEdit(post)
    }

    /** `bridge.get_discussion`, shaped for display. An unknown post gives an empty discussion. */
    @Throws(EcencyException::class, CancellationException::class)
    suspend fun getDiscussion(
        author: String,
        permlink: String,
        observer: String? = null,
        sort: CommentSort = CommentSort.TRENDING,
        botAuthors: Set<String> = emptySet(),
        refresh: Boolean = false,
    ): Discussion = guarded {
        val rootKey = PostKey(author, permlink)
        val resolvedObserver = observer?.takeIf { it.isNotBlank() } ?: defaultObserver
        val cacheKey = CacheKey(rootKey, resolvedObserver)
        val fetched = (if (refresh) null else discussions.get(cacheKey)?.map(api::shown))
            ?: (api.discussion(author, permlink, resolvedObserver) ?: emptyList()).also { discussions.put(cacheKey, it) }
        val (entries, pendingKeys, sendingKeys) = mergeLocal(rootKey, fetched)
        Discussion.build(rootKey, entries, sort, botAuthors, onTop = pendingKeys).let { d -> d.copy(sending = sendingKeys.filterTo(HashSet()) { it in d.pending }) }
    }

    /** Shows a just-broadcast comment under [root] (at the top) until the bridge returns it. */
    @Throws(EcencyException::class, CancellationException::class)
    suspend fun addLocalComment(root: PostKey, comment: Post): Unit = guarded {
        localMutex.withLock {
            local[root] = local[root].orEmpty().filter { it.post.key != comment.key } + LocalComment(comment, nowMillis())
        }
    }

    /**
     * The chain holds the local comment [key] (its broadcast landed): it shows as posted ([Discussion.sending] leaves
     * it) and stays on top until the bridge returns it.
     */
    @Throws(EcencyException::class, CancellationException::class)
    suspend fun confirmLocalComment(key: PostKey): Unit = guarded {
        localMutex.withLock {
            local.keys.toList().forEach { root ->
                local[root] = local[root].orEmpty().map { if (it.post.key == key && !it.onChain) LocalComment(it.post, it.addedAt, onChain = true) else it }
            }
        }
    }

    /**
     * Shows a just-published post of [post]'s author on top of the author's own blog and posts lists ([localPosts])
     * until hivemind lists it. Publishing it again (an update of the same permlink) replaces the copy.
     */
    @Throws(EcencyException::class, CancellationException::class)
    suspend fun addLocalPost(post: Post): Unit = guarded {
        localMutex.withLock {
            localPosts[post.author] = listOf(LocalComment(post, nowMillis())) + localPosts[post.author].orEmpty().filter { it.post.key != post.key }
        }
    }

    /**
     * [author]'s local posts still waiting for hivemind, newest first, without those in [listed] (what hivemind just
     * answered to this caller). Only age ([localCommentTtlMillis]) and a delete ([forgetLocal]) forget a copy: the
     * author's blog and posts lists are read apart, and one answer holding the post says nothing of the other's.
     */
    @Throws(EcencyException::class, CancellationException::class)
    suspend fun localPosts(author: String, listed: Collection<PostKey>): List<Post> = guarded {
        localMutex.withLock {
            val now = nowMillis()
            val fresh = localPosts[author].orEmpty().filter { now - it.addedAt <= localCommentTtlMillis }
            if (fresh.isEmpty()) localPosts.remove(author) else localPosts[author] = fresh
            fresh.filter { it.post.key !in listed }.map { it.post }
        }
    }

    /** An edit of a local post ([addLocalPost]) from this device: the copy shows the edit. Nothing when there is none. */
    @Throws(EcencyException::class, CancellationException::class)
    suspend fun updateLocalPost(post: Post): Unit = guarded {
        localMutex.withLock {
            localPosts[post.author] = localPosts[post.author]?.map { if (it.post.key == post.key) LocalComment(post, it.addedAt) else it } ?: return@withLock
        }
    }

    /**
     * [was] became [post] with an edit from this device (RN postCachePrimer): the post, wherever it is read, and the
     * discussions show the edit while hivemind answers with a version from before it ([withEdit]).
     */
    @Throws(EcencyException::class, CancellationException::class)
    suspend fun edited(post: Post, was: Post): Unit = guarded {
        localMutex.withLock {
            val recent = edits.filterValues { nowMillis() - it.editedAt <= localCommentTtlMillis }
            // the edit of an edit hivemind may not have either: what the chain called it before the first one still counts
            val earlier = recent[post.key]?.takeIf { it.post.updated == was.updated }
            val replaced = earlier?.replaced.orEmpty() + textOf(was) - textOf(post)
            edits = recent + (post.key to Edit(post, earlier?.before ?: was.updated, replaced, nowMillis()))
        }
    }

    /**
     * [post] as the edit made here left it, while the answer it comes from does not have that edit (SDK withRecentChanges):
     * it is no newer than the version edited, or it shows a text an edit here replaced (this device's own clock stamped
     * the version when it was a local copy). Votes and counts stay the answer's.
     */
    fun withEdit(post: Post): Post {
        val edit = edits[post.key] ?: return post
        if (post.isTakenDown || nowMillis() - edit.editedAt > localCommentTtlMillis) return post
        if (post.updated > edit.before && textOf(post) !in edit.replaced) return post
        return post.copy(title = edit.post.title, body = edit.post.body, metadata = edit.post.metadata, updated = edit.post.updated)
    }

    /** [post] is this device's copy of an edit ([withEdit]), stamped with its own clock. */
    internal fun isEditedCopy(post: Post): Boolean = edits[post.key]?.post?.updated == post.updated

    /**
     * [key] was deleted from this device: its local copies (a post or a comment) are dropped, and discussions leave it
     * out for the local copies' time ([localCommentTtlMillis]), while a cached discussion or hivemind still holds it.
     */
    @Throws(EcencyException::class, CancellationException::class)
    suspend fun forgetLocal(key: PostKey): Unit = guarded {
        localMutex.withLock {
            localPosts[key.author]?.let { list -> localPosts[key.author] = list.filter { it.post.key != key } }
            local.keys.toList().forEach { root -> local[root] = local[root].orEmpty().filter { it.post.key != key } }
            deletedHere = deletedHere + (key to nowMillis())
        }
        posts.removeIf { k, _ -> k.key == key }
    }

    /**
     * [key] was published here again with the very copy that was deleted (a wave's permlink is a hash of its text):
     * the node's copy is that one, so it shows again. Posts never come back under a deleted permlink (the editor counts
     * it as taken), and a reply's permlink carries its time.
     */
    @Throws(EcencyException::class, CancellationException::class)
    suspend fun published(key: PostKey): Unit = guarded {
        localMutex.withLock { deletedHere = deletedHere - key }
    }

    /** This device's copy of a just-published post ([addLocalPost]), while it stands in for hivemind. */
    internal suspend fun localPost(key: PostKey): Post? = localMutex.withLock {
        val now = nowMillis()
        localPosts[key.author]?.firstOrNull { it.post.key == key && now - it.addedAt <= localCommentTtlMillis }?.post
    }

    /**
     * Forgets cached copies of [key] (e.g. after voting on it): the post itself and every cached
     * discussion that contains it, so a voted comment refreshes in its thread too.
     */
    @Throws(EcencyException::class, CancellationException::class)
    suspend fun invalidate(key: PostKey): Unit = guarded {
        posts.removeIf { k, _ -> k.key == key }
        discussions.removeIf { k, entries -> k.key == key || entries.any { it.key == key } }
    }

    /** Drops every cached post, discussion, local comment and local post (they carry per-account vote state). */
    @Throws(EcencyException::class, CancellationException::class)
    suspend fun clearUserData(): Unit = guarded {
        posts.clear()
        discussions.clear()
        localMutex.withLock {
            local.clear()
            localPosts.clear()
            edits = emptyMap()
        }
    }

    internal suspend fun remember(fetched: List<Post>, observer: String?) {
        fetched.forEach { posts.put(CacheKey(it.key, observer.orEmpty()), it) }
    }

    /**
     * [all] without what was deleted here lately (hivemind and the discussion cache still hold it; its key may stay in a
     * parent's replies, a thread skips a reply it has no entry for), plus still-pending local comments (a delete drops
     * those); one lock, so a delete never lands between the two. Also the keys of the pending ones and of those not
     * on chain yet.
     */
    private suspend fun mergeLocal(root: PostKey, all: List<Post>): Triple<List<Post>, Set<PostKey>, Set<PostKey>> {
        val (fetched, kept) = localMutex.withLock {
            val now = nowMillis()
            val gone = deletedRecently()
            // expired keys go here; reads elsewhere only filter
            if (gone.size != deletedHere.size) deletedHere = deletedHere.filterKeys { it in gone }
            val fetched = (if (gone.isEmpty()) all else all.filter { it.key !in gone }).let { if (edits.isEmpty()) it else it.map(::withEdit) }
            val fetchedKeys = fetched.mapTo(HashSet()) { it.key }
            val kept = local[root].orEmpty().filter { it.post.key !in fetchedKeys && now - it.addedAt <= localCommentTtlMillis }
            if (kept.isEmpty()) local.remove(root) else local[root] = kept
            fetched to kept.map { LocalComment(withEdit(it.post), it.addedAt, it.onChain) }
        }
        val stillPending = kept.map { it.post }
        val sending = kept.filter { !it.onChain }.mapTo(HashSet()) { it.post.key }
        if (stillPending.isEmpty()) return Triple(fetched, emptySet(), emptySet())
        // Attach each pending comment to its parent's reply list so it shows in the right thread.
        val byKey = LinkedHashMap<PostKey, Post>()
        fetched.forEach { byKey[it.key] = it }
        stillPending.forEach { comment ->
            byKey[comment.key] = comment
            val parentKey = PostKey(comment.parentAuthor ?: return@forEach, comment.parentPermlink ?: return@forEach)
            val parent = byKey[parentKey] ?: return@forEach
            if (comment.key !in parent.replies) {
                byKey[parentKey] = parent.copy(replies = parent.replies + comment.key, children = parent.children + 1)
            }
        }
        return Triple(byKey.values.toList(), stillPending.mapTo(HashSet()) { it.key }, sending)
    }
}
