package com.ecency.core.app

import com.ecency.core.api.EcencyException
import com.ecency.core.api.InvalidInputException
import com.ecency.core.api.broadcast.BroadcastException
import com.ecency.core.api.broadcast.ChainRefusal
import com.ecency.core.api.rpc.AllNodesFailedException
import com.ecency.core.api.rpc.NodeFailureException
import com.ecency.core.api.rpc.RpcTimeoutException
import com.ecency.core.auth.AuthException
import com.ecency.core.l10n.L
import com.ecency.core.l10n.LocaleFormat
import com.ecency.core.api.broadcast.HiveBroadcaster
import com.ecency.core.secure.SecureStoreException

/** What went wrong, coarse enough for the UI to pick an icon, a message and whether to offer retry. */
enum class ErrorKind {
    /** No node answered (offline, timeouts). Retrying is safe. */
    NETWORK,

    /** The post or account does not exist. */
    NOT_FOUND,

    /** Signing needs a login, or the stored key cannot sign this. */
    AUTH,

    /** Not enough Resource Credits. */
    RESOURCE_CREDITS,

    /** Hive's 3 second comment cooldown. Retrying shortly is safe. */
    TOO_SOON,

    /** Voting on or editing a paid-out entry. */
    PAID_OUT,

    /** The same vote is already on chain. */
    DUPLICATE_VOTE,

    /** Bad input (blank reply, malformed key, weight out of range). */
    INVALID_INPUT,

    /** The device's secure storage failed. */
    STORAGE,

    /** The chain or a node refused for another reason. */
    REJECTED,

    /** A reward claim found the rewards already claimed (ChainRefusal.NOTHING_TO_CLAIM): nothing went wrong. */
    NOTHING_TO_CLAIM,

    /** The user closed a signing screen or declined (auth upgrade, HiveSigner page, wallet). Show nothing. */
    CANCELLED,

    UNKNOWN,
}

/**
 * A failure as the UI shows it: a [kind], a user-facing [message] and whether a retry button makes sense.
 *
 * [undecided]: a send that may have gone through and the chain could not yet say (BroadcastException.Network's
 * `undecided`). Code tests this flag, never [message], which is in the current language.
 *
 * [code]: for a failure that is not the user's or the chain's ordinary refusal, the code of its Sentry report
 * (tag `error_code`, [ErrorReports]), so a screenshot finds the issue (#3660). UIs show [text], which carries it.
 */
data class AppError(val kind: ErrorKind, val message: String, val retryable: Boolean, val undecided: Boolean, val code: String?) {
    /** Not an undecided send (Swift has no default arguments). */
    constructor(kind: ErrorKind, message: String, retryable: Boolean) : this(kind, message, retryable, false, null)

    constructor(kind: ErrorKind, message: String, retryable: Boolean, undecided: Boolean) : this(kind, message, retryable, undecided, null)

    /** What the screen shows: [message], then "Error code: ..." when there is a [code]. */
    val text: String get() = code?.let { message + "\n" + L.native.appError.errorCode(code = it) } ?: message

