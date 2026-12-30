package com.ecency.core.app

import com.ecency.core.api.BadActors
import com.ecency.core.api.FakeTransport
import com.ecency.core.api.rpc.HttpResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What could not be read is no "none" before a payment: its form says so and offers Retry, and so does the question. */
class WalletUnreadAnswersTest {
    private fun TestScope.settle() = testScheduler.advanceUntilIdle()

    // ---- withdraw accounts ----

    private val toCarol = """[{"id":1,"from_account":"spike-voter","to_account":"spike-carol","percent":2500,"auto_vest":false}]"""

    private fun TestScope.powerDown(w: WalletWorld, routesOnly: Boolean = false): PowerDownModel =
        w.env.powerDownModel(routesOnly).also { it.start(); settle() }

    private fun question(m: PowerDownModel): String {
        m.dismissPrompt()
        m.next()
        return assertIs<StakePrompt.ConfirmPowerDown>(m.current.prompt).summary
    }

    @Test
    fun aPowerDownSaysThatItsWithdrawAccountsCouldNotBeRead() = runTest {
        val w = WalletWorld(this)
        val m = powerDown(w)
        assertTrue(m.current.routesFailed, "no accounts is not what the chain said")
        m.setHp("130")
        assertEquals("Amount: 130.000 HP\n${StakeCopy.ROUTES_UNREAD}", question(m))
        w.rpc["condenser_api.get_withdraw_routes"] = { toCarol }
        m.retryRoutes()
        settle()
        assertFalse(m.current.routesFailed)
        assertEquals(listOf("spike-carol"), m.current.routes.map { it.toAccount })
    }

    @Test
    fun aPowerDownNamesTheAccountsItGoesTo() = runTest {
        val w = WalletWorld(this)
        w.rpc["condenser_api.get_withdraw_routes"] = { toCarol }
        val m = powerDown(w)
        m.setHp("130")
        assertEquals("Amount: 130.000 HP\n${StakeCopy.WITHDRAW_ACCOUNTS}: @spike-carol ${com.ecency.core.l10n.LocaleFormat.percent(25.0, 1, 1)}", question(m))
    }

    @Test
    fun aPowerDownWaitsForItsWithdrawAccounts() = runTest {
        val w = WalletWorld(this)
        val gate = CompletableDeferred<Unit>()
        w.rpc["condenser_api.get_withdraw_routes"] = { toCarol }
        w.gates["condenser_api.get_withdraw_routes"] = gate
        val m = w.env.powerDownModel(routesOnly = false)
        m.start()
        testScheduler.advanceTimeBy(1_000)
        m.setHp("130")
        assertFalse(m.current.nextEnabled)
        m.next()
        assertNull(m.current.prompt)
        gate.complete(Unit)
        settle()
        assertTrue(m.current.nextEnabled)
    }

    /** Signed after it, the power down goes to that account too: the question waits until the list has it. */
    @Test
    fun aPowerDownWaitsForAWithdrawAccountBeingAdded() = runTest {
        // the node that is asked is a block behind, or stays behind
        for ((behind, text) in listOf(1 to "${StakeCopy.WITHDRAW_ACCOUNTS}: @spike-carol ${com.ecency.core.l10n.LocaleFormat.percent(25.0, 1, 1)}", 99 to StakeCopy.ROUTES_UNREAD)) {
            val w = WalletWorld(this)
            w.rpc["condenser_api.get_withdraw_routes"] = { "[]" }
            val m = powerDown(w)
            m.setHp("130")
            assertTrue(m.current.nextEnabled)
            val sent = CompletableDeferred<Unit>()
            w.gates["condenser_api.broadcast_transaction"] = sent
            m.addRoute("spike-carol", 25, false)
            testScheduler.advanceTimeBy(1_000)
            val enabled = m.current.nextEnabled
            m.next()
            val asked = m.current.prompt
            var reads = 0
            w.rpc["condenser_api.get_withdraw_routes"] = { if (++reads <= behind) "[]" else toCarol }
            sent.complete(Unit)
            settle()
            assertFalse(enabled, "while it is sent")
            assertNull(asked)
            assertEquals("Amount: 130.000 HP\n$text", question(m))
            // Retry takes what the chain says now
            reads = 100
            m.retryRoutes()
            settle()
            assertEquals(listOf("spike-carol"), m.current.routes.map { it.toAccount })
            assertFalse(m.current.routesFailed)
        }
    }

