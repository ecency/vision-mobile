package com.ecency.core.app

import com.ecency.core.secure.SecureStore
import com.ecency.core.secure.SecureStoreException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * Debug fake-data runs only: the key storage of a phone where it failed, to look at the lock cover and at the questions
 * that remove the accounts (README "Debug launch options"). In memory, so the accounts and keys the phone holds are never
 * touched; emptied, it works. It stands in for the key storage alone: on Android the run has the app's own preferences,
 * drafts and 3.x data, and a yes to the question clears the drafts.
 */
class DemoSecureStore private constructor(private val failure: () -> SecureStoreException) : SecureStore {
    private val entries = MutableStateFlow(mapOf("account.spike-alice" to ByteArray(0)))
    private val failing = MutableStateFlow(true)

    private fun key() {
        if (failing.value) throw failure()
    }

    override fun put(name: String, value: ByteArray) {
        key()
        entries.update { it + (name to value) }
    }

    override fun get(name: String): ByteArray? {
        key()
        return entries.value[name]
    }

    override fun delete(name: String) = entries.update { it - name }

    override fun names(): Set<String> = entries.value.keys

    override fun wipe() {
        entries.value = emptyMap()
        failing.value = false
    }

    override fun <T> withLock(block: () -> T): T = block()

    companion object {
        /** `broken`: the key is there and never works. `lost`: the key is gone (Android). Null for anything else. */
        fun of(kind: String?): DemoSecureStore? = when (kind) {
            "broken" -> DemoSecureStore { SecureStoreException.Unavailable(-1) }
            "lost" -> DemoSecureStore { SecureStoreException.KeyInvalidated() }
            else -> null
        }
    }
}
