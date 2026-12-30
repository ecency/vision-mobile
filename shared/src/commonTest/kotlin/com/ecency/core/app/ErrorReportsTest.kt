package com.ecency.core.app

import com.ecency.core.api.EcencyHttpException
import com.ecency.core.api.broadcast.BroadcastException
import com.ecency.core.api.rpc.AllNodesFailedException
import com.ecency.core.auth.AuthException
import com.ecency.core.auth.LoginInputShape
import com.ecency.core.l10n.L
import com.ecency.core.secure.SecureStoreException
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Handled and quiet failures to Sentry (ErrorReports, README "Crash reporting"). */
class ErrorReportsTest {
    private val reporter = RecordingReporter()
    private var now = 1_000_000L

    @BeforeTest
    fun install() = ErrorReports.install({ reporter }, { now })

    @AfterTest
    fun uninstall() = ErrorReports.install({ CrashReporter.None }, { 0L })

    private fun rejected(message: String) = BroadcastException.Rejected(message, RuntimeException(message))

    @Test
    fun aMappedFailureIsOneEventGroupedByWhereKindTypeAndMessage() {
        val error = AppError.from(rejected("Assert Exception: post body too long"), "editor.publish")
        assertEquals(ErrorKind.REJECTED, error.kind)
        val r = reporter.reports.single()
        assertEquals("Rejected", r.type)
        assertEquals("Assert Exception: post body too long", r.message)
        assertEquals(listOf("handled", "editor.publish", "rejected", "Rejected", "Assert Exception: post body too long"), r.fingerprint)
        assertEquals("error", r.level)
        assertEquals("true", r.tags["handled"])
        assertEquals("editor.publish", r.tags["where"])
        assertEquals("rejected", r.tags["error.kind"])
        assertEquals("Rejected", r.tags["exception"])
        assertFalse("expected" in r.tags)
    }

    /**
     * Issue #3817: a delegation under hived's minimum and a post or comment the chain does not have show readable copy,
     * but stay errors with a code: the app can cause both (the minimums may not have been read, a local copy that never landed).
     */
    @Test
    fun aTooSmallDelegationAndAGoneCommentAreReadableErrorsWithACode() {
        val texts = mapOf(
            "Assert Exception:delta >= min_update: Hive Power decrease is not enough of a difference. min_update: {\"amount\":\"159843932\",\"precision\":6}" to L.native.chainRefusal.delegationTooSmall,
            "Assert Exception:comment_ptr != nullptr: Comment with `id`/`permlink` 2615427/re-spike-20261218t181352792z not found" to L.native.chainRefusal.commentGone,
        )
        for ((text, copy) in texts) {
            val node = com.ecency.core.api.rpc.RpcErrorException("condenser_api.broadcast_transaction", "node", -32000, text, null)
            val error = AppError.fromBroadcast(BroadcastException.from(node), "wallet.send")
            assertTrue(error.code != null, text)
            assertTrue(error.text.startsWith(copy), error.text)
        }
        assertEquals(listOf("error", "error"), reporter.reports.map { it.level })
    }

    @Test
    fun anUnexpectedFailureShowsTheCodeItsReportIsTaggedWith() {
        // issue #3660: a tester's screenshot finds the Sentry issue
        val error = AppError.from(IllegalStateException("boom"), "editor.publish")
        val code = error.code
        assertTrue(code != null && Regex("^[0-9A-Z]{6}$").matches(code), "six letters or digits: $code")
        assertEquals(code, reporter.reports.single().tags["error_code"])
        assertEquals(AppError.GENERIC_MESSAGE + "\n" + L.native.appError.errorCode(code = code), error.text, "said once, then the code")
        // the same fingerprint, the same code, even when the report itself is throttled
        assertEquals(code, AppError.from(IllegalStateException("boom"), "editor.publish").code)
        assertNotEquals(code, AppError.from(IllegalStateException("boom"), "post.vote").code)
    }

    @Test
    fun aFailureMappedAgainKeepsTheCodeItsReportWasSentWith() {
        val first = AppError.from(IllegalStateException("boom"), "community.send")
        val again = AppError.from(AppException(first, IllegalStateException("boom")), "communityMembers.setRole")
        assertEquals(first.code, again.code)
    }

    @Test
    fun oneFailureShownAtTwoPlacesShowsTheCodeOfItsOneReport() {
        val e = IllegalStateException("boom")
        val first = AppError.from(e, "community.send")
        val second = AppError.from(e, "communityMembers.setRole")
        assertEquals(1, reporter.reports.size)
        assertEquals(first.code, second.code)
        assertEquals(reporter.reports.single().tags["error_code"], second.code)
    }

