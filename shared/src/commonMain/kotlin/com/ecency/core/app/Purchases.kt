package com.ecency.core.app

import kotlinx.coroutines.sync.withLock
import com.ecency.core.api.EcencyHttpException
import com.ecency.core.api.EcencyTimeoutException
import com.ecency.core.api.ecency.AccountOrderMeta
import com.ecency.core.api.ecency.PurchaseApi
import com.ecency.core.api.ecency.PurchaseOrder
import com.ecency.core.api.ecency.ReceiptHeldException
import com.ecency.core.api.json.SafeJson
import com.ecency.core.api.model.arr
import com.ecency.core.api.model.long
import com.ecency.core.api.model.obj
import com.ecency.core.api.model.str
import com.ecency.core.l10n.L
import com.ecency.core.l10n.LocaleFormat
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.resume
import kotlin.math.abs

/** RN's store products (boostScreen, accountBoostScreen, spinGameScreen, registerAccountModal ITEM_SKUS). */
object PurchaseSkus {
    val POINTS = listOf("099points", "199points", "499points", "999points", "4999points", "9999points")
    const val BOOST = "999boosts"
    const val SPINS = "499spins"
    const val ACCOUNT = "999accounts"

    /**
     * Ecency Pro for 12 months (web `PRO_SKU`, issue #3555): a Play one-time product consumed after delivery like the
     * others, on the App Store a Non-Renewing Subscription or a Consumable (both are finished after delivery). Buying
     * again while a member extends by 12 months (Ecency's Pro fulfilment).
     */
    const val PRO = "1999pro"

    /** RN `FREE_ESTM`: the last Get Points row, which opens the spin game. Not a store product. */
    const val FREE_POINTS = "freePoints"

    /** RN productItemLine `DEALS`. */
    val DEALS: Map<String, String> get() = mapOf("9999points" to L.native.purchases.dealBest, "4999points" to L.native.purchases.dealPopular)

    /** RN accountBoostScreen `ACCOUNT_BOOST_VESTS`: the delegation a boost gives, shown in HP. */
    const val ACCOUNT_BOOST_VESTS = 553_311.0

    val ALL: List<String> = POINTS + listOf(BOOST, SPINS, ACCOUNT, PRO)

    /** RN `_getTitle`: "FREE POINTS" stays, anything else is its digits and " POINTS". */
    fun title(storeTitle: String): String {
        val upper = storeTitle.uppercase()
        if (upper == "FREE POINTS") return upper
        return L.native.purchases.pointsTitle(points = upper.filter { it in '0'..'9' })
    }

    /** RN `_getItems`: `sort((a, b) => parseFloat(a.price) - parseFloat(b.price)).reverse()`; an unreadable price sorts last. */
    fun sortByPriceDescending(products: List<StoreProduct>): List<StoreProduct> =
        products.sortedWith(compareBy<StoreProduct> { it.price.toDoubleOrNull() == null }.thenByDescending { it.price.toDoubleOrNull() ?: 0.0 })

    /** Boost+ in HP with one decimal (RN `vestsToHp(...).toFixed(1)`). */
    fun boostHp(hivePerMVests: Double): String = LocaleFormat.toFixed(ACCOUNT_BOOST_VESTS / 1e6 * hivePerMVests, 1)
}

/** RN en-US `boost.*`, `buy_account.*`, the purchase alerts, and the few texts this app adds (no RN copy exists). */
object PurchaseCopy {
    val POINTS_TITLE: String get() = L.boost.title
    val BOOST_TITLE: String get() = L.boost.account.title
    val BOOST_DESC: String get() = L.boost.account.desc
    val POINTS_SUCCESS: String get() = L.boost.pointsPurchaseSuccess
    fun pointsFailed(message: String) = L.boost.pointsPurchaseFailMsg(message = message)
    fun confirmTitle(username: String) = L.boost.confirmPurchase(username = username)
    fun confirmBody(points: String, username: String, price: String) = L.boost.confirmPurchaseSummary(points = points, username = username, price = price)
    fun boostRow(hp: String) = L.native.purchase.boostRow(hp = hp)
    val BUY_ACCOUNT: String get() = L.buyAccount.title
    fun buyAccount(price: String) = L.buyAccount.btnRegister(price = price)
    val CLAIM_ACCOUNT: String get() = L.buyAccount.claim
    val REGISTER_FAIL: String get() = L.register.registerFail
    val WARNING: String get() = L.alert.warning
    val FAIL: String get() = L.alert.fail
    val CANCEL: String get() = L.alert.cancel
    val CONFIRM: String get() = L.alert.confirm
    val CONNECTION_ISSUES: String get() = L.alert.connectionIssues
    val GOOGLE_PLAY_VERSION: String get() = L.alert.googlePlayVersion
    val NOT_LOGGED_IN: String get() = L.login.notLoggedinAlert
    val NOT_LOGGED_IN_DESC: String get() = L.login.notLoggedinAlertDesc
    val ACCOUNT_META_MISSING: String get() = L.native.purchase.accountMetaMissing

    val VERIFICATION_FAILED: String get() = L.native.ios.store.verificationFailed

    fun held(order: String) = L.native.purchase.held(order = order)

    fun earlierPurchase(target: String) = L.native.purchase.earlierPurchase(target = target)
    fun earlierPending(target: String) = L.native.purchase.earlierPending(target = target)

    // not RN: RN shows a pending payment as paid and a recorded order as a plain success
    val PENDING: String get() = L.native.purchase.pending
    val PROCESSING: String get() = L.native.purchase.processing
    val DELIVERED: String get() = L.native.purchase.delivered
}

/** A purchase Ecency holds for review (422 `receipt_held`): its order number, for support. */
data class HeldPurchase(val order: String, val productId: String)

/** A held purchase and the account on this device it is for (empty: shown to every account). */
internal data class HeldNotice(val held: HeldPurchase, val owner: String)

/** The lasting notice of a held purchase (issue #3612): Perks and Settings, until dismissed or released. */
object HeldPurchaseCopy {
    val TITLE: String get() = L.native.purchase.heldTitle
    fun message(order: String): String = PurchaseCopy.held(order)
    val CONTACT_SUPPORT: String get() = L.native.purchase.contactSupport
    val DISMISS: String get() = L.feature.spotlight.dismiss
    const val SUPPORT_EMAIL = "support@ecency.com"

