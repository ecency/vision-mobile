import EcencyCore
import SwiftUI

private let copy = WalletCopy.shared
private let tcopy = TransferCopy.shared
private let scopy = StakeCopy.shared

/// RN TransferScreen: the view its transfer type asks for.
struct TransferRouteView: View {
    let screen: AppScreenTransfer
    @EnvironmentObject private var app: AppContainer

    var body: some View {
        switch TransferView.companion.of(screen: screen) {
        case .transfer: if let m = app.env.transferModel(screen: screen) { TransferFormView(model: m) }
        case .delegate: DelegateFormView(model: app.env.delegateModel(referredUsername: screen.recipient))
        case .powerDown: PowerDownFormView(model: app.env.powerDownModel(routesOnly: false))
        case .routes: PowerDownFormView(model: app.env.powerDownModel(routesOnly: true))
        case .receive: ReceiveAddressView(screen: screen)
        default: ComingSoonView(title: copy.label(key: screen.transferType))
        }
    }
}

/// Pops the screen when its model says it is done.
private struct CloseOn: ViewModifier {
    let closed: Bool
    @Environment(\.dismiss) private var dismiss

    func body(content: Content) -> some View {
        content.onChange(of: closed) { _, done in if done { dismiss() } }
    }
}

struct WalletField: View {
    let label: String
    @Binding var text: String
    var number = false
    var disabled = false
    /// Left to right whatever the app's direction (accounts, amounts, permlinks); a memo is free text.
    var machine = true
    let id: String
    /// The unit shown inside the field after the value once something is typed; its width is kept, so a long value
    /// scrolls in the text area instead of running under it.
    var suffix: String? = nil
    @Environment(\.appTheme) private var theme

    var body: some View {
        if let suffix {
            HStack(spacing: 6) {
                input.textFieldStyle(.plain)
                if !text.isEmpty {
                    Text(suffix).foregroundStyle(theme.secondary).lineLimit(1).fixedSize()
                        .accessibilityIdentifier("\(id)-unit")
                }
            }
            .padding(.horizontal, 8).padding(.vertical, 7)
            .background(theme.background, in: RoundedRectangle(cornerRadius: 6))
            .overlay(RoundedRectangle(cornerRadius: 6).strokeBorder(theme.border, lineWidth: 0.5))
            .environment(\.layoutDirection, machine ? .leftToRight : layoutDirection)
        } else {
            input.textFieldStyle(.roundedBorder)
                .environment(\.layoutDirection, machine ? .leftToRight : layoutDirection)
        }
    }

    private var input: some View {
        // a refused digit changes nothing in the form's state, so SwiftUI has no reason to draw the field again: what the form
        // kept is put back at once, in the same call, however fast the keys come
        TextField(label, text: Binding(get: { text }, set: { new in
            if new != text { text = new }
            if text != new { UIApplication.shared.sendAction(#selector(UITextField.showKeptText(_:)), to: nil, from: text, for: nil) }
        }))
            .keyboardType(number ? .decimalPad : .default)
            .textInputAutocapitalization(.never).autocorrectionDisabled()
            .disabled(disabled)
            .accessibilityIdentifier(id)
    }

    @Environment(\.layoutDirection) private var layoutDirection
}

private extension UITextField {
    /// Sent to the first responder, the field being typed in: it shows [kept] instead of what was typed.
    @objc func showKeptText(_ kept: NSString) { text = kept as String }
}

/// [value] is read anew each time: a field reads the model itself (`model.current`), whose answer is there before the next state is drawn.
private func binding(_ value: @autoclosure @escaping () -> String, _ set: @escaping (String) -> Void) -> Binding<String> { Binding(get: value, set: set) }

/// What could not be read, said where it would be, with a Retry.
struct ReadFailedRow: View {
    let text: String
    let id: String
    let retry: () -> Void
    @Environment(\.appTheme) private var theme

    var body: some View {
        AdaptiveStack {
            Text(text).font(.footnote).foregroundStyle(theme.dangerText).announces(text, debounce: true).accessibilityIdentifier(id)
            FormRowGap()
            Button(action: retry) { Text(UiCopy.shared.RETRY).foregroundStyle(theme.accentText) }
                .buttonStyle(.borderless).frame(minHeight: minTapTarget).accessibilityIdentifier("\(id)-retry")
        }
    }
}

/// RN TransferView.
struct TransferFormView: View {
    @EnvironmentObject private var app: AppContainer
    @State private var favorites = false
    @State private var scanning = false
    @StateObject private var observed: Observed<TransferState>
    @Environment(\.appTheme) private var theme
    @Environment(\.dismiss) private var dismiss

    init(model: TransferModel) {
        _observed = StateObject(wrappedValue: Observed(model, ownsModel: true))
    }

    private var model: TransferModel { observed.model as! TransferModel }

    var body: some View {
        let s = observed.state
        ThemedForm {
            recipientSection(s)
            amountSection(s)
            if s.canSchedule { scheduleSection(s) }
            if s.showMemo { memoSection(s) }
            notes(s)
            SendPhaseView(phase: s.phase) { dismiss() }
            if s.encryptingMemo {
                ProgressView().frame(maxWidth: .infinity).accessibilityIdentifier("memo-encrypting")
            } else if !s.busy && !(s.phase is SendPhaseUnconfirmed) {
                Button(tcopy.NEXT) { model.next() }.frame(maxWidth: .infinity).disabled(!s.nextEnabled).accessibilityIdentifier("transfer-next")
            }
        }
        .navigationTitle(s.kind.title).navigationBarTitleDisplayMode(.inline)
        .onAppear { model.start() }
        .modifier(CloseOn(closed: s.closed))
        .alert(alertTitle(s.prompt), isPresented: Binding(get: { s.prompt != nil }, set: { if !$0 { model.dismissPrompt() } })) {
            if s.prompt is TransferPromptConfirm {
                Button(copy.CONFIRM) { model.confirm() }.accessibilityIdentifier("transfer-confirm")
                Button(copy.CANCEL, role: .cancel) { model.dismissPrompt() }
            } else if s.prompt is TransferPromptConfirmDeleteSchedule {
                Button(copy.CONFIRM) { model.confirmDeleteSchedule() }.accessibilityIdentifier("delete-schedule-confirm")
                Button(copy.CANCEL, role: .cancel) { model.dismissPrompt() }
            } else {
                Button(UiCopy.shared.OK) { model.dismissPrompt() }
            }
        } message: {
            if let a = s.prompt as? TransferPromptAlert { Text(a.message) }
            else if let c = s.prompt as? TransferPromptConfirm { Text(c.summary) }
            else if let d = s.prompt as? TransferPromptConfirmDeleteSchedule { Text(d.question) }
        }
        .themedSheet(isPresented: $favorites) { FavoritesSheet(env: app.env) { model.setRecipient(text: $0); favorites = false } }
        .themedFullScreenCover(isPresented: $scanning) {
            RecipientScanner(env: app.env, onValue: { model.scanned(value: $0); scanning = false }, onClose: { scanning = false })
        }
        .modifier(LeaveGuard(busy: s.busy))
        .accessibilityIdentifier("transfer-form")
    }

    @ViewBuilder private func recipientSection(_ s: TransferState) -> some View {
        Section {
            Text("\(tcopy.FROM): \(bidiValue("@" + (s.from ?? "")))").font(.footnote).foregroundStyle(theme.secondary)
            if !s.recipientLocked {
                // RN's recipient row: the sender, an arrow, then each typed recipient's avatar (a mistyped name shows
                // a stranger's face before anything is sent)
                // scrolls sideways on a narrow window rather than clipping the last avatar
                ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 4) {
                    if let from = s.from { AvatarView(url: model.avatarUrl(account: from), size: 40) }
                    Image(appIcon: .arrowForward).foregroundStyle(theme.secondary).padding(.horizontal, 4).accessibilityHidden(true)
                    ForEach(s.recipientAvatars, id: \.self) { name in
                        AvatarView(url: model.avatarUrl(account: name), size: 40).accessibilityIdentifier("transfer-avatar-\(name)")
                    }
                }
                }
                .accessibilityIdentifier("transfer-avatars")
                WalletField(label: tcopy.TO_PLACEHOLDER, text: binding(model.current.recipient) { model.setRecipient(text: $0) }, disabled: s.busy, id: "transfer-to")
                HStack {
                    Button(copy.PICK_FAVORITE) { favorites = true }.font(.footnote).disabled(s.busy).accessibilityIdentifier("transfer-favorites")
                    Spacer()
                    // RN _openQrScanner: a code's account becomes the recipient (TransferRecipientParser)
                    Button { scanning = true } label: { Image(appIcon: .qrScan).tapTarget() }
                        .buttonStyle(.borderless).disabled(s.busy)
                        .accessibilityLabel(WalletUiCopy.shared.SCAN_QR_RECIPIENT)
                        .largeContent(WalletUiCopy.shared.SCAN_QR_RECIPIENT, appIcon: .qrScan)
                        .accessibilityIdentifier("transfer-scan")
                }
                ForEach(s.suggestions, id: \.self) { (n: String) in Button("@\(n)") { model.pickSuggestion(name: n) }.accessibilityIdentifier("suggestion-\(n)") }
            }
            if s.badActor { Text(tcopy.BAD_ACTOR).font(.footnote).foregroundStyle(theme.dangerText).announces(tcopy.BAD_ACTOR, debounce: true).accessibilityIdentifier("bad-actor") }
            if s.recipientFailed { ReadFailedRow(text: tcopy.RECIPIENT_UNREAD, id: "recipient-unread") { model.retryRecipient() } }
            if s.scamUnchecked { ReadFailedRow(text: tcopy.SCAM_LIST_UNREAD, id: "scam-list-unread") { model.retryScamList() } }
            if s.tooManyRecipients { Text(tcopy.ONE_RECIPIENT).font(.footnote).foregroundStyle(theme.dangerText).announces(tcopy.ONE_RECIPIENT, debounce: true).accessibilityIdentifier("one-recipient") }
            if !s.tokenChoices.isEmpty {
                Picker(tcopy.SELECT_TOKEN, selection: binding(s.fund) { model.setFund(symbol: $0) }) {
                    ForEach(s.tokenChoices, id: \.self) { (t: String) in Text(t).tag(t) }
                }
                .pickerStyle(.segmented).accessibilityIdentifier("transfer-fund")
            }
        }
    }

