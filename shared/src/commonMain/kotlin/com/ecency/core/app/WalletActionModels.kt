package com.ecency.core.app

import com.ecency.core.api.broadcast.Amounts
import com.ecency.core.api.broadcast.Dec
import com.ecency.core.api.broadcast.WalletOps
import com.ecency.core.api.model.JsValue
import com.ecency.core.api.wallet.AssetLayer
import com.ecency.core.api.wallet.BookOrder
import com.ecency.core.api.wallet.DurationPrice
import com.ecency.core.api.wallet.PortfolioItem
import com.ecency.core.api.wallet.ProfileToken
import com.ecency.core.auth.OperationAuthority
import com.ecency.core.auth.SigningMethod
import com.ecency.core.hive.ChainTime
import com.ecency.core.hive.Operation
import com.ecency.core.l10n.L
import com.ecency.core.l10n.LocaleFormat
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException

// ---- trade (RN screens/trade) ----

/** RN swapCalculatorHelpers.processHiveOrderBook. */
data class SwapQuote(val toAmount: Double?, val tooMuchSlippage: Boolean, val invalidAmount: Boolean, val emptyOrderBook: Boolean = false)

object SwapCalculator {
    /**
     * RN calculatePrice, quirk included: the walk starts with book[0] and then adds book[index] before moving on, so
     * book[0] is counted twice once it advances.
     */
    fun price(amount: Double, book: List<BookOrder>, hive: Boolean): Double {
        fun size(o: BookOrder) = (if (hive) o.hive else o.hbd) / 1000.0
        var available = size(book[0])
        var index = 0
        while (available < amount && book.size > index + 1) {
            available += size(book[index])
            index++
        }
        return book[index].realPrice
    }

    fun quote(bids: List<BookOrder>, asks: List<BookOrder>, fromAmount: Double, fromHive: Boolean): SwapQuote {
        if (bids.isEmpty() || asks.isEmpty()) return SwapQuote(null, false, false, emptyOrderBook = true)
        val book = if (fromHive) bids else asks
        val available = book.sumOf { if (fromHive) it.hive else it.hbd } / 1000.0
        val price = price(fromAmount, book, fromHive)
        val to = if (fromHive) fromAmount * price else fromAmount / price
        val first = book[0].realPrice
        if (available == 0.0) return SwapQuote(null, false, false, emptyOrderBook = true)
        val slippage = kotlin.math.abs(price - first) > 0.01
        return when {
            fromAmount > available -> SwapQuote(null, slippage, invalidAmount = true)
            to != 0.0 && !to.isNaN() -> SwapQuote(to, slippage, invalidAmount = false)
            else -> SwapQuote(null, slippage, invalidAmount = false)
        }
    }

    /** RN stripDecimalPlaces(x, 3): floor to 3 decimals. */
    fun strip3(value: Double): Double = if (value == 0.0 || value.isNaN()) 0.0 else kotlin.math.floor(value * 1000) / 1000
}

object TradeCopy {
    val TITLE: String get() = L.trade.swapToken
    val CONFIRM_SWAP: String get() = L.trade.confirmSwap
    val FEE: String get() = L.trade.fee
    val FREE: String get() = L.trade.free
    val MORE_THAN_BALANCE: String get() = L.trade.moreThanBalance
    val OFFER_UNAVAILABLE: String get() = L.trade.offerUnavailable
    val TOO_MUCH_SLIPPAGE: String get() = L.trade.tooMuchSlippage
    val SUCCESSFUL: String get() = L.trade.swapSuccessful
    val PENDING: String get() = L.native.trade.swapPending
    val PENDING_BODY: String get() = L.trade.swapPendingBody
    val NEW_SWAP: String get() = L.trade.newSwap
    val DONE: String get() = L.alert.done
    val SWAP_FAILED: String get() = L.alert.swapFailed
    val MARKET_FAILED: String get() = L.alert.marketDataLoadFailed

    fun swapFor(from: String, to: String) = L.trade.swapFor(fromAmount = from, toAmount = to)

    /** The done state's line: what the swap sold and the least it receives ("4.000 HIVE for 1.000 HBD"). */
    fun summary(from: String, to: String) = L.native.trade.swapSummary(fromAmount = from, toAmount = to)
}

/** How a swap ended. */
enum class TradeOutcome { SUCCESSFUL, PENDING }

data class TradeState(
    val from: String = "HIVE",
    val fromAmount: String = "",
    val toAmount: Double = 0.0,
    /** What of [from] can be swapped, null until it was read. */
    val balance: Double? = null,
    val rateText: String? = null,
    val bookLoading: Boolean = true,
    val quote: SwapQuote? = null,
    val prompt: TradePrompt? = null,
    val actionId: String? = null,
    val phase: SendPhase? = null,
    /** How the swap ended; null while it has not. */
    val outcome: TradeOutcome? = null,
    /** The chain amounts of the sent swap (its confirmation's), for the done state's summary. */
    val sold: String = "",
    val received: String = "",
    val closed: Boolean = false,
) {
    /**
     * The swap went through (accepted by a node; [outcome] follows a moment later): the done state replaces the form,
     * which takes no input, shows no checks and cannot be sent again until "New Swap" ([TradeModel.reset]). Without
     * this the swapped amount stayed in the field and the balance reload under it read as "more than your balance".
     */
    val finished: Boolean get() = phase is SendPhase.Done || outcome != null

    /** "4.000 HIVE for 1.000 HBD" in the done state; null before. */
    val summary: String? get() = if (finished && sold.isNotEmpty()) TradeCopy.summary(sold, received) else null

    /** The outcome's title in the current language. */
    val result: String? get() = outcome?.let { if (it == TradeOutcome.PENDING) TradeCopy.PENDING else TradeCopy.SUCCESSFUL }

    /** The swap may still be pending (RN then explains under the title). */
    val pending: Boolean get() = outcome == TradeOutcome.PENDING

    val to: String get() = if (from == "HIVE") "HBD" else "HIVE"

    /** The typed amount through the one amount reading (".5" is 0.5); 0 when empty or not an amount. */
    val fromValue: Double get() = Dec.of(fromAmount)?.toString()?.toDouble() ?: 0.0

    /** The balance as shown, a placeholder until one was read. */
    val balanceText: String get() = balance?.let { LocaleFormat.toFixed(it, 3) } ?: WalletFormat.UNKNOWN

    val moreThanBalance: Boolean get() = balance != null && fromValue > balance

    val errors: List<String>
        get() = if (finished) emptyList() else buildList {
            if (moreThanBalance) add(TradeCopy.MORE_THAN_BALANCE)
            if (quote?.invalidAmount == true || (quote?.emptyOrderBook == true && fromValue > 0)) add(TradeCopy.OFFER_UNAVAILABLE)
            if (quote?.tooMuchSlippage == true) add(TradeCopy.TOO_MUCH_SLIPPAGE)
        }

    val busy: Boolean get() = phase is SendPhase.Sending || phase is SendPhase.Checking

    val continueEnabled: Boolean
        get() = !bookLoading && balance != null && !moreThanBalance && quote?.invalidAmount != true && fromValue > 0 && toAmount > 0 && !busy && actionId == null && !finished
}

