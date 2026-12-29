package com.ecency.core.secure

/**
 * A [SecureStore] that reports a lost device key: every call of [inner] that fails with
 * [SecureStoreException.KeyInvalidated] calls [onKeyInvalidated] (on the caller's thread, possibly more than
 * once) and then fails as before. The function it hands over tells whether the store was wiped since that call
 * began: the loss is over then. No other failure is reported: [SecureStoreException.Unavailable] may pass
 * and must never lead to a wipe. The app asks the user to sign in again ([com.ecency.core.app.StorageResetModel]).
 */
internal class WatchedSecureStore(private val inner: SecureStore, private val onKeyInvalidated: (isOver: () -> Boolean) -> Unit) : SecureStore {
    @kotlin.concurrent.Volatile
    private var wipes = 0

    private inline fun <T> watched(block: () -> T): T {
        val before = wipes
        return try {
            block()
        } catch (e: SecureStoreException.KeyInvalidated) {
            onKeyInvalidated { wipes != before }
            throw e
        }
    }

    override fun put(name: String, value: ByteArray) = watched { inner.put(name, value) }

    override fun get(name: String): ByteArray? = watched { inner.get(name) }

    override fun delete(name: String) = watched { inner.delete(name) }

    override fun names(): Set<String> = watched { inner.names() }

    /** Counted once the entries are gone, also when it failed after that. */
    override fun wipe() {
        val wiped = runCatching { watched { inner.wipe() } }
        if (wiped.isSuccess || runCatching { inner.names().isEmpty() }.getOrDefault(false)) wipes++
        wiped.getOrThrow()
    }

    override fun <T> withLock(block: () -> T): T = inner.withLock(block)
}
