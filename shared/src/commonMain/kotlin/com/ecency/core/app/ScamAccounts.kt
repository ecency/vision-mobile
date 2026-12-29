package com.ecency.core.app

import com.ecency.core.api.BadActors
import com.ecency.core.auth.AuthHttp
import kotlin.coroutines.cancellation.CancellationException

/**
 * The known scam accounts ([BadActors]) the transfer and the delegation form warn about. The list is read once a day; its last
 * good copy stays on the phone and counts until then, so a read that fails takes no warning away. Main thread.
 */
class ScamAccounts internal constructor(private val http: AuthHttp, private val prefs: () -> Prefs, private val monotonicMillis: () -> Long) {
    private var names: Set<String>? = null
    private var readAt: Long? = null

    /** The last good list; null: none was ever read, which is not "nobody is on it". */
    internal fun known(): Set<String>? {
        if (names == null) names = runCatching { prefs().getString(PREFS_KEY) }.getOrNull()?.let(BadActors::parse)?.takeIf { it.isNotEmpty() }
        return names
    }

    /** One of [recipients] is a known scam account. */
    internal fun flags(recipients: List<String>): Boolean = known()?.let { list -> recipients.any { it in list } } == true

    /** [known], after reading the list when that is due. */
    @Throws(CancellationException::class)
    internal suspend fun read(): Set<String>? {
        if (readAt?.let { monotonicMillis() - it in 0 until STALE_MILLIS } == true) return known()
        try {
            val list = BadActors.load(http)
            names = list
            readAt = monotonicMillis()
            runCatching { prefs().putString(PREFS_KEY, list.joinToString("\n")) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ErrorReports.quiet(e, "wallet.scamList")
        }
        return known()
    }

    internal companion object {
        const val PREFS_KEY = "wallet.scamAccounts"

        /** The list changes a few times a month. */
        const val STALE_MILLIS = 24 * 3600_000L
    }
}
