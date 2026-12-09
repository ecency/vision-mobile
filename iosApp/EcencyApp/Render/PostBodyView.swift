import EcencyCore
import ImageIO
import Observation
import SwiftUI
import UIKit

/// What the host screen does on taps; mirrors PostActions on Android and the RN renderer's handler props.
struct PostActions {
    /// Avatar for a mention chip; nil draws the chip without one. Invalid account names get none.
    static let defaultAvatarURL: (String) -> String? = {
        PlainTextKt.isHiveAccountName(name: $0) ? "https://images.ecency.com/u/\($0)/avatar/small" : nil
    }

    var onLink: (LinkTarget) -> Void = { _ in }
    /// Image tap: the tapped URL and every body image in document order, for the gallery.
    var onImage: (_ url: String, _ all: [String]) -> Void = { _, _ in }
    /// Paragraph long-press with its plain text, for the copy sheet. Not where the text is selectable ([onSelection]).
    var onParagraphLongPress: (_ plainText: String) -> Void = { _ in }
    /// Set where the body's text is selectable (#3699: the post screen's body and its comments): a long press
    /// selects, and the edit menu's own actions get the selected text. Nil leaves the text as it was (waves, previews).
    var onSelection: ((BodySelectionAction, String) -> Void)?
    var avatarURL: (String) -> String? = PostActions.defaultAvatarURL
    /// The "Show images" setting. When false each image is a same-size placeholder and its bytes are
    /// never requested until the user taps it; a revealed image stays revealed for the session.
    var showImages = true
}

/// The edit menu's own actions on selected body text, next to the system Copy (#3699, web's selection popover).
enum BodySelectionAction: CaseIterable {
    case quote, translate, share

    var title: String {
        switch self {
        case .quote: return L.Native.Reading.quote
        case .translate: return L.Chats.translate
        case .share: return L.Chats.share
        }
    }

    var systemImage: String {
        switch self {
        case .quote: return "text.quote"
        case .translate: return "character.bubble"
        case .share: return "square.and.arrow.up"
        }
    }

    var id: String {
        switch self {
        case .quote: return "selection-quote"
        case .translate: return "selection-translate"
        case .share: return "selection-share"
        }
    }

    /// The edit menu for [text] selected at [range] of [view]: the system's items without its own Share and Look Up
    /// group (Look Up, Translate, Search Web), then ours, so the menu has one Translate and one Share. Copy and
    /// Select All stay. Nil (the system menu) for a selection of whitespace only.
    @MainActor static func menu(in view: UITextView, range: NSRange, text: String, suggested: [UIMenuElement],
                                perform: @escaping (BodySelectionAction, String) -> Void) -> UIMenu? {
        guard !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return nil }
        let own = allCases.map { action in
            let item = UIAction(title: action.title, image: UIImage(systemName: action.systemImage)) { [weak view] _ in
                // the selection goes once its text is taken: the next sheet covers the text anyway
                view?.selectedRange = NSRange(location: range.location, length: 0)
                perform(action, text)
            }
            item.accessibilityIdentifier = action.id
            return item
        }
        let system = suggested.filter { element in
            guard let menu = element as? UIMenu else { return true }
            return menu.identifier != .share && menu.identifier != .lookup
        }
        return UIMenu(children: system + own)
    }
}

/// Images revealed by a tap while "Show images" is off. Session scoped by URL, like RN's revealedImages.
@Observable
final class RevealedImages {
    static let shared = RevealedImages()
    private(set) var urls: Set<String> = []

    func isRevealed(_ url: String) -> Bool { urls.contains(url) }
    func reveal(_ url: String) { urls.insert(url) }
    func clear() { urls.removeAll() }
}

/// The body's gallery list, walked only when an image is tapped. The gallery pages through the images
/// the reader can see: hidden, unrevealed ones are left out (images inside links never enter it).
final class GalleryImages {
    let blocks: [any Block]
    private(set) lazy var all: [String] = collectImages(blocks)

    init(_ blocks: [any Block]) { self.blocks = blocks }

    func visible(showImages: Bool) -> [String] {
        ContentImages.shared.viewable(all: all, showImages: showImages) { KotlinBoolean(bool: RevealedImages.shared.isRevealed($0)) }
    }
}

extension PostActions {
    func openGallery(_ url: String, _ images: GalleryImages) { onImage(url, images.visible(showImages: showImages)) }
}

/// Rows are keyed by position and block identity, so state such as a measured image size or an open
/// spoiler does not carry over to a different block when the list changes.
struct BlockID: Hashable {
    let index: Int
    let block: ObjectIdentifier
}

func blockIDs(_ blocks: [any Block]) -> [BlockID] {
    blocks.enumerated().map { BlockID(index: $0.offset, block: ObjectIdentifier($0.element as AnyObject)) }
}

/// The direction a body reads in: its own, from its first strong letter (shared `isRtlContent`), not the app's. An
/// English post stays left to right in an Arabic UI and an Arabic post reads right to left in an English one.
func bodyDirection(_ blocks: [any Block]) -> LayoutDirection {
    PlainTextKt.isRtlContent(blocks) ? .rightToLeft : .leftToRight
}

