package com.ecency.core.app

import com.ecency.core.api.broadcast.OperationJson
import com.ecency.core.auth.AuthException
import com.ecency.core.auth.KeyLogin
import com.ecency.core.auth.AuthUpgradeChoice
import com.ecency.core.auth.HiveAuthProtocol
import com.ecency.core.auth.HiveAuthSession
import com.ecency.core.auth.HiveAuthWait
import com.ecency.core.auth.HiveSigner
import com.ecency.core.auth.HiveSignerApi
import com.ecency.core.auth.HiveSignerSignResult
import com.ecency.core.auth.LoginMethod
import com.ecency.core.auth.OperationAuthority
import com.ecency.core.auth.SignedBroadcast
import com.ecency.core.auth.SigningBackends
import com.ecency.core.auth.SigningRouter
import com.ecency.core.auth.KeyInput
import com.ecency.core.auth.TempActiveKey
import com.ecency.core.auth.loginMethod
import com.ecency.core.hive.KeyRole
import com.ecency.core.hive.PrivateKey
import com.ecency.core.l10n.L
import com.ecency.core.secure.VaultAccount
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.coroutines.cancellation.CancellationException

/** What a signing step needs from the user right now. */
sealed interface SigningPrompt {
    val username: String

    /**
     * RN authUpgradeSheet: the operation needs [authority] and the account cannot sign it as is. [keyEntry] is
     * true for the active authority (the key goes into [TempActiveKey] for one signature within 60 s).
     */
    data class AuthUpgrade(
        override val username: String,
        val authority: KeyRole,
        val operation: String,
        val keyEntry: Boolean,
        val validating: Boolean = false,
        val error: String? = null,
    ) : SigningPrompt

    /** RN hiveSignerModal: HiveSigner's signing page in the in-app web view. */
    data class HiveSignerHot(override val username: String, val url: String) : SigningPrompt

    /**
     * RN hiveAuthBroadcastSheet: the request waits for the wallet app; [link] brings it up. A wallet the relay has no
     * session of signs in first, under this same prompt: two requests, one after the other.
     */
    data class HiveAuthBroadcast(
        override val username: String,
        val step: HiveAuthStep,
        val link: String? = null,
        val expiresAtMillis: Long = 0,
        /** The relay request [link] belongs to; the wallet opens by itself once per request ([walletOpened]). */
        val requestId: String? = null,
        val openWallet: Boolean = false,
        val turn: Turn = Turn.ONLY,
    ) : SigningPrompt {
        /** The request alone, or the wallet's sign in and the request after it: the user approves both, so the sheet counts them. */
        enum class Turn { ONLY, SIGN_IN, AFTER_SIGN_IN }

        val message: String
            get() = when {
                step != HiveAuthStep.WAITING -> HiveAuthCopy.INITIATING
                turn == Turn.SIGN_IN -> AuthUiCopy.APPROVE_THE_SIGN_IN_FIRST
                turn == Turn.AFTER_SIGN_IN -> AuthUiCopy.APPROVE_THE_REQUEST_AFTER_SIGN_IN
                else -> AuthUiCopy.APPROVE_THE_REQUEST_IN
            }
    }

    /**
     * A payment equal to one that is not confirmed yet, or that went through ([wentThrough]) while the user does not know
     * it ([WalletSends]): question [id] ([Questions]) asks whether it goes out all the same ([SigningModel.sendAgain]) or
     * not ([SigningModel.cancel]).
     */
    data class SendAgain(override val username: String, val operation: String, val id: Long, val wentThrough: Boolean) : SigningPrompt {
        val message: String
            get() = with(L.native.walletSends) {
                val label = WalletCopy.operationLabel(operation)
                if (wentThrough) sameWentThrough(label = label, account = username) else sameUnconfirmed(label = label, account = username)
            }
    }
}

data class SigningState(val prompt: SigningPrompt? = null)

