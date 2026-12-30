package com.ecency.core.api

import com.ecency.core.api.ecency.Takedowns
import com.ecency.core.api.model.Account
import com.ecency.core.api.model.FollowCount
import com.ecency.core.api.model.RcAccount
import com.ecency.core.api.model.Relationship
import com.ecency.core.api.model.int
import com.ecency.core.api.model.Post
import com.ecency.core.api.model.Profile
import com.ecency.core.api.model.arr
import com.ecency.core.api.model.obj
import com.ecency.core.api.model.long
import com.ecency.core.api.model.str
import com.ecency.core.api.rpc.AllNodesFailedException
import com.ecency.core.api.rpc.HiveApiException
import com.ecency.core.api.rpc.HiveRpcClient
import com.ecency.core.api.rpc.NodeFailureException
import com.ecency.core.api.rpc.RpcErrorException
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import com.ecency.core.api.json.SafeJson
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** `bridge.get_ranked_posts` sorts. */
enum class RankedSort(val apiValue: String) {
    TRENDING("trending"),
    HOT("hot"),
    CREATED("created"),
    PAYOUT("payout"),
    PAYOUT_COMMENTS("payout_comments"),
    MUTED("muted"),
}

/** `bridge.get_account_posts` sorts. FEED is the app's "friends" feed. */
enum class AccountPostsSort(val apiValue: String) {
    BLOG("blog"),
    FEED("feed"),
    POSTS("posts"),
    COMMENTS("comments"),
    REPLIES("replies"),
    PAYOUT("payout"),
}

/** Where a page starts: the last entry of the previous page (the bridge excludes it). */
data class PageCursor(val author: String, val permlink: String)

/** What a transaction's TaPoS fields and the broadcast need from the chain head. */
data class ChainHead(
    val headBlockNumber: Long,
    val headBlockId: String,
    /** UTC "YYYY-MM-DDTHH:MM:SS". */
    val time: String,
)

/**
 * Typed wrappers over the Hive RPC methods the app reads, with the same parameters
 * @ecency/sdk sends. Null or absent optional parameters are left out of the request, as
 * JSON.stringify drops `undefined` in the app (an empty observer string would hide the
 * viewer's own votes).
 */
class HiveApi(val client: HiveRpcClient) {
    /**
     * What is taken down, set by the app: every post read here is shown as its rules say, and its tags' and accounts'
     * lists are empty without a request. Not [content], the chain's own state behind a publish.
     */
    internal var takedowns: Takedowns? = null

    /** [post] by the rules of now, also one read before ([com.ecency.core.api.repository.PostRepository] keeps some). */
    internal fun shown(post: Post): Post = takedowns?.shown(post) ?: post

    @Throws(EcencyException::class, CancellationException::class)
    suspend fun rankedPosts(
        sort: RankedSort,
        tag: String = "",
        cursor: PageCursor? = null,
        limit: Int = 20,
        observer: String? = null,
    ): List<Post> = if (takedowns?.hidesTag(tag) == true) emptyList() else posts(
        bridgeV2(
            "get_ranked_posts",
            buildJsonObject {
                put("sort", sort.apiValue)
                cursor?.let {
                    put("start_author", it.author)
                    put("start_permlink", it.permlink)
                }
                put("limit", limit)
                put("tag", tag)
                observer?.takeIf { it.isNotBlank() }?.let { put("observer", it) }
            },
        ),
        observer,
    )

    @Throws(EcencyException::class, CancellationException::class)
    suspend fun accountPosts(
        account: String,
        sort: AccountPostsSort,
        cursor: PageCursor? = null,
        limit: Int = 20,
        observer: String? = null,
    ): List<Post> = if (takedowns?.hidesAccount(account) == true) emptyList() else posts(
        bridgeV2(
            "get_account_posts",
            buildJsonObject {
                put("sort", sort.apiValue)
                put("account", account)
                cursor?.let {
                    put("start_author", it.author)
                    put("start_permlink", it.permlink)
                }
                put("limit", limit)
                observer?.takeIf { it.isNotBlank() }?.let { put("observer", it) }
            },
        ),
        observer,
    )

