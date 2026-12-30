package com.ecency.app

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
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
import org.robolectric.annotation.Config
import java.util.Collections

/** Communities, search and explore against a scripted node (nothing on the network, nothing broadcast anywhere). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CommunityFlowsTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val node = TestNode()
    @Volatile private var role = "admin"
    /** Discover rows after "Second Place". */
    @Volatile private var moreCommunities = 0
    /** The activity log has a full first page and a second one, which does not load while [olderFails]. */
    @Volatile private var longLog = false
    @Volatile private var olderFails = false
    @Volatile private var logFails = false

    /** Do not load: the members after the team, and the team too. */
    @Volatile private var membersFail = false
    @Volatile private var teamFails = false
    private val searches: MutableList<AuthHttpRequest> = Collections.synchronizedList(mutableListOf())

    private fun activity(id: Int) =
        """{"id":"$id","msg":"@spike-alice subscribed to Test Community","url":"","date":"2026-10-06T11:00:00","type":"subscribe","score":5}"""

    private fun community() =
        """{"id":1,"lang":"en","name":"hive-100001","team":[["hive-100001","owner",""],["spike-owner","owner",""],["tester","$role",""],["spike-mod","mod","Helper"]],""" +
            """"about":"About it","title":"Test Community","context":{},"is_nsfw":false,"type_id":1,"flag_text":"Be kind","created_at":"2019-11-12 09:52:15",""" +
            """"description":"A test community for flows.","num_authors":40,"num_pending":280,"subscribers":1200}"""

    private val transport = RpcTransport { url, body ->
        val req = Json.parseToJsonElement(body).jsonObject
        val id = req["id"]!!.jsonPrimitive.content
        fun ok(result: String) = HttpResult(200, """{"jsonrpc":"2.0","result":$result,"id":$id}""")
        when (req["method"]!!.jsonPrimitive.content) {
            "bridge.get_community" -> if (teamFails) HttpResult(500, "") else ok(community())
            "bridge.list_all_subscriptions" -> ok("""[["hive-100001","Test Community","guest",""]]""")
            "bridge.list_communities" -> ok(
                """[{"id":2,"name":"hive-200002","title":"Second Place","about":"Another one","context":{},"is_nsfw":false,"type_id":1,"num_authors":3,"num_pending":7,"subscribers":12}""" +
                    (3 until 3 + moreCommunities).joinToString("") { """,{"id":$it,"name":"hive-30000$it","title":"More $it","about":"","context":{},"is_nsfw":false,"type_id":1,"num_authors":1,"num_pending":1,"subscribers":1}""" } + "]",
            )
            "bridge.list_subscribers" -> if (membersFail) HttpResult(500, "") else ok("""[["spike-alice","guest",null,""],["spike-bob","member","Writer",""]]""")
            "bridge.account_notifications" -> when {
                logFails -> HttpResult(500, "")
                !longLog -> ok("[${activity(9)}]")
                "last_id" !in body -> ok((60 downTo 11).joinToString(",", "[", "]", transform = ::activity))
                olderFails -> HttpResult(500, "")
                else -> ok("[${activity(5)}]")
            }
            "condenser_api.lookup_accounts" -> ok("""["spike-alice","spike-alicia"]""")
            "bridge.get_account_posts" -> ok("[${node.entry("ecency", "latest")}]")
            else -> {
                node.transport.post(url, body)
            }
        }
    }

    private val searchHttp = AuthHttp { request ->
        if (request.url.endsWith("/search-api/search")) {
            searches += request
            HttpResult(200, """{"took":1,"hits":1,"results":[{"author":"alice","permlink":"found-it","title":"Found it","category":"hive","children":2,"author_rep":"61.00","body_marked":"about <mark>hive</mark>","payout":1,"up_votes":3,"created_at":"2026-10-06T10:00:00+00:00","depth":0}]}""")
        } else {
            node.auth.services.http.send(request)
        }
    }

    private val env by lazy {
        AppEnvironment(
            api = EcencyApi(listOf("https://node-a.example"), withoutBridgeV2(transport)),
            vault = KeyVaultAsync(KeyVault(node.store), Dispatchers.IO),
            renderer = InterimPostBodyRenderer("https://i.ecency.com"),
            dispatchers = AppDispatchers(Dispatchers.Main, Dispatchers.Default, Dispatchers.IO),
            proxyBase = "https://i.ecency.com",
            debugKeyImport = true,
            nowMillis = { 1_791_288_000_000L },
            auth = AuthServices(searchHttp, node.auth.services.sockets),
        ).also {
            // signed-in readers get RN's feed tabs (Following first); these flows start from the trending feed (as TestNode.env)
            it.prefs.putString(com.ecency.core.app.FeedTabs.PREFS_KEY, "trending,hot,created,friends,communities")
        }
    }
    private val navigator = Navigator()
    private val host = object : AppHost {
        override fun openExternal(url: String) {}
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

    private fun idleMain() = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

    private fun waitFor(tag: String) {
        compose.await("exists(tag)") { idleMain(); exists(tag) }
        compose.waitForIdle()
    }

    private fun waitForText(text: String) {
        compose.await("compose.onAllNodes(hasText(text, substring = true), useUnmergedTree = true).fetchSemant...") { idleMain(); compose.onAllNodes(hasText(text, substring = true), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
    }

    /** Lets sheet animations finish (Robolectric pauses the main looper between frames). */
    private fun settle() {
        compose.mainClock.advanceTimeBy(2_000)
        idleMain()
        compose.waitForIdle()
    }

    /** A tap inside a modal sheet: its window takes no injected touches under Robolectric. */
    private fun tap(tag: String) {
        settle()
        compose.onNodeWithTag(tag).performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        settle()
    }

    private fun launchSignedIn() {
        node.signIn()
        compose.setContent { EcencyApp(env, host, navigator) }
        compose.await("env.session.current.username == \"tester\"") { idleMain(); env.session.current.username == "tester" }
        waitFor("card:alice/trending-one")
    }

    private fun push(screen: AppScreen) = compose.runOnUiThread { navigator.push(screen) }

    /** The `json` of the last community custom_json broadcast. */
    private fun lastCommunityOp(): String {
        val tx = Json.parseToJsonElement(node.broadcasts().last()).jsonObject["params"]!!.jsonArray[0].jsonObject
        val op = tx["operations"]!!.jsonArray[0].jsonArray[1].jsonObject
        assertEquals("community", op["id"]!!.jsonPrimitive.content)
        return op["json"]!!.jsonPrimitive.content
    }

    @Test
    fun sideMenuOpensCommunitiesAndAJoinFromDiscoverBroadcasts() {
        launchSignedIn()
        compose.onNodeWithTag("account").performClick()
        waitFor("drawer")
        compose.onNodeWithTag("menu:communities").performClick()
        waitFor("joined:hive-100001")
        compose.onNodeWithTag("tab:discover").performClick()
        waitFor("community:hive-200002")
        compose.onNodeWithText("12 Members • 3 Posters • 7 Posts").assertExists()
        compose.onNode(hasTestTag("join") and androidx.compose.ui.test.hasAnyAncestor(hasTestTag("community:hive-200002"))).performClick()
        compose.await("node.broadcasts().isNotEmpty()") { idleMain(); node.broadcasts().isNotEmpty() }
        assertEquals("""["subscribe",{"community":"hive-200002"}]""", lastCommunityOp())
        waitForText("Leave")
    }

    @Test
    fun theDetailsCardScrollsWithTheFeedAndTheTabsPin() {
        launchSignedIn()
        node.extra = { method, req ->
            if (method != "bridge.get_ranked_posts") null
            else if (req["params"].toString().contains("start_author")) "[]"
            else (1..40).joinToString(",", "[", "]") { node.entry("alice", "long-$it") }
        }
        push(AppScreen.Community("hive-100001"))
        waitFor("communityDetailsBody")
        // the title closes and opens it (RN CollapsibleCard)
        tap("communityDetailsToggle")
        compose.await("!exists(\"communityDetailsBody\")") { idleMain(); !exists("communityDetailsBody") }
        tap("communityDetailsToggle")
        waitFor("communityDetailsBody")
        waitFor("card:alice/long-1")
        // #3734: the card is the feed's first row and scrolls away; the tabs pin at the feed's top
        val feedTop = compose.onNodeWithTag("feed").fetchSemanticsNode().boundsInRoot.top
        compose.onNode(androidx.compose.ui.test.hasScrollToIndexAction() and androidx.compose.ui.test.hasAnyAncestor(hasTestTag("feed"))).performScrollToIndex(10)
        compose.await("!exists(\"communityDetails\")") { idleMain(); !exists("communityDetails") }
        assertEquals("the tabs pinned at the top", feedTop, compose.onNodeWithTag("tab:HOT").fetchSemanticsNode().boundsInRoot.top, 8f)
        // another tab starts with the tabs still pinned, also once its first page has landed (review of #3734)
        tap("tab:HOT")
        compose.await("HOT's first page") { idleMain(); compose.onAllNodes(hasTestTag("card:alice/long-1"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        repeat(2) { compose.mainClock.advanceTimeBy(500); idleMain() }
        compose.waitForIdle()
        assertFalse("the card stays away", exists("communityDetails"))
    }

    private fun longFeeds() {
        node.extra = { method, req ->
            if (method != "bridge.get_ranked_posts") null
            else if (req["params"].toString().contains("start_author")) "[]"
            else (1..40).joinToString(",", "[", "]") { node.entry("alice", "long-$it") }
        }
    }

    private fun feedList() = compose.onNode(androidx.compose.ui.test.hasScrollToIndexAction() and androidx.compose.ui.test.hasAnyAncestor(hasTestTag("feed")))

    private fun settleTabs() {
        repeat(3) { compose.mainClock.advanceTimeBy(500); idleMain() }
        compose.waitForIdle()
    }

    /** Review of #3734: a tab read further down before starts at its top under the pinned tabs when the card was away. */
    @Test
    fun aTabReadDownBeforeStartsAtItsTopWhenTheTabsArePinned() {
        launchSignedIn()
        longFeeds()
        push(AppScreen.Community("hive-100001"))
        waitFor("card:alice/long-1")
        feedList().performScrollToIndex(12)
        compose.await("!exists(\"communityDetails\")") { idleMain(); !exists("communityDetails") }
        tap("tab:HOT")
        compose.await("HOT's first page") { idleMain(); exists("card:alice/long-1") }
        settleTabs()
        tap("tab:TRENDING")
        settleTabs()
        assertFalse("the card stays away", exists("communityDetails"))
        assertTrue("TRENDING starts at its first card", exists("card:alice/long-1"))
    }

    /** Review of #3734: with the card showing, a tab read further down before shows the card too. */
    @Test
    fun aTabReadDownBeforeShowsTheCardWhenTheCardShows() {
        launchSignedIn()
        longFeeds()
        push(AppScreen.Community("hive-100001"))
        waitFor("card:alice/long-1")
        feedList().performScrollToIndex(12)
        compose.await("!exists(\"communityDetails\")") { idleMain(); !exists("communityDetails") }
        tap("tab:HOT")
        compose.await("HOT's first page") { idleMain(); exists("card:alice/long-1") }
        settleTabs()
        feedList().performScrollToIndex(0)
        waitFor("communityDetails")
        tap("tab:TRENDING")
        settleTabs()
        assertTrue("the card shows on TRENDING too", exists("communityDetails"))
    }

    /** Review of #3734: a feed of one short card can still scroll the card away and keep the tabs pinned. */
    @Test
    @Config(qualifiers = "w360dp-h900dp")
    fun aShortFeedStillPinsTheTabs() {
        launchSignedIn()
        node.extra = { method, req ->
            if (method != "bridge.get_ranked_posts") null
            else if (req["params"].toString().contains("start_author")) "[]"
            else "[" + node.entry("alice", "short-1") + "]"
        }
        push(AppScreen.Community("hive-100001"))
        waitFor("card:alice/short-1")
        settleTabs()
        val feedTop = compose.onNodeWithTag("feed").fetchSemanticsNode().boundsInRoot.top
        repeat(4) { compose.onNodeWithTag("feed").performTouchInput { swipeUp(durationMillis = 600) }; settleTabs() }
        // the lazy list may keep the scrolled away row composed: where it ends tells
        val details = compose.onAllNodes(hasTestTag("communityDetails"), useUnmergedTree = true).fetchSemanticsNodes().firstOrNull()
        val detailsEnd = details?.let { it.positionInRoot.y + it.size.height }
        assertTrue("the card scrolled away: it ends at $detailsEnd, the feed starts at $feedTop", detailsEnd == null || detailsEnd <= feedTop)
        assertEquals("the tabs pinned at the top", feedTop, compose.onNodeWithTag("tab:HOT").fetchSemanticsNode().boundsInRoot.top, 8f)
        assertEquals("the first card right under the tabs", compose.onNodeWithTag("tab:HOT").fetchSemanticsNode().boundsInRoot.bottom, compose.onNodeWithTag("card:alice/short-1", useUnmergedTree = true).fetchSemanticsNode().positionInRoot.y, 16f)
    }

    @Test
    fun aTapOnTheSelectedCommunityTabScrollsItsFeedToTheTop() {
        launchSignedIn()
        node.extra = { method, req ->
            if (method != "bridge.get_ranked_posts") null
            else if (req["params"].toString().contains("start_author")) "[]"
            else (1..40).joinToString(",", "[", "]") { node.entry("alice", "long-$it") }
        }
        push(AppScreen.Community("hive-100001"))
        waitFor("communityDetails")
        waitFor("card:alice/long-1")
        compose.onNode(androidx.compose.ui.test.hasScrollToIndexAction() and androidx.compose.ui.test.hasAnyAncestor(hasTestTag("feed"))).performScrollToIndex(30)
        compose.await("the first card scrolled away") { idleMain(); !exists("card:alice/long-1") }
        tap("tab:TRENDING")
        waitFor("card:alice/long-1")
    }

    /** #3704: signed out there is no Membership: the screen opens on Discover. */
    @Test
    fun signedOutTheCommunitiesOpenOnDiscover() {
        compose.setContent { EcencyApp(env, host, navigator) }
        waitFor("card:alice/trending-one")
        push(AppScreen.Communities)
        waitFor("discoverList")
        assertFalse(exists("joinedList"))
    }

    @Test
    fun aTapOnTheSelectedCommunitiesTabScrollsItsListToTheTop() {
        moreCommunities = 40
        launchSignedIn()
        push(AppScreen.Communities)
        compose.onNodeWithTag("tab:discover").performClick()
        waitFor("community:hive-200002")
        compose.onNodeWithTag("discoverList").performScrollToIndex(38)
        compose.await("the first row scrolled away") { idleMain(); !exists("community:hive-200002") }
        compose.onNodeWithTag("tab:discover").performClick()
        waitFor("community:hive-200002")
    }

    @Test
    fun aModeratorManagesMembersFromTheCommunityPage() {
        launchSignedIn()
        // a card's community opens the community page
        compose.onAllNodes(hasText("in Test Community", substring = true), useUnmergedTree = true)[0].performClick()
        waitFor("communityDescription")
        compose.onNodeWithTag("communityDescription").assertTextContains("A test community for flows.")
        compose.onNodeWithText("Test Community community").assertExists()
        // the manage sheet closes on Cancel without going anywhere
        compose.onNodeWithTag("manage").performClick()
        waitFor("manageSheet")
        tap("manageCancel")
        compose.await("!exists(\"manageSheet\")") { idleMain(); !exists("manageSheet") }
        assertTrue(navigator.top.screen is AppScreen.Community)
        compose.onNodeWithTag("manage").performClick()
        waitFor("manageSheet")
        tap("manage:MEMBERS")
        waitFor("member:spike-owner")
        compose.scrollListTo("members", hasTestTag("member:spike-alice"))
        assertTrue(navigator.top.screen is AppScreen.CommunityMembers)

        tap("role:spike-alice")
        waitFor("roleSheet")
        assertTrue(exists("roleCancel"))
        tap("roleOption:muted")
        compose.await("node.broadcasts().isNotEmpty()") { idleMain(); node.broadcasts().isNotEmpty() }
        assertEquals("""["setRole",{"community":"hive-100001","account":"spike-alice","role":"muted"}]""", lastCommunityOp())
        compose.await("compose.onAllNodes(hasText(\"Muted\"), useUnmergedTree = true).fetchSemanticsNodes().isNo...") { idleMain(); compose.onAllNodes(hasText("Muted"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
    }

    /** Nobody, or only the team: the screen says that members did not load, not that there are none, and Retry reads them. */
    @Test
    fun membersThatDidNotLoadOfferRetry() {
        launchSignedIn()
        for (team in listOf(false, true)) {
            membersFail = true
            teamFails = !team
            push(AppScreen.CommunityMembers("hive-100001", "Test Community"))
            waitFor("retry")
            assertEquals(team, exists("member:spike-owner"))
            assertFalse(exists("member:spike-alice"))
            compose.onNodeWithText("Pull to refresh", substring = true).assertDoesNotExist()
            membersFail = false
            teamFails = false
            compose.onNodeWithTag("retry").performClick()
            compose.await("the members") { idleMain(); !exists("retry") && exists("member:spike-owner") }
            compose.scrollListTo("members", hasTestTag("member:spike-alice"))
            compose.runOnUiThread { navigator.pop() }
            idleMain()
        }
    }

    @Test
    fun assigningARoleNeedsAnExistingAccount() {
        launchSignedIn()
        push(AppScreen.CommunityMembers("hive-100001", "Test Community"))
        waitFor("assignRole")
        compose.onNodeWithTag("assignRole").performClick()
        waitFor("roleSheet")
        compose.onNodeWithTag("roleAccount").performTextInput("spike-ali")
        waitFor("suggestion:spike-alice")
        tap("suggestion:spike-alice")
        compose.waitForIdle()
        tap("roleOption:mod")
        compose.await("node.broadcasts().isNotEmpty()") { idleMain(); node.broadcasts().isNotEmpty() }
        assertEquals("""["setRole",{"community":"hive-100001","account":"spike-alice","role":"mod"}]""", lastCommunityOp())
    }

    @Test
    fun settingsAreReadOnlyForAMod() {
        role = "mod"
        launchSignedIn()
        push(AppScreen.CommunitySettings("hive-100001"))
        waitFor("settingsNotice")
        assertFalse(exists("saveSettings"))
        compose.onNodeWithText("Only the owner and admins can change these settings.").assertExists()
    }

    @Test
    fun anAdminSavesSettings() {
        launchSignedIn()
        push(AppScreen.CommunitySettings("hive-100001"))
        waitFor("saveSettings")
        compose.onNodeWithTag("field:rules").performScrollTo().performTextInput("No spam. ")
        compose.onNodeWithTag("saveSettings").performScrollTo().performClick()
        compose.await("node.broadcasts().isNotEmpty()") { idleMain(); node.broadcasts().isNotEmpty() }
        val json = Json.parseToJsonElement(lastCommunityOp()).jsonArray
        assertEquals("updateProps", json[0].jsonPrimitive.content)
        assertEquals("No spam. Be kind", json[1].jsonObject["props"]!!.jsonObject["flag_text"]!!.jsonPrimitive.content)
        compose.await("navigator.top.screen !is AppScreen.CommunitySettings") { idleMain(); navigator.top.screen !is AppScreen.CommunitySettings }
    }

    @Test
    fun activityMentionsOpenProfiles() {
        launchSignedIn()
        push(AppScreen.CommunityActivities("hive-100001", "Test Community"))
        waitFor("activity:9")
        compose.onNodeWithText("Test Community activity").assertExists()
    }

    @Test
    fun activitiesThatDidNotLoadCanBeAskedForAgain() {
        logFails = true
        launchSignedIn()
        push(AppScreen.CommunityActivities("hive-100001", "Test Community"))
        waitFor("retry")
        compose.onNodeWithText("No activity", substring = true).assertDoesNotExist()
        logFails = false
        compose.onNodeWithTag("retry").performClick()
        waitFor("activity:9")
        assertFalse(exists("retry"))
    }

    /** The next page did not load: the rows stay, the error stands below them, and Retry asks for that page. */
    @Test
    fun theNextPageOfActivitiesCanBeAskedForAgain() {
        longLog = true
        olderFails = true
        launchSignedIn()
        push(AppScreen.CommunityActivities("hive-100001", "Test Community"))
        waitFor("activity:60")
        compose.scrollListTo("activities", hasTestTag("retry"))
        assertTrue(exists("activity:11"))
        olderFails = false
        compose.onNodeWithTag("retry").performClick()
        waitFor("activity:5")
        assertTrue(exists("activity:11"))
        assertFalse(exists("retry"))
    }

    @Test
    fun headerSearchFindsPostsAndPeople() {
        launchSignedIn()
        compose.onNodeWithTag("headerSearch").performClick()
        waitFor("searchInput")
        waitFor("result:ecency/latest") // before typing: @ecency's latest
        compose.onNodeWithTag("searchInput").performTextInput("Hive")
        waitFor("result:alice/found-it")
        val body = Json.parseToJsonElement(searches.last().body!!).jsonObject
        assertEquals("hive type:post", body["q"]!!.jsonPrimitive.content)
        assertEquals("ecency-sdk", searches.last().headers["X-Ecency-Client"])

        compose.onNodeWithTag("searchTab:PEOPLE").performClick()
        waitFor("person:spike-alice")
        compose.onNodeWithTag("searchTab:COMMUNITIES").performClick()
        waitFor("community:hive-200002")

        compose.onNodeWithTag("searchTab:POSTS").performClick()
        compose.onNodeWithTag("searchFilters").performClick()
        waitFor("filtersSheet")
        compose.onNodeWithTag("filter:author").performScrollTo()
        assertFalse("an author is a name", compose.mayCorrect("filter:author"))
        compose.onNodeWithTag("filter:tags").performScrollTo().performTextInput("a b c d e f")
        tap("applyFilters")
        waitFor("filterError")
        compose.onNodeWithTag("filterError", useUnmergedTree = true).assertTextContains("Use at most 5 tags")
    }

    @Test
    fun exploreListsDappsAndOpensThemInTheBrowser() {
        launchSignedIn()
        push(AppScreen.Explore)
        waitFor("dapp:PeakD")
        compose.onNodeWithText("Explore Ecosystem").assertExists()
        compose.onNodeWithTag("dapp:PeakD").performClick()
        // the browser wave: the dApp opens in the browser's tab, no placeholder any more (PlatformFlowsTest)
        compose.await("peakd in the tab") { idleMain(); navigator.top.peek<com.ecency.core.app.DappBrowserModel>("browser")?.current?.activeTab?.url == "https://peakd.com" }
        waitFor("dappPage")
    }

    @Test
    fun aTagLinkOpensTheTagScreen() {
        launchSignedIn()
        push(AppScreen.TagResult("photography", "hot"))
        waitFor("searchInput")
        waitFor("card:alice/hot-one")
    }

    /** RN tagResultScreen: below the field the row that follows the tag on screen, and promoted posts in its lists. */
    @Test
    fun theTagScreenFollowsItsTagAndAsksForPromotedPosts() {
        node.auth.rest = { r ->
            when {
                r.url.endsWith("/private-api/favorite-tags-check") -> HttpResult(200, "false")
                r.url.endsWith("/private-api/favorite-tags-add") -> HttpResult(200, "{}")
                "/private-api/promoted-entries" in r.url -> HttpResult(200, "[]")
                else -> null
            }
        }
        fun asked(path: String) = node.auth.requests.toList().filter { path in it.url }
        launchSignedIn()
        val promoted = asked("/private-api/promoted-entries").size
        push(AppScreen.TagResult("photography", "hot"))
        waitFor("card:alice/hot-one")
        waitFor("followTag")
        compose.onNodeWithTag("followTag").assertTextEquals("Follow")
        compose.await("asked for promoted posts") { idleMain(); asked("/private-api/promoted-entries").size > promoted }
        compose.onNodeWithTag("followTag").performClick()
        compose.await("followed") { idleMain(); asked("favorite-tags-add").isNotEmpty() }
        assertTrue(asked("favorite-tags-add").single().body!!.contains(""""tag":"photography""""))
        waitForText("Following")
        // another tag typed into the field has its own answer
        compose.onNodeWithTag("searchInput").performTextReplacement("travel")
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(1_100))
        compose.await("asked about the typed tag") { idleMain(); asked("favorite-tags-check").any { """"tag":"travel"""" in it.body.orEmpty() } }
        waitFor("followTag")
        compose.onNodeWithTag("followTag").assertTextEquals("Follow")
    }

    /** A stack saved with a tag's feed in it (an earlier version) opens the same tag screen. */
    @Test
    fun aTagsFeedInASavedStackIsTheTagScreen() {
        launchSignedIn()
        push(AppScreen.Feed(com.ecency.core.api.repository.FeedSource.Ranked(com.ecency.core.api.RankedSort.HOT, "photography"), "#photography"))
        waitFor("card:alice/hot-one")
        assertTrue("the tag's field", exists("searchInput"))
    }

    // the scroll to top above the system navigation bar on these pushed screens (no tab bar below them)

    private fun assertScrollTopAboveTheNavigationBar(screen: AppScreen, ready: String) {
        com.ecency.app.ui.DebugLaunch.demoScrollTop = true
        try {
            launchSignedIn()
            push(screen)
            waitFor(ready)
            waitFor("scrollTop")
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
            val top = compose.onNodeWithTag("scrollTop", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            val margin = 16 * compose.activity.resources.displayMetrics.density
            assertEquals("16 dp above the navigation bar ($top in $window)", window - navBar - margin, top.bottom, 1f)
        } finally {
            com.ecency.app.ui.DebugLaunch.demoScrollTop = false
        }
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp")
    fun theCommunitysScrollTopSitsAboveTheNavigationBar() =
        assertScrollTopAboveTheNavigationBar(AppScreen.Community("hive-100001"), "feed")

    @Test
    @Config(qualifiers = "w360dp-h800dp")
    fun theTagResultsScrollTopSitsAboveTheNavigationBar() =
        assertScrollTopAboveTheNavigationBar(AppScreen.TagResult("photography", "hot"), "card:alice/hot-one")
}