/// Draws the shared block model natively. Top-level blocks sit in a LazyVStack so only what is on
/// screen is laid out, the same strategy as the Compose renderer's lazy items. The body takes its own direction
/// ([bodyDirection]); the caller's frame stays in the app's.
struct PostBodyView: View {
    let blocks: [any Block]
    let contentWidth: CGFloat
    var actions = PostActions()

    var body: some View {
        let images = GalleryImages(blocks)
        LazyVStack(alignment: .leading, spacing: 0) {
            ForEach(blockIDs(blocks), id: \.self) { id in
                BlockView(block: blocks[id.index], maxWidth: contentWidth, actions: actions, images: images)
            }
        }
        .frame(width: contentWidth, alignment: .leading)
        .environment(\.layoutDirection, bodyDirection(blocks))
    }
}

struct BlockView: View {
    let block: any Block
    let maxWidth: CGFloat
    let actions: PostActions
    let images: GalleryImages
    @Environment(\.postTheme) private var theme
    @Environment(\.speakEngine) private var speakEngine
    @Environment(\.layoutDirection) private var direction

    var body: some View {
        switch block {
        case let p as BlockParagraph:
            ParagraphView(inlines: p.inlines, style: p.style, size: theme.bodySize, bold: theme.bodyBold,
                          spacing: theme.paragraphSpacing, maxWidth: maxWidth, actions: actions)
        case let h as BlockHeading:
            let level = Int(h.level) - 1
            ParagraphView(inlines: h.inlines, style: h.style, size: theme.headingSizes[level], bold: true,
                          spacing: theme.headingSizes[level] * theme.headingMarginsEm[level], maxWidth: maxWidth, actions: actions)
        case let img as BlockImage:
            RemoteImageView(src: img.src, maxWidth: maxWidth, showImages: actions.showImages) {
                if let link = img.link { actions.onLink(link) } else { actions.openGallery(img.src, images) }
            }
            .id(img.src)
        case let grid as BlockImageGrid:
            ImageGridView(grid: grid, maxWidth: maxWidth, actions: actions, images: images)
        case let q as BlockQuote:
            // RN: 5 margin, 5 border in $darkIconColor, 5 padding; the user agent adds 1em top and
            // bottom and 30 on the right.
            VStack(alignment: .leading, spacing: 0) {
                ForEach(blockIDs(q.blocks), id: \.self) { id in let i = id.index
                    BlockView(block: q.blocks[i], maxWidth: maxWidth - 45, actions: actions, images: images)
                }
            }
            .padding(.leading, 10)
            .overlay(alignment: .leading) { Rectangle().fill(theme.muted).frame(width: 5) }
            .padding(.leading, 5)
            .padding(.trailing, 30)
            .padding(.vertical, 16)
        case let list as BlockListBlock:
            ListBlockView(list: list, maxWidth: maxWidth, actions: actions, images: images, depth: 0, trimTop: false, trimBottom: false)
        case let code as BlockCode:
            // code reads left to right in every body
            ScrollView(.horizontal, showsIndicators: false) {
                if let onSelection = actions.onSelection {
                    SelectableCodeText(text: code.text, color: UIColor(theme.text), tint: UIColor(theme.link), perform: onSelection)
                        .accessibilityIdentifier("code-block")
                        .padding(8)
                } else {
                    Text(code.text).font(.system(.subheadline, design: .monospaced)).foregroundStyle(theme.text).padding(8)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .environment(\.layoutDirection, .leftToRight)
            .background(theme.muted.opacity(0.35), in: RoundedRectangle(cornerRadius: 4))
            .padding(.vertical, 6)
        case is BlockRule:
            Rectangle().fill(theme.muted).frame(height: 1).padding(.vertical, 12)
        case let table as BlockTable:
            TableView(table: table, maxWidth: maxWidth, actions: actions, images: images)
        case let video as BlockVideo:
            // With "Show images" off the thumbnail is not fetched; the play button stays, as in RN.
            let threeSpeak = video.embedUrl.range(of: "3speak.tv", options: .caseInsensitive) != nil
            let play = {
                if let id = video.youtubeId {
                    actions.onLink(LinkTargetYoutube(videoId: id, startSeconds: video.startSeconds))
                } else {
                    actions.onLink(LinkTargetVideo(embedUrl: video.embedUrl))
                }
            }
            if threeSpeak, video.thumbnail == nil, actions.showImages {
                // no thumbnail in the body or metadata: 3Speak's (#3787)
                SpeakVideoThumbView(embedUrl: video.embedUrl, maxWidth: maxWidth, onTap: play)
            } else {
                VideoThumbView(thumbnail: actions.showImages ? video.thumbnail : nil, maxWidth: maxWidth, threeSpeak: threeSpeak, onTap: play)
            }
        case let preview as BlockPostPreview:
            PostLinkCardView(preview: preview, actions: actions)
        case let container as BlockContainer:
            VStack(alignment: container.style.horizontal(direction), spacing: 0) {
                ForEach(blockIDs(container.blocks), id: \.self) { id in let i = id.index
                    BlockView(block: inherit(container.blocks[i], container.style), maxWidth: maxWidth, actions: actions, images: images)
                }
            }
            .frame(maxWidth: .infinity, alignment: container.style.frameAlignment(direction))
        case let details as BlockDetails:
            DetailsView(details: details, maxWidth: maxWidth, actions: actions, images: images)
        case let speak as BlockSpeakAudio:
            SpeakAudioPlayerView(block: speak, maxWidth: maxWidth, engine: speakEngine)
        case is BlockAnchor:
            // a jump target (#2403): nothing to draw (the post screen scrolls to the block after it)
            EmptyView()
        default:
            EmptyView()
        }
    }
}

/// Paragraphs and headings go through `PostTextView` (TextKit), so chips show avatars, `text-justify`
/// justifies and a long-press hands the plain text to the copy sheet.
struct ParagraphView: View {
    let inlines: [any Inline]
    let style: BlockStyle
    let size: CGFloat
    let bold: Bool
    let spacing: CGFloat
    let maxWidth: CGFloat
    let actions: PostActions
    @Environment(\.layoutDirection) private var direction

    var body: some View {
        PostTextView(inlines: inlines, style: style, size: size, bold: bold, maxWidth: maxWidth, actions: actions)
            .frame(maxWidth: .infinity, alignment: style.frameAlignment(direction))
            .padding(.vertical, spacing)
    }
}

/// RN lists: 1em top and bottom margin (none at the edge of a parent item), a 30 wide marker box,
/// items 12 apart and no paragraph margins inside items. Bullets go disc, circle, square by depth.
struct ListBlockView: View {
    let list: BlockListBlock
    let maxWidth: CGFloat
    let actions: PostActions
    let images: GalleryImages
    let depth: Int
    let trimTop: Bool
    let trimBottom: Bool
    @Environment(\.postTheme) private var theme

    private static let bullets = ["\u{2022}", "\u{25E6}", "\u{25AA}"]
    private static let markerBox: CGFloat = 30
    @Environment(\.dynamicTypeSize) private var typeSize

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            ForEach(list.items.indices, id: \.self) { i in
                let item = list.items[i]
                HStack(alignment: .firstTextBaseline, spacing: 0) {
                    Text(list.ordered ? "\(Int(list.start) + i)." : ListBlockView.bullets[min(depth, 2)])
                        .font(.system(size: InlineTextBuilder.scaled(theme.bodySize, UIContentSizeCategory(typeSize))))
                        .foregroundStyle(theme.text)
                        .padding(.trailing, 6)
                        .frame(minWidth: ListBlockView.markerBox, alignment: .trailing)
                    VStack(alignment: .leading, spacing: 0) {
                        ForEach(item.indices, id: \.self) { j in
                            Group {
                                if let nested = item[j] as? BlockListBlock {
                                    ListBlockView(list: nested, maxWidth: maxWidth - ListBlockView.markerBox, actions: actions, images: images,
                                                  depth: depth + 1, trimTop: j == 0, trimBottom: j == item.count - 1)
                                } else {
                                    BlockView(block: item[j], maxWidth: maxWidth - ListBlockView.markerBox, actions: actions, images: images)
                                }
                            }
                            .environment(\.postTheme, noSpacing(theme))
                        }
                    }
                }
                .padding(.bottom, theme.listItemSpacing)
            }
        }
        .padding(.top, trimTop ? 0 : theme.bodySize)
        .padding(.bottom, trimBottom ? 0 : theme.bodySize)
    }
}

