package com.ecency.core.app

import com.ecency.core.api.ecency.AiAssistPrice
import com.ecency.core.api.ecency.AiImagePrices
import com.ecency.core.api.model.int
import com.ecency.core.api.model.obj
import com.ecency.core.api.model.str
import com.ecency.core.l10n.L
import com.ecency.core.render.js.Js
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.coroutines.cancellation.CancellationException

/** Copy shared by the paid AI features where this app says more than RN does about the charge. */
object PaidCopy {
    val POINTS: String get() = L.aiAssist.pointsUnit
    val CHECK_AGAIN: String get() = L.native.paid.checkAgain
    val GIVE_UP: String get() = L.native.paid.giveUp
    val UNKNOWN: String get() = L.native.paid.unknown
    val PENDING: String get() = L.native.paid.pending
    val RESTORED: String get() = L.native.paid.restored
    val KEPT: String get() = L.native.paid.kept
    val GIVE_UP_CONFIRM: String get() = L.native.paid.giveUpConfirm
    val NOT_STORED: String get() = L.native.paid.notStored
    val SIGN_IN_AGAIN: String get() = L.native.paid.signInAgain
    val TOO_OLD: String get() = L.native.paid.tooOld

    fun otherAccount(owner: String) = L.native.paid.otherAccount(owner = owner)

    fun insufficient(required: String, available: String) = L.aiAssist.errorInsufficientPoints(required = required, available = available)
}

/**
 * The one intent a paid screen works on. A request for it always carries the key it got when it began; a new
 * key is only made after the previous intent ended ([settle]): delivered, refused, or given up by the user.
 */
internal class PaidFlow<T>(
    private val env: AppEnvironment,
    val owner: String,
    private val kind: String,
    /** The editor the request belongs to, as it is now ([AiTextTarget.paidScope]). */
    private val scope: () -> String,
    private val runner: PaidRunner<T>,
    /** Which answers end the intent; by default [endsIntent]. */
    private val ends: (PaidOutcome<*>) -> Boolean = ::endsIntent,
    /** The answer is kept with the intent until [used]: a sheet that closes under it shows it again, paid once. */
    private val keepsAnswer: Boolean = false,
) {
    var intent: PaidIntent? = null
        private set

    /** False when the device refused to store the running intent. */
    var stored: Boolean = true
        private set

    /**
     * A request for this intent may have been taken: it got no answer or "in progress", or it went out in an earlier run
     * of the app. A refusal of a later one (too many requests, too few points, a page of the edge) says nothing about
     * that one, so it does not end the intent: the next run would have a new key and could be charged once more.
     */
    var mayBeCharged: Boolean = false
        private set

    /** [SecurityConfig.monotonicMillis] when the intent went out; null for one of an earlier run, whose age only the phone's clock tells. */
    private var sentMono: Long? = null

    /** The server no longer knows its key: asked again, the same request would be charged as a new one. */
    private fun isTooOld(): Boolean {
        val asked = intent?.takeIf { it.held == null && it.answer == null } ?: return false
        return sentMono?.let { env.security.monotonicMillis() - it > PaidIntent.MAX_AGE_MILLIS } ?: !asked.isFresh(env.nowMillis())
    }

    /** The unfinished intent from an earlier run of the app, if any. */
    suspend fun restore(): PaidIntent? {
        if (intent == null) {
            val earlier = env.paidIntents.load(owner, kind, scope())
            intent = earlier
            mayBeCharged = earlier != null && earlier.held == null
        }
        intent?.takeIf { it.answer != null && answer() == null }?.let { unreadable ->
            // what was kept cannot be used any more (the image is not on this image host): asked for again while that is free
            val again = unreadable.copy(answer = null)
            intent = again.takeIf { it.isFresh(env.nowMillis()) }
            if (intent == null) env.paidIntents.finish(unreadable, scope())
        }
        return intent
    }

    /** The answer that is here and was not used yet. */
    fun answer(): T? = intent?.answer?.let(runner.parse)

    /** The user did something with the answer (applied, copied, or asked for another): it is not offered again. */
    fun used() {
        val done = intent ?: return
        intent = null
        stored = true
        env.paidIntents.finishLater(done, scope())
    }

    /**
     * Asks once for the current intent, or begins one from [payload] when there is none. The payload of an
     * unfinished intent is never replaced: its key is bound to what was asked the first time.
     */
    suspend fun ask(payload: () -> JsonObject, onPending: () -> Unit = {}): PaidOutcome<T> {
        // the payer switched away while the price was read: nothing goes out, so nothing is left whose answer could be asked for
        if ((intent == null || intent?.held != null) && !ownerSignedIn()) return PaidOutcome.Refused(PaidCalls.ACCOUNT_CHANGED)
        // the screen stayed open that long
        if (mayBeCharged && isTooOld()) {
            settle()
            return PaidOutcome.Refused(PaidCalls.TOO_OLD)
        }
        val current = intent?.let { if (it.held == null) it else asked(it) } ?: env.paidIntents.begin(owner, kind, scope(), payload()).let { (created, ok) ->
            stored = ok
            intent = created
            sentMono = env.security.monotonicMillis()
            mayBeCharged = false
            created
        }
        answer()?.let { return PaidOutcome.Delivered(it) }
        var taken = mayBeCharged
        // also when nobody waits for the answer any more
        mayBeCharged = true
        val outcome = runner.ask(current) {
            taken = true
            onPending()
        }
        mayBeCharged = taken || outcome !is PaidOutcome.Refused
        if (keepsAnswer && outcome is PaidOutcome.Delivered) {
            // the payer may be away by now (another account): theirs all the same when they are back
            val answered = current.copy(answer = outcome.json)
            intent = answered
            stored = env.paidIntents.save(answered, scope())
            return outcome
        }
        // A result that came back after the payer switched away is not settled: the intent stays stored, so the
        // payer finds "Check again" on return and fetches the same answer with the same key.
        if (ends(outcome) && !(outcome is PaidOutcome.Delivered && !ownerSignedIn()) && !(taken && isAboutThisRequestOnly(outcome))) settle()
        return outcome
    }

    /** [waiting] goes out now: from here on it may have been charged, and its age counts. */
    private suspend fun asked(waiting: PaidIntent): PaidIntent {
        val now = waiting.copy(held = null, createdMillis = env.nowMillis())
        intent = now
        sentMono = env.security.monotonicMillis()
        mayBeCharged = false
        stored = env.paidIntents.save(now, scope())
        return now
    }

    /** A new intent that waits unsent, for [reason], until [ask] sends it ([PaidIntent.held]). */
    fun hold(payload: JsonObject, reason: String) {
        intent = env.paidIntents.hold(owner, kind, scope(), payload, reason)
        mayBeCharged = false
    }

    /** [refusal], the answer of [ask], ended the run: the next one is new. Else its result can still be asked for. */
    fun isOver(refusal: PaidOutcome.Refused): Boolean = intent == null && refusal.status != PaidCalls.ACCOUNT_CHANGED

    /** The account that pays for this intent is the one signed in now. */
    fun ownerSignedIn(): Boolean = env.session.current.username == owner

    /** The intent is over: its key is never used again. */
    suspend fun settle() {
        val done = intent ?: return
        intent = null
        stored = true
        env.paidIntents.finish(done, scope())
    }

    companion object {
        /**
         * A delivered result and a definite refusal end the intent. An expired session (401, 403) and a changed
         * account do not: the request may have been taken earlier, and its result is still to be fetched.
         */
        fun endsIntent(outcome: PaidOutcome<*>): Boolean = when (outcome) {
            is PaidOutcome.Delivered -> true
            is PaidOutcome.Refused -> outcome.status != 401 && outcome.status != 403 && outcome.status != PaidCalls.ACCOUNT_CHANGED
            is PaidOutcome.Pending, PaidOutcome.Unknown -> false
        }

        /** A refusal at the door (4xx), whatever became of an earlier request. 422 (content policy) and the 500s the server names speak about the run itself. */
        private fun isAboutThisRequestOnly(outcome: PaidOutcome<*>): Boolean =
            outcome is PaidOutcome.Refused && outcome.status in 400..499 && outcome.status != 422
    }
}

