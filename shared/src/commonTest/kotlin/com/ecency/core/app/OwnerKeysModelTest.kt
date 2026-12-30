package com.ecency.core.app

import com.ecency.core.api.FakeTransport
import com.ecency.core.api.NODES
import com.ecency.core.api.rpc.HttpResult
import com.ecency.core.auth.HiveAuthLogin
import com.ecency.core.hive.KeyRole
import com.ecency.core.hive.PrivateKey
import com.ecency.core.l10n.L
import com.ecency.core.secure.AuthType
import com.ecency.core.secure.KeyVault
import com.ecency.core.secure.PinLock
import com.ecency.core.secure.SecureStoreException
import com.ecency.core.secure.VaultAccount
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A stored key that is also its account's owner key goes only after its user saw it and said that it is saved. */
class OwnerKeysModelTest {
    private val alice = "spike-alice"
    private val bob = "spike-bob"

    /** The key the accounts of these tests sign in with. */
    private fun key(user: String) = AppTestKeys.wif(user, KeyRole.POSTING)
    private fun pub(user: String) = AppTestKeys.pub(user, KeyRole.POSTING)

    /** The owner keys [node] gives for an account (that same key unless a test says otherwise); null: it does not answer. */
    private var ownerKeys: suspend (node: String, user: String) -> List<String>? = { _, user -> listOf(pub(user)) }

    /** The owner authority has a key of its own. */
    private val separate: suspend (String, String) -> List<String>? = { _, user -> listOf(AppTestKeys.pub(user, KeyRole.OWNER)) }

    private var postingKey: (user: String) -> String = ::pub

    /** The active keys [node] gives for an account; null: its row has no active authority. */
    private var activeKeys: (node: String, user: String) -> List<String>? = { _, user -> listOf(AppTestKeys.pub(user, KeyRole.ACTIVE)) }
    private var activeThreshold = 1

    /** When the owner authority changed last, as the account's row says; the chain's clock stands at [HEAD]. */
    private var ownerChanged = "1970-01-01T00:00:00"

    /** The owner keys of the last 30 days that [node] still lists for an account; null: it does not answer that. */
    private var formerOwners: (node: String, user: String) -> List<String>? = { _, _ -> emptyList() }

    /** Accounts on the owner authority. */
    private var ownerAccounts: List<String> = emptyList()

    private fun auth(keys: List<String>, accounts: List<String> = emptyList(), threshold: Int = 1): String {
        fun rows(of: List<String>) = of.joinToString(",") { "[\"$it\",1]" }
        return """{"weight_threshold":$threshold,"account_auths":[${rows(accounts)}],"key_auths":[${rows(keys)}]}"""
    }

    private fun TestScope.app(): TestApp = TestApp(this) { req ->
        val user = listOf(alice, bob).firstOrNull { "\"$it\"" in req.body }
        val answer = when (req.method) {
            "condenser_api.get_dynamic_global_properties" -> """{"time":"$HEAD"}"""
            "condenser_api.get_owner_history" -> formerOwners(req.node, user!!)?.let { keys ->
                """[{"id":1,"account":"$user","previous_owner_authority":${auth(keys)},"last_valid_time":"$ownerChanged"}]"""
            }
            "condenser_api.get_accounts" -> user?.let { ownerKeys(req.node, it) }?.let { owners ->
                """[{"name":"$user","owner":${auth(owners, ownerAccounts)},"active":${activeKeys(req.node, user)?.let { auth(it, threshold = activeThreshold) }},""" +
                    """"posting":${auth(listOf(postingKey(user)))},"memo_key":"${AppTestKeys.pub(user, KeyRole.MEMO)}","last_owner_update":"$ownerChanged"}]"""
            }
            else -> null
        }
        if (answer == null) HttpResult(500, "") else FakeTransport.result(req, answer)
    }

    private fun TestScope.idle() = testScheduler.advanceUntilIdle()

    private fun TestScope.start(app: TestApp, settle: () -> Unit = { idle() }): TestApp {
        // it exists from the start, as in the apps (their root observes it)
        app.env.rootPrompts
        app.env.session.start()
        app.env.appLock.start()
        settle()
        return app
    }

    /** A phone with [accounts], each signed in with the key above and still to be checked. */
    private fun TestScope.started(vararg accounts: String = arrayOf(alice), pin: Boolean = false, prepare: (TestApp) -> Unit = {}): TestApp {
        val app = app()
        val vault = KeyVault(app.store)
        accounts.forEach { vault.save(VaultAccount(it, AuthType.POSTING_KEY, postingKey = key(it), accessToken = "access-$it")) }
        vault.setCurrentUsername(accounts.first())
        if (pin) PinLock(vault, 16).setPin("1234")
        app.env.prefs.putString(OwnerKeysModel.CHECK, accounts.joinToString(","))
        prepare(app)
        return start(app)
    }

    /** The app ended and is opened again on what the phone holds, [days] later: nothing of the earlier run goes on. */
    private fun TestScope.nextStart(earlier: TestApp, days: Double = 0.0, settle: () -> Unit = { idle() }): TestApp {
        val next = app()
        val now = earlier.clock() + (days * DAY).toLong()
        next.clock = { now }
        next.store.entries.putAll(earlier.store.entries)
        earlier.env.prefs.keys().forEach { next.env.prefs.putString(it, earlier.env.prefs.getString(it)) }
        return start(next, settle)
    }

    private fun TestScope.type(app: TestApp, pin: String = "1234") {
        pin.forEach { app.env.appLock.enterDigit(it.digitToInt()) }
        idle()
    }

    private val TestApp.keys: OwnerKeysModel get() = env.ownerKeys
    private val TestApp.prompt: RootPrompt? get() = env.rootPrompts.current.prompt
    private val TestApp.toCheck: String? get() = env.prefs.getString(OwnerKeysModel.CHECK)
    private val TestApp.notice: AccountNoticeKind? get() = env.accountNotices.current.notice?.kind
    private fun TestApp.stored(user: String = alice): VaultAccount = KeyVault(store).account(user)!!
    private fun TestApp.asked(): OwnerKeyQuestion = assertNotNull(keys.current.question, "the user is asked")

    private fun TestScope.show(app: TestApp): String {
        app.keys.show()
        idle()
        return assertNotNull(app.keys.current.shown, "the key shows").text
    }

    /** "I saved it", then yes to the last question. */
    private fun TestScope.confirm(app: TestApp) {
        val id = app.asked().id
        app.keys.askRemove()
        app.keys.confirmRemove(id)
        idle()
    }

    @Test
    fun aStoredKeyThatIsTheOwnerKeyIsAskedAboutAndStays() = runTest {
        val app = started()
        assertEquals(key(alice), app.stored().postingKey, "it goes only once its user saved it")
        assertEquals(alice, app.asked().account)
        assertEquals(RootPrompt.OWNER_KEY, app.prompt)
        assertNull(app.keys.current.shown, "nothing shows without a tap")
        assertFalse(app.keys.current.canRemove, "nobody saw it yet")
        assertNull(app.notice, "nothing went, so nothing is told")
        assertEquals(alice, app.toCheck, "asked again at the next start")
    }

    @Test
    fun anAccountWithAnOwnerKeyOfItsOwnSeesNothing() = runTest {
        ownerKeys = separate
        val app = started()
        assertNull(app.keys.current.question)
        assertNull(app.prompt)
        assertNull(app.toCheck)
        assertNull(app.keys.logoutMessage(null, listOf(alice)))
        assertEquals(key(alice), app.stored().postingKey)
    }

    @Test
    fun onlyTheLastYesForAKeyThatWasShownRemovesIt() = runTest {
        val app = started()
        val id = app.asked().id
        fun stays(why: String) {
            idle()
            assertEquals(key(alice), app.stored().postingKey, why)
            assertEquals(id, app.keys.current.question?.id, why)
        }
        app.keys.askRemove()
        app.keys.confirmRemove(id)
        stays("not shown yet")
        assertEquals(key(alice), show(app))
        assertNull(app.keys.confirmCopy(), "no copy before its warning")
        app.keys.askCopy()
        assertTrue(app.keys.current.copyAsks)
        val copy = assertNotNull(app.keys.confirmCopy())
        assertEquals(key(alice), copy.text)
        assertTrue(copy.sensitive, "for the clipboard that is cleared")
        stays("a copy removes nothing")
        assertEquals(BackupKeysCopy.KEY_COPIED, app.env.ui.current.toast?.text)
        app.keys.confirmRemove(id)
        stays("the last question was not asked")
        app.keys.askRemove()
        app.keys.cancelRemove()
        app.keys.confirmRemove(id)
        stays("the last question was answered with no")
        app.keys.askRemove()
        app.keys.confirmRemove(id + 1)
        stays("a yes to another question")

        confirm(app)
        assertNull(app.stored().postingKey)
        assertNull(app.keys.current.question)
        assertNull(app.keys.current.shown)
        assertFalse(KeyRole.POSTING in app.env.session.current.accounts.single().storedKeys, "the session shows it")
        assertEquals(AccountNoticeKind.KEY_SHARED_WITH_OWNER, app.notice, "and says how to go on")
        assertEquals(RootPrompt.ACCOUNT_NOTICE, app.prompt)
        assertNull(app.toCheck)
        val next = nextStart(app)
        assertNull(next.keys.current.question)
        assertEquals(AccountNoticeKind.KEY_SHARED_WITH_OWNER, next.notice, "told until OK")
    }

    @Test
    fun theKeyIsInNoText() = runTest {
        val app = started()
        show(app)
        app.keys.askCopy()
        assertFalse(key(alice) in app.keys.current.toString())
        assertFalse(key(alice) in app.keys.confirmCopy().toString())
        assertTrue(app.env.prefs.keys().none { key(alice) in app.env.prefs.getString(it).orEmpty() })
        assertFalse(key(alice) in app.stored().copy(keysToCheck = listOf(key(alice))).toString())
    }

