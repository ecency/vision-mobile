import EcencyCore
import SwiftUI
import XCTest
@testable import EcencyApp

/// Pure helpers of the Waves screens and the shared waves pieces as Swift sees them.
@MainActor
final class WavesTests: XCTestCase {
    func testSourcesAndLinksBridge() {
        XCTAssertEqual(Waves.shared.SOURCE_OPTIONS.map(\.label), ["Shorts", "Waves", "Threads", "Snaps", "Moments", "Speaks"])
        XCTAssertEqual(Waves.shared.composeText(url: "https://ecency.com/waves?text=Hello%20world"), "Hello world")
        XCTAssertNil(Waves.shared.composeText(url: "https://example.com/waves?text=x"))
        XCTAssertEqual(ContentLinks.shared.entry(url: "https://ecency.com/waves")?.tab, .waves)
        let thread = ContentLinks.shared.entry(url: "https://ecency.com/waves/spike-alice/wave-1")?.screens.first as? AppScreenPost
        XCTAssertEqual(thread?.author, "spike-alice")
        XCTAssertEqual(thread?.permlink, "wave-1")
    }

    func testComposerStateDrivesTheSheet() {
        let empty = WaveComposeState(text: "", imageUrl: nil, isAttaching: false, isSending: false, error: nil, errorTitle: "", sent: nil, username: "spike-alice", prefillSeq: 0, clipboardChip: false, poll: nil, videoEmbedUrl: nil, videoThumbUrl: nil, isVideoUploading: false, authorityPrompt: false, unsentImage: nil)
        XCTAssertEqual(empty.counter, "0/250")
        XCTAssertFalse(empty.showsShortHint)
        XCTAssertTrue(empty.canPublish)
        XCTAssertFalse(empty.publishEnabled, "nothing to publish: PUBLISH is off and looks it")
        let long = empty.doCopy(text: String(repeating: "x", count: 251), imageUrl: nil, isAttaching: false, isSending: false, error: nil, errorTitle: "", sent: nil, username: "spike-alice", prefillSeq: 0, clipboardChip: false, poll: nil, videoEmbedUrl: nil, videoThumbUrl: nil, isVideoUploading: false, authorityPrompt: false, unsentImage: nil)
        XCTAssertTrue(long.lengthExceeded)
        XCTAssertFalse(long.canPublish)
        let short = empty.doCopy(text: "Thank you", imageUrl: nil, isAttaching: false, isSending: false, error: nil, errorTitle: "", sent: nil, username: "spike-alice", prefillSeq: 0, clipboardChip: false, poll: nil, videoEmbedUrl: nil, videoThumbUrl: nil, isVideoUploading: false, authorityPrompt: false, unsentImage: nil)
        XCTAssertTrue(short.showsShortHint)
        XCTAssertTrue(short.publishEnabled)
        // RN quick post video: PUBLISH waits for the upload, and the video button is off with a video attached
        XCTAssertTrue(empty.canAddVideo)
        let uploading = empty.doCopy(text: "A short", imageUrl: nil, isAttaching: false, isSending: false, error: nil, errorTitle: "", sent: nil, username: "spike-alice", prefillSeq: 0, clipboardChip: false, poll: nil,
                                     videoEmbedUrl: nil, videoThumbUrl: nil, isVideoUploading: true, authorityPrompt: false, unsentImage: nil)
        XCTAssertFalse(uploading.canPublish)
        XCTAssertFalse(uploading.canAddVideo)
        let attached = empty.doCopy(text: "A short", imageUrl: nil, isAttaching: false, isSending: false, error: nil, errorTitle: "", sent: nil, username: "spike-alice", prefillSeq: 0, clipboardChip: false, poll: nil,
                                    videoEmbedUrl: "https://play.3speak.tv/embed?v=spike-alice/vid123", videoThumbUrl: nil, isVideoUploading: false, authorityPrompt: false, unsentImage: nil)
        XCTAssertTrue(attached.canPublish)
        XCTAssertFalse(attached.canAddVideo)
        XCTAssertEqual(WavePublish.shared.body(text: "A short", imageUrl: "https://images.ecency.com/a.png", videoEmbedUrl: attached.videoEmbedUrl),
                       "A short\n\nhttps://play.3speak.tv/embed?v=spike-alice/vid123")
        XCTAssertEqual(WavePublish.shared.videoLinkPermlink(body: "x https://play.3speak.tv/embed?v=spike-alice/vid123"), "vid123")
    }

    func testPagingAsksForMoreNearTheEndOnly() {
        let idle = WavesFeedState(items: [], isLoading: false, isRefreshing: false, isLoadingMore: false, endReached: false, error: nil, loaded: true, pages: 1, needsLogin: false)
        XCTAssertTrue(WavesPaging.canLoadMore(idle))
        let ended = WavesFeedState(items: [], isLoading: false, isRefreshing: false, isLoadingMore: false, endReached: true, error: nil, loaded: true, pages: 1, needsLogin: false)
        XCTAssertFalse(WavesPaging.canLoadMore(ended))
        XCTAssertFalse(WavesPaging.shouldLoadMore(appearing: PostKey(author: "a", permlink: "b"), in: idle))
    }

