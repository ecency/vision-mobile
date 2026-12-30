package com.ecency.core.app

import com.ecency.core.api.FakeTransport
import com.ecency.core.hive.KeyRole
import com.ecency.core.hive.Memo
import com.ecency.core.secure.AuthType
import com.ecency.core.secure.KeyVault
import com.ecency.core.secure.VaultAccount
import com.ecency.core.api.broadcast.BroadcastException
import com.ecency.core.api.rpc.HttpResult
import com.ecency.core.api.wallet.AssetLayer
import com.ecency.core.api.wallet.HistoryCategory
import com.ecency.core.api.wallet.WalletHistory
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The wallet tab, asset details, every transfer type and the restart journal, over a scripted chain. */
class WalletModelsTest {
    private val leo = """[{"symbol":"LEO","type":"ENGINE","meta":{"show":true}},{"symbol":"BNB","type":"CHAIN","meta":{"show":false,"address":"0xabc"}},{"symbol":"SPK","type":"SPK"}]"""

    private fun world(scope: TestScope, tokens: String = leo) = WalletWorld(scope, tokensJson = tokens)

    // ---- portfolio ----

    @Test
    fun theWalletListsTheDefaultsThenTheProfileTokensAndTotalsEverything() = runTest {
        val w = world(this)
        w.env.wallet.start()
        testScheduler.advanceUntilIdle()
        val s = w.env.wallet.current
        assertEquals(listOf("POINTS", "HP", "HIVE", "HBD", "LEO"), s.rows.map { it.symbol })
        // SPK is gone (RN removed it), BNB is hidden by its profile entry
        assertTrue(s.all.none { it.symbol == "SPK" })
        val points = s.rows.first()
        assertEquals("Ecency Points", points.name)
        assertEquals("1,500.500", points.balanceText)
        assertNull(points.fiatText) // Ecency Points carry no fiat value (#3804)
        assertEquals("0.750 POINTS", points.pendingText)
        // RN header total: every returned wallet with a fiat value, BNB included: 237.5 + 3.08625 + 5 + 0.35 + 150
        assertEquals("$395.94", s.totalText)
        val leoRow = s.rows.last()
        assertEquals("$0.35000", leoRow.fiatText) // under 1: five decimals
        assertNull(leoRow.pendingText)
        assertEquals(WalletWorld.HIVE_PER_MVESTS, s.hivePerMVests)
        assertEquals("""{"username":"spike-voter","onlyEnabled":true,"currency":"usd"}""", w.app.authBackend.sent.first { it.url.endsWith("portfolio-v2") }.body)
    }

    /** #3804: whatever rate the server sends for POINTS (web #2261, SDK 2.11.1), it has no fiat text, value or share of the total. */
    @Test
    fun pointsNeverCarryAFiatValueWhateverTheServerSends() = runTest {
        val sent = """"fiatRate":0.002,"currency":"USD","precision":3,"actions":[{"id":"ecency_point_transfer"}"""
        for ((case, rate) in listOf("0.002" to """"fiatRate":0.002,""", "0" to """"fiatRate":0,""", "absent" to "")) {
            val w = world(this)
            val portfolio = WalletWorld.PORTFOLIO.replace(sent, sent.replace(""""fiatRate":0.002,""", rate))
            assertTrue(case == "0.002" || portfolio != WalletWorld.PORTFOLIO, case)
            w.http["/wallet-api/portfolio-v2"] = { HttpResult(200, portfolio) }
            w.rpc["condenser_api.get_account_history"] = { "[]" }
            w.http["/private-api/point-list"] = { HttpResult(200, "[]") }
            w.env.wallet.start()
            testScheduler.advanceUntilIdle()
            val s = w.env.wallet.current
            val points = s.rows.first { it.symbol == "POINTS" }
            assertEquals("1,500.500", points.balanceText, case)
            assertNull(points.fiatText, case)
            assertNull(s.all.first { it.symbol == "POINTS" }.fiatRate, case)
            // the others keep theirs and are the whole total: 237.5 + 3.08625 + 5 + 0.35 + 150 (BNB, hidden row)
            assertEquals(listOf("$237.50", "$3.09", "$5.00", "$0.35000"), s.rows.drop(1).map { it.fiatText }, case)
            assertEquals("$395.94", s.totalText, case)
            val details = w.env.assetDetailsModel("POINTS")
            details.start()
            testScheduler.advanceUntilIdle()
            assertTrue(details.current.summary.none { it.label == "Estimated value" }, "$case: ${details.current.summary}")
            val hive = w.env.assetDetailsModel("HIVE")
            hive.start()
            testScheduler.advanceUntilIdle()
            assertTrue(hive.current.summary.any { it.label == "Estimated value" && it.value == "~$3.09" }, "$case: ${hive.current.summary}")
        }
    }

    @Test
    fun aFailedRefreshShowsTheBannerAndKeepsTheRows() = runTest {
        val w = world(this)
        w.env.wallet.start()
        testScheduler.advanceUntilIdle()
        w.http["/wallet-api/portfolio-v2"] = { HttpResult(502, "bad gateway") }
        w.env.wallet.refresh()
        testScheduler.advanceUntilIdle()
        assertTrue(w.env.wallet.current.showError)
        assertEquals(5, w.env.wallet.current.rows.size)
    }

    @Test
    fun claimingHpSendsOnlyTheVestingRewardWithThePostingKeyAndMasksItForThreeMinutes() = runTest {
        val w = world(this)
        w.env.wallet.start()
        testScheduler.advanceUntilIdle()
        w.env.wallet.claim("HP")
        testScheduler.advanceTimeBy(500)
        assertEquals(
            listOf("""["claim_reward_balance",{"account":"spike-voter","reward_hive":"0.000 HIVE","reward_hbd":"0.000 HBD","reward_vests":"1234.567890 VESTS"}]"""),
            w.broadcastOpsJson(),
        )
        // the server still reports the claimed value: shown as 0 until it changes or 3 minutes pass
        testScheduler.advanceTimeBy(2_500)
        testScheduler.runCurrent()
        assertNull(w.env.wallet.current.rows.first { it.symbol == "HP" }.pendingText)
        assertTrue(w.app.env.ui.current.toast?.text == WalletCopy.CLAIMED || w.app.authBackend.sent.count { it.url.endsWith("portfolio-v2") } >= 2)
        w.app.now += WalletModel.CLAIM_MASK_MILLIS + 1
        w.env.wallet.refresh()
        testScheduler.advanceUntilIdle()
        assertEquals("0.617 HP", w.env.wallet.current.rows.first { it.symbol == "HP" }.pendingText)
    }

    /**
     * #3701 (Sentry "Cannot claim that much VESTS ... Actual: 0"): a claim still on its way when the reader switches
     * to another account and back keeps its guard, so a second tap sends no second claim; the first claim's end clears
     * only its own guard.
     */
    /** Review of #3706: a claim whose outcome stays unknown tells only the account that claimed. */
    @Test
    fun anUnconfirmedClaimIsToldOnlyToTheAccountThatClaimed() = runTest {
        for (switchAway in listOf(false, true)) {
            val w = world(this)
            KeyVault(w.app.store).save(VaultAccount("spike-other", AuthType.POSTING_KEY, postingKey = com.ecency.core.hive.GoldenVectors.WIF))
            w.env.wallet.start()
            testScheduler.advanceUntilIdle()
            // every node may have taken it and none says; the chain's clock runs, so the transaction expires
            w.app.clock = { TestApp.NOW + testScheduler.currentTime }
            w.env.api.broadcaster.nowMillis = { w.app.clock() }
            w.chainClock = { TestApp.NOW + testScheduler.currentTime }
            w.app.monotonicClock = { testScheduler.currentTime }
            w.broadcastAnswer = { kotlinx.coroutines.awaitCancellation() }
            w.statusAnswer = { "\"too_old\"" }
            val toasts = mutableListOf<String>()
            backgroundScope.launch { w.env.ui.state.collect { st -> st.toast?.text?.let { if (toasts.lastOrNull() != it) toasts += it } } }
            w.env.wallet.claim("HP")
            testScheduler.runCurrent()
            if (switchAway) {
                w.env.session.switchTo("spike-other")
                testScheduler.runCurrent()
            }
            repeat(40) { testScheduler.advanceTimeBy(10_000); testScheduler.runCurrent() }
            val undecided = toasts.filter { it == com.ecency.core.api.broadcast.BroadcastException.UNDECIDED_MESSAGE || "check" in it.lowercase() }
            if (switchAway) assertEquals(emptyList(), undecided, "not told to the other account: $toasts")
            else assertTrue(undecided.isNotEmpty(), "told to the claimer: $toasts")
            w.env.wallet.close()
        }
    }

    /**
     * Sentry ECENCY-MOBILE-3Q0: the row still showed a reward already claimed elsewhere (the web, another phone); the
     * tap read the account, found nothing to claim, and showed "Claim failed" with an error report.
     */
    @Test
    fun aRewardClaimedElsewhereIsNoFailure() = runTest {
        val w = world(this)
        val reporter = RecordingReporter()
        w.app.env.crashReporter = reporter
        w.env.wallet.start()
        testScheduler.advanceUntilIdle()
        val portfolioReads = w.app.authBackend.sent.count { it.url.endsWith("portfolio-v2") }
        // claimed on the web meanwhile: the chain has no reward left
        w.rpc["condenser_api.get_accounts"] = { r ->
            w.accountsJson(r, leo).replace("\"reward_vesting_balance\":\"1234.567890 VESTS\"", "\"reward_vesting_balance\":\"0.000000 VESTS\"")
        }
        w.app.env.ui.current.toast?.let { w.app.env.ui.dismiss(it.id) }
        w.env.wallet.claim("HP")
        testScheduler.advanceUntilIdle()
        assertTrue(w.broadcastOpsJson().isEmpty(), "nothing to sign")
        assertNull(w.app.env.ui.current.toast, "no failure shown")
        assertTrue(reporter.reports.none { it.tags["where"] == "wallet.claim" }, "nothing reported")
        assertTrue(w.app.authBackend.sent.count { it.url.endsWith("portfolio-v2") } > portfolioReads, "the wallet is read again")
        assertFalse(w.env.wallet.current.rows.first { it.symbol == "HP" }.claiming)
        // review: the portfolio still reports the claimed reward for a while; the row reads 0 meanwhile, as after a claim
        assertNull(w.env.wallet.current.rows.first { it.symbol == "HP" }.pendingText)
    }

    /** Points claimed in another app meanwhile: nothing was claimed here, so nothing says so, and the wallet is read again. */
    @Test
    fun pointsClaimedElsewhereAreNotCalledClaimed() = runTest {
        val w = world(this)
        w.http["/private-api/points-claim"] = { HttpResult(406, """{"message":"No points to claim"}""") }
        w.env.wallet.start()
        testScheduler.advanceUntilIdle()
        val reads = { w.app.authBackend.sent.count { it.url.endsWith("portfolio-v2") } }
        val before = reads()
        w.http["/wallet-api/portfolio-v2"] = {
            HttpResult(200, WalletWorld.PORTFOLIO.replaceFirst("\"pendingRewards\":0.75", "\"pendingRewards\":0").replaceFirst("\"balance\":1500.5", "\"balance\":1501.25"))
        }
        w.env.wallet.claim("POINTS")
        testScheduler.advanceUntilIdle()
        assertNull(w.app.env.ui.current.toast)
        assertTrue(reads() > before, "the wallet is read again")
        val points = w.env.wallet.current.rows.first { it.symbol == "POINTS" }
        assertEquals("1,501.250", points.balanceText)
        assertNull(points.pendingText)
        assertFalse(points.claiming)
    }

