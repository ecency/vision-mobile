package com.ecency.core.app

import com.ecency.core.api.broadcast.HiveBroadcaster
import com.ecency.core.hive.ChainTime
import com.ecency.core.hive.sha256
import com.ecency.core.hive.toHex
import com.ecency.core.l10n.L
import com.ecency.core.secure.SecureStore
import com.ecency.core.secure.secureRandomBytes
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlin.coroutines.cancellation.CancellationException

/** What the chain said about a send that was undecided when the app last ran. */
enum class JournalOutcome { WENT_THROUGH, NOT_SENT, UNCONFIRMED }

/**
 * One value-moving send no block is known to have (README "Node failover", design note L5): the transaction id,
 * its expiration, the action id and the account, plus the first operation's name for the message. Nothing secret
 * and no operation body: no key, no signature, no amount, no recipient, no memo. [outcome] is set once the chain decided,
 * and the entry stays until the user dismissed its notice.
 */
data class JournalEntry(
    val account: String,
    val actionId: String,
    val txId: String,
    /** Chain time, "YYYY-MM-DDTHH:MM:SS". */
    val expiration: String,
    val operation: String,
    val outcome: JournalOutcome? = null,
    /** A node took it and the user heard that it is sent: nothing shows unless the chain rules it out ([SendJournal.taken]). */
    val taken: Boolean = false,
    /** What it pays, as a salted hash: tells whether another payment is equal ([pays]), and nothing about this one. */
    val payment: String? = null,
) {
    /** Whether it went in is not known, and the user was told so. */
    val inDoubt: Boolean get() = outcome == null && !taken

    /** Whether [other] ([WalletSends.paymentOf]) is the same payment. An entry that holds none equals nothing. */
    internal fun pays(other: String): Boolean = payment != null && payment == paymentMark(other, salt = payment.take(SALT_CHARS))

    /** RN-style wording for the operation ("transfer", "power up", ...). */
    val label: String get() = WalletCopy.operationLabel(operation)

    val message: String
        get() = when (outcome) {
            JournalOutcome.WENT_THROUGH -> L.native.sendJournal.yourFromWentThrough(label = label, account = account)
            JournalOutcome.NOT_SENT -> L.native.sendJournal.notSent(label = label, account = account)
            JournalOutcome.UNCONFIRMED -> "Could not confirm whether your $label from @$account went through. Please check your wallet or history; start it again only if it is not there."
            null -> L.native.sendJournal.checkingWhetherYourFrom(label = label, account = account)
        }
}

/** One change to the journal's list (record, settle, forget, dismiss, an outcome): pure and idempotent. */
private typealias Change = (List<JournalEntry>) -> List<JournalEntry>

/** The salt, in front, and the hash of [payment] with it. */
private fun paymentMark(payment: String, salt: String = secureRandomBytes(SALT_CHARS / 2).toHex()): String =
    salt + sha256((salt + payment).encodeToByteArray()).toHex()

private const val SALT_CHARS = 32

data class SendJournalState(
    val entries: List<JournalEntry> = emptyList(),
    val checking: Boolean = false,
    /** Actions whose first transaction is on its way ([SendJournal.sending]): nothing is in doubt, so no notice. This run only. */
    internal val sending: Set<String> = emptySet(),
    /** Actions the chain said nothing about for as long as it was asked. This run only: the next start asks again. */
    internal val unanswered: Set<String> = emptySet(),
) {
    /** What [account] should see: its entries, undecided first. An unanswered one can be closed, so no spinner stays for good. */
    fun forAccount(account: String?): List<JournalEntry> =
        if (account == null) emptyList()
        else entries.filter { it.account == account && it.actionId !in sending && (it.inDoubt || it.outcome != null) }
            .map { if (it.outcome == null && it.actionId in unanswered) it.copy(outcome = JournalOutcome.UNCONFIRMED) else it }
            .sortedBy { it.outcome != null }
}

/**
 * The restart journal of undecided sends. Each transaction of a key account's value-moving broadcast is written here
 * before it is sent ([sending], by [SigningModel]), so an app that ends meanwhile still knows it; it shows as a notice
 * once it may have landed without the chain saying so yet ([record]) and is removed when it settles in this run
 * ([settle]); one the chain can no longer tell about stays as that ([unconfirmed]). One that a node took is done for the
 * user, and followed unseen until a block has it ([taken]). A send that still runs decides itself: it may sign anew after
 * the chain ruled its transaction out, so the journal never judges it ([resolve]).
 *
 * At launch ([start]) every entry left from an earlier run is resolved with
 * `transaction_status_api.find_transaction`: in a block it went through, an irreversible expiry means
 * it did not, "too_old" (or the chain's head time past its expiration plus [HiveBroadcaster.AGE_OUT_MILLIS]) cannot
 * be decided any more. The device clock never decides. What it found stays as a notice on the Wallet tab of that
 * account until dismissed.
 *
 * Stored in the secure store (entry [ENTRY]), so it goes with a wipe, and per account with the account's teardown.
 */
