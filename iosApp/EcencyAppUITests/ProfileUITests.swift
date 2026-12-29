import XCTest

/// The profile area against the debug fake transport and demo Ecency API (nothing leaves the device).
final class ProfileUITests: XCTestCase {
    private func launch(_ extra: [String]) -> XCUIApplication {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments += ["-fakeData", "YES", "-seedAccounts", "YES"] + extra
        app.launch()
        return app
    }

    private func element(_ app: XCUIApplication, _ id: String) -> XCUIElement {
        app.descendants(matching: .any).matching(identifier: id).firstMatch
    }

    /// The profile's own tab of that name, not the app's tab bar item that shares the identifier.
    private func profileTab(_ app: XCUIApplication, _ key: String) -> XCUIElement? {
        let bar = app.tabBars.firstMatch
        let top = bar.exists ? bar.frame.minY : .greatestFiniteMagnitude
        return app.buttons.matching(identifier: "tab-\(key)").allElementsBoundByIndex.first { $0.exists && $0.frame.maxY <= top }
    }

    /// #3783, RN feedTabBar on a profile: another account's tab row ends in the customise button; Wallet checked and
    /// applied shows that account's wallet as a tab; the own profile has no button.
    func testAnotherAccountsTabsAreCustomisedWithTheWalletAmongThem() {
        let app = launch(["-openLink", "https://ecency.com/@spike-bob"])
        let customise = app.buttons["profile-customise"]
        XCTAssertTrue(customise.waitForExistence(timeout: 20), app.debugDescription)
        XCTAssertNil(profileTab(app, "wallet"), "no wallet tab before")
        customise.tap()
        let wallet = app.buttons["filter-option-wallet"]
        XCTAssertTrue(wallet.waitForExistence(timeout: 10), app.debugDescription)
        wallet.tap()
        app.buttons["filters-apply"].tap()
        XCTAssertTrue(wallet.waitForNonExistence(timeout: 10), "the sheet closed")
        let tab = profileTab(app, "wallet")
        XCTAssertNotNil(tab, app.debugDescription)
        tab?.tap()
        XCTAssertTrue(element(app, "profile-wallet").waitForExistence(timeout: 15), app.debugDescription)
    }

    /// Review (#3783): at large text the tab row scrolls; a link's tab at its end is scrolled into view (before: the row
    /// started at Blog and the selected Wallet tab was out of sight).
    func testALinkedTabAtTheEndOfAScrollingRowIsInView() {
        let app = launch(["-openLink", "https://ecency.com/@spike-bob/wallet",
                          "-UIPreferredContentSizeCategoryName", "UICTContentSizeCategoryAccessibilityXXXL"])
        XCTAssertTrue(app.buttons["profile-customise"].waitForExistence(timeout: 20), app.debugDescription)
        // the profile's Wallet tab, not the app's tab bar item of that identifier (at this size the row can sit below
        // the tab bar's top, which profileTab(_:_:) leaves out)
        func rowTab(_ key: String) -> XCUIElement? {
            let barItems = app.tabBars.firstMatch.buttons.matching(identifier: "tab-\(key)").allElementsBoundByIndex.map(\.frame)
            return app.buttons.matching(identifier: "tab-\(key)").allElementsBoundByIndex.first { !barItems.contains($0.frame) }
        }
        guard let tab = rowTab("wallet"), let blog = rowTab("blog") else { return XCTFail("no profile tabs: \(app.debugDescription)") }
        let window = app.windows.firstMatch.frame
        func inView() -> Bool { tab.frame.minX >= window.minX - 1 && tab.frame.maxX <= window.maxX + 1 }
        // the row scrolls once laid out
        let deadline = Date().addingTimeInterval(5)
        while !inView() && Date() < deadline { RunLoop.current.run(until: Date().addingTimeInterval(0.25)) }
        XCTAssertTrue(inView(), "the selected Wallet tab \(tab.frame) is within the window \(window)")
        // the row is wider than the window at this size: it scrolled, so the first tab went off the leading edge
        XCTAssertLessThan(blog.frame.minX, window.minX, "the row scrolls at this size (Blog \(blog.frame))")
    }

    func testTheOwnProfileHasNoCustomiseButton() {
        let app = launch(["-openLink", "https://ecency.com/@spike-alice"])
        XCTAssertTrue(app.buttons["tab-replies"].waitForExistence(timeout: 20), app.debugDescription)
        XCTAssertFalse(app.buttons["profile-customise"].exists)
    }

