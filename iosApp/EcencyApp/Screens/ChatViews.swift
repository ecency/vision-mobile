import EcencyCore
import SwiftUI

// RN src/screens/chats and the chat sheets over the shared chat models (README "Chats"). The list model lives in the
// container (AppContainer.chats) so the tab keeps its rows; a conversation owns its model.

/// RN chat colours that are not theme tokens.
enum ChatColors {
    /// RN `#dc3545`: the dot of the connecting notice.
    static let connecting = Color(hex: 0xDC3545)
    /// RN `#FFB300`: a favourite's star.
    static let star = Color(hex: 0xFFB300)
    /// RN `#4CAF50`: online in the members list.
    static let online = Color(hex: 0x4CAF50)
}

/// The message text as SwiftUI draws it: mentions bold, inline markdown, links tappable (shown as RN shows them).
enum ChatAttributed {
    /// Behind a code span.
    static let codeShade = Color.black.opacity(0.12)

    static func make(_ spans: [ChatSpan], linkColor: Color) -> AttributedString {
        var out = AttributedString()
        for span in spans {
            var part = AttributedString(span.text)
            var intent: InlinePresentationIntent = []
            if span.bold { intent.insert(.stronglyEmphasized) }
            if span.italic { intent.insert(.emphasized) }
            if span.code { intent.insert(.code) }
            if !intent.isEmpty { part.inlinePresentationIntent = intent }
            if span.strike { part.strikethroughStyle = .single }
            // a shade darker than the bubble keeps the text's contrast on both bubbles and themes
            if span.code { part.backgroundColor = codeShade }
            if let link = span.url {
                if let url = URL(string: link) { part.link = url }
                part.foregroundColor = linkColor
                part.underlineStyle = .single
            }
            out += part
        }
        return out
    }
}

/// A message's blocks as web lays them out (#3468), drawn natively: paragraphs, headings bold at the body size (so
/// "# introduceyourself" is no title), quotes with a bar, lists with their markers, code on a shade, rules. The
/// bubble reads as one VoiceOver element ([ChatBubbleText.label]), so these views add no labels of their own.
struct ChatBlocksView: View {
    let blocks: [ChatBlock]
    let own: Bool
    let color: Color
    let linkColor: Color

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            ForEach(Array(blocks.enumerated()), id: \.offset) { _, block in
                ChatBlockView(block: block, own: own, color: color, linkColor: linkColor)
            }
        }
    }
}

struct ChatBlockView: View {
    let block: ChatBlock
    let own: Bool
    let color: Color
    let linkColor: Color
    @Environment(\.appTheme) private var theme

    var body: some View {
        if let p = block as? ChatParagraphBlock {
            text(p.spans, weight: .regular)
        } else if let h = block as? ChatHeadingBlock {
            text(h.spans, weight: .bold).accessibilityAddTraits(.isHeader)
        } else if let q = block as? ChatQuoteBlock {
            HStack(alignment: .top, spacing: 8) {
                // as tall as the quoted blocks: the stack takes its children's height, the bar fills it
                Rectangle().fill(own ? Color.white.opacity(0.7) : theme.accent).frame(width: 3).frame(maxHeight: .infinity)
                ChatBlocksView(blocks: q.blocks, own: own, color: color, linkColor: linkColor)
            }
            .fixedSize(horizontal: false, vertical: true)
        } else if let list = block as? ChatListBlock {
            VStack(alignment: .leading, spacing: 2) {
                ForEach(Array(list.items.enumerated()), id: \.offset) { _, entry in
                    HStack(alignment: .firstTextBaseline, spacing: 6) {
                        Text(verbatim: entry.marker).scaledFont(15).foregroundStyle(color)
                        ChatBlocksView(blocks: entry.blocks, own: own, color: color, linkColor: linkColor)
                    }
                }
            }
        } else if let code = block as? ChatCodeBlock {
            Text(verbatim: code.text).scaledFont(14).monospaced().foregroundStyle(color)
                .fixedSize(horizontal: false, vertical: true)
                .padding(.horizontal, 6).padding(.vertical, 4)
                .background(RoundedRectangle(cornerRadius: 6).fill(ChatAttributed.codeShade))
        } else {
            // a rule
            Rectangle().fill(color.opacity(0.4)).frame(width: 48, height: 1).padding(.vertical, 4)
        }
    }

    private func text(_ spans: [ChatSpan], weight: Font.Weight) -> some View {
        Text(ChatAttributed.make(spans, linkColor: linkColor))
            .scaledFont(15, weight: weight).foregroundStyle(color)
            // the whole message, always: under a quote (whose bar takes any height it is offered) a long reply gave
            // its height to the quote and was cut after a few lines
            .fixedSize(horizontal: false, vertical: true)
    }
}

/// Where a tapped chat link goes (RN handleLink): signing and login links to the auth link flow, web links through
/// the app's link router (posts and profiles open in the app), anything else nowhere.
enum ChatLinkKind: Equatable {
    case appLink
    case web
    case ignored

    static func of(_ url: String) -> ChatLinkKind {
        let lower = url.lowercased()
        if lower.hasPrefix("hive://") || lower.hasPrefix("ecency://") { return .appLink }
        if lower.hasPrefix("https://") || lower.hasPrefix("http://") { return .web }
        return .ignored
    }
}

extension AppContainer {
    /// A link tapped in a message.
    func openChatLink(_ url: String) {
        switch ChatLinkKind.of(url) {
        case .appLink: _ = env.authLinks.handleFromContent(url: url)
        // a post, profile or tag on ecency.com or another Hive frontend opens in the app, the rest in the browser
        case .web:
            if let entry = ContentLinks.shared.contentEntry(url: url) { open(entry: entry) }
            else if let target = SafeTarget.shared.external(url: url) { handle(target) }
        case .ignored: break
        }
    }

    /// RN profile / quick profile "Message": the direct message, or "User has not joined chats".
    func openDirectMessage(_ username: String) {
        Task { @MainActor in
            do {
                let id = try await env.chat.openDirect(username: username)
                push(AppScreenChatThread(channelId: id, type: "D"))
            } catch {
                Reports.quiet(error, where: "chats.openDirect")
                _ = env.ui.toast(text: ChatService.companion.DM_ERROR)
            }
        }
    }
}

// MARK: - official badge

/// Web OfficialBadge: marks an account Ecency runs (Esie, @ecency) so lookalikes cannot pass as it. A text label, not
/// a seal, so it never reads as the Pro badge: white on the accent fill (AA in both themes), scaled with Dynamic Type,
/// read as "Official Ecency account".
struct OfficialBadge: View {
    @Environment(\.appTheme) private var theme

    /// The fill under the white label (AccessibilityTests checks the pair in every theme).
    static func fill(_ theme: AppTheme) -> Color { theme.accent }

    var body: some View {
        Text(OfficialAccounts.shared.BADGE).scaledFont(11, weight: .semibold).foregroundStyle(.white).lineLimit(1)
            .padding(.horizontal, 4).padding(.vertical, 1)
            .background(RoundedRectangle(cornerRadius: 4).fill(Self.fill(theme)))
            .fixedSize()
            .accessibilityElement(children: .ignore)
            .accessibilityLabel(OfficialAccounts.shared.BADGE_LABEL)
            .accessibilityIdentifier("official-badge")
    }
}

// MARK: - avatars

struct ChatAvatarView: View {
    let avatar: ChatAvatar
    let size: CGFloat
    @EnvironmentObject private var app: AppContainer
    @Environment(\.appTheme) private var theme

    var body: some View {
        switch avatar {
        case let a as ChatAvatarAccount:
            AvatarView(url: PostCard.companion.avatarUrl(account: a.name, proxyBase: app.env.proxyBase, size: "small"), size: size)
        case let p as ChatAvatarPair:
            ZStack {
                AvatarView(url: PostCard.companion.avatarUrl(account: p.first, proxyBase: app.env.proxyBase, size: "small"), size: size * 0.7)
                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
                AvatarView(url: PostCard.companion.avatarUrl(account: p.second, proxyBase: app.env.proxyBase, size: "small"), size: size * 0.7)
                    .padding(1.5).background(Circle().fill(theme.background))
                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottomTrailing)
            }
            .frame(width: size, height: size)
        case let i as ChatAvatarInitial:
            Text(i.letter).font(.system(size: size * 0.36, weight: .bold)).foregroundStyle(theme.secondary)
                .frame(width: size, height: size).background(Circle().fill(theme.lightBackground))
                .accessibilityHidden(true)
        default:
            Circle().fill(theme.lightBackground).frame(width: size, height: size)
        }
    }
}

// MARK: - the Chats tab

/// A chat row's channel name (README "Chats"): one line with an ellipsis; at accessibility sizes up to three lines
/// that break only between words. Text breaks a word wider than its line inside the word, so when the widest word of
/// the name does not fit the room (AX5, "Photography" is about 250 pt), the name stays on one line with an
/// ellipsis instead (#3636).
struct ChatRowName: View {
    let title: String
    @Environment(\.dynamicTypeSize) private var typeSize

    private var words: [String] { title.split(whereSeparator: \.isWhitespace).map(String.init) }

    var body: some View {
        Group {
            if typeSize.isAccessibilitySize {
                ViewThatFits(in: .horizontal) {
                    // ideally as wide as its widest word, so it fits only when every word fits on a line
                    ZStack(alignment: .topLeading) {
                        ForEach(Array(words.enumerated()), id: \.offset) { _, word in
                            Text(verbatim: word).lineLimit(1).fixedSize().hidden().accessibilityHidden(true)
                        }
                        Text(title).lineLimit(3).frame(minWidth: 0, idealWidth: 0, maxWidth: .infinity, alignment: .leading)
                    }
                    Text(title).lineLimit(1)
                }
            } else {
                Text(title).lineLimit(1)
            }
        }
        .scaledFont(15, weight: .semibold)
    }
}

/// RN chatsContainer: search bar, results, the channel list, the status pill and the channel sheets.
struct ChatsTabView: View {
    @ObservedObject var observed: Observed<ChatsState>
    @EnvironmentObject private var app: AppContainer
    @EnvironmentObject private var session: Observed<SessionState>
    @Environment(\.appTheme) private var theme
    @State private var options: ChatRow?
    @State private var rename: RenameTarget?
    @State private var newGroup = false
    @Environment(\.dynamicTypeSize) private var typeSize

    struct RenameTarget: Identifiable {
        let id: String
        let name: String
    }

    private var model: ChatsModel { observed.model as! ChatsModel }

