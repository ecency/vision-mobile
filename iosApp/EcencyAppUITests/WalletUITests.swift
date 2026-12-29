import XCTest

/// Screenshots of the wallet when the run asks for them (`TEST_RUNNER_WALLET_SHOT_DIR=<folder>`).
enum WalletShots {
    static func save(_ name: String) {
        guard let dir = ProcessInfo.processInfo.environment["WALLET_SHOT_DIR"], !dir.isEmpty else { return }
        let url = URL(fileURLWithPath: dir).appendingPathComponent("wallet-ios-\(name).png")
        try? XCUIScreen.main.screenshot().pngRepresentation.write(to: url)
    }
}

/// The wallet against the debug fake data: synthetic balances and history, nothing reaches a chain.
final class WalletUITests: XCTestCase {
    private func launch(_ extra: [String]) -> XCUIApplication {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments += ["-fakeData", "YES", "-seedAccounts", "YES"] + extra
        app.launch()
        return app
    }

    func testTheWalletTabShowsTheAssetsAndTheirDetails() {
        let app = launch(["-startTab", "WALLET"])
        let points = app.buttons["asset-POINTS"]
        XCTAssertTrue(points.waitForExistence(timeout: 30))
        XCTAssertTrue(app.staticTexts["wallet-total"].waitForExistence(timeout: 5))
        XCTAssertTrue(app.buttons["claim-HP"].exists)
        WalletShots.save("tab")
        app.buttons["asset-HIVE"].tap()
        XCTAssertTrue(app.buttons["action-transfer"].waitForExistence(timeout: 20))
        XCTAssertTrue(app.buttons["action-swap_token"].exists)
        // the pending open order first, then the history newest first (the fixture's pages come ascending)
        let rows = app.descendants(matching: .any).matching(NSPredicate(format: "identifier BEGINSWITH 'activity-'"))
        XCTAssertTrue(rows.firstMatch.waitForExistence(timeout: 20))
        let ids = rows.allElementsBoundByIndex.map(\.identifier).filter { !$0.hasPrefix("activity-912345678") }
        XCTAssertTrue(ids.first?.hasPrefix("activity-1005_") == true, "\(ids)")
        WalletShots.save("details-hive")
        // #2747: web's categories, All first and selected; a category asks the chain again
        let all = app.buttons["history-chip-ALL"]
        XCTAssertTrue(all.waitForExistence(timeout: 10))
        XCTAssertTrue(all.isSelected)
        app.buttons["history-chip-STAKE"].tap()
        expectation(for: NSPredicate(format: "isSelected == true"), evaluatedWith: app.buttons["history-chip-STAKE"])
        waitForExpectations(timeout: 10)
        XCTAssertFalse(app.buttons["history-chip-INTEREST"].exists, "HIVE has no interest")
    }

    /// RN ClaimButton: the pill keeps its own width and sits centred in its asset card, in both directions.
    func testTheClaimPillSitsCentredInItsCard() {
        assertClaimPillsCentred(launch(["-startTab", "WALLET"]), label: "ltr")
    }

    func testTheClaimPillSitsCentredInItsCardRightToLeft() {
        let app = launch(["-startTab", "WALLET", "-AppleLanguages", "(ar)", "-AppleLocale", "ar_SA"])
        assertClaimPillsCentred(app, label: "rtl")
        // the card really is mirrored: the balance sits left of the card's centre
        let card = app.buttons["asset-HP"].frame
        XCTAssertLessThan(app.staticTexts["asset-balance-HP"].frame.midX, card.midX)
    }

