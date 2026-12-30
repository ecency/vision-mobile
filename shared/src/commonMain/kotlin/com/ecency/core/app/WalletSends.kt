package com.ecency.core.app

import com.ecency.core.api.wallet.Vests
import com.ecency.core.api.broadcast.BroadcastException
import com.ecency.core.api.broadcast.ChainRefusal
import com.ecency.core.api.broadcast.OperationJson
import com.ecency.core.api.broadcast.PendingBroadcast
import com.ecency.core.api.broadcast.RepeatSafeOps
import com.ecency.core.auth.AuthException
import com.ecency.core.auth.SigningMethod
import com.ecency.core.auth.loginMethod
import com.ecency.core.hive.KeyRole
import com.ecency.core.l10n.L
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlin.coroutines.cancellation.CancellationException

/** Where one wallet send is. */
sealed interface SendPhase {
    /** Signing (a prompt may show: auth upgrade, HiveSigner page, HiveAuth wallet) and broadcasting. */
    data object Sending : SendPhase

    /**
     * The send may already have gone through and the chain has not said yet. The app keeps asking (a lookup can
     * take about 30 s) and shows a spinner with [message]; there is no retry button: nothing new is signed until
     * the chain said the earlier transaction did not land.
     */
    data class Checking(val message: String = BroadcastException.UNDECIDED_MESSAGE) : SendPhase

    /**
     * Accepted by a node, and in a block when an answer had been lost before ([SendJournal] goes on following the others).
     * [txId] is null when the signer did not report one. [expiresAtMillis]: the signed transaction's expiration (chain time)
     * when this app signed it.
     */
    data class Done(val txId: String?, val method: SigningMethod, val expiresAtMillis: Long? = null) : SendPhase

    /**
     * The chain cannot tell any more whether it went in (BroadcastException.Unconfirmed), or it could not be reached
     * for [WalletSends.CHECK_BOUND_MILLIS]: the user checks the wallet; the action never sends again.
     */
    data class Unconfirmed(val message: String) : SendPhase

    /** Refused or failed before anything could have landed. [retryable]: the same action may be sent again. */
    data class Failed(val error: AppError, val retryable: Boolean) : SendPhase

    /** A signing prompt was closed: nothing was sent. */
    data object Cancelled : SendPhase
}

/**
 * Whether a sheet that sends may be closed: it covers the app, so it waits only while the send goes out. Asking the chain
 * can take minutes; closed then, the send goes on and tells its outcome itself ([WalletSends.disown]).
 */
internal fun maySheetClose(phase: SendPhase?): Boolean = phase !is SendPhase.Sending

/** One user action (a confirmed transfer, power up, claim...): its id is made once, at the confirmation. */
data class WalletSend(val actionId: String, val username: String, val operation: String, val phase: SendPhase) {
    val isFinal: Boolean get() = phase is SendPhase.Done || phase is SendPhase.Unconfirmed || phase is SendPhase.Cancelled || (phase is SendPhase.Failed)
}

data class WalletSendsState(val sends: Map<String, WalletSend> = emptyMap())

/**
 * Every value-moving broadcast of the wallet area (and of hive:// links) goes through here: [send] takes the operations
 * and the action id made when the user confirmed, and runs the broadcast in the app's scope, so leaving the screen does
 * not stop it; a send whose screen went away ([disown]) reports its outcome as a toast.
 * An undecided outcome (the transaction may have landed) is followed up by itself ([SendPhase.Checking]): the same
 * signed transaction is asked about, or re-sent while still valid, through [SigningModel.resume], until the chain
 * decides; that may take until its expiration plus 10 minutes. Screens watch [state] by their action id.
 *
 * A payment equal to one of the account that is still sending or checking, or that the restart journal holds without the
 * user knowing it went in, is asked about first ([meant]).
 *
 * A retry of a [SendPhase.Failed] send ([retry]) is the same action: same id, same operations, so a key account
 * resumes its transaction instead of signing a second one.
 */
class WalletSends internal constructor(private val env: AppEnvironment) : StateModel<WalletSendsState>(WalletSendsState(), env.dispatchers) {
    private class Running(val ops: JsonArray, val authority: KeyRole, var pending: PendingBroadcast? = null, var job: Job? = null) {
        /** What it pays ([paymentOf]), while it is under way: from its last question to its outcome. Main thread. */
        var payment: String? = null
    }

