import XCTest

/// Two panes on a wide window (README "iPhone Duo", #3601): the user menu beside the list until something opens,
/// then the list and what it opened. Runs where the window has room for them (iPhone Duo's inner display held
/// sideways, NavState.PANES_MIN_WIDTH); a phone skips it, and the phone UI tests cover the phone's single column.
final class TwoPaneUITests: XCTestCase {
    private func launch(_ extra: [String]) throws -> XCUIApplication {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments += ["-fakeData", "YES", "-seedAccounts", "YES", "-homeFilter", "trending"] + extra
        app.launch()
        let window = app.windows.firstMatch
        XCTAssertTrue(window.waitForExistence(timeout: 20))
        try XCTSkipUnless(window.frame.width >= 840, "a phone-sized window (\(window.frame.width) pt) has one column")
        return app
    }

    private func element(_ app: XCUIApplication, _ id: String) -> XCUIElement {
        app.descendants(matching: .any)[id].firstMatch
    }

    func testTheUserMenuSitsBesideTheFeedUntilAPostOpensBesideIt() throws {
        let app = try launch([])
        let card = app.buttons.matching(identifier: "post-card").firstMatch
        XCTAssertTrue(card.waitForExistence(timeout: 20))
        XCTAssertTrue(element(app, "drawer-main").exists, "the user menu beside the feed")
        XCTAssertFalse(element(app, "drawer-scrim").exists, "a column, not the drawer over the tabs")
        XCTAssertFalse(element(app, "detail-pane").exists)

        card.tap()
        let pane = element(app, "detail-pane")
        XCTAssertTrue(pane.waitForExistence(timeout: 10))
        XCTAssertTrue(element(app, "post-views").waitForExistence(timeout: 15), "the post in the pane")
        XCTAssertTrue(card.exists, "the feed stays beside it")
        // the feed's own column (the tapped card reports the frame its open animation started from)
        XCTAssertLessThan(element(app, "feed-list").frame.maxX, pane.frame.minX + 1, "the feed on the leading side")
        XCTAssertFalse(element(app, "drawer-main").exists, "the menu closed")
        // the post's own actions are in the pane's header
        XCTAssertTrue(pane.descendants(matching: .any)["post-options"].firstMatch.exists)

        // the pane's menu button: the menu and the feed again
        element(app, "pane-menu").tap()
        XCTAssertTrue(element(app, "drawer-main").waitForExistence(timeout: 5))
        XCTAssertTrue(pane.wait(for: \.isHittable, toEqual: false, timeout: 5), "behind the menu, as it was left")
    }

    /// VoiceOver finds what is hidden in a screen that stays mounted: behind the menu nothing is, and what was typed is
    /// there again after it.
    func testNothingBehindTheUserMenuIsThereForAScreenReader() throws {
        let app = try launch(["-startTab", "CHATS", "-assistiveTechnology", "YES"])
        let row = element(app, "chat-row-ch-ecency")
        XCTAssertTrue(row.waitForExistence(timeout: 20))
        row.tap()
        let composer = element(app, "chat-composer")
        XCTAssertTrue(composer.waitForExistence(timeout: 10))
        composer.focusAndType("half a sen")
        element(app, "pane-menu").tap()
        XCTAssertTrue(element(app, "drawer-main").waitForExistence(timeout: 5))
        XCTAssertTrue(composer.waitForNonExistence(timeout: 5))
        XCTAssertTrue(element(app, "detail-pane").waitForNonExistence(timeout: 5))
        app.buttons["account-menu"].tap()
        XCTAssertTrue(composer.waitForExistence(timeout: 10))
        XCTAssertEqual(composer.value as? String, "half a sen")
    }

