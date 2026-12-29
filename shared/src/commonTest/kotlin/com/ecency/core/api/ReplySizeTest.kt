package com.ecency.core.api

import com.ecency.core.api.ecency.KtorImageUploadTransport
import com.ecency.core.api.ecency.UploadFile
import com.ecency.core.api.rpc.HttpResult
import com.ecency.core.api.rpc.KtorTransport
import com.ecency.core.api.rpc.ResponseTooLargeException
import com.ecency.core.api.rpc.readAtMost
import com.ecency.core.auth.AuthHttpRequest
import com.ecency.core.auth.KtorAuthHttp
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.close
import io.ktor.utils.io.writeFully
import io.ktor.utils.io.writer
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A reply is read up to its limit. */
class ReplySizeTest {
    private val mb = 1024 * 1024

    /** A reply of 64 MB, sent for as long as somebody reads it; [taken] counts what was. */
    private class LongReply {
        val taken = MutableStateFlow(0)

        @OptIn(DelicateCoroutinesApi::class)
        fun open(): ByteReadChannel = GlobalScope.writer {
            val piece = ByteArray(64 * 1024) { 'x'.code.toByte() }
            repeat(1_024) {
                channel.writeFully(piece)
                channel.flush()
                taken.value += piece.size
            }
        }.channel
    }

    private fun client(reply: LongReply) = HttpClient(MockEngine { respond(reply.open(), HttpStatusCode.OK) })

    @Test
    fun aReplyIsReadUpToTheLimitAndNoFurther() = runBlocking<Unit> {
        val calls: List<Triple<String, Int, suspend (HttpClient) -> Unit>> = listOf(
            Triple("a node", 16 * mb) { c -> KtorTransport(c).post("https://node.example", "{}") },
            Triple("a server that is not ours", 16 * mb) { c -> KtorAuthHttp(c).send(AuthHttpRequest("GET", "https://other.example/list")) },
            Triple("Ecency", 32 * mb) { c -> KtorAuthHttp(c).send(AuthHttpRequest("GET", "https://ecency.com/private-api/drafts")) },
            Triple("the image host", 16 * mb) { c -> KtorImageUploadTransport(c).upload("https://images.ecency.com/hs", "Bearer x", UploadFile(byteArrayOf(1), "a.jpg", "image/jpeg")) { _, _ -> } },
        )
        for ((server, limit, call) in calls) {
            val reply = LongReply()
            val failure = runCatching { call(client(reply)) }.exceptionOrNull()
            // the pieces on their way when the reading stopped are the rest
            assertTrue(reply.taken.value in limit - mb..limit + 4 * mb, "$server: ${reply.taken.value / mb} MB were read, the failure: $failure")
            assertIs<ResponseTooLargeException>(failure?.let { if (it is EcencyHttpException) it.cause else it }, server)
        }
    }

    @Test
    fun aReplyOfVeryManyValuesIsGivenUp() = runBlocking<Unit> {
        val many = "[" + "0,".repeat(2 * mb) + "0]"
        val client = HttpClient(MockEngine { respond(many, HttpStatusCode.OK) })
        assertIs<ResponseTooLargeException>(runCatching { KtorTransport(client).post("https://node.example", "{}").status }.exceptionOrNull())
        val e = assertIs<EcencyHttpException>(runCatching { KtorAuthHttp(client).send(AuthHttpRequest("GET", "https://other.example/list")).status }.exceptionOrNull())
        assertEquals(0, e.status, "no usable answer, as a connection that broke")
    }

    private suspend fun brokenOff() = ByteChannel().apply {
        writeFully("{\"id\":1}".encodeToByteArray())
        flush()
        close(IOException("connection reset"))
    }

    @Test
    fun theStartOfAReplyThatBrokeOffIsNotTakenForAllOfIt() = runBlocking<Unit> {
        val read = runCatching { brokenOff().readAtMost(1_000) }
        assertTrue(read.isFailure, "read as a whole reply: '${read.getOrNull()?.decodeToString()}'")
        val calls: Map<String, suspend (HttpClient) -> HttpResult> = mapOf(
            "a node" to { c -> KtorTransport(c).post("https://node.example", "{}") },
            "Ecency" to { c -> KtorAuthHttp(c).send(AuthHttpRequest("POST", "https://ecency.com/private-api/drafts-add", body = "{}")) },
            "the image host" to { c -> KtorImageUploadTransport(c).upload("https://images.ecency.com/hs", "Bearer x", UploadFile(byteArrayOf(1), "a.jpg", "image/jpeg")) { _, _ -> } },
        )
        for ((server, call) in calls) {
            val outcome = runCatching { call(HttpClient(MockEngine { respond(brokenOff(), HttpStatusCode.OK) })) }
            assertTrue(outcome.isFailure, "$server: ${outcome.getOrNull()}")
        }
    }

    @Test
    fun theLongestDiscussionsAndDraftListsComeWhole() = runBlocking<Unit> {
        val votes = (1..30).joinToString(",") { """{"voter":"some-voter-$it","rshares":1234567890}""" }
        // the commas, brackets and quotes of the texts are no values
        val text = "Some words, a 6\\\" screen, a [link](https://ecency.com/@a/b), a comma here and there. ".repeat(25)
        val comment = """{"author":"a","permlink":"b","body":"$text","path":"C:\\","json_metadata":{"tags":["a","b","c"],"app":"ecency","image":["c"]},${(1..45).joinToString(",") { "\"field$it\":$it" }},"active_votes":[$votes]}"""
        // more comments than a post gets, each with thirty votes
        val discussion = "{" + (1..2_000).joinToString(",") { "\"a/b-$it\":$comment" } + "}"
        assertTrue(discussion.length > 7 * mb, "${discussion.length}")
        val answered = KtorTransport(HttpClient(MockEngine { respond(discussion, HttpStatusCode.OK) })).post("https://node.example", "{}")
        assertTrue(answered.body == discussion)
        // every draft of an account in one list, with its whole text
        val drafts = "[" + (1..400).joinToString(",") { """{"_id":"$it","body":"${text.repeat(28)}"}""" } + "]"
        assertTrue(drafts.length > 16 * mb, "${drafts.length}")
        assertTrue(KtorAuthHttp(HttpClient(MockEngine { respond(drafts, HttpStatusCode.OK) })).send(AuthHttpRequest("GET", "https://ecency.com/private-api/drafts")).body == drafts)
    }

    @Test
    fun theTextOfAReplyIsReadInItsOwnCharset() = runBlocking<Unit> {
        val latin = byteArrayOf('"'.code.toByte(), 0xE9.toByte(), '"'.code.toByte())
        val client = HttpClient(MockEngine { respond(ByteReadChannel(latin), HttpStatusCode.OK, headersOf("Content-Type", "application/json; charset=ISO-8859-1")) })
        assertEquals("\"\u00E9\"", KtorAuthHttp(client).send(AuthHttpRequest("GET", "https://other.example/list")).body)
        val plain = HttpClient(MockEngine { respond("\"\u00E9\u4F60\uD83D\uDE00\"", HttpStatusCode.OK, headersOf("Content-Type", "application/json")) })
        assertEquals("\"\u00E9\u4F60\uD83D\uDE00\"", KtorAuthHttp(plain).send(AuthHttpRequest("GET", "https://other.example/list")).body)
        assertEquals("\"\u00E9\u4F60\uD83D\uDE00\"", KtorTransport(plain).post("https://node.example", "{}").body)
    }
}
