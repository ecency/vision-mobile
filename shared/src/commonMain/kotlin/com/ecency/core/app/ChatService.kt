package com.ecency.core.app

import com.ecency.core.api.chat.ChatApi
import com.ecency.core.api.chat.ChatApiException
import com.ecency.core.api.chat.ChatBootstrap
import com.ecency.core.api.chat.ChatChannel
import com.ecency.core.api.chat.ChatUser
import com.ecency.core.api.chat.DmPrivacy
import com.ecency.core.auth.AuthException
import com.ecency.core.l10n.L
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException

/** A group renamed on this device or live: [name] is empty when the name was removed. */
data class ChatRename(val channelId: String, val name: String, val atMillis: Long)

/** A conversation [owner] read in this app (an open conversation told the server it was viewed), at [atMillis]. */
data class ChatViewed(val channelId: String, val owner: String, val atMillis: Long)

/** [owner]'s channel list as read by a request that started at [startedAt] ([ChatService.fetchChannels]). */
internal class ChatChannelsFetched(val owner: String, val channels: List<ChatChannel>, val startedAt: Long)

/** What the list knew about a channel when it opened it (RN's navigation params), kept in memory only. */
internal class ChatHint(val channel: ChatChannel?, val title: String, val users: Map<String, ChatUser>)

/**
 * The chat session of each signed-in account and the chat badge (RN mattermost.ts bootstrap, chatApi.ts token,
 * applicationContainer `_refreshUnreadChats`). One per app.
 *
 * Bootstrap: `POST /api/mattermost/bootstrap` with the account's Ecency access token (renewed once when the server
 * refuses it); one request at a time per account. A screen that opens or connects reuses an answer for 30 s; a call
 * ([call]) uses the one there is, however old (RN keeps one per open conversation), until the server refuses it with
 * 401: then it bootstraps again once. A logout or wipe voids every answer still on the way, so a chat token never
 * outlives its account. Tokens are kept in memory only and passed per call ([ChatApi]).
 *
 * Badge: read when the account is loaded or unlocked, on foreground, after a channel was read; nothing is asked
 * while signed out, offline or while the lock hides content. A failed read keeps the last count. The badge and the
 * chat list read the same channel list ([fetchChannels]), so the count is always the sum of the rows.
 */
class ChatService internal constructor(private val env: AppEnvironment) {
    /** RN chatApi on `ECENCY_BACKEND_API` ([AppEnvironment.chatHost]). */
    val api: ChatApi by lazy { ChatApi(env.auth.http, env.chatHost, parseOn = env.dispatchers.render) }

    private class Cached(val session: ChatBootstrap, val expiresAt: Long)

    private val cache = mutableMapOf<String, Cached>()
    private val inFlight = mutableMapOf<String, Deferred<ChatBootstrap>>()

    /** Bumped by [forget]: an answer that comes back after it is never cached nor used. */
    private var epoch = 0
    private val accountEpochs = mutableMapOf<String, Int>()

    private val renames = mutableMapOf<String, ChatRename>()
    private val renameEvents = MutableSharedFlow<ChatRename>(extraBufferCapacity = 16)

    /** Every rename made here or seen live; the list and an open conversation follow it. */
    val renamed: SharedFlow<ChatRename> = renameEvents.asSharedFlow()

    private val viewedEvents = MutableSharedFlow<ChatViewed>(extraBufferCapacity = 16)

    /** Every conversation read in an open thread; the list clears its unread count without asking again. */
    val viewed: SharedFlow<ChatViewed> = viewedEvents.asSharedFlow()

    internal fun markedViewed(channelId: String, owner: String) {
        owedReads.remove(owner to channelId)
        viewedEvents.tryEmit(ChatViewed(channelId, owner, env.nowMillis()))
    }

    private val fetchedEvents = MutableSharedFlow<ChatChannelsFetched>(extraBufferCapacity = 4)

    /** Every channel list read for an account ([fetchChannels]); the chat list of that account takes it as its rows. */
    internal val fetched: SharedFlow<ChatChannelsFetched> = fetchedEvents.asSharedFlow()

    /** The badge for [owner]'s [channels] as the list shows them (the list's own changes since the fetch applied). */
    internal fun listShown(owner: String, channels: List<ChatChannel>) {
        if (env.session.current.username == owner && badgeAccount == owner) env.badges.setChats(badgeCount(channels))
    }

