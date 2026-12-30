package com.ecency.core.app

import com.ecency.core.api.EcencyHttpException
import com.ecency.core.api.chat.ChatApiException
import com.ecency.core.api.chat.ChatBootstrap
import com.ecency.core.api.chat.ChatPost
import com.ecency.core.api.chat.ChatPostsPage
import com.ecency.core.api.chat.ChatReaction
import com.ecency.core.api.chat.ChatUser
import com.ecency.core.api.chat.firstText
import com.ecency.core.api.ecency.ImageSigningUnavailable
import com.ecency.core.api.ecency.ImageUploader
import com.ecency.core.api.model.Post
import com.ecency.core.api.model.PostKey
import com.ecency.core.api.search.PostUrlParser
import com.ecency.core.l10n.Bidi
import com.ecency.core.l10n.L
import com.ecency.core.render.ImageProxy
import com.ecency.core.render.blocks.LinkTarget
import com.ecency.core.render.blocks.SafeTarget
import com.ecency.core.render.url.WebUrl
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random

/** The quoted message above a reply or in the composer (RN ReplyPreview): author and up to 100 characters. */
/** [username]: the quoted author's name as the chat has it, null when unknown (then [author] shows "Unknown user"). [rootId]: the message a reply to it is sent under. */
data class ChatQuote(val postId: String, val username: String?, val text: String, val rootId: String = postId) {
    /** The name to show, in the current language when unknown. Never sent: the chat gets [username]. */
    val author: String get() = username ?: L.chats.anonymous
}

/** A link card: from the message's `link_*` props, or a Hive post found in the text (title fetched). */
data class ChatLinkCard(val url: String, val title: String, val summary: String, val image: String?, val post: PostKey? = null) {
    /** What a tap opens: the post the card shows, in the app (whichever frontend the link was on), else the link. */
    val openUrl: String get() = post?.let { "https://ecency.com/@${it.author}/${it.permlink}" } ?: url

    private val host: String? by lazy {
        WebUrl.parse(url)?.takeIf { it.scheme == "https" || it.scheme == "http" }?.hostname?.removePrefix("www.")?.uppercase()
    }

    /**
     * The card's first line, where it goes (RN LinkPreview): the site of its address in capitals, or that it is a Hive
     * post when the app read that post ([post]).
     */
    val site: String get() = if (post != null) L.native.chatThread.hivePost else host ?: L.native.chatThread.link
}

/** One row of a conversation (newest first, as RN's inverted list). */
sealed interface ChatItem {
    /**
     * The row's id. Exported to Swift as `rowId`: a protocol property `id` of another type would make the Objective-C
     * export rename the `id` of UiMessage, which the app's Swift code reads.
     */
    @OptIn(kotlin.experimental.ExperimentalObjCName::class)
    @kotlin.native.ObjCName("rowId")
    val id: String
    val timestamp: Long
}

data class ChatMessageItem(
    override val id: String,
    val post: ChatPost,
    val own: Boolean,
    /** The author's name as the chat has it; null when unknown ([author] then shows "Unknown user"). */
    val authorName: String?,
    /** The author's account for the avatar and the quick profile; null when not a valid Hive name. */
    val authorAccount: String?,
    /** Posted by one of Ecency's own accounts (web isOfficialPostAuthor): the name carries the official badge. */
    val authorOfficial: Boolean = false,
    /** The text as blocks (#3468); empty for a message that is only images. */
    val blocks: List<ChatBlock>,
    /** Image urls of the message, through the image proxy, each once: what the gallery shows. */
    val images: List<String>,
    /** The first few of [images] at the size a bubble needs: what it draws. The last one stands for [moreImages] too. */
    val shownImages: List<String>,
    val quote: ChatQuote?,
    val card: ChatLinkCard?,
    val reactions: List<ReactionPill>,
    /** RN: "Edited" before the time when the message was edited. */
    val edited: Boolean,
    val time: String,
    override val timestamp: Long,
) : ChatItem {
    /** The name to show, in the current language when unknown. */
    val author: String get() = authorName ?: L.chats.anonymous

    /** The text as one run of spans ([ChatText.flatten], once per item): what a screen reader reads, and the links in it. */
    val spans: List<ChatSpan> = ChatText.flatten(blocks)

    /** How many pictures only the gallery shows. */
    val moreImages: Int get() = images.size - shownImages.size

    companion object {
        /** Pictures drawn in one bubble: each is loaded and kept in memory while the message is on screen. */
        const val MAX_SHOWN_IMAGES = 4

        /** The width a bubble's picture is asked for, in pixels: a 16:9 one still fills the 220 x 160 box at 3.5 pixels a point. */
        const val SHOWN_IMAGE_WIDTH = 1024
    }
}

/** "@name joined 2 hours ago" (RN SystemMessageItem); [account] opens the quick profile. */
data class ChatJoinItem(override val id: String, val name: String?, val account: String?, val text: String, override val timestamp: Long) : ChatItem

/** "N people joined", expandable (RN GroupedSystemMessages). */
data class ChatJoinGroupItem(override val id: String, val entries: List<ChatJoinItem>, override val timestamp: Long) : ChatItem {
    val text: String get() = L.native.plurals.chats.peopleJoined(count = entries.size)
}

/** A group rename notice (RN GroupRenameNotice), plain text. */
data class ChatNoticeItem(override val id: String, val text: String, override val timestamp: Long) : ChatItem

/** A mention suggestion (RN MentionSuggestions): `@name` and a display name when different. */
data class ChatMention(val user: ChatUser, val name: String, val displayName: String?)

/** A channel-wide mention suggestion (web CHANNEL_WIDE_MENTIONS): `@here` notifies who is around, the others everyone. */
data class ChatWideMention(val name: String) {
    val label: String get() = "@$name"
    val description: String get() = if (name == HERE) L.native.chatThread.mentionHereDescription else L.native.chatThread.mentionAllDescription

    companion object {
        private const val HERE = "here"

        /** Web's order. */
        val ALL: List<ChatWideMention> = listOf(HERE, "channel", "all", "everyone").map(::ChatWideMention)

        /** Web: those that start with [query] (any case); none without a query of at least one character. */
        fun matching(query: String?): List<ChatWideMention> {
            val q = query?.lowercase()?.takeIf { it.isNotEmpty() } ?: return emptyList()
            return ALL.filter { it.name.startsWith(q) }
        }
    }
}

/** A member in the members sheet (RN OnlineUsersModal). */
data class ChatMemberRow(val userId: String, val username: String, val displayName: String, val online: Boolean, val account: String?)

/** What the message options sheet offers (RN ChatOptionsSheet), in its order. */
enum class ChatMessageAction(private val labelText: () -> String, val destructive: Boolean = false) {
    REPLY({ L.chats.reply }), COPY({ L.chats.copy }), SHARE({ L.chats.share }), TRANSLATE({ L.chats.translate }), EDIT({ L.chats.editMessage }), PIN({ L.chats.pin }), UNPIN({ L.chats.unpin }),
    REMOVE({ L.chats.remove }, destructive = true),
    ;

    val label: String get() = labelText()
}

/** A conversation the reader is not in and did not open from their own list: asked whether to join, joining, or one they cannot join. */
enum class ChatJoin { ASK, JOINING, REFUSED }

data class ChatThreadState(
    val account: String? = null,
    val channelId: String = "",
    val type: String = "",
    val title: String = "",
    /** A direct message with one of Ecency's own accounts: the header shows the official badge. */
    val official: Boolean = false,
    val memberCount: Int = 0,
    val pinnedCount: Int = 0,
    val groupOwner: Boolean = false,
    val groupName: String = "",
    val items: List<ChatItem> = emptyList(),
    val isLoading: Boolean = false,
    val isRefreshing: Boolean = false,
    val loaded: Boolean = false,
    val hasMore: Boolean = true,
    /** Why the first page, the last refresh or a join failed; over messages it is [refreshError]. */
    val error: String? = null,
    /** Why the page before the oldest message shown did not load: it stands there, with Retry ([ChatThreadModel.retryOlder]). */
    val olderError: String? = null,
    /** The reader is not in this channel ([joinNotice]): nothing of it is shown, written or marked as read before they [ChatThreadModel.join]. */
    val join: ChatJoin? = null,
    /** The item that carries "New messages" above it. */
    val unreadItemId: String? = null,
    /** An item to scroll to once (the first unread, a pinned message); the UI calls [ChatThreadModel.consumeScroll]. */
    val scrollTo: String? = null,
    /** The message a tapped quote led to, marked for a moment ([ChatThreadModel.openQuote]). */
    val highlightId: String? = null,
    val text: String = "",
    /** Bumped when the model replaced [text] (a mention, a sent message): UIs that keep their own field copy it. */
    val textVersion: Int = 0,
    val editingId: String? = null,
    val replyTo: ChatQuote? = null,
    val preview: ChatLinkCard? = null,
    val fetchingPreview: Boolean = false,
    val mentions: List<ChatMention> = emptyList(),
    val sending: Boolean = false,
    /**
     * Bumped once for every send or edit the server took. The send button's tick and success haptic follow it, not
     * [sending] (a failed send and the 30 s bound also end [sending]) nor [error] (that is the thread load's error).
     */
    val sentVersion: Int = 0,
    val uploading: Boolean = false,
    val typing: String? = null,
    val ban: ChatBanInfo? = null,
    val banText: String? = null,
    val showDmWarning: Boolean = false,
    /** The server says the viewer moderates this channel's community (Remove anyone's message, Pin). */
    val canModerate: Boolean = false,
    /** The server says the viewer may notify the whole channel (a moderator, anyone in a direct message). */
    val canMentionEveryone: Boolean = false,
    /** Channel-wide mentions matching the `@` query, offered when [canMentionEveryone]. */
    val wideMentions: List<ChatWideMention> = emptyList(),
    /**
     * The `@` query matches a channel-wide mention the viewer may not use: say they are for moderators (web). Only in
     * an open (community) channel, once the server has said what the viewer may do.
     */
    val wideMentionsLimited: Boolean = false,
    val viewerId: String? = null,
    val connected: Boolean = false,
    /** An alert to show once (an image the account cannot sign); the UI calls [ChatThreadModel.clearAlert]. */
    val alert: String? = null,
) {
    /** The messages on screen could not be read again: a line above them says so, with Retry ([ChatThreadModel.refresh]). */
    val refreshError: String? get() = error.takeIf { items.isNotEmpty() }

    val isDirect: Boolean get() = type == "D"
    val isGroup: Boolean get() = type == "G"
    val canPin: Boolean get() = isDirect || canModerate
    val canSend: Boolean get() = text.isNotBlank() && !sending && !uploading

    /** What stands in place of the messages and the composer while [join] is set (web ChannelJoinPrompt). */
    val joinNotice: String?
        get() = when (join) {
            null -> null
            ChatJoin.REFUSED -> L.native.chatThread.joinNoAccess
            else -> L.native.chatThread.joinRequired
        }
}

/** What a send took from the composer: on success those parts go, unless the user has replaced them since. */
internal class ChatSent(val message: String, val editing: String?, val replyTo: String?, val previewUrl: String?, val mentions: List<ChatMention>) {
    /** [text] is still what was sent, or nothing. */
    fun hasAllOf(text: String): Boolean = text.trim().let { it.isEmpty() || ChatEmoji.emojify(it) == message }
}

