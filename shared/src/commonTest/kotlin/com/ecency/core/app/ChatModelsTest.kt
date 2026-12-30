package com.ecency.core.app

import com.ecency.core.api.FakeTransport
import com.ecency.core.api.chat.ChatApi
import com.ecency.core.api.chat.ChatChannel
import com.ecency.core.api.chat.ChatApiException
import com.ecency.core.api.chat.DmPrivacy
import com.ecency.core.api.ecency.ImageUploadTransport
import com.ecency.core.api.rpc.HttpResult
import com.ecency.core.auth.AuthException
import com.ecency.core.auth.AuthHttpRequest
import com.ecency.core.auth.HasSocket
import com.ecency.core.auth.HasSocketFactory
import com.ecency.core.auth.HasSocketRefused
import com.ecency.core.hive.GoldenVectors
import com.ecency.core.secure.AuthType
import com.ecency.core.secure.KeyVault
import com.ecency.core.secure.PinLock
import com.ecency.core.secure.VaultAccount
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import com.ecency.core.api.chat.ChatPostsPage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import com.ecency.core.l10n.L
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ChatFixture(
    private val scope: TestScope,
    users: List<String> = listOf(USER),
    pin: String? = null,
    val team: List<Pair<String, String>> = emptyList(),
    /** The communities whose channels the server says the viewer moderates (`canModerate`). */
    moderates: Set<String> = emptySet(),
    renderWrap: (CoroutineDispatcher) -> CoroutineDispatcher = { it },
) {
    /** Holds the answer to every linked post read from the chain until it completes. */
    var holdPosts: CompletableDeferred<Unit>? = null

    /** The title of the linked post on the chain. */
    var linkedTitle = "Fixture post"

    val app = TestApp(scope, renderWrap = renderWrap) { request ->
        if (request.method == "bridge.get_post") holdPosts?.await()
        TestApp.chain(request) ?: when (request.method) {
            "bridge.get_post" -> FakeTransport.result(
                request,
                """{"author":"spike-alice","permlink":"fake-post-1","title":"$linkedTitle","body":"A synthetic body of the fixture post.","json_metadata":{"description":"Made-up summary"},"created":"2026-10-01T00:00:00","category":"hive"}""",
            )
            "bridge.get_community" -> FakeTransport.result(
                request,
                """{"name":"hive-125125","title":"Ecency","team":[${team.joinToString(",") { "[\"${it.first}\",\"${it.second}\",\"\"]" }}]}""",
            )
            else -> HttpResult(500, "")
        }
    }
    /** How far the server's clock is ahead of the phone's. */
    var serverAhead = 0L
    val chat = DemoChat { app.clock() + serverAhead }
    val env get() = app.env

    /** Answers before [chat] (a test refuses one call); null passes the request on. */
    var before: ((AuthHttpRequest) -> HttpResult?)? = null

    init {
        val vault = KeyVault(app.store)
        users.forEach { vault.save(VaultAccount(it, AuthType.POSTING_KEY, postingKey = GoldenVectors.WIF, accessToken = "token-$it")) }
        users.firstOrNull()?.let { vault.setCurrentUsername(it) }
        if (pin != null) PinLock(vault, 16).setPin(pin)
        app.authBackend.rest = { request -> before?.invoke(request) ?: chat.http(request)?.let { it.copy(headers = it.headers + ("date" to serverDate())) } ?: HttpResult(503, "{}") }
        app.relay.chat = HasSocketFactory { chat.socket() }
        chat.moderates += moderates
        app.clock = { TestApp.NOW + scope.testScheduler.currentTime }
    }

    fun start() {
        env.session.start()
        env.appLock.start()
        env.chat.start()
        idle()
    }

    /**
     * The next request [matching] gets the answer the server had when it was sent, delivered only when the returned
     * signal completes (a slow network: the answer is older than what happens meanwhile).
     */
    fun holdNext(matching: (AuthHttpRequest) -> Boolean): kotlinx.coroutines.CompletableDeferred<Unit> {
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        var armed = true
        var snapshot: Pair<AuthHttpRequest, HttpResult>? = null
        app.authBackend.gate = { r ->
            if (armed && matching(r)) {
                armed = false
                snapshot = r to (chat.http(r) ?: HttpResult(503, "{}"))
                release.await()
            }
        }
        val previous = before
        before = { r -> snapshot?.takeIf { it.first === r }?.second?.also { snapshot = null } ?: previous?.invoke(r) }
        return release
    }

    /** The server's clock as its answers carry it ("06 Oct 2026 07:28:00 GMT"). */
    private fun serverDate(): String {
        val (day, time) = kotlin.time.Instant.fromEpochMilliseconds((app.clock() + serverAhead) / 1000 * 1000).toString().removeSuffix("Z").split("T")
        val (year, month, date) = day.split("-")
        val names = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
        return "$date ${names[month.toInt() - 1]} $year $time GMT"
    }

    /** What the app said since the last look, oldest first. */
    fun toasts(): List<String> = buildList {
        while (true) { val t = env.ui.current.toast ?: break; add(t.text); env.ui.dismiss(t.id) }
    }

    fun idle() = scope.testScheduler.advanceUntilIdle()

    /** Moves the clock by [millis] and runs what is due (an open websocket keeps the scheduler busy forever). */
    fun run(millis: Long = 0) {
        scope.testScheduler.advanceTimeBy(millis)
        scope.testScheduler.runCurrent()
    }

    fun chatRequests(): List<AuthHttpRequest> = chat.sent.toList()

    fun paths(): List<String> = chatRequests().map { "${it.method} ${it.url.substringAfter("/api/mattermost/")}" }

    fun body(r: AuthHttpRequest) = Json.parseToJsonElement(r.body ?: "{}").jsonObject

    companion object {
        const val USER = "spike-zed"
    }
}

class ChatSessionTest {
    @Test
    fun bootstrapSendsTheAccessTokenToEcencyAndIsReusedFor30Seconds() = runTest {
        val f = ChatFixture(this)
        f.start()
        f.env.chat.session(ChatFixture.USER)
        val boot = f.chatRequests().last { it.url.endsWith("/bootstrap") }
        assertEquals("https://ecency.com/api/mattermost/bootstrap", boot.url)
        assertEquals("token-${ChatFixture.USER}", f.body(boot)["accessToken"]!!.jsonPrimitive.content)
        assertEquals(ChatFixture.USER, f.body(boot)["username"]!!.jsonPrimitive.content)
        assertNull(boot.headers[ChatApi.TOKEN_HEADER], "the bootstrap carries no chat token")
        val made = f.env.chat.bootstraps
        f.env.chat.session(ChatFixture.USER)
        assertEquals(made, f.env.chat.bootstraps, "reused within 30 s")
        f.run(ChatService.CACHE_MILLIS + 1)
        f.env.chat.session(ChatFixture.USER)
        assertEquals(made + 1, f.env.chat.bootstraps, "asked again after 30 s")
        // every other chat call carries the token, to Ecency only
        assertTrue(f.chatRequests().filter { !it.url.endsWith("/bootstrap") }.all { it.headers[ChatApi.TOKEN_HEADER] == "demo-chat-token" })
        assertTrue(f.chatRequests().all { it.url.startsWith("https://ecency.com/api/mattermost/") })
    }

    @Test
    fun concurrentCallersShareOneBootstrapAndALogoutVoidsIt() = runTest {
        val f = ChatFixture(this)
        val gate = CompletableDeferred<Unit>()
        f.app.authBackend.gate = { if (it.url.endsWith("/bootstrap")) gate.await() }
        f.env.session.start()
        f.env.appLock.start()
        f.idle()
        val a = async { f.env.chat.session(ChatFixture.USER) }
        val b = async { f.env.chat.session(ChatFixture.USER) }
        f.run()
        gate.complete(Unit)
        assertEquals(a.await().token, b.await().token)
        assertEquals(1, f.env.chat.bootstraps)

        // a logout while a bootstrap is on the way: its token is neither used nor kept
        val gate2 = CompletableDeferred<Unit>()
        f.app.authBackend.gate = { if (it.url.endsWith("/bootstrap")) gate2.await() }
        f.run(ChatService.CACHE_MILLIS + 1)
        val c = async { runCatching { f.env.chat.session(ChatFixture.USER) } }
        f.run()
        f.env.chat.forget(listOf(ChatFixture.USER))
        gate2.complete(Unit)
        assertTrue(c.await().exceptionOrNull() is AuthException.NotSignedIn)

        // two callers wait on one bootstrap and the account logs out meanwhile: neither gets the token
        val gate3 = CompletableDeferred<Unit>()
        f.app.authBackend.gate = { if (it.url.endsWith("/bootstrap")) gate3.await() }
        val first = async { runCatching { f.env.chat.session(ChatFixture.USER) } }
        val joined = async { runCatching { f.env.chat.session(ChatFixture.USER) } }
        f.run()
        f.env.chat.forget(listOf(ChatFixture.USER))
        gate3.complete(Unit)
        assertTrue(first.await().exceptionOrNull() is AuthException.NotSignedIn)
        assertTrue(joined.await().exceptionOrNull() is AuthException.NotSignedIn, "the joined waiter got a voided token")
        f.app.authBackend.gate = null
        val made = f.env.chat.bootstraps
        f.env.chat.session(ChatFixture.USER)
        assertEquals(made + 1, f.env.chat.bootstraps, "nothing of the voided answer was cached")
    }

    @Test
    fun aLoggedOutAccountsChatTokenIsGone() = runTest {
        val f = ChatFixture(this, users = listOf(ChatFixture.USER, "spike-yan"))
        f.start()
        f.env.chat.session("spike-yan")
        f.env.chat.hint("ch-dm-x", ChatHint(null, "Seen by spike-yan", emptyMap()), "spike-yan")
        f.env.chat.dismissWarning("ch-dm-x", "spike-yan")
        f.env.chat.rememberRename("ch-group", "Named by spike-yan", "spike-yan")
        // what the account that stays saw
        f.env.chat.hint("ch-dm-mine", ChatHint(null, "Seen by ${ChatFixture.USER}", emptyMap()), ChatFixture.USER)
        f.env.chat.dismissWarning("ch-dm-mine", ChatFixture.USER)
        f.env.chat.rememberRename("ch-mine", "Named by ${ChatFixture.USER}", ChatFixture.USER)
        f.env.session.logout("spike-yan")
        f.idle()
        // what the departed account saw of its channels goes with it
        assertEquals(setOf("ch-dm-mine"), f.env.chat.hints.keys)
        assertTrue(!f.env.chat.warningDismissed("ch-dm-x"))
        assertEquals(null, f.env.chat.withNewerRenames(listOf(ChatChannel("ch-group")), 0).single().groupName)
        // the account that stays keeps its own
        assertTrue(f.env.chat.warningDismissed("ch-dm-mine"))
        assertEquals("Named by ${ChatFixture.USER}", f.env.chat.withNewerRenames(listOf(ChatChannel("ch-mine")), 0).single().groupName)
        // the cached token went with the account: nothing answers for it any more
        assertFailsWith<ChatApiException> { f.env.chat.session("spike-yan") }
    }

    @Test
    fun aRequestFinishingAfterASwitchBelongsToTheAccountItStartedFor() = runTest {
        val f = ChatFixture(this, users = listOf(ChatFixture.USER, "spike-yan"))
        f.start()
        val answer = CompletableDeferred<Unit>()
        f.app.authBackend.gate = { if (it.url.endsWith("/api/mattermost/direct")) answer.await() }
        val opened = async { f.env.chat.openDirect("spike-bob") }
        f.idle()
        f.env.session.switchTo("spike-yan")
        f.idle()
        answer.complete(Unit)
        val id = opened.await()
        f.app.authBackend.gate = null
        assertTrue(id in f.env.chat.hints)
        // the hint is the first account's: it leaves with that account, not with the one current when it arrived
        f.env.session.logout(ChatFixture.USER)
        f.idle()
        assertTrue(id !in f.env.chat.hints, "what the departed account's request found went with it")
    }

    @Test
    fun aRefusedTokenBootstrapsAgainOnce() = runTest {
        val f = ChatFixture(this)
        f.start()
        var refusals = 1
        f.before = { r -> if (r.url.endsWith("/channels") && refusals-- > 0) HttpResult(401, """{"error":"unauthorized"}""") else null }
        val made = f.env.chat.bootstraps
        val channels = f.env.chat.call(ChatFixture.USER) { f.env.chat.api.channels(it.token) }
        assertTrue(channels.isNotEmpty())
        assertEquals(made + 1, f.env.chat.bootstraps)
        // a second refusal in a row is the answer
        refusals = 2
        assertFailsWith<ChatApiException> { f.env.chat.call(ChatFixture.USER) { f.env.chat.api.channels(it.token) } }
    }

    @Test
    fun aCallUsesTheSessionItHasWhateverItsAge() = runTest {
        val f = ChatFixture(this)
        f.start()
        val made = f.env.chat.bootstraps
        assertEquals(1, made, "the badge signed in")
        repeat(3) {
            f.run(ChatService.CACHE_MILLIS + 10_000)
            f.env.chat.call(ChatFixture.USER) { f.env.chat.api.channels(it.token) }
        }
        assertEquals(made, f.env.chat.bootstraps, "no call signed in again")
        // a logout drops the session at any age
        f.env.chat.forget(listOf(ChatFixture.USER))
        f.env.chat.call(ChatFixture.USER) { f.env.chat.api.channels(it.token) }
        assertEquals(made + 1, f.env.chat.bootstraps)
    }

    @Test
    fun twoRefusalsOfOneSessionSignInOnce() = runTest {
        val f = ChatFixture(this)
        f.start()
        val made = f.env.chat.bootstraps
        val refused = f.env.chat.session(ChatFixture.USER)
        val late = CompletableDeferred<Unit>()
        val seen = mutableListOf<Boolean>()
        suspend fun ask(hold: CompletableDeferred<Unit>?) = f.env.chat.call(ChatFixture.USER) { session ->
            seen += session === refused
            if (session === refused) {
                hold?.await()
                throw ChatApiException(401, "unauthorized")
            }
            session.token
        }
        val slow = async { ask(late) }
        f.run()
        ask(null)
        assertEquals(made + 1, f.env.chat.bootstraps)
        // the second refusal of the same session arrives when the new one is there already
        late.complete(Unit)
        slow.await()
        assertEquals(listOf(true, true, false, false), seen)
        assertEquals(made + 1, f.env.chat.bootstraps, "the late refusal used the session made for the first")
    }

    @Test
    fun aRefusalThatArrivesAfterTheLogoutSignsNobodyIn() = runTest {
        val f = ChatFixture(this)
        f.start()
        val answer = CompletableDeferred<Unit>()
        val call = async { runCatching { f.env.chat.call(ChatFixture.USER) { answer.await(); throw ChatApiException(401, "unauthorized") } } }
        f.run()
        f.env.session.logout(ChatFixture.USER)
        f.idle()
        val asked = f.chatRequests().size
        answer.complete(Unit)
        assertTrue(call.await().isFailure)
        assertEquals(asked, f.chatRequests().size, "nothing is asked for an account that left")
    }

    @Test
    fun noTokenLeavesForAHostThatIsNotEcencys() = runTest {
        val f = ChatFixture(this)
        f.env.setChatHost("https://chat.example.org")
        assertEquals("https://ecency.com", f.env.chatHost)
        f.env.setChatHost("http://ecency.com")
        assertEquals("https://ecency.com", f.env.chatHost)
        f.env.setChatHost("https://api.ecency.com/")
        assertEquals("https://api.ecency.com", f.env.chatHost)
        f.env.setChatHost("https://ECENCY.com")
        assertEquals("https://ecency.com", f.env.chatHost, "lower case")
        // only a bare https host: no port (not even the default one), path, query, fragment or user info
        for (h in listOf(
            "https://api.ecency.com:443", "https://api.ecency.com:0443", "https://api.ecency.com:8443", "https://api.ecency.com/path",
            "https://api.ecency.com/api/", "https://api.ecency.com?x", "https://api.ecency.com#frag", "https://user@api.ecency.com",
            "https://api.ecency.com@evil.com", "https://api.ecency.com.", "https://api.ecеncy.com", "wss://api.ecency.com",
        )) {
            f.env.setChatHost(h)
            assertEquals("https://ecency.com", f.env.chatHost, "accepted: $h")
            assertFalse(ChatApi(f.app.authBackend.http, h).trusted, "trusted: $h")
        }
        val api = ChatApi(f.app.authBackend.http, "https://chat.example.org")
        assertFalse(api.trusted)
        assertNull(api.websocketUrl("t"))
        val sent = f.chatRequests().size
        assertFailsWith<ChatApiException> { api.bootstrap("secret", null, "x") }
        assertFailsWith<ChatApiException> { api.channels("t") }
        assertEquals(sent, f.chatRequests().size, "nothing was sent")
        assertEquals("wss://ecency.com/api/mattermost/websocket?token=a%2Bb", ChatApi(f.app.authBackend.http, "https://ecency.com").websocketUrl("a+b"))
    }

    @Test
    fun theBadgeCountsUnreadChannelsOnlyWhileUnlockedAndFollowsTheAccount() = runTest {
        val f = ChatFixture(this, users = listOf(ChatFixture.USER, "spike-yan"), pin = "1234")
        f.start()
        assertTrue(f.chatRequests().isEmpty(), "nothing is asked while locked")
        assertEquals(0, f.env.badges.current.chats)
        "1234".forEach { f.env.appLock.enterDigit(it.digitToInt()) }
        f.idle()
        // Ecency 3, the direct message 1, the group 1; the favourite is read, the muted channel never counts
        assertEquals(5, f.env.badges.current.chats)
        // a failed read keeps the count
        f.before = { r -> if (r.url.endsWith("/channels")) HttpResult(502, "") else null }
        f.env.chat.onForeground()
        f.idle()
        assertEquals(5, f.env.badges.current.chats)
        f.before = null
        f.env.session.switchTo("spike-yan")
        f.idle()
        assertEquals(5, f.env.badges.current.chats, "the other account's own count")
        assertEquals("spike-yan", f.body(f.chatRequests().last { it.url.endsWith("/bootstrap") })["username"]!!.jsonPrimitive.content)
    }
}

class ChatsListTest {
    private fun list(f: ChatFixture): ChatsModel = f.env.chat.chatsModel().also { it.show(); f.idle() }

