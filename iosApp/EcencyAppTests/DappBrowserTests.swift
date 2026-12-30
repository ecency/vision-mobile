import EcencyCore
import Network
import SwiftUI
import WebKit
import XCTest
@testable import EcencyApp

/// The browser's web views and the shared model together, on the offline demo page.
@MainActor
final class DappBrowserTests: XCTestCase {
    private var store: KeychainSecureStore!
    private var env: AppEnvironment!
    private var window: UIWindow!
    private var model: DappBrowserModel!
    private var views: DappWebViews!
    /// Takes connections on this device and never answers: a navigation there stays on its way.
    private var silent: NWListener!

    override func setUp() async throws {
        store = KeychainSecureStore(service: "app.esteem.mobile.ios.tests.browser")
        try store.wipe()
        env = AppEnvironment(
            api: try EcencyApi(nodes: ["https://fake-hive.invalid"], transport: FakeHiveTransport()),
            vault: KeyVaultAsync(vault: KeyVault(store: store)),
            renderer: PostBodyRendererCompanion.shared.`default`(proxyBase: ImageProxy.companion.DEFAULT_BASE),
            dispatchers: AppDispatchers.companion.platform(),
            proxyBase: ImageProxy.companion.DEFAULT_BASE,
            debugKeyImport: true,
            nowMillis: { KotlinLong(value: Int64(Date().timeIntervalSince1970 * 1000)) },
            security: SecurityConfig(pinIterations: 16, lockTimeoutMillis: 60_000, monotonicMillis: SecurityConfig.companion.DEFAULT.monotonicMillis),
            legacy: nil,
            auth: DemoAuthServices.shared.create(nowMillis: { KotlinLong(value: Int64(Date().timeIntervalSince1970 * 1000)) }, waitMillis: 60_000)
        )
        silent = try NWListener(using: .tcp, on: .any)
        silent.newConnectionHandler = { $0.start(queue: .main) }
        silent.start(queue: .main)
        await waitUntil { (self.silent.port?.rawValue ?? 0) != 0 }
        window = UIWindow(frame: CGRect(x: 0, y: 0, width: 390, height: 700))
        DappWebViews.demo = true
        model = env.dappBrowserModel(url: DemoDapp.shared.URL)
        views = DappWebViews(model: model)
    }

    override func tearDown() async throws {
        DappWebViews.demo = false
        views.closeAll()
        model.close()
        silent.cancel()
        window = nil
        try store.wipe()
    }

    private func waitUntil(_ condition: () -> Bool) async {
        for _ in 0..<200 where !condition() { try? await Task.sleep(nanoseconds: 50_000_000) }
    }

    /// The active tab's web view on screen, with what the model asked for loaded, as the screen does it.
    private func show() async -> WKWebView {
        let web = views.view(for: model.current.activeTab)
        window.addSubview(web)
        views.loadIfAsked(model.current.activeTab)
        await waitUntil { web.title == "Demo dApp" }
        return web
    }

    func testTheAddressNamesTheOpenPageWhileAnotherIsOnItsWay() async throws {
        let web = await show()
        XCTAssertEqual(model.current.displayUrl, "dapp.example")
        let other = "https://localhost:\(try XCTUnwrap(silent.port).rawValue)"
        // the page starts to leave: WebKit already names the other address, the browser does not
        _ = try await web.evaluateJavaScript("location.href = '\(other)/a'; 1")
        await waitUntil { web.url?.host == "localhost" }
        XCTAssertEqual(web.url?.host, "localhost")
        XCTAssertEqual(model.current.displayUrl, "dapp.example")
        // the user asks for an address: it shows while it loads
        model.navigate(input: "\(other)/typed")
        views.loadIfAsked(model.current.activeTab)
        XCTAssertEqual(model.current.displayUrl, "localhost")
        XCTAssertEqual(web.url?.path, "/typed")
        // the open page starts a navigation of its own instead, so that load is over: the page still open shows again
        _ = try await web.evaluateJavaScript("location.href = '\(other)/b'; 1")
        await waitUntil { self.model.current.displayUrl == "dapp.example" }
        XCTAssertEqual(model.current.displayUrl, "dapp.example")
        XCTAssertEqual(model.current.activeTab.url, DemoDapp.shared.URL)
    }

    /// A tap in the page opens the app's links.
    func testAnAppLinkInAPageNeedsATapOfTheUser() async throws {
        _ = try await env.session.loginWithKey(username: "spike-alice", secret: FakeHiveTransport.password)
        let web = await show()
        XCTAssertEqual(web.gestureRecognizers?.filter { ($0 as? UITapGestureRecognizer)?.delegate === views }.count, 1, "the app listens for taps")
        let press = "document.getElementById('link').click(); 1"
        _ = try await web.evaluateJavaScript(press)
        try await Task.sleep(nanoseconds: 700_000_000)
        XCTAssertNil(env.authLinks.current.prompt)
        model.pageTapped(tabId: model.current.activeTabId)
        _ = try await web.evaluateJavaScript(press)
        await waitUntil { env.authLinks.current.prompt != nil }
        XCTAssertEqual((env.authLinks.current.prompt as? LinkPromptSignConfirm)?.requester, "the page dapp.example")
    }