/**
 * A create that is not known to be in the chat ([ChatThreadModel.wentIn]). One whose answer was [lost] stays, as it may
 * be in: a page that has it says so ([isIt]). It goes when the chat refused it, and for a new message with the same
 * words. [after]: [ChatThreadModel.saidAfter] as it was first sent. [again]: a try before this one may have brought it in.
 */
internal class ChatFlight(val gen: Int, val captured: ChatSent, val root: String, val after: Long, val again: Boolean) {
    var lost = false

    fun isIt(p: ChatPost, viewer: String?): Boolean =
        p.timestamp > after && p.userId == viewer && p.rootId == root && p.message == captured.message
}

/**
 * What a conversation's composer holds, kept beside its screen ([ChatService.typed]). [pending]: the message it went out
 * as, by pending post id, while nobody knows whether that is in the chat.
 */
internal class ChatTyped(val text: String, val editingId: String?, val replyTo: ChatQuote?, val pending: Pair<String, ChatFlight>? = null) {
    val isEmpty: Boolean get() = text.isEmpty() && editingId == null && replyTo == null
}

/**
 * One conversation (RN chatThreadContainer): paging back through the history, the unread marker and read state,
 * live events over the websocket while the screen is active, sending, editing, replying, reactions, pins,
 * mentions, link cards, image attachments, the DM safety notice and the posting-ban notice.
 *
 * The model belongs to the account signed in when it was made: an account change stops everything it does.
 * [setActive] follows the screen (on screen, app in front, not locked): only then is the websocket connected.
 */