    @Test
    fun rowsAreSortedAndTitledAsRnDoes() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = list(f)
        val s = m.current
        assertTrue(s.connected)
        assertEquals(listOf("Photography", "Book club", "spike-alice", "Ecency", "Off topic"), s.rows.map { it.title })
        assertEquals(ChatAvatar.Pair("spike-alice", "spike-bob"), s.rows[1].avatar)
        assertEquals(ChatAvatar.Account("spike-alice"), s.rows[2].avatar)
        assertEquals(ChatAvatar.Account("hive-125125"), s.rows[3].avatar)
        assertEquals(listOf(0L, 1L, 1L, 3L, 0L), s.rows.map { it.unread })
        assertTrue(s.rows.last().muted && s.rows.first().favorite)
        assertEquals("3 minutes ago", s.rows[3].time)
        m.toggleSort()
        assertEquals(listOf("Book club", "Ecency", "Off topic", "Photography", "spike-alice"), m.current.rows.map { it.title })
    }

    @Test
    fun aLastMessageStampedByAServerClockAheadIsNotInTheFuture() = runTest {
        val f = ChatFixture(this)
        f.start()
        f.chat.incoming("ch-ecency", "from a clock ahead", aheadMillis = 8_000)
        val m = list(f)
        assertEquals("a few seconds ago", m.current.rows.first { it.title == "Ecency" }.time)
    }

    @Test
    fun optionsMarkReadFavoriteMuteAndLeave() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = list(f)
        val ecency = m.current.rows.first { it.title == "Ecency" }
        val group = m.current.rows.first { it.title == "Book club" }
        assertEquals(listOf(ChatChannelAction.MARK_READ, ChatChannelAction.FAVORITE, ChatChannelAction.MUTE, ChatChannelAction.LEAVE_CHANNEL), m.actions(ecency))
        assertEquals(
            listOf(ChatChannelAction.MARK_READ, ChatChannelAction.RENAME, ChatChannelAction.FAVORITE, ChatChannelAction.MUTE, ChatChannelAction.LEAVE_CONVERSATION),
            m.actions(group),
        )
        m.perform(ecency, ChatChannelAction.MARK_READ)
        f.idle()
        assertTrue("POST channels/ch-ecency/view" in f.paths())
        assertEquals(0, m.current.rows.first { it.title == "Ecency" }.unread)
        assertEquals(2, f.env.badges.current.chats, "the badge is read again")
        m.perform(m.current.rows.first { it.title == "Ecency" }, ChatChannelAction.FAVORITE)
        f.idle()
        assertEquals("true", f.body(f.chatRequests().last { it.url.endsWith("/favorite") })["favorite"].toString())
        assertEquals("Ecency", m.current.rows.first().title, "favourites first")
        m.perform(m.current.rows.first { it.title == "Book club" }, ChatChannelAction.MUTE)
        f.idle()
        assertTrue(m.current.rows.first { it.title == "Book club" }.muted)
        m.perform(m.current.rows.first { it.title == "spike-alice" }, ChatChannelAction.LEAVE_CONVERSATION)
        f.idle()
        assertTrue("POST channels/ch-dm-alice/leave" in f.paths())
        assertTrue(m.current.rows.none { it.title == "spike-alice" })
        // a refusal shows the server's text
        f.before = { r -> if (r.url.endsWith("/mute")) HttpResult(403, """{"message":"Not allowed here"}""") else null }
        m.perform(m.current.rows.first { it.title == "Ecency" }, ChatChannelAction.MUTE)
        f.idle()
        assertEquals("Not allowed here", m.current.error)
    }

    @Test
    fun aConversationReadOnScreenClearsItsRowOnReturn() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = list(f)
        for ((title, id, type) in listOf(Triple("Ecency", "ch-ecency", "O"), Triple("spike-alice", "ch-dm-alice", "D"), Triple("Book club", "ch-group", "G"))) {
            val row = m.current.rows.first { it.title == title }
            assertTrue(row.unread > 0, "$title starts unread")
            m.open(row)
            val t = f.env.chat.threadModel(id, type).also { it.start(); f.idle() }
            t.setActive(true)
            f.run(1)
            assertTrue("POST channels/$id/view" in f.paths(), "$title is marked read with its own channel id")
            t.setActive(false)
            t.close()
            f.run(1)
            assertEquals(0, m.current.rows.first { it.title == title }.unread, "$title shows no unread count on return, without a refresh")
        }
        assertEquals(listOf(0L, 0L, 0L, 0L, 0L), m.current.rows.map { it.unread })
    }

    @Test
    fun searchJoinAndDirectMessagesOpenTheConversation() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = list(f)
        val sent = f.chatRequests().size
        m.setQuery("H")
        f.idle()
        assertEquals(sent, f.chatRequests().size, "one character asks nothing")
        m.setQuery("HIVE")
        assertEquals("hive", m.current.query)
        f.idle()
        val titles = m.current.channelResults.map { it.title }
        assertTrue("Hive Devs" in titles && "Ecency" in titles, "local and server channels: $titles")
        assertEquals(titles.size, titles.toSet().size)
        m.join(m.current.channelResults.first { it.title == "Hive Devs" })
        f.idle()
        assertEquals(listOf("POST channels/ch-public/join", "POST channels/ch-public/view"), f.paths().filter { "ch-public" in it })
        assertEquals(ChatOpen("ch-public", "O"), m.current.open)
        assertTrue(m.current.rows.any { it.title == "Hive Devs" })
        m.consumeOpen()
        m.setQuery("bob")
        f.idle()
        val bob = m.current.userResults.single()
        assertEquals("spike-bob", bob.title)
        m.startDirect(bob)
        f.idle()
        val direct = f.chatRequests().last { it.url.endsWith("/direct") }
        assertEquals("u-spike-bob", f.body(direct)["userId"]!!.jsonPrimitive.content)
        assertEquals(ChatOpen("ch-dm-spike-bob", "D"), m.current.open)
    }

    @Test
    fun aNewGroupOpensAndTheServersRefusalShows() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = list(f)
        val g = f.env.chat.newGroupModel()
        assertFalse(g.current.canCreate)
        g.setTerm("spike")
        f.idle()
        assertEquals(listOf("spike-alice", "spike-bob", "spike-carol", "spike-dave"), g.visible.map { it.username })
        g.add("spike-bob")
        assertEquals("", g.current.term)
        g.add("spike-ghost")
        assertTrue(g.current.canCreate)
        g.create()
        f.idle()
        assertEquals("spike-ghost is not on chat yet.", g.current.error)
        g.remove("spike-ghost")
        g.add("spike-carol")
        g.create()
        f.idle()
        val id = assertNotNull(g.current.createdChannelId)
        m.groupCreated(id)
        f.idle()
        assertEquals(ChatOpen(id, "G"), m.current.open)
        assertTrue(m.current.rows.any { it.id == id })
    }

    @Test
    fun aGroupTakesAtMostSevenOthersAndNeverTheViewer() = runTest {
        val f = ChatFixture(this, users = listOf("spike-bob"))
        f.start()
        val g = f.env.chat.newGroupModel()
        g.setTerm("spike")
        f.idle()
        assertTrue(g.visible.none { it.username == "spike-bob" }, "the viewer is not offered")
        (1..8).forEach { g.add("spike-p$it") }
        assertEquals(7, g.current.selected.size)
        assertTrue(g.current.atLimit)
        assertEquals("A group can have up to 7 other people.", g.current.placeholder)
        val sent = f.chatRequests().size
        g.setTerm("spike")
        f.idle()
        assertEquals(sent, f.chatRequests().size, "a full group searches no more")
    }

    @Test
    fun renamesReachTheListAndRefusalsShowRnsText() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = list(f)
        val r = f.env.chat.renameModel("ch-group", "Book club")
        assertFalse(r.current.canSave, "unchanged")
        r.setValue("🙂".repeat(65))
        assertTrue(r.current.tooLong)
        assertEquals("A group name can be up to 64 characters.", r.current.message)
        assertFalse(r.current.canSave)
        val before = f.chatRequests().size
        r.save()
        f.idle()
        assertEquals(before, f.chatRequests().size, "a name over 64 characters is never sent")
        r.setValue(" Readers ")
        f.before = { req -> if (req.url.endsWith("/name")) HttpResult(403, """{"error":"forbidden","code":"not_owner"}""") else null }
        r.save()
        f.idle()
        assertEquals(ChatRenameState.NOT_OWNER, r.current.error)
        f.before = { req -> if (req.url.endsWith("/name")) HttpResult(500, "{}") else null }
        r.save()
        f.idle()
        assertEquals(ChatRenameState.FAILED, r.current.error)
        f.before = null
        r.save()
        f.idle()
        assertEquals("Readers", r.current.saved)
        assertEquals("Readers", f.body(f.chatRequests().last { it.url.endsWith("/name") })["name"]!!.jsonPrimitive.content)
        assertTrue(m.current.rows.any { it.title == "Readers" })
        // a list fetch that started before the rename keeps the new name
        m.refresh()
        f.idle()
        assertTrue(m.current.rows.any { it.title == "Readers" })
    }

    @Test
    fun whoMayWriteIsNotGuessedWhenItCannotBeRead() = runTest {
        val f = ChatFixture(this)
        f.start()
        f.chat.privacy = "none"
        f.before = { r -> if (r.url.endsWith("/me/dm-privacy")) HttpResult(502, "") else null }
        val p = f.env.chat.privacyModel()
        p.start()
        assertFalse(p.current.loaded || p.current.failed, "not while it is read")
        f.idle()
        assertFalse(p.current.loaded)
        assertTrue(p.current.failed)
        f.before = null
        p.start()
        assertFalse(p.current.failed, "asked again")
        f.idle()
        assertTrue(p.current.loaded)
        assertEquals(DmPrivacy.NONE, p.current.value)
        // read again on a return: what was read stays when that fails
        f.before = { r -> if (r.url.endsWith("/me/dm-privacy")) HttpResult(502, "") else null }
        p.start()
        f.idle()
        assertTrue(p.current.loaded)
        assertFalse(p.current.failed)
        assertEquals(DmPrivacy.NONE, p.current.value)
        p.close()
    }

    /** An answer that names no choice the app knows is a choice that was not read. */
    @Test
    fun anUnknownAnswerAboutWhoMayWriteIsNotEveryone() = runTest {
        for (answer in listOf("""{"privacy":"x"}""", "{}", "", "<html></html>")) {
            val f = ChatFixture(this)
            f.start()
            f.before = { r -> if (r.url.endsWith("/me/dm-privacy")) HttpResult(200, answer) else null }
            val p = f.env.chat.privacyModel()
            p.start()
            f.idle()
            assertTrue(p.current.failed && !p.current.loaded, "$answer: ${p.current}")
            f.before = null
            p.start()
            f.idle()
            assertTrue(p.current.loaded && !p.current.failed, answer)
            p.close()
        }
    }

    /** Before the choice was read there is nothing to choose from: the row has no value yet. */
    @Test
    fun whoMayWriteIsNotChosenBeforeItWasRead() = runTest {
        val f = ChatFixture(this)
        f.start()
        val read = f.holdNext { it.method == "GET" && it.url.endsWith("/me/dm-privacy") }
        val p = f.env.chat.privacyModel()
        p.start()
        f.run(1)
        p.select(DmPrivacy.NONE)
        assertFalse(p.current.saving)
        read.complete(Unit)
        f.idle()
        assertTrue(f.chatRequests().none { it.method == "PUT" })
        assertEquals(DmPrivacy.ALL, p.current.value)
        assertTrue(p.current.loaded)
        p.close()
    }

    /** Settings closed and opened again while the choice is on its way: it shows that choice, or what is there when it did not go through. */
    @Test
    fun settingsOpenedDuringTheSaveShowTheChoice() = runTest {
        for (fails in listOf(false, true)) {
            val f = ChatFixture(this)
            f.start()
            val first = f.env.chat.privacyModel()
            first.start()
            f.idle()
            val answer = CompletableDeferred<Unit>()
            f.app.authBackend.gate = { r -> if (r.method == "PUT") answer.await() }
            if (fails) f.before = { r -> if (r.method == "PUT") HttpResult(502, "") else null }
            first.select(DmPrivacy.NONE)
            first.close()
            f.run(1)
            val again = f.env.chat.privacyModel()
            again.start()
            f.run(1)
            assertEquals(DmPrivacy.NONE to true, again.current.value to again.current.loaded, "$fails: while it is saved")
            assertTrue(again.current.saving)
            again.select(DmPrivacy.FOLLOWERS)
            answer.complete(Unit)
            f.idle()
            assertEquals(1, f.app.authBackend.sent.count { it.method == "PUT" }, "$fails: one at a time")
            assertEquals(if (fails) DmPrivacy.ALL else DmPrivacy.NONE, again.current.value)
            assertTrue(again.current.loaded && !again.current.saving && !again.current.failed, "$fails: ${again.current}")
            assertEquals(listOf(if (fails) ChatPrivacyModel.FAILED else ChatPrivacyModel.UPDATED), f.toasts())
            again.close()
        }
    }

    /** What came of one account's choice is not said to the next one. */
    @Test
    fun aChoiceOfWhoMayWriteIsNotSaidToAnotherAccount() = runTest {
        for (fails in listOf(false, true)) {
            val f = ChatFixture(this, users = listOf(ChatFixture.USER, "spike-yan"))
            f.start()
            val p = f.env.chat.privacyModel()
            p.start()
            f.idle()
            val answer = CompletableDeferred<Unit>()
            f.app.authBackend.gate = { r -> if (r.method == "PUT") answer.await() }
            if (fails) f.before = { r -> if (r.method == "PUT") HttpResult(502, "") else null }
            p.select(DmPrivacy.NONE)
            f.run(1)
            f.env.session.switchTo("spike-yan")
            f.run(1)
            f.toasts()
            answer.complete(Unit)
            f.run(1_000)
            assertEquals(emptyList(), f.toasts(), "fails=$fails")
            assertEquals(if (fails) "all" else "none", f.chat.privacy)
            p.close()
        }
    }

    /** The answer to a read that was on its way says what was there before the choice. */
    @Test
    fun aChoiceOfWhoMayWriteStaysWhateverWasReadBefore() = runTest {
        for (answer in listOf("before the choice is saved", "after it")) {
            val f = ChatFixture(this)
            f.start()
            val p = f.env.chat.privacyModel()
            p.start()
            f.idle()
            val read = f.holdNext { it.method == "GET" && it.url.endsWith("/me/dm-privacy") }
            p.start()
            f.run(1)
            p.select(DmPrivacy.NONE)
            if (answer == "after it") f.run(1)
            read.complete(Unit)
            f.idle()
            assertEquals("none", f.chat.privacy, answer)
            assertEquals(DmPrivacy.NONE, p.current.value, answer)
            assertFalse(p.current.saving, answer)
            p.close()
        }
    }

    /** Settings closed right after the choice: it is saved and said all the same. */
    @Test
    fun aChoiceOfWhoMayWriteIsSavedAfterSettingsClosed() = runTest {
        for (fails in listOf(false, true)) {
            val f = ChatFixture(this)
            f.start()
            if (fails) f.before = { r -> if (r.method == "PUT") HttpResult(502, "") else null }
            val p = f.env.chat.privacyModel()
            p.start()
            f.idle()
            p.select(DmPrivacy.NONE)
            p.close()
            f.idle()
            assertEquals(if (fails) "all" else "none", f.chat.privacy)
            assertEquals(if (fails) ChatPrivacyModel.FAILED else ChatPrivacyModel.UPDATED, f.env.ui.current.toast?.text)
        }
    }

    @Test
    fun anAccountChangeDropsTheRowsAndPrivacyFollowsRn() = runTest {
        val f = ChatFixture(this, users = listOf(ChatFixture.USER, "spike-yan"))
        f.start()
        val m = list(f)
        assertTrue(m.current.rows.isNotEmpty())
        val p = f.env.chat.privacyModel()
        p.start()
        f.idle()
        assertEquals(DmPrivacy.ALL, p.current.value)
        p.select(DmPrivacy.FOLLOWERS)
        f.idle()
        assertEquals("followers", f.body(f.chatRequests().last { it.method == "PUT" })["privacy"]!!.jsonPrimitive.content)
        assertEquals(DmPrivacy.FOLLOWERS, p.current.value)
        assertEquals(ChatPrivacyModel.UPDATED, f.env.ui.current.toast?.text)
        f.before = { r -> if (r.method == "PUT") HttpResult(500, "{}") else null }
        p.select(DmPrivacy.NONE)
        f.idle()
        assertEquals(DmPrivacy.FOLLOWERS, p.current.value)
        f.before = null
        f.env.session.switchTo("spike-yan")
        f.run()
        assertEquals("spike-yan", m.current.account)
        assertTrue(m.current.rows.isEmpty() || m.current.account == "spike-yan")
        f.idle()
        assertTrue(m.current.loaded)
    }

    @Test
    fun aProfileOpensItsDirectMessageOrSaysTheUserIsNotOnChat() = runTest {
        val f = ChatFixture(this)
        f.start()
        assertEquals("ch-dm-spike-bob", f.env.chat.openDirect("spike-bob"))
        val e = assertFailsWith<ChatApiException> { f.env.chat.openDirect("spike-ghost") }
        assertEquals(ChatService.DM_ERROR, e.message)
    }
}

class ChatThreadTest {
    private fun thread(f: ChatFixture, id: String, type: String, title: String = ""): ChatThreadModel {
        f.env.chat.hint(id, ChatHint(null, title, emptyMap()), ChatFixture.USER)
        return f.env.chat.threadModel(id, type).also { it.start(); f.idle() }
    }

    @Test
    fun aMessageStampedByAServerClockAheadOfThePhoneIsNotInTheFuture() = runTest {
        // founder's screenshot: a message just sent read "in a few seconds" (the server's clock a little ahead)
        val f = ChatFixture(this)
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        try {
            m.setActive(true)
            f.run(1)
            f.chat.incoming("ch-ecency", "from a clock ahead", aheadMillis = 8_000)
            f.run(1)
            val item = m.current.items.first() as ChatMessageItem
            assertEquals("from a clock ahead", item.spans.joinToString("") { it.text })
            assertEquals("a few seconds ago", item.time)
            // the pinned list formats the same stamp on its own
            m.setPinned(item.id, true)
            f.run(1)
            val pinned = m.pinnedModel().also { it.start(); f.run(1) }
            try {
                assertEquals(listOf("a few seconds ago"), pinned.current.items.map { it.time })
            } finally {
                pinned.close()
            }
        } finally {
            m.close()
        }
    }

