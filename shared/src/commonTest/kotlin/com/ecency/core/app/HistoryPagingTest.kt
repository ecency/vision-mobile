package com.ecency.core.app

import com.ecency.core.api.rpc.HttpResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** An asset's history goes on to its real end: past the pages that hold only other assets' rows, and it says so when there is more. */
class HistoryPagingTest {
    /**
     * A chain history of two rows a page (indices [top] and the one below, then the next two...), all transfers of HBD
     * but those of [hive]; [reads] the starts asked for.
     */
    private class Chain(val top: Long, val hive: Set<Long>) {
        val reads = mutableListOf<Long>()

        fun answer(start: Long): String {
            reads += start
            val newest = if (start < 0) top else start
            return listOf(newest - 1, newest).filter { it >= 0 }.joinToString(",", "[", "]") { n ->
                """[$n,{"trx_id":"${"0".repeat(40)}","timestamp":"2026-10-05T10:00:00","op":["transfer",{"from":"spike-voter","to":"spike-bob","amount":"1.000 ${if (n in hive) "HIVE" else "HBD"}","memo":""}]}]"""
            }
        }
    }

    private fun world(scope: TestScope, chain: Chain) = WalletWorld(scope).also { w ->
        w.rpc["condenser_api.get_account_history"] = { chain.answer(it.params.jsonArray[1].jsonPrimitive.content.toLong()) }
        w.env.wallet.start()
    }

    private fun TestScope.opened(w: WalletWorld, symbol: String = "HIVE"): AssetDetailsModel {
        val m = w.env.assetDetailsModel(symbol)
        m.start()
        testScheduler.advanceUntilIdle()
        return m
    }

    private fun AssetDetailsModel.rows() = current.activities.map { it.trxIndex }

