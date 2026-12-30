package com.ecency.core.api.model

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max

/** Why content is de-emphasized; mirrors @ecency/sdk ContentModerationReason. */
enum class ModerationReason {
    /** `stats.gray` / `stats.hide` from hivemind (community or observer mutes). */
    MOD_MUTED,

    /** Heavily downvoted by enough distinct accounts. */
    DOWNVOTED,

    /** Low-reputation author posting an outbound promotional link. */
    LOW_TRUST,
}

/** Reputation as the app shows it (the SDK's accountReputation / the app's parseReputation). */
object Reputation {
    /** Values already on the 0-100 scale are floored; raw chain values are scaled, then floored. */
    fun display(input: Double): Int {
        if (!input.isFinite()) return 25
        if (abs(input) > 0 && abs(input) <= 100) return floor(input).toInt()
        if (input == 0.0) return 25
        val level = max(log10(abs(input)) - 9, 0.0) * (if (input < 0) -1 else 1)
        return floor(level * 9 + 25).toInt()
    }
}

/** The SDK's getContentModerationReason, same thresholds and precedence. */
object Moderation {
    /** Sum of rshares below which a post counts as heavily downvoted. */
    const val HIDDEN_POST_RSHARES_THRESHOLD = -10_000_000_000L

    /** Downvoting is only conclusive once enough accounts have voted. */
    const val HIDDEN_POST_MIN_VOTES = 5

    /** Reputation below which an author counts as low-trust. */
    const val LOW_TRUST_REPUTATION_THRESHOLD = 30

    /**
     * @param rawReputation the entry's author_reputation as sent, null when absent (an unknown
     * reputation is not evidence of anything, so it never makes content low-trust).
     */
    fun reason(stats: PostStats, netRshares: Long, rawReputation: Double?, body: String): ModerationReason? = when {
        stats.gray || stats.hide -> ModerationReason.MOD_MUTED
        netRshares < HIDDEN_POST_RSHARES_THRESHOLD && stats.totalVotes >= HIDDEN_POST_MIN_VOTES -> ModerationReason.DOWNVOTED
        rawReputation != null && Reputation.display(rawReputation) < LOW_TRUST_REPUTATION_THRESHOLD && hasExternalLink(body) ->
            ModerationReason.LOW_TRUST
        else -> null
    }

    /** The body links out of the Hive/Ecency ecosystem (pictures do not count). */
    fun hasExternalLink(body: String): Boolean = ExternalLinks.has(body)
}
