package com.ecency.core.app

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import com.ecency.core.api.EcencyApi
import com.ecency.core.api.FakeTransport
import com.ecency.core.api.NODES
import com.ecency.core.api.Sent
import com.ecency.core.api.model.Post
import com.ecency.core.api.rpc.HttpResult
import com.ecency.core.hive.GoldenVectors
import com.ecency.core.render.blocks.Block
import com.ecency.core.secure.AuthType
import com.ecency.core.secure.InMemorySecureStore
import com.ecency.core.secure.KeyVault
import com.ecency.core.secure.KeyVaultAsync
import com.ecency.core.secure.VaultAccount
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlin.coroutines.CoroutineContext

/** Dispatches through [delegate] and records whether a block is running on it right now. */
class TrackingDispatcher(private val delegate: CoroutineDispatcher) : CoroutineDispatcher() {
    var active = false
        private set
    var dispatches = 0
        private set

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        dispatches++
        delegate.dispatch(context, Runnable {
            active = true
            try {
                block.run()
            } finally {
                active = false
            }
        })
    }
}

/** Wraps a renderer and records, per call, whether it ran on the render dispatcher. */
class RecordingRenderer(private val inner: PostBodyRenderer, private val render: TrackingDispatcher) : PostBodyRenderer {
    val blockCalls = mutableListOf<String>()
    val offRenderCalls = mutableListOf<String>()

    override fun blocks(post: Post): List<Block> {
        blockCalls += post.permlink
        if (!render.active) offRenderCalls += "blocks ${post.permlink}"
        return inner.blocks(post)
    }

    override fun summary(post: Post): String {
        if (!render.active) offRenderCalls += "summary ${post.permlink}"
        return inner.summary(post)
    }

    override fun cardImage(post: Post): String? {
        if (!render.active) offRenderCalls += "cardImage ${post.permlink}"
        return inner.cardImage(post)
    }

    override fun cardImages(post: Post, first: String?): List<String> {
        if (!render.active) offRenderCalls += "cardImages ${post.permlink}"
        return inner.cardImages(post, first)
    }

    override fun waveBlocks(post: Post): List<Block> {
        blockCalls += post.permlink
        if (!render.active) offRenderCalls += "waveBlocks ${post.permlink}"
        return inner.waveBlocks(post)
    }
}

/**
 * An [AppEnvironment] over a fake transport, an in-memory vault, test dispatchers (main and
 * render are distinct dispatchers on the test scheduler) and a fixed clock.
 */
