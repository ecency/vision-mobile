package com.ecency.core.app

import com.ecency.core.api.broadcast.BroadcastException
import com.ecency.core.api.broadcast.OperationJson
import com.ecency.core.api.json.SafeJson
import com.ecency.core.auth.AuthLinks
import com.ecency.core.auth.HiveSignerMessages
import com.ecency.core.auth.LoginMethod
import com.ecency.core.auth.loginMethod
import com.ecency.core.hive.KeyRole
import com.ecency.core.hive.PrivateKey
import com.ecency.core.l10n.L
import com.ecency.core.l10n.LocaleFormat
import com.ecency.core.render.url.WebUrl
import com.ecency.core.secure.VaultAccount
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

// ---------------------------------------------------------------------------------------------------------------
// What the in-app browser loads, and who may talk to the bridge

/** Where a navigation in the dApp browser goes. */
enum class BrowserNavigation {
    /** The web view loads it. */
    LOAD,

    /** Nothing happens. */
    BLOCK,

    /** A link of this app ([BrowserPolicy.navigation]) the user tapped: the app's link handling takes it (asks first, or refuses it). */
    APP_LINK,
}

object BrowserPolicy {
    private val SUBFRAME_ONLY = setOf("about", "data", "blob")

    /**
     * Only http and https load in a page's main frame. about:, data: and blob: load in frames only (pages build
     * frames that way); a hive:// or ecency:// link the user tapped goes to the app's link handling, which confirms
     * every request; a page cannot fire one by itself (iOS: [DappBrowserModel.pageTapped]). The login link of the
     * account e-mail ([AuthLinks.isAppLogin]) is this app's too: refused with the reason, never loaded as a page.
     * javascript:, file:, content:, intent: and every other scheme are blocked.
     */
    fun navigation(url: String, isMainFrame: Boolean, userGesture: Boolean): BrowserNavigation {
        val scheme = url.substringBefore(':', "").lowercase()
        val web = scheme == "https" || scheme == "http"
        return when {
            isMainFrame && (scheme == "hive" || scheme == "ecency" || web && AuthLinks.isAppLogin(url)) ->
                if (userGesture) BrowserNavigation.APP_LINK else BrowserNavigation.BLOCK
            web -> if (url.contains("://")) BrowserNavigation.LOAD else BrowserNavigation.BLOCK
            scheme in SUBFRAME_ONLY -> if (isMainFrame) BrowserNavigation.BLOCK else BrowserNavigation.LOAD
            else -> BrowserNavigation.BLOCK
        }
    }

    /**
     * `https://host[:port]` of [url] (lower case), or null when it is not an https URL with a plain host: user info,
     * an empty host or anything but https gives null.
     */
    fun httpsOrigin(url: String): String? {
        if (!url.startsWith("https://", ignoreCase = true)) return null
        val authority = url.substring(8).substringBefore('/').substringBefore('?').substringBefore('#')
        if (authority.isEmpty() || '@' in authority || '\\' in authority) return null
        val host = authority.substringBefore(':').lowercase()
        if (host.isEmpty() || host.any { !(it.isLetterOrDigit() || it == '.' || it == '-' || it == '[' || it == ']') }) return null
        val port = authority.substringAfter(':', "")
        if (port.isNotEmpty() && (port.toIntOrNull() ?: -1) !in 1..65535) return null
        return "https://" + host + (if (port.isEmpty() || port == "443") "" else ":$port")
    }

    /** The host of an origin from [httpsOrigin]. */
    fun host(origin: String): String = origin.removePrefix("https://").substringBefore(':')

    /** Hosts the bridge never serves: the sign-in pages of HiveSigner (the app's own authorization flow). */
    private val NO_BRIDGE = listOf("hivesigner.com")

    /**
     * The origin a bridge message counts as coming from, or null when it is refused: it must be https, from the
     * page's main frame, the origin the tab shows, and not a host the bridge never serves.
     */
    fun bridgeOrigin(frameOrigin: String, isMainFrame: Boolean, tabUrl: String?): String? {
        val origin = httpsOrigin(frameOrigin.trimEnd('/')) ?: return null
        if (tabUrl == null || httpsOrigin(tabUrl) != origin) return null
        val host = host(origin)
        if (NO_BRIDGE.any { host == it || host.endsWith(".$it") }) return null
        // the frame check last, as a plain when: Kotlin/Native 2.3.10 (iosX64) answered a leading
        // `if (!isMainFrame) return null` here as if the frame were the main one (DappBrowserModelTest)
        return when (isMainFrame) {
            true -> origin
            false -> null
        }
    }

    /** The URL bar text when not editing: the page's host as a web view reads it, else the URL (RN _getDisplayUrl). */
    fun displayHost(url: String?): String {
        if (url == null) return ""
        return WebUrl.parse(url)?.hostname?.ifEmpty { null } ?: url
    }

    /** Scheme, host and port of a web page's address, or null when it is none: two pages with the same one are one site here. */
    fun webOrigin(url: String?): String? = url?.let(WebUrl::parse)?.takeIf { it.scheme == "https" || it.scheme == "http" }?.origin
}

// ---------------------------------------------------------------------------------------------------------------
// State

data class BrowserTab(
    val id: Int,
    /**
     * The address the tab shows: the page that is open in it, or the one the app asked for ([asked]) until a page
     * answers; never a navigation the page only started. Null: the home screen (the dApp directory).
     */
    val url: String? = null,
    val title: String = HOME_TITLE,
    val canGoBack: Boolean = false,
    val canGoForward: Boolean = false,
    val hasError: Boolean = false,
    /** Bumped when the app asks the web view to load [asked] (typed, picked, retried, restored): the UI loads on every change. */
    val load: Int = 0,
    /** 0..1 while loading, 0 when idle. */
    val progress: Float = 0f,
    /** The page whose document is live in the tab ([DappBrowserModel.pageCommitted]). */
    val committedUrl: String? = null,
    /** What [load] loads: a field of its own, as [url] can name the open page again before the platform asked its web view. */
    val asked: String? = url,
) {
    companion object {
        val HOME_TITLE: String get() = L.native.dappBrowser.homeTitle
        val LOADING_TITLE: String get() = L.native.dappBrowser.loadingTitle
    }
}

/** One operation on the confirmation, as it will be signed. */
data class BridgeOperationView(val title: String, val fields: List<LinkField>)

/** RN SignConfirmSheet: a page asks to sign. Nothing is signed until [DappBrowserModel.confirm]. */
data class BridgePrompt(
    val id: Long,
    val tabId: Int,
    /** RN OPERATION_LABELS. */
    val title: String,
    /** The page's host as the web view reported it (never what the page claims). */
    val host: String,
    val username: String,
    /** "POSTING" or "ACTIVE". */
    val authority: String,
    val operations: List<BridgeOperationView> = emptyList(),
    /** Extra rows: how many operations when there are several, the message of a sign request, the page's own words. */
    val details: List<LinkField> = emptyList(),
    /** The listed phishing domain the page is (or is under), shown as a warning. */
    val blacklisted: String? = null,
    /** A line shown above the confirmation, e.g. that a signed message gives another app lasting permission. */
    val warning: String? = null,
)

