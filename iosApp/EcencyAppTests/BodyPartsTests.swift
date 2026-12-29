import EcencyCore
import SwiftUI
import XCTest
@testable import EcencyApp

/// A long quote, list or table is drawn in parts (shared `BlockParts`) that nobody sees.
@MainActor
final class BodyPartsTests: XCTestCase {
    private var window: UIWindow?

    override func tearDown() async throws { window = nil }

    private func p(_ text: String) -> any Block { BlockParagraph(inlines: [InlineText(text: text, marks: [])], style: BlockStyle.companion.Default) }

    private func list(_ n: Int, start: Int32 = 1, item: ((Int) -> [any Block])? = nil) -> any Block {
        BlockListBlock(ordered: true, start: start, items: (0..<n).map { item?($0) ?? [p("Item \($0)")] })
    }

    private func quote(_ n: Int) -> any Block { BlockQuote(blocks: (0..<n).map { p("Paragraph \($0)") }) }

    private func table(_ rows: Int, _ columns: Int, text: String = "") -> any Block {
        BlockTable(rows: (0..<rows).map { r in
            BlockTable.Row(cells: (0..<columns).map { c in BlockTable.Cell(header: r == 0, blocks: [p("\(text)r\(r)c\(c)")]) })
        })
    }

    private func host<V: View>(_ view: V, height: CGFloat) {
        let scene = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first
        let window = scene.map { UIWindow(windowScene: $0) } ?? UIWindow()
        let host = UIHostingController(rootView: view.ignoresSafeArea())
        host.safeAreaRegions = []
        window.frame = CGRect(x: 0, y: 0, width: 390, height: height)
        window.rootViewController = host
        window.isHidden = false
        window.layoutIfNeeded()
        self.window = window
    }

    private func spin(_ seconds: Double = 0.1) { RunLoop.main.run(until: Date().addingTimeInterval(seconds)) }

    /// All of [blocks] below each other (not the body's own lazy stack, which draws what is on screen).
    private func image(_ blocks: [any Block]) -> UIImage {
        let all = VStack(spacing: 0) {
            ForEach(blocks.indices, id: \.self) { BlockView(block: blocks[$0], maxWidth: 358, actions: PostActions(), images: GalleryImages(blocks)) }
        }
        .frame(width: 358)
        host(all, height: UIHostingController(rootView: all).sizeThatFits(in: CGSize(width: 358, height: CGFloat.infinity)).height)
        spin()
        let format = UIGraphicsImageRendererFormat()
        format.scale = 2
        return UIGraphicsImageRenderer(size: window!.bounds.size, format: format).image { window!.layer.render(in: $0.cgContext) }
    }

    func testALongBlockInPartsLooksLikeTheWhole() throws {
        let long: [(String, any Block)] = [
            ("list", list(130, start: 95)),
            ("list in an item", list(3) { $0 == 1 ? [self.p("Here:"), self.list(130), self.p("That was it.")] : [self.p("Item \($0)")] }),
            ("text and lists in an item", list(3) { i in
                i == 1 ? (0..<130).map { $0 % 9 == 8 ? self.list(4) : self.p("Paragraph \($0)") } : [self.p("Item \(i)")]
            }),
            // the later parts have no text for the hidden number to stand beside
            ("lines below text in an item", list(3) { i in i == 1 ? [self.p("Here:")] + (0..<130).map { _ in BlockRule.shared } : [self.p("Item \(i)")] }),
            ("list below text in a quote", BlockQuote(blocks: [p("Before"), quote(130), list(20), p("After")])),
            ("table", table(33, 4)),
            ("table in a quote", BlockQuote(blocks: [table(45, 3)])),
        ]
        for (name, block) in long {
            let whole = [p("before"), block, p("after")]
            let parts = BlockParts.shared.of(blocks: whole)
            XCTAssertGreaterThan(parts.count, whole.count + 1, name)
            let (a, b) = (image(whole), image(parts))
            XCTAssertEqual(a.size, b.size, name)
            XCTAssertEqual(a.pngData(), b.pngData(), name)
        }
    }

    private func sideways(_ view: UIView) -> [UIScrollView] {
        let own = (view as? UIScrollView).map { $0.contentSize.width > $0.bounds.width + 1 ? [$0] : [] } ?? []
        return own + view.subviews.flatMap(sideways)
    }

