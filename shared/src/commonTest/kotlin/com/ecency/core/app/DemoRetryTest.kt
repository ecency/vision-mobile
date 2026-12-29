package com.ecency.core.app

import com.ecency.core.auth.AuthHttpRequest
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** The demo run whose next pages wait for a Retry (`-demoNetwork retry`): what its lists show after it. */
class DemoRetryTest {
    @AfterTest
    fun off() {
        DemoRetry.on = false
    }

    @Test
    fun theNextPageOfEachListIsRefusedAtFirstThenBringsRowsOfItsOwn() = runTest {
        DemoRetry.on = true
        var now = 1_791_288_000_000L
        val http = DemoAuthServices.create({ now }).http
        val hive = DemoHiveTransport { now / 1000 }
        suspend fun rows(path: String, body: String): Pair<Int, List<String>> {
            val answer = if (path == "hive") hive.post("https://demo-hive.invalid", body) else http.send(AuthHttpRequest("POST", "https://ecency.com/private-api/$path", emptyMap(), body))
            return answer.status to Regex(""""(?:id|_id|tag|_cursor)":"([^"]+)"""").findAll(answer.body).map { it.groupValues[1] }.toList()
        }
        fun activities(last: String) = """{"jsonrpc":"2.0","id":7,"method":"bridge.account_notifications","params":{"account":"hive-100001","limit":50$last}}"""
        val lists = mapOf(
            "notifications" to listOf("notifications" to """{"since":""}""", "notifications" to """{"since":"n-10"}"""),
            "bookmarks" to listOf("bookmarks?offset=0", "bookmarks?offset=2").map { it to "" },
            "favourites" to listOf("favorites?offset=0", "favorites?offset=2").map { it to "" },
            "tags" to listOf("favorite-tags?offset=0", "favorite-tags?offset=2").map { it to "" },
            "reels" to listOf("waves/shorts?limit=20", "waves/shorts?limit=20&cursor=c-20").map { it to "" },
            "activities" to listOf("hive" to activities(""), "hive" to activities(""","last_id":"50"""")),
        )
        for ((name, asked) in lists) {
            val (first, next) = asked
            val shown = rows(first.first, first.second).second
            assertEquals(503, rows(next.first, next.second).first, name)
            now += 3_000
            val (status, more) = rows(next.first, next.second)
            assertEquals(listOf(200, true, emptyList<String>()), listOf(status, more.isNotEmpty(), more.filter { it in shown }), "$name: $more")
        }
    }
}
