import Combine
import EcencyCore
import SwiftUI

/// Round avatar. No reputation badge (a deliberate change from RN): reputation shows only in the quick profile.
struct AvatarView: View {
    let url: String
    let size: CGFloat
    @Environment(\.appTheme) private var theme

    var body: some View {
        ZStack {
            Circle().fill(theme.lightBackground)
            if !url.isEmpty {
                LoadedImageView(src: url, maxWidth: size) { _ in }
                    .frame(width: size, height: size)
                    .clipShape(Circle())
            }
        }
        .frame(width: size, height: size)
        .overlay(Circle().stroke(theme.border, lineWidth: 1))
        .keepsColorsInverted()
        .accessibilityHidden(true)
    }
}

/// An asset's logo (RN AssetIcon): contained in a square box, no disc or crop (logos have their own shapes).
struct AssetIconView: View {
    let url: String?
    let size: CGFloat

    var body: some View {
        Group {
            if let url, !url.isEmpty {
                LoadedImageView(src: url, maxWidth: size, contentMode: .scaleAspectFit) { _ in }
            } else {
                Color.clear
            }
        }
        .frame(width: size, height: size)
        .accessibilityHidden(true)
    }
}

/// Author line used by cards, the post header and comments: name, community or tag and age.
struct AuthorLine: View {
    /// The author's name color (AccessibilityTests checks it against the card background).
    static func nameColor(_ theme: AppTheme) -> Color { theme.text }
    let card: PostCard
    let avatarSize: CGFloat
    let nameSize: CGFloat
    var showCategory = true
    var onAuthor: () -> Void = {}
    var onCategory: () -> Void = {}
    @Environment(\.appTheme) private var theme

    var body: some View {
        HStack(spacing: 10) {
            Button(action: onAuthor) {
                AvatarView(url: card.avatarUrl, size: avatarSize).fillsTouchArea()
            }
            .buttonStyle(.plain)
            .touchArea()
            .accessibilityLabel(UiCopy.shared.profileOf(username: card.author))
            .accessibilityIdentifier("author-avatar")
            VStack(alignment: .leading, spacing: 2) {
                // RN postHeaderDescription: the Pro badge after the name; the name button says it ("author, Ecency Pro member")
                ProMemberReader(username: card.author) { pro in
                    HStack(spacing: 4) {
                        Button(action: onAuthor) {
                            Text(card.author).scaledFont(nameSize, weight: .bold).foregroundStyle(Self.nameColor(theme)).lineLimit(2)
                        }
                        .buttonStyle(.plain)
                        .accessibilityLabel(proLabel(card.author, pro))
                        .accessibilityIdentifier("card-author-name")
                        ProBadge(username: card.author).accessibilityHidden(true)
                    }
                }
                // category and age on one line while they fit, else the category takes its own line(s)
                ViewThatFits(in: .horizontal) {
                    HStack(spacing: 4) {
                        category(lineLimit: 1).fixedSize()
                        ageAndBadges
                    }
                    VStack(alignment: .leading, spacing: 2) {
                        // its full height: in a feed card the line was otherwise cut to one at AX5 ("in Spike Com…", #3800)
                        category(lineLimit: 3).fixedSize(horizontal: false, vertical: true)
                        HStack(spacing: 4) { ageAndBadges }
                    }
                }
            }
            Spacer(minLength: 0)
            // a community's pin, or the author's own (the profile's pinned post), as on Android
            if card.isPinned || card.isPinnedBlog {
                Image(appIcon: .pin, filled: true).rotationEffect(.degrees(45)).foregroundStyle(theme.dangerText)
                    .accessibilityLabel(L.Native.Ios.Card.pinned)
            }
        }
        .accessibilityElement(children: .combine)
        // the combined element opens the author; the community or tag is its own action
        .accessibilityActions {
            if showCategory {
                Button(L.Native.Ios.Card.inCategory(category: CardText.category(card)), action: onCategory)
            }
        }
    }