class SendJournal internal constructor(private val env: AppEnvironment) : StateModel<SendJournalState>(SendJournalState(), env.dispatchers) {
    private val store: SecureStore get() = env.vault.vault.store
    private var started = false
    /** A start's read is in flight; [startAgain]: another start was asked meanwhile. Main only, as [start]. */
    private var reading = false
    private var startAgain = false
    private var resolver: Job? = null

    /** Changes the store refused (read or write), oldest first, applied again at the next read that works. Main only. */
    private val unsaved = mutableListOf<Change>()

    /** Reads the journal and resolves what an earlier run left. Both apps call it at launch; safe to call again. */
    fun start() {
        if (started) {
            // iOS starts it again on becoming active (after an unlock): one asked while the launch read is in flight
            // reads once more if that read fails, rather than waiting for the next foreground
            if (reading) startAgain = true
            // after a good launch, changes the store refused since (a lock later in the run) are written now
            else if (unsaved.isNotEmpty()) scope.launch { update(null) }
            return
        }
        started = true
        reading = true
        scope.launch {
            // the stored list with every change made while the store refused it ([unsaved]), written back
            val read = update(null)
            reading = false
            if (!read) {
                // the store refused (iOS before the first unlock): the next start reads it again
                started = false
                // once: a start asked during this read; the read it runs retries only for a start asked during it
                if (startAgain) {
                    startAgain = false
                    start()
                }
                return@launch
            }
            startAgain = false
            resolve()
        }
    }

    /** Asks the chain again about the entries still undecided (the Wallet tab's pull to refresh). */
    fun recheck() {
        if (resolver?.isActive == true) return
        scope.launch { resolve() }
    }

    /** The user read [entry]'s notice. Only decided entries can be dismissed. */
    fun dismiss(entry: JournalEntry) {
        if (entry.outcome == null) return
        scope.launch { update { list -> list.filterNot { it.account == entry.account && it.actionId == entry.actionId } } }
    }

    /**
     * [txId] is signed for [account]'s action [actionId] and about to be sent. The notice of an action that was in doubt
     * already stays: the send as a whole still is. [payment]: what it pays ([WalletSends.paymentOf]), stored as a hash.
     */
    internal suspend fun sending(account: String, actionId: String, operation: String, txId: String, expiration: String, payment: String?) {
        withContext(env.dispatchers.main) {
            if (current.entries.none { it.account == account && it.actionId == actionId }) setState { it.copy(sending = it.sending + actionId) }
        }
        put(account, actionId, operation, txId, expiration, payment?.let { paymentMark(it) })
    }

    /** A send of [account]'s action [actionId] may have landed as [txId]: kept until it settles. */
    internal suspend fun record(account: String, actionId: String, operation: String, txId: String, expiration: String) {
        put(account, actionId, operation, txId, expiration)
        noLongerSending(actionId)
    }

    private suspend fun noLongerSending(actionId: String) = withContext(env.dispatchers.main) { setState { it.copy(sending = it.sending - actionId) } }

    /** [payment]: the entry's, null for the one its action has already. */
    private suspend fun put(account: String, actionId: String, operation: String, txId: String, expiration: String, payment: String? = null) {
        update { list ->
            val (own, rest) = list.partition { it.account == account && it.actionId == actionId }
            val all = rest + JournalEntry(account, actionId, txId, expiration, operation, payment = payment ?: own.firstOrNull()?.payment)
            // over the cap those a node took give way, then decided ones (whose notice was not read yet), oldest first; one in
            // doubt is never dropped (WalletSends refuses new sends while the journal is full of them)
            val over = all.size - MAX_ENTRIES
            if (over <= 0) all else {
                val drop = all.filterNot { it.inDoubt }.sortedBy { it.outcome != null }.take(over).toSet()
                all.filterNot { it in drop }
            }
        }
    }

    /**
     * A node took [account]'s action [actionId], so the user hears that it is sent. That node may be cut off from the others:
     * the entry stays, unseen, until a block has it, and shows if the chain rules it out instead.
     */
    internal suspend fun taken(account: String, actionId: String) {
        update { list -> list.map { if (it.account == account && it.actionId == actionId) it.copy(taken = true) else it } }
        noLongerSending(actionId)
        scope.launch {
            // the next blocks come within seconds
            delay(WalletSends.lookupDelay(0))
            recheck()
        }
    }

