package com.ecency.core.legacy

import com.ecency.core.auth.LoginMethod
import com.ecency.core.auth.VaultAccountStore
import com.ecency.core.auth.loginMethod
import com.ecency.core.hive.KeyRole
import com.ecency.core.hive.PrivateKey
import com.ecency.core.secure.AuthType
import com.ecency.core.secure.KeyVault
import com.ecency.core.secure.PinLock
import com.ecency.core.secure.SecureStoreException
import com.ecency.core.secure.VaultAccount
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

/** What one migration run did. Lists usernames only, never secrets. */
data class LegacyMigrationReport(
    /** Brought over: written to the vault by this run, or by an earlier one that was cut off before the import was done. */
    val imported: List<String>,
    /** In the vault before, with other keys or with more: those win, and only a key it lacked comes from the RN entry. */
    val kept: List<String>,
    /** No usable credential survived (or invalid username): the user must sign in again. */
    val skipped: List<String>,
    /** Per account, RN fields that held data but could not be decrypted or validated. */
    val unreadable: Map<String, List<String>>,
    /** True when a previous run had finished: this one only settled RN entries that were held back ([imported], [kept]). */
    val alreadyDone: Boolean,
    /** True when this run deleted RN secrets ([LegacyCleanup]); false when there were none or it must retry. */
    val rnSecretsRemoved: Boolean = false,
    /**
     * True when the RN app had its PIN lock on but its PIN could not be recovered (or was not 4 digits): the
     * lock is left off rather than locking the user out. The app should suggest setting a PIN again.
     */
    val pinLockDropped: Boolean = false,
)

/**
 * Moves the accounts recovered by [LegacyImporter] into a [KeyVault], once.
 *
 * Idempotent: accounts are keyed by username, an account already in the vault is never overwritten, every
 * migrated account is read back before the vault's "legacy imported" mark is written, and the mark is the
 * last vault write: a run interrupted half way completes on the next launch, a finished run is never
 * repeated (accounts removed later are not resurrected). Only after the mark are the RN secrets deleted
 * ([LegacyCleanup]); if that fails it is retried on the next run. Secrets the vault did not take stay in the RN
 * storage ([isHeldBack]), and so does all of it while it cannot be read.
 */
object LegacyMigration {

    /**
     * Reads the RN app's storage, migrates it, then deletes the RN secrets. Call it off the main thread.
     * Only provably absent RN storage counts as done without importing.
     * @throws LegacyImportError.PinUnavailable when PIN_KEY does not match this data,
     *   [LegacyImportError.StorageUnreadable] when RN storage cannot be read now, [LegacyImportError.Malformed]
     *   or [LegacyImportError.NotVerified]: nothing is marked done or deleted, a later run can retry.
     */
    @Throws(LegacyImportError::class, SecureStoreException::class)
    fun run(vault: KeyVault, storage: LegacyStorage, pinKey: String, defaultPin: String?): LegacyMigrationReport =
        run(vault, storage, pinKey, defaultPin, PinLock.DEFAULT_ITERATIONS)