    var body: some View {
        let s = observed.state
        let mine = s.account != nil && s.account == session.state.username
        ZStack(alignment: .bottomTrailing) {
            VStack(spacing: 0) {
                if mine, let error = s.error, !s.isLoading, !s.rows.isEmpty {
                    Text(error).scaledFont(13).foregroundStyle(theme.dangerText).padding(.horizontal, 16).announces(error).accessibilityIdentifier("chats-error")
                }
                searchBar(s)
                // a connected chat says nothing; only a missing connection shows, in line
                if mine && !s.connected {
                    connectingNotice.padding(.horizontal, 16).padding(.vertical, 4).frame(maxWidth: .infinity, alignment: .leading)
                }
                // the first load draws the rows' shape; a search or a reload over rows keeps the spinner
                if mine && s.isLoading && s.rows.isEmpty && !s.searching {
                    RowsSkeleton(count: 6, identifier: "chats-loading")
                } else if mine && (s.isLoading || s.searching) {
                    ProgressView().padding(.top, 12).accessibilityIdentifier("chats-loading")
                }
                List {
                    // the theme behind every row (no row sets its own colour)
                    Group {
                    if mine {
                        if let e = s.searchError { Text(e).scaledFont(13).foregroundStyle(theme.dangerText).announces(e, debounce: true, sticky: true).listRowSeparator(.hidden) }
                        if !s.channelResults.isEmpty {
                            heading(ChatUiCopy.shared.CHANNELS)
                            ForEach(s.channelResults, id: \.channel.id) { r in
                                resultRow(avatar: r.avatar, title: r.title, meta: nil, action: ChatUiCopy.shared.JOIN, id: "join-\(r.channel.id)") { model.join(result: r) }
                            }
                        }
                        if !s.userResults.isEmpty {
                            heading(ChatUiCopy.shared.USERS)
                            ForEach(s.userResults, id: \.user.id) { r in
                                resultRow(avatar: r.avatar, title: r.title, meta: r.handle, action: nil, id: "dm-\(r.user.id)") { model.startDirect(result: r) }
                            }
                        }
                        ForEach(s.rows, id: \.id) { row in
                            channelRow(row)
                        }
                        if s.rows.isEmpty && !s.isLoading {
                            Text(s.error ?? ChatsModel.companion.EMPTY)
                                .scaledFont(14).foregroundStyle(s.error != nil ? theme.dangerText : theme.secondary)
                                .multilineTextAlignment(.center).accessibilityIdentifier("chats-empty")
                                // README "Esie": resting on an empty list, sad when it failed to load
                                .esieAbove(s.error != nil ? .error : .empty).padding(.top, 48)
                                .listRowSeparator(.hidden)
                        }
                    }
                    // room under the last row for the Esie button (a fixed size, as every FAB)
                    Color.clear.frame(height: FabMetrics.size + FabMetrics.margin * 2).listRowSeparator(.hidden).accessibilityHidden(true)
                    }
                    .themedRow()
                }
                .listStyle(.plain)
                .themedList()
                .refreshable { try? await model.refreshAndWait() }
                .accessibilityElement(children: .contain)
        .accessibilityIdentifier("chats-list")
            }
            if mine && s.connected {
                EsieFab { app.openDirectMessage(OfficialAccounts.shared.ESIE_USERNAME) }
            }
        }
        .onAppear {
            model.show()
            #if DEBUG
            // -demoChatNewGroup YES (fake data only): the New group sheet opens by itself (screenshots)
            if app.options.fakeData, UserDefaults.standard.bool(forKey: "demoChatNewGroup") {
                DispatchQueue.main.asyncAfter(deadline: .now() + 3) { newGroup = true }
            }
            #endif
        }
        .onChange(of: s.open) { _, open in
            guard let open else { return }
            model.consumeOpen()
            app.push(open.screen)
        }
        .confirmationDialog(options.map { model.actionsTitle(row: $0) } ?? "", isPresented: Binding(get: { options != nil }, set: { if !$0 { options = nil } }),
                            titleVisibility: .visible, presenting: options) { row in
            ForEach(model.actions(row: row), id: \.self) { action in
                Button(action.label, role: action.destructive ? .destructive : nil) {
                    if action == .rename { rename = RenameTarget(id: row.id, name: row.channel.groupName ?? "") } else { model.perform(row: row, action: action) }
                }
                .accessibilityIdentifier("channel-option-\(action.name)")
            }
        }
        .themedSheet(item: $rename) { r in RenameGroupSheet(env: app.env, channelId: r.id, name: r.name) }
        .themedSheet(isPresented: $newGroup) {
            NewGroupSheet(env: app.env) { id in
                newGroup = false
                model.groupCreated(channelId: id)
            }
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("chats-tab")
    }

    private func searchBar(_ s: ChatsState) -> some View {
        // at accessibility text sizes the buttons go under the field, which keeps the full width (beside them the
        // field shrank its text to fit)
        AdaptiveStack(horizontalAlignment: .trailing, spacing: 8) {
            // the field grows with the text size (a fixed 40 pt height drew the text shrunk at large sizes)
            HStack(spacing: 6) {
                Image(appIcon: .search).foregroundStyle(theme.icon).accessibilityHidden(true)
                TextField(ChatsModel.companion.SEARCH_PLACEHOLDER, text: Binding(get: { s.query }, set: { model.setQuery(text: $0) }))
                    .font(.body)
                    .textInputAutocapitalization(.never).autocorrectionDisabled()
                    .accessibilityIdentifier("chats-search")
                if !s.query.isEmpty {
                    Button { model.setQuery(text: "") } label: { Image(appIcon: .clear, filled: true).foregroundStyle(theme.icon).tapTarget() }
                        .accessibilityLabel(UiCopy.shared.CLEAR)
                }
            }
            .padding(.horizontal, 12).padding(.vertical, 6).frame(maxWidth: .infinity, minHeight: minTapTarget)
            .background(Capsule().fill(theme.lightBackground))
            HStack(spacing: 8) { searchButtons(s) }
        }
        .padding(.horizontal, 16).padding(.vertical, 8)
    }

    @ViewBuilder private func searchButtons(_ s: ChatsState) -> some View {
        // icon buttons keep their size; long press shows them enlarged at accessibility text sizes
        Button { model.toggleSort() } label: {
            Image(appIcon: .sortAz).foregroundStyle(s.sortByName ? theme.accent : theme.icon)
                .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
                .frame(width: minTapTarget, height: minTapTarget).background(Circle().fill(s.sortByName ? theme.lightBackground : .clear))
        }
        .accessibilityLabel(ChatUiCopy.shared.SORT_BY_NAME)
        .accessibilityAddTraits(s.sortByName ? .isSelected : [])
        .largeContent(ChatUiCopy.shared.SORT_BY_NAME, appIcon: .sortAz)
        .accessibilityIdentifier("chats-sort")
        if s.canStartGroup {
            Button { newGroup = true } label: {
                Image(appIcon: .groupAdd).foregroundStyle(theme.icon).dynamicTypeSize(...DynamicTypeSize.xxxLarge)
                    .frame(width: minTapTarget, height: minTapTarget)
            }
            .accessibilityLabel(ChatNewGroupState.companion.TITLE)
            .largeContent(ChatNewGroupState.companion.TITLE, appIcon: .groupAdd)
            .accessibilityIdentifier("chats-new-group")
        }
    }

    private func heading(_ text: String) -> some View {
        Text(text).scaledFont(13, weight: .bold).foregroundStyle(theme.secondary).accessibilityAddTraits(.isHeader).listRowSeparator(.hidden)
    }

    private func channelRow(_ row: ChatRow) -> some View {
        HStack(spacing: 12) {
            // VoiceOver: one stop for the conversation (name, favourite, muted, time), the unread count and the
            // options button stay their own stops, and the options are also an action on the row
            HStack(spacing: 12) {
                // at accessibility sizes the avatar gives its width to the name, and the favourite and muted marks go
                // under it, so a long name wraps between words instead of breaking inside one
                if !typeSize.isAccessibilitySize { ChatAvatarView(avatar: row.avatar, size: 44) }
                VStack(alignment: .leading, spacing: 2) {
                    AdaptiveStack(spacing: 4) {
                        ChatRowName(title: row.title).foregroundStyle(theme.text)
                        if row.official { OfficialBadge() }
                        if row.favorite { Image(appIcon: .star, filled: true).scaledFont(12).foregroundStyle(ChatColors.star).accessibilityLabel(ChatUiCopy.shared.FAVORITE) }
                        if row.muted { Image(appIcon: .notificationsOff).scaledFont(12).foregroundStyle(theme.icon).accessibilityLabel(UiCopy.shared.MUTED) }
                    }
                    if !row.time.isEmpty { Text(row.time).scaledFont(12).foregroundStyle(theme.secondary).lineLimit(typeSize.isAccessibilitySize ? 2 : 1).accessibilityIdentifier("chat-row-time") }
                }
                Spacer(minLength: 0)
            }
            .accessibilityElement(children: .combine)
            .accessibilityAddTraits(.isButton)
            .accessibilityAction { app.push(model.open(row: row), fromList: true) }
            .accessibilityAction(named: ChatUiCopy.shared.CHANNEL_OPTIONS) { options = row }
            if row.unread > 0 {
                Text(Fmt.int(row.unread)).scaledFont(12, weight: .bold).foregroundStyle(.white)
                    .padding(.horizontal, 8).padding(.vertical, 4).background(Capsule().fill(theme.accent))
                    .accessibilityLabel(ShellUiCopy.shared.tabUnread(title: row.title, count: Fmt.int(row.unread)))
                    .accessibilityIdentifier("chat-unread-\(row.id)")
            }
            Button { options = row } label: {
                Image(appIcon: .more).foregroundStyle(theme.icon).frame(width: 32, height: 32).tapTarget()
            }
            .buttonStyle(.borderless)
            .accessibilityLabel(ChatUiCopy.shared.CHANNEL_OPTIONS)
            .largeContent(ChatUiCopy.shared.CHANNEL_OPTIONS, appIcon: .more)
            .accessibilityIdentifier("chat-options-\(row.id)")
        }
        .contentShape(Rectangle())
        .onTapGesture { app.push(model.open(row: row), fromList: true) }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("chat-row-\(row.id)")
        .listRowSeparator(.hidden)
    }

    private func resultRow(avatar: ChatAvatar, title: String, meta: String?, action: String?, id: String, onAction: @escaping () -> Void) -> some View {
        HStack(spacing: 12) {
            ChatAvatarView(avatar: avatar, size: 36)
            VStack(alignment: .leading, spacing: 2) {
                Text(title).scaledFont(15, weight: .semibold).foregroundStyle(theme.text).lineLimit(typeSize.isAccessibilitySize ? 3 : 1)
                if let meta { Text(meta).scaledFont(12).foregroundStyle(theme.secondary).lineLimit(typeSize.isAccessibilitySize ? 2 : 1) }
            }
            Spacer(minLength: 0)
            Button(action: onAction) {
                if let action {
                    ChatPillLabel(text: action)
                } else {
                    Image(appIcon: .chat, filled: true).foregroundStyle(theme.accentText).frame(width: 32, height: 32).tapTarget()
                }
            }
            .buttonStyle(.borderless)
            .accessibilityLabel(action ?? UiCopy.shared.MESSAGE)
            .accessibilityIdentifier(id)
        }
        .listRowSeparator(.hidden)
    }

    /// The chat is not connected (yet, or any more): a dot and the connecting copy, in line under the search bar.
    private var connectingNotice: some View {
        HStack(spacing: 6) {
            Circle().fill(ChatColors.connecting).frame(width: 8, height: 8).accessibilityHidden(true)
            Text(ChatsModel.companion.CONNECTING).scaledFont(12).foregroundStyle(theme.text)
        }
        .padding(.horizontal, 12).padding(.vertical, 8)
        .background(Capsule().fill(theme.lightBackground))
        .accessibilityElement(children: .combine)
        .accessibilityAddTraits(.updatesFrequently)
        .accessibilityIdentifier("chats-offline")
    }
}

/// The button that joins a channel: in the search results and in place of a conversation the reader is not in.
private struct ChatPillLabel: View {
    @Environment(\.appTheme) private var theme
    let text: String

