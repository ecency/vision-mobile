package com.ecency.core.app

import com.ecency.core.l10n.L
import com.ecency.core.secure.SecureStoreException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException

data class StorageResetState(
    /**
     * The device key of the secure storage is gone, so nothing stored can be read or written again: the apps
     * show the blocking "sign in again" prompt, above everything else (also above the lock screen, whose PIN
     * went with the key).
     */
    val needed: Boolean = false,
    /**
     * The user asked for it on the lock cover ([StorageResetModel.ask]): the key is there and never works. This prompt can
     * be closed again.
     */
    val asked: Boolean = false,
    /** The user confirmed and the device's accounts are being removed. */
    val working: Boolean = false,
    /** The removal failed (the store refused): shown in the prompt, which stays for another try. */
    val error: String? = null,
) {
    /** What the prompt says: why, and what its button removes. */
    val message: String get() = if (asked) StorageResetModel.CANNOT_READ else StorageResetModel.MESSAGE
}

/**
 * What the app does about [com.ecency.core.secure.SecureStoreException.KeyInvalidated] (Android: a restore
 * onto another device, a Keystore reset). The vault reports it from whichever call met it first
 * ([com.ecency.core.secure.KeyVault.onKeyInvalidated]); the prompt then blocks the app until the user
 * confirms, and only that confirmation wipes ([confirm], after which the app is signed out and shows the login
 * screen). Nothing is wiped without it, nor when the entries can be read again by then, and no other storage failure
 * (`Unavailable`, `Corrupted`) ever opens the prompt by itself: when every start fails with `Unavailable`, the lock
 * cover offers it ([ask]). What the RN app still holds is never removed here: it comes over in the start after the
 * wipe ([AppLockModel.resetStorage]). One per app.
 */
class StorageResetModel internal constructor(private val env: AppEnvironment) : StateModel<StorageResetState>(StorageResetState(), env.dispatchers) {
    init {
        // called on the thread of the failing storage call: the state is changed on main
        env.vault.vault.onKeyInvalidated = { isOver -> scope.launch { setState { if (it.working || isOver()) it else it.copy(needed = true, asked = false) } } }
    }

    /** The app's one model: screens do not own it. */
    override fun close() {}

    /** The lock cover's "Remove accounts and sign in again", where it is offered ([AppLockState.offersReset]). */
    fun ask() {
        if (env.appLock.current.offersReset) setState { if (it.needed) it else StorageResetState(needed = true, asked = true) }
    }

    /** Closes a prompt the user asked for. The one for a lost key stays, and so does one that is at work. */
    fun cancel() = setState { if (it.asked && !it.working) StorageResetState() else it }

    /**
     * "Sign in again": removes every account, key and the PIN from the device, then tells the UIs (the wipe's events).
     * The entries are asked once more first: when they can be read after all, the prompt closes, the starts that failed
     * run again and nothing is removed; while the store cannot tell, the prompt for a lost key stays.
     */
    fun confirm() {
        val s = current
        if (!s.needed || s.working) return
        setState { it.copy(working = true, error = null) }
        scope.launch {
            try {
                if (readable(s.asked)) {
                    setState { StorageResetState() }
                    env.appLock.clearError()
                    env.appLock.start()
                    env.session.startIfReadFailed()
                    return@launch
                }
                val signIn = env.appLock.resetStorage()
                setState { StorageResetState() }
                if (signIn) env.emit(AppEvent.SignInAgain)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReports.handled(e, "storageReset.wipe")
                setState { it.copy(needed = true, working = false, error = FAILED) }
            }
        }
    }

    /** A store that still cannot be used is what an [asked] prompt is about; for a lost key it is no answer, and throws. */
    private suspend fun readable(asked: Boolean): Boolean = withContext(env.dispatchers.io) {
        try {
            env.vault.vault.isReadable()
        } catch (e: SecureStoreException.Unavailable) {
            if (asked) false else throw e
        }
    }

    companion object {
        val TITLE: String get() = L.native.storageReset.title
        val MESSAGE: String get() = L.native.storageReset.removesAccounts
        val CANNOT_READ: String get() = L.native.storageReset.cannotRead
        val REMOVE: String get() = L.native.storageReset.removeAndSignIn
        val CONFIRM: String get() = L.native.storageReset.title
        val FAILED: String get() = L.native.storageReset.failed
    }
}
