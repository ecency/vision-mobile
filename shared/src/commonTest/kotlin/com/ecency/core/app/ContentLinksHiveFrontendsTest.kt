package com.ecency.core.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Links to other Hive frontends (peakd, hive.blog, inleo...) open in the app as ecency.com links do (RN
 * deepLinkParser via postUrlParser): a chat message, a QR code or a pasted link to a post on any of them is the
 * same post.
 */
class ContentLinksHiveFrontendsTest {
    private fun screens(url: String) = ContentLinks.entry(url)?.screens

    @Test
    fun aPostOnAnotherHiveFrontendOpensInTheApp() {
        for (url in listOf(
            "https://peakd.com/@alice/my-post", "https://www.peakd.com/@alice/my-post", "https://hive.blog/@alice/my-post",
            "https://hive.blog/hive-123456/@alice/my-post", "https://peakd.com/photography/@alice/my-post?ref=x",
            "https://inleo.io/@alice/my-post", "https://leofinance.io/@alice/my-post#comments", "https://Snapie.io/@alice/my-post",
            "https://dapplr.in/hive-123456/@alice/my-post",
        )) {
            assertEquals(listOf<AppScreen>(AppScreen.Post("alice", "my-post")), screens(url), url)
        }
    }

    @Test
    fun profilesAndTagsOnAnotherHiveFrontendOpenInTheApp() {
        assertEquals(listOf<AppScreen>(AppScreen.Profile("alice")), screens("https://peakd.com/@alice"))
        assertEquals(listOf<AppScreen>(AppScreen.Profile("alice", "wallet")), screens("https://hive.blog/@alice/wallet"))
        // the year recap (#3811): the profile's recap tab, on the year the link names; never a post called "recap"
        assertEquals(listOf<AppScreen>(AppScreen.Profile("alice", "recap/2025")), screens("https://ecency.com/@alice/recap/2025"))
        assertEquals(listOf<AppScreen>(AppScreen.Profile("alice", "recap")), screens("https://ecency.com/@alice/recap"))
        // only Ecency has recap pages: elsewhere "recap" is a post's permlink
        assertEquals(listOf<AppScreen>(AppScreen.Post("alice", "recap")), screens("https://peakd.com/@alice/recap"))
        assertEquals(listOf<AppScreen>(AppScreen.Post("alice", "recap")), screens("https://hive.blog/@alice/recap"))
        // alpha's recap pages too (iOS takes alpha's universal links); alpha's other pages stay with the browser
        assertEquals(listOf<AppScreen>(AppScreen.Profile("alice", "recap/2025")), screens("https://alpha.ecency.com/@alice/recap/2025"))
        assertNull(ContentLinks.entry("https://alpha.ecency.com/@alice/a-post"))
        // tapped in a post body, where the renderer makes it an outside link: the recap tab, not the browser
        assertEquals(
            Route.Screen(AppScreen.Profile("alice", "recap/2026")),
            LinkRouter.route(com.ecency.core.render.blocks.LinkTarget.External("https://ecency.com/@alice/recap/2026")),
        )
        assertEquals(
            Route.ExternalBrowser("https://peakd.com/@alice/recap/2026"),
            LinkRouter.route(com.ecency.core.render.blocks.LinkTarget.External("https://peakd.com/@alice/recap/2026")),
        )
        assertEquals(listOf<AppScreen>(AppScreen.TagResult("photography", "trending")), screens("https://peakd.com/trending/photography"))
        assertEquals(listOf<AppScreen>(AppScreen.Community("hive-123456", "created")), screens("https://hive.blog/created/hive-123456"))
    }

    @Test
    fun otherSitesAndLookalikesStayInTheBrowser() {
        for (url in listOf(
            "https://medium.com/@alice/my-post", "https://peakd.com.evil.example/@alice/my-post", "https://evilpeakd.com/@alice/my-post",
            "http://peakd.com/@alice/my-post", "https://peakd.com/faq", "https://peakd.com/waves/alice/wave-1",
            "https://peakd.com/@alice/Some.Thing", "https://cdn.dapplr.in/file/dapplr-videos/alice/v.mp4",
        )) {
            assertNull(ContentLinks.entry(url), url)
        }
        // only first-party pages fall back to the in-app browser as a handed-over link
        assertNull(ContentLinks.browserFallback("https://peakd.com/@alice/my-post"))
    }
}

class ChatLinkCardOpenTest {
    @Test
    fun aPostCardOpensThePostInTheAppWhateverFrontendTheLinkWasOn() {
        val card = ChatLinkCard("https://peakd.com/hive-1/@alice/my-post", "T", "", null, com.ecency.core.api.model.PostKey("alice", "my-post"))
        assertEquals(listOf<AppScreen>(AppScreen.Post("alice", "my-post")), ContentLinks.entry(card.openUrl)?.screens)
        // a plain page card opens its link
        assertEquals("https://example.com/a", ChatLinkCard("https://example.com/a", "T", "", null).openUrl)
    }
}

/** A link tapped in a chat message or a link card ([ContentLinks.contentEntry]). */
class ContentLinksInContentTest {
    /** A link from another app, a QR code or an announcement, as RN postUrlParser read it. */
    @Test
    fun aReplyNamedInTheFragmentOpensFromOutsideToo() {
        fun opened(url: String) = ContentLinks.entry(url)?.screens
        val reply = listOf<AppScreen>(AppScreen.Post("bob", "re-my-post"))
        assertEquals(reply, opened("https://ecency.com/hive-125125/@alice/my-post#@bob/re-my-post"))
        assertEquals(reply, opened("https://hive.blog/photography/@alice/my-post#@bob/re-my-post?sort=new"))
        assertEquals(reply, opened("https://ecency.com/@alice/my-post#@Bob/Re-My-Post/"))
        for (other in listOf("@bob", "part/one", "@Bad..Name/re", "")) {
            assertEquals(listOf<AppScreen>(AppScreen.Post("alice", "my-post")), opened("https://ecency.com/@alice/my-post#$other"), other)
        }
        assertNull(ContentLinks.entry("https://example.com/@alice/my-post#@bob/re-my-post"))
    }

    @Test
    fun aReplyNamedInTheFragmentOpensTheReply() {
        assertEquals(listOf<AppScreen>(AppScreen.Post("bob", "re-my-post")),
            ContentLinks.contentEntry("https://peakd.com/photography/@alice/my-post#@bob/re-my-post")?.screens)
        assertEquals(listOf<AppScreen>(AppScreen.Post("alice", "my-post")), ContentLinks.contentEntry("https://ecency.com/@alice/my-post#comments")?.screens)
        // the fragment of a site the app does not open is not read
        assertNull(ContentLinks.contentEntry("https://example.com/@alice/my-post#@bob/re-my-post"))
    }

    @Test
    fun aLinkThatWouldChangeTabsLeavesTheConversationOpen() {
        // the Waves composer link switches tabs and clears the stack: the chat would close, its draft lost
        assertNotNull(ContentLinks.entry("https://ecency.com/waves?text=hello")?.tab)
        assertNull(ContentLinks.contentEntry("https://ecency.com/waves?text=hello"))
        // a wave's thread is a screen over the chat
        assertEquals(1, ContentLinks.contentEntry("https://ecency.com/waves/alice/wave-1")?.screens?.size)
    }
}
