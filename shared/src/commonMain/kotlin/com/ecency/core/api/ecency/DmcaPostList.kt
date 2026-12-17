package com.ecency.core.api.ecency

import com.ecency.core.api.EcencyHttpException
import com.ecency.core.api.EcencyTimeoutException
import com.ecency.core.auth.AuthHttp
import com.ecency.core.auth.AuthHttpRequest
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Ecency's DMCA post list (`{"posts": ["@author/permlink", ...]}`), as the RN app fetched it for the SDK
 * (`sdk-config.ts` fetchDmcaLists, the SDK's `setDmcaLists`: post entries match exactly). Read once per process;
 * a failed read is thrown to the caller and tried again next time.
 */
class DmcaPostList(private val http: AuthHttp, private val url: String = URL) : DmcaPosts {
    constructor(http: AuthHttp) : this(http, URL)

    private val lock = Mutex()
    private var cached: Set<String>? = null

    @Throws(Exception::class)
    override suspend fun posts(): Set<String> = lock.withLock {
        cached ?: read().also { cached = it }
    }

    private suspend fun read(): Set<String> {
        val result = withTimeoutOrNull(TIMEOUT_MILLIS) { http.send(AuthHttpRequest("GET", url, mapOf("Accept" to "application/json"), null)) }
            ?: throw EcencyTimeoutException()
        if (result.status !in 200..299) throw EcencyHttpException(result.status, "DMCA list failed (${result.status})")
        val posts = (Json.parseToJsonElement(result.body) as? JsonObject)?.get("posts") as? JsonArray
            ?: throw EcencyHttpException(result.status, "DMCA list unreadable")
        return posts.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }.toSet()
    }

    companion object {
        const val URL = "https://ecency.com/dmca/dmca-posts.json"
        const val TIMEOUT_MILLIS = 10_000L
    }
}
