package com.ecency.core.app

import com.ecency.core.api.broadcast.BroadcastException
import com.ecency.core.api.broadcast.ChainRefusal
import com.ecency.core.auth.AuthException
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.cancellation.CancellationException

/**
 * Handled failures to Sentry (README "Crash reporting", "Handled errors"): every failure the UI shows goes through
 * [AppError.from] / [AppError.fromBroadcast] with a short stable `where` ("editor.publish", "post.vote") and lands
 * here as [handled]; a failure the app swallows on purpose (a quiet refresh, a best-effort read) is [quiet].
 *
 * One per process: [AppEnvironment] installs it over its own [AppEnvironment.crashReporter], which is
 * [CrashReporter.None] until the platform sets Sentry (and in tests, until a test sets a recording reporter). Before
 * that nothing is sent.
 *
 * - Never reported: a cancellation ([CancellationException], [ErrorKind.CANCELLED]) and RN's benign errors
 *   ([CrashScrubber.ignores]).
 * - Level "warning" with tag `expected=true` for what is not a bug of the app: no connection, a Keychain closed while
 *   the phone is locked, the user's own sign-in mistakes, the chain's per-user refusals (cooldown, Resource Credits, a paid-out post, a vote already cast) and the
 *   app's own refusals (an [AppException] without a cause). Everything else is "error".
 * - Grouping by an explicit fingerprint (never the stack of this one site, which would make one issue of every
 *   failure): `handled`, where, kind, exception type and the message with its numbers, hex, quoted names and @names
 *   replaced, cut to [MESSAGE_CHARS].
 * - Floods: one event per fingerprint per [THROTTLE_MILLIS], at most [MAX_REPORTS] errors and [MAX_WARNINGS] warnings per run (counted apart), and the same exception
 *   reported once however often it is mapped.
 * - Privacy: everything goes out as a [CrashReport], so every text passes the platform's `beforeSend` scrubber; the
 *   fingerprint's message is scrubbed here too. `where` names a place in the code, never user data.
 *
 * Total: it never throws into the code that called [AppError.from].
 */
@OptIn(ExperimentalAtomicApi::class)
object ErrorReports {
    const val THROTTLE_MILLIS = 5 * 60_000L
    const val MAX_REPORTS = 50
    const val MAX_WARNINGS = 30
    const val MESSAGE_CHARS = 120
    const val STACK_LINES = 40

    /**
     * Characters read of an exception's message. A server's whole page or a parser's excerpt says nothing more, and the
     * patterns below run on the thread that reports.
     */
    const val MAX_MESSAGE = 1_000

    /**
     * How many recent exceptions are remembered by identity. Common Kotlin has no identity hash on every target, so the
     * objects themselves are held: a short bounded list (an exception is mapped again right where it was first mapped).
     */
    private const val RECENT = 16

    private class Sink(val reporter: () -> CrashReporter, val nowMillis: () -> Long)

    /**
     * [lastSent]: when each fingerprint last went out, inside the throttle window only. [sent]: every fingerprint sent
     * in this run (at most the two caps). [recent]: the exceptions already reported, each with the code it was shown
     * with (null for an expected or quiet one).
     */
    private class Seen(
        val errors: Int,
        val warnings: Int,
        val lastSent: Map<String, Long>,
        val sent: Set<String>,
        val recent: List<Pair<Throwable, String?>>,
    )

    private val NONE = Seen(0, 0, emptyMap(), emptySet(), emptyList())
    private val sink = AtomicReference<Sink?>(null)
    private val seen = AtomicReference(NONE)

    /** [AppEnvironment] at its creation: the reports go to [reporter], with a fresh count and throttle. */
    internal fun install(reporter: () -> CrashReporter, nowMillis: () -> Long) {
        sink.store(Sink(reporter, nowMillis))
        seen.store(NONE)
        RcShortfall.reset()
    }

