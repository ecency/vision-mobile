package com.ecency.core.app

import com.ecency.core.api.FakeTransport
import com.ecency.core.api.broadcast.Amounts
import com.ecency.core.api.broadcast.BroadcastException
import com.ecency.core.api.broadcast.ChainRefusal
import com.ecency.core.api.broadcast.Dec
import com.ecency.core.api.broadcast.WalletOps
import com.ecency.core.api.rpc.HttpResult
import com.ecency.core.auth.CryptoJsCipher
import com.ecency.core.hive.ChainTime
import com.ecency.core.hive.KeyRole
import com.ecency.core.secure.AuthType
import com.ecency.core.secure.KeyVault
import com.ecency.core.secure.VaultAccount
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The delta review of the wallet: one report per outcome, signers elsewhere, ASCII digits, the lookup backoff. */
class WalletDeltaFixesTest {
    private fun transferOps(w: WalletWorld) = WalletOps.ops(listOf(WalletOps.transfer(w.user, "spike-bob", "1.000 HIVE", "")))

    // ---- (a) the outcome and who reports it are one step ----

    @Test
    fun aScreenThatHandlesTheOutcomeAndLeavesGetsNoToastAndOneThatLeftGetsOne() = runTest {
        val w = WalletWorld(this)
        val gate = CompletableDeferred<Unit>()
        w.broadcastAnswer = { gate.await(); com.ecency.core.api.FakeTransport.result(it, "{}") }
        w.env.walletSends.send(w.user, transferOps(w), KeyRole.ACTIVE, "a1")
        // the screen: shows the outcome when it comes, then goes away
        launch(w.app.main) {
            w.env.walletSends.state.first { it.sends["a1"]?.isFinal == true }
            w.env.walletSends.disown("a1")
        }
        testScheduler.runCurrent()
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertNull(w.env.ui.current.toast, "the screen showed it")
        assertNull(w.env.walletSends.phase("a1"))
    }

    // ---- (b) signers elsewhere: may have gone through vs definite ----

    @Test
    fun aHiveSignerPageClosedOnAValueSendMayHaveGoneThrough() = runTest {
        val w = WalletWorld(this)
        KeyVault(w.app.store).save(VaultAccount(w.user, AuthType.HIVE_SIGNER, accessToken = "access-${w.user}"))
        val done = CompletableDeferred<WalletSend>()
        w.env.walletSends.send(w.user, transferOps(w), KeyRole.ACTIVE, "a1") { done.complete(it) }
        testScheduler.advanceUntilIdle()
        assertIs<SigningPrompt.HiveSignerHot>(w.env.signing.current.prompt)
        w.env.signing.cancel() // the user closes HiveSigner's page: it may have broadcast before
        testScheduler.advanceUntilIdle()
        val failed = assertIs<SendPhase.Failed>(done.await().phase)
        assertEquals(BroadcastException.UNDECIDED_MESSAGE, failed.error.message)
        assertFalse(failed.retryable)
    }

    @Test
    fun aDeclinedAuthUpgradeIsStillJustCancelled() = runTest {
        val w = WalletWorld(this)
        KeyVault(w.app.store).save(VaultAccount(w.user, AuthType.POSTING_KEY, postingKey = AppTestKeys.wif(w.user, KeyRole.POSTING)))
        val done = CompletableDeferred<WalletSend>()
        w.env.walletSends.send(w.user, transferOps(w), KeyRole.ACTIVE, "a1") { done.complete(it) }
        testScheduler.advanceUntilIdle()
        assertIs<SigningPrompt.AuthUpgrade>(w.env.signing.current.prompt)
        w.env.signing.cancel() // nothing left the app
        testScheduler.advanceUntilIdle()
        assertEquals(SendPhase.Cancelled, done.await().phase)
    }

    private fun hiveAuthWorld(scope: TestScope): WalletWorld {
        val w = WalletWorld(scope)
        KeyVault(w.app.store).save(
            VaultAccount(w.user, AuthType.HIVE_AUTH, hiveAuthKey = HAS_KEY, hiveAuthToken = "has-token", hiveAuthExpiry = TestApp.NOW + 60_000_000, accessToken = "access-${w.user}"),
        )
        w.app.relay.autoApproveSign = false
        w.app.relay.waitExpire = TestApp.NOW + 30_000
        return w
    }

    @Test
    fun aHiveAuthRequestThatExpiredMayHaveBeenSigned() = runTest {
        val w = hiveAuthWorld(this)
        val done = CompletableDeferred<WalletSend>()
        w.env.walletSends.send(w.user, transferOps(w), KeyRole.ACTIVE, "a1") { done.complete(it) }
        testScheduler.advanceUntilIdle() // the wallet never answers before the request expires
        val failed = assertIs<SendPhase.Failed>(done.await().phase)
        assertEquals(BroadcastException.UNDECIDED_MESSAGE, failed.error.message)
        assertFalse(failed.retryable)
    }

    /** #3701: the relay connection lost after the request reached it (the reattach refused) may have been signed. */
    @Test
    fun aHiveAuthConnectionLostAfterTheRequestMayHaveBeenSigned() = runTest {
        val w = hiveAuthWorld(this)
        val done = CompletableDeferred<WalletSend>()
        w.env.walletSends.send(w.user, transferOps(w), KeyRole.ACTIVE, "a1") { done.complete(it) }
        repeat(5) { testScheduler.runCurrent() }
        assertIs<SigningPrompt.HiveAuthBroadcast>(w.env.signing.current.prompt)
        w.app.relay.drop() // the socket ends while the wallet has the request; the relay refuses the reattach
        testScheduler.advanceUntilIdle()
        val failed = assertIs<SendPhase.Failed>(done.await().phase)
        assertEquals(BroadcastException.UNDECIDED_MESSAGE, failed.error.message)
        assertFalse(failed.retryable)
    }

    private fun signRequests(w: WalletWorld) = w.app.relay.sent.count { it["cmd"]?.let { c -> (c as kotlinx.serialization.json.JsonPrimitive).content } == "sign_req" }

    /** Signs through HiveAuth until the relay connection is lost after the wallet got the request: it may have signed. */
    private suspend fun kotlinx.coroutines.test.TestScope.loseTheConnection(w: WalletWorld) {
        repeat(5) { testScheduler.runCurrent() }
        assertIs<SigningPrompt.HiveAuthBroadcast>(w.env.signing.current.prompt)
        w.app.relay.drop()
        // bounded: a swap's order book refreshes on a timer, so the scheduler is never idle
        testScheduler.advanceTimeBy(120_000)
        testScheduler.runCurrent()
    }

