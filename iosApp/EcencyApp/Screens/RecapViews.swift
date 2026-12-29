import EcencyCore
import SwiftUI
import UIKit

// MARK: The recap's look

/// The recap's own colours (web recap.scss), the same in the light and the dark theme as on web; the screen around a
/// recap follows the app theme.
enum RecapPalette {
    /// The story's outer background and the panels on a page.
    static let navy = Color(hex: 0x081C36)
    /// A page.
    static let page = Color(hex: 0x2D5AA0)
    static let muted = Color(hex: 0xC4D5EF)
    static let eyebrow = Color(hex: 0xD5E2F7)
    static let accent = Color(hex: 0xFFC46B)
    static let button = Color(hex: 0x2D6DCC)
    static let rule = Color(hex: 0x1D3A66)
    /// The banner's month bars.
    static let strip = Color(hex: 0x5D82BD)
    static let cardText = Color(hex: 0x1A2233)
    static let cardSecondary = Color(hex: 0x4A5568)
}

/// The years of a recap, newest first; the selected one filled.
struct RecapYearChips: View {
    let years: [Int32]
    let selected: Int32
    let onSelect: (Int32) -> Void

    var body: some View {
        ChipFlow(spacing: 8) {
            ForEach(years, id: \.self) { year in
                PillButton(label: String(year), filled: year == selected) { onSelect(year) }
                    .accessibilityAddTraits(year == selected ? .isSelected : [])
                    .accessibilityIdentifier("recap-year-\(year)")
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .accessibilityElement(children: .contain)
        .accessibilityLabel(RecapText.shared.YEARS)
    }
}

/// "How we counted" (web how-we-counted.tsx): what each figure means, as a list.
struct RecapCountedList: View {
    let community: Bool
    @Environment(\.appTheme) private var theme

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            ForEach(Array(RecapText.shared.counted(community: community).enumerated()), id: \.offset) { _, line in
                HStack(alignment: .firstTextBaseline, spacing: 8) {
                    Circle().fill(theme.secondary).frame(width: 5, height: 5).accessibilityHidden(true)
                    Text(line).scaledFont(14).foregroundStyle(theme.text).fixedSize(horizontal: false, vertical: true)
                }
            }
        }
    }
}

/// The "How we counted" sheet.
struct RecapCountedSheet: View {
    let community: Bool
    @Environment(\.appTheme) private var theme

    var body: some View {
        FittedSheetScroll {
            VStack(alignment: .leading, spacing: 14) {
                Text(RecapText.shared.HOW_WE_COUNTED).scaledFont(18, weight: .bold).foregroundStyle(theme.text).accessibilityAddTraits(.isHeader)
                RecapCountedList(community: community)
            }
            .padding(20)
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .fittedDetents()
        .accessibilityIdentifier("recap-counted")
    }
}

/// A card for loading, error and "no recap", in the app theme.
private struct RecapNoticeCard<Content: View>: View {
    @ViewBuilder let content: Content
    @Environment(\.appTheme) private var theme

    var body: some View {
        VStack(alignment: .leading, spacing: 8) { content }
            .padding(16)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(theme.lightBackground, in: RoundedRectangle(cornerRadius: 12))
    }
}

/// Loading, error with retry, or the "no recap" card; nil when the recap is there to draw.
struct RecapStateCard: View {
    let isLoading: Bool
    let failed: Bool
    let unavailable: (String, String)?
    let retry: () -> Void
    @Environment(\.appTheme) private var theme

    var body: some View {
        if isLoading {
            RecapNoticeCard {
                HStack(spacing: 10) {
                    ProgressView()
                    Text(RecapText.shared.LOADING).scaledFont(14).foregroundStyle(theme.secondary)
                }
            }
            .accessibilityElement(children: .combine)
            .accessibilityIdentifier("recap-loading")
        } else if failed {
            RecapNoticeCard {
                Text(RecapText.shared.ERROR_TITLE).scaledFont(16, weight: .bold).foregroundStyle(theme.text)
                Text(RecapText.shared.ERROR_TEXT).scaledFont(14).foregroundStyle(theme.secondary)
                Button(RecapText.shared.RETRY, action: retry).buttonStyle(.prominentFill).accessibilityIdentifier("recap-retry")
            }
            .accessibilityElement(children: .contain)
            .accessibilityIdentifier("recap-error")
        } else if let unavailable {
            RecapNoticeCard {
                Text(unavailable.0).scaledFont(16, weight: .bold).foregroundStyle(theme.text).fixedSize(horizontal: false, vertical: true)
                Text(unavailable.1).scaledFont(14).foregroundStyle(theme.secondary).fixedSize(horizontal: false, vertical: true)
            }
            .accessibilityElement(children: .combine)
            .accessibilityIdentifier("recap-unavailable")
        }
    }

