package com.ecency.core.app

import com.ecency.core.api.ecency.AiTranscribePrice
import com.ecency.core.api.model.long
import com.ecency.core.api.model.obj
import com.ecency.core.api.model.str
import com.ecency.core.api.rpc.HttpResult
import com.ecency.core.l10n.L
import com.ecency.core.render.js.Js
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.coroutines.cancellation.CancellationException

/**
 * The platform's microphone recorder (Android MediaRecorder, iOS AVAudioRecorder): AAC in an .m4a file, as RN's
 * expo-audio HIGH_QUALITY preset, written to a private folder of the app that the system does not purge and that
 * is never backed up. A clip is known by its file name only (the folder's path changes with an app update); the
 * recorder resolves it against its folder as it is now. Called on the main thread except [read].
 */
interface DictationRecorder {
    /** Whether the microphone permission is granted. The apps ask for it themselves when it is not. */
    fun hasPermission(): Boolean

    /**
     * Starts a recording into a new file whose name begins with [ownerTag] and an underscore ([DictationClips.tag]:
     * 16 hex digits standing for the account, so no account name is on a path). False when the recorder or the
     * audio session refused, or [ownerTag] is not such a tag.
     */
    fun start(ownerTag: String): Boolean

    /** Stops the recording and returns its file's name, or null when there is nothing usable. */
    fun stop(): String?

    /** Stops a recording in progress and deletes what it wrote. */
    fun cancel()

    /** The bytes of the clip named [path], null when it is gone or larger than the server takes. Called off the main thread. */
    fun read(path: String): ByteArray?

    fun delete(path: String)

    /** The names of the recordings on the device, without one in progress. Which of them go is decided by [DictationClips]. */
    fun clipNames(): List<String>
}

/**
 * Whose clip is whose. A clip belongs to the account that recorded it: its name starts with that account's tag
 * (the first 8 bytes of the SHA-256 of the name, in hex, as the draft files are named). One account leaving the
 * device takes its own clips and leaves another account's waiting clip, and the paid request it belongs to, alone.
 */
object DictationClips {
    private const val TAG_LENGTH = 16

    fun tag(owner: String): String = com.ecency.core.hive.sha256(owner.encodeToByteArray()).copyOf(TAG_LENGTH / 2).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

    fun isTag(text: String): Boolean = text.length == TAG_LENGTH && text.all { it in '0'..'9' || it in 'a'..'f' }

    /** The tag a clip's name carries; null for a clip of a build that did not tag them. */
    fun tagOf(name: String): String? = name.take(TAG_LENGTH).takeIf { isTag(it) && name.getOrNull(TAG_LENGTH) == '_' }

    /**
     * A sheet of [owner] tidies up: that account's stray clips go (what a killed app left half recorded). The ones a
     * request of the account names stay, whichever editor it was made in: unsent, or needed to fetch a paid answer. Main thread.
     */
    internal suspend fun tidy(env: AppEnvironment, recorder: DictationRecorder, owner: String) {
        val tag = tag(owner)
        // listed before the requests are read: a clip that is recorded meanwhile is not among them
        val own = recorder.clipNames().filter { tagOf(it) == tag }.ifEmpty { return }
        // the device cannot say which are needed: none goes
        val needed = env.paidIntents.named(owner, DictationModel.KIND, "clip") ?: return
        own.filter { it !in needed }.forEach(recorder::delete)
    }

    /**
     * Accounts left the device ([owners]; null: all of them, a wipe): their clips go, and so does every clip
     * without a tag, which nobody can be shown to own.
     */
    fun purgeLeft(recorder: DictationRecorder, owners: List<String>?) {
        val tags = owners?.map(::tag)?.toSet()
        recorder.clipNames().filter { name -> tags == null || tagOf(name).let { it == null || it in tags } }.forEach(recorder::delete)
    }
}

enum class DictationPhase { IDLE, RECORDING, TRANSCRIBING }

/**
 * Why a stopped recording waits unsent. Its [code] is stored with the recording ([PaidIntent.held]); the text is read
 * when it is shown, in the language of that moment.
 */
internal enum class HeldReason(val code: String) {
    LOCKED("locked"),
    NO_BACKGROUND("no_background"),
    STOPPED("stopped"),
    FOCUS_LOST("focus_lost"),
    INTERRUPTED("interrupted"),
    ACCOUNT("account"),

    /** The sheet closed, or the app ended before the recording was sent. */
    CLOSED("closed"),

    /** Stopped, or tapped to be sent, as free, and no longer free. */
    COST("cost"),

    /** The server could not transcribe it and charged nothing. */
    FAILED("failed"),

