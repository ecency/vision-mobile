package com.ecency.app.ui

import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.foundation.layout.heightIn

import androidx.compose.ui.semantics.semantics


import androidx.compose.ui.semantics.Role

import com.ecency.core.app.AppIcon
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ecency.core.api.wallet.CoinActivity
import com.ecency.core.api.wallet.RecurrentSchedule
import com.ecency.core.api.wallet.TransactionExplorer
import com.ecency.core.api.wallet.WalletHistory
import com.ecency.core.app.AppEnvironment
import com.ecency.core.app.AppScreen
import com.ecency.core.app.AssetDetailsModel
import com.ecency.core.app.AssetRow
import com.ecency.core.app.DelegationsModel
import com.ecency.core.app.DetailsPrompt
import com.ecency.core.app.DetailsSheet
import com.ecency.core.app.JournalEntry
import com.ecency.core.app.PostCard
import com.ecency.core.app.ReceiveQr
import com.ecency.core.app.RecurrentCopy
import com.ecency.core.app.SendPhase
import com.ecency.core.app.TransferCopy
import com.ecency.core.app.WalletCopy
import com.ecency.core.app.UiCopy
import com.ecency.core.app.WalletUiCopy

/** RN walletScreen (the Wallet tab): header with the estimated balance, quick actions, journal notices, asset cards. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WalletTab(env: AppEnvironment, host: AppHost, username: String, list: LazyListState, push: (AppScreen) -> Unit) {
    val colors = LocalEcencyColors.current
    val model = env.wallet
    val state by model.state.collectAsState()
    val journal by env.sendJournal.state.collectAsState()
    var receive by remember { mutableStateOf(false) }
    LaunchedEffect(model) { model.start(); env.sendJournal.start(); env.governanceCard.shown() }
    DisposableEffect(model) {
        model.visible(true)
        onDispose { model.visible(false) }
    }
    val mine = state.account == username
    val rows = if (mine) state.rows else emptyList()
    PullToRefreshBox(isRefreshing = state.isRefreshing, onRefresh = { model.refresh(); env.sendJournal.recheck(); env.governanceCard.refresh() }, modifier = Modifier.fillMaxSize().testTag("walletTab")) {
        LazyColumn(Modifier.fillMaxSize().testTag("walletList"), state = list) {
            item(key = "header") {
                WalletHeader(
                    total = if (mine) state.totalText else "--.--",
                    updated = when {
                        state.isUpdating -> WalletCopy.UPDATING
                        state.updatedAtMillis != null -> WalletCopy.updated(com.ecency.core.l10n.LocaleFormat.time(state.updatedAtMillis!!))
                        else -> "--:--"
                    },
                    updating = state.isUpdating,
                    // the governance card reads its account too, as pull to refresh does
                    onRefresh = { model.refresh(); env.governanceCard.refresh() },
                    onManage = { push(AppScreen.AssetsSelect) },
                    onSend = { push(AppScreen.Transfer("transfer", "HIVE", "hive")) },
                    onReceive = { receive = true },
                    onSwap = { push(AppScreen.Trade("HIVE")) },
                    onGetPoints = { push(AppScreen.of(com.ecency.core.app.RouteName.BOOST, username)) },
                )
            }
            if (mine) item(key = "governance") { GovernanceCard(env, host::openExternal) }
            items(journal.forAccount(username), key = { "journal:${it.actionId}" }) { JournalNotice(it, onDismiss = { env.sendJournal.dismiss(it) }) }
            if (state.showError) item(key = "error") {
                Column(Modifier.fillMaxWidth().padding(16.dp).testTag("walletError"), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(WalletCopy.REFRESH_FAILED, color = colors.text, textAlign = TextAlign.Center)
                    TextButton(onClick = model::retry) { Text(WalletCopy.TRY_AGAIN, color = colors.blueText) }
                }
            }
            if (state.showSkeleton) item(key = "skeleton") { RowsSkeleton(5, avatar = false, tag = "skeleton:wallet") }
            items(rows, key = { "asset:${it.symbol}" }) { row ->
                AssetCard(row, onOpen = { push(AppScreen.AssetDetails(row.symbol)) }, onClaim = {
                    if (row.pendingText == null && row.symbol == "POINTS") push(AppScreen.of(com.ecency.core.app.RouteName.BOOST, username)) else model.claim(row.symbol)
                }, onRetry = model::refresh)
            }
        }
    }
    if (receive) ReceiveSheet(env, host, username, onDismiss = { receive = false })
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun WalletHeader(
    total: String, updated: String, updating: Boolean, onRefresh: () -> Unit, onManage: () -> Unit,
    onSend: () -> Unit, onReceive: () -> Unit, onSwap: () -> Unit, onGetPoints: () -> Unit,
) {
    val colors = LocalEcencyColors.current
    Column(Modifier.fillMaxWidth().padding(16.dp).clip(RoundedCornerShape(12.dp)).background(colors.lightBackground).padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(WalletCopy.ESTIMATED_BALANCE, color = colors.darkGray, fontSize = 13.sp)
                Text(if (updating && total == "--.--") "--.--" else total, color = colors.text, fontSize = 26.sp, fontWeight = FontWeight.Bold, modifier = Modifier.testTag("walletTotal"))
                Text(updated, color = colors.darkGray, fontSize = 12.sp, modifier = Modifier.testTag("walletUpdated"))
            }
            Box(Modifier.size(48.dp).clip(CircleShape).clickable(onClick = onRefresh, role = Role.Button).testTag("walletRefresh"), contentAlignment = Alignment.Center) {
                if (updating) Spinner(size = 18.dp)
                else Glyph(AppIcon.REFRESH, colors.icon, 20.dp, description = WalletUiCopy.REFRESH)
            }
            Box(Modifier.size(48.dp).clip(CircleShape).clickable(onClick = onManage, role = Role.Button).testTag("walletManage"), contentAlignment = Alignment.Center) {
                Glyph(AppIcon.TUNE, colors.icon, 20.dp, description = WalletCopy.MANAGE_ASSETS)
            }
        }
        // four spread across the row; at large text two a row in halves, where the four broke "Get Points" mid-word
        val stacked = androidx.compose.ui.platform.LocalDensity.current.fontScale >= STACKED_FONT_SCALE
        androidx.compose.foundation.layout.FlowRow(
            Modifier.fillMaxWidth().padding(top = 14.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            maxItemsInEachRow = if (stacked) 2 else 4,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val each = if (stacked) Modifier.weight(1f) else Modifier
            QuickAction(AppIcon.SEND, WalletCopy.SEND, "walletSend", onSend, each)
            QuickAction(AppIcon.QR_SCAN, WalletCopy.RECEIVE, "walletReceive", onReceive, each)
            QuickAction(AppIcon.SWAP, WalletCopy.SWAP, "walletSwap", onSwap, each)
            QuickAction(AppIcon.ADD, WalletCopy.GET_POINTS, "walletGetPoints", onGetPoints, each)
        }
    }
}

@Composable
private fun QuickAction(icon: AppIcon, label: String, tag: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colors = LocalEcencyColors.current
    Column(modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onClick, role = Role.Button).padding(6.dp).testTag(tag), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(42.dp).clip(CircleShape).background(colors.blue), contentAlignment = Alignment.Center) { Glyph(icon, Color.White, 20.dp, filled = true) }
        Text(label, color = colors.text, fontSize = 12.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.padding(top = 4.dp))
    }
}

/** The restart journal's notice: still checking (spinner), or what the chain said. */
@Composable
fun JournalNotice(entry: JournalEntry, onDismiss: () -> Unit) {
    val colors = LocalEcencyColors.current
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp).clip(RoundedCornerShape(10.dp)).background(colors.grayBackground).padding(12.dp)
            .testTag("journal:${entry.actionId}"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (entry.outcome == null) Spinner(Modifier.testTag("journalSpinner"), size = 18.dp)
        Text(entry.message, color = colors.text, fontSize = 13.sp, modifier = Modifier.weight(1f).padding(horizontal = 10.dp))
        if (entry.outcome != null) TextButton(onClick = onDismiss, modifier = Modifier.testTag("journalDismiss")) { Text(UiCopy.OK, color = colors.blueText) }
    }
}

