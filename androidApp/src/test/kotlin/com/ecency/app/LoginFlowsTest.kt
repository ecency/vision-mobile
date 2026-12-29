package com.ecency.app

import android.content.Intent
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.intercept.Interceptor
import coil3.request.ErrorResult
import coil3.request.ImageResult
import com.ecency.app.ui.AppHost
import com.ecency.app.ui.EcencyApp
import com.ecency.app.ui.EcencyTheme
import com.ecency.core.app.LoginCopy
import com.ecency.app.ui.Navigator
import com.ecency.core.app.AppScreen
import com.ecency.core.app.NavState
import com.ecency.app.ui.qrBitmap
import com.ecency.core.api.broadcast.OperationJson
import com.ecency.core.app.AppError
import com.ecency.core.app.AuthLinkModel
import com.ecency.core.app.LinkPrompt
import com.ecency.core.app.Questions
import com.ecency.core.app.SendPhase
import com.ecency.core.app.SigningModel
import com.ecency.core.app.UiCopy
import com.ecency.core.auth.HiveUri
import com.ecency.core.hive.Asset
import com.ecency.core.hive.Transfer
import com.ecency.core.hive.Vote
import com.ecency.core.secure.AuthType
import com.ecency.core.secure.KeyVault
import com.ecency.core.secure.VaultAccount
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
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
import org.robolectric.annotation.Config