    /** It went out before and may be paid for, but its text can no longer be fetched: sent again, it is a new request. */
    TOO_OLD("too_old"),
    ;

    val text: String
        get() = when (this) {
            LOCKED -> DictationModel.HELD_LOCKED
            NO_BACKGROUND -> DictationModel.HELD_NO_BACKGROUND
            STOPPED -> DictationModel.HELD_STOPPED
            FOCUS_LOST -> DictationModel.HELD_FOCUS_LOST
            INTERRUPTED -> DictationModel.HELD_INTERRUPTED
            ACCOUNT -> DictationModel.HELD_ACCOUNT
            CLOSED -> DictationModel.HELD_CLOSED
            COST -> L.native.dictation.noLongerFree
            FAILED -> DictationModel.FAILED
            TOO_OLD -> PaidCopy.TOO_OLD
        }

    /** The recording was stopped, which is no failure: the alert says so in its title. */
    val isStop: Boolean get() = this != COST && this != FAILED && this != TOO_OLD

    companion object {
        fun of(code: String?): HeldReason = entries.firstOrNull { it.code == code } ?: CLOSED
    }
}

data class DictationState(
    val owner: String? = null,
    val priceLoading: Boolean = true,
    val price: AiTranscribePrice? = null,
    val priceFailed: Boolean = false,
    /** The balance as the server prints it; RN's sheet does not show one. */
    val balanceText: String? = null,
    val phase: DictationPhase = DictationPhase.IDLE,
    /** Whole seconds recorded, rounded up (the server bills started units). */
    val seconds: Int = 0,
    /** The app has to show the system's microphone prompt and answer with [DictationModel.permissionAnswered]. */
    val askPermission: Boolean = false,
    val denied: Boolean = false,
    val recorderFailed: Boolean = false,
    val unavailable: Boolean = false,
    /** Transcripts inserted since the sheet opened. */
    val segments: Int = 0,
    /** A clip was sent and has no result: null, or what the button does about it. */
    val retry: Retry? = null,
    val notice: String? = null,
    val alert: String? = null,
    /** The message of the clip held unsent, as it was written, so a later language change still matches it. */
    val heldAlert: String? = null,
    /** The clip that waits went out before ([HeldReason.TOO_OLD]): giving it up may give up points. */
    val mayBePaid: Boolean = false,
) {
    /**
     * [CHECK]: the request may have been charged, only its key may be sent again. [TRY]: it was refused uncharged
     * (RN "Try again"). [CONFIRM]: the clip waits unsent ([HeldReason]), and it only goes out when the user taps the
     * button that names the cost.
     */
    enum class Retry { CHECK, TRY, CONFIRM }

    /** As [TipState.unsent]: a recording, or a clip without its text. */
    val unsent: Boolean get() = phase != DictationPhase.IDLE || retry != null

    val isPriceReady: Boolean get() = price != null && !priceLoading && !priceFailed

    /**
     * The alert's own title, or null for the generic failure title. A clip held unsent (the notification's Stop, the
     * lock, a call) is not a failure: it says "Recording stopped". Nor is one without a word in it: the sheet's own title.
     */
    val alertTitle: String?
        get() = when (alert) {
            null -> null
            heldAlert -> DictationModel.HELD_TITLE
            DictationModel.EMPTY -> DictationModel.TITLE
            else -> null
        }

    val busy: Boolean get() = phase == DictationPhase.TRANSCRIBING || askPermission

    val clock: String get() = "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"

    /** What stopping now would cost; null until the price is known. */
    val estimatedCost: Double? get() = price?.takeIf { isPriceReady }?.cost(seconds)

    /** RN's cost line: the rate before recording, the running total while recording. */
    val costLine: String
        get() {
            val p = price?.takeIf { isPriceReady } ?: return L.dictation.priceLoading
            val cost = p.cost(seconds)
            return when {
                phase != DictationPhase.RECORDING -> L.native.plurals.dictation.rate(n = PaidCalls.format(p.unitCost), s = p.unitSeconds)
                cost > 0 -> L.dictation.costRunning(n = PaidCalls.format(cost))
                else -> L.dictation.costRunningFree
            }
        }

    val freeLine: String?
        get() = price?.takeIf { isPriceReady && phase != DictationPhase.RECORDING && it.freeRemaining > 0 }?.let { L.dictation.freeRemaining(n = it.freeRemaining.toString(), s = it.unitSeconds.toString()) }

    val hintLine: String?
        // not while a stopped recording waits: there is nothing to stop
        get() = price?.takeIf { isPriceReady && phase != DictationPhase.TRANSCRIBING && retry == null }?.let {
            if (segments > 0) L.native.dictation.inserted else L.native.plurals.dictation.stopHint(m = it.maxSeconds / 60)
        }

    val balanceLine: String? get() = balanceText?.let { L.native.dictation.balance(balance = PaidCalls.balance(it), unit = PaidCopy.POINTS) }

    /**
     * What "Give up" asks before it throws the clip away. Points are only mentioned where they may have been
     * spent: a clip that was held back and never sent, and one the server refused without charging (402, 429),
     * cost nothing.
     */
    val giveUpConfirm: String
        get() = when (retry) {
            Retry.CONFIRM -> if (mayBePaid) PaidCopy.GIVE_UP_CONFIRM else DictationModel.GIVE_UP_NOT_SENT
            Retry.TRY -> DictationModel.GIVE_UP_NOT_CHARGED
            else -> PaidCopy.GIVE_UP_CONFIRM
        }

    /**
     * The main button. RN's "Stop" is the tap that spends points, with no confirmation; here it also says how
     * many. "Check again" sends the same clip with the same key and never charges anew.
     */
    val mainLabel: String
        get() = when {
            phase == DictationPhase.RECORDING -> estimatedCost?.let { if (it > 0) L.native.dictation.stopPoints(cost = PaidCalls.format(it)) else L.native.dictation.stopFree } ?: L.transfer.stop
            retry == Retry.CONFIRM -> estimatedCost?.let { L.native.dictation.transcribePoints(cost = PaidCalls.format(it)) } ?: L.native.dictation.transcribe
            retry == Retry.CHECK -> PaidCopy.CHECK_AGAIN
            retry == Retry.TRY -> L.aiAssist.tryAgain
            segments > 0 -> L.dictation.recordMore
            else -> L.dictation.start
        }

    val mainEnabled: Boolean
        get() = when {
            phase == DictationPhase.RECORDING -> true
            retry != null -> !busy
            else -> !busy && isPriceReady && !unavailable
        }
}