    /**
     * As [run], with the PIN hash cost (tests use a low one). [beforeMark] gets the first import's report right before the
     * import counts as done: a run that was cut off is repeated and reports again, one that is done never does. So what has
     * to come of the report, also when the app ends there, is written down in it.
     */
    @Throws(LegacyImportError::class, SecureStoreException::class)
    fun run(
        vault: KeyVault, storage: LegacyStorage, pinKey: String, defaultPin: String?, pinIterations: Int,
        beforeMark: (LegacyMigrationReport) -> Unit = {},
    ): LegacyMigrationReport {
        if (vault.cleaningDue()) return done().copy(rnSecretsRemoved = cleanAfterWipe(vault, storage))
        val report: LegacyMigrationReport
        // accounts whose RN secrets must stay
        val keep: Set<String>
        // accounts the user removed in this app (forget): never imported again
        val removed = removedNames(vault)
        val legacy: LegacyImport?
        val firstRun = !vault.legacyImported()
        if (!firstRun) {
            // without both lists a kept or removed entry cannot be told from the rest: import and delete nothing
            val keptBefore = names(vault, KEPT)
            if (keptBefore == null || removed == null) return done()
            legacy = try {
                // the first run settled every account of RN's list: a copy left there counts only when it was kept
                LegacyImporter.import(storage::read, pinKey, defaultPin, fromList = keptBefore)
            } catch (_: LegacyImportError.NothingToImport) {
                null
            } catch (_: LegacyImportError) {
                return done() // cannot tell what the vault lacks: delete nothing
            }
            if (legacy == null) {
                report = done()
                keep = emptySet()
            } else {
                // entries kept by an earlier run that read now go into the vault before their RN copy may go;
                // other RN accounts were settled before (or came after the import: README "Rollback")
                val settled = settle(legacy, vault, only = keptBefore, removed)
                report = done(settled.imported, settled.kept)
                keep = settled.keep
            }
        } else {
            // unknown removals could bring a removed account back: retry on the next launch
            if (removed == null) throw LegacyImportError.StorageUnreadable()
            legacy = try {
                LegacyImporter.import(storage::read, pinKey, defaultPin)
            } catch (_: LegacyImportError.NothingToImport) {
                null
            }
            if (legacy == null) {
                report = LegacyMigrationReport(emptyList(), emptyList(), emptyList(), emptyMap(), alreadyDone = false)
                keep = emptySet()
            } else {
                report = importAccounts(legacy, vault, pinIterations, removed)
                keep = settle(legacy, vault, only = null, removed).keep
            }
        }
        legacy?.let { finishForgetting(it, vault, storage, pinKey, defaultPin) }
        // the next run must know which entries are kept, or it could not tell them from accounts removed since;
        // the first run writes it before the mark, so a run killed in between repeats the import instead of guessing
        if (!recordKept(vault, keep)) return report
        if (firstRun) {
            beforeMark(report)
            try {
                vault.markLegacyImported()
            } catch (e: SecureStoreException.Unavailable) {
                // nothing was brought over and nothing is stored: a store that takes no write is no reason to stop the
                // start, the next run sets the mark
                if (!vault.isEmpty()) throw e
                return report
            }
        }
        // The mark is set, so the vault holds what it should: the RN copies of the secrets it holds can go.
        val held = heldElsewhere(vault, legacy?.accounts.orEmpty().filter { it.username in keep }, removed)
        val scrubbed = try {
            LegacyCleanup.hasSecrets(storage, keep, held) && LegacyCleanup.scrub(storage, keep, held)
        } catch (_: LegacyImportError) {
            false // unreadable right now; the next run retries
        }
        // what a sign-out could not take, or did not yet (one from before the import, or from an earlier version);
        // whoever is signed in again has theirs until the next one
        if (removed.isNotEmpty()) forgetTraces(vault, storage) { removed - names(vault, TRACELESS).orEmpty() - vault.usernames().toSet() }
        return report.copy(rnSecretsRemoved = scrubbed)
    }

    /**
     * A wipe took the accounts ([KeyVault.cleaningDue]): what is left of them here goes too, also the entries that were
     * kept. False when it cannot be done now: the next run tries again.
     */
    private fun cleanAfterWipe(vault: KeyVault, storage: LegacyStorage): Boolean = try {
        LegacyCleanup.wipe(storage).also { vault.markCleaned() }
    } catch (e: Exception) {
        com.ecency.core.app.ErrorReports.quiet(e, "legacy.cleanAfterWipe")
        false
    }

    /** [imported] and [kept] as in the report, [keep]: whose RN entry stays. */
    private class Settled(val imported: List<String>, val kept: List<String>, val keep: Set<String>)

