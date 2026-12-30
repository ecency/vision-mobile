import XCTest

/// The question about a stored key that is also the account's owner key (`-demoOwnerKey`: spike-alice with a throwaway key).
final class OwnerKeyUITests: XCTestCase {
    private func launch(_ step: String, _ extra: [String] = []) -> XCUIApplication {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments += ["-fakeData", "YES", "-seedAccounts", "YES", "-homeFilter", "trending", "-demoOwnerKey", step] + extra
        app.launch()
        return app
    }

    private func isAsked(_ app: XCUIApplication, _ why: String, line: UInt = #line) {
        XCTAssertTrue(app.buttons["owner-key-later"].waitForExistence(timeout: 20), why, line: line)
    }

    private func isGone(_ element: XCUIElement, _ why: String, line: UInt = #line) {
        XCTAssertTrue(element.waitForNonExistence(timeout: 10), why, line: line)
    }

    private func value(_ app: XCUIApplication) -> XCUIElement { app.descendants(matching: .any)["owner-key-value"].firstMatch }

    func testTheKeyGoesOnlyOnceItWasShownAndTheLastQuestionAnsweredWithYes() {
        let app = launch("asked")
        isAsked(app, "the app asks by itself")
        XCTAssertTrue(app.staticTexts["owner-key-body"].label.contains("@spike-alice"))
        XCTAssertFalse(value(app).exists, "no key without a tap")
        XCTAssertFalse(app.buttons["owner-key-saved"].exists, "nor its removal")
        app.buttons["owner-key-show"].tap()
        XCTAssertTrue(value(app).waitForExistence(timeout: 10))
        XCTAssertEqual(value(app).label, "Owner Key, private key shown", "VoiceOver only hears that it shows")
        XCTAssertGreaterThan(value(app).frame.height, 50, "all of the key, in more than one line")

        app.buttons["owner-key-copy"].tap()
        XCTAssertTrue(app.alerts["Warning"].waitForExistence(timeout: 5))
        app.alerts["Warning"].buttons["Cancel"].firstMatch.tap()
        isGone(app.alerts["Warning"], "nothing copied")

        let last = app.alerts["Remove the key from this app?"]
        app.buttons["owner-key-saved"].tap()
        XCTAssertTrue(last.waitForExistence(timeout: 5))
        last.buttons["Cancel"].firstMatch.tap()
        isGone(last, "answered with no")
        XCTAssertTrue(value(app).exists, "the key and its question stay")
        app.buttons["owner-key-saved"].tap()
        XCTAssertTrue(last.waitForExistence(timeout: 5))
        last.buttons["Remove key"].firstMatch.tap()
        isGone(app.buttons["owner-key-later"], "the question is answered")
        XCTAssertTrue(app.alerts.firstMatch.waitForExistence(timeout: 10), "what the account can do now")
        XCTAssertTrue(app.alerts.firstMatch.staticTexts.containing(NSPredicate(format: "label CONTAINS '@spike-alice'")).firstMatch.exists)
    }

