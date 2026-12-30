package com.ecency.core.app

import com.ecency.core.l10n.L
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException

data class TagFollowState(
    /** RN hides the row for guests and for names that are not followable tags. */
    val visible: Boolean = false,
    val following: Boolean = false,
    val busy: Boolean = false,
) {
    val hint: String
        get() = if (following) L.favoriteTags.followingHint else L.favoriteTags.hint
    val buttonLabel: String get() = if (following) L.waves.following else L.user.follow
}

/**
 * RN FollowTagButton on the tag screen: Ecency's followed tags (`favorite-tags`). The row belongs to the account that
 * reads: it comes once the stored session is known, and an account change asks again.
 */
class TagFollowModel internal constructor(private val env: AppEnvironment, rawTag: String) :
    StateModel<TagFollowState>(TagFollowState(), env.dispatchers) {
    val tag: String? = normalize(rawTag)
    private var check: Job? = null
    private var write: Job? = null

    init {
        scope.launch {
            env.events.collect { event ->
                if (event !is AppEvent.SessionChanged) return@collect
                setState { TagFollowState() }
                load()
            }
        }
    }

    /** Asks whether the tag is followed, each time the screen shows; not while a tap is on its way, whose outcome says it. */
    fun start() {
        if (write?.isActive != true) load()
    }

    private fun load() {
        val t = tag ?: return
        check?.cancel()
        // undispatched: a known reader's row is there with the screen's first frame
        check = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            env.session.awaitLoaded()
            val user = env.session.current.username ?: return@launch setState { TagFollowState() }
            setState { it.copy(visible = true, busy = true) }
            val followed = try {
                env.accountApi.isFavoriteTag(user, t)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReports.quiet(e, "tagFollow.load")
                // what the row says stays: "not followed" before the first answer, else what was read or done here
                current.following
            }
            setState { it.copy(following = followed, busy = false) }
        }
    }

    /** Follows or unfollows; it goes through and is said also when the screen is left meanwhile ([finish]). */
    fun toggle() {
        val user = env.session.current.username ?: return
        val t = tag ?: return
        val s = current
        if (s.busy || !s.visible) return
        val follow = !s.following
        setState { it.copy(busy = true, following = follow) }
        write = finish(env) {
            val done = try {
                if (follow) env.accountApi.addFavoriteTag(user, t) else env.accountApi.deleteFavoriteTag(user, t)
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReports.handled(e, "tagFollow.toggle")
                false
            }
            // the row shows another account by now: this outcome is not its own
            if (env.session.current.username != user) return@finish
            setState { it.copy(busy = false, following = if (done) follow else !follow) }
            env.ui.toast(if (!done) PostActionsModel.FAIL else if (follow) L.favoriteTags.added else L.favoriteTags.removed)
        }
    }

    companion object {
        private val TAG = Regex("^[a-z0-9-]{1,32}$")
        private val COMMUNITY = Regex("^hive-\\d+$")

        /** RN normalizeTag. */
        fun normalize(raw: String): String? {
            val t = raw.trim().lowercase().removePrefix("#")
            return t.takeIf { TAG.matches(it) && !COMMUNITY.matches(it) }
        }
    }
}