    @ViewBuilder private func amountSection(_ s: TransferState) -> some View {
        Section {
            WalletField(label: "\(tcopy.AMOUNT) (\(s.displayFund))", text: binding(model.current.amount) { model.setAmount(text: $0) }, number: true, disabled: s.busy, id: "transfer-amount")
            AdaptiveStack {
                let balanceText: String = s.balanceFailed ? tcopy.BALANCE_FAILED : "\(tcopy.BALANCE) \(s.balance ?? "...") \(s.displayFund)"
                Button { if s.balanceFailed { model.retryBalance() } } label: { Text(balanceText).multilineTextAlignment(.leading) }
                    .font(.footnote).foregroundStyle(s.balanceFailed ? theme.dangerText : theme.secondary).buttonStyle(.borderless)
                    .multilineTextAlignment(.leading)
                    .accessibilityIdentifier("transfer-balance")
                FormRowGap()
                Button(tcopy.MAX) { model.max() }.buttonStyle(.borderless).disabled(s.balance == nil || s.busy).accessibilityIdentifier("transfer-max")
            }
            if s.precisionFailed { Button(tcopy.PRECISION_FAILED) { model.retryPrecision() }.font(.footnote).foregroundStyle(theme.dangerText) }
        }
    }

    @ViewBuilder private func scheduleSection(_ s: TransferState) -> some View {
        let hours: Int32 = s.recurrenceHours?.int32Value ?? 0
        let custom: Bool = hours != 0 && !Recurrence.entries.contains(where: { $0.hours == hours })
        Section {
            Picker(tcopy.SCHEDULE, selection: Binding<Int32>(get: { hours }, set: { (v: Int32) in model.setRecurrence(hours: v == 0 ? nil : KotlinInt(value: v)) })) {
                Text(tcopy.ONE_TIME).tag(Int32(0))
                ForEach(Recurrence.entries, id: \.hours) { (r: Recurrence) in Text(r.label).tag(r.hours) }
                if custom { Text(tcopy.customSchedule(hours: hours)).tag(hours) }
            }
            .accessibilityIdentifier("transfer-schedule")
            if s.isRecurrent {
                WalletField(label: tcopy.EXECUTIONS_PLACEHOLDER, text: binding(model.current.executions) { model.setExecutions(text: $0) }, number: true, disabled: s.busy, id: "transfer-executions")
            }
            if s.schedulesLoading { ProgressView().accessibilityIdentifier("schedules-loading") }
            if s.schedulesUnread { ReadFailedRow(text: tcopy.SCHEDULES_UNREAD, id: "schedules-unread") { model.retrySchedules() } }
            if let date = s.existingScheduleDate {
                Button(tcopy.DELETE_RECURRENT + String(date.prefix(10))) { model.deleteSchedule() }.foregroundStyle(theme.dangerText).accessibilityIdentifier("delete-schedule")
            }
        }
    }