    static func pair(_ p: KotlinPair<NSString, NSString>?) -> (String, String)? {
        guard let p, let a = p.first, let b = p.second else { return nil }
        return (String(a), String(b))
    }
}

// MARK: Profile tab

/// The profile's recap model, made when the tab first shows and closed with the profile screen.
@MainActor
final class ProfileRecap: ObservableObject {
    private var observed: Observed<YearRecapState>?

    func recap(env: AppEnvironment, username: String, year: Int32) -> Observed<YearRecapState> {
        if let observed { return observed }
        let made = Observed(env.yearRecapModel(account: username, year: year), ownsModel: true)
        observed = made
        return made
    }
}

#if DEBUG
/// Debug, fake data only (`-openScreen recapStory` / `communityRecap`): what opens by itself for the design shots.
@MainActor
enum RecapDebug {
    static var openStory = false
    static var openCommunity = false
    /// The profile opens scrolled to its tabs, so the recap shows.
    static var pinTabs = false
}
#endif

/// The profile's Recap tab (web recap-page.tsx): the years, then the recap as a stack of pages, with "Play as a story".
struct ProfileRecapTab: View {
    @ObservedObject var recap: Observed<YearRecapState>
    @EnvironmentObject private var app: AppContainer
    @Environment(\.appTheme) private var theme
    @State private var counted = false
    @State private var story = false
    /// What a tap in the story opened: pushed once the story has closed.
    @State private var afterStory: AppScreen?

    private var model: YearRecapModel { recap.model as! YearRecapModel }

    var body: some View {
        let s = recap.state
        let pages = s.pages
        VStack(alignment: .leading, spacing: 14) {
            RecapYearChips(years: s.years.map { $0.int32Value }, selected: s.year) { model.selectYear(year: $0) }
            if s.isLoading || s.error != nil || s.unavailableText != nil {
                RecapStateCard(isLoading: s.isLoading, failed: s.error != nil, unavailable: RecapStateCard.pair(s.unavailableText)) { model.retry() }
            } else if !pages.isEmpty {
                Button { story = true } label: {
                    Label(RecapText.shared.PLAY_STORY, appIcon: .play).frame(maxWidth: .infinity)
                }
                .buttonStyle(.prominentFill)
                .accessibilityIdentifier("recap-play")
                HStack(spacing: 12) {
                    Button(RecapText.shared.HOW_WE_COUNTED) { counted = true }
                        .scaledFont(14, weight: .semibold).accessibilityIdentifier("recap-how-counted")
                    Spacer(minLength: 0)
                }
                if s.yearSoFar {
                    Text(RecapText.shared.YEAR_SO_FAR).scaledFont(13).foregroundStyle(theme.secondary).accessibilityIdentifier("recap-year-so-far")
                }
                ForEach(Array(pages.enumerated()), id: \.offset) { _, page in
                    VStack(alignment: .leading, spacing: 6) {
                        Text(s.voice.chapter(chapter: page.chapter)).scaledFont(15, weight: .bold).foregroundStyle(theme.text)
                            .accessibilityAddTraits(.isHeader)
                        RecapPageView(page: page, state: s, model: model) { app.push($0) }
                            .padding(18)
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .background(RecapPalette.page, in: RoundedRectangle(cornerRadius: 16))
                            .environment(\.colorScheme, .dark)
                    }
                    .accessibilityElement(children: .contain)
                    .accessibilityIdentifier("recap-page-\(page.chapter.name)")
                }
            }
        }
        .padding(16)
        .frame(maxWidth: .infinity, alignment: .leading)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("recap-tab-content")
        .onAppear {
            model.start()
            #if DEBUG
            if app.options.fakeData, RecapDebug.openStory { RecapDebug.openStory = false; story = true }
            #endif
        }
        .themedSheet(isPresented: $counted) { RecapCountedSheet(community: false) }
        .themedFullScreenCover(isPresented: $story, onDismiss: {
            if let screen = afterStory {
                afterStory = nil
                app.push(screen)
            }
        }) {
            RecapStoryView(recap: recap) { screen in
                afterStory = screen
                story = false
            } close: { story = false }
        }
    }
}

// MARK: Story

/// The story's tap zones (web recap-story.tsx): the third at the end turns forward, the one at the start back, as the
/// buttons under them.
enum RecapStoryTap {
    /// +1, -1 or 0 for a tap at [x], from the left, across [width].
    static func turn(x: CGFloat, width: CGFloat, direction: LayoutDirection) -> Int {
        guard width > 0 else { return 0 }
        let forward = direction == .rightToLeft ? -1 : 1
        if x > width * 2 / 3 { return forward }
        if x < width / 3 { return -forward }
        return 0
    }
}

/// The recap as a story (web recap-story.tsx): one page at a time over the whole screen, progress at the top, buttons
/// and the screen's thirds turn pages; it stops at both ends and never turns by itself. A swipe down closes it.
struct RecapStoryView: View {
    @ObservedObject var recap: Observed<YearRecapState>
    /// A link in a page: the story closes and this opens.
    let open: (AppScreen) -> Void
    let close: () -> Void
    @State private var index = 0
    @Environment(\.layoutDirection) private var direction

