package com.ecency.core.app

import com.ecency.core.api.broadcast.Amounts
import com.ecency.core.api.broadcast.WalletOps
import com.ecency.core.api.wallet.Vests
import com.ecency.core.api.wallet.WalletAccount
import com.ecency.core.api.wallet.WithdrawRoute
import com.ecency.core.auth.OperationAuthority
import com.ecency.core.hive.ChainTime
import com.ecency.core.l10n.Bidi
import com.ecency.core.l10n.L
import com.ecency.core.l10n.LocaleFormat
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.floor
import kotlin.math.round

/** RN en-US copy of the delegate and power down screens. */
object StakeCopy {
    val DELEGATE: String get() = L.wallet.delegate
    val AMOUNT_HP: String get() = L.transfer.amountHp
    val REMAIN_HP: String get() = L.transfer.remainHp
    val REVIEW: String get() = L.transfer.review
    val CONFIRM_TITLE: String get() = L.transfer.confirm
    val INVALID_AMOUNT: String get() = L.qr.invalidAmount
    val INVALID_AMOUNT_DESC: String get() = L.transfer.invalidAmountDesc

    /** hived's delegation minimums in HP (issue #3817). */
    fun delegationMinimum(min: String, step: String): String = L.native.stake.delegationMinimum(min = min, step = step)

    /** A change under hived's step: the totals that pass, up and down (issue #3817). */
    fun delegationChange(to: String, current: String, step: String, up: String, min: String, down: String): String =
        L.native.stake.delegationChange(to = to, current = current, step = step, up = up, min = min, down = down)

    /** The same when no decrease passes (it would leave less than the minimum): more, or 0. */
    fun delegationChangeUpOnly(to: String, current: String, step: String, up: String): String =
        L.native.stake.delegationChangeUpOnly(to = to, current = current, step = step, up = up)

    /** The same when no increase fits what the account can delegate: less, or 0. */
    fun delegationChangeDownOnly(to: String, current: String, step: String, min: String, down: String): String =
        L.native.stake.delegationChangeDownOnly(to = to, current = current, step = step, min = min, down = down)

    /** The same when neither fits: only 0 ends it. */
    fun delegationChangeZeroOnly(to: String, current: String, step: String): String =
        L.native.stake.delegationChangeZeroOnly(to = to, current = current, step = step)

    /** The current delegation confirmed unchanged. */
    fun delegationUnchanged(to: String, hp: Double): String = L.native.stake.delegationUnchanged(to = to, current = StakeMath.hpDisplay(hp))

    /** The review's line when the current delegation could not be read. */
    fun unknownCurrent(to: String): String = L.native.stake.unknownCurrent(to = to)
    val ALREADY_DELEGATED: String get() = L.transfer.alreadyDelegated

    /** "Already delegated to @bob  12.345 HP"; [hp] is the amount as shown, the ticker stays. */
    fun alreadyDelegatedTo(recipient: String, hp: String): String = L.native.stake.alreadyDelegatedTo(recipient = recipient) + "  " + hp + " HP"
    val POWER_DOWN: String get() = L.wallet.powerDown
    val POWERING_DOWN: String get() = L.transfer.poweringDown
    val POWERING_DOWN_SUB: String get() = L.transfer.poweringDownSubheading
    val ESTIMATED_WEEKLY: String get() = L.transfer.estimatedWeekly
    val STOP: String get() = L.transfer.stop
    val STOP_INFORMATION: String get() = L.transfer.stopInformation
    val WITHDRAW_ACCOUNTS: String get() = L.transfer.withdrawAccounts
    val SAME_USER: String get() = L.alert.sameUser
    val ADD_ROUTE_FAILED: String get() = L.alert.addWithdrawRouteFailed
    val REMOVE_ROUTE_FAILED: String get() = L.alert.removeWithdrawRouteFailed
    val ROUTES_UNREAD: String get() = L.native.stake.routesUnread
    val AUTO_VESTS: String get() = L.transfer.autoVests
    val PERCENT: String get() = L.transfer.percent

    fun confirmSummary(hp: String, vests: String, to: String) = L.native.stake.confirmSummary(hp = hp, vests = vests, to = to)

    fun overwrite(prev: String) = L.transfer.confirmSummaryPara(prev = prev)

    /** The percent typed for a withdraw account, in the digits of any keyboard; 0 when it is none from 1 to 100. */
    fun typedPercent(text: String): Int {
        if (text.length > 3) return 0
        val percent = text.fold(0) { sum, c -> sum * 10 + (c.digitToIntOrNull() ?: return 0) }
        return if (percent <= 100) percent else 0
    }

    /** A withdraw route's part as shown: "25.0%". */
    fun routePercent(route: WithdrawRoute): String = LocaleFormat.percent(route.percent / 100.0, 1, 1)