    func testASheetPulledDownIsLaterAlsoForTheNextStart() {
        let app = launch("shown")
        XCTAssertTrue(value(app).waitForExistence(timeout: 20))
        let title = app.staticTexts["owner-key-title"]
        let grip = title.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5))
        grip.press(forDuration: 0.05, thenDragTo: grip.withOffset(CGVector(dx: 0, dy: 600)), withVelocity: .fast, thenHoldForDuration: 0)
        isGone(title, "pulled down")
        XCTAssertTrue(app.buttons["account-menu"].waitForExistence(timeout: 5))
        app.buttons["account-menu"].tap()
        XCTAssertTrue(app.buttons["menu-settings"].waitForExistence(timeout: 5), "the app goes on")
        app.terminate()
        app.launchArguments = ["-fakeData", "YES", "-keepFakeStore", "YES", "-homeFilter", "trending"]
        app.launch()
        XCTAssertTrue(app.buttons["account-menu"].waitForExistence(timeout: 20))
        XCTAssertFalse(app.buttons["owner-key-later"].waitForExistence(timeout: 5), "not for a week")
        // the key is still there: a sign-out names it, and called off it asks at once
        app.buttons["account-menu"].tap()
        XCTAssertTrue(app.buttons["menu-logout"].waitForExistence(timeout: 5))
        app.buttons["menu-logout"].tap()
        let logout = app.alerts["Are you sure you want to logout?"]
        XCTAssertTrue(logout.waitForExistence(timeout: 5))
        XCTAssertTrue(logout.staticTexts.containing(NSPredicate(format: "label CONTAINS 'the owner key of @spike-alice'")).firstMatch.exists)
        logout.buttons["Cancel"].firstMatch.tap()
        isAsked(app, "asked again")
    }

    func testAfterLaterTheNextAccountIsAskedInASheetOfItsOwn() {
        let app = launch("both")
        isAsked(app, "the first account")
        let first = app.staticTexts["owner-key-body"].label
        app.buttons["owner-key-later"].tap()
        let next = app.staticTexts.matching(identifier: "owner-key-body").containing(NSPredicate(format: "NOT label == %@", first)).firstMatch
        XCTAssertTrue(next.waitForExistence(timeout: 10), "the next account")
        XCTAssertTrue(first.contains("@spike-alice") && next.label.contains("@spike-bob"), "\(first) / \(next.label)")
        app.buttons["owner-key-show"].tap()
        XCTAssertTrue(value(app).waitForExistence(timeout: 10))
        app.buttons["owner-key-later"].tap()
        isGone(app.buttons["owner-key-later"], "both were put off")
    }

    /// Nearly everybody who comes from the RN app with a password sees this one: its own words, and nothing to tell afterwards.
    func testAKeyTheRnAppKeptHasWordsOfItsOwn() {
        let app = launch("oldapp")
        isAsked(app, "asked")
        XCTAssertTrue(app.staticTexts["owner-key-body"].label.hasPrefix("The earlier version of Ecency kept the owner key of @spike-alice for you."))
        XCTAssertTrue(app.staticTexts["owner-key-note"].label.hasPrefix("You can also do this later."))
        app.buttons["owner-key-show"].tap()
        XCTAssertTrue(value(app).waitForExistence(timeout: 10))
        app.buttons["owner-key-saved"].tap()
        let last = app.alerts["Remove the key from this app?"]
        XCTAssertTrue(last.waitForExistence(timeout: 5))
        XCTAssertTrue(last.staticTexts.containing(NSPredicate(format: "label CONTAINS 'Posting, voting and payments work as before.'")).firstMatch.exists)
        last.buttons["Remove key"].firstMatch.tap()
        isGone(app.buttons["owner-key-later"], "the question is answered")
        XCTAssertFalse(app.alerts.firstMatch.waitForExistence(timeout: 3), "no key in use went, so there is nothing to tell")
    }

    func testLaterCountsForEveryKeyTheRnAppKept() {
        let app = launch("oldapp-both")
        isAsked(app, "one account")
        app.buttons["owner-key-later"].tap()
        isGone(app.buttons["owner-key-later"], "put off")
        XCTAssertFalse(app.buttons["owner-key-later"].waitForExistence(timeout: 3), "the other account waits too")
    }

    func testTheKeyLeavesTheScreenWithTheAppAndTheQuestionStays() {
        let app = launch("shown")
        XCTAssertTrue(value(app).waitForExistence(timeout: 20))
        XCUIDevice.shared.press(.home)
        RunLoop.current.run(until: Date().addingTimeInterval(1))
        app.activate()
        isAsked(app, "back from the password manager")
        XCTAssertFalse(value(app).exists)
        XCTAssertTrue(app.buttons["owner-key-saved"].exists, "it was seen, so it can be answered now")
    }

    func testWithTheLockOnThePinIsAskedOverTheSheet() {
        let app = launch("asked", ["-lockDemo", "YES"])
        XCTAssertTrue(app.buttons["pin-key-1"].waitForExistence(timeout: 20))
        XCTAssertFalse(app.buttons["owner-key-later"].waitForExistence(timeout: 6), "not while the app is locked")
        type(app, "1234")
        isAsked(app, "after the unlock")
        app.buttons["owner-key-show"].tap()
        XCTAssertTrue(app.staticTexts["pin-message"].waitForExistence(timeout: 10))
        type(app, "1234")
        XCTAssertTrue(value(app).waitForExistence(timeout: 10))
    }

    /// That pad can end in a wipe. The lock screen, which anybody may read, says nothing of a key.
    func testThePinPadOverTheSheetNamesTheKeyAWipeTakes() {
        let app = launch("asked", ["-lockDemo", "YES"])
        let goes = NSPredicate(format: "label CONTAINS 'Still stored here: the owner key of @spike-alice, or the one before it. It goes too, for good.'")
        func forgotten(names: Bool, _ place: String) {
            XCTAssertTrue(app.buttons["pin-forgot"].waitForExistence(timeout: 20), place)
            app.buttons["pin-forgot"].tap()
            let question = app.alerts["Warning"]
            XCTAssertTrue(question.waitForExistence(timeout: 5), place)
            XCTAssertEqual(question.staticTexts.containing(goes).firstMatch.exists, names, place)
            question.buttons["Cancel"].firstMatch.tap()
            isGone(question, place)
        }
        forgotten(names: false, "the lock screen")
        type(app, "1234")
        isAsked(app, "after the unlock")
        app.buttons["owner-key-show"].tap()
        forgotten(names: true, "the pad over the question")
        press(app, "0000")
        press(app, "0000")
        let warning = app.staticTexts.matching(identifier: "pin-message").containing(goes).firstMatch
        XCTAssertTrue(warning.waitForExistence(timeout: 10), "before the last try")
        XCTAssertTrue(app.buttons["pin-key-1"].isHittable, "the keypad is where it was")
        type(app, "1234")
        XCTAssertTrue(value(app).waitForExistence(timeout: 10), "nothing was wiped")
    }

    private func press(_ app: XCUIApplication, _ pin: String) {
        // the pad takes nothing while it checks the last entry
        wait(for: [expectation(for: NSPredicate(format: "isEnabled == true"), evaluatedWith: app.buttons["pin-key-1"])], timeout: 20)
        for digit in pin { app.buttons["pin-key-\(digit)"].tap() }
    }

    private func type(_ app: XCUIApplication, _ pin: String) {
        press(app, pin)
        isGone(app.staticTexts["pin-message"], "unlocked")
    }

    func testTheKeysSheetLeavesTheQuestionWhereItWas() {
        let app = launch("asked", ["-openScreen", "backupKeys"])
        // whichever comes first: with the lock off the keys sheet asks for a PIN, and the question waits until it is gone
        let warning = app.alerts["Warning"]
        XCTAssertTrue(warning.waitForExistence(timeout: 20))
        warning.buttons["Cancel"].firstMatch.tap()
        isAsked(app, "once the keys sheet is gone")
    }

    /// And called off, it asks the question again: the key can be saved then.
    func testEverySignOutSaysThatTheKeyGoesToo() {
        let app = launch("asked")
        isAsked(app, "asked")
        app.buttons["owner-key-later"].tap()
        isGone(app.buttons["owner-key-later"], "put off")
        let warning = NSPredicate(format: "label CONTAINS 'Still stored here: the owner key of @spike-alice, or the one before it.'")
        // by its title: the side menu is an alert too, for the test
        func warns(_ place: String, _ title: String = "Are you sure you want to logout?") {
            let alert = app.alerts[title]
            XCTAssertTrue(alert.waitForExistence(timeout: 5), place)
            XCTAssertTrue(alert.staticTexts.containing(warning).firstMatch.exists, "\(place) says it")
            alert.buttons["Cancel"].firstMatch.tap()
            isGone(alert, place)
            isAsked(app, "asked again after \(place)")
            app.buttons["owner-key-later"].tap()
            isGone(app.buttons["owner-key-later"], "put off")
        }
        func open(_ button: String) {
            XCTAssertTrue(app.buttons[button].waitForExistence(timeout: 5), button)
            app.buttons[button].tap()
        }
        open("account-menu")
        open("menu-logout")
        warns("the menu")
        open("drawer-accounts")
        open("logout-spike-alice")
        warns("one account")
        // the accounts sheet made way for the question
        open("account-menu")
        open("drawer-accounts")
        open("account-logout-all")
        warns("all accounts", "Log out of every account on this device?")
        app.terminate()

        app.launchArguments += ["-openScreen", "settings"]
        app.launch()
        isAsked(app, "asked again")
        app.buttons["owner-key-later"].tap()
        isGone(app.buttons["owner-key-later"], "put off")
        let row = app.buttons["menu-delete-account"]
        for _ in 0..<8 where !row.exists { app.swipeUp(velocity: .slow) }
        row.tap()
        warns("delete account", "Confirm Delete")
    }
}
