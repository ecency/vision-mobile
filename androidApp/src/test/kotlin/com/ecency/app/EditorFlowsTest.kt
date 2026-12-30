package com.ecency.app

import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.performTextClearance
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.assertAny
import androidx.compose.ui.test.onChildren
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.intercept.Interceptor
import coil3.request.ErrorResult
import coil3.request.ImageResult
import com.ecency.app.ui.AppHost
import com.ecency.app.ui.EcencyApp
import com.ecency.app.ui.Navigator
import com.ecency.core.api.EcencyApi
import com.ecency.core.api.rpc.HttpResult
import com.ecency.core.api.rpc.RpcTransport
import com.ecency.core.app.AppDispatchers
import com.ecency.core.app.AppEnvironment
import com.ecency.core.app.AppScreen
import com.ecency.core.app.AuthServices
import com.ecency.core.app.InterimPostBodyRenderer
import com.ecency.core.app.RouteName
import com.ecency.core.auth.AuthHttp
import com.ecency.core.auth.AuthHttpRequest
import com.ecency.core.secure.KeyVault
import com.ecency.core.secure.KeyVaultAsync
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.Collections

/** Communities, search and explore against a scripted node (nothing on the network, nothing broadcast anywhere). */
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.text.TextRange
import com.ecency.app.ui.StackEntry
import com.ecency.core.api.ecency.ImageUploadTransport
import com.ecency.core.app.EditorModel
import com.ecency.core.app.InMemoryDraftStorage
import com.ecency.core.app.LocalDrafts
import com.ecency.core.app.PickedImage
import com.ecency.core.app.UploadsModel
import com.ecency.core.secure.AuthType
import com.ecency.core.secure.VaultAccount
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import org.junit.Assert.assertNull

