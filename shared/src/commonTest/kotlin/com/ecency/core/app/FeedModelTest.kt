package com.ecency.core.app

import com.ecency.core.api.FakeTransport
import com.ecency.core.api.Fixtures.array
import com.ecency.core.api.Fixtures.entry
import com.ecency.core.api.RankedSort
import com.ecency.core.api.model.Post
import com.ecency.core.api.model.PostKey
import com.ecency.core.api.repository.FeedSource
import com.ecency.core.api.rpc.HttpResult
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FeedModelTest {
    private val source = FeedSource.Ranked(RankedSort.TRENDING)

    private fun page(prefix: String, count: Int) = array(
        *Array(count) {
            entry(
                "author$it", "$prefix-$it", pending = "1.234 HBD",
                votes = listOf("x$it", "spike-voter").take(if (it == 0) 2 else 1),
                metadata = """{"tags":["test"],"image":["https://example.com/$prefix-$it.jpg"],"description":"Card $it of $prefix"}""",
            )
        },
    )

    /** Issue #3701: a tag or community that does not exist shows that, is not an error and is not reported. */
    @Test
    fun aTagOrCommunityThatDoesNotExistShowsNotFoundAndIsNotReported() = runTest {
        val reporter = RecordingReporter()
        run {
            val app = TestApp(this) { req ->
                val tag = req.params.toString()
                when {
                    req.method != "bridge.get_ranked_posts" -> HttpResult(500, "no fixture")
                    "hive-999999" in tag -> FakeTransport.error(req, -32602, "Invalid parameters: Community hive-999999 does not exist")
                    else -> FakeTransport.error(req, -32602, "Invalid parameters: Tag nosuchtag does not exist")
                }
            }
            app.env.crashReporter = reporter
            for ((tag, text) in listOf("nosuchtag" to FeedCopy.TAG_HAS_NO_POSTS, "hive-999999" to FeedCopy.COMMUNITY_NOT_FOUND)) {
                val feed = app.env.feedModel(FeedSource.Ranked(RankedSort.CREATED, tag))
                feed.start()
                testScheduler.advanceUntilIdle()
                val s = feed.current
                assertNull(s.error, tag)
                assertTrue(s.loaded && s.endReached && s.items.isEmpty(), tag)
                assertEquals(text, s.emptyText, tag)
                feed.close()
            }
            assertEquals(emptyList(), reporter.reports.map { it.tags["where"] })
        }
    }

    /**
     * Sentry ECENCY-MOBILE-3X2: the communities feed ("my") needs the observer. Signed out (a logout while it was
     * open reloads it on SessionChanged) it asks nothing and shows an empty list; the bridge would refuse with
     * "invalid account (not specified)", which was reported. Signed in again, it loads.
     */
    @Test
    fun theCommunitiesFeedAsksNothingSignedOut() = runTest {
        val reporter = RecordingReporter()
        val asked = mutableListOf<String>()
        val app = TestApp(this) { req ->
            if (req.method != "bridge.get_ranked_posts") return@TestApp HttpResult(500, "no fixture")
            asked += req.params.toString()
            if ("\"observer\":\"\"" in req.params.toString() || "observer" !in req.params.toString()) {
                FakeTransport.error(req, -32602, "Assert Exception:invalid account (not specified)")
            } else FakeTransport.result(req, "[]")
        }
        app.env.crashReporter = reporter
        app.env.session.start()
        testScheduler.advanceUntilIdle()
        val feed = app.env.feedModel(FeedSource.myCommunities())
        feed.start()
        testScheduler.advanceUntilIdle()
        assertEquals(emptyList(), asked, "nothing asked without an observer")
        assertNull(feed.current.error)
        assertTrue(feed.current.loaded && feed.current.items.isEmpty())
        feed.refresh()
        testScheduler.advanceUntilIdle()
        assertEquals(emptyList(), asked, "nor on a refresh")
        // review: any sort of the "my" feed (saved navigation can bring one back)
        val trending = app.env.feedModel(FeedSource.Ranked(RankedSort.TRENDING, "my"))
        trending.start()
        testScheduler.advanceUntilIdle()
        assertEquals(emptyList(), asked, "nor for another sort")
        trending.close()
        assertEquals(emptyList(), reporter.reports.map { it.tags["where"] })
        feed.close()
    }

    /** Review (#3787): after a logout the communities feed's earlier cards never come back (a mute redisplays the feed). */
    @Test
    fun theCommunitiesFeedForgetsItsCardsOnLogout() = runTest {
        val app = TestApp(this) { req ->
            if (req.method == "bridge.get_ranked_posts") FakeTransport.result(req, page("my", 3)) else HttpResult(500, "no fixture")
        }
        app.signIn()
        app.env.session.start()
        testScheduler.advanceUntilIdle()
        val feed = app.env.feedModel(FeedSource.myCommunities())
        feed.start()
        testScheduler.advanceUntilIdle()
        assertEquals(3, feed.current.items.size)
        app.env.session.signOut()
        testScheduler.advanceUntilIdle()
        assertTrue(feed.current.items.isEmpty())
        app.env.setAuthorMuted("spammer", true)
        testScheduler.advanceUntilIdle()
        assertTrue(feed.current.items.isEmpty(), "no earlier card back: ${feed.current.items.map { it.key }}")
        feed.close()
    }

    /** Review of #3706: a feed refreshed into "not found" drops the cards it showed. */
    @Test
    fun aFeedRefreshedIntoNotFoundShowsNoOldCards() = runTest {
        var missing = false
        val app = TestApp(this) { req ->
            if (req.method != "bridge.get_ranked_posts") HttpResult(500, "no fixture")
            else if (missing) FakeTransport.error(req, -32602, "Invalid parameters: Tag gone does not exist")
            else FakeTransport.result(req, page("p", 3))
        }
        val feed = app.env.feedModel(FeedSource.Ranked(RankedSort.CREATED, "gone"))
        feed.start()
        testScheduler.advanceUntilIdle()
        assertEquals(3, feed.current.items.size)
        missing = true
        feed.refresh()
        testScheduler.advanceUntilIdle()
        assertEquals(FeedNotFound.TAG, feed.current.notFound)
        assertTrue(feed.current.items.isEmpty(), "the old cards go")
        feed.close()
    }

    /**
     * Sentry ECENCY-MOBILE-3YF: a tag feed opened with a tag the node refuses ("invalid tag": a link, a typed tag, a
     * pill) was an error report. A capital is asked in lower case (the tag the node keeps), and a tag it still refuses
     * is "this tag has no posts", as one it does not know.
     */
    @Test
    fun aTagIsAskedInLowerCaseAndOneTheNodeRefusesHasNoPosts() = runTest {
        val asked = mutableListOf<String>()
        val app = TestApp(this) { req ->
            if (req.method != "bridge.get_ranked_posts") return@TestApp HttpResult(500, "no fixture")
            val tag = req.params.jsonObject["tag"]!!.jsonPrimitive.content
            asked += tag
            if (tag == "travel") FakeTransport.result(req, page("p", 3))
            else FakeTransport.error(req, -32602, "Invalid parameters: invalid tag `$tag`")
        }
        val travel = app.env.feedModel(FeedSource.Ranked(RankedSort.CREATED, " Travel"))
        travel.start()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("travel"), asked)
        assertEquals(3, travel.current.items.size)
        travel.close()

        val bad = app.env.feedModel(FeedSource.Ranked(RankedSort.CREATED, "3speak,"))
        bad.start()
        testScheduler.advanceUntilIdle()
        assertEquals(FeedNotFound.TAG, bad.current.notFound)
        assertNull(bad.current.error)
        bad.close()
    }

    /**
     * Sentry ECENCY-MOBILE-3YS: a post deleted here showed again in a list opened after the delete (hivemind still
     * listed it), and deleting it again failed "not found". The list leaves it out, as the open lists already did.
     */
    @Test
    fun aListOpenedAfterADeleteHereLeavesThePostOut() = runTest {
        val app = TestApp(this) { req ->
            if (req.method != "bridge.get_ranked_posts") HttpResult(500, "no fixture") else FakeTransport.result(req, page("p", 3))
        }
        app.env.api.posts.forgetLocal(PostKey("author1", "p-1"))
        val feed = app.env.feedModel(FeedSource.Ranked(RankedSort.CREATED, "hive"))
        feed.start()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("p-0", "p-2"), feed.current.items.map { it.key.permlink })
        feed.close()
    }

    @Test
    fun aPostWhoseCardCannotBeMadeNeverHidesThePage() = runTest {
        val renderer = object : PostBodyRenderer by InterimPostBodyRenderer(TestApp.PROXY) {
            override fun summary(post: Post): String = if (post.permlink == "p-1") error("no card") else post.permlink
        }
        val app = TestApp(this, bodyRenderer = renderer) { req ->
            if (req.method != "bridge.get_ranked_posts") HttpResult(500, "no fixture") else FakeTransport.result(req, page("p", 3))
        }
        val feed = app.env.feedModel(FeedSource.Ranked(RankedSort.CREATED, "hive"))
        feed.start()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("p-0", "p-2"), feed.current.items.map { it.key.permlink })
        assertNull(feed.current.error)
        feed.close()
    }

    @Test
    fun aFeedLeftWhileItsCardsAreMadeMakesNoMore() = runTest {
        var feed: FeedModel? = null
        var made = 0
        val renderer = object : PostBodyRenderer by InterimPostBodyRenderer(TestApp.PROXY) {
            override fun summary(post: Post): String {
                made++
                feed!!.close()
                return ""
            }
        }
        val app = TestApp(this, bodyRenderer = renderer) { req ->
            if (req.method != "bridge.get_ranked_posts") HttpResult(500, "no fixture") else FakeTransport.result(req, page("p", 3))
        }
        feed = app.env.feedModel(FeedSource.Ranked(RankedSort.CREATED, "hive"))
        feed.start()
        testScheduler.advanceUntilIdle()
        assertEquals(1, made)
    }

    /** Review of the delete filter: a delete that lands while a page's cards are made does not come back with them. */
    @Test
    fun aDeleteLandingWhileThePageRendersStaysOut() = runTest {
        var app: TestApp? = null
        val gone = PostKey("author1", "p-1")
        // the delete lands while this page's cards are made, after the page was read and filtered
        val renderer = object : PostBodyRenderer by InterimPostBodyRenderer(TestApp.PROXY) {
            override fun summary(post: Post): String {
                if (post.key == gone) app!!.env.emit(AppEvent.PostDeleted(gone))
                return InterimPostBodyRenderer(TestApp.PROXY).summary(post)
            }
        }
        app = TestApp(this, bodyRenderer = renderer) { req ->
            if (req.method != "bridge.get_ranked_posts") HttpResult(500, "no fixture") else FakeTransport.result(req, page("p", 3))
        }
        val feed = app.env.feedModel(FeedSource.Ranked(RankedSort.CREATED, "hive"))
        feed.start()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("p-0", "p-2"), feed.current.items.map { it.key.permlink })
        feed.close()
    }

    /**
     * Review of the delete filter: a first page holding only posts deleted here is no page to show, so the next one is
     * read by itself (a list with no card on screen never asks for more).
     */
    @Test
    fun aPageOfPostsDeletedHereReadsTheNextOne() = runTest {
        var reads = 0
        val app = TestApp(this) { req ->
            if (req.method != "bridge.get_ranked_posts") HttpResult(500, "no fixture")
            else FakeTransport.result(req, if (reads++ == 0) page("gone", 10) else page("live", 3))
        }
        (0 until 10).forEach { app.env.api.posts.forgetLocal(PostKey("author$it", "gone-$it")) }
        val feed = app.env.feedModel(FeedSource.Ranked(RankedSort.CREATED, "hive"))
        feed.start()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("live-0", "live-1", "live-2"), feed.current.items.map { it.key.permlink })
        feed.close()
    }

    /**
     * Review of the delete filter (greptile): a page whose only card was deleted while it was made leaves nothing on
     * screen to ask for more, so the next page is read by itself.
     */
    @Test
    fun aPageEmptiedByADeleteWhileItRendersReadsTheNextOne() = runTest {
        var app: TestApp? = null
        var reads = 0
        val gone = PostKey("author0", "first-0")
        val renderer = object : PostBodyRenderer by InterimPostBodyRenderer(TestApp.PROXY) {
            override fun summary(post: Post): String {
                if (post.key == gone) app!!.env.emit(AppEvent.PostDeleted(gone))
                return InterimPostBodyRenderer(TestApp.PROXY).summary(post)
            }
        }
        app = TestApp(this, bodyRenderer = renderer) { req ->
            if (req.method != "bridge.get_ranked_posts") HttpResult(500, "no fixture")
            else FakeTransport.result(req, if (reads++ == 0) page("first", 1) else page("next", 2))
        }
        val feed = app.env.feedModel(FeedSource.Ranked(RankedSort.CREATED, "hive"))
        feed.start()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("next-0", "next-1"), feed.current.items.map { it.key.permlink })
        feed.close()
    }

    /** Review of the delete filter: pages emptied one after another while they render stop at the auto-read cap. */
    @Test
    fun pagesEmptiedWhileTheyRenderStopAtTheCap() = runTest {
        var app: TestApp? = null
        var reads = 0
        val renderer = object : PostBodyRenderer by InterimPostBodyRenderer(TestApp.PROXY) {
            override fun summary(post: Post): String {
                app!!.env.emit(AppEvent.PostDeleted(post.key))
                return InterimPostBodyRenderer(TestApp.PROXY).summary(post)
            }
        }
        app = TestApp(this, bodyRenderer = renderer) { req ->
            // the node ends after 20 pages: without a cap the feed would read them all
            if (req.method != "bridge.get_ranked_posts") HttpResult(500, "no fixture")
            else FakeTransport.result(req, if (reads >= 20) "[]" else page("p${reads++}", 1))
        }
        val feed = app.env.feedModel(FeedSource.Ranked(RankedSort.CREATED, "hive"))
        feed.start()
        testScheduler.advanceUntilIdle()
        assertTrue(feed.current.items.isEmpty())
        assertEquals(1 + FeedModel.MAX_AUTO_ADVANCE, reads, "the first page and the capped reads after it")
        feed.close()
    }

    /** Review of the delete filter: a wave deleted and published again (same text, same key) shows again in an open list. */
    @Test
    fun aWavePublishedAgainShowsAgainInAnOpenList() = runTest {
        val app = TestApp(this) { req ->
            if (req.method != "bridge.get_ranked_posts") HttpResult(500, "no fixture") else FakeTransport.result(req, page("p", 3))
        }
        val feed = app.env.feedModel(FeedSource.Ranked(RankedSort.CREATED, "hive"))
        feed.start()
        testScheduler.advanceUntilIdle()
        val wave = PostKey("author1", "p-1")
        app.env.emit(AppEvent.PostDeleted(wave))
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("p-0", "p-2"), feed.current.items.map { it.key.permlink })
        app.env.emit(AppEvent.WavePosted(wave))
        feed.refresh()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("p-0", "p-1", "p-2"), feed.current.items.map { it.key.permlink })
        feed.close()
    }

    /**
     * Review of the delete filter (coderabbit): pages of posts deleted here and a page emptied while it renders share
     * one auto-read budget: the first page and at most [FeedModel.MAX_AUTO_ADVANCE] more, never one past it.
     */
    @Test
    fun deletedPagesAndAnEmptiedPageShareOneReadBudget() = runTest {
        var app: TestApp? = null
        var reads = 0
        val renderer = object : PostBodyRenderer by InterimPostBodyRenderer(TestApp.PROXY) {
            override fun summary(post: Post): String {
                app!!.env.emit(AppEvent.PostDeleted(post.key))
                return InterimPostBodyRenderer(TestApp.PROXY).summary(post)
            }
        }
        app = TestApp(this, bodyRenderer = renderer) { req ->
            if (req.method != "bridge.get_ranked_posts") HttpResult(500, "no fixture")
            else FakeTransport.result(req, if (reads >= 20) "[]" else page("p${reads++}", 1))
        }
        // the first five pages hold posts deleted here (the first read and four auto reads); the sixth, read by the last
        // auto read, is emptied while it renders
        (0 until 5).forEach { app.env.api.posts.forgetLocal(PostKey("author0", "p$it-0")) }
        val feed = app.env.feedModel(FeedSource.Ranked(RankedSort.CREATED, "hive"))
        feed.start()
        testScheduler.advanceUntilIdle()
        assertTrue(feed.current.items.isEmpty())
        assertEquals(1 + FeedModel.MAX_AUTO_ADVANCE, reads, "the budget was spent by the deleted pages")
        feed.close()
    }

    /** Review of the delete filter: a promoted post deleted here does not come back with the promoted entries. */
    @Test
    fun aPromotedPostDeletedHereStaysOut() = runTest {
        val app = TestApp(this) { req ->
            if (req.method != "bridge.get_ranked_posts") HttpResult(500, "no fixture") else FakeTransport.result(req, page("p", 6))
        }
        app.authBackend.rest = { r ->
            if (r.url.endsWith("/private-api/promoted-entries")) HttpResult(200, "[${entry("promo", "gone")},${entry("promo", "ad")}]") else null
        }
        app.env.api.posts.forgetLocal(PostKey("promo", "gone"))
        val feed = app.env.feedModel(FeedSource.Ranked(RankedSort.TRENDING), withPromoted = true)
        feed.start()
        testScheduler.advanceUntilIdle()
        val shown = feed.current.items.map { it.key.permlink }
        assertTrue("ad" in shown, "the promoted entries are in: $shown")
        assertFalse("gone" in shown, "$shown")
        // deleted while shown: the card goes, and its menu can no longer find the post
        val ad = feed.current.items.single { it.key.permlink == "ad" }
        assertNotNull(feed.post(ad))
        app.env.emit(AppEvent.PostDeleted(ad.key))
        testScheduler.advanceUntilIdle()
        assertFalse("ad" in feed.current.items.map { it.key.permlink })
        assertNull(feed.post(ad))
        feed.close()
    }

    /** Review of #3701: a later page whose start post was deleted is an error with retry, not "this tag has no posts". */
    @Test
    fun aLaterPageWhosePostIsGoneIsAnErrorNotTheEnd() = runTest {
        var reads = 0
        val app = TestApp(this) { req ->
            if (req.method != "bridge.get_ranked_posts") return@TestApp HttpResult(500, "no fixture")
            if (reads++ == 0) FakeTransport.result(req, page("p1", 10)) else FakeTransport.error(req, -32602, "Invalid parameters: Post author9/p1-9 does not exist")
        }
        val feed = app.env.feedModel(FeedSource.Ranked(RankedSort.CREATED, "hive"))
        feed.start()
        testScheduler.advanceUntilIdle()
        feed.loadMore()
        testScheduler.advanceUntilIdle()
        assertNull(feed.current.notFound)
        assertNotNull(feed.current.error)
        assertFalse(feed.current.endReached)
        feed.close()
    }

    @Test
    fun pagesAppendUntilAnEmptyPage() = runTest {
        val pages = ArrayDeque(listOf(page("p1", 10), page("p2", 4), "[]"))
        val app = TestApp(this) { FakeTransport.result(it, pages.removeFirst()) }
        val feed = app.env.feedModel(source)
        val seen = mutableListOf<FeedState>()
        val watch = feed.watch { seen += it }

        feed.start()
        assertTrue(feed.current.isLoading)
        testScheduler.advanceUntilIdle()
        assertEquals(10, feed.current.items.size)
        assertTrue(feed.current.loaded)
        assertFalse(feed.current.isLoading)

        feed.loadMore()
        assertTrue(feed.current.isLoadingMore)
        testScheduler.advanceUntilIdle()
        assertEquals(14, feed.current.items.size)
        assertFalse(feed.current.endReached)

        feed.loadMore()
        testScheduler.advanceUntilIdle()
        assertTrue(feed.current.endReached)
        assertEquals(14, feed.current.items.size)

        feed.loadMore() // at the end: no request
        testScheduler.advanceUntilIdle()
        assertEquals(3, app.transport.sent.size)
        val cursor = app.transport.sent[1].params.jsonObject
        assertEquals("p1-9", cursor["start_permlink"]?.jsonPrimitive?.content)

        // watch delivered the initial state and every change, and stops after close
        assertTrue(seen.first().items.isEmpty())
        assertEquals(14, seen.last().items.size)
        watch.close()
        assertTrue(watch.isClosed)
        feed.close()
    }

    /**
     * A first page whose every post is filtered out (muted author, or NSFW under "Always hide") is not the end of
     * the feed: the model asks for the next page itself. The list only pages from a card on screen, so it used to
     * stay on the loading skeleton for good, pull to refresh included.
     */
    @Test
    fun aFirstPageFilteredAwayLoadsTheNextPage() = runTest {
        val muted = array(*Array(10) { entry("spammer", "s-$it") })
        val pages = ArrayDeque(listOf(muted, page("p2", 4)))
        val app = TestApp(this) { FakeTransport.result(it, pages.removeFirstOrNull() ?: "[]") }
        app.env.setAuthorMuted("spammer", true)
        val feed = app.env.feedModel(FeedSource.Account("alice", com.ecency.core.api.AccountPostsSort.FEED))
        feed.start()
        testScheduler.advanceUntilIdle()
        assertEquals(4, feed.current.items.size, "the next page was loaded: ${feed.current}")
        assertTrue(feed.current.endReached)
        feed.refresh()
        testScheduler.advanceUntilIdle()
        assertTrue(feed.current.loaded)
        feed.close()
    }

    /**
     * Review of #3617: a feed where nearly everything is filtered (an nsfw tag under "Always hide", a muted author's
     * blog) read its whole history back to back with the skeleton up. The model reads the page asked for and at most
     * [FeedModel.MAX_AUTO_ADVANCE] more, then shows the empty state; loading more goes on from where the pager is,
     * and every page read counts in [FeedState.pages].
     */
    @Test
    fun aFeedWhoseEveryPageIsFilteredStopsAfterTheCapAndLoadsOnWhenAsked() = runTest {
        var reads = 0
        val app = TestApp(this) { req ->
            if (req.method != "bridge.get_ranked_posts") return@TestApp HttpResult(500, "no fixture")
            reads++
            // twelve pages of the muted author, then visible posts, then the end (well before 50 pages)
            val body = when {
                reads <= 12 -> array(*Array(10) { entry("spammer", "s-$reads-$it") })
                reads <= 50 -> page("v$reads", 3)
                else -> "[]"
            }
            FakeTransport.result(req, body)
        }
        app.env.setAuthorMuted("spammer", true)
        val feed = app.env.feedModel(source)
        feed.start()
        testScheduler.advanceUntilIdle()
        assertEquals(6, reads, "the page asked for and 5 more, not the whole history")
        val s = feed.current
        assertTrue(s.loaded && !s.isLoading && !s.isLoadingMore, "the skeleton gives way to the empty state: $s")
        assertTrue(s.items.isEmpty())
        assertFalse(s.endReached, "more may follow: loading more goes on")
        assertEquals(6, s.pages, "every page read counts")

        feed.loadMore()
        testScheduler.advanceUntilIdle()
        assertEquals(12, reads, "load more reads on from where the pager is, with the same cap")
        assertTrue(feed.current.items.isEmpty())
        assertEquals(12, feed.current.pages)

        feed.loadMore()
        testScheduler.advanceUntilIdle()
        assertEquals(13, reads)
        assertEquals((0 until 3).map { "v13-$it" }, feed.current.items.map { it.key.permlink })
        assertEquals(13, feed.current.pages)
        feed.close()
    }

    @Test
    fun cardData() = runTest {
        val app = TestApp(this) { FakeTransport.result(it, page("p", 1)) }
        app.signIn()
        app.env.session.start()
        testScheduler.advanceUntilIdle()
        val feed = app.env.feedModel(source)
        feed.start()
        testScheduler.advanceUntilIdle()
        val card = feed.current.items.single()
        assertEquals(PostKey("author0", "p-0"), card.key)
        assertEquals("https://i.ecency.com/u/author0/avatar/small", card.avatarUrl)
        assertEquals(50, card.reputation)
        assertEquals("Title of p-0", card.title)
        assertEquals("Card 0 of p", card.summary)
        assertTrue(card.image!!.startsWith("https://i.ecency.com/p/"), card.image)
        assertTrue(card.image!!.endsWith("width=600&height=500"), card.image)
        assertEquals("$1.234", card.payoutText)
        assertEquals(2, card.votes)
        assertEquals(0, card.comments)
        assertTrue(card.votedByMe)
        assertEquals(1_790_848_800_000L, card.createdEpochMillis) // 2026-10-01T10:00:00Z
        assertEquals("5d", TimeAgo.short(card.createdEpochMillis, TestApp.NOW))
        // the observer is the signed-in account
        assertEquals("spike-voter", app.transport.sent.last().params.jsonObject["observer"]?.jsonPrimitive?.content)
        feed.close()
    }

    @Test
    fun firstPageErrorThenRetry() = runTest {
        var fail = true
        val app = TestApp(this) { if (fail) HttpResult(503, "down") else FakeTransport.result(it, page("p", 3)) }
        val feed = app.env.feedModel(source)
        feed.start()
        testScheduler.advanceUntilIdle()
        val error = assertNotNull(feed.current.error)
        assertEquals(ErrorKind.NETWORK, error.kind)
        assertTrue(error.retryable)
        assertTrue(feed.current.items.isEmpty())
        assertFalse(feed.current.loaded)

        fail = false
        feed.retry()
        testScheduler.advanceUntilIdle()
        assertNull(feed.current.error)
        assertEquals(3, feed.current.items.size)
        feed.close()
    }

    @Test
    fun loadMoreErrorKeepsItemsAndRetryContinuesFromTheCursor() = runTest {
        var calls = 0
        val app = TestApp(this) {
            calls++
            when (calls) {
                1 -> FakeTransport.result(it, page("p1", 10))
                in 2..7 -> HttpResult(503, "down") // every attempt: three nodes, twice (SDK retry 5)
                else -> FakeTransport.result(it, page("p2", 2))
            }
        }
        val feed = app.env.feedModel(source)
        feed.start()
        testScheduler.advanceUntilIdle()
        feed.loadMore()
        testScheduler.advanceUntilIdle()
        assertEquals(10, feed.current.items.size)
        assertEquals(ErrorKind.NETWORK, feed.current.error?.kind)

        feed.loadMore() // blocked while the error shows
        testScheduler.advanceUntilIdle()
        assertEquals(7, calls)

        feed.retry()
        testScheduler.advanceUntilIdle()
        assertEquals(12, feed.current.items.size)
        assertEquals("p1-9", app.transport.sent.last().params.jsonObject["start_permlink"]?.jsonPrimitive?.content)
        feed.close()
    }

    @Test
    fun refreshReplacesItemsAndKeepsThemVisibleMeanwhile() = runTest {
        var prefix = "old"
        val app = TestApp(this) { FakeTransport.result(it, page(prefix, 2)) }
        val feed = app.env.feedModel(source)
        feed.start()
        testScheduler.advanceUntilIdle()
        prefix = "new"
        feed.refresh()
        assertTrue(feed.current.isRefreshing)
        assertEquals(2, feed.current.items.size) // still shown
        testScheduler.advanceUntilIdle()
        assertFalse(feed.current.isRefreshing)
        assertEquals(listOf("new-0", "new-1"), feed.current.items.map { it.key.permlink })
        // a refresh starts from the top
        assertNull(app.transport.sent.last().params.jsonObject["start_permlink"])
        feed.close()
    }

    @Test
    fun failedRefreshRetriesFromTheTop() = runTest {
        var down = false
        val app = TestApp(this) { if (down) HttpResult(503, "") else FakeTransport.result(it, page("p", 10)) }
        val feed = app.env.feedModel(source)
        feed.start()
        testScheduler.advanceUntilIdle()
        down = true
        feed.refresh()
        testScheduler.advanceUntilIdle()
        assertEquals(10, feed.current.items.size)
        assertNotNull(feed.current.error)
        down = false
        feed.retry()
        testScheduler.advanceUntilIdle()
        assertEquals(10, feed.current.items.size) // replaced, not appended
        assertNull(app.transport.sent.last().params.jsonObject["start_permlink"])
        feed.close()
    }

    @Test
    fun cardsAreBuiltOffTheMainThread() = runTest {
        val app = TestApp(this) { FakeTransport.result(it, page("p", 3)) }
        val feed = app.env.feedModel(source)
        feed.start()
        testScheduler.advanceUntilIdle()
        assertEquals(3, feed.current.items.size)
        assertEquals(emptyList(), app.renderer.offRenderCalls)
        assertTrue(app.render.dispatches > 0)
        feed.close()
    }

    @Test
    fun aV2FeedCardCountsVotesFromStats() = runTest {
        // #3671 acceptance: v2 entries carry no voter list; the card's count is stats.total_votes
        val row = com.ecency.core.api.Fixtures.v2(entry("author0", "p-0", votes = listOf("x")), totalVotes = 1225, observerVote = """{"rshares":5,"percent":100}""")
        val app = TestApp(this) { req ->
            if (req.method == "bridge.get_ranked_posts_v2") FakeTransport.result(req, "[$row]") else TestApp.chain(req) ?: HttpResult(500, "")
        }
        app.signIn()
        app.env.session.start()
        testScheduler.advanceUntilIdle()
        val feed = app.env.feedModel(source)
        feed.start()
        testScheduler.advanceUntilIdle()
        assertEquals(1225, feed.current.items.firstOrNull()?.votes)
        assertEquals(true, feed.current.items.firstOrNull()?.votedByMe)
        feed.close()
    }
}