    /** Issue #3701: a search the API could not answer (no connection, 5xx, 408, 429) is a network failure, not a bug. */
    @Test
    fun aSearchThatCouldNotBeAnsweredIsANetworkFailure() {
        for (status in listOf(0, 502, 504, 408, 429)) {
            val error = AppError.from(com.ecency.core.api.search.SearchApiException(status, null), "search.posts")
            assertEquals(ErrorKind.NETWORK, error.kind, "status $status")
        }
        assertTrue(reporter.reports.all { it.tags["expected"] == "true" }, "${reporter.reports.map { it.level }}")
        reporter.reports.clear()
        assertEquals(ErrorKind.UNKNOWN, AppError.from(com.ecency.core.api.search.SearchApiException(400, "bad query"), "search.posts").kind)
        assertEquals("error", reporter.reports.single().level)
    }

    /** Review of #3706: an unexplained refusal right after an explained one at the same place is still reported as an error. */
    @Test
    fun anErrorRightAfterAnExpectedWarningOfTheSameShapeIsReported() {
        AppError.from(com.ecency.core.api.chat.ChatApiException(403, "@spike-bob is not on Ecency chat yet.", serverText = true), "chats.openDirect")
        val error = AppError.from(com.ecency.core.api.chat.ChatApiException(403, "Request failed (403)"), "chats.openDirect")
        assertEquals(listOf("warning", "error"), reporter.reports.map { it.level })
        assertEquals(error.code, reporter.reports.last().tags["error_code"])
    }

    /** Issue #3701: the chat server's own refusal ("@user is not on Ecency chat yet.") is the user's answer, not a bug. */
    @Test
    fun aChatRefusalTheServerExplainsIsExpected() {
        AppError.from(com.ecency.core.api.chat.ChatApiException(403, "@spike-bob is not on Ecency chat yet.", serverText = true), "chats.openDirect")
        assertEquals("true", reporter.reports.single().tags["expected"])
        reporter.reports.clear()
        AppError.from(com.ecency.core.api.chat.ChatApiException(403, "Request failed (403)"), "chatThread.send")
        assertEquals("error", reporter.reports.single().level, "a refusal without the server's words is still a bug")
    }

    /** ECENCY-MOBILE-3RD: a signup the server refused in its own words (a 4xx with a message) is its answer, not a bug. */
    @Test
    fun aSignupRefusalTheServerExplainsIsAnExpectedWarningWithNoCode() {
        val refused = AppError.from(com.ecency.core.api.ecency.SignupException(406, null, "Not accepted"), "register.signUp")
        assertEquals(null, refused.code)
        assertEquals("warning", reporter.reports.single().level)
        assertEquals("true", reporter.reports.single().tags["expected"])
        reporter.reports.clear()
        // the user sees "unknown error" then: no words of the server, still a bug to look at
        AppError.from(com.ecency.core.api.ecency.SignupException(406, null, ""), "register.signUp")
        now += ErrorReports.THROTTLE_MILLIS
        AppError.from(com.ecency.core.api.ecency.SignupException(500, null, "Internal"), "register.signUp")
        now += ErrorReports.THROTTLE_MILLIS
        AppError.from(com.ecency.core.api.ecency.SignupException(0, null, null, RuntimeException("lost")), "register.signUp")
        assertEquals(listOf("error", "error", "error"), reporter.reports.map { it.level })
    }

    @Test
    fun anExpiredHiveSignerLoginIsTheUsersToFixWithNoCode() {
        val error = AppError.from(AuthException.HiveSignerApi(401, "invalid_grant", "The token has invalid role"), "editor.publish")
        assertEquals(null, error.code)
        assertEquals("true", reporter.reports.single().tags["expected"])
    }

    @Test
    fun aKeychainClosedUntilThePhoneUnlocksIsAWarningWithNoCode() {
        // iOS can start the app before the first unlock (a prewarmed launch): the store refuses every access until
        // the phone unlocks, then the app opens it again
        val error = AppError.from(SecureStoreException.Unavailable(-25308, untilUnlock = true), "accounts.switch")
        assertEquals(null, error.code)
        val r = reporter.reports.single()
        assertEquals("warning", r.level)
        assertEquals("true", r.tags["expected"])
    }

