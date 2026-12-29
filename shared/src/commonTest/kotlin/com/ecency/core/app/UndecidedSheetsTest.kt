package com.ecency.core.app

import com.ecency.core.api.rpc.HttpResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The sheets that send (tip, Delegate RC) cover the app: they stay while the send goes out, not while the chain is asked about it. */
class UndecidedSheetsTest {
    private fun world(scope: TestScope) = WalletWorld(scope).also { w ->
        val start = scope.testScheduler.currentTime
        val base = kotlin.time.Clock.System.now().toEpochMilliseconds()
        w.app.clock = { base + scope.testScheduler.currentTime - start }
        w.env.api.broadcaster.nowMillis = { w.app.clock() }
        // the connection drops two seconds after the transaction left
        w.broadcastAnswer = { delay(2_000); throw IllegalStateException("connection reset by peer") }
    }

    private fun TestScope.pass(millis: Long) {
        testScheduler.advanceTimeBy(millis)
        testScheduler.runCurrent()
    }

    private fun TestScope.confirmedTip(w: WalletWorld): TipModel {
        val tip = w.env.tipModel("spike-author", "a-post")
        tip.start()
        testScheduler.advanceUntilIdle()
        assertTrue(tip.current.closable)
        tip.setAmount("1")
        tip.send()
        tip.confirm()
        pass(1_000)
        return tip
    }

    @Test
    fun aTipsSheetClosesWhileTheChainIsAskedNotWhileItSends() = runTest {
        val tip = confirmedTip(world(this))
        assertIs<SendPhase.Sending>(tip.current.phase)
        assertFalse(tip.current.closable, "the transaction is on its way")
        pass(60_000)
        assertIs<SendPhase.Checking>(tip.current.phase)
        assertTrue(tip.current.closable, "the outcome may take minutes: the app is not locked meanwhile")
        assertFalse(tip.current.sendEnabled, "and nothing can be sent a second time from it")
    }

    @Test
    fun aTipDecidedAfterItsSheetClosedCountsAndReadsTheWallet() = runTest {
        val w = world(this)
        var count = 2
        w.http["/private-api/post-tips"] = { HttpResult(200, """{"meta":{"count":$count,"totals":{}},"list":[]}""") }
        w.env.wallet.start()
        val post = w.env.postTipsModel("spike-author", "a-post")
        post.start()
        testScheduler.advanceUntilIdle()
        var walletRead = 0
        backgroundScope.launch { w.env.events.collect { if (it is AppEvent.WalletSent) walletRead++ } }
        val tip = confirmedTip(w)
        pass(60_000)
        assertTrue(tip.current.closable)
        tip.close()
        assertEquals("2", post.current.countText)
        count = 3
        w.statusAnswer = { "\"within_irreversible_block\"" }
        testScheduler.advanceUntilIdle()
        assertEquals(WalletCopy.SUCCESSFUL, w.env.ui.current.toast?.text, "the outcome is told")
        assertEquals("3", post.current.countText, "the post counts it")
        assertEquals(2, walletRead, "the balance is read again, and once more for the side chain")
    }

    /** The forms on screens of their own can be left while a send runs: the balance follows the same way. */
    @Test
    fun aTransferDecidedAfterItsFormWasLeftReadsTheWallet() = runTest {
        val w = world(this)
        w.env.wallet.start()
        testScheduler.advanceUntilIdle()
        var walletRead = 0
        backgroundScope.launch { w.env.events.collect { if (it is AppEvent.WalletSent) walletRead++ } }
        val form = w.env.transferModel(AppScreen.Transfer("transfer", "HIVE", "hive", "spike-bob"))!!
        form.start()
        testScheduler.advanceUntilIdle()
        form.setAmount("1")
        testScheduler.advanceUntilIdle()
        form.next()
        testScheduler.advanceUntilIdle()
        form.confirm()
        pass(60_000)
        assertIs<SendPhase.Checking>(form.current.phase)
        form.close()
        w.statusAnswer = { "\"within_irreversible_block\"" }
        testScheduler.advanceUntilIdle()
        assertEquals(2, walletRead, "the balance is read again, and once more for the side chain")
    }

    @Test
    fun anRcDelegationsSheetClosesWhileTheChainIsAskedNotWhileItSends() = runTest {
        val w = world(this)
        w.rpc["rc_api.find_rc_accounts"] = {
            """{"rc_accounts":[{"account":"${w.user}","rc_manabar":{"current_mana":900000000000,"last_update_time":0},"max_rc":900000000000,"received_delegated_rc":0}]}"""
        }
        w.rpc["rc_api.list_rc_direct_delegations"] = { """{"rc_direct_delegations":[]}""" }
        val rc = w.env.rcDelegateModel("spike-bob")
        rc.start()
        testScheduler.advanceUntilIdle()
        assertTrue(rc.current.closable)
        rc.setAmount("10")
        rc.review()
        rc.confirm()
        pass(1_000)
        assertIs<SendPhase.Sending>(rc.current.phase)
        assertFalse(rc.current.closable, "the transaction is on its way")
        pass(60_000)
        assertIs<SendPhase.Checking>(rc.current.phase)
        assertTrue(rc.current.closable)
        assertFalse(rc.current.reviewEnabled || rc.current.canRemove, "nothing can be sent a second time from it")
        rc.close()
        w.statusAnswer = { "\"within_irreversible_block\"" }
        testScheduler.advanceUntilIdle()
        assertEquals(WalletCopy.SUCCESSFUL, w.env.ui.current.toast?.text, "the outcome is told")
    }
}