/** Login and accounts on Android: form, errors, switcher, logout confirm, signing and link sheets, link intents. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LoginFlowsTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val node = TestNode()
    private val env by lazy { node.env() }
    private val opened = mutableListOf<String>()
    private val callbacks = mutableListOf<String>()
    private var terms = true

    /** How often the app asked for a secure window (FLAG_SECURE). */
    private var secureRequests = 0

    private val host = object : AppHost {
        override fun openExternal(url: String) { opened += url }
        override fun toast(text: String) {}
        override fun copy(text: String) {}
        override fun setSensitiveScreen(sensitive: Boolean) { if (sensitive) secureRequests++ }
        override fun openCallback(url: String) { callbacks += url }
        override fun termsAccepted() = terms
        override fun setTermsAccepted() { terms = true }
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
    fun tearDown() {
        SingletonImageLoader.reset()
        EcencyGraph.install(null)
    }

    /** The account switcher, from the side menu header (RN accounts sheet). */
    private fun openAccounts() {
        compose.onNodeWithTag("account").performClick()
        waitFor("drawerAccounts")
        compose.waitForIdle()
        compose.onNodeWithTag("drawerAccounts", useUnmergedTree = true).performClick()
    }

    private fun launch(navigator: Navigator = Navigator(), fontScale: Float = 1f) = compose.setContent {
        androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(androidx.compose.ui.platform.LocalDensity.current.density, fontScale)) {
            EcencyTheme(dark = false) { EcencyApp(env, host, navigator) }
        }
    }

    private fun exists(tag: String) = compose.onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    private fun waitFor(tag: String) = until { exists(tag) }

    /** Sheets animate in: let the clock run, then click through the semantics action (as SliceFlowsTest does). */
    private fun tapInSheet(tag: String) {
        compose.mainClock.advanceTimeBy(2_000)
        compose.waitForIdle()
        compose.onNodeWithTag(tag, useUnmergedTree = true).performSemanticsAction(SemanticsActions.OnClick)
    }

    /** waitUntil does not always drain Robolectric's main looper; idling between checks does. */
    /** [compose.await]: load does not make it fail (ComposeAwait.kt). */
    private fun until(condition: () -> Boolean) = compose.await("condition") { compose.waitForIdle(); condition() }

    private fun store(vararg accounts: VaultAccount) = KeyVault(node.store).run {
        accounts.forEach { save(it) }
        setCurrentUsername(accounts.last().username)
    }

    private fun tester(name: String = "tester") = VaultAccount(name, AuthType.POSTING_KEY, postingKey = node.key.toWif(), accessToken = "access-$name")

    @Test
    fun loginNeedsBothFieldsAndShowsRnErrors() {
        launch(Navigator(NavState().push(AppScreen.Login)))
        waitFor("login")
        compose.onNodeWithTag("loginSubmit").assertIsNotEnabled()
        compose.onNodeWithTag("loginUser").performTextInput("tester")
        compose.onNodeWithTag("loginSubmit").assertIsNotEnabled()
        compose.onNodeWithTag("loginKey").performTextInput("wrong password")
        compose.onNodeWithTag("loginSubmit").assertIsEnabled().performClick()
        waitFor("loginError")
        assertTrue(compose.onAllNodes(hasText(AppError.INVALID_CREDENTIALS, substring = true)).fetchSemanticsNodes().isNotEmpty())
        assertTrue(compose.onAllNodes(hasText(LoginCopy.FAILED_TITLE)).fetchSemanticsNodes().isNotEmpty())
        assertTrue(node.store.names().none { it.startsWith("account.") })
    }

    @Test
    fun aPostingKeyLoginStoresTheAccountAndItsSession() {
        launch(Navigator(NavState().push(AppScreen.Login)))
        waitFor("login")
        compose.onNodeWithTag("loginUser").performTextInput("@Tester")
        compose.onNodeWithTag("loginKey").performTextInput(node.key.toWif())
        compose.onNodeWithTag("loginSubmit").performClick()
        until { !exists("login") }
        val stored = KeyVault(node.store).account("tester")!!
        assertEquals(AuthType.POSTING_KEY, stored.authType)
        assertEquals("access-tester", stored.accessToken)
        assertEquals("tester", env.session.current.username)
    }

    /** A chat link opened signed out (#3753 review): the login screen first, the conversation after the sign-in. */
    @Test
    fun aChatLinkOpenedSignedOutOpensItsConversationAfterSignIn() {
        val navigator = Navigator()
        launch(navigator)
        compose.waitForIdle()
        val id = "sk6xregduj81pj5hx67a3r8ath"
        val entry = com.ecency.core.app.ContentLinks.entry("https://ecency.com/chats/$id")!!
        compose.runOnIdle { navigator.open(entry, env.session.current.isLoggedIn) }
        waitFor("login")
        assertEquals(listOf<AppScreen>(AppScreen.Login), navigator.state.screens)
        compose.onNodeWithTag("loginUser").performTextInput("tester")
        compose.onNodeWithTag("loginKey").performTextInput(node.key.toWif())
        compose.onNodeWithTag("loginSubmit").performClick()
        until { env.session.current.username == "tester" && !exists("login") }
        compose.waitForIdle()
        assertEquals(com.ecency.core.app.AppTab.CHATS, navigator.state.tab)
        assertEquals("the conversation, not the Chats list", listOf<AppScreen>(AppScreen.ChatThread(id)), navigator.state.screens)
        assertNull(navigator.state.afterLogin)
    }

    /** The same link, the login closed without signing in: a sign-in later does not open the old conversation. */
    @Test
    fun aChatLinkWhoseLoginWasClosedOpensNothingAfterALaterSignIn() {
        val navigator = Navigator()
        launch(navigator)
        compose.waitForIdle()
        val entry = com.ecency.core.app.ContentLinks.entry("https://ecency.com/chats/sk6xregduj81pj5hx67a3r8ath")!!
        compose.runOnIdle { navigator.open(entry, env.session.current.isLoggedIn) }
        waitFor("login")
        compose.runOnIdle { navigator.pop() }
        until { !exists("login") && navigator.state.afterLogin == null }
        compose.runOnIdle { navigator.push(AppScreen.Login) }
        waitFor("login")
        compose.onNodeWithTag("loginUser").performTextInput("tester")
        compose.onNodeWithTag("loginKey").performTextInput(node.key.toWif())
        compose.onNodeWithTag("loginSubmit").performClick()
        until { env.session.current.username == "tester" && !exists("login") }
        compose.waitForIdle()
        assertEquals(com.ecency.core.app.AppTab.CHATS, navigator.state.tab)
        assertEquals(emptyList<AppScreen>(), navigator.state.screens)
    }

    /** RN #3600: the keys screen shows and copies public keys; pasting one at sign-in names it. */
    @Test
    fun aPastedPublicKeyAtLoginIsNamedNotInvalidCredentials() {
        launch(Navigator(NavState().push(AppScreen.Login)))
        waitFor("login")
        compose.onNodeWithTag("loginUser").performTextInput("tester")
        compose.onNodeWithTag("loginKey").performTextInput("${node.key.publicKey()}\u200B")
        compose.onNodeWithTag("loginSubmit").performClick()
        waitFor("loginError")
        assertTrue(compose.onAllNodes(hasText(AppError.PUBLIC_KEY_GIVEN, substring = true)).fetchSemanticsNodes().isNotEmpty())
        assertTrue(compose.onAllNodes(hasText(AppError.INVALID_CREDENTIALS, substring = true)).fetchSemanticsNodes().isEmpty())
        assertTrue(node.store.names().none { it.startsWith("account.") })
    }

    /** Invisible characters alone do not fill the form: the button stays off (review of RN #3600). */
    @Test
    fun invisibleOnlyInputKeepsLoginDisabled() {
        launch(Navigator(NavState().push(AppScreen.Login)))
        waitFor("login")
        compose.onNodeWithTag("loginUser").performTextInput("\u200B\u200B")
        compose.onNodeWithTag("loginKey").performTextInput("\u200B\u00A0\uFEFF")
        compose.onNodeWithTag("loginSubmit").assertIsNotEnabled()
        compose.onNodeWithTag("loginUser").performTextInput("tester")
        compose.onNodeWithTag("loginSubmit").assertIsNotEnabled()
        compose.onNodeWithTag("loginKey").performTextInput("pw")
        compose.onNodeWithTag("loginSubmit").assertIsEnabled()
    }

    /** RN #3600: chat apps add NBSP and zero-width characters around a copied key. */
    @Test
    fun aKeyCopiedFromAChatAppSignsIn() {
        launch(Navigator(NavState().push(AppScreen.Login)))
        waitFor("login")
        compose.onNodeWithTag("loginUser").performTextInput("\u200Btester")
        compose.onNodeWithTag("loginKey").performTextInput("\u00A0${node.key.toWif()}\u200B")
        compose.onNodeWithTag("loginSubmit").performClick()
        until { !exists("login") }
        assertEquals(node.key.toWif(), KeyVault(node.store).account("tester")!!.postingKey)
        assertEquals("tester", env.session.current.username)
    }

    /** RN hiveSigner.tsx: the page ends at the app's own loopback address, which signs in here. It is never loaded and is no link of the app; the page opens none either. */
    @Test
    fun hiveSignerSignsInWithTheRedirectOfItsPage() {
        launch(Navigator(NavState().push(AppScreen.Login)))
        waitFor("login")
        compose.onNodeWithTag("loginHiveSigner").performScrollTo().performClick()
        waitFor("hiveSignerWeb")
        fun pages(v: android.view.View): List<android.webkit.WebView> = when (v) {
            is android.webkit.WebView -> listOf(v)
            is android.view.ViewGroup -> (0 until v.childCount).flatMap { pages(v.getChildAt(it)) }
            else -> emptyList()
        }
        val code = com.ecency.core.auth.HiveSignerMessages.code("tester", node.key, env.nowMillis())
        compose.runOnIdle {
            val page = pages(org.robolectric.shadows.ShadowDialog.getLatestDialog().window!!.decorView).single()
            fun loads(url: String) = !org.robolectric.Shadows.shadowOf(page).webViewClient.shouldOverrideUrlLoading(page, object : android.webkit.WebResourceRequest {
                override fun getUrl() = Uri.parse(url)
                override fun isForMainFrame() = true
                override fun isRedirect() = true
                override fun hasGesture() = true
                override fun getMethod() = "GET"
                override fun getRequestHeaders() = emptyMap<String, String>()
            })
            assertTrue(loads("https://hivesigner.com/login"))
            assertFalse(loads("https://ecency.com/auth/app?username=tester&code=$code"))
            assertFalse(loads("http://127.0.0.1:3000/auth?code=$code"))
        }
        until { env.session.current.username == "tester" && !exists("login") }
        assertEquals(AuthType.HIVE_SIGNER, KeyVault(node.store).account("tester")!!.authType)
        assertEquals("one sign-in, by the redirect", 1, node.auth.requests.count { code in it.body.orEmpty() })
        assertNull(env.authLinks.current.prompt)
        assertTrue(opened.toString(), opened.isEmpty())
    }

    @Test
    fun hiveAuthShowsTheWalletRequestAsAQrCode() {
        launch(Navigator(NavState().push(AppScreen.Login)))
        waitFor("login")
        compose.onNodeWithTag("loginHiveAuth").performScrollTo().performClick()
        waitFor("hiveAuthSheet")
        compose.mainClock.advanceTimeBy(2_000)
        compose.onNodeWithTag("hiveAuthUser", useUnmergedTree = true).performTextInput("tester")
        tapInSheet("hiveAuthStart")
        waitFor("hiveAuthQr")
        assertTrue(exists("hiveAuthOpenWallet"))

        tapInSheet("hiveAuthCancel")
        until { env.session.current.hiveAuth == null }
        assertTrue(node.store.names().none { it.startsWith("account.") })
    }

    /** The wallet's yes signs in and closes the sheet and the login screen. */
    @Test
    fun hiveAuthSignsInWithTheWalletsYes() {
        launch(Navigator(NavState().push(AppScreen.Login)))
        waitFor("login")
        compose.onNodeWithTag("loginHiveAuth").performScrollTo().performClick()
        waitFor("hiveAuthSheet")
        compose.mainClock.advanceTimeBy(2_000)
        compose.onNodeWithTag("hiveAuthUser", useUnmergedTree = true).performTextInput("tester")
        tapInSheet("hiveAuthStart")
        waitFor("hiveAuthQr")
        assertNull(env.session.current.username)
        node.auth.approveHiveAuth(env.session.current.hiveAuth!!.link!!, node.key)
        until { env.session.current.username == "tester" && env.session.current.hiveAuth == null && !exists("hiveAuthSheet") && !exists("login") }
        assertEquals(AuthType.HIVE_AUTH, KeyVault(node.store).account("tester")!!.authType)
    }

    @Test
    fun qrBitmapEncodesTheLink() {
        val bitmap = qrBitmap("has://auth_req/eyJhY2NvdW50IjoidGVzdGVyIn0=", 256)
        assertEquals(256, bitmap.width)
    }

    @Test
    fun aToastPostedWhileTheAccountSwitcherIsOpenShowsAboveIt() {
        store(tester("tester"), tester("tester-two"))
        launch()
        waitFor("account")
        openAccounts()
        waitFor("accountSwitcher")
        // the switcher's error toasts (a failed switch or logout) go through the shared channel
        compose.runOnUiThread { env.ui.toast("Could not switch the account") }
        waitFor("toast")
        assertEquals("the toast's window is the topmost, above the sheet's", "EcencyToast", topWindowTitles().last())
        assertTrue("the sheet is still open under it", exists("accountSwitcher"))
    }

    /** The titles of the app's windows, in the order they stack (WindowManagerGlobal keeps them in add order). */
    private fun topWindowTitles(): List<String> {
        val global = Class.forName("android.view.WindowManagerGlobal")
        val instance = global.getMethod("getInstance").invoke(null)
        val params = global.getDeclaredField("mParams").apply { isAccessible = true }.get(instance) as List<*>
        return params.map { (it as android.view.WindowManager.LayoutParams).title.toString() }
    }

    @Test
    fun accountSwitcherSwitchesAndLogoutAsksFirst() {
        store(tester("tester"), tester("tester-two"))
        launch()
        waitFor("account")
        openAccounts()
        waitFor("accountSwitcher")
        assertTrue(exists("account:tester"))
        assertTrue(exists("account:tester-two"))
        assertEquals(1, compose.onAllNodes(hasTestTag("currentMark"), useUnmergedTree = true).fetchSemanticsNodes().size)

        tapInSheet("account:tester")
        until { env.session.current.username == "tester" }

        openAccounts()
        waitFor("logout:tester-two")
        tapInSheet("logout:tester-two")
        waitFor("logoutConfirm")
        compose.onNodeWithTag("logoutCancel").performClick()
        assertNotNull(KeyVault(node.store).account("tester-two"))
        tapInSheet("logout:tester-two")
        compose.onNodeWithTag("logoutConfirm").performClick()
        until { KeyVault(node.store).account("tester-two") == null }
        assertEquals("tester", env.session.current.username)
    }

    /** The storage refuses: nobody is signed out, and the user reads why. */
    @Test
    fun aLogoutOfEveryAccountThatFailsSaysWhy() {
        store(tester("tester"), tester("tester-two"))
        launch()
        waitFor("account")
        openAccounts()
        waitFor("accountSwitcher")
        compose.awaitScrolledTo("accountLogoutAll").performClick()
        waitFor("logoutConfirm")
        node.store.failReads = true
        compose.onNodeWithTag("logoutConfirm").performClick()
        waitFor("toast")
        assertTrue(exists("accountSwitcher"))
        node.store.failReads = false
        assertEquals(2, KeyVault(node.store).accounts().size)
        assertEquals("tester-two", env.session.current.username)
        // a sheet the user closed meanwhile is no failure
        assertNull(com.ecency.app.ui.loginMessage(kotlin.coroutines.cancellation.CancellationException("closed")))
    }

    @Test
    fun authUpgradeSheetChecksTheKeyAgainstTheChain() {
        store(tester())
        launch()
        waitFor("account")
        val ops = JsonArray(listOf(OperationJson.encode(Transfer("tester", "bob", Asset.parse("1.000 HIVE"), ""))))
        var outcome: Result<*>? = null
        CoroutineScope(Dispatchers.Main).launch { outcome = runCatching { env.signing.broadcast("tester", ops) } }
        waitFor("authUpgrade")
        // screenshots stay allowed for bug reports: the key field hides what is typed; only the keys screen is secure
        assertEquals(0, secureRequests)
        compose.onNodeWithTag("upgradeKey", useUnmergedTree = true).performTextInput(node.key.toWif()) // the posting key
        tapInSheet("upgradeSign")
        waitFor("upgradeError")
        // RN #3600: a private key of another role is named
        assertTrue(compose.onAllNodes(hasText(SigningModel.wrongRole(com.ecency.core.hive.KeyRole.POSTING, com.ecency.core.hive.KeyRole.ACTIVE)), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        tapInSheet("upgradeCancel")
        until { outcome != null }
        assertTrue(outcome!!.isFailure)
        assertTrue(node.broadcasts().isEmpty())
    }

    /** RN #3600 on the "Authorization Required" sheet: a public key with a zero-width space is still named. */
    @Test
    fun authUpgradeSheetNamesAPastedPublicKey() {
        store(tester())
        launch()
        waitFor("account")
        val ops = JsonArray(listOf(OperationJson.encode(Transfer("tester", "bob", Asset.parse("1.000 HIVE"), ""))))
        var outcome: Result<*>? = null
        CoroutineScope(Dispatchers.Main).launch { outcome = runCatching { env.signing.broadcast("tester", ops) } }
        waitFor("authUpgrade")
        compose.onNodeWithTag("upgradeKey", useUnmergedTree = true).performTextInput("${node.key.publicKey()}\u200B")
        tapInSheet("upgradeSign")
        waitFor("upgradeError")
        assertTrue(compose.onAllNodes(hasText(AppError.PUBLIC_KEY_GIVEN), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        tapInSheet("upgradeCancel")
        until { outcome != null }
        assertTrue(node.broadcasts().isEmpty())
    }

    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE) // real font metrics
    fun aLongMemoCannotPushTheRecipientAndAmountOutOfView() {
        // a transfer needs the active key
        store(tester().copy(authType = AuthType.MASTER_PASSWORD, activeKey = node.key.toWif()))
        launch()
        waitFor("account")
        val link = HiveUri.encodeOps(
            HiveUri.ops(
                "transfer" to buildJsonObject {
                    put("memo", JsonPrimitive("\n".repeat(500) + "x".repeat(1_500))); put("from", JsonPrimitive("__signer"))
                    put("to", JsonPrimitive("spike-mallory")); put("amount", JsonPrimitive("1000.000 HIVE"))
                },
            ),
        )
        compose.runOnIdle { env.authLinks.handle(link) }
        waitFor("signConfirm")
        compose.onNodeWithTag("signField-to", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("signField-amount", useUnmergedTree = true).assertIsDisplayed()
        // Approve comes after all of it, not beside the part that fits
        val memo = compose.onNodeWithTag("signField-memo", useUnmergedTree = true).fetchSemanticsNode()
        assertTrue(memo.positionInRoot.y + memo.size.height <= compose.onNodeWithTag("signApprove").fetchSemanticsNode().positionInRoot.y)
        tapInSheet("signCancel")
    }

    @Test
    fun signConfirmShowsTheOperationAndOwnerOperationsAreRefused() {
        store(tester())
        launch()
        waitFor("account")
        val vote = HiveUri.encodeOps(JsonArray(listOf(OperationJson.encode(Vote("__signer", "alice", "trending-one", 10000)))), HiveUri.Params(callback = "otherapp://done"))
        compose.runOnIdle { env.authLinks.handle(vote) }
        waitFor("signConfirm")
        assertTrue(compose.onAllNodes(hasText("POSTING"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        tapInSheet("signCancel")
        until { callbacks.isNotEmpty() }
        assertTrue("user_cancelled" in callbacks.single())
        assertTrue(node.broadcasts().isEmpty())

        val owner = HiveUri.encodeOps(HiveUri.ops("change_recovery_account" to buildJsonObject {
            put("account_to_recover", JsonPrimitive("tester")); put("new_recovery_account", JsonPrimitive("bob")); put("extensions", JsonArray(emptyList()))
        }))
        compose.runOnIdle { env.authLinks.handle(owner) }
        waitFor("linkRefused")
        assertTrue(compose.onAllNodes(hasText(AuthLinkModel.OWNER_REFUSED), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        assertFalse(exists("signConfirm"))
    }

    /** A question's sheet slides in first, then it is in view for [millis]. */
    private fun inView(millis: Long = Questions.WAIT_MILLIS) {
        compose.mainClock.advanceTimeBy(2_000)
        compose.waitForIdle()
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(millis))
        compose.waitForIdle()
    }

    /** A sheet and an alert alike: the yes is drawn disabled until then, and a tap that comes too early starts the moment again. */
    @Test
    fun theYesOfALinkQuestionWorksOnceItWasInViewForAMoment() {
        store(tester())
        launch()
        waitFor("account")
        val vote = HiveUri.encodeOps(JsonArray(listOf(OperationJson.encode(Vote("__signer", "alice", "trending-one", 10000)))), HiveUri.Params(callback = "otherapp://done"))
        for ((link, yes) in listOf(vote to "signApprove", "ecency://auth-request?callback=otherapp://done" to "linkApprove")) {
            compose.runOnIdle { env.authLinks.handle(link) }
            waitFor(yes)
            inView(Questions.WAIT_MILLIS / 2)
            compose.onNodeWithTag(yes).assertIsNotEnabled().performClick()
            inView(Questions.WAIT_MILLIS * 7 / 10)
            compose.onNodeWithTag(yes).assertIsNotEnabled()
            assertNotNull(env.authLinks.current.prompt)
            assertTrue(callbacks.isEmpty())
            inView(Questions.WAIT_MILLIS * 3 / 10)
            compose.onNodeWithTag(yes).assertIsEnabled().performClick()
            until { callbacks.isNotEmpty() }
            assertTrue(callbacks.single(), "status=success" in callbacks.single())
            callbacks.clear()
        }
    }

    /** A payment equal to one the network has not answered yet: Cancel sends nothing, Continue counts once it was in view for a moment. */
    @Test
    fun anEqualPaymentAsksInAnAlertBeforeItGoesOut() {
        store(tester().copy(authType = AuthType.MASTER_PASSWORD, activeKey = node.key.toWif()))
        val answer = kotlinx.coroutines.CompletableDeferred<Unit>()
        node.broadcastGate = answer
        launch()
        waitFor("account")
        val transfer = JsonArray(listOf(OperationJson.encode(Transfer("tester", "bob", Asset.parse("1.000 HIVE"), ""))))
        fun send(id: String) = compose.runOnIdle { env.walletSends.send("tester", transfer, com.ecency.core.hive.KeyRole.ACTIVE, id) }
        send("a1")
        until { node.broadcasts().size == 1 }

        send("a2")
        waitFor("sendAgain")
        compose.onNodeWithTag("sendAgain").assertTextEquals("The same transfer from @tester is not confirmed yet. If you continue, both may go through.")
        compose.onNodeWithTag("sendAgainYes").assertIsNotEnabled()
        compose.onNodeWithTag("sendAgainNo").performClick()
        until { env.walletSends.phase("a2") == SendPhase.Cancelled }
        assertFalse(exists("sendAgain"))

        send("a3")
        waitFor("sendAgainYes")
        inView()
        assertEquals(1, node.broadcasts().size)
        compose.onNodeWithTag("sendAgainYes").assertIsEnabled().performClick()
        until { node.broadcasts().size == 2 }
        assertFalse(exists("sendAgain"))
        answer.complete(Unit)
        until { env.walletSends.phase("a1") is SendPhase.Done && env.walletSends.phase("a3") is SendPhase.Done }
    }

    /** A small phone in a split screen with the largest text: both alerts scroll to their last word. */
    @Test
    @Config(qualifiers = "w320dp-h360dp")
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE) // real font metrics
    fun aPaymentsQuestionAndARefusedLinkAreReadWholeWithLargeText() {
        org.robolectric.RuntimeEnvironment.setFontScale(2f)
        store(tester().copy(authType = AuthType.MASTER_PASSWORD, activeKey = node.key.toWif()))
        node.broadcastGate = kotlinx.coroutines.CompletableDeferred()
        launch(fontScale = 2f)
        waitFor("account")
        compose.runOnIdle { env.authLinks.handleFromContent("https://ecency.com/auth/app?username=tester&code=abc") }
        waitFor("linkRefused")
        assertEquals(emptyList<String>(), compose.clippedTexts())
        compose.runOnIdle { env.authLinks.dismiss() }
        until { !exists("linkRefused") }

        val transfer = JsonArray(listOf(OperationJson.encode(Transfer("tester", "bob", Asset.parse("1.000 HIVE"), ""))))
        listOf("a1", "a2").forEach { id ->
            compose.runOnIdle { env.walletSends.send("tester", transfer, com.ecency.core.hive.KeyRole.ACTIVE, id) }
            until { node.broadcasts().size == 1 }
        }
        waitFor("sendAgain")
        assertEquals(emptyList<String>(), compose.clippedTexts())
    }

    /** The website's QR code and its "Open in the Ecency app" button hold the same link, with the tokens as its URLSearchParams writes them. */
    private val transferLink = "ecency://auth-transfer?username=tester&accessToken=a%2Bb%2Fc%3D%3D&refreshToken=refresh-tester&expiresIn=604800"

    /** The account e-mail's link and the website's: with no answer from the server the question comes again and says why. */
    @Test
    fun aSignInLinkTheServerDidNotAnswerIsAskedAgainWithTheReason() {
        launch()
        waitFor("account")
        val code = com.ecency.core.auth.HiveSignerMessages.code("tester", node.key, env.nowMillis())
        for ((link, question) in listOf("https://ecency.com/auth/app?username=tester&code=$code" to "codeLogin", transferLink to "authTransfer")) {
            node.auth.requests.clear()
            node.auth.rest = { if ("hs-token-refresh" in it.url) com.ecency.core.api.rpc.HttpResult(503, "") else null }
            compose.runOnIdle { env.authLinks.handle(link) }
            waitFor(question)
            assertFalse(exists("linkError"))
            inView()
            compose.onNodeWithTag("linkApprove").assertIsEnabled().performClick()
            waitFor("linkError")
            compose.onNodeWithTag("linkError", useUnmergedTree = true).assertTextEquals(AppError.NETWORK_MESSAGE)
            assertTrue("the same question", exists(question))
            compose.onNodeWithTag("linkApprove").assertIsNotEnabled()
            assertNull(env.session.current.username)

            node.auth.rest = null
            inView()
            compose.onNodeWithTag("linkApprove").assertIsEnabled().performClick()
            until { env.session.current.username == "tester" }
            assertFalse(exists(question))
            CoroutineScope(Dispatchers.Main).launch { env.session.logoutAll() }
            until { !env.session.current.isLoggedIn }
        }
    }

    /** Both links sign in over an account that is here, and both say what becomes of its sign-in. */
    @Test
    fun aSignInLinkSaysWhatBecomesOfTheSignInThatIsHere() {
        launch()
        waitFor("account")
        val code = com.ecency.core.auth.HiveSignerMessages.code("tester", node.key, env.nowMillis())
        val here = listOf(
            tester() to "Its stored keys stay; only its session is renewed.",
            VaultAccount("tester", AuthType.HIVE_SIGNER, accessToken = "t") to "Its session is replaced.",
            VaultAccount("tester", AuthType.HIVE_AUTH, hiveAuthKey = "k", accessToken = "t") to "It will sign with HiveSigner instead.",
            null to null,
        )
        for ((account, says) in here) for ((link, question, asks) in listOf(
            Triple("https://ecency.com/auth/app?username=tester&code=$code", "codeLogin", com.ecency.core.app.AuthUiCopy.VERIFY_DIRECT_LOGIN),
            Triple(transferLink, "authTransfer", com.ecency.core.app.AccountCopy.authTransfer("tester")),
        )) {
            compose.runOnIdle { KeyVault(node.store).run { usernames().forEach { remove(it) }; account?.let { save(it) } }; env.authLinks.handle(link) }
            waitFor(question)
            val text = compose.onNodeWithTag(question, useUnmergedTree = true).fetchSemanticsNode().config[SemanticsProperties.Text].joinToString("") { it.text }
            assertTrue(text, text.startsWith(asks))
            if (says == null) assertEquals(asks, text) else assertTrue("$question: $text", text.endsWith(says))
            compose.runOnIdle { env.authLinks.decline(env.authLinks.current.promptId) }
            until { !exists(question) }
        }
    }

    /** A chat link opened signed out waits for the login screen: a sign-in by link closes that screen and opens the conversation too. */
    @Test
    fun aSignInByLinkOpensWhatWaitedForTheLoginScreen() {
        val navigator = Navigator()
        launch(navigator)
        compose.waitForIdle()
        val id = "sk6xregduj81pj5hx67a3r8ath"
        val entry = com.ecency.core.app.ContentLinks.entry("https://ecency.com/chats/$id")!!
        compose.runOnIdle { navigator.open(entry, env.session.current.isLoggedIn) }
        waitFor("login")
        compose.runOnIdle { env.authLinks.handle(transferLink) }
        waitFor("authTransfer")
        inView()
        compose.onNodeWithTag("linkApprove").assertIsEnabled().performClick()
        until { env.session.current.username == "tester" && !exists("login") }
        compose.waitForIdle()
        assertEquals(com.ecency.core.app.AppTab.CHATS, navigator.state.tab)
        assertEquals(listOf<AppScreen>(AppScreen.ChatThread(id)), navigator.state.screens)
        assertNull(navigator.state.afterLogin)
    }

    @Test
    fun aLoginLinkSharesNoKeyAndAnswersOnlyAfterTheUserClosedTheNotice() {
        store(tester())
        launch()
        waitFor("account")
        compose.runOnIdle { env.authLinks.handle("ecency://login?username=tester&callback=otherapp://cb") }
        waitFor("linkRefused")
        assertFalse("never a question", exists("linkApprove"))
        assertTrue(callbacks.isEmpty())
        compose.onNode(hasText(UiCopy.CLOSE)).performClick()
        until { callbacks.isNotEmpty() }
        assertTrue("error=not_supported" in callbacks.single())
        assertFalse("posting_key" in callbacks.single())
    }

    /**
     * #3641: Waves's sign-in request names Waves (from the app's own list) and the account; nothing reaches Waves's
     * callback before Approve. The account has not given ecency.app posting authority, so Approve asks for it (Grant
     * Permission); Cancel there tells Waves the reader said no. The code itself: AuthLinkModelTest.
     */
    @Test
    fun aWavesSignInAsksNamingWavesAndAnswersOnlyAfterApprove() {
        store(tester())
        launch()
        waitFor("account")
        val challenge = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"
        compose.runOnIdle {
            env.authLinks.handle(
                "ecency://auth-request?client_id=ecency.app&redirect_uri=https%3A%2F%2Fecency.com%2Fwaves-signin" +
                    "&code_challenge=$challenge&code_challenge_method=S256&request_id=w1",
            )
        }
        waitFor("grantMessage")
        assertTrue(compose.onAllNodes(hasText(AuthLinkModel.grantTitle("Waves")), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        assertTrue(compose.onAllNodes(hasText(AuthLinkModel.grantMessage("Waves", "tester")), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        compose.mainClock.advanceTimeBy(1_000)
        assertTrue("nothing before Approve", callbacks.isEmpty())
        inView()
        compose.onNodeWithTag("linkApprove").performClick()
        waitFor("grantAuthority")
        assertTrue(compose.onAllNodes(hasText(AuthLinkModel.grantAuthorityMessage("Waves", "tester")), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        assertTrue(compose.onAllNodes(hasText(com.ecency.core.app.PostingAuthorityPrompt.GRANT), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        assertTrue("still nothing before the authority", callbacks.isEmpty())
        compose.onNodeWithTag("linkCancel").performClick()
        until { callbacks.isNotEmpty() }
        val answer = android.net.Uri.parse(callbacks.single())
        assertTrue(callbacks.single().startsWith("https://ecency.com/waves-signin?"))
        assertEquals("user_cancelled", answer.getQueryParameter("error"))
    }

    @Test
    fun welcomeNeedsTheTermsFirst() {
        terms = false
        launch()
        waitFor("welcome")
        assertTrue("Esie in place of RN's mascot art", exists("esie"))
        assertFalse(exists("account"))
        compose.onNodeWithTag("welcomeStart").assertIsNotEnabled()
        compose.onNodeWithTag("welcomeTerms").performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithTag("welcomeStart").assertIsEnabled().performClick()
        waitFor("account")
        assertTrue(terms)
    }

    @Test
    fun backupKeysAsksForAPinFirstWhenTheLockIsOff() {
        store(tester())
        launch(Navigator(NavState().push(AppScreen.BackupKeys)))
        waitFor("keysWarning")
        assertFalse(exists("key:POSTING"))
    }

    @Test
    fun viewIntentsReachTheLinkModel() {
        EcencyGraph.install(env)
        acceptTerms()
        store(tester())
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("ecency://auth-transfer?username=tester&accessToken=a&refreshToken=refresh-tester"))
            .setClass(ApplicationProvider.getApplicationContext(), MainActivity::class.java)
        ActivityScenario.launch<MainActivity>(intent).use {
            until { env.authLinks.current.prompt != null }
            val prompt = env.authLinks.current.prompt as LinkPrompt.AuthTransfer
            assertEquals("tester", prompt.username)
            assertTrue(prompt.accountStored)
            assertNull(env.authLinks.current.callback)
        }
    }

    @Test
    fun aPinConfirmationShowsInItsOwnWindowAboveAnOpenSheet() {
        store(tester("tester"), tester("tester-two"))
        com.ecency.core.secure.PinLock(KeyVault(node.store), 16).setPin("1234")
        launch()
        waitFor("pinScreen") // cold start locks
        "1234".forEach { d -> compose.onNodeWithTag("pinKey$d", useUnmergedTree = true).performClick() }
        until { env.appLock.current.prompt == null }
        openAccounts()
        waitFor("accountSwitcher")
        var verified: Boolean? = null
        CoroutineScope(Dispatchers.Main).launch { verified = env.appLock.verifyPin(false) }
        waitFor("pinScreen")
        val inDialog = compose.onAllNodes(hasTestTag("pinScreen") and androidx.compose.ui.test.hasAnyAncestor(androidx.compose.ui.test.isDialog()), useUnmergedTree = true)
            .fetchSemanticsNodes().isNotEmpty()
        assertTrue("the pad is a dialog window of its own, above the sheet", inDialog)
        "1234".forEach { d -> compose.onNodeWithTag("pinKey$d", useUnmergedTree = true).performClick() }
        until { verified != null }
        assertEquals(true, verified)
    }

    @Test
    fun theWalletOpensOncePerHiveAuthRequest() {
        var opened = 0
        val counting = object : AppHost by host {
            override fun openWallet(link: String): Boolean { opened++; return false }
        }
        val navigator = Navigator(NavState().push(AppScreen.Login))
        val show = androidx.compose.runtime.mutableStateOf(true)
        compose.setContent { EcencyTheme(dark = false) { if (show.value) EcencyApp(env, counting, navigator) } }
        waitFor("login")
        compose.runOnIdle { env.session.startHiveAuth("tester") }
        compose.onNodeWithTag("loginHiveAuth").performScrollTo().performClick()
        waitFor("hiveAuthQr")
        until { opened == 1 }
        // the whole UI goes away and comes back (relock, recreation): the wallet is not opened again
        compose.runOnIdle { show.value = false }
        compose.waitForIdle()
        compose.runOnIdle { show.value = true }
        waitFor("login")
        compose.onNodeWithTag("loginHiveAuth").performScrollTo().performClick()
        waitFor("hiveAuthQr")
        compose.waitForIdle()
        assertEquals(1, opened)
        compose.runOnIdle { env.session.cancelHiveAuth() }
    }

    /**
     * A key account that picks HiveAuth for a send: its wallet signs in, then gets the request. It comes up once for each,
     * and the sheet, there before the relay answers, says which of the two it waits for and counts down its time.
     */
    @Test
    fun theWalletComesUpForItsSignInAndAgainForTheRequest() {
        store(tester())
        val links = mutableListOf<String>()
        val counting = object : AppHost by host {
            override fun openWallet(link: String): Boolean { links += link; return true }
        }
        compose.setContent { EcencyTheme(dark = false) { EcencyApp(env, counting, Navigator()) } }
        waitFor("account")
        val ops = JsonArray(listOf(OperationJson.encode(Transfer("tester", "bob", Asset.parse("1.000 HIVE"), ""))))
        var outcome: Result<*>? = null
        CoroutineScope(Dispatchers.Main).launch { outcome = runCatching { env.signing.broadcast("tester", ops) } }
        fun relayAnswers(command: String, seconds: Long) {
            until { node.auth.relaySent.lastOrNull()?.contains(command) == true && exists("hiveAuthBroadcast") && !exists("hiveAuthExpiry") }
            node.auth.hiveAuthExpire = env.nowMillis() + seconds * 1_000
            node.auth.holdRelay!!.complete(Unit)
            waitFor("hiveAuthExpiry")
            compose.onNodeWithTag("hiveAuthExpiry", useUnmergedTree = true).assertTextEquals(com.ecency.core.app.UiCopy.expiresIn(seconds))
        }
        node.auth.holdRelay = kotlinx.coroutines.CompletableDeferred()
        waitFor("authUpgrade")
        compose.awaitScrolledTo("upgradeHiveAuth").performClick()
        fun says(text: String) = assertEquals(text, 1, compose.onAllNodes(hasText(text, substring = true), useUnmergedTree = true).fetchSemanticsNodes().size)
        relayAnswers("auth_req", seconds = 60)
        says("Step 1 of 2: ")
        until { links.isNotEmpty() || outcome != null }
        assertTrue("$links $outcome", links.single().startsWith("has://auth_req/"))
        node.auth.holdRelay = kotlinx.coroutines.CompletableDeferred()
        node.auth.approveHiveAuth(links.single(), node.key)
        relayAnswers("sign_req", seconds = 90)
        says("Step 2 of 2: ")
        until { links.size > 1 || outcome != null }
        compose.waitForIdle()
        assertEquals("$outcome", listOf("has://sign_req"), links.drop(1))
        assertTrue(exists("hiveAuthBroadcast"))
        compose.runOnIdle { env.signing.cancel() }
        until { outcome != null && !exists("hiveAuthBroadcast") }
        assertTrue(node.broadcasts().isEmpty())
    }

    /** No time while no request waits, and one that ended never decides what the next one shows. */
    @Test
    fun theWalletCountdownStartsAnewForEveryRequest() {
        var end by androidx.compose.runtime.mutableLongStateOf(0L)
        compose.setContent { EcencyTheme(dark = false) { com.ecency.app.ui.Countdown(end) { 1_000 } } }
        assertFalse(exists("hiveAuthExpiry"))
        for ((ends, left) in listOf(500L to 0L, 91_000L to 90L)) {
            compose.runOnIdle { end = ends }
            compose.onNodeWithTag("hiveAuthExpiry").assertTextEquals(com.ecency.core.app.UiCopy.expiresIn(left))
        }
    }

    @Test
    fun manageAuthoritiesIsReachedFromSettings() {
        store(tester())
        launch()
        waitFor("account")
        compose.onNodeWithTag("account").performClick()
        waitFor("menu:settings")
        compose.waitForIdle()
        compose.onNodeWithTag("menu:settings").apply { runCatching { performScrollTo() } }.performClick() // pinned, or in the one scroll on a short screen
        waitFor("menuBackupKeys")
        compose.onNodeWithTag("menuBackupKeys").performScrollTo().performClick()
        waitFor("backupKeys")
    }

    // A short window (a phone with the keyboard up, or larger text): a sheet's last control must stay reachable by a
    // real tap (performScrollTo, then performClick), however many accounts or fields it holds.

    @Test
    @Config(qualifiers = "w360dp-h400dp")
    fun withManyAccountsTheSwitcherScrollsToLogoutAll() {
        store(*(1..8).map { tester("tester-$it") }.toTypedArray())
        launch(fontScale = 1.3f)
        waitFor("account")
        openAccounts()
        waitFor("accountSwitcher")
        compose.awaitScrolledTo("accountLogoutAll").performClick()
        waitFor("logoutConfirm")
    }

    @Test
    @Config(qualifiers = "w360dp-h400dp")
    fun onAShortWindowTheAuthUpgradeSheetScrollsToCancel() {
        store(tester())
        launch(fontScale = 1.3f)
        waitFor("account")
        val ops = JsonArray(listOf(OperationJson.encode(Transfer("tester", "bob", Asset.parse("1.000 HIVE"), ""))))
        var outcome: Result<*>? = null
        CoroutineScope(Dispatchers.Main).launch { outcome = runCatching { env.signing.broadcast("tester", ops) } }
        waitFor("authUpgrade")
        compose.awaitScrolledTo("upgradeCancel").performClick()
        until { outcome != null }
        assertTrue(node.broadcasts().isEmpty())
    }

    @Test
    @Config(qualifiers = "w360dp-h400dp")
    fun onAShortWindowTheSignConfirmSheetScrollsToItsButtons() {
        store(tester())
        launch(fontScale = 1.3f)
        waitFor("account")
        val vote = HiveUri.encodeOps(JsonArray(listOf(OperationJson.encode(Vote("__signer", "alice", "trending-one", 10000)))), HiveUri.Params(callback = "otherapp://done"))
        compose.runOnIdle { env.authLinks.handle(vote) }
        waitFor("signConfirm")
        compose.awaitScrolledTo("signCancel").performClick()
        until { callbacks.isNotEmpty() }
    }

    @Test
    @Config(qualifiers = "w360dp-h400dp")
    fun onAShortWindowTheHiveAuthLoginSheetScrollsPastTheQrCode() {
        launch(Navigator(NavState().push(AppScreen.Login)), fontScale = 1.3f)
        waitFor("login")
        compose.runOnIdle { env.session.startHiveAuth("tester") }
        compose.onNodeWithTag("loginHiveAuth").performScrollTo().performClick()
        waitFor("hiveAuthQr")
        compose.awaitScrolledTo("hiveAuthCancel").performClick()
        until { env.session.current.hiveAuth == null }
    }

    /** A HiveAuth account's broadcast waits for the wallet: on a short window its Cancel stays reachable by a real tap. */
    @Test
    @Config(qualifiers = "w360dp-h400dp")
    fun onAShortWindowTheHiveAuthBroadcastSheetScrollsToCancel() {
        store(VaultAccount("tester", AuthType.HIVE_AUTH, hiveAuthKey = "ui-test-key", hiveAuthToken = "ui-test-token", hiveAuthExpiry = 1_900_000_000_000L))
        launch(fontScale = 1.3f)
        waitFor("account")
        val ops = JsonArray(listOf(OperationJson.encode(Vote("tester", "alice", "trending-one", 10000))))
        var outcome: Result<*>? = null
        CoroutineScope(Dispatchers.Main).launch { outcome = runCatching { env.signing.broadcast("tester", ops) } }
        waitFor("hiveAuthBroadcast")
        until { compose.onAllNodes(hasText(com.ecency.core.app.HiveAuthCopy.OPEN_WALLET), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        compose.awaitScrolledTo("hiveAuthBroadcastCancel").performClick()
        until { outcome != null }
        assertTrue(outcome!!.isFailure)
        assertFalse(exists("hiveAuthBroadcast"))
        assertTrue(node.broadcasts().isEmpty())
    }
}
