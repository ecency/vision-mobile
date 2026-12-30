package com.ecency.core.app

import com.ecency.core.auth.ChainAuthorities
import com.ecency.core.auth.LoginMethod
import com.ecency.core.auth.UnconfirmedChainRead
import com.ecency.core.auth.loginMethod
import com.ecency.core.hive.ChainTime
import com.ecency.core.hive.KeyRole
import com.ecency.core.hive.PrivateKey
import com.ecency.core.l10n.L
import com.ecency.core.secure.VaultAccount
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException

/** The question's copy. Beyond RN, but for the words the keys screen has too. */
object OwnerKeyCopy {
    fun title(question: OwnerKeyQuestion): String = if (question.kind == OwnerKeyKind.SPARE) L.native.ownerKey.spareTitle else L.native.ownerKey.title
    fun body(question: OwnerKeyQuestion): String = when (question.kind) {
        OwnerKeyKind.FROM_RN -> L.native.ownerKey.keptBody(account = question.account)
        OwnerKeyKind.REPLACED, OwnerKeyKind.REPLACED_IN_USE -> L.native.ownerKey.replacedBody(account = question.account)
        OwnerKeyKind.SPARE -> L.native.ownerKey.spareBody(account = question.account)
        else -> L.native.ownerKey.body(account = question.account)
    }

    /** The line under it: a warning ([OwnerKeyQuestion.isUrgent]), or that it can wait. */
    fun note(question: OwnerKeyQuestion): String = if (question.isUrgent) L.native.ownerKey.onlyCopy else L.native.ownerKey.keptLater
    val SHOW: String get() = L.native.ownerKey.show
    val HIDE: String get() = L.native.ownerKey.hide
    val COPY: String get() = BackupKeysCopy.COPY
    // not "copy...": Swift would see it as "doCopy..."
    fun warnBeforeCopy(question: OwnerKeyQuestion): String = if (question.kind == OwnerKeyKind.SPARE) BackupKeysCopy.COPY_WARNING else L.native.ownerKey.copyWarning

    /** What a screen reader says in place of the key. */
    fun shownKey(question: OwnerKeyQuestion): String =
        AuthUiCopy.privateKeyShown(if (question.kind == OwnerKeyKind.SPARE) "@${question.account}" else BackupKeysCopy.title(KeyRole.OWNER))
    val SAVED: String get() = L.native.ownerKey.saved
    val REMOVE_TITLE: String get() = L.native.ownerKey.removeTitle
    fun removeBody(question: OwnerKeyQuestion): String = when (question.kind) {
        OwnerKeyKind.IN_USE -> L.native.ownerKey.removeBody(account = question.account)
        OwnerKeyKind.SPARE -> L.native.ownerKey.spareRemoveBody(account = question.account)
        else -> L.native.ownerKey.removeBodyUnused(account = question.account)
    }
    val REMOVE: String get() = L.native.ownerKey.remove
    val LATER: String get() = L.alert.later
}

/** What is known of an account's owner key among its stored keys. */
internal enum class StoredOwnerKey {
    NONE,

    /** A key out of use may be it: nobody could check that yet. */
    UNCHECKED,
    STORED,
}

/** Why a key is asked about: it decides the words of its question. All but [SPARE] are or were owner keys. */
enum class OwnerKeyKind {
    /** The account signs with it, as its key for another role: that ends with it. */
    IN_USE,

    /** It signs nothing: a sign-in or an import put another key in its place, or the account signs with HiveSigner or HiveAuth. */
    UNUSED,

    /** The RN app kept it, and it came along with the account. It signs nothing. */
    FROM_RN,

    /** The account got another owner key less than 30 days ago. For that long the one before still helps to recover it. */
    REPLACED,

    /** The same of a key that has a role here: it cannot be removed as long as it has. */
    REPLACED_IN_USE,

    /** No owner key, but the account's for another role, where the app cannot use it: another key has that place, or it does not sign alone. */
    SPARE,
}

/** Asked about one stored key of [account]. The key itself is never in here. */
data class OwnerKeyQuestion(val id: Long, val account: String, val kind: OwnerKeyKind) {
    /** Told in red that this may be the only copy; false: its user is told that it can wait. */
    val isUrgent: Boolean get() = kind != OwnerKeyKind.FROM_RN && kind != OwnerKeyKind.SPARE
}

