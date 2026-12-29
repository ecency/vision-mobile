import XCTest

/// Login and accounts against the fake transport and the offline auth services (`-fakeData YES`): throwaway
/// accounts, no network, nothing broadcast.
final class LoginUITests: XCTestCase {
    private let password = "P5UiTestThrowawayPasswordNotReal"

    private func launch(_ extra: [String] = []) -> XCUIApplication {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments += ["-fakeData", "YES"] + extra
        app.launch()
        return app
    }

    func testLoginFormValidatesShowsRnErrorsAndSignsIn() {
        let app = launch(["-openScreen", "login"])
        let user = app.textFields["login-username"]
        XCTAssertTrue(user.waitForExistence(timeout: 15))
        XCTAssertFalse(app.buttons["login-submit"].isEnabled)
        user.focusAndType("spike-alice")
        let key = app.secureTextFields["login-key"]
        key.focusAndType("wrong password")
        app.buttons["login-submit"].tap()
        let alert = app.alerts["Login Failed"]
        XCTAssertTrue(alert.waitForExistence(timeout: 10))
        XCTAssertTrue(alert.staticTexts.containing(NSPredicate(format: "label CONTAINS 'Invalid credentials'")).firstMatch.exists)
        alert.buttons["OK"].tap()

        key.tap(); key.press(forDuration: 1.0)
        if app.menuItems["Select All"].waitForExistence(timeout: 2) { app.menuItems["Select All"].tap() }
        key.focusAndType(XCUIKeyboardKey.delete.rawValue)
        key.focusAndType(password)
        app.buttons["login-submit"].tap()
        XCTAssertTrue(app.buttons["Account @spike-alice"].waitForExistence(timeout: 15) || app.otherElements["account-menu"].waitForExistence(timeout: 5))
        XCTAssertFalse(app.textFields["login-username"].exists)
    }

    func testHiveAuthShowsAQrCode() {
        let app = launch(["-openScreen", "login"])
        XCTAssertTrue(app.buttons["login-hiveauth"].waitForExistence(timeout: 15))
        app.buttons["login-hiveauth"].tap()
        let user = app.textFields["hiveauth-username"]
        XCTAssertTrue(user.waitForExistence(timeout: 5))
        user.focusAndType("spike-alice")
        app.buttons["hiveauth-start"].tap()
        XCTAssertTrue(app.images["hiveauth-qr"].waitForExistence(timeout: 10))
        XCTAssertTrue(app.buttons["hiveauth-open-wallet"].exists)
        app.buttons["hiveauth-cancel"].tap()
    }

    func testAccountSwitcherAndLogoutConfirm() {
        let app = launch(["-seedAccounts", "YES"])
        // RN: the accounts sheet from the side menu header
        let menu = app.buttons["account-menu"]
        XCTAssertTrue(menu.waitForExistence(timeout: 15))
        menu.tap()
        XCTAssertTrue(app.buttons["drawer-accounts"].waitForExistence(timeout: 5))
        app.buttons["drawer-accounts"].tap()
        XCTAssertTrue(app.otherElements["account-spike-alice"].waitForExistence(timeout: 15) || app.cells.containing(.staticText, identifier: "@spike-alice").firstMatch.waitForExistence(timeout: 5))
        XCTAssertEqual(app.images.matching(identifier: "current-mark").count, 1)
        app.buttons["logout-spike-bob"].tap()
        XCTAssertTrue(app.alerts["Are you sure you want to logout?"].waitForExistence(timeout: 5))
        app.alerts.firstMatch.buttons["logout-cancel"].firstMatch.tap()
        XCTAssertTrue(app.staticTexts["@spike-bob"].exists)
        app.buttons["logout-spike-bob"].tap()
        app.alerts.firstMatch.buttons["logout-confirm"].firstMatch.tap()
        let gone = NSPredicate(format: "exists == false")
        expectation(for: gone, evaluatedWith: app.staticTexts["@spike-bob"])
        waitForExpectations(timeout: 10)
        XCTAssertTrue(app.staticTexts["@spike-alice"].exists)
    }

    func testAuthUpgradeSheetChecksTheKey() {
        let app = launch(["-seedAccounts", "YES", "-demoSigning", "upgrade"])
        let key = app.secureTextFields["upgrade-key"]
        XCTAssertTrue(key.waitForExistence(timeout: 15))
        XCTAssertTrue(app.staticTexts["Authorization Required"].exists)
        key.focusAndType("5KnotTheActiveKey")
        // the card rides up with the keyboard, which iOS 27 brings in after the first keys (#3620)
        app.waitForKeyboardToSettle()
        app.buttons["upgrade-sign"].tap()
        XCTAssertTrue(app.staticTexts["upgrade-error"].waitForExistence(timeout: 10))
        app.buttons["upgrade-cancel"].tap()
        XCTAssertFalse(app.secureTextFields["upgrade-key"].waitForExistence(timeout: 2))
    }