    private var model: YearRecapModel { recap.model as! YearRecapModel }

    var body: some View {
        let s = recap.state
        let pages = s.pages
        let count = Int32(pages.count)
        let i = Int(RecapStory.shared.clamp(index: Int32(index), count: count))
        GeometryReader { geo in
            VStack(spacing: 12) {
                HStack(spacing: 4) {
                    ForEach(0..<pages.count, id: \.self) { k in
                        Capsule().fill(k <= i ? Color.white : Color.white.opacity(0.3)).frame(height: 3)
                    }
                }
                .accessibilityHidden(true)
                HStack {
                    Text(RecapText.shared.storyLabel(name: s.account, year: s.year)).scaledFont(13, weight: .semibold)
                        .foregroundStyle(RecapPalette.muted).lineLimit(1)
                    Spacer(minLength: 8)
                    Button(action: close) {
                        Image(appIcon: .close).scaledFont(18, weight: .bold).foregroundStyle(.white)
                            .frame(width: 44, height: 44).contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(RecapText.shared.CLOSE_STORY)
                    .accessibilityIdentifier("recap-story-close")
                }
                if i < pages.count {
                    ScrollView {
                        RecapPageView(page: pages[i], state: s, model: model, open: open)
                            .padding(20)
                            .frame(maxWidth: .infinity, alignment: .leading)
                    }
                    .background(RecapPalette.page, in: RoundedRectangle(cornerRadius: 20))
                    // the thirds of the screen turn pages, also under a short page; links and controls on the page
                    // take their own taps
                    .contentShape(Rectangle())
                    .gesture(SpatialTapGesture(coordinateSpace: .named("recap-story")).onEnded { tap in
                        turn(RecapStoryTap.turn(x: tap.location.x, width: geo.size.width, direction: direction), count: count)
                    })
                    .id(i)
                    .accessibilityElement(children: .contain)
                    .accessibilityIdentifier("recap-page-\(pages[i].chapter.name)")
                }
                HStack {
                    Button { turn(-1, count: count) } label: {
                        Image(appIcon: .chevronLeft).scaledFont(18, weight: .bold).frame(width: 44, height: 44).contentShape(Rectangle())
                    }
                    .disabled(i == 0)
                    .accessibilityLabel(RecapText.shared.STORY_PREV)
                    .accessibilityIdentifier("recap-story-prev")
                    Spacer()
                    Text(RecapText.shared.position(index: Int32(i), count: count)).scaledFont(14, weight: .semibold).foregroundStyle(.white)
                        .monospacedDigit()
                        .accessibilityIdentifier("recap-story-position")
                    Spacer()
                    Button { turn(1, count: count) } label: {
                        Image(appIcon: .chevronRight).scaledFont(18, weight: .bold).frame(width: 44, height: 44).contentShape(Rectangle())
                    }
                    .disabled(i >= pages.count - 1)
                    .accessibilityLabel(RecapText.shared.STORY_NEXT)
                    .accessibilityIdentifier("recap-story-next")
                }
                .buttonStyle(.plain)
                .foregroundStyle(.white)
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 8)
            .coordinateSpace(.named("recap-story"))
        }
        .background(RecapPalette.navy.ignoresSafeArea())
        .environment(\.colorScheme, .dark)
        // a swipe down closes, as a sheet would
        .simultaneousGesture(DragGesture(minimumDistance: 30).onEnded { drag in
            if drag.translation.height > 120, abs(drag.translation.height) > abs(drag.translation.width) * 2 { close() }
        })
        .onChange(of: pages.count) { _, n in index = Int(RecapStory.shared.clamp(index: Int32(index), count: Int32(n))) }
        .accessibilityElement(children: .contain)
        .accessibilityLabel(RecapText.shared.storyLabel(name: s.account, year: s.year))
        .accessibilityIdentifier("recap-story")
    }

    private func turn(_ step: Int, count: Int32) {
        if step > 0 { index = Int(RecapStory.shared.next(index: Int32(index), count: count)) }
        if step < 0 { index = Int(RecapStory.shared.previous(index: Int32(index), count: count)) }
    }
}

// MARK: Pages

/// One page of the recap, the same in the profile's stack and in the story (web recap-screens.tsx).
struct RecapPageView: View {
    let page: RecapPage
    let state: YearRecapState
    let model: YearRecapModel
    let open: (AppScreen) -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            if let p = page as? RecapPage.Intro {
                eyebrow(p.eyebrow)
                title(p.title)
                muted(p.text)
                if !p.chips.isEmpty {
                    ChipFlow(spacing: 8) {
                        ForEach(p.chips, id: \.self) { chip in
                            Text(chip).scaledFont(13, weight: .semibold).foregroundStyle(.white)
                                .padding(.horizontal, 12).padding(.vertical, 6)
                                .background(RecapPalette.navy, in: Capsule())
                        }
                    }
                }
            } else if let p = page as? RecapPage.Writing {
                eyebrow(p.eyebrow)
                hero(p.hero, line: p.heroLine)
                if let book = p.bookLine { Text(book).scaledFont(15, weight: .semibold).foregroundStyle(RecapPalette.accent) }
                RecapFigures(figures: p.figures)
                post(p.topPostLabel, p.topPost)
                if let busiest = p.busiest { muted(busiest) }
            } else if let p = page as? RecapPage.People {
                eyebrow(p.eyebrow)
                Text(p.line).scaledFont(20, weight: .bold).foregroundStyle(.white).fixedSize(horizontal: false, vertical: true)
                rows(p.people, id: "recap-person", at: true) { open(AppScreenProfile(author: $0, section: "")) }
                if !p.places.isEmpty {
                    label(p.placesLabel)
                    rows(p.places, id: "recap-place", at: false) { open(AppScreenCommunity(name: $0, filter: "")) }
                }
            } else if let p = page as? RecapPage.Rewards {
                eyebrow(p.eyebrow)
                hero(p.hero, line: p.heroLine)
                RecapFigures(figures: p.figures)
                muted(p.note)
            } else if let p = page as? RecapPage.Persona {
                eyebrow(p.eyebrow)
                Text(p.name).scaledFont(34, weight: .black).foregroundStyle(RecapPalette.accent).fixedSize(horizontal: false, vertical: true)
                Text(p.text).scaledFont(16).foregroundStyle(.white).fixedSize(horizontal: false, vertical: true)
                ForEach(Array(p.badges.enumerated()), id: \.offset) { _, badge in
                    HStack(spacing: 12) {
                        Text(badge.value).scaledFont(22, weight: .black).foregroundStyle(RecapPalette.accent)
                        Text(badge.label).scaledFont(14).foregroundStyle(RecapPalette.muted).fixedSize(horizontal: false, vertical: true)
                        Spacer(minLength: 0)
                    }
                    .padding(12)
                    .background(RecapPalette.navy, in: RoundedRectangle(cornerRadius: 12))
                    .accessibilityElement(children: .combine)
                }
            } else if let p = page as? RecapPage.Year {
                eyebrow(p.eyebrow)
                title(p.title)
                RecapFigures(figures: p.figures)
                post(p.highlightLabel, p.topPost)
                if let next = p.next { muted(next) }
            } else if let p = page as? RecapPage.Share {
                eyebrow(p.eyebrow)
                RecapShareView(page: p, state: state, model: model, open: open)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    private func eyebrow(_ text: String) -> some View {
        Text(text.localizedUppercase).scaledFont(12, weight: .bold).foregroundStyle(RecapPalette.eyebrow).tracking(0.6)
            .fixedSize(horizontal: false, vertical: true)
    }

    private func title(_ text: String) -> some View {
        Text(text).scaledFont(28, weight: .heavy).foregroundStyle(.white).fixedSize(horizontal: false, vertical: true)
            .accessibilityAddTraits(.isHeader)
    }

    private func muted(_ text: String) -> some View {
        Text(text).scaledFont(15).foregroundStyle(RecapPalette.muted).fixedSize(horizontal: false, vertical: true)
    }

    private func label(_ text: String) -> some View {
        Text(text).scaledFont(14, weight: .bold).foregroundStyle(RecapPalette.eyebrow).padding(.top, 4)
    }

    @ViewBuilder private func hero(_ hero: String?, line: String?) -> some View {
        VStack(alignment: .leading, spacing: 2) {
            if let hero {
                Text(hero).scaledFont(56, weight: .black).foregroundStyle(.white).minimumScaleFactor(0.5).lineLimit(1)
            }
            if let line {
                Text(line).scaledFont(15).foregroundStyle(RecapPalette.muted).fixedSize(horizontal: false, vertical: true)
            }
        }
        .accessibilityElement(children: .combine)
    }

    @ViewBuilder private func post(_ label: String, _ row: RecapPostRow?) -> some View {
        if let row {
            self.label(label)
            Button { open(AppScreenPost(author: row.author, permlink: row.permlink)) } label: {
                VStack(alignment: .leading, spacing: 4) {
                    Text(row.title).scaledFont(16, weight: .bold).foregroundStyle(RecapPalette.cardText).multilineTextAlignment(.leading)
                        .fixedSize(horizontal: false, vertical: true)
                    Text(row.detail).scaledFont(13).foregroundStyle(RecapPalette.cardSecondary)
                    if let community = row.community {
                        Text(community).scaledFont(12, weight: .semibold).foregroundStyle(RecapPalette.cardSecondary)
                    }
                }
                .padding(14)
                .frame(maxWidth: .infinity, alignment: .leading)
                .background(Color.white, in: RoundedRectangle(cornerRadius: 12))
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityIdentifier("recap-top-post")
        }
    }

    private func rows(_ rows: [RecapRow], id: String, at: Bool, tap: @escaping (String) -> Void) -> some View {
        VStack(spacing: 8) {
            ForEach(Array(rows.enumerated()), id: \.offset) { _, row in
                Button { tap(row.name) } label: {
                    HStack(spacing: 10) {
                        Text(at ? "@\(row.name)" : row.name).scaledFont(15, weight: .bold).foregroundStyle(.white)
                        Spacer(minLength: 8)
                        Text(row.detail).scaledFont(13).foregroundStyle(RecapPalette.muted).multilineTextAlignment(.trailing)
                    }
                    .padding(12)
                    .background(RecapPalette.navy, in: RoundedRectangle(cornerRadius: 12))
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityIdentifier("\(id)-\(row.name)")
            }
        }
    }
}

/// Figures as rows: label left, value right, a thin rule between.
struct RecapFigures: View {
    let figures: [RecapFigure]

    var body: some View {
        if !figures.isEmpty {
            VStack(spacing: 0) {
                ForEach(Array(figures.enumerated()), id: \.offset) { k, figure in
                    if k > 0 { RecapPalette.rule.frame(height: 1).accessibilityHidden(true) }
                    AdaptiveStack {
                        Text(figure.label).scaledFont(15).foregroundStyle(RecapPalette.muted)
                        Spacer(minLength: 8)
                        Text(figure.value).scaledFont(17, weight: .bold).foregroundStyle(figure.accent ? RecapPalette.accent : .white)
                    }
                    .padding(.vertical, 10)
                    .accessibilityElement(children: .combine)
                }
            }
            .padding(.horizontal, 14)
            .background(RecapPalette.navy, in: RoundedRectangle(cornerRadius: 12))
        }
    }
}

/// One image share at a time, app-wide (README "Year recap"): the Recap tab and its story share it, and a page that
/// leaves cancels its share, so a slow download never puts a share sheet over another screen.
@MainActor
final class ImageShareGate: ObservableObject {
    @Published private(set) var busy = false
    private var task: Task<Void, Never>?
    private var running: UUID?

    /// Starts a share unless one is on its way (nil then): [load] the image, then [present] it, or [failed]. The token
    /// cancels this share only ([cancel]), also while its presentation waits for a transition.
    @discardableResult
    func start(load: @escaping () async -> UIImage?, present: @escaping (UIImage, _ stillWanted: @escaping @MainActor () -> Bool) -> Void, failed: @escaping () -> Void) -> UUID? {
        guard !busy else { return nil }
        busy = true
        let token = UUID()
        running = token
        task = Task { @MainActor [weak self] in
            let image = await load()
            // cancelled ([cancel]): the page is gone, and the gate was freed then
            guard !Task.isCancelled else { return }
            guard let self else { return }
            self.busy = false
            self.task = nil
            guard let image else {
                self.running = nil
                return failed()
            }
            // the token stays this share's until its sheet is up: a presentation that waits for a transition
            // (SystemShare) asks [stillWanted] first, false once its page left ([cancel]) or a later share started
            present(image) { [weak self] in self?.running == token }
        }
        return token
    }

    /// The page that started [token]'s share left: nothing is presented, and the next share may start. Another
    /// page's share is left alone.
    func cancel(_ token: UUID) {
        guard token == running else { return }
        task?.cancel()
        task = nil
        running = nil
        busy = false
    }
}

/// The share page: the card, share and publish buttons, and the owner's "Show on my profile" switch.
struct RecapShareView: View {
    let page: RecapPage.Share
    let state: YearRecapState
    let model: YearRecapModel
    let open: (AppScreen) -> Void
    @EnvironmentObject private var app: AppContainer
    @Environment(\.displayScale) private var displayScale
    @Environment(\.isPaneTop) private var isPaneTop
    /// The share this page started ([ImageShareGate]), dropped when the page leaves.
    @State private var share: UUID?

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            if let card = page.cardUrl {
                Color.clear
                    .aspectRatio(1200.0 / 630.0, contentMode: .fit)
                    .overlay { LoadedImageView(src: card, maxWidth: 400) { _ in } }
                    .background(RecapPalette.navy)
                    .clipShape(RoundedRectangle(cornerRadius: 12))
                    .accessibilityElement()
                    .accessibilityLabel(RecapText.shared.cardAlt(name: state.account, year: state.year))
                    .accessibilityAddTraits(.isImage)
                if let hint = page.cardHint {
                    Text(hint).scaledFont(13).foregroundStyle(RecapPalette.muted).fixedSize(horizontal: false, vertical: true)
                }
            }
            if page.canPublish {
                button(RecapText.shared.PUBLISH_POST, id: "recap-publish") { if let screen = model.publish() { open(screen) } }
            }
            button(RecapText.shared.SHARE_LINK, id: "recap-share-link") { SystemShare.present(page.link) }
            if let card = page.cardUrl {
                button(RecapText.shared.SHARE_CARD, id: "recap-share-card") { shareImage(card) }
            }
            if let story = page.storyUrl {
                button(RecapText.shared.SHARE_STORY, id: "recap-share-story") { shareImage(story) }
            }
            if page.canPublish {
                Text(RecapText.shared.PUBLISH_HINT).scaledFont(13).foregroundStyle(RecapPalette.muted).fixedSize(horizontal: false, vertical: true)
            }
            if page.showsVisibility {
                VStack(alignment: .leading, spacing: 6) {
                    Toggle(isOn: Binding(get: { !state.hidden }, set: { model.setVisible(visible: $0) })) {
                        Text(RecapText.shared.SHOW_ON_PROFILE).scaledFont(15, weight: .semibold).foregroundStyle(RecapPalette.cardText)
                    }
                    .tint(RecapPalette.button)
                    .disabled(state.savingVisibility)
                    .accessibilityIdentifier("recap-visibility")
                    Text(RecapText.shared.SHOW_ON_PROFILE_HINT).scaledFont(13).foregroundStyle(RecapPalette.cardSecondary)
                        .fixedSize(horizontal: false, vertical: true)
                    if state.visibilityFailed {
                        Text(RecapText.shared.HIDE_FAILED).scaledFont(13, weight: .semibold).foregroundStyle(Color(hex: 0xC62828))
                            .fixedSize(horizontal: false, vertical: true)
                            .accessibilityIdentifier("recap-visibility-failed")
                    }
                }
                .padding(14)
                .background(Color.white, in: RoundedRectangle(cornerRadius: 12))
                .environment(\.colorScheme, .light)
            }
        }
        // the page left (the story closed or turned, another year, another screen): its share is dropped
        .onDisappear { if let share { app.imageShares.cancel(share) } }
        // iPhone Duo: a pane keeps the screens under its top one mounted (hidden), so a screen opened over the recap
        // never makes it disappear; its share is dropped all the same
        .onChange(of: isPaneTop) { _, top in if !top, let share { app.imageShares.cancel(share) } }
    }

    private func button(_ title: String, id: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Text(title).scaledFont(15, weight: .bold).foregroundStyle(.white)
                .frame(maxWidth: .infinity, minHeight: 44)
                .background(RecapPalette.button, in: RoundedRectangle(cornerRadius: 10))
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .disabled(app.imageShareBusy && id != "recap-publish" && id != "recap-share-link")
        .accessibilityIdentifier(id)
    }

    /// The card's PNG to the system share sheet as an image; a failed download says so as a toast. One at a time
    /// for the app ([ImageShareGate]), and none after this page left (the story closed, another year, another screen).
    private func shareImage(_ url: String) {
        let ui = app.env.ui
        share = app.imageShares.start(
            load: { await ImageLoader.shared.load(url, maxPixel: 2048)?.image },
            present: { image, stillWanted in SystemShare.present(items: [image], when: stillWanted) },
            failed: { _ = ui.toast(text: RecapText.shared.SHARE_FAILED) },
        )
    }
}

// MARK: Feed banner

/// "Your year is ready" above the feed (web recap-banner.tsx), for the signed-in account in the season.
struct RecapBannerView: View {
    /// Owned by Home (HomeView), which needs to know whether the banner shows before it adds a header row.
    @ObservedObject var banner: Observed<RecapBannerState>
    @EnvironmentObject private var app: AppContainer

