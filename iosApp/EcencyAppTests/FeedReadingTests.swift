import Combine
import EcencyCore
import XCTest
@testable import EcencyApp

/// Pure helpers of the feed, posts and reading screens: menu effect mapping, vote sheet text, edit history
/// formatting, the feed tabs over UserDefaults and the destinations of the new screens.
@MainActor
final class FeedReadingTests: XCTestCase {
    func testMenuEffectsMapToUiActions() {
        XCTAssertEqual(MenuEffectAction.of(PostMenuEffectCopy(text: "https://ecency.com/@alice/one", toast: "Copied!")),
                       .copy(text: "https://ecency.com/@alice/one", toast: "Copied!"))
        XCTAssertEqual(MenuEffectAction.of(PostMenuEffectShare(message: "Title url")), .share("Title url"))
        XCTAssertEqual(MenuEffectAction.of(PostMenuEffectLogin.shared), .login)
        XCTAssertEqual(MenuEffectAction.of(PostMenuEffectStarted.shared), .nothing)
        XCTAssertEqual(MenuEffectAction.of(PostMenuEffectOpen(screen: AppScreenEditHistory(author: "alice", permlink: "one"))),
                       .push(NavState.companion.encodeScreen(screen: AppScreenEditHistory(author: "alice", permlink: "one"))))
    }

    func testMenuItemTitlesAreUpperCasedAndDeleteIsRed() {
        XCTAssertEqual(PostMenuItem.theCopy.title, "COPY LINK")
        XCTAssertEqual(PostMenuItem.muteAuthorTitle, "MUTE / BLOCK")
        XCTAssertTrue(PostMenuItem.delete_.destructive)
        XCTAssertFalse(PostMenuItem.share.destructive)
    }

    func testVoteSheetValueText() {
        XCTAssertEqual(VoteSheetState(percent: 50, down: true).weight, -5000)
    }

    func testHistoryDatesAndDiffRuns() {
        XCTAssertEqual(HistoryText.date("2026-10-02T10:00:00"), "October 2, 2026")
        XCTAssertEqual(HistoryText.date("2026-10-02T10:00:00.000Z"), "October 2, 2026")
        XCTAssertEqual(HistoryText.date("not a date"), "not a date")
        let runs = HistoryText.attributed([DiffSpan(kind: 0, text: "a "), DiffSpan(kind: -1, text: "old"), DiffSpan(kind: 1, text: "new")], text: .black)
        XCTAssertEqual(String(runs.characters), "a oldnew")
        XCTAssertEqual(runs.runs.count, 3)
    }

    func testFeedTabsPersistInUserDefaults() {
        let defaults = UserDefaults(suiteName: "feedx-tests")!
        defaults.removePersistentDomain(forName: "feedx-tests")
        let prefs = UserDefaultsPrefs(defaults: defaults)
        XCTAssertEqual(FeedTabs.shared.tabs(prefs: prefs, loggedIn: true).map(\.key), ["friends", "communities", "trending", "hot"])
        XCTAssertEqual(FeedTabs.shared.tabs(prefs: prefs, loggedIn: false).map(\.title), ["TRENDING", "HOT", "NEW"])
        XCTAssertEqual(FeedTabs.shared.save(prefs: prefs, tabs: [.hot]), "Please select 3 filters")
        XCTAssertNil(FeedTabs.shared.save(prefs: prefs, tabs: [.created, .hot, .blog]))
        XCTAssertEqual(FeedTabs.shared.tabs(prefs: prefs, loggedIn: true).map(\.key), ["created", "hot", "blog"])
    }

    func testQuickProfilePercent() {
        XCTAssertEqual(QuickProfileText.percent(87.26), "87.3%")
        XCTAssertEqual(QuickProfileText.percent(nil), "---")
    }

    func testNewScreensRoundTripThroughSavedNavigation() {
        for screen: AppScreen in [AppScreenVoters(author: "a", permlink: "p"), AppScreenReblogs(author: "a", permlink: "p"),
                                  AppScreenEditHistory(author: "a", permlink: "p"), AppScreenBotComments(author: "a", permlink: "p")] {
            let line = NavState.companion.encodeScreen(screen: screen)
            XCTAssertTrue((NavState.companion.decodeScreen(line: line) as? NSObject)?.isEqual(screen) == true, line)
            XCTAssertTrue(screen.route.built)
        }
    }

    func testVoteSheetStartsInDownvoteModeForADownvotedPost() {
        XCTAssertTrue(VoteSheetState.companion.open(rememberedPercent: 100, votedByMe: false, downvotedByMe: true).down)
        XCTAssertFalse(VoteSheetState.companion.open(rememberedPercent: 100, votedByMe: true, downvotedByMe: false).down)
        XCTAssertFalse(VoteSheetState.companion.open(rememberedPercent: 100, votedByMe: false, downvotedByMe: false).down)
    }

    func testFakeRestAnswersTheReadingServices() {
        XCTAssertNotNil(FakeRestHttp.answer("https://ecency.com/private-api/comment-history"))
        XCTAssertNotNil(FakeRestHttp.answer("https://translate.ecency.com/detect"))
        XCTAssertNil(FakeRestHttp.answer("https://ecency.com/auth-api/hs-token-refresh"))
    }
}

private extension PostMenuItem {
    static var muteAuthorTitle: String { PostMenuItem.mute.title }
}

/// The room under pinned tabs (#3734).
final class PinFillerTests: XCTestCase {
    /// Review of #3734: a taller window with the same content makes more room, so the header can still scroll away.
    func testATallerWindowGrowsTheFiller() {
        var filler = PinFiller()
        // a 300 pt header, 450 pt of rows, a 600 pt window: 150 pt more under the rows
        filler.update(content: 750, header: 300, viewport: 600)
        XCTAssertEqual(filler.height, 150)
        // the window grows to 900 pt; the content (with the filler) is still 900 pt, so no new content height comes
        filler.resize(viewport: 900)
        XCTAssertEqual(filler.height, 450, "the rows and the filler fill the taller window")
        filler.resize(viewport: 600)
        XCTAssertEqual(filler.height, 150, "and shrink back with it")
    }

    /**
     * Sentry ECENCY-MOBILE-3WH, 3XX, 3XR: the back button hung the app for 1 to 2 s after a profile. A lazy stack's
     * content height is an estimate that moves on every layout pass, most of all in a navigation transition; each new
     * estimate changed the filler's stored inputs, so the screen was rebuilt pass after pass while its filler stayed
     * 0 pt (Instruments, Release build: 1.4 s, 0.28 s without it). The screen now sees the height only, when it changes.
     */
    @MainActor
    func testMovingEstimatesOfALongListRebuildNothing() {
        let box = PinFillerBox()
        var changes = 0
        let watch = box.objectWillChange.sink { changes += 1 }
        defer { watch.cancel() }
        // a long list: the content is far taller than the header and the window, so no filler
        box.update(content: 5_000, header: 300, viewport: 600)
        XCTAssertEqual(box.height, 0)
        for estimate in stride(from: 5_000.0, through: 9_000.0, by: 137.0) {
            box.update(content: estimate, header: 300, viewport: 600)
        }
        XCTAssertEqual(changes, 0, "the height never changed")
        // a short list does change it, once
        box.update(content: 700, header: 300, viewport: 600)
        XCTAssertEqual(box.height, 200)
        XCTAssertEqual(changes, 1)
    }
}
