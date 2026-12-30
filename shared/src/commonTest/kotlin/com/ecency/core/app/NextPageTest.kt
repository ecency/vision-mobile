package com.ecency.core.app

import com.ecency.core.api.FakeTransport
import com.ecency.core.api.Fixtures
import com.ecency.core.api.RankedSort
import com.ecency.core.api.Sent
import com.ecency.core.api.repository.FeedSource
import com.ecency.core.api.rpc.HttpResult
import com.ecency.core.auth.AuthHttpRequest
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * The end of a list comes on screen while the list is read again: the screens ask for the next page once, and with the
 * same rows after the read nothing would ask again. Every list here has rows without end, so one that goes on asking by
 * itself shows too.
 */
class NextPageTest {
    /** Every read of a list, by the row it starts after ("" for the start). */
    private val asked = mutableListOf<String>()
    private var down = false

    private fun rows(after: String, count: Int, row: (Int) -> String): String {
        val from = after.filter(Char::isDigit).ifEmpty { "0" }.toInt()
        return (from + 1..from + count).joinToString(",", "[", "]", transform = row)
    }

    private fun rest(r: AuthHttpRequest): HttpResult? {
        fun param(name: String) = Regex("[?&]$name=([^&]*)").find(r.url)?.groupValues?.get(1).orEmpty()
        val wave: (Int) -> String = {
            """{"id":$it,"author":"spike-bob","permlink":"w$it","title":"","body":"Wave $it","json_metadata":{"tags":["waves"]},"timestamp":"2026-10-06T11:00:00+00:00",
               "pending_payout_value":"0.100 HBD","net_votes":2,"children":1,"host":"ecency.waves","_cursor":"$it",
               "video":{"platform":"3speak","author":"spike-bob","permlink":"v$it","embed_url":"https://play.3speak.tv/embed?v=spike-bob/v$it"}}"""
        }
        val (after, body) = when {
            r.url.endsWith("/notifications") -> ProfileFixtures.body(r).getValue("since").jsonPrimitive.content.let { since ->
                since to rows(since, 3) { """{"id":"n$it","type":"follow","source":"a","read":1}""" }
            }
            "/referrals/" in r.url && "/stats" !in r.url -> param("max_id").let { max -> max to rows(max, 3) { """{"id":$it,"username":"u$it"}""" } }
            "/bookmarks?" in r.url -> param("offset").let { at ->
                at.trimStart('0') to """{"data":${rows(at, 20) { """{"_id":"b$it","author":"a","permlink":"p$it"}""" }},"pagination":{"has_next":true,"offset":$at,"limit":20}}"""
            }
            "/waves/feed" in r.url || "/waves/shorts" in r.url -> param("cursor").let { it to rows(it, param("limit").toInt(), wave) }
            else -> return HttpResult(200, "[]")
        }
        asked += after
        return if (down) HttpResult(500, "") else HttpResult(200, body)
    }

    private fun rpc(req: Sent): HttpResult? {
        fun param(name: String) = req.params.jsonObject[name]?.jsonPrimitive?.content.orEmpty()
        val (after, body) = when (req.method) {
            "bridge.get_community" -> return FakeTransport.result(req, CommunityNode.community())
            "bridge.list_subscribers" -> param("last").let { it to rows(it, 100) { n -> """["user${n.toString().padStart(5, '0')}","guest",null,""]""" } }
            "bridge.account_notifications" -> param("last_id").let { it to rows(it, 50) { n -> """{"id":"$n","msg":"@a subscribed","url":"","date":"2026-10-06T11:00:00","type":"subscribe","score":1}""" } }
            "bridge.get_ranked_posts" -> param("start_permlink").let { it to rows(it, param("limit").toInt()) { n -> Fixtures.entry("a", "p$n") } }
            else -> return null
        }
        asked += after
        return if (down) HttpResult(500, "") else FakeTransport.result(req, body)
    }

    private class Listed(val name: String, val start: () -> Unit, val refresh: () -> Unit, val loadMore: () -> Unit, val shown: () -> Int, val waits: () -> Boolean)

