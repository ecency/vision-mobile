package com.ecency.core.app

import com.ecency.core.api.AccountPostsSort
import com.ecency.core.api.FakeTransport
import com.ecency.core.api.Fixtures.entry
import com.ecency.core.api.RankedSort
import com.ecency.core.api.ecency.AccountRecapResult
import com.ecency.core.api.ecency.RECAP_VECTORS
import com.ecency.core.api.rpc.HttpResult
import com.ecency.core.api.search.SearchSort
import com.ecency.core.api.waves.WavesFeedParams
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals

/** What other people wrote is read from an answer on the render threads, so the screen goes on while it is read. */
class AnswerParsingTest {
    private val rows = """[${entry("alice", "one")},${entry("bob", "two")}]"""

    @Test
    fun listsOfPostsAreReadOffTheMainThread() = runTest {
        val app = TestApp(this) { request ->
            FakeTransport.result(request, if ("get_post" in request.method) entry("alice", "one") else rows)
        }
        app.authBackend.rest = { HttpResult(200, rows) }
        val hive = app.env.api.hive
        val reads = mapOf<String, suspend () -> Int?>(
            "ranked feed" to { hive.rankedPosts(RankedSort.TRENDING).size },
            "account feed" to { hive.accountPosts("alice", AccountPostsSort.POSTS).size },
            "discussion" to { hive.discussion("alice", "one", "")?.size },
            "post" to { hive.post("alice", "one")?.let { 2 } },
            "opened post" to { hive.postVerified("alice", "one")?.let { 2 } },
            "promoted" to { app.env.rest.promotedEntries().size },
            "waves" to { app.env.waves.api.feed(WavesFeedParams()).entries.size },
        )
        val onMain = reads.filterValues { read ->
            val before = app.render.dispatches
            assertEquals(2, read())
            // the answer's text, then its posts
            app.render.dispatches < before + 2
        }
        assertEquals(emptySet(), onMain.keys)
    }

    @Test
    fun listsFromEcencysServersAreReadOffTheMainThread() = runTest {
        val app = TestApp(this, handler = ProfileFixtures.chain())
        with(ProfileFixtures) { signIn(app) }
        app.env.appLock.start()
        testScheduler.advanceUntilIdle()
        val env = app.env
        val user = TestApp.USER
        val row = """{"id":1,"_id":"1","title":"t","body":"b","author":"a","permlink":"p","account":"a","tag":"t","username":"a",""" +
            """"url":"https://images.ecency.com/a.png","type":"follow","source":"a","description":"d","duration":7,"price":1,"count":1}"""
        val list = "[$row]"
        val chat = """[{"id":"1"}]"""
        val recap = RECAP_VECTORS.first { it.name == "account_ok" }
        val reads = mapOf<String, Pair<String, suspend () -> Int>>(
            "search" to ("""{"hits":1,"results":$list}""" to { env.searchApi.search("q", SearchSort.NEWEST).hits.size }),
            "paths" to ("""["a/p"]""" to { env.searchApi.searchPath("a").size }),
            "drafts" to (list to { env.editorApi.drafts(user, 0).items.size }),
            "schedules" to (list to { env.editorApi.schedules(user, 0).items.size }),
            "uploads" to (list to { env.editorApi.images(user, 0).items.size }),
            "snippets" to (list to { env.editorApi.snippets(user, 0).items.size }),
            "bookmarks" to (list to { env.accountApi.bookmarks(user, 0).items.size }),
            "favourites" to (list to { env.accountApi.favorites(user, 0).items.size }),
            "followed tags" to (list to { env.accountApi.favoriteTags(user, 0).items.size }),
            "Pro members" to ("""{"members":["a"]}""" to { env.accountApi.proMembers().size }),
            "notifications" to (list to { env.notificationsApi.notifications(user, null, "").size }),
            "leaderboard" to (list to { env.notificationsApi.leaderboard("day").size }),
            "referrals" to (list to { env.onboardingApi.referrals(user, null).items.size }),
            "announcements" to (list to { env.onboardingApi.announcements().size }),
            "prices" to (list to { env.walletApi.prices(user, "boost-plus-price").size }),
            "delegations" to ("""{"incoming_delegations":[{"delegator":"a","amount":"1"}]}""" to { env.walletApi.incomingDelegations(user).size }),
            "chats" to (chat to { env.chat.api.channels("token").size }),
            "chats found" to (chat to { env.chat.api.searchChannels("token", "chat").size }),
            "people found" to (chat to { env.chat.api.searchUsers("token", "chat").size }),
            "messages" to (chat to { env.chat.api.posts("token", "1", before = null, viewerId = null).posts.size }),
            "pinned messages" to (chat to { env.chat.api.pinned("token", "1").size }),
            "digests" to ("""{"subscriptions":[{"id":"1","type":"own","target":"a"}]}""" to { env.digest.api.subscriptions(user).size }),
            // read once, before the recap that leaves its posts out
            "posts not shown" to ("""{"posts":["@a/p"]}""" to { env.dmcaPosts.posts().size }),
            "recap" to (recap.body!! to { (env.recapApi.account(2026, "recap-writer") as AccountRecapResult.Ok).recap.supporters.size }),
        )
        val onMain = reads.filter { (name, asked) ->
            app.authBackend.rest = { HttpResult(200, asked.first) }
            val before = app.render.dispatches
            assertEquals(1, asked.second(), name)
            app.render.dispatches == before
        }
        assertEquals(emptySet(), onMain.keys)
    }

    /** Cancelling its caller must not turn a transaction the node took into one that was not answered. */
    @Test
    fun theAnswerToABroadcastIsReadWhereItArrives() = runTest {
        val app = TestApp(this) { FakeTransport.result(it, "{}") }
        val transaction = """[{"ref_block_num":1,"ref_block_prefix":1,"expiration":"2026-10-06T12:01:00","operations":[],"extensions":[],"signatures":[]}]"""
        app.env.api.client.broadcast("condenser_api.broadcast_transaction", Json.parseToJsonElement(transaction), failoverUntilMillis = 0)
        assertEquals(0, app.render.dispatches)
    }
}
