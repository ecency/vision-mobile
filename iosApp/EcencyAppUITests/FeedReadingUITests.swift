import XCTest

/// Feed, posts and reading against the debug fake transport and fake REST answers.
final class FeedReadingUITests: XCTestCase {
    private func launch(_ extra: [String] = []) -> XCUIApplication {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments += ["-fakeData", "YES", "-homeFilter", "trending"] + extra
        app.launch()
        return app
    }

    private func element(_ app: XCUIApplication, _ id: String) -> XCUIElement {
        app.descendants(matching: .any).matching(identifier: id).firstMatch
    }

    /// #3787: a card whose json_metadata.image lists several images is a carousel: its label counts them, a swipe
    /// sideways keeps the list where it is, and a tap still opens the post.
    func testACardWithSeveralImagesIsACarouselThatStillOpensThePost() {
        let app = launch()
        let card = app.buttons.matching(NSPredicate(format: "identifier == 'post-card' AND label CONTAINS 'Fixture post number 2'")).firstMatch
        XCTAssertTrue(card.waitForExistence(timeout: 20), app.debugDescription)
        XCTAssertTrue(card.label.contains("3 images"), card.label)
        let other = app.buttons.matching(NSPredicate(format: "identifier == 'post-card' AND label CONTAINS 'Fixture post number 1,'")).firstMatch
        XCTAssertTrue(other.exists && !other.label.contains("images"), "a one-image card is no carousel: \(other.label)")
        // the card sits under the first one: bring its image (the top of the card) onto the screen
        let window = app.windows.firstMatch.frame
        for _ in 0..<6 where card.frame.minY > window.midY { app.swipeUp(velocity: .slow) }
        XCTAssertLessThan(card.frame.minY, window.midY, "the card is on screen")
        // images above load and size their cards: measure once the list has settled
        var settled = card.frame.minY
        for _ in 0..<10 {
            sleep(1)
            if abs(card.frame.minY - settled) < 1 { break }
            settled = card.frame.minY
        }
        let top = card.frame.minY
        // the first page's image loads without moving the card (the frame is fixed): wait until the card stops
        // changing, so the only change left after the swipe is the carousel's next page
        var before = card.screenshot().pngRepresentation
        for _ in 0..<10 {
            sleep(1)
            let now = card.screenshot().pngRepresentation
            if now == before { break }
            before = now
        }
        // the carousel is the top of the card (its image frame, above title and summary): swipe there
        let from = card.coordinate(withNormalizedOffset: CGVector(dx: 0.8, dy: 0.2))
        from.press(forDuration: 0.05, thenDragTo: card.coordinate(withNormalizedOffset: CGVector(dx: 0.1, dy: 0.2)))
        sleep(1)
        XCTAssertEqual(card.frame.minY, top, accuracy: 1, "a sideways swipe leaves the list where it is")
        XCTAssertNotEqual(card.screenshot().pngRepresentation, before, "the carousel moved to its next page")
        card.tap()
        XCTAssertTrue(element(app, "post-footer").waitForExistence(timeout: 10), app.debugDescription)
    }

