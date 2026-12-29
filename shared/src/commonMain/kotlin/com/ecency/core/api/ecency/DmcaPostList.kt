package com.ecency.core.api.ecency

import com.ecency.core.api.EcencyHttpException
import com.ecency.core.api.EcencyTimeoutException
import com.ecency.core.api.json.SafeJson
import com.ecency.core.auth.AuthHttp
import com.ecency.core.auth.AuthHttpRequest
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Ecency's DMCA post list (`{"posts": ["@author/permlink", ...]}`), as the RN app fetched it for the SDK
 * (`sdk-config.ts` fetchDmcaLists, the SDK's `setDmcaLists`: post entries match exactly). Read once per process;
 * a failed read is thrown to the caller, and to every caller in the next [RETRY_AFTER_MILLIS] without asking again
 * (a recap shows without the filter rather than wait on a list that is down), then tried again.
 */
class DmcaPostList(
    private val http: AuthHttp,
    private val url: String,
    /** Where answers are parsed ([com.ecency.core.api.rpc.HiveRpcClient.parseOn]). */
    private val parseOn: CoroutineContext = EmptyCoroutineContext,
    private val monotonicMillis: () -> Long,
) : DmcaPosts {

    private val lock = Mutex()
    private var cached: Set<String>? = null

    /** When the last read failed (monotonic), and how; repeated for [RETRY_AFTER_MILLIS] without asking again. */
    private var failedAt: Long? = null
    private var failure: Exception? = null

    @Throws(Exception::class)
    override suspend fun posts(): Set<String> = lock.withLock {
        cached?.let { return@withLock it }
        val since = failedAt?.let { monotonicMillis() - it }
        if (since != null && since in 0 until RETRY_AFTER_MILLIS) failure?.let { throw it }
        try {
            read().also { cached = it; failedAt = null; failure = null }
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (e: Exception) {
            failedAt = monotonicMillis()
            failure = e
            throw e
        }
    }

    private suspend fun read(): Set<String> {
        val result = withTimeoutOrNull(TIMEOUT_MILLIS) { http.send(AuthHttpRequest("GET", url, mapOf("Accept" to "application/json"), null)) }
            ?: throw EcencyTimeoutException()
        if (result.status !in 200..299) throw EcencyHttpException(result.status, "DMCA list failed (${result.status})")
        // never parsed past SafeJson's depth: an answer nested that deep is unreadable, not a list
        return withContext(parseOn) {
            val posts = (SafeJson.parseOrNull(result.body) as? JsonObject)?.get("posts") as? JsonArray
            posts?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }?.toSet()
        } ?: throw EcencyHttpException(result.status, "DMCA list unreadable")
    }

    companion object {
        const val URL = "https://ecency.com/dmca/dmca-posts.json"
        const val TIMEOUT_MILLIS = 10_000L

        /** After a failed read, recaps go without the filter for this long before the list is asked again. */
        const val RETRY_AFTER_MILLIS = 60_000L
    }
}
