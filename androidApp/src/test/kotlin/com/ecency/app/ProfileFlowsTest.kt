package com.ecency.app

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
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
import com.ecency.core.app.NavState
import com.ecency.core.auth.AuthHttp
import com.ecency.core.auth.AuthHttpRequest
import com.ecency.core.auth.HasSocketFactory
import com.ecency.core.hive.PrivateKey
import com.ecency.core.secure.AuthType
import com.ecency.core.secure.KeyVault
import com.ecency.core.secure.KeyVaultAsync
import com.ecency.core.secure.VaultAccount
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import androidx.compose.ui.unit.dp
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

/**
 * A node and Ecency API for the profile area (nothing on the network): "alice" with a profile, follows, RC and a
 * blog post, the signed-in "tester" (posting key [key], Ecency token), bookmarks, favourites and tags.
 */
class ProfileNode {
    val key: PrivateKey = PrivateKey.fromSeed("ecency-native-spike-profile-ui-throwaway")
    val sent: MutableList<String> = Collections.synchronizedList(mutableListOf())
    val requests: MutableList<AuthHttpRequest> = Collections.synchronizedList(mutableListOf())
    val store = TestStore()
    private val nowS = 1_791_288_000L

    /** How many posts an account's blog (and posts) list has: "{sort}-one", then "{sort}-2" on. */
    @Volatile var postCount = 1

    /** Bookmarks, favourites and followed tags have a second page. */
    @Volatile var moreSaved = false

    /** Set, the first page of bookmarks has a row for each. */
    @Volatile var bookmarked = emptyList<String>()

    /** Pages after the first of bookmarks, favourites and followed tags do not load. */
    @Volatile var moreFails = false

    /** Set, the chain's global properties (the wallet's read) wait for it. */
    @Volatile var holdGlobals: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    private fun account(name: String, posting: String) = """{"name":"$name","created":"2018-05-01T10:00:00","reputation":0,"post_count":3,""" +
        """"vesting_shares":"1000.000000 VESTS","delegated_vesting_shares":"0.000000 VESTS","received_vesting_shares":"0.000000 VESTS",""" +
        """"vesting_withdraw_rate":"0.000000 VESTS","to_withdraw":0,"withdrawn":0,"voting_manabar":{"current_mana":"873000000","last_update_time":$nowS},""" +
        """"posting":{"weight_threshold":1,"account_auths":[],"key_auths":[["${key.publicKey()}",1]]},"memo_key":"${key.publicKey()}",""" +
        """"json_metadata":"","posting_json_metadata":${Json.encodeToString(posting)}}"""

    private val profiles = mapOf(
        "alice" to """{"profile":{"name":"Alice A","about":"Hive dev","location":"Berlin","website":"alice.example"}}""",
        "tester" to """{"profile":{"name":"Tester","about":"Old about"}}""",
    )

    private fun post(author: String, permlink: String, parent: String? = null, gray: Boolean = false) = """{"author":"$author","permlink":"$permlink",""" +
        (parent?.let { """"parent_author":"$it","parent_permlink":"p",""" } ?: "") +
        """"category":"hive-1","title":"Title $permlink","body":"Body of $permlink","json_metadata":{"tags":["t"]},"created":"2026-10-06T10:00:00",""" +
        """"updated":"2026-10-06T10:00:00","depth":${if (parent == null) 0 else 1},"children":0,"net_rshares":0,"author_reputation":60,"payout":1.0,""" +
        """"is_paidout":false,"payout_at":"2026-10-13T10:00:00","pending_payout_value":"1.000 HBD","author_payout_value":"0.000 HBD",""" +
        """"curator_payout_value":"0.000 HBD","promoted":"0.000 HBD","max_accepted_payout":"1000000.000 HBD","percent_hbd":10000,"replies":[],""" +
        """"active_votes":[],"stats":{"hide":false,"gray":$gray,"total_votes":0,"flag_weight":0},"reblogs":0,"beneficiaries":[],"blacklists":[],"url":"/x"}"""

    val transport = RpcTransport { _, body ->
        sent += body
        val req = Json.parseToJsonElement(body).jsonObject
        val method = req["method"]!!.jsonPrimitive.content
        val id = req["id"]!!.jsonPrimitive.content
        val params = req["params"]
        fun ok(result: String) = HttpResult(200, """{"jsonrpc":"2.0","result":$result,"id":$id}""")
        when (method) {
            "condenser_api.get_accounts" -> {
                val names = params!!.jsonArray[0].jsonArray.map { it.jsonPrimitive.content }
                ok(names.mapNotNull { n -> profiles[n]?.let { account(n, it) } }.joinToString(",", "[", "]"))
            }
            "bridge.get_profile" -> ok(
                """{"name":"${params!!.jsonObject["account"]!!.jsonPrimitive.content}","reputation":64.7,"stats":{"followers":3,"following":4},"metadata":{"profile":{"name":"x"}}}""",
            )
            "bridge.get_profiles" -> ok(params!!.jsonObject["accounts"]!!.jsonArray.joinToString(",", "[", "]") {
                """{"name":${it},"reputation":55,"active":"2026-10-01T00:00:00"}"""
            })
            "condenser_api.get_follow_count" -> ok("""{"account":"alice","follower_count":1234,"following_count":56}""")
            "condenser_api.get_followers" -> ok("""[{"follower":"bob","following":"alice"},{"follower":"carol","following":"alice"},{"follower":"dave","following":"alice"}]""")
            "condenser_api.get_following" -> ok("[]")
            "bridge.get_relationship_between_accounts" -> ok("""{"follows":false,"ignores":false,"blacklists":false,"follows_muted":false,"follows_blacklists":false}""")
            // 50% of 100 billion: the profile's bar, and 50 billion to delegate (Delegate RC)
            "rc_api.find_rc_accounts" -> ok("""{"rc_accounts":[{"account":"alice","rc_manabar":{"current_mana":"50000000000","last_update_time":$nowS},"max_rc":"100000000000","received_delegated_rc":0}]}""")
            "rc_api.list_rc_direct_delegations" -> ok("""{"rc_direct_delegations":[]}""")
            "bridge.get_account_posts" -> {
                val sort = params!!.jsonObject["sort"]!!.jsonPrimitive.content
                val account = params.jsonObject["account"]!!.jsonPrimitive.content
                if (params.jsonObject["start_author"] != null) ok("[]")
                else if (sort == "comments") ok("[${post(account, "re-one", parent = "bob")},${post(account, "re-gray", parent = "bob", gray = true)}]")
                else ok((1..postCount).joinToString(",", "[", "]") { post(account, if (it == 1) "$sort-one" else "$sort-$it") })
            }
            "condenser_api.get_dynamic_global_properties" -> { holdGlobals?.await(); ok(
                """{"head_block_number":100003,"head_block_id":"000186a3${"11".repeat(16)}","time":"2026-10-06T11:59:00"}""",
            ) }
            "condenser_api.get_block_header" -> ok("""{"previous":"000186a0${"22".repeat(16)}"}""")
            "condenser_api.broadcast_transaction" -> ok("null")
            else -> HttpResult(500, "no fixture")
        }
    }

    private fun saved(path: String, first: String, second: String): HttpResult {
        val start = "offset=0&" in path
        return if (!start && moreFails) HttpResult(502, "")
        else HttpResult(200, """{"data":[${if (start) first else second}],"pagination":{"limit":20,"offset":0,"has_next":${start && moreSaved}}}""")
    }

    private val http = AuthHttp { request ->
        requests += request
        val path = request.url.substringAfter("/private-api/", "")
        when {
            request.url.endsWith("/auth-api/hs-token-refresh") ->
                HttpResult(200, """{"username":"tester","access_token":"access-tester","refresh_token":"refresh-tester","expires_in":604800}""")
            path.startsWith("pro-members") -> HttpResult(200, """{"members":["alice"],"count":1}""")
            path.startsWith("favorites-check") -> HttpResult(200, "false")
            path.startsWith("bookmarks?") -> saved(path, bookmarked.joinToString(",") { """{"_id":"$it","author":"$it","permlink":"saved","timestamp":1}""" }.ifEmpty { """{"_id":"b1","author":"alice","permlink":"saved","timestamp":1}""" }, """{"_id":"b2","author":"carol","permlink":"older","timestamp":0}""")
            path.startsWith("favorites?") -> saved(path, """{"_id":"f1","account":"bob","timestamp":1}""", """{"_id":"f2","account":"dave","timestamp":0}""")
            path.startsWith("favorite-tags?") -> saved(path, """{"tag":"photography"}""", """{"tag":"travel"}""")
            path.isNotEmpty() -> HttpResult(200, "{}")
            else -> HttpResult(400, "{}")
        }
    }

    fun env() = AppEnvironment(
        api = EcencyApi(listOf("https://node-a.example"), withoutBridgeV2(transport)),
        vault = KeyVaultAsync(KeyVault(store), Dispatchers.IO),
        renderer = InterimPostBodyRenderer("https://i.ecency.com"),
        dispatchers = AppDispatchers(Dispatchers.Main, Dispatchers.Default, Dispatchers.IO),
        proxyBase = "https://i.ecency.com",
        debugKeyImport = true,
        nowMillis = { nowS * 1000 },
        auth = AuthServices(http, HasSocketFactory { error("no relay") }),
    )