    /**
     * Which RN entries must stay: an entry leaves only once the vault holds its keys, read back. An account the
     * vault lacks is written first (with its RN session), and so are keys a vault key account lacks; a key the
     * vault holds with another value is the vault's, and the RN entry then stays. A failed write keeps the entry.
     * The owner key of an entry that stays comes along all the same once its account is here, so that its user is asked
     * about it: a sign-out deletes the entry.
     */
    private fun settle(legacy: LegacyImport, vault: KeyVault, only: Set<String>?, removed: Set<String>): Settled {
        val imported = mutableListOf<String>()
        val kept = mutableListOf<String>()
        val keep = mutableSetOf<String>()
        val sessions = VaultAccountStore(vault, vault.store)
        for (account in legacy.accounts) {
            // removed by the user: neither imported nor kept, so its RN entry goes
            if (account.username in removed) continue
            val given = account.toVaultAccount()
            if (given == null || only != null && account.username !in only) {
                // settled before: an owner key that no password gives has no other copy, so the next run looks at it
                if (given == null || account.isHeldBack() || account.ownerKey != null && account.masterPassword == null) keep += account.username
                continue
            }
            val safe = try {
                val existing = try {
                    vault.account(given.username)
                } catch (_: SecureStoreException.Corrupted) {
                    null
                }
                val saved = existing?.savedOwnerKeys.orEmpty()
                val converted = given.privateKeys.filter { PrivateKey.publicKeyOf(it) in saved }.fold(given, VaultAccount::without)
                val target = when {
                    existing == null -> converted.takeUnless { account.isHeldBack() }
                    account.isHeldBack() -> null
                    else -> existing.withKeysOf(converted)
                } ?: existing?.keeping(converted.keysToCheck, converted.keptByRn)
                // also for an account that is in the vault without a session: the RN copy may go below
                if (!account.isHeldBack() && (existing == null || sessions.session(converted.username) == null)) saveSession(vault, account, converted)
                if (target != null && target != existing) vault.save(target)
                val held = vault.account(converted.username)?.holdsKeysOf(converted) == true
                val whole = account.unreadable.isEmpty()
                // also one that lacked nothing: the run that gave it the key may have been cut off before it could tell
                if (held && (whole || target != existing)) (if (existing == null) imported else kept) += converted.username
                held && whole
            } catch (e: Exception) {
                com.ecency.core.app.ErrorReports.quiet(e, "legacy.importAccount")
                false // the vault did not take it: the RN copy stays for the next run
            }
            if (!safe) keep += account.username
        }
        return Settled(imported, kept, keep)
    }

    /**
     * [name] was signed in here just now, and an entry of it was kept ([KEPT]): its owner key comes along right away, or a
     * sign-out before the next start would delete it unseen. The entry itself is left to the next [run].
     */
    @Throws(LegacyImportError::class, SecureStoreException::class)
    internal fun bringOwnerKey(vault: KeyVault, storage: LegacyStorage, pinKey: String, defaultPin: String?, name: String) {
        if (name !in names(vault, KEPT).orEmpty() || name in (removedNames(vault) ?: return)) return
        val legacy = LegacyImporter.import(storage::read, pinKey, defaultPin, fromList = setOf(name))
        val keys = legacy.accounts.filter { it.username == name }.mapNotNull { it.toVaultAccount() }.flatMap { it.keysToCheck }
        val here = vault.account(name) ?: return
        val next = here.keeping(keys.filter { PrivateKey.publicKeyOf(it) !in here.savedOwnerKeys }, fromRn = keys.isNotEmpty())
        if (next != here) vault.save(next)
    }

    /**
     * A field beside an account's entry goes once the vault, read back, holds what it gives, or one of the [staying] entries
     * opens to it. A token gives no key: it can go once the account is signed in here. A [removed]
     * account needs none of it.
     */
    private fun heldElsewhere(vault: KeyVault, staying: List<LegacyAccount>, removed: Set<String>): HeldElsewhere = { name, field, value ->
        val mine = try {
            vault.account(name)
        } catch (_: SecureStoreException) {
            null
        }
        val entry = staying.firstOrNull { it.username == name }
        fun given(): VaultAccount {
            val keys = VaultAccount(name, authType = null).withKeysDerivedFrom(value)
            // an entry that is gone was settled: its user may have saved the owner key and removed it since
            return if (entry == null) keys else keys.keeping(listOfNotNull(ownerKeyOf(name, value)), fromRn = true)
        }
        val signedIn = mine != null && when (field) {
            LegacyCleanup.TOKEN -> mine.hasCredential
            else -> value in mine.privateKeys || opensTo(value, name, mine.savedOwnerKeys) || mine.isCopyOf(given())
        }
        name in removed || signedIn || entry != null && value in entry.secrets()
    }

    private fun LegacyAccount.secrets() = listOf(masterPassword, ownerKey, activeKey, postingKey, memoKey, accessToken)