class TestApp(
    scope: TestScope,
    debugKeyImport: Boolean = true,
    legacy: LegacyMigrationSource? = null,
    /** Runs the vault and other blocking calls on their own test dispatcher (the platforms do: IO is not main). */
    separateIo: Boolean = false,
    /** Wraps the IO dispatcher (e.g. [HoldingDispatcher], to hold vault reads back). */
    ioWrap: ((kotlinx.coroutines.CoroutineDispatcher) -> kotlinx.coroutines.CoroutineDispatcher)? = null,
    /** Wraps the render dispatcher (e.g. [HoldingDispatcher], to hold what is read there back). */
    renderWrap: (CoroutineDispatcher) -> CoroutineDispatcher = { it },
    /** The secure store; an earlier [TestApp]'s stands for the same device after a relaunch. */
    val store: InMemorySecureStore = InMemorySecureStore(),
    /** The body renderer the environment wraps ([RecordingRenderer]); the interim one unless a test needs the real port. */
    bodyRenderer: PostBodyRenderer = InterimPostBodyRenderer(PROXY),
    val handler: suspend FakeTransport.(Sent) -> HttpResult,
) {
    /**
     * The fake chain's transactions by id, for HiveAuth confirmations (`condenser_api.get_transaction`); [HAS_TX]
     * holds whatever the relay double was last asked to sign unless set here.
     */
    val chainTxs = mutableMapOf<String, kotlinx.serialization.json.JsonArray>()

    /** find_transaction answers by id (null: the test's own handler answers); "error" answers an RPC error. */
    var txStatus: (String) -> String? = { null }

    /** The transactions a node took (accepted, or had already): the chain has them in a block, unless a test says otherwise. */
    private val taken = mutableSetOf<String>()

    /** Whether [request] (find_transaction) asks about a transaction a node took. */
    fun inBlock(request: Sent): Boolean = txIdOf(request).let { it in taken || it == HAS_TX }

    val transport = FakeTransport { request ->
        val answer = chainTransaction(request) ?: handler(request)
        when {
            request.method == "condenser_api.broadcast_transaction" -> answer.also { if ("\"result\"" in it.body || "Duplicate transaction" in it.body) taken += signedTxId(request) }
            request.method == "transaction_status_api.find_transaction" && answer.status != 200 && inBlock(request) ->
                FakeTransport.result(request, """{"status":"within_reversible_block"}""")
            else -> answer
        }
    }
    val main = StandardTestDispatcher(scope.testScheduler, "main")
    val render = TrackingDispatcher(StandardTestDispatcher(scope.testScheduler, "render"))
    val io = (if (separateIo) StandardTestDispatcher(scope.testScheduler, "io") else main).let { ioWrap?.invoke(it) ?: it }
    val renderer = RecordingRenderer(bodyRenderer, render)
    val authBackend = FakeAuthBackend()
    val relay = FakeHasRelay()
    var now = NOW

    /** The environment's clock; [now] unless a test makes it follow the virtual time. */
    var clock: () -> Long = { now }

    /** The lock's monotonic clock, moved by tests. */
    var monotonic = 0L

    /** When set, the monotonic clock follows it instead of [monotonic] (tests on virtual time). */
    var monotonicClock: (() -> Long)? = null
    val env = AppEnvironment(
        api = EcencyApi(NODES, transport),
        vault = KeyVaultAsync(KeyVault(store), io),
        renderer = renderer,
        dispatchers = AppDispatchers(main, renderWrap(render), io),
        proxyBase = PROXY,
        debugKeyImport = debugKeyImport,
        nowMillis = { clock() },
        security = SecurityConfig(pinIterations = 16, monotonicMillis = { monotonicClock?.invoke() ?: monotonic }),
        legacy = legacy,
        auth = AuthServices(authBackend.http, relay),
    )

    init {
        // the relay double reads a sign request as the wallet would, with the account's HiveAuth key
        relay.keyOf = { KeyVault(store).account(it)?.hiveAuthKey }
        // the welcome screen is behind the tests' user unless a test says otherwise
        env.setWelcomeDone(true)
        // the signer's clock moves on in real time from [NOW], where [chain] has its head: a clock far from it counts as wrong
        val made = kotlin.time.TimeSource.Monotonic.markNow()
        env.api.broadcaster.nowMillis = { NOW + made.elapsedNow().inWholeMilliseconds }
    }

    /** Stores a posting-key account and makes it current (bypassing import validation). */
    fun signIn(username: String = USER) {
        val vault = KeyVault(store)
        vault.save(VaultAccount(username, AuthType.POSTING_KEY, postingKey = GoldenVectors.WIF))
        vault.setCurrentUsername(username)
    }

    fun broadcasts() = transport.sent.filter { it.method == "condenser_api.broadcast_transaction" }

    private val scheduler = scope.testScheduler

    /** The app's and the signer's clocks go on with the test's time, so an undecided send ends there and not in real time. */
    fun clocksOnTestTime() {
        val start = scheduler.currentTime
        clock = { NOW + scheduler.currentTime - start }
        env.api.broadcaster.nowMillis = { clock() }
    }

    /** The screen's and the user's part of a question: it is in view, and they look at it for the moment its yes needs. */
    fun lookAt(id: Long) {
        env.questions.shown(id)
        scheduler.advanceTimeBy(Questions.WAIT_MILLIS)
        scheduler.runCurrent()
    }

    /** The user reads the open link question and approves it. */
    fun approveLink() = with(env.authLinks) { lookAt(current.promptId); confirm(current.promptId) }

    /** The user reads the request waiting in [browser] and confirms it. */
    fun approve(browser: DappBrowserModel) = browser.current.prompt!!.id.let { lookAt(it); browser.confirm(it) }

    private fun txIdOf(request: Sent): String =
        Regex("[0-9a-f]{40}").find(request.params.toString())?.value.orEmpty()

    private fun chainTransaction(request: Sent): HttpResult? = when (request.method) {
        "transaction_status_api.find_transaction" -> when (val status = txStatus(txIdOf(request))) {
            null -> null
            "error" -> FakeTransport.error(request, -32601, "Could not find method find_transaction")
            else -> FakeTransport.result(request, """{"status":"$status"}""")
        }
        "condenser_api.get_transaction" -> {
            val id = txIdOf(request)
            val ops = chainTxs[id] ?: relay.signedOps.lastOrNull()?.takeIf { id == HAS_TX }
            if (ops == null) FakeTransport.error(request, -32000, "Unknown Transaction $id")
            else FakeTransport.result(request, """{"ref_block_num":1,"ref_block_prefix":2,"expiration":"2026-10-06T12:01:00","operations":$ops,"extensions":[],"signatures":[],"transaction_id":"$id","block_num":100,"transaction_num":0}""")
        }
        else -> null
    }

    companion object {
        const val PROXY = "https://i.ecency.com"
        const val USER = "spike-voter"

        /** The transaction id the fake HiveAuth relay's sign_ack names; the fake chain has it in a block. */
        const val HAS_TX = "0a1b2c3d4e5f60718293a4b5c6d7e8f901234567"

        /** 2026-10-06T12:00:00Z */
        const val NOW = 1_791_288_000_000L

        // Chain state for signing (values from BroadcastTest; nothing reaches a real node).
        private const val HEAD = 0x0601303CL
        private val REF_ID = "06013039" + "d368b7c8" + "00".repeat(12)
        private val HEAD_ID = "0601303c" + "11".repeat(16)

        /** The id of the transaction a `broadcast_transaction` request carries. */
        fun signedTxId(request: Sent): String {
            val tx = request.params.jsonArray.single().jsonObject
            fun text(key: String) = tx.getValue(key).jsonPrimitive.content
            val operations = tx.getValue("operations").jsonArray.map { com.ecency.core.api.broadcast.OperationJson.decodeOwn(it.jsonArray) }
            return com.ecency.core.hive.Transaction(text("ref_block_num").toInt(), text("ref_block_prefix").toLong(), text("expiration"), operations).id()
        }

        /** The `[author, permlink]` a `database_api.find_comments` call asks for (the app asks for one post). */
        fun commentAsked(request: Sent): Pair<String, String> {
            val pair = request.params.jsonObject.getValue("comments").jsonArray.single().jsonArray
            return pair[0].jsonPrimitive.content to pair[1].jsonPrimitive.content
        }

        /** `database_api.find_comments`'s answer: the post (JSON object text) when [post] is given, else an empty list (no such post). */
        fun comments(request: Sent, post: String?): HttpResult = FakeTransport.result(request, """{"comments":[${post.orEmpty()}]}""")

        /** Answers the chain-state calls a broadcast needs; null for anything else. */
        fun chain(request: Sent): HttpResult? = when (request.method) {
            "condenser_api.get_dynamic_global_properties" -> FakeTransport.result(
                request, """{"head_block_number":$HEAD,"head_block_id":"$HEAD_ID","vote_power_reserve_rate":10,"time":"2026-10-06T11:59:00"}""",
            )
            "condenser_api.get_block_header" -> FakeTransport.result(request, """{"previous":"$REF_ID"}""")
            "database_api.find_comments" -> comments(request, null)
            // the moderation lists (#3799): nobody on them unless a test says so
            "bridge.get_follow_list" -> FakeTransport.result(request, "[]")
            "transaction_status_api.find_transaction" ->
                if (request.params.toString().contains(HAS_TX)) FakeTransport.result(request, """{"status":"within_reversible_block"}""") else null
            else -> null
        }
    }
}

/** The user declines the question that is open. */
fun AuthLinkModel.decline() = decline(current.promptId)

/** The user cancels the request that is waiting. */
fun DappBrowserModel.reject() = reject(current.prompt!!.id)

/** A dispatcher that runs through [delegate], or keeps the work back while [hold] is on, until [release]. */
class HoldingDispatcher(private val delegate: kotlinx.coroutines.CoroutineDispatcher) : kotlinx.coroutines.CoroutineDispatcher() {
    var hold = false
    private val held = ArrayDeque<Pair<kotlin.coroutines.CoroutineContext, Runnable>>()

    val heldCount: Int get() = held.size

    override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
        if (hold) held.addLast(context to block) else delegate.dispatch(context, block)
    }

    /** Lets the oldest held piece of work run. */
    fun releaseOne() {
        val (c, b) = held.removeFirst()
        delegate.dispatch(c, b)
    }

    /** Holds nothing any more, what waits runs. */
    fun release() {
        hold = false
        while (held.isNotEmpty()) releaseOne()
    }
}
