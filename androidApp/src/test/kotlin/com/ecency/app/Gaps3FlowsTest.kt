package com.ecency.app

import androidx.activity.ComponentActivity
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.intercept.Interceptor
import coil3.request.ErrorResult
import coil3.request.ImageResult
import com.ecency.app.ui.AppHost
import com.ecency.app.ui.EcencyApp
import com.ecency.app.ui.EcencyTheme
import com.ecency.app.ui.Navigator
import com.ecency.core.app.AppScreen
import com.ecency.core.app.NavState
import com.ecency.core.app.RcErrors
import com.ecency.core.app.RouteName
import com.ecency.core.secure.AuthType
import com.ecency.core.secure.KeyVault
import com.ecency.core.secure.VaultAccount
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** RN parity gaps (wave gaps3) on Android, against fakes only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class Gaps3FlowsTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val node = TestNode()
    private val env by lazy { node.env() }
    private val opened = mutableListOf<String>()

    private val host = object : AppHost {
        override fun openExternal(url: String) { opened += url }
        override fun toast(text: String) {}
        override fun copy(text: String) {}
        override fun share(text: String) {}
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

    private fun signIn(vararg names: String = arrayOf("tester")) {
        val vault = KeyVault(node.store)
        names.forEach { vault.save(VaultAccount(it, AuthType.POSTING_KEY, postingKey = node.key.toWif(), accessToken = "access-$it")) }
        vault.setCurrentUsername(names.last())
    }

    private fun launch(navigator: Navigator = Navigator()) = compose.setContent { EcencyTheme(dark = false) { EcencyApp(env, host, navigator) } }

    private fun exists(tag: String) = compose.onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    /** [compose.await]: load does not make it fail (ComposeAwait.kt); [what] names the wait in a failure. */
    private fun until(what: String = "condition", condition: () -> Boolean) = try {
        compose.await(what) { compose.waitForIdle(); condition() }
    } catch (e: AssertionError) {
        // what the spotlight held when the wait gave up
        val sp = env.spotlight
        throw AssertionError("${e.message}; spotlight card=${sp.state.value.card?.id} user=${env.session.current.username} prefs=${env.prefs.getString(com.ecency.core.app.SpotlightModel.DISMISSED_PREFIX + "s1_tester")} opened=$opened", e)
    }

    private fun waitFor(tag: String) = until("$tag shown") { exists(tag) }

    /**
     * Taps [tag] once it is on screen: composed is not enough. A row that just appeared can be composed a frame before
     * it is placed, and a tap then goes to the corner the unplaced node reports (#3776 follow-up).
     */
    private fun tapWhenShown(tag: String) {
        until("$tag on screen") { runCatching { compose.onNodeWithTag(tag).assertIsDisplayed() }.isSuccess }
        compose.onNodeWithTag(tag).performClick()
    }

    private fun text(tag: String): String =
        compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty()

    private fun top(navigator: Navigator) = navigator.state.stack.lastOrNull()?.screen

    // ---- app-wide RC offer ----

    @Test
    fun theRcOfferShowsOverAnyScreenAndTopUpOpensThePointsTopUp() {
        signIn()
        val navigator = Navigator(NavState().push(AppScreen.of(RouteName.SETTINGS)))
        launch(navigator)
        compose.runOnIdle { env.rcOffer.raise() }
        waitFor("rcOffer")
        assertEquals(RcErrors.OFFER_BODY, text("rcOffer"))
        compose.onNodeWithTag("rcTopUp").performClick()
        until { !exists("rcOffer") }
        until { top(navigator) == AppScreen.of(RouteName.REDEEM, RcErrors.TOP_UP_REDEEM_TYPE) }
        assertFalse(env.rcOffer.current.open)
    }

    /** The refused reply was in front of the offer: it goes, its text stays. One the phone did not keep and a tip stay in front. */
    @Test
    fun topUpShowsInFrontOfTheReplyThatWasRefused() {
        signIn()
        val navigator = Navigator()
        launch(navigator)
        until("signed in") { env.session.current.username == "tester" }
        var reply by navigator.sheets.reply
        var tip by navigator.sheets.tip
        val parent = com.ecency.core.api.model.Post("alice", "trending-one")
        val topUp = AppScreen.of(RouteName.REDEEM, RcErrors.TOP_UP_REDEEM_TYPE)
        fun choose() {
            compose.runOnIdle { env.rcOffer.raise() }
            waitFor("rcTopUp")
            compose.onNodeWithTag("rcTopUp").performClick()
            until("the top up") { top(navigator) == topUp }
        }

        compose.runOnIdle { reply = env.replyModel(parent.key, parent).also { it.setText("A whole answer") } }
        choose()
        assertEquals(null, reply)
        assertEquals("A whole answer", env.replyModel(parent.key, parent).current.text)

        val disk = env.draftStorage
        env.draftStorage = object : com.ecency.core.app.DraftStorage by disk { override fun write(account: String, slot: String, value: String?) = error("no room") }
        compose.runOnIdle { navigator.reset(); reply = env.replyModel(parent.key, parent).also { it.setText("A whole answer, and more") } }
        until("not kept") { reply?.current?.notKept == true }
        choose()
        assertEquals("A whole answer, and more", reply?.current?.text)
        env.draftStorage = disk

        compose.runOnIdle { navigator.reset(); tip = parent.key }
        until("the tip's account") { navigator.sheets.tip.peekModel<com.ecency.core.app.TipModel>()?.current?.user == "tester" }
        compose.runOnIdle { navigator.sheets.tip.peekModel<com.ecency.core.app.TipModel>()!!.setAmount("1") }
        choose()
        assertEquals(parent.key, tip)
    }

    @Test
    fun boostOpensTheBoostAndCancelOpensNothing() {
        signIn()
        val navigator = Navigator()
        launch(navigator)
        compose.runOnIdle { env.rcOffer.raise() }
        waitFor("rcBoost")
        compose.onNodeWithTag("rcBoost").performClick()
        until { top(navigator) == AppScreen.of(RouteName.ACCOUNT_BOOST) }
        val depth = navigator.state.stack.size
        compose.runOnIdle { env.rcOffer.raise() }
        waitFor("rcCancel")
        compose.onNodeWithTag("rcCancel").performClick()
        until { !exists("rcOffer") }
        assertEquals(depth, navigator.state.stack.size)
    }

    // ---- feature spotlight ----

    private fun spotlights(link: String) {
        node.auth.rest = { r ->
            if (r.url.endsWith("/private-api/spotlights")) {
                com.ecency.core.api.rpc.HttpResult(200, """[{"id":"s1","feature":"f","title":"Try Waves","description":"Short posts","button_text":"Open","button_link":"$link","platforms":["mobile"]}]""")
            } else {
                null
            }
        }
    }

    @Test
    fun theSpotlightHeadsTheFirstFeedTabAndDismissIsRemembered() {
        signIn()
        spotlights("/@alice/post")
        launch()
        waitFor("spotlight:s1")
        assertEquals("Try Waves", text("spotlightTitle"))
        tapWhenShown("spotlightDismiss")
        until("the spotlight gone after Dismiss") { !exists("spotlight:s1") }
        assertEquals("1", env.prefs.getString(com.ecency.core.app.SpotlightModel.DISMISSED_PREFIX + "s1_tester"))
    }

    @Test
    fun theSpotlightButtonOpensItsLinkAndGoesAway() {
        signIn()
        spotlights("https://example.com/feature")
        launch()
        tapWhenShown("spotlightAction")
        until("the link opened") { opened == listOf("https://example.com/feature") }
        until("the spotlight gone") { !exists("spotlight:s1") }
    }

    /**
     * #3776 follow-up: a spotlight answer that lands after the feed showed. The list keeps its first card in place for
     * a frame, then scrolls up to the card (NewCardsOnTop): in that frame the button is composed but not placed yet, so
     * a tap must wait for it on screen (a CI run tapped the corner the unplaced button reported and missed).
     */
    @Test
    fun aSpotlightArrivingAfterTheFeedTakesItsTap() {
        signIn()
        spotlights("https://example.com/feature")
        // Ecency's REST answers (the spotlights among them) wait until the feed showed; the feed reads the chain
        val held = kotlinx.coroutines.CompletableDeferred<Unit>()
        node.auth.holdAll = held
        launch()
        waitFor("card:alice/trending-one")
        held.complete(Unit)
        // a reader at the top sees it there, as RN's list header grows in place
        tapWhenShown("spotlightAction")
        until("the link opened") { opened == listOf("https://example.com/feature") }
    }

    // ---- filter tabs ----

    /** The row fades out where it scrolls on: a chosen tab in its middle stands clear of that on both sides. */
    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun aChosenTabStandsClearOfTheRowsFade() {
        var selected by androidx.compose.runtime.mutableIntStateOf(0)
        compose.setContent {
            val scroll = androidx.compose.foundation.rememberScrollState()
            val inView = com.ecency.app.ui.rememberTabInView(scroll, Unit, selected, fade = com.ecency.app.ui.EDGE_FADE)
            androidx.compose.foundation.layout.Row(
                with(androidx.compose.ui.Modifier) { width(200.dp).testTag("row").horizontalScroll(scroll) },
            ) { for (i in 0..5) androidx.compose.foundation.layout.Box(inView(i).size(80.dp, 20.dp).testTag("t$i")) }
        }
        val density = compose.activity.resources.displayMetrics.density
        val row = compose.onNodeWithTag("row").fetchSemanticsNode().boundsInRoot
        for (tab in listOf(3, 2, 5, 0)) {
            compose.runOnUiThread { selected = tab }
            val clear = 24 * density - 1
            until("tab $tab is clear of the fade") {
                val at = compose.onNodeWithTag("t$tab").fetchSemanticsNode()
                val left = at.positionInRoot.x
                (tab == 0 || left >= row.left + clear) && (tab == 5 || left + at.size.width <= row.right - clear) &&
                    left >= row.left - 1 && left + at.size.width <= row.right + 1
            }
        }
    }

    // ---- walkthrough marker ----

    @Test
    fun theCustomiseButtonCarriesARedDotUntilItsFirstUse() {
        signIn()
        launch()
        waitFor("walkthroughMarker:customise")
        // the dot sits on the "+" glyph, inside the pill bar (it hung off the button's corner before)
        fun bounds(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val dot = bounds("walkthroughMarker:customise")
        val glyph = bounds("customiseGlyph")
        val bar = bounds("filterBar")
        assertTrue("on the glyph: $dot in $glyph", dot.left >= glyph.left && dot.right <= glyph.right + 0.5f && dot.top >= glyph.top - 0.5f && dot.bottom <= glyph.bottom)
        assertTrue("inside the bar: $dot in $bar", dot.top >= bar.top && dot.bottom <= bar.bottom)
        compose.onNodeWithTag("customise").performClick()
        until { !exists("walkthroughMarker:customise") }
        assertEquals("2", env.prefs.getString(com.ecency.core.app.WalkthroughModel.KEY))
    }

    @Test
    fun signedOutTheCustomiseButtonHasNoDot() {
        launch()
        waitFor("customise")
        assertFalse(exists("walkthroughMarker:customise"))
    }

    // ---- reply editor account tile ----

    @Test
    fun theReplyEditorsAccountTileOpensTheAccountsSheet() {
        signIn("other", "tester")
        val args = com.ecency.core.app.EditorArgs(com.ecency.core.app.EditorKind.REPLY, "alice", "trending-one")
        launch(Navigator(NavState().push(AppScreen.Editor(args))))
        waitFor("replyAccountTile")
        compose.onNodeWithTag("replyAccountTile").performClick()
        waitFor("accountSwitcher")
        until { !env.replyHandoff.current.askAccounts }
    }

    /**
     * One composer per reply (#3755): a reply editor covered by its post (a link from its preview) shows the quick reply
     * written there when it shows again, since the covered screen leaves composition and starts its model again.
     */
    @Test
    fun aReplyEditorShownAgainContinuesTheQuickReplyWrittenOverIt() {
        signIn()
        val args = com.ecency.core.app.EditorArgs(com.ecency.core.app.EditorKind.REPLY, "alice", "trending-one")
        val navigator = Navigator(NavState().push(AppScreen.Editor(args)))
        launch(navigator)
        waitFor("editorBody")
        compose.onNodeWithTag("editorBody").performTextInput("from the editor")
        val slot = com.ecency.core.app.LocalDrafts.reply("alice", "trending-one")
        until("the editor's autosave") { kotlinx.coroutines.runBlocking { env.localDrafts.load("tester", slot) }?.body == "from the editor" }
        compose.runOnUiThread { navigator.push(AppScreen.Post("alice", "trending-one")) }
        until("the editor covered") { !exists("editorBody") }
        // the quick reply on the post writes the shared draft
        kotlinx.coroutines.runBlocking { env.localDrafts.save("tester", slot, com.ecency.core.app.LocalDraft(body = "from the editor and the sheet")) }
        compose.runOnUiThread { navigator.pop() }
        waitFor("editorBody")
        until("the editor continues the quick reply") {
            compose.onNodeWithTag("editorBody").fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text == "from the editor and the sheet"
        }
    }

    // ---- uploads gallery ----

    @Test
    fun theUploadsGalleryOffersAddingWithoutInserting() {
        signIn()
        launch(Navigator(NavState().push(AppScreen.Editor())))
        waitFor("toolImage")
        compose.onNodeWithTag("toolImage").performClick()
        waitFor("uploadsSheet")
        waitFor("addToGallery")
    }
}
