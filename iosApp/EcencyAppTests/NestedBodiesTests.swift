import EcencyCore
import SwiftUI
import XCTest
@testable import EcencyApp

/// Quotes, lists, tables, spoilers and centred parts inside each other, around everything else a body holds, as Android's
/// `NestedBodiesTest` draws them.
@MainActor
final class NestedBodiesTests: XCTestCase {
    private var window: UIWindow?
    /// One for all bodies of a test, so nothing of them is left to do when it ends.
    private lazy var host = UIHostingController(rootView: AnyView(EmptyView()))

    /// Every picture loads, 1200 by 800, with no network.
    override func setUp() async throws {
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        let picture = UIGraphicsImageRenderer(size: CGSize(width: 1200, height: 800), format: format).pngData { $0.fill(CGRect(x: 0, y: 0, width: 600, height: 800)) }
        ImageLoader.shared.setFetch { _ in picture }
    }

    override func tearDown() async throws {
        host.rootView = AnyView(EmptyView())
        window?.isHidden = true
        window = nil
        ImageLoader.shared.setFetch(ImageLoader.networkFetch)
    }

    private let around: [(name: String, html: (String) -> String)] = [
        ("quote", { "<blockquote>\($0)</blockquote>" }),
        ("list", { "<ol start=\"98\"><li>\($0)</li><li>98</li></ol>" }),
        ("table", { "<table><tr><th>One</th><th>Two</th></tr><tr><td>\($0)</td><td>side</td></tr></table>" }),
        ("spoiler", { "<details><summary>Open</summary>\($0)</details>" }),
        ("centred part", { "<center>\($0)</center>" }),
    ]

    private func leaves(_ text: String) -> String {
        "<p>\(text) <a href=\"https://example.com/page\">\(text)</a> "
            + "<a class=\"markdown-author-link\" data-author=\"alice\">@alice</a> <a class=\"markdown-tag-link\" data-tag=\"hive\">#hive</a></p>"
            + "<img src=\"https://images.ecency.com/p/one.png\"><h2>\(text)</h2><pre><code>val x = 1</code></pre>"
            + "<p><a class=\"markdown-post-link\" data-is-inline=\"true\" data-author=\"alice\" data-permlink=\"a-post\">@alice/a-post</a></p>"
            + "<p><img src=\"https://images.ecency.com/p/two.png\"></p><p><img src=\"https://images.ecency.com/p/three.png\"></p>"
            + "<iframe src=\"https://www.youtube.com/embed/dQw4w9WgXcQ\"></iframe><hr>"
    }

    /// The parts numbered [kinds] around each other in turn, [levels] deep, [text] at every level and the leaves inside.
    private func body(_ kinds: [Int], _ levels: Int, _ text: String) -> String {
        (0..<levels).reversed().reduce(leaves(text)) { inner, level in around[kinds[level % kinds.count]].html("<p>\(text)</p>\(inner)") }
    }

    /// Shows [view], its pictures loaded, at the left edge of a window, as wide as it wants to be.
    private func show(_ view: some View) {
        let scene = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first
        let window = self.window ?? scene.map { UIWindow(windowScene: $0) } ?? UIWindow()
        window.frame = CGRect(x: 0, y: 0, width: 390, height: 2000)
        window.rootViewController = host
        window.isHidden = false
        self.window = window
        host.rootView = AnyView(ScrollView { view.frame(maxWidth: .infinity, alignment: .leading) }.id(UUID()))
        host.view.setNeedsLayout()
        window.layoutIfNeeded()
        let end = Date() + 10
        while !all(UIImageView.self).allSatisfy({ $0.image != nil }), Date() < end { RunLoop.main.run(until: Date() + 0.005) }
        // the views around them take their size
        RunLoop.main.run(until: Date() + 0.005)
        window.layoutIfNeeded()
    }

