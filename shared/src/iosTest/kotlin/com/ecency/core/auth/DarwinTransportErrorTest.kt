package com.ecency.core.auth

import com.ecency.core.api.rpc.HiveRpcClient
import com.ecency.core.api.rpc.NodeFailureException
import io.ktor.client.engine.darwin.DarwinHttpRequestException
import platform.Foundation.NSError
import platform.Foundation.NSURLErrorCannotConnectToHost
import platform.Foundation.NSURLErrorCannotFindHost
import platform.Foundation.NSURLErrorDNSLookupFailed
import platform.Foundation.NSURLErrorDomain
import platform.Foundation.NSURLErrorNetworkConnectionLost
import platform.Foundation.NSURLErrorNotConnectedToInternet
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** `KtorAuthHttp.send` reads a lost connection as an IOException: Darwin's request failure must be one (Sentry 3JM). */
class DarwinTransportErrorTest {
    @Test
    fun darwinsRequestFailureIsAnIoException() {
        val e: Throwable = DarwinHttpRequestException(NSError.errorWithDomain(NSURLErrorDomain, NSURLErrorNetworkConnectionLost, null))
        assertTrue(e is kotlinx.io.IOException)
    }

    /** Going offline can also happen under a request that is already out: only a failure to connect says it never arrived. */
    @Test
    fun onlyAFailureToConnectSaysTheRequestNeverArrived() {
        val mayHaveArrived = mapOf(
            NSURLErrorNotConnectedToInternet to true, NSURLErrorNetworkConnectionLost to true,
            NSURLErrorCannotFindHost to false, NSURLErrorCannotConnectToHost to false, NSURLErrorDNSLookupFailed to false,
        )
        for ((code, expected) in mayHaveArrived) {
            val e = DarwinHttpRequestException(NSError.errorWithDomain(NSURLErrorDomain, code, null))
            assertEquals(expected, (HiveRpcClient.classifyTransportError("n", "m", 1_000, e) as NodeFailureException).mayHaveReachedNode, "$code: ${e.message}")
        }
    }
}