    /**
     * ECENCY-MOBILE-3NR, 3NS, 3QZ: quiet reads the app runs again once the phone unlocked send nothing while the store
     * is closed (as a lost connection); any other quiet one, and a shown one, is still the expected warning.
     */
    @Test
    fun aQuietReadRunAgainOnUnlockSendsNothingWhileTheStoreIsClosed() {
        val locked = SecureStoreException.Unavailable(-25308, untilUnlock = true)
        for (where in listOf("sendJournal.read", "legacy.readNames", "push.accounts")) ErrorReports.quiet(locked, where)
        assertEquals(emptyList(), reporter.reports)
        ErrorReports.quiet(locked, "notifications.refresh")
        ErrorReports.quiet(SecureStoreException.Unavailable(-25308), "push.accounts")
        AppError.from(SecureStoreException.Unavailable(-25308, untilUnlock = true), "accounts.switch")
        assertEquals(listOf("notifications.refresh", "push.accounts", "accounts.switch"), reporter.reports.map { it.tags["where"] })
        assertEquals(listOf("warning", "warning", "warning"), reporter.reports.map { it.level })
    }

    /**
     * Sentry 4.0.x: one iPhone launched in the background while locked sent both of these on every launch (~520 a
     * week); the app starts the session and the lock again once the phone unlocks (StorageRecovery), so they send
     * nothing. The store was open for a refusal without untilUnlock: that one stays an error.
     */
    @Test
    fun theLaunchsSessionAndLockStartsSendNothingWhileThePhoneIsLocked() {
        val locked = SecureStoreException.Unavailable(-25308, untilUnlock = true)
        val shown = AppError.from(locked, "session.start")
        AppError.from(locked, "appLock.start")
        assertEquals(emptyList(), reporter.reports)
        // a trace for a later real error, should the start not run again
        assertEquals(2, reporter.crumbs.count { it.first == "closed until unlock" })
        assertTrue(shown.message.isNotEmpty())
        AppError.from(SecureStoreException.Unavailable(-25308), "session.start")
        assertEquals(listOf("error"), reporter.reports.map { it.level })
    }

    /** Sentry 4.0.x: a HiveAuth session the app knows has ended is the user's to renew, not a failure of the app. */
    @Test
    fun aHiveAuthSessionThatEndedIsAWarning() {
        val error = AppError.from(AuthException.HiveAuth(AuthException.HiveAuth.Reason.SESSION_EXPIRED), "wallet.send")
        assertEquals(null, error.code)
        assertEquals("warning", reporter.reports.single().level)
        // no HiveAuth key stored at all is the app's to explain (an import or a vault write lost it): an error
        now += 10 * 60_000
        AppError.from(AuthException.HiveAuth(AuthException.HiveAuth.Reason.SESSION_EXPIRED, AuthException.HiveAuth.NO_KEY), "wallet.send")
        assertEquals("error", reporter.reports.last().level)
    }

    /** A failed sign in tells why by its input's shape, never the input (the report has no username or secret). */
    @Test
    fun aFailedSignInCarriesTheShapeOfItsInput() {
        val e = AuthException.InvalidUsername().also { it.input = LoginInputShape("email", "master") }
        AppError.from(e, "session.signIn")
        val r = reporter.reports.single()
        assertEquals("email", r.tags["login.username"])
        assertEquals("master", r.tags["login.secret"])
    }

    @Test
    fun aKeychainCallRefusedWithTheLockedStatusStaysAnErrorWithACode() {
        // a write, delete or wipe the Keychain itself refused: the store was open, so this is not the locked launch
        val error = AppError.from(SecureStoreException.Unavailable(-25308), "session.start")
        assertTrue(error.code != null)
        assertEquals("error", reporter.reports.single().level)
    }

    @Test
    fun anyOtherStorageRefusalStaysAnErrorWithACode() {
        // Android's Keystore failure (STATUS_KEYSTORE) is not the phone being locked
        val error = AppError.from(SecureStoreException.Unavailable(-1), "session.start")
        assertTrue(error.code != null)
        assertEquals("error", reporter.reports.single().level)
    }

    @Test
    fun aLockedLaunchWarningNeverThrottlesALaterStorageErrorAtTheSamePlace() {
        AppError.from(SecureStoreException.Unavailable(-25308, untilUnlock = true), "accounts.switch")
        now += 1_000
        val error = AppError.from(SecureStoreException.Unavailable(-1), "accounts.switch")
        assertEquals(listOf("warning", "error"), reporter.reports.map { it.level })
        assertNotEquals(reporter.reports[0].fingerprint, reporter.reports[1].fingerprint)
        assertEquals(error.code, reporter.reports[1].tags["error_code"])
    }

    @Test
    fun overTheRunsCapNoCodeIsShownForAReportNeverSent() {
        repeat(ErrorReports.MAX_REPORTS) { AppError.from(IllegalStateException("boom $it"), "place.n$it") }
        assertEquals(ErrorReports.MAX_REPORTS, reporter.reports.size)
        assertEquals(null, AppError.from(IllegalStateException("past the cap"), "place.late").code)
    }

