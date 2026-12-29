package com.ecency.core.app

import com.ecency.core.api.rpc.HttpResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

/**
 * Points bought while a form that spends them, or the wallet, is open: Ecency credits a pack some seconds after it took
 * the order, and both show it without being left and opened again (RN rcTopUp read its balance on every focus).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PointsBoughtTest {
    private var points = "20.000"

    private fun world(scope: TestScope): WalletWorld {
        val w = WalletWorld(scope)
        w.http["/private-api/points"] = { HttpResult(200, """{"points":"$points","unclaimed_points":"0"}""") }
        w.http["/private-api/rc-delegation-price"] = { HttpResult(200, """[{"duration":1,"price":100}]""") }
        w.http["/private-api/purchase-order"] = { HttpResult(201, "{}") }
        w.http["/wallet-api/portfolio-v2"] = { HttpResult(200, WalletWorld.PORTFOLIO.replace("1500.5", points)) }
        w.env.store = FakeStore()
        w.env.purchases.start()
        return w
    }

    private fun portfolioReads(w: WalletWorld) = w.app.authBackend.sent.count { "/wallet-api/portfolio-v2" in it.url }

    @Test
    fun aPackBoughtForATopUpUnblocksIt() = runTest {
        val w = world(this)
        val m = w.env.redeemModel(RedeemKind.RC_TOPUP, "")
        m.start()
        testScheduler.advanceUntilIdle()
        assertTrue(m.current.insufficient)
        assertFalse(m.current.enabled)

        w.env.purchases.buy("199points", PurchaseTarget(user = w.user))
        testScheduler.advanceTimeBy(4_000)
        assertEquals(20.0, m.current.balance, "the order is taken, the Points are not there yet")
        points = "220.000"
        testScheduler.advanceTimeBy(10_000)
        assertEquals(220.0, m.current.balance)
        assertFalse(m.current.insufficient)
        assertTrue(m.current.enabled)
        m.close()
    }

    @Test
    fun aPackCreditedLateShowsToo() = runTest {
        val w = world(this)
        val m = w.env.redeemModel(RedeemKind.BOOST_PLUS, "")
        m.start()
        testScheduler.advanceUntilIdle()
        w.env.purchases.buy("199points", PurchaseTarget(user = w.user))
        testScheduler.advanceTimeBy(20_000)
        points = "220.000"
        testScheduler.advanceTimeBy(20_000)
        assertEquals(220.0, m.current.balance)
        m.close()
    }

    /** Bought in a browser, or given by someone: the screen reads it when it is shown again. */
    @Test
    fun comingBackToTheFormReadsTheBalanceAgain() = runTest {
        val w = world(this)
        val m = w.env.redeemModel(RedeemKind.RC_TOPUP, "")
        m.start()
        testScheduler.advanceUntilIdle()
        points = "220.000"
        m.start()
        testScheduler.advanceUntilIdle()
        assertEquals(220.0, m.current.balance)
        assertEquals(1, m.current.prices.size)
        assertEquals(1, w.app.authBackend.sent.count { "rc-delegation-price" in it.url }, "only the balance is read again")
        m.close()
    }

    @Test
    fun anOlderBalanceAnsweredLateNeverReplacesANewerOne() = runTest {
        val w = world(this)
        val held = CompletableDeferred<Unit>()
        var reads = 0
        w.app.authBackend.gate = { r -> if (r.url.endsWith("/private-api/points") && reads++ == 0) held.await() }
        val answers = mutableListOf("220.000", "20.000")
        w.http["/private-api/points"] = { HttpResult(200, """{"points":"${answers.removeAt(0)}","unclaimed_points":"0"}""") }
        val m = w.env.redeemModel(RedeemKind.RC_TOPUP, "")
        m.start()
        testScheduler.advanceUntilIdle()
        m.start()
        testScheduler.advanceUntilIdle()
        assertEquals(220.0, m.current.balance)
        held.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertEquals(220.0, m.current.balance, "the read of before the purchase")
        m.close()
    }

    @Test
    fun theWalletShowsThePackWithoutAPull() = runTest {
        val w = world(this)
        w.env.wallet.start()
        testScheduler.advanceUntilIdle()
        fun shown() = w.env.wallet.current.rows.first { it.symbol == "POINTS" }.balanceText
        assertEquals("20.000", shown())
        w.env.purchases.buy("199points", PurchaseTarget(user = w.user))
        testScheduler.advanceTimeBy(4_000)
        points = "220.000"
        testScheduler.advanceTimeBy(10_000)
        assertEquals("220.000", shown())
        assertFalse(w.env.wallet.current.isUpdating)
        testScheduler.advanceUntilIdle()
        val reads = portfolioReads(w)
        // other products change no balance
        w.env.purchases.buy(PurchaseSkus.BOOST, PurchaseTarget(user = w.user))
        testScheduler.advanceUntilIdle()
        assertEquals(reads, portfolioReads(w))
    }

    @Test
    fun aWalletNeverOpenedIsNotReadForAPurchase() = runTest {
        val w = world(this)
        w.env.purchases.buy("199points", PurchaseTarget(user = w.user))
        testScheduler.advanceUntilIdle()
        assertEquals(0, portfolioReads(w))
    }
}
