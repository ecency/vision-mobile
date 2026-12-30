package com.ecency.core.app

import com.ecency.core.api.FakeTransport
import com.ecency.core.api.Sent
import com.ecency.core.api.broadcast.WalletOps
import com.ecency.core.hive.ChainTime
import com.ecency.core.hive.KeyRole
import com.ecency.core.secure.InMemorySecureStore
import com.ecency.core.secure.SecureStoreException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The restart journal and a send this run of the app still works on: the send decides itself, the journal knows what it sent. */
class SendJournalRunningTest {
    private fun world(scope: TestScope, store: InMemorySecureStore = InMemorySecureStore()) = WalletWorld(scope, store = store).also { w ->
        val start = scope.testScheduler.currentTime
        val base = kotlin.time.Clock.System.now().toEpochMilliseconds()
        w.app.clock = { base + scope.testScheduler.currentTime - start }
        w.env.api.broadcaster.nowMillis = { w.app.clock() }
    }

    private fun send(w: WalletWorld, id: String = "a1", amount: String = "1.000 HIVE", memo: String = "") =
        w.env.walletSends.send(w.user, WalletOps.ops(listOf(WalletOps.transfer(w.user, "spike-bob", amount, memo))), KeyRole.ACTIVE, id)

    private fun TestScope.pass(millis: Long) {
        testScheduler.advanceTimeBy(millis)
        testScheduler.runCurrent()
    }

    /** The transactions a restart would ask the chain about now. */
    private fun WalletWorld.journaled(): List<String> =
        app.store.getString(SendJournal.ENTRY)?.let { raw -> Json.parseToJsonElement(raw).jsonArray.map { it.jsonObject.getValue("txId").jsonPrimitive.content } }.orEmpty()

    /** The transaction sent first never got into a block; a later one did. */
    private fun WalletWorld.rulesOutTheFirst() {
        val first = TestApp.signedTxId(app.broadcasts().first())
        statusAnswer = { if (first in it.params.toString()) "\"expired_irreversible\"" else "\"within_reversible_block\"" }
    }

    private val lost: suspend (Sent) -> com.ecency.core.api.rpc.HttpResult = { throw IllegalStateException("connection reset by peer") }

    @Test
    fun aPullToRefreshLeavesASendThatStillRunsToItself() = runTest {
        val w = world(this)
        w.broadcastAnswer = lost
        send(w)
        pass(45_000)
        assertIs<SendPhase.Checking>(w.env.walletSends.phase("a1"))
        // the chain rules the transaction out: the send signs it anew at its next look, so no notice says that it ended
        w.rulesOutTheFirst()
        w.broadcastAnswer = { FakeTransport.result(it, "{}") }
        w.env.sendJournal.recheck()
        testScheduler.runCurrent()
        assertEquals(listOf<JournalOutcome?>(null), w.env.sendJournal.current.entries.map { it.outcome }, "the send decides, not the journal")
        assertFalse(w.env.sendJournal.current.checking, "nothing for the journal to ask")
        pass(60_000)
        assertIs<SendPhase.Done>(w.env.walletSends.phase("a1"))
        assertEquals(2, w.app.broadcasts().map { TestApp.signedTxId(it) }.distinct().size, "signed anew once")
        assertTrue(w.env.sendJournal.current.entries.isEmpty())
    }

    /** A pull to refresh and a send that ends in doubt can ask in the same moment. */
    @Test
    fun askedTwiceAtOnceTheJournalAsksTheChainOnce() = runTest {
        val w = world(this)
        w.env.sendJournal.start()
        testScheduler.runCurrent()
        var lookups = 0
        w.statusAnswer = { lookups++; "\"unknown\"" }
        w.env.sendJournal.record(w.user, "a1", "transfer", "ab".repeat(20), ChainTime.fromEpochSeconds(w.app.clock() / 1000 + 60))
        repeat(2) { w.env.sendJournal.recheck() }
        testScheduler.runCurrent()
        assertEquals(1, lookups)
        assertTrue(w.env.sendJournal.current.checking)
        pass(6_000)
        assertEquals(2, lookups)
        w.statusAnswer = { "\"within_reversible_block\"" }
        pass(20_000)
        assertFalse(w.env.sendJournal.current.checking)
        assertEquals(listOf<JournalOutcome?>(JournalOutcome.WENT_THROUGH), w.env.sendJournal.current.entries.map { it.outcome })
    }

