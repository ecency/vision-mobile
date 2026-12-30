package com.ecency.core.app

import com.ecency.core.api.FakeTransport
import com.ecency.core.api.Fixtures.array
import com.ecency.core.api.Fixtures.entry
import com.ecency.core.api.RankedSort
import com.ecency.core.api.model.PostKey
import com.ecency.core.api.repository.FeedSource
import com.ecency.core.api.rpc.HttpResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A cross-post in a list is its original's card (RN parsePost swaps the original in): what is voted, tipped, answered and
 * opened there is the original; the cross-post itself is the row and the label.
 */
class CrossPostCardTest {
    private val article = PostKey("alice", "article")
    private val share = PostKey("bob", "share")

    private val original = entry(
        "alice", "article", created = "2026-09-01T10:00:00", children = 7, pending = "4.500 HBD", reputation = 70.0, votes = listOf("x1", "x2", TestApp.USER),
        metadata = """{"tags":["photography"],"app":"ecency/4.0.0-mobile","description":"About the article"}""",
    ).replace("\"community\":\"hive-100001\",\"community_title\":\"Test Community\"", "\"community\":\"hive-100002\",\"community_title\":\"Photos\"").replace("\"reblogs\":0", "\"reblogs\":3")

    /** As the apps publish one: payout declined, the original named in its data. */
    private fun shared(of: String = "article", permlink: String = "share", parent: Pair<String, String>? = null, metadata: String = "") = entry(
        "bob", permlink, created = "2026-10-05T10:00:00", parent = parent, children = 1, votes = listOf("y1"),
        metadata = """{"tags":["cross-post"],"original_author":"alice","original_permlink":"$of","app":"other/1.0"$metadata}""",
    ).replace("\"max_accepted_payout\":\"1000000.000 HBD\"", "\"max_accepted_payout\":\"0.000 HBD\"")

    private var listed: String? = null

    private suspend fun TestScope.app(feed: () -> String = { array(shared()) }, original: () -> String? = { this@CrossPostCardTest.original }): TestApp {
        val app = TestApp(this) { req ->
            when (req.method.removeSuffix("_v2")) {
                "bridge.get_account_posts" -> FakeTransport.result(req, "[]")
                "bridge.get_ranked_posts" -> FakeTransport.result(req, if ("start_author\":\"\"" in req.params.toString() || "start_author" !in req.params.toString()) feed() else "[]")
                "bridge.get_post" -> {
                    val asked = req.params.jsonObject.let { p -> PostKey(p["author"]!!.jsonPrimitive.content, p["permlink"]!!.jsonPrimitive.content) }
                    FakeTransport.result(req, (if (asked == article) original() else if (asked == share) shared() else null) ?: "null")
                }
                "condenser_api.broadcast_transaction" -> FakeTransport.result(req, "{}")
                else -> TestApp.chain(req) ?: HttpResult(500, "no fixture")
            }
        }
        app.authBackend.rest = { r -> listed?.takeIf { r.url.endsWith("dmca-posts.json") }?.let { HttpResult(200, it) } }
        app.signIn()
        app.env.session.start()
        testScheduler.advanceUntilIdle()
        return app
    }

    private fun TestScope.feed(app: TestApp): FeedModel {
        val feed = app.env.feedModel(FeedSource.Ranked(RankedSort.CREATED, "hive-100001"))
        feed.start()
        testScheduler.advanceUntilIdle()
        return feed
    }

    private fun TestApp.lastOperation() = broadcasts().last().params.jsonArray.single().jsonObject["operations"]!!.jsonArray.single().jsonArray

