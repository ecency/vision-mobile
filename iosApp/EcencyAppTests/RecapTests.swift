import EcencyCore
import UIKit
import XCTest
@testable import EcencyApp

/// The year recap's platform glue (#3811): the story's tap zones, the banner's target and the seasonal flair drawn
/// into the toolbar's avatar image.
@MainActor
final class RecapTests: XCTestCase {
    private let scale: CGFloat = 2

    private func plainAvatar() -> UIImage {
        let format = UIGraphicsImageRendererFormat.preferred()
        format.scale = scale
        let side = ShellToolbar.avatarSize
        let image = UIGraphicsImageRenderer(size: CGSize(width: side, height: side), format: format).image { ctx in
            UIColor.gray.setFill()
            ctx.fill(CGRect(x: 0, y: 0, width: side, height: side))
        }
        return ShellToolbar.round(image, scale: scale)
    }

    /// The alpha of the pixel at [point] (points) of [image].
    private func alpha(_ image: UIImage, at point: CGPoint) -> CGFloat {
        guard let cg = image.cgImage else { return 0 }
        let x = Int(point.x * image.scale), y = Int(point.y * image.scale)
        var pixel = [UInt8](repeating: 0, count: 4)
        let space = CGColorSpaceCreateDeviceRGB()
        guard let ctx = CGContext(data: &pixel, width: 1, height: 1, bitsPerComponent: 8, bytesPerRow: 4, space: space,
                                  bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue) else { return 0 }
        ctx.draw(cg, in: CGRect(x: -x, y: -(cg.height - 1 - y), width: cg.width, height: cg.height))
        return CGFloat(pixel[3]) / 255
    }

    /// (g) No flair: the toolbar keeps the plain round avatar, at its own size.
    func testWithoutAFlairTheAvatarImageIsThePlainOne() {
        let avatar = plainAvatar()
        let drawn = ShellToolbar.withFlair(avatar, flair: nil, scale: scale)
        XCTAssertEqual(drawn.size, avatar.size)
    }

    /// (g) A flair draws its marks outside the avatar's circle: the image grows to hold them, the avatar stays centred.
    func testAFlairWidensTheImageAndDrawsMarksOnTheEdge() throws {
        let avatar = plainAvatar()
        let flair = try XCTUnwrap(AvatarFlairs.shared.on(day: CalendarDay(year: 2026, month: 12, day: 24)))
        let drawn = ShellToolbar.withFlair(avatar, flair: flair, scale: scale)
        XCTAssertGreaterThan(drawn.size.width, avatar.size.width, "room for the marks outside the avatar")
        XCTAssertEqual(drawn.size.width, drawn.size.height)
        let centre = CGPoint(x: drawn.size.width / 2, y: drawn.size.height / 2)
        XCTAssertGreaterThan(alpha(drawn, at: centre), 0.9, "the avatar is still drawn in the middle")
        // the first mark sits at its angle (clockwise from the top) on the avatar's edge circle
        let mark = try XCTUnwrap(flair.marks.first)
        let radians = mark.angle * .pi / 180
        let r = avatar.size.width / 2
        let onEdge = CGPoint(x: centre.x + r * sin(radians), y: centre.y - r * cos(radians))
        // just outside the circle, where only a mark can have drawn
        let outside = CGPoint(x: centre.x + (r + 1.5) * sin(radians), y: centre.y - (r + 1.5) * cos(radians))
        XCTAssertGreaterThan(alpha(drawn, at: onEdge), 0.9)
        XCTAssertGreaterThan(alpha(drawn, at: outside), 0.9, "a mark is drawn over the edge")
        // between two marks, outside the string, nothing
        let between = (flair.marks[0].angle + flair.marks[1].angle) / 2 * .pi / 180
        let empty = CGPoint(x: centre.x + (r + 4) * sin(between), y: centre.y - (r + 4) * cos(between))
        XCTAssertLessThan(alpha(drawn, at: empty), 0.1)
    }

