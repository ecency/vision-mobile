import XCTest

/// The year recap (#3811) against the demo recap answers: spike-alice (the seeded current account) owns a full 2026
/// and a quiet 2025, spike-bob is read as a visitor. The clock is set inside the season (-demoNow) so the banner and
/// the latest year do not depend on the day the suite runs.
final class RecapUITests: XCTestCase {
    private func launch(_ extra: [String] = []) -> XCUIApplication {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments += ["-fakeData", "YES", "-seedAccounts", "YES", "-demoNow", "2026-12-20"] + extra
        app.launch()
        return app
    }

    private func element(_ app: XCUIApplication, _ id: String) -> XCUIElement {
        app.descendants(matching: .any).matching(identifier: id).firstMatch
    }

    /// Swipes the screen up until [element] can be tapped.
    private func reveal(_ app: XCUIApplication, _ element: XCUIElement) {
        for _ in 0..<12 where !(element.exists && element.isHittable) { app.swipeUp() }
    }

    private func waitValue(_ element: XCUIElement, _ value: String, timeout: TimeInterval = 15) -> Bool {
        let expectation = XCTNSPredicateExpectation(predicate: NSPredicate(format: "value == %@", value), object: element)
        return XCTWaiter().wait(for: [expectation], timeout: timeout) == .completed
    }

    private func waitLabel(_ element: XCUIElement, _ label: String, timeout: TimeInterval = 10) -> Bool {
        let expectation = XCTNSPredicateExpectation(predicate: NSPredicate(format: "label == %@", label), object: element)
        return XCTWaiter().wait(for: [expectation], timeout: timeout) == .completed
    }

    /// (a) Another account's recap: third-person wording, and no rewards, Points, publish button or hide switch.
    func testAVisitorReadsTheYearInTheThirdPersonWithoutTheOwnersParts() {
        let app = launch(["-openLink", "https://ecency.com/@spike-bob/recap/2026"])
        XCTAssertTrue(element(app, "recap-tab-content").waitForExistence(timeout: 30), app.debugDescription)
        XCTAssertTrue(app.staticTexts["@spike-bob's 2026 on Hive."].waitForExistence(timeout: 15), app.debugDescription)
        XCTAssertTrue(element(app, "recap-page-PERSONA").exists)
        XCTAssertTrue(element(app, "recap-share-link").exists, "the share page is drawn")
        XCTAssertFalse(element(app, "recap-page-REWARDS").exists, "no rewards page for a visitor")
        XCTAssertFalse(app.staticTexts["Points from activity"].exists)
        XCTAssertFalse(element(app, "recap-publish").exists, "no publish for a visitor")
        XCTAssertFalse(element(app, "recap-visibility").exists, "no hide switch for a visitor")
    }

    /// (b) The owner's recap: the rewards page with the two Points lines apart, the switch and the publish button.
    func testTheOwnerSeesRewardsWithBothPointsLinesAndTheSwitch() {
        let app = launch(["-openScreen", "recap"])
        XCTAssertTrue(element(app, "recap-page-REWARDS").waitForExistence(timeout: 30), app.debugDescription)
        XCTAssertTrue(app.staticTexts["Your 2026 on Hive, with Ecency."].exists)
        XCTAssertTrue(app.staticTexts["Points from activity"].exists)
        XCTAssertTrue(app.staticTexts["Points from delegation"].exists)
        XCTAssertTrue(element(app, "recap-visibility").exists)
        XCTAssertTrue(element(app, "recap-publish").exists)
    }

    /// (c) The story: one page at a time, buttons and the screen's thirds turn pages, it stops at both ends, close
    /// returns to the tab.
    func testTheStoryTurnsPagesAndStopsAtBothEnds() {
        let app = launch(["-openScreen", "recap"])
        let play = element(app, "recap-play")
        XCTAssertTrue(play.waitForExistence(timeout: 30), app.debugDescription)
        play.tap()
        XCTAssertTrue(element(app, "recap-story").waitForExistence(timeout: 10), app.debugDescription)
        let position = element(app, "recap-story-position")
        let next = app.buttons["recap-story-next"]
        let prev = app.buttons["recap-story-prev"]
        XCTAssertTrue(waitLabel(position, "1 / 6"), position.label)
        XCTAssertFalse(prev.isEnabled, "nothing before the first page")
        // the right third turns forward, the left third back
        app.coordinate(withNormalizedOffset: CGVector(dx: 0.9, dy: 0.45)).tap()
        XCTAssertTrue(waitLabel(position, "2 / 6"), position.label)
        app.coordinate(withNormalizedOffset: CGVector(dx: 0.1, dy: 0.45)).tap()
        XCTAssertTrue(waitLabel(position, "1 / 6"), position.label)
        for _ in 0..<5 { next.tap() }
        XCTAssertTrue(waitLabel(position, "6 / 6"), position.label)
        XCTAssertFalse(next.isEnabled, "nothing after the last page")
        prev.tap()
        XCTAssertTrue(waitLabel(position, "5 / 6"), position.label)
        app.buttons["recap-story-close"].tap()
        XCTAssertTrue(element(app, "recap-story").waitForNonExistence(timeout: 10))
        XCTAssertTrue(element(app, "recap-tab-content").exists)
    }

