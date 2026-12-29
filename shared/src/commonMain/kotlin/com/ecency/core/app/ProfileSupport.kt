package com.ecency.core.app

import com.ecency.core.api.wallet.ProMembership
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException

/**
 * Avatar URLs with RN's cache stamp: after a profile edit the account's avatar URL gets `?stamp=<time>`
 * (RN setAvatarCacheStamp), so image caches load the new picture. One per app.
 */
class AvatarStamps internal constructor(dispatchers: AppDispatchers) : StateModel<Map<String, Long>>(emptyMap(), dispatchers) {
    /** The proxy avatar of [username] in [size] ("small", "medium", "large"), stamped after an edit. */
    fun url(username: String, size: String, proxyBase: String): String = PostCard.avatarUrl(username, proxyBase, size)

    /** Stamps [username]'s avatar everywhere ([PostCard.avatarUrl]); the state change lets open screens redraw. */
    internal fun bump(username: String, at: Long) {
        AvatarCacheStamps.set(username, at)
        setState { it + (username to at) }
    }
}

/**
 * Ecency Pro members (RN useProMembersQuery / ProBadge): loaded once on first use, from the public list, and every
 * account whose own status said so ([membership]), since the list is cached.
 * A failed load adds nobody (no badges) and is tried again on an [ensureLoaded] after [RETRY_AFTER_MILLIS].
 */
class ProMembersModel internal constructor(private val env: AppEnvironment) : StateModel<Set<String>>(emptySet(), env.dispatchers) {
    private var job: Job? = null
    private var loaded = false

    /** When the last read failed (0: none), so a failure is not retried by every row that appears. */
    private var failedAt = 0L

    fun ensureLoaded() {
        if (loaded || job?.isActive == true) return
        if (failedAt != 0L && env.nowMillis() - failedAt < RETRY_AFTER_MILLIS) return
        job = scope.launch {
            try {
                val members = env.accountApi.proMembers()
                loaded = true
                failedAt = 0L
                setState { it + members }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReports.quiet(e, "profileSupport.members")
                // no badges until the next try, after the pause
                failedAt = env.nowMillis()
            }
        }
    }

    fun isPro(username: String): Boolean = username.lowercase() in current

    /** [username]'s own membership, which no cache holds back: an active one is a member everywhere from now on. Main thread. */
    internal suspend fun membership(username: String): ProMembership? =
        env.walletApi.proMembership(username)?.also { m -> if (m.active) setState { it + username.lowercase() } }

    companion object {
        /** After a failed read, the roster is asked again only after this pause (not by every row that appears). */
        const val RETRY_AFTER_MILLIS = 60_000L
    }
}

/** A row of RN's account list screen (e.g. poll voters): the account and when (epoch millis, 0 for none). */
data class AccountListEntry(val account: String, val timestampMillis: Long = 0)

/** RN accountListContainer search: case-insensitive substring of the account name. */
object AccountListFilter {
    fun filter(entries: List<AccountListEntry>, query: String): List<AccountListEntry> {
        if (query.isEmpty()) return entries
        val q = query.uppercase()
        return entries.filter { it.account.uppercase().contains(q) }
    }
}