/** RN AssetCard: icon, symbol and name, balance and fiat, the claim button when something is pending. */
@Composable
private fun AssetCard(row: AssetRow, onOpen: () -> Unit, onClaim: () -> Unit, onRetry: () -> Unit) {
    val colors = LocalEcencyColors.current
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp).clip(RoundedCornerShape(12.dp)).background(colors.lightBackground)
            .clickable(onClick = onOpen, role = Role.Button).padding(14.dp).testTag("asset:${row.symbol}"),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            AssetIcon(row.item.iconUrl, 32.dp, "row:${row.symbol}")
            Column(Modifier.weight(1f).padding(start = 10.dp)) {
                Text(row.symbol, color = colors.text, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                Text(row.name, color = colors.darkGray, fontSize = 12.sp)
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(row.balanceText, color = colors.text, fontWeight = FontWeight.Bold, fontSize = 15.sp, modifier = Modifier.testTag("assetBalance:${row.symbol}"))
                row.fiatText?.let { Text(it, color = colors.darkGray, fontSize = 12.sp, modifier = Modifier.testTag("assetFiat:${row.symbol}")) }
            }
        }
        if (row.item.unread) BalanceFailed("assetFailed:${row.symbol}", onRetry)
        val pending = row.pendingText
        // RN ClaimButton: the pill at its own width, centred in the card (claimContainer justifyContent center)
        if (pending != null || row.symbol == "POINTS") Box(Modifier.fillMaxWidth().padding(top = 10.dp), contentAlignment = Alignment.Center) {
            Row(
                Modifier.clip(RoundedCornerShape(16.dp)).border(1.dp, colors.blueText, RoundedCornerShape(16.dp))
                    .clickable(enabled = !row.claiming, onClick = onClaim, role = Role.Button).padding(horizontal = 12.dp, vertical = 6.dp).testTag("claim:${row.symbol}"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (row.claiming) Spinner(size = 14.dp)
                else Glyph(AppIcon.ADD, colors.blueText, 16.dp)
                Text(pending ?: WalletCopy.GET_POINTS, color = colors.blueText, fontSize = 13.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(start = 6.dp))
            }
        }
    }
}