    /** #3703: a promote that may have gone through keeps its form blocked with the check your wallet message. */
    @Test
    fun aRedeemThatMayHaveGoneThroughIsNotSentAgain() = runTest {
        val w = hiveAuthWorld(this)
        w.http["/private-api/points"] = { HttpResult(200, """{"points":"400.000","unclaimed_points":"0"}""") }
        w.rpc["bridge.get_post"] = { """{"author":"spike-author","permlink":"p","title":"t","body":"b","category":"c","json_metadata":{},"created":"2026-10-01T00:00:00"}""" }
        val m = w.env.redeemModel(RedeemKind.PROMOTE, "spike-author/p")
        try {
            m.start()
            testScheduler.advanceUntilIdle()
            m.next()
            m.confirm()
            loseTheConnection(w)
            val asked = signRequests(w)
            assertEquals(1, asked)
            val phase = assertIs<SendPhase.Unconfirmed>(m.current.phase, "${m.current.phase}")
            assertEquals(BroadcastException.UNDECIDED_MESSAGE, phase.message)
            assertFalse(m.current.enabled)
            m.dismissPrompt(); m.next(); m.confirm()
            testScheduler.advanceUntilIdle()
            assertEquals(asked, signRequests(w), "the same promote is not asked again")
        } finally {
            m.close()
        }
    }

    /** #3703: a swap that may have gone through keeps its form blocked with the check your wallet message. */
    @Test
    fun aSwapThatMayHaveGoneThroughIsNotSentAgain() = runTest {
        val w = hiveAuthWorld(this)
        w.rpc["condenser_api.get_order_book"] = { """{"bids":[{"created":"x","hbd":2500,"hive":10000,"order_price":{"base":"x","quote":"y"},"real_price":"0.25000000"}],"asks":[{"created":"x","hbd":2600,"hive":10000,"real_price":"0.26000000"}]}""" }
        w.rpc["condenser_api.get_ticker"] = { """{"latest":"0.25","lowest_ask":"0.26","highest_bid":"0.25"}""" }
        w.rpc["condenser_api.get_open_orders"] = { "[]" }
        w.env.wallet.start()
        val m = w.env.tradeModel("HIVE")
        try {
            m.start()
            testScheduler.advanceTimeBy(1_000)
            m.setAmount("4")
            m.next()
            m.confirm()
            loseTheConnection(w)
            val asked = signRequests(w)
            assertEquals(1, asked)
            assertIs<SendPhase.Unconfirmed>(m.current.phase, "${m.current.phase}")
            assertNull(m.current.prompt, "no failure alert offering the form again")
            assertFalse(m.current.continueEnabled)
            m.next(); m.confirm()
            testScheduler.advanceTimeBy(5_000)
            assertEquals(asked, signRequests(w), "the same swap is not asked again")
        } finally {
            m.close()
        }
    }

    /**
     * A chain refusal a wallet relays does not prove that this send never landed (an earlier transaction of the same
     * request may have, and the refusal be a later one's), so a value send stays "may have gone through". Only "Cannot
     * claim that much" is definite: the reward is gone either way (WalletModelsTest.aClaimTheChainSaysWasAlreadyMadeIsNoFailure).
     */
    @Test
    fun aRelayedRefusalOfAValueSendMayStillHaveGoneThrough() = runTest {
        val w = hiveAuthWorld(this)
        val done = CompletableDeferred<WalletSend>()
        w.env.walletSends.send(w.user, transferOps(w), KeyRole.ACTIVE, "a1") { done.complete(it) }
        repeat(5) { testScheduler.runCurrent() }
        assertIs<SigningPrompt.HiveAuthBroadcast>(w.env.signing.current.prompt)
        val refusal = "Assert Exception:_db.get_balance( from_account, o.amount.symbol ) >= o.amount: Account does not have sufficient funds for transfer."
        w.app.relay.push(buildJsonObject { put("cmd", "sign_err"); put("uuid", "sign-1"); put("error", CryptoJsCipher.encrypt(refusal, HAS_KEY)) })
        testScheduler.advanceUntilIdle()
        val failed = assertIs<SendPhase.Failed>(done.await().phase)
        assertEquals(BroadcastException.UNDECIDED_MESSAGE, failed.error.message)
        assertFalse(failed.retryable)
    }

    @Test
    fun aHiveAuthRejectionIsADefiniteFailure() = runTest {
        val w = hiveAuthWorld(this)
        val done = CompletableDeferred<WalletSend>()
        w.env.walletSends.send(w.user, transferOps(w), KeyRole.ACTIVE, "a1") { done.complete(it) }
        repeat(5) { testScheduler.runCurrent() }
        assertIs<SigningPrompt.HiveAuthBroadcast>(w.env.signing.current.prompt)
        w.app.relay.push(buildJsonObject { put("cmd", "sign_nack"); put("uuid", "sign-1"); put("data", CryptoJsCipher.encrypt("sign-1", HAS_KEY)) })
        testScheduler.advanceUntilIdle()
        val failed = assertIs<SendPhase.Failed>(done.await().phase)
        assertTrue(failed.error.message != BroadcastException.UNDECIDED_MESSAGE, failed.error.message)
    }

    /** A send whose wallet has to sign in first: whatever goes wrong there, nothing was given to sign. */
    @Test
    fun aWalletSignInThatFailsBeforeASendIsADefiniteFailure() = runTest {
        val key = AuthType.POSTING_KEY
        val failures = listOf<Pair<String, (WalletWorld, String) -> Unit>>(
            "The request expired before the wallet app answered. Please try again." to { _, _ -> },
            "The request was rejected in the wallet app." to { w, link -> w.app.relay.rejectAuth(link) },
            "Your wallet app refused this: boom" to { w, _ -> w.app.relay.push(buildJsonObject { put("cmd", "auth_err"); put("uuid", "auth-1"); put("error", "boom") }) },
            "Could not reach the HiveAuth server. Please try again." to { w, _ -> w.app.relay.drop() },
            // the wallet said yes and the relay still passes nothing on
            "Could not reach the HiveAuth server. Please try again." to { w, link -> w.app.relay.staysUnknown = true; w.app.relay.approveSignIn(link) },
        )
        for (authType in listOf(AuthType.HIVE_AUTH, key)) for ((message, fail) in failures) {
            val w = hiveAuthWorld(this)
            if (authType == key) KeyVault(w.app.store).save(VaultAccount(w.user, key, postingKey = AppTestKeys.wif(w.user, KeyRole.POSTING)))
            w.app.relay.noSession = true
            val done = CompletableDeferred<WalletSend>()
            w.env.walletSends.send(w.user, transferOps(w), KeyRole.ACTIVE, "a1") { done.complete(it) }
            repeat(12) { testScheduler.runCurrent() }
            if (authType == key) w.env.signing.chooseUpgrade(com.ecency.core.auth.AuthUpgradeChoice.HIVEAUTH)
            repeat(12) { testScheduler.runCurrent() }
            val link = (w.env.signing.current.prompt as? SigningPrompt.HiveAuthBroadcast)?.link
            assertNotNull(link, "$authType, $message: the wallet signs in")
            fail(w, link)
            testScheduler.advanceUntilIdle()
            val failed = assertIs<SendPhase.Failed>(done.await().phase)
            assertEquals(message, failed.error.message, "$authType")
            assertFalse(failed.error.undecided, "$authType, $message")
        }
    }