    /** `bridge.get_post_v2` (or `bridge.get_post` on a node without it). Null when the post does not exist. */
    @Throws(EcencyException::class, CancellationException::class)
    suspend fun post(author: String, permlink: String, observer: String? = null): Post? = notFoundAsNull {
        readPost(bridgeV2("get_post", postParams(author, permlink, observer)), observer?.takeIf { it.isNotBlank() }.orEmpty())
    }

    /**
     * [post] for the post screen: a node that has not the post (null, or hivemind's "does not exist") may only lag
     * behind the chain, so other nodes are asked before it is "not found" (SDK 2.9.0 getPostQueryOptions +
     * verifyPostOnAlternateNode, #3712). Only the post screen double-checks, as in the SDK: feeds, link cards and the
     * editor take the one answer. The SDK double-checks a null only; hivemind answers a post it lacks with the
     * assert, so here that is checked too.
     */
    @Throws(EcencyException::class, CancellationException::class)
    suspend fun postVerified(author: String, permlink: String, observer: String? = null): Post? {
        val viewer = observer?.takeIf { it.isNotBlank() }.orEmpty()
        val params = postParams(author, permlink, observer)
        val answeredBy = try {
            val first = client.callWithFallback("bridge.get_post_v2", params, "bridge.get_post")
            readPost(first.result, viewer)?.let { return it }
            first.node
        } catch (e: RpcErrorException) {
            if (!isNotFound(e)) throw e
            e.node
        }
        return postOnOtherNodes(author, permlink, params, answeredBy, viewer)
    }

    private fun postParams(author: String, permlink: String, observer: String?) = buildJsonObject {
        put("author", author)
        put("permlink", permlink)
        observer?.takeIf { it.isNotBlank() }?.let { put("observer", it) }
    }

    /**
     * SDK verifyPostOnAlternateNode: other nodes than [primary] in turn for v1 `bridge.get_post`, which every node
     * serves. The post when one has it. Null when another node answered without it (null, another post, or "does not
     * exist" from a node that is not broken), or when the pool has no other node. When no other node answered (each
     * failed, said something else, or was cooling), the read failed: a lookup that never got an answer is not "not found". Unlike the SDK (every
     * node, at random), only nodes healthy for the bridge when their turn comes are asked, healthiest first, at most
     * [VERIFY_NODES], so a missing post costs a bounded wait; what they answer counts for their health.
     */
    private suspend fun postOnOtherNodes(author: String, permlink: String, params: JsonElement, primary: String, viewer: String): Post? {
        if (client.nodes.none { it != primary }) return null
        var asked = 0
        var answered = false
        val failures = mutableListOf<HiveApiException>()
        for (node in client.health.orderedNodes(client.nodes, "bridge", probe = false)) {
            if (asked == VERIFY_NODES) break
            if (node == primary || !client.health.isNodeHealthy(node, "bridge")) continue
            asked++
            try {
                val post = readPost(client.askCounted(node, "bridge.get_post", params), viewer)
                if (post != null && post.author == author && post.permlink == permlink) return post
                answered = true
            } catch (e: RpcErrorException) {
                if (isNotFound(e)) answered = true else failures += e
            } catch (e: HiveApiException) {
                failures += e
            }
        }
        if (answered) return null
        // a check that got no answer, whatever each node failed with: the post screen's failed read (or local copy)
        throw AllNodesFailedException("bridge.get_post", failures)
    }

