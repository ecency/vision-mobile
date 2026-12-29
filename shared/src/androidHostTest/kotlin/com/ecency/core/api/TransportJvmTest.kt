package com.ecency.core.api

import com.ecency.core.api.rpc.AllNodesFailedException
import com.ecency.core.api.rpc.HiveRpcClient
import com.ecency.core.api.rpc.KtorTransport
import com.ecency.core.api.rpc.NodeFailureException
import com.ecency.core.api.rpc.ResponseTooLargeException
import com.ecency.core.api.rpc.RpcTimeoutException
import com.ecency.core.api.rpc.WritesOnce
import com.ecency.core.api.rpc.platformHttpClient
import com.ecency.core.auth.AuthHttpRequest
import com.ecency.core.auth.KtorAuthHttp
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.internal.http2.ConnectionShutdownException
import okhttp3.internal.http2.ErrorCode
import okhttp3.internal.http2.StreamResetException
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.ConnectException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPOutputStream
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The real Ktor/OkHttp transport against local sockets (no external network). */
class TransportJvmTest {
    /** Accepts connections, reads the request of each and lets [answer] write the reply, until it is done or the client hangs up. */
    private fun localServer(answer: (OutputStream) -> Unit): String {
        val server = ServerSocket(0)
        thread(isDaemon = true) {
            while (true) {
                val socket = server.accept()
                thread(isDaemon = true) {
                    socket.getInputStream().read(ByteArray(64 * 1024))
                    runCatching { socket.use { answer(it.getOutputStream()) } }
                }
            }
        }
        return "http://127.0.0.1:${server.localPort}"
    }

    private suspend fun broadcastTo(url: String, timeoutMillis: Long = 20_000) =
        HiveRpcClient(listOf(url), KtorTransport(), broadcastTimeoutMillis = timeoutMillis).broadcast("condenser_api.broadcast_transaction", JsonArray(emptyList()), Long.MAX_VALUE)

    @Test
    fun silentNodeHitsTheClientsBroadcastTimeoutNotOkHttpsDefault() = runBlocking {
        val url = localServer { Thread.sleep(120_000) }
        // 11 s is past OkHttp's 10 s default read timeout: the client's own timeout must be the one that fires.
        val client = HiveRpcClient(listOf(url), KtorTransport(), readTimeoutMillis = 11_000, broadcastTimeoutMillis = 11_000)
        val started = System.currentTimeMillis()
        val e = runCatching { client.broadcast("condenser_api.broadcast_transaction", JsonArray(emptyList()), Long.MAX_VALUE) }.exceptionOrNull()
        val elapsed = System.currentTimeMillis() - started
        assertIs<RpcTimeoutException>(e, "got $e after ${elapsed}ms")
        assertTrue(elapsed >= 10_900, "fired after ${elapsed}ms")
    }

    @Test
    fun oversizedResponsesAreNodeFailures() = runBlocking {
        val body = "x".repeat(4096)
        val url = localServer { it.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body".toByteArray()) }
        val client = HiveRpcClient(listOf(url), KtorTransport(platformHttpClient(), maxResponseBytes = 1024))
        val e = runCatching { client.call("condenser_api.get_config") }.exceptionOrNull()
        assertIs<AllNodesFailedException>(e)
        // a pool of one node is asked again, up to the retry budget; every attempt failed the same way
        assertTrue(e.failures.isNotEmpty() && e.failures.all { it.message!!.contains("exceeds 1024 bytes") }, e.failures.map { it.message }.toString())
    }

    @Test
    fun aReplyPastTheLimitIsGivenUpOnTheWay() = runBlocking<Unit> {
        val piece = ByteArray(1024 * 1024) { 'x'.code.toByte() }
        val sent = AtomicInteger()
        val long = localServer { out ->
            out.write("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n".toByteArray())
            repeat(64) {
                out.write("${piece.size.toString(16)}\r\n".toByteArray() + piece + "\r\n".toByteArray())
                sent.incrementAndGet()
            }
            out.write("0\r\n\r\n".toByteArray())
        }
        val e = assertIs<NodeFailureException>(runCatching { broadcastTo(long) }.exceptionOrNull())
        assertTrue(e.mayHaveReachedNode, "the node has the transaction, whatever it answers: ${e.message}")
        assertTrue(sent.get() < 40, "${sent.get()} MB were sent")
        sent.set(0)
        assertIs<EcencyHttpException>(runCatching { KtorAuthHttp().send(AuthHttpRequest("GET", long)) }.exceptionOrNull())
        assertTrue(sent.get() < 40, "${sent.get()} MB were sent")

        // the HTTP client unpacks by itself: what counts is what comes out
        val packed = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { zip -> repeat(20) { zip.write(piece) } } }.toByteArray()
        val small = localServer { it.write("HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\nContent-Length: ${packed.size}\r\n\r\n".toByteArray() + packed) }
        assertIs<ResponseTooLargeException>(runCatching { KtorTransport().post(small, "{}") }.exceptionOrNull())
    }