    /// Confirm stays in view below a request longer than its sheet, so it waits until the end of that was in view too.
    func testConfirmWaitsUntilTheWholeRequestWasInView() async throws {
        let questions = env.questions
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        window.frame = CGRect(x: 0, y: 0, width: 390, height: 700)
        defer { window.isHidden = true }
        let vote = BridgeOperationView(title: "Vote", fields: (1...5).map { LinkField(name: "field \($0)", value: "value") })
        func show(_ id: Int64, votes: Int) {
            let prompt = BridgePrompt(id: id, tabId: 1, title: "Broadcast", host: "dapp.example", username: "spike-alice", authority: "POSTING",
                                      operations: Array(repeating: vote, count: votes), details: [], blacklisted: nil, warning: nil)
            window.rootViewController = UIHostingController(rootView: ThemedRoot {
                BridgeConfirmSheet(prompt: prompt, questions: questions, onConfirm: {}, onReject: {}).id(id)
            })
            window.makeKeyAndVisible()
        }
        show(101, votes: 1)
        await waitUntil { questions.current.takesYes(id: 101) }
        XCTAssertTrue(questions.current.takesYes(id: 101), "all of it is in view at once")
        show(102, votes: 5)
        try await Task.sleep(nanoseconds: 2_000_000_000)
        XCTAssertFalse(questions.current.takesYes(id: 102), "its end was not in view yet")
        let list = try XCTUnwrap(scroller(in: window))
        list.contentOffset.y = list.contentSize.height - list.bounds.height
        await waitUntil { questions.current.takesYes(id: 102) }
        XCTAssertTrue(questions.current.takesYes(id: 102))
        let end = list.contentOffset.y
        for y in [0, end] {
            list.contentOffset.y = y
            try await Task.sleep(nanoseconds: 300_000_000)
        }
        XCTAssertTrue(questions.current.takesYes(id: 102), "looking again starts no new moment")
    }

    /// The smallest windows of the sheet: iPhone SE, and iPhone Duo's outer display held sideways.
    private let smallWindows = [CGSize(width: 375, height: 667), CGSize(width: 678, height: 466)]
    private let textSizes: [DynamicTypeSize] = [.large, .xxxLarge, .accessibility1, .accessibility5]

    /// Shows a request with [warnings] in [window] and scrolls it to its end.
    private func show(_ operations: [BridgeOperationView], warnings: (site: Bool, request: String), id: Int64, size: DynamicTypeSize, in window: UIWindow) async throws -> UIScrollView {
        let questions = env.questions
        let prompt = BridgePrompt(id: id, tabId: 1, title: "Vote", host: "dapp.example", username: "spike-alice", authority: "POSTING", operations: operations, details: [],
                                  blacklisted: warnings.site ? "dapp.example" : nil, warning: warnings.request)
        window.rootViewController = UIHostingController(rootView: ThemedRoot {
            BridgeConfirmSheet(prompt: prompt, questions: questions, onConfirm: {}, onReject: {}).id(id)
        }.environment(\.dynamicTypeSize, size).ignoresSafeArea())
        window.makeKeyAndVisible()
        func scroller(_ view: UIView) -> UIScrollView? { view as? UIScrollView ?? view.subviews.lazy.compactMap(scroller).first }
        await waitUntil { (scroller(window)?.contentSize.height ?? 0) > 0 }
        let list = try XCTUnwrap(scroller(window), "\(size)")
        list.showsVerticalScrollIndicator = false
        await waitUntil {
            // the content may still grow while it is laid out
            list.contentOffset.y = max(0, list.contentSize.height - list.bounds.height)
            return questions.current.takesYes(id: id)
        }
        return list
    }

    /// Warnings leave room for the rows at every text size, and the end of these can be reached, so Confirm takes a yes.
    func testARequestWithWarningsCanBeConfirmedInASmallWindow() async throws {
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let vote = BridgeOperationView(title: "Vote", fields: (1...5).map { LinkField(name: "field \($0)", value: "value") })
        var id: Int64 = 300
        for frame in smallWindows {
            let window = UIWindow(windowScene: scene)
            window.frame = CGRect(origin: .zero, size: frame)
            for size in textSizes {
                id += 1
                let list = try await show([vote], warnings: (true, "This gives another-app lasting permission to post, vote and comment as you."), id: id, size: size, in: window)
                XCTAssertGreaterThan(list.bounds.height, 60, "\(size) in \(frame): room for a row")
                XCTAssertTrue(env.questions.current.takesYes(id: id), "\(size) in \(frame): the end came into view")
            }
            window.isHidden = true
        }
    }

