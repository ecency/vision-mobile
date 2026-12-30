package com.ecency.app

import android.content.Intent
import android.net.Uri
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.intercept.Interceptor
import coil3.request.ErrorResult
import coil3.request.ImageResult
import com.ecency.app.ui.NavigationViewModel
import com.ecency.app.ui.Navigator
import com.ecency.core.app.AppScreen
import com.ecency.core.app.HiveAuthStep
import com.ecency.core.app.Questions
import com.ecency.core.auth.HiveSignerMessages
import com.ecency.core.secure.AuthType
import com.ecency.core.secure.KeyVault
import com.ecency.core.secure.PinLock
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Links that open the app: cold start, a running app (onNewIntent), and a link that arrives while locked. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LinkEntryTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val node = TestNode()
    private val env by lazy { node.env() }
    private val post = AppScreen.Post("alice", "trending-one")

    @Before
    fun setUp() {
        acceptTerms()
        EcencyGraph.install(env)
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

    private fun link(url: String) = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        .setClass(ApplicationProvider.getApplicationContext(), MainActivity::class.java)

    private fun exists(tag: String) = compose.onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun navigator(scenario: ActivityScenario<MainActivity>): Navigator {
        var nav: Navigator? = null
        scenario.onActivity { nav = ViewModelProvider(it)[NavigationViewModel::class.java].navigator }
        return nav!!
    }

    private fun idle() = shadowOf(android.os.Looper.getMainLooper()).idle()

    @Test
    fun aColdStartLinkOpensItsScreenOnceEvenAfterRecreation() {
        val scenario = ActivityScenario.launch<MainActivity>(link("https://ecency.com/@alice/trending-one"))
        compose.await("exists(\"postTitle\")") { idle(); exists("postTitle") }
        assertEquals(listOf<AppScreen>(post), navigator(scenario).screens)
        scenario.onActivity { navigator(scenario).push(AppScreen.Profile("bob")) } // the reader moved on
        scenario.recreate() // savedInstanceState != null: the launch intent is not handled again
        compose.await("exists(\"profile\")") { idle(); exists("profile") }
        assertEquals(listOf(post, AppScreen.Profile("bob")), navigator(scenario).screens)
        scenario.close()
    }

    @Test
    fun aColdStartLinkUnderTheWelcomeScreenOpensOnceTheTermsAreAccepted() {
        // RN #2627: a first launch from a link showed the welcome screen and then lost the link
        env.prefs.putString(com.ecency.core.app.WelcomeGate.LAST_VERSION, "")
        env.prefs.putString(com.ecency.core.app.WelcomeGate.TERMS, "")
        ApplicationProvider.getApplicationContext<android.content.Context>()
            .getSharedPreferences("ecency.ui", android.content.Context.MODE_PRIVATE).edit().putBoolean("termsAccepted", false).commit()
        val scenario = ActivityScenario.launch<MainActivity>(link("https://ecency.com/@alice/trending-one"))
        compose.await("exists(\"welcome\")") { idle(); exists("welcome") }
        assertFalse("nothing behind the welcome screen", exists("postTitle"))
        // the target is kept while the terms show
        compose.await("navigator(scenario).screens.isNotEmpty()") { idle(); navigator(scenario).screens.isNotEmpty() }
        assertEquals(listOf<AppScreen>(post), navigator(scenario).screens)
        compose.onNode(hasTestTag("welcomeTerms"), useUnmergedTree = true).performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        compose.onNode(hasTestTag("welcomeStart"), useUnmergedTree = true).performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        compose.await("exists(\"postTitle\")") { idle(); exists("postTitle") }
        assertEquals(listOf<AppScreen>(post), navigator(scenario).screens)
        scenario.close()
    }

    @Test
    fun widgetShortcutsOpenTheirPlaceAndScreensThatNeedAnAccountAskForTheLogin() {
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        compose.await("exists(\"tabBar\")") { idle(); exists("tabBar") }
        scenario.onActivity { it.handleLink(link(com.ecency.core.app.AppShortcuts.NOTIFICATIONS)) }
        compose.await("the Notifications tab") { idle(); navigator(scenario).state.tab == com.ecency.core.app.AppTab.NOTIFICATION }
        scenario.onActivity { it.handleLink(link(com.ecency.core.app.AppShortcuts.PERKS)) }
        idle()
        compose.waitForIdle()
        assertFalse("signed out: Perks is behind the login", AppScreen.Perks in navigator(scenario).screens)
        scenario.onActivity { it.handleLink(link(com.ecency.core.app.AppShortcuts.NEW_WAVE)) }
        compose.await("the Waves tab") { idle(); navigator(scenario).state.tab == com.ecency.core.app.AppTab.WAVES }
        scenario.onActivity { it.handleLink(link("ecency://compose/evil")) }
        idle()
        assertFalse("an unknown shortcut opens nothing", navigator(scenario).screens.any { it is AppScreen.Editor })
        scenario.close()
    }

    @Test
    fun aLinkToTheRunningAppGoesOnTopOfTheOpenTab() {
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        compose.await("exists(\"tabBar\")") { idle(); exists("tabBar") }
        scenario.onActivity { it.handleLink(link("https://ecency.com/@alice")) } // what onNewIntent calls
        compose.await("navigator(scenario).screens.isNotEmpty()") { idle(); navigator(scenario).screens.isNotEmpty() }
        assertEquals(listOf<AppScreen>(AppScreen.Profile("alice")), navigator(scenario).screens)
        scenario.onActivity { it.handleLink(link("https://evil.example/@alice/x")) }
        idle()
        assertEquals("other hosts are ignored", 1, navigator(scenario).screens.size)
        scenario.close()
    }

    /** Links and shares with a value only the app that sent them can unpack: what can be read still counts, the rest is as if it were not there. */
    private fun opensWithAValueOfTheirOwn() {
        val packed = { url: String -> link(url).putExtra("their.own", TheirOwn()).fromAnotherApp() }
        var scenario: ActivityScenario<MainActivity>? = null
        assertEquals("the link opens", null, runCatching { scenario = ActivityScenario.launch(packed("https://ecency.com/@alice/trending-one")) }.exceptionOrNull())
        compose.await("exists(\"postTitle\")") { idle(); exists("postTitle") }
        val again = runCatching {
            scenario!!.onActivity { androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(it, packed("https://ecency.com/@alice")) }
        }
        assertEquals("the next link opens", null, again.exceptionOrNull())
        compose.await("exists(\"profile\")") { idle(); exists("profile") }
        assertEquals(listOf(post, AppScreen.Profile("alice")), navigator(scenario!!).screens)
        scenario!!.close()
    }

    @Test
    fun aLinkWithAnAppsOwnValueOpens() = opensWithAValueOfTheirOwn()

    @Test
    @Config(sdk = [30])
    fun aLinkWithAnAppsOwnValueOpensBeforeAndroid13() = opensWithAValueOfTheirOwn()

    /** The word that marks a tapped notification, as such a value: no notification. */
    @Test
    fun aNotificationsMarkThatCannotBeReadIsNone() {
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        compose.await("exists(\"tabBar\")") { idle(); exists("tabBar") }
        val tap = Intent(Intent.ACTION_MAIN).putExtra("message_id", TheirOwn()).putExtra("type", "follow").fromAnotherApp()
        scenario.onActivity { activity -> assertEquals(null, runCatching { activity.handlePush(tap) }.exceptionOrNull()) }
        scenario.close()
    }

    @Test
    fun anUnclaimedEcencyPageOpensInTheBrowserNotNothing() {
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        compose.await("exists(\"tabBar\")") { idle(); exists("tabBar") }
        scenario.onActivity { activity ->
            shadowOf(activity).clearNextStartedActivities()
            activity.handleLink(link("https://ecency.com/faq"))
            assertNotABareView(shadowOf(activity).nextStartedActivity, "https://ecency.com/faq")
            // a page a screen claims, and other hosts, start nothing
            activity.handleLink(link("https://ecency.com/@alice/feed"))
            activity.handleLink(link("https://evil.example/faq"))
            assertEquals(null, shadowOf(activity).nextStartedActivity)
        }
        idle()
        assertEquals(listOf<AppScreen>(AppScreen.Profile("alice", "")), navigator(scenario).screens)
        scenario.close()
    }

    /**
     * The browser fallback never hands Android a bare VIEW: this app is the verified handler of ecency.com links, so
     * one would come straight back here and loop. Without a Custom Tabs browser it is a chooser that leaves the app
     * out (Robolectric resolves no intents, so the intent itself is checked).
     */
    private fun assertNotABareView(started: Intent?, url: String) {
        assertEquals(Intent.ACTION_CHOOSER, started?.action)
        @Suppress("DEPRECATION") val target = started?.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
        assertEquals(Intent.ACTION_VIEW, target?.action)
        assertEquals(url, target?.dataString)
        @Suppress("DEPRECATION") val excluded = started?.getParcelableArrayExtra(Intent.EXTRA_EXCLUDE_COMPONENTS)?.toList()
        assertEquals(listOf(android.content.ComponentName(ApplicationProvider.getApplicationContext(), MainActivity::class.java)), excluded)
    }

    @Test
    fun theFallbackForAPageThatWouldComeBackHereNeverLoops() {
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        compose.await("exists(\"tabBar\")") { idle(); exists("tabBar") }
        scenario.onActivity { activity ->
            shadowOf(activity).clearNextStartedActivities()
            // matches the manifest's /@.* App Link pattern, and no screen claims it
            activity.handleLink(link("https://ecency.com/@alice/Some.Thing"))
            assertNotABareView(shadowOf(activity).nextStartedActivity, "https://ecency.com/@alice/Some.Thing")
            assertEquals(null, shadowOf(activity).nextStartedActivity)
        }
        scenario.close()
    }

    @Test
    fun aDefaultBrowserWithoutCustomTabsGetsThePageThroughTheBrowserSelector() {
        val pm = shadowOf(ApplicationProvider.getApplicationContext<android.content.Context>().packageManager)
        pm.addResolveInfoForIntent(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_BROWSER),
            android.content.pm.ResolveInfo().apply { activityInfo = android.content.pm.ActivityInfo().apply { packageName = "org.example.plain"; name = "Browser" } },
        )
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        compose.await("exists(\"tabBar\")") { idle(); exists("tabBar") }
        scenario.onActivity { activity ->
            shadowOf(activity).clearNextStartedActivities()
            activity.handleLink(link("https://ecency.com/@alice/Some.Thing"))
            val started = shadowOf(activity).nextStartedActivity
            assertEquals("no chooser", Intent.ACTION_VIEW, started?.action)
            assertEquals("https://ecency.com/@alice/Some.Thing", started?.dataString)
            // the selector resolves browser apps only, so this app (an ecency.com handler) is never picked
            assertEquals(Intent.ACTION_MAIN, started?.selector?.action)
            assertTrue(started?.selector?.hasCategory(Intent.CATEGORY_APP_BROWSER) == true)
            assertEquals(null, shadowOf(activity).nextStartedActivity)
        }
        scenario.close()
    }

    @Test
    fun withACustomTabsBrowserTheTabIsPinnedToIt() {
        val pm = shadowOf(ApplicationProvider.getApplicationContext<android.content.Context>().packageManager)
        val browser = "org.example.browser"
        pm.addResolveInfoForIntent(
            Intent(Intent.ACTION_VIEW, Uri.parse("http://")),
            android.content.pm.ResolveInfo().apply { activityInfo = android.content.pm.ActivityInfo().apply { packageName = browser; name = "Browser" } },
        )
        pm.addResolveInfoForIntent(
            Intent("android.support.customtabs.action.CustomTabsService").setPackage(browser),
            android.content.pm.ResolveInfo().apply { serviceInfo = android.content.pm.ServiceInfo().apply { packageName = browser; name = "Tabs" } },
        )
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        compose.await("exists(\"tabBar\")") { idle(); exists("tabBar") }
        scenario.onActivity { activity ->
            shadowOf(activity).clearNextStartedActivities()
            activity.handleLink(link("https://ecency.com/@alice/Some.Thing"))
            val started = shadowOf(activity).nextStartedActivity
            assertEquals(Intent.ACTION_VIEW, started?.action)
            assertEquals(browser, started?.`package`)
        }
        scenario.close()
    }

    @Test
    fun aLinkWhileLockedOpensBehindTheLock() {
        node.signIn()
        PinLock(KeyVault(node.store), PinLock.DEFAULT_ITERATIONS).setPin("1234")
        val scenario = ActivityScenario.launch<MainActivity>(link("https://ecency.com/@alice/trending-one"))
        compose.await("exists(\"pinScreen\")") { idle(); exists("pinScreen") }
        assertEquals(listOf<AppScreen>(post), navigator(scenario).screens)
        assertFalse("nothing of the post shows over the lock", exists("postTitle"))
        assertTrue(exists("pinScreen"))
        scenario.close()
    }

    // ---- #3819: the "1-Click login" link of the account e-mail ----

    private val code by lazy { HiveSignerMessages.code("tester", node.key, env.nowMillis()) }
    private val loginLink by lazy { "https://ecency.com/auth/app?username=tester&code=$code" }

    private fun click(tag: String) = compose.onNode(hasTestTag(tag), useUnmergedTree = true).performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)

    /** How often the link's code went out to be exchanged. */
    private fun exchanges() = node.auth.requests.count { code in it.body.orEmpty() }

    /** Approves the open question once it was in view for its moment, and waits for the sign-in. */
    private fun approveAndSignIn() {
        shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(Questions.WAIT_MILLIS))
        compose.waitForIdle()
        assertEquals("nothing goes out before the tap", 0, exchanges())
        click("linkApprove")
        compose.await("signed in") { idle(); env.session.current.username == "tester" }
        assertEquals(1, exchanges())
    }

    @Test
    fun theLoginLinkStartsTheAppWithItsQuestionAndSignsIn() {
        val scenario = ActivityScenario.launch<MainActivity>(link(loginLink))
        compose.await("exists(\"codeLogin\")") { idle(); exists("codeLogin") }
        assertEquals(null, env.session.current.username)
        approveAndSignIn()
        assertTrue(navigator(scenario).state.atRoot)
        assertFalse(exists("codeLogin"))
        scenario.recreate() // the launch intent is not handled again
        idle()
        assertEquals(null, env.authLinks.current.prompt)
        scenario.close()
    }

    @Test
    fun theLoginLinkUnderTheWelcomeScreenAsksOnceTheTermsAreAccepted() {
        env.prefs.putString(com.ecency.core.app.WelcomeGate.LAST_VERSION, "")
        env.prefs.putString(com.ecency.core.app.WelcomeGate.TERMS, "")
        ApplicationProvider.getApplicationContext<android.content.Context>()
            .getSharedPreferences("ecency.ui", android.content.Context.MODE_PRIVATE).edit().putBoolean("termsAccepted", false).commit()
        val scenario = ActivityScenario.launch<MainActivity>(link(loginLink))
        compose.await("exists(\"welcome\")") { idle(); exists("welcome") }
        shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(2 * Questions.WAIT_MILLIS))
        assertFalse("no question before the terms", exists("codeLogin"))
        click("welcomeTerms")
        click("welcomeStart")
        compose.await("exists(\"codeLogin\")") { idle(); exists("codeLogin") }
        approveAndSignIn()
        scenario.close()
    }

    @Test
    fun theLoginLinkToTheRunningAppAsksOverTheLoginScreenWhichClosesAfterIt() {
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        compose.await("exists(\"tabBar\")") { idle(); exists("tabBar") }
        scenario.onActivity { navigator(scenario).push(AppScreen.Register()); navigator(scenario).push(AppScreen.Login) }
        compose.await("exists(\"login\")") { idle(); exists("login") }
        scenario.onActivity { it.handleLink(link(loginLink)) } // what onNewIntent calls
        compose.await("exists(\"codeLogin\")") { idle(); exists("codeLogin") }
        click("linkCancel")
        compose.await("the question is gone") { idle(); !exists("codeLogin") }
        assertEquals("Cancel leaves everything as it was", listOf(AppScreen.Register(), AppScreen.Login), navigator(scenario).screens)

        // also while a wallet is asked on the login screen
        click("loginHiveAuth")
        scenario.onActivity { env.session.startHiveAuth("other") }
        compose.await("the wallet's request") { idle(); env.session.current.hiveAuth?.step == HiveAuthStep.WAITING && exists("hiveAuthSheet") }
        scenario.onActivity { it.handleLink(link(loginLink)) }
        compose.await("exists(\"codeLogin\")") { idle(); exists("codeLogin") }
        approveAndSignIn()
        compose.await("the login and register screens closed") { idle(); navigator(scenario).state.atRoot }
        assertFalse(exists("hiveAuthSheet"))
        assertEquals(null, env.session.current.hiveAuth)
        scenario.close()
    }

    @Test
    fun theLoginLinkWaitsBehindTheLock() {
        KeyVault(node.store).run {
            save(VaultAccount("other", AuthType.POSTING_KEY, postingKey = node.key.toWif()))
            setCurrentUsername("other")
            PinLock(this, PinLock.DEFAULT_ITERATIONS).setPin("1234")
        }
        val scenario = ActivityScenario.launch<MainActivity>(link(loginLink))
        compose.await("exists(\"pinScreen\")") { idle(); exists("pinScreen") }
        shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(2 * Questions.WAIT_MILLIS))
        assertFalse(exists("codeLogin"))
        "1234".forEach { click("pinKey$it") }
        compose.await("exists(\"codeLogin\")") { idle(); exists("codeLogin") }
        assertEquals("other", env.session.current.username)
        approveAndSignIn()
        scenario.close()
    }

    /** Reopened from the recent apps, Android hands a finished activity the intent that once started it. */
    @Test
    fun aLinkIsNotAskedAboutAgainWhenTheAppIsReopenedFromTheRecentApps() {
        val scenario = ActivityScenario.launch<MainActivity>(link(loginLink).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY))
        compose.await("exists(\"tabBar\")") { idle(); exists("tabBar") }
        assertEquals(null, env.authLinks.current.prompt)
        // a post it was opened with is still a fine place to come back to
        scenario.onActivity { it.handleLink(link("https://ecency.com/@alice/trending-one").addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)) }
        compose.await("the post") { idle(); navigator(scenario).screens == listOf<AppScreen>(post) }
        scenario.close()
    }

    /** A share, a tapped notification and what a link asked for were answered the first time; only a page to read opens again. */
    @Test
    fun nothingIsDoneTwiceWhenTheAppIsReopenedFromTheRecentApps() {
        node.signIn()
        fun again(intent: Intent) = intent.addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)
        val app = ApplicationProvider.getApplicationContext<android.content.Context>()
        val shared = Intent(Intent.ACTION_SEND).setClass(app, MainActivity::class.java).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "Shared before")
        val pushed = Intent(Intent.ACTION_MAIN).setClass(app, MainActivity::class.java)
            .putExtra("google.message_id", "m1").putExtra("type", "mention").putExtra("source", "bob").putExtra("target", "tester").putExtra("permlink1", "a-post")
        val scenario = ActivityScenario.launch<MainActivity>(again(Intent(shared)))
        compose.await("exists(\"tabBar\")") { idle(); exists("tabBar") && env.session.current.username == "tester" }
        val nav = navigator(scenario)
        scenario.onActivity { activity ->
            activity.handlePush(again(Intent(pushed)))
            activity.handleLink(again(link(com.ecency.core.app.AppShortcuts.WRITE)))
            activity.handleLink(again(link("https://ecency.com/waves?text=Shared%20before")))
            activity.handleLink(again(link("ecency://transfer?to=bob&amount=1.000%20HIVE")))
            shadowOf(activity).clearNextStartedActivities()
            activity.handleLink(again(link("https://ecency.com/faq")))
            assertEquals(null, shadowOf(activity).nextStartedActivity)
        }
        repeat(20) { idle(); compose.waitForIdle() }
        assertFalse("the share is not offered again", env.share.current.choosing)
        assertEquals("no screen, no tab", com.ecency.core.app.NavState(), nav.state)
        assertEquals(null, env.authLinks.current.prompt)
        assertEquals("the wave's text is not asked for", null, env.waves.pendingComposeText)

        // the same ones, opened by somebody
        scenario.onActivity { it.handlePush(pushed) }
        compose.await("the notification's post") { idle(); nav.screens == listOf<AppScreen>(AppScreen.Post("bob", "a-post")) }
        scenario.onActivity { it.handleShare(shared) }
        compose.await("the share's question") { idle(); env.share.current.choosing }
        scenario.close()
    }

    /** What is opened from outside would otherwise open unseen, behind the picture or the video in front. */
    @Test
    fun aLinkANotificationOrAShareTakesThePlaceOfAnOpenSheet() {
        node.signIn()
        val app = ApplicationProvider.getApplicationContext<android.content.Context>()
        val scenario = ActivityScenario.launch<MainActivity>(Intent(Intent.ACTION_MAIN).setClass(app, MainActivity::class.java))
        compose.await("exists(\"tabBar\")") { idle(); exists("tabBar") && env.session.current.username == "tester" }
        val nav = navigator(scenario)
        val sheets = nav.sheets
        var reply by sheets.reply
        var tip by sheets.tip
        fun shows(what: AppScreen) = compose.await("$what") { idle(); nav.screens.lastOrNull() == what }

        scenario.onActivity { activity ->
            sheets.gallery = listOf("https://images.example/one.jpg") to 0
            sheets.reading.quickProfile = "bob"
            sheets.link = "https://example.com"
            activity.handleLink(link("https://ecency.com/hive-100001/@alice/trending-one"))
        }
        shows(post)
        assertEquals(listOf(null, null, null), listOf(sheets.gallery, sheets.reading.quickProfile, sheets.link))

        scenario.onActivity { activity ->
            sheets.accounts = true
            tip = post.let { com.ecency.core.api.model.PostKey(it.author, it.permlink) }
            activity.handlePush(Intent(Intent.ACTION_MAIN).setClass(app, MainActivity::class.java)
                .putExtra("google.message_id", "m1").putExtra("type", "mention").putExtra("source", "bob").putExtra("target", "tester").putExtra("permlink1", "a-post"))
        }
        shows(AppScreen.Post("bob", "a-post"))
        assertEquals(false to null, sheets.accounts to tip)

        scenario.onActivity { activity ->
            sheets.confirmLogout = true
            activity.handleShare(Intent(Intent.ACTION_SEND).setClass(app, MainActivity::class.java).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "Shared"))
        }
        compose.await("the share's question") { idle(); env.share.current.choosing && !sheets.confirmLogout }
        scenario.onActivity { env.share.choose(com.ecency.core.app.ShareTarget.WAVE) }

        // a text nobody sent, and a tip that is being confirmed, stay in front
        val parent = com.ecency.core.api.model.Post("alice", "trending-one")
        scenario.onActivity { reply = env.replyModel(parent.key, parent).also { it.setText("Half an answer") }; tip = parent.key }
        compose.await("the tip's account") { idle(); sheets.tip.peekModel<com.ecency.core.app.TipModel>()?.current?.user == "tester" }
        scenario.onActivity { activity ->
            sheets.tip.peekModel<com.ecency.core.app.TipModel>()!!.apply { setAmount("1"); send() }
            activity.handleLink(link("https://ecency.com/hive-100001/@alice/trending-one"))
        }
        shows(post)
        assertEquals("Half an answer", reply?.current?.text)
        assertEquals(parent.key, tip)
        scenario.close()
    }

    /** Also a link that leads to a form, a shop or the sign-up; a tip with something in it keeps its place. */
    @Test
    fun aLinkToATransferAShopOrTheSignUpTakesThePlaceOfAnOpenSheet() {
        node.signIn()
        val app = ApplicationProvider.getApplicationContext<android.content.Context>()
        val scenario = ActivityScenario.launch<MainActivity>(Intent(Intent.ACTION_MAIN).setClass(app, MainActivity::class.java))
        compose.await("exists(\"tabBar\")") { idle(); exists("tabBar") && env.session.current.username == "tester" }
        val nav = navigator(scenario)
        val links = listOf(
            "ecency://transfer?to=bob" to AppScreen.Transfer("transfer", "HIVE", "hive", "bob"),
            "https://ecency.com/purchase?type=boost&username=bob" to AppScreen.AccountBoost("bob"),
            "https://ecency.com/signup?referral=bob" to AppScreen.Register("bob"),
        )
        for ((url, screen) in links) {
            scenario.onActivity { nav.sheets.gallery = listOf("https://images.example/one.jpg") to 0; it.handleLink(link(url)) }
            compose.await("$screen") { idle(); nav.screens.lastOrNull() == screen }
            assertEquals("$screen shows in front", null, nav.sheets.gallery)
        }

        var tip by nav.sheets.tip
        val key = com.ecency.core.api.model.PostKey("alice", "trending-one")
        scenario.onActivity { nav.reset(); tip = key }
        compose.await("the tip's account") { idle(); nav.sheets.tip.peekModel<com.ecency.core.app.TipModel>()?.current?.user == "tester" }
        for ((url, screen) in links) {
            scenario.onActivity { nav.sheets.tip.peekModel<com.ecency.core.app.TipModel>()!!.setAmount("1"); it.handleLink(link(url)) }
            compose.await("$screen") { idle(); nav.screens.lastOrNull() == screen }
            assertEquals(key, tip)
        }
        scenario.close()
    }

    /** What was chosen in a sheet and not applied is nowhere else either: a weight for a vote, the feed's filters. */
    @Test
    fun aLinkLeavesAChoiceNobodyAppliedInFront() {
        node.signIn()
        val app = ApplicationProvider.getApplicationContext<android.content.Context>()
        val scenario = ActivityScenario.launch<MainActivity>(Intent(Intent.ACTION_MAIN).setClass(app, MainActivity::class.java))
        compose.await("a post in the feed") { idle(); env.session.current.username == "tester" && exists("tabBar") }
        val nav = navigator(scenario)
        val sheets = nav.sheets
        var vote by sheets.vote
        val card = com.ecency.core.app.PostCard(
            com.ecency.core.api.model.PostKey("alice", "trending-one"), "alice", "", 25, "t", "", null, "2026-01-01T00:00:00", 0L, "c", null, null,
            1.0, "$1.00", false, 4, 0, false, false, false, false, emptyList(), null,
        )
        for (chosen in listOf(false, true)) {
            scenario.onActivity { nav.reset(); vote = card; sheets.reading.customise = true }
            compose.await("both sheets") { idle(); exists("voteSubmit") && exists("customiseSheet") }
            if (chosen) {
                click("votePreset:25")
                compose.onAllNodes(androidx.compose.ui.test.isToggleable() and androidx.compose.ui.test.hasAnyAncestor(hasTestTag("customiseSheet")))[0]
                    .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
            }
            compose.waitForIdle()
            scenario.onActivity { it.handleLink(link("https://ecency.com/hive-100001/@alice/trending-one")) }
            compose.await("the post") { idle(); nav.screens.lastOrNull() == post }
            assertEquals("chosen: $chosen", chosen to chosen, (vote != null) to sheets.reading.customise)
        }
        scenario.close()
    }

    /** A reply without a word is no text nobody sent, whatever is open over it; what is typed or waits in the tool is. */
    @Test
    fun aLinkTakesThePlaceOfAnEmptyReplyAndTheToolOverIt() {
        node.signIn()
        val app = ApplicationProvider.getApplicationContext<android.content.Context>()
        val scenario = ActivityScenario.launch<MainActivity>(Intent(Intent.ACTION_MAIN).setClass(app, MainActivity::class.java))
        compose.await("exists(\"tabBar\")") { idle(); exists("tabBar") && env.session.current.username == "tester" }
        val nav = navigator(scenario)
        var reply by nav.sheets.reply
        var tool by nav.sheets.reply.sheet
        val parent = com.ecency.core.api.model.Post("alice", "trending-one")
        fun assistant() = nav.sheets.reply.sheet.peekModel<com.ecency.core.app.AiAssistModel>()
        fun openTheAssistant() {
            scenario.onActivity { reply = env.replyModel(parent.key, parent); tool = "aiAssist" }
            compose.await("the assistant") { idle(); assistant()?.current?.owner == "tester" }
        }

        openTheAssistant()
        scenario.onActivity { it.handleLink(link("https://ecency.com/hive-100001/@alice/trending-one")) }
        compose.await("the post") { idle(); nav.screens.lastOrNull() == post }
        assertEquals(null to null, reply to tool)

        openTheAssistant()
        scenario.onActivity {
            assistant()!!.setText("Words for the assistant")
            it.handleLink(link("https://ecency.com/hive-100001/@bob/a-post"))
        }
        compose.await("the other post") { idle(); nav.screens.lastOrNull() == AppScreen.Post("bob", "a-post") }
        assertEquals("aiAssist", tool)
        assertEquals("Words for the assistant", assistant()?.current?.text)
        scenario.close()
    }

    /** Signed out, a share asks for the sign-in: also that shows in front. */
    @Test
    fun aShareThatNeedsASignInTakesThePlaceOfAnOpenSheet() {
        val app = ApplicationProvider.getApplicationContext<android.content.Context>()
        val scenario = ActivityScenario.launch<MainActivity>(Intent(Intent.ACTION_MAIN).setClass(app, MainActivity::class.java))
        compose.await("exists(\"tabBar\")") { idle(); exists("tabBar") }
        val nav = navigator(scenario)
        scenario.onActivity { activity ->
            nav.sheets.gallery = listOf("https://images.example/one.jpg") to 0
            activity.handleShare(Intent(Intent.ACTION_SEND).setClass(app, MainActivity::class.java).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "Shared"))
        }
        compose.await("the login") { idle(); nav.screens.lastOrNull() == AppScreen.Login }
        assertEquals(null, nav.sheets.gallery)
        scenario.close()
    }

    /** The saved navigation is this app's own: the activity is exported, and an intent's extras are whoever started it. */
    @Test
    fun whatAnotherAppPutsIntoTheLaunchIsNeverTheNavigation() {
        node.signIn()
        fun launch() = Intent(Intent.ACTION_MAIN).setClass(ApplicationProvider.getApplicationContext(), MainActivity::class.java)
        val screens = arrayListOf("tab\u001FWALLET", "pending\u001FDAPP_BROWSER\u001Fhttps://page.example", "transfer\u001Ftransfer\u001FHIVE\u001Fhive\u001Fbob")
        val scenario = ActivityScenario.launch<MainActivity>(launch().putStringArrayListExtra(NavigationViewModel.KEY, screens).putExtra(NavigationViewModel.KEY_OWNER, "tester"))
        compose.await("exists(\"tabBar\")") { idle(); exists("tabBar") && env.session.current.username == "tester" }
        assertEquals(com.ecency.core.app.NavState(), navigator(scenario).state)
        // its own is still there after the process ended
        scenario.onActivity { navigator(scenario).push(post) }
        val handle = androidx.lifecycle.SavedStateHandle(mapOf(NavigationViewModel.KEY to ArrayList(navigator(scenario).state.encode()), NavigationViewModel.KEY_OWNER to "tester"))
        assertEquals(listOf<AppScreen>(post), NavigationViewModel(handle).navigator.screens)
        scenario.close()

        // a text under the same name does not end the app
        ActivityScenario.launch<MainActivity>(launch().putExtra(NavigationViewModel.KEY, "text")).use { again ->
            assertEquals(com.ecency.core.app.NavState(), navigator(again).state)
        }
    }

    /** With a `state` it is the website's own HiveSigner answer: its page reads it, in the browser. */
    @Test
    fun theWebsitesOwnAnswerOnTheLoginPathGoesOnInTheBrowser() {
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        compose.await("exists(\"tabBar\")") { idle(); exists("tabBar") }
        val url = "https://ecency.com/auth/app?username=tester&code=abc&state=xyz"
        scenario.onActivity { activity ->
            shadowOf(activity).clearNextStartedActivities()
            activity.handleLink(link(url))
            assertNotABareView(shadowOf(activity).nextStartedActivity, url)
        }
        idle()
        assertEquals(null, env.authLinks.current.prompt)
        scenario.close()
    }

    @Test
    fun authLinksGoToTheLinkModelNotTheNavigation() {
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        compose.await("exists(\"tabBar\")") { idle(); exists("tabBar") }
        scenario.onActivity { it.handleLink(link("ecency://login?username=tester&callback=https%3A%2F%2Fexample.com%2Fcb")) }
        idle()
        assertTrue(navigator(scenario).state.atRoot)
        scenario.close()
    }

    @Test
    fun aColdStartEntryWaitsForTheAccountsBeforeGating() {
        node.signIn()
        val gate = java.util.concurrent.CountDownLatch(1)
        node.store.readGate = gate
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        val transfer = AppScreen.of(com.ecency.core.app.RouteName.TRANSFER)
        scenario.onActivity { it.openEntry(com.ecency.core.app.NavEntry(com.ecency.core.app.AppTab.WALLET, listOf(transfer))) }
        idle()
        assertTrue("still reading the accounts: nothing opened yet", navigator(scenario).state.atRoot)
        gate.countDown()
        compose.await("navigator(scenario).screens.isNotEmpty()") { idle(); navigator(scenario).screens.isNotEmpty() }
        assertEquals("signed in: the gated screen, not the login screen", listOf(transfer), navigator(scenario).screens)
        assertEquals(com.ecency.core.app.AppTab.WALLET, navigator(scenario).state.tab)
        scenario.close()
    }
}