    @Test
    fun aReplyThatStopsHalfwayEndsTheCall() = runBlocking {
        val half = "HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\n{\"jsonrpc\"".toByteArray()
        val stalls = localServer { it.write(half); it.flush(); Thread.sleep(120_000) }
        val started = System.currentTimeMillis()
        assertIs<RpcTimeoutException>(runCatching { broadcastTo(stalls, timeoutMillis = 1_000) }.exceptionOrNull())
        assertTrue(System.currentTimeMillis() - started < 10_000, "ended after ${System.currentTimeMillis() - started} ms")
        val e = assertIs<NodeFailureException>(runCatching { broadcastTo(localServer { it.write(half) }) }.exceptionOrNull())
        assertTrue(e.mayHaveReachedNode, "${e.message}")
    }

    @Test
    fun aReplyReadToItsEndLeavesTheConnectionToTheNextCall() = runBlocking {
        val node = KeepAliveServer()
        val transport = KtorTransport()
        repeat(3) { transport.post(node.url, "{}") }
        assertEquals(1, node.connections.get())
        val ours = KeepAliveServer()
        val http = KtorAuthHttp()
        repeat(3) { http.send(AuthHttpRequest("GET", ours.url)) }
        assertEquals(1, ours.connections.get())
    }

    /**
     * A server that keeps its connections: it reads each whole request and answers it. The one [breaks] picks gets no
     * answer, its connection is closed instead (reset when [reset]), and with [goesAway] nobody listens there any more.
     */
    private class KeepAliveServer(
        address: InetAddress = InetAddress.getLoopbackAddress(),
        private val reset: Boolean = false,
        private val goesAway: Boolean = false,
        private val answer: String = """{"jsonrpc":"2.0","result":{"ok":1},"id":ID}""",
        private val head: String = "HTTP/1.1 200 OK\r\n",
        private val breaks: (String, Int) -> Boolean = { _, _ -> false },
    ) {
        /** The request line and body of everything received. */
        val received = CopyOnWriteArrayList<String>()
        val connections = AtomicInteger()
        private val server = ServerSocket(0, 50, address)
        val port: Int get() = server.localPort
        val url: String get() = "http://127.0.0.1:$port"

        init {
            thread(isDaemon = true) {
                while (true) {
                    val socket = runCatching { server.accept() }.getOrNull() ?: break
                    connections.incrementAndGet()
                    thread(isDaemon = true) { socket.use { serve(it) } }
                }
            }
        }

        private fun serve(socket: Socket) {
            while (true) {
                val request = read(socket) ?: return
                received += request
                if (breaks(request, received.size)) {
                    if (goesAway) server.close()
                    if (reset) socket.setSoLinger(true, 0)
                    return
                }
                val body = answer.replace("ID", Regex("\"id\":(\\d+)").find(request)?.groupValues?.get(1) ?: "0")
                runCatching { socket.getOutputStream().apply { write("${head}Content-Type: application/json\r\nContent-Length: ${body.length}\r\n\r\n$body".toByteArray()); flush() } }
            }
        }

        private fun read(socket: Socket): String? {
            val input = socket.getInputStream()
            val head = StringBuilder()
            while (!head.endsWith("\r\n\r\n")) {
                val b = runCatching { input.read() }.getOrDefault(-1)
                if (b < 0) return null
                head.append(b.toChar())
            }
            val length = Regex("content-length: (\\d+)", RegexOption.IGNORE_CASE).find(head)?.groupValues?.get(1)?.toInt() ?: 0
            return head.lines().first() + " " + String(input.readNBytes(length))
        }
    }