    @ViewBuilder private func memoSection(_ s: TransferState) -> some View {
        Section(footer: Text(tcopy.MEMO_DESC)) {
            WalletField(label: tcopy.MEMO_PLACEHOLDER, text: binding(model.current.memo) { model.setMemo(text: $0) }, disabled: s.busy, machine: false, id: "transfer-memo")
            // the memo last sent to this exchange: offered, never filled in by itself
            if let saved = s.savedExchangeMemo, let ex = s.exchange, !s.busy {
                Button(tcopy.useSavedMemo(exchange: ex, memo: saved)) { model.useSavedMemo() }
                    .font(.footnote).accessibilityIdentifier("use-saved-memo")
            }
        }
    }

    @ViewBuilder private func notes(_ s: TransferState) -> some View {
        if s.memoHasSecret {
            Text(tcopy.MEMO_HAS_SECRET).font(.footnote).foregroundStyle(theme.dangerText)
                .announces(tcopy.MEMO_HAS_SECRET, debounce: true).accessibilityIdentifier("memo-has-secret")
        }
        switch s.memoEncryption {
        case .encrypts:
            Text(tcopy.MEMO_ENCRYPTED).font(.footnote).foregroundStyle(theme.secondary).accessibilityIdentifier("memo-encrypted")
        case .noKey:
            Text(tcopy.MEMO_ENCRYPT_NO_KEY).font(.footnote).foregroundStyle(theme.dangerText)
                .announces(tcopy.MEMO_ENCRYPT_NO_KEY, debounce: true).accessibilityIdentifier("memo-encrypt-no-key")
        case .unsupported:
            Text(tcopy.MEMO_ENCRYPT_UNSUPPORTED).font(.footnote).foregroundStyle(theme.dangerText)
                .announces(tcopy.MEMO_ENCRYPT_UNSUPPORTED, debounce: true).accessibilityIdentifier("memo-encrypt-unsupported")
        case .exchange:
            Text(tcopy.memoExchange(exchange: s.exchange ?? "", memo: s.memo)).font(.footnote).foregroundStyle(theme.dangerText)
                .announces(tcopy.memoExchange(exchange: s.exchange ?? "", memo: s.memo), debounce: true).accessibilityIdentifier("memo-encrypt-exchange")
        default: EmptyView()
        }
        if s.kind == TransferKind.convert { Text(tcopy.CONVERT_DESC).font(.footnote).foregroundStyle(theme.secondary) }
        if let ex = s.exchange {
            if s.exchangeMemoRequired { Text(tcopy.exchangeMemoRequired(exchange: ex)).font(.footnote).foregroundStyle(theme.dangerText).announces(tcopy.exchangeMemoRequired(exchange: ex), debounce: true).accessibilityIdentifier("exchange-memo") }
            if s.exchangeRecurrentWarning { Text(tcopy.exchangeRecurrentWarning(exchange: ex)).font(.footnote).foregroundStyle(theme.dangerText).announces(tcopy.exchangeRecurrentWarning(exchange: ex), debounce: true) }
        }
    }

    private func alertTitle(_ p: TransferPrompt?) -> String {
        if let a = p as? TransferPromptAlert { return a.title }
        if p is TransferPromptConfirmDeleteSchedule { return tcopy.DELETE_RECURRENT.trimmingCharacters(in: .whitespaces) + "?" }
        return tcopy.INFORMATION
    }
}

/// Alerts of the delegate and power down screens.
private struct StakeAlertModifier: ViewModifier {
    let prompt: StakePrompt?
    let onConfirm: () -> Void
    let onDismiss: () -> Void

    func body(content: Content) -> some View {
        content.alert(title, isPresented: Binding(get: { prompt != nil }, set: { if !$0 { onDismiss() } })) {
            if prompt is StakePromptAlert {
                Button(UiCopy.shared.OK, action: onDismiss)
            } else {
                Button(copy.CONFIRM, action: onConfirm).accessibilityIdentifier("stake-confirm")
                Button(copy.CANCEL, role: .cancel, action: onDismiss)
            }
        } message: {
            if let a = prompt as? StakePromptAlert { Text(a.message) }
            else if let r = prompt as? StakePromptReview { Text(r.summary + (r.overwrite.map { "\n\n" + $0 } ?? "")) }
            else if let p = prompt as? StakePromptConfirmPowerDown { Text(p.summary) }
        }
    }

    private var title: String {
        switch prompt {
        case let a as StakePromptAlert: return a.title
        case is StakePromptReview: return scopy.CONFIRM_TITLE
        case is StakePromptConfirmStop: return scopy.STOP_INFORMATION
        case let r as StakePromptConfirmRemoveRoute: return "\(scopy.WITHDRAW_ACCOUNTS): \(bidiValue("@" + r.account))?"
        default: return tcopy.INFORMATION
        }
    }
}

/// RN delegateScreen.
struct DelegateFormView: View {
    @StateObject private var observed: Observed<DelegateState>
    @Environment(\.appTheme) private var theme
    @Environment(\.dismiss) private var dismiss

    init(model: DelegateModel) {
        _observed = StateObject(wrappedValue: Observed(model, ownsModel: true))
    }

    private var model: DelegateModel { observed.model as! DelegateModel }

    var body: some View {
        let s = observed.state
        ThemedForm {
            Section {
                WalletField(label: tcopy.TO_PLACEHOLDER, text: binding(model.current.recipient) { model.setRecipient(text: $0) }, disabled: s.busy, id: "delegate-to")
                ForEach(s.suggestions, id: \.self) { n in Button("@\(n)") { model.pickSuggestion(name: n) } }
                if s.badActor { Text(tcopy.BAD_ACTOR).font(.footnote).foregroundStyle(theme.dangerText).announces(tcopy.BAD_ACTOR, debounce: true) }
                if s.recipientFailed { ReadFailedRow(text: tcopy.RECIPIENT_UNREAD, id: "recipient-unread") { model.retryRecipient() } }
                if s.scamUnchecked { ReadFailedRow(text: tcopy.SCAM_LIST_UNREAD, id: "scam-list-unread") { model.retryScamList() } }
                if let error = s.loadError { ReadFailedRow(text: error.text, id: "delegate-failed") { model.retry() } }
                if let hp = s.existingHp { Text("\(scopy.ALREADY_DELEGATED)\(bidiValue("@" + s.recipient))  \(bidiValue("\(hp) HP"))").font(.footnote).foregroundStyle(theme.secondary).accessibilityIdentifier("already-delegated") }
            }
            Section {
                WalletField(label: scopy.AMOUNT_HP, text: binding(model.current.hp) { model.setHp(text: $0) }, number: true, disabled: s.busy, id: "delegate-hp")
                AdaptiveStack {
                    Text("\(scopy.REMAIN_HP): \(bidiValue(s.remainingHp))").font(.footnote).foregroundStyle(theme.secondary)
                    FormRowGap()
                    Button(tcopy.MAX) { model.max() }.buttonStyle(.borderless).disabled(s.busy)
                }
                Slider(value: Binding(get: { min(1, (Double(s.hp) ?? 0) / max(s.maxHp, 0.001)) }, set: { model.setFraction(f: $0) })).disabled(s.busy)
            }
            SendPhaseView(phase: s.phase) { dismiss() }
            if !s.busy { Button(scopy.REVIEW) { model.review() }.frame(maxWidth: .infinity).disabled(!s.reviewEnabled).accessibilityIdentifier("delegate-review") }
        }
        .navigationTitle(scopy.DELEGATE).navigationBarTitleDisplayMode(.inline)
        .onAppear { model.start() }
        .modifier(CloseOn(closed: s.closed))
        .modifier(StakeAlertModifier(prompt: s.prompt, onConfirm: { model.confirm() }, onDismiss: { model.dismissPrompt() }))
        .modifier(LeaveGuard(busy: s.busy))
        .accessibilityIdentifier("delegate-form")
    }
}

