import EcencyCore
import SwiftUI

/// One feed (ranked, tag, community or an account's blog) as a lazy list with pull to refresh and
/// infinite scroll. The FeedModel belongs to the `Observed` passed in.
struct FeedListView: View {
    @ObservedObject var feed: Observed<FeedState>
    /// Above the cards (the main feed's proposal card and spotlight).
    var header: AnyView? = nil
    /// After [header], pinned to the top once it reaches it (the community's tabs, #3734).
    var pinned: AnyView? = nil
    /// Start with [header] scrolled away and [pinned] at the top (another tab picked while the header was gone).
    var startPinned = false
    /// Whether [header] has scrolled away, as the reader scrolls.
    var onHeaderGone: ((Bool) -> Void)? = nil
    /// Bumped by a tap on the selected tab or filter above (RN TabbedPosts onTabPress): back to the top.
    var scrollToTop = 0
    @Environment(\.appTheme) private var theme
    @State private var momentum = ScrollMomentum()
    /// Where the drawn cards are (README "Foreground refresh"): the card at the top of the screen stays there when a
    /// quiet refresh puts new cards above it, so nothing moves under a reader who scrolled down.
    @State private var frames = CardFrames()
    @State private var headerHeight: CGFloat = 0
    @StateObject private var filler = PinFillerBox()
    /// `startPinned` was applied: once per list (a tab switch makes a new one), never again on a return to the screen,
    /// which keeps the reader's place.
    @State private var placed = false

    private var model: FeedModel { feed.model as! FeedModel }

    var body: some View {
        let state = feed.state
        GeometryReader { geo in
            ScrollViewReader { proxy in
            ScrollView {
                LazyVStack(spacing: 0, pinnedViews: [.sectionHeaders]) {
                    Color.clear.frame(height: 0).id("feed-top")
                    if let header {
                        header
                            .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { headerHeight = $0 }
                        // another tab picked with the header gone scrolls here: the pinned row right at the top. A row
                        // of its own: the lazy stack unloads the header row once it is far away, and an id inside it
                        // is then not found
                        Color.clear.frame(height: 0).id("feed-header-end")
                    }
                    Section {
                    if state.items.isEmpty {
                        if let error = state.error {
                            ErrorStateView(error: error) { model.retry() }.padding(.top, 80)
                        } else if state.loaded && !state.isLoadingMore {
                            Text(state.emptyText).foregroundStyle(theme.secondary).accessibilityIdentifier("feed-empty").esieAbove(.empty).padding(.top, 80)
                            // the pages read so far were all filtered out (FeedModel.MAX_AUTO_ADVANCE): more may follow
                            if FeedPaging.shouldLoadMoreAtEnd(state) {
                                Button(UiCopy.shared.LOAD_MORE) { model.loadMore() }.padding(.top, 12).accessibilityIdentifier("feed-load-more")
                            }
                        } else {
                            // the first page draws the cards' shape (Motion.swift skeleton)
                            FeedSkeleton().accessibilityIdentifier("feed-loading")
                        }
                    }
                    // Identity is the post key: a card whose votes changed is the same row, updated in place
                    // (hashing whole Kotlin data classes would walk every field on the main thread).
                    ForEach(state.items, id: \.key) { card in
                        PostCardView(card: card, width: geo.size.width, onAppearWithContent: {
                            // The first card drawn with content: the feed's first meaningful paint.
                            _ = PerfMarks.shared.markOnce(event: PerfEvent.shared.FEED_FIRST_CONTENT)
                        }, payoutPost: { model.post(key: card.key) })
                        .onAppear { if FeedPaging.shouldLoadMore(appearing: card, in: state) { model.loadMore() } }
                        .onGeometryChange(for: CGFloat.self) { $0.frame(in: .named("feed-scroll")).minY } action: { y in
                            if let dy = frames.drawn(card.key, at: y, firstKey: feed.state.items.first?.key, atTop: momentum.isAtTop) { momentum.shift(by: dy) }
                        }
                        .onDisappear { frames.gone(card.key) }
                        Rectangle().fill(theme.lightBackground).frame(height: 4)
                    }
                    if !state.items.isEmpty {
                        // Re-created for every page (its id is the page counter), so when a page added no
                        // new cards (all duplicates) and the end is still on screen, the next one is asked for.
                        Color.clear.frame(height: 1)
                            .id("page-\(state.pages)")
                            .onAppear { if FeedPaging.shouldLoadMoreAtEnd(state) { model.loadMore() } }
                        if let error = state.error {
                            InlineErrorRow(error: error) { model.retry() }
                        } else if state.isLoadingMore {
                            ProgressView().padding(24)
                        }
                    }
                    if pinned != nil {
                        // at least a screen under the header: a short or loading feed keeps the row pinned, as X
                        Color.clear.frame(height: filler.height).accessibilityHidden(true)
                    }
                    } header: {
                        if let pinned { pinned }
                    }
                }
                .reportsScrollOffset("feed-scroll")
                .tracksScrollMomentum(momentum)
            }
            // new cards on top: shown at the top; further down the card being read is kept in place (CardFrames)
            .onChange(of: state.items.first?.key) { _, _ in if momentum.isAtTop { proxy.scrollTo("feed-top", anchor: .top) } }
            .accessibilityIdentifier("feed-list")
            .refreshable { await refresh() }
            // RN postsTabContent's ScrollTopPopup (feed, tag and community lists)
            .scrollTopPopup(space: "feed-scroll", id: "feed-scroll-top") { toTop(proxy) }
            .reportsHeaderGone(headerHeight: onHeaderGone == nil ? 0 : headerHeight) { onHeaderGone?($0) }
            .onChange(of: scrollToTop) { _, _ in toTop(proxy) }
            .onAppear {
                guard !placed else { return }
                placed = true
                guard startPinned, pinned != nil, header != nil else { return }
                filler.reserve(viewport: geo.size.height)
                DispatchQueue.main.async {
                    proxy.scrollTo("feed-header-end", anchor: .top)
                    filler.release()
                }
            }
            .onPreferenceChange(ScrollContentHeightKey.self) { h in
                MainActor.assumeIsolated { if let h, pinned != nil { filler.update(content: h, header: headerHeight, viewport: geo.size.height) } }
            }
            .onChange(of: geo.size.height) { _, h in if pinned != nil { filler.resize(viewport: h) } }
            }
        }
        .background(theme.background)
        .onAppear { model.start() }
        .onReturnToForeground { model.start() }
    }