    private func assertClaimPillsCentred(_ app: XCUIApplication, label: String) {
        let claim = app.buttons["claim-HP"]
        XCTAssertTrue(claim.waitForExistence(timeout: 30))
        for symbol in ["HP", "POINTS"] {
            let pill = app.buttons["claim-\(symbol)"]
            XCTAssertTrue(pill.waitForExistence(timeout: 10), "\(label) \(symbol)")
            // the card's header button spans the card's width inside its padding: its centre is the card's centre
            let card = app.buttons["asset-\(symbol)"].frame
            let frame = pill.frame
            XCTAssertEqual(frame.midX, card.midX, accuracy: 1, "\(label) \(symbol): pill \(frame) card \(card)")
            XCTAssertLessThan(frame.width, card.width * 0.8, "\(label) \(symbol): the pill keeps its own width")
            XCTAssertGreaterThanOrEqual(frame.height, 44, "\(label) \(symbol): touch target")
        }
        WalletShots.save("claim-\(label)")
    }

    /// Tester report: after a claim the balances stayed as they were until a manual refresh. The fake portfolio never
    /// shows the claim, so the claimed amount must show from the shared state without a refresh. POINTS: the demo
    /// answers the points claim, while it refuses every broadcast (a HIVE, HBD or HP claim).
    func testAClaimShowsInTheBalanceWithoutARefresh() {
        let app = launch(["-startTab", "WALLET"])
        let balance = app.staticTexts["asset-balance-POINTS"]
        XCTAssertTrue(balance.waitForExistence(timeout: 30))
        XCTAssertEqual(balance.label, "1,250.500")
        let claim = app.buttons["claim-POINTS"]
        XCTAssertTrue(claim.waitForExistence(timeout: 10))
        claim.tap()
        expectation(for: NSPredicate(format: "label == %@", "1,251.250"), evaluatedWith: balance)
        waitForExpectations(timeout: 20)
        WalletShots.save("claimed")
    }

    func testATransferFormChecksTheRecipientAndAsksBeforeSending() {
        let app = launch(["-openScreen", "wallet:transfer,transfer,HIVE,hive,spike-bob"])
        let amount = app.textFields["transfer-amount"]
        XCTAssertTrue(amount.waitForExistence(timeout: 30))
        let balance = app.buttons["transfer-balance"]
        expectation(for: NSPredicate(format: "label CONTAINS '1234.567'"), evaluatedWith: balance)
        waitForExpectations(timeout: 20)
        amount.focusAndType("1.5")
        let next = app.buttons["transfer-next"]
        expectation(for: NSPredicate(format: "isEnabled == true"), evaluatedWith: next)
        waitForExpectations(timeout: 20)
        WalletShots.save("transfer")
        // the memo hint put Next under the keyboard on a small window: scrolled into view first. isHittable says
        // true for it there, so the check is its frame against the window's bottom and the keyboard's top
        func nextHidden() -> Bool {
            let keyboard = app.keyboards.firstMatch
            let bottom = min(app.windows.firstMatch.frame.maxY, keyboard.exists ? keyboard.frame.minY : .greatestFiniteMagnitude)
            return next.frame.maxY > bottom - 4
        }
        for _ in 0..<4 where nextHidden() { app.swipeUp() }
        XCTAssertFalse(nextHidden(), "Next scrolled into view: \(next.frame)")
        next.tap()
        XCTAssertTrue(app.buttons["transfer-confirm"].waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["Continue transaction?"].exists)
        // the question names what is signed
        XCTAssertTrue(app.staticTexts["Amount: 1.500 HIVE\nTo: @spike-bob"].exists, app.alerts.firstMatch.debugDescription)
    }