    @Test
    fun laterKeepsTheKeyAndCountsForAWeek() = runTest {
        val app = started()
        val id = app.asked().id
        app.keys.later(id + 1)
        idle()
        assertEquals(id, app.asked().id, "a late answer to another question")
        app.keys.later(id)
        idle()
        assertNull(app.keys.current.question)
        assertNull(app.prompt, "the app goes on")
        assertEquals(key(alice), app.stored().postingKey)
        app.keys.check(alice)
        idle()
        assertNull(app.keys.current.question, "asked once in a run")
        for (days in listOf(0.0, 1.0, 6.9)) {
            val next = nextStart(app, days)
            assertNull(next.keys.current.question, "$days days later")
            assertNull(next.prompt)
            assertTrue("the owner key of @spike-alice," in next.keys.logoutMessage(null, listOf(alice)).orEmpty(), "a sign-out names it all the same")
        }
        assertEquals(alice, nextStart(app, 7.0).asked().account)
        assertEquals(alice, nextStart(nextStart(app, 6.0), 1.0).asked().account, "a start in between does not put it off further")
        assertEquals(alice, nextStart(app, -1.0).asked().account, "the phone's clock was set back")
        assertEquals(alice, nextStart(started()).asked().account, "the app ended without an answer")
    }

    /** Only the same question waits: another key, or another reason to ask about the same one, is asked about at once. */
    @Test
    fun aLaterCountsForItsQuestionOnly() = runTest {
        ownerKeys = separate
        val app = started { it.keptByRn(alice) }
        assertEquals(OwnerKeyKind.FROM_RN, app.asked().kind)
        app.keys.later(app.asked().id)
        idle()
        assertNull(nextStart(app).keys.current.question)
        // somebody else may have taken the account over: the key put off is what gets it back
        ownerKeys = { _, user -> listOf(AppTestKeys.pub(user, KeyRole.ACTIVE)) }
        ownerChanged = "2026-12-26T12:00:00"
        formerOwners = { _, user -> listOf(AppTestKeys.pub(user, KeyRole.OWNER)) }
        val replaced = nextStart(app)
        assertEquals(OwnerKeyKind.REPLACED, replaced.asked().kind)
        replaced.keys.later(replaced.asked().id)
        idle()
        assertNull(nextStart(replaced).keys.current.question)
        // the same while the app is open: it had looked before the key was replaced
        ownerKeys = separate
        ownerChanged = "1970-01-01T00:00:00"
        val open = nextStart(app)
        assertNull(open.keys.current.question)
        ownerKeys = { _, user -> listOf(AppTestKeys.pub(user, KeyRole.ACTIVE)) }
        ownerChanged = "2026-12-26T12:00:00"
        open.keys.check(alice)
        idle()
        assertEquals(OwnerKeyKind.REPLACED, open.asked().kind)
        // and also when the "Later" is of this run
        open.keys.later(open.asked().id)
        open.keys.check(alice)
        idle()
        assertNull(open.keys.current.question)
        ownerKeys = separate
        ownerChanged = "1970-01-01T00:00:00"
        val run = started { it.keptByRn(alice) }
        run.keys.later(run.asked().id)
        ownerKeys = { _, user -> listOf(AppTestKeys.pub(user, KeyRole.ACTIVE)) }
        ownerChanged = "2026-12-26T12:00:00"
        run.keys.check(alice)
        idle()
        assertEquals(OwnerKeyKind.REPLACED, run.asked().kind)
        // put off as well, then the account is back in its user's hands: both were put off, with and without a new start
        run.keys.later(run.asked().id)
        idle()
        assertNull(run.keys.current.question)
        ownerKeys = separate
        ownerChanged = "2026-12-27T12:00:00"
        run.keys.check(alice)
        idle()
        assertNull(run.keys.current.question)
        assertNull(nextStart(run).keys.current.question)
        // only the replaced key was: the key that counts again is another question, and stays one until it is answered
        ownerKeys = { _, user -> listOf(AppTestKeys.pub(user, KeyRole.ACTIVE)) }
        ownerChanged = "2026-12-26T12:00:00"
        val back = started { it.keptByRn(alice) }
        assertEquals(OwnerKeyKind.REPLACED, back.asked().kind)
        back.keys.later(back.asked().id)
        idle()
        ownerKeys = separate
        ownerChanged = "2026-12-27T12:00:00"
        back.keys.check(alice)
        idle()
        assertEquals(OwnerKeyKind.FROM_RN, back.asked().kind)
        assertEquals(OwnerKeyKind.FROM_RN, nextStart(back).asked().kind)
    }

    /** Who wants to save the key before the week is over opens the keys screen, or calls a sign-out off. */
    @Test
    fun aLaterOfAnEarlierStartEndsWithTheKeysScreenAndACalledOffSignOut() = runTest {
        val app = started()
        app.keys.later(app.asked().id)
        idle()
        val screen = nextStart(app)
        assertNull(screen.keys.current.question)
        screen.keys.check(alice)
        idle()
        assertNull(screen.keys.current.question, "a sign-in only looks")
        screen.keys.check(alice, assertNotNull(screen.env.chain.authorities(alice)))
        idle()
        assertEquals(alice, screen.asked().account)

        val signOut = nextStart(app)
        assertTrue(signOut.keys.askAgain(listOf(alice)))
        assertEquals(alice, signOut.asked().account)
        assertEquals(alice, nextStart(signOut).asked().account, "the app ended before the answer")
    }

    /** The question that is open is the one that is answered, also when the week of another one ends meanwhile, or the clock is set. */
    @Test
    fun aWeekThatEndsWhileTheAppIsOpenChangesNoOpenQuestion() = runTest {
        for (days in listOf(2, -9)) {
            val earlier = started(alice, bob)
            earlier.keys.later(earlier.asked().id)
            val app = nextStart(earlier, 6.0)
            assertEquals(bob, app.asked().account)
            val then = app.clock() + days * DAY
            app.clock = { then }
            assertEquals(key(bob), show(app), "$days")
            app.keys.check(alice)
            idle()
            assertEquals(bob, app.asked().account)
            confirm(app)
            assertEquals(null to key(alice), app.stored(bob).postingKey to app.stored(alice).postingKey)
            assertNull(app.keys.current.question, "alice's comes at a start")
            assertEquals(alice, nextStart(app).asked().account)
        }
    }

    /** An account with two keys to ask about: the keys screen asks about the one that an earlier start put off, not about the one of this start. */
    @Test
    fun theKeysScreenEndsOnlyALaterOfAnEarlierStart() = runTest {
        ownerKeys = { _, user -> listOf(pub(user), AppTestKeys.pub(user, KeyRole.ACTIVE)) }
        val app = started { app ->
            KeyVault(app.store).run { save(account(alice)!!.copy(activeKey = AppTestKeys.wif(alice, KeyRole.ACTIVE))) }
        }
        app.keys.later(app.asked().id)
        val next = nextStart(app)
        next.keys.later(next.asked().id)
        idle()
        assertNull(next.keys.current.question)
        suspend fun keysScreen() {
            next.keys.check(alice, assertNotNull(next.env.chain.authorities(alice)))
            idle()
        }
        keysScreen()
        next.keys.later(next.asked().id)
        assertNull(next.keys.current.question, "the other one waits")
        keysScreen()
        assertNull(next.keys.current.question)
    }

    /** Closed is closed, also when the phone does not keep it: then the next start asks. */
    @Test
    fun aLaterThatCannotBeSavedCountsForThisStart() = runTest {
        for (fromRn in listOf(false, true)) {
            if (fromRn) ownerKeys = separate
            val app = started { if (fromRn) it.keptByRn(alice) }
            val saved = app.env.prefs
            app.env.prefs = object : Prefs by saved {
                override fun putString(key: String, value: String?) = throw IllegalStateException("prefs")
            }
            app.keys.later(app.asked().id)
            idle()
            assertNull(app.keys.current.question, "$fromRn")
            // it is looked at again, and a key in use is found anew: the account had other keys for a moment
            for (owner in listOfNotNull(separate.takeIf { !fromRn }, ownerKeys)) {
                ownerKeys = owner
                app.keys.check(alice)
                idle()
                assertNull(app.keys.current.question, "$fromRn")
            }
            assertEquals(alice, nextStart(app).asked().account)
        }
    }

    /** Nothing of a "Later" says who used the phone. */
    @Test
    fun aLaterGoesWithItsAccount() = runTest {
        fun TestApp.names() = env.prefs.keys().mapNotNull(env.prefs::getString).filter { "spike-" in it }
        for (wipe in listOf(false, true)) {
            val app = started()
            app.keys.later(app.asked().id)
            idle()
            assertTrue(app.names().any { pub(alice) in it })
            if (wipe) app.env.resetAfterWipe() else app.env.session.logout(alice)
            idle()
            assertEquals(emptyList(), app.names().filter { pub(alice) in it }, "wipe: $wipe")
        }
        // the wipe's own cleaning takes them, not only what follows it: the app may end in between
        val app = started()
        app.keys.later(app.asked().id)
        AccountPrefs.clear(app.env.prefs)
        assertEquals(emptyList(), app.names())
    }

