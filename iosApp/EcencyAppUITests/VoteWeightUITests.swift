import XCTest

/// #3779: the vote sheet remembers a post's weight and a comment's weight apart (RN upvotePopover
/// `postUpvotePercent`, `commentUpvotePercent`). Fake data: votes do not broadcast, the weights are remembered when
/// the vote is sent.
final class VoteWeightUITests: XCTestCase {
    private func launch() -> XCUIApplication {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments += ["-fakeData", "YES", "-seedAccounts", "YES", "-openPost", "spike-alice/fake-post-1", "-scrollToComments", "YES"]
        app.launch()
        return app
    }

    /// The post's vote button, in the bar under the post.
    private func postVote(_ app: XCUIApplication) -> XCUIElement {
        app.descendants(matching: .any).matching(identifier: "post-footer").firstMatch.buttons["vote-button"]
    }

    /// The first comment's vote button: the one on its reply button's line.
    private func commentVote(_ app: XCUIApplication) -> XCUIElement? {
        let reply = app.buttons["reply-comment"].firstMatch
        guard reply.waitForExistence(timeout: 20) else { return nil }
        return app.buttons.matching(identifier: "vote-button").allElementsBoundByIndex
            .first { $0.isHittable && $0.frame.midY >= reply.frame.minY && $0.frame.midY <= reply.frame.maxY }
    }

    /// Opens [vote]'s sheet. A vote the fake node refused shows its failure first: dismissed, then tapped again.
    private func openSheet(_ app: XCUIApplication, _ vote: XCUIElement, file: StaticString = #filePath, line: UInt = #line) {
        vote.tap()
        let alert = app.alerts.firstMatch
        if alert.waitForExistence(timeout: 2) {
            alert.buttons["Dismiss"].tap()
            XCTAssertTrue(alert.waitForNonExistence(timeout: 5), file: file, line: line)
            vote.tap()
        }
        XCTAssertTrue(app.buttons["vote-submit"].waitForExistence(timeout: 5), "the vote sheet opens", file: file, line: line)
    }

    private func vote(_ app: XCUIApplication, _ button: XCUIElement, at preset: Int) {
        openSheet(app, button)
        app.buttons["vote-preset-\(preset)"].tap()
        let submit = app.buttons["vote-submit"]
        submit.tap()
        XCTAssertTrue(submit.waitForNonExistence(timeout: 5), "the sheet closes")
    }

    private func percentShown(_ app: XCUIApplication) -> String {
        let submit = app.buttons["vote-submit"]
        defer {
            // closed without voting: swiped down
            app.swipeDown(velocity: .fast)
            _ = submit.waitForNonExistence(timeout: 5)
        }
        return submit.label
    }

    func testThePostAndTheCommentEachOpenAtTheirOwnLastWeight() throws {
        let app = launch()
        let post = postVote(app)
        XCTAssertTrue(post.waitForExistence(timeout: 25))
        let comment = try XCTUnwrap(commentVote(app), "the first comment's vote button")
        vote(app, post, at: 75)
        vote(app, comment, at: 25)
        openSheet(app, post)
        XCTAssertEqual(percentShown(app), "Upvote 75%", "the post's sheet opens at the post's last weight")
        openSheet(app, comment)
        XCTAssertEqual(percentShown(app), "Upvote 25%", "the comment's sheet opens at the comment's last weight")
    }
}