struct TableView: View {
    let table: BlockTable
    let maxWidth: CGFloat
    let actions: PostActions
    let images: GalleryImages
    @Environment(\.postTheme) private var theme
    @Environment(\.dynamicTypeSize) private var typeSize

    var body: some View {
        let layout = columnLayout()
        let columns = layout.widths.count
        let width = CGFloat(layout.total)
        let grid = Grid(horizontalSpacing: 0, verticalSpacing: 0) {
            ForEach(table.rows.indices, id: \.self) { r in
                GridRow {
                    let cells = table.rows[r].cells
                    ForEach(cells.indices, id: \.self) { c in
                        let cell = cells[c]
                        let cellWidth = CGFloat(layout.cellWidth(index: Int32(c), cells: Int32(cells.count)))
                        VStack(spacing: 0) {
                            ForEach(cell.blocks.indices, id: \.self) { b in
                                BlockView(
                                    block: inherit(cell.blocks[b], BlockStyle(align: .center, justify: false, phishy: false)),
                                    maxWidth: cellWidth - 20,
                                    actions: actions,
                                    images: images
                                )
                            }
                        }
                        .environment(\.postTheme, cellTheme(header: cell.header))
                        .padding(10)
                        .frame(width: cellWidth)
                        .frame(maxHeight: .infinity)
                        .background(cell.header ? theme.muted : theme.tableRow)
                        .border(theme.tableBorder, width: 0.5)
                        // a short row's last cell spans the columns it lacks
                        .gridCellColumns(c == cells.count - 1 ? max(1, columns - cells.count + 1) : 1)
                    }
                }
            }
        }
        .frame(width: width)
        // A horizontal ScrollView takes the height its content reports on the first pass, before wrapped cells
        // have measured; the grid then outgrows it and is centred, clipping the header and last rows.
        .fixedSize(horizontal: false, vertical: true)
        Group {
            if layout.scroll {
                ScrollView(.horizontal, showsIndicators: false) { grid }.accessibilityIdentifier("table-scroll")
            } else {
                grid
            }
        }
        .padding(.vertical, 6)
    }