    /// The scroll to top (popup or tab reselect): mid-fling too; a header above the cards shows again.
    private func toTop(_ proxy: ScrollViewProxy) {
        momentum.stop()
        proxy.scrollTo("feed-top", anchor: .top)
    }

    /// Pull to refresh: keeps the spinner until the model finishes (or is closed with the screen).
    @MainActor private func refresh() async {
        try? await model.refreshAndWait()
    }
}

/// When the list asks for the next page. Pure, unit tested.
enum FeedPaging {
    /// Prefetch distance: start loading when one of the last cards appears.
    static let threshold = 3

    static func shouldLoadMore(appearing card: PostCard, in state: FeedState) -> Bool {
        guard canLoadMore(state) else { return false }
        // compared by key: equality of whole cards would compare every field of every card
        let key = card.key
        guard let index = state.items.lastIndex(where: { $0.key == key }) else { return false }
        return index >= state.items.count - threshold
    }

    /// The end of the list is on screen: load on, whether or not the last page added cards.
    static func shouldLoadMoreAtEnd(_ state: FeedState) -> Bool { canLoadMore(state) }

    private static func canLoadMore(_ state: FeedState) -> Bool {
        state.loaded && !state.endReached && !state.isLoadingMore && state.error == nil
    }
}

/// The drawn cards' tops in the list's viewport, by post, and the card at the top of the screen (not observed).
@MainActor final class CardFrames {
    private var minY: [PostKey: CGFloat] = [:]
    /// The list's first card when the frames were last read: another one means new cards went in.
    private var first: PostKey?
    /// The card at the top of the screen in the last layout of the same list.
    private var top: (key: PostKey, y: CGFloat)?
    /// The card that was read before new cards went in above and where it was, while the new layout settles.
    private var held: (key: PostKey, y: CGFloat, until: Date)?

