package com.ecency.core.app

import com.ecency.core.api.model.PostKey

/** Which remembered weight the vote sheet opens at (RN `PostTypes` in upvotePopover). */
enum class VoteKind { POST, COMMENT, WAVE }

/**
 * The vote sheet's remembered weights (#3779, RN upvotePopover `postUpvotePercent`, `commentUpvotePercent`,
 * `waveUpvotePercent`): a vote keeps its weight, in whole percent of both directions, for its own kind only, so a post
 * voted at 30 % and a comment at 10 % open the next post at 30 % and the next comment at 10 %. RN starts each at
 * 100 %. A wave is a reply too, so it is told apart first, by its parent as RN commentsView does ([PostCard.isWave])
 * or because a Waves list showed it ([WavesService.isWave]), and keeps the weight Waves always kept; a comment is any
 * other reply ([PostCard.isComment]). Device settings, not account data: a wipe keeps them.
 */
class VoteWeights internal constructor(private val prefs: () -> Prefs, private val waves: WavesService) {
    fun kindOf(card: PostCard): VoteKind = kindOf(card.key, card.isComment, card.isWave)

    /** [key]'s kind, for a vote button that has the key and the card's flags but not the card (iOS). */
    fun kindOf(key: PostKey, isComment: Boolean, isWave: Boolean): VoteKind = when {
        isWave || waves.isWave(key) -> VoteKind.WAVE
        isComment -> VoteKind.COMMENT
        else -> VoteKind.POST
    }

    /** The weight [card]'s vote sheet opens at, 1..100. */
    fun percentFor(card: PostCard): Double = percent(kindOf(card))

    fun percent(kind: VoteKind): Double = when (kind) {
        VoteKind.WAVE -> waves.voteWeightPercent
        else -> prefs().getString(key(kind))?.toDoubleOrNull()?.takeIf(::inRange) ?: 100.0
    }

    /** A vote on [card] at [percent] (its absolute value: both directions share the weight, as RN). */
    fun remember(card: PostCard, percent: Double) = remember(kindOf(card), percent)

    fun remember(kind: VoteKind, percent: Double) {
        if (!inRange(percent)) return
        when (kind) {
            VoteKind.WAVE -> waves.voteWeightPercent = percent
            else -> prefs().putString(key(kind), percent.toString())
        }
    }

    /**
     * Up to 4.0.0 each app kept one weight for posts and comments in its own storage: it seeds both once, so nobody
     * is put back to 100 %. A weight already remembered is never overwritten; null (none kept) changes nothing.
     */
    fun adoptEarlier(percent: Double?) {
        if (percent == null || !inRange(percent)) return
        for (kind in listOf(VoteKind.POST, VoteKind.COMMENT)) if (prefs().getString(key(kind)) == null) remember(kind, percent)
    }

    private fun inRange(percent: Double) = percent > 0 && percent <= 100

    private fun key(kind: VoteKind) = if (kind == VoteKind.COMMENT) COMMENT_KEY else POST_KEY

    companion object {
        const val POST_KEY = "vote.postPercent"
        const val COMMENT_KEY = "vote.commentPercent"
    }
}
