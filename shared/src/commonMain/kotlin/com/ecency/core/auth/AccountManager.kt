package com.ecency.core.auth

import com.ecency.core.hive.KeyRole
import com.ecency.core.hive.PrivateKey
import com.ecency.core.secure.AuthType
import com.ecency.core.secure.KeyVault
import com.ecency.core.secure.SecureStoreException
import com.ecency.core.secure.VaultAccount
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.update
import kotlin.coroutines.cancellation.CancellationException

/** How an account signs. */
enum class LoginMethod { KEY, HIVESIGNER, HIVEAUTH }

/** RN `mapAuthTypeToLoginType`: master/posting/active/memo/owner sign with keys. */
fun AuthType.loginMethod(): LoginMethod = when (this) {
    AuthType.HIVE_SIGNER -> LoginMethod.HIVESIGNER
    AuthType.HIVE_AUTH -> LoginMethod.HIVEAUTH
    else -> LoginMethod.KEY
}

/** What the UI shows for one account. No secrets. */
data class AccountSummary(
    val username: String,
    val authType: AuthType?,
    val method: LoginMethod?,
    /** Roles the app holds a private key for: posting, active, memo. Never owner. */
    val storedKeys: Set<KeyRole>,
    val hasAccessToken: Boolean,
    val isCurrent: Boolean,
) {
    companion object {
        fun of(a: VaultAccount, current: String?) = AccountSummary(
            username = a.username,
            authType = a.authType,
            method = a.authType?.loginMethod(),
            storedKeys = buildSet {
                if (!a.activeKey.isNullOrEmpty()) add(KeyRole.ACTIVE)
                if (!a.postingKey.isNullOrEmpty()) add(KeyRole.POSTING)
                if (!a.memoKey.isNullOrEmpty()) add(KeyRole.MEMO)
            },
            hasAccessToken = !a.accessToken.isNullOrEmpty(),
            isCurrent = a.username == current,
        )
    }
}

/** A finished HiveAuth login (see [HiveAuthClient.authenticate]) to store. */
class HiveAuthLogin(
    val username: String,
    /** The code built from the signed challenge ([HiveSignerMessages.hiveAuthCode]). */
    val code: String,
    val authKey: String,
    val token: String?,
    /** Epoch milliseconds the HiveAuth session expires. */
    val expiresAtMillis: Long,
) {
    override fun toString(): String = "HiveAuthLogin(username=$username, secrets=<redacted>)"
}

/** A key sign-in that went through, and what its secret did not give or should not be. No secrets. */
class KeyLoginOutcome(
    val summary: AccountSummary,
    /** Of posting and active: the roles a master password no longer matches on chain (nothing is stored for them). */
    val missingSigningRoles: Set<KeyRole>,
)

/**
 * Multi-account sign-in, switching and sign-out over an [AccountStore], ported from RN
 * `providers/hive/auth.ts` (login, loginWithSC2, loginWithAuthTransfer, loginWithHiveAuth, refreshSCToken,
 * switchAccount) and the account reducer.
 *
 * Every login fetches the account on chain, obtains an Ecency session (key logins sign a HiveSigner code
 * locally, HiveSigner and HiveAuth logins exchange the code they received), stores the account and makes it
 * current. The app lock must stay on while [hasAnyAccount] is true, not only while one is current.
 */
