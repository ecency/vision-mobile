import UIKit

/// A window of the app's own over its content (the lock, the signing and link questions, toasts), in the scene the app
/// shows in. iOS may take that scene from an app that keeps running in the background and give it a new one when it is
/// opened again (README "App lock"): the window goes with the old scene and is made again in the new one, around the
/// same content, so a page or a question that was open in it goes on.
@MainActor
final class OverlayWindow<Window: UIWindow> {
    enum Event {
        /// A new window stands in the app's scene, still hidden.
        case placed
        /// The app's scene, as UIKit reports it.
        case deactivated, background, activated
        /// The scene is gone, and the window with it, until the app has another one.
        case gone
    }

    private(set) var window: Window?
    /// The in-app theme choice over the system's, also for the next window.
    var style = UIUserInterfaceStyle.unspecified { didSet { window?.overrideUserInterfaceStyle = style } }
    var onEvent: (Event) -> Void = { _ in }

    private let content: UIViewController
    private let level: UIWindow.Level
    private let identifier: String
    private let make: (UIWindowScene) -> Window
    private weak var scene: UIWindowScene?
    private var observers: [NSObjectProtocol] = []

    init(content: UIViewController, level: UIWindow.Level, identifier: String, make: @escaping (UIWindowScene) -> Window) {
        self.content = content
        self.level = level
        self.identifier = identifier
        self.make = make
    }

    deinit { observers.forEach(NotificationCenter.default.removeObserver) }

    /// Puts the window into [scene], or into the app's own while it has none.
    func attach(to scene: UIWindowScene? = nil) {
        guard let scene = scene ?? (window?.windowScene == nil ? Self.appScene() : nil), scene !== window?.windowScene else { return }
        if observers.isEmpty { observe() }
        removeWindow()
        let window = make(scene)
        window.windowLevel = level
        window.backgroundColor = .clear
        window.overrideUserInterfaceStyle = style
        window.accessibilityIdentifier = identifier
        window.rootViewController = content
        self.window = window
        self.scene = scene
        onEvent(.placed)
    }

    /// [scene] is about to show. It may come before the old one goes: a window that is not in front moves there first,
    /// so nothing of the app shows uncovered.
    func entersForeground(_ scene: UIWindowScene) {
        if window?.windowScene?.activationState != .foregroundActive { attach(to: scene) }
    }

    /// [scene] is in front: the window belongs there, whichever scene it was made in.
    func activated(_ scene: UIWindowScene) {
        attach(to: scene)
        onEvent(.activated)
    }

    func disconnected(_ scene: UIWindowScene) {
        guard scene === self.scene else { return }
        removeWindow()
        onEvent(.gone)
        // the one going may still be listed
        guard let other = Self.appScene(besides: scene) else { return }
        attach(to: other)
        // in front already: it does not say so again
        if other.activationState == .foregroundActive { onEvent(.activated) }
    }

    private func removeWindow() {
        window?.isHidden = true
        // the content has one window at a time
        window?.rootViewController = nil
        window = nil
        scene = nil
    }

    private func observe() {
        func on(_ name: Notification.Name, _ act: @escaping @MainActor (OverlayWindow, UIWindowScene) -> Void) {
            observers.append(NotificationCenter.default.addObserver(forName: name, object: nil, queue: .main) { [weak self] note in
                MainActor.assumeIsolated {
                    guard let self, let scene = note.object as? UIWindowScene, scene.session.role == .windowApplication else { return }
                    act(self, scene)
                }
            })
        }
        on(UIScene.willDeactivateNotification) { if $1 === $0.scene { $0.onEvent(.deactivated) } }
        on(UIScene.didEnterBackgroundNotification) { if $1 === $0.scene { $0.onEvent(.background) } }
        on(UIScene.willEnterForegroundNotification) { $0.entersForeground($1) }
        on(UIScene.didActivateNotification) { $0.activated($1) }
        on(UIScene.didDisconnectNotification) { $0.disconnected($1) }
    }

    /// The scene in front, else any the app has.
    private static func appScene(besides gone: UIWindowScene? = nil) -> UIWindowScene? {
        let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
            .filter { $0.session.role == .windowApplication && $0 !== gone }
        return scenes.first { $0.activationState == .foregroundActive } ?? scenes.first { $0.activationState == .foregroundInactive } ?? scenes.first
    }
}