    fun signIn() {
        val vault = KeyVault(store)
        vault.save(VaultAccount("tester", AuthType.POSTING_KEY, postingKey = key.toWif(), accessToken = "access-tester"))
        vault.setCurrentUsername("tester")
    }

    fun broadcasts() = sent.filter { "broadcast_transaction" in it }

    fun privateCalls(path: String) = requests.filter { it.url.contains("/private-api/$path") }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ProfileFlowsTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val node = ProfileNode()
    private val env by lazy { node.env() }
    private val opened = mutableListOf<String>()

    private val host = object : AppHost {
        override fun openExternal(url: String) { opened += url }
        override fun toast(text: String) {}
        override fun copy(text: String) {}
        override fun buildNumber() = "7"
    }

    /**
     * FileProvider remembers its folders per authority for the life of the JVM, while Robolectric gives every test its
     * own: without this the camera's file is outside the folders another test left, and the camera does not open.
     */
    @Before
    fun forgetFileProviderRoots() {
        val cache = androidx.core.content.FileProvider::class.java.getDeclaredField("sCache").apply { isAccessible = true }.get(null)
        synchronized(cache!!) { (cache as MutableMap<*, *>).clear() }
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

    private lateinit var navigator: Navigator

    private fun launch(vararg screens: AppScreen) = launchAt(1f, *screens)

    private fun launchAt(fontScale: Float, vararg screens: AppScreen) {
        var state = NavState()
        screens.forEach { state = state.push(it) }
        navigator = Navigator(state)
        compose.setContent {
            val d = androidx.compose.ui.platform.LocalDensity.current
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(d.density, fontScale)) {
                EcencyApp(env, host, navigator)
            }
        }
    }

    private fun exists(tag: String) = compose.onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun waitFor(tag: String) {
        compose.await("exists(tag)") { idleMain(); exists(tag) }
        compose.waitForIdle()
    }

    /**
     * [tag] in the profile's list below the summary: on a small screen the summary fills it and the tabs and the first
     * cards come only once the list is scrolled to them (#3734: the summary is the list's first row).
     */
    private fun waitBelowSummary(tag: String) {
        compose.await("exists(tag) below the summary") {
            idleMain()
            exists(tag) || run {
                runCatching { compose.onNodeWithTag("profileList").performScrollToKey("tabs") }
                false
            }
        }
        compose.waitForIdle()
    }

    /** Runs what the shared models posted to the main looper (Robolectric pauses it between frames). */
    private fun idleMain() = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

