package com.ecency.app

import android.content.Intent
import android.net.Uri
import android.webkit.MimeTypeMap
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.intercept.Interceptor
import coil3.request.ErrorResult
import coil3.request.ImageResult
import com.ecency.app.ui.AppHost
import com.ecency.app.ui.DappWeb
import com.ecency.app.ui.DappWebViews
import com.ecency.app.ui.EcencyApp
import com.ecency.app.ui.Navigator
import com.ecency.app.ui.QrDecoder
import com.ecency.core.app.AppScreen
import com.ecency.core.app.AppTab
import com.ecency.core.app.DappBrowserModel
import com.ecency.core.app.EditorKind
import com.ecency.core.app.QrScanModel
import com.ecency.core.app.Questions
import com.ecency.core.secure.AuthType
import com.ecency.core.secure.KeyVault
import com.ecency.core.secure.PinLock
import com.ecency.core.secure.VaultAccount
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.Collections

/** The dApp browser and its bridge, the QR scanner, share intents and the proposal card, against a scripted node. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlatformFlowsTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val node = TestNode()
    private val env by lazy { node.env() }
    private val navigator = Navigator()
    private val opened: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val host = object : AppHost {
        override fun openExternal(url: String) { opened += url }
        override fun toast(text: String) {}
        override fun copy(text: String) {}
    }

    @Before
    fun setUp() {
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
    fun tearDown() = SingletonImageLoader.reset()

    private fun exists(tag: String) = compose.onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun idleMain() = Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

    private fun waitFor(tag: String) {
        compose.await("exists($tag)") { idleMain(); exists(tag) }
        compose.waitForIdle()
    }

    private fun settle() {
        compose.mainClock.advanceTimeBy(2_000)
        idleMain()
        compose.waitForIdle()
    }

    /** The sheet's question is in view for [millis]. */
    private fun inView(millis: Long = Questions.WAIT_MILLIS) = Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(millis))

    /** A tap inside a modal sheet: its window takes no injected touches under Robolectric. */
    private fun tap(tag: String) {
        settle()
        compose.onNodeWithTag(tag).performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        settle()
    }

    private fun launchSignedIn(fontScale: Float = 1f) {
        node.signIn()
        compose.setContent {
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(androidx.compose.ui.platform.LocalDensity.current.density, fontScale)) {
                EcencyApp(env, host, navigator)
            }
        }
        compose.await("signed in") { idleMain(); env.session.current.username == "tester" }
        waitFor("card:alice/trending-one")
    }

    private fun push(screen: AppScreen) = compose.runOnUiThread { navigator.push(screen) }

    private fun browser(): DappBrowserModel = navigator.top.peek<DappBrowserModel>("browser")!!

    private class Page {
        val answers: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val reply = DappBrowserModel.BridgeReply { answers += it }
        fun lastError(): String? = answers.lastOrNull()?.let { Json.parseToJsonElement(it).jsonObject["response"]!!.jsonObject["error"]?.jsonPrimitive?.contentOrNull }
    }

    // ---- the browser ----

    @Test
    fun exploreOpensTheBrowserHomeAndADappOpensInTheTab() {
        launchSignedIn()
        push(AppScreen.Explore)
        waitFor("dapp:PeakD")
        compose.onNodeWithTag("dapp:PeakD").performClick()
        compose.await("tab on peakd") { idleMain(); browser().current.activeTab.url == "https://peakd.com" }
        waitFor("dappPage")
        waitFor("browserUrl")
        assertTrue(exists("browserLock"))
        compose.onNodeWithTag("browserAddTab").performClick()
        compose.await("two tabs") { idleMain(); browser().current.tabs.size == 2 }
        waitFor("dapp:Ecency")
        val first = browser().current.tabs.first().id
        compose.onNodeWithTag("browserTab:$first").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        compose.await("first tab") { idleMain(); browser().current.activeTabId == first }
        compose.onNodeWithTag("browserCloseTab:$first", useUnmergedTree = true).performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        compose.await("one tab") { idleMain(); browser().current.tabs.size == 1 }
    }

    /** Owner request: Explore closed and opened again in the session shows the tabs it had, each page loading when shown. */
    @Test
    fun exploreOpenedAgainShowsItsTabs() {
        launchSignedIn()
        push(AppScreen.Explore)
        waitFor("dapp:PeakD")
        compose.onNodeWithTag("dapp:PeakD").performClick()
        compose.await("tab on peakd") { idleMain(); browser().current.activeTab.url == "https://peakd.com" }
        val first = browser().current.activeTabId
        compose.onNodeWithTag("browserAddTab").performClick()
        compose.await("two tabs") { idleMain(); browser().current.tabs.size == 2 }
        // the new tab is on the directory: its first header button closes Explore
        compose.onNodeWithTag("browserHome").performClick()
        compose.await("Explore closed") { idleMain(); navigator.state.stack.none { it.screen == AppScreen.Explore } }
        settle()

        push(AppScreen.Explore)
        waitFor("dapp:PeakD")
        assertEquals(listOf("https://peakd.com", null), browser().current.tabs.map { it.url })
        compose.onNodeWithTag("browserTab:$first").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        compose.await("the kept page shows") { idleMain(); browser().current.activeTabId == first }
        waitFor("dappPage")
    }

    private fun pages(v: android.view.View = compose.activity.window.decorView): List<WebView> = when (v) {
        is WebView -> listOf(v)
        is android.view.ViewGroup -> (0 until v.childCount).flatMap { pages(v.getChildAt(it)) }
        else -> emptyList()
    }

    /** Home drops the page with its web view, and the next pick loads, also when both were their tab's first load. */
    @Test
    fun homeDropsThePageAndTheNextPickLoads() {
        launchSignedIn()
        push(AppScreen.Explore)
        waitFor("dapp:PeakD")
        compose.onNodeWithTag("dapp:PeakD").performClick()
        waitFor("dappPage")
        val left = pages().single()
        assertEquals("https://peakd.com", Shadows.shadowOf(left).lastLoadedUrl)

        compose.onNodeWithTag("browserHome").performClick()
        waitFor("dapp:Ecency")
        compose.await("the page left behind is gone") { idleMain(); Shadows.shadowOf(left).wasDestroyCalled() }

        compose.onNodeWithTag("dapp:Ecency").performClick()
        waitFor("dappPage")
        val next = pages().single()
        assertTrue("a view of its own", next !== left)
        assertEquals("https://ecency.com", Shadows.shadowOf(next).lastLoadedUrl)
    }

    /** Issue #3701: a page whose renderer ended does not end the app; the tab shows the failed state and Retry. */
    @Test
    fun aPageWhoseRendererEndedShowsTheFailedStateAndRetryBuildsANewView() {
        launchSignedIn()
        push(AppScreen.DappBrowser("https://dapp.example/"))
        waitFor("dappPage")
        val web = pages().single()
        var handled = false
        compose.runOnUiThread {
            handled = Shadows.shadowOf(web).webViewClient.onRenderProcessGone(web, RendererGone)
        }
        assertTrue("the app goes on", handled)
        waitFor("browserError")
        assertTrue(pages().isEmpty())
        tap("browserRetry")
        waitFor("dappPage")
        val again = pages().single()
        assertTrue("a new view", again !== web)
    }

    private object RendererGone : android.webkit.RenderProcessGoneDetail() {
        override fun didCrash() = true
        override fun rendererPriorityAtExit() = 0
    }

    @Test
    fun theWebViewIsLockedDown() {
        launchSignedIn()
        push(AppScreen.DappBrowser("https://dapp.example/"))
        waitFor("dappPage")
        val model = browser()
        val view = WebView(compose.activity)
        DappWeb.create(compose.activity, model.current.activeTabId, model) {}.let { web ->
            val s = web.settings
            assertTrue(s.javaScriptEnabled)
            assertFalse(s.allowFileAccess)
            assertFalse(s.allowContentAccess)
            assertEquals(WebSettings.MIXED_CONTENT_NEVER_ALLOW, s.mixedContentMode)
            assertFalse(s.javaScriptCanOpenWindowsAutomatically)
            val client = Shadows.shadowOf(web).webViewClient
            fun request(url: String, gesture: Boolean = true) = object : WebResourceRequest {
                override fun getUrl(): Uri = Uri.parse(url)
                override fun isForMainFrame() = true
                override fun isRedirect() = false
                override fun hasGesture() = gesture
                override fun getMethod() = "GET"
                override fun getRequestHeaders(): Map<String, String> = emptyMap()
            }
            assertTrue("javascript: is blocked", client.shouldOverrideUrlLoading(web, request("javascript:alert(document.cookie)")))
            assertTrue("file: is blocked", client.shouldOverrideUrlLoading(web, request("file:///data/data/app.esteem.mobile.android/shared_prefs/x.xml")))
            assertTrue("intent: is blocked", client.shouldOverrideUrlLoading(web, request("intent://x#Intent;end")))
            assertFalse("https loads", client.shouldOverrideUrlLoading(web, request("https://dapp.example/next")))
            // the login link of the account e-mail: this app's link, which no page may open
            val login = "https://ecency.com/auth/app?username=tester&code=abc"
            assertTrue("not loaded by the page itself", client.shouldOverrideUrlLoading(web, request(login, gesture = false)))
            settle()
            assertNull(env.authLinks.current.prompt)
            assertTrue("nor from a tap", client.shouldOverrideUrlLoading(web, request(login)))
            waitFor("linkRefused")
            assertFalse("the website's own login loads", client.shouldOverrideUrlLoading(web, request("https://ecency.com/auth?code=abc&state=xyz")))
            web.destroy()
        }
        view.destroy()
    }

    @Test
    fun aBridgeRequestIsConfirmedInTheSheetBeforeAnythingIsSigned() {
        launchSignedIn()
        push(AppScreen.DappBrowser("https://dapp.example/"))
        waitFor("dappPage")
        val model = browser()
        val page = Page()
        compose.runOnUiThread {
            model.bridgeMessage(
                model.current.activeTabId, "https://dapp.example", true,
                """{"name":"swRequest_hive","request_id":3,"data":{"type":"vote","username":"tester","author":"alice","permlink":"trending-one","weight":10000,"domain":"https://ecency.com"}}""",
                page.reply,
            )
        }
        waitFor("bridgeConfirm")
        compose.onNodeWithTag("bridgeHost", useUnmergedTree = true).assertTextContains("dapp.example")
        compose.onNodeWithTag("bridgeAuthority", useUnmergedTree = true).assertTextContains("POSTING")
        assertTrue(node.broadcasts().isEmpty())
        settle()
        inView()
        tap("bridgeConfirmButton")
        compose.await("broadcast") { idleMain(); node.broadcasts().size == 1 }
        compose.await("answered") { idleMain(); page.answers.isNotEmpty() }
        assertNull(page.lastError())
        assertFalse(exists("bridgeConfirm"))
    }

    /** Its moment begins once the sheet stands still, however long that slides in. */
    @Test
    fun confirmWorksOnceTheSheetStoodStillForAMoment() {
        launchSignedIn()
        push(AppScreen.DappBrowser("https://dapp.example/"))
        waitFor("dappPage")
        val model = browser()
        val confirm = compose.onNodeWithTag("bridgeConfirmButton")
        compose.mainClock.autoAdvance = false
        compose.runOnUiThread {
            model.bridgeMessage(
                model.current.activeTabId, "https://dapp.example", true,
                """{"name":"swRequest_hive","request_id":3,"data":{"type":"vote","username":"tester","author":"alice","permlink":"trending-one","weight":10000}}""",
                Page().reply,
            )
        }
        compose.await("the sheet") { idleMain(); compose.mainClock.advanceTimeByFrame(); exists("bridgeConfirmButton") }
        repeat(4) { compose.mainClock.advanceTimeByFrame() }
        inView(3 * Questions.WAIT_MILLIS)
        confirm.assertIsNotEnabled()
        compose.mainClock.autoAdvance = true
        settle()

        inView(Questions.WAIT_MILLIS * 7 / 10)
        confirm.assertIsNotEnabled()
        inView(Questions.WAIT_MILLIS * 3 / 10)
        confirm.assertIsEnabled()
        tap("bridgeConfirmButton")
        compose.await("broadcast") { idleMain(); node.broadcasts().size == 1 }
    }

    /** Fast typing is ahead of the model's copy of the text, which then arrives a few letters late. */
    @Test
    fun theAddressKeepsWhatIsTypedWhileTheModelFollows() {
        launchSignedIn()
        push(AppScreen.DappBrowser("https://dapp.example/"))
        waitFor("dappPage")
        val model = browser()
        val field = compose.onNodeWithTag("browserUrl", useUnmergedTree = true)
        fun typed() = field.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.EditableText].text
        field.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.RequestFocus)
        compose.await("the field is in use") { idleMain(); model.current.urlFocused }
        settle()
        assertEquals("the whole address to edit", "https://dapp.example/", typed())
        field.performTextInput("other.exam")
        settle()
        assertEquals("the first letter replaces the old address", "other.exam", typed())
        compose.runOnUiThread { model.setUrlText("other.e") }
        settle()
        field.performTextInput("ple")
        settle()
        assertEquals("other.example", typed())
        assertEquals("other.example", model.current.urlText)
    }

    /** The end of a host says whose page it is: the address bar cuts a long one at its start, the sheet shows all of it. */
    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE) // real font metrics
    fun theEndOfALongHostShows() {
        launchSignedIn()
        push(AppScreen.DappBrowser("https://dapp.example/"))
        waitFor("dappPage")
        val model = browser()
        val long = "a-long-name.".repeat(6)
        val field = compose.onNodeWithTag("browserUrl", useUnmergedTree = true)
        fun picture(text: String): android.graphics.Bitmap {
            settle()
            return field.assertTextContains(text).captureToImage().asAndroidBitmap()
        }
        fun bar(host: String): android.graphics.Bitmap {
            compose.runOnUiThread { model.setUrlText("https://$host/"); model.submitUrl() }
            return picture(host)
        }
        val one = bar("sign-in.${long}one.example")
        assertFalse("the address bar shows the end", one.sameAs(bar("sign-in.${long}two.example")))
        assertTrue("and cuts the start", one.sameAs(bar("welcome.${long}one.example")))

        compose.runOnUiThread {
            model.bridgeMessage(
                model.current.activeTabId, "https://welcome.${long}one.example", true,
                """{"name":"swRequest_hive","request_id":3,"data":{"type":"vote","username":"tester","author":"alice","permlink":"trending-one","weight":100}}""",
                Page().reply,
            )
        }
        waitFor("bridgeHost")
        val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        compose.onNodeWithTag("bridgeHost", useUnmergedTree = true).performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val host = layouts.single()
        assertEquals("welcome.${long}one.example", host.layoutInput.text.text)
        assertFalse("the sheet shows all of it", host.isLineEllipsized(host.lineCount - 1) || host.hasVisualOverflow)
        tap("bridgeCancel")

        fun typed(text: String): android.graphics.Bitmap {
            field.performTextReplacement(text)
            return picture(text)
        }
        assertFalse("what is typed shows", typed("one").sameAs(typed("two")))
    }

    /** A request of several operations says how many, and Confirm comes after the last one, not beside the first. */
    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE) // real font metrics
    fun confirmComesAfterTheLastOperation() {
        launchSignedIn()
        push(AppScreen.DappBrowser("https://dapp.example/"))
        waitFor("dappPage")
        val model = browser()
        val votes = listOf("trending-one", "trending-two").joinToString { "[\"vote\",{\"voter\":\"tester\",\"author\":\"alice\",\"permlink\":\"$it\",\"weight\":100}]" }
        compose.runOnUiThread {
            model.bridgeMessage(
                model.current.activeTabId, "https://dapp.example", true,
                """{"name":"swRequest_hive","request_id":3,"data":{"type":"broadcast","username":"tester","method":"Posting","operations":[$votes]}}""",
                Page().reply,
            )
        }
        waitFor("bridgeConfirm")
        compose.onNodeWithTag("bridgeDetail-Operations", useUnmergedTree = true).assertTextContains("2")
        val last = compose.onAllNodesWithTag("bridgeField-weight", useUnmergedTree = true).onLast().fetchSemanticsNode()
        val confirm = compose.onNodeWithTag("bridgeConfirmButton").fetchSemanticsNode()
        assertTrue("the last row ends above Confirm", last.positionInRoot.y + last.size.height <= confirm.positionInRoot.y)
    }

    /** While it is in view it is the one question; covered by another screen it waits for the user to come back. */
    @Test
    fun aPagesQuestionHoldsOthersUpOnlyWhileItIsInView() {
        launchSignedIn()
        push(AppScreen.DappBrowser("https://dapp.example/"))
        waitFor("dappPage")
        val model = browser()
        compose.runOnUiThread {
            model.bridgeMessage(
                model.current.activeTabId, "https://dapp.example", true,
                """{"name":"swRequest_hive","request_id":3,"data":{"type":"vote","username":"tester","author":"alice","permlink":"trending-one","weight":10000}}""",
                Page().reply,
            )
        }
        waitFor("bridgeConfirmButton")
        val link = "ecency://auth-request?callback=otherapp://done"
        compose.runOnUiThread { env.authLinks.handleFromContent(link) }
        settle()
        assertNull(env.authLinks.current.prompt)

        push(AppScreen.Settings)
        compose.await("covered") { idleMain(); !exists("bridgeConfirmButton") }
        compose.runOnUiThread { env.authLinks.handleFromContent(link) }
        compose.await("the link's question") { idleMain(); env.authLinks.current.prompt != null }
        assertNotNull(model.current.prompt)
    }

    @Test
    fun aRequestThatEndsTheWitnessProxySaysSo() {
        launchSignedIn()
        push(AppScreen.DappBrowser("https://dapp.example/"))
        waitFor("dappPage")
        val model = browser()
        compose.runOnUiThread {
            model.bridgeMessage(
                model.current.activeTabId, "https://dapp.example", true,
                """{"name":"swRequest_hive","request_id":4,"data":{"type":"proxy","username":"tester","proxy":""}}""", Page().reply,
            )
        }
        waitFor("bridgeConfirm")
        compose.onNodeWithTag("bridgeField-proxy", useUnmergedTree = true).assertTextContains("[none]")
    }

    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE) // real font metrics
    fun aLongFieldIsShownWholeOnTheSheet() {
        launchSignedIn()
        push(AppScreen.DappBrowser("https://dapp.example/"))
        waitFor("dappPage")
        val model = browser()
        val json = " ".repeat(2_001) + """{"note":"${"x".repeat(1_500)}","to":"spike-mallory","quantity":"1000"}"""
        compose.runOnUiThread {
            model.bridgeMessage(
                model.current.activeTabId, "https://dapp.example", true,
                """{"name":"swRequest_hive","request_id":5,"data":{"type":"custom","id":"ssc-mainnet-hive","json":${kotlinx.serialization.json.JsonPrimitive(json)}}}""",
                Page().reply,
            )
        }
        waitFor("bridgeConfirm")
        val field = compose.onNodeWithTag("bridgeField-json", useUnmergedTree = true)
        field.performScrollTo()
        field.assertTextContains("spike-mallory", substring = true)
        val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        field.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        assertFalse("the value is not clipped (${layout.lineCount} lines)", layout.hasVisualOverflow || layout.isLineEllipsized(layout.lineCount - 1))
        assertTrue("the value runs past four lines", layout.lineCount > 4)
        assertTrue("its end is laid out", layout.layoutInput.text.text.endsWith("\"quantity\":\"1000\"}"))
    }

    @Test
    fun cancellingTheSheetRejectsTheRequest() {
        launchSignedIn()
        push(AppScreen.DappBrowser("https://dapp.example/"))
        waitFor("dappPage")
        val model = browser()
        val page = Page()
        compose.runOnUiThread {
            model.bridgeMessage(
                model.current.activeTabId, "https://dapp.example", true,
                """{"name":"swRequest_hive","request_id":4,"data":{"type":"vote","author":"alice","permlink":"trending-one","weight":100}}""",
                page.reply,
            )
        }
        waitFor("bridgeConfirm")
        tap("bridgeCancel")
        compose.await("rejected") { idleMain(); page.lastError() == DappBrowserModel.REJECTED }
        assertTrue(node.broadcasts().isEmpty())
    }

    @Test
    fun aPhishingDomainIsFlaggedOnTheSheet() {
        launchSignedIn()
        push(AppScreen.DappBrowser("https://leodefi.blogspot.com/"))
        waitFor("dappPage")
        val model = browser()
        compose.runOnUiThread {
            model.bridgeMessage(
                model.current.activeTabId, "https://leodefi.blogspot.com", true,
                """{"name":"swRequest_hive","request_id":1,"data":{"type":"vote","author":"alice","permlink":"trending-one","weight":100}}""",
                Page().reply,
            )
        }
        waitFor("bridgePhishing")
    }

    @Test
    fun anotherAppsLastingPermissionMessageIsFlaggedOnTheSheet() {
        launchSignedIn()
        push(AppScreen.DappBrowser("https://dapp.example/"))
        waitFor("dappPage")
        val model = browser()
        val message = kotlinx.serialization.json.JsonPrimitive("""{"signed_message":{"type":"posting","app":"other.app"},"authors":["tester"],"timestamp":1}""")
        compose.runOnUiThread {
            model.bridgeMessage(
                model.current.activeTabId, "https://dapp.example", true,
                """{"name":"swRequest_hive","request_id":1,"data":{"type":"signBuffer","message":$message,"method":"Posting"}}""",
                Page().reply,
            )
        }
        waitFor("bridgeWarning")
        assertTrue(exists("bridgeWarning"))
    }

    @Test
    fun onlyACommittedPageNamesTheTab() {
        launchSignedIn()
        push(AppScreen.DappBrowser("https://evil.example/"))
        waitFor("dappPage")
        val model = browser()
        val tab = model.current.activeTabId
        compose.runOnUiThread {
            val web = DappWeb.create(compose.activity, tab, model) {}
            val shadow = Shadows.shadowOf(web)
            val client = shadow.webViewClient
            client.doUpdateVisitedHistory(web, "https://evil.example/", false)
            shadow.pushEntryToHistory("https://evil.example/")
            // a navigation that started and was given up (the old document still runs) is no committed page
            client.onPageStarted(web, "https://ecency.com:8443/", null)
            client.onPageFinished(web, "https://ecency.com:8443/")
            assertEquals("https://evil.example/", model.current.activeTab.committedUrl)
            assertEquals("https://evil.example/", model.current.activeTab.url)
            // an address the user typed shows while it loads; it was a file, so the page before it is still open
            model.navigate("https://files.example/a.zip")
            assertEquals("files.example", model.current.displayUrl)
            shadow.webChromeClient!!.onProgressChanged(web, 100)
            assertEquals("evil.example", model.current.displayUrl)
            web.destroy()
        }
    }

    @Test
    fun aFramesMessageNeverReachesTheModel() {
        assertNull(DappWeb.mainFrameMessage(isMainFrame = false, data = "{}"))
        assertEquals("{}", DappWeb.mainFrameMessage(isMainFrame = true, data = "{}"))
    }

    // ---- a page's file button ----

    /** What a page's `<input type=file>` asks for. */
    private class FileInput(private val accept: List<String> = emptyList(), private val mode: Int = MODE_OPEN) : WebChromeClient.FileChooserParams() {
        override fun getMode() = mode
        override fun getAcceptTypes() = accept.toTypedArray()
        override fun isCaptureEnabled() = false
        override fun getTitle(): CharSequence? = null
        override fun getFilenameHint(): String? = null
        override fun createIntent() = Intent(Intent.ACTION_GET_CONTENT)
    }

    /** Every answer a page's file button got: the files, null for none. */
    private class FileAnswers : ValueCallback<Array<Uri>> {
        val got = mutableListOf<List<Uri>?>()
        override fun onReceiveValue(value: Array<Uri>?) { got += value?.toList() }
    }

    private fun openPage(): WebView {
        push(AppScreen.DappBrowser("https://dapp.example/"))
        waitFor("dappPage")
        return navigator.top.peek<DappWebViews>("webviews")!!.get(browser().current.activeTabId)!!
    }

    private fun choose(web: WebView, input: FileInput, answers: FileAnswers): Boolean {
        var taken = false
        compose.runOnUiThread { taken = Shadows.shadowOf(web).webChromeClient!!.onShowFileChooser(web, answers, input) }
        settle()
        return taken
    }

    private fun picker(): Intent? = Shadows.shadowOf(compose.activity).nextStartedActivityForResult?.intent

    private fun pick(picker: Intent, result: Intent?) {
        val code = if (result == null) android.app.Activity.RESULT_CANCELED else android.app.Activity.RESULT_OK
        compose.runOnUiThread { Shadows.shadowOf(compose.activity).receiveResult(picker, code, result) }
        settle()
    }

    @Test
    fun aPagesFileButtonOpensThePhonesPicker() {
        launchSignedIn()
        val web = openPage()
        Shadows.shadowOf(MimeTypeMap.getSingleton()).addExtensionMimeTypeMapping("pdf", "application/pdf")
        val answers = FileAnswers()
        assertTrue("the page's file button does something", choose(web, FileInput(listOf("image/*", ".PDF")), answers))
        val picker = picker()!!
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, picker.action)
        assertTrue(Intent.CATEGORY_OPENABLE in picker.categories)
        assertEquals(listOf("image/*", "application/pdf"), picker.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)!!.toList())
        assertFalse(picker.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false))
        assertTrue("nothing yet", answers.got.isEmpty())
        val photo = Uri.parse("content://docs.example/1")
        pick(picker, Intent().setData(photo))
        assertEquals(listOf<List<Uri>?>(listOf(photo)), answers.got)
        // a kind the phone does not know, or none: every file can be chosen
        for (accept in listOf(listOf("image/*", ".unheard"), listOf(""), emptyList())) {
            assertTrue(choose(web, FileInput(accept), FileAnswers()))
            assertNull("$accept", picker()!!.getStringArrayExtra(Intent.EXTRA_MIME_TYPES))
        }
    }

    /** A page reads what the user picked in another app's files, never what this app keeps. */
    @Test
    fun aPageNeverReadsTheAppsOwnFiles() {
        launchSignedIn()
        val web = openPage()
        val answers = FileAnswers()
        assertTrue(choose(web, FileInput(mode = WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE), answers))
        val picker = picker()!!
        assertTrue(picker.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false))
        val own = "${compose.activity.packageName}.editorfiles"
        val first = Uri.parse("content://docs.example/1")
        val second = Uri.parse("content://docs.example/2")
        val clip = android.content.ClipData.newRawUri("", first)
        for (u in listOf("content://$own/camera/x.jpg", "file:///data/data/x/shared_prefs/a.xml")) clip.addItem(android.content.ClipData.Item(Uri.parse(u)))
        clip.addItem(android.content.ClipData.Item(second))
        pick(picker, Intent().apply { clipData = clip })
        assertEquals(listOf<List<Uri>?>(listOf(first, second)), answers.got)
    }

    /** The web view opens no other chooser until this one is answered, and takes one answer only. */
    @Test
    fun everyFileButtonIsAnsweredOnce() {
        launchSignedIn()
        val web = openPage()
        val cancelled = FileAnswers()
        assertTrue(choose(web, FileInput(), cancelled))
        pick(picker()!!, null)
        assertEquals(listOf<List<Uri>?>(null), cancelled.got)
        // the page asked again before an answer came: the older one hears "none", the pick goes to the newer
        val older = FileAnswers()
        val newer = FileAnswers()
        assertTrue(choose(web, FileInput(), older))
        assertTrue(choose(web, FileInput(), newer))
        assertEquals(listOf<List<Uri>?>(null), older.got)
        assertTrue(newer.got.isEmpty())
        // the page closed while the picker was up
        compose.runOnUiThread { browser().home() }
        settle()
        assertEquals(listOf<List<Uri>?>(null), newer.got)
        pick(picker()!!, Intent().setData(Uri.parse("content://docs.example/1")))
        assertEquals(1, older.got.size)
        assertEquals(1, newer.got.size)
    }

    /** What the app does not take is left to the web view, which answers "none" itself: no answer of the app then. */
    @Test
    fun aFileButtonTheAppDoesNotTakeIsLeftToTheWebView() {
        launchSignedIn()
        val web = openPage()
        val answers = FileAnswers()
        assertFalse("nothing is saved for a page", choose(web, FileInput(mode = WebChromeClient.FileChooserParams.MODE_SAVE), answers))
        val model = browser()
        compose.runOnUiThread {
            model.bridgeMessage(
                model.current.activeTabId, "https://dapp.example", true,
                """{"name":"swRequest_hive","request_id":4,"data":{"type":"vote","username":"tester","author":"alice","permlink":"trending-one","weight":10000}}""",
                Page().reply,
            )
        }
        waitFor("bridgeConfirm")
        assertFalse("never over the request to sign", choose(web, FileInput(), answers))
        compose.runOnUiThread { model.reject(model.current.prompt!!.id) }
        settle()
        assertNull(picker())
        // a phone without a document picker
        Shadows.shadowOf(compose.activity.application).checkActivities(true)
        assertFalse(choose(web, FileInput(), answers))
        assertTrue(answers.got.isEmpty())
    }

    /** The app locked while the picker was open: the page still gets its file. */
    @Test
    fun aFileChosenWhileTheBrowserWasNotShownReachesThePage() {
        launchSignedIn()
        val web = openPage()
        val answers = FileAnswers()
        assertTrue(choose(web, FileInput(), answers))
        val picker = picker()!!
        push(AppScreen.Explore)
        waitFor("dapp:PeakD")
        val file = Uri.parse("content://docs.example/1")
        pick(picker, Intent().setData(file))
        compose.runOnUiThread { navigator.pop() }
        waitFor("dappPage")
        settle()
        assertEquals(listOf<List<Uri>?>(listOf(file)), answers.got)
    }

    // ---- QR ----

    @Test
    fun theDecoderReadsARenderedCode() {
        val text = "hive://sign/op/WyJ2b3RlIix7fV0."
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 240, 240)
        val luminance = ByteArray(matrix.width * matrix.height) { i -> if (matrix.get(i % matrix.width, i / matrix.width)) 0 else 255.toByte() }
        assertEquals(text, QrDecoder.decode(luminance, matrix.width, matrix.height))
        // rows with padding (a camera's row stride)
        val stride = matrix.width + 16
        val padded = ByteArray(stride * matrix.height).also { out -> for (y in 0 until matrix.height) System.arraycopy(luminance, y * matrix.width, out, y * stride, matrix.width) }
        assertEquals(text, QrDecoder.decode(padded, matrix.width, matrix.height, stride))
        assertNull(QrDecoder.decode(ByteArray(100 * 100) { 127 }, 100, 100))
    }

    @Test
    fun theScannerAsksForTheCameraAndShowsRnsAlertWhenRefused() {
        launchSignedIn()
        compose.onNodeWithTag("headerQr").performClick()
        waitFor("qrScan")
        val activity = Shadows.shadowOf(compose.activity)
        compose.await("asked") { idleMain(); activity.lastRequestedPermission != null }
        val request = activity.lastRequestedPermission!!
        assertEquals(listOf(android.Manifest.permission.CAMERA), request.requestedPermissions.toList())
        compose.runOnUiThread {
            compose.activity.onRequestPermissionsResult(request.requestCode, request.requestedPermissions, intArrayOf(android.content.pm.PackageManager.PERMISSION_DENIED))
        }
        waitFor("qrPermission")
        compose.onNodeWithTag("qrPermission", useUnmergedTree = true).assertTextContains(QrScanModel.PERMISSION_MESSAGE)
    }

    @Test
    fun aScannedContentLinkClosesTheScannerAndOpensIt() {
        launchSignedIn()
        push(AppScreen.QrScan)
        waitFor("qrScan")
        val model = navigator.top.peek<QrScanModel>("qr")!!
        compose.runOnUiThread { model.scanned("https://ecency.com/@spike-bob") }
        compose.await("profile") { idleMain(); navigator.top.screen == AppScreen.Profile("spike-bob") }
    }

    @Test
    fun aScannedWebPageOpensInTheBrowserAndJunkIsUnsupported() {
        launchSignedIn()
        push(AppScreen.QrScan)
        waitFor("qrScan")
        compose.runOnUiThread { navigator.top.peek<QrScanModel>("qr")!!.scanned("https://example.com/x") }
        compose.await("opened") { idleMain(); opened == listOf("https://example.com/x") }
        push(AppScreen.QrScan)
        waitFor("qrScan")
        compose.runOnUiThread { navigator.top.peek<QrScanModel>("qr")!!.scanned("not a link") }
        waitFor("qrUnsupported")
    }

    /** The website's "Login to Mobile App" code as a camera frame, tokens as long as real ones and written as its URLSearchParams writes them. */
    private fun scanTheWebsitesLoginCode() {
        val link = "ecency://auth-transfer?username=tester&accessToken=${"eyJzaWduZWRf%2Bb%2Fc".repeat(16)}%3D%3D&refreshToken=refresh-tester&expiresIn=604800"
        val matrix = QRCodeWriter().encode(link, BarcodeFormat.QR_CODE, 480, 480)
        val luminance = ByteArray(matrix.width * matrix.height) { i -> if (matrix.get(i % matrix.width, i / matrix.width)) 0 else 255.toByte() }
        push(AppScreen.QrScan)
        waitFor("qrScan")
        compose.runOnUiThread { navigator.top.peek<QrScanModel>("qr")!!.scanned(QrDecoder.decode(luminance, matrix.width, matrix.height)!!) }
        waitFor("authTransfer")
        assertFalse("the scanner closed", exists("qrScan"))
    }

    private fun approveLink() {
        settle()
        inView()
        tap("linkApprove")
    }

    @Test
    fun theWebsitesLoginCodeSignsInTheFirstAccount() {
        compose.setContent { EcencyApp(env, host, navigator) }
        waitFor("tabBar")
        scanTheWebsitesLoginCode()
        assertNull("it asks first", env.session.current.username)
        approveLink()
        compose.await("signed in") { idleMain(); env.session.current.username == "tester" }
        assertEquals(AuthType.HIVE_SIGNER, KeyVault(node.store).account("tester")!!.authType)
    }

    /** Added next to another account, scanned while the app still asks something else, with the app lock on. */
    @Test
    fun theWebsitesLoginCodeAddsAnAccountInPlaceOfAnotherQuestionAndWithTheLockOn() {
        KeyVault(node.store).run {
            save(VaultAccount("other", AuthType.POSTING_KEY, postingKey = node.key.toWif()))
            setCurrentUsername("other")
            PinLock(this, 16).setPin("1234")
        }
        compose.setContent { EcencyApp(env, host, navigator) }
        waitFor("pinScreen")
        "1234".forEach { compose.onNodeWithTag("pinKey$it", useUnmergedTree = true).performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick) }
        compose.await("unlocked") { idleMain(); env.appLock.current.prompt == null }
        compose.runOnUiThread { env.authLinks.handle("ecency://auth-request?callback=otherapp://done") }
        waitFor("authRequest")
        scanTheWebsitesLoginCode()
        assertFalse("one question at a time", exists("authRequest"))
        approveLink()
        compose.await("signed in") { idleMain(); env.session.current.username == "tester" }
        assertEquals(setOf("other", "tester"), env.session.current.accounts.map { it.username }.toSet())
        assertTrue(env.appLock.current.enabled)
    }

    @Test
    fun theTransferRecipientHasAScanButton() {
        launchSignedIn()
        push(AppScreen.Transfer("transfer", "HIVE", "hive"))
        waitFor("transferScan")
        compose.onNodeWithTag("transferScan").performClick()
        waitFor("transferQr")
    }

    // ---- share ----

    @Test
    fun shareIntentsTakeTextAndOtherAppsImagesOnly() {
        val context = compose.activity
        fun send(type: String, vararg extras: Pair<String, Any>) = Intent(Intent.ACTION_SEND).setType(type).apply {
            extras.forEach { (k, v) -> if (v is Uri) putExtra(k, v) else putExtra(k, v.toString()) }
        }
        val text = ShareIntents.parse(context, send("text/plain", Intent.EXTRA_TEXT to "hello https://ecency.com"))!!
        assertEquals(listOf("hello https://ecency.com"), text.texts)
        val photo = Uri.parse("content://media.example/photos/1")
        assertEquals(listOf(photo), ShareIntents.parse(context, send("image/jpeg", Intent.EXTRA_STREAM to photo))!!.images)
        // never this app's own files: not by path, not through its own provider
        assertNull(ShareIntents.parse(context, send("image/jpeg", Intent.EXTRA_STREAM to Uri.parse("file:///data/data/app.esteem.mobile.android/shared_prefs/ecency.secure.xml"))))
        assertNull(ShareIntents.parse(context, send("image/png", Intent.EXTRA_STREAM to Uri.parse("content://${context.packageName}.editorfiles/camera/x.jpg"))))
        val multiple = Intent(Intent.ACTION_SEND_MULTIPLE).setType("image/*")
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(photo, Uri.parse("file:///sdcard/a.jpg"), Uri.parse("content://other.example/2")))
        assertEquals(listOf(photo, Uri.parse("content://other.example/2")), ShareIntents.parse(context, multiple)!!.images)
        assertNull(ShareIntents.parse(context, Intent(Intent.ACTION_VIEW, Uri.parse("https://ecency.com"))))
    }

    @Test
    fun aSharedTextOpensTheChooserThenTheEditorWithIt() {
        launchSignedIn()
        compose.runOnUiThread { env.share.receive(listOf("Shared from another app"), emptyList()) }
        waitFor("shareChooser")
        tap("shareBlog")
        compose.await("editor") { idleMain(); (navigator.top.screen as? AppScreen.Editor)?.args?.kind == EditorKind.NEW_POST }
        waitFor("editorBody")
        compose.await("text in the body") {
            idleMain()
            compose.onAllNodes(hasText("Shared from another app", substring = true), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun aSharedTextAsAWaveGoesToTheWavesTab() {
        launchSignedIn()
        compose.runOnUiThread { env.share.receive(listOf("A quick update"), emptyList()) }
        waitFor("shareChooser")
        tap("shareWave")
        compose.await("waves tab") { idleMain(); navigator.state.tab == AppTab.WAVES }
    }

    // ---- proposal card ----

    @Test
    fun theProposalCardVotesThroughTheActiveKeyPath() {
        node.postCount = 50 // an established account: a new one waits for Getting started (#3728)
        node.extra = { method, _ ->
            when (method) {
                "database_api.list_proposals" -> """{"proposals":[{"id":1,"proposal_id":342,"creator":"ecency","status":"active"}]}"""
                "database_api.list_proposal_votes" -> """{"proposal_votes":[]}"""
                else -> null
            }
        }
        launchSignedIn()
        waitFor("proposalCard")
        compose.onNodeWithTag("proposalTitle", useUnmergedTree = true).assertTextContains("Enjoying Ecency!")
        compose.onNodeWithTag("proposalVote").performClick()
        // a posting-key account: the active key is asked for (auth upgrade); nothing is broadcast meanwhile
        waitFor("authUpgrade")
        assertTrue(node.broadcasts().isEmpty())
    }

    @Test
    fun dismissingTheProposalCardForever() {
        node.postCount = 50 // an established account: a new one waits for Getting started (#3728)
        node.extra = { method, _ ->
            when (method) {
                "database_api.list_proposals" -> """{"proposals":[{"id":1,"proposal_id":342,"creator":"ecency","status":"active"}]}"""
                "database_api.list_proposal_votes" -> """{"proposal_votes":[]}"""
                else -> null
            }
        }
        launchSignedIn()
        waitFor("proposalCard")
        compose.onNodeWithTag("proposalDismiss").performClick()
        waitFor("proposalDismissSheet")
        tap("proposalForever")
        compose.await("hidden") { idleMain(); !exists("proposalCard") }
        assertNotNull(env.prefs.keys().firstOrNull { it.startsWith(com.ecency.core.app.ProposalVoteModel.KEY_PREFIX) })
    }

    /** A short window (a phone at a larger text size): Confirm and Cancel stay reachable by a real tap. */
    @Test
    @Config(qualifiers = "w360dp-h400dp")
    fun onAShortWindowTheBridgeSheetScrollsToConfirm() {
        launchSignedIn(fontScale = 1.3f)
        push(AppScreen.DappBrowser("https://dapp.example/"))
        waitFor("dappPage")
        val model = browser()
        val page = Page()
        compose.runOnUiThread {
            model.bridgeMessage(
                model.current.activeTabId, "https://dapp.example", true,
                """{"name":"swRequest_hive","request_id":3,"data":{"type":"vote","username":"tester","author":"alice","permlink":"trending-one","weight":10000,"domain":"https://ecency.com"}}""",
                page.reply,
            )
        }
        waitFor("bridgeConfirm")
        settle()
        inView()
        compose.onNodeWithTag("bridgeCancel").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("bridgeConfirmButton").performScrollTo().assertIsDisplayed().performClick()
        compose.await("broadcast") { idleMain(); node.broadcasts().size == 1 }
    }

    /** A short window at a larger text size: the share chooser scrolls, so its last choice stays reachable by a real tap. */
    @Test
    @Config(qualifiers = "w360dp-h400dp")
    fun onAShortWindowTheShareChooserScrollsToWave() {
        launchSignedIn(fontScale = 1.3f)
        compose.runOnUiThread { env.share.receive(listOf("A quick update"), emptyList()) }
        waitFor("shareChooser")
        compose.awaitScrolledTo("shareWave").performClick()
        compose.await("waves tab") { idleMain(); navigator.state.tab == AppTab.WAVES }
    }

    /** A short window at a larger text size: the proposal's dismiss sheet scrolls, so Later stays reachable by a real tap. */
    @Test
    @Config(qualifiers = "w360dp-h400dp")
    fun onAShortWindowTheProposalDismissSheetScrollsToLater() {
        node.postCount = 50 // an established account: a new one waits for Getting started (#3728)
        node.extra = { method, _ ->
            when (method) {
                "database_api.list_proposals" -> """{"proposals":[{"id":1,"proposal_id":342,"creator":"ecency","status":"active"}]}"""
                "database_api.list_proposal_votes" -> """{"proposal_votes":[]}"""
                else -> null
            }
        }
        launchSignedIn(fontScale = 1.3f)
        waitFor("proposalCard")
        compose.onNodeWithTag("proposalDismiss").performClick()
        waitFor("proposalDismissSheet")
        compose.awaitScrolledTo("proposalLater").performClick()
        compose.await("hidden") { idleMain(); !exists("proposalCard") }
        assertNotNull(env.prefs.keys().firstOrNull { it.startsWith(com.ecency.core.app.ProposalVoteModel.KEY_PREFIX) })
    }
}