    /** Whoever uses the app after the last account left put nothing off. */
    @Test
    fun aLaterEndsWithTheLastAccount() = runTest {
        ownerKeys = separate
        val app = started(alice) { it.keptByRn(alice) }
        app.keys.later(app.asked().id)
        idle()
        app.env.session.logout(alice)
        idle()
        KeyVault(app.store).save(VaultAccount(bob, AuthType.POSTING_KEY, postingKey = key(bob), accessToken = "access-$bob"))
        KeyVault(app.store).setCurrentUsername(bob)
        app.keptByRn(bob)
        app.keys.check(bob)
        idle()
        assertEquals(bob to OwnerKeyKind.FROM_RN, app.asked().run { account to kind }, "in the same run")
        assertEquals(bob to OwnerKeyKind.FROM_RN, nextStart(app).asked().run { account to kind })
    }

    @Test
    fun withTheLockOnTheKeyShowsOnlyAfterThePin() = runTest {
        val app = started(pin = true)
        assertNull(app.prompt, "nothing over the lock screen")
        type(app)
        assertEquals(RootPrompt.OWNER_KEY, app.prompt)
        app.keys.show()
        idle()
        assertEquals(PinPurpose.VERIFY, app.env.appLock.current.prompt?.purpose)
        assertEquals(RootPrompt.OWNER_KEY, app.prompt, "its own PIN pad does not close the question")
        type(app, "0000")
        assertNull(app.keys.current.shown)
        app.env.appLock.cancel()
        idle()
        assertNull(app.keys.current.shown)
        assertFalse(app.keys.current.canRemove)
        assertEquals(RootPrompt.OWNER_KEY, app.prompt)
        app.keys.show()
        idle()
        type(app)
        assertEquals(key(alice), app.keys.current.shown?.text)
        assertTrue(app.keys.current.canRemove)
    }

    @Test
    fun theShownKeyLeavesTheScreenAndTheQuestionStays() = runTest {
        ownerKeys = { node, user -> if (user == alice) listOf(pub(user)) else separate(node, user) }
        val app = started(alice, bob, pin = true)
        type(app)
        suspend fun hides(what: String, act: suspend () -> Unit) {
            app.keys.show()
            idle()
            type(app)
            assertNotNull(app.keys.current.shown, "shown before: $what")
            app.keys.askCopy()
            act()
            idle()
            assertNull(app.keys.current.shown, what)
            assertFalse(app.keys.current.copyAsks, what)
            assertEquals(alice, app.asked().account, what)
            assertTrue(app.keys.current.canRemove, "$what: it was seen in this run")
        }
        hides("hidden by its user") { app.keys.hide() }
        hides("the app left the front") {
            app.env.appLock.onBackground()
            app.env.appLock.onForeground()
        }
        assertEquals(RootPrompt.OWNER_KEY, app.prompt, "back from the password manager: the question is still there")
        hides("the app locked") { app.env.appLock.lockIfEnabled() }
        assertNull(app.prompt)
        type(app)
        assertEquals(RootPrompt.OWNER_KEY, app.prompt)
        hides("another account") { app.env.session.switchTo(bob) }
        hides("a PIN pad of the settings") { app.env.appLock.startChange() }
        assertNull(app.prompt)
        app.env.appLock.cancel()
        idle()
        assertEquals(RootPrompt.OWNER_KEY, app.prompt)
    }

    /** The app left the front while its PIN pad was up: the pad's late answer shows no key. */
    @Test
    fun aPinPadLeftBehindShowsNothing() = runTest {
        val app = started(pin = true)
        type(app)
        app.keys.show()
        idle()
        app.env.appLock.onBackground()
        app.env.appLock.onForeground()
        idle()
        assertNull(app.env.appLock.current.prompt)
        assertNull(app.keys.current.shown)
        assertEquals(alice, app.asked().account)
        assertFalse(app.keys.current.isOpening)
    }

    @Test
    fun aDoubtRemovesNothing() = runTest {
        val app = started()
        app.asked()
        show(app)
        fun stays(why: String) {
            confirm(app)
            assertEquals(key(alice), app.stored().postingKey, why)
            assertEquals(alice, app.keys.current.question?.account, why)
            assertFalse(app.keys.current.isRemoving, why)
            assertNotNull(app.keys.current.error, why)
            assertNull(app.notice, why)
            assertEquals(alice, app.toCheck, why)
        }
        ownerKeys = { _, _ -> null }
        stays("no node answers")
        ownerKeys = { node, user -> listOf(pub(user)).takeIf { node == NODES[0] } }
        stays("one node answers")
        ownerKeys = { node, user -> listOf(pub(user), "STM-$node") }
        stays("the nodes say different things")
        ownerKeys = { _, _ -> emptyList() }
        stays("an answer without any owner key")
        ownerKeys = { _, user -> listOf(pub(user)) }
        app.store.failingWrites["account.$alice"] = SecureStoreException.Unavailable(-25308)
        stays("the vault does not take the removal")
        app.store.failingWrites.clear()
        app.keys.askRemove()
        assertNull(app.keys.current.error, "the next try starts without the last one's failure")
        confirm(app)
        assertNull(app.stored().postingKey)
    }

    @Test
    fun nodesThatDoNotAgreeAskNothingUntilALaterStart() = runTest {
        ownerKeys = { node, user -> listOf(pub(user), "STM-$node") }
        val app = started()
        assertNull(app.keys.current.question)
        assertEquals(key(alice), app.stored().postingKey)
        assertEquals(alice, app.toCheck)
        ownerKeys = { _, user -> listOf(pub(user)) }
        assertEquals(alice, nextStart(app).asked().account)
    }

    /** A node that does not know the account, or names no owner key for it, says nothing about the stored key. */
    @Test
    fun anAnswerWithoutAnyOwnerKeyIsLookedAtAgainAtTheNextStart() = runTest {
        ownerKeys = { _, _ -> emptyList() }
        val app = started()
        assertNull(app.keys.current.question)
        assertEquals(alice, app.toCheck, "still to be looked at")
        ownerKeys = { _, user -> listOf(pub(user)) }
        assertEquals(alice, nextStart(app).asked().account)
    }

    @Test
    fun aKeyThatIsNoLongerTheOwnerKeyStays() = runTest {
        val app = started()
        app.asked()
        show(app)
        ownerKeys = separate
        confirm(app)
        assertEquals(key(alice), app.stored().postingKey, "the account got an owner key of its own")
        assertNull(app.keys.current.question)
        assertEquals("Nothing was removed: this key is no longer the owner key of @spike-alice.", app.env.ui.current.toast?.text)
        assertNull(app.notice)
        assertNull(app.toCheck)
    }

    /** What a single node says never ends a question, and the next start still asks. */
    @Test
    fun oneNodesNoIsNotEnough() = runTest {
        val app = started()
        val id = app.asked().id
        ownerKeys = { node, user -> separate(node, user).takeIf { node == NODES[0] } }
        app.keys.check(alice)
        idle()
        assertEquals(id, app.asked().id)
        assertEquals(alice, app.toCheck)
        ownerKeys = separate
        app.keys.check(alice)
        idle()
        assertNull(app.keys.current.question, "two nodes agree: it is no owner key any more")
        assertNull(app.toCheck)
        assertEquals(key(alice), app.stored().postingKey)
    }

    @Test
    fun oneKeyInTwoRolesIsOneQuestionAndGoesFromBoth() = runTest {
        val app = started { app ->
            KeyVault(app.store).run { save(account(alice)!!.copy(memoKey = key(alice), activeKey = AppTestKeys.wif(alice, KeyRole.ACTIVE))) }
        }
        show(app)
        confirm(app)
        assertNull(app.keys.current.question)
        assertEquals(listOf(null, AppTestKeys.wif(alice, KeyRole.ACTIVE), null), app.stored().run { listOf(postingKey, activeKey, memoKey) })
    }

    /** Holds back the next answer of a node, the ones after it come at once. */
    private fun holdNextAnswer(): CompletableDeferred<Unit> {
        val gate = CompletableDeferred<Unit>()
        var held = false
        ownerKeys = { _, user ->
            if (!held) {
                held = true
                gate.await()
            }
            listOf(pub(user))
        }
        return gate
    }

    @Test
    fun aNewKeyThatTookItsPlaceMeanwhileStays() = runTest {
        val fresh = PrivateKey.fromSeed("ecency-native-owner-keys-test-fresh")
        postingKey = { fresh.publicKey().toString() }
        val app = started()
        val id = app.asked().id
        show(app)
        val gate = holdNextAnswer()
        app.keys.askRemove()
        app.keys.confirmRemove(id)
        testScheduler.runCurrent()
        assertTrue(app.keys.current.isRemoving)
        app.env.accounts.importKeys(alice, fresh.toWif())
        assertEquals(listOf(key(alice)), app.stored().keysToCheck, "the replaced key waits for its user")
        gate.complete(Unit)
        idle()
        assertEquals(fresh.toWif(), app.stored().postingKey)
        assertEquals(emptyList(), app.stored().keysToCheck, "the saved key went from where it was by then")
        assertNull(app.keys.current.question)
    }

    /** The words follow how the key is stored: another key takes its place while the question is open, and it goes on as it is. */
    @Test
    fun theQuestionSaysWhetherItsKeyIsInUse() = runTest {
        val fresh = PrivateKey.fromSeed("ecency-native-owner-keys-test-fresh")
        postingKey = { fresh.publicKey().toString() }
        val app = started()
        val inUse = app.asked()
        assertEquals(OwnerKeyKind.IN_USE, inUse.kind)
        assertEquals(
            "A key stored here for @spike-alice is also the account's owner key. It controls the whole account: whoever has it can change every other key. " +
                "Ecency does not keep owner keys. Save it somewhere safe, then remove it here.",
            OwnerKeyCopy.body(inUse),
        )
        assertEquals("This may be your only copy. If it is lost, nobody can bring it back, not even Ecency.", OwnerKeyCopy.note(inUse))
        assertTrue(inUse.isUrgent)
        assertEquals(L.native.ownerKey.removeBody(account = alice), OwnerKeyCopy.removeBody(inUse))
        show(app)
        app.env.accounts.importKeys(alice, fresh.toWif())
        idle()
        val replaced = app.asked()
        assertEquals(inUse.copy(kind = OwnerKeyKind.UNUSED), replaced)
        assertEquals(OwnerKeyCopy.body(inUse) to OwnerKeyCopy.note(inUse), OwnerKeyCopy.body(replaced) to OwnerKeyCopy.note(replaced))
        assertEquals(
            "The owner key of @spike-alice cannot be shown here again. Posting, voting and payments work as before. Remove it only if you saved it outside of Ecency.",
            OwnerKeyCopy.removeBody(replaced),
        )
        assertEquals(key(alice), app.keys.current.shown?.text, "it still shows")
        assertTrue(app.keys.current.canRemove)
    }

