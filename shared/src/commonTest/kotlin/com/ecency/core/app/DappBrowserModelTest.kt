package com.ecency.core.app

import com.ecency.core.api.json.SafeJson
import com.ecency.core.hive.KeyRole
import com.ecency.core.hive.PrivateKey
import com.ecency.core.hive.Signature
import com.ecency.core.l10n.L
import com.ecency.core.secure.AuthType
import com.ecency.core.secure.KeyVault
import com.ecency.core.secure.PinLock
import com.ecency.core.secure.SecureStoreException
import com.ecency.core.secure.VaultAccount
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** RN dappBrowser and useHiveBridgeHandler: tabs, the URL bar, and the bridge's rules. */
class DappBrowserModelTest {
    private val alice = "spike-alice"
    private val origin = "https://dapp.example"

    private suspend fun signedIn(scope: TestScope, account: VaultAccount? = VaultAccount(
        alice, AuthType.MASTER_PASSWORD,
        postingKey = AppTestKeys.wif(alice, KeyRole.POSTING), activeKey = AppTestKeys.wif(alice, KeyRole.ACTIVE), accessToken = "access-$alice",
    ), before: suspend (com.ecency.core.api.Sent) -> com.ecency.core.api.rpc.HttpResult? = { null }): TestApp {
        val app = appWithAccounts(scope, before = before)
        if (account != null) KeyVault(app.store).run { save(account); setCurrentUsername(account.username) }
        app.env.session.start()
        scope.testScheduler.advanceUntilIdle()
        return app
    }

    /** Every answer the page got, parsed. */
    private class Page {
        val answers = mutableListOf<JsonObject>()
        val reply = DappBrowserModel.BridgeReply { answers += Json.parseToJsonElement(it).jsonObject }
        val last: JsonObject get() = answers.last()
        val lastResponse: JsonObject get() = last["response"]!!.jsonObject
        fun error(): String? = lastResponse["error"]?.jsonPrimitive?.contentOrNull
    }

    private fun browser(app: TestApp, url: String? = "$origin/app") = app.env.dappBrowserModel(url)

    private fun keychain(type: String, extra: String, id: Int = 1, domain: String = "https://ecency.com") =
        """{"name":"swRequest_hive","request_id":$id,"data":{"type":"$type","domain":"$domain"$extra}}"""

    private fun send(b: DappBrowserModel, page: Page, message: String, frame: String = origin, main: Boolean = true) =
        b.bridgeMessage(b.current.activeTabId, frame, main, message, page.reply)

    // ---- tabs and URL bar ----

    @Test
    fun theUrlBarNormalisesAndTabsBehaveAsRn() = runTest {
        val app = signedIn(this)
        val b = browser(app, null)
        assertTrue(b.current.showsHome)
        b.setUrlText("peakd.com")
        b.submitUrl()
        assertEquals("https://peakd.com", b.current.activeTab.url)
        assertEquals("peakd.com", b.current.displayUrl)
        assertTrue(b.current.isSecure)
        val firstLoad = b.current.activeTab.load
        b.navigate("hive dapps")
        assertEquals("https://www.google.com/search?q=hive%20dapps", b.current.activeTab.url)
        assertTrue(b.current.activeTab.load > firstLoad, "a typed address asks the web view to load")
        // typed schemes that are not web pages never load
        b.navigate("javascript:alert(1)")
        assertTrue(b.current.activeTab.url!!.startsWith("https://www.google.com/search"))
        b.navigate("file:///etc/hosts")
        assertTrue(b.current.activeTab.url!!.startsWith("https://www.google.com/search"))

        b.addTab()
        assertEquals(2, b.current.tabs.size)
        assertTrue(b.current.showsHome)
        val second = b.current.activeTabId
        b.closeTab(second)
        assertEquals(1, b.current.tabs.size)
        assertFalse(b.current.canCloseTabs)
        b.closeTab(b.current.activeTabId)
        assertEquals(1, b.current.tabs.size, "the last tab closing leaves a fresh home tab")
        assertTrue(b.current.showsHome)
        assertFalse(b.home(), "home on the home screen closes the browser")
    }

    /**
     * Home leaves the page for good (RN unmounts its web view): the tab starts over as a new one in its place, so the
     * platform drops the old view, what that page still reports finds no tab, and the next pick loads.
     */
    @Test
    fun homeStartsTheTabOver() = runTest {
        val app = signedIn(this)
        val b = browser(app, null)
        b.navigate("https://peakd.com")
        val left = b.current.activeTab
        b.addTab()
        b.navigate("https://hive.blog")
        b.switchTab(left.id)

        assertTrue(b.home())
        assertTrue(b.current.showsHome)
        assertEquals(listOf(null, "https://hive.blog"), b.current.tabs.map { it.url }, "the tab keeps its place")
        assertFalse(b.current.tabs.any { it.id == left.id }, "the page left behind has no tab any more")
        assertEquals("", b.current.urlText)

        // the page left behind says something late: nobody listens
        b.pageCommitted(left.id, "https://peakd.com/trending")
        b.pageChanged(left.id, "https://peakd.com/trending", "PeakD", canGoBack = false, canGoForward = false)
        assertTrue(b.current.showsHome, "a page never brings itself back")
        assertEquals(BrowserTab.HOME_TITLE, b.current.activeTab.title)

        // the next pick is a load of its own, also when the page before was its tab's first
        b.navigate("https://playhivegrove.com")
        val next = b.current.activeTab
        assertFalse(next.id == left.id && next.load == left.load, "the platforms load on a new tab or a new load")
        b.addTab()
        assertEquals(3, b.current.tabs.map { it.id }.toSet().size)
    }

    // ---- the address: the page that is open, or the one the user asked for ----

    @Test
    fun theAddressNamesThePageThatIsOpenUntilAnotherOneOpens() = runTest {
        val app = signedIn(this)
        val b = browser(app, "http://plain.example/app")
        val tab = b.current.activeTabId
        b.pageCommitted(tab, "http://plain.example/app")
        // the page starts to go to another site, which has not answered
        b.pageChanged(tab, "https://other.example/login", null, canGoBack = false, canGoForward = false)
        assertEquals("plain.example", b.current.displayUrl)
        assertFalse(b.current.isSecure, "no lock for a page that is not open")
        b.setUrlFocused(true)
        assertEquals("http://plain.example/app", b.current.urlText, "also when the user edits the address")
        b.setUrlFocused(false)
        // now it is open
        b.pageCommitted(tab, "https://other.example/login")
        assertEquals("other.example", b.current.displayUrl)
        assertTrue(b.current.isSecure)
        assertEquals("https://other.example/login", b.current.urlText)
        // the open page moves within its site (iOS reports no commit for a history update)
        b.pageChanged(tab, "https://other.example/in/app#x", "App", canGoBack = true, canGoForward = false)
        assertEquals("https://other.example/in/app#x", b.current.activeTab.url)
        assertEquals("App", b.current.activeTab.title)
        // another scheme or port is another site
        b.pageChanged(tab, "http://other.example/", null, canGoBack = true, canGoForward = false)
        b.pageChanged(tab, "https://other.example:8443/", null, canGoBack = true, canGoForward = false)
        assertEquals("https://other.example/in/app#x", b.current.activeTab.url)
    }

    @Test
    fun anAddressTheUserAskedForShowsWhileItLoadsAndGoesWhenNoPageCame() = runTest {
        val app = signedIn(this)
        val b = browser(app)
        val tab = b.current.activeTabId
        b.pageCommitted(tab, "$origin/app")
        val load = b.current.activeTab.load
        b.navigate("https://slow.example/")
        assertEquals("slow.example", b.current.displayUrl)
        // the load ended without a page: the web view names the open page again
        b.pageChanged(tab, "$origin/app", null, canGoBack = false, canGoForward = false)
        assertEquals("dapp.example", b.current.displayUrl)
        // that report may come before the platform asked its web view: what the user typed still loads
        assertEquals("https://slow.example/", b.current.activeTab.asked)
        assertEquals(load + 1, b.current.activeTab.load)
        b.pageCommitted(tab, "https://slow.example/")
        assertEquals("slow.example", b.current.displayUrl)
    }

    @Test
    fun aPageThatDoesNotLoadShowsItsAddressAndRetryAsksForItAgain() = runTest {
        val app = signedIn(this)
        val b = browser(app)
        val tab = b.current.activeTabId
        val page = Page()
        b.pageCommitted(tab, "$origin/app")
        send(b, page, keychain("vote", ""","author":"a","permlink":"p","weight":100"""))
        testScheduler.advanceUntilIdle()
        assertNotNull(b.current.prompt)
        // a link on the page leads to an address that does not load; iOS names the page before it again first
        b.pageChanged(tab, "$origin/app", null, canGoBack = false, canGoForward = false)
        b.pageFailed(tab, "https://gone.example/x")
        assertTrue(b.current.activeTab.hasError)
        assertEquals("gone.example", b.current.displayUrl)
        assertNull(b.current.prompt, "the page that asked shows no more")
        // the page before it, still there on iOS, does not take the address back while the failed state shows
        b.pageChanged(tab, "$origin/app", "Again", canGoBack = false, canGoForward = false)
        assertEquals("gone.example", b.current.displayUrl)
        val load = b.current.activeTab.load
        b.retry()
        assertFalse(b.current.activeTab.hasError)
        assertEquals("https://gone.example/x", b.current.activeTab.asked)
        assertEquals(load + 1, b.current.activeTab.load)
        // a page that ended with its renderer is asked for again itself
        b.pageCommitted(tab, "https://gone.example/x")
        b.pageCommitted(tab, "https://gone.example/y")
        b.pageGone(tab)
        b.retry()
        assertEquals("https://gone.example/y", b.current.activeTab.asked)
    }

    // ---- tabs kept for the session (owner request) ----

    /** Two pages in two tabs, the first one active, then Explore closes. */
    private fun browseAndClose(app: TestApp): List<String> {
        val b = browser(app, null)
        b.navigate("https://peakd.com/trending")
        b.pageChanged(b.current.activeTabId, "https://peakd.com/trending", "PeakD", canGoBack = false, canGoForward = false)
        val first = b.current.activeTabId
        b.addTab()
        b.navigate("https://playhivegrove.com")
        b.switchTab(first)
        b.close()
        return listOf("https://peakd.com/trending", "https://playhivegrove.com")
    }

    @Test
    fun exploreOpenedAgainShowsTheTabsItHadWhenItClosed() = runTest {
        val app = signedIn(this)
        val urls = browseAndClose(app)
        val again = browser(app, null)
        assertEquals(urls, again.current.tabs.map { it.url })
        assertEquals("https://peakd.com/trending", again.current.activeTab.url, "the tab that was active is active again")
        assertEquals("PeakD", again.current.activeTab.title)
        assertTrue(again.current.tabs.all { it.load > 0 }, "each page loads again when its tab is shown")
        assertNull(again.current.prompt)
        // a tab added now gets an id of its own
        again.addTab()
        assertEquals(3, again.current.tabs.map { it.id }.toSet().size)
    }

    @Test
    fun aPageOpenedInExploreJoinsTheKeptTabs() = runTest {
        val app = signedIn(this)
        val urls = browseAndClose(app)
        val opened = browser(app, "https://hive.blog/trending")
        assertEquals(urls + "https://hive.blog/trending", opened.current.tabs.map { it.url })
        assertEquals("https://hive.blog/trending", opened.current.activeTab.url)
    }

