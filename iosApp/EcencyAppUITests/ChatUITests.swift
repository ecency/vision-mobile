import XCTest

/// RN chats on iOS against the offline demo chat (DemoChat): the list, a conversation, sending, reactions, the DM
/// notice and the Chat Privacy setting. Nothing reaches a server.
final class ChatUITests: XCTestCase {
    private func launch(_ extra: [String]) -> XCUIApplication {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments += ["-fakeData", "YES", "-seedAccounts", "YES"] + extra
        app.launch()
        return app
    }

    private func element(_ app: XCUIApplication, _ id: String) -> XCUIElement {
        app.descendants(matching: .any)[id].firstMatch
    }

    private func any(_ app: XCUIApplication, prefix: String) -> XCUIElement {
        app.descendants(matching: .any).matching(NSPredicate(format: "identifier BEGINSWITH %@", prefix)).firstMatch
    }

    func testTheListShowsTheDemoChannelsInRnOrder() {
        let app = launch(["-startTab", "CHATS"])
        XCTAssertTrue(element(app, "chat-row-ch-photo").waitForExistence(timeout: 20))
        for id in ["ch-group", "ch-dm-alice", "ch-ecency", "offtopicdemochannel0000001"] {
            XCTAssertTrue(element(app, "chat-row-\(id)").exists, id)
        }
        XCTAssertTrue(app.staticTexts["Book club"].exists)
        XCTAssertTrue(app.staticTexts["Photography"].exists)
        XCTAssertTrue(element(app, "chat-unread-ch-ecency").exists, "the unread badge")
        // connected says nothing: no "Connected" pill, no offline notice
        XCTAssertFalse(app.staticTexts["Connected"].exists)
        XCTAssertFalse(element(app, "chats-offline").exists)
        // the options of a channel
        element(app, "chat-options-ch-ecency").tap()
        XCTAssertTrue(app.buttons["Mark as read"].waitForExistence(timeout: 5))
        XCTAssertTrue(app.buttons["Leave channel"].exists)
        app.buttons["Mark as read"].firstMatch.tap()
        let gone = expectation(for: NSPredicate(format: "exists == false"), evaluatedWith: element(app, "chat-unread-ch-ecency"))
        wait(for: [gone], timeout: 10)
    }

    func testAConversationShowsNoticesTheMarkerSendsAndReacts() {
        let app = launch(["-startTab", "CHATS"])
        let row = element(app, "chat-row-ch-ecency")
        XCTAssertTrue(row.waitForExistence(timeout: 20))
        row.tap()
        XCTAssertTrue(element(app, "chat-thread").waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["chat-title"].waitForExistence(timeout: 10))
        XCTAssertEqual(app.staticTexts["chat-title"].label, "Ecency")
        XCTAssertTrue(element(app, "chat-unread-marker").waitForExistence(timeout: 10), "New messages")
        XCTAssertTrue(app.buttons["2 people joined"].exists || app.staticTexts["2 people joined"].exists)

        let composer = element(app, "chat-composer")
        composer.focusAndType("hello from ios")
        app.buttons["chat-send"].tap()
        // a message is one VoiceOver element: its text is part of the label (README "Accessibility")
        let sent = app.descendants(matching: .any).matching(NSPredicate(format: "label CONTAINS %@", "hello from ios")).firstMatch
        XCTAssertTrue(sent.waitForExistence(timeout: 10), "the sent message shows")

        // the options sheet of a message: a quick reaction
        let mine = any(app, prefix: "chat-message-actions-")
        XCTAssertTrue(mine.waitForExistence(timeout: 5))
        mine.tap()
        XCTAssertTrue(element(app, "chat-options-sheet").waitForExistence(timeout: 5))
        XCTAssertTrue(app.buttons["chat-option-EDIT"].exists)
        // RN's four, then a wave and a party; More (every emoji) at the row's end
        XCTAssertTrue(app.buttons["chat-quick-wave"].exists && app.buttons["chat-quick-tada"].exists)
        let more = app.buttons["chat-quick-more"]
        XCTAssertTrue(more.exists)
        XCTAssertGreaterThanOrEqual(more.frame.minX, app.buttons["chat-quick-tada"].frame.maxX, "More after the reactions")
        let mineRow = String(mine.identifier.dropFirst("chat-message-actions-".count))
        app.buttons["chat-quick-+1"].tap()
        // the reaction on the message just reacted to (other messages may carry reactions of their own)
        let pill = any(app, prefix: "chat-reaction-\(mineRow)-")
        XCTAssertTrue(pill.waitForExistence(timeout: 10), "the reaction shows under the message")
        // the pill sits right under its message (tester report: too far from it). Measured from the bottom of the
        // options button's touch area on this own message, which ends 4 points under the bubble's last row, where the
        // pill's 44 point touch area starts: half that area, 22 points; without the reactions row's 8 point lift 30
        let lastRow = mine.frame.maxY
        XCTAssertGreaterThan(lastRow, 0)
        XCTAssertLessThan(pill.frame.midY - lastRow, 26, "the pill sits right under its message")
        // an own message's reaction sits on its side, under the bubble's trailing edge (tester report: on the left)
        XCTAssertGreaterThan(pill.frame.midX, app.windows.firstMatch.frame.midX, "the own message's reaction on the trailing side")
    }