/**
 * The price on a button that charges. It is read again before a run once it is a minute old: it may have changed, and a free
 * run may be used up by now (another device, another editor). A run that costs more than its button said is not sent ([rose]):
 * the button shows the new cost and waits for another tap.
 */
internal class ShownPrice(private val env: AppEnvironment) {
    /** [SecurityConfig.monotonicMillis]; null: read again before the next run. */
    private var readAtMillis: Long? = null

    val isOld: Boolean get() = readAtMillis?.let { env.security.monotonicMillis() - it > MAX_AGE_MILLIS } ?: true

    fun wasRead() {
        readAtMillis = env.security.monotonicMillis()
    }

    /** A run goes out: it may use up the free one, whatever becomes of its answer. */
    fun expire() {
        readAtMillis = null
    }

    companion object {
        const val MAX_AGE_MILLIS = 60_000L

        /**
         * What is said instead of sending a run whose button said [shown] and that costs [now]; null: it costs no more, so
         * it is sent. [isRead] false: [now] is the last known cost, and nobody knows whether the run is still free.
         */
        fun rose(
            shown: Double, now: Double, isRead: Boolean, unread: String,
            noLongerFree: (String) -> String = { L.native.ai.noLongerFreeCost(cost = it, unit = PaidCopy.POINTS) },
        ): String? = when {
            now <= shown -> null
            !isRead -> unread
            shown == 0.0 -> noLongerFree(PaidCalls.format(now))
            else -> L.native.ai.costsMore(cost = PaidCalls.format(now), unit = PaidCopy.POINTS)
        }
    }
}

