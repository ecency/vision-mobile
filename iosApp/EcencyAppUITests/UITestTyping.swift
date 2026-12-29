import XCTest

/// Typing that does not depend on how fast the simulator is.
///
/// `tap()` returns once the touch is delivered, not once the field is first responder: on a loaded
/// machine the keyboard focus can still sit on the previous field (or nowhere) when `typeText` runs,
/// which fails with "Neither element nor any descendant has keyboard focus" or types into the wrong
/// field. Here the field is tapped until it reports keyboard focus, and only then typed into.
extension XCUIElement {
    /// Taps until this element holds the keyboard focus (tapping again if a tap was lost), then types [text].
    func focusAndType(_ text: String, timeout: TimeInterval = 20, file: StaticString = #filePath, line: UInt = #line) {
        guard focus(timeout: timeout, file: file, line: line) else { return }
        typeText(text)
    }

    /// Taps until this element holds the keyboard focus; false (with a test failure) if it never does.
    @discardableResult
    func focus(timeout: TimeInterval = 20, file: StaticString = #filePath, line: UInt = #line) -> Bool {
        let deadline = Date().addingTimeInterval(timeout)
        let focused = NSPredicate(format: "hasKeyboardFocus == true")
        while true {
            if focused.evaluate(with: self) { return true }
            tap()
            let wait = XCTNSPredicateExpectation(predicate: focused, object: self)
            if XCTWaiter().wait(for: [wait], timeout: 3) == .completed { return true }
            if Date() > deadline {
                XCTFail("never took the keyboard focus: \(debugDescription)", file: file, line: line)
                return false
            }
        }
    }

    /// Waits until this element's value is [expected] (a field's value follows the keystrokes a run loop turn later).
    func waitForValue(_ expected: String, timeout: TimeInterval = 20, file: StaticString = #filePath, line: UInt = #line) {
        let wait = XCTNSPredicateExpectation(predicate: NSPredicate(format: "value == %@", expected), object: self)
        if XCTWaiter().wait(for: [wait], timeout: timeout) != .completed {
            XCTFail("value is \(String(describing: value)), expected \(expected)", file: file, line: line)
        }
    }
}

extension XCUIElement {
    /// Waits until the button can be pressed, then taps it: the yes of a question is disabled for its first moment.
    func tapOnceEnabled(timeout: TimeInterval = 10, file: StaticString = #filePath, line: UInt = #line) {
        let enabled = XCTNSPredicateExpectation(predicate: NSPredicate(format: "isEnabled == true"), object: self)
        XCTAssertEqual(XCTWaiter().wait(for: [enabled], timeout: timeout), .completed, "still disabled", file: file, line: line)
        tap()
    }
}

extension XCUIApplication {
    /// Waits until the on screen keyboard is up and still. `typeText` does not wait for it: right after the first
    /// keys the keyboard can still be coming in (seen at 0.4 s on an iPhone SE simulator), and what sits on top of
    /// it (the editor's toolbar) is still at its old place, so a tap read from that frame lands where the keyboard
    /// is going. A simulator that shows only the bar for the Mac's keyboard settles as soon as the bar is still.
    func waitForKeyboardToSettle(timeout: TimeInterval = 5) {
        let keyboard = keyboards.firstMatch
        let bottom = windows.firstMatch.frame.maxY
        let deadline = Date().addingTimeInterval(timeout)
        var last = CGRect.null
        while Date() < deadline {
            let frame = keyboard.exists ? keyboard.frame : .null
            if !frame.isNull, frame.minY < bottom - 1, frame == last { return }
            last = frame
            Thread.sleep(forTimeInterval: 0.2)
        }
    }
}

extension XCUIElement {
    /// Waits until the element stops moving; false when it still moves at [timeout]. A swipe or a scroll to a section
    /// leaves the list coasting, and a tap on a scroll view that is still moving only stops it: the button under the
    /// finger never gets the tap, even though it is already hittable.
    func waitUntilStill(timeout: TimeInterval = 5) -> Bool {
        let deadline = Date().addingTimeInterval(timeout)
        var last = frame
        while Date() < deadline {
            Thread.sleep(forTimeInterval: 0.3)
            if frame == last { return true }
            last = frame
        }
        return false
    }
}
