import EcencyCore
import SwiftUI

/// RN PostCard: header (avatar, author, community, age), image, title, summary, then
/// the actions row (vote + payout, votes, comments). Tapping the content opens the post.
struct PostCardView: View {
    /// a card in the pane (a profile's posts) opens on in the pane; one in the tab's list replaces it
    @Environment(\.isInPane) private var isInPane
    let card: PostCard
    let width: CGFloat
    var onAppearWithContent: () -> Void = {}
    /// The entry the card's list holds for it (`FeedModel.post`): the options menu opens for it at once, and the payout
    /// popover breaks down its post.
    let post: () -> Post?
    @EnvironmentObject private var app: AppContainer
    @EnvironmentObject private var session: Observed<SessionState>
    @Environment(\.appTheme) private var theme
    @Environment(\.dynamicTypeSize) private var typeSize
    /// RN useMutedReveal: revealed this session.
    @State private var revealed = false
    /// The card's image held back behind its "Show Images" placeholder, as `GatedCardImage` last drew it: the label
    /// says the image count only when they show.
    @State private var imagesHidden = false
    /// This card's zoom source (unique per card on screen, so the same post in two lists never shares one).
    @State private var heroID = UUID().uuidString

    private var dimmed: Bool { card.isMuted && !revealed && !app.env.mutedReveals.isRevealed(key: card.key) }

    private func perform(_ action: CardAccessibilityAction) {
        switch action {
        case .reveal:
            app.env.mutedReveals.reveal(key: card.key)
            revealed = true
        case .comments: app.openPost(card.key, fromList: !isInPane)
        case .voters: app.push(AppScreenVoters(author: card.key.author, permlink: card.key.permlink))
        case .reblogs: app.push(AppScreenReblogs(author: card.key.author, permlink: card.key.permlink))
        case .profile: app.openQuickProfile(card.author)
        case .tip: app.sheet = session.state.isLoggedIn ? .tip(card.key) : .login
        case .options: app.openMenu(card: card, post: post())
        }
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            if let label = card.crossPostLabel, let sharer = card.crossPostAuthor {
                // the header names the original's author: the label leads to who shared it (RN crossPostLabel)
                Button { app.openQuickProfile(sharer) } label: {
                    Label(label, appIcon: .crossPost)
                        .scaledFont(11, weight: .bold, relativeTo: .caption)
                        .foregroundStyle(theme.secondary)
                        .multilineTextAlignment(.leading)
                        .fillsTouchArea()
                }
                .buttonStyle(.plain)
                // the author's line follows closely
                .touchArea(maxVertical: 10)
                .padding(.horizontal, 12)
                .padding(.bottom, 6)
                .accessibilityHint(UiCopy.shared.profileOf(username: sharer))
                .accessibilityIdentifier("card-cross-post")
            }
            if let reblogger = card.rebloggedBy.first {
                Label(ReadingUiCopy.shared.rebloggedBy(username: reblogger), appIcon: .reblog)
                    .scaledFont(11, weight: .bold, relativeTo: .caption)
                    .foregroundStyle(theme.secondary)
                    .padding(.horizontal, 12)
                    .padding(.bottom, 6)
            }
            HStack(alignment: .top, spacing: 4) {
                AuthorLine(card: card, avatarSize: 44, nameSize: 16,
                           onAuthor: { app.openQuickProfile(card.author) },
                           onCategory: { app.open(.feed(tag: card.category, sort: RankedSort.trending.apiValue, title: CardText.category(card))) })
                if card.hasPoll { Image(appIcon: .chartBar).foregroundStyle(theme.icon).accessibilityLabel(UiCopy.shared.POLL) }
                MenuButton { app.openMenu(card: card, post: post()) }
            }
                .padding(.horizontal, 12)
                .padding(.top, 4)
                .padding(.bottom, 12)

            Button {
                app.openPost(card.key, hero: heroID, fromList: !isInPane)
            } label: {
                VStack(alignment: .leading, spacing: 0) {
                    if dimmed {
                        MutedHintButton(card: card, padding: EdgeInsets(top: 0, leading: 8, bottom: 8, trailing: 8)) { revealed = true }
                    }
                    Group {
                        // the post zooms out of the card image (iOS 18; Motion.swift)
                        if card.isNsfw {
                            CardImageView(src: NsfwMode.companion.NSFW_IMAGE, width: width - 18).heroSource(heroID)
                        } else if let image = card.image {
                            GatedCardImage(card: card, src: image, width: width - 18, notifications: app.notifications, hidden: $imagesHidden).heroSource(heroID)
                        }
                        VStack(alignment: .leading, spacing: 0) {
                            if let featured = card.featuredText {
                                Text(featured).scaledFont(11, weight: .bold).foregroundStyle(theme.accentText).padding(.top, 10)
                                    .accessibilityIdentifier("card-featured")
                            }
                            // a post that was taken down has no title: no gap for one
                            if card.title.isEmpty {
                                Color.clear.frame(height: 12)
                            } else {
                                Text(card.title)
                                    .scaledFont(18, weight: .bold, relativeTo: .headline)
                                    .foregroundStyle(theme.text)
                                    .padding(.vertical, 12)
                                    .fixedSize(horizontal: false, vertical: true)
                            }
                            if !card.summary.isEmpty {
                                Text(card.summary)
                                    .scaledFont(16)
                                    .lineSpacing(3)
                                    .foregroundStyle(theme.secondary)
                                    .lineLimit(5)
                                    .fixedSize(horizontal: false, vertical: true)
                                    // a five line preview on purpose (RN numberOfLines); the post has it all
                                    .accessibilityIdentifier("card-summary")
                            }
                        }
                        .padding(.horizontal, 8)
                    }
                    .opacity(dimmed ? 0.5 : 1)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .contentShape(Rectangle())
            }
            // pressed: a soft tint grows from the touch point (Motion.swift)
            .buttonStyle(PressableStyle())
            .padding(.horizontal, 9)
            .accessibilityElement(children: .ignore)
            .accessibilityLabel(CardText.accessibilityLabel(card, imagesShown: !imagesHidden))
            .accessibilityHint(L.Native.Ios.Reading.opensPost)
            .accessibilityAddTraits(.isButton)
            // the card's other controls as actions on the one stop (the vote button stays its own stop: it opens
            // the weight sheet it owns)
            .accessibilityActions {
                ForEach(CardAccessibilityAction.named(dimmed: dimmed), id: \.self) { action in
                    Button(action.name(card)) { perform(action) }
                }
            }
            .accessibilityIdentifier("post-card")
            .onAppear(perform: onAppearWithContent)

            // one row; at large text sizes, or when they do not fit, the controls wrap onto lines, so the card never
            // grows wider than the screen. One layout (not ViewThatFits, which built every candidate per lazy row)
            // keeps the same views, so the vote button keeps its state when the size changes
            let wraps = AccessibleFooter.wraps(typeSize, width: width)
            FooterRow(spacing: 16, wraps: wraps) {
                vote
                voters
                reblogs.footerTrailing()
                comments
                TipButton(key: card.key)
            }
            .padding(16)
        }
        .padding(.top, 10)
        .background(theme.background)
    }

