package com.ecency.core.app

import com.ecency.core.api.EcencyHttpException
import com.ecency.core.api.rpc.HttpResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The lists read from Ecency's servers: a list without rows is an empty one. An answer that is no list, or one of which
 * no row can be read, says nothing about the list: it counts as a request that failed, so the rows on screen stay.
 */
class ListAnswersTest {
    private val noLists = listOf(
        "", " ", "null", "<html>Bad gateway</html>", "{}", """{"error":"down"}""", "[1,2]",
        """{"data":null,"pagination":{"has_next":false}}""", """{"data":[1,2],"pagination":{"has_next":false}}""",
    )

    /** What every address answers. */
    private var answer = "[]"

    private fun TestScope.app(): TestApp = TestApp(this, handler = ProfileFixtures.chain()).also { app ->
        app.authBackend.rest = { HttpResult(200, answer) }
        with(ProfileFixtures) { signIn(app) }
        app.env.appLock.start()
        testScheduler.advanceUntilIdle()
    }

    /** A list on screen: a [row] of its answer, whether it says that it is empty, and the names it shows. */
    private class Listed(
        val name: String, val row: String, val start: () -> Unit, val refresh: () -> Unit, val saysEmpty: () -> Boolean, val shown: () -> List<String>,
    )

    private fun lists(env: AppEnvironment): List<Listed> {
        val leaderboard = env.leaderboardModel()
        // one model for each tab: it reads all of its lists from the same answer
        val (bookmarks, favourites, tags) = List(3, env::bookmarksModel)
        val (drafts, schedules) = listOf(env.draftsModel(0), env.draftsModel(1))
        val uploads = env.uploadsModel(null)
        val snippets = env.snippetsModel()
        val refer = env.referModel()
        val transfer = env.transferFavoritesModel()
        return listOf(
            Listed("notifications", """{"id":"one","type":"follow","source":"a"}""", { env.notifications.start(); env.notifications.show() }, env.notifications::refresh, { env.notifications.current.isEmpty }) { env.notifications.current.items.map { it.id } },
            Listed("leaderboard", """{"_id":"one","count":1,"points":"1.000"}""", leaderboard::start, leaderboard::refresh, { leaderboard.current.isEmpty }) { leaderboard.current.users.map { it.username } },
            Listed("bookmarks", """{"_id":"one","author":"a","permlink":"p"}""", bookmarks::start, bookmarks::refresh, { bookmarks.current.isEmpty(BookmarksTab.BOOKMARKS) }) { bookmarks.current.bookmarks.items.map { it.id } },
            Listed("favourites", """{"_id":"f","account":"one"}""", favourites::start, favourites::refresh, { favourites.current.isEmpty(BookmarksTab.FAVORITES) }) { favourites.current.favorites.items.map { it.account } },
            Listed("followed tags", """{"tag":"one"}""", tags::start, tags::refresh, { tags.current.isEmpty(BookmarksTab.TAGS) }) { tags.current.tags.items.map { it.tag } },
            Listed("drafts", """{"_id":"one","title":"t","body":"b"}""", drafts::refresh, drafts::refresh, { drafts.current.showsEmpty }) { drafts.current.drafts.map { it.id } },
            Listed("schedules", """{"_id":"one","title":"t"}""", schedules::refresh, schedules::refresh, { schedules.current.showsEmpty }) { schedules.current.schedules.map { it.id } },
            Listed("uploads", """{"_id":"one","url":"https://images.ecency.com/one.png"}""", uploads::start, uploads::refresh, { uploads.current.showsEmpty }) { uploads.current.images.map { it.id } },
            Listed("snippets", """{"id":"one","title":"t","body":"b"}""", snippets::start, snippets::refresh, { snippets.current.showsEmpty }) { snippets.current.snippets.map { it.id } },
            Listed("referrals", """{"id":1,"username":"one"}""", refer::start, refer::refresh, { refer.current.isEmpty }) { refer.current.rows.map { it.username } },
            Listed("transfer favourites", """{"_id":"f","account":"one"}""", transfer::start, transfer::start, { transfer.current.let { !it.isLoading && it.error == null && it.visible.isEmpty() } }) { transfer.current.accounts },
        )
    }

    @Test
    fun aRefreshEmptiesAListOnlyOnAnEmptyOne() = runTest {
        val lists = lists(app().env)
        fun after(list: Listed, body: String): List<String> {
            answer = body
            list.refresh()
            testScheduler.advanceUntilIdle()
            return list.shown()
        }
        lists.forEach { it.start() }
        testScheduler.advanceUntilIdle()
        val lost = lists.associate { list ->
            list.name to noLists.filter { body ->
                assertEquals(listOf("one"), after(list, "[${list.row}]"), list.name)
                after(list, body) != listOf("one")
            }
        }
        assertEquals(emptyMap(), lost.filterValues { it.isNotEmpty() }, "emptied by")
        assertEquals(lists.associate { it.name to emptyList() }, lists.associate { it.name to after(it, "[]") })
    }

    @Test
    fun aListSaysItIsEmptyOnlyAfterAnEmptyOne() = runTest {
        for (body in noLists + "[]") {
            answer = "[]"
            val lists = lists(app().env)
            answer = body
            lists.forEach { it.start() }
            testScheduler.advanceUntilIdle()
            assertEquals(lists.associate { it.name to (body == "[]") }, lists.associate { it.name to it.saysEmpty() }, "<$body>")
            if (body == "[]") continue
            lists.forEach { it.refresh() }
            assertEquals(emptyList(), lists.filter { it.saysEmpty() }.map { it.name }, "<$body> asked for again")
            testScheduler.advanceUntilIdle()
        }
    }

    @Test
    fun anAnswerThatIsNoListIsAFailedRead() = runTest {
        val env = app().env
        val user = TestApp.USER
        val reads = mapOf<String, suspend () -> Collection<*>>(
            "promoted posts" to { env.rest.promotedEntries() },
            "bots" to { env.rest.bots() },
            "all drafts" to { env.editorApi.allDrafts(user) },
            "points history" to { env.walletApi.pointHistory(user) },
            "token history" to { env.walletApi.engineHistory(user, "LEO", 20, 0) },
        )
        val read = reads.mapValues { (_, read) -> noLists.filter { body ->
            answer = body
            (runCatching { read() }.exceptionOrNull() as? EcencyHttpException)?.status != 200
        } }
        assertEquals(emptyMap(), read.filterValues { it.isNotEmpty() }, "read as a list")
        answer = "[]"
        assertEquals(reads.mapValues { 0 }, reads.mapValues { it.value().size })
    }

    /** Asked for once in a run of the app: a doubt is not kept for the whole of it. */
    @Test
    fun theNamesKeptForTheRunAreAskedForAgainAfterADoubt() = runTest {
        val app = app()
        for (body in noLists) {
            answer = body
            assertEquals(emptySet(), app.env.botAuthors(), body)
        }
        answer = """["bot"]"""
        assertEquals(setOf("bot"), app.env.botAuthors())

        val pro = app.env.proMembers
        for (body in noLists + """{"members":null}""") {
            answer = body
            pro.ensureLoaded()
            testScheduler.advanceUntilIdle()
            app.now += ProMembersModel.RETRY_AFTER_MILLIS
        }
        answer = """{"members":["One"]}"""
        pro.ensureLoaded()
        testScheduler.advanceUntilIdle()
        assertEquals(setOf("one"), pro.current)
    }
}