    private fun ownerOf(user: String) = AppTestKeys.wif(user, KeyRole.OWNER)

    /** [user] came from the RN app with a password: the keys it gives are in use, its owner key is not. */
    private fun TestApp.keptByRn(vararg users: String) = KeyVault(store).run {
        users.forEach { save(account(it)!!.copy(keysToCheck = listOf(ownerOf(it)), keptByRn = true)) }
    }

    @Test
    fun aKeyTheOldAppKeptHasWordsOfItsOwn() = runTest {
        ownerKeys = separate
        val app = started { it.keptByRn(alice) }
        val asked = app.asked()
        assertEquals(OwnerKeyKind.FROM_RN, asked.kind)
        assertEquals(
            "The earlier version of Ecency kept the owner key of @spike-alice for you. This key controls the whole account: whoever has it can change every other key. " +
                "This version of Ecency does not need it. Save it somewhere safe, then Ecency can forget it.",
            OwnerKeyCopy.body(asked),
        )
        assertEquals("You can also do this later. Until then the key stays on this device. Logging out or deleting the app removes it.", OwnerKeyCopy.note(asked))
        assertFalse(asked.isUrgent, "nearly everybody with a password sees it once")
        assertEquals(L.native.ownerKey.removeBodyUnused(account = alice), OwnerKeyCopy.removeBody(asked))
        assertEquals(ownerOf(alice), show(app))
        assertEquals("Still stored here: the owner key of @spike-alice, or the one before it. It goes too, for good. Save it first.", app.keys.logoutMessage(null, listOf(alice)))
    }

    @Test
    fun aSavedKeyTheOldAppKeptGoesAndTheNextIsAsked() = runTest {
        ownerKeys = separate
        val app = started(alice, bob) { it.keptByRn(alice, bob) }
        assertEquals(alice, app.asked().account)
        show(app)
        confirm(app)
        assertEquals(key(alice) to emptyList(), app.stored().run { postingKey to keysToCheck }, "only the saved key goes")
        assertFalse(ownerOf(alice) in app.store.getString("account.$alice")!!)
        assertEquals(bob, app.asked().account)
        assertFalse(app.keys.current.canRemove, "bob's was not seen yet")
        assertEquals(bob, app.toCheck)
        assertEquals(bob, nextStart(app).asked().account)
        show(app)
        confirm(app)
        assertNull(app.keys.current.question)
        assertNull(app.notice, "nothing in use changed, so there is nothing to tell")
        val next = nextStart(app)
        assertNull(next.keys.current.question)
        assertNull(next.toCheck)
    }

    /** One question after the other, never a row of them to close: put off once, the others wait for the next start too. */
    @Test
    fun laterCountsForEveryKeyTheOldAppKept() = runTest {
        ownerKeys = separate
        val app = started(alice, bob) { it.keptByRn(alice, bob) }
        app.keys.later(app.asked().id)
        idle()
        assertNull(app.keys.current.question, "bob's waits with alice's")
        assertNull(app.prompt)
        assertEquals(listOf(ownerOf(bob)), app.stored(bob).keysToCheck)

        // bob's is only found after the "Later"
        val gate = CompletableDeferred<Unit>()
        ownerKeys = { node, user -> if (user == bob) gate.await(); separate(node, user) }
        assertNull(nextStart(app, 6.0).keys.current.question, "nor at the starts of the week after it")
        val next = nextStart(app, 7.0, settle = testScheduler::runCurrent)
        assertEquals(alice, next.asked().account, "a week later it is asked again")
        next.keys.later(next.asked().id)
        gate.complete(Unit)
        idle()
        assertTrue("the owner keys of @spike-alice and @spike-bob," in next.keys.logoutMessage(null, listOf(alice, bob)).orEmpty(), "both are known")
        assertNull(next.keys.current.question)
        assertNull(nextStart(next).keys.current.question, "bob's waits for the week too")
        // a sign-out that was called off asks about its account all the same
        assertTrue(next.keys.askAgain(listOf(bob)))
        idle()
        assertEquals(bob, next.asked().account)

        // a key in use has a "Later" of its own, found before or after it
        for (after in listOf(false, true)) {
            val answer = CompletableDeferred<Unit>().apply { if (!after) complete(Unit) }
            ownerKeys = { node, user -> if (user == bob) { answer.await(); listOf(pub(user)) } else separate(node, user) }
            val mixed = nextStart(app, 7.0, settle = testScheduler::runCurrent)
            assertEquals(alice to OwnerKeyKind.FROM_RN, mixed.asked().run { account to kind })
            mixed.keys.later(mixed.asked().id)
            answer.complete(Unit)
            idle()
            assertEquals(bob to OwnerKeyKind.IN_USE, mixed.asked().run { account to kind }, "found after it: $after")
        }
    }

    @Test
    fun aCalledOffSignOutAsksAlsoAboutAKeyFoundAfterTheLater() = runTest {
        ownerKeys = { node, user -> if (user == alice) separate(node, user) else null }
        val app = started(alice, bob) { it.keptByRn(alice, bob) }
        app.keys.later(app.asked().id)
        idle()
        assertTrue("may be the owner key" in app.keys.logoutMessage(null, listOf(bob)).orEmpty())
        ownerKeys = separate
        app.keys.askAgain(listOf(bob))
        idle()
        assertEquals(bob, app.asked().account)
    }

    /** Also when the other account's key is only found after it. */
    @Test
    fun aCalledOffSignOutEndsTheLaterOfItsOwnAccountOnly() = runTest {
        ownerKeys = separate
        val earlier = started(alice, bob) { it.keptByRn(alice, bob) }
        val gate = CompletableDeferred<Unit>()
        ownerKeys = { node, user -> if (user == bob) gate.await(); separate(node, user) }
        val app = nextStart(earlier, settle = testScheduler::runCurrent)
        app.keys.later(app.asked().id)
        assertTrue(app.keys.askAgain(listOf(alice)))
        gate.complete(Unit)
        idle()
        assertEquals(alice, app.asked().account)
        show(app)
        confirm(app)
        assertEquals(emptyList(), app.stored().keysToCheck, "saved")
        assertNull(app.keys.current.question, "bob's was put off")
        assertNull(nextStart(app).keys.current.question)
    }

    @Test
    fun aKeyTheOldAppKeptThatIsNoOwnerKeyGoesByItself() = runTest {
        // the password was changed since: the account has another owner key
        ownerKeys = { _, user -> listOf(AppTestKeys.pub(user, KeyRole.ACTIVE)) }
        val app = started { it.keptByRn(alice) }
        assertNull(app.keys.current.question)
        assertEquals(key(alice) to emptyList(), app.stored().run { postingKey to keysToCheck })
        assertNull(app.keys.logoutMessage(null, listOf(alice)))
        assertNull(app.toCheck)
        // nobody answers: it stays and is asked about once they do
        ownerKeys = { _, _ -> null }
        val offline = started { it.keptByRn(alice) }
        assertNull(offline.keys.current.question)
        assertEquals(listOf(ownerOf(alice)), offline.stored().keysToCheck)
        ownerKeys = separate
        assertEquals(OwnerKeyKind.FROM_RN, nextStart(offline).asked().kind)
    }

    /** Somebody else may have replaced the owner key: getting the account back takes the one before, for 30 days (Hive's account recovery). */
    @Test
    fun anOwnerKeyThatWasReplacedLatelyStaysAndIsAskedAbout() = runTest {
        ownerKeys = { _, user -> listOf(AppTestKeys.pub(user, KeyRole.ACTIVE)) }
        ownerChanged = "2026-12-26T12:00:00"
        formerOwners = { _, user -> listOf(AppTestKeys.pub(user, KeyRole.OWNER)) }
        val app = started { it.keptByRn(alice) }
        assertEquals(listOf(ownerOf(alice)), app.stored().keysToCheck, "it is still of use")
        val asked = app.asked()
        assertEquals(
            "The owner key of @spike-alice was replaced on Hive less than 30 days ago, and the one before it, stored here, can still help to get the account back if somebody else did that.",
            OwnerKeyCopy.body(asked),
        )
        assertTrue(asked.isUrgent)
        assertEquals("Still stored here: the owner key of @spike-alice, or the one before it. It goes too, for good. Save it first.", app.keys.logoutMessage(null, listOf(alice)))
        // no node answers: the same question in the same words
        val answers = ownerKeys
        ownerKeys = { _, _ -> null }
        app.keys.check(alice)
        idle()
        assertEquals(asked, app.asked())
        ownerKeys = answers
        assertEquals(asked.kind, nextStart(app).asked().kind, "every start asks until it is answered")
        assertEquals(ownerOf(alice), show(app))
        confirm(app)
        assertEquals(emptyList(), app.stored().keysToCheck, "its user saved it")
        assertEquals(key(alice), app.stored().postingKey)
        assertNull(app.keys.current.question)
        assertNull(nextStart(app).toCheck)
    }