    /**
     * Sentry ECENCY-MOBILE-3V2, 3VH, 3VD, 3V3, 3VP: the account read still showed the reward (a node behind the chain,
     * or a claim on the web between the read and the send), and the chain refused the claim with "Cannot claim that
     * much VESTS ... Actual: 0". The reward is gone either way: no failure, no error report, the wallet is read again.
     */
    @Test
    fun aClaimTheChainSaysWasAlreadyMadeIsNoFailure() = runTest {
        val refusal = "Assert Exception:op.reward_vests <= acnt.get_vest_rewards(): Cannot claim that much VESTS. Claim: 1234.567890 VESTS Actual: 0.000000 VESTS"
        // the same refusal relayed by HiveSigner (its own words for the amounts) and by a HiveAuth wallet: the chain's
        // verdict, never "may have gone through"
        for (login in listOf(AuthType.POSTING_KEY, AuthType.HIVE_SIGNER, AuthType.HIVE_AUTH)) {
            val w = world(this)
            val reporter = RecordingReporter()
            w.app.env.crashReporter = reporter
            when (login) {
                AuthType.HIVE_SIGNER -> {
                    KeyVault(w.app.store).save(VaultAccount(w.user, AuthType.HIVE_SIGNER, accessToken = "access-${w.user}"))
                    val world = w.app.authBackend.rest
                    w.app.authBackend.rest = { r ->
                        if (r.url.endsWith("/api/broadcast")) {
                            HttpResult(500, """{"error":"server_error","error_description":"Cannot claim that much VESTS. Claim: [object Object] Actual: [object Object]"}""")
                        } else {
                            world?.invoke(r)
                        }
                    }
                }
                AuthType.HIVE_AUTH -> {
                    KeyVault(w.app.store).save(
                        VaultAccount(w.user, AuthType.HIVE_AUTH, hiveAuthKey = HIVE_AUTH_KEY, hiveAuthToken = "has-token", hiveAuthExpiry = TestApp.NOW + 60_000_000, accessToken = "access-${w.user}"),
                    )
                    w.app.relay.autoApproveSign = false
                    w.app.relay.waitExpire = TestApp.NOW + 30_000
                }
                else -> w.broadcastAnswer = { FakeTransport.error(it, -32000, refusal) }
            }
            w.env.wallet.start()
            testScheduler.advanceUntilIdle()
            val portfolioReads = w.app.authBackend.sent.count { it.url.endsWith("portfolio-v2") }
            w.app.env.ui.current.toast?.let { w.app.env.ui.dismiss(it.id) }
            // the read before the claim lags; the one after the refusal has the chain's answer: nothing left
            var accountReads = 0
            w.rpc["condenser_api.get_accounts"] = { r ->
                val json = w.accountsJson(r, leo)
                if (accountReads++ == 0) json else json.replace("\"reward_vesting_balance\":\"1234.567890 VESTS\"", "\"reward_vesting_balance\":\"0.000000 VESTS\"")
            }
            w.env.wallet.claim("HP")
            if (login == AuthType.HIVE_AUTH) {
                repeat(5) { testScheduler.runCurrent() }
                w.app.relay.push(
                    kotlinx.serialization.json.buildJsonObject {
                        put("cmd", kotlinx.serialization.json.JsonPrimitive("sign_err"))
                        put("uuid", kotlinx.serialization.json.JsonPrimitive("sign-1"))
                        put("error", kotlinx.serialization.json.JsonPrimitive(com.ecency.core.auth.CryptoJsCipher.encrypt(refusal, HIVE_AUTH_KEY)))
                    },
                )
            }
            testScheduler.advanceUntilIdle()
            val claims = when (login) {
                AuthType.HIVE_SIGNER -> w.app.authBackend.sent.count { it.url.endsWith("/api/broadcast") }
                AuthType.HIVE_AUTH -> w.app.relay.sent.count { it["cmd"]?.jsonPrimitive?.content == "sign_req" }
                else -> w.app.broadcasts().count { "claim_reward_balance" in it.params.toString() }
            }
            assertEquals(1, claims, "one claim, never sent again ($login)")
            assertNull(w.app.env.ui.current.toast, "no failure shown ($login)")
            assertTrue(reporter.reports.none { it.tags["where"] == "wallet.claim" }, "the claim reports nothing ($login)")
            // the send is still counted, as the user's own refusal: one expected warning, no error code
            val sends = reporter.reports.filter { it.tags["where"] == "wallet.send" }
            assertEquals(listOf("true"), sends.map { it.tags["expected"] }, "one expected warning ($login): ${reporter.reports.map { it.tags }}")
            assertTrue(reporter.reports.none { it.tags["error_code"] != null }, "no app error ($login): ${reporter.reports.map { it.tags }}")
            assertTrue(w.app.authBackend.sent.count { it.url.endsWith("portfolio-v2") } > portfolioReads, "the wallet is read again ($login)")
            val hp = w.env.wallet.current.rows.first { it.symbol == "HP" }
            assertFalse(hp.claiming, "$login")
            assertNull(hp.pendingText, "the claimed reward reads 0 until the portfolio agrees ($login)")
            w.env.wallet.close()
        }
    }

    /**
     * PR review (#3773): "Cannot claim that much" means the claim asked for more than is left, not that nothing is left.
     * A read that lagged asked for 1234 VESTS while 400 remain: the account is read again, finds them, and the wallet
     * shows what is left (no mask, no failure), so it can be claimed.
     */
    @Test
    fun aClaimRefusedWhileSomeRewardRemainsKeepsTheRemainderClaimable() = runTest {
        val w = world(this)
        w.broadcastAnswer = {
            FakeTransport.error(it, -32000, "Assert Exception:op.reward_vests <= acnt.get_vest_rewards(): Cannot claim that much VESTS. Claim: 1234.567890 VESTS Actual: 400.000000 VESTS")
        }
        w.env.wallet.start()
        testScheduler.advanceUntilIdle()
        w.app.env.ui.current.toast?.let { w.app.env.ui.dismiss(it.id) }
        var reads = 0
        w.rpc["condenser_api.get_accounts"] = { r ->
            val json = w.accountsJson(r, leo)
            if (reads++ == 0) json else json.replace("\"reward_vesting_balance\":\"1234.567890 VESTS\"", "\"reward_vesting_balance\":\"400.000000 VESTS\"")
        }
        w.env.wallet.claim("HP")
        testScheduler.advanceUntilIdle()
        assertEquals(1, w.app.broadcasts().count { "claim_reward_balance" in it.params.toString() })
        assertTrue(reads >= 2, "the account is read again after the refusal")
        assertNull(w.app.env.ui.current.toast, "no failure shown")
        val hp = w.env.wallet.current.rows.first { it.symbol == "HP" }
        assertFalse(hp.claiming)
        assertNotNull(hp.pendingText, "what is left stays claimable, never masked as claimed")
        // claimed again: the account read now asks for exactly what is left
        w.broadcastAnswer = { FakeTransport.result(it, "{}") }
        w.env.wallet.claim("HP")
        testScheduler.advanceUntilIdle()
        val claims = w.app.broadcasts().filter { "claim_reward_balance" in it.params.toString() }
        assertEquals(2, claims.size)
        assertTrue("400.000000 VESTS" in claims.last().params.toString(), "the second claim asks for the remainder")
        w.env.wallet.close()
    }

    /** PR review: an account read without the reward field says nothing about the reward; it is never masked as claimed. */
    @Test
    fun anAccountReadWithoutTheRewardFieldMasksNothing() = runTest {
        val w = world(this)
        w.env.wallet.start()
        testScheduler.advanceUntilIdle()
        w.rpc["condenser_api.get_accounts"] = { r ->
            w.accountsJson(r, leo).replace("\"reward_vesting_balance\":\"1234.567890 VESTS\",", "")
        }
        w.env.wallet.claim("HP")
        testScheduler.advanceUntilIdle()
        assertEquals("0.617 HP", w.env.wallet.current.rows.first { it.symbol == "HP" }.pendingText, "the reward still shows")
    }

    @Test
    fun aClaimOnItsWayIsNotSentAgainAfterSwitchingAwayAndBack() = runTest {
        val w = world(this)
        KeyVault(w.app.store).save(VaultAccount("spike-other", AuthType.POSTING_KEY, postingKey = com.ecency.core.hive.GoldenVectors.WIF))
        w.env.wallet.start()
        testScheduler.advanceUntilIdle()
        val held = kotlinx.coroutines.CompletableDeferred<Unit>()
        w.gates["condenser_api.broadcast_transaction"] = held
        w.env.wallet.claim("HP")
        testScheduler.runCurrent()
        w.env.session.switchTo("spike-other")
        testScheduler.runCurrent()
        w.env.session.switchTo(w.user)
        testScheduler.runCurrent()
        testScheduler.advanceTimeBy(2_000)
        assertTrue(w.env.wallet.current.rows.first { it.symbol == "HP" }.claiming, "the claim on its way still shows")
        w.env.wallet.claim("HP")
        testScheduler.runCurrent()
        w.gates.remove("condenser_api.broadcast_transaction")
        held.complete(Unit)
        testScheduler.advanceTimeBy(10_000)
        val claims = w.app.broadcasts().filter { "claim_reward_balance" in it.params.toString() }
        assertEquals(1, claims.size, "one claim for one reward")
    }

    @Test
    fun aClaimStoppedByALogoutIsOverAfterTheNextLogin() = runTest {
        val w = world(this)
        w.env.wallet.start()
        testScheduler.advanceUntilIdle()
        val held = kotlinx.coroutines.CompletableDeferred<Unit>()
        w.gates["condenser_api.broadcast_transaction"] = held
        w.env.wallet.claim("HP")
        testScheduler.runCurrent()
        w.env.session.logout(w.user)
        testScheduler.runCurrent()
        w.gates.clear()
        held.complete(Unit)
        KeyVault(w.app.store).run {
            save(VaultAccount(w.user, AuthType.POSTING_KEY, postingKey = AppTestKeys.wif(w.user, KeyRole.POSTING)))
            setCurrentUsername(w.user)
        }
        w.env.session.switchTo(w.user)
        testScheduler.advanceUntilIdle()
        val row = w.env.wallet.current.rows.first { it.symbol == "HP" }
        assertFalse(row.claiming, "the button turns for a claim nobody makes any more")
        assertNotNull(row.pendingText)
        w.env.wallet.claim("HP")
        testScheduler.advanceUntilIdle()
        assertTrue(w.app.broadcasts().any { "claim_reward_balance" in it.params.toString() })
    }

    /**
     * Tester report: after a claim the balances stayed as they were until a manual refresh. The portfolio can still
     * answer the old balance a few seconds after the claim, so it is read again until it shows the claim, with no
     * refresh by the user. Meanwhile the claimed reward reads 0 (RN) and the balance is the server's.
     */
    @Test
    fun aClaimIsReadAgainUntilThePortfolioShowsIt() = runTest {
        val w = world(this)
        w.env.wallet.start()
        testScheduler.advanceUntilIdle()
        val reads = { w.app.authBackend.sent.count { it.url.endsWith("portfolio-v2") } }
        val before = reads()
        // the portfolio answers the old balance twice more, then the claimed one (with a new curation reward since)
        var stale = 2
        val fresh = WalletWorld.PORTFOLIO.replace(
            "\"pendingRewards\":0.617,\"apr\":4.5945,\"liquid\":900.0,\"staked\":950.0",
            "\"pendingRewards\":0.002,\"apr\":4.5945,\"liquid\":900.617,\"staked\":950.617",
        ).replace("\"symbol\":\"HP\",\"layer\":\"hive\",\"balance\":950.0", "\"symbol\":\"HP\",\"layer\":\"hive\",\"balance\":950.617")
        w.http["/wallet-api/portfolio-v2"] = { HttpResult(200, if (stale-- > 0) WalletWorld.PORTFOLIO else fresh) }
        w.env.wallet.claim("HP")
        testScheduler.advanceTimeBy(500)
        testScheduler.runCurrent()
        val claimed = w.env.wallet.current.rows.first { it.symbol == "HP" }
        assertEquals("950.000", claimed.balanceText)
        assertNull(claimed.pendingText)
        // no refresh by the user: read until the portfolio shows the claim, then its own numbers show
        testScheduler.advanceTimeBy(60_000)
        testScheduler.runCurrent()
        val after = w.env.wallet.current.rows.first { it.symbol == "HP" }
        assertEquals("950.617", after.balanceText)
        assertEquals("0.002 HP", after.pendingText)
        assertEquals(3, reads() - before)
        assertFalse(w.env.wallet.current.isUpdating)
    }

    /** A portfolio that never catches up: five reads at most, and the claimed reward reads 0 until the 3 minutes end. */
    @Test
    fun aLaggingPortfolioIsReadFiveTimesAtMost() = runTest {
        val w = world(this)
        w.http["/private-api/points-claim"] = { HttpResult(200, "{}") }
        w.env.wallet.start()
        testScheduler.advanceUntilIdle()
        val reads = { w.app.authBackend.sent.count { it.url.endsWith("portfolio-v2") } }
        val before = reads()
        w.env.wallet.claim("POINTS")
        testScheduler.advanceTimeBy(60_000)
        testScheduler.runCurrent()
        assertEquals(5, reads() - before)
        val points = w.env.wallet.current.rows.first { it.symbol == "POINTS" }
        assertEquals("1,500.500", points.balanceText)
        assertNull(points.pendingText)
    }

    /**
     * Review cases: whatever the portfolio holds besides the claim (a transfer in, a new reward larger than the claim,
     * both), the balance shown is the server's, so the claim is never counted twice, and a new reward can be claimed.
     */
    @Test
    fun theBalanceIsAlwaysTheServersSoAClaimIsNeverCountedTwice() = runTest {
        val w = world(this)
        w.http["/private-api/points-claim"] = { HttpResult(200, "{}") }
        w.env.wallet.start()
        testScheduler.advanceUntilIdle()
        // claimed 0.75; 0.50 came in and 0.80 in new rewards before the next read
        w.http["/wallet-api/portfolio-v2"] = {
            HttpResult(200, WalletWorld.PORTFOLIO.replaceFirst("\"pendingRewards\":0.75", "\"pendingRewards\":0.8").replaceFirst("\"balance\":1500.5", "\"balance\":1501.75"))
        }
        w.env.wallet.claim("POINTS")
        testScheduler.advanceTimeBy(2_500)
        testScheduler.runCurrent()
        val points = w.env.wallet.current.rows.first { it.symbol == "POINTS" }
        assertEquals("1,501.750", points.balanceText)
        assertEquals("0.800 POINTS", points.pendingText)
        w.env.wallet.claim("POINTS")
        testScheduler.runCurrent()
        assertEquals(2, w.app.authBackend.sent.count { it.url.endsWith("/private-api/points-claim") })
    }

    /** A transfer in while the portfolio lacks the claim: the server's balance shows and the claimed reward reads 0. */
    @Test
    fun aTransferInBeforeTheClaimShowsKeepsTheRewardHidden() = runTest {
        val w = world(this)
        w.http["/private-api/points-claim"] = { HttpResult(200, "{}") }
        w.env.wallet.start()
        testScheduler.advanceUntilIdle()
        w.http["/wallet-api/portfolio-v2"] = { HttpResult(200, WalletWorld.PORTFOLIO.replaceFirst("\"balance\":1500.5", "\"balance\":1501.0")) }
        w.env.wallet.claim("POINTS")
        testScheduler.advanceTimeBy(2_500)
        testScheduler.runCurrent()
        val points = w.env.wallet.current.rows.first { it.symbol == "POINTS" }
        assertEquals("1,501.000", points.balanceText)
        assertNull(points.pendingText)
    }

