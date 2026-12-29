import SwiftUI
import XCTest
@testable import EcencyApp

/// What a wallet form refuses never stays in its field: the amount shown is the one that is signed.
@MainActor
final class WalletFieldTests: XCTestCase {
    /// As the wallet's forms do: at most three decimals, and a refused text leaves the state as it was.
    private final class Form: ObservableObject {
        @Published private(set) var amount: String
        init(_ amount: String) { self.amount = amount }

        func set(_ text: String) {
            let decimals = text.split(separator: ".", omittingEmptySubsequences: false).dropFirst().first?.count ?? 0
            if decimals <= 3, text != amount { amount = text }
        }
    }

    private struct FormView: View {
        @ObservedObject var form: Form
        var body: some View { WalletField(label: "", text: Binding(get: { form.amount }, set: { form.set($0) }), number: true, id: "amount") }
    }

    private func textField(in view: UIView) -> UITextField? {
        view as? UITextField ?? view.subviews.lazy.compactMap { self.textField(in: $0) }.first
    }

    private func run(_ milliseconds: Int) { RunLoop.main.run(until: Date().addingTimeInterval(Double(milliseconds) / 1_000)) }

    func testAFieldShowsWhatTheFormKeptHoweverFastTheKeysCome() throws {
        let scene = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first
        let window = scene.map { UIWindow(windowScene: $0) } ?? UIWindow()
        defer { window.isHidden = true }
        var stuck: [String] = []
        // keys within one frame, at its edges and frames apart
        for gap in [0, 1, 4, 8, 12, 15, 16, 17, 20, 33] {
            for (start, keys) in [("200.12", "34"), ("200.12", "345"), ("200.123", "45")] {
                let form = Form(start)
                window.rootViewController = UIHostingController(rootView: FormView(form: form))
                window.makeKeyAndVisible()
                run(50)
                let field = try XCTUnwrap(textField(in: window))
                XCTAssertTrue(field.becomeFirstResponder())
                field.selectedTextRange = field.textRange(from: field.endOfDocument, to: field.endOfDocument)
                for key in keys {
                    field.insertText(String(key))
                    if gap > 0 { run(gap) }
                }
                let end = Date().addingTimeInterval(1)
                while field.text != form.amount && Date() < end { run(20) }
                XCTAssertEqual(form.amount, "200.123")
                if field.text != form.amount { stuck.append("\(start)+\(keys) \(gap) ms apart: \(field.text ?? "")") }
            }
        }
        XCTAssertEqual(stuck, [])
    }
}