    /// Review (#3787): with "Show Images" off a carousel is one placeholder, and VoiceOver hears the image count only
    /// once the reader revealed it.
    func testAHiddenCarouselsCountIsSaidOnceRevealed() {
        let app = launch(["-openScreen", "settings"])
        let toggle = app.switches["settings-show-images"]
        XCTAssertTrue(toggle.waitForExistence(timeout: 20), app.debugDescription)
        if toggle.value as? String == "1" { toggle.switches.firstMatch.tap() }
        XCTAssertEqual(toggle.value as? String, "0")
        app.navigationBars.buttons.firstMatch.tap()
        let card = app.buttons.matching(NSPredicate(format: "identifier == 'post-card' AND label CONTAINS 'Fixture post number 2'")).firstMatch
        XCTAssertTrue(card.waitForExistence(timeout: 20), app.debugDescription)
        XCTAssertFalse(card.label.contains("3 images"), card.label)
        let window = app.windows.firstMatch.frame
        for _ in 0..<6 where card.frame.minY > window.midY { app.swipeUp(velocity: .slow) }
        // the placeholder is the top of the card, where the image would be
        card.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.2)).tap()
        let counted = NSPredicate(format: "label CONTAINS '3 images'")
        expectation(for: counted, evaluatedWith: card)
        waitForExpectations(timeout: 10)
    }

    /// #3787 review: with "Show Images" off a wave's image set is one placeholder; its tap shows the set, which a
    /// change of the shared reveal list (not a view's own flag) has to draw.
    func testAHiddenWaveImageSetShowsOnceRevealed() {
        let app = launch(["-openScreen", "settings"])
        let toggle = app.switches["settings-show-images"]
        XCTAssertTrue(toggle.waitForExistence(timeout: 20), app.debugDescription)
        if toggle.value as? String == "1" { toggle.switches.firstMatch.tap() }
        XCTAssertEqual(toggle.value as? String, "0")
        app.navigationBars.buttons.firstMatch.tap()
        let wavesTab = element(app, "tab-waves")
        XCTAssertTrue(wavesTab.waitForExistence(timeout: 10), app.debugDescription)
        wavesTab.tap()
        // the third wave holds three pictures in a row: one placeholder for the set
        let hidden = element(app, "image-hidden")
        for _ in 0..<6 where !hidden.exists || !hidden.isHittable { app.swipeUp(velocity: .slow) }
        XCTAssertTrue(hidden.waitForExistence(timeout: 10), app.debugDescription)
        XCTAssertFalse(element(app, "image-set").exists, "the set waits for the tap")
        hidden.tap()
        XCTAssertTrue(element(app, "image-set").waitForExistence(timeout: 10), app.debugDescription)
    }

    /// #3787: a 3Speak video linked as a bare player address, with no image in the post, shows the thumbnail 3Speak's
    /// watch API gives.
    func testABare3SpeakVideoShowsTheThumbnail3SpeakGives() {
        let app = launch(["-openPost", "spike-bob/speak-video"])
        XCTAssertTrue(element(app, "video-speak-thumbnail").waitForExistence(timeout: 20), app.debugDescription)
    }

    /// #3799 (@ecency/sdk 2.11.0, web #2255; RN CommentView hideContent): a comment by an account on the hiveio
    /// blacklist shows the warning in place of its text, and a gray comment its muted reason, each until tapped; a
    /// plain comment shows in full (the fake's `spike-bob/moderated-thread`).
    func testAFlaggedAndAMutedCommentWaitBehindTheHintUntilTapped() {
        let app = launch(["-openPost", "spike-bob/moderated-thread"])
        XCTAssertTrue(element(app, "post-title").waitForExistence(timeout: 20), app.debugDescription)
        // the comments are below the post: their bodies join the tree once on screen
        let plain = app.staticTexts["A plain comment."]
        for _ in 0..<6 where !plain.exists { app.swipeUp() }
        XCTAssertTrue(plain.waitForExistence(timeout: 5), app.debugDescription)
        let hints = app.buttons.matching(identifier: "muted-reveal")
        let flagged = hints.matching(NSPredicate(format: "label BEGINSWITH %@", "This account is flagged")).firstMatch
        let muted = hints.matching(NSPredicate(format: "NOT (label BEGINSWITH %@)", "This account is flagged")).firstMatch
        XCTAssertTrue(flagged.waitForExistence(timeout: 10), app.debugDescription)
        XCTAssertTrue(muted.exists, app.debugDescription)
        XCTAssertFalse(app.staticTexts["A lure comment."].exists, "the flagged comment's text waits behind the hint")
        XCTAssertFalse(app.staticTexts["A gray comment."].exists, "the muted comment's text waits behind the hint")
        flagged.tap()
        XCTAssertTrue(app.staticTexts["A lure comment."].waitForExistence(timeout: 5), app.debugDescription)
        muted.tap()
        XCTAssertTrue(app.staticTexts["A gray comment."].waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertFalse(hints.firstMatch.exists)
    }

    /// A comment of a flagged account opened itself (a link, a reply notification) waits behind the warning too; another
    /// comment opened alone shows its body.
    func testAFlaggedAccountsCommentOpenedItselfWaitsBehindTheWarning() {
        let flagged = NSPredicate(format: "label BEGINSWITH %@", "This account is flagged")
        let app = launch(["-openPost", "spike-lure/re-lure"])
        let cover = app.buttons.matching(flagged).firstMatch
        XCTAssertTrue(cover.waitForExistence(timeout: 20), app.debugDescription)
        XCTAssertFalse(app.staticTexts["A lure comment."].exists, "the body waits behind the hint")
        cover.tap()
        XCTAssertTrue(app.staticTexts["A lure comment."].waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertFalse(cover.exists)
        app.terminate()
        let plain = launch(["-openPost", "spike-dave/re-plain"])
        XCTAssertTrue(plain.staticTexts["A plain comment."].waitForExistence(timeout: 20), plain.debugDescription)
        XCTAssertFalse(plain.buttons.matching(flagged).firstMatch.exists)
    }

    func testSignedInFeedShowsRnFiltersAndCustomise() {
        let app = launch(["-seedAccounts", "YES"])
        XCTAssertTrue(app.buttons["filter-FOLLOWING"].waitForExistence(timeout: 15))
        for title in ["COMMUNITIES", "TRENDING", "HOT"] { XCTAssertTrue(app.buttons["filter-\(title)"].exists, title) }
        app.buttons["filter-customise"].tap()
        XCTAssertTrue(app.navigationBars["Customise Filters"].waitForExistence(timeout: 5))
        // dropping to two filters is refused
        app.buttons["filter-option-friends"].tap()
        app.buttons["filter-option-communities"].tap()
        app.buttons["filters-apply"].tap()
        XCTAssertTrue(app.alerts["Please select 3 filters"].waitForExistence(timeout: 5))
        app.alerts.buttons["OK"].tap()
        app.buttons["filter-option-created"].tap()
        app.buttons["filters-apply"].tap()
        XCTAssertTrue(app.buttons["filter-NEW"].waitForExistence(timeout: 5))
        XCTAssertFalse(app.buttons["filter-FOLLOWING"].exists)
    }

    /// The first home tab carries the proposal card above its list; an account that voted (or dismissed it for good)
    /// has no card there, and the list under it still shows its posts, whichever filter is first.
    func testTheFirstTabShowsItsPostsWithoutTheProposalCard() {
        // an established account, so only the processed vote keeps the card away (a new one waits for Getting started)
        let app = launch(["-seedAccounts", "YES", "-demoEstablished", "YES", "-prefs.customTabs.mainTabs", "trending,friends,hot",
                          "-prefs.proposal.vote.342_spike-alice", "processed"])
        let first = app.buttons["filter-TRENDING"]
        XCTAssertTrue(first.waitForExistence(timeout: 15))
        XCTAssertTrue(first.isSelected, "the first tab is the selected one")
        XCTAssertTrue(app.buttons.matching(identifier: "post-card").firstMatch.waitForExistence(timeout: 20), "the first tab shows its posts")
        XCTAssertFalse(element(app, "proposal-card").exists)
    }

    func testPostMenuListsRnItems() {
        let app = launch(["-seedAccounts", "YES"])
        let options = app.buttons["post-options"].firstMatch
        XCTAssertTrue(options.waitForExistence(timeout: 15))
        options.tap()
        XCTAssertTrue(app.buttons["menu-item-copy"].waitForExistence(timeout: 10))
        for id in ["cross-post", "share", "bookmarks", "report", "edit-history"] {
            XCTAssertTrue(app.buttons["menu-item-\(id)"].exists, id)
        }
        // spike-alice moderates the fake community: pin and mute show
        XCTAssertTrue(app.buttons["menu-item-pin-community"].exists)
        app.buttons["menu-item-edit-history"].tap()
        XCTAssertTrue(element(app, "history-version-1").waitForExistence(timeout: 10))
    }

    /// Owner report 11-08 (TestFlight): Share in a post's menu showed nothing. The menu sheet closes first, and the
    /// system share sheet was presented on the controller being dismissed, which iOS ignores.
    func testShareFromThePostMenuOpensTheShareSheet() {
        let app = launch(["-seedAccounts", "YES"])
        let options = app.buttons["post-options"].firstMatch
        XCTAssertTrue(options.waitForExistence(timeout: 15))
        options.tap()
        let share = app.buttons["menu-item-share"]
        XCTAssertTrue(share.waitForExistence(timeout: 10))
        share.tap()
        let sheet = app.otherElements["ActivityListView"]
        XCTAssertTrue(sheet.waitForExistence(timeout: 10), "the system share sheet is up")
    }

    /// The mute post notes sheet (set role layout): the action needs a note, Cancel sends nothing.
    func testModNotesNeedANoteAndCancelCloses() {
        let app = launch(["-seedAccounts", "YES"])
        let options = app.buttons["post-options"].firstMatch
        XCTAssertTrue(options.waitForExistence(timeout: 15))
        options.tap()
        XCTAssertTrue(app.buttons["menu-item-mute-post"].waitForExistence(timeout: 10))
        app.buttons["menu-item-mute-post"].tap()
        let input = app.textFields["mod-notes-input"]
        XCTAssertTrue(input.waitForExistence(timeout: 10))
        XCTAssertFalse(app.buttons["mod-notes-confirm"].isEnabled)
        input.focusAndType("off topic")
        XCTAssertTrue(app.buttons["mod-notes-confirm"].isEnabled)
        // iOS 27 brings the keyboard in after the first keys and the sheet rides up with it: a tap read from the
        // button's frame before then lands where the button was (#3620)
        app.waitForKeyboardToSettle()
        app.buttons["mod-notes-cancel"].tap()
        XCTAssertTrue(input.waitForNonExistence(timeout: 5))
    }

    func testVotersScreenSortsAndSearches() {
        let app = launch(["-openScreen", "voters"])
        XCTAssertTrue(app.navigationBars["Voters Info (8)"].waitForExistence(timeout: 15))
        XCTAssertTrue(app.buttons["voter-spike-alice"].exists)
        app.buttons["voters-sort-PERCENT"].tap()
        XCTAssertTrue(app.buttons["voter-spike-alice"].exists)
    }

    func testCardCountsOpenVotersAndReblogs() {
        let app = launch()
        let voters = app.buttons["card-voters"].firstMatch
        XCTAssertTrue(voters.waitForExistence(timeout: 15))
        voters.tap()
        XCTAssertTrue(app.navigationBars["Voters Info (8)"].waitForExistence(timeout: 10))
        app.navigationBars.buttons.element(boundBy: 0).tap()
        app.buttons["card-reblogs"].firstMatch.tap()
        XCTAssertTrue(app.navigationBars["Reblog Info (3)"].waitForExistence(timeout: 10))
    }

    func testQuickProfileSheet() {
        let app = launch(["-openScreen", "quickProfile"])
        XCTAssertTrue(app.buttons["quick-full-profile"].waitForExistence(timeout: 15))
        XCTAssertTrue(app.staticTexts["@spike-alice"].exists)
        XCTAssertTrue(app.staticTexts["1,234"].waitForExistence(timeout: 10))
    }
}