    private fun badgeCount(channels: List<ChatChannel>): Int = ChatUnread.globalTotal(channels).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    internal val hints = LinkedHashMap<String, ChatHint>()

    /** DM safety notices closed in this run of the app (RN keeps them per screen). */
    private val dismissedWarnings = mutableSetOf<String>()

    /**
     * Channel id to the accounts whose screens put something in [hints], [renames] or [dismissedWarnings] for it
     * ("" when no account was signed in): [forget] drops what the departing accounts saw and keeps the rest.
     */
    private val seenBy = mutableMapOf<String, MutableSet<String>>()

    private fun seen(channelId: String, owner: String?) {
        seenBy.getOrPut(channelId) { mutableSetOf() } += owner ?: ""
    }

    private var started = false
    private var active = false
    private var badgeJob: Job? = null
    private var badgeAccount: String? = null

    /** Bootstraps made so far (tests). */
    var bootstraps = 0
        private set

    // ---- session ----

    private fun key(username: String) = epoch to (accountEpochs[username] ?: 0)

    /**
     * RN bootstrapMattermostSession for [username]: the cached session while it is fresh (30 s), the one on its
     * way, or a new one. [fresh] skips the cache (a 401 from a call). Main thread.
     */
    @Throws(Exception::class)
    suspend fun session(username: String, fresh: Boolean = false): ChatBootstrap = withContext(env.dispatchers.main) {
        val now = env.nowMillis()
        if (!fresh) cache[username]?.takeIf { it.expiresAt > now }?.let { return@withContext it.session }
        if (fresh) cache.remove(username)
        val started = key(username)
        inFlight[username]?.let { joined ->
            val result = joined.await()
            // the same check as below: a bootstrap the account's logout voided is not handed to a waiter either
            if (key(username) != started) throw AuthException.NotSignedIn()
            return@withContext result
        }
        val job = env.background.async(start = CoroutineStart.LAZY) { bootstrap(username) }
        inFlight[username] = job
        job.start()
        try {
            val result = job.await()
            // the account left (logout, wipe) while this was on the way: the token is not kept nor handed out
            if (key(username) != started) throw AuthException.NotSignedIn()
            cache[username] = Cached(result, env.nowMillis() + CACHE_MILLIS)
            result
        } finally {
            if (inFlight[username] === job) inFlight.remove(username)
        }
    }

    private suspend fun bootstrap(username: String): ChatBootstrap {
        bootstraps++
        val access = env.accounts.code(username) ?: throw ChatApiException(401, MISSING_TOKEN)
        return try {
            api.bootstrap(access, env.accounts.refreshToken(username), username)
        } catch (e: ChatApiException) {
            if (e.status != 401) throw e
            // the access token expired: renewed once (RN fails here and the user logs in again)
            val renewed = env.sessionRenewals.renew(username) ?: throw e
            api.bootstrap(renewed, env.accounts.refreshToken(username), username)
        }
    }

    /**
     * Runs [block] with the chat session [username] has, whatever its age, so no action waits for a sign-in that is not
     * needed. A 401 bootstraps again, once for all calls that had the refused session, and runs it once more.
     */
    @Throws(Exception::class)
    suspend fun <T> call(username: String, block: suspend (ChatBootstrap) -> T): T {
        val s = kept(username) ?: session(username)
        return try {
            block(s)
        } catch (e: ChatApiException) {
            if (e.status != 401) throw e
            block(kept(username)?.takeIf { it !== s } ?: session(username, fresh = true))
        }
    }

    /** The session [username] has, whatever its age; null when there is none. */
    internal suspend fun kept(username: String): ChatBootstrap? = withContext(env.dispatchers.main) { cache[username]?.session }