/** A balance that could not be read says so; a tap asks for it again (as on the transfer form). */
@Composable
private fun BalanceFailed(tag: String, onRetry: () -> Unit) {
    Text(
        TransferCopy.BALANCE_FAILED, color = LocalEcencyColors.current.redText, fontSize = 13.sp,
        modifier = Modifier.fillMaxWidth().clickable(onClick = onRetry, role = Role.Button).heightIn(min = 48.dp)
            .wrapContentHeight(Alignment.CenterVertically).testTag(tag),
    )
}

/** RN receiveQrSheet. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReceiveSheet(env: AppEnvironment, host: AppHost, username: String, onDismiss: () -> Unit) {
    val colors = LocalEcencyColors.current
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = colors.background) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(20.dp).testTag("receiveSheet"), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(WalletCopy.RECEIVE, color = colors.text, fontWeight = FontWeight.Bold, fontSize = 18.sp, modifier = Modifier.semantics { heading() })
            Text(WalletCopy.RECEIVE_DESC, color = colors.darkGray, fontSize = 13.sp, textAlign = TextAlign.Center, modifier = Modifier.padding(vertical = 8.dp))
            Box(Modifier.background(Color.White).padding(8.dp)) { QrCode(ReceiveQr.uri(username), 200.dp) }
            Text("@$username", color = colors.blueText, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 12.dp).clickable(role = Role.Button) { host.copy(username); env.ui.toast(WalletCopy.COPIED) }.testTag("receiveCopy"))
        }
    }
}

/**
 * A send that may already have gone through: the spinner while the chain is asked, or the final word. In a [sheet]
 * Close is there while the chain is asked too (a screen has its back button, which asks first).
 */
@Composable
fun SendPhasePanel(phase: SendPhase?, onClose: () -> Unit, sheet: Boolean = false) {
    val colors = LocalEcencyColors.current
    when (phase) {
        is SendPhase.Sending -> Row(Modifier.fillMaxWidth().padding(16.dp).testTag("sending"), verticalAlignment = Alignment.CenterVertically) {
            Spinner(size = 20.dp)
        }
        is SendPhase.Checking -> Column(Modifier.fillMaxWidth().padding(16.dp).clip(RoundedCornerShape(10.dp)).background(colors.grayBackground).padding(16.dp).testTag("checkWallet")) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Spinner(Modifier.testTag("checkSpinner"), size = 20.dp)
                Text(WalletCopy.CHECKING, color = colors.text, fontWeight = FontWeight.Bold, modifier = Modifier.padding(start = 10.dp))
            }
            Text(phase.message, color = colors.text, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp))
            if (sheet) TextButton(onClick = onClose, modifier = Modifier.align(Alignment.End).testTag("checkClose")) { Text(UiCopy.CLOSE, color = colors.blueText) }
        }
        is SendPhase.Unconfirmed -> Column(Modifier.fillMaxWidth().padding(16.dp).clip(RoundedCornerShape(10.dp)).background(colors.grayBackground).padding(16.dp).testTag("unconfirmed")) {
            Text(phase.message, color = colors.text, fontSize = 13.sp)
            TextButton(onClick = onClose, modifier = Modifier.align(Alignment.End).testTag("unconfirmedClose")) { Text(UiCopy.CLOSE, color = colors.blueText) }
        }
        else -> Unit
    }
}

