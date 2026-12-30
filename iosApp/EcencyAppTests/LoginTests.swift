import Combine
import EcencyCore
import SwiftUI
import WebKit
import XCTest
@testable import EcencyApp

/// Login, accounts, signing and link decisions over the fake transport and the offline demo auth services.
@MainActor
final class LoginTests: XCTestCase {
    private var env: AppEnvironment!
    private var store: KeychainSecureStore!

    override func setUp() async throws {
        store = KeychainSecureStore(service: "app.esteem.mobile.ios.tests.login")
        try store.wipe()
        env = try makeEnv(FakeHiveTransport())
    }

    private func makeEnv(_ transport: RpcTransport) throws -> AppEnvironment {
        AppEnvironment(
            api: try EcencyApi(nodes: ["https://fake-hive.invalid"], transport: transport),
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
    }

    override func tearDown() async throws {
        try store.wipe()
    }

    private func waitUntil(_ condition: () -> Bool) async {
        for _ in 0..<100 where !condition() { try? await Task.sleep(nanoseconds: 50_000_000) }
    }

    /// An entry of an earlier build that held only an owner key and a token: cleaned at start, and the user is told.
    func testAnAccountLeftWithoutASigningKeyGetsItsNotice() async throws {
        let owner = PrivateKey.companion.fromLogin(username: "spike-alice", password: FakeHiveTransport.password, role: .owner).toWif()
        try store.putString(name: "account.spike-alice", value: #"{"v":1,"username":"spike-alice","authType":"owner","ownerKey":"\#(owner)","accessToken":"t","hiveAuthExpiry":0}"#)
        try KeyVault(store: store).setCurrentUsername(username: "spike-alice")
        env.session.start()
        env.appLock.start()
        await waitUntil { self.env.accountNotices.current.notice != nil }
        let notice = try XCTUnwrap(env.accountNotices.current.notice)
        XCTAssertEqual(notice.kind, .noSigningKey)
        XCTAssertEqual(notice.title, "Sign in again as @spike-alice")
        XCTAssertFalse(try XCTUnwrap(try store.getString(name: "account.spike-alice")).contains(owner))
        env.accountNotices.dismiss()
        XCTAssertNil(env.accountNotices.current.notice)
    }

    private final class Form: ObservableObject { @Published var open = true }

    private struct FormHost: View {
        @ObservedObject var form: Form
        var body: some View { Color.clear.themedSheet(isPresented: $form.open) { SwiftUI.Text("a form") } }
    }

    /// A prompt that opens by itself would close the form that is open, with what was typed in it: it waits for it.
    func testANoticeWaitsUntilTheOpenFormIsClosed() async throws {
        let owner = PrivateKey.companion.fromLogin(username: "spike-alice", password: FakeHiveTransport.password, role: .owner).toWif()
        try store.putString(name: "account.spike-alice", value: #"{"v":1,"username":"spike-alice","authType":"owner","ownerKey":"\#(owner)","accessToken":"t","hiveAuthExpiry":0}"#)
        try KeyVault(store: store).setCurrentUsername(username: "spike-alice")
        env.setWelcomeDone(done: true)
        let prompts = env.rootPrompts
        let form = Form()
        let window = UIWindow(windowScene: try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first))
        let host = UIHostingController(rootView: FormHost(form: form).environment(\.sheetOwner, env))
        window.rootViewController = host
        window.isHidden = false
        defer { window.isHidden = true }
        await waitUntil { host.presentedViewController?.viewIfLoaded?.window != nil }
        env.session.start()
        env.appLock.start()
        await waitUntil { self.env.accountNotices.current.notice != nil }
        try await Task.sleep(for: .seconds(1))
        XCTAssertNil(prompts.current.prompt)
        form.open = false
        await waitUntil { prompts.current.prompt == .accountNotice }
        XCTAssertEqual(prompts.current.prompt, .accountNotice)
    }

    private struct WordsHost: View {
        @ObservedObject var form: Form
        @ObservedObject var tool: Form
        let words: Bool
        var kept = false
        var body: some View {
            Color.clear.themedSheet(isPresented: $form.open) {
                SwiftUI.Text("a form").themedSheet(isPresented: $tool.open) { SwiftUI.Text("a tool over it").holdsSheet(words, kept: kept) }
            }
        }
    }

    /// A tapped link or notification shows in front of a sheet that a screen opened, with the sheet over it, unless one of
    /// them holds typed words.
    func testWhatArrivesFromOutsideTakesThePlaceOfAScreensSheetWithoutWords() async throws {
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        for words in [false, true] {
            let form = Form(), tool = Form()
            tool.open = false
            let giveWay = PassthroughSubject<Bool, Never>()
            let window = UIWindow(windowScene: scene)
            let host = UIHostingController(rootView: WordsHost(form: form, tool: tool, words: words).environment(\.sheetsGiveWay, giveWay))
            window.rootViewController = host
            window.isHidden = false
            defer { window.isHidden = true }
            await waitUntil { host.presentedViewController?.viewIfLoaded?.window != nil }
            tool.open = true
            await waitUntil { host.presentedViewController?.presentedViewController?.viewIfLoaded?.window != nil }
            XCTAssertNotNil(host.presentedViewController?.presentedViewController)
            giveWay.send(false)
            XCTAssertEqual(form.open, words)
            if !words { await waitUntil { host.presentedViewController == nil } }
            XCTAssertEqual(host.presentedViewController != nil, words)
        }
    }

    /// A text that is there again the next time stays in front of a link, but not of a screen the user chose at a
    /// question of the app: they would not see it open.
    func testAKeptTextGivesWayOnlyToAScreenTheUserChose() async throws {
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        for kept in [false, true] {
            let form = Form(), tool = Form()
            tool.open = false
            let giveWay = PassthroughSubject<Bool, Never>()
            let window = UIWindow(windowScene: scene)
            let host = UIHostingController(rootView: WordsHost(form: form, tool: tool, words: true, kept: kept).environment(\.sheetsGiveWay, giveWay))
            window.rootViewController = host
            window.isHidden = false
            defer { window.isHidden = true }
            await waitUntil { host.presentedViewController?.viewIfLoaded?.window != nil }
            tool.open = true
            await waitUntil { host.presentedViewController?.presentedViewController?.viewIfLoaded?.window != nil }
            XCTAssertNotNil(host.presentedViewController?.presentedViewController)
            giveWay.send(false)
            XCTAssertTrue(form.open)
            giveWay.send(true)
            XCTAssertEqual(form.open, !kept)
        }
    }

    /// The app's one sheet at the root, and one that a screen in it opened.
    private struct RootHost: View {
        @ObservedObject var root: Form
        @ObservedObject var form: Form
        let shown: () -> Void
        var body: some View {
            NavigationStack { Color.clear.themedSheet(isPresented: $form.open) { SwiftUI.Text("a form") } }
                .themedSheet(isPresented: $root.open) { SwiftUI.Text("sign in").onAppear(perform: shown) }
        }
    }

    /// A sign-in that a link asks for opens in the same turn as a screen's sheet gives way: it is seen, and stays.
    func testASignInALinkAsksForShowsAfterAScreensSheetGaveWay() async throws {
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let form = Form(), root = Form()
        root.open = false
        let giveWay = PassthroughSubject<Bool, Never>()
        var shown = false
        let window = UIWindow(windowScene: scene)
        let host = UIHostingController(rootView: RootHost(root: root, form: form) { shown = true }.environment(\.sheetsGiveWay, giveWay))
        window.rootViewController = host
        window.isHidden = false
        defer { window.isHidden = true }
        await waitUntil { host.presentedViewController?.viewIfLoaded?.window != nil }
        try await Task.sleep(for: .seconds(1))
        giveWay.send(false)
        root.open = true
        XCTAssertFalse(form.open)
        await waitUntil { shown }
        XCTAssertTrue(shown)
        try await Task.sleep(for: .seconds(1))
        XCTAssertTrue(root.open)
        XCTAssertNotNil(host.presentedViewController?.viewIfLoaded?.window)
    }

    private struct VideoHost: View {
        @ObservedObject var form: Form
        let video: Observed<VideoUploadState>
        var body: some View { Color.clear.themedSheet(isPresented: $form.open) { VideoUploadSheet(video: video) } }
    }

    /// The end of its sheet drops a chosen video that was not sent, and the thumbnail picked for it.
    func testAChosenVideoThatWasNotSentStaysInFrontOfWhatArrives() async throws {
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let args = try XCTUnwrap(AppScreenEditor.companion.of(arg: "draft:d1") as? AppScreenEditor).args
        let editor = env.editorModel(args: args)
        let model = env.videoUploadModel(editor: editor)
        defer { model.close(); editor.close() }
        let clip = FileManager.default.temporaryDirectory.appendingPathComponent("\(UUID().uuidString).mov")
        try Data(repeating: 7, count: 2000).write(to: clip)
        defer { try? FileManager.default.removeItem(at: clip) }
        let form = Form()
        let giveWay = PassthroughSubject<Bool, Never>()
        let window = UIWindow(windowScene: scene)
        let host = UIHostingController(rootView: VideoHost(form: form, video: Observed(model, ownsModel: false)).environment(\.sheetsGiveWay, giveWay))
        window.rootViewController = host
        window.isHidden = false
        defer { window.isHidden = true }
        await waitUntil { host.presentedViewController?.viewIfLoaded?.window != nil }
        await EditorVideos.adopt(clip, name: "clip.mov", recorded: false, asked: model.asked, into: model)
        XCTAssertTrue(model.current.hasVideo)
        try await Task.sleep(for: .milliseconds(500))
        giveWay.send(false)
        XCTAssertTrue(form.open)
        try await Task.sleep(for: .milliseconds(500))
        XCTAssertTrue(model.current.hasVideo)
    }

    /// The wallet comes up by itself for a request while the app is in front. For one that came behind the wallet it waits
    /// until the user is back, and stays down when they approved it there or went to the wallet themselves meanwhile.
    func testTheWalletComesUpOnceTheUserIsBackInTheApp() async {
        /// [away]: what the app answers each time it is asked; [answered]: an answer comes in once the user is back.
        func opens(away: [Bool], answered: Bool = false) async -> Bool {
            var left = away, now = false, opened = false
            let request = Task {
                await bringWalletUp(away: {
                    if !left.isEmpty { now = left.removeFirst() }
                    // an answer ends the prompt, and its view takes this task with it
                    if answered, !now { withUnsafeCurrentTask { $0?.cancel() } }
                    return now
                }, pause: .milliseconds(300)) {
                    XCTAssertFalse(now, "never from behind another app")
                    opened = true
                }
            }
            await request.value
            return opened
        }
        let start = ContinuousClock.now
        let inFront = await opens(away: [false, false])
        XCTAssertTrue(inFront)
        let back = await opens(away: [true, true, false, false])
        XCTAssertTrue(back)
        XCTAssertGreaterThan(start.duration(to: .now), .milliseconds(300), "time for an answer given in the wallet to come in")
        let approvedThere = await opens(away: [true, false, false], answered: true)
        XCTAssertFalse(approvedThere)
        let wentThemselves = await opens(away: [true, false, true])
        XCTAssertFalse(wentThemselves)
    }

    func testMasterPasswordLoginSwitchAndLogout() async throws {
        let name = try await env.session.loginWithKey(username: "@Spike-Alice", secret: FakeHiveTransport.password)
        XCTAssertEqual(name, "spike-alice")
        _ = try await env.session.loginWithKey(username: "spike-bob", secret: FakeHiveTransport.password)
        XCTAssertEqual(env.session.current.username, "spike-bob")
        XCTAssertEqual(env.session.current.accounts.map(\.username), ["spike-alice", "spike-bob"])
        let stored = try await env.accounts.vaultAccount(username: "spike-alice")
        XCTAssertEqual(stored?.authType, .masterPassword, "names how the account signed in; no password is kept")
        // posting, active and memo are kept; there is no owner key and no password anywhere in the Keychain entry
        XCTAssertNotNil(stored?.postingKey)
        XCTAssertNotNil(stored?.activeKey)
        XCTAssertNotNil(stored?.memoKey)
        let raw = try XCTUnwrap(try store.getString(name: "account.spike-alice"))
        XCTAssertFalse(raw.contains(FakeHiveTransport.password))
        XCTAssertFalse(raw.contains("masterPassword") || raw.contains("ownerKey"))
        let owner = PrivateKey.companion.fromLogin(username: "spike-alice", password: FakeHiveTransport.password, role: .owner).toWif()
        XCTAssertFalse(raw.contains(owner))
        XCTAssertEqual(stored?.accessToken, "demo-access-spike-alice")

        try await env.session.switchTo(username: "spike-alice")
        XCTAssertEqual(env.session.current.username, "spike-alice")
        try await env.session.logout(username: "spike-alice")
        XCTAssertEqual(env.session.current.username, "spike-bob", "the next account becomes current")
        try await env.session.logoutAll()
        XCTAssertNil(env.session.current.username)
        let remaining = try await env.accounts.accounts().count
        XCTAssertEqual(remaining, 0)
    }

    func testHiveAuthLoginWaitsWithAWalletLink() async throws {
        env.session.startHiveAuth(usernameInput: "spike-alice")
        await waitUntil { env.session.current.hiveAuth?.step == .waiting }
        let link = try XCTUnwrap(env.session.current.hiveAuth?.link)
        XCTAssertTrue(link.hasPrefix("has://auth_req/"))
        XCTAssertNotNil(QrCodeView.image(link), "the QR code renders")
        env.session.cancelHiveAuth()
        XCTAssertNil(env.session.current.hiveAuth)
        XCTAssertNil(env.session.current.username)
    }

    func testHiveSignerPagePolicy() {
        let rn = HiveSignerConfig.companion.RN
        XCTAssertEqual(HiveSignerPage.shared.decide(url: HiveSigner.shared.authorizeUrl(config: rn), config: rn), .load_)
        XCTAssertEqual(HiveSignerPage.shared.decide(url: "http://127.0.0.1:3000/auth?code=x", config: rn), .redirect)
        XCTAssertEqual(HiveSignerPage.shared.decide(url: "https://hivesigner.com.evil.example/", config: rn), .block)
        XCTAssertEqual(HiveSignerPage.shared.decide(url: "javascript:alert(1)", config: rn), .block)
    }

    /// RN hiveSigner.tsx: the page ends at the app's own loopback address, which signs in. It is never loaded and is no
    /// link of the app; the page opens none either.
    func testHiveSignerSignsInWithTheRedirectOfItsPage() async throws {
        final class Action: WKNavigationAction {
            private let asked: URLRequest
            override var request: URLRequest { asked }
            init(_ url: String) {
                asked = URLRequest(url: URL(string: url)!)
                super.init()
            }
        }
        var redirects: [String] = []
        let page = HiveSignerWebPage.Coordinator(onRedirect: { redirects.append($0) }, onEnded: nil, onFailed: {})
        let view = WKWebView()
        func loads(_ url: String) -> Bool {
            var allowed = false
            // never released: WebKit's own dealloc expects an action it made
            let action = Unmanaged.passRetained(Action(url)).takeUnretainedValue()
            page.webView(view, decidePolicyFor: action) { allowed = $0 == .allow }
            return allowed
        }
        let rn = HiveSignerConfig.companion.RN
        XCTAssertTrue(loads(HiveSigner.shared.authorizeUrl(config: rn)))
        let link = try emailLink("spike-alice").absoluteString
        XCTAssertFalse(loads(link))
        XCTAssertEqual(redirects, [])
        let redirect = "http://127.0.0.1:3000/auth?code=" + link.components(separatedBy: "code=")[1]
        XCTAssertFalse(loads(redirect))
        XCTAssertFalse(loads(redirect))
        XCTAssertEqual(redirects, [redirect], "read once")
        XCTAssertFalse(env.authLinks.handle(url: redirect))

        let callback = try XCTUnwrap(HiveSigner.shared.parseCallback(url: redirect, config: rn) as? HiveSignerCallbackCode)
        _ = try await env.session.loginWithHiveSignerCode(code: callback.code)
        XCTAssertEqual(env.session.current.username, "spike-alice")
        let stored = try await env.accounts.vaultAccount(username: "spike-alice")
        XCTAssertEqual(stored?.authType, .hiveSigner)
    }

    func testOwnerOperationLinksAreRefusedAndSignLinksAskFirst() async throws {
        _ = try await env.session.loginWithKey(username: "spike-alice", secret: FakeHiveTransport.password)
        let owner = "hive://sign/op/" + b64u(#"["change_recovery_account",{"account_to_recover":"spike-alice","new_recovery_account":"spike-bob","extensions":[]}]"#)
        XCTAssertTrue(env.authLinks.handle(url: owner))
        await waitUntil { env.authLinks.current.prompt != nil }
        XCTAssertEqual((env.authLinks.current.prompt as? LinkPromptRefused)?.message, AuthLinkModel.companion.OWNER_REFUSED)
        env.authLinks.dismiss()

        let vote = "hive://sign/op/" + b64u(#"["vote",{"voter":"__signer","author":"spike-bob","permlink":"p","weight":10000}]"#)
        XCTAssertTrue(env.authLinks.handle(url: vote))
        await waitUntil { env.authLinks.current.prompt is LinkPromptSignConfirm }
        let prompt = try XCTUnwrap(env.authLinks.current.prompt as? LinkPromptSignConfirm)
        XCTAssertEqual(prompt.authority, "posting")
        XCTAssertEqual(prompt.fields.first { $0.name == "voter" }?.value, "spike-alice")
        env.authLinks.decline(id: env.authLinks.current.promptId)
        XCTAssertNil(env.authLinks.current.prompt)
        XCTAssertFalse(env.authLinks.handle(url: "https://ecency.com/@spike-alice"))
    }

    /// The card itself says when its question is in view: an approval counts a moment later, never at once, and the
    /// next question has a moment of its own.
    func testTheYesOfALinkQuestionWorksOnceItsCardWasInViewForAMoment() async throws {
        _ = try await env.session.loginWithKey(username: "spike-alice", secret: FakeHiveTransport.password)
        let overlay = AuthOverlay(env: env)
        overlay.attach()
        defer { overlay.window?.isHidden = true }
        for permlink in ["p", "q"] {
            let vote = "hive://sign/op/" + b64u(#"["vote",{"voter":"__signer","author":"spike-bob","permlink":"\#(permlink)","weight":10000}]"#)
            XCTAssertTrue(env.authLinks.handle(url: vote))
            await waitUntil { env.authLinks.current.prompt is LinkPromptSignConfirm }
            let id = env.authLinks.current.promptId
            env.authLinks.confirm(id: id)
            XCTAssertNotNil(env.authLinks.current.prompt, "nothing is approved at once")
            XCTAssertFalse(env.questions.current.takesYes(id: id))
            await waitUntil { env.questions.current.takesYes(id: id) }
            XCTAssertTrue(env.questions.current.takesYes(id: id))
            env.authLinks.decline(id: id)
            XCTAssertNil(env.authLinks.current.prompt)
        }
    }

    /// The app's scene went while a question was open: it is there again in the next scene, and its yes works.
    func testALinkQuestionGoesOnInTheAppsNextScene() async throws {
        _ = try await env.session.loginWithKey(username: "spike-alice", secret: FakeHiveTransport.password)
        let overlay = AuthOverlay(env: env)
        overlay.attach()
        defer { overlay.window?.isHidden = true }
        let scene = try XCTUnwrap(overlay.window?.windowScene)
        let vote = "hive://sign/op/" + b64u(#"["vote",{"voter":"__signer","author":"spike-bob","permlink":"p","weight":10000}]"#)
        XCTAssertTrue(env.authLinks.handle(url: vote))
        await waitUntil { env.authLinks.current.prompt is LinkPromptSignConfirm }
        let id = env.authLinks.current.promptId
        await waitUntil { env.questions.current.takesYes(id: id) }

        overlay.overlay.disconnected(scene)
        XCTAssertFalse(overlay.isShowing)
        overlay.attach(to: scene)
        XCTAssertTrue(overlay.isShowing)
        XCTAssertEqual(env.authLinks.current.promptId, id)
        try await Task.sleep(for: .seconds(1.5))
        XCTAssertTrue(env.questions.current.takesYes(id: id))
        env.authLinks.decline(id: id)
        await waitUntil { !overlay.isShowing }
        XCTAssertFalse(overlay.isShowing)
    }

    /// The fake chain behind a gateway that says nothing clear about a broadcast, until [takes].
    private final class UnclearTransport: NSObject, RpcTransport {
        private let inner = FakeHiveTransport()
        private let lock = NSLock()
        private var signatures: Set<String> = []
        private var accepting = false

        /// How many different transactions came in.
        var transactions: Int { lock.withLock { signatures.count } }
        func takes() { lock.withLock { accepting = true } }

        func post(url: String, body: String, completionHandler: @escaping (HttpResult?, Error?) -> Void) {
            guard body.contains(".broadcast_transaction"),
                  let request = try? JSONSerialization.jsonObject(with: Data(body.utf8)) as? [String: Any],
                  let transaction = (request["params"] as? [[String: Any]])?.first, let signature = (transaction["signatures"] as? [String])?.first
            else { return completionHandler(inner.answerSync(body), nil) }
            let taken = lock.withLock { signatures.insert(signature); return accepting }
            let answer = #"{"jsonrpc":"2.0","result":{},"id":\#(request["id"] ?? 0)}"#
            completionHandler(taken ? HttpResult(status: 200, body: answer) : HttpResult(status: 502, body: ""), nil)
        }
    }

    /// A payment equal to one that is not confirmed yet asks on a card of its own, whose yes works once it was in view
    /// for a moment; Cancel signs nothing.
    func testAnEqualPaymentAsksOnACardBeforeItGoesOut() async throws {
        let node = UnclearTransport()
        env = try makeEnv(node)
        _ = try await env.session.loginWithKey(username: "spike-alice", secret: FakeHiveTransport.password)
        let overlay = AuthOverlay(env: env)
        overlay.attach()
        defer { overlay.window?.isHidden = true; node.takes() }
        /// The transfer form, filled in and confirmed.
        func sendOneHive() async throws {
            let form = try XCTUnwrap(env.transferModel(screen: AppScreenTransfer(transferType: "transfer", fund: "HIVE", layer: "hive", recipient: "spike-bob")))
            form.start()
            form.setAmount(text: "1")
            await waitUntil { form.current.nextEnabled }
            XCTAssertTrue(form.current.nextEnabled)
            form.next()
            form.confirm()
        }
        try await sendOneHive()
        await waitUntil { node.transactions == 1 }
        XCTAssertNil(env.signing.current.prompt, "the first one asks nothing")

        try await sendOneHive()
        await waitUntil { self.env.signing.current.prompt is SigningPromptSendAgain }
        XCTAssertTrue(env.signing.current.prompt is SigningPromptSendAgain)
        env.signing.cancel()
        await waitUntil { self.env.signing.current.prompt == nil }
        XCTAssertEqual(node.transactions, 1)

        try await sendOneHive()
        await waitUntil { self.env.signing.current.prompt is SigningPromptSendAgain }
        let asked = try XCTUnwrap(env.signing.current.prompt as? SigningPromptSendAgain)
        XCTAssertEqual(asked.message, "The same transfer from @spike-alice is not confirmed yet. If you continue, both may go through.")
        env.signing.sendAgain(id: asked.id)
        XCTAssertNotNil(env.signing.current.prompt, "nothing is approved at once")
        await waitUntil { self.env.questions.current.takesYes(id: asked.id) }
        env.signing.sendAgain(id: asked.id)
        await waitUntil { node.transactions == 2 }
        XCTAssertEqual(node.transactions, 2)
        XCTAssertNil(env.signing.current.prompt)
    }

    func testAnActiveOperationAsksForTheActiveKey() async throws {
        _ = try await env.session.loginWithKey(username: "spike-alice", secret: PrivateKey.companion.fromLogin(username: "spike-alice", password: FakeHiveTransport.password, role: .posting).toWif())
        // the operations stay in Kotlin (a JsonArray round trip through Swift cannot be read back)
        let task = Task { try await DemoAuthServices.shared.broadcastTransfer(signing: env.signing, from: "spike-alice", to: "spike-bob", actionId: nil) }
        await waitUntil { env.signing.current.prompt is SigningPromptAuthUpgrade }
        XCTAssertTrue((env.signing.current.prompt as? SigningPromptAuthUpgrade)?.keyEntry ?? false)
        env.signing.submitUpgradeKey(input: "wrong")
        await waitUntil { (env.signing.current.prompt as? SigningPromptAuthUpgrade)?.error != nil }
        XCTAssertEqual((env.signing.current.prompt as? SigningPromptAuthUpgrade)?.error, SigningModel.companion.KEY_MISMATCH)
        env.signing.cancel()
        do { _ = try await task.value; XCTFail("cancelled") } catch {
            XCTAssertEqual(ErrorText.appError(error, where: "test.where")?.kind, .cancelled)
        }
    }

    // ---- RN #3600: key input from Swift strings (chat app characters, public keys) ----

    private func key(_ role: KeyRole) -> PrivateKey {
        PrivateKey.companion.fromLogin(username: "spike-alice", password: FakeHiveTransport.password, role: role)
    }

    /// The login button rule the view uses, fed Swift strings: invisible-only input is not a filled form.
    func testInvisibleOnlyInputDoesNotFillTheLoginForm() {
        XCTAssertFalse(KeyLogin.shared.formFilled(usernameInput: "\u{200B}\u{200B}", secret: key(.posting).toWif()))
        XCTAssertFalse(KeyLogin.shared.formFilled(usernameInput: "spike-alice", secret: "\u{200B}\u{00A0}\u{FEFF}"))
        XCTAssertTrue(KeyLogin.shared.formFilled(usernameInput: "spike-alice", secret: "\u{200B}\(key(.posting).toWif())"))
    }

    func testAPastedPublicKeyAtLoginIsNamedNotInvalidCredentials() async throws {
        for input in [key(.active).publicKey().description, "\(key(.posting).publicKey().description)\u{200B}", "\u{00A0}\(key(.memo).publicKey().description)\n"] {
            do {
                _ = try await env.session.loginWithKey(username: "spike-alice", secret: input)
                XCTFail("a public key cannot sign in")
            } catch {
                XCTAssertEqual(ErrorText.message(error, where: "test.where"), AppError.companion.PUBLIC_KEY_GIVEN)
            }
        }
        XCTAssertNil(env.session.current.username)
    }

    func testAKeyCopiedFromAChatAppSignsInAsThatKey() async throws {
        let wif = key(.posting).toWif()
        let name = try await env.session.loginWithKey(username: "\u{200B}@Spike-Alice\u{00A0}", secret: "\u{FEFF}\(wif)\u{200B}\n")
        XCTAssertEqual(name, "spike-alice")
        let stored = try await env.accounts.vaultAccount(username: "spike-alice")
        XCTAssertEqual(stored?.authType, .postingKey)
        XCTAssertEqual(stored?.postingKey, wif)
    }

    func testTheUpgradeSheetNamesAPublicKeyAndTheWrongRole() async throws {
        _ = try await env.session.loginWithKey(username: "spike-alice", secret: key(.posting).toWif())
        let task = Task { try await DemoAuthServices.shared.broadcastTransfer(signing: env.signing, from: "spike-alice", to: "spike-bob", actionId: nil) }
        await waitUntil { env.signing.current.prompt is SigningPromptAuthUpgrade }
        func submit(_ input: String) async -> String? {
            env.signing.submitUpgradeKey(input: input)
            await waitUntil { (env.signing.current.prompt as? SigningPromptAuthUpgrade)?.validating == false && (env.signing.current.prompt as? SigningPromptAuthUpgrade)?.error != nil }
            let error = (env.signing.current.prompt as? SigningPromptAuthUpgrade)?.error
            return error
        }
        let publicError = await submit("\(key(.active).publicKey().description)\u{200B}")
        XCTAssertEqual(publicError, AppError.companion.PUBLIC_KEY_GIVEN)
        let roleError = await submit("\u{00A0}\(key(.posting).toWif())")
        XCTAssertEqual(roleError, SigningModel.companion.wrongRole(given: .posting, needed: .active))
        env.signing.cancel()
        _ = try? await task.value
    }

    func testAnImportKeepsTheTokenAndNamesAPublicKey() async throws {
        _ = try await env.session.loginWithKey(username: "spike-alice", secret: key(.posting).toWif())
        let before = try await env.accounts.vaultAccount(username: "spike-alice")
        XCTAssertNotNil(before?.accessToken)
        do {
            _ = try await env.accounts.importKeys(username: "spike-alice", secret: "\(key(.active).publicKey().description)\u{2060}")
            XCTFail("a public key is not imported")
        } catch {
            XCTAssertEqual(ErrorText.message(error, where: "test.where"), AppError.companion.PUBLIC_KEY_GIVEN)
        }
        let imported = try await env.accounts.importKeys(username: "spike-alice", secret: "\(key(.active).toWif())\u{200B}")
        XCTAssertEqual(imported.activeKey, key(.active).toWif())
        XCTAssertEqual(imported.authType, .postingKey)
        XCTAssertEqual(imported.accessToken, before?.accessToken)
    }

    private func b64u(_ s: String) -> String {
        Data(s.utf8).base64EncodedString().replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: ".")
    }

    // MARK: #3819: the "1-Click login" link of the account e-mail, and the website's "Open in the Ecency app"

    private func container(_ options: LaunchOptions = LaunchOptions(fakeData: true)) -> AppContainer {
        AppContainer(env: env, options: options)
    }

    private func emailLink(_ user: String) throws -> URL {
        let key = PrivateKey.companion.fromLogin(username: user, password: FakeHiveTransport.password, role: .posting)
        let code = HiveSignerMessages.shared.code(account: user, key: key, nowMillis: env.nowMillis().int64Value)
        return try XCTUnwrap(URL(string: "https://ecency.com/auth/app?username=\(user)&code=\(code)"))
    }

    /// The link of an activity iOS hands over, as the app's root takes it.
    private func deliver(_ url: URL, to app: AppContainer) throws {
        let activity = NSUserActivity(activityType: NSUserActivityTypeBrowsingWeb)
        activity.webpageURL = url
        app.handle(url: try XCTUnwrap(UniversalLinks.url(of: activity)))
    }

    /// Approves the open question once it was in view for its moment (the views are not on screen here).
    private func approve() async {
        let id = env.authLinks.current.promptId
        env.questions.shown(id: id)
        await waitUntil { self.env.questions.current.takesYes(id: id) }
        env.authLinks.confirm(id: id)
    }

    func testTheEmailLinkAsksAndClosesTheLoginSheetOnceItSignedIn() async throws {
        let app = container()
        app.sheet = .login
        try deliver(emailLink("spike-alice"), to: app)
        await waitUntil { self.env.authLinks.current.prompt != nil }
        XCTAssertEqual((env.authLinks.current.prompt as? LinkPromptCodeLogin)?.username, "spike-alice")
        XCTAssertNil(env.session.current.username, "it asks first")
        env.authLinks.decline(id: env.authLinks.current.promptId)
        XCTAssertEqual(app.sheet?.id, "login", "Cancel leaves the sheet")

        for (sheet, link) in [(AppSheet.login, try emailLink("spike-alice")),
                              (.register(""), try XCTUnwrap(URL(string: "ecency://auth-transfer?username=spike-bob&accessToken=a%2Bb%2Fc%3D%3D&refreshToken=refresh-spike-bob&expiresIn=604800")))] {
            app.sheet = sheet
            app.handle(url: link)
            await waitUntil { self.env.authLinks.current.prompt != nil }
            await approve()
            await waitUntil { app.sheet == nil }
            XCTAssertNil(app.sheet)
        }
        XCTAssertEqual(env.session.current.accounts.map(\.username).sorted(), ["spike-alice", "spike-bob"])
        XCTAssertEqual(env.session.current.username, "spike-bob")
    }

    /// A chat link opened signed out waits for the login sheet: a sign-in by link closes the sheet and opens the conversation too.
    func testASignInByLinkOpensWhatWaitedForTheLoginSheet() async throws {
        let app = container()
        await waitUntil { !app.session.state.isLoading }
        app.open(entry: try XCTUnwrap(ContentLinks.shared.entry(url: "https://ecency.com/chats/offtopicdemochannel0000001")))
        XCTAssertEqual(app.sheet?.id, "login")
        XCTAssertNotNil(app.nav.afterLogin)
        try deliver(emailLink("spike-alice"), to: app)
        await waitUntil { self.env.authLinks.current.prompt != nil }
        await approve()
        await waitUntil { app.sheet == nil && app.nav.top is AppScreenChatThread }
        XCTAssertNil(app.sheet)
        XCTAssertEqual((app.nav.top as? AppScreenChatThread)?.channelId, "offtopicdemochannel0000001")
        XCTAssertNil(app.nav.afterLogin)
    }

    /// A sheet the reader opened meanwhile is not the login's: it stays.
    func testASignInByLinkLeavesOtherSheets() async throws {
        let app = container()
        app.sheet = .customiseFilters
        try deliver(emailLink("spike-alice"), to: app)
        await waitUntil { self.env.authLinks.current.prompt != nil }
        await approve()
        await waitUntil { self.env.session.current.username == "spike-alice" && self.env.authLinks.current.navigation == nil }
        XCTAssertEqual(app.sheet?.id, "customise")
    }

    /// The first launch: the link waits for the terms, then asks.
    func testTheEmailLinkWaitsForTheTerms() async throws {
        let app = container(LaunchOptions(fakeData: true, showWelcome: true))
        XCTAssertFalse(app.termsAccepted)
        let link = try emailLink("spike-alice")
        try deliver(link, to: app)
        XCTAssertEqual(app.linkAfterTerms?.0, link)
        XCTAssertNil(env.authLinks.current.prompt)
        app.acceptTerms()
        await waitUntil { self.env.authLinks.current.prompt != nil }
        XCTAssertTrue(env.authLinks.current.prompt is LinkPromptCodeLogin)
        await approve()
        await waitUntil { self.env.session.current.username != nil }
        XCTAssertEqual(env.session.current.username, "spike-alice")
    }

    /// In a post or a chat the same link signs nobody in, and is no page of the browser sheet either.
    func testTheEmailLinkInAPostOrAChatIsRefused() async throws {
        let app = container()
        let link = try emailLink("spike-alice").absoluteString
        let target = try XCTUnwrap(SafeTarget.shared.external(url: link))
        for tap in [{ app.handleBodyLink(target) }, { app.handle(target) }, { app.openChatLink(link) }] {
            tap()
            await waitUntil { self.env.authLinks.current.prompt != nil }
            XCTAssertEqual((env.authLinks.current.prompt as? LinkPromptRefused)?.title, AuthLinkModel.companion.GRANT_REFUSED_TITLE)
            XCTAssertNil(app.linkSheet)
            XCTAssertNil(app.sheet)
            env.authLinks.dismiss()
        }
    }

    /// The website's own logins are no links of the app: whatever hands one over, its page opens in the browser.
    func testTheWebsitesOwnLoginsAskNothing() async throws {
        let app = container()
        for path in ["auth?code=abc&state=xyz", "auth/app?username=spike-alice&code=abc&state=xyz", "auth/hs-callback?code=abc", "auth/keychain-mobile", "auth/keychain-sign"] {
            let url = try XCTUnwrap(URL(string: "https://ecency.com/\(path)"))
            app.sheet = nil
            try deliver(url, to: app)
            XCTAssertEqual(app.sheet?.id, "browser:\(url.absoluteString)")
        }
        try? await Task.sleep(nanoseconds: 200_000_000)
        XCTAssertNil(env.authLinks.current.prompt)
    }

    func testAuthTransferCopyFollowsTheStoredMethod() {
        let key = LinkPromptAuthTransfer(username: "spike-alice", accountStored: true, storedMethod: .key)
        let hiveAuth = LinkPromptAuthTransfer(username: "spike-alice", accountStored: true, storedMethod: .hiveauth)
        XCTAssertTrue(AccountCopy.shared.authTransferStored(username: key.username, method: key.storedMethod).contains("keys stay"))
        XCTAssertTrue(AccountCopy.shared.authTransferStored(username: hiveAuth.username, method: hiveAuth.storedMethod).contains("HiveSigner instead"))
        XCTAssertEqual(AccountCopy.shared.authTransferStored(username: "x", method: nil), "")
    }

    func testTheWalletOpensOncePerRequest() async throws {
        env.session.startHiveAuth(usernameInput: "spike-alice")
        await waitUntil { env.session.current.hiveAuth?.step == .waiting }
        XCTAssertEqual(env.session.current.hiveAuth?.openWallet, true)
        env.session.walletOpened()
        XCTAssertEqual(env.session.current.hiveAuth?.openWallet, false)
        env.session.cancelHiveAuth()
    }
}

/// The opening app of each delivered link, as the scene delegate records it (#3641).
@MainActor
final class LinkSourcesTests: XCTestCase {
    /// Two deliveries of the same text before either is handled: each handling takes its own delivery's sender, so
    /// one from an app iOS did not name is never credited with a later delivery's sender, nor the other way round.
    func testEachDeliveryOfTheSameLinkKeepsItsOwnSender() {
        let url = URL(string: "ecency://auth-request?client_id=ecency.app&test=\(UUID().uuidString)")!
        LinkSources.record(url: url, source: nil)
        LinkSources.record(url: url, source: "com.ecency.waves")
        XCTAssertNil(LinkSources.take(url), "the first delivery came from an app iOS did not name")
        XCTAssertEqual(LinkSources.take(url), "com.ecency.waves")
        XCTAssertNil(LinkSources.take(url))
    }
}