    @Test
    fun everyTransactionIsInTheJournalBeforeItLeaves() = runTest {
        val w = world(this)
        val atSend = mutableListOf<Pair<String, List<String>>>()
        w.broadcastAnswer = { atSend += TestApp.signedTxId(it) to w.journaled(); lost(it) }
        send(w)
        pass(45_000)
        w.rulesOutTheFirst()
        w.broadcastAnswer = { atSend += TestApp.signedTxId(it) to w.journaled(); FakeTransport.result(it, "{}") }
        pass(60_000)
        assertIs<SendPhase.Done>(w.env.walletSends.phase("a1"))
        assertEquals(2, atSend.map { it.first }.distinct().size, "signed anew once")
        atSend.forEach { (sent, journaled) -> assertEquals(listOf(sent), journaled) }
        assertNull(w.app.store.getString(SendJournal.ENTRY), "settled")
    }

    @Test
    fun aRestartInTheMiddleOfASendAsksTheChainAboutIt() = runTest {
        for ((status, outcome) in listOf("within_reversible_block" to JournalOutcome.WENT_THROUGH, "expired_irreversible" to JournalOutcome.NOT_SENT)) {
            val w = world(this)
            w.broadcastAnswer = { delay(600_000); FakeTransport.result(it, "{}") }
            send(w)
            pass(1_000)
            // the app ends here, and starts again
            val again = world(this, w.app.store)
            again.statusAnswer = { "\"$status\"" }
            again.env.sendJournal.start()
            pass(1_000)
            assertEquals(listOf<JournalOutcome?>(outcome), again.env.sendJournal.current.forAccount(w.user).map { it.outcome }, status)
        }
    }

    @Test
    fun aSendThatIsNotInDoubtShowsNoNotice() = runTest {
        for (refused in listOf(false, true)) {
            val w = world(this)
            val shown = mutableSetOf<JournalEntry>()
            backgroundScope.launch { w.env.sendJournal.state.collect { shown += it.forAccount(w.user) } }
            w.broadcastAnswer = {
                delay(2_000)
                if (refused) FakeTransport.error(it, -32003, "Assert Exception:Account does not have sufficient funds for transfer.") else FakeTransport.result(it, "{}")
            }
            send(w)
            // a pull to refresh meanwhile asks nothing about it either
            pass(1_000)
            w.env.sendJournal.recheck()
            pass(10_000)
            assertTrue(if (refused) w.env.walletSends.phase("a1") is SendPhase.Failed else w.env.walletSends.phase("a1") is SendPhase.Done, "refused $refused")
            assertEquals(emptySet(), shown, "refused $refused")
            assertNull(w.app.store.getString(SendJournal.ENTRY), "refused $refused")
            assertEquals(emptySet(), w.env.sendJournal.current.sending, "refused $refused")
        }
    }

    @Test
    fun aSendInDoubtShowsItsNoticeUntilItIsDecided() = runTest {
        val w = world(this)
        val notices = mutableListOf(0)
        backgroundScope.launch { w.env.sendJournal.state.collect { s -> s.forAccount(w.user).size.let { if (it != notices.last()) notices += it } } }
        w.broadcastAnswer = { delay(2_000); lost(it) }
        send(w)
        pass(1_000)
        assertEquals(listOf(0), notices, "nothing is in doubt yet")
        pass(44_000)
        assertEquals(listOf(0, 1), notices)
        // signed anew after the chain ruled the first one out: the send as a whole is still not known to be through
        w.statusAnswer = { "\"expired_irreversible\"" }
        pass(40_000)
        assertEquals(2, w.app.broadcasts().map { TestApp.signedTxId(it) }.distinct().size, "signed anew once")
        assertEquals(listOf(0, 1), notices)
    }

