import EcencyCore
import SwiftUI
import XCTest
@testable import EcencyApp

/// The paragraph cache key hashes the paragraph's content: an `NSArray`'s own hash is its count, so keyed on it
/// every paragraph with the same number of inlines shared one hash, and NSCache compared whole inline trees
/// against each of them on every lookup of a long post (#3812).
final class PostTextCacheKeyTests: XCTestCase {
    private func key(_ text: String) -> PostTextView.ContentKey {
        PostTextView.ContentKey(inlines: [InlineText(text: text, marks: [])] as NSArray, style: BlockStyle.companion.Default,
                                size: 17, bold: false, dark: false, typeSize: .large, scale: 3)
    }

    func testKeysOfDifferentParagraphsSpreadOverHashes() {
        let hashes = Set((0..<500).map { key("paragraph \($0)").hashValue })
        XCTAssertGreaterThanOrEqual(hashes.count, 490, "500 different paragraphs gave \(hashes.count) hashes")
    }

    func testEqualParagraphsShareKeyAndHash() {
        let a = key("same words"), b = key("same words")
        XCTAssertEqual(a, b)
        XCTAssertEqual(a.hashValue, b.hashValue)
        XCTAssertNotEqual(a, key("other words"))
    }
}
