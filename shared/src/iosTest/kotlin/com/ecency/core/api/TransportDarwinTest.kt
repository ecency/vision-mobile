package com.ecency.core.api

import com.ecency.core.api.rpc.EndedReplies
import com.ecency.core.api.rpc.HiveRpcClient
import com.ecency.core.api.rpc.KtorTransport
import com.ecency.core.api.rpc.NodeFailureException
import com.ecency.core.api.rpc.ResponseTooLargeException
import com.ecency.core.auth.AuthHttpRequest
import com.ecency.core.auth.KtorAuthHttp
import io.ktor.client.engine.darwin.KtorNSURLSessionDelegate
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.ULongVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import platform.Foundation.NSMutableData
import platform.Foundation.NSURL
import platform.Foundation.NSURLCache
import platform.Foundation.NSURLRequest
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionTaskStateSuspended
import platform.Foundation.dataTaskWithURL
import platform.Foundation.dataWithLength
import platform.posix.AF_INET
import platform.posix.SOCK_STREAM
import platform.posix.SOL_SOCKET
import platform.posix.SO_NOSIGPIPE
import platform.posix.accept
import platform.posix.bind
import platform.posix.close
import platform.posix.getsockname
import platform.posix.listen
import platform.posix.recv
import platform.posix.send
import platform.posix.setsockopt
import platform.posix.sockaddr_in
import platform.posix.socket
import platform.posix.socklen_tVar
import platform.zlib.Z_BEST_SPEED
import platform.zlib.Z_OK
import platform.zlib.compress2
import platform.zlib.compressBound
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The real Ktor/NSURLSession transport against a local socket (no external network), as TransportJvmTest for OkHttp. */
@OptIn(ExperimentalForeignApi::class, DelicateCoroutinesApi::class)
class TransportDarwinTest {
    private val mb = 1024 * 1024

    /** Reads the request of one connection and lets [answer] write the reply; its `send` is false once the client hung up. */
    private fun localServer(answer: (send: (ByteArray) -> Boolean) -> Unit): String = memScoped {
        val server = socket(AF_INET, SOCK_STREAM, 0)
        val address = alloc<sockaddr_in>()
        val size = alloc<socklen_tVar>().apply { value = sizeOf<sockaddr_in>().convert() }
        address.sin_len = sizeOf<sockaddr_in>().convert()
        address.sin_family = AF_INET.convert()
        address.sin_port = 0u
        address.sin_addr.s_addr = 0x0100007Fu // 127.0.0.1, in network order
        assertEquals(0, bind(server, address.ptr.reinterpret(), size.value))
        assertEquals(0, listen(server, 1))
        assertEquals(0, getsockname(server, address.ptr.reinterpret(), size.ptr))
        val port = address.sin_port.toInt()
        GlobalScope.launch(Dispatchers.Default) {
            val client = accept(server, null, null)
            close(server)
            // writing to a client that hung up is an error, not the end of the process
            memScoped { setsockopt(client, SOL_SOCKET, SO_NOSIGPIPE, alloc<IntVar>().apply { value = 1 }.ptr, sizeOf<IntVar>().convert()) }
            ByteArray(64 * 1024).usePinned { recv(client, it.addressOf(0), (64 * 1024).convert(), 0) }
            answer { bytes ->
                bytes.usePinned {
                    var at = 0
                    while (at < bytes.size) at += send(client, it.addressOf(at), (bytes.size - at).convert(), 0).toInt().takeIf { n -> n > 0 } ?: break
                    at == bytes.size
                }
            }
            close(client)
        }
        "http://127.0.0.1:${((port and 0xFF) shl 8) or (port shr 8)}"
    }

    private suspend fun broadcastTo(url: String) =
        HiveRpcClient(listOf(url), KtorTransport()).broadcast("condenser_api.broadcast_transaction", JsonArray(emptyList()), Long.MAX_VALUE)