    /** The answers of the first try were lost. The server that has the transaction says so at the next one, which is no block yet. */
    @Test
    fun aPaymentWhoseAnswerWasLostIsCheckedUntilABlockHasIt() = runTest {
        for (inABlock in listOf(true, false)) {
            val w = world(this)
            w.broadcastAnswer = lost
            w.statusAnswer = { "\"within_mempool\"" }
            send(w)
            pass(2_000)
            val first = TestApp.signedTxId(w.app.broadcasts().first())
            w.broadcastAnswer = { if (TestApp.signedTxId(it) == first) FakeTransport.error(it, -32000, "Duplicate transaction check failed") else FakeTransport.result(it, "{}") }
            pass(20_000)
            assertIs<SendPhase.Checking>(w.env.walletSends.phase("a1"), "no block has it yet")
            if (inABlock) w.statusAnswer = { "\"within_reversible_block\"" } else w.rulesOutTheFirst()
            pass(180_000)
            assertIs<SendPhase.Done>(w.env.walletSends.phase("a1"))
            // ruled out by the chain, the same payment went out as a new transaction, by itself and once
            assertEquals(if (inABlock) 1 else 2, w.app.broadcasts().map { TestApp.signedTxId(it) }.distinct().size, "in a block $inABlock")
        }
    }

    /** "Successful" is the word of one server. The screen waits for no more; the journal does, unseen. */
    @Test
    fun aPaymentAServerTookIsFollowedUnseenUntilABlockHasIt() = runTest {
        val w = world(this)
        val shown = mutableSetOf<JournalEntry>()
        backgroundScope.launch { w.env.sendJournal.state.collect { shown += it.forAccount(w.user) } }
        w.statusAnswer = { "\"within_mempool\"" }
        send(w)
        pass(1_000)
        assertIs<SendPhase.Done>(w.env.walletSends.phase("a1"))
        pass(60_000)
        assertEquals(listOf(TestApp.signedTxId(w.app.broadcasts().single())), w.journaled(), "no block has it yet")
        w.statusAnswer = { "\"within_reversible_block\"" }
        pass(31_000)
        assertNull(w.app.store.getString(SendJournal.ENTRY), "a block has it")
        assertEquals(emptySet(), shown, "nothing to tell")
    }

    @Test
    fun aPaymentAServerTookThatNeverGotIntoABlockIsTold() = runTest {
        for (restart in listOf(false, true)) {
            var w = world(this)
            w.statusAnswer = { "\"within_mempool\"" }
            send(w)
            pass(1_000)
            assertIs<SendPhase.Done>(w.env.walletSends.phase("a1"))
            if (restart) w = world(this, w.app.store).also { it.env.sendJournal.start() }
            w.statusAnswer = { "\"expired_irreversible\"" }
            pass(31_000)
            val told = "Your transfer from @${w.user} did not go through. Nothing was sent; you can start it again."
            val notices = w.env.sendJournal.current.forAccount(w.user)
            assertEquals(listOf(told), notices.map { it.message }, "restart $restart")
            // the notice waits on the Wallet tab; whoever is elsewhere hears it at once
            assertEquals(told, w.env.ui.current.toast?.text, "restart $restart")
            w.env.sendJournal.dismiss(notices.single())
            pass(1_000)
            assertNull(w.app.store.getString(SendJournal.ENTRY))
        }
    }

    /** The app ended right after "Successful". What the chain can no longer say is no reason to take that back. */
    @Test
    fun aPaymentAServerTookIsNotDoubtedAfterARestart() = runTest {
        for (status in listOf("within_irreversible_block", "too_old")) {
            val w = world(this)
            send(w)
            pass(1_000)
            assertEquals(1, w.journaled().size, "still followed")
            val again = world(this, w.app.store)
            again.statusAnswer = { "\"$status\"" }
            val shown = mutableSetOf<JournalEntry>()
            backgroundScope.launch { again.env.sendJournal.state.collect { shown += it.forAccount(w.user) } }
            again.env.sendJournal.start()
            pass(1_000)
            assertEquals(emptySet(), shown, status)
            assertNull(again.app.store.getString(SendJournal.ENTRY), status)
            assertNull(again.env.ui.current.toast, status)
        }
    }