data class OwnerKeyState(
    /** What the user has not answered in this run; null: nothing. */
    val question: OwnerKeyQuestion? = null,
    /** The private key, only while it is on screen. */
    val shown: KeyCopy? = null,
    /** The PIN pad before the key is up, or the vault is read. */
    val isOpening: Boolean = false,
    /** The key was shown in this run: "I saved it" can be chosen. */
    val canRemove: Boolean = false,
    /** The copy waits for its warning. */
    val copyAsks: Boolean = false,
    /** The last question before the key goes. */
    val removeAsks: Boolean = false,
    /** Two nodes are asked again, then the key goes. */
    val isRemoving: Boolean = false,
    val error: String? = null,
)

/**
 * A stored key that is also its account's owner key controls the whole account. The app does not keep such a key, and
 * this phone may hold its only copy, so its user is asked ([RootPrompt.OWNER_KEY]): they look at the key, save it, and only
 * their own last yes, for a key they looked at, removes it. Until then it stays where it is and works as before, and the
 * question comes back: at the next start, after a "Later" at the first one a week later ([putOff]). Beyond RN.
 *
 * Found by the start's check ([start]: what the RN import wrote, names that still wait and entries with
 * [VaultAccount.keysToCheck]), after a sign-in that put other keys in place, and by the keys
 * screen ([check]). It takes two nodes that agree on the account's keys to ask, and two again before the key goes. A key out
 * of use goes by itself only when it is no key of the account at all, and was no owner key lately ([OwnerKeyKind.REPLACED]).
 * One that is the account's for another role takes its place there, or is asked about too ([OwnerKeyKind.SPARE]).
 *
 * The private key is in the state only while it shows, and prints redacted; it never gets into preferences, logs or toasts.
 */
class OwnerKeysModel internal constructor(private val env: AppEnvironment) : StateModel<OwnerKeyState>(OwnerKeyState(), env.dispatchers) {
    private class Found(val id: Long, val account: String, val publicKey: String, var kind: OwnerKeyKind) {
        /** Put off by its user: not asked again in this run. */
        var later = false

        /** Put off in an earlier run, less than a week ago, when it was asked about for this reason: another one is asked about at once. */
        var waitsAs: OwnerKeyKind? = null

        /** Its user looked at it in this run. */
        var seen = false

        val canRemove: Boolean get() = seen && kind != OwnerKeyKind.REPLACED_IN_USE
        val wasReplaced: Boolean get() = kind == OwnerKeyKind.REPLACED || kind == OwnerKeyKind.REPLACED_IN_USE
        val isOwnerKey: Boolean get() = !wasReplaced && kind != OwnerKeyKind.SPARE
    }

    private val found = mutableListOf<Found>()

    /** Accounts with keys out of use that nobody could check yet in this run: one of them may be the owner key. */
    private val unchecked = mutableSetOf<String>()

    /** Accounts the RN import brought, or that were just signed in to, that the session does not list yet: its list says nothing of them until it does. */
    private val brought = mutableSetOf<String>()

    /** A key the RN app kept was put off: one that is found later in this run waits for the next start as well. */
    private var restWaits = false
    private var nextId = 1L
    private var opening: Job? = null
    private var removing: Job? = null

    init {
        scope.launch {
            env.events.collect { event ->
                when (event) {
                    AppEvent.Backgrounded, is AppEvent.SessionChanged -> hide()
                    AppEvent.DataWiped -> {
                        env.prefs.putNames(CHECK, emptyList())
                        env.prefs.putNames(LATER, emptyList())
                        brought.clear()
                        leave(emptySet())
                    }
                    else -> {}
                }
            }
        }
        // an account that left the device takes its questions with it
        scope.launch {
            env.session.state.collect { session ->
                val here = session.onDevice ?: return@collect
                brought -= here
                leave(here + brought)
            }
        }
    }

    private fun leave(here: Set<String>) {
        unchecked.retainAll(here)
        forgetLater { it.isNotEmpty() && it !in here }
        if (found.removeAll { it.account !in here }) publish()
    }