    @Test
    fun overTheCapAFailureSentEarlierInTheRunKeepsItsCodePastTheThrottleWindow() {
        val first = AppError.from(IllegalStateException("boom"), "place.early")
        now += ErrorReports.THROTTLE_MILLIS + 1
        repeat(ErrorReports.MAX_REPORTS - 1) { AppError.from(IllegalStateException("boom $it"), "place.n$it") }
        assertEquals(ErrorReports.MAX_REPORTS, reporter.reports.size)
        val again = AppError.from(IllegalStateException("boom"), "place.early")
        assertEquals(first.code, again.code)
        assertEquals(ErrorReports.MAX_REPORTS, reporter.reports.size)
    }

    @Test
    fun aFailureFirstSwallowedQuietlyStillGetsAReportedCodeWhenShown() {
        val e = IllegalStateException("boom")
        ErrorReports.quiet(e, "feed.refresh")
        val shown = AppError.from(e, "feed.load")
        assertNotEquals(null, shown.code)
        assertEquals(2, reporter.reports.size)
        assertEquals(shown.code, reporter.reports.last().tags["error_code"])
        // shown again, it keeps that report's code and sends nothing more
        assertEquals(shown.code, AppError.from(e, "feed.other").code)
        assertEquals(2, reporter.reports.size)
    }

    @Test
    fun anExpectedRefusalCarriesNoCode() {
        val error = AppError.fromBroadcast(BroadcastException.InsufficientResourceCredits(RuntimeException("rc")), "post.vote")
        assertEquals(null, error.code)
        assertEquals(error.message, error.text)
        // the handled report; the out-of-RC count is its own event (#3727)
        assertFalse("error_code" in reporter.reports.single { it.contextName == "handled" }.tags)
        assertEquals(null, AppError.from(AllNodesFailedException("bridge.get_ranked_posts", emptyList()), "feed.load").code)
    }

    @Test
    fun theSameFailureAtAnotherPlaceOrOfAnotherKindIsAnotherIssue() {
        AppError.from(rejected("refused"), "editor.publish")
        AppError.from(rejected("refused"), "post.vote")
        AppError.fromBroadcast(BroadcastException.InsufficientResourceCredits(RuntimeException("rc")), "post.vote")
        val prints = reporter.reports.filter { it.contextName == "handled" }.map { it.fingerprint }
        assertEquals(3, prints.distinct().size)
        assertEquals(listOf("editor.publish", "post.vote", "post.vote"), prints.map { it[1] })
        assertEquals(listOf("rejected", "rejected", "resource_credits"), prints.map { it[2] })
        // its message is copy in the app language: the fingerprint leaves it out, so one issue holds every language
        assertEquals("", prints[2][4])
    }

    @Test
    fun theFingerprintsMessageDropsNumbersHexNamesAndSecrets() {
        assertEquals(
            "block <n> trx <hex> by @<user> for <q> failed",
            ErrorReports.normalise("block 98765432 trx 4f2a9c81bd by @good-karma for \"my-post\" failed"),
        )
        assertEquals("missing <q> on <q>", ErrorReports.normalise("missing 'posting' on `alice`"))
        assertEquals(
            "get_following failed on all <n> nodes: <url>: HTTP <n>",
            ErrorReports.normalise("get_following failed on all 6 nodes: https://node-c.example: HTTP 500"),
        )
        val wif = "5" + "J" + "1".repeat(50)
        assertFalse(ErrorReports.normalise("bad key $wif").contains(wif))
        assertEquals(ErrorReports.MESSAGE_CHARS, ErrorReports.normalise("x ".repeat(200)).length)
        // two accounts, one issue
        AppError.from(rejected("account @alice has 12 votes"), "post.vote")
        now += ErrorReports.THROTTLE_MILLIS
        AppError.from(rejected("account @bob has 3 votes"), "post.vote")
        assertEquals(1, reporter.reports.map { it.fingerprint }.distinct().size)
    }

    @Test
    fun networkAndTheUsersOwnMistakesAreExpectedWarnings() {
        AppError.from(AllNodesFailedException("bridge.get_ranked_posts", emptyList()), "feed.load")
        AppError.from(AuthException.WrongPassword(), "login.password")
        AppError.from(AppException(AppError(ErrorKind.INVALID_INPUT, "blank", false)), "editor.publish")
        AppError.from(IllegalStateException("boom"), "editor.publish")
        assertEquals(listOf("warning", "warning", "warning", "error"), reporter.reports.map { it.level })
        assertEquals(listOf("true", "true", "true", null), reporter.reports.map { it.tags["expected"] })
    }