    /// (d) "Show on my profile" sends the new value and shows what the API saved.
    func testTheSwitchShowsTheSavedValue() {
        let app = launch(["-openScreen", "recap"])
        let toggle = app.switches["recap-visibility"]
        XCTAssertTrue(toggle.waitForExistence(timeout: 30), app.debugDescription)
        reveal(app, toggle)
        XCTAssertEqual(toggle.value as? String, "1", "shown on the profile at first")
        // the switch's knob: a tap on the row's middle lands on its label
        toggle.coordinate(withNormalizedOffset: CGVector(dx: 0.95, dy: 0.5)).tap()
        XCTAssertTrue(waitValue(toggle, "0"), "the saved value: hidden")
    }

    /// (e) Publish stages the post and opens the editor with the recap title, posting nothing.
    func testPublishOpensTheEditorWithTheRecapTitle() {
        let app = launch(["-openScreen", "recap"])
        let publish = app.buttons["recap-publish"]
        XCTAssertTrue(publish.waitForExistence(timeout: 30), app.debugDescription)
        reveal(app, publish)
        publish.tap()
        let title = element(app, "editor-title")
        XCTAssertTrue(title.waitForExistence(timeout: 15), app.debugDescription)
        XCTAssertTrue(waitValue(title, "My 2026 on Hive, with Ecency"), String(describing: title.value))
    }

    /// (f) In the season the signed-in account's banner sits above the feed; open goes to the recap, close hides it.
    func testTheBannerOpensTheRecapAndCloseHidesIt() {
        let app = launch()
        let banner = element(app, "recap-banner")
        XCTAssertTrue(banner.waitForExistence(timeout: 30), app.debugDescription)
        app.buttons["recap-banner-open"].tap()
        XCTAssertTrue(element(app, "recap-tab-content").waitForExistence(timeout: 20), app.debugDescription)
        app.navigationBars.buttons.firstMatch.tap()
        XCTAssertTrue(banner.waitForExistence(timeout: 10))
        app.buttons["recap-banner-dismiss"].tap()
        XCTAssertTrue(banner.waitForNonExistence(timeout: 10), "closed for this year")
    }

    /// The banner heads every filter's feed, not only the first one's.
    func testTheBannerHeadsAnotherFiltersFeedToo() {
        let app = launch(["-homeFilter", "trending"])
        XCTAssertTrue(app.buttons["filter-TRENDING"].waitForExistence(timeout: 30), app.debugDescription)
        XCTAssertTrue(app.buttons["filter-TRENDING"].isSelected)
        XCTAssertTrue(element(app, "recap-banner").waitForExistence(timeout: 30), app.debugDescription)
    }

    /// At the largest text the banner is taller than half the screen: it heads the feed and scrolls away with it,
    /// so the posts below it can still be reached (fixed above the feed it left the list no height at all).
    func testAtTheLargestTextTheBannerScrollsAwayAndThePostsShow() {
        let app = launch(["-UIPreferredContentSizeCategoryName", "UICTContentSizeCategoryAccessibilityXXXL"])
        XCTAssertTrue(element(app, "recap-banner").waitForExistence(timeout: 30), app.debugDescription)
        // swipes on the list itself: the Getting started card above it takes the middle of the screen at this size
        let list = app.scrollViews.matching(identifier: "feed-list").firstMatch
        XCTAssertTrue(list.waitForExistence(timeout: 20), app.debugDescription)
        XCTAssertGreaterThan(list.frame.height, 100, "the feed keeps room under the banner")
        let card = app.buttons.matching(identifier: "post-card").firstMatch
        // a press and drag from the list's middle: its bottom lies under the floating tab bar (a press there opens
        // another tab), and a short swipe over the banner can land as a tap on its button
        for _ in 0..<12 where !(card.exists && card.isHittable) {
            list.coordinate(withNormalizedOffset: CGVector(dx: 0.2, dy: 0.5))
                .press(forDuration: 0.05, thenDragTo: list.coordinate(withNormalizedOffset: CGVector(dx: 0.2, dy: 0.0)))
        }
        XCTAssertTrue(card.exists && card.isHittable, "a post shows under the banner")
    }

    /// The community's recap sheet: the year's figures and top posts, and the quiet year's "too few posts".
    func testTheCommunityRecapSheetShowsTheYear() {
        let app = launch(["-openScreen", "communityRecap"])
        XCTAssertTrue(element(app, "community-recap").waitForExistence(timeout: 30), app.debugDescription)
        XCTAssertTrue(app.staticTexts["A synthetic walk through the market"].waitForExistence(timeout: 15), app.debugDescription)
        app.buttons["recap-year-2025"].tap()
        XCTAssertTrue(app.staticTexts["No 2025 recap for this community yet."].waitForExistence(timeout: 15), app.debugDescription)
        XCTAssertFalse(app.staticTexts["A synthetic walk through the market"].exists)
    }
}