    /// (c) The story's thirds: the end's turns forward, the start's back, the middle does nothing.
    func testTheStorysThirdsTurnPages() {
        XCTAssertEqual(RecapStoryTap.turn(x: 350, width: 390, direction: .leftToRight), 1)
        XCTAssertEqual(RecapStoryTap.turn(x: 20, width: 390, direction: .leftToRight), -1)
        XCTAssertEqual(RecapStoryTap.turn(x: 195, width: 390, direction: .leftToRight), 0)
        XCTAssertEqual(RecapStoryTap.turn(x: 350, width: 390, direction: .rightToLeft), -1)
        XCTAssertEqual(RecapStoryTap.turn(x: 20, width: 390, direction: .rightToLeft), 1)
        XCTAssertEqual(RecapStoryTap.turn(x: 195, width: 390, direction: .rightToLeft), 0)
    }

    /// (f) The banner opens the account's profile on the recap tab of the offered year.
    func testTheBannerOpensTheRecapOfItsYear() throws {
        let screen = try XCTUnwrap(RecapBannerView.target(RecapBannerState(year: KotlinInt(int: 2026), account: "spike-alice")) as? AppScreenProfile)
        XCTAssertEqual(screen.author, "spike-alice")
        XCTAssertEqual(screen.section, "recap/2026")
        XCTAssertNil(RecapBannerView.target(RecapBannerState(year: nil, account: nil)))
    }

    /// One image share at a time across the tab and the story, and none presented after its page left (#3811).
    func testOneImageShareAtATimeAndNoneAfterItsPageLeft() async {
        let gate = ImageShareGate()
        var release: CheckedContinuation<Void, Never>?
        let loading = expectation(description: "the card download started")
        let slow: () async -> UIImage? = {
            await withCheckedContinuation { release = $0; loading.fulfill() }
            return UIImage()
        }
        let never = expectation(description: "a share sheet over the next screen")
        never.isInverted = true
        let share = gate.start(load: slow, present: { _, _ in never.fulfill() }, failed: {})
        XCTAssertNotNil(share)
        await fulfillment(of: [loading], timeout: 5)
        XCTAssertNil(gate.start(load: { UIImage() }, present: { _, _ in never.fulfill() }, failed: {}), "a second tap while it downloads")
        XCTAssertTrue(gate.busy)
        // another share page leaving (one that started nothing running) leaves this share alone
        gate.cancel(UUID())
        XCTAssertTrue(gate.busy, "not the other page's share")
        // the reader closes the story before the card arrives
        gate.cancel(share!)
        XCTAssertFalse(gate.busy, "free again at once")
        release?.resume()
        await fulfillment(of: [never], timeout: 1)
    }

    /// A card that arrives during a transition is presented after it (SystemShare waits): until then the page that
    /// asked can still call it off, and a share started later supersedes it (#3811).
    func testAShareWaitingForATransitionIsStillCalledOffByItsPage() async {
        let gate = ImageShareGate()
        var wanted: (@MainActor () -> Bool)?
        let arrived = expectation(description: "the card arrived")
        let share = gate.start(load: { UIImage() }, present: { _, stillWanted in wanted = stillWanted; arrived.fulfill() }, failed: {})
        await fulfillment(of: [arrived], timeout: 5)
        XCTAssertFalse(gate.busy, "the next share may start")
        XCTAssertEqual(wanted?(), true, "presented when the transition ends")
        gate.cancel(share!)
        XCTAssertEqual(wanted?(), false, "its page left during the transition: no sheet")

        var first: (@MainActor () -> Bool)?
        let again = expectation(description: "the second card arrived")
        _ = gate.start(load: { UIImage() }, present: { _, stillWanted in first = stillWanted; again.fulfill() }, failed: {})
        await fulfillment(of: [again], timeout: 5)
        let later = expectation(description: "a later share")
        _ = gate.start(load: { UIImage() }, present: { _, _ in later.fulfill() }, failed: {})
        XCTAssertEqual(first?(), false, "a later share supersedes the waiting one")
        await fulfillment(of: [later], timeout: 5)
    }
}

