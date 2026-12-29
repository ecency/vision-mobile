package com.ecency.core.api.rpc

import com.ecency.core.auth.KtorAuthHttp
import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin
import io.ktor.client.engine.darwin.KtorNSURLSessionDelegate
import platform.Foundation.NSData
import platform.Foundation.NSError
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSURLRequest
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionConfiguration
import platform.Foundation.NSURLSessionDataDelegateProtocol
import platform.Foundation.NSURLSessionDataTask
import platform.Foundation.NSURLSessionTask
import platform.darwin.NSObject

/*
 * NSURLSession's request timeout (60 s by default) is set explicitly above HiveRpcClient's own
 * per-attempt timeouts (10 s reads, 15 s broadcasts), which are the ones that must fire. No answer is kept: the system
 * would write each to a file with the request's token, messages and e-mail addresses included (Android keeps none either).
 */
private fun NSURLSessionConfiguration.setTimeoutsAndNoCache() {
    timeoutIntervalForRequest = 60.0
    timeoutIntervalForResource = 120.0
    setURLCache(null)
}

/** Ktor's engine over a session set up as its own (no cookies, no cache), whose replies have an end ([EndedReplies]). */
actual fun platformHttpClient(): HttpClient = HttpClient(Darwin) {
    expectSuccess = false
    engine {
        val ktor = KtorNSURLSessionDelegate()
        val configuration = NSURLSessionConfiguration.defaultSessionConfiguration().apply {
            setHTTPCookieStorage(null)
            setTimeoutsAndNoCache()
        }
        usePreconfiguredSession(NSURLSession.sessionWithConfiguration(configuration, EndedReplies(ktor), delegateQueue = null), ktor)
    }
}

/** Ktor's own session: a socket's messages have a limit of their own. */
actual fun platformWebSocketClient(connectTimeoutMillis: Long): HttpClient = HttpClient(Darwin) {
    expectSuccess = false
    engine { configureSession { setTimeoutsAndNoCache() } }
}

/**
 * [ktor]'s delegate, ending a task whose reply passes [maxBytes]: the limit of [readAtMost], kept by the session too.
 * The session calls its delegate one call at a time.
 */
internal class EndedReplies(private val ktor: KtorNSURLSessionDelegate, private val maxBytes: Long = KtorAuthHttp.MAX_OWN_RESPONSE_BYTES) :
    NSObject(), NSURLSessionDataDelegateProtocol {
    /** The bytes that came in so far, by task. */
    private val received = mutableMapOf<ULong, ULong>()

    override fun URLSession(session: NSURLSession, dataTask: NSURLSessionDataTask, didReceiveData: NSData) {
        val total = (received[dataTask.taskIdentifier] ?: 0uL) + didReceiveData.length
        received[dataTask.taskIdentifier] = total
        if (total > maxBytes.toULong()) dataTask.cancel() else ktor.URLSession(session, dataTask, didReceiveData = didReceiveData)
    }

    override fun URLSession(session: NSURLSession, task: NSURLSessionTask, didCompleteWithError: NSError?) {
        received.remove(task.taskIdentifier)
        ktor.URLSession(session, task, didCompleteWithError = didCompleteWithError)
    }

    /** Never followed by the system: that is Ktor's to decide ([KtorAuthHttp] follows none). */
    override fun URLSession(
        session: NSURLSession,
        task: NSURLSessionTask,
        willPerformHTTPRedirection: NSHTTPURLResponse,
        newRequest: NSURLRequest,
        completionHandler: (NSURLRequest?) -> Unit,
    ) = ktor.URLSession(session, task, willPerformHTTPRedirection = willPerformHTTPRedirection, newRequest = newRequest, completionHandler = completionHandler)
}