    /** The journal holds a number of sends. Those a server took make room; one in doubt never does, and only such ones hold up the next. */
    @Test
    fun paymentsServersTookMakeRoomInTheJournal() = runTest {
        val w = world(this)
        w.statusAnswer = { "\"within_mempool\"" }
        w.broadcastAnswer = lost
        send(w)
        pass(100)
        val inDoubt = w.journaled().single()
        w.broadcastAnswer = { FakeTransport.result(it, "{}") }
        repeat(SendJournal.MAX_ENTRIES + 5) { n ->
            send(w, "b$n", "2.${(100 + n)} HIVE")
            pass(100)
            assertIs<SendPhase.Done>(w.env.walletSends.phase("b$n"), "payment $n")
        }
        assertEquals(SendJournal.MAX_ENTRIES, w.journaled().size)
        assertTrue(inDoubt in w.journaled(), "the one in doubt stays")
        assertEquals(TestApp.signedTxId(w.app.broadcasts().last()), w.journaled().last(), "and so does the latest")
    }

    /** The question of the payment under way, null when it went out without one. */
    private fun WalletWorld.asked(): String? = (env.signing.current.prompt as? SigningPrompt.SendAgain)?.message

    private val notConfirmed = "The same transfer from @spike-voter is not confirmed yet. If you continue, both may go through."

    /** Closing the app is what people do when something hangs. The next run knows the payment it left in doubt. */
    @Test
    fun aPaymentLeftInDoubtIsAskedAboutAfterARestartToo() = runTest {
        val first = world(this)
        first.broadcastAnswer = lost
        send(first)
        pass(2_000)
        val left = first.app.store.getString(SendJournal.ENTRY)!!
        val cases = listOf(
            "unknown" to notConfirmed,
            // no server can tell any more
            "too_old" to notConfirmed,
            "within_irreversible_block" to "The same transfer from @spike-voter has already gone through. If you continue, it is sent a second time.",
            "expired_irreversible" to null,
        )
        for ((status, question) in cases) {
            val w = world(this, InMemorySecureStore().also { it.putString(SendJournal.ENTRY, left) })
            w.statusAnswer = { "\"$status\"" }
            w.env.sendJournal.start()
            pass(1_000)
            send(w, "a2")
            pass(1_000)
            assertEquals(question, w.asked(), status)
            assertEquals(if (question == null) 1 else 0, w.app.broadcasts().size, status)
            if (question == null) continue
            // meant all the same: it goes out
            w.app.lookAt((w.env.signing.current.prompt as SigningPrompt.SendAgain).id)
            w.env.signing.sendAgain((w.env.signing.current.prompt as SigningPrompt.SendAgain).id)
            pass(1_000)
            assertIs<SendPhase.Done>(w.env.walletSends.phase("a2"), status)
            // another amount, another memo: another payment
            send(w, "a3", amount = "1.001 HIVE")
            send(w, "a4", memo = "for the book")
            pass(1_000)
            assertNull(w.asked(), status)
            assertEquals(3, w.app.broadcasts().size, status)
        }
    }

    /** A link that starts the app may ask for the payment before anything of the last run was read. */
    @Test
    fun aPaymentMadeBeforeTheJournalWasReadIsAskedAboutToo() = runTest {
        for (starting in listOf(false, true)) {
            val first = world(this)
            first.broadcastAnswer = lost
            send(first)
            pass(2_000)
            val w = world(this, first.app.store)
            w.statusAnswer = { "\"unknown\"" }
            if (starting) w.env.sendJournal.start()
            send(w, "a2")
            pass(1_000)
            assertEquals(notConfirmed, w.asked(), "starting $starting")
            assertEquals(0, w.app.broadcasts().size, "starting $starting")
        }
    }

