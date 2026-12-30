package com.ecency.app

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.intercept.Interceptor
import coil3.request.ErrorResult
import coil3.request.ImageResult
import com.ecency.app.ui.NavigationViewModel
import com.ecency.app.ui.Navigator
import com.ecency.app.ui.OpenSheet
import com.ecency.core.api.rpc.HttpResult
import com.ecency.core.app.AppScreen
import com.ecency.core.app.DictationRecorder
import com.ecency.core.app.EditorModel
import com.ecency.core.app.NavState
import com.ecency.core.app.PostModel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Rotation keeps the back stack and its models; finishing the activity closes them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecreationTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val node = TestNode()

    @Before
    fun setUp() {
        // the length of a recording: the device's own steady clock stands still in these tests
        EcencyGraph.install(node.env(monotonic = { node.now }))
        acceptTerms()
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
    fun tearDown() {
        EcencyGraph.install(null)
        SingletonImageLoader.reset()
    }

    private fun exists(tag: String) = compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty()

    private fun navigator(scenario: ActivityScenario<MainActivity>): Navigator {
        var nav: Navigator? = null
        scenario.onActivity { nav = ViewModelProvider(it)[NavigationViewModel::class.java].navigator }
        return nav!!
    }

    @Test
    fun recreationKeepsTheStackAndItsModelsAndFinishingClosesThem() {
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        compose.await("exists(\"open:alice/trending-one\")") { exists("open:alice/trending-one") }
        compose.onAllNodes(hasTestTag("open:alice/trending-one"))[0].performClick()
        compose.await("exists(\"postTitle\")") { exists("postTitle") }
        val nav = navigator(scenario)
        val model = nav.top.peek<PostModel>("post")!!
        val requests = node.sent.size

        scenario.recreate() // rotation, dark mode, a foldable unfolding...
        compose.await("exists(\"postTitle\")") { exists("postTitle") }
        assertSame("the same navigator after recreation", nav, navigator(scenario))
        assertEquals(listOf(AppScreen.Post("alice", "trending-one")), nav.screens)
        assertSame("the same post model, not a new one", model, nav.top.peek<PostModel>("post"))
        assertFalse(model.watch {}.isClosed)
        assertEquals("nothing loaded again", requests, node.sent.size)

        scenario.close() // finished for good: onCleared
        assertTrue("every model closed with the activity", model.watch {}.isClosed)
    }

    /**
     * A window built again on the way back starts under the lock: no frame of the last screen.
     * Android builds it while the old one is still stopped, where [ActivityScenario.recreate] resumes the old one first.
     */
    @Test
    fun aWindowBuiltAgainAfterTheTimeAwayStartsLocked() {
        node.signIn()
        com.ecency.core.secure.PinLock(com.ecency.core.secure.KeyVault(node.store), com.ecency.core.secure.PinLock.DEFAULT_ITERATIONS).setPin("1234")
        var window = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).setup()
        waitFor("pinScreen")
        "1234".forEach { compose.onNodeWithTag("pinKey$it").performClick() }
        waitFor("open:alice/trending-one")

        /** Whether the content is hidden when the new window's content is set. */
        fun coveredAfter(millis: Long): Boolean {
            val state = android.os.Bundle()
            window.pause().stop().saveInstanceState(state)
            node.now += millis
            window.destroy()
            window = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).create(state)
            return EcencyGraph.current()!!.appLock.current.hidesContent
        }
        assertFalse("a short trip", coveredAfter(30_000))
        window.start().postCreate(null).resume().visible()
        waitFor("open:alice/trending-one")

        assertTrue("a long one", coveredAfter(70_000))
        window.start().postCreate(null).resume().visible()
        waitFor("pinScreen")
        assertFalse(exists("open:alice/trending-one"))
        window.pause().stop().destroy()
    }

    /** A microphone that records nothing. */
    private class Recorder : DictationRecorder {
        val events = mutableListOf<String>()
        private var clip: String? = null
        override fun hasPermission() = true
        override fun start(ownerTag: String): Boolean { events += "start"; return true }
        override fun stop(): String? { events += "stop"; clip = "one.m4a"; return clip }
        override fun cancel() { events += "cancel" }
        override fun read(path: String): ByteArray? = if (path == clip) "fake-audio".toByteArray() else null
        override fun delete(path: String) { if (path == clip) clip = null }
        override fun clipNames(): List<String> = listOfNotNull(clip)
    }

    private val recorder = Recorder()

    /** The app signed in, with a scripted Ecency API for the paid tools; [paid] is what reached it. */
    private fun launchSignedIn(paid: MutableList<String> = mutableListOf()): ActivityScenario<MainActivity> {
        node.signIn()
        node.auth.rest = { r ->
            when (r.url.substringAfter("/private-api/", "").substringBefore("?")) {
                "points" -> HttpResult(200, """{"points":"1,000.000","unclaimed_points":"0"}""")
                "ai-transcribe-price" -> HttpResult(200, """{"unit_seconds":30,"unit_cost":15,"free_remaining":0,"max_seconds":300}""")
                "ai-assist-price" -> HttpResult(200, """[{"action":"improve","cost":5,"free_remaining":0}]""")
                "ai-transcribe" -> HttpResult(200, """{"text":"Spoken words.","units":1,"cost":15}""").also { paid += "dictation" }
                "ai-assist" -> HttpResult(200, """{"action":"improve","output":"Text improved by the scripted assistant.","cost":5}""").also { paid += "assist" }
                else -> null
            }
        }
        EcencyGraph.current()!!.dictationRecorder = recorder
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        waitFor("open:alice/trending-one")
        return scenario
    }

    private fun waitFor(tag: String) = compose.await("exists(\"$tag\")") { exists(tag) }

    private fun settle() {
        compose.mainClock.advanceTimeBy(2_000)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        compose.waitForIdle()
    }

    /** A tap inside a sheet: its window takes no injected touches under Robolectric. */
    private fun tap(tag: String) {
        waitFor(tag)
        settle()
        compose.onAllNodes(hasTestTag(tag))[0].performSemanticsAction(SemanticsActions.OnClick)
        settle()
    }

    /** Records in the dictation sheet that is open, turns the tablet, and finds the same recording going on. */
    private fun recordsThroughARecreation(scenario: ActivityScenario<MainActivity>) {
        compose.await("the price") { compose.onAllNodes(hasText("15 Points per 30 seconds")).fetchSemanticsNodes().isNotEmpty() }
        tap("dictationMain")
        waitFor("dictationRecording")
        scenario.recreate() // a turned tablet, an unfolded phone, dark mode
        waitFor("dictationRecording")
        assertEquals("the recording goes on", listOf("start"), recorder.events)
        assertTrue(EcencyGraph.current()!!.dictationSessions.isRecording)
        node.now += 1_000
        tap("dictationMain")
    }

    private fun openEditor(scenario: ActivityScenario<MainActivity>): EditorModel {
        val nav = navigator(scenario)
        scenario.onActivity { nav.push(AppScreen.Editor()) }
        waitFor("editorBody")
        return nav.top.peek<EditorModel>("editor")!!
    }

    @Test
    fun aRecordingInTheEditorGoesOnThroughARecreation() {
        val scenario = launchSignedIn()
        val editor = openEditor(scenario)
        compose.onNodeWithTag("toolAiAssist").performScrollTo().performClick()
        tap("aiToolDictate")
        recordsThroughARecreation(scenario)
        compose.await("the transcript") { editor.current.body == "Spoken words." }
        scenario.close()
    }

    @Test
    fun aRecordingOverAWaveGoesOnThroughARecreation() {
        val scenario = launchSignedIn()
        waitFor("bottomTab:WAVES")
        compose.onNodeWithTag("bottomTab:WAVES").performClick()
        tap("createFab")
        tap("waveDictate")
        recordsThroughARecreation(scenario)
        compose.await("the transcript") { EcencyGraph.current()!!.waves.composer().current.text == "Spoken words." }
        assertTrue("the composer is there as it was", exists("waveComposer"))
        scenario.close()
    }

    @Test
    fun aRecordingOverAReplyGoesOnThroughARecreation() {
        val scenario = launchSignedIn()
        compose.onAllNodes(hasTestTag("open:alice/trending-one"))[0].performClick()
        waitFor("postActions")
        compose.onAllNodes(hasTestTag("postComments") and androidx.compose.ui.test.hasAnyAncestor(hasTestTag("postActions")))[0].performClick()
        tap("commentsReply")
        tap("replyDictate")
        recordsThroughARecreation(scenario)
        compose.await("the transcript") { compose.onAllNodes(hasTestTag("replyText") and hasText("Spoken words.")).fetchSemanticsNodes().isNotEmpty() }
        scenario.close()
    }

    /** What is typed in a sheet over the editor or a composer stays while the sheet is open, and only then. */
    @Test
    fun whatIsTypedInAnOpenSheetStaysThroughARecreation() {
        fun type(tag: String, text: String) {
            waitFor(tag)
            compose.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.SetText) { it(androidx.compose.ui.text.AnnotatedString(text)) }
            settle()
        }
        fun has(tag: String, text: String) = compose.await("$tag holds $text") { compose.onAllNodes(hasTestTag(tag) and hasText(text)).fetchSemanticsNodes().isNotEmpty() }
        val scenario = launchSignedIn()
        openEditor(scenario)
        compose.onNodeWithTag("toolLink").performScrollTo().performClick()
        type("linkUrl", "https://example.com/a")
        scenario.recreate()
        has("linkUrl", "https://example.com/a")
        tap("linkInsert")
        compose.onNodeWithTag("toolLink").performScrollTo().performClick()
        waitFor("linkUrl")
        assertFalse("the next one starts empty", compose.onAllNodes(hasTestTag("linkUrl") and hasText("https://example.com/a")).fetchSemanticsNodes().isNotEmpty())
        scenario.onActivity { navigator(scenario).top.peek<OpenSheet>("sheet")!!.close() }
        settle()
        compose.onNodeWithTag("toolSnippets").performScrollTo().performClick()
        tap("snippetAdd")
        type("snippetBody", "Greetings from here")
        scenario.recreate()
        has("snippetBody", "Greetings from here")
        scenario.onActivity { navigator(scenario).top.peek<OpenSheet>("sheet")!!.close() }
        settle()
        compose.onNodeWithTag("toolPoll").performScrollTo().performClick()
        type("pollQuestion", "Tea or coffee?")
        scenario.recreate()
        has("pollQuestion", "Tea or coffee?")
        scenario.close()
    }

    /** What is open over the whole app stays as it was, with what is chosen and typed in it. */
    @Test
    fun theSheetsOverTheAppStayThroughARecreation() {
        val scenario = launchSignedIn()
        fun open(tag: String, sheet: String) {
            compose.onAllNodes(hasTestTag(tag), useUnmergedTree = true)[0].performSemanticsAction(SemanticsActions.OnClick)
            waitFor(sheet)
            settle()
        }
        fun dismiss() {
            compose.onAllNodes(androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss))[0].performSemanticsAction(SemanticsActions.Dismiss)
            settle()
        }
        open("vote", "voteSheet")
        tap("votePreset:25")
        scenario.recreate()
        waitFor("voteSheet")
        compose.await("the chosen weight") { compose.onAllNodes(hasTestTag("votePercent") and hasText("25%")).fetchSemanticsNodes().isNotEmpty() }
        dismiss()
        compose.await("the vote sheet closed") { !exists("voteSheet") }

        open("tip", "tipSheet")
        compose.onNodeWithTag("tipAmount").performSemanticsAction(SemanticsActions.SetText) { it(androidx.compose.ui.text.AnnotatedString("1.5")) }
        settle()
        scenario.recreate()
        compose.await("the amount") { compose.onAllNodes(hasTestTag("tipAmount") and hasText("1.5")).fetchSemanticsNodes().isNotEmpty() }
        dismiss()
        compose.await("the tip sheet closed") { !exists("tipSheet") }

        open("options", "menu:copy")
        scenario.recreate()
        waitFor("menu:copy")
        tap("menu:cross-post")
        waitFor("crossPostMessage")
        compose.onNodeWithTag("crossPostMessage").performSemanticsAction(SemanticsActions.SetText) { it(androidx.compose.ui.text.AnnotatedString("Worth a read")) }
        settle()
        scenario.recreate()
        compose.await("the message") { compose.onAllNodes(hasTestTag("crossPostMessage") and hasText("Worth a read")).fetchSemanticsNodes().isNotEmpty() }
        assertTrue("nothing was sent", node.broadcasts().isEmpty())
        scenario.close()
    }

    /** Somebody works in the sheet in front, also when a turn of the phone or the app lock takes it away for a moment. */
    @Test
    fun aPromptThatOpensByItselfWaitsUntilTheOpenSheetIsClosed() {
        com.ecency.core.secure.PinLock(com.ecency.core.secure.KeyVault(node.store)).setPin("1234")
        node.signIn()
        fun unlock() {
            waitFor("pinScreen")
            "1234".forEach { compose.onAllNodes(hasTestTag("pinKey$it"))[0].performClick() }
        }
        fun dismiss() {
            compose.onAllNodes(androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss))[0].performSemanticsAction(SemanticsActions.Dismiss)
            settle()
        }
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        unlock()
        waitFor("open:alice/trending-one")
        val env = EcencyGraph.current()!!
        fun prompt() = env.rootPrompts.current.prompt
        compose.onAllNodes(hasTestTag("tip"), useUnmergedTree = true)[0].performSemanticsAction(SemanticsActions.OnClick)
        waitFor("tipSheet")
        settle()

        scenario.onActivity { env.digest.show("creator", "alice") }
        settle()
        assertEquals("over an open sheet", null, prompt())
        scenario.recreate()
        waitFor("tipSheet")
        settle()
        assertEquals("after a recreation", null, prompt())
        scenario.onActivity { env.appLock.lockIfEnabled() }
        unlock()
        waitFor("tipSheet")
        settle()
        assertEquals("after the lock", null, prompt())

        dismiss()
        waitFor("digestSheet")
        assertFalse(exists("tipSheet"))
        settle()
        dismiss()
        compose.await("the prompt is answered") { !exists("digestSheet") }
        settle()
        // no sheet is counted that is gone
        scenario.onActivity { env.digest.show("creator", "alice") }
        waitFor("digestSheet")
        scenario.close()
    }

    @Test
    fun aPaidAnswerIsStillOnScreenAfterARecreation() {
        val paid = mutableListOf<String>()
        val scenario = launchSignedIn(paid)
        val editor = openEditor(scenario)
        val text = "This body is long enough for every action of the writing assistant, since it has well over one hundred characters."
        scenario.onActivity { editor.setBody(text, com.ecency.core.editor.TextSelection(text.length)) }
        compose.onNodeWithTag("toolAiAssist").performScrollTo().performClick()
        tap("aiAction:improve")
        tap("aiSubmit")
        waitFor("aiResult")
        scenario.recreate()
        waitFor("aiResult")
        assertFalse("nothing happened to it, so nothing is explained", exists("aiNotice"))
        tap("aiApply")
        compose.await("applied") { editor.current.body == "Text improved by the scripted assistant." }
        assertEquals(listOf("assist"), paid)
        scenario.close()
    }

    @Test
    fun recreationKeepsAnUnlockedAppUnlocked() {
        node.signIn()
        com.ecency.core.secure.PinLock(com.ecency.core.secure.KeyVault(node.store)).setPin("1234")
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        compose.await("exists(\"pinScreen\")") { exists("pinScreen") }
        "1234".forEach { compose.onAllNodes(hasTestTag("pinKey$it"))[0].performClick() }
        compose.await("!exists(\"pinScreen\") && exists(\"open:alice/trending-one\")") { !exists("pinScreen") && exists("open:alice/trending-one") }

        scenario.recreate() // rotation: the environment and its lock model are process-wide
        compose.await("exists(\"open:alice/trending-one\")") { exists("open:alice/trending-one") }
        compose.waitForIdle()
        assertFalse("no PIN pad after a recreation", exists("pinScreen"))
        scenario.close()
    }
}
