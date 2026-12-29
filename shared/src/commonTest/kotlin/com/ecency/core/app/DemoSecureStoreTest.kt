package com.ecency.core.app

import com.ecency.core.api.EcencyApi
import com.ecency.core.api.FakeTransport
import com.ecency.core.api.rpc.HttpResult
import com.ecency.core.secure.KeyVault
import com.ecency.core.secure.KeyVaultAsync
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The debug runs of a phone whose key storage failed open the screens they are for, and go on once it was emptied. */
class DemoSecureStoreTest {
    private fun TestScope.started(kind: String): AppEnvironment {
        val test = StandardTestDispatcher(testScheduler)
        val env = AppEnvironment(
            api = EcencyApi(listOf("https://node.invalid"), FakeTransport { HttpResult(500, "") }),
            vault = KeyVaultAsync(KeyVault(assertNotNull(DemoSecureStore.of(kind))), test),
            renderer = InterimPostBodyRenderer("https://images.invalid"),
            dispatchers = AppDispatchers(test, test, test),
            proxyBase = "https://images.invalid",
            debugKeyImport = false,
            nowMillis = { 0 },
            security = SecurityConfig(pinIterations = 16, monotonicMillis = { 0 }),
        )
        env.session.start()
        env.appLock.start()
        testScheduler.advanceUntilIdle()
        return env
    }

    private fun TestScope.removes(env: AppEnvironment) {
        env.storageReset.confirm()
        testScheduler.advanceUntilIdle()
        assertEquals(StorageResetState(), env.storageReset.current)
        assertFalse(env.appLock.current.hidesContent)
        assertNull(env.appLock.current.error)
        assertTrue(env.vault.vault.usernames().isEmpty())
    }

    @Test
    fun aBrokenStorageShowsTheCoverAndOffersTheRemovalAfterTwoRetries() = runTest {
        val env = started("broken")
        assertNotNull(env.appLock.current.error)
        repeat(2) {
            assertFalse(env.appLock.current.offersReset)
            env.appLock.clearError()
            env.appLock.start()
            testScheduler.advanceUntilIdle()
        }
        assertTrue(env.appLock.current.offersReset)
        env.storageReset.ask()
        assertTrue(env.storageReset.current.asked)
        removes(env)
    }

    @Test
    fun aLostKeyAsksToSignInAgain() = runTest {
        val env = started("lost")
        assertTrue(env.storageReset.current.needed)
        assertFalse(env.storageReset.current.asked)
        removes(env)
    }

    @Test
    fun anOrdinaryRunKeepsItsOwnStore() {
        assertNull(DemoSecureStore.of(null))
        assertNull(DemoSecureStore.of("other"))
    }
}
