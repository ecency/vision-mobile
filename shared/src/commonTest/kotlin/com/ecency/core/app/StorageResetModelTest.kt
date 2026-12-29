package com.ecency.core.app

import com.ecency.core.api.rpc.HttpResult
import com.ecency.core.legacy.LegacyFixtures
import com.ecency.core.legacy.MapLegacyStorage
import com.ecency.core.secure.KeyVault
import com.ecency.core.secure.PinLock
import com.ecency.core.secure.SecureStoreException
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The blocking "sign in again" prompt after the secure storage lost its device key. */
class StorageResetModelTest {
    private fun TestScope.app(pin: String? = null): TestApp {
        val app = TestApp(this) { HttpResult(500, "") }
        app.signIn()
        if (pin != null) PinLock(KeyVault(app.store), 16).setPin(pin)
        return app
    }

    private fun TestScope.start(app: TestApp) {
        app.env.session.start()
        app.env.appLock.start()
        testScheduler.advanceUntilIdle()
    }

    @Test
    fun aLostKeyOpensThePromptAndNothingIsWipedUntilTheUserConfirms() = runTest {
        val app = app()
        start(app)
        assertFalse(app.env.storageReset.current.needed)
        val before = app.store.entries.keys.toSet()
        assertTrue(before.isNotEmpty())

        app.store.keyLost = true
        // any vault call meets it: here a read of the accounts
        runCatching { app.env.vault.vault.account(TestApp.USER) }
        testScheduler.advanceUntilIdle()

        assertTrue(app.env.storageReset.current.needed)
        // it cannot be closed: nothing works until the user confirmed
        app.env.storageReset.cancel()
        assertTrue(app.env.storageReset.current.needed)
        // the prompt alone removes nothing, however long it shows
        assertEquals(before, app.store.entries.keys.toSet())
        assertTrue(app.store.keyLost)
    }

    @Test
    fun confirmingWipesSignsOutAndAsksForTheLoginScreen() = runTest {
        val app = app(pin = "1234")
        app.store.keyLost = true
        val events = mutableListOf<AppEvent>()
        val collector = launch { app.env.events.collect { events += it } }
        // the start itself meets the lost key (the lock state cannot be read)
        start(app)
        val reset = app.env.storageReset
        assertTrue(reset.current.needed)
        assertTrue(events.none { it is AppEvent.DataWiped })

        reset.confirm()
        assertTrue(reset.current.working)
        testScheduler.advanceUntilIdle()

        assertEquals(StorageResetState(), reset.current)
        assertTrue(app.store.entries.keys.none { it.startsWith("account.") || it.startsWith("pin.") })
        assertFalse(app.store.keyLost)
        assertNull(app.env.session.current.username)
        // the lock is off and the app shows again
        assertFalse(app.env.appLock.current.hidesContent)
        assertFalse(app.env.appLock.current.enabled)
        assertEquals(listOf(AppEvent.DataWiped, AppEvent.SessionChanged(null), AppEvent.SignInAgain), events.filter { it is AppEvent.DataWiped || it is AppEvent.SessionChanged || it is AppEvent.SignInAgain })
        // the store works again: the next sign-in can be stored
        app.signIn("someone-else")
        assertEquals("someone-else", app.env.vault.vault.account("someone-else")?.username)
        collector.cancel()
    }

    /** A read that began before the reset may report the lost key when the reset is over: the question was answered. */
    @Test
    fun aReadFromBeforeTheResetDoesNotAskAgain() = runTest {
        val app = app()
        app.store.keyLost = true
        start(app)
        assertTrue(app.env.storageReset.current.needed)
        app.store.beforeGet = {
            app.store.beforeGet = null
            app.env.storageReset.confirm()
            testScheduler.advanceUntilIdle()
            assertFalse(app.store.keyLost)
            throw SecureStoreException.KeyInvalidated()
        }
        assertTrue(runCatching { app.env.vault.vault.account(TestApp.USER) }.exceptionOrNull() is SecureStoreException.KeyInvalidated)
        testScheduler.advanceUntilIdle()
        assertEquals(StorageResetState(), app.env.storageReset.current)

        // a key lost after the reset is asked about like the first one
        app.signIn()
        app.store.keyLost = true
        runCatching { app.env.vault.vault.account(TestApp.USER) }
        testScheduler.advanceUntilIdle()
        assertTrue(app.env.storageReset.current.needed)
    }