    /** A mail to support naming the order (encoded as the feedback mail, RN sendEmail's qs). */
    fun supportMailto(order: String): String =
        "mailto:$SUPPORT_EMAIL?subject=" + SettingsOptions.qsEncode(L.native.purchase.heldSubject(order = order).removePrefix("\u200F"))
}

/** Who a purchase is for (RN: the screen's username param or the current account; for a paid account, the new account's details). */
data class PurchaseTarget(val user: String = "", val meta: AccountOrderMeta? = null)

/** What happened to a purchase, for the screens that started it ([fromBuy]) or for nobody (a recovered one). */
sealed interface PurchaseOutcome {
    val productId: String
    val fromBuy: Boolean

    /** Ecency accepted the order and the store purchase was finished. */
    data class Delivered(override val productId: String, override val fromBuy: Boolean) : PurchaseOutcome

    /** The store holds the payment as pending: nothing was posted. */
    data class Pending(override val productId: String, override val fromBuy: Boolean) : PurchaseOutcome

    /** The order's outcome is not known yet (no answer, or Ecency had it before): it is kept and asked again. */
    data class Processing(override val productId: String, override val fromBuy: Boolean) : PurchaseOutcome

    /** The order could not be placed; the purchase is kept for a later try. */
    data class Failed(override val productId: String, override val fromBuy: Boolean, val message: String) : PurchaseOutcome

    /**
     * The store still holds an earlier purchase of this product, saved for [target] (another account than this buy's):
     * it is completed for [target] first ([pending]: its payment is still pending, no new purchase opens).
     */
    data class Earlier(override val productId: String, override val fromBuy: Boolean, val target: String, val pending: Boolean) : PurchaseOutcome

    /** Ecency holds this receipt for review ([order]): kept unfinished, the user contacts support with the order number. */
    data class Held(override val productId: String, override val fromBuy: Boolean, val order: String) : PurchaseOutcome

    /** A claim-only buy found no earlier purchase to deliver: nothing was bought and no store sheet opened. */
    data class NothingToClaim(override val productId: String, override val fromBuy: Boolean) : PurchaseOutcome

    /** The store refused or the user cancelled ([report] says whether the user still has to hear about it). */
    data class StoreFailed(override val productId: String, override val fromBuy: Boolean, val error: StoreError, val report: IapReport) : PurchaseOutcome
}

data class PurchaseServiceState(
    val connected: Boolean = false,
    /** Products by id, as the store last answered. */
    val products: Map<String, StoreProduct> = emptyMap(),
    /** Products with a paid, unfinished purchase on the device (RN `unconsumedPurchases`). */
    val unfinished: Set<String> = emptySet(),
    /** Products whose payment the store holds as pending. */
    val pending: Set<String> = emptySet(),
    /** Products being bought or ordered right now (RN `isProcessing`). */
    val busy: Set<String> = emptySet(),
    /** Purchases Ecency holds for review, oldest first, until a resend is accepted or the notice was dismissed. */
    val heldOrders: List<HeldPurchase> = emptyList(),
)

/**
 * RN inAppPurchaseContainer as one app-wide service (RN mounts one per purchase screen): the store connection, the
 * product list, purchases, the Ecency order and the finish. One per app ([AppEnvironment.purchases]); each app sets
 * [AppEnvironment.store] and calls [start] at launch (StoreKit wants its transaction listener from the start) and
 * [onForeground] when the app comes back.
 *
 * The money rules:
 * - A purchase is finished (Play consume, StoreKit finish) only after Ecency accepted its order; a failed finish is
 *   not a failed purchase (it is retried at the next recovery).
 * - A pending payment is never posted and never shown as paid (RN posted Play's pending purchases).
 * - One receipt is never posted twice at once ([inFlight]), and every unfinished paid purchase is posted again at
 *   start, on foreground and after an account change until Ecency took it, so a paid purchase is never dropped.
 * - 409 means Ecency already holds an order for this receipt (it answers 503 for any other failed insert, and
 *   reopens a failed order of the same buyer with 201): the purchase is delivered and finished as on 201 (RN). This
 *   is how a purchase whose 201 was lost ends instead of being posted again forever.
 * - 422 `receipt_held` (Ecency holds the receipt for review): kept unfinished, the buyer is shown the order number to
 *   give support; found at recovery it is told once per order. Released, a later resend gets 409 and finishes it.
 *   Any other answer (400, another 422, 503, no answer) keeps the purchase unfinished for a later resend.
 * - An App Store transaction StoreKit could not verify is reported and ordered like any other with its signed
 *   transaction: Ecency's worker verifies it itself (a forged one ends FAIL with nothing granted). Like every purchase
 *   it is finished only on 201 or 409, never on the device's verdict.
 * - Who an order is for is saved before the store sheet opens (`purchases.intents`), so an interrupted purchase is
 *   delivered to the account it was bought for, not to whoever is signed in at the next start (RN), and a paid account
 *   keeps its username and e-mail (RN `pendingAccountPurchaseMeta`).
 */
class PurchaseService internal constructor(private val env: AppEnvironment) {
    private val mutableState = MutableStateFlow(PurchaseServiceState())
    val state: StateFlow<PurchaseServiceState> = mutableState.asStateFlow()
    val current: PurchaseServiceState get() = mutableState.value

    private val mutableOutcomes = MutableSharedFlow<PurchaseOutcome>(extraBufferCapacity = 32)
    val outcomes: SharedFlow<PurchaseOutcome> = mutableOutcomes.asSharedFlow()

    /**
     * Runs [read] for each Points pack delivered from now on, at once and [POINTS_CREDIT_LOOKS] later: Ecency credits a
     * pack from a queue, some seconds after it took the order.
     */
    internal suspend fun afterPointsBought(read: () -> Unit) =
        outcomes.filter { it is PurchaseOutcome.Delivered && it.productId in PurchaseSkus.POINTS }.collectLatest {
            read()
            POINTS_CREDIT_LOOKS.forEach { wait -> delay(wait); read() }
        }

    /** When Ecency took the last order of a 5 spins pack in this run (steady clock). */
    private var spinsPaidAt: Long? = null

    /** Whether it took one less than [millis] ago, by the phone's clock when an earlier run saw it: a spin game opened now looks for the spins too. */
    internal fun spinsPaidWithin(millis: Long): Boolean =
        (spinsPaidAt?.let { env.security.monotonicMillis() - it }
            ?: env.prefs.getString(Marks.SPINS_PAID)?.toLongOrNull()?.let { abs(env.nowMillis() - it) } ?: return false) < millis