    @Test
    fun aReplyPastTheLimitIsGivenUpOnTheWay() = runBlocking<Unit> {
        val sent = MutableStateFlow(0)
        val long = localServer { send ->
            send("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n".encodeToByteArray())
            val piece = "100000\r\n".encodeToByteArray() + ByteArray(mb) { 'x'.code.toByte() } + "\r\n".encodeToByteArray()
            while (sent.value < 256 && send(piece)) sent.value++
            send("0\r\n\r\n".encodeToByteArray())
        }
        assertIs<ResponseTooLargeException>(runCatching { KtorTransport().post(long, "{}") }.exceptionOrNull())
        assertTrue(sent.value < 256, "all of it was sent")

        // NSURLSession unpacks by itself: what counts is what comes out
        val plain = ByteArray(20 * mb)
        val packed = memScoped {
            val size = alloc<ULongVar>().apply { value = compressBound(plain.size.convert()) }
            val room = ByteArray(size.value.toInt())
            assertEquals(Z_OK, plain.usePinned { from -> room.usePinned { to -> compress2(to.addressOf(0).reinterpret(), size.ptr, from.addressOf(0).reinterpret(), plain.size.convert(), Z_BEST_SPEED) } })
            room.copyOf(size.value.toInt())
        }
        val small = localServer { send -> send("HTTP/1.1 200 OK\r\nContent-Encoding: deflate\r\nContent-Length: ${packed.size}\r\n\r\n".encodeToByteArray() + packed) }
        assertIs<ResponseTooLargeException>(runCatching { KtorTransport().post(small, "{}") }.exceptionOrNull())
    }

    @Test
    fun theSessionEndsATaskWhoseReplyIsPastTheLimit() {
        val session = NSURLSession.sharedSession
        val replies = EndedReplies(KtorNSURLSessionDelegate(), maxBytes = 10)
        fun bytes(n: Int) = NSMutableData.dataWithLength(n.convert())!!
        val long = session.dataTaskWithURL(NSURL(string = "http://127.0.0.1"))
        val other = session.dataTaskWithURL(NSURL(string = "http://127.0.0.1"))
        replies.URLSession(session, long, didReceiveData = bytes(10))
        assertEquals(NSURLSessionTaskStateSuspended, long.state, "the limit itself is no end")
        replies.URLSession(session, other, didReceiveData = bytes(10))
        assertEquals(NSURLSessionTaskStateSuspended, other.state, "each reply has its own count")
        replies.URLSession(session, long, didReceiveData = bytes(1))
        assertNotEquals(NSURLSessionTaskStateSuspended, long.state)
    }

    @Test
    fun aReplyComesWholeAndARedirectIsNotFollowed() = runBlocking<Unit> {
        val body = "{\"a\":\"\u00E9\"}"
        val ok = localServer { send -> send("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nX-Test: a\r\nContent-Length: ${body.encodeToByteArray().size}\r\n\r\n$body".encodeToByteArray()) }
        val result = KtorAuthHttp().send(AuthHttpRequest("GET", ok))
        assertEquals(Triple(200, body, "a"), Triple(result.status, result.body, result.headers["x-test"]))
        val moved = localServer { send -> send("HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1:1/elsewhere\r\nContent-Length: 0\r\n\r\n".encodeToByteArray()) }
        assertEquals(302, assertIs<EcencyHttpException>(runCatching { KtorAuthHttp().send(AuthHttpRequest("GET", moved)) }.exceptionOrNull()).status)
    }

    @Test
    fun anAnswerIsNotKeptByTheSystem() = runBlocking<Unit> {
        val url = localServer { send -> send("HTTP/1.1 200 OK\r\nCache-Control: max-age=600\r\nContent-Length: 2\r\n\r\n{}".encodeToByteArray()) }
        assertEquals("{}", KtorAuthHttp().send(AuthHttpRequest("GET", url)).body)
        // the system writes an answer to its store a moment after it came
        delay(1_000)
        assertNull(NSURLCache.sharedURLCache.cachedResponseForRequest(NSURLRequest(uRL = NSURL(string = url))))
    }

    @Test
    fun aBroadcastIsInDoubtOnceItCouldArrive() = runBlocking<Unit> {
        val breaksOff = localServer { send -> send("HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\n{\"jsonrpc\"".encodeToByteArray()) }
        val lost = assertIs<NodeFailureException>(runCatching { broadcastTo(breaksOff) }.exceptionOrNull())
        assertTrue(lost.mayHaveReachedNode, "${lost.message}")
        val refused = assertIs<NodeFailureException>(runCatching { broadcastTo("http://127.0.0.1:1") }.exceptionOrNull())
        assertEquals(false, refused.mayHaveReachedNode, "${refused.message}")
    }
}