    var body: some View {
        Text(text).scaledFont(13, weight: .bold).foregroundStyle(theme.accentText)
            .padding(.horizontal, 14).padding(.vertical, 6).overlay(Capsule().stroke(theme.accent)).tapTarget()
    }
}

/// The round button over the chats list that opens the direct message with Esie (as "Ask Esie" does), in the FAB's
/// place and size ([FabMetrics]) on the theme's card colour.
private struct EsieFab: View {
    let action: () -> Void
    @Environment(\.appTheme) private var theme

    var body: some View {
        Button(action: action) {
            EsieView(mood: .rest, height: 44)
                .frame(width: FabMetrics.size, height: FabMetrics.size)
                .clipShape(Circle())
                .background(Circle().fill(theme.lightBackground).shadow(color: .black.opacity(0.3), radius: 8, y: 4))
        }
        .buttonStyle(PressScaleStyle(scale: 0.92))
        .padding(FabMetrics.margin)
        .accessibilityLabel(ChatUiCopy.shared.CHAT_WITH_ESIE)
        .accessibilityIdentifier("chats-esie-fab")
    }
}

// MARK: - group sheets

/// RN chatRenameGroupSheet.
struct RenameGroupSheet: View {
    @StateObject private var model: Observed<ChatRenameState>
    @Environment(\.dismiss) private var dismiss
    @Environment(\.appTheme) private var theme

    init(env: AppEnvironment, channelId: String, name: String) {
        _model = StateObject(wrappedValue: Observed(env.chat.renameModel(channelId: channelId, currentName: name), ownsModel: true))
    }

    private var rename: ChatRenameModel { model.model as! ChatRenameModel }

    var body: some View {
        let s = model.state
        FittedSheetScroll { VStack(alignment: .leading, spacing: 12) {
            Text(ChatRenameState.companion.TITLE).scaledFont(18, weight: .bold).foregroundStyle(theme.text).accessibilityAddTraits(.isHeader)
            Text(ChatRenameState.companion.HINT).scaledFont(13).foregroundStyle(theme.secondary)
            TextField(ChatRenameState.companion.PLACEHOLDER, text: Binding(get: { s.value }, set: { rename.setValue(text: $0) }))
                .textFieldStyle(.roundedBorder).submitLabel(.done).onSubmit { rename.save() }
                .accessibilityIdentifier("rename-field")
            if let message = s.message { Text(message).scaledFont(13).foregroundStyle(theme.dangerText).announces(message).accessibilityIdentifier("rename-error") }
            Button { rename.save() } label: {
                ZStack { if s.saving { ProgressView().tint(.white) } else { Text(UiCopy.shared.SAVE).bold() } }.frame(maxWidth: .infinity, minHeight: 32)
            }
            .buttonStyle(.prominentFill).disabled(!s.canSave)
            .accessibilityIdentifier("rename-save")
            Button(UiCopy.shared.CANCEL) { dismiss() }.frame(maxWidth: .infinity).tapTarget()
        }
        .padding(20) }
        .fittedDetents()
        .onChange(of: s.saved) { _, saved in if saved != nil { dismiss() } }
        .accessibilityElement(children: .contain)
        .holdsSheet(!s.unchanged || s.saving)
        .accessibilityIdentifier("rename-sheet")
    }
}

/// RN chatNewGroupSheet.
struct NewGroupSheet: View {
    @StateObject private var model: Observed<ChatNewGroupState>
    @EnvironmentObject private var app: AppContainer
    @Environment(\.dismiss) private var dismiss
    @Environment(\.appTheme) private var theme
    @Environment(\.dynamicTypeSize) private var typeSize
    let onCreated: (String) -> Void

    init(env: AppEnvironment, onCreated: @escaping (String) -> Void) {
        _model = StateObject(wrappedValue: Observed(env.chat.doNewGroupModel(), ownsModel: true))
        self.onCreated = onCreated
    }

    private var group: ChatNewGroupModel { model.model as! ChatNewGroupModel }

    var body: some View {
        let s = model.state
        // scrolls as a whole when large text makes it taller than the sheet
        ScrollView { VStack(alignment: .leading, spacing: 12) {
            Text(ChatNewGroupState.companion.TITLE).scaledFont(18, weight: .bold).foregroundStyle(theme.text).accessibilityAddTraits(.isHeader)
            Text(ChatNewGroupState.companion.HINT).scaledFont(13).foregroundStyle(theme.secondary)
            if !s.selected.isEmpty {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 6) {
                        ForEach(s.selected, id: \.self) { name in
                            Button { group.remove(username: name) } label: {
                                HStack(spacing: 4) {
                                    AvatarView(url: PostCard.companion.avatarUrl(account: name, proxyBase: app.env.proxyBase, size: "small"), size: 20)
                                    Text("@\(name)").scaledFont(13).foregroundStyle(theme.text)
                                    Image(appIcon: .close).scaledFont(11, weight: .semibold).foregroundStyle(theme.secondary)
                                }
                                .padding(.horizontal, 8).padding(.vertical, 4).background(Capsule().fill(theme.lightBackground))
                                .tapTarget()
                            }
                            .accessibilityLabel(ChatUiCopy.shared.removeUser(username: name)).accessibilityIdentifier("chip-\(name)")
                        }
                    }
                }
            }
            TextField(s.placeholder, text: Binding(get: { s.term }, set: { group.setTerm(text: $0) }))
                .textFieldStyle(.roundedBorder).textInputAutocapitalization(.never).autocorrectionDisabled()
                .disabled(s.atLimit).accessibilityIdentifier("group-search")
            if s.showsResults {
                let visible = group.visible
                if s.searching && visible.isEmpty {
                    ProgressView().frame(maxWidth: .infinity)
                } else if visible.isEmpty {
                    Text(s.emptyText).scaledFont(13).foregroundStyle(theme.secondary).accessibilityIdentifier("group-empty")
                } else {
                    ScrollView {
                        VStack(alignment: .leading, spacing: 0) {
                            ForEach(visible, id: \.username) { p in
                                Button { group.add(username: p.username) } label: {
                                    HStack(spacing: 10) {
                                        AvatarView(url: p.account.map { PostCard.companion.avatarUrl(account: $0, proxyBase: app.env.proxyBase, size: "small") } ?? "", size: 28)
                                        Text("@\(p.username)").foregroundStyle(theme.text)
                                        Spacer()
                                    }
                                    .padding(.vertical, 8).frame(minHeight: minTapTarget).contentShape(Rectangle())
                                }
                                .accessibilityIdentifier("person-\(p.username)")
                            }
                        }
                    }
                    .frame(maxHeight: typeSize.isAccessibilitySize ? 420 : 220)
                    .scrollBounceBehavior(.basedOnSize)
                }
            }
            if let error = s.error { Text(error).scaledFont(13).foregroundStyle(theme.dangerText).announces(error).accessibilityIdentifier("group-error") }
            Button { group.create() } label: {
                ZStack { if s.creating { ProgressView().tint(.white) } else { Text(ChatNewGroupState.companion.CREATE).bold() } }.frame(maxWidth: .infinity, minHeight: 32)
            }
            .buttonStyle(.prominentFill).disabled(!s.canCreate)
            .accessibilityIdentifier("group-create")
            Button(UiCopy.shared.CANCEL) { dismiss() }.frame(maxWidth: .infinity).tapTarget()
        }
        .padding(20) }
        .scrollBounceBehavior(.basedOnSize)
        .presentationDetents([.large])
        .onChange(of: s.createdChannelId) { _, id in if let id { onCreated(id) } }
        .accessibilityElement(children: .contain)
        .holdsSheet(!s.selected.isEmpty || !s.term.isEmpty || s.creating)
        .accessibilityIdentifier("new-group-sheet")
    }
}

// MARK: - a conversation

/// Sheets of a conversation.
private enum ThreadSheet: Identifiable {
    case options(ChatMessageItem)
    case emoji(ChatMessageItem)
    case reactors(ChatMessageItem, String)
    case pinned
    case members
    case rename
    case translate(ChatMessageItem)
    case picker

    var id: String {
        switch self {
        case let .options(i): return "options:\(i.rowId)"
        case let .emoji(i): return "emoji:\(i.rowId)"
        case let .reactors(i, e): return "reactors:\(i.rowId):\(e)"
        case .pinned: return "pinned"
        case .members: return "members"
        case .rename: return "rename"
        case let .translate(i): return "translate:\(i.rowId)"
        case .picker: return "picker"
        }
    }
}