    /** A password that was changed gives every role another key: only the owner key among the old ones is of use still. */
    @Test
    fun anOtherKeyThatWasReplacedLatelyGoesWithoutAQuestion() = runTest {
        ownerKeys = separate
        ownerChanged = "2026-12-26T12:00:00"
        formerOwners = { _, user -> listOf(AppTestKeys.pub(user, KeyRole.MEMO)) }
        postingKey = { AppTestKeys.pub(it, KeyRole.MEMO) }
        val app = started { it.outOfUse(alice) }
        assertEquals(emptyList(), app.stored().keysToCheck)
        assertNull(app.keys.current.question)
        assertNull(app.toCheck)
    }

    @Test
    fun anOwnerKeyThatWasReplacedLongAgoGoesWithoutAQuestion() = runTest {
        ownerKeys = { _, user -> listOf(AppTestKeys.pub(user, KeyRole.ACTIVE)) }
        for (changed in listOf("1970-01-01T00:00:00", "2026-11-28T11:59:59")) {
            ownerChanged = changed
            val app = started { it.keptByRn(alice) }
            assertEquals(emptyList(), app.stored().keysToCheck, changed)
            assertNull(app.keys.current.question, changed)
            assertNull(app.toCheck, changed)
            assertEquals(0, app.transport.sent.count { it.method == "condenser_api.get_owner_history" }, "$changed: Hive lists none that old")
        }
    }

    /** What only one node says, or none, takes no key away. */
    @Test
    fun aDoubtAboutAReplacedOwnerKeyKeepsIt() = runTest {
        ownerKeys = { _, user -> listOf(AppTestKeys.pub(user, KeyRole.ACTIVE)) }
        ownerChanged = "2026-12-26T12:00:00"
        for (answering in listOf(emptyList(), listOf(NODES[0]))) {
            formerOwners = { node, _ -> if (node in answering) emptyList() else null }
            val app = started { it.keptByRn(alice) }
            assertEquals(listOf(ownerOf(alice)), app.stored().keysToCheck, "$answering")
            assertNull(app.keys.current.question)
            assertEquals(alice, app.toCheck, "looked at again at the next start")
        }
        // two answer and list nothing, beside a change that is a few days old: that cannot be right
        formerOwners = { _, _ -> emptyList() }
        val nothing = started { it.keptByRn(alice) }
        assertEquals(listOf(ownerOf(alice)), nothing.stored().keysToCheck)
        assertEquals(alice, nothing.toCheck)
        // two answer and one of them lists it: enough to keep it and to ask
        formerOwners = { node, user -> if (node == NODES[1]) listOf(AppTestKeys.pub(user, KeyRole.OWNER)) else emptyList() }
        val app = started { it.keptByRn(alice) }
        assertEquals(listOf(ownerOf(alice)), app.stored().keysToCheck)
        assertEquals(alice, app.asked().account)
    }

    /** [user]'s active key is stored and in no use, as when the old app filed it as the owner key it was then. */
    private fun TestApp.activeKeyOutOfUse(user: String, change: VaultAccount.() -> VaultAccount = { this }) =
        KeyVault(store).run { save(account(user)!!.copy(keysToCheck = listOf(activeOf(user)), keptByRn = true).change()) }

    private fun activeOf(user: String) = AppTestKeys.wif(user, KeyRole.ACTIVE)

    /** The account's own key for a role that has none here is put to use, whatever the account signs in with. */
    @Test
    fun aKeyOutOfUseThatIsTheAccountsActiveKeyTakesItsPlace() = runTest {
        ownerKeys = separate
        for (type in listOf(AuthType.POSTING_KEY, AuthType.HIVE_SIGNER, AuthType.HIVE_AUTH)) {
            val app = started { it.activeKeyOutOfUse(alice) { copy(authType = type) } }
            val stored = app.stored()
            assertEquals(listOf(key(alice), activeOf(alice), null), stored.run { listOf(postingKey, activeKey, memoKey) }, "$type")
            assertEquals(emptyList(), stored.keysToCheck, "$type")
            assertEquals(type, stored.authType)
            assertTrue(KeyRole.ACTIVE in app.env.session.current.accounts.single().storedKeys, "$type: the session shows it")
            assertNull(app.keys.current.question, "$type")
            assertNull(app.keys.logoutMessage(null, listOf(alice)), "$type")
            assertNull(app.toCheck, "$type")
        }
    }

    /** Another key is in its place, or it does not sign alone: it stays, its user is asked, and only what is true is said. */
    @Test
    fun aKeyOfTheAccountThatTheAppCannotUseStaysAndIsAskedAbout() = runTest {
        ownerKeys = separate
        val fresh = PrivateKey.fromSeed("ecency-native-owner-keys-test-fresh").toWif()
        for (isTaken in listOf(true, false)) {
            activeThreshold = if (isTaken) 1 else 2
            val inUse = fresh.takeIf { isTaken }
            val app = started { it.activeKeyOutOfUse(alice) { copy(activeKey = inUse) } }
            assertEquals(inUse to listOf(activeOf(alice)), app.stored().run { activeKey to keysToCheck })
            val asked = app.asked()
            assertEquals("Save this key", OwnerKeyCopy.title(asked))
            assertEquals("This key still belongs to @spike-alice on Hive, but the app does not use it.", OwnerKeyCopy.body(asked))
            assertFalse(asked.isUrgent)
            assertEquals(BackupKeysCopy.COPY_WARNING, OwnerKeyCopy.warnBeforeCopy(asked))
            assertEquals("This key of @spike-alice cannot be shown here again: remove it only if you saved it outside of Ecency.", OwnerKeyCopy.removeBody(asked))
            assertEquals("A key of @spike-alice that is stored here and that the app does not use goes too, for good.", app.keys.logoutMessage(null, listOf(alice)))
            assertEquals(StoredOwnerKey.NONE, app.keys.stored(app.stored(), emptyList()), "it is not the owner key")
            assertEquals(asked.kind, nextStart(app).asked().kind, "until its user answers")
            assertEquals(activeOf(alice), show(app))
            confirm(app)
            assertEquals(listOf(key(alice), inUse, null), app.stored().run { listOf(postingKey, activeKey, memoKey) }, "only the saved key goes")
            assertEquals(emptyList(), app.stored().keysToCheck)
            assertNull(app.keys.logoutMessage(null, listOf(alice)))
            assertNull(app.toCheck)
        }
    }

    /** A key goes by itself only when two nodes say of every role that it is not one of its keys. */
    @Test
    fun aRoleThatNobodyCanSayForSureKeepsEveryKey() = runTest {
        ownerKeys = separate
        val two = listOf(AppTestKeys.pub(alice, KeyRole.MEMO))
        val doubts: List<(String, String) -> List<String>?> = listOf(
            { node, user -> if (node == NODES[0]) two else listOf(AppTestKeys.pub(user, KeyRole.ACTIVE)) },
            { node, user -> if (node == NODES[1]) two else listOf(AppTestKeys.pub(user, KeyRole.ACTIVE)) },
            { _, _ -> null },
        )
        for ((n, doubt) in doubts.withIndex()) {
            activeKeys = doubt
            val app = started { it.activeKeyOutOfUse(alice) }
            assertEquals(listOf(activeOf(alice)), app.stored().keysToCheck, "$n")
            assertEquals(alice, app.toCheck, "$n: looked at again at the next start")
        }
        activeKeys = { _, _ -> two }
        val app = started { it.activeKeyOutOfUse(alice) }
        assertEquals(emptyList(), app.stored().keysToCheck, "two nodes agree that it is no key of the account")
        assertNull(app.keys.current.question)
    }

    /** The account signs with the key that was its owner key until lately: it is named, and stays as long as it signs. */
    @Test
    fun aFormerOwnerKeyInUseIsNamedAndNotOfferedToGo() = runTest {
        ownerKeys = separate
        ownerChanged = "2026-12-26T12:00:00"
        formerOwners = { _, user -> listOf(pub(user)) }
        val app = started()
        val asked = app.asked()
        assertEquals(L.native.ownerKey.replacedBody(account = alice), OwnerKeyCopy.body(asked))
        assertTrue("@spike-alice" in app.keys.logoutMessage(null, listOf(alice)).orEmpty())
        assertEquals(key(alice), show(app))
        assertFalse(app.keys.current.canRemove, "the account signs with it")
        app.keys.askRemove()
        assertFalse(app.keys.current.removeAsks)
        app.keys.later(asked.id)
        assertTrue("@spike-alice" in app.keys.logoutMessage(null, listOf(alice)).orEmpty())
        assertEquals(key(alice), app.stored().postingKey)
        assertEquals(StoredOwnerKey.NONE, app.keys.stored(app.stored(), emptyList()), "the keys screen shows the owner key of today")
        // looked at again, and nobody tells of the time before: what is known stays known
        val history = formerOwners
        formerOwners = { _, _ -> null }
        app.keys.check(alice)
        idle()
        assertTrue("@spike-alice" in app.keys.logoutMessage(null, listOf(alice)).orEmpty())
        formerOwners = history
        // another key takes its place: now it can go
        val next = nextStart(app)
        signInWithAnotherKey(next)
        idle()
        assertEquals(OwnerKeyKind.REPLACED, next.asked().kind)
        show(next)
        confirm(next)
        assertEquals(emptyList(), next.stored().keysToCheck)
        assertNull(next.keys.current.question)
    }

    /** Nobody can say yet whether it was the owner key: looked at again at the next start, and only then. */
    @Test
    fun aKeyInUseIsLookedAtAgainWhenItsPastIsNotKnown() = runTest {
        ownerKeys = separate
        ownerChanged = "2026-12-26T12:00:00"
        formerOwners = { _, _ -> null }
        val app = started()
        assertNull(app.keys.current.question)
        assertEquals(alice, app.toCheck)
        formerOwners = { _, user -> listOf(pub(user)) }
        assertEquals(alice, nextStart(app).asked().account)
    }