    /** The account's own way to sign is a key, but this request is in a wallet app: what holds for a HiveAuth account holds here. */
    @Test
    fun aKeyAccountsRequestInAWalletMayHaveBeenSigned() = runTest {
        for (relayError in listOf(false, true)) {
            val w = hiveAuthWorld(this)
            KeyVault(w.app.store).save(VaultAccount(w.user, AuthType.POSTING_KEY, postingKey = AppTestKeys.wif(w.user, KeyRole.POSTING)))
            val done = CompletableDeferred<WalletSend>()
            w.env.walletSends.send(w.user, transferOps(w), KeyRole.ACTIVE, "a1") { done.complete(it) }
            repeat(12) { testScheduler.runCurrent() }
            w.env.signing.chooseUpgrade(com.ecency.core.auth.AuthUpgradeChoice.HIVEAUTH)
            repeat(12) { testScheduler.runCurrent() }
            val link = assertNotNull((w.env.signing.current.prompt as? SigningPrompt.HiveAuthBroadcast)?.link)
            w.app.relay.approveSignIn(link)
            repeat(12) { testScheduler.runCurrent() }
            assertEquals(1, signRequests(w))
            val key = w.app.relay.linked(link)["key"].let { (it as kotlinx.serialization.json.JsonPrimitive).content }
            if (relayError) w.app.relay.push(buildJsonObject { put("cmd", "sign_err"); put("uuid", "sign-1"); put("error", CryptoJsCipher.encrypt("timeout", key)) })
            testScheduler.advanceUntilIdle() // else the wallet never answers before the request expires
            val failed = assertIs<SendPhase.Failed>(done.await().phase)
            assertEquals(BroadcastException.UNDECIDED_MESSAGE, failed.error.message, "relay error: $relayError")
            assertTrue(failed.error.undecided)
            assertFalse(failed.retryable)
        }
    }

    @Test
    fun aHiveAuthSignatureThatWasNotBroadcastIsAFailureNotASuccess() = runTest {
        val w = hiveAuthWorld(this)
        val done = CompletableDeferred<WalletSend>()
        w.env.walletSends.send(w.user, transferOps(w), KeyRole.ACTIVE, "a1") { done.complete(it) }
        repeat(5) { testScheduler.runCurrent() }
        assertIs<SigningPrompt.HiveAuthBroadcast>(w.env.signing.current.prompt)
        // the wallet signed but did not broadcast: nothing is on chain
        w.app.relay.push(buildJsonObject { put("cmd", "sign_ack"); put("uuid", "sign-1"); put("broadcast", false); put("data", "signed-only") })
        testScheduler.advanceUntilIdle()
        val failed = assertIs<SendPhase.Failed>(done.await().phase)
        // RN useHiveAuth: hiveauth.transaction_fail
        assertEquals("Transaction Failed", failed.error.message)
    }

    // ---- (c) amounts are ASCII digits on every platform ----

    @Test
    fun otherScriptsDigitsAreNotAmounts() {
        // Arabic-Indic, Extended Arabic-Indic, Devanagari and fullwidth digits; a mix with ASCII too
        listOf("٥", "١.٥", "۵", "५", "５", "１.５", "1٥", ".５").forEach { text ->
            assertNull(Dec.of(text), text)
            assertEquals("0.000", Amounts.fixed(text, 3), text)
            assertNull(Amounts.normalize(text), text)
        }
        assertEquals("5", Dec.of("5").toString())
    }

    @Test
    fun typedFieldsKeepAsciiDigitsAndReadTheLanguagesDigitsAsThem() = runTest {
        val w = WalletWorld(this)
        w.rpc["condenser_api.find_recurrent_transfers"] = { "[]" }
        w.env.wallet.start()
        val t = w.env.transferModel(AppScreen.Transfer("transfer", "HIVE", "hive"))!!
        t.start()
        testScheduler.advanceUntilIdle()
        t.setExecutions("٣5x")
        assertEquals("35", t.current.executions)
        val tip = w.env.tipModel("spike-author", "a-post")
        tip.start()
        testScheduler.advanceUntilIdle()
        tip.setAmount("1")
        tip.setAmount("٥")
        assertEquals("5", tip.current.amount)
        tip.setAmount("x")
        assertEquals("5", tip.current.amount)
    }

    // ---- (e) the lookup backoff ----

    @Test
    fun lookupsBackOffToThirtySeconds() {
        assertEquals(listOf(5_000L, 10_000L, 20_000L, 30_000L, 30_000L, 30_000L), (0..5).map(WalletSends::lookupDelay))
    }

    @Test
    fun anUndecidedSendResendsEveryFiveSecondsThenBacksOffItsLookups() = runTest {
        val w = WalletWorld(this)
        // the device clock follows the virtual time from where the signer's starts
        w.app.clock = { TestApp.NOW + testScheduler.currentTime }
        // every node drops the connection after the request went out: it may have landed
        val rounds = mutableListOf<Long>()
        w.broadcastAnswer = {
            if (rounds.lastOrNull() != testScheduler.currentTime) rounds += testScheduler.currentTime
            throw IllegalStateException("connection reset by peer")
        }
        w.env.walletSends.send(w.user, transferOps(w), KeyRole.ACTIVE, "a1")
        testScheduler.advanceTimeBy(5 * 60_000)
        testScheduler.runCurrent()
        assertIs<SendPhase.Checking>(w.env.walletSends.phase("a1"))
        val gaps = rounds.zipWithNext { a, b -> b - a }
        // inside the resend window (about 40 s: expiration minus timeout minus 5 s) every 5 s, then 5, 10, 20, 30, 30...
        val firstLonger = gaps.indexOfFirst { it > 5_000 }
        assertTrue(firstLonger in 7..10, "resends every 5 s for about 40 s: $gaps")
        assertEquals(listOf(10_000L, 20_000L, 30_000L, 30_000L), gaps.subList(firstLonger, firstLonger + 4), "$gaps")
        assertTrue(gaps.drop(firstLonger + 2).all { it == 30_000L }, "capped at 30 s: $gaps")
    }