/// RN chatThreadContainer: header, the message list (newest at the bottom), notices, the composer and the sheets.
struct ChatThreadView: View {
    @StateObject private var model: Observed<ChatThreadState>
    @Environment(\.motion) private var motion
    @EnvironmentObject private var app: AppContainer
    @Environment(\.appTheme) private var theme
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.dismiss) private var dismiss
    @Environment(\.isInPane) private var isInPane
    /// False while a screen it opened covers it in the pane (it stays mounted there): no live messages marked read
    @Environment(\.isPaneTop) private var isPaneTop
    @Environment(\.dynamicTypeSize) private var typeSize
    @State private var sheet: ThreadSheet?
    /// "Choose from Library" or "Choose from Files" for an attachment (RN #3561), and the Files importer while open.
    @State private var attachChoice = false
    @State private var files: MediaSurface?
    @State private var removeTarget: ChatMessageItem?
    @State private var groupOptions = false
    @State private var onScreen = false

    /// [item]: its place in the navigation, which keeps the conversation's model (`AppContainer.work`).
    init(item: Int64, screen: AppScreenChatThread, app: AppContainer) {
        _model = StateObject(wrappedValue: app.work(item) {
            Observed(app.env.chat.threadModel(channelId: screen.channelId, type: screen.type), ownsModel: true)
        })
    }

    private var thread: ChatThreadModel { model.model as! ChatThreadModel }

    var body: some View {
        let s = model.state
        VStack(spacing: 0) {
            // in the pane its title and chips are in the pane's header (one header, not two)
            if !isInPane { header(s) }
            if s.showDmWarning { dmWarning }
            // the messages stay, so nothing else on screen tells that they are not what the chat has now
            if let error = s.refreshError { chatNotLoaded(error, id: "chat-refresh-error") { thread.refresh() } }
            messages(s)
            if let typing = s.typing {
                Text("•••  \(typing)").scaledFont(12).foregroundStyle(theme.secondary)
                    .frame(maxWidth: .infinity, alignment: .leading).padding(.horizontal, 16).accessibilityIdentifier("chat-typing")
            }
            if let ban = s.banText { notice("⏳", ban).accessibilityIdentifier("chat-ban") }
            if s.join == nil { ChatComposer(observed: model) { attachChoice = true } }
        }
        .mediaSourceChooser(isPresented: $attachChoice, options: MediaSourceMenus.shared.attachment(),
                            identifier: { $0 == .files ? "chat-attach-files" : "chat-attach-library" }) { source in
            if source == .files { files = .chat } else { sheet = .picker }
        }
        .mediaFileImporter(surface: $files) { _, images in if let image = images.first { thread.attach(file: image) } }
        .background(theme.background)
        .screenBarItem(.principal, shown: isInPane) { title(s) }
        .screenBarItem(.trailing, shown: isInPane) { chips(s) }
        // its own header instead of the bar; in the pane the bar is the list's too and stays
        .toolbar(isInPane ? .automatic : .hidden, for: .navigationBar)
        .onAppear {
            thread.start()
            onScreen = true
            thread.setActive(on: scenePhase == .active && isPaneTop)
            #if DEBUG
            // -demoChatOptions YES (fake data only): the options sheet of the newest message of someone else (screenshots)
            if app.options.fakeData, UserDefaults.standard.bool(forKey: "demoChatOptions") {
                DispatchQueue.main.asyncAfter(deadline: .now() + 4) {
                    if let item = model.state.items.compactMap({ $0 as? ChatMessageItem }).first(where: { !$0.own }) { sheet = .options(item) }
                }
            }
            #endif
        }
        .onDisappear {
            onScreen = false
            thread.setActive(on: false)
        }
        .onChange(of: scenePhase) { _, phase in thread.setActive(on: onScreen && phase == .active && isPaneTop) }
        .onChange(of: isPaneTop) { _, top in thread.setActive(on: onScreen && scenePhase == .active && top) }
        .onChange(of: s.join) { _, join in
            guard join != nil else { return }
            // the reader is not in the conversation any more: what is open over it offers nothing now
            sheet = nil
            removeTarget = nil
            groupOptions = false
            attachChoice = false
            files = nil
        }
        .themedSheet(item: $sheet) { sheet in sheetView(sheet, s) }
        .alert(ChatThreadModel.companion.REMOVE_TITLE, isPresented: Binding(get: { removeTarget != nil }, set: { if !$0 { removeTarget = nil } }), presenting: removeTarget) { item in
            Button(UiCopy.shared.CANCEL, role: .cancel) {}
            Button(ChatUiCopy.shared.DELETE_MESSAGE, role: .destructive) { thread.remove(item: item) }.accessibilityIdentifier("chat-confirm-remove")
        } message: { _ in Text(ChatThreadModel.companion.REMOVE_BODY) }
        .alert(UiCopy.shared.FAIL, isPresented: Binding(get: { s.alert != nil }, set: { if !$0 { thread.clearAlert() } })) {
            Button(UiCopy.shared.OK, role: .cancel) { thread.clearAlert() }
        } message: { Text(s.alert ?? "") }
        .confirmationDialog(s.title, isPresented: $groupOptions, titleVisibility: .visible) {
            Button(ChatChannelAction.members.label) { sheet = .members }.accessibilityIdentifier("group-option-members")
            if s.groupOwner { Button(ChatChannelAction.rename.label) { sheet = .rename }.accessibilityIdentifier("group-option-rename") }
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("chat-thread")
    }

    /// The conversation's name (and the official badge): the header's start, or the pane header's middle.
    private func title(_ s: ChatThreadState) -> some View {
        HStack(spacing: 6) {
            Text(s.title).scaledFont(16, weight: .semibold).foregroundStyle(theme.text).lineLimit(typeSize.isAccessibilitySize ? 2 : 1)
                .accessibilityAddTraits(.isHeader)
                .accessibilityIdentifier("chat-title")
            if s.official { OfficialBadge() }
        }
    }

    /// Members, pinned messages and a group's options; none of them beside the question to join.
    @ViewBuilder private func chips(_ s: ChatThreadState) -> some View {
        if s.join == nil {
            chip(.members, s.memberCount > 0 ? "\(s.memberCount)" : nil, label: ChatUiCopy.shared.MEMBERS, id: "chat-members") { sheet = .members }
            if s.pinnedCount > 0 { chip(.pin, "\(s.pinnedCount)", label: ChatUiCopy.shared.PINNED_MESSAGES, id: "chat-pinned") { sheet = .pinned } }
            if s.isGroup { chip(.more, nil, label: ChatUiCopy.shared.GROUP_OPTIONS, id: "chat-group-options") { groupOptions = true } }
        }
    }

    private func header(_ s: ChatThreadState) -> some View {
        VStack(spacing: 0) {
            HStack(spacing: 8) {
                // in the pane its back button is the pane's own
                if !isInPane {
                    Button { dismiss() } label: { Image(appIcon: .back).scaledFont(20).foregroundStyle(theme.icon).tapTarget() }
                        .accessibilityLabel(UiCopy.shared.BACK)
                        .largeContent(UiCopy.shared.BACK, appIcon: .back)
                        .accessibilityIdentifier("chat-back")
                }
                title(s).frame(maxWidth: .infinity, alignment: .leading).padding(.leading, 8)
                chips(s)
            }
            .padding(.horizontal, 12).padding(.vertical, 10)
            Rectangle().fill(theme.border.opacity(0.4)).frame(height: 0.5)
        }
    }

    private func chip(_ icon: AppIcon, _ count: String?, label: String, id: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack(spacing: 4) {
                Image(appIcon: icon).scaledFont(14).foregroundStyle(theme.icon)
                if let count { Text(count).scaledFont(12, weight: .semibold).foregroundStyle(theme.text) }
            }
            .padding(.horizontal, 6).padding(.vertical, 4).background(RoundedRectangle(cornerRadius: 12).fill(theme.lightBackground))
            .tapTarget()
        }
        .accessibilityLabel(label)
        .accessibilityValue(count ?? "")
        .largeContent(count.map { "\(label) \($0)" } ?? label, appIcon: icon)
        .accessibilityIdentifier(id)
    }

    private var dmWarning: some View {
        HStack(alignment: .top, spacing: 8) {
            Image(appIcon: .warning).foregroundStyle(theme.warningText).accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 4) {
                Text(ChatThreadModel.companion.DM_WARNING_TITLE).scaledFont(14, weight: .bold).accessibilityAddTraits(.isHeader)
                Text(ChatThreadModel.companion.DM_WARNING_BODY).scaledFont(13)
                Button { app.push(AppScreenSettings.shared) } label: {
                    Text(ChatThreadModel.companion.DM_WARNING_SETTINGS).scaledFont(13, weight: .bold).underline()
                }
                .accessibilityIdentifier("dm-warning-settings")
            }
            .foregroundStyle(theme.warningText)
            Spacer(minLength: 0)
            Button { thread.dismissDmWarning() } label: { Image(appIcon: .close).foregroundStyle(theme.warningText).tapTarget() }
                .accessibilityLabel(UiCopy.shared.CLOSE).accessibilityIdentifier("dm-warning-close")
        }
        .padding(12)
        .background(RoundedRectangle(cornerRadius: 10).fill(theme.warningBackground))
        .overlay(RoundedRectangle(cornerRadius: 10).stroke(theme.warningBorder))
        .padding(.horizontal, 16).padding(.top, 12)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("dm-warning")
    }

    private func notice(_ icon: String, _ text: String) -> some View {
        HStack(alignment: .top, spacing: 8) {
            Text(icon).accessibilityHidden(true)
            Text(text).scaledFont(13).foregroundStyle(theme.warningText)
            Spacer(minLength: 0)
        }
        .padding(12)
        .background(RoundedRectangle(cornerRadius: 10).fill(theme.warningBackground))
        .overlay(RoundedRectangle(cornerRadius: 10).stroke(theme.warningBorder))
        .padding(.horizontal, 16).padding(.vertical, 6)
    }

    private func messages(_ s: ChatThreadState) -> some View {
        // RN's list is inverted (FlatList `inverted`, Android `reverseLayout`), and so is this one: the scroll view is
        // flipped and its rows flipped back, so the newest message is the scroll view's start. It opens there with no
        // bottom anchor to resolve against rows not laid out yet, and an older page is added at the end (on screen,
        // above) without moving what is shown. A bottom-anchored stack in reading order instead opened at its top for
        // a moment: the oldest row's appearance loaded the page before, which went in above and pushed the view up
        // into old history (or blank space) page after page.
        ScrollViewReader { proxy in
            ScrollView {
                LazyVStack(spacing: 0) {
                    if s.account != nil {
                        ForEach(s.items, id: \.rowId) { item in
                            VStack(spacing: 0) {
                                if item.rowId == s.unreadItemId { unreadMarker }
                                row(item)
                            }
                            .chatFlipped()
                            .id(item.rowId)
                            .onAppear { if item.rowId == s.items.last?.rowId { thread.loadMore() } }
                        }
                        Group {
                            if s.isLoading { ProgressView().padding(16) } else if let error = s.olderError, !s.items.isEmpty {
                                chatNotLoaded(error, id: "chat-older-error") { thread.retryOlder() }
                            } else if !s.hasMore && !s.items.isEmpty {
                                Text(ChatThreadModel.companion.NO_MORE).scaledFont(12).foregroundStyle(theme.secondary).padding(16)
                                    .accessibilityIdentifier("chat-no-more")
                            }
                        }
                        .chatFlipped()
                    }
                }
                .padding(.horizontal, 12).padding(.vertical, 8)
            }
            .chatFlipped()
            .refreshable { try? await thread.refreshAndWait() }
            .overlay {
                if s.account != nil, s.items.isEmpty, s.loaded, !s.isLoading {
                    VStack(spacing: 8) {
                        Text(s.error ?? ChatThreadModel.companion.EMPTY).scaledFont(14).foregroundStyle(s.error != nil ? theme.dangerText : theme.secondary)
                            .multilineTextAlignment(.center).announces(s.error).accessibilityIdentifier("chat-empty")
                        // over a join prompt it is the join that failed
                        if s.error != nil, s.joinNotice == nil {
                            Button { thread.retryOlder() } label: { Text(UiCopy.shared.RETRY).scaledFont(14, weight: .bold).foregroundStyle(theme.accentText).tapTarget() }
                                .accessibilityIdentifier("chat-empty-retry")
                        }
                    }
                    .padding(32)
                }
                if let notice = s.joinNotice { joinPrompt(notice, s) }
            }
            .onChange(of: s.scrollTo) { _, id in
                guard let id else { return }
                withAnimation(motion.scroll) { proxy.scrollTo(id, anchor: .center) }
                thread.consumeScroll()
            }
            .accessibilityElement(children: .contain)
        .accessibilityIdentifier("chat-messages")
        }
    }

    /// What of the conversation could not be read, on one line with Retry (Android `NotLoaded`).
    private func chatNotLoaded(_ error: String, id: String, retry: @escaping () -> Void) -> some View {
        AdaptiveStack {
            Text(error).scaledFont(13, relativeTo: .footnote).foregroundStyle(theme.dangerText).announces(error).accessibilityIdentifier(id)
            Spacer(minLength: 0)
            Button(action: retry) { Text(UiCopy.shared.RETRY).scaledFont(13, weight: .bold).foregroundStyle(theme.accentText).tapTarget() }
                .accessibilityIdentifier("\(id)-retry")
        }
        .padding(.horizontal, 16)
    }

    /// In place of the messages of a channel the reader is not in: what they can do, the button, and why it did not work.
    private func joinPrompt(_ notice: String, _ s: ChatThreadState) -> some View {
        VStack(spacing: 16) {
            Text(notice).scaledFont(14).foregroundStyle(theme.secondary).announces(notice).accessibilityIdentifier("chat-join-notice")
            if s.join == .ask {
                Button { thread.join() } label: { ChatPillLabel(text: ChatUiCopy.shared.JOIN) }.accessibilityIdentifier("chat-join")
            }
            if s.join == .joining { ProgressView() }
            if let error = s.error {
                Text(error).scaledFont(14).foregroundStyle(theme.dangerText).announces(error).accessibilityIdentifier("chat-join-error")
            }
        }
        .multilineTextAlignment(.center).padding(32)
    }

    private var unreadMarker: some View {
        HStack(spacing: 8) {
            Rectangle().fill(theme.danger).frame(height: 1)
            Text(ChatThreadModel.companion.NEW_MESSAGES).scaledFont(12, weight: .bold).foregroundStyle(theme.dangerText).fixedSize()
            Rectangle().fill(theme.danger).frame(height: 1)
        }
        .padding(.vertical, 8)
        .accessibilityElement(children: .combine)
        .accessibilityAddTraits(.isHeader)
        .accessibilityIdentifier("chat-unread-marker")
    }

    @ViewBuilder
    private func row(_ item: ChatItem) -> some View {
        switch item {
        case let m as ChatMessageItem:
            ChatMessageBubble(
                item: m,
                onLongPress: { sheet = .options(m) },
                onReact: { thread.react(item: m, emojiName: $0) },
                onReactors: { sheet = .reactors(m, $0) },
                actions: thread.actions(item: m),
                onAction: { perform($0, m) },
                highlighted: model.state.highlightId == m.rowId,
                onQuote: { thread.openQuote(postId: $0) }
            )
        case let j as ChatJoinItem: joinPill(j)
        case let g as ChatJoinGroupItem: JoinGroupPill(item: g) { joinPill($0) }
        case let n as ChatNoticeItem: pill { Text(n.text).scaledFont(12).foregroundStyle(theme.secondary) }.accessibilityIdentifier("chat-notice-\(n.rowId)")
        default: EmptyView()
        }
    }

    private func joinPill(_ j: ChatJoinItem) -> some View {
        pill {
            HStack(spacing: 4) {
                if let name = j.name {
                    Button { if let a = j.account { app.sheet = .quickProfile(a) } } label: {
                        Text(name).scaledFont(12, weight: .bold).foregroundStyle(theme.accentText)
                    }
                    .disabled(j.account == nil)
                }
                Text(j.text).scaledFont(12).foregroundStyle(theme.secondary)
            }
        }
        .accessibilityIdentifier("chat-join-\(j.rowId)")
    }

    private func pill<C: View>(@ViewBuilder _ content: () -> C) -> some View {
        content()
            .padding(.horizontal, 12).padding(.vertical, 4)
            .background(RoundedRectangle(cornerRadius: 12).fill(theme.lightBackground))
            .frame(maxWidth: .infinity)
            .padding(.vertical, 4)
    }

    @ViewBuilder
    private func sheetView(_ sheet: ThreadSheet, _ s: ChatThreadState) -> some View {
        switch sheet {
        case let .options(item):
            MessageOptionsSheet(item: item, actions: thread.actions(item: item)) { choice in
                self.sheet = nil
                switch choice {
                case let .react(name): thread.react(item: item, emojiName: name)
                case .more: DispatchQueue.main.asyncAfter(deadline: .now() + 0.4) { self.sheet = .emoji(item) }
                case let .action(action): perform(action, item)
                }
            }
        case let .emoji(item):
            EmojiPickerSheet { name in
                self.sheet = nil
                thread.react(item: item, emojiName: name)
            }
        case let .reactors(item, emoji):
            ReactorsSheet(model: thread.reactorsModel(item: item, emojiName: emoji)) { name in
                self.sheet = nil
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.4) { app.sheet = .quickProfile(name) }
            }
        case .pinned:
            PinnedSheet(model: thread.pinnedModel(), canUnpin: s.canPin) { id in
                self.sheet = nil
                thread.scrollToMessage(postId: id)
            }
        case .members:
            MembersSheet(thread: thread) { name in
                self.sheet = nil
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.4) { app.sheet = .quickProfile(name) }
            }
        case .rename:
            RenameGroupSheet(env: app.env, channelId: thread.channelId, name: s.groupName)
        case let .translate(item):
            TranslationSheet(model: thread.translationModel(item: item, readerLanguage: app.readerLanguage))
        case .picker:
            PhotoPicker(limit: 1) { images in
                if let image = images.first { thread.attach(file: image) }
            }
            .ignoresSafeArea()
        }
    }

    private func perform(_ action: ChatMessageAction, _ item: ChatMessageItem) {
        switch action {
        case .reply: thread.replyTo(item: item)
        case .theCopy:
            UIPasteboard.general.string = thread.messageText(item: item)
            _ = app.env.ui.toast(text: ChatUiCopy.shared.COPIED_TO_CLIPBOARD)
        case .share:
            let text = thread.messageText(item: item)
            // the options sheet has to begin to close first; the helper waits for the rest of it
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.4) { SystemShare.present(text) }
        case .translate: DispatchQueue.main.asyncAfter(deadline: .now() + 0.4) { sheet = .translate(item) }
        case .edit: thread.startEdit(item: item)
        case .pin: thread.setPinned(postId: item.post.id, pinned: true, onDone: nil)
        case .unpin: thread.setPinned(postId: item.post.id, pinned: false, onDone: nil)
        case .remove: removeTarget = item
        default: break
        }
    }
}

