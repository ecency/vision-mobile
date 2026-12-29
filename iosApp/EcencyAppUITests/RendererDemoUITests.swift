import UIKit
import XCTest

/// Drives the preview app: the host's stand-in toast shows what the renderer handed to PostActions.
final class RendererDemoUITests: XCTestCase {
    private func toast(_ app: XCUIApplication) -> XCUIElement { app.staticTexts["toast"] }

    private func label(of element: XCUIElement, becomes text: String, timeout: TimeInterval = 5) -> Bool {
        let expectation = XCTNSPredicateExpectation(predicate: NSPredicate(format: "label == %@", text), object: element)
        return XCTWaiter.wait(for: [expectation], timeout: timeout) == .completed
    }

    func testParagraphLongPressHandsOverPlainText() {
        let app = XCUIApplication()
        app.launchArguments += ["-rendererDemo", "YES", "-demoToastSeconds", "60"]
        app.launch()
        let paragraph = app.descendants(matching: .any).matching(NSPredicate(format: "label BEGINSWITH 'Hi @ecency'")).firstMatch
        XCTAssertTrue(paragraph.waitForExistence(timeout: 15))
        paragraph.press(forDuration: 1.0)
        XCTAssertTrue(toast(app).waitForExistence(timeout: 5))
        XCTAssertTrue(toast(app).label.hasPrefix("Hi @ecency, this is bold"), toast(app).label)
    }

    func testImageTapOpensTheGalleryAtThatImage() {
        let app = XCUIApplication()
        app.launchArguments += ["-rendererDemo", "YES", "-demoToastSeconds", "60"]
        app.launch()
        let image = app.descendants(matching: .any).matching(identifier: "image").firstMatch
        XCTAssertTrue(image.waitForExistence(timeout: 15))
        image.tap()
        XCTAssertTrue(toast(app).waitForExistence(timeout: 5))
        XCTAssertEqual(toast(app).label, "Image 1 of 2")
    }

    func testHiddenImageRevealsOnTapWithoutOpeningTheGallery() {
        let app = XCUIApplication()
        app.launchArguments += ["-rendererDemo", "YES", "-demoToastSeconds", "60"]
        app.launchArguments += ["-showImages", "NO"]
        app.launch()
        let hidden = app.buttons["image-hidden"].firstMatch
        XCTAssertTrue(hidden.waitForExistence(timeout: 15))
        hidden.tap()
        XCTAssertTrue(app.descendants(matching: .any).matching(identifier: "image").firstMatch.waitForExistence(timeout: 10))
        XCTAssertFalse(toast(app).exists)
    }

    func testSpeakPlayerTogglesAndShowsItsDuration() {
        let app = XCUIApplication()
        app.launchArguments += ["-rendererDemo", "YES", "-demoToastSeconds", "60"]
        app.launch()
        let play = app.buttons["speak:play"]
        let post = app.scrollViews["post"]
        XCTAssertTrue(post.waitForExistence(timeout: 15))
        for _ in 0..<20 where !(play.exists && play.isHittable) { post.swipeUp() }
        XCTAssertTrue(play.waitUntilStill(), "the post is still scrolling")
        XCTAssertTrue(play.isHittable)
        XCTAssertEqual(play.label, "Play voice")
        XCTAssertEqual(app.staticTexts["speak:time"].label, "1:23")
        // the label follows the player's state, which can land a moment after the tap on a busy machine
        play.tap()
        XCTAssertTrue(label(of: app.buttons["speak:play"], becomes: "Pause voice"), app.buttons["speak:play"].label)
        app.buttons["speak:play"].tap()
        XCTAssertTrue(label(of: app.buttons["speak:play"], becomes: "Play voice"), app.buttons["speak:play"].label)
    }

    func testASpoilerOpensAndCloses() {
        let app = XCUIApplication()
        app.launchArguments += ["-rendererDemo", "YES"]
        app.launch()
        let post = app.scrollViews["post"]
        XCTAssertTrue(post.waitForExistence(timeout: 15))
        let spoiler = app.buttons.matching(NSPredicate(format: "label CONTAINS 'Spoiler'")).firstMatch
        for _ in 0..<20 where !(spoiler.exists && spoiler.isHittable) { post.swipeUp() }
        XCTAssertTrue(spoiler.waitUntilStill(), "the post is still scrolling")
        let inside = app.staticTexts["Shown once the spoiler is open."]
        XCTAssertFalse(inside.exists)
        spoiler.tap()
        XCTAssertTrue(inside.waitForExistence(timeout: 5))
        spoiler.tap()
        XCTAssertTrue(inside.waitForNonExistence(timeout: 5))
    }

    /// A wide table scrolls sideways; its scroll view is as tall as the table, so the header row and the last
    /// row are not clipped when a cell wraps over several lines (a 9 column table lost both).
    func testAWideTableShowsItsRowsWholeAndFitsItsLongestWord() {
        let app = XCUIApplication()
        app.launchArguments += ["-rendererDemo", "YES"]
        app.launch()
        let table = app.scrollViews["table-scroll"]
        let post = app.scrollViews["post"]
        XCTAssertTrue(post.waitForExistence(timeout: 15))
        for _ in 0..<20 where !(table.exists && table.isHittable) { post.swipeUp() }
        XCTAssertTrue(table.exists)
        let header = table.staticTexts["Week"]
        let last = table.staticTexts["Total"]
        XCTAssertTrue(header.exists)
        XCTAssertTrue(last.exists)
        let box = table.frame
        XCTAssertGreaterThanOrEqual(header.frame.minY, box.minY, "header row clipped: \(header.frame) in \(box)")
        XCTAssertLessThanOrEqual(last.frame.maxY, box.maxY, "last row clipped: \(last.frame) in \(box)")
        // each column fits its longest word, as on the web: "Infrastructure," widens the first column
        let long = table.staticTexts["Infrastructure, APIs and data"]
        let short = table.staticTexts["Posts"]
        // the cell's text is at least as wide as its longest word: a word broken in the middle leaves it narrower (on any
        // window width, also where every column sits at the minimum)
        let word = ceil(("Infrastructure," as NSString).size(withAttributes: [.font: UIFont.systemFont(ofSize: 16)]).width)
        XCTAssertGreaterThanOrEqual(long.frame.width + 1, word, "long word cell \(long.frame), word \(word)")
        XCTAssertTrue(short.exists)
    }
}
