package com.ecency.app

import androidx.compose.ui.test.onNodeWithText

import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.performFirstLinkClick

import androidx.compose.ui.semantics.getOrNull

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performSemanticsAction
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
import com.ecency.core.app.AppTab
import com.ecency.core.app.AuthServices
import com.ecency.core.app.DemoChat
import com.ecency.core.app.InterimPostBodyRenderer
import com.ecency.core.app.NavState
import com.ecency.core.app.SecurityConfig
import com.ecency.core.auth.AuthHttp
import com.ecency.core.auth.AuthHttpRequest
import com.ecency.core.auth.HasSocketFactory
import com.ecency.core.hive.PrivateKey
import com.ecency.core.secure.AuthType
import com.ecency.core.secure.KeyVault
import com.ecency.core.secure.KeyVaultAsync
import com.ecency.core.secure.PinLock
import com.ecency.core.secure.VaultAccount
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.Json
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

/** The offline chat API (DemoChat) behind the app, nothing on the network. */
class ChatNode {
    val key: PrivateKey = PrivateKey.fromSeed("ecency-native-spike-chats-ui-throwaway")
    val store = TestStore()
    val nowMillis = 1_791_288_000_000L
    val chat = DemoChat { nowMillis }
    val requests: MutableList<AuthHttpRequest> = Collections.synchronizedList(mutableListOf())
    var mono = 0L

    /** The translation service's answer (the JSON body), or none. */
    @Volatile var translation: String? = null

    private val http = AuthHttp { request ->
        requests += request
        chat.http(request) ?: when {
            request.url.endsWith("/translate") -> translation?.let { HttpResult(200, it) } ?: HttpResult(400, "{}")
            request.url.endsWith("/auth-api/hs-token-refresh") -> HttpResult(503, "{}")
            "/private-api/" in request.url -> HttpResult(200, "{}")
            else -> HttpResult(400, "{}")
        }
    }

    private val transport = RpcTransport { _, body ->
        val req = Json.parseToJsonElement(body).jsonObject
        val id = req["id"]!!.jsonPrimitive.content
        when (req["method"]!!.jsonPrimitive.content) {
            "condenser_api.get_accounts", "condenser_api.get_following" -> HttpResult(200, """{"jsonrpc":"2.0","result":[],"id":$id}""")
            "bridge.get_community" -> HttpResult(200, """{"jsonrpc":"2.0","result":{"name":"hive-125125","title":"Ecency","team":[]},"id":$id}""")
            else -> HttpResult(500, "no fixture")
        }
    }

    fun env() = AppEnvironment(
        api = EcencyApi(listOf("https://node-a.example"), withoutBridgeV2(transport)),
        vault = KeyVaultAsync(KeyVault(store), Dispatchers.IO),
        renderer = InterimPostBodyRenderer("https://i.ecency.com"),
        dispatchers = AppDispatchers(Dispatchers.Main, Dispatchers.Default, Dispatchers.IO),
        proxyBase = "https://i.ecency.com",
        debugKeyImport = true,
        nowMillis = { nowMillis },
        security = SecurityConfig(pinIterations = 16, monotonicMillis = { mono }),
        auth = AuthServices(http, HasSocketFactory { host -> if (DemoChat.WEBSOCKET_PATH in host) chat.socket() else error("no relay") }),
    )

    fun signIn(pin: String? = null, vararg users: String = arrayOf("tester")) {
        val vault = KeyVault(store)
        users.forEach { vault.save(VaultAccount(it, AuthType.POSTING_KEY, postingKey = key.toWif(), accessToken = "access-$it")) }
        vault.setCurrentUsername(users.first())
        if (pin != null) PinLock(vault, 16).setPin(pin)
    }

    fun chatCalls(): List<String> = chat.sent.toList().map { "${it.method} ${it.url.substringAfter("/api/mattermost/")}" }

    fun body(r: AuthHttpRequest) = Json.parseToJsonElement(r.body ?: "{}").jsonObject
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp")
class ChatFlowsTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val node = ChatNode()
    private val env by lazy { node.env() }
    private val copied = mutableListOf<String>()

    private val host = object : AppHost {
        override fun openExternal(url: String) {}
        override fun toast(text: String) {}
        override fun copy(text: String) {
            copied += text
        }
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

    private fun launch(tab: AppTab = AppTab.CHATS, fontScale: Float = 1f, state: NavState = NavState(tab = tab)) {
        navigator = Navigator(state)
        compose.setContent { androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(androidx.compose.ui.platform.LocalDensity.current.density, fontScale)) { EcencyApp(env, host, navigator) } }
    }