    /// Draws all of [html] in [width] points: a body draws its blocks as an open spoiler does (`DetailsContent`).
    private func draw(_ html: String, _ width: CGFloat, waves: Bool = true) {
        let options = BuildOptions(waves: waves, metadataImages: [], proxyBase: "https://images.ecency.com", linkCards: [:])
        // a player stands below a body only
        let audio = BlockSpeakAudio(streamUrl: "", durationMs: 83_000, peaks: (0..<48).map { _ in KotlinDouble(value: 0.5) })
        let blocks = BlockParts.shared.of(blocks: BlockBuilder.shared.build(html: html, options: options)) + (waves ? [audio] : [])
        show(VStack(alignment: .leading, spacing: 0) {
            DetailsContent(parts: blocks, maxWidth: width, actions: PostActions(), images: GalleryImages(blocks))
        }
        .frame(width: max(width, 0), alignment: .leading)
        .environment(\.layoutDirection, bodyDirection(blocks)))
    }

    /// The views of [type] on screen, those inside another one left out.
    private func all<V: UIView>(_ type: V.Type, in view: UIView? = nil) -> [V] {
        guard let view = view ?? window else { return [] }
        return (view as? V).map { [$0] } ?? view.subviews.flatMap { all(type, in: $0) }
    }

    private var texts: [PostUITextView] { all(PostUITextView.self) }

    /// Whether [text] has a word in two, or outside of a table several lines of less than a readable width.
    private func isUnreadable(_ text: PostUITextView, inTable: Bool) -> Bool {
        let letters = Array(text.text.utf16).map { Unicode.Scalar($0).map(CharacterSet.alphanumerics.contains) ?? false }
        var ends: [Int] = []
        text.layoutManager.enumerateLineFragments(forGlyphRange: NSRange(location: 0, length: text.layoutManager.numberOfGlyphs)) { _, _, _, glyphs, _ in
            ends.append(NSMaxRange(text.layoutManager.characterRange(forGlyphRange: glyphs, actualGlyphRange: nil)))
        }
        return ends.dropLast().contains { letters[$0 - 1] && letters[$0] } || (!inTable && ends.count > 1 && text.bounds.width < CGFloat(BodyRoom.shared.LEAST))
    }

    func testWhateverStandsInWhatIsDrawn() {
        // each kind in itself, each two in turn, and all of them
        let nestings = around.indices.flatMap { a in around.indices.map { b in a == b ? [a] : [a, b] } } + [Array(around.indices)]
        // a post, a wave and a third level reply on phones 360 and 320 points wide, and next to no room
        let (places, narrow): ([CGFloat], [CGFloat]) = ([328, 278, 234, 288, 238, 194], [40, -20])
        // 22 is more than the builder keeps as frames (`BlockBuilder.MAX_LEVELS`)
        for kinds in nestings { for levels in [3, 22] { for text in ["Some words here", "بعض الكلمات هنا"] { for width in places + narrow {
            let name = "\(kinds.map { around[$0].name }), \(levels) deep, \(width) wide, \(text)"
            autoreleasepool {
                draw(body(kinds, levels, text), width)
                let (texts, pictures) = (self.texts, all(UIImageView.self))
                XCTAssertTrue(pictures.allSatisfy { $0.image != nil }, name)
                // the text of each level, and of the paragraph and the heading inside; a spoiler is closed
                if !kinds.contains(3) { XCTAssertEqual(texts.filter { $0.text.contains(text) }.count, levels + 2, name) }
                if places.contains(width) { XCTAssertEqual(texts.filter { isUnreadable($0, inTable: kinds.contains(2)) }.map { "\($0.text!) in \($0.bounds.width)" }, [], name) }
            }
        } } } }
    }

    private func left(_ text: String) -> CGFloat? { texts.first { $0.text == text }.map { $0.convert($0.bounds, to: window).minX } }

    /// Where a quote's bar or an item's marker would leave the text too little, it stands in the room around it.
    func testAQuoteOrListWithoutRoomShowsWhatItHolds() {
        let item = "<ol start=\"7\"><li>first</li><li><blockquote>second</blockquote></li></ol><blockquote>third</blockquote>"
        draw(item, 170, waves: false)
        XCTAssertEqual(["first", "second", "third"].map(left), [30, 45, 15])
        draw(item, 134, waves: false)
        XCTAssertEqual(["first", "second", "third"].map(left), [30, 30, 0], "the quotes go first")
        draw(item, 119, waves: false)
        XCTAssertEqual(["7. first", "8.", "second", "third"].map(left), [0, 0, 0, 0])
        draw("<ol start=\"12345\"><li>first</li></ol>", 130, waves: false)
        XCTAssertEqual(left("12345. first"), 0, "a long number takes more than the box")
    }