    private fun hasTextNode(text: String) = compose.onAllNodes(hasText(text, substring = true), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    /**
     * User report: a tap on a card's payout showed the breakdown in feeds but not on a profile. As RN (the same post card
     * on both), a profile's post cards show the payout breakdown and the options button.
     */
    @Test
    fun aProfileCardsPayoutShowsItsBreakdownAndTheCardHasItsOptions() {
        launch(AppScreen.Profile("alice"))
        waitFor("profileSummary")
        compose.await("the blog row in the profile list") { idleMain(); runCatching { compose.onNodeWithTag("profileList").performScrollToKey("blog:alice/blog-one") }.isSuccess }
        waitFor("card:alice/blog-one")
        val inCard = androidx.compose.ui.test.hasAnyAncestor(hasTestTag("card:alice/blog-one"))
        assertTrue("the card has its options button", compose.onAllNodes(hasTestTag("options") and inCard, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        compose.onAllNodes(hasTestTag("payout") and inCard, useUnmergedTree = true)[0].performScrollTo().performClick()
        waitFor("payoutPopover")
        assertTrue(exists("payoutRow:${com.ecency.core.app.PayoutCopy.POTENTIAL}"))
    }

    @Test
    fun profileShowsTheSummaryTabsAndBlog() {
        node.signIn()
        launch(AppScreen.Profile("alice"))
        waitFor("profileSummary")
        compose.onNodeWithTag("profileName", useUnmergedTree = true).assertTextContains("Alice A")
        // no reputation next to the name or on any avatar (only the quick profile sheet shows it)
        compose.onNodeWithTag("profileUsername", useUnmergedTree = true).assertTextEquals("@alice")
        assertFalse("no reputation on the profile", hasTextNode("(64)"))
        compose.onNodeWithTag("profileAbout", useUnmergedTree = true).assertTextContains("Hive dev")
        compose.onNodeWithTag("followers").assertTextContains("1.2K", substring = true)
        waitFor("proBadge")
        waitFor("follow")
        waitBelowSummary("tab:comments")
        // the blog row comes from a load: retried until it is in the list (one scroll fails before it, on a busy machine)
        compose.await("the blog row in the profile list") { runCatching { compose.onNodeWithTag("profileList").performScrollToKey("blog:alice/blog-one") }.isSuccess }
        waitFor("card:alice/blog-one")
        assertTrue("no reputation badge on the card avatars", compose.onAllNodes(hasTestTag("reputation"), useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
        compose.onNodeWithTag("profileList").performScrollToIndex(0)
        // a tap on the bars shows the percent texts
        compose.onNodeWithTag("manaBars").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        waitFor("vpText")
        compose.onNodeWithTag("vpText", useUnmergedTree = true).assertTextContains("Voting power: 87.3%", substring = true)
        compose.onNodeWithTag("rcText", useUnmergedTree = true).assertTextContains("Resource Credits: 50.0%", substring = true)
        // the website opens in the browser with https
        compose.onNodeWithTag("website").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        assertEquals(listOf("https://alice.example"), opened)
        // comments tab lists comment rows
        waitBelowSummary("tab:comments")
        compose.onNodeWithTag("tab:comments").performScrollTo().performClick()
        compose.await("runCatching { compose.onNodeWithTag(\"profileList\").performScrollToKey(\"comments:alice/r...") { idleMain(); runCatching { compose.onNodeWithTag("profileList").performScrollToKey("comments:alice/re-one") }.isSuccess }
        waitFor("comment:alice/re-one")
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp")
    fun theSummaryScrollsWithTheListAndTheTabsPinUnderTheBar() {
        node.postCount = 30
        launch(AppScreen.Profile("alice"))
        waitFor("card:alice/blog-one")
        assertFalse(exists("profileCompactHeader"))
        // #3734: one scroll, no jump: the summary and the tabs move together, by what the finger moved, and nothing closes
        // its bottom edge: the top of a row partly scrolled out is clipped to the list
        val summaryBottom = bounds("profileSummary").bottom
        val tabsTop = bounds("profileTabs").top
        compose.onNodeWithTag("profileList").performTouchInput { swipeUp(startY = bottom - 20.dp.toPx(), endY = bottom - 220.dp.toPx(), durationMillis = 600) }
        repeat(2) { compose.mainClock.advanceTimeBy(500); idleMain() }
        compose.waitForIdle()
        val moved = summaryBottom - bounds("profileSummary").bottom
        assertTrue("the summary moved up: $moved", moved > 50f)
        assertEquals("the tabs moved with it", moved, tabsTop - bounds("profileTabs").top, 1f)
        assertFalse(exists("profileCompactHeader"))
        // further down the tabs pin under the bar, which shows the user
        compose.onNodeWithTag("profileList").performScrollToKey("blog:alice/blog-12")
        waitFor("profileCompactHeader")
        assertFalse(exists("profileSummary"))
        val bar = bounds("profileCompactHeader")
        assertEquals("the tabs right under the bar", bar.bottom, bounds("profileTabs").top, 1f)
        // a tap on the user goes back to the summary
        compose.onNodeWithTag("profileExpand").performClick()
        waitFor("profileSummary")
        compose.await("!exists(\"profileCompactHeader\")") { idleMain(); !exists("profileCompactHeader") }
        assertEquals("back at the top", summaryBottom, bounds("profileSummary").bottom, 1f)
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp")
    fun aScrollUpMidListDoesNotBringTheSummaryBackUntilTheTop() {
        node.postCount = 30
        launch(AppScreen.Profile("alice"))
        waitFor("card:alice/blog-one")
        repeat(3) {
            compose.onNodeWithTag("profileList").performTouchInput { swipeUp(durationMillis = 600) }
            compose.mainClock.advanceTimeBy(1_000)
        }
        waitFor("profileCompactHeader")
        assertFalse(exists("card:alice/blog-one"))
        // the summary is the list's first row: a scroll up through the list does not bring it back (#3734)
        compose.onNodeWithTag("profileList").performTouchInput { swipeDown(startY = centerY - 100.dp.toPx(), endY = centerY + 100.dp.toPx(), durationMillis = 600) }
        repeat(2) { compose.mainClock.advanceTimeBy(500); idleMain() }
        compose.waitForIdle()
        assertTrue("a scroll up mid-list keeps the summary closed", exists("profileCompactHeader"))
        assertFalse(exists("profileSummary"))
        // back at the top it opens
        compose.onNodeWithTag("profileList").performScrollToIndex(0)
        waitFor("profileSummary")
    }

    @Test
    fun aTapOnTheSelectedProfileTabScrollsItsListToTheTop() {
        node.postCount = 30
        launch(AppScreen.Profile("alice"))
        waitBelowSummary("card:alice/blog-one")
        compose.onNodeWithTag("profileList").performScrollToKey("blog:alice/blog-25")
        compose.await("the first card scrolled away") { idleMain(); !exists("card:alice/blog-one") }
        compose.onNodeWithTag("tab:blog").performClick()
        // back to the top of the profile: the summary first (#3734)
        waitFor("profileSummary")
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp")
    fun aDragFromTheTopOfTheCoverScrollsTheProfile() {
        // review of #3734: the bar over the cover takes no touches while the summary shows
        node.postCount = 30
        launch(AppScreen.Profile("alice"))
        waitFor("card:alice/blog-one")
        // part of the way down, the summary still showing under the bar
        compose.onNodeWithTag("profileList").performTouchInput { swipeUp(startY = bottom - 20.dp.toPx(), endY = bottom - 120.dp.toPx(), durationMillis = 600) }
        repeat(2) { compose.mainClock.advanceTimeBy(500); idleMain() }
        compose.waitForIdle()
        assertFalse(exists("profileCompactHeader"))
        val tabsTop = bounds("profileTabs").top
        // a drag down that starts on the cover's top 56 dp, where the bar sits
        compose.onNodeWithTag("profileList").performTouchInput { swipeDown(startY = top + 20.dp.toPx(), endY = top + 160.dp.toPx(), durationMillis = 600) }
        repeat(2) { compose.mainClock.advanceTimeBy(500); idleMain() }
        compose.waitForIdle()
        assertTrue("the drag from the cover's top moved the profile: ${bounds("profileTabs").top} vs $tabsTop", bounds("profileTabs").top > tabsTop + 20f)
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp")
    fun theHiddenBarIsNotReadWhileTheSummaryShows() {
        // review of #3734: TalkBack reads the user once, from the summary, not from the faded out bar
        launch(AppScreen.Profile("alice"))
        waitFor("profileSummary")
        assertEquals(1, compose.onAllNodes(androidx.compose.ui.test.hasText("@alice")).fetchSemanticsNodes().size)
        assertTrue("no dead buttons", compose.onAllNodes(androidx.compose.ui.test.hasClickAction() and androidx.compose.ui.test.isNotEnabled()).fetchSemanticsNodes().isEmpty())
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp")
    fun aSwitchToTheWalletTabKeepsTheTabsPinned() {
        // review of #3734: the wallet row is a screen tall too, so the list can keep the summary away
        node.postCount = 30
        launch(AppScreen.Profile("alice", "wallet"))
        waitBelowSummary("tab:blog")
        compose.onNodeWithTag("tab:blog").performClick()
        waitBelowSummary("card:alice/blog-one")
        compose.onNodeWithTag("profileList").performScrollToKey("blog:alice/blog-12")
        waitFor("profileCompactHeader")
        compose.onNodeWithTag("tab:wallet").performClick()
        repeat(4) { compose.mainClock.advanceTimeBy(500); idleMain() }
        compose.waitForIdle()
        assertTrue("the bar still shows the user", exists("profileCompactHeader"))
        assertEquals("the tabs still right under the bar", bounds("profileCompactHeader").bottom, bounds("profileTabs").top, 1f)
    }

    /** Review of #3734: a tab of one short post can still scroll the summary away and keep the tabs pinned. */
    @Test
    @Config(qualifiers = "w360dp-h1000dp")
    fun aShortTabStillPinsTheTabsUnderTheBar() {
        node.postCount = 1
        launch(AppScreen.Profile("alice"))
        waitFor("card:alice/blog-one")
        repeat(4) {
            compose.onNodeWithTag("profileList").performTouchInput { swipeUp(durationMillis = 600) }
            compose.mainClock.advanceTimeBy(500); idleMain()
        }
        compose.waitForIdle()
        assertTrue("the bar shows the user", exists("profileCompactHeader"))
        assertEquals("the tabs right under the bar", bounds("profileCompactHeader").bottom, bounds("profileTabs").top, 1f)
    }

    /** Review of #3734: a switch from a long tab to the one comment of Comments keeps the tabs pinned under the bar. */
    @Test
    @Config(qualifiers = "w360dp-h1000dp")
    fun aSwitchToAShortTabKeepsTheTabsPinnedUnderTheBar() {
        node.postCount = 30
        launch(AppScreen.Profile("alice"))
        waitFor("card:alice/blog-one")
        compose.onNodeWithTag("profileList").performScrollToKey("blog:alice/blog-12")
        waitFor("profileCompactHeader")
        compose.onNodeWithTag("tab:comments").performScrollTo().performClick()
        repeat(4) { compose.mainClock.advanceTimeBy(500); idleMain() }
        compose.waitForIdle()
        assertTrue("the bar still shows the user", exists("profileCompactHeader"))
        assertEquals("the tabs still right under the bar", bounds("profileCompactHeader").bottom, bounds("profileTabs").top, 1f)
    }

    /** Review of #3734: another account's wallet taller than the screen is not cut to the screen's height. */
    @Test
    @Config(qualifiers = "w640dp-h240dp")
    fun aWalletTallerThanTheScreenKeepsItsWholeHeight() {
        launch(AppScreen.Profile("alice", "wallet"))
        waitFor("profileList")
        compose.waitUntil(15_000) {
            runCatching { compose.onNodeWithTag("profileList").performScrollToNode(hasTestTag("profileWallet")) }.isSuccess
        }
        waitFor("walletLine:Savings")
        // to the end of the profile: every wallet line can be scrolled into view
        repeat(6) {
            compose.onNodeWithTag("profileList").performTouchInput { swipeUp(durationMillis = 400) }
            compose.mainClock.advanceTimeBy(500); idleMain()
        }
        compose.waitForIdle()
        val lines = compose.onAllNodes(hasTestTagPrefix("walletLine:"), useUnmergedTree = true).fetchSemanticsNodes()
        assertTrue("a wallet of several lines", lines.size >= 3)
        val end = lines.maxOf { it.positionInRoot.y + it.size.height }
        val list = bounds("profileList")
        val squashed = lines.filter { it.size.height < 10 }.map { it.config.getOrElseNullable(androidx.compose.ui.semantics.SemanticsProperties.TestTag) { null } }
        assertTrue("no wallet line squashed to the screen's height: $squashed", squashed.isEmpty())
        assertTrue("the last wallet line reachable: it ends at $end, the list at ${list.bottom}", end <= list.bottom + 1f)
    }

    private fun hasTestTagPrefix(prefix: String) = androidx.compose.ui.test.SemanticsMatcher("tag starts with $prefix") {
        it.config.getOrElseNullable(androidx.compose.ui.semantics.SemanticsProperties.TestTag) { null }?.startsWith(prefix) == true
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp")
    fun aScrolledProfileIsKeptAfterAPostAndBackAndATabSwitchKeepsTheTabsPinned() {
        node.postCount = 30
        launch(AppScreen.Profile("alice"))
        waitFor("card:alice/blog-one")
        compose.onNodeWithTag("profileList").performScrollToKey("blog:alice/blog-12")
        waitFor("profileCompactHeader")
        compose.runOnIdle { navigator.push(AppScreen.Post("alice", "blog-one")) }
        compose.await("profile covered") { idleMain(); !exists("profileCompactHeader") }
        compose.runOnIdle { navigator.pop() }
        waitFor("profileCompactHeader")
        compose.waitForIdle()
        assertFalse("kept in the stack entry", exists("profileSummary"))
        // another tab: it starts at its top, the summary still away and the tabs pinned under the bar (#3734)
        compose.onNodeWithTag("tab:posts").performClick()
        repeat(2) { compose.mainClock.advanceTimeBy(500); idleMain() }
        compose.waitForIdle()
        assertTrue(exists("profileCompactHeader"))
        assertFalse(exists("profileSummary"))
        assertEquals("the tabs right under the bar", bounds("profileCompactHeader").bottom, bounds("profileTabs").top, 1f)
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp")
    fun aPhoneSizedOpenSummaryShowsCountsAndBarsWithoutScrollingInside() {
        launch(AppScreen.Profile("alice"))
        waitFor("manaBars")
        compose.waitForIdle()
        val bars = compose.onNodeWithTag("manaBars").fetchSemanticsNode().boundsInRoot
        val followers = compose.onNodeWithTag("followers").fetchSemanticsNode().boundsInRoot
        val tabs = compose.onNodeWithTag("profileTabs").fetchSemanticsNode().boundsInRoot
        assertTrue("bars $bars above the tabs $tabs", bars.bottom <= tabs.top + 1f)
        assertTrue(followers.bottom <= tabs.top)
    }

    /**
     * Issue #3772: a profile in the pane beside a list (a tablet held sideways) lays its waves out for the pane's width,
     * not the window's, and asks the image proxy for a size that fits it.
     */
    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun aProfileInThePaneLaysItsWavesOutForThePanesWidth() {
        val requested = java.util.Collections.synchronizedList(mutableListOf<String>())
        SingletonImageLoader.setUnsafe { ctx ->
            ImageLoader.Builder(ctx).components {
                add(object : Interceptor {
                    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
                        requested += chain.request.data.toString()
                        return ErrorResult(null, chain.request, IllegalStateException("no network in tests"))
                    }
                })
            }.build()
        }
        env.waves.api = com.ecency.core.api.waves.WavesApi(com.ecency.core.auth.AuthHttp { request ->
            com.ecency.core.api.rpc.HttpResult(
                200,
                if ("author=alice" in request.url && "cursor=" !in request.url) {
                    """[{"id":1,"author":"alice","permlink":"wave-own","title":"","body":"A wave\n\n![](https://files.peakd.com/file/peakd-hive/alice/photo.jpg)","json_metadata":{"app":"ecency/4.0.0-mobile"},
                       "timestamp":"2026-10-06T11:00:00+00:00","pending_payout_value":"0.100 HBD","net_votes":1,"children":0,"host":"ecency.waves","_cursor":"c1"}]"""
                } else {
                    "[]"
                },
            )
        })
        node.signIn()
        // a post the list opened, then its author: both in the pane
        launch(AppScreen.Post("alice", "trending-one"), AppScreen.Profile("alice"))
        compose.await("the profile in the pane") { navigator.state.pane.lastOrNull()?.screen == AppScreen.Profile("alice") }
        waitFor("profileSummary")
        waitBelowSummary("tab:waves")
        compose.onNodeWithTag("tab:waves").performClick()
        compose.await("the wave") { idleMain(); runCatching { compose.onNodeWithTag("profileList").performScrollToKey("waves:alice/wave-own") }.isSuccess }
        waitFor("wave:alice/wave-own")
        compose.waitForIdle()
        val pane = compose.onNodeWithTag("detailPane", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val body = compose.onAllNodes(hasTestTag("wave:body"), useUnmergedTree = true).fetchSemanticsNodes().first().boundsInRoot
        assertTrue("the wave's body ($body) within the pane ($pane)", body.width <= pane.width)
        compose.await("the wave's image asked for") { requested.any { "width=" in it } }
        val widths = requested.filter { "width=" in it }.map { it.substringAfter("width=").takeWhile(Char::isDigit).toInt() }
        // the body is the pane's column less the row's insets (well under 800 px here): the 800 entry at most, never the
        // window's 1280
        assertTrue("image sizes $widths for a pane ${pane.width} px wide", widths.isNotEmpty() && widths.all { it <= 800 })
    }

    @Test
    fun theWavesTabListsTheAuthorsWaves() {
        val asked = java.util.Collections.synchronizedList(mutableListOf<String>())
        env.waves.api = com.ecency.core.api.waves.WavesApi(com.ecency.core.auth.AuthHttp { request ->
            asked += request.url
            com.ecency.core.api.rpc.HttpResult(
                200,
                if ("author=alice" in request.url && "cursor=" !in request.url) {
                    """[{"id":1,"author":"alice","permlink":"wave-own","title":"","body":"A wave on my profile","json_metadata":{"app":"ecency/4.0.0-mobile"},
                       "timestamp":"2026-10-06T11:00:00+00:00","pending_payout_value":"0.100 HBD","net_votes":1,"children":0,"host":"ecency.waves","_cursor":"c1"}]"""
                } else {
                    "[]"
                },
            )
        })
        node.signIn()
        launch(AppScreen.Profile("alice"))
        waitFor("profileSummary")
        waitBelowSummary("tab:waves")
        compose.onNodeWithTag("tab:waves").performClick()
        compose.await("runCatching { compose.onNodeWithTag(\"profileList\").performScrollToKey(\"waves:alice/wave...") { idleMain(); runCatching { compose.onNodeWithTag("profileList").performScrollToKey("waves:alice/wave-own") }.isSuccess }
        waitFor("wave:alice/wave-own")
        assertFalse(exists("placeholderTab"))
        // RN: the author filter alone, no observer (a mute of theirs must not blank their own profile)
        assertEquals("https://ecency.com/private-api/waves/feed?limit=20&author=alice", asked.first { "/waves/feed" in it })
        assertTrue(asked.none { "promoted" in it })
    }

    @Test
    fun followBroadcastsAndFlipsTheButton() {
        node.signIn()
        launch(AppScreen.Profile("alice"))
        waitFor("follow")
        compose.onNodeWithTag("follow", useUnmergedTree = true).assertTextContains("Follow")
        compose.onNodeWithTag("follow").performClick()
        compose.await("node.broadcasts().isNotEmpty()") { idleMain(); node.broadcasts().isNotEmpty() }
        compose.await("hasTextNode(\"Unfollow\")") { idleMain(); hasTextNode("Unfollow") }
        assertTrue(node.broadcasts().single().contains("""\"what\":[\"blog\"]"""))
    }

    @Test
    fun reportAsksThenMutesAndShowsTheMutedView() {
        node.signIn()
        launch(AppScreen.Profile("alice"))
        waitFor("profileMenu")
        compose.onNodeWithTag("profileMenu").performClick()
        waitFor("menu:REPORT")
        compose.onNodeWithTag("menu:REPORT").performClick()
        waitFor("confirmReport")
        assertTrue(hasTextNode("Are you sure you want report?"))
        compose.onNodeWithTag("confirmReport").performClick()
        compose.await("runCatching { compose.onNodeWithTag(\"profileList\").performScrollToKey(\"muted\") }.isSuccess") { idleMain(); runCatching { compose.onNodeWithTag("profileList").performScrollToKey("muted") }.isSuccess }
        waitFor("mutedView")
        assertEquals(1, node.privateCalls("report").size)
        assertTrue(node.broadcasts().single().contains("""\"what\":[\"ignore\"]"""))
    }

    /** Owner request: Delegate RC from the menu, typed in billions, confirmed, signed with the posting key of a posting-key account. */
    @Test
    fun delegateRcFromTheMenuSendsTheAmountInRc() {
        node.signIn()
        launch(AppScreen.Profile("alice"))
        waitFor("profileMenu")
        compose.onNodeWithTag("profileMenu").performClick()
        waitFor("menu:DELEGATE_RC")
        compose.onNodeWithTag("menu:DELEGATE_RC").performClick()
        waitFor("rcDelegateAvailable")
        compose.onNodeWithTag("rcDelegateAvailable", useUnmergedTree = true).assertTextContains("50 billion RC", substring = true)
        compose.onNodeWithTag("rcDelegateAmount").performTextInput("4")
        waitFor("rcDelegateProblem")
        compose.onNodeWithTag("rcDelegateReview").assertIsNotEnabled()
        compose.onNodeWithTag("rcDelegateAmount").performTextClearance()
        compose.onNodeWithTag("rcDelegateAmount").performTextInput("12.5")
        compose.await("the amount is accepted") { idleMain(); !exists("rcDelegateProblem") }
        compose.onNodeWithTag("rcDelegateReview").performClick()
        waitFor("rcDelegateConfirm")
        assertTrue(node.broadcasts().isEmpty())
        compose.onNodeWithTag("rcDelegateConfirm").performClick()
        compose.await("broadcast") { idleMain(); node.broadcasts().isNotEmpty() }
        val sent = node.broadcasts().single()
        assertTrue(sent, sent.contains("""\"delegate_rc\",{\"from\":\"tester\",\"delegatees\":[\"alice\"],\"max_rc\":12500000000}"""))
        assertTrue(sent, sent.contains(""""required_posting_auths":["tester"]"""))
    }

    /** Review fix: on a short window at the largest text the sheet scrolls, so Delegate stays reachable. */
    @Test
    @Config(qualifiers = "w320dp-h480dp")
    fun theRcSheetScrollsToItsButtonOnASmallWindowAtLargeText() {
        node.signIn()
        launchAt(2f, AppScreen.Profile("alice"))
        waitFor("profileMenu")
        compose.onNodeWithTag("profileMenu").performClick()
        waitFor("menu:DELEGATE_RC")
        compose.onNodeWithTag("menu:DELEGATE_RC").performClick()
        waitFor("rcDelegateAvailable")
        compose.onNodeWithTag("rcDelegateReview").performScrollTo().assertIsDisplayed()
    }

    /** RN CommentView (the profile's Comments tab rows): a signed in reader gets the gift beside the row. */
    @Test
    fun aCommentRowOfTheCommentsTabOffersTheTipSheet() {
        node.signIn()
        launch(AppScreen.Profile("alice"))
        waitBelowSummary("tab:comments")
        compose.onNodeWithTag("tab:comments").performScrollTo().performClick()
        compose.await("scroll to the comment") { idleMain(); runCatching { compose.onNodeWithTag("profileList").performScrollToKey("comments:alice/re-one") }.isSuccess }
        waitFor("comment:alice/re-one")
        val tip = hasTestTag("tip") and androidx.compose.ui.test.hasAnyAncestor(hasTestTag("comment:alice/re-one"))
        compose.await("tip button in the row") { idleMain(); compose.onAllNodes(tip, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(tip, useUnmergedTree = true).performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        waitFor("tipSheet")
    }

    /**
     * RN commentsTabContent draws the Comments and Replies tabs with the post screen's Comment (RN CommentView): the
     * vote button with the payout, the voters, the replies, the options and the gift on every row. The vote goes
     * through the app's one vote path (the weight sheet, then the broadcast).
     */
    @Test
    fun aCommentRowOfTheCommentsTabVotesLikeAnyCard() {
        node.signIn()
        launch(AppScreen.Profile("alice"))
        waitBelowSummary("tab:comments")
        compose.onNodeWithTag("tab:comments").performScrollTo().performClick()
        compose.await("scroll to the comment") { idleMain(); runCatching { compose.onNodeWithTag("profileList").performScrollToKey("comments:alice/re-one") }.isSuccess }
        waitFor("comment:alice/re-one")
        val inRow = androidx.compose.ui.test.hasAnyAncestor(hasTestTag("comment:alice/re-one"))
        for (tag in listOf("vote", "payout", "voters", "postComments", "options")) {
            assertTrue("the comment row has $tag", compose.onAllNodes(hasTestTag(tag) and inRow, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        }
        compose.onAllNodes(hasTestTag("vote") and inRow, useUnmergedTree = true)[0].performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        waitFor("voteSheet")
        compose.onNodeWithTag("voteSubmit").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        compose.await("the vote on the comment is broadcast") {
            idleMain()
            node.broadcasts().any { it.contains("\"vote\"") && it.contains("re-one") }
        }
    }

    /**
     * Review fix: the commenter's name may grow into all the free width of the header before it ellipsizes (as
     * PostHeader), up to the age and the options button; a weighted spacer beside it took half of that width.
     * Robolectric's fonts are a pixel or so per character, so this checks the width offered to the name, not the cut.
     */
    @Test
    fun theCommenterNameMayUseAllTheFreeWidthOfTheHeader() {
        node.signIn()
        launch(AppScreen.Profile("alice"))
        waitBelowSummary("tab:comments")
        compose.onNodeWithTag("tab:comments").performScrollTo().performClick()
        compose.await("scroll to the comment") { idleMain(); runCatching { compose.onNodeWithTag("profileList").performScrollToKey("comments:alice/re-one") }.isSuccess }
        waitFor("comment:alice/re-one")
        val inRow = androidx.compose.ui.test.hasAnyAncestor(hasTestTag("comment:alice/re-one"))
        val name = compose.onNode(hasTestTag("commentAuthor") and inRow, useUnmergedTree = true).fetchSemanticsNode()
        val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        name.config[androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
        val offered = layouts.single().layoutInput.constraints.maxWidth
        val age = compose.onNode(hasTestTag("commentAge") and inRow, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val options = compose.onNode(hasTestTag("options") and inRow, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertEquals("the name may reach the age beside the options button", options.left, name.boundsInRoot.left + offered + age.width, 1f)
    }

    /**
     * RN CommentView hides a muted comment's body until revealed (hideContent); the row shows the cards' muted hint
     * (the reason and "Tap to reveal"), and the reveal is the cards' one (`env.mutedReveals`, this session).
     */
    @Test
    fun aMutedCommentRowHidesItsTextUntilRevealed() {
        node.signIn()
        launch(AppScreen.Profile("alice"))
        waitBelowSummary("tab:comments")
        compose.onNodeWithTag("tab:comments").performScrollTo().performClick()
        compose.await("scroll to the muted comment") { idleMain(); runCatching { compose.onNodeWithTag("profileList").performScrollToKey("comments:alice/re-gray") }.isSuccess }
        waitFor("comment:alice/re-gray")
        val muted = androidx.compose.ui.test.hasAnyAncestor(hasTestTag("comment:alice/re-gray"))
        val plain = androidx.compose.ui.test.hasAnyAncestor(hasTestTag("comment:alice/re-one"))
        fun inRow(m: androidx.compose.ui.test.SemanticsMatcher, row: androidx.compose.ui.test.SemanticsMatcher) = compose.onAllNodes(m and row, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        assertTrue("the muted row shows the hint", inRow(hasTestTag("mutedHint"), muted))
        assertTrue("with Tap to reveal", inRow(androidx.compose.ui.test.hasText(com.ecency.core.app.MutedReveals.REVEAL, substring = true), muted))
        assertFalse("and not the comment's text", inRow(androidx.compose.ui.test.hasText("Body of re-gray", substring = true), muted))
        assertFalse("a comment that is not muted has no hint", inRow(hasTestTag("mutedHint"), plain))
        val spoken = compose.onNode(hasTestTag("mutedHint") and muted).fetchSemanticsNode().config
            .getOrElse(androidx.compose.ui.semantics.SemanticsProperties.Text) { emptyList() }.map { it.text }
        assertTrue("TalkBack reads the reason, not the \"!\" badge: $spoken", spoken.isNotEmpty() && spoken.none { it == "!" })
        compose.onNode(hasTestTag("mutedHint") and muted, useUnmergedTree = true).performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        compose.await("the text shows once revealed") { idleMain(); inRow(androidx.compose.ui.test.hasText("Body of re-gray", substring = true), muted) }
        assertFalse(inRow(hasTestTag("mutedHint"), muted))
        assertTrue("the cards' reveal", env.mutedReveals.isRevealed(com.ecency.core.api.model.PostKey("alice", "re-gray")))
    }

    private fun toggleInSheet(key: String) =
        compose.onAllNodes(androidx.compose.ui.test.isToggleable() and androidx.compose.ui.test.hasAnyAncestor(hasTestTag("filter:$key")), useUnmergedTree = true)[0]
            .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)

    /**
     * #3783, RN feedTabBar on a profile (customiseFiltersModal, pageType `profile`): another account's tab row ends in the
     * customise button; checking Wallet and applying shows that account's wallet as a tab, and the next profile has it too.
     */
    @Test
    fun anotherAccountsTabsAreCustomisedWithTheWalletAmongThem() {
        node.signIn()
        launch(AppScreen.Profile("alice"))
        waitBelowSummary("profileCustomise")
        assertFalse("no wallet tab before", exists("tab:wallet"))
        compose.onNodeWithTag("profileCustomise").performClick()
        waitFor("customiseSheet")
        compose.waitForIdle()
        toggleInSheet("wallet")
        compose.onNodeWithTag("applyFilters").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        compose.await("the sheet closed") { idleMain(); !exists("customiseSheet") }
        waitBelowSummary("tab:wallet")
        // five tabs scroll on a narrow phone: the new last one is reached by the row's scroll
        compose.onNodeWithTag("tab:wallet").performScrollTo().performClick()
        compose.await("the wallet") {
            idleMain()
            runCatching { compose.onNodeWithTag("profileList").performScrollToNode(hasTestTag("profileWallet")) }.isSuccess
        }
        waitFor("walletLine:Savings")
        assertEquals("wallet should be saved with the defaults (the recap tab among them, #3811)", "blog,posts,waves,comments,recap,wallet", env.prefs.getString("customTabs.profileTabs"))
        // a profile opened again (a new model) reads the choice: the fixture knows one other account
        compose.runOnUiThread { navigator.pop(); navigator.push(AppScreen.Profile("alice")) }
        compose.await("a fresh profile") { idleMain(); exists("profileSummary") }
        waitBelowSummary("tab:wallet")
    }

    /** #3783: next to the "+", four tabs still show their whole labels on a phone (one was cut to "Comment"). */
    @Test
    @Config(qualifiers = "w411dp-h891dp")
    // real text measurement: the default graphics mode lays text out at no width
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun theTabLabelsBesideTheCustomiseButtonAreWhole() = tabLabelsAreWhole(1f)

    /**
     * Review (#3783): at large text the four tabs no longer fit beside the "+": the row scrolls, as the feed's does,
     * and no label is cut (before: each ended in an ellipsis with no way to read it).
     */
    @Test
    @Config(qualifiers = "w360dp-h800dp")
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun theTabLabelsAreWholeAtLargeText() = tabLabelsAreWhole(2f)

    /**
     * Review (#3783): a link's tab at the end of a scrolling row is scrolled into view (before: the row started at
     * Blog and the selected Wallet tab was out of sight).
     */
    @Test
    @Config(qualifiers = "w360dp-h800dp")
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun aLinkedTabAtTheEndOfTheRowIsScrolledIntoView() = linkedTabInView()

    /** Review (#3783): the same right to left, where the row scrolls from the right edge (before: it scrolled away). */
    @Test
    @Config(qualifiers = "w360dp-h800dp")
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun aLinkedTabAtTheEndOfTheRowIsScrolledIntoViewRightToLeft() {
        // the app's language sets the layout direction (AppLanguageRoot)
        com.ecency.core.l10n.L10n.setLanguage("ar-SA")
        try {
            assertTrue(com.ecency.core.l10n.L10n.isRtl(com.ecency.core.l10n.L10n.language.value))
            linkedTabInView()
        } finally {
            com.ecency.core.l10n.L10n.setLanguage(com.ecency.core.l10n.L10n.SOURCE)
        }
    }

    private fun linkedTabInView() {
        node.signIn()
        com.ecency.core.app.ProfileTabs.save(env.prefs, com.ecency.core.app.ProfileTab.entries.filter { it.key != "replies" })
        launch(AppScreen.Profile("alice", "wallet"))
        waitBelowSummary("tab:wallet")
        compose.await("the row scrolled to the wallet") {
            idleMain()
            val tab = compose.onNodeWithTag("tab:wallet").fetchSemanticsNode()
            // bounds in the root are clipped by the scrolling row: the whole tab shows only once it is scrolled to
            tab.boundsInRoot.width >= tab.size.width - 1f
        }
    }

    private fun tabLabelsAreWhole(fontScale: Float) {
        node.signIn()
        launchAt(fontScale, AppScreen.Profile("alice"))
        waitBelowSummary("profileCustomise")
        for (key in listOf("blog", "posts", "waves", "comments")) {
            val label = compose.onAllNodes(androidx.compose.ui.test.hasAnyAncestor(hasTestTag("tab:$key")), useUnmergedTree = true)
                .fetchSemanticsNodes().first { androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult in it.config }
            val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            label.config[androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
            val l = layouts.single()
            // the whole label on its one line, not ellipsized (hasVisualOverflow trips on sub-pixel rounding here)
            assertFalse("the $key label is ellipsized", l.isLineEllipsized(0))
            assertEquals("the $key label is cut", l.layoutInput.text.length, l.getLineEnd(0, visibleEnd = true))
        }
    }

    /** Review (#3783): signed out, the "+" asks for the login, as the home feed's does (RN `showLoginAlert`). */
    @Test
    fun signedOutTheCustomiseButtonAsksForTheLogin() {
        launch(AppScreen.Profile("alice"))
        waitBelowSummary("profileCustomise")
        compose.onNodeWithTag("profileCustomise").performClick()
        compose.await("the login") { idleMain(); navigator.screens.last() == AppScreen.Login }
        assertFalse(exists("customiseSheet"))
    }

    /** Review (#3783): a link's tab is for the visit: the sheet opened there starts from the reader's saved choice. */
    @Test
    fun theSheetOnALinkedProfileStartsFromTheSavedChoice() {
        node.signIn()
        launch(AppScreen.Profile("alice", "wallet"))
        waitBelowSummary("tab:wallet")
        compose.onNodeWithTag("profileCustomise").performClick()
        waitFor("customiseSheet")
        compose.waitForIdle()
        fun checked(key: String) = compose.onAllNodes(androidx.compose.ui.test.isToggleable() and androidx.compose.ui.test.hasAnyAncestor(hasTestTag("filter:$key")), useUnmergedTree = true)[0]
            .fetchSemanticsNode().config.let { c ->
                val state = androidx.compose.ui.semantics.SemanticsProperties.ToggleableState
                state in c && c[state] == androidx.compose.ui.state.ToggleableState.On
            }
        assertFalse("the link's Wallet is not a saved choice", checked("wallet"))
        assertTrue("the saved Comments is", checked("comments"))
    }

    /**
     * Review (#3783): a pull on another account's Wallet tab keeps the refresh indicator until the wallet was read
     * again (before: it went away at once, the read still running).
     */
    @Test
    fun aPullOnTheWalletTabKeepsTheIndicatorUntilTheWalletIsRead() {
        node.signIn()
        launch(AppScreen.Profile("alice", "wallet"))
        waitBelowSummary("profileWallet")
        waitFor("walletLine:Savings")
        val hold = kotlinx.coroutines.CompletableDeferred<Unit>()
        node.holdGlobals = hold
        compose.onNodeWithTag("profileList").performTouchInput { swipeDown(startY = top + 10f, endY = bottom, durationMillis = 400) }
        compose.await("the indicator while the wallet is read") { idleMain(); exists("refreshing") }
        hold.complete(Unit)
        compose.await("the indicator gone once it was read") { idleMain(); !exists("refreshing") }
    }

    /** Review (#3783): the customise sheet keeps a choice not yet applied when the activity is recreated (a rotation). */
    @Test
    fun theSheetKeepsAnUnfinishedChoiceAcrossARotation() {
        val restore = androidx.compose.ui.test.junit4.StateRestorationTester(compose)
        restore.setContent {
            androidx.compose.runtime.CompositionLocalProvider(com.ecency.app.ui.LocalEcencyColors provides com.ecency.app.ui.EcencyColors.Light) {
                com.ecency.app.ui.CustomiseTabsSheet(
                    saved = com.ecency.core.app.ProfileTab.defaults(false), all = com.ecency.core.app.ProfileTab.entries.toList(),
                    label = { it.label }, key = { it.key }, onApply = { null }, onDismiss = {},
                )
            }
        }
        waitFor("customiseSheet")
        toggleInSheet("wallet")
        // saved right after the tap, before any effect runs (review: a copy made later could miss it)
        restore.emulateSavedInstanceStateRestore()
        waitFor("customiseSheet")
        assertTrue("still checked after the restore", checkedInSheet("wallet"))
    }

    private fun checkedInSheet(key: String) = compose.onAllNodes(androidx.compose.ui.test.isToggleable() and androidx.compose.ui.test.hasAnyAncestor(hasTestTag("filter:$key")), useUnmergedTree = true)[0]
        .fetchSemanticsNode().config.let { c ->
            val state = androidx.compose.ui.semantics.SemanticsProperties.ToggleableState
            state in c && c[state] == androidx.compose.ui.state.ToggleableState.On
        }

    /** The own profile is not customised (#3783): its wallet is the app's Wallet tab. */
    @Test
    fun theOwnProfileHasNoCustomiseButton() {
        node.signIn()
        launch(AppScreen.Profile("tester"))
        waitBelowSummary("tab:replies")
        assertFalse(exists("profileCustomise"))
    }

    /** The own Replies tab draws the same full comment rows (RN commentsTabContent, type "replies"). */
    @Test
    fun aRowOfTheOwnRepliesTabHasTheCardActions() {
        node.signIn()
        launch(AppScreen.Profile("tester"))
        waitBelowSummary("tab:replies")
        compose.onNodeWithTag("tab:replies").performClick()
        compose.await("scroll to the reply") { idleMain(); runCatching { compose.onNodeWithTag("profileList").performScrollToKey("replies:tester/replies-one") }.isSuccess }
        waitFor("comment:tester/replies-one")
        val inRow = androidx.compose.ui.test.hasAnyAncestor(hasTestTag("comment:tester/replies-one"))
        for (tag in listOf("vote", "payout", "voters", "postComments", "options")) {
            assertTrue("the reply row has $tag", compose.onAllNodes(hasTestTag(tag) and inRow, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        }
    }

    @Test
    fun signedOutProfileHasNoActions() {
        launch(AppScreen.Profile("alice"))
        waitFor("profileSummary")
        assertFalse(exists("follow"))
        assertFalse(exists("profileMenu"))
        assertFalse(exists("editProfile"))
    }

    @Test
    fun followersOpenTheListAndSearchFilters() {
        launch(AppScreen.Profile("alice"))
        waitFor("followers")
        // the summary scrolls with the list on a small screen
        compose.onNodeWithTag("followers").performScrollTo().performClick()
        waitFor("user:carol")
        assertTrue(hasTextNode("Followers (1234)"))
        compose.onNodeWithTag("searchToggle").performClick()
        assertFalse(compose.mayCorrect("followsSearch"))
        compose.onNodeWithTag("followsSearch").performTextInput("CAR")
        compose.await("!exists(\"user:bob\")") { idleMain(); !exists("user:bob") }
        assertTrue(exists("user:carol"))
        compose.onNodeWithTag("user:carol").performClick()
        compose.await("navigator.screens.last() == AppScreen.Profile(\"carol\")") { idleMain(); navigator.screens.last() == AppScreen.Profile("carol") }
    }

    @Test
    fun theAvatarAndCoverOfferRnsImageSources() {
        node.signIn()
        launch(AppScreen.Profile("tester"))
        waitFor("editProfile")
        compose.onNodeWithTag("editProfile").performClick()
        waitFor("editAvatar")
        // the pen badge is outside the avatar's circle clip: its far corner pokes past the circle and is still
        // drawn (it was a child of the clipped avatar and lost that corner)
        val circle = compose.onNodeWithTag("editAvatarCircle", useUnmergedTree = true).fetchSemanticsNode()
        val badgeNode = compose.onNodeWithTag("editAvatarBadge", useUnmergedTree = true).fetchSemanticsNode()
        var up = badgeNode.parent
        while (up != null) { assertFalse("the badge is not inside the clipped circle", up.id == circle.id); up = up.parent }
        val a = circle.boundsInRoot
        val b = badgeNode.boundsInRoot
        assertEquals(32f * compose.density.density, b.width, 1f)
        val r = a.width / 2
        val dx = b.right - a.center.x
        val dy = b.bottom - a.center.y
        assertTrue("the badge reaches past the circle", dx * dx + dy * dy > r * r)
        compose.onNodeWithTag("editAvatar").performClick()
        waitFor("source:GALLERY")
        // RN OptionsModal: gallery, camera and (Android) files, plus the native link entry
        for (tag in listOf("source:CAMERA", "source:FILES", "source:link")) assertTrue(tag, exists(tag))
        assertTrue(hasTextNode(com.ecency.core.app.ProfileEditCopy.OPEN_GALLERY))
        // the chooser sheet: each route says what it does, Cancel closes it without opening anything
        assertTrue(exists("mediaSourceSheet"))
        for (source in com.ecency.core.app.MediaSourceMenus.profileImage(camera = true)) assertTrue(source.source.name, hasTextNode(source.source.subtitle))
        // a click through semantics: sheet rows can sit outside Robolectric's touch bounds
        compose.onNodeWithTag("mediaSourceCancel").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        compose.await("the sheet closed") { idleMain(); !exists("mediaSourceSheet") }
        assertFalse(exists("imageUploading"))
    }

    private fun chooseTheCameraFor(image: String) {
        compose.onNodeWithTag(image).performClick()
        waitFor("source:CAMERA")
        compose.onNodeWithTag("source:CAMERA").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        compose.await("the sheet closed") { idleMain(); !exists("mediaSourceSheet") }
    }

    /** Asks for a photo of the camera on Edit profile and answers the system's question; the actions started after it. */
    private fun aProfilePhotoWith(answer: Int): List<String?> {
        node.signIn()
        launch(AppScreen.ProfileEdit)
        waitFor("editAvatar")
        val activity = org.robolectric.Shadows.shadowOf(compose.activity)
        chooseTheCameraFor("editAvatar")
        compose.await("asked for the camera") { idleMain(); activity.lastRequestedPermission != null }
        val asked = activity.lastRequestedPermission!!
        assertEquals(listOf(android.Manifest.permission.CAMERA), asked.requestedPermissions.toList())
        val before = generateSequence { activity.nextStartedActivity }.map { it.action }.toList()
        assertFalse("the camera waits for the answer: $before", android.provider.MediaStore.ACTION_IMAGE_CAPTURE in before)
        compose.runOnUiThread { compose.activity.onRequestPermissionsResult(asked.requestCode, asked.requestedPermissions, intArrayOf(answer)) }
        val started = mutableListOf<String?>()
        compose.await("the answer was taken") {
            idleMain()
            generateSequence { activity.nextStartedActivity }.forEach { started += it.action }
            started.isNotEmpty() || env.ui.state.value.toast != null
        }
        return started
    }

    /** The app declares the camera for the scanner, so Android opens the camera app for it only once it is allowed. */
    @Test
    fun aProfilePhotoAsksForTheCameraAndOpensIt() {
        val started = aProfilePhotoWith(android.content.pm.PackageManager.PERMISSION_GRANTED)
        assertEquals(listOf<String?>(android.provider.MediaStore.ACTION_IMAGE_CAPTURE), started)
    }

    @Test
    fun aRefusedCameraIsSaidOnEditProfile() {
        assertEquals(emptyList<String?>(), aProfilePhotoWith(android.content.pm.PackageManager.PERMISSION_DENIED))
        assertEquals(com.ecency.core.app.QrScanModel.PERMISSION_MESSAGE, env.ui.state.value.toast?.text)
    }

    @Test
    fun aProfilePhotoWithoutACameraAppSaysSo() {
        val app = org.robolectric.Shadows.shadowOf(androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>())
        app.grantPermissions(android.Manifest.permission.CAMERA)
        app.checkActivities(true)
        node.signIn()
        launch(AppScreen.ProfileEdit)
        waitFor("editAvatar")
        chooseTheCameraFor("editAvatar")
        compose.await("the failure is said") { idleMain(); env.ui.state.value.toast?.text == com.ecency.core.app.UiCopy.SOMETHING_WRONG }
    }

    /**
     * The window resizes for the keyboard (adjustResize, no system pan): the last field of the form, focused, and the
     * save button stay above the keyboard.
     */
    @Test
    @Config(qualifiers = "w360dp-h640dp")
    fun theFocusedProfileFieldAndSaveStayAboveTheKeyboard() {
        node.signIn()
        launch(AppScreen.Profile("tester"))
        waitFor("editProfile")
        compose.onNodeWithTag("editProfile").performClick()
        waitFor("field:NAME")
        // scrolled to: the last field comes in at the bottom of the screen
        compose.onNode(androidx.compose.ui.test.hasScrollAction() and androidx.compose.ui.test.hasAnyDescendant(hasTestTag("field:NAME")))
            .performScrollToNode(hasTestTag("field:WEBSITE"))
        compose.waitForIdle()
        val window = compose.activity.window.decorView.height.toFloat()
        val keyboard = (300 * compose.density.density).toInt()
        fun bounds(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInWindow
        compose.onNodeWithTag("field:WEBSITE").performClick()
        compose.onNodeWithTag("field:WEBSITE").performTextInput("x")
        waitFor("saveProfile")
        assertTrue("the field starts where the keyboard will be: ${bounds("field:WEBSITE")}", bounds("field:WEBSITE").bottom > window - keyboard)
        compose.runOnUiThread {
            val insets = androidx.core.view.WindowInsetsCompat.Builder()
                .setInsets(androidx.core.view.WindowInsetsCompat.Type.ime(), androidx.core.graphics.Insets.of(0, 0, 0, keyboard))
                .setVisible(androidx.core.view.WindowInsetsCompat.Type.ime(), true)
                .build()
            androidx.core.view.ViewCompat.dispatchApplyWindowInsets(compose.activity.window.decorView, insets)
        }
        compose.await("the field above the keyboard") { idleMain(); bounds("field:WEBSITE").let { it.bottom <= window - keyboard + 1f && it.height > 1f } }
        assertTrue("save above the keyboard: ${bounds("saveProfile")}", bounds("saveProfile").bottom <= window - keyboard + 1f)
    }

    /** Tester report (the reblog button, same pattern): Save sat on three-button navigation with the keyboard down. */
    @Test
    @Config(qualifiers = "w360dp-h800dp")
    fun profileEditSaveSitsAboveTheNavigationBar() {
        node.signIn()
        launch(AppScreen.Profile("tester"))
        waitFor("editProfile")
        compose.onNodeWithTag("editProfile").performClick()
        waitFor("field:NAME")
        compose.onNodeWithTag("field:NAME").performTextInput("x")
        waitFor("saveProfile")
        val navBar = 126
        compose.runOnUiThread {
            val insets = androidx.core.view.WindowInsetsCompat.Builder()
                .setInsets(androidx.core.view.WindowInsetsCompat.Type.navigationBars(), androidx.core.graphics.Insets.of(0, 0, 0, navBar))
                .setVisible(androidx.core.view.WindowInsetsCompat.Type.navigationBars(), true).build()
            androidx.core.view.ViewCompat.dispatchApplyWindowInsets(compose.activity.findViewById<android.view.ViewGroup>(android.R.id.content).getChildAt(0), insets)
        }
        compose.waitForIdle()
        val window = compose.activity.window.decorView.height.toFloat()
        val save = compose.onNodeWithTag("saveProfile", useUnmergedTree = true).fetchSemanticsNode().boundsInWindow
        val margin = 24 * compose.activity.resources.displayMetrics.density
        assertEquals("24 dp above the navigation bar ($save in $window)", window - navBar - margin, save.bottom, 1f)
    }

    @Test
    fun ownProfileEditSavesAccountUpdate2AndCloses() {
        node.signIn()
        launch(AppScreen.Profile("tester"))
        waitFor("editProfile")
        compose.onNodeWithTag("editProfile").performClick()
        waitFor("field:NAME")
        assertFalse(exists("saveProfile"))
        compose.onNodeWithTag("field:NAME").performTextClearance()
        compose.onNodeWithTag("field:NAME").performTextInput("New Name")
        waitFor("saveProfile")
        // #3754: the size hint under the cover picker
        compose.onNodeWithTag("coverHint", useUnmergedTree = true).assertTextEquals("Best size 2,688 × 480 px (at least 1,344 × 240). Keep text and logos in the centre: every screen crops the edges, the sides in narrow boxes such as phones and the profile card, the top and bottom on wider ones such as tablets.")
        // an image link for the cover
        compose.onNodeWithTag("editCover").performClick()
        waitFor("source:link")
        compose.onNodeWithTag("source:link").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        waitFor("imageUrl")
        compose.onNodeWithTag("imageUrl").performTextInput("https://img.example/cover.png")
        compose.onNodeWithTag("imageUrlOk").performClick()
        compose.onNodeWithTag("saveProfile").performClick()
        compose.await("node.broadcasts().isNotEmpty()") { idleMain(); node.broadcasts().isNotEmpty() }
        compose.await("navigator.screens.last() == AppScreen.Profile(\"tester\")") { idleMain(); navigator.screens.last() == AppScreen.Profile("tester") }
        val tx = node.broadcasts().single()
        assertTrue(tx.contains("account_update2"))
        assertTrue(tx.contains("""\"name\":\"New Name\""""))
        assertTrue(tx.contains("""\"cover_image\":\"https://img.example/cover.png\""""))
        assertTrue(tx.contains("""\"about\":\"Old about\""""))
        compose.await("hasTextNode(\"New Name\")") { idleMain(); hasTextNode("New Name") }
    }

    @Test
    fun bookmarksListAndRemoveAfterConfirm() {
        node.signIn()
        launch(AppScreen.Bookmarks(0))
        waitFor("user:alice")
        assertTrue(hasTextNode("alice/saved"))
        compose.onNodeWithTag("user:alice").performTouchInput { longClick() }
        waitFor("confirmRemove")
        compose.onNodeWithTag("confirmRemove").performClick()
        compose.await("node.privateCalls(\"bookmarks-delete\").isNotEmpty()") { idleMain(); node.privateCalls("bookmarks-delete").isNotEmpty() }
        val body = Json.parseToJsonElement(node.privateCalls("bookmarks-delete").single().body!!).jsonObject
        assertEquals("b1", body["id"]!!.jsonPrimitive.content)
        compose.onNodeWithTag("btab:TAGS").performClick()
        waitFor("tag:photography")
        compose.onNodeWithTag("btab:FAVORITES").performClick()
        waitFor("user:bob")
    }

    @Test
    fun aBookmarkedTagOpensTheTagScreen() {
        node.signIn()
        launch(AppScreen.Bookmarks(2))
        waitFor("tag:photography")
        compose.onNodeWithTag("tag:photography").performClick()
        compose.await("the tag screen") { idleMain(); navigator.top.screen == AppScreen.TagResult("photography") }
    }

    /** The next page did not load: the rows stay, the error stands below them, and Retry asks for that page once. */
    @Test
    fun theNextPageOfBookmarksCanBeAskedForAgain() {
        node.signIn()
        node.moreSaved = true
        node.moreFails = true
        launch(AppScreen.Bookmarks(0))
        for ((tab, path, rows) in listOf(
            Triple("BOOKMARKS", "bookmarks?", "user:alice" to "user:carol"),
            Triple("FAVORITES", "favorites?", "user:bob" to "user:dave"),
            Triple("TAGS", "favorite-tags?", "tag:photography" to "tag:travel"),
        )) {
            node.moreFails = true
            compose.onNodeWithTag("btab:$tab").performClick()
            waitFor("retry")
            assertTrue(exists(rows.first))
            assertEquals(2, node.privateCalls(path).size)
            node.moreFails = false
            compose.onNodeWithTag("retry").performClick()
            waitFor(rows.second)
            assertTrue(exists(rows.first))
            assertFalse(exists("retry"))
            assertEquals(3, node.privateCalls(path).size)
        }
    }

    /** Another tab, or a post opened from the list, and back: the list stands where it was. */
    @Test
    fun theBookmarksKeepTheirPlaceBehindAnotherTabAndAScreen() {
        node.signIn()
        node.bookmarked = List(20) { "saved-${('a' + it)}" }
        launch(AppScreen.Bookmarks(0))
        waitFor("user:saved-a")
        compose.onNodeWithTag("blist:BOOKMARKS").performScrollToIndex(12)
        waitFor("user:saved-m")
        assertFalse(exists("user:saved-a"))
        compose.onNodeWithTag("btab:FAVORITES").performClick()
        waitFor("user:bob")
        compose.onNodeWithTag("btab:BOOKMARKS").performClick()
        waitFor("user:saved-m")
        assertFalse("back at its top after another tab", exists("user:saved-a"))
        compose.runOnUiThread { navigator.push(AppScreen.TagResult("photography")) }
        compose.await("the tag screen") { idleMain(); !exists("bookmarks") }
        compose.runOnUiThread { navigator.pop() }
        waitFor("user:saved-m")
        assertFalse("back at its top after another screen", exists("user:saved-a"))
    }

    @Test
    fun aPullOnTheBookmarksReadsThemAgain() {
        node.signIn()
        launch(AppScreen.Bookmarks(0))
        waitFor("user:alice")
        // the first read held a page less: what is there now shows after the pull
        node.moreSaved = true
        assertEquals(1, node.privateCalls("bookmarks?").size)
        compose.onNodeWithTag("blist:BOOKMARKS").performTouchInput { swipeDown() }
        compose.await("read again") { idleMain(); node.privateCalls("bookmarks?format=wrapped&offset=0&").size == 2 }
        // its next page follows although the end was on screen before and after
        waitFor("user:carol")
        assertTrue(exists("user:alice"))
        compose.await("the indicator is gone") { idleMain(); !exists("refreshing") }
    }

    @Test
    fun bookmarksNeedAnAccount() {
        launch()
        compose.runOnUiThread { navigator.pushGated(AppScreen.Bookmarks(0), loggedIn = false) }
        compose.await("navigator.screens.lastOrNull() == AppScreen.Login") { idleMain(); navigator.screens.lastOrNull() == AppScreen.Login }
    }

    @Test
    fun accountListFiltersAndOpensProfiles() {
        launch(AppScreen.AccountList("Voters", listOf(com.ecency.core.app.AccountListEntry("alice", 1_791_287_000_000L), com.ecency.core.app.AccountListEntry("bob"))))
        waitFor("user:alice")
        assertFalse(compose.mayCorrect("accountSearch"))
        compose.onNodeWithTag("accountSearch").performTextInput("bo")
        compose.await("!exists(\"user:alice\")") { idleMain(); !exists("user:alice") }
        compose.onNodeWithTag("user:bob").performClick()
        compose.await("navigator.screens.last() == AppScreen.Profile(\"bob\")") { idleMain(); navigator.screens.last() == AppScreen.Profile("bob") }
    }

    @Test
    fun anotherAccountsWalletTabShowsItsDetailsReadOnly() {
        launch(AppScreen.Profile("alice", "wallet"))
        waitFor("profileList")
        compose.waitUntil(15_000) {
            runCatching { compose.onNodeWithTag("profileList").performScrollToNode(hasTestTag("profileWallet")) }.isSuccess
        }
        waitFor("walletLine:Hive")
        assertTrue(exists("walletLine:Staked HIVE"))
        assertTrue(exists("walletLine:Savings"))
        assertTrue("read only: no claim button", !exists("claim:HIVE"))
    }

    // owner note 10-29: no gap between the top and the cover (Android shows no app bar while the summary is open)

    private fun bounds(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot

    @Test
    @Config(qualifiers = "w360dp-h640dp")
    fun theCoverStartsAtTheTopOfAnotherProfileAndTheTabsFollowTheSummary() {
        launch(AppScreen.Profile("alice"))
        waitFor("profileSummary")
        val cover = bounds("profileCover")
        assertEquals("the cover $cover at the top of the profile", bounds("profile").top, cover.top, 0.5f)
        assertEquals("the tabs right under the summary", bounds("profileSummary").bottom, bounds("profileTabs").top, 0.5f)
    }

    @Test
    fun theCoverStartsAtTheTopOfTheOwnProfileInDark() {
        node.signIn()
        navigator = Navigator(NavState().push(AppScreen.Profile("tester")))
        compose.setContent { com.ecency.app.ui.EcencyTheme(dark = true) { EcencyApp(env, host, navigator) } }
        waitFor("profileSummary")
        assertTrue("the own profile", exists("editProfile"))
        assertEquals(bounds("profile").top, bounds("profileCover").top, 0.5f)
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp")
    fun theProfilesScrollTopSitsAboveTheNavigationBar() {
        com.ecency.app.ui.DebugLaunch.demoScrollTop = true
        try {
            launch(AppScreen.Profile("alice"))
            waitFor("profileScrollTop")
            val navBar = 126
            compose.runOnUiThread {
                val root = compose.activity.findViewById<android.view.ViewGroup>(android.R.id.content).getChildAt(0)
                val insets = androidx.core.view.WindowInsetsCompat.Builder()
                    .setInsets(androidx.core.view.WindowInsetsCompat.Type.navigationBars(), androidx.core.graphics.Insets.of(0, 0, 0, navBar))
                    .setVisible(androidx.core.view.WindowInsetsCompat.Type.navigationBars(), true).build()
                androidx.core.view.ViewCompat.dispatchApplyWindowInsets(root, insets)
            }
            compose.waitForIdle()
            val window = compose.activity.window.decorView.height.toFloat()
            val top = bounds("profileScrollTop")
            val margin = 16 * compose.activity.resources.displayMetrics.density
            assertEquals("16 dp above the navigation bar ($top in $window)", window - navBar - margin, top.bottom, 1f)
        } finally {
            com.ecency.app.ui.DebugLaunch.demoScrollTop = false
        }
    }
}

