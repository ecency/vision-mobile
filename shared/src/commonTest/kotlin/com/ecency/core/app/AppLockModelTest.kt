package com.ecency.core.app

import com.ecency.core.api.model.PostKey
import com.ecency.core.api.rpc.HttpResult
import com.ecency.core.hive.GoldenVectors
import com.ecency.core.l10n.L
import com.ecency.core.legacy.LegacyFixtures
import com.ecency.core.legacy.MapLegacyStorage
import com.ecency.core.secure.AuthType
import com.ecency.core.secure.BiometricBinder
import com.ecency.core.secure.KeyVault
import com.ecency.core.secure.PinCheck
import com.ecency.core.secure.PinLock
import com.ecency.core.secure.SecureStoreException
import com.ecency.core.secure.VaultAccount
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppLockModelTest {
    private fun TestScope.app(pin: String? = "1234"): TestApp {
        val app = TestApp(this) { HttpResult(500, "") }
        app.signIn()
        if (pin != null) PinLock(KeyVault(app.store), 16).setPin(pin)
        return app
    }

    private fun TestScope.started(app: TestApp): AppLockModel {
        app.env.session.start()
        app.env.appLock.start()
        testScheduler.advanceUntilIdle()
        return app.env.appLock
    }

    private fun TestScope.type(model: AppLockModel, pin: String) {
        pin.forEach { model.enterDigit(it.digitToInt()) }
        testScheduler.advanceUntilIdle()
    }

    @Test
    fun hidesContentUntilLoadedAndLocksAtStart() = runTest {
        val app = app()
        assertTrue(app.env.appLock.current.hidesContent)
        val lock = started(app)
        assertTrue(lock.current.isLocked)
        assertTrue(lock.current.hidesContent)
        assertEquals(TestApp.USER, lock.current.username)
        assertEquals("Enter PIN to unlock", lock.current.prompt!!.message)
        assertFalse(lock.current.prompt!!.canCancel)
        lock.cancel()
        assertTrue(lock.current.isLocked)
        type(lock, "1234")
        assertFalse(lock.current.isLocked)
        assertFalse(lock.current.hidesContent)
    }

    @Test
    fun noLockWhenOffOrSignedOut() = runTest {
        val off = started(app(pin = null))
        assertFalse(off.current.hidesContent)
        val app = TestApp(this) { HttpResult(500, "") }
        PinLock(KeyVault(app.store), 16).setPin("1234")
        assertFalse(started(app).current.isLocked)
    }

    @Test
    fun wrongTwiceWarnsAndTheThirdWipesAndSignsOut() = runTest {
        val app = app()
        val lock = started(app)
        val events = mutableListOf<AppEvent>()
        val collector = launch { app.env.events.collect { events += it } }
        app.env.localVotes.set(PostKey("a", "b"), LocalVote(10000, false))

        type(lock, "0000")
        val first = lock.current.prompt!!
        assertEquals("Enter PIN to unlock, 1 failed attempt", first.message)
        assertEquals(AppLockModel.INVALID_PIN, first.error)
        assertEquals(0, first.digits)
        assertFalse(first.isLastAttempt)

        type(lock, "1111")
        val second = lock.current.prompt!!
        assertEquals("Enter PIN to unlock, 2 failed attempts\nUser data will be wiped on next failed attempt", second.message)
        assertTrue(second.isLastAttempt)
        assertEquals(1, KeyVault(app.store).accounts().size)

        type(lock, "2222")
        assertNull(lock.current.prompt)
        assertFalse(lock.current.enabled)
        assertEquals(AppLockModel.WIPED_NOTICE, lock.current.notice)
        assertFalse(app.env.session.current.isLoggedIn)
        assertTrue(KeyVault(app.store).accounts().isEmpty())
        assertNull(app.env.localVotes.get(PostKey("a", "b")))
        assertEquals(listOf(AppEvent.DataWiped, AppEvent.SessionChanged(null)), events)
        collector.cancel()
    }

    @Test
    fun theCountShowsAgainAfterARestart() = runTest {
        val app = app()
        type(started(app), "0000")
        type(app.env.appLock, "0000")
        // new process: a new environment over the same store
        val again = TestApp(this) { HttpResult(500, "") }
        app.store.entries.forEach { (k, v) -> again.store.entries[k] = v }
        val lock = started(again)
        assertEquals(2, lock.current.prompt!!.failedAttempts)
        assertTrue(lock.current.prompt!!.message.endsWith(AppLockModel.RESET_WARNING))
        type(lock, "0000")
        assertTrue(KeyVault(again.store).accounts().isEmpty())
    }

    @Test
    fun locksAgainOnlyAfterTheTimeoutAway() = runTest {
        val app = app()
        val lock = started(app)
        type(lock, "1234")
        lock.onBackground()
        app.monotonic += 59_999
        lock.onForeground()
        testScheduler.advanceUntilIdle()
        assertFalse(lock.current.isLocked)
        lock.onBackground()
        app.monotonic += 60_000
        lock.onForeground()
        testScheduler.advanceUntilIdle()
        assertTrue(lock.current.isLocked)
        // a clock that went backwards locks too
        type(lock, "1234")
        lock.onBackground()
        app.monotonic -= 5
        lock.onForeground()
        testScheduler.advanceUntilIdle()
        assertTrue(lock.current.isLocked)
    }

    /** A window built again asks before its first frame; that is not the return yet, so the time away goes on. */
    @Test
    fun aWindowBuiltWhileAwayLocksInTimeAndDoesNotStopTheClock() = runTest {
        val app = app()
        val lock = started(app)
        type(lock, "1234")
        lock.lockIfAwayTooLong()
        assertFalse(lock.current.isLocked, "never away")
        lock.onBackground()
        app.monotonic += 30_000
        lock.lockIfAwayTooLong()
        assertFalse(lock.current.isLocked, "a short trip")
        app.monotonic += 30_000
        lock.onForeground()
        assertTrue(lock.current.isLocked, "a minute in all")
        type(lock, "1234")
        lock.onBackground()
        app.monotonic += 60_000
        lock.lockIfAwayTooLong()
        assertTrue(lock.current.hidesContent, "at once")
        // the return that follows asks no second time
        lock.onForeground()
        testScheduler.advanceUntilIdle()
        type(lock, "1234")
        lock.lockIfAwayTooLong()
        assertFalse(lock.current.isLocked)
    }

    @Test
    fun relockReplacesAnOpenSettingsFlow() = runTest {
        val app = app()
        val lock = started(app)
        type(lock, "1234")
        lock.startChange()
        testScheduler.advanceUntilIdle()
        type(lock, "1234")
        assertEquals(PinStep.NEW, lock.current.prompt!!.step)
        lock.onBackground()
        app.monotonic += 120_000
        lock.onForeground()
        testScheduler.advanceUntilIdle()
        assertEquals(PinPurpose.UNLOCK, lock.current.prompt!!.purpose)
    }

    @Test
    fun enableSetsAPinEnteredTwice() = runTest {
        val app = app(pin = null)
        val lock = started(app)
        lock.startEnable()
        testScheduler.advanceUntilIdle()
        assertEquals("Set new PIN", lock.current.prompt!!.message)
        type(lock, "4321")
        assertEquals("Write again", lock.current.prompt!!.message)
        type(lock, "4322")
        assertEquals(AppLockModel.NOT_MATCHED, lock.current.prompt!!.error)
        assertEquals(PinStep.NEW, lock.current.prompt!!.step)
        type(lock, "4321")
        type(lock, "4321")
        assertNull(lock.current.prompt)
        assertTrue(lock.current.enabled)
        assertTrue(PinLock(KeyVault(app.store), 16).isEnabled())
    }

    @Test
    fun enableOffersBiometricsFirstThenSetsTheBackingPinAndBindsThem() = runTest {
        val app = app(pin = null)
        val lock = started(app)
        var binds = 0
        lock.biometricBinder = BiometricBinder { binds++; BINDING }
        lock.startEnable(biometricAvailable = true)
        testScheduler.advanceUntilIdle()
        assertTrue(lock.current.biometricOffer)
        assertNull(lock.current.prompt, "the offer comes before any PIN pad")
        assertFalse(lock.current.hidesContent)
        lock.acceptBiometricOffer()
        testScheduler.advanceUntilIdle()
        assertFalse(lock.current.biometricOffer)
        assertEquals(AppLockModel.SET_BACKUP, lock.current.prompt!!.message)
        type(lock, "4321")
        assertTrue(lock.current.prompt!!.withBiometric)
        // a mismatch keeps the biometric flow
        type(lock, "4322")
        assertEquals(AppLockModel.SET_BACKUP, lock.current.prompt!!.message)
        assertEquals(0, binds, "nothing is bound before the PIN is confirmed")
        type(lock, "4321")
        type(lock, "4321")
        assertNull(lock.current.prompt)
        assertTrue(lock.current.enabled)
        assertTrue(lock.current.biometricEnabled, "biometrics are the default unlock")
        assertEquals(1, binds)
        assertEquals(AppLockModel.BIOMETRIC_ON_NOTICE, lock.current.notice)
        val pin = PinLock(KeyVault(app.store), 16)
        assertTrue(pin.isEnabled())
        assertTrue(pin.isBiometricEnabled())
        assertEquals(0, pin.failedAttempts())
        // the PIN backs it: the lock screen starts with biometrics, and three wrong PINs still wipe
        lock.lockIfEnabled()
        testScheduler.advanceUntilIdle()
        assertTrue(lock.current.autoStartsBiometric)
        repeat(PinLock.MAX_ATTEMPTS) { type(lock, "0000") }
        assertFalse(PinLock(KeyVault(app.store), 16).hasPin(), "wiped")
    }

    @Test
    fun usePinInsteadAndNoBiometricsSetAPinOnly() = runTest {
        val app = app(pin = null)
        val lock = started(app)
        lock.biometricBinder = BiometricBinder { BINDING }
        lock.startEnable(biometricAvailable = true)
        lock.usePinInstead()
        testScheduler.advanceUntilIdle()
        assertFalse(lock.current.biometricOffer)
        assertEquals("Set new PIN", lock.current.prompt!!.message)
        assertFalse(lock.current.prompt!!.withBiometric)
        type(lock, "4321")
        type(lock, "4321")
        assertTrue(lock.current.enabled)
        assertFalse(lock.current.biometricEnabled)
        assertEquals("PIN lock is on.", lock.current.notice)
    }

    @Test
    fun aCancelledOfferLeavesTheLockOffAndNoBiometricsGoesStraightToThePin() = runTest {
        val lock = started(app(pin = null))
        lock.startEnable(biometricAvailable = true)
        lock.cancel()
        assertFalse(lock.current.biometricOffer)
        assertNull(lock.current.prompt)
        lock.acceptBiometricOffer()
        testScheduler.advanceUntilIdle()
        assertNull(lock.current.prompt, "no offer, nothing to accept")
        assertFalse(lock.current.enabled)
        lock.startEnable(biometricAvailable = false)
        testScheduler.advanceUntilIdle()
        assertFalse(lock.current.biometricOffer)
        assertEquals("Set new PIN", lock.current.prompt!!.message)
    }

    @Test
    fun anotherPadReplacingAPinConfirmationAnswersItsCallerFalse() = runTest {
        val lock = started(app())
        type(lock, "1234")
        for (replace in listOf<(AppLockModel) -> Unit>({ it.startChange() }, { it.startEnable(biometricAvailable = true) })) {
            val result = kotlinx.coroutines.CompletableDeferred<Boolean>()
            val job = launch { result.complete(lock.verifyPin(whenOff = false)) }
            testScheduler.advanceUntilIdle()
            assertEquals(PinPurpose.VERIFY, lock.current.prompt?.purpose)
            replace(lock)
            testScheduler.advanceUntilIdle()
            assertTrue(result.isCompleted, "the caller is never left waiting")
            assertFalse(result.await())
            lock.cancel()
            testScheduler.advanceUntilIdle()
            job.cancel()
        }
    }

    @Test
    fun aBinderThatThrowsAfterThePinIsSetLeavesTheLockOnAndReported() = runTest {
        val app = app(pin = null)
        val lock = started(app)
        lock.biometricBinder = BiometricBinder { throw IllegalStateException("keystore unavailable") }
        lock.startEnable(biometricAvailable = true)
        lock.acceptBiometricOffer()
        testScheduler.advanceUntilIdle()
        type(lock, "4321")
        type(lock, "4321")
        assertNull(lock.current.prompt)
        assertTrue(lock.current.enabled, "the state follows the vault: the PIN is set")
        assertTrue(PinLock(KeyVault(app.store), 16).isEnabled())
        assertFalse(lock.current.biometricEnabled)
        assertEquals(AppLockModel.BIOMETRIC_UNAVAILABLE_NOTICE, lock.current.notice)
        assertNull(lock.current.error)
    }

    @Test
    fun aBiometricOfferWithNothingEnrolledAtBindLeavesThePinLockOnWithANotice() = runTest {
        val lock = started(app(pin = null))
        lock.biometricBinder = BiometricBinder { null } // enrollment removed between the prompt and the bind
        lock.startEnable(biometricAvailable = true)
        lock.acceptBiometricOffer()
        testScheduler.advanceUntilIdle()
        type(lock, "4321")
        type(lock, "4321")
        assertTrue(lock.current.enabled)
        assertFalse(lock.current.biometricEnabled)
        assertEquals(AppLockModel.BIOMETRIC_UNAVAILABLE_NOTICE, lock.current.notice)
    }

    @Test
    fun changeVerifiesTheOldPinThenTakesTheNewOne() = runTest {
        val app = app()
        val lock = started(app)
        type(lock, "1234")
        lock.startChange()
        testScheduler.advanceUntilIdle()
        type(lock, "9999")
        assertEquals(1, lock.current.prompt!!.failedAttempts)
        type(lock, "1234")
        type(lock, "5678")
        type(lock, "5678")
        assertNull(lock.current.prompt)
        assertEquals("PIN changed.", lock.current.notice)
        val pin = PinLock(KeyVault(app.store), 16)
        assertEquals(0, pin.failedAttempts())
        assertEquals(com.ecency.core.secure.PinCheck.Success, pin.verify("5678"))
    }

    @Test
    fun wrongPinsInSettingsFlowsCountTowardTheWipe() = runTest {
        val app = app()
        val lock = started(app)
        type(lock, "1234")
        lock.startDisable()
        testScheduler.advanceUntilIdle()
        type(lock, "0000")
        lock.cancel()
        lock.startBiometric(true)
        testScheduler.advanceUntilIdle()
        assertEquals(1, lock.current.prompt!!.failedAttempts)
        type(lock, "0000")
        lock.cancel()
        lock.startChange()
        testScheduler.advanceUntilIdle()
        type(lock, "0000")
        assertTrue(KeyVault(app.store).accounts().isEmpty())
        assertFalse(app.env.session.current.isLoggedIn)
    }

    @Test
    fun disableAndBiometricNeedThePin() = runTest {
        val app = app()
        val lock = started(app)
        lock.biometricBinder = BiometricBinder { BINDING }
        type(lock, "1234")
        lock.startBiometric(true)
        testScheduler.advanceUntilIdle()
        type(lock, "1234")
        assertTrue(lock.current.biometricEnabled)
        lock.startDisable()
        testScheduler.advanceUntilIdle()
        type(lock, "1234")
        assertFalse(lock.current.enabled)
        assertFalse(lock.current.biometricEnabled)
        assertEquals("PIN lock is off.", lock.current.notice)
    }

    @Test
    fun biometricUnlocksWithoutCountingOnlyOnTheLockScreen() = runTest {
        val app = app()
        PinLock(KeyVault(app.store), 16).setBiometricEnabled("1234", true) { BINDING }
        val lock = started(app)
        assertTrue(lock.current.offersBiometric)
        type(lock, "0000")
        lock.biometricSucceeded(BINDING)
        testScheduler.advanceUntilIdle()
        assertFalse(lock.current.isLocked)
        assertEquals(0, PinLock(KeyVault(app.store), 16).failedAttempts())
        // not a way around the PIN in settings flows
        lock.startDisable()
        testScheduler.advanceUntilIdle()
        lock.biometricSucceeded(BINDING)
        testScheduler.advanceUntilIdle()
        assertTrue(lock.current.enabled)
        assertEquals(PinPurpose.DISABLE, lock.current.prompt!!.purpose)
    }

    @Test
    fun aWipeRemovesThePrefsThatNameAnAccountAndKeepsTheDeviceSettings() = runTest {
        val app = app()
        val lock = started(app)
        val prefs = app.env.prefs
        val named = listOf(
            DigestModel.OFFERED_PREFIX + TestApp.USER, DigestModel.OFFERED_PREFIX + "someone-else",
            WavesOnboardingModel.key(TestApp.USER), "translate-dismissed:${PostKey("an-author", "a-post")}",
        )
        val kept = listOf(AppRating.FIRST_USE, AppRating.SESSIONS, AppRating.REQUESTED, WavesService.VOTE_WEIGHT_KEY, "feed.tabs")
        (named + kept).forEach { prefs.putString(it, "1") }
        assertTrue(named.all { key -> AccountPrefs.PREFIXES.any(key::startsWith) }, "the keys the models really write")

        lock.forgotPin()
        testScheduler.advanceUntilIdle()

        assertEquals(emptyList(), named.filter { prefs.getString(it) != null }, "nothing names an account after the wipe")
        assertEquals(kept, kept.filter { prefs.getString(it) == "1" })
    }

    @Test
    fun forgotPinWipes() = runTest {
        val app = app()
        val lock = started(app)
        lock.forgotPin()
        testScheduler.advanceUntilIdle()
        assertTrue(KeyVault(app.store).accounts().isEmpty())
        assertFalse(lock.current.isLocked)
        assertFalse(app.env.session.current.isLoggedIn)
    }

    /** The app after "Oh, I forgot it..." or the third wrong PIN: signed out, nothing of the accounts left, told once. */
    private fun assertWiped(app: TestApp, events: List<AppEvent>) {
        val lock = app.env.appLock.current
        assertNull(lock.prompt)
        assertNull(lock.error)
        assertFalse(lock.enabled || lock.hasAccounts || lock.hidesContent)
        assertEquals(AppLockModel.WIPED_NOTICE, lock.notice)
        assertFalse(app.env.session.current.isLoggedIn, "the session outlived the wipe")
        assertTrue(app.store.entries.keys.none { it.startsWith("account.") || it.startsWith("pin.") })
        assertEquals(listOf(AppEvent.DataWiped, AppEvent.SessionChanged(null)), events)
    }

    @Test
    fun aWipeWhoseImportMarkCannotBeWrittenSignsOutToo() = runTest {
        val ways = listOf<TestScope.(AppLockModel) -> Unit>(
            { it.forgotPin(); testScheduler.advanceUntilIdle() },
            { lock -> repeat(PinLock.MAX_ATTEMPTS) { type(lock, "0000") } },
        )
        for (wipe in ways) {
            val app = app()
            val lock = started(app)
            app.env.localDrafts.save(TestApp.USER, LocalDrafts.NEW_POST, LocalDraft(body = "private text", updated = 1))
            val events = mutableListOf<AppEvent>()
            val collector = launch { app.env.events.collect { events += it } }
            testScheduler.runCurrent()
            app.store.failingWrites["vault.meta"] = SecureStoreException.Unavailable(-1)
            wipe(lock)
            assertWiped(app, events)
            assertNull(app.env.localDrafts.load(TestApp.USER, LocalDrafts.NEW_POST), "a draft outlived the wipe")
            collector.cancel()
        }
    }

    @Test
    fun aRefusedWipeKeepsThePadAndOnlyTheRightPinOpens() = runTest {
        val app = app()
        val lock = started(app)
        app.store.wipeUnavailable = true
        lock.forgotPin()
        testScheduler.advanceUntilIdle()
        assertTrue(lock.current.isLocked)
        assertNotNull(lock.current.promptError)
        assertTrue(app.env.session.current.isLoggedIn, "nothing was removed, so the account is still there")
        type(lock, "9999")
        assertTrue(lock.current.isLocked, "a wrong PIN opened the app")
        type(lock, "1234")
        assertFalse(lock.current.hidesContent)
        assertEquals(TestApp.USER, app.env.session.current.username)
    }

    @Test
    fun anUnlockPadWithNeitherPinNorAccountLeftEndsSignedOut() = runTest {
        val app = app()
        val lock = started(app)
        val events = mutableListOf<AppEvent>()
        val collector = launch { app.env.events.collect { events += it } }
        testScheduler.runCurrent()
        // the vault lost everything behind the app's back; the session in memory still names the account
        app.store.entries.clear()
        assertTrue(app.env.session.current.isLoggedIn)
        // whether an account is stored cannot be read right now: that is no "none", the pad stays
        app.store.namesUnavailable = true
        type(lock, "9999")
        assertTrue(lock.current.isLocked)
        assertNotNull(lock.current.promptError)
        app.store.namesUnavailable = false
        type(lock, "9999")
        assertWiped(app, events)
        collector.cancel()
    }

    @Test
    fun aLockTurnedOffUnderItsPadOpensWithoutRemovingAnything() = runTest {
        val app = app()
        val lock = started(app)
        app.env.localDrafts.save(TestApp.USER, LocalDrafts.NEW_POST, LocalDraft(body = "kept text", updated = 1))
        val events = mutableListOf<AppEvent>()
        val collector = launch { app.env.events.collect { events += it } }
        testScheduler.runCurrent()
        // turned off with the right PIN in the settings while a relock came up: the pad is still there, the PIN is not
        app.env.pinLock.disable("1234")
        type(lock, "0000")
        assertFalse(lock.current.hidesContent)
        assertEquals(TestApp.USER, app.env.session.current.username)
        assertEquals("kept text", app.env.localDrafts.load(TestApp.USER, LocalDrafts.NEW_POST)?.body)
        assertTrue(events.none { it is AppEvent.DataWiped || it is AppEvent.SessionChanged })
        collector.cancel()
    }

    @Test
    fun aPinConfirmationWhosePinIsGoneAnswersFalse() = runTest {
        val app = app(pin = "1234")
        val lock = started(app)
        type(lock, "1234")
        var answer: Boolean? = null
        launch { answer = lock.verifyPin(whenOff = true) }
        testScheduler.advanceUntilIdle()
        assertTrue(lock.current.isVerifying)
        // the last account signed out meanwhile (its deletion went through), which turns the lock off
        app.env.pinLock.clearWithoutPin()
        type(lock, "1234")
        assertEquals(false, answer, "the caller still waits for its answer")
        assertNull(lock.current.prompt)
    }

    @Test
    fun retryAfterAFailedStartReadsTheAccountsAgainToo() = runTest {
        val app = app(pin = "1234")
        app.store.failingReads["vault.meta"] = SecureStoreException.Unavailable(-1)
        val events = mutableListOf<AppEvent>()
        val collector = launch { app.env.events.collect { events += it } }
        // both read the vault at the start of the app, and the store refuses both
        app.env.session.start()
        val lock = started(app)
        assertNotNull(lock.current.error)
        assertFalse(app.env.session.current.isLoggedIn)

        app.store.failingReads.clear()
        lock.clearError()
        lock.start()
        testScheduler.advanceUntilIdle()
        type(lock, "1234")
        assertFalse(lock.current.hidesContent)
        assertEquals(TestApp.USER, app.env.session.current.username, "the app opened signed out")
        assertNull(app.env.session.current.error)
        assertEquals(1, events.count { it is AppEvent.SessionChanged })
        collector.cancel()
    }

    // ---- a secure storage that keeps failing ----

    private fun TestScope.retry(lock: AppLockModel) {
        lock.clearError()
        assertFalse(lock.current.offersReset, "not while it tries again")
        lock.start()
        testScheduler.advanceUntilIdle()
    }

    @Test
    fun aStorageThatKeepsFailingOffersToRemoveFromTheThirdFailedStart() = runTest {
        val app = app(pin = "1234")
        val stored = app.store.entries.keys.toSet()
        app.store.keyFails = SecureStoreException.Unavailable(-1)
        val lock = started(app)
        for (failures in 1..4) {
            assertTrue(lock.current.hidesContent)
            assertEquals(L.native.appError.secureStorageCannotBeUsed, lock.current.error?.text)
            assertEquals(failures >= 3, lock.current.offersReset, "after $failures failed starts")
            if (failures < 4) retry(lock)
        }
        assertEquals(stored, app.store.entries.keys.toSet(), "offering removes nothing")
        // it works again: locked as before, and nothing is offered any more
        app.store.keyFails = null
        retry(lock)
        assertTrue(lock.current.isLocked)
        assertFalse(lock.current.offersReset)
        assertEquals(0, lock.current.failedStarts)
    }

    @Test
    fun aStorageClosedUntilTheDeviceIsUnlockedNeverOffersToRemove() = runTest {
        val app = app(pin = "1234")
        app.store.keyFails = SecureStoreException.Unavailable(-25308, untilUnlock = true)
        val lock = started(app)
        repeat(4) { retry(lock) }
        assertNotNull(lock.current.error)
        assertFalse(lock.current.offersReset)
    }

    /** A second launch over the same storage and preferences. */
    private fun TestScope.nextLaunch(before: TestApp, rn: MapLegacyStorage): TestApp = legacyApp(storage = rn).also { next ->
        next.env.prefs = before.env.prefs
        before.store.entries.forEach { (k, v) -> next.store.entries[k] = v }
    }

    @Test
    fun aFreshInstallOpensThoughTheStorageTakesNoWrite() = runTest {
        val rn = MapLegacyStorage()
        val app = legacyApp(storage = rn)
        app.store.keyFails = SecureStoreException.Unavailable(-1)
        app.store.newKeyFails = true
        val lock = started(app)
        assertNull(lock.current.error, "nothing is stored that the cover could guard")
        assertFalse(lock.current.hidesContent)
        assertNull(lock.current.notice)
        assertTrue(app.store.entries.isEmpty())
        // the next launch, with a storage that works, is an ordinary first one
        val next = nextLaunch(app, rn)
        assertFalse(started(next).current.hidesContent)
        assertTrue(KeyVault(next.store).legacyImported())
    }

    @Test
    fun theOldAppsAccountsStayWhereTheyAreWhileTheStorageTakesNone() = runTest {
        val rn = MapLegacyStorage(mapOf("persist:root" to LegacyFixtures.PERSIST_ROOT, "user" to LegacyFixtures.USERS, "auth" to "{}"))
        val untouched = rn.values.toMap()
        val app = legacyApp(storage = rn)
        app.store.keyFails = SecureStoreException.Unavailable(-1)
        app.store.newKeyFails = true
        app.env.session.start()
        val lock = started(app)
        // the accounts wait: Retry first
        repeat(2) {
            assertTrue(lock.current.hidesContent)
            assertNotNull(lock.current.error)
            assertFalse(lock.current.offersReset)
            retry(lock)
        }
        // nothing is stored that the cover could guard: the app opens signed out and says so, the old data stays
        assertFalse(lock.current.hidesContent)
        assertNull(lock.current.error)
        assertEquals(AppLockModel.IMPORT_FAILED_NOTICE, lock.current.notice)
        assertFalse(app.env.session.current.isLoggedIn)
        assertEquals(untouched, rn.values.toMap())

        // told once: the next launch does not hold the user up again
        val second = nextLaunch(app, rn)
        second.store.keyFails = SecureStoreException.Unavailable(-1)
        second.store.newKeyFails = true
        val again = started(second)
        assertFalse(again.current.hidesContent)
        assertNull(again.current.notice)
        assertEquals(untouched, rn.values.toMap())

        // and a launch whose storage works brings the accounts over, with their lock
        val third = nextLaunch(second, rn)
        third.env.session.start()
        val works = started(third)
        assertTrue(works.current.isLocked)
        assertTrue(third.env.session.current.isLoggedIn)
        assertTrue("spike-posting" in KeyVault(third.store).usernames())
        assertTrue(KeyVault(third.store).legacyImported())
    }

    /** The third wrong PIN: nothing of the old app says whose phone it was. */
    @Test
    fun theWipeTakesTheOldAppsNamesAndTextsToo() = runTest {
        val rn = MapLegacyStorage(
            mapOf(
                "persist:root" to LegacyFixtures.PERSIST_ROOT, "user" to LegacyFixtures.USERS,
                "draft" to """[{"username":"spike-master","body":"an old text"}]""", "REACT_QUERY_OFFLINE_CACHE" to """{"clientState":{"queries":[]}}""",
            ),
        )
        val app = legacyApp(storage = rn)
        app.env.session.start()
        val lock = started(app)
        assertTrue(lock.current.isLocked)
        repeat(PinLock.MAX_ATTEMPTS) { type(lock, "0000") }
        assertTrue(KeyVault(app.store).accounts().isEmpty())
        assertEquals(setOf("persist:root"), rn.values.keys)
        assertFalse("spike-" in rn.values.getValue("persist:root"))
        // the phone's own settings are no one's
        assertTrue("en-US" in rn.values.getValue("persist:root"))
    }

    @Test
    fun signingOutTheLastAccountTurnsTheLockOff() = runTest {
        val app = app()
        val lock = started(app)
        type(lock, "1234")
        app.env.session.signOut()
        testScheduler.advanceUntilIdle()
        assertFalse(lock.current.enabled)
        assertFalse(PinLock(KeyVault(app.store), 16).hasPin())
    }

    @Test
    fun deleteDigitAndInputWhileChecking() = runTest {
        val app = app()
        val lock = started(app)
        lock.enterDigit(1)
        lock.enterDigit(2)
        lock.deleteDigit()
        assertEquals(1, lock.current.prompt!!.digits)
        lock.enterDigit(2)
        lock.enterDigit(3)
        lock.enterDigit(4)
        // checking now: further input is ignored
        lock.enterDigit(9)
        assertTrue(lock.current.prompt!!.isChecking)
        testScheduler.advanceUntilIdle()
        assertFalse(lock.current.isLocked)
    }

    private fun TestScope.unlocked(): TestApp {
        val app = app()
        type(started(app), "1234")
        check(!app.env.appLock.current.hidesContent)
        return app
    }

    private fun relock(app: TestApp) {
        app.env.appLock.onBackground()
        app.monotonic += 60_000
        app.env.appLock.onForeground()
    }

    @Test
    fun relockHidesContentSynchronously() = runTest {
        val app = unlocked()
        relock(app)
        // no scheduler step: the content must be hidden in the same frame as the foreground event
        assertTrue(app.env.appLock.current.hidesContent, "content visible between onForeground and the async prompt")
        assertTrue(app.env.appLock.current.isLocked)
    }

    @Test
    fun relockShowsTheStoredCountOnceRead() = runTest {
        val app = unlocked()
        PinLock(KeyVault(app.store), 16).verify("0000") // counted outside the model
        relock(app)
        assertEquals(0, app.env.appLock.current.prompt!!.failedAttempts)
        testScheduler.advanceUntilIdle()
        assertEquals(1, app.env.appLock.current.prompt!!.failedAttempts)
    }

    @Test
    fun inFlightWrongSettingsCheckDoesNotUndoRelock() = runTest {
        val app = unlocked()
        val lock = app.env.appLock
        lock.startDisable()
        testScheduler.advanceUntilIdle()
        "0000".forEach { lock.enterDigit(it.digitToInt()) } // check queued, not run
        relock(app)
        testScheduler.advanceUntilIdle()
        assertTrue(lock.current.isLocked, "prompt now: ${lock.current.prompt}")
        // the settings attempt still counted, and the lock screen shows it
        assertEquals(1, lock.current.prompt!!.failedAttempts)
    }

    @Test
    fun inFlightRightSettingsCheckDoesNotUndoRelock() = runTest {
        val app = unlocked()
        val lock = app.env.appLock
        lock.biometricBinder = BiometricBinder { BINDING }
        lock.startBiometric(true)
        testScheduler.advanceUntilIdle()
        "1234".forEach { lock.enterDigit(it.digitToInt()) }
        relock(app)
        testScheduler.advanceUntilIdle()
        assertTrue(lock.current.isLocked, "prompt now: ${lock.current.prompt}")
        assertTrue(lock.current.biometricEnabled)
    }

    @Test
    fun aCheckTypedWhileAnotherRunsIsDropped() = runTest {
        val app = unlocked()
        val lock = app.env.appLock
        lock.startDisable()
        testScheduler.advanceUntilIdle()
        "0000".forEach { lock.enterDigit(it.digitToInt()) } // settings check in flight
        relock(app)
        "1234".forEach { lock.enterDigit(it.digitToInt()) } // typed on the relock pad before it settled
        testScheduler.advanceUntilIdle()
        // never two checks at once: the second entry was dropped, the pad cleared for a new try
        assertTrue(lock.current.isLocked)
        assertEquals(0, lock.current.prompt!!.digits)
        assertEquals(1, PinLock(KeyVault(app.store), 16).failedAttempts())
        type(lock, "1234")
        assertFalse(lock.current.isLocked)
    }

    @Test
    fun aStaleSettingsResultNeverReplacesTheLockPrompt() = runTest {
        val app = unlocked()
        val lock = app.env.appLock
        lock.startChange()
        testScheduler.advanceUntilIdle()
        "1234".forEach { lock.enterDigit(it.digitToInt()) } // success would move the flow to NEW
        relock(app)
        testScheduler.advanceUntilIdle()
        assertEquals(PinPurpose.UNLOCK, lock.current.prompt!!.purpose)
        assertEquals(PinStep.CURRENT, lock.current.prompt!!.step)
    }

    @Test
    fun coldStartLocksWhileAnyAccountRemains() = runTest {
        val app = TestApp(this) { HttpResult(500, "") }
        val vault = KeyVault(app.store)
        vault.save(VaultAccount("other-acct", AuthType.POSTING_KEY, postingKey = GoldenVectors.WIF))
        app.signIn()
        PinLock(vault, 16).setPin("1234")
        vault.remove(TestApp.USER) // the current account signed out, another one with keys remains
        val lock = AppLockModel(app.env)
        lock.start()
        testScheduler.advanceUntilIdle()
        assertTrue(lock.current.hidesContent, "keys on device, lock on, but app opens unlocked")
        type(lock, "1234")
        lock.onBackground()
        app.monotonic += 60_000
        lock.onForeground()
        assertTrue(lock.current.isLocked, "relock skipped while no account is current")
    }

    @Test
    fun autoBiometricOncePerLock() = runTest {
        val app = app()
        PinLock(KeyVault(app.store), 16).setBiometricEnabled("1234", true) { BINDING }
        val lock = started(app)
        assertTrue(lock.current.autoStartsBiometric)
        lock.consumeAutoBiometric()
        assertFalse(lock.current.autoStartsBiometric)
        assertTrue(lock.current.offersBiometric)
        type(lock, "0000")
        // a wrong PIN shows the pad again but never re-fires the prompt
        assertTrue(lock.current.offersBiometric)
        assertFalse(lock.current.autoStartsBiometric)
        type(lock, "1234")
        relock(app)
        assertTrue(lock.current.autoStartsBiometric)
    }

    @Test
    fun aChangedEnrollmentTurnsBiometricsOffAndKeepsTheLock() = runTest {
        val app = app()
        PinLock(KeyVault(app.store), 16).setBiometricEnabled("1234", true) { BINDING }
        val lock = started(app)
        lock.biometricSucceeded("someone-else-enrolled")
        testScheduler.advanceUntilIdle()
        assertTrue(lock.current.isLocked)
        assertFalse(lock.current.biometricEnabled)
        assertFalse(lock.current.offersBiometric)
        assertEquals(AppLockModel.BIOMETRIC_CHANGED_NOTICE, lock.current.notice)
        assertFalse(lock.current.prompt!!.isChecking)
        type(lock, "1234")
        assertFalse(lock.current.isLocked)
    }

    @Test
    fun anInvalidatedKeyTurnsBiometricsOff() = runTest {
        val app = app()
        PinLock(KeyVault(app.store), 16).setBiometricEnabled("1234", true) { BINDING }
        val lock = started(app)
        lock.biometricInvalidated()
        testScheduler.advanceUntilIdle()
        assertTrue(lock.current.isLocked)
        assertFalse(lock.current.biometricEnabled)
        assertFalse(PinLock(KeyVault(app.store), 16).isBiometricEnabled())
        assertEquals(AppLockModel.BIOMETRIC_CHANGED_NOTICE, lock.current.notice)
    }

    @Test
    fun biometricsWithoutABinderStayOff() = runTest {
        val app = unlocked()
        val lock = app.env.appLock
        lock.startBiometric(true)
        testScheduler.advanceUntilIdle()
        type(lock, "1234")
        assertFalse(lock.current.biometricEnabled)
        assertEquals(AppLockModel.BIOMETRIC_UNAVAILABLE_NOTICE, lock.current.notice)
    }

    @Test
    fun changeKeepsOnlyAVerifiedFlagAndARelockEndsIt() = runTest {
        val app = unlocked()
        val lock = app.env.appLock
        lock.startChange()
        testScheduler.advanceUntilIdle()
        type(lock, "1234")
        type(lock, "5678")
        relock(app)
        type(lock, "1234") // unlock with the old PIN
        assertFalse(lock.current.isLocked)
        assertEquals(PinCheck.Success, PinLock(KeyVault(app.store), 16).verify("1234"))
    }

    // RN migration at start

    private fun TestScope.legacyApp(root: String = LegacyFixtures.PERSIST_ROOT, storage: MapLegacyStorage? = null): TestApp {
        val rn = storage ?: MapLegacyStorage(mapOf("persist:root" to root, "user" to LegacyFixtures.USERS))
        return TestApp(this, legacy = LegacyMigrationSource(rn, LegacyFixtures.PIN_KEY, LegacyFixtures.DEFAULT_PIN)) { HttpResult(500, "") }
    }

    /** Every notice queued, oldest first, each dismissed as it is read. */
    private fun drainNotices(app: TestApp): List<AccountNotice> = buildList {
        while (true) {
            val n = app.env.accountNotices.current.notice ?: break
            add(n)
            app.env.accountNotices.dismiss(n.id)
        }
    }

    @Test
    fun anRnPostingKeyThatIsAlsoTheOwnerKeyIsAskedAboutUntilItsUserSavedIt() = runTest {
        // RN signs in with one WIF that is both owner and posting: it stores it as the posting key, the owner key empty
        val shared = com.ecency.core.hive.PrivateKey.fromWif(LegacyFixtures.POSTING_ONLY).publicKey().toString()
        val other = com.ecency.core.hive.PrivateKey.fromSeed("ecency-native-owner-check-other").publicKey().toString()
        var chainUp = false
        fun auth(key: String) = """{"weight_threshold":1,"account_auths":[],"key_auths":[["$key",1]]}"""
        val handler: suspend com.ecency.core.api.FakeTransport.(com.ecency.core.api.Sent) -> HttpResult = { req ->
            when {
                req.method != "condenser_api.get_accounts" -> HttpResult(500, "")
                !chainUp -> HttpResult(500, "")
                "\"spike-posting\"" in req.body -> com.ecency.core.api.FakeTransport.result(
                    req, """[{"name":"spike-posting","owner":${auth(shared)},"active":${auth(other)},"posting":${auth(shared)},"memo_key":"$other"}]""",
                )
                else -> com.ecency.core.api.FakeTransport.result(req, "[]")
            }
        }
        val rn = MapLegacyStorage(mapOf("persist:root" to LegacyFixtures.PERSIST_ROOT, "user" to LegacyFixtures.USERS))
        val first = TestApp(this, legacy = LegacyMigrationSource(rn, LegacyFixtures.PIN_KEY, LegacyFixtures.DEFAULT_PIN), handler = handler)
        first.env.session.start()
        first.env.appLock.start()
        testScheduler.advanceUntilIdle()
        // the node is not reachable at this start: nothing is known about the key yet
        assertEquals(LegacyFixtures.POSTING_ONLY, KeyVault(first.store).account("spike-posting")!!.postingKey, "imported as RN stored it")
        assertNull(first.env.ownerKeys.current.question)

        // a start that reads the chain finds that it is the owner key too: its user is asked, at every start until it is saved
        chainUp = true
        fun next(before: TestApp): TestApp = TestApp(this, handler = handler).also {
            it.store.entries.putAll(before.store.entries)
            it.env.prefs = before.env.prefs
            it.env.session.start()
            it.env.appLock.start()
            testScheduler.advanceUntilIdle()
        }
        assertEquals("spike-posting", next(first).env.ownerKeys.current.question?.account)
        val second = next(first)
        val asked = assertNotNull(second.env.ownerKeys.current.question)
        assertEquals("spike-posting", asked.account)
        assertEquals(LegacyFixtures.POSTING_ONLY, KeyVault(second.store).account("spike-posting")!!.postingKey)
        assertTrue(drainNotices(second).none { it.kind == AccountNoticeKind.KEY_SHARED_WITH_OWNER })
        type(second.env.appLock, LegacyFixtures.UNLOCK_PIN)
        second.env.ownerKeys.show()
        testScheduler.advanceUntilIdle()
        type(second.env.appLock, LegacyFixtures.UNLOCK_PIN)
        assertEquals(LegacyFixtures.POSTING_ONLY, second.env.ownerKeys.current.shown?.text)
        second.env.ownerKeys.askRemove()
        second.env.ownerKeys.confirmRemove(asked.id)
        testScheduler.advanceUntilIdle()
        assertNull(KeyVault(second.store).account("spike-posting")!!.postingKey, "the owner key does not stay in the vault")
        assertFalse(com.ecency.core.hive.KeyRole.POSTING in second.env.session.current.accounts.single { it.username == "spike-posting" }.storedKeys, "the session shows it")
        val told = drainNotices(second).filter { it.kind == AccountNoticeKind.KEY_SHARED_WITH_OWNER }
        assertEquals(listOf("spike-posting"), told.map { it.account })
        assertEquals(
            "@spike-posting's key is also its owner key, so the app does not keep it. Sign in with HiveSigner or HiveAuth, or give the posting and active roles their own keys.",
            told.single().body,
        )

        // told once: a later start neither asks the chain again nor shows it
        val third = next(second)
        assertTrue(drainNotices(third).none { it.kind == AccountNoticeKind.KEY_SHARED_WITH_OWNER })
        assertNull(third.env.ownerKeys.current.question)
        assertTrue(third.transport.sent.none { it.method == "condenser_api.get_accounts" && "spike-posting" in it.body })
    }

    @Test
    fun aPasswordsOwnerKeyIsAskedAboutAfterTheUpdate() = runTest {
        fun auth(wif: String) = """{"weight_threshold":1,"account_auths":[],"key_auths":[["${com.ecency.core.hive.PrivateKey.fromWif(wif).publicKey()}",1]]}"""
        val rn = MapLegacyStorage(mapOf("persist:root" to LegacyFixtures.PERSIST_ROOT, "user" to LegacyFixtures.USERS))
        fun app(from: TestApp? = null) = TestApp(this, legacy = LegacyMigrationSource(rn, LegacyFixtures.PIN_KEY, LegacyFixtures.DEFAULT_PIN)) { req ->
            if (req.method != "condenser_api.get_accounts") HttpResult(500, "")
            else com.ecency.core.api.FakeTransport.result(
                req,
                if ("\"spike-master\"" !in req.body) "[]" else {
                    """[{"name":"spike-master","owner":${auth(LegacyFixtures.OWNER)},"active":${auth(LegacyFixtures.ACTIVE)},"posting":${auth(LegacyFixtures.POSTING)},""" +
                        """"memo_key":"${com.ecency.core.hive.PrivateKey.fromWif(LegacyFixtures.MEMO).publicKey()}"}]"""
                },
            )
        }.also {
            from?.let { before -> it.store.entries.putAll(before.store.entries); it.env.prefs = before.env.prefs }
            it.env.rootPrompts
            it.env.session.start()
            it.env.appLock.start()
            testScheduler.advanceUntilIdle()
        }
        val first = app()
        assertNull(first.env.rootPrompts.current.prompt, "the lock comes first")
        type(first.env.appLock, LegacyFixtures.UNLOCK_PIN)
        testScheduler.advanceUntilIdle()
        assertEquals(RootPrompt.OWNER_KEY, first.env.rootPrompts.current.prompt)
        val asked = assertNotNull(first.env.ownerKeys.current.question)
        assertEquals("spike-master" to OwnerKeyKind.FROM_RN, asked.account to asked.kind)
        first.env.ownerKeys.show()
        testScheduler.advanceUntilIdle()
        type(first.env.appLock, LegacyFixtures.UNLOCK_PIN)
        testScheduler.advanceUntilIdle()
        assertEquals(LegacyFixtures.OWNER, first.env.ownerKeys.current.shown?.text)
        first.env.ownerKeys.askRemove()
        first.env.ownerKeys.confirmRemove(asked.id)
        testScheduler.advanceUntilIdle()
        fun stored(of: TestApp) = KeyVault(of.store).account("spike-master")!!.run { listOf(postingKey, activeKey, memoKey) + keysToCheck }
        val rest = listOf(LegacyFixtures.POSTING, LegacyFixtures.ACTIVE, LegacyFixtures.MEMO)
        assertEquals(rest, stored(first))
        assertNull(first.env.ownerKeys.current.question)
        val next = app(from = first)
        type(next.env.appLock, LegacyFixtures.UNLOCK_PIN)
        testScheduler.advanceUntilIdle()
        assertNull(next.env.ownerKeys.current.question)
        assertEquals(rest, stored(next))
    }

    /** An RN entry held back so far opens at a later start and gives the account a key it lacked: that one is looked at too. */
    @Test
    fun aKeyAnAccountGetsAtALaterStartIsLookedAt() = runTest {
        val shared = com.ecency.core.hive.PrivateKey.fromWif(LegacyFixtures.POSTING_ONLY).publicKey().toString()
        fun auth(key: String) = """{"weight_threshold":1,"account_auths":[],"key_auths":[["$key",1]]}"""
        val rn = MapLegacyStorage(mapOf("persist:root" to LegacyFixtures.PERSIST_ROOT, "user" to LegacyFixtures.USERS))
        val app = TestApp(this, legacy = LegacyMigrationSource(rn, LegacyFixtures.PIN_KEY, LegacyFixtures.DEFAULT_PIN)) { req ->
            if (req.method != "condenser_api.get_accounts") HttpResult(500, "")
            else com.ecency.core.api.FakeTransport.result(
                req, """[{"name":"spike-posting","owner":${auth(shared)},"active":${auth(shared)},"posting":${auth(shared)},"memo_key":"$shared"}]""",
            )
        }
        val vault = KeyVault(app.store)
        vault.save(VaultAccount("spike-posting", AuthType.POSTING_KEY, accessToken = "t"))
        vault.setCurrentUsername("spike-posting")
        app.store.putString("legacy.kept", """["spike-posting"]""")
        vault.markLegacyImported()
        app.env.session.start()
        app.env.appLock.start()
        testScheduler.advanceUntilIdle()
        assertEquals(LegacyFixtures.POSTING_ONLY, vault.account("spike-posting")?.postingKey)
        assertTrue(com.ecency.core.hive.KeyRole.POSTING in app.env.session.current.accounts.single().storedKeys, "the session knows the key")
        assertEquals("spike-posting", app.env.ownerKeys.current.question?.account)
    }

    /** #3611: an RN account the import could not take (an owner key only, or nothing it could decrypt) is named once. */
    @Test
    fun anAccountTheImportKeptBackIsNamedOnceWithALogInAction() = runTest {
        fun TestScope.restart(from: TestApp): TestApp = TestApp(this) { HttpResult(500, "") }.also {
            it.store.entries.putAll(from.store.entries)
            it.env.prefs = from.env.prefs
            it.env.session.start()
            it.env.appLock.start()
            testScheduler.advanceUntilIdle()
        }
        fun keptBack(app: TestApp) = buildList {
            while (true) {
                val n = app.env.accountNotices.current.notice?.takeIf { it.kind == AccountNoticeKind.NOT_IMPORTED } ?: break
                add(n)
                app.env.accountNotices.dismiss(n.id)
            }
        }
        val first = legacyApp()
        first.env.session.start()
        first.env.appLock.start()
        testScheduler.advanceUntilIdle()
        // the fixtures' RN data holds an account with no credential and one with only an owner key
        val notice = assertNotNull(first.env.accountNotices.current.notice, "the kept back accounts are named")
        assertEquals(AccountNoticeKind.NOT_IMPORTED, notice.kind)
        assertTrue(notice.account in setOf("spike-legacy", "spike-owner"), notice.account)
        assertEquals(AccountNoticeCopy.notImported(notice.account), notice.body)
        assertTrue("@${notice.account}" in notice.body, notice.body)
        assertEquals(AccountNoticeCopy.LOG_IN, notice.action)
        assertEquals(1, first.env.accountNotices.current.queued, "one notice per account")
        // the app ended before the user saw them: both come back at the next start
        val second = restart(first)
        assertEquals(listOf("spike-legacy", "spike-owner"), keptBack(second).map { it.account }.sorted())
        // dismissed: never again
        assertTrue(keptBack(restart(second)).isEmpty())

        // an account the user signs in to meanwhile needs no notice any more
        val other = legacyApp()
        other.env.session.start()
        other.env.appLock.start()
        testScheduler.advanceUntilIdle()
        val chosen = other.env.accountNotices.current.notice!!
        // the alert closed first (as SwiftUI may do): the button still opens the login for that account
        other.env.accountNotices.dismiss(chosen.id)
        other.env.accountNotices.logIn(chosen)
        assertEquals(chosen.account, other.env.session.current.loginPrefill, "the login screen opens for that account")
        val rest = keptBack(other).map { it.account }
        assertEquals(listOf("spike-legacy", "spike-owner") - chosen.account, rest)
        assertTrue(keptBack(restart(other)).isEmpty(), "the one the user went to log in to is not named again")

        // signing in as a kept back account drops its notice, unseen or not (#3648 review)
        val third = legacyApp()
        third.env.session.start()
        third.env.appLock.start()
        testScheduler.advanceUntilIdle()
        KeyVault(third.store).save(VaultAccount("spike-legacy", AuthType.POSTING_KEY, postingKey = AppTestKeys.wif("spike-legacy", com.ecency.core.hive.KeyRole.POSTING)))
        third.env.session.start()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("spike-owner"), keptBack(third).map { it.account }, "only the account still missing")
        assertFalse("spike-legacy" in third.env.prefs.getString(AccountNoticesModel.NOT_IMPORTED_NOTICE).orEmpty())
        // a wipe leaves no names behind
        third.env.emit(AppEvent.DataWiped)
        testScheduler.advanceUntilIdle()
        assertNull(third.env.prefs.getString(AccountNoticesModel.NOT_IMPORTED_TOLD))
        assertNull(third.env.prefs.getString(AccountNoticesModel.NOT_IMPORTED_NOTICE))
    }

    /** Preferences as the platforms keep them: what the app wrote is on the disk later, or once it asks for it ([flush]). */
    private class LatePrefs : Prefs {
        private val memory = InMemoryPrefs()
        var disk = emptyMap<String, String>()
            private set

        override fun getString(key: String) = memory.getString(key)
        override fun putString(key: String, value: String?) = memory.putString(key, value)
        override fun keys() = memory.keys()
        override fun flush() { disk = keys().associateWith { memory.getString(it).orEmpty() } }
    }

    /**
     * The app ended during its first start after the update, after any one of that start's writes. Opened again on what the
     * phone holds then, it is signed in, locked, names the accounts that did not come along and has the others checked for
     * an owner key, as after a first start nothing disturbed.
     */
    @Test
    fun aFirstStartThatWasCutOffIsMadeUpForByTheNext() = runTest {
        class Phone(val lastWrite: String, val secure: Map<String, ByteArray>, val prefs: Map<String, String>, val rn: Map<String, String>)

        // the fixtures' accounts, one with a memo key alone and one whose active key is the owner key RN also stored
        val users = Json.parseToJsonElement(LegacyFixtures.USERS).jsonArray
        val fields = users.map { it.jsonObject }.single { it["username"] == JsonPrimitive("spike-master") }
        val more = listOf(
            JsonObject(mapOf("username" to JsonPrimitive("spike-memo"), "authType" to JsonPrimitive("memoKey"), "memoKey" to fields.getValue("memoKey"))),
            JsonObject(
                mapOf(
                    "username" to JsonPrimitive("spike-shared"), "authType" to JsonPrimitive("activeKey"), "postingKey" to fields.getValue("postingKey"),
                    "activeKey" to fields.getValue("ownerKey"), "ownerKey" to fields.getValue("ownerKey"),
                ),
            ),
        )
        val rnData = mapOf("persist:root" to LegacyFixtures.PERSIST_ROOT, "user" to JsonArray(users + more).toString())
        // storage calls are off main, as on a phone: the screens' models see each step
        fun app(storage: com.ecency.core.legacy.LegacyStorage) =
            TestApp(this, legacy = LegacyMigrationSource(storage, LegacyFixtures.PIN_KEY, LegacyFixtures.DEFAULT_PIN), separateIo = true) { HttpResult(500, "") }
        fun launch(on: Phone): List<String> {
            val app = app(MapLegacyStorage(on.rn))
            app.store.entries.putAll(on.secure)
            app.env.prefs = InMemoryPrefs().also { prefs -> on.prefs.forEach { (key, value) -> prefs.putString(key, value) } }
            val lock = started(app)
            return listOf(
                "signed in as ${app.env.session.current.username}", "locked ${lock.current.isLocked}",
                // no node answers in this test: the names stay on the list of those to check
                "to check ${app.env.prefs.getString(OwnerKeysModel.CHECK).orEmpty().split(',').sorted()}",
                "told ${drainNotices(app).map { "${it.kind} ${it.account}" }.sorted()}",
            )
        }

        val phones = mutableListOf<Phone>()
        val prefs = LatePrefs()
        lateinit var first: TestApp
        val rn = MapLegacyStorage(rnData)
        fun ended(lastWrite: String) { phones += Phone(lastWrite, first.store.entries.toMap(), prefs.disk, rn.values.toMap()) }
        val storage = object : com.ecency.core.legacy.LegacyStorage by rn {
            override fun write(key: String, value: String) { rn.write(key, value); ended("old app's $key") }
            override fun remove(key: String) { rn.remove(key); ended("old app's $key") }
        }
        first = app(storage)
        first.env.prefs = prefs
        first.store.afterPut = ::ended
        started(first)

        val whole = launch(Phone("", emptyMap(), emptyMap(), rnData))
        assertEquals(
            listOf(
                "signed in as spike-posting", "locked true",
                "to check [spike-default, spike-has, spike-master, spike-memo, spike-posting, spike-shared, spike-signer]",
                "told [NOT_IMPORTED spike-legacy, NOT_IMPORTED spike-owner, NO_SIGNING_KEY spike-memo]",
            ),
            whole,
        )
        assertTrue(phones.any { it.lastWrite == "legacy.kept" } && phones.any { it.lastWrite.startsWith("old app's") }, "${phones.map { it.lastWrite }}")
        val wrong = phones.mapNotNull { phone -> (launch(phone) - whole.toSet()).takeIf { it.isNotEmpty() }?.let { "\nafter ${phone.lastWrite}: $it" } }
        assertEquals(emptyList(), wrong, "of ${phones.size} cut-offs")
    }

    @Test
    fun theFirstLaunchAfterTheUpdateLocksWithTheRnPin() = runTest {
        val app = legacyApp()
        app.env.session.start()
        app.env.appLock.start()
        // nothing shows before the migration and the lock decision are done
        assertTrue(app.env.appLock.current.hidesContent)
        testScheduler.advanceUntilIdle()
        val lock = app.env.appLock
        assertTrue(lock.current.isLocked, "the migrated lock must be on at the first start")
        assertTrue(app.env.session.current.isLoggedIn)
        assertNull(lock.current.notice)
        type(lock, LegacyFixtures.UNLOCK_PIN)
        assertFalse(lock.current.isLocked)
    }

    @Test
    fun anRnImportTheBuildCannotOpenIsToldOnceThenGivenUp() = runTest {
        // a PIN_KEY that does not open the RN data: PinUnavailable on every launch, which a retry never fixes
        val rn = MapLegacyStorage(mapOf("persist:root" to LegacyFixtures.PERSIST_ROOT, "user" to LegacyFixtures.USERS, "auth" to "{}"))
        val prefs = InMemoryPrefs()
        var previous: TestApp? = null
        val events = mutableListOf<AppEvent>()
        val reporter = RecordingReporter()
        fun launch(pinKey: String = "not-the-build-pin-key"): AppLockModel {
            val app = TestApp(this, legacy = LegacyMigrationSource(rn, pinKey, null)) { HttpResult(500, "") }
            app.env.prefs = prefs
            app.env.crashReporter = reporter
            previous?.store?.entries?.forEach { (k, v) -> app.store.entries[k] = v }
            previous = app
            backgroundScope.launch { app.env.events.collect { events += it } }
            return started(app)
        }
        val first = launch()
        assertEquals(AppLockModel.IMPORT_FAILED_NOTICE, first.current.notice)
        assertFalse(previous!!.env.session.current.isLoggedIn)
        assertTrue(rn.values.containsKey("user"), "kept for a retry")
        // told once only
        assertNull(launch().current.notice)
        assertTrue(rn.values.containsKey("user"))
        assertFalse(KeyVault(previous!!.store).legacyImported())
        // the third failure stops counting and reporting, but nothing was imported: the RN data stays whole
        assertNull(launch().current.notice)
        assertTrue(rn.values.containsKey("user"), "un-imported RN accounts were deleted on giving up")
        assertTrue(rn.values.containsKey("auth"))
        assertEquals(LegacyFixtures.PERSIST_ROOT, rn.values["persist:root"])
        assertFalse(KeyVault(previous!!.store).legacyImported())
        assertEquals("3", prefs.getString("legacy.importFailures"))
        assertEquals("PinUnavailable", prefs.getString("legacy.importFailureKind"))
        assertEquals(
            listOf(AppEvent.LegacyImportFailed("PinUnavailable", 1, false), AppEvent.LegacyImportFailed("PinUnavailable", 2, false),
                AppEvent.LegacyImportFailed("PinUnavailable", 3, true)),
            events.filterIsInstance<AppEvent.LegacyImportFailed>(),
        )
        // the crash reporter gets one breadcrumb per failed launch, kind and count only
        assertEquals(
            listOf("1" to "false", "2" to "false", "3" to "true"),
            reporter.crumbs.filter { it.first == "RN import failed" }.map { it.second.getValue("attempts") to it.second.getValue("abandoned") },
        )
        assertTrue(reporter.crumbs.all { it.second.keys == setOf("kind", "attempts", "abandoned") })
        // later launches neither count nor report again
        launch()
        assertEquals("3", prefs.getString("legacy.importFailures"))
        assertEquals(3, events.filterIsInstance<AppEvent.LegacyImportFailed>().size)
        // a later build that opens the data still imports it
        launch(LegacyFixtures.PIN_KEY)
        assertTrue(KeyVault(previous!!.store).legacyImported())
        assertTrue("spike-posting" in KeyVault(previous!!.store).usernames())
    }

    @Test
    fun rnDataWithoutAccountsNeverTellsOfAFailedImport() = runTest {
        // a PIN_KEY that would not open this data, but there is no account to bring over: nothing to tell
        val rn = MapLegacyStorage(mapOf("persist:root" to com.ecency.core.legacy.rnSignedOutRoot(), "user" to "[]"))
        val app = TestApp(this, legacy = LegacyMigrationSource(rn, "not-the-build-pin-key", null)) { HttpResult(500, "") }
        assertNull(started(app).current.notice)
        assertNull(app.env.prefs.getString("legacy.importFailures"))
        assertTrue(KeyVault(app.store).legacyImported(), "done: nothing to import")
        assertFalse(rn.values.containsKey("user"), "and the RN secrets are cleaned up as after any import")
    }

    /** One failed read may pass by the next start; one that lasts would leave a signed-out app without a word. */
    @Test
    fun oldDataThatCannotBeReadIsToldWhenItLasts() = runTest {
        val rn = MapLegacyStorage(mapOf("persist:root" to LegacyFixtures.PERSIST_ROOT, "user" to LegacyFixtures.USERS)).apply { unreadable = true }
        val reporter = RecordingReporter()
        var app = legacyApp(storage = rn)
        val told = (1..4).map { launch ->
            if (launch > 1) app = nextLaunch(app, rn)
            app.env.crashReporter = reporter
            started(app).current.notice
        }
        assertEquals(listOf(null, AppLockModel.IMPORT_FAILED_NOTICE, null, null), told)
        assertFalse(KeyVault(app.store).legacyImported())
        assertEquals(3, reporter.reports.count { it.tags["where"] == "legacy.import" }, "each counted start is reported")
        // it reads after all: the accounts come over
        rn.unreadable = false
        app = nextLaunch(app, rn)
        assertNull(started(app).current.notice)
        assertTrue("spike-posting" in KeyVault(app.store).usernames())
        assertTrue(KeyVault(app.store).legacyImported())
    }

    @Test
    fun aDroppedRnLockIsToldOnce() = runTest {
        val root = LegacyFixtures.PERSIST_ROOT.replace(Regex("""(\\"encUnlockPin\\":\\")[^\\]+"""), "$1Z2FyYmFnZQ==")
        val app = legacyApp(root)
        val lock = started(app)
        assertFalse(lock.current.isLocked)
        assertEquals(AppLockModel.PIN_DROPPED_NOTICE, lock.current.notice)
        // a later launch over the same store does not repeat it
        val again = TestApp(this, legacy = LegacyMigrationSource(MapLegacyStorage(), LegacyFixtures.PIN_KEY, null)) { HttpResult(500, "") }
        app.store.entries.forEach { (k, v) -> again.store.entries[k] = v }
        assertNull(started(again).current.notice)
    }

    @Test
    fun unreadableRnStorageDoesNotBlockTheLock() = runTest {
        val app = app()
        val rn = MapLegacyStorage(mapOf("user" to "[]")).apply { unreadable = true }
        val withRn = TestApp(this, legacy = LegacyMigrationSource(rn, LegacyFixtures.PIN_KEY, null)) { HttpResult(500, "") }
        app.store.entries.forEach { (k, v) -> withRn.store.entries[k] = v }
        val lock = started(withRn)
        assertTrue(lock.current.isLocked)
        assertFalse(KeyVault(withRn.store).legacyImported())
    }

    @Test
    fun aCarriedOverBiometricSettingIsBoundByTheFirstPin() = runTest {
        val root = LegacyFixtures.PERSIST_ROOT.replace("\\\"isPinCodeOpen\\\":true", "\\\"isPinCodeOpen\\\":true,\\\"isBiometricEnabled\\\":true")
        val app = legacyApp(root)
        app.env.appLock.biometricBinder = BiometricBinder { BINDING }
        val lock = started(app)
        assertFalse(lock.current.offersBiometric, "unbound biometrics must not be offered")
        type(lock, LegacyFixtures.UNLOCK_PIN)
        assertTrue(PinLock(KeyVault(app.store), 16).isBiometricEnabled())
    }

    @Test
    fun thePinWipeDeletesTheRnSecretsAtOnce() = runTest {
        // the RN storage could not be read at this start: its keys are still on disk when the wipe runs
        val rn = MapLegacyStorage(mapOf("persist:root" to LegacyFixtures.PERSIST_ROOT, "user" to LegacyFixtures.USERS)).apply { unreadable = true }
        val app = TestApp(this, legacy = LegacyMigrationSource(rn, LegacyFixtures.PIN_KEY, null)) { HttpResult(500, "") }
        app.signIn()
        PinLock(KeyVault(app.store), 16).setPin("1234")
        val lock = started(app)
        assertTrue(lock.current.isLocked)
        rn.unreadable = false
        assertTrue(com.ecency.core.legacy.LegacyCleanup.hasSecrets(rn))
        repeat(3) { type(lock, "0000") }
        assertFalse(app.env.session.current.isLoggedIn, "the third wrong PIN wipes")
        assertFalse(com.ecency.core.legacy.LegacyCleanup.hasSecrets(rn), "the RN keys, tokens and PINs went with the wipe")
        assertTrue(KeyVault(app.store).legacyImported(), "and are never imported back")
    }

    @Test
    fun theNextStartFinishesACleaningThatWasRefusedAfterThePinWipe() = runTest {
        val rn = MapLegacyStorage(mapOf("persist:root" to LegacyFixtures.PERSIST_ROOT, "user" to LegacyFixtures.USERS))
        val app = legacyApp(storage = rn)
        val lock = started(app)
        assertEquals(setOf("spike-owner", "spike-legacy"), rnNames(rn).toSet(), "what the import holds back")
        rn.unreadable = true
        repeat(3) { type(lock, "0000") }
        assertTrue(KeyVault(app.store).accounts().isEmpty())
        rn.unreadable = false
        val again = TestApp(this, legacy = LegacyMigrationSource(rn, LegacyFixtures.PIN_KEY, LegacyFixtures.DEFAULT_PIN), store = app.store) { HttpResult(500, "") }
        assertFalse(started(again).current.isLocked)
        assertFalse(com.ecency.core.legacy.LegacyCleanup.hasSecrets(rn), "the wipe took everything")
        assertTrue(KeyVault(app.store).accounts().isEmpty(), "a wiped account came back")
        assertTrue(drainNotices(again).isEmpty(), "and nobody is told about one")
    }

    @Test
    fun theFirstLaunchAfterTheImportLoadsTheImportedAccountsWallet() = runTest {
        // the platforms read the vault on IO, not on main: the account change must wait for that re-read
        val rn = MapLegacyStorage(mapOf("persist:root" to LegacyFixtures.PERSIST_ROOT, "user" to LegacyFixtures.USERS))
        val app = TestApp(this, legacy = LegacyMigrationSource(rn, LegacyFixtures.PIN_KEY, LegacyFixtures.DEFAULT_PIN), separateIo = true) {
            HttpResult(500, "")
        }
        val events = mutableListOf<AppEvent>()
        val collector = launch(app.main) { app.env.events.collect { events += it } }
        testScheduler.runCurrent()
        app.env.sendJournal.start()
        app.env.session.start()
        app.env.wallet.start()
        testScheduler.runCurrent()
        app.env.appLock.start()
        testScheduler.advanceUntilIdle()
        val user = app.env.session.current.username
        assertTrue(user != null, "the import signs the RN account in")
        assertEquals(user, app.env.wallet.current.account, "the wallet loads the imported account")
        assertEquals(listOf<AppEvent>(AppEvent.SessionChanged(user)), events.filterIsInstance<AppEvent.SessionChanged>(), "one account change")
        collector.cancel()
    }

    @Test
    fun aSignedOutAccountWhoseRnEntryWasKeptIsNotImportedAgain() = runTest {
        val rn = MapLegacyStorage(mapOf("persist:root" to LegacyFixtures.PERSIST_ROOT, "user" to LegacyFixtures.USERS))
        val app = legacyApp(storage = rn)
        // signed in natively before the import with another key: the vault's wins and the RN entry is kept
        KeyVault(app.store).save(VaultAccount("spike-master", AuthType.POSTING_KEY, postingKey = "dummy-native-wif"))
        started(app)
        assertTrue("spike-master" in rnNames(rn))
        app.env.session.logout("spike-master")
        testScheduler.advanceUntilIdle()
        val leftAfterSignOut = "spike-master" in rnNames(rn)
        // the next launch over the same vault and RN storage
        val again = TestApp(this, legacy = LegacyMigrationSource(rn, LegacyFixtures.PIN_KEY, LegacyFixtures.DEFAULT_PIN)) { HttpResult(500, "") }
        app.store.entries.forEach { (k, v) -> again.store.entries[k] = v }
        started(again)
        assertNull(KeyVault(again.store).account("spike-master"), "a signed-out account came back")
        assertFalse(leftAfterSignOut, "the signed-out account's RN entry stayed")
    }

    private fun rnNames(rn: MapLegacyStorage): List<String> =
        rn.read("user")?.let { u ->
            kotlinx.serialization.json.Json.parseToJsonElement(u).let { it as kotlinx.serialization.json.JsonArray }
                .map { (it as kotlinx.serialization.json.JsonObject)["username"].toString().trim('"') }
        }.orEmpty()

    companion object {
        const val BINDING = "enrolled-at-enable"
    }
}
