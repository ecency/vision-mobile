package com.ecency.core.app

import com.ecency.core.auth.KeyLoginOutcome
import com.ecency.core.hive.KeyRole
import com.ecency.core.l10n.L
import com.ecency.core.legacy.LegacyMigrationReport
import kotlinx.coroutines.launch

/** Why a notice is shown; the platform only needs it for test tags. */
enum class AccountNoticeKind { NO_SIGNING_KEY, PASSWORD_MISSING_ROLES, KEY_SHARED_WITH_OWNER, NOT_IMPORTED }

/**
 * One notice about an account's keys, shown as an alert with OK. It names its account; it holds no secret. [action]
 * labels a second button when there is one ([AccountNoticesModel.logIn] for [AccountNoticeKind.NOT_IMPORTED]).
 */
data class AccountNotice(
    val id: Long,
    val kind: AccountNoticeKind,
    val account: String,
    val title: String,
    val body: String,
    val action: String? = null,
)

data class AccountNoticesState(val notice: AccountNotice? = null, val queued: Int = 0)

/** The notices' copy (none of it is RN's: RN stores the owner key and the master password and has none of these cases). */
object AccountNoticeCopy {
    val MANAGE_KEYS: String get() = L.native.accountNotice.manageKeys

    fun noSigningKeyTitle(account: String) = L.native.accountNotice.noSigningKeyTitle(account = account)

    fun noSigningKey(account: String) = L.native.accountNotice.noSigningKeyHere(account = account, manageKeys = MANAGE_KEYS)

    val MISSING_ROLES_TITLE: String get() = L.native.accountNotice.missingRolesTitle

    /** [missing] of posting and active did not match; [kept] is what was stored. */
    fun missingRoles(account: String, missing: Set<KeyRole>, kept: Set<KeyRole>): String {
        fun names(roles: Set<KeyRole>) = CopyLists.and(listOf(KeyRole.POSTING, KeyRole.ACTIVE, KeyRole.MEMO).filter { it in roles }.map(CopyLists::role))
        val cannot = CopyLists.and(
            buildList {
                if (KeyRole.POSTING in missing) add(L.native.accountNotice.cannotPost)
                if (KeyRole.ACTIVE in missing) add(L.native.accountNotice.cannotTransfer)
            },
        )
        return L.native.accountNotice.missingRoles(
            account = account, missing = names(missing), kept = names(kept), manageKeys = MANAGE_KEYS, cannot = cannot,
        )
    }

    val OWNER_KEY_NOT_KEPT_TITLE: String get() = L.native.accountNotice.ownerKeyNotKeptTitle

    /** A stored key of [account] was also its owner key on chain and was removed. */
    fun ownerKeyNotKept(account: String) = L.native.accountNotice.ownerKeyNotKept(account = account)

    fun notImportedTitle(account: String) = L.native.accountNotice.notImportedTitle(account = account)

    /** The RN import kept [account] back: no key it can use was stored for it (an owner key only, or none it could read). */
    fun notImported(account: String) = L.native.accountNotice.notImported(account = account)

    val LOG_IN: String get() = L.native.ui.reading.logIn
}

/**
 * Notices about what the device holds for an account, one at a time, each dismissed with OK:
 *  - an account left without a posting and without an active key by the storage rule (the cleaning of an entry
 *    of an earlier build, or the RN import): remembered in the device preferences until it was dismissed, so
 *    it is shown once even when the app ends before the user saw it;
 *  - a master password sign-in that gave fewer than posting and active;
 *  - a stored key that was the owner key too is gone ([ownerKeyRemoved]): remembered in the device preferences until it
 *    was dismissed, as the first kind;
 *  - an RN account the import kept back ([notImported]), with a "Log in" action ([logIn]): remembered until
 *    dismissed, named once, dropped when the account is signed in here.
 * The UIs draw them only with the app unlocked. A wipe drops them all; a notice of an account that left the
 * device is dropped.
 */