    func testOtherProfileShowsSummaryActionsAndFollowers() {
        let app = launch(["-openLink", "https://ecency.com/@spike-bob"])
        XCTAssertTrue(element(app, "profile-name").waitForExistence(timeout: 20))
        XCTAssertEqual(element(app, "profile-name").label, "Spike Bob")
        XCTAssertEqual(element(app, "profile-username").label, "@spike-bob", "no reputation (only the quick profile shows it)")
        XCTAssertFalse(app.staticTexts["(64)"].exists)
        XCTAssertTrue(app.buttons["follow"].exists)
        XCTAssertTrue(app.buttons["message"].exists)
        XCTAssertTrue(element(app, "profile-menu").exists)
        XCTAssertTrue(app.buttons["tab-comments"].exists)
        app.buttons["tab-waves"].tap()
        // the Waves tab lists the author's waves (no placeholder)
        XCTAssertTrue(element(app, "wave-spike-bob-wave-own").waitForExistence(timeout: 10), app.debugDescription)
        XCTAssertFalse(element(app, "placeholder-tab").exists)
        app.buttons["tab-blog"].tap()
        app.buttons["mana-bars"].tap()
        XCTAssertTrue(element(app, "vp-text").waitForExistence(timeout: 5))
        XCTAssertTrue(element(app, "vp-text").label.hasPrefix("Voting power: 87.3%"))
        app.buttons["followers"].tap()
        XCTAssertTrue(element(app, "user-spike-carol").waitForExistence(timeout: 10))
        XCTAssertTrue(app.navigationBars["Followers (1234)"].exists)
        element(app, "user-spike-carol").tap()
        XCTAssertTrue(element(app, "profile-name").waitForExistence(timeout: 10))
    }

    /// Owner report: under the avatar (the pills do not fit beside it) the actions start at the left and the more
    /// menu ends at the right edge; beside the avatar the menu is the last thing on the right, as before.
    func testTheProfileMenuSitsAtTheRightOfTheActions() {
        var sawStacked = false
        var phoneWidth = false
        for size in ["", "UICTContentSizeCategoryXXXL"] {
            let app = launch(["-openLink", "https://ecency.com/@spike-bob"] + (size.isEmpty ? [] : ["-UIPreferredContentSizeCategoryName", size]))
            let menu = element(app, "profile-menu")
            XCTAssertTrue(menu.waitForExistence(timeout: 20))
            let follow = app.buttons["follow"].frame
            let window = app.windows.firstMatch.frame
            phoneWidth = window.width <= 440
            // either layout: the menu ends at the trailing edge of the row
            XCTAssertGreaterThan(menu.frame.maxX, window.maxX - 32, "\(size): menu at \(menu.frame), window \(window)")
            XCTAssertLessThanOrEqual(menu.frame.maxX, window.maxX, size)
            // the layout SwiftUI chose (ViewThatFits), read from the screen, not assumed from the text size: under the
            // avatar the pills start at the leading gutter, beside it they start after the avatar
            if follow.minX < window.minX + 40 {
                sawStacked = true
                XCTAssertEqual(follow.minX, window.minX + 16, accuracy: 2, "\(size): Follow at \(follow)")
                XCTAssertLessThan(element(app, "email-digest").frame.maxX, menu.frame.minX - 20, "\(size): the room is between the actions and the menu")
            }
            app.terminate()
        }
        // on a phone the largest standard text size does not fit beside the avatar: the stacked case was checked
        if phoneWidth { XCTAssertTrue(sawStacked, "no run put the pills under the avatar") }
    }