    /// Each column fits its longest word (`TableLayout`), measured as it is drawn: header cells bold 14 (RN th),
    /// headings at their size, code monospaced, chips as the `ChipAttachment` pill. Kept per table, width and text size:
    /// `body` runs again on every update, and a long table has many words.
    private func columnLayout() -> TableLayout.Result {
        let key = TableLayoutCache.Key(table: ObjectIdentifier(table), maxWidth: maxWidth, typeSize: typeSize,
                                       bodySize: theme.bodySize, bodyBold: theme.bodyBold)
        if let hit = TableLayoutCache.shared.get(key, table: table) { return hit }
        let contentSize = UIContentSizeCategory(typeSize)
        // slack 2 as on Android: no word sits on its column's exact edge
        let result = TableLayout.shared.layout(table: table, maxWidth: Double(maxWidth), minColumn: Double(maxWidth / 3 - 12),
                                               padding: 20, slack: 2) { word in
            KotlinDouble(value: Double(measure(word, contentSize)))
        }
        TableLayoutCache.shared.set(result, for: key, table: table)
        return result
    }

    private func measure(_ word: TableLayout.Word, _ contentSize: UIContentSizeCategory) -> CGFloat {
        if word.kind == TableLayout.Kind.mention || word.kind == TableLayout.Kind.tag {
            let font = UIFont.systemFont(ofSize: InlineTextBuilder.scaled(12, contentSize))
            return ChipAttachment.width(label: word.text, font: font, avatar: word.kind == TableLayout.Kind.mention)
        } else {
            let level = Int(word.heading)
            let size = level > 0 ? theme.headingSizes[level - 1] : (word.header ? 14 : theme.bodySize)
            let scaled = InlineTextBuilder.scaled(size, contentSize)
            let weight: UIFont.Weight = word.bold || theme.bodyBold ? .bold : .regular
            func width(_ text: String, _ font: UIFont) -> CGFloat { ceil((text as NSString).size(withAttributes: [.font: font]).width) }
            let body = UIFont.systemFont(ofSize: scaled, weight: weight)
            guard word.kind == TableLayout.Kind.code else { return width(word.text, body) }
            // a word partly in code: each part in the font it is drawn in
            return width(word.prose, body) + width(word.mono, UIFont.monospacedSystemFont(ofSize: scaled, weight: weight))
        }
    }

    /// RN th: bold 14 on $darkIconColor.
    private func cellTheme(header: Bool) -> PostTheme {
        var t = noSpacing(theme)
        if header {
            t.bodySize = 14
            t.bodyBold = true
        }
        return t
    }
}

/// Column widths of the tables on screen (`TableView.columnLayout`). Keyed by the table's identity; the entry keeps the
/// table weakly and counts only while it is the same object, so a new table at a reused address is measured afresh.
@MainActor
final class TableLayoutCache {
    static let shared = TableLayoutCache()

    struct Key: Hashable {
        let table: ObjectIdentifier
        let maxWidth: CGFloat
        let typeSize: DynamicTypeSize
        let bodySize: CGFloat
        let bodyBold: Bool
    }

    private struct Entry {
        weak var table: BlockTable?
        let result: TableLayout.Result
    }

    private var entries: [Key: Entry] = [:]

    func get(_ key: Key, table: BlockTable) -> TableLayout.Result? {
        guard let entry = entries[key], entry.table === table else { return nil }
        return entry.result
    }

    func set(_ result: TableLayout.Result, for key: Key, table: BlockTable) {
        if entries.count > 200 { entries = entries.filter { $0.value.table != nil } }
        if entries.count > 200 { entries.removeAll() }
        entries[key] = Entry(table: table, result: result)
    }
}

/// A 3Speak video block with no thumbnail in the body or metadata (#3787): asks 3Speak for one
/// (`SpeakThumbnailModel`) and draws the video's thumbnail once it comes; the play button shows meanwhile.
struct SpeakVideoThumbView: View {
    let embedUrl: String
    let maxWidth: CGFloat
    let onTap: () -> Void
    @Environment(\.speakThumbnailModels) private var models

    var body: some View {
        if let models {
            SpeakVideoThumbLoader(make: models, embedUrl: embedUrl, maxWidth: maxWidth, onTap: onTap)
                .id(embedUrl)
        } else {
            // a host without the app's environment (tests, previews): the play button alone, as before
            VideoThumbView(thumbnail: nil, maxWidth: maxWidth, threeSpeak: true, onTap: onTap)
        }
    }
}

private struct SpeakVideoThumbLoader: View {
    @StateObject private var observed: Observed<SpeakThumbnailState>
    let maxWidth: CGFloat
    let onTap: () -> Void