/**
 * RN `dictationModal` and `useDictationRecorder` over the SDK's `useAiTranscribe`: record, stop, and the
 * transcript goes into the editor at the caret; the sheet stays open for the next segment. Recognition runs
 * on Ecency's server: the clip is uploaded and paid for in points per started unit when Stop is tapped (no
 * confirmation step, as RN; the running cost is on screen and on the button).
 *
 * - One idempotency key per clip, stored with the clip's file name before the upload leaves and reused by
 *   every later request for it (RN keeps it in memory across "Try again" only). A lost answer or a timeout
 *   is "Check again", never a second upload by itself and never a new key.
 * - A recording starts only in the foreground, unlocked, for the editor's account. It goes on in the
 *   background (Android's `microphone` foreground service with its notification, iOS's audio background mode,
 *   [DictationSessions]); the notification's Stop holds the clip unsent (it is reachable on the lock screen).
 * - What was recorded is never thrown away without the user's "Give up": the app lock, a call, another account, the
 *   sheet closing or the app ending stop a recording and keep its clip unsent ([PaidIntent.held], stored with the
 *   editor it was made in) until the user taps "Transcribe" in that editor's sheet. RN dropped it when the sheet
 *   closed. Only a logout or a wipe deletes it with the account.
 * - The clip's file is deleted as soon as its transcript is in the text, or it is given up. Files no request names
 *   go when a sheet of their account opens or closes ([DictationClips.tidy]).
 */