    /** `bridge.get_discussion_v2` (or v1): the root and every reply below it, keyed "author/permlink". */
    @Throws(EcencyException::class, CancellationException::class)
    suspend fun discussion(author: String, permlink: String, observer: String): List<Post>? = notFoundAsNull {
        val result = bridgeV2(
            "get_discussion",
            buildJsonObject {
                put("author", author)
                put("permlink", permlink)
                put("observer", observer)
            },
        )
        withContext(client.parseOn) {
            when (result) {
                is JsonObject -> result.values.mapNotNull { Post.fromJson(it, observer)?.let(::shown) }
                is JsonArray -> result.mapNotNull { Post.fromJson(it, observer)?.let(::shown) }
                else -> emptyList()
            }
        }
    }

    /** `bridge.get_profile`. Null when the account does not exist. */
    @Throws(EcencyException::class, CancellationException::class)
    suspend fun profile(account: String, observer: String? = null): Profile? = notFoundAsNull {
        Profile.fromJson(
            client.call(
                "bridge.get_profile",
                buildJsonObject {
                    put("account", account)
                    observer?.takeIf { it.isNotBlank() }?.let { put("observer", it) }
                },
            ),
        )
    }

    /** `condenser_api.get_accounts`. Unknown names are simply absent from the result. */
    @Throws(EcencyException::class, CancellationException::class)
    suspend fun accounts(names: List<String>): List<Account> {
        if (names.isEmpty()) return emptyList()
        val result = client.call(
            "condenser_api.get_accounts",
            buildJsonArray { add(buildJsonArray { names.forEach { add(JsonPrimitive(it)) } }) },
            validate = HiveRpcClient.IS_ARRAY,
        )
        return result.arr().orEmpty().mapNotNull(Account::fromJson)
    }

    /** `bridge.get_profiles`: profile headers for several accounts (no observer, as the SDK's friends list). */
    @Throws(EcencyException::class, CancellationException::class)
    suspend fun profiles(names: List<String>): List<Profile> {
        if (names.isEmpty()) return emptyList()
        val result = client.call(
            "bridge.get_profiles",
            buildJsonObject { put("accounts", buildJsonArray { names.forEach { add(JsonPrimitive(it)) } }) },
        )
        return result.arr().orEmpty().mapNotNull(Profile::fromJson)
    }

    /** `bridge.get_relationship_between_accounts` [observer, target]. An answer that is no object says nothing: it is none. */
    @Throws(EcencyException::class, CancellationException::class)
    suspend fun relationship(observer: String, target: String): Relationship = Relationship.fromJson(
        client.call(
            "bridge.get_relationship_between_accounts",
            buildJsonArray {
                add(JsonPrimitive(observer))
                add(JsonPrimitive(target))
            },
            validate = { it is JsonObject },
        ),
    )

    /** `condenser_api.get_follow_count`. */
    @Throws(EcencyException::class, CancellationException::class)
    suspend fun followCount(account: String): FollowCount {
        val o = client.call("condenser_api.get_follow_count", buildJsonArray { add(JsonPrimitive(account)) }).obj()
            ?: throw NodeFailureException(client.currentNode, "malformed follow count")
        return FollowCount(o.int("follower_count") ?: 0, o.int("following_count") ?: 0)
    }

    /**
     * One page of `condenser_api.get_followers` (who follows [account]) or `get_following` (whom it follows),
     * "blog" follows only, as the SDK's friends list: account names in the node's order. The node starts AT
     * [start] (inclusive); null starts at the beginning.
     */
    @Throws(EcencyException::class, CancellationException::class)
    suspend fun follows(account: String, following: Boolean, start: String?, limit: Int = 100): List<String> {
        val result = client.call(
            if (following) "condenser_api.get_following" else "condenser_api.get_followers",
            buildJsonArray {
                add(JsonPrimitive(account))
                add(start?.takeIf { it.isNotEmpty() }?.let(::JsonPrimitive) ?: JsonNull)
                add(JsonPrimitive("blog"))
                add(JsonPrimitive(limit))
            },
        )
        return result.arr().orEmpty().mapNotNull { row -> row.obj()?.str(if (following) "following" else "follower") }
    }