    /** The chain can no longer say whether [account]'s action [actionId] went in: its notice says so until it is read. */
    internal suspend fun unconfirmed(account: String, actionId: String) {
        update { list -> list.map { if (it.account == account && it.actionId == actionId) it.copy(outcome = JournalOutcome.UNCONFIRMED) else it } }
        noLongerSending(actionId)
    }

    /** The action settled in this run (in a block, or refused): nothing left to resolve. */
    internal suspend fun settle(account: String, actionId: String) {
        update { list -> list.filterNot { it.account == account && it.actionId == actionId } }
        noLongerSending(actionId)
    }

    /** Accounts left the device (logout, logout-all; a wipe clears the store itself): their entries go. Null: all. */
    internal suspend fun forget(accounts: List<String>?) {
        update { list -> if (accounts == null) emptyList() else list.filterNot { it.account in accounts } }
    }

    /**
     * Main thread. A send other than [actionId]'s that pays the same as [payment] and that the user does not know to have
     * gone in: in doubt, not to be confirmed any more, or in a block with its notice unread. Null also when the store does
     * not give the journal: no payment waits for it.
     */
    internal suspend fun equalTo(payment: String, actionId: String): JournalEntry? {
        // a payment made before the launch has read it, or after the store refused that, reads it now
        if (!started || reading) update(null)
        return current.entries.filter { it.actionId != actionId && (it.inDoubt || it.outcome == JournalOutcome.UNCONFIRMED || it.outcome == JournalOutcome.WENT_THROUGH) && it.pays(payment) }
            .minByOrNull { it.outcome == JournalOutcome.WENT_THROUGH }
    }

    /** What the journal asks the chain about: not what a send of this run still works on. */
    private fun open() = current.entries.filter { it.outcome == null && !env.walletSends.isRunning(it.actionId) }

    private suspend fun resolve() {
        val job = scope.launch {
            setState { it.copy(checking = true) }
            try {
                var round = 0
                val asked = mutableSetOf<String>()
                while (true) {
                    val open = open()
                    // one that came in meanwhile, also in the last pause, has all the rounds
                    if (asked.addAll(open.map { it.txId })) round = 0
                    if (open.isEmpty()) break
                    if (round >= MAX_ROUNDS) {
                        setState { it.copy(unanswered = open.map { e -> e.actionId }.toSet()) }
                        break
                    }
                    for (e in open) {
                        val outcome = decide(e) ?: continue
                        // the user heard already that one a node took is sent: only that it never got in is news
                        val news = e.copy(outcome = outcome).takeIf { !e.taken || outcome == JournalOutcome.NOT_SENT }
                        update { list -> list.mapNotNull { if (it.account == e.account && it.actionId == e.actionId && it.txId == e.txId) news else it } }
                        if (e.taken && news != null && news in current.entries) env.ui.toast(news.message, UiMessage.ERROR_TOAST_MILLIS)
                    }
                    if (open().isEmpty()) break
                    // 5, 10, 20 s, then every 30 s, as WalletSends looks up an undecided send
                    delay(WalletSends.lookupDelay(round))
                    round++
                }
            } finally {
                setState { it.copy(checking = false) }
            }
        }
        resolver = job
        job.join()
    }

    /** The chain's answer for [e], or null while it cannot tell yet (or cannot be reached). */
    private suspend fun decide(e: JournalEntry): JournalOutcome? {
        val status = try {
            env.api.hive.transactionStatus(e.txId, e.expiration)
        } catch (c: CancellationException) {
            throw c
        } catch (t: Exception) {
            ErrorReports.quiet(t, "sendJournal.status")
            return null
        }
        return when (status) {
            "within_reversible_block", "within_irreversible_block" -> JournalOutcome.WENT_THROUGH
            "expired_irreversible" -> JournalOutcome.NOT_SENT
            "too_old" -> JournalOutcome.UNCONFIRMED
            else -> {
                val expires = runCatching { ChainTime.toEpochSeconds(e.expiration) * 1000 }.getOrElse { return JournalOutcome.UNCONFIRMED }
                // not in a block (a node's mempool is no block) and not expired yet by the chain's clock (the expiration is
                // given): no need to read its head. A node that answers so long after the expiration ignores it: past
                // [DEVICE_AGE_OUT_MILLIS] by the device's clock, which may be wrong, the head tells
                if ((status == "unknown" || status == "within_mempool") && env.nowMillis() <= expires + DEVICE_AGE_OUT_MILLIS) return null
                val head = try {
                    ChainTime.toEpochSeconds(env.api.hive.chainHead().time) * 1000
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Exception) {
                    ErrorReports.quiet(t, "sendJournal.chainHead")
                    return null
                }
                if (head >= expires + HiveBroadcaster.AGE_OUT_MILLIS) JournalOutcome.UNCONFIRMED else null
            }
        }
    }