    func testSignLinksAskFirstAndOwnerOperationsAreRefused() {
        // vote as the current account
        let vote = "hive://sign/op/" + b64u(#"["vote",{"voter":"__signer","author":"spike-bob","permlink":"p","weight":10000}]"#)
        let app = launch(["-seedAccounts", "YES", "-openLink", vote])
        XCTAssertTrue(app.buttons["link-approve"].waitForExistence(timeout: 15))
        XCTAssertEqual(app.staticTexts["sign-authority"].label, "POSTING")
        app.buttons["link-cancel"].tap()
        app.terminate()

        let owner = "hive://sign/op/" + b64u(#"["change_recovery_account",{"account_to_recover":"spike-alice","new_recovery_account":"spike-bob","extensions":[]}]"#)
        let app2 = launch(["-seedAccounts", "YES", "-openLink", owner])
        XCTAssertTrue(app2.staticTexts["link-refused"].waitForExistence(timeout: 15))
        XCTAssertFalse(app2.buttons["link-approve"].exists)
    }

    /// #3641: Waves's sign-in request, as iOS hands it over from Waves (`-openLinkFrom` stands in for sourceApplication).
    private let wavesGrant = "ecency://auth-request?client_id=ecency.app&redirect_uri=https%3A%2F%2Fecency.com%2Fwaves-signin"
        + "&code_challenge=E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM&code_challenge_method=S256&request_id=w1"

    /// #3641: the consent names Waves (from the app's list) and the account, the reader can pick the other account,
    /// and only Approve answers. The demo accounts have not given ecency.app posting authority, so Approve asks for it
    /// first; Grant sends the code to Waves's universal link only: with no Waves here nothing opens (never Safari), the
    /// app stays in front and says so.
    func testAWavesSignInNamesWavesAndAnswersOnlyAfterApprove() {
        let app = launch(["-seedAccounts", "YES", "-seedActive", "YES", "-openLink", wavesGrant, "-openLinkFrom", "com.ecency.waves"])
        let message = app.staticTexts["grant-message"]
        XCTAssertTrue(message.waitForExistence(timeout: 15), app.debugDescription)
        XCTAssertTrue(message.label.contains("Waves") && message.label.contains("@spike-alice"), message.label)
        let bob = app.buttons["grant-account-spike-bob"]
        XCTAssertTrue(bob.exists)
        bob.tap()
        XCTAssertTrue(app.staticTexts["grant-message"].label.contains("@spike-bob"))
        XCTAssertTrue(bob.isSelected)
        sleep(1)
        XCTAssertEqual(app.state, .runningForeground, "nothing answers before Approve")
        app.buttons["link-approve"].tapOnceEnabled()
        let authority = app.staticTexts["grant-authority"]
        XCTAssertTrue(authority.waitForExistence(timeout: 15), app.debugDescription)
        XCTAssertTrue(authority.label.contains("Waves") && authority.label.contains("@spike-bob"), authority.label)
        app.buttons["link-approve"].tapOnceEnabled()
        let toast = app.staticTexts["toast"]
        XCTAssertTrue(toast.waitForExistence(timeout: 15), app.debugDescription)
        XCTAssertEqual(toast.label, "No app can open this link.")
        XCTAssertEqual(app.state, .runningForeground, "the code never went to the browser")
    }

    /// #3641: the same request from another app, or with no app named, is refused before any question.
    func testASignInRequestNotFromWavesIsRefused() {
        for sender in [["-openLinkFrom", "com.example.other"], []] {
            let app = launch(["-seedAccounts", "YES", "-openLink", wavesGrant] + sender)
            XCTAssertTrue(app.staticTexts["link-refused"].waitForExistence(timeout: 15), "\(sender): \(app.debugDescription)")
            XCTAssertFalse(app.staticTexts["grant-message"].exists)
            XCTAssertFalse(app.buttons["link-approve"].exists)
            app.terminate()
        }
    }

    // MARK: #3819: the "1-Click login" link of the account e-mail, and the website's "Open in the Ecency app"

    /// Starts the app with the e-mail's link, as the system does for a tap in a mail app. Its code was signed just now;
    /// the demo endpoint exchanges any readable code for its author.
    private func startWithTheEmailLink(_ extra: [String] = []) -> XCUIApplication {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments += ["-fakeData", "YES"] + extra
        let code = #"{"signed_message":{"type":"code","app":"ecency.app"},"authors":["spike-alice"],"timestamp":\#(Int(Date().timeIntervalSince1970)),"signatures":["00"]}"#
        app.open(URL(string: "https://ecency.com/auth/app?username=spike-alice&code=" + b64u(code))!)
        return app
    }

    /// "Open in the Ecency app" in the phone's browser, with the tokens as the website's URLSearchParams writes them.
    private func openTheWebsitesLink() {
        XCUIDevice.shared.system.open(URL(string: "ecency://auth-transfer?username=spike-alice&accessToken=a%2Bb%2Fc%3D%3D&refreshToken=refresh-spike-alice&expiresIn=604800")!)
        // iOS may ask "Open in ...?" first
        let open = XCUIApplication(bundleIdentifier: "com.apple.springboard").buttons["Open"]
        if open.waitForExistence(timeout: 3) { open.tap() }
    }

    /// Nobody is signed in until Approve.
    private func approveSignsIn(_ app: XCUIApplication, question: String) {
        XCTAssertTrue(app.staticTexts[question].waitForExistence(timeout: 20), app.debugDescription)
        let menu = app.buttons["account-menu"]
        if menu.exists { XCTAssertFalse(menu.label.contains("@"), menu.label) }
        app.buttons["link-approve"].tapOnceEnabled()
        expectation(for: NSPredicate(format: "label == 'Account @spike-alice'"), evaluatedWith: menu)
        waitForExpectations(timeout: 15)
        XCTAssertFalse(app.staticTexts[question].exists)
    }

    func testTheEmailLinkStartsTheAppWithItsQuestionAndSignsIn() {
        let app = startWithTheEmailLink()
        XCTAssertTrue(app.staticTexts["Easy Login @spike-alice"].waitForExistence(timeout: 20), app.debugDescription)
        approveSignsIn(app, question: "code-login")
    }

    /// Over an account that is here, the question says what becomes of its sign-in.
    func testTheEmailLinkSaysWhatBecomesOfTheSignInThatIsHere() {
        let app = startWithTheEmailLink(["-seedAccounts", "YES"])
        let question = app.staticTexts["code-login"]
        XCTAssertTrue(question.waitForExistence(timeout: 20), app.debugDescription)
        XCTAssertTrue(question.label.hasSuffix("Its stored keys stay; only its session is renewed."), question.label)
        app.buttons["link-cancel"].tap()
    }

    /// The first launch: nothing asks before the terms, then the link does.
    func testTheEmailLinkAsksOnceTheTermsAreAccepted() {
        let app = startWithTheEmailLink(["-showWelcome", "YES"])
        let start = app.buttons["welcome-start"]
        XCTAssertTrue(start.waitForExistence(timeout: 15))
        XCTAssertTrue(app.images["welcome-launch"].waitForNonExistence(timeout: 8))
        XCTAssertFalse(app.staticTexts["code-login"].exists)
        app.buttons["welcome-terms"].tap()
        start.tap()
        approveSignsIn(app, question: "code-login")
    }

    /// No answer from the server: the same question again, with the reason.
    func testASignInLinkWithoutAnAnswerIsAskedAgainWithTheReason() {
        let app = launch(["-openLink", "ecency://auth-transfer?username=spike-alice&accessToken=a&refreshToken=offline-spike-alice&expiresIn=604800"])
        let question = app.staticTexts["auth-transfer"]
        let reason = app.staticTexts["link-error"]
        XCTAssertTrue(question.waitForExistence(timeout: 15), app.debugDescription)
        XCTAssertFalse(reason.exists)
        app.buttons["link-approve"].tapOnceEnabled()
        XCTAssertTrue(reason.waitForExistence(timeout: 15), app.debugDescription)
        XCTAssertFalse(reason.label.isEmpty)
        XCTAssertTrue(question.exists)
        app.buttons["link-cancel"].tap()
        XCTAssertTrue(question.waitForNonExistence(timeout: 5))
    }

    /// The website's button while the login sheet is open and its keyboard up: the keyboard makes room for the question, and the sheet closes after the sign-in.
    func testTheWebsitesButtonAsksOverTheLoginSheetWhichClosesAfterTheSignIn() {
        let app = launch(["-openScreen", "login"])
        let user = app.textFields["login-username"]
        XCTAssertTrue(user.waitForExistence(timeout: 15))
        user.focusAndType("spike")
        openTheWebsitesLink()
        let approve = app.buttons["link-approve"]
        XCTAssertTrue(approve.waitForExistence(timeout: 15), app.debugDescription)
        XCTAssertTrue(app.keyboards.firstMatch.waitForNonExistence(timeout: 10), "the login sheet's keyboard covers no button of the question")
        approveSignsIn(app, question: "auth-transfer")
        XCTAssertFalse(user.exists)
    }

    /// The same while a wallet is asked on a sheet over the login sheet: both close.
    func testTheWebsitesButtonClosesTheHiveAuthSheetToo() {
        let app = launch(["-openScreen", "hiveauth"])
        XCTAssertTrue(app.buttons["hiveauth-open-wallet"].waitForExistence(timeout: 15), app.debugDescription)
        openTheWebsitesLink()
        approveSignsIn(app, question: "auth-transfer")
        XCTAssertTrue(app.buttons["hiveauth-cancel"].waitForNonExistence(timeout: 5))
        XCTAssertFalse(app.textFields["login-username"].exists)
    }

    func testALongMemoCannotPushTheRecipientAndAmountOutOfView() {
        let memo = String(repeating: #"\n"#, count: 500) + String(repeating: "x", count: 1500)
        let link = "hive://sign/op/" + b64u(#"["transfer",{"memo":""# + memo + #"","from":"__signer","to":"spike-mallory","amount":"1000.000 HIVE"}]"#)
        let app = launch(["-seedAccounts", "YES", "-seedActive", "YES", "-openLink", link])
        XCTAssertTrue(app.buttons["link-approve"].waitForExistence(timeout: 15))
        for name in ["to", "amount"] {
            let field = app.descendants(matching: .any)["sign-field-\(name)"].firstMatch
            XCTAssertTrue(field.waitForExistence(timeout: 5), name)
            XCTAssertTrue(field.isHittable, "\(name) is on screen without scrolling")
        }
        app.buttons["link-cancel"].tap()
    }

    func testWelcomeNeedsTheTerms() {
        let app = launch(["-showWelcome", "YES"])
        let start = app.buttons["welcome-start"]
        XCTAssertTrue(start.waitForExistence(timeout: 15))
        XCTAssertFalse(start.isEnabled)
        // RN's launch animation covers the screen first (WelcomeUITests)
        XCTAssertTrue(app.images["welcome-launch"].waitForNonExistence(timeout: 8))
        app.buttons["welcome-terms"].tap()
        XCTAssertTrue(start.isEnabled)
        start.tap()
        XCTAssertFalse(start.waitForExistence(timeout: 2))
    }

    private func b64u(_ s: String) -> String {
        Data(s.utf8).base64EncodedString().replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: ".")
    }

    func testDrawerLogoutSwitchesToTheNextAccount() {
        let app = launch(["-seedAccounts", "YES"])
        let menu = app.buttons["account-menu"]
        XCTAssertTrue(menu.waitForExistence(timeout: 15))
        XCTAssertEqual(menu.label, "Account @spike-alice")
        menu.tap()
        let logout = app.buttons["menu-logout"]
        XCTAssertTrue(logout.waitForExistence(timeout: 5))
        logout.tap()
        XCTAssertTrue(app.alerts["Are you sure you want to logout?"].waitForExistence(timeout: 5))
        app.alerts.firstMatch.buttons["logout-confirm"].firstMatch.tap()
        let next = NSPredicate(format: "label == 'Account @spike-bob'")
        expectation(for: next, evaluatedWith: menu)
        waitForExpectations(timeout: 10)
    }

    func testManageAuthoritiesFromSettings() {
        let app = launch(["-seedAccounts", "YES"])
        let menu = app.buttons["account-menu"]
        XCTAssertTrue(menu.waitForExistence(timeout: 15))
        menu.tap()
        app.buttons["menu-settings"].tap()
        let keys = app.buttons["menu-backup-keys"]
        // RN keeps it near the end of Settings: scroll to it
        XCTAssertTrue(app.buttons["settings-currency"].waitForExistence(timeout: 5))
        for _ in 0..<15 where !(keys.exists && keys.isHittable) { app.swipeUp() }
        XCTAssertTrue(keys.waitForExistence(timeout: 5))
        keys.tap()
        XCTAssertTrue(app.navigationBars["Manage Authorities"].waitForExistence(timeout: 5))
        XCTAssertTrue(app.alerts.firstMatch.waitForExistence(timeout: 5), "with the lock off it asks to set a PIN first")
    }
}