    /** [report] as it is, unless nothing is installed yet ([RcShortfall]'s counts). */
    /** Captures [report]; false when no reporter took it (none installed yet, or [CrashReporter.None]). */
    internal fun emit(report: CrashReport): Boolean {
        val reporter = sink.load()?.reporter?.invoke() ?: return false
        if (reporter === CrashReporter.None) return false
        reporter.capture(report)
        return true
    }

    /**
     * A failure the UI shows with its own text (a toast, an alert, an error line) at [where]: reported as handled, so a
     * lost connection still counts (as an expected one), unlike [quiet].
     */
    fun handled(e: Throwable, where: String) {
        AppError.from(e, where)
    }

    /**
     * A failure the UI shows, as [AppError.from] mapped it at [where]. Returns the code the screen shows with it (issue
     * #3660), the report's `error_code` tag: for a failure that is not expected (see the class comment), else null. The
     * code depends only on the fingerprint, so it is the same when this report is throttled or capped.
     */
    fun handled(e: Throwable, where: String, mapped: AppError): String? = try {
        val root = rootOf(e)
        // counted apart from this report's throttle (#3727)
        if (mapped.kind == ErrorKind.RESOURCE_CREDITS) RcShortfall.rejected(root, where)
        // a start the app runs again once the phone unlocked: nothing while the store is closed (as [quiet])
        if (skips(e, root, mapped.kind)) {
            null
        } else if (where in RUN_AGAIN_ON_UNLOCK && isDeviceLocked(root)) {
            // a trace for a later real error, should the start not run again
            sink.load()?.reporter()?.breadcrumb("storage", "closed until unlock", mapOf("where" to where))
            null
        } else {
            val expected = expected(e, root, mapped.kind)
            send(root, where, mapped.kind.name.lowercase(), expected, root)
        }
    } catch (t: Throwable) {
        // not reported: reporting must never fail the caller
        null
    }

    /**
     * A failure the app swallows on purpose at [where] (a quiet refresh, a best-effort background read): a warning. A
     * lost connection is not sent at all: offline, every quiet refresh would fail the same way.
     */
    fun quiet(e: Throwable, where: String) {
        try {
            val root = rootOf(e)
            val kind = AppError.kindOf(e)
            // a refused session is not sent either: the user is asked to sign in again, and auth.renewToken says why
            if (kind == ErrorKind.NETWORK || isSessionRefused(root) || skips(e, root, kind)) return
            // nor a read the app runs again once the phone unlocked: every one of them fails the same way until then
            if (where in RUN_AGAIN_ON_UNLOCK && isDeviceLocked(root)) return
            send(root, where, kind.name.lowercase(), true, root, quiet = true)
        } catch (t: Throwable) {
            // not reported: reporting must never fail the caller
        }
    }

    /**
     * A failure the iOS app caught that is not a Kotlin exception (a Swift error): [type] is its type name, [code] its
     * domain and code (`NSURLErrorDomain -1009`), which groups it, [message] its description (in the device language, so
     * it stays out of the fingerprint), [stack] whatever the platform has (may be empty). [network]: a lost connection,
     * a warning when shown and nothing when [quiet]. Otherwise [quiet] as [ErrorReports.quiet], else kind UNKNOWN.
     */
    fun foreign(type: String, code: String, message: String, stack: String, where: String, quiet: Boolean, network: Boolean) {
        try {
            if (network && quiet) return
            if (CrashScrubber.shouldDrop(type, message)) return
            val kind = if (network) ErrorKind.NETWORK else ErrorKind.UNKNOWN
            send(Foreign(type, code, message, stack), where, kind.name.lowercase(), quiet || network, null, quiet)
        } catch (t: Throwable) {
            // not reported: reporting must never fail the caller
        }
    }

    private class Foreign(val type: String, val code: String, message: String, val stack: String) : Throwable(message)

    private fun rootOf(e: Throwable): Throwable = if (e is AppException) e.cause ?: e else e

    private fun skips(e: Throwable, root: Throwable, kind: ErrorKind): Boolean =
        kind == ErrorKind.CANCELLED || e is CancellationException || root is CancellationException ||
            CrashScrubber.ignores(e) || CrashScrubber.ignores(root)

