package com.ecency.core.api

import com.ecency.core.api.model.Post
import com.ecency.core.api.rpc.HttpResult
import com.ecency.core.app.TestApp
import com.ecency.core.auth.FakeAuthHttp
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** SDK getSimilarEntriesQueryOptions' filter: not the post itself, no nsfw tag, one per author, at most 4. */
class SimilarEntriesTest {
    private fun result(author: String, permlink: String, vararg tags: String) =
        """{"author":"$author","permlink":"$permlink","title":"T $permlink","tags":[${tags.joinToString(",") { "\"$it\"" }}],"created_at":"2026-11-01T00:00:00"}"""

    @Test
    fun theNsfwTagInAnyCaseOrSpacingLeavesAnEntryOut() = runTest {
        val rows = listOf(
            result("alice", "self", "photo"),
            result("bob", "upper", "NSFW"),
            result("carol", "spaced", " nsfw "),
            result("dave", "plain", "nsfw"),
            result("erin", "one", "photo"),
            result("erin", "two", "photo"),
            result("frank", "art", "nsfwart"),
        )
        val http = FakeAuthHttp { HttpResult(200, """{"results":[${rows.joinToString(",")}]}""") }
        val found = EcencyRestApi(http).similarEntries("alice", "self", "t", "b", listOf("photo"), "2026-01-01T00:00:00")
        // the post itself, every nsfw-tagged entry and a second one of erin's are left out; a tag that only contains
        // the word stays
        assertEquals(listOf("erin/one", "frank/art"), found.map { "${it.author}/${it.permlink}" })
    }

    /** SDK toMltExcerpt: the wording of the start of the post, without markup and addresses, cut at 3,000 characters. */
    @Test
    fun theExcerptIsTheWordingOfTheStart() {
        fun strip(body: String) = com.ecency.core.app.SimilarEntriesModel.strip(body)
        assertEquals("See the hills today", strip("See ![a](https://x.example/a.png) the [hills](https://x.example) <b>today</b>\n\nhttps://x.example/b"))
        assertEquals("a".repeat(2_999), strip("a".repeat(2_999) + " " + "b".repeat(10)), "no space where it is cut")
        assertEquals("start", strip("start" + " ".repeat(30_000) + "end"), "only the start is read")
    }

    /** The pictures the model gives two entries with these `img_url` values (JSON). */
    private fun TestScope.pictures(first: String, second: String, server: String = TestApp.PROXY): List<String?> {
        val app = TestApp(this) { req -> TestApp.chain(req) ?: HttpResult(500, "") }
        app.env.setImageServer(server)
        val rows = listOf("bob" to first, "carol" to second).joinToString(",") { (author, image) -> """{"author":"$author","permlink":"p","title":"T","tags":[],"img_url":$image}""" }
        app.authBackend.rest = { r -> if (r.url.endsWith("/search-api/similar")) HttpResult(200, """{"results":[$rows]}""") else null }
        val model = app.env.similarEntriesModel()
        model.start(Post(author = "alice", permlink = "self", title = "t", body = "b"))
        testScheduler.advanceUntilIdle()
        return model.current.entries.map { it.imageUrl }.also { assertEquals(2, it.size) }
    }

    /** RN similarEntryItem (`catchPostImage(img_url, 400, 200)`): never the address the entry names. */
    @Test
    fun aPictureComesFromTheReadersImageServerOrNotAtAll() = runTest {
        for (server in listOf(TestApp.PROXY, "https://img.ecency.com")) {
            for (picture in pictures("\"https://example.com/a.jpg\"", "\"https://images.hive.blog/0x0/https://example.com/b.png\"", server)) {
                assertTrue(picture!!.startsWith("$server/p/") && "width=400&height=200" in picture, picture)
            }
        }
        assertEquals(listOf<String?>(null, null), pictures("\"\"", "null"))
        assertEquals(listOf<String?>(null, null), pictures("\"data:image/png;base64,AAAA\"", "\"/a.jpg\""))
    }
}