    /** Nearly every account: its owner key is old, so one read of it is enough. */
    @Test
    fun anOwnerKeyThatWasNotReplacedLatelyCostsNoOtherRead() = runTest {
        ownerKeys = separate
        for (changed in listOf("1970-01-01T00:00:00", "2019-03-01T12:00:00")) {
            ownerChanged = changed
            val app = started()
            assertNull(app.toCheck, changed)
            assertEquals(1, app.transport.sent.count { it.method == "condenser_api.get_accounts" }, changed)
            for (method in listOf("condenser_api.get_owner_history", "condenser_api.get_dynamic_global_properties")) assertEquals(0, app.transport.sent.count { it.method == method }, "$changed $method")
        }
    }

    /** An owner authority of accounts only (no key can be it) answers the question about every stored key. */
    @Test
    fun anOwnerAuthorityWithoutAnyKeyOfItsOwnSettlesTheAccount() = runTest {
        ownerKeys = { _, _ -> emptyList() }
        ownerAccounts = listOf("spike-carol")
        postingKey = { AppTestKeys.pub(it, KeyRole.MEMO) }
        val app = started { it.outOfUse(alice) }
        assertNull(app.keys.current.question)
        assertEquals(emptyList(), app.stored().keysToCheck)
        assertNull(app.toCheck, "nothing is left to look at")
        val next = nextStart(app)
        assertEquals(0, next.transport.sent.count { it.method == "condenser_api.get_accounts" })
    }

    /** The key was seen, saved and is in no use: the yes counts, whatever the account's owner key is by now. */
    @Test
    fun aKeyOutOfUseGoesWithTheYesAlsoWhenItIsNoOwnerKeyAnyMore() = runTest {
        ownerKeys = separate
        val app = started { it.keptByRn(alice) }
        show(app)
        ownerKeys = { _, user -> listOf(AppTestKeys.pub(user, KeyRole.ACTIVE)) }
        confirm(app)
        assertEquals(emptyList(), app.stored().keysToCheck)
        assertNull(app.keys.current.question)
        assertNull(app.toCheck)
    }

    /** The accounts may still be told as they were before the import wrote: such a list ends neither a question nor a doubt. */
    @Test
    fun aListFromBeforeTheImportEndsNoQuestion() = runTest {
        for (answered in listOf(true, false)) {
            ownerKeys = if (answered) separate else { _, _ -> null }
            val app = start(app())
            assertEquals(emptySet(), app.env.session.current.onDevice)
            KeyVault(app.store).save(VaultAccount(alice, AuthType.MASTER_PASSWORD, postingKey = key(alice), keysToCheck = listOf(ownerOf(alice)), keptByRn = true))
            app.keys.start(listOf(alice))
            idle()
            // the state changes, the list in it does not
            app.env.session.requestLogin(null)
            app.env.session.requestLogin(bob)
            idle()
            app.env.session.startAfterImport()
            idle()
            if (answered) assertEquals(alice, app.asked().account)
            assertTrue("@spike-alice" in app.keys.logoutMessage(null, listOf(alice)).orEmpty(), "answered $answered")
            // once it was on the list it leaves with its account
            app.env.session.logout(alice)
            idle()
            assertNull(app.keys.current.question)
            assertNull(app.keys.logoutMessage(null, listOf(alice)))
        }
    }

    @Test
    fun anAccountTheImportOnlyAddedToLeavesWithItsQuestion() = runTest {
        ownerKeys = separate
        val app = started { it.keptByRn(alice) }
        app.keys.start(listOf(alice))
        idle()
        assertEquals(alice, app.asked().account)
        app.env.session.logout(alice)
        idle()
        assertNull(app.keys.current.question)
    }

    @Test
    fun aWipeEndsTheQuestionAboutAnAccountThatIsNotListedYet() = runTest {
        ownerKeys = separate
        val app = start(app())
        KeyVault(app.store).save(VaultAccount(alice, AuthType.MASTER_PASSWORD, postingKey = key(alice), keysToCheck = listOf(ownerOf(alice)), keptByRn = true))
        app.keys.start(listOf(alice))
        idle()
        assertEquals(alice, app.asked().account)
        KeyVault(app.store).wipe()
        app.env.resetAfterWipe()
        idle()
        assertNull(app.keys.current.question)
        assertNull(app.keys.logoutMessage(null, listOf(alice)))
    }

    @Test
    fun laterWhileTheNodesAreAskedKeepsTheKey() = runTest {
        val app = started()
        val id = app.asked().id
        show(app)
        val gate = holdNextAnswer()
        app.keys.askRemove()
        app.keys.confirmRemove(id)
        testScheduler.runCurrent()
        assertTrue(app.keys.current.isRemoving)
        app.keys.later(id)
        gate.complete(Unit)
        idle()
        assertEquals(key(alice), app.stored().postingKey)
        assertNull(app.keys.current.question)
        val next = nextStart(app, 7.0)
        assertEquals(alice, next.asked().account)

        // too late for a "Later": the key is out of the vault already, and the app says so everywhere
        show(next)
        next.store.afterPut = { name -> if (name == "account.$alice") next.keys.later(next.asked().id) }
        confirm(next)
        next.store.afterPut = null
        assertNull(next.stored().postingKey)
        assertEquals(AccountNoticeKind.KEY_SHARED_WITH_OWNER, next.notice)
        assertFalse(KeyRole.POSTING in next.env.session.current.accounts.single().storedKeys)
        assertNull(next.toCheck)
    }

    /** The PIN pad was asked for one key: when its question ends meanwhile, the pad's yes shows nothing under the next one. */
    @Test
    fun aPinPadAnswersOnlyTheQuestionItWasOpenedFor() = runTest {
        val app = started(alice, bob, pin = true)
        type(app)
        app.keys.show()
        idle()
        ownerKeys = { node, user -> if (user == alice) separate(node, user) else listOf(pub(user)) }
        app.keys.check(alice)
        idle()
        assertEquals(bob, app.asked().account)
        type(app)
        assertNull(app.keys.current.shown)
        assertFalse(app.keys.current.canRemove)
        assertNull(app.env.appLock.current.prompt)
    }

    /** "Show key" and "Later" in one breath: the key does not appear under the next question, where a yes would remove another one. */
    @Test
    fun aKeyNeverShowsUnderTheNextQuestion() = runTest {
        val app = started(alice, bob)
        app.keys.show()
        app.keys.later(app.asked().id)
        idle()
        assertEquals(bob, app.asked().account)
        assertNull(app.keys.current.shown)
        assertFalse(app.keys.current.canRemove)
    }

    @Test
    fun eachKeyHasAQuestionOfItsOwn() = runTest {
        ownerKeys = { _, user -> listOf(pub(user), AppTestKeys.pub(user, KeyRole.ACTIVE)) }
        val app = started(alice, bob) { app ->
            KeyVault(app.store).run { save(account(alice)!!.copy(activeKey = AppTestKeys.wif(alice, KeyRole.ACTIVE))) }
        }
        val first = app.asked()
        assertEquals(alice, first.account)
        val shown = show(app)
        confirm(app)
        val second = app.asked()
        assertEquals(alice, second.account)
        assertNotEquals(first.id, second.id)
        assertNull(app.keys.current.shown)
        assertFalse(app.keys.current.canRemove, "this one was not seen yet")
        app.keys.askRemove()
        app.keys.confirmRemove(first.id)
        app.keys.confirmRemove(second.id)
        idle()
        assertEquals(1, listOfNotNull(app.stored().postingKey, app.stored().activeKey).size, "a yes counts for the key it was given for")
        assertNotEquals(shown, show(app))
        confirm(app)
        assertNull(app.stored().postingKey)
        assertNull(app.stored().activeKey)
        assertEquals(bob, app.asked().account)
        assertEquals(key(bob), app.stored(bob).postingKey)
    }

    @Test
    fun theKeysScreenFindsItTooAndLeavesItWhereItIs() = runTest {
        val app = started(pin = true) { it.env.prefs.putString(OwnerKeysModel.CHECK, null) }
        type(app)
        assertNull(app.keys.current.question, "nobody looked yet")
        fun keysScreen() {
            val screen = app.env.backupKeysModel()
            screen.start()
            idle()
            type(app)
            assertEquals(KeysPhase.SHOWN, screen.current.phase)
            assertTrue(screen.current.rows.single { it.role == KeyRole.POSTING }.hasPrivate, "still stored, so still shown")
            assertNull(app.prompt, "no question over the keys screen")
            screen.close()
            idle()
        }
        keysScreen()
        assertEquals(RootPrompt.OWNER_KEY, app.prompt)
        val id = app.asked().id
        keysScreen()
        app.keys.check(alice)
        app.keys.check(alice)
        idle()
        assertEquals(id, app.asked().id, "one question, whoever finds the key again")
        app.keys.later(id)
        keysScreen()
        assertNull(app.keys.current.question, "asked once in a run")
        assertEquals(alice, nextStart(app, 7.0).asked().account)
    }

    /** What the keys screen says in the owner's row, which has no button. */
    private fun TestScope.ownerNote(app: TestApp): String? {
        val screen = app.env.backupKeysModel()
        screen.start()
        idle()
        type(app)
        val row = screen.current.rows.single { it.role == KeyRole.OWNER }
        assertFalse(row.hasPrivate || row.importable, "nothing to show or to import there")
        screen.close()
        idle()
        return row.note
    }