    /** The app's one model: screens do not own it. */
    override fun close() {}

    /** At app start, with the accounts the RN import wrote to. */
    internal fun start(imported: List<String>) {
        brought += imported - env.session.current.onDevice.orEmpty()
        scope.launch {
            env.prefs.putNames(CHECK, env.prefs.names(CHECK) + imported)
            val replaced = try {
                env.vault.accounts().filter { it.keysToCheck.isNotEmpty() }.map { it.username }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReports.quiet(e, "ownerKeys.accounts")
                emptyList()
            }
            unchecked += replaced
            (env.prefs.names(CHECK) + replaced).distinct().forEach { look(it, null) }
        }
    }

    /** Looks at [name]'s stored keys, with [read] when its authorities were just read. Any thread. */
    internal fun check(name: String, read: ChainAuthorities? = null) {
        scope.launch {
            // just signed in to: the session lists it in a moment
            if (name !in env.session.current.onDevice.orEmpty()) brought += name
            look(name, read)
        }
    }

    private suspend fun look(name: String, read: ChainAuthorities?) {
        // until it is settled the next start looks again
        env.prefs.putNames(CHECK, env.prefs.names(CHECK) + name)
        try {
            val stored = env.accounts.vaultAccount(name)
            if (stored?.keysToCheck.isNullOrEmpty()) unchecked -= name else unchecked += name
            if (stored == null) return settled(name)
            // the words of a question go by what is stored now, also when no node answers
            found.forEach {
                if (it.account != name) return@forEach
                it.kind = kindOf(it.publicKey, stored, it.wasReplaced, it.kind == OwnerKeyKind.SPARE)
                // its user opened the keys screen, where the keys are saved
                if (read != null) it.waitsAs = null
            }
            publish()
            val said = read ?: env.chain.authorities(name)
            // one node that names the owner keys is enough to see that there is nothing to ask, never to end a question or to drop a key
            if (said != null && said.owner.isNotEmpty() && stored.keysToCheck.isEmpty() && found.none { it.account == name } &&
                keysOn(said.owner, stored.privateKeys).isEmpty() && !mayBeReplaced(said)
            ) return settled(name)
            val authorities = confirmed(name)
            val owner = authorities.owner
            val roles = KeyRole.entries.flatMap(authorities::keysFor)
            val others = stored.keysToCheck.filter { PrivateKey.publicKeyOf(it) !in owner }
            val former = if (others.isEmpty() && !mayBeReplaced(authorities)) emptySet() else formerOwner(authorities)
            // what is stored after the nodes answered: nothing is asked about a key or an account that went meanwhile
            val now = env.accounts.settleChecked(
                name, useless = if (former == null) emptyList() else others.filter { PrivateKey.publicKeyOf(it).let { key -> key !in former && key !in roles } },
            ) { role, wif -> PrivateKey.publicKeyOf(wif).let { it != null && it !in owner && authorities.canSignAlone(role, it) } }
            // the stored keys changed: the session reads them again
            if (now != null && now.keysInUse != stored.keysInUse) env.session.start()
            // without an answer about the time before, what this run knew of it counts
            val replaced = keysOn(former ?: found.filter { it.account == name && it.wasReplaced }.map { it.publicKey }, now?.privateKeys.orEmpty())
            val spare = if (former == null) emptyList() else keysOn(roles, now?.keysToCheck.orEmpty())
            val keys = (keysOn(owner, now?.privateKeys.orEmpty()) + replaced + spare).distinct()
            if (former != null) unchecked -= name
            found.removeAll { it.account == name && it.publicKey !in keys }
            for (key in keys) {
                val kind = kindOf(key, now, isReplaced = key !in owner && key in replaced, isSpare = key !in owner && key !in replaced)
                val known = found.firstOrNull { it.account == name && it.publicKey == key }
                if (known != null) known.kind = kind
                else found += Found(nextId++, name, key, kind).apply {
                    later = restWaits && kind == OwnerKeyKind.FROM_RN
                    if (read == null && isPutOff(this)) waitsAs = kind
                }
            }
            if (former != null && found.none { it.account == name }) settled(name)
            publish()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // nothing is known, so nothing changes
            ErrorReports.quiet(e, "ownerKeys.check")
        }
    }

