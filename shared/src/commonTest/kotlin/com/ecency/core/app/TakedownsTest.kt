package com.ecency.core.app

import com.ecency.core.api.AccountPostsSort
import com.ecency.core.api.FakeTransport
import com.ecency.core.api.RankedSort
import com.ecency.core.api.ecency.AccountRecapResult
import com.ecency.core.api.ecency.RecapUnavailableReason
import com.ecency.core.api.ecency.Takedowns
import com.ecency.core.api.model.PostKey
import com.ecency.core.api.repository.FeedSource
import com.ecency.core.api.rpc.HttpResult
import com.ecency.core.api.search.SearchSort
import com.ecency.core.auth.AuthHttp
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What a claim takes down, with made-up names: the website's rules for its lists of posts, accounts and tags (README "Content taken down"). */
class TakedownsTest {
    private val notice = "This post is not available."
    private val lists = mutableMapOf(
        "posts" to """{"posts":["@writer/listed","@${TestApp.USER}/mine"]}""",
        "accounts" to """{"accounts":["gone-writer"]}""",
        "tags" to """{"tags":["^bad-","","(broken"]}""",
    )
    private val prefs = InMemoryPrefs()

    private fun entry(author: String, permlink: String, more: String = "") =
        """{"author":"$author","permlink":"$permlink","category":"art","title":"Title of $permlink","body":"Text of $permlink","depth":0,"children":0,
        "created":"2026-10-01T00:00:00","updated":"2026-10-02T00:00:00","json_metadata":{"tags":["art"],"image":["https://img.example/$permlink.png"],"description":"About $permlink"}$more}"""

    private fun crossPost(of: String, author: String = "writer") =
        """{"author":"curator","permlink":"shared","title":"Shared","body":"A link","depth":0,"created":"2026-10-01T00:00:00","updated":"2026-10-02T00:00:00",
        "json_metadata":{"tags":["cross-post"],"original_author":"$author","original_permlink":"$of"}}"""

    /** A phone that knows [lists] (read at the start), over a chain with a feed of three posts. */
    private suspend fun TestScope.app(read: Boolean = true, feed: String = listOf(entry("writer", "listed"), entry("writer", "other"), entry("gone-writer", "a-post")).joinToString(",", "[", "]")): TestApp {
        val app = TestApp(this) { req ->
            when (req.method) {
                "bridge.get_ranked_posts_v2", "bridge.get_account_posts_v2" -> FakeTransport.result(req, feed)
                "bridge.get_post_v2" -> req.params.jsonObject.let { p -> FakeTransport.result(req, entry(p["author"]!!.jsonPrimitive.content, p["permlink"]!!.jsonPrimitive.content)) }
                "bridge.get_discussion_v2" -> FakeTransport.result(
                    req, """{"r":${entry("writer", "other")},"c":${entry("writer", "listed", ""","depth":1,"parent_author":"writer","parent_permlink":"other"""")}}""",
                )
                "bridge.get_follow_list" -> FakeTransport.result(req, "[]")
                else -> TestApp.chain(req) ?: FakeTransport.result(req, "null")
            }
        }
        app.env.prefs = prefs
        app.authBackend.rest = { r -> lists.entries.firstOrNull { r.url == "https://ecency.com/dmca/dmca-${it.key}.json" }?.let { HttpResult(200, it.value) } }
        app.signIn()
        app.env.session.start()
        testScheduler.advanceUntilIdle()
        if (read) app.env.takedowns.check()
        return app
    }

    private fun TestApp.asked(method: String) = transport.sent.count { it.method.startsWith(method) }

    // ---- a post ----

