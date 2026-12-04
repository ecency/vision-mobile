import SwiftUI

/// Several images one at a time, swiped sideways, with page dots (#3787): a feed card's images and a wave's image
/// set. The frame is fixed (`width` x `height`), so a list never jumps while swiping. The pages are lazy: only the
/// one on screen (and the one a swipe brings in) is built and loads its image. Taps are the caller's (a card's opens
/// the post); the scroll view takes horizontal drags only, and follows the layout direction. The dots are decoration:
/// VoiceOver reads the caller's label.
struct ImageCarousel<Page: View>: View {
    let count: Int
    let width: CGFloat
    let height: CGFloat
    var identifier = "image-carousel"
    @ViewBuilder let page: (Int) -> Page
    @State private var current: Int? = 0

    var body: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            LazyHStack(spacing: 0) {
                ForEach(0..<count, id: \.self) { i in
                    page(i)
                        .frame(width: width, height: height)
                        .clipped()
                        .accessibilityIdentifier("\(identifier)-page-\(i)")
                }
            }
            .scrollTargetLayout()
        }
        .scrollTargetBehavior(.paging)
        .scrollPosition(id: $current)
        .frame(width: width, height: height)
        .overlay(alignment: .bottom) {
            if count > 1 {
                HStack(spacing: 4) {
                    ForEach(0..<count, id: \.self) { i in
                        Circle().fill(Color.white.opacity(i == (current ?? 0) ? 1 : 0.5)).frame(width: 6, height: 6)
                    }
                }
                .padding(.horizontal, 6)
                .padding(.vertical, 4)
                // a scrim over the photo, so the dots read on light and dark images alike
                .background(Color.black.opacity(0.35), in: Capsule())
                .padding(.bottom, 8)
                .accessibilityHidden(true)
            }
        }
        .accessibilityIdentifier(identifier)
    }
}
