import XCTest

/// #3778: controls are at least as large as in RN 3.x and Apple's 44 point touch target (README "Accessibility", iOS):
/// every button on the post with comments, the wallet, an asset's details and a chat thread; the comment and wave
/// rows' vote chevron (24 points, RN upvoteButton) and avatar (40 points, RN commentView); a comment's vote count
/// opens its voters. Runs on fake data.
final class ControlSizeUITests: XCTestCase {
    /// Buttons that may be smaller than 44 by 44 points, by identifier, each with its reason: the two text links of a
    /// card's or comment's byline, the author's name above the community or category, each one line of text tall
    /// (WCAG 2.5.8's inline exception: their size is the line's; RN draws the same byline). The avatar beside them
    /// opens the same profile and is a 44 point target.
    static let inlineLinks: [String: String] = [
        "card-author-name": "the byline's author name, a text link one line tall",
        "card-category": "the byline's community or category under the name, a text link one line tall",
    ]

    private func launch(_ extra: [String]) -> XCUIApplication {
        continueAfterFailure = true
        let app = XCUIApplication()
        app.launchArguments += ["-fakeData", "YES", "-seedAccounts", "YES"] + extra
        app.launch()
        return app
    }

    private func element(_ app: XCUIApplication, _ id: String) -> XCUIElement {
        app.descendants(matching: .any).matching(identifier: id).firstMatch
    }

    /// Every button wholly in the window (less the status bar) and not in the allowlist that is smaller than 44 by 44,
    /// and every two such buttons whose frames overlap (a grown touch area must not cover its neighbour's). Left out:
    /// the system's navigation and tab bars (out of scope, #3778), and a button holding other buttons (a VoiceOver
    /// stop over several controls, such as a comment's author line: its parts are the touch targets).
    private func smallButtons(_ app: XCUIApplication) throws -> [String] {
        let window = app.windows.firstMatch.frame
        let visible = CGRect(x: window.minX, y: window.minY + 54, width: window.width, height: window.height - 54)
        var found: [String] = []
        var targets: [(String, CGRect)] = []
        func describe(_ node: XCUIElementSnapshot) -> String {
            "'\(node.identifier)' '\(node.label)' \(Int(node.frame.width))x\(Int(node.frame.height)) at \(node.frame.origin)"
        }
        func holdsButtons(_ node: XCUIElementSnapshot) -> Bool {
            node.children.contains { $0.elementType == .button || holdsButtons($0) }
        }
        func walk(_ node: XCUIElementSnapshot) {
            if node.elementType == .navigationBar || node.elementType == .tabBar || node.elementType == .keyboard { return }
            if node.elementType == .button, node.isEnabled, visible.contains(node.frame), Self.inlineLinks[node.identifier] == nil,
               !holdsButtons(node) {
                if node.frame.width < 44 - 0.5 || node.frame.height < 44 - 0.5 { found.append(describe(node)) }
                targets.append((describe(node), node.frame))
            }
            node.children.forEach(walk)
        }
        walk(try app.snapshot())
        for (i, a) in targets.enumerated() {
            for b in targets[(i + 1)...] {
                let overlap = a.1.intersection(b.1)
                // a label inside its button reads as a button of the same frame
                if !overlap.isNull, overlap.width > 0.5, overlap.height > 0.5, a.1 != b.1, !a.1.contains(b.1), !b.1.contains(a.1) {
                    found.append("overlap \(a.0) and \(b.0)")
                }
            }
        }
        return found
    }

    private func assertNoSmallButtons(_ app: XCUIApplication, _ screen: String, file: StaticString = #filePath, line: UInt = #line) throws {
        let small = try smallButtons(app)
        XCTAssertTrue(small.isEmpty, "\(screen): buttons under 44 x 44 pt or overlapping:\n" + small.joined(separator: "\n"), file: file, line: line)
    }

