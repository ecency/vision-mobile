package com.ecency.core.app

import com.ecency.core.auth.AuthException
import com.ecency.core.auth.AuthLink
import com.ecency.core.auth.AuthLinks
import com.ecency.core.auth.ChainAuthorities
import com.ecency.core.auth.FormattedHiveUriTx
import com.ecency.core.auth.HiveSignerMessages
import com.ecency.core.auth.HiveUri
import com.ecency.core.auth.HiveUriTx
import com.ecency.core.auth.LoginMethod
import com.ecency.core.auth.loginMethod
import com.ecency.core.hive.KeyRole
import com.ecency.core.hive.PrivateKey
import com.ecency.core.l10n.L
import com.ecency.core.secure.VaultAccount
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlin.coroutines.cancellation.CancellationException

/** One labelled value of an operation, as the sign confirmation lists it. */
data class LinkField(val name: String, val value: String)

/** A question an auth link asks the user ([AuthLinkState.promptId] names it). Nothing happens until [AuthLinkModel.confirm]. */
sealed interface LinkPrompt {
    /**
     * RN qr.confirmTransaction: a hive:// or ecency://sign link, or an ecency://transfer with an amount, ready to
     * sign as [username] with [authority] ("posting" or "active"; owner operations never get here).
     */
    data class SignConfirm(
        val username: String,
        val title: String,
        val operation: String,
        val authority: String,
        val fields: List<LinkField>,
        /** The app that asked (callback scheme, host and path), if it gave a callback. */
        val requester: String?,
    ) : LinkPrompt

    /** RN getFormattedTx errors (qr.* copy) and unusable links. */
    data class Refused(val title: String, val message: String) : LinkPrompt

    /** RN deep_link.auth_request_*: another app asks for a sign-in proof (never a key). */
    data class AuthRequest(val username: String?, val requester: String) : LinkPrompt

    /**
     * #3641: one of our own apps asks to sign in ([appName] from the fixed list, never from the link) as [username],
     * one of [accounts] (the accounts here; [AuthLinkModel.chooseGrantAccount] picks another).
     */
    data class Grant(val appName: String, val username: String, val accounts: List<String>) : LinkPrompt

    /**
     * #3641: after Approve, [username]'s posting authority does not list the app's HiveSigner account, so HiveSigner
     * would refuse every post the app sends: Grant adds it (signed with the active authority), then the code goes.
     */
    data class GrantAuthority(val appName: String, val username: String) : LinkPrompt

    /** The website's sign-in link (RN qr.auth_transfer_confirm, [AccountCopy.authTransfer]). [accountStored]: the account is already signed in here (its keys stay). */
    data class AuthTransfer(
        val username: String,
        val accountStored: Boolean,
        /** How the stored account signs: a KEY account keeps its keys, a HiveSigner or HiveAuth one is replaced. */
        val storedMethod: com.ecency.core.auth.LoginMethod? = null,
    ) : LinkPrompt

    /** RN deep_login_alert: "Easy Login @username". [storedMethod]: how the account signs here already, as in [AuthTransfer]; null when it is not here. */
    data class CodeLogin(val username: String, val storedMethod: com.ecency.core.auth.LoginMethod? = null) : LinkPrompt
}

/** Where a link wants the app to go. */
sealed interface LinkNavigation {
    /** The login screen (signed out, or a link for an account that is not here). */
    data class Login(val username: String?) : LinkNavigation

    /** The register screen (RN route REGISTER); [url] is the same request on ecency.com, [referral] the screen's saved argument. */
    data class Signup(val url: String, val referral: String = "") : LinkNavigation

    /** An app screen (an `ecency://transfer` with a recipient only: the transfer screen prefilled with it). */
    data class Screen(val screen: AppScreen) : LinkNavigation

    /** A link signed an account in: a login or register screen still open closes (RN loginContainer `_loginWithCode` goes to the main screen). */
    data object SignedIn : LinkNavigation
}

data class AuthLinkState(
    val prompt: LinkPrompt? = null,
    /** Names the question [prompt] asks: its answer carries it, and [Questions] says when its yes works. */
    val promptId: Long = 0,
    /** Why the last yes did not go through, when [prompt] is asked again for that ([AuthLinkModel.confirm]). */
    val error: String? = null,
    /** A sign or login is running after confirm. */
    val isWorking: Boolean = false,
    /** A callback URL to open in the other app. Only built from a callback the parser accepted. */
    val callback: String? = null,
    val navigation: LinkNavigation? = null,
    /** A short message for a toast (RN alert.successful, failures). */
    val notice: String? = null,
)

/**
 * Sign-in, signing and hand-off links (RN useLinkProcessor) for both UIs: [handle] parses with [AuthLinks.parse]
 * and asks the user first; [confirm] / [decline] act. Callbacks are only ever the parser-validated callback of
 * the link with RN's payload (`status`, `error`, `id`, `username`, `code`, `request_id`, `message`).
 *
 * Guards: no key ever leaves the app (`ecency://login` is refused); owner operations are refused; auth-transfer
 * tokens are redeemed for the account the link names (see [com.ecency.core.auth.AccountManager]).
 */
