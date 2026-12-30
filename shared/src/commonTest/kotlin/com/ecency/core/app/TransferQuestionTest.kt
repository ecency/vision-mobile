package com.ecency.core.app

import com.ecency.core.api.rpc.HttpResult
import com.ecency.core.l10n.Bidi
import com.ecency.core.l10n.L10n
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The question before a payment names what is signed: the amount, the people, the schedule and the memo. */
class TransferQuestionTest {
    @AfterTest
    fun english() = L10n.setLanguage(L10n.SOURCE)

    private suspend fun TestScope.form(w: WalletWorld, screen: AppScreen.Transfer): TransferModel {
        w.env.wallet.start()
        val m = w.env.transferModel(screen)!!
        m.start()
        testScheduler.advanceUntilIdle()
        return m
    }

    private fun TestScope.question(m: TransferModel): String {
        testScheduler.advanceUntilIdle()
        m.next()
        return assertIs<TransferPrompt.Confirm>(m.current.prompt).summary
    }

    private fun TestScope.signed(w: WalletWorld, m: TransferModel): List<String> {
        m.confirm()
        testScheduler.advanceUntilIdle()
        return w.broadcastOpsJson()
    }

    @Test
    fun aTransferNamesItsAmountPersonAndMemo() = runTest {
        val w = WalletWorld(this)
        val m = form(w, AppScreen.Transfer("transfer", "HIVE", "hive"))
        m.setRecipient("spike-bob")
        m.setAmount("1,5")
        assertEquals("Amount: 1.500 HIVE\nTo: @spike-bob", question(m))
        m.dismissPrompt()
        m.setMemo("for the trip")
        assertEquals("Amount: 1.500 HIVE\nTo: @spike-bob\nMemo: for the trip", question(m))
        assertEquals(listOf("""["transfer",{"from":"spike-voter","to":"spike-bob","amount":"1.500 HIVE","memo":"for the trip"}]"""), signed(w, m))
    }

    @Test
    fun severalPeopleAreAllNamedWithWhatEachGets() = runTest {
        val w = WalletWorld(this)
        val m = form(w, AppScreen.Transfer("transfer", "HBD", "hive"))
        m.setRecipient("spike-bob, spike-carol")
        m.setAmount("1")
        assertEquals("Amount: 2 × 1.000 HBD\nTo: @spike-bob, @spike-carol", question(m))
        assertEquals(
            listOf("spike-bob", "spike-carol").map { """["transfer",{"from":"spike-voter","to":"$it","amount":"1.000 HBD","memo":""}]""" },
            signed(w, m),
        )
    }

    @Test
    fun aScheduleIsSaidInWords() {
        val said = listOf("1", "24", "48", "168", Recurrence.MONTHLY.hours.toString()).map { RecurrentCopy.scheduleSummary("2", it).substringAfter(", ") }
        assertEquals(listOf("every hour", "every day", "every 48 hours", "every week", "every month"), said)
    }

    @Test
    fun aScheduledTransferNamesItsIntervalAndTimes() = runTest {
        val w = WalletWorld(this)
        w.rpc["condenser_api.find_recurrent_transfers"] = { "[]" }
        val m = form(w, AppScreen.Transfer("transfer", "HIVE", "hive"))
        m.setRecipient("spike-bob")
        m.setAmount("2")
        m.setRecurrence(Recurrence.WEEKLY.hours)
        m.setExecutions("5")
        assertEquals("Amount: 2.000 HIVE\nTo: @spike-bob\nSchedule: 5 transfers, every week", question(m))
        assertEquals(
            listOf("""["recurrent_transfer",{"from":"spike-voter","to":"spike-bob","amount":"2.000 HIVE","memo":"","recurrence":168,"executions":5,"extensions":[]}]"""),
            signed(w, m),
        )
    }