    /** The app could not tell whether the account was added, or it was refused: the chain's list says it. */
    @Test
    fun aPowerDownNamesTheAccountsAlsoAfterAnAddingThatDidNotEndWell() = runTest {
        for (refused in listOf(false, true)) {
            val w = WalletWorld(this)
            val start = testScheduler.currentTime
            w.app.clock = { TestApp.NOW + testScheduler.currentTime - start }
            w.env.api.broadcaster.nowMillis = { w.app.clock() }
            w.chainClock = { w.app.clock() }
            w.statusAnswer = { "\"unknown\"" }
            var routes = "[]"
            w.rpc["condenser_api.get_withdraw_routes"] = { routes }
            w.broadcastAnswer = {
                routes = toCarol
                if (refused) FakeTransport.error(it, -32003, "Assert Exception:Account already has the maximum number of routes.") else throw IllegalStateException("connection reset by peer")
            }
            val m = powerDown(w)
            m.setHp("130")
            m.addRoute("spike-carol", 25, false)
            settle()
            assertIs<StakePrompt.Alert>(m.current.prompt)
            assertFalse(m.current.routeBusy)
            assertEquals("Amount: 130.000 HP\n${StakeCopy.WITHDRAW_ACCOUNTS}: @spike-carol ${com.ecency.core.l10n.LocaleFormat.percent(25.0, 1, 1)}", question(m), "refused $refused")
        }
    }

    /** One that is there already would be changed instead of added. */
    @Test
    fun noWithdrawAccountIsAddedBeforeTheOthersWereRead() = runTest {
        val w = WalletWorld(this)
        val m = powerDown(w, routesOnly = true)
        m.addRoute("spike-carol", 10, false)
        settle()
        assertEquals(emptyList(), w.broadcastOpsJson())
        w.rpc["condenser_api.get_withdraw_routes"] = { "[]" }
        m.retryRoutes()
        settle()
        m.addRoute("spike-carol", 10, false)
        settle()
        assertEquals(1, w.broadcastOps().size)
    }

    // ---- scheduled transfers ----

    private val hbdToBob = """[{"id":6,"trigger_date":"2026-10-07T00:00:00","from":"spike-voter","to":"spike-bob","amount":"1.500 HBD","memo":"","recurrence":168,"consecutive_failures":0,"remaining_executions":5,"pair_id":0}]"""

    private fun TestScope.transfer(w: WalletWorld, to: String = "spike-bob"): TransferModel {
        w.env.wallet.start()
        val m = w.env.transferModel(AppScreen.Transfer("transfer", "HIVE", "hive"))!!
        m.start()
        settle()
        m.setRecipient(to)
        m.setAmount("2")
        settle()
        return m
    }

    private fun question(m: TransferModel): String {
        m.dismissPrompt()
        m.next()
        return assertIs<TransferPrompt.Confirm>(m.current.prompt).summary
    }

    @Test
    fun aScheduleSaysThatTheExistingOnesCouldNotBeRead() = runTest {
        val w = WalletWorld(this)
        val m = transfer(w)
        assertFalse(m.current.schedulesFailed, "a single transfer replaces none")
        m.setRecurrence(Recurrence.WEEKLY.hours)
        m.setExecutions("5")
        settle()
        assertTrue(m.current.schedulesFailed)
        val asked = "Amount: 2.000 HIVE\nTo: @spike-bob\nSchedule: 5 transfers, every week"
        assertEquals("$asked\n${TransferCopy.SCHEDULES_UNREAD}", question(m))
        m.dismissPrompt()
        w.rpc["condenser_api.find_recurrent_transfers"] = { hbdToBob }
        m.retrySchedules()
        settle()
        assertFalse(m.current.schedulesFailed)
        assertEquals("$asked\nReplaces: 1.500 HBD, 5 transfers, every week", question(m))
    }

    @Test
    fun aScheduleWaitsForTheExistingOnes() = runTest {
        val w = WalletWorld(this)
        val gate = CompletableDeferred<Unit>()
        w.rpc["condenser_api.find_recurrent_transfers"] = { hbdToBob }
        w.gates["condenser_api.find_recurrent_transfers"] = gate
        val m = transfer(w)
        assertTrue(m.current.nextEnabled, "a single transfer waits for none")
        m.setRecurrence(Recurrence.WEEKLY.hours)
        m.setExecutions("5")
        testScheduler.advanceTimeBy(1_000)
        assertFalse(m.current.nextEnabled)
        gate.complete(Unit)
        settle()
        assertTrue(m.current.nextEnabled)
    }