    /// #3710: a moderator of the channel's community is offered @all; a member is told it is for moderators.
    func testChannelWideMentionsForModeratorsAndANoticeForMembers() {
        let app = launch(["-startTab", "CHATS", "-demoChat", "moderator"])
        let row = element(app, "chat-row-ch-ecency")
        XCTAssertTrue(row.waitForExistence(timeout: 20))
        row.tap()
        XCTAssertTrue(element(app, "chat-unread-marker").waitForExistence(timeout: 10), "the first page is in")
        element(app, "chat-composer").focusAndType("hi @al")
        let all = element(app, "chat-wide-mention-all")
        XCTAssertTrue(all.waitForExistence(timeout: 5))
        all.tap()
        XCTAssertTrue(all.waitForNonExistence(timeout: 5))
        XCTAssertEqual(element(app, "chat-composer").value as? String, "hi @all ")
        app.terminate()

        let member = launch(["-startTab", "CHATS"])
        let memberRow = element(member, "chat-row-ch-ecency")
        XCTAssertTrue(memberRow.waitForExistence(timeout: 20))
        memberRow.tap()
        XCTAssertTrue(element(member, "chat-unread-marker").waitForExistence(timeout: 10))
        element(member, "chat-composer").focusAndType("hi @al")
        XCTAssertTrue(element(member, "chat-wide-mentions-limited").waitForExistence(timeout: 5))
        XCTAssertFalse(element(member, "chat-wide-mention-all").exists)
    }

    /// Review of #3714: at the largest text the mention list scrolls inside a bounded panel, as on Android, and
    /// the field stays in reach above the keyboard.
    func testALongMentionListScrollsInABoundedPanel() {
        let app = launch(["-startTab", "CHATS", "-demoChat", "moderator", "-UIPreferredContentSizeCategoryName", "UICTContentSizeCategoryAccessibilityXXXL"])
        let row = element(app, "chat-row-ch-ecency")
        XCTAssertTrue(row.waitForExistence(timeout: 20))
        row.tap()
        XCTAssertTrue(element(app, "chat-unread-marker").waitForExistence(timeout: 10), "the first page is in")
        element(app, "chat-composer").focusAndType("hi @a")
        let panel = element(app, "chat-mentions")
        XCTAssertTrue(panel.waitForExistence(timeout: 5))
        XCTAssertLessThanOrEqual(panel.frame.height, 221, "bounded: \(panel.frame.height)")
        XCTAssertTrue(element(app, "chat-composer").isHittable, "the field stays in reach")
    }

    /// The chat server refuses the sign-in: a notice in the list instead of the floating pill, and no Esie button.
    func testARefusedConnectionShowsTheOfflineNoticeAndNoEsieButton() {
        let app = launch(["-startTab", "CHATS", "-demoChat", "offline"])
        XCTAssertTrue(element(app, "chats-offline").waitForExistence(timeout: 20), "the offline notice")
        XCTAssertTrue(element(app, "chats-offline").label.contains("Preparing your chat session"), "the connecting copy")
        XCTAssertFalse(app.buttons["chats-esie-fab"].exists)
    }

    /// The round Esie button over the list opens her direct message, as "Ask Esie" does.
    func testTheEsieButtonOpensHerConversation() {
        let app = launch(["-startTab", "CHATS"])
        XCTAssertTrue(element(app, "chat-row-ch-ecency").waitForExistence(timeout: 20))
        let fab = app.buttons["chats-esie-fab"]
        XCTAssertTrue(fab.waitForExistence(timeout: 10))
        XCTAssertEqual(fab.label, "Chat with Esie")
        let env = ProcessInfo.processInfo.environment
        if let dir = env["BG_SHOT_DIR"], !dir.isEmpty {
            try? XCUIScreen.main.screenshot().pngRepresentation.write(to: URL(fileURLWithPath: dir).appendingPathComponent("esie-list.png"))
        }
        fab.tap()
        XCTAssertTrue(app.staticTexts["chat-title"].waitForExistence(timeout: 10))
        XCTAssertEqual(app.staticTexts["chat-title"].label, "esie")
    }

    /// #3753: an ecency.com/chats/<channel id> link, through the app's link handler, opens that conversation;
    /// signed out, the login screen comes first.
    func testAChatLinkOpensTheConversation() {
        let link = "https://ecency.com/chats/offtopicdemochannel0000001"
        let app = launch(["-openLink", link])
        let title = app.staticTexts["chat-title"]
        XCTAssertTrue(title.waitForExistence(timeout: 20), "the conversation opens")
        // opened by id alone: the name comes from the channel list once it is read
        let named = expectation(for: NSPredicate(format: "label == %@", "Off topic"), evaluatedWith: title)
        wait(for: [named], timeout: 10)
        XCTAssertTrue(any(app, prefix: "chat-message-").waitForExistence(timeout: 10), "its messages load")
        app.terminate()

        let signedOut = XCUIApplication()
        signedOut.launchArguments += ["-fakeData", "YES", "-openLink", link]
        signedOut.launch()
        XCTAssertTrue(signedOut.textFields["login-username"].waitForExistence(timeout: 20), "the login gate first")
        XCTAssertFalse(signedOut.staticTexts["chat-title"].exists)
        // signed in on that sheet: the conversation the link named opens, not the Chats list
        signIn(signedOut)
        XCTAssertTrue(signedOut.staticTexts["chat-title"].waitForExistence(timeout: 20), "the conversation opens after the sign-in")
        XCTAssertTrue(any(signedOut, prefix: "chat-message-").waitForExistence(timeout: 10), "its messages load")
    }