    private fun lists(env: AppEnvironment): List<Listed> {
        val refer = env.referModel()
        val bookmarks = env.bookmarksModel(0)
        val members = CommunityMembersModel(env, "hive-100001", "Test Square")
        val activities = CommunityActivitiesModel(env, "hive-100001", "Test Square")
        val feed = env.feedModel(FeedSource.Ranked(RankedSort.TRENDING))
        val waves = WavesFeedModel(env, WavesFeedKind.Container("ecency.waves"))
        val shorts = ShortsModel(env)
        return listOf(
            Listed("notifications", { env.notifications.start(); env.notifications.show() }, env.notifications::refresh, env.notifications::loadMore, { env.notifications.current.items.size }) { env.notifications.current.isLoadingMore },
            Listed("referrals", refer::start, refer::refresh, refer::loadMore, { refer.current.rows.size }) { refer.current.isLoadingMore },
            Listed("bookmarks", bookmarks::start, bookmarks::refresh, { bookmarks.loadMore(BookmarksTab.BOOKMARKS) }, { bookmarks.current.bookmarks.items.size }) { bookmarks.current.bookmarks.isLoadingMore },
            Listed("members", members::start, members::refresh, members::loadMore, { members.current.members.count { it.account.startsWith("user") } }) { members.current.loadingMore },
            Listed("community activities", activities::start, activities::refresh, activities::loadMore, { activities.current.items.size }) { activities.current.loadingMore },
            Listed("feed", feed::start, feed::refresh, feed::loadMore, { feed.current.items.size }) { feed.current.isLoadingMore },
            Listed("waves", waves::start, waves::refresh, waves::loadMore, { waves.current.items.size }) { waves.current.isLoadingMore },
            Listed("shorts", shorts::start, shorts::refresh, shorts::loadMore, { shorts.current.items.size }) { shorts.current.isLoadingMore },
        )
    }

    private fun TestScope.eachList(check: (Listed) -> Unit) {
        val app = TestApp(this, handler = ProfileFixtures.chain(rpc = ::rpc))
        app.authBackend.rest = ::rest
        with(ProfileFixtures) { signIn(app) }
        app.env.appLock.start()
        testScheduler.advanceUntilIdle()
        for (list in lists(app.env)) {
            list.start()
            testScheduler.runCurrent()
            settle()
            asked.clear()
            check(list)
        }
    }

    /** What is on its way arrives; the minute's reads of the waves do not start. */
    private fun TestScope.settle() {
        testScheduler.advanceTimeBy(10)
        testScheduler.runCurrent()
    }

    @Test
    fun thePageAskedForDuringARefreshFollowsItOnce() = runTest {
        val wrong = mutableListOf<String>()
        eachList { list ->
            val first = list.shown()
            assertNotNull(first.takeIf { it > 0 }, "${list.name}: a first page")
            list.refresh()
            repeat(3) { list.loadMore() }
            settle()
            if (list.shown() != 2 * first || asked.size != 2) wrong += "${list.name}: ${list.shown()} of ${2 * first} rows, asked $asked"
        }
        assertEquals(emptyList(), wrong)
    }

    /** The rows of a next page ask for the one after it: what is asked while one is on its way counts for that one. */
    @Test
    fun aPageAskedForWhileOneIsOnItsWayIsThatOne() = runTest {
        val wrong = mutableListOf<String>()
        eachList { list ->
            val first = list.shown()
            repeat(3) { list.loadMore() }
            settle()
            if (list.shown() != 2 * first || asked.size != 1) wrong += "${list.name}: ${list.shown()} of ${2 * first} rows, asked $asked"
        }
        assertEquals(emptyList(), wrong)
    }

    /** A refresh takes the place of the page on its way: the spinner of that page goes too. */
    @Test
    fun aRefreshEndsTheWaitForTheNextPage() = runTest {
        val wrong = mutableListOf<String>()
        eachList { list ->
            val first = list.shown()
            list.loadMore()
            list.refresh()
            settle()
            if (list.shown() != first || list.waits()) wrong += "${list.name}: ${list.shown()} of $first rows, still waiting ${list.waits()}"
        }
        assertEquals(emptyList(), wrong)
    }

    @Test
    fun withoutANetworkNothingIsAskedAgainAndAgain() = runTest {
        val wrong = mutableMapOf<String, List<String>>()
        eachList { list ->
            val first = list.shown()
            down = true
            list.refresh()
            list.loadMore()
            repeat(5) { settle() }
            assertEquals(first, list.shown(), list.name)
            if (asked.count { it.isNotEmpty() } > 1) wrong[list.name] = asked.toList()
            down = false
        }
        assertEquals(emptyMap(), wrong)
    }

    @Test
    fun theOlderMessagesAskedForDuringARefreshFollowIt() = runTest {
        val f = ChatFixture(this)
        f.start()
        f.chat.pageSize = 16
        repeat(60) { f.chat.incoming("ch-ecency", "said $it"); f.run(1_000) }
        f.env.chat.hint("ch-ecency", ChatHint(null, "Ecency", emptyMap()), ChatFixture.USER)
        val m = f.env.chat.threadModel("ch-ecency", "O").also { it.setActive(true); it.start(); f.run(1_000) }
        try {
            val first = m.current.items.size
            m.refresh()
            repeat(3) { m.loadMore() }
            f.run(1_000)
            assertEquals(2 * first, m.current.items.size)
            repeat(3) { m.loadMore() }
            f.run(1_000)
            assertEquals(3 * first, m.current.items.size, "a page asked for while one is on its way is that one")
        } finally {
            m.close()
            f.run(1)
        }
    }
}