    /** Swift: every outcome from now on, on the main thread. */
    fun watchOutcomes(onEach: (PurchaseOutcome) -> Unit): Closeable = Closeable(env.background.launch { outcomes.collect { onEach(it) } })

    /** Swift: the state now and every change, on the main thread. */
    fun watch(onEach: (PurchaseServiceState) -> Unit): Closeable = Closeable(env.background.launch { state.collect { onEach(it) } })

    val errors = IapErrors({ env.crashReporter }, { env.store.platform }, env.nowMillis)

    private val api by lazy { PurchaseApi(env.auth.http, env.accounts, env.auth.tokenHost) }

    /** Receipts being posted now, by [orderKey]. */
    private val inFlight = mutableSetOf<String>()

    /** Products whose store sheet this run opened and has not heard back from. */
    private val awaiting = mutableSetOf<String>()

    /** The purchases the store held at the last look, by token. */
    private var held: Map<String, StorePurchase> = emptyMap()

    /** Rechecks scheduled this run, by receipt hash (bounded by [MAX_RECHECKS]). */
    private val rechecks = mutableMapOf<String, Int>()

    private var started = false
    private var lastRecoveryMillis = 0L

    private val listener = object : StoreListener {
        override fun onPurchases(purchases: List<StorePurchase>) {
            env.background.launch { purchases.forEach { process(it, fromBuy = it.productId in awaiting) } }
        }

        override fun onError(error: StoreError) {
            env.background.launch { storeFailed(error, IapStage.PURCHASE) }
        }
    }

    /** At launch, after [AppEnvironment.store] is set: connect, listen, and post whatever an earlier run left. Main thread. */
    fun start() {
        if (started) return
        started = true
        // the notices of an earlier run, kept while the store or Ecency cannot be reached (#3612 review)
        heldKeys.putAll(Marks.heldNotices(env.prefs).filterValues { !Marks.heldDismissed(env.prefs, it.held.order) })
        publishHeld()
        // and the Pro purchases of an earlier run
        env.proPurchases.lookAgain()
        env.store.setListener(listener)
        env.background.launch {
            connect()
            recover()
        }
        env.background.launch {
            env.events.collect {
                // the notices shown are the signed-in account's
                if (it is AppEvent.SessionChanged) publishHeld()
                if (it is AppEvent.SessionChanged && it.username != null) recover()
                // a wipe removed the saved notices: the ones in memory go too, and are not saved again
                if (it is AppEvent.DataWiped) {
                    heldKeys.clear()
                    publishHeld()
                    env.proPurchases.forget()
                }
            }
        }
    }

    /** The app came back: purchases that completed meanwhile (a settled pending payment) are delivered. Main thread. */
    fun onForeground() {
        if (!started) return
        env.proPurchases.lookAgain()
        if (env.nowMillis() - lastRecoveryMillis < FOREGROUND_RECOVERY_MILLIS) return
        env.background.launch { recover() }
    }

    /** The user closed the notice of the held order [order]: only a notice this account is shown. Main thread. */
    fun dismissHeld(order: String) {
        if (heldKeys.values.none { it.held.order == order && shownNow(it) }) return
        Marks.dismissHeld(env.prefs, order)
        heldKeys.entries.removeAll { it.value.held.order == order }
        publishHeld()
    }

    /**
     * Held purchases by [orderKey] (one order each), in the order they were found, with the account each is for: an
     * account on this device the order credits, or none (a new account's purchase, a gift), shown to every account.
     */
    private val heldKeys = linkedMapOf<String, HeldNotice>()

    private fun shownNow(n: HeldNotice) = n.owner.isEmpty() || n.owner == env.session.current.username

    private fun publishHeld() {
        val list = heldKeys.values.filter { shownNow(it) }.map { it.held }.distinctBy { it.order }
        if (list != current.heldOrders) mutableState.update { it.copy(heldOrders = list) }
        Marks.saveHeldNotices(env.prefs, heldKeys)
    }

    private fun clearHeld(key: String) {
        if (heldKeys.remove(key) != null) publishHeld()
    }

    /** One connect at a time: Play refuses a second `startConnection` while one runs (#3703 review). */
    private val connecting = kotlinx.coroutines.sync.Mutex()

    /** RN `initConnection`; null when connected. */
    internal suspend fun connect(): StoreError? = connecting.withLock {
        if (current.connected) return@withLock null
        val error = callStore<Unit> { done -> env.store.connect { e -> done(if (e == null) Unit else null, e) } }.second
        if (error == null) mutableState.update { it.copy(connected = true) } else errors.report(error, IapStage.INIT)
        error
    }

    /**
     * RN `_getItems` for [ids]: the store's products (RN alerts "connection issues" when it fails, so the error is
     * returned for the screen to show).
     */
    suspend fun products(ids: List<String>): Pair<List<StoreProduct>, StoreError?> {
        connect()?.let { return emptyList<StoreProduct>() to it }
        val (list, error) = connected<List<StoreProduct>> { done -> env.store.products(ids, done) }
        if (error != null) {
            errors.report(error, IapStage.PRODUCTS)
            return emptyList<StoreProduct>() to error
        }
        // only products the store sells: Play's placeholders for unknown ids have no price
        val sold = list.orEmpty().filter { it.productId in ids && it.localizedPrice.isNotEmpty() }
        mutableState.update { s -> s.copy(products = s.products + sold.associateBy { it.productId }) }
        return sold to null
    }

