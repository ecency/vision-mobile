package com.ecency.core.app

import com.ecency.core.api.broadcast.HiveBroadcaster
import com.ecency.core.api.broadcast.WalletOps
import com.ecency.core.api.wallet.AssetLayer
import com.ecency.core.api.wallet.CoinActivity
import com.ecency.core.api.wallet.Delegation
import com.ecency.core.api.wallet.HistoryCategory
import com.ecency.core.api.wallet.PortfolioItem
import com.ecency.core.api.wallet.RecurrentSchedule
import com.ecency.core.api.wallet.Vests
import com.ecency.core.api.wallet.WalletHistory
import com.ecency.core.auth.OperationAuthority
import com.ecency.core.hive.ChainTime
import com.ecency.core.l10n.Bidi
import com.ecency.core.l10n.L
import com.ecency.core.l10n.LocaleFormat
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException

/** A value row of the coin summary (RN CoinBasics): value then label; [opens] a delegations or recurrent list. */
data class SummaryRow(val label: String, val value: String, val opens: DetailsSheet? = null)

/** What a tap on a summary row opens. */
enum class DetailsSheet { OUTGOING_DELEGATIONS, INCOMING_DELEGATIONS, RECURRENT_TRANSFERS }

/** Where an asset action goes (RN assetDetailsScreen _onActionPress). */
sealed interface AssetAction {
    /** The server's action id ("transfer", "delegate_vesting_shares", ...). Not `id`: Swift sees every `id` of the core mangled together. */
    val actionName: String
    val label: String get() = WalletCopy.label(actionName)

    /** The transfer screen: [kind] for TransferModel, or one of the special screens by [transferType]. */
    data class Transfer(override val actionName: String, val transferType: String, val fund: String, val layer: AssetLayer) : AssetAction

    data class Trade(override val actionName: String, val fund: String) : AssetAction

    /** RN Redeem: "promote" or "boost_plus". */
    data class Redeem(override val actionName: String, val redeemType: String) : AssetAction

    data class Receive(override val actionName: String, val symbol: String, val address: String?) : AssetAction

    /** Where the button goes. */
    val screen: AppScreen
        get() = when (this) {
            is Transfer -> AppScreen.Transfer(transferType, fund, layer.value)
            is Trade -> AppScreen.Trade(fund)
            is Redeem -> AppScreen.Redeem(redeemType)
            is Receive -> AppScreen.Transfer("receive", symbol, AssetLayer.CHAIN.value, address.orEmpty())
        }
}

data class AssetDetailsState(
    val symbol: String,
    val account: String? = null,
    val asset: PortfolioItem? = null,
    val summary: List<SummaryRow> = emptyList(),
    val aprText: String? = null,
    val actions: List<AssetAction> = emptyList(),
    val pending: List<CoinActivity> = emptyList(),
    /** Open requests or schedules that no read has answered yet: [pending] and [recurrent] may lack some. */
    val requestsUnread: Boolean = false,
    val activities: List<CoinActivity> = emptyList(),
    val activitiesEnabled: Boolean = true,
    val isLoading: Boolean = false,
    val isLoadingMore: Boolean = false,
    val isRefreshing: Boolean = false,
    val historyFailed: Boolean = false,
    val endReached: Boolean = false,
    /** Hive layer: the operations the filter sheet or a category picked (null: the tab's full set). */
    val filter: List<String>? = null,
    /** Points: the history type asked for (web's points filter; 0 is every type). */
    val pointType: Int = 0,
    val recurrent: List<RecurrentSchedule> = emptyList(),
    /** The open order being cancelled or recurrent transfer being removed. */
    val busyKey: String? = null,
    val prompt: DetailsPrompt? = null,
    /** Encrypted memos read on this screen (#3633), by row key: in memory only, gone with the screen. */
    val decryptedMemos: Map<String, String> = emptyMap(),
    /** Whether the expanded row is shown, by row key. */
    val expanded: Set<String> = emptySet(),
    /** RN: the filter icon is shown for the hive layer only. */
    val filterable: Boolean = false,
    /** HIVE, HBD and HP have the balance analytics (RN). */
    val analyticsCoin: String? = null,
) {
    /** Nothing to show, and no older page that may have something. */
    val isEmpty: Boolean get() = !isLoading && !isLoadingMore && !historyFailed && activities.isEmpty() && !showsLoadMore

    /**
     * A button under the rows: older pages exist and none is being read. Scrolling to the end reads on by itself, but a read
     * whose pages held no row of the asset changes nothing on screen, so nothing asks again and the list would look complete.
     */
    val showsLoadMore: Boolean
        get() = account != null && activitiesEnabled && !endReached && !historyFailed && !isLoading && !isLoadingMore && !isRefreshing

    /** Hive layer: web's history categories this asset has (#2747); empty elsewhere. */
    val categories: List<HistoryCategory> get() = if (filterable) WalletHistory.categoriesFor(symbol) else emptyList()

    /** The category [filter] is, or null when the filter sheet picked another set. */
    val category: HistoryCategory? get() = WalletHistory.categoryOf(symbol, filter)

    /** Points: web's history types to filter by (0 first, for all). */
    val pointTypes: List<Int> get() = if (symbol == "POINTS") listOf(0) + WalletHistory.POINT_TYPES else emptyList()
}

