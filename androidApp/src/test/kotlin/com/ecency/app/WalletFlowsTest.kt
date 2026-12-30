package com.ecency.app

import androidx.compose.ui.unit.dp

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.intercept.Interceptor
import coil3.request.ErrorResult
import coil3.request.ImageResult
import com.ecency.app.ui.AppHost
import com.ecency.app.ui.EcencyApp
import com.ecency.app.ui.EcencyTheme
import com.ecency.app.ui.JournalNotice
import com.ecency.app.ui.Navigator
import com.ecency.app.ui.SendPhasePanel
import com.ecency.core.api.rpc.HttpResult
import com.ecency.core.app.AppScreen
import com.ecency.core.app.AppTab
import com.ecency.core.app.JournalEntry
import com.ecency.core.app.JournalOutcome
import com.ecency.core.app.NavState
import com.ecency.core.app.SendPhase
import com.ecency.core.secure.AuthType
import com.ecency.core.secure.KeyVault
import com.ecency.core.secure.VaultAccount
import kotlinx.serialization.json.jsonArray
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

/** The wallet on Android against a scripted node and Ecency fakes: tab, details, a transfer, a tip, the check-your-wallet state. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WalletFlowsTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val node = TestNode()
    private val env by lazy { node.env() }
    private val copied = mutableListOf<String>()
    private val opened = mutableListOf<String>()

    /** The tester account's governance fields (#3724); empty: none, so no governance card. */
    private var governance = ""
    private val host = object : AppHost {
        override fun openExternal(url: String) { opened += url }
        override fun toast(text: String) {}
        override fun copy(text: String) { copied += text }
    }

    private val portfolio = """{"wallets":[
        {"name":"Ecency Points","symbol":"POINTS","layer":"points","balance":100,"fiatRate":0.002,"precision":3,"actions":[{"id":"ecency_point_transfer"}],"pendingRewards":0},
        {"name":"Staked Hive","symbol":"HP","layer":"hive","balance":50,"fiatRate":0.25,"precision":3,"actions":[{"id":"delegate_vesting_shares"}],"pendingRewards":0.5,"staked":50},
        {"name":"Hive","symbol":"HIVE","layer":"hive","balance":12.345,"fiatRate":0.25,"precision":3,"actions":[{"id":"transfer"},{"id":"swap_token"}],"pendingRewards":0,"liquid":12.345},
        {"name":"Hive Dollar","symbol":"HBD","layer":"hive","balance":5,"fiatRate":1,"precision":3,"actions":[{"id":"transfer"}],"pendingRewards":0}]}"""

    @Before
    fun setUp() {
        SingletonImageLoader.setUnsafe { ctx ->
            ImageLoader.Builder(ctx).components {
                add(object : Interceptor {
                    override suspend fun intercept(chain: Interceptor.Chain): ImageResult =
                        ErrorResult(null, chain.request, IllegalStateException("no network in tests"))
                })
            }.build()
        }
        val vault = KeyVault(node.store)
        // a master-password account: posting and active keys stored, no prompt for a transfer
        vault.save(VaultAccount("tester", AuthType.MASTER_PASSWORD, postingKey = node.key.toWif(), activeKey = node.key.toWif(), accessToken = "access-tester"))
        vault.setCurrentUsername("tester")
        node.existingAccounts = listOf("spike-bob", "tester")
        node.extra = { method, request ->
            when (method) {
                "condenser_api.get_accounts" ->
                    """[{"name":"tester","balance":"12.345 HIVE","hbd_balance":"5.000 HBD","reward_vesting_balance":"1000.000000 VESTS","vesting_shares":"100000.000000 VESTS",
                       "posting":{"weight_threshold":1,"account_auths":[],"key_auths":[["${node.key.publicKey()}",1]]},
                       "active":{"weight_threshold":1,"account_auths":[],"key_auths":[["${node.key.publicKey()}",1]]},"memo_key":"${node.key.publicKey()}","posting_json_metadata":"","json_metadata":""$governance}]"""
                "condenser_api.get_account_history" -> """[[7,{"trx_id":"${"ab".repeat(20)}","timestamp":"2026-10-05T10:00:00","op":["transfer",{"from":"spike-bob","to":"tester","amount":"2.000 HIVE","memo":"hello"}]}]]"""
                "condenser_api.get_savings_withdraw_from", "condenser_api.get_conversion_requests", "condenser_api.get_collateralized_conversion_requests",
                "condenser_api.get_open_orders", "condenser_api.find_recurrent_transfers" -> "[]"
                "condenser_api.get_dynamic_global_properties" -> """{"head_block_number":100003,"head_block_id":"000186a3${"11".repeat(16)}","time":"2026-10-06T11:59:00","total_vesting_fund_hive":"200000000.000 HIVE","total_vesting_shares":"400000000000.000000 VESTS"}"""
                else -> testersProfile(method, request)
            }
        }
        node.auth.rest = { r ->
            when {
                r.url.endsWith("/wallet-api/portfolio-v2") -> HttpResult(200, portfolio)
                r.url.contains("watchmen") -> HttpResult(200, "spike-scam\n")
                r.url.contains("/post-tips/") -> HttpResult(200, """{"meta":{"count":0,"totals":{}},"list":[]}""")
                else -> null
            }
        }
    }

    @Test
    // a common phone width where three actions share a line (an equal split wrapped "To Savings" there)
    @Config(qualifiers = "w411dp-h891dp")
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun anAssetsActionsFillTheirLinesAt48Dp() {
        // HIVE's full set of actions, as the wallet API sends them: lines of three and more, with "To Savings"
        val base = node.auth.rest
        node.auth.rest = { r ->
            if (r.url.endsWith("/wallet-api/portfolio-v2")) {
                HttpResult(200, portfolio.replace("\"actions\":[{\"id\":\"transfer\"},{\"id\":\"swap_token\"}]", "\"actions\":[{\"id\":\"transfer\"},{\"id\":\"transfer_to_savings\"},{\"id\":\"transfer_to_vesting\"},{\"id\":\"swap_token\"},{\"id\":\"recurrent_transfer\"}]"))
            } else {
                base?.invoke(r)
            }
        }
        val navigator = Navigator(NavState().selectTab(AppTab.WALLET))
        launch(navigator)
        until { exists("asset:POINTS") }
        compose.scrollListTo("walletList", hasTestTag("asset:HIVE"))
        compose.onNodeWithTag("asset:HIVE").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        until { exists("action:transfer") }
        val row = compose.onNodeWithTag("assetActions").fetchSemanticsNode().boundsInRoot
        val actions = compose.onAllNodes(androidx.compose.ui.test.SemanticsMatcher("an asset action") {
            it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("action:") == true
        }).fetchSemanticsNodes().map { it.boundsInRoot }
        assertTrue("HIVE offers several actions: $actions", actions.size > 1)
        val min = with(compose.density) { 48.dp.toPx() }
        // RN coinActions (flexGrow 1): each line of actions runs from the row's start to its end
        actions.groupBy { it.top }.forEach { (_, line) ->
            assertEquals("a line starts at the row's start: $line", row.left, line.minOf { it.left }, 1f)
            assertEquals("a line ends at the row's end: $line", row.right, line.maxOf { it.right }, 1f)
        }
        actions.forEach { assertTrue("an action is at least 48 dp tall: $it", it.height >= min - 0.5f) }
        // each action is at least as wide as its label: no label wraps (FlowRow weights split a line equally and did)
        val labels = compose.onAllNodes(androidx.compose.ui.test.hasAnyAncestor(androidx.compose.ui.test.SemanticsMatcher("an asset action") {
            it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("action:") == true
        }) and androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult), useUnmergedTree = true).fetchSemanticsNodes()
        assertTrue("the actions' labels: ${labels.size}", labels.size == actions.size)
        labels.forEach { n ->
            val layout = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            n.config[androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult].action?.invoke(layout)
            assertEquals("\"${layout.first().layoutInput.text}\" on one line", 1, layout.first().lineCount)
        }
        compose.assertNoCrowdedTargets("asset details")
    }

    @Test
    @Config(qualifiers = "w360dp-h740dp")
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun hivePowersDelegationRowsAreFullTapTargets() {
        val base = node.auth.rest
        node.auth.rest = { r ->
            if (r.url.endsWith("/wallet-api/portfolio-v2")) {
                HttpResult(200, portfolio.replace("\"actions\":[{\"id\":\"delegate_vesting_shares\"}],", "\"actions\":[{\"id\":\"delegate_vesting_shares\"}],\"extraData\":[{\"dataKey\":\"received_hive_power\",\"value\":\"+ 5.000 HP\"},{\"dataKey\":\"delegated_hive_power\",\"value\":\"- 2.000 HP\"}],"))
            } else {
                base?.invoke(r)
            }
        }
        val navigator = Navigator(NavState().selectTab(AppTab.WALLET))
        launch(navigator)
        until { exists("asset:HP") }
        compose.onNodeWithTag("asset:HP").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        // the delegation rows open their lists and sit next to each other
        val opensAList = androidx.compose.ui.test.SemanticsMatcher("a summary row that opens a list") {
            it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("summary:") == true && it.config.contains(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        }
        until { compose.onAllNodes(opensAList).fetchSemanticsNodes().size == 2 }
        compose.assertNoCrowdedTargets("hive power details")
        compose.onAllNodes(opensAList)[0].performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        until { exists("delegationsSearch") }
        assertFalse("the people delegated to are searched by name", compose.mayCorrect("delegationsSearch"))
    }

    @After
    fun tearDown() = SingletonImageLoader.reset()

    private fun launch(navigator: Navigator, fontScale: Float = 1f) = compose.setContent { androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(androidx.compose.ui.platform.LocalDensity.current.density, fontScale)) { EcencyTheme(dark = false) { EcencyApp(env, host, navigator) } } }

    @Test
    @Config(qualifiers = "w360dp-h740dp")
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun theAssetsReadForTalkBackAndFitAtFontScale2() {
        launch(Navigator(NavState().selectTab(AppTab.WALLET)), fontScale = 2f)
        until { exists("asset:POINTS") }
        compose.assertAccessible("wallet")
        compose.assertNothingClipped("wallet")
    }

    @Test
    @Config(qualifiers = "w360dp-h740dp")
    fun theClaimPillSitsCentredInItsCardAtItsOwnSize() = assertClaimPillsCentred(rtl = false)

    @Test
    @Config(qualifiers = "w360dp-h740dp")
    fun theClaimPillSitsCentredInItsCardRightToLeft() = assertClaimPillsCentred(rtl = true)

    private fun assertClaimPillsCentred(rtl: Boolean) {
        if (rtl) com.ecency.core.l10n.L10n.setLanguage("ar-SA")
        try {
            launch(Navigator(NavState().selectTab(AppTab.WALLET)))
            until { exists("claim:HP") && exists("claim:POINTS") }
            val oneDp = with(compose.density) { 1.dp.toPx() }
            for (symbol in listOf("HP", "POINTS")) {
                val card = compose.onNodeWithTag("asset:$symbol", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
                val pillNode = compose.onNodeWithTag("claim:$symbol", useUnmergedTree = true).fetchSemanticsNode()
                val pill = pillNode.boundsInRoot
                val label = "${if (rtl) "rtl" else "ltr"} $symbol"
                assertTrue("$label: pill centre ${pill.center.x} vs card centre ${card.center.x}", kotlin.math.abs(pill.center.x - card.center.x) <= oneDp)
                assertTrue("$label: the pill keeps its own width (${pill.width} of ${card.width})", pill.width < card.width * 0.8f)
                // the visible pill may be shorter: Compose widens its touch area to the 48 dp minimum
                val touch = pillNode.touchBoundsInRoot
                val min = with(compose.density) { 48.dp.toPx() } - oneDp
                assertTrue("$label: touch target ${touch.width} x ${touch.height} px", touch.height >= min && touch.width >= min)
            }
            if (rtl) {
                // the card really is laid out right to left: the balance sits on the left of the symbol
                val balance = compose.onNodeWithTag("assetBalance:HP", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
                val card = compose.onNodeWithTag("asset:HP", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
                assertTrue("rtl: balance at ${balance.center.x} should be left of ${card.center.x}", balance.center.x < card.center.x)
            }
        } finally {
            com.ecency.core.l10n.L10n.setLanguage(com.ecency.core.l10n.L10n.SOURCE)
        }
    }

    // RN AssetIcon: the logo is contained (aspect fit) and centred in its box at RN's size, never cropped
    private fun assertIconFits(tag: String, sizeDp: Int) {
        until { exists("assetIconImage:$tag") }
        val box = compose.onNodeWithTag("assetIcon:$tag", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val image = compose.onNodeWithTag("assetIconImage:$tag", useUnmergedTree = true).fetchSemanticsNode()
        val scale = image.config.getOrNull(com.ecency.app.ui.AssetIconScale)
        assertEquals("$tag: content scale", androidx.compose.ui.layout.ContentScale.Fit, scale)
        val oneDp = with(compose.density) { 1.dp.toPx() }
        val size = with(compose.density) { sizeDp.dp.toPx() }
        assertTrue("$tag: box ${box.width} x ${box.height} px, RN size $size", kotlin.math.abs(box.width - size) <= oneDp && kotlin.math.abs(box.height - size) <= oneDp)
        val b = image.boundsInRoot
        assertTrue("$tag: image $b inside box $box", b.left >= box.left - 0.5f && b.top >= box.top - 0.5f && b.right <= box.right + 0.5f && b.bottom <= box.bottom + 0.5f)
        assertTrue("$tag: image centred in $box, at ${b.center}", (b.center - box.center).getDistance() <= oneDp)
    }

    @Test
    @Config(qualifiers = "w360dp-h1600dp")
    fun theWalletRowIconsFitTheirBox() {
        launch(Navigator(NavState().selectTab(AppTab.WALLET)))
        until { exists("asset:HBD") }
        for (symbol in listOf("POINTS", "HP", "HIVE", "HBD")) assertIconFits("row:$symbol", 32)
    }

    @Test
    fun theAssetDetailsIconFitsItsBox() {
        launch(Navigator(NavState().push(AppScreen.AssetDetails("HBD"))))
        assertIconFits("details:HBD", 40)
    }

    @Test
    fun theAssetPickerIconsFitTheirBox() {
        val base = node.auth.rest
        node.auth.rest = { r ->
            if (r.url.endsWith("/wallet-api/portfolio-v2")) {
                HttpResult(200, portfolio.dropLast(2) + """,
                    {"name":"BNB Chain","symbol":"BNB","layer":"chain","balance":0,"precision":18},
                    {"name":"Leo","symbol":"LEO","layer":"engine","balance":1,"precision":3,"iconUrl":"https://images.hive.blog/DQmTcMRb769g2g5qfbsAVEGumuFj5gmo4oKpnqMQAp6QLNY/image.png"}]}""")
            } else {
                base?.invoke(r)
            }
        }
        launch(Navigator(NavState().push(AppScreen.AssetsSelect)))
        until { exists("available:LEO") }
        for (symbol in listOf("BNB", "LEO")) assertIconFits("pick:$symbol", 24)
    }

    private fun exists(tag: String) = compose.onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    /** [compose.await]: load does not make it fail (ComposeAwait.kt). */
    private fun until(condition: () -> Boolean) = compose.await("condition") { compose.waitForIdle(); condition() }

    private fun text(tag: String): String =
        compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty()

    @Test
    fun anOpenOrdersCancelTargetDoesNotReachIntoItsAmount() {
        node.extra.let { base ->
            node.extra = { m, r ->
                if (m == "condenser_api.get_open_orders") {
                    """[{"orderid":77,"created":"2026-10-05T10:00:00","expiration":"2026-11-05T10:00:00","for_sale":1000,"sell_price":{"base":"1.000 HIVE","quote":"0.250 HBD"}}]"""
                } else {
                    base?.invoke(m, r)
                }
            }
        }
        launch(Navigator(NavState().push(AppScreen.AssetDetails("HIVE"))))
        until { exists("cancelOrder:77") }
        val target = compose.onNodeWithTag("cancelOrder:77", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val amount = compose.onAllNodes(androidx.compose.ui.test.SemanticsMatcher("the order's amount") {
            it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("activityAmount:") == true
        }, useUnmergedTree = true).fetchSemanticsNodes().map { it.boundsInRoot }.first { it.top < target.bottom && it.bottom > target.top }
        // Compose widens a small target's touch area to 48 dp around its centre: that area must stay clear of the amount
        val half = with(compose.density) { 24.dp.toPx() }
        val touchLeft = minOf(target.left, target.center.x - half)
        assertTrue("touch area from $touchLeft reaches into the amount ending at ${amount.right}", touchLeft >= amount.right)
    }

    /** A balance that could not be read is no zero: the card and the page say so, and a tap asks again. */
    @Test
    fun aBalanceThatCouldNotBeReadSaysSoAndATapAsksAgain() {
        val base = node.auth.rest
        val unread = portfolio.replace("\"balance\":5,", "\"balance\":0,\"error\":\"timeout\",")
        var answer = unread
        node.auth.rest = { r -> if (r.url.endsWith("/wallet-api/portfolio-v2")) HttpResult(200, answer) else base?.invoke(r) }
        launch(Navigator(NavState().selectTab(AppTab.WALLET)))
        until { exists("asset:POINTS") }
        assertEquals("--.--", text("walletTotal"))
        compose.scrollListTo("walletList", hasTestTag("asset:HBD"))
        assertEquals("--.--", text("assetBalance:HBD"))
        assertFalse(exists("assetFiat:HBD"))
        compose.onNodeWithTag("asset:HBD").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        until { exists("detailsFailed") }
        assertFalse(exists("assetActions"))
        answer = portfolio
        compose.onNodeWithTag("detailsFailed").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        until { exists("assetActions") }
        assertFalse(exists("detailsFailed"))
    }

    @Test
    fun theWalletTabListsTheAssetsAndOpensTheirDetailsWithSortedHistory() {
        val navigator = Navigator(NavState().selectTab(AppTab.WALLET))
        launch(navigator)
        until { exists("asset:POINTS") }
        assertEquals("$20.59", text("walletTotal")) // 12.5 + 3.08625 + 5, two decimals: POINTS has no fiat value (#3804)
        assertEquals("100.000", text("assetBalance:POINTS"))
        assertFalse(exists("assetFiat:POINTS")) // whatever rate the server sends (0.002 here)
        assertTrue(exists("claim:POINTS")) // RN: POINTS always offers its button (Get Points with nothing pending)
        compose.scrollListTo("walletList", hasTestTag("asset:HIVE"))
        assertEquals("$3.09", text("assetFiat:HIVE")) // the other assets keep theirs
        compose.onNodeWithTag("asset:HIVE").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        until { exists("activity:7_2026-10-05T10:00:00") }
        assertTrue(navigator.state.top == AppScreen.AssetDetails("HIVE"))
        assertTrue(exists("action:transfer"))
        // the repeat button opens the transfer screen for the other party
        compose.onNodeWithTag("repeat:7_2026-10-05T10:00:00", useUnmergedTree = true).performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        until { exists("transferForm") }
        assertEquals(AppScreen.Transfer("transfer", "HIVE", "hive", "spike-bob"), navigator.state.top)
    }

    // the check-in and the login are one word in these languages: each way to earn keeps its own place in the row
    @Test
    fun thePointsScreenShowsEveryWayToEarnInGerman() = assertEveryWayToEarnShows("de-DE")

    @Test
    fun thePointsScreenShowsEveryWayToEarnInIndonesian() = assertEveryWayToEarnShows("id-ID")

    private fun assertEveryWayToEarnShows(language: String) {
        com.ecency.core.l10n.L10n.setLanguage(language)
        try {
            launch(Navigator(NavState().selectTab(AppTab.WALLET)))
            until { exists("asset:POINTS") }
            compose.onNodeWithTag("asset:POINTS").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
            until { exists("pointsEarn") }
            for (way in com.ecency.core.app.WalletCopy.POINTS_EARN) compose.scrollListTo("pointsEarn", hasText(way.name) and hasText(way.points))
        } finally {
            com.ecency.core.l10n.L10n.setLanguage(com.ecency.core.l10n.L10n.SOURCE)
        }
    }

    /** A Hive user's request: a reward's details name the post that earned it; tapping that opens it, a long press copies its link. */
    @Test
    fun aRewardsPostLinkInItsDetailsOpensThePost() {
        node.extra.let { base ->
            node.extra = { m, r ->
                if (m == "condenser_api.get_account_history") {
                    """[[9,{"trx_id":"${"0".repeat(40)}","timestamp":"2026-10-05T10:00:00","op":["curation_reward",{"curator":"tester","reward":"2000000.000000 VESTS","comment_author":"spike-alice","comment_permlink":"a-post"}]}]]"""
                } else {
                    base?.invoke(m, r)
                }
            }
        }
        val navigator = Navigator(NavState().push(AppScreen.AssetDetails("HP")))
        launch(navigator)
        val key = "9_2026-10-05T10:00:00"
        until { exists("activity:$key") }
        compose.onNodeWithTag("activity:$key").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        until { exists("postLink:$key") }
        val link = compose.onNodeWithTag("postLink:$key", useUnmergedTree = true)
        assertEquals(com.ecency.core.app.WalletUiCopy.OPEN_POST, link.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsActions.OnClick].label)
        link.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnLongClick)
        assertEquals(listOf("https://ecency.com/@spike-alice/a-post"), copied)
        link.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        until { navigator.state.top == AppScreen.Post("spike-alice", "a-post") }
    }

    /** Tester report: after a claim the balance stayed as it was until a manual refresh: the portfolio is read again until it shows the claim. */
    @Test
    @Config(qualifiers = "w360dp-h740dp")
    fun aClaimShowsInTheBalanceWithoutARefresh() {
        // the server shows the claim on a read after the broadcast, as the portfolio does once it catches up
        val base = node.auth.rest
        node.auth.rest = { r ->
            if (r.url.endsWith("/wallet-api/portfolio-v2") && node.broadcasts().isNotEmpty()) {
                HttpResult(200, portfolio.replace("\"balance\":50,\"fiatRate\":0.25,\"precision\":3,\"actions\":[{\"id\":\"delegate_vesting_shares\"}],\"pendingRewards\":0.5,\"staked\":50", "\"balance\":50.5,\"fiatRate\":0.25,\"precision\":3,\"actions\":[{\"id\":\"delegate_vesting_shares\"}],\"pendingRewards\":0,\"staked\":50.5"))
            } else {
                base?.invoke(r)
            }
        }
        launch(Navigator(NavState().selectTab(AppTab.WALLET)))
        until { exists("claim:HP") }
        assertEquals("50.000", text("assetBalance:HP"))
        assertEquals("$20.59", text("walletTotal"))
        compose.onNodeWithTag("claim:HP", useUnmergedTree = true).performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        try { until { node.broadcasts().isNotEmpty() && text("assetBalance:HP") == "50.500" } } catch (e: AssertionError) {
            throw AssertionError("balance=${text("assetBalance:HP")} sends=${env.walletSends.current} sent=${node.sent.map { it.substringAfter("method\":\"").substringBefore('"') }}")
        }
        assertTrue(node.broadcasts().single().contains("claim_reward_balance"))
        assertFalse(exists("claim:HP")) // nothing pending any more
        assertEquals("$20.71", text("walletTotal")) // 20.58625 + 0.5 HP * 0.25
    }

    @Test
    fun aHistoryCategoryAsksTheChainForItsOperationsOnly() {
        val masks = java.util.Collections.synchronizedList(mutableListOf<String?>())
        node.extra.let { base ->
            node.extra = { m, r ->
                if (m == "condenser_api.get_account_history") masks += r.toString()
                base?.invoke(m, r)
            }
        }
        launch(Navigator(NavState().push(AppScreen.AssetDetails("HBD"))))
        until { exists("tab:history:INTEREST") }
        // web's groups that HBD has, All selected
        assertTrue(listOf("ALL", "TRANSFERS", "MARKET", "INTEREST", "REWARDS").all { exists("tab:history:$it") })
        assertFalse(exists("tab:history:STAKE"))
        assertEquals(true, compose.onNodeWithTag("tab:history:ALL", useUnmergedTree = true).fetchSemanticsNode().config.getOrNull(SemanticsProperties.Selected))
        val before = masks.size
        compose.onNodeWithTag("tab:history:INTEREST", useUnmergedTree = true).performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        until { masks.size > before }
        val interest = com.ecency.core.api.wallet.WalletHistory.mask(listOf("interest")).first!!
        assertTrue(masks.last(), masks.last()!!.contains(interest))
        until { compose.onNodeWithTag("tab:history:INTEREST", useUnmergedTree = true).fetchSemanticsNode().config.getOrNull(SemanticsProperties.Selected) == true }
    }

    /** Tester report: a Points transfer shows the sender's and the recipient's avatars, as RN did. */
    @Test
    fun aPointsTransferShowsTheRecipientsAvatar() {
        launch(Navigator(NavState().push(AppScreen.Transfer("ecency_point_transfer", "POINT", "points"))))
        until { exists("transferForm") && exists("transferAvatars") }
        compose.onNodeWithTag("transferTo").performTextInput("spike-bob")
        until { exists("transferAvatar:spike-bob") }
    }

    /** A corrected account name is another account: the keyboard leaves what is typed there alone. A memo is ordinary text. */
    @Test
    fun theKeyboardNeverCorrectsAnAccountNameOrAPermlink() {
        val navigator = Navigator()
        launch(navigator)
        val corrected = listOf(
            AppScreen.Transfer("transfer", "HIVE", "hive") to "transferTo",
            AppScreen.Transfer("transfer", "HBD", "hive") to "transferMemo",
            AppScreen.Transfer("delegate_vesting_shares", "HP", "hive") to "delegateTo",
            AppScreen.Transfer("set_withdraw_vesting_route", "HP", "hive") to "routeAccount",
            AppScreen.Redeem("promote") to "redeemPermlink",
        ).filter { (screen, field) ->
            compose.runOnUiThread { navigator.pushGated(screen, loggedIn = true) }
            until { navigator.state.top == screen && compose.onAllNodes(hasTestTag(field)).fetchSemanticsNodes().size == 1 }
            compose.onNodeWithTag(field).performScrollTo()
            compose.mayCorrect(field)
        }
        assertEquals(listOf("transferMemo"), corrected.map { it.second })
    }

    /** The memo last sent to an exchange is offered under the memo field, and filled in only on a tap. */
    @Test
    fun theMemoLastSentToAnExchangeIsOfferedAndFilledOnATap() {
        val navigator = Navigator(NavState().push(AppScreen.Transfer("transfer", "HIVE", "hive")))
        launch(navigator)
        until { exists("transferForm") && text("transferBalance").contains("12.345") }
        env.exchangeMemos.save(env.session.current.username!!, "bittrex", "104857")
        compose.onNodeWithTag("transferTo").performTextInput("bittrex")
        until { exists("useSavedMemo") }
        val typed = { compose.onNodeWithTag("transferMemo").fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty() }
        assertEquals("never filled in by itself", "", typed())
        compose.onNodeWithTag("useSavedMemo").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        try { until { typed() == "104857" && !exists("useSavedMemo") } } catch (e: AssertionError) {
            throw AssertionError("typed=${typed()} state=${navigator.top.peek<com.ecency.core.app.TransferModel>("transfer")?.current}")
        }
    }

    /** #3633: a key in the memo shows the warning and keeps Next off; an ordinary memo clears both. */
    @Test
    fun aKeyInTheMemoShowsTheWarningAndKeepsNextOff() {
        fun nextEnabled() = compose.onAllNodes(hasTestTag("transferNext")).fetchSemanticsNodes().firstOrNull()?.config?.contains(androidx.compose.ui.semantics.SemanticsProperties.Disabled) == false
        launch(Navigator(NavState().push(AppScreen.Transfer("transfer", "HIVE", "hive"))))
        until { exists("transferForm") && text("transferBalance").contains("12.345") }
        compose.onNodeWithTag("transferTo").performTextInput("spike-bob")
        compose.onNodeWithTag("transferAmount").performTextInput("1.5")
        until { nextEnabled() }
        val wif = com.ecency.core.hive.PrivateKey.fromSeed("ecency-native-memo-ui").toWif()
        compose.onNodeWithTag("transferMemo").performTextInput("verify $wif")
        until { exists("memoHasSecret") }
        assertFalse("Next stays off", nextEnabled())
        compose.onNodeWithTag("transferMemo").performTextReplacement("thanks")
        until { !exists("memoHasSecret") && nextEnabled() }
        assertTrue(node.broadcasts().isEmpty())
    }

    /** #3633: a `#` memo says it will be encrypted on a HIVE transfer; a Points transfer refuses it and keeps Next off. */
    @Test
    fun aHashMemoSaysItIsEncryptedOrWhyItCannotBe() {
        fun nextEnabled() = compose.onAllNodes(hasTestTag("transferNext")).fetchSemanticsNodes().firstOrNull()?.config?.contains(androidx.compose.ui.semantics.SemanticsProperties.Disabled) == false
        launch(Navigator(NavState().push(AppScreen.Transfer("ecency_point_transfer", "POINT", "points"))))
        until { exists("transferForm") }
        compose.onNodeWithTag("transferTo").performTextInput("spike-bob")
        compose.onNodeWithTag("transferAmount").performTextInput("1")
        compose.onNodeWithTag("transferMemo").performTextInput("#secret")
        until { exists("memoEncryptUnsupported") && exists("transferNext") }
        assertFalse("Next stays off", nextEnabled())
        compose.onNodeWithTag("transferMemo").performTextReplacement("public")
        until { !exists("memoEncryptUnsupported") }
        assertTrue(node.broadcasts().isEmpty())
    }

    @Test
    fun aHashMemoOnAHiveTransferSaysItWillBeEncrypted() {
        launch(Navigator(NavState().push(AppScreen.Transfer("transfer", "HIVE", "hive"))))
        until { exists("transferForm") && text("transferBalance").contains("12.345") }
        compose.onNodeWithTag("transferMemo").performTextInput("#rent")
        until { exists("memoEncrypted") }
        assertFalse(exists("memoEncryptNoKey"))
    }

    @Test
    fun aTransferIsConfirmedOnceAndBroadcastAsTheSdksOperation() {
        val navigator = Navigator(NavState().push(AppScreen.Transfer("transfer", "HIVE", "hive")))
        launch(navigator)
        until { exists("transferForm") && text("transferBalance").contains("12.345") }
        compose.onNodeWithTag("transferTo").performTextInput("spike-bob")
        compose.onNodeWithTag("transferAmount").performTextInput("1.5")
        compose.onNodeWithTag("transferMemo").performTextInput("thanks")
        until { compose.onAllNodes(hasTestTag("transferNext")).fetchSemanticsNodes().firstOrNull()?.config?.contains(androidx.compose.ui.semantics.SemanticsProperties.Disabled) == false }
        compose.onNodeWithTag("transferNext").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        try { until { exists("transferConfirm") } } catch (e: AssertionError) {
            throw AssertionError("state=${navigator.top.peek<com.ecency.core.app.TransferModel>("transfer")?.current}")
        }
        assertEquals("the question names what is signed", "Amount: 1.500 HIVE\nTo: @spike-bob\nMemo: thanks", text("continueSummary"))
        compose.onNodeWithTag("transferConfirm").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        try {
            until { node.broadcasts().isNotEmpty() && navigator.state.top == null }
        } catch (e: AssertionError) {
            throw AssertionError("sends=${env.walletSends.current} sent=${node.sent.map { it.substringAfter("method\":\"").substringBefore('"') }} top=${navigator.state.top}")
        }
        val sent = node.broadcasts().single()
        assertTrue(sent, sent.contains(""""operations":[["transfer",{"from":"tester","to":"spike-bob","amount":"1.500 HIVE","memo":"thanks"}]]"""))
    }

    @Test
    fun aSwapThatWentThroughReplacesItsFormWithTheDoneStateUntilANewSwap() {
        node.extra.let { base ->
            node.extra = { method, params ->
                when (method) {
                    "condenser_api.get_order_book" -> """{"bids":[{"created":"x","hbd":25000,"hive":100000,"order_price":{"base":"x","quote":"y"},"real_price":"0.25000000"}],"asks":[{"created":"x","hbd":26000,"hive":100000,"real_price":"0.26000000"}]}"""
                    "condenser_api.get_ticker" -> """{"latest":"0.25","lowest_ask":"0.26","highest_bid":"0.25"}"""
                    else -> base?.invoke(method, params)
                }
            }
        }
        node.auth.rest.let { base ->
            // the wallet reload after the broadcast finds the HIVE spent
            node.auth.rest = { r ->
                if (r.url.endsWith("/wallet-api/portfolio-v2") && node.broadcasts().isNotEmpty()) HttpResult(200, portfolio.replace(""""balance":12.345""", """"balance":0""").replace(""""liquid":12.345""", """"liquid":0"""))
                else base?.invoke(r)
            }
        }
        val navigator = Navigator(NavState().push(AppScreen.Trade("HIVE")))
        launch(navigator)
        until { exists("tradeScreen") && text("tradeBalance").contains("12.345") && text("tradeRate").isNotEmpty() }
        compose.onNodeWithTag("tradeBalance").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        until { compose.onAllNodes(hasTestTag("tradeNext")).fetchSemanticsNodes().firstOrNull()?.config?.contains(SemanticsProperties.Disabled) == false }
        compose.onNodeWithTag("tradeNext").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        until { exists("tradeConfirm") }
        compose.onNodeWithTag("tradeConfirm").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        val model = { navigator.top.peek<com.ecency.core.app.TradeModel>("trade")!! }
        try {
            until { exists("tradeResultTitle") && model().current.balance == 0.0 }
        } catch (e: AssertionError) {
            throw AssertionError("state=${model().current}")
        }
        assertEquals(com.ecency.core.app.TradeCopy.SUCCESSFUL, text("tradeResultTitle"))
        assertEquals(com.ecency.core.app.TradeCopy.summary("12.345 HIVE", "3.086 HBD"), text("tradeSummary"))
        // the form is gone: no field with the swapped amount, no balance warning, nothing to send again
        assertFalse(exists("tradeFrom"))
        assertFalse(exists("tradeErrors"))
        assertFalse(exists("tradeNext"))
        assertTrue(exists("tradeDone"))
        compose.onNodeWithTag("tradeNew").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        until { exists("tradeFrom") }
        assertFalse(exists("tradeResult"))
        assertEquals("", model().current.fromAmount)
        assertTrue(text("tradeBalance"), text("tradeBalance").contains("0.000"))
        assertEquals(1, node.broadcasts().size)
    }

    @Test
    fun withTheAppLockOnATransferAsksForThePinBeforeSigning() {
        com.ecency.core.secure.PinLock(KeyVault(node.store), 16).setPin("1234")
        val navigator = Navigator(NavState().push(AppScreen.Transfer("transfer", "HIVE", "hive")))
        launch(navigator)
        until { exists("pinScreen") } // cold start locks
        "1234".forEach { d -> compose.onNodeWithTag("pinKey$d", useUnmergedTree = true).performClick() }
        until { env.appLock.current.prompt == null && exists("transferForm") && text("transferBalance").contains("12.345") }
        compose.onNodeWithTag("transferTo").performTextInput("spike-bob")
        compose.onNodeWithTag("transferAmount").performTextInput("1.5")
        until { compose.onAllNodes(hasTestTag("transferNext")).fetchSemanticsNodes().firstOrNull()?.config?.contains(androidx.compose.ui.semantics.SemanticsProperties.Disabled) == false }
        compose.onNodeWithTag("transferNext").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        until { exists("transferConfirm") }
        compose.onNodeWithTag("transferConfirm").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        until { exists("pinScreen") }
        assertTrue("nothing signed before the PIN", node.broadcasts().isEmpty())
        "1234".forEach { d -> compose.onNodeWithTag("pinKey$d", useUnmergedTree = true).performClick() }
        until { node.broadcasts().isNotEmpty() }
        assertTrue(node.broadcasts().single().contains(""""to":"spike-bob","amount":"1.500 HIVE""""))
    }

    @Test
    fun anUndecidedSendShowsTheCheckYourWalletStateWithASpinnerAndNoRetryButton() {
        compose.setContent { EcencyTheme(dark = false) { SendPhasePanel(SendPhase.Checking(), onClose = {}) } }
        assertTrue(exists("checkWallet"))
        assertTrue(exists("checkSpinner"))
        assertTrue(compose.onAllNodes(hasText("This may already have gone through", substring = true)).fetchSemanticsNodes().isNotEmpty())
        assertFalse(compose.onAllNodes(hasText("Try again", substring = true)).fetchSemanticsNodes().isNotEmpty())
        assertFalse(compose.onAllNodes(hasText("Retry", substring = true)).fetchSemanticsNodes().isNotEmpty())
    }

    @Test
    fun theJournalNoticeSpinsWhileCheckingAndCanBeDismissedOnceDecided() {
        var dismissed = 0
        val checking = JournalEntry("tester", "a1", "ab".repeat(20), "2026-10-06T11:00:00", "transfer")
        compose.setContent {
            EcencyTheme(dark = false) {
                androidx.compose.foundation.layout.Column {
                    JournalNotice(checking, onDismiss = { dismissed++ })
                    JournalNotice(checking.copy(actionId = "a2", outcome = JournalOutcome.WENT_THROUGH), onDismiss = { dismissed++ })
                }
            }
        }
        assertTrue(exists("journalSpinner"))
        assertTrue(compose.onAllNodes(hasText("Your transfer from @tester went through.")).fetchSemanticsNodes().isNotEmpty())
        assertEquals(1, compose.onAllNodes(hasTestTag("journalDismiss"), useUnmergedTree = true).fetchSemanticsNodes().size)
        compose.onNodeWithTag("journalDismiss").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        assertEquals(1, dismissed)
    }

    /**
     * User report (Android): the gift could not send a tip, a wallet transfer could. On a phone with the keyboard up
     * (here a 400 dp tall window at a larger text size) the sheet did not scroll, so Send sat below the screen out of
     * reach. A real tap (performClick, not a semantics action) must reach it.
     */
    /**
     * User report (Android): with many Hive Engine tokens held, the tip sheet showed tokens only, with no amount field
     * in sight. Like RN tippingDialogContent (and iOS), the tip offers every token held, enabled in the wallet or not,
     * in one row that scrolls sideways, so the amount field stays on screen however many tokens the account holds.
     */
    @Test
    @Config(qualifiers = "w360dp-h740dp")
    fun manyEngineTokensSitInOneRowAndLeaveTheAmountInSight() {
        val tokens = (1..60).joinToString(",") { """{"name":"Token $it","symbol":"TOK$it","layer":"engine","balance":$it.5,"fiatRate":0,"precision":3,"actions":[],"pendingRewards":0}""" }
        val rich = portfolio.removeSuffix("]}") + ",$tokens]}"
        val base = node.auth.rest
        node.auth.rest = { r -> if (r.url.endsWith("/wallet-api/portfolio-v2")) HttpResult(200, rich) else base?.invoke(r) }
        launch(Navigator(NavState().push(AppScreen.Post("alice", "trending-one"))))
        until { exists("tip") }
        compose.onAllNodes(hasTestTag("tip"), useUnmergedTree = true).onFirst().performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        until { exists("tipCurrency:TOK60") }
        val first = compose.onNodeWithTag("tipCurrency:HIVE").fetchSemanticsNode().positionInRoot
        val last = compose.onNodeWithTag("tipCurrency:TOK60").fetchSemanticsNode().positionInRoot
        assertEquals("the tokens wrap into rows", first.y, last.y, 0.5f)
        compose.onNodeWithTag("tipAmount").assertIsDisplayed()
        compose.onNodeWithTag("tipCurrency:TOK60").performScrollTo().performClick()
        compose.onNodeWithTag("tipAmount").performTextInput("1")
        compose.onNodeWithTag("tipSend").performScrollTo().assertIsDisplayed().performClick()
        until { exists("tipConfirm") }
        assertTrue(compose.onAllNodes(hasText("TOK60", substring = true)).fetchSemanticsNodes().isNotEmpty())
    }

    @Test
    @Config(qualifiers = "w360dp-h400dp")
    fun onAShortWindowTheTipSheetScrollsToSend() {
        launch(Navigator(NavState().push(AppScreen.Post("alice", "trending-one"))), fontScale = 1.3f)
        until { exists("tip") }
        compose.onAllNodes(hasTestTag("tip"), useUnmergedTree = true).onFirst().performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        until { exists("tipSheet") }
        compose.onNodeWithTag("tipAmount").performTextInput("1")
        compose.onNodeWithTag("tipSend").performScrollTo().assertIsDisplayed().performClick()
        until { exists("tipConfirm") }
    }

    /** The longest history the chart is given fits into one canvas on the densest phones. */
    @Test
    fun theLongestBalanceHistoryFitsTheChart() {
        val points = List(com.ecency.core.app.BalanceAnalyticsModel.MAX_POINTS) { com.ecency.core.app.ChartPoint(it.toDouble(), "") }
        compose.setContent {
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(4.5f)) {
                com.ecency.app.ui.BalanceChart(points, onNearStart = {})
            }
        }
        compose.onNodeWithTag("balanceChart").assertIsDisplayed()
    }

    /** More than the account holds: the sheet says so, and Send does nothing. */
    @Test
    fun aTipAboveTheBalanceSaysWhyItDoesNotSend() {
        launch(Navigator(NavState().push(AppScreen.Post("alice", "trending-one"))))
        until { exists("tip") }
        compose.onAllNodes(hasTestTag("tip"), useUnmergedTree = true).onFirst().performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        until { exists("tipSheet") }
        compose.onNodeWithTag("tipAmount").performTextInput("1")
        assertFalse(exists("tipOverBalance"))
        compose.onNodeWithTag("tipAmount").performTextReplacement("100000000")
        until { exists("tipOverBalance") }
        compose.onNodeWithTag("tipSend").assertIsNotEnabled()
    }

    @Test
    fun theTipSheetSendsATipToThePostsAuthor() {
        val navigator = Navigator(NavState().push(AppScreen.Post("alice", "trending-one")))
        launch(navigator)
        until { exists("tip") }
        compose.onAllNodes(hasTestTag("tip"), useUnmergedTree = true).onFirst().performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        until { exists("tipSheet") }
        compose.onNodeWithTag("tipAmount").performTextInput("1")
        compose.onNodeWithTag("tipSend").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        until { exists("tipConfirm") }
        compose.onNodeWithTag("tipConfirm").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        until { node.broadcasts().isNotEmpty() }
        val sent = node.broadcasts().single()
        // the first gift button of the screen: the post's own, or its comment's (RN tips a comment's author too)
        assertTrue(sent, sent.contains(""""to":"alice","amount":"1.000 HIVE","memo":"Tip for @alice/trending-one"""") ||
            sent.contains(""""to":"carol","amount":"1.000 HIVE","memo":"Tip for @carol/re-one""""))
    }

    /** Rows of another asset between two of HIVE's: the list says there is more, and a tap reads on until the older one shows. */
    @Test
    @Config(qualifiers = "w411dp-h891dp")
    fun aHistoryWithAQuietStretchOffersToGoOnAndFindsTheOlderRow() {
        val base = node.extra
        node.extra = { m, r ->
            if (m == "condenser_api.get_account_history") {
                val start = r.getValue("params").jsonArray[1].jsonPrimitive.content.toLong()
                val newest = if (start < 0) 101L else start
                listOf(newest - 1, newest).filter { it >= 0 }.joinToString(",", "[", "]") { n ->
                    """[$n,{"trx_id":"${"ab".repeat(20)}","timestamp":"2026-10-05T10:00:00","op":["transfer",{"from":"spike-bob","to":"tester","amount":"$n.000 ${if (n == 101L || n == 80L) "HIVE" else "HBD"}","memo":""}]}]"""
                }
            } else {
                base?.invoke(m, r)
            }
        }
        launch(Navigator(NavState().push(AppScreen.AssetDetails("HIVE"))))
        fun shows(amount: String) = compose.onAllNodes(hasText(amount), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        until { shows("101.000 HIVE") }
        compose.await("the list says there is more") { exists("historyMore") }
        assertFalse("read as far as one look goes", shows("80.000 HIVE"))
        compose.onNodeWithTag("historyMore").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        until { shows("80.000 HIVE") }
    }

    /** The sheet handle's own dismissal (injected touches do not reach a sheet window under Robolectric). */
    private fun dismissSheet() {
        compose.onAllNodes(androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsActions.Dismiss), useUnmergedTree = true).onLast()
            .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.Dismiss)
        repeat(60) { org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle(); compose.mainClock.advanceTimeByFrame() }
    }

    private fun tipHeldOnItsWay(): kotlinx.coroutines.CompletableDeferred<Unit> {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>().also { node.broadcastGate = it }
        launch(Navigator(NavState().push(AppScreen.Post("alice", "trending-one"))))
        until { exists("tip") }
        compose.onAllNodes(hasTestTag("tip"), useUnmergedTree = true).onFirst().performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        until { exists("tipSheet") }
        compose.onNodeWithTag("tipAmount").performTextInput("1")
        compose.onNodeWithTag("tipSend").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        until { exists("tipConfirm") }
        compose.onNodeWithTag("tipConfirm").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        until { node.broadcasts().isNotEmpty() }
        return gate
    }

    /** The tip sheet covers the whole app: it waits while the tip goes out, and closes once only the chain's word is missing. */
    @Test
    fun aTipsSheetStaysWhileItSendsAndHasACloseButtonWhileTheChainIsAsked() {
        val gate = tipHeldOnItsWay()
        until { exists("sending") }
        dismissSheet()
        assertTrue("the tip is on its way", exists("tipSheet"))
        node.broadcastDown = true
        gate.complete(Unit)
        until { exists("checkWallet") }
        assertTrue("a way out while the chain is asked", exists("checkClose"))
        compose.onNodeWithTag("checkClose").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        until { !exists("tipSheet") }
    }

    @Test
    fun aTipsSheetCanBeSwipedAwayWhileTheChainIsAsked() {
        val gate = tipHeldOnItsWay()
        node.broadcastDown = true
        gate.complete(Unit)
        until { exists("checkWallet") }
        dismissSheet()
        assertFalse("the app is not locked behind the sheet", exists("tipSheet"))
    }

    @Test
    fun anRcDelegationsSheetClosesWhileTheChainIsAsked() {
        val base = node.extra
        node.extra = { m, r ->
            when (m) {
                "rc_api.find_rc_accounts" -> """{"rc_accounts":[{"account":"tester","rc_manabar":{"current_mana":"50000000000","last_update_time":1791288000},"max_rc":"100000000000","received_delegated_rc":0}]}"""
                "rc_api.list_rc_direct_delegations" -> """{"rc_direct_delegations":[]}"""
                else -> base?.invoke(m, r)
            }
        }
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>().also { node.broadcastGate = it }
        compose.runOnUiThread { env.session.start() }
        val model = env.rcDelegateModel("spike-bob")
        val open = androidx.compose.runtime.mutableStateOf(true)
        compose.setContent { EcencyTheme(dark = false) { if (open.value) com.ecency.app.ui.RcDelegateSheet(model, onDismiss = { open.value = false }) } }
        until { exists("rcDelegateAvailable") }
        compose.onNodeWithTag("rcDelegateAmount").performTextInput("10")
        compose.onNodeWithTag("rcDelegateReview").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        until { exists("rcDelegateConfirm") }
        compose.onNodeWithTag("rcDelegateConfirm").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        until { node.broadcasts().isNotEmpty() && exists("sending") }
        dismissSheet()
        assertTrue("the delegation is on its way", open.value)
        node.broadcastDown = true
        gate.complete(Unit)
        until { exists("checkWallet") }
        assertTrue("a way out while the chain is asked", exists("checkClose"))
        dismissSheet()
        assertFalse("the app is not locked behind the sheet", open.value)
        model.close()
    }

    @Test
    fun aPointsTipOnACommentSendsAPointTransferToTheCommentsAuthor() {
        launch(Navigator(NavState().push(AppScreen.Post("alice", "trending-one"))))
        compose.scrollListTo("postList", hasTestTag("comment:carol/re-one"))
        compose.onAllNodes(hasTestTag("tip") and hasAnyAncestor(hasTestTag("comment:carol/re-one")), useUnmergedTree = true).onFirst()
            .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        until { exists("tipSheet") }
        until { compose.onAllNodes(hasText("100.000"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("tipCurrency:POINTS").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        compose.onNodeWithTag("tipAmount").performTextInput("1")
        compose.onNodeWithTag("tipSend").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        until { exists("tipConfirm") }
        compose.onNodeWithTag("tipConfirm").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        until { node.broadcasts().isNotEmpty() }
        val sent = node.broadcasts().single()
        assertTrue(sent, sent.contains("ecency_point_transfer"))
        assertTrue(sent, sent.contains("""\"receiver\":\"carol\"""") && sent.contains("""\"amount\":\"1.000 POINT\"""") && sent.contains("""Tip for @carol/re-one"""))
    }

    /** A posting-key login: the POINTS tip on a comment asks for the active key once, then sends. */
    @Test
    fun aPointsTipOnACommentFromAPostingKeyLoginAsksForTheActiveKey() {
        val active = com.ecency.core.hive.PrivateKey.fromSeed("ecency-tests-throwaway-active-tip")
        KeyVault(node.store).save(VaultAccount("tester", AuthType.POSTING_KEY, postingKey = node.key.toWif(), accessToken = "access-tester"))
        node.extra.let { base ->
            node.extra = { m, r ->
                if (m == "condenser_api.get_accounts") {
                    """[{"name":"tester","balance":"12.345 HIVE","hbd_balance":"5.000 HBD","reward_vesting_balance":"1000.000000 VESTS","vesting_shares":"100000.000000 VESTS",
                       "posting":{"weight_threshold":1,"account_auths":[],"key_auths":[["${node.key.publicKey()}",1]]},
                       "active":{"weight_threshold":1,"account_auths":[],"key_auths":[["${active.publicKey()}",1]]},"memo_key":"${node.key.publicKey()}","posting_json_metadata":"","json_metadata":""}]"""
                } else base?.invoke(m, r)
            }
        }
        launch(Navigator(NavState().push(AppScreen.Post("alice", "trending-one"))))
        compose.scrollListTo("postList", hasTestTag("comment:carol/re-one"))
        compose.onAllNodes(hasTestTag("tip") and hasAnyAncestor(hasTestTag("comment:carol/re-one")), useUnmergedTree = true).onFirst()
            .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        until { exists("tipSheet") }
        until { compose.onAllNodes(hasText("100.000"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("tipCurrency:POINTS").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        compose.onNodeWithTag("tipAmount").performTextInput("1")
        compose.onNodeWithTag("tipSend").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        until { exists("tipConfirm") }
        compose.onNodeWithTag("tipConfirm").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        until { exists("authUpgrade") }
        compose.onNodeWithTag("upgradeKey", useUnmergedTree = true).performTextInput(active.toWif())
        compose.mainClock.advanceTimeBy(2_000)
        compose.waitForIdle()
        compose.onNodeWithTag("upgradeSign", useUnmergedTree = true).performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        until { node.broadcasts().isNotEmpty() }
        val sent = node.broadcasts().single()
        assertTrue(sent, sent.contains("ecency_point_transfer") && sent.contains("""Tip for @carol/re-one"""))
    }

    /** #3633: RN transferFavoritesSheet: add a favourite by name, find it, and pick it as the recipient. */
    @Test
    fun theFavouritesSheetAddsAFavouriteAndPicksItAsTheRecipient() {
        val saved = mutableListOf("spike-bob")
        val added = mutableListOf<String>()
        val base = node.auth.rest
        node.auth.rest = { r ->
            when {
                r.url.contains("/private-api/favorites?format=wrapped") ->
                    HttpResult(200, saved.mapIndexed { i, a -> """{"_id":"f$i","account":"$a","timestamp":$i}""" }.joinToString(",", "[", "]"))
                r.url.endsWith("/private-api/favorites-add") -> HttpResult(200, "{}").also { added += r.body.orEmpty(); saved += "carol" }
                else -> base?.invoke(r)
            }
        }
        launch(Navigator(NavState().push(AppScreen.Transfer("transfer", "HIVE", "hive"))))
        until { exists("transferFavorites") }
        compose.onNodeWithTag("transferFavorites").performClick()
        until { exists("favorite:spike-bob") }
        assertFalse(compose.mayCorrect("favoritesSearch"))
        compose.onNodeWithTag("favoritesAddToggle").performClick()
        until { exists("favoritesAddName") }
        assertFalse(compose.mayCorrect("favoritesAddName"))
        compose.onNodeWithTag("favoritesAddName").performTextInput("@Carol")
        compose.onNodeWithTag("favoritesAddSave").performClick()
        until { exists("favorite:carol") }
        assertTrue(added.toString(), added.single().contains("\"account\":\"carol\""))
        assertFalse("the search shows the new one", exists("favorite:spike-bob"))
        compose.onNodeWithTag("favorite:carol").performClick()
        until { !exists("favoritesSheet") }
        assertTrue(compose.onAllNodes(hasTestTag("transferTo") and hasText("carol", substring = true)).fetchSemanticsNodes().isNotEmpty())
    }

    /** Tokens that could not be read are an error to try again from: nothing looks unpicked and nothing can be saved. */
    @Test
    fun manageAssetsOffersARetryWhenTheTokensCannotBeRead() {
        var known = false
        node.extra.let { base ->
            node.extra = { m, r -> if (m == "condenser_api.get_accounts" && !known) "[]" else base?.invoke(m, r) }
        }
        launch(Navigator(NavState().push(AppScreen.AssetsSelect)))
        until { exists("manageAssets") && !exists("loading") }
        assertTrue("an error with a retry", exists("retry"))
        assertFalse("nothing to save", exists("assetsConfirm"))
        known = true
        compose.onNodeWithTag("retry").performClick()
        until { exists("assetsConfirm") && !exists("loading") }
        assertFalse(exists("retry"))
        assertEquals(0, node.broadcasts().size)
    }

    @Test
    fun deletingAScheduleNamesThePersonFirst() {
        node.extra.let { base ->
            node.extra = { m, r ->
                if (m == "condenser_api.find_recurrent_transfers") {
                    """[{"id":4,"trigger_date":"2026-10-07T00:00:00","from":"tester","to":"spike-bob","amount":"1.500 HIVE","memo":"m","recurrence":168,"consecutive_failures":0,"remaining_executions":5}]"""
                } else {
                    base?.invoke(m, r)
                }
            }
        }
        launch(Navigator(NavState().push(AppScreen.Transfer("transfer", "HIVE", "hive", "spike-bob"))))
        until { exists("transferForm") && exists("schedule:DAILY") }
        compose.onNodeWithTag("schedule:DAILY").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        until { exists("deleteSchedule") }
        compose.onNodeWithTag("deleteSchedule").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        until { exists("deleteScheduleConfirm") }
        assertTrue(compose.onAllNodes(hasText("Stop the recurring transfer to spike-bob?\nAmount: 1.500 HIVE")).fetchSemanticsNodes().isNotEmpty())
        assertTrue(node.broadcasts().isEmpty())
    }

    @Test
    fun oneOfTwoSchedulesToAPersonIsEnded() {
        node.extra.let { base ->
            node.extra = { m, r ->
                if (m == "condenser_api.find_recurrent_transfers") {
                    listOf("""4,"amount":"1.500 HIVE","pair_id":0""", """5,"amount":"2.000 HIVE","pair_id":7""").joinToString(",", "[", "]") {
                        """{"id":$it,"trigger_date":"2026-10-07T00:00:00","from":"tester","to":"spike-bob","memo":"","recurrence":24,"consecutive_failures":0,"remaining_executions":5}"""
                    }
                } else {
                    base?.invoke(m, r)
                }
            }
        }
        launch(Navigator(NavState().push(AppScreen.AssetDetails("HIVE"))))
        val row = "summary:${com.ecency.core.app.WalletCopy.TOTAL_RECURRENT}"
        until { exists(row) }
        compose.onNodeWithTag(row).performScrollTo().performClick()
        until { exists("recurrentDelete:spike-bob") && exists("recurrentDelete:spike-bob:7") }
        compose.onNodeWithTag("recurrentDelete:spike-bob:7").performClick()
        until { exists("detailsConfirm") }
        assertTrue(compose.onAllNodes(hasText("Stop the recurring transfer to spike-bob?\nAmount: 2.000 HIVE")).fetchSemanticsNodes().isNotEmpty())
        assertTrue(node.broadcasts().isEmpty())
        compose.onNodeWithTag("detailsConfirm").performClick()
        until { node.broadcasts().isNotEmpty() }
        assertTrue(node.broadcasts().single().contains(""""to":"spike-bob","amount":"0.000 HIVE","memo":"","recurrence":24,"executions":2,"extensions":[{"type":1,"value":{"pair_id":7}}]"""))
    }

    @Test
    fun aPowerDownNamesItsAmountFirst() {
        node.extra.let { base ->
            node.extra = { m, r -> if (m == "condenser_api.get_withdraw_routes") "[]" else base?.invoke(m, r) }
        }
        launch(Navigator(NavState().push(AppScreen.Transfer("withdraw_vesting", "HP", "hive"))))
        until { exists("powerDownHp") }
        compose.onNodeWithTag("powerDownHp").performTextInput("10")
        until { compose.onAllNodes(hasTestTag("powerDownNext")).fetchSemanticsNodes().firstOrNull()?.config?.contains(SemanticsProperties.Disabled) == false }
        compose.onNodeWithTag("powerDownNext").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        until { exists("stakeConfirm") }
        assertEquals("Amount: 10.000 HP", text("continueSummary"))
        assertTrue(node.broadcasts().isEmpty())
    }

    @Test
    fun whatAFormCouldNotReadIsSaidWithRetry() {
        val answers = mutableMapOf<String, String>()
        node.extra.let { base ->
            node.extra = { m, r -> if (m == "condenser_api.get_withdraw_routes" || m == "condenser_api.find_recurrent_transfers") answers[m] else answers[m] ?: base?.invoke(m, r) }
        }
        val rest = node.auth.rest
        var scams = 500
        node.auth.rest = { r -> if (r.url.contains("watchmen")) HttpResult(scams, "spike-scam\n") else rest?.invoke(r) }
        val navigator = Navigator(NavState().push(AppScreen.Transfer("withdraw_vesting", "HP", "hive")))
        launch(navigator)
        until { exists("routesUnread") }
        answers["condenser_api.get_withdraw_routes"] = """[{"id":1,"from_account":"tester","to_account":"spike-bob","percent":2500,"auto_vest":false}]"""
        compose.onNodeWithTag("routesUnread:retry").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        until { exists("route:spike-bob") }
        assertFalse(exists("routesUnread"))
        answers["condenser_api.lookup_accounts"] = "{}"
        compose.runOnUiThread { navigator.push(AppScreen.Transfer("delegate_vesting_shares", "HP", "hive", "spike-bob")) }
        until { exists("recipientUnread") }
        compose.runOnUiThread { navigator.pop() }
        until { !exists("recipientUnread") }
        compose.runOnUiThread { navigator.push(AppScreen.Transfer("transfer", "HIVE", "hive", "spike-bob")) }
        until { exists("scamListUnread") && exists("recipientUnread") }
        answers.remove("condenser_api.lookup_accounts")
        compose.onNodeWithTag("recipientUnread:retry").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        until { !exists("recipientUnread") }
        scams = 200
        compose.onNodeWithTag("scamListUnread:retry").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        until { !exists("scamListUnread") }
        compose.onNodeWithTag("schedule:DAILY").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        until { exists("schedulesUnread") }
        answers["condenser_api.find_recurrent_transfers"] = "[]"
        compose.onNodeWithTag("schedulesUnread:retry").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        until { !exists("schedulesUnread") && !exists("schedulesLoading") }
    }

    @Test
    fun theDelegationReviewSummarisesBeforeAnythingIsSent() {
        node.extra.let { base ->
            node.extra = { m, r -> if (m == "condenser_api.get_vesting_delegations") "[]" else base?.invoke(m, r) }
        }
        launch(Navigator(NavState().push(AppScreen.Transfer("delegate_vesting_shares", "HP", "hive", "spike-bob"))))
        until { exists("delegateForm") }
        compose.onNodeWithTag("delegateHp").performTextInput("10")
        until { compose.onAllNodes(hasTestTag("delegateReview")).fetchSemanticsNodes().firstOrNull()?.config?.contains(androidx.compose.ui.semantics.SemanticsProperties.Disabled) == false }
        compose.onNodeWithTag("delegateReview").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        until { exists("stakeConfirm") }
        assertTrue(compose.onAllNodes(hasText("Delegate 10.000 HP (20000.000000 VESTS) To @spike-bob")).fetchSemanticsNodes().isNotEmpty())
        assertTrue(node.broadcasts().isEmpty())
    }

    /** RN balanceAnalyticsSheet from the HIVE details: the history chart and the summary per granularity. */
    @Test
    fun theChartButtonOpensBalanceHistoryAndTheSummary() {
        val base = node.auth.rest
        val gets = java.util.Collections.synchronizedList(mutableListOf<String>())
        node.auth.rest = { r ->
            when {
                "/balance-api/accounts/tester/balance-history" in r.url -> {
                    gets += r.url
                    HttpResult(200, """{"total_pages":1,"operations_result":[{"balance":"12345","timestamp":"2026-10-05T10:00:00"},{"balance":"2000","timestamp":"2026-09-01T10:00:00"}]}""")
                }
                "/balance-api/accounts/tester/aggregated-history" in r.url -> {
                    gets += r.url
                    HttpResult(200, """[{"date":"2026-10-05","balance":{"balance":"12345"},"min_balance":{"balance":"2000"},"max_balance":{"balance":"12345"}},{"date":"2026-01-01","balance":{"balance":"2000"},"min_balance":{"balance":"0"},"max_balance":{"balance":"0"}}]""")
                }
                else -> base?.invoke(r)
            }
        }
        launch(Navigator(NavState().push(AppScreen.AssetDetails("HIVE"))))
        until { exists("openAnalytics") }
        compose.onNodeWithTag("openAnalytics").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        until { exists("balanceChart") }
        assertTrue(exists("chartYAxis"))
        assertTrue(gets.any { it.endsWith("balance-history?coin-type=HIVE&page-size=200&direction=desc") })
        compose.onNodeWithTag("analyticsSummaryTab").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        until { exists("summaryCurrent") }
        assertEquals("12.345 HIVE", text("summaryCurrent"))
        assertEquals("+10.345 HIVE", text("summaryChange"))
        compose.onNodeWithTag("granularity:daily").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        until { gets.any { it.endsWith("granularity=daily") } }
    }

    private fun androidx.compose.ui.test.SemanticsNodeInteractionCollection.onFirst() = this[0]

    // A short window (a phone with the keyboard up, or larger text): a sheet's last control must stay reachable by a
    // real tap (performScrollTo, then performClick), however many entries the account has.

    @Test
    @Config(qualifiers = "w360dp-h400dp")
    fun withManyFavouritesTheSheetScrollsToTheLastOne() {
        val saved = (1..30).map { "friend-$it" }
        val base = node.auth.rest
        node.auth.rest = { r ->
            if (r.url.contains("/private-api/favorites?format=wrapped")) HttpResult(200, saved.mapIndexed { i, a -> """{"_id":"f$i","account":"$a","timestamp":$i}""" }.joinToString(",", "[", "]"))
            else base?.invoke(r)
        }
        launch(Navigator(NavState().push(AppScreen.Transfer("transfer", "HIVE", "hive"))), fontScale = 1.3f)
        until { exists("transferFavorites") }
        compose.onNodeWithTag("transferFavorites").performScrollTo().performClick()
        until { exists("favorite:friend-30") }
        compose.awaitScrolledTo("favorite:friend-30").performClick()
        until { !exists("favoritesSheet") }
        assertTrue(compose.onAllNodes(hasTestTag("transferTo") and hasText("friend-30", substring = true)).fetchSemanticsNodes().isNotEmpty())
    }

    @Test
    @Config(qualifiers = "w360dp-h400dp")
    fun onAShortWindowTheHistoryFilterScrollsToApply() {
        launch(Navigator(NavState().push(AppScreen.AssetDetails("HIVE"))), fontScale = 1.3f)
        until { exists("historyFilter") }
        compose.onNodeWithTag("historyFilter").performClick()
        until { exists("filterSheet") }
        compose.awaitScrolledTo("filterApply").performClick()
        until { !exists("filterSheet") }
    }

    @Test
    @Config(qualifiers = "w360dp-h400dp")
    fun withManyRecurrentTransfersTheSheetScrollsToTheLastOne() {
        node.extra.let { base ->
            node.extra = { m, r ->
                if (m == "condenser_api.find_recurrent_transfers") {
                    (1..15).joinToString(",", "[", "]") { """{"id":$it,"from":"tester","to":"payee-$it","amount":"1.000 HIVE","memo":"","recurrence":24,"remaining_executions":3,"trigger_date":"2026-10-07T10:00:00"}""" }
                } else {
                    base?.invoke(m, r)
                }
            }
        }
        launch(Navigator(NavState().push(AppScreen.AssetDetails("HIVE"))), fontScale = 1.3f)
        val row = "summary:${com.ecency.core.app.WalletCopy.TOTAL_RECURRENT}"
        until { exists(row) }
        compose.onNodeWithTag(row).performScrollTo().performClick()
        until { exists("recurrentSheet") }
        compose.awaitScrolledTo("recurrentDelete:payee-15").performClick()
        // the delete asks first (RN), naming the schedule it ends
        until { exists("detailsConfirm") }
        assertTrue(compose.onAllNodes(androidx.compose.ui.test.hasText("payee-15", substring = true)).fetchSemanticsNodes().isNotEmpty())
    }

    @Test
    @Config(qualifiers = "w360dp-h400dp")
    fun onAShortWindowTheReceiveSheetScrollsToTheAccountName() {
        launch(Navigator(NavState().selectTab(AppTab.WALLET)), fontScale = 1.3f)
        until { exists("walletReceive") }
        compose.onNodeWithTag("walletReceive").performClick()
        until { exists("receiveSheet") }
        compose.awaitScrolledTo("receiveCopy").performClick()
        compose.waitForIdle()
        // the bare name, as RN and iOS: what a sender types into the recipient field
        assertEquals(listOf("tester"), copied)
        assertEquals(com.ecency.core.app.WalletCopy.COPIED, env.ui.current.toast?.text)
    }

    @Test
    @Config(qualifiers = "w360dp-h400dp")
    fun onAShortWindowTheBalanceAnalyticsSheetScrollsToItsLastGranularity() {
        val base = node.auth.rest
        val gets = java.util.Collections.synchronizedList(mutableListOf<String>())
        node.auth.rest = { r ->
            when {
                "/balance-api/accounts/tester/balance-history" in r.url -> HttpResult(200, """{"total_pages":1,"operations_result":[{"balance":"12345","timestamp":"2026-10-05T10:00:00"}]}""")
                "/balance-api/accounts/tester/aggregated-history" in r.url -> {
                    gets += r.url
                    HttpResult(200, """[{"date":"2026-10-05","balance":{"balance":"12345"},"min_balance":{"balance":"2000"},"max_balance":{"balance":"12345"}}]""")
                }
                else -> base?.invoke(r)
            }
        }
        launch(Navigator(NavState().push(AppScreen.AssetDetails("HIVE"))), fontScale = 1.3f)
        until { exists("openAnalytics") }
        compose.onNodeWithTag("openAnalytics").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        until { exists("analyticsSummaryTab") }
        compose.awaitScrolledTo("analyticsSummaryTab").performClick()
        until { exists("summaryMax") }
        compose.awaitScrolledTo("summaryMax").assertIsDisplayed()
        compose.awaitScrolledTo("granularity:daily").performClick()
        until { gets.any { it.endsWith("granularity=daily") } }
    }

    // ---- governance card (#3724) ----

    private val inactive = ""","proxy":"","witness_votes":[],"governance_vote_expiration_ts":"1969-12-31T23:59:59""""

    @Test
    @Config(qualifiers = "w360dp-h400dp")
    fun onAShortWindowAnInactiveAccountSetsTheEcencyProxyFromItsWallet() {
        governance = inactive
        launch(Navigator(NavState().selectTab(AppTab.WALLET)), fontScale = 1.3f)
        compose.awaitScrolledTo("governanceSetProxy").performClick()
        until { exists("governanceSheet") }
        assertTrue(node.broadcasts().isEmpty())
        compose.awaitScrolledTo("governanceConfirm").performClick()
        until { node.broadcasts().isNotEmpty() }
        val sent = node.broadcasts().single()
        assertTrue(sent, sent.contains("\"account_witness_proxy\",{\"account\":\"tester\",\"proxy\":\"ecency\"}"))
        until { !exists("governanceSheet") && text("governanceTitle") == com.ecency.core.app.GovernanceCopy.TITLE_DONE }
        assertFalse(exists("governanceSetProxy"))
    }

    @Test
    fun voteYourselfOpensTheWitnessesPage() {
        governance = inactive
        launch(Navigator(NavState().selectTab(AppTab.WALLET)))
        compose.awaitScrolledTo("governanceVoteYourself").performClick()
        assertEquals(listOf(com.ecency.core.app.GovernanceCardModel.VOTE_URL), opened)
    }

    @Test
    @Config(qualifiers = "w360dp-h400dp")
    fun remindLaterHidesTheGovernanceCard() {
        governance = inactive
        launch(Navigator(NavState().selectTab(AppTab.WALLET)), fontScale = 1.3f)
        compose.awaitScrolledTo("governanceDismiss").performClick()
        until { exists("governanceDismissSheet") }
        compose.awaitScrolledTo("governanceLater").performClick()
        until { !exists("governanceCard") }
        assertTrue(node.broadcasts().isEmpty())
    }

    @Test
    fun aWalletWithGovernanceThatCountsShowsNoCard() {
        governance = ""","proxy":"","witness_votes":["good-karma"],"governance_vote_expiration_ts":"2027-07-14T15:38:51""""
        launch(Navigator(NavState().selectTab(AppTab.WALLET)))
        until { exists("asset:POINTS") }
        // the card's own read has been applied (its episode is set only by a read) before the card is looked for
        until { env.governanceCard.current.episode != null }
        compose.waitForIdle()
        assertFalse(exists("governanceCard"))
    }
}
