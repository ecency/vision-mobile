package com.ecency.core.api.rpc

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.internal.http2.ConnectionShutdownException
import okhttp3.internal.http2.ErrorCode
import okhttp3.internal.http2.StreamResetException
import java.io.IOException
import java.util.concurrent.TimeUnit

/*
 * OkHttp's default 10 s read/write timeouts would fire before HiveRpcClient's own (10 s reads,
 * 15 s broadcasts) and turn a slow broadcast into a plain node failure. They are disabled; each
 * attempt is bounded by HiveRpcClient. The connect timeout stays: a failed connect is a
 * pre-connection failure, safe to fail over. Only a GET is repeated by OkHttp itself ([WritesOnce]).
 */
actual fun platformHttpClient(): HttpClient = HttpClient(OkHttp) {
    expectSuccess = false
    engine {
        config {
            connectTimeout(10, TimeUnit.SECONDS)
            readTimeout(0, TimeUnit.MILLISECONDS)
            writeTimeout(0, TimeUnit.MILLISECONDS)
            callTimeout(0, TimeUnit.MILLISECONDS)
            addInterceptor(WritesOnce)
            addNetworkInterceptor(::withoutRetryNow)
        }
    }
}

/**
 * A request that may change something (a broadcast, a private API write) goes out once, as on iOS: its caller hears of
 * a connection that broke, and decides. Sent again only when the server never took it ([neverTaken]). Every address of
 * a host is still tried.
 */
internal object WritesOnce : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.method == "GET") return chain.proceed(request)
        val once = chain.withRetryOnConnectionFailure(false)
        return try {
            once.proceed(request)
        } catch (e: IOException) {
            if (!neverTaken(e, request)) throw e
            // not reported: the server never had the request, so it goes out as if for the first time
            once.proceed(request)
        }
    }

    /** The connection was shut down before the request was written, or the server refused its stream unread (a streamed body cannot be read twice). */
    private fun neverTaken(e: IOException, request: Request): Boolean = e is ConnectionShutdownException ||
        (e as? StreamResetException)?.errorCode == ErrorCode.REFUSED_STREAM && request.body?.isOneShot() != true
}

/** A 503 with `Retry-After: 0` asks for the same request at once. One that goes out once ([WritesOnce]) is not repeated for it: the header is dropped. */
private fun withoutRetryNow(chain: Interceptor.Chain): Response {
    val response = chain.proceed(chain.request())
    val now = response.code == 503 && chain.request().method != "GET" && response.header("Retry-After")?.toIntOrNull() == 0
    return if (now) response.newBuilder().removeHeader("Retry-After").build() else response
}

/** The OkHttp client behind [platformWebSocketClient] (tests read its timeouts). */
internal fun webSocketOkHttp(connectTimeoutMillis: Long): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(connectTimeoutMillis, TimeUnit.MILLISECONDS)
    .readTimeout(0, TimeUnit.MILLISECONDS)
    .writeTimeout(0, TimeUnit.MILLISECONDS)
    .callTimeout(0, TimeUnit.MILLISECONDS)
    .build()

actual fun platformWebSocketClient(connectTimeoutMillis: Long): HttpClient = HttpClient(OkHttp) {
    expectSuccess = false
    engine { preconfigured = webSocketOkHttp(connectTimeoutMillis) }
}
