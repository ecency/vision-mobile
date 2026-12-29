package com.ecency.core.api.rpc

import io.ktor.client.HttpClient
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.request
import io.ktor.http.ContentType
import io.ktor.http.charset
import io.ktor.http.content.TextContent
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.charsets.Charsets
import io.ktor.utils.io.core.String
import io.ktor.utils.io.core.remaining
import io.ktor.utils.io.readRemaining
import kotlinx.io.readByteArray

/** Raw HTTP answer from one node: status code and body text. */
data class HttpResult(
    val status: Int,
    val body: String,
    /** Response headers by lower-cased name, where the transport provides them (the auth transport does; node calls carry `retry-after` only). */
    val headers: Map<String, String> = emptyMap(),
    /**
     * Set by the private API only ([com.ecency.core.auth.EcencyPrivateApi]): this 401 is a session it gave up as
     * refused after renewing did not help. Thrown, it is a [com.ecency.core.api.SessionRefusedException] ([com.ecency.core.api.failure]).
     */
    val sessionRefused: Boolean = false,
) {
    constructor(status: Int, body: String) : this(status, body, emptyMap())
}

/**
 * Sends one JSON-RPC body to one node. Injectable so tests run against a fake.
 *
 * Implementations throw on network failure (DNS, TLS, connection reset, ...) and must be
 * cancellable: [HiveRpcClient] enforces timeouts by cancelling the calling coroutine.
 */
fun interface RpcTransport {
    /** Declared to throw so a transport written in Swift can report a network error as an Error. */
    @Throws(Exception::class)
    suspend fun post(url: String, body: String): HttpResult
}

/**
 * Production transport over Ktor (OkHttp on Android, NSURLSession on iOS).
 *
 * Bodies larger than [maxResponseBytes] are cut off as they come in and reported as a node failure ([readAtMost]).
 */
class KtorTransport(
    private val client: HttpClient,
    private val maxResponseBytes: Long = DEFAULT_MAX_RESPONSE_BYTES,
) : RpcTransport {
    constructor() : this(platformHttpClient())

    @Throws(Exception::class)
    override suspend fun post(url: String, body: String): HttpResult =
        client.preparePost(url) { setBody(TextContent(body, ContentType.Application.Json)) }.execute { response ->
            val text = response.readAtMost(maxResponseBytes).decodeToString()
            // the one header the node pool reads: a 429's Retry-After (NodeHealthTracker.recordRateLimit)
            val retryAfter = response.headers["Retry-After"]
            HttpResult(response.status.value, text, if (retryAfter != null) mapOf("retry-after" to retryAfter) else emptyMap())
        }

    fun close() = client.close()

    companion object {
        /** The longest reply is a discussion (bridge.get_discussion): 3 to 5 KB for each comment with its votes, so more than 3,000 fit. */
        const val DEFAULT_MAX_RESPONSE_BYTES: Long = 16L * 1024 * 1024
    }
}

/**
 * The body of a reply, unpacked, read as it comes in: past [maxBytes] or [MAX_RESPONSE_VALUES] it is given up
 * ([ResponseTooLargeException]). Only inside `prepareRequest { }.execute { }`, where the body is still being read.
 */
internal suspend fun HttpResponse.readAtMost(maxBytes: Long): ByteArray {
    val bytes = bodyAsChannel().readAtMost(maxBytes) ?: throw ResponseTooLargeException(request.url.host, "$maxBytes bytes")
    // a value takes a byte at least: only a long reply can hold so many, the others need no count
    if (bytes.size > MAX_RESPONSE_VALUES && jsonValues(bytes) > MAX_RESPONSE_VALUES) throw ResponseTooLargeException(request.url.host, "$MAX_RESPONSE_VALUES values")
    return bytes
}

/** [readAtMost] as text, in the charset the server names. */
internal suspend fun HttpResponse.textAtMost(maxBytes: Long): String {
    val bytes = readAtMost(maxBytes)
    val charset = charset() ?: Charsets.UTF_8
    return if (charset == Charsets.UTF_8) bytes.decodeToString() else String(bytes, charset = charset)
}

/** All bytes, or null past [maxBytes]. */
internal suspend fun ByteReadChannel.readAtMost(maxBytes: Long): ByteArray? {
    val read = readRemaining(maxBytes + 1)
    if (read.remaining > maxBytes) return null
    // a bounded read can end quietly where the connection broke off: the start of a reply is not the reply
    closedCause?.let { throw it }
    return read.readByteArray()
}

/** How many values the JSON text in [bytes] holds: each is the first of its list or object, or follows a comma. */
private fun jsonValues(bytes: ByteArray): Int {
    var values = 0
    var inString = false
    var escaped = false
    for (b in bytes) when {
        escaped -> escaped = false
        inString -> if (b == BACKSLASH) escaped = true else if (b == QUOTE) inString = false
        b == QUOTE -> inString = true
        b == COMMA || b == LIST || b == OBJECT -> values++
    }
    return values
}

/** How many JSON values one reply may hold. A discussion has about 50 for each comment and 3 for each vote on it. */
internal const val MAX_RESPONSE_VALUES = 400_000

private const val QUOTE = '"'.code.toByte()
private const val BACKSLASH = '\\'.code.toByte()
private const val COMMA = ','.code.toByte()
private const val LIST = '['.code.toByte()
private const val OBJECT = '{'.code.toByte()

/**
 * A reply past a limit of [readAtMost]: an answer nobody can use, like one that broke off, so an I/O failure. The client
 * treats it as a node failure; the server may still have done what it was asked.
 */
class ResponseTooLargeException(host: String, limit: String) : kotlinx.io.IOException("response from $host exceeds $limit")

/**
 * The platform's default Ktor client: OkHttp engine on Android, Darwin engine on iOS.
 * Engine read/request timeouts are disabled or set above the client's own per-attempt
 * timeouts, which are the ones that must fire (see [HiveRpcClient]).
 */
expect fun platformHttpClient(): HttpClient

/**
 * The platform client for websockets: [platformHttpClient]'s settings with a connect timeout of [connectTimeoutMillis]
 * where the engine has one (OkHttp; NSURLSession has none of its own, the caller's bound is the one there).
 */
expect fun platformWebSocketClient(connectTimeoutMillis: Long): HttpClient
