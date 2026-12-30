package com.ecency.core.app

import com.ecency.core.api.FakeTransport
import com.ecency.core.api.broadcast.JsJson
import com.ecency.core.api.rpc.HttpResult
import com.ecency.core.api.wallet.AssetLayer
import com.ecency.core.hive.KeyRole
import com.ecency.core.secure.AuthType
import com.ecency.core.secure.KeyVault
import com.ecency.core.secure.VaultAccount
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Manage assets: what the screen shows of `profile.tokens`, and the list it writes back over what is on the chain. */
@OptIn(ExperimentalCoroutinesApi::class)
class ManageAssetsTest {
    private val leo = """{"symbol":"LEO","type":"ENGINE","meta":{"show":true}}"""
    private val bnb = """{"symbol":"BNB","type":"CHAIN","meta":{"show":true,"address":"0xabc"}}"""

    /** An account with [tokens] in its profile, as every node and hivemind show it. */
    private fun world(scope: TestScope, tokens: String = "[$leo,$bnb]") = WalletWorld(scope, tokensJson = tokens).also { w ->
        w.rpc["bridge.get_profile"] = { """{"name":"spike-voter","metadata":{"profile":{"name":"Spike"}},"stats":{}}""" }
    }

    /** The account's row from now on: its two metadata texts replaced. */
    private fun WalletWorld.row(posting: String, legacy: String = "") {
        rpc["condenser_api.get_accounts"] = { r ->
            accountsJson(r, "[]").replace(Regex(""""posting_json_metadata":"(\\.|[^"\\])*","json_metadata":""""")) {
                """"posting_json_metadata":${JsJson.quote(posting)},"json_metadata":${JsJson.quote(legacy)}"""
            }
        }
    }

    private fun WalletWorld.chainTokens(tokens: String) = row("""{"profile":{"name":"Spike","tokens":[$tokens]}}""")

    /** A tap on the row of [symbol]. */
    private fun ManageAssetsModel.toggle(symbol: String) = toggle((current.selected + current.available).first { it.symbol == symbol })

    private fun WalletWorld.opened(scope: TestScope): ManageAssetsModel = env.manageAssetsModel().also {
        it.start()
        scope.advanceUntilIdle()
    }

    /** The profile the last account_update2 wrote. */
    private fun WalletWorld.written() =
        kotlinx.serialization.json.Json.parseToJsonElement(broadcastOps().last()[1].jsonObject["posting_json_metadata"]!!.jsonPrimitive.content).jsonObject["profile"]!!.jsonObject

    private fun WalletWorld.writtenTokens() = written()["tokens"]!!.jsonArray.map { it.toString() }

    /** The screen shows an error to try again from, and saves nothing even once the account can be read. */
    private fun assertNothingToSave(w: WalletWorld, m: ManageAssetsModel, scope: TestScope) {
        assertNotNull(m.current.loadError)
        assertTrue(m.current.loadError!!.retryable)
        assertFalse(m.current.isLoading)
        assertEquals(emptyList(), m.current.selected)
        assertEquals(emptyList(), m.current.available)
        w.chainTokens("$leo,$bnb")
        m.confirm()
        scope.advanceUntilIdle()
        assertEquals(emptyList(), w.broadcastOpsJson())
        assertFalse(m.current.closed)
    }

    @Test
    fun anAccountThatCannotBeReadIsAnErrorWithARetry() = runTest {
        val w = world(this)
        w.rpc["condenser_api.get_accounts"] = { null }
        val m = w.opened(this)
        assertNothingToSave(w, m, this)

        m.retry()
        assertTrue(m.current.isLoading)
        assertNull(m.current.loadError)
        m.confirm()
        advanceUntilIdle()
        assertEquals(emptyList(), w.broadcastOpsJson())
        assertNull(m.current.loadError)
        assertEquals(listOf("LEO", "BNB"), m.current.selected.map { it.symbol })
    }

    @Test
    fun anAnswerWithoutTheAccountIsAnErrorWithARetry() = runTest {
        val w = world(this)
        w.rpc["condenser_api.get_accounts"] = { "[]" }
        assertNothingToSave(w, w.opened(this), this)
    }

    @Test
    fun anAnswerThatLostTheProfileIsNotAnEmptySelection() = runTest {
        val w = world(this)
        w.row(posting = "")
        val m = w.opened(this)
        assertNothingToSave(w, m, this)

        m.retry()
        advanceUntilIdle()
        m.toggle("LEO")
        m.confirm()
        advanceUntilIdle()
        assertEquals(listOf(bnb), w.writtenTokens())
    }