    init(make: @escaping (String) -> SpeakThumbnailModel, embedUrl: String, maxWidth: CGFloat, onTap: @escaping () -> Void) {
        // the autoclosure runs once per view identity: one model, closed with the view
        _observed = StateObject(wrappedValue: Observed(make(embedUrl), ownsModel: true))
        self.maxWidth = maxWidth
        self.onTap = onTap
    }

    var body: some View {
        let thumbnail = observed.state.thumbnail
        // UI tests tell 3Speak's thumbnail apart by the identifier; VoiceOver reads the same label either way
        VideoThumbView(thumbnail: thumbnail, maxWidth: maxWidth, threeSpeak: true, onTap: onTap,
                       identifier: thumbnail == nil ? "video" : "video-speak-thumbnail")
            .onAppear { (observed.model as? SpeakThumbnailModel)?.start() }
    }
}

struct VideoThumbView: View {
    let thumbnail: String?
    let maxWidth: CGFloat
    let threeSpeak: Bool
    let onTap: () -> Void
    var identifier = "video"
    @Environment(\.postTheme) private var theme

    var body: some View {
        ZStack {
            Rectangle().fill(threeSpeak ? Color.clear : theme.muted)
            if let thumbnail {
                LoadedImageView(src: thumbnail, maxWidth: maxWidth, contentMode: threeSpeak ? .scaleAspectFit : .scaleAspectFill) { _ in }
                    .frame(width: maxWidth, height: maxWidth / (threeSpeak ? 4.0 / 3.0 : 16.0 / 9.0))
                    .clipped()
            }
            Circle().fill(theme.text).frame(width: 60, height: 60)
                .overlay(Image(appIcon: .play, filled: true).scaledFont(24).foregroundStyle(theme.background))
        }
        .frame(width: maxWidth, height: maxWidth / (threeSpeak ? 4.0 / 3.0 : 16.0 / 9.0))
        .contentShape(Rectangle())
        .onTapGesture(perform: onTap)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(ReadingUiCopy.shared.PLAY)
        .accessibilityAddTraits([.isButton, .startsMediaSession])
        .accessibilityAction { onTap() }
        .accessibilityIdentifier(identifier)
        .padding(.vertical, 6)
    }
}

struct ImageGridView: View {
    let grid: BlockImageGrid
    let maxWidth: CGFloat
    let actions: PostActions
    let images: GalleryImages
    @Environment(\.postTheme) private var theme
    @Environment(\.displayScale) private var displayScale

    /// A wave's image set (RN `wave-image-grid`, #3787): one image at a time in a 16:9 frame, swiped sideways with page
    /// dots, so a wave with several images stays compact. A tap opens the gallery at that image. "Show Images" off:
    /// one placeholder that reveals the whole set.
    var body: some View {
        let height = maxWidth * 9 / 16
        // read from the observed set, not kept: a set revealed elsewhere shows here too, a changed set asks again
        let hidden = !actions.showImages && !grid.images.allSatisfy { RevealedImages.shared.isRevealed($0.src) }
        Group {
            if hidden {
                HiddenImageView(width: maxWidth, height: height) {
                    grid.images.forEach { RevealedImages.shared.reveal($0.src) }
                }
            } else {
                ImageCarousel(count: grid.images.count, width: maxWidth, height: height, identifier: "image-set") { i in
                    let img = grid.images[i]
                    LoadedImageView(src: bodyImageURL(img.src, points: maxWidth, scale: displayScale),
                                    fallback: bodyImageURL(img.src, points: maxWidth, scale: displayScale, avif: false), maxWidth: maxWidth,
                                    contentMode: .scaleAspectFill) { _ in }
                        .background(theme.placeholder)
                        .contentShape(Rectangle())
                        .onTapGesture { actions.openGallery(img.src, images) }
                        .accessibilityAddTraits([.isImage, .isButton])
                        .accessibilityAction { actions.openGallery(img.src, images) }
                }
                .clipShape(RoundedRectangle(cornerRadius: 12))
            }
        }
        .padding(.top, 4)
    }
}

struct DetailsView: View {
    let details: BlockDetails
    let maxWidth: CGFloat
    let actions: PostActions
    let images: GalleryImages
    @State private var open = false
    @Environment(\.postTheme) private var theme

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            HStack(spacing: 4) {
                Image(appIcon: open ? .expand : .chevronRight).imageScale(.small).accessibilityHidden(true)
                // Summary as plain text: the whole row is the toggle, so its chips are not separate targets.
                Text(PlainTextKt.plainText(details.summary)).bold()
            }
            .foregroundStyle(theme.text)
            .padding(.vertical, 4)
            .frame(minHeight: minTapTarget)
            .contentShape(Rectangle())
            .onTapGesture { open.toggle() }
            .accessibilityElement(children: .combine)
            .accessibilityAddTraits(.isButton)
            .accessibilityAction { open.toggle() }
            if open {
                ForEach(blockIDs(details.blocks), id: \.self) { id in let i = id.index
                    BlockView(block: details.blocks[i], maxWidth: maxWidth, actions: actions, images: images)
                }
            }
        }
        .padding(.vertical, 6)
    }
}