@OptIn(ExperimentalAtomicApi::class)
class AccountManager(
    private val store: AccountStore,
    private val chain: ChainAccounts,
    private val tokens: EcencyTokenApi,
    private val nowMillis: () -> Long,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /** Runs (blocking, on [io]) before accounts are removed; when it throws nothing is removed. The app forgets their RN entries here. */
    private val beforeRemove: (List<String>) -> Unit = {},
    /**
     * Runs (blocking, on [io]) once an account no longer holds the owner keys its user saved ([VaultAccount.savedOwnerKeys]);
     * when it throws they are put back. The app takes them out of the RN app's storage here.
     */
    private val forgetOwnerKeys: (VaultAccount) -> Unit = {},
    /**
     * Runs (blocking, on [io]) once an account was signed in to and stored; it must not throw. The app brings along the
     * owner key that the RN app's storage still holds for it here.
     */
    private val bringOwnerKey: (String) -> Unit = {},
) : EcencyCodeProvider {
    private val mutex = Mutex()

    /**
     * Removal marks (RN `storage/authWriteGuard`): how many removals of all accounts, and of each account,
     * have finished. A session renewal takes its mark before its first suspension and writes only when the
     * mark has not moved, under [mutex], so a renewal that began before or during a logout, a logout-all or
     * a wipe never writes afterwards: not even over the session of the same account signed in again in the
     * meantime. A removal runs entirely under [mutex], so no write can land in the middle of one.
     */
    private val removals = AtomicReference(RemovalMarks(0, emptyMap()))

    private data class RemovalMarks(val all: Long, val byAccount: Map<String, Long>)

    internal data class RemovalMark(val all: Long, val account: Long)

    internal fun removalMark(username: String): RemovalMark = removals.load().let { RemovalMark(it.all, it.byAccount[username] ?: 0) }

    /** Called after the removal is done (inside [mutex]), so a renewal that read the store during it is stale too. */
    private fun markRemoved(username: String?) {
        removals.update { m ->
            if (username == null) m.copy(all = m.all + 1) else m.copy(byAccount = m.byAccount + (username to (m.byAccount[username] ?: 0) + 1))
        }
        // a session signed in again starts unrefused
        refused.update { r -> if (username == null) emptyMap() else r - username }
        unconfirmed.update { r -> if (username == null) emptyMap() else r - username }
    }

    /**
     * Every account left the device by a route outside this class (the PIN wipe, [com.ecency.core.secure.PinLock.wipeAll]):
     * renewals still in flight must not write. Call it right after such a wipe.
     */
    fun accountsWiped() = markRemoved(null)

    private suspend fun <T> db(block: AccountStore.() -> T): T = withContext(io) { store.block() }

    // ---- reading ----

    @Throws(Exception::class)
    suspend fun accounts(): List<AccountSummary> = db {
        val current = currentUsername()
        accounts().map { AccountSummary.of(it, current) }
    }

    /** True while any account entry is stored, readable or not: the app lock must apply. */
    @Throws(Exception::class)
    suspend fun hasAnyAccount(): Boolean = db { usernames().isNotEmpty() }

    /**
     * The stored account [username], if any. The UI asks for explicit confirmation before a link
     * (auth-transfer, web code) signs in an account that is already stored.
     */
    @Throws(Exception::class)
    suspend fun storedAccount(username: String): AccountSummary? = db {
        account(username)?.let { AccountSummary.of(it, currentUsername()) }
    }

    @Throws(Exception::class)
    suspend fun current(): AccountSummary? = db {
        val name = currentUsername() ?: return@db null
        account(name)?.let { AccountSummary.of(it, name) }
    }

    /** When [username]'s Ecency session expires (epoch ms); null without a session, 0 when unknown. */
    @Throws(Exception::class)
    suspend fun sessionExpiry(username: String): Long? = db { session(username)?.expiresAtMillis }

    /** The stored account (with its secrets), for signing. */
    @Throws(Exception::class)
    suspend fun vaultAccount(username: String): VaultAccount? = db { account(username) }

    // ---- logins ----

    /**
     * Username plus master password or WIF key. Fetches the account, classifies the secret
     * ([KeyLogin.classify]), exchanges a locally signed code for the Ecency session, then stores and
     * selects the account.
     */
    @Throws(Exception::class)
    suspend fun loginWithKey(usernameInput: String, secret: String): AccountSummary = loginWithKeyOutcome(usernameInput, secret).summary

    /** [loginWithKey], with what the UI should tell the user about the secret afterwards. */
    @Throws(Exception::class)
    suspend fun loginWithKeyOutcome(usernameInput: String, secret: String): KeyLoginOutcome {
        val username = KeyLogin.normalizeUsername(usernameInput)
        // the input's shape goes with a refusal of what was entered (the report says why, never what)
        fun refused(e: AuthException) = e.also { it.input = LoginInputShape.of(usernameInput, secret) }
        if (!KeyVault.isValidUsername(username)) throw refused(AuthException.InvalidUsername())
        val authorities = chain.authorities(username) ?: throw refused(AuthException.UnknownAccount(username))
        val result = try {
            KeyLogin.classify(username, secret, authorities)
        } catch (e: AuthException) {
            throw refused(e)
        }
        val now = nowMillis()
        val session = tokens.exchange(HiveSignerMessages.code(username, result.signingKey(), now), now)
        val summary = store(session.copy(username = username)) {
            VaultAccount(
                username = username,
                authType = result.authType,
                // posting, active and memo only: the result holds no owner key and no password
                postingKey = result.keys[KeyRole.POSTING],
                activeKey = result.keys[KeyRole.ACTIVE],
                memoKey = result.keys[KeyRole.MEMO],
            )
        }
        return KeyLoginOutcome(summary, result.missingSigningRoles)
    }

    /**
     * RN loginWithSC2: a HiveSigner OAuth `code`. With [expectedUsername] (the account e-mail's link), the code must
     * belong to that account. The keys stored for the account stay ([storeHiveSigner]).
     */
    @Throws(Exception::class)
    suspend fun loginWithHiveSignerCode(code: String, expectedUsername: String? = null): AccountSummary {
        val session = tokens.exchange(code, nowMillis())
        val username = session.username
        if (expectedUsername != null && username != expectedUsername) throw AuthException.AccountMismatch(expectedUsername, username)
        if (!KeyVault.isValidUsername(username) || chain.authorities(username) == null) {
            throw AuthException.UnknownAccount(username)
        }
        return storeHiveSigner(session)
    }

    /**
     * The ecency.com `/auth/app?username&code` link of the account e-mail (RN login screen `_confirmCodeLogin` then
     * loginWithSC2): the code must be readable, at most 7 days old, not from the future, signed for the link's
     * account, and exchange to that account.
     */
    @Throws(Exception::class)
    suspend fun loginWithWebCode(link: AuthLink.CodeLogin): AccountSummary {
        val username = link.username?.let(KeyLogin::normalizeUsername)?.takeIf(KeyVault::isValidUsername)
            ?: throw AuthException.InvalidUsername()
        val code = link.code?.takeIf { it.isNotEmpty() } ?: throw AuthException.InvalidLink("missing code")
        AuthLinks.checkLoginCode(code, username, nowMillis())?.let { throw AuthException.InvalidLink("login code ${it.name.lowercase()}") }
        return loginWithHiveSignerCode(code, username)
    }

    /**
     * RN loginWithAuthTransfer (`ecency://auth-transfer`): tokens handed over from the web app. RN stores
     * them as given; the port first redeems the refresh token at Ecency's token endpoint, which proves the
     * tokens are real and whose account they are, and stores the fresh session only when that account is
     * the one the link names. The keys stored for the account stay ([storeHiveSigner]); use [storedAccount]
     * to ask the user before replacing its session.
     */
    @Throws(Exception::class)
    suspend fun loginWithAuthTransfer(link: AuthLink.AuthTransfer): AccountSummary {
        val session = tokens.exchange(link.refreshToken, nowMillis())
        if (session.username != link.username) throw AuthException.AccountMismatch(link.username, session.username)
        if (chain.authorities(link.username) == null) throw AuthException.UnknownAccount(link.username)
        return storeHiveSigner(session)
    }

    /**
     * A HiveSigner session. A stored key account goes on signing with its keys and only takes the new token. One that holds
     * neither a posting nor an active key has nothing to go on signing with: like every other account it becomes (or stays)
     * a HiveSigner account.
     */
    private suspend fun storeHiveSigner(session: TokenSession): AccountSummary = store(session) { existing ->
        if (existing?.authType?.loginMethod() == LoginMethod.KEY && !existing.isKeyAccountWithoutSigningKey) existing
        else signedInWithoutKey(session.username, AuthType.HIVE_SIGNER, existing)
    }

    /**
     * [username] signed in to with HiveSigner or HiveAuth. The posting, active and memo keys of the entry that is there stay
     * where they are: the sign-in brings none that could take their place. The account does not sign with them
     * ([SigningRouter.loginType]). Beyond RN.
     */
    private fun signedInWithoutKey(username: String, authType: AuthType, existing: VaultAccount?) =
        VaultAccount(username, authType, postingKey = existing?.postingKey, activeKey = existing?.activeKey, memoKey = existing?.memoKey)

    /** RN loginWithHiveAuth: exchanges the signed challenge, stores the HiveAuth key, token and expiry. */
    @Throws(Exception::class)
    suspend fun loginWithHiveAuth(login: HiveAuthLogin): AccountSummary {
        val session = tokens.exchange(login.code, nowMillis())
        if (session.username != login.username) throw AuthException.UnknownAccount(session.username)
        if (chain.authorities(login.username) == null) throw AuthException.UnknownAccount(login.username)
        return store(session) { existing ->
            signedInWithoutKey(login.username, AuthType.HIVE_AUTH, existing)
                .copy(hiveAuthKey = login.authKey, hiveAuthToken = login.token, hiveAuthExpiry = login.expiresAtMillis)
        }
    }

    /**
     * Stores the account [session] signs in as [signedIn] makes it of the entry that is there (null: none, or one that
     * cannot be read), and selects it. Private keys of that entry it no longer uses stay in [VaultAccount.keysToCheck], in
     * the same write, until they were checked.
     */
    private suspend fun store(session: TokenSession, signedIn: (VaultAccount?) -> VaultAccount): AccountSummary {
        val username = session.username
        val (before, stored) = mutex.withLock {
            db {
                val existing = try {
                    account(username)
                } catch (_: SecureStoreException.Corrupted) {
                    null
                }
                save(
                    signedIn(existing).copy(accessToken = session.accessToken, savedOwnerKeys = existing?.savedOwnerKeys.orEmpty())
                        .keeping(existing?.privateKeys.orEmpty(), existing?.keptByRn == true),
                )
                saveSession(session)
                setCurrentUsername(username)
                bringOwnerKey(username)
                existing to account(username)!!
            }
        }
        val signsInAnotherWay = before != null && before.keysInUse.isNotEmpty() && before.authType?.loginMethod() != stored.authType?.loginMethod()
        if (signsInAnotherWay || !before?.keysToCheck.isNullOrEmpty() || stored.keysToCheck.isNotEmpty()) onKeysToCheck(username)
        return AccountSummary.of(stored, username)
    }

    /**
     * Called with an account that was just stored, when it has or had [VaultAccount.keysToCheck], or when a sign-in changed
     * whether it signs with its keys. Set by the app ([com.ecency.core.app.OwnerKeysModel]).
     */
    var onKeysToCheck: (String) -> Unit = {}

    /** Persists a refreshed HiveAuth session (RN updateHiveAuthSession). */
    @Throws(Exception::class)
    suspend fun updateHiveAuthSession(username: String, token: String?, expiresAtMillis: Long?) = mutex.withLock {
        db {
            val a = account(username) ?: throw AuthException.UnknownStoredAccount(username)
            save(a.copy(hiveAuthToken = token ?: a.hiveAuthToken, hiveAuthExpiry = expiresAtMillis ?: a.hiveAuthExpiry))
        }
    }

    // ---- key import (RN importPrivateKeyModal, getUpdatedUserKeys) ----

    /**
     * Adds private keys to the stored account [username] from a master password or one private key, checked
     * against the account's authorities on chain. A master password adds the posting, active and memo keys it
     * derives and that passed the check; the password itself and the owner key are never stored. A private key
     * is stored for every one of those three roles it matches; an owner key is refused. Keys already stored
     * for other roles stay, and one that is replaced stays out of use until it was checked ([VaultAccount.keysToCheck]).
     * The account's auth type says how it signed in and does not change with an imported key: a posting-key
     * account that adds its active key is still a posting-key account that now also holds an active key (RN
     * switches the type to the imported key's, which changes what the account may do elsewhere). Only a master
     * password that gave both the posting and the active key makes a key account a master-password account,
     * since it then holds everything that sign-in holds. A HiveSigner or HiveAuth account keeps its sign-in method and its tokens. What the account can do
     * is read from the keys it holds ([VaultAccount.signsWithPostingKey]).
     * Nothing changes unless [username] is still the current account when the write happens.
     * @throws AuthException WrongPassword, KeyNotOnAccount or InvalidKey when no role matches (RN
     *   `auth.invalid_credentials`), KeyBelowThreshold for a key that cannot sign alone, UnknownAccount,
     *   NotSignedIn or AccountMismatch.
     */
    @Throws(Exception::class)
    suspend fun importKeys(username: String, secret: String): VaultAccount {
        val authorities = chain.authorities(username) ?: throw AuthException.UnknownAccount(username)
        val imported = KeyLogin.matchForImport(username, secret, authorities)
        var waited = false
        val updated = mutex.withLock {
            db {
                val current = currentUsername() ?: throw AuthException.NotSignedIn()
                if (current != username) throw AuthException.AccountMismatch(username, current)
                val stored = account(username) ?: throw AuthException.UnknownStoredAccount(username)
                waited = stored.keysToCheck.isNotEmpty()
                val keepsMethod = stored.authType == AuthType.HIVE_SIGNER || stored.authType == AuthType.HIVE_AUTH
                // a master password that gave both signing keys: the account now holds what a master sign-in holds
                val bringsFullSignIn = imported.isMasterPassword && KeyRole.POSTING in imported.keys && KeyRole.ACTIVE in imported.keys
                val next = stored.copy(
                    authType = if (keepsMethod || !bringsFullSignIn) stored.authType else AuthType.MASTER_PASSWORD,
                    postingKey = imported.keys[KeyRole.POSTING] ?: stored.postingKey,
                    activeKey = imported.keys[KeyRole.ACTIVE] ?: stored.activeKey,
                    memoKey = imported.keys[KeyRole.MEMO] ?: stored.memoKey,
                ).keeping(stored.privateKeys)
                save(next)
                next
            }
        }
        if (waited || updated.keysToCheck.isNotEmpty()) onKeysToCheck(username)
        return updated
    }

    /**
     * What two nodes agree on about the private keys of [username] that waited to be checked ([VaultAccount.keysToCheck]): the
     * [useless] go, and one that [signs] for a role that has no key here takes that place. The others stay as they are.
     * Returns the account as it is stored then, null when it is not.
     */
    @Throws(Exception::class)
    internal suspend fun settleChecked(username: String, useless: List<String>, signs: (KeyRole, String) -> Boolean): VaultAccount? = mutex.withLock {
        db {
            val stored = account(username) ?: return@db null
            fun key(role: KeyRole, here: String?) = if (here.isNullOrEmpty()) stored.keysToCheck.firstOrNull { signs(role, it) } else here
            val next = stored.copy(
                postingKey = key(KeyRole.POSTING, stored.postingKey), activeKey = key(KeyRole.ACTIVE, stored.activeKey), memoKey = key(KeyRole.MEMO, stored.memoKey),
                keysToCheck = stored.keysToCheck - useless.toSet(),
            ).keeping(emptyList())
            if (next != stored) save(next)
            next
        }
    }

    /**
     * [username]'s user saved the private key of the owner key [publicKey]: it goes from wherever it is stored now, in one
     * write, which also says so for what [forgetOwnerKeys] has to do: the next start finishes that when the app ends here.
     * Returns the roles that lost it, empty when it was in no use, or not there. Throws when it was not removed.
     */
    @Throws(Exception::class)
    internal suspend fun removeKey(username: String, publicKey: String): Set<KeyRole> {
        var brought = false
        val roles = mutex.withLock {
            db {
                val stored = account(username) ?: return@db emptySet()
                val keys = stored.privateKeys.filter { PrivateKey.publicKeyOf(it) == publicKey }.ifEmpty { return@db emptySet() }
                val next = keys.fold(stored, VaultAccount::without).copy(savedOwnerKeys = (stored.savedOwnerKeys + publicKey).distinct())
                save(next)
                try {
                    forgetOwnerKeys(next)
                } catch (e: Exception) {
                    // refused as well, the next start goes on with the removal: its user has the key and said yes
                    runCatching { save(stored) }
                    throw e
                }
                brought = account(username)?.keysToCheck.orEmpty().size > next.keysToCheck.size
                AccountSummary.of(stored, null).storedKeys - AccountSummary.of(next, null).storedKeys
            }
        }
        // the other keys of a password that went with it
        if (brought) onKeysToCheck(username)
        return roles
    }

    // ---- switching and sign-out ----

    @Throws(Exception::class)
    suspend fun switchTo(username: String): AccountSummary = mutex.withLock {
        db {
            val a = account(username) ?: throw AuthException.UnknownStoredAccount(username)
            setCurrentUsername(username)
            AccountSummary.of(a, username)
        }
    }

    /**
     * Removes [username] and its keys and session. When it was current, the next remaining account (by
     * name) becomes current, as the RN app moves to another signed-in account. Returns the current account.
     */
    @Throws(Exception::class)
    suspend fun remove(username: String): AccountSummary? = mutex.withLock {
        db { beforeRemove(listOf(username)) }
        try {
            db {
                val wasCurrent = currentUsername() == username
                remove(username)
                if (wasCurrent) setCurrentUsername(accounts().firstOrNull()?.username)
                val current = currentUsername()
                current?.let { account(it) }?.let { AccountSummary.of(it, current) }
            }
        } finally {
            // also after a failure part way: the account may already be gone
            markRemoved(username)
        }
    }

    /** Signs out of the current account; see [remove]. */
    @Throws(Exception::class)
    suspend fun logout(): AccountSummary? {
        val name = db { currentUsername() } ?: return null
        return remove(name)
    }

    /** Removes every account entry (unreadable ones too) and its session. */
    @Throws(Exception::class)
    suspend fun logoutAll() = mutex.withLock {
        db { beforeRemove(usernames()) }
        try {
            db {
                usernames().forEach { remove(it) }
                setCurrentUsername(null)
            }
        } finally {
            markRemoved(null)
        }
    }

    // ---- Ecency session ----

    /** The account's Ecency `code` (access token) as stored, or null. */
    @Throws(Exception::class)
    override suspend fun code(username: String): String? = db { account(username)?.accessToken?.takeIf { it.isNotEmpty() } }

    /**
     * One session renewal at a time, whoever asks: the start's [refreshSession] (through SessionRenewals) and a
     * refused call's [renewAfterRejection] never spend the same refresh token twice. Taken before [mutex], never inside it.
     */
    private val renewal = Mutex()

    /**
     * A private call was refused (401) with [rejected] (#3611). When the stored token is no longer [rejected]
     * (another call renewed it meanwhile) that one is returned. Otherwise the session is renewed whatever its stored
     * expiry says: the refresh token is exchanged, and a key account whose refresh token is refused too (or that has
     * none) signs a fresh code. Null when nothing worked or the account was removed meanwhile; the stored session
     * is then left as it was, and the call's 401 goes back to its caller.
     */
    override fun sessionMark(username: String): Any? = removalMark(username)

    /** [renewAfterRejection] for a call whose session is taken to be the current one (tests and callers without a mark). */
    @Throws(Exception::class)
    suspend fun renewAfterRejection(username: String, rejected: String): String? = renewAfterRejection(username, rejected, removalMark(username))

    @Throws(Exception::class)
    override suspend fun renewAfterRejection(username: String, rejected: String, mark: Any?): String? {
        // the mark the call was sent under ([sessionMark]); without one, the session as it is now
        val sent = mark as? RemovalMark ?: removalMark(username)
        return renewal.withLock { renewRejected(username, rejected, sent) }
    }

    private suspend fun renewRejected(username: String, rejected: String, mark: RemovalMark): String? {
        // signed out meanwhile (and maybe in again): the refused call belongs to the session that left, so it is not
        // sent again with whatever session is there now
        if (removalMark(username) != mark) return null
        val current = code(username) ?: return null
        // renewed meanwhile (another refused call, or the start's renewal): that token, with no second exchange
        if (current != rejected) return if (removalMark(username) == mark) current else null
        // this token was already given up as refused: the user was asked to sign in again, nothing is spent again
        if (refused.load()[username] == current) return null
        // refused a moment ago while the account's own key still held: the API's check is failing, the call's 401 goes
        // back as it is and the same token is tried again once the API answers
        unconfirmed.load()[username]?.takeIf { (token, at) -> token == current && nowMillis() - at < UNCONFIRMED_HOLD_MILLIS }?.let {
            throw SessionRenewalUnavailable("refusal not confirmed, held")
        }
        val existing = db { session(username) } ?: return null
        val refresh = existing.refreshToken?.takeIf { it.isNotEmpty() }
        var why = if (refresh == null) "no refresh token" else ""
        // a path that could not be tried to the end (no answer, a server error, a 429): the session is not known to be refused
        var unsettled = false
        val exchanged = refresh?.let {
            try {
                tokens.exchange(it, nowMillis()).also { s -> if (s.username != username) why = "refresh exchange answered another account" }
                    .takeIf { s -> s.username == username }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                com.ecency.core.app.ErrorReports.quiet(e, "auth.refreshToken")
                why = "refresh exchange " + failure(e)
                if (!isRefusal(e)) unsettled = true
                null
            }
        }
        if (exchanged != null) {
            val stored = mutex.withLock {
                removalMark(username) == mark && db { (account(username) != null).also { if (it) saveSession(exchanged.copy(username = username)) } }
            }
            return if (stored) exchanged.accessToken else null
        }
        val method = db { account(username) }?.authType?.loginMethod()
        val signed = if (method != LoginMethod.KEY) {
            why += "; not a key account"
            null
        } else {
            try {
                signKeySession(username, mark).also { if (it == null) why += "; no usable signing key" }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                com.ecency.core.app.ErrorReports.quiet(e, "auth.keySession")
                why += "; key session " + failure(e)
                if (!isRefusal(e)) unsettled = true
                null
            }
        }
        // signed out while it ran: nothing to tell
        if (signed == null && removalMark(username) == mark) {
            com.ecency.core.app.ErrorReports.quiet(SessionRenewalFailed(why), "auth.renewToken")
            // not known to be refused: no prompt and nothing recorded, the next refused call renews again
            if (unsettled) throw SessionRenewalUnavailable(why)
        }
        return signed
    }

    /**
     * The exchange answered and refused (a 4xx other than 429, or another account's session): trying again will not
     * help. No answer, a redirect, a server error, a 429 or any other failure may pass on a later call.
     */
    private fun isRefusal(e: Exception): Boolean =
        e is AuthException.AccountMismatch || (e is AuthException.TokenExchangeFailed && e.status in 400..499 && e.status != 429)

    /** How an exchange failed, for [SessionRenewalFailed]: a status or a type name, never a message or a token. */
    private fun failure(e: Exception): String = when {
        e is AuthException.TokenExchangeFailed && e.status == 0 -> "got no answer"
        e is AuthException.TokenExchangeFailed -> "answered HTTP ${e.status}"
        e is AuthException.AccountMismatch -> "answered another account"
        else -> "failed (${e::class.simpleName})"
    }

    /**
     * The token each account's session was given up with ([sessionRefused]): while it is still the stored one, a
     * refused call neither renews again nor asks again. A new sign-in or a renewal stores another token.
     */
    private val refused = AtomicReference<Map<String, String>>(emptyMap())

    /**
     * Called with the account's name, once per refused session, when a private call was refused and renewing did not
     * help (see [sessionRefused]). Set by the app ([com.ecency.core.app.SessionModel] asks to sign in again).
     */
    var onSessionRefused: (String) -> Unit = {}

    @Throws(Exception::class)
    override suspend fun sessionRefused(username: String, rejected: String, mark: Any?): Boolean {
        // the session the call went out with left meanwhile (signed out, maybe in again): nothing to ask
        if ((mark as? RemovalMark ?: return false) != removalMark(username)) return false
        // signed in again (or renewed) since the token was refused: the stored session is another one
        val stored = try {
            mutex.withLock { code(username) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // the stored session could not be read: taken to be the refused one, the prompt is still asked once
            com.ecency.core.app.ErrorReports.quiet(e, "auth.sessionRefused")
            rejected
        }
        if (stored != rejected) return false
        while (true) {
            val before = refused.load()
            if (before[username] == rejected) return true
            if (refused.compareAndSet(before, before + (username to rejected))) break
        }
        onSessionRefused(username)
        return true
    }

    override suspend fun refusalUnconfirmed(username: String, rejected: String): Boolean {
        val a = db { account(username) } ?: return false
        if (a.authType?.loginMethod() != LoginMethod.KEY) return false
        val posting = a.postingKey?.let(PrivateKey::publicKeyOf) ?: return false
        val holds = try {
            chain.authorities(username)?.canSignAlone(com.ecency.core.hive.KeyRole.POSTING, posting) == true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // the keys could not be read either: as the private API's own read, nothing says the session is refused
            com.ecency.core.app.ErrorReports.quiet(e, "auth.refusalCheck")
            true
        }
        // remembered for a while: further refused calls with this token neither renew nor resend ([renewRejected])
        if (holds) unconfirmed.update { it + (username to (rejected to nowMillis())) }
        return holds
    }

    /** Tokens whose refusal [refusalUnconfirmed] did not confirm, per account, with when: not renewed again for [UNCONFIRMED_HOLD_MILLIS]. */
    private val unconfirmed = AtomicReference<Map<String, Pair<String, Long>>>(emptyMap())

    /** The account's stored refresh token, or null (the chat bootstrap sends it, as RN does). */
    @Throws(Exception::class)
    suspend fun refreshToken(username: String): String? = db { session(username)?.refreshToken?.takeIf { it.isNotEmpty() } }

    /**
     * RN refreshSCToken, run at app start for the current account: the refresh token is exchanged and the new
     * session stored. A key account whose token expired signs a fresh code instead when it has no refresh token
     * (RN data without `sc_accounts`, which the import marks expired) or the refresh failed; otherwise the stored
     * token is kept (RN never re-signs). When renewal fails, the old token is kept while it has not expired, and
     * also after it expired when the failure was no answer, a server error or a 429 (not RN: the next refused call
     * renews); only a refusal throws [AuthException.SessionExpired] (RN then offers to sign out). Null, with nothing stored, when
     * the account was removed while the renewal ran (signed out, or signed out and in again): see [removals].
     */
    @Throws(Exception::class)
    suspend fun refreshSession(username: String): String? {
        // before the first suspension: a removal that starts at any point after this voids the write below
        val mark = removalMark(username)
        // one renewal at a time with a refused call's ([renewal]): the refresh token is read after the other one stored its own
        return renewal.withLock { refreshLocked(username, mark) }
    }

    private suspend fun refreshLocked(username: String, mark: RemovalMark): String? {
        val existing = db { session(username) } ?: return null
        val refresh = existing.refreshToken ?: return if (!existing.isExpired(nowMillis())) existing.accessToken else try {
            signKeySession(username, mark) ?: if (removalMark(username) != mark) null else existing.accessToken
        } catch (e: CancellationException) {
            throw e
        } catch (e: AuthException) {
            if (e !is AuthException.TokenExchangeFailed && e !is AuthException.AccountMismatch) throw e
            if (removalMark(username) != mark) null else existing.accessToken
        }
        val now = nowMillis()
        val renewed = try {
            tokens.exchange(refresh, now).also {
                if (it.username != username) throw AuthException.AccountMismatch(username, it.username)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: AuthException) {
            if (e !is AuthException.TokenExchangeFailed && e !is AuthException.AccountMismatch) throw e
            // signed out meanwhile: no "session expired" for an account that is gone
            if (removalMark(username) != mark) return null
            if (!existing.isExpired(now)) return existing.accessToken
            // expired: a key account can still sign itself a new session
            var signFailure: Exception? = null
            val signed = try {
                signKeySession(username, mark)
            } catch (c: CancellationException) {
                throw c
            } catch (f: Exception) {
                com.ecency.core.app.ErrorReports.quiet(f, "auth.keySession")
                signFailure = f
                null
            }
            if (removalMark(username) != mark) return null
            if (signed != null) return signed
            // no answer, a server error or a 429 (here or for the fresh signing): not known to be refused, so no
            // "session expired"; the old token stays and the next refused call renews (as [renewRejected] does)
            if (!isRefusal(e) || (signFailure != null && !isRefusal(signFailure))) {
                com.ecency.core.app.ErrorReports.quiet(SessionRenewalFailed("start refresh " + failure(e)), "auth.renewToken")
                return existing.accessToken.ifEmpty { null }
            }
            throw AuthException.SessionExpired(e)
        }
        val stored = mutex.withLock {
            removalMark(username) == mark && db { (account(username) != null).also { if (it) saveSession(renewed.copy(username = username)) } }
        }
        // signed out (or out and in again) meanwhile: this token was never stored and is not handed out
        return if (stored) renewed.accessToken else null
    }

    /**
     * RN migrateToMasterKeyWithAccessToken: a key account without an access token (older RN data) signs a
     * code with the least powerful stored key that works (posting, else active; never memo, unlike RN; no owner key is stored) and stores the
     * session. No-op for other accounts and for accounts with no usable key.
     */
    @Throws(Exception::class)
    suspend fun ensureKeySession(username: String): String? {
        val mark = removalMark(username)
        val a = db { account(username) } ?: throw AuthException.UnknownStoredAccount(username)
        a.accessToken?.takeIf { it.isNotEmpty() }?.let { return it }
        return signKeySession(username, mark)
    }

    /**
     * A new session from a code signed with the account's posting key, else its active key; null when it is not a key
     * account, holds neither key, or was removed meanwhile ([mark]). Throws what the exchange throws.
     */
    private suspend fun signKeySession(username: String, mark: RemovalMark): String? {
        val a = db { account(username) } ?: return null
        if (a.authType?.loginMethod() != LoginMethod.KEY) return null
        val key = listOf(a.postingKey, a.activeKey)
            .firstNotNullOfOrNull { wif -> wif?.let { runCatching { com.ecency.core.hive.PrivateKey.fromWif(it) }.getOrNull() } }
            ?: return null
        val now = nowMillis()
        val session = tokens.exchange(HiveSignerMessages.code(username, key, now), now)
        if (session.username != username) throw AuthException.AccountMismatch(username, session.username)
        val stored = mutex.withLock {
            removalMark(username) == mark && db { (account(username) != null).also { if (it) saveSession(session.copy(username = username)) } }
        }
        return if (stored) session.accessToken else null
    }

}
/** How long a token whose refusal was not confirmed ([AccountManager.refusalUnconfirmed]) is not renewed again. */
internal const val UNCONFIRMED_HOLD_MILLIS = 10 * 60_000L
