package com.ecency.core.app

import com.ecency.core.api.rpc.HttpResult
import com.ecency.core.auth.AuthHttpRequest
import com.ecency.core.secure.AuthType
import com.ecency.core.secure.KeyVault
import com.ecency.core.secure.VaultAccount
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import com.ecency.core.api.FakeTransport
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Ecency Pro by in-app purchase (issue #3555): the Perks card and sheet over the purchase service, against fakes. */
class ProTest {
    private val alice = "spike-alice"
    private val bob = "spike-bob"

    private class Rig(val app: TestApp, val store: FakeStore) {
        val env get() = app.env
        val orders: List<AuthHttpRequest> get() = app.authBackend.sent.filter { it.url.endsWith("/private-api/purchase-order") }
        /** How often Ecency was asked for [user]'s own membership. */
        fun statusReads(user: String): Int = app.authBackend.sent.count { it.url.endsWith("/private-api/points") && "\"$user\"" in it.body.orEmpty() }
    }

    /**
     * The members, as each account's own status says at once; an accepted Pro order adds its account when
     * [deliverOnOrder]. The public list answers the same, or an old copy of it ([oldList], its cache).
     */
    private val roster = mutableSetOf<String>()
    private var oldList: Set<String>? = null
    private var deliverOnOrder = true
    private var orderAnswer = HttpResult(201, "{}")

    /** The Points API gives no answer. */
    private var statusDown = false

    /** Each account's `pro` object in the Points API's answer, where it is not simply on the [roster] or not. */
    private val proStatus = mutableMapOf<String, String>()

    /** Each account's posting_json_metadata profile (`name`, `about`), for the blog form's prefill. */
    private val profiles = mutableMapOf<String, Pair<String, String>>()

    /** The hosting API's answer about each account's blog; none: 404. */
    private val tenants = mutableMapOf<String, HttpResult>()

    /** Ecency's answer to a blog claim. */
    private var claimAnswer = HttpResult(200, """{"created":true,"tenant":{"username":"spike-alice","blogUrl":"https://spike-alice.blogs.ecency.com"}}""")

    private fun TestScope.accounts(): TestApp = TestApp(this) { req ->
        if (req.method == "condenser_api.get_accounts") {
            val found = listOf(alice, bob).filter { "\"$it\"" in req.body }
            FakeTransport.result(
                req,
                found.joinToString(",", "[", "]") { user ->
                    val json = AppTestKeys.accountJson(user)
                    profiles[user]?.let { (name, about) ->
                        val meta = buildJsonObject { put("profile", buildJsonObject { put("name", name); put("about", about) }) }.toString()
                        json.replace("\"posting_json_metadata\":\"\"", "\"posting_json_metadata\":${JsonPrimitive(meta)}")
                    } ?: json
                },
            )
        } else {
            TestApp.chain(req) ?: if (req.method == "condenser_api.broadcast_transaction") FakeTransport.result(req, "null") else HttpResult(500, "")
        }
    }

    private fun TestScope.rig(signedIn: String? = alice, prefs: Prefs = InMemoryPrefs(), held: List<StorePurchase> = emptyList(), purchasesFirst: Boolean = false, now: Long = TestApp.NOW): Rig {
        val app = accounts()
        app.now = now
        val vault = KeyVault(app.store)
        listOf(bob, alice).forEach { vault.save(VaultAccount(it, AuthType.POSTING_KEY, postingKey = AppTestKeys.wif(it, com.ecency.core.hive.KeyRole.POSTING), accessToken = "access-$it")) }
        vault.setCurrentUsername(signedIn)
        app.authBackend.rest = { r ->
            when {
                r.url.endsWith("/private-api/purchase-order") -> orderAnswer.also {
                    val o = Json.parseToJsonElement(r.body!!).jsonObject
                    if (it.status in 200..299 && deliverOnOrder && o["product"]?.jsonPrimitive?.content == PurchaseSkus.PRO) roster += o["user"]!!.jsonPrimitive.content
                }
                r.url.endsWith("/private-api/pro-members") -> (oldList ?: roster).let { list -> HttpResult(200, """{"members":[${list.joinToString(",") { "\"$it\"" }}],"count":${list.size}}""") }
                // the Points API's answer carries the membership (Ecency's `pro: {active, expires}`)
                statusDown && r.url.endsWith("/private-api/points") -> HttpResult(503, "")
                r.url.endsWith("/private-api/points") -> {
                    val user = Json.parseToJsonElement(r.body!!).jsonObject["username"]!!.jsonPrimitive.content
                    val pro = proStatus[user] ?: """{"active":${user in roster},"expires":null}"""
                    HttpResult(200, """{"username":"$user","points":"10.000","unclaimed_points":"0.000","pro":$pro}""")
                }
                // the free blog (#3636): the hosting API's lookup and Ecency's claim
                "/v1/tenants/" in r.url -> tenants[r.url.substringAfterLast("/")] ?: HttpResult(404, """{"error":"Tenant not found"}""")
                r.url.endsWith("/api/hosting/claim-blog") -> claimAnswer
                else -> null
            }
        }
        val store = FakeStore(PurchaseService.PLAY)
        store.held += held
        app.env.prefs = prefs
        app.env.store = store
        app.env.crashReporter = RecordingReporter()
        // iOS starts the purchases before the session ([purchasesFirst]): its recovery runs first and must wait
        if (purchasesFirst) {
            app.env.purchases.start()
            testScheduler.advanceUntilIdle()
        }
        app.env.session.start()
        app.env.appLock.start()
        testScheduler.advanceUntilIdle()
        if (!purchasesFirst) app.env.purchases.start()
        testScheduler.advanceUntilIdle()
        return Rig(app, store)
    }

    private fun TestScope.pro(r: Rig): ProModel = r.env.proModel().also {
        it.start()
        testScheduler.advanceUntilIdle()
    }

    @Test
    fun aNonMemberSeesTheBenefitsAndTheStoresPrice() = runTest {
        val r = rig()
        val m = pro(r)
        val s = m.current
        assertEquals(alice, s.account)
        assertFalse(s.member)
        assertEquals("$19.99", s.price)
        assertEquals("Go Pro for $19.99 a year. Verified badge, a free blog, and support Ecency.", s.cardText)
        assertEquals("Get Pro for $19.99 a year", s.buyLabel)
        assertTrue(s.canBuy)
        assertEquals(
            listOf(
                "A verified Pro badge next to your name.", "A free blog at yourname.blogs.ecency.com.",
                "Directly support Ecency development.", "Early access to new features.",
            ),
            ProCopy.BENEFITS, "web pro.benefit-* wording",
        )
        m.close()
    }

    @Test
    fun aMemberSeesTheMemberStateAndCanExtend() = runTest {
        roster += alice
        val r = rig()
        val m = pro(r)
        assertTrue(m.current.member)
        assertEquals("You are a Pro member.", m.current.cardText)
        assertEquals("Extend by 12 months for $19.99", m.current.buyLabel)
        m.close()
    }

    /** #3636: the membership's end, from the Points API's `pro.expires` (the field Ecency's server returns). */
    @Test
    fun aMemberSeesWhenTheMembershipEnds() = runTest {
        roster += alice
        proStatus[alice] = """{"active":true,"expires":"2027-07-27T17:05:51.195514+02:00"}"""
        val r = rig()
        val m = pro(r)
        val end = kotlin.time.Instant.parse("2027-07-27T15:05:51.195514Z").toEpochMilliseconds()
        assertEquals(end, m.current.expiresMillis)
        assertEquals(ProCopy.until(com.ecency.core.l10n.LocaleFormat.date(end)), m.current.expiryText)
        assertTrue(m.current.expiryText!!.startsWith("Your membership runs until "), m.current.expiryText)
        m.close()
    }

    /** Review of #3636: the read from before an extension, answering last, never replaces the newer end date. */
    @Test
    fun anOlderEndDateAnsweringLastIsDropped() = runTest {
        roster += alice
        proStatus[alice] = """{"active":true,"expires":"2027-07-27T00:00:00+00:00"}"""
        val r = rig()
        // the end date reads from before the extension are held back
        val first = kotlinx.coroutines.CompletableDeferred<Unit>()
        var extended = false
        var held = false
        r.app.authBackend.gate = { req -> if (req.url.endsWith("/private-api/points") && !extended) { held = true; first.await() } }
        val m = pro(r)
        assertTrue(held)
        // an extension is bought meanwhile: the end date is read again and answers at once
        extended = true
        proStatus[alice] = """{"active":true,"expires":"2028-07-27T00:00:00+00:00"}"""
        m.open()
        m.buy()
        testScheduler.runCurrent()
        assertTrue(m.current.purchased)
        val later = kotlin.time.Instant.parse("2028-07-27T00:00:00Z").toEpochMilliseconds()
        assertEquals(later, m.current.expiresMillis)
        // the held read now answers with the old date
        proStatus[alice] = """{"active":true,"expires":"2027-07-27T00:00:00+00:00"}"""
        first.complete(Unit)
        testScheduler.runCurrent()
        assertEquals(later, m.current.expiresMillis)
        m.close()
    }

    /** Review of #3636: a read that fails is tried again, a few times, instead of hiding the date until the next change. */
    @Test
    fun aFailedEndDateReadIsTriedAgain() = runTest {
        roster += alice
        proStatus[alice] = """{"active":true,"expires":"2027-07-27T00:00:00+00:00"}"""
        val r = rig()
        var fails = 1
        val served = r.app.authBackend.rest!!
        r.app.authBackend.rest = { req -> if (req.url.endsWith("/private-api/points") && fails-- > 0) HttpResult(500, "") else served(req) }
        val m = pro(r)
        assertEquals(kotlin.time.Instant.parse("2027-07-27T00:00:00Z").toEpochMilliseconds(), m.current.expiresMillis)
        m.close()
    }

    @Test
    fun aNonMemberHasNoEndDate() = runTest {
        proStatus[alice] = """{"active":false,"expires":null}"""
        val r = rig()
        val m = pro(r)
        assertNull(m.current.expiresMillis)
        assertNull(m.current.expiryText)
        m.close()
    }

    @Test
    fun theEndDateIsTheSignedInAccounts() = runTest {
        roster += alice
        roster += bob
        proStatus[alice] = """{"active":true,"expires":"2027-07-27T00:00:00+00:00"}"""
        proStatus[bob] = """{"active":true,"expires":"2028-01-02T00:00:00+00:00"}"""
        val r = rig()
        val m = pro(r)
        assertEquals(kotlin.time.Instant.parse("2027-07-27T00:00:00Z").toEpochMilliseconds(), m.current.expiresMillis)
        r.env.session.switchTo(bob)
        testScheduler.advanceUntilIdle()
        assertEquals(bob, m.current.account)
        assertEquals(kotlin.time.Instant.parse("2028-01-02T00:00:00Z").toEpochMilliseconds(), m.current.expiresMillis)
        m.close()
    }

    @Test
    fun anUnreadableEndDateShowsNone() = runTest {
        roster += alice
        proStatus[alice] = """{"active":true,"expires":"soon"}"""
        val r = rig()
        val m = pro(r)
        assertTrue(m.current.member)
        assertNull(m.current.expiryText)
        m.close()
    }

    /** #3703: a price the store could not read says so, with a retry that reads it again. */
    @Test
    fun aFailedPriceReadSaysSoAndRetryReadsIt() = runTest {
        val r = rig()
        r.store.productsError = StoreError(StoreError.NETWORK_ERROR, "offline")
        val m = pro(r)
        m.open()
        testScheduler.advanceUntilIdle()
        assertTrue(m.current.priceFailed, "the read failed: not the store's answer that it does not sell Pro")
        assertFalse(m.current.unavailable)
        assertFalse(m.current.showBuy)
        // another account while the sheet is open: the price is the store's, so its failure and retry stay
        r.env.session.switchTo(bob)
        testScheduler.advanceUntilIdle()
        assertTrue(m.current.priceFailed)
        r.store.productsError = null
        m.loadPrice()
        testScheduler.advanceUntilIdle()
        assertFalse(m.current.priceFailed)
        assertEquals("$19.99", m.current.price)
        assertTrue(m.current.showBuy)
        m.close()
        // a store that cannot sell here (no or old Play, an unsigned build) is "unavailable", never a retry
        val r2 = rig()
        r2.store.productsError = StoreError(StoreError.BILLING_UNAVAILABLE, "billing unavailable")
        val m2 = pro(r2)
        m2.open()
        testScheduler.advanceUntilIdle()
        assertFalse(m2.current.priceFailed)
        assertTrue(m2.current.unavailable)
        m2.close()
    }

    @Test
    fun theStoreWithoutTheProductShowsNoBuyButton() = runTest {
        val r = rig()
        r.store.catalog = r.store.catalog.filter { it.productId != PurchaseSkus.PRO }
        val m = pro(r)
        assertNull(m.current.price)
        assertTrue(m.current.unavailable)
        assertFalse(m.current.priceFailed)
        assertFalse(m.current.showBuy)
        assertEquals(ProCopy.CARD_PLAIN, m.current.cardText)
        m.buy()
        testScheduler.advanceUntilIdle()
        assertTrue(r.store.sheets.isEmpty())
        m.close()
    }

    @Test
    fun aPurchaseIsOrderedForTheSignedInAccountThenActivatesOnceItsOwnStatusSaysSo() = runTest {
        deliverOnOrder = false
        oldList = emptySet()
        val r = rig()
        val m = pro(r)
        m.open()
        m.buy()
        // not advanceUntilIdle: it would run every later look at once
        testScheduler.runCurrent()
        assertEquals(listOf(PurchaseSkus.PRO), r.store.sheets)
        val order = Json.parseToJsonElement(r.orders.single().body!!).jsonObject
        assertEquals("play_store", order["platform"]!!.jsonPrimitive.content)
        assertEquals("1999pro", order["product"]!!.jsonPrimitive.content)
        assertEquals(alice, order["user"]!!.jsonPrimitive.content, "the logged-in account, no gifting")
        assertEquals(1, r.store.finished.size, "consumed after Ecency accepted the order")
        // Ecency delivers the order some seconds later: activating, and nothing offers Pro meanwhile
        assertTrue(m.current.activating)
        assertFalse(m.current.showBuy)
        assertEquals(ProCopy.ACTIVATING, m.current.cardText)
        // delivered: the account's own status says so at once, the public list only when its cache ran out
        roster += alice
        proStatus[alice] = """{"active":true,"expires":"2027-07-27T00:00:00+00:00"}"""
        testScheduler.advanceTimeBy(5_001)
        assertTrue(m.current.member, "the public list is behind")
        assertTrue(m.current.succeeded)
        assertEquals(ProCopy.SUCCESS_TITLE, m.current.successTitle)
        assertTrue(r.env.proMembers.isPro(alice), "the badges too")
        assertEquals(kotlin.time.Instant.parse("2027-07-27T00:00:00Z").toEpochMilliseconds(), m.current.expiresMillis)
        // no more reads once it is a member
        val after = r.statusReads(alice)
        testScheduler.advanceUntilIdle()
        assertEquals(after, r.statusReads(alice))
        // the badge on the buyer's own profile, which looks at the public list
        val profile = r.env.profileModel(alice, "").also { it.start() }
        testScheduler.advanceUntilIdle()
        assertTrue(profile.current.isPro)
        profile.close()
        m.close()
    }

    @Test
    fun aMembershipThatNeverShowsIsAskedForABoundedNumberOfTimes() = runTest {
        deliverOnOrder = false
        val r = rig()
        val m = pro(r)
        val before = r.statusReads(alice)
        val start = testScheduler.currentTime
        m.buy()
        testScheduler.advanceUntilIdle()
        assertTrue(r.statusReads(alice) - before in 5..12, "asked ${r.statusReads(alice) - before} times")
        assertTrue(testScheduler.currentTime - start in 120_000L..600_000L, "given up after ${testScheduler.currentTime - start} ms")
        assertTrue(m.current.activating, "still activating: the order was accepted")
        m.close()
    }

    /** The order took longer than every look: the next opening of the sheet, or the return to the app, looks again. */
    @Test
    fun aMembershipThatComesLateShowsWhenTheSheetOpensAgainOrTheAppComesBack() = runTest {
        for (again in listOf("sheet", "app")) {
            roster.clear()
            deliverOnOrder = false
            oldList = emptySet()
            val r = rig()
            val m = pro(r)
            m.open()
            m.buy()
            testScheduler.advanceUntilIdle()
            assertTrue(m.current.activating, again)
            roster += alice
            testScheduler.advanceUntilIdle()
            assertTrue(m.current.activating, "$again: nothing asks by itself any more")
            if (again == "sheet") {
                m.dismiss()
                m.open()
            } else {
                r.env.purchases.onForeground()
            }
            testScheduler.runCurrent()
            assertTrue(m.current.succeeded, "$again: still activating")
            m.close()
        }
    }

    /** One round of looks per account, however often the sheet opens or the app comes back meanwhile. */
    @Test
    fun lookingAgainWhileARoundIsUnderWayAsksNothingMore() = runTest {
        deliverOnOrder = false
        val r = rig()
        val m = pro(r)
        m.buy()
        testScheduler.runCurrent()
        val before = r.statusReads(alice)
        repeat(3) {
            m.dismiss()
            m.open()
            r.env.purchases.onForeground()
            testScheduler.runCurrent()
        }
        assertEquals(before, r.statusReads(alice))
        m.close()
    }

    @Test
    fun aFailedLookIsNoAnswerAndTheNextOneCounts() = runTest {
        deliverOnOrder = false
        val r = rig()
        val m = pro(r)
        m.buy()
        testScheduler.runCurrent()
        roster += alice
        var fails = 1
        val served = r.app.authBackend.rest!!
        r.app.authBackend.rest = { req -> if (req.url.endsWith("/private-api/points") && fails-- > 0) HttpResult(500, "") else served(req) }
        testScheduler.advanceUntilIdle()
        assertTrue(m.current.succeeded)
        m.close()
    }

    /** The payment is remembered over a restart: the app never offers Pro as if nothing had been paid. */
    @Test
    fun aPaidMembershipIsStillActivatingAfterARestart() = runTest {
        deliverOnOrder = false
        oldList = emptySet()
        val prefs = InMemoryPrefs()
        val first = rig(prefs = prefs)
        val m = pro(first)
        m.buy()
        testScheduler.runCurrent()
        assertTrue(m.current.activating)
        m.close()
        // the app is closed and started again before the order was delivered
        val again = rig(prefs = prefs)
        val m2 = pro(again)
        assertTrue(m2.current.activating, "nothing says that the payment arrived")
        assertFalse(m2.current.showBuy)
        assertEquals(ProCopy.ACTIVATING, m2.current.cardText)
        assertTrue(again.orders.isEmpty(), "nothing is ordered a second time")
        roster += alice
        again.env.purchases.onForeground()
        testScheduler.runCurrent()
        assertTrue(m2.current.succeeded)
        assertEquals(ProCopy.SUCCESS_TITLE, m2.current.successTitle)
        // seen: a third start shows the member, and no purchase
        m2.open()
        m2.dismiss()
        testScheduler.runCurrent()
        m2.close()
        val m3 = pro(rig(prefs = prefs))
        assertTrue(m3.current.member, "a member is offered Pro again while the public list is behind")
        assertFalse(m3.current.purchased)
        assertEquals(ProCopy.MEMBER, m3.current.cardText)
        m3.close()
    }

    /** The app ends right after it noted that Ecency took the order: nothing else of that moment was written. */
    @Test
    fun aPaymentWhoseAppEndedWithTheOrdersAnswerIsActivatingAfterTheRestart() = runTest {
        deliverOnOrder = false
        val saved = InMemoryPrefs()
        val prefs = object : Prefs by saved {
            var ended = false
            override fun putString(key: String, value: String?) {
                if (!ended) saved.putString(key, value)
                if (key == PurchaseService.Marks.ACCEPTED) ended = true
            }
        }
        val first = rig(prefs = prefs)
        first.store.finishError = StoreError(StoreError.SERVICE_ERROR, "the app is gone")
        val m = pro(first)
        m.buy()
        testScheduler.runCurrent()
        assertTrue(prefs.ended)
        m.close()
        val again = rig(prefs = saved, held = first.store.held.toList())
        val m2 = pro(again)
        assertTrue(again.orders.isEmpty(), "Ecency has the order")
        assertEquals(1, again.store.finished.size)
        assertTrue(m2.current.activating, "nothing says that the payment arrived")
        assertFalse(m2.current.showBuy)
        m2.close()
    }

    /** A member who paid for 12 more months is not asked to again after a restart, until that was seen. */
    @Test
    fun aPaidExtensionIsRememberedOverARestart() = runTest {
        roster += alice
        val prefs = InMemoryPrefs()
        val m = pro(rig(prefs = prefs))
        m.buy()
        testScheduler.runCurrent()
        assertEquals(ProCopy.EXTENDING, m.current.successBody)
        m.close()
        val again = pro(rig(prefs = prefs))
        assertTrue(again.current.succeeded)
        assertEquals(ProCopy.EXTENDING, again.current.successBody)
        assertFalse(again.current.showBuy)
        again.dismiss()
        assertTrue(again.current.showBuy)
        again.close()
        val seen = pro(rig(prefs = prefs))
        assertFalse(seen.current.purchased)
        seen.close()
    }

    /** Paid on the web or on another phone: the account's own status counts, however old the public list is. */
    @Test
    fun aMemberThePublicListDoesNotShowYetIsAMember() = runTest {
        roster += alice
        oldList = emptySet()
        proStatus[alice] = """{"active":true,"expires":"2027-07-27T00:00:00+00:00"}"""
        val r = rig()
        val m = pro(r)
        assertTrue(m.current.member)
        assertEquals("Extend by 12 months for $19.99", m.current.buyLabel)
        assertEquals(kotlin.time.Instant.parse("2027-07-27T00:00:00Z").toEpochMilliseconds(), m.current.expiresMillis)
        m.close()
    }

    /** The public list is a copy that may be old: somebody it lacks is offered Pro as new only by their own status, or when that cannot be read. */
    @Test
    fun aMemberThePublicListLacksIsNotOfferedProBeforeTheirOwnStatusAnswers() = runTest {
        for (isMember in listOf(true, false)) for (fails in listOf(true, false)) {
            roster.clear()
            if (isMember) roster += alice
            oldList = emptySet()
            val r = rig()
            val own = kotlinx.coroutines.CompletableDeferred<Unit>()
            r.app.authBackend.gate = { req -> if (req.url.endsWith("/private-api/points")) own.await() }
            val m = r.env.proModel()
            m.start()
            testScheduler.advanceUntilIdle()
            assertFalse(m.current.showBuy, "member: $isMember, fails: $fails")
            assertEquals(ProCopy.CARD_PLAIN, m.current.cardText)
            assertTrue(m.current.isLoading)
            statusDown = fails
            own.complete(Unit)
            testScheduler.advanceUntilIdle()
            assertFalse(m.current.isLoading)
            assertFalse(m.current.loadFailed, "the list answered")
            assertTrue(m.current.showBuy)
            assertEquals(if (isMember && !fails) "Extend by 12 months for $19.99" else "Get Pro for $19.99 a year", m.current.buyLabel)
            statusDown = false
            m.close()
        }
    }

    /** Whom the list names is a member at once. */
    @Test
    fun aMemberOnThePublicListNeedsNoOtherAnswer() = runTest {
        roster += alice
        val r = rig()
        val own = kotlinx.coroutines.CompletableDeferred<Unit>()
        r.app.authBackend.gate = { req -> if (req.url.endsWith("/private-api/points")) own.await() }
        val m = pro(r)
        assertEquals("Extend by 12 months for $19.99", m.current.buyLabel)
        assertTrue(m.current.showBuy)
        own.complete(Unit)
        testScheduler.advanceUntilIdle()
        m.close()
    }

    /** A payment no membership came of within a day: the app stops saying that it is activating, over a restart too. */
    @Test
    fun aPaymentOlderThanADayIsGivenUp() = runTest {
        deliverOnOrder = false
        val day = 24 * 60 * 60 * 1000L
        val prefs = InMemoryPrefs()
        val open = rig()
        val r = rig(prefs = prefs)
        val m = pro(open)
        listOf(m, pro(r)).forEach { it.buy() }
        testScheduler.advanceUntilIdle()
        // the app that stays open
        open.app.now += day - 1
        open.env.purchases.onForeground()
        testScheduler.advanceUntilIdle()
        assertTrue(m.current.activating, "within the day")
        open.app.now += 1
        open.env.purchases.onForeground()
        testScheduler.advanceUntilIdle()
        assertFalse(m.current.activating)
        assertTrue(m.current.canBuy)
        // the app that starts again
        assertTrue(pro(rig(prefs = prefs, now = TestApp.NOW + day - 1)).current.activating, "within the day")
        assertTrue(pro(rig(prefs = prefs, now = TestApp.NOW + day)).current.canBuy)
        assertNull(prefs.getString("purchases.proPaid"))
        m.close()
    }

    /** The phone's clock alone ends nothing: without an answer nobody knows that the payment came to nothing. */
    @Test
    fun anOldPaymentIsGivenUpOnlyOnceEcencyAnswered() = runTest {
        deliverOnOrder = false
        oldList = emptySet()
        for (days in listOf(2, -2)) for (delivered in listOf(false, true)) {
            roster.clear()
            val prefs = InMemoryPrefs()
            val bought = pro(rig(prefs = prefs))
            bought.buy()
            testScheduler.advanceUntilIdle()
            bought.close()
            statusDown = true
            val r = rig(prefs = prefs, now = TestApp.NOW + days * 24 * 60 * 60 * 1000L)
            val m = pro(r)
            assertTrue(m.current.activating, "$days days later, no answer: Pro is offered as if nothing had been paid")
            statusDown = false
            if (delivered) roster += alice
            r.env.purchases.onForeground()
            testScheduler.advanceUntilIdle()
            assertFalse(m.current.purchased, "$days $delivered")
            assertEquals(delivered, m.current.member)
            assertTrue(m.current.canBuy)
            assertNull(prefs.getString("purchases.proPaid"))
            m.close()
        }
    }

    /** A wipe takes the remembered payment along, in memory and stored, and nobody asks about the account any more. */
    @Test
    fun aWipeForgetsThePaidAccount() = runTest {
        deliverOnOrder = false
        val r = rig()
        val m = pro(r)
        m.buy()
        testScheduler.runCurrent()
        assertTrue(m.current.activating)
        r.env.resetAfterWipe()
        testScheduler.runCurrent()
        val asked = r.statusReads(alice)
        testScheduler.advanceUntilIdle()
        assertTrue(r.env.proPurchases.current.isEmpty())
        assertEquals(emptyList(), r.env.prefs.keys().filter { it.startsWith("purchases.") })
        assertEquals(asked, r.statusReads(alice))
        m.close()
    }

    /** The answer about the buyer lands after a switch to another account: only the buyer is a member. */
    @Test
    fun anAnswerAfterAnAccountSwitchIsTheBuyers() = runTest {
        deliverOnOrder = false
        oldList = emptySet()
        val r = rig()
        val m = pro(r)
        m.buy()
        testScheduler.runCurrent()
        roster += alice
        val answer = kotlinx.coroutines.CompletableDeferred<Unit>()
        r.app.authBackend.gate = { req -> if (req.url.endsWith("/private-api/points") && alice in req.body.orEmpty()) answer.await() }
        testScheduler.advanceTimeBy(5_001)
        r.env.session.switchTo(bob)
        testScheduler.runCurrent()
        assertEquals(bob, m.current.account)
        answer.complete(Unit)
        testScheduler.runCurrent()
        assertTrue(r.env.proMembers.isPro(alice))
        assertFalse(m.current.member || m.current.purchased, "bob's sheet shows alice's membership")
        assertTrue(m.current.canBuy)
        r.env.session.switchTo(alice)
        testScheduler.runCurrent()
        assertTrue(m.current.succeeded, "alice sees it when she is back")
        m.close()
    }

    /** The public list, asked for before the purchase, answers after the membership showed: the member stays one. */
    @Test
    fun aLateAnswerOfThePublicListTakesNoMembershipBack() = runTest {
        oldList = emptySet()
        val r = rig()
        val list = kotlinx.coroutines.CompletableDeferred<Unit>()
        r.app.authBackend.gate = { req -> if (req.url.endsWith("/private-api/pro-members")) list.await() }
        val m = r.env.proModel().also { it.start() }
        testScheduler.runCurrent()
        m.buy()
        testScheduler.advanceTimeBy(5_001)
        assertTrue(m.current.succeeded)
        // from here on the account's own status answers nothing: it would only repair what the list broke
        r.app.authBackend.gate = { req -> if (req.url.endsWith("/private-api/points")) kotlinx.coroutines.awaitCancellation() }
        list.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertTrue(m.current.succeeded)
        assertTrue(r.env.proMembers.isPro(alice))
        m.close()
    }

    @Test
    fun aMembersSecondPurchaseExtends() = runTest {
        roster += alice
        val r = rig()
        val m = pro(r)
        m.buy()
        testScheduler.advanceUntilIdle()
        assertEquals(1, r.orders.size, "buying again while active is a new order (Ecency extends from the expiry)")
        assertTrue(m.current.succeeded)
        assertEquals(ProCopy.EXTENDING, m.current.successBody)
        m.open()
        m.dismiss()
        assertFalse(m.current.open)
        assertFalse(m.current.purchased, "a finished purchase starts over next time")
        m.close()
    }

    private fun ends(year: Int) = """{"active":true,"expires":"$year-07-27T00:00:00+00:00"}"""
    private fun millis(year: Int) = kotlin.time.Instant.parse("$year-07-27T00:00:00Z").toEpochMilliseconds()

    /** Ecency adds the paid year from a queue, some seconds after it took the order. */
    @Test
    fun anExtensionShowsItsNewEndDateOnceEcencyAddedIt() = runTest {
        roster += alice
        proStatus[alice] = ends(2027)
        val r = rig()
        val m = pro(r)
        m.open()
        m.buy()
        testScheduler.runCurrent()
        assertTrue(m.current.succeeded)
        testScheduler.advanceTimeBy(6_000)
        assertEquals(millis(2027), m.current.expiresMillis, "not added yet")
        // the buyer closes the sheet: the card shows the date as well
        m.dismiss()
        testScheduler.runCurrent()
        assertEquals(millis(2027), m.current.expiresMillis)
        proStatus[alice] = ends(2028)
        testScheduler.advanceTimeBy(30_000)
        assertEquals(millis(2028), m.current.expiresMillis)
        val asked = r.statusReads(alice)
        testScheduler.advanceUntilIdle()
        assertEquals(asked, r.statusReads(alice), "nothing more is asked once it moved")
        m.close()
    }

    /** The date did not move in any of the looks: the next opening of the sheet looks again, also after a restart. */
    @Test
    fun anExtensionThatIsAddedLateShowsWhenTheSheetOpensAgain() = runTest {
        roster += alice
        proStatus[alice] = ends(2027)
        val prefs = InMemoryPrefs()
        val r = rig(prefs = prefs)
        val m = pro(r)
        m.buy()
        testScheduler.advanceUntilIdle()
        assertEquals(millis(2027), m.current.expiresMillis)
        proStatus[alice] = ends(2028)
        m.open()
        testScheduler.runCurrent()
        assertEquals(millis(2028), m.current.expiresMillis)
        m.close()
        proStatus[alice] = ends(2027)
        val again = pro(rig(prefs = prefs))
        assertEquals(millis(2027), again.current.expiresMillis)
        proStatus[alice] = ends(2028)
        again.open()
        testScheduler.runCurrent()
        assertEquals(millis(2028), again.current.expiresMillis)
        again.close()
    }

    /** The account's own status could not be read: the next opening of the sheet asks again, whatever the public list says. What is on screen stays meanwhile. */
    @Test
    fun anEndDateThatCouldNotBeReadIsAskedForWhenTheSheetOpens() = runTest {
        for (isListed in listOf(true, false)) {
            roster += alice
            oldList = if (isListed) null else emptySet()
            proStatus[alice] = ends(2027)
            statusDown = true
            val r = rig()
            val m = pro(r)
            val label = m.current.buyLabel
            assertEquals(isListed, m.current.member)
            assertTrue(m.current.canBuy)
            assertNull(m.current.expiryText)
            // still no answer: asked a few times, and nothing else is said about it
            var asked = r.statusReads(alice)
            m.open()
            testScheduler.runCurrent()
            assertEquals(asked + 1, r.statusReads(alice), "listed: $isListed, nobody asks again")
            // the buyer taps meanwhile, and closes the store's sheet again
            r.store.onSheet = { id -> r.store.storeListener?.onError(StoreError(StoreError.USER_CANCELLED, "cancelled", id, StoreError.PLAY_USER_CANCELED)) }
            m.buy()
            testScheduler.runCurrent()
            assertEquals(1, r.store.sheets.size)
            assertTrue(m.current.canBuy, "listed: $isListed, the button is gone while it is asked")
            assertFalse(m.current.isLoading)
            testScheduler.advanceUntilIdle()
            assertEquals(asked + ProModel.MEMBERSHIP_TRIES, r.statusReads(alice))
            assertFalse(m.current.loadFailed, "the membership is known")
            assertEquals(label, m.current.buyLabel)
            m.dismiss()
            statusDown = false
            m.open()
            testScheduler.advanceUntilIdle()
            assertEquals(millis(2027), m.current.expiresMillis)
            assertEquals("Extend by 12 months for $19.99", m.current.buyLabel)
            // known: the sheet asks no more
            asked = r.statusReads(alice)
            m.dismiss()
            m.open()
            testScheduler.advanceUntilIdle()
            assertEquals(asked, r.statusReads(alice))
            m.close()
        }
    }

    /** Extended while nobody could say when the membership ended: an end date a year after the payment has the paid year in it, an earlier one has not. */
    @Test
    fun anExtensionBoughtWithoutAKnownEndDateIsAskedForUntilThePaidYearShows() = runTest {
        roster += alice
        statusDown = true
        val r = rig()
        val m = pro(r)
        m.open()
        m.buy()
        testScheduler.runCurrent()
        fun waits(step: String) {
            assertEquals(ProCopy.EXTENDING, m.current.successBody, step)
            assertTrue(m.current.succeeded, step)
            assertFalse(m.current.showBuy, "$step: a second payment is offered")
        }
        waits("no answer")
        assertNull(m.current.expiryText)
        statusDown = false
        proStatus[alice] = ends(2027)
        testScheduler.advanceTimeBy(20_000)
        assertEquals(millis(2027), m.current.expiresMillis)
        waits("the end date without the paid year")
        proStatus[alice] = ends(2028)
        testScheduler.advanceTimeBy(30_000)
        assertEquals(millis(2028), m.current.expiresMillis, "the looks go on until it is there")
        waits("the paid year is there, and the buyer has not closed the message")
        val asked = r.statusReads(alice)
        testScheduler.advanceUntilIdle()
        r.env.purchases.onForeground()
        testScheduler.advanceUntilIdle()
        assertEquals(asked, r.statusReads(alice), "nothing more is asked once it is there")
        m.dismiss()
        assertFalse(m.current.purchased)
        assertTrue(m.current.canBuy)
        m.close()
    }

    /** The same after a restart, before and after the paid year was added. */
    @Test
    fun anExtensionBoughtWithoutAKnownEndDateEndsAfterARestartToo() = runTest {
        roster += alice
        statusDown = true
        val prefs = InMemoryPrefs()
        val first = pro(rig(prefs = prefs))
        first.buy()
        testScheduler.advanceUntilIdle()
        first.close()
        val r = rig(prefs = prefs)
        val m = pro(r)
        assertEquals(ProCopy.EXTENDING, m.current.successBody)
        assertFalse(m.current.showBuy, "no answer: a second payment is offered")
        statusDown = false
        proStatus[alice] = ends(2027)
        r.env.purchases.onForeground()
        testScheduler.advanceUntilIdle()
        assertEquals(millis(2027), m.current.expiresMillis)
        assertFalse(m.current.showBuy)
        proStatus[alice] = ends(2028)
        r.env.purchases.onForeground()
        testScheduler.runCurrent()
        assertEquals(millis(2028), m.current.expiresMillis, "an end date without the paid year ends nothing")
        val asked = r.statusReads(alice)
        testScheduler.advanceUntilIdle()
        r.env.purchases.onForeground()
        testScheduler.advanceUntilIdle()
        assertEquals(asked, r.statusReads(alice), "nothing more is asked once it is there")
        assertTrue(m.current.succeeded)
        assertFalse(m.current.showBuy)
        m.close()
    }

    /** Two reads of one account's status overlap: the later one counts, whichever answers last. */
    @Test
    fun anOlderAnswerNeverMovesTheEndDateBack() = runTest {
        roster += alice
        proStatus[alice] = ends(2027)
        val r = rig()
        val m = pro(r)
        m.buy()
        testScheduler.runCurrent()
        val first = kotlinx.coroutines.CompletableDeferred<Unit>()
        var holds = true
        r.app.authBackend.gate = { req -> if (holds && req.url.endsWith("/private-api/points")) { holds = false; first.await() } }
        testScheduler.advanceTimeBy(5_001)
        assertFalse(holds, "the look for the new date is out")
        proStatus[alice] = ends(2028)
        r.env.session.switchTo(bob)
        testScheduler.runCurrent()
        r.env.session.switchTo(alice)
        testScheduler.runCurrent()
        assertEquals(millis(2028), m.current.expiresMillis)
        proStatus[alice] = ends(2027)
        first.complete(Unit)
        testScheduler.runCurrent()
        assertEquals(millis(2028), m.current.expiresMillis)
        m.close()
    }

    /** Nobody asks about a new end date any more once the device was wiped. */
    @Test
    fun aWipeEndsTheLooksForANewEndDate() = runTest {
        roster += alice
        proStatus[alice] = ends(2027)
        val r = rig()
        val m = pro(r)
        m.buy()
        testScheduler.runCurrent()
        r.env.resetAfterWipe()
        testScheduler.runCurrent()
        val asked = r.statusReads(alice)
        testScheduler.advanceUntilIdle()
        assertEquals(asked, r.statusReads(alice))
        m.close()
    }

    /** Neither the list nor the account's own status answered: a member is not sold a second membership by mistake. */
    @Test
    fun nothingIsOfferedWhileNobodyKnowsWhetherTheAccountIsAMember() = runTest {
        roster += alice
        proStatus[alice] = ends(2027)
        statusDown = true
        val r = rig()
        val served = r.app.authBackend.rest!!
        r.app.authBackend.rest = { req -> if (req.url.endsWith("/private-api/pro-members")) HttpResult(503, "") else served(req) }
        val m = pro(r)
        assertFalse(m.current.member)
        assertFalse(m.current.showBuy)
        assertEquals(ProCopy.CARD_PLAIN, m.current.cardText)
        assertTrue(m.current.loadFailed, "the sheet says so, with a retry")
        statusDown = false
        m.open()
        testScheduler.advanceUntilIdle()
        assertTrue(m.current.member)
        assertFalse(m.current.loadFailed)
        assertEquals("Extend by 12 months for $19.99", m.current.buyLabel)
        assertTrue(m.current.canBuy)
        m.close()
    }

    /** Ecency took it and the account closed the welcome. The store, which could not finish it then, lists it at the next look. */
    @Test
    fun aPurchaseTheAccountSawIsFinishedWithoutAnotherWord() = runTest {
        val r = rig()
        r.store.finishError = StoreError(StoreError.SERVICE_ERROR, "finish failed")
        val m = pro(r)
        m.buy()
        testScheduler.advanceUntilIdle()
        assertTrue(m.current.succeeded)
        m.open()
        m.dismiss()
        assertFalse(m.current.purchased)
        r.store.finishError = null
        r.env.purchases.recover()
        testScheduler.advanceUntilIdle()
        assertEquals(1, r.store.finished.size)
        assertEquals(1, r.orders.size)
        assertFalse(m.current.purchased, "told once")
        assertTrue(m.current.canBuy)
        m.close()
    }

    /** The other way round: the membership does not show yet, and what the account reads about it stays. */
    @Test
    fun aPurchaseTheAccountStillWaitsForStaysActivatingWhenItIsFinishedLater() = runTest {
        deliverOnOrder = false
        val r = rig()
        r.store.finishError = StoreError(StoreError.SERVICE_ERROR, "finish failed")
        val m = pro(r)
        m.buy()
        testScheduler.advanceUntilIdle()
        assertTrue(m.current.activating)
        r.store.finishError = null
        r.env.purchases.recover()
        testScheduler.advanceUntilIdle()
        assertEquals(1, r.store.finished.size)
        assertTrue(m.current.activating)
        m.close()
    }

    @Test
    fun aCancelCreatesNoOrderAndChangesNothing() = runTest {
        val r = rig()
        r.store.onSheet = { id -> r.store.storeListener?.onError(StoreError(StoreError.USER_CANCELLED, "cancelled", id, StoreError.PLAY_USER_CANCELED)) }
        val m = pro(r)
        m.buy()
        testScheduler.advanceUntilIdle()
        assertTrue(r.orders.isEmpty())
        assertFalse(m.current.purchased)
        assertFalse(m.current.buying)
        assertNull(m.current.alert, "a cancel is told nothing")
        assertTrue(m.current.canBuy)
        m.close()
    }

    @Test
    fun aRefusedOrderAlertsAndKeepsThePurchaseUnfinished() = runTest {
        orderAnswer = HttpResult(400, """{"message":"bad receipt"}""")
        val r = rig()
        val m = pro(r)
        m.buy()
        testScheduler.advanceUntilIdle()
        assertEquals(PurchaseCopy.WARNING, m.current.alert?.title)
        assertFalse(m.current.purchased)
        assertTrue(r.store.finished.isEmpty(), "never consumed without an accepted order")
        assertTrue(PurchaseSkus.PRO in r.env.purchases.current.unfinished)
        m.close()
    }

    @Test
    fun aPendingPaymentIsNotPostedAndSaysSo() = runTest {
        val r = rig()
        r.store.onSheet = { id -> r.store.deliver(r.store.paid(id, StorePurchaseState.PENDING)) }
        val m = pro(r)
        m.buy()
        testScheduler.advanceUntilIdle()
        assertTrue(r.orders.isEmpty())
        assertEquals(PurchaseCopy.PENDING, m.current.notice)
        assertFalse(m.current.purchased)
        m.close()
    }

    @Test
    fun anInterruptedPurchaseIsDeliveredAtTheNextStartToTheAccountItWasBoughtFor() = runTest {
        val prefs = InMemoryPrefs()
        // bob bought, the app died before the order; alice is signed in at the next start
        PurchaseService.Intents.save(prefs, PurchaseSkus.PRO, PurchaseTarget(user = bob), 0)
        val held = FakeStore().paid(PurchaseSkus.PRO)
        val r = rig(signedIn = alice, prefs = prefs, held = listOf(held))
        val order = Json.parseToJsonElement(r.orders.single().body!!).jsonObject
        assertEquals("1999pro", order["product"]!!.jsonPrimitive.content)
        assertEquals(bob, order["user"]!!.jsonPrimitive.content)
        assertEquals(listOf(held.token), r.store.finished)
        assertTrue(r.env.proMembers.isPro(bob), "bob's membership is asked for after a recovered Pro purchase")
    }

    @Test
    fun anOutcomeAfterAnAccountChangeIsNotTheNewAccounts() = runTest {
        val r = rig()
        var deliver: (() -> Unit)? = null
        r.store.onSheet = { id -> deliver = { r.store.deliver(r.store.paid(id)) } }
        val m = pro(r)
        m.buy()
        testScheduler.advanceUntilIdle()
        r.env.session.switchTo(bob)
        testScheduler.advanceUntilIdle()
        assertEquals(bob, m.current.account)
        deliver!!()
        testScheduler.advanceUntilIdle()
        assertEquals(alice, Json.parseToJsonElement(r.orders.single().body!!).jsonObject["user"]!!.jsonPrimitive.content)
        assertFalse(m.current.purchased, "bob's sheet shows nothing of alice's purchase")
        m.close()
    }

    @Test
    fun theStoreGetsTheBuyersAccountToken() = runTest {
        val r = rig()
        val m = pro(r)
        m.buy()
        testScheduler.runCurrent()
        assertEquals(listOf(PurchaseService.accountToken(alice)), r.store.tokens)
        val t = PurchaseService.accountToken(alice)
        assertTrue(Regex("^[0-9a-f]{8}-[0-9a-f]{4}-8[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$").matches(t), t)
        assertEquals(t, PurchaseService.accountToken("Spike-Alice"), "names are lowercased")
        assertFalse(t == PurchaseService.accountToken(bob))
        m.close()
    }

    @Test
    fun bobCannotBuyWhileAlicesPurchaseIsUnderWayAndNeverSeesItsOutcome() = runTest {
        val r = rig()
        var deliver: (() -> Unit)? = null
        r.store.onSheet = { id -> val t = r.store.tokens.last(); deliver = { r.store.deliver(r.store.paid(id).copy(accountToken = t)) } }
        val m = pro(r)
        m.buy()
        testScheduler.runCurrent()
        r.env.session.switchTo(bob)
        testScheduler.runCurrent()
        assertEquals(bob, m.current.account)
        assertTrue(m.current.buying, "alice's buy is still under way")
        assertFalse(m.current.canBuy)
        m.buy()
        testScheduler.runCurrent()
        assertEquals(1, r.store.sheets.size, "no second sheet")
        deliver!!()
        testScheduler.runCurrent()
        assertEquals(alice, Json.parseToJsonElement(r.orders.single().body!!).jsonObject["user"]!!.jsonPrimitive.content)
        assertFalse(m.current.purchased, "bob's sheet shows nothing of alice's purchase")
        assertFalse(m.current.buying)
        r.env.session.switchTo(alice)
        testScheduler.runCurrent()
        assertTrue(m.current.purchased, "alice sees her purchase when she is back")
        m.close()
    }

    @Test
    fun aPendingPaymentThatSettlesLaterShowsAsPurchased() = runTest {
        val r = rig()
        var pending: StorePurchase? = null
        r.store.onSheet = { id -> pending = r.store.paid(id, StorePurchaseState.PENDING).copy(accountToken = r.store.tokens.last()); r.store.deliver(pending!!) }
        val m = pro(r)
        m.buy()
        testScheduler.runCurrent()
        assertEquals(PurchaseCopy.PENDING, m.current.notice)
        // the payment settles: the store hands the same purchase over as paid, by itself
        r.store.deliver(pending!!.copy(state = StorePurchaseState.PURCHASED))
        testScheduler.runCurrent()
        assertEquals(alice, Json.parseToJsonElement(r.orders.single().body!!).jsonObject["user"]!!.jsonPrimitive.content)
        assertTrue(m.current.purchased)
        assertNull(m.current.notice)
        m.close()
    }

    @Test
    fun anOutcomeThatLandsWhilePerksIsClosedShowsWhenItOpensAgain() = runTest {
        val r = rig()
        var deliver: (() -> Unit)? = null
        r.store.onSheet = { id -> val t = r.store.tokens.last(); deliver = { r.store.deliver(r.store.paid(id).copy(accountToken = t)) } }
        val first = pro(r)
        first.buy()
        testScheduler.runCurrent()
        first.close()
        deliver!!()
        testScheduler.runCurrent()
        val again = pro(r)
        assertTrue(again.current.purchased)
        assertTrue(again.current.succeeded, "the order put alice on the roster meanwhile")
        again.dismiss()
        assertFalse(again.current.purchased, "seen: the next time starts over")
        again.close()
    }

    @Test
    fun anInterruptedPurchaseGoesToTheAccountItsTokenNamesNotTheSignedInOne() = runTest {
        // no saved target (another install, cleared data): bob's token, alice signed in
        val held = FakeStore().paid(PurchaseSkus.PRO).copy(accountToken = PurchaseService.accountToken(bob))
        val r = rig(signedIn = alice, held = listOf(held))
        assertEquals(bob, Json.parseToJsonElement(r.orders.single().body!!).jsonObject["user"]!!.jsonPrimitive.content)
        assertEquals(bob.lowercase(), r.env.proPurchases.current.keys.single())
    }

    @Test
    fun aPointsPurchaseIsCreditedByItsTokenToo() = runTest {
        val held = FakeStore().paid("999points").copy(accountToken = PurchaseService.accountToken(bob))
        val prefs = InMemoryPrefs()
        // a newer buy saved alice as the target of the same product: it is not this purchase's
        PurchaseService.Intents.save(prefs, "999points", PurchaseTarget(user = alice), 0)
        val r = rig(signedIn = alice, prefs = prefs, held = listOf(held))
        assertEquals(bob, Json.parseToJsonElement(r.orders.single().body!!).jsonObject["user"]!!.jsonPrimitive.content)
        assertEquals(alice, PurchaseService.Intents.find(prefs, "999points")?.target?.user, "alice's target stays for her own purchase")
    }

    @Test
    fun aTokenNamingNoAccountHereFallsBackAndLeavesABreadcrumb() = runTest {
        val held = FakeStore().paid(PurchaseSkus.PRO).copy(accountToken = PurchaseService.accountToken("someone-else"))
        val r = rig(signedIn = alice, held = listOf(held))
        assertEquals(alice, Json.parseToJsonElement(r.orders.single().body!!).jsonObject["user"]!!.jsonPrimitive.content)
        assertTrue((r.env.crashReporter as RecordingReporter).crumbs.any { it.first.contains("names no account") })
    }

    @Test
    fun twoAccountsActivateTogetherWithoutDroppingEachOther() = runTest {
        val r = rig()
        r.env.proPurchases.update(alice, ProProgress.DELIVERED)
        r.env.proPurchases.update(bob, ProProgress.DELIVERED)
        roster += alice
        testScheduler.advanceTimeBy(5_001)
        assertTrue(r.env.proMembers.isPro(alice))
        assertFalse(r.env.proMembers.isPro(bob))
        roster += bob
        testScheduler.advanceUntilIdle()
        assertTrue(r.env.proMembers.isPro(bob), "alice's activation did not end bob's")
        assertEquals(1, r.statusReads(alice), "no reads once it is a member")
    }

    private fun user(r: Rig, i: Int = 0) = Json.parseToJsonElement(r.orders[i].body!!).jsonObject["user"]!!.jsonPrimitive.content

    @Test
    fun aTokenNamingNoAccountHereIgnoresAnotherAccountsSavedTarget() = runTest {
        val prefs = InMemoryPrefs()
        PurchaseService.Intents.save(prefs, PurchaseSkus.PRO, PurchaseTarget(user = bob), 0)
        val held = FakeStore().paid(PurchaseSkus.PRO).copy(accountToken = PurchaseService.accountToken("someone-else"))
        val r = rig(signedIn = alice, prefs = prefs, held = listOf(held))
        assertEquals(alice, user(r), "the signed-in account, never bob's unrelated target")
    }

    @Test
    fun aBuyThatFindsAnotherAccountsUnfinishedPointsTellsTheBuyerAndShowsNoSuccess() = runTest {
        // bob's purchase from before a reinstall (no saved target): Ecency is down at the start, it stays unfinished
        orderAnswer = HttpResult(500, "{}")
        val held = FakeStore().paid("999points").copy(accountToken = PurchaseService.accountToken(bob))
        val prefs = InMemoryPrefs()
        val r = rig(signedIn = alice, prefs = prefs, held = listOf(held))
        orderAnswer = HttpResult(201, "{}")
        val screen = r.env.storeScreenModel(StoreScreenKind.POINTS, "", "").also { it.start() }
        testScheduler.advanceUntilIdle()
        screen.buy("999points")
        testScheduler.advanceUntilIdle()
        assertTrue(r.store.sheets.isEmpty(), "no new purchase while bob's is completed")
        assertEquals(PurchaseCopy.earlierPurchase(bob), screen.current.alert?.body)
        assertEquals(bob, user(r, r.orders.lastIndex))
        assertFalse(r.env.ui.current.toast?.text == PurchaseCopy.POINTS_SUCCESS, "bob's delivery is not alice's success")
        assertNull(PurchaseService.Intents.find(prefs, "999points"), "no stale target of alice's")
        screen.close()
    }

    @Test
    fun aProTapThatFindsBobsUnfinishedProTellsAliceAndCreditsBob() = runTest {
        orderAnswer = HttpResult(500, "{}")
        val held = FakeStore().paid(PurchaseSkus.PRO).copy(accountToken = PurchaseService.accountToken(bob))
        val r = rig(signedIn = alice, held = listOf(held))
        orderAnswer = HttpResult(201, "{}")
        val m = pro(r)
        m.buy()
        testScheduler.runCurrent()
        assertEquals(PurchaseCopy.earlierPurchase(bob), m.current.alert?.body)
        testScheduler.advanceUntilIdle()
        assertEquals(bob, user(r, r.orders.lastIndex))
        // nothing of bob's delivery on alice's sheet: no success, no activating, free to buy for herself
        assertFalse(m.current.purchased)
        assertFalse(m.current.activating || m.current.succeeded)
        assertNull(m.current.notice)
        assertFalse(m.current.buying)
        assertTrue(m.current.canBuy)
        assertNull(r.env.proPurchases.of(alice)?.progress)
        assertEquals(ProProgress.DELIVERED, r.env.proPurchases.of(bob)?.progress)
        m.close()
    }

    @Test
    fun aNewBuyKeepsAPendingPaymentAndARecoveredMembersPurchaseIsAnExtension() = runTest {
        val r = rig()
        val p = r.env.proPurchases
        p.update(alice, ProProgress.PENDING)
        p.started(alice, extending = false)
        assertEquals(ProProgress.PENDING, p.of(alice)?.progress)
        roster += bob
        r.env.proMembers.ensureLoaded()
        testScheduler.runCurrent()
        p.update(bob, ProProgress.DELIVERED)
        assertEquals(true, p.of(bob)?.extending, "bob was a member: an extension")
        assertEquals(false, p.of(alice)?.extending)
    }

    @Test
    fun aPaidAccountBoughtSignedOutCarriesNoToken() = runTest {
        val r = rig(signedIn = null)
        r.store.onSheet = {}
        r.env.purchases.buy(PurchaseSkus.ACCOUNT, PurchaseTarget(meta = com.ecency.core.api.ecency.AccountOrderMeta("spike-new", "new@example.com", "")))
        testScheduler.runCurrent()
        assertEquals(listOf(""), r.store.tokens)
    }

    @Test
    fun recoveryAtStartWaitsForTheAccountsWhenPurchasesStartFirst() = runTest {
        val held = FakeStore().paid(PurchaseSkus.PRO).copy(accountToken = PurchaseService.accountToken(bob))
        val r = rig(signedIn = alice, held = listOf(held), purchasesFirst = true)
        assertEquals(bob, user(r), "bob's token found among the loaded accounts")
        assertEquals(1, r.orders.size)
        assertFalse((r.env.crashReporter as RecordingReporter).crumbs.any { it.first.contains("names no account") }, "never looked up before the accounts loaded")
    }

    @Test
    fun aStalePendingGoesWhenTheStoreNoLongerHoldsIt() = runTest {
        val r = rig()
        r.store.onSheet = { id -> r.store.storeListener?.onError(StoreError(StoreError.USER_CANCELLED, "cancelled", id, StoreError.PLAY_USER_CANCELED)) }
        val m = pro(r)
        r.env.proPurchases.update(alice, ProProgress.PENDING)
        testScheduler.runCurrent()
        assertEquals(PurchaseCopy.PENDING, m.current.notice)
        // a fresh buy opens a sheet (the store holds nothing) and is cancelled: no pending is left
        m.buy()
        testScheduler.advanceUntilIdle()
        assertNull(m.current.notice)
        // and a recovery that finds no pending Pro purchase drops one shown for any account
        r.env.proPurchases.update(bob, ProProgress.PENDING)
        r.env.purchases.recover()
        testScheduler.advanceUntilIdle()
        assertNull(r.env.proPurchases.of(bob)?.progress)
        m.close()
    }

    // ---- the free blog (#3636)

    private fun claims(r: Rig) = r.app.authBackend.sent.filter { it.url.endsWith("/api/hosting/claim-blog") }
    private fun lookups(r: Rig) = r.app.authBackend.sent.filter { "/v1/tenants/" in it.url }

    @Test
    fun aNonMemberHasNoBlogClaim() = runTest {
        val r = rig()
        val m = pro(r)
        assertFalse(m.current.showBlogClaim)
        m.openBlogForm()
        m.claimBlog()
        testScheduler.advanceUntilIdle()
        assertFalse(m.current.blogFormOpen)
        assertTrue(claims(r).isEmpty())
        assertTrue(lookups(r).isEmpty(), "no lookup for a non-member")
        m.close()
    }

    @Test
    fun aMemberClaimsTheBlogWithTheProfilePrefillAndTheAccountToken() = runTest {
        roster += alice
        profiles[alice] = "Alice in Chains" to "Notes from the chain"
        val r = rig()
        val m = pro(r)
        assertEquals("https://api.blogs.ecency.com/v1/tenants/spike-alice", lookups(r).singleOrNull()?.url)
        assertTrue(m.current.showBlogClaim)
        assertNull(m.current.blogUrl)
        assertEquals(
            "Ecency Pro includes a free blog at spike-alice.blogs.ecency.com. It starts with the default look, which you can change later.",
            m.current.blogIntro,
        )
        m.openBlogForm()
        testScheduler.advanceUntilIdle()
        assertTrue(m.current.blogFormOpen)
        assertEquals("Alice in Chains", m.current.blogTitle)
        assertEquals("Notes from the chain", m.current.blogDescription)
        m.setBlogTitle("  Alice writes  ")
        assertTrue(m.current.canClaimBlog)
        m.claimBlog()
        testScheduler.advanceUntilIdle()
        val sent = claims(r).single()
        assertEquals("https://ecency.com/api/hosting/claim-blog", sent.url)
        assertEquals("POST", sent.method)
        val body = Json.parseToJsonElement(sent.body!!).jsonObject
        assertEquals(setOf("code", "title", "description"), body.keys)
        assertEquals("access-spike-alice", body["code"]!!.jsonPrimitive.content)
        assertEquals("Alice writes", body["title"]!!.jsonPrimitive.content)
        assertEquals("Notes from the chain", body["description"]!!.jsonPrimitive.content)
        val s = m.current
        assertEquals("https://spike-alice.blogs.ecency.com", s.blogUrl)
        assertEquals("spike-alice.blogs.ecency.com", s.blogAddress)
        assertTrue(s.blogClaimed)
        assertEquals("Your blog is ready", s.blogHeading)
        assertFalse(s.blogFormOpen)
        assertFalse(s.showBlogClaim)
        assertNull(s.blogError)
        m.close()
    }

    @Test
    fun blankFieldsAreLeftOutOfTheClaim() = runTest {
        roster += alice
        val r = rig()
        val m = pro(r)
        m.openBlogForm()
        testScheduler.advanceUntilIdle()
        assertEquals("", m.current.blogTitle)
        m.claimBlog()
        testScheduler.advanceUntilIdle()
        assertEquals(setOf("code"), claims(r).singleOrNull()?.let { Json.parseToJsonElement(it.body!!).jsonObject.keys })
        m.close()
    }

    @Test
    fun anExistingBlogShowsItsAddressAndNoClaim() = runTest {
        roster += alice
        tenants[alice] = HttpResult(200, """{"username":"spike-alice","subscriptionStatus":"active","blogUrl":"https://spike-alice.blogs.ecency.com"}""")
        val r = rig()
        val m = pro(r)
        assertEquals("spike-alice.blogs.ecency.com", m.current.blogAddress)
        assertEquals("https://spike-alice.blogs.ecency.com", m.current.blogUrl)
        assertFalse(m.current.blogClaimed)
        assertEquals("Your blog is already set up", m.current.blogHeading)
        assertFalse(m.current.showBlogClaim)
        m.close()
    }

    @Test
    fun anAbandonedOrUnreadableLookupLeavesTheClaim() = runTest {
        roster += alice
        tenants[alice] = HttpResult(200, """{"username":"spike-alice","subscriptionStatus":"abandoned","blogUrl":"https://spike-alice.blogs.ecency.com"}""")
        val r = rig()
        val m = pro(r)
        assertEquals(1, lookups(r).size)
        assertTrue(m.current.showBlogClaim)
        m.close()
        tenants[alice] = HttpResult(500, "")
        val m2 = pro(r)
        assertEquals(2, lookups(r).size)
        assertTrue(m2.current.showBlogClaim, "a failed lookup fails open: the claim answers honestly")
        m2.close()
    }

    @Test
    fun aClaimThatFindsTheBlogThereAlreadySaysSo() = runTest {
        roster += alice
        claimAnswer = HttpResult(200, """{"created":false,"tenant":{"blogUrl":"https://spike-alice.blogs.ecency.com"}}""")
        val r = rig()
        val m = pro(r)
        m.openBlogForm()
        testScheduler.advanceUntilIdle()
        m.claimBlog()
        testScheduler.advanceUntilIdle()
        assertEquals("spike-alice.blogs.ecency.com", m.current.blogAddress)
        assertFalse(m.current.blogClaimed)
        assertEquals("Your blog is already set up", m.current.blogHeading)
        m.close()
    }

    /** Review of #3636: the Open button only ever opens an address on the blog domain. */
    @Test
    fun anAddressOffTheBlogDomainIsReplacedByTheDefaultOne() = runTest {
        roster += alice
        claimAnswer = HttpResult(200, """{"created":true,"tenant":{"blogUrl":"https://example.org/spike-alice"}}""")
        val r = rig()
        val m = pro(r)
        m.openBlogForm()
        testScheduler.advanceUntilIdle()
        m.claimBlog()
        testScheduler.advanceUntilIdle()
        assertEquals("https://spike-alice.blogs.ecency.com", m.current.blogUrl)
        m.close()
        for (bad in listOf("https://user@spike-alice.blogs.ecency.com", "https://blogs.ecency.com.example.org", "http://spike-alice.blogs.ecency.com", "https://spike-alice.blogs.ecency.com:8443",
            // a browser ends the host at a backslash (review of #3659)
            "https://example.org\\spike-alice.blogs.ecency.com", "https://example.org%5Cx.blogs.ecency.com",
        )) {
            assertNull(com.ecency.core.api.ecency.HostingApi.safeUrl(bad), bad)
        }
        assertEquals("https://x.blogs.ecency.com/p?a=1", com.ecency.core.api.ecency.HostingApi.safeUrl("https://x.blogs.ecency.com/p?a=1"))
    }

    @Test
    fun refusedClaimsLandInStateWithTheirCopy() = runTest {
        roster += alice
        val r = rig()
        val m = pro(r)
        m.openBlogForm()
        testScheduler.advanceUntilIdle()
        for ((status, copy) in listOf(403 to ProCopy.BLOG_NOT_PRO, 503 to ProCopy.BLOG_UNAVAILABLE, 502 to ProCopy.BLOG_UNAVAILABLE, 400 to ProCopy.BLOG_FAILED)) {
            claimAnswer = HttpResult(status, """{"error":"server words"}""")
            m.claimBlog()
            testScheduler.advanceUntilIdle()
            assertEquals(copy, m.current.blogError?.message, "status $status")
            assertFalse(m.current.blogClaiming)
            assertTrue(m.current.blogFormOpen, "the form stays for another try")
            assertNull(m.current.blogUrl)
        }
        assertEquals("Ecency Pro membership is required to claim a free blog.", ProCopy.BLOG_NOT_PRO)
        assertEquals(4, claims(r).size)
        m.close()
    }

    @Test
    fun aSecondTapWhileClaimingSendsNothing() = runTest {
        roster += alice
        val r = rig()
        val m = pro(r)
        m.openBlogForm()
        testScheduler.advanceUntilIdle()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        r.app.authBackend.gate = { req -> if (req.url.endsWith("/api/hosting/claim-blog")) release.await() }
        m.claimBlog()
        testScheduler.runCurrent()
        assertTrue(m.current.blogClaiming)
        assertFalse(m.current.canClaimBlog)
        m.claimBlog()
        testScheduler.runCurrent()
        release.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertEquals(1, claims(r).size)
        assertEquals("spike-alice.blogs.ecency.com", m.current.blogAddress)
        m.close()
    }

    @Test
    fun aClaimAnsweringAfterAnAccountSwitchIsDropped() = runTest {
        roster += alice
        roster += bob
        val r = rig()
        val m = pro(r)
        m.openBlogForm()
        testScheduler.advanceUntilIdle()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        r.app.authBackend.gate = { req -> if (req.url.endsWith("/api/hosting/claim-blog")) release.await() }
        m.claimBlog()
        testScheduler.runCurrent()
        assertTrue(m.current.blogClaiming)
        r.env.session.switchTo(bob)
        testScheduler.runCurrent()
        assertEquals(bob, m.current.account)
        release.complete(Unit)
        testScheduler.advanceUntilIdle()
        val s = m.current
        assertNull(s.blogUrl, "alice's blog is not bob's")
        assertFalse(s.blogClaimed)
        assertFalse(s.blogClaiming)
        assertFalse(s.blogFormOpen)
        assertNull(s.blogError)
        assertTrue(s.showBlogClaim)
        m.close()
    }

    @Test
    fun aLateLookupForAnotherAccountIsDropped() = runTest {
        roster += alice
        roster += bob
        tenants[alice] = HttpResult(200, """{"subscriptionStatus":"active","blogUrl":"https://spike-alice.blogs.ecency.com"}""")
        val r = rig()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        r.app.authBackend.gate = { req -> if (req.url.endsWith("/v1/tenants/spike-alice")) release.await() }
        // held while the account changes: runCurrent only (advancing time would time the lookup out)
        val m = r.env.proModel().also { it.start() }
        testScheduler.runCurrent()
        assertTrue(m.current.blogChecking)
        r.env.session.switchTo(bob)
        testScheduler.runCurrent()
        release.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertEquals(bob, m.current.account)
        assertNull(m.current.blogUrl)
        assertTrue(m.current.showBlogClaim)
        m.close()
    }
}