/** RN assetDetailsScreen. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AssetDetailsScreen(env: AppEnvironment, host: AppHost, model: AssetDetailsModel, list: LazyListState, onBack: () -> Unit, push: (AppScreen) -> Unit) {
    val colors = LocalEcencyColors.current
    val state by model.state.collectAsState()
    // README "Foreground refresh": shown and back in front, the model refreshes after a long trip away
    OnShow(model) { model.start() }
    var sheet by remember { mutableStateOf<DetailsSheet?>(null) }
    var filter by remember { mutableStateOf(false) }
    var analytics by remember { mutableStateOf(false) }
    val analyticsCoin = state.analyticsCoin
    val analyticsUser = state.account
    if (analytics && analyticsCoin != null && analyticsUser != null) {
        BalanceAnalyticsSheet(env, analyticsUser, analyticsCoin) { analytics = false }
    }
    LaunchedEffect(list, state.activities.size) {
        androidx.compose.runtime.snapshotFlow { list.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0 }
            .collect { last -> if (last >= list.layoutInfo.totalItemsCount - 3) model.loadMore() }
    }
    Column(Modifier.fillMaxSize().background(colors.background).statusBarsPadding().testTag("assetDetails")) {
        TopBar(WalletCopy.DETAILS, onBack = onBack) {
            if (state.filterable) TextButton(onClick = { filter = true }, modifier = Modifier.testTag("historyFilter")) { Text(WalletCopy.FILTER_TITLE, color = colors.blueText, fontSize = 12.sp) }
        }
        PullToRefreshBox(isRefreshing = state.isRefreshing, onRefresh = model::refresh, modifier = Modifier.fillMaxSize()) {
            LazyColumn(Modifier.fillMaxSize(), state = list) {
                item(key = "summary") {
                    Column(Modifier.fillMaxWidth().padding(16.dp).clip(RoundedCornerShape(12.dp)).background(colors.lightBackground).padding(16.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            AssetIcon(state.asset?.iconUrl, 40.dp, "details:${state.symbol}")
                            Text(state.symbol, color = colors.text, fontWeight = FontWeight.Bold, fontSize = 20.sp, modifier = Modifier.padding(start = 10.dp).weight(1f))
                            state.aprText?.let { Text(it, color = colors.blueText, fontSize = 13.sp, modifier = Modifier.testTag("assetApr")) }
                            // RN coinBasics: the chart-line button opens the balance analytics (HIVE, HBD, HP)
                            if (state.analyticsCoin != null && state.account != null) {
                                Box(Modifier.padding(start = 8.dp).clip(CircleShape).clickable(role = Role.Button) { analytics = true }.padding(4.dp).testTag("openAnalytics")) {
                                    Glyph(AppIcon.CHART_LINE, colors.icon, 22.dp, description = com.ecency.core.app.UiCopy.OPEN_ANALYTICS)
                                }
                            }
                        }
                        if (state.asset?.unread == true) BalanceFailed("detailsFailed", model::refresh)
                        state.summary.forEach { r ->
                            Row(
                                // a row that opens a list is a 48 dp target: the delegation rows sit next to each other
                                Modifier.fillMaxWidth().padding(top = if (r.opens != null) 0.dp else 10.dp)
                                    .let { m -> r.opens?.let { o -> m.clickable(role = Role.Button) { sheet = o }.heightIn(min = 48.dp) } ?: m }.testTag("summary:${r.label}"),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(r.label, color = if (r.opens != null) colors.blueText else colors.darkGray, fontSize = 13.sp, modifier = Modifier.weight(1f))
                                Text(r.value, color = colors.text, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                            }
                        }
                        if (state.actions.isNotEmpty()) {
                            // RN coinActions: the actions wrap, and each line's actions grow to fill it (flexGrow 1)
                            GrowFlowRow(Modifier.fillMaxWidth().padding(top = 14.dp).testTag("assetActions"), gap = 8.dp) {
                                state.actions.forEach { a ->
                                    Button(onClick = { push(a.screen) }, colors = ButtonDefaults.buttonColors(contentColor = androidx.compose.ui.graphics.Color.White, containerColor = colors.blue), modifier = Modifier.testTag("action:${a.actionName}")) {
                                        Text(a.label, color = Color.White, fontSize = 14.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                                    }
                                }
                            }
                        }
                    }
                }
                if (state.symbol == "POINTS") item(key = "earn") {
                    // RN HorizontalIconList of POINTS_KEYS: the ways to earn points
                    androidx.compose.foundation.lazy.LazyRow(Modifier.fillMaxWidth().testTag("pointsEarn"), contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(WalletCopy.POINTS_EARN, key = { it.id }) { way ->
                            Column(Modifier.clip(RoundedCornerShape(10.dp)).background(colors.lightBackground).clickable(role = Role.Button) { env.ui.toast(way.description) }.padding(10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(way.points, color = colors.blueText, fontWeight = FontWeight.Bold)
                                Text(way.name, color = colors.text, fontSize = 12.sp)
                            }
                        }
                    }
                }
                if (state.pending.isNotEmpty() || state.requestsUnread) {
                    item(key = "pendingTitle") { SectionTitle(WalletCopy.PENDING_REQUESTS) }
                    if (state.requestsUnread) item(key = "requestsUnread") { Box(Modifier.padding(horizontal = 16.dp)) { ReadFailedRow(WalletCopy.REQUESTS_UNREAD, "requestsUnread", model::retryRequests) } }
                    items(state.pending, key = { "p:" + it.key + it.textKey }) { row -> ActivityRow(env, host, row, state.expanded, model, pending = true, busy = state.busyKey == "order:${row.trxIndex}", push = push, decrypted = state.decryptedMemos[row.key]) }
                }
                if (state.activitiesEnabled) {
                    item(key = "activitiesTitle") { SectionTitle(WalletCopy.ACTIVITIES) }
                    // #2747: web's categories (hive layer, the server filters by their bitmask) and points types
                    if (state.categories.isNotEmpty()) item(key = "categories") {
                        HistoryChips(state.categories.map { it.name to it.label }, state.category?.name) { name -> model.setCategory(com.ecency.core.api.wallet.HistoryCategory.valueOf(name)) }
                    }
                    if (state.pointTypes.isNotEmpty()) item(key = "pointTypes") {
                        HistoryChips(state.pointTypes.map { it.toString() to WalletCopy.pointTypeLabel(it) }, state.pointType.toString()) { model.setPointType(it.toInt()) }
                    }
                    items(state.activities, key = { "a:" + it.key + it.textKey }) { row -> ActivityRow(env, host, row, state.expanded, model, pending = false, busy = false, push = push, decrypted = state.decryptedMemos[row.key]) }
                    item(key = "footer") {
                        // at least the spinner's room; a failure's message at large text takes more lines
                        Box(Modifier.fillMaxWidth().heightIn(min = 72.dp), contentAlignment = Alignment.Center) {
                            when {
                                state.isLoading || state.isLoadingMore -> Spinner()
                                state.historyFailed -> Text(WalletCopy.ACTIVITIES_FAILED, color = colors.darkGray, textAlign = TextAlign.Center, modifier = Modifier.testTag("historyFailed"))
                                state.isEmpty -> Text(WalletCopy.NO_ACTIVITIES, color = colors.darkGray, modifier = Modifier.testTag("historyEmpty"))
                                state.showsLoadMore -> TextButton(onClick = model::loadMore, modifier = Modifier.testTag("historyMore")) { Text(UiCopy.LOAD_MORE, color = colors.blueText) }
                            }
                        }
                    }
                }
            }
        }
    }
    state.prompt?.let { p ->
        AlertDialog(
            onDismissRequest = model::dismissPrompt,
            title = { Text(WalletCopy.CONFIRM) },
            text = { Text(if (p is DetailsPrompt.DeleteRecurrent) p.question else WalletCopy.label("limit_order_cancel") + "?") },
            confirmButton = { TextButton(onClick = model::confirmPrompt, modifier = Modifier.testTag("detailsConfirm")) { Text(WalletCopy.CONFIRM) } },
            dismissButton = { TextButton(onClick = model::dismissPrompt) { Text(WalletCopy.CANCEL) } },
        )
    }
    when (val s = sheet) {
        DetailsSheet.RECURRENT_TRANSFERS -> RecurrentSheet(state.recurrent, onUser = { sheet = null; push(AppScreen.Profile(it)) }, onDelete = model::deleteRecurrent, onDismiss = { sheet = null })
        DetailsSheet.OUTGOING_DELEGATIONS, DetailsSheet.INCOMING_DELEGATIONS -> state.account?.let { acc ->
            val dm = remember(acc, s) { env.delegationsModel(acc, s) }
            DisposableEffect(dm) { onDispose { dm.close() } }
            DelegationsSheet(dm, onUser = { sheet = null; push(AppScreen.Profile(it)) }, onUpdate = { sheet = null; push(AppScreen.Transfer("delegate_vesting_shares", "HP", "hive", it)) }, onDismiss = { sheet = null })
        }
        null -> Unit
    }
    if (filter) HistoryFilterSheet(state.symbol, state.filter, onApply = { model.setFilter(it); filter = false }, onDismiss = { filter = false })
}

/** One choice of chips over the history, sideways scrolling (mirrored in RTL); [selected] null when none applies. */
@Composable
private fun HistoryChips(chips: List<Pair<String, String>>, selected: String?, onSelect: (String) -> Unit) {
    androidx.compose.foundation.lazy.LazyRow(
        Modifier.fillMaxWidth().semantics { contentDescription = WalletCopy.HISTORY_CATEGORIES }.testTag("historyChips"),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 14.dp, vertical = 4.dp),
    ) {
        items(chips, key = { it.first }) { (id, label) ->
            Box(Modifier.heightIn(min = 48.dp), contentAlignment = Alignment.Center) { Pill(label, id == selected, "history:$id") { onSelect(id) } }
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(text, color = LocalEcencyColors.current.darkGray, fontWeight = FontWeight.Bold, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).semantics { heading() })
}