    /// A table's columns get as wide as what is in them needs, so a quote or list in a cell keeps its bar and markers in a narrow column too.
    func testAQuoteInATableCellKeepsItsBar() throws {
        let quote = "<blockquote>one</blockquote>"
        let cells: [(html: String, x: CGFloat)] = [
            (quote, 25), ("<center>\(quote)</center>", 25), ("<details><summary>Open</summary>\(quote)</details>", 25),
            ("<blockquote>\(quote)</blockquote>", 40), ("<ul><li>\(quote)</li></ul>", 55), ("<ul><li><ul><li>one</li></ul></li></ul>", 70),
        ]
        for cell in cells {
            draw("<table><tr><td>\(cell.html)</td><td>two</td></tr></table>", 200, waves: false)
            if cell.html.contains("Open") { try tap("Open") }
            XCTAssertEqual(left("one"), cell.x, cell.html)
        }
    }

    /// Taps the control named [label] as an assistive app does. SwiftUI describes its controls only while one runs, or
    /// while automation is on, as in UI tests.
    private func tap(_ label: String) throws {
        let library = try XCTUnwrap(dlopen("/usr/lib/libAccessibility.dylib", RTLD_LAZY))
        let isOn = unsafeBitCast(try XCTUnwrap(dlsym(library, "_AXSAutomationEnabled")), to: (@convention(c) () -> Int32).self)
        let turn = unsafeBitCast(try XCTUnwrap(dlsym(library, "_AXSSetAutomationEnabled")), to: (@convention(c) (Int32) -> Void).self)
        let before = isOn()
        turn(1)
        defer { turn(before) }
        func find(_ object: NSObject) -> NSObject? {
            if object.accessibilityLabel == label { return object }
            let inside = (object.accessibilityElements as? [NSObject] ?? []) + ((object as? UIView)?.subviews ?? [])
            return inside.lazy.compactMap(find).first
        }
        let end = Date() + 10
        while find(host.view) == nil, Date() < end { RunLoop.main.run(until: Date() + 0.05) }
        let control = try XCTUnwrap(find(host.view), "no control named \(label)")
        XCTAssertTrue(control.accessibilityActivate())
        RunLoop.main.run(until: Date() + 0.05)
        window?.layoutIfNeeded()
    }

    /// A third level reply: moved in by 44 on a phone, by less in a narrow window, where its text keeps a readable width.
    func testAReplyInANarrowWindowIsMovedInLess() throws {
        var options = LaunchOptions()
        options.fakeData = true
        let app = try AppContainer.make(options: options).get()
        defer { AppContainer.forgetSavedNavigation() }
        let model = app.env.postModel(author: "spike-alice", permlink: "fake-post-1")
        let thread = Observed(model, ownsModel: true)
        model.start()
        let end = Date() + 10
        while !thread.state.comments.contains(where: { $0.level == 3 }), Date() < end { RunLoop.main.run(until: Date() + 0.05) }
        let reply = try XCTUnwrap(thread.state.comments.first { $0.level == 3 })
        let item = reply.doCopy(post: reply.post, level: 3, hasHiddenReplies: false, isLocal: false, card: reply.card,
                                blocks: BlockBuilder.shared.build(html: "<p>Some words here</p>"), isSending: false)
        for (width, x) in [(360, 110), (200, 94)] as [(CGFloat, CGFloat)] {
            show(CommentRow(item: item, width: width, actions: PostActions(), root: item.key, onReply: {}).frame(width: width, alignment: .leading)
                .environmentObject(app).environmentObject(app.session).environmentObject(app.votes))
            XCTAssertEqual(left("Some words here"), x, "\(width)")
        }
    }
}