    /** Some phones report the key as gone for a moment and have it back later: the button removes nothing then. */
    @Test
    fun aKeyThatIsBackClosesThePromptAndTheAppOpensAsBefore() = runTest {
        val app = app(pin = "1234")
        app.store.keyLost = true
        val events = mutableListOf<AppEvent>()
        val collector = launch { app.env.events.collect { events += it } }
        start(app)
        assertTrue(app.env.storageReset.current.needed)
        val before = app.store.entries.keys.toSet()

        app.store.keyLost = false
        // an entry that is damaged on its own says nothing about the key
        app.store.failingReads["pin.failures"] = SecureStoreException.Corrupted("pin.failures")
        app.env.storageReset.confirm()
        testScheduler.advanceUntilIdle()

        assertEquals(StorageResetState(), app.env.storageReset.current)
        assertTrue(app.store.entries.keys.containsAll(before), "${app.store.entries.keys}")
        assertTrue(events.none { it is AppEvent.DataWiped || it is AppEvent.SignInAgain })
        // both starts the lost key stopped ran again: the PIN pad first, then the account
        assertTrue(app.env.appLock.current.isLocked)
        app.store.failingReads.clear()
        "1234".forEach { app.env.appLock.enterDigit(it.digitToInt()) }
        testScheduler.advanceUntilIdle()
        assertFalse(app.env.appLock.current.hidesContent)
        assertEquals(TestApp.USER, app.env.session.current.username)
        assertNull(app.env.session.current.error)
        collector.cancel()
    }

    @Test
    fun confirmingRemovesNothingWhileTheStoreCannotTell() = runTest {
        val app = app()
        start(app)
        val before = app.store.entries.keys.toSet()
        app.store.keyLost = true
        runCatching { app.env.vault.vault.account(TestApp.USER) }
        testScheduler.advanceUntilIdle()
        app.store.keyLost = false
        before.forEach { app.store.failingReads[it] = SecureStoreException.Unavailable(-1) }

        app.env.storageReset.confirm()
        testScheduler.advanceUntilIdle()

        val open = app.env.storageReset.current
        assertTrue(open.needed)
        assertFalse(open.working)
        assertEquals(StorageResetModel.FAILED, open.error)
        assertEquals(before, app.store.entries.keys.toSet())

        // the store answers again, and the key is gone: the next confirmation removes the accounts
        app.store.failingReads.clear()
        app.store.keyLost = true
        app.env.storageReset.confirm()
        testScheduler.advanceUntilIdle()
        assertEquals(StorageResetState(), app.env.storageReset.current)
        assertTrue(app.store.entries.keys.none { it.startsWith("account.") })
    }

    @Test
    fun thePromptSaysWhatTheButtonRemoves() {
        assertTrue("will be removed from this device" in StorageResetState(needed = true).message)
        assertTrue("you can remove them from this device" in StorageResetState(needed = true, asked = true).message)
        for (s in listOf(StorageResetState(), StorageResetState(asked = true))) assertTrue("drafts" in s.message)
    }

    // ---- a key that is there and never works: the cover offers the same removal ----

    /** Three starts that failed: the cover offers the removal. */
    private fun TestScope.failedStarts(app: TestApp) {
        start(app)
        repeat(2) {
            app.env.appLock.clearError()
            app.env.appLock.start()
            testScheduler.advanceUntilIdle()
        }
        assertTrue(app.env.appLock.current.offersReset)
    }

