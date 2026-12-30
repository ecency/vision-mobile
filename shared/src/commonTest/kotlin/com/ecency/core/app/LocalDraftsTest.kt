package com.ecency.core.app

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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

    /** How often the device still refuses to write the list an account's own posts are found by. */
    private var listRefusals = 0
    private val storage = object : DraftStorage by disk {
        override fun write(account: String, slot: String, value: String?) {
            if (slot == "ownSlots" && listRefusals > 0) {
                listRefusals--
                error("no room")
            }
            disk.write(account, slot, value)
        }

        override fun clear(account: String) {
            check(!stuck)
            onClear(account)
            disk.clear(account)
        }

        override fun clearAll(except: Set<String>) {
            check(!stuck)
            disk.clearAll(except)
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

    /** A post that no list names cannot be found again, so it does not count as kept; the text itself always is. */
    @Test
    fun aPostThatCouldNotBeListedDoesNotCountAsKept() = runTest {
        val drafts = start(alice).env.localDrafts
        val slot = LocalDrafts.template("t1")
        listRefusals = 1
        assertTrue(drafts.save(alice, slot, LocalDraft(body = "first", updated = 1)), "the list went in at the second try")
        assertEquals(listOf("first"), drafts.unsynced(alice).map { it.draft.body })

        disk.clearAll(emptySet())
        listRefusals = 2
        assertFalse(drafts.save(alice, slot, LocalDraft(body = "second", updated = 2)), "refused twice")
        assertEquals("second", drafts.load(alice, slot)?.body, "the text is on the device all the same")
        assertTrue(drafts.save(alice, slot, LocalDraft(body = "third", updated = 3)))
        assertEquals(listOf("third"), drafts.unsynced(alice).map { it.draft.body })
    }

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
        disk.clearAll(emptySet())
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

    /** Refused again while the next account signs in: what the others left goes at a later start, what that one writes stays. */
    @Test
    fun whatAWipeCouldNotDeleteGoesAlsoAfterSomeoneSignedIn() = runTest {
        val app = start(alice)
        app.write(alice)
        stuck = true
        app.env.resetAfterWipe()
        app.env.session.loginWithKey(bob, AppTestKeys.PASSWORD)
        testScheduler.advanceUntilIdle()
        app.write(bob)
        assertEquals(setOf(alice, bob), writers())
        stuck = false
        start(bob)
        assertEquals(setOf(bob), writers())
        // done: nothing more is deleted at the start after that
        disk.write(alice, LocalDrafts.NEW_POST, "of a later sign-in")
        start(bob)
        assertEquals(setOf(alice, bob), writers())
    }

    /** The wipe's own delete still waits for its turn while somebody signs in and writes. */
    @Test
    fun aWipeThatWaitsForItsTurnLeavesWhatWasWrittenSince() = runTest {
        val app = start(alice)
        app.write(alice)
        launch { app.env.localDrafts.clearAll() }
        launch {
            app.env.localDrafts.returned(bob)
            disk.write(bob, LocalDrafts.NEW_POST, "written since")
        }
        testScheduler.advanceUntilIdle()
        assertEquals(setOf(bob), writers())
    }

    /** The delete runs late, when somebody has signed in and written. */
    @Test
    fun aWipeThatIsDeletedLateLeavesWhatWasWrittenSince() = runTest {
        val app = start(alice)
        app.write(alice)
        stuck = true
        app.env.resetAfterWipe()
        stuck = false
        app.env.localDrafts.returned(bob)
        app.write(bob)
        app.env.localDrafts.finishClears(emptyList())
        assertEquals(setOf(bob), writers())
    }
}