    /// The reels on screen, with [server] in place of Ecency's. None plays and no picture loads, so nothing reaches the network.
    private func showReels(_ server: ReelPages) throws -> ShortsModel {
        let store = KeychainSecureStore(service: "app.esteem.mobile.ios.tests.waves")
        try store.wipe()
        let env = AppEnvironment(
            api: try EcencyApi(nodes: ["https://fake-hive.invalid"], transport: FakeHiveTransport()),
            vault: KeyVaultAsync(vault: KeyVault(store: store)),
            renderer: PostBodyRendererCompanion.shared.`default`(proxyBase: ImageProxy.companion.DEFAULT_BASE),
            dispatchers: AppDispatchers.companion.platform(),
            proxyBase: ImageProxy.companion.DEFAULT_BASE,
            debugKeyImport: true,
            nowMillis: { KotlinLong(value: Int64(Date().timeIntervalSince1970 * 1000)) },
            security: SecurityConfig(pinIterations: 16, lockTimeoutMillis: 60_000, monotonicMillis: { KotlinLong(value: 0) }),
            legacy: nil,
            auth: AuthServices(http: server, sockets: AuthServices.companion.offline().sockets)
        )
        var options = LaunchOptions()
        options.fakeData = true
        let app = AppContainer(env: env, options: options)
        let waves = WavesStore(env: env)
        ImageLoader.shared.setFetch { _ in nil }
        let window = UIWindow(frame: CGRect(x: 0, y: 0, width: 320, height: 480))
        window.rootViewController = UIHostingController(rootView: ShortsReelsView(shorts: waves.shorts())
            .environment(\.scenePhase, .inactive).environmentObject(app).environmentObject(app.session).environmentObject(app.votes))
        window.makeKeyAndVisible()
        addTeardownBlock { @MainActor in
            window.isHidden = true
            ImageLoader.shared.setFetch(ImageLoader.networkFetch)
            AppContainer.forgetSavedNavigation()
            withExtendedLifetime(waves) {} // it owns the model
        }
        return waves.model.shorts()
    }

    /// Runs until [done], and on for what must not follow.
    private func wait(until done: () -> Bool) {
        let end = Date() + 10
        while !done(), Date() < end { RunLoop.main.run(until: Date() + 0.02) }
        RunLoop.main.run(until: Date() + 0.3)
    }

    /// Why reels did not load is said, and again when a Retry failed too.
    func testReelsThatDidNotLoadSaySo() throws {
        AnnouncementLog.seen = [:]
        var said: [String] = []
        let saved = Announce.sink
        Announce.sink = { said.append($0) }
        defer { Announce.sink = saved }
        let model = try showReels(ReelPages())
        wait { !said.isEmpty }
        XCTAssertEqual(said, ["Network error. Please check your connection and try again."])
        model.retry()
        wait { said.count > 1 }
        XCTAssertEqual(said.count, 2)
    }

    /// From the last reel but one on the next page is asked for, also after one that has none to show and after a refresh.
    func testTheNextReelsFollowAPageWithoutAnyAndARefresh() throws {
        let server = ReelPages()
        server.pages = ["": ReelPages.page(["one", "two"], next: "a"), "a": ReelPages.page([], next: "b")]
        let model = try showReels(server)
        wait { server.asked.count == 3 }
        XCTAssertEqual(server.asked, ["", "a", "b"], "the third page did not load")
        server.pages["b"] = "[\(ReelPages.row("three", reel: true, cursor: "c"))]"
        model.refresh()
        wait { server.asked.count == 6 }
        XCTAssertEqual(server.asked, ["", "a", "b", "", "a", "b"], "nothing is asked for past the end")
    }

    func testReelCaptionAndPlaybackBridge() {
        XCTAssertEqual(ShortCaption.shared.of(title: "", body: "Clip ▶️ https://play.3speak.tv/embed?v=a/b"), "Clip")
        let state = ShortsState(items: [], isLoading: false, isRefreshing: false, isLoadingMore: false, endReached: false, error: nil, loaded: true, pages: 1,
                                activeKey: PostKey(author: "a", permlink: "b"), focused: false, playback: [:], muted: false, revealed: [])
        XCTAssertNil(state.playingKey, "nothing plays while the tab is not focused")
        XCTAssertTrue(state.playbackOf(key: PostKey(author: "a", permlink: "b")) is ShortPlaybackLoading)
    }
}

/// Ecency's answers for the reels, by the cursor a page is asked for with (the first one: ""); any other call and a page
/// that is not there fail.
private final class ReelPages: NSObject, AuthHttp {
    var pages: [String: String] = [:]
    private(set) var asked: [String] = []

    func send(request: AuthHttpRequest, completionHandler: @escaping (HttpResult?, Error?) -> Void) {
        DispatchQueue.main.async { [self] in
            var page: String?
            if request.url.contains("/waves/shorts") {
                let cursor = URLComponents(string: request.url)?.queryItems?.first { $0.name == "cursor" }?.value ?? ""
                asked.append(cursor)
                page = pages[cursor]
            }
            completionHandler(HttpResult(status: page == nil ? 503 : 200, body: page ?? ""), nil)
        }
    }

    /// A full page of 20 rows, [reels] and others: another page follows, asked for with [next].
    static func page(_ reels: [String], next: String) -> String {
        let rows = (reels.count..<20).map { row("no-reel-\(next)-\($0)", reel: false, cursor: next) }
        return "[" + (reels.map { row($0, reel: true, cursor: next) } + rows).joined(separator: ",") + "]"
    }

    static func row(_ permlink: String, reel: Bool, cursor: String) -> String {
        let video = #","video":{"platform":"3speak","author":"spike-carol","permlink":"\#(permlink)","embed_url":"https://play.3speak.tv/embed?v=spike-carol/\#(permlink)"}"#
        return #"{"id":1,"author":"spike-carol","permlink":"\#(permlink)","title":"","body":"","json_metadata":{},"timestamp":"2026-10-06T11:00:00+00:00","host":"ecency.waves","_cursor":"\#(cursor)"\#(reel ? video : "")}"#
    }
}
