package com.ecency.core.app

import com.ecency.core.api.HiveApi
import com.ecency.core.api.model.Relationship
import com.ecency.core.api.repository.AccountRepository
import kotlinx.coroutines.Job
import kotlinx.coroutines.withTimeoutOrNull

/** What a button says it does to an account (SDK RelationChange): so also when the relation was changed elsewhere since. */
internal enum class RelationChange { FOLLOW, UNFOLLOW, MUTE, UNMUTE }

/**
 * What accounts of this device do to others. The chain keeps one state per pair (follow, mute or none) and each change
 * writes the whole of it, as SDK useAccountRelationsUpdate: a follow ends a mute and a mute ends a follow, while an
 * unfollow leaves a mute and an unmute leaves a follow, so those two depend on what is there now. Main thread only.
 */
internal class Relations(private val hive: HiveApi, private val monotonicMillis: () -> Long) {
    private class Own(val relation: Relationship, val at: Long)

    private val own = mutableMapOf<Pair<String, String>, Own>()

    private class Turn(var startedAt: Long = 0) {
        val started = Job()
        val ended = Job()
    }

    private val turns = mutableMapOf<Pair<String, String>, Turn>()

    /**
     * Runs the changes of one pair one after the other, those of two screens too (SDK inTurn): [change] works out what it
     * sends, sends it and says what it left ([changed]). One waits 15 s at most for the one before it: a signature that was
     * handed to another app may never be answered.
     */
    suspend fun <T> inTurn(follower: String, following: String, change: suspend () -> T): T {
        val pair = follower to following
        val before = turns[pair]
        val turn = Turn()
        turns[pair] = turn
        try {
            if (before != null) {
                before.started.join()
                withTimeoutOrNull(TURN_MILLIS - (monotonicMillis() - before.startedAt)) { before.ended.join() }
            }
            turn.startedAt = monotonicMillis()
            turn.started.complete()
            return change()
        } finally {
            turn.started.complete()
            turn.ended.complete()
            if (turns[pair] === turn) turns.remove(pair)
        }
    }

    /** [follower] just made it [relation] here. */
    fun changed(follower: String, following: String, relation: Relationship) {
        own.entries.removeAll { !it.value.isRecent() }
        own[follower to following] = Own(relation, monotonicMillis())
    }

    /** As it was left here a moment ago, else as a node answers: one may still have the state from before. */
    suspend fun now(follower: String, following: String): Relationship =
        own[follower to following]?.takeIf { it.isRecent() }?.relation ?: hive.relationship(follower, following)

    /** What [change] makes of it. Throws when it depends on the relation and that cannot be read: nothing is sent then. */
    suspend fun after(change: RelationChange, follower: String, following: String): Relationship = when (change) {
        RelationChange.FOLLOW -> Relationship(follows = true)
        RelationChange.MUTE -> Relationship(ignores = true)
        RelationChange.UNFOLLOW -> Relationship(ignores = now(follower, following).ignores)
        RelationChange.UNMUTE -> Relationship(follows = now(follower, following).follows)
    }

    private fun Own.isRecent() = monotonicMillis() - at in 0 until AccountRepository.INDEXING_LAG_MILLIS

    private companion object {
        const val TURN_MILLIS = 15_000L
    }
}