    /** The smallest claim reads 0 too while the portfolio still reports it. */
    @Test
    fun theSmallestClaimIsHiddenWhileThePortfolioLags() = runTest {
        val w = world(this)
        w.http["/private-api/points-claim"] = { HttpResult(200, "{}") }
        w.http["/wallet-api/portfolio-v2"] = { HttpResult(200, WalletWorld.PORTFOLIO.replaceFirst("\"pendingRewards\":0.75", "\"pendingRewards\":0.001")) }
        w.env.wallet.start()
        testScheduler.advanceUntilIdle()
        w.env.wallet.claim("POINTS")
        testScheduler.advanceTimeBy(10_000)
        testScheduler.runCurrent()
        val points = w.env.wallet.current.rows.first { it.symbol == "POINTS" }
        assertEquals("1,500.500", points.balanceText)
        assertNull(points.pendingText)
    }

    @Test
    fun anEngineClaimOnlyHidesThePendingReward() = runTest {
        val w = world(this)
        w.http["/wallet-api/portfolio-v2"] = { HttpResult(200, WalletWorld.PORTFOLIO.replace("\"pendingRewards\":0,\"liquid\":3.5", "\"pendingRewards\":1.5,\"liquid\":3.5")) }
        w.env.wallet.start()
        testScheduler.advanceUntilIdle()
        w.env.wallet.claim("LEO")
        testScheduler.advanceTimeBy(500)
        testScheduler.runCurrent()
        // a token's rewards may go to its stake or its liquid balance, so its balance waits for the portfolio
        val leo = w.env.wallet.current.rows.first { it.symbol == "LEO" }
        assertEquals("3.500", leo.balanceText)
        assertNull(leo.pendingText)
    }

    @Test
    fun claimingAnEngineTokenIsAPostingScotClaim() = runTest {
        val w = world(this)
        w.http["/wallet-api/portfolio-v2"] = { HttpResult(200, WalletWorld.PORTFOLIO.replace("\"pendingRewards\":0,\"liquid\":3.5", "\"pendingRewards\":1.5,\"liquid\":3.5")) }
        w.env.wallet.start()
        testScheduler.advanceUntilIdle()
        w.env.wallet.claim("LEO")
        testScheduler.advanceUntilIdle()
        val op = w.broadcastOps().single()
        assertEquals("custom_json", op[0].jsonPrimitive.content)
        val body = op[1].jsonObject
        assertEquals("scot_claim_token", body["id"]!!.jsonPrimitive.content)
        assertEquals("""[{"symbol":"LEO"}]""", body["json"]!!.jsonPrimitive.content)
        assertEquals(JsonArray(emptyList()), body["required_auths"])
    }

    @Test
    fun claimingPointsIsAPrivateApiCallNotABroadcast() = runTest {
        val w = world(this)
        w.http["/private-api/points-claim"] = { HttpResult(200, "{}") }
        w.env.wallet.start()
        testScheduler.advanceUntilIdle()
        w.env.wallet.claim("POINTS")
        testScheduler.advanceUntilIdle()
        assertTrue(w.app.broadcasts().isEmpty())
        assertTrue(w.app.authBackend.sent.any { it.url.endsWith("/private-api/points-claim") && it.body!!.contains("\"code\"") })
    }

    @Test
    fun anAccountChangeEmptiesTheWallet() = runTest {
        val w = world(this)
        w.env.wallet.start()
        testScheduler.advanceUntilIdle()
        w.env.session.logout(w.user)
        testScheduler.advanceUntilIdle()
        assertNull(w.env.wallet.current.account)
        assertTrue(w.env.wallet.current.rows.isEmpty())
    }

    // ---- history ----

    private fun historyRow(num: Long, op: String, fields: String, trx: String = "0".repeat(40)) =
        """[$num,{"trx_id":"$trx","block":1,"trx_in_block":0,"op_in_trx":0,"virtual_op":false,"timestamp":"2026-10-0${(num % 9) + 1}T10:00:00","op":["$op",$fields]}]"""

    /** README "Foreground refresh": shown again after a long trip, the history is read again as far as it was scrolled, quietly. */
    @Test
    fun assetDetailsShownAfterALongTripReloadAsManyRowsQuietly() = runTest {
        val w = world(this)
        fun hive(num: Long) = historyRow(num, "transfer", """{"from":"spike-voter","to":"spike-bob","amount":"$num.000 HIVE","memo":""}""")
        var newest = listOf(101L, 102L, 103L)
        w.rpc["condenser_api.get_account_history"] = { r ->
            val start = r.params.jsonArray[1].jsonPrimitive.content.toLong()
            (if (start < 0) newest else listOf(1L, 2L)).joinToString(",", "[", "]") { hive(it) }
        }
        w.env.wallet.start()
        val details = w.env.assetDetailsModel("HIVE")
        details.start()
        testScheduler.advanceUntilIdle()
        details.loadMore()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(103L, 102L, 101L, 2L, 1L), details.current.activities.map { it.trxIndex })
        fun reads() = w.app.transport.sent.count { it.method == "condenser_api.get_account_history" }
        val before = reads()

        w.app.env.appLock.onBackground()
        w.app.monotonic += Freshness.STALE_AFTER_MILLIS - 1
        w.app.env.appLock.onForeground()
        details.start()
        testScheduler.advanceUntilIdle()
        assertEquals(before, reads(), "a short trip does not refetch")