    func testThePostWithCommentsHasNoButtonUnder44Points() throws {
        let app = launch(["-openPost", "spike-alice/fake-post-1"])
        XCTAssertTrue(element(app, "post-title").waitForExistence(timeout: 25))
        try assertNoSmallButtons(app, "post top")
        let reply = app.buttons["reply-comment"].firstMatch
        for _ in 0..<8 where !reply.exists || !reply.isHittable { app.swipeUp() }
        XCTAssertTrue(reply.waitForExistence(timeout: 10), "the comments show")
        try assertNoSmallButtons(app, "post comments")
        app.swipeUp()
        try assertNoSmallButtons(app, "post comments, further down")
    }

    func testTheWalletAndAnAssetHaveNoButtonUnder44Points() throws {
        let app = launch(["-startTab", "WALLET"])
        let hive = app.buttons["asset-HIVE"]
        XCTAssertTrue(hive.waitForExistence(timeout: 30))
        try assertNoSmallButtons(app, "wallet")
        hive.tap()
        XCTAssertTrue(app.buttons["action-transfer"].waitForExistence(timeout: 20), app.debugDescription)
        try assertNoSmallButtons(app, "asset details")
    }

    /// RN assetDetails actionsContainer: the actions wrap onto lines and each line's actions grow to fill it
    /// (flexGrow 1), so every line runs edge to edge.
    func testAnAssetsActionsFillTheirLines() {
        let app = launch(["-startTab", "WALLET"])
        XCTAssertTrue(app.buttons["asset-HIVE"].waitForExistence(timeout: 30))
        app.buttons["asset-HIVE"].tap()
        XCTAssertTrue(app.buttons["action-transfer"].waitForExistence(timeout: 20), app.debugDescription)
        let actions = app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH 'action-'")).allElementsBoundByIndex.map(\.frame)
        XCTAssertGreaterThan(actions.count, 1, app.debugDescription)
        let left = actions.map(\.minX).min() ?? 0, right = actions.map(\.maxX).max() ?? 0
        for line in Dictionary(grouping: actions, by: { Int($0.midY.rounded()) }).values {
            let sorted = line.sorted { $0.minX < $1.minX }
            XCTAssertEqual(sorted.first?.minX ?? 0, left, accuracy: 1, "a line starts at the row's leading edge: \(sorted)")
            XCTAssertEqual(sorted.last?.maxX ?? 0, right, accuracy: 1, "a line ends at the row's trailing edge: \(sorted)")
        }
    }

    func testAChatThreadHasNoButtonUnder44Points() throws {
        let app = launch(["-openScreen", "chat:ch-group:G"])
        let composer = element(app, "chat-composer")
        XCTAssertTrue(composer.waitForExistence(timeout: 20))
        composer.focusAndType("hello sizes")
        app.buttons["chat-send"].tap()
        let mine = app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH 'chat-message-actions-'")).firstMatch
        XCTAssertTrue(mine.waitForExistence(timeout: 10), "an own message shows")
        // a reaction under the own message: its pill's touch area must not reach the options button's (a tap there
        // would toggle the reaction)
        let row = String(mine.identifier.dropFirst("chat-message-actions-".count))
        mine.tap()
        XCTAssertTrue(app.buttons["chat-quick-+1"].waitForExistence(timeout: 5))
        app.buttons["chat-quick-+1"].tap()
        let pill = app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH %@", "chat-reaction-\(row)-")).firstMatch
        XCTAssertTrue(pill.waitForExistence(timeout: 10), "the reaction shows under the message")
        try assertNoSmallButtons(app, "chat thread")
        XCTAssertFalse(pill.frame.intersects(mine.frame.insetBy(dx: 0.5, dy: 0.5)), "options \(mine.frame), reaction \(pill.frame)")
        XCTAssertGreaterThanOrEqual(mine.frame.width, 44, "own message options \(mine.frame)")
        XCTAssertGreaterThanOrEqual(mine.frame.height, 44, "own message options \(mine.frame)")
    }