    /// What a form refuses does not stay in its field: the field, the question and the signed amount are one.
    func testAnAmountFieldShowsWhatTheFormKept() {
        let app = launch(["-openScreen", "wallet:transfer,transfer,HIVE,hive,spike-bob"])
        let amount = app.textFields["transfer-amount"]
        XCTAssertTrue(amount.waitForExistence(timeout: 30))
        expectation(for: NSPredicate(format: "label CONTAINS '1234.567'"), evaluatedWith: app.buttons["transfer-balance"])
        waitForExpectations(timeout: 20)
        amount.focusAndType("2000") // more than the balance: the last digit is refused
        amount.waitForValue("200")
        amount.typeText(".12345") // three decimals are kept
        amount.waitForValue("200.123")
        let next = app.buttons["transfer-next"]
        for _ in 0..<4 where !next.isHittable || (app.keyboards.firstMatch.exists && next.frame.maxY > app.keyboards.firstMatch.frame.minY - 4) { app.swipeUp() }
        next.tap()
        XCTAssertTrue(app.staticTexts["Amount: 200.123 HIVE\nTo: @spike-bob"].waitForExistence(timeout: 10), app.alerts.firstMatch.debugDescription)
    }

    func testAPowerDownFieldShowsWhatTheFormKept() {
        let app = launch(["-openScreen", "wallet:transfer,withdraw_vesting,HP,hive"])
        let hp = app.textFields["power-down-hp"]
        XCTAssertTrue(hp.waitForExistence(timeout: 30))
        hp.focusAndType("1.2345")
        hp.waitForValue("1.234")
        hp.typeText("x") // no amount text
        hp.waitForValue("1.234")
    }

    /// RN: with the app lock on, a wallet operation asks for the PIN first. Cancel signs nothing and keeps the form.
    func testWithTheLockOnATransferAsksForThePinBeforeSigning() {
        let app = launch(["-lockDemo", "YES", "-openScreen", "wallet:transfer,transfer,HIVE,hive,spike-bob"])
        XCTAssertTrue(app.staticTexts["pin-message"].waitForExistence(timeout: 30)) // cold start locks
        for digit in "1234" { app.buttons["pin-key-\(digit)"].tap() }
        let amount = app.textFields["transfer-amount"]
        XCTAssertTrue(amount.waitForExistence(timeout: 30))
        expectation(for: NSPredicate(format: "label CONTAINS '1234.567'"), evaluatedWith: app.buttons["transfer-balance"])
        waitForExpectations(timeout: 20)
        amount.focusAndType("1.5")
        let next = app.buttons["transfer-next"]
        expectation(for: NSPredicate(format: "isEnabled == true"), evaluatedWith: next)
        waitForExpectations(timeout: 20)
        // the memo hint put Next under the keyboard on a small window: scrolled into view first. isHittable says
        // true for it there, so the check is its frame against the window's bottom and the keyboard's top
        func nextHidden() -> Bool {
            let keyboard = app.keyboards.firstMatch
            let bottom = min(app.windows.firstMatch.frame.maxY, keyboard.exists ? keyboard.frame.minY : .greatestFiniteMagnitude)
            return next.frame.maxY > bottom - 4
        }
        for _ in 0..<4 where nextHidden() { app.swipeUp() }
        XCTAssertFalse(nextHidden(), "Next scrolled into view: \(next.frame)")
        next.tap()
        let confirm = app.buttons["transfer-confirm"].firstMatch
        XCTAssertTrue(confirm.waitForExistence(timeout: 10))
        confirm.tap()
        XCTAssertTrue(app.staticTexts["pin-message"].waitForExistence(timeout: 10), "the PIN is asked before signing")
        WalletShots.save("transfer-pin")
        app.buttons["pin-close"].tap()
        expectation(for: NSPredicate(format: "exists == false"), evaluatedWith: app.staticTexts["pin-message"])
        waitForExpectations(timeout: 10)
        XCTAssertTrue(amount.exists, "cancel keeps the transfer form")
    }