    private val running = mutableMapOf<String, Running>()

    /** Screens (and callers with an onDone) that show a send; a send nobody owns any more reports itself ([orphanDone]). */
    private val owners = mutableMapOf<String, Int>()

    /** What runs when a send ends in [SendPhase.Done], whoever watches it ([afterSuccess]). */
    private val successHooks = mutableMapOf<String, () -> Unit>()

    /**
     * Main thread. [block] runs once [actionId]'s send ends in [SendPhase.Done], even after its screen closed (the send
     * goes on without it); a retryable failure keeps it for the retry until the send is released, any other outcome drops it. Register it before
     * [send]: a send refused at once (the journal full) drops it there. For what belongs to the outcome rather than the screen (an
     * exchange's deposit memo kept, [ExchangeMemos]).
     */
    fun afterSuccess(actionId: String, block: () -> Unit) {
        successHooks[actionId] = block
    }

    internal val successHookCount: Int get() = successHooks.size

    /** What runs with [actionId]'s send once it ends for good, whatever the outcome ([afterOutcome]). */
    private val outcomeHooks = mutableMapOf<String, (WalletSend) -> Unit>()

    /**
     * Main thread. Like [afterSuccess], for every final outcome (a retryable failure waits for the retry): for what must
     * know a send that may have landed (Done, Unconfirmed, an undecided failure) even after its screen closed.
     */
    fun afterOutcome(actionId: String, block: (WalletSend) -> Unit) {
        outcomeHooks[actionId] = block
    }

    /**
     * Main thread. Starts [actionId]'s broadcast; a second call with the same id while it runs does nothing. The caller
     * owns it until [disown] ([onDone] callers own it for good, they hear the outcome).
     */
    fun send(username: String, ops: JsonArray, authority: KeyRole, actionId: String, onDone: (suspend (WalletSend) -> Unit)? = null) {
        if (running[actionId]?.job?.isActive == true) return
        if (current.sends[actionId]?.phase is SendPhase.Done) return
        val operation = SigningModel.operationName(ops)
        owners[actionId] = (owners[actionId] ?: 0) + 1
        // the restart journal keeps every send in doubt; when it is full of them, nothing new that could join them goes out
        if (env.sendJournal.current.entries.count { it.inDoubt } >= SendJournal.MAX_ENTRIES) {
            successHooks.remove(actionId)
            outcomeHooks.remove(actionId)
            setState { it.copy(sends = it.sends + (actionId to WalletSend(actionId, username, operation, SendPhase.Failed(AppError(ErrorKind.UNKNOWN, JOURNAL_FULL, false), retryable = false)))) }
            env.background.launch { onDone?.invoke(current.sends.getValue(actionId)) }
            return
        }
        val r = running.getOrPut(actionId) { Running(ops, authority) }
        r.job = env.background.launch {
            set(WalletSend(actionId, username, operation, SendPhase.Sending))
            val final = drive(username, r, actionId, operation)
            // one main-thread step: the outcome, and who reports it. A screen that disowns right after sees the final
            // phase and releases it; one that disowned before leaves it to the toast. Never both.
            withContext(env.dispatchers.main) {
                r.payment = null
                setState { it.copy(sends = it.sends + (actionId to final)) }
                // a retryable failure keeps it for the retry of the same action ([retry]); any other end drops it
                val retryable = (final.phase as? SendPhase.Failed)?.retryable == true
                if (final.isFinal && !retryable) successHooks.remove(actionId)?.let { hook -> if (final.phase is SendPhase.Done) runCatching { hook() } }
                if (final.isFinal && !retryable) outcomeHooks.remove(actionId)?.let { hook -> runCatching { hook(final) } }
                if (final.isFinal && final.phase !is SendPhase.Failed) running.remove(actionId)
                // nobody waits here any more: the journal goes on asking, now and not only at the next start
                if (final.phase is SendPhase.Unconfirmed) env.sendJournal.recheck()
                if (onDone == null && (owners[actionId] ?: 0) == 0) orphanDone(final)
            }
            // an onDone caller hears the outcome itself
            onDone?.invoke(final)
        }
    }

