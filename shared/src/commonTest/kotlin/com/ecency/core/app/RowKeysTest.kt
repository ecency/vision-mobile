package com.ecency.core.app

import com.ecency.core.api.FakeTransport
import com.ecency.core.api.Sent
import com.ecency.core.api.rebloggedBy
import com.ecency.core.api.rpc.HttpResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The screens tell a list's rows apart by a key and cannot hold one twice, so a row that comes twice stands in the list
 * once, where it was first: in one answer, and in a page that repeats rows of the page before (something new came in
 * between, or the page starts with the row the last one ended with).
 */
class RowKeysTest {
    private fun rows(vararg rows: String) = rows.joinToString(",", "[", "]")

    private fun TestScope.app(rpc: (Sent) -> String?, http: (String) -> String?): TestApp =
        TestApp(this, handler = ProfileFixtures.chain(rpc = { req -> rpc(req)?.let { FakeTransport.result(req, it) } })).also { app ->
            app.authBackend.rest = { r -> http(r.url)?.let { HttpResult(200, it) } }
            app.authBackend.privateApi = { r -> HttpResult(200, http(r.url) ?: "{}") }
            with(ProfileFixtures) { signIn(app) }
        }

    @Test
    fun aRowThatIsTwiceInAnAnswerIsShownOnce() = runTest {
        fun comment(author: String, more: String) = """{"author":"$author","permlink":"p","body":"b","created":"2026-10-01T00:00:00",$more}"""
        fun reply(author: String) = comment(author, """"depth":2,"parent_author":"top","parent_permlink":"p"""")
        val user = TestApp.USER
        val env = app(rpc = { req ->
            when (req.method) {
                "bridge.list_communities" -> rows("""{"name":"a","title":"First"}""", """{"name":"b"}""", """{"name":"a","title":"Second"}""")
                "bridge.list_all_subscriptions" -> rows("""["a","First","guest",""]""", """["b","B","guest",""]""", """["a","Second","guest",""]""")
                "condenser_api.lookup_accounts", "condenser_api.get_reblogged_by" -> """["a","b","a"]"""
                "condenser_api.get_trending_tags" -> rows("""{"name":"a"}""", """{"name":"b"}""", """{"name":"a"}""")
                "bridge.get_discussion_v2" ->
                    """{"r":${comment("root", """"depth":0,"replies":["top/p"]""")},"t":${comment("top", """"depth":1,"parent_author":"root","parent_permlink":"p","replies":["a/p","b/p","a/p"]""")},"a":${reply("a")},"b":${reply("b")}}"""
                else -> null
            }
        }, http = { url ->
            when {
                "/leaderboard/" in url -> rows("""{"_id":"a","count":9}""", """{"_id":"b","count":8}""", """{"_id":"a","count":7}""")
                "/point-list" in url -> rows("""{"id":2,"memo":"a"}""", """{"id":1,"memo":"b"}""", """{"id":2,"memo":"c"}""")
                "/search-path" in url -> """["a","b","a"]"""
                url.endsWith("/delegations") -> """{"incoming_delegations":[{"delegator":"a","amount":"9000000"},{"delegator":"b","amount":"8000000"},{"delegator":"a","amount":"7000000"}]}"""
                "/api/mattermost/" in url -> rows("""{"id":"a","create_at":3}""", """{"id":"b","create_at":2}""", """{"id":"a","create_at":1}""")
                else -> null
            }
        }).env
        val lists = mapOf<String, suspend () -> List<String>>(
            "communities" to { env.communityApi.communities().map { it.name } },
            "followed communities" to { env.communityApi.subscriptions(user).map { it.community } },
            "account names" to { env.communityApi.lookupAccounts("a") },
            "tags" to { env.communityApi.trendingTags() },
            "rebloggers" to { env.api.hive.rebloggedBy("a", "p") },
            "replies" to { env.api.posts.getDiscussion("root", "p").threads.single().replies.map { it.comment.author } },
            "leaderboard" to { env.notificationsApi.leaderboard("day").map { it.username } },
            "points" to { env.walletApi.pointHistory(user).map { it.memo!! } },
            "posts to promote" to { env.searchApi.searchPath("a") },
            "delegations" to { env.walletApi.incomingDelegations("a").map { it.account } },
            "chat channels" to { env.chat.api.channels("token").map { it.id } },
            "chat people" to { env.chat.api.searchUsers("token", "ab").map { it.id } },
            "chat messages" to { env.chat.api.posts("token", "c", null, null).posts.map { it.id } },
            "pinned messages" to { env.chat.api.pinned("token", "c").map { it.id } },
            "chat members" to { env.chat.api.members("token", "c").map { it.userId } },
        )
        assertEquals(emptyMap(), lists.mapValues { it.value() }.filterValues { it != listOf("a", "b") }, "not each row once")
    }

    @Test
    fun aRequestOrAnUndelegationThatComesTwiceIsShownOnce() = runTest {
        fun order(id: Int, base: String) = """{"id":$id,"created":"2026-10-06T00:00:00","expiration":"2026-10-07T00:00:00","seller":"spike-voter","orderid":$id,"for_sale":1000,"sell_price":{"base":"$base HIVE","quote":"0.250 HBD"}}"""
        fun undelegation(id: String, amount: Long) = """{$id"delegator":"spike-voter","vesting_shares":{"amount":"$amount","precision":6,"nai":"@@000000037"},"expiration":"2026-10-09T00:00:00"}"""
        val w = WalletWorld(this)
        listOf("get_account_history", "get_collateralized_conversion_requests", "find_recurrent_transfers", "get_vesting_delegations").forEach { w.rpc["condenser_api.$it"] = { "[]" } }
        w.rpc["condenser_api.get_savings_withdraw_from"] = { rows(*Array(2) { """{"id":1,"from":"spike-voter","to":"spike-voter","memo":"","request_id":7,"amount":"1.000 HIVE","complete":"2026-10-08T00:00:00"}""" }) }
        w.rpc["condenser_api.get_conversion_requests"] = { rows(*Array(2) { """{"id":2,"owner":"spike-voter","requestid":7,"amount":"2.000 HIVE","conversion_date":"2026-10-08T00:00:00"}""" }) }
        w.rpc["condenser_api.get_open_orders"] = { rows(order(3, "1.000"), order(4, "2.000"), order(3, "1.000")) }
        w.rpc["database_api.find_vesting_delegation_expirations"] = {
            // two without a number are two, however alike they look
            """{"delegations":${rows(undelegation("\"id\":9,", 10_000_000_000), undelegation("\"id\":9,", 10_000_000_000), undelegation("", 20_000_000_000), undelegation("", 20_000_000_000))}}"""
        }
        w.env.wallet.start()
        val details = w.env.assetDetailsModel("HIVE")
        details.start()
        val delegations = w.env.delegationsModel(w.user, DetailsSheet.OUTGOING_DELEGATIONS)
        delegations.start()
        testScheduler.advanceUntilIdle()
        assertEquals(
            listOf("open_order 1.000 HIVE", "open_order 2.000 HIVE", "withdraw_savings 1.000 HIVE", "convert_request 2.000 HIVE"),
            details.current.pending.map { "${it.textKey} ${it.value}" },
        )
        assertEquals(listOf("5.000 HP", "10.000 HP", "10.000 HP"), delegations.current.rows.map { it.hp })
        assertEquals(3, delegations.current.rows.map { it.account }.toSet().size)
        listOf(details, delegations).forEach { it.close() }
    }

    @Test
    fun aPageThatRepeatsRowsAddsOnlyTheNewOnes() = runTest {
        fun names(from: Int, count: Int) = (from until from + count).map { "n${1000 + it}" }
        // the first page has a row twice, and the second starts with rows of the first
        fun page(limit: Int, first: Boolean, row: (String) -> String) =
            (if (first) names(0, limit - 1) + names(0, 1) else names(limit - 4, 5) + names(limit - 4, 1)).joinToString(",", "[", "]", transform = row)
        fun text(e: Any?) = (e as? JsonPrimitive)?.takeIf { it != JsonNull }?.contentOrNull
        val env = app(rpc = { req ->
            val p = req.params
            when (req.method) {
                "condenser_api.get_followers" -> page(text((p as JsonArray)[3])!!.toInt(), text(p[1]) == null) { """{"follower":"$it"}""" }
                "bridge.list_subscribers" -> page(text((p as JsonObject)["limit"])!!.toInt(), text(p["last"]) == null) { """["$it","guest","",""]""" }
                "bridge.account_notifications" -> page(text((p as JsonObject)["limit"])!!.toInt(), text(p["last_id"]) == null) { """{"id":"$it","type":"vote","msg":"m","date":"2026-10-01T00:00:00"}""" }
                "bridge.get_community" -> """{"name":"hive-1","title":"C","team":[]}"""
                else -> null
            }
        }, http = { url ->
            if ("format=wrapped" !in url) return@app null
            val first = "offset=0&" in url
            val limit = url.substringAfter("limit=").toInt()
            """{"data":${page(limit, first) { """{"_id":"$it","author":"$it","permlink":"p","account":"$it","tag":"$it","timestamp":0}""" }},"pagination":{"has_next":$first}}"""
        }).env
        val follows = env.followsModel("alice", following = false, count = 1)
        val saved = env.bookmarksModel(0)
        val log = CommunityActivitiesModel(env, "hive-1", "C")
        val members = CommunityMembersModel(env, "hive-1", "C")
        listOf(follows::start, saved::start, log::start, members::start).forEach { it() }
        testScheduler.advanceUntilIdle()
        follows.loadMore()
        BookmarksTab.entries.forEach(saved::loadMore)
        log.loadMore()
        members.loadMore()
        testScheduler.advanceUntilIdle()
        val lists = mapOf(
            "followers" to (100 to follows.current.rows.map { it.name }),
            "bookmarks" to (20 to saved.current.bookmarks.items.map { it.author }),
            "favourites" to (20 to saved.current.favorites.items.map { it.account }),
            "followed tags" to (100 to saved.current.tags.items.map { it.tag }),
            "community log" to (50 to log.current.items.map { it.id }),
            "community members" to (100 to members.current.members.map { it.account }),
        )
        // the first page had one row less than its size, the second two new ones
        assertEquals(emptyMap(), lists.filterValues { (size, shown) -> shown != names(0, size + 1) }, "not each row once, in order")
        listOf(follows, saved, log, members).forEach { it.close() }
    }
}