    fun nextPowerDown(days: Long, hp: String) = L.native.plurals.transfer.poweringDownInfo(days = days.toInt(), hp = hp)

    fun weekly(hive: String) = L.native.stake.weekly(hive = hive)
}

/** RN conversions: HP to 3 decimals (toFixed), VESTS to 6. */
internal object StakeMath {
    /** A typed HP amount through the one amount reading ([com.ecency.core.api.broadcast.Dec]): ".5" is 0.5, "1e3" is nothing. */
    fun hp(text: String): Double? = com.ecency.core.api.broadcast.Dec.of(text)?.toString()?.toDouble()

    /** What an HP field keeps: comma to dot, 3 decimals, and only amount text. */
    fun typedHp(previous: String, text: String): String {
        val t = Amounts.typed(text, 3)
        return if (t.isEmpty() || t == "." || com.ecency.core.api.broadcast.Dec.of(t) != null) t else previous
    }

    /** HP as field text and as quoted in a confirmation of what is signed: POSIX, 3 decimals. */
    fun hpText(hp: Double): String = Num.fixed(hp, 3)

    /** HP shown to the user: 3 decimals in the app language (toFixed, no grouping, as RN). */
    fun hpDisplay(hp: Double): String = LocaleFormat.toFixed(hp, 3)

    fun vestsText(vests: Double): String {
        val units = round(vests * 1e6).toLong().coerceAtLeast(0)
        return com.ecency.core.api.wallet.WalletApi.naiText(units, 6)
    }

    /** RN availableVestingShares: own VESTS minus delegated, minus what a running power down still takes. */
    fun availableVests(a: WalletAccount): Double {
        val left = if (a.isPoweringDown) (a.toWithdraw - a.withdrawn) / 1e6 else 0.0
        return Vests.amount(a.vestingShares) - Vests.amount(a.delegatedVestingShares) - left
    }
}

sealed interface StakePrompt {
    data class Alert(val title: String, val message: String) : StakePrompt

    /** Delegation review (RN ACTION_MODAL): [summary] and, updating one, [overwrite] (with what could not be read). [delegatee] and [vests] are what is signed. */
    data class Review(val summary: String, val overwrite: String?, val vests: String, val delegatee: String) : StakePrompt

    /** RN "Continue transaction?" for a power down; [summary] names the amount and (beyond RN) the withdraw accounts, [vests] is what is signed. */
    data class ConfirmPowerDown(val vests: String, val summary: String) : StakePrompt

    data object ConfirmStop : StakePrompt

    /** Remove the route to [account]? */
    data class ConfirmRemoveRoute(val account: String) : StakePrompt
}