    /**
     * Main thread. The job running [actionId]'s send right after [send], or null when none started (refused at once). It
     * ends after an `onDone` heard the outcome, or when a logout stopped the send without one ([accountsLeft]).
     */
    internal fun jobOf(actionId: String): Job? = running[actionId]?.job

    /**
     * [send] for a caller that waits for its outcome, whatever screen shows. Null: a logout stopped the send without one
     * ([accountsLeft]), and what was already sent may still go in.
     */
    internal suspend fun outcomeOf(username: String, ops: JsonArray, authority: KeyRole, actionId: String): WalletSend? {
        val final = CompletableDeferred<WalletSend>()
        // the job is taken in the same step: a logout may stop the send before anything else could look for it
        val job = withContext(env.dispatchers.main) {
            send(username, ops, authority, actionId) { final.complete(it) }
            jobOf(actionId)
        }
        // a send that ends by itself hears its outcome inside its job, so [final] comes first
        return select {
            final.onAwait { it }
            job?.onJoin { null }
        }
    }

    /** Sends whose relayed delegation minimum refusal is decided by reading the chain ([decideDelegationFor]). */
    private val decidesDelegation = mutableSetOf<String>()

    /**
     * Main thread, before [send]: a relayed delegation minimum refusal of [actionId] is decided by reading the
     * recipient's delegation ([decideDelegation]). Only the delegation form asks, and only when it read the current
     * delegation: it then refuses an unchanged total before signing, so a total found on chain is one this request set. A dApp or a signing link has no such check (their
     * total may have been the delegation's already), so theirs stays "may have gone through" (issue #3817).
     */
    fun decideDelegationFor(actionId: String) {
        decidesDelegation += actionId
    }

    /** The screen of [actionId] went away. A send still running goes on; its outcome is then toasted ([orphanDone]). */
    fun disown(actionId: String) {
        val left = (owners[actionId] ?: 0) - 1
        if (left > 0) owners[actionId] = left else owners.remove(actionId)
        val s = current.sends[actionId] ?: return
        if (left <= 0 && s.isFinal) release(actionId)
    }

    /** A send whose screen is gone finished: one toast with its outcome, the balances read again once it went through, then it is forgotten. */
    private fun orphanDone(s: WalletSend) {
        if (s.phase is SendPhase.Done) env.wallet.refreshLater()
        val text = when (val p = s.phase) {
            is SendPhase.Done -> WalletCopy.SUCCESSFUL
            is SendPhase.Failed -> WalletCopy.operationFailed(WalletCopy.operationLabel(s.operation).replaceFirstChar { it.uppercase() }, p.error.text)
            is SendPhase.Unconfirmed -> p.message
            else -> null
        }
        val failed = (s.phase as? SendPhase.Failed)?.error
        // an undecided send's long text gets an error toast's time, code or not
        text?.let { if (failed?.undecided == true) env.ui.toast(it, UiMessage.ERROR_TOAST_MILLIS) else if (failed != null) env.ui.toast(it, failed) else env.ui.toast(it) }
        release(s.actionId)
    }

    /** A [SendPhase.Failed] send with `retryable`: the same action again. */
    fun retry(actionId: String, onDone: (suspend (WalletSend) -> Unit)? = null) {
        val s = current.sends[actionId] ?: return
        val r = running[actionId] ?: return
        val phase = s.phase
        if (phase !is SendPhase.Failed || !phase.retryable) return
        owners[actionId] = ((owners[actionId] ?: 1) - 1).coerceAtLeast(0)
        send(s.username, r.ops, r.authority, actionId, onDone)
    }

    /** Forgets a finished send, and with it any retry and its success hook. A send still running is not stopped. */
    fun release(actionId: String) {
        val s = current.sends[actionId] ?: return
        if (!s.isFinal) return
        running.remove(actionId)
        successHooks.remove(actionId)
        outcomeHooks.remove(actionId)
        decidesDelegation.remove(actionId)
        setState { it.copy(sends = it.sends - actionId) }
    }

    fun phase(actionId: String): SendPhase? = current.sends[actionId]?.phase

    /** [actionId]'s send goes on by itself, signing anew once the chain ruled its transaction out. */
    internal fun isRunning(actionId: String): Boolean = phase(actionId).let { it is SendPhase.Sending || it is SendPhase.Checking }