    /// #3633: RN transferFavoritesSheet: add a favourite by name, find it, and pick it as the recipient.
    func testTheFavouritesSheetAddsAFavouriteAndPicksItAsTheRecipient() {
        let app = launch(["-openScreen", "wallet:transfer,transfer,HIVE,hive"])
        let open = app.buttons["transfer-favorites"]
        XCTAssertTrue(open.waitForExistence(timeout: 30))
        open.tap()
        XCTAssertTrue(app.buttons["favorite-spike-carol"].waitForExistence(timeout: 15), app.debugDescription)
        app.buttons["favorites-add-toggle"].tap()
        let name = app.textFields["favorites-add-name"]
        XCTAssertTrue(name.waitForExistence(timeout: 5))
        name.focusAndType("@Spike-Erin")
        let save = app.buttons["favorites-add-save"]
        expectation(for: NSPredicate(format: "isEnabled == true"), evaluatedWith: save)
        waitForExpectations(timeout: 10)
        save.tap()
        let added = app.buttons["favorite-spike-erin"]
        XCTAssertTrue(added.waitForExistence(timeout: 15), app.debugDescription)
        XCTAssertFalse(app.buttons["favorite-spike-carol"].exists, "the search shows the new one")
        added.tap()
        let to = app.textFields["transfer-to"]
        expectation(for: NSPredicate(format: "value == 'spike-erin'"), evaluatedWith: to)
        waitForExpectations(timeout: 10)
    }

    /// Tester report "unable to send Points gifts on comments": the gift under a comment tips that comment's author in
    /// POINTS, through the same signing as a transfer (a posting-key login is asked for the active key).
    func testAPointsTipOnACommentReachesSigning() {
        let app = launch(["-homeFilter", "trending"])
        let card = app.buttons.matching(identifier: "post-card").firstMatch
        XCTAssertTrue(card.waitForExistence(timeout: 30))
        card.tap()
        XCTAssertTrue(app.staticTexts["post-title"].waitForExistence(timeout: 15))
        let comment = app.staticTexts["First fixture comment."]
        for _ in 0..<12 where !(comment.exists && comment.isHittable) { app.swipeUp() }
        XCTAssertTrue(comment.isHittable, app.debugDescription)
        // the comment's own gift: below its text, never the pinned post footer's (scrolled into view if needed)
        let footer = app.descendants(matching: .any)["post-footer"]
        func commentTips() -> [XCUIElement] {
            // the comment's and the footer's frames read once per look, not once per button
            let below = comment.frame.maxY
            let pinned = footer.exists ? footer.frame : .null
            let bottom = app.windows.firstMatch.frame.maxY
            return app.buttons.matching(identifier: "tip").allElementsBoundByIndex.filter {
                let f = $0.frame
                return f.minY > below && f.maxY < bottom && !pinned.intersects(f)
            }
        }
        for _ in 0..<3 where commentTips().isEmpty { app.swipeUp() }
        let tip = try! XCTUnwrap(commentTips().min { $0.frame.minY < $1.frame.minY }, app.debugDescription)
        tip.tap()
        XCTAssertTrue(app.staticTexts["Support @spike-bob"].waitForExistence(timeout: 15), app.debugDescription)
        let points = app.buttons["tip-currency-POINTS"]
        XCTAssertTrue(points.waitForExistence(timeout: 10))
        points.tap()
        expectation(for: NSPredicate(format: "isSelected == true"), evaluatedWith: points)
        waitForExpectations(timeout: 10)
        app.textFields["tip-amount"].focusAndType("1")
        let send = app.buttons["tip-send"]
        expectation(for: NSPredicate(format: "isEnabled == true"), evaluatedWith: send)
        waitForExpectations(timeout: 10)
        send.tap()
        let confirm = app.alerts.firstMatch.buttons["tip-confirm"].firstMatch
        XCTAssertTrue(confirm.waitForExistence(timeout: 10), app.debugDescription)
        XCTAssertTrue(app.alerts.firstMatch.staticTexts["Send 1 POINTS to @spike-bob?"].exists, app.debugDescription)
        confirm.tap()
        XCTAssertTrue(app.secureTextFields["upgrade-key"].waitForExistence(timeout: 15), "the active key is asked: \(app.debugDescription)")
    }