    @ViewBuilder private func category(lineLimit: Int) -> some View {
        if showCategory {
            Button(action: onCategory) {
                Text(L.Native.Ios.Card.inCategory(category: CardText.category(card)))
                    .scaledFont(14, weight: .semibold, relativeTo: .subheadline)
                    .foregroundStyle(theme.secondary)
                    .lineLimit(lineLimit)
                    .multilineTextAlignment(.leading)
            }
            .buttonStyle(.plain)
            .accessibilityIdentifier("card-category")
        }
    }

    @ViewBuilder private var ageAndBadges: some View {
        Text(CardText.age(card))
            .scaledFont(14, relativeTo: .subheadline)
            .foregroundStyle(theme.secondary)
            .fixedSize()
        // RN postHeaderDescription: the source badge, then the AI disclosure, after the date
        if card.isFromEcency { EcencySourceBadge().padding(.leading, 2) } // RN marginLeft 6
        if card.aiDisclosed { AiDisclosedBadge() }
    }
}

/// Card text helpers, pure so they are unit tested.
enum CardText {
    static func category(_ card: PostCard) -> String {
        if let title = card.communityTitle, !title.isEmpty { return title }
        return "#\(card.category)"
    }

    static func age(_ card: PostCard, now: Date = Date()) -> String {
        TimeAgo.shared.short(epochMillis: card.createdEpochMillis, nowMillis: Int64(now.timeIntervalSince1970 * 1000))
    }

    /// VoiceOver label for a whole feed card; `imagesShown`: the card's images show (not held back by "Show Images"
    /// off), only then the image count is said.
    static func accessibilityLabel(_ card: PostCard, imagesShown: Bool = true) -> String {
        var parts = [card.title, L.Native.Ios.Card.byAuthor(username: card.author), category(card), age(card)]
        // a carousel's pages are not their own stops: the count says there is more than one image (#3787)
        if imagesShown && card.images.count >= 2 && !card.isNsfw { parts.append(L.Native.Feed.carouselImages(count: card.images.count)) }
        parts.append(L.Post.a11yVotes(count: Int(card.votes)))
        parts.append(L.Post.a11yComments(count: Int(card.comments)))
        parts.append(card.isPayoutDeclined ? L.Native.Ios.Card.payoutDeclined(payout: card.payoutText) : L.Native.Ios.Card.payout(payout: card.payoutText))
        if card.isPinned || card.isPinnedBlog { parts.insert(L.Native.Ios.Card.pinned, at: 0) }
        if let reblog = card.rebloggedBy.first { parts.insert(L.Native.Ios.Card.rebloggedBy(username: reblog), at: 0) }
        return parts.joined(separator: ", ")
    }
}

/// Icon plus count, the RN TextWithIcon used in card footers.
struct CountLabel: View {
    let appIcon: AppIcon
    let count: Int32
    /// The count's color (AccessibilityTests checks it against the card background).
    static func numberColor(_ theme: AppTheme) -> Color { theme.secondary }
    @Environment(\.appTheme) private var theme
    @Environment(\.motion) private var motion

    var body: some View {
        HStack(spacing: 4) {
            Image(appIcon: appIcon).font(.body).foregroundStyle(theme.icon)
            // the number rolls to its new value (a crossfade under reduce motion)
            Text(Fmt.int(count)).font(.caption).foregroundStyle(Self.numberColor(theme))
                .fixedSize()
                .contentTransition(motion.pops ? .numericText(value: Double(count)) : .opacity)
                .animation(motion.fade(), value: count)
                .accessibilityIdentifier("count-text")
        }
        .frame(minHeight: minTapTarget)
        .contentShape(Rectangle())
    }
}

/// RN commentView's vote count, on comments and waves: a button to the voters when there are votes
/// (`isClickable={_totalVotes > 0}`), plain text at zero. Its 44 point touch area reaches past the count.
struct VoteCountButton: View {
    let card: PostCard
    let identifier: String
    @EnvironmentObject private var app: AppContainer

