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
    /** [discussionsOk]: discussion reads answered before they start failing (null: never fail). */
    private class Lists(var ecency: String? = "[]", var hiveio: String? = "[]", var discussionsOk: Int? = null) {
        val asked = mutableListOf<String>()

        /** While set, every list read waits for it (a slow node). */
        var hold: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    }

    private fun app(scope: TestScope, lists: Lists, bots: String = "[]"): TestApp {
        val app = TestApp(scope) { req -> answer(req, lists) }
        app.authBackend.rest = { r -> if (r.url.endsWith("/private-api/public/bots")) HttpResult(200, bots) else null }
        return app
    }

    private suspend fun FakeTransport.answer(req: Sent, lists: Lists): HttpResult = when (req.method) {
        "bridge.get_post" -> FakeTransport.result(req, entry("alice", "root"))
        "bridge.get_discussion" -> lists.discussionsOk.let { ok ->
            if (ok != null && ok <= 0) HttpResult(500, "") else FakeTransport.result(req, discussion()).also { lists.discussionsOk = ok?.minus(1) }
        }
        "bridge.get_follow_list" -> {
            val p = req.params.jsonObject
            val list = "${p["observer"]?.jsonPrimitive?.content}/${p["follow_type"]?.jsonPrimitive?.content}"
            lists.asked += list
            lists.hold?.await()
            when (list) {
                "ecency/muted" -> lists.ecency
                "hiveio/blacklisted" -> lists.hiveio
                else -> null
            }?.let { FakeTransport.result(req, it) } ?: HttpResult(500, "")
        }
        else -> TestApp.chain(req) ?: HttpResult(500, "")
    }

    private fun PostModel.comment(author: String) = current.comments.single { it.post.author == author }

    private fun PostModel.flagged(author: String): Boolean = comment(author).card.let { it.isMuted && it.mutedText == L.native.reading.flaggedAccountWarning }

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
        app.monotonic += ModeratedAuthors.STALE_MILLIS + 1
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
    fun bothListsFailingShowTheThreadAndAskAgainAMinuteLater() = runTest {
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
        // review: not on every open, each would wait for the failing nodes again
        val failedReads = lists.asked.size
        app.env.postModel("alice", "root").apply { start(); testScheduler.advanceUntilIdle(); close() }
        assertEquals(failedReads, lists.asked.size, "${lists.asked}")
        app.monotonic += ModeratedAuthors.RETRY_MILLIS + 1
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
        app.monotonic += ModeratedAuthors.STALE_MILLIS + 1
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
        app.monotonic += ModeratedAuthors.STALE_MILLIS + 1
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

    /**
     * Review (ecency/vision-web#2256, a deliberate difference from SDK 2.11.0, which keeps every earlier name): a failed
     * list keeps only its own earlier names; an account the answering list took off shows normally.
     */
    @Test
    fun aFailedListKeepsOnlyItsOwnEarlierNames() = runTest {
        val lists = Lists(ecency = names("bob"), hiveio = names("dave"))
        val app = app(this, lists)
        app.env.postModel("alice", "root").apply { start(); testScheduler.advanceUntilIdle(); close() }
        app.monotonic += ModeratedAuthors.STALE_MILLIS + 1
        lists.ecency = "[]"
        lists.hiveio = null
        val model = app.env.postModel("alice", "root")
        model.start()
        testScheduler.advanceUntilIdle()
        assertFalse(model.comment("bob").card.isMuted, "taken off the list that answered")
        assertTrue(model.flagged("dave"), "kept from the list that failed")
        model.close()
    }

    /** Review: the wall clock moved back after a read does not keep the lists from being read again. */
    @Test
    fun theStaleTimeIsNotTheWallClock() = runTest {
        val lists = Lists(ecency = names("bob"))
        val app = app(this, lists)
        app.env.postModel("alice", "root").apply { start(); testScheduler.advanceUntilIdle(); close() }
        app.now -= 24 * 60 * 60 * 1000L
        app.monotonic += ModeratedAuthors.STALE_MILLIS + 1
        app.env.postModel("alice", "root").apply { start(); testScheduler.advanceUntilIdle(); close() }
        assertEquals(4, lists.asked.size, "${lists.asked}")
    }

    /** Review (RN commentView `isMuted` follows the account's mutes): muting an author covers their comments at once. */
    @Test
    fun mutingAnAuthorCoversTheirCommentsAndUnmutingUncoversThem() = runTest {
        val app = app(this, Lists())
        val model = app.env.postModel("alice", "root")
        model.start()
        testScheduler.advanceUntilIdle()
        assertFalse(model.comment("carol").card.isMuted)
        app.env.setAuthorMuted("carol", true)
        testScheduler.advanceUntilIdle()
        assertEquals(UiCopy.MUTED, model.comment("carol").card.mutedText)
        assertFalse(model.comment("bob").card.isMuted, "only that author")
        app.env.setAuthorMuted("carol", false)
        testScheduler.advanceUntilIdle()
        assertFalse(model.comment("carol").card.isMuted)
        model.close()
    }

    /** Review: the ignore list arriving after the thread was built (a cold start into a post) covers it then. */
    @Test
    fun theReadersMutesArrivingLateCoverTheThread() = runTest {
        val app = app(this, Lists())
        val model = app.env.postModel("alice", "root")
        model.start()
        testScheduler.advanceUntilIdle()
        app.env.mutedAuthors += "dave"
        app.env.emit(AppEvent.MutesLoaded)
        testScheduler.advanceUntilIdle()
        assertTrue(model.comment("dave").card.isMuted)
        model.close()
    }

    /** Review: a flagged comment muted by the reader keeps the flagged warning; unmuting does not uncover it. */
    @Test
    fun unmutingAFlaggedAuthorKeepsTheWarning() = runTest {
        val app = app(this, Lists(hiveio = names("bob")))
        val model = app.env.postModel("alice", "root")
        model.start()
        testScheduler.advanceUntilIdle()
        app.env.setAuthorMuted("bob", true)
        app.env.setAuthorMuted("bob", false)
        testScheduler.advanceUntilIdle()
        assertTrue(model.flagged("bob"))
        model.close()
    }

    /**
     * Review: a slow list read holds the comments back for [PostModel.MODERATION_WAIT_MILLIS] at most; the read goes on
     * and the next thread uses it.
     */
    @Test
    fun aSlowListShowsTheCommentsAfterTheWaitAndTheNextThreadUsesIt() = runTest {
        val lists = Lists(hiveio = names("bob"))
        lists.hold = kotlinx.coroutines.CompletableDeferred()
        val app = app(this, lists)
        val first = app.env.postModel("alice", "root")
        first.start()
        testScheduler.advanceTimeBy(PostModel.MODERATION_WAIT_MILLIS + 1)
        testScheduler.runCurrent()
        assertEquals(3, first.current.comments.size, "shown without the lists")
        assertFalse(first.current.comments.any { it.card.isMuted })
        first.close()
        lists.hold!!.complete(Unit)
        testScheduler.advanceUntilIdle()
        val next = app.env.postModel("alice", "root")
        next.start()
        testScheduler.advanceUntilIdle()
        assertTrue(next.flagged("bob"))
        assertEquals(2, lists.asked.size, "the read that went on was kept: ${lists.asked}")
        next.close()
    }

    /** Review (Codex): the thread still open when a slow read lands covers its flagged comments then, without a reload. */
    @Test
    fun aSlowListCoversTheOpenThreadWhenItLands() = runTest {
        val lists = Lists(hiveio = names("bob"))
        lists.hold = kotlinx.coroutines.CompletableDeferred()
        val app = app(this, lists)
        val model = app.env.postModel("alice", "root")
        model.start()
        testScheduler.advanceTimeBy(PostModel.MODERATION_WAIT_MILLIS + 1)
        testScheduler.runCurrent()
        assertFalse(model.comment("bob").card.isMuted, "shown open after the wait")
        val discussions = app.transport.sent.count { it.method == "bridge.get_discussion" }
        lists.hold!!.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertTrue(model.flagged("bob"), "covered when the read lands: ${model.comment("bob").card}")
        assertFalse(model.comment("carol").card.isMuted)
        assertEquals(discussions, app.transport.sent.count { it.method == "bridge.get_discussion" }, "no reload")
        model.close()
    }

    /** Review (Codex): a bot a late read flags leaves the bot list for the thread, covered, as on a first load. */
    @Test
    fun aSlowListFlaggingABotMovesItIntoTheThread() = runTest {
        val lists = Lists(hiveio = names("carol"))
        lists.hold = kotlinx.coroutines.CompletableDeferred()
        val app = app(this, lists, bots = """["carol","dave"]""")
        val model = app.env.postModel("alice", "root")
        model.start()
        testScheduler.advanceTimeBy(PostModel.MODERATION_WAIT_MILLIS + 1)
        testScheduler.runCurrent()
        assertEquals(setOf("carol", "dave"), model.current.botComments.map { it.post.author }.toSet())
        lists.hold!!.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(PostKey("dave", "c-dave")), model.current.botComments.map { it.key })
        assertTrue(model.flagged("carol"), "${model.current.comments.map { it.key }}")
        model.close()
    }

    /** Review (Codex): a late read flagging a bot covers it at once, also when the read that moves it fails. */
    @Test
    fun aBotALateReadFlagsIsCoveredWhenTheReloadFails() = runTest {
        val lists = Lists(hiveio = names("carol"), discussionsOk = 1)
        lists.hold = kotlinx.coroutines.CompletableDeferred()
        val app = app(this, lists, bots = """["carol","dave"]""")
        val model = app.env.postModel("alice", "root")
        model.start()
        testScheduler.advanceTimeBy(PostModel.MODERATION_WAIT_MILLIS + 1)
        testScheduler.runCurrent()
        assertEquals(setOf("carol", "dave"), model.current.botComments.map { it.post.author }.toSet())
        // the cached discussion is gone (aged out), and reading it again fails
        app.env.api.posts.clearUserData()
        lists.hold!!.complete(Unit)
        testScheduler.advanceUntilIdle()
        val carol = (model.current.comments + model.current.botComments).single { it.post.author == "carol" }
        assertTrue(carol.card.isMuted && carol.card.mutedText == L.native.reading.flaggedAccountWarning, "${carol.card}")
        model.close()
    }

    /** Review: a thread closed while the lists are read does not stop the read; another thread gets its names. */
    @Test
    fun aThreadClosedDuringTheReadLeavesItToTheNext() = runTest {
        val lists = Lists(ecency = names("bob"))
        lists.hold = kotlinx.coroutines.CompletableDeferred()
        val app = app(this, lists)
        val first = app.env.postModel("alice", "root")
        first.start()
        testScheduler.runCurrent()
        first.close()
        val next = app.env.postModel("alice", "root")
        next.start()
        testScheduler.runCurrent()
        lists.hold!!.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertTrue(next.flagged("bob"))
        assertEquals(2, lists.asked.size, "one read for both: ${lists.asked}")
        next.close()
    }
}