    private var model: RecapBannerModel { banner.model as! RecapBannerModel }

    /// Whether there is a banner to draw.
    static func shows(_ state: RecapBannerState) -> Bool { target(state) != nil && state.title != nil }

    /// The account's profile on the recap tab of the offered year.
    static func target(_ state: RecapBannerState) -> AppScreen? {
        guard let year = state.year, let account = state.account else { return nil }
        return AppScreenProfile(author: account, section: "\(ProfileTab.recap.key)/\(year.int32Value)")
    }

    /// Web recap-banner.tsx SKYLINE: bar heights in percent of the strip, a year with a December high (the third from
    /// the end).
    static let skyline: [CGFloat] = [35, 50, 40, 65, 45, 55, 70, 40, 60, 50, 75, 45, 55, 65, 50, 80, 60, 45, 70, 55, 85, 100, 60, 50]

    /// The strip of month bars along the banner's top: 6 pt bars from 12 pt in to the close button (48 pt, so the strip
    /// ends 56 pt from the edge; web's smaller close sits over the last bar), in a 16 pt band 8 pt down.
    static func monthStrip(_ ctx: GraphicsContext, size: CGSize) {
        let inset: CGFloat = 12, end: CGFloat = 56, top: CGFloat = 8, band: CGFloat = 16, bar: CGFloat = 6
        let step = (size.width - inset - end - bar) / CGFloat(skyline.count - 1)
        for (i, h) in skyline.enumerated() {
            let height = band * h / 100
            let rect = CGRect(x: inset + CGFloat(i) * step, y: top + band - height, width: bar, height: height)
            ctx.fill(Path(roundedRect: rect, cornerRadius: bar / 2), with: .color(i == skyline.count - 3 ? RecapPalette.accent : RecapPalette.strip))
        }
    }