/// "N people joined", expandable.
private struct JoinGroupPill<Row: View>: View {
    let item: ChatJoinGroupItem
    let row: (ChatJoinItem) -> Row
    @State private var open = false
    @Environment(\.appTheme) private var theme

    var body: some View {
        VStack(spacing: 0) {
            Button { open.toggle() } label: {
                Text(item.text).scaledFont(12).foregroundStyle(theme.secondary)
                    .padding(.horizontal, 12).padding(.vertical, 4)
                    .background(RoundedRectangle(cornerRadius: 12).fill(theme.lightBackground))
                    .fillsTouchArea()
            }
            // a 44 point touch area around the 22 point pill (#3778), the row's layout as it was
            .touchArea()
            .frame(maxWidth: .infinity).padding(.vertical, 4)
            .accessibilityIdentifier("chat-joins-\(item.rowId)")
            if open { ForEach(item.entries, id: \.rowId) { row($0) } }
        }
    }
}

/// One message: avatar and author for others, the quote, the text, images, the link card, time, reactions.
/// VoiceOver reads the author, quote, text and time as one stop, with the message options (reply, copy, edit, pin,
/// delete, ...) as its actions; images, the link card and reactions stay their own stops.
struct ChatMessageBubble: View {
    let item: ChatMessageItem
    let onLongPress: () -> Void
    let onReact: (String) -> Void
    let onReactors: (String) -> Void
    var actions: [ChatMessageAction] = []
    var onAction: (ChatMessageAction) -> Void = { _ in }
    /// The message a tapped quote led to: its row is tinted a moment.
    var highlighted = false
    /// A tap on the quote: the quoted message's id.
    var onQuote: (String) -> Void = { _ in }
    @State private var allLinks = false
    @Environment(\.motion) private var motion
    @EnvironmentObject private var app: AppContainer
    @Environment(\.appTheme) private var theme
    @Environment(\.dynamicTypeSize) private var typeSize

    var body: some View {
        let own = item.own
        // at accessibility sizes the side gap shrinks so the text keeps most of the width
        let gap: CGFloat = typeSize.isAccessibilitySize ? 16 : 40
        VStack(alignment: own ? .trailing : .leading, spacing: 4) {
            HStack(alignment: .top, spacing: 8) {
                if own { Spacer(minLength: gap) }
                if !own && !typeSize.isAccessibilitySize {
                    Button { if let a = item.authorAccount { app.sheet = .quickProfile(a) } } label: {
                        AvatarView(url: item.authorAccount.map { PostCard.companion.avatarUrl(account: $0, proxyBase: app.env.proxyBase, size: "small") } ?? "", size: 32)
                            .fillsTouchArea()
                    }
                    // a 44 point touch area around the 32 point avatar, the row's layout as it was
                    .touchArea()
                    .disabled(item.authorAccount == nil)
                    .accessibilityLabel(item.authorAccount.map { UiCopy.shared.profileOf(username: $0) } ?? "")
                    .accessibilityHidden(item.authorAccount == nil)
                }
                bubble(own)
                if !own { Spacer(minLength: gap) }
            }
            if !item.reactions.isEmpty { reactions(own) }
        }
        .padding(.vertical, 4)
        .background(RoundedRectangle(cornerRadius: 8).fill(theme.accent.opacity(highlighted ? 0.18 : 0)).accessibilityHidden(true))
        .animation(motion.reveal, value: highlighted)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("chat-message-\(item.rowId)")
    }