/** What an assist run gave back, read as RN's `parsedResult`. */
data class AiAssistResult(
    val action: String,
    val output: String,
    val titles: List<String> = emptyList(),
    val tags: List<String> = emptyList(),
    /** The text [output] was made from, as it was sent. */
    val sent: String = "",
) {
    val isTitles: Boolean get() = titles.isNotEmpty()
    val isTags: Boolean get() = tags.isNotEmpty()

    /**
     * Whether "Apply to post" is offered. A Recap (summarize) is copy only: RN applied it by replacing the
     * whole body with the summary (#3599), which loses the post.
     */
    val canApply: Boolean get() = action != AiAssistModel.RECAP_ACTION

    /**
     * [text] with [output] in the place of what was [sent]; everything around it stays (a text longer than one run
     * takes, one paragraph of it). RN replaced the whole text, and the rest was lost. Null when [text] does not hold
     * what was sent: nothing says which part the output stands for.
     */
    fun within(text: String): String? {
        if (Js.trim(text).isEmpty()) return output
        val at = if (sent.isEmpty()) -1 else text.indexOf(sent)
        return if (at < 0) null else text.replaceRange(at, at + sent.length, output)
    }

    companion object {
        /** The longest output this app takes in (the server stores 10000 characters). */
        const val MAX_OUTPUT = 50_000

        /** RN: the output without a surrounding code fence, as a JSON list of strings for titles and tags. */
        fun of(action: String, output: String): AiAssistResult {
            val stripped = Js.trim(stripFence(output))
            val list = runCatching { Json.parseToJsonElement(stripped) }.getOrNull().let { it as? JsonArray }
                ?.takeIf { a -> a.isNotEmpty() && a.all { it is JsonPrimitive && it.isString } }?.map { (it as JsonPrimitive).content }
            return when {
                action == "generate_title" && list != null -> AiAssistResult(action, output, titles = list.map { Js.trim(it) }.filter { it.isNotEmpty() }.distinct())
                action == "suggest_tags" && list != null -> AiAssistResult(action, output, tags = list.map { Js.trim(it).lowercase() }.filter { it.isNotEmpty() }.distinct())
                else -> AiAssistResult(action, output)
            }
        }

        /** `.replace(/^```(?:json)?\s*\n?/i, '').replace(/\n?```\s*$/i, '')` */
        internal fun stripFence(output: String): String {
            var s = output
            if (s.startsWith("```")) {
                var i = 3
                if (s.regionMatches(i, "json", 0, 4, ignoreCase = true)) i += 4
                while (i < s.length && Js.isSpace(s[i])) i++
                s = s.substring(i)
            }
            var end = s.length
            while (end > 0 && Js.isSpace(s[end - 1])) end--
            if (end >= 3 && s.startsWith("```", end - 3)) {
                end -= 3
                if (end > 0 && s[end - 1] == '\n') end--
                s = s.substring(0, end)
            }
            return s
        }
    }
}

data class AiAssistState(
    val owner: String? = null,
    val loadingPrices: Boolean = true,
    /** The prices or the balance could not be read (none known yet): the sheet says so with Try again ([AiAssistModel.reload]). */
    val loadFailed: Boolean = false,
    val prices: List<AiAssistPrice> = emptyList(),
    /** The balance as the server prints it ("1,234.567"); null until it is known. */
    val balanceText: String? = null,
    val balance: Double? = null,
    val action: String? = null,
    val text: String = "",
    val running: Boolean = false,
    /** The current request has no answer: only "Check again" (same key) or "Give up" are offered. */
    val unresolved: Boolean = false,
    /** What is said about the request right now (no answer, still processing, restored). */
    val notice: String? = null,
    /** An alert to show once ("Fail!"). */
    val alert: String? = null,
    /** The alert's own title where nothing failed: the run costs more than its button said. */
    val alertTitle: String? = null,
    val result: AiAssistResult? = null,
    val selectedTitle: Int = 0,
    /** The editor's text is longer than one run takes: [text] is its first part, the rest stays as it is. */
    val partOnly: Boolean = false,
    /** The text is no longer the one that was sent: the UI asks before the result replaces all of it ([AiAssistModel.replaceAll]). */
    val asksReplace: Boolean = false,
    /** The actions offered, in RN's order: every one for a post, improve, grammar and summary for a wave (RN supportedActions). */
    val actions: List<String> = AiAssistModel.ACTIONS,
    /** Somebody changed [text], which is the editor's to begin with. */
    val typed: Boolean = false,
) {
    /** As [TipState.unsent]: words typed here, a request under way or a paid answer. */
    val unsent: Boolean get() = typed && text.isNotBlank() || running || unresolved || result != null

    val selectedPrice: AiAssistPrice? get() = action?.let { a -> prices.firstOrNull { it.action == a } }

    val isFree: Boolean get() = (selectedPrice?.freeRemaining ?: 0) > 0

    /** What the tap costs. */
    val cost: Double? get() = selectedPrice?.let { if (isFree) 0.0 else it.cost }

    /** RN getMinInput. */
    val minInput: Int get() = if (action == null || action == "improve" || action == "check_grammar") 50 else 100

    /** Known to be short: without a balance from the server nothing is claimed (and nothing paid can be run). */
    val insufficient: Boolean get() = !isFree && balance != null && selectedPrice?.let { balance < it.cost } == true

    /** A paid run needs a balance that was read; a free one does not. */
    private val balanceOk: Boolean get() = isFree || (balance != null && !insufficient)

    val trimmedLength: Int get() = Js.trim(text).length

    val canSubmit: Boolean
        get() = unresolved && !running ||
            action != null && selectedPrice != null && !loadingPrices && trimmedLength >= minInput && balanceOk && !running

    /** RN's cost row: "Free" or "5 POINTS". */
    val costText: String? get() = selectedPrice?.let { if (isFree) L.trade.free else "${PaidCalls.format(it.cost)} ${PaidCopy.POINTS}" }

    /**
     * The button that charges. RN's says "Run AI Assist" and has no confirmation step; here it also states what
     * the tap costs. For a request without an answer it is "Check again", which never charges anew.
     */
    val submitLabel: String
        get() = when {
            unresolved -> PaidCopy.CHECK_AGAIN
            costText != null -> L.native.ai.runAiAssist(costText = costText.orEmpty())
            else -> L.aiAssist.submitButton
        }

    val balanceLabel: String get() = if (balanceText == null) "..." else "${PaidCalls.balance(balanceText)} ${PaidCopy.POINTS}"

    val countText: String
        get() = if (text.length < minInput) L.native.plurals.aiAssist.minChars(count = minInput) else L.native.plurals.aiAssist.charsRemaining(count = AiAssistModel.MAX_ASSIST_INPUT - text.length)

    val insufficientText: String?
        get() = if (insufficient) PaidCopy.insufficient(PaidCalls.format(selectedPrice?.cost ?: 0.0), PaidCalls.format(balance ?: 0.0)) else null

    /** What Apply and Copy use for a list of titles. */
    val chosenTitle: String? get() = result?.titles?.let { it.getOrNull(selectedTitle) ?: it.firstOrNull() }
}