class ChatThreadModel internal constructor(
    private val env: AppEnvironment,
    val channelId: String,
    type: String,
) : StateModel<ChatThreadState>(ChatThreadState(channelId = channelId, type = type), env.dispatchers) {
    private val owner: String? = env.session.current.username
    private val visit: Any? = owner?.let { env.chat.visit(it) }

    /** What this screen last kept or found kept ([keep], [takeKept]). */
    private var kept: ChatTyped? = null
    private var posts: List<ChatPost> = emptyList()
        set(value) {
            if (value.firstOrNull()?.id != field.firstOrNull()?.id) newestHere = env.security.monotonicMillis()
            field = value
        }

    /** Since when the newest of [posts] is here, on the clock nobody can set ([saidAfter]). */
    private var newestHere = 0L
    private val roots = mutableMapOf<String, ChatPost>()

    /** Roots the server answered 404 for ([fetchRoots]): not asked for again. */
    private val goneRoots = mutableSetOf<String>()

    /** Roots on their way ([fetchRoots]). */
    private val rootsAsked = mutableSetOf<String>()

    /** The server answered 405 to a root read: no root is asked for again in this conversation ([fetchRoots]). */
    private var rootsUnavailable = false

    /** What a message's [body] reads as: its blocks, its images through the proxy at [base] (all, and those the bubble draws), and the Hive post it links to. */
    private class MessageText(
        val body: String, val base: String, val blocks: List<ChatBlock>, val images: List<String>, val shownImages: List<String>, val link: Pair<String, PostKey>?,
    )

    /**
     * What was read of each message, by post id: a rebuild (every new message, reaction or typing user) parses only
     * messages that are new or edited (RN memoizes per message too).
     */
    private val spanCache = HashMap<String, MessageText>()

    internal var spanParses = 0
        private set

    private fun kept(p: ChatPost): MessageText? = spanCache[p.id]?.takeIf { it.body == p.body && it.base == env.proxyBase }

    private fun textOf(p: ChatPost): MessageText {
        kept(p)?.let { return it }
        if (spanCache.size > SPAN_CACHE_MAX) spanCache.clear()
        spanParses++
        return read(p.body, env.proxyBase).also { spanCache[p.id] = it }
    }

    private fun read(body: String, base: String): MessageText {
        val content = ChatText.content(body)
        val proxy = ImageProxy(base)
        val pictures = content.images.associateBy { proxy.proxify(it) }
        val shown = pictures.values.take(ChatMessageItem.MAX_SHOWN_IMAGES).map { proxy.proxify(it, width = ChatMessageItem.SHOWN_IMAGE_WIDTH) }
        return MessageText(body, base, ChatText.blocks(content.text), pictures.keys.toList(), shown, hiveLink(body))
    }

    /** Reads the texts of a [page] on the render threads, for the [rebuild] that shows it. */
    private suspend fun readTexts(page: List<ChatPost>) {
        val base = env.proxyBase
        val texts = dispatchers.rows(page.filter { !it.isSystemJoin && kept(it) == null }, "chatThread.text") { it.id to read(it.body, base) }
        spanParses += texts.size
        spanCache += texts
    }

    private val lookup = mutableMapOf<String, ChatUser>()
    private var memberIds: List<String> = emptyList()
    private var onlineIds: List<String> = emptyList()

    /** The oldest message read so far, whether it is shown or not: the pages before it are still to come. */
    private var before: ChatPost? = null

    /** The first page is still to come, or it failed. */
    private val nothingRead: Boolean get() = before == null && current.hasMore

    /** When the reader was here last: the "New messages" marker stands above what came after it. */
    private var anchor: Long? = null
    private var lastMarked = 0L
    private var markedAny = false
    private var groupRenamedLive = false
    private var groupUsers: List<ChatUser> = emptyList()
    private var channelName: String = ""
    private var loadJob: Job? = null
    private val nextPage = NextPage(scope, ::loadMore)
    private var catchUpJob: Job? = null
    private var detailsJob: Job? = null

    /** What stands around the messages ([loadDetails]) could not all be read: asked for again with the next newest page that comes. */
    private var detailsOwed = false

    /** The pinned messages as the chat listed them last, and what the reader pinned or took down since that was asked for: it is newer. */
    private var pinnedIds = emptySet<String>()
    private val ownPins = mutableMapOf<String, Boolean>()
    private var previewJob: Job? = null
    private var banJob: Job? = null
    private var sendBoundJob: Job? = null
    private var started = false
    private var active = false

    /**
     * The socket was not up all the time since the newest page was asked for (still being made, inactive, behind the
     * lock, or dropped): [catchUp] reads what it missed once the socket is up. [missedFrom] is what the thread held when
     * it went down, or that page.
     */
    private var missed = false
    private var missedFrom: Set<String> = emptySet()

    /** A catch-up read is running; [catchUpAgain]: another gap or return came meanwhile, read once it ends. */
    private var catchingUp = false
    private var catchUpAgain = false

    private fun markMissed() {
        if (missed) return
        missed = true
        missedFrom = posts.map { it.id }.toSet() - sentOnly
    }

    // ---- the messages shown: [posts] changes only here, and when the thread is emptied ----

    /**
     * A page of messages on its way. The server read it at some moment after the ask, so whatever is told or done here
     * since the ask is as new as the page or newer, in whichever order the two arrive ([merge]).
     */
    private class PageRead(
        /** The message the page ends before; null for the newest page. */
        val from: String?,
        /** A pull to refresh: the thread starts over from this page. */
        val refresh: Boolean,
        /** What the thread held at the ask. */
        val held: Set<String>,
        /** What it held when the connection was last up all the time ([missedFrom]). */
        val gap: Set<String>,
        /**
         * The connection was up at the ask: it brings what comes after the page; a drop meanwhile is noted by itself.
         * Not beside the question to join, where the thread takes nothing from it ([onEvent]).
         */
        val live: Boolean,
        /** Which read it is, in the order they were asked for. */
        val asked: Int,
    ) {
        /** What was told or done to a message since the ask, in order, whether the thread holds that message or not. */
        val since = mutableListOf<Pair<String, (ChatPost) -> ChatPost>>()
    }

    private val readsOut = mutableListOf<PageRead>()
    private var readsAsked = 0

    /** Which read ([PageRead.asked]) brought the newest page the thread has. */
    private var newestRead = 0

    /**
     * Asks for the newest page, or the one [from] a message back; until it is here and its texts are read, what is told
     * or done in the thread is kept for it. Null when the chat does not let the reader read: they are asked whether to
     * join ([askToJoin]).
     *
     * RN joins by itself and reads again. So does the app, but only while it opens a conversation of the reader's own
     * list, the search or a profile ([joinsByItself]): one who was in it and is not any more has left it or was taken
     * out, and only their tap brings them back. A refusal without a word of the chat is no answer of the chat, and one of
     * the sign-in (a banned account) is about the account, not the channel: both are failed reads.
     */
    private suspend fun ask(u: String, from: String?, refresh: Boolean): Pair<PageRead, ChatPostsPage>? {
        val viewer = viewer(u)
        var refused: ChatApiException? = null
        suspend fun page(channel: String): Pair<PageRead, ChatPostsPage> {
            val read = PageRead(from, refresh, posts.map { it.id }.toSet(), missedFrom, socket.connected && current.join == null, ++readsAsked)
            readsOut += read
            try {
                val page = env.chat.call(u) {
                    try {
                        env.chat.api.posts(it.token, channel, from, viewer)
                    } catch (e: ChatApiException) {
                        refused = e
                        throw e
                    }
                }
                readTexts(page.posts)
                return read to page
            } finally {
                readsOut -= read
            }
        }
        return try {
            page(channelId)
        } catch (e: ChatApiException) {
            if (e !== refused) throw e
            if (joinsByItself && nothingRead && current.join == null) {
                if (e.status !in setOf(401, 403, 404)) throw e
                val joined = env.chat.call(u) { env.chat.api.join(it.token, channelId) }
                page(joined.channel?.id ?: channelId)
            } else {
                if (e.status !in setOf(403, 404) || !e.serverText) throw e
                if (user != null) askToJoin()
                null
            }
        }
    }

    /** A page is here: the people, the numbers and the rights that came with it, then its messages. False when those no longer fit ([merge]). */
    private fun land(u: String, read: PageRead, page: ChatPostsPage): Boolean {
        page.users.forEach { lookup[it.id] = it }
        if (read.asked > membersHeld) {
            membersHeld = read.asked
            page.memberCount?.let { c -> setState { it.copy(memberCount = c) } }
            page.onlineUserIds?.let { onlineIds = it }
        }
        applyRights(page, read.asked)
        lastVisit(page.lastViewedAt)
        val fits = merge(page.posts, read)
        // with a newest page only: scrolling back does not ask for them again and again while they fail
        if (detailsOwed && read.from == null) loadDetails(u)
        // a send that waits for its answer, or lost it, is over once the thread has its message: with the same words the later one first
        for ((id, sent) in inFlight.toList().asReversed()) posts.firstOrNull { it.id !in ended && sent.isIt(it, current.viewerId) }?.let { wentIn(id, it) }
        return fits
    }

    /** The first [time] the chat gives for the reader's last visit counts. Once this visit is marked ([markViewed]) it would be this one. */
    private fun lastVisit(time: Long?) {
        if (anchor == null && lastMarked == 0L) anchor = time?.takeIf { it != 0L }
    }

    /** What the messages of a [page] name and do not bring: people, the messages they quote, the posts they link to. */
    private suspend fun lookUp(u: String, page: List<ChatPost>) {
        resolveUsers(u, posts.map { it.userId }.filter { it.isNotEmpty() && it !in lookup }.distinct())
        fetchRoots(u, page.map { it.rootId }.filter { it.isNotEmpty() && posts.none { p -> p.id == it } && it !in roots && it !in goneRoots }.distinct())
        fetchCards(page)
    }

    /** Messages removed while this thread was open: for good, a page read before that does not bring them back. */
    private val deletedIds = mutableSetOf<String>()

    /**
     * The reader's messages from here that no page has brought yet. A page that is a moment behind does not take them
     * away ([merge]), and what the thread held before them may still lack others' messages ([missedFrom]).
     */
    private val sentOnly = mutableSetOf<String>()

    /** Something was told or done to message [id]: [how] changes the copy shown and the one a page on its way brings, which may have it already. */
    private fun change(id: String, how: (ChatPost) -> ChatPost) {
        readsOut.forEach { it.since += id to how }
        posts = posts.map { if (it.id == id) how(it) else it }
        rebuild()
    }

    /** Message [id] was removed. */
    private fun drop(id: String) {
        deletedIds += id
        posts = posts.filter { it.id != id }
        rebuild()
    }

    /**
     * A message was told or [sent]: it goes in its place by time, once. One from before the oldest message read is left
     * to the pages before, which bring it with everything between. False when the thread has nothing new to show.
     */
    private fun add(p: ChatPost, sent: Boolean = false): Boolean {
        if (current.join != null || p.id in deletedIds || posts.any { it.id == p.id } || p.timestamp < (before?.timestamp ?: 0)) return false
        if (sent) sentOnly += p.id
        posts = (listOf(p) + posts).sortedByDescending { it.timestamp }
        return true
    }

    /**
     * The messages of a page join the thread, as the server has them, with what was told or done to them since the ask
     * on top. Of the messages shown that the page does not have, these stay: what came since the ask, what is older than
     * the page, and the reader's own newest one for one page more ([sentOnly]). Any other would be on it, so it was removed.
     * The thread starts over when nothing was read before, on a pull to refresh, and when more was missed than the page
     * holds: what is older than the page goes then, as it would stand over a gap; the pages before bring it again.
     * Two pages can be out at once. A newest page asked for before the one the thread has says nothing any more, nor
     * does a page before a message where the thread no longer ends: false for these two.
     */
    private fun merge(page: List<ChatPost>, read: PageRead): Boolean {
        if (if (read.from == null) read.asked < newestRead else read.from != before?.id) return false
        val had = posts.map { it.id }.toSet()
        val brought = page.map { it.id }.toSet()
        val rows = page.filter { it.id !in deletedIds }.map { p -> read.since.fold(p) { now, (id, how) -> if (id == p.id) how(now) else now } }
        val oldest = page.lastOrNull()?.timestamp ?: 0
        val newest = page.firstOrNull()?.timestamp ?: 0
        val startsOver = read.from == null && (read.refresh || before == null || brought.none { it in read.gap })
        val stays = posts.filter { p ->
            p.id !in brought && when {
                read.from != null -> true
                p.id !in read.held -> !startsOver || p.timestamp >= oldest
                p.timestamp <= oldest -> !startsOver
                else -> p.id in sentOnly && p.timestamp >= newest
            }
        }
        posts = (stays + rows).distinctBy { it.id }.sortedByDescending { it.timestamp }
        sentOnly -= brought
        if (read.from == null) {
            newestRead = read.asked
            sentOnly -= read.held
            // what is missed from now on is measured from this page
            missedFrom = brought
            if (!read.live) missed = true
        }
        if (read.from == null && !startsOver) return true
        // a page before that adds nothing or ends where it began (a server that ignored it) ends the history
        val more = if (startsOver) page.isNotEmpty() else brought.any { it !in had } && page.last().id != read.from
        if (startsOver || page.isNotEmpty()) before = page.lastOrNull()
        setState { it.copy(hasMore = more) }
        return true
    }

    /** The list (or a profile) handed over what it knew about the channel. */
    private val hinted: Boolean = env.chat.hints[channelId]?.channel != null

    /**
     * Opened from the reader's own list, the search or a profile, which hand over its type: joined by itself when the
     * server does not let the reader read ([ask]). A link names any channel: they are asked ([ChatJoin]). Nobody joins
     * a direct message or a group ([askToJoin]).
     */
    private val joinsByItself: Boolean = hinted && type.isNotEmpty() && !current.isDirect && !current.isGroup

    /** What stands for a name not known yet: the channel's id (RN), or "Channel" for one the reader was asked to join. */
    private var noName = channelId
    private var dead = false

    /** A posts page has said what the viewer may do ([applyRights]): until then no "for moderators" notice. */
    private var rightsKnown = false

    /** The latest read whose rights stand ([PageRead.asked]): an older one landing late never overrides a newer one. */
    private var rightsHeld = 0

    /** The same for the number of members and who is online. */
    private var membersHeld = 0
    private val repliedHere = mutableSetOf<String>()
    private val typingUntil = mutableMapOf<String, Long>()
    private var lastTypingSent = 0L
    private val cards = mutableMapOf<PostKey, ChatLinkCard?>()
    private val socket = ChatSocket(scope, { env.auth.sockets }, env.nowMillis, ::onEvent) { up ->
        setState { it.copy(connected = up) }
        // the socket replays nothing: a drop is a gap, read once it is up again (after a return, an unlock or its
        // own reconnect), so nothing sent before it opened is lost
        if (up) catchUp() else markMissed()
    }

    // what the last send put on the wire, to recognise its echo (RN lastSent* refs) and the same message tapped again
    private var pendingId: String? = null
    private var pendingMessage: String? = null
    private var pendingRoot: String? = null
    private var pendingAt = 0L
    /** Which send set the pending fields: a later send (a re-tap after the bound) takes them over. */
    private var pendingGen = 0
    /** Bumped by every send: only the latest one frees the button. */
    private var sendGen = 0

    /** The creates that are not known to be in the chat, by pending post id: an echo counts even after a later send took the pending fields. */
    private val inFlight = mutableMapOf<String, ChatFlight>()

    /** The messages that ended a send: each ends only one. */
    private val ended = mutableSetOf<String>()

    /**
     * The server's time after which a message sent now is said: when the newest message here was said, and as much later
     * as that one has been here, less [ECHO_WINDOW_MILLIS]. So the same words the reader said on another device while
     * nothing was told here are not taken for it, however far the phone's clock is off.
     *
     * What this cannot tell apart: the same words said elsewhere within that half minute or later, or since a newest
     * message that was old already when it was read. Before anything was read only the phone's clock says when it is: more
     * than half a minute ahead of the server's, and a message whose answer was lost is not recognised; behind it, and one
     * with the same words said that much earlier is taken for it.
     */
    private fun saidAfter(): Long {
        val newest = posts.firstOrNull()?.timestamp ?: return if (nothingRead) env.nowMillis() - ECHO_WINDOW_MILLIS else 0
        return newest + maxOf(0, env.security.monotonicMillis() - newestHere - ECHO_WINDOW_MILLIS)
    }

    init {
        val hint = env.chat.hints[channelId]
        val channel = hint?.channel
        hint?.users?.let { lookup.putAll(it) }
        channelName = hint?.title ?: channel?.shownName.orEmpty()
        anchor = channel?.let { c -> listOf(c.lastViewedAt, c.lastViewAt).firstOrNull { it != null && it != 0L } }
        groupUsers = channel?.groupUsers.orEmpty()
        groupUsers.forEach { u -> lookup.getOrPut(u.id) { u } }
        setState {
            it.copy(
                account = owner,
                title = channelName.ifEmpty { channelId },
                groupOwner = channel?.groupOwner == true,
                groupName = channel?.groupName.orEmpty(),
            )
        }
        refreshTitle()
        scope.launch {
            combine(env.session.state, env.appLock.state) { s, l -> s.username to l.hidesContent }.distinctUntilChanged().collect { (user, hidden) ->
                if (user != owner) {
                    stop()
                } else if (hidden) {
                    // the socket closes behind the lock: what is sent meanwhile is read when the thread shows again
                    markMissed()
                    socket.disconnect()
                } else if (active) {
                    shown()
                }
            }
        }
        scope.launch {
            // the network is back: a conversation that could not be read loads (as the chat list), one not live connects
            var wasOnline = env.connectivity.current.online
            env.connectivity.state.collect { c ->
                val back = c.online && !wasOnline
                wasOnline = c.online
                if (!back || !visible()) return@collect
                if (current.loaded && nothingRead) load(refresh = false)
                connect()
            }
        }
        scope.launch {
            env.chat.renamed.collect { r ->
                if (r.channelId == channelId) {
                    groupRenamedLive = true
                    setState { it.copy(groupName = r.name) }
                    refreshTitle()
                }
            }
        }
    }

    private val user: String? get() = owner.takeIf { !dead && env.session.current.username == it }

    /** The account that can do something here: nobody while the question to join stands. */
    private val member: String? get() = user.takeIf { current.join == null }

    /**
     * What the user did to a message (send, edit, reaction, deletion, pin) goes on when the conversation is left or the
     * account changes, as RN's calls end after their screen is gone. It keeps the account it was made with; what it
     * brought back is shown only while the conversation [isOpen], a failure is said either way ([failure]).
     */
    private fun write(block: suspend CoroutineScope.() -> Unit): Job = env.background.launch(block = block)

    /** The reader's last tap on each reaction and pin of a message ([inTurn]). */
    private val lastTaps = mutableMapOf<String, Job>()

    /** [write], once the tap before on the same [thing] is answered: the chat gets on and off in the order of the taps, and the last one stays. */
    private fun inTurn(thing: String, block: suspend CoroutineScope.() -> Unit) {
        val before = lastTaps[thing]
        lastTaps[thing] = write {
            before?.join()
            // nothing goes out beside the question to join, which may have come meanwhile
            if (current.join == null) block()
        }
    }

    /** The conversation is still on screen or under another screen, for the account it was opened with. */
    private val isOpen: Boolean get() = user != null && scope.isActive

    /** The text of a failed [write]: why, or what was not done ([fallback]) once nothing on screen says what it was about. */
    private fun failure(e: Exception, fallback: String, where: String): String =
        if (isOpen) ChatsModel.message(e, fallback, where) else AppError.from(e, where).copy(message = fallback).text

    /** The account left: nothing of this conversation is asked for or shown again. */
    private fun stop() {
        if (dead) return
        dead = true
        listOf(loadJob, catchUpJob, detailsJob, previewJob, quoteJob, banJob).forEach { it?.cancel() }
        socket.disconnect()
        posts = emptyList()
        pinnedIds = emptySet()
        roots.clear()
        goneRoots.clear()
        lookup.clear()
        setState { ChatThreadState(account = null, channelId = channelId, type = it.type, sentVersion = it.sentVersion) }
    }

    // ---- start ----

    /** Loads the conversation once: session, members, pinned count, moderation, the group's details, the first page. */
    fun start() {
        if (started) return
        started = true
        val u = user ?: return
        scope.launch {
            try {
                signedIn(env.chat.session(u))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // not reported: the first page reports the failure
            }
            if (user == null) return@launch
            loadDetails(u)
            load(refresh = false)
            if (active) connect()
        }
    }

    /** The reader's chat id: it says which messages are their own (Edit, Remove). When the sign-in on opening failed, it comes with the first one that works. */
    private suspend fun viewer(u: String): String? = current.viewerId ?: signedIn(env.chat.call(u) { it })

    /** Who the chat says the reader is; nothing of an account that left meanwhile is kept. */
    private fun signedIn(session: ChatBootstrap): String? {
        if (isOpen) {
            session.user?.let { lookup[it.id] = it }
            setState { it.copy(viewerId = session.userId) }
        }
        return session.userId
    }

    /** What stands around the messages: who is in it, how many are pinned, its name and header. Asked again, it drops the answers from before. */
    private fun loadDetails(u: String) {
        detailsOwed = false
        detailsJob?.cancel()
        detailsJob = scope.launch {
            launch { loadMembers(u) }
            launch { loadPinnedCount(u) }
            // without the list's details (a link, a conversation restored after the app was closed), and for a group always
            if (current.isGroup || !hinted || current.type.isEmpty()) launch { refreshChannel(u) }
        }
    }

    private suspend fun loadMembers(u: String) {
        try {
            val members = env.chat.call(u) { env.chat.api.members(it.token, channelId) }
            memberIds = members.map { it.userId }
            current.viewerId?.let { viewer -> lastVisit(members.firstOrNull { it.userId == viewer }?.lastViewedAt) }
            if (memberIds.isNotEmpty()) {
                val users = env.chat.call(u) { env.chat.api.usersByIds(it.token, memberIds) }
                users.forEach { lookup[it.id] = it }
                if (user == null) return
                rebuild()
            }
            refreshTitle()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            detailsOwed = true
            ErrorReports.quiet(e, "chatThread.members")
            // RN ignores member failures so the messages still show
        }
    }

    private suspend fun loadPinnedCount(u: String) {
        ownPins.clear()
        try {
            val pinned = env.chat.call(u) { env.chat.api.pinned(it.token, channelId) }.map { it.id }
            if (user == null) return
            pinnedIds = pinned.filter { ownPins[it] != false }.toSet() + ownPins.filterValues { it }.keys
            rebuild()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            detailsOwed = true
            ErrorReports.quiet(e, "chatThread.pinnedCount")
        }
    }

    /**
     * What the viewer may do here, as the server decides it for every delete, pin and send (web reads the same
     * fields). A flag the answer leaves out keeps what the thread had; `canMentionEveryone` left out follows
     * `canModerate` when that is there (an older server), as web does.
     */
    private fun applyRights(page: ChatPostsPage, asked: Int) {
        if (page.canModerate == null && page.canMentionEveryone == null) return
        if (asked < rightsHeld) return
        rightsHeld = asked
        rightsKnown = true
        setState {
            it.copy(
                canModerate = page.canModerate ?: it.canModerate,
                canMentionEveryone = page.canMentionEveryone ?: page.canModerate ?: it.canMentionEveryone,
            )
        }
        updateMentions(current.text)
    }

    /**
     * RN: a group's name, owner and members from the list, so a rename made elsewhere is never stale; for a channel
     * opened without the list (restored), its name and header.
     */
    private suspend fun refreshChannel(u: String) {
        try {
            val c = env.chat.call(u) { env.chat.api.channels(it.token) }.firstOrNull { it.id == channelId }
            if (c == null) return
            if (user == null) return
            // opened by id alone (a restored screen, a debug link): the channel says what it is
            if (current.type.isEmpty() && c.type.isNotEmpty()) {
                setState { it.copy(type = c.type, groupOwner = c.groupOwner, groupName = c.groupName.orEmpty()) }
                // the rights may have come first: a query typed meanwhile is offered the channel-wide mentions now
                updateMentions(current.text)
            }
            if (!hinted) {
                channelName = if (c.isDirect) channelName.ifEmpty { c.directUser?.hiveName ?: c.shownName } else c.shownName
                lastVisit(listOf(c.lastViewedAt, c.lastViewAt).firstOrNull { it != null && it != 0L })
            }
            groupUsers = c.groupUsers
            groupUsers.forEach { x -> lookup.getOrPut(x.id) { x } }
            setState { it.copy(groupOwner = c.groupOwner, groupName = if (groupRenamedLive) it.groupName else c.groupName.orEmpty()) }
            refreshTitle()
            rebuild()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            detailsOwed = true
            ErrorReports.quiet(e, "chatThread.channel")
        }
    }

    /** RN headerTitle: a group's name or members; a direct message's partner; else the channel's name. */
    private fun refreshTitle() {
        val s = current
        var official = false
        val title = when {
            s.isGroup -> ChatGroups.safeGroupName(s.groupName) ?: ChatGroups.membersTitle(groupUsers, channelName.ifEmpty { L.native.chatThread.group })
            else -> {
                val viewer = s.viewerId
                val other = if (viewer != null && memberIds.size == 2) memberIds.firstOrNull { it != viewer }?.let { lookup[it] } else null
                official = s.isDirect && other?.isOfficial == true
                if (other != null) firstText(other.safeNickname, other.safeName, other.username, other.hiveName) ?: channelName.ifEmpty { noName }
                else channelName.ifEmpty { noName }
            }
        }
        setState { it.copy(title = title, official = official) }
    }

    // ---- posts ----

    /** Pull to refresh: the newest page again. */
    fun refresh() = load(refresh = true)

    @Throws(CancellationException::class)
    suspend fun refreshAndWait() {
        refresh()
        state.first { !it.isLoading && !it.isRefreshing }
    }

    /**
     * The socket is up again after a gap ([missed]): the newest page is read and merged, so messages sent while it was
     * down show without a pull to refresh. Waits for the socket (its up callback calls this) and for a page load that is
     * running (it calls this when it ends). The page counts whenever it lands, also while nobody looks ([merge]); only a
     * read that fails stays owed.
     *
     * On opening this reads the newest page a second time. The first one is asked for before the connection is up, so
     * that the messages do not wait for it, and the connection tells nothing of what was said before its hello: whether
     * something was, only another read knows. A page asked for while the connection is up is not read again.
     */
    private fun catchUp() {
        val u = user ?: return
        // the socket is up: a gap read while it waits to reconnect would lose what comes before it is back
        if (!missed || !visible() || !socket.connected) return
        if (catchingUp) {
            catchUpAgain = true
            return
        }
        if (!current.loaded || current.isLoading || current.isRefreshing) return
        missed = false
        catchingUp = true
        val gap = missedFrom
        catchUpJob = scope.launch {
            try {
                val (read, page) = ask(u, null, refresh = false) ?: return@launch
                if (user == null) return@launch
                setState { it.copy(error = null) }
                land(u, read, page)
                if (user == null) return@launch
                rebuild()
                lookUp(u, page.posts)
                markViewed()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                missed = true
                missedFrom = gap
                ErrorReports.quiet(e, "chatThread.catchUp")
            } finally {
                catchingUp = false
                // never for a failed read (no retry loop): only a gap or return that came while it ran
                if (catchUpAgain) {
                    catchUpAgain = false
                    catchUp()
                }
            }
        }
    }

    private fun visible(): Boolean = active && !env.appLock.current.hidesContent

    /** The list reached its end (the oldest message): the page before, unless that failed ([retryOlder]). */
    fun loadMore() {
        if (current.isRefreshing && nextPage.mustWait(loadJob, reload = current.items.isNotEmpty())) return
        if (current.loaded && current.hasMore && current.olderError == null) load(refresh = false)
    }

    /** Retry: the page before that failed ([ChatThreadState.olderError]), or a conversation without a message, from its start. */
    fun retryOlder() = load(refresh = current.items.isEmpty(), pulled = false)

    /**
     * The server does not let the reader read: nothing of the channel stays here, what is still asked about it is not
     * waited for, and joining it is up to them. Nobody joins a direct message or a group: those are refused at once.
     */
    private fun askToJoin() {
        listOf(loadJob, catchUpJob, detailsJob, quoteJob).forEach { it?.cancel() }
        detailsOwed = true
        posts = emptyList()
        pinnedIds = emptySet()
        before = null
        lastMarked = 0
        typingUntil.clear()
        noName = L.chats.channel
        setState {
            it.copy(
                join = if (it.isDirect || it.isGroup) ChatJoin.REFUSED else ChatJoin.ASK, memberCount = 0, loaded = false, hasMore = true, isLoading = false, isRefreshing = false,
                error = null, olderError = null, typing = null,
            )
        }
        rebuild()
        refreshTitle()
    }

    /**
     * The reader joins the channel ([ChatJoin.ASK]) and reads it. Leaving meanwhile does not take it back ([write]): the
     * channel is then in their list, marked as read as after a join from the search (RN `_handleJoinChannel`).
     */
    fun join() {
        val u = user ?: return
        if (current.join != ChatJoin.ASK) return
        // a read asked for before the join: its refusal says nothing any more
        loadJob?.cancel()
        setState { it.copy(join = ChatJoin.JOINING, isLoading = false, isRefreshing = false, error = null) }
        write {
            var answer: ChatApiException? = null
            val joined = try {
                env.chat.call(u) {
                    try {
                        env.chat.api.join(it.token, channelId)
                    } catch (e: ChatApiException) {
                        answer = e
                        throw e
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // a private, archived or removed channel is not offered again until it is read again; anything else can be
                // tried again, a refused sign-in too (its words are not about the channel, as in [ask])
                val refused = answer?.let { it === e && it.serverText && !it.isBan && it.status in setOf(400, 403, 404) } == true
                if (isOpen) setState { it.copy(join = if (refused) ChatJoin.REFUSED else ChatJoin.ASK) }
                val text = when {
                    saidBan(e) -> null
                    refused -> L.native.chatThread.joinNoAccess.takeIf { !isOpen }
                    else -> failure(e, ChatsModel.UNABLE_TO_JOIN, "chatThread.join")
                }
                when {
                    text == null -> Unit
                    isOpen -> setState { it.copy(error = text) }
                    else -> env.ui.toast(text)
                }
                return@write
            }
            if (isOpen) {
                // the list and the badge read the new channel when this is left
                markedAny = true
                setState { it.copy(join = null) }
                loadDetails(u)
                load(refresh = false)
                return@write
            }
            try {
                env.chat.call(u) { env.chat.api.markViewed(it.token, channelId) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReports.quiet(e, "chatThread.markRead")
                // read until the join, by the chat's clock: the phone's may be off, and nothing after it was seen
                joined.at?.let { env.chat.oweRead(u, visit, channelId, it) }
            }
            env.chat.refreshUnread()
        }
    }

    /** [pulled]: the spinner is the one of a pull to refresh, not the thread's own. */
    private fun load(refresh: Boolean, pulled: Boolean = refresh) {
        val u = user ?: return
        if (current.isLoading || current.isRefreshing || current.join == ChatJoin.JOINING) return
        if (!refresh && !current.hasMore) return
        val from = if (refresh) null else before?.id
        // the page before says nothing about the newest messages: that they could not be read again stays said
        setState { it.copy(isLoading = !pulled, isRefreshing = pulled, error = if (from == null) null else it.error, olderError = null) }
        loadJob = scope.launch {
            try {
                val (read, page) = ask(u, from, refresh) ?: return@launch
                if (user == null) return@launch
                // joined elsewhere since they were asked
                if (current.join != null) setState { it.copy(join = null) }
                val rows = current.items.size
                val fits = land(u, read, page)
                if (user == null) return@launch
                setState { it.copy(isLoading = false, isRefreshing = false, loaded = true) }
                rebuild()
                // the list asks for the page before only when its end comes into view. Nothing new does when the thread
                // started over meanwhile, or when all that came went into the "joined" row that was there
                if (from != null && (!fits || current.items.size <= rows)) loadMore()
                // a sign-in or a connection that failed on opening works now
                if (from == null) connect()
                lookUp(u, page.posts)
                afterLoad()
                // a catch-up that waited for this load
                catchUp()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (user == null) return@launch
                val why = ChatsModel.message(e, L.native.chatThread.unableToLoadMessages, "chatThread.load")
                setState { it.copy(isLoading = false, isRefreshing = false, loaded = it.join == null, error = if (from == null) why else it.error, olderError = why.takeIf { from != null }) }
                // owed, and read once the connection is up
                if (nothingRead) missed = true
                catchUp()
            }
        }
    }

    /**
     * RN: fewer than 15 rows asks for the page before; the channel is marked read. Unlike RN, the thread is not
     * scrolled to the unread marker: it opens at the newest message (owner 11-03), the marker shows above it. RN's jump
     * to the oldest unread row sent a thread with many unread messages (Esie's) up into its history.
     */
    private fun afterLoad() {
        val s = current
        // at once, so a catch-up waits for it (it is read once, after the pages before)
        if (s.items.size < AUTO_FILL_ROWS && s.hasMore && posts.isNotEmpty()) load(refresh = false)
        markViewed()
    }

    /** RN `_markChannelViewed` with the newest post's time, while someone looks at it; at most once per newer post. */
    private fun markViewed() {
        val u = user ?: return
        if (!visible()) return
        val latest = posts.maxOfOrNull { it.timestamp } ?: return
        if (latest == 0L || latest <= lastMarked) return
        lastMarked = latest
        markedAny = true
        scope.launch {
            try {
                env.chat.call(u) { env.chat.api.markViewed(it.token, channelId) }
                env.chat.markedViewed(channelId, u)
            } catch (e: CancellationException) {
                // left before the answer
                env.chat.oweRead(u, visit, channelId, latest)
                throw e
            } catch (e: Exception) {
                ErrorReports.quiet(e, "chatThread.markRead")
                lastMarked = 0
                env.chat.oweRead(u, visit, channelId, latest)
            }
        }
    }

    fun consumeScroll() = setState { it.copy(scrollTo = null) }

    private suspend fun resolveUsers(u: String, ids: List<String>) {
        if (ids.isEmpty()) return
        try {
            env.chat.call(u) { env.chat.api.usersByIds(it.token, ids) }.forEach { lookup[it.id] = it }
            if (user != null) rebuild()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ErrorReports.quiet(e, "chatThread.users")
        }
    }

    /**
     * RN fetchMattermostPost for replies whose root is not loaded, best effort (RN `.catch(() => null)`): the quote
     * then falls back to the reply's own parent props or none. A 404 (the root is gone) skips that root; a 405 (the
     * server does not serve one post by id: Sentry "Request failed (405)" at chatThread.roots) stops these reads for
     * the rest of this conversation. Neither is reported; any other failure is, quietly.
     */
    private suspend fun fetchRoots(u: String, ids: List<String>) {
        if (rootsUnavailable) return
        // two pages can be looked up at once (the first one and the catch-up after it): a root is on its way once
        val missing = ids.filter { rootsAsked.add(it) }
        if (missing.isEmpty()) return
        try {
            for (id in missing) {
                if (rootsUnavailable) break
                try {
                    env.chat.call(u) { env.chat.api.post(it.token, channelId, id) }?.let { roots[it.id] = it }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    when ((e as? ChatApiException)?.status) {
                        // not reported: the server has no such route
                        405 -> rootsUnavailable = true
                        // not reported: the root was deleted
                        404 -> goneRoots += id
                        else -> ErrorReports.quiet(e, "chatThread.roots")
                    }
                }
            }
        } finally {
            // also those not asked for yet when the page is given up
            rootsAsked -= missing.toSet()
        }
        if (user == null) return
        rebuild()
        resolveUsers(u, roots.values.map { it.userId }.filter { it.isNotEmpty() && it !in lookup }.distinct())
    }

    /** RN HiveLinkPreview for messages without link props: the post a message links to, read from the chain. */
    private suspend fun fetchCards(page: List<ChatPost>) {
        val keys = page.filter { it.linkUrl == null }.mapNotNull { kept(it)?.link?.second }.filter { it !in cards }.distinct().take(MAX_CARD_FETCHES)
        if (keys.isEmpty()) return
        // no card until it is read; a page looked up meanwhile does not ask for it again
        keys.forEach { cards[it] = null }
        for (key in keys) {
            cards[key] = try {
                env.api.posts.getPost(key.author, key.permlink, observer = null)?.let { p -> card(p, "") }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReports.quiet(e, "chatThread.cards")
                null
            }
        }
        if (user != null) rebuild()
    }

    private suspend fun card(p: Post, url: String): ChatLinkCard? {
        if (p.title.isEmpty()) return null
        val summary = withContext(env.dispatchers.render) { env.renderer.summary(p) }.take(150)
        val image = withContext(env.dispatchers.render) { env.renderer.cardImage(p) }
        return ChatLinkCard(url.ifEmpty { "https://ecency.com/@${p.author}/${p.permlink}" }, Bidi.withoutControls(p.title), Bidi.withoutControls(summary), image, p.key)
    }

    /** The first non-image url of a message, when it is a Hive post. */
    private fun hiveLink(body: String): Pair<String, PostKey>? {
        val first = ChatText.firstLink(body) ?: return null
        val parsed = PostUrlParser.parse(first) ?: return null
        val author = parsed.author ?: return null
        val permlink = parsed.permlink ?: return null
        return SafeTarget.post(author, permlink)?.let { first to PostKey(author, permlink) }
    }

    // ---- items ----

    /** Builds the rows from the posts (message text, links, mentions, markdown) and the unread marker. */
    private fun rebuild() {
        val now = env.nowMillis()
        val viewer = current.viewerId
        val proxy = ImageProxy(env.proxyBase)
        val out = mutableListOf<ChatItem>()
        var group = mutableListOf<ChatJoinItem>()
        fun flush() {
            when {
                group.size > 1 -> out += ChatJoinGroupItem("group_${group.first().id}", group.sortedBy { it.timestamp }, group.first().timestamp)
                group.size == 1 -> out += group.first()
            }
            group = mutableListOf()
        }
        for (p in posts) {
            if (p.isSystemJoin) {
                group += joinItem(p, now)
                continue
            }
            flush()
            out += if (current.isGroup && p.type == ChatPost.HEADER_CHANGE) notice(p) else message(p, viewer, now, proxy)
        }
        flush()
        // RN firstUnreadIndex: the oldest of the rows above the last read time (counted from the newest). No read time
        // (a thread opened by name, before its members arrive): no marker. RN counted every row as unread then and
        // jumped to the oldest loaded message.
        var unread: String? = null
        anchor?.let { last -> for (item in out) if (item.timestamp > last) unread = item.id else break }
        setState { it.copy(items = out, unreadItemId = unread, showDmWarning = dmWarning(viewer), pinnedCount = (pinnedIds - deletedIds).size) }
    }

    private fun joinItem(p: ChatPost, now: Long): ChatJoinItem {
        val name = ChatText.addedUsername(p, lookup)
        val account = name?.removePrefix("@")?.let { SafeTarget.account(it) }
        val text = if (name != null) ChatText.joinedSuffix(p.timestamp, now) else ChatText.content(p.body, false).text
        return ChatJoinItem(p.id, name, account, text, p.timestamp)
    }

    private fun notice(p: ChatPost): ChatNoticeItem {
        val actor = lookup[p.userId]?.hiveName ?: L.native.chatThread.someone
        val name = ChatGroups.renamedName(p)
        val text = if (name.isNotEmpty()) L.native.chatThread.renamedTheGroupTo(actor = actor, name = name) else L.native.chatThread.removedTheGroupName(actor = actor)
        return ChatNoticeItem(p.id, text, p.timestamp)
    }

    private fun message(p: ChatPost, viewer: String?, now: Long, proxy: ImageProxy): ChatMessageItem {
        val author = lookup[p.userId] ?: p.user
        val name = firstText(author?.hiveName, author?.safeNickname, author?.username, author?.safeName, p.userId)
        val text = textOf(p)
        val quote = if (p.rootId.isEmpty()) null else quoteFor(p)
        val card = p.linkUrl?.let { url ->
            ChatLinkCard(url, p.linkTitle, p.linkSummary, p.linkImage.takeIf { it.isNotEmpty() }?.let { proxy.proxify(it) })
        } ?: text.link?.let { (url, key) -> cards[key]?.copy(url = url) }
        return ChatMessageItem(
            id = p.id,
            post = p,
            own = viewer != null && p.userId == viewer,
            authorName = name,
            authorAccount = name?.lowercase()?.let { SafeTarget.account(it) },
            authorOfficial = OfficialAccounts.postedByOfficial(p, lookup),
            blocks = text.blocks,
            images = text.images,
            shownImages = text.shownImages,
            quote = quote,
            card = card,
            reactions = ChatReactions.pills(p.reactions, viewer),
            edited = p.editAt > 0,
            // the server's clock may run a little ahead of the phone's: a message is never in the future
            time = if (p.timestamp != 0L) FromNow.format(minOf(p.timestamp, now), now) else "",
            timestamp = p.timestamp,
        )
    }

    /** RN `_renderReplyPreview`: the post's own parent props, else the fetched root message. */
    private fun quoteFor(p: ChatPost): ChatQuote? {
        if (p.hasParentPreview) {
            // a name that is not shown gives way to who wrote the quoted message
            val name = p.safeParentUsername ?: p.parentUsername?.let { (posts.firstOrNull { q -> q.id == p.parentId } ?: roots[p.parentId])?.let { q -> lookup[q.userId]?.hiveName } }
            return ChatQuote(p.parentId ?: p.rootId, name, ChatText.quote(p.parentMessage.orEmpty()))
        }
        val root = roots[p.rootId] ?: posts.firstOrNull { it.id == p.rootId } ?: return null
        val name = lookup[root.userId]?.hiveName
        return ChatQuote(root.id, name, ChatText.quote(root.message))
    }

    /** RN DmWarningBanner: a direct message where the viewer has not written yet (and the notice was not closed). */
    private fun dmWarning(viewer: String?): Boolean {
        if (!current.isDirect || viewer == null) return false
        if (env.chat.warningDismissed(channelId)) return false
        val replied = channelId in repliedHere || posts.any { it.userId == viewer }
        return !replied && posts.isNotEmpty()
    }

    fun dismissDmWarning() {
        env.chat.dismissWarning(channelId, owner)
        setState { it.copy(showDmWarning = false) }
    }

    // ---- live ----

    /** The screen is on screen with the app in front (true) or not: the websocket follows it (RN useFocusEffect). */
    fun setActive(on: Boolean) {
        if (active == on) return
        active = on
        if (on) {
            takeKept()
            shown()
        } else {
            markMissed()
            socket.disconnect()
            // RN: leaving a conversation that was read refreshes the badge
            if (markedAny) env.chat.refreshUnread()
        }
    }

    /** Someone looks at the thread again: what stands there is read, and what was sent meanwhile comes once the socket is up ([catchUp], issue #3701). */
    private fun shown() {
        connect()
        markViewed()
    }

    /**
     * Opens the live connection while someone looks, unless there is one already (it retries by itself): on opening,
     * return and unlock, after a newest page that loaded and when the network is back. So a conversation whose sign-in
     * failed goes live with the first thing that works, as RN's hook connects once a session is there.
     */
    private fun connect() {
        val u = user ?: return
        if (!visible() || !started || socket.isActive) return
        scope.launch {
            val session = try {
                env.chat.session(u)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReports.quiet(e, "chatThread.connect")
                // the one from before, if any: the socket retries by itself, and one the server refuses ends it
                env.chat.kept(u)
            }
            // nobody looks any more (away, locked, another account): the return connects
            if (session?.userId == null || !visible() || user == null) return@launch
            socket.connect(env.chat.api.websocketUrl(session.token), session.token)
        }
    }

    private fun onEvent(e: ChatEvent) {
        // a page is read once the reader has joined: it brings what came before
        if (e.channelId != channelId || user == null || current.join != null) return
        val viewer = current.viewerId
        when (e) {
            is ChatEvent.Posted -> posted(e.post, viewer)
            // Mattermost also announces a post whose reactions changed as edited, and that post may carry none: it keeps
            // the ones it has (reaction events add and remove them). An edit older than the one shown (a page brought
            // it first) changes nothing.
            // The reader's own edits and reactions are told as everybody's: they may have been made on another device.
            is ChatEvent.Edited -> change(e.post.id) {
                if (it.editAt > e.post.editAt) it else if (e.post.reactions.isEmpty()) e.post.copy(reactions = it.reactions) else e.post
            }
            is ChatEvent.Deleted -> drop(e.postId)
            is ChatEvent.ReactionAdded -> changeReactions(e.reaction.postId) { list ->
                if (list.any { it.userId == e.reaction.userId && it.emojiName == e.reaction.emojiName }) list else list + e.reaction
            }
            is ChatEvent.ReactionRemoved -> changeReactions(e.reaction.postId) { list ->
                list.filter { !(it.userId == e.reaction.userId && it.emojiName == e.reaction.emojiName) }
            }
            is ChatEvent.Typing -> if (e.userId != viewer) typing(e.userId)
        }
    }

    private fun posted(post: ChatPost, viewer: String?) {
        if (current.isGroup && post.type == ChatPost.HEADER_CHANGE) {
            groupRenamedLive = true
            env.chat.rememberRename(channelId, ChatGroups.renamedName(post), owner)
        }
        val own = viewer != null && post.userId == viewer
        val pendingMatch = own && post.pendingPostId.isNotEmpty() && post.pendingPostId in inFlight
        val fallbackMatch = own && post.pendingPostId.isEmpty() && pendingMessage != null &&
            ChatEmoji.emojify(post.message) == pendingMessage && post.rootId == (pendingRoot ?: "") &&
            kotlin.math.abs(post.createAt - pendingAt) < ECHO_WINDOW_MILLIS
        val echoed = if (pendingMatch) post.pendingPostId else pendingId.takeIf { fallbackMatch }
        if (echoed != null) {
            wentIn(echoed, post)
            markViewed()
            return
        }
        if (add(post)) {
            rebuild()
            markViewed()
        }
        val u = user
        if (u != null && post.userId.isNotEmpty() && post.userId !in lookup) scope.launch { resolveUsers(u, listOf(post.userId)) }
    }

    private fun changeReactions(postId: String, reactions: (List<ChatReaction>) -> List<ChatReaction>) {
        change(postId) { it.copy(reactions = reactions(it.reactions)) }
    }

    private fun typing(userId: String) {
        val until = env.nowMillis() + TYPING_MILLIS
        typingUntil[userId] = until
        updateTyping()
        scope.launch {
            delay(TYPING_MILLIS)
            if ((typingUntil[userId] ?: 0) <= env.nowMillis()) typingUntil.remove(userId)
            updateTyping()
        }
    }

    private fun updateTyping() {
        val viewer = current.viewerId
        val names = typingUntil.keys.filter { it != viewer }.mapNotNull { id -> lookup[id]?.let { u -> firstText(u.hiveName, u.safeNickname, u.username) ?: L.native.chatThread.someone } }
        setState { it.copy(typing = ChatText.typing(names)) }
    }

    // ---- composer ----

    /**
     * What the composer holds stays when the screen goes, for the next one of this conversation, until it is sent or
     * its account leaves (RN drops it with its screen).
     */
    private fun keep() {
        if (!isOpen) return
        val sent = pendingId?.let { id -> inFlight[id]?.let { id to it } }
        kept(ChatTyped(current.text, current.editingId, current.replyTo, sent))
    }

    private fun kept(what: ChatTyped?) {
        kept = what?.takeUnless { it.isEmpty }
        env.chat.keepTyped(owner ?: return, visit, channelId, kept)
    }

    /**
     * The words another screen of this conversation kept: the one before this, or one that was open over it. Not those
     * of a message still on its way: it shows here once it is in, and its words come back only when it failed. As it may
     * be in all the same, it is this screen's to look for then ([wentIn]), and sent again it is the same create.
     */
    private fun takeKept() {
        val typed = env.chat.typed(user ?: return, channelId)
        if (typed === kept || typed?.pending?.second?.let { !it.lost && it.captured.hasAllOf(typed.text) } == true) return
        setState { it.copy(editingId = typed?.editingId, replyTo = typed?.replyTo) }
        typed?.pending?.takeIf { it.first !in inFlight }?.let { (id, sent) ->
            inFlight[id] = ChatFlight(gen = 0, sent.captured, sent.root, sent.after, again = true).also { it.lost = true }
            pendingId = id
            pendingMessage = sent.captured.message
            pendingRoot = sent.root
            pendingAt = env.nowMillis()
            pendingGen = 0
        }
        replaceText(typed?.text.orEmpty())
    }

    /** The composer's text changed: mentions, the typing event and the link card follow it. */
    fun setText(text: String) {
        setState { it.copy(text = text) }
        keep()
        updateMentions(text)
        val now = env.nowMillis()
        if (text.isNotEmpty() && socket.connected && member != null && now - lastTypingSent >= TYPING_SEND_MILLIS) {
            lastTypingSent = now
            socket.sendTyping(channelId)
        }
        schedulePreview(text)
    }

    private fun updateMentions(text: String) {
        val q = ChatText.mentionQuery(text)
        val users = ChatText.suggestions(lookup.values.toList(), q?.second)
        // web offers them in open channels only: a group has no moderators, a DM reaches one person
        val wide = if (current.type == "O") ChatWideMention.matching(q?.second) else emptyList()
        setState { s ->
            s.copy(
                mentions = users.map { u ->
                    val name = ChatText.mentionName(u)
                    val display = firstText(u.safeNickname, u.safeName, u.username, name)
                    ChatMention(u, name, display?.takeIf { it != name })
                },
                wideMentions = if (s.canMentionEveryone) wide else emptyList(),
                wideMentionsLimited = rightsKnown && !s.canMentionEveryone && wide.isNotEmpty(),
            )
        }
    }

    /** A suggestion was tapped: the `@query` becomes `@name `. */
    fun selectMention(m: ChatMention) {
        val text = current.text
        val q = ChatText.mentionQuery(text)
        val next = ChatText.insertMention(text, q?.first, q?.second, m.name)
        replaceText(next)
    }

    /** A channel-wide suggestion was tapped: the `@query` becomes `@all ` (web applyMention). */
    fun selectWideMention(m: ChatWideMention) {
        val text = current.text
        val q = ChatText.mentionQuery(text)
        replaceText(ChatText.insertMention(text, q?.first, q?.second, m.name))
    }

    private fun replaceText(text: String) {
        setState { it.copy(text = text, textVersion = it.textVersion + 1) }
        keep()
        updateMentions(text)
        schedulePreview(text)
    }

    /** RN: the first non-image url of the text, 500 ms after the last change; a Hive post's title, summary and image. */
    private fun schedulePreview(text: String) {
        previewJob?.cancel()
        if (text.isBlank()) {
            setState { it.copy(preview = null, fetchingPreview = false) }
            return
        }
        previewJob = scope.launch {
            delay(PREVIEW_DEBOUNCE_MILLIS)
            val first = ChatText.firstLink(text)
            if (first == null) {
                setState { it.copy(preview = null, fetchingPreview = false) }
                return@launch
            }
            val parsed = PostUrlParser.parse(first)
            val key = parsed?.let { p -> p.author?.let { a -> p.permlink?.let { pl -> SafeTarget.post(a, pl)?.let { PostKey(a, pl) } } } }
            if (key == null) {
                // RN also reads other pages' metadata here; the app asks no third-party site while someone types
                setState { it.copy(preview = null, fetchingPreview = false) }
                return@launch
            }
            setState { it.copy(fetchingPreview = true) }
            val card = try {
                env.api.posts.getPost(key.author, key.permlink, observer = owner)?.let { card(it, first) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReports.quiet(e, "chatThread.preview")
                null
            }
            setState { it.copy(preview = card, fetchingPreview = false) }
        }
    }

    fun replyTo(item: ChatMessageItem) {
        val name = lookup[item.post.userId]?.hiveName
        setState { it.copy(editingId = null, replyTo = ChatQuote(item.post.id, name, ChatText.quote(item.post.message), item.post.rootId.ifEmpty { item.post.id })) }
        keep()
    }

    fun cancelReply() {
        setState { it.copy(replyTo = null) }
        keep()
    }

    /** RN `_handleStartEdit`: the message's text in the composer. */
    fun startEdit(item: ChatMessageItem) {
        setState { it.copy(replyTo = null, editingId = item.post.id) }
        replaceText(ChatText.body(item.post, lookup, env.nowMillis()))
    }

    /** RN `_resetEditing`. */
    fun cancelEdit() {
        setState { it.copy(editingId = null, replyTo = null, preview = null) }
        replaceText("")
    }

    /**
     * A send succeeded: the edit, reply quote, link card and mention suggestions it went out with leave the composer
     * (RN clears them on success), unless the user has replaced them since; the text goes when it is still the sent
     * message or empty, so text typed for the next message stays.
     */
    private fun finishComposer(sent: ChatSent) {
        // the card still looked for belongs to the text that goes
        if (sent.hasAllOf(current.text)) previewJob?.cancel()
        setState { s ->
            val clearText = sent.hasAllOf(s.text)
            s.copy(
                text = if (clearText) "" else s.text,
                textVersion = if (clearText) s.textVersion + 1 else s.textVersion,
                editingId = if (s.editingId == sent.editing) null else s.editingId,
                replyTo = if (s.replyTo?.postId == sent.replyTo) null else s.replyTo,
                preview = if (clearText || s.preview?.url == sent.previewUrl) null else s.preview,
                fetchingPreview = s.fetchingPreview && !clearText,
                mentions = if (clearText || s.mentions == sent.mentions) emptyList() else s.mentions,
                wideMentions = if (clearText) emptyList() else s.wideMentions,
                wideMentionsLimited = s.wideMentionsLimited && !clearText,
            )
        }
        keep()
    }

    /** [finishComposer] for an edit saved after its screen was gone: the next one does not offer it again. (Of a new message its flight tells.) */
    private fun finishKeptEdit(sent: ChatSent) {
        val typed = env.chat.typed(owner ?: return, channelId)?.takeIf { it.editingId == sent.editing } ?: return
        kept(ChatTyped(if (sent.hasAllOf(typed.text)) "" else typed.text, editingId = null, replyTo = null))
    }

    /**
     * The message sent as [id] is in the chat, as [post] when it was said how it looks there. Its answer, its echo or a
     * page proves it, whichever comes first, also after the bound, a failure or a later send: it counts as sent once,
     * the composer lets go of it, and the thread goes to it (it may sit at the unread marker above).
     */
    private fun wentIn(id: String, post: ChatPost?) {
        val flight = inFlight.remove(id) ?: return
        // only a create shows that a ban is over (an edit is not checked by the server)
        clearBan()
        repliedHere += channelId
        if (post != null) {
            ended += post.id
            add(post, sent = true)
        }
        // after a later send the composer holds what was typed since, also when it is the same words
        if (pendingId == id) {
            finishComposer(flight.captured)
            clearPending()
        }
        rebuild()
        // the tick and the freed button in one state
        setState {
            it.copy(
                sentVersion = it.sentVersion + 1, sending = if (flight.gen == sendGen) false else it.sending,
                scrollTo = if (posts.any { p -> p.id == post?.id }) post?.id else it.scrollTo,
            )
        }
    }

    /** [sent], when it is in the chat already: looked for in the newest page and those before, back to when it was first sent, [LOOK_BACK_PAGES] at most. */
    private suspend fun lookFor(u: String, sent: ChatFlight): ChatPost? {
        val viewer = viewer(u)
        var from: String? = null
        repeat(LOOK_BACK_PAGES) {
            val page = env.chat.call(u) { env.chat.api.posts(it.token, channelId, from, viewer) }.posts
            page.firstOrNull { sent.isIt(it, viewer) }?.let { return it }
            from = page.lastOrNull()?.takeIf { it.timestamp > sent.after }?.id ?: return null
        }
        return null
    }

    private fun clearPending() {
        pendingId = null
        pendingMessage = null
        pendingRoot = null
        pendingAt = 0
        pendingGen = 0
        sendBoundJob?.cancel()
    }

    /**
     * RN `_handleSend`: an edit, or a new message (a reply with its quote, the link card as props). A send owns the
     * pending fields only while no later send took them, and the button only while it is the latest send: one that
     * ends after the 30 s bound never frees the button, clears the pending echo or wipes text typed since for a later
     * send. The same message tapped again, after the bound or a failure, is the same create, as the first one may have
     * gone in: it goes out only when it is not there ([lookFor]), with the same pending post id, so the server keeps
     * one post. When the chat answers but cannot give the pages, it goes out all the same, as in RN. A message the chat
     * refused is not in: tapped again it is a new one. Leaving the conversation does not stop it ([write]).
     */
    fun send() {
        val u = member ?: return
        val trimmed = current.text.trim()
        if (trimmed.isEmpty() || current.sending) return
        val message = ChatEmoji.emojify(trimmed)
        val editing = current.editingId
        val captured = ChatSent(message, editing, current.replyTo?.postId, current.preview?.url, current.mentions)
        val gen = ++sendGen
        setState { it.copy(sending = true, error = null) }
        write {
            var pid: String? = null
            fun ownsPending() = pid != null && pendingId == pid && pendingGen == gen
            try {
                if (editing != null) {
                    val updated = env.chat.call(u) { env.chat.api.edit(it.token, channelId, editing, message) }
                    if (!isOpen) return@write finishKeptEdit(captured)
                    // only the text: the answer's copy of the message can be older than what the thread shows of it
                    val at = updated?.editAt?.takeIf { it != 0L }
                    val now = env.nowMillis()
                    change(editing) { if (at != null && it.editAt > at) it else it.copy(message = message, editAt = maxOf(it.editAt, at ?: now)) }
                    finishComposer(captured)
                    setState { it.copy(sentVersion = it.sentVersion + 1, sending = if (gen == sendGen) false else it.sending) }
                } else {
                    val reply = current.replyTo
                    val root = reply?.rootId.orEmpty()
                    val preview = current.preview
                    val props = buildJsonObject {
                        if (reply != null && root.isNotEmpty()) {
                            put("parent_id", reply.postId)
                            put("parent_username", reply.username.orEmpty())
                            put("parent_message", posts.firstOrNull { it.id == reply.postId }?.message ?: reply.text)
                        }
                        if (preview != null) {
                            put("link_url", preview.url)
                            put("link_title", preview.title)
                            put("link_summary", preview.summary)
                            put("link_image", preview.image.orEmpty())
                        }
                    }
                    val retry = pendingId?.takeIf { pendingMessage == message && pendingRoot == root }
                    val sendId = retry ?: "${current.viewerId ?: "user"}_${env.nowMillis()}_${randomSuffix()}"
                    pid = sendId
                    pendingId = sendId
                    pendingMessage = message
                    pendingRoot = root
                    // a retry's own echo may come without its id: the fallback window starts again
                    pendingAt = env.nowMillis()
                    pendingGen = gen
                    // a new message: a failed one with the same words is given up, or a page that has this one would end both
                    if (retry == null) inFlight.values.removeAll { it.lost && it.root == root && it.captured.message == message }
                    val sent = ChatFlight(gen, captured, root, inFlight[sendId]?.after ?: saidAfter(), again = retry != null)
                    inFlight[sendId] = sent
                    keep()
                    sendBoundJob?.cancel()
                    sendBoundJob = scope.launch {
                        delay(SEND_BOUND_MILLIS)
                        if (ownsPending()) setState { it.copy(sending = false) }
                    }
                    val there = if (retry == null) null else try {
                        lookFor(u, sent)
                    } catch (e: EcencyHttpException) {
                        // no answer at all: the message would not get through either
                        if (e.status == 0) throw e
                        ErrorReports.quiet(e, "chatThread.lookFor")
                        null
                    }
                    // a later tap took over while it was looked for, or it turned up
                    if (there == null && inFlight[sendId] !== sent) return@write
                    val created = there ?: env.chat.call(u) { env.chat.api.send(it.token, channelId, message, root, props, sendId) }
                    if (!isOpen) return@write
                    wentIn(sendId, created)
                    if (created != null) resolveUsers(u, listOf(created.userId).filter { it.isNotEmpty() && it !in lookup })
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val id = pid
                when {
                    // its echo or a page has it already
                    id != null && id !in inFlight -> Unit
                    // a re-tap of the same message is still in flight and reports for both
                    id != null && pendingId == id && pendingGen != gen -> Unit
                    !saidBan(e) -> env.ui.toast(failure(e, L.native.chatThread.unableToSendYour, "chatThread.send"))
                }
                if (ownsPending()) sendBoundJob?.cancel()
                val flight = inFlight[id]?.takeIf { it.gen == gen }
                flight?.lost = true
                if (flight != null && !flight.again && isRefusal(e)) {
                    inFlight.remove(id)
                    if (ownsPending()) {
                        clearPending()
                        keep()
                    }
                }
            } finally {
                if (gen == sendGen) setState { it.copy(sending = false) }
            }
        }
    }

    /** The chat itself said no: what was asked was not done. A failure on the way there or back says nothing about that. */
    private fun isRefusal(e: Exception): Boolean = e is ChatApiException && e.serverText && e.status in 400..499 && e.status != 408

    private fun randomSuffix(): String = buildString { repeat(9) { append("0123456789abcdefghijklmnopqrstuvwxyz"[Random.nextInt(36)]) } }

    /** [e] is a posting ban's answer to what the reader did: said in its notice, or in a toast once they have left. False for anything else. */
    private fun saidBan(e: Exception): Boolean {
        val ban = (e as? ChatApiException)?.takeIf { it.isBan } ?: return false
        val info = ChatBan.info(ban.bannedUntil, ban.reason, env.nowMillis())
        when {
            info == null -> env.ui.toast(ChatBan.GENERIC)
            isOpen -> showBan(info)
            else -> env.ui.toast(ChatBan.notice(info, env.nowMillis()), UiMessage.ERROR_TOAST_MILLIS)
        }
        return true
    }

    private fun showBan(info: ChatBanInfo) {
        banJob?.cancel()
        setState { it.copy(ban = info, banText = ChatBan.notice(info, env.nowMillis())) }
        banJob = scope.launch {
            while (true) {
                delay(ChatBan.TICK_MILLIS)
                val now = env.nowMillis()
                if (now >= info.bannedUntil) {
                    clearBan()
                    return@launch
                }
                setState { it.copy(banText = ChatBan.notice(info, now)) }
            }
        }
    }

    private fun clearBan() {
        banJob?.cancel()
        banJob = null
        if (current.ban != null) setState { it.copy(ban = null, banText = null) }
    }

    /** An image the platform picked: uploaded through the app's image pipeline, its url added to the text (RN `_handleAttachImage`). */
    fun attach(file: PickedImage) {
        val u = member ?: return
        if (current.uploading || current.sending) return
        setState { it.copy(uploading = true) }
        scope.launch {
            try {
                val url = ImageUploads.upload(env, u, file)
                if (user == null) return@launch
                val prev = current.text
                replaceText(if (prev.isNotEmpty()) "${prev.trim()} $url" else url)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReports.handled(e, "chatThread.upload")
                // RN: an account that cannot sign uploads gets an alert; anything else the upload's message
                setState { it.copy(alert = if (e is ImageSigningUnavailable) DECRYPT_FAIL else ImageUploader.message(e)) }
            } finally {
                setState { it.copy(uploading = false) }
            }
        }
    }

    fun clearAlert() = setState { it.copy(alert = null) }

    // ---- message actions ----

    /** RN ChatOptionsSheet: what the sheet offers for [item]. */
    fun actions(item: ChatMessageItem): List<ChatMessageAction> = buildList {
        add(ChatMessageAction.REPLY)
        add(ChatMessageAction.COPY)
        add(ChatMessageAction.SHARE)
        add(ChatMessageAction.TRANSLATE)
        if (item.own) add(ChatMessageAction.EDIT)
        if (current.canPin) add(if (item.post.isPinned) ChatMessageAction.UNPIN else ChatMessageAction.PIN)
        if (item.own || current.canModerate) add(ChatMessageAction.REMOVE)
    }

    /** What Copy, Share and Translate use: the message as sent. */
    fun messageText(item: ChatMessageItem): String = item.post.body

    /** RN Translate: the translation sheet over the message's text. */
    fun translationModel(item: ChatMessageItem, readerLanguage: String): TranslationSheetModel =
        env.translationSheetModel(Post("", "", body = messageText(item)), readerLanguage)

    /** RN `_handleAddReaction`: adds, or removes the viewer's own; the list changes once the server agreed. */
    fun react(item: ChatMessageItem, emojiName: String) {
        val u = member ?: return
        val postId = item.post.id
        val tapped = posts.firstOrNull { it.id == postId } ?: item.post
        inTurn("$postId $emojiName") {
            try {
                // read now when the session was not in yet: a tap never just does nothing
                val viewer = viewer(u) ?: throw IllegalStateException("no chat session")
                val had = tapped.reactions.any { it.emojiName == emojiName && it.userId == viewer }
                env.chat.call(u) { env.chat.api.react(it.token, channelId, postId, emojiName, add = !had) }
                changeReactions(postId) { list ->
                    // without the viewer's own first: the connection may have told of the message with it already
                    val others = list.filter { !(it.emojiName == emojiName && it.userId == viewer) }
                    if (had) others else others + ChatReaction(emojiName, viewer, postId, env.nowMillis())
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReports.handled(e, "chatThread.react")
                env.ui.toast(REACTION_ERROR)
            }
        }
    }

    /** RN `_handleRemovePost`, after the UI's "Remove message?" confirmation. */
    fun remove(item: ChatMessageItem) {
        val u = member ?: return
        write {
            try {
                env.chat.call(u) { env.chat.api.delete(it.token, channelId, item.post.id) }
                drop(item.post.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                env.ui.toast(failure(e, L.native.chatThread.unableToRemoveMessage, "chatThread.remove"))
            }
        }
    }

    /** RN pin / unpin: "Success!" or "Error", the pinned count follows. */
    fun setPinned(postId: String, pinned: Boolean, onDone: (() -> Unit)? = null) {
        val u = member ?: return
        inTurn(postId) {
            try {
                env.chat.call(u) { env.chat.api.setPinned(it.token, channelId, postId, pinned) }
                if (!isOpen || current.join != null) return@inTurn
                ownPins[postId] = pinned
                pinnedIds = if (pinned) pinnedIds + postId else pinnedIds - postId
                change(postId) { it.copy(isPinned = pinned) }
                env.ui.toast(L.alert.success)
                onDone?.invoke()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // it may have gone in although its answer was lost: the pinned messages are counted again
                detailsOwed = true
                ErrorReports.handled(e, "chatThread.pin")
                env.ui.toast(L.alert.error)
            }
        }
    }

    private var quoteJob: Job? = null

    /**
     * The quote above a reply was tapped (an addition to RN, whose quote did nothing; owner request): the quoted
     * message is scrolled to and marked for [HIGHLIGHT_MILLIS]. One older than the loaded pages is looked for in the
     * pages before, [LOOK_BACK_PAGES] at most; one not found by then (removed, or very old) is said so.
     */
    fun openQuote(postId: String) {
        // the latest tap wins: an earlier lookup or mark is dropped (its finally takes its mark away)
        quoteJob?.cancel()
        quoteJob = scope.launch {
            var pages = 0
            while (current.items.none { it.id == postId }) {
                // a load in flight first (the older page an auto fill asked for); then the page before, if any. An
                // error left by an earlier load does not stop a new lookup: only a page this lookup asked for does
                loadJob?.join()
                if (current.items.any { it.id == postId }) break
                if (!current.hasMore || pages >= LOOK_BACK_PAGES || user == null) break
                load(refresh = false)
                loadJob?.join()
                pages++
                if (current.olderError != null) break
            }
            // the account left during the lookup: nothing to say for it
            if (user == null) return@launch
            if (current.items.none { it.id == postId }) {
                env.ui.toast(L.native.chatThread.quotedMessageNotFound)
                return@launch
            }
            setState { it.copy(scrollTo = postId, highlightId = postId) }
            try {
                delay(HIGHLIGHT_MILLIS)
            } finally {
                setState { if (it.highlightId == postId) it.copy(highlightId = null) else it }
            }
        }
    }

    /** A pinned message was tapped: scroll to it when it is loaded. */
    fun scrollToMessage(postId: String) {
        if (current.items.any { it.id == postId }) setState { it.copy(scrollTo = postId) }
    }

    // ---- members, pinned, reactors ----

    /**
     * RN OnlineUsersModal: online first, then by display name. Groups and direct messages list only their members;
     * until those are known a group falls back to the members the list knew.
     */
    fun members(): List<ChatMemberRow> {
        val ids = when {
            memberIds.isNotEmpty() -> memberIds
            current.isGroup -> listOfNotNull(current.viewerId) + groupUsers.map { it.id }
            current.isDirect -> emptyList()
            else -> lookup.keys.toList()
        }
        return ids.distinct().mapNotNull { id ->
            val u = lookup[id] ?: return@mapNotNull null
            val username = firstText(u.hiveName, u.username, u.safeNickname, u.safeName) ?: L.native.chatThread.unknown
            val display = firstText(u.safeNickname, u.safeName) ?: username
            ChatMemberRow(id, username, display, id in onlineIds, SafeTarget.account(username.lowercase()))
        }.sortedWith { a, b -> if (a.online != b.online) (if (a.online) -1 else 1) else Collate.compare(a.displayName, b.displayName) }
    }

    /** RN `{total} members • {online} online`. */
    fun membersSubtitle(rows: List<ChatMemberRow>): String =
        L.native.chatThread.membersOnline(members = if (current.memberCount > 0) current.memberCount else rows.size, online = rows.count { it.online }.toString())

    fun pinnedModel(): ChatPinnedModel = ChatPinnedModel(env, this, owner)

    fun reactorsModel(item: ChatMessageItem, emojiName: String): ChatReactorsModel =
        ChatReactorsModel(env, owner, item.post.reactions, current.viewerId, emojiName, lookup.toMap())

    internal fun userFor(id: String): ChatUser? = lookup[id]

    /** The target of a tapped link: posts and profiles open in the app, hive:// goes to the signing flow. */
    fun linkTarget(url: String): LinkTarget? = SafeTarget.external(url)

    override fun close() {
        socket.disconnect()
        if (markedAny) env.chat.refreshUnread()
        super.close()
    }

    companion object {
        internal const val SPAN_CACHE_MAX = 5_000
        const val AUTO_FILL_ROWS = 15

        /** How long a message a quote led to stays marked. */
        const val HIGHLIGHT_MILLIS = 1_500L

        /** At most this many pages are read to find a message: a quoted one, or one whose answer was lost. */
        const val LOOK_BACK_PAGES = 10

        /** How far the phone's clock and the server's may be apart where only its words and its time tell a message of the reader's. */
        const val ECHO_WINDOW_MILLIS = 30_000L
        const val SEND_BOUND_MILLIS = 30_000L
        const val TYPING_MILLIS = 5_000L
        const val TYPING_SEND_MILLIS = 2_000L
        const val PREVIEW_DEBOUNCE_MILLIS = 500L
        private const val MAX_CARD_FETCHES = 10
        val EMPTY: String get() = L.chats.threadEmpty
        val NO_MORE: String get() = L.chats.noMoreMessages
        val NEW_MESSAGES: String get() = L.chats.newMessages
        val PLACEHOLDER: String get() = L.profile.message
        val EDITING: String get() = L.chats.editingMessage
        val WIDE_MENTIONS_TITLE: String get() = L.native.chatThread.wideMentionsTitle
        val WIDE_MENTIONS_LIMITED: String get() = L.native.chatThread.wideMentionsLimited
        val REACTION_ERROR: String get() = L.chats.reactionError
        val REMOVE_TITLE: String get() = L.chats.removeMessage
        val REMOVE_BODY: String get() = L.chats.removeMessageBody
        val DM_WARNING_TITLE: String get() = L.chats.dmWarningTitle
        val DM_WARNING_BODY: String get() = L.chats.dmWarningBody
        val DM_WARNING_SETTINGS: String get() = L.chats.dmWarningSettings
        val DECRYPT_FAIL: String get() = L.alert.decryptFailAlert
    }
}

data class ChatPinnedState(val items: List<ChatPinnedRow> = emptyList(), val isLoading: Boolean = false, val error: String? = null, val loaded: Boolean = false)

/** A pinned message (RN PinnedMessagesModal): author, time, three lines. */
data class ChatPinnedRow(val post: ChatPost, val authorName: String?, val time: String, val text: String) {
    /** The name to show, in the current language when unknown. */
    val author: String get() = authorName ?: L.chats.anonymous
}

/** RN PinnedMessagesModal: loaded when shown, newest first; unpin removes the row. */
class ChatPinnedModel internal constructor(private val env: AppEnvironment, private val thread: ChatThreadModel, private val owner: String?) :
    StateModel<ChatPinnedState>(ChatPinnedState(), env.dispatchers) {
    fun start() {
        val u = owner?.takeIf { env.session.current.username == it } ?: return
        setState { it.copy(isLoading = true, error = null) }
        scope.launch {
            try {
                val posts = env.chat.call(u) { env.chat.api.pinned(it.token, thread.channelId) }
                val now = env.nowMillis()
                setState {
                    it.copy(isLoading = false, loaded = true, items = posts.map { p ->
                        val a = thread.userFor(p.userId)
                        ChatPinnedRow(p, firstText(a?.hiveName, a?.safeNickname, a?.username), if (p.timestamp != 0L) FromNow.format(minOf(p.timestamp, now), now) else "", Bidi.withoutControls(firstText(p.message, p.text).orEmpty()))
                    })
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                setState { it.copy(isLoading = false, loaded = true, error = ChatsModel.message(e, L.native.chatThread.failedToLoadPinned, "chatThread.pinned")) }
            }
        }
    }

    fun unpin(row: ChatPinnedRow) = thread.setPinned(row.post.id, false) {
        setState { s -> s.copy(items = s.items.filter { it.post.id != row.post.id }) }
    }

    companion object {
        val TITLE: String get() = L.chats.pinnedMessages
        val EMPTY: String get() = L.chats.noPinnedMessages
    }
}

data class ChatReactorsState(
    val tabs: List<GroupedReaction> = emptyList(),
    val selected: String? = null,
    val rows: List<ChatReactorRow> = emptyList(),
)

/** One person in the who-reacted sheet: "You", "@name" or "Someone" while unknown. */
data class ChatReactorRow(val userId: String, val label: String, val account: String?)

/** RN chatReactorsSheet: one tab per emoji, the viewer first, unknown reactors looked up once. */
class ChatReactorsModel internal constructor(
    private val env: AppEnvironment,
    private val owner: String?,
    reactions: List<ChatReaction>,
    private val viewerId: String?,
    initialEmoji: String,
    lookup: Map<String, ChatUser>,
) : StateModel<ChatReactorsState>(ChatReactorsState(), env.dispatchers) {
    private val users = lookup.toMutableMap()

    init {
        val tabs = ChatGroups.reactions(reactions, viewerId)
        setState { ChatReactorsState(tabs, initialEmoji.takeIf { e -> tabs.any { it.emojiName == e } } ?: tabs.firstOrNull()?.emojiName) }
        rebuild()
    }

    fun start() {
        val u = owner?.takeIf { env.session.current.username == it } ?: return
        val missing = ChatGroups.missingUserIds(current.tabs.flatMap { it.userIds }, users.keys)
        if (missing.isEmpty()) return
        scope.launch {
            try {
                env.chat.call(u) { env.chat.api.usersByIds(it.token, missing) }.forEach { users[it.id] = it }
                rebuild()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReports.quiet(e, "chatGroups.users")
            }
        }
    }

    fun select(emojiName: String) {
        setState { it.copy(selected = emojiName) }
        rebuild()
    }

    private fun rebuild() {
        val tab = current.tabs.firstOrNull { it.emojiName == current.selected } ?: current.tabs.firstOrNull()
        val ids = tab?.userIds.orEmpty().sortedBy { if (it == viewerId) 0 else 1 }
        setState {
            it.copy(rows = ids.map { id ->
                val name = users[id]?.let { u -> ChatGroups.userName(u) }?.takeIf { n -> n.isNotEmpty() }
                val label = when {
                    id == viewerId -> L.native.chatThread.you
                    name != null -> "@$name"
                    else -> L.native.chatThread.someone
                }
                ChatReactorRow(id, label, name?.let { n -> SafeTarget.account(n.lowercase()) })
            })
        }
    }

    companion object {
        val TITLE: String get() = L.native.chatThread.title
    }
}