    @Test
    fun onceTheChainRuledAnUndecidedSendOutTheNewOnesFailureEndsIt() = runTest {
        for (ending in listOf("refused", "never left the phone")) {
            val w = WalletWorld(this)
            val start = testScheduler.currentTime
            val base = kotlin.time.Clock.System.now().toEpochMilliseconds()
            w.app.clock = { base + testScheduler.currentTime - start }
            w.env.api.broadcaster.nowMillis = { w.app.clock() }
            // the first transaction's answer is lost
            w.broadcastAnswer = { throw IllegalStateException("connection reset by peer") }
            w.env.walletSends.send(w.user, transferOps(w), KeyRole.ACTIVE, "a1")
            testScheduler.advanceTimeBy(45_000)
            testScheduler.runCurrent()
            assertIs<SendPhase.Checking>(w.env.walletSends.phase("a1"), ending)
            assertEquals(1, w.env.sendJournal.current.entries.size, ending)
            // the chain rules it out; about the new one it cannot say anything yet
            val first = w.app.broadcasts().first().params.toString()
            w.statusAnswer = { if (w.app.broadcasts().any { b -> b.params.toString() != first }) "\"unknown\"" else "\"expired_irreversible\"" }
            w.broadcastAnswer = {
                if (ending == "refused") FakeTransport.error(it, -32003, "Assert Exception:Account does not have sufficient funds for transfer.")
                else throw IllegalStateException("Failed to connect to ${it.node} (Connection refused)")
            }
            testScheduler.advanceTimeBy(60_000)
            testScheduler.runCurrent()
            val failed = assertIs<SendPhase.Failed>(w.env.walletSends.phase("a1"), "$ending: said at once, not checked for another quarter of an hour")
            assertEquals(ending == "never left the phone", failed.retryable, ending)
            if (ending == "refused") assertEquals(ChainRefusal.INSUFFICIENT_FUNDS.message, failed.error.message)
            assertEquals(2, w.app.broadcasts().map { it.params.toString() }.toSet().size, "$ending: signed anew once")
            assertTrue(w.env.sendJournal.current.entries.isEmpty(), "$ending: nothing is left to look up")
        }
    }

    // ---- a second equal payment while the first is not confirmed ----

    /** A wallet with one transfer on its way ("a1"): the network has not answered it yet. */
    private fun TestScope.withOneUnderWay(ops: (WalletWorld) -> JsonArray = ::transferOps): Pair<WalletWorld, CompletableDeferred<Unit>> {
        val w = WalletWorld(this)
        w.app.clocksOnTestTime()
        val answer = CompletableDeferred<Unit>()
        w.broadcastAnswer = { answer.await(); FakeTransport.result(it, "{}") }
        w.env.walletSends.send(w.user, ops(w), KeyRole.ACTIVE, "a1")
        testScheduler.runCurrent()
        assertEquals(1, w.app.broadcasts().size)
        return w to answer
    }

    @Test
    fun anEqualPaymentAsksFirstWhileOneIsNotConfirmed() = runTest {
        val (w, answer) = withOneUnderWay()
        // the same once more, confirmed on the form: nothing is signed before the question is answered
        w.env.walletSends.send(w.user, transferOps(w), KeyRole.ACTIVE, "a2")
        testScheduler.runCurrent()
        val asked = assertIs<SigningPrompt.SendAgain>(w.env.signing.current.prompt)
        assertEquals("The same transfer from @${w.user} is not confirmed yet. If you continue, both may go through.", asked.message)
        assertEquals(1, w.app.broadcasts().size)
        w.env.signing.cancel()
        testScheduler.runCurrent()
        assertNull(w.env.signing.current.prompt)
        assertEquals(SendPhase.Cancelled, w.env.walletSends.phase("a2"))
        assertEquals(SendPhase.Sending, w.env.walletSends.phase("a1"), "the first goes on")

        // and once more: this time both are meant, said to the question that was in view for a moment
        w.env.walletSends.send(w.user, transferOps(w), KeyRole.ACTIVE, "a3")
        testScheduler.runCurrent()
        val again = assertIs<SigningPrompt.SendAgain>(w.env.signing.current.prompt)
        w.env.signing.sendAgain(again.id)
        testScheduler.runCurrent()
        assertEquals(1, w.app.broadcasts().size, "a tap that came too early counts for nothing")
        w.app.lookAt(again.id)
        w.env.signing.sendAgain(asked.id)
        testScheduler.runCurrent()
        assertEquals(1, w.app.broadcasts().size, "the answer to another question")
        w.env.signing.sendAgain(again.id)
        testScheduler.runCurrent()
        assertNull(w.env.signing.current.prompt)
        assertEquals(2, w.app.broadcasts().size)
        // now two of them are not confirmed: the third asks once
        w.env.walletSends.send(w.user, transferOps(w), KeyRole.ACTIVE, "a4")
        testScheduler.runCurrent()
        assertIs<SigningPrompt.SendAgain>(w.env.signing.current.prompt)
        w.env.signing.cancel()
        answer.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertIs<SendPhase.Done>(w.env.walletSends.phase("a1"))
        assertIs<SendPhase.Done>(w.env.walletSends.phase("a3"))

        // all settled: the same transfer is a new one and asks nothing
        w.env.walletSends.send(w.user, transferOps(w), KeyRole.ACTIVE, "a5")
        testScheduler.advanceUntilIdle()
        assertIs<SendPhase.Done>(w.env.walletSends.phase("a5"))
        assertEquals(3, w.app.broadcasts().size)
    }