/**
 * What AI assist and dictation write into: the post editor, or the wave composer (RN quick post's dictation and
 * AI assist). Everything paid belongs to [aiOwner], the account that opened the target.
 */
interface AiTextTarget {
    /** The account that opened the editor or composer; null: nothing paid can start. */
    val aiOwner: String?

    /** Which editor or composer a paid request belongs to ([PaidFlow]); it changes only when a new post becomes a saved draft. */
    val paidScope: String

    /** The text AI assist starts from. */
    val aiText: String

    /** RN supportedActions: the AI assist actions this target offers (a subset of [AiAssistModel.ACTIONS], in its order). */
    val aiActions: List<String>

    /** The target takes no more tags: the suggested ones stay on the sheet, with the reason. */
    val tagsFull: Boolean get() = false

    /** RN onApply. False when the target cannot change now or belongs to another account than the one signed in. */
    fun applyAiResult(action: String, text: String, tags: List<String> = emptyList()): Boolean

    /** RN _handleDictationResult. False as for [applyAiResult]. */
    fun insertDictation(text: String): Boolean
}

/**
 * RN `aiAssistModal` over the SDK's `useAiAssist`: improve, tags, title, recap and grammar for the editor's
 * text, paid in Ecency points (some runs a day are free). As in RN there is no confirmation step: the button
 * charges. What differs is the handling of the charge:
 * - one idempotency key per run, stored before the request leaves ([PaidIntents]) and reused by every later
 *   request for that run, also after the app was killed. RN makes a new key on every tap;
 * - a timeout or a lost answer is "result unknown" with "Check again" (same key), never a silent retry and
 *   never a new charge; a 409 (`in_progress`) means the request was taken and is asked for again with its key;
 * - the request and the result belong to the account that opened the editor.
 */
