package com.ecency.app

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import com.ecency.app.ui.AppHost
import com.ecency.app.ui.EcencyApp
import com.ecency.app.ui.EcencyTheme
import com.ecency.app.ui.Navigator
import com.ecency.core.api.rpc.HttpResult
import com.ecency.core.app.AppScreen
import com.ecency.core.app.DemoStore
import com.ecency.core.app.NavState
import com.ecency.core.app.ProCopy
import com.ecency.core.app.PurchaseService
import com.ecency.core.secure.AuthType
import com.ecency.core.secure.KeyVault
import com.ecency.core.secure.VaultAccount
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Ecency Pro on the Perks screen (issue #3555) against the offline demo store and a fake Ecency: nothing is bought. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ProFlowsTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val node = TestNode()
    private val store = DemoStore(PurchaseService.PLAY)
    private val env by lazy { node.env().also { it.store = store } }

    /** Ecency's Pro members, as the roster and each account's own status say; an accepted Pro order adds its account. */
    private val roster = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    @Volatile private var orderStatus = 201

    /** The hosting API's answer about tester's blog (null: none, 404) and Ecency's answer to a claim. */
    @Volatile private var tenant: HttpResult? = null

    @Volatile private var claimAnswer = HttpResult(200, """{"created":true,"tenant":{"blogUrl":"https://tester.blogs.ecency.com"}}""")

    /** Pages handed to the browser. */
    private val opened = java.util.Collections.synchronizedList(mutableListOf<String>())

    private val host = object : AppHost {
        override fun openExternal(url: String) {
            opened += url
        }
        override fun toast(text: String) {}
        override fun copy(text: String) {}
        override fun share(text: String) {}
        override fun openStoreForUpdate() {}
    }

    private fun signIn() {
        val vault = KeyVault(node.store)
        vault.save(VaultAccount("tester", AuthType.POSTING_KEY, postingKey = node.key.toWif(), accessToken = "access-tester"))
        vault.setCurrentUsername("tester")
        node.auth.rest = { r ->
            when {
                r.url.endsWith("/private-api/purchase-order") -> HttpResult(orderStatus, "{}").also {
                    if (orderStatus == 201) roster += Json.parseToJsonElement(r.body!!).jsonObject.getValue("user").jsonPrimitive.content
                }
                r.url.endsWith("/private-api/pro-members") -> HttpResult(200, """{"members":[${roster.joinToString(",") { "\"$it\"" }}]}""")
                r.url.endsWith("/private-api/quests") -> HttpResult(200, """{"daily":[],"weekly":[],"monthly":[]}""")
                // the Points API carries the membership's end (Ecency's `pro: {active, expires}`)
                r.url.endsWith("/private-api/points") -> HttpResult(
                    200,
                    """{"points":"10.000","unclaimed_points":"0.000","pro":""" +
                        (if ("tester" in roster) """{"active":true,"expires":"$PRO_ENDS"}""" else """{"active":false,"expires":null}""") + "}",
                )
                // #3636: the free blog's lookup and claim
                r.url.endsWith("/v1/tenants/tester") -> tenant ?: HttpResult(404, """{"error":"Tenant not found"}""")
                r.url.endsWith("/api/hosting/claim-blog") -> claimAnswer
                else -> null
            }
        }
    }

    private fun launch() = compose.setContent { EcencyTheme(dark = false) { EcencyApp(env, host, Navigator(NavState().push(AppScreen.Perks))) } }

    private fun exists(tag: String) = compose.onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun waitFor(tag: String) = compose.await("a node tagged $tag") { exists(tag) }

    private fun text(tag: String): String =
        compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty()

    private fun click(tag: String) {
        val n = compose.onNodeWithTag(tag, useUnmergedTree = true)
        runCatching { n.performScrollTo() }
        // the sheet's nodes: a semantics click (a touch may land while the sheet still slides in)
        n.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
    }

    private fun hasText(t: String) = compose.onAllNodes(androidx.compose.ui.test.hasText(t), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun orders() = node.auth.requests.filter { it.url.endsWith("/private-api/purchase-order") }

    @Test
    fun aNonMemberBuysProAndSeesItActivate() {
        signIn()
        launch()
        waitFor("proCardText")
        compose.await("the store price") { text("proCardText").contains("$19.99") }
        click("proCard")
        waitFor("proSheet")
        assertTrue(exists("proBenefit:0") && exists("proBenefit:3"))
        waitFor("proBuy")
        click("proBuy")
        compose.await("the order") { orders().isNotEmpty() }
        val o = Json.parseToJsonElement(orders().single().body!!).jsonObject
        assertEquals("1999pro", o.getValue("product").jsonPrimitive.content)
        assertEquals("tester", o.getValue("user").jsonPrimitive.content)
        // activating, then the success once the account's own status says it is a member
        compose.await("the success") { exists("proSuccess") }
        assertTrue(hasText(ProCopy.SUCCESS_TITLE) && hasText(ProCopy.SUCCESS_BODY))
        assertFalse("no second buy button after the purchase", exists("proBuy"))
        click("proClose")
        compose.await("the member card") { exists("proCardMember") }
        assertEquals(ProCopy.MEMBER, text("proCardMember"))
    }

    @Test
    fun aMemberSeesTheMemberStateAndCanExtend() {
        signIn()
        roster += "tester"
        launch()
        waitFor("proCardMember")
        click("proCard")
        waitFor("proMember")
        waitFor("proBuy")
        compose.await("the extend label") { hasText("Extend by 12 months for $19.99") }
        assertTrue(hasText(ProCopy.EXTEND_NOTE))
    }

    /** #3636: a member sees when the membership ends, on the card and in the sheet; a non-member sees no date. */
    @Test
    fun aMemberSeesWhenTheMembershipEnds() {
        signIn()
        roster += "tester"
        launch()
        waitFor("proCardExpiry")
        val ends = ProCopy.until(com.ecency.core.l10n.LocaleFormat.date(kotlin.time.Instant.parse(PRO_ENDS).toEpochMilliseconds()))
        assertEquals(ends, text("proCardExpiry"))
        click("proCard")
        waitFor("proExpiry")
        assertEquals(ends, text("proExpiry"))
    }

    @Test
    fun aNonMemberSeesNoEndDate() {
        signIn()
        launch()
        waitFor("proCardText")
        compose.waitForIdle()
        assertFalse(exists("proCardExpiry"))
    }

    private companion object {
        const val PRO_ENDS = "2027-07-27T12:00:00+00:00"
    }

    // ---- the free blog (#3636)

    private fun claims() = node.auth.requests.filter { it.url.endsWith("/api/hosting/claim-blog") }

    @Test
    fun aMemberClaimsTheFreeBlogAndOpensIt() {
        signIn()
        roster += "tester"
        launch()
        waitFor("proCardMember")
        click("proCard")
        waitFor("proBlogClaim")
        click("proBlogClaim")
        waitFor("proBlogForm")
        compose.await("the claim button") { compose.onAllNodes(hasTestTag("proBlogConfirm") and androidx.compose.ui.test.isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("proBlogTitle").performTextReplacement("Tester writes")
        click("proBlogConfirm")
        compose.await("the claim") { claims().isNotEmpty() }
        val body = Json.parseToJsonElement(claims().single().body!!).jsonObject
        assertEquals("access-tester", body.getValue("code").jsonPrimitive.content)
        assertEquals("Tester writes", body.getValue("title").jsonPrimitive.content)
        waitFor("proBlogAddress")
        assertEquals("tester.blogs.ecency.com", text("proBlogAddress"))
        assertEquals(ProCopy.BLOG_CLAIMED, text("proBlogHeading"))
        assertFalse(exists("proBlogClaim"))
        click("proBlogOpen")
        compose.await("the browser") { opened.isNotEmpty() }
        assertEquals(listOf("https://tester.blogs.ecency.com"), opened.toList())
    }

    @Test
    fun anExistingBlogShowsItsAddressInsteadOfTheClaim() {
        signIn()
        roster += "tester"
        tenant = HttpResult(200, """{"username":"tester","subscriptionStatus":"active","blogUrl":"https://tester.blogs.ecency.com"}""")
        launch()
        waitFor("proCardMember")
        click("proCard")
        waitFor("proBlogAddress")
        assertEquals(ProCopy.BLOG_EXISTING, text("proBlogHeading"))
        assertFalse(exists("proBlogClaim"))
        assertTrue(claims().isEmpty())
    }

    @Test
    fun aRefusedClaimShowsWhy() {
        signIn()
        roster += "tester"
        claimAnswer = HttpResult(403, """{"error":"Ecency Pro membership required"}""")
        launch()
        waitFor("proCardMember")
        click("proCard")
        waitFor("proBlogClaim")
        click("proBlogClaim")
        compose.await("the claim button") { compose.onAllNodes(hasTestTag("proBlogConfirm") and androidx.compose.ui.test.isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        click("proBlogConfirm")
        waitFor("proBlogError")
        assertEquals(ProCopy.BLOG_NOT_PRO, text("proBlogError"))
        assertTrue(exists("proBlogForm"))
    }

    @Test
    fun aNonMemberHasNoBlogClaim() {
        signIn()
        launch()
        waitFor("proCardText")
        click("proCard")
        waitFor("proSheet")
        compose.waitForIdle()
        assertFalse(exists("proBlogClaim") || exists("proBlog"))
    }

    @Test
    fun aCancelledPurchaseOrdersNothing() {
        signIn()
        store.mode = DemoStore.Mode.CANCEL
        launch()
        waitFor("proCard")
        click("proCard")
        waitFor("proBuy")
        click("proBuy")
        compose.waitForIdle()
        compose.await("the buy button back") { exists("proBuy") && !exists("proBuying") }
        assertTrue(orders().isEmpty())
        assertFalse(exists("proAlertOk"))
        assertFalse(exists("proActivating"))
    }

    @Test
    fun aRefusedOrderAlerts() {
        signIn()
        orderStatus = 400
        launch()
        waitFor("proCard")
        click("proCard")
        waitFor("proBuy")
        click("proBuy")
        compose.await("the alert") { exists("proAlertOk") }
        assertFalse(exists("proSuccess"))
    }

    // ---- the badge beside a member's name (RN ProBadge) ----

    /** Ecency answers the roster only (no sign in): alice wrote the post, carol the comment, x voted. */
    private fun launchAt(state: NavState) {
        roster += listOf("alice", "carol", "x")
        node.auth.rest = { r -> if (r.url.endsWith("/private-api/pro-members")) HttpResult(200, """{"members":[${roster.joinToString(",") { "\"$it\"" }}]}""") else null }
        compose.setContent { EcencyTheme(dark = false) { EcencyApp(env, host, Navigator(state)) } }
    }

    private fun badgeIn(tag: String) =
        compose.onAllNodes(hasTestTag("proBadge") and androidx.compose.ui.test.hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun aMembersFeedCardShowsTheBadgeAndSaysItInItsOneStop() {
        launchAt(NavState())
        waitFor("card:alice/trending-one")
        compose.await("the badge on alice's card") { badgeIn("card:alice/trending-one") }
        assertFalse("bob is no member", badgeIn("card:bob/trending-two"))
        val card = compose.onNodeWithTag("card:alice/trending-one").fetchSemanticsNode()
        val labels = card.config[SemanticsProperties.ContentDescription]
        assertEquals("still one description", 1, labels.size)
        assertTrue(labels.single(), labels.single().contains("alice, ${com.ecency.core.app.ProfileUiCopy.ECENCY_PRO_MEMBER}"))
    }

    @Test
    fun thePostHeaderAndAMembersCommentShowTheBadge() {
        launchAt(NavState().push(AppScreen.Post("alice", "trending-one")))
        waitFor("postHeader")
        compose.await("the badge in the post header") { badgeIn("postHeader") }
        compose.scrollListTo("postList", hasTestTag("comment:carol/re-one"))
        compose.await("the badge on carol's comment") { badgeIn("comment:carol/re-one") }
        val header = compose.onNodeWithTag("commentHeader").fetchSemanticsNode().config[SemanticsProperties.ContentDescription].joinToString()
        assertTrue(header, header.contains("carol, ${com.ecency.core.app.ProfileUiCopy.ECENCY_PRO_MEMBER}"))
    }

    @Test
    fun aMemberVoterShowsTheBadge() {
        launchAt(NavState().push(AppScreen.Voters("alice", "trending-one")))
        waitFor("voter:y")
        compose.await("the badge on voter x") { badgeIn("voter:x") }
        assertFalse("y is no member", badgeIn("voter:y"))
    }

    @Test
    fun aMemberRebloggerShowsTheBadge() {
        launchAt(NavState().push(AppScreen.Reblogs("alice", "trending-one")))
        waitFor("reblogger:carol")
        compose.await("the badge on reblogger carol") { badgeIn("reblogger:carol") && badgeIn("reblogger:alice") }
    }
}