class AuthLinkModel internal constructor(private val env: AppEnvironment) :
    StateModel<AuthLinkState>(AuthLinkState(), env.dispatchers) {

    private var pending: Pending? = null

    init {
        // #3641: a grant question names an account here; when it leaves (logged out, wiped), the question follows
        scope.launch {
            env.session.state.collect { s -> grantAccountsLeft(s.accounts.map { it.username }.toSet()) }
        }
    }

    /**
     * When the account a grant question names leaves, the question goes and the app hears `not_logged_in` (what Approve
     * would answer); it never moves to another account, which an Approve tapped meanwhile would then sign in. Another
     * account that leaves only drops out of the picker.
     */
    private fun grantAccountsLeft(here: Set<String>) {
        when (val action = pending) {
            is Pending.Grant -> {
                if (action.username !in here) return grantAccountGone(action.link)
                if (action.accounts.all { it in here }) return
                val left = action.accounts.filter { it in here }
                ask(Pending.Grant(action.link, action.username, left), LinkPrompt.Grant(action.link.app.name, action.username, left))
            }
            is Pending.GrantAuthority -> if (action.username !in here) grantAccountGone(action.link)
            else -> Unit
        }
    }

    private fun grantAccountGone(link: AuthLink.Grant) {
        take()
        answer(link.app.callback, link.requestId, listOf("status" to "error", "error" to "not_logged_in"), quiet = false)
    }

    private sealed interface Pending {
        /** [quiet]: from content or a page: its requester never hears a decline. */
        class Sign(val username: String, val ops: JsonArray, val authority: KeyRole, val callback: String?, val requestId: String?, val quiet: Boolean) : Pending {
            /** One link confirmed once is one action: its retry resumes it, a second link with the same operations is its own. */
            val actionId: String = com.ecency.core.secure.secureRandomBytes(16).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
        }
        class Proof(val link: AuthLink.AuthRequest, val quiet: Boolean) : Pending
        class Grant(val link: AuthLink.Grant, val username: String, val accounts: List<String>) : Pending
        class GrantAuthority(val link: AuthLink.Grant, val username: String, val known: com.ecency.core.auth.ChainAuthorities) : Pending
        class Transfer(val link: AuthLink.AuthTransfer) : Pending
        class Code(val link: AuthLink.CodeLogin) : Pending

        /** A refusal the user is looking at; its requester hears [payload] once the user closed it. */
        class Answer(val callback: String, val requestId: String?, val payload: List<Pair<String, String>>) : Pending
    }

    /** Asks the user [prompt] about [action], in place of whatever was on the screen; [error]: why it is asked again. */
    private fun ask(action: Pending, prompt: LinkPrompt, error: String? = null) {
        take()
        pending = action
        setState { it.copy(prompt = prompt, promptId = env.questions.nextId(), error = error) }
    }

    /** Takes the prompt off the screen and hands back what it was about. */
    private fun take(): Pending? {
        env.questions.gone(current.promptId)
        setState { it.copy(prompt = null, error = null) }
        return pending.also { pending = null }
    }

    /**
     * True on a platform that says which app opened a link (iOS `sourceApplication`, set at start): a grant (#3641) is
     * then answered only when it is the listed app's own bundle, and a link opened without saying ([handle]) is refused.
     * Android cannot tell who sent an intent; there the verified https callback alone keeps the code in the app.
     */
    var sourceAppsReported: Boolean = false

    /**
     * Whether the platform can deliver an answer to [FirstPartyApp]'s callback (Android: the app is installed and signed
     * with its certificate). A grant it cannot deliver is refused before any question. Set at start; default: yes.
     */
    var canAnswer: (com.ecency.core.auth.FirstPartyApp) -> Boolean = { true }

    /** As [handle], for a link another app opened, with the app the system reported ([sourceApplication], null: none). */
    fun handleFromApp(url: String, sourceApplication: String?): Boolean = open(url, pageHost = null, quiet = false, sourceApplication = sourceApplication)

    /** The grant prompt signs in [username] instead, when it is one of the accounts here. */
    fun chooseGrantAccount(username: String) {
        val grant = pending as? Pending.Grant ?: return
        if (username !in grant.accounts) return
        pending = Pending.Grant(grant.link, username, grant.accounts)
        setState { s -> s.copy(prompt = (s.prompt as? LinkPrompt.Grant)?.copy(username = username) ?: s.prompt) }
    }

    /** True when [url] was an auth link (handled here); false for everything else (the regular link router). */
    fun handle(url: String): Boolean = open(url, pageHost = null, quiet = false)

    /**
     * As [handle], for a link a web page opened ([pageHost]: the dApp browser's tab host, as its web view reports it).
     * A signing prompt then says which page asked, when the link names no requesting app itself. A page is content:
     * its requester hears nothing before the user was asked, as [handleFromContent].
     */
    fun handle(url: String, pageHost: String?): Boolean = open(url, pageHost, quiet = pageHost != null)

    /**
     * A link from content (a link in a post body or a chat message, a `hiveuri` push): handled like [handle], except
     * that its requester hears nothing unless the user was asked first. Without that, a post could name an account
     * in an `ecency://login` link and learn from the error its callback gets (not_logged_in, posting_key_unavailable)
     * whether that account is on this device. External deep links keep RN's answers.
     */
    fun handleFromContent(url: String): Boolean = open(url, pageHost = null, quiet = true)

    /**
     * A tapped `hiveuri` push: as [handleFromContent], and a link the app refuses (an operation it cannot sign, a
     * malformed or foreign link) shows nothing at all. Any app can hand the exported activity a push-shaped intent,
     * so only a link the user can actually confirm ever reaches the screen.
     */
    fun handleFromPush(url: String): Boolean = open(url, pageHost = null, quiet = true, silentRefusal = true)

    private fun open(url: String, pageHost: String?, quiet: Boolean, silentRefusal: Boolean = false, sourceApplication: String? = null): Boolean {
        val fromContent = quiet
        val link = AuthLinks.parse(url) ?: return false
        // content asks nothing while the user has something to answer ([Questions.isOpen]). A link from outside (another
        // app, a scanned code, the user's own sign-in) still takes the place of an open question: the user just went and
        // opened it, so it is the one they expect to see
        if (current.isWorking || (fromContent && env.questions.isOpen)) {
            // one request at a time: the new requester hears it, the user sees why nothing happened
            callbackOf(link)?.let { (cb, id) -> answer(cb, id, listOf("status" to "error", "error" to "busy"), quiet = fromContent) }
            setState { it.copy(notice = BUSY) }
            return true
        }
        // a question still open, of any kind, is dropped without an answer when the new one replaces it: only the
        // user's own decline answers, and an answer here would tell the requester whether the account is on this
        // device and which one is current. A link still waiting for the unlock or the accounts was never asked
        // about: it is cancelled below
        take()
        waiting?.let { (job, earlier, earlierFromContent) ->
            job.cancel()
            // a content link still waiting was never asked about: its requester hears nothing
            callbackOf(earlier)?.let { (cb, id) -> answer(cb, id, listOf("status" to "error", "error" to "user_cancelled"), quiet = earlierFromContent) }
        }
        waiting = null
        setState { it.copy(navigation = null) }
        lateinit var job: Job
        job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                // a link that started the app waits until the accounts were read and nothing is hidden by the lock
                // (once the lock started, also while its start failed closed)
                env.session.state.first { !it.isLoading }
                if (env.appLock.hasStarted) env.appLock.state.first { !it.hidesContent } else env.appLock.state.first { !it.isLocked }
                if (waiting?.first === job) waiting = null
                // carried with the link, never shared: another link routed meanwhile cannot change it
                route(link, pageHost, quiet = fromContent, silent = silentRefusal, sourceApplication = sourceApplication)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                refuse(TRANSACTION_FAILED, AppError.from(e, "authLink.open").text, silentRefusal)
            }
        }
        waiting = Triple(job, link, fromContent)
        job.start()
        return true
    }

    /** The link waiting for the accounts or the unlock, with its job and whether it came from content. */
    private var waiting: Triple<Job, AuthLink, Boolean>? = null

    /** [quiet]: the link came from content, its requester hears nothing before the user was asked ([handleFromContent]). */
    /** [silent]: a refusal shows nothing (a tapped push, [handleFromPush]); carried with this one link. */
    private suspend fun route(link: AuthLink, pageHost: String?, quiet: Boolean, silent: Boolean, sourceApplication: String?) {
        val user = env.session.current.username
        when (link) {
            is AuthLink.Invalid -> {
                link.callback?.let { answer(it, link.requestId, listOf("status" to "error", "error" to link.reason), quiet) }
                refuse(UNSUPPORTED_TITLE, UNSUPPORTED_MESSAGE, silent)
            }
            is AuthLink.HiveSign -> {
                if (user == null) return goLogin(null)
                sign(user, link.decoded, link.decoded.params.callback, null, pageHost, quiet, silent)
            }
            is AuthLink.Transfer -> {
                if (link.isRecipientOnly) {
                    // RN: TRANSFER with transfer_token, the link's asset (HIVE by default) and the recipient
                    if (user == null) return goLogin(null)
                    val to = com.ecency.core.render.blocks.SafeTarget.account(link.to) ?: return refuse(INVALID_OP_TITLE, INVALID_OP_MESSAGE, silent)
                    val asset = link.asset.uppercase()
                    val screen = when (asset) {
                        "POINT", "POINTS" -> AppScreen.Transfer("ecency_point_transfer", "POINT", "points", to)
                        "HBD" -> AppScreen.Transfer("transfer", "HBD", "hive", to)
                        else -> AppScreen.Transfer("transfer", "HIVE", "hive", to)
                    }
                    setState { it.copy(navigation = LinkNavigation.Screen(screen)) }
                    return
                }
                if (link.invalid || link.hiveUri == null) {
                    link.callback?.let { answer(it, link.requestId, listOf("status" to "error", "error" to "invalid_params"), quiet) }
                    return refuse(INVALID_AMOUNT_TITLE, INVALID_AMOUNT_MESSAGE, silent)
                }
                if (user == null) return goLogin(link.from)
                if (link.from != null && link.from != user) {
                    link.callback?.let { answer(it, link.requestId, listOf("status" to "error", "error" to "account_mismatch"), quiet) }
                    return refuse(INVALID_OP_TITLE, L.native.authLink.mustBeSignedBy(account = link.from), silent)
                }
                // the transfer's own callback answers; the hive-uri inside carries the same one
                sign(user, HiveUri.decode(link.hiveUri), link.callback, link.requestId, pageHost, quiet, silent)
            }
            is AuthLink.LoginRequest -> loginRequest(link, fromContent = quiet, silent = silent)
            is AuthLink.AuthRequest -> ask(Pending.Proof(link, quiet), LinkPrompt.AuthRequest(link.username, AuthLinks.requesterLabel(link.callback)))
            is AuthLink.AuthTransfer -> {
                // it signs an account in on this device, as a code below does: never because of what someone wrote
                if (quiet) return refuse(GRANT_REFUSED_TITLE, SIGN_IN_FROM_CONTENT, silent)
                val stored = env.accounts.storedAccount(link.username)
                ask(Pending.Transfer(link), LinkPrompt.AuthTransfer(link.username, stored != null, stored?.method))
            }
            is AuthLink.CodeLogin -> {
                if (quiet) return refuse(GRANT_REFUSED_TITLE, SIGN_IN_FROM_CONTENT, silent)
                val username = link.username?.let { com.ecency.core.auth.KeyLogin.normalizeUsername(it) }
                val code = link.code
                if (username == null || code.isNullOrEmpty() || !AuthLinks.isHiveAccountName(username)) {
                    return refuse(FAIL_TITLE, DEEP_LOGIN_MALFORMED, silent)
                }
                when (AuthLinks.checkLoginCode(code, username, env.nowMillis())) {
                    null -> ask(Pending.Code(link), LinkPrompt.CodeLogin(username, env.accounts.storedAccount(username)?.method))
                    AuthLinks.CodeProblem.EXPIRED -> refuse(FAIL_TITLE, DEEP_LOGIN_EXPIRED, silent)
                    else -> refuse(FAIL_TITLE, DEEP_LOGIN_MALFORMED, silent)
                }
            }
            is AuthLink.Signup -> {
                val params = listOfNotNull(
                    link.referredUser?.let { "referral" to it },
                    link.username?.let { "username" to it },
                    link.email?.let { "email" to it },
                )
                val url = AuthLinks.callbackUrl(SIGNUP_URL, null, params) ?: SIGNUP_URL
                // RN deepLinkParser: the register screen with the link's values. Only a well-formed account name
                // is taken as the referral; username and email are prefilled and validated by the screen itself.
                val referral = link.referredUser?.lowercase()?.takeIf { com.ecency.core.secure.KeyVault.isValidUsername(it) }.orEmpty()
                env.signupPrefill = SignupPrefill(
                    username = link.username.orEmpty().take(RegisterModel.MAX_FIELD),
                    email = link.email.orEmpty().take(RegisterModel.MAX_EMAIL),
                    referral = referral,
                )
                setState { it.copy(navigation = LinkNavigation.Signup(url, referral)) }
            }
            is AuthLink.Purchase -> purchaseLink(link)
            is AuthLink.Grant -> grant(link, fromContent = quiet, silent = silent, sourceApplication = sourceApplication)
        }
    }

    /**
     * RN deepLinkParser's purchase branch: `boost` opens Account boost, `points` Get Points (with the link's product
     * to confirm), `account` the register screen that only sells a paid account. Only well-formed account names and
     * known products are taken; any other type is ignored, as RN.
     */
    private fun purchaseLink(link: AuthLink.Purchase) {
        val username = link.username?.lowercase()?.takeIf { com.ecency.core.secure.KeyVault.isValidUsername(it) }.orEmpty()
        when (link.type) {
            "boost" -> setState { it.copy(navigation = LinkNavigation.Screen(AppScreen.AccountBoost(username))) }
            "points" -> {
                val product = link.productId?.takeIf { it in PurchaseSkus.POINTS }.orEmpty()
                setState { it.copy(navigation = LinkNavigation.Screen(AppScreen.GetPoints(username, product))) }
            }
            "account" -> {
                val referral = link.referral?.lowercase()?.takeIf { com.ecency.core.secure.KeyVault.isValidUsername(it) }.orEmpty()
                env.signupPrefill = SignupPrefill(
                    username = link.username.orEmpty().take(RegisterModel.MAX_FIELD),
                    email = link.email.orEmpty().take(RegisterModel.MAX_EMAIL),
                    referral = referral,
                    purchaseOnly = true,
                )
                setState { it.copy(navigation = LinkNavigation.Signup(SIGNUP_URL, referral)) }
            }
        }
    }

    /**
     * `ecency://login` (RN hands the posting key over): Ecency shares no key with another app. A link from content
     * (a post, a chat, a web page, a push) is refused and answers nothing; an external one shows why, and its app hears
     * `not_supported` with a pointer to HiveSigner or HiveAuth once the user closed that ([Pending.Answer]). The answer
     * is the same whatever accounts are here, so it tells the requester nothing about them.
     */
    private fun loginRequest(link: AuthLink.LoginRequest, fromContent: Boolean, silent: Boolean) {
        if (fromContent) return refuse(KEY_REQUEST_TITLE, KEY_REQUEST_CONTENT, silent)
        val scheme = AuthLinks.callbackScheme(link.callback) ?: AuthLinks.requesterLabel(link.callback)
        ask(
            Pending.Answer(link.callback, link.requestId, listOf("status" to "error", "error" to "not_supported", "message" to CallbackText.KEYS_NOT_SHARED)),
            LinkPrompt.Refused(KEY_REQUEST_TITLE, keyRequestRetired(scheme)),
        )
    }

    /**
     * #3641: a grant is asked about only when the link came from outside the app (never from content, a page or a
     * push) and, where the platform reports the sender, from the listed app itself. A refusal answers no one: the
     * callback is the real app's, which did not ask.
     */
    private fun grant(link: AuthLink.Grant, fromContent: Boolean, silent: Boolean, sourceApplication: String?) {
        if (fromContent) return refuse(GRANT_REFUSED_TITLE, GRANT_FROM_CONTENT, silent)
        if (sourceAppsReported && sourceApplication != link.app.iosBundleId) return refuse(GRANT_REFUSED_TITLE, grantUnverified(link.app.name), silent)
        // an answer that could never reach the app (Android: not installed or not its signer): nothing to ask about
        if (!canAnswer(link.app)) return refuse(GRANT_REFUSED_TITLE, grantCannotAnswer(link.app.name), silent)
        val session = env.session.current
        if (session.accounts.isEmpty()) {
            answer(link.app.callback, link.requestId, listOf("status" to "error", "error" to "not_logged_in"), quiet = false)
            return goLogin(link.username)
        }
        // only an account whose posting key is here can sign the code (HiveSigner and HiveAuth ones sign in there)
        val accounts = session.accounts.filter { KeyRole.POSTING in it.storedKeys }.map { it.username }
        val username = link.username?.takeIf { it in accounts } ?: session.username?.takeIf { it in accounts } ?: accounts.firstOrNull()
            ?: return answer(link.app.callback, link.requestId, listOf("status" to "error", "error" to "use_hivesigner"), quiet = false)
        ask(Pending.Grant(link, username, accounts), LinkPrompt.Grant(link.app.name, username, accounts))
    }

    private suspend fun sign(user: String, decoded: HiveUri.Decoded, callback: String?, requestId: String?, pageHost: String?, quiet: Boolean, silent: Boolean) {
        fun cancelled() = callback?.let { answer(it, requestId, listOf("status" to "error", "error" to "user_cancelled"), quiet) }
        val tx = decoded.tx as? JsonObject
        if (decoded.type == "msg" || tx == null || decoded.params.noBroadcast) {
            return refuse(MULTI_OPS_TITLE, L.native.authLink.ecencyCanOnlySign, silent)
        }
        if (decoded.params.signer != null && decoded.params.signer != user) {
            return refuse(INVALID_OP_TITLE, L.native.authLink.mustBeSignedBy(account = decoded.params.signer), silent)
        }
        val account = env.accounts.vaultAccount(user) ?: return goLogin(user)
        // key accounts: only the keys they hold (RN); HiveSigner and HiveAuth sign in their own app
        val available = if (account.authType?.loginMethod() == LoginMethod.KEY) {
            mapOf(
                "posting" to (!account.postingKey.isNullOrEmpty() || !account.accessToken.isNullOrEmpty()),
                "active" to !account.activeKey.isNullOrEmpty(),
                "owner" to false, // never stored
                "memo" to !account.memoKey.isNullOrEmpty(),
            )
        } else {
            null
        }
        when (val formatted = HiveUriTx.format(tx, available)) {
            is FormattedHiveUriTx.Refused -> {
                cancelled()
                val (title, message) = refusalCopy(formatted)
                refuse(title, message, silent)
            }
            is FormattedHiveUriTx.Ready -> {
                // only the signer matters here: the broadcaster builds the transaction (reference block, expiration)
                // itself when the user approves, so the confirmation needs no network
                val resolved = HiveUri.resolveTransaction(
                    formatted.tx, decoded.params, com.ecency.core.api.broadcast.TxReference(0, 0), HiveUri.expirationFrom(env.nowMillis()), user,
                )
                val linkOps = resolved["operations"] as? JsonArray ?: return refuse(INVALID_OP_TITLE, INVALID_OP_MESSAGE, silent)
                val linkOp = linkOps.first() as JsonArray
                // key accounts sign on the device: an operation the app cannot serialize yet is refused before the
                // user approves anything (HiveSigner and HiveAuth accounts sign it in their own app)
                val binary = if (available != null) {
                    try {
                        com.ecency.core.api.broadcast.OperationJson.decode(linkOp)
                    } catch (_: com.ecency.core.api.broadcast.BroadcastException) {
                        callback?.let { answer(it, requestId, listOf("status" to "error", "error" to "not_supported"), quiet) }
                        return refuse(MULTI_OPS_TITLE, NOT_SUPPORTED, silent)
                    }
                } else {
                    null
                }
                // ...and the confirmation shows the operation exactly as it is signed: the binary form's own JSON (#3635),
                // so a field the chain does not know, or an amount written another way ("1 HBD"), is never shown other
                // than it is signed
                val op = binary?.let(com.ecency.core.api.broadcast.OperationJson::encode) ?: linkOp
                val ops = JsonArray(listOf(op))
                val authority = if (formatted.authority == "active") KeyRole.ACTIVE else KeyRole.POSTING
                ask(
                    Pending.Sign(user, ops, authority, callback, requestId, quiet),
                    LinkPrompt.SignConfirm(
                        username = user,
                        title = formatted.title,
                        operation = (op[0] as JsonPrimitive).content,
                        authority = formatted.authority,
                        fields = fields(op.getOrNull(1) as? JsonObject),
                        requester = callback?.let(AuthLinks::requesterLabel) ?: pageHost?.let { L.native.authLink.requesterPage(host = it) },
                    ),
                )
            }
        }
    }

    /**
     * The user approved question [id]; nothing happens when another one is open by now or its yes does not work yet
     * ([Questions]). A sign-in that failed for the moment (no connection) is asked again, with the reason: the user
     * needs no second trip to the mail or the QR code.
     */
    fun confirm(id: Long) {
        if (id != current.promptId || current.isWorking || !env.questions.takesYes(id)) return
        val question = current.prompt ?: return
        val action = take() ?: return
        setState { it.copy(isWorking = true) }
        scope.launch {
            try {
                when (action) {
                    is Pending.Sign -> confirmSign(action)
                    is Pending.Proof -> answerAuthRequest(action.link)
                    is Pending.Grant -> answerGrant(action)
                    is Pending.GrantAuthority -> grantAuthorityThenCode(action)
                    is Pending.Transfer -> {
                        env.session.loginWithAuthTransfer(action.link)
                        signedIn()
                    }
                    is Pending.Code -> {
                        env.session.loginWithWebCode(action.link)
                        signedIn()
                    }
                    is Pending.Answer -> answer(action.callback, action.requestId, action.payload, quiet = false)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val error = AppError.from(e, "authLink.confirm")
                when {
                    error.kind == ErrorKind.CANCELLED -> Unit
                    error.retryable && (action is Pending.Code || action is Pending.Transfer) -> ask(action, question, error.text)
                    else -> setState { it.copy(prompt = LinkPrompt.Refused(FAIL_TITLE, error.text)) }
                }
            } finally {
                setState { it.copy(isWorking = false) }
            }
        }
    }

    /** The login screen closes, and a HiveAuth request still waiting on it ends as when the user closes it. */
    private fun signedIn() {
        env.session.cancelHiveAuth()
        setState { it.copy(notice = SUCCESSFUL, navigation = LinkNavigation.SignedIn) }
    }

    /** The user declined question [id]: the requesting app hears `user_cancelled`, unless the request came from content or a page. */
    fun decline(id: Long) {
        if (id != current.promptId) return
        when (val action = take()) {
            is Pending.Sign -> action.callback?.let { answer(it, action.requestId, listOf("status" to "error", "error" to "user_cancelled"), quiet = action.quiet) }
            is Pending.Proof -> answer(action.link.callback, action.link.requestId, listOf("status" to "error", "error" to "user_cancelled"), quiet = action.quiet)
            is Pending.Grant -> answer(action.link.app.callback, action.link.requestId, listOf("status" to "error", "error" to "user_cancelled"), quiet = false)
            is Pending.GrantAuthority -> answer(action.link.app.callback, action.link.requestId, listOf("status" to "error", "error" to "user_cancelled"), quiet = false)
            else -> Unit
        }
    }

    /** The UI opened [AuthLinkState.callback]; the next queued answer, if any, comes up. */
    fun consumeCallback() = setState { it.copy(callback = queued.removeFirstOrNull()) }

    fun consumeNavigation() = setState { it.copy(navigation = null) }

    fun consumeNotice() = setState { it.copy(notice = null) }

    /** Closes a [LinkPrompt.Refused]; its requester, if it is owed an answer, hears it now that the user saw why. */
    fun dismiss() {
        if (current.prompt !is LinkPrompt.Refused) return
        (take() as? Pending.Answer)?.let { answer(it.callback, it.requestId, it.payload, quiet = false) }
    }

    /**
     * The link's operations as one action through [WalletSends], as the wallet's own sends: a send that may have landed
     * is followed up ("check your wallet", same transaction, no second signature) and the requesting app hears the
     * final word only: success with the id, `user_cancelled`, `unconfirmed` when the chain cannot tell or the account
     * left the phone meanwhile, else failed.
     */
    private suspend fun confirmSign(action: Pending.Sign) {
        val id = action.actionId
        val checking = scope.launch {
            env.walletSends.state.first { it.sends[id]?.phase is SendPhase.Checking }
            setState { it.copy(notice = com.ecency.core.api.broadcast.BroadcastException.UNDECIDED_MESSAGE) }
        }
        val result = try {
            env.walletSends.outcomeOf(action.username, action.ops, action.authority, id)
        } finally {
            checking.cancel()
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable + env.dispatchers.main) { env.walletSends.disown(id) }
        }
        when (val phase = result?.phase) {
            null -> action.callback?.let { cb -> answer(cb, action.requestId, listOf("status" to "error", "error" to UNCONFIRMED), quiet = false) }
            is SendPhase.Done -> {
                setState { it.copy(notice = SUCCESSFUL) }
                action.callback?.let { cb -> answer(cb, action.requestId, listOfNotNull("status" to "success", phase.txId?.let { "id" to it }), quiet = false) }
            }
            is SendPhase.Cancelled -> action.callback?.let { cb -> answer(cb, action.requestId, listOf("status" to "error", "error" to "user_cancelled"), quiet = false) }
            is SendPhase.Unconfirmed -> {
                setState { it.copy(notice = phase.message) }
                action.callback?.let { cb -> answer(cb, action.requestId, listOf("status" to "error", "error" to UNCONFIRMED), quiet = false) }
            }
            is SendPhase.Failed -> {
                // a signer elsewhere that may have answered cannot say either: unconfirmed, not failed
                val undecided = phase.error.undecided
                setState { it.copy(notice = if (undecided) phase.error.text else TRANSACTION_FAILED) }
                action.callback?.let { cb -> answer(cb, action.requestId, listOf("status" to "error", "error" to if (undecided) UNCONFIRMED else "qr.transaction_failed"), quiet = false) }
            }
            else -> Unit
        }
    }

    private suspend fun answerAuthRequest(link: AuthLink.AuthRequest) {
        fun refuseWith(code: String) = answer(link.callback, link.requestId, listOf("status" to "error", "error" to code), quiet = false)
        val current = env.session.current
        val username = link.username ?: current.username
        if (username == null || current.accounts.none { it.username == username }) return refuseWith("not_logged_in")
        if (!env.appLock.verifyPin(whenOff = true)) return refuseWith("pin_required")
        val stored = env.accounts.vaultAccount(username) ?: return refuseWith("not_logged_in")
        // the posting key signs the proof (RN); never the active key
        val wif = stored.postingKey?.takeIf { it.isNotEmpty() } ?: return refuseWith("use_hivesigner")
        val key = runCatching { PrivateKey.fromWif(wif) }.getOrNull() ?: return refuseWith("internal_error")
        if (!stored.isKeyAccount) {
            // a failed read cannot tell, and the proof goes out as it does without the question
            val known = try {
                env.chain.authorities(username)?.takeIf { it.hasPostingAuthority }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                ErrorReports.quiet(e, "authLink.postingKey")
                null
            }
            // the account may have left while the read was out
            if (env.session.current.accounts.none { it.username == username }) return refuseWith("not_logged_in")
            if (known != null && !stored.signsPostsOf(known)) return refuseWith("use_hivesigner")
        }
        val proof = HiveSignerMessages.loginProof(username, key, AuthLinks.callbackAudience(link.callback), env.nowMillis())
        answer(link.callback, link.requestId, listOf("status" to "success", "username" to username, "code" to proof), quiet = false)
    }

    private val VaultAccount.isKeyAccount: Boolean get() = authType?.loginMethod() == LoginMethod.KEY

    /**
     * Whether the posting key here still is one of the account's. An account that signs in through HiveSigner or HiveAuth keeps
     * a key its user added, and no sign-in checks that one again: changed since, what it signs would sign nobody in.
     */
    private fun VaultAccount.signsPostsOf(known: ChainAuthorities): Boolean =
        isKeyAccount || postingKey?.let(PrivateKey::publicKeyOf) in known.posting

    /**
     * #3641: the picked account's posting key signs a HiveSigner PKCE code for the app's account with the request's
     * challenge; the app exchanges it with its verifier. No key or token leaves the app. The PIN is asked first.
     */
    private suspend fun answerGrant(action: Pending.Grant) {
        val link = action.link
        fun refuseWith(code: String) = answer(link.app.callback, link.requestId, listOf("status" to "error", "error" to code), quiet = false)
        if (env.session.current.accounts.none { it.username == action.username }) return refuseWith("not_logged_in")
        if (!env.appLock.verifyPin(whenOff = true)) return refuseWith("pin_required")
        val stored = env.accounts.vaultAccount(action.username) ?: return refuseWith("not_logged_in")
        // the posting key signs (HiveSigner accepts posting, active or owner): never the active key
        val wif = stored.postingKey?.takeIf { it.isNotEmpty() } ?: return refuseWith("use_hivesigner")
        if (runCatching { PrivateKey.fromWif(wif) }.isFailure) return refuseWith("internal_error")
        // HiveSigner broadcasts for the account only when its posting authority lists the app's account: without
        // it the app could sign in and never post, so the user is asked to grant it first
        val known = try {
            env.chain.authorities(action.username)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            refuseWith("network_error")
            throw e
        // null, or a row without a posting authority: the node gave no readable row for an account signed in here,
        // so the read failed, not the account
        }?.takeIf { it.hasPostingAuthority } ?: return refuseWith("network_error")
        // the account may have left while the read was out
        if (env.session.current.accounts.none { it.username == action.username }) return refuseWith("not_logged_in")
        if (!stored.signsPostsOf(known)) return refuseWith("use_hivesigner")
        if (known.grantsPostingTo(link.app.clientId) && !known.postingAppCanSignAlone(link.app.clientId)) {
            // listed with less weight than the threshold: HiveSigner could never post, and the grant does not change
            // an existing entry's weight, so the user is told instead of the app getting a code it cannot use
            refuseWith("authority_too_low")
            setState { it.copy(prompt = LinkPrompt.Refused(GRANT_REFUSED_TITLE, grantAuthorityTooLow(link.app.name, action.username))) }
            return
        }
        if (!known.grantsPostingTo(link.app.clientId)) {
            return ask(Pending.GrantAuthority(link, action.username, known), LinkPrompt.GrantAuthority(link.app.name, action.username))
        }
        sendGrantCode(link, action.username)
    }

    /** The user agreed to grant the app's account posting authority: the guarded grant, then the code. */
    private suspend fun grantAuthorityThenCode(action: Pending.GrantAuthority) {
        val link = action.link
        try {
            PostingAuthorityFlow.grant(env, action.username, action.known, granted = link.app.clientId)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            // a closed key sheet is the user's no, as Cancel is
            // a lost broadcast may still have landed: not a definite no
            val code = when (AppError.from(e, "authLink.grantAuthority").kind) {
                ErrorKind.CANCELLED -> "user_cancelled"
                ErrorKind.NETWORK -> "network_error"
                else -> "authority_not_granted"
            }
            answer(link.app.callback, link.requestId, listOf("status" to "error", "error" to code), quiet = false)
            throw e
        }
        sendGrantCode(link, action.username)
    }

    private suspend fun sendGrantCode(link: AuthLink.Grant, username: String) {
        fun refuseWith(code: String) = answer(link.app.callback, link.requestId, listOf("status" to "error", "error" to code), quiet = false)
        if (env.session.current.accounts.none { it.username == username }) return refuseWith("not_logged_in")
        val wif = env.accounts.vaultAccount(username)?.postingKey?.takeIf { it.isNotEmpty() } ?: return refuseWith("use_hivesigner")
        val key = runCatching { PrivateKey.fromWif(wif) }.getOrNull() ?: return refuseWith("internal_error")
        val code = HiveSignerMessages.pkceCode(username, key, link.app.clientId, link.challenge, env.nowMillis())
        answer(link.app.callback, link.requestId, listOf("status" to "success", "username" to username, "code" to code), quiet = false)
    }

    /** [callback] passed [AuthLinks.isAcceptableCallback] in the parser; nothing else is ever opened. */
    /** [quiet]: a content link not asked about yet ([handleFromContent]): nothing goes back to its requester. Required: every call site says which it is. */
    private fun answer(callback: String, requestId: String?, payload: List<Pair<String, String>>, quiet: Boolean) {
        if (quiet) return
        val url = AuthLinks.callbackUrl(callback, requestId, payload) ?: return
        // answers queue up: a decline followed by a new link's answer never loses the first
        if (current.callback == null) setState { it.copy(callback = url) } else queued.addLast(url)
    }

    private val queued = ArrayDeque<String>()

    /** The parser-validated callback and request id a link carries, if any. */
    private fun callbackOf(link: AuthLink): Pair<String, String?>? = when (link) {
        is AuthLink.HiveSign -> link.decoded.params.callback?.let { it to null }
        is AuthLink.Transfer -> link.callback?.let { it to link.requestId }
        is AuthLink.AuthRequest -> link.callback to link.requestId
        // never before the user was asked: the sender is checked only then, and the callback is the real app's
        is AuthLink.Grant -> null
        is AuthLink.LoginRequest -> link.callback to link.requestId
        is AuthLink.Invalid -> link.callback?.let { it to link.requestId }
        else -> null
    }

    private fun refuse(title: String, message: String, silent: Boolean) {
        // this refusal answers no one: a refusal shown before it that the user has not closed yet is dropped, and its
        // requester hears nothing either
        if (pending is Pending.Answer) pending = null
        if (silent) return
        take()
        setState { it.copy(prompt = LinkPrompt.Refused(title, message)) }
    }

    private fun goLogin(username: String?) = setState { it.copy(navigation = LinkNavigation.Login(username)) }

    private fun refusalCopy(r: FormattedHiveUriTx.Refused): Pair<String, String> = when (r.errorKey1) {
        "qr.multi_array_ops_alert" -> MULTI_OPS_TITLE to L.qr.multiArrayOpsAlerDesct
        "qr.invalid_key" -> L.qr.invalidKey(key = r.authorityKeyType) to
            L.qr.invalidKeyDesc(key = r.authorityKeyType)
        "qr.invalid_amount" -> INVALID_AMOUNT_TITLE to INVALID_AMOUNT_MESSAGE
        else -> when (r.authorityKeyType) {
            "owner" -> INVALID_OP_TITLE to OWNER_REFUSED
            com.ecency.core.auth.HiveUriTx.MIXED -> INVALID_OP_TITLE to com.ecency.core.auth.OperationAuthority.MIXED_AUTHORITIES
            com.ecency.core.auth.HiveUriTx.HASH_MEMO -> INVALID_OP_TITLE to HASH_MEMO_REFUSED
            else -> INVALID_OP_TITLE to INVALID_OP_MESSAGE
        }
    }

    /** Who gets what first, so a long value cannot push them out of view; a run of blanks shows as a marker. */
    private fun fields(body: JsonObject?): List<LinkField> = body.orEmpty().entries
        .sortedBy { (k, _) -> KEY_FIELDS.indexOf(k).let { if (it < 0) KEY_FIELDS.size else it } }
        .map { (k, v) -> LinkField(k, BridgeDisplay.shown(text(v))) }

    private fun text(v: JsonElement): String = when (v) {
        is JsonPrimitive -> v.contentOrNull ?: "null"
        else -> v.toString()
    }

    companion object {
        private val KEY_FIELDS = listOf(
            "account", "to", "to_account", "delegatee", "receiver", "agent", "new_account_name",
            "new_recovery_account", "recovery_account", "owner", "active", "posting",
            "amount", "vesting_shares", "hive_amount", "hbd_amount", "fee", "daily_pay", "amount_to_sell", "exchange_rate", "min_to_receive",
        )

        /** Callback error when the chain cannot say whether the link's transaction went in (the user checks the wallet). */
        const val UNCONFIRMED = "unconfirmed"

        // RN en-US qr.*, alert.*, login.deep_login_*
        val UNSUPPORTED_TITLE: String get() = L.qr.unsupportedAlertTitle
        val UNSUPPORTED_MESSAGE: String get() = L.qr.unsupportedAlertDesc
        val MULTI_OPS_TITLE: String get() = L.qr.multiArrayOpsAlert
        val INVALID_OP_TITLE: String get() = L.qr.invalidOp
        val INVALID_OP_MESSAGE: String get() = L.qr.invalidOpDesc
        val OWNER_REFUSED: String get() = L.native.authLink.ownerRefused
        val HASH_MEMO_REFUSED: String get() = L.native.transfer.memoEncryptFromLink
        val INVALID_AMOUNT_TITLE: String get() = L.qr.invalidAmount
        val INVALID_AMOUNT_MESSAGE: String get() = L.qr.invalidAmountDesc
        val TRANSACTION_FAILED: String get() = L.qr.transactionFailed
        val SUCCESSFUL: String get() = L.alert.successful
        val FAIL_TITLE: String get() = L.alert.fail
        val DEEP_LOGIN_MALFORMED: String get() = L.login.deepLoginMalformedUrl
        val DEEP_LOGIN_EXPIRED: String get() = L.login.deepLoginUrlExpired
        const val SIGNUP_URL = "https://ecency.com/signup"
        val BUSY: String get() = L.native.authLink.busy
        val NOT_SUPPORTED: String get() = L.native.authLink.notSupported
        val KEY_REQUEST_TITLE: String get() = L.native.authLink.keyRequestRefusedTitle
        val KEY_REQUEST_CONTENT: String get() = L.native.authLink.keyRequestContent
        fun keyRequestRetired(scheme: String) = L.native.authLink.keyRequestRetired(scheme = scheme)
        val GRANT_REFUSED_TITLE: String get() = L.native.authLink.grantRefusedTitle
        val SIGN_IN_FROM_CONTENT: String get() = L.native.authLink.signInFromContent
        val GRANT_FROM_CONTENT: String get() = L.native.authLink.grantFromContent
        fun grantUnverified(app: String) = L.native.authLink.grantUnverified(app = app)
        fun grantAuthorityTooLow(app: String, username: String) = L.native.authLink.grantAuthorityTooLow(app = app, username = username)
        fun grantCannotAnswer(app: String) = L.native.authLink.grantCannotAnswer(app = app)
        fun grantAuthorityTitle(app: String) = L.native.authLink.grantAuthorityTitle(app = app)
        fun grantAuthorityMessage(app: String, username: String) = L.native.authLink.grantAuthorityMessage(app = app, username = username)
        fun grantTitle(app: String) = L.native.authLink.grantTitle(app = app)
        fun grantMessage(app: String, username: String) = L.native.authLink.grantMessage(app = app, username = username)
        val GRANT_ACCOUNT: String get() = L.native.authLink.grantAccount

        fun signWarning(authority: String) = L.qr.signWarning(authority = authority)
    }
}

/**
 * The `message` of an error answer sent back to the app that opened an ecency:// link: fixed English, as RN
 * useLinkProcessor's, never the app language (the other app reads it).
 */
internal object CallbackText {
    const val KEYS_NOT_SHARED = "Ecency no longer shares posting private keys with other apps. Sign in with HiveSigner or HiveAuth instead."
}