    /**
     * Accounts left the device (logout, logout-all, wipe; null: every account): their sends stop here. A pending holds
     * the account's key in memory, and nothing may sign for an account that is gone; what was already sent is on chain or
     * not, as the chain decides.
     */
    internal fun accountsLeft(usernames: List<String>?) {
        val gone = current.sends.values.filter { usernames == null || it.username in usernames }.map { it.actionId }
        gone.forEach { id ->
            running.remove(id)?.job?.cancel()
            owners.remove(id)
            successHooks.remove(id)
            outcomeHooks.remove(id)
            decidesDelegation.remove(id)
        }
        setState { s -> s.copy(sends = s.sends - gone.toSet()) }
    }

    private suspend fun drive(username: String, r: Running, actionId: String, operation: String): WalletSend {
        fun at(phase: SendPhase) = WalletSend(actionId, username, operation, phase)
        if (!meant(username, r, actionId, operation)) return at(SendPhase.Cancelled)
        // RN: the PIN before a new signature when the app lock is on (a resume signs nothing new); no PIN, nothing sent
        if (r.pending == null && !WalletPin.confirmed(env, r.ops)) return at(SendPhase.Cancelled)
        val started = env.nowMillis()
        var lookups = 0
        val attempt: suspend () -> com.ecency.core.auth.SignedBroadcast = {
            val p = r.pending
            if (p != null) env.signing.resume(username, actionId, operation, p) else env.signing.broadcast(username, r.ops, r.authority, actionId)
        }
        while (true) {
            try {
                val result = attempt()
                return at(SendPhase.Done(result.txId, result.method, result.expiresAtMillis))
            } catch (e: CancellationException) {
                throw e
            } catch (e: AuthException.Cancelled) {
                // the HiveSigner page closed by the user: HiveSigner may have broadcast before it was closed
                if (e.mayHaveSigned) return at(SendPhase.Failed(AppError(ErrorKind.NETWORK, BroadcastException.UNDECIDED_MESSAGE, false, undecided = true), retryable = false))
                return at(SendPhase.Cancelled)
            } catch (e: BroadcastException.Unconfirmed) {
                return at(SendPhase.Unconfirmed(e.message ?: BroadcastException.UNCONFIRMED_MESSAGE))
            } catch (e: BroadcastException.Network) {
                val pending = e.pending
                if (pending == null || !(pending.mayHaveLanded || e.undecided)) {
                    // never reached a node: nothing can have landed; the same action may be tried again
                    r.pending = pending
                    return at(SendPhase.Failed(AppError.from(e, "wallet.send"), retryable = true))
                }
                r.pending = pending
                if (env.nowMillis() - started > CHECK_BOUND_MILLIS) {
                    return at(SendPhase.Unconfirmed(CHECK_LATER))
                }
                set(at(SendPhase.Checking()))
                // inside the resend window the same transaction is re-sent every few seconds; after it only the
                // chain's status is asked, less and less often
                val resendable = pending.resendDeadline?.let { env.nowMillis() < it } ?: false
                delay(if (resendable) RECHECK_MILLIS else lookupDelay(lookups++))
            } catch (e: Exception) {
                // HiveSigner and HiveAuth sign elsewhere: once their request may have been answered, a failure here (a lost
                // relay, a token call without an answer) says nothing about the chain. The user checks the wallet. A key
                // account too may have picked HiveAuth for this send.
                if ((signsElsewhere(username) || e is AuthException.HiveAuth) && mayHaveReachedSigner(e)) {
                    val undecided = AppError(ErrorKind.NETWORK, BroadcastException.UNDECIDED_MESSAGE, false, undecided = true)
                    if (actionId in decidesDelegation && relayedRefusal(e) == ChainRefusal.DELEGATION_TOO_SMALL) {
                        val method = if (e is AuthException.HiveSignerApi) SigningMethod.HIVESIGNER_TOKEN else SigningMethod.HIVEAUTH
                        delegationAsked(r.ops)?.let { asked -> return decideDelegation(asked, method, undecided, ::at) }
                    }
                    return at(SendPhase.Failed(undecided, retryable = false))
                }
                return at(SendPhase.Failed(AppError.from(e, "wallet.send"), retryable = false))
            }
        }
    }