    @Test
    fun cancellationsAreNeverReported() {
        AppError.from(CancellationException("left the screen"), "editor.publish")
        AppError.from(AuthException.Cancelled(), "post.vote")
        AppError.fromBroadcast(AppException(AppError(ErrorKind.CANCELLED, "closed", false)), "post.vote")
        ErrorReports.quiet(CancellationException("gone"), "feed.refresh")
        assertEquals(emptyList(), reporter.reports)
    }

    @Test
    fun theSameIssueIsSentOncePerFiveMinutes() {
        repeat(3) { AppError.from(IllegalStateException("boom"), "wallet.load") }
        assertEquals(1, reporter.reports.size)
        now += ErrorReports.THROTTLE_MILLIS - 1
        AppError.from(IllegalStateException("boom"), "wallet.load")
        assertEquals(1, reporter.reports.size)
        now += 1
        AppError.from(IllegalStateException("boom"), "wallet.load")
        assertEquals(2, reporter.reports.size)
    }

    @Test
    fun aRunSendsAtMostFiftyReports() {
        repeat(ErrorReports.MAX_REPORTS + 10) { AppError.from(IllegalStateException("boom"), "area.place$it") }
        assertEquals(ErrorReports.MAX_REPORTS, reporter.reports.size)
    }

    @Test
    fun warningsHaveTheirOwnCapSoTheyNeverCrowdOutAnError() {
        repeat(ErrorReports.MAX_WARNINGS + 10) { ErrorReports.quiet(IllegalStateException("boom"), "area.quiet$it") }
        assertEquals(ErrorReports.MAX_WARNINGS, reporter.reports.size)
        AppError.from(IllegalStateException("boom"), "editor.publish")
        assertEquals("error", reporter.reports.last().level)
        assertEquals(ErrorReports.MAX_WARNINGS + 1, reporter.reports.size)
    }

    @Test
    fun aQuietFailureOfTheConnectionIsNotSent() {
        ErrorReports.quiet(AllNodesFailedException("bridge.get_ranked_posts", emptyList()), "feed.refresh")
        ErrorReports.quiet(EcencyHttpException.ofSendFailure(IllegalStateException("offline")), "leaderboard.refresh")
        assertEquals(emptyList(), reporter.reports)
    }

    /** Review of #3659: a failure the screen shows with its own text is handled, so offline it still counts. */
    @Test
    fun aShownFailureOfTheConnectionIsAnExpectedWarning() {
        ErrorReports.handled(EcencyHttpException.ofSendFailure(IllegalStateException("offline")), "emailDigests.stopAll")
        ErrorReports.handled(IllegalStateException("boom"), "digest.leave")
        assertEquals(listOf("warning", "error"), reporter.reports.map { it.level })
        assertEquals(listOf("true", null), reporter.reports.map { it.tags["expected"] })
    }

    @Test
    fun aNetworkFailureGroupsWithoutItsMessage() {
        // the platform's text (Darwin's NSError description) is in the device language
        AppError.from(AllNodesFailedException("m", emptyList()), "feed.load")
        assertEquals(listOf("handled", "feed.load", "network", "AllNodesFailedException", ""), reporter.reports.single().fingerprint)
        // a chat failure's text is the server's or the catalog's fallback in the app language
        AppError.from(com.ecency.core.api.chat.ChatApiException(400, "Anfrage fehlgeschlagen"), "chats.load")
        assertEquals("", reporter.reports.last().fingerprint[4])
    }