    /**
     * Accounts left the device ([AppEnvironment.accountsLeft]; null: all of them): their sessions, cached or on the
     * way, are gone for good. RN clears the shared token and the bootstrap cache on logout.
     */
    internal fun forget(usernames: List<String>?) {
        if (usernames == null) {
            epoch++
            cache.clear()
            inFlight.clear()
            typed.clear()
            owedReads.clear()
        } else {
            for (u in usernames) {
                accountEpochs[u] = (accountEpochs[u] ?: 0) + 1
                cache.remove(u)
                inFlight.remove(u)
                typed.keys.removeAll { it.first == u }
                owedReads.keys.removeAll { it.first == u }
            }
        }
        // channel titles, DM partners, renames and closed notices are kept by channel id: whatever a departed account
        // saw goes with it, also where an account that stays saw it too (that one reads it again with its next list).
        // What only the accounts that stay saw is kept.
        val gone = if (usernames == null) seenBy.keys.toSet() else seenBy.filterValues { owners -> owners.any { it in usernames || it == "" } }.keys
        for (id in gone) {
            hints.remove(id)
            dismissedWarnings.remove(id)
            renames.remove(id)
            seenBy.remove(id)
        }
    }

    // ---- what was typed ----

    /** What was typed and not sent, by account and channel: in memory only. */
    private val typed = mutableMapOf<Pair<String, String>, ChatTyped>()

    /** [username]'s time on this device: another one after they left ([forget]). */
    internal fun visit(username: String): Any = key(username)

    internal fun typed(username: String, channelId: String): ChatTyped? = typed[username to channelId]

    /** What a conversation's composer holds now (null: nothing). Not kept for an account that left since [visit]. */
    internal fun keepTyped(username: String, visit: Any?, channelId: String, what: ChatTyped?) {
        if (visit != key(username)) return
        if (what == null) typed.remove(username to channelId) else typed[username to channelId] = what
    }

    // ---- read ----

    /** What was read and could not be marked as read, by account and channel, with the time of the newest message read: in memory only. */
    private val owedReads = mutableMapOf<Pair<String, String>, Long>()

    /** [channelId] was read up to the message of [until] and the chat did not take it: told again with the next list of channels. Not for an account that left since [visit]. */
    internal fun oweRead(username: String, visit: Any?, channelId: String, until: Long) {
        if (visit != key(username)) return
        val owed = username to channelId
        owedReads[owed] = maxOf(until, owedReads[owed] ?: 0)
    }

    /**
     * The chat answers [username] again, with its [channels]: what is owed is marked as read now. A mark counts for the
     * whole conversation, so one with a message newer than those read stays unread.
     */
    private fun sendOwedReads(username: String, channels: List<ChatChannel>) {
        val owed = owedReads.filterKeys { it.first == username }
        if (owed.isEmpty()) return
        owedReads -= owed.keys
        val visit = key(username)
        env.background.launch {
            var taken = false
            for ((where, until) in owed) {
                val channel = channels.firstOrNull { it.id == where.second } ?: continue
                if (channel.lastPostAt > until) continue
                try {
                    call(username) { api.markViewed(it.token, channel.id) }
                    markedViewed(channel.id, username)
                    taken = true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    ErrorReports.quiet(e, "chats.markRead")
                    oweRead(username, visit, channel.id, until)
                }
            }
            if (taken) refreshUnread()
        }
    }

    // ---- badge ----

    /** Call once at app start (after the session and the lock start); safe to call again. */
    fun start() {
        if (started) return
        started = true
        env.background.launch {
            combine(env.session.state, env.appLock.state, env.connectivity.state) { s, l, c -> listOf(s.isLoading, s.username, l.hidesContent, c.online) }
                .distinctUntilChanged()
                .collect { sync() }
        }
    }

    private fun sync() {
        val session = env.session.current
        if (session.isLoading) return
        val user = session.username
        if (user != badgeAccount) {
            badgeAccount = user
            badgeJob?.cancel()
            env.badges.setChats(0)
            active = false
        }
        val nowActive = user != null && !env.appLock.current.hidesContent && env.connectivity.current.online
        val became = nowActive && !active
        active = nowActive
        if (became) refreshUnread()
    }

    /** The app came to the foreground (RN `_handleAppStateChange`). */
    fun onForeground() {
        sync()
        refreshUnread()
    }

    /** RN `_refreshUnreadChats`: the badge from every channel's unread count. */
    fun refreshUnread() {
        val user = env.session.current.username ?: return
        if (!active) return
        badgeJob?.cancel()
        badgeJob = env.background.launch {
            try {
                fetchChannels(user)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReports.quiet(e, "chats.unread")
                // the last count stays
            }
        }
    }