sealed interface TradePrompt {
    /**
     * The question before a send. For a swap, [amountToSell] and [minToReceive] are the chain amounts [text] shows:
     * those are what is signed, whatever the order book does while the question is open.
     */
    data class Confirm(val text: String, val amountToSell: String = "", val minToReceive: String = "") : TradePrompt

    data class Alert(val title: String, val message: String) : TradePrompt
}

/**
 * RN TradeScreen / swapTokenContent: a HIVE <-> HBD swap on the internal market as one `limit_order_create`
 * (orderid "9" + now % 1e8, minimum to receive = the quoted amount, 27 days, not fill or kill). The order book
 * refreshes every minute; after the send the open orders tell "pending" from "swapped": the swap's own order is among them.
 */
class TradeModel internal constructor(private val env: AppEnvironment, fund: String) :
    StateModel<TradeState>(TradeState(from = if (fund == "HBD") "HBD" else "HIVE"), env.dispatchers) {
    private val owned = SendOwnership(env.walletSends)

    /** A send still running goes on without the screen and reports its outcome itself. */
    override fun close() {
        owned.closeAll()
        super.close()
    }

    private var bids: List<BookOrder> = emptyList()
    private var asks: List<BookOrder> = emptyList()
    private var lowestAsk: Double? = null

    /**
     * By how much the chain's time is ahead of [SecurityConfig.monotonicMillis], as a node last told; null until one did. Not
     * of the phone's time, which may be set between that and the swap.
     */
    private var chainAhead: Long? = null

    /** The order id of the last swap sent. */
    private var lastOrder = 0L
    private var started = false
    private var user: String? = null

    fun start() {
        if (started) return
        started = true
        // the portfolio (asset, balances, fiat rates) comes from the app-wide wallet, started here when opened directly
        env.wallet.start()
        scope.launch {
            env.session.awaitLoaded()
            user = env.session.current.username
            balance()
            while (isActive) {
                // each time: the read before may have failed
                launch { env.api.broadcaster.chainClock()?.let { chainAhead = env.nowMillis() + it - env.security.monotonicMillis() } }
                loadBook()
                delay(BOOK_REFRESH_MILLIS)
            }
        }
        scope.launch { env.wallet.state.collect { balance(); rate() } }
        scope.launch {
            env.walletSends.state.collect { s ->
                val id = current.actionId ?: return@collect
                val phase = s.sends[id]?.phase ?: return@collect
                if (phase != current.phase) onPhase(id, phase)
            }
        }
        scope.launch { env.events.collect { e -> if (e is AppEvent.SessionChanged && e.username != user) setState { it.copy(closed = true) } } }
    }

    // less the swaps no chain read is known to include (WalletModel.available), so "New Swap" never offers them again
    private fun balance() = setState { it.copy(balance = env.wallet.available(it.from)) }

    private suspend fun loadBook() {
        try {
            val book = env.walletApi.orderBook()
            bids = book.bids
            asks = book.asks
            lowestAsk = runCatching { env.walletApi.lowestAsk() }.getOrNull()
            setState { it.copy(bookLoading = false) }
            requote()
            rate()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            setState { it.copy(bookLoading = false, prompt = TradePrompt.Alert(TradeCopy.MARKET_FAILED, AppError.from(e, "trade.orderBook").text)) }
        }
    }

    /** RN market rate line: "1 HIVE = 0.240 HBD ($0.240)". */
    private fun rate() {
        val ask = lowestAsk ?: return
        val s = current
        val r = if (s.from == "HIVE") ask else 1 / ask
        val fiat = env.wallet.current.item(s.to)?.fiatRate
        val currency = env.wallet.current.currency
        setState { it.copy(rateText = "${LocaleFormat.integer(1)} ${s.from} = ${LocaleFormat.toFixed(r, 3)} ${s.to}" + (fiat?.let { f -> " (${currency.symbol}${LocaleFormat.toFixed(r * f, 3)})" } ?: "")) }
    }

    private fun requote() {
        val s = current
        // an open question keeps the amounts it shows; the quote follows the book again once it closes
        if (s.prompt is TradePrompt.Confirm || s.finished) return
        val amount = s.fromValue
        val q = SwapCalculator.quote(bids, asks, amount, s.from == "HIVE")
        // no amount in the new quote (an empty book): no amount to confirm (RN kept the last one)
        setState { it.copy(quote = q, toAmount = if (amount == 0.0) 0.0 else q.toAmount?.let(SwapCalculator::strip3) ?: 0.0) }
    }

    fun setAmount(text: String) {
        if (current.busy || current.finished) return
        val typed = Amounts.typed(text, 3)
        if (typed.isNotEmpty() && typed != "." && Dec.of(typed) == null) return
        setState { it.copy(fromAmount = typed) }
        requote()
    }

    /** RN: a tap on the balance fills the whole balance. One that could not be read is asked for again. */
    fun useBalance() {
        val balance = current.balance ?: return env.wallet.refresh()
        setAmount(Num.fixed(SwapCalculator.strip3(balance), 3))
    }

    /** RN handleAssetChange: the other side, with the previous "to" amount as the new "from". */
    fun flip() {
        if (current.busy || current.finished) return
        val previousTo = current.toAmount
        setState { it.copy(from = it.to, fromAmount = if (previousTo > 0) Num.fixed(previousTo, 3) else "", toAmount = 0.0) }
        balance()
        requote()
        rate()
    }

    fun next() {
        val s = current
        if (!s.continueEnabled) return
        val sell = "${Amounts.fixed(s.fromAmount, 3)} ${s.from}"
        val receive = "${Num.fixed(s.toAmount, 3)} ${s.to}"
        setState { it.copy(prompt = TradePrompt.Confirm(TradeCopy.swapFor(sell, receive), sell, receive)) }
    }

    fun dismissPrompt() {
        setState { it.copy(prompt = null) }
        requote()
    }

    fun confirm() {
        val s = current
        val prompt = s.prompt as? TradePrompt.Confirm ?: return
        val owner = user ?: return
        val now = env.nowMillis()
        val order = orderId(now)
        val op = try {
            // the amounts the question showed, never the live quote. The end is the chain's time, which refuses one more than
            // 28 days ahead of it
            WalletOps.limitOrderCreate(
                owner, prompt.amountToSell, prompt.minToReceive, false,
                ChainTime.fromEpochSeconds((chainAhead?.let { env.security.monotonicMillis() + it } ?: now) / 1000 + EXPIRATION_SECONDS), order,
            )
        } catch (e: Exception) {
            setState { it.copy(prompt = TradePrompt.Alert(TradeCopy.SWAP_FAILED, AppError.from(e, "trade.swap").text)) }
            return
        }
        val ops = WalletOps.ops(listOf(op))
        val actionId = env.idempotencyKey()
        setState { it.copy(prompt = null, actionId = actionId, phase = SendPhase.Sending, sold = prompt.amountToSell, received = prompt.minToReceive) }
        lastOrder = order
        // the sale is the wallet's to know whoever watches the send: a screen closed before it ended included
        val sold = prompt.amountToSell.split(' ').takeIf { it.size == 2 }
        val wallet = env.wallet
        val sends = env.walletSends
        sends.afterOutcome(actionId) { s ->
            val phase = s.phase
            // landed, or may have: only a refusal or a cancel left the funds where they were
            val mayHaveLanded = phase is SendPhase.Done || phase is SendPhase.Unconfirmed || (phase as? SendPhase.Failed)?.error?.undecided == true
            if (!mayHaveLanded) return@afterOutcome
            val keySigned = phase is SendPhase.Done && phase.method == SigningMethod.KEY
            val expiresAt = (phase as? SendPhase.Done)?.expiresAtMillis?.takeIf { keySigned }
            // undecided: a wallet app may still approve it later (a HiveAuth request closed while waiting)
            val undecided = (phase as? SendPhase.Failed)?.error?.undecided == true
            sold?.let { (amount, symbol) -> amount.toDoubleOrNull()?.let { wallet.spent(owner, symbol, it, keySigned, actionId, expiresAt, order, undecided) } }
            wallet.refreshLater()
        }
        sends.send(owner, ops, OperationAuthority.required(ops), actionId)
        owned.owns(actionId)
    }

    /**
     * "New Swap": an empty form, only from the done state (it never clears a send in flight). Its balance is the
     * wallet's less what the swap spent until the reload after it lands.
     */
    fun reset() {
        if (!current.finished) return
        setState { TradeState(from = it.from, balance = it.balance, rateText = it.rateText, bookLoading = false) }
        balance()
        requote()
    }

    private fun onPhase(id: String, phase: SendPhase) {
        setState { it.copy(phase = phase) }
        // an outcome that may have landed was just taken off the wallet's balance (confirm's afterOutcome)
        balance()
        when (phase) {
            is SendPhase.Done -> {
                owned.done(id)
                val order = lastOrder
                scope.launch {
                    // no node lists the order before it is in a block, and a node a block behind lists it only at the second
                    // look. A list that could not be read does not say that the swap went through
                    var pending = false
                    repeat(2) {
                        if (pending) return@repeat
                        delay(WalletModel.AFTER_BROADCAST_DELAY_MILLIS)
                        val open = runCatching { env.walletApi.openOrders(user ?: return@launch) }.getOrNull()
                        pending = open == null || open.any { it.orderId == order }
                    }
                    // a "New Swap" in the meantime started another form: this outcome is not its
                    setState { if (it.actionId != id) it else it.copy(outcome = if (pending) TradeOutcome.PENDING else TradeOutcome.SUCCESSFUL) }
                }
            }
            // may have gone through (a HiveSigner page closed after signing, a lost wallet relay): the form stays blocked
            // with the check your wallet message, as Unconfirmed, so the same swap is never sent twice (#3703)
            is SendPhase.Failed -> if (phase.error.undecided) {
                owned.done(id)
                setState { it.copy(phase = SendPhase.Unconfirmed(phase.error.text)) }
            } else {
                owned.done(id)
                setState { it.copy(actionId = null, phase = null, prompt = TradePrompt.Alert(TradeCopy.SWAP_FAILED, phase.error.text)) }
            }
            is SendPhase.Cancelled -> { owned.done(id); setState { it.copy(actionId = null, phase = null) } }
            else -> Unit
        }
    }

    companion object {
        const val BOOK_REFRESH_MILLIS = 60_000L

        const val EXPIRATION_SECONDS = 27L * 86_400

        /** RN `parseInt("9" + (Date.now() % 100000000))` (OrderIdPrefix.SWAP). */
        fun orderId(nowMillis: Long): Long = "9${nowMillis % 100_000_000}".toLong()
    }
}