    var body: some View {
        if card.votes > 0 {
            Button { app.push(AppScreenVoters(author: card.key.author, permlink: card.key.permlink)) } label: {
                CountLabel(appIcon: .heart, count: card.votes).fillsTouchArea()
            }
            .buttonStyle(.plain)
            .touchArea()
            .accessibilityElement(children: .ignore)
            .accessibilityLabel(L.Post.a11yVotes(count: Int(card.votes)))
            .accessibilityHint(L.Post.a11yVotersHint)
            .accessibilityAddTraits(.isButton)
            .accessibilityIdentifier(identifier)
        } else {
            CountLabel(appIcon: .heart, count: card.votes)
                .accessibilityElement(children: .ignore)
                .accessibilityLabel(L.Post.a11yVotes(count: Int(card.votes)))
        }
    }
}

/// Full-width message with an optional retry, for screens whose content failed to load.
struct ErrorStateView: View {
    let error: AppError
    /// README "Esie": sad Esie above a failed load; nil for rows under content (a load-more error, a form)
    var esie: EsiePlacement? = .error
    /// Announced once per failure even when the view is a lazy row that scrolls out and back (`.announces` sticky);
    /// by default for the row form (no Esie), which sits under lists.
    var sticky: Bool? = nil
    let retry: () -> Void
    @Environment(\.appTheme) private var theme

    var body: some View {
        VStack(spacing: 12) {
            if let esie {
                EsieView(esie)
            } else {
                Image(appIcon: error.kind == .network ? .offline : .warning)
                    .scaledFont(32, relativeTo: .title).foregroundStyle(theme.icon).accessibilityHidden(true)
            }
            Text(error.text).multilineTextAlignment(.center).foregroundStyle(theme.secondary)
                .announces(error.text, attempt: ObjectAttempt(error), sticky: sticky ?? (esie == nil))
            if error.retryable {
                Button(UiCopy.shared.RETRY, action: retry).buttonStyle(.prominentFill).accessibilityIdentifier("retry")
            }
        }
        .padding(24)
        .frame(maxWidth: .infinity)
        // as a List row: on the list's background, no separator under it
        .listStateRow()
    }
}

/// Inline error row with retry, under a list.
struct InlineErrorRow: View {
    let error: AppError
    let retry: () -> Void
    @Environment(\.appTheme) private var theme

    var body: some View {
        AdaptiveStack {
            Text(error.text).scaledFont(13, relativeTo: .footnote).foregroundStyle(theme.secondary)
                .announces(error.text, attempt: ObjectAttempt(error), sticky: true)
            Spacer(minLength: 0)
            // the colour on the text itself: a List draws a button's text in black or white, and the tint is the fills' blue in the tabs
            if error.retryable {
                Button(action: retry) { Text(UiCopy.shared.RETRY).foregroundStyle(theme.accentText) }.frame(minHeight: minTapTarget).accessibilityIdentifier("retry")
            }
        }
        .padding(16)
    }
}

extension View {
    /// The search bar for account names and token symbols: the keyboard neither corrects nor capitalizes what is typed
    /// (Android `NameKeyboard`), as a corrected name finds nobody.
    func nameSearch(text: Binding<String>, prompt: String? = nil) -> some View {
        searchable(text: text, prompt: prompt.map { Text($0) })
            .autocorrectionDisabled()
            .textInputAutocapitalization(.never)
    }
}

/// RN FabButton's look, shared by the compose pen and the lists' scroll to top.
enum FabMetrics {
    /// The circle: fixed, a text size never grows it (the glyph inside follows Dynamic Type up to xxxLarge).
    static let size: CGFloat = 56
    /// From the screen edges.
    static let margin: CGFloat = 16
    static let icon: CGFloat = 22
}

/// A floating round button in the FAB's look ([FabMetrics]): an accent circle with a soft shadow and a white glyph,
/// its margin included; it sinks while pressed (Motion.swift). The long press shows the large content viewer.
struct FabButton: View {
    let appIcon: AppIcon
    let label: String
    let id: String
    let action: () -> Void
    @Environment(\.appTheme) private var theme

