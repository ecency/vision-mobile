package com.ecency.core.app

import com.ecency.core.api.rpc.HttpResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

/**
 * Another currency picked in Settings: the wallet reads its portfolio again at once (RN keyed the query with the
 * currency), and an amount is written in the currency its rate was served in, whatever is on its way or failed.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WalletCurrencyTest {
    private val asked = mutableListOf<String>()
    private var down = false

    /** 1 HIVE is $0.25 or €0.20. */
    private fun world(scope: TestScope): WalletWorld {
        val w = WalletWorld(scope)
        w.http["/wallet-api/portfolio-v2"] = { r ->
            val code = Regex("\"currency\":\"(\\w+)\"").find(r.body.orEmpty())!!.groupValues[1]
            asked += code
            if (down) HttpResult(500, "down") else HttpResult(200, WalletWorld.PORTFOLIO.replace("\"fiatRate\":0.25", if (code == "eur") "\"fiatRate\":0.2" else "\"fiatRate\":0.25"))
        }
        w.rpc["condenser_api.get_account_history"] = { "[]" }
        w.rpc["condenser_api.find_recurrent_transfers"] = { "[]" }
        w.rpc["condenser_api.get_order_book"] = { """{"bids":[{"created":"x","hbd":2500,"hive":10000,"order_price":{"base":"x","quote":"y"},"real_price":"0.25000000"}],"asks":[{"created":"x","hbd":2600,"hive":10000,"real_price":"0.26000000"}]}""" }
        w.rpc["condenser_api.get_ticker"] = { """{"latest":"0.25","lowest_ask":"0.26","highest_bid":"0.25"}""" }
        return w
    }

    private fun AssetDetailsModel.value() = current.summary.first { it.label == WalletCopy.ESTIMATED_VALUE }.value

    @Test
    fun anotherCurrencyIsReadAtOnce() = runTest {
        val w = world(this)
        w.env.wallet.start()
        testScheduler.advanceUntilIdle()
        assertEquals("$395.94", w.env.wallet.current.totalText)
        w.env.settings.setCurrency("EUR")
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("usd", "eur"), asked)
        // 190 + 2.469 + 5 + 0.35 + 150
        assertEquals("€347.82", w.env.wallet.current.totalText)
        assertEquals("€2.47", w.env.wallet.current.rows.first { it.symbol == "HIVE" }.fiatText)
    }

    @Test
    fun anAmountKeepsTheSignItsRateWasServedIn() = runTest {
        val w = world(this)
        fun settle() {
            testScheduler.advanceTimeBy(5_000)
            testScheduler.runCurrent()
        }
        val details = w.env.assetDetailsModel("HIVE")
        val trade = w.env.tradeModel("HBD")
        // closed even when an assertion fails: the order book timer would otherwise run forever in runTest's cleanup
        try {
            details.start()
            trade.start()
            settle()
            assertEquals("~$3.09", details.value())
            val rate = trade.current.rateText!!
            assertTrue("($" in rate, rate)
            fun dollars(whenever: String) {
                assertEquals("$395.94", w.env.wallet.current.totalText, whenever)
                assertEquals("$3.09", w.env.wallet.current.rows.first { it.symbol == "HIVE" }.fiatText, whenever)
                assertEquals("~$3.09", details.value(), whenever)
                assertEquals(rate, trade.current.rateText, whenever)
            }

            // the answer in euro is on its way, while a pull on the details and a saved selection write the amounts again
            val gate = CompletableDeferred<Unit>()
            w.gates["condenser_api.get_accounts"] = gate
            w.env.settings.setCurrency("eur")
            w.env.wallet.retry()
            testScheduler.runCurrent()
            assertTrue(w.env.wallet.current.isUpdating)
            details.refresh()
            w.env.wallet.setSelection(w.user, emptyList())
            settle()
            dollars("on its way")

            // it fails: the wallet says so, over the dollars it still shows
            down = true
            gate.complete(Unit)
            w.env.wallet.retry()
            settle()
            assertTrue(w.env.wallet.current.showError)
            details.refresh()
            settle()
            dollars("failed")

            down = false
            w.env.wallet.retry()
            settle()
            assertEquals("€347.82", w.env.wallet.current.totalText)
            assertEquals("~€2.47", details.value())
            assertTrue("(€0.7" in trade.current.rateText!!, trade.current.rateText)
        } finally {
            trade.close()
        }
    }

    /** Nothing is worth 0 in every currency: the sign still follows. */
    @Test
    fun anUnchangedRateTakesTheNewSignToo() = runTest {
        val w = world(this)
        w.http["/wallet-api/portfolio-v2"] = { HttpResult(200, WalletWorld.PORTFOLIO.replace("\"balance\":12.345", "\"balance\":0")) }
        val details = w.env.assetDetailsModel("HIVE")
        details.start()
        testScheduler.advanceUntilIdle()
        val zero = details.value()
        assertTrue(zero.startsWith("~$"), zero)
        w.env.settings.setCurrency("eur")
        testScheduler.advanceUntilIdle()
        assertEquals(zero.replace("$", "€"), details.value())
    }

    @Test
    fun theSameCurrencyOrAWalletNeverOpenedReadsNothing() = runTest {
        val w = world(this)
        w.env.settings.setCurrency("eur")
        testScheduler.advanceUntilIdle()
        assertEquals(emptyList(), asked, "never opened")
        w.env.wallet.start()
        testScheduler.advanceUntilIdle()
        w.env.settings.setCurrency("eur")
        w.env.settings.setCurrency("xyz")
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("eur"), asked)
        assertEquals("€347.82", w.env.wallet.current.totalText)
    }
}
