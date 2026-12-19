import EcencyCore
import UIKit
import UserNotifications
#if canImport(FirebaseMessaging)
import FirebaseCore
import FirebaseMessaging
#endif

/// Push for iOS, as the RN app does it: APNs through Firebase Cloud Messaging, so the Ecency backend gets an FCM
/// token (system `fcm-ios`).
///
/// Firebase is only part of builds that were given a `GoogleService-Info.plist` (see README, "Notifications and
/// push"): without it the Firebase package is not linked, `canImport` is false and push is inactive. On the
/// simulator push is inactive too, as in RN (no APNs token there).
/// Version topic calls (#3815): the shared model waits for each (at most 20 s) before it asks the next. A call whose
/// permission read answers after a newer call began is stale: it never reaches Firebase, so it cannot undo the newer one.
struct TopicCallGate {
    private(set) var latest = 0

    mutating func begin() -> Int {
        latest += 1
        return latest
    }

    func isCurrent(_ call: Int) -> Bool { call == latest }
}

final class IOSPushPlatform: NSObject, PushPlatform {
    /// Main thread only.
    private var topicGate = TopicCallGate()

    var system: String { "fcm-ios" }

    var isConfigured: Bool { PushBridge.firebaseReady }

    func permission(request: Bool, done: @escaping (KotlinBoolean) -> Void) {
        let center = UNUserNotificationCenter.current()
        center.getNotificationSettings { settings in
            switch settings.authorizationStatus {
            case .authorized, .provisional, .ephemeral:
                Self.finish(true, done)
            case .notDetermined where request:
                center.requestAuthorization(options: [.alert, .badge, .sound]) { granted, _ in Self.finish(granted, done) }
            default:
                Self.finish(false, done)
            }
        }
    }

    private static func finish(_ granted: Bool, _ done: @escaping (KotlinBoolean) -> Void) {
        DispatchQueue.main.async {
            if granted {
                // Firebase's own start-up token is off (FirebaseMessagingAutoInitEnabled = NO in the push include), so no
                // token exists before the user allowed notifications. Allowed, now or earlier: turn it on (Firebase
                // remembers the switch). APNs hands its token to the app delegate, which gives it to Firebase.
                #if canImport(FirebaseMessaging)
                if PushBridge.firebaseReady, !Messaging.messaging().isAutoInitEnabled { Messaging.messaging().isAutoInitEnabled = true }
                #endif
                PushBridge.apns.registering()
                UIApplication.shared.registerForRemoteNotifications()
            }
            done(KotlinBoolean(bool: granted))
        }
    }

    func token(done: @escaping (String?) -> Void) {
        #if canImport(FirebaseMessaging)
        guard isConfigured else { return done(nil) }
        // never before consent: asking Firebase for a token mints one
        UNUserNotificationCenter.current().getNotificationSettings { settings in
            switch settings.authorizationStatus {
            case .authorized, .provisional, .ephemeral:
                // Firebase refuses a token until Apple's push token of this launch is set ("APNS device token not set
                // before retrieving FCM Token"): asked too early, push looked unsupported and nothing registered
                DispatchQueue.main.async {
                    Self.tokenAfterApns(PushBridge.apns, timeout: Self.apnsWait, fetch: { got in
                        Messaging.messaging().token { token, _ in DispatchQueue.main.async { got(token) } }
                    }, done: done)
                }
            default:
                DispatchQueue.main.async { done(nil) }
            }
        }
        #else
        done(nil)
        #endif
    }

    /** How long a token request waits for Apple's push token (the shared model gives the request 20 s). */
    static let apnsWait: TimeInterval = 10

    /// Firebase's token once Apple's token of the launch is here; none when Apple's registration failed or the wait
    /// ran out. Firebase can mint a token without Apple's, but it cannot deliver through APNs: counting it would hide
    /// the notice and the websocket fallback. Apple's token arriving later registers again (the app delegate).
    static func tokenAfterApns(_ gate: APNsTokenGate, timeout: TimeInterval, fetch: @escaping (@escaping (String?) -> Void) -> Void,
                               done: @escaping (String?) -> Void) {
        gate.wait(timeout: timeout) { ready in
            guard ready else { return done(nil) }
            fetch(done)
        }
    }

    func deleteToken(done: @escaping (KotlinBoolean) -> Void) {
        #if canImport(FirebaseMessaging)
        guard isConfigured else { return done(false) }
        Messaging.messaging().deleteToken { error in DispatchQueue.main.async { done(KotlinBoolean(bool: error == nil)) } }
        #else
        done(false)
        #endif
    }

    /// Version topics (#3815): only while notifications are allowed, read again for each call (they may have been
    /// revoked during a sync, and a topic call without a token would make Firebase mint one).
    func subscribe(topic: String, done: @escaping (KotlinBoolean) -> Void) {
        #if canImport(FirebaseMessaging)
        whenAllowed(done) { finish in Messaging.messaging().subscribe(toTopic: topic) { finish($0 == nil) } }
        #else
        done(false)
        #endif
    }