class DictationModel internal constructor(private val env: AppEnvironment, private val editor: AiTextTarget) :
    StateModel<DictationState>(DictationState(), env.dispatchers) {
    private var flow: PaidFlow<String>? = null
    private var started = false
    /** [SecurityConfig.monotonicMillis]: the length is billed, and the phone's clock can be set meanwhile. */
    private var startedAtMillis = 0L
    private var tick: Job? = null

    /** The current clip may have reached the server: it was read and handed to the transport, now or before a restart. */
    private var mayHaveBeenSent = false
    private val price = ShownPrice(env)

    /** The platform shows this recording in the background (notification and Stop); else it may not go on there. */
    private var backgroundShown = true

    private val recorder: DictationRecorder? get() = env.dictationRecorder

    fun start() {
        if (started) return
        started = true
        val owner = editor.aiOwner ?: return
        val f = PaidFlow(env, owner, KIND, editor::paidScope, PaidRunner(env, ::send, ::parse), ::ends)
        flow = f
        setState { it.copy(owner = owner, unavailable = recorder == null) }
        // a recording never goes on behind the lock screen or for another account
        scope.launch { env.appLock.state.collect { if (it.hidesContent) locked() } }
        // nothing visible would be left to stop it: a recording without its background notification stops on leaving
        scope.launch { env.events.collect { if (it is AppEvent.Backgrounded && !backgroundShown) holdRecording(HeldReason.NO_BACKGROUND) } }
        scope.launch {
            env.session.state.collect {
                if (it.username != owner) stopKeeping(HeldReason.ACCOUNT)
                // signed out or wiped: the account's clip does not stay behind for a "Check again" that can never run
                dropIfLeft()
            }
        }
        scope.launch {
            val earlier = f.restore()
            val clip = earlier?.payload?.str("clip")
            if (earlier != null && (clip == null || withContext(dispatchers.io) { recorder?.read(clip) } == null)) {
                // the clip is gone: its request cannot be asked for again, and that is said, not hidden
                f.settle()
                setState { it.copy(alert = CLIP_LOST) }
            } else if (earlier?.held != null) {
                // recorded in this editor and not sent (README "Background media")
                waits(HeldReason.of(earlier.held), earlier.payload.long("duration_ms") ?: 0)
            } else if (earlier != null) {
                mayHaveBeenSent = true
                setState { it.copy(retry = DictationState.Retry.CHECK, notice = PaidCopy.RESTORED) }
            }
            recorder?.let { DictationClips.tidy(env, it, owner) }
            refresh(owner)
        }
    }

    /** Price and balance of [owner]. True when the price was read. */
    private suspend fun refresh(owner: String): Boolean {
        val price = try {
            env.aiApi.transcribePrice(owner)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ErrorReports.quiet(e, "dictation.price")
            null
        }
        if (price != null) this.price.wasRead()
        // a price that cannot be read again is the last known cost, and never free
        setState { it.copy(priceLoading = false, price = price ?: it.price?.copy(freeRemaining = 0), priceFailed = price == null && it.price == null) }
        val points = try {
            env.aiApi.points(owner)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ErrorReports.quiet(e, "dictation.points")
            null
        }
        if (points != null) setState { it.copy(balanceText = points) }
        return price != null
    }

    /** RN's "Try again" under "Could not load transcription pricing." */
    fun reloadPrice() {
        val owner = current.owner ?: return
        setState { it.copy(priceLoading = true, priceFailed = false) }
        scope.launch { refresh(owner) }
    }

    private suspend fun send(intent: PaidIntent): HttpResult {
        // a clip that cannot be read never leaves the device: that is not an unknown result
        val path = intent.payload.str("clip") ?: throw PaidNotSent("no clip")
        val audio = withContext(dispatchers.io) { recorder?.read(path) } ?: throw PaidNotSent("clip unreadable")
        mayHaveBeenSent = true
        return env.aiApi.transcribe(intent.owner, audio, intent.payload.long("duration_ms") ?: 0, intent.key, "ecency-${env.randomString()}${env.randomString()}")
    }

    private fun parse(json: kotlinx.serialization.json.JsonElement): String? =
        (json.obj()?.get("text") as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.length <= MAX_TEXT }

    /**
     * RN keeps the clip and its key after 402 and 429 ("Try again"); other refusals end as in [PaidFlow.endsIntent]. A
     * transcript ends it once it is in the text ([submit]).
     */
    private fun ends(outcome: PaidOutcome<*>): Boolean = when {
        outcome is PaidOutcome.Delivered -> false
        outcome is PaidOutcome.Refused && (outcome.status == 402 || outcome.status == 429) -> false
        else -> PaidFlow.endsIntent(outcome)
    }

    /** A recording starts only in the foreground, unlocked, for the editor's account. */
    private fun mayRecord(): Boolean = env.isForeground && maySend()

    /** A stopped clip is sent (points spent) only unlocked, for the editor's account; in the background too. */
    private fun maySend(): Boolean {
        val owner = current.owner ?: return false
        return !env.appLock.current.hidesContent && env.session.current.username == owner
    }

    /** The main button: Record, Stop, or the retry of a clip without a result. */
    fun main() {
        val s = current
        when {
            s.phase == DictationPhase.RECORDING -> stop()
            // asked for as it is, and never charged anew
            s.retry == DictationState.Retry.CHECK -> if (!s.busy) submit()
            // points are spent for the account that recorded, unlocked ([submit])
            s.retry != null -> if (!s.busy && (flow?.intent?.held == null || maySend())) submitAsShown()
            else -> record()
        }
    }

    private fun record() {
        val s = current
        val r = recorder ?: return
        if (s.phase != DictationPhase.IDLE || s.busy || !s.isPriceReady || !mayRecord()) return
        setState { it.copy(denied = false, recorderFailed = false, seconds = 0, alert = null) }
        if (!r.hasPermission()) {
            setState { it.copy(askPermission = true) }
            return
        }
        begin(r)
    }

    /** The answer to the system's microphone prompt. */
    fun permissionAnswered(granted: Boolean) {
        if (!current.askPermission) return
        setState { it.copy(askPermission = false, denied = !granted) }
        val r = recorder ?: return
        // the prompt took the app out of the foreground for a moment: the rules are checked again
        if (granted && mayRecord() && current.phase == DictationPhase.IDLE) begin(r)
    }

    private fun begin(r: DictationRecorder) {
        val owner = current.owner
        val ok = owner != null && runCatching { r.start(DictationClips.tag(owner)) }.getOrDefault(false)
        if (!ok) {
            setState { it.copy(recorderFailed = true) }
            return
        }
        startedAtMillis = env.security.monotonicMillis()
        setState { it.copy(phase = DictationPhase.RECORDING, seconds = 0, notice = null) }
        backgroundShown = env.dictationSessions.started(this)
        val max = current.price?.maxSeconds ?: DEFAULT_MAX_SECONDS
        tick?.cancel()
        tick = scope.launch {
            while (true) {
                delay(TICK_MILLIS)
                val elapsed = env.security.monotonicMillis() - startedAtMillis
                setState { it.copy(seconds = ((elapsed + 999) / 1000).toInt()) }
                // RN: a second before the server's cap, so the clip is not refused after its upload
                if (elapsed >= (max - 1) * 1000L) {
                    stop()
                    break
                }
            }
        }
    }

    private fun stop() {
        if (current.phase != DictationPhase.RECORDING) return
        val r = recorder ?: return
        tick?.cancel()
        env.dictationSessions.ended(this)
        // taken before the recorder flushes: the figure the user saw is the one that is billed
        val elapsed = (env.security.monotonicMillis() - startedAtMillis).coerceAtLeast(1)
        val path = runCatching { r.stop() }.getOrNull()
        if (path == null) {
            runCatching { r.cancel() }
            setState { it.copy(phase = DictationPhase.IDLE, recorderFailed = true) }
            return
        }
        if (droppedAsEmpty(path, elapsed)) return
        // a stored request from here on, unsent until it goes out: whatever ends the sheet or the app now, it is offered again
        keep(path, elapsed, HeldReason.CLOSED)
        // stopping is the moment points are spent: only for the account that owns the editor, signed in right now
        if (!maySend()) {
            waits(if (env.appLock.current.hidesContent) HeldReason.LOCKED else HeldReason.ACCOUNT, elapsed)
            return
        }
        // the button named the cost of the seconds on screen: the last part of one may begin another unit
        val shown = current.estimatedCost
        setState { it.copy(seconds = ((elapsed + 999) / 1000).toInt()) }
        submitAsShown(shown)
    }

    /**
     * Sends the clip that was kept, if it costs no more than the button said, [shown] ([ShownPrice]). Else, and when the
     * button could not name a cost (null), the button says it now and waits for another tap.
     */
    private fun submitAsShown(shown: Double? = current.estimatedCost) {
        val owner = current.owner ?: return
        val isKnown = shown != null && !price.isOld
        if (isKnown && current.estimatedCost == shown) return submit()
        setState { it.copy(phase = DictationPhase.TRANSCRIBING, alert = null) }
        scope.launch {
            val read = isKnown || refresh(owner)
            val rose = if (shown == null) L.dictation.priceError.takeIf { !read }
            else ShownPrice.rose(shown, current.estimatedCost ?: shown, read, unread = L.dictation.priceError) { L.native.dictation.noLongerFreeCost(cost = it) }
            setState { it.copy(phase = DictationPhase.IDLE) }
            if (rose == null && shown != null) return@launch submit()
            val waiting = flow?.intent?.takeIf { it.held != null }
            // known not to be free: that text is shown again after a restart
            if (waiting != null && read && shown == 0.0) flow?.hold(waiting.payload, HeldReason.COST.code)
            setState { it.copy(retry = if (waiting != null) DictationState.Retry.CONFIRM else it.retry, alert = rose) }
        }
    }

    /** The clip [path] is this editor's request now, not sent yet. */
    private fun keep(path: String, millis: Long, reason: HeldReason) {
        flow?.hold(buildJsonObject { put("clip", path); put("duration_ms", millis) }, reason.code)
    }

    /** The clip that was kept waits for the user's tap on the button that names its cost. */
    private fun waits(reason: HeldReason, millis: Long) = setState {
        it.copy(
            phase = DictationPhase.IDLE,
            seconds = ((millis + 999) / 1000).toInt(),
            retry = DictationState.Retry.CONFIRM,
            alert = reason.text,
            heldAlert = if (reason.isStop) reason.text else null,
            mayBePaid = reason == HeldReason.TOO_OLD,
        )
    }

    /** Sends the clip that was kept: for the first time, or again for its result. */
    private fun submit() {
        val f = flow ?: return
        val request = f.intent ?: return
        val r = recorder ?: return
        val clip = request.payload.str("clip") ?: return
        if (current.phase == DictationPhase.TRANSCRIBING) return
        // only asked about: it may have been charged already
        val isCheck = request.held == null && current.retry == DictationState.Retry.CHECK
        setState { it.copy(phase = DictationPhase.TRANSCRIBING, retry = it.retry.takeIf { request.held == null }, alert = null) }
        scope.launch {
            if (request.held != null) {
                // a new clip is checked before it is a paid request: unreadable or over the size the server takes
                mayHaveBeenSent = false
                if (withContext(dispatchers.io) { r.read(clip) } == null) {
                    f.settle()
                    r.delete(clip)
                    setState { it.copy(phase = DictationPhase.IDLE, seconds = 0, alert = NOT_READ) }
                    return@launch
                }
            }
            // the price and the clip were read before this: the app may be locked by now, or another account signed in
            if (!isCheck && !maySend()) {
                val isLocked = env.appLock.current.hidesContent
                if (request.held != null) waits(if (isLocked) HeldReason.LOCKED else HeldReason.ACCOUNT, request.payload.long("duration_ms") ?: 0)
                else setState { it.copy(phase = DictationPhase.IDLE, alert = PaidCopy.otherAccount(f.owner).takeIf { !isLocked }) }
                return@launch
            }
            price.expire()
            val outcome = f.ask(payload = { request.payload }, onPending = { setState { it.copy(notice = PaidCopy.PENDING) } })
            when (outcome) {
                is PaidOutcome.Delivered -> if (!f.ownerSignedIn()) {
                    // the payer switched away while it ran: the clip and its key stay for their "Check again"
                    setState { it.copy(phase = DictationPhase.IDLE, retry = DictationState.Retry.CHECK, alert = PaidCopy.otherAccount(f.owner)) }
                } else {
                    val text = outcome.value
                    val silent = Js.trim(text).isEmpty()
                    if (silent || editor.insertDictation(text)) {
                        f.settle()
                        // RN: a silent clip still costs points, so it is said
                        setState {
                            it.copy(
                                phase = DictationPhase.IDLE, seconds = 0, retry = null, notice = null,
                                alert = if (silent) EMPTY else null, segments = if (silent) it.segments else it.segments + 1,
                            )
                        }
                    } else {
                        // the text takes nothing right now (it is being published): paid for, so it can be fetched again
                        setState { it.copy(phase = DictationPhase.IDLE, retry = DictationState.Retry.CHECK, notice = PaidCopy.RESTORED) }
                    }
                    refresh(f.owner)
                }
                is PaidOutcome.Pending -> setState { it.copy(phase = DictationPhase.IDLE, retry = DictationState.Retry.CHECK, notice = PaidCopy.PENDING) }
                PaidOutcome.Unknown -> setState {
                    it.copy(phase = DictationPhase.IDLE, retry = DictationState.Retry.CHECK, notice = if (f.stored) PaidCopy.UNKNOWN else PaidCopy.UNKNOWN + " " + PaidCopy.NOT_STORED)
                }
                is PaidOutcome.Refused -> if (outcome.status == PaidCalls.TOO_OLD) {
                    // the recording stays, for a new request at the cost its button names
                    f.hold(request.payload, HeldReason.TOO_OLD.code)
                    setState { it.copy(notice = null) }
                    waits(HeldReason.TOO_OLD, request.payload.long("duration_ms") ?: 0)
                } else {
                    // not transcribed and not charged: the recording stays for "Try again" (RN too), as a new request
                    val again = outcome.status >= 500
                    if (f.intent == null && again) f.hold(request.payload, HeldReason.FAILED.code)
                    val kept = f.intent != null
                    val alert = when (outcome.status) {
                        PaidCalls.ACCOUNT_CHANGED -> PaidCopy.otherAccount(f.owner)
                        PaidCalls.NOT_SENT -> if (mayHaveBeenSent) CLIP_LOST else NOT_READ
                        401, 403 -> PaidCopy.SIGN_IN_AGAIN
                        402 -> L.dictation.errorInsufficientPoints
                        429 -> L.dictation.errorRateLimited
                        400 -> L.dictation.errorTooLong
                        else -> FAILED
                    }
                    val retry = when {
                        !kept -> null
                        // the clip may be paid for: only asked about, never "Try again"
                        f.mayBeCharged -> DictationState.Retry.CHECK
                        outcome.status == 402 || outcome.status == 429 || again -> DictationState.Retry.TRY
                        else -> DictationState.Retry.CHECK
                    }
                    setState { it.copy(phase = DictationPhase.IDLE, seconds = if (kept) it.seconds else 0, retry = retry, notice = if (kept) it.notice else null, alert = alert) }
                    if (!kept) refresh(f.owner)
                }
            }
            if (f.intent == null || env.localDrafts.hasLeft(f.owner)) r.delete(clip)
        }
    }

    /** "Give up" after its confirmation: the clip and its key are dropped. */
    fun giveUp() {
        val f = flow ?: return
        if (current.busy || current.retry == null) return
        scope.launch {
            val clip = f.intent?.payload?.str("clip")
            f.settle()
            clip?.let { recorder?.delete(it) }
            setState { it.copy(retry = null, notice = null, seconds = 0) }
        }
    }

    /** The account left the device: a recording in progress stops and is thrown away. Nothing is uploaded, so nothing is charged. */
    fun interrupt() {
        tick?.cancel()
        env.dictationSessions.ended(this)
        if (current.phase == DictationPhase.RECORDING) runCatching { recorder?.cancel() }
        if (current.phase == DictationPhase.RECORDING || current.askPermission) {
            setState { it.copy(phase = if (it.phase == DictationPhase.RECORDING) DictationPhase.IDLE else it.phase, askPermission = false, seconds = 0) }
        }
    }

    fun clearAlert() = setState { it.copy(alert = null) }

    /** Stop from outside the sheet (the background notification): the same as the sheet's Stop while recording. */
    fun stopRecording() {
        if (current.phase == DictationPhase.RECORDING) stop()
    }

    /** The sheet left the screen and nobody closed it (another screen, the lock): a recording never goes on out of sight in the app. */
    fun sheetHidden() = stopKeeping(leftReason)

    private val leftReason get() = if (env.appLock.current.hidesContent) HeldReason.LOCKED else HeldReason.CLOSED

    internal fun backgroundUnavailable() {
        backgroundShown = false
        if (!env.isForeground) holdRecording(HeldReason.NO_BACKGROUND)
    }

    /** The lock engaged: a recording stops and waits, unsent, behind it; a permission prompt is dropped. */
    private fun locked() = stopKeeping(HeldReason.LOCKED)

    /** A recording stops and waits unsent, for [reason]; a permission prompt is dropped. */
    private fun stopKeeping(reason: HeldReason) {
        val leaves = current.owner?.let(env.localDrafts::hasLeft) == true
        if (current.phase == DictationPhase.RECORDING && !leaves) holdRecording(reason) else interrupt()
    }

    /**
     * Stops a recording and keeps its clip unsent ([DictationState.Retry.CONFIRM]): it goes out only when the user taps
     * "Transcribe" (unlocked, the owner signed in), or is deleted by "Give up". Nothing is charged until then.
     */
    internal fun holdRecording(reason: HeldReason) {
        if (current.phase != DictationPhase.RECORDING) return
        val r = recorder ?: return
        tick?.cancel()
        env.dictationSessions.ended(this)
        val elapsed = (env.security.monotonicMillis() - startedAtMillis).coerceAtLeast(1)
        val path = runCatching { r.stop() }.getOrNull()
        if (path == null) {
            runCatching { r.cancel() }
            setState { it.copy(phase = DictationPhase.IDLE, seconds = 0, recorderFailed = true) }
            return
        }
        if (droppedAsEmpty(path, elapsed)) return
        keep(path, elapsed, reason)
        waits(reason, elapsed)
    }

    /**
     * A clip of [millis], too short for a word (a double tap on Record, which ends in Stop), goes, and costs nothing: it is said.
     */
    private fun droppedAsEmpty(path: String, millis: Long): Boolean {
        if (millis >= MIN_CLIP_MILLIS) return false
        runCatching { recorder?.delete(path) }
        setState { it.copy(phase = DictationPhase.IDLE, seconds = 0, alert = EMPTY) }
        return true
    }

    override fun close() {
        // the lock may close the sheet before the lock's own collector ran
        stopKeeping(leftReason)
        val owner = flow?.owner
        val r = recorder
        if (owner != null && r != null) {
            dropIfLeft()
            env.background.launch { DictationClips.tidy(env, r, owner) }
        }
        super.close()
    }

    /** The account left the device (logout, wipe): this sheet's clip is deleted, as the teardown deleted its stored request. */
    private fun dropIfLeft() {
        val f = flow ?: return
        if (env.localDrafts.hasLeft(f.owner)) f.intent?.payload?.str("clip")?.let { runCatching { recorder?.delete(it) } }
    }

    companion object {
        const val KIND = "transcribe"

        /** RN DEFAULT_MAX_SECONDS. */
        const val DEFAULT_MAX_SECONDS = 300
        const val TICK_MILLIS = 250L

        /** A shorter clip holds no word. */
        const val MIN_CLIP_MILLIS = 500L

        /** The server stores 20000 characters of a transcript. */
        const val MAX_TEXT = 100_000

        val TITLE: String get() = L.dictation.title
        val HELD_TITLE: String get() = L.native.dictation.heldTitle
        val HELD_LOCKED: String get() = L.native.dictation.heldLocked
        val HELD_NO_BACKGROUND: String get() = L.native.dictation.heldNoBackground
        val HELD_STOPPED: String get() = L.native.dictation.heldStopped
        val HELD_FOCUS_LOST: String get() = L.native.dictation.heldFocusLost
        val HELD_INTERRUPTED: String get() = L.native.dictation.heldInterrupted
        val HELD_ACCOUNT: String get() = L.native.dictation.heldAccount
        val HELD_CLOSED: String get() = L.native.dictation.heldClosed

        val DENIED: String get() = L.dictation.denied
        val RECORDER_ERROR: String get() = L.dictation.errorRecorder
        val PRICE_ERROR: String get() = L.dictation.priceError
        val EMPTY: String get() = L.dictation.errorEmpty
        val FAILED: String get() = L.dictation.errorFailed
        val UNAVAILABLE: String get() = L.native.dictation.unavailable
        val NOT_READ: String get() = L.native.dictation.notRead
        val GIVE_UP_NOT_SENT: String get() = L.native.dictation.giveUpNotSent
        val GIVE_UP_NOT_CHARGED: String get() = L.native.dictation.giveUpNotCharged
        val CLIP_LOST: String get() = L.native.dictation.clipLost
    }
}