/** RN Transaction row: label, time, value; tap expands details (a reward's post as a link), memo and the transaction id. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun ActivityRow(env: AppEnvironment, host: AppHost, row: CoinActivity, expanded: Set<String>, model: AssetDetailsModel, pending: Boolean, busy: Boolean, push: (AppScreen) -> Unit, decrypted: String? = null) {
    val colors = LocalEcencyColors.current
    val open = row.key in expanded
    Column(Modifier.fillMaxWidth().clickable(role = Role.Button) { model.toggle(row.key) }.padding(horizontal = 16.dp, vertical = 10.dp).testTag("activity:${row.key}")) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(WalletCopy.label(row.textKey), color = colors.text, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                val sub = when {
                    row.textKey == "recurrent_transfer" && (row.executions?.toIntOrNull() ?: 0) > 0 -> RecurrentCopy.scheduleSummary(row.executions.orEmpty(), row.recurrence.orEmpty())
                    row.textKey == "fill_recurrent_transfer" -> RecurrentCopy.remaining(row.executions?.toIntOrNull() ?: 0)
                    else -> (if (pending) "${WalletCopy.EXPIRES} " else "") + relativeTime(row.expires?.takeIf { it.isNotEmpty() } ?: row.created)
                }
                Text(sub, color = colors.darkGray, fontSize = 12.sp)
            }
            Text(row.displayValue, color = colors.text, fontSize = 13.sp, textAlign = TextAlign.End, modifier = Modifier.testTag("activityAmount:${row.key}"))
            if (row.cancelable) {
                if (busy) Spinner(Modifier.padding(start = 8.dp), size = 16.dp)
                else Box(Modifier.padding(start = 12.dp).clickable(role = Role.Button) { row.trxIndex?.let(model::cancelOrder) }.padding(6.dp).testTag("cancelOrder:${row.trxIndex}")) { Glyph(AppIcon.CLOSE, colors.redText, 18.dp, description = UiCopy.CANCEL) }
            }
            if (row.repeatable && !pending) {
                Box(Modifier.padding(start = 12.dp).clickable(role = Role.Button) { model.repeat(row)?.let(push) }.padding(6.dp).testTag("repeat:${row.key}")) { Glyph(AppIcon.REBLOG, colors.blueText, 18.dp, description = WalletUiCopy.REPEAT) }
            }
        }
        if (open) {
            row.details?.let { details ->
                val post = row.post
                if (post == null) {
                    Text(details, color = colors.darkGray, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
                } else {
                    // a reward's post: tap opens it, a long press copies its link
                    Text(
                        details, color = colors.blueText, fontSize = 12.sp,
                        modifier = Modifier.padding(top = 4.dp).combinedClickable(
                            role = Role.Button, onClickLabel = WalletUiCopy.OPEN_POST, onLongClickLabel = UiCopy.COPY_LINK,
                            onLongClick = { row.postLink?.let { host.copy(it); env.ui.toast(WalletCopy.COPIED) } },
                            onClick = { push(AppScreen.Post(post.author, post.permlink)) },
                        ).padding(vertical = 4.dp).testTag("postLink:${row.key}"),
                    )
                }
            }
            row.memo?.takeIf { it.isNotEmpty() }?.let { memo ->
                when {
                    // #3633: an encrypted memo shows its text once read with a key on the device, never the cipher text
                    !row.encryptedMemo -> Text(memo, color = colors.text, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
                    decrypted != null -> Text(decrypted, color = colors.text, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp).testTag("memoDecrypted:${row.key}"))
                    else -> Text(
                        com.ecency.core.app.TransferCopy.DECRYPT_MEMO, color = colors.blueText, fontSize = 12.sp,
                        modifier = Modifier.padding(top = 4.dp).clickable(role = Role.Button) { model.decryptMemo(row) }.padding(vertical = 4.dp).testTag("decryptMemo:${row.key}"),
                    )
                }
            }
            row.trxId?.let { id ->
                Row(Modifier.padding(top = 6.dp).clickable(role = Role.Button) { host.copy(TransactionExplorer.link(id)); env.ui.toast(WalletCopy.COPIED) }.testTag("copyTx:${row.key}"), verticalAlignment = Alignment.CenterVertically) {
                    Text("${WalletCopy.TRANSACTION_ID}: ${com.ecency.core.l10n.Bidi.inUi(id.take(12) + "...")}", color = colors.blueText, fontSize = 12.sp)
                }
            }
        }
    }
}

/** "2 hours ago" from a chain or ISO time, in the app language. */
private fun relativeTime(time: String): String {
    val millis = WalletHistory.epochMillis(time) ?: return time
    return com.ecency.core.app.FromNow.format(millis, System.currentTimeMillis())
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HistoryFilterSheet(symbol: String, selected: List<String>?, onApply: (List<String>?) -> Unit, onDismiss: () -> Unit) {
    val colors = LocalEcencyColors.current
    val all = WalletHistory.opsFor(symbol)
    var picked by remember { mutableStateOf(selected ?: all) }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = colors.background) {
        // scrolls: every operation of the asset is taller than a short window, and Apply sits under them
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(16.dp).testTag("filterSheet")) {
            Text(WalletCopy.FILTER_TITLE, color = colors.text, fontWeight = FontWeight.Bold, fontSize = 17.sp)
            Text(WalletCopy.FILTER_DESC, color = colors.darkGray, fontSize = 13.sp)
            TextButton(onClick = { picked = if (picked.size == all.size) emptyList() else all }) { Text(if (picked.size == all.size) WalletCopy.FILTER_NONE else WalletCopy.FILTER_ALL, color = colors.blueText) }
            all.forEach { op ->
                Row(Modifier.fillMaxWidth().clickable(role = Role.Button) { picked = if (op in picked) picked - op else picked + op }.testTag("filter:$op"), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = op in picked, onCheckedChange = { picked = if (op in picked) picked - op else picked + op })
                    Text(WalletCopy.label(op).trim(), color = colors.text)
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onDismiss) { Text(WalletCopy.CANCEL, color = colors.darkGray) }
                Button(onClick = { onApply(picked) }, enabled = picked.isNotEmpty(), colors = ButtonDefaults.buttonColors(contentColor = androidx.compose.ui.graphics.Color.White, containerColor = colors.blue), modifier = Modifier.testTag("filterApply")) {
                    Text(WalletCopy.FILTER_APPLY, color = Color.White)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RecurrentSheet(list: List<RecurrentSchedule>, onUser: (String) -> Unit, onDelete: (RecurrentSchedule) -> Unit, onDismiss: () -> Unit) {
    val colors = LocalEcencyColors.current
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = colors.background) {
        // scrolls: the schedules grow with the account
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(16.dp).testTag("recurrentSheet")) {
            Text(RecurrentCopy.title(list.size), color = colors.text, fontWeight = FontWeight.Bold, fontSize = 17.sp)
            list.forEach { r ->
                Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).clickable(role = Role.Button) { onUser(r.to) }) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(r.to, color = colors.text, fontWeight = FontWeight.Bold)
                            ProBadge(LocalFeedx.current?.env, r.to)
                        }
                        Text(RecurrentCopy.transferIn(relativeTime(r.triggerDate)), color = colors.darkGray, fontSize = 12.sp)
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Text(r.amount, color = colors.text)
                        Text(RecurrentCopy.remaining(r.remainingExecutions), color = colors.darkGray, fontSize = 12.sp)
                    }
                    Box(Modifier.padding(start = 12.dp).clickable(role = Role.Button) { onDelete(r) }.padding(6.dp).testTag("recurrentDelete:${r.key}")) { Glyph(AppIcon.CLOSE, colors.redText, 18.dp, description = UiCopy.DELETE) }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DelegationsSheet(model: DelegationsModel, onUser: (String) -> Unit, onUpdate: (String) -> Unit, onDismiss: () -> Unit) {
    val colors = LocalEcencyColors.current
    val state by model.state.collectAsState()
    LaunchedEffect(model) { model.start() }
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = colors.background) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp).testTag("delegationsSheet")) {
            Text(state.title, color = colors.text, fontWeight = FontWeight.Bold, fontSize = 17.sp)
            OutlinedTextField(value = state.query, onValueChange = model::setQuery, placeholder = { Text(WalletCopy.SEARCH) }, singleLine = true, keyboardOptions = NameKeyboard, modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp).testTag("delegationsSearch"))
            if (state.isLoading) LoadingBlock()
            state.error?.let { ErrorBlock(it, onRetry = model::refresh) }
            if (state.expiringUnread && !state.isLoading) ReadFailedRow(WalletCopy.EXPIRING_UNREAD, "expiringUnread", model::refresh)
            LazyColumn(Modifier.fillMaxWidth().height(360.dp)) {
                items(state.visible, key = { it.account }) { d ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp).testTag("delegation:${d.account}"), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).clickable(enabled = !d.expiring, role = Role.Button) { onUser(d.account) }) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(if (d.expiring) WalletCopy.EXPIRING else d.account, color = if (d.expiring) colors.redText else colors.text, fontWeight = FontWeight.Bold)
                                if (!d.expiring) ProBadge(LocalFeedx.current?.env, d.account)
                            }
                            (d.timeLeft ?: d.date?.take(10))?.let { Text(it, color = colors.darkGray, fontSize = 12.sp) }
                        }
                        Column(Modifier.clickable(enabled = d.updatable, role = Role.Button) { onUpdate(d.account) }, horizontalAlignment = Alignment.End) {
                            Text(d.hp, color = if (d.expiring) colors.redText else colors.text)
                            if (d.updatable) Text(WalletCopy.TAP_UPDATE, color = colors.blueText, fontSize = 11.sp)
                        }
                    }
                }
            }
        }
    }
}