    // ---- open requests ----

    private val savings = """[{"id":1,"from":"spike-voter","to":"spike-voter","memo":"","request_id":7,"amount":"1.000 HIVE","complete":"2026-10-09T00:00:00"}]"""

    /** The account has none of these; [missing] is not answered. */
    private fun noRequests(w: WalletWorld, missing: String) =
        listOf("get_account_history", "get_savings_withdraw_from", "get_conversion_requests", "get_collateralized_conversion_requests", "get_open_orders", "find_recurrent_transfers")
            .filter { it != missing }.forEach { w.rpc["condenser_api.$it"] = { "[]" } }

    private fun TestScope.details(w: WalletWorld): AssetDetailsModel {
        w.env.wallet.start()
        return w.env.assetDetailsModel("HIVE").also { it.start(); settle() }
    }

    @Test
    fun openRequestsThatCouldNotBeReadAreNotNone() = runTest {
        for (missing in listOf("get_savings_withdraw_from", "get_conversion_requests", "get_collateralized_conversion_requests", "get_open_orders", "find_recurrent_transfers")) {
            val w = WalletWorld(this)
            noRequests(w, missing)
            assertTrue(details(w).current.requestsUnread, missing)
        }
        val w = WalletWorld(this)
        noRequests(w, "")
        assertFalse(details(w).current.requestsUnread)
    }

    /** Whatever kinds were not read: the row stays away until each of them has answered. */
    @Test
    fun aRetryOfOpenRequestsSaysNothingWhileItRuns() = runTest {
        val w = WalletWorld(this)
        noRequests(w, "get_savings_withdraw_from")
        w.rpc.remove("condenser_api.get_open_orders")
        val m = details(w)
        assertTrue(m.current.requestsUnread)
        w.rpc["condenser_api.get_savings_withdraw_from"] = { savings }
        w.rpc["condenser_api.get_open_orders"] = { "[]" }
        val held = CompletableDeferred<Unit>()
        w.gates["condenser_api.get_open_orders"] = held
        m.retryRequests()
        testScheduler.advanceTimeBy(1_000)
        testScheduler.runCurrent()
        assertFalse(m.current.requestsUnread)
        held.complete(Unit)
        settle()
        assertFalse(m.current.requestsUnread)
    }

    @Test
    fun openRequestsAreReadAgainOnRetryAndStay() = runTest {
        val w = WalletWorld(this)
        noRequests(w, "get_savings_withdraw_from")
        val m = details(w)
        w.rpc["condenser_api.get_savings_withdraw_from"] = { savings }
        m.retryRequests()
        settle()
        assertFalse(m.current.requestsUnread)
        assertEquals(listOf("withdraw_savings"), m.current.pending.map { it.textKey })
        // read once, they stay while a later read fails
        w.rpc.remove("condenser_api.get_savings_withdraw_from")
        m.refresh()
        settle()
        assertFalse(m.current.requestsUnread)
        assertEquals(listOf("withdraw_savings"), m.current.pending.map { it.textKey })
    }

    // ---- delegations on their way back ----

    @Test
    fun delegationsOnTheirWayBackThatCouldNotBeReadAreSaid() = runTest {
        val w = WalletWorld(this)
        w.rpc["condenser_api.get_vesting_delegations"] = { """[{"id":1,"delegator":"spike-voter","delegatee":"spike-bob","vesting_shares":"20000.000000 VESTS","min_delegation_time":"2026-01-01T00:00:00"}]""" }
        val m = w.env.delegationsModel(w.user, DetailsSheet.OUTGOING_DELEGATIONS)
        val answers = listOf(
            null to (1 to true), "{}" to (1 to true),
            """{"delegations":[{"id":9,"delegator":"spike-voter","vesting_shares":{"amount":"10000000000","precision":6,"nai":"@@000000037"},"expiration":"2026-10-09T00:00:00"}]}""" to (2 to false),
            null to (2 to true), """{"delegations":[]}""" to (1 to false),
        )
        for ((answer, expected) in answers) {
            w.rpc["database_api.find_vesting_delegation_expirations"] = { answer }
            m.refresh()
            settle()
            assertEquals(expected, m.current.rows.size to m.current.expiringUnread, answer)
            assertNull(m.current.error)
        }
    }