    var body: some View {
        Button(action: action) {
            Image(appIcon: appIcon).scaledFont(FabMetrics.icon, weight: .semibold).foregroundStyle(.white)
                .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
                .frame(width: FabMetrics.size, height: FabMetrics.size)
                .background(Circle().fill(theme.accent).shadow(color: .black.opacity(0.3), radius: 8, y: 4))
        }
        .buttonStyle(PressScaleStyle(scale: 0.92))
        .padding(FabMetrics.margin)
        .accessibilityLabel(label)
        .largeContent(label, appIcon: appIcon)
        .accessibilityIdentifier(id)
    }
}

// MARK: Themed lists

/// Lists and forms on the theme background. Without it the system list colours show: black rows and black
/// grouped backgrounds in dark mode, grey in light.
private struct ThemedListModifier: ViewModifier {
    @Environment(\.appTheme) private var theme

    func body(content: Content) -> some View {
        content.scrollContentBackground(.hidden).background(theme.background)
    }
}

/// A plain list row on the theme background (the system row colour is black in dark mode).
private struct ThemedRowModifier: ViewModifier {
    @Environment(\.appTheme) private var theme

    func body(content: Content) -> some View { content.listRowBackground(theme.background) }
}

/// A grouped list (form) row on the theme's card colour.
private struct ThemedCardRowModifier: ViewModifier {
    @Environment(\.appTheme) private var theme

    func body(content: Content) -> some View { content.listRowBackground(theme.lightBackground) }
}

extension View {
    /// On every List and Form: the theme background behind and between the rows.
    func themedList() -> some View { modifier(ThemedListModifier()) }
    /// Plain list rows (or a ForEach of them) that set no row colour of their own.
    func themedRow() -> some View { modifier(ThemedRowModifier()) }
    /// Grouped list rows, or a Section of them: the card colour.
    func themedCardRow() -> some View { modifier(ThemedCardRowModifier()) }
    /// A loading, empty or error state shown as a List row: full width, no row colour and no separator under it,
    /// so it sits on the list's theme background like the space around it. No effect outside a List.
    func listStateRow() -> some View {
        frame(maxWidth: .infinity).listRowBackground(Color.clear).listRowSeparator(.hidden)
    }
}

// MARK: Themed sheets

/// The presented content on the theme: the sheet (or cover) background, also under its grabber, its corners and the
/// keyboard area, with the presenter's theme. The system sheet colour is black or dark grey in dark mode. Every sheet
/// and full screen cover goes through `themedSheet` / `themedFullScreenCover` (ThemedBackgroundLintTests forbids
/// the raw modifiers).
private struct ThemedPresentation<Item: Identifiable, Presented: View>: ViewModifier {
    let isPresented: Binding<Bool>?
    let item: Binding<Item?>?
    let fullScreen: Bool
    /// Of the app's one sheet, which `AppContainer.giveWay` closes itself.
    var holds: SheetHolds?
    let onDismiss: (() -> Void)?
    let presented: (Item?) -> Presented
    @Environment(\.appTheme) private var theme

    private func themed(_ item: Item?) -> some View {
        presented(item).environment(\.appTheme, theme)
            // also for the sheet's own alerts, which drew their buttons in the light theme's blue in the dark one
            .tint(theme.rootTint)
            .presentationBackground(theme.background).modifier(SaysItIsOpen(rootHolds: holds, close: close))
    }

    private func close() {
        isPresented?.wrappedValue = false
        item?.wrappedValue = nil
    }

    func body(content: Content) -> some View {
        if let isPresented {
            if fullScreen {
                content.fullScreenCover(isPresented: isPresented, onDismiss: onDismiss) { themed(nil) }
            } else {
                content.sheet(isPresented: isPresented, onDismiss: onDismiss) { themed(nil) }
            }
        } else if let item {
            if fullScreen {
                content.fullScreenCover(item: item, onDismiss: onDismiss) { themed($0) }
            } else {
                content.sheet(item: item, onDismiss: onDismiss) { themed($0) }
            }
        }
    }
}