    private fun expected(e: Throwable, root: Throwable, kind: ErrorKind): Boolean = when {
        kind in EXPECTED_KINDS -> true
        ChainRefusal.of(e)?.isUsersOwn == true -> true
        e is AppException && e.cause == null -> true
        isSessionRefused(root) -> true
        isDeviceLocked(root) -> true
        isChatRefusal(root) -> true
        isSignupRefusal(root) -> true
        root is com.ecency.core.api.ecency.ImageUploadRefused -> true
        root is AuthException -> isUserMistake(root)
        else -> false
    }

    /**
     * The store is closed until the phone is unlocked (iOS starts the app early, a prewarmed launch): it opens again on
     * the unlock and the session and the lock start again (README "Secure storage"). Only the store's own refusal: a
     * Keychain call refused with the same status is still an error.
     */
    private fun isDeviceLocked(root: Throwable): Boolean =
        (root as? com.ecency.core.secure.SecureStoreException.Unavailable)?.untilUnlock == true

    /**
     * Reads the app runs again once the store opened (ECENCY-MOBILE-3NR, 3NS, 3QZ): the RN import's lists with the
     * lock's start (StorageRecovery on iOS), the push accounts and the send journal at the next foreground, and the
     * launch's own session and lock starts (StorageRecovery; one iPhone launched in the background while locked sent
     * both on every launch, Sentry 4.0.x).
     */
    private val RUN_AGAIN_ON_UNLOCK = setOf("sendJournal.read", "legacy.readNames", "push.accounts", "session.start", "appLock.start")

    /** The chat server refused in its own words ("@user is not on Ecency chat yet."): an answer, not a bug of the app. */
    private fun isChatRefusal(root: Throwable): Boolean =
        (root as? com.ecency.core.api.chat.ChatApiException)?.let { it.serverText && it.status in 400..499 } == true

    /**
     * The signup server refused in its own words (a 4xx with a message, which the user is shown): its answer, not a bug
     * of the app (ECENCY-MOBILE-3RD). Without a message (the user sees "unknown error"), a 5xx or no answer stays an error.
     */
    private fun isSignupRefusal(root: Throwable): Boolean =
        (root as? com.ecency.core.api.ecency.SignupException)?.let { it.status in 400..499 && !it.serverMessage.isNullOrEmpty() } == true

    /** Ecency refused the session (401) after the renewal: the user's to fix by signing in again. */
    private fun isSessionRefused(root: Throwable): Boolean = (root as? com.ecency.core.api.EcencyHttpException)?.isSessionRefused == true

    private val EXPECTED_KINDS = setOf(
        ErrorKind.NETWORK, ErrorKind.TOO_SOON, ErrorKind.RESOURCE_CREDITS, ErrorKind.PAID_OUT, ErrorKind.DUPLICATE_VOTE,
    )

    /** What the user typed or chose, not something the app did wrong. */
    private fun isUserMistake(e: AuthException): Boolean = when (e) {
        is AuthException.InvalidUsername, is AuthException.UnknownAccount, is AuthException.WrongPassword,
        is AuthException.KeyNotOnAccount, is AuthException.PublicKeyGiven, is AuthException.InvalidKey,
        is AuthException.MemoKeyOnly, is AuthException.KeyBelowThreshold, is AuthException.OwnerKeyOnly,
        is AuthException.KeySharedWithOwner, is AuthException.NotSignedIn, is AuthException.MissingKey,
        is AuthException.InvalidLink, is AuthException.SessionExpired -> true
        // SESSION_EXPIRED: the app knows the session ended and asks for a new one (Sentry 4.0.x)
        is AuthException.HiveAuth -> e.reason == AuthException.HiveAuth.Reason.REJECTED || e.reason == AuthException.HiveAuth.Reason.EXPIRED ||
            (e.reason == AuthException.HiveAuth.Reason.SESSION_EXPIRED && e.detail != AuthException.HiveAuth.NO_KEY)
        is AuthException.HiveSignerApi -> AppError.isExpiredHiveSignerLogin(e)
        else -> false
    }

