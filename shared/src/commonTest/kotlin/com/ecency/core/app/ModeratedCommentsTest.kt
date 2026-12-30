package com.ecency.core.app

import com.ecency.core.api.FakeTransport
import com.ecency.core.api.Fixtures.entry
import com.ecency.core.api.Sent
import com.ecency.core.api.model.PostKey
import com.ecency.core.api.rpc.HttpResult
import com.ecency.core.l10n.L
import kotlinx.coroutines.launch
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
    private fun discussion(erin: Boolean = false, rootVotes: List<String> = emptyList(), rootNetRshares: Long = 1000) = """{
        "alice/root": ${entry("alice", "root", replies = listOf("bob/c-bob", "carol/c-carol", "dave/c-dave") + if (erin) listOf("erin/c-erin") else emptyList(), votes = rootVotes, netRshares = rootNetRshares)},${if (erin) "\n        \"erin/c-erin\": ${entry("erin", "c-erin", parent = "alice" to "root")}," else ""}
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

        /** The ecency list's next reads that answer something else than a list (a bad node), before the good ones. */
        var ecencyBadAnswers = 0

        /** What those bad answers are. */
        var ecencyBadAnswer = """[{"name":"bob"},{"names":"x"}]"""

        /** The next discussion reads wait for these, one each, through a cancel too (a network read unwinds late). */
        val discussionHolds = ArrayDeque<kotlinx.coroutines.CompletableDeferred<Unit>>()

        /** The discussion has a fourth comment, by erin (a newer read). */
        var erin = false

        /** Who voted the post, as `bridge.get_post` answers it (the discussion's copy has no votes). */
        var rootVotes: List<String> = emptyList()

        /** `bridge.get_post` fails (the post then comes only with the discussion). */
        var postFails = false

        /** Who voted the post, as the discussion's copy has it. */
        var discussionRootVotes: List<String> = emptyList()

        /** The post's net rshares as `bridge.get_post` answers it (below 0: downvoted, which the moderation rules mute). */
        var rootNetRshares: Long = 1000

        /** While set, `bridge.get_post` waits for it (the post read answers after the discussion). */
        var postHold: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    }

    private fun app(scope: TestScope, lists: Lists, bots: String = "[]", renderer: PostBodyRenderer? = null): TestApp {
        val app = if (renderer == null) TestApp(scope) { req -> answer(req, lists) } else TestApp(scope, bodyRenderer = renderer) { req -> answer(req, lists) }
        app.authBackend.rest = { r -> if (r.url.endsWith("/private-api/public/bots")) HttpResult(200, bots) else null }
        return app
    }

    private suspend fun FakeTransport.answer(req: Sent, lists: Lists): HttpResult = when (req.method) {
        "bridge.get_post" -> if (lists.postHold?.await().let { lists.postFails }) HttpResult(500, "") else FakeTransport.result(req, entry("alice", "root", votes = lists.rootVotes, netRshares = lists.rootNetRshares))
        "bridge.get_discussion" -> lists.discussionsOk.let { ok ->
            lists.discussionHolds.removeFirstOrNull()?.let { kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { it.await() } }
            if (ok != null && ok <= 0) HttpResult(500, "") else FakeTransport.result(req, discussion(lists.erin, lists.discussionRootVotes, lists.rootNetRshares)).also { lists.discussionsOk = ok?.minus(1) }
        }
        "bridge.get_follow_list" -> {
            val p = req.params.jsonObject
            val list = "${p["observer"]?.jsonPrimitive?.content}/${p["follow_type"]?.jsonPrimitive?.content}"
            lists.asked += list
            lists.hold?.await()
            if (list == "ecency/muted" && lists.ecencyBadAnswers > 0) {
                lists.ecencyBadAnswers--
                return FakeTransport.result(req, lists.ecencyBadAnswer)
            }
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

    /** A list that never answered has no names to fall back on: it is asked again a minute later, not after ten. */
    @Test
    fun aListThatNeverAnsweredIsAskedAgainAMinuteLater() = runTest {
        val lists = Lists(ecency = names("bob"), hiveio = null)
        val app = app(this, lists)
        fun open() = app.env.postModel("alice", "root").also { it.start(); testScheduler.advanceUntilIdle() }
        open().close()
        lists.hiveio = names("dave")
        app.monotonic += ModeratedAuthors.RETRY_MILLIS + 1
        val model = open()
        assertTrue(model.flagged("dave"))
        assertTrue(model.flagged("bob"))
        model.close()
        // both have names now: a failure keeps them for the ten minutes
        fun asked() = lists.asked.count { it == "ecency/muted" }
        val before = asked()
        app.monotonic += ModeratedAuthors.STALE_MILLIS + 1
        lists.hiveio = null
        open().close()
        assertEquals(before + 1, asked())
        app.monotonic += ModeratedAuthors.RETRY_MILLIS + 1
        open().close()
        assertEquals(before + 1, asked())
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

    /** A failed list keeps only its own earlier names (SDK 2.12.1); an account the answering list took off shows normally. */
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

    /** Review (Greptile): a bad answer from one node is a failed node, so the next node is asked, not a failed list. */
    @Test
    fun aListANodeAnswersBadlyIsAskedOfTheNextNode() = runTest {
        val lists = Lists(ecency = names("bob"))
        lists.ecencyBadAnswers = 1
        val app = app(this, lists)
        val model = app.env.postModel("alice", "root")
        model.start()
        testScheduler.advanceUntilIdle()
        assertTrue(model.flagged("bob"), "${lists.asked}")
        assertEquals(2, lists.asked.count { it == "ecency/muted" }, "${app.transport.sent.filter { it.method == "bridge.get_follow_list" }.map { it.node }}")
        model.close()
    }

    /** Review (Codex): a name that is not a string (`123`) is a bad answer too, not the account "123". */
    @Test
    fun aListWithANumberForANameIsAskedOfTheNextNode() = runTest {
        val lists = Lists(ecency = names("bob"))
        lists.ecencyBadAnswers = 1
        lists.ecencyBadAnswer = """[{"name":123}]"""
        val app = app(this, lists)
        val model = app.env.postModel("alice", "root")
        model.start()
        testScheduler.advanceUntilIdle()
        assertTrue(model.flagged("bob"), "${lists.asked}")
        model.close()
    }

    /** A name counts without the spaces around it, and nothing but spaces is no name: a bad answer, like a number. */
    @Test
    fun aListedNameIsReadWithoutItsSpaces() = runTest {
        val lists = Lists(ecency = names(" bob "))
        lists.ecencyBadAnswers = 1
        lists.ecencyBadAnswer = names("carol", " ")
        val app = app(this, lists)
        val model = app.env.postModel("alice", "root")
        model.start()
        testScheduler.advanceUntilIdle()
        assertTrue(model.flagged("bob"), "${lists.asked}")
        assertFalse(model.flagged("carol"), "${lists.asked}")
        model.close()
    }

    /** Review (Greptile, CodeRabbit): a refresh whose discussion read fails still covers the shown thread when a slow read lands. */
    @Test
    fun aFailedRefreshStillCoversTheThreadWhenASlowListLands() = runTest {
        val lists = Lists(hiveio = names("bob"))
        lists.hold = kotlinx.coroutines.CompletableDeferred()
        val app = app(this, lists)
        val model = app.env.postModel("alice", "root")
        model.start()
        testScheduler.advanceTimeBy(PostModel.MODERATION_WAIT_MILLIS + 1)
        testScheduler.runCurrent()
        assertFalse(model.comment("bob").card.isMuted)
        lists.discussionsOk = 0
        model.refresh()
        // the read tries every node before it fails
        repeat(300) { if (model.current.commentsError == null) testScheduler.advanceTimeBy(100) }
        assertTrue(model.current.commentsError != null, "the refresh failed")
        lists.hold!!.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertTrue(model.flagged("bob"), "${model.comment("bob").card}")
        model.close()
    }

    /** Review (Codex, CodeRabbit, Qodo): a mute that lands while the comments render is kept when they are shown. */
    @Test
    fun aMuteWhileTheCommentsRenderIsKept() = runTest {
        var app: TestApp? = null
        val inner = InterimPostBodyRenderer(TestApp.PROXY)
        val renderer = object : PostBodyRenderer by inner {
            override fun blocks(post: com.ecency.core.api.model.Post): List<com.ecency.core.render.blocks.Block> {
                if (post.permlink == "c-dave") {
                    app!!.env.mutedAuthors += "carol"
                    app!!.env.emit(AppEvent.MutesLoaded)
                }
                return inner.blocks(post)
            }
        }
        app = app(this, Lists(), renderer = renderer)
        val model = app.env.postModel("alice", "root")
        model.start()
        testScheduler.advanceUntilIdle()
        assertEquals(UiCopy.MUTED, model.comment("carol").card.mutedText, "${model.comment("carol").card}")
        model.close()
    }

    /** Review (Qodo): the bots split again from the discussion already read, so the cache aging out cannot fail it. */
    @Test
    fun aFlaggedBotIsSplitFromTheReadDiscussion() = runTest {
        val lists = Lists(hiveio = names("carol"), discussionsOk = 1)
        lists.hold = kotlinx.coroutines.CompletableDeferred()
        val app = app(this, lists, bots = """["carol","dave"]""")
        val model = app.env.postModel("alice", "root")
        model.start()
        testScheduler.runCurrent()
        // the discussion is read; the lists are still out when the cache ages out
        app.env.api.posts.clearUserData()
        lists.hold!!.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertNull(model.current.commentsError)
        assertTrue(model.flagged("carol"), "${model.current.comments.map { it.key }}")
        assertEquals(listOf(PostKey("dave", "c-dave")), model.current.botComments.map { it.key })
        assertEquals(1, app.transport.sent.count { it.method == "bridge.get_discussion" })
        model.close()
    }

    /** Review (Qodo): a bot a slow read takes off the list goes back to the bot list. */
    @Test
    fun aBotASlowListDelistsGoesBackToTheBots() = runTest {
        val lists = Lists(hiveio = names("carol"))
        val app = app(this, lists, bots = """["carol","dave"]""")
        app.env.postModel("alice", "root").apply { start(); testScheduler.advanceUntilIdle(); close() }
        app.monotonic += ModeratedAuthors.STALE_MILLIS + 1
        lists.hiveio = "[]"
        lists.hold = kotlinx.coroutines.CompletableDeferred()
        val model = app.env.postModel("alice", "root")
        model.start()
        testScheduler.advanceTimeBy(PostModel.MODERATION_WAIT_MILLIS + 1)
        testScheduler.runCurrent()
        assertTrue(model.flagged("carol"), "the last names first")
        lists.hold!!.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertEquals(setOf("carol", "dave"), model.current.botComments.map { it.post.author }.toSet())
        assertFalse(model.current.comments.any { it.post.author == "carol" })
        model.close()
    }

    /**
     * Review (adversarial): a reload that replaces another while both read the discussion, and names landing that move a
     * bot, keep the newer reload: the older one's end never lets the names show the discussion read before them.
     */
    @Test
    fun aReloadReplacingAnotherKeepsItsReadWhenNamesMoveABot() = runTest {
        val lists = Lists()
        val app = app(this, lists, bots = """["carol","dave"]""")
        val model = app.env.postModel("alice", "root")
        model.start()
        testScheduler.advanceUntilIdle()
        assertEquals(setOf("carol", "dave"), model.current.botComments.map { it.post.author }.toSet())
        app.monotonic += ModeratedAuthors.STALE_MILLIS + 1
        lists.hiveio = names("carol")
        lists.erin = true
        lists.hold = kotlinx.coroutines.CompletableDeferred()
        val first = kotlinx.coroutines.CompletableDeferred<Unit>()
        val second = kotlinx.coroutines.CompletableDeferred<Unit>()
        lists.discussionHolds += first
        lists.discussionHolds += second
        model.refresh()
        testScheduler.runCurrent()
        // a second reload replaces the first while both read; the first's read ends after the second started
        model.refresh()
        testScheduler.runCurrent()
        first.complete(Unit)
        testScheduler.runCurrent()
        // the names land while the second still reads, and take carol from the bots
        lists.hold!!.complete(Unit)
        testScheduler.runCurrent()
        second.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertTrue(model.current.comments.any { it.post.author == "erin" }, "the newer read: ${model.current.comments.map { it.key }}")
        assertTrue(model.flagged("carol"))
        assertFalse(model.current.commentsLoading)
        model.close()
    }

    /** Review (CodeRabbit): the reader's own flagged reply is covered for whoever reads after a sign out, read or not. */
    @Test
    fun aSignOutCoversTheFlaggedReplyOfTheAccountThatLeftAlsoWhenTheReloadFails() = runTest {
        val lists = Lists(ecency = names("bob"), discussionsOk = 1)
        val app = app(this, lists)
        app.signIn("bob")
        app.env.session.start()
        testScheduler.advanceUntilIdle()
        val model = app.env.postModel("alice", "root")
        model.start()
        testScheduler.advanceUntilIdle()
        assertFalse(model.comment("bob").card.isMuted, "his own reply")
        app.env.session.logout("bob")
        testScheduler.advanceUntilIdle()
        assertTrue(model.flagged("bob"), "${model.comment("bob").card}")
        model.close()
    }

    /** Review (CodeRabbit): names that land while a reload reads move the bot, also when that reload fails. */
    @Test
    fun aBotNamesFlagDuringAFailingReloadMovesIntoTheThread() = runTest {
        val lists = Lists(discussionsOk = 1)
        val app = app(this, lists, bots = """["carol","dave"]""")
        val model = app.env.postModel("alice", "root")
        model.start()
        testScheduler.advanceUntilIdle()
        assertEquals(setOf("carol", "dave"), model.current.botComments.map { it.post.author }.toSet())
        app.monotonic += ModeratedAuthors.STALE_MILLIS + 1
        lists.hiveio = names("carol")
        lists.hold = kotlinx.coroutines.CompletableDeferred()
        val reading = kotlinx.coroutines.CompletableDeferred<Unit>()
        lists.discussionHolds += reading
        model.refresh()
        testScheduler.runCurrent()
        // the names land while the reload still reads; then the reload fails
        lists.hold!!.complete(Unit)
        testScheduler.runCurrent()
        reading.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(PostKey("dave", "c-dave")), model.current.botComments.map { it.key })
        assertTrue(model.flagged("carol"), "${model.current.comments.map { it.key }}")
        model.close()
    }

    /** Review (Codex): the re-split after a failed reload shows the older read's comments, never its older post. */
    @Test
    fun aResplitAfterAFailedReloadKeepsTheFresherPost() = runTest {
        val lists = Lists(discussionsOk = 1)
        val app = app(this, lists, bots = """["carol","dave"]""")
        val model = app.env.postModel("alice", "root")
        model.start()
        testScheduler.advanceUntilIdle()
        app.monotonic += ModeratedAuthors.STALE_MILLIS + 1
        lists.hiveio = names("carol")
        lists.rootVotes = listOf("zed", "yan")
        lists.hold = kotlinx.coroutines.CompletableDeferred()
        val reading = kotlinx.coroutines.CompletableDeferred<Unit>()
        lists.discussionHolds += reading
        model.refresh()
        testScheduler.runCurrent()
        assertEquals(2, model.current.post!!.stats.totalVotes, "the post read again")
        lists.hold!!.complete(Unit)
        testScheduler.runCurrent()
        reading.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertTrue(model.flagged("carol"))
        assertEquals(2, model.current.post!!.stats.totalVotes, "the older read's copy of the post")
        model.close()
    }

    /** Review (Codex): a failed reload's re-split is shown before the comments stop loading (refreshAndWait waits for it). */
    @Test
    fun theCommentsLoadUntilAFailedReloadsResplitIsShown() = runTest {
        val lists = Lists(discussionsOk = 1)
        val app = app(this, lists, bots = """["carol","dave"]""")
        val model = app.env.postModel("alice", "root")
        model.start()
        testScheduler.advanceUntilIdle()
        app.monotonic += ModeratedAuthors.STALE_MILLIS + 1
        lists.hiveio = names("carol")
        lists.hold = kotlinx.coroutines.CompletableDeferred()
        val reading = kotlinx.coroutines.CompletableDeferred<Unit>()
        lists.discussionHolds += reading
        model.refresh()
        testScheduler.runCurrent()
        val seen = mutableListOf<PostState>()
        backgroundScope.launch(kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler)) { model.state.collect { seen += it } }
        lists.hold!!.complete(Unit)
        testScheduler.runCurrent()
        reading.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertTrue(model.flagged("carol"))
        // the first state that says the comments are loaded already has carol out of the bots
        val loaded = seen.first { !it.commentsLoading }
        assertEquals(listOf("dave"), loaded.botComments.map { it.post.author }, "loaded before the re-split was shown")
        assertTrue(model.current.commentsError != null, "the failed reload is still said")
        model.close()
    }

    /** Review (CodeRabbit): when only the discussion brought the post, names landing during the first load still show it. */
    @Test
    fun namesLandingWhileTheOnlyCopyOfThePostLoadsStillShowIt() = runTest {
        val lists = Lists(hiveio = names("carol"))
        lists.postFails = true
        lists.hold = kotlinx.coroutines.CompletableDeferred()
        val app = app(this, lists, bots = """["carol","dave"]""")
        val model = app.env.postModel("alice", "root")
        model.start()
        testScheduler.advanceTimeBy(1_000)
        testScheduler.runCurrent()
        lists.hold!!.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertTrue(model.current.post != null, "the discussion's copy of the post")
        assertTrue(model.flagged("carol"))
        model.close()
    }

    /** Review (Codex): names landing while the first load waits re-split that load's own read, whose post copy is the freshest. */
    @Test
    fun namesLandingWhileTheFirstLoadWaitsKeepItsFresherPost() = runTest {
        val lists = Lists(hiveio = names("carol"))
        lists.rootVotes = listOf("zed")
        lists.discussionRootVotes = listOf("zed", "yan")
        lists.hold = kotlinx.coroutines.CompletableDeferred()
        val app = app(this, lists, bots = """["carol","dave"]""")
        val model = app.env.postModel("alice", "root")
        model.start()
        testScheduler.advanceTimeBy(1_000)
        testScheduler.runCurrent()
        lists.hold!!.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertTrue(model.flagged("carol"))
        assertEquals(2, model.current.post!!.stats.totalVotes, "the discussion's newer copy of the post")
        model.close()
    }

    /** Review (CodeRabbit): a post read answering after the waiting load's discussion stays when the names land. */
    @Test
    fun namesLandingAfterAFresherPostReadKeepThatPost() = runTest {
        val lists = Lists(hiveio = names("carol"))
        lists.rootVotes = listOf("zed", "yan")
        lists.discussionRootVotes = listOf("zed")
        lists.hold = kotlinx.coroutines.CompletableDeferred()
        lists.postHold = kotlinx.coroutines.CompletableDeferred()
        val app = app(this, lists, bots = """["carol","dave"]""")
        val model = app.env.postModel("alice", "root")
        model.start()
        testScheduler.advanceTimeBy(1_000)
        testScheduler.runCurrent()
        lists.postHold!!.complete(Unit)
        testScheduler.runCurrent()
        assertEquals(2, model.current.post!!.stats.totalVotes, "the post read")
        lists.hold!!.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertTrue(model.flagged("carol"))
        assertEquals(2, model.current.post!!.stats.totalVotes, "the discussion's older copy of the post")
        model.close()
    }

    /** A post or comment of a flagged account opened by a link or a notification waits behind the warning too. */
    @Test
    fun aPostOfAFlaggedAccountOpenedDirectlyWaitsBehindTheWarning() = runTest {
        val app = app(this, Lists(hiveio = names("alice")))
        val model = app.env.postModel("alice", "root")
        model.start()
        testScheduler.advanceUntilIdle()
        assertEquals(L.native.reading.flaggedAccountWarning, model.current.bodyCover?.mutedText, "${model.current.bodyCover}")
        assertTrue(model.current.bodyCover!!.isMuted)
        model.close()
    }

    @Test
    fun theReadersOwnPostIsNeverCovered() = runTest {
        val app = app(this, Lists(hiveio = names("alice")))
        app.signIn("alice")
        app.env.session.start()
        testScheduler.advanceUntilIdle()
        val model = app.env.postModel("alice", "root")
        model.start()
        testScheduler.advanceUntilIdle()
        assertNull(model.current.bodyCover)
        model.close()
    }

    @Test
    fun namesLandingLateCoverTheOpenedPost() = runTest {
        val lists = Lists(hiveio = names("alice"))
        lists.hold = kotlinx.coroutines.CompletableDeferred()
        val app = app(this, lists)
        val model = app.env.postModel("alice", "root")
        model.start()
        testScheduler.advanceTimeBy(10_000)
        testScheduler.runCurrent()
        assertTrue(model.current.post != null)
        assertNull(model.current.bodyCover, "no names yet")
        lists.hold!!.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertEquals(L.native.reading.flaggedAccountWarning, model.current.bodyCover?.mutedText)
        model.close()
    }

    @Test
    fun aPostOfAnAuthorTheReaderMutesIsCoveredAndAnUnmuteUncoversIt() = runTest {
        val app = app(this, Lists())
        val model = app.env.postModel("alice", "root")
        model.start()
        testScheduler.advanceUntilIdle()
        assertNull(model.current.bodyCover)
        app.env.setAuthorMuted("alice", true)
        testScheduler.advanceUntilIdle()
        assertEquals(UiCopy.MUTED, model.current.bodyCover?.mutedText)
        app.env.setAuthorMuted("alice", false)
        testScheduler.advanceUntilIdle()
        assertNull(model.current.bodyCover)
        model.close()
    }

    /** Review (adversarial): a lure the moderation rules also mute (downvoted) is covered with the warning too. */
    @Test
    fun aFlaggedPostTheRulesAlsoMuteIsCoveredWithTheWarning() = runTest {
        val lists = Lists(hiveio = names("alice"))
        // hidden by downvotes (Moderation: below -10e9 rshares with 5 votes or more), on both copies of the post
        lists.rootNetRshares = -20_000_000_000L
        lists.rootVotes = listOf("v1", "v2", "v3", "v4", "v5")
        lists.discussionRootVotes = lists.rootVotes
        val app = app(this, lists)
        val model = app.env.postModel("alice", "root")
        model.start()
        testScheduler.advanceUntilIdle()
        assertTrue(model.current.card!!.isMuted, "the rules mute it: ${model.current.card}")
        assertEquals(L.native.reading.flaggedAccountWarning, model.current.bodyCover?.mutedText)
        model.close()
    }

    /** Review (adversarial): the opened post's body waits for the names (as the comments do), so a lure never shows first. */
    @Test
    fun theOpenedPostsBodyWaitsForTheNames() = runTest {
        val lists = Lists(hiveio = names("alice"))
        lists.hold = kotlinx.coroutines.CompletableDeferred()
        val app = app(this, lists)
        val model = app.env.postModel("alice", "root")
        model.start()
        testScheduler.advanceTimeBy(1_000)
        testScheduler.runCurrent()
        assertTrue(model.current.post != null)
        assertNull(model.current.body, "the body waits for the names")
        lists.hold!!.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertTrue(model.current.body != null)
        assertEquals(L.native.reading.flaggedAccountWarning, model.current.bodyCover?.mutedText, "covered when it first shows")
        model.close()
    }

    /** Review (CodeRabbit, Qodo): a read that takes a name off uncovers the opened post, also when this screen held none. */
    @Test
    fun aReadThatTakesTheNameOffUncoversTheOpenedPost() = runTest {
        val lists = Lists(hiveio = names("alice"))
        val app = app(this, lists)
        // another screen read the lists (alice listed); its discussion is not this post's, so nothing is cached here
        val first = app.env.postModel("dave", "other")
        first.start()
        testScheduler.advanceUntilIdle()
        first.close()
        app.monotonic += ModeratedAuthors.STALE_MILLIS + 1
        lists.hiveio = "[]"
        lists.hold = kotlinx.coroutines.CompletableDeferred()
        // this screen's discussion fails at once: it never takes names of its own
        lists.discussionsOk = 0
        val model = app.env.postModel("alice", "root")
        model.start()
        testScheduler.advanceTimeBy(6_000)
        testScheduler.runCurrent()
        assertTrue(model.current.bodyCover != null, "the names last read cover it meanwhile")
        lists.hold!!.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertNull(model.current.bodyCover, "alice is off the list now")
        model.close()
    }

    /** Review (CodeRabbit): a screen returned to covers its post when another screen's read flagged the author meanwhile. */
    @Test
    fun aScreenReturnedToCoversThePostAnotherScreensReadFlagged() = runTest {
        val lists = Lists()
        val app = app(this, lists)
        val model = app.env.postModel("alice", "root")
        model.start()
        testScheduler.advanceUntilIdle()
        assertNull(model.current.bodyCover, "alice is on no list yet")
        // another screen opened later reads the lists again, now with alice listed
        app.monotonic += ModeratedAuthors.STALE_MILLIS + 1
        lists.hiveio = names("alice")
        val other = app.env.postModel("dave", "other")
        other.start()
        testScheduler.advanceUntilIdle()
        other.close()
        // the reader comes back to the first screen
        model.start()
        testScheduler.advanceUntilIdle()
        assertEquals(L.native.reading.flaggedAccountWarning, model.current.bodyCover?.mutedText, "${model.current.bodyCover}")
        model.close()
    }

    /** Review (Qodo): the post the discussion alone brings waits for the names once, not twice. */
    @Test
    fun theOnlyCopyOfThePostWaitsForTheNamesOnce() = runTest {
        val lists = Lists(hiveio = names("carol"))
        lists.postFails = true
        lists.hold = kotlinx.coroutines.CompletableDeferred()
        val app = app(this, lists)
        val model = app.env.postModel("alice", "root")
        model.start()
        testScheduler.advanceTimeBy(5_500)
        testScheduler.runCurrent()
        assertTrue(model.current.body != null, "shown after one wait")
        lists.hold!!.complete(Unit)
        testScheduler.advanceUntilIdle()
        model.close()
    }

    /** Review (CodeRabbit): a read that answered empty stands over this screen's own older names. */
    @Test
    fun anEmptyReadStandsOverTheScreensOlderNames() = runTest {
        val lists = Lists(hiveio = names("alice"))
        val app = app(this, lists)
        val model = app.env.postModel("alice", "root")
        model.start()
        testScheduler.advanceUntilIdle()
        assertTrue(model.current.bodyCover != null)
        // another screen reads the lists later: alice is off them
        app.monotonic += ModeratedAuthors.STALE_MILLIS + 1
        lists.hiveio = "[]"
        val other = app.env.postModel("dave", "other")
        other.start()
        testScheduler.advanceUntilIdle()
        other.close()
        // a mute and an unmute make this screen cover again from what it knows
        app.env.setAuthorMuted("zed", true)
        app.env.setAuthorMuted("zed", false)
        testScheduler.advanceUntilIdle()
        assertNull(model.current.bodyCover, "alice is off the list now")
        model.close()
    }
}