    /** The user read what became of it: the same payment is a new one. */
    @Test
    fun aPaymentWhoseNoticeWasReadAsksNothing() = runTest {
        val first = world(this)
        first.broadcastAnswer = lost
        send(first)
        pass(2_000)
        val w = world(this, first.app.store)
        w.statusAnswer = { "\"within_irreversible_block\"" }
        w.env.sendJournal.start()
        pass(1_000)
        w.env.sendJournal.dismiss(w.env.sendJournal.current.forAccount(w.user).single())
        pass(1_000)
        send(w, "a2")
        pass(1_000)
        assertNull(w.asked())
        assertIs<SendPhase.Done>(w.env.walletSends.phase("a2"))
    }

    /** A send still asking the chain writes what it hears; the logout stops it before it clears what is kept of the account. */
    @Test
    fun aLogoutLeavesNothingOfASendInTheJournal() = runTest {
        val w = world(this)
        w.broadcastAnswer = lost
        w.statusAnswer = { "\"unknown\"" }
        send(w)
        pass(100_000)
        assertIs<SendPhase.Checking>(w.env.walletSends.phase("a1"))
        val asked = CompletableDeferred<Unit>()
        w.gates["transaction_status_api.find_transaction"] = asked
        pass(30_000)
        w.app.store.beforeGet = { if (it == SendJournal.ENTRY) asked.complete(Unit) }
        w.env.session.logout(w.user)
        pass(1_000)
        w.app.store.beforeGet = null
        assertNull(w.app.store.getString(SendJournal.ENTRY))
        assertEquals(emptyList(), w.env.sendJournal.current.entries)
    }

    /** The screen stops waiting after a quarter of an hour, and nobody knows more than before. */
    @Test
    fun aPaymentNobodyCouldConfirmIsAskedAboutInTheSameRun() = runTest {
        val w = world(this)
        w.broadcastAnswer = lost
        w.statusAnswer = { "\"unknown\"" }
        send(w)
        pass(WalletSends.CHECK_BOUND_MILLIS + 120_000)
        assertIs<SendPhase.Unconfirmed>(w.env.walletSends.phase("a1"))
        w.broadcastAnswer = { FakeTransport.result(it, "{}") }
        send(w, "a2")
        pass(1_000)
        assertEquals(notConfirmed, w.asked())
    }

    /** The screen stopped waiting: the journal goes on asking, and its notice ends with what it hears. */
    @Test
    fun aPaymentTheScreenGaveUpOnIsStillFollowed() = runTest {
        for ((status, outcome) in listOf("within_irreversible_block" to JournalOutcome.WENT_THROUGH, "expired_irreversible" to JournalOutcome.NOT_SENT)) {
            val w = world(this)
            w.broadcastAnswer = lost
            w.statusAnswer = { "\"unknown\"" }
            send(w)
            pass(WalletSends.CHECK_BOUND_MILLIS + 120_000)
            assertIs<SendPhase.Unconfirmed>(w.env.walletSends.phase("a1"))
            assertEquals(listOf<JournalOutcome?>(null), w.env.sendJournal.current.forAccount(w.user).map { it.outcome })
            w.statusAnswer = { "\"$status\"" }
            pass(60_000)
            assertEquals(listOf<JournalOutcome?>(outcome), w.env.sendJournal.current.forAccount(w.user).map { it.outcome }, status)
        }
    }

    /** Without an answer for an hour nobody asks any more, and the notice says so; the next look asks the chain anew. */
    @Test
    fun aNoticeSaysThatNobodyCouldTell() = runTest {
        val w = world(this)
        w.broadcastAnswer = lost
        w.statusAnswer = { "\"unknown\"" }
        send(w)
        pass(WalletSends.CHECK_BOUND_MILLIS + 2 * 3_600_000)
        assertFalse(w.env.sendJournal.current.checking)
        assertEquals(listOf<JournalOutcome?>(JournalOutcome.UNCONFIRMED), w.env.sendJournal.current.forAccount(w.user).map { it.outcome })
        w.statusAnswer = { "\"within_irreversible_block\"" }
        w.env.sendJournal.recheck()
        pass(1_000)
        assertEquals(listOf<JournalOutcome?>(JournalOutcome.WENT_THROUGH), w.env.sendJournal.current.forAccount(w.user).map { it.outcome })
    }

