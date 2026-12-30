package com.ecency.core.auth

import com.ecency.core.api.FakeTransport
import com.ecency.core.api.NODES
import com.ecency.core.api.broadcast.PostingGrant
import com.ecency.core.api.clientWith
import com.ecency.core.api.rpc.HiveRpcClient
import com.ecency.core.api.rpc.HttpResult
import com.ecency.core.app.AppTestKeys
import com.ecency.core.hive.KeyRole
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ChainAuthoritiesTest {
    @Test
    fun theConfirmedReadAsksHealthyNodesFirst() = runTest {
        val transport = FakeTransport { req ->
            if (req.node == NODES[0]) HttpResult(500, "")
            else FakeTransport.result(req, "[" + AppTestKeys.accountJson("alice") + "]")
        }
        val client = clientWith(transport)
        // the pool has learned node-a is down
        repeat(3) { client.health.recordFailure(NODES[0]) }
        val confirmed = RpcChainAccounts(client).confirmedAuthorities("alice")
        assertEquals("alice", confirmed?.username)
        assertFalse(NODES[0] in transport.sent.map { it.node }, "a node known to be down is not asked ahead of healthy ones")
    }

    /** A key is thrown away on this answer, so it takes two whole ones that name the same keys for every role. */
    @Test
    fun theConfirmedReadTakesTwoWholeRowsThatAgreeOnEveryRole() = runTest {
        val whole = AppTestKeys.accountJson("alice")
        val stranger = AppTestKeys.pub("bob", KeyRole.OWNER)
        val roles = mapOf("owner" to KeyRole.OWNER, "active" to KeyRole.ACTIVE, "posting" to KeyRole.POSTING, "memo_key" to KeyRole.MEMO)
        for ((field, role) in roles) {
            suspend fun read(odd: String): ChainAuthorities? {
                val transport = FakeTransport { req -> FakeTransport.result(req, "[" + (if (req.node == NODES[0]) odd else whole) + "]") }
                return RpcChainAccounts(clientWith(transport)).confirmedAuthorities("alice")
            }
            val other = whole.replace(AppTestKeys.pub("alice", role), stranger)
            assertTrue(assertFailsWith<UnconfirmedChainRead>(field) { read(other) }.disagree, field)
            // a row without the role is passed over: the two others agree
            val without = JsonObject(Json.parseToJsonElement(whole).jsonObject - field).toString()
            assertEquals(listOf(AppTestKeys.pub("alice", role)), read(without)?.keysFor(role), field)
        }
    }

    /** The account as [node] tells it: the names of its posting apps, or null for a server that is down. */
    private fun chain(vararg apps: Pair<String, List<String>?>) = FakeTransport { req ->
        apps.toMap()[req.node]?.let { FakeTransport.result(req, "[" + AppTestKeys.accountJson("alice", it) + "]") } ?: HttpResult(500, "")
    }

    private suspend fun apps(transport: FakeTransport, nodes: List<String> = NODES): List<String> =
        ChainAuthorities.fromJson(RpcChainAccounts(clientOver(transport, nodes)).confirmedRow("alice", PostingGrant::fingerprint))!!.postingAccountAuths

    private fun clientOver(transport: FakeTransport, nodes: List<String>) = HiveRpcClient(nodes, transport, readTimeoutMillis = 1_000, nowMillis = { 0L }, jitter = {})

    @Test
    fun aRowCountsOnceTwoHostsGiveTheSame() = runTest {
        val (a, b, c) = NODES
        val same = chain(a to listOf("peakd.app"), b to listOf("peakd.app"), c to listOf("peakd.app"))
        assertEquals(listOf("peakd.app"), apps(same))
        assertEquals(listOf(a, b), same.sent.map { it.node }, "two are enough")
        // one that tells something else does not stand in the way, wherever it comes
        for (odd in NODES) {
            val two = chain(*NODES.map { it to listOf(if (it == odd) "someone.else" else "peakd.app") }.toTypedArray())
            assertEquals(listOf("peakd.app"), apps(two), odd)
        }
        assertEquals(listOf("peakd.app"), apps(chain(a to null, b to listOf("peakd.app"), c to listOf("peakd.app"))), "a server that is down is passed over")
    }

    @Test
    fun noRowCountsOnOneHostsWord() = runTest {
        val (a, b, c) = NODES
        val each = assertFailsWith<UnconfirmedChainRead> { apps(chain(a to listOf("one"), b to listOf("two"), c to listOf("three"))) }
        assertTrue(each.disagree)
        val alone = assertFailsWith<UnconfirmedChainRead> { apps(chain(a to listOf("one"), b to null, c to null)) }
        assertFalse(alone.disagree, "nobody said otherwise: the others could not be asked")
        // the same host under two addresses is one host
        val twice = listOf("https://node-a.example", "https://node-a.example/rpc", "https://node-b.example")
        assertFailsWith<UnconfirmedChainRead> { apps(chain(twice[0] to listOf("one"), twice[1] to listOf("one"), twice[2] to listOf("two")), twice) }
    }

    @Test
    fun aRowThatCannotBeReadIsNoAnswer() = runTest {
        val bare = FakeTransport { req ->
            FakeTransport.result(req, if (req.node == NODES[2]) "[" + AppTestKeys.accountJson("alice") + "]" else """[{"name":"alice"}]""")
        }
        assertFalse(assertFailsWith<UnconfirmedChainRead> { apps(bare) }.disagree, "two rows without an authority do not agree on anything")
        val nobody = FakeTransport { req -> FakeTransport.result(req, "[]") }
        assertFailsWith<UnconfirmedChainRead> { apps(nobody) }
    }
}
