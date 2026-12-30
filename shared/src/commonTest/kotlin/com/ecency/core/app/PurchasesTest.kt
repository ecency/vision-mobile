package com.ecency.core.app

import kotlinx.coroutines.async
import com.ecency.core.api.rpc.HttpResult
import com.ecency.core.auth.AuthHttpRequest
import com.ecency.core.secure.AuthType
import com.ecency.core.secure.KeyVault
import com.ecency.core.secure.VaultAccount
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A store double: products, held purchases, the sheet and finish, all recorded. */
class FakeStore(override val platform: String = PurchaseService.PLAY) : StorePlatform {
    var storeListener: StoreListener? = null
    var connectError: StoreError? = null
    var productsError: StoreError? = null
    var sheetError: StoreError? = null
    var finishError: StoreError? = null
    var catalog = listOf(
        StoreProduct("099points", "100 Points (Ecency)", "", "0.99", "USD", "$0.99"),
        StoreProduct("999points", "1000 Points (Ecency)", "", "9.99", "USD", "$9.99"),
        StoreProduct("4999points", "5500 Points (Ecency)", "", "49.99", "USD", "$49.99"),
        StoreProduct("9999points", "12000 Points (Ecency)", "", "99.99", "USD", "$99.99"),
        StoreProduct("199points", "200 Points (Ecency)", "", "1.99", "USD", "$1.99"),
        // Play's placeholder for an id it does not sell: no price
        StoreProduct("499points", "", "", "", "", ""),
        StoreProduct(PurchaseSkus.BOOST, "Account boost", "", "9.99", "USD", "$9.99"),
        StoreProduct(PurchaseSkus.SPINS, "5 spins", "", "4.99", "USD", "$4.99"),
        StoreProduct(PurchaseSkus.ACCOUNT, "Premium account", "", "9.99", "USD", "$9.99"),
        StoreProduct(PurchaseSkus.PRO, "Ecency Pro", "", "19.99", "USD", "$19.99"),
    )
    val held = mutableListOf<StorePurchase>()
    val sheets = mutableListOf<String>()
    val finished = mutableListOf<String>()
    var connects = 0

    /** Play dropped its service: every call answers SERVICE_DISCONNECTED until the next connect. */
    var dropped = false
    private val disconnected get() = StoreError(StoreError.SERVICE_ERROR, "Service disconnected", null, StoreError.PLAY_SERVICE_DISCONNECTED)

    /** What the sheet does when it opens: by default the purchase completes at once. */
    var onSheet: (String) -> Unit = { id -> deliver(paid(id).copy(accountToken = tokens.lastOrNull().orEmpty())) }
    private var n = 0

    /** The store's purchase date of the next purchases (0: unknown). */
    var purchasedAt = 0L

    fun paid(id: String, state: StorePurchaseState = StorePurchaseState.PURCHASED, acknowledged: Boolean = false) =
        StorePurchase(id, "token-$id-${++n}", state, acknowledged, "ref-$n", purchasedAt)

    fun deliver(p: StorePurchase) {
        held.removeAll { it.token == p.token }
        held += p
        storeListener?.onPurchases(listOf(p))
    }

    /** Reconnects that leave the service dropped again (it drops right after connecting). */
    var dropsAgain = 0

    override fun connect(done: (StoreError?) -> Unit) {
        connects++
        if (connectError == null && dropsAgain-- <= 0) dropped = false
        done(connectError)
    }

    override fun products(ids: List<String>, done: (List<StoreProduct>?, StoreError?) -> Unit) = when {
        dropped -> done(null, disconnected)
        productsError != null -> done(null, productsError)
        else -> done(catalog.filter { it.productId in ids }, null)
    }

    override fun purchases(done: (List<StorePurchase>?, StoreError?) -> Unit) = if (dropped) done(null, disconnected) else done(held.toList(), null)

    /** The account token of each sheet, in order. */
    val tokens = mutableListOf<String>()

    override fun purchase(productId: String, accountToken: String, done: (StoreError?) -> Unit) {
        if (dropped) return done(disconnected)
        sheets += productId
        tokens += accountToken
        val e = sheetError
        if (e != null) return done(e)
        done(null)
        onSheet(productId)
    }

    override fun finish(purchase: StorePurchase, done: (StoreError?) -> Unit) {
        val e = finishError
        if (e == null) {
            finished += purchase.token
            held.removeAll { it.token == purchase.token }
        }
        done(e)
    }

    override fun setListener(listener: StoreListener?) {
        storeListener = listener
    }
}

class RecordingReporter : CrashReporter {
    val reports = mutableListOf<CrashReport>()
    val crumbs = mutableListOf<Pair<String, Map<String, String>>>()
    override fun capture(report: CrashReport) {
        reports += report
    }
    override fun breadcrumb(category: String, message: String, data: Map<String, String>) {
        crumbs += message to data
    }

    /** The store's own reports (IapErrors), without the handled and quiet failures of the rig's unanswered side reads. */
    fun iap() = reports.filter { "handled" !in it.tags }
}

/** In-app purchases (RN inAppPurchaseContainer, providers/iap, ecency.ts purchaseOrder) and the money rules. */
class PurchasesTest {
    private val alice = "spike-alice"
    private val bob = "spike-bob"

    private class Rig(val app: TestApp, val store: FakeStore, val reporter: RecordingReporter) {
        val orders: List<AuthHttpRequest> get() = app.authBackend.sent.filter { it.url.endsWith("/private-api/purchase-order") }
        val env get() = app.env
    }

    /** Ecency's answers to purchase-order, in order; the last repeats. */
    private var answers = mutableListOf(HttpResult(201, "{}"))

    /** Names the chain holds for `lookup_accounts` (the paid account's last check); a test adds one taken meanwhile. */
    private val chainNames = mutableSetOf(alice, bob)
    private var lookupDown = false

    /** When set, the node's whole `result` for `lookup_accounts` (a malformed answer). */
    private var lookupResult: String? = null

    /** Runs as the chain is asked `lookup_accounts` (something that happens meanwhile). */
    private var onLookup: (() -> Unit)? = null

    private fun lookupAccounts(req: com.ecency.core.api.Sent): HttpResult? {
        if (req.method != "condenser_api.lookup_accounts") return null
        onLookup?.invoke()
        if (lookupDown) return HttpResult(500, "")
        lookupResult?.let { return com.ecency.core.api.FakeTransport.result(req, it) }
        val prefix = Regex("\"params\":\\[\"([^\"]*)\"").find(req.body)!!.groupValues[1]
        return com.ecency.core.api.FakeTransport.result(req, chainNames.filter { it >= prefix }.sorted().joinToString(",", "[", "]") { "\"$it\"" })
    }

    private fun TestScope.rig(platform: String = PurchaseService.PLAY, signedIn: String? = alice, prefs: Prefs = InMemoryPrefs(), start: Boolean = true): Rig {
        val app = appWithAccounts(this, before = ::lookupAccounts)
        val vault = KeyVault(app.store)
        listOf(bob, alice).forEach { vault.save(VaultAccount(it, AuthType.POSTING_KEY, postingKey = AppTestKeys.wif(it, com.ecency.core.hive.KeyRole.POSTING), accessToken = "access-$it")) }
        if (signedIn != null) vault.setCurrentUsername(signedIn) else vault.setCurrentUsername(null)
        app.authBackend.rest = { r ->
            if (r.url.endsWith("/private-api/purchase-order")) (if (answers.size > 1) answers.removeAt(0) else answers.first()) else null
        }
        val store = FakeStore(platform)
        val reporter = RecordingReporter()
        app.env.prefs = prefs
        app.env.store = store
        app.env.crashReporter = reporter
        app.env.session.start()
        app.env.appLock.start()
        testScheduler.advanceUntilIdle()
        if (start) {
            app.env.purchases.start()
            testScheduler.advanceUntilIdle()
        }
        return Rig(app, store, reporter)
    }

    private fun AuthHttpRequest.json(): JsonObject = Json.parseToJsonElement(body!!).jsonObject

    /** Buys on a screen aimed at another account: its question answered with yes. */
    private fun StoreScreenModel.buyForTheOther(productId: String) {
        buy(productId)
        confirm()
    }

    private fun TestScope.screen(r: Rig, kind: StoreScreenKind, username: String = "", productId: String = ""): StoreScreenModel =
        r.env.storeScreenModel(kind, username, productId).also {
            it.start()
            testScheduler.advanceUntilIdle()
        }