/** The editor and the drafts screen against a scripted node, Ecency API and image host (nothing on the network). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class EditorFlowsTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val node = TestNode()
    private val api: MutableList<Pair<String, String>> = Collections.synchronizedList(mutableListOf())
    @Volatile private var apiDown = false
    @Volatile private var aiPricesDown = false
    private val storage = InMemoryDraftStorage()
    private val uploadGate = CompletableDeferred<Unit>()

    /** When above 0, the drafts list answers this many pages of 20 ("Draft 1" newest), by the request's offset. */
    @Volatile private var draftPages = 0

    /** The account's saved "Support Ecency" percent. */
    @Volatile private var supportPercent = 0

    /** Paged drafts that are templates, by number; and, when set, a gate the later pages wait on. */
    @Volatile private var templateDrafts: Set<Int> = emptySet()
    @Volatile private var laterDraftPages: CompletableDeferred<Unit>? = null

    private suspend fun pagedDrafts(path: String): HttpResult {
        val offset = Regex("offset=(\\d+)").find(path)!!.groupValues[1].toInt()
        if (offset > 0) laterDraftPages?.await()
        val total = draftPages * 20
        val rows = (offset + 1..minOf(offset + 20, total)).joinToString(",", "[", "]") {
            """{"_id":"p$it","title":"Draft $it","body":"b","tags":"t","modified":"2026-10-05T10:00:00.000Z","created":"2026-10-05T10:00:00.000Z","meta":${if (it in templateDrafts) """{"postTemplate":true,"templateName":"Template $it"}""" else "{}"}}"""
        }
        return HttpResult(200, """{"data":$rows,"pagination":{"total":$total,"limit":20,"offset":$offset,"has_next":${offset + 20 < total}}}""")
    }

    private val drafts = """[{"_id":"d1","title":"Saved draft","body":"draft body","tags":"ecency test","modified":"2026-10-05T10:00:00.000Z","created":"2026-10-05T10:00:00.000Z","meta":{"rewardType":"sp"}}]"""

    private val http = AuthHttp { request ->
        if (request.url.contains("/private-api/")) {
            val path = request.url.substringAfter("/private-api/")
            api += path to request.body.orEmpty()
            if (apiDown) return@AuthHttp HttpResult(503, "{}")
            fun wrapped(data: String) = HttpResult(200, """{"data":$data,"pagination":{"total":1,"limit":20,"offset":0,"has_next":false}}""")
            when {
                path.startsWith("drafts?") && draftPages > 0 -> pagedDrafts(path)
                path.startsWith("drafts?") -> wrapped(drafts)
                path == "drafts" -> HttpResult(200, drafts)
                path == "drafts-add" -> {
                    draftGate?.await()
                    HttpResult(200, """{"drafts":[{"_id":"d9","title":"t","body":"b","tags":"","modified":"2026-10-06T10:00:00.000Z","meta":{}}]}""")
                }
                path.startsWith("schedules?") -> wrapped("""[{"_id":"s1","title":"Later post","body":"b","permlink":"later","tags_arr":["a"],"schedule":"2026-11-01T10:00:00+00:00","status":1}]""")
                path.startsWith("images?") -> wrapped("""[{"_id":"i1","url":"https://images.example/one.jpg","created":"2026-10-01"}]""")
                path.startsWith("fragments?") -> wrapped("""[{"id":"f1","title":"Footer","body":"Thanks for reading!"}]""")
                path == "support-settings" -> HttpResult(200, """{"beneficiary_percent":$supportPercent,"curation_percent":0}""")
                path == "points" -> HttpResult(200, """{"points":"1,000.000","unclaimed_points":"0"}""")
                path == "ai-assist-price" && aiPricesDown -> HttpResult(502, "")
                path == "ai-assist-price" -> HttpResult(200, """[{"action":"improve","cost":5,"free_remaining":0},{"action":"suggest_tags","cost":2,"free_remaining":1}]""")
                path == "ai-generate-price" -> HttpResult(200, """{"prices":[{"aspect_ratio":"4:3","cost":150}],"power":[{"power":1,"multiplier":1},{"power":2,"multiplier":2}]}""")
                path == "ai-transcribe-price" -> HttpResult(200, """{"unit_seconds":30,"unit_cost":15,"free_remaining":0,"max_seconds":300}""")
                path == "ai-transcribe" -> {
                    transcribed += request.bytes!!.decodeToString()
                    transcribeGate?.await()
                    HttpResult(200, """{"text":"Spoken words.","units":1,"cost":15}""")
                }
                path == "ai-assist" || path == "ai-generate-image" -> {
                    paid += path to request.body.orEmpty()
                    synchronized(paidAnswers) { paidAnswers.removeFirstOrNull() }?.invoke()
                        ?: if (path == "ai-assist") HttpResult(200, """{"action":"improve","output":"Text improved by the scripted assistant.","cost":5}""")
                        else HttpResult(200, """{"url":"https://images.example/ai/generated.png","cost":150}""")
                }
                else -> HttpResult(200, "{}")
            }
        } else if ("/api/threespeak/" in request.url) {
            speakCalls += request.url.substringAfter("/api/threespeak/") to request.body.orEmpty()
            if (request.url.endsWith("/upload-token")) HttpResult(200, """{"token":"up-1","upload_url":"https://embed.3speak.tv/uploads","permlink":"vid123","embed_url":"https://play.3speak.tv/embed?v=tester/vid123"}""")
            else HttpResult(200, "{}")
        } else if (request.url.startsWith("https://embed.3speak.tv/")) {
            // a tus server in a few lines: creation, offset, pieces in order
            tusRequests += request
            when (request.method) {
                "POST" -> HttpResult(201, "", mapOf("location" to "/uploads/abc"))
                "HEAD" -> HttpResult(200, "", mapOf("upload-offset" to tusStored.get().toString()))
                "PATCH" -> if (request.headers["Upload-Offset"] != tusStored.get().toString()) HttpResult(409, "") else {
                    HttpResult(204, "", mapOf("upload-offset" to tusStored.addAndGet(request.bytes!!.size.toLong()).toString()))
                }
                else -> HttpResult(405, "")
            }
        } else if ("/api/newsletter/" in request.url) {
            digestCalls += request
            when (request.method) {
                "GET" -> HttpResult(200, """{"subscriptions":[]}""")
                "POST" -> HttpResult(200, """{"status":"pending_confirmation"}""")
                else -> HttpResult(200, "{}")
            }
        } else if (request.url.endsWith("/translate")) {
            translateAsked += request.body.orEmpty()
            val q = Json.parseToJsonElement(request.body!!).jsonObject["q"]!!.jsonPrimitive.content
            if (translateDown) HttpResult(500, "{}") else HttpResult(200, """{"translatedText":${kotlinx.serialization.json.JsonPrimitive("ES: $q")}}""")
        } else {
            node.auth.services.http.send(request)
        }
    }
    /** Requests that reached the scripted newsletter relay. */
    private val digestCalls: MutableList<com.ecency.core.auth.AuthHttpRequest> = Collections.synchronizedList(mutableListOf())

    /** Paid AI requests that reached the scripted API, and answers to give before the default one. */
    private val paid: MutableList<Pair<String, String>> = Collections.synchronizedList(mutableListOf())
    private val paidAnswers = ArrayDeque<() -> HttpResult>()

    private fun paidKeys() = paid.map { Json.parseToJsonElement(it.second).jsonObject["idempotency_key"]!!.jsonPrimitive.content }

    /** When set, a new draft is saved only once it completes. */
    @Volatile private var draftGate: CompletableDeferred<Unit>? = null

    /** When set, the scripted transcription answers only once it completes. */
    @Volatile private var transcribeGate: CompletableDeferred<Unit>? = null

    /** Multipart bodies that reached the scripted transcription endpoint. */
    private val transcribed: MutableList<String> = Collections.synchronizedList(mutableListOf())

    @Volatile private var clock = 1_791_288_000_000L

    /** A microphone that records nothing: no audio exists in these tests. */
    private val recorder = object : com.ecency.core.app.DictationRecorder {
        val events: MutableList<String> = Collections.synchronizedList(mutableListOf())
        @Volatile var clip: ByteArray? = null
        override fun hasPermission() = true
        override fun start(ownerTag: String): Boolean { events += "start"; return true }
        override fun stop(): String? { events += "stop"; clip = "fake-audio".toByteArray(); return "clip.m4a" }
        override fun cancel() { events += "cancel" }
        override fun read(path: String): ByteArray? = clip
        override fun delete(path: String) { clip = null }
        override fun clipNames(): List<String> = if (clip == null) emptyList() else listOf("clip.m4a")
    }

    private val speakCalls: MutableList<Pair<String, String>> = Collections.synchronizedList(mutableListOf())
    private val tusRequests: MutableList<AuthHttpRequest> = Collections.synchronizedList(mutableListOf())
    private val tusStored = java.util.concurrent.atomic.AtomicLong(0)

    private val translateAsked: MutableList<String> = Collections.synchronizedList(mutableListOf())
    @Volatile private var translateDown = false

    private val imageHost = ImageUploadTransport { _, _, file, onProgress ->
        onProgress(1, 2)
        uploadGate.await()
        HttpResult(200, """{"url":"https://images.example/${file.name}"}""")
    }

    private val env by lazy {
        AppEnvironment(
            api = EcencyApi(listOf("https://node-a.example"), node.transport),
            vault = KeyVaultAsync(KeyVault(node.store), Dispatchers.IO),
            renderer = InterimPostBodyRenderer("https://i.ecency.com"),
            dispatchers = AppDispatchers(Dispatchers.Main, Dispatchers.Default, Dispatchers.IO),
            proxyBase = "https://i.ecency.com",
            debugKeyImport = true,
            nowMillis = { clock },
            // the length of a recording: the device's own steady clock stands still in these tests
            security = com.ecency.core.app.SecurityConfig(monotonicMillis = { clock }),
            auth = AuthServices(http, node.auth.services.sockets),
        ).also {
            it.prefs.putString(com.ecency.core.app.FeedTabs.PREFS_KEY, "trending,hot,created,friends,communities")
            it.draftStorage = storage
            it.imageTransport = imageHost
            it.imageHost = "https://images.example"
            it.dictationRecorder = recorder
        }
    }
    private val navigator = Navigator()
    // the looping preview, recorded instead of decoded: what plays, whether it plays, and that it is released
    private val previews: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val previewPlayer = com.ecency.app.ui.VideoPreviewPlayer { ref, playing, modifier ->
        androidx.compose.runtime.DisposableEffect(ref, playing) {
            previews += (if (playing) "play " else "pause ") + ref.substringAfterLast('/')
            onDispose {}
        }
        androidx.compose.runtime.DisposableEffect(ref) { onDispose { previews += "release" } }
        androidx.compose.foundation.layout.Box(modifier)
    }

    // "Record Video": a camera app that writes a small file into the uri it is given (or nothing, when it cancels)
    private val appContext get() = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>()
    @Volatile private var cameraWrites: ByteArray? = ByteArray(4000) { (it % 13).toByte() }
    private val recorded: MutableList<android.net.Uri> = Collections.synchronizedList(mutableListOf())
    private val captures by lazy {
        com.ecency.app.VideoCaptures(appContext) { uri ->
            recorded += uri
            cameraWrites?.let { com.ecency.app.EditorImages.captureFile(appContext, uri)!!.apply { parentFile?.mkdirs() }.writeBytes(it) }
            true
        }
    }
    private fun captureFiles() = java.io.File(appContext.cacheDir, "camera").listFiles()?.map { it.name }.orEmpty()

    private val host = object : AppHost {
        override val videoCaptures: com.ecency.app.VideoCaptures get() = captures
        override fun openExternal(url: String) {}
        override fun openMail(url: String): Boolean = mails.add(url)
        override fun toast(text: String) {}
        override fun copy(text: String) {}
    }
    private val mails: MutableList<String> = Collections.synchronizedList(mutableListOf())


    /**
     * FileProvider remembers its folders per authority for the life of the JVM, while Robolectric gives every
     * test a new data folder: without this the second test's capture uri would point into the first test's.
     */
    @Before
    fun forgetFileProviderRoots() {
        val cache = androidx.core.content.FileProvider::class.java.getDeclaredField("sCache").apply { isAccessible = true }.get(null)
        @Suppress("UNCHECKED_CAST")
        synchronized(cache as Any) { (cache as MutableMap<String, Any>).clear() }
    }

    @Before
    fun setUp() {
        acceptTerms()
        // an established account: a new one gets the Feed tab's Getting started card, which on a short test window
        // takes all the height and leaves the feed (whose first card these tests wait for) no room (#3728)
        node.postCount = 50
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

    private fun exists(tag: String) = compose.onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun exists(tag: String, text: String) =
        compose.onAllNodes(hasTestTag(tag) and hasText(text, substring = true), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun idleMain() = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

    private fun waitFor(tag: String) {
        // compose.await runs the main looper's due messages every round; waitUntil only slept between checks, so a
        // continuation posted from a background thread could wait out the bound under a loaded full suite
        compose.await("a node tagged $tag") { exists(tag) }
        compose.waitForIdle()
    }

    private fun waitUntil(what: () -> Boolean) = compose.await("the condition") { what() }

    private fun settle() {
        compose.mainClock.advanceTimeBy(2_000)
        idleMain()
        compose.waitForIdle()
    }

    /** A tap inside a dialog or sheet: its window takes no injected touches under Robolectric. */
    private fun tap(tag: String) {
        settle()
        compose.onNodeWithTag(tag, useUnmergedTree = true).performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        settle()
    }

    /** [fontScale] overrides the configured one; null keeps it (tests that set a scale on the configuration). */
    private fun launchSignedIn(fontScale: Float? = null) {
        val vault = KeyVault(node.store)
        vault.save(VaultAccount("tester", AuthType.POSTING_KEY, postingKey = node.key.toWif(), accessToken = "access-tester"))
        vault.save(VaultAccount("second", AuthType.POSTING_KEY, postingKey = node.key.toWif(), accessToken = "access-second"))
        vault.setCurrentUsername("tester")
        compose.setContent {
            androidx.compose.runtime.CompositionLocalProvider(
                com.ecency.app.ui.LocalVideoPreview provides previewPlayer,
                androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(androidx.compose.ui.platform.LocalDensity.current.density, fontScale ?: androidx.compose.ui.platform.LocalDensity.current.fontScale),
            ) { EcencyApp(env, host, navigator) }
        }
        waitUntil { env.session.current.username == "tester" }
        waitFor("card:alice/trending-one")
    }

    private fun push(screen: AppScreen) = compose.runOnUiThread { navigator.push(screen) }

    private fun editorEntry(): StackEntry = navigator.top

    private fun model(): EditorModel = editorEntry().peek<EditorModel>("editor")!!

    private fun openEditor(screen: AppScreen = AppScreen.Editor()) {
        push(screen)
        waitFor("editorBody")
    }

    /** The image generator and dictation live in the AI Assist sheet (the editor's AI hub), not on the toolbar. */
    private fun openFromAiAssist(tag: String) {
        compose.onNodeWithTag("toolAiAssist").performScrollTo().performClick()
        waitFor(tag)
        tap(tag)
        assertFalse("the hub gave way to the tool", exists("aiAssistSheet"))
    }

    /** The body's EditText (BodyEditText): its text layout, which Compose's semantics do not carry. */
    private fun bodyView(): com.ecency.app.ui.BodyEditTextView {
        fun find(v: android.view.View): com.ecency.app.ui.BodyEditTextView? = when (v) {
            is com.ecency.app.ui.BodyEditTextView -> v
            is android.view.ViewGroup -> (0 until v.childCount).firstNotNullOfOrNull { find(v.getChildAt(it)) }
            else -> null
        }
        return assertNotNullBody(find(compose.activity.window.decorView))
    }

    private fun assertNotNullBody(view: com.ecency.app.ui.BodyEditTextView?): com.ecency.app.ui.BodyEditTextView {
        assertTrue("the body's EditText is on screen", view != null)
        return view!!
    }

    /** The top and bottom of the body's line holding [offset], in root coordinates (px). */
    private fun bodyLine(offset: Int): Pair<Float, Float> {
        val v = bodyView()
        val layout = v.layout
        val line = layout.getLineForOffset(offset.coerceIn(0, v.text.length))
        val y = compose.onNodeWithTag("editorBody", useUnmergedTree = true).fetchSemanticsNode().positionInRoot.y + v.totalPaddingTop
        return (y + layout.getLineTop(line)) to (y + layout.getLineBottom(line))
    }

    /** The direction resolved for the first paragraph of the text field [tag] (the body: its EditText's layout). */
    private fun fieldDirection(tag: String): androidx.compose.ui.text.style.ResolvedTextDirection {
        if (tag == "editorBody") {
            return if (bodyView().layout.getParagraphDirection(0) == android.text.Layout.DIR_RIGHT_TO_LEFT) androidx.compose.ui.text.style.ResolvedTextDirection.Rtl
            else androidx.compose.ui.text.style.ResolvedTextDirection.Ltr
        }
        val results = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        compose.onNodeWithTag(tag).performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(results) }
        return results.first().getParagraphDirection(0)
    }

    @Test
    fun inAnRtlUiTheEditorFieldsFollowWhatIsTyped() {
        com.ecency.core.l10n.L10n.setLanguage("ar-SA")
        try {
            launchSignedIn()
            openEditor()
            write(title = "Hello world", body = "Hello world. @alice")
            val ltr = androidx.compose.ui.text.style.ResolvedTextDirection.Ltr
            // a style without a direction would lay these out right to left (".Hello world", "alice@")
            assertEquals(ltr, fieldDirection("editorTitle"))
            compose.onNodeWithTag("tagInput").performTextInput("travel")
            assertEquals(ltr, fieldDirection("tagInput"))
            assertEquals(ltr, fieldDirection("editorBody"))
            compose.onNodeWithTag("editorBody").performTextClearance()
            compose.onNodeWithTag("editorBody").performTextInput("مرحبا بالعالم")
            assertEquals(androidx.compose.ui.text.style.ResolvedTextDirection.Rtl, fieldDirection("editorBody"))
        } finally {
            com.ecency.core.l10n.L10n.setLanguage(com.ecency.core.l10n.L10n.SOURCE)
        }
    }

    private fun write(title: String = "Native post", body: String = "Hello from the native editor") {
        compose.onNodeWithTag("editorTitle").performTextInput(title)
        compose.onNodeWithTag("tagInput").performTextInput("ecency test ")
        compose.onNodeWithTag("editorBody").performTextInput(body)
        compose.waitForIdle()
    }

    private fun operations(): List<String> {
        val tx = Json.parseToJsonElement(node.broadcasts().last()).jsonObject["params"]!!.jsonArray[0].jsonObject
        return tx["operations"]!!.jsonArray.map { it.jsonArray[0].jsonPrimitive.content }
    }

    @Test
    fun typedTagsLeaveTheFieldAndNeverRaiseADuplicate() {
        launchSignedIn()
        openEditor()
        // one key at a time, as typed: each word becomes a chip and leaves the field
        for (key in "a b c ") compose.onNodeWithTag("tagInput").performTextInput(key.toString())
        compose.waitForIdle()
        for (tag in listOf("a", "b", "c")) assertTrue(tag, exists("tag:$tag"))
        assertEquals("", model().current.tagInput)
        compose.onNodeWithTag("tagInput").assert(
            androidx.compose.ui.test.SemanticsMatcher.expectValue(
                androidx.compose.ui.semantics.SemanticsProperties.EditableText, androidx.compose.ui.text.AnnotatedString(""),
            ),
        )
        assertNull("no duplicate toast for new tags", env.ui.state.value.toast)
        // a real duplicate: one toast, no second chip, the field cleared
        for (key in "a ") compose.onNodeWithTag("tagInput").performTextInput(key.toString())
        compose.waitForIdle()
        assertEquals("Tag exists already", env.ui.state.value.toast?.text)
        assertEquals(listOf("a", "b", "c"), model().current.tags)
        assertEquals("", model().current.tagInput)
        // a duplicate pasted in one go into the cleared field: one toast too, never dropped quietly
        compose.runOnUiThread { env.ui.dismiss(env.ui.state.value.toast!!.id) }
        compose.onNodeWithTag("tagInput").performTextInput("b ")
        compose.waitForIdle()
        assertEquals("Tag exists already", env.ui.state.value.toast?.text)
        assertEquals(listOf("a", "b", "c"), model().current.tags)
    }

    /** A beneficiary's name is paid from the post: the keyboard may not turn it into another one. */
    @Test
    fun theKeyboardNeverCorrectsABeneficiarysName() {
        launchSignedIn()
        compose.onNodeWithTag("createFab").performClick()
        waitFor("editorBody")
        write()
        compose.onNodeWithTag("postOptions").performClick()
        waitFor("optionsSheet")
        compose.awaitScrolledTo("benefAccount")
        assertFalse(compose.mayCorrect("benefAccount"))
    }

    /** Issue #3701: "Later" alone schedules the post at the time it shows; the date picker need not be opened. */
    @Test
    fun laterSchedulesThePostWithoutOpeningThePicker() {
        launchSignedIn()
        compose.onNodeWithTag("createFab").performClick()
        waitFor("editorBody")
        write()
        compose.onNodeWithTag("postOptions").performClick()
        waitFor("optionsSheet")
        compose.onNodeWithTag("schedule:Later").performClick()
        compose.waitForIdle()
        val at = model().current.scheduledFor
        assertTrue("Later sets a schedule: $at", at != null)
        val millis = com.ecency.core.editor.EditorMeta.isoMillis(at!!)!!
        assertTrue("about an hour ahead", millis - System.currentTimeMillis() in 55 * 60_000L..61 * 60_000L)
        tap("optionsDone")
        compose.onNodeWithTag("editorSubmit").assertTextContains("Schedule")
        // back to Immediate drops it again
        compose.onNodeWithTag("postOptions").performClick()
        waitFor("optionsSheet")
        compose.onNodeWithTag("schedule:Immediate").performClick()
        compose.waitForIdle()
        assertEquals(null, model().current.scheduledFor)
    }

    @Test
    fun aNewPostIsWrittenConfirmedAndPublished() {
        launchSignedIn()
        compose.onNodeWithTag("createFab").performClick()
        waitFor("editorBody")
        compose.onNodeWithTag("editorSubmit").assertIsNotEnabled()
        write()
        compose.onNodeWithTag("tag:ecency").assertExists()
        compose.onNodeWithTag("wordsCount").assertTextContains("5 words")
        compose.onNodeWithTag("editorSubmit").assertIsEnabled().performClick()
        compose.onNodeWithText("Publishing new post").assertExists()
        assertTrue("nothing is sent before the confirm", node.broadcasts().isEmpty())
        tap("confirmYes")
        waitUntil { node.broadcasts().isNotEmpty() }
        assertEquals(listOf("comment", "comment_options"), operations())
        // RN: the profile replaces the editor
        waitUntil { navigator.top.screen == AppScreen.Profile("tester") }
        assertTrue(storage.values.isEmpty())
    }

    private val longBody = "This is the body of the post and it is long enough for the language to be guessed with the words that are in it."

    @Test
    fun translateAddsTheTranslationToTheEndOfThePost() {
        launchSignedIn()
        openEditor()
        write(body = longBody)
        compose.onNodeWithTag("toolTranslate").performScrollTo().performClick()
        waitFor("translateRun")
        compose.onNodeWithTag("translateSource", useUnmergedTree = true).assertTextContains("English", substring = true)
        compose.onNodeWithTag("translateTarget", useUnmergedTree = true).assertTextContains("Spanish", substring = true)
        assertTrue("nothing is translated before the button", translateAsked.isEmpty())
        compose.onNodeWithTag("translateApply", useUnmergedTree = true).assertIsNotEnabled()
        tap("translateRun")
        waitFor("translatePreview")
        assertEquals(1, translateAsked.size)
        tap("translateApply")
        waitUntil { model().current.body.endsWith("ES: $longBody") }
        assertEquals("$longBody\n\n---\n\n## Spanish\n\nES: $longBody", model().current.body)
        assertEquals("Native post [EN | ES]", model().current.title)
        assertFalse(exists("translateSheet"))
    }

    @Test
    fun aFailedTranslationChangesNothing() {
        launchSignedIn()
        openEditor()
        write(body = longBody)
        translateDown = true
        compose.onNodeWithTag("toolTranslate").performScrollTo().performClick()
        waitFor("translateRun")
        tap("translateRun")
        waitFor("translateError")
        compose.onNodeWithTag("translateApply", useUnmergedTree = true).assertIsNotEnabled()
        assertEquals(longBody, model().current.body)
        assertEquals("Native post", model().current.title)
    }

    @Test
    fun aShortDraftIsNotTranslated() {
        launchSignedIn()
        openEditor()
        write(body = "Too short")
        compose.onNodeWithTag("toolTranslate").performScrollTo().performClick()
        waitFor("translateTooShort")
        assertFalse(exists("translateRun"))
        assertTrue(translateAsked.isEmpty())
    }

    /** Issue #3701: prices that could not be read say so, and Try again loads them (the sheet dead ended). */
    @Test
    fun aiAssistWhosePricesFailedSaysSoAndTryAgainLoadsThem() {
        aiPricesDown = true
        launchSignedIn()
        openEditor()
        write(body = longBody)
        compose.onNodeWithTag("toolAiAssist").performScrollTo().performClick()
        waitFor("aiLoadFailed")
        compose.onNodeWithText("We could not load this. Please try again.", useUnmergedTree = true).assertExists()
        aiPricesDown = false
        tap("aiReload")
        waitFor("aiAction:improve")
        assertFalse(exists("aiLoadFailed"))
    }

    @Test
    fun aiAssistShowsPriceAndBalanceChargesOnceAndReplacesTheBody() {
        launchSignedIn()
        openEditor()
        write(body = longBody)
        compose.onNodeWithTag("toolAiAssist").performScrollTo().performClick()
        waitFor("aiAction:improve")
        compose.onNodeWithTag("aiBalance", useUnmergedTree = true).assertTextContains("Balance: 1,000.000 POINTS")
        compose.onNodeWithTag("aiPrice:suggest_tags", useUnmergedTree = true).assertTextContains("1 free left", substring = true)
        compose.onNodeWithTag("aiSubmit", useUnmergedTree = true).assertIsNotEnabled()
        tap("aiAction:improve")
        compose.onNodeWithText("Run AI Assist (5 POINTS)", useUnmergedTree = true).assertExists()
        assertTrue("nothing is charged before the button", paid.isEmpty())
        tap("aiSubmit")
        waitFor("aiResult")
        assertEquals(1, paid.size)
        tap("aiApply")
        waitUntil { model().current.body == "Text improved by the scripted assistant." }
        assertEquals(setOf("writing_edit"), model().disclosedAiTools)
        assertFalse(exists("aiAssistSheet"))
    }

    /** An answer for a text that is not in the post any more: it asks before it replaces what is written now. */
    @Test
    fun anAiResultForAnotherTextAsksBeforeItReplacesThePost() {
        launchSignedIn()
        openEditor()
        write(body = longBody)
        compose.onNodeWithTag("toolAiAssist").performScrollTo().performClick()
        waitFor("aiAction:improve")
        assertFalse("the whole text is sent", exists("aiPartOnly"))
        tap("aiAction:improve")
        compose.onNodeWithTag("aiText", useUnmergedTree = true).performTextReplacement("Something else that is long enough to be improved by the assistant.")
        tap("aiSubmit")
        waitFor("aiResult")
        tap("aiApply")
        waitFor("aiReplaceText")
        tap("aiReplaceNo")
        assertEquals(longBody, model().current.body)
        tap("aiApply")
        waitFor("aiReplaceYes")
        tap("aiReplaceYes")
        waitUntil { model().current.body == "Text improved by the scripted assistant." }
        assertFalse(exists("aiAssistSheet"))
    }

    @Test
    fun aLostAiAnswerOffersCheckAgainWithTheSameKey() {
        launchSignedIn()
        openEditor()
        write(body = longBody)
        paidAnswers += { throw IllegalStateException("connection lost") }
        compose.onNodeWithTag("toolAiAssist").performScrollTo().performClick()
        waitFor("aiAction:improve")
        compose.onNodeWithTag("aiToolImage", useUnmergedTree = true).assertIsEnabled()
        tap("aiAction:improve")
        tap("aiSubmit")
        waitFor("aiNotice")
        compose.onNodeWithText("Check again", useUnmergedTree = true).assertExists()
        assertTrue(exists("aiGiveUp"))
        // leaving for another AI tool would close this run before its answer is known
        compose.onNodeWithTag("aiToolImage", useUnmergedTree = true).assertIsNotEnabled()
        compose.onNodeWithTag("aiToolDictate", useUnmergedTree = true).assertIsNotEnabled()
        settle()
        assertEquals("no retry by itself", 1, paid.size)
        assertEquals(longBody, model().current.body)
        tap("aiSubmit")
        waitFor("aiResult")
        assertEquals(2, paid.size)
        assertEquals(1, paidKeys().toSet().size)
        // the sheet closed and opened again starts a new run with a new key only after this one was delivered
        tap("aiTryAgain")
        tap("aiSubmit")
        waitUntil { paid.size == 3 }
        assertEquals(2, paidKeys().toSet().size)
    }

    @Test
    fun anAiImageIsPaidOnceFetchedWhenPendingAndInserted() {
        launchSignedIn()
        openEditor()
        write(body = "Start")
        paidAnswers += { HttpResult(202, """{"error":"delivery_pending","retry_after":2}""") }
        openFromAiAssist("aiToolImage")
        waitFor("aiImageGenerate")
        // the price arrives from the points API after the screen shows ("Cost: ..." until then): wait for it
        waitUntil { exists("aiImageCost", "Cost: 150 POINTS") }
        compose.onNodeWithTag("aiImageGenerate", useUnmergedTree = true).assertIsNotEnabled()
        tap("aiImageSuggestion")
        tap("aiPower:2")
        compose.onNodeWithText("Generate Image (300 POINTS)", useUnmergedTree = true).assertExists()
        tap("aiImageGenerate")
        // the pending answer is asked for again after the server's retry_after: the looper's clock has to move
        waitUntil { org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(1)); paid.size == 2 }
        waitFor("aiImageResult")
        assertEquals(1, paidKeys().toSet().size)
        tap("aiImageInsert")
        waitUntil { "![](https://images.example/ai/generated.png)" in model().current.body }
        assertEquals(setOf("media_generation"), model().disclosedAiTools)
    }

    /** Starts a recording in the open dictation sheet and speaks for a second. */
    private fun record() {
        tap("dictationMain")
        waitFor("dictationRecording")
        clock += 1_000
    }

    @Test
    fun dictationChargesOnStopSaysSoAndInsertsTheTranscript() {
        launchSignedIn()
        openEditor()
        write(body = "Typed.")
        openFromAiAssist("aiToolDictate")
        waitFor("dictationMain")
        waitUntil { compose.onAllNodes(hasText("15 Points per 30 seconds"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("dictationBalance", useUnmergedTree = true).assertTextContains("Balance: 1,000.000 POINTS")
        // the lines that arrive after the sheet opened have their room from the first frame: the sheet does not grow
        val lines = compose.onNodeWithTag("dictationLines", useUnmergedTree = true).fetchSemanticsNode()
        val balance = compose.onNodeWithTag("dictationBalance", useUnmergedTree = true).fetchSemanticsNode().size.height
        val hint = compose.onNodeWithTag("dictationHint", useUnmergedTree = true).fetchSemanticsNode().size.height
        assertFalse("no free units in this run: two of the three lines show", exists("dictationFree"))
        assertTrue("room for all three is held (${lines.size.height} for $balance + $hint)", lines.size.height >= balance + hint + balance)
        record()
        // the tap that spends points says how many
        compose.onNodeWithText("Stop (15 Points)", useUnmergedTree = true).assertExists()
        assertTrue("nothing is uploaded while recording", transcribed.isEmpty())
        tap("dictationMain")
        waitUntil { model().current.body == "Typed. Spoken words." }
        assertEquals(1, transcribed.size)
        assertTrue("name=\"audio\"; filename=\"dictation.m4a\"" in transcribed.single())
        assertTrue("fake-audio" in transcribed.single())
        waitUntil { recorder.clip == null } // deleted once its text is in the post
        compose.onNodeWithText("Record more", useUnmergedTree = true).assertExists()
        assertTrue(exists("dictationSheet"))
    }

    @Test
    fun aRecordingGoesOnInTheBackgroundAndStopsUnderAnotherScreen() {
        launchSignedIn()
        openEditor()
        write(body = "Typed.")
        openFromAiAssist("aiToolDictate")
        waitFor("dictationMain")
        waitUntil { compose.onAllNodes(hasText("15 Points per 30 seconds"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        record()
        compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
        idleMain()
        // README "Background media": leaving the foreground does not stop it (the microphone service holds it)
        assertEquals(listOf("start"), recorder.events.toList())
        assertFalse(env.isForeground)
        assertTrue(env.dictationSessions.isRecording)
        compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
        settle()
        waitFor("dictationRecording")
        // another screen takes the sheet's place: it stops there, kept and never charged
        push(AppScreen.Post("alice", "trending-one"))
        waitFor("postTitle")
        settle()
        assertEquals(listOf("start", "stop"), recorder.events.toList())
        assertFalse(env.dictationSessions.isRecording)
        compose.runOnUiThread { navigator.pop() }
        waitFor("dictationSheet")
        compose.onNodeWithText("Transcribe (15 Points)", useUnmergedTree = true).assertExists()
        assertTrue(transcribed.isEmpty())
        assertEquals("Typed.", model().current.body)
    }

    @Test
    fun theLockEngagingWhileRecordingHoldsTheClipAndTheSheetIsThereAfterIt() {
        com.ecency.core.secure.PinLock(KeyVault(node.store), com.ecency.core.secure.PinLock.DEFAULT_ITERATIONS).setPin("1234")
        val vault = KeyVault(node.store)
        vault.save(VaultAccount("tester", AuthType.POSTING_KEY, postingKey = node.key.toWif(), accessToken = "access-tester"))
        vault.setCurrentUsername("tester")
        compose.setContent {
            androidx.compose.runtime.CompositionLocalProvider(com.ecency.app.ui.LocalVideoPreview provides previewPlayer) { EcencyApp(env, host, navigator) }
        }
        fun unlock() {
            waitUntil { env.appLock.current.isLocked }
            compose.runOnIdle { "1234".forEach { env.appLock.enterDigit(it.digitToInt()) } }
            waitUntil { !env.appLock.current.hidesContent }
        }
        unlock()
        waitFor("card:alice/trending-one")
        openEditor()
        write(body = "Typed.")
        openFromAiAssist("aiToolDictate")
        waitFor("dictationMain")
        waitUntil { compose.onAllNodes(hasText("15 Points per 30 seconds"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        record()
        // the return after the lock timeout: the lock cover takes the composer and its sheet off the screen
        compose.runOnIdle { env.appLock.lockIfEnabled() }
        settle()
        assertEquals("stopped, not thrown away", listOf("start", "stop"), recorder.events.toList())
        assertFalse(exists("dictationSheet"))
        unlock()
        waitFor("dictationSheet")
        waitUntil { compose.onAllNodes(hasText("Transcribe", substring = true), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        assertTrue("nothing is sent behind the lock", transcribed.isEmpty())
    }

    /** Signed in with the app lock on, and unlocked. */
    private fun launchWithLock() {
        com.ecency.core.secure.PinLock(KeyVault(node.store), com.ecency.core.secure.PinLock.DEFAULT_ITERATIONS).setPin("1234")
        val vault = KeyVault(node.store)
        vault.save(VaultAccount("tester", AuthType.POSTING_KEY, postingKey = node.key.toWif(), accessToken = "access-tester"))
        vault.setCurrentUsername("tester")
        compose.setContent {
            androidx.compose.runtime.CompositionLocalProvider(com.ecency.app.ui.LocalVideoPreview provides previewPlayer) { EcencyApp(env, host, navigator) }
        }
        unlock()
        waitFor("card:alice/trending-one")
    }

    private fun unlock() {
        waitUntil { env.appLock.current.isLocked }
        compose.runOnIdle { "1234".forEach { env.appLock.enterDigit(it.digitToInt()) } }
        waitUntil { !env.appLock.current.hidesContent }
    }

    /** A long recording: the app was away for longer than the lock's minute when the camera app closes. */
    @Test
    fun aVideoRecordedForLongerThanTheLockWaitsIsThereAfterTheUnlock() {
        launchWithLock()
        openEditor()
        write(body = "Start")
        compose.onNodeWithTag("toolVideo").performScrollTo().performClick()
        waitFor("videoRecord")
        tap("videoRecord")
        compose.runOnUiThread {
            env.appLock.lockIfEnabled()
            captures.onResult(true)
        }
        settle()
        assertFalse(exists("editorBody"))
        unlock()
        waitFor("videoStart")
        assertEquals("the recording itself", listOf(recorded.single().lastPathSegment!!.substringAfterLast('/')), captureFiles())
    }

    /** Choosing a video took longer than the lock's minute: it is copied and shown all the same. */
    @Test
    fun aVideoChosenForLongerThanTheLockWaitsIsThereAfterTheUnlock() {
        launchWithLock()
        openEditor()
        write(body = "Start")
        compose.onNodeWithTag("toolVideo").performScrollTo().performClick()
        waitFor("videoFiles")
        tap("videoFiles")
        settle()
        val picker = shadowOf(compose.activity).nextStartedActivityForResult.intent
        val file = java.io.File(appContext.filesDir, "holiday.mp4").apply { writeBytes(ByteArray(3_000_000)) }
        val video = editorEntry().peek<com.ecency.core.app.VideoUploadModel>("video")!!
        compose.runOnUiThread {
            shadowOf(compose.activity).receiveResult(picker, android.app.Activity.RESULT_OK, android.content.Intent().setData(android.net.Uri.fromFile(file)))
            env.appLock.lockIfEnabled()
        }
        settle()
        waitUntil { video.current.hasVideo }
        assertEquals("its own name, not the copy's", "holiday.mp4", video.current.fileName)
        unlock()
        waitFor("videoStart")
    }

    /** Typed into the post options and not saved yet: still there after the app lock. */
    @Test
    fun aTemplateNameAndABeneficiaryStayInTheirFieldsUnderTheLock() {
        launchWithLock()
        openEditor()
        write(title = "Week 40", body = "a week of news")
        tap("postOptions")
        waitFor("optionsSheet")
        compose.onNodeWithTag("benefAccount").performScrollTo().performTextInput("alice")
        compose.onNodeWithTag("benefPercent").performScrollTo().performTextInput("12")
        compose.onNodeWithTag("saveTemplate").performScrollTo().performClick()
        waitFor("templateName")
        compose.onNodeWithTag("templateName").performTextInput("Weekly")
        compose.runOnUiThread { env.appLock.lockIfEnabled() }
        settle()
        assertFalse(exists("editorBody"))
        unlock()
        waitFor("templateName")
        compose.onNodeWithTag("templateName").assertTextContains("Weekly")
        compose.onNodeWithTag("benefAccount").assertTextContains("alice")
        compose.onNodeWithTag("benefPercent").assertTextContains("12")
    }

    /** A picture shared to a wave is read while the lock comes up: it is in the wave after the unlock. */
    @Test
    fun aPictureSharedToAWaveIsAttachedUnderTheLockToo() {
        launchWithLock()
        uploadGate.complete(Unit)
        val picture = java.io.ByteArrayOutputStream().also {
            android.graphics.Bitmap.createBitmap(1600, 1200, android.graphics.Bitmap.Config.ARGB_8888).compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, it)
        }.toByteArray()
        val uri = android.net.Uri.parse("content://gallery.example/pictures/1.jpg")
        val locked = java.util.concurrent.CountDownLatch(1)
        shadowOf(appContext.contentResolver).registerInputStreamSupplier(uri) {
            locked.await()
            picture.inputStream()
        }
        compose.runOnUiThread { env.share.receive(listOf("Look"), listOf(uri.toString())) }
        waitUntil { env.share.current.choosing }
        compose.runOnUiThread { env.share.choose(com.ecency.core.app.ShareTarget.WAVE) }
        waitFor("waveComposer")
        compose.runOnUiThread { env.appLock.lockIfEnabled() }
        waitUntil { env.appLock.current.hidesContent && !exists("waveComposer") }
        locked.countDown()
        waitUntil { env.waves.composer().current.imageUrl != null }
    }

    /** The same for a profile picture: the photo exists nowhere else, the camera app wrote it for this app. */
    @Test
    fun aProfilePhotoTakenForLongerThanTheLockWaitsIsUploaded() {
        launchWithLock()
        shadowOf(appContext).grantPermissions(android.Manifest.permission.CAMERA)
        push(AppScreen.ProfileEdit)
        waitFor("editAvatar")
        compose.onNodeWithTag("editAvatar").performClick()
        waitFor("source:CAMERA")
        tap("source:CAMERA")
        settle()
        val camera = shadowOf(compose.activity).nextStartedActivityForResult.intent
        val photo = com.ecency.app.EditorImages.captureFile(appContext, androidx.core.content.IntentCompat.getParcelableExtra(camera, android.provider.MediaStore.EXTRA_OUTPUT, android.net.Uri::class.java)!!)!!
        photo.parentFile!!.mkdirs()
        val bitmap = android.graphics.Bitmap.createBitmap(1600, 1200, android.graphics.Bitmap.Config.ARGB_8888)
        photo.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, it) }
        val model = editorEntry().peek<com.ecency.core.app.ProfileEditModel>("edit")!!
        compose.runOnUiThread {
            shadowOf(compose.activity).receiveResult(camera, android.app.Activity.RESULT_OK, null)
            env.appLock.lockIfEnabled()
        }
        settle()
        waitUntil { model.current.uploading == com.ecency.core.app.ProfileField.AVATAR }
    }

    @Test
    fun aCallTakingTheMicrophoneHoldsTheClipUnsent() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        env.dictationSessions.host = AndroidDictationHost(context, env.dictationSessions)
        launchSignedIn()
        openEditor()
        write(body = "Typed.")
        openFromAiAssist("aiToolDictate")
        waitFor("dictationMain")
        waitUntil { compose.onAllNodes(hasText("15 Points per 30 seconds"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        record()
        // the system gives the microphone's audio focus to a call
        val audio = context.getSystemService(android.media.AudioManager::class.java)
        val focus = org.robolectric.Shadows.shadowOf(audio).lastAudioFocusRequest
        org.junit.Assert.assertNotNull("recording asks for audio focus", focus)
        compose.runOnIdle { focus.listener.onAudioFocusChange(android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) }
        settle()
        assertEquals(listOf("start", "stop"), recorder.events.toList())
        waitUntil { compose.onAllNodes(hasText("Transcribe", substring = true), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        assertFalse(env.dictationSessions.isRecording)
        assertTrue("nothing is sent before the user confirms", transcribed.isEmpty())
    }

    @Test
    fun aVideoIsUploadedWithItsThumbnailAndOnlyOneFitsAPost() {
        launchSignedIn()
        openEditor()
        write(body = "Start")
        compose.onNodeWithTag("toolVideo").performScrollTo().performClick()
        waitFor("videoChoose")
        assertFalse(exists("videoStart"))
        // the system picker cannot be driven here: the picked video and its frames arrive as the screen would report them
        val video = editorEntry().peek<com.ecency.core.app.VideoUploadModel>("video")!!
        val bytes = ByteArray(3_000_000) { (it % 31).toByte() }
        compose.runOnUiThread {
            val pick = video.pick(com.ecency.core.app.PickedVideo(object : com.ecency.core.api.speak.TusSource {
                override val name = "holiday.mp4"
                override val size = bytes.size.toLong()
                override fun read(offset: Long, length: Int) = bytes.copyOfRange(offset.toInt(), offset.toInt() + length)
            }, 12_000))!!
            video.setThumbs(pick, (1..3).map { PickedImage(byteArrayOf(it.toByte()), "frame$it.jpg", "image/jpeg", 16, 9) })
        }
        waitFor("videoStart")
        compose.onNodeWithTag("videoName", useUnmergedTree = true).assertTextContains("holiday.mp4", substring = true)
        assertTrue(exists("videoThumb1"))
        uploadGate.complete(Unit)
        tap("videoStart")
        waitUntil { "https://play.3speak.tv/embed?v=tester/vid123" in model().current.body }
        assertEquals("Start\nhttps://play.3speak.tv/embed?v=tester/vid123\n", model().current.body)
        assertEquals(3_000_000L, tusStored.get())
        assertTrue("a piece is at most 2 MB", tusRequests.filter { it.method == "PATCH" }.all { it.bytes!!.size <= 2 * 1024 * 1024 })
        assertTrue("no user agent of the app goes to 3Speak", tusRequests.none { r -> r.headers.keys.any { it.equals("User-Agent", true) } })
        assertEquals("upload-token", speakCalls.first().first)
        assertEquals(listOf("https://images.example/frame2.jpg"), model().current.videoThumbUrls)
        waitUntil { !exists("videoSheet") }
        // RN: a second video is refused with a notice
        compose.onNodeWithTag("toolVideo").performScrollTo().performClick()
        waitFor("videoNotice")
        assertFalse(exists("videoSheet"))
    }

    @Test
    fun aRecordedVideoIsPreviewedUploadedAndItsTemporaryFileIsDeleted() {
        launchSignedIn()
        openEditor()
        write(body = "Start")
        compose.onNodeWithTag("toolVideo").performScrollTo().performClick()
        waitFor("videoRecord")
        assertTrue(exists("videoChoose"))
        tap("videoRecord")
        // the camera app closes with its recording
        compose.runOnUiThread { captures.onResult(true) }
        waitFor("videoStart")
        val name = recorded.single().lastPathSegment!!.substringAfterLast('/')
        assertEquals(listOf(name), captureFiles())
        // RN: the looping, muted preview plays until the upload starts
        waitFor("videoPreview")
        waitUntil { previews.lastOrNull() == "play $name" }
        // the app leaves the foreground: the preview pauses, and plays again in front
        compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.STARTED)
        waitUntil { previews.lastOrNull() == "pause $name" }
        compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
        waitUntil { previews.lastOrNull() == "play $name" }
        // RN's pencil: another image as the thumbnail (the picker cannot be driven; the prepared image arrives as it would)
        assertTrue(exists("videoThumbEdit"))
        val video = editorEntry().peek<com.ecency.core.app.VideoUploadModel>("video")!!
        compose.runOnUiThread { video.setCustomThumb(PickedImage(byteArrayOf(7), "cover.jpg", "image/jpeg", 4, 3)) }
        uploadGate.complete(Unit)
        waitUntil { video.current.canStart }
        tap("videoStart")
        waitUntil { "https://play.3speak.tv/embed?v=tester/vid123" in model().current.body }
        assertEquals(4000L, tusStored.get())
        assertEquals(listOf("https://images.example/cover.jpg"), model().current.videoThumbUrls)
        waitUntil { !exists("videoSheet") }
        // uploaded: the recording is gone from the cache, and the player was released with the sheet
        waitUntil { captureFiles().isEmpty() }
        assertEquals("release", previews.last())
        assertTrue("paused while uploading", "pause $name" in previews.dropLast(1).takeLast(2))
    }

    @Test
    fun aCancelledRecordingLeavesNoFileAndOneThatWasNotSentStaysUntilTheEditorIsLeft() {
        launchSignedIn()
        openEditor()
        write(body = "Start")
        compose.onNodeWithTag("toolVideo").performScrollTo().performClick()
        waitFor("videoRecord")
        // the camera app is closed without a recording
        cameraWrites = null
        tap("videoRecord")
        compose.runOnUiThread { captures.onResult(false) }
        idleMain()
        assertTrue(captureFiles().isEmpty())
        assertFalse(exists("videoStart"))
        // a recording is made, then the sheet is closed without uploading it
        cameraWrites = ByteArray(1000)
        tap("videoRecord")
        compose.runOnUiThread { captures.onResult(true) }
        waitFor("videoStart")
        val first = captureFiles().single()
        tap("videoClose")
        waitUntil { !exists("videoSheet") }
        // it is nowhere else: it waits in the sheet, where another one may take its place
        compose.onNodeWithTag("toolVideo").performScrollTo().performClick()
        waitFor("videoStart")
        assertEquals(listOf(first), captureFiles())
        assertTrue(exists("videoChoose"))
        tap("videoRecord")
        compose.runOnUiThread { captures.onResult(true) }
        waitUntil { captureFiles().size == 1 && captureFiles().single() != first }
        tap("videoClose")
        waitUntil { !exists("videoSheet") }
        assertEquals("Start", model().current.body)
        compose.runOnUiThread { navigator.pop() }
        settle()
        waitUntil { captureFiles().isEmpty() }
    }

    /** Swipe, Back and a tap beside the sheet all ask it to hide: an empty window over the editor would take every touch. */
    @Test
    fun theVideoSheetStaysWhileItsVideoIsUploaded() {
        launchSignedIn()
        openEditor()
        write(body = "Start")
        compose.onNodeWithTag("toolVideo").performScrollTo().performClick()
        waitFor("videoRecord")
        tap("videoRecord")
        compose.runOnUiThread { captures.onResult(true) }
        waitFor("videoStart")
        val video = editorEntry().peek<com.ecency.core.app.VideoUploadModel>("video")!!
        compose.runOnUiThread { video.setCustomThumb(PickedImage(byteArrayOf(7), "cover.jpg", "image/jpeg", 4, 3)) }
        // the frames of the strip are cut on a background thread; until they are there the button takes no tap
        waitUntil { video.current.canStart }
        tap("videoStart")
        // the thumbnail's upload waits for the test: the video is not done yet
        waitUntil { tusStored.get() == 4000L }
        dismissSheet()
        settle()
        compose.onNodeWithTag("videoClose").assertIsDisplayed()
        uploadGate.complete(Unit)
        waitUntil { !exists("videoSheet") }
        assertTrue("https://play.3speak.tv/embed?v=tester/vid123" in model().current.body)
    }

    /** The system ends the app in the background: the editor comes back on the draft its post was saved as. */
    @Test
    fun aSavedPostIsKeptInTheNavigationAsItsDraft() {
        launchSignedIn()
        openEditor()
        write(title = "A title", body = "Start")
        val before = model()
        compose.onNodeWithTag("saveDraft").performClick()
        waitUntil { model().current.draftId == "d9" }
        val draft = AppScreen.Editor(com.ecency.core.app.EditorArgs(com.ecency.core.app.EditorKind.NEW_POST, draftId = "d9"))
        waitUntil { navigator.screens.last() == draft }
        assertTrue("the open editor goes on", model() === before)
        assertEquals("Start", model().current.body)
        assertEquals(draft, com.ecency.core.app.NavState.decode(navigator.state.encode()).screens.last())
    }

    /** The answer to a save arrives while the lock covers the app: no screen is drawn, the navigation still knows. */
    @Test
    fun aPostSavedAsADraftUnderTheLockIsKeptInTheNavigationAsThatDraft() {
        launchWithLock()
        openEditor()
        write(title = "A title", body = "Start")
        val open = model()
        val gate = CompletableDeferred<Unit>().also { draftGate = it }
        compose.onNodeWithTag("saveDraft").performClick()
        waitUntil { api.any { it.first == "drafts-add" } }
        compose.runOnUiThread { env.appLock.lockIfEnabled() }
        settle()
        assertFalse(exists("editorBody"))
        gate.complete(Unit)
        waitUntil { open.current.draftId == "d9" }
        settle()
        assertEquals(
            AppScreen.Editor(com.ecency.core.app.EditorArgs(com.ecency.core.app.EditorKind.NEW_POST, draftId = "d9")),
            com.ecency.core.app.NavState.decode(navigator.state.encode()).screens.last(),
        )
    }

    /** The camera app wrote the photo for this app only: it stays on the device until its address is in the post. */
    @Test
    fun aPhotoTakenInTheEditorStaysOnTheDeviceUntilItIsInThePost() {
        launchSignedIn()
        shadowOf(appContext).grantPermissions(android.Manifest.permission.CAMERA)
        openEditor()
        write(title = "A title", body = "Start")
        compose.onNodeWithTag("toolImage").performScrollTo().performClick()
        waitFor("openCamera")
        tap("openCamera")
        settle()
        val camera = shadowOf(compose.activity).nextStartedActivityForResult.intent
        val photo = com.ecency.app.EditorImages.captureFile(appContext, androidx.core.content.IntentCompat.getParcelableExtra(camera, android.provider.MediaStore.EXTRA_OUTPUT, android.net.Uri::class.java)!!)!!
        photo.parentFile!!.mkdirs()
        val bitmap = android.graphics.Bitmap.createBitmap(1600, 1200, android.graphics.Bitmap.Config.ARGB_8888)
        photo.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, it) }
        compose.runOnUiThread { shadowOf(compose.activity).receiveResult(camera, android.app.Activity.RESULT_OK, null) }
        fun kept() = synchronized(storage) { storage.values.keys.any { "/photo:" in it } }
        waitUntil { kept() }
        uploadGate.complete(Unit)
        waitUntil { "https://images.example/" in model().current.body && model().current.uploading == 0 }
        waitUntil { !kept() }
    }

    @Test
    fun theDigestOfferAfterAFirstPostAsksForAnAddressAndClosesWithItsAccount() {
        launchSignedIn()
        // RN maybeOfferFirstPublishDigest shows this sheet (when it does is in the shared tests)
        compose.runOnUiThread { env.digest.show("own", "tester", firstPublish = true) }
        waitFor("digestSubmit")
        compose.onNodeWithTag("digestTitle", useUnmergedTree = true).assertTextContains("Congrats on your first post!")
        compose.onNodeWithTag("digestSubmit").assertIsNotEnabled()
        compose.onNodeWithTag("digestEmail").performTextInput("tester@example.com")
        tap("digestCadence:monthly")
        compose.onNodeWithTag("digestSubmit").assertIsEnabled()
        tap("digestSubmit")
        waitFor("digestCheckInbox")
        val sent = digestCalls.last { it.method == "POST" }
        assertTrue(sent.url.endsWith("/api/newsletter/subscribe"))
        assertEquals("""{"email":"tester@example.com","type":"own","target":"tester","cadence":"monthly","source":"mobile-app","code":"access-tester"}""", sent.body)
        tap("digestOk")
        waitUntil { !exists("digestSheet") }
        // open again, then the account changes: the sheet goes with its account
        compose.runOnUiThread { env.digest.show("own", "tester") }
        waitFor("digestSubmit")
        @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
        kotlinx.coroutines.GlobalScope.launch(kotlinx.coroutines.Dispatchers.Main) { env.session.switchTo("second") }
        waitUntil { !exists("digestSheet") && env.session.current.username == "second" }
        assertFalse(env.digest.current.open)
    }

    @Test
    fun theGeneratorRouteIsTheGeneratorWithoutAnEditorToInsertInto() {
        launchSignedIn()
        push(AppScreen.of(RouteName.AI_IMAGE_GENERATOR, ""))
        waitFor("aiImageGenerate")
        // the price arrives from the points API after the screen shows ("Cost: ..." until then): wait for it
        waitUntil { exists("aiImageCost", "Cost: 150 POINTS") }
        compose.onNodeWithTag("aiImagePrompt").performTextInput("A lighthouse at dawn")
        compose.onNodeWithText("Generate Image (150 POINTS)", useUnmergedTree = true).assertExists()
        tap("aiImageGenerate")
        waitUntil { paid.size == 1 }
        waitFor("aiImageResult")
        assertTrue(exists("aiImageShare"))
        assertFalse("nothing to insert into", exists("aiImageInsert"))
    }

    /** Owner (11-13): the toolbar's buttons are icons (RN editorToolbar's were), their names what TalkBack reads. */
    @Test
    fun theToolbarButtonsAreIconsNamedForTalkBack() {
        launchSignedIn()
        openEditor()
        for ((tag, name) in listOf(
            "toolFormat" to com.ecency.core.app.EditorUiCopy.TEXT_FORMAT, "toolImage" to com.ecency.core.app.UiCopy.IMAGE,
            "toolVideo" to com.ecency.core.app.EditorUiCopy.ADD_VIDEO, "toolAiAssist" to com.ecency.core.app.EditorUiCopy.AI_WRITING_ASSISTANT,
            "toolSnippets" to com.ecency.core.app.EditorUiCopy.SNIPPETS, "toolLink" to com.ecency.core.app.EditorUiCopy.INSERT_LINK,
            "toolPoll" to com.ecency.core.app.UiCopy.POLL, "toolTranslate" to com.ecency.core.app.EditorUiCopy.TRANSLATE_POST,
            "toolClear" to com.ecency.core.app.UiCopy.CLEAR,
        )) assertIconNamed(tag, name)
    }

    /** An icon button: it draws no text, and TalkBack reads [name] (owner 11-13: icons, the words as labels). */
    private fun assertIconNamed(tag: String, name: String) {
        val node = compose.onNodeWithTag(tag).fetchSemanticsNode()
        assertTrue("$tag draws no text: ${node.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.Text)}", node.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.Text).isNullOrEmpty())
        assertEquals(tag, listOf(name), node.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.ContentDescription))
    }

    /**
     * Owner order (10-28): Aa, Image, Video, AI Assist, Snippets, Link, Poll, Translate, Clear (icons since 11-13). On a
     * 320dp phone at twice the text size the first four are on screen without scrolling, and the AI tools have no
     * buttons of their own: AI Assist lists them.
     */
    @Test
    @Config(qualifiers = "w320dp-h640dp")
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE) // real font metrics
    fun theToolbarLeadsWithTheWritingToolsAndAiAssistIsOnANarrowScreenAtLargeText() {
        org.robolectric.RuntimeEnvironment.setFontScale(2f)
        launchSignedIn()
        openEditor()
        fun bounds(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val order = listOf("toolFormat", "toolImage", "toolVideo", "toolAiAssist", "toolSnippets", "toolLink", "toolPoll", "toolTranslate", "toolClear")
        // unclipped: the bounds of a button past the screen edge are clipped to it
        fun node(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode()
        val lefts = order.map { node(it).positionInRoot.x }
        assertEquals("toolbar order ${order.zip(lefts)}", lefts.sorted(), lefts)
        val screen = bounds("editorToolbar").right
        val aiRight = node("toolAiAssist").let { it.positionInRoot.x + it.size.width }
        assertTrue("AI Assist on screen without scrolling (ends at $aiRight of $screen)", aiRight <= screen)
        assertFalse(exists("toolAiImage"))
        assertFalse(exists("toolDictate"))
        // icons (owner 11-13): a long press shows the name at the full text size (iOS: large content viewer)
        fun fontScaleOf(matcher: androidx.compose.ui.test.SemanticsMatcher): Float {
            val results = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            compose.onNode(matcher, useUnmergedTree = true).performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(results) }
            return results.first().layoutInput.density.fontScale
        }
        compose.onNodeWithTag("toolAiAssist").performTouchInput { longClick() }
        waitFor("toolAiAssist:tooltip")
        assertEquals(2f, fontScaleOf(hasText("AI Writing Assistant") and androidx.compose.ui.test.hasAnyAncestor(hasTestTag("toolAiAssist:tooltip"))), 0.001f)
        assertFalse("a long press opens nothing", exists("aiAssistSheet"))
        settle()
        compose.onNodeWithTag("toolAiAssist").performClick()
        waitFor("aiToolImage")
        assertTrue(exists("aiToolDictate"))
        // the tools are a group above the actions, never between a chosen action and its text
        waitFor("aiAction:improve")
        fun top(tag: String) = node(tag).positionInRoot.y
        assertTrue("tools above the actions", top("aiToolDictate") < top("aiAction:improve"))
        assertTrue("nothing is charged by opening the hub", paid.isEmpty())
    }

    /**
     * Tester: "Window for editing drafts much too small". On a short window (a small phone with the keyboard up) the
     * community row, title and tags scroll away with the body, one scroll container, so the body gets the height
     * between the screen header and the toolbar; the caret stays on screen and the title can be scrolled back to.
     */
    @Test
    @Config(qualifiers = "w360dp-h440dp")
    fun onAShortWindowTheTitleAndTagsScrollAwayWithTheBody() {
        launchSignedIn()
        openEditor()
        compose.onNodeWithTag("editorTitle").performTextInput("A long draft")
        compose.onNodeWithTag("tagInput").performTextInput("ecency test ")
        compose.onNodeWithTag("editorBody").performClick()
        compose.onNodeWithTag("editorBody").performTextInput((1..30).joinToString("\n") { "Line $it of the draft" })
        settle()
        fun node(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode()
        val top = node("editorBack").boundsInRoot.bottom
        val bottom = node("editorToolbar").boundsInRoot.top
        // boundsInRoot is clipped by the parents: the part of the body that is on screen
        val visible = node("editorBody").boundsInRoot
        assertTrue("the body has most of the room between header and toolbar: ${visible.height} of ${bottom - top}", visible.height >= 0.7f * (bottom - top))
        assertTrue("the title scrolled off: ${node("editorTitle").boundsInRoot}", node("editorTitle").boundsInRoot.height < 1f)
        // the caret (at the end) is on screen
        val caretBottom = bodyLine(model().current.body.length).second
        assertTrue("caret at $caretBottom within $top..$bottom", caretBottom in top..(bottom + 1f))
        // the title is still reachable
        compose.onNodeWithTag("editorTitle").performScrollTo()
        settle()
        assertTrue("the title is back on screen", node("editorTitle").boundsInRoot.height > 1f)
        assertCountRowIsOneLine()
    }

    /**
     * Tester report (Android): selecting in a long draft stopped at the window's edge. The body's EditText keeps a
     * dragged handle (and the caret) in view by asking its parents for that point; the editor's column must follow it.
     */
    @Test
    @Config(qualifiers = "w360dp-h640dp")
    fun aSelectionEndMovedOutOfViewScrollsTheEditorToIt() {
        launchSignedIn()
        openEditor()
        fun node(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode()
        compose.onNodeWithTag("editorBody").performClick()
        // a draft taller than the window, the caret at its end: the column shows its last lines
        val text = (1..60).joinToString("\n") { "Line $it of the draft" }
        compose.onNodeWithTag("editorBody").performTextInput(text)
        settle()
        fun lineTop(offset: Int): Float = bodyLine(offset).first
        val third = text.indexOf("Line 3 ")
        val view = node("editorScroll").boundsInRoot
        assertTrue("line 3 starts out of view", lineTop(third) < view.top)
        // a dragged handle moves the selection (the model has it), then the field's pre-draw shows the dragged point
        // (TextView.onPreDraw: the start while the start handle is dragged, else the end); the column follows it
        fun drag(start: Int, end: Int, shown: Int) {
            compose.onNodeWithTag("editorBody").performTextInputSelection(androidx.compose.ui.text.TextRange(start, end))
            settle()
            compose.runOnUiThread { bodyView().viewTreeObserver.dispatchOnPreDraw(); bodyView().bringPointIntoView(shown) }
            settle()
            assertEquals(start, model().current.selection.start)
            assertEquals(end, model().current.selection.end)
        }
        // the start handle dragged up to line 3
        drag(third, text.length, shown = third)
        val top = lineTop(third)
        assertTrue("line 3 is in view: $top in ${view.top}..${view.bottom}", top >= view.top - 1f && top < view.bottom)
        // and the end handle dragged down to line 58
        val fiftyEighth = text.indexOf("Line 58 ")
        assertTrue("line 58 is out of view", lineTop(fiftyEighth) > view.bottom)
        drag(third, fiftyEighth, shown = fiftyEighth)
        val bottom = lineTop(fiftyEighth)
        assertTrue("line 58 is in view: $bottom in ${view.top}..${view.bottom}", bottom >= view.top && bottom < view.bottom)
    }

    /**
     * A cleared selection (an accessibility service's set-selection with no arguments) reports -1 for both ends: the
     * field keeps working and the model keeps its last selection.
     */
    @Test
    fun aClearedSelectionIsIgnored() {
        launchSignedIn()
        openEditor()
        compose.onNodeWithTag("editorBody").performClick()
        compose.onNodeWithTag("editorBody").performTextInput("Some words")
        settle()
        compose.runOnUiThread { android.text.Selection.removeSelection(bodyView().text) }
        settle()
        assertEquals("Some words", model().current.body)
        assertEquals(10, model().current.selection.start)
        assertEquals(10, model().current.selection.end)
        // an edit while it is cleared still reaches the model, its caret at the end
        compose.runOnUiThread { bodyView().text.append("!") }
        settle()
        assertEquals("Some words!", model().current.body)
        assertEquals(11, model().current.selection.start)
        assertEquals(11, model().current.selection.end)
    }

    /** A saved draft opens at its title: its caret, restored at the end, is no reason to scroll (only a focused body follows it). */
    @Test
    @Config(qualifiers = "w360dp-h640dp")
    fun aLongDraftOpensAtItsTitle() {
        launchSignedIn()
        openEditor()
        compose.onNodeWithTag("editorTitle").performTextInput("A saved draft")
        compose.onNodeWithTag("editorBody").performClick()
        compose.onNodeWithTag("editorBody").performTextInput((1..60).joinToString("\n") { "Line $it of the draft" })
        settle()
        compose.runOnUiThread { navigator.pop() }
        settle()
        openEditor()
        waitUntil { model().current.body.startsWith("Line 1 of") }
        settle()
        assertEquals("the caret came back at the end", model().current.body.length, model().current.selection.start)
        val title = compose.onNodeWithTag("editorTitle", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val view = compose.onNodeWithTag("editorScroll", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue("the title is on screen: $title in $view", title.top >= view.top && title.bottom <= view.bottom)
    }

    /**
     * A long draft grows with its text like a short one (README "Editor and publishing"): the body is Android's EditText
     * (BodyEditText), which lays out and redraws only what a key changed, so it needs no bounded mode for long text.
     * The caret stays on screen.
     */
    @Test
    @Config(qualifiers = "w360dp-h640dp")
    fun aLongBodyGrowsWithItsTextAndKeepsTheCaretOnScreen() {
        launchSignedIn()
        openEditor()
        fun node(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode()
        compose.onNodeWithTag("editorBody").performClick()
        val line = "A line of a long draft, about fifty characters.\n" // 48
        compose.onNodeWithTag("editorBody").performTextReplacement(line.repeat(250)) // 12,000 characters
        settle()
        assertEquals(12_000, model().current.body.length)
        val view = node("editorScroll").boundsInRoot
        assertTrue("a long body grows past the viewport: ${node("editorBody").size.height}", node("editorBody").size.height > 5 * view.height)
        // typing at its end keeps the caret on screen
        compose.onNodeWithTag("editorBody").performTextInput("more")
        settle()
        val (top, bottom) = bodyLine(model().current.body.length)
        assertTrue("caret $top..$bottom within $view", top >= view.top - 1f && bottom <= view.bottom + 1f)
    }

    private fun showKeyboard(height: Int) = compose.runOnUiThread {
        val insets = androidx.core.view.WindowInsetsCompat.Builder()
            .setInsets(androidx.core.view.WindowInsetsCompat.Type.ime(), androidx.core.graphics.Insets.of(0, 0, 0, height))
            .setVisible(androidx.core.view.WindowInsetsCompat.Type.ime(), height > 0)
            .build()
        androidx.core.view.ViewCompat.dispatchApplyWindowInsets(compose.activity.window.decorView, insets)
    }

    /** The keyboard comes up over a short body that has the focus: the body moves to the top, the header scrolls off. */
    @Test
    @Config(qualifiers = "w360dp-h640dp")
    fun whenTheKeyboardComesUpTheFocusedBodyMovesToTheTop() {
        launchSignedIn()
        openEditor()
        compose.onNodeWithTag("editorTitle").performTextInput("A short draft")
        compose.onNodeWithTag("editorBody").performClick()
        compose.onNodeWithTag("editorBody").performTextInput("start")
        settle()
        fun node(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode()
        // scrolled back to the title before the keyboard shows (the focus alone may already have moved the field)
        compose.onNodeWithTag("editorTitle").performScrollTo()
        settle()
        assertTrue("the title is in view", node("editorTitle").boundsInRoot.height > 1f)
        showKeyboard(300)
        settle()
        val top = node("editorBack").boundsInRoot.bottom
        assertTrue("the title scrolled off: ${node("editorTitle").boundsInRoot}", node("editorTitle").boundsInRoot.height < 1f)
        assertEquals("the body starts under the top bar", top, node("editorBody").boundsInRoot.top, 24f)
    }

    /**
     * A phone (user report, Galaxy S25: 384 dp wide, 832 dp less the status bar): a title typed first with the keyboard
     * up stops at three lines and scrolls inside, so even the longest title (250 characters, eight lines unbounded)
     * leaves the body on screen with room to write; with an empty title and no keyboard the body has most of the screen.
     */
    @Test
    @Config(qualifiers = "w384dp-h792dp")
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE) // real font metrics
    fun onAPhoneALongTitleStopsAtThreeLinesAndLeavesTheBodyOnScreen() {
        launchSignedIn()
        openEditor()
        fun node(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode()
        val dp = compose.density.density
        fun between() = node("editorToolbar").boundsInRoot.top - node("editorBack").boundsInRoot.bottom
        settle()
        val emptyBody = node("editorBody").boundsInRoot.height / dp
        assertTrue("an empty title leaves the body most of the room: $emptyBody of ${between() / dp} dp", emptyBody >= 0.6f * between() / dp)

        compose.onNodeWithTag("editorTitle").performClick()
        showKeyboard((330 * dp).toInt())
        val title = "A title long enough to take several lines on a phone, as people write them when they start the post with it. "
        compose.onNodeWithTag("editorTitle").performTextInput(title.repeat(3).take(250))
        settle()
        assertEquals(250, model().current.title.length)
        val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        compose.onNodeWithTag("editorTitle").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val threeLines = layouts.first().getLineBottom(2)
        val titleHeight = node("editorTitle").size.height
        assertTrue("the title stops at three lines: $titleHeight px, three lines $threeLines px", titleHeight <= threeLines + 1f)
        val body = node("editorBody").boundsInRoot.height / dp
        assertTrue("the body is on screen with room to write: $body dp", body >= 120f)
    }

    /** Back from the preview the body shows its caret again (here at the end of a long text). */
    @Test
    @Config(qualifiers = "w360dp-h440dp")
    fun comingBackFromThePreviewShowsTheCaret() {
        launchSignedIn()
        openEditor()
        compose.onNodeWithTag("editorTitle").performTextInput("A long draft")
        compose.onNodeWithTag("editorBody").performClick()
        compose.onNodeWithTag("editorBody").performTextInput((1..30).joinToString("\n") { "Line $it of the draft" })
        settle()
        compose.onNodeWithTag("editorTitle").performScrollTo()
        compose.onNodeWithTag("previewToggle").performClick()
        waitFor("editorPreview")
        compose.onNodeWithTag("previewToggle").performClick()
        waitFor("editorBody")
        settle()
        fun node(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode()
        val caretBottom = bodyLine(model().current.body.length).second
        val top = node("editorBack").boundsInRoot.bottom
        val bottom = node("editorToolbar").boundsInRoot.top
        assertTrue("caret at $caretBottom within $top..$bottom", caretBottom in top..(bottom + 1f))
    }

    /** The quest chip and the words count share one row above the toolbar (owner 11-04), one line high. */
    private fun assertCountRowIsOneLine() {
        fun node(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode()
        waitFor("questChip")
        val count = node("wordsCount").boundsInRoot
        val chip = node("questChip").boundsInRoot
        val row = node("countRow").boundsInRoot
        assertEquals("one row: count $count, chip $chip", count.center.y, chip.center.y, 3f)
        assertTrue("chip leading, count trailing: $chip, $count", chip.right <= count.left)
        val lines = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        compose.onNode(hasText("Daily", substring = true) and androidx.compose.ui.test.hasAnyAncestor(hasTestTag("questChip")), useUnmergedTree = true)
            .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(lines) }
        assertEquals("the chip's text is one line", 1, lines.first().lineCount)
        assertTrue("the row is no taller than the chip: $row, $chip", row.height <= chip.height + 1f + 8f * compose.density.density)
    }

    @Test
    fun atLargeTextTheQuestChipTruncatesAndTheRowStaysOneLine() {
        org.robolectric.RuntimeEnvironment.setFontScale(2f)
        launchSignedIn()
        openEditor()
        compose.onNodeWithTag("editorBody").performTextInput("one two three four five six seven")
        settle()
        assertCountRowIsOneLine()
    }

    /** A reply (and an edit) has no poll; the rest keeps the owner's order. */
    @Test
    fun aReplysToolbarHasNoPollAndKeepsTheOrder() {
        launchSignedIn()
        openEditor(AppScreen.Editor.of("reply:alice/trending-one"))
        assertTrue(model().current.isReply)
        assertFalse(exists("toolPoll"))
        val order = listOf("toolFormat", "toolImage", "toolVideo", "toolAiAssist", "toolSnippets", "toolLink", "toolTranslate", "toolClear")
        val lefts = order.map { compose.onNodeWithTag(it, useUnmergedTree = true).fetchSemanticsNode().positionInRoot.x }
        assertEquals("toolbar order ${order.zip(lefts)}", lefts.sorted(), lefts)
    }

    @Test
    fun toolbarFormatsTheSelectionAndPreviewRendersTheBody() {
        launchSignedIn()
        openEditor()
        compose.onNodeWithTag("editorBody").performTextInput("hello world")
        compose.onNodeWithTag("editorBody").performTextInputSelection(TextRange(6, 11))
        compose.onNodeWithTag("toolFormat").performClick()
        compose.onNodeWithTag("formatBold").performClick()
        compose.onNodeWithTag("editorBody").assertTextContains("hello **world**")
        assertEquals(15, model().current.selection.start)
        compose.onNodeWithTag("formatItalic").performClick()
        compose.onNodeWithTag("editorBody").assertTextContains("hello **world****")
        // the link sheet refuses a non-link and inserts a real one at the caret
        compose.onNodeWithTag("toolLink").performClick()
        settle()
        compose.onNodeWithTag("linkUrl").performTextInput("not-a-link")
        tap("linkInsert")
        compose.onNodeWithTag("linkInvalid").assertExists()
        compose.onNodeWithTag("linkUrl").performTextReplacement("https://ecency.com")
        compose.onNodeWithTag("linkLabel").performTextInput("Ecency")
        tap("linkInsert")
        assertTrue(model().current.body.contains("[Ecency](https://ecency.com)"))
        compose.onNodeWithTag("previewToggle").performClick()
        waitFor("editorPreview")
        waitUntil { model().current.preview != null }
        compose.onNodeWithText("world", substring = true).assertExists()
        assertFalse(exists("editorToolbar"))
    }

    /**
     * Tester report: a link in the preview opens as in a published post (RN PostBody), not nothing. Mention chips
     * use the same onLink (PostBodyTest.mentionAndTagChipsRouteToProfileAndTag); this renderer draws none.
     */
    @Test
    fun linksInThePreviewOpenAsInAPost() {
        launchSignedIn()
        openEditor()
        compose.onNodeWithTag("editorBody").performTextInput("[Example page](https://example.com/page)")
        compose.onNodeWithTag("previewToggle").performClick()
        waitFor("editorPreview")
        waitUntil { model().current.preview != null }
        // a tap on the link's first letters: the link is a whole paragraph that starts at the left edge
        compose.onNodeWithText("Example page", substring = true).performTouchInput { click(androidx.compose.ui.geometry.Offset(12f, centerY)) }
        // an external link asks what to do, as in a post
        waitFor("linkSheet")
    }

    /** A label may say anything: the sheet shows the whole address before the mail app opens. */
    @Test
    fun aMailLinkShowsItsAddressAndOpensTheMailApp() {
        launchSignedIn()
        openEditor()
        compose.onNodeWithTag("editorBody").performTextInput("[Write to us](mailto:bob@example.com?subject=Hi)")
        compose.onNodeWithTag("previewToggle").performClick()
        waitFor("editorPreview")
        waitUntil { model().current.preview != null }
        compose.onNodeWithText("Write to us", substring = true).performTouchInput { click(androidx.compose.ui.geometry.Offset(12f, centerY)) }
        waitFor("linkSheet")
        compose.onNodeWithText("mailto:bob@example.com?subject=Hi").assertExists()
        compose.onNodeWithTag("linkExplore").assertDoesNotExist()
        compose.onNodeWithTag("linkSystem").performClick()
        waitUntil { mails.isNotEmpty() }
        assertEquals(listOf("mailto:bob@example.com?subject=Hi"), mails.toList())
    }

    /** The sheet shows the address to its end, however long it is. */
    @Test
    fun aLongMailLinkIsShownToItsEnd() {
        launchSignedIn()
        openEditor()
        val address = "mailto:bob@example.com?subject=${"Hello+".repeat(60)}&cc=carol@example.com"
        compose.onNodeWithTag("editorBody").performTextInput("[Write to us]($address)")
        compose.onNodeWithTag("previewToggle").performClick()
        waitFor("editorPreview")
        waitUntil { model().current.preview != null }
        compose.onNodeWithText("Write to us", substring = true).performTouchInput { click(androidx.compose.ui.geometry.Offset(12f, centerY)) }
        waitFor("linkSheet")
        val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        compose.onNodeWithText(address).performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertEquals("no line is left out", Int.MAX_VALUE, layouts.single().layoutInput.maxLines)
        compose.onNodeWithTag("linkSystem").performScrollTo().performClick()
        waitUntil { mails.isNotEmpty() }
        assertEquals(listOf(address), mails.toList())
    }

    /** An author sees all of a long post, drawn as it is scrolled. */
    @Test
    fun aLongPostIsPreviewedToItsEnd() {
        launchSignedIn()
        openEditor()
        compose.onNodeWithTag("editorBody").performTextInput((1..700).joinToString("\n\n") { "Line $it" })
        compose.onNodeWithTag("previewToggle").performClick()
        waitFor("editorPreview")
        waitUntil { model().current.preview != null }
        settle()
        assertTrue("drawn at once: ${compose.onAllNodes(hasText("Line ", substring = true)).fetchSemanticsNodes().size}", compose.onAllNodes(hasText("Line ", substring = true)).fetchSemanticsNodes().size < 200)
        compose.scrollListTo("editorPreview", hasText("Line 700"))
        compose.onNodeWithText("Line 700").assertExists()
    }

    @Test
    fun snippetsAndGalleryImagesGoInAtTheCaret() {
        launchSignedIn()
        openEditor()
        compose.onNodeWithTag("editorBody").performTextInput("start")
        compose.onNodeWithTag("toolSnippets").performClick()
        waitFor("snippet:Footer")
        tap("snippet:Footer")
        assertEquals("start\nThanks for reading!\n", model().current.body)
        compose.onNodeWithTag("toolImage").performClick()
        waitFor("galleryImage:https://images.example/one.jpg")
        compose.onNodeWithTag("openGallery", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("openFiles", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("openCamera", useUnmergedTree = true).assertExists()
        tap("galleryImage:https://images.example/one.jpg")
        assertTrue(model().current.body.contains("![](https://images.example/one.jpg)"))
    }

    @Test
    fun aSnippetThatIsNotSavedStaysInItsWindow() {
        launchSignedIn()
        openEditor()
        compose.onNodeWithTag("toolSnippets").performClick()
        waitFor("snippet:Footer")
        tap("snippetAdd")
        compose.onNodeWithTag("snippetTitle").performTextInput("Greeting")
        compose.onNodeWithTag("snippetBody").performTextInput("Hello from here")
        apiDown = true
        tap("snippetSave")
        waitUntil { api.any { it.first == "fragments-add" } }
        settle()
        assertTrue("the text is still there", exists("snippetBody", "Hello from here"))
        apiDown = false
        tap("snippetSave")
        waitUntil { !exists("snippetBody") }
        assertEquals(2, api.count { it.first == "fragments-add" && "Hello from here" in it.second })
    }

    /** RN uploadsGalleryContent: "Delete" asks before it takes the marked images off the uploads. */
    @Test
    fun uploadedImagesAreDeletedOnlyAfterTheQuestion() {
        fun deletes() = api.count { it.first == "images-delete" }
        launchSignedIn()
        openEditor()
        compose.onNodeWithTag("toolImage").performClick()
        val image = "galleryImage:https://images.example/one.jpg"
        waitFor(image)
        fun mark() = compose.onNodeWithTag(image, useUnmergedTree = true).performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnLongClick)
        mark()
        tap("deleteImages")
        assertEquals("nothing goes before the answer", 0, deletes())
        tap("deleteImagesCancel")
        assertFalse("Cancel ends the selection", exists("deleteImages"))
        mark()
        tap("deleteImages")
        tap("deleteImagesConfirm")
        waitUntil { deletes() == 1 }
    }

    /** Only an account that has none reads "No Snippets Found" or "Nothing here": a list that did not load says so, with Retry. */
    @Test
    fun snippetsAndDraftsThatDidNotLoadSaySo() {
        fun retries() = compose.onAllNodes(hasText(com.ecency.core.app.UiCopy.RETRY)).fetchSemanticsNodes().size
        launchSignedIn()
        openEditor()
        apiDown = true
        compose.onNodeWithTag("toolSnippets").performClick()
        waitUntil { retries() > 0 }
        assertFalse(exists("snippetsEmpty"))
        assertEquals("Retry reads the list again, nothing else", 0, compose.onAllNodes(hasText(com.ecency.core.app.UiCopy.LOAD_MORE)).fetchSemanticsNodes().size)
        apiDown = false
        compose.onNodeWithText(com.ecency.core.app.UiCopy.RETRY).performClick()
        waitFor("snippet:Footer")
        assertEquals(0, retries())
        tap("snippet:Footer")
        apiDown = true
        push(AppScreen.Drafts())
        waitUntil { retries() > 0 }
        assertFalse(exists("draftsEmpty"))
    }

    @Test
    fun anUploadShowsProgressBlocksPublishingAndCanBeCancelled() {
        launchSignedIn()
        openEditor()
        write()
        val uploads = editorEntry().peek<UploadsModel>("uploads")!!
        compose.runOnUiThread { uploads.upload(listOf(PickedImage(ByteArray(8), "photo.jpg", "image/jpeg", 800, 600)), insert = true) }
        waitFor("uploadProgress")
        assertTrue(model().current.body.contains("![](Uploading... photo.jpg)"))
        assertFalse("publishing waits for the upload", exists("editorSubmit"))
        compose.onNodeWithTag("cancelUpload").performClick()
        waitUntil { model().current.uploading == 0 }
        assertFalse(model().current.body.contains("Uploading..."))
        compose.onNodeWithTag("editorSubmit").assertIsEnabled()
        // and one that finishes becomes the image
        compose.runOnUiThread { uploads.upload(listOf(PickedImage(ByteArray(8), "done.jpg", "image/jpeg", 800, 600)), insert = true) }
        waitFor("uploadProgress")
        uploadGate.complete(Unit)
        waitUntil { model().current.body.contains("![](https://images.example/done.jpg)") }
    }

    @Test
    fun leavingSavesTheDraftAndAFailedSaveKeepsItOnTheDevice() {
        launchSignedIn()
        openEditor()
        write(title = "Kept", body = "do not lose me")
        compose.onNodeWithTag("editorBack").performClick()
        waitUntil { api.any { it.first == "drafts-add" } }
        assertTrue(api.last { it.first == "drafts-add" }.second.contains("do not lose me"))
        waitUntil { storage.values.isEmpty() }

        apiDown = true
        openEditor()
        write(title = "Offline", body = "still here")
        compose.onNodeWithTag("editorBack").performClick()
        waitUntil { storage.values.containsKey(LocalDrafts.key("tester", LocalDrafts.NEW_POST)) }
        // the editor opens with it again, as after a crash or process death (the model is new)
        openEditor()
        waitUntil { model().current.title == "Offline" }
        compose.onNodeWithTag("editorBody").assertTextContains("still here")
        compose.onNodeWithTag("tag:test").assertExists()
    }

    @Test
    fun anAccountSwitchClosesTheEditorWithoutPublishingAndKeepsTheDraftForItsOwner() {
        launchSignedIn()
        openEditor()
        write(title = "Mine", body = "written as tester")
        val mine = model()
        // switchTo runs on the main dispatcher, which is this thread: start it, then let the looper run
        @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
        kotlinx.coroutines.GlobalScope.launch(Dispatchers.Main) { env.session.switchTo("second") }
        waitUntil { env.session.current.username == "second" && navigator.top.screen == null }
        assertTrue("the editor left with its account", navigator.state.screens.none { it is AppScreen.Editor })
        compose.runOnUiThread { mine.submit() }
        settle()
        assertTrue(node.broadcasts().isEmpty())
        waitUntil { storage.values.containsKey(LocalDrafts.key("tester", LocalDrafts.NEW_POST)) }
        // the other account's editor starts empty
        openEditor()
        waitUntil { !model().current.loading }
        assertEquals("second", model().current.owner)
        assertEquals("", model().current.title)
        assertEquals("", model().current.body)
        assertNull(storage.values[LocalDrafts.key("second", LocalDrafts.NEW_POST)])
    }

    /** The key and the upload's address in the same frame: the field had not taken the address over yet. */
    @Test
    fun aKeyTypedAsAnUploadFinishesKeepsThePicture() {
        launchSignedIn()
        openEditor()
        write(body = "Look: ")
        fun media(status: com.ecency.core.editor.MediaInsertStatus, url: String = "") = listOf(com.ecency.core.editor.MediaInsert(url = url, filename = "a.jpg", status = status))
        compose.runOnUiThread { model().insertMedia(media(com.ecency.core.editor.MediaInsertStatus.UPLOADING)) }
        waitUntil { "Uploading..." in bodyView().text.toString() }
        compose.runOnUiThread {
            model().insertMedia(media(com.ecency.core.editor.MediaInsertStatus.READY, "https://images.example/a.jpg"))
            bodyView().append("so")
            bodyView().setSelection(2)
        }
        settle()
        val body = model().current.body
        assertTrue(body, "![](https://images.example/a.jpg)" in body && body.trim().endsWith("so") && "Uploading" !in body)
        waitUntil { bodyView().text.toString() == body }
        assertEquals(2, bodyView().selectionStart)
        assertEquals(2, model().current.selection.start)
        compose.runOnUiThread { bodyView().text.insert(2, "!") }
        settle()
        assertEquals(body.substring(0, 2) + "!" + body.substring(2), model().current.body)
    }

    @Test
    fun anUploadThatNeverFinishedIsAskedAboutBeforePublishing() {
        launchSignedIn()
        openEditor()
        write(body = "Before\n![](Uploading... a.jpg)\nafter")
        compose.runOnUiThread { model().submit() }
        waitFor("uploadUnfinishedText")
        assertTrue(node.broadcasts().isEmpty())
        tap("publishWithoutUpload")
        waitUntil { node.broadcasts().isNotEmpty() }
        assertFalse(exists("uploadUnfinishedText"))
    }

    @Test
    fun leavingAsksWhileAPictureUploads() {
        launchSignedIn()
        openEditor()
        write(title = "A title", body = "Start")
        val uploads = editorEntry().peek<com.ecency.core.app.UploadsModel>("uploads")!!
        compose.runOnUiThread { uploads.upload(listOf(PickedImage(byteArrayOf(1), "a.jpg", "image/jpeg", 4, 3)), insert = true) }
        waitUntil { model().current.uploading == 1 }
        compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        waitFor("leaveYes")
        tap("leaveNo")
        assertTrue(navigator.screens.last() is AppScreen.Editor)
        assertTrue("Uploading..." in model().current.body)
        compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        waitFor("leaveYes")
        tap("leaveYes")
        waitUntil { navigator.screens.none { it is AppScreen.Editor } }
    }

    /** A template's or an old draft's poll that is over: the question leads to the poll sheet, which has a new end ready. */
    @Test
    fun aPollThatIsOverLeadsToThePollSheet() {
        launchSignedIn()
        openEditor()
        write()
        compose.runOnUiThread { model().setPoll(com.ecency.core.editor.PollDraft(title = "Tea or coffee?", choices = listOf("Tea", "Coffee"), endTime = "2020-01-01T00:00:00.000Z")) }
        compose.runOnUiThread { model().submit() }
        waitFor("pollEndedText")
        assertTrue(node.broadcasts().isEmpty())
        tap("pollEndedChange")
        waitFor("pollSheet")
        assertFalse(exists("pollEndedText"))
        compose.onNodeWithTag("pollAttach").performScrollTo()
        tap("pollAttach")
        assertFalse(model().current.poll!!.isOverAt(System.currentTimeMillis() + 6L * 24 * 60 * 60 * 1000))
        assertEquals("Tea or coffee?", model().current.poll!!.title)
        compose.runOnUiThread { model().submit() }
        waitUntil { node.broadcasts().size == 1 }
    }

    /** Post options shows every share the post goes out with, the saved Ecency support included, and what is left. */
    @Test
    fun postOptionsListsTheSavedSupportShare() {
        supportPercent = 5
        launchSignedIn()
        openEditor()
        write(body = "Watch this: https://play.3speak.tv/embed?v=spike-alice/vid123")
        waitUntil { model().current.supportPercent == 5.0 }
        compose.onNodeWithTag("postOptions").performClick()
        waitFor("optionsSheet")
        compose.onNodeWithTag("benef:ecency", useUnmergedTree = true).performScrollTo()
        assertTrue(exists("benef:threespeakfund"))
        assertFalse("the video asks for its share", exists("benefRemove:threespeakfund"))
        compose.onNodeWithTag("benef:tester", useUnmergedTree = true).onChildren().assertAny(hasText("84%"))
        tap("benefRemove:ecency")
        assertFalse(exists("benef:ecency"))
        compose.onNodeWithTag("benef:tester", useUnmergedTree = true).onChildren().assertAny(hasText("89%"))
    }

    /** A share picked as a blog post while a new post is open goes into that post, not into the next one. */
    @Test
    fun aShareForABlogPostLandsInTheNewPostThatIsOpen() {
        launchSignedIn()
        openEditor()
        compose.runOnUiThread { model().setBody("my own words", com.ecency.core.editor.TextSelection(12, 12)) }
        fun share(text: String) {
            compose.runOnUiThread { env.share.receive(listOf(text), emptyList()) }
            waitUntil { env.share.current.choosing }
            compose.runOnUiThread { env.share.choose(com.ecency.core.app.ShareTarget.BLOG) }
        }
        share("https://example.com/one")
        waitUntil { "https://example.com/one" in model().current.body }
        share("https://example.com/two")
        waitUntil { "https://example.com/two" in model().current.body }
        assertTrue(model().current.body, "my own words" in model().current.body && "https://example.com/one" in model().current.body)
        assertEquals("one editor", 1, navigator.screens.size)
    }

    /** The unfinished new post and one written from a template, both only on this device: each row opens its own text. */
    @Test
    fun everyPostKeptOnTheDeviceHasARowThatOpensIt() {
        launchSignedIn()
        kotlinx.coroutines.runBlocking {
            env.localDrafts.save("tester", LocalDrafts.NEW_POST, com.ecency.core.app.LocalDraft(title = "Half written", body = "my own words", updated = 1))
            env.localDrafts.save("tester", LocalDrafts.template("t1"), com.ecency.core.app.LocalDraft(title = "Week 40", body = "a week of news", updated = 2))
        }
        push(AppScreen.Drafts())
        waitFor("draftRow:Half written")
        tap("draftRow:Week 40")
        waitFor("editorBody")
        waitUntil { model().current.body == "a week of news" }
        compose.runOnUiThread { navigator.back() }
        tap("draftRow:Half written")
        waitFor("editorBody")
        waitUntil { model().current.body == "my own words" }
    }

    /**
     * #3782, RN draftsScreen `onEndReached`: scrolling down loads the older pages, with no button to find; on Android
     * that button sat under the navigation bar, where taps reach the system's buttons.
     */
    @Test
    fun theDraftsListLoadsOlderPagesAsItScrolls() {
        draftPages = 3
        launchSignedIn()
        push(AppScreen.Drafts())
        waitFor("draftRow:Draft 1")
        assertFalse("no button: the next page loads at the end", exists("draftsMore"))
        repeat(30) {
            if (!exists("draftRow:Draft 60")) {
                compose.onNodeWithTag("draftsList").performTouchInput { swipeUp() }
                settle()
            }
        }
        waitFor("draftRow:Draft 60")
        assertEquals("each page once", 3, api.count { it.first.startsWith("drafts?") })
    }

    /**
     * Review (#3782): a refresh that cancels a next page in flight and brings back as many rows still asks for that page
     * when the end is in view (the Templates tab: one template on the first page, more on the second).
     */
    @Test
    fun aRefreshDuringANextPageStillLoadsItAfterwards() {
        draftPages = 2
        templateDrafts = setOf(1, 25)
        val gate = CompletableDeferred<Unit>()
        laterDraftPages = gate
        launchSignedIn()
        push(AppScreen.Drafts(tab = 2))
        waitFor("draftRow:Template 1")
        waitUntil { api.count { it.first.startsWith("drafts?") && "offset=20" in it.first } == 1 }
        compose.runOnUiThread { navigator.top.peek<com.ecency.core.app.DraftsModel>("drafts")!!.refresh() }
        settle()
        gate.complete(Unit)
        waitFor("draftRow:Template 25")
    }

    /** #3782: with 3-button navigation the list's end and the Delete button sit above the system's buttons. */
    @Test
    fun theDraftsListEndsAboveTheNavigationBar() {
        draftPages = 1
        launchSignedIn()
        push(AppScreen.Drafts())
        waitFor("draftRow:Draft 1")
        val bar = with(compose.density) { 48.dp.roundToPx() }
        compose.runOnUiThread {
            val insets = androidx.core.view.WindowInsetsCompat.Builder()
                .setInsets(androidx.core.view.WindowInsetsCompat.Type.navigationBars(), androidx.core.graphics.Insets.of(0, 0, 0, bar))
                .build()
            androidx.core.view.ViewCompat.dispatchApplyWindowInsets(compose.activity.window.decorView, insets)
        }
        settle()
        val window = compose.onRoot().fetchSemanticsNode().boundsInRoot.bottom
        repeat(10) { compose.onNodeWithTag("draftsList").performTouchInput { swipeUp() }; settle() }
        val last = compose.onNodeWithTag("draftRow:Draft 20").fetchSemanticsNode().boundsInRoot
        assertTrue("the last row ${last.bottom} ends above the bar at ${window - bar}", last.bottom <= window - bar + 1)
        compose.onNodeWithTag("draftRow:Draft 20").performTouchInput { longClick() }
        settle()
        val delete = compose.onNodeWithTag("deleteSelected").fetchSemanticsNode().boundsInRoot
        assertTrue("the Delete button ${delete.bottom} ends above the bar at ${window - bar}", delete.bottom <= window - bar + 1)
    }

    @Test
    fun draftsScreenOpensDeletesAndListsSchedules() {
        launchSignedIn()
        push(AppScreen.Drafts())
        waitFor("draftRow:Saved draft")
        compose.onNodeWithTag("delete:Saved draft", useUnmergedTree = true).performClick()
        compose.onNodeWithText("Are you sure you want to remove?").assertExists()
        compose.onNodeWithTag("confirmAction").assertTextContains("Delete")
        tap("confirmAction")
        waitUntil { api.any { it.first == "drafts-delete" && it.second.contains("\"d1\"") } }
        compose.onNodeWithTag("draftsTab:Schedules").performClick()
        waitFor("draftRow:Later post")
        compose.onNodeWithTag("scheduleStatus:Later post", useUnmergedTree = true).assertTextContains("Pending")
        compose.onNodeWithTag("draftRow:Later post").performClick()
        compose.onNodeWithText("Are you sure to move to drafts?").assertExists()
        compose.onNodeWithTag("confirmAction").assertTextContains("Move")
        tap("confirmAction")
        waitUntil { api.any { it.first == "schedules-move" } }
        // a draft opens in the editor with its saved options
        push(AppScreen.Editor.of("draft:d1"))
        waitFor("editorBody")
        waitUntil { model().current.title == "Saved draft" }
        compose.onNodeWithTag("editorBody").assertTextContains("draft body")
        assertEquals(com.ecency.core.editor.RewardType.POWER_UP, model().current.reward)
        compose.onNodeWithTag("postOptions").performClick()
        waitFor("optionsSheet")
        compose.onNodeWithTag("thumbHint", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("benef:tester", useUnmergedTree = true).assertExists()
    }

    // A short window (a phone with the keyboard up, or larger text): a sheet's last control must stay reachable by a
    // real tap (performScrollTo, then performClick).

    @Test
    @Config(qualifiers = "w360dp-h400dp")
    fun onAShortWindowTheTranslateSheetScrollsToApply() {
        launchSignedIn(fontScale = 1.3f)
        openEditor()
        write(body = longBody)
        compose.onNodeWithTag("toolTranslate").performScrollTo().performClick()
        waitFor("translateRun")
        settle()
        compose.onNodeWithTag("translateRun").performScrollTo().assertIsDisplayed().performClick()
        waitFor("translatePreview")
        compose.onNodeWithTag("translateApply").performScrollTo().assertIsDisplayed().performClick()
        waitUntil { !exists("translateSheet") }
    }

    @Test
    @Config(qualifiers = "w360dp-h400dp")
    fun onAShortWindowTheDictationSheetScrollsToItsMainButtonAndHasNoDone() {
        launchSignedIn(fontScale = 1.3f)
        openEditor()
        write(body = "Typed.")
        openFromAiAssist("aiToolDictate")
        waitFor("dictationMain")
        settle()
        compose.onNodeWithTag("dictationMain").performScrollTo().assertIsDisplayed()
        // the transcript goes in on stop and swiping down closes the sheet, so there is no Done
        assertFalse("no Done button", exists("dictationDone"))
    }

    @Test
    fun theDictationSheetClosesFromItsDragHandle() {
        launchSignedIn()
        openEditor()
        write(body = "Typed.")
        openFromAiAssist("aiToolDictate")
        waitFor("dictationMain")
        settle()
        // no Done button: the sheet closes by its drag handle (swipe, or TalkBack's dismiss), which goes through the
        // same confirmValueChange as a swipe
        dismissSheet()
        settle()
        waitUntil { !exists("dictationSheet") }
    }

    @Test
    fun theDictationSheetDoesNotCloseWhileItsPaidTranscriptionRuns() {
        val gate = CompletableDeferred<Unit>()
        transcribeGate = gate
        launchSignedIn()
        openEditor()
        write(body = "Typed.")
        openFromAiAssist("aiToolDictate")
        waitFor("dictationMain")
        // Record does nothing until the price is in (a tap before it was lost on a loaded machine), as the other tests wait
        waitUntil { compose.onAllNodes(hasText("15 Points per 30 seconds"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        record()
        tap("dictationMain")
        waitUntil { transcribed.size == 1 }
        waitFor("dictationTranscribing")
        // swipe, back and TalkBack's dismiss all ask the sheet state to hide; while the points are being spent it
        // refuses, so the sheet stays on screen (without the guard Material hides it and onDismissRequest ignores that)
        dismissSheet()
        settle()
        compose.onNodeWithTag("dictationMain").assertIsDisplayed()
        assertTrue("the transcription is still on screen", exists("dictationTranscribing"))
        gate.complete(Unit)
        waitUntil { model().current.body == "Typed. Spoken words." }
        waitUntil { !exists("dictationTranscribing") }
        dismissSheet()
        settle()
        waitUntil { !exists("dictationSheet") }
    }

    /** The drag handle's dismiss action: injected touches do not reach a sheet window under Robolectric. */
    private fun dismissSheet() {
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss), useUnmergedTree = true).onLast()
            .performSemanticsAction(SemanticsActions.Dismiss)
    }

    @Test
    @Config(qualifiers = "w360dp-h400dp")
    fun onAShortWindowTheVideoSheetScrollsToUpload() {
        launchSignedIn(fontScale = 1.3f)
        openEditor()
        write(body = "Start")
        compose.onNodeWithTag("toolVideo").performScrollTo().performClick()
        waitFor("videoChoose")
        val video = editorEntry().peek<com.ecency.core.app.VideoUploadModel>("video")!!
        val bytes = ByteArray(1_000) { (it % 31).toByte() }
        compose.runOnUiThread {
            val pick = video.pick(com.ecency.core.app.PickedVideo(object : com.ecency.core.api.speak.TusSource {
                override val name = "holiday.mp4"
                override val size = bytes.size.toLong()
                override fun read(offset: Long, length: Int) = bytes.copyOfRange(offset.toInt(), offset.toInt() + length)
            }, 12_000))!!
            video.setThumbs(pick, (1..3).map { PickedImage(byteArrayOf(it.toByte()), "frame$it.jpg", "image/jpeg", 16, 9) })
        }
        waitFor("videoStart")
        settle()
        compose.onNodeWithTag("videoStart").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("videoClose").performScrollTo().assertIsDisplayed().performClick()
        waitUntil { !exists("videoSheet") }
    }
}