    /**
     * `bridge.get_follow_list`: the accounts [observer] put on its [followType] list ("muted", "blacklisted", ...), as
     * the SDK's getModeratedAuthorsQueryOptions reads them. An answer that is not a list of named rows is a bad node
     * (the next node is asked), never a shorter or empty list (@ecency/sdk 2.11.0).
     */
    @Throws(EcencyException::class, CancellationException::class)
    suspend fun followList(observer: String, followType: String): List<String> {
        val result = client.call(
            "bridge.get_follow_list",
            buildJsonObject {
                put("observer", observer)
                put("follow_type", followType)
            },
            validate = { answer -> answer is JsonArray && answer.all { row -> followListName(row) != null } },
        )
        return (result as JsonArray).map { row -> followListName(row)!! }
    }

    /** A follow list row's `name` without the spaces around it: a string with something in it only (a number is a bad answer, not an account). */
    private fun followListName(row: JsonElement): String? =
        ((row as? kotlinx.serialization.json.JsonObject)?.get("name") as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }

    /** `rc_api.find_rc_accounts` for one account; null when the node has none. */
    @Throws(EcencyException::class, CancellationException::class)
    suspend fun rcAccount(account: String): RcAccount? {
        val result = client.call(
            "rc_api.find_rc_accounts",
            buildJsonObject { put("accounts", buildJsonArray { add(JsonPrimitive(account)) }) },
        ).obj()
        return result?.get("rc_accounts").arr()?.firstOrNull()?.let(RcAccount::fromJson)
    }

    /** `rc_api.find_rc_accounts` with the exact figures a delegation needs; null when the node has none. */
    @Throws(EcencyException::class, CancellationException::class)
    suspend fun rcDelegator(account: String): com.ecency.core.api.model.RcDelegator? {
        val result = client.call(
            "rc_api.find_rc_accounts",
            buildJsonObject { put("accounts", buildJsonArray { add(JsonPrimitive(account)) }) },
        ).obj()
        return result?.get("rc_accounts").arr()?.firstOrNull()?.let(com.ecency.core.api.model.RcDelegator::fromJson)
    }

    /** `rc_api.list_rc_direct_delegations`: the RC [from] delegates to [to] now, 0 when none. */
    @Throws(EcencyException::class, CancellationException::class)
    suspend fun rcDelegated(from: String, to: String): Long {
        val result = client.call(
            "rc_api.list_rc_direct_delegations",
            buildJsonObject {
                put("start", buildJsonArray { add(JsonPrimitive(from)); add(JsonPrimitive(to)) })
                put("limit", JsonPrimitive(1))
            },
        ).obj()
        // the list starts at (from, to): its first row is that pair's delegation, or the next pair when there is none
        val row = result?.get("rc_direct_delegations").arr()?.firstOrNull().obj() ?: return 0
        if (row.str("from") != from || row.str("to") != to) return 0
        return row.long("delegated_rc") ?: 0
    }

