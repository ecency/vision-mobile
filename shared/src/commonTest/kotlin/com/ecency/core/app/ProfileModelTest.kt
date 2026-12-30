package com.ecency.core.app

import com.ecency.core.api.FakeTransport
import com.ecency.core.api.RankedSort
import com.ecency.core.api.repository.FeedSource
import com.ecency.core.api.Sent
import com.ecency.core.api.rpc.HttpResult
import com.ecency.core.auth.AuthHttpRequest
import com.ecency.core.secure.AuthType
import com.ecency.core.secure.KeyVault
import com.ecency.core.secure.VaultAccount
import com.ecency.core.hive.GoldenVectors
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Shared fixtures of the profile area tests: a chain with accounts, follows and RC; the Ecency API scripted. */
object ProfileFixtures {
    /** 2026-10-06T12:00:00Z in seconds (TestApp.NOW). */
    const val NOW_S = 1_791_288_000L

    fun account(
        name: String,
        posting: String = """{"profile":{"name":"Alice A","about":"Hive dev","location":"Berlin","website":"alice.example","cover_image":"https://img.example/c.png","pinned":"my-post"}}""",
        json: String = "",
        mana: Long = 873_000_000,
    ) = """{"name":"$name","created":"2018-05-01T10:00:00","post_count":10,"reputation":0,"balance":"1.000 HIVE",""" +
        """"hbd_balance":"0.000 HBD","vesting_shares":"1000.000000 VESTS","delegated_vesting_shares":"0.000000 VESTS",""" +
        """"received_vesting_shares":"0.000000 VESTS","vesting_withdraw_rate":"0.000000 VESTS","to_withdraw":0,"withdrawn":0,""" +
        """"voting_manabar":{"current_mana":"$mana","last_update_time":$NOW_S},""" +
        """"posting":{"weight_threshold":1,"account_auths":[],"key_auths":[]},"memo_key":"STM1",""" +
        """"json_metadata":${Json.encodeToString(json)},"posting_json_metadata":${Json.encodeToString(posting)}}"""

    fun profile(name: String, rep: Double = 64.7, followers: Int = 3, following: Int = 4) =
        """{"name":"$name","created":"2018-05-01T10:00:00","active":"2026-10-01T00:00:00","post_count":10,"reputation":$rep,""" +
            """"stats":{"followers":$followers,"following":$following},"metadata":{"profile":{"name":"Bridge $name"}}}"""

    /** A chain answering reads for [accounts] (name to posting metadata); [rpc] answers first when it returns non-null. */
    fun chain(
        accounts: Map<String, String> = mapOf("alice" to account("alice"), TestApp.USER to account(TestApp.USER, posting = "")),
        relationship: String = """{"follows":true,"ignores":false,"blacklists":false,"follows_muted":false,"follows_blacklists":false}""",
        rpc: suspend (Sent) -> HttpResult? = { null },
    ): suspend FakeTransport.(Sent) -> HttpResult = { req ->
        rpc(req) ?: when (req.method) {
            "condenser_api.get_accounts" -> {
                val names = req.params.jsonArray[0].jsonArray.map { it.jsonPrimitive.content }
                FakeTransport.result(req, names.mapNotNull { accounts[it] }.joinToString(",", "[", "]"))
            }
            "bridge.get_profile" -> FakeTransport.result(req, profile(req.params.jsonObject["account"]!!.jsonPrimitive.content))
            "bridge.get_profiles" -> {
                val names = req.params.jsonObject["accounts"]!!.jsonArray.map { it.jsonPrimitive.content }
                FakeTransport.result(req, names.filter { !it.startsWith("gone") }.joinToString(",", "[", "]") { profile(it, rep = 50.0) })
            }
            "rc_api.find_rc_accounts" -> FakeTransport.result(
                req, """{"rc_accounts":[{"account":"alice","rc_manabar":{"current_mana":"500","last_update_time":$NOW_S},"max_rc":"1000"}]}""",
            )
            "condenser_api.get_follow_count" -> FakeTransport.result(req, """{"account":"alice","follower_count":1234,"following_count":56}""")
            "bridge.get_relationship_between_accounts" -> FakeTransport.result(req, relationship)
            "bridge.get_account_posts" -> FakeTransport.result(req, "[]")
            "condenser_api.broadcast_transaction" -> FakeTransport.result(req, "null")
            else -> TestApp.chain(req) ?: HttpResult(500, "no fixture for ${req.method}")
        }
    }

    /** Ecency API: favourites-check false, Pro has "alice", everything else answers `ok`. */
    fun ecency(
        favorite: Boolean = false,
        failReport: Boolean = false,
        extra: (AuthHttpRequest) -> HttpResult? = { null },
    ): (AuthHttpRequest) -> HttpResult = { r ->
        extra(r) ?: when {
            r.url.endsWith("/private-api/pro-members") -> HttpResult(200, """{"members":["Alice","bob"],"count":2}""")
            r.url.endsWith("/private-api/favorites-check") -> HttpResult(200, favorite.toString())
            r.url.endsWith("/private-api/report") -> if (failReport) HttpResult(500, "{}") else HttpResult(200, "{}")
            else -> HttpResult(200, "{}")
        }
    }

    /** Signs [user] in with a posting key and an Ecency token, then starts the session. */
    fun TestScope.signIn(app: TestApp, user: String = TestApp.USER) {
        val vault = KeyVault(app.store)
        vault.save(VaultAccount(user, AuthType.POSTING_KEY, postingKey = GoldenVectors.WIF, accessToken = "access-$user"))
        vault.setCurrentUsername(user)
        app.env.session.start()
        testScheduler.advanceUntilIdle()
    }

    fun Sent.ops(): String = params.jsonArray.single().jsonObject["operations"].toString()

    fun body(r: AuthHttpRequest) = Json.parseToJsonElement(r.body ?: "{}").jsonObject
}

class ProfileModelTest {
    private fun TestScope.app(
        relationship: String = """{"follows":true,"ignores":false,"blacklists":false,"follows_muted":false,"follows_blacklists":false}""",
        rpc: suspend (Sent) -> HttpResult? = { null },
        ecency: (AuthHttpRequest) -> HttpResult = ProfileFixtures.ecency(),
    ): TestApp {
        val app = TestApp(this, handler = ProfileFixtures.chain(relationship = relationship, rpc = rpc))
        app.authBackend.privateApi = ecency
        // the app starts the session at launch; models wait for it before they know the observer
        app.env.session.start()
        testScheduler.advanceUntilIdle()
        return app
    }

    /** #3704: iOS pull to refresh waits for this, so its spinner stays until the profile was read again. */
    @Test
    fun refreshAndWaitEndsWhenTheProfileWasReadAgain() = runTest {
        var gate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
        val app = app(rpc = { req -> if (req.method == "bridge.get_profile") gate?.await(); null })
        val m = app.env.profileModel("alice", "")
        m.start()
        testScheduler.advanceUntilIdle()
        gate = kotlinx.coroutines.CompletableDeferred()
        var done = false
        val wait = launch { m.refreshAndWait(); done = true }
        repeat(10) { testScheduler.runCurrent() }
        assertFalse(done, "still reading")
        gate!!.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertTrue(done)
        wait.cancel()
        m.close()
    }