/// RN powerDownScreen and its withdraw routes.
struct PowerDownFormView: View {
    @StateObject private var observed: Observed<PowerDownState>
    @Environment(\.appTheme) private var theme
    @Environment(\.dismiss) private var dismiss
    @State private var routeName = ""
    @State private var routePercent = "25"
    @State private var autoVest = false

    init(model: PowerDownModel) {
        _observed = StateObject(wrappedValue: Observed(model, ownsModel: true))
    }

    private var model: PowerDownModel { observed.model as! PowerDownModel }

    var body: some View {
        let s = observed.state
        ThemedForm {
            if !s.routesOnly {
                Section {
                    if s.poweringDown {
                        Text(scopy.POWERING_DOWN).bold()
                        Text(scopy.POWERING_DOWN_SUB).font(.footnote).foregroundStyle(theme.secondary)
                        if let info = s.nextInfo { Text(info).font(.footnote).accessibilityIdentifier("next-power-down") }
                        if !s.busy { Button(scopy.STOP, role: .destructive) { model.stop() }.accessibilityIdentifier("power-down-stop") }
                    } else if s.loaded {
                        WalletField(label: scopy.AMOUNT_HP, text: binding(model.current.hp) { model.setHp(text: $0) }, number: true, disabled: s.busy, id: "power-down-hp")
                        AdaptiveStack {
                            Text("\(scopy.ESTIMATED_WEEKLY): \(scopy.weekly(hive: s.weekly))").font(.footnote).foregroundStyle(theme.secondary).accessibilityIdentifier("weekly")
                            FormRowGap()
                            Button(tcopy.MAX) { model.max() }.buttonStyle(.borderless)
                        }
                        Slider(value: Binding(get: { min(1, (Double(s.hp) ?? 0) / max(s.maxHp, 0.001)) }, set: { model.setFraction(f: $0) })).disabled(s.busy)
                        if !s.busy { Button(tcopy.NEXT) { model.next() }.disabled(!s.nextEnabled).accessibilityIdentifier("power-down-next") }
                    } else if let error = s.loadError {
                        ReadFailedRow(text: error.text, id: "power-down-failed") { model.retry() }
                    } else {
                        ProgressView()
                    }
                    SendPhaseView(phase: s.phase) { dismiss() }
                }
            }
            if s.showRoutes {
                Section(scopy.WITHDRAW_ACCOUNTS) {
                    ForEach(s.routes, id: \.toAccount) { r in
                        AdaptiveStack {
                            Text("@\(r.toAccount)")
                            FormRowGap()
                            Text(scopy.routePercent(route: r) + (r.autoVest ? " HP" : "")).foregroundStyle(theme.secondary)
                            Button { model.removeRoute(account: r.toAccount) } label: { Image(appIcon: .close).foregroundStyle(theme.dangerText).tapTarget() }.accessibilityLabel(UiCopy.shared.REMOVE)
                                .buttonStyle(.borderless).disabled(s.routeBusy).accessibilityIdentifier("route-remove-\(r.toAccount)")
                        }
                    }
                    if s.routesFailed && !s.routesLoading { ReadFailedRow(text: scopy.ROUTES_UNREAD, id: "routes-unread") { model.retryRoutes() } }
                    WalletField(label: tcopy.TO_PLACEHOLDER, text: $routeName, disabled: s.routeBusy, id: "route-account")
                    WalletField(label: scopy.PERCENT, text: $routePercent, number: true, disabled: s.routeBusy, id: "route-percent")
                    Toggle(scopy.AUTO_VESTS, isOn: $autoVest)
                    if s.routeBusy || s.routesLoading { ProgressView() } else {
                        Button(UiCopy.shared.SAVE_CAPS) { model.addRoute(account: routeName, percent: scopy.typedPercent(text: routePercent), autoVest: autoVest); routeName = "" }
                            .disabled(!s.canAddRoute || routeName.isEmpty || scopy.typedPercent(text: routePercent) == 0).accessibilityIdentifier("route-save")
                    }
                }
            }
        }
        .navigationTitle(s.routesOnly ? scopy.WITHDRAW_ACCOUNTS : scopy.POWER_DOWN).navigationBarTitleDisplayMode(.inline)
        .onAppear { model.start() }
        .modifier(CloseOn(closed: s.closed))
        .modifier(StakeAlertModifier(prompt: s.prompt, onConfirm: { model.confirm() }, onDismiss: { model.dismissPrompt() }))
        .modifier(LeaveGuard(busy: s.busy))
        .accessibilityIdentifier("power-down-form")
    }
}

/// RN AddressView.
struct ReceiveAddressView: View {
    let screen: AppScreenTransfer
    @EnvironmentObject private var app: AppContainer
    @Environment(\.appTheme) private var theme

    var body: some View {
        VStack(spacing: 16) {
            if screen.recipient.isEmpty {
                Text(copy.ADDRESS_UNAVAILABLE).foregroundStyle(theme.secondary)
            } else {
                QrCodeView(text: screen.recipient).frame(width: 200, height: 200).padding(8).background(Color.white)
                Text(copy.addressLabel(symbol: screen.fund)).font(.footnote).foregroundStyle(theme.secondary)
                Button(screen.recipient) { UIPasteboard.general.string = screen.recipient; _ = app.env.ui.toast(text: copy.COPIED) }
                    .font(.footnote).padding(12).background(theme.lightBackground, in: RoundedRectangle(cornerRadius: 8)).accessibilityIdentifier("address-copy")
            }
            Spacer()
        }
        .padding(24)
        .navigationTitle("\(copy.RECEIVE) · \(screen.fund)").navigationBarTitleDisplayMode(.inline)
        .accessibilityIdentifier("receive-address")
    }
}