    /** The chain keeps one schedule to a person, whichever coin it is in. The form shows the one in its own coin; the question names the other. */
    @Test
    fun aScheduleInTheOtherCoinIsNamedAsReplaced() = runTest {
        val w = WalletWorld(this)
        fun schedule(id: Int, to: String, amount: String, pair: Int = 0) =
            """{"id":$id,"trigger_date":"2026-10-07T00:00:00","from":"spike-voter","to":"$to","amount":"$amount","memo":"","recurrence":168,"consecutive_failures":0,"remaining_executions":5,"pair_id":$pair}"""
        w.rpc["condenser_api.find_recurrent_transfers"] = {
            listOf(schedule(4, "spike-carol", "9.000 HIVE"), schedule(5, "spike-bob", "8.000 HIVE", pair = 7), schedule(6, "spike-bob", "1.500 HIVE")).joinToString(",", "[", "]")
        }
        val replaced = mapOf("HBD" to "\nReplaces: 1.500 HIVE, 5 transfers, every week", "HIVE" to "")
        for ((coin, line) in replaced) {
            val m = form(w, AppScreen.Transfer("transfer", coin, "hive"))
            m.setRecipient("spike-bob")
            m.setRecurrence(Recurrence.DAILY.hours)
            testScheduler.advanceUntilIdle()
            m.setAmount("2")
            m.setExecutions("3")
            m.setRecurrence(Recurrence.DAILY.hours)
            assertEquals("Amount: 2.000 $coin\nTo: @spike-bob\nSchedule: 3 transfers, every day$line", question(m))
        }
    }