    @Test
    fun aBroadcastWhoseConnectionBrokeWentOutOnceAndMayHaveReachedTheNode() = runBlocking {
        for (goesAway in listOf(true, false)) for (reset in listOf(true, false)) for (kept in listOf(true, false)) {
            val case = "goesAway=$goesAway reset=$reset kept=$kept"
            val node = KeepAliveServer(reset = reset, goesAway = goesAway) { request, _ -> "broadcast" in request }
            val client = HiveRpcClient(listOf(node.url), KtorTransport())
            // signing reads the chain's head just before, so the broadcast finds a kept connection
            if (kept) client.call("condenser_api.get_dynamic_global_properties")
            val e = runCatching { client.broadcast("condenser_api.broadcast_transaction", JsonArray(emptyList()), Long.MAX_VALUE) }.exceptionOrNull()
            assertIs<NodeFailureException>(e, case)
            assertTrue(e.mayHaveReachedNode, "$case: the node has it: ${e.message}")
            assertEquals(1, node.received.count { "broadcast" in it }, "$case: sent once")
        }
    }

    @Test
    fun aNodeNobodyListensOnNeverGotTheBroadcast() = runBlocking {
        val port = ServerSocket(0).use { it.localPort }
        val client = HiveRpcClient(listOf("http://127.0.0.1:$port"), KtorTransport())
        val e = runCatching { client.broadcast("condenser_api.broadcast_transaction", JsonArray(emptyList()), Long.MAX_VALUE) }.exceptionOrNull()
        assertIs<NodeFailureException>(e)
        assertFalse(e.mayHaveReachedNode, "${e.message}")
    }

    @Test
    fun aWriteGoesOutOnceAndAReadIsRepeated() = runBlocking {
        val http = KtorAuthHttp()
        // a write whose answer got lost: the caller hears it, nobody sends it again
        val write = KeepAliveServer { _, n -> n == 2 }
        http.send(AuthHttpRequest("POST", write.url, body = "{}"))
        assertIs<EcencyHttpException>(runCatching { http.send(AuthHttpRequest("POST", write.url, body = """{"n":2}""")) }.exceptionOrNull())
        assertEquals(1, write.received.count { "\"n\":2" in it })
        // a server that asks for the same again at once, after it has the write
        val busy = KeepAliveServer(head = "HTTP/1.1 503 Busy\r\nRetry-After: 0\r\n")
        assertEquals(503, http.send(AuthHttpRequest("POST", busy.url, body = "{}")).status)
        assertEquals(1, busy.received.size)
        // a read may be asked again, and is
        val read = KeepAliveServer { _, n -> n == 2 }
        http.send(AuthHttpRequest("GET", read.url))
        assertEquals(200, http.send(AuthHttpRequest("GET", read.url)).status)
        assertEquals(3, read.received.size)
    }

    @Test
    fun aWriteReachesAHostOnEachOfItsAddresses() = runBlocking {
        for (address in InetAddress.getAllByName("localhost")) {
            val server = KeepAliveServer(address)
            assertEquals(200, KtorAuthHttp().send(AuthHttpRequest("POST", "http://localhost:${server.port}", body = "{}")).status, "$address")
            assertEquals(1, server.received.size, "$address")
        }
    }