private struct SheetOwnerKey: EnvironmentKey {
    static let defaultValue: AppEnvironment? = nil
}

extension EnvironmentValues {
    /// Whom a sheet over the app's screens tells that it is open (`AppEnvironment.sheetOpened`).
    var sheetOwner: AppEnvironment? {
        get { self[SheetOwnerKey.self] }
        set { self[SheetOwnerKey.self] = newValue }
    }
}

/// Every sheet counts while it is open: a prompt that opens by itself would close it, so it waits (shared
/// `RootPromptRule`). For what someone tapped outside the app it closes, unless it is held (`AppContainer.giveWay`); a
/// sheet over another one goes and stays with that one.
private struct SaysItIsOpen: ViewModifier {
    let rootHolds: SheetHolds?
    let close: () -> Void
    @StateObject private var open = OpenSheet()
    @StateObject private var ownHolds = SheetHolds()
    @Environment(\.sheetOwner) private var owner
    @Environment(\.sheetsGiveWay) private var giveWay
    /// Those of the sheet this one is over.
    @Environment(\.sheetHolds) private var outerHolds

    func body(content: Content) -> some View {
        content.environment(\.sheetHolds, outerHolds ?? rootHolds ?? ownHolds)
            .onAppear { open.appears(owner) }.onDisappear { open.goes() }
            .onReceive(giveWay) { chosen in if outerHolds == nil, rootHolds == nil, !ownHolds.stays(chosen: chosen) { close() } }
    }
}

final class OpenSheet: ObservableObject {
    private var owner: AppEnvironment?

    @MainActor func appears(_ owner: AppEnvironment?) {
        guard self.owner == nil, let owner else { return }
        self.owner = owner
        owner.sheetOpened()
    }

    /// Told a moment later: another sheet may follow this one (the accounts, then the sign-in).
    func goes() {
        guard let owner else { return }
        self.owner = nil
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.6) { owner.sheetClosed() }
    }

    deinit { goes() }
}

/// What in a sheet, or in one over it, must not go with it: words nobody sent, a choice nobody applied, a picture, a
/// payment, a question that waits for its answer (`holdsSheet`).
final class SheetHolds: ObservableObject {
    /// Each with whether the sheet has it again when it is opened another time.
    private var holders = [ObjectIdentifier: Bool]()

    var held: Bool { !holders.isEmpty }

    /// [chosen]: for a screen the user chose at a question of the app, before which a kept text goes too.
    func stays(chosen: Bool) -> Bool { chosen ? holders.values.contains(false) : held }

    func hold(_ held: Bool, kept: Bool = false, by holder: ObjectIdentifier) { holders[holder] = held ? kept : nil }

    func clear() { holders.removeAll() }
}

private struct SheetHoldsKey: EnvironmentKey {
    static let defaultValue: SheetHolds? = nil
}

private struct SheetsGiveWayKey: EnvironmentKey {
    static let defaultValue = PassthroughSubject<Bool, Never>()
}

extension EnvironmentValues {
    /// Of the sheet a view is in; nil on the app's own screens.
    fileprivate var sheetHolds: SheetHolds? {
        get { self[SheetHoldsKey.self] }
        set { self[SheetHoldsKey.self] = newValue }
    }

    /// `AppContainer.sheetsGiveWay`.
    var sheetsGiveWay: PassthroughSubject<Bool, Never> {
        get { self[SheetsGiveWayKey.self] }
        set { self[SheetsGiveWayKey.self] = newValue }
    }
}

/// What one view holds; it lets go with the view.
private final class SheetHolder: ObservableObject {
    private weak var sheet: SheetHolds?

    func hold(_ held: Bool, kept: Bool, _ sheet: SheetHolds?) {
        self.sheet = sheet
        sheet?.hold(held, kept: kept, by: ObjectIdentifier(self))
    }

    deinit { sheet?.hold(false, by: ObjectIdentifier(self)) }
}