    private func bubble(_ own: Bool) -> some View {
        let text = own ? Color.white : theme.text
        // one column as wide as the widest part, so the time can sit on the trailing side without widening the bubble
        return Grid(alignment: .leading, horizontalSpacing: 0, verticalSpacing: 4) {
            VStack(alignment: .leading, spacing: 4) {
                if !own {
                    // the author's name opens the quick profile too: at accessibility sizes it is the only way there
                    // (the avatar gives the text its width)
                    HStack(spacing: 4) {
                        Text(item.author).scaledFont(13, weight: .bold).foregroundStyle(theme.accentText)
                            .contentShape(Rectangle())
                            // a long press opens the message options as anywhere on the bubble, and only a plain tap
                            // opens the profile (the long press wins exclusively, so its release never also taps)
                            .gesture(LongPressGesture(minimumDuration: 0.35).onEnded { _ in onLongPress() }
                                .exclusively(before: TapGesture().onEnded { if let a = item.authorAccount { app.sheet = .quickProfile(a) } }))
                        // the message label says it ([ChatBubbleText.label])
                        if item.authorOfficial { OfficialBadge() }
                    }
                    // VoiceOver reads the name in the message label and opens the profile through its action
                    .accessibilityHidden(true)
                }
                if let quote = item.quote {
                    ChatQuoteView(quote: quote, own: own, onClose: nil)
                        .contentShape(Rectangle())
                        // a plain tap goes to the quoted message; a long press opens the message options as anywhere
                        // on the bubble (the long press wins exclusively, so its release never also taps)
                        .gesture(LongPressGesture(minimumDuration: 0.35).onEnded { _ in onLongPress() }
                            .exclusively(before: TapGesture().onEnded { onQuote(quote.postId) }))
                }
                if !item.blocks.isEmpty {
                    ChatBlocksView(blocks: item.blocks, own: own, color: text, linkColor: own ? .white : theme.accentText)
                        .environment(\.openURL, OpenURLAction { url in
                            app.openChatLink(url.absoluteString)
                            return .handled
                        })
                        .accessibilityIdentifier("chat-text-\(item.rowId)")
                }
            }
            .accessibilityElement(children: .combine)
            .accessibilityLabel(ChatBubbleText.label(item))
            .confirmationDialog(ChatUiCopy.shared.MORE_MENU, isPresented: $allLinks) {
                ForEach(Array(ChatBubbleText.links(item).enumerated()), id: \.offset) { _, link in
                    Button(link.name) { app.openChatLink(link.url) }
                }
            }
            .accessibilityActions {
                // the links inside the text: a combined element cannot reach them by touch, so each is an action (the
                // first few; "More" lists them all), opened the way a tap opens them
                let links = ChatBubbleText.links(item)
                ForEach(Array(links.prefix(ChatBubbleText.linkActions).enumerated()), id: \.offset) { _, link in
                    Button(link.name) { app.openChatLink(link.url) }
                }
                if links.count > ChatBubbleText.linkActions {
                    Button(ChatUiCopy.shared.MORE_MENU) { allLinks = true }
                }
                if let quote = item.quote {
                    Button(ChatUiCopy.shared.GO_TO_QUOTED_MESSAGE) { onQuote(quote.postId) }
                }
                if !item.own, let author = item.authorAccount {
                    Button(UiCopy.shared.profileOf(username: author)) { app.sheet = .quickProfile(author) }
                }
                ForEach(actions, id: \.self) { action in
                    Button(action.label) { onAction(action) }
                }
                Button(ChatUiCopy.shared.MESSAGE_OPTIONS, action: onLongPress)
            }
            ForEach(Array(item.shownImages.enumerated()), id: \.offset) { index, url in
                // the last one drawn says how many more the gallery has
                let more = index == item.shownImages.count - 1 ? item.moreImages : 0
                Button { app.sheet = .gallery(item.images, index) } label: {
                    LoadedImageView(src: url, maxWidth: 220) { _ in }
                        .frame(width: 220, height: 160)
                        .overlay {
                            if more > 0 {
                                Color.black.opacity(0.5)
                                    .overlay { Text(ChatUiCopy.shared.moreImages(count: more)).scaledFont(24, weight: .bold).foregroundStyle(.white) }
                            }
                        }
                        .clipShape(RoundedRectangle(cornerRadius: 10))
                }
                .accessibilityLabel(UiCopy.shared.IMAGE)
                .accessibilityValue(more > 0 ? ChatUiCopy.shared.moreImagesLabel(count: more) : "")
            }
            if let card = item.card { ChatLinkCardView(card: card, own: own) { app.openChatLink(card.openUrl) } }
            HStack(spacing: 6) {
                // read as part of the message above
                Text(item.edited ? ChatUiCopy.shared.editedAt(time: item.time) : item.time).scaledFont(11).foregroundStyle(own ? Color.white.opacity(0.85) : theme.secondary)
                    .accessibilityHidden(true)
                if own {
                    // the 28 by 20 button's touch area (#3778), the bubble and the glyph as they were drawn: 44 points
                    // wide, and 4 points above and below it, 28 tall (WCAG 2.5.8's 24 at least). Above, the message's
                    // text ends 4 points over this line (a link at its end keeps its taps); below are the bubble's 8
                    // point padding, the message's 4 point gap and the reactions row, lifted 8 points, whose pills'
                    // touch areas start 4 points under the button
                    Button(action: onLongPress) { Image(appIcon: .more).scaledFont(12).foregroundStyle(.white).frame(minWidth: 28, minHeight: 20).fillsTouchArea() }
                        .touchArea(maxVertical: 4)
                        .accessibilityLabel(ChatUiCopy.shared.MESSAGE_OPTIONS)
                        .largeContent(ChatUiCopy.shared.MESSAGE_OPTIONS, appIcon: .more)
                        .accessibilityIdentifier("chat-message-actions-\(item.rowId)")
                }
            }
            // the time on the trailing side, as chat apps put it
            .gridCellAnchor(.trailing)
        }
        .padding(.horizontal, 12).padding(.vertical, 8)
        .background(UnevenRoundedRectangle(topLeadingRadius: own ? 16 : 4, bottomLeadingRadius: 16, bottomTrailingRadius: 16, topTrailingRadius: own ? 4 : 16)
            .fill(own ? theme.accent : theme.lightBackground))
        .contentShape(Rectangle())
        .onLongPressGesture(minimumDuration: 0.35, perform: onLongPress)
    }

    private func reactions(_ own: Bool) -> some View {
        // reactions wrap onto more lines instead of running off screen at large text
        // own messages' reactions on the trailing side, under the bubble (tester report: they sat on the left)
        ChipFlow(spacing: 4, trailing: own) {
            ForEach(item.reactions, id: \.emojiName) { pill in
                ReactionPillView(pill: pill, id: "chat-reaction-\(item.rowId)-\(pill.emojiName)", onReact: onReact, onReactors: onReactors)
            }
        }
        .padding(own ? .trailing : .leading, own || typeSize.isAccessibilitySize ? 0 : 40)
        // each pill's touch area is 44 points tall around a smaller pill: the row moves up by that margin so the
        // pills sit right under their message (the tester's report: too far from it)
        .padding(.top, -8)
        .frame(maxWidth: .infinity, alignment: own ? .trailing : .leading)
    }
}

/// The VoiceOver text of a message: author (for others), the quoted message, the text, edited and time.
enum ChatBubbleText {
    /// How many links of a message are actions of their own.
    static let linkActions = 5

    /// The message's links: shown text (for a link without text, a web link's host or the link itself) and the target
    /// as a tap opens it.
    static func links(_ item: ChatMessageItem) -> [(name: String, url: String)] { links(item.spans) }

    static func links(_ spans: [ChatSpan]) -> [(name: String, url: String)] {
        spans.compactMap { span in
            guard let raw = span.url else { return nil }
            let parsed = URL(string: raw)
            let name = span.text.trimmingCharacters(in: .whitespacesAndNewlines)
            // a web link without text is named by its host; any other (hive://sign/...) by the link as written
            let web = parsed?.scheme.map { ["http", "https"].contains($0.lowercased()) } ?? false
            return (name.isEmpty ? (web ? parsed?.host ?? raw : raw) : name, parsed?.absoluteString ?? raw)
        }
    }

    static func label(_ item: ChatMessageItem) -> String {
        var parts: [String] = []
        if !item.own { parts.append(item.author) }
        if !item.own && item.authorOfficial { parts.append(OfficialAccounts.shared.BADGE_LABEL) }
        if let quote = item.quote { parts.append(L.Native.Ios.A11yChat.quote(author: quote.author, text: quote.text)) }
        let text = item.spans.map(\.text).joined()
        if !text.isEmpty { parts.append(text) }
        if !item.images.isEmpty { parts.append(UiCopy.shared.IMAGE) }
        parts.append(item.edited ? ChatUiCopy.shared.editedAt(time: item.time) : item.time)
        return parts.joined(separator: ", ")
    }
}

struct ChatQuoteView: View {
    let quote: ChatQuote
    let own: Bool
    let onClose: (() -> Void)?
    @Environment(\.appTheme) private var theme

    var body: some View {
        HStack(spacing: 8) {
            Rectangle().fill(own ? Color.white : theme.accent).frame(width: 3).accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 2) {
                Text(quote.author).scaledFont(12, weight: .bold).foregroundStyle(own ? .white : theme.accentText)
                Text(quote.text).scaledFont(12).lineLimit(2).foregroundStyle(own ? Color.white.opacity(0.9) : theme.secondary)
            }
            .accessibilityElement(children: .ignore)
            .accessibilityLabel(L.Native.Ios.A11yChat.quote(author: quote.author, text: quote.text))
            Spacer(minLength: 0)
            if let onClose {
                Button(action: onClose) { Image(appIcon: .close).foregroundStyle(theme.icon).tapTarget() }
                    .accessibilityLabel(ChatUiCopy.shared.CANCEL_REPLY).accessibilityIdentifier("chat-cancel-reply")
            }
        }
        .padding(8)
        // as tall as its two lines: the bar takes any height it is offered, which above the composer was most of it
        .fixedSize(horizontal: false, vertical: true)
        .background(RoundedRectangle(cornerRadius: 8).fill(own ? Color.white.opacity(0.15) : theme.background.opacity(0.6)))
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("chat-quote")
    }
}

struct ChatLinkCardView: View {
    let card: ChatLinkCard
    let own: Bool
    let onOpen: () -> Void
    @Environment(\.appTheme) private var theme