    /// The rows give way, not the warning: all of it shows.
    func testTheEndOfAWarningShowsInASmallWindow() async throws {
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        var id: Int64 = 400
        for frame in smallWindows {
            let window = UIWindow(windowScene: scene)
            window.frame = CGRect(origin: .zero, size: frame)
            func picture(_ end: String, _ size: DynamicTypeSize) async throws -> Data {
                id += 1
                _ = try await show([], warnings: (frame.width > frame.height, "This gives another-app lasting permission to post, vote and comment as you, on this phone and on \(end)"), id: id, size: size, in: window)
                func shot() -> Data {
                    UIGraphicsImageRenderer(bounds: window.bounds).pngData { _ in window.drawHierarchy(in: window.bounds, afterScreenUpdates: true) }
                }
                // Confirm may still fade in: the picture counts once it stopped changing
                var last = shot()
                for _ in 0..<20 {
                    try await Task.sleep(for: .milliseconds(150))
                    let next = shot()
                    if next == last { break }
                    last = next
                }
                return last
            }
            // on the display held sideways a warning that scrolls ends above the rows at the end of the request
            for size in textSizes where frame.width < frame.height || !size.isAccessibilitySize {
                let one = try await picture("one.", size)
                let same = try await picture("one.", size)
                XCTAssertEqual(one, same, "\(size) in \(frame): the same warning looks the same")
                let two = try await picture("two.", size)
                XCTAssertNotEqual(one, two, "\(size) in \(frame)")
            }
            window.isHidden = true
        }
    }

    /// The end of a host says whose page it is: the address bar cuts a long one at its start, the sheet shows all of it.
    func testTheEndOfALongHostShows() async throws {
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        window.frame = CGRect(x: 0, y: 0, width: 390, height: 700)
        defer { window.isHidden = true }
        let app = AppContainer(env: env, options: LaunchOptions())
        let questions = env.questions
        func picture(_ view: UIView) -> Data {
            UIGraphicsImageRenderer(bounds: view.bounds).pngData { _ in view.drawHierarchy(in: view.bounds, afterScreenUpdates: true) }
        }
        func bar(_ host: String) async throws -> Data {
            window.rootViewController = UIHostingController(rootView: ThemedRoot { DappBrowserScreen(initialUrl: "https://\(host)/", env: self.env).environmentObject(app) })
            window.makeKeyAndVisible()
            await waitUntil { self.field(in: window)?.text == host }
            return picture(try XCTUnwrap(field(in: window)))
        }
        func sheet(_ host: String, _ id: Int64) async -> Data {
            let prompt = BridgePrompt(id: id, tabId: 1, title: "Vote", host: host, username: "spike-alice", authority: "POSTING", operations: [], details: [], blacklisted: nil, warning: nil)
            window.rootViewController = UIHostingController(rootView: ThemedRoot { BridgeConfirmSheet(prompt: prompt, questions: questions, onConfirm: {}, onReject: {}).id(id) })
            window.makeKeyAndVisible()
            await waitUntil { questions.current.takesYes(id: id) }
            return picture(window)
        }
        let long = String(repeating: "a-long-name.", count: 6)
        let one = try await bar("sign-in.\(long)one.invalid")
        let two = try await bar("sign-in.\(long)two.invalid")
        XCTAssertNotEqual(one, two, "the address bar shows the end")
        let other = try await bar("welcome.\(long)one.invalid")
        XCTAssertEqual(one, other, "and cuts the start")
        let first = await sheet(long + "one." + long + "invalid", 201)
        let same = await sheet(long + "one." + long + "invalid", 202)
        XCTAssertEqual(first, same, "the same host looks the same")
        let second = await sheet(long + "two." + long + "invalid", 203)
        XCTAssertNotEqual(first, second, "the sheet shows all of it")
    }

    private func field(in view: UIView) -> UITextField? {
        (view as? UITextField) ?? view.subviews.lazy.compactMap { self.field(in: $0) }.first
    }

    private func scroller(in view: UIView) -> UIScrollView? {
        if let list = view as? UIScrollView, list.contentSize.height > list.bounds.height { return list }
        return view.subviews.lazy.compactMap { self.scroller(in: $0) }.first
    }

    /// Runs [script] in the page after this call returned: the page stands still while a question of it is open.
    private func later(_ web: WKWebView, _ script: String) async throws {
        _ = try await web.evaluateJavaScript("window.heard = 'nothing'; setTimeout(function () { \(script) }, 0); 1")
    }