    /// The card [key] is drawn at [y] in a list whose first card is [firstKey]; returns by how much to move the content
    /// so that the card at the top of the screen before new cards went in stays where it was while the layout settles.
    func drawn(_ key: PostKey, at y: CGFloat, firstKey: PostKey?, atTop: Bool) -> CGFloat? {
        if firstKey != first {
            // the first layout of a changed list: hold the card read before it (at the top the new cards show instead)
            held = first != nil && !atTop ? top.map { ($0.key, $0.y, Date().addingTimeInterval(Self.settleSeconds)) } : nil
            first = firstKey
            top = nil
        }
        minY[key] = y
        if let until = held?.until, until < Date() { held = nil }
        if let h = held, h.key == key {
            // every move of that card while the rows above take their real heights is undone
            let dy = y - h.y
            return abs(dy) > 0.5 ? dy : nil
        }
        if held == nil {
            let t = minY.filter { $0.value <= 1 }.max { $0.value < $1.value } ?? minY.min { $0.value < $1.value }
            top = t.map { ($0.key, $0.value) }
        }
        return nil
    }

    func gone(_ key: PostKey) { minY[key] = nil }

    static let settleSeconds: TimeInterval = 1
}

extension View {
    /// README "Foreground refresh": [action] again when the app comes back from the background (the screen's model
    /// `start()`: after a long trip away it refreshes quietly, otherwise it does nothing). Views kept below the top of
    /// a navigation stack hear it too, so they are fresh when the reader goes back.
    func onReturnToForeground(_ action: @escaping () -> Void) -> some View {
        onReceive(NotificationCenter.default.publisher(for: UIApplication.willEnterForegroundNotification)) { _ in action() }
    }
}

/// Feed models for the home tabs, created on first use and kept while the app runs, so switching
/// tabs keeps each list and its scroll data. Keyed by filter and account (another account, another feed).
@MainActor
final class HomeFeeds: ObservableObject {
    /// Feeds kept for going back to (#3704): each holds every post it scrolled, so only the account's most recently
    /// opened ones stay; one dropped loads fresh when opened again. The feed on screen is always the most recent.
    static let kept = 3

    private var feeds: [String: Observed<FeedState>] = [:]
    /// Keys of [feeds], most recently opened first.
    private var recent: [String] = []

    func feed(_ filter: FeedFilter, username: String?, env: AppEnvironment) -> Observed<FeedState>? {
        let account = username ?? ""
        let key = "\(filter.key)|\(account)"
        guard let feed = feeds[key] ?? filter.source(username: username).map({
            // RN injects promoted entries on the home feed
            Observed(env.feedModel(source: $0, withPromoted: true), ownsModel: true)
        }) else { return nil }
        feeds[key] = feed
        opened(key, account: account)
        return feed
    }

    /// Other accounts' feeds go, then the oldest beyond [kept] (their models close with them).
    private func opened(_ key: String, account: String) {
        recent.removeAll { $0 == key }
        recent.insert(key, at: 0)
        recent.removeAll { !$0.hasSuffix("|\(account)") }
        while recent.count > Self.kept { recent.removeLast() }
        let keep = Set(recent)
        feeds = feeds.filter { keep.contains($0.key) }
    }

    /// The feeds kept now (tests).
    var keptKeys: [String] { recent }
}

/// Home: RN's filter pills (FeedTabs, saved per device) with the "+" customise button, over the feed list.
struct HomeView: View {
    @EnvironmentObject private var app: AppContainer
    @EnvironmentObject private var session: Observed<SessionState>
    @StateObject private var walkthrough: Observed<WalkthroughState>
    /// Whether there is a spotlight: an empty header row would leave a zero-height row at the top of the lazy list.
    @StateObject private var spotlight: Observed<SpotlightState>
    /// Whether the proposal card shows: a hidden one (voted, dismissed) left an empty header row on the first tab,
    /// and the lazy list under it drew no rows at all, so that tab never showed its posts.
    @StateObject private var proposalCard: Observed<ProposalCardState>
    /// The year recap's banner (#3811): it heads the feed on every filter, so it scrolls away with the posts (fixed
    /// above them, at the largest text it left the list no height at all).
    @StateObject private var recapBanner: Observed<RecapBannerState>
    private var feeds: HomeFeeds { app.homeFeeds }
    @AppStorage("homeFilter") private var selectedKey = ""
    /// Bumped when the customise sheet saved, so the pills re-read the tabs.
    @AppStorage("homeTabsVersion") private var tabsVersion = 0
    @State private var scrollTop = 0
    @Environment(\.appTheme) private var theme