    var body: some View {
        Button(action: onOpen) {
            VStack(alignment: .leading, spacing: 0) {
                if let image = card.image, !image.isEmpty {
                    LoadedImageView(src: image, maxWidth: 240) { _ in }.frame(maxWidth: .infinity).frame(height: 120).clipped()
                        .accessibilityHidden(true)
                }
                VStack(alignment: .leading, spacing: 2) {
                    // whole, however long: a site is told by its end
                    Text(card.site).scaledFont(11).foregroundStyle(own ? Color.white.opacity(0.85) : theme.secondary)
                    Text(card.title).scaledFont(13, weight: .bold).foregroundStyle(own ? .white : theme.text).lineLimit(2)
                    if !card.summary.isEmpty { Text(card.summary).scaledFont(12).foregroundStyle(own ? Color.white.opacity(0.85) : theme.secondary).lineLimit(2) }
                }
                .padding(8)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(RoundedRectangle(cornerRadius: 10).fill(own ? Color.white.opacity(0.15) : theme.background))
            .clipShape(RoundedRectangle(cornerRadius: 10))
        }
        .buttonStyle(.plain)
        .accessibilityElement(children: .combine)
        .accessibilityAddTraits(.isLink)
        .accessibilityIdentifier("chat-link-card")
    }
}

/// The composer: mentions, editing banner, reply quote, link card, the field, attach and send.
struct ChatComposer: View {
    @ObservedObject var observed: Observed<ChatThreadState>
    let onAttach: () -> Void
    @EnvironmentObject private var app: AppContainer
    @Environment(\.appTheme) private var theme
    @Environment(\.motion) private var motion
    @Environment(\.dynamicTypeSize) private var typeSize
    @State private var text = ""
    @State private var version: Int32 = -1

    private var thread: ChatThreadModel { observed.model as! ChatThreadModel }

    private func mentionList(_ s: ChatThreadState) -> some View {
        VStack(alignment: .leading, spacing: 0) {
            // web: channel-wide mentions first for who may use them, a one-line notice for the others
            if !s.wideMentions.isEmpty {
                Text(ChatThreadModel.companion.WIDE_MENTIONS_TITLE).scaledFont(12, weight: .bold).foregroundStyle(theme.secondary)
                    .padding(.horizontal, 8).padding(.top, 8)
                ForEach(s.wideMentions, id: \.name) { m in
                    Button { thread.selectWideMention(m: m) } label: {
                        VStack(alignment: .leading, spacing: 2) {
                            Text(m.label).scaledFont(13, weight: .bold).foregroundStyle(theme.text)
                            Text(m.description_).scaledFont(12).foregroundStyle(theme.secondary)
                        }
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .padding(8).frame(minHeight: minTapTarget).contentShape(Rectangle())
                    }
                    .accessibilityIdentifier("chat-wide-mention-\(m.name)")
                }
            }
            if s.wideMentionsLimited {
                Text(ChatThreadModel.companion.WIDE_MENTIONS_LIMITED).scaledFont(12).foregroundStyle(theme.secondary)
                    .padding(8).accessibilityIdentifier("chat-wide-mentions-limited")
            }
            ForEach(s.mentions, id: \.name) { m in
                Button { thread.selectMention(m: m) } label: {
                    HStack(spacing: 8) {
                        AvatarView(url: PostCard.companion.avatarUrl(account: m.name, proxyBase: app.env.proxyBase, size: "small"), size: 24)
                        Text("@\(m.name)").scaledFont(13, weight: .bold).foregroundStyle(theme.text)
                        if let d = m.displayName { Text(d).scaledFont(12).foregroundStyle(theme.secondary).lineLimit(1) }
                        Spacer()
                    }
                    .padding(8).frame(minHeight: minTapTarget).contentShape(Rectangle())
                }
                .accessibilityIdentifier("chat-mention-\(m.name)")
            }
        }
    }

    var body: some View {
        let s = observed.state
        VStack(spacing: 6) {
            if !s.mentions.isEmpty || !s.wideMentions.isEmpty || s.wideMentionsLimited {
                // as Android: a long list scrolls inside a bounded panel, so the field stays in view over the keyboard
                ViewThatFits(in: .vertical) {
                    mentionList(s)
                    ScrollView { mentionList(s) }.scrollBounceBehavior(.basedOnSize)
                }
                .frame(maxHeight: 220)
                .background(RoundedRectangle(cornerRadius: 10).fill(theme.lightBackground))
                .clipShape(RoundedRectangle(cornerRadius: 10))
                .accessibilityElement(children: .contain)
                .accessibilityIdentifier("chat-mentions")
                .padding(.horizontal, 12)
            }
            HStack(alignment: .bottom, spacing: 8) {
                Button(action: onAttach) {
                    ZStack {
                        if s.uploading { ProgressView() } else { Image(appIcon: .add).scaledFont(22).foregroundStyle(theme.icon) }
                    }
                    .frame(width: 44, height: 44)
                }
                .disabled(s.uploading || s.sending)
                .accessibilityLabel(UiCopy.shared.ATTACH_IMAGE)
                .largeContent(UiCopy.shared.ATTACH_IMAGE, appIcon: .add)
                .accessibilityIdentifier("chat-attach")
                VStack(alignment: .leading, spacing: 6) {
                    if s.editingId != nil {
                        HStack {
                            Text(ChatThreadModel.companion.EDITING).scaledFont(12, weight: .bold).foregroundStyle(theme.accentText)
                            Spacer()
                            Button { thread.cancelEdit() } label: { Image(appIcon: .close).foregroundStyle(theme.icon).tapTarget() }
                                .accessibilityLabel(ChatUiCopy.shared.CANCEL_EDIT).accessibilityIdentifier("chat-cancel-edit")
                        }
                        .accessibilityIdentifier("chat-editing")
                    }
                    if let reply = s.replyTo { ChatQuoteView(quote: reply, own: false) { thread.cancelReply() } }
                    if let preview = s.preview { ChatLinkCardView(card: preview, own: false) {} }
                    TextField(ChatThreadModel.companion.PLACEHOLDER, text: $text, axis: .vertical)
                        .lineLimit(1...(typeSize.isAccessibilitySize ? 3 : 6))
                        .onChange(of: text) { _, value in if value != thread.current.text { thread.setText(text: value) } }
                        .accessibilityIdentifier("chat-composer")
                }
                .padding(.horizontal, 12).padding(.vertical, 10)
                .background(RoundedRectangle(cornerRadius: 16).fill(theme.lightBackground))
                // the arrow turns into progress, then a tick while the next message can already be typed (Motion.swift)
                Button { thread.send() } label: {
                    SendContent(sending: s.sending, sent: AnyHashable(Int(s.sentVersion))) {
                        Image(appIcon: .send, filled: true).foregroundStyle(.white)
                            // the paper plane has no forward symbol: it points along the reading direction, as Android's
                            .flipsForRightToLeftLayoutDirection(true)
                    }
                    .frame(width: 44, height: 44)
                    .background(Circle().fill(s.canSend || s.sending ? theme.accent : theme.icon))
                    .animation(motion.fade(), value: s.canSend)
                }
                .disabled(!s.canSend)
                .accessibilityLabel(UiCopy.shared.SEND)
                .largeContent(UiCopy.shared.SEND, appIcon: .send)
                .accessibilityIdentifier("chat-send")
            }
            .padding(.horizontal, 12).padding(.bottom, 8)
        }
        .onAppear { sync(s) }
        .onChange(of: s.textVersion) { _, _ in sync(observed.state) }
    }

    /// The field follows the model only when the model replaced the text (a mention, a sent message, an edit).
    private func sync(_ s: ChatThreadState) {
        guard version != s.textVersion else { return }
        version = s.textVersion
        if text != s.text { text = s.text }
    }
}

/// What the message options sheet picked.
enum MessageOptionChoice {
    case react(String)
    case more
    case action(ChatMessageAction)
}

/// RN chatOptionsSheet: quick reactions, More, then the options.
struct MessageOptionsSheet: View {
    let item: ChatMessageItem
    let actions: [ChatMessageAction]
    let onPick: (MessageOptionChoice) -> Void
    @Environment(\.appTheme) private var theme

    var body: some View {
        FittedSheetScroll { VStack(spacing: 0) {
            // the quick reactions wrap at large text; More stays at the row's end and opens every emoji
            HStack(alignment: .center, spacing: 8) {
                ChipFlow(spacing: 8) {
                    ForEach(ChatEmoji.shared.QUICK, id: \.first) { pair in
                        let name = pair.first as String? ?? ""
                        Button { onPick(.react(name)) } label: { Text(pair.second as String? ?? "").scaledFont(28, relativeTo: .title).tapTarget() }
                            .accessibilityIdentifier("chat-quick-\(name)")
                    }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                Button { onPick(.more) } label: {
                    Image(appIcon: .more).foregroundStyle(theme.text)
                        .frame(width: minTapTarget, height: minTapTarget).background(Circle().fill(theme.lightBackground))
                }
                .accessibilityLabel(ChatUiCopy.shared.MORE_MENU)
                .largeContent(ChatUiCopy.shared.MORE_MENU, appIcon: .more)
                .accessibilityIdentifier("chat-quick-more")
            }
            .padding(.vertical, 16).padding(.horizontal, 16)
            ForEach(actions, id: \.self) { action in
                Button { onPick(.action(action)) } label: {
                    Text(action.label.uppercased()).scaledFont(15).foregroundStyle(action.destructive ? theme.dangerText : theme.text)
                        .frame(maxWidth: .infinity).padding(.vertical, 12)
                }
                .accessibilityLabel(action.label)
                .accessibilityIdentifier("chat-option-\(action.name)")
            }
        }
        .padding(.top, 8).padding(.bottom, 16) }
        // its content's height (more rows or larger text scroll inside, up to the full sheet)
        .fittedDetents()
        .presentationDragIndicator(.visible)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("chat-options-sheet")
    }
}

/// RN emojiPickerSheet.
struct EmojiPickerSheet: View {
    let onPick: (String) -> Void
    @State private var query = ""
    /// One emoji's cell, growing with the text size (at least the 44 pt touch target).
    @ScaledMetric(relativeTo: .title) private var emojiCell: CGFloat = 44
    @Environment(\.appTheme) private var theme

    var body: some View {
        let list = ChatEmoji.shared.search(query: query)
        VStack(alignment: .leading, spacing: 8) {
            Text(ChatUiCopy.shared.SELECT_EMOJI).scaledFont(18, weight: .bold).foregroundStyle(theme.text).accessibilityAddTraits(.isHeader)
            TextField(ChatUiCopy.shared.SEARCH_EMOJIS, text: $query).textFieldStyle(.roundedBorder)
                .textInputAutocapitalization(.never).autocorrectionDisabled().accessibilityIdentifier("emoji-search")
            if list.isEmpty { Text(ChatUiCopy.shared.NO_EMOJI_FOUND).foregroundStyle(theme.secondary) }
            ScrollView {
                LazyVGrid(columns: [GridItem(.adaptive(minimum: emojiCell))]) {
                    ForEach(list, id: \.name) { e in
                        Button { onPick(e.name) } label: { Text(e.emoji).scaledFont(28, relativeTo: .title).frame(width: emojiCell, height: emojiCell) }
                            .accessibilityLabel(e.name).accessibilityIdentifier("emoji-\(e.name)")
                    }
                }
            }
        }
        .padding(16)
        .presentationDetents([.large])
        .holdsSheet(!query.isEmpty)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("emoji-picker")
    }
}

/// RN chatReactorsSheet.
struct ReactorsSheet: View {
    @StateObject private var model: Observed<ChatReactorsState>
    let onProfile: (String) -> Void
    @EnvironmentObject private var app: AppContainer
    @Environment(\.appTheme) private var theme