    @Test
    fun ofTwoEqualPaymentsConfirmedAtOnceTheSecondAsks() = runTest {
        val alice = "spike-alice"
        val answer = CompletableDeferred<Unit>()
        // reads and signing off the main thread, as on a phone: neither send has started when both were confirmed
        val app = appWithAccounts(this, separateIo = true, before = { if (it.method == "condenser_api.broadcast_transaction") answer.await(); null })
        app.clocksOnTestTime()
        KeyVault(app.store).save(VaultAccount(alice, AuthType.MASTER_PASSWORD, activeKey = AppTestKeys.wif(alice, KeyRole.ACTIVE)))
        val transfer = WalletOps.ops(listOf(WalletOps.transfer(alice, "spike-bob", "1.000 HIVE", "")))
        app.env.walletSends.send(alice, transfer, KeyRole.ACTIVE, "a1")
        app.env.walletSends.send(alice, transfer, KeyRole.ACTIVE, "a2")
        testScheduler.runCurrent()
        assertIs<SigningPrompt.SendAgain>(app.env.signing.current.prompt)
        assertEquals(1, app.broadcasts().size)
        app.env.signing.cancel()
        answer.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertEquals(1, app.broadcasts().size)
    }

    /** No node said anything and the app still asks the chain: the same payment asks first. */
    @Test
    fun whileASendIsCheckedWithTheChainAnEqualPaymentAsks() = runTest {
        val w = WalletWorld(this)
        w.app.clocksOnTestTime()
        w.broadcastAnswer = { awaitCancellation() }
        w.statusAnswer = { "\"unknown\"" }
        w.env.walletSends.send(w.user, transferOps(w), KeyRole.ACTIVE, "a1")
        testScheduler.advanceTimeBy(3 * 60_000)
        testScheduler.runCurrent()
        assertIs<SendPhase.Checking>(w.env.walletSends.phase("a1"))
        val signed = w.app.broadcasts().map { it.params.toString() }.distinct()
        w.env.walletSends.send(w.user, transferOps(w), KeyRole.ACTIVE, "a2")
        testScheduler.runCurrent()
        assertIs<SigningPrompt.SendAgain>(w.env.signing.current.prompt)
        w.env.signing.cancel()
        testScheduler.runCurrent()
        assertEquals(signed, w.app.broadcasts().map { it.params.toString() }.distinct(), "nothing else was signed")
        w.statusAnswer = { "\"within_irreversible_block\"" }
        testScheduler.advanceUntilIdle()
        assertIs<SendPhase.Done>(w.env.walletSends.phase("a1"))
    }

    /** Nothing was sent, so the same payment confirmed anew is the only one; the first one's own retry is then the second. */
    @Test
    fun aPaymentThatNeverLeftThePhoneIsNoReasonToAsk() = runTest {
        val w = WalletWorld(this)
        w.app.clocksOnTestTime()
        w.broadcastAnswer = { throw IllegalStateException("Failed to connect to ${it.node} (Connection refused)") }
        w.env.walletSends.send(w.user, transferOps(w), KeyRole.ACTIVE, "a1")
        testScheduler.advanceUntilIdle()
        assertTrue(assertIs<SendPhase.Failed>(w.env.walletSends.phase("a1")).retryable)
        val answer = CompletableDeferred<Unit>()
        w.broadcastAnswer = { answer.await(); FakeTransport.result(it, "{}") }
        w.env.walletSends.send(w.user, transferOps(w), KeyRole.ACTIVE, "a2")
        testScheduler.runCurrent()
        assertNull(w.env.signing.current.prompt)
        assertEquals(SendPhase.Sending, w.env.walletSends.phase("a2"))
        w.env.walletSends.retry("a1")
        testScheduler.runCurrent()
        assertIs<SigningPrompt.SendAgain>(w.env.signing.current.prompt)
        w.env.signing.cancel()
        answer.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertIs<SendPhase.Done>(w.env.walletSends.phase("a2"))
    }

    @Test
    fun aPaymentThatOnlyDiffersInWhatIsMadeAnewEachTimeIsEqual() = runTest {
        val me = WalletWorld.USER
        fun swap(id: Long, min: String) = WalletOps.limitOrderCreate(me, "1.000 HIVE", min, true, "2026-10-06T12:1$id:00", id)
        val equal = listOf(
            WalletOps.transferFromSavings(me, me, "1.000 HIVE", "", 1) to WalletOps.transferFromSavings(me, me, "1.000 HIVE", "", 2),
            WalletOps.convert(me, "1.000 HBD", 1) to WalletOps.convert(me, "1.000 HBD", 2),
            swap(1, "0.250 HBD") to swap(2, "0.249 HBD"),
            WalletOps.pointTransfer(me, "spike-bob", "5.000", "") to WalletOps.pointTransfer(me, "spike-bob", "5.000", ""),
            // an encrypted memo reads differently every time
            WalletOps.transfer(me, "spike-bob", "1.000 HIVE", "#" + "A".repeat(80)) to WalletOps.transfer(me, "spike-bob", "1.000 HIVE", "#" + "B".repeat(80)),
        )
        for ((first, second) in equal) {
            val (w, answer) = withOneUnderWay { WalletOps.ops(listOf(first)) }
            w.env.walletSends.send(w.user, WalletOps.ops(listOf(second)), KeyRole.ACTIVE, "a2")
            testScheduler.runCurrent()
            assertIs<SigningPrompt.SendAgain>(w.env.signing.current.prompt, "$second")
            w.env.signing.cancel()
            answer.complete(Unit)
            testScheduler.advanceUntilIdle()
        }
    }

    @Test
    fun anotherPaymentOrOneThatChangesNothingTwiceAsksNothing() = runTest {
        val me = WalletWorld.USER
        val transfer = WalletOps.transfer(me, "spike-bob", "1.000 HIVE", "")
        val delegation = WalletOps.delegateVestingShares(me, "spike-bob", "1000.000000 VESTS")
        val different = listOf(
            transfer to WalletOps.transfer(me, "spike-bob", "1.001 HIVE", ""),
            transfer to WalletOps.transfer(me, "spike-carol", "1.000 HIVE", ""),
            transfer to WalletOps.transfer(me, "spike-bob", "1.000 HIVE", "for the book"),
            transfer to WalletOps.transfer(me, "spike-bob", "1.000 HBD", ""),
            transfer to WalletOps.transferToSavings(me, "spike-bob", "1.000 HIVE", ""),
            // a delegation is a total: the same one again changes nothing
            delegation to delegation,
        )
        for ((first, second) in different) {
            val (w, answer) = withOneUnderWay { WalletOps.ops(listOf(first)) }
            w.env.walletSends.send(w.user, WalletOps.ops(listOf(second)), KeyRole.ACTIVE, "a2")
            testScheduler.runCurrent()
            assertNull(w.env.signing.current.prompt, "$second")
            assertEquals(2, w.app.broadcasts().size, "$second")
            answer.complete(Unit)
            testScheduler.advanceUntilIdle()
        }
    }