    init(env: AppEnvironment) {
        _walkthrough = StateObject(wrappedValue: Observed(env.walkthrough, ownsModel: false))
        _spotlight = StateObject(wrappedValue: Observed(env.spotlight, ownsModel: false))
        _proposalCard = StateObject(wrappedValue: Observed(env.proposalVote, ownsModel: false))
        _recapBanner = StateObject(wrappedValue: Observed(env.recapBannerModel(), ownsModel: true))
    }

    private var recapBannerModel: RecapBannerModel { recapBanner.model as! RecapBannerModel }

    var body: some View {
        let tabs = FeedTabs.shared.tabs(prefs: app.env.prefs, loggedIn: session.state.isLoggedIn)
        let step = WalkthroughStep.customTabsBtn
        let signedOut = !session.state.isLoggedIn
        let selected = tabs.first { $0.key == selectedKey } ?? tabs.first ?? .trending
        VStack(spacing: 0) {
            // RN feedScreen: the WavesOnboardingChecklist above the feed for signed-in readers
            if let username = session.state.username { FeedWavesCard(username: username) }
            FilterPills(titles: tabs.map(\.title), selected: tabs.firstIndex(of: selected) ?? 0,
                        onSelect: { selectedKey = tabs[$0].key },
                        onReselect: { scrollTop += 1 },
                        onCustomise: {
                            app.env.walkthrough.intercept(step: step, hidden: signedOut)
                            if session.state.isLoggedIn { app.sheet = .customiseFilters } else { app.sheet = .login }
                        },
                        customiseMarker: !signedOut && !walkthrough.state.shown.contains(step))
                .id(tabsVersion)
            if let feed = feeds.feed(selected, username: session.state.username, env: app.env) {
                // A session change reloads each feed in place (the shared models refresh themselves).
                // RN postsTabContent: on the main feed's first tab, the proposal card (signed in) then the spotlight
                let first = tabs.first == selected
                let proposal = first && session.state.isLoggedIn && proposalCard.state.visible
                let spotlit = first && spotlight.state.card != nil
                // the year recap's banner in its season, for the signed-in reader who has one, on every filter (#3811,
                // web recap-banner.tsx)
                let recap = RecapBannerView.shows(recapBanner.state)
                // no header row at all when there is nothing to head the list with
                FeedListView(feed: feed, header: proposal || spotlit || recap ? AnyView(VStack(spacing: 0) {
                    if recap { RecapBannerView(banner: recapBanner) }
                    if proposal { ProposalCardView(env: app.env) }
                    if spotlit { SpotlightCardView(env: app.env) }
                }) : nil, scrollToTop: scrollTop)
                    .id("\(selected.key)|\(session.state.username ?? "")")
            } else {
                LoginPromptView(text: ReadingUiCopy.shared.LOGIN_TO_SEE) { app.sheet = .login }
            }
        }
        .background(theme.background)
        .onAppear { app.env.spotlight.start(); recapBannerModel.start() }
        .onReturnToForeground { recapBannerModel.refresh() }
    }
}

/// RN FeatureSpotlightCard: "Did you know?", the spotlight, its button and "Dismiss" (SpotlightModel).
struct SpotlightCardView: View {
    @EnvironmentObject private var app: AppContainer
    @StateObject private var spotlight: Observed<SpotlightState>
    private let env: AppEnvironment
    @Environment(\.appTheme) private var theme

    init(env: AppEnvironment) {
        self.env = env
        _spotlight = StateObject(wrappedValue: Observed(env.spotlight, ownsModel: false))
    }