    /**
     * The user removed [names] in this app (sign-out): their RN entries are never imported again and are deleted.
     * Call it before the vault accounts go. The names are recorded in the vault (`legacy.removed`, which every
     * later run honours) and the RN entries are deleted now; either one is enough, so it throws only when both
     * failed, and the caller then removes nothing.
     */
    @Throws(SecureStoreException::class, LegacyImportError::class)
    fun forget(vault: KeyVault, storage: LegacyStorage?, names: Collection<String>) {
        val recorded = runCatching {
            vault.store.withLock {
                val before = names(vault, REMOVED) ?: throw SecureStoreException.Corrupted(REMOVED)
                if (!before.containsAll(names)) writeNames(vault, REMOVED, before + names)
            }
        }
        // #3609: the list cannot be read (corrupted, or not right now): the names go to a second entry every run reads
        // with it, so the sign-out goes ahead and the account still never comes back once the list reads again
        val pending = if (recorded.isSuccess) recorded else runCatching {
            vault.store.withLock {
                val before = names(vault, REMOVED_PENDING) ?: throw SecureStoreException.Corrupted(REMOVED_PENDING)
                if (!before.containsAll(names)) writeNames(vault, REMOVED_PENDING, before + names)
            }
        }
        val scrubbed = runCatching { storage?.let { LegacyCleanup.forget(it, names.toSet()) } }
        if (scrubbed.isFailure && pending.isFailure) recorded.exceptionOrNull()?.let { throw it }
        storage?.let { forgetTraces(vault, it) { names.toSet() } }
    }

    /**
     * What else the RN app kept of the accounts [ofWhom] ([LegacyCleanup.forgetTraces]): never before the import is
     * done, which reads the same storage, and a refusal stops neither the sign-out nor the start. The next start makes up for it.
     */
    private fun forgetTraces(vault: KeyVault, storage: LegacyStorage, ofWhom: () -> Set<String>) {
        try {
            val gone = ofWhom()
            if (gone.isEmpty() || !vault.legacyImported()) return
            LegacyCleanup.forgetTraces(storage, gone)
            vault.store.withLock {
                val before = names(vault, TRACELESS).orEmpty()
                if (!before.containsAll(gone)) writeNames(vault, TRACELESS, before + gone)
            }
        } catch (e: Exception) {
            com.ecency.core.app.ErrorReports.quiet(e, "legacy.forgetTraces")
        }
    }

    /**
     * The user of [account] saved its [VaultAccount.savedOwnerKeys] and removed them here: the RN storage lets go of them too,
     * and of a password that gives one, wherever they open. What does not open stays, and so does everything else of the
     * account: the other keys such a password gives come along to be checked first, as far as they are not here. It throws when
     * the storage refuses it; the next run then goes on ([finishForgetting]).
     */
    @Throws(LegacyImportError::class, SecureStoreException::class)
    internal fun forgetKeys(vault: KeyVault, storage: LegacyStorage, pinKey: String, defaultPin: String?, account: VaultAccount) {
        // older copies of the whole storage, which the import's cleanup could not delete yet
        if (vault.legacyImported() && storage.hasStaleCopies()) storage.removeStaleCopies()
        val pins = LegacyImporter.pins(storage.read("persist:root"), pinKey, defaultPin)
        // an entry and its copies hold the same values
        val known = mutableMapOf<String, Boolean>()
        LegacyCleanup.forget(storage, account.username) { value ->
            known.getOrPut(value) {
                val plain = pins.firstNotNullOfOrNull { LegacyImporter.decryptStamped(value, it) } ?: value
                opensTo(plain, account.username, account.savedOwnerKeys).also { goes -> if (goes) bringOtherKeys(vault, account.username, plain) }
            }
        }
    }

    /** [password] goes with its owner key: the posting, active and memo keys it gives [name] may be nowhere else. */
    private fun bringOtherKeys(vault: KeyVault, name: String, password: String) {
        if (PrivateKey.publicKeyOf(password) != null) return // a key, which gives no other
        val here = vault.account(name) ?: return
        val next = here.keeping(VaultAccount(name, authType = null).withKeysDerivedFrom(password).keysInUse.filter { PrivateKey.publicKeyOf(it) !in here.savedOwnerKeys })
        if (next != here) vault.save(next)
    }