    func testWhatAPostOpensGoesOnInThePaneAndComesBack() throws {
        let app = try launch(["-openPost", "spike-alice/fake-post-1"])
        XCTAssertTrue(element(app, "post-views").waitForExistence(timeout: 20))
        XCTAssertTrue(element(app, "detail-pane").exists, "a link opens beside the feed as a tap does")
        XCTAssertFalse(element(app, "pane-back").exists, "nothing to go back to: the feed is beside it")
        // the post's title, which a phone shows in its navigation bar, heads the pane
        XCTAssertEqual(element(app, "pane-title").label, "@spike-alice")
        // the post header's author name, inside the pane (the feed card beside it has one too)
        let author = element(app, "detail-pane").buttons.matching(identifier: "card-author-name").firstMatch
        XCTAssertTrue(author.waitForExistence(timeout: 10))
        author.tap()
        // the quick profile (RN), then the full profile: pushed in the pane, over the post
        let full = element(app, "quick-full-profile")
        XCTAssertTrue(full.waitForExistence(timeout: 10))
        full.tap()
        XCTAssertTrue(element(app, "profile").waitForExistence(timeout: 10))
        XCTAssertTrue(element(app, "detail-pane").descendants(matching: .any)["profile"].firstMatch.exists, "in the pane")
        XCTAssertTrue(element(app, "pane-back").waitForExistence(timeout: 10), app.debugDescription)
        XCTAssertTrue(app.buttons.matching(identifier: "post-card").firstMatch.exists, "the feed stays")
        element(app, "pane-back").tap()
        XCTAssertTrue(element(app, "post-views").waitForExistence(timeout: 10))
    }

    func testAPostThePaneOpensGoesOnInThePaneWithABackToTheFirst() throws {
        // "Read next" in a post beside the feed: a list tap would replace the pane, this goes on in it
        let app = try launch(["-openPost", "spike-alice/fake-post-1", "-fakeSimilar", "YES"])
        let pane = element(app, "detail-pane")
        XCTAssertTrue(element(app, "post-views").waitForExistence(timeout: 20))
        let next = pane.buttons.matching(identifier: "similar-entries").matching(NSPredicate(format: "label BEGINSWITH %@", "Fixture post number 2")).firstMatch
        for _ in 0..<12 where !(next.exists && next.isHittable) { pane.swipeUp() }
        XCTAssertTrue(next.isHittable, app.debugDescription)
        next.tap()
        XCTAssertTrue(element(app, "pane-back").waitForExistence(timeout: 10), "back to the first post")
        XCTAssertNotEqual(element(app, "pane-title").label, "@spike-alice", "the next post's author heads the pane")
        element(app, "pane-back").tap()
        XCTAssertEqual(element(app, "pane-title").label, "@spike-alice")
        XCTAssertFalse(element(app, "pane-back").exists)
    }

    func testTheAccountButtonTakesTheMenuColumnAwayAgain() throws {
        let app = try launch(["-openPost", "spike-alice/fake-post-1"])
        XCTAssertTrue(element(app, "post-views").waitForExistence(timeout: 20))
        element(app, "pane-menu").tap()
        XCTAssertTrue(element(app, "drawer-main").waitForExistence(timeout: 5))
        // the toolbar's account button, the same menu: tapped again, the post is back beside the feed
        app.buttons["account-menu"].tap()
        XCTAssertTrue(element(app, "detail-pane").waitForExistence(timeout: 5))
        XCTAssertTrue(element(app, "post-views").exists)
    }

    /// The pane's screen is behind the menu as it was left, and after a turn in front of the list: what is typed stays.
    func testWhatIsTypedInAChatStaysBehindTheUserMenuAndAfterATurn() throws {
        let app = try launch(["-startTab", "CHATS"])
        let row = element(app, "chat-row-ch-ecency")
        XCTAssertTrue(row.waitForExistence(timeout: 20))
        row.tap()
        let composer = element(app, "chat-composer")
        XCTAssertTrue(composer.waitForExistence(timeout: 10))
        composer.focusAndType("half a sen")
        element(app, "pane-menu").tap()
        XCTAssertTrue(element(app, "drawer-main").waitForExistence(timeout: 5))
        XCTAssertTrue(composer.wait(for: \.isHittable, toEqual: false, timeout: 5))
        XCTAssertFalse(app.keyboards.firstMatch.exists, "no keyboard for a hidden field")
        app.buttons["account-menu"].tap()
        XCTAssertTrue(composer.waitForExistence(timeout: 5))
        XCTAssertEqual(composer.value as? String, "half a sen")
        let before = XCUIDevice.shared.orientation
        defer { XCUIDevice.shared.orientation = before }
        XCUIDevice.shared.orientation = .portrait
        let oneColumn = element(app, "chat-back").waitForExistence(timeout: 10)
        XCTAssertEqual(oneColumn, app.windows.firstMatch.frame.width < 840, "one column, but on an iPad that has room for two upright")
        XCTAssertEqual(composer.value as? String, "half a sen")
    }