    private var vote: some View {
        VoteButton(key: card.key, votedByMe: card.votedByMe, downvotedByMe: card.downvotedByMe,
                   payoutText: card.payoutText, payoutDeclined: card.isPayoutDeclined, payoutPost: { post()?.subject }, isComment: card.isComment, isWave: card.isWave)
    }

    private var voters: some View {
        Button { app.push(AppScreenVoters(author: card.key.author, permlink: card.key.permlink)) } label: {
            CountLabel(appIcon: .heart, count: card.votes).fillsTouchArea()
        }
        .buttonStyle(.plain)
        .touchArea()
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(L.Post.a11yVotes(count: Int(card.votes)))
        .accessibilityHint(L.Post.a11yVotersHint)
        .accessibilityAddTraits(.isButton)
        .accessibilityIdentifier("card-voters")
    }

    private var reblogs: some View {
        Button { app.push(AppScreenReblogs(author: card.key.author, permlink: card.key.permlink)) } label: {
            CountLabel(appIcon: .reblog, count: card.reblogs).fillsTouchArea()
        }
        .buttonStyle(.plain)
        .touchArea()
        .accessibilityLabel(L.Post.a11yReblogs(count: Int(card.reblogs)))
        .accessibilityIdentifier("card-reblogs")
    }

    private var comments: some View {
        Button { app.openPost(card.key, fromList: !isInPane) } label: { CountLabel(appIcon: .comment, count: card.comments).fillsTouchArea() }
            .buttonStyle(.plain)
            .touchArea()
            .accessibilityElement(children: .ignore)
            .accessibilityLabel(L.Post.a11yComments(count: Int(card.comments)))
            .accessibilityAddTraits(.isButton)
    }
}