    /**
     * RN `_buyItem` for a store product. An earlier purchase of [productId] the store still holds goes first and keeps
     * the target it was saved with (it was paid for that account): a paid one is delivered to it instead of buying
     * again (RN), a pending one blocks a second purchase; the user is told when that target is another account. Only
     * without an earlier purchase (or one with no saved target) is [target] saved, before the store sheet opens. The
     * outcome arrives on [outcomes]. Main thread. [claimOnly] never opens the store: with no earlier purchase to deliver
     * it ends with [PurchaseOutcome.NothingToClaim] (the paid account's "Claim", which skipped the name check).
     * Returns false, with no outcome to come, when the call is dropped: an unknown product, or one already [busy][PurchaseServiceState.busy]
     * (another buy, or a recovery sending an earlier purchase of it); a caller holding a spinner for the outcome ends it (#3751).
     */
    fun buy(productId: String, target: PurchaseTarget, claimOnly: Boolean = false): Boolean {
        if (productId !in PurchaseSkus.ALL || productId in current.busy) return false
        mutableState.update { it.copy(busy = it.busy + productId) }
        env.background.launch {
            connect()?.let { e ->
                storeFailed(e.copy(productId = productId), IapStage.INIT, fromBuy = true)
                return@launch
            }
            val held = held.values.filter { it.productId == productId && it.state != StorePurchaseState.REVOKED }
            // one Ecency already took (only its finish is missing, or the store handed it back re-signed) is no earlier
            // purchase: it is finished quietly and this buy goes on
            held.filter { isAccepted(it) }.forEach { process(it, fromBuy = false) }
            mutableState.update { it.copy(busy = it.busy + productId) }
            val earlier = held.firstOrNull { !isAccepted(it) }
            // claim only: without an earlier purchase to deliver nothing is bought, no sheet, nothing saved (PR review)
            if (claimOnly && earlier == null) return@launch emit(PurchaseOutcome.NothingToClaim(productId, true))
            val saved = earlier?.let { Intents.find(env.prefs, productId, orderKey(it)) }
            val buyer = target.user.ifEmpty { env.session.current.username.orEmpty() }
            // no account (a paid account bought signed out): no token
            val token = if (buyer.isEmpty()) "" else accountToken(buyer)
            val earlierToken = earlier?.accountToken?.lowercase().orEmpty()
            // an earlier purchase carrying another account's token is that account's: this buy's target is not its own
            val othersToken = productId != PurchaseSkus.ACCOUNT && earlierToken.isNotEmpty() && earlierToken != token
            if (saved == null && !othersToken) Intents.save(env.prefs, productId, target, env.nowMillis())
            awaiting += productId
            if (earlier == null) {
                // the store holds no earlier Pro purchase: a pending one shown for the buyer is gone
                if (productId == PurchaseSkus.PRO && buyer.isNotEmpty()) env.proPurchases.dropPending(buyer)
                // not retried by itself: Play also reports a failed launch through its purchase listener, which would end
                // this buy while a retry runs; a dropped service is connected again by the next Buy (#3707 review)
                val (_, error) = callStore<Unit>(timeout = false) { done -> env.store.purchase(productId, token) { e -> done(if (e == null) Unit else null, e) } }
                if (error != null) storeFailed(error.copy(productId = error.productId ?: productId), IapStage.REQUEST, fromBuy = true)
                return@launch
            }
            // whom the earlier purchase goes to, as process() credits it (a paid account: its saved details)
            val other = if (productId == PurchaseSkus.ACCOUNT) {
                saved?.target?.takeIf { !it.sameAs(target) }?.label()
            } else {
                val credited = if (saved == null && earlierToken.isEmpty()) buyer else creditedUser(earlier)
                credited?.takeIf { !it.equals(buyer, ignoreCase = true) }
            }
            val pending = earlier.state == StorePurchaseState.PENDING
            if (pending && productId == PurchaseSkus.PRO) (other ?: buyer.ifEmpty { null })?.let { env.proPurchases.update(it, ProProgress.PENDING) }
            when {
                pending && other != null -> emit(PurchaseOutcome.Earlier(productId, true, other, pending = true))
                pending -> emit(PurchaseOutcome.Pending(productId, true))
                else -> {
                    if (other != null) mutableOutcomes.emit(PurchaseOutcome.Earlier(productId, true, other, pending = false))
                    // another account's purchase: this buyer is told (Earlier), its delivery is not this buy's success
                    process(earlier, fromBuy = other == null)
                }
            }
        }
        return true
    }

    /**
     * Ecency accepted [p] on this device. An earlier build marked App Store purchases by the hash of their signed
     * receipt: that mark still counts for the same receipt.
     */
    internal fun isAccepted(p: StorePurchase): Boolean =
        Marks.accepted(env.prefs, orderKey(p)) || (env.store.platform == APP_STORE && Marks.accepted(env.prefs, receiptHash(p.token)))

    /**
     * A purchase's identity on this device (the in-flight set, the accepted marks): the App Store transaction id, since
     * the same transaction can come back with another signed form; Play's purchase token otherwise.
     */
    internal fun orderKey(p: StorePurchase): String =
        if (env.store.platform == APP_STORE && p.ref.isNotEmpty()) receiptHash("tx:${p.ref}") else receiptHash(p.token)

    private fun PurchaseTarget.sameAs(o: PurchaseTarget) = user == o.user && meta?.username == o.meta?.username

    /** The account a saved target names: the paid account's name, else the user (empty: the signed-in account). */
    private fun PurchaseTarget.label(): String = meta?.username?.takeIf { it.isNotEmpty() } ?: user.ifEmpty { env.session.current.username.orEmpty() }

    /** RN `_consumeAvailablePurchases`: every purchase the store holds, processed again (outcomes are silent). */
    internal suspend fun recover() {
        lastRecoveryMillis = env.nowMillis()
        // who an interrupted purchase is credited to needs the accounts on the device (iOS starts purchases and
        // reports the foreground before the session has loaded)
        env.session.awaitLoaded()
        if (connect() != null) return
        val before = heldKeys.keys.toSet()
        val (list, error) = connected<List<StorePurchase>> { done -> env.store.purchases(done) }
        if (error != null) {
            errors.report(error, IapStage.RECOVER)
            return
        }
        val purchases = list.orEmpty()
        // StoreKit's Transaction.unfinished never lists an Ask to Buy request: its synthetic pending entry stays until
        // a transaction of that product shows up, or for [SYNTHETIC_PENDING_MILLIS] (Apple lets such requests lapse)
        val now = env.nowMillis()
        val waiting = held.values.filter { h ->
            h.isSyntheticPending && purchases.none { it.productId == h.productId } && now - h.purchasedAtMillis < SYNTHETIC_PENDING_MILLIS
        }
        held = (purchases + waiting).associateBy { orderKey(it) }
        // a notice whose purchase the store no longer holds (finished or refunded elsewhere) goes; only one listed
        // before this read began (a purchase held while it was out is not in its list)
        val listed = purchases.map { orderKey(it) }.toSet()
        if (heldKeys.keys.removeAll { it in before && it !in listed }) publishHeld()
        // a Pro payment shown as pending that the store no longer holds as pending is not pending any more
        if ((purchases + waiting).none { it.productId == PurchaseSkus.PRO && it.state == StorePurchaseState.PENDING }) env.proPurchases.dropPending(null)
        mutableState.update { s ->
            s.copy(
                unfinished = purchases.filter { it.state == StorePurchaseState.PURCHASED || it.state == StorePurchaseState.UNVERIFIED }.map { it.productId }.toSet(),
                pending = (purchases + waiting).filter { it.state == StorePurchaseState.PENDING }.map { it.productId }.toSet(),
            )
        }
        for (p in purchases) process(p, fromBuy = p.productId in awaiting)
    }

