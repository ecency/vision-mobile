package com.ecency.core.auth

import com.ecency.core.api.json.SafeJson
import com.ecency.core.hive.KeyRole
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HiveAuthTest {
    private val user = AuthGoldenVectors.USER
    private val key = AuthGoldenVectors.AUTH_KEY

    @Test
    fun payloadsMatchTheWrapper() {
        val challenge = HiveAuthChallenge("posting", AuthGoldenVectors.HIVE_AUTH_CHALLENGE)
        assertEquals(AuthGoldenVectors.AUTH_PAYLOAD, HiveAuthProtocol.authRequestPayload(challenge))
        assertEquals(AuthGoldenVectors.AUTH_PAYLOAD_NO_CHALLENGE, HiveAuthProtocol.authRequestPayload(null))
        // the wrapper's JSON.stringify({app, challenge, token}): the token last, an undefined challenge left out
        assertEquals(AuthGoldenVectors.AUTH_PAYLOAD_NO_CHALLENGE.dropLast(1) + ""","token":"has-token"}""", HiveAuthProtocol.authRequestPayload(null, "has-token"))
        val ops = Json.parseToJsonElement(AuthGoldenVectors.SIGN_OP).jsonArray
        assertEquals(AuthGoldenVectors.SIGN_PAYLOAD, HiveAuthProtocol.signRequestPayload(KeyRole.POSTING, ops, 1759800000999))
        assertEquals(AuthGoldenVectors.AUTH_LINK, HiveAuthProtocol.authLink(user, AuthGoldenVectors.AUTH_LINK_UUID, key))
        assertEquals("has://sign_req", HiveAuthProtocol.signLink())
        assertEquals(36, HiveAuthProtocol.newAuthKey().length)
    }

    @Test
    fun preferredSchemeAndNotConnectedErrors() {
        fun wait(s: String) = Json.parseToJsonElement(s).jsonObject
        assertEquals("waves", HiveAuthProtocol.preferredScheme(wait("""{"app":{"redirect":"waves://x"}}""")))
        assertEquals("has", HiveAuthProtocol.preferredScheme(wait("""{"hosts":["https://a","has://b"]}""")))
        assertEquals("waves", HiveAuthProtocol.preferredScheme(wait("""{"app":{"name":"Hive Waves"}}""")))
        assertEquals("has", HiveAuthProtocol.preferredScheme(wait("""{"app":{"name":"Hive Keychain"}}""")))
        assertNull(HiveAuthProtocol.preferredScheme(wait("""{"uuid":"x"}""")))
        assertTrue(HiveAuthProtocol.isNotConnectedError("Account has not been connected through HAS"))
        assertTrue(HiveAuthProtocol.isNotConnectedError("WebSocket is not open"))
        assertTrue(!HiveAuthProtocol.isNotConnectedError("user rejected"))
    }

    /** A relay double: [onSend] answers each sent JSON message by pushing replies. */
    private class FakeRelay(val onSend: FakeRelay.(JsonObject) -> Unit) : HasSocketFactory {
        val sent = mutableListOf<JsonObject>()
        var opened = 0
        var channel = Channel<String>(Channel.UNLIMITED)

        fun push(vararg pairs: Pair<String, Any?>) = say(channel, *pairs)

        /** On a connection of its own: what the relay has to say about a request goes where the request came from. */
        fun say(on: Channel<String>, vararg pairs: Pair<String, Any?>) {
            on.trySend(buildJsonObject { pairs.forEach { (k, v) -> when (v) { is Number -> put(k, v); is Boolean -> put(k, v); null -> Unit; else -> put(k, v.toString()) } } }.toString())
        }

        fun drop() {
            channel.close()
            channel = Channel(Channel.UNLIMITED)
        }

        /** Sockets the relay closed while nobody read them: a send on one fails, as on a closed websocket. */
        val closedIdle = mutableSetOf<Int>()

        /** When set, every send fails with it (after the socket may have taken the frame). */
        var failSend: Exception? = null

        /** Every send tried, failed ones included. */
        var attempts = 0

        /** How long closing a connection takes; on a dead network that can be long. */
        var closeMillis = 0L
        var closed = 0

        override suspend fun open(host: String): HasSocket {
            opened++
            val ch = channel
            val id = opened
            return object : HasSocket {
                override suspend fun send(text: String) {
                    attempts++
                    if (id in closedIdle) throw kotlinx.coroutines.channels.ClosedSendChannelException("socket closed")
                    failSend?.let { throw it }
                    val json = Json.parseToJsonElement(text).jsonObject
                    sent += json
                    onSend(json)
                }
                override val incoming: ReceiveChannel<String> = ch
                override suspend fun close() {
                    delay(closeMillis)
                    closed++
                    ch.close()
                    if (channel === ch) channel = Channel(Channel.UNLIMITED)
                }
            }
        }
    }

    private fun TestScope.client(relay: FakeRelay) = HiveAuthClient(relay, { testScheduler.currentTime })

    private fun decrypt(message: JsonObject, k: String = key) =
        Json.parseToJsonElement(CryptoJsCipher.decrypt(message["data"]!!.jsonPrimitive.content, k)).jsonObject

    @Test
    fun authenticateApproved() = runTest {
        val relay = FakeRelay { m ->
            if (m["cmd"]!!.jsonPrimitive.content == "auth_req") {
                push("cmd" to "connected", "timeout" to 30, "protocol" to 1)
                push("cmd" to "auth_wait", "uuid" to "u1", "expire" to 50_000)
                // A stray ack for another request and one that does not decrypt are ignored.
                push("cmd" to "auth_ack", "uuid" to "u0", "data" to CryptoJsCipher.encrypt("{}", key))
                push("cmd" to "auth_ack", "uuid" to "u1", "data" to CryptoJsCipher.encrypt("{}", "wrong-key"))
                push("cmd" to "auth_ack", "uuid" to "u1", "data" to CryptoJsCipher.encrypt("""{"token":"has-token","expire":9000000,"challenge":{"challenge":"sig","pubkey":"STMx"}}""", key))
            }
        }
        var link: String? = null
        val result = client(relay).authenticate(user, HiveAuthChallenge("posting", "text"), authKey = key) { link = it.link }
        assertEquals(HiveAuthSession(user, key, "has-token", 9_000_000), result.session)
        assertEquals("sig", result.challengeSignature)
        assertEquals("STMx", result.challengePublicKey)
        assertEquals(HiveAuthProtocol.authLink(user, "u1", key), link)
        val req = relay.sent.single()
        assertEquals(user, req["account"]!!.jsonPrimitive.content)
        assertEquals("text", decrypt(req)["challenge"]!!.jsonObject["challenge"]!!.jsonPrimitive.content)
        assertTrue(Base64.Default.decode(link!!.removePrefix("has://auth_req/")).decodeToString().contains(key))
    }

    /** A message nested too deep to be read is no message, from the relay or in the wallet's answer. */
    @Test
    fun aMessagePastTheReadersLimitIsIgnored() = runTest {
        val deep = "[".repeat(SafeJson.MAX_DEPTH) + "]".repeat(SafeJson.MAX_DEPTH)
        val relay = FakeRelay {
            channel.trySend("""{"cmd":"error","error":"boom","x":$deep}""")
            push("cmd" to "auth_wait", "uuid" to "u1", "expire" to 50_000)
            push("cmd" to "auth_ack", "uuid" to "u1", "data" to CryptoJsCipher.encrypt("""{"token":"deep","x":$deep}""", key))
            push("cmd" to "auth_ack", "uuid" to "u1", "data" to CryptoJsCipher.encrypt("""{"token":"has-token"}""", key))
        }
        assertEquals("has-token", runCatching { client(relay).authenticate(user, null, key) {}.session.token }.getOrElse { it.message })
    }

    @Test
    fun authenticateRejectedOnlyWithTheRightUuid() = runTest {
        val relay = FakeRelay {
            push("cmd" to "auth_wait", "uuid" to "u1", "expire" to 50_000)
            push("cmd" to "auth_nack", "uuid" to "u1", "data" to CryptoJsCipher.encrypt("not-the-uuid", key))
            push("cmd" to "auth_nack", "uuid" to "u1", "data" to CryptoJsCipher.encrypt("u1", key))
        }
        val e = assertFailsWith<AuthException.HiveAuth> { client(relay).authenticate(user, null, key) {} }
        assertEquals(AuthException.HiveAuth.Reason.REJECTED, e.reason)
    }

    @Test
    fun aNackThatDoesNotCarryTheUuidIsIgnored() = runTest {
        val relay = FakeRelay {
            push("cmd" to "auth_wait", "uuid" to "u1", "expire" to 50_000)
            push("cmd" to "auth_nack", "uuid" to "u1", "data" to CryptoJsCipher.encrypt("forged", key))
            push("cmd" to "auth_ack", "uuid" to "u1", "data" to CryptoJsCipher.encrypt("""{"expire":7}""", key))
        }
        assertEquals(7, client(relay).authenticate(user, null, key) {}.session.expiresAtMillis)
    }

    @Test
    fun authenticateExpiresAtTheRelayDeadline() = runTest {
        val relay = FakeRelay { push("cmd" to "auth_wait", "uuid" to "u1", "expire" to 5_000) }
        val e = assertFailsWith<AuthException.HiveAuth> { client(relay).authenticate(user, null, key) {} }
        assertEquals(AuthException.HiveAuth.Reason.EXPIRED, e.reason)
        assertEquals(5_000L, testScheduler.currentTime)
    }

    @Test
    fun noWaitWithinTheTimeoutExpires() = runTest {
        val relay = FakeRelay { }
        val e = assertFailsWith<AuthException.HiveAuth> { client(relay).authenticate(user, null, key) {} }
        assertEquals(AuthException.HiveAuth.Reason.EXPIRED, e.reason)
        assertEquals(HiveAuthProtocol.DEFAULT_TIMEOUT_MILLIS, testScheduler.currentTime)
    }

    @Test
    fun relayErrorsAreTyped() = runTest {
        val ops = Json.parseToJsonElement(AuthGoldenVectors.SIGN_OP).jsonArray
        val relay = FakeRelay { push("cmd" to "error", "error" to "Account has not been connected through HAS") }
        // the relay answered: its own reason, not a server that could not be reached
        assertEquals(AuthException.HiveAuth.Reason.NO_SESSION, assertFailsWith<AuthException.HiveAuth> { client(relay).authenticate(user, null, key) {} }.reason)
        assertEquals(AuthException.HiveAuth.Reason.NO_SESSION, assertFailsWith<AuthException.HiveAuth> { client(relay).broadcast(HiveAuthSession(user, key, null, 0), KeyRole.POSTING, ops) {} }.reason)
        val relay2 = FakeRelay {
            push("cmd" to "auth_wait", "uuid" to "u1", "expire" to 50_000)
            push("cmd" to "auth_err", "uuid" to "u1", "error" to "boom")
        }
        assertEquals(AuthException.HiveAuth.Reason.ERROR, assertFailsWith<AuthException.HiveAuth> { client(relay2).authenticate(user, null, key) {} }.reason)
    }

    /** A failed sign in leaves nothing in doubt; the same failure of a request to sign may. */
    @Test
    fun aFailureSaysWhetherItWasASignIn() = runTest {
        val ops = Json.parseToJsonElement(AuthGoldenVectors.SIGN_OP).jsonArray
        fun answers(vararg reply: Pair<String, Any?>) = FakeRelay { m ->
            val what = m["cmd"]!!.jsonPrimitive.content.removeSuffix("_req")
            push("cmd" to "${what}_wait", "uuid" to "u1", "expire" to testScheduler.currentTime + 1_000)
            if (reply.isNotEmpty()) push(*reply.map { (k, v) -> k to if (k == "cmd") "${what}_$v" else v }.toTypedArray())
        }
        val failing = listOf(
            AuthException.HiveAuth.Reason.EXPIRED to { answers() },
            AuthException.HiveAuth.Reason.REJECTED to { answers("cmd" to "nack", "uuid" to "u1", "data" to CryptoJsCipher.encrypt("u1", key)) },
            AuthException.HiveAuth.Reason.ERROR to { answers("cmd" to "err", "uuid" to "u1", "error" to CryptoJsCipher.encrypt("boom", key)) },
            AuthException.HiveAuth.Reason.NO_SESSION to { FakeRelay { push("cmd" to "error", "error" to "Account has not been connected through HAS") } },
            AuthException.HiveAuth.Reason.NOT_CONNECTED to { FakeRelay { }.also { it.closedIdle += listOf(1, 2) } },
        )
        for ((reason, relay) in failing) {
            val signIn = assertFailsWith<AuthException.HiveAuth> { client(relay()).authenticate(user, null, key) {} }
            assertEquals(reason, signIn.reason)
            assertTrue(signIn.signIn, "$reason")
            val send = assertFailsWith<AuthException.HiveAuth> { client(relay()).broadcast(HiveAuthSession(user, key, null, 0), KeyRole.POSTING, ops) {} }
            assertEquals(reason, send.reason)
            assertFalse(send.signIn, "$reason")
        }
    }

    @Test
    fun broadcastApprovedSendsEncryptedOps() = runTest {
        val relay = FakeRelay {
            push("cmd" to "sign_wait", "uuid" to "s1", "expire" to 50_000)
            push("cmd" to "sign_ack", "uuid" to "s1", "broadcast" to true, "data" to "txid-1")
        }
        val ops = Json.parseToJsonElement(AuthGoldenVectors.SIGN_OP).jsonArray
        var link: String? = null
        val r = client(relay).broadcast(HiveAuthSession(user, key, "has-token", 0), KeyRole.ACTIVE, ops) { link = it.link }
        assertEquals(HiveAuthSignResult("s1", true, "txid-1"), r)
        assertEquals("has://sign_req", link)
        val req = relay.sent.single()
        assertEquals("sign_req", req["cmd"]!!.jsonPrimitive.content)
        assertEquals("has-token", req["token"]!!.jsonPrimitive.content)
        val payload = decrypt(req)
        assertEquals("active", payload["key_type"]!!.jsonPrimitive.content)
        assertEquals(ops, payload["ops"])
    }

    /** #3703: the relay closed the socket while the client was idle: the next request goes out on a fresh one. */
    @Test
    fun aRequestOnASocketTheRelayClosedWhileIdleOpensAFreshOne() = runTest {
        var n = 0
        val relay = FakeRelay {
            n++
            push("cmd" to "sign_wait", "uuid" to "s$n", "expire" to 50_000)
            push("cmd" to "sign_ack", "uuid" to "s$n", "broadcast" to true, "data" to "txid-$n")
        }
        val ops = Json.parseToJsonElement(AuthGoldenVectors.SIGN_OP).jsonArray
        val c = client(relay)
        val session = HiveAuthSession(user, key, "has-token", 0)
        assertEquals("txid-1", c.broadcast(session, KeyRole.ACTIVE, ops) {}.txId)
        // closed while idle, its reader not told yet: the send fails before anything is queued; a new socket gets its own
        relay.closedIdle += relay.opened
        relay.channel = Channel(Channel.UNLIMITED)
        assertEquals("txid-2", c.broadcast(session, KeyRole.ACTIVE, ops) {}.txId)
        assertEquals(2, relay.opened)
        assertEquals(2, relay.sent.count { it["cmd"]!!.jsonPrimitive.content == "sign_req" }, "the request reached the relay once")
    }

    /** #3703 review: a socket whose reader saw the relay close it, while a send on it would still be accepted. */
    @Test
    fun aRequestOnASocketWhoseReaderEndedOpensAFreshOne() = runTest {
        var n = 0
        val relay = FakeRelay {
            n++
            push("cmd" to "sign_wait", "uuid" to "s$n", "expire" to 50_000)
            push("cmd" to "sign_ack", "uuid" to "s$n", "broadcast" to true, "data" to "txid-$n")
        }
        val ops = Json.parseToJsonElement(AuthGoldenVectors.SIGN_OP).jsonArray
        val c = client(relay)
        val session = HiveAuthSession(user, key, "has-token", 0)
        assertEquals("txid-1", c.broadcast(session, KeyRole.ACTIVE, ops) {}.txId)
        relay.drop()
        assertEquals("txid-2", c.broadcast(session, KeyRole.ACTIVE, ops) {}.txId)
        assertEquals(2, relay.opened)
        assertEquals(2, relay.sent.count { it["cmd"]!!.jsonPrimitive.content == "sign_req" }, "never sent into the closed socket")
    }

    /** #3707 review: a send that fails for another reason may have reached the relay: it is not sent again. */
    @Test
    fun aSendThatFailsForAnotherReasonIsNotSentAgain() = runTest {
        val relay = FakeRelay { }
        relay.failSend = IllegalStateException("write failed midway")
        val ops = Json.parseToJsonElement(AuthGoldenVectors.SIGN_OP).jsonArray
        assertFailsWith<Exception> { client(relay).broadcast(HiveAuthSession(user, key, "has-token", 0), KeyRole.ACTIVE, ops) {} }
        assertEquals(1, relay.opened, "no second socket")
        assertEquals(1, relay.attempts, "one send: the frame may have reached the relay")
    }

    @Test
    fun broadcastFailures() = runTest {
        val ops = Json.parseToJsonElement(AuthGoldenVectors.SIGN_OP).jsonArray
        val nack = FakeRelay {
            push("cmd" to "sign_wait", "uuid" to "s1", "expire" to 50_000)
            push("cmd" to "sign_nack", "uuid" to "s1", "data" to CryptoJsCipher.encrypt("s1", key))
        }
        assertEquals(AuthException.HiveAuth.Reason.REJECTED, assertFailsWith<AuthException.HiveAuth> { client(nack).broadcast(HiveAuthSession(user, key, null, 0), KeyRole.POSTING, ops) {} }.reason)
        val err = FakeRelay {
            push("cmd" to "sign_wait", "uuid" to "s1", "expire" to 50_000)
            push("cmd" to "sign_err", "uuid" to "s1", "error" to CryptoJsCipher.encrypt("insufficient RC", key))
        }
        val e = assertFailsWith<AuthException.HiveAuth> { client(err).broadcast(HiveAuthSession(user, key, null, 0), KeyRole.POSTING, ops) {} }
        assertTrue(e.message!!.contains("insufficient RC"))
        // An expired session fails before anything is sent.
        val idle = FakeRelay { }
        kotlinx.coroutines.delay(10)
        val expired = assertFailsWith<AuthException.HiveAuth> { client(idle).broadcast(HiveAuthSession(user, key, null, 1), KeyRole.POSTING, ops) {} }
        assertEquals(AuthException.HiveAuth.Reason.SESSION_EXPIRED, expired.reason)
        assertTrue(idle.sent.isEmpty())
    }

    @Test
    fun anAckThatWasNotBroadcastIsAFailure() = runTest {
        val ops = Json.parseToJsonElement(AuthGoldenVectors.SIGN_OP).jsonArray
        for (flag in listOf<Boolean?>(false, null)) {
            val relay = FakeRelay {
                push("cmd" to "sign_wait", "uuid" to "s1", "expire" to 50_000)
                push("cmd" to "sign_ack", "uuid" to "s1", "broadcast" to flag, "data" to "signed-only")
            }
            val e = assertFailsWith<AuthException.HiveAuth>("broadcast=$flag") {
                client(relay).broadcast(HiveAuthSession(user, key, null, 0), KeyRole.ACTIVE, ops) {}
            }
            assertEquals("Transaction Failed", com.ecency.core.app.AppError.from(e, "test.where").message, "broadcast=$flag")
        }
    }

    @Test
    fun aSignNackThatDoesNotCarryTheUuidIsIgnored() = runTest {
        val ops = Json.parseToJsonElement(AuthGoldenVectors.SIGN_OP).jsonArray
        val relay = FakeRelay {
            push("cmd" to "sign_wait", "uuid" to "s1", "expire" to 50_000)
            push("cmd" to "sign_nack", "uuid" to "s1")
            push("cmd" to "sign_nack", "uuid" to "s1", "data" to CryptoJsCipher.encrypt("s1", "another-key"))
            push("cmd" to "sign_ack", "uuid" to "s1", "broadcast" to true)
        }
        assertTrue(client(relay).broadcast(HiveAuthSession(user, key, null, 0), KeyRole.POSTING, ops) {}.broadcast)
    }

    @Test
    fun aTimedOutRequestDropsTheSocketAndItsLeftovers() = runTest {
        val ops = Json.parseToJsonElement(AuthGoldenVectors.SIGN_OP).jsonArray
        var first = true
        val relay = FakeRelay {
            if (first) {
                first = false
                // Never waits: the request times out. A late wait for it must not be taken by the next request.
                return@FakeRelay
            }
            push("cmd" to "sign_wait", "uuid" to "s2", "expire" to 500_000)
            push("cmd" to "sign_ack", "uuid" to "s2", "broadcast" to true)
        }
        val c = client(relay)
        assertEquals(AuthException.HiveAuth.Reason.EXPIRED, assertFailsWith<AuthException.HiveAuth> {
            c.broadcast(HiveAuthSession(user, key, null, 0), KeyRole.POSTING, ops) {}
        }.reason)
        relay.push("cmd" to "sign_wait", "uuid" to "stale", "expire" to 500_000)
        relay.drop()
        val r = c.broadcast(HiveAuthSession(user, key, null, 0), KeyRole.POSTING, ops) {}
        assertEquals("s2", r.uuid)
        assertEquals(2, relay.opened)
    }

    /**
     * The user closes a request right after it went out and makes the next one at once. What the relay still says about the
     * first one never counts for the second, which the wallet may be signing meanwhile.
     */
    @Test
    fun whatTheRelaySaysAboutACancelledRequestNeverCountsForTheNextOne() = runTest {
        val ops = Json.parseToJsonElement(AuthGoldenVectors.SIGN_OP).jsonArray
        fun message(kind: String, what: String, uuid: String): Array<Pair<String, Any?>> = when (what) {
            "wait" -> arrayOf("cmd" to "${kind}_wait", "uuid" to uuid, "expire" to 4_000_000)
            "refusal" -> arrayOf("cmd" to "${kind}_nack", "uuid" to uuid, "data" to CryptoJsCipher.encrypt(uuid, key))
            "yes" -> arrayOf("cmd" to "${kind}_ack", "uuid" to uuid, "broadcast" to true, "data" to CryptoJsCipher.encrypt("""{"expire":7}""", key))
            else -> arrayOf("cmd" to "error", "error" to "Account has not been connected through HAS")
        }
        // what the relay said before the user closed the first request, and what it says about it later
        val cases = listOf(
            emptyList<String>() to listOf("wait"), emptyList<String>() to listOf("wait", "refusal"), emptyList<String>() to listOf("no session"),
            listOf("wait") to listOf("refusal"), listOf("wait") to listOf("no session"),
        )
        val wrong = mutableListOf<String>()
        for (kind in listOf("sign", "auth")) for ((before, after) in cases) {
            val relay = FakeRelay { }
            val c = client(relay)
            /** The request the wallet answered. */
            suspend fun ask(): String {
                var waited = ""
                if (kind == "sign") c.broadcast(HiveAuthSession(user, key, null, 0), KeyRole.ACTIVE, ops) { waited = it.uuid } else c.authenticate(user, null, key) { waited = it.uuid }
                return waited
            }
            val first = launch { runCatching { ask() } }
            testScheduler.runCurrent()
            val connection = relay.channel
            before.forEach { relay.say(connection, *message(kind, it, "first")) }
            testScheduler.runCurrent()
            first.cancel()
            val second = async { runCatching { ask() } }
            testScheduler.runCurrent()
            after.forEach { relay.say(connection, *message(kind, it, "first")) }
            relay.push(*message(kind, "wait", "second"))
            relay.push(*message(kind, "yes", "second"))
            testScheduler.runCurrent()
            val got = if (second.isCompleted) second.await().getOrElse { it.toString() } else "still waiting"
            if (got != "second" || relay.sent.size != 2) wrong += "$kind: $before, closed, $after: $got"
        }
        assertEquals(emptyList(), wrong)
    }

    @Test
    fun aCancelledRequestClosesItsConnection() = runTest {
        val ops = Json.parseToJsonElement(AuthGoldenVectors.SIGN_OP).jsonArray
        val relay = FakeRelay { }
        relay.closeMillis = 100
        val request = launch { client(relay).broadcast(HiveAuthSession(user, key, null, 0), KeyRole.ACTIVE, ops) {} }
        testScheduler.runCurrent()
        request.cancel()
        request.join()
        assertEquals(1, relay.closed)
    }

    @Test
    fun aRequestCancelledBeforeItsTurnLeavesTheRunningOneAlone() = runTest {
        val ops = Json.parseToJsonElement(AuthGoldenVectors.SIGN_OP).jsonArray
        val relay = FakeRelay { }
        val c = client(relay)
        val running = async { c.broadcast(HiveAuthSession(user, key, null, 0), KeyRole.ACTIVE, ops) {} }
        testScheduler.runCurrent()
        val waiting = launch { c.broadcast(HiveAuthSession(user, key, null, 0), KeyRole.ACTIVE, ops) {} }
        testScheduler.runCurrent()
        waiting.cancel()
        testScheduler.runCurrent()
        relay.push("cmd" to "sign_wait", "uuid" to "s1", "expire" to 50_000)
        relay.push("cmd" to "sign_ack", "uuid" to "s1", "broadcast" to true)
        assertEquals("s1", running.await().uuid)
        assertEquals(1, relay.opened, "its connection stayed")
        assertEquals(1, relay.sent.size)
    }

    @Test
    fun aConnectionThatIsSlowToCloseHoldsTheNextRequestForAMomentOnly() = runTest {
        val ops = Json.parseToJsonElement(AuthGoldenVectors.SIGN_OP).jsonArray
        val relay = FakeRelay { }
        relay.closeMillis = 60_000
        val c = client(relay)
        val first = launch { c.broadcast(HiveAuthSession(user, key, null, 0), KeyRole.ACTIVE, ops) {} }
        testScheduler.runCurrent()
        first.cancel()
        relay.channel = Channel(Channel.UNLIMITED)
        val second = async { c.broadcast(HiveAuthSession(user, key, null, 0), KeyRole.ACTIVE, ops) {} }
        testScheduler.advanceTimeBy(1_001)
        assertEquals(2, relay.opened, "the second request is not on a connection of its own")
        relay.push("cmd" to "sign_wait", "uuid" to "s2", "expire" to 50_000)
        relay.push("cmd" to "sign_ack", "uuid" to "s2", "broadcast" to true)
        assertEquals("s2", second.await().uuid)
    }

    @Test
    fun leftoversOfAnEarlierRequestAreDiscarded() = runTest {
        val ops = Json.parseToJsonElement(AuthGoldenVectors.SIGN_OP).jsonArray
        var n = 0
        val relay = FakeRelay {
            n++
            if (n == 1) {
                push("cmd" to "sign_wait", "uuid" to "s1", "expire" to 50_000)
                push("cmd" to "sign_wait", "uuid" to "old", "expire" to 50_000)
                push("cmd" to "sign_ack", "uuid" to "s1", "broadcast" to true)
            } else {
                push("cmd" to "sign_wait", "uuid" to "s2", "expire" to 50_000)
                push("cmd" to "sign_ack", "uuid" to "s2", "broadcast" to true)
            }
        }
        val c = client(relay)
        assertEquals("s1", c.broadcast(HiveAuthSession(user, key, null, 0), KeyRole.POSTING, ops) {}.uuid)
        // The extra wait queued during the first request is not taken as the second request's wait.
        assertEquals("s2", c.broadcast(HiveAuthSession(user, key, null, 0), KeyRole.POSTING, ops) {}.uuid)
    }

    @Test
    fun aStaleWaitFromAnEarlierAuthenticateIsNotTakenByTheNextOne() = runTest {
        var n = 0
        val relay = FakeRelay {
            n++
            if (n == 1) {
                push("cmd" to "auth_wait", "uuid" to "u1", "expire" to 50_000)
                // a second wait arrives for the first request and stays queued after it finished
                push("cmd" to "auth_wait", "uuid" to "old", "expire" to 50_000)
                push("cmd" to "auth_ack", "uuid" to "u1", "data" to CryptoJsCipher.encrypt("""{"expire":1}""", key))
            } else {
                push("cmd" to "auth_wait", "uuid" to "u2", "expire" to 50_000)
                push("cmd" to "auth_ack", "uuid" to "u2", "data" to CryptoJsCipher.encrypt("""{"expire":2}""", key))
            }
        }
        val c = client(relay)
        assertEquals(1, c.authenticate(user, null, key) {}.session.expiresAtMillis)
        var waited: String? = null
        assertEquals(2, c.authenticate(user, null, key) { waited = it.uuid }.session.expiresAtMillis)
        assertEquals("u2", waited, "the new request waits on its own uuid")
    }

    @Test
    fun reattachesWhenTheSocketDrops() = runTest {
        val ops = Json.parseToJsonElement(AuthGoldenVectors.SIGN_OP).jsonArray
        val relay = FakeRelay { m ->
            when (m["cmd"]!!.jsonPrimitive.content) {
                "sign_req" -> {
                    push("cmd" to "sign_wait", "uuid" to "s1", "expire" to 50_000)
                    drop()
                }
                "attach_req" -> {
                    push("cmd" to "attach_ack", "uuid" to "s1")
                    push("cmd" to "sign_ack", "uuid" to "s1", "broadcast" to true)
                }
            }
        }
        val r = client(relay).broadcast(HiveAuthSession(user, key, null, 0), KeyRole.POSTING, ops) {}
        assertTrue(r.broadcast)
        assertEquals(2, relay.opened)
        assertEquals(listOf("sign_req", "attach_req"), relay.sent.map { it["cmd"]!!.jsonPrimitive.content })
    }

    /** #3701: a reattach refused after the request reached the relay may have been signed: not "never connected". */
    @Test
    fun failedAttachIsConnectionLost() = runTest {
        val ops = Json.parseToJsonElement(AuthGoldenVectors.SIGN_OP).jsonArray
        val relay = FakeRelay { m ->
            when (m["cmd"]!!.jsonPrimitive.content) {
                "sign_req" -> { push("cmd" to "sign_wait", "uuid" to "s1", "expire" to 50_000); drop() }
                "attach_req" -> push("cmd" to "attach_nack", "uuid" to "s1")
            }
        }
        val e = assertFailsWith<AuthException.HiveAuth> { client(relay).broadcast(HiveAuthSession(user, key, null, 0), KeyRole.POSTING, ops) {} }
        assertEquals(AuthException.HiveAuth.Reason.CONNECTION_LOST, e.reason)
    }

    /** #3701: the socket dropping again after a reattach is a lost connection too. */
    @Test
    fun aSecondDropIsConnectionLost() = runTest {
        val ops = Json.parseToJsonElement(AuthGoldenVectors.SIGN_OP).jsonArray
        val relay = FakeRelay { m ->
            when (m["cmd"]!!.jsonPrimitive.content) {
                "sign_req" -> { push("cmd" to "sign_wait", "uuid" to "s1", "expire" to 50_000); drop() }
                "attach_req" -> { push("cmd" to "attach_ack", "uuid" to "s1"); drop() }
            }
        }
        val e = assertFailsWith<AuthException.HiveAuth> { client(relay).broadcast(HiveAuthSession(user, key, null, 0), KeyRole.POSTING, ops) {} }
        assertEquals(AuthException.HiveAuth.Reason.CONNECTION_LOST, e.reason)
    }

    /** Review of #3706: a sign in that loses its connection is safe to try again (nothing can have been signed). */
    @Test
    fun aSignInThatLosesItsConnectionIsNotConnected() = runTest {
        val relay = FakeRelay { m ->
            when (m["cmd"]!!.jsonPrimitive.content) {
                "auth_req" -> { push("cmd" to "auth_wait", "uuid" to "a1", "expire" to 50_000); drop() }
                "attach_req" -> drop()
            }
        }
        val e = assertFailsWith<AuthException.HiveAuth> { client(relay).authenticate(user, null, key) {} }
        assertEquals(AuthException.HiveAuth.Reason.NOT_CONNECTED, e.reason)
        assertTrue(e.signIn)
    }

    /** Review of #3706: a lost signing connection says the request may have gone through, and offers no blind retry. */
    @Test
    fun aLostSigningConnectionMayHaveGoneThrough() {
        val lost = com.ecency.core.app.AppError.from(AuthException.HiveAuth(AuthException.HiveAuth.Reason.CONNECTION_LOST), "post.vote")
        assertEquals(com.ecency.core.api.broadcast.BroadcastException.UNDECIDED_MESSAGE, lost.message)
        assertFalse(lost.retryable)
        assertTrue(lost.undecided)
        val voted = com.ecency.core.app.AppError.fromBroadcast(AuthException.HiveAuth(AuthException.HiveAuth.Reason.CONNECTION_LOST), "post.vote")
        assertEquals(com.ecency.core.api.broadcast.BroadcastException.UNDECIDED_MESSAGE, voted.message)
        assertTrue(com.ecency.core.app.AppError.from(AuthException.HiveAuth(AuthException.HiveAuth.Reason.NOT_CONNECTED), "login").retryable)
    }

    /** Review of #3701: the new socket closing during the reattach is a lost connection, not an untyped failure. */
    @Test
    fun aSocketClosedDuringTheReattachIsConnectionLost() = runTest {
        val ops = Json.parseToJsonElement(AuthGoldenVectors.SIGN_OP).jsonArray
        val relay = FakeRelay { m ->
            when (m["cmd"]!!.jsonPrimitive.content) {
                "sign_req" -> { push("cmd" to "sign_wait", "uuid" to "s1", "expire" to 50_000); drop() }
                "attach_req" -> drop()
            }
        }
        val e = assertFailsWith<AuthException.HiveAuth> { client(relay).broadcast(HiveAuthSession(user, key, null, 0), KeyRole.POSTING, ops) {} }
        assertEquals(AuthException.HiveAuth.Reason.CONNECTION_LOST, e.reason)
    }

    /**
     * The connection failing while the request goes out, ending before the relay named it, or failing while it is asked for
     * again: a request to sign may have reached the wallet, a sign in is safe to try again.
     */
    @Test
    fun aConnectionThatEndsAtAnyMomentAfterARequestIsTyped() = runTest {
        val ops = Json.parseToJsonElement(AuthGoldenVectors.SIGN_OP).jsonArray
        val early = { FakeRelay { drop() } }
        fun whileReattaching(failure: Exception) = {
            FakeRelay { m ->
                val what = m["cmd"]!!.jsonPrimitive.content.removeSuffix("_req")
                push("cmd" to "${what}_wait", "uuid" to "u1", "expire" to testScheduler.currentTime + 50_000)
                failSend = failure
                drop()
            }
        }
        val broken = IllegalStateException("broken pipe")
        val relays = listOf(
            "while sending" to { FakeRelay { }.also { it.failSend = broken } },
            "while sending on a fresh socket" to { FakeRelay { }.also { it.failSend = broken; it.closedIdle += 1 } },
            "early" to early,
            "while reattaching" to whileReattaching(broken),
            // the socket ended with a cancellation; the request itself was not cancelled
            "cancelled while reattaching" to whileReattaching(CancellationException("socket cancelled")),
        )
        for ((name, relay) in relays) {
            val send = runCatching { client(relay()).broadcast(HiveAuthSession(user, key, null, 0), KeyRole.POSTING, ops) {} }.exceptionOrNull()
            assertEquals(AuthException.HiveAuth.Reason.CONNECTION_LOST, (send as? AuthException.HiveAuth)?.reason, "$name: $send")
            val signIn = runCatching { client(relay()).authenticate(user, null, key) {} }.exceptionOrNull()
            assertEquals(AuthException.HiveAuth.Reason.NOT_CONNECTED, (signIn as? AuthException.HiveAuth)?.reason, "$name: $signIn")
            assertTrue((signIn as AuthException.HiveAuth).signIn)
        }
    }

    /** Closing the prompt while the connection opens, or comes back, ends the request: it is no failure of the connection. */
    @Test
    fun aRequestCancelledWhileItsConnectionOpensIsCancelled() = runTest {
        val ops = Json.parseToJsonElement(AuthGoldenVectors.SIGN_OP).jsonArray
        for (opens in 0..1) {
            val relay = FakeRelay { push("cmd" to "sign_wait", "uuid" to "s1", "expire" to 50_000); drop() }
            var asked = 0
            val client = HiveAuthClient({ host -> if (asked++ < opens) relay.open(host) else awaitCancellation() }, { testScheduler.currentTime })
            var ended: Throwable? = null
            val request = launch { ended = runCatching { client.broadcast(HiveAuthSession(user, key, null, 0), KeyRole.POSTING, ops) {} }.exceptionOrNull() }
            testScheduler.runCurrent()
            assertEquals(opens + 1, asked)
            request.cancel()
            testScheduler.runCurrent()
            assertTrue(ended is CancellationException, "$opens: $ended")
        }
    }

    /** #3701: a socket that never opened is NOT_CONNECTED, and its message names the cause's type (never its text). */
    @Test
    fun connectFailureIsTypedAndNamesItsCause() = runTest {
        val c = HiveAuthClient({ throw IllegalStateException("secret detail") }, { 0 })
        val e = assertFailsWith<AuthException.HiveAuth> { c.authenticate(user, null, key) {} }
        assertEquals(AuthException.HiveAuth.Reason.NOT_CONNECTED, e.reason)
        assertTrue("IllegalStateException" in e.message.orEmpty(), e.message)
        assertTrue("secret detail" !in e.message.orEmpty(), e.message)
    }
}
