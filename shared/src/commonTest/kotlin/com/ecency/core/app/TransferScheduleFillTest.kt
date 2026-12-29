package com.ecency.core.app

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What a person's existing schedule writes into the transfer form belongs to that person and token, and goes in once. */
class TransferScheduleFillTest {
    private fun schedule(id: Int, to: String, amount: String, memo: String, hours: Int, times: Int, date: String) =
        """{"id":$id,"trigger_date":"$date","from":"spike-voter","to":"$to","amount":"$amount","memo":"$memo","recurrence":$hours,"consecutive_failures":0,"remaining_executions":$times}"""

    private val bob = schedule(4, "spike-bob", "1.500 HIVE", "bob memo", 168, 5, "2026-10-07T00:00:00")

    private fun world(scope: TestScope, vararg schedules: String) = WalletWorld(scope).also { w ->
        w.rpc["condenser_api.find_recurrent_transfers"] = { schedules.joinToString(",", "[", "]") }
        w.env.wallet.start()
    }

    private suspend fun TestScope.form(w: WalletWorld): TransferModel {
        val m = w.env.transferModel(AppScreen.Transfer("transfer", "HIVE", "hive"))!!
        m.start()
        testScheduler.advanceUntilIdle()
        return m
    }

    private fun TestScope.settle() = testScheduler.advanceUntilIdle()

    /** The form with spike-bob's weekly schedule in it. */
    private suspend fun TestScope.filled(w: WalletWorld): TransferModel {
        val m = form(w)
        m.setRecipient("spike-bob")
        settle()
        m.setRecurrence(Recurrence.DAILY.hours)
        settle()
        m.current.assertForm("1.500", "bob memo", 168, "5", "2026-10-07T00:00:00")
        return m
    }

    private fun TransferState.assertForm(amount: String, memo: String, hours: Int?, times: String, date: String?) =
        assertEquals(listOf(amount, memo, hours, times, date), listOf(this.amount, this.memo, recurrenceHours, executions, existingScheduleDate))

    private fun TestScope.sign(m: TransferModel) {
        assertTrue(m.current.nextEnabled, "the form is complete")
        m.next()
        m.confirm()
        settle()
    }

    private fun recurrent(to: String, amount: String, memo: String, hours: Int, times: Int) =
        """["recurrent_transfer",{"from":"spike-voter","to":"$to","amount":"$amount","memo":"$memo","recurrence":$hours,"executions":$times,"extensions":[]}]"""

    @Test
    fun anotherPersonGetsNothingOfTheFormerOnesSchedule() = runTest {
        val w = world(this, bob)
        val m = filled(w)
        m.setRecipient("spike-carol")
        // at once: nothing of it is in the form while the new name is looked up
        m.current.assertForm("", "", Recurrence.DAILY.hours, "", null)
        settle()
        m.current.assertForm("", "", Recurrence.DAILY.hours, "", null)
        m.setAmount("2")
        m.setExecutions("3")
        sign(m)
        assertEquals(recurrent("spike-carol", "2.000 HIVE", "", 24, 3), w.broadcastOpsJson().single())
    }

    @Test
    fun aPickedSuggestionGetsNothingOfTheFormerOnesSchedule() = runTest {
        val m = filled(world(this, bob))
        m.setAmount("3") // the former person's payment, changed: still not this one's
        m.pickSuggestion("spike-carol")
        m.current.assertForm("", "", Recurrence.DAILY.hours, "", null)
    }

    @Test
    fun aSecondPersonAfterOneTimeGetsNothingOfTheFormerOnesSchedule() = runTest {
        val w = world(this, bob)
        val m = filled(w)
        m.setRecurrence(null)
        m.setRecipient("spike-bob, spike-carol")
        m.current.assertForm("", "", null, "", null)
    }

    @Test
    fun anotherPersonsOwnScheduleComesIntoTheForm() = runTest {
        val w = world(this, bob, schedule(5, "spike-carol", "0.250 HIVE", "for carol", 731, 9, "2026-11-01T00:00:00"))
        val m = filled(w)
        m.setRecipient("spike-carol")
        settle()
        m.current.assertForm("0.250", "for carol", 731, "9", "2026-11-01T00:00:00")
        // and the first person's again
        m.setRecipient("spike-bob")
        settle()
        m.current.assertForm("1.500", "bob memo", 168, "5", "2026-10-07T00:00:00")
    }