    private suspend fun storeFailed(error: StoreError, stage: IapStage, fromBuy: Boolean? = null) {
        if (error.isConnectionDropped) dropped()
        val report = errors.report(error, stage)
        val productId = error.productId ?: awaiting.singleOrNull() ?: ""
        val buy = fromBuy ?: (productId in awaiting)
        awaiting -= productId
        mutableState.update { it.copy(busy = it.busy - productId) }
        // RN: a terminal payment error of the paid account drops its saved details (only for that product). A transient
        // one (network, store service) keeps them: the purchase may still arrive paid, and needs them then.
        if (productId == PurchaseSkus.ACCOUNT && !error.isTransient) Intents.removeUnbound(env.prefs, PurchaseSkus.ACCOUNT)
        mutableOutcomes.emit(PurchaseOutcome.StoreFailed(productId, buy, error, report))
        // the store holds one this app did not know of: asked for now, delivered and finished, so the next tap can buy
        if (error.code == StoreError.ALREADY_OWNED) env.background.launch { recover() }
    }

    private suspend fun emit(outcome: PurchaseOutcome) {
        awaiting -= outcome.productId
        mutableState.update { it.copy(busy = it.busy - outcome.productId) }
        mutableOutcomes.emit(outcome)
    }

    /** RN `_consumePurchase`, with the rules in the class comment. Main thread. */
    internal suspend fun process(p: StorePurchase, fromBuy: Boolean) {
        if (p.productId !in PurchaseSkus.ALL || p.token.isEmpty()) return
        val key = orderKey(p)
        if (!inFlight.add(key)) return
        try {
            // a real transaction of the product replaces its synthetic pending entry (an approved Ask to Buy)
            if (!p.isSyntheticPending) held = held.filterValues { !(it.isSyntheticPending && it.productId == p.productId) }
            if (p.state != StorePurchaseState.REVOKED) held = held + (key to p)
            when (p.state) {
                StorePurchaseState.PENDING -> {
                    if (p.productId == PurchaseSkus.PRO) creditedUser(p)?.let { env.proPurchases.update(it, ProProgress.PENDING) }
                    mutableState.update { it.copy(pending = it.pending + p.productId) }
                    emit(PurchaseOutcome.Pending(p.productId, fromBuy))
                    return
                }
                StorePurchaseState.REVOKED -> {
                    // refunded before it was finished: nothing to deliver (Ecency rejects revoked transactions too)
                    env.crashReporter.breadcrumb("iap", "revoked purchase finished", mapOf("productId" to p.productId))
                    held = held - key
                    clearHeld(key)
                    Intents.removeKey(env.prefs, key)
                    finish(p)
                    return
                }
                // StoreKit could not check its signature: reported once per transaction, then ordered as any purchase
                // (Ecency verifies it)
                StorePurchaseState.UNVERIFIED ->
                    if (Marks.tellUnverified(env.prefs, key)) errors.report(StoreError(StoreError.VERIFICATION_FAILED, PurchaseCopy.VERIFICATION_FAILED, p.productId), IapStage.PURCHASE)
                StorePurchaseState.PURCHASED -> Unit
            }
            mutableState.update { it.copy(pending = it.pending - p.productId, unfinished = it.unfinished + p.productId, busy = it.busy + p.productId) }
            val hash = key
            // Ecency took this purchase before (its finish failed or the store delivered it again): finish it, never
            // post it again, and never touch a saved target (it is not this purchase's: that one went with its order).
            // On the App Store the key is the transaction id, so a re-signed receipt of the same transaction (a new
            // jwsRepresentation) is not a new order: Ecency dedupes on the receipt's hash only.
            if (isAccepted(p)) {
                delivered(p, fromBuy)
                return
            }
            // from now on this purchase keeps the target it was bought for, whatever a later buy saves; a purchase that
            // carries an account token only takes a saved target of that account (an earlier buy's is not its own)
            val token = p.accountToken.lowercase()
            Intents.bind(env.prefs, p.productId, key) { i ->
                p.productId == PurchaseSkus.ACCOUNT || token.isEmpty() || i.target.user.isEmpty() || accountToken(i.target.user) == token
            }
            val order = order(p) ?: run {
                emit(PurchaseOutcome.Failed(p.productId, fromBuy, PurchaseCopy.ACCOUNT_META_MISSING))
                return
            }
            when (val result = post(order)) {
                OrderResult.Accepted -> {
                    taken(p, hash)
                    delivered(p, fromBuy)
                }
                OrderResult.Duplicate -> {
                    // Ecency holds this receipt already (a lost 201, or another device posted it): delivered
                    env.crashReporter.capture(
                        CrashReport(
                            "IapOrderDuplicate", "purchase-order 409 taken as recorded", isMessage = true, level = "warning",
                            tags = mapOf("iap.stage" to IapStage.ORDER.tag, "iap.product" to p.productId, "iap.platform" to env.store.platform),
                            fingerprint = listOf("iap", "order-409"),
                        ),
                    )
                    taken(p, hash)
                    delivered(p, fromBuy)
                }
                OrderResult.Unknown -> stillProcessing(p, fromBuy, hash)
                is OrderResult.Failed -> {
                    if (p.productId == PurchaseSkus.PRO) creditedUser(p)?.let { env.proPurchases.update(it, null) }
                    errors.reportThrown(result.error, IapStage.ORDER, p.productId)
                    emit(PurchaseOutcome.Failed(p.productId, fromBuy, result.error.message ?: PurchaseCopy.CONNECTION_ISSUES))
                }
                is OrderResult.Held -> {
                    // kept unfinished for support; told with a buy, and once per order when a resend finds it
                    if (p.productId == PurchaseSkus.PRO) creditedUser(p)?.let { env.proPurchases.update(it, null) }
                    val first = Marks.tellHeld(env.prefs, result.order)
                    if (!fromBuy && first) env.ui.toast(PurchaseCopy.held(result.order))
                    // the lasting notice (Perks, Settings) until a resend is accepted or the user dismissed it
                    if (!Marks.heldDismissed(env.prefs, result.order)) {
                        // a new account's purchase is no device account's (its order names the buyer of the moment)
                        val owner = if (p.productId == PurchaseSkus.ACCOUNT) "" else order.user.takeIf { u -> env.session.current.accounts.any { it.username == u } }.orEmpty()
                        heldKeys[key] = HeldNotice(HeldPurchase(result.order, p.productId), owner)
                        publishHeld()
                    }
                    emit(PurchaseOutcome.Held(p.productId, fromBuy, result.order))
                }
            }
        } finally {
            inFlight -= key
        }
    }

