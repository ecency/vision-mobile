import EcencyCore
import XCTest
@testable import EcencyApp

/// What a post editor (or a conversation) works on stays while its place in the navigation does, also when the app lock takes its views
/// away (Android: `StackEntry`, RecreationTest).
@MainActor
final class EditorWorkTests: XCTestCase {
    private let service = "app.esteem.mobile.ios.tests.editorwork"
    private var clock: Int64 = 0
    private var env: AppEnvironment!
    private var app: AppContainer!
    private var watchers: [Closeable] = []

    override func setUp() async throws {
        let store = KeychainSecureStore(service: service)
        try store.wipe()
        AppContainer.forgetSavedNavigation()
        let vault = KeyVault(store: store)
        try vault.save(account: VaultAccount(
            username: "spike-editor", authType: .postingKey, postingKey: "5Jdummy", activeKey: nil,
            memoKey: nil, accessToken: nil, hiveAuthKey: nil, hiveAuthToken: nil, hiveAuthExpiry: 0
        ))
        try vault.setCurrentUsername(username: "spike-editor")
        try PinLock(vault: vault, iterations: 16).setPin(pin: "1234")
        env = AppEnvironment(
            api: try EcencyApi(nodes: ["https://fake-hive.invalid"], transport: FakeHiveTransport()),
            vault: KeyVaultAsync(vault: vault),
            renderer: PostBodyRendererCompanion.shared.`default`(proxyBase: ImageProxy.companion.DEFAULT_BASE),
            dispatchers: AppDispatchers.companion.platform(),
            proxyBase: ImageProxy.companion.DEFAULT_BASE,
            debugKeyImport: true,
            nowMillis: { KotlinLong(value: Int64(Date().timeIntervalSince1970 * 1000)) },
            security: SecurityConfig(pinIterations: 16, lockTimeoutMillis: 60_000, monotonicMillis: { [unowned self] in KotlinLong(value: self.clock) }),
            legacy: nil,
            auth: AuthServices.companion.offline()
        )
        app = AppContainer(env: env, options: LaunchOptions())
    }

    /// Unlocked and signed in. Called by the tests: the main thread cannot be waited for inside an async set-up.
    private func start() {
        env.appLock.start()
        wait { $0.isLocked }
        unlock()
        let end = Date().addingTimeInterval(10)
        while !app.session.state.isLoggedIn, Date() < end { RunLoop.main.run(until: Date().addingTimeInterval(0.05)) }
    }

    override func tearDown() async throws {
        watchers.forEach { $0.close() }
        AppContainer.forgetSavedNavigation()
        try KeychainSecureStore(service: service).wipe()
    }

    private func wait(_ condition: @escaping (AppLockState) -> Bool) {
        let done = expectation(description: "lock state")
        var fulfilled = false
        watchers.append(env.appLock.watch { s in
            if !fulfilled, condition(s) { fulfilled = true; done.fulfill() }
        })
        wait(for: [done], timeout: 10)
    }

    private func unlock() {
        for d in "1234" { env.appLock.enterDigit(digit: Int32(String(d))!) }
        wait { $0.loaded && !$0.hidesContent }
    }

    private func openEditor() throws -> (NavItem, EditorWork) {
        app.push(AppScreenEditor.companion.of(arg: "draft:d1"))
        let item = try XCTUnwrap(app.nav.stack.last)
        let args = try XCTUnwrap(item.screen as? AppScreenEditor).args
        return (item, app.editorWork(item.id, args: args))
    }

    func testAnEditorsWorkIsKeptUntilTheEditorIsLeft() throws {
        start()
        let (item, work) = try openEditor()
        let args = work.model.args
        app.push(AppScreenDrafts(tab: 0))
        XCTAssertTrue(app.editorWork(item.id, args: args) === work, "another screen over it")
        app.path = Array(app.path.dropLast())
        XCTAssertTrue(app.editorWork(item.id, args: args) === work)
        app.path = Array(app.path.dropLast())
        XCTAssertFalse(app.editorWork(item.id, args: args) === work, "left: a new editor starts afresh")
    }

