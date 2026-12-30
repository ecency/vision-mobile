import XCTest

/// The dApp browser and its bridge, the QR scanner, the share flow and the proposal card against the debug fake
/// data: nothing is signed or broadcast anywhere (the fake transport refuses every broadcast).
final class PlatformUITests: XCTestCase {
    private func launch(_ extra: [String], signedIn: Bool = true) -> XCUIApplication {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments += ["-fakeData", "YES", "-seedAccounts", signedIn ? "YES" : "NO"] + extra
        app.launch()
        return app
    }

    private func any(_ app: XCUIApplication, _ id: String) -> XCUIElement { app.descendants(matching: .any)[id].firstMatch }

    /// Cancels what the page asked for on load, once its sheet stands: iOS drops a touch while a sheet still slides in, and
    /// a tap does not wait for one that the page opened. Its yes works a second after it opened.
    private func cancelTheRequest(_ app: XCUIApplication) {
        XCTAssertTrue(any(app, "bridge-sheet").waitForExistence(timeout: 20))
        XCTAssertTrue(app.buttons["bridge-confirm"].wait(for: \.isEnabled, toEqual: true, timeout: 10))
        app.buttons["bridge-cancel"].tap()
        XCTAssertTrue(any(app, "bridge-sheet").waitForNonExistence(timeout: 10))
    }

    func testExploreOpensADappInItsTabAndTabsAddAndClose() {
        let app = launch(["-openScreen", "explore"])
        let peakd = app.buttons["dapp-PeakD"]
        XCTAssertTrue(peakd.waitForExistence(timeout: 15))
        peakd.tap()
        XCTAssertTrue(app.buttons["browser-reload"].waitForExistence(timeout: 10), "a page shows the browser header")
        XCTAssertTrue(app.textFields["browser-url"].exists)
        app.buttons["browser-add-tab"].tap()
        XCTAssertTrue(app.buttons["dapp-Ecency"].waitForExistence(timeout: 10), "a new tab starts on the directory")
        XCTAssertTrue(any(app, "browser-close-tab-2").waitForExistence(timeout: 5))
        app.buttons["browser-close-tab-2"].tap()
        XCTAssertTrue(app.buttons["browser-reload"].waitForExistence(timeout: 10), "back on the first tab's page")
    }

    /// Owner request: Explore closed and opened again in the session shows the tabs it had.
    func testExploreOpenedAgainShowsItsTabs() {
        let app = launch(["-openScreen", "explore"])
        let peakd = app.buttons["dapp-PeakD"]
        XCTAssertTrue(peakd.waitForExistence(timeout: 15))
        peakd.tap()
        XCTAssertTrue(app.buttons["browser-reload"].waitForExistence(timeout: 10))
        app.buttons["browser-add-tab"].tap()
        XCTAssertTrue(app.buttons["dapp-Ecency"].waitForExistence(timeout: 10))
        // the new tab is on the directory: its first header button closes Explore
        app.buttons["browser-home"].tap()
        XCTAssertTrue(app.buttons["dapp-Ecency"].waitForNonExistence(timeout: 10), "Explore closed")

        let menu = app.buttons["account-menu"]
        XCTAssertTrue(menu.waitForExistence(timeout: 15))
        menu.tap()
        let explore = app.buttons["menu-explore"]
        XCTAssertTrue(explore.waitForExistence(timeout: 10))
        for _ in 0..<6 where !explore.isHittable { any(app, "drawer-main").swipeUp() }
        explore.tap()
        XCTAssertTrue(any(app, "browser-tab-1").waitForExistence(timeout: 15), app.debugDescription)
        XCTAssertTrue(any(app, "browser-tab-2").exists, "both tabs are back")
        XCTAssertTrue(app.buttons["dapp-PeakD"].exists, "the tab that was active, the directory, is active again")
        any(app, "browser-tab-1").tap()
        XCTAssertTrue(app.buttons["browser-reload"].waitForExistence(timeout: 10), "the kept page shows in its tab")
        XCTAssertTrue(app.webViews.firstMatch.waitForExistence(timeout: 10))
    }