    /**
     * Ecency has the order. A paid Pro is saved before the mark: with the mark it is not posted again, and its account,
     * which may have closed the welcome since, hears nothing more of it.
     */
    private fun taken(p: StorePurchase, hash: String) {
        if (p.productId == PurchaseSkus.PRO) creditedUser(p)?.let { env.proPurchases.update(it, ProProgress.DELIVERED) }
        Marks.accept(env.prefs, hash)
    }

    private suspend fun delivered(p: StorePurchase, fromBuy: Boolean) {
        if (p.productId == PurchaseSkus.SPINS) {
            spinsPaidAt = env.security.monotonicMillis()
            env.prefs.putString(Marks.SPINS_PAID, env.nowMillis().toString())
        }
        Intents.removeKey(env.prefs, orderKey(p))
        clearHeld(orderKey(p))
        // not finished: the store still holds it and sells no other of its kind until it is, so [buy] finishes it first
        if (finish(p)) held = held - orderKey(p)
        mutableState.update { it.copy(unfinished = it.unfinished - p.productId) }
        emit(PurchaseOutcome.Delivered(p.productId, fromBuy))
    }

    private suspend fun stillProcessing(p: StorePurchase, fromBuy: Boolean, hash: String) {
        if (p.productId == PurchaseSkus.PRO) creditedUser(p)?.let { env.proPurchases.update(it, ProProgress.PROCESSING) }
        emit(PurchaseOutcome.Processing(p.productId, fromBuy))
        val n = rechecks[hash] ?: 0
        if (n >= MAX_RECHECKS) return
        rechecks[hash] = n + 1
        env.background.launch {
            delay(RECHECK_MILLIS)
            recover()
        }
    }

    /** RN finishTransaction after the order: never fatal. */
    private suspend fun finish(p: StorePurchase): Boolean {
        val (_, error) = connected<Unit> { done -> env.store.finish(p) { e -> done(if (e == null) Unit else null, e) } }
        if (error != null) errors.report(error, IapStage.FINISH, p.productId)
        return error == null
    }

    /** The order for [p], or null when it cannot be placed now (a paid account without its details, nobody to credit). */
    private fun order(p: StorePurchase): PurchaseOrder? {
        val intent = Intents.find(env.prefs, p.productId, orderKey(p))
        val signedIn = env.session.current.username
        if (p.productId == PurchaseSkus.ACCOUNT) {
            val meta = intent?.meta?.takeIf { it.username.isNotEmpty() && it.email.isNotEmpty() } ?: return null
            // RN's last guard: a name the chain rejects is never ordered (left to the store's refund)
            if (UsernameRules.error(meta.username.lowercase()) != null) return null
            return PurchaseOrder(env.store.platform, p.productId, p.token, signedIn ?: "ecency", meta)
        }
        val user = creditedUser(p) ?: return null
        return PurchaseOrder(env.store.platform, p.productId, p.token, user)
    }

    /**
     * The account a purchase is credited to: the target saved with this very purchase on this device; else the
     * account its token ([StorePurchase.accountToken]) names among the accounts on this device (an interrupted
     * purchase never goes to whoever is signed in when it names another of them); else the newest saved target of the
     * product (only one of the token's account when there is a token); else the signed-in account. A token that
     * names none of the accounts here, without a saved target of its account, goes to the signed-in account and
     * leaves a breadcrumb.
     */
    internal fun creditedUser(p: StorePurchase): String? {
        val key = orderKey(p)
        Intents.all(env.prefs).lastOrNull { it.key == key }?.target?.user?.takeIf { it.isNotEmpty() }?.let { return it }
        val token = p.accountToken.lowercase()
        val session = env.session.current
        if (token.isNotEmpty()) {
            (session.accounts.map { it.username } + listOfNotNull(session.username)).firstOrNull { accountToken(it) == token }?.let { return it }
        }
        val saved = Intents.find(env.prefs, p.productId)?.target?.user?.takeIf { it.isNotEmpty() }
        if (token.isNotEmpty()) {
            if (saved != null && accountToken(saved) == token) return saved
            env.crashReporter.breadcrumb("iap", "purchase token names no account on this device", mapOf("productId" to p.productId))
            return session.username
        }
        return saved ?: session.username
    }

    private sealed interface OrderResult {
        data object Accepted : OrderResult
        data object Duplicate : OrderResult
        data object Unknown : OrderResult
        data class Held(val order: String) : OrderResult
        data class Failed(val error: Exception) : OrderResult
    }

    /** RN `_purchaseOrderWithRetry`: 3 tries (1 s, then 2 s apart); 409, a held receipt and a timeout stop at once. */
    private suspend fun post(order: PurchaseOrder): OrderResult {
        var last: Exception = EcencyHttpException(0)
        for (attempt in 0 until ORDER_ATTEMPTS) {
            try {
                api.purchaseOrder(order, env.session.current.username)
                return OrderResult.Accepted
            } catch (e: CancellationException) {
                throw e
            } catch (e: EcencyTimeoutException) {
                return OrderResult.Unknown
            } catch (e: ReceiptHeldException) {
                return OrderResult.Held(e.order)
            } catch (e: EcencyHttpException) {
                if (e.status == 409) return OrderResult.Duplicate
                last = e
            } catch (e: Exception) {
                // not reported: retried, IapErrors reports it after the last attempt
                last = e
            }
            if (attempt < ORDER_ATTEMPTS - 1) delay(1_000L shl attempt)
        }
        return OrderResult.Failed(last)
    }

    /**
     * [callStore] on a connected store: Play may drop its service after [connect] (nothing tells the app), and a call
     * then answers SERVICE_DISCONNECTED; the store is connected again and the call made once more (#3703).
     */
    private suspend fun <T> connected(timeout: Boolean = true, call: ((T?, StoreError?) -> Unit) -> Unit): Pair<T?, StoreError?> {
        val first = callStore(timeout, call)
        if (first.second?.isConnectionDropped != true) return first
        dropped()
        connect()?.let { return null to it }
        // dropped again: the next call connects first
        return callStore(timeout, call).also { if (it.second?.isConnectionDropped == true) dropped() }
    }

