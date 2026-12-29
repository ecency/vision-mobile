package com.ecency.core.legacy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LegacyCleanupTest {
    @Test
    fun removesOnlyTheSecrets() {
        val rn = MapLegacyStorage(
            mapOf(
                "persist:root" to LegacyFixtures.PERSIST_ROOT,
                "user" to LegacyFixtures.USERS,
                "auth" to "{}",
                "sc_accounts" to "[]",
                "draft" to "keep me",
            ),
        )
        assertTrue(LegacyCleanup.hasSecrets(rn))
        assertTrue(LegacyCleanup.scrub(rn))
        assertEquals(setOf("persist:root", "draft"), rn.values.keys)
        val root = rn.read("persist:root")!!
        assertFalse(root.contains("encUnlockPin"))
        assertFalse(root.contains("\\\"pin\\\""))
        assertFalse(root.contains("local"))
        assertTrue(root.contains("isPinCodeOpen") && root.contains("spike-master") && root.contains("_persist"))
        // The scrubbed root still imports cleanly as "nothing left".
        assertFalse(LegacyCleanup.hasSecrets(rn))
        assertFalse(LegacyCleanup.scrub(rn))
    }

    /** The PIN wipe: also what no account can be named for. */
    @Test
    fun theWipeLeavesNothingOfAnySignIn() {
        val root = """{"account":"{\"currentAccount\":{\"password\":\"dummy-1\"},\"otherAccounts\":[{\"username\":\"a\",\"accessToken\":\"dummy-2\"},{\"name\":\"b\",\"local\":{}}]}"}"""
        val rn = MapLegacyStorage(mapOf("persist:root" to root))
        assertTrue(LegacyCleanup.hasSecrets(rn))
        assertTrue(LegacyCleanup.scrub(rn))
        assertEquals("""{"account":"{\"currentAccount\":{},\"otherAccounts\":[{\"username\":\"a\"},{\"name\":\"b\"}]}"}""", rn.read("persist:root"))
    }

    @Test
    fun anUnparsableRootIsRemovedWhole() {
        val rn = MapLegacyStorage(mapOf("persist:root" to "{broken", "draft" to "x"))
        assertTrue(LegacyCleanup.scrub(rn))
        assertNull(rn.read("persist:root"))
        assertEquals("x", rn.read("draft"))
    }

    @Test
    fun nothingToDoOnEmptyStorage() {
        assertFalse(LegacyCleanup.hasSecrets(MapLegacyStorage()))
        assertFalse(LegacyCleanup.scrub(MapLegacyStorage()))
    }

    /** Storage with stale RN copies (iOS Documents folders): they count as secrets and go first. */
    private class WithStale(val live: MapLegacyStorage, var stale: Boolean) : LegacyStorage by live {
        override fun hasStaleCopies() = stale
        override fun removeStaleCopies() { stale = false }
    }

    @Test
    fun staleCopiesAreSecretsAndAreRemoved() {
        val storage = WithStale(MapLegacyStorage(mapOf("draft" to "keep")), stale = true)
        assertTrue(LegacyCleanup.hasSecrets(storage))
        assertTrue(LegacyCleanup.scrub(storage))
        assertFalse(storage.stale)
        assertEquals("keep", storage.read("draft"))
        assertFalse(LegacyCleanup.hasSecrets(storage))
        assertFalse(LegacyCleanup.scrub(storage))
    }

    @Test
    fun forgetRemovesOnlyTheNamedAccounts() {
        val sc = """[{"username":"spike-master","refreshToken":"dummy-refresh"},{"username":"spike-posting","refreshToken":"dummy-refresh-2"}]"""
        val rn = MapLegacyStorage(mapOf("persist:root" to LegacyFixtures.PERSIST_ROOT, "user" to LegacyFixtures.USERS, "sc_accounts" to sc, "auth" to "{}"))
        LegacyCleanup.forget(rn, setOf("spike-master"))
        assertFalse(rn.read("user")!!.contains("\"spike-master\""))
        assertTrue(rn.read("user")!!.contains("\"spike-posting\""))
        assertEquals("""[{"username":"spike-posting","refreshToken":"dummy-refresh-2"}]""", rn.read("sc_accounts"))
        val root = rn.read("persist:root")!!
        // spike-master's local copy is gone, spike-posting's and the PINs stay
        assertEquals(1, Regex("local").findAll(root).count())
        assertTrue(root.contains("encUnlockPin") && root.contains("\\\"pin\\\""))
        assertEquals("{}", rn.read("auth"))
    }
}