    /** [forgetKeys] for whoever has an entry left: the app may have ended before it was done, or a field opens only now. */
    private fun finishForgetting(legacy: LegacyImport, vault: KeyVault, storage: LegacyStorage, pinKey: String, defaultPin: String?) {
        for (name in legacy.accounts.map { it.username }.distinct()) {
            try {
                vault.account(name)?.takeIf { it.savedOwnerKeys.isNotEmpty() }?.let { forgetKeys(vault, storage, pinKey, defaultPin, it) }
            } catch (e: Exception) {
                com.ecency.core.app.ErrorReports.quiet(e, "legacy.forgetKeys")
            }
        }
    }

    /** Whether [secret] is the private key of one of the owner keys [publicKeys], or a password that gives [name] one. */
    private fun opensTo(secret: String, name: String, publicKeys: List<String>): Boolean = publicKeys.isNotEmpty() &&
        listOfNotNull(secret, ownerKeyOf(name, secret)).mapNotNull(PrivateKey::publicKeyOf).any { it in publicKeys }

    private const val KEPT = "legacy.kept"
    private const val REMOVED = "legacy.removed"
    private const val REMOVED_PENDING = "legacy.removed.pending"

    /** The accounts of [REMOVED] of which nothing is left in the RN storage. */
    private const val TRACELESS = "legacy.traceless"

    /** [REMOVED] with the names a sign-out could only write to [REMOVED_PENDING]; null when either cannot be read. */
    private fun removedNames(vault: KeyVault): Set<String>? {
        val removed = names(vault, REMOVED) ?: return null
        val pending = names(vault, REMOVED_PENDING) ?: return null
        return removed + pending
    }

    /** A list of usernames in the vault: empty when absent, null when it cannot be read (then nothing may be deleted). */
    private fun names(vault: KeyVault, entry: String): Set<String>? = try {
        vault.store.getString(entry)?.let { raw ->
            (Json.parseToJsonElement(raw) as JsonArray).map { e -> (e as JsonPrimitive).also { check(it.isString) }.content }.toSet()
        } ?: emptySet()
    } catch (e: Exception) {
        com.ecency.core.app.ErrorReports.quiet(e, "legacy.readNames")
        null
    }

    private fun writeNames(vault: KeyVault, entry: String, names: Set<String>) =
        vault.store.putString(entry, JsonArray(names.sorted().map(::JsonPrimitive)).toString())

    /** False when it could not be written: nothing is deleted then. */
    private fun recordKept(vault: KeyVault, keep: Set<String>): Boolean = try {
        if (keep != names(vault, KEPT)) writeNames(vault, KEPT, keep)
        true
    } catch (e: Exception) {
        com.ecency.core.app.ErrorReports.quiet(e, "legacy.recordKept")
        false
    }

    private fun VaultAccount.keyPairs(rn: VaultAccount) = listOf(postingKey to rn.postingKey, activeKey to rn.activeKey, memoKey to rn.memoKey)

    private fun VaultAccount.usesKeysOf(rn: VaultAccount) = keyPairs(rn).all { (mine, theirs) -> theirs.isNullOrEmpty() || mine == theirs }

    /** Every key [rn] holds is in this account: those in use with the same value, those to check wherever they are. */
    private fun VaultAccount.holdsKeysOf(rn: VaultAccount) = usesKeysOf(rn) && privateKeys.containsAll(rn.keysToCheck)

    private fun VaultAccount.usesSameKeysAs(rn: VaultAccount) = usesKeysOf(rn) && rn.usesKeysOf(this)

    /** What the import makes of [rn]: its keys and no other in use. */
    private fun VaultAccount.isCopyOf(rn: VaultAccount) = holdsKeysOf(rn) && rn.usesKeysOf(this)

