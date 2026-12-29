package com.ecency.core.app

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

/** Several schedules can go to one person, told apart by their pair id: each is shown, ended and filled in as itself. */
class RecurrentPairTest {
    private fun schedule(id: Int, amount: String, times: Int, pair: Int?) =
        """{"id":$id,"trigger_date":"2026-10-07T00:00:00","from":"spike-voter","to":"spike-bob","amount":"$amount","memo":"","recurrence":24,"consecutive_failures":0,"remaining_executions":$times${pair?.let { ",\"pair_id\":$it" }.orEmpty()}}"""

    private fun ended(extensions: String) =
        """["recurrent_transfer",{"from":"spike-voter","to":"spike-bob","amount":"0.000 HIVE","memo":"","recurrence":24,"executions":2,"extensions":$extensions}]"""

    /** The chain's list, asked at each read. */
    private var chain = listOf<String>()

    private fun world(scope: TestScope) = WalletWorld(scope).also { w ->
        w.rpc["condenser_api.get_account_history"] = { "[]" }
        listOf("get_savings_withdraw_from", "get_conversion_requests", "get_collateralized_conversion_requests", "get_open_orders").forEach { w.rpc["condenser_api.$it"] = { "[]" } }
        w.rpc["condenser_api.find_recurrent_transfers"] = { chain.joinToString(",", "[", "]") }
        w.env.wallet.start()
    }

    private suspend fun TestScope.details(w: WalletWorld): AssetDetailsModel {
        val d = w.env.assetDetailsModel("HIVE")
        d.start()
        testScheduler.advanceUntilIdle()
        return d
    }

    private fun AssetDetailsModel.amounts() = current.recurrent.map { it.amount }

    private suspend fun TestScope.end(d: AssetDetailsModel, amount: String) {
        d.deleteRecurrent(d.current.recurrent.single { it.amount == amount })
        d.confirmPrompt()
        testScheduler.advanceUntilIdle()
    }

    @Test
    fun oneOfTwoSchedulesToAPersonIsEndedByItsPairId() = runTest {
        chain = listOf(schedule(4, "1.500 HIVE", 5, 0), schedule(5, "2.000 HIVE", 3, 7))
        val w = world(this)
        val d = details(w)
        w.broadcastAnswer = { chain = listOf(schedule(4, "1.500 HIVE", 5, 0)); com.ecency.core.api.FakeTransport.result(it, "{}") }
        end(d, "2.000 HIVE")
        assertEquals(listOf(ended("""[{"type":1,"value":{"pair_id":7}}]""")), w.broadcastOpsJson())
        assertEquals(listOf("1.500 HIVE"), d.amounts())
        // the plain one is ended without a pair id, as before
        w.broadcastAnswer = { chain = emptyList(); com.ecency.core.api.FakeTransport.result(it, "{}") }
        end(d, "1.500 HIVE")
        assertEquals(ended("[]"), w.broadcastOpsJson().last())
        assertEquals(emptyList(), d.amounts())
    }

    @Test
    fun theQuestionTellsWhichScheduleEnds() = runTest {
        chain = listOf(schedule(4, "1.500 HIVE", 5, 0), schedule(5, "2.000 HIVE", 3, 7))
        val d = details(world(this))
        d.deleteRecurrent(d.current.recurrent.last())
        assertEquals("Unsubscribe recurrent transfer to spike-bob?\nAmount: 2.000 HIVE", assertIs<DetailsPrompt.DeleteRecurrent>(d.current.prompt).question)
    }

    @Test
    fun theSchedulesAreReadAgainAfterOneEnded() = runTest {
        chain = listOf(schedule(4, "1.500 HIVE", 5, 0), schedule(5, "2.000 HIVE", 3, 7))
        val w = world(this)
        val d = details(w)
        w.broadcastAnswer = { chain = listOf(schedule(4, "1.500 HIVE", 4, 0)); com.ecency.core.api.FakeTransport.result(it, "{}") }
        end(d, "2.000 HIVE")
        assertEquals(listOf(4), d.current.recurrent.map { it.remainingExecutions }, "the other schedule as the chain has it now")
    }

    @Test
    fun anEndedScheduleStaysAwayWhenANodeStillListsIt() = runTest {
        chain = listOf(schedule(4, "1.500 HIVE", 5, 0), schedule(5, "2.000 HIVE", 3, 7))
        val w = world(this)
        val d = details(w)
        end(d, "2.000 HIVE")
        assertEquals(listOf("1.500 HIVE"), d.amounts())
        // a new schedule under the same pair id is another one
        chain = listOf(schedule(4, "1.500 HIVE", 5, 0), schedule(9, "3.000 HIVE", 3, 7))
        d.refresh()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("1.500 HIVE", "3.000 HIVE"), d.amounts())
    }

    /** A server took the end of it, and no block did: what the chain lists once that transaction ran out is still paid. */
    @Test
    fun aScheduleTheChainStillHasComesBack() = runTest {
        chain = listOf(schedule(4, "1.500 HIVE", 5, 0), schedule(5, "2.000 HIVE", 3, 7))
        val w = world(this)
        val d = details(w)
        end(d, "2.000 HIVE")
        val ended = w.app.clock()
        w.app.clock = { ended + 30_000 }
        d.refresh()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("1.500 HIVE"), d.amounts(), "a block may still take it")
        w.app.clock = { ended + 61_000 }
        d.refresh()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("1.500 HIVE", "2.000 HIVE"), d.amounts())
    }

    @Test
    fun theFormTakesOnlyTheScheduleItSigns() = runTest {
        suspend fun form(w: WalletWorld): TransferModel {
            val m = w.env.transferModel(AppScreen.Transfer("transfer", "HIVE", "hive"))!!
            m.start()
            testScheduler.advanceUntilIdle()
            m.setRecipient("spike-bob")
            testScheduler.advanceUntilIdle()
            m.setRecurrence(Recurrence.DAILY.hours)
            testScheduler.advanceUntilIdle()
            return m
        }
        // the form signs no pair id: another pair's schedule is neither changed nor ended by it
        chain = listOf(schedule(5, "2.000 HIVE", 3, 7))
        assertNull(form(world(this)).current.existingScheduleDate)
        chain = listOf(schedule(5, "2.000 HIVE", 3, 7), schedule(4, "1.500 HIVE", 5, null))
        assertEquals("1.500", form(world(this)).current.amount)
    }
}