    @Test
    @Config(qualifiers = "w360dp-h740dp")
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun theListAndAThreadReadForTalkBackAndFitAtFontScale2() {
        node.signIn()
        launch(fontScale = 2f)
        waitFor("chatRow:ch-ecency")
        compose.assertAccessible("chats")
        compose.assertNothingClipped("chats")
        compose.onNodeWithTag("chatRow:ch-ecency").performClick()
        waitFor("composer")
        compose.await("messages") { compose.onAllNodes(androidx.compose.ui.test.SemanticsMatcher("a message") { it.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.TestTag)?.startsWith("bubble:") == true }).fetchSemanticsNodes().isNotEmpty() }
        compose.assertAccessible("chat thread")
        compose.assertNothingClipped("chat thread")
    }

    private fun exists(tag: String) = compose.onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    /** Runs the main looper and moves its clock a little, so debounces (search, link cards) and delays come due. */
    private fun idleMain() = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(100))

    private fun waitFor(tag: String) {
        compose.await("a node tagged $tag") { idleMain(); exists(tag) }
        compose.waitForIdle()
    }

    private fun waitUntil(what: () -> Boolean) {
        compose.await("the awaited condition") { idleMain(); what() }
        compose.waitForIdle()
    }

    /** A click through the node's semantics: sheet rows can sit outside Robolectric's touch bounds. */
    private fun tap(tag: String) = compose.onNodeWithTag(tag).performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)

    private fun hasTextNode(text: String) = compose.onAllNodes(hasText(text, substring = true), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    /** #3710: a moderator of the channel's community is offered @all; picking it fills the composer. */
    @Test
    fun aModeratorPicksAChannelWideMention() {
        node.signIn()
        node.chat.moderates += "hive-125125"
        launch()
        waitFor("chatRow:ch-ecency")
        compose.onNodeWithTag("chatRow:ch-ecency").performClick()
        waitFor("composer")
        waitUntil { navigator.state.top == AppScreen.ChatThread("ch-ecency", "O") && postReads("ch-ecency") > 0 }
        compose.onNodeWithTag("composer").performTextInput("hi @al")
        waitFor("wideMention:all")
        assertTrue(hasTextNode("Notify all channel members"))
        tap("wideMention:all")
        waitUntil { !exists("wideMention:all") }
        compose.onNodeWithTag("composer").assertTextContains("hi @all ")
    }

    /** #3710: who may not notify the channel is told so instead. */
    @Test
    fun aMemberIsToldChannelWideMentionsAreForModerators() {
        node.signIn()
        launch()
        waitFor("chatRow:ch-ecency")
        compose.onNodeWithTag("chatRow:ch-ecency").performClick()
        waitFor("composer")
        waitUntil { postReads("ch-ecency") > 0 }
        compose.onNodeWithTag("composer").performTextInput("hi @al")
        waitFor("wideMentionsLimited")
        assertTrue(!exists("wideMention:all"))
    }

    @Test
    fun signedOutTheTabAsksToSignIn() {
        launch()
        waitFor("loginPrompt")
        assertTrue(hasTextNode("Sign in to start chatting with your communities."))
        assertTrue(node.chat.sent.isEmpty())
    }

    @Test
    fun theListShowsRnsRowsTheBadgeAndTheStatus() {
        node.signIn()
        launch(AppTab.FEED)
        waitFor("badge:CHATS")
        compose.onNodeWithTag("badge:CHATS", useUnmergedTree = true).assertTextContains("5")
        compose.onNodeWithTag("bottomTab:CHATS").performClick()
        waitFor("chatRow:ch-ecency")
        assertTrue(hasTextNode("Photography") && hasTextNode("Book club"))
        compose.onNodeWithTag("chatUnread:ch-ecency", useUnmergedTree = true).assertTextContains("3")
        // connected says nothing: no "Connected" pill, no offline notice
        assertFalse(hasTextNode("Connected"))
        assertFalse(exists("chatsOffline"))
        // mark as read from the row's options
        tap("chatOptions:ch-ecency")
        waitFor("option:MARK_READ")
        assertTrue(exists("option:LEAVE_CHANNEL"))
        tap("option:MARK_READ")
        waitUntil { !exists("chatUnread:ch-ecency") }
        assertTrue("POST channels/ch-ecency/view" in node.chatCalls())
        waitUntil { env.badges.current.chats == 2 }
    }

    /** The node's bounds lie inside the message list's (laid out and on screen, not only composed). */
    private fun onScreen(matcher: androidx.compose.ui.test.SemanticsMatcher): Boolean {
        val list = compose.onNodeWithTag("messages").fetchSemanticsNode().boundsInRoot
        return compose.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().any {
            val b = it.boundsInRoot
            b.height > 0 && b.top >= list.top - 1 && b.bottom <= list.bottom + 1
        }
    }

    /** The pages of [channelId] read so far (`GET /channels/{id}/posts[?before=...]`, not a single post's calls). */
    private fun postReads(channelId: String) = node.chat.sent.count { it.method == "GET" && Regex("/channels/$channelId/posts(\\?|$)").containsMatchIn(it.url) }

    /** Reads of the pages before the newest one. */
    private fun olderReads(channelId: String) = node.chat.sent.count { it.method == "GET" && "/channels/$channelId/posts?before=" in it.url }

    /** A tap on a reply's quote scrolls to the quoted message and marks it a moment (an addition to RN). */
    @Test
    fun aTapOnAQuoteScrollsToTheQuotedMessage() {
        node.chat.seedHistory("ch-ecency", 10, unread = 20)
        node.signIn()
        launch()
        waitFor("chatRow:ch-ecency")
        compose.onNodeWithTag("chatRow:ch-ecency").performClick()
        waitFor("messages")
        val quoted = node.chat.idOf("ch-ecency", com.ecency.core.app.DemoChat.LONG_MESSAGE)!!
        val reply = node.chat.idOf("ch-ecency", com.ecency.core.app.DemoChat.LONG_REPLY)!!
        // the list is there before its rows: scroll once the key is in it
        waitUntil { runCatching { compose.onNodeWithTag("messages").performScrollToKey("m:$reply") }.isSuccess }
        idleMain()
        compose.waitForIdle()
        // the reply up near the top: the quoted message above it starts off screen
        repeat(6) {
            if (!topOnScreen("bubble:$quoted")) return@repeat
            compose.onNodeWithTag("messages").performTouchInput { swipeUp(startY = centerY + 100f, endY = centerY - 20f, durationMillis = 400) }
            idleMain()
            compose.waitForIdle()
        }
        assertFalse("the quoted message's start is off screen", topOnScreen("bubble:$quoted"))
        assertTrue("the reply's quote is on screen", topOnScreen("bubble:$reply"))
        compose.onNode(hasTestTag("quote") and androidx.compose.ui.test.hasAnyAncestor(hasTestTag("bubble:$reply")), useUnmergedTree = true)
            .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        idleMain()
        compose.waitForIdle()
        assertTrue("the quoted message is marked", exists("highlight:$quoted"))
        assertTrue("and its start on screen", topOnScreen("bubble:$quoted"))
    }

    /** Where [tag]'s node starts lies inside the message list (a message taller than the screen starts in view). */
    private fun topOnScreen(tag: String): Boolean {
        val list = compose.onNodeWithTag("messages").fetchSemanticsNode().boundsInRoot
        return compose.onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().any {
            val b = it.boundsInRoot
            b.height > 0 && it.positionInRoot.y >= list.top - 1 && it.positionInRoot.y < list.bottom
        }
    }

    @Test
    fun aLongChannelOpensAtItsUnreadMessagesAndPagesBackOnScroll() {
        node.chat.seedHistory("ch-ecency", 60)
        node.signIn()
        launch()
        waitFor("chatRow:ch-ecency")
        compose.onNodeWithTag("chatRow:ch-ecency").performClick()
        waitFor("unreadMarker")
        idleMain()
        compose.waitForIdle()
        assertTrue("the first unread message is on screen", onScreen(hasTestTag("unreadMarker")))
        assertEquals("only the newest page is read on opening", 0, olderReads("ch-ecency"))
        assertFalse(hasTextNode("Older message 1:"))
        // scrolling up (to the oldest end) loads the pages before, down to "No more messages"
        compose.await("the oldest page") {
            compose.onNodeWithTag("messages").performScrollToKey("footer")
            idleMain()
            exists("noMore")
        }
        assertTrue(hasTextNode("Older message 1:"))
        assertTrue("the pages before are read then", olderReads("ch-ecency") > 0)
    }

    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE) // real text layout
    fun aDirectMessageOpensAtItsNewestMessageAndShowsLongOnesWhole() {
        node.chat.seedHistory("ch-dm-alice", 60)
        node.signIn()
        launch(fontScale = 1.15f)
        waitFor("chatRow:ch-dm-alice")
        compose.onNodeWithTag("chatRow:ch-dm-alice").performClick()
        waitUntil { hasTextNode("Do you have a minute?") }
        assertTrue("the newest message is on screen", onScreen(hasText("Do you have a minute?", substring = true)))
        assertEquals(0, olderReads("ch-dm-alice"))
        // a long message, and a reply from someone else with its quote above a long body (cut on iOS, owner report)
        val messageText = androidx.compose.ui.test.SemanticsMatcher("message text") { it.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.TestTag)?.startsWith("messageText:") == true }
        for (ending in listOf("the final words of the long reply", "the last line of the long message")) {
            val text = hasText(ending, substring = true)
            compose.scrollListTo("messages", text)
            val node = compose.onAllNodes(text and messageText, useUnmergedTree = true).onFirst()
            val layout = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            node.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(layout) }
            assertFalse("$ending: the whole text is laid out", layout.single().hasVisualOverflow)
            assertTrue("$ending: on many lines", layout.single().lineCount > 4)
            assertTrue("$ending: given its full height", node.fetchSemanticsNode().size.height >= layout.single().size.height)
        }
    }

    @Test
    fun aMessageShowsItsTimeOnTheTrailingSide() {
        node.chat.seedHistory("ch-dm-alice", 60)
        node.signIn()
        launch()
        waitFor("chatRow:ch-dm-alice")
        compose.onNodeWithTag("chatRow:ch-dm-alice").performClick()
        waitUntil { hasTextNode("Do you have a minute?") }
        val tag = androidx.compose.ui.semantics.SemanticsProperties.TestTag
        val text = compose.onAllNodes(hasText("Do you have a minute?", substring = true), useUnmergedTree = true)
            .fetchSemanticsNodes().first { it.config.getOrNull(tag)?.startsWith("messageText:") == true }
        val id = text.config[tag].removePrefix("messageText:")
        val time = compose.onNodeWithTag("messageTime:$id", useUnmergedTree = true).fetchSemanticsNode()
        // the message is wider than its time: the time ends where the text ends, not where it starts
        assertTrue("the time starts after the text does", time.boundsInRoot.left > text.boundsInRoot.left + 1f)
        assertEquals(text.boundsInRoot.right, time.boundsInRoot.right, 2f)
    }

    /** Tester report: with the keyboard up (3-button navigation bar) the composer row sits right on top of it. */
    @Test
    fun theComposerSitsRightOnTopOfTheKeyboard() {
        node.signIn()
        launch()
        waitFor("chatRow:ch-dm-alice")
        compose.onNodeWithTag("chatRow:ch-dm-alice").performClick()
        waitFor("composer")
        fun bottom(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInWindow.bottom
        val window = compose.activity.window.decorView.height.toFloat()
        val density = compose.density.density
        val bar = (48 * density).toInt()
        val keyboard = (300 * density).toInt()
        fun insets(ime: Int) {
            compose.runOnUiThread {
                val b = androidx.core.view.WindowInsetsCompat.Builder()
                    .setInsets(androidx.core.view.WindowInsetsCompat.Type.navigationBars(), androidx.core.graphics.Insets.of(0, 0, 0, bar))
                    .setVisible(androidx.core.view.WindowInsetsCompat.Type.navigationBars(), true)
                    // the IME inset is measured from the bottom of the window: it covers the navigation bar too
                    .setInsets(androidx.core.view.WindowInsetsCompat.Type.ime(), androidx.core.graphics.Insets.of(0, 0, 0, ime))
                    .setVisible(androidx.core.view.WindowInsetsCompat.Type.ime(), ime > 0)
                androidx.core.view.ViewCompat.dispatchApplyWindowInsets(compose.activity.window.decorView, b.build())
            }
            compose.waitForIdle()
        }
        val slack = 4 * density
        // the send button is the row's tallest child: its bottom plus the row's 8 dp is the row's bottom
        val pad = 8 * density
        insets(0)
        assertEquals("above the navigation bar", window - bar, bottom("send") + pad, slack)
        insets(keyboard + bar)
        assertEquals("right on top of the keyboard", window - keyboard - bar, bottom("send") + pad, slack)
        assertEquals("the thread ends at the keyboard", window - keyboard - bar, bottom("chatThread"), slack)
    }

    @Test
    fun aConversationReadOnScreenShowsReadInTheListOnReturn() {
        node.signIn()
        launch()
        for (id in listOf("ch-ecency", "ch-dm-alice", "ch-group")) {
            waitFor("chatUnread:$id")
            compose.onNodeWithTag("chatRow:$id").performClick()
            waitFor("composer")
            waitUntil { "POST channels/$id/view" in node.chatCalls() }
            compose.onNodeWithTag("back").performClick()
            waitFor("chatRow:$id")
            waitUntil { !exists("chatUnread:$id") }
        }
    }

    @Test
    fun aConversationLoadsMarksReadSendsAndReacts() {
        node.signIn()
        launch()
        waitFor("chatRow:ch-ecency")
        compose.onNodeWithTag("chatRow:ch-ecency").performClick()
        waitUntil { navigator.state.top == AppScreen.ChatThread("ch-ecency", "O") }
        waitFor("messages")
        // the thread opens at the newest message; the oldest rows (the join notices, the unread marker) are above
        // the list is there before its rows: scroll once the key is in it
        waitUntil { runCatching { compose.onNodeWithTag("messages").performScrollToKey("m:group_p2") }.isSuccess }
        waitFor("joins:group_p2")
        assertTrue(hasTextNode("2 people joined"))
        assertTrue(exists("unreadMarker"))
        assertTrue(hasTextNode("Ecency"))
        waitUntil { "POST channels/ch-ecency/view" in node.chatCalls() }
        // send
        compose.onNodeWithTag("composer").performTextInput("hello :smile:")
        compose.onNodeWithTag("send").performClick()
        waitUntil { hasTextNode("hello 😄") }
        val sent = node.chat.sent.last { it.method == "POST" && it.url.endsWith("/ch-ecency/posts") }
        assertEquals("hello 😄", node.body(sent)["message"]!!.jsonPrimitive.content)
        // react from the options sheet
        val question = node.chat.sent.size
        compose.onNodeWithTag("messages").performScrollToKey("m:p4")
        waitFor("message:p4")
        compose.onNodeWithTag("bubble:p4").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnLongClick)
        waitFor("quick:+1")
        // RN's four, then a wave and a party; More (every emoji) is a button of its own at the row's end
        assertTrue(exists("quick:wave") && exists("quick:tada"))
        val more = compose.onNodeWithTag("quick:more").fetchSemanticsNode()
        assertEquals(com.ecency.core.app.ChatUiCopy.MORE_MENU, more.config[androidx.compose.ui.semantics.SemanticsProperties.ContentDescription].single())
        val party = compose.onNodeWithTag("quick:tada").fetchSemanticsNode()
        assertTrue("More after the reactions", more.boundsInRoot.left >= party.boundsInRoot.right)
        tap("quick:wave")
        waitFor("reaction:p4:wave")
        assertTrue(node.chat.sent.drop(question).any { it.method == "POST" && it.url.endsWith("/p4/reactions") && "wave" in it.body.orEmpty() })
        // copy from the options sheet, opened the TalkBack way: the bubble's double tap names and opens the options
        val bubble = compose.onNodeWithTag("bubble:p4").fetchSemanticsNode()
        assertEquals(com.ecency.core.app.ChatUiCopy.MESSAGE_OPTIONS, bubble.config[androidx.compose.ui.semantics.SemanticsActions.OnClick].label)
        compose.onNodeWithTag("bubble:p4").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        waitFor("option:COPY")
        tap("option:COPY")
        waitUntil { copied.isNotEmpty() }
        assertTrue(copied.last().startsWith("Has anyone tried"))
        // editing our own message: the banner's cancel button widens sideways only, so the banner keeps its text height
        compose.scrollListTo("messages", androidx.compose.ui.test.hasText("hello 😄", substring = true))
        val mine = compose.onAllNodes(androidx.compose.ui.test.SemanticsMatcher("own message actions") {
            it.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.TestTag)?.startsWith("messageActions:") == true
        }, useUnmergedTree = true).fetchSemanticsNodes().last().config[androidx.compose.ui.semantics.SemanticsProperties.TestTag]
        compose.scrollListTo("messages", hasTestTag(mine))
        compose.onNodeWithTag(mine, useUnmergedTree = true).performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        waitFor("option:EDIT")
        tap("option:EDIT")
        waitFor("editingBanner")
        val banner = with(compose.density) { compose.onNodeWithTag("editingBanner", useUnmergedTree = true).fetchSemanticsNode().size.height.toDp() }
        val cancel = with(compose.density) { compose.onNodeWithTag("cancelEdit", useUnmergedTree = true).fetchSemanticsNode().size.height.toDp() }
        val label = with(compose.density) { compose.onNodeWithText(com.ecency.core.app.ChatThreadModel.EDITING, useUnmergedTree = true).fetchSemanticsNode().size.height.toDp() }
        assertTrue("cancel button $cancel tall", cancel.value <= 20f)
        assertTrue("editing banner $banner taller than its label $label", banner.value <= maxOf(label.value, cancel.value) + 0.5f)
    }

    /** #3468: web's lists, quotes and headings as blocks; a heading stays body size; a mention in a list opens the profile. */
    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE) // real text layout
    fun aMessageShowsWebsBlocksWithABodySizeHeadingAndMentions() {
        node.signIn()
        launch()
        waitFor("chatRow:ch-ecency")
        compose.onNodeWithTag("chatRow:ch-ecency").performClick()
        waitFor("composer")
        waitUntil { exists("messages") }
        compose.scrollListTo("messages", hasText("Club notes"))
        val tag = androidx.compose.ui.semantics.SemanticsProperties.TestTag
        fun tagOf(text: String) = compose.onAllNodes(hasText(text), useUnmergedTree = true).fetchSemanticsNodes()
            .mapNotNull { it.config.getOrNull(tag) }.firstOrNull { it.startsWith("message") }.orEmpty()
        // each block is a text of its own: no "#", "-", ">" or "1." left in the text
        assertTrue(tagOf("Club notes"), tagOf("Club notes").startsWith("messageHeading:"))
        val id = tagOf("Club notes").removePrefix("messageHeading:")
        assertFalse("the markers are gone", hasTextNode("# Club") || hasTextNode("- read") || hasTextNode("> Bring") || hasTextNode("1. pick"))
        assertTrue(exists("messageList:$id") && exists("messageQuote:$id"))
        assertEquals(listOf("•", "•", "1.", "2."), compose.onAllNodes(hasTestTag("listMarker:$id"), useUnmergedTree = true).fetchSemanticsNodes()
            .map { it.config[androidx.compose.ui.semantics.SemanticsProperties.Text].joinToString("") { t -> t.text } })
        assertTrue(compose.onAllNodes(hasText("Bring your questions") and hasTestTag("messageText:$id"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        // the heading is bold at the body's size
        fun layout(text: String): androidx.compose.ui.text.TextLayoutResult {
            val out = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            compose.onAllNodes(hasText(text), useUnmergedTree = true).onFirst()
                .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(out) }
            return out.single()
        }
        val title = layout("Club notes").layoutInput
        val body = layout("pick a book").layoutInput
        assertEquals(body.style.fontSize, title.style.fontSize)
        assertEquals(androidx.compose.ui.text.font.FontWeight.Bold, title.style.fontWeight)
        // the mention in the list opens the profile
        compose.onAllNodes(hasText("say hi to @spike-alice"), useUnmergedTree = true).onFirst().performFirstLinkClick()
        waitUntil { navigator.state.top == AppScreen.Profile("spike-alice") }
    }

    /** A bubble draws a message's first pictures and counts the others on the last one, whose tap opens the gallery with all of them. */
    @Test
    fun aMessageWithManyPicturesCountsTheRestAndTheGalleryHasThemAll() {
        val album = "Album " + (1..6).joinToString(" ") { "https://x.com/$it.png" }
        node.chat.incoming("ch-ecency", album)
        node.chat.incoming("ch-ecency", "Pair https://x.com/1.png https://x.com/2.png")
        node.signIn()
        launch()
        waitFor("chatRow:ch-ecency")
        compose.onNodeWithTag("chatRow:ch-ecency").performClick()
        waitFor("composer")
        waitUntil { exists("messages") }
        fun pictures(text: String) = node.chat.idOf("ch-ecency", text)!!.let { id ->
            compose.scrollListTo("messages", hasTestTag("bubble:$id"))
            compose.onAllNodes(hasTestTag("messageImage:$id"))
        }
        val label = androidx.compose.ui.semantics.SemanticsProperties.ContentDescription
        fun read(text: String) = pictures(text).fetchSemanticsNodes().map { it.config[label] }
        val image = com.ecency.core.app.UiCopy.IMAGE
        assertEquals(listOf(listOf(image), listOf(image)), read("Pair https://x.com/1.png https://x.com/2.png"))
        assertEquals(listOf(listOf(image), listOf(image), listOf(image), listOf(image, "2 more images")), read(album))
        pictures(album)[3].performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        waitFor("galleryPosition")
        assertTrue(hasTextNode(com.ecency.core.app.UiCopy.preview(4, 6)))
    }

    @Test
    fun aMessageShowsWebsInlineMarksAndKeepsAngleBrackets() {
        node.signIn()
        launch()
        waitFor("chatRow:ch-ecency")
        compose.onNodeWithTag("chatRow:ch-ecency").performClick()
        waitUntil { navigator.state.top == AppScreen.ChatThread("ch-ecency", "O") }
        compose.onNodeWithTag("composer").performTextInput("**bold** `x_y` my_var ~~old~~ !ban <user> [30d]")
        compose.onNodeWithTag("send").performClick()
        val shown = "bold x_y my_var old !ban <user> [30d]"
        waitUntil { hasTextNode(shown) }
        val text = compose.onAllNodes(hasText(shown, substring = true), useUnmergedTree = true).fetchSemanticsNodes()
            .flatMap { it.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.Text).orEmpty() }
            .first { it.text == shown }
        fun styleOf(word: String) = text.spanStyles.filter { r -> text.text.substring(r.start, r.end) == word }.map { it.item }
        assertTrue(styleOf("bold").any { it.fontWeight == androidx.compose.ui.text.font.FontWeight.Bold })
        assertTrue(styleOf("x_y").any { it.fontFamily == androidx.compose.ui.text.font.FontFamily.Monospace && it.background == com.ecency.app.ui.ChatCodeShade })
        assertTrue(styleOf("old").any { it.textDecoration == androidx.compose.ui.text.style.TextDecoration.LineThrough })
        assertTrue("snake_case stays plain", styleOf("my_var").all { it.fontStyle == null })
    }

    @Test
    fun searchJoinsAChannelAndANewGroupOpens() {
        node.signIn()
        launch()
        waitFor("chatRow:ch-ecency")
        assertFalse("people are searched by name", compose.mayCorrect("chatsSearch"))
        compose.onNodeWithTag("chatsSearch").performTextInput("devs")
        waitFor("join:ch-public")
        tap("join:ch-public")
        waitUntil { navigator.state.top == AppScreen.ChatThread("ch-public", "O") }
        assertTrue("POST channels/ch-public/join" in node.chatCalls())
        compose.onNodeWithTag("back").performClick()
        waitFor("chatsNewGroup")
        tap("chatsNewGroup")
        waitFor("newGroupSheet")
        assertTrue(hasTextNode("Add 2 to 7 people to start a group conversation."))
        assertFalse("people are found by name", compose.mayCorrect("groupSearch"))
        compose.onNodeWithTag("groupSearch").performTextInput("spike")
        waitFor("person:spike-bob")
        tap("person:spike-bob")
        waitFor("chip:spike-bob")
        compose.onNodeWithTag("groupSearch").performTextInput("carol")
        waitFor("person:spike-carol")
        tap("person:spike-carol")
        waitFor("chip:spike-carol")
        tap("groupCreate")
        waitUntil { (navigator.state.top as? AppScreen.ChatThread)?.type == "G" }
        assertEquals(listOf("spike-bob", "spike-carol"), node.body(node.chat.sent.last { it.url.endsWith("/group") })["usernames"]!!.toString().removeSurrounding("[", "]").split(",").map { it.trim('"') })
    }

    /** RN LinkPreview: the first line of a card says where it goes, also for TalkBack (the card is one element). */
    @Test
    fun aLinkCardStartsWithItsSite() {
        node.signIn()
        launch()
        waitFor("chatRow:ch-ecency")
        compose.onNodeWithTag("chatRow:ch-ecency").performClick()
        waitFor("linkCard")
        val words = compose.onNodeWithTag("linkCard").fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.Text].map { it.text }
        assertEquals(listOf("ECENCY.COM", "Fixture post", "A synthetic post for the demo."), words)
    }

    /** The messages stay when they cannot be read again, or not further back: the screen says so and offers Retry. */
    @Test
    fun messagesThatCannotBeReadAgainOrFurtherBackSaySo() {
        node.chat.seedHistory("ch-ecency", 60)
        node.signIn()
        launch()
        waitFor("chatRow:ch-ecency")
        compose.onNodeWithTag("chatRow:ch-ecency").performClick()
        waitFor("unreadMarker")
        node.chat.refusePages()
        waitUntil {
            compose.onNodeWithTag("messages").performScrollToKey("footer")
            exists("olderError")
        }
        assertTrue(hasTextNode("Request failed (502)"))
        assertFalse(exists("noMore"))
        assertFalse("the newest messages are as they were read", exists("refreshError"))
        // at the oldest end the list goes no further, so the swipe is a pull
        compose.onNodeWithTag("messages").performTouchInput { swipeDown() }
        waitFor("refreshError")
        assertTrue(exists("messages") && exists("composer"))
        compose.assertAccessible("messages that could not be read again")
        node.chat.refuse.clear()
        compose.onNodeWithTag("refreshError:retry").performClick()
        waitUntil { !exists("refreshError") && !exists("olderError") }
    }

    /** With no message to stand over, the error has its own Retry. */
    @Test
    fun aConversationThatDidNotLoadCanBeAskedForAgain() {
        node.signIn()
        launch()
        waitFor("chatRow:ch-ecency")
        node.chat.refusePages()
        compose.onNodeWithTag("chatRow:ch-ecency").performClick()
        waitFor("threadEmpty:retry")
        assertTrue(hasTextNode("Request failed (502)"))
        compose.assertAccessible("a conversation that did not load")
        node.chat.refuse.clear()
        compose.onNodeWithTag("threadEmpty:retry").performClick()
        waitFor("messages")
        waitUntil { !exists("threadEmpty") }
    }

    /** Opened by its id alone, as a link opens it: the reader is asked, and what they tap decides. */
    @Test
    fun aLinkToAChannelTheReaderIsNotInAsksBeforeItJoins() {
        node.signIn()
        launch()
        waitFor("chatRow:ch-ecency")
        compose.runOnUiThread { navigator.push(AppScreen.ChatThread("ch-public")) }
        waitFor("joinPrompt")
        assertTrue(hasTextNode("You need to join this channel to view messages."))
        assertFalse("nothing to write to", exists("composer"))
        assertFalse("nobody to list", exists("members"))
        compose.assertAccessible("the question to join")
        assertFalse(node.chatCalls().any { it.startsWith("POST channels/ch-public") })
        // it does not work: the reason stands there, and the button stays
        node.chat.refuse["ch-public/join"] = 502 to "{}"
        compose.onNodeWithTag("joinChannel").performClick()
        waitUntil { hasTextNode("Request failed (502)") }
        assertTrue(exists("joinChannel"))
        node.chat.refuse.clear()
        compose.onNodeWithTag("joinChannel").performClick()
        waitFor("composer")
        waitUntil { hasTextNode("Public channel you have not joined.") && hasTextNode("Hive Devs") }
        assertFalse(exists("joinPrompt"))
        assertEquals(2, node.chatCalls().count { it == "POST channels/ch-public/join" })
    }

    /** A group opened by its id, as a restored one is, that the reader is not in any more: it says so, and nobody joins a group. */
    @Test
    fun aGroupTheReaderIsNotInOffersNothing() {
        node.chat.refuse["ch-group/posts"] = 403 to """{"error":"forbidden"}"""
        node.signIn()
        launch()
        waitFor("chatRow:ch-group")
        compose.runOnUiThread { navigator.push(AppScreen.ChatThread("ch-group", "G")) }
        waitFor("joinPrompt")
        assertTrue(hasTextNode("You don't have access to this conversation."))
        for (button in listOf("joinChannel", "members", "pinned", "groupOptions", "composer")) assertFalse(button, exists(button))
        // in it again, all is offered
        node.chat.refuse.clear()
        compose.runOnUiThread { navigator.pop(); navigator.push(AppScreen.ChatThread("ch-group", "G")) }
        waitFor("composer")
        waitFor("groupOptions")
        assertTrue(exists("members"))
    }

    /** Taken out while a sheet of the conversation is open: what it offers is gone with the conversation. */
    @Test
    fun anOpenSheetClosesWhenTheConversationIsGone() {
        node.signIn()
        launch()
        waitFor("chatRow:ch-group")
        compose.onNodeWithTag("chatRow:ch-group").performClick()
        waitFor("groupOptions")
        tap("groupOptions")
        waitFor("chatOptionsSheet")
        node.chat.refuse["/ch-group/"] = 403 to """{"error":"forbidden"}"""
        // the connection comes back and the conversation is read again
        node.chat.dropSockets()
        waitFor("joinPrompt")
        waitUntil { !exists("chatOptionsSheet") }
    }

    @Test
    fun aChannelTheReaderCannotJoinSaysSo() {
        node.signIn()
        launch()
        waitFor("chatRow:ch-ecency")
        node.chat.refuse["ch-public/join"] = 403 to """{"error":"forbidden"}"""
        compose.runOnUiThread { navigator.push(AppScreen.ChatThread("ch-public")) }
        waitFor("joinChannel")
        compose.onNodeWithTag("joinChannel").performClick()
        waitUntil { hasTextNode("You don't have access to this conversation.") }
        assertFalse(exists("joinChannel"))
        assertFalse(exists("composer"))
    }

    /** #3602 and #3603: "Ask Esie" opens her conversation; her name carries the official badge in the header, her messages and the list. */
    @Test
    fun askEsieOpensHerConversationMarkedOfficial() {
        node.signIn()
        launch(AppTab.FEED)
        // the header is drawn after the first frames: on a slow runner it is not there yet (#3639)
        waitFor("account")
        compose.onNodeWithTag("account").performClick()
        waitFor("drawer")
        compose.onNodeWithTag("menu:ask_esie").performScrollTo().performClick()
        waitUntil { navigator.state.top == AppScreen.ChatThread("ch-dm-esie", "D") }
        assertFalse(navigator.state.drawerOpen)
        waitFor("threadTitle")
        compose.onNodeWithTag("threadTitle", useUnmergedTree = true).assertTextContains("esie")
        waitUntil { compose.onAllNodes(hasTestTag("officialBadge"), useUnmergedTree = true).fetchSemanticsNodes().size == 2 }
        // read as "Official Ecency account", never as a bare "Official"
        val labels = compose.onAllNodes(hasTestTag("officialBadge"), useUnmergedTree = true).fetchSemanticsNodes()
            .map { it.config[androidx.compose.ui.semantics.SemanticsProperties.ContentDescription] }
        assertEquals(List(2) { listOf("Official Ecency account") }, labels)
        assertTrue(node.chatCalls().contains("POST direct"))
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithTag("bottomTab:CHATS").performClick()
        waitFor("chatRow:ch-dm-esie")
        // only Esie's row is official: spike-alice's direct message is not
        assertEquals(1, compose.onAllNodes(hasTestTag("officialBadge"), useUnmergedTree = true).fetchSemanticsNodes().size)
        assertTrue(compose.onAllNodes(hasTestTag("chatRow:ch-dm-alice").and(androidx.compose.ui.test.hasAnyDescendant(hasTestTag("officialBadge"))), useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
    }

    /** The chat server refuses the sign-in: a notice in the list (not floating), and no Esie button. */
    @Test
    fun aRefusedConnectionShowsTheOfflineNoticeAndNoEsieButton() {
        node.chat.refuseSignIn()
        node.signIn()
        launch()
        waitFor("chatsOffline")
        assertTrue(hasTextNode(com.ecency.core.app.ChatsModel.CONNECTING))
        assertFalse(exists("chatsStatus"))
        assertFalse(exists("chatsEsieFab"))
    }

    /** The round Esie button over the list opens her direct message, as "Ask Esie" does. */
    @Test
    fun theEsieButtonOpensHerConversation() {
        node.signIn()
        launch()
        waitFor("chatRow:ch-ecency")
        waitFor("chatsEsieFab")
        val fab = compose.onNodeWithTag("chatsEsieFab")
        fab.assert(androidx.compose.ui.test.hasContentDescription("Chat with Esie"))
        val box = fab.fetchSemanticsNode().boundsInRoot
        val density = compose.activity.resources.displayMetrics.density
        assertEquals(56f, box.width / density, 0.5f)
        fab.performClick()
        waitUntil { navigator.state.top == AppScreen.ChatThread("ch-dm-esie", "D") }
        assertTrue(node.chatCalls().contains("POST direct"))
    }

    @Test
    fun aDirectMessageWarnsAndChatPrivacyIsASetting() {
        node.signIn()
        launch()
        waitFor("chatRow:ch-dm-alice")
        compose.onNodeWithTag("chatRow:ch-dm-alice").performClick()
        waitFor("dmWarning")
        assertTrue(hasTextNode("New conversation - Stay safe"))
        compose.onNodeWithTag("dmWarningClose").performClick()
        waitUntil { !exists("dmWarning") }
        navigator.push(AppScreen.Settings)
        waitFor("settings:dmPrivacy")
        waitUntil { hasTextNode("Everyone") }
        compose.onNodeWithTag("settings:dmPrivacy").performClick()
        waitFor("dmPrivacy:FOLLOWERS")
        tap("dmPrivacy:FOLLOWERS")
        waitUntil { node.chat.privacy == "followers" }
        compose.onNodeWithTag("settings:dmPrivacy:value", useUnmergedTree = true).assertTextContains("Only people I follow")
    }

    /** Nothing says who may write before the choice was read. */
    @Test
    fun whoMayWriteIsShownOnceItWasRead() {
        node.signIn()
        node.chat.privacy = "none"
        node.chat.refuse["me/dm-privacy"] = 502 to "{}"
        launch()
        waitFor("chatRow:ch-dm-alice")
        compose.runOnUiThread { navigator.push(AppScreen.Settings) }
        waitFor("settings:dmPrivacy:retry")
        assertFalse(hasTextNode("Everyone"))
        node.chat.refuse.clear()
        compose.onNodeWithTag("settings:dmPrivacy:retry").performClick()
        waitFor("settings:dmPrivacy")
        waitUntil { hasTextNode("No one") }
        assertFalse(exists("settings:dmPrivacy:retry"))
    }

    @Test
    fun nothingOfAConversationShowsBehindTheLock() {
        node.signIn(pin = "1234")
        launch()
        waitFor("pinKey1")
        "1234".forEach { compose.onNodeWithTag("pinKey$it").performClick() }
        waitFor("chatRow:ch-ecency")
        compose.onNodeWithTag("chatRow:ch-ecency").performClick()
        waitFor("messages")
        env.appLock.onBackground()
        node.mono += env.security.lockTimeoutMillis + 1
        env.appLock.onForeground()
        waitUntil { env.appLock.current.hidesContent }
        waitUntil { !exists("messages") }
        assertFalse(exists("chatThread"))
        assertFalse(hasTextNode("Has anyone tried"))
    }

    /**
     * #3636: a 40 character channel name at font scale 2 on a 360 dp phone keeps whole words (a line ends between
     * words, or the last one shown ends in an ellipsis) and the favourite star stays in view beside or under it.
     */
    @Test
    @Config(qualifiers = "w360dp-h740dp")
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun aLongFavouriteChannelNameAtFontScale2KeepsWholeWordsAndTheStar() {
        val name = "Hive Photography Contest Winners Gallery"
        assertEquals(40, name.length)
        node.chat.rename("ch-photo", name)
        node.signIn()
        launch(fontScale = 2f)
        waitFor("chatRow:ch-photo")
        val title = compose.onAllNodes(hasText(name), useUnmergedTree = true).fetchSemanticsNodes().single()
        val results = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        title.config[androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult].action!!(results)
        val r = results.single()
        val lines = (0 until r.lineCount).map { name.substring(r.getLineStart(it), r.getLineEnd(it)) }
        for (i in 0 until r.lineCount) {
            val end = r.getLineEnd(i)
            val ellipsized = r.isLineEllipsized(i)
            val betweenWords = end == name.length || name[end - 1] == ' ' || name[end] == ' '
            assertTrue("line $i of $lines ends inside a word", betweenWords || (ellipsized && i == r.lineCount - 1))
        }
        val row = compose.onNodeWithTag("chatRow:ch-photo").fetchSemanticsNode().boundsInRoot
        val star = compose.onAllNodes(androidx.compose.ui.test.hasContentDescription(com.ecency.core.app.ChatUiCopy.FAVORITE), useUnmergedTree = true)
            .fetchSemanticsNodes().map { it.boundsInRoot }.firstOrNull { it.overlaps(row) }
        assertTrue("the favourite star is in the row $row", star != null)
        star!!
        val text = title.boundsInRoot
        assertTrue("the star is drawn: $star", star.width > 0f && star.height > 0f)
        assertTrue("the star is inside the row $row: $star", star.left >= row.left - 0.5f && star.right <= row.right + 0.5f && star.top >= row.top - 0.5f && star.bottom <= row.bottom + 0.5f)
        assertFalse("the star does not cover the name $text: $star", star.overlaps(text.deflate(0.5f)))
    }

    // A short window (a phone with the keyboard up, or larger text): a sheet's last control must stay reachable by a
    // real tap (performScrollTo, then performClick).

    private fun openMessageOptionsOnAShortWindow() {
        node.signIn()
        launch(fontScale = 1.3f, state = NavState(tab = AppTab.CHATS).push(AppScreen.ChatThread("ch-ecency", "O")))
        waitFor("messages")
        waitUntil { runCatching { compose.onNodeWithTag("messages").performScrollToKey("m:p4") }.isSuccess }
        waitFor("message:p4")
        compose.onNodeWithTag("bubble:p4").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnLongClick)
        waitFor("option:COPY")
    }

    @Test
    @Config(qualifiers = "w360dp-h400dp")
    fun onAShortWindowTheMessageOptionsScrollToTheLastOption() {
        openMessageOptionsOnAShortWindow()
        val last = compose.onAllNodes(androidx.compose.ui.test.SemanticsMatcher("an option") { it.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.TestTag)?.startsWith("option:") == true })
            .fetchSemanticsNodes().last().config[androidx.compose.ui.semantics.SemanticsProperties.TestTag]
        compose.awaitScrolledTo(last).performClick()
        waitUntil { !exists("chatOptionsSheet") }
    }

    @Test
    @Config(qualifiers = "w360dp-h400dp")
    fun aLongTranslationOfAMessageScrollsInItsSheet() {
        node.translation = """{"translatedText":"${(1..80).joinToString("\\n") { "Translated line $it" }}"}"""
        openMessageOptionsOnAShortWindow()
        compose.awaitScrolledTo("option:TRANSLATE").performClick()
        waitUntil { compose.onAllNodes(hasTestTag("chatTranslated") and hasText("Translated line 80", substring = true), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(androidx.compose.ui.test.hasScrollAction() and androidx.compose.ui.test.hasAnyDescendant(hasTestTag("chatTranslated")), useUnmergedTree = true).assertExists()
    }

    @Test
    @Config(qualifiers = "w360dp-h400dp")
    fun onAShortWindowANewGroupWithPeopleChosenScrollsToCreate() {
        node.signIn()
        launch(fontScale = 1.3f)
        waitFor("chatsNewGroup")
        tap("chatsNewGroup")
        waitFor("newGroupSheet")
        compose.awaitScrolledTo("groupSearch").performTextInput("spike")
        waitFor("person:spike-bob")
        tap("person:spike-bob")
        waitFor("chip:spike-bob")
        compose.onNodeWithTag("groupSearch").performTextInput("carol")
        waitFor("person:spike-carol")
        tap("person:spike-carol")
        waitFor("chip:spike-carol")
        compose.onNodeWithTag("groupCreate").performScrollTo().assertIsDisplayed().performClick()
        waitUntil { (navigator.state.top as? AppScreen.ChatThread)?.type == "G" }
    }

    @Test
    @Config(qualifiers = "w360dp-h400dp")
    fun onAShortWindowTheRenameSheetScrollsToSaveAndCancel() {
        node.signIn()
        launch(fontScale = 1.3f)
        waitFor("chatOptions:ch-group")
        tap("chatOptions:ch-group")
        waitFor("option:RENAME")
        tap("option:RENAME")
        waitFor("renameSheet")
        // Cancel, the sheet's last control, closes it and renames nothing
        compose.awaitScrolledTo("renameField").performTextInput("Not this")
        compose.awaitScrolledTo("renameCancel").performClick()
        waitUntil { !exists("renameSheet") }
        assertTrue(node.chatCalls().none { it.endsWith("channels/ch-group/name") })
        tap("chatOptions:ch-group")
        waitFor("option:RENAME")
        tap("option:RENAME")
        waitFor("renameSheet")
        compose.awaitScrolledTo("renameField").performTextReplacement("Reading circle")
        compose.awaitScrolledTo("renameSave").performClick()
        waitUntil { node.chatCalls().any { it.endsWith("channels/ch-group/name") } }
        waitUntil { !exists("renameSheet") }
    }
}