    /// Owner request: Delegate RC from another profile's menu, typed in billions, at least 5, confirmed first.
    func testDelegateRcFromTheMenuChecksTheAmountAndConfirms() {
        let app = launch(["-openLink", "https://ecency.com/@spike-bob"])
        let menu = element(app, "profile-menu")
        XCTAssertTrue(menu.waitForExistence(timeout: 20))
        menu.tap()
        let item = app.buttons["DELEGATE RC"]
        XCTAssertTrue(item.waitForExistence(timeout: 5), app.debugDescription)
        item.tap()
        let available = element(app, "rc-delegate-available")
        XCTAssertTrue(available.waitForExistence(timeout: 15), app.debugDescription)
        XCTAssertTrue(available.label.contains("64 billion RC"), available.label)
        let amount = element(app, "rc-delegate-amount")
        amount.tap()
        amount.typeText("4")
        XCTAssertTrue(element(app, "rc-delegate-problem").waitForExistence(timeout: 5))
        XCTAssertFalse(app.buttons["rc-delegate-review"].isEnabled)
        amount.typeText("0")
        XCTAssertTrue(element(app, "rc-delegate-problem").waitForNonExistence(timeout: 5), "40 billion is within the 64")
        // the unit stays visible inside the field while typing (owner choice)
        XCTAssertEqual(element(app, "rc-delegate-amount-unit").label, "billion RC", "the field shows its unit")
        app.buttons["rc-delegate-review"].tap()
        XCTAssertTrue(app.alerts.firstMatch.waitForExistence(timeout: 5))
        XCTAssertTrue(app.alerts.firstMatch.staticTexts["Delegate 40 billion RC to @spike-bob?"].exists, app.alerts.firstMatch.debugDescription)
        app.alerts.buttons["Cancel"].tap()
        // review fix: a long amount keeps clear of the unit (the text area ends where the unit starts)
        amount.tap()
        amount.typeText("123456.123456789")
        let unit = element(app, "rc-delegate-amount-unit")
        XCTAssertLessThanOrEqual(amount.frame.maxX, unit.frame.minX, "field \(amount.frame), unit \(unit.frame)")
        XCTAssertTrue(element(app, "rc-delegate-sheet").exists, "cancel kept the sheet and sent nothing")
    }

    /// Delegate RC confirmed, its answer lost: the sheet asks the chain.
    private func rcSheetAskingTheChain() -> XCUIApplication {
        let app = launch(["-openLink", "https://ecency.com/@spike-bob", "-demoUndecided", "YES"])
        let menu = element(app, "profile-menu")
        XCTAssertTrue(menu.waitForExistence(timeout: 20))
        menu.tap()
        let item = app.buttons["DELEGATE RC"]
        XCTAssertTrue(item.waitForExistence(timeout: 5), app.debugDescription)
        item.tap()
        XCTAssertTrue(element(app, "rc-delegate-available").waitForExistence(timeout: 15), app.debugDescription)
        element(app, "rc-delegate-amount").focusAndType("40")
        app.buttons["rc-delegate-review"].tap()
        let confirm = app.alerts.firstMatch.buttons["rc-delegate-confirm"].firstMatch
        XCTAssertTrue(confirm.waitForExistence(timeout: 5), app.debugDescription)
        confirm.tap()
        XCTAssertTrue(element(app, "check-wallet").waitForExistence(timeout: 60), app.debugDescription)
        return app
    }

    /// The sheet covers the app and the chain's word can take minutes: there is a button out of it meanwhile.
    func testTheRcSheetHasACloseButtonWhileTheChainIsAsked() {
        let app = rcSheetAskingTheChain()
        let close = app.buttons["check-close"]
        XCTAssertTrue(close.exists, "a way out while the chain is asked: \(app.debugDescription)")
        close.tap()
        XCTAssertTrue(element(app, "rc-delegate-sheet").waitForNonExistence(timeout: 5))
    }