    @Test
    fun theRemovalIsAskedForConfirmedAndTheStorageWorksAgain() = runTest {
        val app = app(pin = "1234")
        val stored = app.store.entries.keys.toSet()
        val events = mutableListOf<AppEvent>()
        val collector = launch { app.env.events.collect { events += it } }
        app.store.keyFails = SecureStoreException.Unavailable(-1)
        val reset = app.env.storageReset
        start(app)
        reset.ask()
        assertFalse(reset.current.needed, "not offered after one failed start")
        failedStarts(app)

        // asking removes nothing, and the question can be closed again
        reset.ask()
        assertTrue(reset.current.needed && reset.current.asked)
        reset.cancel()
        assertEquals(StorageResetState(), reset.current)
        assertEquals(stored, app.store.entries.keys.toSet())
        assertTrue(app.env.appLock.current.offersReset)

        reset.ask()
        reset.confirm()
        reset.cancel()
        assertTrue(reset.current.working, "it runs, too late to cancel")
        testScheduler.advanceUntilIdle()
        assertEquals(StorageResetState(), reset.current)
        assertTrue(app.store.entries.keys.none { it.startsWith("account.") || it.startsWith("pin.") })
        val lock = app.env.appLock.current
        assertFalse(lock.hidesContent || lock.enabled || lock.hasAccounts)
        assertEquals(AppLockModel.WIPED_NOTICE, lock.notice)
        assertNull(lock.error)
        assertEquals(listOf(AppEvent.DataWiped, AppEvent.SessionChanged(null), AppEvent.SignInAgain), events)
        // a new key: the next sign-in is stored and reads
        app.signIn("someone-else")
        assertEquals("someone-else", app.env.vault.vault.account("someone-else")?.username)
        collector.cancel()
    }

    @Test
    fun anAskedRemovalReadsOnceMoreAndLeavesAStorageThatAnswers() = runTest {
        val app = app(pin = "1234")
        val stored = app.store.entries.keys.toSet()
        app.store.keyFails = SecureStoreException.Unavailable(-1)
        failedStarts(app)
        app.env.storageReset.ask()
        app.store.keyFails = null
        app.env.storageReset.confirm()
        testScheduler.advanceUntilIdle()
        assertEquals(StorageResetState(), app.env.storageReset.current)
        assertTrue(app.store.entries.keys.containsAll(stored))
        assertTrue(app.env.appLock.current.isLocked, "the PIN is in charge as before")
    }

    @Test
    fun aRefusedRemovalKeepsTheQuestionOpen() = runTest {
        val app = app()
        app.store.keyFails = SecureStoreException.Unavailable(-1)
        app.store.wipeUnavailable = true
        failedStarts(app)
        app.env.storageReset.ask()
        app.env.storageReset.confirm()
        testScheduler.advanceUntilIdle()
        val s = app.env.storageReset.current
        assertTrue(s.needed && s.asked && !s.working)
        assertEquals(StorageResetModel.FAILED, s.error)
        assertTrue(app.store.entries.keys.any { it.startsWith("account.") })
        app.env.storageReset.cancel()
        assertEquals(StorageResetState(), app.env.storageReset.current)
    }

    /** The vault never took these accounts, so what cannot be read any more is not all there is of them. */
    @Test
    fun whatTheOldAppStillHoldsComesOverAfterTheRemoval() = runTest {
        for (lost in listOf(true, false)) {
            val rn = MapLegacyStorage(mapOf("persist:root" to LegacyFixtures.PERSIST_ROOT, "user" to LegacyFixtures.USERS))
            val app = TestApp(this, legacy = LegacyMigrationSource(rn, LegacyFixtures.PIN_KEY, LegacyFixtures.DEFAULT_PIN)) { HttpResult(500, "") }
            // an import that was cut off after its first account, before the key was gone or stopped working
            app.store.putString("account.spike-has", "{}")
            if (lost) app.store.keyLost = true else app.store.keyFails = SecureStoreException.Unavailable(-1)
            val events = mutableListOf<AppEvent>()
            val collector = launch { app.env.events.collect { events += it } }
            if (lost) start(app) else {
                failedStarts(app)
                app.env.storageReset.ask()
            }
            assertTrue(app.env.storageReset.current.needed)
            assertEquals(LegacyFixtures.USERS, rn.values["user"])

            app.env.storageReset.confirm()
            testScheduler.advanceUntilIdle()

            assertEquals(StorageResetState(), app.env.storageReset.current)
            val vault = KeyVault(app.store)
            assertEquals(LegacyFixtures.POSTING_ONLY, vault.account("spike-posting")?.postingKey, "lost=$lost")
            assertTrue("spike-master" in vault.usernames() && "spike-has" in vault.usernames())
            assertTrue(app.env.session.current.isLoggedIn)
            // with the lock they had, and without a word about removed accounts or a new sign-in
            assertTrue(app.env.appLock.current.isLocked)
            assertNull(app.env.appLock.current.notice)
            assertTrue(events.none { it is AppEvent.SignInAgain })
            collector.cancel()
        }
    }