/// Card image: full card width, rounded 8, `$primaryLightBackground` until loaded. Starts at 16:9 like
/// RN and takes the bitmap's ratio once known, never taller than the app's window (not the screen: on iPhone Duo
/// the window changes with every fold).
struct CardImageView: View {
    let src: String
    let width: CGFloat
    @State private var ratio: CGFloat = 16.0 / 9.0
    @Environment(\.appTheme) private var theme
    @Environment(\.viewportSize) private var viewport

    /// `maxHeight` nil (the window not measured yet): only the ratio counts.
    static func height(width: CGFloat, ratio: CGFloat, maxHeight: CGFloat?) -> CGFloat {
        let safe = ratio.isFinite && ratio > 0 ? ratio : 16.0 / 9.0
        return min(width / safe, maxHeight ?? .infinity)
    }

    var body: some View {
        LoadedImageView(src: src, maxWidth: width, contentMode: .scaleAspectFill) { loaded in
            let r = loaded.naturalSize.width / max(1, loaded.naturalSize.height)
            if r.isFinite, r > 0, abs(r - ratio) > 0.01 { ratio = r }
        }
        .frame(width: width, height: Self.height(width: width, ratio: ratio, maxHeight: viewport?.height))
        .background(theme.lightBackground)
        .clipShape(RoundedRectangle(cornerRadius: 8))
    }
}

/// RN tip (gift) button: the tipping sheet for the post or comment (signed out: the login sheet). On the post screen
/// it carries the post's tip count ([tips], RN tipsQuery): the compact number beside the gift, none at zero, and the
/// count said as the button's value.
struct TipButton: View {
    let key: PostKey
    var tips: Observed<PostTipsState>? = nil
    /// The UI test id; rows that repeat the button (a list of comments) make it unique per row.
    var identifier = "tip"
    @EnvironmentObject private var app: AppContainer
    @EnvironmentObject private var session: Observed<SessionState>
    @Environment(\.appTheme) private var theme

    var body: some View {
        if let tips { Counted(tips: tips) { button(count: $0) } } else { button(count: nil) }
    }

    private func button(count state: PostTipsState?) -> some View {
        Button { app.sheet = session.state.isLoggedIn ? .tip(key) : .login } label: {
            HStack(spacing: 4) {
                Image(appIcon: .gift).scaledFont(18).foregroundStyle(theme.icon)
                if let text = state?.countText {
                    Text(text).font(.caption).foregroundStyle(CountLabel.numberColor(theme)).fixedSize()
                        .accessibilityIdentifier("post-tip-count")
                }
            }
            .tapTarget()
        }
        .buttonStyle(.plain)
        .accessibilityLabel(UiCopy.shared.SEND_TIP)
        .accessibilityValue(state?.a11yCount ?? "")
        .largeContent(UiCopy.shared.SEND_TIP, appIcon: .gift)
        .accessibilityIdentifier(identifier)
    }

    /// Redraws the button as the count arrives.
    private struct Counted<Content: View>: View {
        @ObservedObject var tips: Observed<PostTipsState>
        @ViewBuilder let content: (PostTipsState) -> Content
        var body: some View { content(tips.state) }
    }
}

/// When a card's footer (vote, counts, tip, reply) wraps onto lines instead of one row.
enum AccessibleFooter {
    static func wraps(_ typeSize: DynamicTypeSize, width: CGFloat) -> Bool {
        typeSize >= .xxxLarge || (typeSize >= .xLarge && width < 380)
    }
}

/// Marks the first of a footer's trailing controls: on one row, the room left goes before it (as a Spacer would).
private struct FooterTrailing: LayoutValueKey {
    static let defaultValue = false
}

extension View {
    func footerTrailing() -> some View { layoutValue(key: FooterTrailing.self, value: true) }
}

