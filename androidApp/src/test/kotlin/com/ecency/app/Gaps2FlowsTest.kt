package com.ecency.app

import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.performSemanticsAction
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.intercept.Interceptor
import coil3.request.ErrorResult
import coil3.request.ImageResult
import com.ecency.app.ui.AppHost
import com.ecency.app.ui.EcencyApp
import com.ecency.app.ui.EcencyTheme
import com.ecency.app.ui.FeedxUi
import com.ecency.app.ui.LocalFeedx
import com.ecency.app.ui.ScrollTopPopup
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.ecency.core.api.rpc.HttpResult
import com.ecency.core.app.UiCopy
import com.ecency.core.secure.AuthType
import com.ecency.core.secure.KeyVault
import com.ecency.core.secure.VaultAccount
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Collections

/** The parity gaps of wave gaps2 on Android, against fakes only (nothing paid or broadcast leaves the test). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class Gaps2FlowsTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val node = TestNode()
    private val env by lazy { node.env() }
    private val opened = mutableListOf<String>()
    private val copied = mutableListOf<String>()
    private val shared = mutableListOf<String>()
    private val host = object : AppHost {
        override fun openExternal(url: String) { opened += url }
        override fun toast(text: String) {}
        override fun copy(text: String) { copied += text }
        override fun share(text: String) { shared += text }
        override fun saveImage(url: String, done: (String?) -> Unit) {
            saved += url
            done(null)
        }
    }
    private val saved = mutableListOf<String>()

    /** Paid assist requests, as sent. */
    private val assists: MutableList<JsonObject> = Collections.synchronizedList(mutableListOf())

    @Before
    fun setUp() {
        SingletonImageLoader.setUnsafe { ctx ->
            ImageLoader.Builder(ctx).components {
                add(object : Interceptor {
                    override suspend fun intercept(chain: Interceptor.Chain): ImageResult =
                        ErrorResult(null, chain.request, IllegalStateException("no network in tests"))
                })
            }.build()
        }
        node.auth.rest = { r ->
            when (r.url.substringAfter("/private-api/", "")) {
                "points" -> HttpResult(200, """{"points":"100.000","unclaimed_points":"0"}""")
                "ai-assist-price" -> HttpResult(200, """[{"action":"summarize","cost":3,"free_remaining":0}]""")
                "ai-assist" -> {
                    assists += Json.parseToJsonElement(r.body ?: "{}").jsonObject
                    HttpResult(200, """{"action":"summarize","output":"A short summary of the post.","cost":3}""")
                }
                else -> null
            }
        }
    }

    @After
    fun tearDown() = SingletonImageLoader.reset()

    private fun signIn() {
        val vault = KeyVault(node.store)
        vault.save(VaultAccount("tester", AuthType.POSTING_KEY, postingKey = node.key.toWif(), accessToken = "token-tester"))
        vault.setCurrentUsername("tester")
    }

    private fun launch(fontScale: Float = 1f) = compose.setContent {
        val d = androidx.compose.ui.platform.LocalDensity.current
        androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(d.density, fontScale)) {
            EcencyTheme(dark = false) { EcencyApp(env, host) }
        }
    }
    private fun exists(tag: String) = compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty()
    private fun waitFor(tag: String) = compose.await("exists($tag)") { exists(tag) }
    private fun click(tag: String) {
        waitFor(tag)
        compose.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
    }

    private fun openPost(fontScale: Float = 1f) {
        launch(fontScale)
        waitFor("open:alice/trending-one")
        compose.onNodeWithTag("open:alice/trending-one").performClick()
        waitFor("postActions")
    }

    private val longText = " " + (1..70).joinToString(" ") { "word$it" }

    @Test
    fun theRecapIsOfferedToASignedInReaderWithItsCostAndShowsTheSummary() {
        node.postBodyExtra = longText
        signIn()
        openPost()
        waitFor("readingBar")
        waitFor("recapCost")
        compose.onNodeWithTag("recapCost").assertTextEquals("3 POINTS")
        assertTrue("nothing paid before the tap", assists.isEmpty())
        click("recap")
        waitFor("recapText")
        compose.onNodeWithTag("recapText").assertTextEquals("A short summary of the post.")
        assertEquals("summarize", assists.single()["action"]!!.jsonPrimitive.content)
        assertTrue(exists("recapTryAgain"))
    }

    @Test
    fun aGuestSeesWordsAndReadingTimeButNoRecap() {
        node.postBodyExtra = longText
        openPost()
        waitFor("readingBar")
        compose.waitForIdle()
        assertTrue(!exists("recap"))
        assertTrue(compose.onAllNodes(androidx.compose.ui.test.hasText(UiCopy.WORDS)).fetchSemanticsNodes().isNotEmpty())
    }

    @Test
    fun withShowImagesOffCardImagesWaitForATapOneByOne() {
        node.metadataImage = "https://images.ecency.com/DQm/{permlink}.png"
        env.notifications.setShowImages(false)
        launch()
        waitFor("hiddenImage:alice/trending-one")
        click("hiddenImage:alice/trending-one")
        compose.await("the image replaced its placeholder") { !exists("hiddenImage:alice/trending-one") }
    }

    private val threeImages = ""","image":["https://images.ecency.com/DQm/a.png","https://images.ecency.com/DQm/b.png","https://images.ecency.com/DQm/c.png"]"""

    /** Inside the card's merged node (one TalkBack stop): its parts are found in the unmerged tree. */
    private fun inCard(tag: String) = compose.onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    /** #3787: a card whose json_metadata.image lists several images swipes them sideways; a tap still opens the post. */
    @Test
    fun aCardWithSeveralImagesSwipesThemSidewaysAndATapOpensThePost() {
        node.metadataExtra = threeImages
        launch()
        compose.await("the carousel") { inCard("carousel:alice/trending-one") }
        val carousel = compose.onNodeWithTag("carousel:alice/trending-one", useUnmergedTree = true)
        assertTrue("the first image shows", inCard("carouselPage:0"))
        carousel.performTouchInput { swipeLeft() }
        compose.await("the second image after a swipe") { inCard("carouselPage:1") }
        carousel.performClick()
        waitFor("postActions")
    }

    /** #3787: one image stays the card image it was, no carousel. */
    @Test
    fun aCardWithOneImageHasNoCarousel() {
        node.metadataImage = "https://images.ecency.com/DQm/{permlink}.png"
        launch()
        waitFor("card:alice/trending-one")
        compose.waitForIdle()
        assertTrue(!inCard("carousel:alice/trending-one"))
    }

    /** #3787: with Show Images off a carousel is one placeholder; its tap reveals the whole carousel. */
    @Test
    fun withShowImagesOffACarouselIsOnePlaceholder() {
        node.metadataExtra = threeImages
        env.notifications.setShowImages(false)
        launch()
        waitFor("hiddenImage:alice/trending-one")
        assertTrue(!inCard("carousel:alice/trending-one"))
        click("hiddenImage:alice/trending-one")
        compose.await("the carousel") { inCard("carousel:alice/trending-one") }
    }

    /**
     * Review (#3787): whether a carousel is held back is asked of every current image, so a refresh that adds one
     * brings the placeholder back; and the card's TalkBack summary counts the images once they show.
     */
    @Test
    fun aRevealedCarouselAsksAgainWhenItsImagesChangeAndItsSummaryFollowsTheReveal() {
        node.metadataExtra = threeImages
        env.notifications.setShowImages(false)
        launch()
        waitFor("hiddenImage:alice/trending-one")
        val count = com.ecency.core.l10n.L.native.feed.carouselImages(count = 3)
        assertTrue(summary("card:alice/trending-one"), !summary("card:alice/trending-one").contains(count))
        click("hiddenImage:alice/trending-one")
        compose.await("the carousel") { inCard("carousel:alice/trending-one") }
        compose.await("the summary counts the images") { summary("card:alice/trending-one").contains(count) }
        // the author adds an image, the first one unchanged
        node.metadataExtra = threeImages.replace("c.png\"]", "c.png\",\"https://images.ecency.com/DQm/d.png\"]")
        compose.onNodeWithTag("feed").performTouchInput { swipeDown() }
        waitFor("hiddenImage:alice/trending-one")
    }

    private fun summary(tag: String) = compose.onNodeWithTag(tag).fetchSemanticsNode().config
        .getOrElseNullable(androidx.compose.ui.semantics.SemanticsProperties.ContentDescription) { null }?.joinToString().orEmpty()

    /** #3787: a 3Speak video linked as a bare player address, with no thumbnail in the post, shows 3Speak's. */
    @Test
    fun aBare3SpeakVideoShowsTheThumbnail3SpeakGives() {
        val asked = java.util.Collections.synchronizedList(mutableListOf<String>())
        env.waves.api = com.ecency.core.api.waves.WavesApi(com.ecency.core.auth.AuthHttp { request ->
            asked += request.url
            if (request.url.startsWith("https://play.3speak.tv/api/watch")) {
                com.ecency.core.api.rpc.HttpResult(200, """{"thumbnail":"https://cdn.example/alice-abcd1234.jpg"}""")
            } else {
                com.ecency.core.api.rpc.HttpResult(404, "")
            }
        })
        val ui = FeedxUi(env, host, push = {}, reply = { _, _ -> }, login = {})
        val video = com.ecency.core.render.blocks.Block.Video("https://play.3speak.tv/watch?v=alice/abcd1234", null)
        compose.setContent {
            EcencyTheme(dark = false) {
                androidx.compose.runtime.CompositionLocalProvider(LocalFeedx provides ui) {
                    com.ecency.app.render.PostBody(listOf(video), 360.dp, com.ecency.app.render.PostActions())
                }
            }
        }
        compose.await("3Speak's thumbnail") { compose.onAllNodes(hasTestTag("videoThumbnail"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(listOf("https://play.3speak.tv/api/watch?v=alice%2Fabcd1234&info=true"), asked.toList())
    }

    @Test
    fun withShowImagesOnCardsShowTheirImages() {
        node.metadataImage = "https://images.ecency.com/DQm/{permlink}.png"
        launch()
        waitFor("card:alice/trending-one")
        compose.waitForIdle()
        assertTrue(!exists("hiddenImage:alice/trending-one"))
    }

    @Test
    fun theScrollTopPopupShowsWhenScrollingUpFarDownAndTakesTheListToTheTop() {
        val state = androidx.compose.foundation.lazy.LazyListState()
        compose.setContent {
            EcencyTheme(dark = false) {
                androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.fillMaxSize()) {
                    androidx.compose.foundation.lazy.LazyColumn(state = state, modifier = androidx.compose.ui.Modifier.fillMaxSize().testTag("list")) {
                        items(300) { i -> androidx.compose.foundation.layout.Spacer(androidx.compose.ui.Modifier.height(100.dp).testTag("row$i")) }
                    }
                    ScrollTopPopup(state)
                }
            }
        }
        compose.onNodeWithTag("list").performScrollToIndex(120)
        compose.waitForIdle()
        assertTrue("scrolling down never shows it", !exists("scrollTop"))
        compose.onNodeWithTag("list").performScrollToIndex(110)
        waitFor("scrollTop")
        click("scrollTop")
        compose.await("back at the top") { state.firstVisibleItemIndex == 0 }
        assertTrue(!exists("scrollTop"))
    }

    private fun newsletterBackend() {
        val base = node.auth.rest
        node.auth.rest = { r ->
            when {
                "/api/newsletter/subscriptions" in r.url -> HttpResult(200, """{"subscriptions":[]}""")
                "/api/newsletter/sender" in r.url -> HttpResult(200, """{"subscribers":{"weekly":2,"monthly":1}}""")
                else -> base?.invoke(r)
            }
        }
    }

    @Test
    fun theEndOfAPostOffersTheAuthorsDigestAndTheSubscribeOpensTheSheet() {
        signIn()
        newsletterBackend()
        openPost()
        compose.scrollListTo("postList", hasTestTag("digestPrompt"))
        waitFor("digestPrompt")
        click("digestPromptSubscribe")
        waitFor("digestSheet")
        assertEquals("creator", env.digest.current.type)
        assertEquals("alice", env.digest.current.target)
    }

    @Test
    fun theDigestPromptDismissalSticks() {
        signIn()
        newsletterBackend()
        openPost()
        compose.scrollListTo("postList", hasTestTag("digestPrompt"))
        click("digestPromptDismiss")
        compose.await("the card is gone") { !exists("digestPrompt") }
        assertTrue(env.prefs.getString(com.ecency.core.app.DigestTarget.dismissKey("tester", com.ecency.core.app.DigestTarget("creator", "alice"))) != null)
    }

    @Test
    fun tappingAPayoutShowsItsBreakdownWithoutSigningIn() {
        launch()
        waitFor("card:alice/trending-one")
        compose.onAllNodes(hasTestTag("payout") and androidx.compose.ui.test.hasAnyAncestor(hasTestTag("card:alice/trending-one")))[0]
            .performSemanticsAction(SemanticsActions.OnClick)
        waitFor("payoutPopover")
        assertTrue(exists("payoutRow:${com.ecency.core.app.PayoutCopy.POTENTIAL}"))
        assertTrue(exists("payoutRow:${com.ecency.core.app.PayoutCopy.PAYOUT_DATE}"))
        // the breakdown joins once the feed price is read (half HBD, half HP at $0.25)
        waitFor("payoutRow:${com.ecency.core.app.PayoutCopy.BREAKDOWN}")
        assertTrue("no login asked", !exists("login"))
    }

    @Test
    fun thePostShowsItsViewCountAndTheStatsModalLeadsToPromote() {
        val base = node.auth.rest
        node.auth.rest = { r ->
            if (r.url.endsWith("/api/stats")) {
                HttpResult(200, """{"results":[{"metrics":[120,1534,1800,95],"dimensions":["Mobile"]}],"query":{"metrics":["visitors","visits","pageviews","visit_duration"]}}""")
            } else base?.invoke(r)
        }
        signIn()
        val navigator = com.ecency.app.ui.Navigator(com.ecency.core.app.NavState().push(com.ecency.core.app.AppScreen.Post("alice", "trending-one")))
        compose.setContent { EcencyTheme(dark = false) { EcencyApp(env, host, navigator) } }
        waitFor("postViews")
        compose.await("the count") { compose.onAllNodes(androidx.compose.ui.test.hasText("1.5K")).fetchSemanticsNodes().isNotEmpty() }
        click("postViews")
        waitFor("postStats")
        waitFor("device:Mobile")
        compose.onNodeWithTag("statsPromote").performSemanticsAction(SemanticsActions.OnClick)
        compose.await("the promote screen") { navigator.state.top == com.ecency.core.app.AppScreen.Redeem("promote", "alice/trending-one") }
    }

    @Test
    fun ecencyAndAiBadgesShowOnCardsAndThePostFooter() {
        node.metadataExtra = ""","app":"ecency/4.0.0-mobile","ai_tools":{"writing_edit":true}"""
        launch()
        waitFor("card:alice/trending-one")
        // the card is one TalkBack node: the badges sit in its unmerged tree and its summary names them
        assertTrue(compose.onAllNodes(hasTestTag("ecencySource") and androidx.compose.ui.test.hasAnyAncestor(hasTestTag("card:alice/trending-one")), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        assertTrue(compose.onAllNodes(hasTestTag("aiDisclosed") and androidx.compose.ui.test.hasAnyAncestor(hasTestTag("card:alice/trending-one")), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        val summary = compose.onNodeWithTag("card:alice/trending-one").fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.ContentDescription].first()
        assertTrue(summary, summary.contains(com.ecency.core.app.PostBadges.SOURCE_ECENCY) && summary.contains(com.ecency.core.app.PostBadges.AI_DISCLOSED))
        compose.onNodeWithTag("open:alice/trending-one").performClick()
        waitFor("postActions")
        compose.scrollListTo("postList", hasTestTag("postedBy"))
        assertTrue(exists("postedByEcency"))
        assertTrue(compose.onAllNodes(androidx.compose.ui.test.hasText("Posted by alice via Ecency", substring = true)).fetchSemanticsNodes().isNotEmpty())
    }

    @Test
    fun thePostFooterShowsItsTagsAndATapOpensTheTagOrTheCommunity() {
        node.metadataTags = """["photography","hive-200002"]"""
        node.extra = { method, req ->
            val name = req["params"]?.jsonObject?.get("name")?.jsonPrimitive?.content
            if (method == "bridge.get_community" && name == "hive-200002") """{"id":2,"name":"hive-200002","title":"Photo Hub"}""" else null
        }
        val navigator = com.ecency.app.ui.Navigator(com.ecency.core.app.NavState().push(com.ecency.core.app.AppScreen.Post("alice", "trending-one")))
        compose.setContent { EcencyTheme(dark = false) { EcencyApp(env, host, navigator) } }
        waitFor("postActions")
        compose.scrollListTo("postList", hasTestTag("postTags"))
        // above the "Posted by" line, the category first and pinned, a community by its title
        compose.scrollListTo("postList", hasTestTag("postedBy"))
        val row = compose.onNodeWithTag("postTags").fetchSemanticsNode().boundsInRoot
        val postedBy = compose.onNodeWithTag("postedBy").fetchSemanticsNode().boundsInRoot
        assertTrue("tags $row above posted by $postedBy", row.bottom <= postedBy.top + 0.5f)
        compose.await("the fetched title") { exists("postTag:hive-200002") && compose.onNodeWithTag("postTag:hive-200002").fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.ContentDescription].first() == "Photo Hub, community" }
        val pills = compose.onAllNodes(androidx.compose.ui.test.SemanticsMatcher("a tag pill") { n -> n.config.getOrElseNullable(androidx.compose.ui.semantics.SemanticsProperties.TestTag) { null }?.startsWith("postTag:") == true }).fetchSemanticsNodes()
        assertEquals(listOf("postTag:hive-100001", "postTag:photography", "postTag:hive-200002"), pills.map { it.config[androidx.compose.ui.semantics.SemanticsProperties.TestTag] })
        assertEquals(listOf("Test Community, community", "photography, tag", "Photo Hub, community"), pills.map { it.config[androidx.compose.ui.semantics.SemanticsProperties.ContentDescription].first() })
        assertTrue(pills.all { it.config[androidx.compose.ui.semantics.SemanticsProperties.Role] == androidx.compose.ui.semantics.Role.Button })
        assertTrue("48 dp touch targets", pills.all { it.size.height >= with(compose.density) { 48.dp.roundToPx() } })
        assertTrue(compose.onAllNodes(androidx.compose.ui.test.hasText("Test Community"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        assertTrue(compose.onAllNodes(androidx.compose.ui.test.hasText("photography"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        compose.onNodeWithTag("postTag:photography").performSemanticsAction(SemanticsActions.OnClick)
        compose.await("the tag's results") { navigator.state.top == com.ecency.core.app.AppScreen.TagResult("photography") }
        compose.runOnIdle { navigator.pop() }
        compose.scrollListTo("postList", hasTestTag("postTags"))
        compose.onNodeWithTag("postTag:hive-100001").performSemanticsAction(SemanticsActions.OnClick)
        compose.await("the community") { navigator.state.top == com.ecency.core.app.AppScreen.Community("hive-100001") }
    }

    @Test
    fun theSourceBadgeIsTheLabelledLogoMarkWithNoText() {
        compose.setContent { EcencyTheme(dark = true) { com.ecency.app.ui.EcencySourceBadge() } }
        val badge = compose.onNodeWithTag("ecencySource").fetchSemanticsNode()
        assertEquals(listOf(com.ecency.core.app.PostBadges.SOURCE_ECENCY), badge.config[androidx.compose.ui.semantics.SemanticsProperties.ContentDescription])
        assertEquals(androidx.compose.ui.semantics.Role.Image, badge.config[androidx.compose.ui.semantics.SemanticsProperties.Role])
        assertTrue("no visible text", compose.onAllNodes(androidx.compose.ui.test.hasText("ecency", substring = true, ignoreCase = true)).fetchSemanticsNodes().isEmpty())
        compose.onNodeWithTag("ecencySource").assertWidthIsEqualTo(12.dp)
    }

    @Test
    fun theImageViewerSharesCopiesAndSavesTheShownImage() {
        node.postBodyExtra = """\n\n![one](https://example.com/one.png)\n\n![two](https://example.com/two.png)"""
        openPost()
        val first = hasTestTag("image") and androidx.compose.ui.test.hasContentDescription("one")
        compose.scrollListTo("postList", first)
        compose.onNode(first).performClick()
        waitFor("gallery")
        compose.onNodeWithTag("galleryPosition", useUnmergedTree = true).assertTextEquals("Preview (1/2)")
        click("galleryCopy")
        click("galleryShare")
        click("gallerySave")
        waitFor("galleryAlert")
        compose.onNodeWithTag("galleryAlert", useUnmergedTree = true).assertTextEquals(UiCopy.IMAGE_SAVED)
        val url = copied.single()
        assertTrue(url, url.startsWith("https://"))
        assertEquals(listOf(url), shared)
        assertEquals(listOf(url), saved)
    }

    @Test
    fun savedImagesGetRnsExtension() {
        assertEquals("jpg", ImageSaver.extension("image/jpeg", "https://x/a"))
        assertEquals("svg", ImageSaver.extension("image/svg+xml; charset=utf-8", "https://x/a"))
        assertEquals("webp", ImageSaver.extension("image/webp", "https://x/a.png"))
        assertEquals("gif", ImageSaver.extension("application/octet-stream", "https://x/p/a.GIF?x=1"))
        assertEquals("jpg", ImageSaver.extension(null, "https://x/noext"))
        assertEquals("Pictures/Ecency".substringAfter('/'), ImageSaver.ALBUM)
    }

    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE) // real pixels for the fill
    fun theLinkSheetCopiesOrOpensTheBrowserAndHidesExploreUntilItIsBuilt() {
        val url = "https://example.org/page"
        var copies = 0
        var systems = 0
        var dismissed = 0
        compose.setContent {
            EcencyTheme(dark = false) {
                com.ecency.app.ui.LinkActionSheet(url, onCopy = { copies++ }, onExplore = {}, onSystem = { systems++ }, onDismiss = { dismissed++ })
            }
        }
        waitFor("linkSheet")
        assertEquals(com.ecency.core.app.LinkSheet.exploreScreen(url) != null, exists("linkExplore"))
        // #3778: the options are the dialog's choices, pills at least 48 dp tall filled with the app's blue
        for (tag in listOf("linkCopy", "linkSystem")) {
            val node = compose.onNodeWithTag(tag)
            val height = with(compose.density) { node.fetchSemanticsNode().size.height.toDp().value }
            assertTrue("$tag is $height dp tall", height >= 48f - 0.5f)
            val image = node.captureToImage().asAndroidBitmap()
            assertEquals("$tag is a filled pill", Integer.toHexString(com.ecency.app.ui.EcencyColors.Light.blue.toArgb()), Integer.toHexString(image.getPixel(image.width / 2, image.height / 6)))
        }
        click("linkCopy")
        assertEquals(1, copies)
        click("linkSystem")
        assertEquals(1, systems)
        assertEquals(2, dismissed)
    }

    @Test
    fun repliesUnderATopLevelCommentStartCollapsedAndTheChevronOpensThem() {
        node.extra = { method, _ ->
            if (method == "bridge.get_discussion") {
                """{"alice/trending-one":${node.entry("alice", "trending-one", children = 2)},""" +
                    """"carol/re-one":${node.entry("carol", "re-one", parent = "alice" to "trending-one", children = 1).replace("\"replies\":[]", "\"replies\":[\"dave/re-two\"]")},""" +
                    """"dave/re-two":${node.entry("dave", "re-two", parent = "carol" to "re-one").replace("\"depth\":1", "\"depth\":2")}}"""
            } else null
        }
        openPost()
        compose.scrollListTo("postList", hasTestTag("comment:carol/re-one"))
        waitFor("threadToggle")
        assertTrue("collapsed by default", !exists("comment:dave/re-two"))
        click("threadToggle")
        compose.scrollListTo("postList", hasTestTag("comment:dave/re-two"))
        assertTrue(exists("comment:dave/re-two"))
        click("threadToggle")
        compose.await("collapsed again") { !exists("comment:dave/re-two") }
    }

    /** A comment is one row of the list, drawn in one go; its own page draws it as it is scrolled. */
    @Test
    fun aVeryLongCommentShowsItsStartAndMoreOpensItsPage() {
        node.commentBodyExtra = (1..700).joinToString("") { "\\n\\nLine $it" }
        openPost()
        compose.scrollListTo("postList", hasTestTag("comment:carol/re-one"))
        waitFor("body-more")
        assertEquals("the rest", 0, compose.onAllNodes(androidx.compose.ui.test.hasText("Line 700")).fetchSemanticsNodes().size)
        fun reads() = node.sent.count { "get_discussion" in it && "carol" in it }
        assertEquals(0, reads())
        click("body-more")
        compose.await("the comment's own page") { reads() == 1 }
    }

    private fun threadOfTwo() {
        node.extra = { method, _ ->
            if (method == "bridge.get_discussion") {
                """{"alice/trending-one":${node.entry("alice", "trending-one", children = 2)},""" +
                    """"carol/re-one":${node.entry("carol", "re-one", parent = "alice" to "trending-one", children = 1).replace("\"replies\":[]", "\"replies\":[\"dave/re-two\"]")},""" +
                    """"dave/re-two":${node.entry("dave", "re-two", parent = "carol" to "re-one").replace("\"depth\":1", "\"depth\":2")}}"""
            } else null
        }
    }

    private fun inComment(tag: String) = hasTestTag(tag) and androidx.compose.ui.test.hasAnyAncestor(hasTestTag("comment:carol/re-one"))

    private fun commentBounds(tag: String) = compose.onNode(inComment(tag), useUnmergedTree = true).fetchSemanticsNode().boundsInRoot

    /** The comment's reply button (its comments icon and count) and the thread toggle share one line. */
    private fun assertReplyAndToggleOnOneLine() {
        val reply = commentBounds("reply")
        val toggle = commentBounds("threadToggle")
        assertTrue("toggle $toggle on the reply's line $reply", toggle.top < reply.bottom && toggle.bottom > reply.top)
    }

    @Test
    fun aCommentsIconWithItsCountIsTheReplyButtonAndTheToggleStaysOnItsLine() {
        signIn()
        threadOfTwo()
        openPost()
        compose.scrollListTo("postList", hasTestTag("comment:carol/re-one"))
        waitFor("threadToggle")
        val comment = compose.onNode(androidx.compose.ui.test.hasText("Reply") and androidx.compose.ui.test.hasAnyAncestor(hasTestTag("comment:carol/re-one")), useUnmergedTree = true)
        comment.assertDoesNotExist()
        val reply = compose.onNode(inComment("reply"), useUnmergedTree = true).fetchSemanticsNode().config
        assertEquals(androidx.compose.ui.semantics.Role.Button, reply[androidx.compose.ui.semantics.SemanticsProperties.Role])
        assertEquals(listOf(com.ecency.core.l10n.L.post.a11yReplyHint), reply[androidx.compose.ui.semantics.SemanticsProperties.ContentDescription])
        assertEquals(com.ecency.core.l10n.L.post.a11yComments(count = 1), reply[androidx.compose.ui.semantics.SemanticsProperties.StateDescription])
        assertReplyAndToggleOnOneLine()
        // TalkBack reads the merged header, so the reply count is in its summary
        val header = compose.onNode(hasTestTag("commentHeader") and androidx.compose.ui.test.hasAnyAncestor(hasTestTag("comment:carol/re-one"))).fetchSemanticsNode()
        val summary = header.config[androidx.compose.ui.semantics.SemanticsProperties.ContentDescription].joinToString()
        assertTrue(summary, com.ecency.core.l10n.L.post.a11yComments(count = 1) in summary)
        // the caret still opens and closes the replies
        click("threadToggle")
        compose.scrollListTo("postList", hasTestTag("comment:dave/re-two"))
        assertTrue(exists("comment:dave/re-two"))
        compose.scrollListTo("postList", hasTestTag("comment:carol/re-one"))
        // the icon opens the reply input for this comment
        compose.onNode(inComment("reply"), useUnmergedTree = true).performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
        waitFor("replySheet")
    }

    @Test
    @Config(qualifiers = "w360dp-h740dp")
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun onANarrowPhoneTheCommentRowFitsOneLineAtDefaultText() {
        signIn()
        threadOfTwo()
        openPost()
        compose.scrollListTo("postList", hasTestTag("comment:carol/re-one"))
        waitFor("threadToggle")
        assertReplyAndToggleOnOneLine()
        // at least 8 dp between the reply, tip and toggle targets
        val gap = 8 * compose.activity.resources.displayMetrics.density - 0.5f
        val reply = commentBounds("reply")
        val tip = commentBounds("tip")
        val toggle = commentBounds("threadToggle")
        assertTrue("reply $reply to tip $tip", tip.left - reply.right >= gap)
        assertTrue("tip $tip to toggle $toggle", toggle.left - tip.right >= gap)
        compose.assertNothingClipped("comment row")
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp")
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun atFontScale2OnANarrowPhoneTheCommentRowWrapsWithoutClipping() {
        signIn()
        threadOfTwo()
        openPost(fontScale = 2f)
        compose.scrollListTo("postList", hasTestTag("comment:carol/re-one"))
        waitFor("threadToggle")
        val width = compose.activity.resources.displayMetrics.widthPixels.toFloat()
        for (tag in listOf("reply", "threadToggle", "vote")) {
            val box = commentBounds(tag)
            assertTrue("$tag ($box) on screen", box.left >= -1f && box.right <= width + 1f && box.width > 0f)
        }
        compose.assertNothingClipped("comment row")
    }

    // A short window (a phone with the keyboard up, or larger text): a sheet's last control must stay reachable by a
    // real tap (performScrollTo, then performClick).

    @Test
    @Config(qualifiers = "w360dp-h400dp")
    fun onAShortWindowTheDigestSheetScrollsToCancel() {
        signIn()
        newsletterBackend()
        openPost(fontScale = 1.3f)
        compose.scrollListTo("postList", hasTestTag("digestPrompt"))
        click("digestPromptSubscribe")
        waitFor("digestCadence:weekly")
        compose.awaitScrolledTo("digestCancel").performClick()
        compose.await("the sheet closed") { !exists("digestSheet") }
    }

    @Test
    @Config(qualifiers = "w360dp-h400dp")
    fun onAShortWindowThePostStatsScrollToPromote() {
        val base = node.auth.rest
        node.auth.rest = { r ->
            if (r.url.endsWith("/api/stats")) {
                HttpResult(200, """{"results":[{"metrics":[120,1534,1800,95],"dimensions":["Mobile"]},{"metrics":[60,700,900,95],"dimensions":["Desktop"]},{"metrics":[10,90,100,95],"dimensions":["Tablet"]}],"query":{"metrics":["visitors","visits","pageviews","visit_duration"]}}""")
            } else base?.invoke(r)
        }
        signIn()
        val navigator = com.ecency.app.ui.Navigator(com.ecency.core.app.NavState().push(com.ecency.core.app.AppScreen.Post("alice", "trending-one")))
        compose.setContent {
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(androidx.compose.ui.platform.LocalDensity.current.density, 1.3f)) {
                EcencyTheme(dark = false) { EcencyApp(env, host, navigator) }
            }
        }
        waitFor("postViews")
        click("postViews")
        waitFor("device:Tablet")
        compose.awaitScrolledTo("statsPromote").performClick()
        compose.await("the promote screen") { navigator.state.top == com.ecency.core.app.AppScreen.Redeem("promote", "alice/trending-one") }
    }
}
