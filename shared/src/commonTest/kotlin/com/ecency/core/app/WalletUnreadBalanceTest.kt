package com.ecency.core.app

import com.ecency.core.api.rpc.HttpResult
import com.ecency.core.api.wallet.AssetLayer
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A balance that could not be read is no zero, and a side chain token named like a coin is not the coin (README "Wallet"). */
class WalletUnreadBalanceTest {
    private val tokens = """[{"symbol":"LEO","type":"ENGINE","meta":{"show":true}},{"symbol":"BNB","type":"CHAIN","meta":{"show":true,"address":"0xabc"}}]"""

    /** The fixture's portfolio with [first] in front of its assets. */
    private fun portfolio(first: String = "") = WalletWorld.PORTFOLIO.replace(""""wallets":[""", """"wallets":[$first""")

    private fun engine(symbol: String) =
        """{"name":"$symbol","symbol":"$symbol","layer":"engine","balance":1000000,"fiatRate":5,"currency":"USD","precision":8,"actions":[{"id":"transfer"}],"pendingRewards":9,"liquid":1000000},"""

    private val bnbUnread = WalletWorld.PORTFOLIO.replace(""""layer":"chain","balance":0.5""", """"layer":"chain","balance":0,"error":"timeout"""")

    private fun without(symbol: String) = WalletWorld.PORTFOLIO.replace(""""symbol":"$symbol","layer":"hive"""", """"symbol":"$symbol","layer":"nope"""")

    private fun WalletWorld.answer(body: String) { http["/wallet-api/portfolio-v2"] = { HttpResult(200, body) } }

    private fun WalletWorld.row(symbol: String) = env.wallet.current.rows.first { it.symbol == symbol }

    /** The wallet as [body] first answers it, before anything is asked for again. */
    private fun TestScope.opened(body: String, scope: TestScope = this): WalletWorld {
        val w = WalletWorld(scope, tokensJson = tokens)
        w.answer(body)
        w.env.wallet.start()
        testScheduler.advanceTimeBy(1_000)
        assertTrue(w.env.wallet.current.loaded)
        return w
    }

    @Test
    fun aSideChainTokenNamedLikeACoinNeverStandsForTheCoin() = runTest {
        val total = opened(portfolio()).env.wallet.current.totalText
        val w = opened(portfolio(engine("HIVE") + engine("hbd") + engine("Points") + engine("BNB")))
        val s = w.env.wallet.current
        assertEquals("12.345", w.row("HIVE").balanceText)
        assertEquals("0.500", w.row("BNB").balanceText)
        assertEquals(listOf("POINTS", "HP", "HIVE", "HBD", "LEO", "BNB"), s.all.map { it.symbol })
        assertEquals(total, s.totalText)

        val page = w.env.assetDetailsModel("HIVE")
        page.start()
        val tip = w.env.tipModel("spike-author", "a-post")
        tip.start()
        testScheduler.advanceTimeBy(1_000)
        assertEquals(AssetLayer.HIVE, page.current.asset?.layer)
        assertEquals(listOf("HIVE", "HBD", "POINTS", "LEO"), tip.current.currencies.map { it.symbol })
        assertEquals("12.345", tip.current.currencies.first().balance)
    }

    /** Also when the answer lacks the coin: its row then says that it could not be read. */
    @Test
    fun aCoinTheAnswerLacksIsUnreadAndTheTotalUnknown() = runTest {
        val w = opened(without("HIVE").replace(""""wallets":[""", """"wallets":[${engine("HIVE")}"""))
        val hive = w.row("HIVE")
        assertTrue(hive.item.unread)
        assertEquals(AssetLayer.HIVE, hive.item.layer)
        assertEquals("--.--", hive.balanceText)
        assertNull(hive.fiatText)
        assertEquals("--.--", w.env.wallet.current.totalText)
    }

    @Test
    fun aCoinThatDidNotAnswerInTimeIsAskedForAgain() = runTest {
        val total = opened(portfolio()).env.wallet.current.totalText
        val w = opened(bnbUnread)
        assertTrue(w.row("BNB").item.unread)
        assertEquals("--.--", w.row("BNB").balanceText)
        assertNull(w.row("BNB").fiatText)
        assertTrue(w.env.wallet.current.totalText != "--.--", "the coins of the account itself are all there")
        w.answer(portfolio())
        testScheduler.advanceTimeBy(6_000)
        assertEquals("0.500", w.row("BNB").balanceText)
        assertEquals(total, w.env.wallet.current.totalText)
    }

    /** A service that stays away is not asked for ever. */
    @Test
    fun anUnreadBalanceIsAskedForAFewTimesOnly() = runTest {
        var asked = 0
        val w = opened(bnbUnread)
        w.http["/wallet-api/portfolio-v2"] = { asked++; HttpResult(200, bnbUnread) }
        testScheduler.advanceTimeBy(10 * 60_000)
        assertEquals(3, asked)
        w.env.wallet.refresh()
        testScheduler.advanceTimeBy(1_000)
        assertEquals(4, asked)
        testScheduler.advanceTimeBy(6_000)
        assertEquals(5, asked, "a pull starts over")
    }

    @Test
    fun aReloadThatCouldNotReadABalanceKeepsTheOneShown() = runTest {
        val w = opened(portfolio())
        val total = w.env.wallet.current.totalText
        w.answer(bnbUnread)
        w.env.wallet.refresh()
        testScheduler.advanceTimeBy(1_000)
        assertFalse(w.row("BNB").item.unread)
        assertEquals("0.500", w.row("BNB").balanceText)
        assertEquals(total, w.env.wallet.current.totalText)
    }

    /** A partial answer whose token has the symbol of the coin on screen does not take the coin's place. */
    @Test
    fun aTokenNamedLikeAnExternalCoinDoesNotReplaceItInAPartialReload() = runTest {
        val w = opened(portfolio())
        w.answer("""{"wallets":[${engine("BNB").trimEnd(',')}]}""")
        w.env.wallet.refresh()
        testScheduler.advanceTimeBy(1_000)
        assertEquals("0.500", w.row("BNB").balanceText)
        assertEquals(listOf(AssetLayer.CHAIN), w.env.wallet.current.all.filter { it.symbol == "BNB" }.map { it.layer })
    }

    /** The account's profile says that its BNB is the coin: an answer without it does not make the token of that name the coin. */
    @Test
    fun aTokenNamedLikeAChosenCoinDoesNotReplaceItWhenTheAnswerLacksTheCoin() = runTest {
        val lacking = WalletWorld.PORTFOLIO.replace(""""symbol":"BNB","layer":"chain"""", """"symbol":"BNB","layer":"nope"""").replace(""""wallets":[""", """"wallets":[${engine("BNB")}""")
        val w = opened(portfolio())
        val total = w.env.wallet.current.totalText
        w.answer(lacking)
        w.env.wallet.refresh()
        testScheduler.advanceTimeBy(1_000)
        assertEquals("0.500", w.row("BNB").balanceText)
        assertEquals(AssetLayer.CHAIN, w.row("BNB").item.layer)
        assertEquals(total, w.env.wallet.current.totalText)
        val first = opened(lacking)
        assertTrue(first.env.wallet.current.all.none { it.symbol == "BNB" }, "nor in the first answer")
        first.env.wallet.refresh()
        testScheduler.advanceTimeBy(1_000)
        assertTrue(first.env.wallet.current.all.none { it.symbol == "BNB" }, "nor in the ones after it")
        first.answer(portfolio())
        first.env.wallet.refresh()
        testScheduler.advanceTimeBy(1_000)
        assertEquals("0.500", first.row("BNB").balanceText)
    }

    @Test
    fun aTokenWithoutAPriceKeepsItsBalanceAndItsLastPrice() = runTest {
        for (none in listOf("0", "null")) {
            val priceless = WalletWorld.PORTFOLIO.replace(""""fiatRate":0.1""", """"fiatRate":$none""")
            val first = opened(priceless)
            assertEquals("3.500", first.row("LEO").balanceText)
            assertNull(first.row("LEO").fiatText, "no price is not a value of zero")

            val w = opened(portfolio())
            val total = w.env.wallet.current.totalText
            val worth = w.row("LEO").fiatText
            w.answer(priceless.replace("\"balance\":3.5", "\"balance\":7"))
            w.env.wallet.refresh()
            testScheduler.advanceTimeBy(1_000)
            assertEquals("7.000", w.row("LEO").balanceText)
            assertEquals("$0.70000", w.row("LEO").fiatText, "was $worth")
            assertTrue(w.env.wallet.current.totalText != total)
        }
    }

    /** HIVE without its price would look like lost money in the total. */
    @Test
    fun theTotalIsUnknownWhileACoinHasNoPrice() = runTest {
        val w = opened(WalletWorld.PORTFOLIO.replace(""""balance":12.345,"fiatRate":0.25""", """"balance":12.345,"fiatRate":0"""))
        assertEquals("12.345", w.row("HIVE").balanceText)
        assertEquals("--.--", w.env.wallet.current.totalText)
        val empty = opened(WalletWorld.PORTFOLIO.replace(""""balance":12.345,"fiatRate":0.25""", """"balance":0,"fiatRate":0"""))
        assertTrue(empty.env.wallet.current.totalText != "--.--", "nothing there needs no price")
    }

    @Test
    fun thePageOfAnUnreadBalanceSaysSoAndOffersOnlyWhatNeedsNone() = runTest {
        val w = opened(bnbUnread.replace("""[{"id":"receive"}]""", """[{"id":"transfer"},{"id":"receive"}]"""))
        val page = w.env.assetDetailsModel("BNB")
        page.start()
        testScheduler.advanceTimeBy(1_000)
        assertTrue(page.current.asset!!.unread)
        assertTrue(page.current.summary.isEmpty())
        assertEquals(listOf("receive"), page.current.actions.map { it.actionName })
        w.answer(portfolio())
        page.refresh()
        testScheduler.advanceTimeBy(1_000)
        assertEquals("0.500", page.current.summary.first().value)
    }

    /** The answer after a failed claim lacks the Points: that is no "nothing left to claim". */
    @Test
    fun aFailedClaimIsNotDoneBecauseThePointsCouldNotBeRead() = runTest {
        val w = opened(portfolio())
        w.http["/private-api/points-claim"] = { HttpResult(500, "{}") }
        w.answer(WalletWorld.PORTFOLIO.replace(""""layer":"points"""", """"layer":"nope""""))
        w.env.wallet.claim("POINTS")
        testScheduler.advanceTimeBy(1_000)
        assertTrue(w.env.ui.current.toast?.text != WalletCopy.CLAIMED, w.env.ui.current.toast?.text)
        assertEquals("0.750 POINTS", w.row("POINTS").pendingText)
    }

    /** The swap form: the balance of one coin never stands for the other's, and an unread one is not "more than you have". */
    @Test
    fun theSwapFormHasNoBalanceForACoinThatCouldNotBeRead() = runTest {
        val w = WalletWorld(this, tokensJson = tokens)
        w.rpc["condenser_api.get_accounts"] = { throw IllegalStateException("node down") }
        w.rpc["condenser_api.get_order_book"] = { """{"bids":[{"hive":100000,"hbd":25000,"real_price":"0.25"}],"asks":[{"hive":100000,"hbd":26000,"real_price":"0.26"}]}""" }
        w.rpc["condenser_api.get_ticker"] = { """{"lowest_ask":"0.26"}""" }
        w.answer(without("HBD"))
        val m = w.env.tradeModel("HIVE")
        // closed even when an assertion fails: the order book timer would otherwise run forever in runTest's cleanup
        try {
            m.start()
            testScheduler.advanceTimeBy(1_000)
            assertEquals("12.345", m.current.balanceText)
            m.setAmount("4")
            m.flip()
            assertEquals("HBD", m.current.from)
            assertEquals("--.--", m.current.balanceText)
            assertFalse(m.current.moreThanBalance)
            assertFalse(m.current.continueEnabled)
            w.answer(portfolio())
            m.useBalance()
            testScheduler.advanceTimeBy(1_000)
            assertEquals("5.000", m.current.balanceText)
        } finally {
            m.close()
        }
    }

    /** The side chain's own answer: no list is a failed read, and the amount lent out comes with the balance. */
    @Test
    fun aFailedSideChainReadIsNoZeroInTheTransferForm() = runTest {
        val w = WalletWorld(this, tokensJson = tokens)
        w.http["/private-api/engine-api"] = { HttpResult(200, """{"jsonrpc":"2.0","id":1,"error":{"code":-32603}}""") }
        fun form(type: String) = w.env.transferModel(AppScreen.Transfer(type, "LEO", "engine"))!!.also {
            it.start()
            testScheduler.advanceTimeBy(1_000)
        }
        assertTrue(form("transfer").current.balanceFailed)
        w.http["/private-api/engine-api"] = { HttpResult(200, """{"result":[{"account":"spike-voter","symbol":"LEO","balance":"3.5","stake":"7.25","delegationsOut":"2.00"}]}""") }
        assertEquals("2", form("undelegate").current.balance, "the wallet was never read here")
    }

    /** Tokens lent to several accounts: from one of them no more comes back than that one has, so this is what the form offers. */
    @Test
    fun onlyWhatAnAccountHasOfALoanCanBeTakenBack() = runTest {
        val w = WalletWorld(this, tokensJson = tokens)
        val lent = mapOf("ecency" to "5.50", "spike-author" to "14.5")
        var down = false
        w.http["/private-api/engine-api"] = { r ->
            val body = r.body!!
            when {
                "\"delegations\"" !in body -> HttpResult(200, """{"result":[{"account":"spike-voter","symbol":"LEO","precision":3,"balance":"3.5","stake":"7.25","delegationsOut":"20"}]}""")
                down -> HttpResult(503, "")
                else -> HttpResult(200, """{"result":[${lent.entries.firstOrNull { "\"to\":\"${it.key}\"" in body }?.let { """{"from":"spike-voter","to":"${it.key}","symbol":"LEO","quantity":"${it.value}"}""" }.orEmpty()}]}""")
            }
        }
        w.rpc["condenser_api.lookup_accounts"] = { r -> "[${r.params.toString().substringBefore(',').removePrefix("[")}]" }
        val m = w.env.transferModel(AppScreen.Transfer("undelegate", "LEO", "engine"))!!.also { it.start() }
        testScheduler.advanceTimeBy(1_000)
        assertEquals("20", m.current.balance, "nobody is chosen yet")
        m.setRecipient("ecency")
        testScheduler.advanceTimeBy(2_000)
        assertEquals("5.5", m.current.balance)
        m.setAmount("20")
        assertEquals("", m.current.amount)
        m.max()
        assertEquals("5.5", m.current.amount)
        assertTrue(m.current.nextEnabled)
        // another account: while its loan is not known nothing goes on
        down = true
        m.setRecipient("spike-author")
        assertEquals("20", m.current.balance)
        testScheduler.advanceTimeBy(2_000)
        assertNull(m.current.balance)
        assertTrue(m.current.balanceFailed)
        assertFalse(m.current.nextEnabled)
        down = false
        m.retryBalance()
        testScheduler.advanceTimeBy(1_000)
        assertEquals("14.5", m.current.balance)
        // one that has nothing of it
        m.setRecipient("spike-other")
        testScheduler.advanceTimeBy(2_000)
        assertEquals("0", m.current.balance)
        m.close()
    }

    /** No side chain token at all is also what the answer has when the side chain was away: the ones held are unread, not gone. */
    @Test
    fun tokensOfASideChainThatDidNotAnswerAreNotGone() = runTest {
        val none = WalletWorld.PORTFOLIO.replace(""""layer":"engine"""", """"layer":"nope"""")
        fun balances(symbol: String, amount: String) = HttpResult(200, """{"result":[{"account":"spike-voter","symbol":"$symbol","balance":"$amount","stake":"0","delegationsOut":"0"}]}""")
        for ((what, answer) in listOf("held" to { balances("LEO", "3.5") }, "away" to { HttpResult(503, "") })) {
            val w = WalletWorld(this, tokensJson = tokens)
            w.http["/private-api/engine-api"] = { answer() }
            w.answer(none)
            w.env.wallet.start()
            testScheduler.advanceTimeBy(1_000)
            assertEquals("--.--", w.row("LEO").balanceText, what)
            assertTrue(w.row("LEO").item.unread, what)
            w.answer(portfolio())
            testScheduler.advanceTimeBy(6_000)
            assertEquals("3.500", w.row("LEO").balanceText, "$what: asked for again")
            // and a reload without them keeps the balance shown
            w.answer(none)
            w.env.wallet.refresh()
            testScheduler.advanceTimeBy(1_000)
            assertEquals("3.500", w.row("LEO").balanceText, what)
            w.env.wallet.close()
        }
        // the account has none of it: nothing is made up
        for (answer in listOf(balances("LEO", "0.000"), balances("ARCHON", "2"))) {
            val w = WalletWorld(this, tokensJson = tokens)
            w.http["/private-api/engine-api"] = { answer }
            w.answer(none)
            w.env.wallet.start()
            testScheduler.advanceTimeBy(1_000)
            assertTrue(w.env.wallet.current.loaded)
            assertTrue(w.env.wallet.current.rows.none { it.symbol == "LEO" })
            w.env.wallet.close()
        }
    }

    /** The app finds an asset by its symbol: an unread token named like a coin would stand in the way of the coin's balance. */
    @Test
    fun anUnreadTokenNeverHasTheNameOfACoin() = runTest {
        val total = opened(portfolio()).env.wallet.current.totalText
        val w = WalletWorld(this, tokensJson = tokens.dropLast(1) + """,{"symbol":"HBD","type":"ENGINE","meta":{"show":true}}]""")
        w.http["/private-api/engine-api"] = { HttpResult(503, "") }
        val none = WalletWorld.PORTFOLIO.replace(""""layer":"engine"""", """"layer":"nope"""")
        w.answer(none)
        w.env.wallet.start()
        testScheduler.advanceTimeBy(1_000)
        assertEquals(listOf(AssetLayer.HIVE), w.env.wallet.current.all.filter { it.symbol == "HBD" }.map { it.layer })
        w.answer(none.replace(""""symbol":"HBD","layer":"hive","balance":5.0""", """"symbol":"HBD","layer":"hive","balance":9.875"""))
        w.env.wallet.refresh()
        testScheduler.advanceTimeBy(1_000)
        assertEquals("9.875", w.row("HBD").balanceText)
        w.answer(portfolio())
        w.env.wallet.refresh()
        testScheduler.advanceTimeBy(6_000)
        assertEquals(total, w.env.wallet.current.totalText)
        w.env.wallet.close()
    }

    /** Neither the side chain nor the account answered: what the wallet showed stays. */
    @Test
    fun tokensStayWhenTheAccountIsNotReadEither() = runTest {
        val w = opened(portfolio())
        w.http["/private-api/engine-api"] = { HttpResult(503, "") }
        w.answer(WalletWorld.PORTFOLIO.replace(""""layer":"engine"""", """"layer":"nope""""))
        w.rpc["condenser_api.get_accounts"] = { "[]" }
        w.env.wallet.refresh()
        testScheduler.advanceTimeBy(1_000)
        assertEquals("3.500", w.row("LEO").balanceText)
        w.env.wallet.close()
    }

    /** The side chain does not answer at all: the rest of the wallet does not wait long for it. */
    @Test
    fun aSilentSideChainDoesNotHoldTheWalletBack() = runTest {
        val w = WalletWorld(this, tokensJson = tokens)
        w.app.authBackend.gate = { r -> if ("engine-api" in r.url) kotlinx.coroutines.awaitCancellation() }
        w.answer(WalletWorld.PORTFOLIO.replace(""""layer":"engine"""", """"layer":"nope""""))
        w.env.wallet.start()
        testScheduler.advanceTimeBy(4_000)
        assertEquals("12.345", w.row("HIVE").balanceText)
        assertEquals("--.--", w.row("LEO").balanceText)
        w.env.wallet.close()
    }

    /** The side chain, and the Points, take a moment more than a block. */
    @Test
    fun theBalancesAreReadASecondTimeAfterASend() = runTest {
        val w = opened(portfolio())
        w.env.wallet.refreshLater()
        testScheduler.advanceTimeBy(4_000)
        w.answer(WalletWorld.PORTFOLIO.replace("\"balance\":3.5", "\"balance\":2.5"))
        testScheduler.advanceTimeBy(20_000)
        assertEquals("2.500", w.row("LEO").balanceText)
    }
}
