package com.ecency.core.api

import com.ecency.core.api.rpc.AllNodesFailedException
import com.ecency.core.api.rpc.HiveNodes
import com.ecency.core.api.rpc.HiveRpcClient
import com.ecency.core.api.rpc.HttpResult
import com.ecency.core.api.rpc.NodeFailureException
import com.ecency.core.api.rpc.RpcErrorException
import com.ecency.core.api.rpc.RpcTimeoutException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class HiveRpcClientTest {
    private val ok = """{"head_block_number":1}"""

    @Test
    fun requestBodyIsJsonRpc20WithParamsInOrder() = runTest {
        val transport = FakeTransport { FakeTransport.result(it, ok) }
        clientWith(transport).call("condenser_api.get_accounts", buildJsonArray { add(buildJsonArray { add(JsonPrimitive("alice")) }) })
        assertEquals(
            """{"jsonrpc":"2.0","method":"condenser_api.get_accounts","params":[["alice"]],"id":1}""",
            transport.sent.single().body,
        )
        assertEquals(NODES[0], transport.sent.single().node)
    }

    @Test
    fun failsOverOnHttp5xx429NetworkErrorAndGarbage() = runTest {
        val failures = ArrayDeque(
            listOf<suspend (Sent) -> HttpResult>(
                { HttpResult(503, "<html>down</html>") },
                { HttpResult(429, "slow down") },
                { throw IllegalStateException("connection reset") },
                { HttpResult(200, "<html>cloudflare</html>") },
            ),
        )
        val pool = listOf("https://n1.example", "https://n2.example", "https://n3.example", "https://n4.example", "https://n5.example")
        val transport = FakeTransport { req -> failures.removeFirstOrNull()?.invoke(req) ?: FakeTransport.result(req, ok) }
        val client = HiveRpcClient(pool, transport, readTimeoutMillis = 1_000, jitter = {})
        val result = client.call("condenser_api.get_dynamic_global_properties")
        assertEquals(ok, result.toString())
        assertEquals(pool, transport.sent.map { it.node })
        // the rate-limited node goes to the back; one failure of any other kind demotes nothing yet (SDK)
        client.call("condenser_api.get_dynamic_global_properties")
        assertEquals("https://n1.example", transport.sent.last().node)
        assertEquals(listOf("https://n1.example", "https://n3.example", "https://n4.example", "https://n5.example", "https://n2.example"), client.health.orderedNodes(pool, "condenser_api", probe = false))
    }

    @Test
    fun failsOverOnMismatchedIdAndNodeLevelRpcErrors() = runTest {
        var n = 0
        val transport = FakeTransport { req ->
            when (n++) {
                0 -> HttpResult(200, """{"jsonrpc":"2.0","result":{},"id":999}""")
                1 -> FakeTransport.error(req, -32603, "Internal Error")
                else -> FakeTransport.result(req, ok)
            }
        }
        clientWith(transport).call("bridge.get_post")
        assertEquals(NODES, transport.sent.map { it.node })
    }

    @Test
    fun applicationRpcErrorIsThrownWithoutFailover() = runTest {
        val transport = FakeTransport { FakeTransport.error(it, -32602, "Invalid parameters: limit") }
        val e = assertFailsWith<RpcErrorException> { clientWith(transport).call("bridge.get_ranked_posts") }
        assertEquals(-32602, e.code)
        assertEquals(1, transport.sent.size)
    }

    @Test
    fun allNodesFailingReportsEveryAttemptAfterTwoRounds() = runTest {
        val transport = FakeTransport { HttpResult(502, "bad gateway") }
        val e = assertFailsWith<AllNodesFailedException> { clientWith(transport).call("bridge.get_post") }
        // SDK retry 5: six attempts, the second round over the pool after every node was tried once
        assertEquals(6, e.failures.size)
        assertTrue(e.failures.all { it is NodeFailureException })
        assertEquals(NODES + NODES, transport.sent.map { it.node })
    }

    @Test
    fun nodeLevelRpcErrorOnEveryNodeSurfacesTheRpcError() = runTest {
        val transport = FakeTransport { FakeTransport.error(it, -32003, "Assert Exception") }
        assertFailsWith<RpcErrorException> { clientWith(transport).call("bridge.get_post") }
        assertEquals(6, transport.sent.size)
    }

    @Test
    fun slowNodeTimesOutAndTheNextNodeAnswers() = runTest {
        val transport = FakeTransport { req ->
            if (req.node == NODES[0]) delay(60_000)
            FakeTransport.result(req, ok)
        }
        val client = clientWith(transport)
        client.call("condenser_api.get_dynamic_global_properties")
        assertEquals(listOf(NODES[0], NODES[1]), transport.sent.map { it.node })
        // Virtual time: one read timeout (1 s) was spent on the slow node, not its full 60 s.
        assertEquals(1_000, testScheduler.currentTime)
    }

    @Test
    fun timeoutsOnEveryNodeAreReported() = runTest {
        val transport = FakeTransport { awaitCancellation() }
        val e = assertFailsWith<AllNodesFailedException> { clientWith(transport).call("bridge.get_post") }
        assertTrue(e.failures.all { it is RpcTimeoutException })
        // with a frozen clock only the retry count ends it (the wall-clock budget has its own test)
        assertEquals(6_000, testScheduler.currentTime)
    }

    @Test
    fun cancellingTheCallerCancelsTheRequestWithoutFailover() = runTest {
        val started = CompletableDeferred<Unit>()
        var cancelled = false
        val transport = FakeTransport {
            started.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                cancelled = true
            }
        }
        val job = async { clientWith(transport).call("bridge.get_post") }
        started.await()
        job.cancelAndJoin()
        assertTrue(cancelled)
        assertTrue(job.isCancelled)
        assertEquals(1, transport.sent.size)
    }

    @Test
    fun duplicateNodesAreDroppedAndTheOnceStrippingNodesServeAgain() {
        val sanitized = HiveNodes.sanitize(
            listOf("https://api.hive.blog/", "https://techcoderx.com", "https://API.hive.blog", " https://anyx.io "),
        )
        assertEquals(listOf("https://api.hive.blog", "https://techcoderx.com", "https://anyx.io"), sanitized)
        // SDK 2.9.6: they serve account metadata in full again, listed last
        assertEquals(listOf("https://techcoderx.com", "https://hiveapi.actifit.io"), HiveNodes.DEFAULT.takeLast(2))
        assertEquals(listOf("https://hiveapi.actifit.io"), HiveRpcClient(listOf("https://hiveapi.actifit.io"), FakeTransport { error("unused") }).nodes)
    }

    @Test
    fun broadcastNeverFailsOverAfterAChainRejection() = runTest {
        val transport = FakeTransport { FakeTransport.error(it, -32003, "missing required posting authority") }
        assertFailsWith<RpcErrorException> {
            clientWith(transport).broadcast("condenser_api.broadcast_transaction", buildJsonArray {}, Long.MAX_VALUE)
        }
        assertEquals(1, transport.sent.size)
    }

    @Test
    fun broadcastFailsOverOnNodeErrorsButTriesEachNodeOnce() = runTest {
        val transport = FakeTransport { HttpResult(503, "") }
        assertFailsWith<NodeFailureException> {
            clientWith(transport).broadcast("condenser_api.broadcast_transaction", buildJsonArray {}, Long.MAX_VALUE)
        }
        assertEquals(NODES, transport.sent.map { it.node })
    }

    @Test
    fun broadcastTimeoutFailsOverOnlyInsideTheWindow() = runTest {
        val slow = FakeTransport { awaitCancellation() }
        // Window already closed: the first timeout is final.
        val closed = clientWith(slow, now = { 10_000 })
        assertIs<RpcTimeoutException>(
            runCatching { closed.broadcast("condenser_api.broadcast_transaction", buildJsonArray {}, 5_000) }.exceptionOrNull(),
        )
        assertEquals(1, slow.sent.size)

        // Window open: the next node is tried.
        val second = FakeTransport { req -> if (req.node == NODES[0]) awaitCancellation() else FakeTransport.result(req, "{}") }
        clientWith(second, now = { 0 }).broadcast("condenser_api.broadcast_transaction", buildJsonArray {}, 5_000)
        assertEquals(listOf(NODES[0], NODES[1]), second.sent.map { it.node })
    }

    @Test
    fun anOuterTimeoutIsCancellationNotANodeFailure() = runTest {
        for (isBroadcast in listOf(false, true)) {
            val transport = FakeTransport { awaitCancellation() }
            val client = HiveRpcClient(NODES, transport, readTimeoutMillis = 10_000, broadcastTimeoutMillis = 10_000, nowMillis = { 0 })
            assertFailsWith<TimeoutCancellationException> {
                withTimeout(300) {
                    if (isBroadcast) client.broadcast("condenser_api.broadcast_transaction", buildJsonArray {}, Long.MAX_VALUE)
                    else client.call("bridge.get_post")
                }
            }
            assertEquals(1, transport.sent.size, "broadcast=$isBroadcast: no further nodes after the caller gave up")
        }
    }

    @Test
    fun broadcastConnectionBrokenMidRequestRespectsTheDeadline() = runTest {
        var now = 0L
        val transport = FakeTransport { req ->
            now += 50_000 // the request took long; the failover window (10 s) has passed
            if (req.node == NODES[0]) throw IllegalStateException("unexpected end of stream")
            FakeTransport.error(req, -32003, "transaction expired")
        }
        val client = clientWith(transport, now = { now })
        val e = assertFailsWith<NodeFailureException> {
            client.broadcast("condenser_api.broadcast_transaction", buildJsonArray {}, failoverUntilMillis = 10_000)
        }
        assertTrue(e.mayHaveReachedNode)
        assertEquals(listOf(NODES[0]), transport.sent.map { it.node }, "the next node would only say 'expired'")
    }

    @Test
    fun broadcastPreConnectionFailuresFailOverEvenPastTheDeadline() = runTest {
        val transport = FakeTransport { req ->
            if (req.node == NODES[0]) throw IllegalStateException("Failed to connect to node-a.example/10.0.0.1:443 (Connection refused)")
            FakeTransport.result(req, "{}")
        }
        clientWith(transport, now = { 1_000_000 }).broadcast("condenser_api.broadcast_transaction", buildJsonArray {}, failoverUntilMillis = 0)
        assertEquals(listOf(NODES[0], NODES[1]), transport.sent.map { it.node })
    }

    @Test
    fun deeplyNestedBodiesAreNodeFailuresNotStackOverflows() = runTest {
        val transport = FakeTransport { HttpResult(200, "[".repeat(100_000) + "]".repeat(100_000)) }
        val e = assertFailsWith<AllNodesFailedException> { clientWith(transport).call("bridge.get_post") }
        assertTrue(e.failures.all { it is NodeFailureException })
    }

    @Test
    fun concurrentCallsGetDistinctRequestIds() = runTest {
        val transport = FakeTransport { FakeTransport.result(it, "1") }
        val client = clientWith(transport)
        coroutineScope { repeat(200) { launch(Dispatchers.Default) { client.call("condenser_api.get_config") } } }
        assertEquals(200, transport.sent.map { it.id }.toSet().size)
    }

    @Test
    fun aBroadcastAnswerThatIsNotTheChainsVerdictMayHaveReachedTheNode() = runTest {
        val answers = listOf(
            HttpResult(500, ""), HttpResult(502, "<html>Bad Gateway</html>"), HttpResult(503, "down"),
            HttpResult(504, "<html>Gateway Timeout</html>"), HttpResult(200, "<html>ok</html>"), HttpResult(200, "{\"jsonrpc\":\"2.0\"}"),
        )
        for (answer in answers) {
            val transport = FakeTransport { answer }
            val e = assertFailsWith<NodeFailureException> {
                clientWith(transport, now = { 1_000_000 }).broadcast("condenser_api.broadcast_transaction", buildJsonArray {}, failoverUntilMillis = 0)
            }
            assertTrue(e.mayHaveReachedNode, "HTTP ${answer.status} ${answer.body}")
            assertEquals(1, transport.sent.size, "HTTP ${answer.status}: past the deadline no other node is asked")
        }
    }

    @Test
    fun anErrorOfTheProxyInFrontOfANodeIsNoVerdictOnABroadcast() = runTest {
        // a proxy's own errors: it may have passed the transaction on before it gave up
        val errors = listOf(
            -32603 to "Internal Error", 1000 to "Request Timeout", 1050 to "Response Timeout", 1100 to "Upstream response error",
            -32601 to "Method not found", -32602 to "Unable to parse endpoint data", -32000 to "Server error", 0 to "",
            // the request ran out of time there, not the transaction on the chain
            -32000 to "upstream request expired", 1000 to "Request expired",
        )
        for ((code, message) in errors) {
            val answer: (Sent) -> HttpResult = { FakeTransport.error(it, code, message, """{"error_id":"5f0e","request":"the same transaction"}""") }
            // the next node gets the same transaction
            val transport = FakeTransport { if (it.node == NODES[0]) answer(it) else FakeTransport.result(it, "{}") }
            clientWith(transport).broadcast("condenser_api.broadcast_transaction", buildJsonArray { add(JsonPrimitive("signed")) }, Long.MAX_VALUE)
            assertEquals(listOf(NODES[0], NODES[1]), transport.sent.map { it.node }, "$code $message")
            assertEquals(1, transport.sent.map { it.params.toString() }.toSet().size)
            // past the deadline no other node is asked, and the send stays in doubt
            val late = FakeTransport { answer(it) }
            val e = assertFailsWith<NodeFailureException>("$code $message") {
                clientWith(late, now = { 1_000_000 }).broadcast("condenser_api.broadcast_transaction", buildJsonArray {}, failoverUntilMillis = 0)
            }
            assertTrue(e.mayHaveReachedNode, "$code $message")
            assertEquals(1, late.sent.size)
        }
    }

    @Test
    fun hivedsOwnRefusalEndsABroadcastAtOnce() = runTest {
        val stack = """{"code":13,"name":"some new exception","stack":[{"context":{},"format":"","data":{}}]}"""
        val refusals = listOf(
            Triple(-32003, "Assert Exception:amount.amount > 0: Cannot transfer a negative amount", "null"),
            Triple(-32000, "missing required active authority:Missing Active Authority spike-voter", "null"),
            Triple(-32003, "Account: spike-voter has 12 RC, needs 3400 RC. Please wait to transact, or power up HIVE.", "null"),
            Triple(-32000, "Duplicate transaction check failed", "null"),
            Triple(-32000, "transaction expiration exception:(now < trx.expiration)", "null"),
            Triple(-32000, "transaction expiration exception", "null"),
            Triple(-32000, "transaction tapos exception", "null"),
            // an exception this app has no words for is still hived's: only its answers carry the exception's stack
            Triple(-32000, "some new exception:", stack),
        )
        for ((code, message, data) in refusals) {
            val transport = FakeTransport { FakeTransport.error(it, code, message, data) }
            val e = assertFailsWith<RpcErrorException>(message) {
                clientWith(transport).broadcast("condenser_api.broadcast_transaction", buildJsonArray {}, Long.MAX_VALUE)
            }
            assertEquals(message, e.rpcMessage)
            assertEquals(1, transport.sent.size, message)
        }
    }

    @Test
    fun aNullErrorBesideAResultIsAResult() = runTest {
        val transport = FakeTransport { HttpResult(200, """{"jsonrpc":"2.0","result":{"ok":1},"error":null,"id":${it.id}}""") }
        assertEquals("""{"ok":1}""", clientWith(transport).broadcast("condenser_api.broadcast_transaction", buildJsonArray {}, Long.MAX_VALUE).toString())
        assertEquals("""{"ok":1}""", clientWith(transport).call("condenser_api.get_config").toString())
        // null for both is still no reply
        val neither = FakeTransport { HttpResult(200, """{"jsonrpc":"2.0","error":null,"id":${it.id}}""") }
        assertFailsWith<AllNodesFailedException> { clientWith(neither).call("condenser_api.get_config") }
    }

    /** A node without the bridge v2 reads: hivemind's exact assert for each `_v2` method, the v1 post otherwise. */
    private fun v1OnlyNode(): FakeTransport = FakeTransport { req ->
        if (req.method.endsWith("_v2")) {
            val name = "bridge_api" + req.method.removePrefix("bridge.")
            FakeTransport.error(req, -32602, "Assert Exception:unknown method: $name", """{"code":10,"extension":{"assertion_expression":"unknown method: $name"}}""")
        } else {
            FakeTransport.result(req, Fixtures.entry("spike-author", "spike-post"))
        }
    }

    @Test
    fun aPostReadAsksV2ThenV1OnTheSameNodeAndRemembersIt() = runTest {
        // #3671 acceptance: the node lacks v2; the first read asks v2 then v1 on that node, the second v1 only
        val transport = v1OnlyNode()
        val client = clientWith(transport)
        val api = HiveApi(client)
        assertEquals("spike-post", api.post("spike-author", "spike-post", "spike-me")?.permlink)
        assertEquals(listOf(NODES[0] to "bridge.get_post_v2", NODES[0] to "bridge.get_post"), transport.sent.map { it.node to it.method })
        assertEquals("spike-post", api.post("spike-author", "spike-post", "spike-me")?.permlink)
        assertEquals(NODES[0] to "bridge.get_post", transport.sent.drop(2).single().let { it.node to it.method })
        // not a failure: no failover, nothing recorded against the node
        assertEquals(NODES, client.health.orderedNodes(NODES, "bridge", probe = false))
        assertTrue(client.health.isNodeHealthy(NODES[0], "bridge"))
    }

    @Test
    fun aFailingFallbackIsChargedToTheApiThatAnswered() = runTest {
        // no bridge.list_votes on the node, and its database_api answers 503: the bridge did not fail there
        val transport = FakeTransport { req ->
            when (req.method) {
                "bridge.list_votes" -> FakeTransport.error(req, -32602, "Assert Exception:unknown method: bridge_apilist_votes", """{"code":10,"extension":{"assertion_expression":"unknown method: bridge_apilist_votes"}}""")
                else -> com.ecency.core.api.rpc.HttpResult(503, "")
            }
        }
        val client = clientWith(transport)
        repeat(2) { runCatching { HiveApi(client).entryVotes("spike-author", "spike-post") } }
        assertTrue(NODES.all { client.health.isNodeHealthy(it, "bridge") }, "the bridge was never the one failing")
        assertTrue(NODES.any { !client.health.isNodeHealthy(it, com.ecency.core.api.rpc.NodeHealthTracker.apiOf("database_api.list_votes")) }, "the database api was")
    }

    @Test
    fun aNodeMarkedWithoutV2IsAskedForItAgainAfterHalfAnHour() = runTest {
        var now = 0L
        val transport = v1OnlyNode()
        // one node: the mark is about that node, and a pool would move the read to an unmarked one
        val api = HiveApi(HiveRpcClient(listOf(NODES[0]), transport, readTimeoutMillis = 1_000, nowMillis = { now }, jitter = {}))
        api.post("spike-author", "spike-post", "spike-me")
        // one answer marks the whole family: the feeds go to v1 at once
        api.rankedPosts(RankedSort.TRENDING)
        assertEquals("bridge.get_ranked_posts", transport.sent.last().method)
        now = 30 * 60_000L - 1
        api.post("spike-author", "spike-post", "spike-me")
        assertEquals("bridge.get_post", transport.sent.last().method)
        now = 30 * 60_000L
        val before = transport.sent.size
        api.post("spike-author", "spike-post", "spike-me")
        assertEquals(listOf("bridge.get_post_v2", "bridge.get_post"), transport.sent.drop(before).map { it.method })
    }

    @Test
    fun anEchoedAssertIsTheRequestsAnswerNotTheNodes() = runTest {
        // hivemind echoes params into its asserts: "internal" in a permlink must not read as a sick node
        val transport = FakeTransport { FakeTransport.error(it, -32602, "Assert Exception:Post spike-author/internal-notes does not exist") }
        val e = assertFailsWith<RpcErrorException> { clientWith(transport).call("bridge.get_post", buildJsonArray {}) }
        assertEquals(-32602, e.code)
        assertEquals(1, transport.sent.size)
    }
}