    @Test
    fun leavingTheAccountTakesTheQuestionWithIt() = runTest {
        val (w, answer) = withOneUnderWay()
        w.env.walletSends.send(w.user, transferOps(w), KeyRole.ACTIVE, "a2")
        testScheduler.runCurrent()
        val asked = assertIs<SigningPrompt.SendAgain>(w.env.signing.current.prompt)
        w.app.lookAt(asked.id)
        w.env.session.logout(w.user)
        testScheduler.advanceUntilIdle()
        assertNull(w.env.signing.current.prompt)
        assertFalse(w.env.questions.isOpen, "no question is left behind")
        w.env.signing.sendAgain(asked.id)
        answer.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertEquals(1, w.app.broadcasts().size)
    }

    /** The chain takes an order that ends within 28 days of its own time, whatever the phone's clock says. */
    @Test
    fun aSwapsOrderEndsByTheChainsClock() = runTest {
        for (daysAhead in listOf(2, 0, -40)) {
            val w = WalletWorld(this)
            val start = testScheduler.currentTime
            w.app.clock = { TestApp.NOW + daysAhead * 86_400_000L + testScheduler.currentTime - start }
            w.env.api.broadcaster.nowMillis = { w.app.clock() }
            w.rpc["condenser_api.get_order_book"] = { """{"bids":[{"hbd":2500,"hive":10000,"real_price":"0.25"}],"asks":[{"hbd":2600,"hive":10000,"real_price":"0.26"}]}""" }
            w.rpc["condenser_api.get_ticker"] = { """{"lowest_ask":"0.26"}""" }
            w.rpc["condenser_api.get_open_orders"] = { "[]" }
            w.env.wallet.start()
            val m = w.env.tradeModel("HIVE")
            // closed whatever happens: the order book's timer never ends by itself
            try {
                m.start()
                testScheduler.advanceTimeBy(1_000)
                m.setAmount("4")
                m.next(); m.confirm()
                testScheduler.advanceTimeBy(3_000)
                testScheduler.runCurrent()
                val end = ChainTime.toEpochSeconds(w.broadcastOps().single()[1].jsonObject["expiration"]!!.jsonPrimitive.content)
                val days = (end - ChainTime.toEpochSeconds(w.chainTime)) / 86_400.0
                assertTrue(days in 26.9..27.1, "$days days, a phone $daysAhead days ahead")
            } finally {
                m.close()
            }
        }
    }

    /** The clock can be put right, or wrong, while the form is open; a node that does not answer changes nothing. */
    @Test
    fun aSwapsOrderFollowsAClockChangedWhileItsFormIsOpen() = runTest {
        for ((before, after) in listOf(40 to 0, -40 to 0, 0 to 40, 40 to 40)) for (readSince in listOf(true, false)) {
            val w = WalletWorld(this)
            val start = testScheduler.currentTime
            var daysAhead = before
            w.app.clock = { TestApp.NOW + daysAhead * 86_400_000L + testScheduler.currentTime - start }
            w.env.api.broadcaster.nowMillis = { w.app.clock() }
            w.app.monotonicClock = { testScheduler.currentTime }
            w.rpc["condenser_api.get_order_book"] = { """{"bids":[{"hbd":2500,"hive":10000,"real_price":"0.25"}],"asks":[{"hbd":2600,"hive":10000,"real_price":"0.26"}]}""" }
            w.rpc["condenser_api.get_ticker"] = { """{"lowest_ask":"0.26"}""" }
            w.rpc["condenser_api.get_open_orders"] = { "[]" }
            // answered, or its failures leave one healthy node, and one alone cannot say that a phone is fast
            w.rpc["condenser_api.get_following"] = { "[]" }
            w.env.wallet.start()
            val m = w.env.tradeModel("HIVE")
            // closed whatever happens: the order book's timer never ends by itself
            try {
                m.start()
                testScheduler.advanceTimeBy(1_000)
                daysAhead = after
                if (before == after) w.dgpJson = "{}"
                if (readSince) testScheduler.advanceTimeBy(TradeModel.BOOK_REFRESH_MILLIS + 5_000)
                w.dgpJson = null
                m.setAmount("4")
                m.next(); m.confirm()
                testScheduler.advanceTimeBy(3_000)
                testScheduler.runCurrent()
                val end = ChainTime.toEpochSeconds(w.broadcastOps().single()[1].jsonObject["expiration"]!!.jsonPrimitive.content)
                val days = (end - ChainTime.toEpochSeconds(w.chainTime)) / 86_400.0
                assertTrue(days in 26.9..27.1, "$days days, a phone $before, then $after days ahead, the chain asked since: $readSince")
            } finally {
                m.close()
            }
        }
    }

    @Test
    fun theJournalBacksOffItsLookupsAndSkipsTheHeadForUnknown() = runTest {
        val w = WalletWorld(this)
        w.app.store.putString(
            SendJournal.ENTRY,
            """[{"account":"spike-voter","actionId":"a1","txId":"${"ab".repeat(20)}","expiration":"2026-10-06T11:45:00","operation":"transfer"}]""",
        )
        val lookups = mutableListOf<Long>()
        w.statusAnswer = { lookups += testScheduler.currentTime; "\"unknown\"" }
        val heads = { w.app.transport.sent.count { it.method == "condenser_api.get_dynamic_global_properties" } }
        val before = heads()
        w.env.sendJournal.start()
        testScheduler.advanceTimeBy(2 * 60_000)
        testScheduler.runCurrent()
        assertEquals(listOf(5_000L, 10_000L, 20_000L, 30_000L, 30_000L), lookups.zipWithNext { a, b -> b - a }.take(5), "$lookups")
        assertEquals(before, heads(), "an unknown answer needs no head read")
        assertNull(w.env.sendJournal.current.entries.single().outcome)
    }

    @Test
    fun theJournalSaysASendWentThroughOnlyOnceABlockHasIt() = runTest {
        for ((then, outcome) in mapOf("within_reversible_block" to JournalOutcome.WENT_THROUGH, "expired_irreversible" to JournalOutcome.NOT_SENT)) {
            val w = WalletWorld(this)
            w.app.store.putString(
                SendJournal.ENTRY,
                """[{"account":"spike-voter","actionId":"a1","txId":"${"ab".repeat(20)}","expiration":"2026-10-06T12:01:00","operation":"transfer"}]""",
            )
            // a node still holds it: it may never get into a block
            var status = "within_mempool"
            w.statusAnswer = { "\"$status\"" }
            w.env.sendJournal.start()
            testScheduler.advanceTimeBy(1)
            testScheduler.runCurrent()
            assertNull(w.env.sendJournal.current.entries.single().outcome, then)
            status = then
            testScheduler.advanceTimeBy(WalletSends.lookupDelay(0) + 1)
            testScheduler.runCurrent()
            assertEquals(outcome, w.env.sendJournal.current.entries.single().outcome)
        }
    }