    @Test
    fun aPointsPurchaseIsOrderedWithRnsRequestAndFinishedOnlyAfterEcencyAcceptedIt() = runTest {
        val r = rig()
        val model = screen(r, StoreScreenKind.POINTS)
        var finishedBeforeOrder = true
        r.app.authBackend.gate = { req -> if (req.url.endsWith("purchase-order")) finishedBeforeOrder = r.store.finished.isNotEmpty() }
        model.buy("999points")
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("999points"), r.store.sheets)
        val order = r.orders.single()
        assertEquals("POST", order.method)
        assertEquals("https://ecency.com/private-api/purchase-order", order.url)
        assertEquals(
            Json.parseToJsonElement("""{"platform":"play_store","product":"999points","receipt":"token-999points-1","user":"spike-alice","code":"access-spike-alice"}"""),
            Json.parseToJsonElement(order.body!!),
        )
        assertEquals(60_000L, order.timeoutMillis, "RN PURCHASE_ORDER_TIMEOUT_MS")
        assertFalse(finishedBeforeOrder, "finished only after the order")
        assertEquals(listOf("token-999points-1"), r.store.finished)
        assertEquals(PurchaseCopy.POINTS_SUCCESS, r.env.ui.current.toast?.text)
        assertFalse(model.current.processing)
        assertTrue(r.env.purchases.current.unfinished.isEmpty())
        model.close()
    }

    /** #3703: Play dropped its service after the app connected: the next query reconnects instead of failing. */
    @Test
    fun aStoreThatDroppedItsServiceIsReconnectedBeforeTheNextQuery() = runTest {
        val r = rig()
        val before = r.store.connects
        r.store.dropped = true
        val points = screen(r, StoreScreenKind.POINTS)
        assertTrue(points.current.rows.isNotEmpty(), "the products load: ${points.current.alert}")
        assertNull(points.current.alert)
        assertEquals(before + 1, r.store.connects)
        // a purchase sheet on a dropped service is not launched again by itself (Play also reports the failed launch
        // through its listener); the next Buy reconnects and opens it once
        r.store.dropped = true
        points.buy("999points")
        testScheduler.advanceUntilIdle()
        points.current.confirm?.let { points.confirm(); testScheduler.advanceUntilIdle() }
        assertTrue(r.store.sheets.isEmpty())
        points.dismissAlert()
        points.buy("999points")
        testScheduler.advanceUntilIdle()
        points.current.confirm?.let { points.confirm(); testScheduler.advanceUntilIdle() }
        assertEquals(listOf("999points"), r.store.sheets)
        points.close()
        // two calls that find it dropped at once reconnect once (a second Play startConnection while one runs fails)
        r.store.dropped = true
        val connects = r.store.connects
        val a = async { r.env.purchases.products(listOf("999points")) }
        val b = async { r.env.purchases.products(listOf("099points")) }
        testScheduler.advanceUntilIdle()
        assertTrue(a.await().first.isNotEmpty() && b.await().first.isNotEmpty())
        assertEquals(connects + 1, r.store.connects)
        // Play's purchase listener says the service dropped: the next call connects first
        r.store.storeListener!!.onError(StoreError(StoreError.SERVICE_ERROR, "Service disconnected", null, StoreError.PLAY_SERVICE_DISCONNECTED))
        testScheduler.advanceUntilIdle()
        r.env.purchases.products(listOf("999points"))
        testScheduler.advanceUntilIdle()
        assertEquals(connects + 2, r.store.connects)
        // the retry after a reconnect drops too: the next purchase sheet connects first instead of failing on it
        r.store.dropped = true
        r.store.dropsAgain = 1
        r.env.purchases.products(listOf("999points"))
        testScheduler.advanceUntilIdle()
        val sheets = r.store.sheets.size
        r.env.purchases.buy("999points", PurchaseTarget(user = alice))
        testScheduler.advanceUntilIdle()
        assertEquals(sheets + 1, r.store.sheets.size, "the sheet opened after a reconnect")
    }

    @Test
    fun theProductRowsFollowRn() = runTest {
        val r = rig()
        val points = screen(r, StoreScreenKind.POINTS)
        assertEquals(
            listOf("9999points" to "12000 POINTS", "4999points" to "5500 POINTS", "999points" to "1000 POINTS", "199points" to "200 POINTS", "099points" to "100 POINTS", "freePoints" to "FREE POINTS"),
            points.current.rows.map { it.productId to it.title },
            "highest price first, digits + POINTS, the unpriced placeholder left out, the free row last",
        )
        assertEquals(listOf("BEST DEAL!", "POPULAR!", null, null, null, null), points.current.rows.map { it.deal })
        assertEquals("$99.99", points.current.rows.first().price)
        assertEquals("FREE POINTS", PurchaseSkus.title("free points"))
        points.buy(PurchaseSkus.FREE_POINTS)
        assertTrue(points.current.openSpinGame, "the free row opens the spin game")
        assertTrue(r.store.sheets.isEmpty())

        val spins = screen(r, StoreScreenKind.SPINS)
        assertEquals(listOf(StoreRow(PurchaseSkus.SPINS, "5 SPINS", "$4.99", null)), spins.current.rows)
        val boost = screen(r, StoreScreenKind.ACCOUNT_BOOST)
        assertEquals(PurchaseSkus.BOOST, boost.current.rows.single().productId)
        assertTrue(boost.current.rows.single().title.startsWith("Boost+  |  "))
        assertEquals("Boost+  |  305.1 HP", PurchaseCopy.boostRow(PurchaseSkus.boostHp(551.4)), "RN vestsToHp(553311).toFixed(1)")
        listOf(points, spins, boost).forEach { it.close() }
    }

    @Test
    fun aPendingPaymentIsNeverPostedNorShownAsPaidAndIsDeliveredWhenItSettles() = runTest {
        val r = rig()
        r.store.onSheet = { id -> r.store.deliver(r.store.paid(id, StorePurchaseState.PENDING)) }
        val model = screen(r, StoreScreenKind.POINTS)
        model.buy("199points")
        testScheduler.advanceUntilIdle()
        assertTrue(r.orders.isEmpty(), "a pending purchase is not posted")
        assertTrue(r.store.finished.isEmpty())
        assertEquals(StoreAlert(PurchaseCopy.WARNING, PurchaseCopy.PENDING), model.current.alert)
        assertTrue(r.env.ui.current.toast == null, "no success toast")
        assertEquals(setOf("199points"), r.env.purchases.current.pending)
        assertFalse(model.current.processing)

        // the payment settles while the app is in the background; the next foreground delivers it
        val token = r.store.held.single().token
        r.store.held[0] = r.store.held[0].copy(state = StorePurchaseState.PURCHASED)
        r.app.now += PurchaseService.FOREGROUND_RECOVERY_MILLIS
        r.env.purchases.onForeground()
        testScheduler.advanceUntilIdle()
        assertEquals(token, r.orders.single().json()["receipt"]!!.jsonPrimitive.content)
        assertEquals(listOf(token), r.store.finished)
        assertTrue(r.env.purchases.current.pending.isEmpty())
        model.close()
    }

    @Test
    fun aFailedOrderIsRetriedTwiceThenKeptUnfinishedForTheNextStart() = runTest {
        answers = mutableListOf(HttpResult(500, ""))
        val r = rig()
        val model = screen(r, StoreScreenKind.POINTS)
        val started = testScheduler.currentTime
        model.buy("999points")
        testScheduler.advanceUntilIdle()
        assertEquals(3, r.orders.size, "RN PURCHASE_ORDER_MAX_ATTEMPTS")
        assertEquals(3_000L, testScheduler.currentTime - started, "1 s, then 2 s, no wait after the last")
        assertTrue(r.store.finished.isEmpty(), "never finished without an accepted order")
        assertEquals(PurchaseCopy.pointsFailed("Ecency API error 500"), r.env.ui.current.toast?.text)
        assertEquals(setOf("999points"), r.env.purchases.current.unfinished)
        assertEquals("order", r.reporter.reports.last().tags["iap.stage"])

        // next start: the same purchase is posted again and goes through
        answers = mutableListOf(HttpResult(201, "{}"))
        val prefs = r.env.prefs
        val held = r.store.held.toList()
        model.close()
        val again = rig(prefs = prefs, start = false)
        again.store.held += held
        again.env.purchases.start()
        testScheduler.advanceUntilIdle()
        assertEquals("spike-alice", again.orders.single().json()["user"]!!.jsonPrimitive.content)
        assertEquals(listOf(held.single().token), again.store.finished)
        assertNull(again.env.ui.current.toast, "a recovered purchase is silent")
    }

    @Test
    fun aTimedOutOrderIsNotSentAgainAtOnce() = runTest {
        val r = rig()
        r.app.authBackend.gate = { req -> if (req.url.endsWith("purchase-order")) awaitCancellation() }
        val model = screen(r, StoreScreenKind.POINTS)
        model.buy("999points")
        testScheduler.advanceTimeBy(60_001)
        testScheduler.runCurrent()
        assertEquals(PurchaseCopy.PROCESSING, r.env.ui.current.toast?.text)
        assertTrue(r.store.finished.isEmpty())
        assertFalse(model.current.processing)
        model.close()
    }

    @Test
    fun onPlayA409MeansEcencyHasTheOrderAndThePurchaseIsConsumed() = runTest {
        // ePoints answers 409 only when a row for this receipt exists (its other failures are 503)
        answers = mutableListOf(HttpResult(409, "{}"))
        val r = rig()
        val model = screen(r, StoreScreenKind.POINTS)
        model.buy("999points")
        testScheduler.advanceUntilIdle()
        assertEquals(1, r.orders.size, "409 is not retried")
        assertEquals(listOf("token-999points-1"), r.store.finished, "consumed on 409, acknowledged or not")
        assertEquals(PurchaseCopy.POINTS_SUCCESS, r.env.ui.current.toast?.text)
        assertTrue(r.env.purchases.current.unfinished.isEmpty())
        val warning = r.reporter.reports.single { it.type == "IapOrderDuplicate" }
        assertEquals(listOf("iap", "order-409"), warning.fingerprint)
        assertTrue(warning.isMessage)
        // nothing is posted again later
        r.app.now += PurchaseService.FOREGROUND_RECOVERY_MILLIS
        r.env.purchases.onForeground()
        testScheduler.advanceUntilIdle()
        assertEquals(1, r.orders.size)
        model.close()
    }
    @Test
    fun aReceiptThisDeviceSawAcceptedIsFinishedWithoutPostingAgain() = runTest {
        val r = rig()
        r.store.finishError = StoreError(StoreError.SERVICE_ERROR, "finish failed")
        val model = screen(r, StoreScreenKind.POINTS)
        model.buy("999points")
        testScheduler.advanceUntilIdle()
        assertEquals(PurchaseCopy.POINTS_SUCCESS, r.env.ui.current.toast?.text, "a failed finish is not a failed purchase")
        assertEquals("finish", r.reporter.iap().single().tags["iap.stage"])
        assertEquals(1, r.store.held.size)

        // the next recovery finishes it without posting it again: the device knows Ecency took it
        answers = mutableListOf(HttpResult(409, "{}"))
        r.store.finishError = null
        r.app.now += PurchaseService.FOREGROUND_RECOVERY_MILLIS
        r.env.purchases.onForeground()
        testScheduler.advanceUntilIdle()
        assertEquals(1, r.orders.size, "never posted again")
        assertEquals(1, r.store.finished.size)
        assertTrue(r.reporter.reports.none { it.type == "IapOrderDuplicate" })
        model.close()
    }

    private val alreadyOwned = StoreError(StoreError.ALREADY_OWNED, "Item already owned", null, 7)

    /** Play's rule: a pack it still holds unfinished is not sold again. */
    private fun FakeStore.refusesWhatItHolds() {
        onSheet = { id ->
            if (held.any { it.productId == id }) storeListener?.onError(alreadyOwned.copy(productId = id))
            else deliver(paid(id).copy(accountToken = tokens.last()))
        }
    }

    @Test
    fun aPackWhoseFinishFailedIsFinishedBeforeItIsBoughtAgain() = runTest {
        val r = rig()
        r.store.refusesWhatItHolds()
        r.store.finishError = StoreError(StoreError.SERVICE_ERROR, "finish failed")
        val model = screen(r, StoreScreenKind.POINTS)
        model.buy("999points")
        testScheduler.advanceUntilIdle()
        assertEquals(1, r.orders.size)
        assertEquals(1, r.store.held.size)
        assertTrue(r.env.purchases.current.unfinished.isEmpty(), "delivered: nothing waits for the buyer")

        // seconds later, without a recovery in between
        r.store.finishError = null
        model.buy("999points")
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("token-999points-1", "token-999points-2"), r.orders.map { it.json()["receipt"]!!.jsonPrimitive.content }, "each purchase once")
        assertEquals(listOf("token-999points-1", "token-999points-2"), r.store.finished)
        assertEquals(listOf("999points", "999points"), r.store.sheets)
        assertEquals(PurchaseCopy.POINTS_SUCCESS, r.env.ui.current.toast?.text)
        assertFalse(model.current.processing)
        model.close()
    }

    /** Play holds a pack the app does not know of: it is asked for at once, so the next tap finds the pack for sale. */
    @Test
    fun aStoreThatSaysAlreadyOwnedIsAskedWhatItHolds() = runTest {
        for (told in listOf("the listener", "the sheet")) {
            val r = rig()
            r.store.refusesWhatItHolds()
            // another phone of the same store account took it, or the app's last look came before it
            r.store.held += r.store.paid("999points").copy(accountToken = PurchaseService.accountToken(alice))
            if (told == "the sheet") r.store.sheetError = alreadyOwned
            val outcomes = mutableListOf<PurchaseOutcome>()
            val job = backgroundScope.launch { r.env.purchases.outcomes.collect { outcomes += it } }
            testScheduler.runCurrent()
            val model = screen(r, StoreScreenKind.POINTS)
            model.buy("999points")
            testScheduler.advanceUntilIdle()
            assertEquals(listOf("token-999points-1"), r.orders.map { it.json()["receipt"]!!.jsonPrimitive.content }, told)
            assertEquals(alice, r.orders.single().json()["user"]!!.jsonPrimitive.content)
            assertEquals(listOf("token-999points-1"), r.store.finished, told)
            assertEquals(listOf("999points"), r.store.sheets, "no sheet opens by itself")
            assertEquals(StoreError.ALREADY_OWNED, (outcomes.first() as PurchaseOutcome.StoreFailed).error.code)
            assertEquals(PurchaseOutcome.Delivered("999points", fromBuy = false), outcomes.last())
            assertFalse(model.current.processing)
            // the next tap buys
            r.store.sheetError = null
            model.buy("999points")
            testScheduler.advanceUntilIdle()
            assertEquals(2, r.orders.size, told)
            assertEquals(2, r.store.finished.size, told)
            model.close()
            job.cancel()
        }
    }

    /** A finish that fails again and again: the paid pack is posted once, whatever is tapped. */
    @Test
    fun aPackThatCannotBeFinishedIsNeverOrderedTwice() = runTest {
        val r = rig()
        r.store.refusesWhatItHolds()
        r.store.finishError = StoreError(StoreError.SERVICE_ERROR, "finish failed")
        val model = screen(r, StoreScreenKind.POINTS)
        repeat(3) {
            model.buy("999points")
            testScheduler.advanceUntilIdle()
            assertFalse(model.current.processing)
        }
        assertEquals(1, r.orders.size)
        assertEquals(1, r.store.held.size)
        assertTrue(r.store.finished.isEmpty())
        // an error that does not say "owned" starts no look at the store
        r.store.finishError = null
        r.store.sheetError = StoreError(StoreError.USER_CANCELLED, "cancelled", null, 1)
        r.store.held += r.store.paid("199points")
        model.buy("4999points")
        testScheduler.advanceUntilIdle()
        assertEquals(1, r.orders.size)
        model.close()
    }

    @Test
    fun onTheAppStoreAPurchaseWhoseAcceptWasLostIsFinishedOnThe409AndNeverLoops() = runTest {
        val r = rig(platform = PurchaseService.APP_STORE)
        var posts = 0
        // Ecency stored the order but its 201 never arrived; every later post of the receipt is answered 409
        r.app.authBackend.rest = { req ->
            when {
                !req.url.endsWith("/private-api/purchase-order") -> null
                posts++ == 0 -> throw IllegalStateException("connection reset")
                else -> HttpResult(409, "{}")
            }
        }
        val outcomes = mutableListOf<PurchaseOutcome>()
        backgroundScope.launch(r.app.main) { r.env.purchases.outcomes.collect { outcomes += it } }
        val model = screen(r, StoreScreenKind.POINTS)
        model.buy("999points")
        testScheduler.advanceUntilIdle()
        assertEquals(2, r.orders.size, "the lost answer is retried, the 409 ends it")
        assertEquals("app_store", r.orders.last().json()["platform"]!!.jsonPrimitive.content)
        assertEquals(listOf("token-999points-1"), r.store.finished, "the transaction is finished on 409")
        assertEquals(PurchaseCopy.POINTS_SUCCESS, r.env.ui.current.toast?.text)
        assertEquals(listOf<PurchaseOutcome>(PurchaseOutcome.Delivered("999points", true)), outcomes)
        assertTrue(r.store.held.isEmpty())
        assertTrue(r.env.purchases.current.unfinished.isEmpty())
        // later starts and returns hours apart post nothing and tell the user nothing more
        repeat(3) {
            r.app.now += 6 * 3_600_000L
            r.env.purchases.onForeground()
            testScheduler.advanceUntilIdle()
        }
        assertEquals(2, r.orders.size)
        assertEquals(1, outcomes.size)
        // buying the pack again opens a new sheet
        model.buy("999points")
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("999points", "999points"), r.store.sheets)
        model.close()
    }

    @Test
    fun anUnverifiedTransactionIsOrderedWithItsSignedPayloadAndFinishedOnlyAfterEcencyAccepted() = runTest {
        // the device's verdict decides nothing: Ecency's worker verifies the JWS itself
        val r = rig(platform = PurchaseService.APP_STORE)
        var finishedBeforeOrder = true
        r.app.authBackend.gate = { req -> if (req.url.endsWith("purchase-order")) finishedBeforeOrder = r.store.finished.isNotEmpty() }
        r.store.onSheet = { id -> r.store.deliver(r.store.paid(id, StorePurchaseState.UNVERIFIED)) }
        val model = screen(r, StoreScreenKind.POINTS)
        model.buy("999points")
        testScheduler.advanceUntilIdle()
        val order = r.orders.single()
        assertEquals("token-999points-1", order.json()["receipt"]!!.jsonPrimitive.content, "the signed transaction, as for a verified one")
        assertEquals("app_store", order.json()["platform"]!!.jsonPrimitive.content)
        assertFalse(finishedBeforeOrder, "not finished before Ecency answered")
        assertEquals(listOf("token-999points-1"), r.store.finished)
        assertEquals(PurchaseCopy.POINTS_SUCCESS, r.env.ui.current.toast?.text)
        assertTrue(model.current.alert == null, "no \"could not verify\"")
        val report = r.reporter.reports.single { it.tags["iap.code"] == StoreError.VERIFICATION_FAILED }
        assertEquals("999points", report.tags["iap.product"])
        assertFalse("token-999points-1" in report.toString(), "the receipt is never reported")
        model.close()
    }

    @Test
    fun anUnverifiedTransactionStaysUnfinishedWhileEcencyCannotAnswer() = runTest {
        answers = mutableListOf(HttpResult(503, "{}"))
        val r = rig(platform = PurchaseService.APP_STORE, start = false)
        r.store.held += r.store.paid("999points", StorePurchaseState.UNVERIFIED)
        r.env.purchases.start()
        testScheduler.advanceUntilIdle()
        assertEquals(3, r.orders.size, "posted and retried as any purchase")
        assertTrue(r.store.finished.isEmpty(), "never finished without a definite answer")
        assertEquals(setOf("999points"), r.env.purchases.current.unfinished)
        // Ecency is back: the next foreground delivers it
        answers = mutableListOf(HttpResult(201, "{}"))
        r.app.now += PurchaseService.FOREGROUND_RECOVERY_MILLIS
        r.env.purchases.onForeground()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("token-999points-1"), r.store.finished)
    }

    @Test
    fun anUnverifiedTransactionIsReportedOncePerTransactionNotAtEveryLaunch() = runTest {
        answers = mutableListOf(HttpResult(503, "{}"))
        val prefs = InMemoryPrefs()
        var held: List<StorePurchase>? = null
        var reports = 0
        repeat(3) {
            val r = rig(platform = PurchaseService.APP_STORE, prefs = prefs, start = false)
            r.store.held += held ?: listOf(r.store.paid("999points", StorePurchaseState.UNVERIFIED)).also { held = it }
            r.env.purchases.start()
            testScheduler.advanceUntilIdle()
            assertTrue(r.store.finished.isEmpty())
            reports += r.reporter.reports.count { it.tags["iap.code"] == StoreError.VERIFICATION_FAILED }
        }
        assertEquals(1, reports, "one report for the transaction, not one per launch")
    }

    @Test
    fun anUnverifiedTransactionEcencyRefusesOrHoldsStaysUnfinishedWithNothingDelivered() = runTest {
        answers = mutableListOf(HttpResult(400, "{}"))
        val r = rig(platform = PurchaseService.APP_STORE)
        val outcomes = mutableListOf<PurchaseOutcome>()
        backgroundScope.launch(r.app.main) { r.env.purchases.outcomes.collect { outcomes += it } }
        r.store.onSheet = { id -> r.store.deliver(r.store.paid(id, StorePurchaseState.UNVERIFIED)) }
        val model = screen(r, StoreScreenKind.POINTS)
        model.buy("999points")
        testScheduler.advanceUntilIdle()
        assertTrue(r.orders.isNotEmpty())
        assertTrue(r.store.finished.isEmpty(), "finished only on 201 or 409")
        assertTrue(outcomes.none { it is PurchaseOutcome.Delivered })
        assertEquals(setOf("999points"), r.env.purchases.current.unfinished)
        // held for review: still unfinished
        answers = mutableListOf(HttpResult(422, """{"reason":"receipt_held","order":7}"""))
        r.app.now += PurchaseService.FOREGROUND_RECOVERY_MILLIS
        r.env.purchases.onForeground()
        testScheduler.advanceUntilIdle()
        assertTrue(r.store.finished.isEmpty())
        assertTrue(outcomes.none { it is PurchaseOutcome.Delivered })
        model.close()
    }

    @Test
    fun aHeldReceiptStaysUnfinishedAndTheBuyerGetsTheOrderNumber() = runTest {
        answers = mutableListOf(HttpResult(422, """{"reason":"receipt_held","order":4711}"""))
        val r = rig()
        val model = screen(r, StoreScreenKind.POINTS)
        model.buy("999points")
        testScheduler.advanceUntilIdle()
        assertEquals(1, r.orders.size, "a held receipt is not retried")
        assertTrue(r.store.finished.isEmpty(), "kept unfinished while support reviews it")
        assertEquals(StoreAlert(PurchaseCopy.WARNING, PurchaseCopy.held("4711")), model.current.alert)
        assertTrue("#4711" in PurchaseCopy.held("4711"))
        assertEquals(setOf("999points"), r.env.purchases.current.unfinished)
        assertFalse(model.current.processing)
        // the next start resends it and is told nothing again (the buyer saw it)
        val prefs = r.env.prefs
        val held = r.store.held.toList()
        model.close()
        val again = rig(prefs = prefs, start = false)
        again.store.held += held
        again.env.purchases.start()
        testScheduler.advanceUntilIdle()
        assertEquals(1, again.orders.size)
        assertNull(again.env.ui.current.toast)
        assertTrue(again.store.finished.isEmpty())
        // support released it: the next resend gets 409 and finishes it
        answers = mutableListOf(HttpResult(409, "{}"))
        again.app.now += PurchaseService.FOREGROUND_RECOVERY_MILLIS
        again.env.purchases.onForeground()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(held.single().token), again.store.finished)
    }

    @Test
    fun aHeldReceiptFoundAtRecoveryIsToldOncePerOrder() = runTest {
        answers = mutableListOf(HttpResult(422, """{"reason":"receipt_held","order":12}"""))
        val r = rig(start = false)
        r.store.held += r.store.paid("999points")
        r.env.purchases.start()
        testScheduler.advanceUntilIdle()
        assertEquals(PurchaseCopy.held("12"), r.env.ui.current.toast?.text)
        r.env.ui.dismiss(r.env.ui.current.toast!!.id)
        repeat(2) {
            r.app.now += PurchaseService.FOREGROUND_RECOVERY_MILLIS
            r.env.purchases.onForeground()
            testScheduler.advanceUntilIdle()
        }
        assertEquals(3, r.orders.size, "resent at each recovery")
        assertNull(r.env.ui.current.toast, "told once, not at every launch")
        assertTrue(r.store.finished.isEmpty())
    }

    @Test
    fun aHeldPurchaseFoundAtLaunchIsListedWithItsOrderUntilA409ClearsIt() = runTest {
        answers = mutableListOf(HttpResult(422, """{"reason":"receipt_held","order":12}"""))
        val r = rig(start = false)
        r.store.held += r.store.paid("999points")
        r.env.purchases.start()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(HeldPurchase("12", "999points")), r.env.purchases.current.heldOrders)
        // resent at the next recovery and still held: listed once
        r.app.now += PurchaseService.FOREGROUND_RECOVERY_MILLIS
        r.env.purchases.onForeground()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(HeldPurchase("12", "999points")), r.env.purchases.current.heldOrders)
        // support released it: the next resend gets 409, the purchase is finished and the notice goes
        answers = mutableListOf(HttpResult(409, "{}"))
        r.app.now += PurchaseService.FOREGROUND_RECOVERY_MILLIS
        r.env.purchases.onForeground()
        testScheduler.advanceUntilIdle()
        assertEquals(1, r.store.finished.size)
        assertTrue(r.env.purchases.current.heldOrders.isEmpty())
    }

    @Test
    fun aHeldPurchaseOfABuyIsListedTooAndADismissedNoticeStaysDismissed() = runTest {
        answers = mutableListOf(HttpResult(422, """{"reason":"receipt_held","order":4711}"""))
        val r = rig()
        val model = screen(r, StoreScreenKind.POINTS)
        model.buy("999points")
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("4711"), r.env.purchases.current.heldOrders.map { it.order })
        r.env.purchases.dismissHeld("4711")
        assertTrue(r.env.purchases.current.heldOrders.isEmpty())
        assertEquals(setOf("999points"), r.env.purchases.current.unfinished, "dismissing the notice keeps the purchase")
        // the next start still finds it held, the dismissed notice does not come back
        val prefs = r.env.prefs
        val held = r.store.held.toList()
        model.close()
        val again = rig(prefs = prefs, start = false)
        again.store.held += held
        again.env.purchases.start()
        testScheduler.advanceUntilIdle()
        assertEquals(1, again.orders.size)
        assertTrue(again.env.purchases.current.heldOrders.isEmpty())
    }

    /** Review of #3612: the notice and its order number survive a restart while the store or Ecency cannot be reached. */
    @Test
    fun aHeldNoticeOutlivesARestartWhileTheStoreOrEcencyIsDownAndGoesWhenTheStoreNoLongerHoldsIt() = runTest {
        answers = mutableListOf(HttpResult(422, """{"reason":"receipt_held","order":12}"""))
        val r = rig(start = false)
        r.store.held += r.store.paid("999points")
        r.env.purchases.start()
        testScheduler.advanceUntilIdle()
        val notice = listOf(HeldPurchase("12", "999points"))
        assertEquals(notice, r.env.purchases.current.heldOrders)
        val held = r.store.held.toList()
        // the store cannot be reached at the next start
        val again = rig(prefs = r.env.prefs, start = false)
        again.store.held += held
        again.store.connectError = StoreError(StoreError.SERVICE_ERROR, "store down")
        again.env.purchases.start()
        testScheduler.advanceUntilIdle()
        assertEquals(notice, again.env.purchases.current.heldOrders, "the store is down: the notice stays")
        // the store answers, Ecency does not: the purchase is still held, so is the notice
        again.store.connectError = null
        answers = mutableListOf(HttpResult(500, ""), HttpResult(500, ""), HttpResult(500, ""))
        again.app.now += PurchaseService.FOREGROUND_RECOVERY_MILLIS
        again.env.purchases.onForeground()
        testScheduler.advanceUntilIdle()
        assertEquals(notice, again.env.purchases.current.heldOrders, "Ecency is down: the notice stays")
        // the store no longer holds the purchase (finished or refunded elsewhere): the notice goes, for good
        again.store.held.clear()
        again.app.now += PurchaseService.FOREGROUND_RECOVERY_MILLIS
        again.env.purchases.onForeground()
        testScheduler.advanceUntilIdle()
        assertTrue(again.env.purchases.current.heldOrders.isEmpty())
        val third = rig(prefs = r.env.prefs, start = false)
        third.store.connectError = StoreError(StoreError.SERVICE_ERROR, "store down")
        third.env.purchases.start()
        testScheduler.advanceUntilIdle()
        assertTrue(third.env.purchases.current.heldOrders.isEmpty())
    }

    /** Review of #3612: a held notice is its account's: another account on the device neither sees nor dismisses it. */
    @Test
    fun aHeldNoticeShowsOnlyForItsAccountAcrossARestart() = runTest {
        answers = mutableListOf(HttpResult(422, """{"reason":"receipt_held","order":12}"""))
        val r = rig()
        val model = screen(r, StoreScreenKind.POINTS)
        model.buy("999points")
        testScheduler.advanceUntilIdle()
        val notice = listOf(HeldPurchase("12", "999points"))
        assertEquals(notice, r.env.purchases.current.heldOrders)
        model.close()
        r.env.session.switchTo(bob)
        testScheduler.advanceUntilIdle()
        assertTrue(r.env.purchases.current.heldOrders.isEmpty(), "bob does not see alice's order")
        r.env.purchases.dismissHeld("12")
        // a restart while the store is down, signed in as bob, then back to alice: hers is still there
        val held = r.store.held.toList()
        val again = rig(prefs = r.env.prefs, signedIn = bob, start = false)
        again.store.held += held
        again.store.connectError = StoreError(StoreError.SERVICE_ERROR, "store down")
        again.env.purchases.start()
        testScheduler.advanceUntilIdle()
        assertTrue(again.env.purchases.current.heldOrders.isEmpty())
        again.env.session.switchTo(alice)
        testScheduler.advanceUntilIdle()
        assertEquals(notice, again.env.purchases.current.heldOrders, "bob's dismiss did not reach alice's notice")
    }

    /** A held purchase of a new account is no device account's: it shows whoever is signed in, Ecency up or down. */
    @Test
    fun aHeldNewAccountPurchaseShowsForEveryAccount() = runTest {
        answers = mutableListOf(HttpResult(422, """{"reason":"receipt_held","order":77}"""))
        val r = rig(start = false)
        PurchaseService.Intents.save(r.env.prefs, PurchaseSkus.ACCOUNT, PurchaseTarget(meta = com.ecency.core.api.ecency.AccountOrderMeta("newbie.one", "a@b.co", "")), r.app.now)
        r.store.held += r.store.paid(PurchaseSkus.ACCOUNT)
        r.env.purchases.start()
        testScheduler.advanceUntilIdle()
        val notice = listOf(HeldPurchase("77", PurchaseSkus.ACCOUNT))
        assertEquals(notice, r.env.purchases.current.heldOrders)
        // Ecency is down at the switch: the resend gets no answer, so nothing recomputes who sees it
        answers = mutableListOf(HttpResult(500, ""))
        r.env.session.switchTo(bob)
        testScheduler.advanceUntilIdle()
        assertEquals(notice, r.env.purchases.current.heldOrders)
    }

    /** A wipe removes the saved notices; the ones in memory go too and are never saved again. */
    @Test
    fun aWipeForgetsTheHeldNotices() = runTest {
        answers = mutableListOf(HttpResult(422, """{"reason":"receipt_held","order":12}"""))
        val r = rig(start = false)
        r.store.held += r.store.paid("999points")
        r.env.purchases.start()
        testScheduler.advanceUntilIdle()
        assertEquals(1, r.env.purchases.current.heldOrders.size)
        r.env.resetAfterWipe()
        testScheduler.advanceUntilIdle()
        assertTrue(r.env.purchases.current.heldOrders.isEmpty())
        assertNull(r.env.prefs.getString(PurchaseService.Marks.HELD_NOTICES))
    }

    @Test
    fun theHeldNoticeSaysTheOrderAndItsSupportMailCarriesIt() {
        assertEquals("Purchase held for review", HeldPurchaseCopy.TITLE)
        assertEquals(PurchaseCopy.held("12"), HeldPurchaseCopy.message("12"))
        assertEquals("Contact support", HeldPurchaseCopy.CONTACT_SUPPORT)
        assertEquals("Dismiss", HeldPurchaseCopy.DISMISS)
        assertEquals("mailto:support@ecency.com?subject=Purchase%20held%20for%20review%2C%20order%20%2312", HeldPurchaseCopy.supportMailto("12"))
    }

    @Test
    fun a400OrA422WithoutTheHeldBodyKeepsThePurchaseUnfinished() = runTest {
        for (answer in listOf(HttpResult(400, """{"message":"unknown product"}"""), HttpResult(422, """{"reason":"other"}"""))) {
            answers = mutableListOf(answer)
            val r = rig()
            val model = screen(r, StoreScreenKind.POINTS)
            model.buy("999points")
            testScheduler.advanceUntilIdle()
            assertEquals(3, r.orders.size, "retried as any failure (${answer.status})")
            assertTrue(r.store.finished.isEmpty(), "never finished (${answer.status})")
            assertEquals(PurchaseCopy.pointsFailed("Ecency API error ${answer.status}"), r.env.ui.current.toast?.text)
            assertEquals(setOf("999points"), r.env.purchases.current.unfinished)
            model.close()
        }
    }

    @Test
    fun onTheAppStoreAReSignedReceiptOfAnAcceptedTransactionIsNotANewOrder() = runTest {
        // ePoints dedupes on the receipt's hash only: the same transaction with a new jwsRepresentation would be a second order
        val r = rig(platform = PurchaseService.APP_STORE)
        r.store.finishError = StoreError(StoreError.SERVICE_ERROR, "finish failed")
        val model = screen(r, StoreScreenKind.POINTS)
        model.buy("999points")
        testScheduler.advanceUntilIdle()
        assertEquals(1, r.orders.size)
        val first = r.store.held.single()
        // StoreKit hands the same transaction back with another signed form
        r.store.held[0] = first.copy(token = "re-signed-${first.token}")
        r.store.finishError = null
        r.env.purchases.recover()
        testScheduler.advanceUntilIdle()
        assertEquals(1, r.orders.size, "the same transaction is never ordered twice")
        assertEquals(listOf("re-signed-${first.token}"), r.store.finished)
        model.close()
    }

    @Test
    fun anAskToBuyRequestKeepsBlockingAcrossRecoveryUntilStoreKitReportsIt() = runTest {
        val r = rig(platform = PurchaseService.APP_STORE)
        // StoreKit's `.pending`: a made-up token, and Transaction.unfinished never lists it
        r.store.onSheet = { id ->
            r.store.storeListener!!.onPurchases(listOf(StorePurchase(id, "${StorePurchase.SYNTHETIC_PENDING_PREFIX}$id:1", StorePurchaseState.PENDING, purchasedAtMillis = r.app.now)))
        }
        val model = screen(r, StoreScreenKind.POINTS)
        model.buy("999points")
        testScheduler.advanceUntilIdle()
        assertTrue(r.store.held.isEmpty())
        // back from the background: the recovery's list is empty, the request still blocks
        r.app.now += PurchaseService.FOREGROUND_RECOVERY_MILLIS
        r.env.purchases.onForeground()
        testScheduler.advanceUntilIdle()
        assertEquals(setOf("999points"), r.env.purchases.current.pending)
        model.dismissAlert()
        model.buy("999points")
        testScheduler.advanceUntilIdle()
        assertEquals(1, r.store.sheets.size, "no second purchase while the request waits")
        assertEquals(StoreAlert(PurchaseCopy.WARNING, PurchaseCopy.PENDING), model.current.alert)

        // approved: the real transaction replaces it and is delivered
        r.store.deliver(r.store.paid("999points"))
        testScheduler.advanceUntilIdle()
        assertEquals(1, r.orders.size)
        // the request is over: the same pack can be bought again at once
        r.store.onSheet = { id -> r.store.deliver(r.store.paid(id)) }
        model.dismissAlert()
        model.buy("999points")
        testScheduler.advanceUntilIdle()
        assertEquals(2, r.store.sheets.size)
        assertEquals(2, r.orders.size)
        r.store.onSheet = { id ->
            r.store.storeListener!!.onPurchases(listOf(StorePurchase(id, "${StorePurchase.SYNTHETIC_PENDING_PREFIX}$id:2", StorePurchaseState.PENDING, purchasedAtMillis = r.app.now)))
        }

        // another request that Apple lets lapse stops blocking after its time
        val sheets = r.store.sheets.size
        model.dismissAlert()
        model.buy("199points")
        testScheduler.advanceUntilIdle()
        r.app.now += PurchaseService.SYNTHETIC_PENDING_MILLIS + 1
        r.env.purchases.recover()
        testScheduler.advanceUntilIdle()
        model.dismissAlert()
        model.buy("199points")
        testScheduler.advanceUntilIdle()
        assertEquals(sheets + 2, r.store.sheets.size)
        model.close()
    }

    @Test
    fun aReSignedAcceptedTransactionNeverTakesALaterBuysTarget() = runTest {
        // the reviewer's scenario: alice's accepted transaction comes back re-signed while a link buy for bob waits
        val r = rig(platform = PurchaseService.APP_STORE)
        r.store.finishError = StoreError(StoreError.SERVICE_ERROR, "finish failed")
        val own = screen(r, StoreScreenKind.POINTS)
        own.buy("999points")
        testScheduler.advanceUntilIdle()
        assertEquals(alice, r.orders.single().json()["user"]!!.jsonPrimitive.content)
        val alices = r.store.held.single()
        r.store.finishError = null
        // bob's sheet opens and stays open
        var complete: (() -> Unit)? = null
        r.store.onSheet = { id -> complete = { r.store.deliver(r.store.paid(id)) } }
        val link = screen(r, StoreScreenKind.POINTS, username = bob)
        link.buyForTheOther("999points")
        testScheduler.advanceUntilIdle()
        assertEquals(2, r.store.sheets.size, "the accepted one is no earlier purchase: bob's sheet opens")
        // StoreKit hands alice's transaction back re-signed (Transaction.updates) while bob's sheet is up
        r.store.storeListener!!.onPurchases(listOf(alices.copy(token = "re-signed-${alices.token}")))
        testScheduler.advanceUntilIdle()
        assertEquals(1, r.orders.size, "not ordered again")
        assertEquals(bob, PurchaseService.Intents.find(r.env.prefs, "999points")!!.target.user, "bob's target untouched")
        // bob's purchase completes: it goes to bob
        complete!!()
        testScheduler.advanceUntilIdle()
        assertEquals(bob, r.orders.last().json()["user"]!!.jsonPrimitive.content)
        own.close()
        link.close()
    }

    @Test
    fun aMarkFromAnEarlierBuildStillCountsAsAccepted() = runTest {
        // earlier builds marked App Store purchases by the hash of their signed receipt
        val r = rig(platform = PurchaseService.APP_STORE, start = false)
        val p = r.store.paid("999points")
        r.store.held += p
        PurchaseService.Marks.accept(r.env.prefs, PurchaseService.receiptHash(p.token))
        r.env.purchases.start()
        testScheduler.advanceUntilIdle()
        assertTrue(r.orders.isEmpty(), "never posted again")
        assertEquals(listOf(p.token), r.store.finished)
    }

    @Test
    fun aRevokedPurchaseTakesItsBoundTargetWithIt() = runTest {
        answers = mutableListOf(HttpResult(500, ""))
        val r = rig(platform = PurchaseService.APP_STORE)
        val link = screen(r, StoreScreenKind.POINTS, username = bob)
        link.buyForTheOther("999points")
        testScheduler.advanceUntilIdle()
        val p = r.store.held.single()
        assertEquals(bob, PurchaseService.Intents.find(r.env.prefs, "999points", r.env.purchases.orderKey(p))!!.target.user)
        r.store.held[0] = p.copy(state = StorePurchaseState.REVOKED)
        r.env.purchases.recover()
        testScheduler.advanceUntilIdle()
        assertNull(r.env.prefs.getString(PurchaseService.Intents.KEY), "the refunded purchase's target goes with it")
        link.close()
    }

    @Test
    fun anInterruptedPurchaseIsDeliveredToTheAccountItWasBoughtFor() = runTest {
        val r = rig()
        // the sheet completes but the app dies before the order
        r.store.onSheet = { id -> r.store.held += r.store.paid(id) }
        val model = screen(r, StoreScreenKind.POINTS, username = bob)
        model.buyForTheOther("999points")
        testScheduler.advanceUntilIdle()
        assertTrue(r.orders.isEmpty())
        val held = r.store.held.toList()
        model.close()

        val again = rig(prefs = r.env.prefs, start = false)
        again.store.held += held
        again.env.purchases.start()
        testScheduler.advanceUntilIdle()
        assertEquals(bob, again.orders.single().json()["user"]!!.jsonPrimitive.content, "the buyer's target, not the signed-in account (RN)")
        assertEquals("access-spike-alice", again.orders.single().json()["code"]!!.jsonPrimitive.content)
        assertNull(again.env.prefs.getString(PurchaseService.Intents.KEY), "the saved target goes with the order")
    }

    @Test
    fun anUndeliveredPackPaidForAnotherAccountGoesToThatAccountNotToTheNextBuyer() = runTest {
        answers = mutableListOf(HttpResult(500, ""))
        val r = rig()
        // a link purchase for bob: paid, the order failed, the pack waits on the device
        val forBob = screen(r, StoreScreenKind.POINTS, username = bob)
        forBob.buyForTheOther("999points")
        testScheduler.advanceUntilIdle()
        assertEquals(setOf(bob), r.orders.map { it.json()["user"]!!.jsonPrimitive.content }.toSet())
        forBob.close()
        // alice now buys the same pack for herself: bob's pack is completed for bob, nothing new is bought
        answers = mutableListOf(HttpResult(201, "{}"))
        val own = screen(r, StoreScreenKind.POINTS)
        val sheets = r.store.sheets.size
        own.buy("999points")
        testScheduler.advanceUntilIdle()
        assertEquals(sheets, r.store.sheets.size, "no second charge")
        assertEquals(bob, r.orders.last().json()["user"]!!.jsonPrimitive.content, "the pack goes to the account it was paid for")
        assertEquals(StoreAlert(PurchaseCopy.WARNING, PurchaseCopy.earlierPurchase(bob)), own.current.alert)
        assertEquals(1, r.store.finished.size)
        assertNull(r.env.prefs.getString(PurchaseService.Intents.KEY), "the target went with its order; alice's buy saved none over it")
        own.close()
    }

    @Test
    fun aPendingPurchaseKeepsItsTargetWhenALinkBuysTheSamePackForSomeoneElse() = runTest {
        val r = rig()
        r.store.onSheet = { id -> r.store.deliver(r.store.paid(id, StorePurchaseState.PENDING)) }
        val own = screen(r, StoreScreenKind.POINTS)
        own.buy("999points")
        testScheduler.advanceUntilIdle()
        assertEquals(StoreAlert(PurchaseCopy.WARNING, PurchaseCopy.PENDING), own.current.alert)
        own.close()
        // a link for bob, same pack, while alice's payment is pending: no second purchase, alice's target stays
        val link = screen(r, StoreScreenKind.POINTS, username = bob)
        link.buyForTheOther("999points")
        testScheduler.advanceUntilIdle()
        assertEquals(1, r.store.sheets.size)
        assertEquals(StoreAlert(PurchaseCopy.WARNING, PurchaseCopy.earlierPending(alice)), link.current.alert)
        assertFalse(link.current.processing)
        assertEquals(alice, PurchaseService.Intents.find(r.env.prefs, "999points")!!.target.user)
        // the payment settles: delivered to alice, the account it was bought for
        r.store.held[0] = r.store.held[0].copy(state = StorePurchaseState.PURCHASED)
        r.app.now += PurchaseService.FOREGROUND_RECOVERY_MILLIS
        r.env.purchases.onForeground()
        testScheduler.advanceUntilIdle()
        assertEquals(alice, r.orders.single().json()["user"]!!.jsonPrimitive.content)
        link.close()
    }

    @Test
    fun oneReceiptIsNeverPostedTwiceAtOnce() = runTest {
        val r = rig()
        val p = r.store.paid("999points")
        r.store.held += p
        r.app.authBackend.gate = { req -> if (req.url.endsWith("purchase-order")) kotlinx.coroutines.delay(1_000) }
        r.env.purchases.onForeground()
        r.app.now += PurchaseService.FOREGROUND_RECOVERY_MILLIS
        r.store.storeListener!!.onPurchases(listOf(p))
        r.env.purchases.onForeground()
        testScheduler.advanceUntilIdle()
        assertEquals(1, r.orders.size)
        assertEquals(listOf(p.token), r.store.finished)
    }

    @Test
    fun anUnfinishedPurchaseOfTheTappedProductIsDeliveredInsteadOfBuyingAgain() = runTest {
        answers = mutableListOf(HttpResult(500, ""))
        val r = rig()
        r.store.held += r.store.paid("999points")
        r.env.purchases.recover()
        testScheduler.advanceUntilIdle()
        assertEquals(setOf("999points"), r.env.purchases.current.unfinished)
        answers = mutableListOf(HttpResult(201, "{}"))
        val model = screen(r, StoreScreenKind.POINTS)
        model.buy("999points")
        testScheduler.advanceUntilIdle()
        assertTrue(r.store.sheets.isEmpty(), "no second charge")
        assertEquals(1, r.store.finished.size)
        assertEquals(PurchaseCopy.POINTS_SUCCESS, r.env.ui.current.toast?.text)
        model.close()
    }

    @Test
    fun aRevokedPurchaseIsFinishedWithoutAnOrder() = runTest {
        val r = rig()
        r.store.held += r.store.paid("999points", StorePurchaseState.REVOKED)
        r.env.purchases.recover()
        testScheduler.advanceUntilIdle()
        assertTrue(r.orders.isEmpty())
        assertEquals(1, r.store.finished.size)
    }

    @Test
    fun aDroppedStoreConnectionIsABreadcrumbNotAnIssueButStillTold() = runTest {
        val r = rig()
        val model = screen(r, StoreScreenKind.ACCOUNT_BOOST)
        // Play SERVICE_DISCONNECTED (-1): store bots and a restarting Play service drop the link, nothing is wrong with the app
        val dropped = StoreError(StoreError.SERVICE_ERROR, "Service connection is disconnected", PurchaseSkus.BOOST, -1)
        r.store.onSheet = { r.store.storeListener!!.onError(dropped) }
        model.buy(PurchaseSkus.BOOST)
        testScheduler.advanceUntilIdle()
        assertTrue(r.reporter.iap().isEmpty())
        assertTrue(r.reporter.crumbs.any { it.first == "store connection dropped" })
        assertEquals(StoreAlert(PurchaseCopy.WARNING, "Service connection is disconnected"), model.current.alert)

        // any other service failure is still its own issue
        model.dismissAlert()
        r.app.now += 10_000
        val other = StoreError(StoreError.SERVICE_ERROR, "Service unavailable", PurchaseSkus.BOOST, 6)
        r.store.onSheet = { r.store.storeListener!!.onError(other) }
        model.buy(PurchaseSkus.BOOST)
        testScheduler.advanceUntilIdle()
        assertEquals(1, r.reporter.iap().size)
    }

    @Test
    fun aDroppedConnectionNeverHidesAServiceErrorRightAfterIt() = runTest {
        val r = rig()
        val model = screen(r, StoreScreenKind.ACCOUNT_BOOST)
        val dropped = StoreError(StoreError.SERVICE_ERROR, "Service connection is disconnected", PurchaseSkus.BOOST, -1)
        r.store.onSheet = { r.store.storeListener!!.onError(dropped) }
        model.buy(PurchaseSkus.BOOST)
        testScheduler.advanceUntilIdle()
        model.dismissAlert()
        // a real service failure of the same product within the duplicate window: still its own issue
        r.app.now += 1_000
        val other = StoreError(StoreError.SERVICE_ERROR, "Service unavailable", PurchaseSkus.BOOST, 6)
        r.store.onSheet = { r.store.storeListener!!.onError(other) }
        model.buy(PurchaseSkus.BOOST)
        testScheduler.advanceUntilIdle()
        assertEquals(1, r.reporter.iap().size)
    }

    @Test
    fun storeFailuresAreToldOnceAndACancelIsNoFailure() = runTest {
        val r = rig()
        val model = screen(r, StoreScreenKind.ACCOUNT_BOOST)
        r.store.onSheet = { id -> r.store.storeListener!!.onError(StoreError(StoreError.USER_CANCELLED, "cancelled", id, 1)) }
        model.buy(PurchaseSkus.BOOST)
        testScheduler.advanceUntilIdle()
        assertNull(model.current.alert)
        assertFalse(model.current.processing)
        assertTrue(r.reporter.iap().isEmpty())
        assertEquals("user cancelled purchase", r.reporter.crumbs.single().first)

        // the same store error through the listener and the request: one report, one alert
        r.app.now += 10_000
        val e = StoreError(StoreError.SERVICE_ERROR, "Service unavailable", PurchaseSkus.BOOST, 2)
        r.store.onSheet = { r.store.storeListener!!.onError(e) }
        r.store.sheetError = null
        model.buy(PurchaseSkus.BOOST)
        testScheduler.advanceUntilIdle()
        r.store.storeListener!!.onError(e)
        testScheduler.advanceUntilIdle()
        val report = r.reporter.iap().single()
        assertEquals(listOf("iap", "service-error"), report.fingerprint)
        assertEquals(mapOf("iap.stage" to "purchase", "iap.code" to "service-error", "iap.product" to "999boosts", "iap.platform" to "play_store"), report.tags)
        assertEquals("IAP service-error: Service unavailable", report.message)
        assertEquals(StoreAlert(PurchaseCopy.WARNING, "Service unavailable"), model.current.alert)

        // billing unavailable on Play: RN's "old version of Google Play" warning
        model.dismissAlert()
        r.app.now += 10_000
        r.store.sheetError = StoreError(StoreError.BILLING_UNAVAILABLE, "unavailable", null, 3)
        model.buy(PurchaseSkus.BOOST)
        testScheduler.advanceUntilIdle()
        assertEquals(StoreAlert(PurchaseCopy.WARNING, PurchaseCopy.GOOGLE_PLAY_VERSION), model.current.alert)
        assertEquals("request", r.reporter.iap().last().tags["iap.stage"])
        model.close()
    }

    /**
     * Sentry 4.0.x (~45 a day, 31 installs): Play billing unavailable on the phone (no Google account, an old Play) is
     * the phone's, not the app's. The app's own background steps leave a breadcrumb only; a purchase the user asked
     * for is still reported (above, stage request).
     */
    @Test
    fun billingUnavailableInTheBackgroundStepsIsABreadcrumbOnly() {
        val reporter = RecordingReporter()
        val errors = IapErrors({ reporter }, { "play_store" }, { 0L })
        for (stage in listOf(IapStage.PRODUCTS, IapStage.RECOVER)) {
            errors.report(StoreError(StoreError.BILLING_UNAVAILABLE, "No Google account found.", null, 3), stage)
            errors.reset()
        }
        assertEquals(emptyList(), reporter.iap())
        assertEquals(2, reporter.crumbs.count { it.first == "billing unavailable" })
        // a connection that failed (init) may be a purchase the user asked for: still reported, as the request
        for (stage in listOf(IapStage.INIT, IapStage.REQUEST)) {
            errors.report(StoreError(StoreError.BILLING_UNAVAILABLE, "unavailable", null, 3), stage)
            errors.reset()
        }
        assertEquals(listOf("init", "request"), reporter.iap().map { it.tags["iap.stage"] })
    }

    /** A purchase the user asked for connects first: billing unavailable there is still an event (review). */
    @Test
    fun billingUnavailableOnABuyIsStillReported() = runTest {
        val r = rig(start = false)
        r.store.connectError = StoreError(StoreError.BILLING_UNAVAILABLE, "unavailable", null, 3)
        r.env.purchases.start()
        val model = screen(r, StoreScreenKind.POINTS)
        testScheduler.advanceUntilIdle()
        // only what the purchase itself reports
        r.reporter.reports.clear()
        r.app.now += 10_000
        model.buy("999points")
        testScheduler.advanceUntilIdle()
        assertTrue(r.reporter.iap().any { it.tags["iap.code"] == "billing-unavailable" && it.tags["iap.product"] == "999points" && it.tags["iap.stage"] == "init" }, "${r.reporter.iap()}")
        model.close()
    }

    @Test
    fun aPurchaseLinkConfirmsItsProductForTheLinkedAccount() = runTest {
        val r = rig()
        val model = screen(r, StoreScreenKind.POINTS, username = bob, productId = "999points")
        val c = model.current.confirm!!
        assertEquals("Confirm Purchase @spike-bob", c.title)
        assertEquals("Buying 1000 POINTS for spike-bob at USD 9.99", c.body)
        assertEquals(bob, model.current.username)
        model.confirm()
        testScheduler.advanceUntilIdle()
        assertEquals(bob, r.orders.single().json()["user"]!!.jsonPrimitive.content)
        assertNull(model.current.confirm)
        model.load()
        testScheduler.advanceUntilIdle()
        assertNull(model.current.confirm, "asked once")
        model.close()
    }

    /** The store opens only once the buyer has read who gets the pack and said yes. */
    @Test
    fun aPurchaseForSomebodyElseIsAskedAboutAtEveryTap() = runTest {
        for ((kind, tapped, price) in listOf(
            Triple(StoreScreenKind.POINTS, "4999points", "USD 49.99"), Triple(StoreScreenKind.ACCOUNT_BOOST, PurchaseSkus.BOOST, "USD 9.99"),
        )) {
            val r = rig()
            val model = screen(r, kind, username = bob)
            assertNull(model.current.confirm, "nothing was tapped yet")
            model.buy(tapped)
            testScheduler.advanceUntilIdle()
            assertTrue(r.store.sheets.isEmpty(), "$kind: no store sheet before the answer")
            assertEquals("Confirm Purchase @spike-bob", model.current.confirm?.title, "$kind")
            // the pack as its button names it: "5500 POINTS", "Boost+  |  .. HP"
            val pack = model.current.rows.first { it.productId == tapped }.title
            assertTrue(pack == "5500 POINTS" || pack.startsWith("Boost+"), pack)
            assertEquals("Buying $pack for spike-bob at $price", model.current.confirm?.body)

            // a no buys nothing, and the next tap asks again
            model.dismissConfirm()
            testScheduler.advanceUntilIdle()
            assertTrue(r.store.sheets.isEmpty())
            model.buy(tapped)
            assertEquals(bob, model.current.confirm?.username, "$kind")
            model.confirm()
            testScheduler.advanceUntilIdle()
            assertEquals(listOf(tapped), r.store.sheets)
            assertEquals(bob, r.orders.single().json()["user"]!!.jsonPrimitive.content, "the account the question named")
            assertNull(model.current.confirm)
            model.close()
        }
    }

    /** The wallet and Perks open the screens with the own name: that is no purchase for somebody else. */
    @Test
    fun aPurchaseForOneselfIsNotAskedAbout() = runTest {
        for (username in listOf("", alice)) {
            val r = rig()
            val model = screen(r, StoreScreenKind.POINTS, username = username)
            model.buy("999points")
            testScheduler.advanceUntilIdle()
            assertNull(model.current.confirm, username)
            assertEquals(alice, r.orders.single().json()["user"]!!.jsonPrimitive.content)
            model.close()
        }
    }

    @Test
    fun signedOutOnlyAPaidAccountCanBeBought() = runTest {
        val r = rig(signedIn = null)
        val model = screen(r, StoreScreenKind.POINTS)
        model.buy("999points")
        testScheduler.advanceUntilIdle()
        assertEquals(StoreAlert(PurchaseCopy.NOT_LOGGED_IN, PurchaseCopy.NOT_LOGGED_IN_DESC), model.current.alert)
        assertTrue(r.store.sheets.isEmpty())
        model.close()
    }

    @Test
    fun aPaidAccountIsOrderedWithItsDetailsAndRecoveredWithThem() = runTest {
        val r = rig(signedIn = null)
        r.env.signupPrefill = SignupPrefill("newbie.one", "new@example.com", bob, purchaseOnly = true)
        val register = r.env.registerModel("")
        testScheduler.advanceUntilIdle()
        assertTrue(register.current.optionsOpen, "a purchase link opens the paid options")
        assertTrue(register.current.purchaseOnly)
        assertEquals("Buy Account - $9.99", register.current.paidButton)
        // the sheet completes, the order fails and the app dies: the details survive for the next start
        answers = mutableListOf(HttpResult(500, ""))
        register.buyAccount()
        testScheduler.advanceUntilIdle()
        assertTrue(register.current.alert!!.body.startsWith(PurchaseCopy.REGISTER_FAIL))
        assertFalse(register.current.isRegistering)
        val first = r.orders.first().json()
        assertEquals("ecency", first["user"]!!.jsonPrimitive.content, "signed out: RN's 'ecency'")
        assertEquals(Json.parseToJsonElement("""{"username":"newbie.one","email":"new@example.com","referral":"spike-bob"}"""), first["meta"])
        assertNull(first["code"], "signed out: no code")
        assertEquals(PurchaseCopy.CLAIM_ACCOUNT, register.current.paidButton)

        answers = mutableListOf(HttpResult(201, "{}"))
        val held = r.store.held.toList()
        register.close()
        val again = rig(prefs = r.env.prefs, start = false)
        again.store.held += held
        again.env.purchases.start()
        testScheduler.advanceUntilIdle()
        assertEquals(Json.parseToJsonElement("""{"username":"newbie.one","email":"new@example.com","referral":"spike-bob"}"""), again.orders.single().json()["meta"])
        assertEquals(alice, again.orders.single().json()["user"]!!.jsonPrimitive.content)
        assertEquals(1, again.store.finished.size)
        assertNull(again.env.prefs.getString(PurchaseService.Intents.KEY))
    }

    /** Owner (2026-11-27): a purchase link with a taken name opened the paid card, and the buyer paid for a name the chain had. */
    @Test
    fun aPurchaseLinkWithATakenNameNeverOpensThePaidCard() = runTest {
        val r = rig(signedIn = null)
        r.env.signupPrefill = SignupPrefill(bob, "new@example.com", "", purchaseOnly = true)
        val register = r.env.registerModel("")
        testScheduler.advanceUntilIdle()
        assertFalse(register.current.optionsOpen, "no paid card for a taken name")
        assertEquals(RegisterCopy.USERNAME_EXISTS, register.current.usernameError)
        assertTrue(r.store.sheets.isEmpty(), "nothing charged")
        register.close()
    }

    /** Review: a name typed away and back within the debounce must not open the card on the field's stale "valid". */
    @Test
    fun aPurchaseLinksNameTypedAwayAndBackIsCheckedBeforeTheCard() = runTest {
        val r = rig(signedIn = null)
        r.env.signupPrefill = SignupPrefill(bob, "new@example.com", "", purchaseOnly = true)
        val register = r.env.registerModel("")
        testScheduler.advanceTimeBy(100) // the link's wait has begun on the first check, still in its debounce
        register.setUsername("x")
        register.setUsername(bob)
        testScheduler.advanceUntilIdle()
        assertFalse(register.current.optionsOpen, "the taken name was never judged free")
        register.close()
    }

    /** Review: a node answering anything but a list for `lookup_accounts` is no answer, never "free". */
    @Test
    fun aMalformedLookupAnswerIsNoAnswer() = runTest {
        val r = rig(signedIn = null)
        r.env.signupPrefill = SignupPrefill("newbie.one", "new@example.com", "", purchaseOnly = true)
        val register = r.env.registerModel("")
        testScheduler.advanceUntilIdle()
        assertTrue(register.current.optionsOpen)
        lookupResult = "null"
        register.buyAccount()
        testScheduler.advanceUntilIdle()
        assertTrue(r.store.sheets.isEmpty(), "an unchecked name is never charged")
        assertFalse(register.current.isRegistering)
        register.close()
    }

    /**
     * PR review: an earlier paid account purchase found after the link's name check ended (the store is read at start,
     * asynchronously) still opens the card, so "Claim Paid Account" can be reached for a name that now exists.
     */
    @Test
    fun anEarlierPurchaseFoundAfterTheNameCheckOpensTheClaimCard() = runTest {
        val r = rig(signedIn = null, start = false)
        r.env.signupPrefill = SignupPrefill(bob, "new@example.com", "", purchaseOnly = true)
        val register = r.env.registerModel("")
        testScheduler.advanceUntilIdle()
        assertFalse(register.current.optionsOpen, "a taken name, nothing waiting yet")
        answers = mutableListOf(HttpResult(500, "")) // Ecency does not take it yet: it stays unfinished
        PurchaseService.Intents.save(r.env.prefs, PurchaseSkus.ACCOUNT, PurchaseTarget(meta = com.ecency.core.api.ecency.AccountOrderMeta(bob, "new@example.com", "")), r.app.now)
        r.store.held += r.store.paid(PurchaseSkus.ACCOUNT)
        r.env.purchases.start()
        testScheduler.advanceUntilIdle()
        assertTrue(register.current.optionsOpen, "the claim card opens once the earlier purchase is known")
        assertEquals(PurchaseCopy.CLAIM_ACCOUNT, register.current.paidButton)
        // closed by the reader, it stays closed when the purchase state changes for something else
        register.closeOptions()
        val before = r.env.purchases.current
        r.env.purchases.buy("999points", PurchaseTarget())
        assertTrue(r.env.purchases.current != before, "the state did change")
        testScheduler.advanceUntilIdle()
        assertFalse(register.current.optionsOpen, "a closed card is not reopened by a later state change")
        register.close()
    }

    /**
     * PR review: "Claim Paid Account" is claim only. When the store no longer holds the earlier purchase to deliver (taken
     * meanwhile, or the state was stale), the tap goes the checked way: a taken name is never charged.
     */
    @Test
    fun aClaimWithNothingLeftToClaimTakesTheCheckedWay() = runTest {
        val r = rig(signedIn = null, start = false)
        r.env.signupPrefill = SignupPrefill(bob, "new@example.com", "", purchaseOnly = true)
        val register = r.env.registerModel("")
        answers = mutableListOf(HttpResult(500, ""))
        PurchaseService.Intents.save(r.env.prefs, PurchaseSkus.ACCOUNT, PurchaseTarget(meta = com.ecency.core.api.ecency.AccountOrderMeta(bob, "new@example.com", "")), r.app.now)
        val paid = r.store.paid(PurchaseSkus.ACCOUNT)
        r.store.held += paid
        r.env.purchases.start()
        testScheduler.advanceUntilIdle()
        assertEquals(PurchaseCopy.CLAIM_ACCOUNT, register.current.paidButton)
        // Ecency took it meanwhile (another device's resend): only its finish is missing, so nothing is left to claim
        PurchaseService.Marks.accept(r.env.prefs, r.env.purchases.orderKey(paid))
        val sheetsBefore = r.store.sheets.size
        register.buyAccount()
        testScheduler.advanceUntilIdle()
        assertEquals(sheetsBefore, r.store.sheets.size, "no new purchase for a taken name")
        assertEquals(RegisterCopy.USERNAME_EXISTS, register.current.alert?.body)
        assertFalse(register.current.isRegistering)
        register.close()
    }

    @Test
    fun aClaimOnlyBuyNeverOpensTheStore() = runTest {
        val r = rig(signedIn = null)
        val outcomes = mutableListOf<PurchaseOutcome>()
        val job = launch { r.env.purchases.outcomes.collect { outcomes += it } }
        testScheduler.runCurrent()
        r.env.purchases.buy(PurchaseSkus.ACCOUNT, PurchaseTarget(meta = com.ecency.core.api.ecency.AccountOrderMeta("newbie.one", "a@b.co", "")), claimOnly = true)
        testScheduler.advanceUntilIdle()
        assertTrue(r.store.sheets.isEmpty())
        assertEquals(listOf<PurchaseOutcome>(PurchaseOutcome.NothingToClaim(PurchaseSkus.ACCOUNT, true)), outcomes)
        assertFalse(PurchaseSkus.ACCOUNT in r.env.purchases.current.busy)
        job.cancel()
    }

    /**
     * #3751: a buy tapped while its product is busy (a foreground recovery still sends an earlier purchase of it) is
     * dropped by [PurchaseService.buy] and no outcome comes for it: the paid card's spinner ends at once and the card
     * can be closed. No store sheet opens and no order is sent for the tap.
     */
    @Test
    fun aClaimTappedWhileARecoveryHoldsThePaidAccountEndsItsSpinner() = runTest {
        val r = rig(signedIn = null)
        r.env.signupPrefill = SignupPrefill("newbie.one", "new@example.com", "", purchaseOnly = true)
        val register = r.env.registerModel("")
        testScheduler.advanceUntilIdle()
        answers = mutableListOf(HttpResult(500, ""))
        register.buyAccount()
        testScheduler.advanceUntilIdle()
        assertEquals(PurchaseCopy.CLAIM_ACCOUNT, register.current.paidButton)
        register.dismissAlert()
        answers = mutableListOf(HttpResult(201, "{}"))
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        r.app.authBackend.gate = { req -> if (req.url.endsWith("purchase-order")) release.await() }
        r.app.now += PurchaseService.FOREGROUND_RECOVERY_MILLIS
        r.env.purchases.onForeground()
        testScheduler.runCurrent()
        assertTrue(PurchaseSkus.ACCOUNT in r.env.purchases.current.busy, "the recovery holds the paid account")
        val sheets = r.store.sheets.size
        val orders = r.orders.size
        register.buyAccount()
        testScheduler.runCurrent()
        assertFalse(register.current.isRegistering, "no outcome comes for a dropped buy: no spinner left")
        assertEquals(PurchaseCopy.PROCESSING, register.current.alert?.body)
        register.dismissAlert()
        register.closeOptions()
        assertFalse(register.current.optionsOpen, "the card can be closed")
        assertEquals(sheets, r.store.sheets.size, "no store sheet")
        assertEquals(orders, r.orders.size, "no order for the tap")
        release.complete(Unit)
        testScheduler.advanceUntilIdle()
        register.close()
    }

    /** #3751: the product turns busy while the paid card asks the chain for the name (the checked way). */
    @Test
    fun aBuyWhoseProductTurnedBusyDuringTheNameCheckEndsItsSpinner() = runTest {
        val r = rig(signedIn = null)
        r.env.signupPrefill = SignupPrefill("newbie.one", "new@example.com", "", purchaseOnly = true)
        val register = r.env.registerModel("")
        testScheduler.advanceUntilIdle()
        assertTrue(register.current.optionsOpen)
        // another buy of the paid account holds it busy, its sheet still open, while the chain answers this tap's check
        r.store.onSheet = {}
        onLookup = { r.env.purchases.buy(PurchaseSkus.ACCOUNT, PurchaseTarget(meta = com.ecency.core.api.ecency.AccountOrderMeta("newbie.two", "two@example.com", ""))) }
        register.buyAccount()
        testScheduler.runCurrent()
        onLookup = null
        assertTrue(PurchaseSkus.ACCOUNT in r.env.purchases.current.busy)
        assertEquals(listOf(PurchaseSkus.ACCOUNT), r.store.sheets, "only the other buy's sheet")
        assertFalse(register.current.isRegistering, "no outcome comes for a dropped buy: no spinner left")
        register.dismissAlert()
        register.closeOptions()
        assertFalse(register.current.optionsOpen, "the card can be closed")
        assertTrue(r.orders.isEmpty())
        register.close()
    }

    /**
     * #3751: the other buy callers see a dropped call: [PurchaseService.buy] answers false, and the store screen and
     * Pro draw their spinner from [PurchaseServiceState.busy], which ends with the recovery's own outcome.
     */
    @Test
    fun aPackTappedWhileARecoveryHoldsItIsToldDroppedAndTheSpinnerFollowsTheRecovery() = runTest {
        val r = rig()
        val model = screen(r, StoreScreenKind.POINTS)
        answers = mutableListOf(HttpResult(201, "{}"))
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        r.app.authBackend.gate = { req -> if (req.url.endsWith("purchase-order")) release.await() }
        r.store.held += r.store.paid("999points")
        r.app.now += PurchaseService.FOREGROUND_RECOVERY_MILLIS
        r.env.purchases.onForeground()
        testScheduler.runCurrent()
        assertTrue(model.current.processing, "busy shows as processing")
        model.buy("999points")
        assertFalse(r.env.purchases.buy("999points", PurchaseTarget(user = alice)), "a dropped buy says so")
        assertTrue(r.env.purchases.buy("099points", PurchaseTarget(user = alice)), "a buy that starts says so")
        testScheduler.runCurrent()
        assertEquals(listOf("099points"), r.store.sheets, "no sheet for the busy pack")
        release.complete(Unit)
        testScheduler.runCurrent()
        assertFalse(model.current.processing, "the spinner ends with the recovery")
        model.close()
    }

    /** PR review: a card the reader closed while the name check ran stays closed when that check ends. */
    @Test
    fun aClaimCardClosedDuringTheNameCheckStaysClosed() = runTest {
        val r = rig(signedIn = null, start = false)
        answers = mutableListOf(HttpResult(500, ""))
        PurchaseService.Intents.save(r.env.prefs, PurchaseSkus.ACCOUNT, PurchaseTarget(meta = com.ecency.core.api.ecency.AccountOrderMeta(bob, "new@example.com", "")), r.app.now)
        r.store.held += r.store.paid(PurchaseSkus.ACCOUNT)
        r.env.purchases.start()
        testScheduler.runCurrent()
        r.env.signupPrefill = SignupPrefill(bob, "new@example.com", "", purchaseOnly = true)
        val register = r.env.registerModel("")
        testScheduler.advanceTimeBy(100) // the earlier purchase is known; the name check is still in its debounce
        testScheduler.runCurrent()
        assertTrue(register.current.optionsOpen, "opened for the claim")
        register.closeOptions()
        testScheduler.advanceUntilIdle()
        assertFalse(register.current.optionsOpen, "the name check's end does not reopen it")
        register.close()
    }

    /** PR review: a list whose entries are not all names is no answer either (`[null]` is not "nobody has it"). */
    @Test
    fun aLookupListWithMalformedEntriesIsNoAnswer() = runTest {
        val r = rig(signedIn = null)
        r.env.signupPrefill = SignupPrefill("newbie.one", "new@example.com", "", purchaseOnly = true)
        val register = r.env.registerModel("")
        testScheduler.advanceUntilIdle()
        assertTrue(register.current.optionsOpen)
        lookupResult = "[null]"
        register.buyAccount()
        testScheduler.advanceUntilIdle()
        assertTrue(r.store.sheets.isEmpty(), "an unchecked name is never charged")
        register.close()
    }

    /** PR review: the link's deferred opening never reopens a card the reader already opened (its spinner would reset). */
    @Test
    fun theLinksDeferredOpeningLeavesAnOpenCardAlone() = runTest {
        val r = rig(signedIn = null)
        r.env.signupPrefill = SignupPrefill("newbie.one", "new@example.com", "", purchaseOnly = true)
        val register = r.env.registerModel("")
        register.continueToOptions() // Continue is enabled before the first check ends
        testScheduler.runCurrent()
        assertTrue(register.current.optionsOpen)
        val session = register.current.captchaKey
        testScheduler.advanceUntilIdle() // the link's own check ends with the card already open
        assertEquals(session, register.current.captchaKey, "the open card was not opened again (a new session resets it)")
        register.close()
    }

    /**
     * Review: "Claim Paid Account" finishes a purchase already paid for. Its account may exist by now (created, the
     * answer lost), so the chain check must not stop it.
     */
    @Test
    fun claimingAnEarlierPaidAccountIsNotStoppedByItsOwnName() = runTest {
        val r = rig(signedIn = null)
        r.env.signupPrefill = SignupPrefill("newbie.one", "new@example.com", "", purchaseOnly = true)
        val register = r.env.registerModel("")
        testScheduler.advanceUntilIdle()
        answers = mutableListOf(HttpResult(500, ""))
        register.buyAccount()
        testScheduler.advanceUntilIdle()
        assertEquals(PurchaseCopy.CLAIM_ACCOUNT, register.current.paidButton)
        register.dismissAlert()
        chainNames += "newbie.one" // Ecency created it; the app never heard
        answers = mutableListOf(HttpResult(201, "{}"))
        val ordersBefore = r.orders.size
        register.buyAccount()
        testScheduler.advanceUntilIdle()
        assertEquals(ordersBefore + 1, r.orders.size, "the earlier purchase is sent again")
        assertEquals(1, r.store.sheets.size, "and never charged twice")
        register.close()
    }

    /** The name is asked of the chain again right before the store sheet: someone may have taken it meanwhile. */
    @Test
    fun aNameTakenBeforeTheBuyIsNotCharged() = runTest {
        val r = rig(signedIn = null)
        r.env.signupPrefill = SignupPrefill("newbie.one", "new@example.com", "", purchaseOnly = true)
        val register = r.env.registerModel("")
        testScheduler.advanceUntilIdle()
        assertTrue(register.current.optionsOpen)
        chainNames += "newbie.one" // registered elsewhere while the card was open
        register.buyAccount()
        testScheduler.advanceUntilIdle()
        assertTrue(r.store.sheets.isEmpty(), "no store sheet for a taken name")
        assertEquals(RegisterCopy.USERNAME_EXISTS, register.current.alert?.body)
        assertFalse(register.current.isRegistering)
        assertTrue(r.orders.isEmpty())
        register.close()
    }

    @Test
    fun withoutTheChainsAnswerTheBuyDoesNotStart() = runTest {
        val r = rig(signedIn = null)
        r.env.signupPrefill = SignupPrefill("newbie.one", "new@example.com", "", purchaseOnly = true)
        val register = r.env.registerModel("")
        testScheduler.advanceUntilIdle()
        assertTrue(register.current.optionsOpen)
        lookupDown = true
        register.buyAccount()
        testScheduler.advanceUntilIdle()
        assertTrue(r.store.sheets.isEmpty(), "an unchecked name is never charged")
        assertFalse(register.current.isRegistering)
        assertNotNull(register.current.alert)
        lookupDown = false
        register.dismissAlert()
        register.buyAccount()
        testScheduler.advanceUntilIdle()
        assertEquals(1, r.store.sheets.size, "with the chain's answer back, the buy goes on")
        register.close()
    }

    @Test
    fun aSecondNamesBuyCompletesTheFirstNamesPaidAccountAndLeavesNoSpinner() = runTest {
        val r = rig(signedIn = null)
        r.env.signupPrefill = SignupPrefill("newbie.one", "new@example.com", "", purchaseOnly = true)
        val first = r.env.registerModel("")
        testScheduler.advanceUntilIdle()
        answers = mutableListOf(HttpResult(500, ""))
        first.buyAccount()
        testScheduler.advanceUntilIdle()
        assertFalse(first.current.isRegistering)
        first.close()

        answers = mutableListOf(HttpResult(201, "{}"))
        r.env.signupPrefill = SignupPrefill("newbie.two", "two@example.com", "", purchaseOnly = true)
        val second = r.env.registerModel("")
        testScheduler.advanceUntilIdle()
        assertTrue(second.current.optionsOpen)
        second.buyAccount()
        testScheduler.advanceUntilIdle()
        assertEquals(PurchaseCopy.earlierPurchase("newbie.one"), second.current.alert?.body)
        assertFalse(second.current.isRegistering, "no follow-up comes for the other name: no spinner left")
        assertFalse(second.current.isRegistered, "newbie.two was not registered")
        assertEquals(1, r.store.sheets.size, "no second sheet")
        val last = r.orders.last().json()
        assertEquals("ecency", last["user"]!!.jsonPrimitive.content)
        assertEquals("newbie.one", last["meta"]!!.jsonObject["username"]!!.jsonPrimitive.content)
        second.close()
    }

    @Test
    fun aPaidAccountWithoutItsDetailsOrWithABadNameIsNeverOrdered() = runTest {
        val r = rig()
        r.store.held += r.store.paid(PurchaseSkus.ACCOUNT)
        r.env.purchases.recover()
        testScheduler.advanceUntilIdle()
        assertTrue(r.orders.isEmpty(), "no saved details: left for the register screen (RN)")
        assertTrue(r.store.finished.isEmpty())

        PurchaseService.Intents.save(r.env.prefs, PurchaseSkus.ACCOUNT, PurchaseTarget(meta = com.ecency.core.api.ecency.AccountOrderMeta("ab", "a@b.co", "")), r.app.now)
        r.env.purchases.recover()
        testScheduler.advanceUntilIdle()
        assertTrue(r.orders.isEmpty(), "a name the chain rejects is never ordered")

        // the register screen refuses before the sheet opens
        r.env.signupPrefill = SignupPrefill("ab", "a@b.co", "")
        val register = r.env.registerModel("")
        register.setUsername("ab")
        register.setEmail("a@b.co")
        testScheduler.advanceUntilIdle()
        assertFalse(register.current.optionsOpen)
        register.close()
    }

    @Test
    fun aStoreErrorOfThePaidAccountDropsItsDetailsButNoOtherProductsTarget() = runTest {
        val r = rig()
        PurchaseService.Intents.save(r.env.prefs, PurchaseSkus.ACCOUNT, PurchaseTarget(meta = com.ecency.core.api.ecency.AccountOrderMeta("newbie.one", "a@b.co", "")), r.app.now)
        PurchaseService.Intents.save(r.env.prefs, "999points", PurchaseTarget(bob), r.app.now)
        r.store.storeListener!!.onError(StoreError(StoreError.SERVICE_ERROR, "x", "999points"))
        testScheduler.advanceUntilIdle()
        assertEquals(2, PurchaseService.Intents.all(r.env.prefs).size)
        // a transient failure says nothing about the payment: the details stay for a purchase that may still arrive
        r.store.storeListener!!.onError(StoreError(StoreError.NETWORK_ERROR, "x", PurchaseSkus.ACCOUNT))
        r.store.storeListener!!.onError(StoreError(StoreError.SERVICE_ERROR, "y", PurchaseSkus.ACCOUNT))
        testScheduler.advanceUntilIdle()
        assertEquals(2, PurchaseService.Intents.all(r.env.prefs).size)
        r.store.storeListener!!.onError(StoreError(StoreError.ITEM_UNAVAILABLE, "z", PurchaseSkus.ACCOUNT))
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("999points"), PurchaseService.Intents.all(r.env.prefs).map { it.productId })
    }

    @Test
    fun theSpinGameReadsItsStatusAgainWhenAPackArrives() = runTest {
        val r = rig()
        var statusCalls = 0
        val rest = r.app.authBackend.rest
        r.app.authBackend.rest = { req ->
            if (req.url.endsWith("/private-api/get-game")) {
                statusCalls++
                HttpResult(200, """{"status":18,"remaining":0,"next_date":"2026-10-22T00:00:00Z"}""")
            } else {
                rest?.invoke(req)
            }
        }
        val spin = r.env.spinGameModel()
        spin.start()
        testScheduler.advanceUntilIdle()
        assertEquals(1, statusCalls)
        assertTrue(spin.current.showProducts)
        val pack = screen(r, StoreScreenKind.SPINS)
        pack.buy(PurchaseSkus.SPINS)
        testScheduler.advanceTimeBy(2_001)
        assertEquals(2, statusCalls, "RN fetchData={statusCheck}, once the spins can be there")
        spin.close()
        pack.close()
    }

    /** Ecency delivers these from a queue, some seconds after the payment: the buyer gets a word at once. */
    @Test
    fun aPaidSpinPackOrBoostSaysSo() = runTest {
        for ((kind, product) in listOf(StoreScreenKind.SPINS to PurchaseSkus.SPINS, StoreScreenKind.ACCOUNT_BOOST to PurchaseSkus.BOOST)) {
            val r = rig()
            val model = screen(r, kind)
            model.buy(product)
            testScheduler.runCurrent()
            assertEquals(listOf(product), r.store.sheets)
            assertEquals("Purchase successful. It will show up shortly.", r.env.ui.current.toast?.text)
            model.close()
        }
    }

    @Test
    fun aWipeRemovesTheSavedTargetsAndMarks() = runTest {
        val r = rig()
        PurchaseService.Intents.save(r.env.prefs, "999points", PurchaseTarget(bob), r.app.now)
        PurchaseService.Marks.accept(r.env.prefs, "abc")
        AccountPrefs.clear(r.env.prefs)
        assertTrue(r.env.prefs.keys().none { it.startsWith("purchases.") })
    }

    @Test
    fun theOrderBodyAndItsTextsNeverPrintTheReceipt() {
        val order = com.ecency.core.api.ecency.PurchaseOrder("play_store", "999points", "secret-token", "alice", com.ecency.core.api.ecency.AccountOrderMeta("n", "e@x.co", ""))
        assertFalse("secret-token" in order.toString())
        assertFalse("e@x.co" in order.toString())
        assertFalse("secret-token" in StorePurchase("p", "secret-token", StorePurchaseState.PURCHASED).toString())
        assertEquals(32, PurchaseService.receiptHash("secret-token").length)
    }
}