/** What a platform shows while a dictation records, so it can go on in the background (README "Background media"). */
interface DictationHost {
    /**
     * A recording started (always in the foreground). Android starts its `microphone` foreground service with a
     * visible notification and a Stop action; iOS keeps the session active (the system shows its recording indicator).
     * False when the platform cannot show that (the service was refused, notifications are off): the recording then
     * stops and is held when the app leaves the foreground, as nothing visible would be left to stop it.
     */
    fun recordingStarted(): Boolean

    /** The recording ended, for any reason: the service and its notification go. */
    fun recordingEnded()
}

/**
 * The one dictation that records, app-wide, for the platform's background session and its notification. The
 * notification's Stop and the system taking the microphone (a call) stop it and keep the clip unsent until the user
 * confirms in the app (a notification can be tapped on the lock screen, so it never spends points). Main thread only.
 */
class DictationSessions {
    var host: DictationHost? = null
    private var active: DictationModel? = null

    val isRecording: Boolean get() = active != null

    /** False when the platform could not show its background recording ([DictationHost.recordingStarted]). */
    internal fun started(model: DictationModel): Boolean {
        active = model
        val h = host ?: return true
        return runCatching { h.recordingStarted() }.getOrDefault(false)
    }

    /** The platform's background session failed after it started (Android: the foreground service was refused). */
    fun backgroundUnavailable() {
        active?.backgroundUnavailable()
    }

    internal fun ended(model: DictationModel) {
        if (active !== model) return
        active = null
        runCatching { host?.recordingEnded() }
    }

    /**
     * The notification's Stop action. It can be tapped on the lock screen without unlocking, so it never spends
     * points: the recording stops and its clip waits unsent ([DictationModel.HELD_STOPPED]) until the user taps
     * "Transcribe (N Points)" in the app.
     */
    fun stopFromNotification() {
        active?.holdRecording(HeldReason.STOPPED)
    }

    /** A call or another app took the microphone: the clip so far waits for the user's yes. */
    fun systemInterrupted() {
        active?.holdRecording(HeldReason.INTERRUPTED)
    }

    /** The system took the audio focus from the recording (a call, an alarm): the clip so far waits for the user's yes. */
    fun audioFocusLost() {
        active?.holdRecording(HeldReason.FOCUS_LOST)
    }

    /** Teardown (accounts left the device): the recording stops and is thrown away. */
    internal fun stopAll() {
        active?.interrupt()
    }

    /** The app is ending (swiped away): the recording stops and its clip waits unsent for the next start. */
    fun appEnding() {
        active?.holdRecording(HeldReason.CLOSED)
    }
}