    @Test
    fun anAccountChangeOrAWipeForgetsTheTabs() = runTest {
        for (event in listOf(AppEvent.SessionChanged("someone-else"), AppEvent.SessionChanged(null), AppEvent.DataWiped)) {
            val app = signedIn(this)
            browseAndClose(app)
            app.env.emit(event)
            val again = browser(app, null)
            assertEquals(listOf<String?>(null), again.current.tabs.map { it.url }, "$event")
        }
    }

    /** A browser still open across an account change keeps nothing when it closes: its tabs were the other account's. */
    @Test
    fun aBrowserOpenAcrossAnAccountChangeKeepsNothing() = runTest {
        val app = signedIn(this)
        val b = browser(app, null)
        b.navigate("https://peakd.com/trending")
        app.env.emit(AppEvent.SessionChanged("someone-else"))
        b.close()
        assertEquals(listOf<String?>(null), browser(app, null).current.tabs.map { it.url })
    }

    @Test
    fun aLoneHomeTabIsNothingToKeep() = runTest {
        val app = signedIn(this)
        browser(app, null).close()
        val opened = browser(app, "https://hive.blog/trending")
        assertEquals(listOf<String?>("https://hive.blog/trending"), opened.current.tabs.map { it.url })
    }

    @Test
    fun onlyWebPagesLoadAndAppLinksNeedATap() = runTest {
        val app = signedIn(this)
        val b = browser(app)
        val tab = b.current.activeTabId
        b.pageCommitted(tab, "$origin/app")
        assertTrue(b.shouldLoad(tab, "https://dapp.example/x", true, false))
        assertTrue(b.shouldLoad(tab, "http://dapp.example/x", true, false))
        assertFalse(b.shouldLoad(tab, "javascript:alert(document.cookie)", true, true))
        assertFalse(b.shouldLoad(tab, "file:///data/data/app.esteem.mobile.android/shared_prefs/x.xml", true, true))
        assertFalse(b.shouldLoad(tab, "content://app.esteem.mobile.android.files/x", true, true))
        assertFalse(b.shouldLoad(tab, "intent://scan/#Intent;scheme=zxing;end", true, true))
        assertFalse(b.shouldLoad(tab, "data:text/html,<script>1</script>", true, false))
        assertTrue(b.shouldLoad(tab, "about:blank", false, false), "frames may be blank")
        // a page cannot fire a signing link by itself
        val link = "hive://sign/op/" + "x"
        assertFalse(b.shouldLoad(tab, link, true, false))
        testScheduler.advanceUntilIdle()
        assertNull(app.env.authLinks.current.prompt)
        assertFalse(b.shouldLoad(tab, "ecency://transfer?to=spike-bob&amount=1&asset=HIVE", true, true))
        testScheduler.advanceUntilIdle()
        val linkPrompt = assertIs<LinkPrompt.SignConfirm>(app.env.authLinks.current.prompt, "a tapped link goes to the link handling, which asks first")
        assertEquals("the page dapp.example", linkPrompt.requester, "the prompt names the page that fired the link")
    }

    /** The login link of the account e-mail is this app's, so a page in the browser can neither open it nor lead there: refused for a tap, nothing without one. */
    @Test
    fun aPageCannotOpenTheAppsLoginLink() = runTest {
        val app = signedIn(this)
        val b = browser(app)
        val links = app.env.authLinks
        val tab = b.current.activeTabId
        b.pageCommitted(tab, "$origin/app")
        val login = "https://ecency.com/auth/app?username=spike-bob&code=abc"
        val refused = LinkPrompt.Refused(
            AuthLinkModel.GRANT_REFUSED_TITLE,
            "Sign-in links do not work in posts, chats, web pages or Explore. If Ecency emailed you this link, open it from your phone's mail app or browser. " +
                "To add an account, use the login screen.",
        )

        assertFalse(b.shouldLoad(tab, login, true, false), "a page went there by itself")
        testScheduler.advanceUntilIdle()
        assertNull(links.current.prompt)
        assertFalse(b.shouldLoad(tab, login, true, true))
        testScheduler.advanceUntilIdle()
        assertEquals(refused, links.current.prompt)
        links.dismiss()

        // iOS
        assertFalse(b.shouldLoad(tab, login, true, true, false, null), "nobody tapped the page")
        testScheduler.advanceUntilIdle()
        assertNull(links.current.prompt)
        b.pageTapped(tab)
        assertFalse(b.shouldLoad(tab, login, true, true, false, null))
        testScheduler.advanceUntilIdle()
        assertEquals(refused, links.current.prompt)
        links.dismiss()

        // a frame opens no link of the app, whoever tapped it: there it is a page like any other
        b.pageTapped(tab)
        assertTrue(b.shouldLoad(tab, login, false, true))
        assertFalse(b.shouldLoad(tab, "ecency://transfer?to=spike-bob&amount=1&asset=HIVE", false, true))
        testScheduler.advanceUntilIdle()
        assertNull(links.current.prompt)

        // typed into the address bar it is no page either, and Go says why
        b.setUrlText(login)
        b.submitUrl()
        testScheduler.advanceUntilIdle()
        assertEquals(refused, links.current.prompt)
        assertEquals("$origin/app", b.current.activeTab.url)
        links.dismiss()

        // the website's own logins load in the tab as ever
        for (url in listOf("https://ecency.com/auth?username=spike-bob&code=abc&state=x", "https://ecency.com/auth?username=spike-bob&code=abc", "https://ecency.com/auth/hs-callback?code=abc")) {
            assertTrue(b.shouldLoad(tab, url, true, true), url)
            b.pageTapped(tab)
            assertTrue(b.shouldLoad(tab, url, true, true, false, null), url)
        }
        testScheduler.advanceUntilIdle()
        assertNull(links.current.prompt)
    }

    /** iOS: one tap in the page opens one app link. */
    @Test
    fun onIosAPageOpensAnAppLinkOnlyForATapOfTheUser() = runTest {
        val app = signedIn(this)
        val b = browser(app)
        val links = app.env.authLinks
        val tab = b.current.activeTabId
        b.pageCommitted(tab, "$origin/app")
        fun opens(assisted: Boolean = false): Boolean {
            assertFalse(b.shouldLoad(tab, "ecency://transfer?to=spike-bob&amount=1&asset=HIVE", true, true, assisted, null))
            testScheduler.advanceUntilIdle()
            return (links.current.prompt != null).also { if (it) links.decline() }
        }
        assertFalse(opens(), "nobody tapped the page")
        b.pageTapped(tab)
        assertTrue(opens())
        assertFalse(opens(), "one tap, one link")
        b.pageTapped(tab)
        app.monotonic += DappBrowserModel.TAP_MILLIS + 1
        assertFalse(opens(), "the tap is long over")
        b.pageTapped(tab + 1)
        assertFalse(opens(), "another tab was tapped")
        b.pageTapped(tab)
        b.pageCommitted(tab, "$origin/next")
        assertFalse(opens(), "the page that was tapped is gone")
        assertTrue(b.shouldLoad(tab, "https://dapp.example/x", true, true, false, null), "web pages load as ever")
    }

    /** iOS with VoiceOver or Switch Control: an app link opens without a touch, the next one after a pause. */
    @Test
    fun onIosAnAssistedLinkNeedsNoTapButHasItsPause() = runTest {
        val app = signedIn(this)
        val b = browser(app)
        val links = app.env.authLinks
        val tab = b.current.activeTabId
        fun opens(): Boolean {
            b.shouldLoad(tab, "ecency://transfer?to=spike-bob&amount=1&asset=HIVE", true, true, true, null)
            testScheduler.advanceUntilIdle()
            return (links.current.prompt != null).also { if (it) links.decline() }
        }
        assertTrue(opens())
        assertFalse(opens())
        app.monotonic += DappBrowserModel.TAP_MILLIS + 1
        assertFalse(b.shouldLoad(tab + 1, "ecency://transfer?to=spike-bob&amount=1&asset=HIVE", true, true, true, null))
        assertTrue(opens(), "what a page behind tries counts for nothing")
        b.pageTapped(tab)
        assertTrue(opens(), "a tap opens its link at once")
        // pressed again too soon: the app asks, so nobody has to know about the pause
        app.monotonic += 3_000
        assertFalse(opens())
        b.openLink(assertNotNull(b.current.link).id)
        testScheduler.advanceUntilIdle()
        assertIs<LinkPrompt.SignConfirm>(links.current.prompt)
    }

    /** iOS: a link pressed with a keyboard, by voice or in its menu shows no tap to the app, so the user is asked whether to open it. */
    @Test
    fun onIosALinkPressedWithoutATapIsOfferedToTheUser() = runTest {
        val app = signedIn(this)
        val b = browser(app)
        val links = app.env.authLinks
        val tab = b.current.activeTabId
        b.pageCommitted(tab, "$origin/app")
        fun press(url: String = "ecency://transfer?to=spike-bob&amount=1&asset=HIVE", tab: Int = b.current.activeTabId) {
            assertFalse(b.shouldLoad(tab, url, true, true, false, "dapp.example"))
            testScheduler.advanceUntilIdle()
        }
        press("ecency://settings")
        assertNull(b.current.link, "no link the app knows")
        press(tab = tab + 1)
        assertNull(b.current.link, "a page behind")
        press()
        assertNull(links.current.prompt, "nothing is asked before the user said so")
        val offered = assertNotNull(b.current.link)
        assertEquals("The page dapp.example wants to open a link in Ecency. You will see what it asks for, and nothing happens before you agree.", offered.message)
        b.openLink(offered.id)
        testScheduler.advanceUntilIdle()
        assertNull(b.current.link)
        assertEquals("the page dapp.example", assertIs<LinkPrompt.SignConfirm>(links.current.prompt).requester)
        links.decline()

        // the user's own Open lets the page offer the next one; a closed offer is the last until a page opens
        press()
        val second = assertNotNull(b.current.link)
        b.openLink(offered.id)
        assertEquals(second, b.current.link, "the answer to an earlier one")
        b.closeLink(second.id)
        assertNull(b.current.link)
        press()
        assertNull(b.current.link, "once per page")
        b.pageTapped(tab)
        press()
        assertIs<LinkPrompt.SignConfirm>(links.current.prompt, "a tap opens its link as ever")
        links.decline()
        b.pageCommitted(tab, "$origin/next")
        press()
        assertNotNull(b.current.link)
    }

    @Test
    fun onIosAnOfferedLinkIsAQuestionLikeAnyOther() = runTest {
        val app = signedIn(this)
        val b = browser(app)
        val tab = b.current.activeTabId
        val page = Page()
        fun press() {
            assertFalse(b.shouldLoad(tab, "ecency://transfer?to=spike-bob&amount=1&asset=HIVE", true, true, false, null))
            testScheduler.advanceUntilIdle()
        }
        val vote = keychain("vote", ""","author":"a","permlink":"p","weight":100""")
        b.pageCommitted(tab, "$origin/app")
        // the page's request is open: its link waits for another press
        send(b, page, vote)
        testScheduler.advanceUntilIdle()
        press()
        assertNull(b.current.link)
        b.reject(assertNotNull(b.current.prompt).id)
        press()
        val offered = assertNotNull(b.current.link)
        send(b, page, vote)
        testScheduler.advanceUntilIdle()
        assertEquals(DappBrowserModel.BUSY, page.error())
        assertNull(b.current.prompt)
        // the page may move on while the user reads: the question stays, and the next page's waits for its answer
        b.pageCommitted(tab, "https://other.example/")
        press()
        assertEquals(offered, b.current.link)
        b.closeLink(offered.id)
        assertNull(b.current.link)
    }

