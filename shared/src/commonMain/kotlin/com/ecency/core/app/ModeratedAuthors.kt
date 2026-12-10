package com.ecency.core.app

import com.ecency.core.api.HiveApi
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
 * Read again once [STALE_MILLIS] old. A list that fails (the RPC client has already tried the other nodes) or answers
 * something that is not a list leaves the other in force, and the names of the last answer stay: an outage is not a
 * delisting. When both fail the last names stay and the next thread asks again, as web's query that throws.
 */
class ModeratedAuthors internal constructor(
    private val hive: () -> HiveApi,
    private val nowMillis: () -> Long,
) {
    private val lock = Mutex()
    private var names: Set<String> = emptySet()

    /** When [names] was last read with at least one list answering; null: never. */
    private var readAt: Long? = null

    /** The accounts on either list; reads them first when stale. Never throws but for cancellation. */
    @Throws(CancellationException::class)
    suspend fun names(): Set<String> = lock.withLock {
        val at = readAt
        if (at != null && nowMillis() - at < STALE_MILLIS) return@withLock names
        val results = coroutineScope { LISTS.map { (observer, type) -> async { read(observer, type) } }.map { it.await() } }
        val loaded = results.filterNotNull()
        if (loaded.isEmpty()) return@withLock names
        val fresh = loaded.flatten().toMutableSet()
        if (loaded.size < results.size) fresh += names
        names = fresh
        readAt = nowMillis()
        names
    }

    private suspend fun read(observer: String, type: String): List<String>? = try {
        hive().followList(observer, type)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ErrorReports.quiet(e, "moderatedAuthors.$observer")
        null
    }

    companion object {
        /** The lists change a few times a day; an account taken off a list shows normally again after this (web). */
        const val STALE_MILLIS = 10 * 60 * 1000L

        private val LISTS = listOf("ecency" to "muted", "hiveio" to "blacklisted")
    }
}