    /// Opened by its id alone, as a link opens it: the reader is asked, and only their tap joins.
    func testAChannelTheReaderIsNotInAsksBeforeItJoins() {
        let app = launch(["-openScreen", "chat:ch-public"])
        let notice = app.staticTexts["chat-join-notice"]
        XCTAssertTrue(notice.waitForExistence(timeout: 20), "the question")
        XCTAssertEqual(notice.label, "You need to join this channel to view messages.")
        XCTAssertFalse(element(app, "chat-composer").exists, "nothing to write to")
        XCTAssertFalse(app.buttons["chat-members"].exists, "nobody to list")
        app.buttons["chat-join"].tap()
        XCTAssertTrue(any(app, prefix: "chat-message-").waitForExistence(timeout: 10), "its messages load")
        XCTAssertTrue(element(app, "chat-composer").waitForExistence(timeout: 5))
        let named = expectation(for: NSPredicate(format: "label == %@", "Hive Devs"), evaluatedWith: app.staticTexts["chat-title"])
        wait(for: [named], timeout: 10)
        XCTAssertFalse(notice.exists)
    }

    /// The messages stay when they cannot be read again: a line above them says so and offers Retry.
    func testMessagesThatCannotBeReadAgainSaySo() {
        let app = launch(["-openScreen", "chat:ch-dm-alice:D", "-demoChat", "unreadable"])
        XCTAssertTrue(any(app, prefix: "chat-message-").waitForExistence(timeout: 20))
        let line = app.staticTexts["chat-refresh-error"]
        // read again until the chat stops answering (a few seconds after the start); the list is flipped, the newest
        // message at the bottom, so the pull goes up from there
        for _ in 0..<6 where !line.exists {
            let list = element(app, "chat-messages")
            list.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.9)).press(forDuration: 0.1, thenDragTo: list.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.1)))
            _ = line.waitForExistence(timeout: 3)
        }
        XCTAssertTrue(line.exists, "the line above the messages")
        XCTAssertTrue(line.label.contains("Request failed (502)"), line.label)
        XCTAssertTrue(any(app, prefix: "chat-message-").exists, "the messages stay")
        XCTAssertTrue(app.buttons["chat-refresh-error-retry"].isHittable)
    }

    /// A group opened by its id, as a restored one is, that the reader is not in any more: it says so, and nobody joins a group.
    func testAGroupTheReaderIsNotInOffersNothing() {
        let app = launch(["-openScreen", "chat:ch-public:G"])
        let notice = app.staticTexts["chat-join-notice"]
        XCTAssertTrue(notice.waitForExistence(timeout: 20), "it says so")
        XCTAssertEqual(notice.label, "You don't have access to this conversation.")
        for button in ["chat-join", "chat-members", "chat-pinned", "chat-group-options"] { XCTAssertFalse(app.buttons[button].exists, button) }
    }

    /// The same link signed out, its login closed: a sign-in later (the Chats tab's prompt) opens the list only.
    func testAChatLinkWhoseLoginWasClosedOpensNothingLater() {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments += ["-fakeData", "YES", "-openLink", "https://ecency.com/chats/offtopicdemochannel0000001"]
        app.launch()
        XCTAssertTrue(app.buttons["login-cancel"].waitForExistence(timeout: 20))
        app.buttons["login-cancel"].tap()
        let prompt = app.buttons["login-prompt-button"]
        XCTAssertTrue(prompt.waitForExistence(timeout: 10), "the Chats tab asks for a sign-in")
        prompt.tap()
        signIn(app)
        XCTAssertTrue(element(app, "chat-row-ch-ecency").waitForExistence(timeout: 20), "the Chats list")
        XCTAssertFalse(app.staticTexts["chat-title"].exists, "no conversation from the closed login")
    }

    /// The login sheet with the offline auth services (`-fakeData YES`, LoginUITests): a throwaway account.
    private func signIn(_ app: XCUIApplication) {
        let user = app.textFields["login-username"]
        XCTAssertTrue(user.waitForExistence(timeout: 20))
        user.focusAndType("spike-alice")
        app.secureTextFields["login-key"].focusAndType("P5UiTestThrowawayPasswordNotReal")
        app.buttons["login-submit"].tap()
        XCTAssertTrue(user.waitForNonExistence(timeout: 20), "signed in")
    }

    /// The author's name on someone else's message: a long press opens the message options only, a tap the
    /// quick profile only (the long press's release never also taps).
    func testTheAuthorNameLongPressesToOptionsAndTapsToTheProfile() {
        let app = launch(["-startTab", "CHATS"])
        let row = element(app, "chat-row-ch-ecency")
        XCTAssertTrue(row.waitForExistence(timeout: 20))
        row.tap()
        let message = element(app, "chat-message-p3")
        XCTAssertTrue(message.waitForExistence(timeout: 10), app.debugDescription)
        // on screen before touching it (the thread may open at the unread marker further down)
        let list = element(app, "chat-messages")
        for _ in 0..<5 where !message.isHittable { list.swipeDown() }
        XCTAssertTrue(message.isHittable, "the message is on screen")
        // the name sits at the bubble's top left, after the 32 pt avatar and its 8 pt gap, inside 12 by 8 of padding
        let name = message.coordinate(withNormalizedOffset: .zero).withOffset(CGVector(dx: 32 + 8 + 12 + 6, dy: 4 + 8 + 6))
        name.press(forDuration: 0.8)
        XCTAssertTrue(element(app, "chat-options-sheet").waitForExistence(timeout: 5), "long press: the options")
        XCTAssertFalse(element(app, "quick-profile").exists, "and no profile")
        // swiped on the sheet itself: a member's sheet (no Pin, no Remove) does not reach the screen's middle
        element(app, "chat-options-sheet").swipeDown(velocity: .fast)
        XCTAssertTrue(element(app, "chat-options-sheet").waitForNonExistence(timeout: 5))
        sleep(1)
        name.tap()
        XCTAssertTrue(element(app, "quick-profile").waitForExistence(timeout: 10), "tap: the profile " + app.debugDescription)
        XCTAssertFalse(element(app, "chat-options-sheet").exists, "and no options")
    }

    /// #3602 and #3603: "Ask Esie" in the side menu opens her conversation; the header, her messages and her list row
    /// carry the official badge, read as "Official Ecency account"; other conversations do not.
    func testAskEsieOpensHerConversationMarkedOfficial() {
        let app = launch([])
        let menu = app.buttons["account-menu"]
        XCTAssertTrue(menu.waitForExistence(timeout: 20))
        menu.tap()
        let ask = app.buttons["menu-ask_esie"]
        XCTAssertTrue(ask.waitForExistence(timeout: 5))
        XCTAssertEqual(ask.label, "Ask Esie")
        ask.tap()
        XCTAssertTrue(element(app, "chat-title").waitForExistence(timeout: 20))
        XCTAssertEqual(element(app, "chat-title").label, "esie")
        let badge = element(app, "official-badge")
        XCTAssertTrue(badge.waitForExistence(timeout: 10))
        XCTAssertEqual(badge.label, "Official Ecency account")
        let message = any(app, prefix: "chat-message-")
        XCTAssertTrue(message.waitForExistence(timeout: 10))
        let bubble = app.descendants(matching: .any).matching(NSPredicate(format: "label BEGINSWITH %@", "esie, Official Ecency account, ")).firstMatch
        XCTAssertTrue(bubble.waitForExistence(timeout: 5), "her message says the badge")
        element(app, "chat-back").tap()
        app.buttons["tab-chats"].firstMatch.tap()
        let row = element(app, "chat-row-ch-dm-esie")
        XCTAssertTrue(row.waitForExistence(timeout: 20))
        let official = NSPredicate(format: "label CONTAINS %@", "Official Ecency account")
        XCTAssertGreaterThan(row.descendants(matching: .any).matching(official).count, 0, "her row says the badge")
        let alice = element(app, "chat-row-ch-dm-alice")
        XCTAssertTrue(alice.exists)
        XCTAssertEqual(alice.descendants(matching: .any).matching(official).count, 0)
    }

    private func message(_ app: XCUIApplication, containing text: String) -> XCUIElement {
        app.descendants(matching: .any).matching(NSPredicate(format: "label CONTAINS %@", text)).firstMatch
    }

    /// A long public channel (-demoChatHistory: 60 older messages) opens where its unread messages start, as RN does,
    /// without paging back on its own; scrolling up loads the older pages above, down to "No more messages".
    func testALongChannelOpensAtItsUnreadMessagesAndPagesBackOnScroll() {
        let app = launch(["-startTab", "CHATS", "-demoChatHistory", "60"])
        let row = element(app, "chat-row-ch-ecency")
        XCTAssertTrue(row.waitForExistence(timeout: 20))
        row.tap()
        let marker = element(app, "chat-unread-marker")
        XCTAssertTrue(marker.waitForExistence(timeout: 10))
        sleep(2)
        XCTAssertTrue(marker.isHittable, "the first unread message is on screen without scrolling")
        XCTAssertTrue(message(app, containing: "Yes, works well for me").isHittable, "the first unread message")
        XCTAssertFalse(message(app, containing: "Older message 1:").exists, "the oldest page waits for a scroll up")
        let list = element(app, "chat-messages")
        for _ in 0..<30 where !element(app, "chat-no-more").exists { list.swipeDown(velocity: .fast) }
        XCTAssertTrue(element(app, "chat-no-more").exists, "the older pages loaded above")
        XCTAssertTrue(message(app, containing: "Older message 1:").exists)
    }

    /// A direct message with a long history opens at its newest message, and a message of many lines shows whole.
    func testADirectMessageOpensAtItsNewestMessageAndShowsLongOnesWhole() {
        // the large text size the owner's device showed it at
        let app = launch(["-demoChatHistory", "60", "-openScreen", "chat:ch-dm-alice:D", "-UIPreferredContentSizeCategoryName", "UICTContentSizeCategoryL"])
        let newest = message(app, containing: "Do you have a minute?")
        XCTAssertTrue(newest.waitForExistence(timeout: 20))
        sleep(2)
        XCTAssertTrue(newest.isHittable, "the newest message is on screen without scrolling")
        XCTAssertLessThanOrEqual(newest.frame.maxY, element(app, "chat-messages").frame.maxY + 1)
        XCTAssertFalse(message(app, containing: "Older message 1:").exists, "the oldest page waits for a scroll up")
        // a reply from someone else: the author, a two line quote and a body of about ten lines (cut after about four
        // lines on a device, owner report); then the message it quotes, about thirteen lines
        let list = element(app, "chat-messages")
        let reply = message(app, containing: "the final words of the long reply")
        for _ in 0..<4 where !reply.isHittable { list.swipeDown() }
        XCTAssertTrue(reply.isHittable)
        XCTAssertGreaterThan(reply.frame.height, 240, "the long reply shows whole under its quote")
        // cut, the body gave its height to the quote above it: the quote's bar ran down past the quote's two lines
        XCTAssertLessThan(quoteBarHeight(app, in: reply.frame), 90, "the quote keeps its two lines and the body the rest")
        let long = message(app, containing: "the last line of the long message")
        for _ in 0..<4 where !long.isHittable { list.swipeDown() }
        XCTAssertTrue(long.isHittable)
        XCTAssertGreaterThan(long.frame.height, 200, "the long message shows whole")
    }

    /// A tap on a reply's quote scrolls to the quoted message (an addition to RN, whose quote did nothing).
    func testATapOnAQuoteScrollsToTheQuotedMessage() {
        let app = launch(["-demoChatHistory", "60", "-openScreen", "chat:ch-dm-alice:D"])
        let list = element(app, "chat-messages")
        let reply = message(app, containing: "the final words of the long reply")
        XCTAssertTrue(list.waitForExistence(timeout: 20))
        sleep(2)
        for _ in 0..<6 where !reply.isHittable { list.swipeDown() }
        XCTAssertTrue(reply.isHittable)
        // the reply's top (its quote) near the top of the list: the quoted message above it starts off screen
        let long = message(app, containing: "the last line of the long message")
        let drag = list.frame.minY + 60 - reply.frame.minY
        if abs(drag) > 10 {
            let from = list.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5))
            from.press(forDuration: 0.1, thenDragTo: from.withOffset(CGVector(dx: 0, dy: drag)), withVelocity: .slow, thenHoldForDuration: 0.3)
        }
        XCTAssertTrue(!long.exists || long.frame.minY < list.frame.minY, "the quoted message starts above the list: \(long.frame) list \(list.frame)")
        // the quote: the top of the reply's bubble, under the author's name
        reply.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0)).withOffset(CGVector(dx: 0, dy: 40)).tap()
        sleep(2)
        XCTAssertTrue(long.exists && long.frame.minY >= list.frame.minY - 1 && long.frame.minY < list.frame.maxY, "the quoted message starts in view: \(long.frame) list \(list.frame)")
    }

    /// The tallest run of the quote's accent bar (strong blue) in the first 60 pt of [frame], in points.
    private func quoteBarHeight(_ app: XCUIApplication, in frame: CGRect) -> CGFloat {
        let image = app.screenshot().image
        guard let cg = image.cgImage, let data = cg.dataProvider?.data, let bytes = CFDataGetBytePtr(data) else { return .infinity }
        let scale = CGFloat(cg.width) / image.size.width
        let perPixel = cg.bitsPerPixel / 8
        func blue(_ x: Int, _ y: Int) -> Bool {
            let i = y * cg.bytesPerRow + x * perPixel
            // BGRA or RGBA: the bar is the only pixel run with one channel high and the other two low
            let a = Int(bytes[i]), c = Int(bytes[i + 2])
            let (r, b) = cg.bitmapInfo.contains(.byteOrder32Little) ? (c, a) : (a, c)
            return b > 170 && r < 90 && Int(bytes[i + 1]) < 140
        }
        var best = 0
        let top = Int(frame.minY * scale), bottom = min(Int(frame.maxY * scale), cg.height - 1)
        for x in Int(frame.minX * scale)..<min(Int((frame.minX + 60) * scale), cg.width) {
            var run = 0
            for y in top...bottom {
                run = blue(x, y) ? run + 1 : 0
                best = max(best, run)
            }
        }
        return CGFloat(best) / scale
    }

    func testADirectMessageWarnsUntilClosed() {
        let app = launch(["-startTab", "CHATS"])
        let row = element(app, "chat-row-ch-dm-alice")
        XCTAssertTrue(row.waitForExistence(timeout: 20))
        row.tap()
        let warning = element(app, "dm-warning")
        XCTAssertTrue(warning.waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["New conversation - Stay safe"].exists)
        app.buttons["dm-warning-close"].tap()
        let gone = expectation(for: NSPredicate(format: "exists == false"), evaluatedWith: warning)
        wait(for: [gone], timeout: 5)
    }

    /// Tester report (Android, checked here too): with the keyboard up the composer row sits right on top of it, no
    /// gap. Needs the on screen keyboard (see EditorUITests.requireSoftwareKeyboard).
    func testTheComposerSitsRightOnTopOfTheKeyboard() throws {
        let app = launch(["-openScreen", "chat:ch-group:G"])
        let composer = element(app, "chat-composer")
        XCTAssertTrue(composer.waitForExistence(timeout: 20), app.debugDescription)
        composer.tap()
        let keyboard = app.keyboards.firstMatch
        _ = keyboard.waitForExistence(timeout: 10)
        let window = app.windows.firstMatch.frame
        try XCTSkipUnless(keyboard.exists && keyboard.frame.height > 150 && keyboard.frame.minY < window.maxY - 150, "no on screen keyboard on this simulator: \(keyboard.frame)")
        sleep(1) // the keyboard settles
        let send = app.buttons["chat-send"].frame
        // the predictions bar is above the Keyboard element and part of what the keyboard covers
        let bar = app.otherElements["SystemInputAssistantView"]
        let top = bar.exists && bar.frame.height > 0 ? min(bar.frame.minY, keyboard.frame.minY) : keyboard.frame.minY
        // the row's bottom padding is 8 points
        XCTAssertLessThanOrEqual(send.maxY, top + 1, "above the keyboard: send \(send), keyboard top \(top)")
        XCTAssertGreaterThanOrEqual(send.maxY, top - 16, "right on top of the keyboard: send \(send), keyboard top \(top)")
    }

    func testWithAReplyQuoteTheFieldAndSendStayAboveTheKeyboard() throws {
        // the tester's screenshot: replying to a long message, the quote showed above the keyboard and the field under
        // it, so the typed words were hidden until a few new lines grew the field into view
        // opened from the Chats tab, as the tester did (the tab bar hides under the conversation)
        let app = launch(["-startTab", "CHATS", "-demoChatHistory", "3"])
        let row = element(app, "chat-row-ch-ecency")
        XCTAssertTrue(row.waitForExistence(timeout: 20))
        row.tap()
        // the original by its author and body: the reply under it quotes the same text in its label
        let msg = app.descendants(matching: .any).matching(NSPredicate(format: "label BEGINSWITH %@", "spike-carol, A long synthetic message")).firstMatch
        XCTAssertTrue(msg.waitForExistence(timeout: 20))
        msg.press(forDuration: 0.8)
        XCTAssertTrue(app.buttons["chat-option-REPLY"].waitForExistence(timeout: 5))
        app.buttons["chat-option-REPLY"].tap()
        XCTAssertTrue(app.buttons["chat-cancel-reply"].waitForExistence(timeout: 5))
        let composer = element(app, "chat-composer")
        composer.focus()
        let keyboard = app.keyboards.firstMatch
        _ = keyboard.waitForExistence(timeout: 10)
        let window = app.windows.firstMatch.frame
        try XCTSkipUnless(keyboard.exists && keyboard.frame.height > 150 && keyboard.frame.minY < window.maxY - 150, "no on screen keyboard on this simulator: \(keyboard.frame)")
        composer.typeText("hello")
        sleep(1) // the keyboard settles
        let bar = app.otherElements["SystemInputAssistantView"]
        let top = bar.exists && bar.frame.height > 0 ? min(bar.frame.minY, keyboard.frame.minY) : keyboard.frame.minY
        XCTAssertLessThanOrEqual(composer.frame.maxY, top + 1, "the field above the keyboard: field \(composer.frame), keyboard top \(top)")
        XCTAssertLessThanOrEqual(app.buttons["chat-send"].frame.maxY, top + 1, "send above the keyboard: \(app.buttons["chat-send"].frame), keyboard top \(top)")
    }

    func testReplyingWithTheKeyboardAlreadyUpKeepsTheFieldAboveIt() throws {
        // the field focused first, then Reply from the message menu: the keyboard comes back as the menu closes
        let app = launch(["-startTab", "CHATS", "-demoChatHistory", "3"])
        let row = element(app, "chat-row-ch-ecency")
        XCTAssertTrue(row.waitForExistence(timeout: 20))
        row.tap()
        let composer = element(app, "chat-composer")
        XCTAssertTrue(composer.waitForExistence(timeout: 20))
        composer.focus()
        let keyboard = app.keyboards.firstMatch
        _ = keyboard.waitForExistence(timeout: 10)
        let window = app.windows.firstMatch.frame
        try XCTSkipUnless(keyboard.exists && keyboard.frame.height > 150 && keyboard.frame.minY < window.maxY - 150, "no on screen keyboard on this simulator: \(keyboard.frame)")
        let msg = app.descendants(matching: .any).matching(NSPredicate(format: "label BEGINSWITH %@", "spike-carol, A long synthetic message")).firstMatch
        // the keyboard took the lower half: scroll back up to the long message, as a person would
        let list = element(app, "chat-messages")
        for _ in 0..<6 where !(msg.exists && msg.isHittable) { list.swipeDown() }
        XCTAssertTrue(msg.waitForExistence(timeout: 5))
        msg.press(forDuration: 0.8)
        XCTAssertTrue(app.buttons["chat-option-REPLY"].waitForExistence(timeout: 5))
        app.buttons["chat-option-REPLY"].tap()
        XCTAssertTrue(app.buttons["chat-cancel-reply"].waitForExistence(timeout: 5))
        composer.focus()
        composer.typeText("hello")
        sleep(1) // the keyboard settles
        let bar = app.otherElements["SystemInputAssistantView"]
        let top = bar.exists && bar.frame.height > 0 ? min(bar.frame.minY, keyboard.frame.minY) : keyboard.frame.minY
        XCTAssertLessThanOrEqual(composer.frame.maxY, top + 1, "the field above the keyboard: field \(composer.frame), keyboard top \(top)")
        XCTAssertLessThanOrEqual(app.buttons["chat-send"].frame.maxY, top + 1, "send above the keyboard: \(app.buttons["chat-send"].frame), keyboard top \(top)")
    }

    func testTheFieldFollowsTheKeyboardWhenItChangesHeight() throws {
        // a globe or emoji switch while typing changes the keyboard's height without hiding it (founder's report:
        // the typed words sat under the keyboard after replying, until new lines grew the field into view)
        let app = launch(["-startTab", "CHATS", "-demoChatHistory", "3"])
        let row = element(app, "chat-row-ch-ecency")
        XCTAssertTrue(row.waitForExistence(timeout: 20))
        row.tap()
        let msg = app.descendants(matching: .any).matching(NSPredicate(format: "label BEGINSWITH %@", "spike-carol, A long synthetic message")).firstMatch
        XCTAssertTrue(msg.waitForExistence(timeout: 20))
        msg.press(forDuration: 0.8)
        XCTAssertTrue(app.buttons["chat-option-REPLY"].waitForExistence(timeout: 5))
        app.buttons["chat-option-REPLY"].tap()
        let composer = element(app, "chat-composer")
        composer.focus()
        let keyboard = app.keyboards.firstMatch
        _ = keyboard.waitForExistence(timeout: 10)
        let window = app.windows.firstMatch.frame
        try XCTSkipUnless(keyboard.exists && keyboard.frame.height > 150 && keyboard.frame.minY < window.maxY - 150, "no on screen keyboard on this simulator: \(keyboard.frame)")
        composer.typeText("hello")
        func assertAbove(_ when: String) {
            sleep(1) // the keyboard settles
            let bar = app.otherElements["SystemInputAssistantView"]
            let top = bar.exists && bar.frame.height > 0 ? min(bar.frame.minY, keyboard.frame.minY) : keyboard.frame.minY
            XCTAssertLessThanOrEqual(composer.frame.maxY, top + 1, "\(when): field \(composer.frame), keyboard \(keyboard.frame), bar \(bar.frame)")
        }
        assertAbove("letters")
        // on Face ID phones the globe and emoji keys sit in the strip under the keys, outside the keyboard element
        // the emoji keyboard: taller than the letters (a globe key may land on a keyboard of the same height)
        let emojiKey = app.descendants(matching: .any).matching(NSPredicate(format: "label ==[c] %@", "Emoji")).firstMatch
        try XCTSkipUnless(emojiKey.exists, "no emoji key: \(app.keys.allElementsBoundByIndex.prefix(40).map(\.label))")
        let before = keyboard.frame
        emojiKey.tap()
        let changed = NSPredicate { _, _ in keyboard.frame.height != before.height }
        XCTAssertEqual(XCTWaiter().wait(for: [XCTNSPredicateExpectation(predicate: changed, object: nil)], timeout: 5), .completed, "the keyboard changed height: \(before) -> \(keyboard.frame)")
        assertAbove("on the emoji keyboard (letters were \(before))")
        let back = app.descendants(matching: .any).matching(NSPredicate(format: "label ==[c] %@", "ABC")).firstMatch
        if back.exists {
            back.tap()
            let restored = NSPredicate { _, _ in keyboard.frame.height == before.height }
            XCTAssertEqual(XCTWaiter().wait(for: [XCTNSPredicateExpectation(predicate: restored, object: nil)], timeout: 5), .completed, "back to the letters: \(keyboard.frame)")
            assertAbove("back on the letters")
        }
    }

    func testASentMessageLeavesTheFieldEmptyAtOnce() throws {
        // founder's report: after a send the field kept showing the text (the send button already dim) until the
        // app went to the background; typed with the keyboard's suggestion still pending on the last word
        let app = launch(["-startTab", "CHATS", "-demoChatHistory", "3"])
        let row = element(app, "chat-row-ch-ecency")
        XCTAssertTrue(row.waitForExistence(timeout: 20))
        row.tap()
        let composer = element(app, "chat-composer")
        XCTAssertTrue(composer.waitForExistence(timeout: 20))
        composer.focus()
        let keyboard = app.keyboards.firstMatch
        _ = keyboard.waitForExistence(timeout: 10)
        let window = app.windows.firstMatch.frame
        // the clear after a send is checked either way; only the on screen keyboard asserts need the software keyboard
        let hasKeyboard = keyboard.exists && keyboard.frame.height > 150 && keyboard.frame.minY < window.maxY - 150
        for round in 1...3 {
            let words = "we would know for sure \(round)x"
            // without the software keyboard the field's focus is not checked, so it is given back before typing
            if !hasKeyboard && round > 1 { composer.tap() }
            composer.typeText(words)
            app.buttons["chat-send"].tap()
            // empty right after the tap, before the message lands (an empty field may report its placeholder)
            let cleared = NSPredicate { _, _ in
                let value = (composer.value as? String) ?? ""
                return value.isEmpty || value == composer.placeholderValue
            }
            XCTAssertEqual(XCTWaiter().wait(for: [XCTNSPredicateExpectation(predicate: cleared, object: nil)], timeout: 2), .completed, "round \(round): the field still shows \(composer.value ?? "")")
            let sent = app.descendants(matching: .any).matching(NSPredicate(format: "label CONTAINS %@", words)).firstMatch
            XCTAssertTrue(sent.waitForExistence(timeout: 10), "round \(round): the message shows")
            // the keyboard stays up on the field: the next message is typed straight away (the next round)
            guard hasKeyboard else { continue }
            // a second for a keyboard that drops after the send to go down, then up to four more for one that is still
            // settling on a loaded machine (#3781: read once at one second, it failed now and then in full class runs);
            // a keyboard that really went down does not come back and still fails
            sleep(1)
            let up = NSPredicate { _, _ in keyboard.exists && keyboard.frame.minY < window.maxY - 150 }
            XCTAssertEqual(XCTWaiter().wait(for: [XCTNSPredicateExpectation(predicate: up, object: nil)], timeout: 4), .completed,
                           "round \(round): the keyboard stayed up: \(keyboard.frame)")
            XCTAssertEqual(composer.value(forKey: "hasKeyboardFocus") as? Bool, true, "round \(round): the field kept the focus")
        }
    }

    func testAGroupOpensByIdWithItsName() {
        let app = launch(["-openScreen", "chat:ch-group:G"])
        XCTAssertTrue(app.staticTexts["chat-title"].waitForExistence(timeout: 20))
        let named = expectation(for: NSPredicate(format: "label == 'Book club'"), evaluatedWith: app.staticTexts["chat-title"])
        wait(for: [named], timeout: 10)
        XCTAssertTrue(app.buttons["chat-group-options"].exists)
    }

    func testTheOptionsSheetFitsItsRowsAndTheReplyQuoteItsLines() {
        // the tester's screenshots: the options sheet opened at half the screen with a gap under its rows, and the
        // reply quote above the composer took most of its height
        let app = launch(["-openScreen", "chat:ch-ecency"])
        let msg = message(app, containing: "Has anyone tried")
        XCTAssertTrue(msg.waitForExistence(timeout: 20))
        msg.press(forDuration: 0.8)
        let sheet = element(app, "chat-options-sheet")
        XCTAssertTrue(sheet.waitForExistence(timeout: 5))
        let last = app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH 'chat-option-'")).allElementsBoundByIndex.last!
        XCTAssertLessThan(app.windows.firstMatch.frame.maxY - last.frame.maxY, 120, "no gap under the last row")
        app.buttons["chat-option-REPLY"].tap()
        let quote = element(app, "chat-quote")
        XCTAssertTrue(app.buttons["chat-cancel-reply"].waitForExistence(timeout: 5))
        let composerQuote = app.descendants(matching: .any).matching(identifier: "chat-quote").allElementsBoundByIndex.first { $0.descendants(matching: .any)["chat-cancel-reply"].exists } ?? quote
        XCTAssertLessThan(composerQuote.frame.height, 90, "the quote is as tall as its two lines")
    }

    /// Share in a message's options opens the system share sheet over the conversation, on an iPad too (a popover there).
    func testShareOnAMessageOpensTheShareSheet() {
        let app = launch(["-openScreen", "chat:ch-ecency"])
        let msg = message(app, containing: "Has anyone tried")
        XCTAssertTrue(msg.waitForExistence(timeout: 20))
        msg.press(forDuration: 0.8)
        let share = app.buttons["chat-option-SHARE"]
        XCTAssertTrue(share.waitForExistence(timeout: 5))
        share.tap()
        XCTAssertTrue(app.otherElements["ActivityListView"].waitForExistence(timeout: 10), "the system share sheet is up")
    }

    /// #3468: the demo notes message shows web's blocks; VoiceOver reads it as one message, each item after its marker
    /// and no markdown left in it.
    func testAMessageWithBlocksReadsItsItemsInOrder() {
        let app = launch(["-openScreen", "chat:ch-ecency"])
        let msg = message(app, containing: "Club notes")
        XCTAssertTrue(msg.waitForExistence(timeout: 20))
        for _ in 0..<4 where !msg.isHittable { element(app, "chat-messages").swipeDown() }
        XCTAssertTrue(msg.isHittable)
        let label = msg.label
        for part in ["Club notes", "\u{2022} read the guide first", "\u{2022} say hi to @spike-alice", "Bring your questions", "1. pick a book", "2. share a quote"] {
            XCTAssertTrue(label.contains(part), "\(part) in \(label)")
        }
        XCTAssertLessThan(label.range(of: "Club notes")!.lowerBound, label.range(of: "2. share a quote")!.lowerBound)
        for typed in ["# Club", "- read", "> Bring", "**guide**"] {
            XCTAssertFalse(label.contains(typed), "\(typed) in \(label)")
        }
    }

    func testAPostLinkCardOpensThePostInTheAppNotTheBrowser() {
        let app = launch(["-openScreen", "chat:ch-ecency"])
        let card = element(app, "chat-link-card")
        XCTAssertTrue(card.waitForExistence(timeout: 20))
        for _ in 0..<4 where !card.isHittable { app.swipeDown() }
        XCTAssertTrue(card.label.hasPrefix("ECENCY.COM"), "the card starts with its site: \(card.label)")
        card.tap()
        // the post screen of the app, never the in-app browser (SFSafariViewController's Done button)
        XCTAssertTrue(element(app, "post-views").waitForExistence(timeout: 15), app.debugDescription)
        XCTAssertFalse(app.buttons["Done"].exists)
    }

    func testSettingsHasChatPrivacySignedIn() {
        let app = launch(["-openScreen", "settings"])
        XCTAssertTrue(app.buttons["settings-dm-privacy"].waitForExistence(timeout: 15))
        XCTAssertTrue(app.buttons["settings-dm-privacy"].label.contains("Everyone"))
    }
}