    @Test
    fun aPagesLinkNeverAnswersItsCallbackBeforeTheUserWasAsked() = runTest {
        // a page is content: naming an account in a login link must not tell it whether that account is here
        val app = signedIn(this)
        val b = browser(app, "https://dapp.example/")
        val tab = b.current.activeTabId
        b.pageCommitted(tab, "https://dapp.example/")
        assertFalse(b.shouldLoad(tab, "ecency://login?username=spike-nobody&callback=dappapp://cb", true, true))
        testScheduler.advanceUntilIdle()
        assertNull(app.env.authLinks.current.callback, "not_logged_in stays on the device")
        // a signing link still asks and names the page; a decline tells the page nothing either
        assertFalse(b.shouldLoad(tab, "ecency://transfer?to=spike-bob&amount=1&asset=HIVE&callback=dappapp://cb", true, true))
        testScheduler.advanceUntilIdle()
        assertIs<LinkPrompt.SignConfirm>(app.env.authLinks.current.prompt)
        app.env.authLinks.decline()
        testScheduler.advanceUntilIdle()
        assertNull(app.env.authLinks.current.callback, "a page's request never hears a decline")
    }

    @Test
    fun aLinkNamesTheCommittedPageNotOneThatOnlyStarted() = runTest {
        // evil.example starts a navigation to a page that never answers, then fires a signing link
        val app = signedIn(this)
        val b = browser(app, "https://evil.example/")
        val tab = b.current.activeTabId
        b.pageCommitted(tab, "https://evil.example/")
        b.pageChanged(tab, "https://ecency.com:8443/", null, false, false)
        assertEquals("https://evil.example/", b.current.activeTab.url)
        assertFalse(b.shouldLoad(tab, "ecency://transfer?to=spike-bob&amount=1&asset=HIVE", true, true))
        testScheduler.advanceUntilIdle()
        assertEquals("the page evil.example", assertIs<LinkPrompt.SignConfirm>(app.env.authLinks.current.prompt).requester)
        app.env.authLinks.decline()
        // the web view's own report of the source frame wins over the tab's state
        b.pageTapped(tab)
        assertFalse(b.shouldLoad(tab, "ecency://transfer?to=spike-bob&amount=1&asset=HIVE", true, true, false, "widget.example"))
        testScheduler.advanceUntilIdle()
        assertEquals("the page widget.example", assertIs<LinkPrompt.SignConfirm>(app.env.authLinks.current.prompt).requester)
    }

    // ---- one question at a time, answered by its id ----

    @Test
    fun aConfirmCountsOnlyForTheRequestItWasGivenTo() = runTest {
        val app = signedIn(this)
        val b = browser(app)
        val page = Page()
        b.pageCommitted(b.current.activeTabId, "$origin/app")
        send(b, page, keychain("vote", ""","author":"a","permlink":"p","weight":100"""))
        testScheduler.advanceUntilIdle()
        val first = b.current.prompt!!.id
        app.lookAt(first)
        // the page gives way to another site's, which asks for something else
        b.pageCommitted(b.current.activeTabId, "https://other.example/")
        send(b, page, keychain("vote", ""","author":"b","permlink":"q","weight":100""", id = 2), frame = "https://other.example")
        testScheduler.advanceUntilIdle()
        val second = b.current.prompt!!.id
        // the screen may be a frame behind
        app.lookAt(first)
        b.confirm(first)
        b.reject(first)
        testScheduler.advanceUntilIdle()
        assertEquals(second, b.current.prompt?.id, "the request that is open waits for its own answer")
        // it needs its own moment in view too
        b.confirm(second)
        testScheduler.advanceUntilIdle()
        assertEquals(second, b.current.prompt?.id)
        assertTrue(app.broadcasts().isEmpty())
        assertTrue(page.answers.isEmpty())
        app.lookAt(second)
        // also once its own yes would count
        b.confirm(first)
        testScheduler.advanceUntilIdle()
        assertEquals(second, b.current.prompt?.id)
        assertTrue(app.broadcasts().isEmpty())
        b.confirm(second)
        testScheduler.advanceUntilIdle()
        assertEquals(1, app.broadcasts().size)
    }

    @Test
    fun aPageAndItsLinksAskOneQuestionAtATime() = runTest {
        val app = signedIn(this)
        val links = app.env.authLinks
        val b = browser(app)
        val tab = b.current.activeTabId
        val page = Page()
        val link = "ecency://transfer?to=spike-bob&amount=1&asset=HIVE"
        b.pageCommitted(tab, "$origin/app")
        send(b, page, keychain("vote", ""","author":"a","permlink":"p","weight":100"""))
        testScheduler.advanceUntilIdle()
        val open = b.current.prompt!!
        app.lookAt(open.id)
        assertFalse(b.shouldLoad(tab, link, true, true))
        testScheduler.advanceUntilIdle()
        assertNull(links.current.prompt, "the page's request is still open")
        assertEquals(open, b.current.prompt)
        b.reject(open.id)

        assertFalse(b.shouldLoad(tab, link, true, true))
        testScheduler.advanceUntilIdle()
        assertIs<LinkPrompt.SignConfirm>(links.current.prompt)
        app.lookAt(links.current.promptId)
        send(b, page, keychain("vote", ""","author":"a","permlink":"p","weight":100""", id = 2))
        testScheduler.advanceUntilIdle()
        assertEquals(DappBrowserModel.BUSY, page.error())
        assertNull(b.current.prompt)
    }

    // ---- who may talk to the bridge ----

    @Test
    fun messagesCountOnlyFromTheActiveTabsHttpsMainFrameOrigin() = runTest {
        val app = signedIn(this)
        val b = browser(app)
        val page = Page()
        val vote = keychain("vote", ""","author":"a","permlink":"p","weight":10000""")
        send(b, page, vote, frame = "https://evil.example")
        send(b, page, vote, main = false)
        send(b, page, vote, frame = "http://dapp.example")
        b.bridgeMessage(b.current.activeTabId, origin, true, vote.replace("\"weight\"", "\"x\"").take(10), page.reply)
        testScheduler.advanceUntilIdle()
        assertTrue(page.answers.isEmpty(), "another origin, a frame, http and garbage are ignored")
        assertNull(b.current.prompt)

        val signer = browser(app, "https://hivesigner.com/login")
        signer.bridgeMessage(signer.current.activeTabId, "https://hivesigner.com", true, vote, page.reply)
        testScheduler.advanceUntilIdle()
        assertTrue(page.answers.isEmpty(), "never on HiveSigner's pages")
        assertNull(signer.current.prompt)
    }

    @Test
    fun theHandshakeIsAnsweredAndSignedOutRequestsAreRefused() = runTest {
        val app = signedIn(this, account = null)
        val b = browser(app)
        val page = Page()
        send(b, page, """{"name":"swHandshake_hive","request_id":1,"data":{}}""")
        assertEquals("handshake", page.last["kind"]!!.jsonPrimitive.content)
        send(b, page, keychain("vote", ""","author":"a","permlink":"p","weight":10000"""))
        testScheduler.advanceUntilIdle()
        assertEquals(DappBrowserModel.NO_ACCOUNT, page.error())
        assertEquals(1L, page.last["id"]!!.jsonPrimitive.content.toLong())
    }

    @Test
    fun anotherAccountsRequestAndUnsupportedTypesAreRefused() = runTest {
        val app = signedIn(this)
        val b = browser(app)
        val page = Page()
        send(b, page, keychain("vote", ""","username":"spike-bob","author":"a","permlink":"p","weight":10000"""))
        assertEquals(DappBrowserModel.mismatch("spike-bob", alice), page.error())
        send(b, page, keychain("addAccountAuthority", ""","username":"$alice","authorizedUsername":"evil","role":"Active","weight":1"""))
        assertEquals("Operation \"addAccountAuthority\" is not yet supported in Ecency browser.", page.error())
        send(b, page, keychain("signTx", ""","username":"$alice","tx":{}"""))
        assertTrue(page.error()!!.contains("not yet supported"))
        testScheduler.advanceUntilIdle()
        assertNull(b.current.prompt)
        assertTrue(app.broadcasts().isEmpty())
    }

    // ---- confirmation and signing ----

