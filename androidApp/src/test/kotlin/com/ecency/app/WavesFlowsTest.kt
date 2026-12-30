package com.ecency.app

import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.intercept.Interceptor
import coil3.request.ErrorResult
import coil3.request.ImageResult
import com.ecency.app.ui.AppHost
import com.ecency.app.ui.EcencyApp
import com.ecency.app.ui.EcencyTheme
import com.ecency.app.ui.FeedActions
import com.ecency.app.ui.LocalReelPlayer
import com.ecency.app.ui.ReelPlayer
import com.ecency.app.ui.ShortsReels
import com.ecency.core.api.rpc.HttpResult
import com.ecency.core.api.waves.WavesApi
import com.ecency.core.auth.AuthHttp
import kotlinx.coroutines.launch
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
import java.util.Collections

/** The Waves tab on Android over a scripted waves backend: lists, tabs, the composer, the Shorts reels. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WavesFlowsTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val node = TestNode().apply {
        accountPosts = """[{"author":"ecency.waves","permlink":"waves-20261006","json_metadata":{"tags":["waves-20261006"]}}]"""
    }
    private val wavesRequests: MutableList<String> = Collections.synchronizedList(mutableListOf())

    private fun row(author: String, permlink: String, body: String = "Wave $permlink", video: Boolean = false, meta: String = "") =
        """{"id":1,"author":"$author","permlink":"$permlink","title":"","body":"$body","json_metadata":{"app":"ecency/4.0.0-mobile","tags":["waves"]$meta},
           "timestamp":"2026-10-06T11:00:00+00:00","pending_payout_value":"0.100 HBD","net_votes":2,"children":1,"host":"ecency.waves","_cursor":"c-$permlink"
           ${if (video) ""","video":{"platform":"3speak","author":"$author","permlink":"v-$permlink","embed_url":"https://play.3speak.tv/embed?v=$author/v-$permlink","thumbnail_url":null}""" else ""}}"""

    /** The answer for the page after the reels' first one; null: there is none. */
    @Volatile private var nextReels: HttpResult? = null

    /** What the waves API says of the first reel besides its row. */
    @Volatile private var firstReel = ""

    /** A full page has 20 rows; those without a video are no reels. */
    private fun noReels(ids: IntRange) = ids.map { row("frank", "n$it") }

    /** Replaces the For you page when set. */
    @Volatile private var feedOverride: String? = null

    private val waves = AuthHttp { request ->
        wavesRequests += request.url
        val url = request.url
        val override = feedOverride
        when {
            override != null && "/waves/feed" in url && "following=" !in url && "tag=" !in url -> HttpResult(200, override)
            "/waves/feed" in url && "following=" in url -> HttpResult(200, "[${row("friend", "f1")}]")
            "/waves/feed" in url && "tag=hive" in url -> HttpResult(200, "[${row("tagged", "t1")}]")
            "/waves/feed" in url -> HttpResult(200, "[${row("alice", "w1", body = "Hello #hive world")},${row("bob", "w2")}]")
            "/waves/shorts" in url && "cursor=c-n40" in url -> HttpResult(200, "[${row("grace", "s4", video = true)}]")
            "/waves/shorts" in url && "cursor=" in url -> nextReels ?: HttpResult(200, "[]")
            "/waves/shorts" in url -> {
                val rest = if (nextReels == null) emptyList() else noReels(3..20)
                HttpResult(200, (listOf(row("carol", "s1", video = true).dropLast(1) + "$firstReel}", row("dave", "s2", video = true)) + rest).joinToString(",", "[", "]"))
            }
            "api/embed" in url -> HttpResult(200, """{"videoUrl":"https://play.3speak.tv/hls?u=${url.substringAfterLast('/')}"}""")
            "trending/tags" in url -> HttpResult(200, """[{"tag":"art","posts":3}]""")
            else -> HttpResult(200, "[]")
        }
    }
    private val env by lazy { node.env().also { it.waves.api = WavesApi(waves) } }

    private val host = object : AppHost {
        override fun openExternal(url: String) {}
        override fun toast(text: String) {}
        override fun copy(text: String) {}
        override fun share(text: String) {}
    }

    /** Stands in for Media3: records which streams have a player right now. */
    private val playing: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val fakePlayer = ReelPlayer { url, _, _, _ ->
        androidx.compose.runtime.DisposableEffect(url) {
            playing += url
            onDispose { playing -= url }
        }
        androidx.compose.foundation.layout.Box(Modifier)
    }

    @Before
    fun setUp() {
        clearFileProviderRoots()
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

    private fun launch(fontScale: Float = 1f) = compose.setContent {
        androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(androidx.compose.ui.platform.LocalDensity.current.density, fontScale)) { EcencyTheme(dark = false) { CompositionLocalProvider(LocalReelPlayer provides fakePlayer) { EcencyApp(env, host) } } }
    }

    @Test
    @Config(qualifiers = "w360dp-h740dp")
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun theWavesReadForTalkBackAndFitAtFontScale2() {
        launch(fontScale = 2f)
        openWaves()
        compose.mainClock.advanceTimeBy(1_000)
        compose.assertAccessible("waves")
        compose.assertNothingClipped("waves")
        val header = compose.onAllNodes(hasTestTag("wave:header")).fetchSemanticsNodes().first()
        assertEquals("one description, the badges do not add their own", 1, header.config[androidx.compose.ui.semantics.SemanticsProperties.ContentDescription].size)
    }

    private fun exists(tag: String) = compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty()
    private fun waitFor(tag: String) = compose.await("exists(tag)") { exists(tag) }
    private fun waitGone(tag: String) = compose.await("!exists(tag)") { !exists(tag) }
    private fun click(tag: String) = compose.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick)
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

    private fun openWaves() {
        waitFor("bottomTab:WAVES")
        compose.onNodeWithTag("bottomTab:WAVES").performClick()
        waitFor("wave:alice/w1")
    }

    /** Owner report 11-08: the options dots sat far from the edge (the author name's unused width was left empty). */
    @Test
    @Config(qualifiers = "w412dp-h900dp")
    fun aWavesOptionsSitAtTheRightEdgeLikeTheFeedsCards() {
        launch()
        openWaves()
        val row = compose.onAllNodes(hasTestTag("wave:alice/w1")).fetchSemanticsNodes().first()
        val dots = compose.onAllNodes(hasTestTag("options") and hasAnyAncestor(hasTestTag("wave:alice/w1"))).fetchSemanticsNodes().first()
        val gap = with(compose.density) { (row.boundsInRoot.right - dots.boundsInRoot.right).toDp() }
        assertTrue("dots ${gap} from the right edge", gap.value in 0f..8f)
    }

    /** Right to left: the dots sit at the left edge, the offset follows the layout direction. */
    @Test
    @Config(qualifiers = "w412dp-h900dp")
    fun aWavesOptionsSitAtTheEndEdgeRightToLeft() {
        // the app's own language decides the direction (Arabic: right to left)
        com.ecency.core.l10n.L10n.setLanguage("ar")
        try {
            launch()
            openWaves()
            val row = compose.onAllNodes(hasTestTag("wave:alice/w1")).fetchSemanticsNodes().first()
            val dots = compose.onAllNodes(hasTestTag("options") and hasAnyAncestor(hasTestTag("wave:alice/w1"))).fetchSemanticsNodes().first()
            val gap = with(compose.density) { (dots.boundsInRoot.left - row.boundsInRoot.left).toDp() }
            assertTrue("dots ${gap} from the left edge", gap.value in 0f..8f)
        } finally {
            com.ecency.core.l10n.L10n.setLanguage(com.ecency.core.l10n.L10n.SOURCE)
        }
    }

    @Test
    fun theTabListsWavesAndAWaveOpensItsThread() {
        launch()
        openWaves()
        assertTrue(exists("wave:bob/w2") && exists("waves:tab:for-you") && exists("waves:tab:following") && exists("createFab"))
        assertFalse(exists("comingSoon"))
        assertTrue(wavesRequests.first { "/waves/feed" in it }.endsWith("/private-api/waves/feed?limit=20"))
        // RN #1019: an avatar that is a button on its own has a screen reader label
        compose.onAllNodes(hasTestTag("wave:avatar") and hasAnyAncestor(hasTestTag("wave:alice/w1")))[0]
            .assert(androidx.compose.ui.test.hasContentDescription("Profile of @alice"))
            .assert(androidx.compose.ui.test.SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.Role, androidx.compose.ui.semantics.Role.Button))
        compose.onAllNodes(hasTestTag("wave:body") and hasAnyAncestor(hasTestTag("wave:alice/w1")))[0].performClick()
        waitFor("postScreen")
    }

    @Test
    fun aVeryLongWaveShowsItsStartAndMoreOpensItsThread() {
        feedOverride = "[${row("alice", "w1", body = (1..700).joinToString("\\n\\n") { "Line $it" })}]"
        launch()
        openWaves()
        click("body-more")
        waitFor("postScreen")
    }

    /**
     * Tester report "in Waves no option to fix typos or delete comments": own waves carry RN commentView's footer
     * Edit pencil, and the Delete trash while the wave has no votes and no replies; others' waves carry neither.
     */
    @Test
    fun ownWavesShowEditAndDeleteInTheFooterAndDeleteConfirmsThenBroadcasts() {
        fun own(permlink: String, votes: Int, children: Int) =
            """{"id":1,"author":"tester","permlink":"$permlink","title":"","body":"Wave with a tpyo $permlink","json_metadata":{"app":"ecency/4.0.0-mobile","tags":["waves"]},
               "timestamp":"2026-10-06T11:00:00+00:00","pending_payout_value":"0.000 HBD","net_votes":$votes,"children":$children,"host":"ecency.waves","_cursor":"c-$permlink"}"""
        feedOverride = "[${own("fresh", 0, 0)},${own("voted", 3, 0)},${row("alice", "w1")}]"
        node.signIn()
        launch()
        waitFor("bottomTab:WAVES")
        compose.onNodeWithTag("bottomTab:WAVES").performClick()
        waitFor("wave:tester/fresh")
        fun inWave(wave: String, tag: String) = compose.onAllNodes(hasTestTag(tag) and hasAnyAncestor(hasTestTag(wave))).fetchSemanticsNodes().isNotEmpty()
        assertTrue(inWave("wave:tester/fresh", "wave:edit") && inWave("wave:tester/fresh", "wave:delete-post"))
        assertTrue(inWave("wave:tester/voted", "wave:edit") && !inWave("wave:tester/voted", "wave:delete-post"))
        assertFalse(inWave("wave:alice/w1", "wave:edit") || inWave("wave:alice/w1", "wave:delete-post"))
        // icon buttons with a label and a role
        compose.onAllNodes(hasTestTag("wave:delete-post") and hasAnyAncestor(hasTestTag("wave:tester/fresh")))[0]
            .assert(androidx.compose.ui.test.hasContentDescription(com.ecency.core.l10n.L.post.a11yDelete))
            .assert(androidx.compose.ui.test.SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.Role, androidx.compose.ui.semantics.Role.Button))
        // Delete asks first (the menu's confirmation), then broadcasts delete_comment and the wave leaves the list
        compose.onAllNodes(hasTestTag("wave:delete-post") and hasAnyAncestor(hasTestTag("wave:tester/fresh")))[0].performClick()
        waitFor("confirm")
        assertTrue(node.broadcasts().isEmpty())
        click("confirm")
        pump { node.broadcasts().isNotEmpty() }
        val tx = node.broadcasts().single()
        assertTrue(tx, "delete_comment" in tx && "\"permlink\":\"fresh\"" in tx)
        waitGone("wave:tester/fresh")
        // Edit opens the wave in the editor
        compose.onAllNodes(hasTestTag("wave:edit") and hasAnyAncestor(hasTestTag("wave:tester/voted")))[0].performClick()
        waitFor("editor")
    }

    @Test
    fun aWaveWithAPollShowsThePollInTheList() {
        // RN's comment view draws a wave's poll in the list, not only in its thread
        val poll = ""","content_type":"poll","question":"Dictation assist","choices":["Yes","No"],""" +
            """"end_time":4102444800,"version":1.1"""
        feedOverride = "[${row("alice", "w1", body = "Do you dictate?", meta = poll)},${row("bob", "w2")}]"
        launch()
        openWaves()
        waitFor("poll")
        fun pollsIn(wave: String) = compose.onAllNodes(hasTestTag("poll") and hasAnyAncestor(hasTestTag(wave)))
            .fetchSemanticsNodes().size
        assertEquals(1, pollsIn("wave:alice/w1"))
        assertEquals("a wave without a poll has none", 0, pollsIn("wave:bob/w2"))
    }

    /** #3787: a wave with several images in a row shows them as one swipeable set (RN wave-image-grid), not stacked. */
    @Test
    fun aWaveWithSeveralImagesShowsThemAsOneSwipeableSet() {
        val images = "![a](https://images.ecency.com/DQmA/a.png)\\n\\n![b](https://images.ecency.com/DQmB/b.png)\\n\\n![c](https://images.ecency.com/DQmC/c.png)"
        feedOverride = "[" + row("alice", "w1", body = "Three pictures\\n\\n$images") + "," + row("bob", "w2") + "]"
        launch()
        openWaves()
        waitFor("wave:alice/w1")
        compose.await("the image set") { compose.onAllNodes(hasTestTag("imageSet") and hasAnyAncestor(hasTestTag("wave:alice/w1")), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        assertTrue("one set, not three stacked images", compose.onAllNodes(hasTestTag("imageSet"), useUnmergedTree = true).fetchSemanticsNodes().size == 1)
    }

    @Test
    fun aWaveFlaggedExplicitIsCoveredUnderWarnWithReadableTextAndAPerWaveReveal() {
        // RN #3586: "always warn" (the default) keeps the flagged wave, text readable, media covered
        val image = "![pic](https://images.ecency.com/DQmFlagged/pic.png)"
        feedOverride = "[" + row("alice", "w1", body = "Readable words $image").dropLast(1) + ""","nsfw":true}""" + "," + row("bob", "w2") + "]"
        launch()
        openWaves()
        waitFor("wave:nsfw")
        assertTrue("the text renders", exists("wave:body"))
        assertTrue("the image is a placeholder", compose.onAllNodes(hasTestTag("image-hidden") and hasAnyAncestor(hasTestTag("wave:alice/w1"))).fetchSemanticsNodes().isNotEmpty())
        // review L8: its thread keeps the media covered, with its own reveal
        // the body's own click (a tap at its centre would land on the image placeholder, which reveals that image)
        compose.onAllNodes(hasTestTag("wave:body") and hasAnyAncestor(hasTestTag("wave:alice/w1")))[0].performSemanticsAction(SemanticsActions.OnClick)
        waitFor("postNsfwReveal")
        compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        waitFor("wave:nsfw")
        // a reveal in the thread uncovers the row too (delta review 1)
        compose.onAllNodes(hasTestTag("wave:body") and hasAnyAncestor(hasTestTag("wave:alice/w1")))[0].performSemanticsAction(SemanticsActions.OnClick)
        waitFor("postNsfwReveal")
        click("postNsfwReveal")
        waitGone("postNsfwReveal")
        compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        waitFor("wave:alice/w1")
        assertFalse("revealed in the thread: the row is uncovered", exists("wave:nsfw"))
        assertTrue(
            "revealed: the placeholder is gone",
            compose.onAllNodes(hasTestTag("image-hidden") and hasAnyAncestor(hasTestTag("wave:alice/w1"))).fetchSemanticsNodes().isEmpty(),
        )
    }

    @Test
    fun aWaveFlaggedExplicitIsLeftOutUnderHide() {
        feedOverride = "[" + row("alice", "w1").dropLast(1) + ""","nsfw":true}""" + "," + row("bob", "w2") + "]"
        env.prefs.putString(com.ecency.core.app.NsfwMode.PREFS_KEY, com.ecency.core.app.NsfwMode.HIDE.value)
        launch()
        waitFor("bottomTab:WAVES")
        compose.onNodeWithTag("bottomTab:WAVES").performClick()
        waitFor("wave:bob/w2")
        assertFalse(exists("wave:alice/w1"))
    }

    @Test
    fun signedOutFollowingAndComposeAskToLogIn() {
        launch()
        openWaves()
        click("waves:tab:following")
        waitFor("login")
        compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        waitFor("wave:alice/w1")
        click("createFab")
        waitFor("login")
        assertFalse(exists("waveComposer"))
    }

    @Test
    fun aSignedInReaderSeesTheirFollowingTab() {
        node.signIn()
        launch()
        openWaves()
        click("waves:tab:following")
        waitFor("wave:friend/f1")
        assertTrue(wavesRequests.any { it.endsWith("following=tester&observer=tester") })
    }

    @Test
    fun theComposerOffersDictationAiAssistAndTheClipboardChip() {
        node.signIn()
        // an image in the clipboard (only its description is read for the chip)
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        clipboard.setPrimaryClip(android.content.ClipData("img", arrayOf("image/png"), android.content.ClipData.Item(android.net.Uri.parse("content://fake/clip.png"))))
        launch()
        openWaves()
        click("createFab")
        waitFor("waveComposer")
        waitFor("waveClipboardChip")
        click("waveClipboardClose")
        pump { !exists("waveClipboardChip") }
        assertTrue(exists("waveDictate"))
        // RN supportedActions for a wave: improve, grammar and summary only
        click("waveAiAssist")
        pump { exists("aiAction:improve") }
        assertTrue(exists("aiAction:summarize") && exists("aiAction:check_grammar"))
        assertFalse(exists("aiAction:generate_title"))
        assertFalse(exists("aiAction:suggest_tags"))
    }

    @Test
    fun publishingAWaveBroadcastsUnderTheContainerAndShowsItOnTop() {
        node.signIn()
        launch()
        openWaves()
        click("createFab")
        waitFor("waveComposer")
        // an empty composer: PUBLISH is off
        compose.onNodeWithTag("wavePublish").assertIsNotEnabled()
        compose.onNodeWithTag("waveText").performTextInput("Hi")
        waitFor("waveShortHint")
        compose.onNodeWithTag("wavePublish").assertIsEnabled()
        // icons, as RN's quick post and iOS (owner 11-13), named for TalkBack
        for ((tag, name) in listOf(
            "waveAttach" to com.ecency.core.app.UiCopy.ATTACH_IMAGE, "wavePoll" to com.ecency.core.app.WaveComposeCopy.ADD_POLL,
            "waveVideoButton" to com.ecency.core.app.WaveComposeCopy.ADD_VIDEO, "waveDictate" to com.ecency.core.app.WaveComposeCopy.DICTATE,
            "waveAiAssist" to com.ecency.core.app.WaveComposeCopy.AI_ASSIST,
        )) assertIconNamed(tag, name)
        // the text fills the sheet down to the hint and the toolbar: no empty stripe above the toolbar
        val dp = compose.density.density
        val textBox = compose.onNodeWithTag("waveText").fetchSemanticsNode().boundsInRoot
        val hint = compose.onNodeWithTag("waveShortHint").fetchSemanticsNode().boundsInRoot
        val toolbar = compose.onNodeWithTag("waveAttach").fetchSemanticsNode().boundsInRoot
        val sheet = compose.onNodeWithTag("waveComposer").fetchSemanticsNode().boundsInRoot
        assertTrue("the text grows to fill the sheet", textBox.height > 200 * dp)
        assertTrue("the hint follows the text", hint.top - textBox.bottom < 16 * dp)
        assertTrue("the toolbar follows the hint", toolbar.top - hint.bottom < 24 * dp)
        assertTrue("the toolbar closes the sheet", sheet.bottom - toolbar.bottom < 24 * dp)
        compose.onNodeWithTag("waveText").performTextReplacement("x".repeat(251))
        compose.waitForIdle()
        compose.onNodeWithTag("wavePublish").assertIsNotEnabled()
        compose.onNodeWithTag("waveText").performTextReplacement("A wave from the native app, long enough to count")
        compose.waitForIdle()
        assertFalse(exists("waveShortHint"))
        compose.onNodeWithTag("wavePublish").assertIsEnabled()
        click("wavePublish")
        val composer = env.waves.composer()
        try {
            pump { node.broadcasts().isNotEmpty() || composer.current.error != null }
        } catch (e: AssertionError) {
            throw AssertionError("no broadcast: ${composer.current} sent=${node.sent.takeLast(4).map { it.take(120) }}")
        }
        assertEquals(null, composer.current.error)
        val tx = node.broadcasts().single()
        assertTrue(tx, "\"parent_author\":\"ecency.waves\"" in tx && "\"parent_permlink\":\"waves-20261006\"" in tx && "\"permlink\":\"wave-" in tx)
        assertTrue(tx, "\\\"type\\\":\\\"wave\\\"" in tx)
        pump { !exists("waveComposer") }
        pump { exists("wave:local") }
    }

    @Test
    fun aVideoInTheComposerShowsAsAttachedGoesIntoTheWaveAndComesOffOnATap() {
        node.signIn()
        launch()
        openWaves()
        click("createFab")
        waitFor("waveComposer")
        // RN: the video button opens the uploader (the editor's sheet over the composer's own upload model)
        click("waveVideoButton")
        waitFor("videoSheet")
        assertTrue(exists("videoChoose"))
        // RN "Record Video"; this host has no camera launcher, which is said
        click("videoRecord")
        waitFor("videoSheetNotice")
        click("videoClose")
        pump { !exists("videoSheet") }
        val composer = env.waves.composer()
        val embed = "https://play.3speak.tv/embed?v=tester/vid123"
        compose.runOnUiThread { composer.setVideoEmbed(embed) }
        waitFor("waveVideo")
        compose.onNodeWithTag("waveVideoButton").assertIsNotEnabled()
        // a tap on "Video attached" takes it off again
        click("waveVideo")
        pump { !exists("waveVideo") }
        compose.onNodeWithTag("waveVideoButton").assertIsEnabled()
        compose.runOnUiThread { composer.setVideoEmbed(embed) }
        waitFor("waveVideo")
        compose.onNodeWithTag("waveText").performTextInput("A short for the native app")
        click("wavePublish")
        pump { node.broadcasts().isNotEmpty() || composer.current.error != null }
        assertEquals(null, composer.current.error)
        val tx = node.broadcasts().single()
        assertTrue(tx, "A short for the native app\\n\\n$embed" in tx)
        assertTrue(tx, "comment_options" in tx && "threespeakfund" in tx)
        pump { !exists("waveComposer") }
    }

    @Test
    fun aWaveRefusedForTheMissingPostingAuthorityOffersTheGrantAndASkipKeepsTheDraft() {
        // a HiveSigner account: its waves go out with the token, which HiveSigner refuses without ecency.app's authority
        val vault = com.ecency.core.secure.KeyVault(node.store)
        vault.save(com.ecency.core.secure.VaultAccount("tester", com.ecency.core.secure.AuthType.HIVE_SIGNER, accessToken = "access-tester"))
        vault.setCurrentUsername("tester")
        var refused = 0
        node.auth.rest = { r ->
            if (r.url.endsWith("/api/broadcast")) {
                refused++
                HttpResult(401, """{"error":"unauthorized_client","error_description":"The app @ecency.app doesn't have permission to broadcast for @tester"}""")
            } else {
                null
            }
        }
        launch()
        openWaves()
        click("createFab")
        waitFor("waveComposer")
        compose.onNodeWithTag("waveText").performTextInput("A wave that HiveSigner will not take yet")
        click("wavePublish")
        // RN: "Enable Faster Posting", not the raw error
        waitFor("authorityPrompt")
        assertFalse(exists("waveError"))
        click("authoritySkip")
        pump { !exists("authorityPrompt") }
        assertTrue(exists("waveComposer"))
        assertEquals("A wave that HiveSigner will not take yet", env.waves.composer().current.text)
        assertEquals(null, env.waves.composer().current.error)
        assertEquals(1, refused)
        assertTrue(node.broadcasts().isEmpty())
    }

    @Test
    fun theComposerClosesWhenTheAccountChanges() {
        node.signIn()
        launch()
        openWaves()
        click("createFab")
        waitFor("waveComposer")
        compose.onNodeWithTag("waveText").performTextInput("Written as tester, never to be sent by anyone else")
        @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
        kotlinx.coroutines.GlobalScope.launch(kotlinx.coroutines.Dispatchers.Main) { env.session.signOut() }
        pump { !exists("waveComposer") && env.session.current.username == null }
        assertTrue(node.broadcasts().isEmpty())
        // the next composer (after signing in again) starts empty
        assertEquals("", env.waves.composer().current.text)
    }

    @Test
    fun aShareLinkOpensTheComposerAfterLoginAndNeverReplacesADraft() {
        launch()
        openWaves()
        // signed out: the reader is sent to log in, the text waits
        compose.runOnUiThread { env.waves.openLink("https://ecency.com/waves?text=Shared%20from%20a%20link") }
        waitFor("login")
        assertEquals("Shared from a link", env.waves.pendingComposeText)
        assertFalse(exists("waveComposer"))
        // signed in: the composer opens with it
        node.signIn()
        compose.runOnUiThread { env.session.start() }
        pump { env.session.current.username == "tester" }
        compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        pump { exists("waveComposer") }
        assertEquals("Shared from a link", env.waves.composer().current.text)
        // another link while that draft is there: its text goes after it
        compose.runOnUiThread { env.waves.openLink("https://ecency.com/waves?text=Second") }
        pump { env.waves.pendingComposeText == null }
        assertEquals("Shared from a link\n\nSecond", env.waves.composer().current.text)
    }

    @Test
    fun aClosingPlayerNeverWipesWebDataUnderALiveHiveSignerPage() {
        var wipes = 0
        assertTrue(com.ecency.app.ui.WebData.wipeAfterPlayer { wipes++ })
        com.ecency.app.ui.WebData.authViews.incrementAndGet()
        try {
            assertFalse(com.ecency.app.ui.WebData.wipeAfterPlayer { wipes++ })
        } finally {
            com.ecency.app.ui.WebData.authViews.decrementAndGet()
        }
        assertTrue(com.ecency.app.ui.WebData.wipeAfterPlayer { wipes++ })
        assertEquals(2, wipes)
    }

    @Test
    fun aTappedSourceBecomesATabAndUnpinningReturnsToForYou() {
        launch()
        openWaves()
        click("waves:add")
        waitFor("waves:picker")
        waitFor("waves:trending:art")
        click("waves:source:leothreads")
        click("waves:trending:art")
        waitFor("waves:tab:container:leothreads")
        waitFor("waves:tab:tag:art")
        waitFor("waves:pinned:art")
        assertEquals("art", env.prefs.getString(com.ecency.core.app.WavesTabsModel.TAGS_KEY))
        click("waves:pinned:art")
        waitGone("waves:tab:tag:art")
    }

    @Test
    fun onlyTheReelInViewHasAPlayerAndItGoesWhenTheTabOrTheAppLeaves() {
        env.prefs.putString(com.ecency.core.app.WavesTabsModel.CONTAINERS_KEY, "shorts")
        launch()
        openWaves()
        click("waves:tab:container:shorts")
        waitFor("reel:carol/s1")
        compose.await("playing.isNotEmpty()") { playing.isNotEmpty() }
        assertEquals(listOf("https://play.3speak.tv/hls?u=v-s1"), playing.toList())
        assertFalse("no compose button over the reels", exists("createFab"))
        // the app goes to the background: nothing keeps playing
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        compose.await("playing.isEmpty()") { playing.isEmpty() }
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.await("playing.size == 1") { playing.size == 1 }
        // another waves tab: the reels leave the screen and the player with them
        click("waves:tab:for-you")
        waitFor("wave:alice/w1")
        compose.await("playing.isEmpty()") { playing.isEmpty() }
        assertEquals(1, wavesRequests.count { "api/embed" in it })
    }

    private fun reelPages() = wavesRequests.count { "/waves/shorts" in it }

    private fun openReels() {
        env.prefs.putString(com.ecency.core.app.WavesTabsModel.CONTAINERS_KEY, "shorts")
        launch()
        openWaves()
        click("waves:tab:container:shorts")
        waitFor("reel:carol/s1")
    }

    private fun nextReel() {
        val before = playing.toList()
        compose.onNodeWithTag("shorts").performTouchInput { swipeUp() }
        compose.await("another page is in view") { playing.toList() != before }
    }

    /** The next reels did not load: a page after the last one says so, aloud too, and nothing plays on it. */
    private fun openReelsUpToRetry() {
        nextReels = HttpResult(400, "")
        // where failures are reported, the screen shows the report's code
        env.crashReporter = object : com.ecency.core.app.CrashReporter {
            override fun capture(report: com.ecency.core.app.CrashReport) {}
            override fun breadcrumb(category: String, message: String, data: Map<String, String>) {}
        }
        openReels()
        nextReel()
        compose.await("the second reel plays") { playing.toList() == listOf("https://play.3speak.tv/hls?u=v-s2") }
        nextReel()
        waitFor("retry")
        val why = compose.onNode(hasText("Error code", substring = true))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)).fetchSemanticsNode().boundsInRoot
        val button = compose.onNodeWithTag("retry").assert(hasText("Try again")).fetchSemanticsNode().boundsInRoot
        val page = compose.onNodeWithTag("shorts").fetchSemanticsNode().boundsInRoot
        with(compose.density) {
            assertTrue("$why keeps away from the edges of $page", why.left - page.left >= 16.dp.toPx() && page.right - why.right >= 16.dp.toPx())
            assertTrue("a gap between $why and $button", button.top - why.bottom >= 8.dp.toPx())
        }
        compose.await("nothing plays") { playing.isEmpty() }
        assertEquals(2, reelPages())
    }

    @Test
    fun retryBringsTheNextReelsInItsPlace() {
        openReelsUpToRetry()
        nextReels = HttpResult(200, "[${row("erin", "s3", video = true)}]")
        click("retry")
        waitFor("reel:erin/s3")
        compose.await("the next reel plays") { playing.toList() == listOf("https://play.3speak.tv/hls?u=v-s3") }
        assertEquals(3, reelPages())
        assertFalse(exists("retry"))
    }

    /** Of a page may be left nothing to show (muted authors, bots): the one after it is asked for at once. */
    @Test
    fun aPageWithoutReelsIsFollowedByTheNextOne() {
        nextReels = HttpResult(200, noReels(21..40).joinToString(",", "[", "]"))
        openReels()
        compose.await("the page after it") { reelPages() == 3 }
        repeat(2) { nextReel() }
        compose.await("its reel plays") { playing.toList() == listOf("https://play.3speak.tv/hls?u=v-s4") }
        assertEquals("nothing is asked for past the end", 3, reelPages())
    }

    /** Only a reel or two came and the next ones did not load: a pull to refresh asks for them again too. */
    @Test
    fun aRefreshAsksForTheNextReelsAgain() {
        openReelsUpToRetry()
        fun back() = compose.onNodeWithTag("shorts").performTouchInput { swipeDown() }
        for (reel in listOf("v-s2", "v-s1")) {
            back()
            compose.await("$reel plays") { playing.toList() == listOf("https://play.3speak.tv/hls?u=$reel") }
        }
        nextReels = HttpResult(200, "[${row("erin", "s3", video = true)}]")
        back()
        compose.await("the first page, then the next one") { reelPages() == 4 }
        repeat(2) { nextReel() }
        compose.await("the next reel plays") { playing.toList() == listOf("https://play.3speak.tv/hls?u=v-s3") }
    }

    /** The answer comes before the screen drew that it refreshes: what it asks for after a refresh does not depend on that. */
    @Test
    fun aRefreshThatIsAnsweredAtOnceAsksForTheNextReelsToo() {
        nextReels = HttpResult(400, "")
        val model = env.wavesTabsModel().shorts()
        compose.setContent {
            EcencyTheme(dark = false) {
                CompositionLocalProvider(LocalReelPlayer provides fakePlayer) { ShortsReels(env, model, FeedActions({}, {}, {}, {}), onReply = {}) }
            }
        }
        compose.await("the next reels did not load") { model.current.error != null && !model.current.isLoadingMore }
        compose.waitForIdle()
        assertEquals(2, reelPages())
        nextReels = HttpResult(200, "[${row("erin", "s3", video = true)}]")
        compose.mainClock.autoAdvance = false
        compose.runOnUiThread { model.refresh() }
        compose.await("the first page is there again") { !model.current.isRefreshing }
        assertEquals(3, reelPages())
        compose.mainClock.autoAdvance = true
        compose.await("the next page is asked for", boundMillis = 20_000) { reelPages() == 4 }
    }

    @Test
    fun withoutMoreReelsTheLastOneIsInViewAgain() {
        openReelsUpToRetry()
        nextReels = HttpResult(200, "[]")
        click("retry")
        compose.await("the last reel plays") { playing.toList() == listOf("https://play.3speak.tv/hls?u=v-s2") }
        assertFalse(exists("retry"))
    }

    /** RN: a tap on the tab that is open goes to its newest wave. */
    @Test
    fun aSecondTapOnAWavesTabGoesToItsTop() {
        feedOverride = (listOf(row("alice", "w1")) + (2..18).map { row("bob", "w$it") }).joinToString(",", "[", "]")
        launch()
        openWaves()
        compose.onNodeWithTag("wavesList").performTouchInput { repeat(3) { swipeUp() } }
        compose.await("the first wave is out of view") { !exists("wave:alice/w1") }
        click("waves:tab:for-you")
        compose.await("the first wave is in view again", boundMillis = 15_000) { exists("wave:alice/w1") }
    }

    /** The reels stay where they were while another screen shows; a tap on their open tab goes to the first one. */
    @Test
    fun theReelsKeepTheirPlaceUntilTheirTabIsTappedAgain() {
        openReels()
        nextReel()
        compose.await("the second reel plays") { playing.toList() == listOf("https://play.3speak.tv/hls?u=v-s2") }
        click("waves:tab:for-you")
        waitFor("wave:alice/w1")
        click("waves:tab:container:shorts")
        waitFor("shorts")
        compose.await("the second reel plays again", boundMillis = 15_000) { playing.toList() == listOf("https://play.3speak.tv/hls?u=v-s2") }
        click("waves:tab:container:shorts")
        compose.await("the first reel plays", boundMillis = 15_000) { playing.toList() == listOf("https://play.3speak.tv/hls?u=v-s1") }
        // that tap was for then: leaving and coming back keeps the place as before
        nextReel()
        compose.await("the second reel plays") { playing.toList() == listOf("https://play.3speak.tv/hls?u=v-s2") }
        compose.onNodeWithTag("bottomTab:FEED").performClick()
        compose.await("nothing plays") { playing.isEmpty() }
        compose.onNodeWithTag("bottomTab:WAVES").performClick()
        compose.await("the second reel plays again", boundMillis = 15_000) { playing.toList() == listOf("https://play.3speak.tv/hls?u=v-s2") }
    }

    /** "Always warn", the default: a reel its author marked as explicit shows neither picture nor video until it is tapped. */
    @Test
    fun anExplicitReelIsCoveredUntilItIsTapped() {
        firstReel = ""","nsfw":true"""
        openReels()
        waitFor("reel:nsfw")
        compose.waitForIdle()
        assertTrue(playing.isEmpty())
        assertEquals("no stream is asked for", 0, wavesRequests.count { "api/embed" in it })
        assertTrue("who it is from shows", exists("reel:author"))
        compose.onNodeWithTag("reel:nsfw").assert(hasText(com.ecency.core.app.UiCopy.NSFW_TAP_TO_REVEAL)).performClick()
        compose.await("the reel plays") { playing.toList() == listOf("https://play.3speak.tv/hls?u=v-s1") }
        assertFalse(exists("reel:nsfw"))
    }

    private fun views(root: android.view.View): Sequence<android.view.View> = sequence {
        yield(root)
        if (root is android.view.ViewGroup) for (i in 0 until root.childCount) yieldAll(views(root.getChildAt(i)))
    }

    /** As the app's other players: the sound of others gives way, unless the reel is silent, and pulled out headphones pause it. */
    @Test
    fun aReelMindsTheSoundOfOthersAndKeepsTheScreenOnWhileItPlays() {
        var muted by androidx.compose.runtime.mutableStateOf(true)
        compose.setContent { EcencyTheme(dark = false) { LocalReelPlayer.current.Play("https://reels.example/one.m3u8", muted, {}, Modifier) } }
        val audio = org.robolectric.Shadows.shadowOf(compose.activity.getSystemService(android.media.AudioManager::class.java))
        fun view() = views(compose.activity.window.decorView).filterIsInstance<androidx.media3.ui.PlayerView>().single()
        compose.await("the player is there") { views(compose.activity.window.decorView).any { it is androidx.media3.ui.PlayerView } }
        val player = view().player!!
        assertEquals(androidx.media3.common.C.USAGE_MEDIA, player.audioAttributes.usage)
        assertEquals(androidx.media3.common.C.AUDIO_CONTENT_TYPE_MOVIE, player.audioAttributes.contentType)
        assertTrue("the screen stays on", view().keepScreenOn)
        compose.waitForIdle()
        assertEquals("a silent reel leaves the sound of others alone", null, audio.lastAudioFocusRequest)
        compose.runOnUiThread { muted = false }
        compose.await("it asks for the sound", boundMillis = 15_000) { audio.lastAudioFocusRequest != null }
        // the headphones are pulled out
        compose.activity.sendBroadcast(android.content.Intent(android.media.AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        compose.await("it pauses", boundMillis = 15_000) { !player.playWhenReady }
        waitFor("reel:resume")
        assertFalse("and the screen may go off", view().keepScreenOn)
        click("reel:resume")
        compose.await("it goes on") { player.playWhenReady && view().keepScreenOn }
        assertFalse(exists("reel:resume"))
    }

    // ---- the system ends the app while a wave is being written ----

    private var reader = androidx.compose.runtime.mutableStateOf<String?>(null)

    /** Its stack entry and account are remembered, not saved: a new process starts without them. */
    @Composable
    private fun WavesTab() = EcencyTheme(dark = false) {
        val entry = androidx.compose.runtime.remember { com.ecency.app.ui.StackEntry(0, null) }
        reader = androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(null) }
        com.ecency.app.ui.WavesTabScreen(
            env, entry, reader.value, 0, FeedActions({}, {}, {}, {}),
            com.ecency.app.ui.WavesUi(com.ecency.app.render.PostActions(), login = {}, requireLogin = { it() }, push = {}),
        )
    }

    /** The screen in a new process: only what was saved with the activity is left, and the account is read a moment later. */
    private fun androidx.compose.ui.test.junit4.StateRestorationTester.inANewProcess() {
        val account = reader.value
        emulateSavedInstanceStateRestore()
        waitFor("wavesScreen")
        compose.waitForIdle()
        assertFalse("nobody is signed in yet", exists("waveComposer"))
        reader.value = account
    }

    @Test
    fun aWaveComposerThatWasOpenOpensAgainAfterTheSystemEndedTheApp() {
        node.signIn()
        env.session.start()
        compose.await("signed in") { env.session.current.username == "tester" }
        val app = androidx.compose.ui.test.junit4.StateRestorationTester(compose)
        app.setContent { WavesTab() }
        waitFor("createFab")
        reader.value = "tester"
        compose.waitForIdle()
        click("createFab")
        waitFor("waveComposer")
        app.inANewProcess()
        compose.await("the composer is open again", boundMillis = 15_000) { exists("waveComposer") }
        // closed by its writer: it stays closed
        click("waveClose")
        waitGone("waveComposer")
        app.inANewProcess()
        waitFor("createFab")
        compose.waitForIdle()
        assertFalse(exists("waveComposer"))
        // open while another account comes back: not theirs
        click("createFab")
        waitFor("waveComposer")
        reader.value = "someone"
        waitGone("waveComposer")
    }

    /** The camera app often pushes this one out of memory: the photo it took is in the wave all the same. */
    @Test
    fun aPhotoTakenForAWaveArrivesInANewProcess() {
        node.signIn()
        env.imageHost = "https://images.example"
        env.imageTransport = com.ecency.core.api.ecency.ImageUploadTransport { _, _, _, _ -> HttpResult(200, """{"url":"https://images.example/DQm/photo.jpg"}""") }
        com.ecency.core.app.WaveUploadAttacher.install(env)
        env.session.start()
        compose.await("signed in") { env.session.current.username == "tester" }
        val context = compose.activity.applicationContext as android.app.Application
        org.robolectric.Shadows.shadowOf(context).grantPermissions(android.Manifest.permission.CAMERA)
        val app = androidx.compose.ui.test.junit4.StateRestorationTester(compose)
        app.setContent { WavesTab() }
        waitFor("createFab")
        reader.value = "tester"
        compose.waitForIdle()
        click("createFab")
        waitFor("waveComposer")
        compose.runOnUiThread { env.waves.composer().attach(com.ecency.core.app.WaveImageSource.CAMERA) }
        val activity = org.robolectric.Shadows.shadowOf(compose.activity)
        var camera: android.content.Intent? = null
        compose.await("the camera opens") { camera = camera ?: activity.nextStartedActivityForResult?.intent; camera != null }
        val photo = EditorImages.captureFile(context, androidx.core.content.IntentCompat.getParcelableExtra(camera!!, android.provider.MediaStore.EXTRA_OUTPUT, android.net.Uri::class.java)!!)!!
        photo.parentFile!!.mkdirs()
        photo.outputStream().use { android.graphics.Bitmap.createBitmap(160, 120, android.graphics.Bitmap.Config.ARGB_8888).compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, it) }
        app.inANewProcess()
        waitFor("waveComposer")
        compose.runOnUiThread { activity.receiveResult(camera, android.app.Activity.RESULT_OK, null) }
        compose.await("the photo is in the wave", boundMillis = 15_000) { env.waves.composer().current.imageUrl == "https://images.example/DQm/photo.jpg" }
        assertFalse("no copy stays in the camera's folder", photo.exists())
    }

    @Test
    fun theImageButtonOpensTheEditorsSheetWithTheGalleryInIt() {
        // one flow with the editor: the image button opens where an image comes from, then the account's uploads
        // (testers looked for a gallery on the composer: it is the sheet's "Uploaded images")
        node.signIn()
        launch()
        openWaves()
        click("createFab")
        waitFor("waveComposer")
        for (tag in listOf("waveCamera", "waveFiles", "waveUploads")) assertFalse("no $tag button", exists(tag))
        click("waveAttach")
        waitFor("uploadsSheet")
        for (tag in listOf("openGallery", "openFiles", "openCamera")) {
            assertTrue("the sheet has $tag", compose.onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        }
        assertTrue(compose.onAllNodes(hasText("Uploaded images", ignoreCase = true), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        assertFalse(exists("addToGallery"))
    }

    @Test
    @Config(qualifiers = "w360dp-h400dp", fontScale = 2f)
    fun atFontScale2OnAShortWindowTheWholeImageSheetScrollsIntoReach() {
        // the source tiles stack into rows at large font scales: the gallery under them must still be reachable
        node.auth.rest = { r -> if ("/private-api/images?" in r.url) HttpResult(200, "[]") else null }
        node.signIn()
        launch(fontScale = 2f)
        openWaves()
        click("createFab")
        waitFor("waveComposer")
        click("waveAttach")
        waitFor("galleryEmpty")
        compose.onNodeWithTag("galleryEmpty").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("openGallery").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun anEmptyOrFailedGallerySaysSo() {
        // a tester saw "no gallery": an empty grid under the title looked like nothing was there
        var answer = HttpResult(502, "")
        node.auth.rest = { r -> if ("/private-api/images?" in r.url) answer else null }
        node.signIn()
        launch()
        openWaves()
        click("createFab")
        waitFor("waveComposer")
        click("waveAttach")
        waitFor("uploadsSheet")
        waitFor("retry")
        assertFalse(exists("galleryEmpty"))
        answer = HttpResult(200, """{"data":[],"pagination":{"total":0,"limit":20,"offset":0,"has_next":false}}""")
        click("retry")
        waitFor("galleryEmpty")
        assertTrue(compose.onAllNodes(hasText("No Existing Uploads..."), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
    }

    @Test
    fun anImageFromTheUploadsGalleryIsTheWavesImage() {
        // RN quick post's UploadsGalleryModal (allowMultiple={false}): the account's uploaded images, one tap is the wave's image
        val gallery = "https://images.ecency.com/DQmGallery/funny.gif"
        node.auth.rest = { r ->
            if ("/private-api/images?" in r.url) HttpResult(200, """{"data":[{"_id":"i1","url":"$gallery","created":"2026-10-01"}],"pagination":{"total":1,"limit":20,"offset":0,"has_next":false}}""") else null
        }
        node.signIn()
        launch()
        openWaves()
        click("createFab")
        waitFor("waveComposer")
        click("waveAttach")
        waitFor("uploadsSheet")
        waitFor("galleryImage:$gallery")
        click("galleryImage:$gallery")
        waitFor("waveImage")
        waitGone("uploadsSheet")
        assertEquals(gallery, env.waves.composer().current.imageUrl)
        compose.onNodeWithTag("waveText").performTextInput("A wave with an old upload")
        click("wavePublish")
        pump { node.broadcasts().isNotEmpty() || env.waves.composer().current.error != null }
        val tx = node.broadcasts().single()
        assertTrue(tx, "A wave with an old upload\\n\\n ![]($gallery)" in tx)
    }

    /** An icon button: it draws no text, and TalkBack reads [name] (owner 11-13: icons, the words as labels). */
    private fun assertIconNamed(tag: String, name: String) {
        val node = compose.onNodeWithTag(tag).fetchSemanticsNode()
        assertTrue("$tag draws no text: ${node.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.Text)}", node.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.Text).isNullOrEmpty())
        assertEquals(tag, listOf(name), node.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.ContentDescription))
    }


    /**
     * Many pinned tags and the trending ones (a short window at a larger text size): the tag picker scrolls, so its
     * last chip stays reachable by a real tap.
     */
    @Test
    @Config(qualifiers = "w360dp-h400dp")
    fun withManyPinnedTagsThePickerScrollsToTheTrendingTags() {
        env.prefs.putString(com.ecency.core.app.WavesTabsModel.TAGS_KEY, (1..20).joinToString(",") { "pinnedtag$it" })
        launch(fontScale = 1.3f)
        openWaves()
        click("waves:add")
        waitFor("waves:picker")
        waitFor("waves:trending:art")
        compose.awaitScrolledTo("waves:trending:art").performClick()
        waitFor("waves:pinned:art")
    }

    /**
     * A window too short for the composer's rows (a small phone with the keyboard up, or a split window) at a larger
     * text size, with an image attached, the clipboard chip and the short content hint: the text keeps its least
     * height (120 dp) and the composer scrolls, so PUBLISH stays reachable by a real tap.
     */
    @Test
    @Config(qualifiers = "w360dp-h300dp")
    fun onAShortWindowTheComposerKeepsTheTextAndScrollsToPublish() {
        node.signIn()
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        clipboard.setPrimaryClip(android.content.ClipData("img", arrayOf("image/png"), android.content.ClipData.Item(android.net.Uri.parse("content://fake/clip.png"))))
        launch(fontScale = 1.3f)
        openWaves()
        click("createFab")
        waitFor("waveComposer")
        waitFor("waveClipboardChip")
        compose.runOnUiThread { env.waves.composer().pickUploaded("https://images.ecency.com/DQmShort/wave.png") }
        waitFor("waveImage")
        compose.onNodeWithTag("waveText").performTextInput("Hi")
        waitFor("waveShortHint")
        compose.waitForIdle()
        val text = compose.onNodeWithTag("waveText").fetchSemanticsNode().boundsInRoot
        assertTrue("the text keeps its least height: ${text.height / compose.density.density} dp", text.height >= 120 * compose.density.density - 0.5f)
        compose.awaitScrolledTo("wavePublish").performClick()
        pump { node.broadcasts().isNotEmpty() || env.waves.composer().current.error != null }
        assertTrue(node.broadcasts().single(), "Hi" in node.broadcasts().single())
    }
}