private struct HoldsSheet: ViewModifier {
    let held: Bool
    let kept: Bool
    @StateObject private var holder = SheetHolder()
    @Environment(\.sheetHolds) private var sheet

    func body(content: Content) -> some View {
        content.onChange(of: [held, kept], initial: true) { holder.hold(held, kept: kept, sheet) }
    }
}

extension View {
    /// While [held], the sheet this view is in stays in front of what someone opens from outside the app. [kept]: all of
    /// it is there again the next time, so it goes before a screen the user chose at a question of the app.
    func holdsSheet(_ held: Bool = true, kept: Bool = false) -> some View { modifier(HoldsSheet(held: held, kept: kept)) }
}

/// `isPresented` presentations carry no item.
private struct NoItem: Identifiable { var id: Int { 0 } }

extension View {
    /// `.sheet(isPresented:)` on the theme background.
    func themedSheet<C: View>(isPresented: Binding<Bool>, onDismiss: (() -> Void)? = nil, @ViewBuilder content: @escaping () -> C) -> some View {
        modifier(ThemedPresentation<NoItem, C>(isPresented: isPresented, item: nil, fullScreen: false, onDismiss: onDismiss) { _ in content() })
    }

    /// `.sheet(item:)` on the theme background. [holds]: only the app's one sheet.
    func themedSheet<Item: Identifiable, C: View>(item: Binding<Item?>, holds: SheetHolds? = nil, onDismiss: (() -> Void)? = nil,
                                                  @ViewBuilder content: @escaping (Item) -> C) -> some View {
        modifier(ThemedPresentation<Item, C?>(isPresented: nil, item: item, fullScreen: false, holds: holds, onDismiss: onDismiss) { $0.map(content) })
    }

    /// `.fullScreenCover(isPresented:)` on the theme background.
    func themedFullScreenCover<C: View>(isPresented: Binding<Bool>, onDismiss: (() -> Void)? = nil, @ViewBuilder content: @escaping () -> C) -> some View {
        modifier(ThemedPresentation<NoItem, C>(isPresented: isPresented, item: nil, fullScreen: true, onDismiss: onDismiss) { _ in content() })
    }

    /// `.fullScreenCover(item:)` on the theme background.
    func themedFullScreenCover<Item: Identifiable, C: View>(item: Binding<Item?>, onDismiss: (() -> Void)? = nil,
                                                            @ViewBuilder content: @escaping (Item) -> C) -> some View {
        modifier(ThemedPresentation<Item, C?>(isPresented: nil, item: item, fullScreen: true, onDismiss: onDismiss) { $0.map(content) })
    }
}

/// Sheet heights (#3728): a sheet opens at its content's height, never at half the screen with an empty band under its
/// last row. Its scrolling part is a `FittedSheetScroll`; `.fittedDetents()` on the sheet's root adds what sits around
/// it (a navigation bar, a fixed footer). Taller content scrolls, up to the full sheet. `.medium` is never a sheet
/// detent (`SheetDetentLintTests`).
private struct SheetAnchors {
    var viewport: Anchor<CGRect>?
    var content: Anchor<CGRect>?
}

private struct SheetAnchorsKey: PreferenceKey {
    static let defaultValue = SheetAnchors()
    static func reduce(value: inout SheetAnchors, nextValue: () -> SheetAnchors) {
        let next = nextValue()
        if let v = next.viewport { value.viewport = v }
        if let c = next.content { value.content = c }
    }
}

/// A sheet's scrolling content, measured for `.fittedDetents()`.
struct FittedSheetScroll<Content: View>: View {
    @ViewBuilder let content: Content

    var body: some View {
        ScrollView {
            content.anchorPreference(key: SheetAnchorsKey.self, value: .bounds) { SheetAnchors(content: $0) }
        }
        .scrollBounceBehavior(.basedOnSize)
        // added to the content's anchor, which a plain anchorPreference here would replace
        .transformAnchorPreference(key: SheetAnchorsKey.self, value: .bounds) { value, anchor in value.viewport = anchor }
    }
}