    init(model: ChatReactorsModel, onProfile: @escaping (String) -> Void) {
        _model = StateObject(wrappedValue: Observed(model, ownsModel: true))
        self.onProfile = onProfile
    }

    private var reactors: ChatReactorsModel { model.model as! ChatReactorsModel }

    var body: some View {
        let s = model.state
        VStack(alignment: .leading, spacing: 8) {
            Text(ChatReactorsModel.companion.TITLE).scaledFont(18, weight: .bold).foregroundStyle(theme.text).accessibilityAddTraits(.isHeader)
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 6) {
                    ForEach(s.tabs, id: \.emojiName) { tab in
                        let active = tab.emojiName == s.selected
                        Button { reactors.select(emojiName: tab.emojiName) } label: {
                            HStack(spacing: 4) {
                                Text(ChatEmoji.shared.display(name: tab.emojiName))
                                Text(Fmt.int(tab.userIds.count)).scaledFont(12).foregroundStyle(active ? theme.accentText : theme.secondary)
                            }
                            .padding(.horizontal, 10).padding(.vertical, 6)
                            .background(Capsule().fill(active ? theme.accent.opacity(0.15) : theme.lightBackground))
                            .frame(minHeight: minTapTarget)
                        }
                        .accessibilityAddTraits(active ? .isSelected : [])
                        .accessibilityIdentifier("reactors-tab-\(tab.emojiName)")
                    }
                }
            }
            FittedSheetScroll {
                VStack(alignment: .leading, spacing: 0) {
                    ForEach(s.rows, id: \.userId) { r in
                        Button { if let a = r.account { onProfile(a) } } label: {
                            HStack(spacing: 10) {
                                AvatarView(url: r.account.map { PostCard.companion.avatarUrl(account: $0, proxyBase: app.env.proxyBase, size: "small") } ?? "", size: 32)
                                Text(r.label).foregroundStyle(theme.text)
                                Spacer()
                            }
                            .padding(.vertical, 8).contentShape(Rectangle())
                        }
                        .disabled(r.account == nil)
                        .accessibilityIdentifier("reactor-\(r.userId)")
                    }
                }
            }
        }
        .padding(16)
        .fittedDetents()
        .onAppear { reactors.start() }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("reactors-sheet")
    }
}

/// RN PinnedMessagesModal.
struct PinnedSheet: View {
    @StateObject private var model: Observed<ChatPinnedState>
    let canUnpin: Bool
    let onOpen: (String) -> Void
    @Environment(\.appTheme) private var theme

    init(model: ChatPinnedModel, canUnpin: Bool, onOpen: @escaping (String) -> Void) {
        _model = StateObject(wrappedValue: Observed(model, ownsModel: true))
        self.canUnpin = canUnpin
        self.onOpen = onOpen
    }

    private var pinned: ChatPinnedModel { model.model as! ChatPinnedModel }

    var body: some View {
        let s = model.state
        VStack(alignment: .leading, spacing: 8) {
            Label(ChatPinnedModel.companion.TITLE, appIcon: .pin).scaledFont(18, weight: .bold).foregroundStyle(theme.text).accessibilityAddTraits(.isHeader)
            // every state inside the measured scroller, so the sheet fits the spinner, the notice or the rows (#3728)
            FittedSheetScroll {
                VStack(alignment: .leading, spacing: 0) {
                    if s.isLoading {
                        ProgressView().frame(maxWidth: .infinity).padding(32)
                    } else if let error = s.error {
                        Text(error).foregroundStyle(theme.dangerText).padding(32).announces(error)
                    } else if s.items.isEmpty {
                        Text(ChatPinnedModel.companion.EMPTY).foregroundStyle(theme.secondary).padding(32)
                    } else {
                        VStack(spacing: 8) {
                            ForEach(s.items, id: \.post.id) { row in
                                VStack(alignment: .leading, spacing: 6) {
                                    HStack {
                                        Text(row.author).scaledFont(14, weight: .semibold).foregroundStyle(theme.accentText)
                                        Spacer()
                                        Text(row.time).scaledFont(12).foregroundStyle(theme.secondary)
                                        if canUnpin {
                                            Button { pinned.unpin(row: row) } label: { Image(appIcon: .close).foregroundStyle(theme.icon).tapTarget() }
                                                .accessibilityLabel(ChatUiCopy.shared.UNPIN).accessibilityIdentifier("unpin-\(row.post.id)")
                                        }
                                    }
                                    Text(row.text).scaledFont(14).foregroundStyle(theme.text).lineLimit(3)
                                }
                                .padding(12)
                                .background(RoundedRectangle(cornerRadius: 8).fill(theme.lightBackground))
                                .onTapGesture { onOpen(row.post.id) }
                                .accessibilityElement(children: .combine)
                                .accessibilityAddTraits(.isButton)
                                .accessibilityAction { onOpen(row.post.id) }
                                .accessibilityIdentifier("pinned-\(row.post.id)")
                            }
                        }
                    }
                }
                // a notice keeps to the leading edge, as before the rows were measured
                .frame(maxWidth: .infinity, alignment: .leading)
            }
        }
        .padding(16)
        .fittedDetents()
        .onAppear { pinned.start() }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("pinned-sheet")
    }
}

/// RN OnlineUsersModal.
struct MembersSheet: View {
    let thread: ChatThreadModel
    let onProfile: (String) -> Void
    @EnvironmentObject private var app: AppContainer
    @Environment(\.appTheme) private var theme

    var body: some View {
        let rows = thread.members()
        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 8) {
                Image(appIcon: .members).foregroundStyle(theme.accentText).accessibilityHidden(true)
                VStack(alignment: .leading) {
                    Text(ChatUiCopy.shared.CHANNEL_MEMBERS).scaledFont(18, weight: .bold).foregroundStyle(theme.text).accessibilityAddTraits(.isHeader)
                    Text(thread.membersSubtitle(rows: rows)).scaledFont(13).foregroundStyle(theme.secondary).accessibilityIdentifier("members-count")
                }
            }
            FittedSheetScroll {
                VStack(alignment: .leading, spacing: 0) {
                    if rows.isEmpty { Text(ChatUiCopy.shared.NO_MEMBERS_FOUND).foregroundStyle(theme.secondary).padding(32) }
                    ForEach(rows, id: \.userId) { m in
                        Button { if let a = m.account { onProfile(a) } } label: {
                            HStack(spacing: 12) {
                                AvatarView(url: m.account.map { PostCard.companion.avatarUrl(account: $0, proxyBase: app.env.proxyBase, size: "small") } ?? "", size: 40)
                                    .overlay(alignment: .bottomTrailing) {
                                        if m.online { Circle().fill(ChatColors.online).frame(width: 12, height: 12).overlay(Circle().stroke(theme.background, lineWidth: 2)) }
                                    }
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(m.displayName).scaledFont(15, weight: .medium).foregroundStyle(theme.text)
                                    if m.username != m.displayName { Text("@\(m.username)").scaledFont(13).foregroundStyle(theme.secondary) }
                                }
                                Spacer()
                            }
                            .padding(.vertical, 8).contentShape(Rectangle())
                        }
                        .disabled(m.account == nil)
                        .accessibilityIdentifier("member-\(m.userId)")
                    }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
            }
        }
        .padding(16)
        .fittedDetents()
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("members-sheet")
    }
}

// MARK: - settings

/// RN settings "Chat Privacy" (signed in): who may send direct messages, once it was read.
struct ChatPrivacyRow: View {
    @StateObject private var model: Observed<ChatPrivacyState>

    init(env: AppEnvironment) {
        _model = StateObject(wrappedValue: Observed(env.chat.privacyModel(), ownsModel: true))
    }

    private var privacy: ChatPrivacyModel { model.model as! ChatPrivacyModel }

    var body: some View {
        let s = model.state
        Group {
            if s.loaded {
                Picker(ChatPrivacyModel.companion.TITLE, selection: Binding(get: { s.value.apiValue }, set: { value in
                    if value != s.value.apiValue, let choice = DmPrivacy.entries.first(where: { $0.apiValue == value }) { privacy.select(privacy: choice) }
                })) {
                    ForEach(DmPrivacy.entries, id: \.apiValue) { Text($0.label).tag($0.apiValue) }
                }
                .pickerStyle(.menu)
                .disabled(s.saving)
                .accessibilityIdentifier("settings-dm-privacy")
            } else {
                LabeledContent(ChatPrivacyModel.companion.TITLE) {
                    if s.failed {
                        Button(UiCopy.shared.RETRY) { privacy.start() }.accessibilityIdentifier("settings-dm-privacy-retry")
                    } else {
                        ProgressView()
                    }
                }
            }
        }
        .onAppear { privacy.start() }
    }
}

/// One reaction under a message: tap toggles it, long press lists who reacted (RN MessageReactions).
struct ReactionPillView: View {
    let pill: ReactionPill
    let id: String
    let onReact: (String) -> Void
    let onReactors: (String) -> Void
    @Environment(\.appTheme) private var theme

    var body: some View {
        let name = pill.emojiName
        let border: Color = pill.reacted ? theme.accent : theme.background
        let countColor: Color = pill.reacted ? theme.accentText : theme.secondary
        return HStack(spacing: 4) {
            Text(pill.emoji).scaledFont(14)
            if pill.showsCount { Text(Fmt.int(pill.count)).scaledFont(12).foregroundStyle(countColor) }
        }
        .padding(.horizontal, 8).padding(.vertical, 4)
        .background(RoundedRectangle(cornerRadius: 12).fill(theme.lightBackground))
        .overlay(RoundedRectangle(cornerRadius: 12).stroke(border))
        // the pill stays small; its touch area is the full 44 points
        .tapTarget()
        .onTapGesture { onReact(name) }
        .onLongPressGesture(minimumDuration: 0.35) { onReactors(name) }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("\(pill.emoji) \(Fmt.int(pill.count))")
        .accessibilityHint(L.Native.Ios.Chat.reactorsHint)
        .accessibilityAddTraits(pill.reacted ? [.isButton, .isSelected] : .isButton)
        .accessibilityAction { onReact(name) }
        .accessibilityAction(named: L.Native.Ios.Chat.seeReactors) { onReactors(name) }
        .accessibilityIdentifier(id)
    }
}

private extension View {
    /// Upside down: the conversation's scroll view, and each of its rows again so they read the right way up.
    func chatFlipped() -> some View { scaleEffect(x: 1, y: -1) }
}