    @Test
    fun aListedPostKeepsItsPlaceWithTheNoticeForItsText() = runTest {
        val app = app()
        val feeds = listOf(FeedSource.Ranked(RankedSort.CREATED, "art"), FeedSource.Account("writer", AccountPostsSort.BLOG))
        for (source in feeds) {
            val posts = app.env.api.feeds.page(source).posts
            assertEquals(listOf("listed", "other", "a-post"), posts.map { it.permlink })
            val card = Cards.of(posts[0], PostBodyRenderer.default(), null, null, "https://img.example")
            assertEquals(listOf("writer", "", notice, null), listOf(card.author, card.title, card.summary, card.image))
            assertEquals("Title of other", posts[1].title)
            // an account's posts stay in the lists of others
            assertEquals("Text of a-post", posts[2].body)
        }
        assertEquals(notice, app.env.api.posts.getPost("writer", "listed", null, refresh = true)?.body)
        val thread = app.env.api.posts.getDiscussion("writer", "other")
        assertEquals(listOf("Text of other", notice), listOf(thread.root?.body, thread.threads.single().comment.body))
    }

    @Test
    fun aCrossPostOfAListedPostQuotesTheNotice() = runTest {
        val page = app(feed = "[${crossPost("listed")},${crossPost("other")}]").env.api.feeds.page(FeedSource.Ranked(RankedSort.CREATED, "art"))
        assertEquals(listOf<String?>(notice, "Text of other"), page.posts.map { it.crossPostOriginal?.body })
    }

    @Test
    fun aCrossPostKeptFromBeforeQuotesTheNoticeToo() = runTest {
        val app = app(read = false, feed = "[${crossPost("listed")}]")
        val kept = app.env.api.feeds.page(FeedSource.Ranked(RankedSort.CREATED, "art")).posts.single()
        assertEquals("Text of listed", kept.crossPostOriginal?.body)
        app.env.takedowns.check()
        val shown = app.env.takedowns.shown(kept)
        assertEquals(listOf("Shared", notice), listOf(shown.title, shown.crossPostOriginal?.body))
    }

    /** The address of a listed account's post shows a notice, so a card that shares it is the sharer's own. */
    @Test
    fun aPostOfAListedAccountIsNotQuoted() = runTest {
        val app = app(read = false, feed = "[${crossPost("a-post", author = "gone-writer")}]")
        suspend fun row() = app.env.api.feeds.page(FeedSource.Ranked(RankedSort.CREATED, "art")).posts.single()
        val kept = row()
        assertEquals("Text of a-post", kept.crossPostOriginal?.body)
        app.env.takedowns.check()
        val asked = app.asked("bridge.get_post")
        assertNull(row().crossPostOriginal)
        assertEquals(asked, app.asked("bridge.get_post"))
        assertNull(app.env.takedowns.shown(kept).crossPostOriginal, "one read before")
        assertEquals("Shared", app.env.takedowns.shown(kept).subject.title)
    }

    /** The body of a post read before it was listed is kept rendered: the notice shows over it. */
    @Test
    fun anOpenPostShowsTheNoticeOnceItIsListed() = runTest {
        val app = app(read = false)
        val screen = app.env.postModel("writer", "listed").also { it.start() }
        testScheduler.advanceUntilIdle()
        assertEquals("Title of listed", screen.current.card?.title)
        val shown = screen.current.body
        app.env.takedowns.check()
        screen.refresh()
        testScheduler.advanceUntilIdle()
        assertEquals("", screen.current.card?.title)
        assertEquals(app.env.renderBody(screen.current.post!!), screen.current.body)
        assertFalse(screen.current.body == shown)
    }

    /** What was read before a list came is kept for a while: opened again from there, it shows by the list. */
    @Test
    fun aPostKeptFromBeforeItWasListedOpensWithTheNotice() = runTest {
        val app = app(read = false)
        val posts = app.env.api.posts
        assertEquals("Text of listed", posts.getPost("writer", "listed")?.body)
        assertEquals("Text of listed", posts.getDiscussion("writer", "other").threads.single().comment.body)
        val asked = app.asked("bridge.get_post") + app.asked("bridge.get_discussion")
        app.env.takedowns.check()
        assertEquals(notice, posts.getPost("writer", "listed")?.body)
        assertEquals(notice, posts.getDiscussion("writer", "other").threads.single().comment.body)
        assertEquals(asked, app.asked("bridge.get_post") + app.asked("bridge.get_discussion"), "nothing is read again for it")
    }