    @Test
    fun aCrossPostShowsTheOriginalWithItsAuthorPayoutAndCounts() = runTest {
        val feed = feed(app())
        val card = feed.current.items.single()
        assertEquals(article, card.key, "what is voted, tipped, answered and opened")
        assertEquals(share, card.rowKey, "the row in the list")
        assertEquals(listOf("alice", "Title of article", "About the article"), listOf(card.author, card.title, card.summary))
        assertTrue("/u/alice/" in card.avatarUrl, card.avatarUrl)
        assertEquals(70, card.reputation)
        assertEquals("$4.500", card.payoutText)
        assertFalse(card.isPayoutDeclined)
        assertEquals(listOf(3, 7, 3), listOf(card.votes, card.comments, card.reblogs))
        assertTrue(card.votedByMe, "the reader's vote on the original")
        assertTrue(card.isFromEcency, "the original's app")
        assertEquals(listOf<String?>("hive-100002", "Photos"), listOf(card.community, card.communityTitle))
        // who shared it, where and when
        assertEquals("cross post by bob in Test Community", card.crossPostLabel)
        assertEquals("bob", card.crossPostAuthor)
        assertEquals("2026-10-05T10:00:00", card.created)
        feed.close()
    }

    /** An edit made here shows on the cards too, the post's own and those that share it, while the node still answers the old text. */
    @Test
    fun anEditShowsInTheFeedWhileTheNodeStillAnswersTheOldText() = runTest {
        val app = app(feed = { array(shared(), original) })
        val feed = feed(app)
        assertEquals(listOf("Title of article", "Title of article"), feed.current.items.map { it.title })
        val was = feed.post(feed.current.items.last())!!
        app.env.api.posts.edited(was.copy(title = "A better title"), was)
        feed.refresh()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("A better title", "A better title"), feed.current.items.map { it.title })
        feed.close()
    }

    /** A cross-post its author pinned is the same card as in the list below it. */
    @Test
    fun aPinnedCrossPostShowsTheOriginalToo() = runTest {
        val app = app(feed = { "[]" })
        val feed = app.env.feedModel(FeedSource.Account("bob"))
        feed.start()
        feed.pin("share")
        testScheduler.advanceUntilIdle()
        val card = feed.current.items.first()
        assertEquals(listOf(article, share), listOf(card.key, card.rowKey))
        assertTrue(card.isPinnedBlog)
        feed.close()
    }

    /** A list draws every row once, by its [PostCard.rowKey]: the promoted entry of a cross-post in the list is left out. */
    @Test
    fun aPromotedCrossPostThatIsInTheListIsNotThereTwice() = runTest {
        val app = app(feed = { array(shared(), *Array(6) { entry("p$it", "post") }) })
        app.authBackend.rest = { r -> if (r.url.endsWith("/private-api/promoted-entries")) HttpResult(200, array(shared(), entry("promo", "ad"))) else null }
        val feed = app.env.feedModel(FeedSource.Ranked(RankedSort.TRENDING), withPromoted = true)
        feed.start()
        testScheduler.advanceUntilIdle()
        val rows = feed.current.items.map { it.rowKey }
        assertTrue(PostKey("promo", "ad") in rows, "the promoted entries are in: $rows")
        assertEquals(rows.distinct(), rows)
        feed.close()
    }

    @Test
    fun aVoteOnACrossPostGoesToTheOriginalAndShowsOnBothCards() = runTest {
        val unvoted = { original.replace("""{"voter":"${TestApp.USER}","rshares":100}""", """{"voter":"x3","rshares":100}""") }
        // the original stands in the same list
        val app = app(feed = { array(shared(), unvoted()) }, original = unvoted)
        val feed = feed(app)
        assertEquals(listOf(share, article), feed.current.items.map { it.rowKey }, "two rows, told apart")
        val card = feed.current.items.first()
        app.env.votes.vote(card.key.author, card.key.permlink, 10000)
        testScheduler.advanceUntilIdle()
        val (name, vote) = app.lastOperation().let { it[0].jsonPrimitive.content to it[1].jsonObject }
        assertEquals(listOf("vote", "alice", "article"), listOf(name, vote["author"]!!.jsonPrimitive.content, vote["permlink"]!!.jsonPrimitive.content))
        assertEquals(listOf(true to 4, true to 4), feed.current.items.map { it.votedByMe to it.votes })
        feed.refresh()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(true to 4, true to 4), feed.current.items.map { it.votedByMe to it.votes }, "a read from before the vote")
        feed.close()
    }

    @Test
    fun theMenuActsOnTheOriginalAndThePayoutIsBrokenDownOfIt() = runTest {
        val app = app()
        val feed = feed(app)
        val card = feed.current.items.single()
        val shown = feed.post(card)!!
        assertEquals(share to article, shown.key to shown.subject.key)
        val reply = app.env.postActions.select(PostMenuItem.REPLY, shown) as PostMenuEffect.Reply
        assertEquals(article, reply.post.key)
        assertEquals(4.5, feed.payoutPost(card)?.totalPayout)
        feed.close()
    }

    /** An original that was taken down is quoted as a notice: nothing of it is voted, tipped, answered or opened through the card. */
    @Test
    fun aCrossPostOfATakenDownPostStaysTheSharersOwn() = runTest {
        listed = """{"posts":["@alice/article"]}"""
        val app = app()
        app.env.takedowns.check()
        val feed = feed(app)
        val card = feed.current.items.single()
        assertEquals(listOf(share, share), listOf(card.key, card.rowKey))
        assertEquals(listOf("bob", "", "This post is not available."), listOf(card.author, card.title, card.summary))
        assertTrue(card.isPayoutDeclined)
        assertEquals("cross post by bob in Test Community", card.crossPostLabel)
        assertEquals(share, feed.payoutPost(card)?.key)
        val shown = feed.post(card)!!
        assertEquals(share, (app.env.postActions.select(PostMenuItem.REPLY, shown) as PostMenuEffect.Reply).post.key)
        assertFalse(PostMenuItem.CROSS_POST in app.env.postActions.menu(shown, PostMenuContext()))
        feed.close()
    }

    @Test
    fun aCrossPostWhoseOriginalCouldNotBeReadStaysTheSharersOwn() = runTest {
        val feed = feed(app(original = { null }))
        val card = feed.current.items.single()
        assertEquals(listOf(share, share), listOf(card.key, card.rowKey))
        assertEquals("bob", card.author)
        assertNull(card.crossPostLabel)
        feed.close()
    }

    /** A cross-post is a post of its own: a reply that names an original is the reply it is (RN swaps nothing in comment rows). */
    @Test
    fun aReplyIsNeverShownAsAnotherPost() = runTest {
        val feed = feed(app(feed = { array(shared(permlink = "re-x", parent = "carol" to "x")) }))
        val card = feed.current.items.single()
        assertEquals(listOf("bob", "Title of re-x"), listOf(card.author, card.title))
        assertEquals(PostKey("bob", "re-x"), card.key)
        feed.close()
    }

    /** Opened by its own address a cross-post is what the node answers, also right after a list brought it with its original. */
    @Test
    fun aListKeepsACrossPostAndItsOriginalAsTwoPosts() = runTest {
        val app = app()
        val feed = feed(app)
        val asked = app.transport.sent.size
        val screen = app.env.api.posts.getPost("bob", "share", TestApp.USER)!!
        assertNull(screen.crossPostOriginal)
        assertEquals("Body of share", screen.body)
        assertEquals("Body of article", app.env.api.posts.getPost("alice", "article", TestApp.USER)?.body)
        assertEquals(asked, app.transport.sent.size, "both from the list's read")
        feed.close()
    }

    @Test
    fun deletingEitherPostTakesTheRowAway() = runTest {
        for (gone in listOf(article, share)) {
            val app = app(feed = { array(shared(), entry("carol", "other")) })
            val feed = feed(app)
            assertEquals(2, feed.current.items.size)
            app.env.api.posts.forgetLocal(gone)
            app.env.emit(AppEvent.PostDeleted(gone))
            testScheduler.advanceUntilIdle()
            assertEquals(listOf("carol/other"), feed.current.items.map { it.rowKey.toString() }, "$gone")
            feed.refresh()
            testScheduler.advanceUntilIdle()
            assertEquals(listOf("carol/other"), feed.current.items.map { it.rowKey.toString() }, "$gone, still listed by the node")
            feed.close()
        }
    }

    /** Mute / Block hides an author's posts also where someone else shared them, on the screen and in a later read. */
    @Test
    fun aMutedAuthorsPostIsNotBroughtBackByACrossPost() = runTest {
        for (muted in listOf("alice", "bob")) {
            val app = app(feed = { array(shared(), entry("carol", "other")) })
            val feed = feed(app)
            assertEquals(listOf(share.toString(), "carol/other"), feed.current.items.map { it.rowKey.toString() })
            app.env.setAuthorMuted(muted, true)
            testScheduler.advanceUntilIdle()
            assertEquals(listOf("carol/other"), feed.current.items.map { it.rowKey.toString() }, "$muted, muted from the card's menu")
            feed.close()
            assertEquals(listOf("carol/other"), feed(app).also { it.close() }.current.items.map { it.rowKey.toString() }, "$muted, a new read")
        }
    }

    @Test
    fun theMuteListArrivingLateTakesACrossPostOfAMutedAuthorAway() = runTest {
        val app = app(feed = { array(shared(), entry("carol", "other")) })
        val feed = feed(app)
        app.env.mutedAuthors += "alice"
        app.env.emit(AppEvent.MutesLoaded)
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("carol/other"), feed.current.items.map { it.rowKey.toString() })
        feed.close()
    }

    /** The card shows the original, so the original's moderation covers it; a cross-post its community muted stays covered too. */
    @Test
    fun aCrossPostIsCoveredWhenTheOriginalOrTheCrossPostIs() = runTest {
        val gray = { json: String -> json.replace("\"gray\":false", "\"gray\":true") }
        assertTrue("\"gray\":true" in gray(original), "the fixture has the flag")
        for ((name, app) in listOf("the original" to app(original = { gray(original) }), "the cross-post" to app(feed = { array(gray(shared())) }))) {
            val feed = feed(app)
            val card = feed.current.items.single()
            assertEquals(article, card.key)
            assertTrue(card.isMuted, name)
            assertTrue(!card.mutedText.isNullOrEmpty(), name)
            feed.close()
        }
        val plain = feed(app())
        assertFalse(plain.current.items.single().isMuted)
        plain.close()
    }

    /** What a moderator changed here shows on the card of a cross-post too, whichever of the two posts it was, at once and after a read. */
    @Test
    fun aModeratorsChangeOfEitherPostShowsOnTheCard() = runTest {
        for (key in listOf(article, share)) {
            val app = app()
            val feed = feed(app)
            for (muted in listOf(true, false)) {
                app.env.recentPostChanges.muted(key, muted)
                app.env.emit(AppEvent.PostChanged(key))
                testScheduler.advanceUntilIdle()
                assertEquals(muted, feed.current.items.single().isMuted, "$key, at once")
                feed.refresh()
                testScheduler.advanceUntilIdle()
                assertEquals(muted, feed.current.items.single().isMuted, "$key, a node that does not know yet")
            }
            feed.close()
        }
    }

    @Test
    fun aChangeOfTheCrossPostDoesNotUncoverAMutedOriginal() = runTest {
        val app = app(original = { original.replace("\"gray\":false", "\"gray\":true") })
        val feed = feed(app)
        app.env.recentPostChanges.pinned(share, true)
        app.env.emit(AppEvent.PostChanged(share))
        testScheduler.advanceUntilIdle()
        val card = feed.current.items.single()
        assertTrue(card.isPinned)
        assertTrue(card.isMuted, "the original is still muted")
        assertTrue(!card.mutedText.isNullOrEmpty())
        feed.close()
    }
}
