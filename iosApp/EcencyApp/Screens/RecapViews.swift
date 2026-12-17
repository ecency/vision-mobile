import EcencyCore
import SwiftUI
import UIKit

/// The story's tap zones (web recap-story.tsx).
enum RecapStoryTap {
    static func turn(x: CGFloat, width: CGFloat) -> Int { 0 }
}

struct RecapBannerView: View {
    static func target(_ state: RecapBannerState) -> AppScreen? { nil }

    var body: some View { EmptyView() }
}

extension ShellToolbar {
    static func withFlair(_ avatar: UIImage, flair: AvatarFlair?, scale: CGFloat) -> UIImage { avatar }
}