    @Test
    fun aSearchHidesAListedPostsTextAndSuggestionsLeaveItOut() = runTest {
        val app = app()
        val names = app.authBackend.rest!!
        app.authBackend.rest = { r ->
            val rows = listOf("listed", "other").joinToString(",", "[", "]") { """{"author":"writer","permlink":"$it","title":"Title of $it","body_marked":"Text","img_url":"https://img.example/a.png"}""" }
            if ("/search-api/" in r.url) HttpResult(200, """{"hits":2,"results":$rows}""") else names(r)
        }
        val (listed, other) = app.env.searchApi.search("text", SearchSort.NEWEST).hits
        assertEquals(listOf("", notice, ""), listOf(listed.title, listed.snippet, listed.imageUrl))
        assertEquals(listOf("Title of other", "Text"), listOf(other.title, other.snippet))
        // the listed one does not take the place its author has
        assertEquals(listOf("other"), app.env.rest.similarEntries("reader", "x", "", "", emptyList(), "").map { it.permlink })
    }

    @Test
    fun aListedPostsEarlierVersionsAreNotAskedFor() = runTest {
        val app = app()
        val history = app.env.editHistoryModel("writer", "listed").also { it.start() }
        testScheduler.advanceUntilIdle()
        assertEquals(com.ecency.core.l10n.L.native.postLists.noEditHistoryAvailable, history.current.message)
        assertTrue(app.authBackend.sent.none { "comment-history" in it.url })
    }

    /** The notice is not the author's text: nothing may write it over the real post. */
    @Test
    fun aListedPostIsNeverWrittenAgainFromItsNotice() = runTest {
        val app = app()
        val editor = app.env.editorModel(EditorArgs(EditorKind.EDIT_POST, author = TestApp.USER, permlink = "mine")).also { it.start() }
        testScheduler.advanceUntilIdle()
        assertEquals(notice, editor.current.error?.text)
        assertEquals("", editor.current.body)
        val own = app.env.api.posts.getPost(TestApp.USER, "mine")!!
        assertFalse(PostFooter.canEdit(own.copy(depth = 1), TestApp.USER))
        assertFalse(PostMenuItem.CROSS_POST in app.env.postActions.menu(own.copy(community = "hive-100001"), PostMenuContext()))
        // a pin writes the parent post again
        val reply = own.copy(author = "writer", permlink = "re", depth = 1, parentAuthor = TestApp.USER, parentPermlink = "mine", isTakenDown = false)
        app.env.postActions.select(PostMenuItem.PIN_REPLY, reply)
        testScheduler.advanceUntilIdle()
        assertEquals(0, app.broadcasts().size)
    }

    // ---- an account ----

    @Test
    fun nothingShowsUnderAListedAccountsName() = runTest {
        val app = app()
        for (sort in AccountPostsSort.entries) assertEquals(emptyList(), app.env.api.feeds.page(FeedSource.Account("gone-writer", sort)).posts)
        assertEquals(0, app.asked("bridge.get_account_posts"))
        val profile = app.env.profileModel("gone-writer", "").also { it.start() }
        val post = app.env.postModel("gone-writer", "a-post").also { it.start() }
        testScheduler.advanceUntilIdle()
        assertEquals("Content is not available", profile.current.error?.text)
        assertNull(profile.current.header)
        assertEquals(notice, post.current.missingText)
        assertTrue(post.current.notFound && post.current.post == null && !post.current.commentsLoading && !post.current.isLoading)
        post.refreshAndWait()
        assertEquals(0, app.asked("bridge.get_post") + app.asked("bridge.get_discussion"))
        assertEquals(RecapUnavailableReason.NOT_FOUND, (app.env.recapApi.account(2026, "gone-writer") as AccountRecapResult.Unavailable).reason)
    }

    // ---- a tag ----

    @Test
    fun aListedTagsFeedIsEmpty() = runTest {
        val app = app()
        assertEquals(emptyList(), app.env.api.feeds.page(FeedSource.Ranked(RankedSort.CREATED, "Bad-things")).posts)
        assertEquals(0, app.asked("bridge.get_ranked_posts"))
        // an empty and a broken pattern hide nothing
        for (tag in listOf("", "art", "not-bad-")) assertEquals(3, app.env.api.feeds.page(FeedSource.Ranked(RankedSort.CREATED, tag)).posts.size, tag)
    }