    /// A Hive user's request: a reward's details name the post that earned it, and tapping that opens the post.
    func testARewardsPostLinkInItsDetailsOpensThePost() {
        let app = launch(["-openScreen", "wallet:assetDetails,HP"])
        let row = app.descendants(matching: .any).matching(NSPredicate(format: "identifier BEGINSWITH 'activity-1006_'")).firstMatch
        XCTAssertTrue(row.waitForExistence(timeout: 30))
        row.tap()
        // the row's identifier covers its children, so the link is found by its text
        let link = app.buttons.matching(NSPredicate(format: "label == '@spike-alice/fake-post-1'")).firstMatch
        XCTAssertTrue(link.waitForExistence(timeout: 10))
        link.tap()
        XCTAssertTrue(app.staticTexts["post-title"].waitForExistence(timeout: 20))
    }

    /// Older pages without a row of the asset: the list says there is more, and a tap reads on until the older row shows.
    func testAHistoryWithAQuietStretchOffersToGoOn() {
        let app = launch(["-openScreen", "wallet:assetDetails,HBD"])
        let rows = app.descendants(matching: .any)
        XCTAssertTrue(rows.matching(NSPredicate(format: "identifier BEGINSWITH 'activity-1005_'")).firstMatch.waitForExistence(timeout: 30), app.debugDescription)
        let more = app.buttons["history-more"].firstMatch
        for _ in 0..<4 where !(more.waitForExistence(timeout: 3) && more.isHittable) { app.swipeUp() }
        XCTAssertTrue(more.exists, "the list does not look complete: \(app.debugDescription)")
        let older = rows.matching(NSPredicate(format: "identifier BEGINSWITH 'activity-990_'")).firstMatch
        XCTAssertFalse(older.exists)
        more.tap()
        XCTAssertTrue(older.waitForExistence(timeout: 10), app.debugDescription)
        XCTAssertTrue(more.waitForNonExistence(timeout: 10), "that was the last page")
    }

    /// Two schedules to one person are two rows, and the question tells which one ends.
    func testOneOfTwoSchedulesToAPersonIsNamedBeforeItEnds() {
        let app = launch(["-openScreen", "wallet:assetDetails,HIVE"])
        let summary = app.descendants(matching: .any)["summary-Total Recurrent Transfers"].firstMatch
        XCTAssertTrue(summary.waitForExistence(timeout: 30), app.debugDescription)
        summary.tap()
        let second = app.buttons["recurrent-delete-spike-bob:1"].firstMatch
        XCTAssertTrue(second.waitForExistence(timeout: 10), app.debugDescription)
        XCTAssertTrue(app.buttons["recurrent-delete-spike-bob"].exists)
        XCTAssertTrue(app.staticTexts["5.000 HIVE"].exists && app.staticTexts["1.500 HIVE"].exists, "each row shows its own amount")
        second.tap()
        XCTAssertTrue(app.alerts.firstMatch.staticTexts["Unsubscribe recurrent transfer to spike-bob?\nAmount: 1.500 HIVE"].waitForExistence(timeout: 10), app.debugDescription)
        app.alerts.firstMatch.buttons["Cancel"].firstMatch.tap()
    }

    /// The check-in and the login are one word in German: each way to earn shows once, with its own points.
    func testThePointsScreenShowsEveryWayToEarnInGerman() {
        let app = launch(["-openScreen", "wallet:assetDetails,POINTS", "-AppleLanguages", "(de)", "-AppleLocale", "de_DE"])
        let row = app.descendants(matching: .any)["points-earn"].firstMatch
        XCTAssertTrue(row.waitForExistence(timeout: 30))
        let ways = row.buttons.allElementsBoundByIndex.map(\.label)
        XCTAssertEqual(ways.count, 9, "\(ways)")
        XCTAssertEqual(Set(ways).count, 9, "\(ways)")
    }

