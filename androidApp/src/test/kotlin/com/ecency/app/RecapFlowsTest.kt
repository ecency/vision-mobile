package com.ecency.app

import androidx.activity.ComponentActivity
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.intercept.Interceptor
import coil3.request.ErrorResult
import coil3.request.ImageResult
import com.ecency.app.ui.AppHost
import com.ecency.app.ui.EcencyApp
import com.ecency.app.ui.EcencyTheme
import com.ecency.app.ui.Navigator
import com.ecency.core.api.EcencyApi
import com.ecency.core.app.AppDispatchers
import com.ecency.core.app.AppEnvironment
import com.ecency.core.app.AppScreen
import com.ecency.core.app.CalendarDay
import com.ecency.core.app.DemoAuthServices
import com.ecency.core.app.DemoHiveTransport
import com.ecency.core.app.InterimPostBodyRenderer
import com.ecency.core.app.NavState
import com.ecency.core.app.RecapText
import com.ecency.core.app.RecapVoice
import com.ecency.core.hive.KeyRole
import com.ecency.core.hive.PrivateKey
import com.ecency.core.l10n.L
import com.ecency.core.secure.AuthType
import com.ecency.core.secure.KeyVault
import com.ecency.core.secure.KeyVaultAsync
import com.ecency.core.secure.VaultAccount
import kotlinx.coroutines.Dispatchers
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

