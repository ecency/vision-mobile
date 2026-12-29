package com.ecency.core.app

import com.ecency.core.api.rpc.HttpResult

/**
 * Demo runs only (iOS `-demoNetwork retry`, Android `--es demoNetwork retry` with `demoAuth`): the leaderboard and the
 * pages after the first one of notifications, bookmarks, favourites, followed tags, reels and a community's activities
 * answer with a 503 for the first [REFUSED_MILLIS] after they were asked for, so the error is on screen and its Retry
 * brings them, with a row the list did not have. The second next page of the reels has none, and the one after it, which
 * the apps ask for by themselves, is not refused.
 */
object DemoRetry {
    var on = false

    /** When each of those was first asked for. */
    private val asked = mutableMapOf<String, Long>()

    /** The answer to one of those; null for everything else, which the demo servers answer. */
    fun answer(url: String, body: String?, nowMillis: Long): HttpResult? {
        val request = "$url ${body.orEmpty()}"
        val page = (if (on) WAITS.find(request) else null)?.value ?: return null
        if ("cursor=c-60" !in page && nowMillis - asked.getOrPut(page) { nowMillis } < REFUSED_MILLIS) return HttpResult(503, "offline")
        fun saved(row: String) = """{"data":[$row],"pagination":{"total":3,"limit":20,"offset":2,"has_next":false}}"""
        val rows = when {
            "leaderboard" in page -> return null
            "bookmarks" in page -> saved("""{"_id":"demo-b3","author":"spike-carol","permlink":"fake-post-3","timestamp":0}""")
            "favorites" in page -> saved("""{"_id":"demo-f3","account":"spike-bob","timestamp":0}""")
            "favorite-tags" in page -> saved("""{"tag":"travel"}""")
            "shorts" in page -> when {
                "cursor=c-20" in page -> listOf(DemoAuthServices.demoWave("spike-bob", "clip-next", "One more short", video = true)) + noReels(21..40)
                "cursor=c-40" in page -> noReels(41..60)
                else -> listOf(DemoAuthServices.demoWave("spike-carol", "clip-last", "The last short", video = true))
            }.joinToString(",", "[", "]")
            "since" in page -> if ("n-11" in request) "[]" else {
                """[{"id":"n-11","type":"follow","source":"spike-carol","read":1,"timestamp":${nowMillis / 1000 - 10 * 86400},"follower":"spike-carol","following":"spike-alice"}]"""
            }
            else -> """{"jsonrpc":"2.0","id":${ID.find(request)?.groupValues?.get(1)},"result":[""" +
                """{"id":"49","type":"subscribe","msg":"@spike-dave subscribed to Spike Community","date":"2026-09-30T10:00:00","score":50,"url":"c/hive-100001"}]}"""
        }
        return HttpResult(200, rows)
    }

    /** The rest of a first page of [size] reels: another page follows a full one. */
    fun moreOfAPage(size: Int): List<String> = if (on) noReels(2..size) else emptyList()

    /** Rows without a video. */
    private fun noReels(ids: IntRange): List<String> = ids.map {
        """{"id":$it,"author":"spike-bob","permlink":"no-reel-$it","title":"","body":"","json_metadata":{},"timestamp":"2026-10-06T11:00:00+00:00","host":"ecency.waves","_cursor":"c-$it"}"""
    }

    private const val REFUSED_MILLIS = 3_000L
    private val WAITS = Regex("""/leaderboard/\w+|/(?:bookmarks|favorites|favorite-tags)\?\S*offset=[1-9]|/waves/shorts\?\S*cursor=\S+|"(?:since|last_id)":"\w""")

    /** A JSON-RPC answer carries its request's id. */
    private val ID = Regex(""""id":(\d+)""")
}