    var body: some View {
        VStack(spacing: 0) {
            if let target = Self.target(banner.state), let title = banner.state.title {
                // the Advent banner's frame (#3741, web #2281): its margins, corners, insets and close button, in the
                // recap's colours, with a strip of month bars where Advent hung its lights
                VStack(alignment: .leading, spacing: 4) {
                    Text(title).scaledFont(18, weight: .bold).foregroundStyle(Color.white).accessibilityAddTraits(.isHeader)
                        .fixedSize(horizontal: false, vertical: true)
                    Text(RecapText.shared.BANNER_TEXT).scaledFont(13).foregroundStyle(RecapPalette.muted)
                        .fixedSize(horizontal: false, vertical: true)
                    Button { app.push(target) } label: {
                        Text(RecapText.shared.BANNER_OPEN).scaledFont(14, weight: .bold).foregroundStyle(Color.white)
                            .padding(.horizontal, 18).frame(minHeight: 40)
                            .background(RecapPalette.button, in: Capsule())
                    }
                    .buttonStyle(.plain)
                    .padding(.top, 8)
                    .accessibilityIdentifier("recap-banner-open")
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(.leading, 16).padding(.trailing, 48).padding(.top, 24).padding(.bottom, 16)
                .overlay(alignment: .topTrailing) {
                    Button { model.dismiss() } label: {
                        Image(appIcon: .close).scaledFont(13, weight: .bold).foregroundStyle(Color.white)
                            .frame(width: 26, height: 26).background(Color.white.opacity(0.15), in: Circle())
                            .frame(width: 48, height: 48).contentShape(Circle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(RecapText.shared.BANNER_DISMISS)
                    .accessibilityIdentifier("recap-banner-dismiss")
                }
                .background {
                    Canvas { ctx, size in RecapBannerView.monthStrip(ctx, size: size) }
                        .background(LinearGradient(colors: [RecapPalette.navy, RecapPalette.page], startPoint: .leading, endPoint: .trailing))
                        .accessibilityHidden(true)
                }
                .clipShape(RoundedRectangle(cornerRadius: 16))
                .padding(.horizontal, 12).padding(.top, 12).padding(.bottom, 8)
                .accessibilityElement(children: .contain)
                .accessibilityIdentifier("recap-banner")
            }
        }
    }
}

// MARK: Community

/// A community's year (web community-recap.tsx), in a sheet from the community's Details card.
struct CommunityRecapSheet: View {
    @StateObject private var recap: Observed<CommunityRecapState>
    let open: (AppScreen) -> Void
    @Environment(\.appTheme) private var theme
    @State private var counted = false

    init(env: AppEnvironment, community: String, open: @escaping (AppScreen) -> Void) {
        _recap = StateObject(wrappedValue: Observed(env.communityRecapModel(community: community), ownsModel: true))
        self.open = open
    }

    private var model: CommunityRecapModel { recap.model as! CommunityRecapModel }

    var body: some View {
        let s = recap.state
        FittedSheetScroll {
            VStack(alignment: .leading, spacing: 14) {
                Text(RecapText.shared.TAB).scaledFont(18, weight: .bold).foregroundStyle(theme.text).accessibilityAddTraits(.isHeader)
                RecapYearChips(years: s.years.map { $0.int32Value }, selected: s.year) { model.selectYear(year: $0) }
                if s.isLoading || s.error != nil || s.unavailableText != nil {
                    RecapStateCard(isLoading: s.isLoading, failed: s.error != nil, unavailable: RecapStateCard.pair(s.unavailableText)) { model.retry() }
                } else if let view = s.view {
                    content(view)
                }
                Button(RecapText.shared.HOW_WE_COUNTED) { counted.toggle() }
                    .scaledFont(14, weight: .semibold)
                    .accessibilityValue(counted ? L.Native.Ios.A11yShell.expanded : L.Native.Ios.A11yShell.collapsed)
                    .accessibilityIdentifier("recap-how-counted")
                if counted { RecapCountedList(community: true) }
            }
            .padding(20)
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .fittedDetents()
        .onAppear { model.start() }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("community-recap")
    }

    private func content(_ v: CommunityRecapView) -> some View {
        VStack(alignment: .leading, spacing: 14) {
            Text(v.title).scaledFont(24, weight: .heavy).foregroundStyle(.white).fixedSize(horizontal: false, vertical: true)
            RecapFigures(figures: v.figures)
            if let busiest = v.busiest { Text(busiest).scaledFont(15).foregroundStyle(RecapPalette.muted) }
            if !v.topPosts.isEmpty {
                section(v.topPostsLabel)
                ForEach(v.topPosts, id: \.key) { row in
                    Button { open(AppScreenPost(author: row.author, permlink: row.permlink)) } label: {
                        VStack(alignment: .leading, spacing: 4) {
                            Text(row.title).scaledFont(15, weight: .bold).foregroundStyle(RecapPalette.cardText).multilineTextAlignment(.leading)
                                .fixedSize(horizontal: false, vertical: true)
                            Text(row.detail).scaledFont(13).foregroundStyle(RecapPalette.cardSecondary)
                        }
                        .padding(12)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .background(Color.white, in: RoundedRectangle(cornerRadius: 12))
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityIdentifier("community-recap-post")
                }
            }
            people(v.topAuthorsLabel, v.topAuthors)
            people(v.mostRepliesLabel, v.mostReplies)
        }
        .padding(18)
        .background(RecapPalette.page, in: RoundedRectangle(cornerRadius: 16))
        .environment(\.colorScheme, .dark)
    }

    private func section(_ text: String) -> some View {
        Text(text).scaledFont(14, weight: .bold).foregroundStyle(RecapPalette.eyebrow).padding(.top, 4)
    }

    @ViewBuilder private func people(_ label: String, _ rows: [RecapRow]) -> some View {
        if !rows.isEmpty {
            section(label)
            ForEach(Array(rows.enumerated()), id: \.offset) { _, row in
                Button { open(AppScreenProfile(author: row.name, section: "")) } label: {
                    HStack {
                        Text("@\(row.name)").scaledFont(15, weight: .bold).foregroundStyle(.white)
                        Spacer(minLength: 8)
                        Text(row.detail).scaledFont(13).foregroundStyle(RecapPalette.muted)
                    }
                    .padding(12)
                    .background(RecapPalette.navy, in: RoundedRectangle(cornerRadius: 12))
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityIdentifier("community-recap-person-\(row.name)")
            }
        }
    }
}

// MARK: Avatar flair

extension ShellToolbar {
    /// The signed-in avatar with today's celebration flair (AvatarFlair) drawn round it: the canvas grows so no mark is
    /// clipped and the avatar stays centred. Without a flair the avatar comes back as it is.
    static func withFlair(_ avatar: UIImage, flair: AvatarFlair?, scale: CGFloat) -> UIImage {
        guard let flair, !flair.marks.isEmpty else { return avatar }
        let side = avatar.size.width
        let biggest = flair.marks.map { CGFloat($0.size) }.max() ?? 0
        let pad = (biggest * side / 2).rounded(.up) + 1
        let canvas = side + pad * 2
        let format = UIGraphicsImageRendererFormat.preferred()
        format.scale = scale
        return UIGraphicsImageRenderer(size: CGSize(width: canvas, height: canvas), format: format).image { ctx in
            let cg = ctx.cgContext
            avatar.draw(in: CGRect(x: pad, y: pad, width: side, height: side))
            let c = CGPoint(x: canvas / 2, y: canvas / 2)
            let r = side / 2
            if flair.shape == .bulbs, let string = flair.stringColor {
                cg.setStrokeColor(uiColor(string.int64Value).cgColor)
                cg.setLineWidth(side / 24)
                cg.strokeEllipse(in: CGRect(x: c.x - r, y: c.y - r, width: r * 2, height: r * 2))
            }
            for (k, mark) in flair.marks.enumerated() {
                let a = CGFloat(mark.angle) * .pi / 180
                let at = CGPoint(x: c.x + r * sin(a), y: c.y - r * cos(a))
                let d = CGFloat(mark.size) * side
                let color = uiColor(mark.color)
                cg.saveGState()
                cg.translateBy(x: at.x, y: at.y)
                switch flair.shape {
                case .bulbs:
                    // the cap on the side toward the avatar's centre: rotate so "up" points at the centre
                    cg.rotate(by: a)
                    color.setFill()
                    cg.fillEllipse(in: CGRect(x: -d / 2, y: -d / 2, width: d, height: d))
                    let cap = d * 0.3
                    darker(color).setFill()
                    UIBezierPath(roundedRect: CGRect(x: -cap / 2, y: d / 2 - cap * 0.4, width: cap, height: cap * 0.7), cornerRadius: cap * 0.15).fill()
                default:
                    color.setFill()
                    if k % 2 == 0 {
                        cg.fillEllipse(in: CGRect(x: -d / 2, y: -d / 2, width: d, height: d))
                    } else {
                        cg.rotate(by: .pi / 4)
                        let s = d / sqrt(2)
                        cg.fill(CGRect(x: -s / 2, y: -s / 2, width: s, height: s))
                    }
                }
                cg.restoreGState()
            }
        }
    }

    private static func uiColor(_ argb: Int64) -> UIColor {
        UIColor(red: CGFloat((argb >> 16) & 0xFF) / 255, green: CGFloat((argb >> 8) & 0xFF) / 255,
                blue: CGFloat(argb & 0xFF) / 255, alpha: CGFloat((argb >> 24) & 0xFF) / 255)
    }

    private static func darker(_ color: UIColor) -> UIColor {
        var h: CGFloat = 0, s: CGFloat = 0, b: CGFloat = 0, a: CGFloat = 0
        color.getHue(&h, saturation: &s, brightness: &b, alpha: &a)
        return UIColor(hue: h, saturation: s, brightness: b * 0.6, alpha: a)
    }
}
