package com.ecency.core.app

import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/** The questions whose yes works now. */
data class QuestionsState(private val ready: Set<Long> = emptySet()) {
    /** Whether the yes of question [id] works; the screens draw its button disabled until then. */
    fun takesYes(id: Long): Boolean = id in ready
}

/**
 * The questions the app asks the user for someone else, whoever puts them: a link ([AuthLinkModel]) or a page's
 * request ([DappBrowserModel]), and the one about a payment made again ([SigningPrompt.SendAgain]). Each has an id of
 * its own, which its answer carries, and a yes counts only once the question was in view for [WAIT_MILLIS], so there is
 * time to read it. A no always counts.
 *
 * The screens say when a question comes up ([comesUp]), when it stands still ([shown]) and when it left ([gone]).
 * Whatever changes in front of the user starts the moment again: another question, the PIN pad or a signing prompt
 * that came or went, the app coming back to the front, a yes that came too early.
 */
class Questions internal constructor(private val env: AppEnvironment) : StateModel<QuestionsState>(QuestionsState(), env.dispatchers) {
    private var lastId = 0L

    /** The questions on the screen, and whether each stands still. */
    private val onScreen = mutableMapOf<Long, Boolean>()
    private var wait: Job? = null

    internal fun nextId(): Long = ++lastId

    /** The user has something to answer: a page or a post then asks nothing (its request is refused, not kept). */
    internal val isOpen: Boolean get() = onScreen.isNotEmpty() || env.signing.current.prompt != null

    /** Question [id] came up; what it is on may still slide in. */
    fun comesUp(id: Long) {
        if (id in onScreen) return
        onScreen[id] = false
        waitAgain()
    }

    /** Question [id] is in view, all of it was, and it stands still. */
    fun shown(id: Long) {
        if (onScreen[id] == true) return
        onScreen[id] = true
        waitAgain()
    }

    /** Question [id] was answered, or is off the screen. */
    fun gone(id: Long) {
        if (onScreen.remove(id) != null) waitAgain()
    }

    /** Whether a yes to question [id] counts now. */
    internal fun takesYes(id: Long): Boolean = current.takesYes(id).also { if (!it) waitAgain() }

    internal fun waitAgain() {
        wait?.cancel()
        setState { QuestionsState() }
        if (onScreen.isEmpty()) return
        wait = scope.launch {
            combine(env.signing.state, env.appLock.state) { signing, lock ->
                (signing.prompt != null) to (lock.prompt != null || lock.biometricOffer || lock.hidesContent)
            }.distinctUntilChanged().collectLatest {
                setState { QuestionsState() }
                delay(WAIT_MILLIS)
                setState { QuestionsState(onScreen.filterValues { it }.keys) }
            }
        }
    }

    companion object {
        /** Time to see that a question came up or changed, and little enough not to be in the way of a user who reads it. */
        const val WAIT_MILLIS = 1_000L
    }
}
