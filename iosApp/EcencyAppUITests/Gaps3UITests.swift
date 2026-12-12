import XCTest

/// RN parity gaps (wave gaps3), from synthetic answers only.
final class Gaps3UITests: XCTestCase {
    private func launch(_ extra: [String]) -> XCUIApplication {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments += ["-fakeData", "YES", "-seedAccounts", "YES"] + extra
        app.launch()
        return app
    }

    /// User report (RN promoteView Autocomplete): typing a post's `author/` lists the matching paths, a tap takes one.
    func testPromoteSuggestsThePathsOfWhatIsTyped() {
        let app = launch(["-openScreen", "route:REDEEM"])
        let field = app.textFields["redeem-permlink"]
        XCTAssertTrue(field.waitForExistence(timeout: 20))
        let next = app.buttons["redeem-next"]
        XCTAssertTrue(next.waitForExistence(timeout: 10))
        XCTAssertTrue(field.focus())
        let nextBefore = next.frame
        field.focusAndType("spike-alice/")
        let suggestion = app.buttons["redeem-suggestion:spike-alice/fake-post-2"]
        XCTAssertTrue(suggestion.waitForExistence(timeout: 10), "the paths of what is typed")
        // the paths float over the form under the field: nothing below the field moves
        XCTAssertEqual(next.frame, nextBefore, "the form stays where it is")
        XCTAssertGreaterThanOrEqual(app.buttons["redeem-suggestion:spike-alice/fake-post-1"].frame.minY, field.frame.maxY, "the paths are under the field")
        suggestion.tap()
        XCTAssertEqual(field.value as? String, "spike-alice/fake-post-2")
        XCTAssertFalse(app.buttons["redeem-suggestion:spike-alice/fake-post-1"].exists, "the list closed")
    }

    func testTheRcOfferTopUpOpensThePointsTopUp() {
        let app = launch(["-demoRcOffer", "YES"])
        let title = app.staticTexts["rc-offer-title"]
        XCTAssertTrue(title.waitForExistence(timeout: 20))
        XCTAssertEqual(title.label, "Not enough Resource Credits")
        Shots.save("gaps3-rc-offer")
        app.buttons["rc-offer-topup"].tap()
        XCTAssertTrue(app.descendants(matching: .any)["redeem-next"].waitForExistence(timeout: 20), "the Points RC top-up opened")
        XCTAssertFalse(title.exists)
    }

    func testCancellingTheRcOfferOpensNothing() {
        let app = launch(["-demoRcOffer", "YES"])
        XCTAssertTrue(app.buttons["rc-offer-cancel"].waitForExistence(timeout: 20))
        app.buttons["rc-offer-cancel"].tap()
        let gone = NSPredicate(format: "exists == false")
        expectation(for: gone, evaluatedWith: app.staticTexts["rc-offer-title"])
        waitForExpectations(timeout: 10)
        XCTAssertFalse(app.descendants(matching: .any)["redeem-next"].exists)
    }

    func testTheSpotlightHeadsTheHomeFeedUntilDismissed() {
        let app = launch(["-demoSpotlight", "YES"])
        let title = app.staticTexts["spotlight-title"]
        XCTAssertTrue(title.waitForExistence(timeout: 30))
        XCTAssertEqual(title.label, "Say it in a wave")
        Shots.save("gaps3-spotlight")
        app.buttons["spotlight-dismiss"].tap()
        let gone = NSPredicate(format: "exists == false")
        expectation(for: gone, evaluatedWith: title)
        waitForExpectations(timeout: 10)
    }

    func testTheCustomiseButtonCarriesARedDotUntilItsFirstUse() {
        let app = launch([])
        let button = app.buttons["filter-customise"]
        XCTAssertTrue(button.waitForExistence(timeout: 30))
        XCTAssertEqual(button.value as? String, "New")
        Shots.save("gaps3-walkthrough")
        button.tap()
        // the customise sheet opened; the dot is gone for good
        app.swipeDown(velocity: .fast)
        expectation(for: NSPredicate(format: "value == ''"), evaluatedWith: button)
        waitForExpectations(timeout: 10)
    }

