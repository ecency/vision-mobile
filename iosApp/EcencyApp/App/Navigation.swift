import EcencyCore
import Foundation

/// A screen on the navigation stack.
enum Destination: Hashable {
    case post(author: String, permlink: String)
    /// An account's blog feed.
    case profile(author: String)
    /// A ranked tag or community feed.
    case feed(tag: String, sort: String, title: String)
    /// Debug menu: the renderer demo post.
    case rendererDemo
}

/// What the UI does for a tap, decided from the shared `LinkRouter` result. Pure, so it is unit tested.
enum NavDecision: Equatable {
    case push(Destination)
    /// A screen an Ecency page link stands for (a year recap: the profile on its Recap tab, #3811).
    case entry(NavEntry)
    /// SFSafariViewController; http and https only.
    case browser(URL)
    /// The video sheet, restricted to this embed URL's host, and the thumbnail that tells how tall the video is.
    case video(URL, String?)
    /// A hive:// or ecency:// link for the auth link model, which asks before it signs or shares anything.
    case appLink(String)
    /// A mailto: or tel: link: the link sheet shows it, then the system opens it.
    case contact(URL)
    /// An alert with this message.
    case unsupported(String)
    /// Nothing to open (an in-page jump outside the post screen).
    case nothing

    static func from(_ route: Route) -> NavDecision {
        switch route {
        case let r as RoutePost:
            return .push(.post(author: r.author, permlink: r.permlink))
        case let r as RouteProfile:
            return .push(.profile(author: r.author))
        case let r as RouteScreen:
            return NavEntry.companion.from(route: r).map { .entry($0) } ?? .unsupported(LinkCopy.shared.UNSUPPORTED_VERSION)
        case let r as RouteFeed:
            guard let ranked = r.source as? FeedSourceRanked else { return .unsupported(L.Native.Ios.Navigation.feedUnavailable) }
            return .push(.feed(tag: ranked.tag, sort: ranked.sort.apiValue, title: r.title))
        case let r as RouteExternalBrowser:
            guard let url = webURL(r.url) else { return .unsupported(L.Native.Ios.Navigation.linkCannotOpen) }
            return .browser(url)
        case let r as RouteVideoPlayer:
            guard let url = URL(string: r.embedUrl), url.scheme?.lowercased() == "https", url.host?.isEmpty == false else {
                return .unsupported(L.Native.Ios.Navigation.videoCannotPlay)
            }
            return .video(url, r.thumbnail)
        case let r as RouteAppLink:
            return .appLink(r.uri)
        case let r as RouteContact:
            guard let url = URL(string: r.uri) else { return .unsupported(L.Native.Ios.Navigation.linkCannotOpen) }
            return .contact(url)
        case is RouteUnsupported:
            return .unsupported(LinkCopy.shared.UNSUPPORTED_VERSION)
        case is RouteInPage:
            // an #id jump: the post screen scrolls before routing; anywhere else it does nothing
            return .nothing
        default:
            return .unsupported(LinkCopy.shared.UNSUPPORTED_VERSION)
        }
    }

    static func from(_ target: LinkTarget) -> NavDecision { from(LinkRouter.shared.route(target: target)) }

    /// http(s) with a host, else nil. The shared router already checked; this is defence in depth.
    static func webURL(_ string: String) -> URL? {
        guard let url = URL(string: string), let scheme = url.scheme?.lowercased(),
              scheme == "http" || scheme == "https", url.host?.isEmpty == false else { return nil }
        return url
    }
}

/// Which navigations the video sheet's web view may perform: the shared rule both apps use
/// (`SafeTarget.playerNavigationAllowed`): https on the embed's host (with or without `www.`, so youtube.com/embed
/// redirecting to www.youtube.com still plays), a video file on its own file only, no userinfo or backslash, plus the
/// `about:blank` / `about:srcdoc` frames the players create. Everything else is cancelled.
enum VideoEmbedPolicy {
    static func allows(_ url: URL?, embed: URL) -> Bool {
        guard let url else { return false }
        return SafeTarget.shared.playerNavigationAllowed(url: url.absoluteString, embedUrl: embed.absoluteString)
    }

    /// A navigation request: [allows] for its URL, and a video file's page (no script) may not send anything but a
    /// GET (a form POST from whatever that file URL serves is refused, wherever it goes).
    static func allows(_ request: URLRequest, embed: URL) -> Bool {
        if !allowsScript(embed: embed), (request.httpMethod ?? "GET").uppercased() != "GET" { return false }
        return allows(request.url, embed: embed)
    }

    /// Players need page script; a video file the post links directly plays without it.
    static func allowsScript(embed: URL) -> Bool { SafeTarget.shared.playerAllowsScript(embedUrl: embed.absoluteString) }
}

extension Destination {
    /// Feed source for `.profile` and `.feed`; nil for a post.
    var feedSource: FeedSource? {
        switch self {
        case .post, .rendererDemo: return nil
        case let .profile(author): return LinkRouter.shared.profileFeed(author: author)
        case let .feed(tag, sort, _):
            let ranked = RankedSort.entries.first { $0.apiValue == sort } ?? RankedSort.trending
            return FeedSourceRanked(sort: ranked, tag: tag)
        }
    }

    var title: String {
        switch self {
        case let .post(author, _): return "@\(author)"
        case let .profile(author): return "@\(author)"
        case let .feed(_, _, title): return title
        case .rendererDemo: return "Renderer demo"
        }
    }
}

extension Destination {
    /// The shared screen for this destination; nil for the debug renderer demo.
    var screen: AppScreen? {
        switch self {
        case let .post(author, permlink): return AppScreenPost(author: author, permlink: permlink)
        case let .profile(author): return AppScreenProfile(author: author)
        // a tag feed is the tag screen, a community's the community page
        case let .feed(_, _, title): return feedSource.map { NavEntry.companion.feedScreen(source: $0, title: title) }
        case .rendererDemo: return nil
        }
    }
}