/** The avatar of an account as a small icon. */
@Composable
internal fun AccountAvatar(env: AppEnvironment, name: String, size: androidx.compose.ui.unit.Dp = 28.dp) = Avatar(PostCard.avatarUrl(name, env.proxyBase), size)

@Composable
internal fun Spacer8() = Spacer(Modifier.width(8.dp))

/**
 * RN's `flexDirection: 'row', flexWrap: 'wrap'` with `flexGrow: 1` on each child (coinActions): children go on a line
 * while their own widths fit, then each line's spare width is shared out equally, so every line runs edge to edge
 * and a child is never narrower than its content (Compose's FlowRow weights split a line equally and wrap a long
 * label). A child wider than the row gets the row.
 */
@Composable
fun GrowFlowRow(modifier: Modifier = Modifier, gap: androidx.compose.ui.unit.Dp = 0.dp, content: @Composable () -> Unit) {
    androidx.compose.ui.layout.Layout(content, modifier) { measurables, constraints ->
        val space = gap.roundToPx()
        val natural = measurables.map { it.maxIntrinsicWidth(Int.MAX_VALUE) }
        // an unbounded width (a sideways scroller): one line at the children's own widths
        val max = if (constraints.hasBoundedWidth) constraints.maxWidth else natural.sum() + space * (natural.size - 1).coerceAtLeast(0)
        val widths = natural.map { minOf(it, max) }
        val lines = mutableListOf<MutableList<Int>>()
        var used = 0
        widths.forEachIndexed { i, w ->
            val line = lines.lastOrNull()
            if (line == null || used + space + w > max) { lines += mutableListOf(i); used = w } else { line += i; used += space + w }
        }
        val placed = lines.map { line ->
            val spare = max - line.sumOf { widths[it] } - space * (line.size - 1)
            line.mapIndexed { k, i ->
                val extra = spare / line.size + if (k < spare % line.size) 1 else 0
                val w = widths[i] + extra
                measurables[i].measure(androidx.compose.ui.unit.Constraints.fixedWidth(w).copy(minHeight = 0, maxHeight = constraints.maxHeight))
            }
        }
        val height = placed.sumOf { l -> l.maxOf { it.height } } + space * (placed.size - 1).coerceAtLeast(0)
        layout(max, height) {
            var y = 0
            placed.forEach { line ->
                var x = 0
                val h = line.maxOf { it.height }
                line.forEach { p -> p.placeRelative(x, y + (h - p.height) / 2); x += p.width + space }
                y += h + space
            }
        }
    }
}