    /// The drawn width inside a button (the vote chevron, an avatar): the columns whose pixels differ from the
    /// button's corner.
    private func drawnWidth(_ button: XCUIElement) -> CGFloat {
        let image = button.screenshot().image
        guard let cg = image.cgImage else { return 0 }
        let width = cg.width, height = cg.height
        var bytes = [UInt8](repeating: 0, count: width * height * 4)
        bytes.withUnsafeMutableBytes { buffer in
            let context = CGContext(data: buffer.baseAddress, width: width, height: height, bitsPerComponent: 8, bytesPerRow: width * 4,
                                    space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue)
            context?.draw(cg, in: CGRect(x: 0, y: 0, width: width, height: height))
        }
        let corner = Array(bytes[0..<3])
        var minX = width, maxX = -1
        for y in 0..<height {
            for x in 0..<width {
                let i = (y * width + x) * 4
                if (0..<3).contains(where: { abs(Int(bytes[i + $0]) - Int(corner[$0])) > 40 }) {
                    minX = min(minX, x); maxX = max(maxX, x)
                }
            }
        }
        guard maxX >= minX else { return 0 }
        return CGFloat(maxX - minX + 1) / image.scale
    }

    func testCommentRowsDrawA24PointChevronAndA40PointAvatar() {
        let app = launch(["-openPost", "spike-alice/fake-post-1"])
        XCTAssertTrue(element(app, "post-title").waitForExistence(timeout: 25))
        let reply = app.buttons["reply-comment"].firstMatch
        for _ in 0..<8 where !reply.exists || !reply.isHittable { app.swipeUp() }
        XCTAssertTrue(reply.waitForExistence(timeout: 10), "the comments show")
        // the comment's avatar: the nearest above its reply button
        let avatar = app.buttons.matching(identifier: "author-avatar").allElementsBoundByIndex
            .filter { $0.frame.maxY < reply.frame.minY }.max { $0.frame.minY < $1.frame.minY }
        XCTAssertNotNil(avatar, app.debugDescription)
        if let avatar {
            // 40 points and its 1 point ring, half of it outside
            XCTAssertEqual(drawnWidth(avatar), 41, accuracy: 1.5, "comment avatar, button \(avatar.frame)")
        }
        // the comment's vote is the hittable one nearest above its reply button
        let vote = app.buttons.matching(identifier: "vote-button").allElementsBoundByIndex
            .filter { $0.isHittable && $0.frame.midY <= reply.frame.maxY && $0.frame.midY >= reply.frame.minY }.first
        XCTAssertNotNil(vote, "the comment's vote button")
        if let vote { XCTAssertGreaterThanOrEqual(drawnWidth(vote), 22, "comment chevron, button \(vote.frame)") }
    }

    func testWaveRowsDrawA24PointChevronAndA40PointAvatar() {
        let app = launch(["-startTab", "WAVES"])
        let wave = element(app, "wave-spike-carol-wave-one")
        XCTAssertTrue(wave.waitForExistence(timeout: 20))
        let avatar = wave.buttons["wave-avatar"]
        XCTAssertEqual(drawnWidth(avatar), 41, accuracy: 1.5, "wave avatar, button \(avatar.frame)")
        XCTAssertGreaterThanOrEqual(drawnWidth(wave.buttons["vote-button"].firstMatch), 22, "wave chevron")
    }

    /// RN commentView: the vote count opens the voters when there are votes (`isClickable={_totalVotes > 0}`).
    func testACommentsVoteCountOpensItsVoters() {
        let app = launch(["-openPost", "spike-alice/fake-post-1"])
        XCTAssertTrue(element(app, "post-title").waitForExistence(timeout: 25))
        let count = app.buttons["comment-voters"].firstMatch
        for _ in 0..<8 where !count.exists || !count.isHittable { app.swipeUp() }
        XCTAssertTrue(count.waitForExistence(timeout: 10), "a comment's vote count is a button")
        count.tap()
        XCTAssertTrue(element(app, "voters-screen").waitForExistence(timeout: 10), app.debugDescription)
    }
}