/** iOS: a link of this app, pressed in a page without a tap the app saw. The user is asked whether to open it ([DappBrowserModel.openLink]). */
data class OfferedLink(val id: Long, val tabId: Int, val url: String, val host: String) {
    val message: String get() = L.native.dappBrowser.openLinkDesc(host = host)
}

data class DappBrowserState(
    val tabs: List<BrowserTab>,
    val activeTabId: Int,
    val urlText: String = "",
    val urlFocused: Boolean = false,
    val prompt: BridgePrompt? = null,
    /** A confirmed request is being signed and broadcast. */
    val working: Boolean = false,
    /** A short message for a toast. */
    val notice: String? = null,
    /** A link waiting for the user's Open. */
    val link: OfferedLink? = null,
) {
    val activeTab: BrowserTab get() = tabs.firstOrNull { it.id == activeTabId } ?: tabs.first()

    val showsHome: Boolean get() = activeTab.url == null

    /** RN _getDisplayUrl. */
    val displayUrl: String get() = if (urlFocused) urlText else BrowserPolicy.displayHost(activeTab.url)

    /** RN _isSecure: the lock icon. */
    val isSecure: Boolean get() = activeTab.url?.startsWith("https://", ignoreCase = true) == true

    val canCloseTabs: Boolean get() = tabs.size > 1
}