    @Test
    fun theKeysScreenSaysWhileTheOwnerKeyIsStillStored() = runTest {
        val said = "The private key is still stored here. Ecency asks you to save it before it is removed."
        val app = started(pin = true)
        type(app)
        assertEquals(said, ownerNote(app))
        ownerKeys = { _, _ -> null }
        assertEquals(said, ownerNote(app), "known since the start, also without a connection")
        ownerKeys = { _, user -> listOf(pub(user)) }
        app.keys.show()
        idle()
        type(app)
        confirm(app)
        assertNull(app.stored().postingKey)
        assertEquals("Public only. Ecency never stores the owner key.", ownerNote(app))
    }

    /** One node's word is enough for the sentence: it is the word the public keys on that screen come from. */
    @Test
    fun theKeysScreenSaysItBeforeTwoNodesAgree() = runTest {
        ownerKeys = { node, user -> listOf(pub(user)).takeIf { node == NODES[0] } }
        val app = started(pin = true)
        type(app)
        assertNull(app.keys.current.question)
        assertEquals("The private key is still stored here. Ecency asks you to save it before it is removed.", ownerNote(app))
    }

    @Test
    fun theKeysScreenSaysThatAKeyOutOfUseMayBeTheOwnerKey() = runTest {
        ownerKeys = { _, _ -> null }
        val app = started(pin = true) { it.outOfUse(alice) }
        type(app)
        assertEquals("A key stored here may be the owner key. It has not been checked yet.", ownerNote(app))
        ownerKeys = separate
        assertEquals("Public only. Ecency never stores the owner key.", ownerNote(app), "a node says what it is not")
    }

    @Test
    fun whatOneNodeToldTheKeysScreenIsLookedAtAgainAtTheNextStart() = runTest {
        ownerKeys = { node, user -> listOf(pub(user)).takeIf { node == NODES[0] } }
        val app = started(pin = true) { it.env.prefs.putString(OwnerKeysModel.CHECK, null) }
        type(app)
        val screen = app.env.backupKeysModel()
        screen.start()
        idle()
        type(app)
        screen.close()
        idle()
        assertNull(app.keys.current.question, "one node is not enough to ask")
        ownerKeys = { _, user -> listOf(pub(user)) }
        assertEquals(alice, nextStart(app).asked().account)
    }

    @Test
    fun aSignOutSaysThatTheKeyGoesToo() = runTest {
        val app = started(alice, bob)
        val warning = "Still stored here: the owner key of @spike-alice, or the one before it. It goes too, for good. Save it first."
        assertEquals(warning, app.keys.logoutMessage(null, listOf(alice)))
        app.keys.later(app.asked().id)
        idle()
        assertEquals("Log out?\n\n$warning", app.keys.logoutMessage("Log out?", listOf(alice)), "also after a Later, under what the dialog says anyway")
        assertEquals(
            "Still stored here: the owner keys of @spike-alice and @spike-bob, or the ones before them. They go too, for good. Save them first.",
            app.keys.logoutMessage(null, listOf(alice, bob)),
        )
        app.env.session.logout(alice)
        idle()
        assertNull(app.keys.logoutMessage(null, listOf(alice)))
        assertEquals("Log out?", app.keys.logoutMessage("Log out?", listOf(alice)))
        assertEquals(bob, app.asked().account)
        app.env.session.logoutAll()
        idle()
        assertNull(app.keys.current.question)
        assertNull(app.prompt)
    }

    /** [user]'s key is out of use since a sign-in put another one in its place. */
    private fun TestApp.outOfUse(user: String) = KeyVault(store).run { save(account(user)!!.copy(postingKey = null, keysToCheck = listOf(key(user)))) }

    /** Nobody could say yet what a key out of use is: a sign-out says that it may be the owner key, also without a connection. */
    @Test
    fun aSignOutSaysThatAKeyNobodyCouldCheckYetGoesToo() = runTest {
        ownerKeys = { _, _ -> null }
        val app = started(alice, bob) { it.outOfUse(alice) }
        val maybe = "A key stored here for @spike-alice may be the owner key. It has not been checked yet. It goes too, for good. " +
            "Go on only if the owner key is saved somewhere else."
        assertNull(app.keys.current.question)
        assertEquals(maybe, app.keys.logoutMessage(null, listOf(alice)))
        assertEquals("Log out?\n\n$maybe", app.keys.logoutMessage("Log out?", listOf(alice, bob)))
        assertNull(app.keys.logoutMessage(null, listOf(bob)), "a key in use is not doubted")
        ownerKeys = { _, user -> if (user == bob) listOf(pub(user)) else null }
        app.keys.check(bob)
        idle()
        val known = "Still stored here: the owner key of @spike-bob, or the one before it. It goes too, for good. Save it first."
        assertEquals("$known\n\n$maybe", app.keys.logoutMessage(null, listOf(alice, bob)))
        ownerKeys = { _, user -> listOf(pub(user)) }
        app.keys.check(alice)
        idle()
        assertTrue("the owner keys of @spike-bob and @spike-alice," in app.keys.logoutMessage(null, listOf(alice, bob)).orEmpty())

        ownerKeys = { _, _ -> null }
        val next = nextStart(app)
        next.outOfUse(bob)
        next.keys.check(bob)
        idle()
        assertEquals(
            "Keys stored here for @spike-alice and @spike-bob may be the owner keys. They have not been checked yet. They go too, for good. " +
                "Go on only if the owner keys are saved somewhere else.",
            next.keys.logoutMessage(null, listOf(alice, bob)),
        )
        ownerKeys = separate
        next.keys.check(alice)
        idle()
        assertNull(next.keys.logoutMessage(null, listOf(alice)), "checked: it is none")
        next.env.session.logout(bob)
        idle()
        assertNull(next.keys.logoutMessage(null, listOf(alice, bob)), "gone with its account")
    }

    @Test
    fun aSignOutSaysSoWhileTheNodesAreStillAsked() = runTest {
        ownerKeys = { _, _ -> null }
        val app = started(alice, bob) { it.outOfUse(alice); it.outOfUse(bob) }
        ownerKeys = { _, _ -> awaitCancellation() }
        val next = nextStart(app, settle = testScheduler::runCurrent)
        assertTrue("@spike-alice and @spike-bob" in next.keys.logoutMessage(null, listOf(alice, bob)).orEmpty(), "bob's turn comes after alice's")
        idle()
    }

    @Test
    fun anAccountWithAnOwnerKeyIsNamedOnce() = runTest {
        val app = started()
        ownerKeys = { _, _ -> null }
        KeyVault(app.store).run { save(account(alice)!!.copy(keysToCheck = listOf(AppTestKeys.wif(alice, KeyRole.MEMO)))) }
        app.keys.check(alice)
        idle()
        assertEquals("Still stored here: the owner key of @spike-alice, or the one before it. It goes too, for good. Save it first.", app.keys.logoutMessage(null, listOf(alice)))
    }

    /** "Save it first", says the sign-out: called off, the question that was put off is there again. */
    @Test
    fun aSignOutThatWasCalledOffAsksAgain() = runTest {
        val app = started(alice, bob)
        repeat(2) { app.keys.later(app.asked().id); idle() }
        assertNull(app.keys.current.question, "both were put off")
        assertFalse(app.keys.askAgain(listOf("nobody-here")))
        assertNull(app.keys.current.question)
        assertTrue(app.keys.askAgain(listOf(bob)), "the question is open")
        idle()
        assertEquals(bob, app.asked().account, "about the account that stays, not about the other one")
        assertEquals(RootPrompt.OWNER_KEY, app.prompt)
        app.keys.later(app.asked().id)
        idle()
        assertNull(app.keys.current.question, "alice was put off, and still is")

        val delete = app.env.deleteAccount
        delete.ask()
        assertEquals(alice, delete.current.asking)
        delete.cancel()
        idle()
        assertEquals(alice, app.asked().account, "a deletion that was called off is one too")
        app.keys.later(app.asked().id)
        delete.cancel()
        idle()
        assertNull(app.keys.current.question, "nothing was open")
    }

    @Test
    fun aSignOutThatWasCalledOffLooksAgainAtAKeyNobodyCouldCheck() = runTest {
        ownerKeys = { _, _ -> null }
        val app = started(alice, bob) { it.outOfUse(alice) }
        ownerKeys = { _, user -> listOf(pub(user)) }
        val before = app.transport.sent.size
        assertFalse(app.keys.askAgain(listOf(bob)))
        idle()
        assertEquals(before, app.transport.sent.size, "nothing of bob's was named")
        assertFalse(app.keys.askAgain(listOf(alice)), "nobody knows yet")
        idle()
        assertEquals(alice, app.asked().account)
    }

    /** A sign-in with the key that waited puts it to use again: nothing out of use is left to warn of. */
    @Test
    fun aKeyThatIsInUseAgainIsNotDoubtedAnyMore() = runTest {
        ownerKeys = { _, _ -> null }
        val app = started { it.outOfUse(alice) }
        assertNotNull(app.keys.logoutMessage(null, listOf(alice)))
        // the sign-in itself reads the account once; the nodes answer nothing after it
        var answers = 1
        ownerKeys = { node, user -> if (answers-- > 0) separate(node, user) else null }
        app.env.accounts.loginWithKey(alice, key(alice))
        idle()
        assertEquals(key(alice), app.stored().postingKey)
        assertTrue(app.stored().keysToCheck.isEmpty())
        assertNull(app.keys.logoutMessage(null, listOf(alice)))
    }