    func unsubscribe(topic: String, done: @escaping (KotlinBoolean) -> Void) {
        #if canImport(FirebaseMessaging)
        whenAllowed(done) { finish in Messaging.messaging().unsubscribe(fromTopic: topic) { finish($0 == nil) } }
        #else
        done(false)
        #endif
    }

    #if canImport(FirebaseMessaging)
    private func whenAllowed(_ done: @escaping (KotlinBoolean) -> Void, call: @escaping (@escaping (Bool) -> Void) -> Void) {
        guard isConfigured else { return done(false) }
        runTopicCall(readPermission: Self.notificationsAllowed, call: call, done: done)
    }
    #endif

    /// One topic call: only while notifications are allowed, and only while no newer call began (the shared model asks
    /// the next one once this one timed out), so a late permission answer never lets a stale call reach Firebase. Main
    /// thread; [call] runs on the main thread.
    func runTopicCall(readPermission: @escaping (@escaping (Bool) -> Void) -> Void, call: @escaping (@escaping (Bool) -> Void) -> Void,
                      done: @escaping (KotlinBoolean) -> Void) {
        let id = topicGate.begin()
        let finish: (Bool) -> Void = { ok in DispatchQueue.main.async { done(KotlinBoolean(bool: ok)) } }
        readPermission { allowed in
            guard allowed else { return finish(false) }
            // Messaging on the main thread, as token() does; a call a newer one replaced stops here
            DispatchQueue.main.async { [weak self] in
                guard let self, self.topicGate.isCurrent(id) else { return finish(false) }
                call(finish)
            }
        }
    }

    /// Whether notifications are allowed now (any queue).
    static func notificationsAllowed(_ done: @escaping (Bool) -> Void) {
        UNUserNotificationCenter.current().getNotificationSettings { settings in
            done([.authorized, .provisional, .ephemeral].contains(settings.authorizationStatus))
        }
    }

    func clearDelivered() {
        let center = UNUserNotificationCenter.current()
        center.removeAllDeliveredNotifications()
        center.setBadgeCount(0) { _ in }
    }
}

/// Apple's push token of this launch, which Firebase needs before it hands out its own token. Token requests wait
/// here until it arrived, its registration failed, or the wait timed out. Main thread only.
final class APNsTokenGate {
    enum State { case waiting, ready, failed }
    private(set) var state: State = .waiting
    private var waiters: [(Bool) -> Void] = []
    private var token: Data?
    /// A request ended without Apple's token (failed or timed out): its arrival must register again.
    private var answeredWithout = false

    /// [done] once: true when Apple's token is here, false when its registration failed or after [timeout].
    func wait(timeout: TimeInterval, _ done: @escaping (Bool) -> Void) {
        switch state {
        case .ready: return done(true)
        case .failed:
            answeredWithout = true
            return done(false)
        case .waiting: break
        }
        var finished = false
        let once: (Bool) -> Void = { [weak self] ok in
            guard !finished else { return }
            finished = true
            if !ok { self?.answeredWithout = true }
            done(ok)
        }
        waiters.append(once)
        DispatchQueue.main.asyncAfter(deadline: .now() + timeout) { once(false) }
    }

    /// Apple is asked again (each launch, after permission): a failure earlier is not the answer any more.
    func registering() {
        if state == .failed { state = .waiting }
    }

    /// Apple's token arrived. True when the accounts must register again: a request ended without it (that check
    /// found no token), or the token changed. Not for the same token: Apple answers every
    /// `registerForRemoteNotifications` (each registration's permission check asks) with it, and registering on each
    /// answer would loop. Not for the first token when nothing missed it: the waiting requests get it and register.
    @discardableResult
    func received(_ token: Data) -> Bool {
        let again = answeredWithout || (self.token != nil && token != self.token)
        answeredWithout = false
        self.token = token
        state = .ready
        flush(true)
        return again
    }

    func failed() {
        if state != .ready { state = .failed }
        flush(false)
    }

    private func flush(_ ok: Bool) {
        let all = waiters
        waiters = []
        all.forEach { $0(ok) }
    }
}

/// Between the app delegate (system callbacks) and the shared push model. Main thread only.
enum PushBridge {
    /// Apple's push token of this launch (token requests wait for it).
    static let apns = APNsTokenGate()

    /// Firebase was configured for this process (a plist in the bundle, a real device).
    private(set) static var firebaseReady = false
    private static weak var env: AppEnvironment?
    /// A tap delivered before the environment existed.
    private static var pendingOpen: [String: String]?

    private static let keys = ["id", "type", "source", "target", "permlink1", "permlink2", "permlink3", "amount", "tag"]