    func testABridgeRequestShowsTheWebViewsOriginAndCancelRejectsIt() {
        let app = launch(["-openScreen", "dapp"])
        let sheet = any(app, "bridge-sheet")
        XCTAssertTrue(sheet.waitForExistence(timeout: 20), "the synthetic dApp asks for a vote on load")
        XCTAssertEqual(app.staticTexts["bridge-host"].label, "dapp.example")
        XCTAssertEqual(app.staticTexts["bridge-authority"].label, "POSTING")
        XCTAssertEqual(app.staticTexts["bridge-title"].label, "Vote")
        cancelTheRequest(app)
        // the page hears the rejection through the bridge
        let rejected = app.webViews.staticTexts.containing(NSPredicate(format: "label CONTAINS 'User rejected the request.'")).firstMatch
        XCTAssertTrue(rejected.waitForExistence(timeout: 10))
    }

    func testATappedLinkInAPageAsksEachTime() {
        let app = launch(["-openScreen", "dapp"])
        cancelTheRequest(app)
        let link = app.webViews.links["Vote link"].firstMatch
        for _ in 0..<2 {
            XCTAssertTrue(link.waitForExistence(timeout: 10))
            link.tap()
            XCTAssertTrue(app.buttons["link-approve"].waitForExistence(timeout: 10))
            XCTAssertTrue(app.staticTexts["Requested by the page dapp.example"].exists, app.debugDescription)
            app.buttons["link-cancel"].tap()
            XCTAssertTrue(app.buttons["link-approve"].waitForNonExistence(timeout: 10))
        }
    }

    /// The page presses the link itself, long after the tap: the user opens it, then answers what it asks for.
    func testALinkPressedWithoutATapIsOpenedByTheUser() {
        let app = launch(["-openScreen", "dapp"])
        cancelTheRequest(app)
        let later = app.webViews.buttons["Vote link in 6 seconds"].firstMatch
        XCTAssertTrue(later.waitForExistence(timeout: 10))
        later.tap()
        let ask = app.alerts["Open this link in Ecency?"]
        XCTAssertTrue(ask.waitForExistence(timeout: 15))
        XCTAssertFalse(app.buttons["link-approve"].exists)
        ask.buttons["Open"].firstMatch.tap()
        XCTAssertTrue(app.buttons["link-approve"].waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["Requested by the page dapp.example"].exists, app.debugDescription)
        app.buttons["link-cancel"].tap()
        XCTAssertTrue(app.buttons["link-approve"].waitForNonExistence(timeout: 10))
        // not opened: the page asks no more
        later.tap()
        XCTAssertTrue(ask.waitForExistence(timeout: 15))
        ask.buttons["Cancel"].firstMatch.tap()
        XCTAssertTrue(ask.waitForNonExistence(timeout: 10))
        later.tap()
        XCTAssertFalse(ask.waitForExistence(timeout: 9))
        XCTAssertFalse(app.buttons["link-approve"].exists)
    }

    func testSeveralOperationsAreConfirmedOnceTheLastWasInView() {
        let app = launch(["-openScreen", "dapp"])
        cancelTheRequest(app)
        let several = app.webViews.buttons["Four votes"].firstMatch
        XCTAssertTrue(several.waitForExistence(timeout: 10))
        several.tap()
        let confirm = app.buttons["bridge-confirm"]
        XCTAssertTrue(confirm.waitForExistence(timeout: 10))
        XCTAssertEqual(any(app, "bridge-row-Operations").label, "4")
        XCTAssertTrue(app.staticTexts["1 of 4: Vote"].exists)
        let more = any(app, "bridge-more")
        XCTAssertTrue(more.waitForExistence(timeout: 5))
        XCTAssertFalse(confirm.isEnabled)
        for _ in 0..<5 where more.exists { any(app, "bridge-sheet").swipeUp() }
        XCTAssertTrue(more.waitForNonExistence(timeout: 5))
        confirm.tapOnceEnabled()
        XCTAssertTrue(confirm.waitForNonExistence(timeout: 10))
    }

    func testALongFieldIsShownWholeOnTheSheet() {
        let app = launch(["-openScreen", "dapp"])
        cancelTheRequest(app)
        // the demo page pads a custom_json with 2,001 spaces and a 1,500 character note before the transfer
        let padded = app.webViews.buttons["Padded custom json"].firstMatch
        XCTAssertTrue(padded.waitForExistence(timeout: 10))
        padded.tap()
        XCTAssertTrue(any(app, "bridge-sheet").waitForExistence(timeout: 20))
        let json = app.staticTexts["bridge-row-json"]
        XCTAssertTrue(json.waitForExistence(timeout: 20))
        // the row can exist a moment before its text does (a full run read an empty label once): wait for the text
        let whole = NSPredicate(format: "label ENDSWITH %@", "\"to\":\"spike-mallory\",\"quantity\":\"1000\"}")
        let shown = XCTNSPredicateExpectation(predicate: whole, object: json)
        XCTAssertEqual(XCTWaiter().wait(for: [shown], timeout: 20), .completed, json.label)
        let line = app.staticTexts["bridge-authority"].frame.height
        XCTAssertGreaterThan(json.frame.height, line * 8, "the value is not clipped to four lines")
    }