    /**
     * Whether [r] goes out: asked when an equal payment (its payer is part of it) is under way, whoever sent it: a form, a
     * link, a page, or when an earlier run left one in the journal ([SendJournal.equalTo]). One step on the main thread
     * looks for the one under way and notes [r]'s own, so of two confirmed at once the second asks.
     */
    private suspend fun meant(username: String, r: Running, actionId: String, operation: String): Boolean {
        val payment = withContext(env.dispatchers.io) { paymentOf(r.ops) } ?: return true
        return withContext(env.dispatchers.main) {
            val left = env.sendJournal.equalTo(payment, actionId)
            val underWay = running.values.any { it !== r && it.payment == payment }
            val wentThrough = !underWay && left?.outcome == JournalOutcome.WENT_THROUGH
            (!underWay && left == null || env.signing.asksSendAgain(username, operation, wentThrough)).also { if (it) r.payment = payment }
        }
    }

    private suspend fun signsElsewhere(username: String): Boolean = try {
        val m = env.accounts.vaultAccount(username)?.authType?.loginMethod()
        m == com.ecency.core.auth.LoginMethod.HIVESIGNER || m == com.ecency.core.auth.LoginMethod.HIVEAUTH
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ErrorReports.quiet(e, "wallet.signsElsewhere")
        false
    }

    /**
     * Refusals before any request left the app are definite; anything else after a request may have been answered is
     * not. A chain refusal HiveSigner or a HiveAuth wallet relays says nothing about an earlier transaction of the same
     * request, so it stays undecided too, except "Cannot claim that much" (Sentry ECENCY-MOBILE-3VP): whichever
     * transaction claimed it, the reward is gone, and the claim ends as claimed elsewhere.
     */
    internal fun mayHaveReachedSigner(e: Exception): Boolean =
        e !is AuthException.NotSignedIn && e !is AuthException.MissingKey && e !is BroadcastException.InvalidOperation &&
            e !is com.ecency.core.api.InvalidInputException && !(e is AuthException.HiveAuth && (e.signIn || e.reason in DEFINITE_HIVEAUTH)) &&
            !nothingToClaim(e)

    private fun nothingToClaim(e: Exception): Boolean = relayedRefusal(e) == ChainRefusal.NOTHING_TO_CLAIM

    /** One delegate_vesting_shares: who from, to whom, the new total in micro VESTS (null for anything else). */
    private class DelegationAsked(val from: String, val to: String, val microVests: Long)

    private fun delegationAsked(ops: JsonArray): DelegationAsked? {
        val op = (ops.singleOrNull() as? JsonArray)?.takeIf { it.size == 2 } ?: return null
        if ((op[0] as? kotlinx.serialization.json.JsonPrimitive)?.content != "delegate_vesting_shares") return null
        val body = op[1] as? kotlinx.serialization.json.JsonObject ?: return null
        fun field(name: String) = (body[name] as? kotlinx.serialization.json.JsonPrimitive)?.content
        val shares = field("vesting_shares")?.takeIf { it.endsWith(" VESTS") } ?: return null
        return DelegationAsked(field("delegator") ?: return null, field("delegatee") ?: return null, kotlin.math.round(Vests.amount(shares) * 1e6).toLong())
    }

    /**
     * HiveSigner or a HiveAuth wallet relayed hived's delegation minimum refusal for a send that may have gone through:
     * an earlier transaction of the same request that landed draws the same refusal on a resend. The recipient's
     * delegation is read again, a few times (a node may not have the transaction yet): the total asked for is there,
     * the delegation is done (what was asked for is a total, whichever transaction set it). Never there is no proof of a
     * refusal (every read may come from a node behind): it stays "may have gone through", with hived's minimum as the
     * likely reason. A read that fails leaves it undecided. Here, not on the screen, so a screen closed meanwhile still
     * gets its outcome told, and a logout stops it with the account's other sends (issue #3817).
     */
    private suspend fun decideDelegation(asked: DelegationAsked, method: SigningMethod, undecided: AppError, at: (SendPhase) -> WalletSend): WalletSend {
        set(at(SendPhase.Checking()))
        for (attempt in 0 until DECIDE_READS) {
            if (attempt > 0) delay(DECIDE_READ_PAUSE_MILLIS)
            val now = try {
                env.walletApi.delegationTo(asked.from, asked.to)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReports.quiet(e, "wallet.decideDelegation")
                return at(SendPhase.Failed(undecided, retryable = false))
            }
            val total = now?.let { kotlin.math.round(Vests.amount(it.vestingShares) * 1e6).toLong() } ?: 0L
            if (total == asked.microVests) return at(SendPhase.Done(null, method))
        }
        return at(SendPhase.Failed(undecided.copy(message = undecided.message + " " + ChainRefusal.DELEGATION_TOO_SMALL.message), retryable = false))
    }


