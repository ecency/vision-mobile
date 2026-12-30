import EcencyCore
import SwiftUI

extension OwnerKeyQuestion: @retroactive Identifiable {}

/// The question about a stored key that is also its account's owner key (shared `OwnerKeysModel`), shown when it is its
/// turn among the root prompts: a sheet for each key. Closing it any way is "Later".
struct OwnerKeySheetHost: View {
    @StateObject private var keys: Observed<OwnerKeyState>
    @StateObject private var root: Observed<RootPromptState>

    init(env: AppEnvironment) {
        _keys = StateObject(wrappedValue: Observed(env.ownerKeys, ownsModel: false))
        _root = StateObject(wrappedValue: Observed(env.rootPrompts, ownsModel: false))
    }

    private var model: OwnerKeysModel { keys.model as! OwnerKeysModel }
    private var asked: OwnerKeyQuestion? { root.state.prompt == .ownerKey ? keys.state.question : nil }

    var body: some View {
        Color.clear.frame(width: 0, height: 0).allowsHitTesting(false)
            // a sheet that closes because it is not its turn any more (the app locks) was not put off: nothing is asked then
            .themedSheet(item: Binding(get: { asked }, set: { if $0 == nil, let id = asked?.id { model.later(id: id) } })) { question in
                OwnerKeySheet(question: question, state: keys.state, model: model).holdsSheet()
            }
    }
}

/// The key is protected as on the keys sheet (KeysViews.swift): `ScreenShield`, the cover, hidden on a screenshot and
/// while the screen is recorded, and the pasteboard that expires, after a warning.
private struct OwnerKeySheet: View {
    let question: OwnerKeyQuestion
    let state: OwnerKeyState
    let model: OwnerKeysModel
    @Environment(\.appTheme) private var theme
    @State private var captured = false
    @State private var screenshotNotice = false

    private var copy: OwnerKeyCopy { OwnerKeyCopy.shared }

    var body: some View {
        FittedSheetScroll {
            VStack(alignment: .leading, spacing: 14) {
                Text(copy.TITLE).scaledFont(20, weight: .bold).foregroundStyle(theme.text).accessibilityAddTraits(.isHeader)
                    .accessibilityIdentifier("owner-key-title")
                Text(copy.body(question: question)).scaledFont(15, relativeTo: .subheadline).foregroundStyle(theme.text)
                    .accessibilityIdentifier("owner-key-body")
                Text(copy.note(question: question)).scaledFont(15, weight: question.isUrgent ? .bold : .regular, relativeTo: .subheadline)
                    .foregroundStyle(question.isUrgent ? theme.dangerText : theme.text).accessibilityIdentifier("owner-key-note")
                if let key = state.shown {
                    shown(key.text)
                } else {
                    // while the screen is recorded the key would not be drawn, so it cannot count as looked at
                    wideButton(copy.SHOW, theme.accent, enabled: !state.isOpening && !state.isRemoving && !captured) { model.show() }
                        .accessibilityIdentifier("owner-key-show")
                }
                if captured { note(L.Native.Ios.Keys.hiddenWhileCaptured, theme.secondary) }
                if screenshotNotice { note(L.Native.Ios.Keys.screenshotNotice, theme.dangerText).accessibilityIdentifier("owner-key-screenshot-notice") }
                if let error = state.error { note(error, theme.dangerText).announces(error).accessibilityIdentifier("owner-key-error") }
                if state.isRemoving {
                    ProgressView().frame(maxWidth: .infinity)
                } else if state.canRemove {
                    wideButton(copy.SAVED, theme.danger, enabled: true) { model.askRemove() }.accessibilityIdentifier("owner-key-saved")
                }
                Button { model.later(id: question.id) } label: {
                    Text(copy.LATER).scaledFont(15, relativeTo: .subheadline).frame(maxWidth: .infinity, minHeight: minTapTarget).contentShape(Rectangle())
                }
                .buttonStyle(.plain).foregroundStyle(theme.secondary).accessibilityIdentifier("owner-key-later")
            }
            .fixedSize(horizontal: false, vertical: true)
            .padding(.horizontal, 20).padding(.top, 24)
        }
        .background(theme.background)
        .fittedDetents()
        .keysPrivacy(onScreenshot: {
            if state.shown != nil { screenshotNotice = true }
            model.hide()
        }, onCapture: { isCaptured in
            captured = isCaptured
            if isCaptured { model.hide() }
        })
        .alert(BackupKeysCopy.shared.WARNING, isPresented: .constant(state.copyAsks)) {
            Button(BackupKeysCopy.shared.CANCEL, role: .cancel) { model.cancelCopy() }
            Button(copy.COPY) { if let key = model.confirmCopy() { KeyPasteboard.copy(key.text, sensitive: true) } }
        } message: { Text(copy.COPY_WARNING) }
        .alert(copy.REMOVE_TITLE, isPresented: .constant(state.removeAsks)) {
            Button(BackupKeysCopy.shared.CANCEL, role: .cancel) { model.cancelRemove() }
            Button(copy.REMOVE, role: .destructive) { model.confirmRemove(id: question.id) }
        } message: { Text(copy.removeBody(question: question)) }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("owner-key-sheet")
    }

    /// All of the key, in as many lines as it takes: it may have to be written down. VoiceOver only hears that it shows.
    @ViewBuilder private func shown(_ key: String) -> some View {
        Group {
            if ScreenShield.isAvailable {
                ScreenShield(text: key, color: UIColor(theme.text), lines: 0)
            } else {
                HoldToShowValue(value: key, lines: nil)
            }
        }
        .environment(\.layoutDirection, .leftToRight)
        .frame(maxWidth: .infinity, alignment: .leading).padding(12)
        .background(theme.lightBackground, in: RoundedRectangle(cornerRadius: 8))
        .accessibilityElement()
        .accessibilityLabel(AuthUiCopy.shared.privateKeyShown(title: BackupKeysCopy.shared.title(role: .owner)))
        .accessibilityIdentifier("owner-key-value")
        if !ScreenShield.isAvailable { note(L.Native.Ios.Keys.holdHint, theme.secondary) }
        AdaptiveStack(spacing: 20) {
            Button(copy.COPY) { model.askCopy() }.frame(minHeight: minTapTarget).accessibilityIdentifier("owner-key-copy")
            Button(copy.HIDE) { model.hide() }.frame(minHeight: minTapTarget).accessibilityIdentifier("owner-key-hide")
        }
    }

    private func note(_ text: String, _ color: Color) -> some View { Text(text).font(.footnote).foregroundStyle(color) }

    private func wideButton(_ text: String, _ fill: Color, enabled: Bool, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Text(text).scaledFont(15, weight: .bold).foregroundStyle(.white).multilineTextAlignment(.center)
                .frame(maxWidth: .infinity, minHeight: minTapTarget).padding(.horizontal, 16)
                .background(enabled ? fill : theme.icon, in: Capsule())
        }
        .buttonStyle(.plain)
        .disabled(!enabled)
    }
}