    /**
     * This account with the keys it lacks taken from [rn]; null when a key differs or either is not a key account. A key
     * that is only to be checked comes along either way: it signs nothing.
     */
    private fun VaultAccount.withKeysOf(rn: VaultAccount): VaultAccount? {
        val kept = keeping(rn.keysToCheck, rn.keptByRn)
        if (kept.holdsKeysOf(rn)) return kept
        if (authType?.loginMethod() != LoginMethod.KEY || rn.authType?.loginMethod() != LoginMethod.KEY) return null
        if (keyPairs(rn).any { (mine, theirs) -> !mine.isNullOrEmpty() && !theirs.isNullOrEmpty() && mine != theirs }) return null
        return kept.copy(
            postingKey = postingKey?.ifEmpty { null } ?: rn.postingKey,
            activeKey = activeKey?.ifEmpty { null } ?: rn.activeKey,
            memoKey = memoKey?.ifEmpty { null } ?: rn.memoKey,
        )
    }

    /**
     * The RN session, written before the account entry (that entry is what marks the account done). A key account
     * without a refresh token is marked expired (1), so its first renewal signs it a new session. A refresh token
     * comes along without an access token too: AccountManager.refreshSession buys one with it.
     */
    private fun saveSession(vault: KeyVault, account: LegacyAccount, converted: VaultAccount) {
        when {
            account.refreshToken != null ->
                VaultAccountStore.putSession(vault.store, converted.username, account.refreshToken, account.tokenExpiresAt)
            converted.accessToken.isNullOrEmpty() -> Unit
            converted.authType?.loginMethod() == LoginMethod.KEY -> VaultAccountStore.putSession(vault.store, converted.username, null, 1)
        }
    }

    /**
     * True when the vault cannot take the RN entry whole: a field that did not decrypt or validate, or an account with no
     * credential it can sign in with (an owner key alone is none). Deleting the entry would delete the only copy.
     */
    private fun LegacyAccount.isHeldBack(): Boolean = unreadable.isNotEmpty() || toVaultAccount()?.hasCredential != true

    /** Migrates without touching the RN storage; [run] is the normal entry point. */
    @Throws(LegacyImportError::class, SecureStoreException::class)
    fun migrate(legacy: LegacyImport, vault: KeyVault): LegacyMigrationReport =
        migrate(legacy, vault, PinLock.DEFAULT_ITERATIONS)

    @Throws(LegacyImportError::class, SecureStoreException::class)
    fun migrate(legacy: LegacyImport, vault: KeyVault, pinIterations: Int): LegacyMigrationReport {
        if (vault.legacyImported()) return done()
        val removed = removedNames(vault) ?: throw LegacyImportError.StorageUnreadable()
        return importAccounts(legacy, vault, pinIterations, removed).also { vault.markLegacyImported() }
    }

    /** [migrate] without the mark; [removed] accounts are left out. */
    private fun importAccounts(legacy: LegacyImport, vault: KeyVault, pinIterations: Int, removed: Set<String>): LegacyMigrationReport {
        val imported = mutableListOf<String>()
        val kept = mutableListOf<String>()
        val skipped = mutableListOf<String>()
        val written = mutableMapOf<String, VaultAccount>()

        for (account in legacy.accounts) {
            if (account.username in removed) continue
            val converted = account.toVaultAccount()
            if (converted == null || !converted.hasCredential) {
                skipped += account.username
                continue
            }
            val existing = try {
                vault.account(converted.username)
            } catch (_: SecureStoreException.Corrupted) {
                null // an unreadable vault entry is worth less than the RN copy
            }
            if (converted.username in imported || existing?.usesSameKeysAs(converted) == false) {
                kept += converted.username
                continue
            }
            // one with the same keys is an earlier run's, which was cut off: only this run reports it. A key to be checked
            // that it lacks comes with [settle]
            if (existing == null) {
                saveSession(vault, account, converted)
                vault.save(converted)
                written[converted.username] = converted
            }
            imported += converted.username
        }

        if (vault.currentUsername() == null) {
            val current = legacy.currentUsername?.takeIf { it in imported || it in kept } ?: imported.firstOrNull()
            if (current != null) vault.setCurrentUsername(current)
        }
        // The RN lock carries over with the user's own PIN, as a verifier (never the PIN itself). Without a
        // usable PIN the lock stays off: a lock nobody can open would only end in a wipe.
        val pinLock = PinLock(vault, pinIterations)
        var pinLockDropped = false
        if (legacy.pinLockEnabled && !pinLock.hasPin()) {
            val pin = legacy.unlockPin?.value?.takeIf(PinLock::isValidPin)
            if (pin != null) {
                pinLock.setPin(pin)
                // RN's biometric unlock carries over unbound: offered only after the first correct PIN binds it
                if (legacy.biometricEnabled) vault.setBiometricUnlockEnabled(true)
            } else {
                pinLockDropped = true
            }
        }

        val missing = (imported + kept).filter { username ->
            val stored = try {
                vault.account(username)
            } catch (_: SecureStoreException.Corrupted) {
                null
            }
            stored == null || (username in written && stored != written[username])
        }
        if (missing.isNotEmpty()) throw LegacyImportError.NotVerified(missing.size)

        return LegacyMigrationReport(
            imported = imported,
            kept = kept.distinct(),
            skipped = skipped,
            unreadable = legacy.accounts.filter { it.unreadable.isNotEmpty() }.associate { it.username to it.unreadable },
            alreadyDone = false,
            pinLockDropped = pinLockDropped,
        )
    }