    @Test
    fun aLockTheOldAppLeftWithoutAnAccountDoesNotComeBack() = runTest {
        // the import ran long ago; the old app's storage still holds an entry it could not take, and the PIN that goes with it
        val rn = MapLegacyStorage(mapOf("persist:root" to LegacyFixtures.PERSIST_ROOT, "user" to LegacyFixtures.USERS))
        val app = TestApp(this, legacy = LegacyMigrationSource(rn, LegacyFixtures.PIN_KEY, LegacyFixtures.DEFAULT_PIN)) { HttpResult(500, "") }
        start(app)
        assertTrue(app.env.appLock.current.isLocked)
        assertTrue(rn.values.containsKey("user"), "the fixtures hold entries no import takes")
        app.store.keyLost = true
        runCatching { app.env.vault.vault.accounts() }
        testScheduler.advanceUntilIdle()
        app.env.storageReset.confirm()
        testScheduler.advanceUntilIdle()
        assertEquals(StorageResetState(), app.env.storageReset.current)
        assertTrue(app.env.vault.vault.usernames().isEmpty())
        assertFalse(app.env.appLock.current.enabled)
        assertFalse(PinLock(KeyVault(app.store), 16).isEnabled())
        assertTrue(rn.values.containsKey("user"), "the entry stays")
        assertTrue(KeyVault(app.store).legacyImported())
    }

    @Test
    fun anUnavailableOrCorruptedStoreNeverOpensThePrompt() = runTest {
        val app = app()
        start(app)
        val vault = app.env.vault.vault
        app.store.failingReads["account.${TestApp.USER}"] = SecureStoreException.Unavailable(-25308)
        assertTrue(runCatching { vault.account(TestApp.USER) }.exceptionOrNull() is SecureStoreException.Unavailable)
        app.store.failingReads["account.${TestApp.USER}"] = SecureStoreException.Corrupted("account.${TestApp.USER}")
        runCatching { vault.account(TestApp.USER) }
        app.store.namesUnavailable = true
        runCatching { vault.usernames() }
        testScheduler.advanceUntilIdle()

        assertFalse(app.env.storageReset.current.needed)
    }

    @Test
    fun confirmWithoutThePromptWipesNothing() = runTest {
        val app = app()
        start(app)
        val before = app.store.entries.keys.toSet()

        app.env.storageReset.confirm()
        testScheduler.advanceUntilIdle()

        assertEquals(before, app.store.entries.keys.toSet())
        assertEquals(TestApp.USER, app.env.session.current.username)
        assertFalse(app.env.storageReset.current.working)
    }

    @Test
    fun aWipeTheStoreRefusedKeepsThePromptForAnotherTry() = runTest {
        val app = app()
        start(app)
        app.store.keyLost = true
        runCatching { app.env.vault.vault.account(TestApp.USER) }
        testScheduler.advanceUntilIdle()
        app.store.wipeUnavailable = true

        app.env.storageReset.confirm()
        testScheduler.advanceUntilIdle()

        val failed = app.env.storageReset.current
        assertTrue(failed.needed)
        assertFalse(failed.working)
        assertEquals(StorageResetModel.FAILED, failed.error)

        app.store.wipeUnavailable = false
        app.env.storageReset.confirm()
        testScheduler.advanceUntilIdle()
        assertEquals(StorageResetState(), app.env.storageReset.current)
        assertTrue(app.store.entries.keys.none { it.startsWith("account.") })
    }
}