    func testAConfirmedRequestThatFailsAnswersThePageWithTheError() {
        let app = launch(["-openScreen", "dapp"])
        XCTAssertTrue(any(app, "bridge-sheet").waitForExistence(timeout: 20))
        app.buttons["bridge-confirm"].tapOnceEnabled()
        // the fake transport refuses every broadcast: the page gets an error, never a success
        let answered = app.webViews.staticTexts.containing(NSPredicate(format: "label CONTAINS '\"success\":false'")).firstMatch
        XCTAssertTrue(answered.waitForExistence(timeout: 30))
    }

    func testASharedTextAsksWhereItGoesThenOpensTheEditorWithIt() {
        let app = launch(["-demoShare", "Shared from another app"])
        let blog = app.buttons["share-blog"]
        XCTAssertTrue(blog.waitForExistence(timeout: 15))
        XCTAssertTrue(app.buttons["share-wave"].exists)
        blog.tap()
        let body = app.textViews["editor-body"]
        XCTAssertTrue(body.waitForExistence(timeout: 15))
        expectation(for: NSPredicate(format: "value CONTAINS 'Shared from another app'"), evaluatedWith: body)
        waitForExpectations(timeout: 15)
    }

    func testTheProposalCardIsDismissedForever() {
        // an established account: a new one sees the card only after Getting started (#3728)
        let app = launch(["-demoEstablished", "YES"])
        let card = any(app, "proposal-card")
        XCTAssertTrue(card.waitForExistence(timeout: 20))
        XCTAssertEqual(app.staticTexts["proposal-title"].label, "Enjoying Ecency!")
        app.buttons["proposal-dismiss"].tap()
        let forever = app.buttons["Forever"].firstMatch
        XCTAssertTrue(forever.waitForExistence(timeout: 5))
        forever.tap()
        expectation(for: NSPredicate(format: "exists == false"), evaluatedWith: card)
        waitForExpectations(timeout: 10)
    }

    func testAScannedProfileLinkClosesTheScannerAndOpensTheProfile() {
        // the simulator has no camera: -qrScan reads that value as if a code was scanned
        let app = launch(["-openScreen", "qr", "-qrScan", "https://ecency.com/@spike-bob"])
        addUIInterruptionMonitor(withDescription: "camera") { alert in
            for label in ["Allow", "OK", "Don’t Allow"] where alert.buttons[label].exists {
                alert.buttons[label].firstMatch.tap()
                return true
            }
            return false
        }
        XCTAssertTrue(any(app, "profile").waitForExistence(timeout: 20))
        XCTAssertTrue(any(app, "qr-scan").waitForNonExistence(timeout: 10))
    }

    /// The website's "Login to Mobile App" code, its tokens written as the website's URLSearchParams writes them: next to
    /// accounts that are here, and as the first one.
    func testTheWebsitesLoginCodeSignsInFromTheScanner() {
        let code = "ecency://auth-transfer?username=spike-carol&accessToken=a%2Bb%2Fc%3D%3D&refreshToken=refresh-spike-carol&expiresIn=604800"
        for signedIn in [true, false] {
            let app = launch(["-openScreen", "qr", "-qrScan", code], signedIn: signedIn)
            XCTAssertTrue(app.staticTexts["auth-transfer"].waitForExistence(timeout: 20), app.debugDescription)
            XCTAssertTrue(any(app, "qr-scan").waitForNonExistence(timeout: 10))
            let menu = app.buttons["account-menu"]
            XCTAssertEqual(menu.label.contains("@spike-alice"), signedIn, "it asks first: \(menu.label)")
            XCTAssertFalse(menu.label.contains("@spike-carol"), menu.label)
            app.buttons["link-approve"].tapOnceEnabled()
            expectation(for: NSPredicate(format: "label == 'Account @spike-carol'"), evaluatedWith: menu)
            waitForExpectations(timeout: 15)
        }
    }

    func testTheTransferRecipientHasAScanButton() {
        let app = launch(["-openScreen", "wallet:transfer,transfer,HIVE,hive,"])
        XCTAssertTrue(app.buttons["transfer-scan"].waitForExistence(timeout: 15))
    }
}