class AccountNoticesModel internal constructor(private val env: AppEnvironment) :
    StateModel<AccountNoticesState>(AccountNoticesState(), env.dispatchers) {

    private val queue = ArrayDeque<AccountNotice>()
    private var nextId = 1L

    init {
        scope.launch {
            env.events.collect { event ->
                when (event) {
                    AppEvent.DataWiped -> {
                        queue.clear()
                        writePending(emptyList())
                        writeList(OWNER_NOTICE, emptyList())
                        writeList(NOT_IMPORTED_NOTICE, emptyList())
                        // a wipe leaves no account names behind (the RN data that named them is gone with it)
                        writeList(NOT_IMPORTED_TOLD, emptyList())
                        publish()
                    }
                    else -> {}
                }
            }
        }
    }

    init {
        // an account that left the device (any logout, current or not) takes its notices with it
        scope.launch {
            env.session.state.collect { session ->
                // no notice is dropped on a list that could not be read
                val here = session.onDevice ?: return@collect
                // a kept back account is not on the device by definition; once it is (signed in), it needs no notice
                var changed = queue.removeAll { if (it.kind == AccountNoticeKind.NOT_IMPORTED) it.account in here else it.account !in here }
                val notImported = list(NOT_IMPORTED_NOTICE)
                if (notImported.any { it in here }) writeList(NOT_IMPORTED_NOTICE, notImported.filterNot { it in here })
                val owners = list(OWNER_NOTICE)
                if (owners.any { it !in here }) writeList(OWNER_NOTICE, owners.filter { it in here })
                // an account that can sign again, however it got there (a key, or a HiveSigner or HiveAuth sign-in
                // as that account), no longer needs to be told that it has no signing key
                val able = session.accounts.filter { a ->
                    KeyRole.POSTING in a.storedKeys || KeyRole.ACTIVE in a.storedKeys ||
                        a.method == com.ecency.core.auth.LoginMethod.HIVESIGNER || a.method == com.ecency.core.auth.LoginMethod.HIVEAUTH
                }.map { it.username }.toSet()
                if (queue.removeAll { it.kind == AccountNoticeKind.NO_SIGNING_KEY && it.account in able }) changed = true
                val pending = pendingNoSigningKey()
                if (pending.any { it in able }) writePending(pending.filterNot { it in able })
                if (changed) publish()
            }
        }
    }

    /** Accounts whose "no signing key" notice was not dismissed yet (device preferences; unreadable preferences read as none). */
    internal fun pendingNoSigningKey(): List<String> = list(PENDING)

    private fun writePending(names: List<String>) = writeList(PENDING, names)

    private fun list(key: String): List<String> = env.prefs.names(key)

    private fun writeList(key: String, names: List<String>) = env.prefs.putNames(key, names)

    /**
     * What the first RN import has to tell and to check, on the lists every start goes through, and on the disk before the
     * import counts as done: the app may end before its start gets to them, and no later run reports them again.
     */
    internal fun remember(report: LegacyMigrationReport) {
        writePending(pendingNoSigningKey() + report.imported)
        writeList(OwnerKeysModel.CHECK, list(OwnerKeysModel.CHECK) + report.imported + report.kept)
        rememberNotImported(report.skipped)
        runCatching { env.prefs.flush() }
    }

    /** [account]'s user saved its owner key and had it removed here ([OwnerKeysModel]), and a role in use lost it: how to go on. */
    internal fun ownerKeyRemoved(account: String) {
        writeList(OWNER_NOTICE, list(OWNER_NOTICE) + account)
        queueOwnerNotice(account)
    }

    /** At app start: the "key not kept" notices nobody dismissed yet show again. */
    internal fun showOwnerNotices() {
        scope.launch {
            val here = runCatching { env.accounts.accounts().map { it.username }.toSet() }.getOrNull() ?: return@launch
            list(OWNER_NOTICE).filter { it in here }.forEach(::queueOwnerNotice)
        }
    }

    private fun queueOwnerNotice(account: String) {
        if (queue.any { it.kind == AccountNoticeKind.KEY_SHARED_WITH_OWNER && it.account == account }) return
        queue += AccountNotice(
            nextId++, AccountNoticeKind.KEY_SHARED_WITH_OWNER, account, AccountNoticeCopy.OWNER_KEY_NOT_KEPT_TITLE,
            AccountNoticeCopy.ownerKeyNotKept(account),
        )
        publish()
    }

    /**
     * [accounts] hold neither a posting nor an active key now (found at app start: just cleaned or imported, or
     * still pending from an earlier start). Replaces the pending list and queues one notice per account. [unread]
     * could not be read this time: they stay on the pending list, without a notice, for the next start to judge.
     */
    internal fun noSigningKey(accounts: List<String>, unread: List<String> = emptyList()) {
        val names = accounts.distinct()
        writePending((names + unread).distinct())
        names.filter { name -> queue.none { it.kind == AccountNoticeKind.NO_SIGNING_KEY && it.account == name } }.forEach { name ->
            queue += AccountNotice(nextId++, AccountNoticeKind.NO_SIGNING_KEY, name, AccountNoticeCopy.noSigningKeyTitle(name), AccountNoticeCopy.noSigningKey(name))
        }
        publish()
    }

    /**
     * At app start: [names] are the accounts the RN import kept back this time (no key it can use was stored for
     * them). Each is named once: remembered until dismissed, so a notice the user did not see comes back at the next
     * start, and never named again after that ([NOT_IMPORTED_TOLD]). An account that is on the device by then is
     * left out.
     */
    internal fun notImported(names: List<String>) {
        scope.launch {
            // remembered first: the import reports these names only once, so a failed read below must not lose them
            rememberNotImported(names)
            val here = try {
                env.accounts.accounts().map { it.username }.toSet()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReports.quiet(e, "accountNotices.accounts")
                // the next start shows them
                return@launch
            }
            // a name on the device already needs no notice: dropped from the list too, so a later sign-out of that
            // account never brings a wrong "not brought over" back
            val listed = list(NOT_IMPORTED_NOTICE)
            if (listed.any { it in here }) writeList(NOT_IMPORTED_NOTICE, listed.filterNot { it in here })
            val pending = listed.filter { it !in here }
            pending.filter { name -> queue.none { it.kind == AccountNoticeKind.NOT_IMPORTED && it.account == name } }.forEach { name ->
                queue += AccountNotice(
                    nextId++, AccountNoticeKind.NOT_IMPORTED, name, AccountNoticeCopy.notImportedTitle(name),
                    AccountNoticeCopy.notImported(name), action = AccountNoticeCopy.LOG_IN,
                )
            }
            publish()
        }
    }

    private fun rememberNotImported(names: List<String>) {
        val told = list(NOT_IMPORTED_TOLD)
        val fresh = names.filter { it !in told }
        if (fresh.isEmpty()) return
        // the pending list first: a failed second write then names them again, never loses them
        writeList(NOT_IMPORTED_NOTICE, list(NOT_IMPORTED_NOTICE) + fresh)
        writeList(NOT_IMPORTED_TOLD, told + fresh)
    }

    /** After a key sign-in went through. */
    internal fun signedIn(outcome: KeyLoginOutcome) {
        val account = outcome.summary.username
        val kept = outcome.summary.storedKeys
        // one notice of a kind per account: signing in twice replaces the earlier one, it does not stack
        queue.removeAll { it.account == account && (it.kind == AccountNoticeKind.PASSWORD_MISSING_ROLES || it.kind == AccountNoticeKind.KEY_SHARED_WITH_OWNER) }
        if (outcome.missingSigningRoles.isNotEmpty()) {
            queue += AccountNotice(
                nextId++, AccountNoticeKind.PASSWORD_MISSING_ROLES, account, AccountNoticeCopy.MISSING_ROLES_TITLE,
                AccountNoticeCopy.missingRoles(account, outcome.missingSigningRoles, kept),
            )
        }
        // signed in again with keys of its own (a typed owner key is refused): the owner key notice is void
        if (account in list(OWNER_NOTICE)) writeList(OWNER_NOTICE, list(OWNER_NOTICE) - account)
        // it has keys again: a pending "no signing key" notice for it is void
        if (queue.removeAll { it.kind == AccountNoticeKind.NO_SIGNING_KEY && it.account == account } || account in pendingNoSigningKey()) {
            writePending(pendingNoSigningKey() - account)
        }
        publish()
    }

    /**
     * "Log in" on a [AccountNoticeKind.NOT_IMPORTED] [notice]: dismissed, and the login screen is asked for its account.
     * Takes the notice itself, not its id: an alert may close (and dismiss it) before its button's action runs.
     */
    fun logIn(notice: AccountNotice) {
        if (notice.kind != AccountNoticeKind.NOT_IMPORTED) return
        dismiss(notice.id)
        env.session.requestLogin(notice.account)
    }

    /** OK on the notice that is on screen. */
    fun dismiss() {
        current.notice?.let { dismiss(it.id) }
    }

    /**
     * OK on the notice [id]: that one is not shown again. By id, not "the first": the queue may have changed
     * under the alert (an account left, another notice was voided), and a tap must never answer a different one.
     */
    fun dismiss(id: Long) {
        val shown = queue.firstOrNull { it.id == id } ?: return
        queue.remove(shown)
        if (shown.kind == AccountNoticeKind.NO_SIGNING_KEY) {
            writePending(pendingNoSigningKey() - shown.account)
        }
        if (shown.kind == AccountNoticeKind.KEY_SHARED_WITH_OWNER) {
            writeList(OWNER_NOTICE, list(OWNER_NOTICE) - shown.account)
        }
        if (shown.kind == AccountNoticeKind.NOT_IMPORTED) {
            writeList(NOT_IMPORTED_NOTICE, list(NOT_IMPORTED_NOTICE) - shown.account)
        }
        publish()
    }

    private fun publish() = setState { AccountNoticesState(queue.firstOrNull(), maxOf(0, queue.size - 1)) }

    companion object {
        const val PENDING = "accounts.noSigningKeyNotice"

        /** Accounts whose "key not kept" notice was not dismissed yet. */
        const val OWNER_NOTICE = "accounts.ownerKeyNotice"

        /** Accounts the RN import kept back whose notice was not dismissed yet. */
        const val NOT_IMPORTED_NOTICE = "accounts.notImportedNotice"

        /** Accounts the RN import kept back that were named once: never named again. */
        const val NOT_IMPORTED_TOLD = "accounts.notImportedTold"
    }
}