    @Test
    fun headerShowsWhatRnShows() = runTest {
        val app = app()
        with(ProfileFixtures) { signIn(app) }
        val model = app.env.profileModel("alice", "")
        model.start()
        testScheduler.advanceUntilIdle()
        val s = model.current
        val h = assertNotNull(s.header)
        assertEquals("Alice A", h.displayName)
        assertEquals("Hive dev", h.about)
        assertEquals("Berlin", h.location)
        assertEquals("https://alice.example", h.websiteUrl)
        assertEquals(CalendarDate(2018, 5, 1), h.joined)
        assertEquals(64, h.reputation)
        assertEquals("1.2K", h.followersText)
        assertEquals("56", h.followingText)
        assertEquals("87.3", h.votingPower)
        assertEquals(11, h.votingPowerHours)
        assertEquals("Voting power: 87.3% • Full in 11 hours", h.votingPowerText)
        assertEquals("50.0", h.resourceCredits)
        assertEquals(42, h.resourceCreditsHours)
        assertEquals("my-post", h.pinned)
        assertTrue(h.coverUrl.startsWith(TestApp.PROXY + "/"))
        // #3754: asked by height for the 160 dp header at 3x (the sides are cropped), never squeezed into 640 x 320
        assertTrue(h.coverUrl.endsWith("?format=match&mode=fit&height=480"), h.coverUrl)
        assertEquals("${TestApp.PROXY}/u/alice/avatar/large", h.avatarUrl)
        assertTrue(s.isFollowing)
        assertFalse(s.isMuted)
        assertTrue(s.isPro, "Pro is case-insensitive")
        assertFalse(s.isOwn)
        assertTrue(s.showsActions)
        assertEquals(listOf(ProfileTab.BLOG, ProfileTab.POSTS, ProfileTab.WAVES, ProfileTab.COMMENTS, ProfileTab.RECAP), s.tabs)
        assertEquals("ADD TO FAVOURITES", s.menuLabel(ProfileMenuItem.FAVORITE))
        // the favourite check carries the observer's code and the target
        val check = app.authBackend.sent.single { it.url.endsWith("favorites-check") }
        assertEquals("alice", ProfileFixtures.body(check)["account"]!!.jsonPrimitive.content)
        assertEquals("access-${TestApp.USER}", ProfileFixtures.body(check)["code"]!!.jsonPrimitive.content)
        model.close()
    }

    @Test
    fun ownProfileHasOwnTabsAndNoRelationshipCall() = runTest {
        val app = app()
        with(ProfileFixtures) { signIn(app) }
        val model = app.env.profileModel(TestApp.USER, "")
        model.start()
        testScheduler.advanceUntilIdle()
        assertTrue(model.current.isOwn)
        assertFalse(model.current.showsActions)
        assertEquals(emptyList(), model.current.menu)
        assertEquals(listOf(ProfileTab.BLOG, ProfileTab.POSTS, ProfileTab.WAVES, ProfileTab.REPLIES, ProfileTab.RECAP), model.current.tabs)
        assertFalse("bridge.get_relationship_between_accounts" in app.transport.methods())
        assertTrue(app.authBackend.sent.none { it.url.endsWith("favorites-check") })
        // no profile in posting metadata: the username stands in
        assertEquals(TestApp.USER, model.current.header!!.displayName)
        model.close()
    }

    @Test
    fun profileOpenedBeforeTheSessionWasReadWaitsForTheObserver() = runTest {
        val app = TestApp(this, handler = ProfileFixtures.chain())
        app.authBackend.privateApi = ProfileFixtures.ecency()
        val vault = KeyVault(app.store)
        vault.save(VaultAccount(TestApp.USER, AuthType.POSTING_KEY, postingKey = GoldenVectors.WIF, accessToken = "access-${TestApp.USER}"))
        vault.setCurrentUsername(TestApp.USER)
        // restored after process death: the screen comes back before the vault was read
        val own = app.env.profileModel(TestApp.USER, "")
        val other = app.env.profileModel("alice", "")
        own.start()
        other.start()
        testScheduler.advanceUntilIdle()
        assertNull(own.current.header, "nothing loads before the session")
        app.env.session.start()
        testScheduler.advanceUntilIdle()
        assertTrue(own.current.isOwn)
        assertEquals(listOf(ProfileTab.REPLIES, ProfileTab.RECAP), own.current.tabs.takeLast(2))
        assertTrue(other.current.showsActions)
        assertTrue(other.current.isFollowing)
        own.close()
        other.close()
    }

    @Test
    fun ownProfileNeverBroadcastsFollowOrMute() = runTest {
        val app = app()
        with(ProfileFixtures) { signIn(app) }
        val model = app.env.profileModel(TestApp.USER, "")
        model.start()
        testScheduler.advanceUntilIdle()
        model.toggleFollow()
        model.toggleMute()
        model.toggleFavorite()
        model.report()
        testScheduler.advanceUntilIdle()
        assertTrue(app.broadcasts().isEmpty(), "nobody follows or mutes themselves")
        assertTrue(app.authBackend.sent.none { it.url.contains("favorites-add") || it.url.endsWith("/report") })
        assertFalse(model.current.isFollowing)
        assertFalse(model.current.isMuted)
        model.close()
    }

    @Test
    fun aFollowResultAfterAnAccountSwitchIsDropped() = runTest {
        val gate = CompletableDeferred<Unit>()
        val other = "spike-other"
        val app = TestApp(this, handler = ProfileFixtures.chain(
            accounts = mapOf(
                "alice" to ProfileFixtures.account("alice"),
                TestApp.USER to ProfileFixtures.account(TestApp.USER),
                other to ProfileFixtures.account(other),
            ),
            rpc = { req ->
                when (req.method) {
                    "condenser_api.broadcast_transaction" -> { gate.await(); null }
                    // the first account follows alice; for the second the node gives no answer, so only the
                    // reset on the account change keeps the first account's "following" from showing
                    "bridge.get_relationship_between_accounts" ->
                        if (req.params.jsonArray[0].jsonPrimitive.content == TestApp.USER) FakeTransport.result(req, """{"follows":true,"ignores":false}""")
                        else HttpResult(500, "down")
                    else -> null
                }
            },
        ))
        app.authBackend.privateApi = ProfileFixtures.ecency()
        val vault = KeyVault(app.store)
        vault.save(VaultAccount(other, AuthType.POSTING_KEY, postingKey = GoldenVectors.WIF, accessToken = "access-$other"))
        with(ProfileFixtures) { signIn(app) }
        val model = app.env.profileModel("alice", "")
        model.start()
        testScheduler.advanceUntilIdle()
        assertTrue(model.current.isFollowing, "first account follows")

        model.toggleFollow() // unfollow as the first account, held at the node
        // runCurrent, not advanceUntilIdle: virtual time must not run into the node timeout while the gate holds
        testScheduler.runCurrent()
        assertTrue(model.current.busy, "held at the node")
        val switching = launch { app.env.session.switchTo(other) }
        repeat(20) { testScheduler.runCurrent() }
        assertTrue(switching.isCompleted, "switched")
        assertEquals(other, app.env.session.current.username)
        assertFalse(model.current.isFollowing, "the first account's relation is not shown to the second")
        assertFalse(model.current.busy, "the first account's action does not block the second")
        app.env.ui.clear()
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()
        // the first account's result arrives now: it changes nothing here and says nothing
        assertFalse(model.current.isFollowing)
        assertFalse(model.current.busy)
        assertNull(app.env.ui.current.toast)
        assertNull(model.current.alert)
        // and the second account can act
        model.toggleFollow()
        testScheduler.advanceUntilIdle()
        assertTrue(model.current.isFollowing, "second account followed: ${model.current.alert} ${app.env.session.current.username}")
        assertEquals(2, app.broadcasts().size)
        model.close()
    }

    /**
     * #3783, RN customTabsReducer `profileTabs` and customiseFiltersModal (pageType `profile`): another account's tabs
     * are the reader's choice of RN's six, at least 3, in the order chosen; RN DEFAULT_PROFILE_FILTERS until then.
     */
    @Test
    fun profileTabsKeepTheChoiceOfAtLeastThreeInItsOrder() = runTest {
        val prefs = app().env.prefs
        assertEquals(listOf(ProfileTab.BLOG, ProfileTab.POSTS, ProfileTab.WAVES, ProfileTab.COMMENTS, ProfileTab.RECAP), ProfileTabs.saved(prefs))
        assertEquals(ProfileTabs.TOO_FEW, ProfileTabs.save(prefs, listOf(ProfileTab.BLOG, ProfileTab.WALLET)))
        assertEquals(ProfileTab.defaults(false), ProfileTabs.saved(prefs), "a refused choice keeps the saved one")
        assertEquals(ProfileTabs.TOO_FEW, ProfileTabs.save(prefs, listOf(ProfileTab.BLOG, ProfileTab.BLOG, ProfileTab.WALLET)), "a tab counts once")
        assertNull(ProfileTabs.save(prefs, listOf(ProfileTab.WALLET, ProfileTab.BLOG, ProfileTab.REPLIES)))
        assertEquals(listOf(ProfileTab.WALLET, ProfileTab.BLOG, ProfileTab.REPLIES), ProfileTabs.saved(prefs))
        assertEquals("wallet,blog,replies", prefs.getString("customTabs.profileTabs"), "RN's key and values")
        // what cannot be read falls back to the defaults
        prefs.putString("customTabs.profileTabs", "wallet,nonsense,blog")
        assertEquals(ProfileTab.defaults(false), ProfileTabs.saved(prefs))
    }