/**
 * Explore's tabs kept for the session (owner request, README "dApp browser"): the tabs a browser screen had when it
 * closed, so Explore opened again shows them. In memory only, never saved (a page's URL may carry its token), and
 * forgotten on every account change and on a wipe ([AppEvent.clearsDappData]), as the browser's cookies are. Each
 * page loads again when its tab is shown; a waiting request and the sites' connect approvals do not carry over.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class ExploreTabs {
    /** [state] kept in [generation]; every [clear] starts the next generation. */
    private class Kept(val generation: Int, val state: DappBrowserState?)

    private val kept = AtomicReference(Kept(0, null))

    /** The kept tabs ([state], null for none) and the generation they belong to, read together: a browser keeps its tabs on close only in [generation]. */
    class Restored(val state: DappBrowserState?, val generation: Int)

    /**
     * Keeps [state]'s tabs (address and title) and which one is active, unless an account change or a wipe came after
     * the browser opened in [openedIn] (its tabs were the other account's); a lone home tab is nothing to keep.
     */
    fun keep(state: DappBrowserState, openedIn: Int) {
        val tabs = state.tabs.map { BrowserTab(id = it.id, url = it.url, title = it.title) }
        val next = if (tabs.all { it.url == null } && tabs.size == 1) null else DappBrowserState(tabs, state.activeTabId)
        while (true) {
            val now = kept.load()
            if (now.generation != openedIn) return
            if (kept.compareAndSet(now, Kept(openedIn, next))) return
        }
    }

    /**
     * The kept tabs, ready to show (each page asks its web view to load once shown), with their generation from the
     * same read: a clear between two reads could otherwise hand the previous account's tabs a new generation.
     */
    fun restore(): Restored {
        val now = kept.load()
        val state = now.state ?: return Restored(null, now.generation)
        val tabs = state.tabs.mapNotNull { tab ->
            when {
                tab.url == null -> BrowserTab(id = tab.id)
                BrowserPolicy.navigation(tab.url, true, true) != BrowserNavigation.LOAD -> null
                else -> tab.copy(load = 1)
            }
        }
        if (tabs.isEmpty()) return Restored(null, now.generation)
        val active = tabs.firstOrNull { it.id == state.activeTabId } ?: tabs.first()
        return Restored(DappBrowserState(tabs, active.id, urlText = active.url.orEmpty()), now.generation)
    }

    fun clear() {
        while (true) {
            val now = kept.load()
            if (kept.compareAndSet(now, Kept(now.generation + 1, null))) return
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------
// The model

/**
 * RN screens/dappBrowser: tabs, the URL bar and the Hive signing bridge (window.hive_keychain, window.peakvault).
 * One per browser screen. The platform owns the web views (one per tab), reports their navigation here, asks
 * [shouldLoad] before every navigation and hands every bridge message to [bridgeMessage] with the frame's origin
 * as the web view reports it.
 *
 * Bridge rules (beyond RN):
 * - A request counts only from the active tab's main frame, over https, from the origin the tab shows
 *   ([BrowserPolicy.bridgeOrigin]); the confirmation names that origin, never the `domain` the page sends.
 * - One question at a time: a request while another question waits for the user (a link's too, [Questions]), or while
 *   one is being signed, is answered busy.
 * - Every signature needs the confirmation; operations are shown as they will be signed (built here, not as the
 *   page describes them); owner and key changes are refused before any prompt ([BridgeGuards]).
 * - A confirmed broadcast is one action with its own id ([WalletSends]): a retry resumes it, a send that may have
 *   landed is followed up, never signed twice.
 * - A message signature (signBuffer) also asks for the PIN when the app lock is on, as the sign-in proof does.
 * - An answer goes only to the tab and origin that asked: a tab that navigated elsewhere or closed hears nothing.
 * - The account must be the one signed in when the request came and when it is confirmed.
 */
class DappBrowserModel private constructor(private val env: AppEnvironment, initialUrl: String?, restored: ExploreTabs.Restored) :
    StateModel<DappBrowserState>(initialState(initialUrl, restored.state), env.dispatchers) {

    internal constructor(env: AppEnvironment, initialUrl: String?) : this(env, initialUrl, env.exploreTabs.restore())

    /** Answers a page: [answer] is the JSON the bridge script's receiver takes. The platform delivers it to the frame. */
    fun interface BridgeReply {
        fun send(answer: String)
    }

    private var nextTabId = current.tabs.maxOf { it.id } + 1

    /** Which session of Explore's kept tabs this browser belongs to ([ExploreTabs.keep]). */
    private val tabsGeneration = restored.generation
    private var pending: PendingRequest? = null

    private sealed interface Work {
        class Broadcast(val ops: JsonArray, val authority: KeyRole) : Work
        class SignBuffer(val message: String, val authority: KeyRole) : Work

        /** Peak Vault connect: the page learns the account name, nothing is signed. */
        data object Connect : Work
    }

    /** Origins the user let learn [connectedUser]'s name (Peak Vault connect). */
    private val connectApprovals = mutableSetOf<String>()

    /**
     * Connects the user refused, by tab and origin, kept while the tab stays on that site ([pageCommitted]): the
     * page cannot ask again and again, not even by reloading itself. A load of another site in the tab, or another
     * signed-in account ([forgetConnectsUnlessFor]), clears the refusal, and the site may ask once more.
     */
    private val connectRefusals = mutableSetOf<Pair<Int, String>>()
    private var connectedUser: String? = null

    /** Whether [origin] was approved for [user]; an account change forgets every approval. */
    private fun connectApproved(origin: String, user: String): Boolean {
        forgetConnectsUnlessFor(user)
        return origin in connectApprovals
    }

    /** Keeps the user's approval of [origin] for [user] until the account changes. */
    private fun rememberConnect(origin: String, user: String) {
        forgetConnectsUnlessFor(user)
        connectApprovals += origin
    }

    /** Keeps the user's refusal of [origin] in [tabId] while the tab stays on that site, for [user]. */
    private fun rememberConnectRefusal(tabId: Int, origin: String, user: String) {
        forgetConnectsUnlessFor(user)
        connectRefusals += tabId to origin
    }

    private fun connectRefused(tabId: Int, origin: String, user: String): Boolean {
        forgetConnectsUnlessFor(user)
        return (tabId to origin) in connectRefusals
    }

    private fun forgetConnectsUnlessFor(user: String?) {
        if (connectedUser == user) return
        connectApprovals.clear()
        connectRefusals.clear()
        connectedUser = user
    }

    init {
        // an account change forgets every connect answer, even one switched away from and back
        scope.launch {
            env.session.state.collect { s -> if (!s.isLoading) forgetConnectsUnlessFor(s.username) }
        }
    }

    private class PendingRequest(
        val promptId: Long,
        val tabId: Int,
        val origin: String,
        val username: String,
        val answer: Answerer,
        val work: Work,
    )

    /** Formats answers for one request (Keychain or Peak Vault) and sends them through its reply. */
    private class Answerer(private val kind: Kind, private val id: Long, private val account: String, private val reply: BridgeReply) {
        enum class Kind { KEYCHAIN, PEAK_VAULT }

        fun error(message: String) = reply.send(
            when (kind) {
                Kind.KEYCHAIN -> envelope(
                    "keychain",
                    buildJsonObject {
                        put("success", false)
                        put("error", message)
                        put("result", JsonNull)
                        put("message", message)
                        put("request_id", id)
                    },
                )
                Kind.PEAK_VAULT -> envelope(
                    "peakvault",
                    buildJsonObject {
                        put("success", false)
                        put("error", message)
                        put("account", account)
                        put("result", JsonNull)
                    },
                )
            },
        )

        fun success(result: JsonElement, publicKey: String? = null, message: String? = null) = reply.send(
            when (kind) {
                Kind.KEYCHAIN -> envelope(
                    "keychain",
                    buildJsonObject {
                        put("success", true)
                        put("error", JsonNull)
                        put("result", result)
                        message?.let { put("message", it) }
                        publicKey?.let { put("publicKey", it) }
                        put("request_id", id)
                    },
                )
                Kind.PEAK_VAULT -> envelope(
                    "peakvault",
                    buildJsonObject {
                        put("success", true)
                        put("error", "")
                        put("account", account)
                        publicKey?.let { put("publicKey", it) }
                        put("result", result)
                    },
                )
            },
        )

        private fun envelope(kind: String, response: JsonObject) = buildJsonObject {
            put("kind", kind)
            put("id", id)
            put("response", response)
        }.toString()
    }

    // ---- tabs and the URL bar (RN dappBrowser.tsx) ----

    fun setUrlText(text: String) = setState { it.copy(urlText = text) }

    /** RN onFocus: the full URL to edit; onBlur. */
    fun setUrlFocused(focused: Boolean) = setState { s ->
        if (focused) s.copy(urlFocused = true, urlText = s.activeTab.url ?: s.urlText) else s.copy(urlFocused = false)
    }

    /** RN _onSubmitUrl: the URL bar's (or the home field's) text, normalised, in the active tab. */
    fun submitUrl() {
        val text = current.urlText
        if (text.isBlank()) return
        navigate(text)
    }

    /** RN _navigateTo: [input] normalised ([Dapps.normalizeUrl]) and loaded in the active tab. */
    fun navigate(input: String) {
        val url = Dapps.normalizeUrl(input) ?: return
        when (BrowserPolicy.navigation(url, isMainFrame = true, userGesture = true)) {
            BrowserNavigation.LOAD -> Unit
            BrowserNavigation.BLOCK -> return
            // the app's own login link: refused, with the reason
            BrowserNavigation.APP_LINK -> {
                env.authLinks.handleFromContent(url)
                return
            }
        }
        val id = current.activeTabId
        dropPendingFor(id)
        updateTab(id) { it.copy(url = url, asked = url, hasError = false, title = BrowserTab.LOADING_TITLE, load = it.load + 1) }
        setState { it.copy(urlText = url, urlFocused = false) }
    }

    /**
     * RN header's first button: home in a page, else false (the UI closes the browser). The page goes with its web view,
     * as RN unmounts it: a new tab takes its place, so the platform drops the old view, whatever that page still
     * reports finds no tab, and the next pick is a load of its own.
     */
    fun home(): Boolean {
        val left = current.activeTab
        if (left.url == null) return false
        dropPendingFor(left.id)
        val tab = BrowserTab(id = nextTabId++)
        setState { s -> s.copy(tabs = s.tabs.map { if (it.id == left.id) tab else it }, activeTabId = tab.id, urlText = "") }
        return true
    }

    /** RN _addTab: a new home tab, active. */
    fun addTab() {
        val tab = BrowserTab(id = nextTabId++)
        setState { it.copy(tabs = it.tabs + tab, activeTabId = tab.id, urlText = "", urlFocused = false) }
    }

    /** RN _closeTab: the last tab closing leaves a fresh home tab; closing the active one activates its neighbour. */
    fun closeTab(id: Int) {
        dropPendingFor(id)
        setState { s ->
            val index = s.tabs.indexOfFirst { it.id == id }
            if (index < 0) return@setState s
            val next = s.tabs.filterNot { it.id == id }
            if (next.isEmpty()) {
                val tab = BrowserTab(id = nextTabId++)
                return@setState s.copy(tabs = listOf(tab), activeTabId = tab.id, urlText = "")
            }
            if (s.activeTabId != id) return@setState s.copy(tabs = next)
            val active = next[minOf(index, next.size - 1)]
            s.copy(tabs = next, activeTabId = active.id, urlText = active.url.orEmpty())
        }
    }

    /** RN _switchTab. A request waiting on the tab left behind is answered as rejected. */
    fun switchTab(id: Int) {
        val tab = current.tabs.firstOrNull { it.id == id } ?: return
        pending?.takeIf { it.tabId != id }?.let { reject(it.promptId) }
        setState { it.copy(activeTabId = id, urlText = tab.url.orEmpty(), urlFocused = false) }
    }

    /**
     * The web view of [tabId] changed (RN onNavigationStateChange). Its own idea of the address ([url]) also follows a
     * navigation that only started, so it counts within the open page's site only: a history update, which iOS reports
     * nowhere else, or the open page again once a load ended without a page.
     */
    fun pageChanged(tabId: Int, url: String?, title: String?, canGoBack: Boolean, canGoForward: Boolean) = updateAddress(tabId) { t ->
        val open = if (t.hasError) null else BrowserPolicy.webOrigin(t.committedUrl)
        t.copy(
            url = if (open != null && BrowserPolicy.webOrigin(url) == open) url else t.url,
            title = title?.takeIf { it.isNotBlank() } ?: t.title,
            canGoBack = canGoBack,
            canGoForward = canGoForward,
        )
    }

    fun progress(tabId: Int, value: Float) = updateTab(tabId) { it.copy(progress = if (value >= 1f) 0f else value.coerceIn(0f, 1f)) }

    /**
     * RN _onError: the failed state takes the page's place, with [url], the address that did not load, for Retry (null:
     * the address the tab shows). A request the page was waiting on goes unanswered.
     */
    fun pageFailed(tabId: Int, url: String?) {
        dropPendingFor(tabId)
        updateAddress(tabId) { it.copy(url = url.takeIf(::isPage) ?: it.url, hasError = true, progress = 0f) }
    }

    /** [tabId]'s page ended with its renderer. */
    fun pageGone(tabId: Int) = pageFailed(tabId, null)

    /** RN _onRetry. */
    fun retry() = updateTab(current.activeTabId) { it.copy(asked = it.url, hasError = false, load = it.load + 1) }

    /**
     * Asked by the platform before every navigation of [tabId]'s web view: true to load it. A hive:// or ecency://
     * link the user tapped goes to the app's link handling (which confirms anything it would sign) and is not loaded.
     */
    fun shouldLoad(tabId: Int, url: String, isMainFrame: Boolean, userGesture: Boolean): Boolean =
        shouldLoad(tabId, url, isMainFrame, userGesture, null)

    /**
     * As above for iOS: a hive:// or ecency:// link that was pressed ([linkActivated]) opens after a tap of the user in
     * this page ([pageTapped]); without one the user is asked whether to open it ([offer]). [assisted]: VoiceOver or
     * Switch Control is on, which press a link without a touch.
     * [sourceHost]: the host of the frame that started the navigation, as the web view reports it
     * (`sourceFrame.securityOrigin`).
     */
    fun shouldLoad(tabId: Int, url: String, isMainFrame: Boolean, linkActivated: Boolean, assisted: Boolean, sourceHost: String?): Boolean {
        val isAppLink = BrowserPolicy.navigation(url, isMainFrame, linkActivated) == BrowserNavigation.APP_LINK
        if (isAppLink && tabId == current.activeTabId && !takesAppLink(tabId, assisted)) {
            offer(tabId, url, sourceHost)
            return false
        }
        return shouldLoad(tabId, url, isMainFrame, linkActivated, sourceHost)
    }

    /** Without a [sourceHost] the page open in the tab names the requester. */
    private fun shouldLoad(tabId: Int, url: String, isMainFrame: Boolean, userGesture: Boolean, sourceHost: String?): Boolean =
        when (BrowserPolicy.navigation(url, isMainFrame, userGesture)) {
            BrowserNavigation.LOAD -> true
            BrowserNavigation.BLOCK -> false
            BrowserNavigation.APP_LINK -> {
                if (tabId == current.activeTabId) open(tabId, url, requester(sourceHost))
                false
            }
        }

    private fun requester(sourceHost: String?): String =
        sourceHost?.takeIf { it.isNotEmpty() } ?: current.activeTab.let { BrowserPolicy.displayHost(it.committedUrl ?: it.url) }

    /** The user pressed [url] in [tabId]'s page: it takes the place of a link that page offered, which may offer another then. */
    private fun open(tabId: Int, url: String, host: String) {
        setState { it.copy(link = null) }
        offered -= tabId
        env.authLinks.handle(url, host)
    }

    /** The tabs whose page offered a link: it offers no other until the user opened one of its links or a page opens in the tab. */
    private val offered = mutableSetOf<Int>()

    /**
     * Asks whether to open [url], a link of this app pressed in [tabId]'s page without a tap: with a keyboard, by voice,
     * or by the page itself some time after the tap. The question stays when the page moves on, as a tapped link's does.
     */
    private fun offer(tabId: Int, url: String, sourceHost: String?) {
        if (tabId in offered || locked || pending != null || current.working || current.link != null || env.questions.isOpen || AuthLinks.parse(url) == null) return
        offered += tabId
        setState { it.copy(link = OfferedLink(env.questions.nextId(), tabId, url, requester(sourceHost))) }
    }

    /** The user opens the offered link [id]: a press of their own, so it goes where a tapped one goes. */
    fun openLink(id: Long) {
        current.link?.takeIf { it.id == id }?.let { open(it.tabId, it.url, it.host) }
    }

    /** The offered link [id] stays closed. */
    fun closeLink(id: Long) = setState { if (it.link?.id == id) it.copy(link = null) else it }

    /** The tab whose page the user tapped last, and when; null once that tap opened an app link or its page went. */
    private var tap: Pair<Int, Long>? = null
    private var lastUntapped: Long? = null

    /** The user tapped the page of [tabId] (iOS; Android's web view itself tells a navigation the user started). */
    fun pageTapped(tabId: Int) {
        tap = tabId to env.security.monotonicMillis()
    }

    /** One tap opens one app link, within [TAP_MILLIS]; an [assisted] one needs no tap, but that long without another try. */
    private fun takesAppLink(tabId: Int, assisted: Boolean): Boolean {
        val now = env.security.monotonicMillis()
        val tapped = tap?.takeIf { it.first == tabId }?.also { tap = null }
        if (tapped != null && now - tapped.second <= TAP_MILLIS) return true
        val before = lastUntapped
        lastUntapped = now
        return assisted && (before == null || now - before > TAP_MILLIS)
    }

    /**
     * The web view of [tabId] opened [url]: its document is the one running now (Android doUpdateVisitedHistory, iOS
     * didCommit). A page of another site ends what the tab's page before it left: its waiting request goes unanswered
     * (the page that asked is gone), and a Peak Vault connect the user refused may be asked again. A page that loads
     * itself again keeps both, so it does not get to ask again and again.
     */
    fun pageCommitted(tabId: Int, url: String?) {
        if (tap?.first == tabId) tap = null
        if (!isPage(url)) return
        offered -= tabId
        val origin = BrowserPolicy.webOrigin(url)
        if (pending?.origin != origin) dropPendingFor(tabId)
        connectRefusals.removeAll { it.first == tabId && it.second != origin }
        updateAddress(tabId) { it.copy(url = url, committedUrl = url) }
    }

    private fun isPage(url: String?) = url != null && BrowserPolicy.navigation(url, isMainFrame = true, userGesture = false) == BrowserNavigation.LOAD

    fun consumeNotice() = setState { it.copy(notice = null) }

    private fun updateTab(id: Int, transform: (BrowserTab) -> BrowserTab) =
        setState { s -> s.copy(tabs = s.tabs.map { if (it.id == id) transform(it) else it }) }

    /** [updateTab] for a change of the address: the URL bar's text follows it unless the user is editing. */
    private fun updateAddress(id: Int, transform: (BrowserTab) -> BrowserTab) {
        updateTab(id, transform)
        if (id == current.activeTabId && !current.urlFocused) setState { it.copy(urlText = it.activeTab.url.orEmpty()) }
    }

    // ---- the bridge (RN useHiveBridgeHandler) ----

    /**
     * A message from [tabId]'s page: [frameOrigin] and [isMainFrame] as the web view reports the frame that posted
     * it. Answers go through [reply], which the platform binds to that frame (and drops when the page changed).
     */
    fun bridgeMessage(tabId: Int, frameOrigin: String, isMainFrame: Boolean, message: String, reply: BridgeReply) {
        if (message.length > MAX_MESSAGE) return
        val parsed = SafeJson.parseOrNull(message) as? JsonObject ?: return
        val name = (parsed["name"] as? JsonPrimitive)?.contentOrNull ?: return
        val tab = current.tabs.firstOrNull { it.id == tabId } ?: return
        val origin = BrowserPolicy.bridgeOrigin(frameOrigin, isMainFrame, tab.url) ?: return
        when (name) {
            "swHandshake_hive" -> reply.send(buildJsonObject { put("kind", "handshake") }.toString())
            "swRequest_hive" -> {
                val requestId = (parsed["request_id"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: return
                val data = parsed["data"] as? JsonObject ?: return
                val type = (data["type"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                val requested = (data["username"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
                val answer = Answerer(Answerer.Kind.KEYCHAIN, requestId, requested.orEmpty(), reply)
                if (!admit(tabId, answer)) return
                val user = env.session.current.username ?: return answer.error(NO_ACCOUNT)
                if (requested != null && requested != user) return answer.error(mismatch(requested, user))
                keychain(tabId, origin, user, type, data, answer)
            }
            "pvRequest" -> {
                val data = parsed["data"] as? JsonObject ?: return
                val resId = (data["resId"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: 0L
                val requested = (data["account"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
                val answer = Answerer(Answerer.Kind.PEAK_VAULT, resId, requested.orEmpty(), reply)
                if (!admit(tabId, answer)) return
                peakVault(tabId, origin, requested, data, answer)
            }
        }
    }

    private val locked: Boolean get() = env.appLock.current.let { if (env.appLock.hasStarted) it.hidesContent else it.isLocked }

    /** Only the active tab, one request at a time, never behind the app lock. */
    private fun admit(tabId: Int, answer: Answerer): Boolean {
        if (locked) {
            answer.error(LOCKED)
            return false
        }
        if (tabId != current.activeTabId) {
            answer.error(NOT_IN_FRONT)
            return false
        }
        if (pending != null || current.working) {
            answer.error(BUSY)
            return false
        }
        return true
    }

    private fun keychain(tabId: Int, origin: String, user: String, type: String, data: JsonObject, answer: Answerer) {
        if (type == "signBuffer") {
            val message = (data["message"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return answer.error("Invalid message.")
            val authority = when ((data["method"] as? JsonPrimitive)?.contentOrNull?.lowercase() ?: "posting") {
                "posting" -> KeyRole.POSTING
                "active" -> KeyRole.ACTIVE
                else -> return answer.error("Only posting and active signatures are supported.")
            }
            return askSignBuffer(tabId, origin, user, message, authority, answer)
        }
        if (type in UNSUPPORTED) return answer.error("Operation \"$type\" is not yet supported in Ecency browser.")
        // the page that asked, before the operations are built: Retry may load it again meanwhile
        val load = loadOf(tabId)
        scope.launch {
            val ops = try {
                val rate = if (type == "delegation" || type == "powerDown") env.walletApi.hivePerMVests() else 0.0
                BridgeOps.build(type, data, user, { rate }, ::requestId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: BridgeRefused) {
                return@launch answer.error(e.message ?: "Failed to build operations for \"$type\".")
            } catch (e: Exception) {
                ErrorReports.quiet(e, "dappBrowser.buildOps")
                return@launch answer.error("Failed to build operations for \"$type\".")
            }
            val details = listOfNotNull(
                (data["display_msg"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() && type == "custom" }?.let { pageSays(origin, it) },
            )
            askBroadcast(tabId, load, origin, user, BridgeLabels.of(type), ops, details, answer)
        }
    }

    private fun peakVault(tabId: Int, origin: String, requested: String?, data: JsonObject, answer: Answerer) {
        val ops = data["operations"] as? JsonArray ?: return answer.error("Malformed Peak Vault payload")
        val keyRole = (data["keyRole"] as? JsonPrimitive)?.contentOrNull
        if (keyRole != null && keyRole !in listOf("posting", "active", "memo")) return answer.error("Invalid keyRole: \"$keyRole\"")
        val single = (ops.singleOrNull() as? JsonArray)?.let { (it.getOrNull(0) as? JsonPrimitive)?.contentOrNull }
        val user = env.session.current.username ?: return answer.error(NO_ACCOUNT)
        if (single == "peakvault-connect") {
            // the account name is shared once the user approved the origin (RN answered it to any page without a
            // word); after a refusal the page may ask again only from a new page load
            if (connectApproved(origin, user)) return answer.success(JsonArray(listOf(JsonPrimitive(user))))
            if (connectRefused(tabId, origin, user)) return answer.error(REJECTED)
            return prompt(PendingRequest(env.questions.nextId(), tabId, origin, user, answer, Work.Connect), loadOf(tabId), connectTitle(BrowserPolicy.host(origin)), emptyList(), null)
        }
        if (requested != null && requested != user) return answer.error(mismatch(requested, user))
        when (single) {
            "peakvault-sign_buffer" -> {
                val message = (((ops[0] as JsonArray).getOrNull(1) as? JsonObject)?.get("message") as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?: return answer.error("Invalid message.")
                if (keyRole == "memo") return answer.error("Memo key operations are not yet supported.")
                return askSignBuffer(tabId, origin, user, message, if (keyRole == "active") KeyRole.ACTIVE else KeyRole.POSTING, answer)
            }
            "peakvault-choose_contact" -> return answer.error("Contact picker is not supported in Ecency browser.")
            "peakvault-decode", "peakvault-encode", "peakvault-encode_with_keys" ->
                return answer.error("Operation \"$single\" is not yet supported in Ecency browser.")
        }
        // every operation is [name, {body}] with the name as JSON text (as the Keychain path builds them); a number or
        // anything else refuses the whole request instead of being dropped or read as text
        if (ops.any { op -> op !is JsonArray || (op.getOrNull(0) as? JsonPrimitive)?.isString != true }) return answer.error("No valid operations found.")
        val standard = JsonArray(ops.filter { !((it as JsonArray)[0] as JsonPrimitive).content.startsWith("peakvault") })
        if (standard.isEmpty()) return answer.error("No valid operations found.")
        if (keyRole == "memo") return answer.error("Memo key operations are not supported for broadcast.")
        if ((data["broadcast"] as? JsonPrimitive)?.contentOrNull != "true") {
            return answer.error("Sign-only mode is not supported in Ecency browser. Please use requestBroadcast instead.")
        }
        // the page's own words never take the sheet's title: they show quoted, as the page's
        val pageTitle = when (val m = data["displayMessage"]) {
            is JsonPrimitive -> m.contentOrNull
            is JsonObject -> (m["title"] as? JsonPrimitive)?.contentOrNull
            else -> null
        }?.takeIf { it.isNotBlank() }?.take(MAX_TITLE)
        askBroadcast(tabId, loadOf(tabId), origin, user, BridgeLabels.of("broadcast"), standard, listOfNotNull(pageTitle?.let { pageSays(origin, it) }), answer)
    }

    /** [user]'s account for a page's request; null once the page was told that there is none, or that it cannot be read now. */
    private suspend fun signer(user: String, answer: Answerer): VaultAccount? {
        val account = try {
            env.accounts.vaultAccount(user)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            answer.error(AppError.from(e, "dappBrowser.signer").message)
            return null
        }
        if (account == null) answer.error(NO_ACCOUNT)
        return account
    }

    /** [load]: the load of [tabId]'s page that asked ([BrowserTab.load]); a request of an earlier one is not shown. */
    private fun askBroadcast(tabId: Int, load: Int?, origin: String, user: String, title: String, ops: JsonArray, details: List<LinkField>, answer: Answerer) {
        // the sheet shows every field whole, so a request too large to show is refused, and the user told
        if (ops.toString().length + details.sumOf { it.value.length } > MAX_SHOWN) {
            setState { it.copy(notice = tooLargeNotice) }
            return answer.error(TOO_LARGE)
        }
        scope.launch {
            val account = signer(user, answer) ?: return@launch
            val signsHere = account.authType?.loginMethod() == LoginMethod.KEY
            BridgeGuards.refusal(ops, signsHere)?.let { return@launch answer.error(it) }
            // signed here: the sheet shows and the app signs the binary form's own JSON, so a field the chain does not
            // know, or an amount the page wrote another way, is never shown other than it is signed (as hive:// links)
            val shown = if (signsHere) {
                try {
                    JsonArray(ops.map { OperationJson.encode(OperationJson.decode(it as? JsonArray ?: JsonArray(emptyList()))) })
                } catch (_: BroadcastException) {
                    return@launch answer.error(BridgeGuards.NOT_SUPPORTED)
                }
            } else {
                ops
            }
            val authority = com.ecency.core.auth.OperationAuthority.required(shown)
            prompt(
                PendingRequest(env.questions.nextId(), tabId, origin, user, answer, Work.Broadcast(shown, authority)),
                load, title, details, shown,
            )
        }
    }

    private fun askSignBuffer(tabId: Int, origin: String, user: String, message: String, authority: KeyRole, answer: Answerer) {
        // JS hands UTF-16; a lone surrogate has no UTF-8 form the page and the app would agree on
        if (hasLoneSurrogate(message)) return answer.error("Invalid message.")
        if (message.length > MAX_MESSAGE_TO_SIGN) return answer.error("Invalid message.")
        // Ecency's own login code, upload token and HiveAuth challenge are signed over this same digest: a page
        // never gets one signed, however it is spaced or ordered
        // Ecency's own messages are refused everywhere but Ecency's own site: there they are its login (a `code`) and
        // Raidstead's sign-in (a `login` with an audience), as RN signed them. The origin is the verified top frame.
        // Only those two shapes, with the posting key as the site asks: a `refresh`, another app's `code` or an Ecency
        // `posting` message stays refused there too.
        val ownLogin = origin == ECENCY_ORIGIN && authority == KeyRole.POSTING && BridgeSignatures.ecencySiteLogin(message)
        if (!ownLogin && BridgeSignatures.reserved(message)) return answer.error(RESERVED_MESSAGE)
        val load = loadOf(tabId)
        scope.launch {
            val account = signer(user, answer) ?: return@launch
            val wif = if (authority == KeyRole.ACTIVE) account.activeKey else account.postingKey
            if (wif.isNullOrEmpty()) return@launch answer.error("${if (authority == KeyRole.ACTIVE) "Active" else "Posting"} key not available.")
            prompt(
                PendingRequest(env.questions.nextId(), tabId, origin, user, answer, Work.SignBuffer(message, authority)),
                load, BridgeLabels.of("signBuffer"), listOf(LinkField(MESSAGE, BridgeDisplay.shown(message))), null,
                // another app's posting or offline message works as a lasting HiveSigner token for that app
                warning = BridgeSignatures.lastingGrantApp(message)?.let { lastingPermission(BridgeDisplay.shown(it)) },
            )
        }
    }

    private fun loadOf(tabId: Int): Int? = current.tabs.firstOrNull { it.id == tabId }?.load

    // a tab whose page failed or ended ([pageGone]) asks nothing: the page that asked is gone, also once Retry or a
    // navigation loaded it again ([load] moved on)
    private fun stillAsking(request: PendingRequest, load: Int?): Boolean =
        pending == null && !current.working && current.link == null && !env.questions.isOpen && request.tabId == current.activeTabId &&
            current.activeTab.takeIf { !it.hasError && it.load == load }?.url?.let(BrowserPolicy::httpsOrigin) == request.origin &&
            env.session.current.username == request.username

    /** [load]: the load of the tab's page that asked ([BrowserTab.load]). */
    private fun prompt(request: PendingRequest, load: Int?, title: String, details: List<LinkField>, ops: JsonArray?, warning: String? = null) {
        // the page may have moved on, or another question come up, while the account was read
        if (!stillAsking(request, load)) return request.answer.error(BUSY)
        pending = request
        val authority = when (val w = request.work) {
            is Work.Broadcast -> w.authority.value.uppercase()
            is Work.SignBuffer -> w.authority.value.uppercase()
            Work.Connect -> CONNECT_AUTHORITY
        }
        val host = BrowserPolicy.host(request.origin)
        val views = ops.orEmpty().mapNotNull { op -> (op as? JsonArray)?.let(::view) }
        // several: how many comes first, and each has its number
        val several = views.size > 1
        setState {
            it.copy(
                prompt = BridgePrompt(
                    id = request.promptId,
                    tabId = request.tabId,
                    title = title,
                    host = host,
                    username = request.username,
                    authority = authority,
                    operations = if (several) views.mapIndexed { i, op -> op.copy(title = BrowserCopy.operationNumber(i + 1, views.size, op.title)) } else views,
                    details = if (several) listOf(LinkField(BrowserCopy.OPERATIONS, LocaleFormat.integer(views.size.toLong()))) + details else details,
                    blacklisted = DappBlacklist.check(host),
                    warning = warning,
                ),
            )
        }
    }

    private fun view(op: JsonArray): BridgeOperationView {
        val name = (op.getOrNull(0) as? JsonPrimitive)?.contentOrNull.orEmpty()
        val body = op.getOrNull(1) as? JsonObject
        return BridgeOperationView(BridgeLabels.operation(name), body.orEmpty().map { (k, v) -> LinkField(k, BridgeDisplay.shown(fieldText(v))) })
    }

    private fun fieldText(v: JsonElement): String = when (v) {
        is JsonPrimitive -> v.contentOrNull ?: "null"
        else -> v.toString()
    }

    /**
     * RN Confirm, given to question [id] ([BridgePrompt.id]): the request is signed (and broadcast) for the account it
     * was shown for. Nothing happens when another one waits by now or its yes does not work yet ([Questions]).
     */
    fun confirm(id: Long) {
        if (id != pending?.promptId || current.working || !env.questions.takesYes(id)) return
        val request = take() ?: return
        setState { it.copy(working = true) }
        scope.launch {
            try {
                if (env.session.current.username != request.username) return@launch request.answer.error(ACCOUNT_CHANGED)
                when (val w = request.work) {
                    is Work.SignBuffer -> signBuffer(request, w)
                    is Work.Broadcast -> broadcast(request, w)
                    Work.Connect -> {
                        rememberConnect(request.origin, request.username)
                        request.answer.success(JsonArray(listOf(JsonPrimitive(request.username))))
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                request.answer.error(AppError.from(e, "dappBrowser.confirm").message.ifEmpty { "Transaction failed." })
            } finally {
                setState { it.copy(working = false) }
            }
        }
    }

    /** RN Cancel or a dismissed sheet, given to question [id]: "User rejected the request." */
    fun reject(id: Long) {
        if (id != pending?.promptId) return
        val request = take() ?: return
        if (request.work == Work.Connect && env.session.current.username == request.username) {
            rememberConnectRefusal(request.tabId, request.origin, request.username)
        }
        request.answer.error(REJECTED)
    }

    private suspend fun signBuffer(request: PendingRequest, w: Work.SignBuffer) {
        // as the sign-in proof for another app: the PIN first when the lock is on
        if (!env.appLock.verifyPin(whenOff = true)) return request.answer.error(REJECTED)
        if (env.session.current.username != request.username) return request.answer.error(ACCOUNT_CHANGED)
        val account = env.accounts.vaultAccount(request.username) ?: return request.answer.error(NO_ACCOUNT)
        val wif = (if (w.authority == KeyRole.ACTIVE) account.activeKey else account.postingKey)?.takeIf { it.isNotEmpty() }
            ?: return request.answer.error("${if (w.authority == KeyRole.ACTIVE) "Active" else "Posting"} key not available.")
        val (signature, publicKey) = withContext(env.dispatchers.io) {
            val key = PrivateKey.fromWif(wif)
            key.sign(BridgeSignatures.digest(w.message)).toHex() to key.publicKey().toString()
        }
        request.answer.success(JsonPrimitive(signature), publicKey = publicKey)
    }

    private suspend fun broadcast(request: PendingRequest, w: Work.Broadcast) {
        val id = env.idempotencyKey()
        val checking = scope.launch {
            env.walletSends.state.first { it.sends[id]?.phase is SendPhase.Checking }
            setState { it.copy(notice = com.ecency.core.api.broadcast.BroadcastException.UNDECIDED_MESSAGE) }
        }
        val result = try {
            env.walletSends.outcomeOf(request.username, w.ops, w.authority, id)
        } finally {
            checking.cancel()
            withContext(NonCancellable + env.dispatchers.main) { env.walletSends.disown(id) }
        }
        when (val phase = result?.phase) {
            // the account left the phone, and its payment may still go in
            null -> request.answer.error(com.ecency.core.api.broadcast.BroadcastException.UNDECIDED_MESSAGE)
            is SendPhase.Done -> request.answer.success(
                buildJsonObject {
                    phase.txId?.let {
                        put("id", it)
                        put("tx_id", it)
                    }
                },
                message = "Transaction broadcast successfully.",
            )
            is SendPhase.Cancelled -> request.answer.error(REJECTED)
            is SendPhase.Unconfirmed -> {
                setState { it.copy(notice = phase.message) }
                request.answer.error(phase.message)
            }
            is SendPhase.Failed -> request.answer.error(phase.error.message.ifEmpty { "Transaction failed." })
            else -> request.answer.error("Transaction failed.")
        }
    }

    /** Text a page wrote for the sheet, labelled as the page's and quoted. */
    private fun pageSays(origin: String, text: String) = LinkField(L.native.dappBrowser.messageFrom(host = BrowserPolicy.host(origin)), "\u201C${BridgeDisplay.shown(text)}\u201D")

    /** A waiting request of [tabId] is dropped: its page is gone, nobody is answered. */
    private fun dropPendingFor(tabId: Int) {
        if (pending?.tabId == tabId) take()
    }

    /** Takes the open question off the screen and hands back the request it was about. */
    private fun take(): PendingRequest? {
        val request = pending ?: return null
        env.questions.gone(request.promptId)
        pending = null
        setState { it.copy(prompt = null) }
        return request
    }

    /** RN: savings withdraw and convert ids are seconds since the epoch plus a random 0..999, as uint32. */
    private fun requestId(): Long = (env.nowMillis() / 1000 + (com.ecency.core.secure.secureRandomBytes(2).let { ((it[0].toInt() and 0xff) shl 8) or (it[1].toInt() and 0xff) } % 1000)) and 0xFFFFFFFFL

    override fun close() {
        // the screen went away: a waiting request is refused, a confirmed one finishes in the app (WalletSends)
        take()?.answer?.error(REJECTED)
        // its tabs come back when Explore opens again in this session (ExploreTabs)
        env.exploreTabs.keep(current, tabsGeneration)
        super.close()
    }

    private fun hasLoneSurrogate(s: String): Boolean {
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c.isHighSurrogate()) {
                if (i + 1 >= s.length || !s[i + 1].isLowSurrogate()) return true
                i += 2
                continue
            }
            if (c.isLowSurrogate()) return true
            i++
        }
        return false
    }

    companion object {
        /** A first tab on [url], or the home tab; after the session's [kept] tabs when there are any (a page opened in Explore joins them). */
        private fun initialState(url: String?, kept: DappBrowserState?): DappBrowserState {
            val start = url?.let(Dapps::normalizeUrl)?.takeIf { BrowserPolicy.navigation(it, true, true) == BrowserNavigation.LOAD }
            if (kept != null && start == null) return kept
            val id = (kept?.tabs?.maxOf { it.id } ?: 0) + 1
            val tab = if (start != null) BrowserTab(id = id, url = start, title = BrowserTab.LOADING_TITLE, load = 1) else BrowserTab(id = id)
            return DappBrowserState(tabs = kept?.tabs.orEmpty() + tab, activeTabId = id, urlText = start.orEmpty())
        }

        /** How long after a tap a page may still open an app link (iOS). */
        const val TAP_MILLIS = 5_000L

        /** Larger messages are ignored (a post body fits many times over). */
        const val MAX_MESSAGE = 2_000_000
        const val MAX_MESSAGE_TO_SIGN = 64_000
        private const val MAX_TITLE = 120

        private val UNSUPPORTED = setOf(
            "signTx", "encode", "decode", "signedCall", "addAccount", "addAccountAuthority", "removeAccountAuthority",
            "addKeyAuthority", "removeKeyAuthority", "createClaimedAccount", "swap",
        )

        const val NO_ACCOUNT = "No account available. Please log in first."
        const val REJECTED = "User rejected the request."
        const val BUSY = "Another request is waiting for your answer."
        const val NOT_IN_FRONT = "The page is not in front."
        const val LOCKED = "Ecency is locked. Unlock it and try again."
        const val ACCOUNT_CHANGED = "The signed-in account changed. Please try again."
        /** native.dapp_browser.lasting_permission: [app] may post, vote and comment as the signer from now on. */
        fun lastingPermission(app: String): String = L.native.dappBrowser.lastingPermission(app = app)

        /** A message shaped like one of Ecency's own signed messages (login code, upload token): never signed here. */
        const val RESERVED_MESSAGE = "This message cannot be signed in Ecency browser."

        /** The one site whose pages may ask for Ecency's own signed messages ([BridgeSignatures.reserved]). */
        const val ECENCY_ORIGIN = "https://ecency.com"

        /** The question before a page learns the account name (Peak Vault connect). */
        fun connectTitle(host: String) = L.native.dappBrowser.connectTitle(host = host)
        val CONNECT_AUTHORITY: String get() = L.native.dappBrowser.connectAuthority
        val MESSAGE: String get() = L.profile.message

        /** Ops JSON plus the page's text: Hive takes 64 KB a transaction, this leaves room for JSON escapes. */
        const val MAX_SHOWN = 128_000
        const val TOO_LARGE = "Request too large to show."
        val tooLargeNotice: String get() = L.native.dappBrowser.tooLarge

        fun blankRun(count: Int) = L.native.dappBrowser.blankRun(count = count)

        fun mismatch(requested: String, user: String) = "Account mismatch: requested \"$requested\" but logged in as \"$user\""
    }
}

/**
 * What the confirm sheet shows of a value the user signs: all of it. A run of blanks that could push the rest out
 * of view (more than [MAX_RUN] blank characters or more than [MAX_BREAKS] line breaks) shows as a counted marker, and
 * every bidi control shows as "[U+202E]" (one alone can reorder what the user reads). An empty value shows as "[none]",
 * such as the proxy of a request that ends the witness proxy (RN signConfirmSheet: "(remove)").
 * Display only: the signed value is never changed.
 */
object BridgeDisplay {
    const val MAX_RUN = 16
    const val MAX_BREAKS = 2

    // blank looking characters that are not whitespace in Kotlin
    private val BLANK_LOOKING = setOf('\u0085', '\u115F', '\u1160', '\u180E', '\u2800', '\u3164', '\uFFA0')
    private val BREAKS = setOf('\n', '\r', '\u000B', '\u000C', '\u0085', '\u2028', '\u2029')

    // embeddings, overrides, isolates and marks
    private val BIDI = setOf(
        '\u202A', '\u202B', '\u202C', '\u202D', '\u202E', '\u2066', '\u2067', '\u2068', '\u2069', '\u200E', '\u200F', '\u061C',
    )

    private fun bidiMarker(c: Char) = "[U+" + c.code.toString(16).uppercase().padStart(4, '0') + "]"

    private fun Char.looksBlank(): Boolean = this !in BIDI && (
        isWhitespace() || category == CharCategory.CONTROL || category == CharCategory.FORMAT || this in BLANK_LOOKING
        )

    fun shown(text: String): String {
        if (text.isEmpty()) return L.native.dappBrowser.noValue
        if (text.none { it.looksBlank() || it in BIDI }) return text
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            if (text[i] in BIDI) {
                out.append(bidiMarker(text[i++]))
                continue
            }
            if (!text[i].looksBlank()) {
                out.append(text[i++])
                continue
            }
            var j = i
            var breaks = 0
            while (j < text.length && text[j].looksBlank()) {
                // \r\n is one break
                if (text[j] in BREAKS && !(text[j] == '\n' && j > i && text[j - 1] == '\r')) breaks++
                j++
            }
            if (j - i > MAX_RUN || breaks > MAX_BREAKS) out.append(DappBrowserModel.blankRun(j - i)) else out.append(text, i, j)
            i = j
        }
        return out.toString()
    }
}

/** The signBuffer digest: sha256 of the message's UTF-8 bytes (the SDK's sha256 of a string). */
object BridgeSignatures {
    fun digest(message: String): ByteArray = com.ecency.core.hive.sha256(message.encodeToByteArray())

    private val lenient = Json { isLenient = true }

    /**
     * True when [message] is a HiveSigner signed message the app must never sign for a page: one for Ecency's own
     * app (`signed_message.app` is `ecency.app`, any type), or a `code` or `refresh` message for any app (HiveSigner
     * trades those for tokens). Other apps' `login`, `posting` and `offline` messages are allowed: HiveSigner style
     * logins on other dApps use them. Parsed leniently, so spacing, key order and escapes do not matter; JSON text
     * inside a JSON string is read too. A duplicate key reads as its last value, as JS `JSON.parse` does. A
     * `signed_message` that is not an object, or an `app` or `type` that is not a string, is refused. Text that does
     * not parse is refused when it names `signed_message` and `ecency.app`, `code` or `refresh`. JSON nested too deep to
     * be read is refused: what it says cannot be told.
     */
    fun reserved(message: String): Boolean = when (val read = read(message)) {
        is Read.Object -> reservedObject(read.obj)
        is Read.Unparsed -> unparsedReserved(read.text)
        Read.TooDeep -> true
        Read.Other -> false
    }

    /**
     * The app named by another app's `posting` or `offline` signed message: HiveSigner takes such a message as a
     * lasting token for that app (it may post, vote and comment as the signer), so the prompt says so. Null for
     * anything else (a `login` message, a reserved message, plain text).
     */
    fun lastingGrantApp(message: String): String? {
        val obj = (read(message) as? Read.Object)?.obj ?: return null
        if (reservedObject(obj)) return null
        val signed = obj[SIGNED_MESSAGE] as? JsonObject ?: return null
        val type = field(signed, "type")?.trim()?.lowercase() ?: return null
        if (type !in LASTING_TYPES) return null
        return field(signed, "app")?.trim()?.takeIf { it.isNotEmpty() }
    }

    /**
     * True only for ecency.com's own sign-ins: its login `code` for `ecency.app` with no audience (web makeHsCode)
     * and Raidstead's `login` for `ecency.app` with an audience (web @ecency/raidstead proof). Nothing else.
     */
    fun ecencySiteLogin(message: String): Boolean {
        val obj = (read(message) as? Read.Object)?.obj ?: return false
        val signed = obj[SIGNED_MESSAGE] as? JsonObject ?: return false
        if (field(signed, "app")?.trim()?.equals(HiveSignerMessages.APP, ignoreCase = true) != true) return false
        val audience = field(signed, "audience")?.trim() ?: return false
        return when (field(signed, "type")?.trim()?.lowercase()) {
            "code" -> audience.isEmpty()
            "login" -> audience.isNotEmpty()
            else -> false
        }
    }

    private sealed interface Read {
        class Object(val obj: JsonObject) : Read
        class Unparsed(val text: String) : Read
        data object TooDeep : Read
        data object Other : Read
    }

    /** The message as JSON, read leniently, JSON text inside a JSON string included. */
    private fun read(message: String): Read {
        var text = message
        repeat(MAX_NESTING) {
            if (SafeJson.depthExceeds(text, SafeJson.MAX_DEPTH)) return Read.TooDeep
            val parsed = runCatching { lenient.parseToJsonElement(text) }.getOrNull() ?: return Read.Unparsed(text)
            when (parsed) {
                is JsonObject -> return Read.Object(parsed)
                is JsonPrimitive -> if (parsed.isString) text = parsed.content else return Read.Other
                else -> return Read.Other
            }
        }
        return Read.Unparsed(text)
    }

    private val LASTING_TYPES = setOf("posting", "offline")

    private fun reservedObject(obj: JsonObject): Boolean {
        val signed = obj[SIGNED_MESSAGE] ?: return false
        if (signed !is JsonObject) return true
        val app = field(signed, "app") ?: return true
        val type = field(signed, "type") ?: return true
        return app.trim().equals(HiveSignerMessages.APP, ignoreCase = true) ||
            type.trim().lowercase() in TOKEN_TYPES
    }

    /** The field as text ("" when absent), or null when it is there but not a string. */
    private fun field(obj: JsonObject, name: String): String? = when (val v = obj[name]) {
        null, JsonNull -> ""
        is JsonPrimitive -> if (v.isString) v.content else null
        else -> null
    }

    private fun unparsedReserved(text: String): Boolean =
        text.contains(SIGNED_MESSAGE, ignoreCase = true) &&
            (text.contains(HiveSignerMessages.APP, ignoreCase = true) || TOKEN_TYPES.any { text.contains(it, ignoreCase = true) })

    private val TOKEN_TYPES = setOf("code", "refresh")
    private const val SIGNED_MESSAGE = "signed_message"
    private const val MAX_NESTING = 4
}