    var body: some View {
        Group {
            if let card = spotlight.state.card {
                VStack(alignment: .leading, spacing: 0) {
                    Text(SpotlightCopy.shared.LABEL.uppercased()).scaledFont(12, weight: .semibold, relativeTo: .caption).foregroundStyle(theme.accentText).padding(.bottom, 4)
                    Text(card.title).scaledFont(18, weight: .semibold, relativeTo: .headline).foregroundStyle(theme.text)
                        .accessibilityAddTraits(.isHeader).accessibilityIdentifier("spotlight-title")
                    Text(card.description_).foregroundStyle(theme.text).padding(.vertical, 8)
                    AdaptiveStack(spacing: 8) {
                        Button { app.openAnnouncementTarget(env.spotlight.act()) } label: {
                            Text(card.buttonText).bold().foregroundStyle(.white).padding(.horizontal, 16).padding(.vertical, 8)
                                .frame(minHeight: minTapTarget)
                                .background(theme.accent, in: Capsule())
                        }
                        .accessibilityIdentifier("spotlight-action")
                        Button(SpotlightCopy.shared.DISMISS) { env.spotlight.dismiss() }
                            .foregroundStyle(theme.secondary).frame(minHeight: minTapTarget).accessibilityIdentifier("spotlight-dismiss")
                    }
                    .padding(.top, 8)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(16)
                .background(theme.lightBackground)
                .padding(.top, 16).padding(.bottom, 8)
                .accessibilityElement(children: .contain)
                .accessibilityIdentifier("spotlight-\(card.id)")
            }
        }
    }
}

/// RN pill tab bar: upper-case labels, the selected one on blue; "+" opens the customise sheet when given.
struct FilterPills: View {
    /// Identifier prefix of the pills (two pill bars can be mounted at once: Home stays alive behind the other tabs).
    var idPrefix = "filter"
    let titles: [String]
    let selected: Int
    let onSelect: (Int) -> Void
    /// A tap on the selected pill (RN TabbedPosts: its list scrolls to the top); without it the tap goes to [onSelect].
    var onReselect: (() -> Void)?
    var onCustomise: (() -> Void)?
    /// RN WalkthroughMarker: a red dot on "+" until its first use.
    var customiseMarker = false
    @Environment(\.appTheme) private var theme
    /// The dot's outward nudge follows the trailing corner (an offset does not mirror on its own).
    @Environment(\.layoutDirection) private var layoutDirection

    var body: some View {
        HStack(spacing: 0) {
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 6) {
                    ForEach(Array(titles.enumerated()), id: \.offset) { index, title in
                        Button { if index == selected, let onReselect { onReselect() } else { onSelect(index) } } label: {
                            Text(title).scaledFont(13, weight: .bold)
                                .padding(.horizontal, 14).padding(.vertical, 5)
                                .foregroundStyle(index == selected ? .white : theme.secondary)
                                .background(index == selected ? theme.accent : .clear, in: Capsule())
                                // 44 pt of touch around the pill (the bar keeps its RN height)
                                .frame(minHeight: minTapTarget).contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                        .accessibilityAddTraits(index == selected ? .isSelected : [])
                        .accessibilityIdentifier("\(idPrefix)-\(title)")
                    }
                }
                .padding(.horizontal, 12)
            }
            if let onCustomise {
                Button(action: onCustomise) {
                    Image(appIcon: .add).scaledFont(16, weight: .semibold).foregroundStyle(theme.icon)
                        // on the glyph's top trailing corner, inside the bar: offset from the 44 pt tap target it
                        // hung above the bar, over a "Getting started" card on top of the feed
                        .overlay(alignment: .topTrailing) {
                            if customiseMarker { Circle().fill(theme.danger).frame(width: 8, height: 8).offset(x: layoutDirection == .rightToLeft ? -4 : 4, y: -3) }
                        }
                        .tapTarget()
                }
                    .padding(.horizontal, 2)
                    .accessibilityLabel(ReadingUiCopy.shared.CUSTOMISE_FILTERS)
                    // the red dot, for VoiceOver and the UI tests
                    .accessibilityValue(customiseMarker ? WalkthroughCopy.shared.MARKER : "")
                    .largeContent(ReadingUiCopy.shared.CUSTOMISE_FILTERS, appIcon: .add)
                    .accessibilityIdentifier("\(idPrefix)-customise")
            }
        }
        .padding(.vertical, 0)
        .background(theme.barBackground)
        // the UI tests' background scan takes the bar colour only inside this frame (children keep their own names)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("filter-strip")
    }
}

/// The home feed's customise sheet: its filters, saved for the feed (`homeTabsVersion` reloads the tabs).
struct CustomiseFiltersSheet: View {
    @EnvironmentObject private var app: AppContainer
    @AppStorage("homeTabsVersion") private var tabsVersion = 0