    /** #3811: a list saved before the Recap tab existed gets it once, at the end; a later choice without it stands. */
    @Test
    fun aListSavedBeforeTheRecapTabGetsItOnce() = runTest {
        val prefs = app().env.prefs
        prefs.putString(ProfileTabs.PREFS_KEY, "wallet,blog,replies")
        assertEquals(listOf(ProfileTab.WALLET, ProfileTab.BLOG, ProfileTab.REPLIES, ProfileTab.RECAP), ProfileTabs.saved(prefs))
        assertEquals("wallet,blog,replies,recap", prefs.getString(ProfileTabs.PREFS_KEY), "added once, saved")
        // the reader takes it off again: it stays off
        assertNull(ProfileTabs.save(prefs, listOf(ProfileTab.WALLET, ProfileTab.BLOG, ProfileTab.REPLIES)))
        assertEquals(listOf(ProfileTab.WALLET, ProfileTab.BLOG, ProfileTab.REPLIES), ProfileTabs.saved(prefs))
        // a list that already has it is left as it is
        prefs.putString(ProfileTabs.PREFS_KEY, "recap,blog,posts")
        assertEquals(listOf(ProfileTab.RECAP, ProfileTab.BLOG, ProfileTab.POSTS), ProfileTabs.saved(prefs))
    }

    /** Prefs whose writes stop after [allowed] (the app killed between two writes). */
    private class Dying(private val inner: Prefs, private val allowed: Int) : Prefs by inner {
        private var writes = 0

        override fun putString(key: String, value: String?) {
            if (++writes > allowed) throw IllegalStateException("killed")
            inner.putString(key, value)
        }
    }

    @Test
    fun theRecapTabSurvivesTheAppKilledBetweenTwoWrites() = runTest {
        val prefs = app().env.prefs
        // killed while the tab is offered: offered again at the next launch
        prefs.putString(ProfileTabs.PREFS_KEY, "wallet,blog,replies")
        runCatching { ProfileTabs.saved(Dying(prefs, 1)) }
        assertTrue(ProfileTab.RECAP in ProfileTabs.saved(prefs), "the offer was not lost")
        // killed while a list without it is saved (before any offer): the save is kept whole or lost whole, never
        // kept with the tab put back on
        prefs.putString(ProfileTabs.RECAP_ADDED_KEY, null)
        prefs.putString(ProfileTabs.PREFS_KEY, "wallet,blog,replies,recap")
        runCatching { ProfileTabs.save(Dying(prefs, 1), listOf(ProfileTab.WALLET, ProfileTab.BLOG, ProfileTab.POSTS)) }
        assertNotEquals(listOf(ProfileTab.WALLET, ProfileTab.BLOG, ProfileTab.POSTS, ProfileTab.RECAP), ProfileTabs.saved(prefs), "a removal is never undone")
    }

