package com.ecency.core.app

import com.ecency.core.api.AccountPostsSort
import com.ecency.core.api.RankedSort
import com.ecency.core.api.model.Post
import com.ecency.core.api.repository.FeedSource
import com.ecency.core.render.RenderHelper
import com.ecency.core.render.blocks.Block
import com.ecency.core.render.blocks.BlockBuilder
import com.ecency.core.render.blocks.Inline
import com.ecency.core.render.blocks.LinkTarget
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LinkRouterTest {
    @Test
    fun validTargets() {
        assertEquals(Route.Post("alice", "hello-world"), LinkRouter.route(LinkTarget.Post("alice", "hello-world")))
        assertEquals(Route.Profile("alice.bob"), LinkRouter.route(LinkTarget.Author("alice.bob")))
        assertEquals(Route.Feed(FeedSource.Ranked(RankedSort.CREATED, "photo"), "#photo"), LinkRouter.route(LinkTarget.Tag("photo", "created")))
        assertEquals(Route.Feed(FeedSource.Ranked(RankedSort.TRENDING, "photo"), "#photo"), LinkRouter.route(LinkTarget.Tag("photo", null)))
        assertEquals(
            Route.Feed(FeedSource.Ranked(RankedSort.HOT, "hive-125125"), "hive-125125"),
            LinkRouter.route(LinkTarget.Community("hive-125125", "hot")),
        )
        assertEquals(Route.ExternalBrowser("https://example.com/a?b=1"), LinkRouter.route(LinkTarget.External("https://example.com/a?b=1")))
        assertEquals(Route.ExternalBrowser("http://example.com"), LinkRouter.route(LinkTarget.External("http://example.com")))
        assertEquals(
            Route.VideoPlayer("https://www.youtube.com/embed/dQw4w9WgXcQ?autoplay=1&start=42"),
            LinkRouter.route(LinkTarget.Youtube("dQw4w9WgXcQ", 42)),
        )
        assertEquals(
            Route.VideoPlayer("https://www.youtube.com/embed/dQw4w9WgXcQ?autoplay=1"),
            LinkRouter.route(LinkTarget.Youtube("dQw4w9WgXcQ", -5)),
        )
        assertEquals(FeedSource.Account("alice", AccountPostsSort.BLOG), LinkRouter.profileFeed("alice"))
    }

    private fun targets(body: String) = BlockBuilder.build(RenderHelper().renderPostBody(body, forApp = true))
        .filterIsInstance<Block.Paragraph>().flatMap { it.inlines }.filterIsInstance<Inline.Link>().map { it.target }

    /** RN postInteractionHandler parseWavesUrl: the wave's thread, not the browser. */
    @Test
    fun aWavesAddressInABodyOpensTheWave() {
        val url = "https://ecency.com/waves/alice/wave-2026"
        assertEquals<List<Route>>(List(2) { Route.Post("alice", "wave-2026") }, targets("[a wave]($url)\n\n$url").map(LinkRouter::route))
        for (same in listOf("https://www.ecency.com/waves/alice/wave-2026/", "http://ecency.com/waves/alice/wave-2026?referral=bob", "https://ecency.com/waves/Alice/wave-2026#replies")) {
            assertEquals(Route.Post("alice", "wave-2026"), LinkRouter.route(LinkTarget.External(same)), same)
        }
        assertEquals(Route.Post("bob", "re-wave"), LinkRouter.route(LinkTarget.External("$url#@bob/re-wave")), "the reply the address names")
        for (other in listOf("https://ecency.com/waves", "https://ecency.com/waves/alice", "https://ecency.com/waves/alice/wave/x", "https://evil.example/waves/alice/wave-2026")) {
            assertEquals(Route.ExternalBrowser(other), LinkRouter.route(LinkTarget.External(other)), other)
        }
    }

    /** What follows the topic (a referral, a slash, a fragment) is no part of its name; a page that is no topic stays a page. */
    @Test
    fun aTopicLinkWithMoreBehindItStillOpens() {
        fun opened(url: String) = targets("[a label]($url)").map(LinkRouter::route).single()
        val community = Route.Feed(FeedSource.Ranked(RankedSort.CREATED, "hive-153850"), "#hive-153850")
        for (url in listOf("https://ecency.com/created/hive-153850", "https://ecency.com/created/hive-153850/", "https://ecency.com/created/hive-153850?referral=bob", "/created/hive-153850/#top")) {
            assertEquals<Route>(community, opened(url), url)
        }
        for (page in listOf("https://ecency.com/trending/", "https://ecency.com/trending/?referral=bob", "https://ecency.com/created/hive-153850/subscribers", "https://ecency.com/hot/фото")) {
            assertEquals<Route>(Route.ExternalBrowser(page), opened(page), page)
        }
        assertEquals<Route>(Route.ExternalBrowser("https://ecency.com/created/hive-153850/roles"), opened("/created/hive-153850/roles"))
        // bare: the topic by its name, a page by its address
        fun text(url: String) = BlockBuilder.build(RenderHelper().renderPostBody(url, forApp = true)).filterIsInstance<Block.Paragraph>()
            .flatMap { it.inlines }.filterIsInstance<Inline.Link>().single().children.filterIsInstance<Inline.Text>().joinToString("") { it.text }
        assertEquals("/created/hive-153850", text("https://ecency.com/created/hive-153850?referral=bob"))
        assertEquals("https://ecency.com/trending/", text("https://ecency.com/trending/"))
    }

    @Test
    fun aMailOrPhoneLinkGoesToTheSystem() {
        assertEquals<List<Route>>(listOf(Route.Contact("mailto:bob@example.com?subject=Hi"), Route.Contact("tel:+1234567")), targets("[mail](mailto:bob@example.com?subject=Hi) or [call](tel:+1234567)").map(LinkRouter::route))
        assertIs<Route.Unsupported>(LinkRouter.route(LinkTarget.Contact("https://example.com")))
        assertIs<Route.Unsupported>(LinkRouter.route(LinkTarget.External("mailto:bob@example.com")))
        assertNull(NavEntry.from(Route.Contact("tel:+1234567")), "never a screen")
        // the sheet offers no browser for it, and shows all of it
        assertEquals("mailto:bob@example.com?subject=Hi", LinkSheet.display("mailto:bob@example.com?subject=Hi"))
        assertNull(LinkSheet.exploreScreen("mailto:bob@example.com"))
        assertEquals("Open", LinkSheet.openSystem("tel:+1234567"))
        assertEquals(LinkSheet.OPEN_SYSTEM, LinkSheet.openSystem("https://example.com"))
    }

    @Test
    fun maliciousTargetsAreUnsupported() {
        val bad = listOf(
            LinkTarget.External("javascript:alert(1)"),
            LinkTarget.External("JaVaScRiPt:alert(1)"),
            LinkTarget.External("data:text/html,<script>alert(1)</script>"),
            LinkTarget.External("file:///etc/passwd"),
            LinkTarget.External("intent://scan#Intent;scheme=zxing;end"),
            LinkTarget.External("//evil.example"),
            LinkTarget.External("https://evil.example\nSet-Cookie: x"),
            LinkTarget.External("https://"),
            LinkTarget.External("https://evil.example:80abc/"),
            LinkTarget.External("https://example.com\\x"),
            LinkTarget.External("hive://sign/op/transfer"),
            LinkTarget.AppUri("javascript://alert(1)"),
            LinkTarget.AppUri("intent://scan"),
            LinkTarget.AppUri("hive://sign op"),
            LinkTarget.Video("https://evil.example/player"),
            LinkTarget.Video("javascript:alert(1)"),
            LinkTarget.Youtube("dQw4w9WgXcQ\"><x", 0),
            LinkTarget.Youtube("short", 0),
            LinkTarget.Post("alice", "../../etc"),
            LinkTarget.Post("Alice", "ok"),
            LinkTarget.Author("a"),
            LinkTarget.Author("alice/../x"),
            LinkTarget.Tag("<script>", null),
            LinkTarget.Community("hive-abc", null),
            LinkTarget.Community("alice", null),
        )
        for (target in bad) assertIs<Route.Unsupported>(LinkRouter.route(target), "$target")
    }

    @Test
    fun hiveAndEcencyLinksGoToTheLinkModel() {
        // RN postInteractionHandler isHiveUri: linkProcessor.handleLink (the model asks before it signs)
        assertEquals(Route.AppLink("hive://sign/op/x"), LinkRouter.route(LinkTarget.AppUri("hive://sign/op/x")))
        assertEquals(Route.AppLink("ecency://transfer?to=x"), LinkRouter.route(LinkTarget.AppUri("ecency://transfer?to=x")))
        assertEquals(null, NavEntry.from(Route.AppLink("hive://sign/op/x")), "never a screen by itself")
    }

    /** The login link of the account e-mail in a post or a message goes to the link model, which refuses it there; it is no page to read. */
    @Test
    fun theLoginLinkOfTheAppIsNoPageOfTheBrowser() {
        for (url in listOf("https://ecency.com/auth/app?username=alice&code=abc", "http://www.ecency.com/auth/app/?username=alice&code=abc", "https://ecency.com/auth/app")) {
            assertEquals(Route.AppLink(url), LinkRouter.route(LinkTarget.External(url)))
        }
        // as a body holds it: a named link and a bare address
        val link = "https://ecency.com/auth/app?username=alice&code=abc"
        val targets = BlockBuilder.build(RenderHelper().renderPostBody("[log in]($link)\n\n$link", forApp = true))
            .filterIsInstance<Block.Paragraph>().flatMap { it.inlines }.filterIsInstance<Inline.Link>().map { it.target }
        assertEquals<List<Route>>(List(2) { Route.AppLink(link) }, targets.map(LinkRouter::route))
        // the website's own logins, and anyone else's page, open in the browser
        for (url in listOf(
            "https://ecency.com/auth?username=alice&code=abc",
            "https://ecency.com/auth/app?username=alice&code=abc&state=xyz",
            "https://ecency.com/auth/hs-callback?code=abc",
            "https://ecency.com/signup?referral=alice",
            "https://evil.example/auth/app?username=alice&code=abc",
        )) assertEquals(Route.ExternalBrowser(url), LinkRouter.route(LinkTarget.External(url)))
    }

    @Test
    fun hostileFilterFallsBackToTrending() {
        val route = LinkRouter.route(LinkTarget.Tag("photo", "javascript:x")) as Route.Feed
        assertEquals(RankedSort.TRENDING, (route.source as FeedSource.Ranked).sort)
    }

    @Test
    fun errorMappingCoversEveryKind() {
        assertEquals(ErrorKind.NETWORK, AppError.from(com.ecency.core.api.rpc.AllNodesFailedException("m", emptyList()), "test.where").kind)
        assertEquals(ErrorKind.STORAGE, AppError.from(com.ecency.core.secure.SecureStoreException.KeyInvalidated(), "test.where").kind)
        assertEquals(ErrorKind.INVALID_INPUT, AppError.from(com.ecency.core.api.InvalidInputException("x"), "test.where").kind)
        assertEquals(ErrorKind.UNKNOWN, AppError.from(IllegalStateException("boom"), "test.where").kind)
        val wrapped = AppError(ErrorKind.PAID_OUT, "paid", false)
        assertEquals(wrapped, AppError.from(AppException(wrapped), "test.where"))
    }

    @Test
    fun interimRendererSummaryImageAndFallbacks() {
        val renderer = InterimPostBodyRenderer("https://i.ecency.com")
        val long = Post("alice", "p", body = "word ".repeat(100))
        val summary = renderer.summary(long)
        assertTrue(summary.length <= PostBodyRenderer.SUMMARY_LENGTH, summary)
        assertTrue(summary.endsWith("word"), summary)
        assertEquals("Hello world", renderer.summary(Post("alice", "p", body = "# Hello\n\n**world**")))
        assertNull(renderer.cardImage(Post("alice", "p")))
        // an unterminated tag soup never throws
        renderer.blocks(Post("alice", "p", body = "<div><table><tr><td><img src=x onerror=alert(1)>"))
        assertEquals(PostCard.formatPayout(0.0), "$0.000")
        assertEquals(PostCard.formatPayout(12.3456), "$12.346")
        assertEquals("", PostCard.avatarUrl("Not Valid"))
    }

    @Test
    fun perfMarksOnce() {
        val seen = mutableListOf<String>()
        PerfMarks.listener = { e, _ -> seen += e }
        try {
            PerfMarks.resetOnce()
            PerfMarks.mark(PerfEvent.POST_OPEN_TAP)
            PerfMarks.markOnce(PerfEvent.APP_START)
            assertNull(PerfMarks.markOnce(PerfEvent.APP_START))
            assertEquals(listOf("post_open_tap", "app_start"), seen)
        } finally {
            PerfMarks.listener = null
        }
    }
}