    @Test
    fun anAccountWithoutTokensOpensWithNothingSelectedAndSavesItsFirst() = runTest {
        val w = world(this)
        w.row("""{"profile":{"name":"Spike"}}""")
        val m = w.opened(this)
        assertNull(m.current.loadError)
        assertEquals(emptyList(), m.current.selected)
        m.toggle("LEO")
        m.confirm()
        advanceUntilIdle()
        assertEquals(listOf(leo), w.writtenTokens())
        assertEquals("Spike", w.written()["name"]!!.jsonPrimitive.content)
    }

    @Test
    fun savingKeepsWhatWasAddedElsewhereSinceTheScreenOpened() = runTest {
        val w = world(this)
        val m = w.opened(this)
        m.toggle("BNB")
        val btc = """{"symbol":"BTC","type":"CHAIN","meta":{"show":true,"address":"bc1qtest"}}"""
        val eth = """{"symbol":"ETH","type":"CHAIN","meta":{"show":false,"address":"0xdef"}}"""
        val pizza = """{"symbol":"PIZZA","type":"ENGINE","meta":{"show":true}}"""
        w.chainTokens("$leo,$bnb,$btc,$eth,$pizza")
        m.confirm()
        advanceUntilIdle()
        assertEquals(listOf(bnb.replace("true", "false"), btc, eth, leo, pizza), w.writtenTokens())
    }

    @Test
    fun anExternalWalletIsWrittenAsItIsOnTheChainNow() = runTest {
        val w = world(this)
        val m = w.opened(this)
        w.chainTokens("""$leo,{"symbol":"BNB","type":"CHAIN","meta":{"show":false,"address":"0xnew","index":2}}""")
        m.confirm()
        advanceUntilIdle()
        assertEquals(listOf("""{"symbol":"BNB","type":"CHAIN","meta":{"show":true,"address":"0xnew","index":2}}""", leo), w.writtenTokens())
    }

    @Test
    fun anExternalWalletRemovedElsewhereIsNotWrittenBack() = runTest {
        val w = world(this)
        val m = w.opened(this)
        w.chainTokens(leo)
        m.confirm()
        advanceUntilIdle()
        assertEquals(listOf(leo), w.writtenTokens())
    }

    @Test
    fun aTokenRemovedElsewhereIsNotWrittenBackUnlessItIsPickedHere() = runTest {
        val pizza = """{"symbol":"PIZZA","type":"ENGINE","meta":{"show":true}}"""
        val w = world(this, "$leo,$pizza,$bnb".let { "[$it]" })
        val m = w.opened(this)
        w.chainTokens("$pizza,$bnb")
        m.confirm()
        advanceUntilIdle()
        assertEquals(listOf(bnb, pizza), w.writtenTokens())
        // one that was listed as hidden and is picked here is this screen's own change
        val w2 = world(this, "[${leo.replace("true", "false")},$bnb]")
        val m2 = w2.opened(this)
        m2.toggle("LEO")
        assertTrue(m2.current.selected.any { it.symbol == "LEO" })
        w2.chainTokens(bnb)
        m2.confirm()
        advanceUntilIdle()
        assertEquals(listOf(bnb, leo), w2.writtenTokens())
    }

    @Test
    fun aTokenSwitchedOffAndOnHereIsWrittenThoughItWasRemovedElsewhere() = runTest {
        val w = world(this)
        val m = w.opened(this)
        m.toggle("LEO")
        m.toggle("LEO")
        w.chainTokens(bnb)
        m.confirm()
        advanceUntilIdle()
        assertEquals(listOf(bnb, leo), w.writtenTokens())
    }

