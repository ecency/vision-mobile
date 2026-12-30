import XCTest

/// The page after a list's first and the leaderboard answer only after a while (`-demoNetwork retry`): until then the
/// rows stay with the error below them, and Retry brings the rest, one more row in each list.
final class RetryUITests: XCTestCase {
    private func launch(_ extra: [String], network: String = "retry") -> XCUIApplication {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments += ["-fakeData", "YES", "-seedAccounts", "YES", "-demoNetwork", network] + extra
        app.launch()
        return app
    }

    private func element(_ app: XCUIApplication, _ id: String) -> XCUIElement {
        app.descendants(matching: .any).matching(identifier: id).firstMatch
    }

    /// Scrolls down to Retry and taps it until what it asks for has arrived.
    private func retry(_ app: XCUIApplication, in list: String? = nil) {
        let button = app.buttons["retry"]
        if let list {
            for _ in 0..<12 where !(button.exists && button.isHittable) { element(app, list).swipeUp() }
        }
        XCTAssertTrue(button.waitForExistence(timeout: 10), app.debugDescription)
        let end = Date() + 20
        while button.exists, Date() < end {
            if button.isHittable { button.tap() }
            sleep(1)
        }
        XCTAssertFalse(button.exists)
    }

    func testTheNextNotifications() {
        let app = launch([])
        // the unread count first: read after the list, it has the list read again, and its end is on screen by then
        let tab = app.buttons.matching(NSPredicate(format: "identifier == 'tab-notification' AND value == '3 items'")).firstMatch
        XCTAssertTrue(tab.waitForExistence(timeout: 20), app.debugDescription)
        tab.tap()
        XCTAssertTrue(element(app, "notification-n-1").waitForExistence(timeout: 20))
        retry(app, in: "notification-list")
        XCTAssertTrue(element(app, "notification-n-11").waitForExistence(timeout: 10), app.debugDescription)
    }

    func testTheLeaderboard() {
        let app = launch(["-startTab", "NOTIFICATION"])
        XCTAssertTrue(app.buttons["notifications-page-Leaderboard"].waitForExistence(timeout: 20))
        app.buttons["notifications-page-Leaderboard"].tap()
        retry(app)
        XCTAssertTrue(app.buttons["leader-spike-alice"].waitForExistence(timeout: 5))
    }

    func testTheNextBookmarksFavouritesAndTags() {
        let app = launch(["-openScreen", "bookmarks"])
        for (tab, row, next) in [("Bookmarks", "user-spike-alice", "user-spike-carol"), ("Favorites", "user-spike-carol", "user-spike-bob"),
                                 ("Tags", "tag-photography", "tag-travel")] {
            if tab != "Bookmarks" { app.buttons[tab].tap() }
            XCTAssertTrue(element(app, row).waitForExistence(timeout: 20), tab)
            XCTAssertFalse(element(app, next).exists, tab)
            retry(app)
            XCTAssertTrue(element(app, next).waitForExistence(timeout: 10), tab)
            XCTAssertTrue(element(app, row).exists, tab)
        }
    }

    func testTheNextActivitiesOfACommunity() {
        let app = launch(["-openScreen", "route:COMMUNITY_ACTIVITIES:hive-125125"])
        XCTAssertTrue(element(app, "activity-99").waitForExistence(timeout: 20))
        let button = app.buttons["retry"]
        for _ in 0..<20 where !(button.exists && button.isHittable) { app.swipeUp() }
        XCTAssertEqual(button.frame.maxX, app.frame.maxX - 16, accuracy: 2, "as far from the edge as under other lists")
        retry(app)
        XCTAssertTrue(element(app, "activity-49").waitForExistence(timeout: 10))
        XCTAssertTrue(element(app, "activity-50").exists)
    }

    func testActivitiesThatDidNotLoadOfferRetry() {
        let app = launch(["-openScreen", "route:COMMUNITY_ACTIVITIES:hive-125125"], network: "fail")
        XCTAssertTrue(app.buttons["retry"].waitForExistence(timeout: 20), app.debugDescription)
    }

    func testMembersThatDidNotLoadOfferRetry() {
        let app = launch(["-openScreen", "route:COMMUNITY_MEMBERS:hive-125125"], network: "fail")
        XCTAssertTrue(app.buttons["retry"].waitForExistence(timeout: 20), app.debugDescription)
    }

    /// Reels fill the screen: the wait for the next ones, and their Retry, is a page after the last one.
    func testTheNextReels() {
        let app = launch(["-startTab", "WAVES"])
        XCTAssertTrue(app.buttons["waves-tab-customise"].waitForExistence(timeout: 20))
        app.buttons["waves-tab-customise"].tap()
        XCTAssertTrue(app.buttons["waves-source-shorts"].waitForExistence(timeout: 10))
        app.buttons["waves-source-shorts"].tap()
        app.buttons["waves-picker-done"].tap()
        XCTAssertTrue(app.buttons["waves-tab-SHORTS"].waitForExistence(timeout: 10))
        app.buttons["waves-tab-SHORTS"].tap()
        func plays(_ reel: String) -> Bool {
            app.descendants(matching: .any).matching(NSPredicate(format: "identifier == 'reel-player' AND label ENDSWITH %@", reel)).firstMatch
                .waitForExistence(timeout: 15)
        }
        func retryAfterTheLastReel() {
            let button = app.buttons["retry"]
            for _ in 0..<4 where !(button.exists && button.isHittable) {
                element(app, "shorts").swipeUp()
                sleep(1)
            }
            XCTAssertTrue(button.isHittable, app.debugDescription)
            XCTAssertFalse(element(app, "reel-player").exists, "nothing plays beside it")
            XCTAssertEqual(button.label, "Try again")
            let why = app.staticTexts["Network error. Please check your connection and try again."].frame
            XCTAssertGreaterThanOrEqual(min(why.minX, app.frame.maxX - why.maxX), 16, "away from the edges")
            XCTAssertGreaterThanOrEqual(button.frame.minY - why.maxY, 8, "a gap to the button")
            // the next page may be asked for already, with a Retry of its own below the reel in view
            for _ in 0..<20 where button.exists && button.isHittable {
                button.tap()
                sleep(1)
            }
        }
        XCTAssertTrue(plays("clip-one"))
        retryAfterTheLastReel()
        XCTAssertTrue(plays("clip-next"), "the next reel is in its place")
        retryAfterTheLastReel()
        XCTAssertTrue(plays("clip-next"), "no reels came: the last one is in view again")
        element(app, "shorts").swipeUp()
        XCTAssertTrue(plays("clip-last"), "the page after such a one is asked for at once")
    }
}