    /** Play dropped its service (said by a call or by its purchase listener): the next store call connects first. */
    private fun dropped() = mutableState.update { it.copy(connected = false) }

    /** A store call as a suspension on the main thread; null and an error when the store never answered. */
    private suspend fun <T> callStore(timeout: Boolean = true, call: ((T?, StoreError?) -> Unit) -> Unit): Pair<T?, StoreError?> {
        val wait: suspend () -> Pair<T?, StoreError?> = {
            suspendCancellableCoroutine { c: CancellableContinuation<Pair<T?, StoreError?>> ->
                var resumed = false
                try {
                    call { value, error ->
                        env.background.launch {
                            if (!resumed && c.isActive) {
                                resumed = true
                                c.resume(value to error)
                            }
                        }
                    }
                } catch (e: Exception) {
                    // not reported: IapErrors reports the StoreError returned
                    if (!resumed) {
                        resumed = true
                        c.resume(null to StoreError(StoreError.UNKNOWN, e.message.orEmpty()))
                    }
                }
            }
        }
        return withContext(env.dispatchers.main) {
            if (!timeout) wait() else withTimeoutOrNull(STORE_TIMEOUT_MILLIS) { wait() } ?: (null to StoreError(StoreError.SERVICE_ERROR, L.native.purchases.theStoreDidNot))
        }
    }

    /** Saved order targets, by product (RN pendingAccountPurchaseMeta for every product). */
    /**
     * Saved order targets. A buy saves an unbound target for its product before the sheet opens; the first time a
     * paid purchase of that product is processed the target is bound to it ([bind], by [orderKey]), so a later buy of
     * the same product (a new target) never changes whom an earlier purchase goes to.
     */
    internal object Intents {
        const val KEY = "purchases.intents"
        private const val MAX = 16
        const val MAX_AGE_MILLIS = 30L * 24 * 60 * 60 * 1000

        data class Intent(val productId: String, val target: PurchaseTarget, val atMillis: Long, val key: String? = null) {
            val meta: AccountOrderMeta? get() = target.meta
        }

        fun all(prefs: Prefs): List<Intent> {
            val arr = prefs.getString(KEY)?.let { SafeJson.parseOrNull(it, 4) }.arr() ?: return emptyList()
            return arr.mapNotNull { e ->
                val o = e.obj() ?: return@mapNotNull null
                val p = o.str("p")?.takeIf { it in PurchaseSkus.ALL } ?: return@mapNotNull null
                val meta = o["m"].obj()?.let { m -> AccountOrderMeta(m.str("u").orEmpty(), m.str("e").orEmpty(), m.str("r").orEmpty()) }
                Intent(p, PurchaseTarget(o.str("u").orEmpty(), meta), o.long("t") ?: 0, o.str("h"))
            }
        }

        /** The target bound to the purchase [key], else the newest unbound one of [productId]. */
        fun find(prefs: Prefs, productId: String, key: String? = null): Intent? {
            val all = all(prefs)
            return key?.let { k -> all.lastOrNull { it.key == k } } ?: all.lastOrNull { it.productId == productId && it.key == null }
        }

        /**
         * Binds the newest unbound target of [productId] that [accepts] to the purchase [key], unless one is bound to
         * it already.
         */
        fun bind(prefs: Prefs, productId: String, key: String, accepts: (Intent) -> Boolean = { true }) {
            val all = all(prefs)
            if (all.any { it.key == key }) return
            val i = all.indexOfLast { it.productId == productId && it.key == null && accepts(it) }
            if (i < 0) return
            write(prefs, all.toMutableList().also { it[i] = it[i].copy(key = key) })
        }

        /** A new buy's target: replaces the product's unbound one, never a target bound to a purchase. */
        fun save(prefs: Prefs, productId: String, target: PurchaseTarget, now: Long) {
            val kept = all(prefs).filter { (it.productId != productId || it.key != null) && (it.key != null || now - it.atMillis < MAX_AGE_MILLIS) }
            write(prefs, (kept + Intent(productId, target, now)).takeLast(MAX))
        }

        /** The target bound to [key] (its order went through). */
        fun removeKey(prefs: Prefs, key: String) {
            val all = all(prefs)
            if (all.any { it.key == key }) write(prefs, all.filter { it.key != key })
        }

        /** The product's unbound target (a payment that failed for good). */
        fun removeUnbound(prefs: Prefs, productId: String) {
            val all = all(prefs)
            if (all.any { it.productId == productId && it.key == null }) write(prefs, all.filterNot { it.productId == productId && it.key == null })
        }

        /** Test helper: everything of [productId]. */
        fun remove(prefs: Prefs, productId: String) {
            val all = all(prefs)
            if (all.any { it.productId == productId }) write(prefs, all.filter { it.productId != productId })
        }

        private fun write(prefs: Prefs, list: List<Intent>) {
            if (list.isEmpty()) return prefs.putString(KEY, null)
            prefs.putString(
                KEY,
                buildJsonArray {
                    list.forEach { i ->
                        add(
                            buildJsonObject {
                                put("p", i.productId)
                                put("u", i.target.user)
                                i.meta?.let { m -> put("m", buildJsonObject { put("u", m.username); put("e", m.email); put("r", m.referral) }) }
                                put("t", i.atMillis)
                                i.key?.let { put("h", it) }
                            },
                        )
                    }
                }.toString(),
            )
        }
    }

    /**
     * Per purchase key (hashes only, never a receipt): accepted by Ecency on this device, unverified ones reported;
     * held order numbers told. The accepted marks keep the newest [MAX], the others the newest [ONCE_MAX].
     */
    internal object Marks {
        const val ACCEPTED = "purchases.accepted"
        const val HELD_TOLD = "purchases.heldTold"
        const val HELD_DISMISSED = "purchases.heldDismissed"
        const val HELD_NOTICES = "purchases.heldNotices"
        const val UNVERIFIED_REPORTED = "purchases.unverifiedReported"
        const val PRO_PAID = "purchases.proPaid"
        const val SPINS_PAID = "purchases.spinsPaid"
        private const val MAX = 64
        private const val ONCE_MAX = 16

        /** True the first time [order] is told. */
        fun tellHeld(prefs: Prefs, order: String): Boolean = once(prefs, HELD_TOLD, order)

