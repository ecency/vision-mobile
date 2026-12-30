import EcencyCore
import UniformTypeIdentifiers
import XCTest
import WebKit
@testable import EcencyApp

/// The share extension's hand-over as the app reads it, and the platform screens as Swift sees the core.
@MainActor
final class PlatformTests: XCTestCase {
    private var root: URL!

    override func setUpWithError() throws {
        root = FileManager.default.temporaryDirectory.appendingPathComponent("share-tests-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
    }

    override func tearDownWithError() throws {
        try? FileManager.default.removeItem(at: root)
    }

    private func share(texts: [String], files: [String: Data], images: [String]) throws -> UUID {
        let id = UUID()
        let folder = root.appendingPathComponent(id.uuidString, isDirectory: true)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        for (name, data) in files { try data.write(to: folder.appendingPathComponent(name)) }
        try JSONSerialization.data(withJSONObject: ["texts": texts, "images": images]).write(to: folder.appendingPathComponent("share.json"))
        return id
    }

    /// RN eshare: an app that holds a picture in memory (its code names the screenshot sheet) hands over the object, not a file.
    func testAPictureHeldInMemoryIsSavedAsAPicture() throws {
        func image(_ orientation: UIImage.Orientation) throws -> UIImage {
            let format = UIGraphicsImageRendererFormat()
            format.scale = 1
            let drawn = UIGraphicsImageRenderer(size: CGSize(width: 8, height: 4), format: format).image { $0.fill(CGRect(x: 0, y: 0, width: 8, height: 4)) }
            return UIImage(cgImage: try XCTUnwrap(drawn.cgImage), scale: 1, orientation: orientation)
        }
        func saved(_ provider: NSItemProvider) -> String? {
            var name: String?
            let answered = expectation(description: "answered")
            SharedPicture.save(from: provider, into: root) { name = $0; answered.fulfill() }
            wait(for: [answered], timeout: 10)
            return name
        }
        // as the app reads it for the upload
        func size(_ name: String?) throws -> [Int32] {
            let picture = try XCTUnwrap(EditorImages.prepare(file: root.appendingPathComponent(XCTUnwrap(name)), name: nil, index: 0))
            return [picture.width, picture.height]
        }
        XCTAssertEqual(try size(saved(NSItemProvider(item: image(.up), typeIdentifier: UTType.image.identifier))), [8, 4])
        XCTAssertEqual(try size(saved(NSItemProvider(item: image(.right), typeIdentifier: UTType.image.identifier))), [4, 8], "a photo held upright stays upright")
        let file = root.appendingPathComponent("source.png")
        try XCTUnwrap(image(.up).pngData()).write(to: file)
        XCTAssertEqual(try size(saved(XCTUnwrap(NSItemProvider(contentsOf: file)))), [8, 4])
        XCTAssertNil(saved(NSItemProvider(item: "text" as NSString, typeIdentifier: UTType.image.identifier)), "no picture")
    }

    /// Pictures shared together keep the order they were chosen in, and five of them arrive while five can be read.
    func testSharedPicturesKeepTheirOrderAndAFailedOneGivesItsPlaceToTheNext() throws {
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        /// A picture [width] wide, by which the test knows it again, handed over after [delay]; no picture when it [fails].
        func provider(_ width: Int, after delay: TimeInterval = 0, fails: Bool = false) throws -> NSItemProvider {
            let size = CGSize(width: width, height: 4)
            let picture = UIGraphicsImageRenderer(size: size, format: format).pngData { $0.fill(CGRect(origin: .zero, size: size)) }
            let file = root.appendingPathComponent("source-\(width).png")
            try (fails ? Data("no picture".utf8) : picture).write(to: file)
            let provider = NSItemProvider()
            provider.registerFileRepresentation(forTypeIdentifier: UTType.png.identifier, fileOptions: [], visibility: .all) { answer in
                DispatchQueue.global().asyncAfter(deadline: .now() + delay) { answer(file, false, nil) }
                return nil
            }
            return provider
        }
        func saved(_ providers: [NSItemProvider]) throws -> [Int] {
            let folder = root.appendingPathComponent(UUID().uuidString, isDirectory: true)
            try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
            var names: [String] = []
            let answered = expectation(description: "answered")
            SharedPicture.save(providers, atMost: 5, into: folder) { names = $0; answered.fulfill() }
            wait(for: [answered], timeout: 10)
            XCTAssertEqual(try FileManager.default.contentsOfDirectory(atPath: folder.path).count, names.count, "no file nobody uses")
            return names.map { Int(UIImage(contentsOfFile: folder.appendingPathComponent($0).path)?.size.width ?? 0) }
        }
        XCTAssertEqual(try saved((1...6).map { try provider($0, after: 0.6 - Double($0) * 0.1) }), [1, 2, 3, 4, 5], "the last one is saved first")
        XCTAssertEqual(try saved((1...7).map { try provider($0, fails: $0 == 2) }), [1, 3, 4, 5, 6])
        XCTAssertEqual(try saved([provider(1, fails: true)]), [])
    }

    func testAShareFolderIsReadWithItsTextsAndImages() throws {
        let id = try share(texts: ["hello"], files: ["a.jpg": Data([1, 2, 3])], images: ["a.jpg"])
        let shared = ShareInbox.read(URL(string: "app.esteem.mobile.ios.share://inbox/\(id.uuidString)")!, root: root)
        XCTAssertEqual(shared?.texts, ["hello"])
        XCTAssertEqual(shared?.images.map(\.lastPathComponent), ["a.jpg"])
        XCTAssertTrue(ShareInbox.contains(shared!.images[0], root: root))
    }

    func testNothingOutsideTheFolderIsRead() throws {
        let outside = root.deletingLastPathComponent().appendingPathComponent("secret-\(UUID().uuidString).txt")
        try Data("secret".utf8).write(to: outside)
        defer { try? FileManager.default.removeItem(at: outside) }
        let id = try share(texts: [], files: [:], images: ["../\(outside.lastPathComponent)", "/etc/hosts", "share.json"])
        // a symlink inside the folder that points out of it is refused too
        let link = root.appendingPathComponent(id.uuidString).appendingPathComponent("link.jpg")
        try FileManager.default.createSymbolicLink(at: link, withDestinationURL: outside)
        try JSONSerialization.data(withJSONObject: ["texts": [String](), "images": ["../\(outside.lastPathComponent)", "/etc/hosts", "share.json", "link.jpg"]])
            .write(to: root.appendingPathComponent(id.uuidString).appendingPathComponent("share.json"))
        XCTAssertNil(ShareInbox.read(URL(string: "app.esteem.mobile.ios.share://inbox/\(id.uuidString)")!, root: root))
        XCTAssertFalse(ShareInbox.contains(outside, root: root))
        XCTAssertFalse(ShareInbox.contains(URL(fileURLWithPath: "/etc/hosts"), root: root))
    }

    func testOnlyWellFormedShareLinksAreRead() throws {
        let id = try share(texts: ["x"], files: [:], images: [])
        XCTAssertNil(ShareInbox.read(URL(string: "app.esteem.mobile.ios.share://inbox/../\(id.uuidString)")!, root: root))
        XCTAssertNil(ShareInbox.read(URL(string: "app.esteem.mobile.ios.share://other/\(id.uuidString)")!, root: root))
        XCTAssertNil(ShareInbox.read(URL(string: "app.esteem.mobile.ios.share://inbox/not-a-uuid")!, root: root))
        XCTAssertNil(ShareInbox.read(URL(string: "ecency://inbox/\(id.uuidString)")!, root: root))
        XCTAssertNotNil(ShareInbox.read(URL(string: "app.esteem.mobile.ios.share://inbox/\(id.uuidString)")!, root: root))
        XCTAssertTrue(ShareInbox.isShareLink(URL(string: "app.esteem.mobile.ios.share://inbox/x")!))
        XCTAssertFalse(ShareInbox.isShareLink(URL(string: "ecency://login")!))
    }

    func testOldSharesArePurged() throws {
        _ = try share(texts: ["x"], files: [:], images: [])
        ShareInbox.purge(now: Date().addingTimeInterval(ShareInbox.maxAge + 60), root: root)
        XCTAssertEqual(try FileManager.default.contentsOfDirectory(atPath: root.path).count, 0)
    }

    func testTheBridgeScriptUsesTheWebKitChannel() {
        let js = DappBridgeScript.shared.source(platform: .ios)
        XCTAssertTrue(js.contains("window.webkit.messageHandlers.\(DappBridgeScript.shared.CHANNEL)"))
        XCTAssertTrue(js.contains(DappBridgeScript.shared.RECEIVER))
        XCTAssertFalse(js.contains("ReactNativeWebView"))
    }

    func testAFramesMessageNeverReachesTheModel() {
        XCTAssertNil(DappWebViews.mainFrameBody(isMainFrame: false, body: "{}"))
        XCTAssertEqual(DappWebViews.mainFrameBody(isMainFrame: true, body: "{}"), "{}")
        XCTAssertNil(DappWebViews.mainFrameBody(isMainFrame: true, body: 42))
    }

    func testPlatformRoutesAreBuilt() {
        XCTAssertTrue(RouteName.dappBrowser.built && RouteName.qrScan.built)
        XCTAssertTrue(AppScreenCompanion.shared.of(route: .qrScan, arg: "") is AppScreenQrScan)
        XCTAssertTrue(AppScreenCompanion.shared.of(route: .dappBrowser, arg: "https://peakd.com") is AppScreenDappBrowser)
    }

    /// Review of #3706: a web view whose process ended reloads once, then shows the failed state; never a reload loop.
    func testAnEndedWebProcessReloadsOnceThenFails() {
        final class CountingWebView: WKWebView {
            var reloads = 0
            override func reload() -> WKNavigation? {
                reloads += 1
                return nil
            }
        }
        let view = CountingWebView(frame: .zero)
        var failed = 0
        let recovery = WebProcessRecovery { failed += 1 }
        recovery.ended(view)
        XCTAssertEqual(view.reloads, 1)
        XCTAssertEqual(failed, 0)
        recovery.ended(view)
        recovery.ended(view)
        XCTAssertEqual(view.reloads, 1, "no reload loop")
        XCTAssertEqual(failed, 2)
    }

    /// Review of #3706: the reload after an ended process that fails (offline) shows the failed state; a cancelled
    /// navigation or a failure outside the recovery does not.
    func testAFailedRecoveryReloadShowsTheFailedState() {
        let view = WKWebView(frame: .zero)
        var failed = 0
        let recovery = WebProcessRecovery { failed += 1 }
        recovery.failed(URLError(.notConnectedToInternet))
        XCTAssertEqual(failed, 0, "not recovering")
        recovery.ended(view)
        recovery.failed(URLError(.cancelled))
        XCTAssertEqual(failed, 0, "a cancelled navigation is a newer one")
        recovery.failed(URLError(.notConnectedToInternet))
        XCTAssertEqual(failed, 1)
        recovery.failed(URLError(.notConnectedToInternet))
        XCTAssertEqual(failed, 1, "once")
    }

}
