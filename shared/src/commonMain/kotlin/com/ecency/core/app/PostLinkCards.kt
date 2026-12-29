package com.ecency.core.app

import com.ecency.core.api.model.Post
import com.ecency.core.render.ImageProxy
import com.ecency.core.render.blocks.Block
import com.ecency.core.render.blocks.LinkCard
import com.ecency.core.render.blocks.LinkTarget
import com.ecency.core.render.blocks.LinksMeta
import com.ecency.core.render.blocks.SafeTarget
import com.ecency.core.render.methods.isFatal
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * The post link cards read so far, by "author/permlink"; [plain]: reads that ended without a card. [mutes] changes with
 * the reader's mutes, so cards drawn from [PostLinkCards.card] redraw at once.
 */
data class PostLinkCardsState(val cards: Map<String, LinkCard> = emptyMap(), val plain: Set<String> = emptySet(), val mutes: Int = 0)

/**
 * Post link cards (#3705): the linked post is read (`bridge.get_post`) when its card is first shown, and its title,
 * summary and thumbnail kept for the session; they replace the linking post's `links_meta` text, which only shows,
 * unverified, until then (RN `linkPreview.tsx` read the post whenever `links_meta` had no full entry; the website
 * reads it always). The summary is the feed card's (`PostBodyRenderer.summary`), the thumbnail the feed card's image
 * at [THUMB_PX]. At most [MAX_READS] are read and built at once.
 *
 * A missing or muted post, or one without a title, ends [isPlain]: the plain card (author and permlink), never the
 * linking post's text, and it is not read again; a failed read is read again the next time its card shows. What the
 * reader decides later applies at once: an author they mute gets the plain card (nothing of theirs is read until they are
 * unmuted), and an NSFW post's thumbnail shows only while the NSFW setting is "Always show".
 */
class PostLinkCards internal constructor(private val env: AppEnvironment) :
    StateModel<PostLinkCardsState>(PostLinkCardsState(), env.dispatchers) {
    private val reads = Semaphore(MAX_READS)

    /** Read, being read, or answered without a card. */
    private val asked = mutableSetOf<String>()

    /** Shown while the reader had their author muted. */
    private val held = mutableSetOf<LinkTarget.Post>()

    /** Cards of NSFW posts: their thumbnail follows the NSFW setting when served. */
    private val nsfw = mutableSetOf<String>()

    init {
        // a mute applies to cards already on screen: their views redraw from the changed state
        scope.launch {
            env.events.collect { e ->
                if (e is AppEvent.AuthorMuted || e is AppEvent.AuthorUnmuted || e is AppEvent.MutesLoaded) {
                    setState { it.copy(mutes = it.mutes + 1) }
                    held.filter { it.author !in env.mutedAuthors }.forEach { read(it) }
                }
            }
        }
    }

    /** The card of [author]/[permlink] once read; null while it is read, and for [isPlain]. */
    fun card(author: String, permlink: String): LinkCard? {
        if (author in env.mutedAuthors) return null
        val key = LinksMeta.key(author, permlink)
        val card = current.cards[key] ?: return null
        return if (key in nsfw && NsfwMode.of(env.prefs) != NsfwMode.SHOW) card.copy(image = null) else card
    }

    /** The read ended without a card, or the reader muted the author: the plain card. */
    fun isPlain(author: String, permlink: String): Boolean =
        author in env.mutedAuthors || LinksMeta.key(author, permlink) in current.plain

    /** What [preview] draws: its post's card once read, the linking post's own words until then, null for the plain card. */
    fun cardOf(preview: Block.PostPreview): LinkCard? =
        if (isPlain(preview.author, preview.permlink)) null else card(preview.author, preview.permlink) ?: preview.card

    /** [cardOf] now and on each change of it: a body full of cards is not redrawn for every post read. */
    fun cardUpdates(preview: Block.PostPreview): Flow<LinkCard?> = state.map { cardOf(preview) }.distinctUntilChanged()

    /** The card of [author]/[permlink] is on screen: its post is read once. */
    fun shown(author: String, permlink: String) {
        SafeTarget.post(author, permlink)?.let(::read)
    }

    private fun read(post: LinkTarget.Post) {
        val key = LinksMeta.key(post.author, post.permlink)
        if (!asked.add(key)) return
        scope.launch {
            try {
                reads.withPermit {
                    // here and not before: the reader may mute the author while the read waits for its turn
                    if (post.author in env.mutedAuthors) {
                        held += post
                        asked -= key
                    } else {
                        held -= post
                        keep(key, env.api.posts.getPost(post.author, post.permlink, observer = null)?.let { card(it) })
                    }
                }
            } catch (t: Throwable) {
                asked -= key
                if (isFatal(t)) throw t
                ErrorReports.quiet(t, "postLinkCards.read")
            }
        }
    }

    /** The card of [p] and whether it is NSFW; null for a post that has none. */
    private suspend fun card(p: Post): Pair<LinkCard, Boolean>? {
        if (p.isMuted || p.title.isBlank()) return null
        return withContext(env.dispatchers.render) {
            val renderer = env.renderer
            val image = renderer.cardImage(p)?.let { ImageProxy(env.proxyBase).proxify(it, THUMB_PX, THUMB_PX) }
                ?.takeIf { it.startsWith("${env.proxyBase}/") }
            LinkCard(p.title.trim(), renderer.summary(p), image) to NsfwMode.isNsfw(p)
        }
    }

    private fun keep(key: String, read: Pair<LinkCard, Boolean>?) {
        if (read == null) {
            setState { it.copy(plain = it.plain + key) }
        } else {
            if (read.second) nsfw += key
            setState { it.copy(cards = it.cards + (key to read.first)) }
        }
    }

    companion object {
        const val MAX_READS = 3

        /** The thumbnail's side in pixels: the cards draw it at 64 points, 3x on most phones. */
        const val THUMB_PX = 192
    }
}