    /**
     * ECENCY-MOBILE-3R6: the message sent (the issue's title) names no account, as its fingerprint does not: a typed
     * @name, and the account the chain or HiveSigner names in its own words.
     */
    @Test
    fun theMessageSentNamesNoAccount() {
        AppError.from(AuthException.UnknownAccount("typed-name1"), "session.signIn")
        AppError.from(AuthException.HiveSignerApi(500, "server_error", "Account voter-12 already submitted 5 custom json operation(s) this block."), "post.reblog")
        AppError.from(AuthException.HiveSignerApi(500, "server_error", "Account: abc.def has 1000 RC, needs 2000 RC."), "post.reblog")
        AppError.from(rejected("Assert Exception:Account someone does not exist"), "wallet.transfer")
        AppError.from(rejected("Account does not have enough mana to vote. voting_mana: 1199"), "comment.vote")
        // an e-mail address goes whole, never as its name before an @<user>
        AppError.from(IllegalStateException("no answer for jane.doe@mail.example"), "settings.contact")
        // quoted, as typed (any case), and the bare name in another case: gone too; apostrophes in words stay
        AppError.from(IllegalStateException("Account \"Quoted-One\" was refused, 'single9' too"), "settings.quoted")
        AppError.from(rejected("Assert Exception:Account CapName does not exist"), "wallet.capital")
        AppError.from(IllegalStateException("it's the node's answer"), "settings.apostrophe")
        // a diagnosis keeps its identifiers: JSON keys and qualified names are no typed names
        AppError.from(IllegalStateException("""{"code":-32000,"message":"Field 'url' is required for type with serial name 'com.ecency.core.api.model.Post'"}"""), "settings.json")
        // the out-of-RC count is an event of its own
        val handled = reporter.reports.filter { it.tags["handled"] == "true" }
        assertEquals(
            listOf(
                "account @<user> does not exist",
                "HiveSigner error server_error: Account <user> already submitted 5 custom json operation(s) this block.",
                "HiveSigner error server_error: Account: <user> has 1000 RC, needs 2000 RC.",
                "Assert Exception:Account <user> does not exist",
                "Account does not have enough mana to vote. voting_mana: 1199",
                "no answer for <redacted-email>",
                "Account <q> was refused, <q> too",
                "Assert Exception:Account <user> does not exist",
                "it's the node's answer",
                """{"code":-32000,"message":"Field <q> is required for type with serial name 'com.ecency.core.api.model.Post'"}""",
            ),
            handled.map { it.message },
        )
        for (r in handled) {
            for (name in listOf("typed-name1", "voter-12", "abc.def", "someone", "jane.doe", "Quoted-One", "single9", "CapName")) {
                assertFalse(name in r.fingerprint.joinToString(" "), "${r.fingerprint}")
            }
        }
    }

    /** Nor the post or the account a node's own text is about; what is wrong stays readable. */
    @Test
    fun aNodesTextIsSentWithoutThePostOrTheAccountItNames() {
        val texts = listOf(
            "Invalid parameters: Post some-author/my-topic does not exist" to "Invalid parameters: Post <post> does not exist",
            "Assert Exception:Post @some-author/my-topic does not exist" to "Assert Exception:Post <post> does not exist",
            "cannot read:some.author/re-topic-1." to "cannot read:<post>.",
            "Missing Authority:missing required posting authority:Missing Posting Authority some-author" to
                "Missing Authority:missing required posting authority:Missing Posting Authority <user>",
            "missing active authority for this operation" to "missing active authority for this operation",
            "unknown account some-author" to "unknown account <user>",
            "Assert Exception:invalid account: some.author" to "Assert Exception:invalid account: <user>",
            "invalid account name: some-author" to "invalid account name: <user>",
            "Assert Exception:invalid account (not specified)" to "Assert Exception:invalid account (not specified)",
            "account: not found" to "account: not found",
            // the chain names an author by a number too
            "no comment 2615427/re-some-author-20261218t181352792z here" to "no comment <post> here",
            // two words or numbers with a slash that are no post
            "answered text/html instead of application/json" to "answered text/html instead of application/json",
            "part 3/4 failed, read/write and/or ssl/tls" to "part 3/4 failed, read/write and/or ssl/tls",
            "unknown account type" to "unknown account type",
            "no class com/ecency/core/Post, okhttp/4.12.0" to "no class com/ecency/core/Post, okhttp/4.12.0",
        )
        for ((n, t) in texts.withIndex()) AppError.from(IllegalStateException(t.first), "node.text$n")
        assertEquals(texts.map { it.second }, reporter.reports.map { it.message })
        for (r in reporter.reports) assertFalse(Regex("some.author|topic").containsMatchIn(r.fingerprint.joinToString(" ")), "${r.fingerprint}")
    }

    /** HiveSigner hands the chain's words on as they are: one fault stays one issue. */
    @Test
    fun aRefusalThroughHiveSignerIsSentWithoutThePostItNames() {
        for ((n, post) in listOf("2615427/re-some-author-20261218t181352792z", "2624824/my-topic").withIndex()) {
            AppError.from(AuthException.HiveSignerApi(500, "server_error", "Comment with `id`/`permlink` $post not found"), "node.hivesigner$n")
        }
        assertEquals(List(2) { "HiveSigner error server_error: Comment with `id`/<q> <post> not found" }, reporter.reports.map { it.message })
        assertEquals(1, reporter.reports.map { it.fingerprint.last() }.distinct().size)
    }

