package com.ecency.core.api.ecency

import com.ecency.core.api.EcencyHttpException
import com.ecency.core.api.EcencyTimeoutException
import com.ecency.core.api.json.SafeJson
import com.ecency.core.api.model.Post
import com.ecency.core.api.model.PostMetadata
import com.ecency.core.app.ErrorReports
import com.ecency.core.app.Prefs
import com.ecency.core.auth.AuthHttp
import com.ecency.core.auth.AuthHttpRequest
import com.ecency.core.l10n.L
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.cancellation.CancellationException

/**
 * What Ecency takes down after a legal claim: the website's three lists (posts, accounts, tags) and its rules, which the
 * RN app had through the SDK's `setDmcaLists` (README "Content taken down"). The one place that says what is not shown;
 * the API clients ask it as they read an answer.
 *
 * The lists are read in the background ([check]) and nothing waits for them: until a list was read, its last good copy
 * on the phone counts, and before the first one nothing is hidden. Each list stands alone: one that cannot be read, or
 * answers something else than a list, keeps its copy.
 */
class Takedowns(
    private val http: AuthHttp,
    private val prefs: () -> Prefs,
    /** Where answers are parsed ([com.ecency.core.api.rpc.HiveRpcClient.parseOn]). */
    private val parseOn: CoroutineContext = EmptyCoroutineContext,
    private val monotonicMillis: () -> Long,
) {
    /** [list]: its name in its file and its address. */
    private enum class Kind(val list: String) {
        POSTS("posts"), ACCOUNTS("accounts"), TAGS("tags");

        val url: String get() = "https://ecency.com/dmca/dmca-$list.json"
        val key: String get() = "takedowns.$list"
    }

    private class Lists(val names: Map<Kind, Set<String>>) {
        /** Tags are patterns that match anywhere in a tag; one that is empty or cannot be read is left out (SDK safeCompileRegex). */
        val tags: List<Regex> = names[Kind.TAGS].orEmpty().filter { it.isNotEmpty() }.mapNotNull { runCatching { Regex(it) }.getOrNull() }
    }

    /** Null until first asked for: the copy on the phone is read then. Any thread. */
    private val lists = MutableStateFlow<Lists?>(null)
    private val readAt = mutableMapOf<Kind, Long>()

    private fun current(): Lists {
        lists.value?.let { return it }
        val kept = Kind.entries.associateWith { kind ->
            runCatching { prefs().getString(kind.key) }.getOrNull().orEmpty().split('\n').filterTo(HashSet()) { it.isNotEmpty() }
        }
        lists.compareAndSet(null, Lists(kept))
        return lists.value!!
    }

    /** The post is on the list, by its exact `@author/permlink`. */
    fun hidesPost(author: String, permlink: String): Boolean = "@$author/$permlink" in current().names.getValue(Kind.POSTS)

    /** Nothing shows under the account's name: its page, its lists and its posts' own pages. Its posts stay in other lists. */
    fun hidesAccount(name: String): Boolean = name.trim().removePrefix("@").lowercase() in current().names.getValue(Kind.ACCOUNTS)

    /** The tag's feed is empty. */
    fun hidesTag(tag: String): Boolean = tag.isNotEmpty() && current().tags.any { it.containsMatchIn(tag) }

    /**
     * [post] as it is shown: a listed one keeps its place and author with the notice for its text, without its title,
     * pictures and the post it quotes. It has no [Post.updated]: nothing made of the real text is taken for this one.
     */
    fun shown(post: Post): Post {
        if (hidesPost(post.author, post.permlink)) {
            return post.copy(title = "", body = L.native.reading.postTakenDown, metadata = PostMetadata(), updated = "", crossPostOriginal = null, isTakenDown = true)
        }
        val quoted = post.crossPostOriginal ?: return post
        // the address of a listed account's post shows a notice, so no card shows the post (SDK resolvePost)
        if (hidesAccount(quoted.author)) return post.copy(crossPostOriginal = null)
        val shown = shown(quoted)
        return if (shown === quoted) post else post.copy(crossPostOriginal = shown)
    }

    /** Reads the lists that are due; false when one could not be read. One caller at a time. Never throws but for its caller's cancellation. */
    @Throws(CancellationException::class)
    suspend fun check(): Boolean {
        var complete = true
        for (kind in Kind.entries) {
            if (readAt[kind]?.let { monotonicMillis() - it in 0 until STALE_MILLIS } == true) continue
            val names = read(kind)
            if (names == null) {
                complete = false
                continue
            }
            readAt[kind] = monotonicMillis()
            lists.value = Lists(current().names + (kind to names))
            runCatching { prefs().putString(kind.key, names.joinToString("\n")) }
        }
        return complete
    }

    private suspend fun read(kind: Kind): Set<String>? = try {
        val answer = withTimeoutOrNull(TIMEOUT_MILLIS) { http.send(AuthHttpRequest("GET", kind.url, mapOf("Accept" to "application/json"), null)) }
            ?: throw EcencyTimeoutException()
        if (answer.status !in 200..299) throw EcencyHttpException(answer.status, "${kind.list} list failed (${answer.status})")
        // never parsed past SafeJson's depth: an answer nested that deep is unreadable, not a list
        withContext(parseOn) {
            ((SafeJson.parseOrNull(answer.body) as? JsonObject)?.get(kind.list) as? JsonArray)
                ?.mapTo(HashSet()) { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content ?: return@withContext null }
        } ?: throw EcencyHttpException(answer.status, "${kind.list} list unreadable")
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ErrorReports.quiet(e, "takedowns.read")
        null
    }

    companion object {
        /** The lists change a few times a month. */
        const val STALE_MILLIS = 6 * 60 * 60_000L

        /** A list that could not be read is asked for again this much later. */
        const val RETRY_MILLIS = 5 * 60_000L
        private const val TIMEOUT_MILLIS = 10_000L
    }
}