    /** The chain's clock ends the wait, or no server remembers so far back: nobody knows more than before then either. */
    @Test
    fun aPaymentTheChainCannotTellAboutKeepsItsNoticeAndIsAskedAbout() = runTest {
        for ((status, everyAnswerLost) in listOf("\"too_old\"" to true, "\"too_old\"" to false, "null" to true)) for (restart in listOf(false, true)) {
            val case = "$status, every answer lost $everyAnswerLost, restart $restart"
            val first = world(this)
            // one lost answer is enough: the next server's word ends no doubt, so the chain is asked in the same try
            var sent = 0
            first.broadcastAnswer = { if (everyAnswerLost || sent++ == 0) lost(it) else FakeTransport.result(it, "{}") }
            first.statusAnswer = { status }
            first.chainClock = { first.app.clock() }
            send(first)
            pass(13 * 60_000)
            assertIs<SendPhase.Unconfirmed>(first.env.walletSends.phase("a1"), case)
            val w = if (restart) world(this, first.app.store).also { it.env.sendJournal.start() } else first
            pass(1_000)
            val notice = "Could not confirm whether your transfer from @${w.user} went through. Please check your wallet or history; start it again only if it is not there."
            assertEquals(listOf(notice), w.env.sendJournal.current.forAccount(w.user).map { it.message }, case)
            assertEquals(emptyList(), w.env.sendJournal.current.forAccount("spike-bob"), case)
            // it is closed: it holds up no other payment, however many there are
            assertEquals(0, w.env.sendJournal.current.entries.count { it.inDoubt }, case)
            w.broadcastAnswer = { FakeTransport.result(it, "{}") }
            val before = w.app.broadcasts().size
            send(w, "a2")
            pass(2_000)
            assertEquals(notConfirmed, w.asked(), case)
            assertEquals(before, w.app.broadcasts().size, case)
            // the user looked, and read the notice: the same payment is a new one
            w.env.signing.cancel()
            w.env.sendJournal.dismiss(w.env.sendJournal.current.forAccount(w.user).single())
            pass(1_000)
            send(w, "a3")
            pass(1_000)
            assertNull(w.asked(), case)
            assertEquals(before + 1, w.app.broadcasts().size, case)
        }
    }

    /** A transaction lives as long as the phone's clock said when it was signed, which the chain takes up to an hour ahead. */
    @Test
    fun aPaymentAServerTookIsToldHoweverFarThePhonesClockIsAhead() = runTest {
        for (ahead in listOf(0, 10, 58)) {
            val w = world(this)
            val clock = w.app.clock
            w.app.clock = { clock() + ahead * 60_000L }
            w.chainClock = clock
            w.statusAnswer = { r ->
                val expires = ChainTime.toEpochSeconds(r.params.jsonObject.getValue("expiration").jsonPrimitive.content) * 1000
                if (clock() < expires) "\"unknown\"" else if (clock() < expires + 60_000) "\"expired_reversible\"" else "\"expired_irreversible\""
            }
            send(w)
            pass(1_000)
            assertIs<SendPhase.Done>(w.env.walletSends.phase("a1"), "$ahead minutes ahead")
            pass((ahead + 3) * 60_000L)
            val told = "Your transfer from @${w.user} did not go through. Nothing was sent; you can start it again."
            assertEquals(listOf(told), w.env.sendJournal.current.forAccount(w.user).map { it.message }, "$ahead minutes ahead")
        }
    }