/// Image at its natural size, capped at the column width and never upscaled; full width at 16:9 until
/// the bitmap is known. Same rules as the RN AutoHeightImage and the Compose ImageView. Rounded 8,
/// `$primaryLightBackground` until loaded, GIF badge on animated images, and with "Show images" off a
/// same-size placeholder that loads only this image on tap.
struct RemoteImageView: View {
    let src: String
    let maxWidth: CGFloat
    let showImages: Bool
    let onTap: () -> Void
    @State private var natural: CGSize?
    @State private var animated = false
    @Environment(\.postTheme) private var theme
    @Environment(\.displayScale) private var displayScale

    var body: some View {
        let size: CGSize = {
            guard let natural, natural.width > 0 else { return CGSize(width: maxWidth, height: maxWidth * 9 / 16) }
            let w = min(maxWidth, natural.width)
            return CGSize(width: w, height: w * natural.height / natural.width)
        }()
        if !showImages && !RevealedImages.shared.isRevealed(src) {
            // No LoadedImageView exists yet, so nothing is requested until the user asks.
            HiddenImageView(width: size.width, height: size.height) { RevealedImages.shared.reveal(src) }
                .padding(.vertical, 4)
        } else {
            // the column width, not the loaded size, so the URL never changes once the image is in
            LoadedImageView(src: bodyImageURL(src, points: maxWidth, scale: displayScale),
                            fallback: bodyImageURL(src, points: maxWidth, scale: displayScale, avif: false), maxWidth: maxWidth) { loaded in
                natural = loaded.naturalSize
                animated = loaded.animated
            }
            .frame(width: size.width, height: size.height)
            .background(natural == nil ? theme.placeholder : .clear)
            .overlay(alignment: .bottomLeading) {
                if animated { GifBadge() }
            }
            .clipShape(RoundedRectangle(cornerRadius: theme.imageRadius))
            .contentShape(Rectangle())
            .onTapGesture(perform: onTap)
            .accessibilityElement(children: .contain)
            .accessibilityAddTraits([.isImage, .isButton])
            .accessibilityIdentifier("image")
            .padding(.vertical, 4)
        }
    }
}

/// The proxy size web loads for a body image drawn `points` wide (`ImageProxy.bodyVariant`): AVIF, which iOS
/// decodes, and the WebP of the same size as the fallback when an AVIF fails to load or decode. `scale` is the
/// display's (`\.displayScale`), which differs between screens (iPhone Duo's two displays, external screens).
func bodyImageURL(_ src: String, points: CGFloat, scale: CGFloat, avif: Bool = true) -> String {
    BodyImageURLs.shared.url(src, widthPx: Int32((points * scale).rounded()), avif: avif)
}

/// The body image URLs worked out so far (`ImageProxy.bodyVariant`), one per source, width and format. SwiftUI runs an
/// image's body on every layout pass, and working a URL out parses it and base58-encodes it for five widths: done in
/// every pass for every image of a long post, it hung the main thread on the back button (Sentry ECENCY-MOBILE-3ZB).
/// Android keeps the URL with `remember(src, widthPx, avif)`. NSCache is thread safe and gives memory back.
final class BodyImageURLs: @unchecked Sendable {
    /// The one the views use; replaceable in tests.
    nonisolated(unsafe) static var shared = BodyImageURLs()
    private let make: (String, Int32, Bool) -> String
    private let cache = NSCache<NSString, NSString>()

    init(make: @escaping (String, Int32, Bool) -> String = { ImageProxy.companion.bodyVariant(src: $0, widthPx: $1, avif: $2) }) {
        self.make = make
        cache.countLimit = 2048
    }

    func url(_ src: String, widthPx: Int32, avif: Bool) -> String {
        let key = "\(avif ? 1 : 0) \(widthPx) \(src)" as NSString
        if let known = cache.object(forKey: key) { return known as String }
        let url = make(src, widthPx, avif)
        cache.setObject(url as NSString, forKey: key)
        return url
    }
}

/// RN AutoHeightImage's badge on animated images.
struct GifBadge: View {
    var body: some View {
        Text("GIF")
            .scaledFont(9, weight: .bold, relativeTo: .caption2)
            .foregroundStyle(.white)
            .padding(.horizontal, 3)
            .padding(.vertical, 1)
            .background(Color.black.opacity(0.5), in: RoundedRectangle(cornerRadius: 3))
            .padding(6)
            .accessibilityIdentifier("gif")
    }
}

/// RN HiddenImagePlaceholder: same box as the image, dashed `$borderTopColor` outline, icon and label.
struct HiddenImageView: View {
    let width: CGFloat
    let height: CGFloat
    let onReveal: () -> Void
    @Environment(\.postTheme) private var theme