data class DelegateState(
    val from: String? = null,
    val recipient: String = "",
    val recipientValid: Boolean = false,
    /** Whether [recipient] exists could not be asked: [recipientValid] says nothing then ([DelegateModel.retryRecipient]). */
    val recipientFailed: Boolean = false,
    val suggestions: List<String> = emptyList(),
    val hp: String = "",
    val availableVests: Double? = null,
    val hivePerMVests: Double = 0.0,
    val existingVests: Double = 0.0,
    val existingHp: String? = null,
    /** hived's minimums (issue #3817); null until read, or when they could not be: the chain decides then. */
    val minimums: com.ecency.core.api.wallet.DelegationMinimums? = null,
    /** The minimums read has answered, or failed: review waits for it. */
    val minimumsRead: Boolean = false,
    /** The recipient's current delegation was read ([existingVests] 0 is then "none", not "not known"). */
    val existingKnown: Boolean = false,
    /** That read has answered or failed: review waits for it. */
    val existingRead: Boolean = false,
    val badActor: Boolean = false,
    /** Who is a known scam account could not be read, now or before ([ScamAccounts]). */
    val scamListFailed: Boolean = false,
    /** The account or the rate could not be read: the form has nothing to work with until [DelegateModel.retry]. */
    val loadError: AppError? = null,
    val prompt: StakePrompt? = null,
    val actionId: String? = null,
    val phase: SendPhase? = null,
    val closed: Boolean = false,
) {
    /** The chain reads the operation as the new total: the current delegation can be taken back too. */
    // a free figure below 0 (a power down larger than what is not delegated) never lowers it: hived checks free Hive
    // Power only for a new delegation or an increase, so a decrease reaches the current delegation whatever it is
    val maxVests: Double get() = (availableVests ?: 0.0).coerceAtLeast(0.0) + existingVests

    val maxHp: Double get() = floor(Vests.toHp(maxVests, hivePerMVests) * 1000) / 1000

    val remainingHp: String get() = StakeMath.hpDisplay((maxHp - (StakeMath.hp(hp) ?: 0.0)).coerceAtLeast(0.0))

    val busy: Boolean get() = phase is SendPhase.Sending || phase is SendPhase.Checking

    /** [recipient] could not be looked up among the known scam accounts. */
    val scamUnchecked: Boolean get() = scamListFailed && recipient.isNotEmpty()

    /** RN validateHP: above 0.001 and within the max, or exactly 0 to remove an existing delegation. */
    val amountValid: Boolean
        get() {
            val v = StakeMath.hp(hp) ?: return false
            // 0 removes the delegation: one that exists, or one that could not be read (the chain decides then)
            if (v == 0.0) return existingVests > 0 || (existingRead && !existingKnown)
            return v > 0.001 && v <= maxHp
        }

    val reviewEnabled: Boolean get() = !busy && actionId == null && recipientValid && availableVests != null && hp.isNotEmpty() && minimumsRead && existingRead

    /**
     * Whether hived refuses [vests] as the new total (issue #3817): a new delegation, or a cut, under the minimum, or a
     * change smaller than the minimum change. Removing it (0) is always allowed; unknown minimums, or a current
     * delegation not read (an increase of a small one would read as a new delegation), allow everything.
     */
    fun belowMinimum(vests: Double): Boolean {
        val m = minimums ?: return false
        if (vests == 0.0 || !existingKnown) return false
        // in micro VESTS, as signed ([StakeMath.vestsText]) and as hived compares
        fun micro(v: Double) = kotlin.math.round(v * 1e6).toLong()
        val sent = micro(vests)
        val now = micro(existingVests)
        if ((now == 0L || sent < now) && sent < m.delegationMicroVests) return true
        return now > 0L && kotlin.math.abs(sent - now) < m.changeMicroVests
    }

    /**
     * What the alert says when an amount is under hived's minimums: with a current delegation, the totals that pass (a
     * change of at least the step, up or down, a cut never under the minimum, or 0); without one, both minimums. Each
     * HP figure is rounded to the field's 0.001 HP in the direction that passes, then moved until it converts back at
     * the form's rate (the minimums and the rate are separate reads), so the figure shown passes when typed. Null
     * without minimums or a rate.
     */
    fun minimumText(): String? {
        val m = minimums ?: return null
        if (hivePerMVests <= 0.0) return null // no rate: no HP figure to name
        fun micro(v: Double) = kotlin.math.round(v * 1e6).toLong()
        fun microOf(thousandths: Long) = micro(Vests.fromHp(thousandths / 1000.0, hivePerMVests))
        fun hpOf(micro: Long) = Vests.toHp(micro / 1e6, hivePerMVests) * 1000
        // the least HP figure at or above [target] micro VESTS, and the greatest at or below it
        fun atLeast(target: Long): Long {
            var t = kotlin.math.ceil(hpOf(target) - 1e-6).toLong()
            var steps = 0
            while (steps++ < 1000 && microOf(t) < target) t++
            return t
        }
        fun atMost(target: Long): Long {
            var t = kotlin.math.floor(hpOf(target) + 1e-6).toLong()
            var steps = 0
            while (steps++ < 1000 && t > 0 && microOf(t) > target) t--
            return t
        }
        fun shownHp(thousandths: Long) = StakeMath.hpDisplay(thousandths / 1000.0)
        val now = micro(existingVests)
        if (!existingKnown || now == 0L) return StakeCopy.delegationMinimum(shownHp(atLeast(m.delegationMicroVests)), shownHp(atLeast(m.changeMicroVests)))
        val current = shownHp(kotlin.math.round(hpOf(now)).toLong())
        val step = shownHp(atLeast(m.changeMicroVests))
        // only figures the form takes: an increase within what the account can delegate (the max), a decrease that
        // leaves at least the minimum
        val maxShown = kotlin.math.round(maxHp * 1000).toLong()
        // MAX shown as maxHp signs the exact max: when that covers the step, the max is offered though the step rounds past it
        val up = atLeast(now + m.changeMicroVests).let { t ->
            when {
                t <= maxShown -> t
                micro(maxVests) - now >= m.changeMicroVests -> maxShown
                else -> null
            }
        }
        val down = atMost(now - m.changeMicroVests).takeIf { it > 0 && microOf(it) >= m.delegationMicroVests }
        return when {
            // a decrease has a floor too: the rest stays at or above the minimum, so it is named as a range
            up != null && down != null -> StakeCopy.delegationChange(recipient, current, step, shownHp(up), shownHp(atLeast(m.delegationMicroVests)), shownHp(down))
            up != null -> StakeCopy.delegationChangeUpOnly(recipient, current, step, shownHp(up))
            down != null -> StakeCopy.delegationChangeDownOnly(recipient, current, step, shownHp(atLeast(m.delegationMicroVests)), shownHp(down))
            else -> StakeCopy.delegationChangeZeroOnly(recipient, current, step)
        }
    }
}