    /**
     * Read-modify-write under the store's lock; true when the store read and wrote it. Never throws (but
     * cancellation): a journal the store refuses must not turn a broadcast that went through into an error, so a
     * change the store refused is kept in memory and in [unsaved], and the next read that works applies it again to
     * the stored list (in order) before [change] and writes the result: an entry recorded while locked is not
     * dropped by the stored copy, and one settled, forgotten or dismissed while locked is not brought back by it.
     * Every change is idempotent, so one applied twice (a write that failed after the read) is the same. A null
     * [change] only reconciles ([start]).
     */
    private suspend fun update(change: Change?): Boolean = updates.withLock { updateNow(change) }

    /**
     * One update at a time, from taking [unsaved] to clearing it: two at once after the unlock would both replay the
     * same queued change, and the later write could bring back what the earlier one settled (Greptile on #3756).
     */
    private val updates = kotlinx.coroutines.sync.Mutex()

    private suspend fun updateNow(change: Change?): Boolean {
        val replay = withContext(env.dispatchers.main) { unsaved.toList() }
        val saved = try {
            io {
                store.withLock {
                    // a read the store refused writes nothing: what is stored stays for the next read (a write of the
                    // change over nothing would drop every entry the read could not see)
                    val before = read() ?: return@withLock null
                    val updated = (replay + listOfNotNull(change)).fold(before) { list, c -> c(list) }
                    if (updated != before) write(updated)
                    updated
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ErrorReports.quiet(e, "sendJournal.update")
            null
        }
        withContext(env.dispatchers.main) {
            if (saved != null) {
                // by identity: a concurrent update that saved first may have taken some of them already
                unsaved.removeAll { c -> replay.any { it === c } }
                // what failed meanwhile stays on top of the saved list until it is written too
                setState { it.copy(entries = unsaved.fold(saved) { list, c -> c(list) }) }
            } else if (change != null) {
                unsaved += change
                setState { it.copy(entries = change(it.entries)) }
            }
        }
        return saved != null
    }

    private suspend fun <T> io(block: () -> T): T = withContext(env.dispatchers.io) { block() }

    /** The stored entries; null when the store refused the read. */
    private fun read(): List<JournalEntry>? {
        val raw = try {
            store.getString(ENTRY)
        } catch (e: Exception) {
            ErrorReports.quiet(e, "sendJournal.read")
            return null
        } ?: return emptyList()
        val array = runCatching { Json.parseToJsonElement(raw) as? JsonArray }.getOrNull() ?: return emptyList()
        return array.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            fun s(k: String) = (o[k] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            val account = s("account")?.takeIf(com.ecency.core.secure.KeyVault::isValidUsername) ?: return@mapNotNull null
            JournalEntry(
                account, s("actionId") ?: return@mapNotNull null, s("txId")?.takeIf { TX_ID.matches(it) } ?: return@mapNotNull null,
                s("expiration")?.takeIf { runCatching { ChainTime.toEpochSeconds(it) }.isSuccess } ?: return@mapNotNull null,
                s("operation").orEmpty(), s("outcome")?.let { v -> JournalOutcome.entries.firstOrNull { it.name == v } },
                (o["taken"] as? JsonPrimitive)?.booleanOrNull == true, s("payment"),
            )
        }
    }

    private fun write(entries: List<JournalEntry>) {
        if (entries.isEmpty()) {
            store.delete(ENTRY)
            return
        }
        store.putString(
            ENTRY,
            buildJsonArray {
                entries.forEach { e ->
                    add(buildJsonObject {
                        put("account", e.account)
                        put("actionId", e.actionId)
                        put("txId", e.txId)
                        put("expiration", e.expiration)
                        put("operation", e.operation)
                        e.outcome?.let { put("outcome", it.name) }
                        if (e.taken) put("taken", true)
                        e.payment?.let { put("payment", it) }
                    })
                }
            }.toString(),
        )
    }

    companion object {
        const val ENTRY = "wallet.sendJournal"
        /** Entries kept; undecided ones are never dropped for room. */
        const val MAX_ENTRIES = 32
        /**
         * Lookups after the last entry that came in: about 64 minutes with [WalletSends.lookupDelay]'s pauses. With this
         * phone's clock ahead a transaction lives up to an hour ([WalletModel.MAX_TRANSACTION_LIFETIME_MILLIS]), and
         * its expiry is final a minute or so later.
         */
        private const val MAX_ROUNDS = 130

        /** So long after its expiration, by the device's clock, an "unknown" is not taken at its word (a node ignoring the expiration). */
        const val DEVICE_AGE_OUT_MILLIS = 24 * 3600_000L
        private val TX_ID = Regex("^[0-9a-f]{40}$")
    }
}