    @Test
    fun anUnknownAnswerADayPastTheExpirationClosesTheEntryAsUnconfirmed() = runTest {
        val w = WalletWorld(this)
        val expiration = "2026-10-06T11:45:00"
        val expires = com.ecency.core.hive.ChainTime.toEpochSeconds(expiration) * 1000
        w.app.store.putString(
            SendJournal.ENTRY,
            """[{"account":"spike-voter","actionId":"a1","txId":"${"ab".repeat(20)}","expiration":"$expiration","operation":"transfer"}]""",
        )
        w.statusAnswer = { "\"unknown\"" }
        // exactly a day after: still checking
        w.app.now = expires + SendJournal.DEVICE_AGE_OUT_MILLIS
        w.env.sendJournal.start()
        testScheduler.advanceUntilIdle()
        assertNull(w.env.sendJournal.current.entries.single().outcome)
        // past it: could not confirm, and nothing was signed or sent
        w.app.now = expires + SendJournal.DEVICE_AGE_OUT_MILLIS + 1
        w.env.sendJournal.recheck()
        testScheduler.advanceUntilIdle()
        val entry = w.env.sendJournal.current.entries.single()
        assertEquals(JournalOutcome.UNCONFIRMED, entry.outcome)
        assertTrue(entry.message.startsWith("Could not confirm"), entry.message)
        assertTrue(w.app.broadcasts().isEmpty())
    }

    /** ECENCY-MOBILE-3NR: a launch read the store refused before the first unlock is read again at the next start. */
    @Test
    fun aJournalTheLockedStoreRefusedAtLaunchIsReadAgainAtTheNextStart() = runTest {
        val w = WalletWorld(this)
        w.app.store.putString(
            SendJournal.ENTRY,
            """[{"account":"spike-voter","actionId":"a1","txId":"${"ab".repeat(20)}","expiration":"2026-10-06T11:45:00","operation":"transfer"}]""",
        )
        w.statusAnswer = { "\"unknown\"" }
        w.app.store.failingReads[SendJournal.ENTRY] = com.ecency.core.secure.SecureStoreException.Unavailable(-25308, untilUnlock = true)
        w.env.sendJournal.start()
        testScheduler.runCurrent()
        assertTrue(w.env.sendJournal.current.entries.isEmpty())
        // unlocked: the app comes to the front and starts the journal again
        w.app.store.failingReads.clear()
        w.env.sendJournal.start()
        testScheduler.runCurrent()
        assertEquals(listOf("a1"), w.env.sendJournal.current.entries.map { it.actionId })
    }

    @Test
    fun aChangeWhileTheStoreRefusesReadsKeepsWhatIsStored() = runTest {
        val w = WalletWorld(this)
        val stored = """[{"account":"spike-voter","actionId":"a1","txId":"${"ab".repeat(20)}","expiration":"2026-10-06T11:45:00","operation":"transfer"}]"""
        w.app.store.putString(SendJournal.ENTRY, stored)
        w.app.store.failingReads[SendJournal.ENTRY] = com.ecency.core.secure.SecureStoreException.Unavailable(-25308, untilUnlock = true)
        w.env.sendJournal.record("spike-voter", "b1", "transfer", "cd".repeat(20), "2026-10-06T11:46:00")
        testScheduler.runCurrent()
        assertEquals(listOf("b1"), w.env.sendJournal.current.entries.map { it.actionId }, "kept in memory")
        w.app.store.failingReads.clear()
        assertEquals(stored, w.app.store.getString(SendJournal.ENTRY), "the stored entry the read could not see is not written over")
    }

    private fun storedIds(w: WalletWorld): List<String> =
        w.app.store.getString(SendJournal.ENTRY)?.let { raw ->
            (kotlinx.serialization.json.Json.parseToJsonElement(raw) as kotlinx.serialization.json.JsonArray)
                .map { (it as kotlinx.serialization.json.JsonObject)["actionId"].toString().trim('"') }
        }.orEmpty()

    private val locked = com.ecency.core.secure.SecureStoreException.Unavailable(-25308, untilUnlock = true)

    private fun storedEntry(account: String, actionId: String, tx: String) =
        """{"account":"$account","actionId":"$actionId","txId":"${tx.repeat(20)}","expiration":"2026-10-06T11:45:00","operation":"transfer"}"""

    /** A send journaled while the store was locked is not dropped by the next start's read of the stored list. */
    @Test
    fun aSendRecordedWhileLockedSurvivesTheStartAfterTheUnlock() = runTest {
        val w = WalletWorld(this)
        w.statusAnswer = { "\"unknown\"" }
        w.app.store.putString(SendJournal.ENTRY, "[${storedEntry("spike-voter", "a1", "ab")}]")
        w.app.store.failingReads[SendJournal.ENTRY] = locked
        w.env.sendJournal.start()
        testScheduler.runCurrent()
        w.env.sendJournal.record("spike-voter", "b1", "transfer", "cd".repeat(20), "2026-10-06T11:46:00")
        testScheduler.runCurrent()
        // unlocked: the app comes to the front and starts the journal again
        w.app.store.failingReads.clear()
        w.env.sendJournal.start()
        testScheduler.runCurrent()
        assertEquals(setOf("a1", "b1"), w.env.sendJournal.current.entries.map { it.actionId }.toSet(), "the locked send still has its notice")
        assertEquals(setOf("a1", "b1"), storedIds(w).toSet(), "and is written once the store reads again")
    }

    /** The first change after the unlock writes the locked changes too, not only its own. */
    @Test
    fun theFirstChangeAfterTheUnlockKeepsTheSendRecordedWhileLocked() = runTest {
        val w = WalletWorld(this)
        w.app.store.putString(SendJournal.ENTRY, "[${storedEntry("spike-voter", "a1", "ab")}]")
        w.app.store.failingReads[SendJournal.ENTRY] = locked
        w.env.sendJournal.record("spike-voter", "b1", "transfer", "cd".repeat(20), "2026-10-06T11:46:00")
        testScheduler.runCurrent()
        w.app.store.failingReads.clear()
        w.env.sendJournal.record("spike-voter", "c1", "transfer", "ef".repeat(20), "2026-10-06T11:47:00")
        testScheduler.runCurrent()
        assertEquals(setOf("a1", "b1", "c1"), w.env.sendJournal.current.entries.map { it.actionId }.toSet())
        assertEquals(setOf("a1", "b1", "c1"), storedIds(w).toSet())
    }

