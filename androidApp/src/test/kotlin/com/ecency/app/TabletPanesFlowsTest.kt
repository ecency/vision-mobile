package com.ecency.app

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.intercept.Interceptor
import coil3.request.ErrorResult
import coil3.request.ImageResult
import com.ecency.app.ui.AppHost
import com.ecency.app.ui.EcencyApp
import com.ecency.app.ui.Navigator
import com.ecency.core.app.AppScreen
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import kotlinx.coroutines.launch
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Issue #3772: on a wide window (a tablet held sideways) the Android app shows two panes, as iOS does on a wide
 * window (README "Android tablets"): the side menu beside the list while nothing is open, then the list with what it
 * opened beside it. Driven by the shared NavState (pushIn, fitTo, menuBesideList).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w1280dp-h800dp")
class TabletPanesFlowsTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val node = TestNode()
    private val env by lazy { node.env() }
    private var navigator = Navigator()

    private val host = object : AppHost {
        override fun openExternal(url: String) {}
        override fun toast(text: String) {}
        override fun copy(text: String) {}
    }

    /** The app's window width; a test narrows it as a fold or a turn would. */
    private var width by mutableStateOf<Dp?>(null)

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

    private fun launch() = compose.setContent {
        Box(width?.let { Modifier.width(it) } ?: Modifier) { EcencyApp(env, host, navigator) }
    }

    private fun exists(tag: String) = compose.onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun waitFor(tag: String) {
        compose.await("a node tagged $tag") { exists(tag) }
        compose.waitForIdle()
    }

    private fun bounds(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot

    private fun openFirstPost() {
        waitFor("card:alice/trending-one")
        compose.onNodeWithTag("open:alice/trending-one").performClick()
        waitFor("postTitle")
    }

    private fun post(author: String, permlink: String) = AppScreen.Post(author, permlink)

    @Test
    fun theSideMenuShowsBesideTheFeedWhileNothingIsOpen() {
        launch()
        waitFor("card:alice/trending-one")
        assertTrue("the menu is a column beside the list", exists("drawer"))
        assertFalse("not a drawer over a scrim", exists("drawerScrim"))
        assertTrue("the menu before the list", bounds("drawer").right <= bounds("card:alice/trending-one").left + 1f)
    }

    /** Material's large screen layout: the tabs as a navigation rail on the leading edge, not a bottom bar. */
    @Test
    fun theTabsAreARailOnTheLeadingEdge() {
        launch()
        waitFor("card:alice/trending-one")
        assertTrue("a navigation rail", exists("tabRail"))
        assertFalse("no bottom bar", exists("tabBar"))
        assertTrue("the rail before the menu", bounds("tabRail").right <= bounds("drawer").left + 1f)
        assertEquals("at the window's leading edge", 0f, bounds("tabRail").left, 1f)
        compose.onNodeWithTag("bottomTab:WAVES", useUnmergedTree = true).performClick()
        compose.waitForIdle()
        assertEquals(com.ecency.core.app.AppTab.WAVES, navigator.state.tab)
    }

    @Test
    fun aTappedPostOpensBesideTheListAndTheNextTapReplacesIt() {
        launch()
        openFirstPost()
        assertEquals("the post shows in the pane", listOf(post("alice", "trending-one")), navigator.state.pane.map { it.screen })
        assertTrue("nothing covers the list", navigator.state.stack.isEmpty())
        assertTrue("the list stays", exists("card:bob/trending-two"))
        assertFalse("the menu gave its place to the pane", exists("drawer"))
        assertTrue("the post beside the list", bounds("postTitle").left >= bounds("card:bob/trending-two").right - 1f)

        compose.onNodeWithTag("open:bob/trending-two").performClick()
        compose.waitForIdle()
        assertEquals("the next list tap replaces the pane (Mail)", listOf(post("bob", "trending-two")), navigator.state.pane.map { it.screen })
    }

    @Test
    fun whatThePaneOpensGoesOnInThePaneAndBackReturnsToThePost() {
        launch()
        openFirstPost()
        // the post's author (a post screen opens the profile itself)
        compose.onAllNodes(hasTestTag("author") and androidx.compose.ui.test.hasAnyAncestor(hasTestTag("detailPane")), useUnmergedTree = true)[0].performClick()
        waitFor("profile")
        assertEquals(listOf(post("alice", "trending-one"), AppScreen.Profile("alice")), navigator.state.pane.map { it.screen })
        assertTrue("the list stays beside the profile", exists("card:alice/trending-one"))

        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        waitFor("postTitle")
        assertEquals(listOf(post("alice", "trending-one")), navigator.state.pane.map { it.screen })
        assertFalse(exists("profile"))
    }

    @Test
    fun settingsCoverTheWindowAndBackShowsThePanesAgain() {
        launch()
        openFirstPost()
        compose.onNodeWithTag("account", useUnmergedTree = true).performClick()
        waitFor("menu:settings")
        compose.onNodeWithTag("menu:settings").performClick()
        waitFor("settings")
        assertEquals(listOf<AppScreen>(AppScreen.Settings), navigator.state.stack.map { it.screen })
        assertEquals("the pane is kept under it", listOf(post("alice", "trending-one")), navigator.state.pane.map { it.screen })
        compose.await("the list covered") { !exists("card:alice/trending-one") }

        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        waitFor("postTitle")
        assertTrue(exists("card:alice/trending-one"))
    }

    @Test
    fun aNarrowerWindowPutsThePaneOnTopOfTheStackAndAWiderOneMovesItBack() {
        width = 1280.dp
        launch()
        openFirstPost()
        width = 400.dp
        compose.waitForIdle()
        assertEquals("the same post in front, as a pushed screen", listOf(post("alice", "trending-one")), navigator.state.stack.map { it.screen })
        assertTrue(navigator.state.pane.isEmpty())
        waitFor("postTitle")
        assertFalse("one column: no list beside it", exists("card:alice/trending-one"))

        // the post is drawn once while the window widens: never both leaving the stack and in the pane
        compose.mainClock.autoAdvance = false
        width = 1280.dp
        repeat(6) {
            compose.mainClock.advanceTimeByFrame()
            assertTrue("one post on screen", compose.onAllNodes(hasTestTag("postTitle"), useUnmergedTree = true).fetchSemanticsNodes().size <= 1)
        }
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        assertEquals(1, compose.onAllNodes(hasTestTag("postTitle"), useUnmergedTree = true).fetchSemanticsNodes().size)
        assertEquals(listOf(post("alice", "trending-one")), navigator.state.pane.map { it.screen })
        assertTrue(navigator.state.stack.isEmpty())
        waitFor("card:alice/trending-one")
    }

    /**
     * Issue #3772 review: at the narrowest two pane window with large text, the menu beside the list leaves the list
     * room for its header (the drawer's own width rule alone would take most of the window).
     */
    @Test
    fun largeTextAtTheNarrowestTwoPaneWindowLeavesTheListItsRoom() {
        width = 840.dp
        compose.setContent {
            val d = androidx.compose.ui.platform.LocalDensity.current
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(d.density, 2f)) {
                Box(Modifier.width(840.dp)) { EcencyApp(env, host, navigator) }
            }
        }
        waitFor("card:alice/trending-one")
        assertTrue("the menu beside the list", exists("drawer"))
        val list = bounds("card:alice/trending-one").width
        val room = with(compose.density) { 360.dp.toPx() }
        assertTrue("the list keeps at least 360 dp, got ${list / compose.density.density} dp", list >= room - 1f)
        assertEquals("the rail keeps the width the menu's cap counts on", with(compose.density) { com.ecency.app.ui.RailWidth.toPx() }, bounds("tabRail").width, 1f)
    }

    /**
     * Issue #3772 review: a turn with page transitions off leaves no snap behind, so the next ordinary push still
     * animates.
     */
    @Test
    fun aTurnWithPageTransitionsOffLeavesNoSnapForTheNextPush() {
        width = 1280.dp
        compose.setContent {
            androidx.compose.runtime.CompositionLocalProvider(com.ecency.app.ui.LocalMotion provides com.ecency.app.ui.Motion(com.ecency.core.app.MotionLevel.NONE)) {
                Box(width?.let { Modifier.width(it) } ?: Modifier) { EcencyApp(env, host, navigator) }
            }
        }
        openFirstPost()
        width = 400.dp
        compose.waitForIdle()
        waitFor("postTitle")
        assertFalse("the snap was used up by the turn", navigator.snapNext)
    }

    /** A saved post comes back beside the list after process death, signed out as when it was saved. */
    @Test
    fun aRestoredPublicPostStaysInThePaneSignedOut() {
        navigator = Navigator(initial = com.ecency.core.app.NavState().push(post("alice", "trending-one")), restored = true)
        launch()
        waitFor("postTitle")
        compose.waitForIdle()
        assertEquals(listOf(post("alice", "trending-one")), navigator.state.pane.map { it.screen })
        assertTrue(navigator.state.stack.isEmpty())
    }

    /** With nothing open the menu already shows beside the list: the account button changes nothing then. */
    @Test
    fun theAccountButtonDoesNothingWhileTheMenuShowsBesideAnEmptyPane() {
        launch()
        waitFor("card:alice/trending-one")
        compose.onNodeWithTag("account", useUnmergedTree = true).performClick()
        compose.waitForIdle()
        assertFalse("no hidden open drawer for back to clear", navigator.state.drawerOpen)
    }

    @Test
    fun backOnThePanesFirstScreenBringsTheMenuBack() {
        launch()
        openFirstPost()
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        waitFor("drawer")
        assertTrue(navigator.state.pane.isEmpty())
    }

    /** A pane screen's models live while it is in the pane, across a fold, and close when the list replaces it. */
    @Test
    fun aPaneScreensModelsLiveWhileItShowsAndCloseWhenReplaced() {
        width = 1280.dp
        launch()
        openFirstPost()
        val model = navigator.pane.single().peek<com.ecency.core.app.PostModel>("post")!!
        width = 400.dp
        compose.waitForIdle()
        width = 1280.dp
        compose.waitForIdle()
        assertFalse("kept across the narrow and wide window", model.watch {}.isClosed)
        assertTrue("the same entry", navigator.pane.single().peek<com.ecency.core.app.PostModel>("post") === model)
        waitFor("open:bob/trending-two")
        compose.onNodeWithTag("open:bob/trending-two").performClick()
        compose.waitForIdle()
        assertTrue("closed once the list replaced it", model.watch {}.isClosed)
    }

    @Test
    fun aSignOutEmptiesThePane() {
        node.signIn()
        launch()
        openFirstPost()
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main).launch { env.session.signOut() }
        compose.await("the pane emptied") { navigator.state.pane.isEmpty() }
        waitFor("drawer")
    }

    @Test
    @Config(qualifiers = "w400dp-h800dp")
    fun aPhoneSizedWindowKeepsOneColumn() {
        launch()
        openFirstPost()
        assertEquals(listOf(post("alice", "trending-one")), navigator.state.stack.map { it.screen })
        assertTrue(navigator.state.pane.isEmpty())
        assertFalse(exists("drawer"))
        compose.runOnUiThread { navigator.pop() }
        waitFor("card:alice/trending-one")
        assertTrue("the bottom bar on a phone", exists("tabBar"))
        assertFalse(exists("tabRail"))
    }
}