    companion object {
        /**
         * Maps any failure from the data layer, the vault or the app layer to what the UI shows, and reports it as a
         * handled error at [where] ([ErrorReports.handled]): a short stable name of the place, `area.action`
         * ("editor.publish", "post.vote"), never built from user data (build-logic `ErrorReportLintTest`).
         */
        fun from(error: Throwable, where: String): AppError = map(error).let { coded(it, ErrorReports.handled(error, where, it)) }

        /** A failure mapped again (an [AppException] holding an earlier [AppError]) keeps the code its report was sent with. */
        private fun coded(error: AppError, code: String?): AppError = if (code == null || error.code != null) error else error.copy(code = code)

        /** The [ErrorKind] of [error] without reporting it: for code that only decides by the kind (a cancel). */
        fun kindOf(error: Throwable): ErrorKind = map(error).kind

        private fun map(error: Throwable): AppError = when (error) {
            is AppException -> error.error
            is AuthException -> fromAuth(error)
            is BroadcastException.Network -> AppError(ErrorKind.NETWORK, error.message ?: NETWORK_MESSAGE, true, undecided = error.undecided)
            // closed for good: a retry of this action would send nothing, the user checks their wallet
            is BroadcastException.Unconfirmed -> AppError(ErrorKind.NETWORK, error.message.orEmpty(), false)
            is BroadcastException.DuplicateVote -> AppError(ErrorKind.DUPLICATE_VOTE, error.message.orEmpty(), false)
            is BroadcastException.InsufficientResourceCredits -> AppError(ErrorKind.RESOURCE_CREDITS, error.message.orEmpty(), false)
            is BroadcastException.MissingAuthority -> AppError(ErrorKind.AUTH, error.message.orEmpty(), false)
            is BroadcastException.CommentTooSoon -> AppError(ErrorKind.TOO_SOON, error.message.orEmpty(), true)
            is BroadcastException.PaidOut -> AppError(ErrorKind.PAID_OUT, error.message.orEmpty(), false)
            is BroadcastException.InvalidOperation -> AppError(ErrorKind.INVALID_INPUT, error.message.orEmpty(), false)
            is BroadcastException.TooLarge -> AppError(
                ErrorKind.INVALID_INPUT,
                L.native.chainRefusal.tooLarge(
                    size = LocaleFormat.integer(((error.size + 1023) / 1024).toLong()),
                    max = LocaleFormat.integer((HiveBroadcaster.MAX_TRANSACTION_SIZE / 1024).toLong()),
                ),
                false,
            )
            is BroadcastException.Refused -> AppError(error.refusal.kind, error.message.orEmpty(), false)
            // the node's own words when it said something; an unexpected failure of the app itself says so, with its code
            is BroadcastException.Rejected -> AppError(
                ErrorKind.REJECTED,
                // the node's error may sit deeper than one cause (coroutines' stack trace recovery copies exceptions)
                error.message?.ifBlank { null }?.takeIf { fromNode(error) }
                    ?.let { L.native.chainRefusal.refusedWith(reason = it) } ?: GENERIC_MESSAGE,
                false,
            )
            is AllNodesFailedException, is NodeFailureException, is RpcTimeoutException ->
                AppError(ErrorKind.NETWORK, NETWORK_MESSAGE, true)
            is com.ecency.core.api.EcencyHttpException ->
                if (error.isNetwork) AppError(ErrorKind.NETWORK, NETWORK_MESSAGE, true)
                else if (error.isRedirect) AppError(ErrorKind.UNKNOWN, UNEXPECTED_REDIRECT, true)
                // Ecency refused the session and renewing it did not help: the user was asked to sign in again
                // (EcencyPrivateApi, SessionModel.sessionRefused)
                else if (error.isSessionRefused) AppError(ErrorKind.AUTH, SESSION_EXPIRED, false)
                else AppError(ErrorKind.UNKNOWN, GENERIC_MESSAGE, true)
            is com.ecency.core.api.search.SearchApiException ->
                if (error.isNetwork) AppError(ErrorKind.NETWORK, NETWORK_MESSAGE, true) else AppError(ErrorKind.UNKNOWN, GENERIC_MESSAGE, true)
            is InvalidInputException -> AppError(ErrorKind.INVALID_INPUT, error.message ?: L.native.appError.invalidInput, false)
            is SecureStoreException.Unavailable, is com.ecency.core.legacy.LegacyImportError.StorageUnreadable -> AppError(ErrorKind.STORAGE, L.native.appError.secureStorageCannotBeUsed, false)
            is SecureStoreException -> AppError(ErrorKind.STORAGE, L.native.appError.secureStorageIsUnavailable, false)
            is EcencyException -> AppError(ErrorKind.UNKNOWN, GENERIC_MESSAGE, true)
            else -> AppError(ErrorKind.UNKNOWN, GENERIC_MESSAGE, true)
        }

        /** Sign-in and signing failures with the RN app's copy (en-US `auth.*`, `hiveauth.*`, `alert.*`). */
        private fun fromAuth(e: AuthException): AppError = when (e) {
            is AuthException.InvalidUsername, is AuthException.UnknownAccount -> AppError(ErrorKind.AUTH, INVALID_USERNAME, false)
            is AuthException.WrongPassword, is AuthException.KeyNotOnAccount, is AuthException.InvalidKey ->
                AppError(ErrorKind.AUTH, INVALID_CREDENTIALS, false)
            is AuthException.PublicKeyGiven -> AppError(ErrorKind.AUTH, PUBLIC_KEY_GIVEN, false)
            is AuthException.MemoKeyOnly -> AppError(ErrorKind.AUTH, MEMO_KEY_ONLY, false)
            is AuthException.KeyBelowThreshold -> AppError(ErrorKind.AUTH, KEY_BELOW_THRESHOLD, false)
            is AuthException.KeySharedWithOwner -> AppError(ErrorKind.AUTH, KEY_SHARED_WITH_OWNER_REFUSED, false)
            is AuthException.OwnerKeyOnly -> AppError(ErrorKind.AUTH, if (e.fromMasterPassword) OWNER_ONLY_PASSWORD else OWNER_KEY_REFUSED, false)
            is AuthException.TokenExchangeFailed ->
                if (e.status == 0 || e.status >= 500) AppError(ErrorKind.NETWORK, NETWORK_MESSAGE, true)
                else if (e.status in 300..399) AppError(ErrorKind.UNKNOWN, UNEXPECTED_REDIRECT, true)
                else AppError(ErrorKind.AUTH, UNKNOWN_AUTH_ERROR, false)
            is AuthException.SessionExpired -> AppError(ErrorKind.AUTH, SESSION_EXPIRED, false)
            is AuthException.NotSignedIn -> AppError(ErrorKind.AUTH, L.native.appError.pleaseSignInFirst, false)
            is AuthException.AccountMismatch -> AppError(ErrorKind.AUTH, L.native.appError.theseCredentialsBelongTo(actual = e.actual, expected = e.expected), false)
            is AuthException.UnknownStoredAccount -> AppError(ErrorKind.AUTH, L.native.appError.isNotSignedIn(username = e.username), false)
            // RN's sentence, then where to get the key from (not RN)
            is AuthException.MissingKey -> AppError(ErrorKind.AUTH, L.native.appError.keyRequired(role = CopyLists.role(e.role), hint = MISSING_KEY_HINT), false)
            is AuthException.Cancelled -> AppError(ErrorKind.CANCELLED, L.native.appError.cancelled, false)
            is AuthException.UnsupportedOperation -> AppError(ErrorKind.INVALID_INPUT, e.message.orEmpty(), false)
            is AuthException.InvalidLink -> AppError(ErrorKind.INVALID_INPUT, L.qr.unsupportedAlertDesc, false)
            // HiveSigner relays the chain's refusal in error_description: read as the node's (#3660)
            is AuthException.HiveSignerApi -> ChainRefusal.of(e.description, e.error)?.let { refused(it, e) } ?: when {
                // an expired token also comes back as unauthorized_client "The token has expired"
                isExpiredHiveSignerLogin(e) ->
                    AppError(ErrorKind.AUTH, L.native.chainRefusal.hiveSignerExpired, false)
                // a chain refusal HiveSigner relayed that no pattern knows: the node's words, as for a key login
                e.description.orEmpty().contains("Assert Exception", ignoreCase = true) ->
                    AppError(ErrorKind.REJECTED, L.native.chainRefusal.refusedWith(reason = ChainRefusal.readable(e.description.orEmpty()).take(150)), false)
                else -> AppError(ErrorKind.AUTH, e.description ?: e.error ?: UNKNOWN_AUTH_ERROR, false)
            }
            is AuthException.HiveAuth -> ChainRefusal.of(e.detail)?.let { refused(it, e) } ?: when (e.reason) {
                AuthException.HiveAuth.Reason.REJECTED -> AppError(ErrorKind.AUTH, L.native.appError.theRequestWasRejected, false)
                AuthException.HiveAuth.Reason.EXPIRED -> AppError(ErrorKind.AUTH, L.native.appError.theRequestExpiredBefore, true)
                AuthException.HiveAuth.Reason.SESSION_EXPIRED -> AppError(ErrorKind.AUTH, HIVEAUTH_EXPIRED, false)
                AuthException.HiveAuth.Reason.NOT_CONNECTED, AuthException.HiveAuth.Reason.NO_SESSION -> AppError(ErrorKind.NETWORK, L.native.appError.couldNotReachThe, true)
                // the wallet may have signed and broadcast it: check before trying again, never a blind retry
                AuthException.HiveAuth.Reason.CONNECTION_LOST ->
                    AppError(ErrorKind.NETWORK, com.ecency.core.api.broadcast.BroadcastException.UNDECIDED_MESSAGE, false, undecided = true)
                AuthException.HiveAuth.Reason.NOT_BROADCAST -> AppError(ErrorKind.AUTH, L.hiveauth.transactionFail, false)
                // the wallet's or relay's own reason, when it gave one; an answer the app could not read stays generic
                AuthException.HiveAuth.Reason.ERROR ->
                    AppError(ErrorKind.AUTH, e.detail?.ifBlank { null }?.let { L.native.chainRefusal.walletRefused(reason = it.take(150)) } ?: L.hiveauth.authFail, false)
                else -> AppError(ErrorKind.AUTH, L.hiveauth.authFail, false)
            }
        }

        private fun fromNode(error: Throwable): Boolean =
            generateSequence(error.cause) { it.cause }.take(8).any { it is com.ecency.core.api.rpc.HiveApiException }

        /** A chain refusal read from a signer's answer, as if the node had said it. */
        private fun refused(refusal: ChainRefusal, cause: Throwable): AppError = map(BroadcastException.of(refusal, cause))

        /** HiveSigner's answers for a login that expired or was revoked (RN/SDK shouldTriggerAuthFallback codes). */
        private val HIVESIGNER_LOGIN_CODES = setOf("invalid_grant", "unauthorized_access")

        private val HIVESIGNER_EXPIRED = Regex("token (has )?expired|invalid token", RegexOption.IGNORE_CASE)

        /** HiveSigner's answer for a login that expired or was revoked: the user signs in again, not a bug of the app. */
        internal fun isExpiredHiveSignerLogin(e: AuthException.HiveSignerApi): Boolean =
            ChainRefusal.of(e.description, e.error) == null &&
                (e.error in HIVESIGNER_LOGIN_CODES || HIVESIGNER_EXPIRED.containsMatchIn(e.description.orEmpty()))

        /** "Something went wrong. Please try again.": only when nothing more is known, and said once. */
        val GENERIC_MESSAGE: String get() = L.aiAssist.errorGeneric

        // RN en-US auth.invalid_username, auth.invalid_credentials, auth.unknow_error, alert.auth_expired, hiveauth.expired
        val INVALID_USERNAME: String get() = L.auth.invalidUsername
        val INVALID_CREDENTIALS: String get() = L.auth.invalidCredentials
        /** The server answered with a redirect, which the app never follows: not the user's connection, not their credentials. */
        val UNEXPECTED_REDIRECT: String get() = L.native.appError.unexpectedRedirect
        val MISSING_KEY_HINT: String get() = L.native.appError.missingKeyHint
        val KEY_SHARED_WITH_OWNER_REFUSED: String get() = L.native.appError.thisKeyIsAlso
        /** Not RN, which signs in with an owner key and stores it. */
        val OWNER_KEY_REFUSED: String get() = L.native.appError.thisIsTheOwner
        val OWNER_ONLY_PASSWORD: String get() = L.native.appError.thisPasswordOnlyMatches
        val KEY_BELOW_THRESHOLD: String get() = L.native.appError.thisKeyCannotSign
        /** RN #3600: a pasted public key gets its own message, not "invalid credentials". */
        val PUBLIC_KEY_GIVEN: String get() = L.native.appError.publicKeyGiven
        val MEMO_KEY_ONLY: String get() = L.native.appError.memoKeyOnly
        val UNKNOWN_AUTH_ERROR: String get() = L.auth.unknowError
        val SESSION_EXPIRED: String get() = L.alert.authExpired
        val HIVEAUTH_EXPIRED: String get() = L.hiveauth.expired

        /**
         * As [from] for a failed vote or reply: a network failure there may have reached a node,
         * so the message says the action may have gone through and that retrying is safe (the
         * retry resends the same transaction).
         */
        fun fromBroadcast(error: Throwable, where: String): AppError = map(error).let {
            if (it.kind == ErrorKind.NETWORK && !it.undecided) it.copy(message = MAY_HAVE_LANDED_MESSAGE) else it
        }.let { coded(it, ErrorReports.handled(error, where, it)) }

        val MAY_HAVE_LANDED_MESSAGE: String get() = L.native.appError.networkErrorThisMay
        val NETWORK_MESSAGE: String get() = L.native.appError.networkMessage
    }
}