    @Test
    fun theDeleteRowGoesWithThePersonItWasReadFor() = runTest {
        val w = world(this, bob, schedule(5, "spike-carol", "0.250 HIVE", "for carol", 731, 9, "2026-11-01T00:00:00"))
        val m = filled(w)
        m.setRecurrence(null)
        assertNull(m.current.existingScheduleDate, "a one time transfer offers no deletion")
        m.setRecipient("spike-carol")
        settle()
        assertNull(m.current.existingScheduleDate)
        m.deleteSchedule()
        assertNull(m.current.prompt)
        assertTrue(w.broadcastOps().isEmpty())
    }

    @Test
    fun anotherIntervalAndEveryOtherChangeOfAScheduleAreSigned() = runTest {
        val w = world(this, bob)
        val m = filled(w)
        m.setAmount("3")
        m.setMemo("new memo")
        m.setExecutions("9")
        m.setRecurrence(Recurrence.MONTHLY.hours)
        settle()
        m.current.assertForm("3", "new memo", 731, "9", "2026-10-07T00:00:00")
        sign(m)
        assertEquals(recurrent("spike-bob", "3.000 HIVE", "new memo", 731, 9), w.broadcastOpsJson().single())
    }

    @Test
    fun anIntervalAloneCanBeChanged() = runTest {
        val w = world(this, bob)
        val m = filled(w)
        m.setRecurrence(Recurrence.MONTHLY.hours)
        settle()
        sign(m)
        assertEquals(recurrent("spike-bob", "1.500 HIVE", "bob memo", 731, 5), w.broadcastOpsJson().single())
    }

    @Test
    fun aClearedFieldIsNotFilledAgainByAnotherInterval() = runTest {
        val m = filled(world(this, bob))
        m.setAmount("")
        m.setMemo("")
        m.setExecutions("")
        m.setRecurrence(Recurrence.MONTHLY.hours)
        settle()
        m.current.assertForm("", "", 731, "", "2026-10-07T00:00:00")
    }

    @Test
    fun whatWasTypedIsNotReplacedByTheSchedule() = runTest {
        val w = world(this, bob)
        val m = form(w)
        m.setRecipient("spike-bob")
        m.setAmount("2")
        settle()
        m.setRecurrence(Recurrence.MONTHLY.hours)
        settle()
        // the row that deletes it says that there is one
        m.current.assertForm("2", "", 731, "", "2026-10-07T00:00:00")
        m.setExecutions("4")
        sign(m)
        assertEquals(recurrent("spike-bob", "2.000 HIVE", "", 731, 4), w.broadcastOpsJson().single())
    }

    @Test
    fun anAmountTypedDuringTheReadStays() = runTest {
        val w = world(this, bob)
        val m = form(w)
        m.setRecipient("spike-bob")
        settle()
        val gate = CompletableDeferred<Unit>()
        w.gates["condenser_api.find_recurrent_transfers"] = gate
        m.setRecurrence(Recurrence.DAILY.hours)
        testScheduler.runCurrent()
        m.setAmount("2")
        gate.complete(Unit)
        settle()
        m.current.assertForm("2", "", 24, "", "2026-10-07T00:00:00")
    }

    @Test
    fun whatWasTypedForNobodysScheduleStaysForAnotherPerson() = runTest {
        val w = world(this, bob)
        val m = form(w)
        m.setRecipient("spike-carol")
        m.setAmount("2")
        m.setMemo("for the trip")
        settle()
        m.setRecurrence(Recurrence.WEEKLY.hours)
        m.setExecutions("4")
        settle()
        m.setRecipient("spike-bobby")
        settle()
        m.current.assertForm("2", "for the trip", 168, "4", null)
    }

    @Test
    fun theOtherTokenGetsNothingOfTheSchedule() = runTest {
        val w = world(this, bob)
        val m = filled(w)
        m.setFund("HBD")
        settle()
        m.current.assertForm("", "", Recurrence.DAILY.hours, "", null)
        // back on the token of the schedule it comes in again
        m.setFund("HIVE")
        settle()
        m.current.assertForm("1.500", "bob memo", 168, "5", "2026-10-07T00:00:00")
    }

    @Test
    fun oneTimeAndBackFillsAgainOnlyWhatNobodyChanged() = runTest {
        val m = filled(world(this, bob))
        m.setRecurrence(null)
        m.setRecurrence(Recurrence.DAILY.hours)
        settle()
        m.current.assertForm("1.500", "bob memo", 168, "5", "2026-10-07T00:00:00")
        m.setAmount("3")
        m.setRecurrence(null)
        m.setRecurrence(Recurrence.MONTHLY.hours)
        settle()
        assertEquals("3", m.current.amount)
        assertEquals(731, m.current.recurrenceHours)
        assertNotNull(m.current.existingScheduleDate)
    }
}