    // ---- reading the lists ----

    @Test
    fun aListThatCannotBeReadKeepsItsLastCopyAndTheOthersAreRead() = runTest {
        var now = 0L
        val sent = mutableListOf<String>()
        var fail = ""
        fun phone() = Takedowns(AuthHttp { r -> sent += r.url; r.url.substringAfterLast("dmca-").removeSuffix(".json").let { if (it == fail) HttpResult(503, "{}") else HttpResult(200, lists.getValue(it)) } }, { prefs }) { now }
        val first = phone()
        assertFalse(first.hidesPost("writer", "listed"), "nothing is hidden before a list was read")
        assertTrue(first.check())
        assertTrue(first.check())
        assertEquals(3, sent.size, "read once while fresh")

        // the next start, with one list down and another answering something else
        fail = "posts"
        lists["accounts"] = """{"accounts":{"other":true}}"""
        lists["tags"] = """{"tags":[]}"""
        val next = phone()
        assertTrue(next.hidesPost("writer", "listed") && next.hidesAccount("@Gone-Writer") && next.hidesTag("bad-things"), "the copy counts at once")
        assertFalse(next.check())
        assertTrue(next.hidesPost("writer", "listed") && next.hidesAccount("gone-writer"))
        assertFalse(next.hidesTag("bad-things"), "an empty list lists nothing")

        // asked again later: only the two that failed
        sent.clear()
        fail = ""
        lists["accounts"] = """{"accounts":["else"]}"""
        now += Takedowns.RETRY_MILLIS
        assertTrue(next.check())
        assertEquals(2, sent.size)
        assertFalse(next.hidesAccount("gone-writer"))
        now += Takedowns.STALE_MILLIS
        next.check()
        assertEquals(5, sent.size)
        // a list of something else than names is no list
        lists["posts"] = """{"posts":["@someone/else",42]}"""
        now += Takedowns.STALE_MILLIS
        assertFalse(next.check())
        assertTrue(next.hidesPost("writer", "listed"))
        // never parsed past the safe depth
        lists["posts"] = """{"posts":[""" + "[".repeat(300) + "]".repeat(300) + "]}"
        now += Takedowns.STALE_MILLIS
        assertFalse(next.check())
        assertTrue(phone().hidesPost("writer", "listed"))
    }

    /** The app starts and shows its first lists without waiting for them. */
    @Test
    fun theListsAreReadAfterTheStartAndAgainWhenOneFailed() = runTest {
        val app = app(read = false)
        val names = app.authBackend.rest!!
        var down = true
        app.authBackend.rest = { r -> if ("/dmca/" in r.url && down) HttpResult(503, "{}") else names(r) }
        app.env.shellStarted()
        app.env.shellStarted()
        testScheduler.advanceTimeBy(1_000)
        assertEquals(3, app.authBackend.sent.count { "/dmca/" in it.url })
        assertEquals("Text of listed", app.env.api.posts.getPost("writer", "listed")?.body)
        down = false
        testScheduler.advanceTimeBy(Takedowns.RETRY_MILLIS)
        assertTrue(app.env.takedowns.hidesPost("writer", "listed"))
    }

    /** The website does not filter these either. */
    @Test
    fun wavesAndPromotedPostsAreShownAsTheyAre() = runTest {
        val app = app()
        app.authBackend.rest = { r -> if ("promoted-entries" in r.url) HttpResult(200, "[${entry("writer", "listed")}]") else null }
        assertEquals("Text of listed", app.env.rest.promotedEntries().single().body)
        val wave = com.ecency.core.api.waves.WaveEntry.fromJson(kotlinx.serialization.json.Json.parseToJsonElement(entry("writer", "listed", ""","host":"ecency.waves"""")), "")
        assertEquals("Text of listed", wave?.post?.body)
    }
}