    func testTheRcSheetCanBeSwipedAwayWhileTheChainIsAsked() {
        let app = rcSheetAskingTheChain()
        let bar = app.navigationBars["Delegate RC to @spike-bob"].firstMatch
        XCTAssertTrue(bar.exists, app.debugDescription)
        bar.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5))
            .press(forDuration: 0.1, thenDragTo: app.windows.firstMatch.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.98)))
        XCTAssertTrue(element(app, "rc-delegate-sheet").waitForNonExistence(timeout: 5), "the app is not locked behind the sheet")
    }

    /// #3734: the summary is the list's first row and moves with the finger (no jump, nothing closes by itself); the
    /// tabs pin under the bar, which then shows the user; a tab switch keeps them pinned; a tap on the user goes back.
    func testTheSummaryScrollsWithTheListAndTheTabsPinUnderTheBar() {
        let app = launch(["-openLink", "https://ecency.com/@spike-bob"])
        XCTAssertTrue(element(app, "profile-name").waitForExistence(timeout: 20))
        XCTAssertFalse(element(app, "profile-compact-header").exists)
        let list = app.scrollViews["profile"]
        XCTAssertTrue(list.waitForExistence(timeout: 10))
        XCTAssertTrue(element(app, "post-options").waitForExistence(timeout: 15), "the blog has cards to scroll")
        let summary = element(app, "profile-summary")
        let tabs = app.buttons["tab-blog"]
        let summaryTop = summary.frame.minY
        let tabsTop = tabs.frame.minY
        // a slow drag held at its end: no fling, the content follows the finger
        let start = list.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.8))
        start.press(forDuration: 0.1, thenDragTo: start.withOffset(CGVector(dx: 0, dy: -120)), withVelocity: .slow, thenHoldForDuration: 0.5)
        let moved = summaryTop - summary.frame.minY
        XCTAssertGreaterThan(moved, 60, "the summary moved with the finger")
        XCTAssertEqual(tabsTop - tabs.frame.minY, moved, accuracy: 1, "the tabs moved with it: one scroll, no jump")
        XCTAssertTrue(summary.exists, "nothing closed")
        let bar = app.navigationBars.firstMatch
        for _ in 0..<3 { list.swipeUp() }
        XCTAssertTrue(element(app, "profile-compact-header").waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertEqual(tabs.frame.minY, bar.frame.maxY, accuracy: 1, "the tabs pinned under the bar")
        app.buttons["tab-posts"].tap()
        RunLoop.current.run(until: Date().addingTimeInterval(1))
        XCTAssertTrue(element(app, "profile-compact-header").exists, "a tab switch keeps the summary away: summary \(element(app, "profile-summary").frame) tabs \(app.buttons["tab-posts"].frame) bar \(bar.frame)")
        XCTAssertEqual(app.buttons["tab-posts"].frame.minY, bar.frame.maxY, accuracy: 1, "and the tabs pinned")
        element(app, "profile-compact-header").tap()
        XCTAssertTrue(element(app, "profile-compact-header").waitForNonExistence(timeout: 5))
        XCTAssertTrue(element(app, "profile-name").isHittable, "back at the summary")
    }

    /// Review of #3734: far down a tab (the summary row long unloaded by the lazy stack), a tab switch still starts
    /// the new tab at its top with the tabs pinned under the bar.
    func testATabSwitchFarDownKeepsTheTabsPinnedUnderTheBar() {
        let app = launch(["-openLink", "https://ecency.com/@spike-bob"])
        XCTAssertTrue(element(app, "profile-name").waitForExistence(timeout: 20))
        let list = app.scrollViews["profile"]
        XCTAssertTrue(element(app, "post-options").waitForExistence(timeout: 15), "the blog has cards to scroll")
        for _ in 0..<12 { list.swipeUp(velocity: .fast) }
        RunLoop.current.run(until: Date().addingTimeInterval(1.5))
        XCTAssertTrue(element(app, "profile-compact-header").waitForExistence(timeout: 5))
        let bar = app.navigationBars.firstMatch
        app.buttons["tab-posts"].tap()
        RunLoop.current.run(until: Date().addingTimeInterval(1.5))
        XCTAssertTrue(element(app, "profile-compact-header").exists, "the summary still away: summary \(element(app, "profile-summary").frame) tabs \(app.buttons["tab-posts"].frame) bar \(bar.frame)")
        XCTAssertEqual(app.buttons["tab-posts"].frame.minY, bar.frame.maxY, accuracy: 1, "the tabs pinned: tabs \(app.buttons["tab-posts"].frame) bar \(bar.frame)")
        // the card's top row (author, options) of the first card on screen: under the tabs, not behind them
        let first = app.buttons.matching(identifier: "post-options").allElementsBoundByIndex.map { $0.frame.minY }.filter { $0 > bar.frame.maxY - 60 }.min() ?? 0
        XCTAssertEqual(first, app.buttons["tab-posts"].frame.maxY, accuracy: 24, "the new tab at its top, right under the tabs")
    }

    /// RN CommentView: a comment row of the profile's Comments tab has the gift, which opens the tipping sheet.
    func testACommentRowOfTheCommentsTabOffersTheTipSheet() {
        let app = launch(["-openLink", "https://ecency.com/@spike-bob"])
        XCTAssertTrue(app.buttons["tab-comments"].waitForExistence(timeout: 20))
        app.buttons["tab-comments"].tap()
        let tip = app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH 'comment-tip-'")).firstMatch
        XCTAssertTrue(tip.waitForExistence(timeout: 15), app.debugDescription)
        XCTAssertEqual(tip.label, "Send tip")
        tip.tap()
        XCTAssertTrue(element(app, "tip-sheet").waitForExistence(timeout: 10), app.debugDescription)
    }

    /// RN commentsTabContent draws its rows with the post screen's Comment: the vote button with the payout and the
    /// voters on the gift's line, the options above; the vote opens the app's one vote sheet.
    func testACommentRowOfTheCommentsTabHasTheVoteAndTheCardActions() {
        let app = launch(["-openLink", "https://ecency.com/@spike-bob"])
        XCTAssertTrue(app.buttons["tab-comments"].waitForExistence(timeout: 20))
        app.buttons["tab-comments"].tap()
        let vote = assertCommentRowActions(app)
        vote.tap()
        XCTAssertTrue(app.buttons["vote-submit"].waitForExistence(timeout: 5), app.debugDescription)
    }

    /// RN CommentView hideContent: a muted comment row shows the cards' hint (the reason, "Tap to reveal") and not its
    /// text, until the hint is tapped (the fake's third comment is gray).
    func testAMutedCommentRowHidesItsTextUntilRevealed() {
        let app = launch(["-openLink", "https://ecency.com/@spike-bob"])
        XCTAssertTrue(app.buttons["tab-comments"].waitForExistence(timeout: 20))
        app.buttons["tab-comments"].tap()
        XCTAssertTrue(app.buttons["comment-spike-bob/re-spike-alice-fake-post-1"].waitForExistence(timeout: 15), app.debugDescription)
        let hint = app.buttons["muted-reveal"]
        for _ in 0..<4 where !hint.exists { app.swipeUp() }
        XCTAssertTrue(hint.waitForExistence(timeout: 5), app.debugDescription)
        let text = app.buttons["comment-spike-bob/re-spike-dave-fake-post-3"]
        XCTAssertFalse(text.exists, "the muted comment's text is hidden")
        hint.tap()
        XCTAssertTrue(text.waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertFalse(hint.exists)
    }

    /// The own Replies tab draws the same rows (RN commentsTabContent, type "replies").
    func testARowOfTheOwnRepliesTabHasTheVoteAndTheCardActions() {
        let app = launch(["-openLink", "https://ecency.com/@spike-alice"])
        XCTAssertTrue(app.buttons["tab-replies"].waitForExistence(timeout: 20))
        app.buttons["tab-replies"].tap()
        assertCommentRowActions(app)
    }

    /// The first comment row's gift, with the vote button, the payout and the voters on its line; returns the vote.
    @discardableResult
    private func assertCommentRowActions(_ app: XCUIApplication) -> XCUIElement {
        let tip = app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH 'comment-tip-'")).firstMatch
        XCTAssertTrue(tip.waitForExistence(timeout: 15), app.debugDescription)
        func onTipLine(_ query: XCUIElementQuery) -> XCUIElement? {
            query.allElementsBoundByIndex.first { abs($0.frame.midY - tip.frame.midY) < 30 }
        }
        let vote = onTipLine(app.buttons.matching(identifier: "vote-button"))
        XCTAssertNotNil(vote, "the comment row has the vote button: \(app.debugDescription)")
        XCTAssertNotNil(onTipLine(app.descendants(matching: .any).matching(identifier: "payout")), "the comment row has the payout")
        XCTAssertNotNil(onTipLine(app.buttons.matching(identifier: "card-voters")), "the comment row has the voters")
        let options = app.buttons.matching(identifier: "post-options").allElementsBoundByIndex
            .first { $0.frame.maxY <= tip.frame.minY && tip.frame.minY - $0.frame.maxY < 200 }
        XCTAssertNotNil(options, "the comment row has the options")
        return vote ?? tip
    }

    func testOwnProfileEditShowsSaveOnChange() {
        let app = launch(["-openScreen", "editProfile"])
        let name = element(app, "field-NAME")
        XCTAssertTrue(name.waitForExistence(timeout: 20), app.debugDescription)
        XCTAssertFalse(element(app, "save-profile").exists)
        name.focusAndType(" Edited")
        XCTAssertTrue(element(app, "save-profile").waitForExistence(timeout: 5), app.debugDescription)
    }

    func testBookmarksTabsList() {
        let app = launch(["-openScreen", "bookmarks"])
        XCTAssertTrue(element(app, "user-spike-alice").waitForExistence(timeout: 20))
        app.buttons["Favorites"].tap()
        XCTAssertTrue(element(app, "user-spike-carol").waitForExistence(timeout: 5), app.debugDescription)
        app.buttons["Tags"].tap()
        XCTAssertTrue(element(app, "tag-photography").waitForExistence(timeout: 5))
    }
}