    var body: some View {
        let compact = height < 72
        Button(action: onReveal) {
            VStack(spacing: 6) {
                Image(appIcon: .image).font(.system(size: compact ? 18 : 24)).accessibilityHidden(true)
                if !compact {
                    // the box is the image's size: large text shrinks to fit it rather than spilling out
                    Text(UiCopy.shared.TAP_TO_LOAD_IMAGE).scaledFont(12, relativeTo: .caption).multilineTextAlignment(.center)
                        .minimumScaleFactor(0.5).padding(.horizontal, 8)
                }
            }
            .foregroundStyle(theme.chipBorder)
            .frame(width: width, height: height)
            .background(theme.placeholder, in: RoundedRectangle(cornerRadius: theme.imageRadius))
            .overlay(RoundedRectangle(cornerRadius: theme.imageRadius).stroke(theme.hiddenBorder, style: StrokeStyle(lineWidth: 1, dash: [3, 3])))
        }
        .buttonStyle(.plain)
        .accessibilityLabel(UiCopy.shared.TAP_TO_LOAD_IMAGE)
        .accessibilityIdentifier("image-hidden")
    }
}

/// UIImageView host, so animated GIFs play (SwiftUI's Image shows only the first frame).
struct LoadedImageView: UIViewRepresentable {
    let src: String
    /// Loaded when `src` fails to load or decode (the WebP of an AVIF body variant); nil or `src` itself: none.
    var fallback: String? = nil
    /// Widest the image is drawn, in points; it is decoded at this width times the display's scale.
    let maxWidth: CGFloat
    var contentMode: UIView.ContentMode = .scaleAspectFill
    let onLoad: (LoadedImage) -> Void

    func makeUIView(context: Context) -> UIImageView {
        let view = UIImageView()
        view.contentMode = contentMode
        view.clipsToBounds = true
        // photos keep their colours under Smart Invert
        view.accessibilityIgnoresInvertColors = true
        view.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
        view.setContentCompressionResistancePriority(.defaultLow, for: .vertical)
        view.setContentHuggingPriority(.defaultLow, for: .horizontal)
        view.setContentHuggingPriority(.defaultLow, for: .vertical)
        return view
    }

    func updateUIView(_ view: UIImageView, context: Context) {
        let coordinator = context.coordinator
        coordinator.onLoad = onLoad
        // in steps of 256 px: a window resizing through many widths (a fold) asks for a few decodes, not one per width
        let maxPixel = Self.pixelStep(maxWidth * context.environment.displayScale)
        // the same image drawn wider (a window that unfolded, a display with a higher scale) is decoded again,
        // sharper; narrower keeps the decode it has
        let sameSrc = coordinator.src == src
        guard !sameSrc || maxPixel > coordinator.maxPixel + 0.5 else { return }
        coordinator.src = src
        coordinator.maxPixel = maxPixel
        let src = self.src
        let fallback = self.fallback == src ? nil : self.fallback
        // Rows scrolling back in are drawn from the decoded cache at once, without a flash.
        if let hit = ImageLoader.shared.cached(src, maxPixel: maxPixel) ?? fallback.flatMap({ ImageLoader.shared.cached($0, maxPixel: maxPixel) }) {
            view.image = hit.image
            DispatchQueue.main.async { coordinator.onLoad?(hit) }
            return
        }
        // a new image clears the old one; a sharper decode of the same one keeps it until it is ready
        if !sameSrc { view.image = nil }
        Task { @MainActor [weak view, weak coordinator] in
            var loaded = await ImageLoader.shared.load(src, maxPixel: maxPixel)
            // a different URL, so the failure remembered for `src` does not block it
            if loaded == nil, let fallback, coordinator?.src == src {
                loaded = await ImageLoader.shared.load(fallback, maxPixel: maxPixel)
            }
            guard let loaded, let view, let coordinator, coordinator.src == src, coordinator.maxPixel == maxPixel else { return }
            view.image = loaded.image
            coordinator.onLoad?(loaded)
        }
    }

    func sizeThatFits(_ proposal: ProposedViewSize, uiView: UIImageView, context: Context) -> CGSize? {
        CGSize(width: proposal.width ?? 0, height: proposal.height ?? 0)
    }

    func makeCoordinator() -> Coordinator { Coordinator() }

    /// The decode width for [pixels]: the next multiple of 256 (never 0).
    static func pixelStep(_ pixels: CGFloat) -> CGFloat { max(256, (pixels / 256).rounded(.up) * 256) }

    final class Coordinator {
        var src: String?
        var maxPixel: CGFloat = 0
        var onLoad: ((LoadedImage) -> Void)?
    }
}

private func noSpacing(_ theme: PostTheme) -> PostTheme {
    var t = theme
    t.paragraphSpacing = 0
    return t
}

/// Containers pass their alignment down to text children that do not set their own.
private func inherit(_ block: any Block, _ style: BlockStyle) -> any Block {
    let base = BlockStyle.companion.Default
    if let p = block as? BlockParagraph, p.style == base { return p.doCopy(inlines: p.inlines, style: style) }
    if let h = block as? BlockHeading, h.style == base { return h.doCopy(level: h.level, inlines: h.inlines, style: style) }
    return block
}

/// Every image in document order, for the gallery viewer (the shared core's walk, as on Android).
func collectImages(_ blocks: [any Block]) -> [String] {
    PlainTextKt.imageUrls(blocks)
}