    // ---- the account ----

    /** A node down, and one that does not know the account: it is signed in, so another one may. */
    private val noAccount = listOf<String?>(null, "[]")

    @Test
    fun aDelegationWhoseAccountCouldNotBeReadOffersRetry() = runTest {
        for (answer in noAccount) {
            val w = WalletWorld(this)
            w.rpc["condenser_api.get_vesting_delegations"] = { "[]" }
            val accounts = w.rpc.getValue("condenser_api.get_accounts")
            w.rpc["condenser_api.get_accounts"] = { answer }
            val m = w.env.delegateModel("spike-bob")
            m.start()
            settle()
            m.setHp("10")
            assertTrue(m.current.loadError?.retryable == true, answer)
            assertFalse(m.current.reviewEnabled)
            w.rpc["condenser_api.get_accounts"] = accounts
            m.retry()
            settle()
            assertNull(m.current.loadError)
            assertTrue(m.current.reviewEnabled)
        }
    }

    @Test
    fun aPowerDownWhoseAccountCouldNotBeReadOffersRetry() = runTest {
        for (answer in noAccount) {
            val w = WalletWorld(this)
            w.rpc["condenser_api.get_withdraw_routes"] = { toCarol }
            val accounts = w.rpc.getValue("condenser_api.get_accounts")
            w.rpc["condenser_api.get_accounts"] = { answer }
            val m = powerDown(w)
            assertTrue(m.current.loadError?.retryable == true, answer)
            assertEquals(1, m.current.routes.size, "the withdraw accounts are another read")
            w.rpc["condenser_api.get_accounts"] = accounts
            m.retry()
            settle()
            assertNull(m.current.loadError)
            m.setHp("130")
            assertTrue(m.current.nextEnabled)
        }
    }

    // ---- what Points buy ----

    @Test
    fun aPriceThatCouldNotBeReadIsSaidWithRetry() = runTest {
        val price = mapOf(RedeemKind.BOOST_PLUS to "/private-api/boost-plus-price", RedeemKind.RC_TOPUP to "/private-api/rc-delegation-price")
        val refused = HttpResult(500, "")
        // nothing is sold without a price
        val reads = price.flatMap { (kind, url) -> listOf(Triple(kind, url, refused), Triple(kind, url, HttpResult(200, "[]"))) } + listOf(
            Triple(RedeemKind.BOOST_PLUS, "/private-api/boosted-plus-account", refused),
            Triple(RedeemKind.BOOST_PLUS, "/private-api/points", refused), Triple(RedeemKind.PROMOTE, "/private-api/points", refused),
        )
        for ((kind, missing, bad) in reads) {
            val w = WalletWorld(this)
            w.http["/private-api/points"] = { HttpResult(200, """{"points":"5000","unclaimed_points":"0"}""") }
            price.values.forEach { w.http[it] = { HttpResult(200, """[{"duration":1,"price":100},{"duration":7,"price":1500}]""") } }
            w.http["/private-api/boosted-plus-account"] = { HttpResult(200, "{}") }
            val answer = w.http.getValue(missing)
            w.http[missing] = { bad }
            val m = w.env.redeemModel(kind, "spike-author/a-post")
            m.start()
            settle()
            assertTrue(m.current.readFailed, "$kind $missing")
            assertFalse(m.current.enabled, "$kind $missing")
            w.http[missing] = answer
            m.retry()
            settle()
            assertFalse(m.current.readFailed, "$kind $missing")
            assertEquals(if (kind == RedeemKind.BOOST_PLUS) 7 else 1, m.current.days)
            assertTrue(m.current.enabled, "$kind $missing")
        }
    }

    // ---- the recipient ----