    /** The chain refusal HiveSigner or a HiveAuth wallet relayed in [e], if any. */
    private fun relayedRefusal(e: Exception): ChainRefusal? = when (e) {
        is AuthException.HiveSignerApi -> ChainRefusal.of(e.description, e.error)
        is AuthException.HiveAuth -> ChainRefusal.of(e.detail)
        else -> null
    }

    private suspend fun set(send: WalletSend) = kotlinx.coroutines.withContext(env.dispatchers.main) {
        setState { it.copy(sends = it.sends + (send.actionId to send)) }
    }

    companion object {
        /**
         * What [ops] pay, to compare two sends: null when none pays each time it goes through ([RepeatSafeOps.paysEachTime])
         * or the app does not know them. Without what differs between two equal ones: the ids and an order's end, made anew
         * for each, its price, which goes with the market, and an encrypted memo's text.
         */
        internal fun paymentOf(ops: JsonArray): String? {
            val operations = try {
                ops.map { OperationJson.decodeOwn(it as? JsonArray ?: return null) }
            } catch (_: BroadcastException) {
                return null
            }
            if (operations.none(RepeatSafeOps::paysEachTime)) return null
            return JsonArray(operations.map { op ->
                val (name, body) = OperationJson.encode(op)
                JsonArray(listOf(name, JsonObject((body as JsonObject).filterKeys { it !in MADE_ANEW }.mapValues { (key, value) ->
                    if (key == "memo" && (value as? JsonPrimitive)?.contentOrNull?.startsWith("#") == true) JsonPrimitive("#") else value
                })))
            }).toString()
        }

        /** Reads of the recipient's delegation that decide a relayed minimum refusal, and the pause between them. */
        const val DECIDE_READS = 3
        const val DECIDE_READ_PAUSE_MILLIS = 5_000L

        /** Pause between two re-sends of an undecided send while its transaction can still be accepted. */
        const val RECHECK_MILLIS = 5_000L

        /** Pauses between status lookups once re-sending is over: 5, 10, 20 s, then every 30 s. */
        private val LOOKUP_MILLIS = longArrayOf(5_000L, 10_000L, 20_000L, 30_000L)

        /** The pause before status lookup number [n] (0 based) of an undecided send; also the journal's at launch. */
        fun lookupDelay(n: Int): Long = LOOKUP_MILLIS[n.coerceIn(0, LOOKUP_MILLIS.size - 1)]

        /** Fields of a payment that differ between two equal ones ([paymentOf]). */
        private val MADE_ANEW = setOf("requestid", "request_id", "orderid", "expiration", "min_to_receive", "exchange_rate")

        /** After this long without an answer the screen stops waiting; the restart journal goes on asking. */
        const val CHECK_BOUND_MILLIS = 15 * 60_000L

        val CHECK_LATER: String get() = L.native.walletSends.checkLater

        /** HiveAuth answers that say the wallet did not sign (or was never asked). */
        private val DEFINITE_HIVEAUTH = setOf(
            AuthException.HiveAuth.Reason.REJECTED, AuthException.HiveAuth.Reason.NOT_CONNECTED, AuthException.HiveAuth.Reason.SESSION_EXPIRED,
            AuthException.HiveAuth.Reason.NOT_BROADCAST, AuthException.HiveAuth.Reason.NO_SESSION,
        )

        val JOURNAL_FULL: String get() = L.native.walletSends.journalFull
    }
}

/** The sends one screen owns: each is disowned once, when the screen handled its outcome or went away. Main thread. */
internal class SendOwnership(private val sends: WalletSends) {
    private val owned = mutableSetOf<String>()

    fun owns(actionId: String) {
        owned += actionId
    }

    fun done(actionId: String) {
        if (owned.remove(actionId)) sends.disown(actionId)
    }

    fun closeAll() = owned.toList().forEach(::done)
}