    /** The journal has asked about an older entry for so long that it is about to stop. A payment made now has all its time all the same. */
    @Test
    fun aPaymentAServerTookIsFollowedHoweverLongTheJournalAskedAboutAnother() = runTest {
        val start = world(this).app.clock()
        fun withAnOldEntry(): Pair<WalletWorld, MutableList<Long>> {
            val old = """[{"account":"spike-voter","actionId":"a0","txId":"${"ab".repeat(20)}","expiration":"${ChainTime.fromEpochSeconds(start / 1000)}","operation":"transfer"}]"""
            val w = world(this, InMemorySecureStore().also { it.putString(SendJournal.ENTRY, old) })
            val began = testScheduler.currentTime
            val asked = mutableListOf<Long>()
            w.statusAnswer = { asked += testScheduler.currentTime - began; "\"unknown\"" }
            w.env.sendJournal.start()
            return w to asked
        }
        val (_, all) = withAnOldEntry()
        pass(3 * 3_600_000L)
        assertTrue(all.last() < 2 * 3_600_000L, "it stops by itself: ${all.last()}")
        // while it still asks, and in the pause after its last question
        for (before in listOf(-1_000L, 1_000L)) {
            val (w, _) = withAnOldEntry()
            pass(all.last() + before)
            send(w)
            pass(1_000)
            assertIs<SendPhase.Done>(w.env.walletSends.phase("a1"), "$before")
            val mine = TestApp.signedTxId(w.app.broadcasts().single())
            pass(60_000)
            w.statusAnswer = { if (mine in it.params.toString()) "\"expired_irreversible\"" else "\"unknown\"" }
            pass(60_000)
            assertEquals(JournalOutcome.NOT_SENT, w.env.sendJournal.current.entries.first { it.actionId == "a1" }.outcome, "$before")
        }
    }

    @Test
    fun aPaymentAServerTookAsksNothingWhileItIsFollowed() = runTest {
        val w = world(this)
        w.statusAnswer = { "\"within_mempool\"" }
        send(w)
        pass(1_000)
        assertEquals(1, w.journaled().size, "no block has it yet")
        send(w, "a2")
        pass(1_000)
        assertNull(w.asked())
        assertIs<SendPhase.Done>(w.env.walletSends.phase("a2"))
        assertEquals(2, w.app.broadcasts().size)
    }

    /** An entry without a mark names no payment to compare with, and a store that does not answer names none either. */
    @Test
    fun withoutAStoredPaymentToCompareNothingIsAskedAndNothingWaits() = runTest {
        val entry = """[{"account":"spike-voter","actionId":"a0","txId":"${"ab".repeat(20)}","expiration":"2026-10-06T11:00:00","operation":"transfer"}]"""
        for (refuses in listOf(false, true)) {
            val w = world(this, InMemorySecureStore().also { it.putString(SendJournal.ENTRY, entry) })
            w.statusAnswer = { "\"unknown\"" }
            if (refuses) w.app.store.failingReads[SendJournal.ENTRY] = SecureStoreException.Unavailable(-25308, untilUnlock = true)
            w.env.sendJournal.start()
            send(w)
            pass(1_000)
            assertNull(w.asked(), "refuses $refuses")
            assertIs<SendPhase.Done>(w.env.walletSends.phase("a1"), "refuses $refuses")
        }
    }

    /** What is stored tells whether another payment is equal, and nothing about this one; two equal ones do not even look alike. */
    @Test
    fun theStoredPaymentNamesNoAmountPersonOrMemo() = runTest {
        val w = world(this)
        w.broadcastAnswer = lost
        send(w, "a1", memo = "for the book")
        pass(1_000)
        send(w, "a2", memo = "for the book")
        pass(100)
        w.app.lookAt((w.env.signing.current.prompt as SigningPrompt.SendAgain).id)
        w.env.signing.sendAgain((w.env.signing.current.prompt as SigningPrompt.SendAgain).id)
        pass(1_000)
        val stored = w.app.store.getString(SendJournal.ENTRY)!!
        for (word in listOf("spike-bob", "1.000", "HIVE", "book")) assertFalse(word in stored, "$word in $stored")
        val marks = Json.parseToJsonElement(stored).jsonArray.mapNotNull { it.jsonObject["payment"]?.jsonPrimitive?.content }
        assertEquals(2, marks.toSet().size, "each has a salt of its own")
    }

    @Test
    fun aStoreThatRefusesStopsNoSend() = runTest {
        val w = world(this)
        w.app.store.failingReads[SendJournal.ENTRY] = SecureStoreException.Unavailable(-25308, untilUnlock = true)
        send(w)
        pass(10_000)
        assertIs<SendPhase.Done>(w.env.walletSends.phase("a1"))
        assertEquals(1, w.app.broadcasts().size)
        assertTrue(w.env.sendJournal.current.entries.isEmpty())
    }
}