    func testOtherWalletScreensOpen() {
        let cases: [(String, String, String)] = [
            ("wallet:transfer,delegate_vesting_shares,HP,hive,spike-bob", "delegate-hp", "delegate"),
            ("wallet:transfer,withdraw_vesting,HP,hive,", "power-down-hp", "powerdown"),
            ("wallet:trade,HIVE", "trade-from", "trade"),
            ("wallet:redeem,boost_plus,", "redeem-next", "redeem"),
            ("wallet:assetDetails,HP", "action-delegate_vesting_shares", "details-hp"),
            ("wallet:assetsSelect", "selected-LEO", "assets"),
        ]
        for (screen, element, shot) in cases {
            let app = launch(["-openScreen", screen])
            let found = app.descendants(matching: .any)[element]
            XCTAssertTrue(found.waitForExistence(timeout: 30), screen)
            sleep(2)
            WalletShots.save(shot)
            app.terminate()
        }
    }

    /// #3724: an inactive account's wallet offers the @ecency proxy; the sheet explains it before anything is signed.
    func testAnInactiveAccountsWalletOffersTheEcencyProxy() {
        let app = launch(["-startTab", "WALLET", "-demoGovernance", "inactive"])
        let card = app.descendants(matching: .any)["governance-card"]
        XCTAssertTrue(card.waitForExistence(timeout: 30))
        XCTAssertTrue(app.buttons["governance-vote-yourself"].exists)
        XCTAssertTrue(app.buttons["governance-dismiss"].exists)
        WalletShots.save("governance-card")
        app.buttons["governance-set-proxy"].tap()
        let confirm = app.buttons["governance-confirm"]
        XCTAssertTrue(confirm.waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["governance-point-0"].exists)
        XCTAssertTrue(app.descendants(matching: .any)["governance-sheet"].exists)
        WalletShots.save("governance-sheet")
        confirm.tap()
        // the demo account holds no active key: signing asks for the active key upgrade (the proxy needs active)
        let upgradeCancel = app.buttons["upgrade-cancel"]
        XCTAssertTrue(upgradeCancel.waitForExistence(timeout: 20))
        upgradeCancel.tap()
        // nothing was signed: the governance sheet is back, ready to confirm again or cancel
        expectation(for: NSPredicate(format: "isEnabled == true"), evaluatedWith: confirm)
        waitForExpectations(timeout: 10)
        app.buttons["governance-cancel"].tap()
        expectation(for: NSPredicate(format: "exists == false"), evaluatedWith: confirm)
        waitForExpectations(timeout: 10)
        let setProxy = app.buttons["governance-set-proxy"]
        XCTAssertTrue(setProxy.waitForExistence(timeout: 10))
        XCTAssertTrue(setProxy.isHittable, "the card, not a sheet over it")
    }

    /// "Remind Later" hides the card (the choice is a dialog; its buttons show twice in the tree, so firstMatch).
    func testRemindLaterHidesTheGovernanceCard() {
        let app = launch(["-startTab", "WALLET", "-demoGovernance", "inactive"])
        let dismiss = app.buttons["governance-dismiss"]
        XCTAssertTrue(dismiss.waitForExistence(timeout: 30))
        dismiss.tap()
        let later = app.buttons["governance-later"]
        XCTAssertTrue(later.firstMatch.waitForExistence(timeout: 10))
        later.firstMatch.tap()
        let card = app.descendants(matching: .any)["governance-card"]
        expectation(for: NSPredicate(format: "exists == false"), evaluatedWith: card)
        waitForExpectations(timeout: 10)
    }

    /// Without the demo flag the fake accounts' governance counts: no card.
    func testAWalletWhoseGovernanceCountsHasNoCard() {
        let app = launch(["-startTab", "WALLET"])
        XCTAssertTrue(app.buttons["asset-POINTS"].waitForExistence(timeout: 30))
        // the card's read runs apart from the wallet's: give it time to show before saying it does not
        XCTAssertFalse(app.descendants(matching: .any)["governance-card"].waitForExistence(timeout: 8))
    }
}