    /** What no screen showed (a crash, a purchase): the same rule, in the one place every event passes. */
    @Test
    fun aFailureNoScreenShowedLosesTheNamesToo() {
        val ends = " was already used. If you are using LazyColumn/Row please make sure you provide a unique key for each item."
        val texts = listOf(
            "Key \"some-author\"$ends" to "Key <q>$ends",
            "Key \"f:some-author\"$ends" to "Key <q>$ends",
            "Key \"b:12:some-author/my-topic\"$ends" to "Key <q>$ends",
            "IAP order failed: unknown account some-author" to "IAP order failed: unknown account <user>",
            "Index 3 out of bounds for length 3" to "Index 3 out of bounds for length 3",
        )
        assertEquals(texts.map { it.second }, texts.map { CrashScrubber.scrubFailure(it.first) })
        // a second time changes nothing: a shown failure passes here as well
        assertEquals(texts.map { it.second }, texts.map { CrashScrubber.scrubFailure(it.second) })
        assertEquals("key <redacted-email>", CrashScrubber.scrubFailure("key some@author.example"))
        assertEquals(null, CrashScrubber.scrubFailure(null))
    }

    @Test
    fun theMessageSentLosesAddressesUrisAndPaths() {
        AppError.from(IllegalStateException("copy of content://media/external/images/12 to /data/user/0/app/cache/x.jpg failed: https://images.example/upload?sig=1"), "media.copyPicked")
        val m = reporter.reports.single().message
        assertEquals("copy of <url> to <path> failed: <url>", m)
    }

    /** A server's page or a parser's excerpt: its start is enough, cut at a space. */
    @Test
    fun aLongMessageIsSentInPartCutAtASpace() {
        val wif = "5JdeC9P7Pbd1uGdFVEsJ41EkEnADbbHGq6p1BwFxm6txNBsQnsw"
        val start = "word ".repeat(ErrorReports.MAX_MESSAGE / 5 - 5)
        AppError.from(IllegalStateException(start + wif + " word".repeat(500)), "area.long")
        assertEquals(start, reporter.reports.single().message)
        assertEquals("word word", ErrorReports.normalise("word word " + "x".repeat(ErrorReports.MAX_MESSAGE)))
    }

    /** The words of a quotation make no issue of their own, also when there are more of them than a report holds. */
    @Test
    fun aLongQuotationCountsAsAQuotation() {
        fun kind(quoted: String) = ErrorReports.normalise("Cannot read \"$quoted\" at offset 12, '$quoted' ends early")
        assertEquals("Cannot read <q> at offset <n>, <q> ends early", kind("one"))
        assertEquals(List(2) { kind("one") }, listOf("one ", "some other words ").map { kind(it.repeat(300)) })
    }

    @Test
    fun aCorruptedVaultEntryNeverSendsItsText() = runTest {
        val app = TestApp(this, handler = { TestApp.chain(it) ?: com.ecency.core.api.rpc.HttpResult(500, "") })
        app.signIn()
        app.env.session.start()
        testScheduler.advanceUntilIdle()
        val reporter = RecordingReporter()
        app.env.crashReporter = reporter
        val wif = "5JdeC9P7Pbd1uGdFVEsJ41EkEnADbbHGq6p1BwFxm6txNBsQnsw"
        // a vault entry cut off mid-way: the JSON parser quotes the text around the error in its message
        app.store.putString("account.victim", """{"username":"victim","postingKey":"$wif","memo":"VAULTTEXT""")
        runCatching { app.env.session.switchTo("victim") }
        testScheduler.advanceUntilIdle()
        val r = reporter.reports.single { it.tags["where"] == "session.switchTo" }
        val everything = listOf(r.type, r.message) + r.tags.values + r.fingerprint + r.context.values
        assertTrue(everything.none { "VAULTTEXT" in it || wif in it || "postingKey" in it }, everything.toString())
        // the failure itself keeps the parser's type, never its text (a shorter stack would carry its "Caused by")
        val corrupted = assertFailsWith<com.ecency.core.secure.SecureStoreException.Corrupted> {
            com.ecency.core.secure.KeyVault(app.store).account("victim")
        }
        val trace = corrupted.stackTraceToString()
        assertFalse("VAULTTEXT" in trace || wif in trace, trace.lines().filter { "VAULTTEXT" in it }.toString())
    }

