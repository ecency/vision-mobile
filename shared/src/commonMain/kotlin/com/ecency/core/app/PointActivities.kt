package com.ecency.core.app

import com.ecency.core.api.EcencyHttpException
import com.ecency.core.api.json.SafeJson
import com.ecency.core.api.model.int
import com.ecency.core.api.model.long
import com.ecency.core.api.model.obj
import com.ecency.core.api.model.str
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.coroutines.cancellation.CancellationException

/** RN `PointActivityIds` (and the SDK's `recordActivity` types). */
object PointActivity {
    const val CHECKIN = 10
    const val LOGIN = 20
    const val POST = 100
    const val COMMENT = 110
    const val VOTE = 120
    const val REBLOG = 130

    /** SDK resolveContentActivityType: an edit earns nothing, a reply is a comment, a root post a post. */
    fun content(parentAuthor: String, isUpdate: Boolean): Int? = when {
        isUpdate -> null
        parentAuthor.isNotEmpty() -> COMMENT
        else -> POST
    }
}

/**
 * RN useUserActivityMutation and the mobile adapter's `recordActivity`: the points earning actions (check-in,
 * login, post, comment, vote, reblog) are reported to `POST /private-api/usr-activity`. A report is tried three
 * times (React Query `retry: 2`); one that still fails is parked for its account in the device preferences (RN
 * keeps it in its persisted redux cache) and sent again 3 s after the app starts and after every return to the
 * foreground, for the account signed in then. A report that went through schedules the quest refresh of its
 * account ([QuestRefreshes]). Nothing is sent while the app is locked.
 *
 * Retries follow @ecency/sdk 2.10.0 `usrActivity` (#3770): only a lost connection or a timeout (status 0), a 429 or a
 * 5xx is tried again; a 401 (the private API already renewed the session and sent again) is parked for a later
 * replay; any other status (a 4xx, a redirect) is a refusal that can never go through, so it is tried once and never
 * parked.
 *
 * A lost broadcast activity (a post, comment, vote or reblog; the ones with a transaction id, as web reports them) is
 * reported as a warning (web's `points-activity: <reason>/<type>`): a broadcast without a transaction id
 * (`missing-tx-id`), a refused report or one parked after a 429 or 5xx (`request-failed`, with its status and whether
 * it was parked) and a parked report the [MAX_PARKED] cap dropped (`parked-dropped`). A lost connection and a 401 are
 * not reported (the report is parked and replayed; a refused session is reported where it is renewed), nor a replay
 * that fails again. At most [MAX_LOST_REPORTS] per run.
 */
@OptIn(ExperimentalAtomicApi::class)
class PointActivities internal constructor(private val env: AppEnvironment) {
    /** The replay running per account: a second replay of the same account (a start and a foreground at once) waits its turn by not starting. */
    private val replays = mutableMapOf<String, Job>()
    private var nextId = 0L
    private var started = false
    private val lostReports = AtomicInt(0)

    /**
     * Main thread, once (the app's start): a report refused while the app lock hid the app stays parked, so the
     * parked reports are sent again as soon as the lock stops hiding the app.
     */
    fun start() {
        if (started) return
        started = true
        env.background.launch {
            var hidden = env.appLock.current.hidesContent
            env.appLock.state.collect { s ->
                if (hidden && !s.hidesContent) replayPending()
                hidden = s.hidesContent
            }
        }
    }

