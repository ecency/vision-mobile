package com.ecency.core.app

import com.ecency.core.api.FakeTransport
import com.ecency.core.api.Fixtures.entry
import com.ecency.core.api.Sent
import com.ecency.core.api.model.PostKey
import com.ecency.core.api.rpc.HttpResult
import com.ecency.core.l10n.L
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * @ecency/sdk 2.11.0 getModeratedAuthorsQueryOptions (web #2255): comments by accounts @ecency mutes or @hiveio
 * blacklists start covered behind a warning for every reader, except the reader's own.
 */
class ModeratedCommentsTest {
    private fun discussion() = """{
        "alice/root": ${entry("alice", "root", replies = listOf("bob/c-bob", "carol/c-carol", "dave/c-dave"))},
        "bob/c-bob": ${entry("bob", "c-bob", parent = "alice" to "root")},
        "carol/c-carol": ${entry("carol", "c-carol", parent = "alice" to "root")},
        "dave/c-dave": ${entry("dave", "c-dave", parent = "alice" to "root")}
    }"""

    private fun names(vararg n: String) = n.joinToString(",", "[", "]") { """{"name":"$it","blacklist_description":"","muted_list_description":""}""" }

    /** Answers per list: the JSON result, or null for a failed read. */
    private class Lists(var ecency: String? = "[]", var hiveio: String? = "[]") {
        val asked = mutableListOf<String>()
    }

    private fun app(scope: TestScope, lists: Lists, bots: String = "[]"): TestApp {
        val app = TestApp(scope) { req -> answer(req, lists) }
        app.authBackend.rest = { r -> if (r.url.endsWith("/private-api/public/bots")) HttpResult(200, bots) else null }
        return app
    }

    private fun FakeTransport.answer(req: Sent, lists: Lists): HttpResult = when (req.method) {
        "bridge.get_post" -> FakeTransport.result(req, entry("alice", "root"))
        "bridge.get_discussion" -> FakeTransport.result(req, discussion())
        "bridge.get_follow_list" -> {
            val p = req.params.jsonObject
            val list = "${p["observer"]?.jsonPrimitive?.content}/${p["follow_type"]?.jsonPrimitive?.content}"
            lists.asked += list
            when (list) {
                "ecency/muted" -> lists.ecency
                "hiveio/blacklisted" -> lists.hiveio
                else -> null
            }?.let { FakeTransport.result(req, it) } ?: HttpResult(500, "")
        }
        else -> TestApp.chain(req) ?: HttpResult(500, "")
    }

    private fun PostModel.comment(author: String) = current.comments.single { it.post.author == author }

    private fun PostModel.flagged(author: String): Boolean = comment(author).card.let { it.isMuted && it.mutedText == L.comments.flaggedAccountWarning }

    @Test
    fun aCommentByAnAccountOnEitherListIsCoveredWithTheWarning() = runTest {
        val lists = Lists(ecency = names("bob"), hiveio = names("dave"))
        val app = app(this, lists)
        val model = app.env.postModel("alice", "root")
        model.start()
        testScheduler.advanceUntilIdle()
        assertTrue(model.flagged("bob"), "${model.comment("bob").card}")
        assertTrue(model.flagged("dave"), "${model.comment("dave").card}")
        assertFalse(model.comment("carol").card.isMuted)
        assertNull(model.comment("carol").card.mutedText)
        assertEquals(setOf("ecency/muted", "hiveio/blacklisted"), lists.asked.toSet())
        model.close()
    }

    @Test
    fun theReadersOwnCommentIsNeverCoveredAsFlagged() = runTest {
        val app = app(this, Lists(ecency = names("bob")))
        app.signIn("bob")
        app.env.session.start()
        testScheduler.advanceUntilIdle()
        val model = app.env.postModel("alice", "root")
        model.start()
        testScheduler.advanceUntilIdle()
        assertFalse(model.comment("bob").card.isMuted, "${model.comment("bob").card}")
        model.close()
    }

    /** Web: the bot section shows replies in full, so a flagged account is never treated as a bot. */
    @Test
    fun aFlaggedBotStaysACoveredComment() = runTest {
        val app = app(this, Lists(hiveio = names("carol")), bots = """["carol","dave"]""")
        val model = app.env.postModel("alice", "root")
        model.start()
        testScheduler.advanceUntilIdle()
        assertTrue(model.flagged("carol"), "${model.current.comments.map { it.key }}")
        assertEquals(listOf(PostKey("dave", "c-dave")), model.current.botComments.map { it.key })
        model.close()
    }

    @Test
    fun oneListFailingStillCoversTheOthersAccounts() = runTest {
        val app = app(this, Lists(ecency = names("bob"), hiveio = null))
        val model = app.env.postModel("alice", "root")
        model.start()
        testScheduler.advanceUntilIdle()
        assertTrue(model.flagged("bob"))
        model.close()
    }

    @Test
    fun aListAnsweringSomethingElseThanAListCountsAsFailed() = runTest {
        val lists = Lists(ecency = names("bob"))
        val app = app(this, lists)
        app.env.postModel("alice", "root").apply { start(); testScheduler.advanceUntilIdle(); close() }
        // stale: asked again, the ecency list answers an object, the hiveio list newly has dave
        app.now += ModeratedAuthors.STALE_MILLIS + 1
        lists.ecency = """{"name":"bob"}"""
        lists.hiveio = names("dave")
        val model = app.env.postModel("alice", "root")
        model.start()
        testScheduler.advanceUntilIdle()
        assertTrue(model.flagged("bob"), "an outage is not a delisting: bob from the last answer")
        assertTrue(model.flagged("dave"))
        model.close()
    }

    @Test
    fun bothListsFailingShowTheThreadAndAskAgainOnTheNextOpen() = runTest {
        val lists = Lists(ecency = null, hiveio = null)
        val app = app(this, lists)
        val first = app.env.postModel("alice", "root")
        first.start()
        testScheduler.advanceUntilIdle()
        assertEquals(3, first.current.comments.size)
        assertFalse(first.current.comments.any { it.card.isMuted })
        first.close()
        lists.ecency = names("bob")
        lists.hiveio = "[]"
        val again = app.env.postModel("alice", "root")
        again.start()
        testScheduler.advanceUntilIdle()
        assertTrue(again.flagged("bob"), "a failed read is not kept for the stale time")
        again.close()
    }

    @Test
    fun theListsAreReadOncePerStaleTime() = runTest {
        val lists = Lists(ecency = names("bob"))
        val app = app(this, lists)
        repeat(2) { app.env.postModel("alice", "root").apply { start(); testScheduler.advanceUntilIdle(); close() } }
        assertEquals(2, lists.asked.size, "${lists.asked}")
        app.now += ModeratedAuthors.STALE_MILLIS + 1
        app.env.postModel("alice", "root").apply { start(); testScheduler.advanceUntilIdle(); close() }
        assertEquals(4, lists.asked.size, "${lists.asked}")
    }

    /** A list taken off: the account shows normally again once the list is read again. */
    @Test
    fun anAccountTakenOffTheListShowsAgainAfterTheStaleTime() = runTest {
        val lists = Lists(hiveio = names("bob"))
        val app = app(this, lists)
        app.env.postModel("alice", "root").apply { start(); testScheduler.advanceUntilIdle(); close() }
        lists.hiveio = "[]"
        app.now += ModeratedAuthors.STALE_MILLIS + 1
        val model = app.env.postModel("alice", "root")
        model.start()
        testScheduler.advanceUntilIdle()
        assertFalse(model.comment("bob").card.isMuted)
        model.close()
    }

    /** RN CommentView hideContent: a comment by an author the reader muted is covered too. */
    @Test
    fun aCommentByAnAuthorTheReaderMutedIsCovered() = runTest {
        val app = app(this, Lists())
        app.env.mutedAuthors += "carol"
        val model = app.env.postModel("alice", "root")
        model.start()
        testScheduler.advanceUntilIdle()
        val card = model.comment("carol").card
        assertTrue(card.isMuted, "$card")
        assertEquals(UiCopy.MUTED, card.mutedText)
        model.close()
    }
}