/**
 * RN delegateScreen: HP delegation to one account (`delegate_vesting_shares`, the amount is the new total; 0 removes
 * it), with the recipient's current delegation looked up, MAX, and the RN review sheet. Sent through [WalletSends]
 * with one action id per confirmation.
 */
class DelegateModel internal constructor(private val env: AppEnvironment, referredUsername: String) :
    StateModel<DelegateState>(DelegateState(recipient = referredUsername), env.dispatchers) {
    private val owned = SendOwnership(env.walletSends)

    /** A send still running goes on without the screen and reports its outcome itself. */
    override fun close() {
        owned.closeAll()
        super.close()
    }

    private var lookup: Job? = null
    private var started = false

    /** The amount began as the recipient's current delegation, whether it was changed since or not. */
    private var preset = false

    fun start() {
        if (started) return
        started = true
        scope.launch {
            env.session.awaitLoaded()
            val user = env.session.current.username ?: return@launch
            setState { it.copy(from = user) }
            launch { readScamAccounts() }
            launch {
                // best effort: without them the chain decides, as before (issue #3817)
                val minimums = try {
                    env.walletApi.delegationMinimums()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    ErrorReports.quiet(e, "delegate.minimums")
                    null
                }
                setState { it.copy(minimums = minimums, minimumsRead = true) }
            }
            readAccount(user)
        }
        scope.launch {
            env.walletSends.state.collect { s ->
                val id = current.actionId ?: return@collect
                val phase = s.sends[id]?.phase ?: return@collect
                if (phase != current.phase) onPhase(id, phase)
            }
        }
        scope.launch { env.events.collect { e -> if (e is AppEvent.SessionChanged && e.username != current.from) setState { it.copy(closed = true) } } }
    }

    private suspend fun readAccount(user: String) {
        setState { it.copy(loadError = null) }
        try {
            val rate = env.walletApi.hivePerMVests()
            // a rate of 0 is an answer without the vesting figures: no HP can be worked out, the form does not open
            // on it (the recipient's delegation would read as 0.000 HP and its preset as a removal)
            if (rate <= 0.0) throw com.ecency.core.api.UnexpectedException(IllegalStateException("no vesting share price"))
            // signed in, so it exists: a node that does not know it is behind
            val a = env.walletApi.account(user) ?: throw IllegalStateException("account not found")
            setState { it.copy(availableVests = StakeMath.availableVests(a), hivePerMVests = rate) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            setState { it.copy(loadError = AppError.from(e, "delegate.start")) }
        }
        if (current.recipient.isNotEmpty()) check(immediate = true)
    }

    /** Reads the account and the rate again ([DelegateState.loadError]). */
    fun retry() = scope.launch { current.from?.let { readAccount(it) } }

    private suspend fun readScamAccounts() {
        setState { it.copy(scamListFailed = false) }
        val read = env.scamAccounts.read() != null
        setState { it.copy(scamListFailed = !read, badActor = env.scamAccounts.flags(listOf(it.recipient))) }
    }

    fun retryScamList() = scope.launch { readScamAccounts() }

    fun retryRecipient() = check(immediate = true)

    fun setRecipient(text: String) {
        if (current.busy) return
        changeRecipient(text.trim().lowercase().removePrefix("@"), immediate = false)
    }

    /** RN fetchExistingDelegation: an amount that began as the former person's delegation is not the next one's. */
    private fun changeRecipient(name: String, immediate: Boolean) {
        val drop = preset && name != current.recipient
        if (drop) preset = false
        setState { it.copy(recipient = name, recipientValid = false, hp = if (drop) "" else it.hp, suggestions = emptyList()) }
        check(immediate)
    }

    fun pickSuggestion(name: String) {
        if (name == current.from) {
            setState { it.copy(prompt = StakePrompt.Alert(TransferCopy.USERNAME_ALERT, TransferCopy.USERNAME_ALERT_DETAIL), suggestions = emptyList()) }
            return
        }
        changeRecipient(name, immediate = true)
    }

    fun setHp(text: String) {
        if (current.busy) return
        setState { it.copy(hp = StakeMath.typedHp(it.hp, text)) }
    }

    fun max() = setState { it.copy(hp = StakeMath.hpText(it.maxHp)) }

    /** RN slider over VESTS: a fraction 0..1 of the max. */
    fun setFraction(f: Double) = setState { it.copy(hp = StakeMath.hpText(it.maxHp * f.coerceIn(0.0, 1.0))) }

    fun dismissPrompt() = setState { it.copy(prompt = null) }

    fun review() {
        val s = current
        if (!s.reviewEnabled) return
        if (!s.amountValid) {
            setState { it.copy(prompt = StakePrompt.Alert(StakeCopy.INVALID_AMOUNT, StakeCopy.INVALID_AMOUNT_DESC)) }
            return
        }
        val hp = StakeMath.hp(s.hp) ?: return
        // at the max the whole delegatable amount goes: never a rounded VESTS figure above what the account has
        // 0 removes: never the MAX figure, which a max that shows as 0.000 HP would pick
        // the current delegation confirmed unchanged (the field left at its preset): hived refuses a change of 0 whatever
        // its minimums, so it is said here, minimums read or not
        val current = s.existingHp
        if (hp != 0.0 && s.existingKnown && s.existingVests > 0.0 && current != null && StakeMath.hp(current) == hp) {
            // with the minimums read, the totals that pass; else that nothing changes
            val text = s.minimumText() ?: StakeCopy.delegationUnchanged(s.recipient, hp)
            setState { it.copy(prompt = StakePrompt.Alert(StakeCopy.INVALID_AMOUNT, text)) }
            return
        }
        val vests = if (hp == 0.0) 0.0 else if (hp >= s.maxHp) s.maxVests else Vests.fromHp(hp, s.hivePerMVests).coerceAtMost(s.maxVests)
        // the same refusal when the VESTS signed are the current total (MAX floors where the preset rounds up)
        if (vests > 0.0 && s.existingKnown && kotlin.math.round(vests * 1e6) == kotlin.math.round(s.existingVests * 1e6)) {
            setState { it.copy(prompt = StakePrompt.Alert(StakeCopy.INVALID_AMOUNT, s.minimumText() ?: StakeCopy.delegationUnchanged(s.recipient, hp))) }
            return
        }
        if (s.belowMinimum(vests)) {
            setState { it.copy(prompt = StakePrompt.Alert(StakeCopy.INVALID_AMOUNT, s.minimumText() ?: StakeCopy.INVALID_AMOUNT_DESC)) }
            return
        }
        val vestsText = StakeMath.vestsText(vests)
        setState {
            // the current delegation: what it was, or that it could not be read (this amount replaces it either way)
            val overwrite = s.existingHp?.let(StakeCopy::overwrite) ?: StakeCopy.unknownCurrent(s.recipient).takeIf { s.existingRead && !s.existingKnown }
            val unchecked = TransferCopy.SCAM_LIST_UNREAD.takeIf { env.scamAccounts.known() == null }
            val notes = listOfNotNull(overwrite, unchecked).joinToString("\n\n").ifEmpty { null }
            it.copy(prompt = StakePrompt.Review(StakeCopy.confirmSummary(StakeMath.hpText(hp), vestsText, s.recipient), notes, vestsText, s.recipient))
        }
    }

    fun confirm() {
        val s = current
        val review = s.prompt as? StakePrompt.Review ?: return
        val user = s.from ?: return
        val ops = WalletOps.ops(listOf(WalletOps.delegateVestingShares(user, review.delegatee, "${review.vests} VESTS")))
        val actionId = env.idempotencyKey()
        setState { it.copy(prompt = null, actionId = actionId, phase = SendPhase.Sending) }
        // the form refuses an unchanged total before signing when it read the current delegation: then a total found on
        // chain is one this send set, and a relayed minimum refusal may be decided by reading it (not when it was unread)
        if (s.existingKnown && s.recipient == review.delegatee) env.walletSends.decideDelegationFor(actionId)
        env.walletSends.send(user, ops, OperationAuthority.required(ops), actionId)
        owned.owns(actionId)
    }

    private fun onPhase(id: String, phase: SendPhase) {
        setState { it.copy(phase = phase) }
        when (phase) {
            is SendPhase.Done -> succeeded(id)
            is SendPhase.Failed -> failed(id, phase.error)
            is SendPhase.Cancelled -> { owned.done(id); setState { it.copy(actionId = null, phase = null) } }
            else -> Unit
        }
    }

    private fun succeeded(id: String) {
        env.ui.toast(WalletCopy.SUCCESSFUL)
        owned.done(id)
        env.wallet.refreshLater()
        setState { it.copy(closed = true) }
    }

    private fun failed(id: String, error: AppError) {
        val text = WalletCopy.operationFailed(StakeCopy.DELEGATE, error.text)
        // an undecided send's long text gets an error toast's time too, code or not
        if (error.undecided) env.ui.toast(text, UiMessage.ERROR_TOAST_MILLIS) else env.ui.toast(text, error)
        owned.done(id)
        setState { it.copy(closed = true) }
    }

    private fun check(immediate: Boolean) {
        lookup?.cancel()
        val name = current.recipient
        // every check reads the recipient's delegation again: review waits for this one's answer, not an earlier one's
        setState { it.copy(recipientFailed = false, badActor = env.scamAccounts.flags(listOf(name)), existingVests = 0.0, existingHp = null, existingKnown = false, existingRead = false) }
        if (name.isEmpty()) return
        lookup = scope.launch {
            if (!immediate) delay(TransferModel.LOOKUP_DEBOUNCE_MILLIS)
            val found = try {
                env.communityApi.lookupAccounts(name, 20)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReports.quiet(e, "delegate.recipient")
                if (current.recipient == name) setState { it.copy(recipientValid = false, recipientFailed = true, suggestions = emptyList()) }
                return@launch
            }
            if (current.recipient != name) return@launch
            val valid = name in found
            setState { it.copy(recipientValid = valid, suggestions = if (valid) emptyList() else found.take(5)) }
            if (!valid) return@launch
            val user = current.from ?: return@launch
            // its HP needs the rate: start() checks again once the rate and the account are in (read before it, a
            // delegation showed as 0.000 HP and preset the field to 0)
            if (current.availableVests == null) return@launch
            // the recipient's own row, one read (a scan of every delegation stops after its pages)
            val existing = try {
                env.walletApi.delegationTo(user, name)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReports.quiet(e, "delegate.existing")
                if (current.recipient == name) setState { it.copy(existingRead = true) }
                return@launch
            }
            if (current.recipient != name) return@launch
            if (existing == null) {
                setState { it.copy(existingKnown = true, existingRead = true) }
                return@launch
            }
            val vests = Vests.amount(existing.vestingShares)
            val hp = StakeMath.hpText(Vests.toHp(vests, current.hivePerMVests))
            // RN presets the field to the current delegation; an amount typed meanwhile stays (beyond RN)
            if (current.hp.isEmpty()) preset = true
            setState { it.copy(existingVests = vests, existingHp = hp, hp = it.hp.ifEmpty { hp }, existingKnown = true, existingRead = true) }
        }
    }
}

data class PowerDownState(
    val from: String? = null,
    val routesOnly: Boolean = false,
    val loaded: Boolean = false,
    val poweringDown: Boolean = false,
    /** RN "Next unstaking is in {days} days, {hp} HIVE". */
    val nextInfo: String? = null,
    val availableVests: Double = 0.0,
    val hivePerMVests: Double = 0.0,
    val hp: String = "",
    val routes: List<WithdrawRoute> = emptyList(),
    val routesLoading: Boolean = false,
    /** [routes] were read; until then an empty list says nothing. */
    val routesRead: Boolean = false,
    /** The last read of the routes failed: [routes] are none, or what an earlier read had. */
    val routesFailed: Boolean = false,
    /** The account or the rate could not be read: the form has nothing to work with until [PowerDownModel.retry]. */
    val loadError: AppError? = null,
    val prompt: StakePrompt? = null,
    val actionId: String? = null,
    val phase: SendPhase? = null,
    /** A route change in flight (one at a time). */
    val routeBusy: Boolean = false,
    val closed: Boolean = false,
) {
    val maxHp: Double get() = floor(Vests.toHp(availableVests, hivePerMVests) * 1000) / 1000

    /** RN fundPerWeek = round(HP / 13 * 1000) / 1000. */
    val weekly: String get() = StakeMath.hpDisplay(round((StakeMath.hp(hp) ?: 0.0) / 13 * 1000) / 1000)

    val busy: Boolean get() = phase is SendPhase.Sending || phase is SendPhase.Checking

    val amountValid: Boolean get() = (StakeMath.hp(hp) ?: -1.0).let { it > 0 && it <= maxHp }

    val showRoutes: Boolean get() = routesOnly || !poweringDown

    /** The question names the accounts a power down goes to: it waits for their read, and for a change to them. */
    val nextEnabled: Boolean get() = !busy && actionId == null && amountValid && !routesLoading && !routeBusy

    /** An account can be added: one that is there already would be changed instead. */
    val canAddRoute: Boolean get() = routesRead && !routesFailed && !routesLoading && !routeBusy
}

/**
 * RN powerDownScreen (`withdraw_vesting`, and `set_withdraw_vesting_route` routes): the amount in HP turned into
 * VESTS, the weekly estimate, the running power down with STOP (0 VESTS), and the withdraw routes. Route percents go
 * on chain in chain units (100% is 10000; deliberate difference, see README).
 */
class PowerDownModel internal constructor(private val env: AppEnvironment, routesOnly: Boolean) :
    StateModel<PowerDownState>(PowerDownState(routesOnly = routesOnly), env.dispatchers) {
    private val owned = SendOwnership(env.walletSends)

    /** A send still running goes on without the screen and reports its outcome itself. */
    override fun close() {
        owned.closeAll()
        super.close()
    }

    private var started = false

    fun start() {
        if (started) return
        started = true
        scope.launch { load() }
        scope.launch {
            env.walletSends.state.collect { s ->
                val id = current.actionId ?: return@collect
                val phase = s.sends[id]?.phase ?: return@collect
                if (phase != current.phase) onPhase(id, phase)
            }
        }
        scope.launch { env.events.collect { e -> if (e is AppEvent.SessionChanged && e.username != current.from) setState { it.copy(closed = true) } } }
    }

    private suspend fun load() {
        env.session.awaitLoaded()
        val user = env.session.current.username ?: return
        setState { it.copy(from = user, routesLoading = true) }
        readAccount(user)
        loadRoutes(user)
    }

    private suspend fun readAccount(user: String) {
        setState { it.copy(loadError = null) }
        try {
            val rate = env.walletApi.hivePerMVests()
            // as in the delegation form: no HP can be worked out on a rate of 0
            if (rate <= 0.0) throw com.ecency.core.api.UnexpectedException(IllegalStateException("no vesting share price"))
            // signed in, so it exists: a node that does not know it is behind
            val a = env.walletApi.account(user) ?: throw IllegalStateException("account not found")
            val next = if (a.isPoweringDown) {
                val days = runCatching { ((ChainTime.toEpochSeconds(a.nextVestingWithdrawal) * 1000 - env.nowMillis()) / 86_400_000L).coerceAtLeast(0) }.getOrDefault(0)
                StakeCopy.nextPowerDown(days, StakeMath.hpDisplay(Vests.toHp(Vests.amount(a.vestingWithdrawRate), rate)))
            } else null
            setState { it.copy(loaded = true, poweringDown = a.isPoweringDown, nextInfo = next, availableVests = StakeMath.availableVests(a), hivePerMVests = rate) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            setState { it.copy(loadError = AppError.from(e, "powerDown.load")) }
        }
    }

    /** Reads the account and the rate again ([PowerDownState.loadError]). */
    fun retry() = scope.launch { current.from?.let { readAccount(it) } }

    fun retryRoutes() = scope.launch { current.from?.let { loadRoutes(it) } }

    private suspend fun loadRoutes(user: String) {
        setState { it.copy(routesLoading = true) }
        val routes = readRoutes(user)
        setState { it.copy(routes = routes ?: it.routes, routesLoading = false, routesRead = it.routesRead || routes != null, routesFailed = routes == null) }
    }

    /**
     * The routes after a change to them that may be on the chain: read until they are as [changed] says, for a few blocks
     * (a node may be one behind). A list still without it counts as not read, since the power down would not name that account.
     */
    private suspend fun loadRoutesAfter(user: String, changed: (List<WithdrawRoute>) -> Boolean) {
        setState { it.copy(routesLoading = true) }
        var routes: List<WithdrawRoute>? = null
        for (read in 1..ROUTE_READS) {
            delay(WalletModel.AFTER_BROADCAST_DELAY_MILLIS)
            routes = readRoutes(user)
            if (routes == null || changed(routes)) break
        }
        setState { it.copy(routes = routes ?: it.routes, routesLoading = false, routesRead = it.routesRead || routes != null, routesFailed = routes == null || !changed(routes)) }
    }

    private suspend fun readRoutes(user: String): List<WithdrawRoute>? = try {
        env.walletApi.withdrawRoutes(user)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ErrorReports.quiet(e, "powerDown.routes")
        null
    }

    fun setHp(text: String) {
        if (current.busy) return
        setState { it.copy(hp = StakeMath.typedHp(it.hp, text)) }
    }

    fun setFraction(f: Double) = setState { it.copy(hp = StakeMath.hpText(it.maxHp * f.coerceIn(0.0, 1.0))) }

    fun max() = setState { it.copy(hp = StakeMath.hpText(it.maxHp)) }

    fun dismissPrompt() = setState { it.copy(prompt = null) }

    fun next() {
        val s = current
        if (!s.nextEnabled) return
        val hp = StakeMath.hp(s.hp) ?: return
        val vests = if (hp >= s.maxHp) s.availableVests else Vests.fromHp(hp, s.hivePerMVests).coerceAtMost(s.availableVests)
        val lines = mutableListOf("${TransferCopy.AMOUNT}: ${Bidi.inUi("${StakeMath.hpText(hp)} HP")}")
        if (s.routesFailed) lines.add(StakeCopy.ROUTES_UNREAD)
        else if (s.routes.isNotEmpty()) lines.add("${StakeCopy.WITHDRAW_ACCOUNTS}: ${s.routes.joinToString { Bidi.inUi("@${it.toAccount} ${StakeCopy.routePercent(it)}") }}")
        setState { it.copy(prompt = StakePrompt.ConfirmPowerDown(StakeMath.vestsText(vests), lines.joinToString("\n"))) }
    }

    fun stop() {
        if (!current.poweringDown || current.busy) return
        setState { it.copy(prompt = StakePrompt.ConfirmStop) }
    }

    fun confirm() {
        val s = current
        val user = s.from ?: return
        val vests = when (val p = s.prompt) {
            is StakePrompt.ConfirmPowerDown -> p.vests
            StakePrompt.ConfirmStop -> "0.000000"
            is StakePrompt.ConfirmRemoveRoute -> return confirmRemoveRoute(p.account)
            else -> return
        }
        val ops = WalletOps.ops(listOf(WalletOps.withdrawVesting(user, "$vests VESTS")))
        val actionId = env.idempotencyKey()
        setState { it.copy(prompt = null, actionId = actionId, phase = SendPhase.Sending) }
        env.walletSends.send(user, ops, OperationAuthority.required(ops), actionId)
        owned.owns(actionId)
    }

    /** RN add route: [percent] 0..100 as typed (sent as chain units), duplicates refused. */
    fun addRoute(account: String, percent: Int, autoVest: Boolean) {
        val name = account.trim().lowercase().removePrefix("@")
        if (current.routes.any { it.toAccount == name }) {
            setState { it.copy(prompt = StakePrompt.Alert(StakeCopy.ADD_ROUTE_FAILED, StakeCopy.SAME_USER)) }
            return
        }
        if (percent !in 1..100 || name.isEmpty() || !current.canAddRoute) return
        routeChange(name, percent * 100, autoVest, StakeCopy.ADD_ROUTE_FAILED)
    }

    fun removeRoute(account: String) {
        if (current.routes.none { it.toAccount == account }) return
        setState { it.copy(prompt = StakePrompt.ConfirmRemoveRoute(account)) }
    }

    private fun confirmRemoveRoute(account: String) {
        setState { it.copy(prompt = null) }
        routeChange(account, 0, false, StakeCopy.REMOVE_ROUTE_FAILED)
    }

    private fun routeChange(account: String, percent: Int, autoVest: Boolean, failTitle: String) {
        val user = current.from ?: return
        if (current.routeBusy) return
        val ops = try {
            WalletOps.ops(listOf(WalletOps.setWithdrawVestingRoute(user, account, percent, autoVest)))
        } catch (e: Exception) {
            setState { it.copy(prompt = StakePrompt.Alert(failTitle, AppError.from(e, "powerDown.route").text)) }
            return
        }
        val actionId = env.idempotencyKey()
        setState { it.copy(routeBusy = true) }
        env.walletSends.send(user, ops, OperationAuthority.required(ops), actionId) { final ->
            kotlinx.coroutines.withContext(env.dispatchers.main) {
                env.walletSends.disown(actionId)
                val end = final.phase
                // whatever became of it but a closed prompt, the routes are read again; until then the old ones count for nothing
                val sent = end !is SendPhase.Cancelled
                setState { it.copy(routeBusy = false, routesLoading = it.routesLoading || sent) }
                if (sent) scope.launch {
                    val refused = end is SendPhase.Failed && !end.error.undecided
                    loadRoutesAfter(user) { routes -> refused || routes.any { it.toAccount == account } == percent > 0 }
                }
                when (val p = end) {
                    is SendPhase.Done -> env.ui.toast(WalletCopy.SUCCESSFUL)
                    is SendPhase.Failed -> setState { it.copy(prompt = StakePrompt.Alert(failTitle, p.error.text)) }
                    // not a failure: the chain cannot say any more (the user checks the routes)
                    is SendPhase.Unconfirmed -> setState { it.copy(prompt = StakePrompt.Alert(StakeCopy.WITHDRAW_ACCOUNTS, p.message)) }
                    else -> Unit
                }
            }
        }
    }

    private fun onPhase(id: String, phase: SendPhase) {
        setState { it.copy(phase = phase) }
        when (phase) {
            is SendPhase.Done -> { env.ui.toast(WalletCopy.SUCCESSFUL); owned.done(id); env.wallet.refreshLater(); setState { it.copy(closed = true) } }
            is SendPhase.Failed -> { env.ui.toast(WalletCopy.operationFailed(StakeCopy.POWER_DOWN, phase.error.text), phase.error); owned.done(id); setState { it.copy(closed = true) } }
            is SendPhase.Cancelled -> { owned.done(id); setState { it.copy(actionId = null, phase = null) } }
            else -> Unit
        }
    }

    companion object {
        /** Reads of the routes after a change, three seconds apart: a block comes every three. */
        internal const val ROUTE_READS = 3
    }
}