    /**
     * The message is catalog copy in the app language (a classified broadcast failure, the app's own refusal): it
     * stays out of the fingerprint, so one bug is one issue in every language.
     */
    private fun isCopy(e: Throwable): Boolean =
        (e is BroadcastException && e !is BroadcastException.Rejected) ||
            e is AppException || e is com.ecency.core.api.chat.ChatApiException

    /**
     * What the fingerprint keeps of the message: a Swift error's domain and code; nothing for catalog copy and for a
     * lost connection (the platform's own text, Darwin's NSError description, is in the device language); else the
     * message normalised.
     */
    private fun fingerprintMessage(e: Throwable, kind: String): String = when {
        e is Foreign -> e.code
        // each refusal its own issue, whatever language its copy is in
        e is BroadcastException.Refused -> e.refusal.name
        e is BroadcastException.MissingAuthority -> e.refusal.name
        e is BroadcastException.CommentTooSoon -> e.refusal.name
        kind == "network" || isCopy(e) -> ""
        else -> normalise(e.message.orEmpty())
    }

    private fun typeOf(e: Throwable): String = (e as? Foreign)?.type ?: e::class.simpleName ?: "Throwable"

    /** Sends the report unless throttled or capped; returns the code of an unexpected failure (see [handled]). */
    private fun send(e: Throwable, where: String, kind: String, expected: Boolean, identity: Throwable?, quiet: Boolean = false): String? {
        // nothing is sent before the platform set Sentry (or in a build without it): no code that would find nothing
        val s = sink.load() ?: return null
        val reporter = s.reporter()
        if (reporter === CrashReporter.None) return null
        val type = typeOf(e)
        val fingerprint = listOf("handled", where, kind, type, fingerprintMessage(e, kind))
        val key = fingerprint.joinToString("\u0000")
        val code = if (expected || quiet) null else codeOf(key)
        // addresses, URIs and file paths never leave as they are (an upload URL, a picked file's content:// URI), nor
        // account names (the issue's title: a typed username, ECENCY-MOBILE-3R6); secrets first, so an e-mail address
        // goes whole
        val message = withoutNames(withoutPlaces(CrashScrubber.scrub(startOf(e.message.orEmpty())).orEmpty()))
        val now = s.nowMillis()
        while (true) {
            val before = seen.load()
            // separate caps: offline warnings never use up the room a later error needs
            // reported once, at its first place: shown again elsewhere, it keeps that report's code; a quiet or expected
            // first report has none, so a failure that needs a code is still reported
            if (identity != null) {
                before.recent.firstOrNull { it.first === identity && (it.second != null || code == null) }?.let { return it.second }
            }
            // over the run's cap nothing is sent: no code, unless this very fingerprint went out earlier in the run
            if (if (expected) before.warnings >= MAX_WARNINGS else before.errors >= MAX_REPORTS) return code?.takeIf { key in before.sent }
            // a warning never throttles an error of the same shape (an unexplained refusal after an explained one)
            val throttled = if (expected) "$key\u0000expected" else key
            val last = before.lastSent[throttled]
            if (last != null && now - last in 0 until THROTTLE_MILLIS) return code
            val after = Seen(
                if (expected) before.errors else before.errors + 1,
                if (expected) before.warnings + 1 else before.warnings,
                before.lastSent.filterValues { now - it in 0 until THROTTLE_MILLIS } + (throttled to now),
                before.sent + key,
                if (identity == null) before.recent else (before.recent.filterNot { it.first === identity } + (identity to code)).takeLast(RECENT),
            )
            if (seen.compareAndSet(before, after)) break
        }
        reporter.capture(
            CrashReport(
                type = type,
                message = message,
                tags = buildMap {
                    put("handled", "true")
                    put("where", where)
                    put("error.kind", kind)
                    put("exception", type)
                    if (quiet) put("quiet", "true")
                    if (expected) put("expected", "true")
                    if (code != null) put("error_code", code)
                    // a failed sign in: the shape of its input, never the input
                    (e as? AuthException)?.input?.let { put("login.username", it.username); it.secret?.let { s -> put("login.secret", s) } }
                },
                fingerprint = fingerprint,
                contextName = "handled",
                context = mapOf("where" to where, "kind" to kind, "exception" to type, "stack" to stackOf(e)),
                level = if (expected) "warning" else "error",
            ),
        )
        return code
    }