    /// What the page wrote down once its script went on.
    private func heard(_ web: WKWebView) async throws -> String? {
        for _ in 0..<100 {
            let word = try await web.evaluateJavaScript("String(window.heard)") as? String
            if word != "nothing" { return word }
            try await Task.sleep(nanoseconds: 50_000_000)
        }
        return nil
    }

    /// JavaScript alert and confirm: the page hears what the user answered.
    func testAPageHearsTheAnswerToItsQuestion() async throws {
        let web = await show()
        try await later(web, "alert('Saved'); window.heard = 'closed'")
        await waitUntil { self.views.question != nil }
        var asked = try XCTUnwrap(views.question)
        XCTAssertEqual(asked.kind, .alert)
        XCTAssertEqual(asked.site, "dapp.example", "the site is named by WebKit, not by the page")
        XCTAssertEqual(asked.message, "Saved")
        views.answer(asked, "")
        XCTAssertNil(views.question)
        var word = try await heard(web)
        XCTAssertEqual(word, "closed")

        for (answer, expected) in [("" as String?, "true"), (nil, "false")] {
            try await later(web, "window.heard = confirm('Delete it?')")
            await waitUntil { self.views.question != nil }
            asked = try XCTUnwrap(views.question)
            XCTAssertEqual(asked.kind, .confirm)
            views.answer(asked, answer)
            views.answer(asked, "a second answer is none")
            word = try await heard(web)
            XCTAssertEqual(word, expected)
        }
    }

    /// JavaScript prompt.
    func testAPageHearsTheTextItAskedFor() async throws {
        let web = await show()
        for (answer, expected) in [("my list" as String?, "my list"), (nil, "null")] {
            try await later(web, "window.heard = prompt('Name?', 'list 1')")
            await waitUntil { self.views.question != nil }
            let asked = try XCTUnwrap(views.question)
            XCTAssertEqual(asked.kind, .prompt)
            XCTAssertEqual(views.typed, "list 1")
            views.answer(asked, answer)
            let word = try await heard(web)
            XCTAssertEqual(word, expected)
        }
    }

    /// A page that asks in a loop does not keep the browser's own buttons out of reach.
    func testAPageThatAsksWithoutEndIsAnsweredForTheUser() async throws {
        let web = await show()
        try await later(web, "var n = 0; while (confirm('Again?')) { n += 1 }; window.heard = n")
        for _ in 0..<DappWebViews.maxInARow {
            await waitUntil { self.views.question != nil }
            views.answer(try XCTUnwrap(views.question), "")
        }
        let count = try await heard(web)
        XCTAssertEqual(count, "\(DappWebViews.maxInARow)")
        XCTAssertNil(views.question)
        // quiet for a moment, it may ask again
        try await Task.sleep(nanoseconds: UInt64((DappWebViews.rowGap + 0.5) * 1_000_000_000))
        try await later(web, "alert('Saved')")
        await waitUntil { self.views.question != nil }
        XCTAssertNotNil(views.question)
    }

    /// The request to sign keeps the screen: a page cannot ask over it.
    func testAPageCannotAskOverTheRequestToSign() async throws {
        _ = try await env.session.loginWithKey(username: "spike-alice", secret: FakeHiveTransport.password)
        let web = await show()
        await waitUntil { self.model.current.prompt != nil }
        XCTAssertNotNil(model.current.prompt, "the demo page asks for a vote")
        try await later(web, "window.heard = confirm('Press Confirm')")
        let word = try await heard(web)
        XCTAssertEqual(word, "false")
        XCTAssertNil(views.question)
    }

    /// WebKit ends the app when a question is never answered: closing the page answers it.
    func testClosingThePageAnswersItsQuestion() async throws {
        let web = await show()
        try await later(web, "confirm('Stay?')")
        await waitUntil { self.views.question != nil }
        XCTAssertNotNil(views.question)
        XCTAssertTrue(model.home())
        views.retain(Set(model.current.tabs.map { $0.id }))
        XCTAssertNil(views.question)
    }

    func testAnAppThatIsLockedShowsNoQuestionOfAPage() async throws {
        views.closeAll()
        views = DappWebViews(model: model, isBusy: { true })
        let web = await show()
        try await later(web, "window.heard = confirm('Delete it?')")
        let word = try await heard(web)
        XCTAssertEqual(word, "false")
        XCTAssertNil(views.question)
    }

    func testHomeClosesThePageAndTheNextPickLoads() async {
        let web = await show()
        let left = model.current.activeTabId
        XCTAssertTrue(model.home())
        views.retain(Set(model.current.tabs.map { $0.id }))
        XCTAssertNil(views.webView(left), "the page left behind is gone")
        model.navigate(input: DemoDapp.shared.URL)
        let next = await show()
        XCTAssertFalse(next === web)
        XCTAssertEqual(next.title, "Demo dApp")
        XCTAssertEqual(model.current.displayUrl, "dapp.example")
    }
}