    @Test
    fun aWriteTheServerSaysItDidNotTakeGoesOutAgain() {
        fun send(method: String, failure: java.io.IOException, body: RequestBody? = if (method == "GET") null else "{}".toRequestBody()): Pair<Result<Int>, Int> {
            var tries = 0
            val client = OkHttpClient.Builder().addInterceptor(WritesOnce).addInterceptor { chain ->
                assertEquals(method == "GET", chain.retryOnConnectionFailure, method)
                if (++tries == 1) throw failure
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_2).code(200).message("OK").body("{}".toResponseBody()).build()
            }.build()
            val request = Request.Builder().url("http://node.example/").method(method, body).build()
            return runCatching { client.newCall(request).execute().use { it.code } } to tries
        }
        // turned away unread, or the connection was shut down before the request was written
        assertEquals(Result.success(200) to 2, send("POST", StreamResetException(ErrorCode.REFUSED_STREAM)))
        assertEquals(Result.success(200) to 2, send("POST", ConnectionShutdownException()))
        // a streamed body can be read once only: refused after it was read, it cannot go again
        val streamed = object : RequestBody() {
            override fun contentType() = null
            override fun isOneShot() = true
            override fun writeTo(sink: okio.BufferedSink) = Unit
        }
        assertEquals(1, send("POST", StreamResetException(ErrorCode.REFUSED_STREAM), streamed).second)
        assertEquals(Result.success(200) to 2, send("POST", ConnectionShutdownException(), streamed))
        // anything else may have arrived
        assertEquals(1, send("POST", StreamResetException(ErrorCode.CANCEL)).second)
        assertEquals(1, send("POST", java.io.IOException("unexpected end of stream")).second)
        assertEquals(1, send("GET", java.io.IOException("OkHttp repeats a GET by itself")).second)
    }

    @Test
    fun jvmNetworkErrorsAreClassified() {
        fun classify(e: Exception) = HiveRpcClient.classifyTransportError("n", "m", 1_000, e)
        assertIs<RpcTimeoutException>(classify(SocketTimeoutException("timeout")))
        assertFalse((classify(ConnectException("Connection refused")) as NodeFailureException).mayHaveReachedNode)
        assertFalse((classify(UnknownHostException("node.example")) as NodeFailureException).mayHaveReachedNode)
        assertFalse((classify(SocketTimeoutException("connect timed out")) as NodeFailureException).mayHaveReachedNode)
        assertTrue((classify(java.io.IOException("unexpected end of stream")) as NodeFailureException).mayHaveReachedNode)
        // Wrapped causes are looked through.
        assertFalse((classify(IllegalStateException("wrapper", ConnectException("refused"))) as NodeFailureException).mayHaveReachedNode)
        assertEquals("n", (classify(RuntimeException("x")) as NodeFailureException).node)
        // an earlier try the HTTP client kept with the failure counts too: only when none of them can have arrived is it "never reached"
        fun after(e: Exception, vararg earlier: Exception) = e.apply { earlier.forEach(::addSuppressed) }
        val refused = { ConnectException("Failed to connect to /127.0.0.1:1") }
        val lost = { java.net.SocketException("Connection reset") }
        assertFalse((classify(after(refused(), refused(), SocketTimeoutException("connect timed out"))) as NodeFailureException).mayHaveReachedNode)
        assertTrue((classify(after(refused(), lost())) as NodeFailureException).mayHaveReachedNode)
        assertTrue((classify(after(refused(), refused(), SocketTimeoutException("timeout"))) as NodeFailureException).mayHaveReachedNode)
        assertTrue((classify(IllegalStateException("wrapper", after(refused(), lost()))) as NodeFailureException).mayHaveReachedNode)
        assertTrue((classify(after(refused(), after(refused(), lost()))) as NodeFailureException).mayHaveReachedNode)
        // the route went away: before connecting it never arrived, under an open connection it may have
        assertFalse((classify(java.net.NoRouteToHostException("Host unreachable")) as NodeFailureException).mayHaveReachedNode)
        assertTrue((classify(java.net.SocketException("recvfrom failed: EHOSTUNREACH (No route to host)")) as NodeFailureException).mayHaveReachedNode)
    }
}
