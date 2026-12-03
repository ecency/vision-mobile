package com.ecency.core.app

import com.ecency.core.api.broadcast.Amounts
import com.ecency.core.api.broadcast.BroadcastException
import com.ecency.core.api.broadcast.Dec
import com.ecency.core.api.broadcast.WalletOps
import com.ecency.core.api.rpc.HttpResult
import com.ecency.core.auth.CryptoJsCipher
import com.ecency.core.hive.KeyRole
import com.ecency.core.secure.AuthType
import com.ecency.core.secure.KeyVault
import com.ecency.core.secure.VaultAccount
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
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
        // the device clock follows the virtual time from the real time (the broadcaster signs on the real clock)
        val base = kotlin.time.Clock.System.now().toEpochMilliseconds()
        w.app.clock = { base + testScheduler.currentTime }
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