sealed interface DetailsPrompt {
    data class CancelOrder(val orderId: Long) : DetailsPrompt

    data class DeleteRecurrent(val schedule: RecurrentSchedule) : DetailsPrompt {
        val question: String get() = RecurrentCopy.unsubscribe(schedule.to, schedule.amount)
    }
}

/**
 * RN assetDetailsScreen: the coin summary, the server's actions, pending requests (hive layer), the history (chain
 * history for HIVE, HBD and HP; Hive Engine history; Points history), the recurrent transfers (HIVE) and the order
 * cancel. Chain history pages arrive ascending: the list is deduped by index and ordered newest first
 * ([WalletHistory.order]); a page that adds no row is followed by the one after it, [MAX_AUTO_ADVANCE] times at most.
 */
class AssetDetailsModel internal constructor(private val env: AppEnvironment, val symbol: String) :
    StateModel<AssetDetailsState>(AssetDetailsState(symbol), env.dispatchers) {
    /** The history's read: one at a time. */
    private var job: Job? = null
    private val nextPage = NextPage(scope, ::loadMore)

    /** The open requests' and schedules' read, beside the history: paging does not wait for it. */
    private var requests: Job? = null
    private var nextStart: Long? = -1
    private var enginePage = 0
    private var raw = emptyList<CoinActivity>()
    private var started = false

    /** The schedules answered once: a later failed read keeps what that one had. */
    private var schedulesRead = false

    /**
     * The schedules ended and the orders cancelled here, by their chain id, and until when: a node a block behind lists them
     * once more. Past the end of the transaction a list that has one is right: no block took it.
     */
    private val ended = mutableMapOf<Long, Long>()
    private val cancelled = mutableMapOf<Long, Long>()

    /** The open requests by kind, each as its last good read had them: a failed read is not "none". */
    private val open = mutableMapOf<String, List<CoinActivity>>()

    /** The kinds of open requests, and the schedules, whose first good read is still to come after a failed one. */
    private val unread = mutableSetOf<String>()

    /** When the history on screen began to be read ([Freshness.stamp]). */
    private var readAt = Long.MIN_VALUE

    /**
     * The screen is shown (the apps call it on show and on every return to the foreground): starts once, and after a
     * long trip away reads the portfolio and the history again quietly (README "Foreground refresh").
     */
    fun start() {
        if (started) {
            if (job?.isActive != true && env.freshness.isStale(readAt)) refreshQuietly()
            return
        }
        started = true
        // the portfolio (asset, balances, fiat rates) comes from the app-wide wallet, started here when opened directly
        env.wallet.start()
        scope.launch {
            env.wallet.state.collect { w ->
                val item = w.item(symbol)
                if (item != null) setState { s -> s.withAsset(item, w.hivePerMVests) }
            }
        }
        scope.launch {
            env.events.collect { e ->
                if (e is AppEvent.SessionChanged && e.username != current.account) { job?.cancel(); requests?.cancel(); open.clear(); unread.clear(); schedulesRead = false; ended.clear(); cancelled.clear(); setState { AssetDetailsState(symbol) } }
                if (e is AppEvent.WalletSent && e.username == current.account) readAfterSend()
            }
        }
        load(refresh = false)
    }

    fun refresh() {
        env.wallet.refresh()
        load(refresh = true)
    }

    fun retryRequests() {
        val user = current.account ?: return
        unread.clear()
        setState { it.copy(requestsUnread = false) }
        loadRequests(user)
    }

    fun loadMore() {
        val s = current
        if (nextPage.mustWait(job, reload = !s.isLoadingMore && s.activities.isNotEmpty()) || s.endReached || !s.activitiesEnabled || s.isLoading) return
        job = scope.launch { page(first = false) }
    }

    /** The filter sheet's result (hive layer); null or a full set is "everything" (RN stores undefined). */
    fun setFilter(ops: List<String>?) {
        val all = WalletHistory.opsFor(symbol)
        val picked = ops?.filter { it in all }?.takeIf { it.isNotEmpty() && it.size < all.size }
        if (picked == current.filter) return
        setState { it.copy(filter = picked) }
        load(refresh = false)
    }

    /** A category chip: its operations as the history filter (All clears it). */
    fun setCategory(category: HistoryCategory) =
        setFilter(if (category == HistoryCategory.ALL) null else category.opsFor(symbol))

    /** A points type chip (0: every type): the API filters, as web's points page does. */
    fun setPointType(type: Int) {
        if (symbol != "POINTS" || type == current.pointType || (type != 0 && type !in WalletHistory.POINT_TYPES)) return
        setState { it.copy(pointType = type) }
        load(refresh = false)
    }

    fun toggle(key: String) = setState { it.copy(expanded = if (key in it.expanded) it.expanded - key else it.expanded + key) }

    /**
     * RN repeat button: the transfer screen prefilled with the other party, the amount (absolute) and the memo. The
     * amount and memo go through [AppEnvironment.transferPrefill] (never the saved navigation). Null when the row
     * cannot be repeated.
     */
    fun repeat(row: CoinActivity): AppScreen? {
        if (!row.repeatable) return null
        val me = current.account ?: return null
        val item = current.asset ?: return null
        val other = if (row.receiver != null && row.receiver != me) row.receiver else row.sender ?: return null
        val amount = row.value.trim().substringBefore(' ').removePrefix("-")
        val fund = if (item.layer == AssetLayer.POINTS) "POINT" else item.symbol
        val type = if (item.layer == AssetLayer.POINTS) "ecency_point_transfer" else "transfer"
        // an encrypted memo is repeated as its text once read (encrypted again on the way), never as the cipher text
        val memo = if (row.encryptedMemo) current.decryptedMemos[row.key]?.let { "#$it" }.orEmpty() else row.memo.orEmpty()
        env.transferPrefill = TransferPrefill(type, fund, other, amount, memo)
        return AppScreen.Transfer(type, fund, item.layer.value, other)
    }

    fun dismissPrompt() = setState { it.copy(prompt = null) }

    /**
     * #3633: reads [row]'s encrypted memo with a key of this account on the device (the memo key, else the posting or
     * active key that may have sent it). Kept in memory for this screen only; a memo no key here can read says so.
     */
    fun decryptMemo(row: CoinActivity) {
        val memo = row.memo?.takeIf { row.encryptedMemo } ?: return
        val user = current.account ?: return
        scope.launch {
            val text = kotlinx.coroutines.withContext(env.dispatchers.io) {
                val account = runCatching { env.vault.vault.account(user) }.getOrNull()
                listOfNotNull(account?.memoKey, account?.postingKey, account?.activeKey).filter { it.isNotEmpty() }.firstNotNullOfOrNull { wif ->
                    runCatching { com.ecency.core.hive.Memo.decode(com.ecency.core.hive.PrivateKey.fromWif(wif), memo) }.getOrNull()
                }
            }
            // the account changed meanwhile: its memo is not shown under another one
            if (current.account != user) return@launch
            if (text == null) env.ui.toast(TransferCopy.DECRYPT_MEMO_FAILED)
            else setState { it.copy(decryptedMemos = it.decryptedMemos + (row.key to text.removePrefix("#"))) }
        }
    }

    fun cancelOrder(orderId: Long) {
        if (current.busyKey != null) return
        setState { it.copy(prompt = DetailsPrompt.CancelOrder(orderId)) }
    }

    fun deleteRecurrent(schedule: RecurrentSchedule) {
        if (current.busyKey != null) return
        setState { it.copy(prompt = DetailsPrompt.DeleteRecurrent(schedule)) }
    }

    fun confirmPrompt() {
        val user = current.account ?: return
        when (val p = current.prompt) {
            is DetailsPrompt.CancelOrder -> send(user, "order:${p.orderId}", listOf(WalletOps.limitOrderCancel(user, p.orderId)), {
                cancelled[p.orderId] = env.nowMillis() + HiveBroadcaster.EXPIRATION_MILLIS
                showPending()
            }, null)
            is DetailsPrompt.DeleteRecurrent -> {
                val s = p.schedule
                val sym = Vests.symbol(s.amount).ifEmpty { "HIVE" }
                // RN useDeleteRecurrentTransferMutation: amount 0, the schedule's recurrence (at least 24 h), 2 executions.
                // With the schedule's pair id, which names the one that ends.
                val op = WalletOps.recurrentTransfer(user, s.to, "0.000 $sym", TransferCopy.deletionMemo(s.memo), maxOf(24, s.recurrence), 2, s.pairId)
                send(user, "recurrent:${s.key}", listOf(op), {
                    env.ui.toast(RecurrentCopy.DELETE_SUCCESS)
                    ended[s.id] = env.nowMillis() + HiveBroadcaster.EXPIRATION_MILLIS
                    showRecurrent(current.recurrent)
                }) { e -> RecurrentCopy.deleteFailed(e) }
            }
            null -> Unit
        }
        setState { it.copy(prompt = null) }
    }

    private fun send(user: String, key: String, ops: List<com.ecency.core.hive.Operation>, success: () -> Unit, failure: ((String) -> String)?) {
        val json = WalletOps.ops(ops)
        val actionId = env.idempotencyKey()
        setState { it.copy(busyKey = key) }
        env.walletSends.send(user, json, OperationAuthority.required(json), actionId) { final ->
            kotlinx.coroutines.withContext(env.dispatchers.main) {
                env.walletSends.disown(actionId)
                setState { it.copy(busyKey = null) }
                when (val p = final.phase) {
                    is SendPhase.Done -> {
                        success()
                        // the balances, the history, the requests and the schedules again once the chain had time to take it
                        env.wallet.refreshLater()
                    }
                    is SendPhase.Failed -> env.ui.toast(failure?.invoke(p.error.text) ?: WalletCopy.operationFailed(WalletCopy.label(SigningModel.operationName(json)), p.error.text), p.error)
                    is SendPhase.Unconfirmed -> env.ui.toast(p.message)
                    else -> Unit
                }
            }
        }
    }

    private fun load(refresh: Boolean) {
        job?.cancel()
        nextStart = -1
        enginePage = 0
        raw = emptyList()
        readAt = env.freshness.stamp()
        setState { it.copy(isLoading = !refresh, isRefreshing = refresh, historyFailed = false, endReached = false, activities = if (refresh) it.activities else emptyList()) }
        job = scope.launch {
            env.session.awaitLoaded()
            val user = env.session.current.username ?: return@launch
            setState { it.copy(account = user) }
            val layer = layer()
            if (layer == AssetLayer.HIVE) loadRequests(user)
            if (layer == AssetLayer.CHAIN) {
                setState { it.copy(activitiesEnabled = false, isLoading = false, isRefreshing = false) }
                return@launch
            }
            page(first = true, layer = layer)
        }
    }

    private fun loadRequests(user: String) {
        requests?.cancel()
        requests = scope.launch {
            // none of them is in Hive Power
            if (symbol != "HP") launch { loadPending(user) }
            if (symbol == "HIVE") launch { loadRecurrent(user) }
        }
    }

    private fun layer(): AssetLayer = env.wallet.current.item(symbol)?.layer
        ?: if (symbol in setOf("HIVE", "HBD", "HP")) AssetLayer.HIVE else if (symbol == "POINTS") AssetLayer.POINTS else AssetLayer.ENGINE

    private suspend fun page(first: Boolean, layer: AssetLayer? = null) {
        val user = current.account ?: return
        val l = layer ?: current.asset?.layer ?: AssetLayer.HIVE
        if (!first) setState { it.copy(isLoadingMore = true) }
        try {
            val end = fetch(user, l)
            setState { it.copy(activities = raw, endReached = end, isLoading = false, isLoadingMore = false, isRefreshing = false, historyFailed = false) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ErrorReports.quiet(e, "assetDetails.history")
            setState { it.copy(isLoading = false, isLoadingMore = false, isRefreshing = false, historyFailed = true) }
        }
    }

    /** The next rows of [user]'s history on [l] into [raw]; true when its last page was read. */
    private suspend fun fetch(user: String, l: AssetLayer): Boolean = when (l) {
        AssetLayer.POINTS -> {
            raw = env.walletApi.pointHistory(user, current.pointType).map(WalletHistory::groomPoints)
            true
        }
        AssetLayer.ENGINE -> {
            val rows = env.walletApi.engineHistory(user, symbol, PAGE, PAGE * enginePage)
            enginePage++
            raw = WalletHistory.orderEngine(raw + rows.mapNotNull(WalletHistory::groomEngine))
            rows.isEmpty()
        }
        AssetLayer.HIVE -> {
            val ops = WalletHistory.resolveOps(symbol, current.filter)
            val perMVests = env.wallet.current.hivePerMVests.takeIf { it > 0 } ?: env.walletApi.hivePerMVests()
            val before = raw.size
            // the chain filters by operation, the page then by asset: one of only HBD transfers adds no row to HIVE. RN
            // went on by itself only while the list was empty, so a list with rows ended at such a page
            for (page in 0..MAX_AUTO_ADVANCE) {
                val start = nextStart ?: break
                val rows = env.walletApi.history(user, start, PAGE, ops)
                nextStart = WalletHistory.nextStart(rows)
                raw = WalletHistory.order(raw + WalletHistory.page(rows, symbol, ops, perMVests))
                if (raw.size > before) break
            }
            nextStart == null
        }
        AssetLayer.CHAIN -> true
    }

    /**
     * README "Foreground refresh": the portfolio and the history again without a spinner, the history as far as it was
     * scrolled (RN's refetch reads every loaded page), swapped in when it arrived; a failure keeps the rows on screen.
     */
    private fun refreshQuietly() {
        val user = current.account ?: return
        val shown = current.activities.size
        val stamp = env.freshness.stamp()
        env.wallet.refreshQuietly()
        job = scope.launch {
            val layer = layer()
            if (layer == AssetLayer.HIVE) loadRequests(user)
            if (layer == AssetLayer.CHAIN || !current.activitiesEnabled) {
                readAt = stamp
                return@launch
            }
            val kept = Cursor(nextStart, enginePage, raw)
            nextStart = -1
            enginePage = 0
            raw = emptyList()
            try {
                var end = fetch(user, layer)
                while (!end && raw.size < shown) end = fetch(user, layer)
                readAt = stamp
                setState { it.copy(activities = raw, endReached = end, historyFailed = false) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReports.quiet(e, "assetDetails.autoAdvance")
                nextStart = kept.nextStart
                enginePage = kept.enginePage
                raw = kept.raw
            }
        }
    }

    private var sendRead: Job? = null

    /**
     * The account's own send landed ([AppEvent.WalletSent]): the history is read again quietly, so the send shows on top
     * without a pull (live test: the balance moved, the rows did not). A node that has no new row yet is asked once more.
     */
    private fun readAfterSend() {
        sendRead?.cancel()
        sendRead = scope.launch {
            repeat(SEND_READS) { attempt ->
                if (attempt > 0) kotlinx.coroutines.delay(WalletModel.AFTER_BROADCAST_DELAY_MILLIS)
                job?.join()
                val top = current.activities.firstOrNull()?.key
                refreshQuietly()
                job?.join()
                if (current.activities.firstOrNull()?.key != top) return@launch
            }
        }
    }

    /** Where the history's paging stood, put back when a quiet refresh failed. */
    private class Cursor(val nextStart: Long?, val enginePage: Int, val raw: List<CoinActivity>)

    /** RN usePendingRequestsQuery: savings withdrawals, conversions and open orders that name the symbol, soonest first. */
    private suspend fun loadPending(user: String) {
        val api = env.walletApi
        val asked = env.nowMillis()
        suspend fun read(kind: String, rows: suspend () -> List<CoinActivity>) {
            open[kind] = request(kind, known = kind in open, rows) ?: return
        }
        kotlinx.coroutines.coroutineScope {
            launch {
                read("savings") {
                    api.savingsWithdrawals(user).filter { it.amount.contains(symbol) }.map {
                        CoinActivity("withdraw_savings", AppIcon.SWAP, it.amount, it.complete, it.requestId, details = L.native.walletHistory.fromTo(from = it.from, to = it.to), memo = it.memo.ifEmpty { null })
                    }
                }
            }
            launch {
                read("conversions") {
                    api.conversions(user).filter { it.amount.contains(symbol) }.map {
                        CoinActivity("convert_request", AppIcon.HOURGLASS_FULL, it.amount, it.date, it.requestId)
                    }
                }
            }
            launch {
                read("collateralizedConversions") {
                    api.collateralizedConversions(user).filter { it.amount.contains(symbol) }.map {
                        CoinActivity("collateralized_convert_request", AppIcon.HOURGLASS_FULL, it.amount, it.date, it.requestId)
                    }
                }
            }
            launch {
                read("orders") {
                    api.openOrders(user).filter { it.base.contains(symbol) || it.quote.contains(symbol) }.map {
                        CoinActivity(
                            "open_order", AppIcon.REORDER, if (it.base.contains(symbol)) it.base else it.quote, it.created, it.orderId,
                            details = "@ ${it.base} = ${it.quote}", expires = it.expiration, cancelable = true,
                        )
                    }
                }
            }
        }
        cancelled.values.removeAll { it < asked }
        showPending()
    }

    /** One read of [kind], null when it failed. That is said unless an earlier one is [known]: its rows stay then. */
    private suspend fun <T : Any> request(kind: String, known: Boolean, read: suspend () -> T): T? {
        val answer = try {
            read()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ErrorReports.quiet(e, "assetDetails.requests")
            null
        }
        if (answer != null || known) unread -= kind else unread += kind
        setState { it.copy(requestsUnread = unread.isNotEmpty()) }
        return answer
    }

    private fun showPending() = setState {
        val rows = open.values.flatten().filterNot { r -> r.cancelable && r.trxIndex in cancelled }
        // each request is one row
        it.copy(pending = rows.distinctBy { r -> r.key to r.textKey }.sortedBy { r -> sortTime(r.expires?.takeIf { e -> e.isNotEmpty() } ?: r.created) })
    }

    private fun sortTime(t: String): Long = runCatching { ChainTime.toEpochSeconds(t.take(19)) }.getOrDefault(Long.MAX_VALUE)

    private suspend fun loadRecurrent(user: String) {
        val asked = env.nowMillis()
        val list = request(SCHEDULES, known = schedulesRead) { env.walletApi.recurrentTransfers(user) } ?: return
        if (current.account != user) return
        schedulesRead = true
        ended.values.removeAll { it < asked }
        // RN: the HIVE summary counts HIVE schedules only
        showRecurrent(list.filter { r -> Vests.symbol(r.amount) == "HIVE" })
    }

    private fun showRecurrent(list: List<RecurrentSchedule>) =
        setState { it.copy(recurrent = list.filterNot { r -> r.id in ended }).withAsset(it.asset, env.wallet.current.hivePerMVests) }

    private fun AssetDetailsState.withAsset(item: PortfolioItem?, hivePerMVests: Double): AssetDetailsState {
        item ?: return this
        val currency = env.wallet.current.currency
        // none of an unread balance's figures says anything
        val summary = if (item.unread) emptyList() else buildList {
            if (item.symbol != "HP") add(SummaryRow(WalletCopy.BALANCE, WalletFormat.amount(item.liquid ?: item.balance, item)))
            item.staked?.takeIf { it > 0 }?.let { add(SummaryRow(WalletCopy.STAKED, WalletFormat.amount(it, item))) }
            item.savings?.takeIf { it > 0 }?.let { add(SummaryRow(WalletCopy.SAVINGS, WalletFormat.amount(it, item))) }
            item.fiatRate?.let { add(SummaryRow(WalletCopy.ESTIMATED_VALUE, "~" + WalletFormat.fiat(item.balance * it, currency))) }
            item.extraData.forEach { e ->
                val opens = when (e.dataKey) {
                    "delegated_hive_power" -> DetailsSheet.OUTGOING_DELEGATIONS
                    "received_hive_power" -> DetailsSheet.INCOMING_DELEGATIONS
                    else -> null
                }
                add(SummaryRow(WalletCopy.extraLabel(e.dataKey, e.subValue), e.value, opens))
            }
            val total = recurrent.sumOf { Vests.amount(it.amount) }
            if (total > 0) add(SummaryRow(WalletCopy.TOTAL_RECURRENT, LocaleFormat.toFixed(total, 3) + " " + item.symbol, DetailsSheet.RECURRENT_TRANSFERS))
        }
        val actions = item.actions.filter { it != "recurrent_transfer" && (!item.unread || it == "receive") }.map { id -> action(item, id) }
        return copy(
            asset = item, summary = summary, actions = actions, aprText = item.apr?.let(WalletFormat::apr),
            activitiesEnabled = item.layer != AssetLayer.CHAIN, filterable = item.layer == AssetLayer.HIVE,
            analyticsCoin = when (item.symbol) { "HIVE" -> "HIVE"; "HBD" -> "HBD"; "HP" -> "VESTS"; else -> null },
        )
    }

    /** RN _onActionPress routing. */
    private fun action(item: PortfolioItem, id: String): AssetAction = when {
        item.layer == AssetLayer.POINTS && (id == "promote" || id == "boost") -> AssetAction.Redeem(id, if (id == "promote") "promote" else "boost_plus")
        item.layer == AssetLayer.POINTS -> AssetAction.Transfer(id, if (id == "ecency_point_transfer") "ecency_point_transfer" else id, "POINT", item.layer)
        item.layer == AssetLayer.HIVE && id == "swap_token" -> AssetAction.Trade(id, item.symbol)
        id == "receive" -> AssetAction.Receive(id, item.symbol, item.address)
        else -> AssetAction.Transfer(id, id, item.symbol, item.layer)
    }

    companion object {
        private const val SCHEDULES = "schedules"

        /** RN ACTIVITIES_FETCH_LIMIT. */
        const val PAGE = 100

        /** RN MAX_AUTO_ADVANCE_PAGES: how many more pages one read goes on for while none of them adds a row. */
        const val MAX_AUTO_ADVANCE = 5

        /** Reads of the history after the account's own send: the first, and one more when a node lagged. */
        const val SEND_READS = 2
    }
}

/** RN en-US `recurrent.*`. */
object RecurrentCopy {
    val DELETE_SUCCESS: String get() = L.recurrent.deleteSuccess

    fun title(total: Int) = L.recurrent.title(total = total.toString())

    fun transferIn(time: String) = L.recurrent.transferIn(time = time)

    fun remaining(executions: Int) = L.native.plurals.recurrent.remainingExecutions(executions = executions)

    /** The question before a schedule ends. Names the amount too, as one person can have several schedules. */
    fun unsubscribe(username: String, amount: String) =
        "${L.native.recurrent.unsubscribeConfirmation(username = username)}\n${TransferCopy.AMOUNT}: ${Bidi.inUi(amount)}"

    fun deleteFailed(error: String) = L.recurrent.deleteFailed(error = error)

    /** The chain sends both counts as text; a count that is not a whole number reads as 0. */
    fun scheduleSummary(executions: String, hours: String) =
        L.native.plurals.recurrent.scheduleSummary(executions = executions.toIntOrNull() ?: 0, hours = hours.toIntOrNull() ?: 0)
}

data class DelegationsState(
    val sheet: DetailsSheet,
    val rows: List<DelegationRow> = emptyList(),
    /** The last read of the delegations on their way back failed: [rows] have none of them, or those of an earlier read. */
    val expiringUnread: Boolean = false,
    val query: String = "",
    val isLoading: Boolean = false,
    val error: AppError? = null,
) {
    val title: String get() = WalletCopy.label(if (sheet == DetailsSheet.OUTGOING_DELEGATIONS) "delegated_hive_power" else "received_hive_power") + " (${rows.size})"

    val visible: List<DelegationRow> get() = if (query.isBlank()) rows else rows.filter { it.account.contains(query.trim().lowercase()) }
}

/** One delegation row: HP text, a date when known, and for an expiring one the time left. */
data class DelegationRow(val account: String, val hp: String, val date: String?, val expiring: Boolean, val timeLeft: String?, val updatable: Boolean)

/** RN delegationsModal: outgoing (with the ones in their cooldown) or incoming delegations, searchable. */
class DelegationsModel internal constructor(private val env: AppEnvironment, private val account: String, sheet: DetailsSheet) :
    StateModel<DelegationsState>(DelegationsState(sheet), env.dispatchers) {
    /** As the last good read had them. */
    private var expiring = emptyList<Delegation>()

    fun start() = refresh()

    fun setQuery(q: String) = setState { it.copy(query = q) }

    private suspend fun readExpiring(): Boolean = try {
        expiring = env.walletApi.expiringDelegations(account)
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ErrorReports.quiet(e, "delegations.expiring")
        false
    }

    fun refresh() {
        setState { it.copy(isLoading = true, error = null) }
        scope.launch {
            try {
                val rate = env.wallet.current.hivePerMVests.takeIf { it > 0 } ?: env.walletApi.hivePerMVests()
                val list: List<Delegation> = if (current.sheet == DetailsSheet.OUTGOING_DELEGATIONS) {
                    val outgoing = env.walletApi.outgoingDelegations(account)
                    val read = readExpiring()
                    setState { it.copy(expiringUnread = !read) }
                    outgoing + expiring
                } else {
                    env.walletApi.incomingDelegations(account)
                }
                val rows = list.map { d ->
                    DelegationRow(
                        account = d.account,
                        hp = LocaleFormat.toFixed(Vests.toHp(Vests.amount(d.vestingShares), rate), 3) + " HP",
                        date = d.timestamp?.takeIf { it.isNotEmpty() },
                        expiring = d.expiring,
                        timeLeft = if (d.expiring) timeLeft(d.timestamp) else null,
                        updatable = current.sheet == DetailsSheet.OUTGOING_DELEGATIONS && !d.expiring,
                    )
                }
                setState { it.copy(rows = rows, isLoading = false) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                setState { it.copy(isLoading = false, error = AppError.from(e, "delegations.load")) }
            }
        }
    }

    /** RN _formatTimeLeft. */
    private fun timeLeft(expiration: String?): String {
        val end = runCatching { ChainTime.toEpochSeconds(expiration.orEmpty().take(19)) * 1000 }.getOrNull() ?: return WalletCopy.EXPIRING_SOON
        val left = end - env.nowMillis()
        if (left <= 0) return WalletCopy.EXPIRING_SOON
        val days = left / 86_400_000
        val hours = left % 86_400_000 / 3_600_000
        val mins = left % 3_600_000 / 60_000
        return when {
            days > 0 -> WalletCopy.timeRemainingDays(days, hours)
            hours > 0 || mins > 0 -> WalletCopy.timeRemainingHours(hours, mins)
            else -> WalletCopy.EXPIRING_SOON
        }
    }
}