    /** Whoever sees such a pad has the app open. The lock screen anybody may read. */
    @Test
    fun aPinPadNamesTheOwnerKeysAWipeTakesButNotTheLockScreen() = runTest {
        val app = started(alice, bob, pin = true)
        val lock = app.env.appLock
        fun prompt() = assertNotNull(lock.current.prompt)
        fun lockScreenNamesNothing(why: String) {
            assertEquals(PinPurpose.UNLOCK, prompt().purpose, why)
            assertEquals(prompt().message, lock.padMessage(prompt()), why)
            assertEquals(AuthUiCopy.CLEAR_USER_DATA_CONFIRM, lock.forgotMessage(prompt()), why)
        }
        lockScreenNamesNothing("at the start")
        type(app)
        val goes = "Still stored here: the owner keys of @spike-alice and @spike-bob, or the ones before them. They go too, for good. Go on only if they are saved somewhere else."

        app.keys.show()
        idle()
        assertEquals(PinPurpose.VERIFY, prompt().purpose)
        assertEquals("${AuthUiCopy.CLEAR_USER_DATA_CONFIRM}\n\n$goes", lock.forgotMessage(prompt()))
        type(app, "0000")
        assertEquals(prompt().message, lock.padMessage(prompt()), "one more wrong PIN takes nothing yet")
        type(app, "0000")
        assertTrue(prompt().isLastAttempt)
        assertEquals("${prompt().message}\n\n$goes", lock.padMessage(prompt()))
        assertFalse("spike" in prompt().toString(), "no account in the pad's state")

        lock.lockIfEnabled()
        idle()
        assertTrue(prompt().isLastAttempt)
        lockScreenNamesNothing("locked again")
        // from here on nothing is wrong any more, and a settings pad ends in the same wipe
        type(app)
        lock.startChange()
        idle()
        assertEquals("${AuthUiCopy.CLEAR_USER_DATA_CONFIRM}\n\n$goes", lock.forgotMessage(prompt()))
        type(app)
        assertEquals(PinStep.NEW, prompt().step)
        assertEquals(prompt().message, lock.padMessage(prompt()), "a new PIN wipes nothing")
    }

    @Test
    fun aPinPadSaysNothingOfAnOwnerKeyThatIsNotThere() = runTest {
        ownerKeys = separate
        val app = started(pin = true)
        val lock = app.env.appLock
        type(app)
        lock.startDisable()
        idle()
        repeat(2) { type(app, "0000") }
        val prompt = assertNotNull(lock.current.prompt)
        assertTrue(prompt.isLastAttempt)
        assertEquals(prompt.message, lock.padMessage(prompt))
        assertEquals(AuthUiCopy.CLEAR_USER_DATA_CONFIRM, lock.forgotMessage(prompt))
    }

    /** A key that may be one is named too, in the sentence of its own. */
    @Test
    fun aPinPadNamesAKeyThatNobodyCouldCheckYet() = runTest {
        ownerKeys = { _, _ -> null }
        val app = started(pin = true) { it.outOfUse(alice) }
        type(app)
        app.env.appLock.startDisable()
        idle()
        val said = app.env.appLock.forgotMessage(assertNotNull(app.env.appLock.current.prompt))
        assertTrue(said.startsWith(AuthUiCopy.CLEAR_USER_DATA_CONFIRM + "\n\nA key stored here for @spike-alice may be the owner key."), said)
    }

    @Test
    fun aSignOutWhileTheNodesAreAskedEndsTheRemoval() = runTest {
        val app = started(alice, bob)
        show(app)
        val gate = holdNextAnswer()
        app.keys.askRemove()
        app.keys.confirmRemove(app.asked().id)
        testScheduler.runCurrent()
        assertTrue(app.keys.current.isRemoving)
        app.env.session.logout(alice)
        gate.complete(Unit)
        idle()
        assertNull(KeyVault(app.store).account(alice), "it did not come back")
        assertNull(app.notice, "there is nobody to tell")
        assertEquals(bob, app.asked().account)
        assertFalse(app.keys.current.isRemoving, "the next question starts afresh")
        assertEquals(key(bob), app.stored(bob).postingKey)
    }

    @Test
    fun anAnswerThatComesAfterTheSignOutAsksNothing() = runTest {
        val app = started { it.env.prefs.putString(OwnerKeysModel.CHECK, null) }
        val gate = CompletableDeferred<Unit>()
        var answered = false
        ownerKeys = { _, user ->
            gate.await()
            answered = true
            listOf(pub(user))
        }
        app.keys.check(alice)
        testScheduler.runCurrent()
        app.env.session.logout(alice)
        gate.complete(Unit)
        idle()
        assertTrue(answered)
        assertNull(app.keys.current.question)
        assertNull(app.toCheck)
    }

    @Test
    fun aWipeEndsTheQuestion() = runTest {
        val app = started(pin = true)
        type(app)
        app.asked()
        app.keys.show()
        idle()
        repeat(3) { type(app, "0000") }
        assertTrue(app.store.entries.keys.none { it.startsWith("account.") })
        assertNull(app.keys.current.question)
        assertNull(app.keys.logoutMessage(null, listOf(alice)))
        assertNull(app.toCheck)
    }

    @Test
    fun anAccountListThatCannotBeReadEndsNoQuestion() = runTest {
        val app = started { it.store.namesUnavailable = true }
        app.store.namesUnavailable = false
        app.keys.check(alice)
        idle()
        assertTrue(app.env.session.current.accounts.isEmpty(), "the list is still the one that failed")
        assertEquals(alice, app.asked().account)
    }

    @Test
    fun aKeyASignInReplacesStaysUntilItsUserSavedIt() = runTest {
        val app = started { it.env.prefs.putString(OwnerKeysModel.CHECK, null) }
        val fresh = signInWithAnotherKey(app)
        idle()
        assertEquals(alice to OwnerKeyKind.UNUSED, app.asked().run { account to kind })
        assertEquals(key(alice), show(app))
        confirm(app)
        assertFalse(key(alice) in app.store.getString("account.$alice")!!)
        assertEquals(fresh, app.stored().postingKey, "the sign-in stays")
        assertNull(app.keys.current.question)
        assertNull(app.notice, "the account can sign: nothing to tell")
    }

    /** Alice's posting key was changed, and the new one is signed in with: the old one is out of use. */
    private suspend fun signInWithAnotherKey(app: TestApp): String {
        val fresh = PrivateKey.fromSeed("ecency-native-owner-keys-test-fresh")
        postingKey = { fresh.publicKey().toString() }
        app.env.accounts.loginWithKey(alice, fresh.toWif())
        assertEquals(fresh.toWif() to listOf(key(alice)), app.stored().run { postingKey to keysToCheck })
        return fresh.toWif()
    }

    /** With HiveSigner or HiveAuth an account signs without its stored keys: one that goes is no loss for it. */
    @Test
    fun aKeyTheAccountDoesNotSignWithIsNoLossForIt() = runTest {
        val app = started()
        assertEquals(OwnerKeyKind.IN_USE, app.asked().kind)
        // the sign-in itself reads the account once; the nodes answer nothing after it
        val answer = ownerKeys
        var answers = 1
        ownerKeys = { node, user -> if (answers-- > 0) answer(node, user) else null }
        app.env.accounts.loginWithHiveAuth(HiveAuthLogin(alice, "hs-code-$alice", "has-key", "has-token", 4_000_000_000_000))
        idle()
        assertEquals(AuthType.HIVE_AUTH to key(alice), app.stored().run { authType to postingKey })
        assertEquals(OwnerKeyKind.UNUSED, app.asked().kind, "the words follow at once")
        ownerKeys = answer
        show(app)
        confirm(app)
        assertFalse(key(alice) in app.store.getString("account.$alice")!!)
        assertEquals("has-token", app.stored().hiveAuthToken, "the sign-in stays")
        assertFalse(KeyRole.POSTING in app.env.session.current.accounts.single().storedKeys, "the session shows it")
        assertNull(app.keys.current.question)
        assertNull(app.notice, "it signs as before: nothing to tell")
    }

    /** An owner authority can name two keys: each is told in its own words. */
    @Test
    fun aKeyWithARoleIsNotToldAsOneTheOldAppKept() = runTest {
        ownerKeys = { _, user -> listOf(pub(user), PrivateKey.publicKeyOf(ownerOf(user))!!) }
        for ((type, kind) in listOf(AuthType.POSTING_KEY to OwnerKeyKind.IN_USE, AuthType.HIVE_SIGNER to OwnerKeyKind.UNUSED)) {
            val app = started {
                it.keptByRn(alice)
                KeyVault(it.store).save(it.stored().copy(authType = type))
            }
            assertEquals(kind, app.asked().kind)
            app.keys.later(app.asked().id)
            idle()
            assertEquals(OwnerKeyKind.FROM_RN, app.asked().kind)
        }
    }

    @Test
    fun aReplacedKeyThatIsNotTheOwnerKeyGoesByItself() = runTest {
        ownerKeys = separate
        val app = started { it.env.prefs.putString(OwnerKeysModel.CHECK, null) }
        // the sign-in itself reads the account once; the nodes answer nothing after it
        var answers = 1
        ownerKeys = { node, user -> if (answers-- > 0) separate(node, user) else null }
        signInWithAnotherKey(app)
        idle()
        assertEquals(listOf(key(alice)), app.stored().keysToCheck, "nobody could say what it is")
        ownerKeys = { _, _ -> emptyList() }
        assertEquals(listOf(key(alice)), nextStart(app).stored().keysToCheck, "an owner authority without a key says nothing")
        ownerKeys = separate
        // the entry itself says that there is something to check
        app.env.prefs.putString(OwnerKeysModel.CHECK, null)
        val next = nextStart(app)
        assertEquals(emptyList(), next.stored().keysToCheck)
        assertNull(next.keys.current.question)
        assertNull(next.prompt)
    }

    private companion object {
        /** The head block's time. */
        const val DAY = 86_400_000L
        const val HEAD = "2026-12-29T12:00:00"
    }
}