/// RN TradeScreen.
struct TradeView: View {
    @StateObject private var observed: Observed<TradeState>
    @Environment(\.appTheme) private var theme
    @Environment(\.dismiss) private var dismiss
    private let tr = TradeCopy.shared

    init(fund: String, env: AppEnvironment) {
        _observed = StateObject(wrappedValue: Observed(env.tradeModel(fund: fund), ownsModel: true))
    }

    private var model: TradeModel { observed.model as! TradeModel }

    var body: some View {
        let s = observed.state
        ThemedForm {
            // the done state replaces the form: nothing to edit, check or send again until "New Swap"
            if s.finished {
                Section { TradeDoneView(state: s, onNew: { model.reset() }, onDone: { dismiss() }) }
            } else {
                Section {
                    WalletField(label: "\(tcopy.FROM) (\(s.from))", text: binding(model.current.fromAmount) { model.setAmount(text: $0) }, number: true, disabled: s.busy, id: "trade-from")
                    Button(UiCopy.shared.balance(amount: "\(s.balanceText) \(s.from)")) { model.useBalance() }.font(.footnote).accessibilityIdentifier("trade-balance")
                    Button { model.flip() } label: { Image(appIcon: .sort).tapTarget() }.accessibilityLabel(WalletUiCopy.shared.SWAP).frame(maxWidth: .infinity).disabled(s.busy).accessibilityIdentifier("trade-flip")
                    Text("\(tcopy.TO) (\(bidiValue(s.to))): \(bidiValue(LocaleFormat.shared.toFixed(value: s.toAmount, decimals: 3)))").bold().accessibilityIdentifier("trade-to")
                    if let rate = s.rateText { Text(rate).font(.footnote).foregroundStyle(theme.secondary).accessibilityIdentifier("trade-rate") }
                    Text("\(tr.FEE): \(tr.FREE)").font(.footnote).foregroundStyle(theme.secondary)
                    if !s.errors.isEmpty { Text(s.errors.joined(separator: "\n")).font(.footnote).foregroundStyle(theme.dangerText).announces(s.errors.joined(separator: "\n"), debounce: true).accessibilityIdentifier("trade-errors") }
                    if s.bookLoading { ProgressView() }
                }
                SendPhaseView(phase: s.phase) { dismiss() }
                if !s.busy {
                    Button(tcopy.NEXT) { model.next() }.frame(maxWidth: .infinity).disabled(!s.continueEnabled).accessibilityIdentifier("trade-next")
                }
            }
        }
        .navigationTitle(tr.TITLE).navigationBarTitleDisplayMode(.inline)
        .onAppear { model.start() }
        .modifier(CloseOn(closed: s.closed))
        .modifier(TradeAlertModifier(prompt: s.prompt, title: tr.CONFIRM_SWAP, onConfirm: { model.confirm() }, onDismiss: { model.dismissPrompt() }))
        .modifier(LeaveGuard(busy: s.busy))
        .accessibilityIdentifier("trade-screen")
    }
}

/// The swap's done state in place of its form (RN showed it as a sheet over the screen): the outcome's icon and
/// title, what was swapped, "Done" first and "New Swap". A spinner holds the title's place while the open orders
/// tell "swapped" from "pending".
struct TradeDoneView: View {
    let state: TradeState
    let onNew: () -> Void
    let onDone: () -> Void
    @Environment(\.appTheme) private var theme
    private let tr = TradeCopy.shared

    var body: some View {
        VStack(spacing: 12) {
            if let title = state.result {
                Image(appIcon: state.pending ? .info : .check).font(.system(size: 40, weight: .bold)).foregroundStyle(Color.white)
                    .padding(16).background(Circle().fill(state.pending ? theme.accent : Color(hex: 0x4CAF50))).accessibilityHidden(true)
                Text(title).font(.title3).bold().multilineTextAlignment(.center).foregroundStyle(theme.text)
                    .accessibilityAddTraits(.isHeader).announces(title).accessibilityIdentifier("trade-result")
            } else {
                ProgressView().padding(24).accessibilityIdentifier("trade-checking")
            }
            if let summary = state.summary {
                Text(bidiValue(summary)).multilineTextAlignment(.center).foregroundStyle(theme.text).accessibilityIdentifier("trade-summary")
            }
            if state.pending { Text(tr.PENDING_BODY).font(.footnote).multilineTextAlignment(.center).foregroundStyle(theme.secondary) }
            Button(action: onDone) { Text(tr.DONE).bold().frame(maxWidth: .infinity, minHeight: 36) }
                .buttonStyle(.prominentFill).padding(.top, 8).accessibilityIdentifier("trade-done")
            Button(action: onNew) { Text(tr.NEW_SWAP).bold().frame(maxWidth: .infinity, minHeight: 36) }
                .buttonStyle(.subtleFill).accessibilityIdentifier("trade-new")
        }
        .frame(maxWidth: .infinity).padding(.vertical, 16)
    }
}

private struct TradeAlertModifier: ViewModifier {
    let prompt: TradePrompt?
    let title: String
    let onConfirm: () -> Void
    let onDismiss: () -> Void

    func body(content: Content) -> some View {
        content.alert((prompt as? TradePromptAlert)?.title ?? title, isPresented: Binding(get: { prompt != nil }, set: { if !$0 { onDismiss() } })) {
            if prompt is TradePromptConfirm {
                Button(copy.CONFIRM, action: onConfirm).accessibilityIdentifier("prompt-confirm")
                Button(copy.CANCEL, role: .cancel, action: onDismiss)
            } else {
                Button(UiCopy.shared.OK, action: onDismiss)
            }
        } message: {
            if let c = prompt as? TradePromptConfirm { Text(c.text) }
            if let a = prompt as? TradePromptAlert { Text(a.message) }
        }
    }
}

/// RN redeemScreen (promote, Boost+, RC top-up).
struct RedeemView: View {
    @EnvironmentObject private var app: AppContainer
    @StateObject private var observed: Observed<RedeemState>
    @Environment(\.appTheme) private var theme
    @Environment(\.dismiss) private var dismiss
    private let rc = RedeemCopy.shared

    init(screen: AppScreenRedeem, env: AppEnvironment) {
        let kind = RedeemKind.entries.first { $0.rn == screen.redeemType } ?? .promote
        _observed = StateObject(wrappedValue: Observed(env.redeemModel(kind: kind, permlink: screen.permlink), ownsModel: true))
    }

    private var model: RedeemModel { observed.model as! RedeemModel }