// ---- redeem: promote, boost+, RC top-up (RN screens/redeem) ----

enum class RedeemKind(val rn: String, private val titleText: () -> String) { PROMOTE("promote", { L.wallet.promote }), BOOST_PLUS("boost_plus", { L.boostPlus.title }), RC_TOPUP("rc_topup", { L.perks.rcTopup });

    val title: String get() = titleText()
}

object RedeemCopy {
    val USER: String get() = L.promote.user
    val POST: String get() = L.wallet.post
    val PERMLINK_PLACEHOLDER: String get() = L.promote.permlinkPlaceholder
    val DAYS: String get() = L.profile.days
    val PROMOTE_INFO: String get() = L.promote.information
    val CONFIRM_BOOST: String get() = L.boostPlus.confirmBoost
    val RC_CONFIRM: String get() = L.rcTopup.confirm
    val RC_DESC: String get() = L.rcTopup.desc
    val INSUFFICIENT: String get() = L.rcTopup.insufficient
    val BUY_POINTS: String get() = L.rcTopup.buyPoints
    val NOT_EXISTING_POST: String get() = L.alert.notExistingPost

    fun alreadyBoosted(date: String) = L.boostPlus.alreadyBoosted(date = date)

    fun points(value: String) = "$value Points"

    /** RN constants/options/points.ts PROMOTE_PRICING. */
    val PROMOTE_PRICES = listOf(DurationPrice(1, 150.0), DurationPrice(2, 250.0), DurationPrice(3, 350.0), DurationPrice(7, 500.0), DurationPrice(14, 1000.0))
}

