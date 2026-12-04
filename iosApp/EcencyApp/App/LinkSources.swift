import UIKit

/// Which app opened each link (#3641). SwiftUI's `onOpenURL` hands over the URL only; the scene's URL contexts carry
/// `sourceApplication`, which iOS fills in for apps of the same developer team (Waves) and leaves empty otherwise.
/// [LinkSceneDelegate] records it here as the URL arrives, and the app's link handler takes it when it handles the
/// same URL ([take], once).
@MainActor
enum LinkSources {
    private static var byURL: [String: String] = [:]

    static func record(_ contexts: Set<UIOpenURLContext>) {
        for context in contexts {
            if let source = context.options.sourceApplication { byURL[context.url.absoluteString] = source }
        }
    }

    /// The app that opened [url], if iOS said; forgotten once read.
    static func take(_ url: URL) -> String? { byURL.removeValue(forKey: url.absoluteString) }
}

/// Records the opening app of every URL the scene receives (cold start and while running); SwiftUI still delivers
/// the URL itself to `onOpenURL`.
final class LinkSceneDelegate: NSObject, UIWindowSceneDelegate {
    func scene(_ scene: UIScene, willConnectTo session: UISceneSession, options connectionOptions: UIScene.ConnectionOptions) {
        MainActor.assumeIsolated { LinkSources.record(connectionOptions.urlContexts) }
    }

    func scene(_ scene: UIScene, openURLContexts URLContexts: Set<UIOpenURLContext>) {
        MainActor.assumeIsolated { LinkSources.record(URLContexts) }
    }
}