    func testAChatOpensBesideTheChatListWithoutABackButton() throws {
        let app = try launch(["-startTab", "CHATS"])
        let row = element(app, "chat-row-ch-ecency")
        XCTAssertTrue(row.waitForExistence(timeout: 20))
        XCTAssertTrue(element(app, "drawer-main").exists)
        row.tap()
        XCTAssertTrue(element(app, "chat-thread").waitForExistence(timeout: 10))
        XCTAssertTrue(row.exists, "the chat list stays")
        XCTAssertFalse(element(app, "chat-back").exists, "the pane's own buttons instead")
        XCTAssertTrue(element(app, "pane-menu").exists)
        // one header: the chat's name and its members chip in the pane's header, no second header under it
        XCTAssertEqual(app.staticTexts.matching(identifier: "chat-title").count, 1)
        XCTAssertTrue(app.buttons["chat-members"].exists)
        XCTAssertLessThan(app.staticTexts["chat-title"].frame.midY, element(app, "pane-menu").frame.maxY, "in the pane's header row")
    }

    func testAWaveOpensItsThreadBesideTheWaves() throws {
        let app = try launch(["-startTab", "WAVES"])
        let thread = app.buttons.matching(identifier: "wave-thread").firstMatch
        XCTAssertTrue(thread.waitForExistence(timeout: 20))
        XCTAssertTrue(element(app, "drawer-main").exists, "the user menu beside the waves")
        thread.tap()
        XCTAssertTrue(element(app, "detail-pane").waitForExistence(timeout: 10))
        XCTAssertTrue(thread.exists, "the waves stay beside it")
        XCTAssertFalse(element(app, "drawer-main").exists)
    }

    func testAnAssetOpensItsDetailsBesideTheWalletAndSendCoversBoth() throws {
        let app = try launch(["-startTab", "WALLET"])
        let hive = app.buttons["asset-HIVE"]
        XCTAssertTrue(hive.waitForExistence(timeout: 30))
        XCTAssertTrue(element(app, "drawer-main").exists, "the user menu beside the wallet")
        hive.tap()
        let pane = element(app, "detail-pane")
        XCTAssertTrue(pane.waitForExistence(timeout: 10))
        XCTAssertTrue(pane.descendants(matching: .any).matching(NSPredicate(format: "identifier BEGINSWITH 'activity-'")).firstMatch.waitForExistence(timeout: 20),
                      "the history in the pane")
        XCTAssertTrue(hive.exists, "the wallet stays beside it")
        // a transfer is no reading screen: it covers the window as on a phone
        app.buttons["wallet-send"].tap()
        XCTAssertTrue(pane.waitForNonExistence(timeout: 10))
    }

    /// One composer per reply at a time (#3755): the quick reply is a sheet over both panes, and its "Open editor" covers
    /// the window, so the editor is never beside the post (or its quick reply) with the same reply draft.
    func testAReplyContinuedInTheEditorCoversThePostAndTheFeed() throws {
        let app = try launch(["-openPost", "spike-alice/fake-post-1"])
        let pane = element(app, "detail-pane")
        XCTAssertTrue(element(app, "post-views").waitForExistence(timeout: 20))
        XCTAssertTrue(pane.exists, "the post beside the feed")
        app.buttons["post-comments"].tap()
        let reply = app.buttons["comments-reply"]
        XCTAssertTrue(reply.waitForExistence(timeout: 10))
        for _ in 0..<10 where !reply.isHittable { RunLoop.current.run(until: Date().addingTimeInterval(0.3)) }
        reply.tap()
        XCTAssertTrue(app.textViews["reply-text"].waitForExistence(timeout: 10))
        let expand = app.buttons["reply-expand"]
        XCTAssertTrue(expand.waitForExistence(timeout: 10))
        expand.tap()
        XCTAssertTrue(element(app, "editor-body").waitForExistence(timeout: 15))
        XCTAssertTrue(pane.waitForNonExistence(timeout: 10), "the editor covers the window: no post pane beside it")
        XCTAssertFalse(app.buttons.matching(identifier: "post-card").firstMatch.isHittable, "nor the feed")
        XCTAssertFalse(app.textViews["reply-text"].exists, "the quick reply handed over")
    }
}