data class RedeemState(
    val kind: RedeemKind,
    val user: String? = null,
    val balance: Double? = null,
    val permlink: String = "",
    /** Promote: the `author/permlink` paths matching what is typed (RN promoteView's Autocomplete); tap one to take it. */
    val suggestions: List<String> = emptyList(),
    val prices: List<DurationPrice> = emptyList(),
    val days: Int = 0,
    val boostedUntil: String? = null,
    val pricesLoading: Boolean = false,
    /** The prices, or whether a Boost+ runs already, could not be read. */
    val pricesFailed: Boolean = false,
    /** The balance could not be read, now or before. */
    val balanceFailed: Boolean = false,
    val prompt: TradePrompt? = null,
    val actionId: String? = null,
    val phase: SendPhase? = null,
    val closed: Boolean = false,
) {
    val price: Double? get() = prices.firstOrNull { it.duration == days }?.price

    val priceText: String get() = price?.let { RedeemCopy.points(LocaleFormat.toFixed(it, 0)) } ?: "--"

    /** Something the form cannot do without is missing: said with a Retry ([RedeemModel.retry]). */
    val readFailed: Boolean get() = pricesFailed || balanceFailed

    val insufficient: Boolean get() = price != null && balance != null && price!! > balance

    val busy: Boolean get() = phase is SendPhase.Sending || phase is SendPhase.Checking

    val enabled: Boolean
        get() = !busy && actionId == null && price != null && balance != null && price!! <= balance &&
            (kind != RedeemKind.PROMOTE || permlink.contains('/')) && (kind != RedeemKind.BOOST_PLUS || boostedUntil == null)
}

/**
 * RN redeemScreen (PointsContainer + RedeemContainer): spends Ecency Points on a post promotion, a Boost+ for the
 * account or an RC top-up, each one active-key custom_json ([WalletOps.promote], [WalletOps.boostPlus],
 * [WalletOps.rcDelegation]) sent once per confirmation.
 */