/** An app-layer failure carrying the [AppError] the UI should show. Swift sees it as a thrown error. */
open class AppException(val error: AppError, cause: Throwable? = null) : EcencyException(error.message, cause)

/**
 * A refusal the user can act on (wait, shorten, top up, sign in), not a sign of a bug in the app: reported as an
 * expected warning with no error code. Beneficiaries out of order, text that is not UTF-8 and options the app tried to
 * change after the fact are the app's doing, so they keep their code. So do a delegation under hived's minimum (the form
 * checks it before signing only when it could read the minimums) and a post the chain does not have (a local copy that never landed, a wrong key;
 * issue #3817): readable copy, still errors.
 */
val ChainRefusal.isUsersOwn: Boolean get() = this !in setOf(
    ChainRefusal.NOT_UTF8, ChainRefusal.INVALID_JSON, ChainRefusal.BENEFICIARIES_REFUSED, ChainRefusal.OPTIONS_LOCKED,
    ChainRefusal.PAYOUT_RAISED, ChainRefusal.DELEGATION_TOO_SMALL, ChainRefusal.COMMENT_GONE,
)

/** The [ErrorKind] a chain refusal is shown as (issue #3660). */
val ChainRefusal.kind: ErrorKind get() = when (this) {
    ChainRefusal.RESOURCE_CREDITS -> ErrorKind.RESOURCE_CREDITS
    ChainRefusal.NOTHING_TO_CLAIM -> ErrorKind.NOTHING_TO_CLAIM
    ChainRefusal.POST_COOLDOWN, ChainRefusal.COMMENT_COOLDOWN, ChainRefusal.EDIT_COOLDOWN -> ErrorKind.TOO_SOON
    ChainRefusal.IDENTICAL_VOTE -> ErrorKind.DUPLICATE_VOTE
    ChainRefusal.PAID_OUT -> ErrorKind.PAID_OUT
    ChainRefusal.HIVESIGNER_NO_PERMISSION, ChainRefusal.MISSING_POSTING, ChainRefusal.MISSING_ACTIVE, ChainRefusal.MISSING_OWNER -> ErrorKind.AUTH
    ChainRefusal.INSUFFICIENT_FUNDS, ChainRefusal.VOTE_TOO_SMALL, ChainRefusal.DELETE_VOTED, ChainRefusal.DELETE_REPLIES,
    ChainRefusal.DELEGATION_TOO_SMALL, ChainRefusal.COMMENT_GONE,
    ChainRefusal.OPTIONS_LOCKED, ChainRefusal.PAYOUT_RAISED -> ErrorKind.REJECTED
    ChainRefusal.TITLE_TOO_LONG, ChainRefusal.BODY_EMPTY, ChainRefusal.NOT_UTF8, ChainRefusal.INVALID_JSON,
    ChainRefusal.BENEFICIARIES_REFUSED -> ErrorKind.INVALID_INPUT
}
