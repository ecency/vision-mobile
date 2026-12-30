package com.ecency.app

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.intercept.Interceptor
import coil3.request.ErrorResult
import coil3.request.ImageResult
import com.ecency.app.ui.AppHost
import com.ecency.app.ui.EcencyApp
import com.ecency.app.ui.EcencyTheme
import com.ecency.core.app.FeedTabs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Feed, posts and reading on Android: the post menu, voters, reblogs, customise tabs, downvote mode, quick profile. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FeedxFlowsTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val node = TestNode()
    private val env by lazy { node.env() }
    private val copied = mutableListOf<String>()
    private val shared = mutableListOf<String>()

    private val host = object : AppHost {
        override fun openExternal(url: String) {}
        override fun toast(text: String) {}
        override fun copy(text: String) { copied += text }
        override fun share(text: String) { shared += text }
    }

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
    }

    @After
    fun tearDown() = SingletonImageLoader.reset()

    private fun launch(fontScale: Float = 1f, navigator: com.ecency.app.ui.Navigator = com.ecency.app.ui.Navigator()) = compose.setContent {
        androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(androidx.compose.ui.platform.LocalDensity.current.density, fontScale)) {
            EcencyTheme(dark = false) { EcencyApp(env, host, navigator) }
        }
    }
    private fun exists(tag: String) = compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty()
    private fun waitFor(tag: String) = compose.await("exists(tag)") { exists(tag) }
    /** Spinners never settle while a broadcast runs: drive the main looper and the clock by hand (as SliceFlowsTest). */
    private fun pump(condition: () -> Boolean) {
        compose.mainClock.autoAdvance = false
        try {
            compose.await("the condition (main clock moved by hand)") {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                compose.mainClock.advanceTimeByFrame()
                condition()
            }
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    private fun hasTextNode(text: String) = compose.onAllNodes(androidx.compose.ui.test.hasText(text, substring = true), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun settle() {
        compose.mainClock.advanceTimeBy(2_000)
        compose.waitForIdle()
    }

    private fun openCardMenu() {
        waitFor("card:alice/trending-one")
        compose.onAllNodes(hasTestTag("options") and hasAnyAncestor(hasTestTag("card:alice/trending-one")))[0].performClick()
        waitFor("menu:copy")
        settle()
    }

    /**
     * #3799 (@ecency/sdk 2.11.0, web #2255): a reply by an account on the hiveio blacklist shows the warning in place of
     * its body until tapped; another reply shows in full.
     */
    @Test
    fun aReplyByAFlaggedAccountShowsTheWarningUntilTapped() {
        node.extra = { method, req ->
            when (method) {
                "bridge.get_discussion" ->
                    """{"alice/trending-one":${node.entry("alice", "trending-one", votes = listOf("x"), children = 2)},""" +
                        """"lure/re-lure":${node.entry("lure", "re-lure", parent = "alice" to "trending-one")},""" +
                        """"carol/re-one":${node.entry("carol", "re-one", parent = "alice" to "trending-one")}}"""
                "bridge.get_follow_list" ->
                    if (req["params"]!!.jsonObject["observer"]!!.jsonPrimitive.content == "hiveio") """[{"name":"lure"}]""" else "[]"
                else -> null
            }
        }
        launch()
        waitFor("card:alice/trending-one")
        compose.onNodeWithTag("open:alice/trending-one").performClick()
        waitFor("postTitle")
        fun inRow(row: String, matcher: androidx.compose.ui.test.SemanticsMatcher) =
            compose.onAllNodes(matcher and hasAnyAncestor(hasTestTag(row)), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        val warning = "${com.ecency.core.l10n.L.native.reading.flaggedAccountWarning} ${com.ecency.core.app.MutedReveals.REVEAL}"
        compose.scrollListTo("postList", hasTestTag("comment:lure/re-lure"))
        compose.await("the flagged reply's hint") { inRow("comment:lure/re-lure", hasTestTag("mutedHint")) }
        assertTrue(inRow("comment:lure/re-lure", androidx.compose.ui.test.hasText(warning)))
        assertFalse("the body waits behind the hint", inRow("comment:lure/re-lure", androidx.compose.ui.test.hasText("Body of re-lure", substring = true)))
        compose.scrollListTo("postList", hasTestTag("comment:carol/re-one"))
        assertFalse(inRow("comment:carol/re-one", hasTestTag("mutedHint")))
        assertTrue(inRow("comment:carol/re-one", androidx.compose.ui.test.hasText("Body of re-one", substring = true)))
        compose.scrollListTo("postList", hasTestTag("comment:lure/re-lure"))
        compose.onAllNodes(hasTestTag("mutedHint") and hasAnyAncestor(hasTestTag("comment:lure/re-lure")))[0].performSemanticsAction(SemanticsActions.OnClick)
        compose.await("the revealed body") { inRow("comment:lure/re-lure", androidx.compose.ui.test.hasText("Body of re-lure", substring = true)) }
        assertFalse(inRow("comment:lure/re-lure", hasTestTag("mutedHint")))
    }

    /** A post of a flagged account opened itself (a link, a reply notification) waits behind the warning until tapped. */
    @Test
    fun aPostOfAFlaggedAccountOpenedShowsTheWarningUntilTapped() {
        node.extra = { method, req ->
            when (method) {
                "bridge.get_follow_list" ->
                    if (req["params"]!!.jsonObject["observer"]!!.jsonPrimitive.content == "hiveio") """[{"name":"alice"}]""" else "[]"
                else -> null
            }
        }
        launch()
        waitFor("card:alice/trending-one")
        compose.onNodeWithTag("open:alice/trending-one").performClick()
        waitFor("postTitle")
        val warning = "${com.ecency.core.l10n.L.native.reading.flaggedAccountWarning} ${com.ecency.core.app.MutedReveals.REVEAL}"
        compose.await("the opened post's cover") { exists("postBodyCover") }
        assertTrue(compose.onAllNodes(androidx.compose.ui.test.hasText(warning) and hasAnyAncestor(hasTestTag("postList")), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        assertFalse("the body waits behind the hint", exists("bodyStart"))
        compose.onNodeWithTag("postBodyCover", useUnmergedTree = true).performSemanticsAction(SemanticsActions.OnClick)
        compose.await("the revealed body") { exists("bodyStart") }
        assertFalse(exists("postBodyCover"))
    }

    /** Review (CodeRabbit): a reveal made on another surface (the session's reveals) uncovers a row already shown. */
    @Test
    fun aRevealElsewhereUncoversTheShownReply() {
        node.extra = { method, req ->
            when (method) {
                "bridge.get_discussion" ->
                    """{"alice/trending-one":${node.entry("alice", "trending-one", votes = listOf("x"), children = 2)},""" +
                        """"lure/re-lure":${node.entry("lure", "re-lure", parent = "alice" to "trending-one")},""" +
                        """"carol/re-one":${node.entry("carol", "re-one", parent = "alice" to "trending-one")}}"""
                "bridge.get_follow_list" ->
                    if (req["params"]!!.jsonObject["observer"]!!.jsonPrimitive.content == "hiveio") """[{"name":"lure"}]""" else "[]"
                else -> null
            }
        }
        launch()
        waitFor("card:alice/trending-one")
        compose.onNodeWithTag("open:alice/trending-one").performClick()
        waitFor("postTitle")
        fun inRow(row: String, matcher: androidx.compose.ui.test.SemanticsMatcher) =
            compose.onAllNodes(matcher and hasAnyAncestor(hasTestTag(row)), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        val warning = "${com.ecency.core.l10n.L.native.reading.flaggedAccountWarning} ${com.ecency.core.app.MutedReveals.REVEAL}"
        compose.scrollListTo("postList", hasTestTag("comment:lure/re-lure"))
        compose.await("the flagged reply's hint") { inRow("comment:lure/re-lure", hasTestTag("mutedHint")) }
        assertTrue(inRow("comment:lure/re-lure", androidx.compose.ui.test.hasText(warning)))
        assertFalse("the body waits behind the hint", inRow("comment:lure/re-lure", androidx.compose.ui.test.hasText("Body of re-lure", substring = true)))
        compose.runOnUiThread { env.mutedReveals.reveal(com.ecency.core.api.model.PostKey("lure", "re-lure")) }
        compose.await("the revealed body") { inRow("comment:lure/re-lure", androidx.compose.ui.test.hasText("Body of re-lure", substring = true)) }
        assertFalse(inRow("comment:lure/re-lure", hasTestTag("mutedHint")))
    }

    /** RN commentView: an own reply carries the Edit pencil (Delete only without votes); others' replies neither. */
    @Test
    fun anOwnReplyShowsEditInItsFooterWhichOpensTheEditor() {
        node.extra = { method, _ ->
            if (method != "bridge.get_discussion") null
            else """{"alice/trending-one":${node.entry("alice", "trending-one", votes = listOf("x"), children = 2)},""" +
                """"tester/re-mine":${node.entry("tester", "re-mine", parent = "alice" to "trending-one")},""" +
                """"carol/re-one":${node.entry("carol", "re-one", parent = "alice" to "trending-one")}}"""
        }
        node.signIn()
        launch()
        waitFor("card:alice/trending-one")
        compose.onNodeWithTag("open:alice/trending-one").performClick()
        waitFor("postTitle")
        compose.scrollListTo("postList", hasTestTag("comment:tester/re-mine"))
        fun inRow(row: String, tag: String) = compose.onAllNodes(hasTestTag(tag) and hasAnyAncestor(hasTestTag(row))).fetchSemanticsNodes().isNotEmpty()
        // the reply has a positive payout (net_rshares > 0): hived refuses a delete, so only Edit
        assertTrue(inRow("comment:tester/re-mine", "comment:edit") && !inRow("comment:tester/re-mine", "comment:delete-post"))
        compose.scrollListTo("postList", hasTestTag("comment:carol/re-one"))
        assertFalse(inRow("comment:carol/re-one", "comment:edit"))
        compose.scrollListTo("postList", hasTestTag("comment:tester/re-mine"))
        compose.onAllNodes(hasTestTag("comment:edit") and hasAnyAncestor(hasTestTag("comment:tester/re-mine")))[0].performClick()
        waitFor("editor")
    }

    @Test
    fun theCardMenuCopiesAndSharesTheCanonicalLink() {
        launch()
        openCardMenu()
        // signed out: no account-only items, reblog is offered (it asks to sign in)
        assertTrue(exists("menu:reblog") && exists("menu:report") && !exists("menu:delete-post"))
        compose.onNodeWithTag("menu:copy").performSemanticsAction(SemanticsActions.OnClick)
        compose.await("copied.isNotEmpty()") { copied.isNotEmpty() }
        assertEquals("https://ecency.com/@alice/trending-one", copied.single())
        openCardMenu()
        compose.onNodeWithTag("menu:share").performSemanticsAction(SemanticsActions.OnClick)
        compose.await("shared.isNotEmpty()") { shared.isNotEmpty() }
        assertEquals("Title trending-one https://ecency.com/@alice/trending-one", shared.single())
    }

    @Test
    fun aModeratorMutesAPostWithANote() {
        node.signIn()
        launch()
        openCardMenu()
        waitFor("menu:mute-post")
        compose.onNodeWithTag("menu:mute-post").performSemanticsAction(SemanticsActions.OnClick)
        waitFor("modNotes")
        settle()
        assertFalse("no broadcast before the note", node.broadcasts().isNotEmpty())
        // the set role sheet's layout: title, the post it acts on, the note, the action row, Cancel
        assertTrue(hasTextNode("@alice/trending-one") && exists("modNotesCancel"))
        compose.onNodeWithTag("modNotesConfirm").assertIsNotEnabled()
        compose.onNodeWithTag("modNotesInput").performTextInput("   ")
        compose.onNodeWithTag("modNotesConfirm").assertIsNotEnabled()
        compose.onNodeWithTag("modNotesInput").performTextClearance()
        compose.onNodeWithTag("modNotesInput").performTextInput("  off topic ")
        compose.onNodeWithTag("modNotesConfirm").assertIsEnabled()
        compose.onNodeWithTag("modNotesConfirm").performSemanticsAction(SemanticsActions.OnClick)
        pump { node.broadcasts().isNotEmpty() }
        val tx = node.broadcasts().single()
        // through CommunityOps, the note trimmed as hivemind wants it
        assertTrue(tx, "mutePost" in tx && "hive-100001" in tx && "notes\\\":\\\"off topic\\\"" in tx)
    }

    @Test
    fun aCancelledNoteBroadcastsNothing() {
        node.signIn()
        launch()
        openCardMenu()
        waitFor("menu:mute-post")
        compose.onNodeWithTag("menu:mute-post").performSemanticsAction(SemanticsActions.OnClick)
        waitFor("modNotes")
        settle()
        compose.onNodeWithTag("modNotesInput").performTextInput("off topic")
        compose.onNodeWithTag("modNotesCancel").performSemanticsAction(SemanticsActions.OnClick)
        compose.await("!exists(\"modNotes\")") { !exists("modNotes") }
        settle()
        assertTrue(node.broadcasts().isEmpty())
    }

    /**
     * Reader report (4.0.0, large text): the voters' sort pills shared one row, so "Percent" broke mid-word and
     * "Time", left with no width, stood one letter a line, an empty gap above the voters.
     */
    @Test
    @Config(qualifiers = "w360dp-h740dp")
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun theVotersSortsAreWholeWordsAtLargeText() {
        launch(fontScale = 2f)
        waitFor("card:alice/trending-one")
        compose.onAllNodes(hasTestTag("voters") and hasAnyAncestor(hasTestTag("card:alice/trending-one")))[0].performClick()
        waitFor("votersScreen")
        compose.await("the voters") { exists("voter:x") }
        assertEquals(emptyList<String>(), compose.midWordBreaks(textsIn("votersScreen")))
    }

    @Test
    fun votesOpenTheVotersScreenWithValues() {
        launch()
        waitFor("card:alice/trending-one")
        compose.onAllNodes(hasTestTag("voters") and hasAnyAncestor(hasTestTag("card:alice/trending-one")))[0].performClick()
        waitFor("votersScreen")
        assertFalse("voters are searched by name", compose.mayCorrect("votersSearch"))
        compose.await("exists(\"voter:x\") && exists(\"voter:y\")") { exists("voter:x") && exists("voter:y") }
        // $1.500 shared by rshares 1000 and -200 over the sum 800
        assertTrue(compose.onAllNodes(hasText("$ 1.875")).fetchSemanticsNodes().isNotEmpty())
        assertTrue(compose.onAllNodes(hasText("Voters Info (2)")).fetchSemanticsNodes().isNotEmpty())
    }

    @Test
    fun reblogsListShowsWhoReblogged() {
        launch()
        waitFor("card:alice/trending-one")
        compose.onAllNodes(hasTestTag("reblogs") and hasAnyAncestor(hasTestTag("card:alice/trending-one")))[0].performClick()
        waitFor("reblogsScreen")
        pump { exists("reblogger:carol") }
        assertTrue(compose.onAllNodes(hasText("Reblog Post")).fetchSemanticsNodes().isNotEmpty())
        // RN's RefreshControl: a pull reads the list again
        node.sent.clear()
        compose.onNodeWithTag("reblogsRefresh").performTouchInput { swipeDown() }
        pump { node.sent.any { "get_reblogged_by" in it } }
        assertTrue(exists("reblogger:carol"))
    }

    /** RN postDisplayView's RefreshControl, as on the iPhone. */
    @Test
    fun aPullOnAPostReadsItAndItsCommentsAgain() {
        launch()
        waitFor("card:alice/trending-one")
        compose.onAllNodes(hasTestTag("open:alice/trending-one"), useUnmergedTree = true)[0].performClick()
        waitFor("bodyStart")
        compose.await("the comments") { node.sent.any { "get_discussion" in it } }
        settle()
        node.sent.clear()
        compose.onNodeWithTag("postList").performTouchInput { swipeDown() }
        compose.await("the post and its comments read again") { node.sent.any { "get_post" in it } && node.sent.any { "get_discussion" in it } }
        assertTrue("the post stays on screen", exists("postTitle"))
    }

    /** Tester report: with three-button navigation the Reblog Post / Undo Reblog button sat on the navigation bar. */
    @Test
    @Config(qualifiers = "w360dp-h800dp")
    fun theReblogButtonSitsAboveTheNavigationBar() {
        launch()
        waitFor("card:alice/trending-one")
        compose.onAllNodes(hasTestTag("reblogs") and hasAnyAncestor(hasTestTag("card:alice/trending-one")))[0].performClick()
        waitFor("reblogButton")
        val navBar = 126
        compose.runOnUiThread {
            val root = compose.activity.findViewById<android.view.ViewGroup>(android.R.id.content).getChildAt(0)
            val insets = androidx.core.view.WindowInsetsCompat.Builder()
                .setInsets(androidx.core.view.WindowInsetsCompat.Type.navigationBars(), androidx.core.graphics.Insets.of(0, 0, 0, navBar))
                .setVisible(androidx.core.view.WindowInsetsCompat.Type.navigationBars(), true).build()
            androidx.core.view.ViewCompat.dispatchApplyWindowInsets(root, insets)
        }
        compose.waitForIdle()
        val window = compose.activity.window.decorView.height.toFloat()
        val button = compose.onNodeWithTag("reblogButton", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val margin = 20 * compose.activity.resources.displayMetrics.density
        assertEquals("20 dp above the navigation bar ($button in $window)", window - navBar - margin, button.bottom, 1f)
    }

    @Test
    fun customisingNeedsThreeFilters() {
        node.signIn()
        launch()
        waitFor("customise")
        compose.onNodeWithTag("customise").performClick()
        waitFor("customiseSheet")
        settle()
        // the test environment saved trending, hot, created, friends, communities: drop three
        listOf("friends", "communities", "created").forEach {
            compose.onAllNodes(androidx.compose.ui.test.isToggleable() and hasAnyAncestor(hasTestTag("filter:$it")), useUnmergedTree = true)[0].performSemanticsAction(SemanticsActions.OnClick)
        }
        compose.onAllNodes(androidx.compose.ui.test.isToggleable() and hasAnyAncestor(hasTestTag("filter:hot")), useUnmergedTree = true)[0].performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithTag("applyFilters").performSemanticsAction(SemanticsActions.OnClick)
        compose.await("compose.onAllNodes(hasText(\"Please select 3 filters\")).fetchSemanticsNodes().isNotEmpty()") { compose.onAllNodes(hasText("Please select 3 filters")).fetchSemanticsNodes().isNotEmpty() }
        assertEquals("unchanged", 5, FeedTabs.saved(env.prefs).size)
    }

    @Test
    fun downvoteSwitchesModeBeforeVoting() {
        node.signIn()
        launch()
        waitFor("card:alice/trending-one")
        compose.onAllNodes(hasTestTag("vote"))[0].performClick()
        waitFor("voteSheet")
        settle()
        compose.onNodeWithTag("voteDirDown").performSemanticsAction(SemanticsActions.OnClick)
        settle()
        assertTrue("the toggle only switches mode", node.broadcasts().isEmpty())
        compose.onNodeWithTag("voteSubmit").performSemanticsAction(SemanticsActions.OnClick)
        pump { node.broadcasts().isNotEmpty() }
        assertTrue(node.broadcasts().single(), "\"weight\":-10000" in node.broadcasts().single())
    }

    @Test
    fun aMutedCardSaysTapToRevealUntilTapped() {
        node.secondMuted = true
        launch()
        waitFor("card:bob/trending-two")
        compose.scrollListTo("feed", hasTestTag("card:bob/trending-two"))
        compose.await("exists(\"mutedHint\")") { exists("mutedHint") }
        assertTrue(compose.onAllNodes(hasText("Content muted for community guidelines violation Tap to reveal")).fetchSemanticsNodes().isNotEmpty())
        // only the muted card carries the hint
        assertEquals(1, compose.onAllNodes(hasTestTag("mutedHint")).fetchSemanticsNodes().size)
        compose.onNodeWithTag("mutedHint").performSemanticsAction(SemanticsActions.OnClick)
        compose.await("!exists(\"mutedHint\")") { !exists("mutedHint") }
    }

    @Test
    fun theAuthorOpensTheQuickProfile() {
        launch()
        waitFor("card:alice/trending-one")
        compose.onAllNodes(hasTestTag("author") and hasAnyAncestor(hasTestTag("card:alice/trending-one")))[0].performClick()
        waitFor("quickProfile")
        compose.onNodeWithTag("qpName").assertExists()
        assertTrue(compose.onAllNodes(hasText("@alice")).fetchSemanticsNodes().isNotEmpty())
    }

    /** A cross-post's card is its original's: name, tap and voters go there; its label leads to who shared it. */
    @Test
    fun aCrossPostCardLeadsToTheOriginalAndItsLabelToTheSharer() {
        val original = node.entry("alice", "article", votes = listOf("x", "y"))
        val share = node.entry("bob", "share").replace("\"tags\":[\"test\"]", "\"tags\":[\"cross-post\"],\"original_author\":\"alice\",\"original_permlink\":\"article\"")
        node.extra = { method, _ ->
            when (method) {
                "bridge.get_ranked_posts" -> "[$share]"
                "bridge.get_post" -> original
                else -> null
            }
        }
        launch()
        waitFor("card:bob/share")
        val inCard = hasAnyAncestor(hasTestTag("card:bob/share"))
        assertTrue(hasTextNode("Title article"))
        // read to TalkBack with the row: who shared it, and the original's author
        assertTrue(compose.onAllNodes(androidx.compose.ui.test.hasContentDescription("cross post by bob in Test Community", substring = true) and hasTestTag("card:bob/share")).fetchSemanticsNodes().isNotEmpty())
        node.sent.clear()
        compose.onAllNodes(hasTestTag("open:bob/share"), useUnmergedTree = true)[0].performClick()
        compose.await("the original's page") { node.sent.any { "get_discussion" in it } }
        assertTrue(node.sent.filter { "get_discussion" in it }.all { "\"article\"" in it && "\"share\"" !in it })
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        waitFor("card:bob/share")
        compose.onAllNodes(hasTestTag("crossPost") and inCard, useUnmergedTree = true)[0].performClick()
        waitFor("quickProfile")
        assertTrue(compose.onAllNodes(hasText("@bob")).fetchSemanticsNodes().isNotEmpty())
    }

    // A short window (a phone with the keyboard up, or larger text): a sheet's last control must stay reachable by a
    // real tap (performScrollTo, then performClick).

    private fun lastTagged(prefix: String): String =
        compose.onAllNodes(androidx.compose.ui.test.SemanticsMatcher(prefix) { it.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.TestTag)?.startsWith(prefix) == true })
            .fetchSemanticsNodes().last().config[androidx.compose.ui.semantics.SemanticsProperties.TestTag]

    @Test
    @Config(qualifiers = "w360dp-h400dp")
    fun onAShortWindowThePostMenuScrollsToItsLastItem() {
        node.signIn()
        launch(fontScale = 1.3f)
        openCardMenu()
        val last = lastTagged("menu:")
        compose.awaitScrolledTo(last).performClick()
        compose.await("$last acted: the menu closed") { !exists("postMenu") }
    }

    @Test
    @Config(qualifiers = "w360dp-h400dp")
    fun onAShortWindowTheCrossPostSheetScrollsToPublish() {
        node.signIn()
        launch(fontScale = 1.3f)
        openCardMenu()
        compose.onNodeWithTag("menu:cross-post").performScrollTo().performClick()
        waitFor("crossPostSheet")
        settle()
        compose.onNodeWithTag("pickCommunity").performClick()
        val community = compose.onAllNodes(androidx.compose.ui.test.SemanticsMatcher("a community") { it.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.TestTag)?.startsWith("community:") == true })
        compose.await("the subscriptions loaded") { community.fetchSemanticsNodes().isNotEmpty() }
        community[0].performClick()
        compose.awaitScrolledTo("crossPostMessage").performTextInput("Worth a read")
        compose.awaitScrolledTo("publish").performClick()
        pump { node.broadcasts().isNotEmpty() }
        assertTrue(node.broadcasts().single(), "Worth a read" in node.broadcasts().single())
    }

    @Test
    @Config(qualifiers = "w360dp-h400dp")
    fun onAShortWindowTheQuickProfileScrollsToTheFullProfile() {
        val navigator = com.ecency.app.ui.Navigator()
        node.signIn()
        launch(fontScale = 1.3f, navigator = navigator)
        waitFor("card:alice/trending-one")
        compose.onAllNodes(hasTestTag("author") and hasAnyAncestor(hasTestTag("card:alice/trending-one")))[0].performClick()
        waitFor("quickProfile")
        settle()
        compose.onNodeWithTag("qpFull").performScrollTo().assertIsDisplayed().performClick()
        compose.await("the profile") { navigator.state.top == com.ecency.core.app.AppScreen.Profile("alice") }
    }

    @Test
    @Config(qualifiers = "w360dp-h400dp")
    fun onAShortWindowTheCustomiseSheetScrollsToApply() {
        node.signIn()
        launch(fontScale = 1.3f)
        waitFor("customise")
        compose.onNodeWithTag("customise").performClick()
        waitFor("customiseSheet")
        settle()
        compose.onNodeWithTag("applyFilters").performScrollTo().assertIsDisplayed().performClick()
        compose.await("applied") { !exists("customiseSheet") || compose.onAllNodes(androidx.compose.ui.test.hasText("Please select 3 filters")).fetchSemanticsNodes().isNotEmpty() }
    }
}