    /**
     * Six letters and digits from the fingerprint (FNV-1a, 30 bits in base 32 without I, L, O, U): what a screenshot
     * shows and Sentry's `error_code` tag finds. The fingerprint holds no user data, so neither does the code.
     */
    internal fun codeOf(key: String): String {
        var h = 0x811c9dc5.toInt()
        for (b in key.encodeToByteArray()) {
            h = h xor (b.toInt() and 0xff)
            h *= 16777619
        }
        var v = h ushr 2
        return buildString { repeat(6) { append(CODE_ALPHABET[v and 31]); v = v ushr 5 } }
    }

    private const val CODE_ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

    /**
     * The exception's own stack trace, first [STACK_LINES] lines, as frames and type names only: the first line and
     * every `Caused by:` / `Suppressed:` keep the exception's type, never its message (a parser's message quotes the
     * text it read, which can be vault JSON), and any other line that is not a frame is dropped.
     */
    internal fun stackOf(e: Throwable): String {
        if (e is Foreign) return e.stack.lineSequence().take(STACK_LINES).joinToString("\n")
        val out = mutableListOf(e::class.simpleName ?: "Throwable")
        for (line in e.stackTraceToString().lineSequence().drop(1)) {
            if (out.size >= STACK_LINES) break
            val t = line.trimStart()
            val indent = line.substring(0, line.length - t.length)
            when {
                line.firstOrNull()?.isWhitespace() == true && FRAME.matches(t) -> out += line
                t.startsWith("... ") -> out += line
                t.startsWith(CAUSED) -> out += indent + CAUSED + typeName(t.removePrefix(CAUSED))
                t.startsWith(SUPPRESSED) -> out += indent + SUPPRESSED + typeName(t.removePrefix(SUPPRESSED))
            }
        }
        return out.joinToString("\n")
    }

    private const val CAUSED = "Caused by: "
    private const val SUPPRESSED = "Suppressed: "

    /** A frame line: `at` and a symbol (JVM `at a.b.C.f(File.kt:1)`, Kotlin/Native `at 0 Module 0x... kfun:...`). */
    private val FRAME = Regex("^at \\S.*")

    /** `com.x.FooException: message` to `FooException`. */
    private fun typeName(header: String): String =
        header.substringBefore(':').trim().substringAfterLast('.').substringAfterLast('$').ifEmpty { "Throwable" }

    // possessive (`++`): a long text needs no more memory than a short one
    private val PATH = Regex("(?<![\\w.:/<>-])/(?:[\\w.@%+~-]++/)++[\\w.@%+~-]*")

    /** URLs and URIs (any scheme, content:// and file:// included) and absolute file paths replaced by placeholders. */
    fun withoutPlaces(text: String): String = text.replace(URL, "<url>").replace(PATH, "<path>")

    private val URL = Regex("\\b[a-z][a-z0-9+.-]*://[^\\s,;)]*[^\\s,;):.]",RegexOption.IGNORE_CASE)
    /**
     * Posts and account names replaced: author/permlink, @names, and the account that hived, hivemind or HiveSigner
     * names in its own words ("Account x already submitted", "Account: x has", "Account x does not exist", "unknown
     * account x", "Missing Posting Authority x"); quoted ones, and the key of a list's row, which is one. What no screen
     * showed (a crash, a purchase) goes through here too, on its way out ([CrashScrubber.scrubFailure]).
     */
    fun withoutNames(text: String): String =
        text.replace(ROW_KEY, "Key <q>").replace(QUOTED_IN_MESSAGE, "<q>").replace(POST_NAME, "<post>").replace(AT_NAME, "@<user>").replace(NAME_BEFORE) { "${it.groupValues[1]}<user>" }
            .replace(NAME_AFTER) { "${it.groupValues[1]}<user>" }

