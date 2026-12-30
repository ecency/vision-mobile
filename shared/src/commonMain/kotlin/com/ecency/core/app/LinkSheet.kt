package com.ecency.core.app

import com.ecency.core.l10n.L
import com.ecency.core.render.blocks.SafeTarget
import com.ecency.core.render.url.WebUrl

/**
 * RN postInteractionHandler's link sheet for external links in post bodies (title "Link"): Copy, Open in Explore (with
 * its warning first), Open in System browser, Cancel. "Open in Explore" is offered only once the dApp browser can open
 * a URL ([exploreScreen] is a real screen, not the "coming soon" one).
 */
object LinkSheet {
    val TITLE: String get() = L.post.link // post.link
    val COPY: String get() = L.post.linkCopy // post.link_copy
    val OPEN_EXPLORE: String get() = L.post.linkOpenExplore // post.link_open_explore
    val OPEN_SYSTEM: String get() = L.post.linkOpenSystem // post.link_open_system
    val CANCEL: String get() = L.alert.cancel // alert.cancel
    val CONTINUE: String get() = L.alert.continue_ // alert.continue
    val COPIED: String get() = L.alert.copied // alert.copied
    val EXPLORE_WARNING_TITLE: String get() = L.post.linkExploreWarningTitle // post.link_explore_warning_title

    /**
     * The URL as the sheet prints it. A host with non-ASCII letters (a look-alike of a known name) gets its ASCII
     * (punycode) form on a line below, so the real address is visible.
     */
    fun display(url: String): String {
        val authority = url.substringAfter("://", "").substringBefore('/').substringBefore('?').substringBefore('#')
        if (authority.all { it.code < 128 }) return url
        val host = WebUrl.parse(url)?.hostname?.takeIf { it.isNotEmpty() } ?: return url
        return "$url\n$host"
    }

    /** The choice that hands [url] to the system: no browser takes a mail or phone link (RN calls it one all the same). */
    fun openSystem(url: String): String = if (isWeb(url)) OPEN_SYSTEM else L.native.settings.open

    /** A web page's address, not a mail or phone link. */
    fun isWeb(url: String): Boolean = SafeTarget.httpUrl(url) != null

    /** post.link_explore_warning_desc, then a blank line and the raw URL (RN's dash written as a full stop). */
    fun exploreWarning(url: String) =
        L.native.linkSheet.theExploreBrowserCan(url = url)

    /** The dApp browser for [url] when it is built and the link is a web page; null hides "Open in Explore". */
    fun exploreScreen(url: String): AppScreen? = exploreScreen(url) { AppScreen.of(RouteName.DAPP_BROWSER, it) }

    /** [exploreScreen] over a [resolve] of the dApp browser route (tests stand in for the built browser). */
    internal fun exploreScreen(url: String, resolve: (String) -> AppScreen): AppScreen? {
        if (!(url.startsWith("https://") || url.startsWith("http://"))) return null
        return resolve(url).takeIf { it !is AppScreen.Pending && it != AppScreen.Explore }
    }
}