/**
 * Every broadcast of the app goes through here ([broadcast]): the shared [SigningRouter] decides, this model
 * acts for it ([SigningBackends]). Key accounts sign locally (same transaction on retry), HiveSigner accounts
 * post with their token and sign anything else on HiveSigner's page, HiveAuth accounts sign in the wallet
 * app; the auth upgrade asks for an active key. One prompt shows at a time; [cancel] closes it, which fails
 * the waiting broadcast with [AuthException.Cancelled].
 */
class SigningModel internal constructor(private val env: AppEnvironment) :
    StateModel<SigningState>(SigningState(), env.dispatchers), SigningBackends {

    val tempActiveKey = TempActiveKey(env.nowMillis)
    val router = SigningRouter(this, tempActiveKey)

    private val promptLock = Mutex()

    /** Per account, when its recent broadcasts started and for which action (null: none named), newest last. */
    @OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)
    private val started = kotlin.concurrent.atomics.AtomicReference<Map<String, List<Pair<String?, Long>>>>(emptyMap())

    @OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)
    private fun noteStart(username: String, actionId: String?) {
        val at = env.nowMillis()
        while (true) {
            val old = started.load()
            val next = old + (username to ((old[username].orEmpty()) + (actionId to at)).takeLast(RECENT_STARTS))
            if (started.compareAndSet(old, next)) return
        }
    }

    /**
     * Whether a broadcast for [username] other than those of [known] actions started at or after [since] (this
     * phone's clock): a balance read sent before it cannot tell what that one spent (the swap form's balance,
     * WalletModel.spent).
     */
    @OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)
    internal fun broadcastSince(username: String, since: Long, known: Set<String>): Boolean =
        started.load()[username].orEmpty().any { (id, at) -> at >= since && (id == null || id !in known) }
    private var cancelSignal: CompletableDeferred<Unit>? = null
    private var hotResult: CompletableDeferred<HiveSignerSignResult>? = null
    private var upgradeChoice: CompletableDeferred<AuthUpgradeChoice?>? = null
    private var sendAgainYes: CompletableDeferred<Unit>? = null

    /** Signs and broadcasts [ops] for [username] with [authority] (default: the operations' own). */
    @Throws(Exception::class)
    suspend fun broadcast(username: String, ops: JsonArray, authority: KeyRole = OperationAuthority.required(ops)): SignedBroadcast =
        withContext(generationOf(username)) { noteStart(username, null); router.broadcast(username, ops, authority) }

    /**
     * As [broadcast], for one user action named by [actionId] (made once when the user confirms, e.g. with
     * [AppEnvironment.idempotencyKey]): retrying that action resumes its transaction, and nothing else does. A
     * later action with the same operations (a second, deliberate transfer) gets its own id and its own transaction.
     */
    @Throws(Exception::class)
    suspend fun broadcast(username: String, ops: JsonArray, authority: KeyRole, actionId: String): SignedBroadcast =
        withContext(SigningAction(actionId) + generationOf(username)) { noteStart(username, actionId); router.broadcast(username, ops, authority) }

    /**
     * Asks again about a key account's send that ended undecided ([com.ecency.core.api.broadcast.BroadcastException.Network]
     * with a pending whose transaction may have landed): the same signed transaction is re-sent while it can still be
     * accepted, otherwise the chain is asked, and a new transaction is signed only after the chain said the earlier
     * one did not land ([com.ecency.core.api.broadcast.PendingBroadcast.send]). No key or prompt is needed: the
     * pending holds its own. The journal follows it as for [broadcast].
     */
    @Throws(Exception::class)
    suspend fun resume(username: String, actionId: String, operation: String, pending: com.ecency.core.api.broadcast.PendingBroadcast): SignedBroadcast =
        journaled(username, actionId, operation) { noteStart(username, actionId); pending.send() }
            .let { SignedBroadcast(com.ecency.core.auth.SigningMethod.KEY, it.txId, expiresAtMillis = it.expiresAtMillis) }

    private suspend fun journaled(
        username: String,
        actionId: String,
        operation: String,
        send: suspend () -> com.ecency.core.api.broadcast.BroadcastResult,
    ): com.ecency.core.api.broadcast.BroadcastResult {
        try {
            // not cancellable, as the failure paths: a settle cut off after its write would leave the queued record
            // of this send to be replayed over it (CodeRabbit on #3756)
            return send().also { withContext(kotlinx.coroutines.NonCancellable) { if (it.inBlock) env.sendJournal.settle(username, actionId) else env.sendJournal.taken(username, actionId) } }
        } catch (e: com.ecency.core.api.broadcast.BroadcastException.Network) {
            val pending = e.pending
            val tx = pending?.signed
            withContext(kotlinx.coroutines.NonCancellable) {
                if (pending != null && tx != null && pending.mayHaveLanded) {
                    env.sendJournal.record(username, actionId, operation, tx.id, tx.transaction.expiration)
                } else if (pending != null) {
                    // nothing of this action is in doubt: a transaction kept from before was ruled out by the chain
                    env.sendJournal.settle(username, actionId)
                }
            }
            throw e
        } catch (e: com.ecency.core.api.broadcast.BroadcastException.Unconfirmed) {
            // closed, not decided: the same payment asks first, and the notice stays until it is read
            withContext(kotlinx.coroutines.NonCancellable) { env.sendJournal.unconfirmed(username, actionId) }
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // decided in this run (refused): nothing to resolve later
            withContext(kotlinx.coroutines.NonCancellable) { env.sendJournal.settle(username, actionId) }
            throw e
        }
    }

    /**
     * Drops everything held for every account (the PIN wipe): the active key, the prompt on screen and every
     * prompt still waiting its turn; each waiting broadcast fails as cancelled. Main thread.
     */
    internal fun forgetAll() {
        tempActiveKey.clear()
        generation++
        cancel()
    }

    /** Moved by [forgetAll] (on main): a broadcast started before it never shows a prompt after it. */
    @kotlin.concurrent.Volatile
    private var generation = 0

    /** Per account, moved by [forget] (on main): a broadcast of a signed-out account never prompts after it. */
    @kotlin.concurrent.Volatile
    private var accountGenerations: Map<String, Int> = emptyMap()

    private fun generationOf(username: String) = SigningGeneration(generation, username, accountGenerations[username] ?: 0)

    /** Drops anything held for [username] (sign-out), also its sends waiting their turn for a prompt. Main thread. */
    internal fun forget(username: String) {
        tempActiveKey.clear()
        accountGenerations = accountGenerations + (username to (accountGenerations[username] ?: 0) + 1)
        val p = current.prompt
        if (p != null && p.username == username) cancel()
    }

    // ---- what the UI calls ----

    /** The UI brought the wallet up for the waiting HiveAuth request. */
    fun walletOpened() = setState { s ->
        val p = s.prompt
        if (p is SigningPrompt.HiveAuthBroadcast) s.copy(prompt = p.copy(openWallet = false)) else s
    }

    /** Closes the current prompt; the broadcast waiting on it fails as cancelled. */
    fun cancel() {
        upgradeChoice?.complete(null)
        cancelSignal?.complete(Unit)
    }

    /**
     * A navigation inside the HiveSigner page. True when it reported the outcome (the web view stops loading
     * it); only the redirect URI or HiveSigner's own success page count ([HiveSigner.parseSignResult]).
     */
    fun hotSignNavigation(url: String): Boolean {
        if (current.prompt !is SigningPrompt.HiveSignerHot) return false
        val result = HiveSigner.parseSignResult(url, env.auth.hiveSigner) ?: return false
        hotResult?.complete(result)
        return true
    }

    /** The yes of a [SigningPrompt.SendAgain], given to question [id]; one that comes too early counts for nothing ([Questions]). */
    fun sendAgain(id: Long) {
        if ((current.prompt as? SigningPrompt.SendAgain)?.id == id && env.questions.takesYes(id)) sendAgainYes?.complete(Unit)
    }

    /** Upgrade sheet: sign with HiveSigner or HiveAuth instead. */
    fun chooseUpgrade(choice: AuthUpgradeChoice) {
        if (choice == AuthUpgradeChoice.KEY) return
        upgradeChoice?.complete(choice)
    }

    /**
     * Upgrade sheet "Sign": [input] is the active private key or the master password. It must derive the key
     * of the prompt's authority that is on the account on chain (RN invalid_key / key_mismatch); then it is
     * held for that account for one signature within 60 s.
     */
    fun submitUpgradeKey(input: String) {
        val prompt = current.prompt as? SigningPrompt.AuthUpgrade ?: return
        if (!prompt.keyEntry || prompt.validating) return
        val deferred = upgradeChoice ?: return
        setPrompt(prompt.copy(validating = true, error = null))
        scope.launch {
            val error = try {
                // the one normaliser for every key entry (RN #3600): chat app spaces and zero-width characters
                val cleaned = KeyInput.secret(input)
                val wif = runCatching { PrivateKey.fromWif(cleaned) }.getOrNull()
                // anything else is a master password, as at sign-in, also one shaped like a WIF that fails its checksum
                val notAPassword = cleaned.isEmpty() || KeyLogin.isPublicKey(cleaned)
                val key = wif ?: if (notAPassword) null else PrivateKey.fromLogin(prompt.username, cleaned, prompt.authority)
                if (KeyLogin.isPublicKey(cleaned)) {
                    AppError.PUBLIC_KEY_GIVEN
                } else if (key == null) {
                    INVALID_KEY
                } else {
                    val chain = env.chain.authorities(prompt.username)
                    val public = key.publicKey().toString()
                    if (chain == null || public !in chain.keysFor(prompt.authority)) {
                        // a private key of another role of this account: say which one (RN #3600)
                        val other = if (wif != null && chain != null) KeyLogin.rolesOf(public, chain).firstOrNull() else null
                        when {
                            other != null -> wrongRole(other, prompt.authority)
                            // shaped like a private key and deriving nothing of the account: a mistyped key
                            wif == null && KeyLogin.looksLikeWif(cleaned) -> INVALID_KEY
                            else -> KEY_MISMATCH
                        }
                    } else if (!KeyLogin.keyMatchesRole(key.toWif(), prompt.authority, chain)) {
                        // on the account, but its weight is below the threshold: the chain would refuse the signature
                        AppError.KEY_BELOW_THRESHOLD
                    } else {
                        tempActiveKey.set(prompt.username, key.toWif())
                        null
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppError.from(e, "signing.submitUpgradeKey").message
            }
            if (error == null) {
                deferred.complete(AuthUpgradeChoice.KEY)
            } else {
                setState { s ->
                    val p = s.prompt
                    if (p is SigningPrompt.AuthUpgrade && p.username == prompt.username) s.copy(prompt = p.copy(validating = false, error = error)) else s
                }
            }
        }
    }

    /** Main thread. Asks whether a payment equal to an earlier one goes out all the same ([SigningPrompt.SendAgain]). */
    internal suspend fun asksSendAgain(username: String, operation: String, wentThrough: Boolean): Boolean {
        val id = env.questions.nextId()
        val yes = CompletableDeferred<Unit>()
        return try {
            withContext(generationOf(username)) {
                prompted(SigningPrompt.SendAgain(username, operation, id, wentThrough), onStart = { sendAgainYes = yes }) { yes.await() }
            }
            true
        } catch (e: AuthException.Cancelled) {
            false
        } finally {
            sendAgainYes = null
            env.questions.gone(id)
        }
    }

    // ---- SigningBackends ----

    override suspend fun account(username: String): VaultAccount? = env.accounts.vaultAccount(username)

    override suspend fun hasPostingAuthorization(username: String): Boolean =
        env.chain.authorities(username)?.grantsPostingTo() == true

    override suspend fun broadcastWithKey(username: String, ops: JsonArray, key: PrivateKey, authority: KeyRole): com.ecency.core.api.broadcast.BroadcastResult? {
        val operations = withContext(env.dispatchers.io) { ops.map { OperationJson.decodeOwn(it as? JsonArray ?: JsonArray(emptyList())) } }
        val action = kotlinx.coroutines.currentCoroutineContext()[SigningAction]?.id
        val broadcaster = env.api.broadcaster
        return when {
            // one user action: only its retry resumes it; the user is part of the key. Each transaction signed for it is
            // in the restart journal before it is sent, until the action settles.
            action != null -> {
                val payment = withContext(env.dispatchers.io) { WalletSends.paymentOf(ops) }
                journaled(username, action, operationName(ops)) {
                    broadcaster.broadcastAction(actionKey(username, action, ops), operations, key) { tx ->
                        env.sendJournal.sending(username, action, operationName(ops), tx.id, tx.transaction.expiration, payment)
                    }
                }
            }
            // repeating these changes nothing (a vote, a follow, a post edit): the operations' JSON is the key
            com.ecency.core.api.broadcast.RepeatSafeOps.all(operations) -> broadcaster.broadcastIdempotent("ops/$username/$ops", operations, key)
            // anything that moves value must name its action, or a deliberate second transfer could read as a retry
            else -> throw com.ecency.core.api.broadcast.BroadcastException.InvalidOperation(ACTION_ID_REQUIRED)
        }
    }

    override suspend fun broadcastWithHiveSignerToken(username: String, ops: JsonArray, accessToken: String): String? {
        val result = HiveSignerApi(env.auth.http).broadcast(accessToken, ops)
        return runCatching { result?.jsonObject?.get("id")?.jsonPrimitive?.contentOrNull }.getOrNull()
    }

    override suspend fun broadcastWithHiveSignerHot(username: String, ops: JsonArray, authority: KeyRole): HiveSignerSignResult {
        val deferred = CompletableDeferred<HiveSignerSignResult>()
        return try {
            prompted(SigningPrompt.HiveSignerHot(username, HiveSigner.hotSignUrl(ops, env.auth.hiveSigner)), onStart = { hotResult = deferred }) {
                deferred.await()
            }
        } catch (e: AuthException.Cancelled) {
            // the page reports its outcome only by a redirect; closed without one, HiveSigner may still have broadcast
            throw AuthException.Cancelled(HOT_PAGE_CLOSED, mayHaveSigned = true)
        } finally {
            hotResult = null
        }
    }

    /**
     * RN useHiveAuth. An account that signed in with HiveAuth sends under its stored session; when the relay has none of
     * its wallet any more, the wallet signs in again with the stored key and the request goes out once more. Any other
     * account (the auth upgrade offers the wallet to all of them) has no session: its wallet signs in first, with a new
     * key kept for this send alone (beyond RN: a wallet reads only what comes under a key it has).
     */
    @OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)
    override suspend fun broadcastWithHiveAuth(username: String, ops: JsonArray, authority: KeyRole): String? {
        val account = env.accounts.vaultAccount(username) ?: throw AuthException.NotSignedIn()
        val hasSession = account.authType?.loginMethod() == LoginMethod.HIVEAUTH
        val session = if (hasSession) {
            val key = account.hiveAuthKey?.takeIf { it.isNotEmpty() }
                ?: throw AuthException.HiveAuth(AuthException.HiveAuth.Reason.SESSION_EXPIRED, AuthException.HiveAuth.NO_KEY)
            HiveAuthSession(username, key, account.hiveAuthToken, account.hiveAuthExpiry)
        } else {
            HiveAuthSession(username, HiveAuthProtocol.newAuthKey(), null, 0)
        }
        // never weaker than the authority the router resolved; HiveAuth has no owner key type
        val keyType = OperationAuthority.hiveAuthKeyType(ops).let { if (it == KeyRole.POSTING && authority == KeyRole.ACTIVE) KeyRole.ACTIVE else it }
        if (keyType == KeyRole.OWNER || authority == KeyRole.OWNER) throw AuthException.UnsupportedOperation(L.native.dappBridgeOps.ownerRefused)
        // once the request reached the relay, the wallet app can still sign and broadcast it after the prompt closed
        val sent = kotlin.concurrent.atomics.AtomicBoolean(false)
        val txId = try {
            prompted(SigningPrompt.HiveAuthBroadcast(username, HiveAuthStep.INITIATING)) {
                val send: suspend (HiveAuthSession) -> String? = { s ->
                    env.hiveAuth.broadcast(s, keyType, ops, onSent = { sent.store(true) }) { waitForWallet(it) }.txId
                }
                if (!hasSession) return@prompted send(walletSignIn(session))
                try {
                    send(session)
                } catch (e: AuthException.HiveAuth) {
                    if (e.reason != AuthException.HiveAuth.Reason.NO_SESSION) throw e
                    // no wallet got that request: the next one is the first that can be signed
                    sent.store(false)
                    send(walletSignIn(session).also { saveWalletSession(it) })
                }
            }
        } catch (e: AuthException.Cancelled) {
            if (sent.load()) throw AuthException.Cancelled(HIVE_AUTH_CLOSED, mayHaveSigned = true)
            throw e
        }
        return confirmedOnChain(txId, ops)
    }

    /** The relay holds a request for the wallet: the prompt shows its link and time, and brings the wallet up for it once. */
    private fun waitForWallet(wait: HiveAuthWait) = walletPrompt { p ->
        p.copy(
            step = HiveAuthStep.WAITING, link = wait.link, expiresAtMillis = wait.expiresAtMillis,
            requestId = wait.uuid, openWallet = p.requestId != wait.uuid || p.openWallet,
        )
    }

    private fun walletPrompt(change: (SigningPrompt.HiveAuthBroadcast) -> SigningPrompt.HiveAuthBroadcast) = setState { s ->
        val p = s.prompt
        if (p is SigningPrompt.HiveAuthBroadcast) s.copy(prompt = change(p)) else s
    }

    /** The wallet gives [session]'s key a session at the relay (again). It signs nothing. */
    private suspend fun walletSignIn(session: HiveAuthSession): HiveAuthSession {
        walletPrompt { it.copy(turn = SigningPrompt.HiveAuthBroadcast.Turn.SIGN_IN) }
        val signedIn = env.hiveAuth.authenticate(session.username, null, session.key, session.token) { waitForWallet(it) }.session
        // answered: its link and time are not the next request's
        walletPrompt { it.copy(step = HiveAuthStep.INITIATING, link = null, expiresAtMillis = 0, turn = SigningPrompt.HiveAuthBroadcast.Turn.AFTER_SIGN_IN) }
        return if (signedIn.expiresAtMillis > 0) signedIn else signedIn.copy(expiresAtMillis = session.expiresAtMillis)
    }

    /** RN updateHiveAuthSession: the account's next send finds the relay's session. Not saved, only that send signs in again. */
    private suspend fun saveWalletSession(session: HiveAuthSession) = try {
        env.accounts.updateHiveAuthSession(session.username, session.token, session.expiresAtMillis)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ErrorReports.quiet(e, "signing.hiveAuthSession")
    }

    /**
     * A HiveAuth `sign_ack` is the relay's word: the transaction it names must be in a block
     * (`transaction_status_api.find_transaction` says a reversible or irreversible block; the mempool is not enough)
     * and carry the operations the user approved (`condenser_api.get_transaction`, compared as [sameOperations])
     * before the send counts as done. A node without the status API is asked for the transaction alone. Asked
     * [HIVE_AUTH_LOOKUPS] times, [HIVE_AUTH_LOOKUP_MILLIS] apart; not confirmed by then (no transaction id, other
     * operations, or none readable), it ends as [com.ecency.core.api.broadcast.BroadcastException.Unconfirmed]: the
     * user checks the wallet, nothing is sent again.
     */
    private suspend fun confirmedOnChain(txId: String?, ops: JsonArray): String {
        val id = txId?.trim()?.lowercase()?.takeIf { TX_ID.matches(it) }
            ?: throw com.ecency.core.api.broadcast.BroadcastException.Unconfirmed(txId.orEmpty())
        repeat(HIVE_AUTH_LOOKUPS) { attempt ->
            val status = try {
                env.api.hive.transactionStatus(id, null) ?: STATUS_UNAVAILABLE
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReports.quiet(e, "signing.hiveAuthStatus")
                STATUS_UNAVAILABLE
            }
            if (status in IN_BLOCK || status == STATUS_UNAVAILABLE) {
                val onChain = try {
                    env.api.hive.transactionOperations(id)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    ErrorReports.quiet(e, "signing.hiveAuthOperations")
                    null
                }
                if (onChain != null) {
                    if (sameOperations(ops, onChain)) return id
                    // a real transaction, but not the one the user approved
                    throw com.ecency.core.api.broadcast.BroadcastException.Unconfirmed(id)
                }
            }
            if (attempt < HIVE_AUTH_LOOKUPS - 1) delay(HIVE_AUTH_LOOKUP_MILLIS)
        }
        throw com.ecency.core.api.broadcast.BroadcastException.Unconfirmed(id)
    }

    /** In-app owner signing is not offered yet: always declined. */
    override suspend fun confirmOwnerSigning(username: String, operationName: String): Boolean = false

    override suspend fun showAuthUpgrade(username: String, authority: KeyRole, operationName: String): AuthUpgradeChoice? {
        val deferred = CompletableDeferred<AuthUpgradeChoice?>()
        val prompt = SigningPrompt.AuthUpgrade(username, authority, operationName, keyEntry = authority == KeyRole.ACTIVE)
        return try {
            prompted(prompt, onStart = { upgradeChoice = deferred }) { deferred.await() }
        } catch (e: AuthException.Cancelled) {
            null
        } finally {
            upgradeChoice = null
        }
    }

    /**
     * Shows [prompt] while [block] runs, one prompt at a time. [cancel] ends it with [AuthException.Cancelled].
     */
    private suspend fun <T> prompted(prompt: SigningPrompt, onStart: () -> Unit = {}, block: suspend () -> T): T {
        // the broadcast's own start; a prompt asked for outside one counts from now
        val started = kotlinx.coroutines.currentCoroutineContext()[SigningGeneration]
        val asked = started?.value ?: generation
        return promptLock.withLock {
            val cancelled = CompletableDeferred<Unit>()
            withContext(env.dispatchers.main) {
                // a wipe since this broadcast started (while it waited for the prompt before it, or a fallback
                // after the wipe closed its first prompt): it never shows
                if (generation != asked) throw AuthException.Cancelled()
                // the account signed out since this send started (it waited behind another prompt): it never shows
                if (started != null && (accountGenerations[started.username] ?: 0) != started.account) throw AuthException.Cancelled()
                cancelSignal = cancelled
                onStart()
                setPrompt(prompt)
            }
            try {
                coroutineScope {
                    val work = async { block() }
                    select {
                        work.onAwait { it }
                        cancelled.onAwait {
                            work.cancel()
                            throw AuthException.Cancelled()
                        }
                    }
                }
            } finally {
                withContext(kotlinx.coroutines.NonCancellable + env.dispatchers.main) {
                    if (cancelSignal === cancelled) cancelSignal = null
                    setState { s -> if (s.prompt?.let { it::class == prompt::class && it.username == prompt.username } == true) s.copy(prompt = null) else s }
                }
            }
        }
    }

    private fun setPrompt(prompt: SigningPrompt) = setState { it.copy(prompt = prompt) }

    companion object {
        /** Broadcast starts kept per account: plenty for a few minutes of sends. */
        private const val RECENT_STARTS = 50

        /** How often, and how far apart, a HiveAuth transaction is looked up on chain (about 30 s, ten blocks). */
        const val HIVE_AUTH_LOOKUPS = 10
        const val HIVE_AUTH_LOOKUP_MILLIS = 3_000L
        private val TX_ID = Regex("^[0-9a-f]{40}$")
        private val IN_BLOCK = setOf("within_reversible_block", "within_irreversible_block")

        /** find_transaction failed or is not served by the node: the transaction itself is asked for. */
        private const val STATUS_UNAVAILABLE = ""

        /**
         * Whether the chain's [onChain] operations are the [sent] ones: the same count, and each with the same name
         * (`vote`, `vote_operation` and the `{type, value}` form read alike) and the same fields, read through the
         * operation serializer where it knows the operation (so number and text spellings and default fields agree;
         * the app's own posting authority `account_update` included, [com.ecency.core.api.broadcast.OperationJson.decodeOwn]),
         * else as JSON (key order does not matter, and a field set to null reads as an absent one: the chain answers
         * `"owner": null` for an optional field the app left out; arrays keep their order).
         */
        internal fun sameOperations(sent: JsonArray, onChain: JsonArray): Boolean =
            sent.size == onChain.size && sent.indices.all { i ->
                val a = normalisedOperation(sent[i])
                a != null && a == normalisedOperation(onChain[i])
            }

        private fun normalisedOperation(op: kotlinx.serialization.json.JsonElement): JsonArray? {
            val pair = when (op) {
                is JsonArray -> op.takeIf { it.size == 2 }
                is kotlinx.serialization.json.JsonObject -> {
                    val type = (op["type"] as? JsonPrimitive)?.contentOrNull
                    val value = op["value"]
                    if (type != null && value != null) JsonArray(listOf(JsonPrimitive(type), value)) else null
                }
                else -> null
            } ?: return null
            val name = (pair[0] as? JsonPrimitive)?.takeIf { it.isString }?.content?.lowercase()?.removeSuffix("_operation") ?: return null
            val named = JsonArray(listOf(JsonPrimitive(name), pair[1]))
            return try {
                com.ecency.core.api.broadcast.OperationJson.encode(com.ecency.core.api.broadcast.OperationJson.decodeOwn(named))
            } catch (e: Exception) {
                // not reported: decode fallback for operations with null fields
                JsonArray(listOf(named[0], withoutNulls(named[1])))
            }
        }

        /** [value] with every null-valued object field dropped, at any depth; arrays keep their order. */
        private fun withoutNulls(value: kotlinx.serialization.json.JsonElement): kotlinx.serialization.json.JsonElement = when (value) {
            is kotlinx.serialization.json.JsonObject -> kotlinx.serialization.json.JsonObject(
                value.filterValues { it !is kotlinx.serialization.json.JsonNull }.mapValues { withoutNulls(it.value) },
            )
            is JsonArray -> JsonArray(value.map(::withoutNulls))
            else -> value
        }

        val HOT_PAGE_CLOSED: String get() = L.native.signing.hotPageClosed
        val HIVE_AUTH_CLOSED: String get() = L.native.signing.hiveAuthPromptClosed

        // RN en-US auth_upgrade.invalid_key, auth_upgrade.key_mismatch
        val INVALID_KEY: String get() = L.authUpgrade.invalidKey
        val KEY_MISMATCH: String get() = L.authUpgrade.keyMismatch

        /** A valid private key of [given]'s role pasted where [needed]'s is required. */
        fun wrongRole(given: KeyRole, needed: KeyRole): String =
            L.native.signing.wrongRole(given = CopyLists.role(given), needed = CopyLists.role(needed))

        /** The name of the first operation, for prompts. */
        fun operationName(ops: JsonArray): String =
            ((ops.firstOrNull() as? JsonArray)?.firstOrNull() as? JsonPrimitive)?.contentOrNull ?: "unknown"
    }
}

/** The retry key of one user action: account, action id and the operations (a retried action may not change them). */
internal fun actionKey(username: String, actionId: String, ops: JsonArray) = "act/$username/$actionId/$ops"

/** Raised for a value-moving broadcast without an action id ([SigningModel.broadcast] with `actionId`). */
val ACTION_ID_REQUIRED: String get() = L.native.signing.actionIdRequired

/** The user action a broadcast belongs to ([SigningModel.broadcast] with an action id). */
/** The [SigningModel] generation a broadcast started in (see [SigningModel.forgetAll]). */
internal class SigningGeneration(val value: Int, val username: String, val account: Int) : kotlin.coroutines.AbstractCoroutineContextElement(SigningGeneration) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<SigningGeneration>
}

internal class SigningAction(val id: String) : kotlin.coroutines.AbstractCoroutineContextElement(SigningAction) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<SigningAction>
}