    /**
     * Main thread. Reports [type] for [username] (the account that acted, captured now: the refresh follows a minute
     * later, after a possible account switch). [onResult] hears whether it went through (the check-in gives its
     * window back on a failure).
     */
    fun record(username: String?, type: Int, txId: String? = null, blockNum: Long? = null, onResult: (Boolean) -> Unit = {}) {
        val user = username?.removePrefix("@")?.takeIf { it.isNotEmpty() } ?: return onResult(false)
        env.background.launch {
            val sent = send(user, type, txId, blockNum)
            // an account without an Ecency session can never report: nothing is parked for it, nor for an account
            // that left the device while this was sent, its broadcast included (#3634): the vault says, read when
            // the report would be parked. A store that fails to write loses this report, never the caller's coroutine.
            val onDevice = sent.ok == false && isOnDevice(user)
            val parked = onDevice && runCatching { park(user, type, txId, blockNum) }.isSuccess
            // reported once it is known whether the report was kept: a 429 or a 5xx that gave up, and any failure the
            // device could not keep (its replay would have sent it)
            val serverFailed = sent.status?.let { it == 429 || it >= 500 } == true
            if (txId != null && onDevice && (serverFailed || !parked)) lost(REQUEST_FAILED, type, sent.status, parked)
            onResult(sent.ok == true)
        }
    }

    /**
     * Main thread. The SDK mutations' `recordActivity(type, txId, block_num)` after a broadcast: nothing without a
     * [type] (an edit). Without a transaction id nothing can be sent, and the activity is reported lost (SDK
     * `recordBroadcastActivity`, `missing-tx-id`).
     */
    fun recordBroadcast(username: String, type: Int?, signed: com.ecency.core.auth.SignedBroadcast) {
        if (type == null) return
        val tx = signed.txId?.takeIf { it.isNotEmpty() } ?: return lost(MISSING_TX_ID, type)
        record(username, type, tx, signed.blockNum)
    }

    /**
     * RN lazyMutatePendingActivities: 3 s later, the signed-in account's parked reports, each removed once sent. One
     * replay per account at a time (a replay asked for while one runs does not start), and each entry is read again
     * right before it is sent, so an entry another path already sent is skipped.
     */
    fun replayPending() {
        env.background.launch {
            delay(REPLAY_DELAY_MILLIS)
            val user = env.session.current.username ?: return@launch
            if (replays[user]?.isActive == true) return@launch
            val self = coroutineContext[Job] ?: return@launch
            replays[user] = self
            try {
                for (p in read(user)) {
                    if (env.session.current.username != user) return@launch
                    if (read(user).none { it.id == p.id }) continue
                    // a replay that fails stays parked as it is (RN only parks a report that has no cache id yet)
                    if (send(user, p.type, p.txId, p.blockNum).ok != false) runCatching { write(user, read(user).filterNot { it.id == p.id }) }
                }
            } finally {
                if (replays[user] === self) replays.remove(user)
            }
        }
    }

    /** The reports parked for [username] (tests and the debug screens). */
    fun pending(username: String): List<Parked> = read(username)

    /**
     * Accounts that left the device (null: all of them): their parked reports go with them and a replay of theirs
     * stops (#3634). Main thread.
     */
    internal fun forget(accounts: List<String>?) {
        val names = accounts ?: env.prefs.keys().filter { it.startsWith(KEY_PREFIX) }.map { it.removePrefix(KEY_PREFIX) }
        names.forEach { name ->
            replays.remove(name)?.cancel()
            runCatching { env.prefs.putString(key(name), null) }
        }
    }

    /**
     * [ok]: true when it went through, false when it may go through later, null when it never can (no session, or the
     * server refused it); [status] the last HTTP status (0: no answer), null for a failure that was not HTTP.
     */
    private class Sent(val ok: Boolean?, val status: Int? = null)