    /// The Ecency fields of a notification's `userInfo`, as strings; nothing else is read from it. Every value
    /// is validated again by the shared routing before it can become a destination.
    static func data(_ userInfo: [AnyHashable: Any]) -> [String: String]? {
        guard let type = userInfo["type"] as? String, !type.isEmpty else { return nil }
        var data = ["type": type]
        for key in keys where key != "type" {
            if let value = userInfo[key] as? String { data[key] = value }
        }
        return data
    }

    static func attach(_ env: AppEnvironment) {
        self.env = env
        if let data = pendingOpen {
            pendingOpen = nil
            env.push.opened(data: data)
        }
    }

    /// The user tapped a system notification.
    static func opened(_ userInfo: [AnyHashable: Any]) {
        guard let data = data(userInfo) else { return }
        if let env { env.push.opened(data: data) } else { pendingOpen = data }
    }

    /// A push arrived while the app is in front. One without an Ecency `type` (a Firebase console message, #3815)
    /// goes on with no data: the shared model shows its own text as a broadcast.
    static func received(_ userInfo: [AnyHashable: Any], title: String?, body: String?) {
        env?.push.received(data: data(userInfo) ?? [:], title: title, body: body)
    }

    static func tokenRefreshed() { env?.push.onTokenRefreshed() }

    static func configureFirebase() {
        #if canImport(FirebaseMessaging) && !targetEnvironment(simulator)
        guard !firebaseReady, Bundle.main.path(forResource: "GoogleService-Info", ofType: "plist") != nil else { return }
        FirebaseApp.configure()
        firebaseReady = true
        #endif
    }
}

/// System callbacks SwiftUI's App has no hooks for: the APNs token, tapped notifications and pushes in front.
final class PushAppDelegate: NSObject, UIApplicationDelegate, UNUserNotificationCenterDelegate {
    func application(_ application: UIApplication, didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]? = nil) -> Bool {
        // the unit test host stays idle: no Firebase, no notification delegate
        guard !UnitTestHost.isActive else { return true }
        PushBridge.configureFirebase()
        UNUserNotificationCenter.current().delegate = self
        #if canImport(FirebaseMessaging)
        if PushBridge.firebaseReady { Messaging.messaging().delegate = self }
        #endif
        return true
    }

    /// The scene's delegate records which app opened a link ([LinkSceneDelegate], #3641); SwiftUI keeps its own.
    func application(_ application: UIApplication, configurationForConnecting connectingSceneSession: UISceneSession, options: UIScene.ConnectionOptions) -> UISceneConfiguration {
        let configuration = UISceneConfiguration(name: nil, sessionRole: connectingSceneSession.role)
        if connectingSceneSession.role == .windowApplication { configuration.delegateClass = LinkSceneDelegate.self }
        return configuration
    }

    /// Portrait on phone-sized displays, any orientation on large ones (OrientationPolicy, README "iPhone Duo").
    func application(_ application: UIApplication, supportedInterfaceOrientationsFor window: UIWindow?) -> UIInterfaceOrientationMask {
        OrientationPolicy.mask(screen: window?.windowScene?.screen.bounds.size)
    }

    func application(_ application: UIApplication, didRegisterForRemoteNotificationsWithDeviceToken deviceToken: Data) {
        #if canImport(FirebaseMessaging)
        if PushBridge.firebaseReady { Messaging.messaging().apnsToken = deviceToken }
        #endif
        // a check that ended without Apple's token (and found none) registers now, as does a changed token; Firebase
        // calls back only for a new token of its own. Never for the same answer: each registration asks Apple again
        if PushBridge.apns.received(deviceToken) { PushBridge.tokenRefreshed() }
    }

    func application(_ application: UIApplication, didFailToRegisterForRemoteNotificationsWithError error: Error) {
        PushBridge.apns.failed()
    }

    /// In front: no system banner (the app shows its own, as RN), the shared model decides what to do.
    func userNotificationCenter(_ center: UNUserNotificationCenter, willPresent notification: UNNotification,
                                withCompletionHandler completionHandler: @escaping (UNNotificationPresentationOptions) -> Void) {
        let content = notification.request.content
        DispatchQueue.main.async { PushBridge.received(content.userInfo, title: content.title, body: content.body) }
        completionHandler([])
    }

    func userNotificationCenter(_ center: UNUserNotificationCenter, didReceive response: UNNotificationResponse,
                                withCompletionHandler completionHandler: @escaping () -> Void) {
        let userInfo = response.notification.request.content.userInfo
        DispatchQueue.main.async { PushBridge.opened(userInfo) }
        completionHandler()
    }
}

#if canImport(FirebaseMessaging)
extension PushAppDelegate: MessagingDelegate {
    func messaging(_ messaging: Messaging, didReceiveRegistrationToken fcmToken: String?) {
        DispatchQueue.main.async { PushBridge.tokenRefreshed() }
    }
}
#endif