    var body: some View {
        CustomiseTabsSheet(
            initial: { FeedTabs.shared.saved(prefs: app.env.prefs) }, all: FeedFilter.entries,
            label: { $0.label }, key: { $0.key },
            apply: { FeedTabs.shared.save(prefs: app.env.prefs, tabs: $0) }, onApplied: { tabsVersion += 1 }
        )
    }
}

/// RN customiseFiltersModal: selected in order, then the available ones; APPLY needs three. The home feed's filters and
/// another account's profile tabs (#3783). `apply` answers nil when saved (the sheet closes), else the alert text.
struct CustomiseTabsSheet<T: Hashable>: View {
    let initial: () -> [T]
    let all: [T]
    let label: (T) -> String
    let key: (T) -> String
    let apply: ([T]) -> String?
    var onApplied: () -> Void = {}
    @Environment(\.dismiss) private var dismiss
    @State private var selected: [T] = []
    @State private var refusal: String?

    var body: some View {
        NavigationStack {
            List {
                Section(ReadingUiCopy.shared.SELECTED_FILTERS) {
                    if selected.isEmpty { Text(ReadingUiCopy.shared.PLEASE_ADD_FROM_AVAILABLE).foregroundStyle(.secondary) }
                    ForEach(selected, id: \.self) { f in row(f, on: true) }
                        .onMove { selected.move(fromOffsets: $0, toOffset: $1) }
                }
                .themedCardRow()
                Section(ReadingUiCopy.shared.AVAILABLE_FILTERS) {
                    ForEach(all.filter { !selected.contains($0) }, id: \.self) { f in row(f, on: false) }
                }
                .themedCardRow()
            }
            .themedList()
            .environment(\.editMode, .constant(.active))
            .navigationTitle(ReadingUiCopy.shared.CUSTOMISE_FILTERS)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button(UiCopy.shared.CANCEL) { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button(ReadingUiCopy.shared.APPLY_CAPS) {
                        if let alert = apply(selected) {
                            refusal = alert
                        } else {
                            onApplied()
                            dismiss()
                        }
                    }
                    .accessibilityIdentifier("filters-apply")
                }
            }
            .alert(refusal ?? "", isPresented: Binding(get: { refusal != nil }, set: { if !$0 { refusal = nil } })) {
                Button(UiCopy.shared.OK, role: .cancel) {}
            }
        }
        .onAppear { selected = initial() }
    }

    private func row(_ f: T, on: Bool) -> some View {
        Button {
            if on { selected.removeAll { $0 == f } } else { selected.append(f) }
        } label: {
            HStack {
                Image(appIcon: .checkbox, filled: on).accessibilityHidden(true)
                Text(label(f))
            }
        }
        .accessibilityAddTraits(on ? .isSelected : [])
        .accessibilityIdentifier("filter-option-\(key(f))")
    }
}

/// A tag, community or profile feed pushed on the stack.
struct FeedScreen: View {
    let title: String
    @StateObject private var feed: Observed<FeedState>

    init(source: FeedSource, title: String, env: AppEnvironment) {
        self.title = title
        _feed = StateObject(wrappedValue: Observed(env.feedModel(source: source), ownsModel: true))
    }

    var body: some View {
        FeedListView(feed: feed)
            .screenTitle(title)
            .navigationBarTitleDisplayMode(.inline)
    }
}

/// RN tagResult: TOP / HOT / NEW over the tag (promoted entries injected) and, signed in, the follow row.
struct TagFeedScreen: View {
    let tag: String
    let title: String
    @EnvironmentObject private var app: AppContainer
    @Environment(\.appTheme) private var theme
    @State private var selected: Int
    @State private var scrollTop = 0
    @StateObject private var feeds = TagFeeds()
    @StateObject private var follow: Observed<TagFollowState>

    static var sorts: [(RankedSort, String)] { [(.trending, ReadingUiCopy.shared.TOP_CAPS), (.hot, UiCopy.shared.HOT), (.created, UiCopy.shared.NEW)] }

    init(tag: String, sort: RankedSort, title: String, env: AppEnvironment) {
        self.tag = tag
        self.title = title
        _selected = State(initialValue: Self.sorts.firstIndex { $0.0 == sort } ?? 0)
        _follow = StateObject(wrappedValue: Observed(env.tagFollowModel(tag: tag), ownsModel: true))
    }