    /** What was removed while locked (a settled send, an account that left) is not brought back by the stored copy. */
    @Test
    fun removalsWhileLockedAreNotBroughtBackByTheStoredCopy() = runTest {
        val w = WalletWorld(this)
        w.statusAnswer = { "\"unknown\"" }
        w.app.store.putString(
            SendJournal.ENTRY,
            "[${storedEntry("spike-voter", "a1", "ab")},${storedEntry("spike-voter", "a2", "aa")},${storedEntry("spike-bob", "z1", "bb")}]",
        )
        w.app.store.failingReads[SendJournal.ENTRY] = locked
        w.env.sendJournal.start()
        testScheduler.runCurrent()
        w.env.sendJournal.record("spike-voter", "b1", "transfer", "cd".repeat(20), "2026-10-06T11:46:00")
        w.env.sendJournal.record("spike-voter", "b2", "transfer", "ce".repeat(20), "2026-10-06T11:46:00")
        w.env.sendJournal.settle("spike-voter", "b2")
        w.env.sendJournal.settle("spike-voter", "a2")
        w.env.sendJournal.forget(listOf("spike-bob"))
        testScheduler.runCurrent()
        w.app.store.failingReads.clear()
        w.env.sendJournal.start()
        testScheduler.runCurrent()
        assertEquals(setOf("a1", "b1"), w.env.sendJournal.current.entries.map { it.actionId }.toSet())
        assertEquals(setOf("a1", "b1"), storedIds(w).toSet())
    }

    /** Greptile on #3756: two changes at once after the unlock replay the queued ones once, so a settled send stays gone. */
    @Test
    fun twoChangesAtOnceAfterTheUnlockNeverBringASettledSendBack() = runTest {
        val w = WalletWorld(this)
        w.statusAnswer = { "\"unknown\"" }
        w.app.store.putString(SendJournal.ENTRY, "[${storedEntry("spike-voter", "a1", "ab")}]")
        w.app.store.failingReads[SendJournal.ENTRY] = locked
        w.env.sendJournal.start()
        testScheduler.runCurrent()
        w.env.sendJournal.record("spike-voter", "b1", "transfer", "cd".repeat(20), "2026-10-06T11:46:00")
        testScheduler.runCurrent()
        w.app.store.failingReads.clear()
        // the settle of b1 and another send, in the same moment
        val settle = launch { w.env.sendJournal.settle("spike-voter", "b1") }
        val other = launch { w.env.sendJournal.record("spike-voter", "c1", "transfer", "ce".repeat(20), "2026-10-06T11:47:00") }
        testScheduler.runCurrent()
        settle.join()
        other.join()
        testScheduler.runCurrent()
        assertEquals(setOf("a1", "c1"), storedIds(w).toSet(), "the settled b1 is not written back by the other change")
        assertEquals(setOf("a1", "c1"), w.env.sendJournal.current.entries.map { it.actionId }.toSet())
    }

    /** CodeRabbit on #3756: a change the store refused after a good launch is written at the next start (the unlock). */
    @Test
    fun aChangeRefusedAfterAGoodLaunchIsWrittenAtTheNextStart() = runTest {
        val w = WalletWorld(this)
        w.statusAnswer = { "\"unknown\"" }
        w.app.store.putString(SendJournal.ENTRY, "[${storedEntry("spike-voter", "a1", "ab")},${storedEntry("spike-voter", "a2", "aa")}]")
        w.env.sendJournal.start()
        testScheduler.runCurrent()
        assertEquals(setOf("a1", "a2"), w.env.sendJournal.current.entries.map { it.actionId }.toSet())
        // locked later: the settle of a2 is kept in memory only
        w.app.store.failingReads[SendJournal.ENTRY] = locked
        w.env.sendJournal.settle("spike-voter", "a2")
        testScheduler.runCurrent()
        // unlocked: nothing else changes the journal, the app comes to the front
        w.app.store.failingReads.clear()
        assertEquals(setOf("a1", "a2"), storedIds(w).toSet(), "not written while locked")
        w.env.sendJournal.start()
        testScheduler.runCurrent()
        assertEquals(setOf("a1"), storedIds(w).toSet(), "the settle is written once the store reads again")
    }

    /** iOS starts the journal again on becoming active: one that comes while the launch read is in flight is not lost. */
    @Test
    fun aStartDuringAnInFlightReadThatFailsReadsOnceMore() = runTest {
        val w = WalletWorld(this)
        w.statusAnswer = { "\"unknown\"" }
        w.app.store.putString(SendJournal.ENTRY, "[${storedEntry("spike-voter", "a1", "ab")}]")
        w.app.store.failingReads[SendJournal.ENTRY] = locked
        var reads = 0
        w.app.store.beforeGet = { name ->
            if (name == SendJournal.ENTRY) {
                reads++
                // the launch read is in flight when the app becomes active (unlocked), then it fails
                if (reads == 1) w.env.sendJournal.start() else w.app.store.failingReads.clear()
            }
        }
        w.env.sendJournal.start()
        testScheduler.runCurrent()
        assertEquals(listOf("a1"), w.env.sendJournal.current.entries.map { it.actionId })
        assertEquals(2, reads)
    }

    /** A read that keeps failing is tried once more for a start during it, not in a loop. */
    @Test
    fun aStartDuringAFailingReadRetriesOnceNotForever() = runTest {
        val w = WalletWorld(this)
        w.app.store.putString(SendJournal.ENTRY, "[${storedEntry("spike-voter", "a1", "ab")}]")
        w.app.store.failingReads[SendJournal.ENTRY] = locked
        var reads = 0
        w.app.store.beforeGet = { name ->
            if (name == SendJournal.ENTRY) {
                reads++
                if (reads == 1) w.env.sendJournal.start()
                // a loop ends here (the store opens) rather than hanging the test
                if (reads > 5) w.app.store.failingReads.clear()
            }
        }
        w.env.sendJournal.start()
        testScheduler.advanceUntilIdle()
        assertEquals(2, reads)
        assertTrue(w.env.sendJournal.current.entries.isEmpty())
    }

    companion object {
        private const val HAS_KEY = "3f0c2e9a-1b7d-4c55-9e2a-6d8f0b1c2a3e"
    }
}