    /** A refusal (the SDK's rule, plus a 401 that is parked) is reported here, as the report leaves the device. */
    private suspend fun send(user: String, type: Int, txId: String?, blockNum: Long?): Sent {
        var status: Int? = null
        repeat(ATTEMPTS) { attempt ->
            if (env.appLock.current.hidesContent) return Sent(false, status)
            try {
                env.perksApi.userActivity(user, type, txId, blockNum)
                env.questRefreshes.schedule(user)
                return Sent(true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: com.ecency.core.auth.AuthException.NotSignedIn) {
                return Sent(null)
            } catch (e: Exception) {
                // not reported: a lost broadcast activity is, as `points-activity` (lost), once it is known to be lost
                status = (e as? EcencyHttpException)?.status
                when (val s = status) {
                    // the private API renewed the session and sent again: parked for a replay, not sent again now
                    401 -> return Sent(false, s)
                    null, 0, 429 -> Unit
                    else -> if (s < 500) {
                        if (txId != null) lost(REQUEST_FAILED, type, s, parked = false)
                        return Sent(null, s)
                    }
                }
                // React Query's retry delay: 1 s, then 2 s
                if (attempt < ATTEMPTS - 1) delay(1_000L shl attempt)
            }
        }
        return Sent(false, status)
    }

    /** One report per lost activity: web's `points-activity: <reason>/<type>`, grouped by reason. Never fails the caller. */
    private fun lost(reason: String, type: Int, status: Int? = null, parked: Boolean? = null) {
        try {
            if (lostReports.incrementAndFetch() > MAX_LOST_REPORTS) return
            ErrorReports.emit(
                CrashReport(
                    type = LOST,
                    message = "$LOST: $reason/$type",
                    tags = buildMap {
                        put("points.reason", reason)
                        put("points.type", type.toString())
                        status?.let { put("points.status", it.toString()) }
                        parked?.let { put("points.parked", it.toString()) }
                    },
                    fingerprint = listOf(LOST, reason),
                    isMessage = true,
                    level = "warning",
                ),
            )
        } catch (t: Throwable) {
            // not reported: reporting must never fail the caller
        }
    }

    data class Parked(val id: String, val type: Int, val txId: String?, val blockNum: Long?)

    /** [user] still has its account on the device; an unreadable vault keeps the report (it leaves with the account). */
    private suspend fun isOnDevice(user: String): Boolean = try {
        withContext(env.dispatchers.io) { user in env.vault.vault.usernames() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ErrorReports.quiet(e, "pointActivities.onDevice")
        true
    }

    private fun park(user: String, type: Int, txId: String?, blockNum: Long?) {
        val id = "${env.nowMillis()}-${nextId++}"
        // bounded: the oldest give way (a device offline for weeks does not grow without end), each reported lost
        val all = read(user) + Parked(id, type, txId, blockNum)
        write(user, all.takeLast(MAX_PARKED))
        all.dropLast(MAX_PARKED).forEach { if (it.txId != null) lost(PARKED_DROPPED, it.type) }
    }

    private fun read(user: String): List<Parked> {
        val list = env.prefs.getString(key(user))?.let { SafeJson.parseOrNull(it, 4) } as? JsonArray ?: return emptyList()
        return list.mapNotNull { e: JsonElement ->
            val o = e.obj() ?: return@mapNotNull null
            val id = o.str("id") ?: return@mapNotNull null
            val type = o.int("ty") ?: return@mapNotNull null
            Parked(id, type, o.str("tx")?.takeIf { it.length <= 80 }, o.long("bl"))
        }
    }

    private fun write(user: String, list: List<Parked>) {
        env.prefs.putString(
            key(user),
            if (list.isEmpty()) {
                null
            } else {
                JsonArray(
                    list.map { p ->
                        buildJsonObject {
                            put("id", p.id)
                            put("ty", p.type)
                            p.txId?.let { put("tx", it) }
                            p.blockNum?.let { put("bl", it) }
                        }
                    },
                ).toString()
            },
        )
    }

    companion object {
        /** One try and React Query's two retries. */
        const val ATTEMPTS = 3
        const val REPLAY_DELAY_MILLIS = 3_000L
        const val MAX_PARKED = 50

        /** The lost activity report's message prefix and fingerprint (web's `points-activity` warnings). */
        const val LOST = "points-activity"

        /** Lost activity reports per run (an outage or a refusing backend must not send one per action). */
        const val MAX_LOST_REPORTS = 30
        const val MISSING_TX_ID = "missing-tx-id"
        const val REQUEST_FAILED = "request-failed"
        const val PARKED_DROPPED = "parked-dropped"

        /** Names an account: a wipe removes it ([AccountPrefs]). */
        const val KEY_PREFIX = "points.pendingActivities."

        fun key(username: String) = "$KEY_PREFIX$username"
    }
}