    private var followModel: TagFollowModel { follow.model as! TagFollowModel }

    var body: some View {
        VStack(spacing: 0) {
            if follow.state.visible {
                HStack {
                    Text(follow.state.hint).scaledFont(12).foregroundStyle(theme.secondary)
                    Spacer()
                    Button(follow.state.buttonLabel) { followModel.toggle() }
                        .buttonStyle(.subtleFill)
                        .disabled(follow.state.busy)
                        .accessibilityIdentifier("tag-follow")
                }
                .padding(.horizontal, 16).padding(.vertical, 8)
            }
            FilterPills(titles: Self.sorts.map(\.1), selected: selected, onSelect: { selected = $0 }, onReselect: { scrollTop += 1 })
            FeedListView(feed: feed(selected), scrollToTop: scrollTop).id(selected)
        }
        .screenTitle(title)
        .navigationBarTitleDisplayMode(.inline)
        .onAppear { followModel.start() }
    }

    private func feed(_ index: Int) -> Observed<FeedState> {
        feeds.feed(index) { Observed(app.env.feedModel(source: FeedSourceRanked(sort: Self.sorts[index].0, tag: tag), withPromoted: true), ownsModel: true) }
    }
}

/// The tag screen's three feeds, kept while the screen lives.
@MainActor
final class TagFeeds: ObservableObject {
    private var feeds: [Int: Observed<FeedState>] = [:]

    func feed(_ index: Int, make: () -> Observed<FeedState>) -> Observed<FeedState> {
        if let f = feeds[index] { return f }
        let f = make()
        feeds[index] = f
        return f
    }
}


/// The blank row at the end of a list with a header and a pinned row (#3734): tall enough that the list can scroll the
/// header away even while the content below is short or loading, so a pinned row stays pinned, as X. Computed from
/// the stack's height without itself, so it settles.
/// A [PinFiller] for a screen (Sentry ECENCY-MOBILE-3WH, 3XX, 3XR). Its inputs change with every measured content height:
/// a lazy stack's height is an estimate that moves on each layout pass, most of all in a navigation transition. Held
/// in `@State` they rebuilt the whole screen on every pass, also when the filler stayed 0 pt (a 1 to 2 s hang on the
/// back button from a profile). Here only [height] is published, and only when it changes.
@MainActor final class PinFillerBox: ObservableObject {
    private var filler = PinFiller()
    @Published private(set) var height: CGFloat = 0

    func update(content: CGFloat, header: CGFloat, viewport: CGFloat) { change { $0.update(content: content, header: header, viewport: viewport) } }
    func resize(viewport: CGFloat) { change { $0.resize(viewport: viewport) } }
    func reserve(viewport: CGFloat) { change { $0.reserve(viewport: viewport) } }
    func release() { change { $0.release() } }

    private func change(_ step: (inout PinFiller) -> Void) {
        step(&filler)
        if filler.height != height { height = filler.height }
    }
}

struct PinFiller: Equatable {
    private(set) var height: CGFloat = 0
    /// Reserved for a switch: only grows until `release`, so a late height of the old content cannot trim it.
    private var held = false

    /// The header and the rows under it (without the filler) at the last `update`: a new window height measures
    /// again from them, as the content height does not change with it.
    private var header: CGFloat = 0
    private var rest: CGFloat = 0

    mutating func update(content: CGFloat, header: CGFloat, viewport: CGFloat) {
        guard header > 0, viewport > 0 else { return }
        self.header = header
        rest = content - height
        fit(viewport: viewport)
    }

    /// The window's height changed (a resized window, a pane), the content's did not.
    mutating func resize(viewport: CGFloat) {
        guard header > 0, viewport > 0 else { return }
        fit(viewport: viewport)
    }

    private mutating func fit(viewport: CGFloat) {
        let next = max(0, (header + viewport - rest).rounded(.up))
        if held && next < height { return }
        if abs(next - height) > 0.5 { height = next }
    }

    /// Before the content under the pinned row is replaced (another tab): a screen of room at once, so the list is
    /// not clamped back over the header before the new content's height is known.
    mutating func reserve(viewport: CGFloat) {
        height = max(height, viewport)
        held = true
    }

    /// The new content is in: `update` may trim again.
    mutating func release() { held = false }

}
