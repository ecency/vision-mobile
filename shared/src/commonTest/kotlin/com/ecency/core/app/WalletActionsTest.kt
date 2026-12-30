package com.ecency.core.app

import com.ecency.core.api.FakeTransport
import com.ecency.core.api.rpc.HttpResult
import com.ecency.core.api.wallet.BookOrder
import com.ecency.core.auth.AuthLink
import com.ecency.core.secure.VaultAccount
import com.ecency.core.secure.KeyVault
import com.ecency.core.secure.AuthType
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Delegation, power down and routes, the swap, promote / boost / RC top-up, tips, manage assets and the wallet links. */
class WalletActionsTest {
    private fun world(scope: TestScope) = WalletWorld(scope, tokensJson = """[{"symbol":"LEO","type":"ENGINE","meta":{"show":true}},{"symbol":"BNB","type":"CHAIN","meta":{"show":true,"address":"0xabc"}},{"symbol":"OLD","type":"HIVE"}]""")

    // ---- delegation ----

    @Test
    fun delegatingTakesTheExistingDelegationIntoTheMaxAndSendsTheNewTotal() = runTest {
        val w = world(this)
        w.rpc["condenser_api.get_vesting_delegations"] = { """[{"id":1,"delegator":"spike-voter","delegatee":"spike-bob","vesting_shares":"20000.000000 VESTS","min_delegation_time":"2026-01-01T00:00:00"}]""" }
        val m = w.env.delegateModel("spike-bob")
        m.start()
        testScheduler.advanceUntilIdle()
        // own 2,000,000 - delegated 100,000 = 1,900,000 VESTS free, plus the 20,000 already with spike-bob
        assertEquals(1_920_000.0, m.current.maxVests)
        assertEquals(960.0, m.current.maxHp) // x 500 / 1e6
        assertEquals("10.000", m.current.existingHp)
        assertEquals("10.000", m.current.hp) // preset to the current delegation (RN)
        m.max()
        m.review()
        val review = assertIs<StakePrompt.Review>(m.current.prompt)
        assertEquals("1920000.000000", review.vests) // the whole amount, never a rounded figure above it
        assertEquals(StakeCopy.overwrite("10.000"), review.overwrite)
        m.confirm()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("""["delegate_vesting_shares",{"delegator":"spike-voter","delegatee":"spike-bob","vesting_shares":"1920000.000000 VESTS"}]"""), w.broadcastOpsJson())
    }

    private val delegatedToBob =
        """[{"id":1,"delegator":"spike-voter","delegatee":"spike-bob","vesting_shares":"20000.000000 VESTS","min_delegation_time":"2026-01-01T00:00:00"}]"""

    /** RN fetchExistingDelegation: the amount preset from one person's delegation is not the next person's. */
    @Test
    fun anotherPersonIsNotOfferedTheFormerOnesDelegation() = runTest {
        val w = world(this)
        w.rpc["condenser_api.get_vesting_delegations"] = { delegatedToBob }
        val m = w.env.delegateModel("spike-bob")
        m.start()
        testScheduler.advanceUntilIdle()
        assertEquals("10.000", m.current.hp)
        m.setHp("50") // the former person's new total, not the next one's either
        m.setRecipient("spike-carol")
        assertEquals("", m.current.hp, "at once, not only after the lookup")
        testScheduler.advanceUntilIdle()
        assertEquals("", m.current.hp)
        assertFalse(m.current.reviewEnabled)
        m.pickSuggestion("spike-bob")
        testScheduler.advanceUntilIdle()
        assertEquals("10.000", m.current.hp)
        m.pickSuggestion("spike-carol")
        assertEquals("", m.current.hp)
        testScheduler.advanceUntilIdle()
        m.setHp("2")
        m.review()
        m.confirm()
        testScheduler.advanceUntilIdle()
        assertEquals("""["delegate_vesting_shares",{"delegator":"spike-voter","delegatee":"spike-carol","vesting_shares":"4000.000000 VESTS"}]""", w.broadcastOpsJson().single())
    }

    @Test
    fun anAmountTypedBeforeTheCurrentDelegationIsReadStays() = runTest {
        val w = world(this)
        w.rpc["condenser_api.get_vesting_delegations"] = { delegatedToBob }
        val m = w.env.delegateModel("")
        m.start()
        testScheduler.advanceUntilIdle()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        w.gates["condenser_api.get_vesting_delegations"] = gate
        m.setRecipient("spike-bob")
        testScheduler.advanceTimeBy(1_000)
        testScheduler.runCurrent()
        m.setHp("25")
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertEquals("10.000", m.current.existingHp, "shown beside the field")
        assertEquals("25", m.current.hp)
        // typed first, the name after: the amount is the user's own and stays
        m.setHp("30")
        assertEquals("30", m.current.hp)
        m.review()
        m.confirm()
        testScheduler.advanceUntilIdle()
        assertEquals("""["delegate_vesting_shares",{"delegator":"spike-voter","delegatee":"spike-bob","vesting_shares":"60000.000000 VESTS"}]""", w.broadcastOpsJson().single())
    }

    @Test
    fun anAmountTypedBeforeTheNameStays() = runTest {
        val w = world(this)
        w.rpc["condenser_api.get_vesting_delegations"] = { delegatedToBob }
        val m = w.env.delegateModel("")
        m.start()
        testScheduler.advanceUntilIdle()
        m.setHp("25")
        m.setRecipient("spike-carol")
        testScheduler.advanceUntilIdle()
        assertEquals("25", m.current.hp)
        m.setRecipient("spike-bob")
        testScheduler.advanceUntilIdle()
        assertEquals("25", m.current.hp)
        m.setRecipient("spike-carol")
        assertEquals("25", m.current.hp)
    }

    @Test
    fun aDelegationGoesToTheRecipientTheReviewShowed() = runTest {
        val w = world(this)
        w.rpc["condenser_api.get_vesting_delegations"] = { "[]" }
        val m = w.env.delegateModel("spike-bob")
        m.start()
        testScheduler.advanceUntilIdle()
        m.setHp("1")
        m.review()
        val review = assertIs<StakePrompt.Review>(m.current.prompt)
        assertEquals("spike-bob", review.delegatee)
        // the field changes behind the open review
        m.setRecipient("spike-mallory")
        testScheduler.advanceUntilIdle()
        m.confirm()
        testScheduler.advanceUntilIdle()
        assertEquals(
            """["delegate_vesting_shares",{"delegator":"spike-voter","delegatee":"spike-bob","vesting_shares":"${review.vests} VESTS"}]""",
            w.broadcastOpsJson().single(),
        )
    }

    @Test
    fun theMaxDelegatesTheExactVestsNotARoundedHpFigure() = runTest {
        val w = world(this)
        w.rpc["condenser_api.get_vesting_delegations"] = { "[]" }
        w.rpc["condenser_api.get_accounts"] = { """[{"name":"spike-voter","vesting_shares":"1000.123457 VESTS","delegated_vesting_shares":"0.000000 VESTS","next_vesting_withdrawal":"1969-12-31T23:59:59"}]""" }
        val m = w.env.delegateModel("spike-bob")
        m.start()
        testScheduler.advanceUntilIdle()
        assertEquals(0.5, m.current.maxHp) // 1000.123457 x 500 / 1e6, floored to 3 decimals
        m.max()
        m.review()
        assertEquals("1000.123457", assertIs<StakePrompt.Review>(m.current.prompt).vests)
    }

    @Test
    fun zeroUndelegatesOnlyAnExistingDelegationAndTooMuchIsRefused() = runTest {
        val w = world(this)
        w.rpc["condenser_api.get_vesting_delegations"] = { "[]" }
        val m = w.env.delegateModel("spike-bob")
        m.start()
        testScheduler.advanceUntilIdle()
        m.setHp("0")
        m.review()
        assertEquals(StakePrompt.Alert(StakeCopy.INVALID_AMOUNT, StakeCopy.INVALID_AMOUNT_DESC), m.current.prompt)
        m.dismissPrompt()
        m.setHp("961")
        m.review()
        assertIs<StakePrompt.Alert>(m.current.prompt)
        assertTrue(w.app.broadcasts().isEmpty())
    }

    /**
     * Issue #3817: hived's delegation minimums (the account creation fee / 3 for a delegation, / 30 for a change, in
     * VESTS at the chain's rate) are checked before signing. Fixtures: fee 3.000 HIVE, 2,000 VESTS a HIVE, so 2,000
     * VESTS (1 HP) and 200 VESTS (0.1 HP).
     */
    @Test
    fun aDelegationUnderHivedsMinimumIsRefusedBeforeSigning() = runTest {
        val w = world(this)
        w.rpc["condenser_api.get_chain_properties"] = { """{"account_creation_fee":"3.000 HIVE","maximum_block_size":65536,"hbd_interest_rate":1500}""" }
        w.rpc["condenser_api.get_vesting_delegations"] = { "[]" }
        val m = w.env.delegateModel("spike-bob")
        m.start()
        testScheduler.advanceUntilIdle()
        val minimum = StakePrompt.Alert(StakeCopy.INVALID_AMOUNT, StakeCopy.delegationMinimum("1.000", "0.100"))
        // a new delegation under 1 HP
        m.setHp("0.9")
        m.review()
        assertEquals(minimum, m.current.prompt)
        m.dismissPrompt()
        m.setHp("1")
        m.review()
        assertIs<StakePrompt.Review>(m.current.prompt)
        assertTrue(w.app.broadcasts().isEmpty())
    }

    @Test
    fun aChangeToADelegationUnderHivedsMinimumIsRefusedAndRemovingItIsNot() = runTest {
        val w = world(this)
        w.rpc["condenser_api.get_chain_properties"] = { """{"account_creation_fee":"3.000 HIVE"}""" }
        w.rpc["condenser_api.get_vesting_delegations"] = { """[{"id":1,"delegator":"spike-voter","delegatee":"spike-bob","vesting_shares":"20000.000000 VESTS","min_delegation_time":"2026-01-01T00:00:00"}]""" }
        val m = w.env.delegateModel("spike-bob")
        m.start()
        testScheduler.advanceUntilIdle()
        assertEquals("10.000", m.current.hp)
        // with a delegation the alert names the totals that pass: 10.100 or more, 9.900 or less, or 0
        val minimum = StakePrompt.Alert(StakeCopy.INVALID_AMOUNT, StakeCopy.delegationChange("spike-bob", "10.000", "0.100", "10.100", "1.000", "9.900"))
        // (10, no change at all, has its own copy: theCurrentDelegationConfirmedUnchangedIsSaidBeforeSigning)
        for (hp in listOf("10.05", "9.95", "0.5")) {
            m.setHp(hp)
            m.review()
            assertEquals(minimum, m.current.prompt, hp) // under 0.1 HP up or down, a cut that leaves under 1 HP
            m.dismissPrompt()
        }
        for (hp in listOf("10.1", "9.9", "1", "0")) {
            m.setHp(hp)
            m.review()
            assertIs<StakePrompt.Review>(m.current.prompt, hp)
            m.dismissPrompt()
        }
        assertTrue(w.app.broadcasts().isEmpty())
    }

    /** A current delegation that could not be read is not taken for none: an increase is checked by the chain then. */
    @Test
    fun aDelegationNotYetKnownIsNotCheckedAsANewOne() = runTest {
        val w = world(this)
        w.rpc["condenser_api.get_chain_properties"] = { """{"account_creation_fee":"3.000 HIVE"}""" }
        w.rpc["condenser_api.get_vesting_delegations"] = { null } // the read fails
        val m = w.env.delegateModel("spike-bob")
        m.start()
        testScheduler.advanceUntilIdle()
        m.setHp("0.4")
        m.review()
        assertIs<StakePrompt.Review>(m.current.prompt)
    }

    /** Review waits for the minimums read: a review opened before it answered would sign what the chain refuses. */
    @Test
    fun reviewWaitsForTheMinimumsRead() = runTest {
        val w = world(this)
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        w.gates["condenser_api.get_chain_properties"] = gate
        w.rpc["condenser_api.get_chain_properties"] = { """{"account_creation_fee":"3.000 HIVE"}""" }
        w.rpc["condenser_api.get_vesting_delegations"] = { "[]" }
        val m = w.env.delegateModel("spike-bob")
        m.start()
        // the other reads answer; the held one has not timed out (advanceUntilIdle would run its clock out)
        testScheduler.advanceTimeBy(1_000)
        testScheduler.runCurrent()
        m.setHp("0.5")
        assertTrue(m.current.recipientValid && m.current.availableVests != null)
        assertFalse(m.current.reviewEnabled)
        m.review()
        assertNull(m.current.prompt)
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertTrue(m.current.reviewEnabled)
        m.review()
        assertIs<StakePrompt.Alert>(m.current.prompt)
    }

    /** Review also waits for the recipient's current delegation: until it is read, a new or a cut one cannot be checked. */
    @Test
    fun reviewWaitsForTheRecipientsCurrentDelegation() = runTest {
        val w = world(this)
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        w.gates["condenser_api.get_vesting_delegations"] = gate
        w.rpc["condenser_api.get_chain_properties"] = { """{"account_creation_fee":"3.000 HIVE"}""" }
        w.rpc["condenser_api.get_vesting_delegations"] = { "[]" }
        val m = w.env.delegateModel("spike-bob")
        m.start()
        testScheduler.advanceTimeBy(1_000)
        testScheduler.runCurrent()
        m.setHp("0.4")
        assertTrue(m.current.recipientValid && m.current.minimumsRead)
        assertFalse(m.current.reviewEnabled)
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()
        m.review()
        assertIs<StakePrompt.Alert>(m.current.prompt)
    }

    /** The check reads the VESTS figure that is signed, to the micro: MAX one micro VESTS under the minimum is refused. */
    @Test
    fun theMinimumIsCheckedOnTheExactVestsSigned() = runTest {
        val w = world(this)
        w.rpc["condenser_api.get_chain_properties"] = { """{"account_creation_fee":"3.000 HIVE"}""" }
        w.rpc["condenser_api.get_vesting_delegations"] = { "[]" }
        w.rpc["condenser_api.get_accounts"] = { """[{"name":"spike-voter","vesting_shares":"1999.999999 VESTS","delegated_vesting_shares":"0.000000 VESTS","next_vesting_withdrawal":"1969-12-31T23:59:59"}]""" }
        val m = w.env.delegateModel("spike-bob")
        m.start()
        testScheduler.advanceUntilIdle()
        m.max()
        m.review()
        assertIs<StakePrompt.Alert>(m.current.prompt)
    }

    /** hived's integer arithmetic: fee thousandths x VESTS micros / fund thousandths, floored; a Double gives 1.024999. */
    @Test
    fun theMinimumsAreHivedsIntegerFigures() = runTest {
        val app = TestApp(this) { req ->
            when (req.method) {
                "condenser_api.get_chain_properties" -> FakeTransport.result(req, """{"account_creation_fee":"3.000 HIVE"}""")
                "condenser_api.get_dynamic_global_properties" -> FakeTransport.result(req, """{"total_vesting_fund_hive":"1040.000 HIVE","total_vesting_shares":"1066.000000 VESTS"}""")
                else -> TestApp.chain(req) ?: HttpResult(500, "")
            }
        }
        assertEquals(com.ecency.core.api.wallet.DelegationMinimums(1_025_000L, 102_500L), app.env.walletApi.delegationMinimums())
    }

    /** Figures whose product leaves a Long are not guessed: no minimums, the chain decides. */
    @Test
    fun minimumsTooLargeToWorkOutExactlyAreNone() = runTest {
        val app = TestApp(this) { req ->
            when (req.method) {
                "condenser_api.get_chain_properties" -> FakeTransport.result(req, """{"account_creation_fee":"1000000.000 HIVE"}""")
                "condenser_api.get_dynamic_global_properties" -> FakeTransport.result(req, """{"total_vesting_fund_hive":"100000000.000 HIVE","total_vesting_shares":"300000099999.999999 VESTS"}""")
                else -> TestApp.chain(req) ?: HttpResult(500, "")
            }
        }
        assertNull(app.env.walletApi.delegationMinimums())
    }

    /** A delegations answer that is not a list is no answer: not "none", which would check an increase as a new one. */
    @Test
    fun aDelegationsAnswerThatIsNoListIsNotNone() = runTest {
        val w = world(this)
        w.rpc["condenser_api.get_chain_properties"] = { """{"account_creation_fee":"3.000 HIVE"}""" }
        w.rpc["condenser_api.get_vesting_delegations"] = { "null" }
        val m = w.env.delegateModel("spike-bob")
        m.start()
        testScheduler.advanceUntilIdle()
        assertFalse(m.current.existingKnown)
        m.setHp("0.4")
        m.review()
        assertIs<StakePrompt.Review>(m.current.prompt)
    }

    /**
     * The recipient's own delegation is read (from that name, one row), not found in a scan of every delegation, which
     * stops after 20 pages: a recipient past them would read as none and a small increase as a new delegation.
     */
    @Test
    fun theRecipientsDelegationIsReadByName() = runTest {
        val w = world(this)
        val asked = mutableListOf<String>()
        w.rpc["condenser_api.get_chain_properties"] = { """{"account_creation_fee":"3.000 HIVE"}""" }
        w.rpc["condenser_api.get_vesting_delegations"] = { r ->
            asked += r.params.toString()
            """[{"id":7,"delegator":"spike-voter","delegatee":"spike-bob","vesting_shares":"800.000000 VESTS","min_delegation_time":"2026-01-01T00:00:00"}]"""
        }
        val m = w.env.delegateModel("spike-bob")
        m.start()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("""["spike-voter","spike-bob",1]"""), asked)
        assertEquals("0.400", m.current.existingHp)
        // 0.4 HP to 0.5 HP: a 0.1 HP increase of an existing delegation
        m.setHp("0.5")
        m.review()
        assertIs<StakePrompt.Review>(m.current.prompt)
    }

    /** The row that answers from the recipient's name is someone after it: the recipient has none. */
    @Test
    fun aRowForAnotherAccountMeansNoDelegation() = runTest {
        val w = world(this)
        w.rpc["condenser_api.get_chain_properties"] = { """{"account_creation_fee":"3.000 HIVE"}""" }
        w.rpc["condenser_api.get_vesting_delegations"] = { """[{"id":8,"delegator":"spike-voter","delegatee":"spike-carol","vesting_shares":"800.000000 VESTS","min_delegation_time":"2026-01-01T00:00:00"}]""" }
        val m = w.env.delegateModel("spike-bob")
        m.start()
        testScheduler.advanceUntilIdle()
        assertTrue(m.current.existingKnown)
        assertNull(m.current.existingHp)
        m.setHp("0.5")
        m.review()
        assertIs<StakePrompt.Alert>(m.current.prompt)
    }

    /** A malformed answer for the recipient's delegation is no answer, not "none" and not a delegation of 0. */
    @Test
    fun aMalformedDelegationAnswerIsUnknown() = runTest {
        for (answer in listOf("[null]", """[{"delegatee":"spike-bob"}]""", """[{"delegatee":"spike-bob","vesting_shares":"lots"}]""")) {
            val w = world(this)
            w.rpc["condenser_api.get_chain_properties"] = { """{"account_creation_fee":"3.000 HIVE"}""" }
            w.rpc["condenser_api.get_vesting_delegations"] = { answer }
            val m = w.env.delegateModel("spike-bob")
            m.start()
            testScheduler.advanceUntilIdle()
            assertFalse(m.current.existingKnown, answer)
            assertTrue(m.current.existingRead, answer)
            m.close()
        }
    }

    /** The current delegation could not be read: a removal (0) goes to review, and the chain decides. */
    @Test
    fun aRemovalOfADelegationNotReadGoesToReview() = runTest {
        val w = world(this)
        w.rpc["condenser_api.get_chain_properties"] = { """{"account_creation_fee":"3.000 HIVE"}""" }
        w.rpc["condenser_api.get_vesting_delegations"] = { null }
        val m = w.env.delegateModel("spike-bob")
        m.start()
        testScheduler.advanceUntilIdle()
        m.setHp("0")
        m.review()
        assertIs<StakePrompt.Review>(m.current.prompt)
    }

    /** 0 removes: never the MAX figure, even when the max shows as 0.000 HP (1 VESTS free at 500 HP a million). */
    @Test
    fun zeroSendsZeroWhenTheMaxRoundsToZero() = runTest {
        val w = world(this)
        w.rpc["condenser_api.get_vesting_delegations"] = { null }
        w.rpc["condenser_api.get_accounts"] = { """[{"name":"spike-voter","vesting_shares":"1.000000 VESTS","delegated_vesting_shares":"0.000000 VESTS","next_vesting_withdrawal":"1969-12-31T23:59:59"}]""" }
        val m = w.env.delegateModel("spike-bob")
        m.start()
        testScheduler.advanceUntilIdle()
        assertEquals(0.0, m.current.maxHp)
        m.setHp("0")
        m.review()
        assertEquals("0.000000", assertIs<StakePrompt.Review>(m.current.prompt).vests)
    }

    /**
     * The minimum the alert shows passes when typed back: the minimums and the form's rate come from separate reads, so
     * a rate a hair above makes 1.000 HP convert to one micro VESTS under 2,000 VESTS; the alert then says 1.001.
     */
    @Test
    fun theMinimumShownPassesWhenTypedBack() {
        val rate = 500.00000025
        val s = DelegateState(hivePerMVests = rate, minimums = com.ecency.core.api.wallet.DelegationMinimums(2_000_000_000L, 200_000_000L), existingKnown = true, existingRead = true)
        assertTrue(s.belowMinimum(com.ecency.core.api.wallet.Vests.fromHp(1.0, rate)))
        assertEquals(StakeCopy.delegationMinimum("1.001", "0.100"), s.minimumText())
        assertFalse(s.belowMinimum(com.ecency.core.api.wallet.Vests.fromHp(1.001, rate)))
        // no rate (an unreadable chain read): no HP to name, the alert says the plain invalid amount
        assertNull(s.copy(hivePerMVests = 0.0).minimumText())
    }

    /**
     * The recipient's delegation is turned into HP only once the rate is in: read before it, 20,000 VESTS showed as
     * 0.000 HP, the field was preset to 0 and review could open on it, removing a delegation no one asked to remove.
     */
    @Test
    fun theRecipientsDelegationWaitsForTheRate() = runTest {
        val w = world(this)
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        w.gates["condenser_api.get_dynamic_global_properties"] = gate
        w.rpc["condenser_api.get_chain_properties"] = { """{"account_creation_fee":"3.000 HIVE"}""" }
        w.rpc["condenser_api.get_vesting_delegations"] = { """[{"id":1,"delegator":"spike-voter","delegatee":"spike-bob","vesting_shares":"20000.000000 VESTS","min_delegation_time":"2026-01-01T00:00:00"}]""" }
        val m = w.env.delegateModel("")
        m.start()
        testScheduler.advanceTimeBy(500)
        testScheduler.runCurrent()
        m.setRecipient("spike-bob")
        testScheduler.advanceTimeBy(3_000) // past the lookup's debounce; the rate read still held
        testScheduler.runCurrent()
        assertTrue(m.current.recipientValid)
        assertNull(m.current.existingHp)
        assertFalse(m.current.reviewEnabled)
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertEquals("10.000", m.current.existingHp)
        assertEquals("10.000", m.current.hp)
    }

    /**
     * A change under the step names the totals that pass, worked out from the real VESTS: 20,000.123456 VESTS shows as
     * 10.000 HP, so "0.100 HP more" (10.100) is still short; the alert says 10.101 or more, or 9.900 or less.
     */
    @Test
    fun aChangeTooSmallNamesTheTotalsThatPass() = runTest {
        val w = world(this)
        w.rpc["condenser_api.get_chain_properties"] = { """{"account_creation_fee":"3.000 HIVE"}""" }
        w.rpc["condenser_api.get_vesting_delegations"] = { """[{"id":1,"delegator":"spike-voter","delegatee":"spike-bob","vesting_shares":"20000.123456 VESTS","min_delegation_time":"2026-01-01T00:00:00"}]""" }
        val m = w.env.delegateModel("spike-bob")
        m.start()
        testScheduler.advanceUntilIdle()
        m.setHp("10.1")
        m.review()
        assertEquals(StakePrompt.Alert(StakeCopy.INVALID_AMOUNT, StakeCopy.delegationChange("spike-bob", "10.000", "0.100", "10.101", "1.000", "9.900")), m.current.prompt)
        m.dismissPrompt()
        // the range's floor passes too: the rest stays at the minimum
        for (hp in listOf("10.101", "9.9", "1")) {
            m.setHp(hp)
            m.review()
            assertIs<StakePrompt.Review>(m.current.prompt, hp)
            m.dismissPrompt()
        }
    }

    /**
     * A figure the alert names is one the form takes: after a MAX delegation no increase fits what the account can
     * delegate, so the alert offers only less, or 0; with neither, only 0.
     */
    @Test
    fun theAlertNamesOnlyTotalsTheFormTakes() = runTest {
        for ((free, current, expected) in listOf(
            Triple("0.000000", "20000.000000", StakeCopy.delegationChangeDownOnly("spike-bob", "10.000", "0.100", "1.000", "9.900")),
            Triple("0.000000", "2100.000000", StakeCopy.delegationChangeZeroOnly("spike-bob", "1.050", "0.100")),
        )) {
            val w = world(this)
            w.rpc["condenser_api.get_chain_properties"] = { """{"account_creation_fee":"3.000 HIVE"}""" }
            w.rpc["condenser_api.get_vesting_delegations"] = { """[{"id":1,"delegator":"spike-voter","delegatee":"spike-bob","vesting_shares":"$current VESTS","min_delegation_time":"2026-01-01T00:00:00"}]""" }
            w.rpc["condenser_api.get_accounts"] = { """[{"name":"spike-voter","vesting_shares":"$current VESTS","delegated_vesting_shares":"$current VESTS","next_vesting_withdrawal":"1969-12-31T23:59:59"}]""" }
            val m = w.env.delegateModel("spike-bob")
            m.start()
            testScheduler.advanceUntilIdle()
            assertEquals(free, StakeMath.vestsText(m.current.availableVests ?: -1.0))
            val typed = (m.current.maxHp - 0.05).let { StakeMath.hpText(it) }
            m.setHp(typed)
            m.review()
            assertEquals(StakePrompt.Alert(StakeCopy.INVALID_AMOUNT, expected), m.current.prompt, current)
            m.close()
        }
    }

    /** No decrease passes when the step would leave less than the minimum: only more, or 0 to end it. */
    @Test
    fun aSmallDelegationNamesOnlyMoreOrZero() = runTest {
        val w = world(this)
        w.rpc["condenser_api.get_chain_properties"] = { """{"account_creation_fee":"3.000 HIVE"}""" }
        w.rpc["condenser_api.get_vesting_delegations"] = { """[{"id":1,"delegator":"spike-voter","delegatee":"spike-bob","vesting_shares":"2100.000000 VESTS","min_delegation_time":"2026-01-01T00:00:00"}]""" }
        val m = w.env.delegateModel("spike-bob")
        m.start()
        testScheduler.advanceUntilIdle()
        m.setHp("1.1")
        m.review()
        assertEquals(StakePrompt.Alert(StakeCopy.INVALID_AMOUNT, StakeCopy.delegationChangeUpOnly("spike-bob", "1.050", "0.100", "1.150")), m.current.prompt)
    }

    /** A current delegation that could not be read: the review says this amount replaces it, whatever it is. */
    @Test
    fun theReviewSaysWhenTheCurrentDelegationIsUnknown() = runTest {
        val w = world(this)
        w.rpc["condenser_api.get_vesting_delegations"] = { null }
        val m = w.env.delegateModel("spike-bob")
        m.start()
        testScheduler.advanceUntilIdle()
        m.setHp("5")
        m.review()
        assertEquals(StakeCopy.unknownCurrent("spike-bob"), assertIs<StakePrompt.Review>(m.current.prompt).overwrite)
    }

    /**
     * A HiveAuth wallet relays hived's "not enough of a difference": an earlier transaction of the same request may have
     * landed (a resend draws the same refusal), so the recipient's delegation is read again: the total asked for is
     * there, the delegation is done; it is not, the refusal is the chain's and the user reads the minimum copy.
     */
    @Test
    fun aRelayedTooSmallRefusalIsDecidedByReadingTheDelegationAgain() = runTest {
        // landedAt: the read after the refusal (1 = the first) that shows the 20 HP asked for; 0 = never
        for (landedAt in listOf(1, 3, 0)) {
            val w = world(this)
            KeyVault(w.app.store).save(
                VaultAccount(w.user, AuthType.HIVE_AUTH, hiveAuthKey = HIVE_AUTH_KEY, hiveAuthToken = "has-token", hiveAuthExpiry = TestApp.NOW + 60_000_000, accessToken = "access-${w.user}"),
            )
            w.app.relay.autoApproveSign = false
            w.app.relay.waitExpire = TestApp.NOW + 30_000
            var reads = 0
            w.rpc["condenser_api.get_vesting_delegations"] = {
                // the form's read: 10 HP; later reads: the 20 HP asked for once a node has the transaction
                val after = reads++
                val shares = if (landedAt > 0 && after >= landedAt) "40000.000000" else "20000.000000"
                """[{"id":1,"delegator":"spike-voter","delegatee":"spike-bob","vesting_shares":"$shares VESTS","min_delegation_time":"2026-01-01T00:00:00"}]"""
            }
            val m = w.env.delegateModel("spike-bob")
            m.start()
            testScheduler.advanceUntilIdle()
            m.setHp("20")
            m.review()
            assertEquals("40000.000000", assertIs<StakePrompt.Review>(m.current.prompt).vests)
            m.confirm()
            repeat(5) { testScheduler.runCurrent() }
            val refusal = "Assert Exception:delta >= min_update: Hive Power increase is not enough of a difference. min_update: 159.843932 VESTS"
            w.app.relay.push(
                kotlinx.serialization.json.buildJsonObject {
                    put("cmd", kotlinx.serialization.json.JsonPrimitive("sign_err"))
                    put("uuid", kotlinx.serialization.json.JsonPrimitive("sign-1"))
                    put("error", kotlinx.serialization.json.JsonPrimitive(com.ecency.core.auth.CryptoJsCipher.encrypt(refusal, HIVE_AUTH_KEY)))
                },
            )
            testScheduler.advanceUntilIdle()
            val toast = w.app.env.ui.current.toast?.text.orEmpty()
            if (landedAt > 0) {
                // a node behind the chain at first (landedAt 3) is read again: the delegation is there, done
                assertEquals(WalletCopy.SUCCESSFUL, toast, "landed at read $landedAt")
            } else {
                // never there: not proof of a refusal (a node may lag), so still "may have gone through", with the likely reason
                assertTrue(com.ecency.core.api.broadcast.BroadcastException.UNDECIDED_MESSAGE in toast, toast)
                assertTrue(com.ecency.core.api.broadcast.ChainRefusal.DELEGATION_TOO_SMALL.message in toast, toast)
                assertEquals(4, reads, "the form's read and three after the refusal")
                assertEquals(UiMessage.ERROR_TOAST_MILLIS, w.app.env.ui.current.toast?.durationMillis, "a long text, an error toast's time")
            }
            assertTrue(m.current.closed, "$landedAt")
            m.close()
        }
    }

    /** Leaving the screen while the relayed refusal is being decided: the outcome is still told. */
    @Test
    fun aRelayedRefusalDecidedAfterTheScreenClosedIsStillTold() = runTest {
        val w = world(this)
        KeyVault(w.app.store).save(
            VaultAccount(w.user, AuthType.HIVE_AUTH, hiveAuthKey = HIVE_AUTH_KEY, hiveAuthToken = "has-token", hiveAuthExpiry = TestApp.NOW + 60_000_000, accessToken = "access-${w.user}"),
        )
        w.app.relay.autoApproveSign = false
        w.app.relay.waitExpire = TestApp.NOW + 30_000
        var reads = 0
        w.rpc["condenser_api.get_vesting_delegations"] = {
            val shares = if (reads++ >= 2) "40000.000000" else "20000.000000"
            """[{"id":1,"delegator":"spike-voter","delegatee":"spike-bob","vesting_shares":"$shares VESTS","min_delegation_time":"2026-01-01T00:00:00"}]"""
        }
        val m = w.env.delegateModel("spike-bob")
        m.start()
        testScheduler.advanceUntilIdle()
        m.setHp("20")
        m.review()
        m.confirm()
        repeat(5) { testScheduler.runCurrent() }
        w.app.relay.push(
            kotlinx.serialization.json.buildJsonObject {
                put("cmd", kotlinx.serialization.json.JsonPrimitive("sign_err"))
                put("uuid", kotlinx.serialization.json.JsonPrimitive("sign-1"))
                put("error", kotlinx.serialization.json.JsonPrimitive(com.ecency.core.auth.CryptoJsCipher.encrypt("Assert Exception: Hive Power increase is not enough of a difference. min_update: 159.843932 VESTS", HIVE_AUTH_KEY)))
            },
        )
        repeat(5) { testScheduler.runCurrent() }
        assertIs<SendPhase.Checking>(m.current.phase)
        m.close() // the user leaves while it is checked
        testScheduler.advanceUntilIdle()
        assertEquals(WalletCopy.SUCCESSFUL, w.app.env.ui.current.toast?.text)
    }

    /** Another wallet send changing meanwhile never takes the form out of Checking while its own send is decided. */
    @Test
    fun anotherSendWhileDecidingKeepsTheFormChecking() = runTest {
        val w = world(this)
        KeyVault(w.app.store).save(
            VaultAccount(w.user, AuthType.HIVE_AUTH, hiveAuthKey = HIVE_AUTH_KEY, hiveAuthToken = "has-token", hiveAuthExpiry = TestApp.NOW + 60_000_000, accessToken = "access-${w.user}"),
        )
        w.app.relay.autoApproveSign = false
        w.app.relay.waitExpire = TestApp.NOW + 30_000
        w.rpc["condenser_api.get_vesting_delegations"] = { """[{"id":1,"delegator":"spike-voter","delegatee":"spike-bob","vesting_shares":"20000.000000 VESTS","min_delegation_time":"2026-01-01T00:00:00"}]""" }
        val m = w.env.delegateModel("spike-bob")
        m.start()
        testScheduler.advanceUntilIdle()
        m.setHp("20")
        m.review()
        m.confirm()
        repeat(5) { testScheduler.runCurrent() }
        // the reads that decide wait; another send starts meanwhile
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        w.gates["condenser_api.get_vesting_delegations"] = gate
        w.app.relay.push(
            kotlinx.serialization.json.buildJsonObject {
                put("cmd", kotlinx.serialization.json.JsonPrimitive("sign_err"))
                put("uuid", kotlinx.serialization.json.JsonPrimitive("sign-1"))
                put("error", kotlinx.serialization.json.JsonPrimitive(com.ecency.core.auth.CryptoJsCipher.encrypt("Assert Exception: Hive Power increase is not enough of a difference. min_update: 159.843932 VESTS", HIVE_AUTH_KEY)))
            },
        )
        repeat(5) { testScheduler.runCurrent() }
        assertIs<SendPhase.Checking>(m.current.phase)
        val ops = com.ecency.core.api.broadcast.WalletOps.ops(listOf(com.ecency.core.api.broadcast.WalletOps.delegateVestingShares(w.user, "spike-carol", "1.000000 VESTS")))
        w.env.walletSends.send(w.user, ops, com.ecency.core.hive.KeyRole.ACTIVE, "another-send")
        repeat(5) { testScheduler.runCurrent() }
        assertIs<SendPhase.Checking>(m.current.phase)
        w.gates.remove("condenser_api.get_vesting_delegations")
        gate.complete(Unit)
        m.close()
    }

    /** A HiveAuth account whose wallet answers the next sign request with hived's [refusal] when [refuse] is called. */
    private fun hiveAuth(w: WalletWorld): (String) -> Unit {
        KeyVault(w.app.store).save(
            VaultAccount(w.user, AuthType.HIVE_AUTH, hiveAuthKey = HIVE_AUTH_KEY, hiveAuthToken = "has-token", hiveAuthExpiry = TestApp.NOW + 60_000_000, accessToken = "access-${w.user}"),
        )
        w.app.relay.autoApproveSign = false
        w.app.relay.waitExpire = TestApp.NOW + 30_000
        return { refusal ->
            w.app.relay.push(
                kotlinx.serialization.json.buildJsonObject {
                    put("cmd", kotlinx.serialization.json.JsonPrimitive("sign_err"))
                    put("uuid", kotlinx.serialization.json.JsonPrimitive("sign-1"))
                    put("error", kotlinx.serialization.json.JsonPrimitive(com.ecency.core.auth.CryptoJsCipher.encrypt(refusal, HIVE_AUTH_KEY)))
                },
            )
        }
    }

    /**
     * The current delegation confirmed unchanged: hived refuses a change of 0 whatever its minimums, so it is said
     * before signing, minimums read or not (a key and a HiveAuth wallet then never answer differently).
     */
    @Test
    fun theCurrentDelegationConfirmedUnchangedIsSaidBeforeSigning() = runTest {
        for (withMinimums in listOf(false, true)) {
            val w = world(this)
            if (withMinimums) w.rpc["condenser_api.get_chain_properties"] = { """{"account_creation_fee":"3.000 HIVE"}""" }
            w.rpc["condenser_api.get_vesting_delegations"] = { """[{"id":1,"delegator":"spike-voter","delegatee":"spike-bob","vesting_shares":"20000.123456 VESTS","min_delegation_time":"2026-01-01T00:00:00"}]""" }
            val m = w.env.delegateModel("spike-bob")
            m.start()
            testScheduler.advanceUntilIdle()
            assertEquals("10.000", m.current.hp) // preset
            m.review()
            // minimums read: the totals that pass; not read: that nothing changes
            val expected = if (withMinimums) StakeCopy.delegationChange("spike-bob", "10.000", "0.100", "10.101", "1.000", "9.900") else StakeCopy.delegationUnchanged("spike-bob", 10.0)
            assertEquals(StakePrompt.Alert(StakeCopy.INVALID_AMOUNT, expected), m.current.prompt, "$withMinimums")
            m.close()
        }
    }

    /** Leaving while the wallet still signs: the refusal that comes later is decided all the same, and told. */
    @Test
    fun aRelayedRefusalAfterTheScreenClosedWhileSigningIsDecided() = runTest {
        val w = world(this)
        val refuse = hiveAuth(w)
        var reads = 0
        w.rpc["condenser_api.get_vesting_delegations"] = {
            val shares = if (reads++ >= 1) "40000.000000" else "20000.000000"
            """[{"id":1,"delegator":"spike-voter","delegatee":"spike-bob","vesting_shares":"$shares VESTS","min_delegation_time":"2026-01-01T00:00:00"}]"""
        }
        val m = w.env.delegateModel("spike-bob")
        m.start()
        testScheduler.advanceUntilIdle()
        m.setHp("20")
        m.review()
        m.confirm()
        repeat(5) { testScheduler.runCurrent() }
        m.close() // left while the wallet signs
        refuse("Assert Exception: Hive Power increase is not enough of a difference. min_update: 159.843932 VESTS")
        testScheduler.advanceUntilIdle()
        assertEquals(WalletCopy.SUCCESSFUL, w.app.env.ui.current.toast?.text)
    }

    /**
     * Only the delegation form has its relayed refusal decided: a dApp or a signing link sending the same delegation
     * (they have no unchanged-total check before signing) keeps "may have gone through".
     */
    @Test
    fun aDelegationFromElsewhereIsNotDecided() = runTest {
        val w = world(this)
        val refuse = hiveAuth(w)
        var reads = 0
        w.rpc["condenser_api.get_vesting_delegations"] = { reads++; """[{"id":1,"delegator":"spike-voter","delegatee":"spike-bob","vesting_shares":"20000.000000 VESTS","min_delegation_time":"2026-01-01T00:00:00"}]""" }
        val ops = com.ecency.core.api.broadcast.WalletOps.ops(listOf(com.ecency.core.api.broadcast.WalletOps.delegateVestingShares(w.user, "spike-bob", "20000.000000 VESTS")))
        var outcome: WalletSend? = null
        w.env.walletSends.send(w.user, ops, com.ecency.core.hive.KeyRole.ACTIVE, "bridge-1") { outcome = it }
        repeat(5) { testScheduler.runCurrent() }
        refuse("Assert Exception: Hive Power increase is not enough of a difference. min_update: 159.843932 VESTS")
        testScheduler.advanceUntilIdle()
        val failed = assertIs<SendPhase.Failed>(outcome?.phase)
        assertTrue(failed.error.undecided)
        assertEquals(0, reads, "nothing read to decide it")
    }

    /**
     * The current delegation could not be read, so the form could not refuse an unchanged total: a relayed refusal is
     * not decided (a total found on chain may have been there all along), it stays "may have gone through".
     */
    @Test
    fun aRelayedRefusalIsNotDecidedWhenTheCurrentDelegationWasUnknown() = runTest {
        val w = world(this)
        val refuse = hiveAuth(w)
        var formReads = true
        w.rpc["condenser_api.get_vesting_delegations"] = {
            // the form's reads fail (every node); any later read would find the 20 HP asked for, already there
            if (formReads) null else """[{"id":1,"delegator":"spike-voter","delegatee":"spike-bob","vesting_shares":"40000.000000 VESTS","min_delegation_time":"2026-01-01T00:00:00"}]"""
        }
        val m = w.env.delegateModel("spike-bob")
        m.start()
        testScheduler.advanceUntilIdle()
        assertFalse(m.current.existingKnown)
        m.setHp("20")
        m.review()
        m.confirm()
        formReads = false
        repeat(5) { testScheduler.runCurrent() }
        refuse("Assert Exception: Hive Power increase is not enough of a difference. min_update: 159.843932 VESTS")
        testScheduler.advanceUntilIdle()
        val toast = w.app.env.ui.current.toast?.text.orEmpty()
        assertTrue(com.ecency.core.api.broadcast.BroadcastException.UNDECIDED_MESSAGE in toast, toast)
    }

    /**
     * Unchanged is decided on the VESTS signed, not on HP text: with everything delegated, MAX (floored to 1000.000 HP)
     * signs exactly the current 2,000,001.2 VESTS, whose preset rounds up to 1000.001 HP. Refused before signing.
     */
    @Test
    fun maxThatSignsTheCurrentTotalIsUnchanged() = runTest {
        val w = world(this)
        w.rpc["condenser_api.get_vesting_delegations"] = { """[{"id":1,"delegator":"spike-voter","delegatee":"spike-bob","vesting_shares":"2000001.200000 VESTS","min_delegation_time":"2026-01-01T00:00:00"}]""" }
        w.rpc["condenser_api.get_accounts"] = { """[{"name":"spike-voter","vesting_shares":"2000001.200000 VESTS","delegated_vesting_shares":"2000001.200000 VESTS","next_vesting_withdrawal":"1969-12-31T23:59:59"}]""" }
        val m = w.env.delegateModel("spike-bob")
        m.start()
        testScheduler.advanceUntilIdle()
        assertEquals("1000.001", m.current.hp)
        assertEquals(1000.0, m.current.maxHp)
        m.max()
        m.review()
        assertEquals(StakePrompt.Alert(StakeCopy.INVALID_AMOUNT, StakeCopy.delegationUnchanged("spike-bob", 1000.0)), m.current.prompt)
    }

    /**
     * A decrease needs no free Hive Power (hived checks it only for a new delegation or an increase): with a power down
     * larger than what is not delegated, the free figure is negative, and it never lowers what a decrease may reach.
     */
    @Test
    fun aDecreaseIsNotCappedByANegativeFreeAmount() = runTest {
        val w = world(this)
        w.rpc["condenser_api.get_vesting_delegations"] = { """[{"id":1,"delegator":"spike-voter","delegatee":"spike-bob","vesting_shares":"1800000.000000 VESTS","min_delegation_time":"2026-01-01T00:00:00"}]""" }
        w.rpc["condenser_api.get_accounts"] = { """[{"name":"spike-voter","vesting_shares":"2000000.000000 VESTS","delegated_vesting_shares":"1800000.000000 VESTS","to_withdraw":1000000000000,"withdrawn":0,"vesting_withdraw_rate":"76923.076923 VESTS","next_vesting_withdrawal":"2026-12-28T00:00:00"}]""" }
        val m = w.env.delegateModel("spike-bob")
        m.start()
        testScheduler.advanceUntilIdle()
        assertTrue((m.current.availableVests ?: 0.0) < 0.0, "free is negative: ${m.current.availableVests}")
        assertEquals(900.0, m.current.maxHp) // the current delegation, never less
        m.setHp("600")
        m.review()
        assertIs<StakePrompt.Review>(m.current.prompt)
    }

    /** A rate of 0 (an unreadable chain answer) is a failed read: no form on it, or the preset would read as a removal. */
    @Test
    fun aRateOfZeroIsAFailedRead() = runTest {
        val w = world(this)
        w.dgpJson = """{"head_block_number":1,"time":"2026-10-06T11:59:00"}"""
        w.rpc["condenser_api.get_vesting_delegations"] = { """[{"id":1,"delegator":"spike-voter","delegatee":"spike-bob","vesting_shares":"20000.000000 VESTS","min_delegation_time":"2026-01-01T00:00:00"}]""" }
        val m = w.env.delegateModel("spike-bob")
        m.start()
        testScheduler.advanceUntilIdle()
        assertNull(m.current.availableVests)
        assertFalse(m.current.reviewEnabled)
        assertNotNull(m.current.loadError)
        assertTrue(m.current.hp != "0.000", m.current.hp)
        // nor does a power down open on it, with 0 HP to take out
        w.rpc["condenser_api.get_withdraw_routes"] = { "[]" }
        val p = w.env.powerDownModel(routesOnly = false)
        p.start()
        testScheduler.advanceUntilIdle()
        assertNotNull(p.current.loadError)
        assertFalse(p.current.loaded)
    }

    /**
     * MAX that covers the step is offered even when the step rounds past the max shown: 20,000.5 VESTS delegated, 200.3
     * free, a 200 VESTS step; 10.101 HP does not fit, but MAX (shown 10.100) signs 20,200.8 VESTS, a passing increase.
     */
    @Test
    fun maxThatCoversTheStepIsOffered() = runTest {
        val w = world(this)
        w.rpc["condenser_api.get_chain_properties"] = { """{"account_creation_fee":"3.000 HIVE"}""" }
        w.rpc["condenser_api.get_vesting_delegations"] = { """[{"id":1,"delegator":"spike-voter","delegatee":"spike-bob","vesting_shares":"20000.500000 VESTS","min_delegation_time":"2026-01-01T00:00:00"}]""" }
        w.rpc["condenser_api.get_accounts"] = { """[{"name":"spike-voter","vesting_shares":"20200.800000 VESTS","delegated_vesting_shares":"20000.500000 VESTS","next_vesting_withdrawal":"1969-12-31T23:59:59"}]""" }
        val m = w.env.delegateModel("spike-bob")
        m.start()
        testScheduler.advanceUntilIdle()
        assertEquals(10.1, m.current.maxHp)
        m.setHp("10.05")
        m.review()
        assertEquals(StakePrompt.Alert(StakeCopy.INVALID_AMOUNT, StakeCopy.delegationChange("spike-bob", "10.000", "0.100", "10.100", "1.000", "9.900")), m.current.prompt)
        m.dismissPrompt()
        m.setHp("10.1")
        m.review()
        assertEquals("20200.800000", assertIs<StakePrompt.Review>(m.current.prompt).vests)
    }

    /** The account left (logout) while its send was decided: the logout stops it with its other sends, nothing is told. */
    @Test
    fun aDecisionForAnAccountThatLeftIsNotTold() = runTest {
        val w = world(this)
        val refuse = hiveAuth(w)
        var reads = 0
        w.rpc["condenser_api.get_vesting_delegations"] = {
            val shares = if (reads++ >= 1) "40000.000000" else "20000.000000"
            """[{"id":1,"delegator":"spike-voter","delegatee":"spike-bob","vesting_shares":"$shares VESTS","min_delegation_time":"2026-01-01T00:00:00"}]"""
        }
        val m = w.env.delegateModel("spike-bob")
        m.start()
        testScheduler.advanceUntilIdle()
        m.setHp("20")
        m.review()
        m.confirm()
        repeat(5) { testScheduler.runCurrent() }
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        w.gates["condenser_api.get_vesting_delegations"] = gate
        refuse("Assert Exception: Hive Power increase is not enough of a difference. min_update: 159.843932 VESTS")
        repeat(5) { testScheduler.runCurrent() }
        assertIs<SendPhase.Checking>(m.current.phase, "being decided")
        w.env.session.logout(w.user)
        repeat(20) { testScheduler.runCurrent() } // the logout runs; the held read has not timed out
        val before = w.app.env.ui.current.toast
        w.gates.remove("condenser_api.get_vesting_delegations")
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertEquals(before, w.app.env.ui.current.toast, "nothing new is told")
        assertNull(w.app.env.ui.current.toast?.text?.takeIf { it == WalletCopy.SUCCESSFUL || "Delegate" in it }, "${w.app.env.ui.current.toast}")
        m.close()
    }

    /** The minimums could not be read: the chain decides, as before. */
    @Test
    fun withoutTheChainsMinimumsTheChainDecides() = runTest {
        val w = world(this)
        w.rpc["condenser_api.get_vesting_delegations"] = { "[]" }
        val m = w.env.delegateModel("spike-bob")
        m.start()
        testScheduler.advanceUntilIdle()
        m.setHp("0.5")
        m.review()
        assertIs<StakePrompt.Review>(m.current.prompt)
    }

    // ---- power down ----

    @Test
    fun aPowerDownSendsVestsAndShowsTheWeeklyEstimate() = runTest {
        val w = world(this)
        w.rpc["condenser_api.get_withdraw_routes"] = { "[]" }
        val m = w.env.powerDownModel(routesOnly = false)
        m.start()
        testScheduler.advanceUntilIdle()
        assertEquals(950.0, m.current.maxHp)
        m.setHp("130")
        assertEquals(com.ecency.core.l10n.LocaleFormat.toFixed(10.0, 3), m.current.weekly) // display: "10.000" in en-US
        m.next()
        assertEquals("260000.000000", assertIs<StakePrompt.ConfirmPowerDown>(m.current.prompt).vests)
        m.confirm()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("""["withdraw_vesting",{"account":"spike-voter","vesting_shares":"260000.000000 VESTS"}]"""), w.broadcastOpsJson())
    }

    @Test
    fun stoppingARunningPowerDownSendsZeroAndRoutesUseChainUnits() = runTest {
        val w = world(this)
        w.rpc["condenser_api.get_accounts"] = { r ->
            """[{"name":"spike-voter","vesting_shares":"2000000.000000 VESTS","delegated_vesting_shares":"0.000000 VESTS","vesting_withdraw_rate":"10000.000000 VESTS",
               "next_vesting_withdrawal":"2026-10-09T12:00:00","to_withdraw":130000000000,"withdrawn":10000000000}]"""
        }
        w.rpc["condenser_api.get_withdraw_routes"] = { """[{"id":1,"from_account":"spike-voter","to_account":"spike-carol","percent":2500,"auto_vest":true}]""" }
        val m = w.env.powerDownModel(routesOnly = false)
        m.start()
        testScheduler.advanceUntilIdle()
        assertTrue(m.current.poweringDown)
        assertEquals(StakeCopy.nextPowerDown(3, com.ecency.core.l10n.LocaleFormat.toFixed(5.0, 3)), m.current.nextInfo) // display, in the language of the run
        assertFalse(m.current.showRoutes)
        m.stop()
        assertEquals(StakePrompt.ConfirmStop, m.current.prompt)
        m.confirm()
        testScheduler.advanceUntilIdle()
        assertEquals("""["withdraw_vesting",{"account":"spike-voter","vesting_shares":"0.000000 VESTS"}]""", w.broadcastOpsJson().single())
        val r = w.env.powerDownModel(routesOnly = true)
        r.start()
        testScheduler.advanceUntilIdle()
        assertTrue(r.current.showRoutes)
        r.addRoute("spike-carol", 10, false)
        assertEquals(StakePrompt.Alert(StakeCopy.ADD_ROUTE_FAILED, StakeCopy.SAME_USER), r.current.prompt)
        r.dismissPrompt()
        r.addRoute("@spike-bob", 25, true)
        testScheduler.advanceUntilIdle()
        assertEquals("""["set_withdraw_vesting_route",{"from_account":"spike-voter","to_account":"spike-bob","percent":2500,"auto_vest":true}]""", w.broadcastOpsJson().last())
        r.removeRoute("spike-carol")
        r.confirm()
        testScheduler.advanceUntilIdle()
        assertEquals("""["set_withdraw_vesting_route",{"from_account":"spike-voter","to_account":"spike-carol","percent":0,"auto_vest":false}]""", w.broadcastOpsJson().last())
    }

    // ---- trade ----

    @Test
    fun theSwapCalculatorKeepsRnsPriceWalk() {
        val bids = listOf(BookOrder(hive = 1_000, hbd = 250, realPrice = 0.25), BookOrder(2_000, 480, 0.24), BookOrder(5_000, 1_000, 0.20))
        val asks = listOf(BookOrder(4_000, 1_040, 0.26))
        // 2 HIVE: book[0] (1) + book[0] again (1) reaches 2 at index 1, so the second level's price (RN quirk)
        assertEquals(0.24, SwapCalculator.price(2.0, bids, hive = true))
        val q = SwapCalculator.quote(bids, asks, 2.0, fromHive = true)
        assertEquals(0.48, q.toAmount!!, 1e-9)
        assertTrue(q.tooMuchSlippage) // 0.25 - 0.24 > 0.01
        assertTrue(SwapCalculator.quote(bids, asks, 9.0, fromHive = true).invalidAmount)
        val hbd = SwapCalculator.quote(bids, asks, 0.52, fromHive = false)
        assertEquals(2.0, hbd.toAmount!!, 1e-9)
        assertTrue(SwapCalculator.quote(emptyList(), asks, 1.0, true).emptyOrderBook)
        assertEquals(912345678L, TradeModel.orderId(1_791_212_345_678L))
    }

    @Test
    fun aSwapIsOneLimitOrderAndReportsPendingWhileTheOrderIsOpen() = runTest {
        val w = world(this)
        w.rpc["condenser_api.get_order_book"] = { """{"bids":[{"created":"x","hbd":2500,"hive":10000,"order_price":{"base":"x","quote":"y"},"real_price":"0.25000000"}],"asks":[{"created":"x","hbd":2600,"hive":10000,"real_price":"0.26000000"}]}""" }
        w.rpc["condenser_api.get_ticker"] = { """{"latest":"0.25","lowest_ask":"0.26","highest_bid":"0.25"}""" }
        w.rpc["condenser_api.get_open_orders"] = { """[{"orderid":${TradeModel.orderId(TestApp.NOW)},"created":"x","expiration":"y","for_sale":1,"sell_price":{"base":"1.000 HIVE","quote":"0.250 HBD"}}]""" }
        w.env.wallet.start()
        val m = w.env.tradeModel("HIVE")
        // closed even when an assertion fails: the order book timer would otherwise run forever in runTest's cleanup
        try {
            m.start()
            testScheduler.advanceTimeBy(1_000)
            // display text, in the app language (ChainAmountsLocaleTest runs this test in other languages too)
            val rate = com.ecency.core.l10n.LocaleFormat.toFixed(0.26, 3)
            val one = com.ecency.core.l10n.LocaleFormat.integer(1)
            assertEquals(if (com.ecency.core.l10n.L10n.language.value == "en-US") "1 HIVE = 0.260 HBD (\$0.260)" else "$one HIVE = $rate HBD (\$$rate)", m.current.rateText)
            m.setAmount("4")
            assertEquals(1.0, m.current.toAmount)
            m.setAmount("20") // more than the 12.345 balance
            assertTrue(TradeCopy.MORE_THAN_BALANCE in m.current.errors)
            assertFalse(m.current.continueEnabled)
            m.setAmount("4")
            m.next()
            assertEquals(TradePrompt.Confirm(TradeCopy.swapFor("4.000 HIVE", "1.000 HBD"), "4.000 HIVE", "1.000 HBD"), m.current.prompt) // copy in the language of the run, amounts POSIX
            m.confirm()
            testScheduler.advanceTimeBy(3_000)
            testScheduler.runCurrent()
            val op = w.broadcastOps().single()
            assertEquals("limit_order_create", op[0].jsonPrimitive.content)
            val body = op[1].jsonObject
            assertEquals("4.000 HIVE", body["amount_to_sell"]!!.jsonPrimitive.content)
            assertEquals("1.000 HBD", body["min_to_receive"]!!.jsonPrimitive.content)
            assertEquals("2026-11-02T12:00:00", body["expiration"]!!.jsonPrimitive.content) // 27 days
            assertEquals(TradeModel.orderId(TestApp.NOW), body["orderid"]!!.jsonPrimitive.content.toLong())
            assertEquals(TradeCopy.PENDING, m.current.result)
        } finally {
            m.close()
        }
    }

    /** The swap's own order tells: another one open since is none of it, and a list that could not be read does not say "swapped". */
    @Test
    fun aSwapIsPendingWhileItsOwnOrderIsOpenOrUnknown() = runTest {
        fun order(id: Long) = """[{"orderid":$id,"created":"x","expiration":"y","for_sale":1,"sell_price":{"base":"4.000 HIVE","quote":"1.000 HBD"}}]"""
        suspend fun outcome(open: (Int) -> String?): TradeOutcome? {
            val w = world(this)
            w.rpc["condenser_api.get_order_book"] = { """{"bids":[{"hbd":2500,"hive":10000,"real_price":"0.25"}],"asks":[{"hbd":2600,"hive":10000,"real_price":"0.26"}]}""" }
            w.rpc["condenser_api.get_ticker"] = { """{"lowest_ask":"0.26"}""" }
            // the order is in a block, and in the list, 2 seconds after it was sent; a node a block behind has it at 5
            w.rpc["condenser_api.get_open_orders"] = { open(if (testScheduler.currentTime >= sentAt + 5_000) 2 else if (testScheduler.currentTime >= sentAt + 2_000) 1 else 0) }
            val m = w.env.tradeModel("HIVE")
            try {
                m.start()
                testScheduler.advanceTimeBy(1_000)
                m.setAmount("4")
                m.next()
                sentAt = testScheduler.currentTime
                m.confirm()
                testScheduler.advanceTimeBy(8_000)
                testScheduler.runCurrent()
                assertTrue(m.current.finished)
                return m.current.outcome
            } finally {
                m.close()
            }
        }
        val own = TradeModel.orderId(TestApp.NOW)
        assertEquals(TradeOutcome.PENDING, outcome { block -> if (block == 0) "[]" else order(own) })
        assertEquals(TradeOutcome.PENDING, outcome { block -> if (block < 2) "[]" else order(own) }, "from a node a block behind")
        assertEquals(TradeOutcome.SUCCESSFUL, outcome { block -> if (block == 0) "[]" else order(17) })
        assertEquals(TradeOutcome.PENDING, outcome { throw IllegalStateException("node down") })
    }

    private var sentAt = 0L

    @Test
    fun aRefreshThatFindsAnEmptyBookDropsTheOldQuote() = runTest {
        val w = world(this)
        var empty = false
        w.rpc["condenser_api.get_order_book"] = {
            if (empty) """{"bids":[],"asks":[]}"""
            else """{"bids":[{"created":"x","hbd":2500,"hive":10000,"order_price":{"base":"x","quote":"y"},"real_price":"0.25000000"}],"asks":[{"created":"x","hbd":2600,"hive":10000,"real_price":"0.26000000"}]}"""
        }
        w.rpc["condenser_api.get_ticker"] = { """{"latest":"0.25","lowest_ask":"0.26","highest_bid":"0.25"}""" }
        w.rpc["condenser_api.get_open_orders"] = { "[]" }
        w.env.wallet.start()
        val m = w.env.tradeModel("HIVE")
        try {
            m.start()
            testScheduler.advanceTimeBy(1_000)
            m.setAmount("4")
            assertEquals(1.0, m.current.toAmount)
            assertTrue(m.current.continueEnabled)
            // the next refresh finds no orders: the 1.000 HBD quote is gone and nothing can be confirmed
            empty = true
            testScheduler.advanceTimeBy(TradeModel.BOOK_REFRESH_MILLIS + 1_000)
            assertEquals(0.0, m.current.toAmount)
            assertTrue(TradeCopy.OFFER_UNAVAILABLE in m.current.errors)
            assertFalse(m.current.continueEnabled)
        } finally {
            m.close()
        }
    }

    @Test
    fun theSwapSignsTheAmountsTheUserConfirmedEvenWhenTheBookRefreshesMeanwhile() = runTest {
        val w = world(this)
        var worse = false
        w.rpc["condenser_api.get_order_book"] = {
            val hbd = if (worse) 2000 else 2500
            """{"bids":[{"created":"x","hbd":$hbd,"hive":10000,"order_price":{"base":"x","quote":"y"},"real_price":"0.${hbd}0000"}],"asks":[{"created":"x","hbd":2600,"hive":10000,"real_price":"0.26000000"}]}"""
        }
        w.rpc["condenser_api.get_ticker"] = { """{"latest":"0.25","lowest_ask":"0.26","highest_bid":"0.25"}""" }
        w.rpc["condenser_api.get_open_orders"] = { "[]" }
        w.env.wallet.start()
        val m = w.env.tradeModel("HIVE")
        try {
            m.start()
            testScheduler.advanceTimeBy(1_000)
            m.setAmount("4")
            m.next()
            val shown = assertIs<TradePrompt.Confirm>(m.current.prompt)
            assertEquals(TradeCopy.swapFor("4.000 HIVE", "1.000 HBD"), shown.text)
            // the book refreshes to a worse price while the question is open
            worse = true
            testScheduler.advanceTimeBy(TradeModel.BOOK_REFRESH_MILLIS + 1_000)
            assertEquals(shown, m.current.prompt, "the open question keeps its amounts")
            m.confirm()
            testScheduler.advanceTimeBy(3_000)
            testScheduler.runCurrent()
            val body = w.broadcastOps().single()[1].jsonObject
            assertEquals("4.000 HIVE", body["amount_to_sell"]!!.jsonPrimitive.content)
            assertEquals("1.000 HBD", body["min_to_receive"]!!.jsonPrimitive.content, "what was shown is what is signed")
        } finally {
            m.close()
        }
    }

    @Test
    fun aSwapQuestionClosedAfterARefreshShowsTheNewQuote() = runTest {
        val w = world(this)
        var worse = false
        w.rpc["condenser_api.get_order_book"] = {
            val hbd = if (worse) 2000 else 2500
            """{"bids":[{"created":"x","hbd":$hbd,"hive":10000,"order_price":{"base":"x","quote":"y"},"real_price":"0.${hbd}0000"}],"asks":[{"created":"x","hbd":2600,"hive":10000,"real_price":"0.26000000"}]}"""
        }
        w.rpc["condenser_api.get_ticker"] = { """{"latest":"0.25","lowest_ask":"0.26","highest_bid":"0.25"}""" }
        w.rpc["condenser_api.get_open_orders"] = { "[]" }
        w.env.wallet.start()
        val m = w.env.tradeModel("HIVE")
        try {
            m.start()
            testScheduler.advanceTimeBy(1_000)
            m.setAmount("4")
            m.next()
            worse = true
            testScheduler.advanceTimeBy(TradeModel.BOOK_REFRESH_MILLIS + 1_000)
            m.dismissPrompt()
            assertEquals(0.8, m.current.toAmount, "the screen shows the refreshed quote once the question closed")
            m.next()
            assertEquals(TradeCopy.swapFor("4.000 HIVE", "0.800 HBD"), assertIs<TradePrompt.Confirm>(m.current.prompt).text)
        } finally {
            m.close()
        }
    }

    /** A swap of the whole HIVE balance that fills at once (no open order before or after). */
    private fun TestScope.swappedWholeBalance(w: WalletWorld, m: TradeModel) {
        w.rpc["condenser_api.get_order_book"] = { """{"bids":[{"created":"x","hbd":25000,"hive":100000,"order_price":{"base":"x","quote":"y"},"real_price":"0.25000000"}],"asks":[{"created":"x","hbd":26000,"hive":100000,"real_price":"0.26000000"}]}""" }
        w.rpc["condenser_api.get_ticker"] = { """{"latest":"0.25","lowest_ask":"0.26","highest_bid":"0.25"}""" }
        w.rpc["condenser_api.get_open_orders"] = { "[]" }
        w.env.wallet.start()
        m.start()
        testScheduler.advanceTimeBy(1_000)
        m.useBalance()
        assertEquals("12.345", m.current.fromAmount)
        m.next()
        m.confirm()
        // the wallet reload after the broadcast finds the HIVE spent
        hiveLeft(w, "0")
        testScheduler.advanceTimeBy(10_000)
        testScheduler.runCurrent()
    }

    @Test
    fun aSwapThatWentThroughShowsItsDoneStateAndNoStaleFormErrors() = runTest {
        val w = world(this)
        val m = w.env.tradeModel("HIVE")
        try {
            swappedWholeBalance(w, m)
            assertEquals(1, w.broadcastOps().size)
            assertEquals(TradeOutcome.SUCCESSFUL, m.current.outcome)
            assertEquals(0.0, m.current.balance, "the balance reloaded under the done state")
            assertEquals(emptyList(), m.current.errors, "no 'more than your balance' under a success")
            assertTrue(m.current.finished, "the done state replaces the form")
            assertFalse(m.current.continueEnabled)
            assertEquals(TradeCopy.summary("12.345 HIVE", "3.086 HBD"), m.current.summary)
            // the form cannot be edited or sent again until New Swap
            m.setAmount("1")
            m.flip()
            assertEquals("12.345", m.current.fromAmount)
            assertEquals("HIVE", m.current.from)
            m.next()
            assertNull(m.current.prompt)
            testScheduler.advanceTimeBy(TradeModel.BOOK_REFRESH_MILLIS + 1_000)
            assertEquals(emptyList(), m.current.errors)
            assertEquals(1, w.broadcastOps().size)
        } finally {
            m.close()
        }
    }

    @Test
    fun newSwapStartsAnEmptyFormOnTheFreshBalance() = runTest {
        val w = world(this)
        val m = w.env.tradeModel("HIVE")
        try {
            swappedWholeBalance(w, m)
            m.reset()
            assertFalse(m.current.finished)
            assertNull(m.current.outcome)
            assertNull(m.current.summary)
            assertEquals("", m.current.fromAmount)
            assertEquals(0.0, m.current.balance)
            assertEquals(emptyList(), m.current.errors)
            m.setAmount("1")
            assertEquals("1", m.current.fromAmount, "the new form takes input again")
            assertTrue(TradeCopy.MORE_THAN_BALANCE in m.current.errors, "and checks it against the fresh balance")
        } finally {
            m.close()
        }
    }

    /** The chain and the portfolio both read [left] HIVE. */
    private fun hiveLeft(w: WalletWorld, left: String) {
        w.chainHive = left
        portfolioReads(w, left)
    }

    /** The portfolio alone reads [left] HIVE (it lags the chain). */
    private fun portfolioReads(w: WalletWorld, left: String) {
        w.http["/wallet-api/portfolio-v2"] = { HttpResult(200, WalletWorld.PORTFOLIO.replace(""""balance":12.345""", """"balance":$left""").replace(""""liquid":12.345""", """"liquid":$left""")) }
    }

    private fun TestScope.untilAccepted(m: TradeModel) {
        repeat(50) { if (m.current.phase !is SendPhase.Done) { testScheduler.advanceTimeBy(10); testScheduler.runCurrent() } }
        assertTrue(m.current.phase is SendPhase.Done, "the swap was accepted")
    }

    /** The phone's clock and the chain's both run on test time; the phone [phoneAheadMillis] ahead. */
    private fun TestScope.clocks(w: WalletWorld, phoneAheadMillis: Long = 0) {
        w.app.clock = { TestApp.NOW + testScheduler.currentTime + phoneAheadMillis }
        // the signer writes expirations from the same phone clock
        w.env.api.broadcaster.nowMillis = { w.app.clock() }
        w.chainClock = { TestApp.NOW + testScheduler.currentTime }
        // the device's monotonic clock runs with real (test) time whatever the phone's clock says
        w.app.monotonicClock = { testScheduler.currentTime }
    }

    /** How long a key signed swap stays off a read that has it: its 60 s lifetime and the node lag margin. */
    private val keySettle = WalletModel.KEY_TRANSACTION_LIFETIME_MILLIS + WalletModel.NODE_LAG_MILLIS

    private fun TestScope.advance(millis: Long) {
        testScheduler.advanceTimeBy(millis)
        testScheduler.runCurrent()
    }

    /** The swap form opened on the 12.345 HIVE fixture, with a book to quote from. */
    private fun TestScope.swapFormOpen(w: WalletWorld, m: TradeModel, phoneAheadMillis: Long = 0) {
        clocks(w, phoneAheadMillis)
        w.rpc["condenser_api.get_order_book"] = { """{"bids":[{"created":"x","hbd":25000,"hive":100000,"order_price":{"base":"x","quote":"y"},"real_price":"0.25000000"}],"asks":[{"created":"x","hbd":26000,"hive":100000,"real_price":"0.26000000"}]}""" }
        w.rpc["condenser_api.get_ticker"] = { """{"latest":"0.25","lowest_ask":"0.26","highest_bid":"0.25"}""" }
        w.rpc["condenser_api.get_open_orders"] = { "[]" }
        w.env.wallet.start()
        m.start()
        testScheduler.advanceTimeBy(1_000)
    }

    /** A swap of [amount] (the whole balance when null) accepted by the node, which then reads [left]. */
    private fun TestScope.swapAcceptedNow(w: WalletWorld, m: TradeModel, amount: String? = null, left: String = "0", phoneAheadMillis: Long = 0) {
        swapFormOpen(w, m, phoneAheadMillis)
        if (amount == null) m.useBalance() else m.setAmount(amount)
        m.next()
        m.confirm()
        hiveLeft(w, left)
        untilAccepted(m)
        assertNull(m.current.outcome, "its outcome check still runs")
    }

    @Test
    fun doneTappedAtOnceStillReloadsTheWallet() = runTest {
        val w = world(this)
        val m = w.env.tradeModel("HIVE")
        swapAcceptedNow(w, m)
        // Done while the outcome check runs closes the screen and its model
        m.close()
        advance(10_000)
        assertEquals(0.0, w.env.wallet.current.item("HIVE")?.liquid, "the wallet reload outlives the closed swap screen")
    }

    @Test
    fun newSwapTappedAtOnceNeverOffersTheSpentBalance() = runTest {
        val w = world(this)
        val m = w.env.tradeModel("HIVE")
        try {
            swapAcceptedNow(w, m)
            m.reset()
            assertEquals(0.0, m.current.balance, "the swapped HIVE is gone before the wallet reloads")
            m.useBalance()
            assertFalse(m.current.continueEnabled, "no second swap of the spent funds")
            // 1.000 HIVE came in meanwhile: once the chain has decided the swap, the read stands as read
            hiveLeft(w, "1")
            advance(keySettle - 10_000)
            assertEquals(0.0, m.current.balance, "not before the swap's transaction expired")
            advance(15_000)
            assertEquals(1.0, m.current.balance)
        } finally {
            m.close()
        }
    }

    @Test
    fun aReadThatShowsTheWholeSwapTakesItOffOnceAtOnce() = runTest {
        val w = world(this)
        val m = w.env.tradeModel("HIVE")
        try {
            swapAcceptedNow(w, m, amount = "3", left = "9.345")
            m.reset()
            assertEquals(9.345, m.current.balance!!, 0.0001, "12.345 less the 3 swapped, before any reload")
            // a pull to refresh, sent after the swap, reads 12.345 less the whole 3: that read has it
            w.env.wallet.refresh()
            advance(100)
            assertEquals(9.345, w.env.wallet.current.item("HIVE")?.liquid)
            assertEquals(9.345, m.current.balance!!, 0.0001, "not taken off that read again")
        } finally {
            m.close()
        }
    }

    @Test
    fun aTransferFromAnotherWalletNeverPassesForTheSwap() = runTest {
        val w = world(this)
        val m = w.env.tradeModel("HIVE")
        try {
            // the node accepted the swap of 3, then another wallet sent 3 HIVE away first: the chain reads 9.345 with
            // no order of the swap in the account's history yet
            swapAcceptedNow(w, m, amount = "3", left = "9.345")
            w.ordersInHistory = false
            m.reset()
            w.env.wallet.refresh()
            advance(100)
            assertEquals(6.345, m.current.balance!!, 0.0001, "the swap's 3 are still committed, whatever the balance dropped by")
            // the swap lands: its order is in the history and the balance down by it too
            w.ordersInHistory = true
            hiveLeft(w, "6.345")
            w.env.wallet.refresh()
            advance(100)
            assertEquals(6.345, m.current.balance!!, 0.0001, "a read with the swap's own order takes it off at once")
        } finally {
            m.close()
        }
    }

    @Test
    fun aSwapWhoseBlockReachesTheHistoryLateStillComesOffInSeconds() = runTest {
        val w = world(this)
        val m = w.env.tradeModel("HIVE")
        try {
            // the reload after the swap reads the balance down by it before its block reached the account's history
            swapAcceptedNow(w, m, amount = "3", left = "9.345")
            w.ordersInHistory = false
            m.reset()
            advance(3_500)
            assertEquals(6.345, m.current.balance!!, 0.0001, "no order on chain yet: still taken off")
            w.ordersInHistory = true
            advance(5_500)
            assertEquals(9.345, m.current.balance!!, 0.0001, "a short look finds the order, long before the swap's expiration")
        } finally {
            m.close()
        }
    }

    @Test
    fun aFailedLoadAmongTheShortLooksKeepsThemGoing() = runTest {
        val w = world(this)
        val m = w.env.tradeModel("HIVE")
        try {
            swapAcceptedNow(w, m, amount = "3", left = "9.345")
            w.ordersInHistory = false
            m.reset()
            advance(3_500)
            assertEquals(6.345, m.current.balance!!, 0.0001, "no order on chain yet: still taken off")
            // the next short look fails
            val portfolio = w.http.getValue("/wallet-api/portfolio-v2")
            w.http["/wallet-api/portfolio-v2"] = { HttpResult(503, "") }
            advance(5_500)
            w.http["/wallet-api/portfolio-v2"] = portfolio
            w.ordersInHistory = true
            advance(5_500)
            assertEquals(9.345, m.current.balance!!, 0.0001, "the look after the failed one finds the order within seconds")
        } finally {
            m.close()
        }
    }

    @Test
    fun aSwapAcceptedButNotInABlockStaysOffWhateverItsAccountReads() = runTest {
        val w = world(this)
        val m = w.env.tradeModel("HIVE")
        try {
            swapAcceptedNow(w, m, amount = "3", left = "9.345")
            m.reset()
            // in the node's mempool, or read from a server behind it: the old balance, well after the reload
            hiveLeft(w, "12.345")
            advance(keySettle - 10_000)
            assertEquals(12.345, w.env.wallet.current.item("HIVE")?.liquid, "the scheduled reload landed")
            assertEquals(9.345, m.current.balance!!, 0.0001, "accepted is not decided: the swap stays off")
            // it landed, and 1 HIVE came in
            hiveLeft(w, "10.345")
            advance(15_000)
            assertEquals(10.345, m.current.balance!!, 0.0001, "decided: the read stands as read")
        } finally {
            m.close()
        }
    }

    @Test
    fun aSwapThatNeverLandedIsOfferedAgainOnceItExpired() = runTest {
        val w = world(this)
        val m = w.env.tradeModel("HIVE")
        try {
            swapAcceptedNow(w, m, amount = "3", left = "12.345")
            m.reset()
            assertEquals(9.345, m.current.balance!!, 0.0001)
            // it expired unincluded (or its order was cancelled): the 3 HIVE never left, or came back
            advance(keySettle + 5_000)
            assertEquals(12.345, m.current.balance!!, 0.0001, "past its expiration the chain's balance stands")
        } finally {
            m.close()
        }
    }

    @Test
    fun aPhoneClockAheadOfTheChainKeepsTheSwapOffUntilTheChainPassesItsExpiration() = runTest {
        val w = world(this)
        val m = w.env.tradeModel("HIVE")
        try {
            // the phone runs 5 minutes fast: the swap's transaction is valid 6 minutes on chain
            swapAcceptedNow(w, m, amount = "3", left = "12.345", phoneAheadMillis = 5 * 60_000L)
            m.reset()
            advance(keySettle + 5_000)
            // by the phone's clock it expired; a pull to refresh asks the chain
            w.env.wallet.refresh()
            advance(100)
            assertEquals(9.345, m.current.balance!!, 0.0001, "the chain has not passed its expiration: still off")
            advance(5 * 60_000L)
            assertEquals(12.345, m.current.balance!!, 0.0001, "past it on the chain's clock: it never landed")
        } finally {
            m.close()
        }
    }

    @Test
    fun twoSwapsEachComeOffOnce() = runTest {
        val w = world(this)
        val m = w.env.tradeModel("HIVE")
        try {
            swapAcceptedNow(w, m, amount = "4", left = "8.345")
            m.reset()
            assertEquals(8.345, m.current.balance!!, 0.0001)
            advance(20_000)
            assertEquals(8.345, m.current.balance!!, 0.0001, "the reload after it read the 4 gone: off once")
            m.setAmount("2")
            m.next()
            m.confirm()
            hiveLeft(w, "6.345")
            untilAccepted(m)
            m.reset()
            assertEquals(6.345, m.current.balance!!, 0.0001, "the second off the read that has the first")
            advance(5_000)
            assertEquals(6.345, w.env.wallet.current.item("HIVE")?.liquid, "the reload after the second landed")
            assertEquals(6.345, m.current.balance!!, 0.0001, "each taken off once")
        } finally {
            m.close()
        }
    }

    @Test
    fun aReadWithOnlyTheFirstOfTwoQuickSwapsKeepsTheSecondOff() = runTest {
        val w = world(this)
        val m = w.env.tradeModel("HIVE")
        try {
            swapAcceptedNow(w, m, amount = "4", left = "8.345")
            m.reset()
            // the second goes out before any reload; the node then has only the first
            m.setAmount("2")
            m.next()
            m.confirm()
            untilAccepted(m)
            m.reset()
            assertEquals(6.345, m.current.balance!!, 0.0001)
            advance(5_000)
            assertEquals(8.345, w.env.wallet.current.item("HIVE")?.liquid, "the reloads landed")
            assertEquals(6.345, m.current.balance!!, 0.0001, "the first shown and gone, the second still off")
            hiveLeft(w, "6.345")
            w.env.wallet.refresh()
            advance(100)
            assertEquals(6.345, m.current.balance!!, 0.0001, "both shown: each off once")
        } finally {
            m.close()
        }
    }

    @Test
    fun aLaggingPortfolioNeverBringsTheSpentHiveBack() = runTest {
        val w = world(this)
        val m = w.env.tradeModel("HIVE")
        try {
            swapAcceptedNow(w, m, amount = "3", left = "9.345")
            m.reset()
            // decided, 0.155 came in; the portfolio still has neither
            w.chainHive = "9.5"
            portfolioReads(w, "12.345")
            advance(keySettle + 5_000)
            assertEquals(12.345, w.env.wallet.current.item("HIVE")?.liquid, "the portfolio still lags")
            assertEquals(9.5, m.current.balance!!, 0.0001, "the chain's balance, not the portfolio's")
        } finally {
            m.close()
        }
    }

    @Test
    fun aSwapScreenReopenedBeforeTheReloadStillTakesTheSwapOff() = runTest {
        val w = world(this)
        val m = w.env.tradeModel("HIVE")
        swapAcceptedNow(w, m, amount = "3", left = "9.345")
        // Done closes the screen; swap opens again before the wallet reloads
        m.close()
        val again = w.env.tradeModel("HIVE")
        try {
            again.start()
            advance(500)
            assertEquals(9.345, again.current.balance!!, 0.0001, "the new screen knows the swap the closed one sent")
            advance(5_000)
            // a deposit after the reload that showed the swap
            w.chainHive = "9.5"
            w.env.wallet.refresh()
            advance(100)
            assertEquals(9.5, again.current.balance!!, 0.0001, "and the reads after it are not reduced again")
        } finally {
            again.close()
        }
    }

    @Test
    fun aSwapThatEndsAfterItsScreenClosedStillComesOff() = runTest {
        val w = world(this)
        val m = w.env.tradeModel("HIVE")
        swapFormOpen(w, m)
        // the node holds its answer; the user leaves the screen meanwhile
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        w.gates["condenser_api.broadcast_transaction"] = gate
        m.setAmount("3")
        m.next()
        m.confirm()
        testScheduler.runCurrent()
        m.close()
        w.gates.remove("condenser_api.broadcast_transaction")
        gate.complete(Unit)
        advance(100)
        assertEquals(1, w.app.broadcasts().size, "the swap went out")
        val again = w.env.tradeModel("HIVE")
        try {
            again.start()
            advance(500)
            assertEquals(9.345, again.current.balance!!, 0.0001, "the swap no screen saw end is still off")
        } finally {
            again.close()
        }
    }

    @Test
    fun aSwapWhoseOutcomeIsUnknownStaysOffAsLongAsItCouldLand() = runTest {
        val w = world(this)
        val m = w.env.tradeModel("HIVE")
        try {
            swapFormOpen(w, m)
            // every node may have taken it and none says: the send ends unconfirmed after its checks
            w.broadcastAnswer = { HttpResult(502, "") }
            m.setAmount("3")
            m.next()
            m.confirm()
            advance(WalletSends.CHECK_BOUND_MILLIS - 10_000)
            repeat(400) { if (m.current.phase !is SendPhase.Unconfirmed) advance(500) }
            assertIs<SendPhase.Unconfirmed>(m.current.phase)
            assertEquals(9.345, m.current.balance!!, 0.0001, "its own form takes it off as the outcome lands")
            m.close()
            val again = w.env.tradeModel("HIVE")
            try {
                again.start()
                advance(500)
                assertEquals(9.345, again.current.balance!!, 0.0001, "it may have landed: off")
                advance(30 * 60_000L)
                assertEquals(9.345, again.current.balance!!, 0.0001, "a transaction may live an hour")
                advance(40 * 60_000L)
                assertEquals(12.345, again.current.balance!!, 0.0001, "past any lifetime the chain's balance stands")
            } finally {
                again.close()
            }
        } finally {
            m.close()
        }
    }

    @Test
    fun aRefusedSwapIsNeverTakenOff() = runTest {
        val w = world(this)
        val m = w.env.tradeModel("HIVE")
        try {
            swapFormOpen(w, m)
            w.broadcastAnswer = { FakeTransport.error(it, 10, "Assert Exception: insufficient balance") }
            m.setAmount("3")
            m.next()
            m.confirm()
            advance(2_000)
            assertIs<TradePrompt.Alert>(m.current.prompt, "the chain refused it")
            assertEquals(12.345, m.current.balance!!, 0.0001, "nothing left the wallet")
        } finally {
            m.close()
        }
    }

    @Test
    fun anEarlierReadInFlightLeavesTheSwapOff() = runTest {
        val w = world(this)
        val m = w.env.tradeModel("HIVE")
        try {
            swapFormOpen(w, m)
            // a pull to refresh is in flight when the swap goes out; it reads a 3 HIVE transfer sent elsewhere
            val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            w.gates["condenser_api.get_accounts"] = gate
            hiveLeft(w, "9.345")
            w.env.wallet.refresh()
            testScheduler.runCurrent()
            m.setAmount("3")
            m.next()
            m.confirm()
            untilAccepted(m)
            m.reset()
            assertEquals(9.345, m.current.balance!!, 0.0001)
            w.gates.remove("condenser_api.get_accounts")
            gate.complete(Unit)
            advance(500)
            assertEquals(9.345, w.env.wallet.current.item("HIVE")?.liquid, "the earlier read landed")
            assertEquals(6.345, m.current.balance!!, 0.0001, "that read cannot have the swap, even one 3 HIVE lower")
        } finally {
            m.close()
        }
    }

    @Test
    fun aReadThatLandsBeforeTheSwapIsAcceptedNeverTakesItOffForGood() = runTest {
        val w = world(this)
        val m = w.env.tradeModel("HIVE")
        try {
            swapFormOpen(w, m)
            // the node holds its answer; meanwhile a reload reads the sale already on the chain
            val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            w.gates["condenser_api.broadcast_transaction"] = gate
            m.setAmount("3")
            m.next()
            m.confirm()
            testScheduler.runCurrent()
            hiveLeft(w, "9.345")
            w.env.wallet.refresh()
            advance(100)
            assertEquals(9.345, w.env.wallet.current.item("HIVE")?.liquid)
            w.gates.remove("condenser_api.broadcast_transaction")
            gate.complete(Unit)
            untilAccepted(m)
            m.reset()
            assertEquals(6.345, m.current.balance!!, 0.0001)
            w.chainHive = "9.5"
            advance(keySettle + 5_000)
            assertEquals(9.5, m.current.balance!!, 0.0001, "taken off once, not twice for good")
        } finally {
            m.close()
        }
    }

    @Test
    fun aFailedChainReadKeepsTheLastOneAndSettlesNothing() = runTest {
        val w = world(this)
        val m = w.env.tradeModel("HIVE")
        try {
            // not in a block yet when the reload reads the account
            swapAcceptedNow(w, m, amount = "3", left = "12.345")
            m.reset()
            advance(5_000)
            assertEquals(9.345, m.current.balance!!, 0.0001, "the reload's read, the swap off it")
            // account reads fail from now on; the portfolio has something else
            w.rpc["condenser_api.get_accounts"] = { "[]" }
            portfolioReads(w, "12.5")
            advance(keySettle * 3)
            assertEquals(12.5, w.env.wallet.current.item("HIVE")?.liquid, "reloads landed, their account reads failed")
            assertEquals(9.345, m.current.balance!!, 0.0001, "the last chain read stands and no read settled the swap")
        } finally {
            m.close()
        }
    }

    @Test
    fun aSwapSignedElsewhereStaysOffAsLongAsItCouldLand() = runTest {
        val w = world(this)
        clocks(w)
        w.env.wallet.start()
        advance(1_000)
        w.env.wallet.spent(WalletWorld.USER, "HIVE", 3.0, keySigned = false)
        // not in a block yet, and never will be
        w.env.wallet.refresh()
        advance(100)
        assertEquals(9.345, w.env.wallet.available("HIVE")!!, 0.0001, "its expiration is the signer's: up to an hour")
        advance(50 * 60_000L)
        assertEquals(9.345, w.env.wallet.available("HIVE")!!, 0.0001)
        advance(15 * 60_000L)
        assertEquals(12.345, w.env.wallet.available("HIVE")!!, 0.0001, "past an hour of chain time it is decided")
    }

    @Test
    fun aSwapWhoseHiveAuthPromptClosedWhileTheWalletWaitsStaysOffForTheHour() = runTest {
        val w = world(this)
        val m = w.env.tradeModel("HIVE")
        try {
            com.ecency.core.secure.KeyVault(w.app.store).save(
                com.ecency.core.secure.VaultAccount(
                    WalletWorld.USER, com.ecency.core.secure.AuthType.HIVE_AUTH, hiveAuthKey = "3f0c2e9a-1b7d-4c55-9e2a-6d8f0b1c2a3e",
                    hiveAuthToken = "has-token", hiveAuthExpiry = TestApp.NOW + 60_000_000, accessToken = "access-${WalletWorld.USER}",
                ),
            )
            swapFormOpen(w, m)
            w.app.relay.autoApproveSign = false
            m.setAmount("3")
            m.next()
            m.confirm()
            repeat(10) { testScheduler.runCurrent() }
            assertEquals(HiveAuthStep.WAITING, assertIs<SigningPrompt.HiveAuthBroadcast>(w.env.signing.current.prompt).step)
            // closed while the wallet app still holds the request: it can approve it until it expires
            w.env.signing.cancel()
            advance(100)
            // not "nothing was sent": check the wallet, with the form blocked (#3703)
            assertEquals(com.ecency.core.api.broadcast.BroadcastException.UNDECIDED_MESSAGE, (m.current.phase as? SendPhase.Unconfirmed)?.message)
            assertFalse(m.current.continueEnabled)
            assertEquals(9.345, w.env.wallet.available("HIVE")!!, 0.0001, "the swap may still land")
            advance(65 * 60_000L)
            assertEquals(9.345, w.env.wallet.available("HIVE")!!, 0.0001, "the wallet app may approve it later: an hour more")
            advance(60 * 60_000L)
            assertEquals(12.345, w.env.wallet.available("HIVE")!!, 0.0001, "past both hours of chain time it is decided")
        } finally {
            m.close()
        }
    }

    /** The app quits ([w]'s environment stops) and launches again on the same device. */
    private fun TestScope.relaunched(w: WalletWorld, m: TradeModel): WalletWorld {
        advance(100)
        m.close()
        w.env.wallet.close()
        val again = WalletWorld(this, store = w.app.store)
        clocks(again)
        again.env.wallet.start()
        advance(1_000)
        return again
    }

    @Test
    fun aSwapPendingAtARestartStillComesOffUntilItExpires() = runTest {
        val w = world(this)
        val m = w.env.tradeModel("HIVE")
        // accepted; the node read after it does not have it yet
        swapAcceptedNow(w, m, amount = "3", left = "12.345")
        val again = relaunched(w, m)
        assertEquals(9.345, again.env.wallet.available("HIVE")!!, 0.0001, "the first read after the restart lacks the swap: still taken off")
        advance(keySettle)
        assertEquals(12.345, again.env.wallet.available("HIVE")!!, 0.0001, "past its signed expiration the chain decided it")
    }

    @Test
    fun anAccountThatLeftTakesItsPendingSwapsWithIt() = runTest {
        val w = world(this)
        val m = w.env.tradeModel("HIVE")
        swapAcceptedNow(w, m, amount = "3", left = "12.345")
        w.env.accountsLeft(listOf(WalletWorld.USER), forget = true) {}
        val again = relaunched(w, m)
        assertEquals(12.345, again.env.wallet.available("HIVE")!!, 0.0001, "nothing of the account left behind")
    }

    @Test
    fun aSavedSwapOlderThanAnyTransactionCanLiveIsDropped() = runTest {
        val w = world(this)
        clocks(w)
        val chainNow = TestApp.NOW + testScheduler.currentTime
        // the latest it could land, by the chain's time, is long past: the first load settles it
        val old = StoredSwap(WalletWorld.USER, "HIVE", 3.0, chainNow - 3 * 3_600_000L, null, "action-old", null, latestBy = chainNow - 2 * 3_600_000L)
        val fresh = StoredSwap(WalletWorld.USER, "HIVE", 1.0, chainNow - 60_000L, null, "action-fresh", null, latestBy = chainNow + 3_540_000L)
        w.app.store.putString("wallet.pendingSwaps", StoredSwap.encode(listOf(old, fresh)))
        w.env.wallet.start()
        advance(1_000)
        assertEquals(11.345, w.env.wallet.available("HIVE")!!, 0.0001, "only the recent one is still pending")
    }

    @Test
    fun aSwapSignedElsewhereSavedLongAgoIsSettledByTheChainAtTheNextLaunch() = runTest {
        val w = world(this)
        clocks(w)
        w.env.wallet.start()
        advance(1_000)
        w.env.wallet.spent(WalletWorld.USER, "HIVE", 3.0, keySigned = false, actionId = "long-ago")
        advance(100)
        w.env.wallet.close()
        // the app comes back two and a half hours later by the chain's clock: past the latest it could land
        advance(2 * 3_600_000L + 30 * 60_000L)
        val again = WalletWorld(this, store = w.app.store)
        clocks(again)
        again.env.wallet.start()
        advance(1_000)
        assertEquals(12.345, again.env.wallet.available("HIVE")!!, 0.0001, "decided long ago, not given a new hour")
    }

    @Test
    fun aPhoneClockSetBackBeforeASwapNeverShortensItsBound() = runTest {
        val w = world(this)
        clocks(w)
        w.env.wallet.start()
        advance(1_000)
        // three hours pass with no chain read; the phone's clock is set back by as much meanwhile
        advance(3 * 3_600_000L)
        w.app.clock = { TestApp.NOW + 1_000 }
        w.env.wallet.spent(WalletWorld.USER, "HIVE", 3.0, keySigned = false, actionId = "after-a-step-back")
        advance(100)
        w.env.wallet.close()
        val again = WalletWorld(this, store = w.app.store)
        clocks(again)
        again.env.wallet.start()
        advance(1_000)
        assertEquals(9.345, again.env.wallet.available("HIVE")!!, 0.0001, "the three hours count: it can still land")
    }

    @Test
    fun aPhoneClockSetBackAfterASwapStillLetsTheNextLoadsBoundIt() = runTest {
        val w = world(this)
        clocks(w)
        w.env.wallet.start()
        advance(1_000)
        w.env.wallet.spent(WalletWorld.USER, "HIVE", 3.0, keySigned = false, actionId = "then-a-step-back")
        advance(100)
        // the phone's clock is set back two hours just after: every later load reads as sent before the swap
        w.app.clock = { TestApp.NOW + testScheduler.currentTime - 2 * 3_600_000L }
        w.env.wallet.refresh()
        advance(1_000)
        assertEquals(9.345, w.env.wallet.available("HIVE")!!, 0.0001, "it can still land")
        advance(WalletModel.MAX_TRANSACTION_LIFETIME_MILLIS + WalletModel.NODE_LAG_MILLIS + 30_000)
        assertEquals(12.345, w.env.wallet.available("HIVE")!!, 0.0001, "settled once the chain passed its hour")
    }

    @Test
    fun aSwapSignedElsewhereStaysPendingAcrossAPhoneClockJump() = runTest {
        val w = world(this)
        clocks(w)
        w.env.wallet.start()
        advance(1_000)
        // signed elsewhere, its expiration unknown; the app quits before any load bounds it
        w.env.wallet.spent(WalletWorld.USER, "HIVE", 3.0, keySigned = false, actionId = "elsewhere")
        advance(100)
        w.env.wallet.close()
        // the phone's clock jumps three hours ahead while the app is closed
        val again = WalletWorld(this, store = w.app.store)
        clocks(again, phoneAheadMillis = 3 * 3_600_000L)
        again.env.wallet.start()
        advance(1_000)
        assertEquals(9.345, again.env.wallet.available("HIVE")!!, 0.0001, "the chain's time says it can still land")
        advance(WalletModel.MAX_TRANSACTION_LIFETIME_MILLIS + WalletModel.NODE_LAG_MILLIS + 10_000)
        assertEquals(12.345, again.env.wallet.available("HIVE")!!, 0.0001, "settled once the chain passed the latest it could land")
    }

    @Test
    fun aSwapSavedWithTheClockAheadStillGetsItsHourAfterARestart() = runTest {
        val w = world(this)
        clocks(w)
        // signed elsewhere while the phone's clock ran 5 hours ahead, corrected since
        val ahead = StoredSwap(WalletWorld.USER, "HIVE", 1.0, w.app.clock() + 5 * 3_600_000L, null, "action-ahead", null)
        w.app.store.putString("wallet.pendingSwaps", StoredSwap.encode(listOf(ahead)))
        w.env.wallet.start()
        advance(1_000)
        assertEquals(11.345, w.env.wallet.available("HIVE")!!, 0.0001)
        advance(WalletModel.MAX_TRANSACTION_LIFETIME_MILLIS + WalletModel.NODE_LAG_MILLIS + 10_000)
        assertEquals(12.345, w.env.wallet.available("HIVE")!!, 0.0001, "an hour from the first load after the restart, not from the old clock")
    }

    @Test
    fun aHiveAuthSwapWaitingAtLogoutIsNotSavedForTheAccountThatLeft() = runTest {
        val w = world(this)
        val m = w.env.tradeModel("HIVE")
        com.ecency.core.secure.KeyVault(w.app.store).save(
            com.ecency.core.secure.VaultAccount(
                WalletWorld.USER, com.ecency.core.secure.AuthType.HIVE_AUTH, hiveAuthKey = "3f0c2e9a-1b7d-4c55-9e2a-6d8f0b1c2a3e",
                hiveAuthToken = "has-token", hiveAuthExpiry = TestApp.NOW + 60_000_000, accessToken = "access-${WalletWorld.USER}",
            ),
        )
        swapFormOpen(w, m)
        w.app.relay.autoApproveSign = false
        m.setAmount("3")
        m.next()
        m.confirm()
        repeat(10) { testScheduler.runCurrent() }
        assertEquals(HiveAuthStep.WAITING, assertIs<SigningPrompt.HiveAuthBroadcast>(w.env.signing.current.prompt).step)
        // logging out closes the prompt: the send may still land, but its account left
        launch { w.env.session.logout(WalletWorld.USER) }
        advance(1_000)
        val again = relaunched(w, m)
        assertEquals(12.345, again.env.wallet.available("HIVE")!!, 0.0001, "nothing of the account that left came back")
    }

    @Test
    fun aLoadOtherThanTheFirstStillWaitsForTheSavedSwaps() = runTest {
        val w = world(this)
        clocks(w)
        w.app.store.putString("wallet.pendingSwaps", StoredSwap.encode(listOf(StoredSwap(WalletWorld.USER, "HIVE", 1.0, w.app.clock() - 60_000L, null, "action-1", null))))
        // a refresh, not start(), is the first to read the wallet
        w.env.wallet.refresh()
        advance(1_000)
        assertEquals(11.345, w.env.wallet.available("HIVE")!!, 0.0001, "the saved swap is off the first balance read")
    }

    @Test
    fun aSavedSwapWithAKnownExpirationOutlivesAPhoneClockJump() = runTest {
        val w = world(this)
        clocks(w, phoneAheadMillis = 3 * 3_600_000L)
        // signed here a minute ago by the chain's clock; the phone's clock has since jumped three hours ahead
        val chainNow = TestApp.NOW + testScheduler.currentTime
        val saved = StoredSwap(WalletWorld.USER, "HIVE", 1.0, chainNow - 60_000L, chainNow + 60_000L, "action-1", null)
        w.app.store.putString("wallet.pendingSwaps", StoredSwap.encode(listOf(saved)))
        w.env.wallet.start()
        advance(1_000)
        assertEquals(11.345, w.env.wallet.available("HIVE")!!, 0.0001, "still pending by the chain's time")
        advance(60_000L + WalletModel.NODE_LAG_MILLIS + 10_000)
        assertEquals(12.345, w.env.wallet.available("HIVE")!!, 0.0001, "settled once the chain passed it")
    }

    @Test
    fun aSavedSwapReadThatFailsIsTriedAgainNotTakenAsNone() = runTest {
        val w = world(this)
        clocks(w)
        w.app.store.putString("wallet.pendingSwaps", StoredSwap.encode(listOf(StoredSwap(WalletWorld.USER, "HIVE", 1.0, w.app.clock() - 60_000L, null, "action-1", null))))
        w.app.store.failingReads["wallet.pendingSwaps"] = com.ecency.core.secure.SecureStoreException.Unavailable(-1)
        w.env.wallet.start()
        advance(1_000)
        assertNull(w.env.wallet.available("HIVE"), "no balance while the saved swaps cannot be read")
        w.app.store.failingReads.clear()
        w.env.wallet.refresh()
        advance(1_000)
        assertEquals(11.345, w.env.wallet.available("HIVE")!!, 0.0001)
    }

    @Test
    fun anAccountThatLeftRecordsNoSwapFromALateOutcome() = runTest {
        val w = world(this)
        clocks(w)
        w.env.wallet.start()
        advance(1_000)
        w.env.wallet.forgetSwaps(listOf(WalletWorld.USER))
        // its send's outcome arrives after it left
        w.env.wallet.spent(WalletWorld.USER, "HIVE", 3.0, keySigned = false, actionId = "late")
        advance(100)
        assertEquals(12.345, w.env.wallet.available("HIVE")!!, 0.0001)
        val again = WalletWorld(this, store = w.app.store)
        clocks(again)
        again.env.wallet.start()
        advance(1_000)
        assertEquals(12.345, again.env.wallet.available("HIVE")!!, 0.0001, "nothing saved for it either")
    }

    @Test
    fun aSwapRecordedJustBeforeTheWalletClosesIsStillSaved() = runTest {
        val w = world(this)
        clocks(w)
        w.env.wallet.start()
        advance(1_000)
        w.env.wallet.spent(WalletWorld.USER, "HIVE", 3.0, keySigned = false, actionId = "just-now")
        // closed before its write ran
        w.env.wallet.close()
        advance(100)
        val again = WalletWorld(this, store = w.app.store)
        clocks(again)
        again.env.wallet.start()
        advance(1_000)
        assertEquals(9.345, again.env.wallet.available("HIVE")!!, 0.0001)
    }

    @Test
    fun aSavedSwapReadsBackAsItWasAndSkipsWhatIsNotOne() {
        val s = StoredSwap(WalletWorld.USER, "HBD", 1.5, 1_000L, 2_000L, "action-1", 912345678L, latestBy = 3_000L, lateApproval = true)
        assertEquals(listOf(s), StoredSwap.decode(StoredSwap.encode(listOf(s))))
        val bad = """[{"account":"${WalletWorld.USER}","symbol":"BTC","amount":1,"at":1},{"account":"${WalletWorld.USER}","symbol":"HIVE","amount":"1","at":1},{"symbol":"HIVE","amount":1,"at":1},7]"""
        assertEquals(emptyList(), StoredSwap.decode(bad))
        assertEquals(emptyList(), StoredSwap.decode("not json"))
    }

    @Test
    fun aLoadSentBeforeASwapNeverStartsItsHour() = runTest {
        val w = world(this)
        clocks(w)
        w.env.wallet.start()
        advance(1_000)
        // a load goes out, its account read held; the swap is accepted 8 s on; the read lands 9 s on (inside one attempt's 10 s)
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        w.gates["condenser_api.get_accounts"] = gate
        w.env.wallet.refresh()
        testScheduler.runCurrent()
        advance(8_000)
        val swapAt = testScheduler.currentTime
        w.env.wallet.spent(WalletWorld.USER, "HIVE", 3.0, keySigned = false)
        advance(1_000)
        w.gates.remove("condenser_api.get_accounts")
        gate.complete(Unit)
        advance(100)
        // accepted by the time it was recorded: it lands within the hour from then, and leaves the node lag after
        val due = swapAt + 3_600_000L + WalletModel.NODE_LAG_MILLIS
        advance(due - 5_000L - testScheduler.currentTime)
        // a refresh then (pull to refresh) reads a head past the read's own hour, but not past the swap's
        w.env.wallet.refresh()
        advance(100)
        assertEquals(9.345, w.env.wallet.available("HIVE")!!, 0.0001, "the hour runs from the swap, not from the read sent before it")
        // that refresh booked the next look a node lag on
        advance(WalletModel.NODE_LAG_MILLIS + 5_000L)
        assertEquals(12.345, w.env.wallet.available("HIVE")!!, 0.0001)
    }

    @Test
    fun aFailedReadStillBooksTheNextLook() = runTest {
        val w = world(this)
        clocks(w)
        w.env.wallet.start()
        advance(1_000)
        w.env.wallet.spent(WalletWorld.USER, "HIVE", 3.0, keySigned = true)
        // the first load after the swap fails its account read; nothing else reloads the wallet
        val accounts = w.rpc.getValue("condenser_api.get_accounts")
        w.rpc["condenser_api.get_accounts"] = { "[]" }
        w.env.wallet.refresh()
        advance(25_000)
        assertEquals(9.345, w.env.wallet.available("HIVE")!!, 0.0001)
        w.rpc["condenser_api.get_accounts"] = accounts
        advance(keySettle + 60_000)
        assertEquals(12.345, w.env.wallet.available("HIVE")!!, 0.0001, "a later look settled it")
    }

    @Test
    fun anUndecidedSwapIsStillSettledWhenReadsFailForItsWholeTwoHours() = runTest {
        val w = world(this)
        clocks(w)
        w.env.wallet.start()
        advance(1_000)
        w.env.wallet.spent(WalletWorld.USER, "HIVE", 3.0, keySigned = false, undecided = true)
        // every account read fails past the swap's two hours; nothing else reloads the wallet
        val accounts = w.rpc.getValue("condenser_api.get_accounts")
        w.rpc["condenser_api.get_accounts"] = { "[]" }
        w.env.wallet.refresh()
        advance(2 * WalletModel.MAX_TRANSACTION_LIFETIME_MILLIS + 10 * 60_000L)
        assertEquals(9.345, w.env.wallet.available("HIVE")!!, 0.0001)
        w.rpc["condenser_api.get_accounts"] = accounts
        advance(WalletModel.NODE_LAG_MILLIS + 5_000)
        assertEquals(12.345, w.env.wallet.available("HIVE")!!, 0.0001, "the looks went on until the chain decided it")
    }

    @Test
    fun aStuckNodeAfterASwapSettledNeverBringsItBack() = runTest {
        val w = world(this)
        val m = w.env.tradeModel("HIVE")
        try {
            swapAcceptedNow(w, m, amount = "3", left = "9.345")
            m.reset()
            advance(keySettle + 5_000)
            assertEquals(9.345, m.current.balance!!, 0.0001, "settled")
            // a node stuck ten minutes back answers the next load: no swap there, and nothing left to take off
            val stuck = TestApp.NOW + testScheduler.currentTime - 10 * 60_000L
            w.chainClock = { stuck }
            hiveLeft(w, "12.345")
            w.env.wallet.refresh()
            advance(100)
            assertEquals(12.345, w.env.wallet.current.item("HIVE")?.liquid, "the load landed")
            assertEquals(9.345, m.current.balance!!, 0.0001, "a read behind the last never moves the chain read back")
        } finally {
            m.close()
        }
    }

    @Test
    fun aReadWithoutTheChainsTimeIsSetAside() = runTest {
        val w = world(this)
        val m = w.env.tradeModel("HIVE")
        try {
            swapAcceptedNow(w, m, amount = "3", left = "9.345")
            m.reset()
            advance(keySettle + 5_000)
            assertEquals(9.345, m.current.balance!!, 0.0001, "settled")
            // the time read never answers; the account read comes from a node without the swap
            val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            w.gates["condenser_api.get_dynamic_global_properties"] = gate
            hiveLeft(w, "12.345")
            w.env.wallet.refresh()
            advance(60_000)
            assertEquals(12.345, w.env.wallet.current.item("HIVE")?.liquid, "the load landed")
            assertEquals(9.345, m.current.balance!!, 0.0001, "an account read with no chain time to place it is set aside")
            w.gates.remove("condenser_api.get_dynamic_global_properties")
            gate.complete(Unit)
        } finally {
            m.close()
        }
    }

    @Test
    fun aFailedPortfolioReadStillBooksTheNextLook() = runTest {
        val w = world(this)
        val m = w.env.tradeModel("HIVE")
        try {
            // never landed; the portfolio fails at every reload for a while
            swapAcceptedNow(w, m, amount = "3", left = "12.345")
            m.reset()
            val portfolio = w.http.getValue("/wallet-api/portfolio-v2")
            w.http["/wallet-api/portfolio-v2"] = { HttpResult(503, "") }
            advance(30_000)
            assertEquals(9.345, m.current.balance!!, 0.0001)
            w.http["/wallet-api/portfolio-v2"] = portfolio
            advance(keySettle + WalletModel.NODE_LAG_MILLIS * 2)
            assertEquals(12.345, m.current.balance!!, 0.0001, "a later look, booked by the failed one, settled it")
        } finally {
            m.close()
        }
    }

    @Test
    fun aSendSinceTheLastReadKeepsTheSwapOffUntilItExpires() = runTest {
        val w = world(this)
        val m = w.env.tradeModel("HIVE")
        try {
            swapFormOpen(w, m)
            // 3 HIVE sent from another screen after the last read, then a swap of 3
            val transfer = com.ecency.core.api.broadcast.WalletOps.ops(listOf(com.ecency.core.api.broadcast.WalletOps.transfer(WalletWorld.USER, "spike-bob", "3.000 HIVE", "")))
            w.env.signing.broadcast(WalletWorld.USER, transfer, com.ecency.core.hive.KeyRole.ACTIVE, w.env.idempotencyKey())
            advance(100)
            m.setAmount("3")
            m.next()
            m.confirm()
            // the swap is not in a block yet: the reload reads the transfer only
            hiveLeft(w, "9.345")
            untilAccepted(m)
            m.reset()
            advance(5_000)
            assertEquals(9.345, w.env.wallet.current.item("HIVE")?.liquid, "the reload landed")
            assertEquals(6.345, m.current.balance!!, 0.0001, "the transfer's 3 are not the swap's: it stays off")
        } finally {
            m.close()
        }
    }

    @Test
    fun aSendAfterTheSwapNeverPassesForIt() = runTest {
        val w = world(this)
        val m = w.env.tradeModel("HIVE")
        try {
            // the swap, not in a block yet; then 3 HIVE sent from another screen, which lands first
            swapAcceptedNow(w, m, amount = "3", left = "12.345")
            m.reset()
            val transfer = com.ecency.core.api.broadcast.WalletOps.ops(listOf(com.ecency.core.api.broadcast.WalletOps.transfer(WalletWorld.USER, "spike-bob", "3.000 HIVE", "")))
            w.env.signing.broadcast(WalletWorld.USER, transfer, com.ecency.core.hive.KeyRole.ACTIVE, w.env.idempotencyKey())
            hiveLeft(w, "9.345")
            w.env.wallet.refresh()
            advance(100)
            assertEquals(9.345, w.env.wallet.current.item("HIVE")?.liquid, "the read has the transfer")
            assertEquals(6.345, m.current.balance!!, 0.0001, "the transfer's 3 are not the swap's: it stays off")
        } finally {
            m.close()
        }
    }

    @Test
    fun aPhoneClockSteppedBackBeforeDoneStillWaitsForTheSignedExpiration() = runTest {
        val w = world(this)
        val m = w.env.tradeModel("HIVE")
        try {
            swapFormOpen(w, m)
            // signed now; the node holds its answer while the phone's clock is set back 5 minutes
            val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            w.gates["condenser_api.broadcast_transaction"] = gate
            m.setAmount("3")
            m.next()
            m.confirm()
            testScheduler.runCurrent()
            w.app.clock = { TestApp.NOW + testScheduler.currentTime - 5 * 60_000L }
            w.gates.remove("condenser_api.broadcast_transaction")
            gate.complete(Unit)
            untilAccepted(m)
            m.reset()
            // not in a block yet when the reload reads
            advance(5_000)
            assertEquals(12.345, w.env.wallet.current.item("HIVE")?.liquid, "the reload landed")
            assertEquals(9.345, m.current.balance!!, 0.0001, "its signed expiration, a minute on, has not passed")
            advance(keySettle + 5_000)
            assertEquals(12.345, m.current.balance!!, 0.0001, "past it on the chain: it never landed")
        } finally {
            m.close()
        }
    }

    @Test
    fun anHbdSwapComesOffTheHbdBalanceOnly() = runTest {
        val w = world(this)
        clocks(w)
        w.env.wallet.start()
        advance(1_000)
        w.env.wallet.spent(WalletWorld.USER, "HBD", 3.0, keySigned = true)
        assertEquals(2.0, w.env.wallet.available("HBD")!!, 0.0001, "5.000 HBD on the chain less the 3 sold")
        assertEquals(12.345, w.env.wallet.available("HIVE")!!, 0.0001)
    }

    @Test
    fun anotherAccountsSwapNeverComesOffThisOne() = runTest {
        val w = world(this)
        clocks(w)
        w.env.wallet.start()
        advance(1_000)
        w.env.wallet.spent("someone-else", "HIVE", 3.0, keySigned = true)
        assertEquals(12.345, w.env.wallet.available("HIVE")!!, 0.0001)
    }

    @Test
    fun anEarlierSwapsLateOutcomeNeverLandsOnANewForm() = runTest {
        val w = world(this)
        val m = w.env.tradeModel("HIVE")
        try {
            swapAcceptedNow(w, m)
            m.reset()
            testScheduler.advanceTimeBy(10_000)
            testScheduler.runCurrent()
            assertNull(m.current.outcome)
            assertFalse(m.current.finished)
        } finally {
            m.close()
        }
    }

    @Test
    fun newSwapNeverClearsALiveForm() = runTest {
        val w = world(this)
        val m = w.env.tradeModel("HIVE")
        try {
            w.rpc["condenser_api.get_order_book"] = { """{"bids":[{"created":"x","hbd":25000,"hive":100000,"order_price":{"base":"x","quote":"y"},"real_price":"0.25000000"}],"asks":[{"created":"x","hbd":26000,"hive":100000,"real_price":"0.26000000"}]}""" }
            w.rpc["condenser_api.get_ticker"] = { """{"latest":"0.25","lowest_ask":"0.26","highest_bid":"0.25"}""" }
            w.rpc["condenser_api.get_open_orders"] = { "[]" }
            w.env.wallet.start()
            m.start()
            testScheduler.advanceTimeBy(1_000)
            m.setAmount("2")
            m.next()
            m.confirm()
            val sending = m.current
            assertEquals(SendPhase.Sending, sending.phase)
            m.reset()
            assertEquals("2", m.current.fromAmount)
            assertEquals(sending.actionId, m.current.actionId, "a send in flight keeps its form")
            assertEquals(SendPhase.Sending, m.current.phase)
        } finally {
            m.close()
        }
    }

    // ---- redeem ----

    @Test
    fun promotingNeedsAnExistingPostAndEnoughPoints() = runTest {
        val w = world(this)
        w.http["/private-api/points"] = { HttpResult(200, """{"points":"400.000","unclaimed_points":"0"}""") }
        var exists = false
        w.rpc["bridge.get_post"] = { if (exists) """{"post_id":1,"author":"spike-author","permlink":"p","title":"t","body":"b","category":"c","json_metadata":{},"created":"2026-10-01T00:00:00","updated":"2026-10-01T00:00:00","depth":0,"children":0,"net_rshares":0,"author_reputation":25,"stats":{},"active_votes":[],"payout":0,"pending_payout_value":"0.000 HBD","author_payout_value":"0.000 HBD","curator_payout_value":"0.000 HBD","promoted":"0.000 HBD","replies":[],"beneficiaries":[],"max_accepted_payout":"1000000.000 HBD","percent_hbd":10000,"url":"/c/@spike-author/p"}""" else "null" }
        val m = w.env.redeemModel(RedeemKind.PROMOTE, "spike-author/p")
        m.start()
        testScheduler.advanceUntilIdle()
        assertEquals(1, m.current.days)
        assertEquals("${com.ecency.core.l10n.LocaleFormat.toFixed(150.0, 0)} Points", m.current.priceText) // display, in the app language
        m.setDays(7)
        assertTrue(m.current.insufficient) // 500 > 400
        assertFalse(m.current.enabled)
        m.setDays(3)
        m.next()
        assertEquals(TradePrompt.Confirm(RedeemCopy.PROMOTE_INFO), m.current.prompt)
        m.confirm()
        testScheduler.advanceUntilIdle()
        assertEquals(TradePrompt.Alert(WalletCopy.FAIL, RedeemCopy.NOT_EXISTING_POST), m.current.prompt)
        assertTrue(w.app.broadcasts().isEmpty())
        exists = true
        m.dismissPrompt(); m.next(); m.confirm()
        testScheduler.advanceUntilIdle()
        val op = w.broadcastOps().single()[1].jsonObject
        assertEquals("ecency_promote", op["id"]!!.jsonPrimitive.content)
        assertEquals("""{"user":"spike-voter","author":"spike-author","permlink":"p","duration":3}""", op["json"]!!.jsonPrimitive.content)
    }

    /** The post is read before the send: asked for again meanwhile, one promotion is paid for. */
    @Test
    fun aPromotionIsUnderWayWhileItsPostIsRead() = runTest {
        val w = world(this)
        w.http["/private-api/points"] = { HttpResult(200, """{"points":"400.000","unclaimed_points":"0"}""") }
        w.rpc["bridge.get_post"] = { """{"author":"spike-author","permlink":"p","title":"t","body":"b","category":"c","json_metadata":{},"created":"2026-10-01T00:00:00"}""" }
        val m = w.env.redeemModel(RedeemKind.PROMOTE, "spike-author/p")
        m.start()
        testScheduler.advanceUntilIdle()
        val read = kotlinx.coroutines.CompletableDeferred<Unit>()
        listOf("bridge.get_post", "bridge.get_post_v2").forEach { w.gates[it] = read }
        m.next(); m.confirm()
        testScheduler.runCurrent()
        assertTrue(m.current.busy)
        m.next()
        assertNull(m.current.prompt, "nothing to confirm a second time")
        read.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertEquals(1, w.broadcastOps().size)
    }

    @Test
    fun aPromotionWhosePostCouldNotBeReadSaysSoAndCanBeTriedAgain() = runTest {
        val w = world(this)
        w.http["/private-api/points"] = { HttpResult(200, """{"points":"400.000","unclaimed_points":"0"}""") }
        val m = w.env.redeemModel(RedeemKind.PROMOTE, "spike-author/p")
        m.start()
        testScheduler.advanceUntilIdle()
        m.next(); m.confirm() // no node answers
        testScheduler.advanceUntilIdle()
        val alert = assertIs<TradePrompt.Alert>(m.current.prompt)
        assertNotEquals(RedeemCopy.NOT_EXISTING_POST, alert.message)
        m.dismissPrompt()
        assertTrue(m.current.enabled)
    }

    /**
     * User report (RN promoteView Autocomplete, SDK getSearchPathQueryOptions): typing a post's `author/` asks the
     * search API for the paths that start with it, after a half-second pause and from 3 characters; a tap takes one.
     */
    @Test
    fun promotingSuggestsThePathsOfWhatIsTyped() = runTest {
        val w = world(this)
        val asked = mutableListOf<String>()
        w.http["/search-api/search-path"] = { req ->
            asked += req.body.orEmpty()
            HttpResult(200, (1..12).joinToString(",", "[", "]") { "\"spike-author/post-$it\"" })
        }
        val m = w.env.redeemModel(RedeemKind.PROMOTE, "")
        m.start()
        testScheduler.advanceUntilIdle()
        m.setPermlink("sp")
        testScheduler.advanceUntilIdle()
        assertEquals(emptyList(), asked, "under 3 characters")
        m.setPermlink("spike-a")
        testScheduler.advanceTimeBy(200)
        m.setPermlink("spike-author/")
        testScheduler.advanceTimeBy(499)
        testScheduler.runCurrent()
        assertEquals(emptyList(), asked, "after the pause only")
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("""{"q":"spike-author/"}"""), asked, "the earlier keystroke's search was dropped")
        // RN: more than ten answers show the first seven
        assertEquals((1..7).map { "spike-author/post-$it" }, m.current.suggestions)
        // review (Codex): a changed text drops the earlier text's paths at once, so none of them can replace it
        m.setPermlink("spike-other/")
        assertEquals(emptyList(), m.current.suggestions)
        testScheduler.advanceUntilIdle()
        m.pickSuggestion("spike-author/post-2")
        assertEquals("spike-author/post-2", m.current.permlink)
        assertEquals(emptyList(), m.current.suggestions)
        m.setPermlink("sp")
        testScheduler.advanceUntilIdle()
        assertEquals(emptyList(), m.current.suggestions)
        // review (CodeRabbit): pasted spaces are neither searched nor taken back by a pick (the empty answer is the text)
        asked.clear()
        w.http["/search-api/search-path"] = { req -> asked += req.body.orEmpty(); HttpResult(200, "[]") }
        m.setPermlink(" spike-author/post ")
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("""{"q":"spike-author/post"}"""), asked)
        m.pickSuggestion(" spike-author/post ")
        assertEquals("spike-author/post", m.current.permlink)
        m.close()
    }

    @Test
    fun boostPlusUsesTheServerPricesAndIsRefusedWhileABoostRuns() = runTest {
        val w = world(this)
        w.http["/private-api/points"] = { HttpResult(200, """{"points":"5000","unclaimed_points":"0"}""") }
        w.http["/private-api/boost-plus-price"] = { HttpResult(200, """[{"duration":7,"price":1500},{"duration":30,"price":4500},{"duration":"x","price":1}]""") }
        w.http["/private-api/boosted-plus-account"] = { HttpResult(200, """{"account":"spike-voter","expires":"${TestApp.NOW + 86_400_000}"}""") }
        val m = w.env.redeemModel(RedeemKind.BOOST_PLUS, "")
        m.start()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(7, 30), m.current.prices.map { it.duration })
        assertEquals(7, m.current.days)
        assertEquals("2026-10-07", m.current.boostedUntil)
        assertFalse(m.current.enabled)
        val rc = w.env.redeemModel(RedeemKind.RC_TOPUP, "")
        w.http["/private-api/rc-delegation-price"] = { HttpResult(200, """[{"duration":1,"price":100}]""") }
        rc.start()
        testScheduler.advanceUntilIdle()
        rc.next(); rc.confirm()
        testScheduler.advanceUntilIdle()
        assertEquals("""{"user":"spike-voter","duration":1}""", w.broadcastOps().single()[1].jsonObject["json"]!!.jsonPrimitive.content)
    }

    // ---- tips ----

    @Test
    fun aTipGoesToTheAuthorWithRnsMemoInEachCurrency() = runTest {
        suspend fun tip(currency: String, amount: String): kotlinx.serialization.json.JsonArray {
            val w = world(this)
            w.http["/private-api/post-tips"] = { HttpResult(200, """{"meta":{"count":2,"totals":{"HIVE":"1.000"}},"list":[]}""") }
            val m = w.env.tipModel("spike-author", "a-post")
            m.start()
            testScheduler.advanceUntilIdle()
            assertEquals(2, m.current.tipsCount)
            m.setCurrency(currency)
            m.setAmount(amount)
            m.send()
            assertTrue(m.current.confirming)
            m.confirm()
            testScheduler.advanceUntilIdle()
            return w.broadcastOps().single()
        }
        assertEquals("""["transfer",{"from":"spike-voter","to":"spike-author","amount":"1.500 HIVE","memo":"Tip for @spike-author/a-post"}]""", tip("HIVE", "1,5").toString())
        assertEquals(
            """{"sender":"spike-voter","receiver":"spike-author","amount":"10.000 POINT","memo":"Tip for @spike-author/a-post"}""",
            tip("POINTS", "10")[1].jsonObject["json"]!!.jsonPrimitive.content,
        )
        assertEquals(
            """{"contractName":"tokens","contractAction":"transfer","contractPayload":{"symbol":"LEO","to":"spike-author","quantity":"0.25","memo":"Tip for @spike-author/a-post"}}""",
            tip("LEO", "0.25")[1].jsonObject["json"]!!.jsonPrimitive.content,
        )
    }

    /** Tester report "unable to send Points gifts on comments": a comment's key tips like a post's, in each currency. */
    @Test
    fun aPointsTipOnACommentGoesOutAsAnActivePointTransfer() = runTest {
        val permlink = "re-spike-voter-a-post-20261105t101010123z"
        suspend fun tip(currency: String): kotlinx.serialization.json.JsonArray {
            val w = world(this)
            val m = w.env.tipModel("spike-author", permlink)
            m.start()
            testScheduler.advanceUntilIdle()
            m.setCurrency(currency)
            m.setAmount("1")
            m.send()
            m.confirm()
            testScheduler.advanceUntilIdle()
            assertEquals(com.ecency.core.app.SendPhase.Done::class, m.current.phase?.let { it::class })
            return w.broadcastOps().single()
        }
        val points = tip("POINTS")
        assertEquals("custom_json", points[0].jsonPrimitive.content)
        val body = points[1].jsonObject
        assertEquals("ecency_point_transfer", body["id"]!!.jsonPrimitive.content)
        assertEquals("""["spike-voter"]""", body["required_auths"].toString())
        assertEquals("[]", body["required_posting_auths"].toString())
        assertEquals(
            """{"sender":"spike-voter","receiver":"spike-author","amount":"1.000 POINT","memo":"Tip for @spike-author/$permlink"}""",
            body["json"]!!.jsonPrimitive.content,
        )
        assertEquals(
            """["transfer",{"from":"spike-voter","to":"spike-author","amount":"1.000 HIVE","memo":"Tip for @spike-author/$permlink"}]""",
            tip("HIVE").toString(),
        )
    }

    /** A tester could not tip and saw only "Failed to send tip": the toast now says why the chain refused it. */
    @Test
    fun aRefusedTipSaysWhy() = runTest {
        val w = world(this)
        w.broadcastAnswer = { FakeTransport.error(it, -32000, "Assert Exception:_db.get_balance( from_account, o.amount.symbol ) >= o.amount: Account does not have sufficient funds for transfer.") }
        val m = w.env.tipModel("spike-author", "a-post")
        m.start()
        testScheduler.advanceUntilIdle()
        m.setCurrency("HIVE")
        m.setAmount("1")
        m.send()
        m.confirm()
        testScheduler.advanceUntilIdle()
        assertIs<SendPhase.Failed>(m.current.phase)
        val toast = w.app.env.ui.state.value.toast?.text.orEmpty()
        assertTrue(toast.startsWith(TipCopy.ERROR), toast)
        assertTrue("not enough funds" in toast, toast)
    }

    /** The chain takes a message for more Points or tokens than there are, and nothing arrives: the sheet refuses it first. */
    @Test
    fun aTipAboveTheBalanceIsNotSent() = runTest {
        val w = world(this)
        // a token's balance counts its stake, which cannot be tipped; one that is all staked is not offered
        val leo = """{"name":"Leo","symbol":"LEO","layer":"engine","balance":3.5,"""
        val more = listOf("BIG" to "12345678.5", "TINY" to "0.00012345", "STAKED" to "0").joinToString("") { (symbol, liquid) ->
            """{"name":"$symbol","symbol":"$symbol","layer":"engine","balance":${if (liquid == "0") "9" else liquid},"precision":8,"liquid":$liquid},"""
        }
        w.http["/wallet-api/portfolio-v2"] = { HttpResult(200, WalletWorld.PORTFOLIO.replace(leo, more + leo.replace("3.5", "10.75"))) }
        val m = w.env.tipModel("spike-author", "a-post")
        m.start()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("HIVE", "HBD", "POINTS", "BIG", "LEO", "TINY"), m.current.currencies.map { it.symbol })
        val amounts = listOf(
            Triple("HIVE", "12.345", "12.346"), Triple("HBD", "5", "5.001"), Triple("POINTS", "1500.5", "5000"), Triple("LEO", "3.5", "10"),
            Triple("BIG", "12345678.5", "12345678.50000001"), Triple("TINY", "0.00012345", "0.00012346"),
        )
        for ((currency, all, over) in amounts) {
            m.setCurrency(currency)
            m.setAmount(over)
            assertFalse(m.current.sendEnabled, "$over $currency")
            assertTrue(m.current.overBalance, "$over $currency")
            m.send()
            assertFalse(m.current.confirming)
            m.setAmount(all)
            assertTrue(m.current.sendEnabled, "$all $currency")
            assertFalse(m.current.overBalance, "$all $currency")
        }
        // an amount kept for another currency is held against that one's balance
        m.setCurrency("POINTS")
        m.setAmount("1000")
        assertTrue(m.current.sendEnabled)
        m.setCurrency("HIVE")
        assertFalse(m.current.sendEnabled)
        assertTrue(w.app.broadcasts().isEmpty())
    }

    /** Before the balance is read nothing is refused; one that comes under an open question stops the tip there. */
    @Test
    fun aTipIsCheckedAgainWhenTheBalanceComesLate() = runTest {
        val w = world(this)
        w.http["/wallet-api/portfolio-v2"] = { HttpResult(500, "") }
        val unread = w.env.tipModel("spike-author", "a-post")
        unread.start()
        testScheduler.advanceUntilIdle()
        unread.setCurrency("POINTS")
        unread.setAmount("5000")
        assertTrue(unread.current.sendEnabled, "a balance that is not known refuses nothing")
        val answer = kotlinx.coroutines.CompletableDeferred<Unit>()
        w.http["/wallet-api/portfolio-v2"] = { HttpResult(200, WalletWorld.PORTFOLIO) }
        w.app.authBackend.gate = { r -> if ("/portfolio-v2" in r.url) answer.await() }
        val m = w.env.tipModel("spike-author", "a-post")
        m.start()
        testScheduler.runCurrent()
        m.setCurrency("POINTS")
        m.setAmount("5000")
        m.send()
        assertTrue(m.current.confirming)
        answer.complete(Unit)
        testScheduler.advanceUntilIdle()
        m.confirm()
        testScheduler.advanceUntilIdle()
        assertTrue(w.app.broadcasts().isEmpty())
        assertFalse(m.current.confirming)
        assertEquals("5000", m.current.amount, "the sheet stays, with the reason")
        assertNull(m.current.phase)
    }

    @Test
    fun tipAmountsAreCheckedLikeRn() = runTest {
        val w = world(this)
        val m = w.env.tipModel("spike-author", "a-post")
        m.start()
        testScheduler.advanceUntilIdle()
        m.setAmount("1.2345") // past 3 decimals: refused
        assertEquals("", m.current.amount)
        m.setAmount("abc")
        assertEquals("", m.current.amount)
        m.setAmount("0")
        assertFalse(m.current.sendEnabled)
        assertEquals(listOf("HIVE", "HBD", "POINTS", "LEO"), m.current.currencies.map { it.symbol })
    }

    // ---- manage assets ----

    @Test
    fun savingTheSelectionWritesRnsTokenList() = runTest {
        val w = world(this)
        w.rpc["bridge.get_profile"] = { """{"name":"spike-voter","metadata":{"profile":{"name":"Spike"}},"stats":{}}""" }
        w.env.wallet.start()
        val m = w.env.manageAssetsModel()
        m.start()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("LEO", "BNB"), m.current.selected.map { it.symbol })
        assertTrue(m.current.available.none { it.layer == com.ecency.core.api.wallet.AssetLayer.HIVE || it.layer == com.ecency.core.api.wallet.AssetLayer.POINTS })
        m.toggle(m.current.selected.single { it.symbol == "BNB" })
        m.confirm()
        testScheduler.advanceUntilIdle()
        val op = w.broadcastOps().single()
        assertEquals("account_update2", op[0].jsonPrimitive.content)
        val posting = op[1].jsonObject["posting_json_metadata"]!!.jsonPrimitive.content
        // CHAIN kept (hidden now) with its address, ENGINE in order, the HIVE entry never written
        assertTrue(posting.contains(""""tokens":[{"symbol":"BNB","type":"CHAIN","meta":{"show":false,"address":"0xabc"}},{"symbol":"LEO","type":"ENGINE","meta":{"show":true}}]"""), posting)
        assertFalse(posting.contains("OLD"))
        assertTrue(m.current.closed)
        assertEquals(listOf("POINTS", "HP", "HIVE", "HBD", "LEO"), w.env.wallet.current.selection)
    }

    // ---- links and navigation ----

    @Test
    fun aRecipientOnlyTransferLinkOpensThePrefilledTransferScreen() = runTest {
        val w = world(this)
        w.env.authLinks.handle("ecency://transfer?to=@spike-bob&asset=HBD")
        testScheduler.advanceUntilIdle()
        assertEquals(LinkNavigation.Screen(AppScreen.Transfer("transfer", "HBD", "hive", "spike-bob")), w.env.authLinks.current.navigation)
        assertIs<AuthLink.Transfer>(com.ecency.core.auth.AuthLinks.parse("ecency://transfer?to=spike-bob"))
    }

    @Test
    fun aRecipientOnlyTransferLinkSignedOutOpensTheLogin() = runTest {
        val w = world(this)
        w.env.session.logout(w.user)
        testScheduler.advanceUntilIdle()
        w.env.authLinks.handle("ecency://transfer?to=spike-bob")
        testScheduler.advanceUntilIdle()
        assertIs<LinkNavigation.Login>(w.env.authLinks.current.navigation)
    }

    @Test
    fun walletScreensRoundTripThroughTheSavedNavigationAndRouteNamesMapToThem() {
        val screens = listOf(
            AppScreen.AssetDetails("HP"), AppScreen.Transfer("transfer", "HIVE", "hive", "spike-bob"), AppScreen.AssetsSelect,
            AppScreen.Trade("HBD"), AppScreen.Redeem("promote", "a/b"), AppScreen.Transfer("receive", "BNB", "chain", "0xabc"),
        )
        val state = screens.fold(NavState()) { s, x -> s.push(x) }
        assertEquals(screens, NavState.decode(state.encode()).screens)
        // all of them need an account: an account change drops them
        assertTrue(state.afterAccountChange().screens.isEmpty())
        assertEquals(AppScreen.Transfer("delegate_vesting_shares", "HP", "hive", "spike-bob"), AppScreen.of(RouteName.TRANSFER, "spike-bob"))
        assertEquals(AppScreen.Redeem("promote", "spike-author/p"), AppScreen.of(RouteName.REDEEM, "spike-author/p"))
        assertNull(AppScreen.of(RouteName.TRANSFER).let { (it as AppScreen.Transfer).recipient.ifEmpty { null } })
    }

    private companion object {
        const val HIVE_AUTH_KEY = "3f0c2e9a-1b7d-4c55-9e2a-6d8f0b1c2a3e"
    }
}