    @Test
    fun pagesOfOtherAssetsAreReadPast() = runTest {
        val chain = Chain(top = 101, hive = setOf(101, 100, 93, 1, 0))
        val w = world(this, chain)
        val m = opened(w)
        assertEquals(listOf<Long?>(101, 100), m.rows())
        m.loadMore()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf<Long?>(101, 100, 93), m.rows(), "three pages without a HIVE row lie between")
        assertEquals(listOf(-1L, 99, 97, 95, 93), chain.reads, "and it stops at the page that has one")
        assertFalse(m.current.isLoadingMore)
        assertTrue(m.current.showsLoadMore, "older ones are ahead")
    }

    @Test
    fun aLongQuietStretchIsReadInBoundedStepsAndTheListOffersToGoOn() = runTest {
        val chain = Chain(top = 101, hive = setOf(101, 1, 0))
        val w = world(this, chain)
        val m = opened(w)
        assertEquals(listOf<Long?>(101), m.rows())
        val step = 1 + AssetDetailsModel.MAX_AUTO_ADVANCE
        for (tap in 1..8) {
            m.loadMore()
            testScheduler.advanceUntilIdle()
            assertEquals(1 + tap * step, chain.reads.size, "tap $tap")
            assertEquals(listOf<Long?>(101), m.rows())
            assertTrue(m.current.showsLoadMore, "the list does not look complete (tap $tap)")
        }
        // 49 of the 51 pages are read: the last step finds the rest and the end
        m.loadMore()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf<Long?>(101, 1, 0), m.rows())
        assertTrue(m.current.endReached)
        assertFalse(m.current.showsLoadMore)
    }

    @Test
    fun anEmptyListIsCalledEmptyOnlyAtTheEndOfTheHistory() = runTest {
        val m = opened(world(this, Chain(top = 101, hive = emptySet())))
        assertTrue(m.rows().isEmpty())
        assertFalse(m.current.isEmpty, "older pages were not read yet")
        assertTrue(m.current.showsLoadMore)
        while (!m.current.endReached) {
            m.loadMore()
            testScheduler.advanceUntilIdle()
        }
        assertTrue(m.current.isEmpty)
        assertFalse(m.current.showsLoadMore)
    }

    @Test
    fun goingOnIsOfferedOnlyWhileNothingIsBeingRead() {
        val idle = AssetDetailsState("HIVE", account = "spike-voter")
        assertTrue(idle.showsLoadMore)
        val not = listOf(
            idle.copy(account = null), idle.copy(activitiesEnabled = false), idle.copy(endReached = true), idle.copy(historyFailed = true),
            idle.copy(isLoading = true), idle.copy(isLoadingMore = true), idle.copy(isRefreshing = true),
        )
        not.forEach { assertFalse(it.showsLoadMore, "$it") }
        assertTrue(idle.copy(isRefreshing = true).isEmpty, "pulled down, an empty list keeps saying so")
        assertFalse(idle.copy(isLoadingMore = true).isEmpty)
    }

    /** The first page may be shorter than the screen: what asks for more then comes at once, once. */
    @Test
    fun moreIsReadWhileTheOpenOrdersAreStillOnTheirWay() = runTest {
        val chain = Chain(top = 101, hive = setOf(101, 99))
        val w = world(this, chain)
        w.gates["condenser_api.get_open_orders"] = CompletableDeferred()
        val m = w.env.assetDetailsModel("HIVE")
        m.start()
        testScheduler.advanceTimeBy(1_000)
        testScheduler.runCurrent()
        assertEquals(listOf<Long?>(101), m.rows())
        assertFalse(m.current.isLoading)
        m.loadMore()
        testScheduler.advanceTimeBy(1_000)
        testScheduler.runCurrent()
        assertEquals(listOf<Long?>(101, 99), m.rows())
        w.gates.getValue("condenser_api.get_open_orders").complete(Unit)
        m.close()
    }

    /** Back after a long trip away the list is read again as far as it was scrolled, over the same quiet stretch. */
    @Test
    fun aQuietRefreshReadsPastTheStretchAgain() = runTest {
        val chain = Chain(top = 101, hive = setOf(101, 60, 59))
        val w = world(this, chain)
        val m = opened(w)
        while (m.rows().size < 3) {
            m.loadMore()
            testScheduler.advanceUntilIdle()
        }
        w.env.appLock.onBackground()
        w.app.monotonic += Freshness.STALE_AFTER_MILLIS
        w.env.appLock.onForeground()
        chain.reads.clear()
        m.start()
        testScheduler.advanceUntilIdle()
        assertEquals(-1L, chain.reads.first(), "read again from the top")
        assertEquals(listOf<Long?>(101, 60, 59), m.rows())
        assertTrue(m.current.showsLoadMore)
    }

    /** Its end came into view while it was read again: the rows stay, so nothing would ask for the older ones a second time. */
    @Test
    fun olderRowsAskedForWhileItIsReadAgainComeAfterIt() = runTest {
        val chain = Chain(top = 101, hive = setOf(101, 100, 99, 98))
        val w = world(this, chain)
        val m = opened(w)
        val held = CompletableDeferred<Unit>()
        w.gates["condenser_api.get_account_history"] = held
        m.refresh()
        testScheduler.runCurrent()
        m.loadMore()
        w.gates.remove("condenser_api.get_account_history")
        held.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertEquals(listOf<Long?>(101, 100, 99, 98), m.rows())
    }

    @Test
    fun aTokensPageWithoutAShownRowIsNotItsEnd() = runTest {
        val w = world(this, Chain(top = 1, hive = emptySet()))
        w.http["/private-api/engine-account-history"] = { r ->
            HttpResult(200, when {
                "offset=0" in r.url -> """[{"_id":"e1","timestamp":1791200000,"operation":"tokens_transfer","from":"spike-bob","to":"spike-voter","symbol":"LEO","quantity":"5.000"}]"""
                // a row the app cannot place in time
                "offset=100" in r.url -> """[{"_id":"e2","operation":"tokens_transfer","symbol":"LEO","quantity":"1.000"}]"""
                "offset=200" in r.url -> """[{"_id":"e3","timestamp":1791100000,"operation":"tokens_stake","from":"spike-voter","to":"spike-voter","symbol":"LEO","quantity":"10.000"}]"""
                else -> "[]"
            })
        }
        val m = opened(w, "LEO")
        assertEquals(1, m.current.activities.size)
        m.loadMore()
        testScheduler.advanceUntilIdle()
        assertTrue(m.current.showsLoadMore, "older ones are ahead")
        m.loadMore()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("5.000 LEO", "10.000 LEO"), m.current.activities.map { it.value })
        m.loadMore()
        testScheduler.advanceUntilIdle()
        assertTrue(m.current.endReached)
    }
}