    var body: some View {
        let s = observed.state
        ThemedForm {
            Section {
                Text("\(rc.USER): \(bidiValue("@" + (s.user ?? "")))")
                Text(s.balance.map { rc.points(value: LocaleFormat.shared.toFixed(value: $0.doubleValue, decimals: 3)) } ?? "--").bold().foregroundStyle(theme.accentText).accessibilityIdentifier("redeem-balance")
                if s.kind == .rcTopup { Text(rc.RC_DESC).font(.footnote).foregroundStyle(theme.secondary) }
                if s.kind == .promote {
                    WalletField(label: rc.PERMLINK_PLACEHOLDER, text: binding(model.current.permlink) { model.setPermlink(text: $0) }, disabled: s.busy, id: "redeem-permlink")
                        .anchorPreference(key: PromoteFieldKey.self, value: .bounds) { $0 }
                }
                if let until = s.boostedUntil { Text(rc.alreadyBoosted(date: until)).font(.footnote).foregroundStyle(theme.dangerText).announces(rc.alreadyBoosted(date: until), debounce: true) }
            }
            Section {
                if s.pricesLoading { ProgressView() } else if s.readFailed {
                    ReadFailedRow(text: ReadingUiCopy.shared.LOAD_FAILED_RETRY, id: "redeem-failed") { model.retry() }
                }
                Picker(rc.DAYS, selection: Binding(get: { s.days }, set: { model.setDays(days: $0) })) {
                    ForEach(s.prices, id: \.duration) { p in Text(Fmt.int(p.duration)).tag(p.duration) }
                }
                .pickerStyle(.segmented).accessibilityIdentifier("redeem-days")
                HStack { Text(L.Native.Ios.Wallet.days(count: Int(s.days))); Spacer(); Text(s.priceText).bold().accessibilityIdentifier("redeem-price") }
                if s.insufficient && s.kind == .rcTopup {
                    Text(rc.INSUFFICIENT).foregroundStyle(theme.dangerText)
                    Button(rc.BUY_POINTS) { app.push(AppScreenCompanion.shared.of(route: .boost, arg: s.user ?? "")) }
                }
            }
            // Close on "may have gone through" leaves the screen (#3703), as Trade and Android do
            SendPhaseView(phase: s.phase) { dismiss() }
            if !s.busy { Button(tcopy.NEXT) { model.next() }.frame(maxWidth: .infinity).disabled(!s.enabled).accessibilityIdentifier("redeem-next") }
        }
        .navigationTitle(s.kind.title).navigationBarTitleDisplayMode(.inline)
        .onAppear { model.start() }
        .modifier(CloseOn(closed: s.closed))
        .modifier(TradeAlertModifier(prompt: s.prompt, title: s.kind.title, onConfirm: { model.confirm() }, onDismiss: { model.dismissPrompt() }))
        // RN promoteView Autocomplete: the paths matching what is typed float under the field, over the rest of the
        // form, which stays where it is; a tap takes one
        .overlayPreferenceValue(PromoteFieldKey.self) { field in
            if let field, s.kind == .promote, !s.busy, !s.suggestions.isEmpty {
                GeometryReader { geo in
                    let rect = geo[field]
                    // never under the keyboard: the form's area ends above it, and a short one leaves the list less room
                    // (without room for one row none shows: typing goes on, a pick is optional)
                    PromoteSuggestions(paths: s.suggestions, room: geo.size.height - rect.maxY - 14) { model.pickSuggestion(path: $0) }
                        .frame(width: rect.width)
                        .offset(x: rect.minX, y: rect.maxY + 6)
                }
            }
        }
        .modifier(LeaveGuard(busy: s.busy))
        .accessibilityIdentifier("redeem-screen")
    }
}

/// Where the promote post field is, for the suggestions drawn over the form under it.
private struct PromoteFieldKey: PreferenceKey {
    static var defaultValue: Anchor<CGRect>? = nil
    static func reduce(value: inout Anchor<CGRect>?, nextValue: () -> Anchor<CGRect>?) { value = value ?? nextValue() }
}

/// The promote post field's path suggestions: a card over the form, scrolling past five rows.
private struct PromoteSuggestions: View {
    let paths: [String]
    /// The height left under the field; the list scrolls in what there is, and shows only when a row fits.
    let room: CGFloat
    let onPick: (String) -> Void
    @Environment(\.appTheme) private var theme
    /// One row with its divider, growing with the text size.
    @ScaledMetric(relativeTo: .body) private var row: CGFloat = 45

    var body: some View {
        if room >= row { card }
    }

    private var card: some View {
        let shape = RoundedRectangle(cornerRadius: 10)
        return ScrollView {
            VStack(spacing: 0) {
                ForEach(Array(paths.enumerated()), id: \.element) { index, path in
                    if index > 0 { Divider() }
                    Button { onPick(path) } label: {
                        Text(path).foregroundStyle(theme.text).lineLimit(1).truncationMode(.middle)
                            .frame(maxWidth: .infinity, minHeight: row - 1, alignment: .leading).padding(.horizontal, 12)
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .environment(\.layoutDirection, .leftToRight)
                    .accessibilityIdentifier("redeem-suggestion:\(path)")
                }
            }
        }
        .frame(height: min(CGFloat(min(paths.count, 5)) * row, room))
        .background(theme.background, in: shape)
        .clipShape(shape)
        .overlay(shape.stroke(theme.border))
        .shadow(color: .black.opacity(0.18), radius: 8, y: 3)
    }
}

/// RN AssetsSelect.
struct ManageAssetsView: View {
    @StateObject private var observed: Observed<ManageAssetsState>
    @Environment(\.appTheme) private var theme

    init(env: AppEnvironment) {
        _observed = StateObject(wrappedValue: Observed(env.manageAssetsModel(), ownsModel: true))
    }

    private var model: ManageAssetsModel { observed.model as! ManageAssetsModel }

    var body: some View {
        let s = observed.state
        Group {
            // the search field comes with the list, as on Android
            if let error = s.loadError {
                List { ErrorStateView(error: error) { model.retry() } }.themedList()
            } else {
                List { sections(s) }
                    .themedList()
                    .nameSearch(text: Binding(get: { s.query }, set: { model.setQuery(q: $0) }), prompt: copy.SEARCH)
            }
        }
        .overlay { if s.isLoading { ProgressView() } }
        .navigationTitle(copy.MANAGE_ASSETS).navigationBarTitleDisplayMode(.inline)
        .toolbar {
            if s.loadError == nil {
                EditButton()
                if s.saving { ProgressView() } else { Button(copy.CONFIRM) { model.confirm() }.disabled(s.user == nil || s.isLoading).accessibilityIdentifier("assets-confirm") }
            }
        }
        .onAppear { model.start() }
        .modifier(CloseOn(closed: s.closed))
        .alert(s.error ?? "", isPresented: Binding(get: { s.error != nil }, set: { if !$0 { model.dismissError() } })) { Button(UiCopy.shared.OK) { model.dismissError() } }
        .accessibilityIdentifier("manage-assets")
    }