    private const val NAME = "[A-Za-z][A-Za-z0-9.-]{2,15}"
    private val NAME_BEFORE = Regex("\\b([Aa]ccount:? )$NAME(?= (?:has|already|does not exist)\\b)")

    /** The name right after the words that announce one, unless the sentence goes on there. */
    private val NAME_AFTER = Regex(
        "\\b((?:[Uu]nknown|[Ii]nvalid|[Nn]o such) account:? |[Aa]ccount(?: name)?: |[Mm]issing (?:[Pp]osting|[Aa]ctive|[Oo]wner) [Aa]uthority:? )" +
            "(?!(?:and|for|from|has|is|name|not|on|or|to|type|was)\\b)$NAME",
    )

    /**
     * An author, or the number the chain has for one (then only with a permlink that has a dash: 3/4 is none), and a
     * permlink; a content type (text/html), two words of ours and a class or file path (com/ecency/core) are none.
     */
    private val POST_NAME = Regex(
        "(?<![\\w./@-])(?:@?(?!(?:application|audio|font|image|message|model|multipart|text|video)/|(?:and/or|read/write|ssl/tls|tls/ssl)\\b)" +
            "[a-z][a-z0-9.-]{2,15}/[a-z0-9]|\\d+/[a-z0-9]\\w*-)[\\w-]*(?!\\.?[\\w/-])",
    )

    /** Compose's words for two rows with one key: the key is an account or a post, whatever stands before it. */
    private val ROW_KEY = Regex("\\bKey \"[^\"]*\"(?= was already used)")
    private val QUOTED = Regex("\"[^\"]*\"|'[^']*'|`[^`]*`")

    /**
     * A quoted name in the message sent (a typed account name, as the fingerprint drops it): a name shaped word (a
     * letter, then 2 to 15 letters, digits, dots or dashes) in double, single or back quotes, not a JSON key (no colon
     * after it). Longer identifiers, JSON and a sentence's apostrophes stay, so the title keeps its diagnosis.
     */
    private val QUOTED_IN_MESSAGE = Regex("([\"'`])[A-Za-z][A-Za-z0-9.-]{2,15}\\1(?!\\s*:)")
    private val AT_NAME = Regex("@[a-z0-9][a-z0-9.-]{1,15}", RegexOption.IGNORE_CASE)
    private val HEX = Regex("\\b(?:0x)?(?=[0-9a-fA-F]*[0-9])(?=[0-9a-fA-F]*[a-fA-F])[0-9a-fA-F]{6,}\\b")
    private val NUMBER = Regex("\\d+(\\.\\d+)?")
    private val SPACES = Regex("\\s+")

    /** The first [MAX_MESSAGE] characters, back to a space, so no word is cut. */
    private fun startOf(message: String): String =
        if (message.length <= MAX_MESSAGE) message else message.substring(0, MAX_MESSAGE).dropLastWhile { !it.isWhitespace() }

    /** [startOf] for the fingerprint: a quotation that goes on past it counts as one, not by its words. */
    private tailrec fun startOfKind(message: String): String {
        val start = startOf(message)
        val last = QUOTED.findAll(message).takeWhile { it.range.first < start.length }.lastOrNull()?.range
        return if (last == null || last.last < start.length) start else startOfKind(message.replaceRange(last, "<q>"))
    }

    /**
     * The message as the fingerprint keeps it: secrets scrubbed, then addresses (the node that answered last),
     * quoted names, account names ([withoutNames]), hex and numbers replaced (an account, a node, a block number or a trx id must not split one
     * bug into many issues), cut to [MESSAGE_CHARS].
     */
    fun normalise(message: String): String {
        val scrubbed = CrashScrubber.scrub(startOfKind(message)) ?: return ""
        return scrubbed
            .let(::withoutPlaces)
            .replace(QUOTED, "<q>")
            .let(::withoutNames)
            .replace(HEX, "<hex>")
            .replace(NUMBER, "<n>")
            .replace(SPACES, " ")
            .trim()
            .take(MESSAGE_CHARS)
    }
}
