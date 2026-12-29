package com.ecency.core.app

import com.ecency.core.l10n.L
import com.ecency.core.render.methods.orFallback
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

/**
 * Where the app layer runs its work. [main] owns every state change (the UI thread on both
 * platforms); [render] parses and lays out post bodies; [io] is for blocking platform calls.
 * Tests pass one test dispatcher for all three.
 */
class AppDispatchers(
    val main: CoroutineDispatcher,
    val render: CoroutineDispatcher,
    val io: CoroutineDispatcher,
) {
    companion object {
        /** Main thread, Default for rendering, IO for the vault. */
        fun platform(): AppDispatchers = AppDispatchers(Dispatchers.Main, Dispatchers.Default, Dispatchers.IO)
    }
}

/**
 * What [build] makes of [items] for a list, each on its own on the render threads: one that cannot be made is left out
 * and reported as [where], never the whole list, and between two a cancelled load stops and other work gets its turn.
 */
internal suspend fun <T, R : Any> AppDispatchers.rows(items: List<T>, where: String, build: suspend (T) -> R?): List<R> = withContext(render) {
    items.mapNotNull {
        yield()
        orFallback(null, where) { build(it) }
    }
}

/** A running subscription; [close] stops it. Safe to call more than once. */
class Closeable internal constructor(private val job: Job) {
    fun close() = job.cancel()

    val isClosed: Boolean get() = !job.isActive
}

/**
 * Base of every view model: an immutable [S] in a [StateFlow], changed only on [AppDispatchers.main].
 *
 * Compose collects [state] (`collectAsState()`); Swift calls [watch], which delivers the current
 * state at once and then every change on the main thread, and keeps the returned [Closeable] for
 * as long as the view lives. [close] cancels everything the model started.
 */
abstract class StateModel<S : Any>(initial: S, protected val dispatchers: AppDispatchers) {
    protected val scope: CoroutineScope = CoroutineScope(SupervisorJob() + dispatchers.main)

    private val mutableState = MutableStateFlow(initial)

    val state: StateFlow<S> = mutableState.asStateFlow()

    /** The state right now. */
    val current: S get() = mutableState.value

    fun watch(onEach: (S) -> Unit): Closeable = Closeable(scope.launch { state.collect { onEach(it) } })

    protected fun setState(transform: (S) -> S) = mutableState.update(transform)

    /** The screen is gone: nobody sees this state any more. */
    internal val isClosed: Boolean get() = !scope.isActive

    /**
     * Runs a [write] the user asked for to its end: in the app's scope, so leaving the screen ([close]) does not stop it
     * and it neither gets lost nor goes out without a word. It keeps to the account it was asked of and says how it went
     * where the user is by then: in [AppEnvironment.ui] ([tell]), a failure through [alertOrToast]. What it still puts into the
     * state of a closed model nobody sees.
     */
    internal fun finish(env: AppEnvironment, write: suspend CoroutineScope.() -> Unit): Job = env.background.launch(block = write)

    /**
     * What this screen's alert shows about the failed write of [user]: [error], or null when it is not the screen's to
     * say. The screen is gone: the app's toast says it. The user closed the prompt, or another account is signed in by
     * now: nothing does.
     */
    internal fun alertOrToast(env: AppEnvironment, user: String?, error: AppError): AppError? = when {
        error.kind == ErrorKind.CANCELLED || env.session.current.username != user -> null
        isClosed -> null.also { env.ui.toast(L.native.profileSheet.fail(message = error.text), error) }
        else -> error
    }

    /** Says [text] about a write of [user] that ended; nothing when another account is signed in by now. */
    internal fun tell(env: AppEnvironment, user: String?, text: String) {
        if (env.session.current.username == user) env.ui.toast(text)
    }

    /** Stops all work but a write on its way ([finish]). The model must not be used afterwards. */
    open fun close() = scope.cancel()
}
