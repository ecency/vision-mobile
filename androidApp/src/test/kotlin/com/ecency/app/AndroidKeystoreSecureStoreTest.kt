package com.ecency.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.ecency.core.secure.AndroidKeystoreSecureStore
import com.ecency.core.secure.AuthType
import com.ecency.core.secure.KeyVault
import com.ecency.core.secure.PinCheck
import com.ecency.core.secure.PinLock
import com.ecency.core.secure.SecureStoreException
import com.ecency.core.secure.VaultAccount
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * The secure store over the framework's own SharedPreferences and a double of the Keystore ([FakeAndroidKeyStore]): what a
 * refused write, a restarted key service and a restart of the app leave stored. The real Keystore is
 * `KeystoreSecureStoreTest`'s (instrumented).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [27, 35])
class AndroidKeystoreSecureStoreTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Before
    fun setUp() = FakeAndroidKeyStore.install()

    @After
    fun tearDown() = FakeAndroidKeyStore.remove()

    private fun store() = AndroidKeystoreSecureStore(context, NAME)

    private val file get() = File(context.dataDir, "shared_prefs/$NAME.xml")

    /** The process ends: the next store reads its file again. */
    private fun restarted(): AndroidKeystoreSecureStore {
        forgetLoadedPreferences()
        return store()
    }

    private fun refused(block: () -> Unit) = runCatching(block).exceptionOrNull() is SecureStoreException.Unavailable

    @Test
    fun aWriteTheDiskRefusedChangesNothing() {
        store().putString("kept", "old")
        withoutWrites(context) {
            assertTrue(refused { store().putString("kept", "new") })
            assertTrue(refused { store().putString("other", "new") })
            assertEquals("the refused value is read", "old", store().getString("kept"))
            assertTrue(refused { store().delete("kept") })
            assertEquals("a refused delete reads as gone", "old", store().getString("kept"))
            assertTrue(refused { store().wipe() })
            assertEquals("a refused wipe reads as empty", setOf("kept"), store().names())
            assertEquals("old", store().getString("kept"))
        }
        assertEquals("old", restarted().getString("kept"))
        assertEquals(setOf("kept"), store().names())
        // the disk takes writes again: nothing refused meanwhile comes with the next one
        store().putString("later", "x")
        assertEquals(setOf("kept", "later"), restarted().names())
        assertEquals("old", store().getString("kept"))
    }

    @Test
    fun aWipeTheDiskRefusedLeavesThePinInCharge() {
        val vault = KeyVault(store())
        vault.save(VaultAccount("spike-alice", AuthType.POSTING_KEY, postingKey = "dummy-posting-wif"))
        vault.setCurrentUsername("spike-alice")
        val lock = PinLock(vault, ITERATIONS)
        lock.setPin("1234")
        withoutWrites(context) {
            assertTrue(refused { lock.wipeAll() })
            assertTrue("the PIN reads as removed although it is still stored", lock.isEnabled())
            // the attempt cannot be counted, so no PIN is checked: neither lets anybody in
            assertTrue(refused { lock.verify("9999") })
            assertTrue(refused { lock.verify("1234") })
        }
        assertEquals(PinCheck.Wrong(1, 2), lock.verify("9999"))
        assertEquals(PinCheck.Success, lock.verify("1234"))
        val after = KeyVault(restarted())
        assertEquals("dummy-posting-wif", after.account("spike-alice")?.postingKey)
        assertTrue(PinLock(after, ITERATIONS).isEnabled())
    }

    @Test
    fun aRemovalTheDiskRefusedKeepsTheAccountInSight() {
        val vault = KeyVault(store())
        listOf("first-one", "second-one").forEach { vault.save(VaultAccount(it, AuthType.POSTING_KEY, postingKey = "dummy-$it")) }
        vault.setCurrentUsername("first-one")
        withoutWrites(context) {
            // not the current one: its entry is all that goes
            assertTrue(refused { vault.remove("second-one") })
            assertEquals("signed out now, back after a restart", "dummy-second-one", vault.account("second-one")?.postingKey)
        }
        assertEquals(listOf("first-one", "second-one"), KeyVault(restarted()).usernames())
        vault.remove("second-one")
        assertEquals(listOf("first-one"), KeyVault(restarted()).usernames())
    }

    @Test
    fun aWipeRemovesTheEntriesAndTheirKey() {
        store().putString("kept", "old")
        store().wipe()
        assertTrue(store().names().isEmpty())
        assertTrue(FakeAndroidKeyStore.keys.isEmpty())
        assertNull(restarted().getString("kept"))
        assertFalse(file.readText().contains("kept"))
        store().putString("next", "new")
        assertEquals("new", restarted().getString("next"))
    }

    @Test
    fun aKeyServiceThatCannotBeReachedIsNoLostKey() {
        val store = store()
        store.putString("kept", "old")
        FakeAndroidKeyStore.away = true
        assertUnavailable { store.getString("kept") }
        assertUnavailable { store.putString("other", "new") }
        assertUnavailable { restarted().getString("kept") }
        FakeAndroidKeyStore.away = false
        FakeAndroidKeyStore.readsUnanswered = true
        assertUnavailable { store.getString("kept") }
        FakeAndroidKeyStore.readsUnanswered = false
        FakeAndroidKeyStore.broken["$NAME.aes"] = { NullPointerException("no service") }
        assertUnavailable { store.getString("kept") }
        FakeAndroidKeyStore.broken.clear()
        assertEquals("old", store.getString("kept"))
        assertEquals("old", store().getString("kept"))
        assertEquals(setOf("kept"), store.names())
    }

    @Test
    fun aReadWhileTheKeyServiceWasAwayDoesNotStopTheLaterOnes() {
        val store = store()
        store.putString("kept", "old")
        fun away(call: () -> Unit) {
            FakeAndroidKeyStore.away = true
            assertUnavailable(call)
            FakeAndroidKeyStore.away = false
        }
        away { store.getString("kept") }
        assertEquals("old", runCatching { store.getString("kept") }.getOrElse { "$it" })
        away { store.putString("other", "new") }
        store.putString("other", "new")
        assertEquals("new", store.getString("other"))
        assertEquals("no new key for it", listOf("$NAME.aes"), FakeAndroidKeyStore.made)
    }

    @Test
    fun aKeyServiceThatRestartedIsAskedOverANewConnection() {
        val store = store()
        store.putString("kept", "old")
        FakeAndroidKeyStore.restartService()
        assertEquals("old", runCatching { store.getString("kept") }.getOrElse { "$it" })
        assertEquals("reading needs no new key", listOf("$NAME.aes"), FakeAndroidKeyStore.made)
        FakeAndroidKeyStore.restartService()
        store.putString("other", "new")
        assertEquals("new", store.getString("other"))
        // the key goes with the entries, and the first entry of the empty store gets a new one that reads
        FakeAndroidKeyStore.restartService()
        store.wipe()
        assertTrue(FakeAndroidKeyStore.keys.isEmpty())
        FakeAndroidKeyStore.restartService()
        store.putString("next", "new")
        assertEquals("new", store.getString("next"))
        assertEquals("new", restarted().getString("next"))
    }

    @Test
    fun aKeyIsCalledLostOnlyByAServiceThatAnswers() {
        val store = store()
        store.putString("kept", "old")
        FakeAndroidKeyStore.keys.clear()
        for (call in listOf<() -> Unit>({ store.getString("kept") }, { store.putString("kept", "new") }, { store().putString("other", "new") })) {
            val e = runCatching(call).exceptionOrNull()
            assertTrue("$e", e is SecureStoreException.KeyInvalidated)
        }
        // asking left no key behind, and nothing stored changed
        assertTrue(FakeAndroidKeyStore.keys.isEmpty())
        assertEquals(setOf("kept"), restarted().names())
    }

    @Test
    fun aKeyThatDoesNotWorkIsReplacedOnceNothingIsStoredUnderIt() {
        val store = store()
        store.putString("kept", "old")
        val fails = { java.security.UnrecoverableKeyException("Failed to obtain information about key") }
        FakeAndroidKeyStore.broken["$NAME.aes"] = fails
        assertUnavailable { store.getString("kept") }
        assertUnavailable { store.putString("other", "new") }
        assertEquals("never replaced next to an entry", listOf("$NAME.aes"), FakeAndroidKeyStore.made)
        assertEquals(setOf("kept"), store.names())

        store.wipe()
        // the key service kept the key although the entries are gone
        FakeAndroidKeyStore.keys["$NAME.aes"] = javax.crypto.KeyGenerator.getInstance("AES").generateKey()
        FakeAndroidKeyStore.broken["$NAME.aes"] = fails
        assertEquals("new", runCatching { store.putString("next", "new"); store.getString("next") }.getOrElse { "$it" })
        assertEquals("new", restarted().getString("next"))
    }

    /** The framework reads a preferences file it cannot read as an empty one, and its next write would replace the file. */
    @Test
    fun aStoreFileThatCannotBeReadIsNoEmptyStore() {
        store().putString("kept", "old")
        store().putString("other", "old too")
        val whole = file.readBytes()
        val damaged = whole.copyOf(whole.size - 12)
        file.writeBytes(damaged)
        val store = restarted()
        assertUnavailable { store.names() }
        assertUnavailable { store.getString("kept") }
        assertUnavailable { store.putString("next", "new") }
        assertUnavailable { store.delete("kept") }
        assertTrue("nothing written over it", damaged.contentEquals(file.readBytes()))
        assertEquals("its key stays", listOf("$NAME.aes"), FakeAndroidKeyStore.made)
        // nor is one that does not even open
        check(file.delete() && file.mkdir())
        assertUnavailable { restarted().names() }
        // it was the reading that failed: the next start finds everything
        check(file.delete())
        file.writeBytes(whole)
        assertEquals("old", restarted().getString("kept"))
        assertEquals(setOf("kept", "other"), store().names())

        // only a wipe, which the user confirmed, removes such a file
        file.writeBytes(damaged)
        restarted().wipe()
        assertTrue(store().names().isEmpty())
        store().putString("next", "new")
        assertEquals("new", restarted().getString("next"))
        assertEquals(setOf("next"), store().names())
    }

    /** The app's very first write was cut off: nothing was stored before it, so nothing is lost and the app goes on. */
    @Test
    fun aFirstWriteThatWasCutOffDoesNotStopTheNextStart() {
        store().putString("first", "old")
        val whole = file.readBytes()
        for (left in listOf(0, whole.size / 2, whole.size - 12)) {
            file.writeBytes(whole.copyOf(left))
            val store = restarted()
            assertEquals("$left bytes left", emptySet<String>(), runCatching { store.names() }.getOrElse { setOf("$it") })
            store.putString("first", "new")
            assertEquals("new", restarted().getString("first"))
        }
    }

    private fun assertUnavailable(block: () -> Unit) {
        val e = runCatching(block).exceptionOrNull()
        assertTrue("$e", e is SecureStoreException.Unavailable)
    }

    private companion object {
        const val NAME = "test.secure.host"
        const val ITERATIONS = 16
    }
}
