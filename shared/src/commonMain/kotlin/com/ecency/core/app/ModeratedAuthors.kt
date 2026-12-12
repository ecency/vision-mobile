package com.ecency.core.app

import com.ecency.core.api.HiveApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlin.coroutines.cancellation.CancellationException

/**
 * @ecency/sdk 2.11.0 getModeratedAuthorsQueryOptions (web #2255): the accounts whose comments start covered for every
 * reader, from two on-chain lists:
 *
 * - `ecency` muted: accounts reported to Ecency. The bridge drops them for its default observer, but a signed-in
 *   reader is their own observer and would see them in full.
 * - `hiveio` blacklisted: accounts posting phishing lures, listed by a bot and taken off again once the account is
 *   secured. The bridge only labels these, and only for the observer `hiveio`.
 *
 * Read again once [STALE_MILLIS] old, on the monotonic clock. A list that fails (the RPC client has already tried the
 * other nodes) or answers something that is not a list leaves the other in force, and that list's names of its last
 * answer stay: an outage is not a delisting. Only its own: SDK 2.11.0 keeps every earlier name, also those the answering
 * list took off (ecency/vision-web#2256), a deliberate difference until that is fixed. When both fail the last names stay and a thread opened [RETRY_MILLIS] later asks
 * again (web asks on the next thread; every thread would then wait for the failing nodes again). The read runs in
 * [scope], shared by every thread asking meanwhile: a thread that stops waiting or closes does not stop it. Main thread.
 */
class ModeratedAuthors internal constructor(
    private val hive: () -> HiveApi,
    private val monotonicMillis: () -> Long,
    private val scope: CoroutineScope,
) {
    /** The accounts on either list as last read; empty before any list answered. */
    var last: Set<String> = emptySet()
        private set

    /** Each list's names as it last answered. */
    private val perList = mutableMapOf<Pair<String, String>, Set<String>>()

    /** When the lists are due to be read again; null: never read. */
    private var dueAt: Long? = null
    private var reading: Deferred<Set<String>>? = null

    /** The accounts on either list; reads them first when due. Never throws but for the caller's cancellation. */
    @Throws(CancellationException::class)
    suspend fun names(): Set<String> {
        val due = dueAt
        if (due != null && monotonicMillis() < due) return last
        val read = reading?.takeIf { it.isActive } ?: scope.async { read() }.also { reading = it }
        return read.await()
    }

    private suspend fun read(): Set<String> {
        val results = LISTS.map { (observer, type) -> scope.async { list(observer, type) } }.awaitAll()
        if (results.all { it == null }) {
            dueAt = monotonicMillis() + RETRY_MILLIS
            return last
        }
        LISTS.zip(results).forEach { (list, names) -> if (names != null) perList[list] = names.toSet() }
        val fresh = perList.values.flatten().toSet()
        last = fresh
        dueAt = monotonicMillis() + STALE_MILLIS
        return fresh
    }

    private suspend fun list(observer: String, type: String): List<String>? = try {
        hive().followList(observer, type)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ErrorReports.quiet(e, "moderatedAuthors.read")
        null
    }

    companion object {
        /** The lists change a few times a day; an account taken off a list shows normally again after this (web). */
        const val STALE_MILLIS = 10 * 60 * 1000L

        /** After both lists failed: read again on a thread opened this much later, not on every one. */
        const val RETRY_MILLIS = 60 * 1000L

        private val LISTS = listOf("ecency" to "muted", "hiveio" to "blacklisted")
    }
}