    /**
     * [username]'s channels (`GET /channels`), with the renames made since the request started. Every read of the list
     * goes through here: the badge takes its count and the chat list ([fetched]) its rows from the same answer, so the
     * two never disagree (tester report: an unread count on the tab that no row showed).
     */
    @Throws(Exception::class)
    internal suspend fun fetchChannels(username: String): List<ChatChannel> = fetchChannelsAnswer(username).channels

    /** [fetchChannels] as the event [fetched] carries: a caller that applies it itself knows the event when it comes. */
    @Throws(Exception::class)
    internal suspend fun fetchChannelsAnswer(username: String): ChatChannelsFetched {
        val started = env.nowMillis()
        val answer = call(username) { api.channels(it.token) }
        return withContext(env.dispatchers.main) {
            val list = withNewerRenames(answer, started)
            if (env.session.current.username == username && badgeAccount == username) env.badges.setChats(badgeCount(list))
            sendOwedReads(username, list)
            ChatChannelsFetched(username, list, started).also { fetchedEvents.tryEmit(it) }
        }
    }

    // ---- renames, hints ----

    /** A group got [name] (here or live): remembered with the time, so a list fetch started before it keeps it. */
    /** [owner] is the account the rename was made or seen for, taken when its request started. */
    internal fun rememberRename(channelId: String, name: String, owner: String?) {
        val r = ChatRename(channelId, name, env.nowMillis())
        renames[channelId] = r
        seen(channelId, owner)
        renameEvents.tryEmit(r)
    }

    /** RN `_withNewerRenames`: [channels] with the renames made since [fetchStartedAt]. */
    internal fun withNewerRenames(channels: List<ChatChannel>, fetchStartedAt: Long): List<ChatChannel> {
        if (renames.isEmpty()) return channels
        return channels.map { c ->
            val r = renames[c.id]
            if (r != null && r.atMillis >= fetchStartedAt) c.copy(groupName = r.name.ifEmpty { null }) else c
        }
    }

    /** [owner] is the account whose list or request produced [hint], taken when it started (not at write time). */
    internal fun hint(channelId: String, hint: ChatHint, owner: String?) {
        hints.remove(channelId)
        hints[channelId] = hint
        seen(channelId, owner)
        while (hints.size > MAX_HINTS) hints.remove(hints.keys.first())
    }

    /** The DM safety notice of [channelId] was closed (kept for this run of the app). */
    internal fun dismissWarning(channelId: String, owner: String?) {
        dismissedWarnings += channelId
        seen(channelId, owner)
    }

    internal fun warningDismissed(channelId: String): Boolean = channelId in dismissedWarnings

    // ---- entry points ----

    /**
     * RN profile / quick profile "Message": the direct message with [username] (a Hive name). Returns the channel
     * id; throws when the account is not on chat ("User has not joined chats").
     */
    @Throws(Exception::class)
    suspend fun openDirect(username: String): String {
        val me = withContext(env.dispatchers.main) { env.session.current.username } ?: throw AuthException.NotSignedIn()
        val channel = call(me) { api.direct(it.token, username) }
        val id = channel?.id ?: throw ChatApiException(404, DM_ERROR)
        withContext(env.dispatchers.main) { hint(id, ChatHint(channel, username, emptyMap()), owner = me) }
        return id
    }

    /** The settings row "Chat Privacy". */
    fun privacyModel(): ChatPrivacyModel = ChatPrivacyModel(env)

    /** The chat list (Chats tab); the tab owns it. */
    fun chatsModel(): ChatsModel = ChatsModel(env)

    /** The choice of who may write that is being saved, by account: Settings closed and opened again meanwhile shows it. */
    internal val privacySaves = mutableMapOf<String, PrivacySave>()

    /** [value] on its way to the chat; [saved] is what the chat has after it, null when it did not go through. */
    internal class PrivacySave(val value: DmPrivacy) {
        val saved = CompletableDeferred<DmPrivacy?>()
    }

    /** RN chatNewGroupSheet. */
    fun newGroupModel(): ChatNewGroupModel = ChatNewGroupModel(env)