    func testTheWaveComposerOffersDictationAndRnsThreeAiActions() {
        let app = launch(["-startTab", "WAVES"])
        XCTAssertTrue(app.buttons["wave-fab"].waitForExistence(timeout: 30))
        app.buttons["wave-fab"].tap()
        XCTAssertTrue(app.buttons["wave-dictate"].waitForExistence(timeout: 10))
        app.buttons["wave-ai-assist"].tap()
        let improve = app.buttons["ai-action-improve"]
        XCTAssertTrue(improve.waitForExistence(timeout: 20))
        XCTAssertTrue(app.buttons["ai-action-summarize"].exists)
        XCTAssertTrue(app.buttons["ai-action-check_grammar"].exists)
        XCTAssertFalse(app.buttons["ai-action-generate_title"].exists)
        XCTAssertFalse(app.buttons["ai-action-suggest_tags"].exists)
        Shots.save("gaps3-wave-ai")
    }

    func testTheProfileEditOffersGalleryAndALink() {
        let app = launch(["-openScreen", "editProfile"])
        let avatar = app.buttons["edit-avatar"]
        guard avatar.waitForExistence(timeout: 30) else { return XCTFail("profile edit did not open") }
        avatar.tap()
        XCTAssertTrue(app.buttons["source-gallery"].waitForExistence(timeout: 10))
        XCTAssertTrue(app.buttons["source-link"].exists)
        Shots.save("gaps3-profile-sources")
    }

    func testTheReplyEditorsAccountTileOpensTheAccounts() {
        let app = launch(["-openScreen", "editor:reply:spike-alice/fake-post-1"])
        let tile = app.buttons["reply-account-tile"]
        XCTAssertTrue(tile.waitForExistence(timeout: 30))
        Shots.save("gaps3-reply-tile")
        tile.tap()
        XCTAssertTrue(app.descendants(matching: .any)["current-mark"].waitForExistence(timeout: 10), "the accounts sheet")
    }

    /// One composer per reply (#3755): a link in the reply editor's preview opens the post over the editor; a quick reply
    /// written there is what the editor continues when the post is closed, not what its next save writes over.
    func testAReplyEditorShownAgainContinuesTheQuickReplyWrittenOverIt() {
        let app = launch(["-openScreen", "editor:reply:spike-alice/fake-post-1"])
        let body = app.textViews["editor-body"]
        XCTAssertTrue(body.waitForExistence(timeout: 30))
        body.focusAndType("See https://ecency.com/@spike-alice/fake-post-1")
        // the autosave (300 ms), then the preview and its link: the post opens over the editor
        RunLoop.current.run(until: Date().addingTimeInterval(1))
        app.buttons["preview-toggle"].tap()
        // a link to a post previews as its card
        let link = app.buttons["post-link-card"]
        XCTAssertTrue(link.waitForExistence(timeout: 15), app.debugDescription)
        link.tap()
        XCTAssertTrue(app.staticTexts["post-title"].waitForExistence(timeout: 20))
        app.buttons["post-comments"].tap()
        let reply = app.buttons["comments-reply"]
        XCTAssertTrue(reply.waitForExistence(timeout: 10))
        for _ in 0..<10 where !reply.isHittable { RunLoop.current.run(until: Date().addingTimeInterval(0.3)) }
        reply.tap()
        let text = app.textViews["reply-text"]
        XCTAssertTrue(text.waitForExistence(timeout: 10))
        XCTAssertEqual(text.value as? String, "See https://ecency.com/@spike-alice/fake-post-1", "the quick reply continues the editor's draft")
        text.focusAndType(" and more")
        RunLoop.current.run(until: Date().addingTimeInterval(1))
        app.navigationBars.buttons.firstMatch.tap()
        XCTAssertTrue(text.waitForNonExistence(timeout: 10), "the quick reply closed")
        // back to the editor: it reads the draft again
        app.navigationBars.buttons.firstMatch.tap()
        XCTAssertTrue(app.buttons["preview-toggle"].waitForExistence(timeout: 15))
        app.buttons["preview-toggle"].tap()
        XCTAssertTrue(body.waitForExistence(timeout: 10))
        let continued = NSPredicate(format: "value CONTAINS %@", "and more")
        expectation(for: continued, evaluatedWith: body)
        waitForExpectations(timeout: 10)
    }
}