    /** A damaged entry is named by its kind: whose it is stays on the phone, however long that name is. */
    @Test
    fun aDamagedVaultEntryIsReportedWithoutItsAccount() = runTest {
        val messages = mutableListOf<String>()
        // 6, 12 and 16 characters, the longest a Hive name can be
        for (name in listOf("victim", "spike-victim", "spike-victim-abc")) {
            val app = TestApp(this, handler = { com.ecency.core.api.rpc.HttpResult(500, "") })
            app.signIn()
            app.env.session.start()
            testScheduler.advanceUntilIdle()
            val reporter = RecordingReporter()
            app.env.crashReporter = reporter
            app.store.putString("account.$name", "not json")
            runCatching { app.env.session.switchTo(name) }
            app.env.ownerKeys.check(name)
            testScheduler.advanceUntilIdle()
            assertEquals(setOf("session.switchTo", "ownerKeys.check"), reporter.reports.mapNotNull { it.tags["where"] }.toSet())
            for (r in reporter.reports) {
                val everything = listOf(r.type, r.message) + r.tags.values + r.fingerprint + r.context.values
                assertEquals(emptyList(), everything.filter { name in it }, "the account is named")
                messages += r.message
            }
        }
        assertEquals(setOf("secure store entry 'account.*' is unreadable (JsonDecodingException)"), messages.toSet(), "the kind of entry is the diagnosis")
        // the code that asks for the entry still knows which one it is
        val session = SecureStoreException.Corrupted("auth.session.spike-victim")
        assertEquals("secure store entry 'auth.session.*' is unreadable", session.message)
        assertEquals("auth.session.spike-victim", session.name)
        assertEquals("secure store entry 'vault.meta' is unreadable", SecureStoreException.Corrupted("vault.meta").message)
    }

    @Test
    fun oneExceptionMappedTwiceIsOneReport() {
        val e = IllegalStateException("boom")
        AppError.from(e, "community.subscribe")
        // the app layer wraps it and a screen maps the wrapper again
        AppError.from(AppException(AppError.kindOf(e).let { AppError(it, "x", true) }, e), "community.screen")
        AppError.fromBroadcast(e, "community.other")
        assertEquals(1, reporter.reports.size)
    }

    @Test
    fun kindOfOnlyClassifies() {
        assertEquals(ErrorKind.CANCELLED, AppError.kindOf(AuthException.Cancelled()))
        assertEquals(ErrorKind.UNKNOWN, AppError.kindOf(IllegalStateException("boom")))
        assertEquals(emptyList(), reporter.reports)
    }

    @Test
    fun theExceptionsOwnStackGoesAlong() {
        AppError.from(IllegalStateException("boom", RuntimeException("root cause")), "editor.publish")
        val r = reporter.reports.single()
        assertEquals("handled", r.contextName)
        val stack = r.context.getValue("stack")
        // frames and type names only: an exception's or a cause's message never goes in the stack
        assertTrue(stack.contains("IllegalStateException"), stack)
        assertTrue(stack.lines().any { it.trimStart().startsWith("at ") }, stack)
        assertFalse(stack.contains("boom") || stack.contains("root cause"), stack)
        assertTrue(stack.lines().size <= ErrorReports.STACK_LINES)
        assertEquals("editor.publish", r.context["where"])
    }

    @Test
    fun aQuietFailureIsAWarning() {
        ErrorReports.quiet(IllegalStateException("server error"), "notifications.refresh")
        val r = reporter.reports.single()
        assertEquals("warning", r.level)
        assertEquals("true", r.tags["quiet"])
        assertEquals("notifications.refresh", r.tags["where"])
        assertEquals("handled", r.fingerprint.first())
    }

    @Test
    fun aSwiftErrorIsReportedByItsTypeName() {
        ErrorReports.foreign("CocoaError", "NSCocoaErrorDomain 4", "Datei nicht gefunden", "", "image.save", quiet = false, network = false)
        val r = reporter.reports.single()
        assertEquals("CocoaError", r.type)
        // grouped by domain and code: the localized description stays out of the fingerprint
        assertEquals(listOf("handled", "image.save", "unknown", "CocoaError", "NSCocoaErrorDomain 4"), r.fingerprint)
        assertNotEquals("warning", r.level)
    }

    @Test
    fun aSwiftNetworkErrorIsAWarningWhenShownAndNothingWhenQuiet() {
        ErrorReports.foreign("URLError", "NSURLErrorDomain -1009", "offline", "", "image.save", quiet = true, network = true)
        assertEquals(emptyList(), reporter.reports)
        ErrorReports.foreign("URLError", "NSURLErrorDomain -1009", "offline", "", "image.save", quiet = false, network = true)
        val r = reporter.reports.single()
        assertEquals("warning", r.level)
        assertEquals("network", r.tags["error.kind"])
        assertEquals("true", r.tags["expected"])
    }

    @Test
    fun nothingGoesOutBeforeAnEnvironmentInstalledTheReporter() {
        ErrorReports.install({ CrashReporter.None }, { now })
        // a build without Sentry shows no code that would find nothing
        assertEquals(null, AppError.from(IllegalStateException("boom"), "editor.publish").code)
        assertEquals(emptyList(), reporter.reports)
    }
}