    /** RN chatRenameGroupSheet for [channelId] (its owner only). */
    fun renameModel(channelId: String, currentName: String): ChatRenameModel = ChatRenameModel(env, channelId, currentName)

    /** One conversation; its screen owns it. */
    fun threadModel(channelId: String, type: String): ChatThreadModel = ChatThreadModel(env, channelId, type)

    companion object {
        /** RN BOOTSTRAP_CACHE_TTL_MS. */
        const val CACHE_MILLIS = 30_000L
        const val MAX_HINTS = 50
        val MISSING_TOKEN: String get() = L.native.chatService.missingToken
        val DM_ERROR: String get() = L.native.chatService.dmError
    }
}

data class ChatPrivacyState(
    val account: String? = null,
    val value: DmPrivacy = DmPrivacy.ALL,
    /** [value] is the account's choice; before that it is only what the chat takes without one, and is not shown. */
    val loaded: Boolean = false,
    /** The choice could not be read: Retry ([ChatPrivacyModel.start]). */
    val failed: Boolean = false,
    val saving: Boolean = false,
)

/**
 * RN settings "Chat Privacy" (`settings.dm-privacy`): who may send the signed-in account direct messages. Read when
 * the settings screen shows; a change is sent at once with RN's toasts. Signed out it shows nothing. What could not be
 * read is not guessed (RN shows "Everyone" then): the row has no value until it was.
 */
class ChatPrivacyModel internal constructor(private val env: AppEnvironment) : StateModel<ChatPrivacyState>(ChatPrivacyState(), env.dispatchers) {
    private var job: Job? = null

    /** The screen shows, or Retry: the account's setting (RN getMattermostDmPrivacy). One read before stays when it cannot be read again. */
    fun start() {
        val user = env.session.current.username
        if (user != current.account) setState { ChatPrivacyState(account = user) }
        if (user == null || current.saving) return
        job?.cancel()
        val save = env.chat.privacySaves[user]
        if (save != null) return follow(user, save)
        setState { it.copy(failed = false) }
        job = scope.launch {
            try {
                val value = env.chat.call(user) { env.chat.api.dmPrivacy(it.token) }
                if (current.account == user) setState { it.copy(value = value, loaded = true) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReports.quiet(e, "chatPrivacy.load")
                if (current.account == user) setState { it.copy(failed = !it.loaded) }
            }
        }
    }

    /** The account's choice is being saved since these settings were open before: it shows, then what came of it. */
    private fun follow(user: String, save: ChatService.PrivacySave) {
        setState { it.copy(value = save.value, loaded = true, failed = false, saving = true) }
        job = scope.launch {
            val saved = save.saved.await()
            if (current.account != user) return@launch
            setState { it.copy(value = saved ?: it.value, loaded = saved != null, saving = false) }
            // it did not go through: what was there before is read
            if (saved == null) start()
        }
    }

    /** RN DM_PRIVACY: `PUT /me/dm-privacy`, "DM privacy settings updated successfully" or "Failed to update DM privacy settings". */
    fun select(privacy: DmPrivacy) {
        val user = current.account ?: return
        // nothing to choose before it was read; one save at a time
        if (!current.loaded || current.saving) return
        // a read on its way says what was there before this choice
        job?.cancel()
        env.chat.privacySaves[user]?.let { return follow(user, it) }
        setState { it.copy(saving = true, failed = false) }
        val save = ChatService.PrivacySave(privacy)
        env.chat.privacySaves[user] = save
        finish(env) {
            try {
                val saved = env.chat.call(user) { env.chat.api.setDmPrivacy(it.token, privacy) }
                save.saved.complete(saved)
                if (current.account == user) setState { it.copy(value = saved, saving = false, loaded = true) }
                if (env.session.current.username == user) env.ui.toast(UPDATED)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReports.handled(e, "chatPrivacy.save")
                if (current.account == user) setState { it.copy(saving = false) }
                if (env.session.current.username == user) env.ui.toast(FAILED)
            } finally {
                env.chat.privacySaves -= user
                save.saved.complete(null)
            }
        }
    }

    companion object {
        val TITLE: String get() = L.settings.dmPrivacy.title
        val UPDATED: String get() = L.settings.dmPrivacyUpdated
        val FAILED: String get() = L.settings.dmPrivacyFailed
    }
}