        newest = listOf(102L, 103L, 104L)
        val seen = mutableListOf<AssetDetailsState>()
        val watch = details.watch { seen += it }
        w.app.env.appLock.onBackground()
        w.app.monotonic += Freshness.STALE_AFTER_MILLIS
        w.app.env.appLock.onForeground()
        details.start()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(104L, 103L, 102L, 2L, 1L), details.current.activities.map { it.trxIndex }, "both pages again")
        assertTrue(seen.none { it.isRefreshing || it.isLoading || it.activities.isEmpty() }, "no spinner, the rows stay: $seen")
        assertFalse(w.env.wallet.current.isRefreshing)
        watch.close()
        details.close()
    }

    /**
     * Live test: a transfer sent from an asset's details screen updated the balance while the history still started with
     * the older rows. The account's own send reads the history again (chain state), quietly, once the chain had a moment;
     * a node that does not have it yet is asked once more.
     */
    @Test
    fun theAccountsOwnTransferShowsInTheOpenAssetHistory() = runTest {
        val w = world(this)
        fun hive(num: Long) = historyRow(num, "transfer", """{"from":"spike-voter","to":"spike-bob","amount":"$num.000 HIVE","memo":""}""")
        var newest = listOf(101L, 102L, 103L)
        var lagging = 1
        w.rpc["condenser_api.get_account_history"] = { r ->
            val start = r.params.jsonArray[1].jsonPrimitive.content.toLong()
            val rows = if (start >= 0) emptyList() else if (newest.last() == 104L && lagging-- > 0) newest.dropLast(1) else newest
            rows.joinToString(",", "[", "]") { hive(it) }
        }
        w.env.wallet.start()
        val details = w.env.assetDetailsModel("HIVE")
        details.start()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(103L, 102L, 101L), details.current.activities.map { it.trxIndex })

        val m = transfer(w, AppScreen.Transfer("transfer", "HIVE", "hive"))
        m.setRecipient("spike-bob")
        testScheduler.advanceUntilIdle()
        m.setAmount("1")
        m.next()
        m.confirm()
        newest = listOf(101L, 102L, 103L, 104L)
        testScheduler.advanceUntilIdle()
        assertIs<SendPhase.Done>(m.current.phase)
        assertEquals(listOf(104L, 103L, 102L, 101L), details.current.activities.map { it.trxIndex }, "the send is on top")
        assertFalse(details.current.isRefreshing)
        details.close()
    }

    /** #3633: an encrypted memo in the history is read on demand with a key on the device; Repeat never re-sends the cipher text. */
    @Test
    fun anEncryptedMemoInTheHistoryDecryptsWithAKeyOnTheDevice() = runTest {
        val w = world(this)
        val me = w.user
        val incoming = Memo.encode(AppTestKeys.key("spike-bob", KeyRole.MEMO), AppTestKeys.key(me, KeyRole.MEMO).publicKey(), "#for you")
        val outgoing = Memo.encode(AppTestKeys.key(me, KeyRole.POSTING), AppTestKeys.key("spike-bob", KeyRole.MEMO).publicKey(), "#sent by me")
        w.rpc["condenser_api.get_account_history"] = {
            "[" + historyRow(101, "transfer", """{"from":"$me","to":"spike-bob","amount":"1.000 HIVE","memo":"$outgoing"}""") + "," +
                historyRow(102, "transfer", """{"from":"spike-bob","to":"$me","amount":"2.000 HIVE","memo":"$incoming"}""") + "," +
                historyRow(103, "transfer", """{"from":"spike-bob","to":"$me","amount":"3.000 HIVE","memo":"#just a tag"}""") + "]"
        }
        w.env.wallet.start()
        val details = w.env.assetDetailsModel("HIVE")
        details.start()
        testScheduler.advanceUntilIdle()
        val rows = details.current.activities.associateBy { it.trxIndex }
        assertTrue(rows[101]!!.encryptedMemo)
        assertTrue(rows[102]!!.encryptedMemo)
        assertFalse(rows[103]!!.encryptedMemo, "a # memo that is no cipher text is shown as it is")
        // Repeat before the memo is read: no cipher text goes back into a transfer
        details.repeat(rows[101]!!)
        assertEquals("", w.env.transferPrefill!!.memo)
        // the posting key sent it, so it reads it back
        details.decryptMemo(rows[101]!!)
        testScheduler.advanceUntilIdle()
        assertEquals("sent by me", details.current.decryptedMemos[rows[101]!!.key])
        details.repeat(rows[101]!!)
        assertEquals("#sent by me", w.env.transferPrefill!!.memo, "repeated as the text, encrypted again")
        // the incoming one needs the memo key, not on the device yet
        details.decryptMemo(rows[102]!!)
        testScheduler.advanceUntilIdle()
        assertNull(details.current.decryptedMemos[rows[102]!!.key])
        assertEquals(TransferCopy.DECRYPT_MEMO_FAILED, w.env.ui.current.toast?.text)
        KeyVault(w.app.store).run { save(account(me)!!.copy(memoKey = AppTestKeys.wif(me, KeyRole.MEMO))) }
        details.decryptMemo(rows[102]!!)
        testScheduler.advanceUntilIdle()
        assertEquals("for you", details.current.decryptedMemos[rows[102]!!.key])
        details.close()
    }

    @Test
    fun chainHistoryIsNewestFirstAcrossAscendingPagesAndAsksOnlyTheTabsOperations() = runTest {
        val w = world(this)
        val pages = ArrayDeque(
            listOf(
                // the newest page: ascending, as hived sends it
                "[" + historyRow(101, "transfer", """{"from":"spike-voter","to":"spike-bob","amount":"1.000 HIVE","memo":"a"}""", "ab".repeat(20)) + "," +
                    historyRow(102, "transfer", """{"from":"spike-bob","to":"spike-voter","amount":"2.000 HBD","memo":""}""") + "," +
                    historyRow(103, "claim_reward_balance", """{"account":"spike-voter","reward_hive":"0.500 HIVE","reward_hbd":"0.000 HBD","reward_vests":"0.000000 VESTS"}""") + "]",
                "[" + historyRow(1, "transfer_to_vesting", """{"from":"spike-voter","to":"spike-voter","amount":"5.000 HIVE"}""") + "," +
                    // the HIVE tab keeps curation rewards by the SDK's filter; their HP value fails the ticker match
                    historyRow(3, "curation_reward", """{"curator":"spike-voter","reward":"10.000000 VESTS","comment_author":"a","comment_permlink":"p"}""") + "," +
                    // a node repeating a row of the newer page: shown once
                    historyRow(101, "transfer", """{"from":"spike-voter","to":"spike-bob","amount":"1.000 HIVE","memo":"a"}""", "ab".repeat(20)) + "," +
                    historyRow(2, "transfer", """{"from":"spike-voter","to":"spike-carol","amount":"3.000 HIVE","memo":""}""") + "]",
            ),
        )
        w.rpc["condenser_api.get_account_history"] = { pages.removeFirst() }
        w.env.wallet.start()
        val details = w.env.assetDetailsModel("HIVE")
        details.start()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(103L, 101L), details.current.activities.map { it.trxIndex }) // HBD row dropped by ticker
        val first = w.app.transport.sent.first { it.method == "condenser_api.get_account_history" }.params.jsonArray
        assertEquals("spike-voter", first[0].jsonPrimitive.content)
        assertEquals(-1L, first[1].jsonPrimitive.content.toLong())
        assertEquals(100L, first[2].jsonPrimitive.content.toLong())
        assertEquals(WalletHistory.mask(WalletHistory.opsFor("HIVE")).first, first[3].jsonPrimitive.content)
        details.loadMore()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(103L, 101L, 2L, 1L), details.current.activities.map { it.trxIndex })
        val second = w.app.transport.sent.last { it.method == "condenser_api.get_account_history" }.params.jsonArray
        assertEquals(100L, second[1].jsonPrimitive.content.toLong()) // oldest index of the page minus one
        assertFalse(details.current.endReached, "index 0 is still ahead")
        val row = details.current.activities.first { it.trxIndex == 101L }
        assertEquals("@spike-voter to @spike-bob", row.details)
        assertEquals("ab".repeat(20), row.trxId)
        assertTrue(row.repeatable)
        assertEquals("0.500 HIVE ", details.current.activities.first().value.trimStart())
    }

    @Test
    fun anEmptyFilteredPageAdvancesByItselfAtMostFiveTimes() = runTest {
        val w = world(this)
        var calls = 0
        w.rpc["condenser_api.get_account_history"] = { r ->
            calls++
            val start = r.params.jsonArray[1].jsonPrimitive.content.toLong()
            val top = if (start < 0) 1000L else start
            "[" + historyRow(top - 1, "transfer", """{"from":"a","to":"b","amount":"1.000 HBD","memo":""}""") + "," + historyRow(top, "transfer", """{"from":"a","to":"b","amount":"1.000 HBD","memo":""}""") + "]"
        }
        w.env.wallet.start()
        val details = w.env.assetDetailsModel("HIVE")
        details.start()
        testScheduler.advanceUntilIdle()
        assertEquals(1 + AssetDetailsModel.MAX_AUTO_ADVANCE, calls)
        assertTrue(details.current.activities.isEmpty())
    }

    @Test
    fun historyCategoriesAreWebsGroupsCutToEachAsset() {
        assertEquals(
            listOf(HistoryCategory.ALL, HistoryCategory.TRANSFERS, HistoryCategory.MARKET, HistoryCategory.STAKE, HistoryCategory.REWARDS),
            WalletHistory.categoriesFor("HIVE"),
        )
        assertEquals(
            listOf(HistoryCategory.ALL, HistoryCategory.TRANSFERS, HistoryCategory.MARKET, HistoryCategory.INTEREST, HistoryCategory.REWARDS),
            WalletHistory.categoriesFor("HBD"),
        )
        assertEquals(listOf(HistoryCategory.ALL, HistoryCategory.STAKE, HistoryCategory.REWARDS), WalletHistory.categoriesFor("HP"))
        assertEquals(listOf("transfer_to_vesting", "fill_vesting_withdraw"), HistoryCategory.STAKE.opsFor("HIVE"))
        assertEquals(
            listOf("withdraw_vesting", "transfer_to_vesting", "fill_vesting_withdraw", "delegate_vesting_shares").toSet(),
            HistoryCategory.STAKE.opsFor("HP").toSet(),
        )
        assertEquals(listOf("claim_reward_balance", "author_reward", "comment_benefactor_reward", "proposal_pay"), HistoryCategory.REWARDS.opsFor("HBD"))
        // every category asks only for operations the asset has, and the categories cover the asset's whole set
        for (symbol in listOf("HIVE", "HBD", "HP")) {
            val all = WalletHistory.opsFor(symbol).toSet()
            val cats = WalletHistory.categoriesFor(symbol).drop(1)
            cats.forEach { assertTrue(all.containsAll(it.opsFor(symbol)), "$symbol ${it.name}") }
            assertEquals(all, cats.flatMap { it.opsFor(symbol) }.toSet(), symbol)
        }
        // a set the sheet made is no category; none is All
        assertEquals(HistoryCategory.ALL, WalletHistory.categoryOf("HBD", null))
        assertEquals(HistoryCategory.INTEREST, WalletHistory.categoryOf("HBD", listOf("interest")))
        assertNull(WalletHistory.categoryOf("HBD", listOf("interest", "transfer")))
    }

    @Test
    fun aCategorySendsItsOperationsAsTheBitmaskAndHbdShowsInterest() = runTest {
        val w = world(this)
        val asked = mutableListOf<List<String?>>()
        w.rpc["condenser_api.get_account_history"] = { r ->
            val p = r.params.jsonArray
            asked += listOf(p.getOrNull(3)?.jsonPrimitive?.contentOrNull, p.getOrNull(4)?.jsonPrimitive?.contentOrNull)
            "[" + historyRow(7, "interest", """{"owner":"spike-voter","interest":"0.125 HBD","is_saved_into_hbd_balance":true}""") + "," +
                historyRow(8, "proposal_pay", """{"receiver":"spike-voter","payer":"hive.fund","payment":"10.000 HBD","trx_id":"","op_in_trx":0}""") + "]"
        }
        listOf("get_savings_withdraw_from", "get_conversion_requests", "get_collateralized_conversion_requests", "get_open_orders")
            .forEach { m -> w.rpc["condenser_api.$m"] = { "[]" } }
        w.env.wallet.start()
        val d = w.env.assetDetailsModel("HBD")
        d.start()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("proposal_pay", "interest"), d.current.activities.map { it.textKey })
        assertEquals("0.125 HBD", d.current.activities.last().value)
        assertEquals(WalletHistory.categoriesFor("HBD"), d.current.categories)
        assertEquals(HistoryCategory.ALL, d.current.category)
        assertEquals(WalletHistory.mask(WalletHistory.opsFor("HBD")).toList(), asked.last())

        d.setCategory(HistoryCategory.INTEREST)
        testScheduler.advanceUntilIdle()
        assertEquals(HistoryCategory.INTEREST, d.current.category)
        assertEquals(listOf("interest"), d.current.filter)
        assertEquals(WalletHistory.mask(listOf("interest")).toList(), asked.last(), "the server filters by the category's bitmask")
        assertEquals("Interest", WalletCopy.label("interest"))
        d.setCategory(HistoryCategory.ALL)
        testScheduler.advanceUntilIdle()
        assertNull(d.current.filter)
        assertEquals(WalletHistory.mask(WalletHistory.opsFor("HBD")).toList(), asked.last())
    }

    @Test
    fun aPointsTypeIsAskedFromTheServerAsWebDoes() = runTest {
        val w = world(this)
        val types = mutableListOf<Int>()
        w.http["/private-api/point-list"] = { r ->
            val type = kotlinx.serialization.json.Json.parseToJsonElement(r.body!!).jsonObject["type"]!!.jsonPrimitive.content.toInt()
            types += type
            HttpResult(200, if (type == 120) """[{"id":3,"amount":"0.100","type":120,"sender":null,"receiver":null,"memo":null,"created":"2026-10-06T07:00:00"}]""" else "[]")
        }
        w.env.wallet.start()
        val points = w.env.assetDetailsModel("POINTS")
        points.start()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(0) + WalletHistory.POINT_TYPES, points.current.pointTypes)
        assertTrue(points.current.categories.isEmpty())
        points.setPointType(120)
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(0, 120), types)
        assertEquals(listOf("vote_title"), points.current.activities.map { it.textKey })
        // the chips drop the rows' "Points for" (owner note 10-28); the rows keep it
        assertEquals("Vote", WalletCopy.pointTypeLabel(120))
        assertEquals("Points for vote", points.current.activities.single().let { WalletCopy.label(it.textKey) })
        assertEquals(
            listOf("All", "Heartbeats", "Login", "Usage bonus", "Post", "Comment", "Vote", "Reblog", "Delegation reward", "Referral rewards", "Community Reward", "Transfers sent", "Transfers received"),
            points.current.pointTypes.map(WalletCopy::pointTypeLabel),
        )
        assertEquals(points.current.pointTypes.size, points.current.pointTypes.map(WalletCopy::pointTypeLabel).toSet().size, "every chip its own name")
        for (type in points.current.pointTypes) assertFalse(WalletCopy.pointTypeLabel(type).startsWith("Points for"), "chip $type")
        points.setPointType(4242) // not a type: nothing asked
        points.setPointType(0)
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(0, 120, 0), types)
        assertEquals("All", WalletCopy.pointTypeLabel(0))
    }

    @Test
    fun hpHistoryShowsDelegationsAndPowerUpsInHp() = runTest {
        val rows = listOf(
            com.ecency.core.api.wallet.HistoryRow.fromJson(kotlinx.serialization.json.Json.parseToJsonElement(historyRow(5, "delegate_vesting_shares", """{"delegator":"spike-voter","delegatee":"spike-bob","vesting_shares":"1000.000000 VESTS"}""")))!!,
            com.ecency.core.api.wallet.HistoryRow.fromJson(kotlinx.serialization.json.Json.parseToJsonElement(historyRow(6, "transfer_to_vesting", """{"from":"spike-voter","to":"spike-voter","amount":"5.000 HIVE"}""")))!!,
            com.ecency.core.api.wallet.HistoryRow.fromJson(kotlinx.serialization.json.Json.parseToJsonElement(historyRow(7, "curation_reward", """{"curator":"spike-voter","reward":"2000000.000000 VESTS","comment_author":"a","comment_permlink":"p"}""")))!!,
            com.ecency.core.api.wallet.HistoryRow.fromJson(kotlinx.serialization.json.Json.parseToJsonElement(historyRow(8, "transfer", """{"from":"a","to":"b","amount":"1.000 HIVE","memo":""}""")))!!,
        )
        val page = WalletHistory.order(WalletHistory.page(rows, "HP", WalletHistory.opsFor("HP"), 500.0))
        assertEquals(listOf(7L, 6L, 5L), page.map { it.trxIndex })
        assertEquals("1000.000 HP", page.first().value)
        assertEquals("@a/p", page.first().details)
    }

    /** A reward row names the post that earned it, so its details link opens that post; a transfer names none. */
    @Test
    fun aRewardRowNamesThePostThatEarnedIt() {
        fun groom(op: String, fields: String) = WalletHistory.groom(
            com.ecency.core.api.wallet.HistoryRow.fromJson(kotlinx.serialization.json.Json.parseToJsonElement(historyRow(9, op, fields)))!!, 500.0,
        )
        val key = com.ecency.core.api.model.PostKey("spike-alice", "a-post")
        // condenser get_account_history fields, as RN utils/wallet.ts groomingTransactionData reads them
        assertEquals(key, groom("curation_reward", """{"curator":"spike-voter","reward":"1000.000000 VESTS","comment_author":"spike-alice","comment_permlink":"a-post","payout_must_be_claimed":false}""")?.post)
        assertEquals(key, groom("author_reward", """{"author":"spike-alice","permlink":"a-post","hbd_payout":"1.000 HBD","hive_payout":"0.000 HIVE","vesting_payout":"0.000000 VESTS"}""")?.post)
        assertEquals(key, groom("comment_benefactor_reward", """{"benefactor":"spike-voter","author":"spike-alice","permlink":"a-post","hbd_payout":"0.000 HBD","hive_payout":"0.000 HIVE","vesting_payout":"1.000000 VESTS"}""")?.post)
        assertEquals("https://ecency.com/@spike-alice/a-post", groom("curation_reward", """{"curator":"v","reward":"1.000000 VESTS","comment_author":"spike-alice","comment_permlink":"a-post"}""")?.postLink)
        assertNull(groom("curation_reward", """{"curator":"spike-voter","reward":"1.000000 VESTS","comment_author":"","comment_permlink":""}""")?.post)
        assertNull(groom("author_reward", """{"author":"spike-alice","permlink":"","hbd_payout":"1.000 HBD"}""")?.post)
        assertNull(groom("transfer", """{"from":"a","to":"b","amount":"1.000 HIVE","memo":"spike-alice/a-post"}""")?.post)
        assertNull(groom("claim_reward_balance", """{"account":"a","reward_hive":"0.000 HIVE","reward_hbd":"1.000 HBD","reward_vests":"0.000000 VESTS"}""")?.post)
        // Hive Engine reward rows name theirs as authorperm (RN groomingEngineHistory)
        val engine = { o: String -> WalletHistory.groomEngine(kotlinx.serialization.json.Json.parseToJsonElement(o).jsonObject) }
        assertEquals(key, engine("""{"operation":"comments_curationReward","timestamp":1700000000,"quantity":"1","symbol":"LEO","authorperm":"@spike-alice/a-post"}""")?.post)
        assertNull(engine("""{"operation":"tokens_transfer","timestamp":1700000000,"quantity":"1","symbol":"LEO","from":"a","to":"b"}""")?.post)
    }

    @Test
    fun pendingRequestsNameTheSymbolAndComeSoonestFirstWithCancelableOrders() = runTest {
        val w = world(this)
        w.rpc["condenser_api.get_account_history"] = { "[]" }
        w.rpc["condenser_api.get_savings_withdraw_from"] = { """[{"id":1,"from":"spike-voter","to":"spike-voter","memo":"","request_id":7,"amount":"1.000 HIVE","complete":"2026-10-09T00:00:00"}]""" }
        w.rpc["condenser_api.get_conversion_requests"] = { """[{"id":2,"owner":"spike-voter","requestid":9,"amount":"2.000 HBD","conversion_date":"2026-10-08T00:00:00"}]""" }
        w.rpc["condenser_api.get_collateralized_conversion_requests"] = { "[]" }
        w.rpc["condenser_api.get_open_orders"] = { """[{"id":3,"created":"2026-10-06T00:00:00","expiration":"2026-10-07T00:00:00","seller":"spike-voter","orderid":912345678,"for_sale":1000,"sell_price":{"base":"1.000 HIVE","quote":"0.250 HBD"}}]""" }
        w.rpc["condenser_api.find_recurrent_transfers"] = { """[{"id":4,"trigger_date":"2026-10-07T00:00:00","from":"spike-voter","to":"spike-bob","amount":"1.500 HIVE","memo":"m","recurrence":24,"consecutive_failures":0,"remaining_executions":5},{"id":5,"trigger_date":"2026-10-07T00:00:00","from":"spike-voter","to":"spike-bob","amount":"9.000 HBD","memo":"","recurrence":24,"remaining_executions":2}]""" }
        w.env.wallet.start()
        val d = w.env.assetDetailsModel("HIVE")
        d.start()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("open_order", "withdraw_savings"), d.current.pending.map { it.textKey })
        assertTrue(d.current.pending.first().cancelable)
        assertEquals(SummaryRow(WalletCopy.TOTAL_RECURRENT, "1.500 HIVE", DetailsSheet.RECURRENT_TRANSFERS), d.current.summary.last())
        // cancelling the order asks first, then sends one active limit_order_cancel
        d.cancelOrder(912345678)
        assertIs<DetailsPrompt.CancelOrder>(d.current.prompt)
        d.confirmPrompt()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("""["limit_order_cancel",{"owner":"spike-voter","orderid":912345678}]"""), w.broadcastOpsJson())
        // the recurrent delete keeps the schedule's recurrence and sends 0 with 2 executions
        d.deleteRecurrent(d.current.recurrent.single())
        d.confirmPrompt()
        testScheduler.advanceUntilIdle()
        assertEquals(
            """["recurrent_transfer",{"from":"spike-voter","to":"spike-bob","amount":"0.000 HIVE","memo":"m","recurrence":24,"executions":2,"extensions":[]}]""",
            w.broadcastOpsJson().last(),
        )
        assertTrue(d.current.recurrent.isEmpty())
    }

    /** An order's number is its owner's choice: another account's order with the same one is not the cancelled one. */
    @Test
    fun aCancelledOrderIsNotHiddenForAnotherAccount() = runTest {
        val w = world(this)
        KeyVault(w.app.store).save(VaultAccount("spike-other", AuthType.POSTING_KEY, postingKey = com.ecency.core.hive.GoldenVectors.WIF))
        listOf("get_account_history", "get_savings_withdraw_from", "get_conversion_requests", "get_collateralized_conversion_requests", "find_recurrent_transfers").forEach { w.rpc["condenser_api.$it"] = { "[]" } }
        w.rpc["condenser_api.get_open_orders"] = {
            """[{"id":911,"created":"2026-10-06T00:00:00","expiration":"2026-10-07T00:00:00","seller":"spike-voter","orderid":911,"for_sale":1000,"sell_price":{"base":"1.000 HIVE","quote":"0.300 HBD"}}]"""
        }
        w.env.wallet.start()
        val d = w.env.assetDetailsModel("HIVE")
        d.start()
        testScheduler.advanceUntilIdle()
        d.cancelOrder(911)
        d.confirmPrompt()
        testScheduler.advanceTimeBy(2_500)
        assertTrue(d.current.pending.isEmpty())
        w.env.session.switchTo("spike-other")
        testScheduler.runCurrent()
        d.refresh()
        testScheduler.runCurrent()
        assertEquals("spike-other", d.current.account)
        assertEquals(listOf(911L), d.current.pending.map { it.trxIndex })
    }

    /** A node a block behind lists a cancelled order once more, and one that fails says nothing about the others. */
    @Test
    fun aCancelledOrderLeavesTheRequestsAndAFailedReadKeepsTheOthers() = runTest {
        fun order(id: Int) = """{"id":$id,"created":"2026-10-06T00:00:00","expiration":"2026-10-07T00:00:00","seller":"spike-voter","orderid":$id,"for_sale":1000,"sell_price":{"base":"1.000 HIVE","quote":"0.250 HBD"}}"""
        val w = world(this)
        listOf("get_account_history", "get_savings_withdraw_from", "get_conversion_requests", "get_collateralized_conversion_requests", "find_recurrent_transfers").forEach { w.rpc["condenser_api.$it"] = { "[]" } }
        var reads = 0
        w.rpc["condenser_api.get_open_orders"] = { reads++; "[${order(911)},${order(922)}]" }
        w.env.wallet.start()
        val d = w.env.assetDetailsModel("HIVE")
        d.start()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(911L, 922L), d.current.pending.map { it.trxIndex })
        d.cancelOrder(911)
        d.confirmPrompt()
        testScheduler.advanceTimeBy(2_500)
        assertEquals(1, reads, "no node knows more before the next block")
        assertEquals(listOf(922L), d.current.pending.map { it.trxIndex })
        testScheduler.advanceUntilIdle()
        assertTrue(reads > 1)
        assertEquals(listOf(922L), d.current.pending.map { it.trxIndex })
        for (answer in listOf<() -> String?>({ throw IllegalStateException("node down") }, { """{"orders":[]}""" })) {
            w.rpc["condenser_api.get_open_orders"] = { answer() }
            d.refresh()
            testScheduler.advanceUntilIdle()
            assertEquals(listOf(922L), d.current.pending.map { it.trxIndex })
        }
    }

    /** Of the two kinds of conversions one that could not be read is not taken for none: the open ones stay. */
    @Test
    fun openConversionsStayWhileOneKindOfThemCannotBeRead() = runTest {
        val w = world(this)
        listOf("get_account_history", "get_savings_withdraw_from", "get_conversion_requests", "get_open_orders", "find_recurrent_transfers").forEach { w.rpc["condenser_api.$it"] = { "[]" } }
        w.rpc["condenser_api.get_collateralized_conversion_requests"] = {
            """[{"id":1,"owner":"spike-voter","requestid":5,"collateral_amount":"5.000 HIVE","converted_amount":"1.000 HBD","conversion_date":"2026-10-08T00:00:00"}]"""
        }
        w.env.wallet.start()
        val d = w.env.assetDetailsModel("HIVE")
        d.start()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("5.000 HIVE"), d.current.pending.map { it.value })
        w.rpc["condenser_api.get_collateralized_conversion_requests"] = { throw IllegalStateException("node down") }
        d.refresh()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("5.000 HIVE"), d.current.pending.map { it.value })

        // the other kind follows its own answers meanwhile
        w.rpc["condenser_api.get_conversion_requests"] = { """[{"id":2,"owner":"spike-voter","requestid":9,"amount":"2.000 HBD","conversion_date":"2026-10-08T00:00:00"}]""" }
        val hbd = w.env.assetDetailsModel("HBD")
        hbd.start()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("2.000 HBD"), hbd.current.pending.map { it.value })
        w.rpc["condenser_api.get_conversion_requests"] = { "[]" }
        hbd.refresh()
        testScheduler.advanceUntilIdle()
        assertEquals(emptyList(), hbd.current.pending.map { it.value })
    }

    /** Review: the wallet details' delete sends an empty memo for a `#` one, as the transfer screen's does. */
    @Test
    fun aScheduleDeletedFromTheWalletDetailsSendsAnEmptyHashMemo() = runTest {
        val w = world(this)
        w.rpc["condenser_api.get_account_history"] = { "[]" }
        listOf("get_savings_withdraw_from", "get_conversion_requests", "get_collateralized_conversion_requests", "get_open_orders").forEach { w.rpc["condenser_api.$it"] = { "[]" } }
        w.rpc["condenser_api.find_recurrent_transfers"] = { """[{"id":4,"trigger_date":"2026-10-07T00:00:00","from":"spike-voter","to":"spike-bob","amount":"1.500 HIVE","memo":"#a private note","recurrence":24,"consecutive_failures":0,"remaining_executions":5}]""" }
        w.env.wallet.start()
        val d = w.env.assetDetailsModel("HIVE")
        d.start()
        testScheduler.advanceUntilIdle()
        d.deleteRecurrent(d.current.recurrent.single())
        d.confirmPrompt()
        testScheduler.advanceUntilIdle()
        assertEquals(
            """["recurrent_transfer",{"from":"spike-voter","to":"spike-bob","amount":"0.000 HIVE","memo":"","recurrence":24,"executions":2,"extensions":[]}]""",
            w.broadcastOpsJson().last(),
        )
    }

    @Test
    fun theSummaryAndActionsFollowRn() = runTest {
        val w = world(this)
        w.rpc["condenser_api.get_account_history"] = { "[]" }
        listOf("get_savings_withdraw_from", "get_conversion_requests", "get_collateralized_conversion_requests", "get_open_orders", "find_recurrent_transfers")
            .forEach { m -> w.rpc["condenser_api.$m"] = { "[]" } }
        w.env.wallet.start()
        val hp = w.env.assetDetailsModel("HP")
        hp.start()
        testScheduler.advanceUntilIdle()
        val s = hp.current
        // no balance row for HP; staked, value, then the server's extra rows
        assertEquals(listOf("Staked", "Estimated value", "Outgoing delegations", "Unstaking (144h)"), s.summary.map { it.label })
        assertEquals(DetailsSheet.OUTGOING_DELEGATIONS, s.summary[2].opens)
        assertEquals("APR 4.595%", s.aprText)
        assertEquals(listOf("Delegate", "Unstake", "Withdraw Accounts"), s.actions.map { it.label })
        assertEquals(AppScreen.Transfer("delegate_vesting_shares", "HP", "hive"), s.actions[0].screen)
        val hive = w.env.assetDetailsModel("HIVE")
        hive.start()
        testScheduler.advanceUntilIdle()
        // recurrent_transfer is not a button (RN filters it); swap goes to the trade screen
        assertEquals(listOf("transfer", "transfer_to_savings", "transfer_to_vesting", "swap_token"), hive.current.actions.map { it.actionName })
        assertEquals(AppScreen.Trade("HIVE"), hive.current.actions[3].screen)
        val points = w.env.assetDetailsModel("POINTS")
        w.http["/private-api/point-list"] = { HttpResult(200, """[{"id":9,"amount":"-50.000","type":997,"sender":null,"receiver":null,"memo":"x","created":"2026-10-06T07:00:00"},{"id":8,"amount":"5.000","type":998,"sender":null,"receiver":"spike-bob","memo":null,"created":"2026-10-05T07:00:00"}]""") }
        points.start()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(AppScreen.Transfer("ecency_point_transfer", "POINT", "points"), AppScreen.Redeem("promote"), AppScreen.Redeem("boost_plus")), points.current.actions.map { it.screen })
        assertEquals(listOf("burned_title", "outgoing_transfer_title"), points.current.activities.map { it.textKey })
        assertEquals("to @spike-bob", points.current.activities[1].details)
        // repeating the outgoing transfer prefills the counterparty and amount, outside the saved navigation
        val again = points.repeat(points.current.activities[1])
        assertEquals(AppScreen.Transfer("ecency_point_transfer", "POINT", "points", "spike-bob"), again)
        assertEquals("5.000", w.env.transferPrefill?.amount)
        assertTrue(NavState().push(again!!).encode().none { it.contains("5.000") })
    }

    // ---- transfers ----

    private suspend fun TestScope.transfer(w: WalletWorld, screen: AppScreen.Transfer): TransferModel {
        w.env.wallet.start()
        val m = w.env.transferModel(screen)!!
        m.start()
        testScheduler.advanceUntilIdle()
        return m
    }

    @Test
    fun aMultiRecipientTransferIsOneTransactionWithOneActionAndNeverSendsTwice() = runTest {
        val w = world(this)
        val m = transfer(w, AppScreen.Transfer("transfer", "HIVE", "hive"))
        assertEquals("12.345", m.current.balance)
        m.setRecipient("spike-bob, spike-carol")
        testScheduler.advanceUntilIdle()
        assertTrue(m.current.recipientValid)
        m.setAmount("1,2345")
        assertEquals("1.234", m.current.amount)
        m.setAmount("20") // above the balance: refused
        assertEquals("1.234", m.current.amount)
        m.setMemo("hi")
        m.next()
        assertIs<TransferPrompt.Confirm>(m.current.prompt)
        m.confirm()
        m.confirm()
        testScheduler.advanceUntilIdle()
        assertEquals(1, w.app.broadcasts().size)
        assertEquals(
            listOf(
                """["transfer",{"from":"spike-voter","to":"spike-bob","amount":"1.234 HIVE","memo":"hi"}]""",
                """["transfer",{"from":"spike-voter","to":"spike-carol","amount":"1.234 HIVE","memo":"hi"}]""",
            ),
            w.broadcastOpsJson(),
        )
        assertIs<SendPhase.Done>(m.current.phase)
        assertTrue(m.current.closed)
        assertEquals(WalletCopy.SUCCESSFUL, w.env.ui.current.toast?.text)
    }

    /** RN assetCard: a side chain token shows the digits it has (up to 8), every coin three. */
    @Test
    fun aSmallTokenBalanceShowsAllItsDigits() = runTest {
        val names = listOf("SWAP.BTC", "LEO", "WHOLE", "LONG")
        val w = world(this, names.joinToString(",", "[", "]") { """{"symbol":"$it","type":"ENGINE","meta":{"show":true}}""" })
        fun token(symbol: String, precision: Int, figures: String) =
            """{"name":"$symbol","symbol":"$symbol","layer":"engine","fiatRate":0.1,"currency":"USD","precision":$precision,"actions":[{"id":"transfer"}],$figures},"""
        val leo = """{"name":"Leo","symbol":"LEO","""
        w.http["/wallet-api/portfolio-v2"] = {
            HttpResult(
                200,
                WalletWorld.PORTFOLIO.replace(
                    leo,
                    token("SWAP.BTC", 8, """"balance":0.00022345,"liquid":0.00012345,"staked":0.0001,"pendingRewards":0.00000005""") +
                        token("WHOLE", 0, """"balance":12,"liquid":12""") + token("LONG", 18, """"balance":1234.5,"liquid":1234.5""") + leo,
                ),
            )
        }
        w.env.wallet.start()
        val details = w.env.assetDetailsModel("SWAP.BTC")
        details.start()
        testScheduler.advanceUntilIdle()
        val rows = w.env.wallet.current.rows.associateBy { it.symbol }
        assertEquals("0.00022345", rows.getValue("SWAP.BTC").balanceText)
        assertEquals("0.00000005 SWAP.BTC", rows.getValue("SWAP.BTC").pendingText)
        assertEquals("1,234.50000000", rows.getValue("LONG").balanceText)
        assertEquals("3.500", rows.getValue("LEO").balanceText)
        assertEquals("12.000", rows.getValue("WHOLE").balanceText)
        assertEquals("12.345", rows.getValue("HIVE").balanceText)
        assertEquals("950.000", rows.getValue("HP").balanceText)
        assertEquals(
            listOf(SummaryRow(WalletCopy.BALANCE, "0.00012345"), SummaryRow(WalletCopy.STAKED, "0.00010000")),
            details.current.summary.filter { it.label == WalletCopy.BALANCE || it.label == WalletCopy.STAKED },
        )
    }

    /** A name copied from a post or a chat comes with its @. */
    @Test
    fun namesWithAnAtSignAreTheSameNamesInEveryTransfer() = runTest {
        suspend fun ops(screen: AppScreen.Transfer, names: String): List<String> {
            val w = world(this)
            w.http["/private-api/points"] = { HttpResult(200, """{"points":"50.000","unclaimed_points":"0"}""") }
            w.http["/private-api/engine-api"] = { req ->
                if (req.body!!.contains("\"balances\"")) HttpResult(200, """{"result":[{"account":"spike-voter","symbol":"LEO","balance":"3.500","stake":"0"}]}""")
                else HttpResult(200, """{"result":[{"symbol":"LEO","name":"Leo","precision":3}]}""")
            }
            val m = transfer(w, screen)
            m.setRecipient(names)
            testScheduler.advanceUntilIdle()
            assertTrue(m.current.recipientValid, "$names ${screen.fund}")
            m.setAmount("1")
            assertTrue(m.current.nextEnabled, "$names ${screen.fund}")
            m.next()
            assertIs<TransferPrompt.Confirm>(m.current.prompt)
            m.confirm()
            testScheduler.advanceUntilIdle()
            return w.broadcastOpsJson()
        }
        fun hive(to: String) = """["transfer",{"from":"spike-voter","to":"$to","amount":"1.000 HIVE","memo":""}]"""
        assertEquals(listOf(hive("spike-bob")), ops(AppScreen.Transfer("transfer", "HIVE", "hive"), "@spike-bob"))
        assertEquals(listOf(hive("spike-bob"), hive("spike-carol")), ops(AppScreen.Transfer("transfer", "HIVE", "hive"), "@Spike-bob, @ @spike-carol"))
        assertTrue("\\\"to\\\":\\\"spike-bob\\\"" in ops(AppScreen.Transfer("transfer", "LEO", "engine"), "@spike-bob").single())
        assertTrue("\\\"receiver\\\":\\\"spike-bob\\\"" in ops(AppScreen.Transfer("ecency_point_transfer", "POINT", "points"), "@spike-bob").single())
    }

    /** The list of known scam accounts and the suggestions read the name without its @ too. */
    @Test
    fun aNameWithAnAtSignIsLookedUpAsTheNameItIs() = runTest {
        val w = world(this)
        val m = transfer(w, AppScreen.Transfer("transfer", "HIVE", "hive"))
        m.setRecipient("@spike-scam")
        testScheduler.advanceUntilIdle()
        assertTrue(m.current.badActor)
        m.setRecipient("@spike-bo")
        testScheduler.advanceUntilIdle()
        assertFalse(m.current.recipientValid)
        assertEquals(listOf("spike-bob", "spike-bobby"), m.current.suggestions)
    }

    @Test
    fun lowLiquidityCountsEveryRecipient() = runTest {
        val w = world(this)
        val m = transfer(w, AppScreen.Transfer("transfer", "HIVE", "hive"))
        m.setRecipient("spike-bob spike-carol")
        testScheduler.advanceUntilIdle()
        m.setAmount("7")
        m.next()
        assertEquals(TransferPrompt.Alert(TransferCopy.LOW_LIQUIDITY, ""), m.current.prompt)
        assertTrue(w.app.broadcasts().isEmpty())
    }

    /** RN takes 50 names in one transfer (transferContainer) and told five: the text says what the form takes. */
    @Test
    fun aNameTooManyIsNotTakenAndTheTextSaysHowManyAre() = runTest {
        val w = world(this)
        val m = transfer(w, AppScreen.Transfer("transfer", "HIVE", "hive"))
        val fifty = (1..50).joinToString(" ") { "spike-a$it" }
        m.setRecipient(fifty)
        assertEquals(50, m.current.recipients.size)
        assertNull(w.env.ui.current.toast)
        m.setRecipient("$fifty spike-bob")
        assertEquals(fifty, m.current.recipient)
        assertEquals("Max 50 usernames allowed.", w.env.ui.current.toast?.text)
    }

    /** Tester report: RN's sender and recipient avatars over the recipient field, on every transfer with one (Points too). */
    @Test
    fun theSenderAndEachTypedRecipientShowTheirAvatars() = runTest {
        val w = world(this)
        val points = transfer(w, AppScreen.Transfer("ecency_point_transfer", "POINT", "points"))
        assertEquals(emptyList(), points.current.recipientAvatars)
        points.setRecipient("spike-bob, spike-carol, x!")
        // valid account names only, in the order typed
        assertEquals(listOf("spike-bob", "spike-carol"), points.current.recipientAvatars)
        // the same name twice is one avatar, and at most five
        points.setRecipient("spike-bob, spike-bob, spike-a1, spike-a2, spike-a3, spike-a4, spike-a5")
        assertEquals(listOf("spike-bob", "spike-a1", "spike-a2", "spike-a3", "spike-a4"), points.current.recipientAvatars)
        // a numeric size the image service reads (#3599)
        // a numeric size the image service reads (#3599): 128 px, enough for the row's 40 pt at 3x
        assertEquals("${w.env.proxyBase}/u/spike-bob/avatar/small", points.avatarUrl("spike-bob"))
        assertTrue(points.avatarUrl(w.user).startsWith("https://"), "the sender's avatar too")
        // a screen that sends to one account shows one avatar
        val savings = transfer(w, AppScreen.Transfer("transfer_to_savings", "HIVE", "hive"))
        savings.setRecipient("spike-bob spike-carol")
        assertEquals(listOf("spike-bob"), savings.current.recipientAvatars)
        // no recipient field, no recipient avatars
        val convert = transfer(w, AppScreen.Transfer("convert", "HBD", "hive"))
        assertTrue(convert.current.recipientLocked)
        assertEquals(emptyList(), convert.current.recipientAvatars)
    }

    /**
     * An exchange's deposit memo, once a transfer with it went through, is offered (never filled in by itself) the next
     * time this account sends to the same exchange; per account, on the device, gone when the account leaves.
     */
    @Test
    fun anExchangesMemoIsOfferedAfterASuccessfulTransfer() = runTest {
        val w = world(this)
        suspend fun send(to: String, memo: String) {
            val m = transfer(w, AppScreen.Transfer("transfer", "HIVE", "hive"))
            m.setRecipient(to)
            m.setAmount("1")
            testScheduler.advanceUntilIdle()
            m.setMemo(memo)
            m.next()
            m.confirm()
            testScheduler.advanceUntilIdle()
        }
        suspend fun form(to: String) = transfer(w, AppScreen.Transfer("transfer", "HIVE", "hive")).also {
            it.setRecipient(to)
            testScheduler.advanceUntilIdle()
        }
        // nothing saved yet
        assertNull(form("bittrex").current.savedExchangeMemo)
        send("bittrex", " 104857 ")
        val next = form("bittrex")
        assertEquals("104857", next.current.savedExchangeMemo, "offered, trimmed")
        assertEquals("", next.current.memo, "never filled in by itself")
        next.useSavedMemo()
        assertEquals("104857", next.current.memo)
        assertNull(next.current.savedExchangeMemo, "not offered once it is the memo")
        // another exchange, and an ordinary account, are not offered it
        assertNull(form("blocktrades").current.savedExchangeMemo)
        assertNull(form("spike-bob").current.savedExchangeMemo)
        // a later transfer with another memo replaces it
        send("bittrex", "222333")
        assertEquals("222333", form("bittrex").current.savedExchangeMemo)
        // a memo the secret guard refused is never kept (it is never sent either)
        val wif = com.ecency.core.hive.PrivateKey.fromSeed("ecency-native-exchange-memo").toWif()
        send("bittrex", wif)
        assertEquals("222333", form("bittrex").current.savedExchangeMemo)
        // a `#` memo (meant to be encrypted) is never kept as plain text
        send("bittrex", "#secret note")
        assertEquals("222333", form("bittrex").current.savedExchangeMemo)
        // several recipients: neither offered nor kept (the memo would go to all of them)
        send("bittrex, spike-bob", "999")
        assertNull(form("bittrex, spike-bob").current.savedExchangeMemo)
        assertEquals("222333", form("bittrex").current.savedExchangeMemo)
        // a savings deposit is no exchange deposit: not offered there
        val savings = transfer(w, AppScreen.Transfer("transfer_to_savings", "HIVE", "hive"))
        savings.setRecipient("bittrex")
        testScheduler.advanceUntilIdle()
        assertNull(savings.current.savedExchangeMemo)
        // a non-exchange transfer keeps nothing
        send("spike-bob", "hello")
        assertFalse("hello" in w.env.prefs.getString(ExchangeMemos.PREFS_KEY).orEmpty())
        // the account leaves: its memos go with it
        w.env.accountsLeft(listOf(w.user), forget = true) {}
        assertNull(w.env.exchangeMemos.get(w.user, "bittrex"))
    }

    /** #3648 review: a transfer that succeeds after its screen closed still keeps its exchange memo. */
    @Test
    fun anExchangeMemoIsKeptWhenTheSendSucceedsAfterTheScreenClosed() = runTest {
        val w = world(this)
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val answer = w.broadcastAnswer
        w.broadcastAnswer = { gate.await(); answer(it) }
        val m = transfer(w, AppScreen.Transfer("transfer", "HIVE", "hive"))
        m.setRecipient("bittrex")
        m.setAmount("1")
        testScheduler.advanceUntilIdle()
        m.setMemo("104857")
        m.next()
        m.confirm()
        testScheduler.runCurrent()
        // the user leaves the screen while the broadcast is on its way
        m.close()
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertEquals("104857", w.env.exchangeMemos.get(w.user, "bittrex"))
    }

    /** #3648 review: a retryable failure the screen gave up on (released) leaves no success hook holding the memo. */
    @Test
    fun aReleasedFailedExchangeSendDropsItsMemoHook() = runTest {
        val w = world(this)
        w.broadcastAnswer = { throw IllegalStateException("Failed to connect to ${it.node} (Connection refused)") }
        val m = transfer(w, AppScreen.Transfer("transfer", "HIVE", "hive"))
        m.setRecipient("bittrex")
        m.setAmount("1")
        testScheduler.advanceUntilIdle()
        m.setMemo("104857")
        m.next()
        m.confirm()
        testScheduler.advanceUntilIdle()
        assertTrue(assertIs<SendPhase.Failed>(m.current.phase).retryable)
        assertEquals(0, w.env.walletSends.successHookCount, "the send is gone, so is its hook")
        assertNull(w.env.exchangeMemos.get(w.user, "bittrex"))
    }

    /** The other accounts' chain records too (each with its memo key), so a `#` memo can be encrypted for them. */
    private fun withRecipients(w: WalletWorld) {
        val own = w.rpc["condenser_api.get_accounts"]!!
        w.rpc["condenser_api.get_accounts"] = { r ->
            val names = r.params.jsonArray[0].jsonArray.map { it.jsonPrimitive.content }
            val mine = own(r)!!.trim().removePrefix("[").removeSuffix("]").trim()
            val others = names.filter { it != w.user && it in WalletWorld.KNOWN }.map { AppTestKeys.accountJson(it) }
            "[" + (listOfNotNull(mine.ifEmpty { null }) + others).joinToString(",") + "]"
        }
    }

    private fun memos(w: WalletWorld) = w.broadcastOps().map { (it[1] as JsonObject)["memo"]!!.jsonPrimitive.content }

    /** #3633: a `#` memo goes on chain encrypted for each recipient's memo key; the sender reads it back too. */
    @Test
    fun aHashMemoIsEncryptedForEachRecipient() = runTest {
        val w = world(this)
        withRecipients(w)
        val m = transfer(w, AppScreen.Transfer("transfer", "HIVE", "hive"))
        m.setRecipient("spike-bob, spike-carol")
        m.setAmount("1")
        testScheduler.advanceUntilIdle()
        m.setMemo("#rent for May")
        assertEquals(MemoEncryption.ENCRYPTS, m.current.memoEncryption)
        m.next()
        testScheduler.advanceUntilIdle()
        assertIs<TransferPrompt.Confirm>(m.current.prompt)
        m.confirm()
        testScheduler.advanceUntilIdle()
        val sent = memos(w)
        assertEquals(2, sent.size)
        assertTrue(sent.none { it.contains("rent") }, "never on chain as text")
        assertEquals("#rent for May", Memo.decode(AppTestKeys.key("spike-bob", KeyRole.MEMO), sent[0]))
        assertEquals("#rent for May", Memo.decode(AppTestKeys.key("spike-carol", KeyRole.MEMO), sent[1]))
        // no memo key stored: the posting key encrypts, and reads its own memo back
        assertEquals("#rent for May", Memo.decode(AppTestKeys.key(w.user, KeyRole.POSTING), sent[0]))
    }

    /** #3648 review: a form edited while the memo is being encrypted does not confirm the old values. */
    @Test
    fun anEditWhileTheMemoIsEncryptedDropsTheOldConfirmation() = runTest {
        val w = world(this)
        withRecipients(w)
        val m = transfer(w, AppScreen.Transfer("transfer", "HIVE", "hive"))
        m.setRecipient("spike-bob")
        m.setAmount("1")
        testScheduler.advanceUntilIdle()
        m.setMemo("#rent")
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        w.gates["condenser_api.get_accounts"] = gate
        m.next()
        testScheduler.runCurrent()
        assertTrue(m.current.encryptingMemo)
        m.setAmount("2")
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertFalse(m.current.encryptingMemo)
        assertNull(m.current.prompt, "no confirmation for the old amount")
        m.confirm()
        testScheduler.advanceUntilIdle()
        assertTrue(w.app.broadcasts().isEmpty())
    }

    /** Review: an account switch while the memo is encrypted closes the screen; no confirmation opens for the old account. */
    @Test
    fun anAccountSwitchWhileTheMemoIsEncryptedOffersNoConfirmation() = runTest {
        val w = world(this)
        withRecipients(w)
        val m = transfer(w, AppScreen.Transfer("transfer", "HIVE", "hive"))
        m.setRecipient("spike-bob")
        m.setAmount("1")
        testScheduler.advanceUntilIdle()
        m.setMemo("#rent")
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        w.gates["condenser_api.get_accounts"] = gate
        m.next()
        testScheduler.runCurrent()
        assertTrue(m.current.encryptingMemo)
        w.env.emit(AppEvent.SessionChanged("spike-other"))
        testScheduler.runCurrent()
        assertTrue(m.current.closed)
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertFalse(m.current.encryptingMemo)
        assertNull(m.current.prompt, "no confirmation for the previous account")
        m.confirm()
        testScheduler.advanceUntilIdle()
        assertTrue(w.app.broadcasts().isEmpty())
    }

    /** #3648 review: a memo that is already cipher text (an existing schedule's, a pasted one) goes as it is, not encrypted twice. */
    @Test
    fun aMemoThatIsAlreadyEncryptedGoesAsItIs() = runTest {
        val w = world(this)
        withRecipients(w)
        val cipher = Memo.encode(AppTestKeys.key(w.user, KeyRole.POSTING), AppTestKeys.key("spike-bob", KeyRole.MEMO).publicKey(), "#old note")
        val m = transfer(w, AppScreen.Transfer("transfer", "HIVE", "hive"))
        m.setRecipient("spike-bob")
        m.setAmount("1")
        testScheduler.advanceUntilIdle()
        m.setMemo(cipher)
        assertEquals(MemoEncryption.NONE, m.current.memoEncryption)
        m.next()
        m.confirm()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(cipher), memos(w))
    }

    /** #3648 review: an exchange cannot read an encrypted deposit memo, so a `#` memo to one is refused. */
    @Test
    fun aHashMemoToAnExchangeIsRefused() = runTest {
        val w = world(this)
        val m = transfer(w, AppScreen.Transfer("transfer", "HIVE", "hive"))
        m.setRecipient("bittrex")
        m.setAmount("1")
        testScheduler.advanceUntilIdle()
        m.setMemo("#104857")
        assertEquals(MemoEncryption.EXCHANGE, m.current.memoEncryption)
        assertFalse(m.current.nextEnabled)
        // cipher text already encrypted is refused too: the exchange could not read the deposit memo either
        m.setMemo(com.ecency.core.hive.MEMO_VECTORS.first().encoded)
        assertEquals(MemoEncryption.EXCHANGE, m.current.memoEncryption)
        assertFalse(m.current.nextEnabled)
        // its note asks for the exchange's deposit memo: dropping the `#` would send the cipher text as a public memo
        assertEquals(com.ecency.core.l10n.L.native.transfer.memoEncryptedExchange(exchange = "bittrex"), TransferCopy.memoExchange("bittrex", m.current.memo))
        assertEquals(TransferCopy.memoEncryptExchange("bittrex"), TransferCopy.memoExchange("bittrex", "#104857"))
        m.setMemo("104857")
        assertEquals(MemoEncryption.NONE, m.current.memoEncryption)
        assertTrue(m.current.nextEnabled)
    }

    @Test
    fun theMemoKeyEncryptsWhenItIsOnTheDevice() = runTest {
        val w = world(this)
        withRecipients(w)
        KeyVault(w.app.store).run { save(account(w.user)!!.copy(memoKey = AppTestKeys.wif(w.user, KeyRole.MEMO))) }
        val m = transfer(w, AppScreen.Transfer("transfer_to_savings", "HBD", "hive"))
        m.setRecipient("spike-bob")
        m.setAmount("1")
        testScheduler.advanceUntilIdle()
        m.setMemo("#savings note")
        m.next()
        testScheduler.advanceUntilIdle()
        m.confirm()
        testScheduler.advanceUntilIdle()
        val memo = memos(w).single()
        assertEquals("#savings note", Memo.decode(AppTestKeys.key(w.user, KeyRole.MEMO), memo))
        assertEquals("#savings note", Memo.decode(AppTestKeys.key("spike-bob", KeyRole.MEMO), memo))
    }

    @Test
    fun aHashMemoIsRefusedWhereItCannotBeEncrypted() = runTest {
        // Points (no Hive memo key on that ledger)
        val w = world(this)
        val points = transfer(w, AppScreen.Transfer("ecency_point_transfer", "POINT", "points"))
        points.setRecipient("spike-bob")
        points.setAmount("1")
        testScheduler.advanceUntilIdle()
        points.setMemo("#secret")
        assertEquals(MemoEncryption.UNSUPPORTED, points.current.memoEncryption)
        assertFalse(points.current.nextEnabled)
        points.setMemo("public")
        assertEquals(MemoEncryption.NONE, points.current.memoEncryption)
        // an account without a key on the device (HiveSigner)
        val w2 = world(this)
        KeyVault(w2.app.store).run { save(VaultAccount(w2.user, AuthType.HIVE_SIGNER, accessToken = "access-${w2.user}")) }
        val m = transfer(w2, AppScreen.Transfer("transfer", "HIVE", "hive"))
        m.setRecipient("spike-bob")
        m.setAmount("1")
        testScheduler.advanceUntilIdle()
        m.setMemo("#secret")
        assertEquals(MemoEncryption.NO_KEY, m.current.memoEncryption)
        assertFalse(m.current.nextEnabled)
        m.next()
        assertTrue(w2.app.broadcasts().isEmpty())
    }

    @Test
    fun aRecipientWhoseMemoKeyCannotBeReadSendsNothing() = runTest {
        val w = world(this)
        // the default fixture knows only the sender's account
        val m = transfer(w, AppScreen.Transfer("transfer", "HIVE", "hive"))
        m.setRecipient("spike-bob")
        m.setAmount("1")
        testScheduler.advanceUntilIdle()
        m.setMemo("#secret")
        m.next()
        testScheduler.advanceUntilIdle()
        assertIs<TransferPrompt.Alert>(m.current.prompt)
        assertTrue(w.app.broadcasts().isEmpty(), "never sent as plain text")
    }

    /** #3633: a memo is public on chain; a private key or a master password in it blocks the send with a warning. */
    @Test
    fun aPrivateKeyOrMasterPasswordInAMemoBlocksTheSend() = runTest {
        val w = world(this)
        val m = transfer(w, AppScreen.Transfer("transfer", "HIVE", "hive"))
        m.setRecipient("spike-bob")
        m.setAmount("1")
        testScheduler.advanceUntilIdle()
        assertTrue(m.current.nextEnabled)
        val wif = com.ecency.core.hive.PrivateKey.fromSeed("ecency-native-memo-guard").toWif()
        // glued to other base58 text too (review): a key pasted against a word still counts
        for (memo in listOf(wif, "verify me $wif please", "P5" + "K".repeat(50), "key:$wif.", "verify$wif", "${wif}ok", "abc${wif}xyz", "my password: P5" + "K".repeat(50), "pwP5" + "K".repeat(50),
            // split by copy noise (#3648 review): still readable on chain
            wif.take(20) + " " + wif.drop(20), wif.take(10) + "\u200B" + wif.drop(10), wif.take(25) + "\n" + wif.drop(25),
            // a password with invisible characters slipped in
            "P5" + "K".repeat(20) + "\u200B" + "K".repeat(30))) {
            m.setMemo(memo)
            assertTrue(m.current.memoHasSecret, memo)
            assertFalse(m.current.nextEnabled, memo)
        }
        // public keys, ordinary text and a WIF-shaped string that fails its checksum go through
        val pub = com.ecency.core.hive.PrivateKey.fromWif(wif).publicKey().toString()
        val broken = wif.dropLast(1) + (if (wif.last() == 'a') 'b' else 'a')
        // nor a long run with P5 inside, as an encrypted memo can be
        val encrypted = "#" + "Ab3".repeat(30) + "P5" + "K".repeat(50) + "Ab3".repeat(30)
        for (memo in listOf("thanks for the coffee", pub, broken, "P5 is my favourite car", "", encrypted)) {
            m.setMemo(memo)
            assertFalse(m.current.memoHasSecret, memo)
            assertTrue(m.current.nextEnabled, memo)
        }
        m.setMemo(wif)
        m.next()
        assertTrue(w.app.broadcasts().isEmpty(), "nothing is signed")
    }

    @Test
    fun anExchangeNeedsAMemoAndABadActorIsWarnedAbout() = runTest {
        val w = world(this)
        val m = transfer(w, AppScreen.Transfer("transfer", "HIVE", "hive"))
        m.setRecipient("bittrex")
        m.setAmount("1")
        testScheduler.advanceUntilIdle()
        assertTrue(m.current.recipientValid)
        assertTrue(m.current.exchangeMemoRequired)
        assertFalse(m.current.nextEnabled)
        m.setMemo("123456")
        assertTrue(m.current.nextEnabled)
        m.setRecipient("spike-scam")
        testScheduler.advanceUntilIdle()
        assertTrue(m.current.badActor)
        assertTrue(m.current.nextEnabled) // a warning, not a block (RN)
    }

    @Test
    fun anUnknownRecipientBlocksNextAndALateLookupIsIgnored() = runTest {
        val w = world(this)
        val m = transfer(w, AppScreen.Transfer("transfer", "HIVE", "hive"))
        m.setRecipient("spike-bo")
        m.setAmount("1")
        testScheduler.advanceUntilIdle()
        assertFalse(m.current.recipientValid)
        assertEquals(listOf("spike-bob", "spike-bobby"), m.current.suggestions)
        m.pickSuggestion("spike-voter")
        assertIs<TransferPrompt.Alert>(m.current.prompt) // yourself: refused
        m.dismissPrompt()
        m.pickSuggestion("spike-bob")
        testScheduler.advanceUntilIdle()
        assertTrue(m.current.nextEnabled)
    }

    @Test
    fun everyHiveTransferTypeBuildsTheSdkOperation() = runTest {
        suspend fun sent(screen: AppScreen.Transfer, setup: TransferModel.() -> Unit): String {
            val w = world(this)
            val m = transfer(w, screen)
            m.setup()
            testScheduler.advanceUntilIdle()
            m.next()
            m.confirm()
            testScheduler.advanceUntilIdle()
            return w.broadcastOpsJson().single()
        }
        assertEquals(
            """["transfer_to_savings",{"from":"spike-voter","to":"spike-voter","amount":"2.000 HBD","memo":""}]""",
            sent(AppScreen.Transfer("transfer_to_savings", "HBD", "hive")) { setAmount("2") },
        )
        val fromSavings = sent(AppScreen.Transfer("transfer_from_savings", "HBD", "hive")) { setAmount("20") }
        // RN request id: Date.now() >>> 0
        assertTrue(fromSavings.contains(""""request_id":${TestApp.NOW and 0xFFFFFFFFL}"""), fromSavings)
        assertEquals(
            """["transfer_to_vesting",{"from":"spike-voter","to":"spike-voter","amount":"12.345 HIVE"}]""",
            sent(AppScreen.Transfer("transfer_to_vesting", "HIVE", "hive")) { max() },
        )
        assertEquals(
            """["convert",{"owner":"spike-voter","amount":"5.000 HBD","requestid":${TestApp.NOW and 0xFFFFFFFFL}}]""",
            sent(AppScreen.Transfer("convert", "HBD", "hive")) { max() },
        )
    }

    @Test
    fun aRecurrentTransferNeedsTwoExecutionsAndPrefillsAnExistingSchedule() = runTest {
        val w = world(this)
        w.rpc["condenser_api.find_recurrent_transfers"] = { """[{"id":4,"trigger_date":"2026-10-07T00:00:00","from":"spike-voter","to":"spike-bob","amount":"1.500 HIVE","memo":"rent","recurrence":168,"remaining_executions":5}]""" }
        val m = transfer(w, AppScreen.Transfer("transfer", "HIVE", "hive"))
        m.setRecurrence(Recurrence.DAILY.hours)
        m.setRecipient("spike-bob")
        testScheduler.advanceUntilIdle()
        assertEquals("rent", m.current.memo)
        assertEquals("1.500", m.current.amount)
        assertEquals(168, m.current.recurrenceHours)
        assertEquals("5", m.current.executions)
        assertEquals("2026-10-07T00:00:00", m.current.existingScheduleDate)
        m.setExecutions("1")
        assertFalse(m.current.nextEnabled)
        m.setExecutions("12")
        m.next()
        m.confirm()
        testScheduler.advanceUntilIdle()
        assertEquals(
            """["recurrent_transfer",{"from":"spike-voter","to":"spike-bob","amount":"1.500 HIVE","memo":"rent","recurrence":168,"executions":12,"extensions":[]}]""",
            w.broadcastOpsJson().single(),
        )
    }

    @Test
    fun aPointsAnswerWithoutABalanceFailsInsteadOfShowingZero() = runTest {
        val w = world(this)
        // an API shape change (or an error body with a 2xx) is not an empty wallet
        w.http["/private-api/points"] = { HttpResult(200, """{"message":"maintenance"}""") }
        val p = transfer(w, AppScreen.Transfer("ecency_point_transfer", "POINT", "points"))
        assertTrue(p.current.balanceFailed, "balance ${p.current.balance}")
    }

    @Test
    fun pointsAndEngineTransfersUseTheirCustomJsonAndTheTokensPrecision() = runTest {
        val w = world(this)
        w.http["/private-api/points"] = { HttpResult(200, """{"points":"1,500.500","unclaimed_points":"0.750"}""") }
        val p = transfer(w, AppScreen.Transfer("ecency_point_transfer", "POINT", "points"))
        assertEquals("1500.500", p.current.balance)
        p.setRecipient("spike-bob")
        p.setAmount("10")
        testScheduler.advanceUntilIdle()
        p.next(); p.confirm()
        testScheduler.advanceUntilIdle()
        val pointOp = w.broadcastOps().single()[1].jsonObject
        assertEquals("ecency_point_transfer", pointOp["id"]!!.jsonPrimitive.content)
        assertEquals("""{"sender":"spike-voter","receiver":"spike-bob","amount":"10.000 POINT","memo":""}""", pointOp["json"]!!.jsonPrimitive.content)

        val w2 = world(this)
        w2.http["/private-api/engine-api"] = { req ->
            if (req.body!!.contains("\"balances\"")) HttpResult(200, """{"result":[{"account":"spike-voter","symbol":"LEO","balance":"3.50000000","stake":"7.250"}]}""")
            else HttpResult(200, """{"result":[{"symbol":"LEO","name":"Leo","precision":3,"stakingEnabled":true,"delegationEnabled":true}]}""")
        }
        val e = transfer(w2, AppScreen.Transfer("transfer", "LEO", "engine"))
        assertEquals(TransferKind.ENGINE_TRANSFER, e.kind)
        assertEquals("3.5", e.current.balance)
        assertEquals(3, e.current.tokenPrecision)
        e.setRecipient("spike-bob")
        e.setAmount("1.23456") // capped at the token's 3 decimals
        assertEquals("1.234", e.current.amount)
        e.setAmount("1.200")
        testScheduler.advanceUntilIdle()
        e.next(); e.confirm()
        testScheduler.advanceUntilIdle()
        assertEquals(
            """{"contractName":"tokens","contractAction":"transfer","contractPayload":{"symbol":"LEO","to":"spike-bob","quantity":"1.2","memo":""}}""",
            w2.broadcastOps().single()[1].jsonObject["json"]!!.jsonPrimitive.content,
        )
        val stake = transfer(world(this).also { it.http.putAll(w2.http) }, AppScreen.Transfer("unstake", "LEO", "engine"))
        assertTrue(stake.current.recipientLocked)
        assertEquals("7.25", stake.current.balance) // unstake spends the staked balance
    }

    @Test
    fun anUndecidedTransferShowsCheckingNeverSignsAgainAndIsJournaled() = runTest {
        val w = world(this)
        // every node times out: the transaction may have landed
        w.broadcastAnswer = { kotlinx.coroutines.awaitCancellation() }
        val m = transfer(w, AppScreen.Transfer("transfer", "HIVE", "hive"))
        m.setRecipient("spike-bob")
        m.setAmount("1")
        testScheduler.advanceUntilIdle()
        m.next(); m.confirm()
        // three nodes, 15 s each, inside the failover window: then the send is uncertain
        testScheduler.advanceTimeBy(60_000)
        testScheduler.runCurrent()
        assertIs<SendPhase.Checking>(m.current.phase)
        val journal = w.env.sendJournal.current.entries.single()
        assertEquals("spike-voter", journal.account)
        assertNull(journal.outcome)
        // the journal holds nothing secret and no operation body
        val stored = w.app.store.getString(SendJournal.ENTRY)!!
        assertFalse(stored.contains("spike-bob") || stored.contains("1.000") || stored.contains("HIVE"), stored)
        // until the failover window closes the same signed transaction is re-sent; then the chain is asked
        testScheduler.advanceTimeBy(120_000)
        testScheduler.runCurrent()
        assertIs<SendPhase.Checking>(m.current.phase)
        val txIds = w.app.broadcasts().map { (it.params.jsonArray[0] as JsonObject).let { tx -> tx["signatures"].toString() } }.toSet()
        assertEquals(1, txIds.size, "one signed transaction only")
        // the chain says it is in: done, and the journal entry is gone
        w.statusAnswer = { "\"within_irreversible_block\"" }
        testScheduler.advanceTimeBy(WalletSends.RECHECK_MILLIS + 1)
        testScheduler.runCurrent()
        testScheduler.advanceUntilIdle()
        assertIs<SendPhase.Done>(m.current.phase)
        assertTrue(w.env.sendJournal.current.entries.isEmpty())
    }

    @Test
    fun theJournalResolvesWhatAnEarlierRunLeftWithTheChainsAnswer() = runTest {
        val w = world(this)
        val tx = "ab".repeat(20)
        w.app.store.putString(
            SendJournal.ENTRY,
            """[{"account":"spike-voter","actionId":"a1","txId":"$tx","expiration":"2026-10-06T11:00:00","operation":"transfer"},
               {"account":"spike-voter","actionId":"a2","txId":"${"cd".repeat(20)}","expiration":"2026-10-06T11:00:00","operation":"transfer_to_vesting"},
               {"account":"spike-voter","actionId":"a3","txId":"${"ef".repeat(20)}","expiration":"2026-10-06T11:45:00","operation":"convert"},
               {"account":"spike-voter","actionId":"a4","txId":"${"12".repeat(20)}","expiration":"2026-10-06T11:48:00","operation":"transfer"},
               {"account":"spike-voter","actionId":"bad","txId":"nothex","expiration":"2026-10-06T11:00:00","operation":"x"}]""",
        )
        w.statusAnswer = { r ->
            when (r.params.jsonObject["transaction_id"]!!.jsonPrimitive.content) {
                tx -> "\"within_irreversible_block\""
                "cd".repeat(20) -> "\"expired_irreversible\""
                // a reversible expiry can still change: never final
                "12".repeat(20) -> "\"expired_reversible\""
                else -> "\"expired_reversible\""
            }
        }
        // the chain's clock lags the device's: only the chain's decides (11:50 is not past 11:45 + 10 min)
        w.chainTime = "2026-10-06T11:50:00"
        w.env.sendJournal.start()
        testScheduler.advanceTimeBy(1)
        testScheduler.runCurrent()
        val byId = w.env.sendJournal.current.entries.associateBy { it.actionId }
        assertEquals(setOf("a1", "a2", "a3", "a4"), byId.keys) // the malformed row is dropped
        assertNull(byId["a4"]!!.outcome)
        assertEquals(JournalOutcome.WENT_THROUGH, byId["a1"]!!.outcome)
        assertEquals("Your transfer from @spike-voter went through.", byId["a1"]!!.message)
        assertEquals(JournalOutcome.NOT_SENT, byId["a2"]!!.outcome)
        // not expired 10 minutes by the chain's clock yet: still checking
        assertNull(byId["a3"]!!.outcome)
        w.chainTime = "2026-10-06T12:09:00"
        testScheduler.advanceTimeBy(WalletSends.lookupDelay(0) + 1)
        testScheduler.runCurrent()
        assertEquals(JournalOutcome.UNCONFIRMED, w.env.sendJournal.current.entries.first { it.actionId == "a3" }.outcome)
        // dismissing a notice removes it from the device
        w.env.sendJournal.dismiss(w.env.sendJournal.current.entries.first { it.actionId == "a1" })
        testScheduler.advanceUntilIdle()
        assertFalse(w.app.store.getString(SendJournal.ENTRY)!!.contains(tx))
    }

    @Test
    fun aLogoutTakesTheAccountsJournalWithIt() = runTest {
        val w = world(this)
        w.app.store.putString(SendJournal.ENTRY, """[{"account":"spike-voter","actionId":"a1","txId":"${"ab".repeat(20)}","expiration":"2026-10-06T11:00:00","operation":"transfer"}]""")
        w.env.sendJournal.start()
        testScheduler.advanceTimeBy(1)
        w.env.session.logout(w.user)
        testScheduler.advanceUntilIdle()
        assertNull(w.app.store.getString(SendJournal.ENTRY))
        assertTrue(w.env.sendJournal.current.entries.isEmpty())
    }

    @Test
    fun aRefusedTransferClosesWithRnsMessageAndANetworkFailureBeforeAnyNodeCanBeRetried() = runTest {
        val w = world(this)
        w.broadcastAnswer = { FakeTransport.error(it, -32000, "Account spike-voter does not have sufficient funds for balance adjustment") }
        val m = transfer(w, AppScreen.Transfer("transfer", "HIVE", "hive"))
        m.setRecipient("spike-bob"); m.setAmount("1")
        testScheduler.advanceUntilIdle()
        m.next(); m.confirm()
        testScheduler.advanceUntilIdle()
        assertIs<SendPhase.Failed>(m.current.phase)
        assertTrue(m.current.closed)
        assertTrue(w.env.ui.current.toast!!.text.startsWith("Transfer failed: "))
        assertTrue(w.env.sendJournal.current.entries.isEmpty())
    }

    @Test
    fun aGatewayErrorAfterTheNodeTookATransferIsCheckedNotSentTwice() = runTest {
        for (status in listOf(502, 504)) {
            val w = world(this)
            // hived took it, the proxy in front answered with a gateway error
            w.broadcastAnswer = { HttpResult(status, "<html>$status Gateway</html>") }
            val m = transfer(w, AppScreen.Transfer("transfer", "HIVE", "hive"))
            m.setRecipient("spike-bob"); m.setAmount("1")
            testScheduler.advanceUntilIdle()
            m.next(); m.confirm()
            testScheduler.runCurrent()
            assertIs<SendPhase.Checking>(m.current.phase, "HTTP $status: never a plain Retry")
            assertEquals(1, w.env.sendJournal.current.entries.size, "HTTP $status: journaled")
            // the same signed transaction goes again; the chain already has it
            w.broadcastAnswer = { FakeTransport.error(it, -32003, "Duplicate transaction check failed") }
            testScheduler.advanceTimeBy(WalletSends.RECHECK_MILLIS + 1)
            testScheduler.runCurrent()
            testScheduler.advanceUntilIdle()
            assertIs<SendPhase.Done>(m.current.phase, "HTTP $status")
            val signed = w.app.broadcasts().map { (it.params.jsonArray[0] as JsonObject)["signatures"].toString() }.toSet()
            assertEquals(1, signed.size, "HTTP $status: one signed transaction only")
            assertTrue(w.env.sendJournal.current.entries.isEmpty(), "HTTP $status")
        }
    }

    @Test
    fun aSendThatNeverReachedANodeFailsAsRetryableWithoutCheckingOrJournal() = runTest {
        val w = world(this)
        w.broadcastAnswer = { throw IllegalStateException("Failed to connect to ${it.node} (Connection refused)") }
        val m = transfer(w, AppScreen.Transfer("transfer", "HIVE", "hive"))
        m.setRecipient("spike-bob"); m.setAmount("1")
        testScheduler.advanceUntilIdle()
        m.next(); m.confirm()
        testScheduler.advanceUntilIdle()
        val failed = assertIs<SendPhase.Failed>(m.current.phase)
        assertTrue(failed.retryable)
        assertTrue(w.env.sendJournal.current.entries.isEmpty())
    }

    @Test
    fun transferKindsFollowRnsTypeNormalization() {
        assertEquals(TransferKind.TRANSFER, TransferKind.of("transfer_token", AssetLayer.HIVE, "HIVE"))
        assertEquals(TransferKind.FROM_SAVINGS, TransferKind.of("withdraw_hbd", AssetLayer.HIVE, "HBD"))
        assertEquals(TransferKind.POINTS, TransferKind.of("ecency_point_transfer", AssetLayer.POINTS, "POINT"))
        assertEquals(TransferKind.ENGINE_UNDELEGATE, TransferKind.of("undelegate", AssetLayer.ENGINE, "LEO"))
        assertNull(TransferKind.of("delegate_vesting_shares", AssetLayer.HIVE, "HP"))
        assertEquals(TransferView.DELEGATE, TransferView.of(AppScreen.Transfer("delegate_vesting_shares", "HP", "hive")))
        assertEquals(TransferView.ROUTES, TransferView.of(AppScreen.Transfer("set_withdraw_vesting_route", "HP", "hive")))
        assertEquals(TransferView.RECEIVE, TransferView.of(AppScreen.Transfer("receive", "BNB", "chain", "0xabc")))
    }

    @Test
    fun scannedRecipientsFollowRnsParser() {
        assertEquals("spike-bob", TransferRecipientParser.extract("@Spike-Bob"))
        assertEquals("spike-bob", TransferRecipientParser.extract("https://ecency.com/@spike-bob/wallet"))
        assertEquals("spike-bob", TransferRecipientParser.extract("https://x.example/send?to=spike-bob&amount=1"))
        assertEquals("", TransferRecipientParser.extract("not a name at all!"))
        val pay = com.ecency.core.auth.HiveUri.encodeOps(
            com.ecency.core.auth.HiveUri.ops("transfer" to kotlinx.serialization.json.buildJsonObject {
                put("from", kotlinx.serialization.json.JsonPrimitive("__signer")); put("to", kotlinx.serialization.json.JsonPrimitive("spike-carol"))
                put("amount", kotlinx.serialization.json.JsonPrimitive("1.000 HIVE")); put("memo", kotlinx.serialization.json.JsonPrimitive(""))
            }),
            com.ecency.core.auth.HiveUri.Params(),
        )
        assertEquals("spike-carol", TransferRecipientParser.extract(pay))
    }

    private companion object {
        const val HIVE_AUTH_KEY = "3f0c2e9a-1b7d-4c55-9e2a-6d8f0b1c2a3e"
    }
}