    /// Every row stays under its header, those that come on screen later too, in a body of either direction.
    func testALongTableScrollsSidewaysAsOne() throws {
        for text in ["", "\u{05D0}"] {
            let parts = BlockParts.shared.of(blocks: [table(80, 5, text: text)])
            host(ScrollView { PostBodyView(blocks: parts, contentWidth: 358) }, height: 600)
            spin()
            let first = sideways(window!)
            XCTAssertGreaterThan(first.count, 1, text)
            let start = first[0].contentOffset.x
            XCTAssertEqual(Set(first.map(\.contentOffset.x)), [start], "each part where a table starts \(text)")
            let x: CGFloat = 60
            XCTAssertNotEqual(start, x)
            first[0].contentOffset.x = x
            XCTAssertEqual(Set(sideways(window!).map(\.contentOffset.x)), [x], text)

            func scroll(_ v: UIView) -> UIScrollView? { (v as? UIScrollView) ?? v.subviews.lazy.compactMap(scroll).first }
            let page = try XCTUnwrap(scroll(window!))
            for y in stride(from: 200, through: 1_600, by: 200) {
                page.contentOffset.y = CGFloat(y)
                window!.layoutIfNeeded()
                XCTAssertEqual(Set(sideways(window!).map(\.contentOffset.x)), [x], "a part comes on screen in its place \(text)")
                spin(0.05)
            }
            let later = sideways(window!).filter { !first.contains($0) }
            XCTAssertFalse(later.isEmpty, "a part that was not on screen \(text)")
            XCTAssertEqual(Set(later.map(\.contentOffset.x)), [x], text)
            XCTAssertEqual(Set(first.map(\.contentOffset.x)), [x], text)
        }
    }

    private func texts(_ view: UIView) -> Int { (view is UITextView ? 1 : 0) + view.subviews.reduce(0) { $0 + texts($1) } }

    /// The body is lazy between its blocks only: what a long spoiler holds is drawn as it comes on screen too.
    func testALongSpoilerIsDrawnAsItIsScrolled() {
        func drawn(_ blocks: [any Block]) -> Int {
            let parts = BlockParts.shared.of(blocks: blocks)
            host(ScrollView {
                LazyVStack(spacing: 0) {
                    VStack(alignment: .leading, spacing: 0) {
                        DetailsContent(parts: parts, maxWidth: 358, actions: PostActions(), images: GalleryImages(parts))
                    }
                }
            }, height: 600)
            spin()
            return texts(window!)
        }
        XCTAssertEqual(drawn((0..<100).map { p("Paragraph \($0)") }), 100, "an ordinary one is all there at once, as it was")
        let some = drawn([list(1_000)])
        XCTAssertTrue((1..<200).contains(some), "\(some) texts drawn")
    }

    func testTheColumnsOfALongTableAreMeasuredOnceForAllParts() throws {
        let blocks = BlockParts.shared.of(blocks: [table(80, 3)])
        let parts = TableParts.of(try XCTUnwrap((blocks.first as? BlockTable)?.whole))
        host(PostBodyView(blocks: blocks, contentWidth: 358).environment(\.dynamicTypeSize, .large), height: 600)
        spin()
        let key = TableLayoutCache.Key(table: ObjectIdentifier(parts), maxWidth: 358, typeSize: .large,
                                       bodySize: PostTheme.light.bodySize, bodyBold: PostTheme.light.bodyBold)
        XCTAssertNotNil(TableLayoutCache.shared.get(key, table: parts))
    }

    /// A scroll view that goes to its start in its first layout is no swipe of the reader: it is put in its place again.
    func testAPartThatStartsOverGoesBackToTheOthers() throws {
        let part = try XCTUnwrap(BlockParts.shared.of(blocks: [table(80, 5)]).first as? BlockTable)
        let parts = TableParts.of(try XCTUnwrap(part.whole))
        let (first, second) = (UIScrollView(), UIScrollView())
        parts.join(first)
        spin()
        first.contentOffset.x = 60
        parts.join(second)
        XCTAssertEqual(second.contentOffset.x, 60)
        second.contentOffset.x = 0
        spin()
        XCTAssertEqual([first, second].map(\.contentOffset.x), [60, 60])
    }
}