/**
 * The year recap (#3811) over the offline demo answers (DemoAuthServices, DemoHiveTransport): spike-alice signed in,
 * on 17 December 2026, so 2026 is the latest recap year and the banner's season is on.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h900dp")
class RecapFlowsTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val store = TestStore()

    /** 2026-12-17T12:00:00Z. */
    private val now = 1_797_508_800_000L

    private val env by lazy {
        AppEnvironment(
            api = EcencyApi(listOf("https://node-a.example"), DemoHiveTransport { now / 1000 }),
            vault = KeyVaultAsync(KeyVault(store), Dispatchers.IO),
            renderer = InterimPostBodyRenderer("https://i.ecency.com"),
            dispatchers = AppDispatchers(Dispatchers.Main, Dispatchers.Default, Dispatchers.IO),
            proxyBase = "https://i.ecency.com",
            debugKeyImport = true,
            nowMillis = { now },
            auth = DemoAuthServices.create({ now }),
        )
    }

    private val shared = mutableListOf<String>()

    private val host = object : AppHost {
        override fun openExternal(url: String) {}
        override fun toast(text: String) {}
        override fun copy(text: String) {}
        override fun share(text: String) { shared += text }
        override fun buildNumber() = "7"
        override fun shareImage(url: String, done: (Boolean) -> Unit) { imageShares += url; imageDone = done }
    }
    private val imageShares = mutableListOf<String>()
    private var imageDone: ((Boolean) -> Unit)? = null

    private lateinit var navigator: Navigator

    @Before
    fun setUp() {
        acceptTerms()
        DemoAuthServices.demoRecapHidden.clear()
        SingletonImageLoader.setUnsafe { ctx ->
            ImageLoader.Builder(ctx).components {
                add(object : Interceptor {
                    override suspend fun intercept(chain: Interceptor.Chain): ImageResult =
                        ErrorResult(null, chain.request, IllegalStateException("no network in tests"))
                })
            }.build()
        }
        val wif = PrivateKey.fromLogin("spike-alice", DemoHiveTransport.PASSWORD, KeyRole.POSTING).toWif()
        val vault = KeyVault(store)
        vault.save(VaultAccount("spike-alice", AuthType.POSTING_KEY, postingKey = wif, accessToken = "demo"))
        vault.setCurrentUsername("spike-alice")
    }

    @After
    fun tearDown() {
        SingletonImageLoader.reset()
        DemoAuthServices.demoRecapHidden.clear()
    }

    private fun launch(vararg screens: AppScreen) {
        var state = NavState()
        screens.forEach { state = state.push(it) }
        navigator = Navigator(state)
        compose.setContent { EcencyTheme(dark = false) { EcencyApp(env, host, navigator) } }
    }

    private fun idleMain() = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

    private fun hasTestTagPrefix(prefix: String) = androidx.compose.ui.test.SemanticsMatcher("tag starts with $prefix") {
        it.config.getOrElseNullable(androidx.compose.ui.semantics.SemanticsProperties.TestTag) { null }?.startsWith(prefix) == true
    }

    private fun exists(tag: String) = compose.onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun hasTextNode(text: String) = compose.onAllNodes(hasText(text, substring = true), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun waitFor(tag: String) {
        compose.await("exists($tag)") { idleMain(); exists(tag) }
        compose.waitForIdle()
    }

    /** The recap tab's content, below the profile's summary (the list's first row). */
    private fun openRecapTab(user: String) {
        launch(AppScreen.Profile(user, "recap"))
        compose.await("the recap tab of $user") {
            idleMain()
            exists("recap-tab-content") || run {
                runCatching { compose.onNodeWithTag("profileList").performScrollToKey("recap") }
                false
            }
        }
        compose.waitForIdle()
    }

    private fun awaitPages() = compose.await("the recap's pages") { idleMain(); exists("recap-play") }

    private fun position(index: Int, count: Int) = RecapText.position(index, count)

    @Test
    fun aVisitorReadsTheYearInTheThirdPersonWithoutRewardsPublishOrTheSwitch() {
        openRecapTab("spike-bob")
        awaitPages()
        assertTrue("third person intro", hasTextNode(RecapVoice(owner = false).introTitle(2026, "spike-bob")))
        assertFalse("no owner intro", hasTextNode(RecapVoice(owner = true).introTitle(2026, "spike-bob")))
        assertFalse("no rewards chapter", hasTextNode(L.native.recap.chapterRewards))
        assertFalse("no Points", hasTextNode(L.native.recap.pointsActivity))
        assertFalse("no publish", exists("recap-publish"))
        assertFalse("no hide switch", exists("recap-visibility"))
        assertTrue("the share link", exists("recap-share-link"))
    }

    @Test
    @Config(qualifiers = "w240dp-h900dp") // narrower than six chips: the row must wrap, not squeeze the last one
    fun everyYearChipStaysOneLineAndWrapsToTheNextRow() {
        openRecapTab("spike-alice")
        awaitPages()
        val years = (2026 downTo 2021).map { compose.onNodeWithTag("recap-year-$it", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot }
        val first = years.first()
        for ((i, b) in years.withIndex()) {
            assertEquals("chip ${2026 - i} is one line tall", first.height, b.height, 0.5f)
            assertTrue("chip ${2026 - i} is wide enough for its year", b.width >= first.width - 0.5f)
        }
        // equal chips squeezed into one row would pass the checks above (Robolectric's text metrics cannot tell a cut year)
        assertTrue("the chips wrap to a second row", years.map { it.top }.distinct().size > 1)
    }

    @Test
    fun aSecondTapWhileTheCardDownloadsStartsNoSecondShare() {
        openRecapTab("spike-alice")
        awaitPages()
        compose.onNodeWithTag("profileList").performScrollToNode(hasTestTag("recap-share-card"))
        compose.onNodeWithTag("recap-share-card", useUnmergedTree = true).performClick()
        compose.onNodeWithTag("recap-share-card", useUnmergedTree = true).performClick()
        compose.waitForIdle()
        assertEquals("one download at a time", 1, imageShares.size)
        // leaving the profile and coming back while the card still downloads does not free it
        compose.runOnIdle { navigator.push(AppScreen.Settings) }
        compose.waitForIdle()
        compose.runOnIdle { navigator.pop() }
        compose.waitForIdle()
        compose.onNodeWithTag("profileList").performScrollToNode(hasTestTag("recap-share-card"))
        compose.onNodeWithTag("recap-share-card", useUnmergedTree = true).performClick()
        compose.waitForIdle()
        assertEquals("still one, after leaving and coming back", 1, imageShares.size)
        compose.runOnIdle { imageDone!!(true) }
        compose.onNodeWithTag("recap-share-card", useUnmergedTree = true).performClick()
        compose.waitForIdle()
        assertEquals("free again once it is handed over", 2, imageShares.size)
    }

    @Test
    fun theOwnerSeesRewardsWithBothPointsLinesAndTheSwitch() {
        openRecapTab("spike-alice")
        awaitPages()
        assertTrue("owner intro", hasTextNode(RecapVoice(owner = true).introTitle(2026, "spike-alice")))
        assertTrue("rewards chapter", hasTextNode(L.native.recap.chapterRewards))
        assertTrue("Points from activity", hasTextNode(L.native.recap.pointsActivity))
        assertTrue("Points from delegation", hasTextNode(L.native.recap.pointsDelegation))
        assertTrue("the hide switch", exists("recap-visibility"))
        assertTrue("publish", exists("recap-publish"))
    }

    @Test
    @Config(qualifiers = "w360dp-h300dp")
    fun eachStoryChapterOpensAtItsTop() {
        openRecapTab("spike-alice")
        awaitPages()
        compose.onNodeWithTag("recap-play", useUnmergedTree = true).performClick()
        waitFor("recap-story")
        compose.onNodeWithTag("recap-story-next", useUnmergedTree = true).performClick()
        waitFor("recap-page:WRITING")
        // read down a long chapter on a short window, then turn the page
        repeat(3) { compose.onNodeWithTag("recap-story-page", useUnmergedTree = true).performTouchInput { swipeUp(startY = bottom - 4f, endY = top + 4f, durationMillis = 400) } }
        compose.waitForIdle()
        val page = compose.onNodeWithTag("recap-story-page", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        // positions, not bounds: bounds are clipped to what shows
        val writing = compose.onNode(hasTestTag("recap-page:WRITING") and hasAnyAncestor(hasTestTag("recap-story-page")), useUnmergedTree = true).fetchSemanticsNode().positionInRoot.y
        assertTrue("scrolled down ($writing, page at ${page.top})", writing < page.top)
        compose.onNodeWithTag("recap-story-next", useUnmergedTree = true).performClick()
        waitFor("recap-page:PEOPLE")
        val top = compose.onNode(hasTestTag("recap-page:PEOPLE") and hasAnyAncestor(hasTestTag("recap-story-page")), useUnmergedTree = true).fetchSemanticsNode().positionInRoot.y
        assertTrue("the next chapter starts at its heading ($top, page at ${page.top})", top >= page.top)
    }

    @Test
    fun theStoryTurnsByButtonsAndTapsStopsAtBothEndsAndCloses() {
        openRecapTab("spike-alice")
        awaitPages()
        compose.onNodeWithTag("recap-play", useUnmergedTree = true).performClick()
        waitFor("recap-story")
        // the owner's full year: intro, writing, people, rewards, persona, share
        val count = 6
        assertTrue(hasTextNode(position(0, count)))
        compose.onNodeWithTag("recap-story-prev", useUnmergedTree = true).assertIsNotEnabled()
        compose.onNodeWithTag("recap-story-next", useUnmergedTree = true).performClick()
        compose.await("page 2") { hasTextNode(position(1, count)) }
        compose.onNodeWithTag("recap-story-prev", useUnmergedTree = true).assertIsEnabled().performClick()
        compose.await("back to page 1") { hasTextNode(position(0, count)) }
        // a tap on the right third turns forward, on the left third back
        compose.onNodeWithTag("recap-story-page", useUnmergedTree = true).performTouchInput { click(Offset(width * 0.92f, height * 0.5f)) }
        compose.await("tap to page 2") { hasTextNode(position(1, count)) }
        compose.onNodeWithTag("recap-story-page", useUnmergedTree = true).performTouchInput { click(Offset(width * 0.08f, height * 0.5f)) }
        compose.await("tap back to page 1") { hasTextNode(position(0, count)) }
        repeat(count - 1) { compose.onNodeWithTag("recap-story-next", useUnmergedTree = true).performClick(); compose.waitForIdle() }
        compose.await("the last page") { hasTextNode(position(count - 1, count)) }
        compose.onNodeWithTag("recap-story-next", useUnmergedTree = true).assertIsNotEnabled()
        compose.onNodeWithTag("recap-story-close", useUnmergedTree = true).performClick()
        compose.await("story closed") { idleMain(); !exists("recap-story") }
        assertTrue(exists("recap-tab-content"))
    }

    /** Right to left the forward button is on the left, and so is the third that turns forward. */
    @Test
    fun rightToLeftTheStorysThirdsTurnTheOtherWay() {
        com.ecency.core.l10n.L10n.setLanguage("ar")
        try {
            openRecapTab("spike-alice")
            awaitPages()
            compose.onNodeWithTag("recap-play", useUnmergedTree = true).performClick()
            waitFor("recap-story")
            fun tap(at: Float) = compose.onNodeWithTag("recap-story-page", useUnmergedTree = true).performTouchInput { click(Offset(width * at, height * 0.5f)) }
            tap(0.08f)
            compose.await("the left third turns forward") { hasTextNode(position(1, 6)) }
            tap(0.92f)
            compose.await("the right third turns back") { hasTextNode(position(0, 6)) }
        } finally {
            com.ecency.core.l10n.L10n.setLanguage(com.ecency.core.l10n.L10n.SOURCE)
        }
    }

    @Test
    fun theSwitchSendsAndShowsTheSavedValue() {
        openRecapTab("spike-alice")
        awaitPages()
        fun switchState() = compose.onNodeWithTag("recap-visibility", useUnmergedTree = true).fetchSemanticsNode().config.getOrElseNullable(SemanticsProperties.ToggleableState) { null }
        assertEquals(ToggleableState.On, switchState())
        compose.awaitScrolledTo("recap-visibility").performClick()
        compose.await("hidden saved") { idleMain(); switchState() == ToggleableState.Off }
        assertTrue("the demo API was told", "spike-alice/2026" in DemoAuthServices.demoRecapHidden)
        compose.awaitScrolledTo("recap-visibility").performClick()
        compose.await("shown again") { idleMain(); switchState() == ToggleableState.On }
        assertFalse("spike-alice/2026" in DemoAuthServices.demoRecapHidden)
    }

    @Test
    fun publishOpensTheEditorWithTheRecapTitle() {
        openRecapTab("spike-alice")
        awaitPages()
        compose.awaitScrolledTo("recap-publish").performClick()
        compose.await("the editor") { idleMain(); navigator.state.stack.lastOrNull()?.screen is AppScreen.Editor }
        compose.await("the recap title in the editor") { idleMain(); hasTextNode(L.native.recap.postTitle("2026")) }
    }

    @Test
    fun theBannerShowsInTheSeasonAndDismissHidesIt() {
        launch()
        waitFor("recap-banner")
        assertTrue(hasTextNode(RecapText.bannerTitle(2026)))
        compose.onNodeWithTag("recap-banner-dismiss", useUnmergedTree = true).performClick()
        compose.await("banner gone") { idleMain(); !exists("recap-banner") }
    }

    @Test
    fun theBannerHeadsTheFeedAndScrollsAwayWithIt() {
        launch()
        waitFor("recap-banner")
        // inside the feed list, not fixed above it: at large text a fixed banner left the posts no room
        compose.onNode(hasTestTag("recap-banner") and hasAnyAncestor(hasTestTag("feed")), useUnmergedTree = true).assertExists()
    }

    @Test
    fun aBannerArrivingOverAnotherFiltersPostsShowsAtTheTop() {
        // closed for this year at launch, so the posts of the second filter are on screen before there is a banner
        env.prefs.putString(com.ecency.core.app.RecapBannerModel.key("spike-alice"), "2026")
        launch()
        // the filter pills compose after launch: on a busy machine they are not there yet
        waitFor("tab:TRENDING")
        compose.onNodeWithTag("tab:TRENDING", useUnmergedTree = true).performClick()
        compose.await("trending cards") { idleMain(); compose.onAllNodes(hasTestTagPrefix("card:"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        assertFalse(exists("recap-banner"))
        // offered again (the close kept on another device was undone), seen on the way back to the app
        env.prefs.putString(com.ecency.core.app.RecapBannerModel.key("spike-alice"), null)
        compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
        compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
        // at the top of the list, not inserted above the card the list stayed on
        compose.await("the banner on screen") { idleMain(); exists("recap-banner") }
        compose.onNodeWithTag("recap-banner", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun theBannerOpensTheOwnRecapTab() {
        launch()
        waitFor("recap-banner-open")
        compose.onNodeWithTag("recap-banner-open", useUnmergedTree = true).performClick()
        compose.await("the profile on the recap") { idleMain(); navigator.state.stack.lastOrNull()?.screen == AppScreen.Profile("spike-alice", "recap/2026") }
    }

    @Test
    fun theFlairDrawsOnlyWhenTheresOne() {
        env.launcherIcons.configure("DE", "de", asksFirst = false)
        env.launcherIcons.refresh(CalendarDay(2026, 12, 17))
        launch()
        waitFor("headerUser")
        assertFalse("no celebration today", exists("avatar-flair"))
        env.launcherIcons.refresh(CalendarDay(2026, 12, 24))
        compose.await("the Christmas flair") { idleMain(); exists("avatar-flair") }
    }

    @Test
    fun theCommunityRecapSheetShowsTheYear() {
        launch(AppScreen.Community("hive-125125"))
        waitFor("community-recap")
        compose.onNodeWithTag("community-recap", useUnmergedTree = true).performClick()
        compose.await("the community's year") { idleMain(); hasTextNode(L.native.recap.communityTitle("2026")) }
        // too few posts in 2025
        compose.onNodeWithTag("recap-year-2025", useUnmergedTree = true).performClick()
        compose.await("too few posts") { idleMain(); hasTextNode(L.native.recap.tooFewPostsTitle("2025")) }
    }
}
