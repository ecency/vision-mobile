package com.ecency.app

import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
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
import com.ecency.core.app.OwnerKeysModel
import com.ecency.core.hive.PrivateKey
import com.ecency.core.secure.AuthType
import com.ecency.core.secure.KeyVault
import com.ecency.core.secure.PinLock
import com.ecency.core.secure.VaultAccount
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

/**
 * The question about a stored key that is also the account's owner key, on a short window with larger text: every
 * control is tapped where it is, so each one can be reached.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h400dp")
class OwnerKeyFlowsTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    /** The accounts' owner key when it is one of its own. */
    private var ownOwnerKey: String? = null

    private val node = TestNode().apply {
        extra = { method, req ->
            // each account has the one key, in every role
            val pub = key.publicKey().toString()
            fun auth(pub: String) = """{"weight_threshold":1,"account_auths":[],"key_auths":[["$pub",1]]}"""
            val auth = auth(pub)
            val asked = if (method == "condenser_api.get_accounts") listOf("tester", "other").filter { "\"$it\"" in req.toString() } else emptyList()
            asked.takeIf { it.isNotEmpty() }?.joinToString(",", "[", "]") { """{"name":"$it","owner":${auth(ownOwnerKey ?: pub)},"active":$auth,"posting":$auth,"memo_key":"$pub","last_owner_update":"1970-01-01T00:00:00"}""" }
        }
    }
    private val env by lazy { node.env() }
    private val copied = mutableListOf<String>()
    private val copiedSensitive = mutableListOf<String>()

    private val host = object : AppHost {
        override fun openExternal(url: String) {}
        override fun toast(text: String) {}
        override fun copy(text: String) { copied += text }
        override fun copySensitive(text: String) { copiedSensitive += text }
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

    private fun launch(
        vararg accounts: String = arrayOf("tester"), pin: String? = null, screens: NavState = NavState(),
        stored: (String) -> VaultAccount = { VaultAccount(it, AuthType.POSTING_KEY, postingKey = node.key.toWif(), accessToken = "access-$it") },
    ) {
        val vault = KeyVault(node.store)
        accounts.forEach { vault.save(stored(it)) }
        vault.setCurrentUsername("tester")
        if (pin != null) PinLock(vault, 16).setPin(pin)
        env.prefs.putString(OwnerKeysModel.CHECK, accounts.joinToString(","))
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.3f)) {
                EcencyTheme(dark = false) { EcencyApp(env, host, Navigator(screens)) }
            }
        }
    }

    private fun exists(tag: String) = compose.onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun until(what: String, condition: () -> Boolean) = compose.await(what) { compose.waitForIdle(); condition() }

    private fun waitFor(tag: String) = until(tag) { exists(tag) }

    private fun text(tag: String): String =
        compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty()

    private fun tap(tag: String) {
        compose.awaitScrolledTo(tag).performClick()
        compose.waitForIdle()
    }

    private fun type(pin: String) {
        pin.forEach { compose.onNodeWithTag("pinKey$it").performClick() }
        compose.waitForIdle()
    }

    /** The sheets and dialogs on screen, the last one on top. */
    private fun windows() = ShadowDialog.getShownDialogs().filter { it.isShowing }

    private fun stored(): String? = KeyVault(node.store).account("tester")?.postingKey

    private fun assertStored(why: String) = assertEquals(why, node.key.toWif(), stored())

    private fun show() {
        waitFor("ownerKeySheet")
        tap("ownerKeyShow")
        waitFor("ownerKeyValue")
    }

    @Test
    fun theKeyGoesOnlyOnceItWasShownAndTheLastQuestionAnsweredWithYes() {
        launch()
        waitFor("ownerKeySheet")
        assertTrue(text("ownerKeyBody"), "@tester" in text("ownerKeyBody"))
        assertFalse("no key without a tap", exists("ownerKeyValue"))
        assertFalse("nor its removal", exists("ownerKeySaved"))
        show()

        tap("ownerKeyCopy")
        waitFor("ownerKeyCopyWarning")
        assertTrue(text("ownerKeyCopyWarning"), text("ownerKeyCopyWarning").endsWith("If you are in another app at that moment, it is cleared when you come back to Ecency."))
        assertTrue("nothing is copied before the warning was accepted", copiedSensitive.isEmpty())
        compose.onNodeWithTag("ownerKeyCopyConfirm").performClick()
        until("copied") { copiedSensitive.isNotEmpty() }
        assertEquals(listOf(node.key.toWif()), copiedSensitive)
        assertTrue("never the plain clipboard", copied.isEmpty())
        assertStored("a copy removes nothing")

        tap("ownerKeySaved")
        waitFor("ownerKeyRemoveBody")
        compose.onNodeWithTag("ownerKeyRemoveCancel").performClick()
        until("closed") { !exists("ownerKeyRemoveBody") }
        assertStored("answered with no")
        assertTrue(exists("ownerKeySheet"))

        tap("ownerKeySaved")
        waitFor("ownerKeyRemoveBody")
        compose.onNodeWithTag("ownerKeyRemoveConfirm").performClick()
        until("removed") { stored() == null }
        waitFor("accountNotice:KEY_SHARED_WITH_OWNER")
        assertFalse(exists("ownerKeySheet"))
    }

    @Test
    fun closingTheSheetOrLaterKeepsTheKeyAndTheAppGoesOn() {
        launch()
        show()
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss), useUnmergedTree = true).onLast()
            .performSemanticsAction(SemanticsActions.Dismiss)
        until("closed") { !exists("ownerKeySheet") }
        assertStored("closed without an answer")
        assertEquals("looked at again at the next start", "tester", env.prefs.getString(OwnerKeysModel.CHECK))
        assertTrue(exists("tabBar"))
    }

    /** Back is no answer, in none of the question's windows. */
    @Test
    fun goingBackCopiesAndRemovesNothing() {
        launch()
        show()
        fun back() = compose.runOnUiThread { (windows().last() as ComponentDialog).onBackPressedDispatcher.onBackPressed() }
        tap("ownerKeyCopy")
        waitFor("ownerKeyCopyWarning")
        back()
        until("the warning closed") { !exists("ownerKeyCopyWarning") }
        assertTrue(copiedSensitive.isEmpty())
        tap("ownerKeySaved")
        waitFor("ownerKeyRemoveBody")
        back()
        until("the last question closed") { !exists("ownerKeyRemoveBody") }
        assertTrue(exists("ownerKeySheet"))
        back()
        until("the sheet closed") { !exists("ownerKeySheet") }
        assertStored("went back")
        assertEquals("looked at again at the next start", "tester", env.prefs.getString(OwnerKeysModel.CHECK))
    }

    @Test
    fun afterLaterTheNextAccountIsAskedInASheetOfItsOwn() {
        launch("tester", "other")
        waitFor("ownerKeySheet")
        assertTrue(text("ownerKeyBody"), "@tester" in text("ownerKeyBody"))
        val first = windows().last()
        // before any key was shown there is only Later
        tap("ownerKeyLater")
        until("the next question") { exists("ownerKeyBody") && "@other" in text("ownerKeyBody") }
        assertNotSame("a sheet of its own", first, windows().last())
        assertFalse(exists("ownerKeySaved"))
        show()
        tap("ownerKeyLater")
        until("closed") { !exists("ownerKeySheet") }
        assertStored("put off")
        assertEquals("tester,other", env.prefs.getString(OwnerKeysModel.CHECK))
    }

    /** Nearly everybody who comes from the RN app with a password sees this one: calm words, and nothing to tell afterwards. */
    @Test
    fun aKeyTheOldAppKeptHasWordsOfItsOwn() {
        val inUse = PrivateKey.fromSeed("ecency-native-owner-key-flows-in-use").toWif()
        launch(stored = { VaultAccount(it, AuthType.MASTER_PASSWORD, postingKey = inUse, accessToken = "access-$it", keysToCheck = listOf(node.key.toWif()), keptByRn = true) })
        waitFor("ownerKeySheet")
        assertTrue(text("ownerKeyBody"), text("ownerKeyBody").startsWith("The earlier version of Ecency kept the owner key of @tester for you."))
        assertTrue(text("ownerKeyNote"), text("ownerKeyNote").startsWith("You can also do this later."))
        assertEquals("not in red", look("ownerKeyBody"), look("ownerKeyNote"))
        show()
        tap("ownerKeySaved")
        waitFor("ownerKeyRemoveBody")
        assertTrue(text("ownerKeyRemoveBody"), "Posting, voting and payments work as before." in text("ownerKeyRemoveBody"))
        compose.onNodeWithTag("ownerKeyRemoveConfirm").performClick()
        until("removed") { !exists("ownerKeySheet") }
        assertEquals(inUse to emptyList<String>(), KeyVault(node.store).account("tester")!!.run { postingKey to keysToCheck })
        assertFalse("no key in use went", exists("accountNotice:KEY_SHARED_WITH_OWNER"))
    }

    /** No owner key, but one the account still has on Hive while the app signs with another: nothing calls it an owner key. */
    @Test
    fun aKeyTheAppDoesNotUseIsAskedAboutAsWhatItIs() {
        val inUse = PrivateKey.fromSeed("ecency-native-owner-key-flows-in-use")
        ownOwnerKey = PrivateKey.fromSeed("ecency-native-owner-key-flows-owner").publicKey().toString()
        launch(stored = { VaultAccount(it, AuthType.POSTING_KEY, postingKey = inUse.toWif(), activeKey = inUse.toWif(), memoKey = inUse.toWif(), accessToken = "access-$it", keysToCheck = listOf(node.key.toWif())) })
        waitFor("ownerKeySheet")
        assertEquals("Save this key", text("ownerKeyTitle"))
        assertEquals("This key still belongs to @tester on Hive, but the app does not use it.", text("ownerKeyBody"))
        assertEquals("not in red", look("ownerKeyBody"), look("ownerKeyNote"))
        show()
        val spoken = compose.onNodeWithTag("ownerKeyValue", useUnmergedTree = true).fetchSemanticsNode().config.getOrNull(SemanticsProperties.ContentDescription)
        assertEquals(listOf("@tester, private key shown"), spoken)
        tap("ownerKeyCopy")
        waitFor("ownerKeyCopyWarning")
        assertFalse(text("ownerKeyCopyWarning"), "whole account" in text("ownerKeyCopyWarning"))
        compose.onNodeWithTag("ownerKeyCopyConfirm").performClick()
        tap("ownerKeySaved")
        waitFor("ownerKeyRemoveBody")
        assertFalse(text("ownerKeyRemoveBody"), "owner key" in text("ownerKeyRemoveBody"))
        compose.onNodeWithTag("ownerKeyRemoveConfirm").performClick()
        until("removed") { !exists("ownerKeySheet") }
        assertEquals(inUse.toWif() to emptyList<String>(), KeyVault(node.store).account("tester")!!.run { activeKey to keysToCheck })
    }

    @Test
    fun aKeyInUseIsAskedAboutInRed() {
        launch()
        waitFor("ownerKeySheet")
        assertTrue(text("ownerKeyNote"), text("ownerKeyNote").startsWith("This may be your only copy."))
        assertNotEquals(look("ownerKeyBody"), look("ownerKeyNote"))
    }

    /** The colour and the weight of a text. */
    private fun look(tag: String): Pair<Color, FontWeight?> {
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithTag(tag, useUnmergedTree = true).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        return layouts.first().layoutInput.style.run { color to fontWeight }
    }

    @Test
    fun theKeyIsGivenToNoAccessibilityService() {
        launch()
        show()
        val value = compose.onNodeWithTag("ownerKeyValue", useUnmergedTree = true).fetchSemanticsNode().config
        assertEquals(listOf("Owner Key, private key shown"), value.getOrNull(SemanticsProperties.ContentDescription))
        assertTrue(value.contains(SemanticsProperties.Password))
        assertTrue(compose.onAllNodes(hasText(node.key.toWif(), substring = true), useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
    }

    /** It may have to be written down from the screen: all of it shows, in as many lines as it takes. */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE) // real font metrics
    fun theWholeKeyShows() {
        launch()
        waitFor("ownerKeySheet")
        fun height(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().size.height
        val line = height("ownerKeyTitle")
        show()
        assertTrue("${height("ownerKeyValue")} of $line", height("ownerKeyValue") >= 1.5 * line)
    }

    /** Below Android 9 the clipboard cannot be cleared again (README "Privacy"): the key is read off the screen. */
    @Test
    @Config(sdk = [27])
    fun whereTheClipboardCannotBeClearedThereIsNoCopy() {
        launch()
        show()
        assertFalse(exists("ownerKeyCopy"))
        assertTrue(exists("ownerKeyCopyUnavailable"))
        assertTrue(exists("ownerKeySaved"))
    }

    @Test
    fun withTheLockOnThePinIsAskedOverTheSheet() {
        launch(pin = "1234")
        waitFor("pinScreen")
        until("the nodes answered") { env.ownerKeys.current.question != null }
        assertFalse("not while the app is locked", exists("ownerKeySheet"))
        type("1234")
        waitFor("ownerKeySheet")
        tap("ownerKeyShow")
        until("the PIN pad") { env.appLock.current.isVerifying && exists("pinScreen") }
        assertTrue(exists("ownerKeySheet"))
        assertFalse(exists("ownerKeyValue"))
        type("1234")
        waitFor("ownerKeyValue")
    }

    /** That pad can end in a wipe. The lock screen, which anybody may read, says nothing of a key. */
    @Test
    fun thePinPadOverTheSheetNamesTheKeyAWipeTakes() {
        launch(pin = "1234")
        waitFor("pinScreen")
        until("the nodes answered") { env.ownerKeys.current.question != null }
        fun forgotten(): String {
            compose.onNodeWithTag("pinForgot").performClick()
            waitFor("pinForgotMessage")
            return text("pinForgotMessage").also {
                compose.onNodeWithTag("pinForgotCancel").performClick()
                until("closed") { !exists("pinForgotMessage") }
            }
        }
        assertFalse(forgotten(), "owner key" in forgotten())
        type("1234")
        waitFor("ownerKeySheet")
        tap("ownerKeyShow")
        until("the PIN pad") { env.appLock.current.isVerifying && exists("pinScreen") }
        val goes = "Still stored here: the owner key of @tester, or the one before it. It goes too, for good."
        assertTrue(forgotten(), goes in forgotten())
        assertFalse(goes in text("pinMessage"))
        type("4321")
        until("a wrong PIN") { env.appLock.current.prompt?.failedAttempts == 1 }
        type("4321")
        until("the last try") { goes in text("pinMessage") }
        // all of it can be read, and the pad works on
        compose.awaitScrolledTo("pinMessage")
        type("1234")
        waitFor("ownerKeyValue")
        assertStored("nothing was wiped")
    }

    /** Private keys may be on that screen: the question comes once it is closed. */
    @Test
    fun overTheKeysScreenTheQuestionWaits() {
        launch(screens = NavState().push(AppScreen.Settings).push(AppScreen.BackupKeys))
        waitFor("keysWarning")
        until("the nodes answered") { env.ownerKeys.current.question != null }
        assertFalse(exists("ownerKeySheet"))
        compose.onNodeWithTag("keysCancel").performClick()
        waitFor("ownerKeySheet")
    }

    @Test
    fun everyWindowOfTheQuestionStaysOutOfScreenshots() {
        launch()
        fun assertSecure(window: String) {
            assertTrue(window, windows().isNotEmpty())
            assertTrue(window, windows().all { (it.window!!.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0 })
        }
        show()
        assertSecure("the sheet")
        tap("ownerKeyCopy")
        waitFor("ownerKeyCopyWarning")
        assertSecure("the copy warning")
        compose.onNodeWithTag("ownerKeyCopyConfirm").performClick()
        tap("ownerKeySaved")
        waitFor("ownerKeyRemoveBody")
        assertSecure("the last question")
    }

    /** And called off, it asks the question again: the key can be saved then. */
    @Test
    fun everySignOutSaysThatTheKeyGoesToo() {
        launch()
        fun later(where: String) {
            until("asked after $where") { exists("ownerKeySheet") }
            tap("ownerKeyLater")
            until("closed") { !exists("ownerKeySheet") }
        }
        later("the start")
        fun assertWarns(where: String, cancel: String) {
            until(where) { compose.onAllNodes(hasText("Still stored here: the owner key of @tester, or the one before it.", substring = true), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            assertFalse("only once it was called off", exists("ownerKeySheet"))
            compose.onNodeWithTag(cancel).performClick()
            until("$where closed") { !exists(cancel) }
            later(where)
        }
        compose.runOnUiThread { env.deleteAccount.ask() }
        assertWarns("delete account", "deleteConfirmNo")
        compose.onNodeWithTag("account").performClick()
        waitFor("drawer")
        compose.onNodeWithTag("menu:logout").apply { runCatching { performScrollTo() } }.performClick()
        assertWarns("the menu", "logoutCancel")
        // the accounts sheet gives way to the question
        for ((where, button) in listOf("one account" to "logout:tester", "all accounts" to "accountLogoutAll")) {
            if (!exists("drawerAccounts")) compose.onNodeWithTag("account").performClick()
            waitFor("drawerAccounts")
            compose.onNodeWithTag("drawerAccounts").apply { runCatching { performScrollTo() } }.performClick()
            waitFor("accountSwitcher")
            tap(button)
            assertWarns(where, "logoutCancel")
            assertFalse(exists("accountSwitcher"))
        }
        assertStored("nobody signed out")
    }
}