    @ViewBuilder private func sections(_ s: ManageAssetsState) -> some View {
        Section(copy.SELECTED_ASSETS) {
            if s.selected.isEmpty { Text(copy.NO_SELECTED_ASSETS).font(.footnote).foregroundStyle(theme.secondary) }
            ForEach(s.selected, id: \.key) { a in
                Button { model.toggle(asset: a) } label: {
                    HStack { Image(appIcon: .checkbox, filled: true).accessibilityHidden(true); AssetIconView(url: a.iconUrl, size: 24); Text(a.symbol) }
                }
                .accessibilityAddTraits(.isSelected)
                .accessibilityIdentifier("selected-\(a.symbol)")
            }
            .onMove { from, to in if let f = from.first { model.move(from: Int32(f), to: Int32(to > f ? to - 1 : to)) } }
        }
        .themedCardRow()
        Section(copy.AVAILABLE_ASSETS) {
            ForEach(s.visibleAvailable, id: \.key) { a in
                Button { model.toggle(asset: a) } label: {
                    HStack { Image(appIcon: .checkbox).accessibilityHidden(true); AssetIconView(url: a.iconUrl, size: 24); Text(a.symbol) }
                }
                .accessibilityIdentifier("available-\(a.symbol)")
            }
        }
        .themedCardRow()
    }
}

/// RN tippingDialog.
struct TipSheet: View {
    @StateObject private var observed: Observed<TipState>
    @Environment(\.appTheme) private var theme
    @Environment(\.dismiss) private var dismiss
    private let tc = TipCopy.shared

    init(author: String, permlink: String, env: AppEnvironment) {
        _observed = StateObject(wrappedValue: Observed(env.tipModel(author: author, permlink: permlink), ownsModel: true))
    }

    private var model: TipModel { observed.model as! TipModel }

    var body: some View {
        let s = observed.state
        NavigationStack {
            ThemedForm {
                Section {
                    Text(tc.supportAuthor(author: s.author)).foregroundStyle(theme.secondary)
                    Text("\(tc.EXISTING) (\(Fmt.int(s.tipsCount)))").font(.caption).foregroundStyle(theme.secondary)
                    ForEach(s.tipsTotals.indices, id: \.self) { i in
                        let pair = s.tipsTotals[i]
                        Text(bidiValue("\(pair.second ?? "") \(pair.first ?? "")")).font(.caption)
                    }
                }
                Section(tc.TOKEN) {
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack {
                            ForEach(s.currencies, id: \.symbol) { c in
                                Button { model.setCurrency(symbol: c.symbol) } label: {
                                    VStack {
                                        Text(c.symbol).bold()
                                        if !c.balance.isEmpty { Text(c.balance).font(.caption2) }
                                    }
                                    .padding(8)
                                    .overlay(RoundedRectangle(cornerRadius: 10).stroke(c.symbol == s.currency ? theme.accent : theme.border))
                                }
                                .buttonStyle(.plain).accessibilityElement(children: .combine)
                                .accessibilityAddTraits(c.symbol == s.currency ? [.isButton, .isSelected] : .isButton)
                                .accessibilityIdentifier("tip-currency-\(c.symbol)")
                            }
                        }
                    }
                }
                Section(footer: Text(tc.maxDecimals(n: s.selected.precision))) {
                    WalletField(label: tc.AMOUNT, text: binding(model.current.amount) { model.setAmount(text: $0) }, number: true, disabled: s.busy, id: "tip-amount")
                }
                if s.user == nil { Text(tc.LOGIN_REQUIRED).foregroundStyle(theme.dangerText) }
                if s.overBalance { Text(tc.INSUFFICIENT).foregroundStyle(theme.dangerText).accessibilityIdentifier("tip-over-balance") }
                SendPhaseView(phase: s.phase, sheet: true) { dismiss() }
                if !s.busy { Button(tc.SEND) { model.send() }.frame(maxWidth: .infinity).disabled(!s.sendEnabled).accessibilityIdentifier("tip-send") }
            }
            .navigationTitle(tc.TITLE).navigationBarTitleDisplayMode(.inline)
        }
        .interactiveDismissDisabled(!s.closable)
        .onAppear { model.start() }
        .holdsSheet(s.unsent)
        .modifier(CloseOn(closed: s.closed))
        .alert(tc.CONFIRM_TITLE, isPresented: Binding(get: { s.confirming }, set: { if !$0 { model.dismissConfirm() } })) {
            Button(copy.CONFIRM) { model.confirm() }.accessibilityIdentifier("tip-confirm")
            Button(copy.CANCEL, role: .cancel) { model.dismissConfirm() }
        } message: {
            Text(tc.confirm(amount: s.amount, currency: s.currency, author: s.author))
        }
        .accessibilityIdentifier("tip-sheet")
    }
}

/// Delegate RC from someone else's profile menu (README "Wallet"): what can be delegated and what the account has
/// now, the amount in billions (at least 5), Delegate and, with a delegation, Remove; both confirm first.
struct RcDelegateSheet: View {
    @StateObject private var observed: Observed<RcDelegateState>
    @Environment(\.appTheme) private var theme
    @Environment(\.dismiss) private var dismiss
    private let rc = RcDelegateCopy.shared

    init(to: String, env: AppEnvironment) {
        _observed = StateObject(wrappedValue: Observed(env.rcDelegateModel(to: to), ownsModel: true))
    }

    private var model: RcDelegateModel { observed.model as! RcDelegateModel }

    var body: some View {
        let s = observed.state
        let review = s.prompt as? RcDelegatePromptReview
        NavigationStack {
            ThemedForm {
                Section {
                    Text(rc.intro(username: s.to)).foregroundStyle(theme.secondary)
                }
                if s.loadFailed {
                    Text(rc.LOAD_FAILED).foregroundStyle(theme.dangerText).accessibilityIdentifier("rc-delegate-load-failed")
                } else if s.available == nil {
                    ProgressView().frame(maxWidth: .infinity)
                } else {
                    Section {
                        Text(rc.available(rc: s.maxTotal)).accessibilityIdentifier("rc-delegate-available")
                        if s.existing > 0 {
                            Text(rc.current(username: s.to, rc: s.existing)).font(.footnote).foregroundStyle(theme.secondary)
                                .accessibilityIdentifier("rc-delegate-current")
                        }
                    }
                    Section(footer: footer(s)) {
                        WalletField(label: rc.AMOUNT_LABEL, text: binding(model.current.amount) { model.setAmount(text: $0) }, number: true, disabled: s.busy, id: "rc-delegate-amount", suffix: rc.UNIT)
                    }
                }
                SendPhaseView(phase: s.phase, sheet: true) { dismiss() }
                if !s.busy {
                    Button(rc.DELEGATE) { model.review() }.frame(maxWidth: .infinity).disabled(!s.reviewEnabled).accessibilityIdentifier("rc-delegate-review")
                    if s.canRemove {
                        Button(rc.REMOVE, role: .destructive) { model.remove() }.frame(maxWidth: .infinity).accessibilityIdentifier("rc-delegate-remove")
                    }
                }
            }
            .navigationTitle(rc.title(username: s.to)).navigationBarTitleDisplayMode(.inline)
        }
        .interactiveDismissDisabled(!s.closable)
        .onAppear { model.start() }
        .holdsSheet(s.unsent)
        .modifier(CloseOn(closed: s.closed))
        .alert(rc.CONFIRM_TITLE, isPresented: Binding(get: { review != nil }, set: { if !$0 { model.dismissPrompt() } })) {
            Button(copy.CONFIRM) { model.confirm() }.accessibilityIdentifier("rc-delegate-confirm")
            Button(copy.CANCEL, role: .cancel) { model.dismissPrompt() }
        } message: {
            if let review { Text(rc.confirm(review: review, existing: s.existing)) }
        }
        .accessibilityIdentifier("rc-delegate-sheet")
    }