    @Test
    fun aConversionNamesItsAmountAlone() = runTest {
        val w = WalletWorld(this)
        val m = form(w, AppScreen.Transfer("convert", "HBD", "hive"))
        m.setAmount("1")
        assertEquals("Amount: 1.000 HBD", question(m))
        assertTrue(signed(w, m).single().contains(""""amount":"1.000 HBD""""))
    }

    @Test
    fun aPowerUpNamesTheAccountItGoesTo() = runTest {
        val w = WalletWorld(this)
        val m = form(w, AppScreen.Transfer("transfer_to_vesting", "HIVE", "hive"))
        m.setAmount("1")
        m.setRecipient("spike-carol")
        assertEquals("Amount: 1.000 HIVE\nTo: @spike-carol", question(m))
        assertEquals(listOf("""["transfer_to_vesting",{"from":"spike-voter","to":"spike-carol","amount":"1.000 HIVE"}]"""), signed(w, m))
    }

    @Test
    fun aSavingsWithdrawalNamesAMemoItsFormHasNoFieldFor() = runTest {
        val w = WalletWorld(this)
        w.env.transferPrefill = TransferPrefill("transfer_from_savings", "HBD", "spike-carol", "1.000", "rent")
        val m = form(w, AppScreen.Transfer("transfer_from_savings", "HBD", "hive", "spike-carol"))
        m.setRecipient("spike-carol")
        val text = question(m)
        val op = signed(w, m).single()
        assertTrue(op.contains(""""to":"spike-carol","amount":"1.000 HBD","memo":"rent""""), op)
        assertEquals("Amount: 1.000 HBD\nTo: @spike-carol\nMemo: rent", text)
    }

    @Test
    fun aTokenNamesTheQuantityThatIsSignedAndPointsTheirName() = runTest {
        val w = WalletWorld(this)
        w.http["/private-api/engine-api"] = { req ->
            if (req.body!!.contains("\"balances\"")) HttpResult(200, """{"result":[{"account":"spike-voter","symbol":"LEO","balance":"3.50000000","stake":"7.250"}]}""")
            else HttpResult(200, """{"result":[{"symbol":"LEO","name":"Leo","precision":3,"stakingEnabled":true,"delegationEnabled":true}]}""")
        }
        w.http["/private-api/points"] = { HttpResult(200, """{"points":"1500.500","unclaimed_points":"0.750"}""") }
        val leo = form(w, AppScreen.Transfer("transfer", "LEO", "engine"))
        leo.setRecipient("spike-bob")
        leo.setAmount("1.500")
        assertEquals("Amount: 1.5 LEO\nTo: @spike-bob", question(leo))
        assertTrue(signed(w, leo).single().contains("""\"quantity\":\"1.5\""""))
        val points = form(w, AppScreen.Transfer("ecency_point_transfer", "POINT", "points"))
        points.setRecipient("spike-bob")
        points.setAmount("7")
        points.setMemo("thanks")
        assertEquals("Amount: 7.000 Points\nTo: @spike-bob\nMemo: thanks", question(points))
        assertTrue(signed(w, points).last().contains("7.000 POINT"))
    }

    /** What the question named is signed, whatever happens to the form behind it. */
    @Test
    fun theQuestionKeepsWhatItNamedWhileTheFormChanges() = runTest {
        val w = WalletWorld(this)
        val m = form(w, AppScreen.Transfer("transfer", "HIVE", "hive"))
        m.setRecipient("spike-bob")
        m.setAmount("1")
        val text = question(m)
        m.setAmount("2")
        m.setRecipient("spike-carol")
        assertEquals(text, assertIs<TransferPrompt.Confirm>(m.current.prompt).summary)
        assertEquals(listOf("""["transfer",{"from":"spike-voter","to":"spike-bob","amount":"1.000 HIVE","memo":""}]"""), signed(w, m))
    }

    @Test
    fun theDeletionQuestionNamesThePersonAndDeletesExactlyTheirSchedule() = runTest {
        val w = WalletWorld(this)
        w.rpc["condenser_api.find_recurrent_transfers"] = {
            """[{"id":4,"trigger_date":"2026-10-07T00:00:00","from":"spike-voter","to":"spike-bob","amount":"1.500 HIVE","memo":"bob memo","recurrence":168,"consecutive_failures":0,"remaining_executions":5}]"""
        }
        val m = form(w, AppScreen.Transfer("transfer", "HIVE", "hive"))
        m.setRecipient("spike-bob")
        testScheduler.advanceUntilIdle()
        m.setRecurrence(Recurrence.DAILY.hours)
        testScheduler.advanceUntilIdle()
        m.deleteSchedule()
        val asked = assertIs<TransferPrompt.ConfirmDeleteSchedule>(m.current.prompt)
        assertEquals("Stop the recurring transfer to spike-bob?\nAmount: 1.500 HIVE", asked.question)
        // the name changes behind the question: the answer is still about the person it named
        m.setRecipient("spike-carol")
        m.confirmDeleteSchedule()
        testScheduler.advanceUntilIdle()
        val op = w.broadcastOpsJson().single()
        assertTrue(op.contains(""""to":"spike-bob","amount":"0.000 HIVE""""), op)
    }

    @Test
    fun aPowerDownNamesItsAmount() = runTest {
        val w = WalletWorld(this)
        w.rpc["condenser_api.get_withdraw_routes"] = { "[]" }
        val m = w.env.powerDownModel(routesOnly = false)
        m.start()
        testScheduler.advanceUntilIdle()
        m.setHp("130")
        m.next()
        assertEquals("Amount: 130.000 HP", assertIs<StakePrompt.ConfirmPowerDown>(m.current.prompt).summary)
    }

    /** Names and amounts keep their own direction in a right to left sentence. */
    @Test
    fun theValuesReadLeftToRightInARightToLeftLanguage() = runTest {
        val w = WalletWorld(this)
        val m = form(w, AppScreen.Transfer("transfer", "HIVE", "hive"))
        m.setRecipient("spike-bob")
        m.setAmount("1")
        L10n.setLanguage("ar-SA")
        val lines = question(m).lines()
        assertTrue(lines[0].endsWith(Bidi.isolate("1.000 HIVE")), lines[0])
        assertTrue(lines[1].endsWith(Bidi.isolate("@spike-bob")), lines[1])
        assertNull(lines.getOrNull(2))
    }
}