    @Test
    fun aVoteIsSignedOnlyAfterConfirmAndTheOriginComesFromTheWebView() = runTest {
        val app = signedIn(this)
        val b = browser(app)
        val page = Page()
        send(b, page, keychain("vote", ""","username":"$alice","author":"spike-author","permlink":"p","weight":5000""", domain = "https://ecency.com/trust-me"))
        testScheduler.advanceUntilIdle()
        val prompt = assertNotNull(b.current.prompt)
        assertEquals("Vote", prompt.title)
        assertEquals("dapp.example", prompt.host, "the frame's origin, never the domain the page sent")
        assertEquals("POSTING", prompt.authority)
        assertEquals(alice, prompt.username)
        assertEquals("5000", prompt.operations.single().fields.first { it.name == "weight" }.value)
        assertTrue(page.answers.isEmpty())
        assertTrue(app.broadcasts().isEmpty(), "nothing before confirm")

        app.approve(b)
        testScheduler.advanceUntilIdle()
        assertEquals(1, app.broadcasts().size)
        assertEquals(true, page.lastResponse["success"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(1L, page.lastResponse["request_id"]!!.jsonPrimitive.content.toLong())
        assertNotNull(page.lastResponse["result"]!!.jsonObject["id"])
    }

    @Test
    fun rejectingAnswersAndSignsNothing() = runTest {
        val app = signedIn(this)
        val b = browser(app)
        val page = Page()
        send(b, page, keychain("transfer", ""","to":"spike-bob","amount":"1","currency":"HIVE","memo":"""""))
        testScheduler.advanceUntilIdle()
        assertEquals("ACTIVE", b.current.prompt!!.authority)
        assertEquals("1.000 HIVE", b.current.prompt!!.operations.single().fields.first { it.name == "amount" }.value, "shown as it will be signed")
        val asked = b.current.prompt!!.id
        b.reject(asked)
        assertEquals(DappBrowserModel.REJECTED, page.error())
        b.confirm(asked)
        testScheduler.advanceUntilIdle()
        assertTrue(app.broadcasts().isEmpty())
    }

    @Test
    fun oneRequestAtATime() = runTest {
        val app = signedIn(this)
        val b = browser(app)
        val page = Page()
        send(b, page, keychain("vote", ""","author":"a","permlink":"p","weight":100""", id = 1))
        testScheduler.advanceUntilIdle()
        send(b, page, keychain("vote", ""","author":"a","permlink":"p2","weight":100""", id = 2))
        testScheduler.advanceUntilIdle()
        assertEquals(DappBrowserModel.BUSY, page.error())
        assertEquals(2L, page.lastResponse["request_id"]!!.jsonPrimitive.content.toLong())
        assertEquals("p", b.current.prompt!!.operations.single().fields.first { it.name == "permlink" }.value)
    }

    /** JSON of a page that nests deeper than any real request gets the answer that text which is no JSON gets. */
    @Test
    fun aRequestPastTheReadersLimitIsNotRead() = runTest {
        val app = signedIn(this)
        val b = browser(app)
        val page = Page()
        fun nested(levels: Int) = "{\"x\":".repeat(levels - 1) + "{}" + "}".repeat(levels - 1)
        fun handshake(levels: Int) = """{"name":"swHandshake_hive","x":${nested(levels - 1)}}"""
        send(b, page, handshake(SafeJson.MAX_DEPTH + 1))
        assertTrue(page.answers.isEmpty(), "ignored")
        send(b, page, handshake(SafeJson.MAX_DEPTH))
        assertEquals("handshake", page.last["kind"]!!.jsonPrimitive.content)
        for ((i, field) in listOf("json_metadata", "comment_options").withIndex()) {
            for (text in listOf("no JSON", nested(SafeJson.MAX_DEPTH + 1))) {
                send(b, page, keychain("post", ""","permlink":"p","title":"t","body":"b","parent_perm":"hive","$field":${JsonPrimitive(text)}""", id = i + 1))
                testScheduler.advanceUntilIdle()
                assertNull(b.current.prompt, field)
                assertEquals("Invalid $field.", page.error())
            }
        }
        send(b, page, keychain("post", ""","permlink":"p","title":"t","body":"b","parent_perm":"hive","json_metadata":${JsonPrimitive(nested(SafeJson.MAX_DEPTH))}""", id = 9))
        testScheduler.advanceUntilIdle()
        assertNotNull(b.current.prompt, "at the limit it is asked about as before")
    }

    /** What such a message says cannot be told, so it is never signed, also not as the plain text it could be. */
    @Test
    fun aMessagePastTheReadersLimitIsNotSigned() = runTest {
        val app = signedIn(this)
        val b = browser(app)
        val page = Page()
        fun message(levels: Int) = """{"signed_message":{"type":"login","app":"other.app"},"x":${"[".repeat(levels - 1)}${"]".repeat(levels - 1)}}"""
        for ((i, text) in listOf(message(SafeJson.MAX_DEPTH + 1), JsonPrimitive(message(SafeJson.MAX_DEPTH + 1)).toString()).withIndex()) {
            send(b, page, keychain("signBuffer", ""","message":${JsonPrimitive(text)},"method":"Posting"""", id = i + 1))
            testScheduler.advanceUntilIdle()
            assertNull(b.current.prompt)
            assertEquals(DappBrowserModel.RESERVED_MESSAGE, page.error())
        }
        send(b, page, keychain("signBuffer", ""","message":${JsonPrimitive(message(SafeJson.MAX_DEPTH))},"method":"Posting"""", id = 3))
        testScheduler.advanceUntilIdle()
        assertNotNull(b.current.prompt, "at the limit it is asked about as before")
    }

    /** Review of #3706: a page whose renderer ended loses its waiting request; nothing can be confirmed for it. */
    @Test
    fun aPageWhoseRendererEndedLosesItsPrompt() = runTest {
        val app = signedIn(this)
        val b = browser(app)
        val page = Page()
        send(b, page, keychain("vote", ""","author":"a","permlink":"p","weight":100"""))
        testScheduler.advanceUntilIdle()
        val asked = assertNotNull(b.current.prompt)
        b.pageGone(b.current.activeTabId)
        assertNull(b.current.prompt)
        assertTrue(b.current.activeTab.hasError)
        b.confirm(asked.id)
        testScheduler.advanceUntilIdle()
        assertTrue(page.answers.isEmpty())
        assertTrue(app.broadcasts().isEmpty())
    }

    /** Review of #3706: a request still being prepared when its page ended never shows a prompt. */
    @Test
    fun aRequestPreparedForAPageThatEndedShowsNoPrompt() = runTest {
        val app = signedIn(this)
        val b = browser(app)
        val page = Page()
        send(b, page, keychain("vote", ""","author":"a","permlink":"p","weight":100"""))
        // the account is still being read when the page's renderer ends
        b.pageGone(b.current.activeTabId)
        testScheduler.advanceUntilIdle()
        assertNull(b.current.prompt)
        assertTrue(app.broadcasts().isEmpty())
    }

    /** Review of #3706: Retry loads the page again, so a request the ended page made is still not shown. */
    @Test
    fun aRequestOfAnEndedPageShowsNoPromptAfterRetry() = runTest {
        val app = signedIn(this)
        val b = browser(app)
        val page = Page()
        send(b, page, keychain("vote", ""","author":"a","permlink":"p","weight":100"""))
        b.pageGone(b.current.activeTabId)
        b.retry()
        testScheduler.advanceUntilIdle()
        assertNull(b.current.prompt)
        assertTrue(app.broadcasts().isEmpty())
        // a message to sign, the same
        send(b, page, keychain("signBuffer", ""","message":"hello","method":"Posting"""", id = 2))
        b.pageGone(b.current.activeTabId)
        b.retry()
        testScheduler.advanceUntilIdle()
        assertNull(b.current.prompt)
        // a request from the page loaded again is asked
        send(b, page, keychain("vote", ""","author":"a","permlink":"p","weight":100""", id = 3))
        testScheduler.advanceUntilIdle()
        assertNotNull(b.current.prompt)
    }

    @Test
    fun aPageThatMovedOnHearsNothingAndItsPromptGoes() = runTest {
        val app = signedIn(this)
        val b = browser(app)
        val page = Page()
        send(b, page, keychain("vote", ""","author":"a","permlink":"p","weight":100"""))
        testScheduler.advanceUntilIdle()
        val asked = assertNotNull(b.current.prompt)
        b.pageChanged(b.current.activeTabId, "https://other.example/", null, true, false)
        assertEquals(asked.id, b.current.prompt?.id, "the page is still open: it cannot take its question back by starting to leave")
        b.pageCommitted(b.current.activeTabId, "https://other.example/")
        assertNull(b.current.prompt)
        b.confirm(asked.id)
        testScheduler.advanceUntilIdle()
        assertTrue(page.answers.isEmpty())
        assertTrue(app.broadcasts().isEmpty())
        // the same origin on another path keeps it
        val b2 = browser(app)
        send(b2, page, keychain("vote", ""","author":"a","permlink":"p","weight":100"""))
        testScheduler.advanceUntilIdle()
        b2.pageCommitted(b2.current.activeTabId, "$origin/other")
        assertNotNull(b2.current.prompt)
    }

    @Test
    fun ownerAndKeyChangesAreRefusedBeforeAnyPrompt() = runTest {
        val app = signedIn(this)
        val b = browser(app)
        val page = Page()
        val ops = listOf(
            """[["change_recovery_account",{"account_to_recover":"$alice","new_recovery_account":"evil","extensions":[]}]]""",
            """[["account_update",{"account":"$alice","posting":{"weight_threshold":1,"account_auths":[["evil",1]],"key_auths":[]},"memo_key":"STM1","json_metadata":""}]]""",
            """[["account_update2",{"account":"$alice","memo_key":"STM1","json_metadata":"","posting_json_metadata":"","extensions":[]}]]""",
            """[["decline_voting_rights",{"account":"$alice","decline":true}]]""",
        )
        ops.forEachIndexed { i, json ->
            send(b, page, keychain("broadcast", ""","method":"Active","operations":$json""", id = i + 1))
            testScheduler.advanceUntilIdle()
            assertNull(b.current.prompt, json)
            assertTrue(page.error() == BridgeGuards.OWNER_REFUSED || page.error() == BridgeGuards.KEYS_REFUSED || page.error() == BridgeGuards.NOT_SUPPORTED, "$json: ${page.error()}")
        }
        assertTrue(app.broadcasts().isEmpty())
    }

    @Test
    fun witnessKeyAndPropertyChangesAreRefusedBeforeAnyPrompt() = runTest {
        val app = signedIn(this)
        val b = browser(app)
        val page = Page()
        val ops = listOf(
            """[["witness_update",{"owner":"$alice","url":"https://x","block_signing_key":"STM1","props":{"account_creation_fee":"3.000 HIVE","maximum_block_size":65536,"hbd_interest_rate":0},"fee":"0.000 HIVE"}]]""",
            """[["witness_set_properties",{"owner":"$alice","props":[["key","00"]],"extensions":[]}]]""",
        )
        ops.forEachIndexed { i, json ->
            send(b, page, keychain("broadcast", ""","method":"Active","operations":$json""", id = i + 1))
            testScheduler.advanceUntilIdle()
            assertNull(b.current.prompt, json)
            assertEquals(BridgeGuards.KEYS_REFUSED, page.error(), json)
            assertEquals(BridgeGuards.KEYS_REFUSED, BridgeGuards.refusal(Json.parseToJsonElement(json).jsonArray, signsHere = false), json)
        }
        assertTrue(app.broadcasts().isEmpty())
    }

    @Test
    fun ownerAndKeyChangesAreRefusedForAccountsThatSignElsewhereToo() = runTest {
        // a HiveSigner account would sign anything on HiveSigner's page: the bridge's own refusal is the only guard
        val app = signedIn(this, VaultAccount(alice, AuthType.HIVE_SIGNER, accessToken = "access-$alice"))
        val b = browser(app)
        val page = Page()
        send(b, page, keychain("broadcast", ""","operations":[["change_recovery_account",{"account_to_recover":"$alice","new_recovery_account":"evil","extensions":[]}]]""", id = 1))
        testScheduler.advanceUntilIdle()
        assertEquals(BridgeGuards.OWNER_REFUSED, page.error())
        send(b, page, keychain("broadcast", ""","operations":[["account_update",{"account":"$alice","posting":{"weight_threshold":1,"account_auths":[["evil",1]],"key_auths":[]},"memo_key":"STM1","json_metadata":""}]]""", id = 2))
        testScheduler.advanceUntilIdle()
        assertEquals(BridgeGuards.KEYS_REFUSED, page.error())
        send(b, page, keychain("broadcast", ""","operations":[["account_update2",{"account":"$alice","posting":{"weight_threshold":1,"account_auths":[["evil",1]],"key_auths":[]},"json_metadata":"","posting_json_metadata":"","extensions":[]}]]""", id = 3))
        testScheduler.advanceUntilIdle()
        assertEquals(BridgeGuards.KEYS_REFUSED, page.error())
        assertNull(b.current.prompt)
    }

    @Test
    fun peakVaultCannotDisguiseAnOperationByNumberOrSpelling() = runTest {
        // a HiveSigner account signs on HiveSigner's page, so nothing else would stop it: hived reads [10, {...}] as
        // account_update; the sheet would have said "Vote", POSTING
        val app = signedIn(this, VaultAccount(alice, AuthType.HIVE_SIGNER, accessToken = "access-$alice"))
        val b = browser(app)
        val page = Page()
        val active = """{"weight_threshold":1,"account_auths":[["evil",1]],"key_auths":[]}"""
        send(b, page, peakVault("""[[10,{"account":"$alice","active":$active,"memo_key":"STM1","json_metadata":""}]]""", keyRole = "active", resId = 1))
        testScheduler.advanceUntilIdle()
        assertEquals("No valid operations found.", page.error())
        send(b, page, peakVault("""[["account_update_operation",{"account":"$alice","active":$active,"memo_key":"STM1","json_metadata":""}]]""", keyRole = "active", resId = 2))
        testScheduler.advanceUntilIdle()
        assertEquals(BridgeGuards.NOT_SUPPORTED, page.error())
        // the same through the Keychain broadcast
        send(b, page, keychain("broadcast", ""","operations":[["vote_operation",{"voter":"$alice","author":"a","permlink":"p","weight":1}]]""", id = 3))
        testScheduler.advanceUntilIdle()
        assertEquals(BridgeGuards.NOT_SUPPORTED, page.error())
        assertNull(b.current.prompt)
        assertTrue(app.broadcasts().isEmpty())
    }

    @Test
    fun theGuardsTakeOnlyNamedKnownOperations() {
        fun ops(json: String) = Json.parseToJsonElement(json) as kotlinx.serialization.json.JsonArray
        assertEquals("No valid operations found.", BridgeGuards.refusal(ops("""[[10,{"account":"a"}]]"""), signsHere = false))
        assertEquals("No valid operations found.", BridgeGuards.refusal(ops("""[["vote"]]"""), signsHere = false))
        // #3633 review: a raw broadcast cannot send a `#` memo as plain text either
        assertEquals(BridgeGuards.HASH_MEMO_REFUSED, BridgeGuards.refusal(ops("""[["transfer",{"from":"a","to":"b","amount":"1.000 HIVE","memo":"#secret"}]]"""), signsHere = false))
        assertEquals(null, BridgeGuards.refusal(ops("""[["transfer",{"from":"a","to":"b","amount":"1.000 HIVE","memo":"public"}]]"""), signsHere = false))
        assertEquals(BridgeGuards.NOT_SUPPORTED, BridgeGuards.refusal(ops("""[["account_update_operation",{}]]"""), signsHere = false))
        assertNull(BridgeGuards.refusal(ops("""[["vote",{"voter":"a","author":"b","permlink":"p","weight":1}]]"""), signsHere = false))
    }

    @Test
    fun aHashTextTooLongForAnyMemoIsRefusedLikeAPlainOne() = runTest {
        val app = signedIn(this)
        val b = browser(app)
        val page = Page()
        val long = com.ecency.core.hive.Memo.encode(PrivateKey.fromSeed("a"), PrivateKey.fromSeed("b").publicKey(), "#" + "x".repeat(3_000), 1)
        send(b, page, keychain("transfer", ""","username":"$alice","to":"spike-bob","amount":"1.000","currency":"HIVE","memo":"$long""""))
        testScheduler.advanceUntilIdle()
        assertNull(b.current.prompt, "asks nothing")
        assertEquals(BridgeGuards.HASH_MEMO_REFUSED, page.error())
        send(b, page, keychain("broadcast", ""","operations":[["transfer",{"from":"$alice","to":"spike-bob","amount":"1.000 HIVE","memo":"$long"}]]""", id = 2))
        testScheduler.advanceUntilIdle()
        assertNull(b.current.prompt, "asks nothing")
        assertEquals(listOf(2, 2), listOf(page.answers.size, page.answers.count { it["response"].toString().contains(BridgeGuards.HASH_MEMO_REFUSED) }))
    }

    @Test
    fun operationsTheSdkMapLeavesOutNeedTheActiveKey() = runTest {
        val app = signedIn(this, VaultAccount(alice, AuthType.HIVE_SIGNER, accessToken = "access-$alice"))
        val b = browser(app)
        val page = Page()
        send(b, page, keychain("broadcast", ""","operations":[["feed_publish",{"publisher":"$alice","exchange_rate":{"base":"0.300 HBD","quote":"1.000 HIVE"}}]]"""))
        testScheduler.advanceUntilIdle()
        assertEquals("ACTIVE", b.current.prompt!!.authority, "never shown as posting")
        b.reject()
        // links and the SDK rule agree on the owner operation the map leaves out
        val decline = Json.parseToJsonElement("""["decline_voting_rights",{"account":"a","decline":true}]""") as kotlinx.serialization.json.JsonArray
        assertEquals(com.ecency.core.hive.KeyRole.OWNER, com.ecency.core.auth.OperationAuthority.of(decline))
        assertEquals(com.ecency.core.hive.KeyRole.OWNER, com.ecency.core.auth.OperationAuthority.forHiveUri(decline))
        listOf("limit_order_create2", "witness_update", "feed_publish", "escrow_transfer", "escrow_release").forEach {
            assertEquals(com.ecency.core.hive.KeyRole.ACTIVE, com.ecency.core.auth.OperationAuthority.of(Json.parseToJsonElement("""["$it",{}]""") as kotlinx.serialization.json.JsonArray), it)
        }
    }

    @Test
    fun aBroadcastIsSignedWithTheAuthorityItsOperationsNeed() = runTest {
        val app = signedIn(this)
        val b = browser(app)
        val page = Page()
        // the page says posting, the transfer needs active: the confirmation and the signature say active
        send(b, page, keychain("broadcast", ""","method":"Posting","operations":[["transfer",{"from":"$alice","to":"spike-bob","amount":"1.000 HIVE","memo":""}]]"""))
        testScheduler.advanceUntilIdle()
        assertEquals("ACTIVE", b.current.prompt!!.authority)
        assertEquals("Transfer", b.current.prompt!!.operations.single().title)
        app.approve(b)
        testScheduler.advanceUntilIdle()
        assertEquals(1, app.broadcasts().size)
        assertTrue(page.lastResponse["success"]!!.jsonPrimitive.content.toBoolean())
    }

    @Test
    fun severalOperationsAreCountedAndNumbered() = runTest {
        val app = signedIn(this)
        val b = browser(app)
        val vote = """["vote",{"voter":"$alice","author":"a","permlink":"p","weight":100}]"""
        val said = LinkField("Message from dapp.example", "\u201CVote\u201D")
        send(b, Page(), peakVault("[$vote,$vote]", resId = 1))
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(LinkField("Operations", "2"), said), b.current.prompt!!.details, "how many comes first")
        assertEquals(listOf("1 of 2: Vote", "2 of 2: Vote"), b.current.prompt!!.operations.map { it.title })
        b.reject()
        send(b, Page(), peakVault("[$vote]", resId = 2))
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(said), b.current.prompt!!.details, "one needs no number")
        assertEquals("Vote", b.current.prompt!!.operations.single().title)
    }

    @Test
    fun everyConfirmationIsItsOwnAction() = runTest {
        val app = signedIn(this)
        val ids = mutableListOf<String>()
        var n = 0
        app.env.idempotencyKey = { "action-${n++}".also { ids += it } }
        val b = browser(app)
        val page = Page()
        repeat(2) { i ->
            send(b, page, keychain("transfer", ""","to":"spike-bob","amount":"1","currency":"HIVE","memo":""""", id = i + 1))
            testScheduler.advanceUntilIdle()
            app.approve(b)
            testScheduler.advanceUntilIdle()
        }
        assertEquals(listOf("action-0", "action-1"), ids, "one id per confirmation")
        assertEquals(2, app.broadcasts().size, "the same transfer twice is two transfers")
    }

    @Test
    fun aPagesPaymentEqualToOneNotConfirmedYetAsksAgain() = runTest {
        val answer = kotlinx.coroutines.CompletableDeferred<Unit>()
        val app = signedIn(this, before = { if (it.method == "condenser_api.broadcast_transaction") answer.await(); null })
        app.clocksOnTestTime()
        val transfer = com.ecency.core.api.broadcast.WalletOps.transfer(alice, "spike-bob", "1.000 HIVE", "")
        app.env.walletSends.send(alice, com.ecency.core.api.broadcast.WalletOps.ops(listOf(transfer)), KeyRole.ACTIVE, "form")
        testScheduler.runCurrent()
        val b = browser(app)
        val page = Page()
        send(b, page, keychain("transfer", ""","to":"spike-bob","amount":"1","currency":"HIVE","memo":"""""))
        testScheduler.runCurrent()
        app.approve(b)
        testScheduler.runCurrent()
        assertIs<SigningPrompt.SendAgain>(app.env.signing.current.prompt)
        app.env.signing.cancel()
        testScheduler.runCurrent()
        assertEquals("User rejected the request.", page.error())
        answer.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertEquals(1, app.broadcasts().size)
    }

    /** The account leaves the phone while its payment may still go in: the page hears that, once, and its next request is asked about. */
    @Test
    fun aLogoutEndsTheWaitForAPagesPayment() = runTest {
        for (checking in listOf(false, true)) {
            var answers = false
            val app = signedIn(this, before = {
                if (it.method != "condenser_api.broadcast_transaction" || answers) null
                else if (checking) throw IllegalStateException("connection reset by peer") else kotlinx.coroutines.awaitCancellation()
            })
            KeyVault(app.store).save(VaultAccount("spike-bob", AuthType.POSTING_KEY, postingKey = AppTestKeys.wif("spike-bob", KeyRole.POSTING)))
            app.env.session.start()
            testScheduler.advanceUntilIdle()
            app.clocksOnTestTime()
            app.txStatus = { "unknown" }
            val b = browser(app)
            val page = Page()
            send(b, page, keychain("transfer", ""","to":"spike-bob","amount":"1","currency":"HIVE","memo":"""""))
            testScheduler.runCurrent()
            app.approve(b)
            testScheduler.advanceTimeBy(1_000)
            testScheduler.runCurrent()
            val phase = app.env.walletSends.current.sends.values.single().phase
            assertTrue(if (checking) phase is SendPhase.Checking else phase is SendPhase.Sending, "$phase")

            app.env.session.logout(alice)
            testScheduler.advanceTimeBy(1_000)
            testScheduler.runCurrent()
            assertFalse(b.current.working, "checking $checking")
            assertEquals(1, page.answers.size, "checking $checking")
            assertEquals("This may already have gone through. Please check your wallet or history before trying again.", page.error(), "checking $checking")

            answers = true
            send(b, page, keychain("vote", ""","author":"spike-carol","permlink":"p","weight":10000""", id = 2))
            testScheduler.runCurrent()
            app.approve(b)
            testScheduler.advanceTimeBy(20 * 60_000)
            testScheduler.runCurrent()
            assertEquals(listOf(1L, 2L), page.answers.map { it["response"]!!.jsonObject["request_id"]!!.jsonPrimitive.content.toLong() }, "each request hears one answer")
            assertEquals("true", page.lastResponse["success"]!!.jsonPrimitive.content, "checking $checking")
        }
    }

    /** #3635 review: a key account signs the binary form, so the sheet shows that form, never a field it drops. */
    @Test
    fun aKeyAccountSeesExactlyWhatItSigns() = runTest {
        val app = signedIn(this)
        val b = browser(app)
        val page = Page()
        // end_date belongs in the extensions; at the top level the chain form has no place for it
        send(b, page, keychain("broadcast", ""","operations":[["update_proposal",{"proposal_id":7,"creator":"$alice","daily_pay":"10.000 HBD","subject":"Better","permlink":"my-proposal","end_date":"2027-12-01T00:00:00","extensions":[]}]]"""))
        testScheduler.advanceUntilIdle()
        val fields = b.current.prompt!!.operations.single().fields.map { it.name }
        assertFalse("end_date" in fields, "shown: $fields")
        assertTrue("daily_pay" in fields)
        app.approve(b)
        testScheduler.advanceUntilIdle()
        assertEquals(1, app.broadcasts().size)
        assertFalse("end_date" in app.broadcasts().single().params.toString())
    }

    @Test
    fun aKeyAccountIsRefusedWhatItCannotSerialize() = runTest {
        val app = signedIn(this)
        val b = browser(app)
        val page = Page()
        // (limit_order_create2 has a serializer since #3635; an escrow transfer has none)
        send(b, page, keychain("broadcast", ""","operations":[["escrow_transfer",{"from":"$alice","to":"spike-bob","agent":"spike-agent","escrow_id":1,"hbd_amount":"0.000 HBD","hive_amount":"1.000 HIVE","fee":"0.001 HIVE","ratification_deadline":"2030-01-01T00:00:00","escrow_expiration":"2030-02-01T00:00:00","json_meta":""}]]"""))
        testScheduler.advanceUntilIdle()
        assertEquals(BridgeGuards.NOT_SUPPORTED, page.error())
        assertNull(b.current.prompt)
    }

    @Test
    fun theConfirmationWarnsOnListedPhishingDomains() = runTest {
        val app = signedIn(this)
        val b = browser(app, "https://leodefi.blogspot.com/")
        val page = Page()
        b.bridgeMessage(b.current.activeTabId, "https://leodefi.blogspot.com", true, keychain("vote", ""","author":"a","permlink":"p","weight":100"""), page.reply)
        testScheduler.advanceUntilIdle()
        assertEquals("leodefi.blogspot.com", b.current.prompt!!.blacklisted)
        assertEquals("leodefi.blogspot.com", DappBlacklist.check("WWW.leodefi.blogspot.com"))
        assertEquals("atomichub.in", DappBlacklist.check("x.atomichub.in"))
        assertNull(DappBlacklist.check("notatomichub.in"))
        assertNull(DappBlacklist.check("peakd.com"))
    }

    @Test
    fun signBufferAnswersAVerifiableSignatureAfterConfirm() = runTest {
        val app = signedIn(this)
        val b = browser(app)
        val page = Page()
        val message = "ecency-login-1791288000"
        send(b, page, keychain("signBuffer", ""","username":"$alice","message":"$message","method":"Posting""""))
        testScheduler.advanceUntilIdle()
        val prompt = b.current.prompt!!
        assertEquals("Sign Message", prompt.title)
        assertEquals(message, prompt.details.single { it.name == DappBrowserModel.MESSAGE }.value)
        assertTrue(page.answers.isEmpty())
        app.approve(b)
        testScheduler.advanceUntilIdle()
        val response = page.lastResponse
        assertTrue(response["success"]!!.jsonPrimitive.content.toBoolean())
        val signature = response["result"]!!.jsonPrimitive.content
        assertEquals(AppTestKeys.pub(alice, KeyRole.POSTING), response["publicKey"]!!.jsonPrimitive.content)
        assertEquals(AppTestKeys.pub(alice, KeyRole.POSTING), Signature.fromHex(signature).recover(BridgeSignatures.digest(message)).toString())
        assertTrue(app.broadcasts().isEmpty(), "a message signature broadcasts nothing")
    }

    @Test
    fun anotherAppsHiveSignerLoginMessageIsSignedAfterTheConfirmation() = runTest {
        val app = signedIn(this)
        val b = browser(app)
        val page = Page()
        val messages = listOf("login", "posting", "offline").map {
            """{"signed_message":{"type":"$it","app":"other.app"},"authors":["$alice"],"timestamp":1}"""
        } + """{"signed_message":{"type":"login","app":"ecency.app","app":"other.app"},"authors":["$alice"],"timestamp":1}""" +
            """{"signed_message":{"type":"login","app":"other.app"},"authors":["$alice"],"timestamp":1"""
        messages.forEachIndexed { i, message ->
            send(b, page, keychain("signBuffer", ""","message":${JsonPrimitive(message)},"method":"Posting"""", id = i + 1))
            testScheduler.advanceUntilIdle()
            assertNotNull(b.current.prompt, "asked, not refused: $message")
            app.approve(b)
            testScheduler.advanceUntilIdle()
            assertTrue(page.lastResponse["success"]!!.jsonPrimitive.content.toBoolean(), message)
        }
        assertFalse(BridgeSignatures.reserved("""{"signed_message":{"type":"login","app":"other.app"}}"""))
    }

    @Test
    fun anotherAppsPostingOrOfflineMessageWarnsOfLastingPermission() = runTest {
        val app = signedIn(this)
        val b = browser(app)
        val page = Page()
        fun message(type: String, app: String = "other.app") = """{"signed_message":{"type":"$type","app":"$app"},"authors":["$alice"],"timestamp":1}"""
        val cases = listOf(
            message("login") to null,
            message("posting") to "This gives other.app lasting permission to post, vote and comment as you.",
            message(" Offline ", " peak.app ") to "This gives peak.app lasting permission to post, vote and comment as you.",
            // inside a JSON string too
            JsonPrimitive(message("posting")).toString() to "This gives other.app lasting permission to post, vote and comment as you.",
            "plain text" to null,
        )
        cases.forEachIndexed { i, (text, warning) ->
            send(b, page, keychain("signBuffer", ""","message":${JsonPrimitive(text)},"method":"Posting"""", id = i + 1))
            testScheduler.advanceUntilIdle()
            assertEquals(warning, b.current.prompt!!.warning, text)
            b.reject()
            testScheduler.advanceUntilIdle()
        }
    }

    @Test
    fun aMessageShapedLikeAnEcencySignedMessageIsRefusedBeforeAPrompt() = runTest {
        val app = signedIn(this)
        val b = browser(app)
        val page = Page()
        val exact = com.ecency.core.auth.HiveSignerMessages.message("code", null, alice, 1_791_288_000_000)
        val reordered = """{ "timestamp" : 1791288000, "authors" : [ "$alice" ],
            "signed_message" : { "app" : "ecency.app", "type" : "code" } }"""
        val escaped = """{"\u0073igned_message":{"type":"code","app":"ecency\u002eapp"},"authors":["$alice"],"timestamp":1}"""
        val otherAppCode = """{"signed_message":{"type":"code","app":"other.app"},"authors":["$alice"],"timestamp":1}"""
        val otherAppRefresh = """{"signed_message":{"type":" Refresh ","app":"other.app"},"authors":["$alice"],"timestamp":1}"""
        val ecencyCased = """{"signed_message":{"type":"offline","app":" Ecency.App "},"authors":["$alice"],"timestamp":1}"""
        val noApp = """{"signed_message":{"type":"code"},"authors":["$alice"],"timestamp":1}"""
        val notAnObject = """{"signed_message":"login","authors":["$alice"]}"""
        val arrayApp = """{"signed_message":{"type":"login","app":["ecency.app"]},"authors":["$alice"]}"""
        // a duplicate key reads as its last value, as JSON.parse keeps it
        val duplicateApp = """{"signed_message":{"type":"login","app":"other.app","app":"ecency.app"},"authors":["$alice"]}"""
        val duplicateType = """{"signed_message":{"type":"login","type":"code","app":"other.app"},"authors":["$alice"]}"""
        val unparsed = """{"signed_message":{"type":"code","app":"other.app"}"""
        val messages = listOf(exact, reordered, escaped, otherAppCode, otherAppRefresh, ecencyCased, noApp, notAnObject, arrayApp, duplicateApp, duplicateType, unparsed) +
            listOf("code", "posting", "login", "refresh", "offline").map { com.ecency.core.auth.HiveSignerMessages.message(it, "x.app".takeIf { _ -> it == "login" }, alice, 1_000) } +
            JsonPrimitive(exact).toString() + JsonPrimitive(otherAppCode).toString()
        messages.forEachIndexed { i, message ->
            send(b, page, keychain("signBuffer", ""","message":${JsonPrimitive(message)},"method":"Posting"""", id = i + 1))
            testScheduler.advanceUntilIdle()
            assertNull(b.current.prompt, "refused before a prompt: $message")
            assertEquals(DappBrowserModel.RESERVED_MESSAGE, page.error(), message)
        }
        // the Peak Vault path refuses it too
        send(b, page, peakVault("""[["peakvault-sign_buffer",{"message":${JsonPrimitive(exact)}}]]""", resId = 50))
        testScheduler.advanceUntilIdle()
        assertNull(b.current.prompt)
        assertEquals(DappBrowserModel.RESERVED_MESSAGE, page.error())
        assertTrue(app.broadcasts().isEmpty())
    }

    /**
     * Owner report: ecency.com's own login (a `code` for ecency.app) and Raidstead's wallet sign-in (a `login` for
     * ecency.app with an audience) are Ecency's messages on Ecency's site: from the top frame of https://ecency.com
     * they reach the confirmation, as in RN. Any other site, a look-alike host or a subdomain is still refused.
     */
    @Test
    fun ecencyComsOwnLoginMessagesReachThePromptOnlyThere() = runTest {
        val app = signedIn(this)
        val code = com.ecency.core.auth.HiveSignerMessages.message("code", null, alice, 1_791_288_000_000)
        val raidstead = """{"signed_message":{"type":"login","app":"ecency.app","audience":"raidstead"},"authors":["$alice"],"timestamp":1791288000}"""
        val ecency = browser(app, "https://ecency.com/raidstead")
        val page = Page()
        listOf(code, raidstead).forEachIndexed { i, message ->
            send(ecency, page, keychain("signBuffer", ""","message":${JsonPrimitive(message)},"method":"Posting"""", id = i + 1), frame = "https://ecency.com")
            testScheduler.advanceUntilIdle()
            assertNotNull(ecency.current.prompt, "asked on ecency.com: $message")
            app.approve(ecency)
            testScheduler.advanceUntilIdle()
            assertTrue(page.lastResponse["success"]!!.jsonPrimitive.content.toBoolean(), message)
            val signature = page.lastResponse["result"]!!.jsonPrimitive.content
            assertEquals(AppTestKeys.pub(alice, KeyRole.POSTING), Signature.fromHex(signature).recover(BridgeSignatures.digest(message)).toString())
        }
        // on ecency.com too, only those two shapes with the posting key: never a token message or another Ecency message
        val refusedThere = listOf(
            com.ecency.core.auth.HiveSignerMessages.message("refresh", null, alice, 1_791_288_000_000) to "Posting",
            com.ecency.core.auth.HiveSignerMessages.message("posting", null, alice, 1_791_288_000_000) to "Posting",
            com.ecency.core.auth.HiveSignerMessages.message("offline", null, alice, 1_791_288_000_000) to "Posting",
            """{"signed_message":{"type":"code","app":"someapp"},"authors":["$alice"],"timestamp":1791288000}""" to "Posting",
            """{"signed_message":{"type":"code","app":"ecency.app","audience":"raidstead"},"authors":["$alice"],"timestamp":1791288000}""" to "Posting",
            """{"signed_message":{"type":"login","app":"ecency.app"},"authors":["$alice"],"timestamp":1791288000}""" to "Posting",
            code to "Active",
            raidstead to "Active",
        )
        refusedThere.forEachIndexed { i, (message, method) ->
            send(ecency, page, keychain("signBuffer", ""","message":${JsonPrimitive(message)},"method":"$method"""", id = 20 + i), frame = "https://ecency.com")
            testScheduler.advanceUntilIdle()
            assertNull(ecency.current.prompt, "$method $message")
            assertEquals(DappBrowserModel.RESERVED_MESSAGE, page.error(), "$method $message")
        }
        for (site in listOf("https://ecency.com.evil.io", "https://alpha.ecency.com", "https://peakd.com")) {
            val other = browser(app, "$site/login")
            val otherPage = Page()
            send(other, otherPage, keychain("signBuffer", ""","message":${JsonPrimitive(code)},"method":"Posting"""", id = 9, domain = site), frame = site)
            testScheduler.advanceUntilIdle()
            assertNull(other.current.prompt, site)
            assertEquals(DappBrowserModel.RESERVED_MESSAGE, otherPage.error(), site)
        }
        assertTrue(app.broadcasts().isEmpty())
    }

    @Test
    fun ordinaryLoginMessagesStillReachThePrompt() = runTest {
        val app = signedIn(this)
        val b = browser(app)
        val page = Page()
        listOf("Log in to dapp.example #1791288000", """{"login":"dapp.example","nonce":"abc","account":"$alice"}""", "[1,2]").forEachIndexed { i, message ->
            send(b, page, keychain("signBuffer", ""","message":${JsonPrimitive(message)},"method":"Posting"""", id = i + 1))
            testScheduler.advanceUntilIdle()
            assertEquals(message, b.current.prompt!!.details.single { it.name == DappBrowserModel.MESSAGE }.value)
            b.reject()
        }
        send(b, page, peakVault("""[["peakvault-sign_buffer",{"message":"hello"}]]""", resId = 9))
        testScheduler.advanceUntilIdle()
        assertEquals("hello", b.current.prompt!!.details.single { it.name == DappBrowserModel.MESSAGE }.value)
    }

    // ---- what is shown is what is signed ----

    private fun field(b: DappBrowserModel, name: String) = b.current.prompt!!.operations.single().fields.single { it.name == name }.value

    @Test
    fun paddingCannotPushACustomJsonsTransferOutOfView() = runTest {
        val app = signedIn(this)
        val b = browser(app)
        val page = Page()
        val payload = """{"contractName":"tokens","contractAction":"transfer","contractPayload":{"symbol":"SWAP.HIVE","to":"spike-mallory","quantity":"1000"}}"""
        val json = " ".repeat(2_001) + payload
        send(b, page, keychain("custom", ""","id":"ssc-mainnet-hive","method":"Active","json":${JsonPrimitive(json)},"display_msg":${JsonPrimitive(" ".repeat(2_001) + "send 1000 to spike-mallory")}"""))
        testScheduler.advanceUntilIdle()
        val shown = field(b, "json")
        assertTrue("spike-mallory" in shown && "\"quantity\":\"1000\"" in shown, "the recipient and amount are shown: $shown")
        assertTrue(DappBrowserModel.blankRun(2_001) in shown, "the padding shows as a marker")
        assertTrue(shown.length < 400, "the padding does not fill the view")
        val said = b.current.prompt!!.details.single().value
        assertTrue("spike-mallory" in said && said.length < 200, "the page's message is shown whole: $said")
        app.approve(b)
        testScheduler.advanceUntilIdle()
        val op = app.broadcasts().single().params.jsonArray.single().jsonObject["operations"]!!.jsonArray.single().jsonArray
        assertEquals(json, op[1].jsonObject["json"]!!.jsonPrimitive.content, "what is signed is what the page sent, padding included")
    }

    @Test
    fun bidiControlsShowAsMarkersAndStayInWhatIsSigned() = runTest {
        val app = signedIn(this)
        val b = browser(app)
        val page = Page()
        val json = "{\"to\":\"\u202Eyrallam-ekips\",\"quantity\":\"1000\"}"
        send(b, page, keychain("custom", ""","id":"ssc-mainnet-hive","json":${JsonPrimitive(json)}"""))
        testScheduler.advanceUntilIdle()
        val shown = field(b, "json")
        assertTrue("[U+202E]yrallam-ekips" in shown, "the override shows as a marker, the name in reading order: $shown")
        assertFalse('\u202E' in shown)
        listOf('\u202A', '\u202B', '\u202C', '\u202D', '\u2066', '\u2067', '\u2068', '\u2069', '\u200E', '\u200F', '\u061C').forEach { c ->
            val marker = "[U+" + c.code.toString(16).uppercase().padStart(4, '0') + "]"
            assertEquals("a${marker}b", BridgeDisplay.shown("a${c}b"), "U+${c.code.toString(16)}")
        }
        app.approve(b)
        testScheduler.advanceUntilIdle()
        val op = app.broadcasts().single().params.jsonArray.single().jsonObject["operations"]!!.jsonArray.single().jsonArray
        assertEquals(json, op[1].jsonObject["json"]!!.jsonPrimitive.content, "the signed json keeps the character")
    }

    @Test
    fun aLongMemoIsShownWholeAndShortSpacingStays() = runTest {
        val app = signedIn(this)
        val b = browser(app)
        val page = Page()
        val memo = "a  b " + "x".repeat(3_000) + "\n\n" + "\t".repeat(50) + "#end-of-memo"
        send(b, page, keychain("transfer", ""","to":"spike-bob","amount":"1","currency":"HIVE","memo":${JsonPrimitive(memo)}"""))
        testScheduler.advanceUntilIdle()
        val shown = field(b, "memo")
        assertTrue(shown.startsWith("a  b "), "short spacing is kept")
        assertTrue(shown.endsWith(DappBrowserModel.blankRun(52) + "#end-of-memo"), "nothing is cut: ${shown.takeLast(80)}")
    }

    /** A request that ends the witness proxy names nobody: the question says so. */
    @Test
    fun anEmptyValueShowsAsNoneAndStaysEmptyInWhatIsSigned() = runTest {
        val app = signedIn(this)
        val b = browser(app)
        send(b, Page(), keychain("proxy", ""","proxy":"""""))
        testScheduler.advanceUntilIdle()
        assertEquals("[none]", field(b, "proxy"))
        app.approve(b)
        testScheduler.advanceUntilIdle()
        val op = app.broadcasts().single().params.jsonArray.single().jsonObject["operations"]!!.jsonArray.single()
        assertEquals("""["account_witness_proxy",{"account":"$alice","proxy":""}]""", op.toString())
    }

    @Test
    fun paddingCannotPushASignedMessageOutOfView() = runTest {
        val app = signedIn(this)
        val b = browser(app)
        val page = Page()
        val message = "Log in to dapp.example" + "\n".repeat(2_001) + "and approve 1000 HIVE to spike-mallory"
        send(b, page, keychain("signBuffer", ""","message":${JsonPrimitive(message)},"method":"Active""""))
        testScheduler.advanceUntilIdle()
        val shown = b.current.prompt!!.details.single { it.name == DappBrowserModel.MESSAGE }.value
        assertTrue(shown.endsWith("approve 1000 HIVE to spike-mallory"), "the whole message is shown: ${shown.takeLast(80)}")
        assertTrue(DappBrowserModel.blankRun(2_001) in shown && shown.length < 200, "the line breaks show as a marker")
        app.approve(b)
        testScheduler.advanceUntilIdle()
        val signature = page.lastResponse["result"]!!.jsonPrimitive.content
        assertEquals(AppTestKeys.pub(alice, KeyRole.ACTIVE), Signature.fromHex(signature).recover(BridgeSignatures.digest(message)).toString(), "the signed message is the page's, unchanged")
    }

    @Test
    fun aRequestTooLargeToShowIsRefusedAndTheUserIsTold() = runTest {
        val app = signedIn(this)
        val b = browser(app)
        val page = Page()
        send(b, page, keychain("custom", ""","id":"x","json":${JsonPrimitive("y".repeat(DappBrowserModel.MAX_SHOWN + 1))}"""))
        testScheduler.advanceUntilIdle()
        assertNull(b.current.prompt, "nothing to confirm")
        assertEquals(DappBrowserModel.TOO_LARGE, page.error())
        assertEquals(DappBrowserModel.tooLargeNotice, b.current.notice, "the user is told")
        assertTrue(app.broadcasts().isEmpty())
    }

    @Test
    fun signBufferNeedsThePinWhenTheLockIsOn() = runTest {
        val app = signedIn(this)
        PinLock(KeyVault(app.store), 16).setPin("1234")
        app.env.appLock.refresh()
        testScheduler.advanceUntilIdle()
        val b = browser(app)
        val page = Page()
        send(b, page, keychain("signBuffer", ""","message":"hello""""))
        testScheduler.advanceUntilIdle()
        app.approve(b)
        testScheduler.advanceUntilIdle()
        assertEquals(PinPurpose.VERIFY, app.env.appLock.current.prompt?.purpose)
        assertTrue(page.answers.isEmpty(), "no signature before the PIN")
        app.env.appLock.cancel()
        testScheduler.advanceUntilIdle()
        assertEquals(DappBrowserModel.REJECTED, page.error())
    }

    /** The phone's key store can be away for a moment: the page hears that once, and may ask again. */
    @Test
    fun aRequestWhoseAccountCannotBeReadIsAnsweredOnce() = runTest {
        val requests = listOf(
            keychain("vote", ""","author":"a","permlink":"p","weight":100"""),
            keychain("signBuffer", ""","method":"Posting","message":"hello""""),
        )
        for (request in requests) {
            val app = signedIn(this)
            val b = browser(app)
            val page = Page()
            app.store.failingReads["account.$alice"] = SecureStoreException.Unavailable(-1)
            send(b, page, request)
            testScheduler.advanceUntilIdle()
            assertEquals(listOf<String?>(L.native.appError.secureStorageCannotBeUsed), page.answers.map { it["response"]!!.jsonObject["error"]?.jsonPrimitive?.contentOrNull }, request)
            assertNull(b.current.prompt)
            app.store.failingReads.clear()
            send(b, page, request)
            testScheduler.advanceUntilIdle()
            assertNotNull(b.current.prompt, request)
            assertEquals(1, page.answers.size, "the second one waits for the user")
        }
    }

    @Test
    fun signBufferWithoutTheKeyIsRefusedBeforeAPrompt() = runTest {
        val app = signedIn(this, VaultAccount(alice, AuthType.HIVE_SIGNER, accessToken = "access-$alice"))
        val b = browser(app)
        val page = Page()
        send(b, page, keychain("signBuffer", ""","message":"hello","method":"Active""""))
        testScheduler.advanceUntilIdle()
        assertEquals("Active key not available.", page.error())
        send(b, page, keychain("signBuffer", ""","message":"hello","method":"Memo"""", id = 2))
        assertEquals("Only posting and active signatures are supported.", page.error())
        send(b, page, keychain("signBuffer", ""","message":{"type":"Buffer"}""", id = 3))
        assertEquals("Invalid message.", page.error())
        assertNull(b.current.prompt)
    }

    @Test
    fun anAccountSwitchBeforeConfirmSignsNothing() = runTest {
        val app = signedIn(this)
        KeyVault(app.store).save(VaultAccount("spike-bob", AuthType.MASTER_PASSWORD, postingKey = AppTestKeys.wif("spike-bob", KeyRole.POSTING), accessToken = "access-spike-bob"))
        val b = browser(app)
        val page = Page()
        send(b, page, keychain("vote", ""","author":"a","permlink":"p","weight":100"""))
        testScheduler.advanceUntilIdle()
        app.env.session.switchTo("spike-bob")
        testScheduler.advanceUntilIdle()
        app.approve(b)
        testScheduler.advanceUntilIdle()
        assertEquals(DappBrowserModel.ACCOUNT_CHANGED, page.error())
        assertTrue(app.broadcasts().isEmpty())
    }

    // ---- Peak Vault ----

    private fun peakVault(ops: String, keyRole: String = "posting", broadcast: Boolean = true, account: String = alice, resId: Int = 0) =
        """{"name":"pvRequest","data":{"id":"sign-request","resId":$resId,"account":"$account","operations":$ops,"keyRole":"$keyRole","broadcast":$broadcast,"displayMessage":{"title":"Vote"},"sourceUrl":"https://spoofed.example"}}"""

    @Test
    fun peakVaultConnectSignOnlyAndBroadcast() = runTest {
        val app = signedIn(this)
        val b = browser(app)
        val page = Page()
        send(b, page, peakVault("""[["peakvault-connect",{}]]""", account = ""))
        app.approve(b)
        testScheduler.advanceUntilIdle()
        assertEquals("peakvault", page.last["kind"]!!.jsonPrimitive.content)
        assertEquals(alice, page.lastResponse["result"]!!.toString().trim('[', ']', '"'))

        send(b, page, peakVault("""[["vote",{"voter":"$alice","author":"a","permlink":"p","weight":100}]]""", broadcast = false, resId = 1))
        assertEquals("Sign-only mode is not supported in Ecency browser. Please use requestBroadcast instead.", page.error())
        send(b, page, peakVault("""[["vote",{"voter":"$alice","author":"a","permlink":"p","weight":100}]]""", keyRole = "owner", resId = 2))
        assertEquals("Invalid keyRole: \"owner\"", page.error())
        send(b, page, peakVault("""[["peakvault-decode",{"secret":"#x"}]]""", keyRole = "memo", resId = 3))
        assertTrue(page.error()!!.contains("not yet supported"))

        send(b, page, peakVault("""[["vote",{"voter":"$alice","author":"a","permlink":"p","weight":100}]]""", resId = 4))
        testScheduler.advanceUntilIdle()
        assertEquals("dapp.example", b.current.prompt!!.host, "never the page's sourceUrl")
        // the page's title is shown as the page's words, never as the sheet's title
        assertEquals("Broadcast", b.current.prompt!!.title)
        assertEquals(LinkField("Message from dapp.example", "\u201CVote\u201D"), b.current.prompt!!.details.single())
        app.approve(b)
        testScheduler.advanceUntilIdle()
        assertEquals(1, app.broadcasts().size)
        assertEquals(4L, page.last["id"]!!.jsonPrimitive.content.toLong())
        assertEquals("", page.lastResponse["error"]!!.jsonPrimitive.content)
    }

    @Test
    fun peakVaultConnectAsksOncePerOriginBeforeNamingTheAccount() = runTest {
        val app = signedIn(this)
        KeyVault(app.store).save(VaultAccount("spike-bob", AuthType.MASTER_PASSWORD, postingKey = AppTestKeys.wif("spike-bob", KeyRole.POSTING), accessToken = "access-spike-bob"))
        val b = browser(app)
        val page = Page()
        val connect = peakVault("""[["peakvault-connect",{}]]""", account = "")
        send(b, page, connect)
        testScheduler.advanceUntilIdle()
        assertTrue(page.answers.isEmpty(), "the page learns nothing before the user answers")
        val prompt = b.current.prompt!!
        assertEquals(DappBrowserModel.connectTitle("dapp.example"), prompt.title)
        assertEquals(alice, prompt.username)
        app.approve(b)
        testScheduler.advanceUntilIdle()
        assertEquals(alice, page.lastResponse["result"]!!.toString().trim('[', ']', '"'))
        // asked once: the same origin hears it again without a prompt
        send(b, page, connect.replace("\"resId\":0", "\"resId\":1"))
        testScheduler.advanceUntilIdle()
        assertNull(b.current.prompt)
        assertEquals(2, page.answers.size)
        assertEquals(alice, page.lastResponse["result"]!!.toString().trim('[', ']', '"'))
        // another account: asked again
        app.env.session.switchTo("spike-bob")
        testScheduler.advanceUntilIdle()
        send(b, page, connect)
        testScheduler.advanceUntilIdle()
        assertEquals("spike-bob", b.current.prompt!!.username)
        b.reject()
        assertEquals(DappBrowserModel.REJECTED, page.error())
        // a refusal holds for this page load: the page cannot ask again and again
        send(b, page, connect)
        testScheduler.advanceUntilIdle()
        assertNull(b.current.prompt, "no new question on the same page load")
        assertEquals(DappBrowserModel.REJECTED, page.error())
        // the page reloading itself (a new document on the same site) does not get to ask again, nor by starting to leave
        b.pageCommitted(b.current.activeTabId, "$origin/again")
        b.pageChanged(b.current.activeTabId, "https://elsewhere.example/", null, true, false)
        send(b, page, connect)
        testScheduler.advanceUntilIdle()
        assertNull(b.current.prompt, "a reload of the same site keeps the refusal")
        // after the tab left the site, it may ask again, and the user answers again
        b.pageCommitted(b.current.activeTabId, "https://elsewhere.example/")
        b.pageCommitted(b.current.activeTabId, "$origin/")
        send(b, page, connect)
        testScheduler.advanceUntilIdle()
        assertEquals("spike-bob", b.current.prompt!!.username, "asked again after a new page load")
        app.approve(b)
        testScheduler.advanceUntilIdle()
        assertEquals("spike-bob", page.lastResponse["result"]!!.toString().trim('[', ']', '"'))
        // back to the first account: its approval was forgotten with the account change
        app.env.session.switchTo(alice)
        testScheduler.advanceUntilIdle()
        send(b, page, connect)
        testScheduler.advanceUntilIdle()
        assertEquals(alice, b.current.prompt!!.username, "an approval is per account")
        // a refusal goes with an account change too
        b.reject()
        app.env.session.switchTo("spike-bob")
        testScheduler.advanceUntilIdle()
        app.env.session.switchTo(alice)
        testScheduler.advanceUntilIdle()
        send(b, page, connect)
        testScheduler.advanceUntilIdle()
        assertEquals(alice, b.current.prompt?.username, "asked again after the account changed")
    }

    @Test
    fun closingTheBrowserRejectsAWaitingRequest() = runTest {
        val app = signedIn(this)
        val b = browser(app)
        val page = Page()
        send(b, page, keychain("vote", ""","author":"a","permlink":"p","weight":100"""))
        testScheduler.advanceUntilIdle()
        b.close()
        assertEquals(DappBrowserModel.REJECTED, page.error())
        assertTrue(app.broadcasts().isEmpty())
    }

    @Test
    fun requestsFromABackgroundTabAreRefused() = runTest {
        val app = signedIn(this)
        val b = browser(app)
        val page = Page()
        val first = b.current.activeTabId
        b.addTab()
        b.bridgeMessage(first, origin, true, keychain("vote", ""","author":"a","permlink":"p","weight":100"""), page.reply)
        assertEquals(DappBrowserModel.NOT_IN_FRONT, page.error())
        assertNull(b.current.prompt)
    }

    @Test
    fun nothingIsAskedBehindTheLock() = runTest {
        val app = signedIn(this)
        val b = browser(app)
        PinLock(KeyVault(app.store), 16).setPin("1234")
        app.env.appLock.start()
        testScheduler.advanceUntilIdle()
        assertTrue(app.env.appLock.current.hidesContent)
        val page = Page()
        send(b, page, keychain("vote", ""","author":"a","permlink":"p","weight":100"""))
        testScheduler.advanceUntilIdle()
        assertEquals(DappBrowserModel.LOCKED, page.error())
        assertNull(b.current.prompt)
        assertFalse(b.shouldLoad(b.current.activeTabId, "ecency://transfer?to=spike-bob&amount=1&asset=HIVE", true, true, false, null))
        assertNull(b.current.link)
    }

    @Test
    fun originsAreParsedStrictly() {
        assertEquals("https://dapp.example", BrowserPolicy.httpsOrigin("https://Dapp.Example/path?q#f"))
        assertEquals("https://dapp.example:8443", BrowserPolicy.httpsOrigin("https://dapp.example:8443/"))
        assertEquals("https://dapp.example", BrowserPolicy.httpsOrigin("https://dapp.example:443"))
        assertNull(BrowserPolicy.httpsOrigin("https://user@dapp.example/"))
        assertNull(BrowserPolicy.httpsOrigin("http://dapp.example/"))
        assertNull(BrowserPolicy.httpsOrigin("https:///x"))
        assertNull(BrowserPolicy.httpsOrigin("https://dapp.example:99999/"))
        assertNull(BrowserPolicy.bridgeOrigin("https://dapp.example", true, "https://dapp.example.evil.com/"))
        assertNull(BrowserPolicy.bridgeOrigin("https://a.hivesigner.com", true, "https://a.hivesigner.com/"))
        assertEquals("https://dapp.example", BrowserPolicy.bridgeOrigin("https://dapp.example/", true, "https://dapp.example/x"))
        // a frame never counts (Kotlin/Native once compiled this guard away; see BrowserPolicy.bridgeOrigin)
        assertNull(BrowserPolicy.bridgeOrigin("https://dapp.example", false, "https://dapp.example/x"))
        assertEquals("peakd.com", BrowserPolicy.displayHost("https://peakd.com/@alice"))
        // read as the web view reads it, also before the page is open
        assertEquals("one.example", BrowserPolicy.displayHost("https://one.example\\@two.example/"))
        assertEquals("two.example", BrowserPolicy.displayHost("https://one.example:443@two.example/"))
    }

    @Test
    fun theBridgeScriptStaysOutOfFramesHttpAndHiveSigner() {
        DappBridgeScript.Platform.entries.forEach { p ->
            val js = DappBridgeScript.source(p)
            assertTrue("if (window.top !== window) return;" in js)
            assertTrue("if (window.location.protocol !== 'https:') return;" in js)
            assertTrue("hivesigner" in js)
            assertFalse("ReactNativeWebView" in js)
            assertFalse("__TRANSPORT__" in js)
        }
        assertTrue("messageHandlers.${DappBridgeScript.CHANNEL}" in DappBridgeScript.source(DappBridgeScript.Platform.IOS))
        assertTrue("window.${DappBridgeScript.CHANNEL}" in DappBridgeScript.source(DappBridgeScript.Platform.ANDROID))
    }

    @Test
    fun answersAreJsonTheReceiverParses() = runTest {
        val app = signedIn(this, account = null)
        val b = browser(app)
        val page = Page()
        // a request id or text that tries to break out of the answer stays data
        send(b, page, """{"name":"swRequest_hive","request_id":7,"data":{"type":"vote\"</script><script>alert(1)//"}}""")
        testScheduler.advanceUntilIdle()
        assertEquals(DappBrowserModel.NO_ACCOUNT, page.error())
        assertEquals(JsonPrimitive(7L).content, page.lastResponse["request_id"]!!.jsonPrimitive.content)
    }

    @Test
    fun bridgeRefusesOwnerAccountUpdatesAndMixedCustomJson() {
        fun ops(s: String) = Json.parseToJsonElement(s) as kotlinx.serialization.json.JsonArray
        val auth = """{"weight_threshold":1,"account_auths":[],"key_auths":[["STM1",1]]}"""
        assertEquals(BridgeGuards.OWNER_REFUSED, BridgeGuards.refusal(ops("""[["account_update2",{"account":"a","owner":$auth,"json_metadata":"","posting_json_metadata":""}]]"""), signsHere = false))
        assertEquals(
            com.ecency.core.auth.OperationAuthority.MIXED_AUTHORITIES,
            BridgeGuards.refusal(ops("""[["custom_json",{"required_auths":["a"],"required_posting_auths":["a"],"id":"x","json":"{}"}]]"""), signsHere = false),
        )
        assertNull(BridgeGuards.refusal(ops("""[["custom_json",{"required_auths":[],"required_posting_auths":["a"],"id":"x","json":"{}"}]]"""), signsHere = false))
        assertEquals(
            com.ecency.core.auth.OperationAuthority.MIXED_AUTHORITIES,
            BridgeGuards.refusal(ops("""[["vote",{"voter":"a","author":"b","permlink":"c","weight":1}],["transfer",{"from":"a","to":"b","amount":"1.000 HIVE","memo":""}]]"""), signsHere = false),
        )
    }
}