    /// The problem with the typed amount, else the minimum.
    @ViewBuilder private func footer(_ s: RcDelegateState) -> some View {
        if let problem = s.problem {
            Text(rc.problem(problem: problem, maxTotal: s.maxTotal)).foregroundStyle(theme.dangerText).accessibilityIdentifier("rc-delegate-problem")
        } else {
            Text(rc.MINIMUM)
        }
    }
}

/// RN TRANSFER_FAVORITES: pick the recipient from the favourite accounts.
struct FavoritesSheet: View {
    let onPick: (String) -> Void
    @Environment(\.appTheme) private var theme
    @StateObject private var observed: Observed<TransferFavoritesState>

    init(env: AppEnvironment, onPick: @escaping (String) -> Void) {
        self.onPick = onPick
        _observed = StateObject(wrappedValue: Observed(env.transferFavoritesModel(), ownsModel: true))
    }

    private var model: TransferFavoritesModel { observed.model as! TransferFavoritesModel }

    var body: some View {
        let s = observed.state
        let fcopy = TransferFavoritesCopy.shared
        NavigationStack {
            List {
                // RN: the add row under the header button: a username and a save button
                if s.adding {
                    HStack {
                        TextField(fcopy.USERNAME, text: Binding(get: { s.addName }, set: { model.setAddName(text: $0) }))
                            .textInputAutocapitalization(.never).autocorrectionDisabled().accessibilityIdentifier("favorites-add-name")
                        // borderless: in a list row the button takes its own tap, not the whole row's
                        Button { model.add() } label: { Image(appIcon: .check).foregroundStyle(theme.accent).tapTarget() }
                            .buttonStyle(.borderless)
                            .disabled(s.isSaving || TransferFavoritesModel.companion.normalize(text: s.addName).isEmpty)
                            .accessibilityLabel(fcopy.CONFIRM_ADD).accessibilityIdentifier("favorites-add-save")
                    }
                    .themedCardRow()
                }
                ForEach(s.visible, id: \.self) { name in Button("@\(name)") { onPick(name) }.themedCardRow().accessibilityIdentifier("favorite-\(name)") }
                if !s.isLoading && s.error == nil && s.visible.isEmpty {
                    Text(fcopy.EMPTY).foregroundStyle(theme.secondary).themedCardRow().accessibilityIdentifier("favorites-empty")
                }
            }
                .themedList()
                .overlay { if s.isLoading { ProgressView() } }
                .nameSearch(text: Binding(get: { s.query }, set: { model.setQuery(q: $0) }), prompt: fcopy.SEARCH)
                .navigationTitle(fcopy.TITLE).navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .topBarTrailing) {
                        Button { model.toggleAdd() } label: { Label(s.adding ? fcopy.CANCEL_ADD : fcopy.ADD, appIcon: s.adding ? .close : .personAdd).labelStyle(.iconOnly) }
                            .accessibilityIdentifier("favorites-add-toggle")
                    }
                }
        }
        .onAppear { model.start() }
        // a searchable List cannot be measured (#3728)
        .presentationDetents([.large])
        .holdsSheet(!s.addName.isEmpty || !s.query.isEmpty)
    }
}

/// Back while a send runs: asks first (the send goes on without the screen and reports its outcome as a toast).
private struct LeaveGuard: ViewModifier {
    let busy: Bool
    @Environment(\.dismiss) private var dismiss
    @State private var asking = false

    func body(content: Content) -> some View {
        content
            .blocksBack(busy)
            .toolbar {
                if busy {
                    ToolbarItem(placement: .topBarLeading) {
                        Button { asking = true } label: { Label(UiCopy.shared.BACK, appIcon: .back).labelStyle(.iconOnly) }.accessibilityIdentifier("leave-guard-back")
                    }
                }
            }
            .alert(copy.LEAVE_TITLE, isPresented: $asking) {
                Button(copy.LEAVE) { dismiss() }.accessibilityIdentifier("leave-confirm")
                Button(copy.STAY, role: .cancel) {}
            } message: { Text(copy.LEAVE_MESSAGE) }
    }
}

/// RN QR_SCAN with `onScan`: the scanner for the transfer's recipient; the code's text goes back to the form.
private struct RecipientScanner: View {
    @StateObject private var observed: Observed<QrScanState>
    let onValue: (String) -> Void
    let onClose: () -> Void

    init(env: AppEnvironment, onValue: @escaping (String) -> Void, onClose: @escaping () -> Void) {
        _observed = StateObject(wrappedValue: Observed(env.qrScanModel(purpose: .value), ownsModel: true))
        self.onValue = onValue
        self.onClose = onClose
    }

    var body: some View {
        ZStack(alignment: .topLeading) {
            QrScannerView(observed: observed, onDenied: onClose).ignoresSafeArea()
            Button(action: onClose) {
                Image(appIcon: .close).scaledFont(18, weight: .semibold).foregroundStyle(.white)
                    .frame(width: 44, height: 44).background(Circle().fill(Color.black.opacity(0.4)))
            }
            .accessibilityLabel(UiCopy.shared.CLOSE)
            .accessibilityIdentifier("transfer-qr-close")
            .padding(12)
        }
        .background(Color.black) // media: the camera preview of the QR scanner
        .onEscape(onClose)
        .accessibilityIdentifier("transfer-qr")
        .onChange(of: observed.state.outcome as? NSObject) { _, _ in
            if let value = observed.state.outcome as? QrOutcomeValue {
                (observed.model as! QrScanModel).consumeOutcome()
                onValue(value.text)
            }
        }
    }
}