    /// Beside its list or, after a turn or a fold, in front of it: the same conversation, with what is typed in it.
    func testAConversationAndAPostGoOnAfterATurn() throws {
        start()
        app.fit(width: 1000)
        app.selectTab(.chats)
        app.push(AppScreenChatThread(channelId: "ch-ecency", type: "O"), fromList: true)
        let item = try XCTUnwrap(app.nav.pane.last)
        let make = { Observed(self.env.chat.threadModel(channelId: "ch-ecency", type: "O"), ownsModel: true) }
        let chat = app.work(item.id, make)
        (chat.model as! ChatThreadModel).setText(text: "half a sen")
        app.fit(width: 669)
        XCTAssertEqual(app.nav.stack.last?.id, item.id)
        XCTAssertTrue(app.work(item.id, make) === chat)
        app.fit(width: 1000)
        XCTAssertTrue(app.work(item.id, make) === chat)
        // another conversation takes its place: the words wait for this one
        app.push(AppScreenChatThread(channelId: "ch-dm-alice", type: "D"), fromList: true)
        XCTAssertFalse(app.work(item.id, make) === chat)
        let again = env.chat.threadModel(channelId: "ch-ecency", type: "O")
        again.setActive(on: true)
        XCTAssertEqual(again.current.text, "half a sen")
        again.close()
    }

    /// From the moment it was chosen, as for the upload that follows: the post would go out without it (Android: `UploadsModel.launch`).
    func testAPostWaitsForAPictureThatIsStillBeingRead() throws {
        start()
        let (_, work) = try openEditor()
        let file = FileManager.default.temporaryDirectory.appendingPathComponent("\(UUID().uuidString).png")
        try XCTUnwrap(UIGraphicsImageRenderer(size: CGSize(width: 8, height: 8)).image { $0.fill(CGRect(x: 0, y: 0, width: 8, height: 8)) }.pngData()).write(to: file)
        defer { try? FileManager.default.removeItem(at: file) }
        var waited: Int32?
        MediaFileImporter.finish(.editor, urls: [file], onImages: { _, images in
            XCTAssertEqual(images.count, 1)
            waited = work.model.current.uploading
        }, onVideo: { _, _ in }, onReading: work.uploader.reading)
        XCTAssertEqual(work.model.current.uploading, 1)
        let end = Date().addingTimeInterval(10)
        while work.model.current.uploading > 0, Date() < end { RunLoop.main.run(until: Date().addingTimeInterval(0.05)) }
        XCTAssertEqual(waited, 1, "until it was handed over")
        XCTAssertEqual(work.model.current.uploading, 0)
    }

    /// The Files importer closed without a file is no picture that could not be read; one that cannot be read is said once.
    func testOnlyAPictureThatCannotBeReadIsAFailedPicture() throws {
        start()
        let (_, work) = try openEditor()
        func finish(_ urls: [URL]?) {
            var answered = false
            MediaFileImporter.finish(.editor, urls: urls, onImages: { _, images in work.uploadFiles(images); answered = true }, onVideo: { _, _ in })
            let end = Date().addingTimeInterval(10)
            while !answered, Date() < end { RunLoop.main.run(until: Date().addingTimeInterval(0.05)) }
            RunLoop.main.run(until: Date().addingTimeInterval(0.1))
        }
        let before = MediaLoading.shared.message
        finish(nil)
        XCTAssertNil(env.ui.current.toast)
        XCTAssertEqual(MediaLoading.shared.message, before)

        let file = FileManager.default.temporaryDirectory.appendingPathComponent("\(UUID().uuidString).png")
        try Data("not a picture".utf8).write(to: file)
        defer { try? FileManager.default.removeItem(at: file) }
        finish([file])
        XCTAssertNil(env.ui.current.toast)
        XCTAssertEqual(MediaLoading.shared.message, UiCopy.shared.INVALID_IMAGE)
    }

    func testTheOpenSheetAndWhatItHoldsStayUnderTheLock() throws {
        start()
        let (_, work) = try openEditor()
        work.sheet = .link
        let form = work.hold { SheetForm("typed") }
        env.appLock.onBackground()
        clock += 60_000
        env.appLock.onForeground()
        XCTAssertTrue(env.appLock.current.hidesContent)
        // SwiftUI closes the sheet with its screen
        work.openSheet.wrappedValue = nil
        XCTAssertEqual(work.sheet, .link)
        XCTAssertTrue(work.hold { SheetForm("") } === form)
        unlock()
        work.openSheet.wrappedValue = nil
        XCTAssertNil(work.sheet, "closed by the user")
        work.sheet = .link
        XCTAssertFalse(work.hold { SheetForm("") } === form, "the next one starts empty")
    }
}