        /** The notice of the held order [order] was dismissed: it does not come back at a later resend. */
        fun dismissHeld(prefs: Prefs, order: String) {
            once(prefs, HELD_DISMISSED, order)
        }

        fun heldDismissed(prefs: Prefs, order: String): Boolean = list(prefs, HELD_DISMISSED).any { it.first == order }

        /** The held notices by purchase key (a hash, never a receipt): order number, product and the account it is for. */
        fun heldNotices(prefs: Prefs): Map<String, HeldNotice> {
            val o = prefs.getString(HELD_NOTICES)?.let { SafeJson.parseOrNull(it, 3) }.obj() ?: return emptyMap()
            return o.entries.mapNotNull { (k, v) ->
                val e = v.obj() ?: return@mapNotNull null
                val order = e.str("o").orEmpty()
                val product = e.str("p").orEmpty()
                if (order.isEmpty() || product !in PurchaseSkus.ALL) null else k to HeldNotice(HeldPurchase(order, product), e.str("u").orEmpty())
            }.takeLast(ONCE_MAX).toMap()
        }

        fun saveHeldNotices(prefs: Prefs, notices: Map<String, HeldNotice>) {
            if (notices.isEmpty()) {
                if (prefs.getString(HELD_NOTICES) != null) prefs.putString(HELD_NOTICES, null)
                return
            }
            val json = buildJsonObject {
                notices.entries.toList().takeLast(ONCE_MAX).forEach { (k, n) ->
                    put(k, buildJsonObject { put("o", n.held.order); put("p", n.held.productId); put("u", n.owner) })
                }
            }.toString()
            if (prefs.getString(HELD_NOTICES) != json) prefs.putString(HELD_NOTICES, json)
        }

        /** The Pro purchases Ecency took that their account has not seen finished yet, by account ([ProPurchases]). */
        fun proPaid(prefs: Prefs): Map<String, ProPurchase> {
            val o = prefs.getString(PRO_PAID)?.let { SafeJson.parseOrNull(it, 3) }.obj() ?: return emptyMap()
            return o.entries.mapNotNull { (user, v) ->
                val e = v.obj() ?: return@mapNotNull null
                user to ProPurchase(ProProgress.DELIVERED, extending = e.long("x") == 1L, e.long("t") ?: 0, endedBefore = e.long("e"))
            }.toMap()
        }

        /** Remembers [user]'s [paid] purchase; null: there is none any more. */
        fun saveProPaid(prefs: Prefs, user: String, paid: ProPurchase?) {
            val before = proPaid(prefs)
            val all = if (paid == null) before - user else before + (user to paid)
            if (all == before) return
            val json = buildJsonObject {
                all.forEach { (u, p) -> put(u, buildJsonObject { put("t", p.atMillis); if (p.extending) put("x", 1); p.endedBefore?.let { put("e", it) } }) }
            }
            prefs.putString(PRO_PAID, if (all.isEmpty()) null else json.toString())
        }

        /** True the first time the unverified purchase [hash] is reported. */
        fun tellUnverified(prefs: Prefs, hash: String): Boolean = once(prefs, UNVERIFIED_REPORTED, hash)

        private fun once(prefs: Prefs, key: String, id: String): Boolean {
            val all = list(prefs, key)
            if (all.any { it.first == id }) return false
            write(prefs, key, (all + (id to 1L)).takeLast(ONCE_MAX))
            return true
        }

        fun accepted(prefs: Prefs, hash: String): Boolean = list(prefs, ACCEPTED).any { it.first == hash }

        fun accept(prefs: Prefs, hash: String) {
            if (!accepted(prefs, hash)) write(prefs, ACCEPTED, (list(prefs, ACCEPTED) + (hash to 0L)).takeLast(MAX))
        }

        private fun list(prefs: Prefs, key: String): List<Pair<String, Long>> {
            val o = prefs.getString(key)?.let { SafeJson.parseOrNull(it, 3) }.obj() ?: return emptyList()
            return o.entries.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.content?.toLongOrNull()?.let { k to it } }
        }

        private fun write(prefs: Prefs, key: String, entries: List<Pair<String, Long>>) =
            prefs.putString(key, JsonObject(entries.associate { it.first to JsonPrimitive(it.second) }).toString())
    }

    companion object {
        const val PLAY = "play_store"
        const val APP_STORE = "app_store"

        /** RN `PURCHASE_ORDER_MAX_ATTEMPTS`. */
        const val ORDER_ATTEMPTS = 3

        /** An order without a known outcome is asked again after this long, at most [MAX_RECHECKS] times a run. */
        const val RECHECK_MILLIS = 30_000L
        const val MAX_RECHECKS = 3

        /** The waits between looks for a bought Points pack in the balance: the queue's usual seconds, and a slow store check. */
        val POINTS_CREDIT_LOOKS = listOf(8_000L, 22_000L)

        /** How long a synthetic pending purchase (Ask to Buy) blocks a second purchase without the store reporting it. */
        const val SYNTHETIC_PENDING_MILLIS = 48L * 60 * 60 * 1000

        /** Recovery on foreground at most this often. */
        const val FOREGROUND_RECOVERY_MILLIS = 30_000L

        /** A store call that never answers gives up after this long (the purchase sheet itself has no bound). */
        const val STORE_TIMEOUT_MILLIS = 60_000L

        /**
         * The account token of [username] for the store (StoreKit `appAccountToken`, Play `obfuscatedAccountId`): a
         * name-based UUID (RFC 9562 version 8) of SHA-256 over a fixed prefix and the lowercased name, lowercase.
         * No personal data leaves in it; the app maps it back by hashing the accounts on the device.
         */
        fun accountToken(username: String): String {
            val b = org.kotlincrypto.hash.sha2.SHA256().digest("ecency-iap-account:${username.lowercase()}".encodeToByteArray()).copyOf(16)
            b[6] = ((b[6].toInt() and 0x0f) or 0x80).toByte()
            b[8] = ((b[8].toInt() and 0x3f) or 0x80).toByte()
            val hex = b.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
            return "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-${hex.substring(16, 20)}-${hex.substring(20)}"
        }

        /** A text's identity in the preferences: SHA-256, the first 32 hex characters (never the receipt itself). */
        fun receiptHash(token: String): String =
            org.kotlincrypto.hash.sha2.SHA256().digest(token.encodeToByteArray()).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }.take(32)
    }
}