/// A footer's controls: one row, vertically centred, while they fit the width and `wraps` (large text) is off;
/// otherwise lines as ChipFlow lays them out. So a footer is never wider than its column: an own wave's (vote,
/// counts, tip, edit, delete, reply) did not fit a phone, and the row grew past the screen, centred, and pushed the
/// wave's avatar and name off the left edge. One layout either way, so the controls keep their state.
struct FooterRow: Layout {
    var spacing: CGFloat
    var wraps = false

    private func row(_ subviews: Subviews) -> (width: CGFloat, height: CGFloat) {
        let sizes = subviews.map { $0.sizeThatFits(.unspecified) }
        let width = sizes.reduce(0) { $0 + $1.width } + spacing * CGFloat(max(0, sizes.count - 1))
        return (width, sizes.map(\.height).max() ?? 0)
    }

    private func fitsOneRow(_ natural: CGFloat, in width: CGFloat?) -> Bool {
        !wraps && natural <= (width ?? .infinity) + 0.5
    }

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let natural = row(subviews)
        if fitsOneRow(natural.width, in: proposal.width) {
            let width = proposal.width.flatMap { $0.isFinite ? $0 : nil } ?? natural.width
            return CGSize(width: width, height: natural.height)
        }
        var none: () = ()
        return ChipFlow(spacing: spacing).sizeThatFits(proposal: proposal, subviews: subviews, cache: &none)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        let natural = row(subviews)
        guard fitsOneRow(natural.width, in: bounds.width) else {
            var none: () = ()
            ChipFlow(spacing: spacing).placeSubviews(in: bounds, proposal: proposal, subviews: subviews, cache: &none)
            return
        }
        var spare = max(0, bounds.width - natural.width)
        var x = bounds.minX
        for view in subviews {
            if view[FooterTrailing.self] {
                x += spare
                spare = 0
            }
            let size = view.sizeThatFits(.unspecified)
            view.place(at: CGPoint(x: x, y: bounds.midY), anchor: .leading, proposal: ProposedViewSize(size))
            x += size.width + spacing
        }
    }
}

/// RN useMutedReveal's hint on a muted card or comment row: "!" badge, the reason, "Tap to reveal". A tap reveals it for
/// the session (`env.mutedReveals`, shared by the cards and the profile's comment rows), then calls `onReveal`.
struct MutedHintButton: View {
    let card: PostCard
    /// Inside the button's label (the card's spacing, as before the hint was shared).
    var padding = EdgeInsets()
    let onReveal: () -> Void
    @EnvironmentObject private var app: AppContainer
    @Environment(\.appTheme) private var theme
    @ScaledMetric(relativeTo: .footnote) private var mutedBadge: CGFloat = 18

    var body: some View {
        Button {
            app.env.mutedReveals.reveal(key: card.key)
            onReveal()
        } label: {
            HStack(spacing: 6) {
                // the badge grows with the text (a fixed 18 pt circle clipped its "!"); the reason says it all
                Text("!").scaledFont(12, weight: .bold).foregroundStyle(.white)
                    .frame(width: mutedBadge, height: mutedBadge).background(theme.danger, in: Circle())
                    .accessibilityHidden(true)
                Text("\(card.mutedText ?? "") \(MutedReveals.companion.REVEAL)")
                    .scaledFont(13, relativeTo: .footnote).foregroundStyle(theme.secondary)
            }
            .padding(padding)
        }
        .buttonStyle(.plain)
        .accessibilityIdentifier("muted-reveal")
    }
}

/// The named VoiceOver actions on a feed card's one stop, in order: the card's other controls (the vote button stays
/// its own stop), and while it is dimmed the muted hint's "Tap to reveal" first, which the ignored children hide (#3747,
/// Android's card custom action).
enum CardAccessibilityAction: Hashable {
    case reveal, comments, voters, reblogs, profile, tip, options

    static func named(dimmed: Bool) -> [CardAccessibilityAction] {
        (dimmed ? [.reveal] : []) + [.comments, .voters, .reblogs, .profile, .tip, .options]
    }

    func name(_ card: PostCard) -> String {
        switch self {
        case .reveal: MutedReveals.companion.REVEAL
        case .comments: L.Post.a11yCommentsHint
        case .voters: L.Post.a11yVotersHint
        case .reblogs: L.Post.a11yReblogsHint
        case .profile: UiCopy.shared.profileOf(username: card.author)
        case .tip: L.Post.a11yTip
        case .options: L.Post.a11yPostOptions
        }
    }
}