    /** A coin and a side chain token can have one name: each is its own row, and a tap switches the one it is on. */
    @Test
    fun aCoinAndATokenOfOneNameAreSwitchedApart() = runTest {
        val token = bnb.replace("CHAIN", "ENGINE").replace(""","address":"0xabc"""", "")
        val w = world(this, "[$bnb,$token]")
        val m = w.opened(this)
        val (coin, side) = m.current.selected
        assertEquals(listOf(AssetLayer.CHAIN, AssetLayer.ENGINE), listOf(coin.layer, side.layer))
        assertTrue(coin.key != side.key)
        m.toggle(side)
        assertEquals(listOf(coin), m.current.selected)
        m.confirm()
        advanceUntilIdle()
        assertEquals(listOf(bnb), w.writtenTokens())
        // a coin that is not shown is offered beside the token of its name, and picked as itself
        val hidden = bnb.replace("true", "false")
        val w2 = world(this, "[$hidden,$token]")
        val m2 = w2.opened(this)
        m2.toggle(m2.current.available.single { it.symbol == "BNB" })
        assertEquals(listOf(AssetLayer.ENGINE, AssetLayer.CHAIN), m2.current.selected.map { it.layer })
        m2.confirm()
        advanceUntilIdle()
        assertEquals(listOf(bnb, token), w2.writtenTokens())
    }

    /** The balances list a Hive Engine token of the same symbol: the external wallet stays the one that is shown. */
    @Test
    fun anExternalWalletStaysOneWhenATokenHasItsSymbol() = runTest {
        val w = world(this)
        w.http["/wallet-api/portfolio-v2"] = { HttpResult(200, WalletWorld.PORTFOLIO.replace(""""symbol":"BNB","layer":"chain"""", """"symbol":"BNB","layer":"engine"""")) }
        val m = w.opened(this)
        m.confirm()
        advanceUntilIdle()
        assertEquals(listOf(bnb, leo), w.writtenTokens())
    }

    /** A token of the side chain named like a coin has its own name and logo, and is none of the account's coins. */
    @Test
    fun aTokenNamedLikeACoinIsNotShownAsTheCoin() = runTest {
        val w = world(this, tokens = """[{"symbol":"BNB","type":"ENGINE","meta":{"show":true}}]""")
        w.http["/private-api/engine-api"] = { HttpResult(200, """{"result":[{"account":"spike-voter","symbol":"HIVE","balance":"9","stake":"0"},{"account":"spike-voter","symbol":"BEE","balance":"9","stake":"0"}]}""") }
        val m = w.opened(this)
        val picked = m.current.selected.single()
        assertEquals("BNB", picked.name)
        assertEquals(null, picked.iconUrl)
        // the account's own coin of that name is a row of its own
        assertEquals(listOf("CHAIN:BNB", "ENGINE:BEE", "ENGINE:LEO"), m.current.available.map { "${it.layer}:${it.symbol}" }.sorted())
    }

    /** The tokens to add come from the balances: without them the list would be short without a word. */
    @Test
    fun balancesThatCannotBeReadAreAnErrorWithARetry() = runTest {
        val w = world(this, "[$bnb]")
        val portfolio = w.http.getValue("/wallet-api/portfolio-v2")
        w.http["/wallet-api/portfolio-v2"] = { HttpResult(500, "") }
        val m = w.opened(this)
        assertNothingToSave(w, m, this)
        w.chainTokens(bnb)
        w.http["/wallet-api/portfolio-v2"] = portfolio
        m.retry()
        advanceUntilIdle()
        assertNull(m.current.loadError)
        assertEquals(listOf("LEO"), m.current.available.map { it.symbol })
    }

    /** A profile only in the old json_metadata moves along: hivemind reads nothing of it once a posting one exists. */
    @Test
    fun savingTokensKeepsAProfileStillInTheOldMetadata() = runTest {
        val w = world(this)
        w.row(posting = "", legacy = """{"profile":{"name":"Spike","about":"Writes about bikes"}}""")
        w.rpc["bridge.get_profile"] = { """{"name":"spike-voter","metadata":{"profile":{"name":"Spike","about":"Writes about bikes"}},"stats":{}}""" }
        val m = w.opened(this)
        m.toggle("LEO")
        m.confirm()
        advanceUntilIdle()
        assertEquals(listOf(leo), w.writtenTokens())
        assertEquals("Spike", w.written()["name"]?.jsonPrimitive?.content)
        assertEquals("Writes about bikes", w.written()["about"]?.jsonPrimitive?.content)
    }

    @Test
    fun aSaveThatEndsAfterAnAccountSwitchLeavesTheOtherAccountsWalletAlone() = runTest {
        val w = world(this)
        val bob = "spike-bob"
        KeyVault(w.app.store).save(
            VaultAccount(bob, AuthType.MASTER_PASSWORD, postingKey = AppTestKeys.wif(bob, KeyRole.POSTING), activeKey = AppTestKeys.wif(bob, KeyRole.ACTIVE), accessToken = "access-bob"),
        )
        val own = w.rpc.getValue("condenser_api.get_accounts")
        w.rpc["condenser_api.get_accounts"] = { r -> if ("\"$bob\"" in r.params.toString()) """[{"name":"$bob","posting_json_metadata":"","json_metadata":"","balance":"1.000 HIVE"}]""" else own(r) }
        w.env.wallet.start()
        val m = w.opened(this)
        w.broadcastAnswer = { delay(2_000); FakeTransport.result(it, "{}") }
        m.confirm()
        advanceTimeBy(1_000)
        assertEquals(1, w.broadcastOps().size)
        w.env.session.switchTo(bob)
        advanceTimeBy(500)
        assertEquals(bob, w.env.wallet.current.account)
        assertFalse(m.current.closed)
        advanceUntilIdle()
        assertTrue(m.current.closed)
        assertEquals(WalletModel.DEFAULT_ASSETS, w.env.wallet.current.selection)
    }
}