    private fun done(imported: List<String> = emptyList(), kept: List<String> = emptyList()) =
        LegacyMigrationReport(imported, kept, emptyList(), emptyMap(), alreadyDone = true)

    private fun LegacyAccount.toVaultAccount(): VaultAccount? {
        if (!KeyVault.isValidUsername(username)) return null
        // An RN entry can hold a master password and an owner key. The password does not come along; of the three keys it
        // derives, one the entry lacks is derived here. The owner key it derives comes along out of use (keysToCheck), and
        // so do one the entry holds itself (a sign-in with the owner key files it) and a key of another role that is that same
        // owner key: their user is asked to save them before they go (OwnerKeysModel). A key that is the owner key without
        // the entry saying so is found with the first authorities read after the import.
        val owner = ownerKey?.let(PrivateKey::publicKeyOf)
        fun isOwner(wif: String) = owner != null && PrivateKey.publicKeyOf(wif) == owner
        return VaultAccount(
            username = username,
            authType = authType?.toAuthType() ?: inferAuthType(),
            postingKey = postingKey?.takeUnless(::isOwner),
            activeKey = activeKey?.takeUnless(::isOwner),
            memoKey = memoKey?.takeUnless(::isOwner),
            accessToken = accessToken,
            hiveAuthKey = hiveAuthKey,
            hiveAuthToken = hiveAuthToken,
            hiveAuthExpiry = hiveAuthExpiry,
        ).withKeysDerivedFrom(masterPassword).keeping(
            listOfNotNull(masterPassword?.let { ownerKeyOf(username, it) }, ownerKey),
            fromRn = true,
        )
    }

    /** As RN's sign-in derives it from [password] (providers/hive/auth.ts getPrivateKeys). */
    private fun ownerKeyOf(username: String, password: String): String? =
        runCatching { PrivateKey.fromLogin(username, password, KeyRole.OWNER).toWif() }.getOrNull()

    private fun LegacyAuthType.toAuthType() = when (this) {
        LegacyAuthType.MASTER_KEY -> AuthType.MASTER_PASSWORD
        LegacyAuthType.POSTING_KEY -> AuthType.POSTING_KEY
        LegacyAuthType.ACTIVE_KEY -> AuthType.ACTIVE_KEY
        LegacyAuthType.MEMO_KEY -> AuthType.MEMO_KEY
        LegacyAuthType.OWNER_KEY -> AuthType.OWNER_KEY
        LegacyAuthType.HIVE_SIGNER -> AuthType.HIVE_SIGNER
        LegacyAuthType.HIVE_AUTH -> AuthType.HIVE_AUTH
    }

    /** RN data without a known auth type: name it after the strongest credential that survived. */
    private fun LegacyAccount.inferAuthType(): AuthType? = when {
        masterPassword != null -> AuthType.MASTER_PASSWORD
        ownerKey != null -> AuthType.OWNER_KEY
        activeKey != null -> AuthType.ACTIVE_KEY
        postingKey != null -> AuthType.POSTING_KEY
        hiveAuthToken != null -> AuthType.HIVE_AUTH
        accessToken != null -> AuthType.HIVE_SIGNER
        memoKey != null -> AuthType.MEMO_KEY
        else -> null
    }
}