extension BlockStyle {
    /// Resolved in the body's direction ([direction], the environment's): no alignment is the body's start, `End`
    /// (HTML right) the right edge and `Left` the left edge whatever the body's direction is.
    func frameAlignment(_ direction: LayoutDirection) -> Alignment {
        Alignment(horizontal: horizontal(direction), vertical: .center)
    }

    func horizontal(_ direction: LayoutDirection) -> HorizontalAlignment {
        let rtl = direction == .rightToLeft
        if align == .center { return .center }
        if align == .end { return rtl ? .leading : .trailing }
        if align == .left { return rtl ? .trailing : .leading }
        return .leading
    }
}

// MARK: - 3Speak thumbnails (#3787)

private struct SpeakThumbnailModelsKey: EnvironmentKey {
    static let defaultValue: ((String) -> SpeakThumbnailModel)? = nil
}

extension EnvironmentValues {
    /// Makes the thumbnail model of a 3Speak video block with none (`env.speakThumbnailModel`); nil (previews, tests
    /// without it) draws the play button alone.
    var speakThumbnailModels: ((String) -> SpeakThumbnailModel)? {
        get { self[SpeakThumbnailModelsKey.self] }
        set { self[SpeakThumbnailModelsKey.self] = newValue }
    }
}

// MARK: - Post link cards (#3705)

private struct PostLinkCardsKey: EnvironmentKey {
    static let defaultValue: Observed<PostLinkCardsState>? = nil
}

extension EnvironmentValues {
    /// The session's post link cards (`env.postLinkCards`); nil (previews, tests without it) draws the plain card.
    var postLinkCards: Observed<PostLinkCardsState>? {
        get { self[PostLinkCardsKey.self] }
        set { self[PostLinkCardsKey.self] = newValue }
    }
}

/// A link to another post: the linked post's title, the start of its text and its thumbnail, read once the card shows
/// (the linking post's `links_meta` text until then); author and permlink when there is neither. The card is at least
/// the thumbnail's height; the thumbnail follows "Show images". As Android's `PostPreviewCard`.
struct PostLinkCardView: View {
    let preview: BlockPostPreview
    let actions: PostActions
    @Environment(\.postLinkCards) private var cards

    var body: some View {
        if let cards {
            ReadCard(preview: preview, actions: actions, cards: cards)
        } else {
            PostLinkCardContent(preview: preview, card: preview.card, actions: actions)
        }
    }

    private struct ReadCard: View {
        let preview: BlockPostPreview
        let actions: PostActions
        @ObservedObject var cards: Observed<PostLinkCardsState>

        var body: some View {
            // the linked post's card once read (the model's, not the whole bridged map), the links_meta text until then
            let model = cards.model as? PostLinkCards
            // a read that ended without a card (missing, muted, untitled) is the plain card, never the links_meta text
            let plain = model?.isPlain(author: preview.author, permlink: preview.permlink) ?? false
            PostLinkCardContent(preview: preview, card: plain ? nil : (model?.card(author: preview.author, permlink: preview.permlink) ?? preview.card), actions: actions)
                .onAppear { model?.shown(author: preview.author, permlink: preview.permlink) }
        }
    }
}

private struct PostLinkCardContent: View {
    let preview: BlockPostPreview
    let card: LinkCard?
    let actions: PostActions
    @Environment(\.postTheme) private var theme
    @ScaledMetric(relativeTo: .body) private var thumb: CGFloat = 64

    var body: some View {
        HStack(spacing: 12) {
            if let image = card?.image, actions.showImages {
                LoadedImageView(src: image, maxWidth: thumb) { _ in }
                    .frame(width: thumb, height: thumb)
                    .background(theme.placeholder)
                    .clipShape(RoundedRectangle(cornerRadius: 6))
                    .accessibilityHidden(true)
                    .accessibilityIdentifier("post-link-thumb")
            }
            VStack(alignment: .leading, spacing: 2) {
                if let card {
                    Text(card.title).scaledFont(15, weight: .bold, relativeTo: .subheadline).foregroundStyle(theme.text).lineLimit(2)
                    if !card.summary.isEmpty {
                        Text(card.summary).scaledFont(13, relativeTo: .footnote).foregroundStyle(theme.text.opacity(0.7)).lineLimit(2)
                    }
                    Text("@\(preview.author)").scaledFont(12, weight: .bold, relativeTo: .caption).foregroundStyle(theme.link).lineLimit(1)
                } else {
                    Text("@\(preview.author)").scaledFont(13, weight: .bold, relativeTo: .footnote).foregroundStyle(theme.link)
                    Text(preview.permlink).scaledFont(14, relativeTo: .subheadline).foregroundStyle(theme.text).lineLimit(2)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        // the thumbnail's height: the least a card is, read or not
        .frame(minHeight: thumb, alignment: .leading)
        .padding(12)
        .overlay(RoundedRectangle(cornerRadius: 8).stroke(theme.chipBorder))
        .contentShape(Rectangle())
        .onTapGesture { actions.onLink(LinkTargetPost(author: preview.author, permlink: preview.permlink)) }
        .accessibilityElement(children: .combine)
        .accessibilityAddTraits(.isButton)
        .accessibilityIdentifier("post-link-card")
        .padding(.vertical, 6)
    }
}