    /**
     * `database_api.find_comments`: the chain state the node holds, not hivemind's indexer (a node's API layer may
     * still answer a moment behind its head, so a post just broadcast can be missing for a short while); null when
     * there is no such post. A retry does not rely on this read alone: a pending publish that can still land
     * (`PendingPublish.canStillLand`) is re-sent as the same post, never published as free. The one "is this permlink on chain, and with which body" read behind every publish: the editor's
     * permlink check, its pending publish, the reply composer and a wave all ask here before anything is sent.
     *
     * Only an answer that lists the post's comments and does not hold it means "no post": an error is thrown, and an
     * answer without the list sends the read to the next node (thrown when no node lists them), so a permlink is never taken as free when the chain did not say so (publishing
     * on a taken permlink edits that post). `condenser_api.get_content` is served by hivemind now (it lags the chain
     * and answers a missing post with an assert), so it is not used here.
     */
    @Throws(EcencyException::class, CancellationException::class)
    suspend fun content(author: String, permlink: String): ChainContent? {
        val answer = client.call(
            "database_api.find_comments",
            buildJsonObject {
                put("comments", buildJsonArray { add(buildJsonArray { add(JsonPrimitive(author)); add(JsonPrimitive(permlink)) }) })
            },
            // a node that answers without the list is defective: the next node is asked
            validate = { (it as? JsonObject)?.get("comments") is JsonArray },
        ).obj()
        val comments = answer?.get("comments") as? JsonArray
            ?: throw EcencyException("database_api.find_comments answered without a comments list")
        val result = comments.firstOrNull { it.obj()?.let { c -> c.str("author") == author && c.str("permlink") == permlink } == true }.obj()
            ?: return null
        // json_metadata arrives as text from find_comments (as an object from some nodes)
        val meta = result["json_metadata"].let { m -> (m as? JsonPrimitive)?.takeIf { it.isString }?.let { com.ecency.core.api.json.SafeJson.parseOrNull(it.content) } ?: m }.obj()
        val tags = (meta?.get("tags") as? kotlinx.serialization.json.JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
        return ChainContent(author, permlink, result.str("title").orEmpty(), result.str("body").orEmpty(), result.str("parent_author").orEmpty(), result.str("parent_permlink").orEmpty(), tags, meta, result.str("last_update").orEmpty())
    }

    /**
     * `transaction_status_api.find_transaction` (as hive-tx checkStatus): where [txId] is, e.g. "within_mempool",
     * "within_irreversible_block", "expired_reversible", "unknown", "too_old". Null when the answer has no status.
     * With the expiration given, a node that never saw the transaction answers "expired_*" once it is past; without
     * it (a transaction signed elsewhere), "unknown" until the node sees it.
     */
    @Throws(EcencyException::class, CancellationException::class)
    suspend fun transactionStatus(txId: String, expiration: String?): String? =
        (client.call(
            "transaction_status_api.find_transaction",
            buildJsonObject {
                put("transaction_id", txId)
                if (expiration != null) put("expiration", expiration)
            },
        ) as? JsonObject)?.str("status")

    /**
     * `condenser_api.get_transaction`: the operations of [txId] as the chain stored it (the transaction must be in a
     * block). Null when the answer has no operations.
     */
    @Throws(EcencyException::class, CancellationException::class)
    suspend fun transactionOperations(txId: String): JsonArray? =
        ((client.call("condenser_api.get_transaction", buildJsonArray { add(JsonPrimitive(txId)) }) as? JsonObject)
            ?.get("operations") as? JsonArray)

    @Throws(EcencyException::class, CancellationException::class)
    suspend fun chainHead(): ChainHead = headOf(client.call(HEAD), client.currentNode)

    /** The heads that the healthiest nodes tell, [VERIFY_NODES] at most, asked at once: one alone may have stopped. */
    internal suspend fun chainHeads(): List<ChainHead> = coroutineScope {
        client.health.orderedNodes(client.nodes, "condenser_api", probe = false)
            .filter { client.health.isNodeHealthy(it, "condenser_api") }.take(VERIFY_NODES)
            .map { node ->
                async {
                    try {
                        headOf(client.askCounted(node, HEAD, JsonArray(emptyList())), node)
                    } catch (e: HiveApiException) {
                        // not reported: the others tell
                        null
                    }
                }
            }.awaitAll().filterNotNull()
    }

    private fun headOf(answer: JsonElement, node: String): ChainHead {
        val props = answer.obj()
        val number = props?.long("head_block_number")
        val id = props?.str("head_block_id")?.takeIf { Regex("^[0-9a-f]{40}$").matches(it) }
        if (number == null || id == null) {
            throw NodeFailureException(node, "malformed dynamic global properties")
        }
        // a time that cannot be read says nothing about the clock; the block serves all the same
        return ChainHead(number, id, props.str("time")?.takeIf { runCatching { com.ecency.core.hive.ChainTime.toEpochSeconds(it) }.isSuccess } ?: "")
    }

    /** `previous` of a block header: the id of the block before [blockNumber]. */
    @Throws(EcencyException::class, CancellationException::class)
    suspend fun previousBlockId(blockNumber: Long): String? =
        client.call("condenser_api.get_block_header", buildJsonArray { add(JsonPrimitive(blockNumber)) })
            .obj()?.str("previous")

    /**
     * SDK bridgeV2Call: the vote-free `bridge.<endpoint>_v2`, with `bridge.<endpoint>` on a node without it
     * ([HiveRpcClient.callWithFallback]). The same params go to both (no v2-only param is sent). Either shape comes
     * back; [Post.fromJson] reads both.
     */
    private suspend fun bridgeV2(endpoint: String, params: JsonElement): JsonElement =
        client.callWithFallback("bridge.${endpoint}_v2", params, "bridge.$endpoint").result

    private suspend fun posts(result: JsonElement, observer: String?): List<Post> = withContext(client.parseOn) {
        when (result) {
            is JsonArray -> result.mapNotNull { Post.fromJson(it, observer?.takeIf { o -> o.isNotBlank() }.orEmpty())?.let(::shown) }
            else -> emptyList() // null or a non-array: the SDK reads that as "no results"
        }
    }

    private suspend fun readPost(result: JsonElement, viewer: String): Post? = withContext(client.parseOn) { Post.fromJson(result, viewer)?.let(::shown) }

    private inline fun <T> notFoundAsNull(block: () -> T?): T? = try {
        block()
    } catch (e: RpcErrorException) {
        if (isNotFound(e)) null else throw e
    }

    companion object {
        /** The most other nodes [postVerified] asks after a "not found". */
        const val VERIFY_NODES = 3

        private const val HEAD = "condenser_api.get_dynamic_global_properties"

        /** The chain's "no such thing"; a broken node's error that reads the same ("Method not found", a missing table) is not. */
        internal fun isNotFound(e: RpcErrorException): Boolean =
            !HiveRpcClient.isNodeLevelError(e.code, e.rpcMessage) &&
                (Regex("does not exist|not found|unknown account", RegexOption.IGNORE_CASE).containsMatchIn(e.rpcMessage) || isDeleted(e))

        /**
         * A deleted post: hivemind answers `-31999 "Invalid parameters"` with the reason as the error's whole `data`
         * string ("Post a/b was deleted 1 time(s)", Sentry ECENCY-MOBILE-3R3), or, as the web app checks it (vision-web
         * c650c46fe6), as an assert message. Only those two places: the words inside an assert's details are an echo
         * of the request.
         */
        private val DELETED = Regex("""^(Assert Exception:)?\s*Post \S+ was deleted\b""")

        private fun isDeleted(e: RpcErrorException): Boolean {
            if (DELETED.containsMatchIn(e.rpcMessage)) return true
            val data = SafeJson.parseOrNull(e.data ?: "") as? JsonPrimitive ?: return false
            return data.isString && DELETED.containsMatchIn(data.content)
        }
    }
}

/** A post or comment as the chain holds it (`database_api.find_comments`). */
data class ChainContent(
    val author: String, val permlink: String, val title: String, val body: String, val parentAuthor: String, val parentPermlink: String,
    /** `json_metadata.tags`, empty when the metadata has none or cannot be read. */
    val tags: List<String> = emptyList(),
    /** The whole `json_metadata` object, null when it cannot be read. */
    val metadata: kotlinx.serialization.json.JsonObject? = null,
    /** When it was last edited (chain time), empty when the answer does not say. */
    val updated: String = "",
) {
    /** The chain shows exactly what [op] sets: its place, title, text and json_metadata. */
    internal fun isAsSetBy(op: com.ecency.core.hive.Comment): Boolean =
        parentAuthor == op.parentAuthor && parentPermlink == op.parentPermlink && title == op.title && body == op.body &&
            metadata == SafeJson.parseOrNull(op.jsonMetadata)
}
