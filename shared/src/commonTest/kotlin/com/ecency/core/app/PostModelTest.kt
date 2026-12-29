package com.ecency.core.app

import com.ecency.core.api.FakeTransport
import com.ecency.core.api.Fixtures.entry
import com.ecency.core.api.Sent
import com.ecency.core.api.model.PostKey
import com.ecency.core.api.repository.CommentSort
import com.ecency.core.api.rpc.HttpResult
import com.ecency.core.render.blocks.Block
import com.ecency.core.render.blocks.BlockText
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PostModelTest {
    private val rootMeta = """{"tags":["test"],"pinned_reply":"carol/c-pinned"}"""

    private fun root(updated: String = "2026-10-01T10:00:00") = entry(
        "alice", "root", created = updated, replies = listOf("bob/c-top", "carol/c-pinned"), metadata = rootMeta,
    ).replace("\"body\":\"Body of root\"", "\"body\":\"# Hello\\n\\nSome **bold** text ![img](https://example.com/a.png)\"")

    private fun discussion(updated: String = "2026-10-01T10:00:00") = """{
        "alice/root": ${root(updated)},
        "bob/c-top": ${entry("bob", "c-top", parent = "alice" to "root", replies = listOf("dave/c-2"), pending = "5.000 HBD")},
        "carol/c-pinned": ${entry("carol", "c-pinned", parent = "alice" to "root")},
        "dave/c-2": ${entry("dave", "c-2", parent = "bob" to "c-top", depth = 2, replies = listOf("erin/c-3"))},
        "erin/c-3": ${entry("erin", "c-3", parent = "dave" to "c-2", depth = 3, children = 4)}
    }"""

    private fun handler(failDiscussion: () -> Boolean = { false }, updated: () -> String = { "2026-10-01T10:00:00" }): suspend FakeTransport.(Sent) -> HttpResult = { req ->
        when (req.method) {
            "bridge.get_post" -> FakeTransport.result(req, root(updated()))
            "bridge.get_discussion" -> if (failDiscussion()) HttpResult(503, "") else FakeTransport.result(req, discussion(updated()))
            else -> TestApp.chain(req) ?: HttpResult(500, "")
        }
    }

    /**
     * Review of the delete filter: a reply deleted (from another screen) while this screen still builds its comments is
     * not shown when they are in. The load is not read again (a delete elsewhere must not cancel it): its answer is
     * shown without the deleted reply.
     */
    @Test
    fun aReplyDeletedWhileTheCommentsAreBuiltIsNotShown() = runTest {
        var app: TestApp? = null
        var deleted = false
        val reply = PostKey("carol", "c-pinned")
        val renderer = object : PostBodyRenderer by InterimPostBodyRenderer(TestApp.PROXY) {
            override fun blocks(post: com.ecency.core.api.model.Post): List<Block> {
                if (post.key == reply && !deleted) {
                    deleted = true
                    app!!.env.emit(AppEvent.PostDeleted(reply))
                }
                return InterimPostBodyRenderer(TestApp.PROXY).blocks(post)
            }
        }
        app = TestApp(this, bodyRenderer = renderer) { req ->
            when (req.method) {
                "bridge.get_post" -> FakeTransport.result(req, root())
                // a read after the delete would no longer have the reply; the test checks no such read is needed
                "bridge.get_discussion" -> FakeTransport.result(
                    req,
                    if (!deleted) discussion() else discussion().replace("\"carol/c-pinned\": ${entry("carol", "c-pinned", parent = "alice" to "root")},", ""),
                )
                else -> TestApp.chain(req) ?: HttpResult(500, "")
            }
        }
        val model = app.env.postModel("alice", "root")
        model.start()
        testScheduler.advanceUntilIdle()
        assertTrue(deleted, "the reply was rendered")
        assertFalse(model.current.comments.any { it.key == reply }, "${model.current.comments.map { it.key }}")
        assertTrue(model.current.comments.any { it.key.permlink == "c-top" })
        model.close()
    }

    @Test
    fun aReplyThatCannotBeMadeNeverHidesTheOthers() = runTest {
        val reply = PostKey("carol", "c-pinned")
        val renderer = object : PostBodyRenderer by InterimPostBodyRenderer(TestApp.PROXY) {
            override fun blocks(post: com.ecency.core.api.model.Post): List<Block> = if (post.key == reply) error("no body") else emptyList()
        }
        val app = TestApp(this, bodyRenderer = renderer, handler = handler())
        val model = app.env.postModel("alice", "root")
        model.start()
        testScheduler.advanceUntilIdle()
        assertTrue(model.current.comments.any { it.key.permlink == "c-top" }, "${model.current.commentsError}")
        assertFalse(model.current.comments.any { it.key == reply })
        model.close()
    }

    /** Review of the delete filter: the same for a bot's reply, which the screen lists apart. */
    @Test
    fun aBotReplyDeletedWhileTheCommentsAreBuiltIsNotShown() = runTest {
        var app: TestApp? = null
        var deleted = false
        val reply = PostKey("carol", "c-pinned")
        val renderer = object : PostBodyRenderer by InterimPostBodyRenderer(TestApp.PROXY) {
            override fun blocks(post: com.ecency.core.api.model.Post): List<Block> {
                if (post.key == reply && !deleted) {
                    deleted = true
                    app!!.env.emit(AppEvent.PostDeleted(reply))
                }
                return InterimPostBodyRenderer(TestApp.PROXY).blocks(post)
            }
        }
        app = TestApp(this, bodyRenderer = renderer, handler = handler())
        app.authBackend.rest = { r -> if (r.url.endsWith("/private-api/public/bots")) HttpResult(200, """["carol"]""") else null }
        val model = app.env.postModel("alice", "root")
        model.start()
        testScheduler.advanceUntilIdle()
        assertTrue(deleted, "the bot's reply was rendered")
        assertFalse(model.current.botComments.any { it.key == reply }, "${model.current.botComments.map { it.key }}")
        model.close()
    }

    /** Review of the delete filter: a bot's reply deleted once the list is shown goes, as a reply does. */
    @Test
    fun aShownBotReplyDeletedHereGoes() = runTest {
        val app = TestApp(this, handler = handler())
        app.authBackend.rest = { r -> if (r.url.endsWith("/private-api/public/bots")) HttpResult(200, """["carol"]""") else null }
        val model = app.env.postModel("alice", "root")
        model.start()
        testScheduler.advanceUntilIdle()
        val reply = PostKey("carol", "c-pinned")
        assertTrue(model.current.botComments.any { it.key == reply })
        app.env.emit(AppEvent.PostDeleted(reply))
        testScheduler.advanceUntilIdle()
        assertFalse(model.current.botComments.any { it.key == reply }, "${model.current.botComments.map { it.key }}")
        model.close()
    }

    /**
     * Review of the delete filter: a wave's permlink is a hash of its text, so a wave deleted and published again under
     * an open container comes back under the same key: it shows again.
     */
    @Test
    fun aWavePublishedAgainUnderTheOpenScreenShowsAgain() = runTest {
        val app = TestApp(this, handler = handler())
        val model = app.env.postModel("alice", "root")
        model.start()
        testScheduler.advanceUntilIdle()
        val wave = PostKey("carol", "c-pinned")
        app.env.emit(AppEvent.PostDeleted(wave))
        testScheduler.advanceUntilIdle()
        assertFalse(model.current.comments.any { it.key == wave }, "hidden while the node still lists it")
        app.env.emit(AppEvent.WavePosted(wave))
        model.refresh()
        testScheduler.advanceUntilIdle()
        assertTrue(model.current.comments.any { it.key == wave }, "${model.current.comments.map { it.key }}")
        model.close()
    }

    @Test
    fun postBodyAndThreadedComments() = runTest {
        val app = TestApp(this, handler = handler())
        val model = app.env.postModel("alice", "root")
        model.start()
        assertTrue(model.current.isLoading)
        testScheduler.advanceUntilIdle()
        val s = model.current
        assertEquals("Title of root", s.card?.title)
        val body = assertNotNull(s.body)
        assertTrue(body.first() is Block.Heading)
        assertTrue(BlockText.of(body).contains("Some bold text"))
        // body images go through the proxy
        val image = body.flatMap { if (it is Block.Image) listOf(it) else emptyList() }.single()
        assertTrue(image.src.startsWith("https://i.ecency.com/p/"), image.src)

        // pinned reply first, then by payout; replies flattened to level 3, cut below it
        assertEquals(listOf("c-pinned" to 1, "c-top" to 1, "c-2" to 2, "c-3" to 3), s.comments.map { it.key.permlink to it.level })
        assertTrue(s.comments.last().hasHiddenReplies)
        assertFalse(s.comments.first().hasHiddenReplies)
        assertTrue(s.comments.all { it.blocks.isNotEmpty() })
        assertEquals("https://i.ecency.com/u/bob/avatar/small", s.comments[1].card.avatarUrl)
        assertEquals("$5.000", s.comments[1].card.payoutText)
        model.close()
    }

    @Test
    fun renderingRunsOffTheMainThreadAndIsCachedPerLastUpdate() = runTest {
        var updated = "2026-10-01T10:00:00"
        val app = TestApp(this, handler = handler(updated = { updated }))
        val first = app.env.postModel("alice", "root")
        first.start()
        testScheduler.advanceUntilIdle()
        assertEquals(emptyList(), app.renderer.offRenderCalls)
        assertEquals(1, app.renderer.blockCalls.count { it == "root" })
        first.close()

        // reopening: same post, same last update -> no new render
        val second = app.env.postModel("alice", "root")
        second.start()
        testScheduler.advanceUntilIdle()
        assertNotNull(second.current.body)
        assertEquals(1, app.renderer.blockCalls.count { it == "root" })

        // an edit (new last update) renders again
        updated = "2026-10-02T10:00:00"
        second.refresh()
        testScheduler.advanceUntilIdle()
        assertEquals(2, app.renderer.blockCalls.count { it == "root" })
        assertEquals(emptyList(), app.renderer.offRenderCalls)
        second.close()
    }

    @Test
    fun bodyIsNullUntilTheRenderDispatcherRuns() = runTest {
        val app = TestApp(this, handler = handler())
        val model = app.env.postModel("alice", "root")
        model.start()
        // run only main-dispatcher work: post arrives, render is queued but not executed yet
        var guard = 0
        while (model.current.post == null && guard++ < 1000) testScheduler.runCurrent()
        assertNotNull(model.current.post)
        testScheduler.advanceUntilIdle()
        assertNotNull(model.current.body)
        model.close()
    }

    @Test
    fun notFound() = runTest {
        val app = TestApp(this) { req ->
            if (req.method == "bridge.get_post") FakeTransport.error(req, -32602, "Invalid parameters: Post alice/none does not exist")
            else FakeTransport.result(req, "{}")
        }
        val model = app.env.postModel("alice", "none")
        model.start()
        testScheduler.advanceUntilIdle()
        assertTrue(model.current.notFound, "state ${model.current}")
        assertNull(model.current.error)
        model.close()
    }

    /** #3704: a post deleted while it is open shows only "not found" after a refresh, never its old content. */
    @Test
    fun aPostDeletedWhileOpenShowsOnlyNotFound() = runTest {
        var deleted = false
        val base = handler()
        val app = TestApp(this) { req ->
            // the post and its discussion: both refused once the post is deleted
            if (deleted && (req.method.startsWith("bridge.get_post") || req.method == "bridge.get_discussion")) FakeTransport.error(req, -32602, "Invalid parameters: Post alice/root does not exist")
            else base(this, req)
        }
        val model = app.env.postModel("alice", "root")
        model.start()
        testScheduler.advanceUntilIdle()
        assertNotNull(model.current.card)
        deleted = true
        model.refresh()
        testScheduler.advanceUntilIdle()
        val s = model.current
        assertTrue(s.notFound)
        assertNull(s.card, "the old post is not shown under the not found text")
        assertNull(s.post)
        assertNull(s.body)
        assertTrue(s.comments.isEmpty())
        model.close()
    }

    /** #3704 review: a reply found gone while its parent was being read shows no parent over "not found". */
    @Test
    fun aParentReadThatLandsAfterThePostWasFoundGoneShowsNothing() = runTest {
        var deleted = false
        val parentGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val app = TestApp(this) { req ->
            val permlink = (req.params as? kotlinx.serialization.json.JsonObject)?.get("permlink")?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }
            when {
                req.method.startsWith("bridge.get_post") && permlink == "parent" -> {
                    parentGate.await()
                    FakeTransport.result(req, """{"author":"bob","permlink":"parent","title":"Parent","body":"The parent post."}""")
                }
                (req.method.startsWith("bridge.get_post") || req.method == "bridge.get_discussion") && deleted ->
                    FakeTransport.error(req, -32602, "Invalid parameters: Post alice/reply does not exist")
                req.method.startsWith("bridge.get_post") ->
                    FakeTransport.result(req, """{"author":"alice","permlink":"reply","parent_author":"bob","parent_permlink":"parent","depth":1,"body":"A reply."}""")
                // the moderation lists (a bad answer would mark the nodes defective and slow the reads under test)
                req.method == "bridge.get_follow_list" -> FakeTransport.result(req, "[]")
                else -> FakeTransport.result(req, "{}")
            }
        }
        val model = app.env.postModel("alice", "reply")
        model.start()
        repeat(20) { testScheduler.runCurrent() }
        assertNotNull(model.current.post)
        deleted = true
        model.refresh()
        repeat(20) { testScheduler.runCurrent() }
        assertTrue(model.current.notFound)
        parentGate.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertTrue(model.current.notFound)
        assertNull(model.current.parent, "the parent does not show over not found")
        model.close()
    }

    @Test
    fun commentErrorThenRetry() = runTest {
        var fail = true
        val app = TestApp(this, handler = handler(failDiscussion = { fail }))
        val model = app.env.postModel("alice", "root")
        model.start()
        testScheduler.advanceUntilIdle()
        assertNotNull(model.current.body)
        assertEquals(ErrorKind.NETWORK, model.current.commentsError?.kind)
        fail = false
        model.retry()
        testScheduler.advanceUntilIdle()
        assertNull(model.current.commentsError)
        assertEquals(4, model.current.comments.size)
        model.close()
    }

    @Test
    fun postErrorThenRetry() = runTest {
        var down = true
        val app = TestApp(this) { req -> if (down) HttpResult(503, "") else handler()(this, req) }
        val model = app.env.postModel("alice", "root")
        model.start()
        testScheduler.advanceUntilIdle()
        assertEquals(ErrorKind.NETWORK, model.current.error?.kind)
        assertTrue(model.current.error!!.retryable)
        down = false
        model.retry()
        testScheduler.advanceUntilIdle()
        assertNull(model.current.error)
        assertNotNull(model.current.body)
        assertEquals(4, model.current.comments.size)
        model.close()
    }

    /** The post stays, so nothing on screen would tell that it was not read again. */
    @Test
    fun aPullThatCouldNotReadThePostAgainSaysSo() = runTest {
        var down = false
        val app = TestApp(this) { req -> if (down) HttpResult(503, "") else handler()(this, req) }
        val model = app.env.postModel("alice", "root")
        model.start()
        testScheduler.advanceUntilIdle()
        val shown = model.current.body
        assertNotNull(shown)
        fun pull(): String? {
            app.env.ui.clear()
            backgroundScope.launch { model.refreshAndWait() }
            testScheduler.advanceTimeBy(60_000)
            testScheduler.runCurrent()
            assertFalse(model.current.isRefreshing)
            return app.env.ui.current.toast?.text
        }
        down = true
        val said = pull()
        assertEquals(ErrorKind.NETWORK, model.current.error?.kind)
        assertEquals(model.current.error?.text, said)
        assertEquals(shown, model.current.body)
        // read again by itself, as after an edit: nobody asked, nothing is said
        app.env.ui.clear()
        model.refresh()
        testScheduler.advanceUntilIdle()
        assertNotNull(model.current.error)
        assertNull(app.env.ui.current.toast)
        down = false
        assertNull(pull())
        model.close()
    }

    @Test
    fun commentSortReordersButKeepsThePinnedReplyFirst() = runTest {
        val app = TestApp(this, handler = handler())
        val model = app.env.postModel("alice", "root")
        model.start()
        testScheduler.advanceUntilIdle()
        model.setCommentSort(CommentSort.AGE)
        testScheduler.advanceUntilIdle()
        assertEquals(CommentSort.AGE, model.current.commentSort)
        assertEquals(PostKey("carol", "c-pinned"), model.current.comments.first().key)
        model.close()
    }
}
