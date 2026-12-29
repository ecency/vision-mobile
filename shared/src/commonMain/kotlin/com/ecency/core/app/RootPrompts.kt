package com.ecency.core.app

import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * The prompts that open by themselves over the app's root, in the order they get their turn: a session that expired, the
 * question about a stored owner key, a notice about an account's keys, the update prompt, an announcement, the email
 * digest offer after a first post. The store rating prompt is the system's own and is asked for last
 * ([RootPromptsModel.mayAskForRating]).
 */
enum class RootPrompt { SESSION_EXPIRED, OWNER_KEY, ACCOUNT_NOTICE, UPDATE, ANNOUNCEMENT, DIGEST }

data class RootPromptState(
    /** The one prompt the apps draw now; null: none (also while locked and before the terms are accepted). */
    val prompt: RootPrompt? = null,
)

/** The one ordering rule of the root prompts, apart from the model so it can be read and tested on its own. */
object RootPromptRule {
    /**
     * - [blocked] (the app is locked, the welcome screen's terms are not accepted yet, a PIN pad or the keys screen
     *   is up, see [RootPromptsModel]): nothing shows;
     * - the prompt on screen ([showing]) stays until it is answered: a later one never replaces it, whatever its rank;
     * - nothing opens over an open sheet ([AppEnvironment.sheetOpened]), which it would close with what was typed in it;
     * - otherwise the first of [pending] in [RootPrompt]'s order.
     */
    fun pick(showing: RootPrompt?, blocked: Boolean, sheetOpen: Boolean, pending: Set<RootPrompt>): RootPrompt? = when {
        blocked -> null
        showing != null && showing in pending -> showing
        sheetOpen -> null
        else -> RootPrompt.entries.firstOrNull { it in pending }
    }

    /** The system's rating prompt only goes over an app that is in front, unlocked, past its terms and shows no other prompt. */
    fun mayAskForRating(blocked: Boolean, foreground: Boolean, pending: Set<RootPrompt>): Boolean = !blocked && foreground && pending.isEmpty()
}

/**
 * Which root prompt shows. The models of the prompts keep deciding whether they have something to say; this one
 * decides whose turn it is ([RootPromptRule]), so two never show at once and none shows over the lock screen, a PIN pad,
 * the keys screen, an open sheet or the welcome screen (closed until the app's root reports it done,
 * [AppEnvironment.setWelcomeDone]). Both apps draw only [RootPromptState.prompt]. One per app.
 */
class RootPromptsModel internal constructor(private val env: AppEnvironment) : StateModel<RootPromptState>(RootPromptState(), env.dispatchers) {
    init {
        scope.launch {
            // two at a time on purpose: a 5-flow combine's lambda (Function6) crashes the Kotlin/Native 2.3.10 compiler
            // for every arm64 Apple target ("IrClassSymbolImpl is already bound"); the release archive cannot link
            env.appLock.state.combine(env.accountNotices.state) { _, _ -> }
                .combine(env.ownerKeys.state) { _, _ -> }
                .combine(env.updates.state) { _, _ -> }
                .combine(env.announcements.state) { _, _ -> }
                .combine(env.digest.state) { _, _ -> }
                .combine(env.welcomeDone) { _, _ -> }
                .combine(env.storageReset.state) { _, _ -> }
                .combine(env.keysScreens) { _, _ -> }
                .combine(env.push.asksPermission) { _, _ -> }
                .combine(env.sheets) { _, _ -> }
                .combine(env.session.state) { _, _ -> }
                .collect { evaluate() }
        }
    }

    /** The app's one model: screens do not own it. */
    override fun close() {}

    /**
     * No prompt opens by itself: while locked or before the lock state is read, before the welcome screen is done,
     * over any PIN pad (the confirmation before the keys or a link, the settings flows), over the keys screen
     * (private keys may be on it) and under the "sign in again" prompt of a reset secure storage. The owner key
     * question stays under the PIN pad it asked for itself.
     */
    private val blocked: Boolean
        get() = env.appLock.current.let { it.hidesContent || it.prompt != null && !(it.isVerifying && env.ownerKeys.current.isOpening) } ||
            !env.welcomeDone.value || env.keysScreens.value > 0 || env.storageReset.current.needed

    private fun pending(): Set<RootPrompt> = buildSet {
        if (env.session.current.expiredSession != null) add(RootPrompt.SESSION_EXPIRED)
        if (env.ownerKeys.current.question != null) add(RootPrompt.OWNER_KEY)
        if (env.accountNotices.current.notice != null) add(RootPrompt.ACCOUNT_NOTICE)
        if (env.updates.current.prompt != null) add(RootPrompt.UPDATE)
        if (env.announcements.current.prompt != null) add(RootPrompt.ANNOUNCEMENT)
        if (env.digest.current.open) add(RootPrompt.DIGEST)
    }

    /**
     * The owner key question does not open over the system's own question about notifications, nor over what the lock has
     * to say: after an update those come first. Once it shows it stays, as the pad it opens may have something to say too.
     */
    private val ownerKeyWaits: Boolean
        get() = current.prompt != RootPrompt.OWNER_KEY && (env.push.asksPermission.value || env.appLock.current.notice != null)

    private fun evaluate() {
        val ready = if (ownerKeyWaits) pending() - RootPrompt.OWNER_KEY else pending()
        setState { RootPromptState(RootPromptRule.pick(it.prompt, blocked, env.sheets.value > 0, ready)) }
        // a private key is on screen only while its question is
        if (current.prompt != RootPrompt.OWNER_KEY) env.ownerKeys.hide()
    }

    /** Asked at the moment the rating prompt would open; false leaves the one request unspent for a later time. */
    fun mayAskForRating(): Boolean = RootPromptRule.mayAskForRating(blocked, env.isForeground, pending())
}