    @Test
    fun anotherAccountsProfileShowsTheChosenTabsAndTheOwnKeepsItsOwn() = runTest {
        val app = app()
        with(ProfileFixtures) { signIn(app) }
        ProfileTabs.save(app.env.prefs, listOf(ProfileTab.BLOG, ProfileTab.WALLET, ProfileTab.COMMENTS))
        val other = app.env.profileModel("alice", "")
        val own = app.env.profileModel(TestApp.USER, "")
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(ProfileTab.BLOG, ProfileTab.WALLET, ProfileTab.COMMENTS), other.current.tabs)
        assertTrue(other.current.canCustomiseTabs)
        assertEquals(ProfileTab.defaults(true), own.current.tabs, "the own profile ignores the choice")
        assertFalse(own.current.canCustomiseTabs, "the own wallet is the app's Wallet tab")
        other.close()
        own.close()
    }

    /**
     * Review (#3783): while the session is still read (a cold start link) the observer is unknown, so no profile offers
     * the "+" yet (before: the own profile showed it, and a tap asked a signed in reader to log in).
     */
    @Test
    fun theCustomiseButtonWaitsForTheSession() = runTest {
        val app = TestApp(this, handler = ProfileFixtures.chain())
        val vault = KeyVault(app.store)
        vault.save(VaultAccount(TestApp.USER, AuthType.POSTING_KEY, postingKey = GoldenVectors.WIF, accessToken = "access"))
        vault.setCurrentUsername(TestApp.USER)
        val own = app.env.profileModel(TestApp.USER, "")
        val other = app.env.profileModel("alice", "")
        assertFalse(own.current.canCustomiseTabs, "the own profile before the session was read")
        assertFalse(other.current.canCustomiseTabs, "another profile before the session was read")
        assertNull(other.customiseTabs(listOf(ProfileTab.WALLET, ProfileTab.BLOG, ProfileTab.POSTS)))
        assertNull(app.env.prefs.getString(ProfileTabs.PREFS_KEY), "nothing saved before the session was read")
        app.env.session.start()
        testScheduler.advanceUntilIdle()
        assertFalse(own.current.canCustomiseTabs)
        assertTrue(other.current.canCustomiseTabs)
        own.close()
        other.close()
    }

    /**
     * Review (#3783): pull to refresh on the Wallet tab reads the wallet again, and iOS's spinner waits for it (before:
     * only the header was read; the tab kept its own model).
     */
    @Test
    fun aRefreshOnTheWalletTabReadsTheWalletAgain() = runTest {
        var balance = "1.000"
        // once armed, the second read of alice's account (the header's comes first, then the wallet's) waits for the gate
        var armed = false
        var reads = 0
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val app = app(rpc = { req ->
            if (req.method == "condenser_api.get_accounts" && req.params.toString().contains("\"alice\"")) {
                if (armed && ++reads == 2) gate.await()
                FakeTransport.result(req, "[" + ProfileFixtures.account("alice").replace("\"1.000 HIVE\"", "\"$balance HIVE\"") + "]")
            } else null
        })
        val model = app.env.profileModel("alice", "wallet")
        model.start()
        val wallet = model.wallet()
        assertSame(wallet, model.wallet(), "one wallet per profile")
        val watching = wallet.watch {}
        wallet.start()
        testScheduler.advanceUntilIdle()
        assertEquals(ProfileTab.WALLET, model.current.tab)
        fun hive() = wallet.current.lines.first().value
        assertTrue(hive().startsWith("1"), hive())
        balance = "2.000"
        armed = true
        val done = async { model.refreshAndWait() }
        // no time passes: a held read would otherwise time out and go to the next node
        testScheduler.runCurrent()
        assertEquals(2, reads, "the wallet is read again")
        assertFalse(done.isCompleted, "the spinner waits for the wallet")
        assertFalse(wallet.current.loading, "the wallet on screen stays while it is read again")
        gate.complete(Unit)
        testScheduler.runCurrent()
        assertTrue(done.isCompleted)
        assertTrue(hive().startsWith("2"), hive())
        model.close()
        assertTrue(watching.isClosed, "the wallet is closed with the profile")
    }

    /**
     * Review (#3783): the Wallet tab shown again (the reader went to another tab and back) reads the wallet again, as a
     * new tab did before the profile owned it, with the figures on screen kept meanwhile.
     */
    @Test
    fun theWalletTabShownAgainReadsTheWalletAgain() = runTest {
        var balance = "1.000"
        var reads = 0
        val app = app(rpc = { req ->
            if (req.method == "condenser_api.get_accounts" && req.params.toString().contains("\"alice\"")) {
                reads++
                FakeTransport.result(req, "[" + ProfileFixtures.account("alice").replace("\"1.000 HIVE\"", "\"$balance HIVE\"") + "]")
            } else null
        })
        val model = app.env.profileModel("alice", "wallet")
        val wallet = model.wallet()
        wallet.start()
        testScheduler.advanceUntilIdle()
        assertTrue(wallet.current.lines.first().value.startsWith("1"))
        balance = "2.000"
        val before = reads
        wallet.start()
        assertFalse(wallet.current.loading, "the figures stay on screen while they are read again")
        testScheduler.advanceUntilIdle()
        assertEquals(before + 1, reads)
        assertTrue(wallet.current.lines.first().value.startsWith("2"), wallet.current.lines.first().value)
        model.close()
    }

    /** The sheet's Apply on a profile: the tabs change at once, the shown tab stays shown, the next profile follows. */
    @Test
    fun customisingTheTabsAppliesToThisProfileAndTheNext() = runTest {
        val app = app()
        with(ProfileFixtures) { signIn(app) }
        val model = app.env.profileModel("alice", "")
        testScheduler.advanceUntilIdle()
        model.selectTab(1)
        assertEquals(ProfileTab.POSTS, model.current.tab)
        assertNull(model.customiseTabs(listOf(ProfileTab.WALLET, ProfileTab.BLOG, ProfileTab.POSTS)))
        assertEquals(listOf(ProfileTab.WALLET, ProfileTab.BLOG, ProfileTab.POSTS), model.current.tabs)
        assertEquals(ProfileTab.POSTS, model.current.tab, "the shown tab stays shown")
        assertEquals(ProfileTabs.TOO_FEW, model.customiseTabs(listOf(ProfileTab.WALLET)))
        assertEquals(listOf(ProfileTab.WALLET, ProfileTab.BLOG, ProfileTab.POSTS), model.current.tabs, "refused: nothing changes")
        // a shown tab taken away: the first one shows
        assertNull(model.customiseTabs(listOf(ProfileTab.COMMENTS, ProfileTab.WAVES, ProfileTab.BLOG)))
        assertEquals(ProfileTab.COMMENTS, model.current.tab)
        val next = app.env.profileModel("bob", "")
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(ProfileTab.COMMENTS, ProfileTab.WAVES, ProfileTab.BLOG), next.current.tabs)
        // the own profile is never customised
        val own = app.env.profileModel(TestApp.USER, "")
        testScheduler.advanceUntilIdle()
        val chosen = app.env.prefs.getString(ProfileTabs.PREFS_KEY)
        own.customiseTabs(listOf(ProfileTab.WALLET, ProfileTab.BLOG, ProfileTab.POSTS))
        testScheduler.advanceUntilIdle()
        assertEquals(ProfileTab.defaults(true), own.current.tabs)
        // review: nothing is saved from the own profile, so the other profiles keep the reader's choice
        assertEquals(chosen, app.env.prefs.getString(ProfileTabs.PREFS_KEY))
        assertEquals(listOf(ProfileTab.COMMENTS, ProfileTab.WAVES, ProfileTab.BLOG), next.current.tabs)
        model.close()
        next.close()
        own.close()
    }

    /** Review (#3783): a choice reaches every open profile (one below on the stack, the other pane), not only the next. */
    @Test
    fun aChoiceReachesTheOtherOpenProfiles() = runTest {
        val app = app()
        with(ProfileFixtures) { signIn(app) }
        val alice = app.env.profileModel("alice", "")
        val bob = app.env.profileModel("bob", "")
        val own = app.env.profileModel(TestApp.USER, "")
        testScheduler.advanceUntilIdle()
        bob.selectTab(1)
        assertNull(alice.customiseTabs(listOf(ProfileTab.WALLET, ProfileTab.POSTS, ProfileTab.BLOG)))
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(ProfileTab.WALLET, ProfileTab.POSTS, ProfileTab.BLOG), bob.current.tabs)
        assertEquals(ProfileTab.POSTS, bob.current.tab, "its shown tab stays shown")
        assertEquals(ProfileTab.defaults(true), own.current.tabs)
        listOf(alice, bob, own).forEach { it.close() }
    }

    /**
     * Review (#3783): a link's tab is for that visit only. The saved choice never takes it in, and once the reader chose
     * on that profile, a session change does not bring it back.
     */
    @Test
    fun aLinksTabIsForTheVisitAndGoesOnceTheReaderChose() = runTest {
        val app = app()
        with(ProfileFixtures) { signIn(app) }
        val model = app.env.profileModel("alice", "wallet")
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(ProfileTab.BLOG, ProfileTab.POSTS, ProfileTab.WAVES, ProfileTab.WALLET, ProfileTab.RECAP), model.current.tabs)
        assertEquals(ProfileTab.defaults(false), ProfileTabs.saved(app.env.prefs), "the link's tab is not the reader's choice")
        assertNull(model.customiseTabs(listOf(ProfileTab.BLOG, ProfileTab.POSTS, ProfileTab.COMMENTS)))
        app.env.session.signOut()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(ProfileTab.BLOG, ProfileTab.POSTS, ProfileTab.COMMENTS), model.current.tabs, "the link's Wallet stays gone")
        model.close()
    }

    /** A link's section on another account's profile reads the chosen tabs: selected when there, else in the last one's place. */
    @Test
    fun aLinksSectionSelectsOrReplacesAmongTheChosenTabs() {
        val chosen = listOf(ProfileTab.BLOG, ProfileTab.WALLET, ProfileTab.COMMENTS)
        assertEquals(chosen to 1, ProfileTab.forSection(false, "wallet", chosen))
        assertEquals(chosen to 1, ProfileTab.forSection(false, "points", chosen))
        assertEquals(listOf(ProfileTab.BLOG, ProfileTab.WALLET, ProfileTab.REPLIES) to 2, ProfileTab.forSection(false, "replies", chosen))
        assertEquals(ProfileTab.defaults(true) to 0, ProfileTab.forSection(true, "", chosen), "the own profile ignores the choice")
    }

    @Test
    fun deepLinkSectionSelectsOrReplacesTheLastTab() {
        assertEquals(ProfileTab.defaults(false) to 3, ProfileTab.forSection(false, "comments"))
        assertEquals(listOf(ProfileTab.BLOG, ProfileTab.POSTS, ProfileTab.WAVES, ProfileTab.WALLET, ProfileTab.RECAP) to 3, ProfileTab.forSection(false, "wallet"))
        assertEquals(listOf(ProfileTab.BLOG, ProfileTab.POSTS, ProfileTab.WAVES, ProfileTab.WALLET, ProfileTab.RECAP) to 3, ProfileTab.forSection(true, "points"))
        assertEquals(listOf(ProfileTab.BLOG, ProfileTab.POSTS, ProfileTab.WAVES, ProfileTab.COMMENTS, ProfileTab.RECAP) to 3, ProfileTab.forSection(true, "comments"))
        assertEquals(ProfileTab.defaults(true) to 1, ProfileTab.forSection(true, "posts"))
        assertEquals(ProfileTab.defaults(true) to 0, ProfileTab.forSection(true, "nonsense"))
    }

    @Test
    fun signedOutSeesNoActionsAndNoPrivateCalls() = runTest {
        val app = app()
        val model = app.env.profileModel("alice", "")
        model.start()
        testScheduler.advanceUntilIdle()
        assertNotNull(model.current.header)
        assertFalse(model.current.showsActions)
        model.toggleFollow()
        testScheduler.advanceUntilIdle()
        assertTrue(app.broadcasts().isEmpty())
        assertTrue(app.authBackend.sent.none { it.url.contains("favorites") })
        model.close()
    }

    @Test
    fun unfollowAndFollowBroadcastTheSdkOperations() = runTest {
        val app = app()
        with(ProfileFixtures) { signIn(app) }
        val model = app.env.profileModel("alice", "")
        model.start()
        testScheduler.advanceUntilIdle()
        assertTrue(model.current.isFollowing)
        assertEquals("Unfollow", model.current.followLabel)

        model.toggleFollow()
        testScheduler.advanceUntilIdle()
        assertFalse(model.current.busy)
        assertFalse(model.current.isFollowing)
        with(ProfileFixtures) {
            assertEquals(
                """[["custom_json",{"required_auths":[],"required_posting_auths":["spike-voter"],"id":"follow","json":"[\"follow\",{\"follower\":\"spike-voter\",\"following\":\"alice\",\"what\":[]}]"}]]""",
                app.broadcasts().last().ops(),
            )
        }
        assertEquals("Unfollow success!", app.env.ui.current.toast?.text)
        app.env.ui.clear()

        model.toggleFollow()
        testScheduler.advanceUntilIdle()
        assertTrue(model.current.isFollowing)
        with(ProfileFixtures) {
            assertTrue(app.broadcasts().last().ops().contains("""\"what\":[\"blog\"]"""))
        }
        model.close()
    }

    @Test
    fun muteReplacesFollowAndUnmuteClearsIt() = runTest {
        val app = app()
        with(ProfileFixtures) { signIn(app) }
        val model = app.env.profileModel("alice", "")
        model.start()
        testScheduler.advanceUntilIdle()
        model.toggleMute()
        testScheduler.advanceUntilIdle()
        assertTrue(model.current.isMuted)
        assertFalse(model.current.isFollowing, "an ignore replaces the blog follow on chain")
        assertEquals("UNMUTE / UNBLOCK", model.current.menuLabel(ProfileMenuItem.MUTE))
        with(ProfileFixtures) { assertTrue(app.broadcasts().last().ops().contains("""\"what\":[\"ignore\"]""")) }

        app.env.ui.clear()
        model.toggleMute()
        testScheduler.advanceUntilIdle()
        assertFalse(model.current.isMuted)
        with(ProfileFixtures) { assertTrue(app.broadcasts().last().ops().contains("""\"what\":[]""")) }
        assertEquals("Unmute success!", app.env.ui.current.toast?.text ?: "")

        // following a muted account clears the mute
        model.toggleMute()
        testScheduler.advanceUntilIdle()
        model.toggleFollow()
        testScheduler.advanceUntilIdle()
        assertTrue(model.current.isFollowing)
        assertFalse(model.current.isMuted)
        model.close()
    }

    /** The follow state the operation sets. */
    private fun Sent.what(): List<String> =
        Json.parseToJsonElement(with(ProfileFixtures) { ops() }).jsonArray.single().jsonArray[1].jsonObject["json"]!!.jsonPrimitive.content
            .let { Json.parseToJsonElement(it) }.jsonArray[1].jsonObject["what"]!!.jsonArray.map { it.jsonPrimitive.content }

    /** Taking a follow or a mute back leaves the other one, which another device may have set since the profile was read. */
    @Test
    fun anUnfollowLeavesAMuteAndAnUnmuteLeavesAFollow() = runTest {
        var follows = true
        val app = app(rpc = { req ->
            if (req.method == "bridge.get_relationship_between_accounts") FakeTransport.result(req, """{"follows":$follows,"ignores":${!follows}}""") else null
        })
        with(ProfileFixtures) { signIn(app) }
        fun TestScope.opened() = app.env.profileModel("alice", "").also { it.start(); testScheduler.advanceUntilIdle() }

        val followed = opened()
        assertTrue(followed.current.isFollowing)
        follows = false // muted on the website meanwhile
        followed.toggleFollow()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("ignore"), app.broadcasts().last().what())
        assertFalse(followed.current.isFollowing)
        assertTrue(followed.current.isMuted)
        assertTrue("alice" in app.env.mutedAuthors)
        followed.close()

        app.monotonic += 60_000
        val muted = opened()
        assertTrue(muted.current.isMuted)
        follows = true // followed on the website meanwhile
        muted.toggleMute()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("blog"), app.broadcasts().last().what())
        assertTrue(muted.current.isFollowing)
        assertFalse(muted.current.isMuted)
        muted.close()
    }

    /** The two that depend on the relation send nothing while it cannot be read; a follow and a mute need no answer. */
    @Test
    fun anUnfollowWithoutAnAnswerSendsNothing() = runTest {
        var down = false
        val app = app(rpc = { req -> if (down && req.method == "bridge.get_relationship_between_accounts") HttpResult(503, "down") else null })
        with(ProfileFixtures) { signIn(app) }
        val model = app.env.profileModel("alice", "")
        model.start()
        testScheduler.advanceUntilIdle()
        down = true
        model.toggleFollow()
        testScheduler.advanceUntilIdle()
        assertTrue(app.broadcasts().isEmpty())
        assertNotNull(model.current.alert)
        assertTrue(model.current.isFollowing, "as it was")
        assertFalse(model.current.busy)
        model.toggleMute()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("ignore"), app.broadcasts().single().what())
        model.close()
    }

    /** An empty answer says nothing of a mute: the unfollow does not take it back. */
    @Test
    fun anUnfollowNeedsAnAnswerThatSaysSomething() = runTest {
        var empty = false
        val app = app(rpc = { req -> if (empty && req.method == "bridge.get_relationship_between_accounts") FakeTransport.result(req, "null") else null })
        with(ProfileFixtures) { signIn(app) }
        val model = app.env.profileModel("alice", "")
        model.start()
        testScheduler.advanceUntilIdle()
        empty = true
        model.toggleFollow()
        testScheduler.advanceUntilIdle()
        assertTrue(app.broadcasts().isEmpty())
        assertNotNull(model.current.alert)
        model.close()
    }

    /** From a post's menu and on the profile, at the same moment: one goes after the other, so the mute stays. */
    @Test
    fun aMuteAndAnUnfollowAtOnceKeepTheMute() = runTest {
        val app = app()
        with(ProfileFixtures) { signIn(app) }
        val model = app.env.profileModel("alice", "")
        model.start()
        testScheduler.advanceUntilIdle()
        assertTrue(model.current.isFollowing)
        app.env.postActions.select(PostMenuItem.MUTE, com.ecency.core.api.model.Post("alice", "one"))
        model.toggleFollow()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(listOf("ignore"), listOf("ignore")), app.broadcasts().map { it.what() })
        assertTrue(model.current.isMuted)
        assertTrue("alice" in app.env.mutedAuthors)
        model.close()
    }

    /** A signature handed to another app may never be answered: the next change waits for it, but not for ever. */
    @Test
    fun aChangeWithoutAnAnswerHoldsTheNextOneBackForSomeSecondsOnly() = runTest {
        val relations = app().env.relations
        val silent = launch { relations.inTurn("bob", "alice") { kotlinx.coroutines.awaitCancellation() } }
        val order = mutableListOf<String>()
        launch { relations.inTurn("bob", "alice") { order += "second" } }
        launch { relations.inTurn("bob", "alice") { order += "third" } }
        launch { relations.inTurn("bob", "carol") { order += "another account" } }
        testScheduler.advanceTimeBy(14_999)
        assertEquals(listOf("another account"), order)
        testScheduler.advanceTimeBy(10)
        assertEquals(listOf("another account", "second", "third"), order)
        silent.cancel()
    }

    /** Muted from a post's menu a moment ago: the node still says "followed", the profile does not, and an unmute follows nobody. */
    @Test
    fun aRelationJustChangedHereIsNotTakenFromANodeThatIsBehind() = runTest {
        val app = app()
        with(ProfileFixtures) { signIn(app) }
        app.env.postActions.select(PostMenuItem.MUTE, com.ecency.core.api.model.Post("alice", "one"))
        testScheduler.advanceUntilIdle()
        val model = app.env.profileModel("alice", "")
        model.start()
        testScheduler.advanceUntilIdle()
        assertTrue(model.current.isMuted)
        assertFalse(model.current.isFollowing)
        app.monotonic += 14_999
        model.toggleMute()
        testScheduler.advanceUntilIdle()
        assertEquals(emptyList(), app.broadcasts().last().what())
        // later the node's answer counts again
        app.monotonic += 15_000
        model.refresh()
        testScheduler.advanceUntilIdle()
        assertTrue(model.current.isFollowing)
        model.close()
    }

    @Test
    fun muteAndUnmuteFromTheProfileUpdateTheSharedIgnoreListAndOpenFeeds() = runTest {
        val app = app(rpc = { req ->
            if (req.method == "bridge.get_ranked_posts") {
                FakeTransport.result(req, "[${com.ecency.core.api.Fixtures.entry("alice", "one")},${com.ecency.core.api.Fixtures.entry("bob", "two")}]")
            } else null
        })
        with(ProfileFixtures) { signIn(app) }
        val feed = app.env.feedModel(FeedSource.Ranked(RankedSort.TRENDING))
        feed.start()
        val model = app.env.profileModel("alice", "")
        model.start()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("alice", "bob"), feed.current.items.map { it.author })

        model.toggleMute()
        testScheduler.advanceUntilIdle()
        // the set the feeds, promoted entries and the post menu share, and the open feed drops the author at once
        assertTrue("alice" in app.env.mutedAuthors)
        assertEquals(listOf("bob"), feed.current.items.map { it.author })
        // a reload keeps filtering
        feed.refresh()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("bob"), feed.current.items.map { it.author })

        model.toggleMute()
        testScheduler.advanceUntilIdle()
        assertFalse("alice" in app.env.mutedAuthors)
        feed.refresh()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("alice", "bob"), feed.current.items.map { it.author }, "unmuted: back after a reload, as RN")

        // following a muted account takes it off the list too (one \"what\" per pair on chain)
        model.toggleMute()
        testScheduler.advanceUntilIdle()
        assertTrue("alice" in app.env.mutedAuthors)
        model.toggleFollow()
        testScheduler.advanceUntilIdle()
        assertFalse("alice" in app.env.mutedAuthors)
        feed.close()
        model.close()
    }

    /** Leaving the profile right after a tap: what was asked still happens and is said, wherever the user is by then. */
    @Test
    fun whatWasAskedOnAProfileIsFinishedWhenTheProfileIsLeftAtOnce() = runTest {
        val app = app()
        with(ProfileFixtures) { signIn(app) }
        fun TestScope.leave(action: (ProfileModel) -> Unit): String? {
            val model = app.env.profileModel("alice", "")
            model.start()
            testScheduler.advanceUntilIdle()
            app.env.ui.clear()
            action(model)
            model.close()
            testScheduler.advanceUntilIdle()
            return app.env.ui.current.toast?.text
        }
        assertEquals("Mute success!", leave { it.toggleMute() })
        with(ProfileFixtures) { assertTrue(app.broadcasts().single().ops().contains("""\"what\":[\"ignore\"]""")) }
        assertTrue("alice" in app.env.mutedAuthors, "open lists drop the author")
        app.monotonic += 60_000 // the node says "followed" by then
        assertEquals("Unfollow success!", leave { it.toggleFollow() })
        assertEquals(2, app.broadcasts().size)
        assertEquals("Success!", leave { it.toggleFavorite() })
        // a report that went through mutes the account, also behind a closed profile
        app.env.setAuthorMuted("alice", false)
        leave { it.report() }
        assertEquals(1, app.authBackend.sent.count { it.url.endsWith("/private-api/report") })
        assertEquals(3, app.broadcasts().size)
        assertTrue("alice" in app.env.mutedAuthors)
    }

    @Test
    fun aFollowThatFailsBehindAClosedProfileSaysSo() = runTest {
        val app = app(rpc = { req ->
            if (req.method == "condenser_api.broadcast_transaction") FakeTransport.error(req, -32000, "Assert Exception:has_bandwidth: rejected: out of bandwidth") else null
        })
        with(ProfileFixtures) { signIn(app) }
        val model = app.env.profileModel("alice", "")
        model.start()
        testScheduler.advanceUntilIdle()
        model.toggleFollow()
        model.close()
        testScheduler.advanceUntilIdle()
        assertTrue(app.env.ui.current.toast?.text.orEmpty().startsWith("Fail!"), "${app.env.ui.current.toast?.text}")
    }

    /** The mute of a report belongs to the account that reported: another one signed in by then mutes nobody. */
    @Test
    fun aReportOfOneAccountMutesNobodyForAnother() = runTest {
        val gate = CompletableDeferred<Unit>()
        val other = "spike-other"
        val app = app()
        app.authBackend.gate = { r -> if (r.url.endsWith("/private-api/report")) gate.await() }
        KeyVault(app.store).save(VaultAccount(other, AuthType.POSTING_KEY, postingKey = GoldenVectors.WIF, accessToken = "access-$other"))
        with(ProfileFixtures) { signIn(app) }
        val model = app.env.profileModel("alice", "")
        model.start()
        testScheduler.advanceUntilIdle()
        model.report()
        repeat(20) { testScheduler.runCurrent() }
        val switching = launch { app.env.session.switchTo(other) }
        repeat(20) { testScheduler.runCurrent() }
        assertTrue(switching.isCompleted, "switched")
        app.env.ui.clear()
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()
        val signers = app.broadcasts().map { with(ProfileFixtures) { it.ops() } }
        assertTrue(signers.none { other in it }, "$signers")
        assertFalse("alice" in app.env.mutedAuthors, "the second account's list")
        assertNull(app.env.ui.current.toast)
        model.close()
    }

    @Test
    fun aRejectedMuteLeavesTheIgnoreListAlone() = runTest {
        val app = app(rpc = { req ->
            if (req.method == "condenser_api.broadcast_transaction") FakeTransport.error(req, -32000, "missing required posting authority") else null
        })
        with(ProfileFixtures) { signIn(app) }
        val model = app.env.profileModel("alice", "")
        model.start()
        testScheduler.advanceUntilIdle()
        model.toggleMute()
        testScheduler.advanceUntilIdle()
        assertFalse(model.current.isMuted)
        assertTrue(app.env.mutedAuthors.isEmpty())
        model.close()
    }

    @Test
    fun followOutOfResourceCreditsRaisesTheAppWideOfferInsteadOfTheAlert() = runTest {
        val app = app(rpc = { req ->
            if (req.method == "condenser_api.broadcast_transaction") FakeTransport.error(req, -32000, "Account: spike-voter has 12 RC, needs 3400 RC. Please wait to transact, or power up HIVE.") else null
        })
        with(ProfileFixtures) { signIn(app) }
        val model = app.env.profileModel("alice", "")
        model.start()
        testScheduler.advanceUntilIdle()
        model.toggleMute()
        testScheduler.advanceUntilIdle()
        assertTrue(app.env.rcOffer.current.open, "RN profileContainer: setRcOffer(true)")
        assertNull(model.current.alert)
        assertFalse(model.current.busy)
        assertFalse(model.current.isMuted, "state unchanged")
        model.close()
    }

    @Test
    fun rejectedFollowShowsTheFailAlertAndKeepsState() = runTest {
        val app = app(rpc = { req ->
            if (req.method == "condenser_api.broadcast_transaction") FakeTransport.error(req, -32000, "Assert Exception:has_bandwidth: rejected: out of bandwidth") else null
        })
        with(ProfileFixtures) { signIn(app) }
        val model = app.env.profileModel("alice", "")
        model.start()
        testScheduler.advanceUntilIdle()
        model.toggleFollow()
        testScheduler.advanceUntilIdle()
        assertTrue(model.current.isFollowing, "state unchanged")
        assertFalse(model.current.busy)
        assertNotNull(model.current.alert)
        assertFalse(app.env.rcOffer.current.open, "out of bandwidth is not an RC shortfall (RN RC_SHORTFALL)")
        model.dismissAlert()
        assertNull(model.current.alert)
        model.close()
    }

    @Test
    fun actionsDoNotOverlap() = runTest {
        val gate = CompletableDeferred<Unit>()
        val app = app(rpc = { req -> if (req.method == "condenser_api.broadcast_transaction") { gate.await(); null } else null })
        with(ProfileFixtures) { signIn(app) }
        val model = app.env.profileModel("alice", "")
        model.start()
        testScheduler.advanceUntilIdle()
        model.toggleFollow()
        testScheduler.runCurrent()
        model.toggleMute()
        model.toggleFavorite()
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertEquals(1, app.broadcasts().size)
        assertTrue(app.authBackend.sent.none { it.url.contains("favorites-add") })
        model.close()
    }

    @Test
    fun favouriteSendsTheAccountName() = runTest {
        val app = app()
        with(ProfileFixtures) { signIn(app) }
        val model = app.env.profileModel("alice", "")
        model.start()
        testScheduler.advanceUntilIdle()
        model.toggleFavorite()
        testScheduler.advanceUntilIdle()
        assertTrue(model.current.isFavorite)
        val add = app.authBackend.sent.single { it.url.endsWith("/private-api/favorites-add") }
        // RN passes {account} where the SDK expects the name, so its request body nests an object; not here
        assertEquals("alice", ProfileFixtures.body(add)["account"]!!.jsonPrimitive.content)
        assertEquals("Success!", app.env.ui.current.toast?.text)
        model.toggleFavorite()
        testScheduler.advanceUntilIdle()
        assertFalse(model.current.isFavorite)
        assertTrue(app.authBackend.sent.any { it.url.endsWith("/private-api/favorites-delete") })
        model.close()
    }

    /**
     * Sentry ECENCY-MOBILE-3YT: the favourite check failed (the sheet then shows "not a favourite"), or the account
     * was made a favourite elsewhere after the sheet loaded, and the add answered 409 because it is one already.
     * That is the state the user asked for: the SDK the RN app used read the answer without looking at its status.
     */
    @Test
    fun aFavouriteAlreadyThereIsAFavouriteNotAFailure() = runTest {
        val app = app(ecency = ProfileFixtures.ecency { r ->
            when {
                r.url.endsWith("/private-api/favorites-check") -> HttpResult(500, "down")
                r.url.endsWith("/private-api/favorites-add") -> HttpResult(409, """{"message":"exists"}""")
                else -> null
            }
        })
        with(ProfileFixtures) { signIn(app) }
        val sheet = app.env.quickProfileModel("alice")
        sheet.start()
        testScheduler.advanceUntilIdle()
        assertFalse(sheet.current.isFavorite)
        sheet.toggleFavorite()
        testScheduler.advanceUntilIdle()
        assertTrue(sheet.current.isFavorite)
        assertEquals(PostActionsModel.SUCCESS, app.env.ui.current.toast?.text)
        sheet.close()

        val profile = app.env.profileModel("alice", "")
        profile.start()
        testScheduler.advanceUntilIdle()
        profile.toggleFavorite()
        testScheduler.advanceUntilIdle()
        assertTrue(profile.current.isFavorite)
        assertNull(profile.current.alert)
        profile.close()
    }

    /** Follow and favourite in the author sheet wait for what the reader has: a muted author is not followed by a quick tap. */
    @Test
    fun theAuthorSheetOffersFollowOnceItKnowsWhatTheReaderHas() = runTest {
        for (answer in listOf("nothing", "muted", "no answer", "no answer, on the mute list")) {
            val relation = CompletableDeferred<Unit>()
            val rest = CompletableDeferred<Unit>()
            val app = app(rpc = { req ->
                when (req.method) {
                    "bridge.get_relationship_between_accounts" -> {
                        relation.await()
                        if ("no answer" in answer) HttpResult(500, "down") else FakeTransport.result(req, """{"follows":false,"ignores":${answer == "muted"}}""")
                    }
                    "condenser_api.get_follow_count" -> { rest.await(); null }
                    else -> null
                }
            })
            with(ProfileFixtures) { signIn(app) }
            if ("on the mute list" in answer) app.env.setAuthorMuted("alice", true)
            val muted = "mute" in answer
            val sheet = app.env.quickProfileModel("alice")
            sheet.start()
            testScheduler.runCurrent()
            assertFalse(sheet.current.canFollow, answer)
            sheet.follow()
            testScheduler.runCurrent()
            assertTrue(app.broadcasts().isEmpty(), answer)
            relation.complete(Unit)
            testScheduler.advanceTimeBy(5_000)
            testScheduler.runCurrent()
            // the follow counts are still read
            assertTrue(sheet.current.isLoading, answer)
            assertEquals(muted, sheet.current.isMuted, answer)
            assertEquals(!muted, sheet.current.canFollow, answer)
            sheet.follow()
            testScheduler.runCurrent()
            rest.complete(Unit)
            testScheduler.advanceUntilIdle()
            assertEquals(if (muted) 0 else 1, app.broadcasts().size, answer)
            assertEquals(!muted, sheet.current.isFollowing, answer)
            assertFalse(sheet.current.canFollow, answer)
            sheet.close()
        }
    }

    @Test
    fun theAuthorSheetOffersTheFavouriteOnceItWasRead() = runTest {
        val held = CompletableDeferred<Unit>()
        val app = app(ecency = ProfileFixtures.ecency(favorite = true))
        with(ProfileFixtures) { signIn(app) }
        app.authBackend.gate = { r -> if (r.url.endsWith("/private-api/favorites-check")) held.await() }
        val sheet = app.env.quickProfileModel("alice")
        sheet.start()
        testScheduler.runCurrent()
        assertFalse(sheet.current.canFavorite)
        sheet.toggleFavorite()
        testScheduler.runCurrent()
        assertTrue(app.authBackend.sent.none { it.url.endsWith("/private-api/favorites-add") })
        held.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertTrue(sheet.current.canFavorite && sheet.current.isFavorite)
        sheet.toggleFavorite()
        testScheduler.advanceUntilIdle()
        assertFalse(sheet.current.isFavorite)
        sheet.close()
    }

    /** Pulled, and tapped while it reads: what was read before the tap does not undo it on screen. */
    @Test
    fun aFollowAndAFavouriteMadeWhileTheProfileIsReadAgainStay() = runTest {
        var hold: CompletableDeferred<Unit>? = null
        var followers = 10
        val app = app(rpc = { req ->
            when (req.method) {
                "bridge.get_relationship_between_accounts" -> FakeTransport.result(req, """{"follows":false,"ignores":false}""")
                "condenser_api.get_follow_count" -> FakeTransport.result(req, """{"account":"alice","follower_count":$followers,"following_count":56}""")
                "condenser_api.broadcast_transaction" -> { followers = 11; null }
                "bridge.get_profile" -> { hold?.await(); null }
                else -> null
            }
        })
        with(ProfileFixtures) { signIn(app) }
        val m = app.env.profileModel("alice", "")
        m.start()
        testScheduler.advanceUntilIdle()
        assertFalse(m.current.isFollowing || m.current.isFavorite)
        hold = CompletableDeferred()
        m.refresh()
        testScheduler.runCurrent()
        m.toggleFollow()
        testScheduler.runCurrent()
        m.toggleFavorite()
        testScheduler.runCurrent()
        assertTrue(m.current.isFollowing && m.current.isFavorite)
        assertEquals(11, m.current.header!!.followers)
        hold.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertFalse(m.current.isLoading)
        assertTrue(m.current.isFollowing, "still followed")
        assertTrue(m.current.isFavorite, "still a favourite")
        assertEquals(11, m.current.header!!.followers)
        // a later read shows what the server has
        app.monotonic += 60_000
        m.refresh()
        testScheduler.advanceUntilIdle()
        assertFalse(m.current.isFollowing || m.current.isFavorite)
        m.close()
    }

    @Test
    fun aRefusedFavouriteStillFails() = runTest {
        val app = app(ecency = ProfileFixtures.ecency { r ->
            if (r.url.endsWith("/private-api/favorites-add")) HttpResult(500, "{}") else null
        })
        with(ProfileFixtures) { signIn(app) }
        val sheet = app.env.quickProfileModel("alice")
        sheet.start()
        testScheduler.advanceUntilIdle()
        sheet.toggleFavorite()
        testScheduler.advanceUntilIdle()
        assertFalse(sheet.current.isFavorite)
        assertEquals(PostActionsModel.FAIL, app.env.ui.current.toast?.text)
        sheet.close()
    }

    @Test
    fun reportThenMutes() = runTest {
        val app = app()
        with(ProfileFixtures) { signIn(app) }
        val model = app.env.profileModel("alice", "")
        model.start()
        testScheduler.advanceUntilIdle()
        model.report()
        testScheduler.advanceUntilIdle()
        val report = ProfileFixtures.body(app.authBackend.sent.single { it.url.endsWith("/private-api/report") })
        assertEquals("account", report["type"]!!.jsonPrimitive.content)
        assertEquals("alice", report["author"]!!.jsonPrimitive.content)
        assertEquals(TestApp.USER, report["reporter"]!!.jsonPrimitive.content)
        assertTrue(model.current.isMuted)
        model.close()
    }

    @Test
    fun failedReportShowsTheErrorAndDoesNotMute() = runTest {
        val app = app(ecency = ProfileFixtures.ecency(failReport = true))
        with(ProfileFixtures) { signIn(app) }
        val model = app.env.profileModel("alice", "")
        model.start()
        testScheduler.advanceUntilIdle()
        model.report()
        testScheduler.advanceUntilIdle()
        // RN #3599: no "Reported" toast for a report that failed
        assertNull(app.env.ui.current.toast)
        assertNotNull(model.current.alert)
        assertFalse(model.current.busy)
        assertFalse(model.current.isMuted)
        assertTrue(app.broadcasts().isEmpty())
        model.close()
    }

    @Test
    fun unknownAccountIsNotFound() = runTest {
        val app = app()
        val model = app.env.profileModel("nobody", "")
        model.start()
        testScheduler.advanceUntilIdle()
        assertTrue(model.current.notFound)
        assertEquals(ErrorKind.NOT_FOUND, model.current.error?.kind)
        model.close()
    }

    @Test
    fun failedSideCallsStillShowTheHeader() = runTest {
        val app = app(rpc = { req ->
            when (req.method) {
                "rc_api.find_rc_accounts", "condenser_api.get_follow_count" -> HttpResult(500, "down")
                else -> null
            }
        })
        val model = app.env.profileModel("alice", "")
        model.start()
        testScheduler.advanceUntilIdle()
        val h = assertNotNull(model.current.header)
        assertEquals("0.0", h.resourceCredits)
        // the bridge profile's counts stand in for get_follow_count
        assertEquals(3, h.followers)
        assertEquals(4, h.following)
        model.close()
    }

    @Test
    fun accountReadFailureIsRetryable() = runTest {
        var fail = true
        val app = app(rpc = { req -> if (req.method == "condenser_api.get_accounts" && fail) HttpResult(500, "down") else null })
        val model = app.env.profileModel("alice", "")
        model.start()
        testScheduler.advanceUntilIdle()
        assertEquals(ErrorKind.NETWORK, model.current.error?.kind)
        assertNull(model.current.header)
        fail = false
        model.retry()
        testScheduler.advanceUntilIdle()
        assertNull(model.current.error)
        assertNotNull(model.current.header)
        model.close()
    }

    @Test
    fun thePinnedPostFollowsDeletesMutesRefreshesAndAChangedPin() = runTest {
        val e = com.ecency.core.api.Fixtures
        var pinFails = true
        var pinGets = 0
        val app = app(rpc = { req ->
            when (req.method) {
                "bridge.get_account_posts" -> FakeTransport.result(req, "[" + e.entry("alice", "newest") + "," + e.entry("alice", "my-post") + "]")
                "bridge.get_post" -> { pinGets++; if (pinFails) HttpResult(500, "down") else FakeTransport.result(req, e.entry("alice", req.params.jsonObject["permlink"]!!.jsonPrimitive.content)) }
                else -> null
            }
        })
        val model = app.env.profileModel("alice", "")
        model.start()
        testScheduler.advanceUntilIdle()
        val feed = assertNotNull(model.feed(ProfileTab.BLOG))
        feed.start()
        testScheduler.advanceUntilIdle()
        // the pinned post's own fetch failed: the feed shows without it, and a refresh tries again
        assertTrue(feed.current.items.none { it.isPinnedBlog })
        pinFails = false
        feed.refresh()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("my-post", "newest"), feed.current.items.map { it.key.permlink })
        assertTrue(pinGets >= 2, "fetched again on refresh")
        // the menu reads the pinned copy (Unpin, not Pin)
        assertEquals(true, feed.post(feed.current.items.first())?.stats?.isPinnedBlog)
        // another pin: the old one goes at once, the new one leads once it arrived
        feed.pin("newest")
        assertTrue(feed.current.items.none { it.isPinnedBlog && it.key.permlink == "my-post" })
        testScheduler.advanceUntilIdle()
        assertEquals("newest", feed.current.items.first().key.permlink)
        assertTrue(feed.current.items.first().isPinnedBlog)
        // deleted on this device: gone, pinned copy included
        val gone = feed.current.items.first()
        app.env.emit(AppEvent.PostDeleted(gone.key))
        testScheduler.advanceUntilIdle()
        assertTrue(feed.current.items.none { it.key.permlink == "newest" })
        assertNull(feed.post(gone))
        model.close()
    }

    @Test
    fun aPinFetchStillRunningWhenThePostIsDeletedNeverBringsItBack() = runTest {
        val e = com.ecency.core.api.Fixtures
        val answer = CompletableDeferred<Unit>()
        val app = app(rpc = { req ->
            when (req.method) {
                "bridge.get_account_posts" -> FakeTransport.result(req, "[" + e.entry("alice", "newest") + "]")
                // the pinned post's answer is held until the delete happened
                "bridge.get_post" -> { answer.await(); FakeTransport.result(req, e.entry("alice", "my-post")) }
                else -> null
            }
        })
        val model = app.env.profileModel("alice", "")
        model.start()
        testScheduler.advanceUntilIdle()
        val feed = assertNotNull(model.feed(ProfileTab.BLOG))
        feed.start()
        testScheduler.advanceUntilIdle()
        app.env.emit(AppEvent.PostDeleted(com.ecency.core.api.model.PostKey("alice", "my-post")))
        testScheduler.advanceUntilIdle()
        answer.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertTrue(feed.current.items.none { it.key.permlink == "my-post" }, "the old copy does not come back")
        // nor with the next load from the top
        feed.refresh()
        testScheduler.advanceUntilIdle()
        assertTrue(feed.current.items.none { it.key.permlink == "my-post" })
        model.close()
    }

    @Test
    fun anAccountWithoutACoverGetsTheImageServersCover() = runTest {
        // no cover in the metadata (never set, or a node that strips it): the image server's /u/<name>/cover, which
        // answers the account's own cover or the default one (RN showed its default cover image)
        val bare = ProfileFixtures.account("alice", posting = """{"profile":{"name":"Alice A"}}""")
        val app = TestApp(this, handler = ProfileFixtures.chain(accounts = mapOf("alice" to bare, TestApp.USER to ProfileFixtures.account(TestApp.USER, posting = ""))))
        app.authBackend.privateApi = ProfileFixtures.ecency()
        app.env.session.start()
        testScheduler.advanceUntilIdle()
        val model = app.env.profileModel("alice", "")
        model.start()
        testScheduler.advanceUntilIdle()
        assertEquals("${TestApp.PROXY}/u/alice/cover", model.current.header?.coverUrl)
        model.close()
    }

    @Test
    fun thePinnedPostLeadsTheBlogAndPostsTabsMarkedPinned() = runTest {
        // RN feedQueries: the profile's `pinned` post comes from its own query, first, once (the feed's copy dropped)
        val e = com.ecency.core.api.Fixtures
        val app = app(rpc = { req ->
            when (req.method) {
                "bridge.get_account_posts" -> FakeTransport.result(req, "[" + e.entry("alice", "newest") + "," + e.entry("alice", "my-post") + "]")
                "bridge.get_post" -> FakeTransport.result(req, e.entry("alice", "my-post"))
                else -> null
            }
        })
        val model = app.env.profileModel("alice", "")
        model.start()
        testScheduler.advanceUntilIdle()
        assertEquals("my-post", model.current.header?.pinned)
        for (tab in listOf(ProfileTab.BLOG, ProfileTab.POSTS)) {
            val feed = assertNotNull(model.feed(tab))
            feed.start()
            testScheduler.advanceUntilIdle()
            val items = feed.current.items
            assertEquals(listOf("my-post", "newest"), items.map { it.key.permlink }, "$tab")
            assertTrue(items.first().isPinnedBlog, "$tab: the pin shows on it")
            assertFalse(items[1].isPinnedBlog)
        }
        // comments and replies are no place for it
        val comments = assertNotNull(model.feed(ProfileTab.COMMENTS))
        comments.start()
        testScheduler.advanceUntilIdle()
        assertTrue(comments.current.items.none { it.isPinnedBlog })
        model.close()
    }

    @Test
    fun tabFeedsAreTheAccountSortsAndCloseWithTheModel() = runTest {
        val app = app()
        val model = app.env.profileModel("alice", "")
        assertNull(model.feed(ProfileTab.WAVES))
        assertNull(model.feed(ProfileTab.WALLET))
        val comments = assertNotNull(model.feed(ProfileTab.COMMENTS))
        assertEquals(com.ecency.core.api.repository.FeedSource.Account("alice", com.ecency.core.api.AccountPostsSort.COMMENTS), comments.source)
        assertTrue(model.feed(ProfileTab.COMMENTS) === comments)
        model.selectTab(3)
        assertEquals(ProfileTab.COMMENTS, model.current.tab)
        model.selectTab(9)
        assertEquals(3, model.current.selectedTab)
        model.close()
    }

    @Test
    fun formatHelpersMatchRn() {
        assertEquals("0", ProfileFormat.count(0))
        assertEquals("999", ProfileFormat.count(999))
        assertEquals("1K", ProfileFormat.count(1000))
        assertEquals("1.5K", ProfileFormat.count(1450))
        assertEquals("1.4K", ProfileFormat.count(1449))
        assertEquals("12.3M", ProfileFormat.count(12_345_678))
        assertNull(ProfileFormat.hoursToFull("100.0"))
        assertEquals(1, ProfileFormat.hoursToFull("99.9"))
        assertEquals(84, ProfileFormat.hoursToFull("0.0"))
        assertNull(ProfileFormat.joined("1970-01-01T00:00:00"))
        assertNull(ProfileFormat.joined(""))
        assertEquals("https://ecency.com", ProfileFormat.websiteUrl("ecency.com"))
        assertEquals("http://x.example/a", ProfileFormat.websiteUrl("http://x.example/a"))
        assertNull(ProfileFormat.websiteUrl("javascript:alert(1)"))
        assertNull(ProfileFormat.websiteUrl("  "))
    }
}