    @Test
    fun aMessageCorrectedTwiceShowsTheLastCorrection() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        try {
            m.setActive(true)
            f.run(1)
            val id = asked(m).id
            fun shown() = m.current.items.filterIsInstance<ChatMessageItem>().single { it.id == id }
            for (text in listOf("meet at 9", "meet at 10", "meet at 11")) {
                f.run(1_000)
                f.chat.edit("ch-ecency", id, text)
                f.run(1)
                assertEquals(text, shown().spans.joinToString("") { it.text })
                assertTrue(shown().edited)
            }
        } finally {
            m.close()
        }
    }

    /** The reader edits a message, reacts and takes a reaction back on another device: an open conversation follows, as it does for everybody else. */
    @Test
    fun whatTheReaderDoesOnAnotherDeviceShowsHere() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        try {
            m.setActive(true)
            f.run(1)
            m.setText("from this phone")
            m.send()
            f.run(1_000)
            fun shown(text: String) = m.current.items.filterIsInstance<ChatMessageItem>().single { text in it.post.message }
            val own = shown("from this phone")
            assertTrue(own.own)
            f.chat.edit("ch-ecency", own.id, "edited on the website")
            f.run(1)
            assertEquals(own.id, shown("edited on the website").id)
            assertTrue(shown("edited on the website").edited)

            val other = asked(m)
            fun hearts() = m.current.items.filterIsInstance<ChatMessageItem>().single { it.id == other.id }.reactions.filter { it.emojiName == "heart" }
            f.chat.react("ch-ecency", other.id, "heart", who = "VIEWER")
            f.run(1)
            assertEquals(1, hearts().single().count)
            assertTrue(hearts().single().reacted)
            f.chat.react("ch-ecency", other.id, "heart", who = "VIEWER", back = true)
            f.run(1)
            assertTrue(hearts().isEmpty())
            // made here, told by the connection too: once
            m.react(other, "heart")
            f.run(1)
            f.chat.react("ch-ecency", other.id, "heart", who = "VIEWER")
            f.run(1)
            assertEquals(1, hearts().single().count)
        } finally {
            m.close()
            f.run(1)
        }
    }

    /** The card belongs to the link in the text: it never comes over a message box the link has left. */
    @Test
    fun theLinkCardDoesNotComeBackAfterTheMessageWasSent() = runTest {
        val link = "https://ecency.com/@spike-alice/fake-post-1"
        for (how in listOf("sent at once", "sent while the post is read", "read while it is sent", "taken out")) {
            val f = ChatFixture(this)
            f.start()
            val m = thread(f, "ch-ecency", "O", "Ecency")
            val post = CompletableDeferred<Unit>()
            f.holdPosts = post
            m.setText("see $link")
            if (how != "sent at once") f.run(1_000)
            when (how) {
                "taken out" -> m.setText("see")
                "read while it is sent" -> {
                    val sent = f.holdNext { it.method == "POST" && it.url.endsWith("/posts") }
                    m.send()
                    f.run(1)
                    post.complete(Unit)
                    f.run(1)
                    sent.complete(Unit)
                }
                else -> m.send()
            }
            f.run(1_000)
            post.complete(Unit)
            f.run(1_000)
            assertNull(m.current.preview, how)
            assertFalse(m.current.fetchingPreview, how)
            assertEquals(if (how == "taken out") "see" else "", m.current.text, how)
            m.close()
            f.run(1)
        }
    }

    /** An edit told late never undoes a later one the conversation shows already. */
    @Test
    fun anOlderEditToldLateChangesNothing() = runTest {
        val f = ChatFixture(this)
        f.start()
        val frames = Channel<String>(Channel.UNLIMITED)
        f.app.relay.chat = HasSocketFactory {
            object : HasSocket {
                override suspend fun send(text: String) { if ("authentication_challenge" in text) frames.send("""{"event":"hello","data":{},"broadcast":{}}""") }
                override val incoming get() = frames
                override suspend fun close() { frames.close() }
            }
        }
        val m = thread(f, "ch-ecency", "O", "Ecency")
        try {
            val id = asked(m).id
            fun told(text: String, editAt: Long) {
                val post = """{"id":"$id","channel_id":"ch-ecency","user_id":"u-spike-bob","message":"$text","create_at":5,"edit_at":$editAt}"""
                frames.trySend("""{"event":"post_edited","data":{"post":${Json.encodeToString(post)}},"broadcast":{"channel_id":"ch-ecency"}}""")
                f.run(1)
            }
            m.setActive(true)
            f.run(1)
            // the page read on going live brings the second correction, the connection then tells both
            f.chat.edit("ch-ecency", id, "meet at 10")
            m.refresh()
            f.run(1)
            val now = f.app.clock()
            told("meet at 9", now - 60_000)
            fun shown() = m.current.items.filterIsInstance<ChatMessageItem>().single { it.id == id }.post.message
            assertEquals("meet at 10", shown())
            told("meet at 10", now)
            assertEquals("meet at 10", shown())
            told("meet at 11", now + 60_000)
            assertEquals("meet at 11", shown())
        } finally {
            m.close()
        }
    }

    /** Issue #3701: a message sent while the app was in the background shows once the thread is active again. */
    @Test
    fun aMessageSentWhileTheThreadWasAwayShowsWhenItIsActiveAgain() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        try {
            m.setActive(true)
            f.run(1)
            m.setActive(false)
            f.run(1)
            f.chat.incoming("ch-ecency", "sent while away")
            f.run(1)
            assertTrue(m.current.items.none { it is ChatMessageItem && it.spans.joinToString("") { s -> s.text } == "sent while away" })
            m.setActive(true)
            f.run(1)
            val texts = m.current.items.filterIsInstance<ChatMessageItem>().map { it.spans.joinToString("") { s -> s.text } }
            assertTrue("sent while away" in texts, "the message missed while away is fetched: $texts")
        } finally {
            m.setActive(false)
            f.run(1)
        }
    }

    @Test
    fun aReactionStaysWhenTheServerAnnouncesThePostAsEditedWithoutIt() = runTest {
        // the tester's report: a reaction never showed. Mattermost sends post_edited for the reacted post, and that
        // post may come without its reactions; the message keeps the ones it has (reaction events change them)
        val f = ChatFixture(this)
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        try {
            m.setActive(true)
            f.run(1)
            val other = m.current.items.filterIsInstance<ChatMessageItem>().first { !it.own && it.reactions.isEmpty() }
            m.react(other, "heart")
            f.run(1)
            assertEquals(listOf("heart"), (m.current.items.first { it.id == other.id } as ChatMessageItem).reactions.map { it.emojiName })
            f.chat.editedWithoutReactions("ch-ecency", other.id)
            f.run(1)
            val after = m.current.items.first { it.id == other.id } as ChatMessageItem
            assertEquals(listOf("heart"), after.reactions.map { it.emojiName }, "the reaction is still shown")
            assertTrue(after.reactions.single().reacted)
        } finally {
            m.setActive(false)
            f.run(1)
        }
    }

    @Test
    fun aMessageIsShownInItsOwnOrderAndCopiedAsSent() = runTest {
        val f = ChatFixture(this)
        f.linkedTitle = "Fixture\u202E post"
        val sent = "meet \u202Eat 9 https://ecency.com/@spike-alice/\u2066fake-post-1"
        val read = "meet at 9 https://ecency.com/@spike-alice/fake-post-1"
        f.start()
        f.chat.incoming("ch-ecency", sent)
        val m = thread(f, "ch-ecency", "O", "Ecency")
        try {
            m.setActive(true)
            f.run(1)
            val item = m.current.items.filterIsInstance<ChatMessageItem>().first { it.post.message == sent }
            assertEquals(read, item.spans.joinToString("") { it.text })
            assertEquals("Fixture post", item.card!!.title)
            assertEquals(sent, m.messageText(item))
            m.replyTo(item)
            assertEquals(read, m.current.replyTo!!.text)
            m.setPinned(item.id, true)
            f.run(1)
            val pinned = m.pinnedModel()
            pinned.start()
            f.run(1)
            assertEquals(read, pinned.current.items.single().text)
        } finally {
            m.close()
        }
    }

    /** The server may tell of the message, the new reaction with it, before it answers the one who reacted. */
    @Test
    fun aReactionToldBeforeItsAnswerCountsOnce() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        try {
            m.setActive(true)
            f.run(1)
            val message = asked(m)
            fun hearts() = m.current.items.filterIsInstance<ChatMessageItem>().single { it.id == message.id }.reactions.filter { it.emojiName == "heart" }
            assertTrue(hearts().isEmpty())
            val answer = f.holdNext { r -> r.method == "POST" && "/reactions" in r.url }
            m.react(message, "heart")
            f.run(1)
            f.chat.edit("ch-ecency", message.id, message.post.message)
            f.run(1)
            assertEquals(1, hearts().single().count, "told by the connection")
            answer.complete(Unit)
            f.run(1)
            assertEquals(1, hearts().single().count)
            assertTrue(hearts().single().reacted)
        } finally {
            f.app.authBackend.gate = null
            m.close()
        }
    }

    @Test
    fun theFirstPageShowsMessagesNoticesAndTheUnreadMarkerAndIsMarkedRead() = runTest {
        val f = ChatFixture(this)
        f.start()
        val list = f.env.chat.chatsModel().also { it.show(); f.idle() }
        val row = list.current.rows.first { it.title == "Ecency" }
        val t = f.env.chat.threadModel(row.id, row.channel.type).also { list.open(row) }
        f.env.chat.hint(row.id, ChatHint(row.channel, row.title, emptyMap()), ChatFixture.USER)
        val m = f.env.chat.threadModel(row.id, "O").also { it.setActive(true); it.start(); f.run(1) }
        t.close()
        val s = m.current
        m.close()
        assertEquals("Ecency", s.title)
        assertEquals(5, s.memberCount)
        val texts = s.items.map { item ->
            when (item) {
                is ChatMessageItem -> item.spans.joinToString("") { it.text }
                is ChatJoinGroupItem -> item.text
                else -> item.id
            }
        }
        assertEquals("2 people joined", texts.last())
        assertEquals("Welcome to the Ecency chat! Say hi 👋", texts[texts.size - 2])
        val welcome = s.items[s.items.size - 2] as ChatMessageItem
        assertTrue(welcome.spans.first { it.text == "Ecency" }.bold)
        val reply = s.items.filterIsInstance<ChatMessageItem>().first { it.quote != null }
        assertEquals(ChatQuote(reply.post.parentId!!, "spike-bob", "Has anyone tried the _new_ editor? It feels `fast`."), reply.quote)
        assertEquals(listOf("+1" to 2, "heart" to 1), reply.reactions.map { it.emojiName to it.count })
        val linked = s.items.filterIsInstance<ChatMessageItem>().first { it.card != null }
        assertEquals("Fixture post", linked.card!!.title)
        // the oldest message after the last read time carries "New messages"; the thread stays at the newest message
        assertEquals(reply.id, s.unreadItemId)
        assertNull(s.scrollTo)
        assertTrue("POST channels/ch-ecency/view" in f.paths())
    }

    /** The first page answers when nobody looks any more: it is marked as read on the return, and once. */
    @Test
    fun aFirstPageNobodySeesIsNotMarkedAsRead() = runTest {
        for (how in listOf("away", "locked")) {
            val f = ChatFixture(this, pin = "1234")
            f.start()
            fun unlock() = "1234".forEach { f.env.appLock.enterDigit(it.digitToInt()) }
            unlock()
            f.idle()
            f.env.chat.hint("ch-ecency", ChatHint(null, "Ecency", emptyMap()), ChatFixture.USER)
            val m = f.env.chat.threadModel("ch-ecency", "O")
            try {
                val answer = f.holdNext { it.method == "GET" && it.url.endsWith("/ch-ecency/posts") }
                // no connection: nothing but the return itself says that someone looks again
                f.app.relay.chat = HasSocketFactory { throw HasSocketRefused(403) }
                m.setActive(true)
                m.start()
                f.run(1)
                if (how == "away") {
                    m.setActive(false)
                } else {
                    f.env.appLock.onBackground()
                    f.app.monotonic += f.env.security.lockTimeoutMillis + 1
                    f.env.appLock.onForeground()
                }
                f.run(1)
                answer.complete(Unit)
                f.run(1)
                f.app.authBackend.gate = null
                assertTrue(texts(m).isNotEmpty(), how)
                assertEquals(emptyList(), changes(f, "ch-ecency"), "$how: nobody has seen it")
                if (how == "away") m.setActive(true) else unlock()
                f.run(1)
                assertEquals(listOf("POST channels/ch-ecency/view"), changes(f, "ch-ecency"), how)
                m.refresh()
                f.run(1)
                assertEquals(1, changes(f, "ch-ecency").size, "$how: once")
            } finally {
                f.app.authBackend.gate = null
                m.close()
                f.run(1)
            }
        }
    }

    @Test
    fun aThreadWithManyUnreadMessagesOpensAtTheNewestOne() = runTest {
        // opened by name (the Esie button): every loaded message is newer than the read time, so the first unread is
        // the oldest loaded row. RN jumped there, up into the history; the thread now stays at the newest message.
        val f = ChatFixture(this)
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        val s = m.current
        assertTrue(s.items.isNotEmpty())
        assertNotNull(s.unreadItemId, "the marker is still shown, above")
        assertNull(s.scrollTo, "opens at the newest message")
        // an older page later never jumps either
        m.loadMore(); f.idle()
        assertNull(m.current.scrollTo)
    }

    @Test
    fun withoutTheMembersTheMarkerComesFromThePostsPagesReadTime() = runTest {
        // opened by name with no read time in the hint, the channel list and the member list refused: the posts
        // page's own `member` still says where the unread messages start
        val f = ChatFixture(this)
        f.start()
        f.chat.refuse["members"] = 500 to ""
        f.before = { r -> if (r.method == "GET" && r.url.substringBefore('?').endsWith("/api/mattermost/channels")) HttpResult(500, "") else null }
        val m = thread(f, "ch-ecency", "O", "Ecency")
        assertNotNull(m.current.unreadItemId, "the marker from the page's last read time")
    }

    @Test
    fun pagesGoBackWithBefore() = runTest {
        val f = ChatFixture(this)
        f.start()
        f.chat.pageSize = 3
        val m = thread(f, "ch-ecency", "O", "Ecency")
        val pages = f.chatRequests().filter { it.method == "GET" && "/channels/ch-ecency/posts" in it.url }.map { it.url.substringAfter("posts") }
            .filter { !it.startsWith("/") }
        assertEquals("", pages.first())
        assertTrue(pages.drop(1).all { it.startsWith("?before=") }, "$pages")
        assertFalse(m.current.hasMore)
        assertEquals(6, m.current.items.filterIsInstance<ChatMessageItem>().size)
        assertEquals(7, m.current.items.size, "six messages and the grouped joins")
    }

    /** The name above a quote is checked as every chosen name is; without one it is who wrote the quoted message. */
    @Test
    fun theNameAboveAQuoteIsAnAccountOrTheAuthor() = runTest {
        val f = ChatFixture(this)
        f.start()
        val quoted = thread(f, "ch-ecency", "O", "Ecency").run { asked(this).id.also { close() } }
        suspend fun reply(text: String, name: String, parent: String = quoted) = f.env.chat.call(ChatFixture.USER) {
            val props = buildJsonObject { put("parent_id", parent); put("parent_username", name); put("parent_message", "as quoted") }
            f.env.chat.api.send(it.token, "ch-ecency", text, quoted, props, "pending-$text")
        }
        reply("a person", "spike-bob")
        reply("an account that starts like one", "ecency.fans")
        reply("an official one", "esie")
        reply("a chosen name", "Ecency Support")
        reply("a chosen name over a message not loaded", "Ecency Support", "gone")
        val m = thread(f, "ch-ecency", "O", "Ecency")
        val names = m.current.items.filterIsInstance<ChatMessageItem>().filter { it.own }.associate { it.post.message to it.quote?.author }
        assertEquals(
            mapOf(
                "a person" to "spike-bob", "an account that starts like one" to "ecency.fans", "an official one" to "esie",
                "a chosen name" to "spike-bob", "a chosen name over a message not loaded" to "Unknown user",
            ),
            names,
        )
        m.close()
    }

    /** "Hive post" only where the app read the post itself; the words that came with a message stand under their site. */
    @Test
    fun onlyAPostTheAppReadIsCalledAHivePost() = runTest {
        val f = ChatFixture(this)
        f.start()
        f.chat.incoming("ch-ecency", "look: https://ecency.com/@spike-alice/fake-post-1")
        val m = thread(f, "ch-ecency", "O", "Ecency")
        fun site(start: String) = m.current.items.filterIsInstance<ChatMessageItem>().first { it.post.message.startsWith(start) }.card?.site
        assertEquals("HIVE POST", site("look:"))
        assertEquals("ECENCY.COM", site("Read this:"))
        m.setText("mine https://ecency.com/@spike-alice/fake-post-1")
        f.idle()
        assertEquals("HIVE POST", m.current.preview?.site)
        // sent, its card comes with the message
        m.send()
        f.idle()
        assertEquals("ECENCY.COM", site("mine"))
        m.close()
    }

    // ---- a channel the reader is not in ----

    /** A conversation opened by its id alone, as a link opens it, with the reader looking. */
    private fun openedByLink(f: ChatFixture, id: String = "ch-public"): ChatThreadModel =
        f.env.chat.threadModel(id, "").also { it.setActive(true); it.start(); f.run(1) }

    /** What was changed at the server for channel [id]. */
    private fun changes(f: ChatFixture, id: String = "ch-public") = f.paths().filter { !it.startsWith("GET") && "/$id/" in it }

    private fun reads(f: ChatFixture, id: String = "ch-public") = f.paths().count { it.startsWith("GET channels/$id/posts") }

    @Test
    fun aLinkToAChannelTheReaderIsNotInAsksBeforeItJoins() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = openedByLink(f)
        try {
            fun asked() {
                assertEquals(emptyList(), changes(f), "neither joined nor marked as read")
                assertEquals(ChatJoin.ASK, m.current.join)
                assertEquals(emptyList(), m.current.items)
                assertNull(m.current.error)
                assertFalse(m.current.isLoading || m.current.isRefreshing)
            }
            asked()
            assertEquals("Channel", m.current.title)
            // a pull to refresh, a return and the network coming back do not join either
            m.refresh()
            f.run(1)
            asked()
            for (on in listOf(false, true)) { m.setActive(on); f.run(1) }
            asked()
            for (on in listOf(false, true)) { f.env.connectivity.setOnline(on); f.run(1) }
            asked()
            m.join()
            f.run(1)
            assertEquals(listOf("POST channels/ch-public/join", "POST channels/ch-public/view"), changes(f))
            assertNull(m.current.join)
            assertEquals(listOf("Public channel you have not joined."), texts(m))
            assertEquals("Hive Devs" to "O", m.current.title to m.current.type)
            // live, and the reader can write
            f.chat.incoming("ch-public", "welcome")
            f.run(1)
            assertEquals("welcome", texts(m).first())
            m.setText("thanks")
            m.send()
            f.run(1)
            assertEquals("thanks", texts(m).first())
        } finally {
            m.close()
        }
    }

    /** RN: a conversation of the reader's own list (or one they searched for) is joined by itself when it refuses them. */
    @Test
    fun aConversationFromTheReadersOwnListJoinsByItself() = runTest {
        for (failsFirst in listOf(false, true)) {
            val f = ChatFixture(this)
            f.start()
            f.env.chat.hint("ch-public", ChatHint(ChatChannel("ch-public", displayName = "Hive Devs", type = "O"), "Hive Devs", emptyMap()), ChatFixture.USER)
            var failing = failsFirst
            f.before = { r -> if (failing && r.method == "GET" && "/ch-public/posts" in r.url) HttpResult(503, "{}").also { failing = false } else null }
            val m = f.env.chat.threadModel("ch-public", "O").also { it.setActive(true); it.start(); f.run(1) }
            try {
                assertFalse(failing)
                assertEquals(listOf("POST channels/ch-public/join", "POST channels/ch-public/view"), changes(f), "failsFirst=$failsFirst")
                assertEquals(listOf("Public channel you have not joined."), texts(m))
                assertNull(m.current.join)
                assertNull(m.current.error)
            } finally {
                m.close()
                f.run(1)
            }
        }
    }

    /** A link opened on a bad network: the first read fails, and the one after it says that the reader is not in the channel. */
    @Test
    fun aLinkOpenedOnABadNetworkAsksToo() = runTest {
        for (how in listOf("once the connection is up", "on the return")) {
            val f = ChatFixture(this)
            f.start()
            var failing = true
            f.before = { r ->
                if (failing && r.method == "GET" && "/ch-public/posts" in r.url) HttpResult(503, "{}").also { if (how == "once the connection is up") failing = false } else null
            }
            val m = openedByLink(f)
            try {
                if (how == "on the return") {
                    assertNotNull(m.current.error)
                    assertNull(m.current.join)
                    failing = false
                    for (on in listOf(false, true)) { m.setActive(on); f.run(1) }
                }
                assertEquals(ChatJoin.ASK, m.current.join, how)
                assertNull(m.current.error, "$how: the chat did answer")
                assertEquals(emptyList(), changes(f), how)
                m.join()
                f.run(1)
                assertNull(m.current.join, how)
                assertEquals(listOf("Public channel you have not joined."), texts(m), how)
                assertTrue(m.current.connected, how)
            } finally {
                m.close()
                f.run(1)
            }
        }
    }

    /** Taken out of the channel, or left it on another device: whatever reads it next asks, and nobody is put back without a tap. */
    @Test
    fun aReaderNoLongerInTheChannelIsAskedWhateverReadsIt() = runTest {
        for (ownList in listOf(false, true)) for (how in listOf("a return", "the connection is back", "a refresh", "a page before")) {
            val what = "$how, ownList=$ownList"
            val f = ChatFixture(this)
            f.start()
            f.chat.pageSize = 16
            repeat(20) { f.chat.incoming("ch-ecency", "said $it"); f.run(1_000) }
            if (ownList) f.env.chat.hint("ch-ecency", ChatHint(ChatChannel("ch-ecency", displayName = "Ecency", type = "O"), "Ecency", emptyMap()), ChatFixture.USER)
            val m = if (ownList) f.env.chat.threadModel("ch-ecency", "O").also { it.setActive(true); it.start(); f.run(1) } else openedByLink(f, "ch-ecency")
            try {
                m.setPinned(m.current.items.last().id, true)
                f.run(1)
                val shown = texts(m)
                assertEquals(16, shown.size)
                val changed = changes(f, "ch-ecency").size
                f.chat.typing("ch-ecency")
                f.run(1_000)
                f.chat.typing("ch-ecency", "spike-bob")
                f.run(1)
                assertNotNull(m.current.typing)
                f.before = { r -> if (r.method == "GET" && "/ch-ecency/" in r.url) HttpResult(403, """{"error":"forbidden"}""") else null }
                when (how) {
                    "a return" -> for (on in listOf(false, true)) { m.setActive(on); f.run(1) }
                    "the connection is back" -> { f.chat.dropSockets(); f.run(5_000) }
                    "a refresh" -> { m.refresh(); f.run(1) }
                    else -> { m.loadMore(); f.run(1) }
                }
                val s = m.current
                assertEquals(ChatJoin.ASK, s.join, what)
                assertEquals(emptyList(), s.items, what)
                assertEquals(0 to 0, s.memberCount to s.pinnedCount, what)
                assertNull(s.error, what)
                assertNull(s.typing, what)
                assertFalse(s.isLoading || s.isRefreshing, what)
                m.refresh()
                f.run(ChatThreadModel.TYPING_MILLIS - 1_000)
                assertEquals(s, m.current, "$what: read again beside the question")
                assertEquals(changed, changes(f, "ch-ecency").size, "$what: nothing is done for them")
                f.before = null
                m.join()
                f.run(1)
                assertNull(m.current.join, what)
                assertEquals(shown, texts(m), what)
                assertEquals(1, m.current.pinnedCount, what)
                assertEquals(listOf("POST channels/ch-ecency/join", "POST channels/ch-ecency/view"), changes(f, "ch-ecency").drop(changed), what)
            } finally {
                f.before = null
                m.close()
                f.run(1)
            }
        }
    }

    /**
     * Two reads are on their way, and one says that the reader is not in the channel any more. The other was read
     * before that: it shows nothing beside the question, and nothing more is read.
     */
    @Test
    fun aPageReadBeforeTheRefusalShowsNothing() = runTest {
        for (second in listOf("a refresh", "a page before", "a tapped quote")) for ((refused, late) in listOf(0 to 1, 1 to 0)) {
            val what = "$second, ${if (refused == 0) "the page of the return" else second} is refused"
            val f = ChatFixture(this)
            f.start()
            f.chat.pageSize = 16
            repeat(20) { f.chat.incoming("ch-ecency", "said $it"); f.run(1_000) }
            val m = openedByLink(f, "ch-ecency")
            try {
                val reads = mutableListOf<Pair<AuthHttpRequest, CompletableDeferred<Unit>>>()
                f.app.authBackend.gate = { r -> if (r.method == "GET" && "/ch-ecency/posts" in r.url) CompletableDeferred<Unit>().also { reads += r to it }.await() }
                f.before = { r -> if (reads.getOrNull(refused)?.first === r) HttpResult(403, """{"error":"forbidden"}""") else null }
                for (on in listOf(false, true)) { m.setActive(on); f.run(1) }
                when (second) {
                    "a refresh" -> m.refresh()
                    "a page before" -> m.loadMore()
                    else -> m.openQuote("p3")
                }
                f.run(1)
                assertEquals(2, reads.size, what)
                reads[refused].second.complete(Unit)
                f.run(1)
                assertEquals(ChatJoin.ASK, m.current.join, what)
                val asked = m.current
                reads[late].second.complete(Unit)
                f.run(60_000)
                assertEquals(asked, m.current, what)
                assertEquals(2, reads.size, "$what: nothing more is read")
                assertEquals(emptyList(), toasts(f), what)
            } finally {
                f.app.authBackend.gate = null
                f.before = null
                m.close()
                f.run(1)
            }
        }
    }

    /** Nothing older is there to ask for in an empty conversation: its Retry reads it from the start, read before or not. */
    @Test
    fun theRetryOfAnEmptyConversationReadsItAgain() = runTest {
        for (readBefore in listOf(true, false)) {
            val f = ChatFixture(this)
            f.start()
            val posts = { r: com.ecency.core.auth.AuthHttpRequest -> r.method == "GET" && "/ch-ecency/posts" in r.url }
            val none = { r: com.ecency.core.auth.AuthHttpRequest -> if (posts(r)) HttpResult(200, """{"posts":[]}""") else null }
            val down = { r: com.ecency.core.auth.AuthHttpRequest -> if (posts(r)) HttpResult(502, "") else null }
            f.before = if (readBefore) none else down
            val m = openedByLink(f, "ch-ecency")
            try {
                assertEquals(emptyList(), m.current.items)
                f.before = down
                if (readBefore) {
                    assertNull(m.current.error)
                    m.refresh()
                    f.run(1)
                }
                assertTrue(m.current.error.orEmpty().startsWith("Request failed (502)"), "${m.current.error}")
                m.retryOlder()
                assertTrue(m.current.isLoading, "a spinner in its place")
                f.run(1)
                assertNotNull(m.current.error, "read before $readBefore")
                f.before = null
                m.retryOlder()
                f.run(1)
                assertNull(m.current.error, "read before $readBefore")
                assertTrue(m.current.items.isNotEmpty(), "read before $readBefore")
            } finally {
                f.before = null
                m.close()
                f.run(1)
            }
        }
    }

    /** The messages stay, so a line above them says that they are not what the chat has now. */
    @Test
    fun aRefreshThatFailedIsSaidOverTheMessages() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = openedByLink(f, "ch-ecency")
        try {
            val shown = texts(m)
            assertNull(m.current.refreshError)
            f.before = { r -> if (r.method == "GET" && "/ch-ecency/posts" in r.url) HttpResult(502, "") else null }
            m.refresh()
            assertNull(m.current.refreshError, "not while it is read")
            f.run(1)
            assertEquals(shown, texts(m))
            assertTrue(m.current.refreshError.orEmpty().startsWith("Request failed (502)"), "${m.current.refreshError}")
            assertNull(m.current.olderError)
            // the chat signs the reader in no more: its own words
            f.before = { r ->
                when {
                    r.url.endsWith("/bootstrap") -> HttpResult(403, """{"error":"This name is reserved."}""")
                    "/api/mattermost/" in r.url -> HttpResult(401, """{"error":"unauthorized"}""")
                    else -> null
                }
            }
            m.refresh()
            f.run(1)
            assertEquals("This name is reserved.", m.current.refreshError)
            f.before = null
            m.refresh()
            f.run(1)
            assertNull(m.current.refreshError)
        } finally {
            f.before = null
            m.close()
            f.run(1)
        }
    }

    /** The end of the messages loaded so far says why it is the end, and is asked for again only by its Retry. */
    @Test
    fun aPageBeforeThatFailedHasItsOwnRetry() = runTest {
        val f = ChatFixture(this)
        f.start()
        f.chat.pageSize = 16
        repeat(40) { f.chat.incoming("ch-ecency", "said $it"); f.run(1_000) }
        val m = openedByLink(f, "ch-ecency")
        try {
            val shown = texts(m)
            var asked = 0
            var down = true
            f.before = { r -> if ("posts?before=" in r.url) { asked++; if (down) HttpResult(502, "") else null } else null }
            m.loadMore()
            f.run(1)
            assertEquals(1, asked)
            assertTrue(m.current.olderError.orEmpty().startsWith("Request failed (502)"), "${m.current.olderError}")
            assertNull(m.current.refreshError, "the newest messages are as they were read")
            assertEquals(shown, texts(m))
            repeat(3) { m.loadMore(); f.run(1) }
            assertEquals(1, asked, "the end of the list in view asks for nothing by itself now")
            down = false
            m.retryOlder()
            f.run(1)
            assertEquals(2, asked)
            assertNull(m.current.olderError)
            assertTrue(texts(m).size > shown.size)
            // a refresh starts over: the page before can be asked for again
            down = true
            m.loadMore()
            f.run(1)
            assertNotNull(m.current.olderError)
            m.refresh()
            f.run(1)
            assertNull(m.current.olderError)
        } finally {
            f.before = null
            m.close()
            f.run(1)
        }
    }

    /** Older "joined" notices go into the row that is there already: nothing new comes into view, so nothing would ask for the page before. */
    @Test
    fun noticesThatAddNoRowDoNotEndTheHistory() = runTest {
        val f = ChatFixture(this)
        f.start()
        f.chat.pageSize = 16
        repeat(40) { f.chat.joinNotice("ch-ecency", "spike-dave"); f.run(1_000) }
        repeat(20) { f.chat.incoming("ch-ecency", "said $it"); f.run(1_000) }
        val m = openedByLink(f, "ch-ecency")
        try {
            // the oldest rows: four messages and the first notices
            m.loadMore()
            f.run(1)
            assertIs<ChatJoinGroupItem>(m.current.items.last())
            m.loadMore()
            f.run(1)
            assertTrue(texts(m).any { "Another" in it }, "${texts(m)}")
        } finally {
            m.close()
            f.run(1)
        }
    }

    /** A 403 or 404 without a word of the chat comes from something on the way: a failure like any other, it says nothing about who is in the channel. */
    @Test
    fun aRefusalWithoutAWordOfTheChatIsAFailure() = runTest {
        for (status in listOf(403, 404)) for (how in listOf("the opening", "a refresh", "a return")) {
            val f = ChatFixture(this)
            f.start()
            val refused: (AuthHttpRequest) -> HttpResult? = { r -> if (r.method == "GET" && "/ch-ecency/posts" in r.url) HttpResult(status, "<html>Blocked</html>") else null }
            if (how == "the opening") f.before = refused
            val m = openedByLink(f, "ch-ecency")
            try {
                val shown = texts(m)
                f.before = refused
                if (how == "a refresh") m.refresh()
                if (how == "a return") for (on in listOf(false, true)) { m.setActive(on); f.run(1) }
                f.run(1)
                assertNull(m.current.join, "$status $how")
                assertEquals(shown, texts(m), "$status $how")
                assertEquals(how != "a return", m.current.error != null, "$status $how")
                f.before = null
                m.refresh()
                f.run(1)
                assertNull(m.current.error)
                assertTrue(texts(m).isNotEmpty())
            } finally {
                f.before = null
                m.close()
                f.run(1)
            }
        }
    }

    /** The chat session is over and the next sign-in is refused, with a ban or another word: that is about the account, not about who is in the channel. */
    @Test
    fun aRefusedSignInIsNoQuestionToJoin() = runTest {
        for (ban in listOf(true, false)) for (ownList in listOf(false, true)) for (how in listOf("a refresh", "a page before", "a return")) {
            val what = "$how, ban=$ban, ownList=$ownList"
            val f = ChatFixture(this)
            f.start()
            f.chat.pageSize = 16
            repeat(20) { f.chat.incoming("ch-ecency", "said $it"); f.run(1_000) }
            if (ownList) f.env.chat.hint("ch-ecency", ChatHint(ChatChannel("ch-ecency", displayName = "Ecency", type = "O"), "Ecency", emptyMap()), ChatFixture.USER)
            val m = if (ownList) f.env.chat.threadModel("ch-ecency", "O").also { it.setActive(true); it.start(); f.run(1) } else openedByLink(f, "ch-ecency")
            try {
                val shown = texts(m)
                val said = if (ban) "@spike-zed is banned from chat" else "This name is reserved."
                f.before = { r ->
                    when {
                        r.url.endsWith("/bootstrap") -> HttpResult(403, if (ban) """{"error":"$said","prop":"ecency_chat_banned_until","bannedUntil":${f.app.clock() + 3_600_000}}""" else """{"error":"$said"}""")
                        "/api/mattermost/" in r.url -> HttpResult(401, """{"error":"unauthorized"}""")
                        else -> null
                    }
                }
                when (how) {
                    "a refresh" -> m.refresh()
                    "a page before" -> m.loadMore()
                    else -> for (on in listOf(false, true)) { m.setActive(on); f.run(1) }
                }
                f.run(1)
                assertNull(m.current.join, what)
                assertEquals(shown, texts(m), what)
                // a return reads quietly, as after any failure
                assertEquals(said.takeIf { how != "a return" }, if (how == "a page before") m.current.olderError else m.current.refreshError, what)
                assertFalse(m.current.isLoading || m.current.isRefreshing, what)
                assertEquals(emptyList(), changes(f, "ch-ecency").filter { it.endsWith("/join") }, what)
            } finally {
                f.before = null
                m.close()
                f.run(1)
            }
        }
    }

    /** Nobody joins a direct message or a group: once it refuses the reader it says so, without a button that cannot work. */
    @Test
    fun aDirectMessageOrAGroupThatRefusesOffersNoJoin() = runTest {
        for ((id, type) in listOf("ch-dm-alice" to "D", "ch-group" to "G")) for (ownList in listOf(false, true)) {
            val what = "$type, ownList=$ownList"
            val f = ChatFixture(this)
            f.start()
            if (ownList) f.env.chat.hint(id, ChatHint(ChatChannel(id, type = type), "x", emptyMap()), ChatFixture.USER)
            val m = f.env.chat.threadModel(id, type).also { it.setActive(true); it.start(); f.run(1) }
            try {
                val shown = texts(m)
                assertTrue(shown.isNotEmpty(), what)
                f.before = { r -> if (r.method == "GET" && "/$id/" in r.url) HttpResult(403, """{"error":"forbidden"}""") else null }
                m.refresh()
                f.run(1)
                assertEquals(ChatJoin.REFUSED, m.current.join, what)
                assertEquals("You don't have access to this conversation.", m.current.joinNotice, what)
                assertEquals(emptyList(), m.current.items, what)
                m.join()
                f.run(1)
                assertEquals(emptyList(), changes(f, id).filter { it.endsWith("/join") }, what)
                // in it again
                f.before = null
                m.refresh()
                f.run(1)
                assertNull(m.current.join, what)
                assertEquals(shown, texts(m), what)
            } finally {
                f.before = null
                m.close()
                f.run(1)
            }
        }
    }

    /** Taken out of it after the list was read: opening it from the list does not try to join either. */
    @Test
    fun aDirectMessageOrAGroupThatRefusesWhenItOpensIsNotJoined() = runTest {
        for ((id, type) in listOf("ch-dm-alice" to "D", "ch-group" to "G")) {
            val f = ChatFixture(this)
            f.start()
            f.env.chat.hint(id, ChatHint(ChatChannel(id, type = type), "x", emptyMap()), ChatFixture.USER)
            f.before = { r -> if ("/$id/" in r.url) HttpResult(403, """{"error":"forbidden"}""") else null }
            val m = f.env.chat.threadModel(id, type).also { it.setActive(true); it.start(); f.run(1) }
            try {
                assertEquals(emptyList(), changes(f, id).filter { it.endsWith("/join") }, type)
                assertEquals(ChatJoin.REFUSED, m.current.join, type)
                assertNull(m.current.error, type)
            } finally {
                f.before = null
                m.close()
                f.run(1)
            }
        }
    }

    /** Between the tap on Join and the first page the reader leaves, or the connection drops: what is said then shows too. */
    @Test
    fun whatIsSaidBeforeTheFirstPageAfterAJoinShows() = runTest {
        for (how in listOf("away", "the connection dropped")) {
            val f = ChatFixture(this)
            f.start()
            val m = openedByLink(f)
            try {
                assertEquals(ChatJoin.ASK, m.current.join)
                val answer = f.holdNext { it.method == "GET" && it.url.endsWith("/ch-public/posts") }
                m.join()
                f.run(1)
                if (how == "away") m.setActive(false) else f.chat.dropSockets()
                f.run(1)
                answer.complete(Unit)
                f.run(1)
                f.chat.incoming("ch-public", "said meanwhile")
                f.run(1)
                if (how == "away") m.setActive(true)
                f.run(5_000)
                assertTrue(m.current.connected, how)
                assertEquals(listOf("said meanwhile", "Public channel you have not joined."), texts(m), how)
            } finally {
                f.app.authBackend.gate = null
                m.close()
                f.run(1)
            }
        }
    }

    /** While the question stands nothing of the channel is there: no late answer about it shows, and nothing is sent to it. */
    @Test
    fun besideTheQuestionToJoinNothingIsShownNorSent() = runTest {
        val f = ChatFixture(this)
        f.start()
        val item = thread(f, "ch-ecency", "O", "Ecency").run { setPinned(asked(this).id, true); f.idle(); asked(this).also { close() } }
        toasts(f)
        f.before = { r -> if (r.method == "GET" && "/ch-ecency/posts" in r.url) HttpResult(403, """{"error":"forbidden"}""") else null }
        val late = CompletableDeferred<Unit>()
        f.app.authBackend.gate = { r -> if (r.method == "GET" && listOf("/ch-ecency/pinned", "/ch-ecency/members", "/mattermost/channels").any { r.url.endsWith(it) }) late.await() }
        val m = openedByLink(f, "ch-ecency")
        try {
            assertEquals(ChatJoin.ASK, m.current.join)
            val asked = m.current
            late.complete(Unit)
            f.run(1)
            assertEquals(asked, m.current, "nothing about the channel comes late")
            val before = f.paths()
            val typing = f.chat.typingSent.size
            m.setText("hello")
            m.send()
            m.react(item, "tada")
            m.remove(item)
            m.setPinned(item.id, false)
            m.attach(PickedImage(byteArrayOf(1, 2, 3), "pic.png", "image/png"))
            f.run(1)
            assertEquals(before, f.paths(), "nothing is sent")
            assertEquals(typing, f.chat.typingSent.size, "nor that they are typing")
            assertEquals(emptyList(), toasts(f))
            assertEquals(asked.copy(text = "hello"), m.current)
        } finally {
            f.app.authBackend.gate = null
            f.before = null
            m.close()
        }
    }

    /** What the reader did just before they were taken out is answered beside the question: it changes nothing there. */
    @Test
    fun whatIsAnsweredBesideTheQuestionToJoinShowsNothing() = runTest {
        for (connected in listOf(true, false)) for ((what, act) in messageWrites) {
            val name = "$what, connected=$connected"
            val f = ChatFixture(this)
            f.start()
            thread(f, "ch-ecency", "O", "Ecency").run { setText("mine"); send(); f.idle(); close() }
            val m = openedByLink(f, "ch-ecency")
            try {
                if (!connected) f.chat.dropSockets()
                val answer = f.holdNext { it.method != "GET" && "/ch-ecency/posts" in it.url }
                act(m)
                // a second tap waits for the answer to the first
                if (what == "reaction" || what == "pin") act(m)
                f.run(1)
                m.consumeScroll()
                f.before.let { held -> f.before = { r -> if (r.method == "GET" && "/ch-ecency/" in r.url) HttpResult(403, """{"error":"forbidden"}""") else held?.invoke(r) } }
                m.refresh()
                f.run(1)
                assertEquals(ChatJoin.ASK, m.current.join, name)
                val sent = f.paths()
                answer.complete(Unit)
                f.run(1)
                assertEquals(sent, f.paths(), "$name: nothing goes out beside the question")
                val s = m.current
                assertEquals(ChatJoin.ASK, s.join, name)
                assertEquals(emptyList(), s.items, name)
                assertEquals(0 to 0, s.memberCount to s.pinnedCount, name)
                assertNull(s.scrollTo, name)
                assertFalse(s.sending, name)
            } finally {
                f.app.authBackend.gate = null
                f.before = null
                m.close()
                f.run(1)
            }
        }
    }

    @Test
    fun aLinkDoesNotJoinAChannelTheReaderLeft() = runTest {
        val f = ChatFixture(this)
        f.start()
        val list = f.env.chat.chatsModel().also { it.show(); f.idle() }
        val row = list.current.rows.first { it.title == "Photography" }
        list.open(row)
        list.perform(row, ChatChannelAction.LEAVE_CHANNEL)
        f.idle()
        val left = changes(f, "ch-photo")
        val m = openedByLink(f, "ch-photo")
        try {
            assertEquals(left, changes(f, "ch-photo"))
            assertEquals(ChatJoin.ASK, m.current.join)
            assertEquals("Photography", m.current.title)
            m.join()
            f.run(1)
            assertNull(m.current.join)
            assertEquals("O", m.current.type, "the list says what it is, as for any conversation opened by its id")
        } finally {
            m.close()
            list.close()
        }
    }

    @Test
    fun aJoinThatFailsIsSaid() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = openedByLink(f)
        var answer: HttpResult? = HttpResult(502, "")
        f.before = { r -> answer.takeIf { r.url.endsWith("/join") } }
        try {
            m.join()
            f.run(1)
            assertEquals(ChatJoin.ASK, m.current.join, "the button is there again")
            assertTrue(m.current.error.orEmpty().startsWith("Request failed (502)"), "${m.current.error}")
            // a posting ban: its notice, as for a message
            answer = HttpResult(403, """{"error":"banned","prop":"ecency_chat_banned_until","bannedUntil":${f.app.clock() + 600_000},"reason":"spray"}""")
            m.join()
            f.run(1)
            assertEquals(ChatJoin.ASK, m.current.join)
            assertNull(m.current.error)
            assertNotNull(m.current.banText)
            // a channel nobody can join (private, archived, gone): the question goes, nothing is asked again
            answer = HttpResult(403, """{"error":"forbidden"}""")
            m.join()
            f.run(1)
            assertEquals(ChatJoin.REFUSED, m.current.join)
            assertNull(m.current.error)
            val asked = changes(f).size
            m.join()
            f.run(1)
            assertEquals(asked, changes(f).size)
            // read again, it is a question again, and this time it works
            answer = null
            m.refresh()
            f.run(1)
            assertEquals(ChatJoin.ASK, m.current.join)
            m.join()
            f.run(1)
            assertNull(m.current.join)
            assertEquals(1, m.current.items.size)
        } finally {
            m.close()
        }
    }

    /** Only the channel says that nobody can join it: a refused sign-in, or a refusal without a word of the chat, can be tried again. */
    @Test
    fun aRefusedSignInDoesNotTakeTheJoinButtonAway() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = openedByLink(f)
        try {
            for (status in listOf(400, 403, 404)) {
                f.before = { r ->
                    when {
                        r.url.endsWith("/join") -> HttpResult(401, """{"error":"session expired"}""")
                        r.url.endsWith("/bootstrap") -> HttpResult(status, """{"error":"sign in again"}""")
                        else -> null
                    }
                }
                m.join()
                f.run(1)
                assertEquals(ChatJoin.ASK, m.current.join, "sign-in refused with $status")
                assertEquals("sign in again", m.current.error, "sign-in refused with $status")
                f.before = { r -> if (r.url.endsWith("/join")) HttpResult(status, "<html>Forbidden</html>") else null }
                m.join()
                f.run(1)
                assertEquals(ChatJoin.ASK, m.current.join, "no word of the chat, $status")
                assertNotNull(m.current.error, "no word of the chat, $status")
            }
            f.before = null
            m.join()
            f.run(1)
            assertNull(m.current.join)
        } finally {
            m.close()
            f.run(1)
        }
    }

    /** A refused session is no question to join, and neither is a server that fails. */
    @Test
    fun onlyAChannelThatRefusesTheReaderAsksThemToJoin() = runTest {
        for (status in listOf(401, 502)) {
            val f = ChatFixture(this)
            f.start()
            f.before = { r -> if (r.method == "GET" && "/ch-public/posts" in r.url) HttpResult(status, "") else null }
            val m = openedByLink(f)
            try {
                assertEquals(emptyList(), changes(f), "$status")
                assertNull(m.current.join, "$status")
                assertNotNull(m.current.error, "$status")
            } finally {
                m.close()
                f.run(1)
            }
        }
    }

    /** RN `_handleJoinChannel`: what was said before the join does not count as unread, also when nobody reads it here. */
    @Test
    fun aJoinAnsweredAfterTheReaderLeftAddsTheChannelAsRead() = runTest {
        for (gone in listOf("left", "another account")) {
            val f = ChatFixture(this, users = listOf(ChatFixture.USER, "spike-yan"))
            f.start()
            val m = openedByLink(f)
            val release = CompletableDeferred<Unit>()
            f.app.authBackend.gate = { r -> if (r.url.endsWith("/join")) release.await() }
            try {
                m.join()
                f.run(1)
                assertEquals(ChatJoin.JOINING, m.current.join)
                val before = reads(f)
                // nothing more is asked while it is out
                m.join()
                m.refresh()
                f.run(1)
                if (gone == "left") m.close() else f.env.session.switchTo("spike-yan")
                f.run(1)
                release.complete(Unit)
                f.run(1)
                assertEquals(listOf("POST channels/ch-public/join", "POST channels/ch-public/view"), changes(f), gone)
                assertEquals(before, reads(f), gone)
                assertEquals(emptyList(), m.current.items, gone)
                assertEquals(emptyList(), toasts(f), gone)
            } finally {
                f.app.authBackend.gate = null
                m.close()
                f.run(1)
            }
            if (gone == "left") {
                val list = f.env.chat.chatsModel().also { it.show(); f.idle() }
                assertEquals(0, list.current.rows.first { it.title == "Hive Devs" }.unread)
                list.close()
            }
        }
    }

    @Test
    fun aRefusalFromBeforeTheJoinSaysNothingAfterIt() = runTest {
        val f = ChatFixture(this)
        f.start()
        thread(f, "ch-ecency", "O", "Ecency").run { setPinned(asked(this).id, true); f.run(1); close() }
        // what is asked before the join is answered after it, and refused
        for (what in listOf("posts", "pinned")) {
            var joined = false
            f.before = { r -> if (!joined && r.method == "GET" && "/ch-ecency/posts" in r.url) HttpResult(403, """{"error":"forbidden"}""") else null }
            val refusal = CompletableDeferred<Unit>()
            var held = false
            // the pinned messages are on their way when the first page is refused
            val counting = CompletableDeferred<Unit>()
            f.app.authBackend.gate = { r ->
                if (what == "pinned" && !held) {
                    if (r.url.endsWith("/ch-ecency/posts")) counting.await()
                    if (r.url.endsWith("/ch-ecency/pinned")) { held = true; counting.complete(Unit); refusal.await() }
                }
            }
            val m = openedByLink(f, "ch-ecency")
            try {
                assertEquals(ChatJoin.ASK, m.current.join)
                if (what == "posts") {
                    f.app.authBackend.gate = { r -> if (!held && r.method == "GET" && r.url.endsWith("/ch-ecency/posts")) { held = true; refusal.await() } }
                    m.refresh()
                    f.run(1)
                }
                assertTrue(held, what)
                joined = true
                m.join()
                f.run(1)
                val shown = m.current.items
                assertTrue(shown.isNotEmpty(), what)
                assertEquals(1, m.current.pinnedCount, what)
                f.before = { r -> if (r.method == "GET" && r.url.endsWith("/ch-ecency/$what")) HttpResult(403, """{"error":"forbidden"}""") else null }
                refusal.complete(Unit)
                f.run(1)
                assertNull(m.current.join, what)
                assertEquals(shown, m.current.items, what)
                assertEquals(1, m.current.pinnedCount, what)
                assertFalse(m.current.isLoading || m.current.isRefreshing, what)
            } finally {
                f.before = null
                f.app.authBackend.gate = null
                m.close()
                f.run(1)
            }
        }
    }

    /** Taken out of a channel a link opened: what it said is not shown any more, and they are asked. */
    @Test
    fun aReaderTakenOutOfAChannelIsAsked() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = openedByLink(f, "ch-ecency")
        try {
            m.setPinned(asked(m).id, true)
            f.run(1)
            for (said in listOf("after they were taken out", null)) {
                assertNull(m.current.join)
                val shown = texts(m)
                assertTrue(shown.isNotEmpty())
                assertEquals(1, m.current.pinnedCount)
                assertTrue(m.current.memberCount > 0)
                val changed = changes(f, "ch-ecency").size
                f.before = { r -> if (r.method == "GET" && "/ch-ecency/" in r.url) HttpResult(404, """{"error":"no channel member"}""") else null }
                m.refresh()
                f.run(1)
                assertEquals(ChatJoin.ASK, m.current.join)
                assertEquals(emptyList(), m.current.items)
                assertEquals(0 to 0, m.current.memberCount to m.current.pinnedCount)
                // what the connection still brings is not shown nor marked as read
                said?.let { f.chat.incoming("ch-ecency", it) }
                f.run(1)
                assertEquals(emptyList(), m.current.items)
                assertEquals(changed, changes(f, "ch-ecency").size)
                f.before = null
                m.join()
                f.run(1)
                assertEquals(listOfNotNull(said) + shown, texts(m))
                assertEquals(listOf("POST channels/ch-ecency/join", "POST channels/ch-ecency/view"), changes(f, "ch-ecency").drop(changed))
            }
        } finally {
            f.before = null
            m.close()
        }
    }

    @Test
    fun aChannelJoinedHereIsInTheListOnReturn() = runTest {
        val f = ChatFixture(this)
        f.start()
        val list = f.env.chat.chatsModel().also { it.show(); f.idle() }
        // also when it could not be marked as read
        f.before = { r -> if (r.url.endsWith("/ch-public/view")) HttpResult(502, "") else null }
        val m = openedByLink(f)
        m.join()
        f.run(1)
        assertTrue(list.current.rows.none { it.title == "Hive Devs" })
        m.close()
        f.run(1)
        assertTrue(list.current.rows.any { it.title == "Hive Devs" })
        list.close()
    }

    /** What was read counts as read, also when the chat did not hear of it while the conversation was open. */
    @Test
    fun aConversationReadWhileTheChatDidNotAnswerIsMarkedAsReadLater() = runTest {
        for (how in listOf("refused", "left before the answer", "joined and left")) {
            val id = if (how == "joined and left") "ch-public" else "ch-ecency"
            val f = ChatFixture(this)
            f.start()
            val unread = f.env.badges.current.chats
            f.before = { r -> if (r.url.endsWith("/view")) HttpResult(502, "") else null }
            val answer = CompletableDeferred<Unit>()
            if (how == "left before the answer") f.app.authBackend.gate = { r -> if (r.url.endsWith("/$id/view")) answer.await() }
            if (how == "joined and left") f.app.authBackend.gate = { r -> if (r.url.endsWith("/$id/join")) answer.await() }
            val m = openedByLink(f, id)
            if (how == "joined and left") m.join()
            f.run(1)
            m.close()
            f.run(1)
            answer.complete(Unit)
            f.run(1_000)
            f.app.authBackend.gate = null
            if (how != "joined and left") assertEquals(unread, f.env.badges.current.chats, how)
            f.before = null
            val asked = changes(f, id).size
            f.env.chat.onForeground()
            f.run(1_000)
            assertEquals(listOf("POST channels/$id/view"), changes(f, id).drop(asked), how)
            if (how != "joined and left") assertTrue(f.env.badges.current.chats < unread, "$how: ${f.env.badges.current.chats} of $unread")
            // once
            f.env.chat.onForeground()
            f.run(1_000)
            assertEquals(asked + 1, changes(f, id).size, how)
        }
    }

    /** Until when a channel was read is the chat's time: a phone whose clock is ahead or behind counts nothing else as read. */
    @Test
    fun whatCameAfterAJoinStaysUnreadWhateverThePhonesClock() = runTest {
        for (serverAhead in listOf(-3_600_000L, 0L, 3_600_000L)) for (newer in listOf(false, true)) {
            val what = "ahead by $serverAhead, newer message: $newer"
            val f = ChatFixture(this)
            f.serverAhead = serverAhead
            f.start()
            f.before = { r -> if (r.url.endsWith("/view")) HttpResult(502, "") else null }
            val m = openedByLink(f)
            m.join()
            m.close()
            f.run(5_000)
            assertEquals("POST channels/ch-public/join", changes(f).first(), what)
            if (newer) f.chat.incoming("ch-public", "nobody has seen this")
            f.before = null
            val asked = changes(f).size
            f.env.chat.onForeground()
            f.run(1_000)
            assertEquals(if (newer) emptyList() else listOf("POST channels/ch-public/view"), changes(f).drop(asked), what)
        }
    }

    /** To mark a conversation as read counts for all of it: with a message nobody has seen yet it stays unread. */
    @Test
    fun aConversationWithNewerMessagesIsNotMarkedAsReadLater() = runTest {
        for (how in listOf("a newer message", "the account left")) {
            val f = ChatFixture(this, users = listOf(ChatFixture.USER, "spike-yan"))
            f.start()
            f.before = { r -> if (r.url.endsWith("/view")) HttpResult(502, "") else null }
            val m = openedByLink(f, "ch-ecency")
            m.close()
            f.run(1_000)
            if (how == "a newer message") f.chat.incoming("ch-ecency", "nobody has seen this") else {
                f.env.session.logout(ChatFixture.USER)
                f.run(1)
            }
            f.before = null
            val asked = changes(f, "ch-ecency").size
            repeat(2) {
                f.env.chat.onForeground()
                f.run(1_000)
            }
            assertEquals(asked, changes(f, "ch-ecency").size, how)
            if (how == "a newer message") assertTrue(f.env.badges.current.chats > 0)
        }
    }

    @Test
    fun aJoinThatFailsAfterTheReaderLeftIsSaid() = runTest {
        val f = ChatFixture(this)
        f.start()
        val until = f.app.clock() + 2 * 3_600_000
        val said = listOf(
            HttpResult(502, "") to ChatsModel.UNABLE_TO_JOIN,
            HttpResult(403, """{"error":"forbidden"}""") to "You don't have access to this conversation.",
            HttpResult(403, """{"error":"x","prop":"ecency_chat_banned_until","bannedUntil":$until,"reason":"spray"}""") to
                ChatBan.notice(ChatBanInfo(until, "spray"), f.app.clock()),
        )
        for ((answer, text) in said) {
            f.before = null
            val m = openedByLink(f)
            f.before = { r -> answer.takeIf { r.url.endsWith("/join") } }
            m.join()
            m.close()
            f.run(1)
            val shown = toasts(f)
            assertTrue(shown.size == 1 && shown.first().startsWith(text), "$text: $shown")
        }
        f.before = null
    }

    @Test
    fun aChannelJoinedElsewhereShowsWhenItIsReadAgain() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = openedByLink(f)
        try {
            assertEquals(ChatJoin.ASK, m.current.join)
            // a read that fails keeps the question, with the reason
            f.before = { r -> if (r.method == "GET" && "/ch-public/posts" in r.url) HttpResult(502, "") else null }
            m.refresh()
            f.run(1)
            assertEquals(ChatJoin.ASK, m.current.join)
            assertNotNull(m.current.error)
            assertFalse(m.current.loaded, "it does not say it is empty as well")
            f.before = null
            f.env.chat.call(ChatFixture.USER) { f.env.chat.api.join(it.token, "ch-public") }
            m.refresh()
            f.run(1)
            assertNull(m.current.join)
            assertNull(m.current.error)
            assertEquals(1, m.current.items.size)
            assertEquals("Hive Devs" to "O", m.current.title to m.current.type)
        } finally {
            f.before = null
            m.close()
        }
    }

    /** Joined on another device while the question stands here: what is said before the page is here shows with it. */
    @Test
    fun whatIsSaidWhileAChannelJoinedElsewhereIsReadShows() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = openedByLink(f)
        try {
            assertEquals(ChatJoin.ASK, m.current.join)
            f.env.chat.call(ChatFixture.USER) { f.env.chat.api.join(it.token, "ch-public") }
            val held = f.holdNext { it.method == "GET" && it.url.endsWith("/ch-public/posts") }
            m.refresh()
            f.run(1)
            f.chat.incoming("ch-public", "said meanwhile")
            f.run(1)
            held.complete(Unit)
            f.run(1)
            assertNull(m.current.join)
            assertEquals("said meanwhile", texts(m).first())
        } finally {
            f.before = null
            m.close()
            f.run(1)
        }
    }

    @Test
    fun aReplySendsTheAuthorsNameWhateverTheLanguage() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        val question = m.current.items.filterIsInstance<ChatMessageItem>().first { it.post.message.startsWith("Has anyone") }
        m.replyTo(question)
        try {
            // the language changes between quoting and sending: the chat still gets the account name, never display text
            com.ecency.core.l10n.PseudoLocales.install(com.ecency.core.l10n.PseudoLocales.ACCENTED)
            m.setText("me too")
            m.send()
            f.idle()
        } finally {
            com.ecency.core.l10n.L10n.setLanguage(com.ecency.core.l10n.L10n.SOURCE)
        }
        val body = f.body(f.chatRequests().last { it.method == "POST" && it.url.endsWith("/ch-ecency/posts") })
        assertEquals("spike-bob", body["props"]!!.jsonObject["parent_username"]!!.jsonPrimitive.content)
        // an unknown author is shown in the current language and never sent as a name
        val unknown = ChatQuote("p1", null, "hi")
        assertEquals("Unknown user", unknown.author)
        assertNull(unknown.username)
    }

    @Test
    fun ownMessagesCanBeEditedWhenTheFirstSessionReadFailed() = runTest {
        // the tester's report: no Edit in the message menu. The thread's first session read failed (a flaky network),
        // the history then loaded through a fresh session, and the viewer stayed unknown: no message was "own".
        val f = ChatFixture(this)
        f.start()
        f.run(ChatService.CACHE_MILLIS + 1)
        var failed = false
        f.before = { r -> if (!failed && r.url.endsWith("/bootstrap")) { failed = true; HttpResult(503, "{}") } else null }
        val m = thread(f, "ch-ecency", "O", "Ecency")
        f.before = null
        m.setText("mine")
        m.send()
        f.idle()
        assertTrue(failed, "the first session read was refused")
        val mine = m.current.items.filterIsInstance<ChatMessageItem>().first { it.post.message == "mine" }
        assertTrue(mine.own)
        assertTrue(ChatMessageAction.EDIT in m.actions(mine))
    }

    @Test
    fun sendingEditingReactingPinningAndRemoving() = runTest {
        val f = ChatFixture(this, moderates = setOf("hive-125125"))
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        assertTrue(m.current.canModerate && m.current.canPin)
        m.setText("hi :smile:")
        assertTrue(m.current.canSend)
        m.send()
        f.idle()
        val sent = f.chatRequests().last { it.method == "POST" && it.url.endsWith("/ch-ecency/posts") }
        val body = f.body(sent)
        assertEquals("hi 😄", body["message"]!!.jsonPrimitive.content)
        assertEquals("", body["rootId"]!!.jsonPrimitive.content)
        assertTrue(body["pendingPostId"]!!.jsonPrimitive.content.startsWith("u-${ChatFixture.USER}_"))
        assertEquals("", m.current.text)
        val mine = m.current.items.first() as ChatMessageItem
        assertTrue(mine.own)
        assertEquals("hi 😄", mine.spans.joinToString("") { it.text })
        assertEquals(listOf(ChatMessageAction.REPLY, ChatMessageAction.COPY, ChatMessageAction.SHARE, ChatMessageAction.TRANSLATE, ChatMessageAction.EDIT, ChatMessageAction.PIN, ChatMessageAction.REMOVE), m.actions(mine))

        // a reply carries the quote
        val question = m.current.items.filterIsInstance<ChatMessageItem>().first { it.post.message.startsWith("Has anyone") }
        assertEquals(listOf(ChatMessageAction.REPLY, ChatMessageAction.COPY, ChatMessageAction.SHARE, ChatMessageAction.TRANSLATE, ChatMessageAction.PIN, ChatMessageAction.REMOVE), m.actions(question))
        m.replyTo(question)
        m.setText("me too")
        m.send()
        f.idle()
        val replyBody = f.body(f.chatRequests().last { it.method == "POST" && it.url.endsWith("/ch-ecency/posts") })
        assertEquals(question.id, replyBody["rootId"]!!.jsonPrimitive.content)
        assertEquals("spike-bob", replyBody["props"]!!.jsonObject["parent_username"]!!.jsonPrimitive.content)
        assertNull(m.current.replyTo)

        // edit
        val own = m.current.items.filterIsInstance<ChatMessageItem>().first { it.own && it.post.message == "hi 😄" }
        m.startEdit(own)
        assertEquals("hi 😄", m.current.text)
        assertEquals(own.id, m.current.editingId)
        m.setText("hi again")
        m.send()
        f.idle()
        assertEquals("hi again", f.body(f.chatRequests().last { it.method == "PATCH" })["message"]!!.jsonPrimitive.content)
        assertTrue((m.current.items.first { it.id == own.id } as ChatMessageItem).edited)

        // react, then take it back
        m.react(question, "heart")
        f.idle()
        assertEquals("POST", f.chatRequests().last { it.url.endsWith("/reactions") }.method)
        assertTrue((m.current.items.first { it.id == question.id } as ChatMessageItem).reactions.single().reacted)
        m.react(m.current.items.first { it.id == question.id } as ChatMessageItem, "heart")
        f.idle()
        assertEquals("DELETE", f.chatRequests().last { it.url.endsWith("/reactions") }.method)
        assertTrue((m.current.items.first { it.id == question.id } as ChatMessageItem).reactions.isEmpty())
        f.before = { r -> if (r.url.endsWith("/reactions")) HttpResult(500, "{}") else null }
        m.react(question, "heart")
        f.idle()
        assertEquals(ChatThreadModel.REACTION_ERROR, f.env.ui.current.toast?.text)
        f.before = null

        // pin, then remove a message of someone else (a moderator may)
        m.setPinned(question.id, true)
        f.idle()
        assertEquals(1, m.current.pinnedCount)
        val pinned = m.pinnedModel().also { it.start(); f.idle() }
        assertEquals(listOf(question.id), pinned.current.items.map { it.post.id })
        pinned.unpin(pinned.current.items.single())
        f.idle()
        assertTrue(pinned.current.items.isEmpty())
        assertEquals(0, m.current.pinnedCount)
        m.remove(question)
        f.idle()
        assertTrue(m.current.items.none { it.id == question.id })
    }

    /** #3468: the demo channel's notes message is a heading, a list with a mention, a quote and an ordered list. */
    @Test
    fun aMessageWithBlocksShowsThemWithItsMentions() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        val item = m.current.items.filterIsInstance<ChatMessageItem>().first { it.post.message == DemoChat.BLOCKS_MESSAGE }
        val blocks = item.blocks
        assertEquals(listOf("ChatHeadingBlock", "ChatListBlock", "ChatQuoteBlock", "ChatListBlock"), blocks.map { it::class.simpleName }, "$blocks")
        val bullets = blocks[1] as ChatListBlock
        val mention = (bullets.items[1].blocks.single() as ChatParagraphBlock).spans.single { it.url != null }
        assertEquals("@spike-alice" to "https://ecency.com/@spike-alice", mention.text to mention.url)
        assertTrue((blocks[3] as ChatListBlock).ordered)
        assertTrue(item.spans.joinToString("") { it.text }.startsWith("Club notes\n• read the guide first"), "${item.spans}")
    }

    @Test
    fun aRebuildParsesOnlyNewAndEditedMessages() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        val parsed = m.spanParses
        assertTrue(parsed > 0)
        val question = m.current.items.filterIsInstance<ChatMessageItem>().first { it.post.message.startsWith("Has anyone") }
        m.react(question, "heart")
        f.idle()
        assertEquals(parsed, m.spanParses, "a reaction rebuilds the rows without parsing any message again")
        // the quote keeps its markdown as typed, the message itself shows the marks
        val spans = (m.current.items.first { it.id == question.id } as ChatMessageItem).spans
        assertTrue(spans.any { it.italic && it.text == "new" } && spans.any { it.code && it.text == "fast" }, "$spans")
        m.setText("one more")
        m.send()
        f.idle()
        assertEquals(parsed + 1, m.spanParses)
    }

    @Test
    fun anOpenConversationSignsInOnceHoweverLongItIsRead() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        try {
            m.setActive(true)
            f.run(1)
            val made = f.env.chat.bootstraps
            val question = m.current.items.filterIsInstance<ChatMessageItem>().first { it.post.message.startsWith("Has anyone") }
            for (emoji in listOf("heart", "wave", "tada")) {
                f.run(40_000)
                m.react(question, emoji)
                f.run(1)
            }
            f.run(40_000)
            m.setText("still here")
            m.send()
            f.run(1)
            assertTrue(m.current.items.filterIsInstance<ChatMessageItem>().any { it.post.message == "still here" })
            assertEquals(made, f.env.chat.bootstraps, "no action waited for a new sign-in")
        } finally {
            m.close()
        }
    }

    @Test
    fun aRebuildKeepsWhatWasReadOfAMessage() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        fun shown(text: String) = m.current.items.filterIsInstance<ChatMessageItem>().first { it.post.message.startsWith(text) }
        try {
            m.setActive(true)
            f.run(1)
            f.chat.incoming("ch-ecency", "Sunset https://x.com/sunset.png")
            f.run(1)
            val first = shown("Sunset")
            assertEquals("Sunset", first.spans.joinToString("") { it.text })
            f.chat.incoming("ch-ecency", "Nice one")
            f.run(1)
            assertSame(first.images, shown("Sunset").images, "its pictures are not looked for again")
            assertSame(first.blocks, shown("Sunset").blocks)
            // an edit is read again
            f.chat.edit("ch-ecency", first.id, "Sunset again https://x.com/other.png")
            f.run(1)
            val edited = shown("Sunset again")
            assertEquals("Sunset again", edited.spans.joinToString("") { it.text })
            assertTrue(edited.images.single() != first.images.single())
            // another image server set meanwhile: the pictures go through it from the next rebuild on
            f.env.setImageServer("https://img.ecency.com")
            f.chat.incoming("ch-ecency", "And another")
            f.run(1)
            assertTrue(shown("Sunset again").images.single().startsWith("https://img.ecency.com/p/"))
        } finally {
            m.close()
        }
    }

    @Test
    fun aMessageShowsItsFirstPicturesAndCountsTheRest() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        fun pictures(n: Int) = (1..n).joinToString(" ") { "https://x.com/$it.png" }
        fun shown(text: String) = m.current.items.filterIsInstance<ChatMessageItem>().first { it.post.message.startsWith(text) }
        try {
            m.setActive(true)
            f.run(1)
            f.chat.incoming("ch-ecency", "Album ${pictures(9)} https://x.com/1.png")
            f.chat.incoming("ch-ecency", "Few ${pictures(4)}")
            f.run(1)
            val album = shown("Album")
            assertEquals("Album", album.spans.joinToString("") { it.text }.trim())
            assertEquals(9, album.images.size, "the same picture once, for the gallery too")
            // the same pictures in the same order, asked for the size of the bubble
            fun sized(item: ChatMessageItem) = item.images.map { "$it&width=${ChatMessageItem.SHOWN_IMAGE_WIDTH}" }
            assertEquals(sized(album).take(4), album.shownImages)
            assertEquals(5, album.moreImages)
            val few = shown("Few")
            assertEquals(4, few.images.size)
            assertEquals(sized(few), few.shownImages)
            assertEquals(0, few.moreImages)
            // an upload is asked for that size too, not for its whole file; the gallery shows the file
            f.chat.incoming("ch-ecency", "Upload https://images.ecency.com/DQmUpload/photo.jpg")
            f.run(1)
            val upload = shown("Upload")
            assertEquals(listOf("https://i.ecency.com/DQmUpload/photo.jpg"), upload.images)
            assertTrue(upload.shownImages.single().let { it.startsWith("https://i.ecency.com/p/") && it.endsWith("&width=1024") }, "${upload.shownImages}")
        } finally {
            m.close()
        }
    }

    @Test
    fun onlyASendTheServerTookBumpsTheSentVersion() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        assertEquals(0, m.current.sentVersion)
        // a refused send ends sending without a success
        f.before = { r -> if (r.method == "POST" && r.url.endsWith("/ch-ecency/posts")) HttpResult(500, "{}") else null }
        m.setText("refused")
        m.send()
        f.idle()
        assertFalse(m.current.sending)
        assertEquals(0, m.current.sentVersion, "a failed send is no success")
        assertEquals("refused", m.current.text)
        f.before = null

        // a slow send: the bound frees the button, the success only comes when the server answers
        val held = CompletableDeferred<Unit>()
        f.app.authBackend.gate = { r -> if (r.method == "POST" && r.url.endsWith("/ch-ecency/posts")) held.await() }
        m.send()
        f.run(1)
        assertTrue(m.current.sending)
        f.run(ChatThreadModel.SEND_BOUND_MILLIS + 1)
        assertFalse(m.current.sending, "the bound frees the button")
        assertEquals(0, m.current.sentVersion, "the bound is no success")
        held.complete(Unit)
        f.idle()
        f.app.authBackend.gate = null
        assertEquals(1, m.current.sentVersion)
        assertEquals("", m.current.text)

        // a thread whose load failed still counts a send that went out
        f.before = { r -> if (r.method == "GET" && r.url.contains("/ch-photo/posts")) HttpResult(502, "") else null }
        val failedLoad = thread(f, "ch-photo", "O", "Photo")
        assertNotNull(failedLoad.current.error)
        f.before = null
        failedLoad.setText("still here")
        failedLoad.send()
        f.idle()
        assertEquals(1, failedLoad.current.sentVersion)
    }

    /** Every create held: the n-th POST waits for its answer, then goes through (true) or fails (false). */
    private class HeldCreates {
        val answers = mutableListOf<CompletableDeferred<Boolean>>()
        val ids = mutableListOf<String>()
    }

    private fun holdCreates(f: ChatFixture, edits: Boolean = false): HeldCreates {
        val held = HeldCreates()
        f.app.authBackend.gate = { r ->
            val create = r.method == "POST" && r.url.endsWith("/ch-ecency/posts")
            if (create || (edits && r.method == "PATCH")) {
                held.ids += f.body(r)["pendingPostId"]?.jsonPrimitive?.content.orEmpty()
                val mine = CompletableDeferred<Boolean>().also { held.answers += it }
                if (!mine.await()) throw IllegalStateException("offline")
            }
        }
        return held
    }

    @Test
    fun anEchoBeforeTheAnswerCountsTheSendOnce() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        try {
            m.setActive(true)
            f.run(1)
            m.consumeScroll()
            val held = holdCreates(f)
            val answers = held.answers
            m.setText("echo first")
            m.send()
            f.run(1)
            assertEquals(1, answers.size)
            f.chat.echoOwn("ch-ecency", "echo first", held.ids.single())
            f.run(1)
            assertEquals(1, m.current.sentVersion, "the echo proves the send")
            assertFalse(m.current.sending)
            assertEquals("", m.current.text)
            // the thread may sit at the unread marker: the sent message is scrolled to, whichever of echo and answer lands first
            val sent = m.current.items.filterIsInstance<ChatMessageItem>().single { it.post.message == "echo first" }
            assertEquals(sent.id, m.current.scrollTo, "the echo scrolls to the sent message")
            m.consumeScroll()
            answers.single().complete(true)
            f.run(1)
            assertEquals(1, m.current.sentVersion, "the answer after the echo is the same send")
            assertNull(m.current.scrollTo, "and does not scroll again")
            assertEquals(1, m.current.items.count { (it as? ChatMessageItem)?.post?.message == "echo first" })
            // the usual order (answer and echo from the server): once
            f.app.authBackend.gate = null
            m.setText("answer first")
            m.send()
            f.run(1)
            f.run(1)
            assertEquals(2, m.current.sentVersion)
        } finally {
            f.app.authBackend.gate = null
            m.close()
        }
    }

    @Test
    fun aSuccessClearsWhatItSentWithButKeepsTextTypedSince() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        val question = m.current.items.filterIsInstance<ChatMessageItem>().first { it.post.message.startsWith("Has anyone") }

        // a reply: the quote goes, the next text stays
        var held = holdCreates(f)
        m.replyTo(question)
        m.setText("me too")
        m.send()
        f.run(1)
        m.setText("next")
        held.answers.single().complete(true)
        f.run(1)
        assertNull(m.current.replyTo, "the next message is no reply")
        assertEquals("next", m.current.text)
        assertEquals(1, m.current.sentVersion)

        // a link card
        m.setText("see https://ecency.com/@spike-alice/fake-post-1")
        f.idle()
        assertNotNull(m.current.preview)
        held = holdCreates(f)
        m.send()
        f.run(1)
        m.setText("plain")
        held.answers.single().complete(true)
        f.run(1)
        assertNull(m.current.preview, "the card went with the message")
        assertEquals("plain", m.current.text)

        // an edit: the next tap sends a new message, not the same edit again
        f.app.authBackend.gate = null
        f.idle()
        val own = m.current.items.filterIsInstance<ChatMessageItem>().first { it.own }
        m.startEdit(own)
        held = holdCreates(f, edits = true)
        m.setText("edited")
        m.send()
        f.run(1)
        m.setText("new one")
        held.answers.single().complete(true)
        f.run(1)
        assertNull(m.current.editingId)
        assertEquals("new one", m.current.text)

        // a reply quote chosen while the send ran is the next message's: it stays
        held = holdCreates(f)
        m.send()
        f.run(1)
        m.replyTo(question)
        held.answers.single().complete(true)
        f.run(1)
        assertEquals(question.id, m.current.replyTo?.postId)
        f.app.authBackend.gate = null
    }

    @Test
    fun aSupersededSendsLateEchoStillCounts() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        try {
            m.setActive(true)
            f.run(1)
            val held = holdCreates(f)
            m.setText("first")
            m.send()
            f.run(ChatThreadModel.SEND_BOUND_MILLIS + 1)
            m.setText("second")
            m.send()
            f.run(1)
            // the first one's answer never comes, its echo does
            f.chat.echoOwn("ch-ecency", "first", held.ids[0])
            f.run(1)
            assertEquals(1, m.current.sentVersion)
            assertTrue(m.current.sending, "the second send still holds the button")
            assertEquals("second", m.current.text)
            assertEquals(1, m.current.items.count { (it as? ChatMessageItem)?.post?.message == "first" })
            held.answers.forEach { it.complete(true) }
            f.run(1)
            assertEquals(2, m.current.sentVersion)
            assertFalse(m.current.sending)
        } finally {
            f.app.authBackend.gate = null
            m.close()
        }
    }

    @Test
    fun aRetrysEchoWithoutItsIdStillMatches() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        try {
            m.setActive(true)
            f.run(1)
            holdCreates(f)
            m.setText("again")
            m.send()
            f.run(ChatThreadModel.SEND_BOUND_MILLIS + 1)
            m.send()
            f.run(1)
            // a server that echoes without the pending id: matched by text within the window of the retry
            f.chat.echoOwn("ch-ecency", "again", "")
            f.run(1)
            assertEquals(1, m.current.sentVersion)
            assertFalse(m.current.sending)
        } finally {
            f.app.authBackend.gate = null
            m.close()
        }
    }

    @Test
    fun aReTapAfterTheBoundIsTheSameCreate() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        val held = holdCreates(f)
        val answers = held.answers
        m.setText("slow one")
        m.send()
        f.run(ChatThreadModel.SEND_BOUND_MILLIS + 1)
        assertFalse(m.current.sending)
        m.send()
        f.run(1)
        assertTrue(m.current.sending)
        answers.forEach { it.complete(true) }
        f.run(1)
        f.idle()
        f.app.authBackend.gate = null
        val ids = held.ids
        assertEquals(2, ids.size)
        assertEquals(1, ids.toSet().size, "one pending post id: the server keeps one post")
        assertEquals(1, m.current.items.count { (it as? ChatMessageItem)?.post?.message == "slow one" })
        assertEquals(1, m.current.sentVersion)
        assertFalse(m.current.sending)
    }

    /** The half minute a send holds the button ends with the send: it does not free the button of an edit made after a failure. */
    @Test
    fun anEditAfterAFailedSendHoldsTheButtonUntilItsOwnAnswer() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        m.setText("mine")
        m.send()
        f.idle()
        val held = holdCreates(f, edits = true)
        m.setText("lost")
        m.send()
        f.run(1)
        held.answers[0].complete(false)
        f.run(1)
        assertFalse(m.current.sending)
        fun mine() = m.current.items.filterIsInstance<ChatMessageItem>().first { it.own }
        m.startEdit(mine())
        m.setText("mine, better")
        m.send()
        f.run(ChatThreadModel.SEND_BOUND_MILLIS + 1)
        assertTrue(m.current.sending)
        held.answers[1].complete(true)
        f.run(1)
        assertFalse(m.current.sending)
        assertEquals("mine, better", mine().post.message)
        f.app.authBackend.gate = null
    }

    @Test
    fun aSlowSendEndingDuringTheNextOneLeavesItAlone() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        try {
            m.setActive(true)
            f.run(1)
            val held = holdCreates(f)
            val answers = held.answers
            m.setText("first")
            m.send()
            f.run(ChatThreadModel.SEND_BOUND_MILLIS + 1)
            m.setText("second")
            m.send()
            f.run(1)
            val (first, second) = held.ids[0] to held.ids[1]
            assertTrue(first != second)
            // the first one lands while the second is in flight: counted, but the button and the composer stay the second's
            answers[0].complete(true)
            f.run(1)
            assertEquals(1, m.current.sentVersion)
            assertTrue(m.current.sending, "the second send still holds the button")
            assertEquals("second", m.current.text)
            // the second one's echo is still recognised
            f.chat.echoOwn("ch-ecency", "second", second)
            f.run(1)
            assertEquals(2, m.current.sentVersion)
            assertFalse(m.current.sending)
            assertEquals("", m.current.text)
            answers[1].complete(true)
            f.run(1)
            assertEquals(2, m.current.sentVersion)
            assertEquals(1, m.current.items.count { (it as? ChatMessageItem)?.post?.message == "second" })

            // a slow send that fails during the next one: its toast, nothing taken from the next
            m.setText("third")
            m.send()
            f.run(ChatThreadModel.SEND_BOUND_MILLIS + 1)
            m.setText("fourth")
            m.send()
            f.run(1)
            val fourth = held.ids.last()
            answers[2].complete(false)
            f.run(1)
            assertNotNull(f.env.ui.current.toast, "the third one's failure is told")
            assertTrue(m.current.sending)
            assertEquals("fourth", m.current.text)
            f.chat.echoOwn("ch-ecency", "fourth", fourth)
            f.run(1)
            assertEquals(3, m.current.sentVersion, "the fourth's echo still matches")
            assertFalse(m.current.sending)
            answers[3].complete(true)
            f.run(1)
        } finally {
            f.app.authBackend.gate = null
            m.close()
        }
    }

    @Test
    fun aBanShowsAStandingNoticeAndAnExpiryLessBanAToast() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        val until = f.app.clock() + 2 * 3_600_000
        f.before = { r ->
            if (r.method == "POST" && r.url.endsWith("/posts")) HttpResult(403, """{"error":"operator text","prop":"ecency_chat_banned_until","bannedUntil":$until,"reason":"spray"}""") else null
        }
        m.setText("spam")
        m.send()
        f.run(1)
        assertEquals(
            "You're paused from posting because the same message went to several channels at once. You can still read chat. Posting unlocks in about 2 hours.",
            m.current.banText,
        )
        assertEquals("spam", m.current.text, "the text stays")
        f.run(2 * 3_600_000 + ChatBan.TICK_MILLIS)
        assertNull(m.current.ban, "the notice lifts itself")
        f.before = { r -> if (r.method == "POST" && r.url.endsWith("/posts")) HttpResult(403, """{"error":"x","prop":"ecency_chat_banned_until"}""") else null }
        m.send()
        f.run(1)
        assertEquals(ChatBan.GENERIC, f.env.ui.current.toast?.text)
        assertNull(m.current.ban)
    }

    /** Every write to a message waits until the returned signal completes, before the server sees it. */
    private fun holdWrites(f: ChatFixture): CompletableDeferred<Unit> {
        val release = CompletableDeferred<Unit>()
        f.app.authBackend.gate = { r -> if (r.method != "GET" && "/posts" in r.url) release.await() }
        return release
    }

    private fun writes(f: ChatFixture) = f.chatRequests().filter { it.method != "GET" && "/posts" in it.url }

    /** Every toast shown so far, oldest first; they are gone then. */
    private fun toasts(f: ChatFixture): List<String> = f.toasts()

    /** What can be done to a message, by name: each on a conversation just opened. */
    private val messageWrites: List<Pair<String, (ChatThreadModel) -> Unit>> = listOf(
        "message" to { m -> m.setText("on my way"); m.send() },
        "edit" to { m -> m.startEdit(own(m)); m.setText("edited"); m.send() },
        "reaction" to { m -> m.react(asked(m), "tada") },
        "pin" to { m -> m.setPinned(asked(m).id, true) },
        "deletion" to { m -> m.remove(own(m)) },
    )

    private fun own(m: ChatThreadModel) = m.current.items.filterIsInstance<ChatMessageItem>().first { it.own }

    private fun asked(m: ChatThreadModel) = m.current.items.filterIsInstance<ChatMessageItem>().first { it.post.message.startsWith("Has anyone") }

    @Test
    fun whatIsDoneJustBeforeLeavingAConversationReachesTheServerOnce() = runTest {
        val f = ChatFixture(this)
        f.start()
        thread(f, "ch-ecency", "O", "Ecency").run { setText("mine"); send(); f.idle(); close() }
        val reached = messageWrites.associate { (name, act) ->
            val m = thread(f, "ch-ecency", "O", "Ecency")
            val release = holdWrites(f)
            val before = writes(f).size
            act(m)
            f.run(1)
            m.close()
            release.complete(Unit)
            f.run(1)
            f.app.authBackend.gate = null
            name to writes(f).size - before
        }
        assertEquals(messageWrites.associate { it.first to 1 }, reached)
        assertEquals(emptyList(), toasts(f), "what worked is not announced on the next screen")
        // the conversation opened again shows all of it: the new message was edited, then removed
        val m = thread(f, "ch-ecency", "O", "Ecency")
        assertEquals(listOf("mine"), m.current.items.filterIsInstance<ChatMessageItem>().filter { it.own }.map { it.post.message })
        assertTrue(asked(m).post.isPinned)
        assertTrue(asked(m).reactions.any { it.emojiName == "tada" && it.reacted })
        m.close()
    }

    @Test
    fun aMessageStillOnItsWayShowsInTheConversationOpenedAgain() = runTest {
        val f = ChatFixture(this)
        f.start()
        val left = thread(f, "ch-ecency", "O", "Ecency")
        val release = holdWrites(f)
        left.setText("on my way")
        left.send()
        f.run(1)
        left.close()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        try {
            m.setActive(true)
            f.run(1)
            assertEquals("", m.current.text)
            assertTrue(m.current.items.none { (it as? ChatMessageItem)?.own == true })
            release.complete(Unit)
            f.run(1)
            assertEquals(listOf("on my way"), m.current.items.filterIsInstance<ChatMessageItem>().filter { it.own }.map { it.post.message })
            assertEquals(0, m.current.sentVersion, "sent by the conversation that was left")
        } finally {
            f.app.authBackend.gate = null
            m.close()
        }
    }

    @Test
    fun whatFailsAfterLeavingAConversationIsSaid() = runTest {
        val f = ChatFixture(this)
        f.start()
        thread(f, "ch-ecency", "O", "Ecency").run { setText("mine"); send(); f.idle(); close() }
        val said = messageWrites.associate { (name, act) ->
            val m = thread(f, "ch-ecency", "O", "Ecency")
            val release = holdWrites(f)
            act(m)
            f.run(1)
            m.close()
            f.before = { r -> if (r.method != "GET" && "/posts" in r.url) HttpResult(403, """{"error":"not here"}""") else null }
            release.complete(Unit)
            f.run(1)
            f.app.authBackend.gate = null
            f.before = null
            name to toasts(f)
        }
        // the conversation is gone: its text names what was not done, not only why
        assertEquals(
            mapOf(
                "message" to listOf(L.native.chatThread.unableToSendYour),
                "edit" to listOf(L.native.chatThread.unableToSendYour),
                "reaction" to listOf(ChatThreadModel.REACTION_ERROR),
                "pin" to listOf(L.alert.error),
                "deletion" to listOf(L.native.chatThread.unableToRemoveMessage),
            ),
            said,
        )
        // a ban has no notice to stand in any more
        val m = thread(f, "ch-ecency", "O", "Ecency")
        val until = f.app.clock() + 2 * 3_600_000
        f.before = { r -> if (r.method == "POST" && r.url.endsWith("/posts")) HttpResult(403, """{"error":"x","prop":"ecency_chat_banned_until","bannedUntil":$until,"reason":"spray"}""") else null }
        val release = holdWrites(f)
        m.setText("spam")
        m.send()
        f.run(1)
        m.close()
        release.complete(Unit)
        f.run(1)
        assertEquals(listOf(ChatBan.notice(ChatBanInfo(until, "spray"), f.app.clock())), toasts(f))
        f.app.authBackend.gate = null
    }

    @Test
    fun aMessageOnItsWayAtAnAccountSwitchStaysWithItsAccount() = runTest {
        val f = ChatFixture(this, users = listOf(ChatFixture.USER, "spike-yan"))
        f.start()
        val token = mutableListOf<String?>()
        f.before = { r -> if (r.url.endsWith("/bootstrap")) HttpResult(200, """{"ok":true,"userId":"u-${f.body(r)["username"]!!.jsonPrimitive.content}","token":"chat-of-${f.body(r)["username"]!!.jsonPrimitive.content}"}""") else null }
        f.env.chat.forget(listOf(ChatFixture.USER))
        for ((name, act) in messageWrites) {
            f.env.session.switchTo(ChatFixture.USER)
            f.idle()
            val m = thread(f, "ch-ecency", "O", "Ecency")
            val release = holdWrites(f)
            act(m)
            f.run(1)
            toasts(f)
            f.env.session.switchTo("spike-yan")
            f.run(1)
            assertNull(m.current.account)
            val left = m.current
            assertTrue(left.items.isEmpty())
            toasts(f)
            release.complete(Unit)
            f.run(1)
            f.app.authBackend.gate = null
            token += writes(f).last().headers[ChatApi.TOKEN_HEADER]
            assertEquals(left, m.current, "$name: nothing of the conversation comes back for the next account")
            assertEquals(emptyList(), toasts(f), name)
            m.close()
        }
        assertEquals(List(messageWrites.size) { "chat-of-${ChatFixture.USER}" }, token.toList())
    }

    @Test
    fun aMessageThatWaitedForASignInWhenItsAccountLeftIsNotSentAndSaidSo() = runTest {
        val f = ChatFixture(this, users = listOf(ChatFixture.USER, "spike-yan"))
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        val signIn = CompletableDeferred<Unit>()
        var refused = false
        f.before = { r -> if (!refused && r.method == "POST" && r.url.endsWith("/posts")) HttpResult(401, "{}").also { refused = true } else null }
        f.app.authBackend.gate = { r -> if (r.url.endsWith("/bootstrap")) signIn.await() }
        m.setText("too late")
        m.send()
        f.run(1)
        assertTrue(refused)
        val before = writes(f).size
        f.env.session.logout(ChatFixture.USER)
        f.run(1)
        toasts(f)
        signIn.complete(Unit)
        f.run(1)
        f.app.authBackend.gate = null
        assertEquals(before, writes(f).size, "nothing goes out for an account that left")
        assertEquals(listOf(L.native.chatThread.unableToSendYour), toasts(f))
        m.close()
    }

    @Test
    fun aReactionTappedBeforeTheAccountIsKnownTurnsOverWhatWasShown() = runTest {
        val f = ChatFixture(this, users = listOf(ChatFixture.USER, "spike-yan"))
        f.start()
        val liked = thread(f, "ch-ecency", "O", "Ecency").run { react(asked(this), "tada"); f.idle(); asked(this).also { close() } }
        assertTrue(liked.reactions.any { it.emojiName == "tada" && it.reacted })
        // the chat sign-in failed when the conversation opened: the viewer is not known yet
        f.env.chat.forget(null)
        f.before = { r -> if (r.url.endsWith("/bootstrap")) HttpResult(503, "{}") else null }
        val m = thread(f, "ch-ecency", "O", "Ecency")
        f.before = null
        assertNull(m.current.viewerId)
        val signIn = CompletableDeferred<Unit>()
        f.app.authBackend.gate = { r -> if (r.url.endsWith("/bootstrap")) signIn.await() }
        m.react(liked, "tada")
        f.run(1)
        f.env.session.switchTo("spike-yan")
        f.run(1)
        signIn.complete(Unit)
        f.run(1)
        f.app.authBackend.gate = null
        assertEquals("DELETE", writes(f).last().method, "the reaction shown as one's own is taken back, not added again")
        assertNull(m.current.viewerId, "the next account is not told who tapped")
        m.close()
    }

    @Test
    fun liveEventsTypingAndTheLockFollowTheScreen() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        try {
            m.setActive(true)
            f.run(1)
            assertEquals("wss://ecency.com/api/mattermost/websocket?token=demo-chat-token", f.app.relay.opened.last())
            assertTrue(m.current.connected)
            f.chat.incoming("ch-ecency", "live hello")
            f.chat.incoming("ch-photo", "elsewhere")
            f.run(1)
            assertEquals("live hello", (m.current.items.first() as ChatMessageItem).spans.joinToString("") { it.text })
            assertTrue(m.current.items.none { (it as? ChatMessageItem)?.post?.message == "elsewhere" })
            f.chat.typing("ch-ecency", "spike-bob")
            f.run(1)
            assertEquals("spike-bob is typing...", m.current.typing)
            f.run(ChatThreadModel.TYPING_MILLIS + 1)
            assertNull(m.current.typing)
            val first = m.current.items.first() as ChatMessageItem
            f.chat.react("ch-ecency", first.id, "heart", "spike-carol")
            f.run(1)
            assertEquals(1, (m.current.items.first() as ChatMessageItem).reactions.single().count)
            // our own send echoes once
            m.setText("echo me")
            m.send()
            f.run(1)
            assertEquals(1, m.current.items.count { (it as? ChatMessageItem)?.post?.message == "echo me" })
            // composing sends a typing event, at most every 2 s ("echo me" above sent one)
            f.run(ChatThreadModel.TYPING_SEND_MILLIS)
            val typingBefore = f.chat.typingSent.size
            m.setText("a")
            m.setText("ab")
            f.run(1)
            assertEquals(listOf("ch-ecency"), f.chat.typingSent.drop(typingBefore), "one typing event per 2 s")
            f.run(ChatThreadModel.TYPING_SEND_MILLIS)
            m.setText("abc")
            f.run(1)
            assertEquals(2, f.chat.typingSent.size - typingBefore, "the next one after 2 s")
            m.setText("")
            f.run(ChatThreadModel.TYPING_SEND_MILLIS)
            m.setText("")
            f.run(1)
            assertEquals(2, f.chat.typingSent.size - typingBefore, "an empty composer sends none")
            m.setActive(false)
            f.run(1)
            assertFalse(m.current.connected)
        } finally {
            // a failed check must not leave the websocket's heartbeat running into runTest's idle wait
            m.close()
        }
    }

    private fun texts(m: ChatThreadModel) = m.current.items.filterIsInstance<ChatMessageItem>().map { it.spans.joinToString("") { s -> s.text } }

    /** A tapped quote scrolls to the quoted message and marks it a moment (an addition to RN, owner request). */
    @Test
    fun aTappedQuoteScrollsToTheQuotedMessageAndMarksIt() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        try {
            val reply = m.current.items.filterIsInstance<ChatMessageItem>().first { it.quote != null }
            val quoted = reply.quote!!.postId
            assertTrue(m.current.items.any { it.id == quoted }, "the quoted message is loaded")
            m.openQuote(quoted)
            f.run(1)
            assertEquals(quoted, m.current.scrollTo)
            assertEquals(quoted, m.current.highlightId)
            m.consumeScroll()
            f.run(ChatThreadModel.HIGHLIGHT_MILLIS + 1)
            assertNull(m.current.highlightId, "the mark goes after a moment")
        } finally {
            m.close()
        }
    }

    /** A quote of a message older than the loaded pages reads the pages before until it is there. */
    @Test
    fun aQuoteOfAnOlderMessagePagesBackToIt() = runTest {
        val f = ChatFixture(this)
        f.chat.seedHistory("ch-ecency", read = 40, unread = 40)
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        try {
            val quoted = f.chat.idOf("ch-ecency", DemoChat.LONG_MESSAGE)!!
            assertFalse(m.current.items.any { it.id == quoted }, "not loaded yet")
            m.openQuote(quoted)
            f.idle()
            assertTrue(m.current.items.any { it.id == quoted }, "read back to it")
            assertEquals(quoted, m.current.scrollTo)
        } finally {
            m.close()
        }
    }

    /** A quoted message that is not in the chat any more says so, after reading back to the start. */
    @Test
    fun aQuoteOfAMessageThatIsGoneSaysSo() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        try {
            m.openQuote("gone-post")
            f.idle()
            assertNull(m.current.scrollTo)
            assertEquals(L.native.chatThread.quotedMessageNotFound, f.env.ui.current.toast?.text)
        } finally {
            m.close()
        }
    }

    /** Review of #3735: another quote tapped while the first one's mark shows opens it. */
    @Test
    fun anotherQuoteDuringTheMarkOpensIt() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        try {
            val ids = m.current.items.filterIsInstance<ChatMessageItem>().map { it.id }
            m.openQuote(ids[0])
            f.run(1)
            m.consumeScroll()
            m.openQuote(ids[1])
            f.run(1)
            assertEquals(ids[1], m.current.scrollTo, "the second quote opens")
            assertEquals(ids[1], m.current.highlightId)
            f.run(ChatThreadModel.HIGHLIGHT_MILLIS + 1)
            assertNull(m.current.highlightId)
        } finally {
            m.close()
        }
    }

    /** Review of #3735: another quote tapped while the first one is looked for in older pages opens it, and the first is dropped. */
    @Test
    fun anotherQuoteDuringALookupOpensIt() = runTest {
        val f = ChatFixture(this)
        f.chat.seedHistory("ch-ecency", read = 40, unread = 40)
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        try {
            val older = f.chat.idOf("ch-ecency", DemoChat.LONG_MESSAGE)!!
            val loaded = m.current.items.filterIsInstance<ChatMessageItem>().last().id
            val held = kotlinx.coroutines.CompletableDeferred<Unit>()
            f.app.authBackend.gate = { r -> if (r.url.contains("/posts") && r.url.contains("before=")) held.await() }
            m.openQuote(older)
            f.run(1)
            m.openQuote(loaded)
            f.run(1)
            assertEquals(loaded, m.current.scrollTo, "the second quote opens at once")
            m.consumeScroll()
            f.app.authBackend.gate = null
            held.complete(Unit)
            f.idle()
            assertNull(m.current.scrollTo, "the first lookup no longer jumps")
        } finally {
            f.app.authBackend.gate = null
            m.close()
        }
    }

    /** Review of #3735: a quote tapped again after an older page failed to load looks again. */
    @Test
    fun aQuoteAfterAFailedOlderPageLooksAgain() = runTest {
        val f = ChatFixture(this)
        f.chat.seedHistory("ch-ecency", read = 40, unread = 40)
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        try {
            val older = f.chat.idOf("ch-ecency", DemoChat.LONG_MESSAGE)!!
            f.before = { r -> if (r.url.contains("/posts") && r.url.contains("before=")) HttpResult(502, "") else null }
            m.openQuote(older)
            f.idle()
            assertNotNull(m.current.olderError, "the older page failed")
            f.before = null
            m.openQuote(older)
            f.idle()
            assertTrue(m.current.items.any { it.id == older }, "read back to it on the second tap")
            assertEquals(older, m.current.scrollTo)
        } finally {
            f.before = null
            m.close()
        }
    }

    /** Review of #3735: a quote lookup cut short by an account switch says nothing. */
    @Test
    fun aQuoteLookupEndedByAnAccountSwitchSaysNothing() = runTest {
        val f = ChatFixture(this, users = listOf(ChatFixture.USER, "spike-yan"))
        f.chat.seedHistory("ch-ecency", read = 40, unread = 40)
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        try {
            val older = f.chat.idOf("ch-ecency", DemoChat.LONG_MESSAGE)!!
            val held = kotlinx.coroutines.CompletableDeferred<Unit>()
            f.app.authBackend.gate = { r -> if (r.url.contains("/posts") && r.url.contains("before=")) held.await() }
            m.openQuote(older)
            f.run(1)
            while (true) f.env.ui.dismiss(f.env.ui.current.toast?.id ?: break)
            f.env.session.switchTo("spike-yan")
            f.run(1)
            f.app.authBackend.gate = null
            held.complete(Unit)
            f.idle()
            // every toast shown since (the switch has its own, queued first)
            val toasts = mutableListOf<String>()
            while (true) { val t = f.env.ui.current.toast ?: break; toasts += t.text; f.env.ui.dismiss(t.id) }
            assertFalse(L.native.chatThread.quotedMessageNotFound in toasts, "no not found for a lookup the account left: $toasts")
        } finally {
            f.app.authBackend.gate = null
            m.close()
        }
    }

    /** Review of #3735: an older page that brings nothing new (a server that ignores the cursor) ends the history. */
    @Test
    fun anOlderPageOfOnlyLoadedMessagesEndsTheHistory() = runTest {
        val f = ChatFixture(this)
        f.chat.seedHistory("ch-ecency", read = 40, unread = 40)
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        try {
            var asked = 0
            f.before = { r ->
                if (r.url.contains("/posts") && r.url.contains("before=")) {
                    asked++
                    f.chat.http(r.copy(url = r.url.substringBefore("?")))
                } else null
            }
            m.openQuote("gone-post")
            f.idle()
            assertEquals(1, asked, "the same page is not asked for again")
            assertFalse(m.current.hasMore)
            assertEquals(L.native.chatThread.quotedMessageNotFound, f.env.ui.current.toast?.text)
        } finally {
            f.before = null
            m.close()
        }
    }

    /** Review of #3706: a return while an older page is loading catches up once that load ends. */
    @Test
    fun aReturnDuringAnOlderPageLoadCatchesUpWhenItEnds() = runTest {
        val f = ChatFixture(this)
        f.chat.seedHistory("ch-ecency", read = 40)
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        try {
            m.setActive(true)
            f.run(1)
            m.setActive(false)
            f.run(1)
            f.chat.incoming("ch-ecency", "sent while away")
            // the older page is held while the thread comes back
            val held = kotlinx.coroutines.CompletableDeferred<Unit>()
            f.app.authBackend.gate = { r -> if (r.url.contains("/posts") && r.url.contains("before=")) held.await() }
            m.loadMore()
            f.run(1)
            m.setActive(true)
            f.run(1)
            f.run(1)
            assertFalse("sent while away" in texts(m))
            f.app.authBackend.gate = null
            held.complete(Unit)
            f.run(1)
            f.run(1)
            assertTrue("sent while away" in texts(m), "caught up after the load: ${texts(m).take(3)}")
        } finally {
            m.setActive(false)
            f.run(1)
        }
    }

    /** Review of #3706: a socket that drops on an open thread reads what it missed once it is up again. */
    @Test
    fun aDroppedSocketOnAnOpenThreadCatchesUpWhenItIsBack() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        try {
            m.setActive(true)
            f.run(1)
            assertTrue(m.current.connected)
            f.chat.dropSockets()
            f.run(1)
            f.chat.incoming("ch-ecency", "sent during the drop")
            f.run(60_000)
            f.run(1)
            assertTrue(m.current.connected, "reconnected")
            assertTrue("sent during the drop" in texts(m), texts(m).take(3).toString())
        } finally {
            m.setActive(false)
            f.run(1)
        }
    }

    /** What can arrive in place of a page: nothing, no JSON, no list, a list of which no message can be read. */
    private val noPages = listOf("", "null", "<html>Bad gateway</html>", "{}", "[1,2]", """{"posts":null}""", """{"posts":[1,2]}""", """{"order":["a"],"posts":{"a":1}}""", """{"order":["a"],"posts":{}}""")

    /** Only a page without messages is an empty one: after any other answer the messages stay, and so does the history before them. */
    @Test
    fun anAnswerThatIsNoPageKeepsTheConversation() = runTest {
        val f = ChatFixture(this)
        f.chat.seedHistory("ch-ecency", read = 40, unread = 40)
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        val messages = texts(m)
        assertTrue(messages.isNotEmpty() && m.current.hasMore)
        var answer = ""
        f.before = { r -> if (r.method == "GET" && ("/ch-ecency/posts" in r.url || r.url.endsWith("/pinned"))) HttpResult(200, answer) else null }
        for (body in noPages) {
            answer = body
            for ((read, ask) in listOf("pull to refresh" to m::refresh, "page before" to m::loadMore)) {
                ask()
                f.idle()
                assertEquals(messages, texts(m), "$read: <$body>")
                assertTrue(m.current.hasMore, "$read: <$body>")
                assertNotNull(m.current.error, "$read: <$body>")
            }
            val pinned = m.pinnedModel().also { it.start(); f.idle() }
            assertNotNull(pinned.current.error, "pinned: <$body>")
            pinned.close()
        }
        answer = """{"posts":[]}"""
        m.refresh()
        f.idle()
        assertEquals(emptyList(), texts(m))
        assertFalse(m.current.hasMore)
        assertNull(m.current.error)
        m.close()
    }

    @Test
    fun aCatchUpThatCannotBeReadKeepsTheConversationAndIsReadLater() = runTest {
        for (body in noPages) {
            val f = ChatFixture(this)
            f.start()
            val m = thread(f, "ch-ecency", "O", "Ecency")
            try {
                m.setActive(true)
                f.run(1)
                val messages = texts(m)
                f.before = { r -> if (r.method == "GET" && r.url.endsWith("/ch-ecency/posts")) HttpResult(200, body) else null }
                f.chat.dropSockets()
                f.run(1)
                f.chat.incoming("ch-ecency", "sent during the drop")
                f.run(60_000)
                f.run(1)
                assertTrue(m.current.connected, "reconnected")
                assertEquals(messages, texts(m), "<$body>")
                f.before = null
                m.setActive(false)
                f.run(1)
                m.setActive(true)
                f.run(1)
                f.run(1)
                assertEquals(listOf("sent during the drop") + messages, texts(m), "<$body>")
            } finally {
                f.before = null
                m.close()
                f.run(1)
            }
        }
    }

    /** How the first live connection of a conversation is made; nothing said before it is up reaches it. */
    private enum class FirstConnection { SLOW_TO_OPEN, SLOW_TO_SAY_HELLO, REFUSED_AT_FIRST }

    /** The next live connection is up only once the returned signal completes. */
    private fun holdConnection(f: ChatFixture, how: FirstConnection = FirstConnection.SLOW_TO_OPEN): CompletableDeferred<Unit> {
        val ready = CompletableDeferred<Unit>()
        f.app.relay.chat = HasSocketFactory {
            if (how == FirstConnection.SLOW_TO_OPEN) ready.await()
            if (how == FirstConnection.REFUSED_AT_FIRST && !ready.isCompleted) throw IllegalStateException("connection reset")
            object : HasSocket {
                private var server: HasSocket? = null
                override suspend fun send(text: String) {
                    ready.await()
                    (server ?: f.chat.socket().also { server = it }).send(text)
                }
                override val incoming get() = server!!.incoming
                override suspend fun close() { server?.close() }
            }
        }
        return ready
    }

    private fun newestReads(f: ChatFixture) = f.chatRequests().count { it.method == "GET" && it.url.endsWith("/ch-ecency/posts") }

    @Test
    fun aMessageSentWhileTheConnectionIsBeingMadeShowsOnceItIsUp() = runTest {
        for (how in FirstConnection.entries) {
            val f = ChatFixture(this)
            f.start()
            val m = thread(f, "ch-ecency", "O", "Ecency")
            try {
                val ready = holdConnection(f, how)
                m.setActive(true)
                f.run(500)
                f.chat.incoming("ch-ecency", "in between")
                f.run(200)
                assertFalse(m.current.connected, "$how: not up before the server says hello")
                ready.complete(Unit)
                f.run(5_000)
                assertTrue(m.current.connected, "$how")
                assertEquals("in between", texts(m).first(), "$how")
                // from here on the connection brings what is said
                val reads = newestReads(f)
                f.chat.incoming("ch-ecency", "after it")
                f.run(1)
                assertEquals(listOf("after it", "in between"), texts(m).take(2), "$how")
                assertEquals(reads, newestReads(f), "$how")
            } finally {
                m.close()
                f.run(1)
            }
        }
    }

    /** The page was asked for before the connection was up and answers after it: what came between the two is read again. */
    @Test
    fun aPageThatAnswersAfterTheConnectionIsUpIsReadAgain() = runTest {
        val f = ChatFixture(this)
        f.start()
        f.env.chat.hint("ch-ecency", ChatHint(null, "Ecency", emptyMap()), ChatFixture.USER)
        val m = f.env.chat.threadModel("ch-ecency", "O")
        val page = f.holdNext { it.method == "GET" && it.url.endsWith("/ch-ecency/posts") }
        val ready = holdConnection(f)
        try {
            m.setActive(true)
            m.start()
            f.run(1)
            f.chat.incoming("ch-ecency", "in between")
            ready.complete(Unit)
            f.run(1)
            assertTrue(m.current.connected)
            assertFalse(m.current.loaded, "the page is still out")
            page.complete(Unit)
            f.run(1)
            assertEquals("in between", texts(m).first())
            assertEquals(m.current.items.map { it.id }.distinct(), m.current.items.map { it.id }, "each message once")
        } finally {
            m.close()
        }
    }

    /** More than a page was said between the first page and the connection: the thread has no hole, whatever came live since. */
    @Test
    fun moreThanAPageSaidWhileTheConnectionIsBeingMadeLeavesNoHole() = runTest {
        val f = ChatFixture(this)
        f.start()
        f.chat.pageSize = 4
        f.env.chat.hint("ch-ecency", ChatHint(null, "Ecency", emptyMap()), ChatFixture.USER)
        val m = f.env.chat.threadModel("ch-ecency", "O")
        val page = f.holdNext { it.method == "GET" && it.url.endsWith("/ch-ecency/posts") }
        val ready = holdConnection(f)
        try {
            m.setActive(true)
            m.start()
            f.run(1)
            for (n in 1..5) { f.chat.incoming("ch-ecency", "between $n"); f.run(1) }
            ready.complete(Unit)
            f.run(1)
            f.chat.incoming("ch-ecency", "live")
            f.run(1)
            page.complete(Unit)
            f.run(1)
            while (m.current.hasMore) { m.loadMore(); f.run(1) }
            assertEquals(listOf("live", "between 5", "between 4", "between 3", "between 2", "between 1", "Another old new message after you looked."), texts(m).take(7))
        } finally {
            m.close()
        }
    }

    /** Opening reads the newest page, the pages before it a short one asks for, and the newest once more when live. */
    @Test
    fun anOpeningReadsTheNewestPageOnceMoreAndOnlyThen() = runTest {
        val f = ChatFixture(this)
        f.start()
        f.chat.pageSize = 4
        f.env.chat.hint("ch-ecency", ChatHint(null, "Ecency", emptyMap()), ChatFixture.USER)
        val m = f.env.chat.threadModel("ch-ecency", "O")
        fun pages() = f.chatRequests().filter { it.method == "GET" && "/ch-ecency/posts" in it.url }.map { if ("before=" in it.url) "older" else "newest" }
        try {
            m.setActive(true)
            m.start()
            f.run(1)
            assertTrue(m.current.connected)
            assertEquals(listOf("newest", "older", "older", "newest"), pages())
            assertEquals(6, m.current.items.filterIsInstance<ChatMessageItem>().size)
            // a page asked for while the connection is up leaves nothing to read again
            m.refresh()
            f.run(1)
            assertEquals(listOf("newest", "older", "older"), pages().drop(4))
        } finally {
            m.close()
        }
    }

    /** A conversation opened and looked at while the chat sign-in answers [status]. */
    private fun openedWithoutASession(f: ChatFixture, status: Int = 503): ChatThreadModel {
        f.env.chat.forget(null)
        f.before = { r -> if (r.url.endsWith("/bootstrap")) HttpResult(status, "{}") else null }
        f.env.chat.hint("ch-ecency", ChatHint(null, "Ecency", emptyMap()), ChatFixture.USER)
        val m = f.env.chat.threadModel("ch-ecency", "O")
        m.setActive(true)
        m.start()
        f.run(1)
        assertNotNull(m.current.error, "the first page could not be read")
        assertTrue(f.app.relay.opened.isEmpty())
        return m
    }

    @Test
    fun aConversationOpenedWithoutASessionGoesLiveWithTheRefreshThatWorks() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = openedWithoutASession(f)
        try {
            f.before = null
            m.refresh()
            f.run(1)
            assertTrue(m.current.connected)
            f.chat.incoming("ch-ecency", "said later")
            f.run(1)
            assertEquals("said later", texts(m).first())
            assertEquals(1, f.app.relay.opened.size)
            // live already: another refresh opens no second connection
            m.refresh()
            f.run(1)
            assertEquals(1, f.app.relay.opened.size)
        } finally {
            m.close()
        }
    }

    @Test
    fun aConversationOpenedWithoutASessionLoadsAndGoesLiveWhenTheNetworkIsBack() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = openedWithoutASession(f)
        try {
            f.env.connectivity.setOnline(false)
            f.run(1)
            f.before = null
            val ready = holdConnection(f)
            f.env.connectivity.setOnline(true)
            f.run(1)
            assertNull(m.current.error)
            assertEquals("Another old new message after you looked.", texts(m).firstOrNull(), "its messages do not wait for the connection")
            ready.complete(Unit)
            f.run(1)
            assertTrue(m.current.connected)
            // a conversation that is there and live asks for nothing when the network comes and goes
            val reads = newestReads(f)
            f.env.connectivity.setOnline(false)
            f.run(1)
            f.env.connectivity.setOnline(true)
            f.run(1)
            assertEquals(reads, newestReads(f))
            assertEquals(1, f.app.relay.opened.size)
        } finally {
            m.close()
        }
    }

    /** What makes a conversation read again after its sign-in failed. */
    private val secondTries: List<Pair<String, (ChatFixture, ChatThreadModel) -> Unit>> = listOf(
        "the network is back" to { f, _ -> for (on in listOf(false, true)) { f.env.connectivity.setOnline(on); f.run(1) } },
        "a return" to { f, m -> for (on in listOf(false, true)) { m.setActive(on); f.run(1) } },
        "a refresh" to { f, m -> m.refresh(); f.run(1) },
    )

    /** A link or a restored conversation knows only its id: its name, its type and what depends on them come once the chat answers. */
    @Test
    fun aConversationOpenedByLinkGetsItsNameOnceTheChatAnswers() = runTest {
        for ((how, again) in secondTries) for ((id, name, type) in listOf(Triple("ch-ecency", "Ecency", "O"), Triple("ch-dm-alice", "spike-alice", "D"), Triple("ch-group", "Book club", "G"))) {
            val f = ChatFixture(this)
            f.start()
            f.env.chat.forget(null)
            f.before = { r -> if (r.url.endsWith("/bootstrap")) HttpResult(503, "{}") else null }
            val m = openedByLink(f, id)
            try {
                assertNotNull(m.current.error)
                f.before = null
                again(f, m)
                val s = m.current
                assertEquals(name to type, s.title to s.type, "$how $id")
                assertTrue(s.connected && s.items.isNotEmpty() && s.memberCount > 0, "$how $id")
                assertEquals(type == "D", s.showDmWarning, "$how $id")
                assertEquals(type == "G", s.groupOwner, "$how $id")
            } finally {
                f.before = null
                m.close()
                f.run(1)
            }
        }
    }

    @Test
    fun aReturnAfterAFailedSignInKnowsWhoReads() = runTest {
        for ((how, again) in secondTries) {
            val f = ChatFixture(this)
            f.start()
            thread(f, "ch-ecency", "O", "Ecency").run { setText("mine"); send(); f.idle(); close() }
            val m = openedWithoutASession(f)
            try {
                f.before = null
                again(f, m)
                val mine = m.current.items.filterIsInstance<ChatMessageItem>().first { it.post.message == "mine" }
                assertTrue(mine.own, how)
                assertTrue(ChatMessageAction.EDIT in m.actions(mine), how)
                assertEquals(5, m.current.memberCount, how)
                assertTrue(m.members().any { it.online }, how)
            } finally {
                f.before = null
                m.close()
                f.run(1)
            }
        }
    }

    /** Each read around the messages can fail alone: it is asked again with the next page of newest messages, and what was known stays. */
    @Test
    fun whatCouldNotBeReadAroundTheMessagesIsReadOnTheReturn() = runTest {
        for (what in listOf("/ch-dm-alice/members", "/ch-dm-alice/pinned", "/mattermost/channels")) {
            val f = ChatFixture(this)
            f.start()
            thread(f, "ch-dm-alice", "D", "spike-alice").run { setPinned(current.items.first().id, true); f.idle(); close() }
            var failing = true
            f.before = { r -> if (failing && r.method == "GET" && r.url.endsWith(what)) HttpResult(502, "") else null }
            val m = openedByLink(f, "ch-dm-alice")
            try {
                fun known() = m.current.pinnedCount == 1 && m.current.type == "D" && m.members().size == 2
                assertTrue(texts(m).isNotEmpty(), "$what: the messages show")
                assertFalse(known(), what)
                failing = false
                for (on in listOf(false, true)) { m.setActive(on); f.run(1) }
                assertTrue(known(), what)
                // read once, they are not asked for with every return
                val asked = f.paths().count { it.endsWith("/ch-dm-alice/members") }
                for (on in listOf(false, true)) { m.setActive(on); f.run(1) }
                assertEquals(asked, f.paths().count { it.endsWith("/ch-dm-alice/members") }, what)
            } finally {
                f.before = null
                m.close()
                f.run(1)
            }
        }
    }

    /** What stands around the messages and cannot be read is asked for with the newest page, not once more with every page before. */
    @Test
    fun pagesBeforeDoNotAskAgainForWhatFailsAroundTheMessages() = runTest {
        for (what in listOf("/pinned", "/members", "/mattermost/channels")) {
            val f = ChatFixture(this)
            f.chat.seedHistory("ch-ecency", read = 100)
            f.start()
            f.chat.pageSize = 16
            f.before = { r -> if (r.method == "GET" && r.url.endsWith(what)) HttpResult(502, "") else null }
            val m = openedByLink(f, "ch-ecency")
            try {
                val asked = mutableListOf<String>()
                f.app.authBackend.gate = { r -> if ("/api/mattermost/" in r.url) asked += r.url }
                repeat(5) { m.loadMore(); f.run(1) }
                assertEquals(List(5) { true }, asked.map { "/ch-ecency/posts?before=" in it }, "$what: $asked")
                asked.clear()
                f.before = null
                m.refresh()
                f.run(1)
                assertEquals(1, asked.count { it.endsWith(what) }, what)
            } finally {
                f.app.authBackend.gate = null
                f.before = null
                m.close()
                f.run(1)
            }
        }
    }

    /** A pin can go in although its answer is lost on the way: the number of pinned messages is right again on the return. */
    @Test
    fun aPinWhoseAnswerWasLostIsCounted() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = openedByLink(f, "ch-ecency")
        try {
            f.before = { r -> if (r.url.endsWith("/pin")) { f.chat.http(r); HttpResult(504, "") } else null }
            m.setPinned(asked(m).id, true)
            f.run(1)
            assertEquals(0, m.current.pinnedCount)
            f.before = null
            for (on in listOf(false, true)) { m.setActive(on); f.run(1) }
            assertTrue(asked(m).post.isPinned)
            assertEquals(1, m.current.pinnedCount)
        } finally {
            f.before = null
            m.close()
        }
    }

    /** On a first visit there is no earlier one to mark "New messages" from, whatever is read again after this one was marked. */
    @Test
    fun aFirstVisitGetsNoMarkerAboveWhatIsSaidDuringIt() = runTest {
        for (what in listOf("/ch-public/members", "/mattermost/channels", "nothing else")) {
            val f = ChatFixture(this)
            f.start()
            var failing = true
            f.before = { r -> if (failing && r.method == "GET" && r.url.endsWith(what)) HttpResult(502, "") else null }
            val m = openedByLink(f)
            try {
                m.join()
                f.run(1)
                assertTrue("POST channels/ch-public/view" in changes(f), what)
                failing = false
                f.run(1_000)
                for (on in listOf(false, true)) { m.setActive(on); f.run(1) }
                f.chat.incoming("ch-public", "said during the visit")
                f.run(1)
                assertEquals("said during the visit", texts(m).first(), what)
                assertNull(m.current.unreadItemId, what)
            } finally {
                f.before = null
                m.close()
                f.run(1)
            }
        }
    }

    /** What nobody looks at is neither loaded nor marked read when the network is back; it loads on the return. */
    @Test
    fun aConversationNobodyLooksAtWaitsForTheReturn() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = openedWithoutASession(f)
        try {
            f.before = null
            m.setActive(false)
            val asked = newestReads(f)
            for (on in listOf(false, true)) { f.env.connectivity.setOnline(on); f.run(1) }
            assertEquals(asked, newestReads(f))
            m.setActive(true)
            f.run(1)
            assertTrue(m.current.connected)
            assertEquals("Another old new message after you looked.", texts(m).first())
            assertEquals(5, m.current.memberCount)
            assertNotNull(m.current.viewerId)
        } finally {
            m.close()
        }
    }

    /** A connection that gave up on a bad network is made again when the network is back, but only while someone looks. */
    @Test
    fun aConnectionThatGaveUpIsMadeAgainWhenTheNetworkIsBack() = runTest {
        val f = ChatFixture(this)
        f.chat.seedHistory("ch-ecency", read = 100)
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        fun offAndOn() { for (on in listOf(false, true)) { f.env.connectivity.setOnline(on); f.run(1) } }
        try {
            holdConnection(f)
            m.setActive(true)
            f.run(ChatSocket.CONNECT_TIMEOUT_MILLIS + 1)
            f.app.relay.chat = HasSocketFactory { f.chat.socket() }
            f.run(ChatSocket.MAX_RECONNECT_DELAY_MILLIS)
            assertEquals(1, f.app.relay.opened.size, "it gave up")
            m.setActive(false)
            offAndOn()
            assertEquals(1, f.app.relay.opened.size, "nobody looks")
            f.chat.incoming("ch-ecency", "said meanwhile")
            m.setActive(true)
            f.run(1)
            assertTrue(m.current.connected)
            f.app.relay.chat = HasSocketFactory { throw HasSocketRefused(403) }
            f.chat.dropSockets()
            f.run(ChatSocket.MAX_RECONNECT_DELAY_MILLIS)
            assertFalse(m.current.connected, "refused")
            f.app.relay.chat = HasSocketFactory { f.chat.socket() }
            f.run(ChatSocket.MAX_RECONNECT_DELAY_MILLIS)
            // reading back is no reason to ask again
            val opened = f.app.relay.opened.size
            m.loadMore()
            f.run(1)
            assertEquals(opened, f.app.relay.opened.size)
            assertFalse(m.current.connected)
            offAndOn()
            assertTrue(m.current.connected)
            assertEquals("said meanwhile", texts(m).first())
        } finally {
            m.close()
        }
    }

    /** The page failed, the live connection did not: once it is up the conversation reads what it owes. */
    @Test
    fun aFirstPageThatFailedIsReadOnceTheConnectionIsUp() = runTest {
        val f = ChatFixture(this)
        f.start()
        f.before = { r -> if (r.method == "GET" && "/ch-ecency/posts" in r.url) HttpResult(502, "") else null }
        val m = thread(f, "ch-ecency", "O", "Ecency")
        try {
            assertNotNull(m.current.error)
            f.before = null
            m.setActive(true)
            f.run(1)
            assertTrue(m.current.connected)
            assertEquals("Another old new message after you looked.", texts(m).first())
            assertNull(m.current.error, "nothing is said to have failed any more")
        } finally {
            m.close()
        }
    }

    /** The sign-in for the connection answers when nobody looks any more: locked, another account, or left. */
    @Test
    fun aSignInThatAnswersTooLateOpensNoConnection() = runTest {
        for (gone in listOf("locked", "another account", "inactive", "left")) {
            val f = ChatFixture(this, users = listOf(ChatFixture.USER, "spike-yan"), pin = "1234")
            f.start()
            "1234".forEach { f.env.appLock.enterDigit(it.digitToInt()) }
            f.idle()
            val m = thread(f, "ch-ecency", "O", "Ecency")
            try {
                f.run(ChatService.CACHE_MILLIS + 1)
                val signIn = CompletableDeferred<Unit>()
                f.app.authBackend.gate = { r -> if (r.url.endsWith("/bootstrap")) signIn.await() }
                m.setActive(true)
                f.run(1)
                when (gone) {
                    "locked" -> {
                        f.env.appLock.onBackground()
                        f.app.monotonic += f.env.security.lockTimeoutMillis + 1
                        f.env.appLock.onForeground()
                    }
                    "another account" -> f.env.session.switchTo("spike-yan")
                    "inactive" -> m.setActive(false)
                    "left" -> m.close()
                }
                f.run(1)
                signIn.complete(Unit)
                f.run(1)
                assertTrue(f.app.relay.opened.isEmpty(), "$gone: ${f.app.relay.opened.size} opened")
                assertFalse(m.current.connected, gone)
                f.app.authBackend.gate = null
                if (gone == "locked") "1234".forEach { f.env.appLock.enterDigit(it.digitToInt()) }
                if (gone == "inactive") m.setActive(true)
                f.run(2)
                assertEquals(gone in setOf("locked", "inactive"), m.current.connected, "$gone: back on screen it connects")
            } finally {
                m.close()
                f.run(1)
            }
        }
    }

    @Test
    fun aReturnWhileTheSignInIsOutConnectsOnce() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        try {
            f.run(ChatService.CACHE_MILLIS + 1)
            val signIn = CompletableDeferred<Unit>()
            f.app.authBackend.gate = { r -> if (r.url.endsWith("/bootstrap")) signIn.await() }
            repeat(3) { m.setActive(true); f.run(1); m.setActive(false); f.run(1) }
            m.setActive(true)
            f.run(1)
            signIn.complete(Unit)
            f.run(1)
            assertTrue(m.current.connected)
            assertEquals(1, f.app.relay.opened.size)
        } finally {
            f.app.authBackend.gate = null
            m.close()
        }
    }

    /** Back in the app the sign-in fails once: the conversation goes live with the session it had. */
    @Test
    fun aSignInThatFailsOnReturnConnectsWithTheSessionFromBefore() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        try {
            f.run(ChatService.CACHE_MILLIS + 1)
            f.before = { r -> if (r.url.endsWith("/bootstrap")) throw IllegalStateException("connection lost") else null }
            m.setActive(true)
            f.run(1)
            assertTrue(m.current.connected)
            f.chat.incoming("ch-ecency", "said after the return")
            f.run(1)
            assertEquals("said after the return", texts(m).first())
        } finally {
            f.before = null
            m.close()
        }
    }

    /** Review of #3706: a load that ends while the socket waits to reconnect leaves the gap owed until it is back. */
    @Test
    fun aLoadEndingDuringTheReconnectWaitLeavesTheGapForTheReconnect() = runTest {
        val f = ChatFixture(this)
        f.chat.seedHistory("ch-ecency", read = 40)
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        try {
            m.setActive(true)
            f.run(1)
            val held = kotlinx.coroutines.CompletableDeferred<Unit>()
            f.app.authBackend.gate = { r -> if (r.url.contains("/posts") && r.url.contains("before=")) held.await() }
            m.loadMore()
            f.run(1)
            f.chat.dropSockets()
            f.run(1)
            assertFalse(m.current.connected)
            f.chat.incoming("ch-ecency", "sent during the drop")
            f.app.authBackend.gate = null
            held.complete(Unit)
            repeat(5) { f.run(10) }
            // still waiting to reconnect: nothing can bring this one but the read after the reconnect
            f.chat.incoming("ch-ecency", "sent before the reconnect")
            f.run(1)
            assertFalse(m.current.connected, "still waiting to reconnect")
            f.run(60_000)
            f.run(1)
            assertTrue(m.current.connected, "reconnected")
            assertTrue("sent during the drop" in texts(m), texts(m).take(3).toString())
            assertTrue("sent before the reconnect" in texts(m), texts(m).take(3).toString())
        } finally {
            m.setActive(false)
            f.run(1)
        }
    }

    /**
     * A page [ask] asks for that waits on the render threads: its answer is to be parsed, or ([parsed]) its messages are
     * to be read. Everything else goes on; [HoldingDispatcher.release] lets the page through.
     */
    private fun waitingPage(f: ChatFixture, render: HoldingDispatcher, parsed: Boolean, ask: () -> Unit) {
        val answer = f.holdNext { it.method == "GET" && it.url.endsWith("/posts") }
        ask()
        f.run(1)
        render.hold = true
        answer.complete(Unit)
        f.run(1)
        if (parsed) {
            render.releaseOne()
            f.run(1)
        }
        assertEquals(1, render.heldCount, "on the render threads")
        render.hold = false
    }

    /** A page shows once the render threads have read its messages; what comes live before that shows at once. */
    @Test
    fun aPageShowsOnceItsMessagesAreReadOnTheRenderThreads() = runTest {
        for (parsed in listOf(false, true)) {
            lateinit var render: HoldingDispatcher
            val f = ChatFixture(this, renderWrap = { HoldingDispatcher(it).also { h -> render = h } })
            f.start()
            f.chat.incoming("ch-ecency", "first version")
            f.run(1_000)
            lateinit var m: ChatThreadModel
            waitingPage(f, render, parsed) { m = thread(f, "ch-ecency", "O", "Ecency").also { it.setActive(true) } }
            try {
                assertTrue(m.current.isLoading && !m.current.loaded && m.current.items.isEmpty(), "${m.current.items}")
                assertEquals(0, m.spanParses)
                f.chat.incoming("ch-ecency", "live")
                f.chat.edit("ch-ecency", f.chat.idOf("ch-ecency", "first version")!!, "edited live")
                f.run(1)
                assertEquals(listOf("live"), texts(m), "parsed=$parsed")
                render.release()
                f.run(1)
                assertTrue(m.current.loaded && !m.current.isLoading)
                assertEquals(listOf("live", "edited live"), texts(m).take(2), "parsed=$parsed")
                assertTrue(texts(m).size > 5, texts(m).toString())
            } finally {
                m.close()
            }
        }
    }

    /** Pull to refresh, and the read after a gap: the messages stay until the new ones are read, and nothing done meanwhile is undone. */
    @Test
    fun whatHappensWhileNewMessagesAreReadIsKept() = runTest {
        for (gap in listOf(false, true)) for (parsed in listOf(false, true)) {
            val what = "gap=$gap parsed=$parsed"
            lateinit var render: HoldingDispatcher
            val f = ChatFixture(this, renderWrap = { HoldingDispatcher(it).also { h -> render = h } })
            f.start()
            for (text in listOf("first version", "to remove")) {
                f.chat.incoming("ch-ecency", text)
                f.run(1_000)
            }
            val m = thread(f, "ch-ecency", "O", "Ecency")
            try {
                m.setActive(true)
                f.run(1)
                m.setActive(false)
                f.run(1)
                f.chat.incoming("ch-ecency", "sent while away")
                f.run(1_000)
                val read = m.spanParses
                waitingPage(f, render, parsed) {
                    if (!gap) m.refresh()
                    m.setActive(true)
                }
                assertEquals(!gap, m.current.isRefreshing)
                assertEquals(listOf("to remove", "first version"), texts(m).take(2), what)
                f.chat.incoming("ch-ecency", "live")
                f.chat.edit("ch-ecency", f.chat.idOf("ch-ecency", "first version")!!, "edited live")
                m.remove(m.current.items.first { it.id == f.chat.idOf("ch-ecency", "to remove") } as ChatMessageItem)
                f.run(1)
                assertEquals(listOf("live", "edited live"), texts(m).take(2), what)
                render.release()
                f.run(1)
                assertFalse(m.current.isRefreshing)
                assertEquals(listOf("live", "sent while away", "edited live"), texts(m).take(3), what)
                assertFalse("to remove" in texts(m), what)
                // an edit told before the page is parsed: the page's older text is read too, then the newer one again
                assertEquals(read + if (parsed) 3 else 5, m.spanParses, "$what: each of the three once")
            } finally {
                m.close()
            }
        }
    }

    /**
     * The thread starts over from a page (a pull to refresh, more missed than it holds): what stood there stays until
     * the page can be shown, whatever is said meanwhile.
     */
    @Test
    fun theMessagesStayUntilTheOnesThatReplaceThemAreRead() = runTest {
        for (gap in listOf(false, true)) for (parsed in listOf(false, true)) {
            val what = "gap=$gap parsed=$parsed"
            lateinit var render: HoldingDispatcher
            val f = ChatFixture(this, renderWrap = { HoldingDispatcher(it).also { h -> render = h } })
            f.start()
            val m = thread(f, "ch-ecency", "O", "Ecency")
            try {
                m.setActive(true)
                f.run(1)
                val stood = texts(m)
                m.setActive(false)
                f.run(1)
                repeat(f.chat.pageSize + 1) { f.chat.incoming("ch-ecency", "sent while away $it"); f.run(1) }
                waitingPage(f, render, parsed) {
                    if (!gap) m.refresh()
                    m.setActive(true)
                }
                f.chat.incoming("ch-ecency", "live")
                f.run(1)
                assertEquals(listOf("live") + stood, texts(m), what)
                render.release()
                f.run(1)
                assertEquals(listOf("live", "sent while away ${f.chat.pageSize}"), texts(m).take(2), what)
                assertFalse(stood.first() in texts(m), what)
            } finally {
                m.close()
                f.run(1)
            }
        }
    }

    /** The account changes while a page is read: it shows nothing and asks for nothing more. */
    @Test
    fun aPageReadWhenTheAccountChangesShowsNothing() = runTest {
        for (gap in listOf(false, true)) for (parsed in listOf(false, true)) {
            val what = "gap=$gap parsed=$parsed"
            lateinit var render: HoldingDispatcher
            val f = ChatFixture(this, users = listOf(ChatFixture.USER, "spike-yan"), renderWrap = { HoldingDispatcher(it).also { h -> render = h } })
            f.start()
            lateinit var m: ChatThreadModel
            if (gap) {
                m = thread(f, "ch-ecency", "O", "Ecency")
                f.chat.incoming("ch-ecency", "sent while away")
                waitingPage(f, render, parsed) { m.setActive(true) }
            } else {
                waitingPage(f, render, parsed) { m = thread(f, "ch-ecency", "O", "Ecency") }
            }
            try {
                assertEquals(gap, m.current.loaded)
                f.env.session.switchTo("spike-yan")
                f.run(1)
                val asked = f.paths().size
                render.release()
                f.run(1)
                assertTrue(m.current.items.isEmpty() && !m.current.loaded, "$what ${texts(m)}")
                assertEquals(asked, f.paths().size, "$what ${f.paths().drop(asked)}")
            } finally {
                m.close()
            }
        }
    }

    /** Review of #3706: an edit the socket brings while a catch-up read is out stays when that read lands. */
    @Test
    fun anEditDuringACatchUpReadIsKept() = runTest {
        val f = ChatFixture(this)
        f.start()
        f.chat.incoming("ch-ecency", "first version")
        val m = thread(f, "ch-ecency", "O", "Ecency")
        try {
            m.setActive(true)
            f.run(1)
            assertTrue("first version" in texts(m))
            m.setActive(false)
            f.run(1)
            f.chat.incoming("ch-ecency", "sent while away")
            val held = f.holdNext { it.url.contains("/posts") }
            m.setActive(true)
            f.run(1)
            f.run(1)
            f.chat.edit("ch-ecency", f.chat.idOf("ch-ecency", "first version")!!, "edited live")
            f.run(1)
            assertTrue("edited live" in texts(m), texts(m).take(3).toString())
            held.complete(Unit)
            f.run(1)
            f.run(1)
            assertTrue("sent while away" in texts(m), texts(m).take(3).toString())
            assertTrue("edited live" in texts(m), "the read's older copy replaced the edit: ${texts(m).take(3)}")
            assertFalse("first version" in texts(m))
        } finally {
            m.setActive(false)
            f.run(1)
        }
    }

    /** Review of #3706: a reaction or pin during a catch-up read keeps the newer text that read brings (edited while away). */
    @Test
    fun aReactionDuringACatchUpReadKeepsTheTextItBrings() = runTest {
        val f = ChatFixture(this)
        f.start()
        f.chat.incoming("ch-ecency", "first version")
        val m = thread(f, "ch-ecency", "O", "Ecency")
        try {
            m.setActive(true)
            f.run(1)
            val id = f.chat.idOf("ch-ecency", "first version")!!
            m.setActive(false)
            f.run(1)
            // edited elsewhere while the socket is closed: only the catch-up read brings it
            f.chat.edit("ch-ecency", id, "edited while away")
            val held = f.holdNext { it.url.contains("/posts") }
            m.setActive(true)
            f.run(1)
            f.run(1)
            f.chat.react("ch-ecency", id, "heart", "spike-carol")
            m.setPinned(id, true)
            f.run(1)
            held.complete(Unit)
            f.run(1)
            f.run(1)
            assertTrue("edited while away" in texts(m), "the read's newer text was dropped: ${texts(m).take(3)}")
            val item = m.current.items.first { it.id == id } as ChatMessageItem
            assertEquals(listOf("heart"), item.reactions.map { it.emojiName }, "the live reaction stays")
            assertTrue(item.post.isPinned, "the pin made here stays")
        } finally {
            m.setActive(false)
            f.run(1)
        }
    }

    /** Review of #3706: a message removed here while a catch-up read is out does not come back with that read. */
    @Test
    fun aMessageRemovedDuringACatchUpReadStaysGone() = runTest {
        val f = ChatFixture(this)
        f.start()
        f.chat.incoming("ch-ecency", "to remove")
        val m = thread(f, "ch-ecency", "O", "Ecency")
        try {
            m.setActive(true)
            f.run(1)
            val id = f.chat.idOf("ch-ecency", "to remove")!!
            m.setActive(false)
            f.run(1)
            f.chat.incoming("ch-ecency", "sent while away")
            val held = f.holdNext { it.url.contains("/posts") }
            m.setActive(true)
            f.run(1)
            f.run(1)
            m.remove(m.current.items.first { it.id == id } as ChatMessageItem)
            f.run(1)
            assertFalse("to remove" in texts(m))
            held.complete(Unit)
            f.run(1)
            f.run(1)
            assertTrue("sent while away" in texts(m), texts(m).take(3).toString())
            assertFalse("to remove" in texts(m), "the read brought the removed message back")
        } finally {
            m.setActive(false)
            f.run(1)
        }
    }

    /** Review of #3706: more missed than a page holds restarts from the newest page and keeps what the socket brought meanwhile. */
    @Test
    fun aLongGapKeepsTheMessageTheSocketBroughtDuringTheRead() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        try {
            m.setActive(true)
            f.run(1)
            m.setActive(false)
            f.run(1)
            repeat(DemoChat.PAGE + 5) {
                f.run(1_000)
                f.chat.incoming("ch-ecency", "away $it")
            }
            f.run(1)
            val held = f.holdNext { it.url.contains("/posts") }
            m.setActive(true)
            f.run(1)
            f.run(1)
            f.run(1_000)
            f.chat.incoming("ch-ecency", "live during the read")
            f.run(1)
            assertTrue("live during the read" in texts(m), "the socket showed it")
            held.complete(Unit)
            f.run(1)
            f.run(1)
            val t = texts(m)
            assertTrue("live during the read" in t, "kept: ${t.take(3)}")
            assertTrue("away ${DemoChat.PAGE + 4}" in t, "the newest page: ${t.take(3)}")
            assertEquals(t.size, t.distinct().size, "no duplicates")
            assertTrue(m.current.hasMore, "the gap pages back")
        } finally {
            m.setActive(false)
            f.run(1)
        }
    }

    /** Review of #3706: a catch-up read that a pull to refresh overtook changes nothing. */
    @Test
    fun aCatchUpOvertakenByARefreshChangesNothing() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        try {
            m.setActive(true)
            f.run(1)
            m.setActive(false)
            f.run(1)
            f.chat.incoming("ch-ecency", "sent while away")
            val held = f.holdNext { it.url.contains("/posts") }
            m.setActive(true)
            f.run(1)
            f.run(1)
            // edited after the catch-up read was answered, then refreshed
            f.chat.edit("ch-ecency", f.chat.idOf("ch-ecency", "sent while away")!!, "edited while away")
            f.run(1)
            m.refresh()
            f.run(1)
            f.run(1)
            assertTrue("edited while away" in texts(m))
            held.complete(Unit)
            f.run(1)
            f.run(1)
            assertTrue("edited while away" in texts(m), "the older read is dropped: ${texts(m).take(3)}")
            assertFalse("sent while away" in texts(m))
        } finally {
            m.setActive(false)
            f.run(1)
        }
    }

    /** Review of #3706: a second gap while a catch-up read is on its way is read once that read ends. */
    @Test
    fun aSecondGapDuringACatchUpIsReadAfterIt() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        try {
            m.setActive(true)
            f.run(1)
            m.setActive(false)
            f.run(1)
            f.chat.incoming("ch-ecency", "first gap")
            val held = f.holdNext { it.url.contains("/posts") }
            m.setActive(true)
            f.run(1)
            f.run(1)
            m.setActive(false)
            f.run(1)
            f.run(1_000)
            f.chat.incoming("ch-ecency", "second gap")
            m.setActive(true)
            f.run(1)
            f.run(1)
            held.complete(Unit)
            f.run(1)
            f.run(1)
            f.run(1)
            val t = texts(m)
            assertTrue("first gap" in t && "second gap" in t, t.take(4).toString())
        } finally {
            m.setActive(false)
            f.run(1)
        }
    }

    /** Review of #3706: a pull to refresh that fails while a catch-up read is on its way leaves the gap owed, and it is read. */
    @Test
    fun aFailedRefreshDuringACatchUpLeavesTheGapOwed() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        try {
            m.setActive(true)
            f.run(1)
            m.setActive(false)
            f.run(1)
            f.chat.incoming("ch-ecency", "sent while away")
            var failing = false
            f.before = { r -> if (failing && r.url.contains("/posts")) HttpResult(503, "{}") else null }
            // the catch-up read is answered after the refresh failed; the answer is dropped as overtaken
            val held = f.holdNext { it.url.contains("/posts") }
            m.setActive(true)
            f.run(1)
            f.run(1)
            failing = true
            m.refresh()
            f.run(1)
            f.run(1)
            failing = false
            held.complete(Unit)
            f.run(1)
            f.run(1)
            f.run(1)
            assertTrue("sent while away" in texts(m), texts(m).take(3).toString())
        } finally {
            m.setActive(false)
            f.run(1)
        }
    }

    /** Review of #3701: a message sent behind the lock shows once the lock opens; nothing is read while it hides the thread. */
    @Test
    fun aMessageSentBehindTheLockShowsWhenItOpens() = runTest {
        val f = ChatFixture(this, pin = "1234")
        f.start()
        "1234".forEach { f.env.appLock.enterDigit(it.digitToInt()) }
        f.idle()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        fun texts() = m.current.items.filterIsInstance<ChatMessageItem>().map { it.spans.joinToString("") { s -> s.text } }
        try {
            m.setActive(true)
            f.run(1)
            f.env.appLock.onBackground()
            f.app.monotonic += f.env.security.lockTimeoutMillis + 1
            f.env.appLock.onForeground()
            f.run(1)
            assertTrue(f.env.appLock.current.hidesContent)
            f.chat.incoming("ch-ecency", "sent behind the lock")
            f.run(1)
            assertFalse("sent behind the lock" in texts(), "nothing is read behind the lock")
            "1234".forEach { f.env.appLock.enterDigit(it.digitToInt()) }
            f.run(1)
            f.run(1)
            assertTrue("sent behind the lock" in texts(), "read once the lock opened: ${texts()}")
        } finally {
            m.close()
        }
    }

    @Test
    fun theLockAndAnAccountChangeStopTheConversation() = runTest {
        val f = ChatFixture(this, users = listOf(ChatFixture.USER, "spike-yan"), pin = "1234")
        f.start()
        "1234".forEach { f.env.appLock.enterDigit(it.digitToInt()) }
        f.idle()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        try {
            m.setActive(true)
            f.run(1)
            assertTrue(m.current.connected)
            f.env.appLock.onBackground()
            f.app.monotonic += f.env.security.lockTimeoutMillis + 1
            f.env.appLock.onForeground()
            f.run(1)
            assertTrue(f.env.appLock.current.hidesContent)
            assertFalse(m.current.connected, "no websocket behind the lock")
            "1234".forEach { f.env.appLock.enterDigit(it.digitToInt()) }
            f.run(1)
            f.run(1)
            assertTrue(m.current.connected)
            f.env.session.switchTo("spike-yan")
            f.run(1)
            f.run(1)
            assertNull(m.current.account)
            assertTrue(m.current.items.isEmpty())
            assertFalse(m.current.connected)
        } finally {
            // a failed check must not leave the websocket's heartbeat running into runTest's idle wait
            m.close()
        }
    }

    @Test
    fun aConversationThatBecomesActiveBehindTheLockOpensNoWebsocket() = runTest {
        val f = ChatFixture(this, pin = "1234")
        f.start()
        "1234".forEach { f.env.appLock.enterDigit(it.digitToInt()) }
        f.idle()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        try {
            f.env.appLock.onBackground()
            f.app.monotonic += f.env.security.lockTimeoutMillis + 1
            f.env.appLock.onForeground()
            f.run(1)
            assertTrue(f.env.appLock.current.hidesContent)
            val opened = f.app.relay.opened.size
            m.setActive(true)
            f.run(1)
            f.run(1)
            assertEquals(opened, f.app.relay.opened.size, "no websocket while the lock hides content")
            assertFalse(m.current.connected)
            "1234".forEach { f.env.appLock.enterDigit(it.digitToInt()) }
            f.run(1)
            f.run(1)
            assertTrue(m.current.connected, "it connects once unlocked")
        } finally {
            m.close()
        }
    }

    /** Whatever was asked for the account before is answered after the switch: nothing of it shows, and nothing more is asked for it. */
    @Test
    fun noReadOfTheAccountBeforeShowsAfterTheSwitch() = runTest {
        val opening = listOf("/bootstrap", "/ch-ecency/posts", "/ch-ecency/members", "/users/ids", "/ch-ecency/pinned", "/mattermost/channels")
        val quoted = "/ch-ecency/posts/"
        for ((asks, what) in opening.map { "the opening" to it } + listOf("a refresh" to "/ch-ecency/posts", "a page before" to "before=", "a return" to "/ch-ecency/posts", "a return" to quoted)) {
            val f = ChatFixture(this, users = listOf(ChatFixture.USER, "spike-yan"))
            f.start()
            f.chat.pageSize = 16
            repeat(20) { f.chat.incoming("ch-ecency", "said $it"); f.run(1_000) }
            val held = CompletableDeferred<Unit>()
            val waiting = mutableListOf<String>()
            fun hold() { f.app.authBackend.gate = { r -> if (r.url.endsWith(what) || what in listOf("before=", quoted) && what in r.url) { waiting += r.url; held.await() } } }
            if (asks == "the opening") { f.env.chat.forget(null); hold() }
            val m = openedByLink(f, "ch-ecency")
            try {
                if (asks != "the opening") hold()
                if (asks == "a refresh") m.refresh()
                if (asks == "a page before") m.loadMore()
                if (asks == "a return") {
                    m.setActive(false)
                    f.run(1)
                    // two replies to messages older than the page: the messages they quote are asked for one after the other
                    if (what == quoted) for (old in listOf("said 0", "said 1")) {
                        f.env.chat.call(ChatFixture.USER) { f.env.chat.api.send(it.token, "ch-ecency", "to $old", f.chat.idOf("ch-ecency", old)!!, buildJsonObject { }, "") }
                    }
                    m.setActive(true)
                }
                f.run(1)
                assertTrue(waiting.isNotEmpty(), "$asks $what")
                f.env.session.switchTo("spike-yan")
                f.run(1)
                val left = m.current
                assertEquals(ChatThreadState(channelId = "ch-ecency", type = left.type, sentVersion = left.sentVersion), left, "$asks $what")
                val sent = f.chatRequests().size
                val out = waiting.toList()
                held.complete(Unit)
                f.run(60_000)
                assertEquals(left, m.current, "$asks $what")
                val later = f.chatRequests().drop(sent).map { it.url }.filter { "ch-ecency" in it || it.endsWith("/users/ids") }
                assertEquals(emptyList(), later - out.toSet(), "$asks $what: nothing but what was on its way")
            } finally {
                f.app.authBackend.gate = null
                m.close()
                f.run(1)
            }
        }
    }

    /** The notice counts down by itself: it ends with the account it was given to. */
    @Test
    fun theNoticeOfAPostingBanGoesWithTheAccount() = runTest {
        val f = ChatFixture(this, users = listOf(ChatFixture.USER, "spike-yan"))
        f.start()
        val m = openedByLink(f, "ch-ecency")
        try {
            f.before = { r -> if (r.method == "POST" && r.url.endsWith("/posts")) HttpResult(403, """{"error":"x","prop":"ecency_chat_banned_until","bannedUntil":${f.env.nowMillis() + 3_600_000}}""") else null }
            m.setText("hello")
            m.send()
            f.run(1)
            assertNotNull(m.current.banText)
            f.env.session.switchTo("spike-yan")
            f.run(1)
            assertNull(m.current.banText)
            f.run(ChatBan.TICK_MILLIS * 2)
            assertNull(m.current.banText)
        } finally {
            f.before = null
            m.close()
        }
    }

    @Test
    fun afterAnAccountSwitchNothingIsAskedWithTheOldAccountsSession() = runTest {
        val f = ChatFixture(this, users = listOf(ChatFixture.USER, "spike-yan"))
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        try {
            val first = m.current.items.filterIsInstance<ChatMessageItem>().first()
            m.setText("after the switch")
            val before = f.chatRequests().size
            f.env.session.switchTo("spike-yan")
            // the session already names the other account; the model has not heard of it yet
            m.send()
            m.loadMore()
            m.react(first, "heart")
            m.setActive(true)
            f.run(1)
            f.run(1)
            val after = f.chatRequests().drop(before).map { "${it.method} ${it.url.substringAfter("/api/mattermost/")}" }
            assertTrue(after.none { it.startsWith("POST channels/ch-ecency") || it.startsWith("GET channels/ch-ecency") || it.contains("reactions") }, "asked after the switch: $after")
            assertTrue(f.app.relay.opened.isEmpty(), "no websocket for the old account")
            assertNull(m.current.account)
        } finally {
            m.close()
        }
    }

    @Test
    fun directMessagesWarnUntilTheViewerWritesAndGroupsTrackRenames() = runTest {
        val f = ChatFixture(this)
        f.start()
        val dm = thread(f, "ch-dm-alice", "D", "spike-alice")
        assertTrue(dm.current.showDmWarning)
        assertEquals("spike-alice", dm.current.title)
        assertEquals(listOf(ChatMessageAction.REPLY, ChatMessageAction.COPY, ChatMessageAction.SHARE, ChatMessageAction.TRANSLATE, ChatMessageAction.PIN), dm.actions(dm.current.items.first() as ChatMessageItem))
        dm.dismissDmWarning()
        assertFalse(dm.current.showDmWarning)
        assertFalse(thread(f, "ch-dm-alice", "D").current.showDmWarning, "closed for the run")

        val group = thread(f, "ch-group", "G")
        assertEquals("Book club", group.current.title)
        assertTrue(group.current.groupOwner)
        val notice = group.current.items.filterIsInstance<ChatNoticeItem>().single()
        assertEquals("spike-bob renamed the group to \"Book club\"", notice.text)
        val rename = f.env.chat.renameModel("ch-group", "Book club")
        rename.setValue("")
        rename.save()
        f.idle()
        assertEquals("spike-alice, spike-bob, spike-carol", group.current.title)
        val rows = group.members()
        assertEquals(4, rows.size)
        assertEquals("spike-alice", rows.first().username, "online first")
        assertEquals("4 members • 1 online", group.membersSubtitle(rows))
    }

    /** #3710: the server decides moderation; a community channel names its community only in `name`. */
    @Test
    fun aModeratorOfTheChannelsCommunityMayPinAndRemoveOthersMessages() = runTest {
        val f = ChatFixture(this, moderates = setOf("hive-125125"))
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        assertTrue(m.current.canModerate)
        val other = m.current.items.filterIsInstance<ChatMessageItem>().first { !it.own && it.post.message.startsWith("Has anyone") }
        assertTrue(ChatMessageAction.PIN in m.actions(other) && ChatMessageAction.REMOVE in m.actions(other), "${m.actions(other)}")
    }

    /** #3710: the server's `canModerate: false` wins over a team row the client could read. */
    @Test
    fun withoutTheServersSayAMessageOfSomeoneElseOffersNeitherPinNorRemove() = runTest {
        val f = ChatFixture(this, team = listOf(ChatFixture.USER to "mod"))
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        assertFalse(m.current.canModerate)
        val other = m.current.items.filterIsInstance<ChatMessageItem>().first { !it.own && it.post.message.startsWith("Has anyone") }
        assertFalse(ChatMessageAction.PIN in m.actions(other) || ChatMessageAction.REMOVE in m.actions(other), "${m.actions(other)}")
    }

    /** #3710: the flags are booleans or nothing; anything else is not the server's word. */
    @Test
    fun aPostsPageReadsTheRightsOnlyFromBooleans() {
        fun page(json: String) = ChatPostsPage.parse(kotlinx.serialization.json.Json.parseToJsonElement(json), null)
        assertEquals(true to false, page("""{"posts":{},"order":[],"canModerate":true,"canMentionEveryone":false}""").let { it.canModerate to it.canMentionEveryone })
        assertEquals(null to null, page("""{"posts":{},"order":[]}""").let { it.canModerate to it.canMentionEveryone })
        assertEquals(null to null, page("""{"posts":{},"order":[],"canModerate":"true","canMentionEveryone":1}""").let { it.canModerate to it.canMentionEveryone })
    }

    /** #3710: an answer without `canMentionEveryone` follows `canModerate` (web); one without either keeps both. */
    @Test
    fun rightsAFlagLeftOutKeepsOrFollowsCanModerate() = runTest {
        val f = ChatFixture(this, moderates = setOf("hive-125125"))
        f.start()
        var drop = setOf("canMentionEveryone")
        f.before = { r ->
            if (r.method == "GET" && Regex("/channels/ch-ecency/posts(\\?|$)").containsMatchIn(r.url)) {
                val answer = f.chat.http(r)!!
                val o = kotlinx.serialization.json.Json.parseToJsonElement(answer.body).jsonObject
                answer.copy(body = kotlinx.serialization.json.JsonObject(o.filterKeys { it !in drop }).toString())
            } else null
        }
        val m = thread(f, "ch-ecency", "O", "Ecency")
        assertTrue(m.current.canModerate)
        assertTrue(m.current.canMentionEveryone, "follows canModerate")
        drop = setOf("canModerate", "canMentionEveryone")
        f.chat.moderates.clear()
        m.refresh()
        f.idle()
        assertTrue(m.current.canModerate && m.current.canMentionEveryone, "an answer without the flags keeps them")
    }

    /** Review of #3714: a moderator given or taken while the thread was away shows on the read that catches it up. */
    @Test
    fun rightsGivenOrTakenWhileAwayShowOnTheCatchUp() = runTest {
        val f = ChatFixture(this, moderates = setOf("hive-125125"))
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        try {
            m.setActive(true)
            f.run(1)
            assertTrue(m.current.canModerate && m.current.canMentionEveryone)
            for (moderator in listOf(false, true)) {
                f.chat.dropSockets()
                f.run(1)
                if (moderator) f.chat.moderates += "hive-125125" else f.chat.moderates.clear()
                f.chat.incoming("ch-ecency", "sent while away, moderator $moderator")
                f.run(60_000)
                f.run(1)
                assertTrue("sent while away, moderator $moderator" in texts(m), "caught up")
                assertEquals(moderator, m.current.canModerate, "canModerate after the catch-up")
                assertEquals(moderator, m.current.canMentionEveryone, "canMentionEveryone after the catch-up")
            }
        } finally {
            m.setActive(false)
            f.run(1)
        }
    }

    /** Review of #3714: a catch-up read that lands after a newer page has the older rights: they do not come back. */
    @Test
    fun anOlderCatchUpDoesNotRestoreRightsANewerPageTookAway() = runTest {
        val f = ChatFixture(this, moderates = setOf("hive-125125"))
        f.chat.seedHistory("ch-ecency", read = 40)
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        try {
            m.setActive(true)
            f.run(1)
            assertTrue(m.current.canModerate && m.current.hasMore)
            m.setActive(false)
            f.run(1)
            f.chat.incoming("ch-ecency", "sent while away")
            val held = f.holdNext { it.url.contains("/posts") }
            m.setActive(true)
            f.run(1)
            f.run(1)
            // taken away while the catch-up read is out; an older page read now says so
            f.chat.moderates.clear()
            m.loadMore()
            f.run(1)
            f.run(1)
            assertFalse(m.current.canModerate, "the newer page")
            held.complete(Unit)
            f.run(1)
            f.run(1)
            assertTrue("sent while away" in texts(m), "the catch-up's messages still land")
            assertFalse(m.current.canModerate, "the older catch-up read gave the rights back")
            assertFalse(m.current.canMentionEveryone)
        } finally {
            m.setActive(false)
            f.run(1)
        }
    }

    /** Review of #3714: a restored thread learns it is an open channel after its rights; a query typed is offered then. */
    @Test
    fun aRestoredThreadOffersTheMentionsOnceItsTypeIsKnown() = runTest {
        val f = ChatFixture(this, moderates = setOf("hive-125125"))
        f.start()
        val list = f.holdNext { it.method == "GET" && it.url.substringBefore('?').endsWith("/api/mattermost/channels") }
        val m = f.env.chat.threadModel("ch-ecency", "")
        m.setText("hi @a")
        m.start()
        f.idle()
        assertTrue(m.current.canMentionEveryone, "the rights came first")
        assertEquals("", m.current.type)
        list.complete(Unit)
        f.idle()
        assertEquals("O", m.current.type)
        assertEquals(listOf("all"), m.current.wideMentions.map { it.name })
    }

    /** Review of #3714: a sent draft takes its channel-wide offer or notice with it. */
    @Test
    fun sendingClearsTheChannelWideOfferAndNotice() = runTest {
        val f = ChatFixture(this, moderates = setOf("hive-125125"))
        f.start()
        val mod = thread(f, "ch-ecency", "O", "Ecency")
        mod.setText("hi @a")
        assertTrue(mod.current.wideMentions.isNotEmpty())
        mod.send()
        f.idle()
        assertEquals("", mod.current.text)
        assertTrue(mod.current.wideMentions.isEmpty(), "no offer left over an empty composer")
        val member = thread(f, "ch-photo", "O", "Photography")
        member.setText("hi @a")
        assertTrue(member.current.wideMentionsLimited)
        member.send()
        f.idle()
        assertEquals("", member.current.text)
        assertFalse(member.current.wideMentionsLimited, "no notice left over an empty composer")
    }

    /** #3710: text typed before the first page brings the rights is offered the mentions once it does. */
    @Test
    fun aQueryTypedBeforeTheRightsArriveIsOfferedTheMentionsThen() = runTest {
        val f = ChatFixture(this, moderates = setOf("hive-125125"))
        f.start()
        f.env.chat.hint("ch-ecency", ChatHint(null, "Ecency", emptyMap()), ChatFixture.USER)
        val m = f.env.chat.threadModel("ch-ecency", "O")
        m.setText("hi @a")
        assertFalse(m.current.wideMentionsLimited, "no rights yet: no notice")
        m.start()
        f.idle()
        assertEquals(listOf("all"), m.current.wideMentions.map { it.name })
        assertFalse(m.current.wideMentionsLimited)
    }

    /** #3710 (web parity): channel-wide mentions are offered to who may use them, and explained to the others. */
    @Test
    fun channelWideMentionsAreOfferedToModeratorsAndExplainedToOthers() = runTest {
        val f = ChatFixture(this, moderates = setOf("hive-125125"))
        f.start()
        val mod = thread(f, "ch-ecency", "O", "Ecency")
        assertTrue(mod.current.canMentionEveryone)
        mod.setText("hi @a")
        assertEquals(listOf("all"), mod.current.wideMentions.map { it.name })
        assertEquals("@all", mod.current.wideMentions.single().label)
        assertFalse(mod.current.wideMentionsLimited)
        mod.selectWideMention(mod.current.wideMentions.single())
        assertEquals("hi @all ", mod.current.text)
        assertTrue(mod.current.wideMentions.isEmpty())
        mod.setText("@")
        assertTrue(mod.current.wideMentions.isEmpty(), "web: not on a bare @")
        mod.setText("@e")
        assertEquals(listOf("everyone"), mod.current.wideMentions.map { it.name })

        val other = thread(f, "ch-photo", "O", "Photography")
        assertFalse(other.current.canMentionEveryone)
        other.setText("hi @a")
        assertTrue(other.current.wideMentions.isEmpty())
        assertTrue(other.current.wideMentionsLimited)
        other.setText("hi @spike")
        assertFalse(other.current.wideMentionsLimited)
        other.setText("no mention")
        assertFalse(other.current.wideMentionsLimited)

        // web: open channels only; a direct message reaches one person, a group has no moderators
        val dm = thread(f, "ch-dm-alice", "D", "spike-alice")
        assertTrue(dm.current.canMentionEveryone)
        dm.setText("@h")
        assertTrue(dm.current.wideMentions.isEmpty() && !dm.current.wideMentionsLimited)
        val group = thread(f, "ch-group", "G")
        group.setText("@a")
        assertTrue(group.current.wideMentions.isEmpty() && !group.current.wideMentionsLimited)
    }

    @Test
    fun mentionsLinkCardsAndImagesInTheComposer() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        m.setText("hi @spike-a")
        assertEquals(listOf("spike-alice"), m.current.mentions.map { it.name })
        m.selectMention(m.current.mentions.single())
        assertEquals("hi @spike-alice ", m.current.text)
        m.setText("see https://ecency.com/@spike-alice/fake-post-1")
        f.idle()
        assertEquals("Fixture post", m.current.preview?.title)
        assertEquals("Made-up summary", m.current.preview?.summary)
        m.send()
        f.idle()
        val props = f.body(f.chatRequests().last { it.method == "POST" && it.url.endsWith("/posts") })["props"]!!.jsonObject
        assertEquals("https://ecency.com/@spike-alice/fake-post-1", props["link_url"]!!.jsonPrimitive.content)
        assertNull(m.current.preview)
        // another site is never asked while typing
        m.setText("see https://example.org/page")
        f.idle()
        assertNull(m.current.preview)

        f.env.imageTransport = ImageUploadTransport { _, _, _, _ -> HttpResult(200, """{"url":"https://images.ecency.com/DQmFake/pic.png"}""") }
        m.setText("look")
        m.attach(PickedImage(byteArrayOf(1, 2, 3), "pic.png", "image/png"))
        f.idle()
        assertEquals("look https://images.ecency.com/DQmFake/pic.png", m.current.text)
        assertFalse(m.current.uploading)
        f.env.imageTransport = ImageUploadTransport { _, _, _, _ -> HttpResult(413, "") }
        m.attach(PickedImage(byteArrayOf(1), "big.png", "image/png"))
        f.idle()
        assertEquals("File size too big, please resize or upload smaller image", m.current.alert)
    }

    @Test
    fun whoReactedListsTheViewerFirstAndLooksUpStrangers() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = thread(f, "ch-ecency", "O", "Ecency")
        val reply = m.current.items.filterIsInstance<ChatMessageItem>().first { it.reactions.isNotEmpty() }
        m.react(reply, "+1")
        f.idle()
        val item = m.current.items.first { it.id == reply.id } as ChatMessageItem
        val r = m.reactorsModel(item, "+1").also { it.start(); f.idle() }
        assertEquals(listOf("+1", "heart"), r.current.tabs.map { it.emojiName })
        assertEquals(listOf("You", "@spike-alice", "@spike-bob"), r.current.rows.map { it.label })
        r.select("heart")
        assertEquals(listOf("@spike-dave"), r.current.rows.map { it.label })
        assertEquals("spike-dave", r.current.rows.single().account)
    }
}