    /** The owner authority two nodes agree on. Neither a key nor an account on it says nothing about a stored key, the same as no answer. */
    private suspend fun confirmed(name: String): ChainAuthorities =
        env.chain.confirmedAuthorities(name)?.takeIf { it.owner.isNotEmpty() || it.ownerAccounts.isNotEmpty() } ?: throw UnconfirmedChainRead(name)

    /**
     * The keys that were [account]'s owner keys until lately; null when that is not known. One of them, with a request of the
     * account's recovery account, gives the account back to its user when somebody else replaced it. The chain takes it for
     * 30 days, and time is the chain's here: the phone's clock may be wrong.
     */
    private suspend fun formerOwner(account: ChainAuthorities): Set<String>? = try {
        val changed = ownerChangedAt(account)
        suspend fun isLongAgo(at: Long) = at == 0L || env.walletApi.chainGlobals().headTimeMillis?.let { it - at > RECOVERY_MILLIS } == true
        if (changed != null && isLongAgo(changed)) emptySet()
        // a change without the key it replaced: one of the two answers is wrong
        else env.chain.formerOwnerKeys(account.username).takeIf { changed == null || it.isNotEmpty() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ErrorReports.quiet(e, "ownerKeys.former")
        null
    }

    private fun ownerChangedAt(account: ChainAuthorities): Long? =
        account.lastOwnerUpdate?.let { runCatching { ChainTime.toEpochSeconds(it) * 1000 }.getOrNull() }

    /**
     * Whether the owner key may have been replaced in the last 30 days, without asking anybody. The phone's clock may be
     * wrong, so twice that long counts; [formerOwner] knows better.
     */
    private fun mayBeReplaced(account: ChainAuthorities): Boolean =
        ownerChangedAt(account)?.let { it != 0L && env.nowMillis() - it < 2 * RECOVERY_MILLIS } == true

    private fun keysOn(owner: Collection<String>, privateKeys: List<String>): List<String> =
        privateKeys.mapNotNull(PrivateKey::publicKeyOf).filter { it in owner }.distinct()

    private fun kindOf(publicKey: String, account: VaultAccount?, isReplaced: Boolean, isSpare: Boolean): OwnerKeyKind {
        val hasRole = keysOn(listOf(publicKey), account?.keysInUse.orEmpty()).isNotEmpty()
        return when {
            isReplaced -> if (hasRole) OwnerKeyKind.REPLACED_IN_USE else OwnerKeyKind.REPLACED
            isSpare -> OwnerKeyKind.SPARE
            hasRole && account?.authType?.loginMethod() == LoginMethod.KEY -> OwnerKeyKind.IN_USE
            !hasRole && account?.keptByRn == true -> OwnerKeyKind.FROM_RN
            else -> OwnerKeyKind.UNUSED
        }
    }

    /** Whether [account] holds its owner key: by the [owner] keys that a node just named, else by what this run found. */
    internal fun stored(account: VaultAccount, owner: List<String>): StoredOwnerKey = when {
        found.any { it.account == account.username && it.isOwnerKey } || keysOn(owner, account.privateKeys).isNotEmpty() -> StoredOwnerKey.STORED
        owner.isEmpty() && account.username in unchecked -> StoredOwnerKey.UNCHECKED
        else -> StoredOwnerKey.NONE
    }

    private fun settled(name: String) = env.prefs.putNames(CHECK, env.prefs.names(CHECK) - name)

    private fun asked(): Found? = found.firstOrNull { !it.later && it.waitsAs != it.kind }

    private fun publish() {
        val next = asked()
        val question = next?.let { OwnerKeyQuestion(it.id, it.account, it.kind) }
        if (question?.id == current.question?.id) return setState { it.copy(question = question, canRemove = next?.canRemove == true) }
        opening?.cancel()
        setState { OwnerKeyState(question = question, canRemove = next?.canRemove == true) }
    }

    /**
     * "Show key": after the PIN (or biometrics) with the lock on, with the lock off at once.
     */
    fun show() {
        val key = asked() ?: return
        if (current.shown != null || opening?.isActive == true) return
        setState { it.copy(isOpening = true, error = null) }
        opening = scope.launch {
            val error = try {
                reveal(key)
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppError.from(e, "ownerKeys.show").text
            }
            setState { it.copy(isOpening = false, error = error) }
        }
    }

    private suspend fun reveal(key: Found) {
        if (!env.appLock.verifyPin(whenOff = true)) return
        val wif = env.accounts.vaultAccount(key.account)?.privateKeys?.firstOrNull { PrivateKey.publicKeyOf(it) == key.publicKey } ?: return
        key.seen = true
        setState { it.copy(shown = KeyCopy(wif, sensitive = true), canRemove = key.canRemove) }
    }

    /**
     * The key leaves the screen, and so does whatever was asked over it; the question stays. Also when the app leaves the
     * front, on another account, on a screenshot or a recording, and when the question is not the prompt on screen
     * ([RootPromptsModel]: the app locks, a PIN pad or the keys screen opens).
     */
    fun hide() {
        opening?.cancel()
        setState { it.copy(shown = null, isOpening = false, copyAsks = false, removeAsks = false) }
    }

    /** The copy button: the warning first, the key comes from [confirmCopy]. */
    fun askCopy() = setState { it.copy(copyAsks = it.shown != null) }

    fun cancelCopy() = setState { it.copy(copyAsks = false) }

    /** The user accepted the warning: the key for the expiring clipboard. A copy removes nothing. */
    fun confirmCopy(): KeyCopy? {
        val key = current.shown.takeIf { current.copyAsks }
        cancelCopy()
        if (key != null) env.ui.toast(BackupKeysCopy.KEY_COPIED)
        return key
    }

    /** "I saved it, remove it": the last question first. */
    fun askRemove() = setState { it.copy(removeAsks = it.canRemove && !it.isRemoving, error = null) }

    fun cancelRemove() = setState { it.copy(removeAsks = false) }

    /**
     * Yes to the last question about [id]: two nodes are asked again, then the key goes from wherever it is stored by then.
     * Without their answer, or when the vault does not take the change, the key and its question stay.
     */
    fun confirmRemove(id: Long) {
        val key = asked()?.takeIf { it.id == id && current.removeAsks } ?: return
        setState { it.copy(removeAsks = false, isRemoving = true) }
        removing = scope.launch {
            val error = try {
                val owner = confirmed(key.account).owner
                withContext(NonCancellable) { remove(key, owner) }
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: UnconfirmedChainRead) {
                ErrorReports.quiet(e, "ownerKeys.confirm")
                L.native.ownerKey.notChecked
            } catch (e: Exception) {
                AppError.from(e, "ownerKeys.remove").text
            }
            if (current.question?.id == id) setState { it.copy(isRemoving = false, error = error) }
        }
    }

    private suspend fun remove(key: Found, owner: List<String>) {
        val inUse = env.accounts.vaultAccount(key.account)?.keysInUse.orEmpty()
        // the account got another owner key meanwhile: this one is an ordinary key by now, and stays where it signs
        val stays = key.publicKey !in owner && keysOn(listOf(key.publicKey), inUse).isNotEmpty()
        val roles = if (stays) emptySet() else env.accounts.removeKey(key.account, key.publicKey)
        gone(key)
        if (stays) env.ui.toast(L.native.ownerKey.stillUsed(account = key.account))
        if (roles.isEmpty()) return
        if (key.kind == OwnerKeyKind.IN_USE) env.accountNotices.ownerKeyRemoved(key.account)
        // the stored keys changed: the session reads them again
        env.session.start()
    }

    /** There is nothing left to ask about [key]. */
    private fun gone(key: Found) {
        found -= key
        if (found.none { it.account == key.account }) settled(key.account)
        publish()
    }

    /**
     * "Later", or the question [id] was closed without an answer: the key stays, also when the nodes are being asked already.
     * It counts for a week, also over the end of the app. For a key the RN app kept it counts for all of these: they are
     * asked about one after the other, but closed once.
     */
    fun later(id: Long) {
        val key = asked()?.takeIf { it.id == id } ?: return
        removing?.cancel()
        val fromRn = key.kind == OwnerKeyKind.FROM_RN
        if (fromRn) restWaits = true
        val all = if (fromRn) found.filter { it.kind == OwnerKeyKind.FROM_RN } else listOf(key)
        all.forEach { it.later = true }
        val lines = all.map(::line) + listOfNotNull(REST_FROM_RN.takeIf { fromRn })
        env.prefs.putNames(LATER, putOff().filter { it.substringBeforeLast('/') !in lines } + lines.map { "$it/${env.nowMillis()}" })
        publish()
    }

    /** A question in [LATER], before its time. The public key: an account can have several keys to ask about. */
    private fun line(key: Found) = "${key.account}/${key.kind.name}/${key.publicKey}"

    /** What was put off less than a week ago. A clock that was set back since ends it. */
    private fun putOff(): List<String> =
        env.prefs.names(LATER).filter { env.nowMillis() - (it.substringAfterLast('/').toLongOrNull() ?: 0) in 0 until LATER_MILLIS }

    private fun isPutOff(key: Found): Boolean = putOff().map { it.substringBeforeLast('/') }
        .any { it == line(key) || key.kind == OwnerKeyKind.FROM_RN && it == REST_FROM_RN }

    /** Drops what was put off about the accounts that [of] names; without a name it is [REST_FROM_RN]. */
    private fun forgetLater(of: (String) -> Boolean) {
        val lines = env.prefs.names(LATER)
        val kept = lines.filterNot { of(it.substringBefore('/')) }
        if (kept.size < lines.size) env.prefs.putNames(LATER, kept)
    }

    /**
     * What a question before signing out [names] says: its own [text], and that keys go too which nobody said are saved:
     * the owner keys, the account's other keys out of use, then the keys that may be an owner key. Null: nothing.
     */
    fun logoutMessage(text: String?, names: List<String>): String? = message(text, names, L.native.ownerKey::logout)

    /** The same of a wipe, which takes every account. It comes when the PIN is not known, so it does not say "save it first". */
    internal fun wipeMessage(text: String): String =
        message(text, found.map { it.account } + unchecked, L.native.ownerKey::wipe) ?: text

    private fun message(text: String?, names: List<String>, ownerKeys: (Int, String) -> String): String? {
        fun with(isSpare: Boolean) = found.filter { (it.kind == OwnerKeyKind.SPARE) == isSpare }.map { it.account }.distinct().filter { it in names }
        val owner = with(isSpare = false)
        val maybe = names.filter { it in unchecked && it !in owner }
        fun said(accounts: List<String>, sentence: (Int, String) -> String) =
            if (accounts.isEmpty()) null else sentence(accounts.size, CopyLists.and(accounts.map { "@$it" }))
        val warnings = listOfNotNull(said(owner, ownerKeys), said(with(isSpare = true), L.native.ownerKey::logoutSpare), said(maybe, L.native.ownerKey::logoutUnchecked))
        return (listOfNotNull(text) + warnings).joinToString("\n\n").ifEmpty { null }
    }

    /**
     * A question before signing out [names] was called off: a key it named ([logoutMessage]) can be saved now, so what was
     * put off is asked again, and what nobody could check is looked at again. True: the question is open.
     */
    fun askAgain(names: List<String>): Boolean {
        forgetLater { it.isEmpty() || it in names }
        found.forEach {
            if (it.account in names) {
                it.later = false
                it.waitsAs = null
            }
        }
        names.filter { it in unchecked }.forEach {
            restWaits = false
            check(it)
        }
        publish()
        return current.question?.account in names
    }

    companion object {
        /** Accounts whose stored keys are looked at again at the next start: not read yet, or asked about and not answered. */
        const val CHECK = "accounts.ownerKeyCheck"

        /** The questions put off, `account/kind/public key/time` each ([line]): no key, and gone with the account. */
        const val LATER = "accounts.ownerKeyLater"

        /** In [LATER]: the keys the RN app kept that are only found later. */
        private val REST_FROM_RN = "/${OwnerKeyKind.FROM_RN.name}/"
        private const val LATER_MILLIS = 7L * 24 * 60 * 60 * 1000

        /** HIVE_OWNER_AUTH_RECOVERY_PERIOD. */
        private const val RECOVERY_MILLIS = 30L * 24 * 60 * 60 * 1000
    }
}