    /** No answer about a name is not "no such account": the form says so, and Retry asks again without a change to the name. */
    @Test
    fun aRecipientThatCouldNotBeCheckedIsSaidWithRetry() = runTest {
        val lookup = "condenser_api.lookup_accounts"
        val w = WalletWorld(this)
        w.rpc["condenser_api.get_vesting_delegations"] = { "[]" }
        w.rpc["condenser_api.get_chain_properties"] = { """{"account_creation_fee":"3.000 HIVE"}""" }
        val answer = w.rpc.getValue(lookup)
        w.rpc[lookup] = { "{}" }
        val m = transfer(w)
        assertTrue(m.current.recipientFailed)
        assertFalse(m.current.nextEnabled)
        m.retryRecipient()
        assertFalse(m.current.recipientFailed, "not while it is asked")
        settle()
        assertTrue(m.current.recipientFailed)
        val d = w.env.delegateModel("spike-bob")
        d.start()
        settle()
        d.setHp("10")
        assertTrue(d.current.recipientFailed)
        assertFalse(d.current.reviewEnabled)
        w.rpc[lookup] = answer
        m.retryRecipient()
        d.retryRecipient()
        settle()
        assertFalse(m.current.recipientFailed)
        assertTrue(m.current.nextEnabled)
        assertFalse(d.current.recipientFailed)
        assertTrue(d.current.reviewEnabled)
        // a name nobody has is no failed read, and the next name begins anew
        w.rpc[lookup] = { "{}" }
        m.setRecipient("spike-carol")
        d.setRecipient("spike-carol")
        settle()
        assertTrue(m.current.recipientFailed && d.current.recipientFailed)
        w.rpc[lookup] = answer
        m.setRecipient("spike-nobody")
        d.setRecipient("spike-nobody")
        assertFalse(m.current.recipientFailed || d.current.recipientFailed)
        settle()
        assertFalse(m.current.recipientFailed || d.current.recipientFailed)
        assertFalse(m.current.recipientValid || d.current.recipientValid)
    }

    // ---- known scam accounts ----

    private val scamList = "raw.githubusercontent.com"

    @Test
    fun aTransferSaysThatScamAccountsCouldNotBeChecked() = runTest {
        val w = WalletWorld(this)
        val answer = w.http.getValue(scamList)
        w.http[scamList] = { HttpResult(500, "") }
        val m = transfer(w, "spike-scam")
        assertTrue(m.current.scamListFailed)
        assertEquals("Amount: 2.000 HIVE\nTo: @spike-scam\n${TransferCopy.SCAM_LIST_UNREAD}", question(m))
        m.dismissPrompt()
        w.http[scamList] = answer
        m.retryScamList()
        settle()
        assertFalse(m.current.scamListFailed)
        assertTrue(m.current.badActor)
        assertEquals("Amount: 2.000 HIVE\nTo: @spike-scam", question(m))
    }

    @Test
    fun aDelegationSaysThatScamAccountsCouldNotBeChecked() = runTest {
        val w = WalletWorld(this)
        w.rpc["condenser_api.get_vesting_delegations"] = { "[]" }
        val answer = w.http.getValue(scamList)
        w.http[scamList] = { HttpResult(500, "") }
        val m = w.env.delegateModel("spike-scam")
        m.start()
        settle()
        assertTrue(m.current.scamListFailed)
        m.setHp("10")
        m.review()
        assertEquals(TransferCopy.SCAM_LIST_UNREAD, assertIs<StakePrompt.Review>(m.current.prompt).overwrite)
        m.dismissPrompt()
        w.http[scamList] = answer
        m.retryScamList()
        settle()
        assertFalse(m.current.scamListFailed)
        assertTrue(m.current.badActor)
    }

    /** The copy on the phone warns after a restart too. */
    @Test
    fun theLastListOfScamAccountsCountsWhileItCannotBeRead() = runTest {
        val before = WalletWorld(this)
        transfer(before)
        val w = WalletWorld(this)
        w.env.prefs = before.env.prefs
        w.http[scamList] = { HttpResult(500, "") }
        val m = transfer(w, "spike-scam")
        assertTrue(m.current.badActor)
        assertFalse(m.current.scamListFailed)
        assertEquals("Amount: 2.000 HIVE\nTo: @spike-scam", question(m))
    }

    @Test
    fun theListOfScamAccountsIsReadOnceADay() = runTest {
        val w = WalletWorld(this)
        fun reads() = w.app.authBackend.sent.count { it.url == BadActors.URL }
        transfer(w)
        transfer(w)
        assertEquals(1, reads())
        w.app.monotonic += ScamAccounts.STALE_MILLIS
        transfer(w)
        assertEquals(2, reads())
    }

    /** A sign-in page of a network is an answer too, but no list. */
    @Test
    fun aPageIsNoListOfScamAccounts() = runTest {
        val w = WalletWorld(this)
        w.http[scamList] = { HttpResult(200, "<html>\n<body>sign in</body>\n</html>\n") }
        assertTrue(transfer(w).current.scamListFailed)
    }
}