class AiAssistModel internal constructor(private val env: AppEnvironment, private val editor: AiTextTarget) :
    StateModel<AiAssistState>(AiAssistState(), env.dispatchers) {
    private var flow: PaidFlow<AiAssistResult>? = null
    private var started = false

    fun start() {
        if (started) return
        started = true
        val owner = editor.aiOwner ?: return
        val f = PaidFlow(env, owner, KIND, editor::paidScope, PaidRunner(env, { i -> env.aiApi.assist(i.owner, i.payload.str("action").orEmpty(), i.payload.str("text").orEmpty(), i.key) }, ::parse), keepsAnswer = true)
        flow = f
        // RN: the body as it is when the sheet opens, 10000 characters at most (here never cut inside a word)
        val whole = editor.aiText
        val first = firstPart(whole)
        setState { it.copy(owner = owner, text = first, partOnly = first.length < whole.length, actions = ACTIONS.filter { a -> a in editor.aiActions }) }
        scope.launch {
            val earlier = f.restore()
            val kept = f.answer()
            if (kept != null) {
                setState { it.copy(action = kept.action, result = kept, notice = PaidCopy.KEPT) }
            } else if (earlier != null) {
                setState { it.copy(action = earlier.payload.str("action"), text = earlier.payload.str("text").orEmpty(), unresolved = true, notice = PaidCopy.RESTORED) }
            }
            refresh(owner)
        }
    }

    private val price = ShownPrice(env)

    /** Try again after a failed price or balance read. */
    fun reload() {
        val owner = current.owner ?: return
        if (!current.loadFailed) return
        setState { it.copy(loadFailed = false, loadingPrices = true) }
        scope.launch { refresh(owner) }
    }

    /** Prices and balance of [owner]. True when the prices were read. */
    private suspend fun refresh(owner: String): Boolean {
        val prices = try {
            env.aiApi.assistPrices(owner)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ErrorReports.quiet(e, "ai.prices")
            null
        }?.filter { p -> p.action in ACTIONS }
        if (!prices.isNullOrEmpty()) price.wasRead()
        // prices that cannot be read again are the last known costs, and never free
        setState { it.copy(loadingPrices = false, prices = prices ?: it.prices.map { p -> p.copy(freeRemaining = 0) }) }
        val points = try {
            env.aiApi.points(owner)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ErrorReports.quiet(e, "ai.points")
            null
        }
        val balance = PaidCalls.points(points)
        // nothing usable known after both reads dead ended the sheet (issue #3701): it says so, with Try again. Shown
        // only once both reads ended, so Try again never runs beside a read still on its way
        setState {
            val known = if (balance != null) it.copy(balanceText = points, balance = balance) else it
            known.copy(loadFailed = known.prices.none { p -> p.action in known.actions } || known.balance == null)
        }
        return !prices.isNullOrEmpty()
    }

    private fun parse(json: JsonElement): AiAssistResult? {
        val o = json.obj() ?: return null
        val output = (o["output"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotEmpty() && it.length <= AiAssistResult.MAX_OUTPUT } ?: return null
        val payload = flow?.intent?.payload
        val asked = payload?.str("action") ?: return null
        // RN: the action the server names when it is a known one, else the one that was asked for
        return AiAssistResult.of(o.str("action")?.takeIf { it in ACTIONS } ?: asked, output).copy(sent = payload.str("text").orEmpty())
    }

    fun selectAction(action: String) {
        if (action !in current.actions || current.running || current.unresolved) return
        setState { it.copy(action = action) }
    }

    fun setText(text: String) {
        if (current.running || current.unresolved) return
        setState { it.copy(text = text.take(MAX_ASSIST_INPUT), typed = it.typed || text != it.text) }
    }

    fun selectTitle(index: Int) = setState { it.copy(selectedTitle = index) }

    fun clearAlert() = setState { it.copy(alert = null, alertTitle = null) }

    /** The button: a new run (charged as the label says), or "Check again" for the run without an answer. */
    fun submit() {
        val s = current
        val f = flow ?: return
        if (!s.canSubmit) return
        val action = s.action ?: return
        val text = Js.trim(s.text).take(MAX_ASSIST_INPUT)
        val cost = s.cost ?: 0.0
        setState { it.copy(running = true, alert = null, alertTitle = null, notice = if (it.unresolved) it.notice else null) }
        scope.launch {
            if (f.intent == null && price.isOld) {
                val read = refresh(f.owner)
                val now = current
                val rose = now.cost?.let { ShownPrice.rose(cost, it, read, unread = L.aiAssist.errorGeneric) }
                if (rose != null || now.selectedPrice == null || !(now.isFree || (now.balance != null && !now.insufficient))) {
                    setState { it.copy(running = false, alert = rose ?: L.aiAssist.errorGeneric.takeIf { now.selectedPrice == null }, alertTitle = TITLE.takeIf { read && rose != null }) }
                    return@launch
                }
            }
            price.expire()
            val outcome = f.ask(
                payload = { buildJsonObject { put("action", action); put("text", text) } },
                onPending = { setState { it.copy(notice = PaidCopy.PENDING) } },
            )
            when (outcome) {
                is PaidOutcome.Delivered -> if (!f.ownerSignedIn()) {
                    // the answer belongs to the payer, who switched away: kept for their "Check again", never shown here
                    setState { it.copy(running = false, unresolved = true, notice = PaidCopy.otherAccount(f.owner)) }
                } else {
                    setState { it.copy(running = false, unresolved = false, notice = null, result = outcome.value, selectedTitle = 0) }
                    refresh(f.owner)
                }
                is PaidOutcome.Pending -> setState { it.copy(running = false, unresolved = true, notice = PaidCopy.PENDING) }
                PaidOutcome.Unknown -> setState { it.copy(running = false, unresolved = true, notice = if (f.stored) PaidCopy.UNKNOWN else PaidCopy.UNKNOWN + " " + PaidCopy.NOT_STORED) }
                is PaidOutcome.Refused -> {
                    val ended = f.isOver(outcome)
                    val alert = when (outcome.status) {
                        PaidCalls.ACCOUNT_CHANGED -> PaidCopy.otherAccount(f.owner)
                        PaidCalls.TOO_OLD -> PaidCopy.TOO_OLD
                        401, 403 -> PaidCopy.SIGN_IN_AGAIN
                        402 -> PaidCopy.insufficient(PaidCalls.format(outcome.required ?: cost), PaidCalls.format(outcome.available ?: 0.0))
                        422 -> L.native.ai.contentViolatesOurContent
                        429 -> L.aiAssist.errorRateLimit
                        else -> L.aiAssist.errorGeneric
                    }
                    setState { it.copy(running = false, unresolved = if (ended) false else it.unresolved || f.intent != null, notice = if (ended) null else it.notice, alert = alert) }
                    if (ended) refresh(f.owner)
                }
            }
        }
    }

    /** "Give up" after its confirmation: the run without an answer is dropped, with its key. */
    fun giveUp() {
        val f = flow ?: return
        if (current.running || !current.unresolved) return
        scope.launch {
            f.settle()
            setState { it.copy(unresolved = false, notice = null) }
        }
    }

    /**
     * RN _handleApply. Taken, the result is used ([PaidFlow.used]). False when the editor did not take it (another account is signed in, or it is sending), and when
     * its text is no longer the one that was sent: [AiAssistState.asksReplace] asks first.
     */
    fun apply(): Boolean {
        val r = current.result ?: return false
        if (!r.canApply) return false
        return taken(when {
            r.isTitles -> editor.applyAiResult("generate_title", current.chosenTitle.orEmpty(), emptyList())
            r.isTags -> addTags(r.tags)
            // RN's fallback for tags that did not come as a list: split on commas
            r.action == "suggest_tags" -> addTags(r.output.split(',').map { Js.trim(it) }.filter { it.isNotEmpty() })
            r.action == "generate_title" -> editor.applyAiResult(r.action, r.output, emptyList())
            else -> {
                val whole = r.within(editor.aiText)
                if (whole == null) setState { it.copy(asksReplace = true) }
                whole != null && editor.applyAiResult(r.action, whole, emptyList())
            }
        })
    }

    private fun taken(yes: Boolean): Boolean = yes.also { if (it) flow?.used() }

    private fun addTags(tags: List<String>): Boolean {
        if (editor.tagsFull) setState { it.copy(alert = L.editor.limitedTags) }
        return editor.applyAiResult("suggest_tags", "", tags)
    }

    /** "Replace the whole text?" answered yes (SwiftUI may have closed the question before). */
    fun replaceAll(): Boolean {
        val r = current.result ?: return false
        dismissReplace()
        return taken(editor.applyAiResult(r.action, r.output, emptyList()))
    }

    fun dismissReplace() = setState { it.copy(asksReplace = false) }

    /** RN _handleCopy's value. */
    val copyValue: String?
        get() = current.result?.let { r -> if (r.isTags) r.tags.joinToString(", ") else if (r.isTitles) current.chosenTitle else r.output }

    /** [copyValue] is in the clipboard: the result is used. It stays on screen, and is not offered again later. */
    fun copied() {
        flow?.used()
    }

    /** RN "Try again": back to the form with the same action. The next run is a new one, with a new key. */
    fun tryAgain() {
        flow?.used()
        setState { it.copy(result = null, notice = null) }
    }

    /** RN "Try another". */
    fun tryAnother() {
        flow?.used()
        setState { it.copy(result = null, action = null, notice = null) }
    }

    companion object {
        const val KIND = "assist"

        /** The summary action, never applied to a body (copy only). */
        const val RECAP_ACTION = "summarize"

        const val MAX_ASSIST_INPUT = 10_000

        /** What one run takes of [text]: up to its last line, or word, that fits (of the last quarter), never half a character. */
        internal fun firstPart(text: String): String {
            if (text.length <= MAX_ASSIST_INPUT) return text
            val last = (MAX_ASSIST_INPUT downTo MAX_ASSIST_INPUT * 3 / 4)
            val end = last.firstOrNull { text[it] == '\n' } ?: last.firstOrNull { Js.isSpace(text[it]) }
            return text.take(end ?: if (text[MAX_ASSIST_INPUT - 1].isHighSurrogate()) MAX_ASSIST_INPUT - 1 else MAX_ASSIST_INPUT)
        }

        /** RN ACTIONS, in its order. */
        val ACTIONS = listOf("improve", "suggest_tags", "generate_title", "summarize", "check_grammar")

        val TITLE: String get() = L.aiAssist.title
        val HINT: String get() = L.aiAssist.hint
        val PART_ONLY: String get() = L.native.ai.partOnly
        val REPLACE_TITLE: String get() = L.native.ai.replaceTitle
        val REPLACE_BODY: String get() = L.native.ai.replaceBody
        val REPLACE: String get() = L.native.ai.replace

        fun actionName(action: String): String = when (action) {
            "improve" -> L.aiAssist.actionImprove
            "suggest_tags" -> L.aiAssist.actionSuggestTags
            "generate_title" -> L.aiAssist.actionGenerateTitle
            "summarize" -> L.aiAssist.actionSummarize
            "check_grammar" -> L.aiAssist.actionCheckGrammar
            else -> action
        }

        fun actionDescription(action: String): String = when (action) {
            "improve" -> L.aiAssist.actionImproveDesc
            "suggest_tags" -> L.aiAssist.actionSuggestTagsDesc
            "generate_title" -> L.aiAssist.actionGenerateTitleDesc
            "summarize" -> L.aiAssist.actionSummarizeDesc
            "check_grammar" -> L.aiAssist.actionCheckGrammarDesc
            else -> ""
        }

        /** "3 free left · 5 POINTS" as RN's card shows it. */
        fun priceLine(price: AiAssistPrice?): String =
            listOfNotNull(price?.takeIf { it.freeRemaining > 0 }?.let { L.aiAssist.freeRemaining(count = it.freeRemaining.toString()) }, "${price?.let { PaidCalls.format(it.cost) } ?: "?"} ${PaidCopy.POINTS}").joinToString(" · ")
    }
}

data class AiImageState(
    val owner: String? = null,
    val loading: Boolean = true,
    /** The prices or the balance could not be read (none known yet): the sheet says so with Try again ([AiImageModel.reload]). */
    val loadFailed: Boolean = false,
    val prices: AiImagePrices? = null,
    val balance: Double? = null,
    val prompt: String = "",
    val aspectRatio: String = AiImageModel.DEFAULT_RATIO,
    val power: Int = 1,
    /** The editor's title, offered as a prompt while the field is empty. */
    val suggestedPrompt: String? = null,
    val running: Boolean = false,
    val unresolved: Boolean = false,
    val notice: String? = null,
    val alert: String? = null,
    /** As [AiAssistState.alertTitle]. */
    val alertTitle: String? = null,
    /** The generated image; always an address that passed the upload url check. */
    val resultUrl: String? = null,
    /** RN shows "Insert into post" only when the screen was opened from an editor. */
    val canInsert: Boolean = false,
) {
    /** RN baseCost, without its made-up 150: no price from the server, no cost and no button. */
    val baseCost: Double? get() = prices?.prices?.let { list -> (list.firstOrNull { it.aspectRatio == aspectRatio } ?: list.firstOrNull())?.cost }

    val multiplier: Double get() = prices?.power?.firstOrNull { it.power == power }?.multiplier ?: 1.0

    val cost: Double? get() = baseCost?.let { it * multiplier }

    /** RN shows the tiers only when there is more than one. */
    val powerTiers: List<Int> get() = prices?.power?.takeIf { it.size > 1 }?.map { it.power }.orEmpty()

    val canGenerate: Boolean
        get() = unresolved && !running ||
            Js.trim(prompt).isNotEmpty() && cost != null && balance != null && balance >= (cost ?: 0.0) && !running

    val costLabel: String get() = cost?.let { "${PaidCalls.format(it)} ${PaidCopy.POINTS}" } ?: "..."

    val balanceLabel: String get() = balance?.let { "${PaidCalls.balance(it)} ${PaidCopy.POINTS}" } ?: "..."

    /** RN's button says "Generate Image" and charges without a confirmation; here it also states the cost. */
    val generateLabel: String
        get() = when {
            unresolved -> PaidCopy.CHECK_AGAIN
            cost != null -> L.native.ai.generateImage(costLabel = costLabel)
            else -> L.aiAssist.actionGenerateImage
        }

    val remainingText: String get() = L.native.plurals.aiAssist.charsRemaining(count = AiImageModel.MAX_PROMPT - prompt.length)

    val suggestionText: String?
        get() = suggestedPrompt?.takeIf { Js.trim(prompt).isEmpty() && !unresolved }?.let { L.native.ai.usePrompt(prompt = if (it.length > 80) it.take(80) + "…" else it) }

    /** Width over height of the chosen ratio (RN _getAspectRatioNumber, 4:3 when unreadable). */
    val ratioNumber: Double
        get() {
            val parts = aspectRatio.split(':').map { it.toDoubleOrNull() }
            val w = parts.getOrNull(0)
            val h = parts.getOrNull(1)
            return if (w == null || h == null || h == 0.0 || !w.isFinite() || !h.isFinite()) 4.0 / 3 else w / h
        }
}

/**
 * RN `aiImageGeneratorScreen` over the SDK's `useGenerateImage`: a prompt, an aspect ratio and a power tier,
 * paid in Ecency points when the button is tapped (no confirmation step, as RN). The charge is handled as in
 * [AiAssistModel]; in addition the SDK's HTTP 202 (`delivery_pending`: paid, the image is not on the image
 * host yet) and a 409 are asked for again with the same key, which RN's screen does not do (it shows its
 * generic failure and forgets the key). The address the server answers with must pass the same check as an
 * uploaded image's before it is shown or inserted.
 */
class AiImageModel internal constructor(private val env: AppEnvironment, private val editor: EditorModel?) :
    StateModel<AiImageState>(AiImageState(), env.dispatchers) {
    private var flow: PaidFlow<String>? = null
    private var started = false
    private val price = ShownPrice(env)

    fun start() {
        if (started) return
        started = true
        if (editor != null) begin(editor.current.owner ?: return) else scope.launch {
            // opened on its own (RN's screen without `onInsert`): the account signed in when it opens pays, and only that one
            env.session.awaitLoaded()
            env.session.current.username?.let(::begin)
        }
    }

    private fun begin(owner: String) {
        val f = PaidFlow(
            env, owner, KIND, { editor?.paidScope ?: STANDALONE_SCOPE },
            PaidRunner(
                env,
                { i -> env.aiApi.generateImage(i.owner, i.payload.str("prompt").orEmpty(), i.payload.str("aspect_ratio") ?: DEFAULT_RATIO, i.payload.int("power") ?: 1, i.key) },
                // a 200 without a usable address says nothing reliable: it stays "unknown" and can be asked again
                { json -> (json.obj()?.get("url") as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { UploadNames.isSafeUrl(it, env.imageHost) } },
            ),
            keepsAnswer = true,
        )
        flow = f
        setState { it.copy(owner = owner, canInsert = editor != null, suggestedPrompt = editor?.let { e -> Js.trim(e.current.title).takeIf { t -> t.isNotEmpty() } }) }
        scope.launch {
            val earlier = f.restore()
            val kept = f.answer()
            if (earlier != null) {
                setState {
                    it.copy(
                        prompt = earlier.payload.str("prompt").orEmpty(), aspectRatio = earlier.payload.str("aspect_ratio")?.takeIf { r -> r in RATIOS } ?: it.aspectRatio,
                        power = earlier.payload.int("power") ?: 1, unresolved = kept == null, resultUrl = kept, notice = if (kept == null) PaidCopy.RESTORED else PaidCopy.KEPT,
                    )
                }
            }
            refresh(owner)
        }
    }

    /** Try again after a failed price or balance read. */
    fun reload() {
        val owner = current.owner ?: return
        if (!current.loadFailed) return
        setState { it.copy(loadFailed = false, loading = true) }
        scope.launch { refresh(owner) }
    }

    /** Prices and balance of [owner]. True when the prices were read. */
    private suspend fun refresh(owner: String): Boolean {
        val prices = try {
            env.aiApi.imagePrices(owner)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ErrorReports.quiet(e, "ai.imagePrices")
            null
        }?.takeIf { it.prices.isNotEmpty() }
        if (prices != null) price.wasRead()
        setState { it.copy(loading = false, prices = prices ?: it.prices) }
        val points = try {
            env.aiApi.points(owner)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ErrorReports.quiet(e, "ai.points")
            null
        }
        // RN: rounded to three decimals
        val balance = PaidCalls.points(points)?.let { kotlin.math.round(it * 1000) / 1000 }
        // nothing usable known after both reads dead ended the sheet (issue #3701): it says so, with Try again
        setState {
            val known = if (balance != null) it.copy(balance = balance) else it
            known.copy(loadFailed = known.prices == null || known.balance == null)
        }
        return prices != null
    }

    private val locked: Boolean get() = current.running || current.unresolved

    fun setPrompt(text: String) {
        if (!locked) setState { it.copy(prompt = text.take(MAX_PROMPT)) }
    }

    fun useSuggestion() {
        val s = current.suggestedPrompt ?: return
        setPrompt(s)
    }

    fun setAspectRatio(ratio: String) {
        if (!locked && ratio in RATIOS) setState { it.copy(aspectRatio = ratio) }
    }

    fun setPower(power: Int) {
        if (!locked && power in current.powerTiers) setState { it.copy(power = power) }
    }

    fun clearAlert() = setState { it.copy(alert = null, alertTitle = null) }

    /** The button: a new image (charged as the label says), or "Check again" for the one without an answer. */
    fun generate() {
        val s = current
        val f = flow ?: return
        if (!s.canGenerate) return
        val prompt = Js.trim(s.prompt)
        setState { it.copy(running = true, alert = null, alertTitle = null, notice = if (it.unresolved) it.notice else null) }
        scope.launch {
            if (f.intent == null && price.isOld) {
                val read = refresh(f.owner)
                val now = current
                val rose = ShownPrice.rose(s.cost ?: 0.0, now.cost ?: 0.0, read, unread = L.aiImageGenerator.errorGeneric)
                if (rose != null || (now.balance ?: 0.0) < (now.cost ?: 0.0)) {
                    setState { it.copy(running = false, alert = rose, alertTitle = TITLE.takeIf { read && rose != null }) }
                    return@launch
                }
            }
            val outcome = f.ask(
                payload = { buildJsonObject { put("prompt", prompt); put("aspect_ratio", s.aspectRatio); put("power", s.power) } },
                onPending = { setState { it.copy(notice = PaidCopy.PENDING) } },
            )
            when (outcome) {
                is PaidOutcome.Delivered -> if (!f.ownerSignedIn()) {
                    setState { it.copy(running = false, unresolved = true, notice = PaidCopy.otherAccount(f.owner)) }
                } else {
                    setState { it.copy(running = false, unresolved = false, notice = null, resultUrl = outcome.value) }
                    refresh(f.owner)
                }
                is PaidOutcome.Pending -> setState { it.copy(running = false, unresolved = true, notice = PaidCopy.PENDING) }
                PaidOutcome.Unknown -> setState { it.copy(running = false, unresolved = true, notice = if (f.stored) PaidCopy.UNKNOWN else PaidCopy.UNKNOWN + " " + PaidCopy.NOT_STORED) }
                is PaidOutcome.Refused -> {
                    val ended = f.isOver(outcome)
                    val alert = when (outcome.status) {
                        PaidCalls.ACCOUNT_CHANGED -> PaidCopy.otherAccount(f.owner)
                        PaidCalls.TOO_OLD -> PaidCopy.TOO_OLD
                        401, 403 -> PaidCopy.SIGN_IN_AGAIN
                        402 -> PaidCopy.insufficient(PaidCalls.format(outcome.required ?: s.cost ?: 0.0), PaidCalls.format(outcome.available ?: s.balance ?: 0.0))
                        422 -> L.aiImageGenerator.errorContentPolicy
                        429 -> L.aiImageGenerator.errorRateLimit
                        else -> L.aiImageGenerator.errorGeneric
                    }
                    setState { it.copy(running = false, unresolved = if (ended) false else it.unresolved || f.intent != null, notice = if (ended) null else it.notice, alert = alert) }
                    if (ended) refresh(f.owner)
                }
            }
        }
    }

    fun giveUp() {
        val f = flow ?: return
        if (current.running || !current.unresolved) return
        scope.launch {
            f.settle()
            setState { it.copy(unresolved = false, notice = null) }
        }
    }

    /** RN _handleInsert: the image goes into the editor that opened this screen, if its account is still signed in. */
    fun insert(): Boolean {
        val inserted = current.resultUrl?.let { editor?.insertAiImage(it) } ?: false
        if (inserted) flow?.used()
        return inserted
    }

    /** RN "Generate Again": back to the form. The next image is a new one, with a new key. */
    fun generateAgain() {
        flow?.used()
        setState { it.copy(resultUrl = null, notice = null) }
    }

    companion object {
        const val KIND = "image"

        /** Where the standalone screen's unanswered request waits (an editor's waits under its own draft). */
        const val STANDALONE_SCOPE = "standalone"
        const val MAX_PROMPT = 1000
        const val DEFAULT_RATIO = "4:3"

        /** RN ASPECT_RATIOS. */
        val RATIOS = listOf("1:1", "16:9", "9:16", "4:3", "3:4", "3:2", "2:3")

        val TITLE: String get() = L.aiImageGenerator.title
        val PROMPT_LABEL: String get() = L.aiImageGenerator.promptLabel
        val PROMPT_PLACEHOLDER: String get() = L.aiImageGenerator.promptPlaceholder
        val GENERATING: String get() = L.aiImageGenerator.generating
    }
}
