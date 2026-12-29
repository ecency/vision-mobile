package com.ecency.core.app

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Nothing written here outlives its account, also when the device refuses to delete it at first. */
@OptIn(ExperimentalCoroutinesApi::class)
class LocalDraftsTest {
    private val alice = "spike-alice"
    private val bob = "spike-bob"
    private val prefs = InMemoryPrefs()
    private val disk = InMemoryDraftStorage()

    /** The device refuses to delete. */
    private var stuck = false

    /** Runs while an account's drafts are deleted. */
    private var onClear: (account: String) -> Unit = {}
    private val storage = object : DraftStorage by disk {
        override fun clear(account: String) {
            check(!stuck)
            onClear(account)
            disk.clear(account)
        }

        override fun clearAll() {
            check(!stuck)
            disk.clearAll()
        }
    }

    /** The app starts on this device, where [signedIn] are signed in. */
    private fun TestScope.start(vararg signedIn: String): TestApp = appWithAccounts(this).also { app ->
        app.env.prefs = prefs
        app.env.draftStorage = storage
        signedIn.forEach { app.signIn(it) }
        app.env.session.start()
        testScheduler.advanceUntilIdle()
    }

    private suspend fun TestApp.write(account: String) =
        assertTrue(env.localDrafts.save(account, LocalDrafts.NEW_POST, LocalDraft(title = "by $account", updated = 1)))

    private fun writers(): Set<String> = disk.values.keys.map { it.split('/')[1] }.toSet()

    @Test
    fun whatASignOutCouldNotDeleteGoesAtALaterStart() = runTest {
        val app = start(alice, bob)
        app.write(alice)
        app.write(bob)
        stuck = true
        app.env.session.logout(alice)
        testScheduler.advanceUntilIdle()
        start(bob)
        assertEquals(setOf(alice, bob), writers())
        stuck = false
        start(bob)
        assertEquals(setOf(bob), writers(), "the one who stayed keeps the draft")
    }

    @Test
    fun whoSignsInAgainKeepsWhatIsWrittenFromThenOn() = runTest {
        val app = start(alice, bob)
        stuck = true
        app.env.session.logout(alice)
        app.env.session.loginWithKey(alice, AppTestKeys.PASSWORD)
        stuck = false
        app.write(alice)
        val wiped = start(alice, bob)
        assertEquals(setOf(alice), writers())

        // the same after a wipe
        disk.clearAll()
        stuck = true
        wiped.env.resetAfterWipe()
        wiped.env.session.loginWithKey(bob, AppTestKeys.PASSWORD)
        stuck = false
        wiped.write(bob)
        start(bob)
        assertEquals(setOf(bob), writers())
    }

    @Test
    fun whoSignsInWhileTheRestIsStillDeletedKeepsItsDrafts() = runTest {
        val app = start(alice, bob)
        stuck = true
        app.env.session.logout(alice)
        app.env.session.logout(bob)
        stuck = false
        onClear = { account ->
            if (account == alice) {
                app.env.localDrafts.returned(bob)
                disk.write(bob, LocalDrafts.NEW_POST, "written since")
            }
        }
        app.env.localDrafts.finishClears(emptyList())
        assertEquals(setOf(bob), writers())
    }

    @Test
    fun whatAWipeCouldNotDeleteGoesAtALaterStartOrTheNextSignIn() = runTest {
        for (nextStart in listOf(true, false)) {
            stuck = false
            val app = start(alice, bob)
            app.write(alice)
            stuck = true
            app.env.resetAfterWipe()
            testScheduler.advanceUntilIdle()
            assertEquals(setOf(alice), writers())
            assertTrue(prefs.keys().none { alice in prefs.getString(it).orEmpty() }, "nothing says who used the device")
            stuck = false
            if (nextStart) start() else app.env.session.loginWithKey(bob, AppTestKeys.PASSWORD)
            testScheduler.advanceUntilIdle()
            assertEquals(emptySet(), writers(), "at the next start: $nextStart")
        }
    }
}