class RedeemModel internal constructor(private val env: AppEnvironment, kind: RedeemKind, permlink: String) :
    StateModel<RedeemState>(RedeemState(kind, permlink = permlink), env.dispatchers) {
    private val owned = SendOwnership(env.walletSends)

    /** A send still running goes on without the screen and reports its outcome itself. */
    override fun close() {
        owned.closeAll()
        super.close()
    }

    private var started = false

    /** The balance's read: a newer one drops the older, whose answer may be from before a purchase. */
    private var balanceJob: Job? = null

    /**
     * The screen is shown: starts once, and coming back to it (from Get Points) reads the balance again (RN rcTopUp's
     * useFocusEffect).
     */
    fun start() {
        if (started) return refreshBalance()
        started = true
        scope.launch {
            env.session.awaitLoaded()
            val user = env.session.current.username ?: return@launch
            setState { it.copy(user = user) }
            refreshBalance()
            loadPrices(user)
        }
        scope.launch {
            env.walletSends.state.collect { s ->
                val id = current.actionId ?: return@collect
                val phase = s.sends[id]?.phase ?: return@collect
                if (phase != current.phase) onPhase(id, phase)
            }
        }
        scope.launch { env.events.collect { e -> if (e is AppEvent.SessionChanged && e.username != current.user) setState { it.copy(closed = true) } } }
        scope.launch { env.purchases.afterPointsBought(::refreshBalance) }
    }

    /** Reads again what is missing ([RedeemState.readFailed]). */
    fun retry() {
        val s = current
        val user = s.user ?: return
        if (s.balanceFailed) refreshBalance()
        if (s.pricesFailed) scope.launch { loadPrices(user) }
    }

    private suspend fun loadPrices(user: String) {
        val kind = current.kind
        if (kind == RedeemKind.PROMOTE) return setState { it.copy(prices = RedeemCopy.PROMOTE_PRICES, days = 1) }
        val boost = kind == RedeemKind.BOOST_PLUS
        setState { it.copy(pricesLoading = true, pricesFailed = false) }
        try {
            val prices = env.walletApi.prices(user, if (boost) "boost-plus-price" else "rc-delegation-price")
            // one that runs already refuses another: without that answer the form offers none
            val until = if (boost) env.walletApi.boostedUntil(user, user) else null
            val active = until?.let { boostEnd(it) }?.takeIf { it > env.nowMillis() }
            val usual = if (boost) 7 else 1
            setState {
                it.copy(
                    prices = prices, days = (prices.firstOrNull { p -> p.duration == usual } ?: prices.firstOrNull())?.duration ?: 0,
                    boostedUntil = active?.let { m -> ChainTime.fromEpochSeconds(m / 1000).substringBefore('T') },
                    // nothing is sold without a price: an empty list is no answer
                    pricesLoading = false, pricesFailed = prices.isEmpty(),
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ErrorReports.quiet(e, "redeem.prices")
            setState { it.copy(pricesLoading = false, pricesFailed = true) }
        }
    }

    private fun refreshBalance() {
        val user = current.user ?: return
        balanceJob?.cancel()
        setState { it.copy(balanceFailed = false) }
        balanceJob = scope.launch {
            val points = try {
                env.walletApi.points(user).first
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReports.quiet(e, "redeem.balance")
                return@launch setState { it.copy(balanceFailed = it.balance == null) }
            }
            setState { it.copy(balance = kotlin.math.round((points.replace(",", "").toDoubleOrNull() ?: 0.0) * 1000) / 1000) }
        }
    }

    private fun boostEnd(expires: String): Long? =
        expires.toLongOrNull() ?: runCatching { ChainTime.toEpochSeconds(expires.take(19)) * 1000 }.getOrNull()

    private var suggestJob: kotlinx.coroutines.Job? = null

    /**
     * RN promoteView `_handleOnPermlinkChange`: from 3 characters, half a second after the last keystroke, the search
     * API's paths for the text ([com.ecency.core.api.search.SearchApi.searchPath]); a newer keystroke drops the older
     * search and clears its paths at once, more than ten answers show the first seven, a failed search shows none.
     */
    fun setPermlink(text: String) {
        // the earlier text's paths go at once: a tap on one could replace what is typed now
        val typed = text.trim()
        setState { it.copy(permlink = typed, suggestions = emptyList()) }
        suggestJob?.cancel()
        if (current.kind != RedeemKind.PROMOTE || typed.length < SUGGEST_MIN_CHARS) return
        suggestJob = scope.launch {
            kotlinx.coroutines.delay(SUGGEST_DELAY_MILLIS)
            val paths = try {
                env.searchApi.searchPath(typed)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReports.quiet(e, "promote.searchPath")
                emptyList()
            }
            setState { it.copy(suggestions = if (paths.size > 10) paths.take(7) else paths) }
        }
    }

    /** Takes a suggested path ([RedeemState.suggestions]); the list closes. */
    fun pickSuggestion(path: String) {
        suggestJob?.cancel()
        // trimmed as typed text is: the search answers the text itself when it knows no path
        setState { it.copy(permlink = path.trim(), suggestions = emptyList()) }
    }

    fun setDays(days: Int) {
        if (current.prices.any { it.duration == days }) setState { it.copy(days = days) }
    }

    fun next() {
        val s = current
        if (!s.enabled) return
        val text = when (s.kind) {
            RedeemKind.PROMOTE -> RedeemCopy.PROMOTE_INFO
            RedeemKind.BOOST_PLUS -> RedeemCopy.CONFIRM_BOOST
            RedeemKind.RC_TOPUP -> RedeemCopy.RC_CONFIRM
        }
        setState { it.copy(prompt = TradePrompt.Confirm(text)) }
    }

    fun dismissPrompt() = setState { it.copy(prompt = null) }

    fun confirm() {
        val s = current
        if (s.prompt !is TradePrompt.Confirm) return
        val user = s.user ?: return
        // sending from here on: the post is read first, and nothing is confirmed a second time meanwhile
        setState { it.copy(prompt = null, phase = SendPhase.Sending) }
        scope.launch {
            val op: Operation = try {
                when (s.kind) {
                    RedeemKind.PROMOTE -> {
                        val (author, permlink) = s.permlink.removePrefix("@").split('/', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
                        // RN: the post must exist
                        if (env.api.hive.post(author, permlink) == null) {
                            setState { it.copy(phase = null, prompt = TradePrompt.Alert(WalletCopy.FAIL, RedeemCopy.NOT_EXISTING_POST)) }
                            return@launch
                        }
                        WalletOps.promote(user, author, permlink, s.days)
                    }
                    RedeemKind.BOOST_PLUS -> WalletOps.boostPlus(user, user, s.days)
                    RedeemKind.RC_TOPUP -> WalletOps.rcDelegation(user, s.days)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                setState { it.copy(phase = null, prompt = TradePrompt.Alert(WalletCopy.FAIL, AppError.from(e, "redeem.confirm").text)) }
                return@launch
            }
            val ops = WalletOps.ops(listOf(op))
            val actionId = env.idempotencyKey()
            setState { it.copy(actionId = actionId, phase = SendPhase.Sending) }
            env.walletSends.send(user, ops, OperationAuthority.required(ops), actionId)
            owned.owns(actionId)
        }
    }

    private fun onPhase(id: String, phase: SendPhase) {
        setState { it.copy(phase = phase) }
        when (phase) {
            is SendPhase.Done -> { owned.done(id); env.ui.toast(WalletCopy.SUCCESSFUL); env.wallet.refreshLater(); setState { it.copy(closed = true) } }
            // RN: the key warning and the message
            // may have gone through: blocked with the check your wallet message, never redeemed twice (#3703)
            is SendPhase.Failed -> if (phase.error.undecided) {
                owned.done(id)
                setState { it.copy(phase = SendPhase.Unconfirmed(phase.error.text)) }
            } else {
                owned.done(id); env.ui.toast("${WalletCopy.KEY_WARNING}\n${phase.error.text}", phase.error); setState { it.copy(actionId = null, phase = null) }
            }
            is SendPhase.Cancelled -> { owned.done(id); setState { it.copy(actionId = null, phase = null) } }
            else -> Unit
        }
    }

    private companion object {
        /** RN promoteView: no search under 3 characters, and one half a second after the last keystroke. */
        const val SUGGEST_MIN_CHARS = 3
        const val SUGGEST_DELAY_MILLIS = 500L
    }
}

// ---- tipping (RN components/tipping) ----

object TipCopy {
    val TITLE: String get() = L.tipping.send
    val TOKEN: String get() = L.tipping.currency
    val AMOUNT: String get() = L.wallet.amount
    val SEND: String get() = L.tipping.send
    val CONFIRM_TITLE: String get() = L.tipping.confirmTitle
    val INVALID: String get() = L.tipping.invalidAmount
    val SUCCESS: String get() = L.tipping.success
    val ERROR: String get() = L.tipping.error
    val EXISTING: String get() = L.tipping.existingTips
    val NO_TIPS: String get() = L.tipping.noTips
    val LOGIN_REQUIRED: String get() = L.native.tip.loginRequired
    val INSUFFICIENT: String get() = L.tipping.insufficientBalance

    fun supportAuthor(author: String) = L.tipping.sendTipTo(author = author)

    fun confirm(amount: String, currency: String, author: String) = L.tipping.confirmMessage(amount = amount, currency = currency, author = author)

    fun maxDecimals(n: Int) = L.native.tip.maxDecimals(n = n)

    /** RN tip memo. */
    /** The memo sent on chain with the tip (RN tippingDialog): fixed English, never the app language. */
    fun memo(author: String, permlink: String) = "Tip for @$author/$permlink"
}

data class TipCurrency(val symbol: String, val precision: Int, val balance: String, val engine: Boolean)

data class TipState(
    val author: String,
    val permlink: String,
    val user: String? = null,
    val currencies: List<TipCurrency> = listOf(TipCurrency("HIVE", 3, "", false), TipCurrency("HBD", 3, "", false), TipCurrency("POINTS", 3, "", false)),
    val currency: String = "HIVE",
    val amount: String = "",
    val tipsCount: Int = 0,
    val tipsTotals: List<Pair<String, String>> = emptyList(),
    val confirming: Boolean = false,
    val actionId: String? = null,
    val phase: SendPhase? = null,
    val closed: Boolean = false,
) {
    val selected: TipCurrency get() = currencies.firstOrNull { it.symbol == currency } ?: currencies.first()

    val amountValid: Boolean
        get() {
            val d = Dec.of(amount) ?: return false
            val decimals = amount.substringAfter('.', "").length
            return !d.isZero && decimals <= selected.precision
        }

    /** More than the account holds; an unknown balance (not read yet, or not readable) refuses nothing. */
    val overBalance: Boolean
        get() {
            val held = Dec.of(selected.balance) ?: return false
            return (Dec.of(amount) ?: return false) > held
        }

    val busy: Boolean get() = phase is SendPhase.Sending || phase is SendPhase.Checking

    /** The sheet may go ([maySheetClose]). */
    val closable: Boolean get() = maySheetClose(phase)

    /** An amount or a tip under way: a link or a notification that opens leaves the sheet where it is. */
    val unsent: Boolean get() = amount.isNotEmpty() || !closable

    val sendEnabled: Boolean get() = user != null && amountValid && !overBalance && !busy && actionId == null
}

/**
 * RN tippingDialog + useSendTipMutation: a tip to a post's author in HIVE, HBD, POINTS or a Hive Engine token the
 * account holds, memo "Tip for @author/permlink", confirmed once and sent with one action id.
 */
class TipModel internal constructor(private val env: AppEnvironment, author: String, permlink: String) :
    StateModel<TipState>(TipState(author, permlink), env.dispatchers) {
    private val owned = SendOwnership(env.walletSends)

    /** A send still running goes on without the screen and reports its outcome itself. */
    override fun close() {
        owned.closeAll()
        super.close()
    }

    private var started = false

    fun start() {
        if (started) return
        started = true
        scope.launch {
            env.session.awaitLoaded()
            val user = env.session.current.username
            setState { it.copy(user = user) }
            launch {
                val tips = runCatching { env.walletApi.postTips(current.author, current.permlink) }.getOrNull()
                if (tips != null) setState { it.copy(tipsCount = tips.count, tipsTotals = tips.totals) }
            }
            if (user == null) return@launch
            val all = runCatching { env.walletApi.portfolio(user, env.wallet.current.currency.code, onlyEnabled = false) }.getOrDefault(emptyList())
            fun bal(sym: String) = all.firstOrNull { it.symbol == sym && !it.unread }?.let { Amounts.fixed(Num.fixed(it.liquid ?: it.balance, 3), 3) }.orEmpty()
            // a token's `balance` counts the staked part too, which cannot be sent
            val engine = all.filter { it.layer == AssetLayer.ENGINE }.map { it to (it.liquid ?: it.balance) }.filter { (_, free) -> free > 0 }.sortedBy { (it, _) -> it.symbol }
                .map { (it, free) ->
                    val precision = it.precision.takeIf { p -> p in 0..8 } ?: 8
                    // fixed first: a Double prints a small or a large number with an exponent, which is no amount
                    TipCurrency(it.symbol, precision, Amounts.tokenQuantity(Num.fixed(free, precision), precision), true)
                }
            setState { s ->
                s.copy(currencies = listOf(TipCurrency("HIVE", 3, bal("HIVE"), false), TipCurrency("HBD", 3, bal("HBD"), false), TipCurrency("POINTS", 3, bal("POINTS"), false)) + engine)
            }
        }
        scope.launch {
            env.walletSends.state.collect { s ->
                val id = current.actionId ?: return@collect
                val phase = s.sends[id]?.phase ?: return@collect
                if (phase != current.phase) onPhase(id, phase)
            }
        }
    }

    fun setCurrency(symbol: String) {
        if (current.busy || current.currencies.none { it.symbol == symbol }) return
        setState { it.copy(currency = symbol, amount = Amounts.capDecimals(it.amount, it.currencies.first { c -> c.symbol == symbol }.precision)) }
    }

    /** RN: comma to dot ([Amounts.typedText]: also the language's digits), digits and one dot only, decimals capped at the token's precision. */
    fun setAmount(text: String) {
        if (current.busy) return
        val t = Amounts.typedText(text)
        if (!Regex("^[0-9]*\\.?[0-9]*$").matches(t)) return
        if (t.substringAfter('.', "").length > current.selected.precision) return
        setState { it.copy(amount = t) }
    }

    fun send() {
        if (!current.sendEnabled) return
        setState { it.copy(confirming = true) }
    }

    fun dismissConfirm() = setState { it.copy(confirming = false) }

    fun confirm() {
        val s = current
        if (!s.confirming) return
        // the balance may have been read while the question was open: the sheet below says why nothing is sent
        if (s.overBalance) return dismissConfirm()
        val user = s.user ?: return
        val c = s.selected
        val memo = TipCopy.memo(s.author, s.permlink)
        val op = try {
            val amount = Amounts.fixed(s.amount, c.precision)
            if (Dec.of(amount)?.isZero != false) throw IllegalArgumentException(TipCopy.INVALID)
            when {
                c.engine -> WalletOps.engine(user, WalletOps.EngineAction.TRANSFER, c.symbol, s.author, Amounts.tokenQuantity(amount, c.precision), memo)
                c.symbol == "POINTS" -> WalletOps.pointTransfer(user, s.author, "$amount POINT", memo)
                else -> WalletOps.transfer(user, s.author, "$amount ${c.symbol}", memo)
            }
        } catch (e: Exception) {
            ErrorReports.handled(e, "tip.confirm")
            env.ui.toast(TipCopy.ERROR)
            setState { it.copy(confirming = false) }
            return
        }
        val ops = WalletOps.ops(listOf(op))
        val actionId = env.idempotencyKey()
        setState { it.copy(confirming = false, actionId = actionId, phase = SendPhase.Sending) }
        // the post counts a tip that went through, also when the chain said so after this sheet closed
        env.walletSends.afterSuccess(actionId) { env.tipped.tryEmit(com.ecency.core.api.model.PostKey(s.author, s.permlink)) }
        env.walletSends.send(user, ops, OperationAuthority.required(ops), actionId)
        owned.owns(actionId)
    }

    private fun onPhase(id: String, phase: SendPhase) {
        setState { it.copy(phase = phase) }
        when (phase) {
            is SendPhase.Done -> { owned.done(id); env.ui.toast(TipCopy.SUCCESS); env.wallet.refreshLater(); setState { it.copy(closed = true) } }
            // the reason under RN's "Failed to send tip" (balance, missing key, a node refusal), as the other wallet sends do
            is SendPhase.Failed -> { owned.done(id); env.ui.toast("${TipCopy.ERROR}\n${phase.error.text}", phase.error); setState { it.copy(closed = true) } }
            is SendPhase.Cancelled -> { owned.done(id); setState { it.copy(actionId = null, phase = null) } }
            else -> Unit
        }
    }
}

// ---- manage assets (RN screens/assetsSelect) ----

data class SelectableAsset(val symbol: String, val name: String, val iconUrl: String?, val layer: AssetLayer) {
    /** A coin of another chain and a Hive Engine token can have one symbol: each is a row of its own. */
    val key: String get() = "${layer.value}:$symbol"
}

data class ManageAssetsState(
    val user: String? = null,
    val selected: List<SelectableAsset> = emptyList(),
    val available: List<SelectableAsset> = emptyList(),
    val query: String = "",
    val isLoading: Boolean = true,
    /** The account's tokens or its balances could not be read: no lists and nothing to save until a [ManageAssetsModel.retry] reads them. */
    val loadError: AppError? = null,
    val saving: Boolean = false,
    val error: String? = null,
    val closed: Boolean = false,
) {
    /** RN search: symbol or name; selected tokens always stay visible. */
    val visibleAvailable: List<SelectableAsset>
        get() = if (query.isBlank()) available else available.filter { it.symbol.contains(query.trim(), true) || it.name.contains(query.trim(), true) }
}

/**
 * RN AssetsSelect: which Hive Engine and chain tokens the Wallet tab shows and in which order, saved on chain in
 * `profile.tokens` (account_update2 through the guarded profile write path), as RN: HIVE entries never written,
 * CHAIN entries kept with their `meta.show`, ENGINE entries in the selection order. The tokens come from the guarded
 * read ([ProfileWrites.checkedBase]) both times (beyond RN): at opening, where a read that failed or lost the profile is
 * an error and never an empty selection, and at saving ([toWrite]).
 */
class ManageAssetsModel internal constructor(private val env: AppEnvironment) : StateModel<ManageAssetsState>(ManageAssetsState(), env.dispatchers) {
    /** The account's tokens as this screen showed them. */
    private var existing: List<ProfileToken> = emptyList()

    /** The rows switched here since the read: their place is this screen's choice, whatever changed elsewhere. */
    private val touched = mutableSetOf<SelectableAsset>()
    private var started = false

    fun start() {
        if (started) return
        started = true
        load()
    }

    /** Reads the account's tokens again after a [ManageAssetsState.loadError]. */
    fun retry() {
        if (current.loadError != null) load()
    }

    private fun load() {
        setState { it.copy(isLoading = true, loadError = null) }
        touched.clear()
        scope.launch {
            env.session.awaitLoaded()
            val user = env.session.current.username ?: return@launch
            setState { it.copy(user = user) }
            val all = try {
                existing = tokensOf(ProfileWrites.checkedBase(env, user).base.profile)
                env.walletApi.portfolio(user, env.wallet.current.currency.code, onlyEnabled = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // also a node that does not know the account: it is signed in, so another one may
                setState { it.copy(isLoading = false, loadError = AppError.from(e, "manageAssets.load").copy(retryable = true)) }
                return@launch
            }
            val selectable = all.filter { it.layer != AssetLayer.HIVE && it.layer != AssetLayer.POINTS }.map(::selectable).toMutableList()
            // RN: engine balances the portfolio did not list can still be picked, but none named like a coin
            runCatching { env.walletApi.engineBalances(user) }.getOrNull()?.keys?.forEach { sym ->
                if (selectable.none { it.symbol == sym } && !PortfolioItem.isTaken(sym, all)) selectable += SelectableAsset(sym, sym, null, AssetLayer.ENGINE)
            }
            // the profile says what an entry is, the balances only its name and logo: an engine token may have an external wallet's symbol
            val selected = existing.filter { it.show && it.type != "HIVE" && it.symbol != "SPK" }.map { t ->
                val layer = if (t.type == "CHAIN") AssetLayer.CHAIN else AssetLayer.ENGINE
                val known = selectable.firstOrNull { it.symbol == t.symbol && it.layer == layer }
                SelectableAsset(t.symbol, known?.name ?: t.symbol, known?.iconUrl, layer)
            }
            // the wallet shows the coin when both have one symbol, so no token is offered beside a coin that is shown
            fun offered(a: SelectableAsset) = selected.none { s -> s.key == a.key || s.symbol == a.symbol && s.layer == AssetLayer.CHAIN }
            setState { it.copy(selected = selected, available = selectable.filter(::offered), isLoading = false) }
        }
    }

    private fun tokensOf(profile: JsValue.Obj): List<ProfileToken> =
        ProfileToken.fromMetadata(kotlinx.serialization.json.JsonPrimitive(JsValue.stringify(JsValue.Obj(mapOf("profile" to profile)))))

    private fun selectable(p: PortfolioItem) = SelectableAsset(p.symbol, p.name, p.iconUrl, p.layer)

    fun setQuery(q: String) = setState { it.copy(query = q) }

    fun toggle(asset: SelectableAsset) = setState { s ->
        val sel = s.selected.firstOrNull { it.key == asset.key }
        if (sel != null) {
            touched += sel
            s.copy(selected = s.selected - sel, available = listOf(sel) + s.available)
        } else {
            val a = s.available.firstOrNull { it.key == asset.key } ?: return@setState s
            s.copy(selected = s.selected + a, available = s.available - a)
        }
    }

    /** Drag reorder of the selected set. */
    fun move(from: Int, to: Int) = setState { s ->
        if (from !in s.selected.indices || to !in s.selected.indices) return@setState s
        val list = s.selected.toMutableList()
        val item = list.removeAt(from)
        list.add(to, item)
        s.copy(selected = list)
    }

    /**
     * The tokens to write over [fresh], the account's as just read: the external wallets with their own data (address), shown
     * or not as picked here, then the picked Hive Engine tokens in their order. What this screen did not show, because it was
     * added elsewhere since it opened, stays as it is; what was removed elsewhere is not written back, unless it was switched here.
     */
    private fun toWrite(fresh: List<ProfileToken>, selected: List<SelectableAsset>): JsValue.Arr {
        fun picked(t: ProfileToken, layer: AssetLayer) = selected.any { it.symbol == t.symbol && it.layer == layer }
        fun added(t: ProfileToken) = existing.none { it.symbol == t.symbol && it.type == t.type }
        fun removed(a: SelectableAsset) =
            a !in touched && existing.any { it.type == "ENGINE" && it.symbol == a.symbol && it.show } && fresh.none { it.type == "ENGINE" && it.symbol == a.symbol }
        fun raw(t: ProfileToken) = t.raw?.let { JsValue.from(it) as? JsValue.Obj }?.copy() ?: engineEntry(t.symbol)
        val chain = fresh.filter { it.type == "CHAIN" }.map { t ->
            if (added(t)) return@map raw(t)
            raw(t).also { entry ->
                entry["meta"] = ((entry["meta"] as? JsValue.Obj)?.copy() ?: JsValue.Obj()).also { it["show"] = JsValue.Bool(picked(t, AssetLayer.CHAIN)) }
            }
        }
        val engine = selected.filter { it.layer == AssetLayer.ENGINE && !removed(it) }.map { engineEntry(it.symbol) }
        val elsewhere = fresh.filter { it.type == "ENGINE" && added(it) && !picked(it, AssetLayer.ENGINE) }.map(::raw)
        return JsValue.Arr(chain + engine + elsewhere)
    }

    private fun engineEntry(symbol: String) =
        JsValue.Obj(mapOf("symbol" to JsValue.Str(symbol), "type" to JsValue.Str("ENGINE"), "meta" to JsValue.Obj(mapOf("show" to JsValue.Bool(true)))))

    fun confirm() {
        val s = current
        val user = s.user ?: return
        if (s.saving || s.isLoading || s.loadError != null) return
        setState { it.copy(saving = true, error = null) }
        scope.launch {
            try {
                val checked = ProfileWrites.checkedBase(env, user)
                // the whole profile, not only its tokens: one still in the old json_metadata moves along
                val profile = checked.base.profile.copy()
                profile["tokens"] = toWrite(tokensOf(profile), s.selected)
                ProfileWrites.broadcast(env, user, checked, profile)
                env.wallet.setSelection(user, tokensOf(profile))
                env.wallet.refreshLater()
                setState { it.copy(saving = false, closed = true) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is com.ecency.core.auth.AuthException.Cancelled) setState { it.copy(saving = false) }
                else setState { it.copy(saving = false, error = "${WalletCopy.UPDATE_TOKENS_FAILED} ${AppError.from(e, "manageAssets.save").text}") }
            }
        }
    }

    fun dismissError() = setState { it.copy(error = null) }
}