/// The sheet's, the scroller's and the content's heights.
private struct SheetMetrics: Equatable {
    var sheet: CGFloat
    var viewport: CGFloat
    var content: CGFloat
}

/// All but what is above a sheet: rows scrolled past its upper edge were drawn over the screen behind it. The other
/// sides stay open, the last row shows down to the screen's edge.
private struct BelowTopEdge: Shape {
    func path(in rect: CGRect) -> Path { Path(CGRect(x: rect.minX - 1000, y: rect.minY, width: rect.width + 2000, height: rect.height + 1000)) }
}

private struct FittedDetents: ViewModifier {
    @State private var fitted: CGFloat?
    /// What sits around the scroller (a navigation bar, a pinned footer), learnt from a settled sheet.
    @State private var chrome: CGFloat?
    @State private var lastSheet: CGFloat = 0
    /// Half the screen only until the content is measured (a sheet still loading).
    @State private var detent: PresentationDetent = .medium

    func body(content view: Content) -> some View {
        view
            .clipShape(BelowTopEdge())
            // one geometry pass reads the sheet and resolves both anchors
            .overlayPreferenceValue(SheetAnchorsKey.self) { anchors in
                GeometryReader { proxy in
                    let m = anchors.viewport.flatMap { v in
                        anchors.content.map { c in SheetMetrics(sheet: proxy.size.height, viewport: proxy[v].height, content: proxy[c].height) }
                    }
                    Color.clear.allowsHitTesting(false).onChange(of: m, initial: true) { _, m in if let m { refit(m) } }
                }
            }
            .presentationDetents(fitted.map { [.height($0), .large] } ?? [.medium, .large], selection: $detent)
    }

    /// The sheet's height less the scroller's is what sits around it (a navigation bar, a pinned footer); that plus the
    /// content is the fitted height. While the sheet animates to a new height the scroller follows a pass later, so
    /// what sits around it is learnt only from a sheet whose height held since the last pass (the first measure aside)
    /// and never from a scroller taller than its sheet; the content's own height is always current. A sheet pulled up
    /// to full height stays there.
    private func refit(_ m: SheetMetrics) {
        let settled = abs(m.sheet - lastSheet) < 0.5
        lastSheet = m.sheet
        guard m.sheet > 0, m.viewport > 0, m.content > 0 else { return }
        if m.sheet >= m.viewport, chrome == nil || settled { chrome = m.sheet - m.viewport }
        guard let chrome else { return }
        let height = (chrome + m.content).rounded(.up)
        if let fitted, abs(fitted - height) < 1 { return }
        let followed = detent == (fitted.map { .height($0) } ?? .medium)
        fitted = height
        if followed { detent = .height(height) }
    }
}

extension View {
    /// The sheet opens at its `FittedSheetScroll`'s content height plus what sits around it.
    func fittedDetents() -> some View { modifier(FittedDetents()) }
}

/// A Form whose rows are theme cards on the theme background (the system grouped colours are black in dark mode).
struct ThemedForm<Content: View>: View {
    @ViewBuilder let content: Content

    var body: some View {
        Form { Group { content }.themedCardRow() }.themedList()
    }
}

/// The one spinner of a page still loading its first content when the layout is not known (lists of rows use
/// `RowsSkeleton`, feeds `FeedSkeleton`, the post `PostBodySkeleton`): the same size and place on every screen,
/// 48 pt under the top, on the page's theme background. In a List it is a state row (`listStateRow`).
struct PageLoading: View {
    var identifier: String? = nil
    var topPadding: CGFloat = 48

    var body: some View {
        ProgressView().frame(maxWidth: .infinity).padding(.top, topPadding).listStateRow()
            .accessibilityIdentifier(identifier ?? "page-loading")
    }
}

/// The spinner of a list still loading its first page (`PageLoading`), or its next page (`topPadding: 0`).
struct ListLoadingRow: View {
    var topPadding: CGFloat = 48

    var body: some View { PageLoading(topPadding: topPadding) }
}
