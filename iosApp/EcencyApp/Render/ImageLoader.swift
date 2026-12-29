import EcencyCore
import ImageIO
import UIKit

/// A decoded image ready for display, plus the source's natural size for layout.
final class LoadedImage {
    let image: UIImage
    /// Source pixel size. Like RN's AutoHeightImage, source pixels count as points for layout.
    let naturalSize: CGSize
    let animated: Bool
    /// Decoded bytes, the NSCache cost.
    let cost: Int

    init(image: UIImage, naturalSize: CGSize, animated: Bool, cost: Int) {
        self.image = image
        self.naturalSize = naturalSize
        self.animated = animated
        self.cost = cost
    }
}

/// Shared image pipeline for post bodies and chip avatars.
///
/// - One network fetch per URL at a time (in-flight tasks are shared), one decode per URL and size.
/// - Decoded images stay in an NSCache keyed by URL and target pixel size, so rows that scroll back
///   in are drawn from memory; URLCache keeps the bytes on disk.
/// - Failures are remembered for `retryAfter`, so a dead URL is not refetched on every pass.
/// - Decoding runs off the main thread and downsamples to the display size; animated images are
///   capped by total decoded frame bytes.
final class ImageLoader: @unchecked Sendable {
    typealias Fetch = @Sendable (URL) async -> Data?

    static let shared = ImageLoader()
    static let retryAfter: TimeInterval = 60
    /// Upper bound for one animated image's decoded frames.
    static let maxAnimationBytes = 24 << 20
    /// The most pixels one decode keeps (about 96 MB at 4 bytes a pixel), so a zoomable huge file stays in memory.
    static let maxDecodeArea: CGFloat = 24_000_000

    private static let session: URLSession = {
        let config = URLSessionConfiguration.default
        // a folder of its own: without one it is the file of `URLCache.shared`, which is emptied when an account leaves
        config.urlCache = URLCache(memoryCapacity: 16 << 20, diskCapacity: 256 << 20, directory: .cachesDirectory.appending(path: "pictures"))
        return URLSession(configuration: config)
    }()

    /// The request for [url]: to Ecency's image proxies it names AVIF and WebP, which ImageIO decodes on iOS 17
    /// (README "Image formats", issue #3686), so the proxy answers in those instead of the source format.
    static func request(for url: URL) -> URLRequest {
        var request = URLRequest(url: url)
        if let accept = ImageAccept.shared.header(url: url.absoluteString, avif: true, webp: true) {
            request.setValue(accept, forHTTPHeaderField: ImageAccept.shared.NAME)
        }
        return request
    }

    static let networkFetch: Fetch = fetch(over: session)

    /// The network fetch over [session] (tests pass one that records the requests, and a lower [max]).
    static func fetch(over session: URLSession, max: Int = PhotoSaver.maxBytes) -> Fetch {
        { url in await PictureAnswer(max: max).data(for: request(for: url), over: session) }
    }

    private let lock = NSLock()
    private var fetchImpl: Fetch
    private var dataTasks: [String: Task<Data?, Never>] = [:]
    private var decodeTasks: [String: Task<LoadedImage?, Never>] = [:]
    private var failures: [String: Date] = [:]
    private let decoded = NSCache<NSString, LoadedImage>()

    init(fetch: @escaping Fetch = ImageLoader.networkFetch) {
        fetchImpl = fetch
        decoded.totalCostLimit = 96 << 20
    }

    /// Replaces the network fetch (tests count requests with this) and drops every cache.
    func setFetch(_ fetch: @escaping Fetch) {
        lock.withLock {
            fetchImpl = fetch
            dataTasks.removeAll()
            decodeTasks.removeAll()
            failures.removeAll()
        }
        decoded.removeAllObjects()
    }

    private static func key(_ src: String, _ maxPixel: CGFloat) -> String { "\(src)#\(Int(maxPixel.rounded()))" }

    /// The decoded image if it is already in memory, without starting a load.
    func cached(_ src: String, maxPixel: CGFloat) -> LoadedImage? {
        decoded.object(forKey: ImageLoader.key(src, maxPixel) as NSString)
    }

    /// `maxPixel` is the widest the image is drawn, in pixels (display width x screen scale).
    func load(_ src: String, maxPixel: CGFloat) async -> LoadedImage? {
        let key = ImageLoader.key(src, maxPixel)
        if let hit = decoded.object(forKey: key as NSString) { return hit }
        let task: Task<LoadedImage?, Never> = lock.withLock {
            if let running = decodeTasks[key] { return running }
            let task = Task.detached(priority: .userInitiated) { [self] () -> LoadedImage? in
                guard let data = await data(for: src) else { return nil }
                return ImageLoader.decode(data, maxPixel: maxPixel)
            }
            decodeTasks[key] = task
            return task
        }
        let result = await task.value
        lock.withLock { decodeTasks[key] = nil }
        if let result { decoded.setObject(result, forKey: key as NSString, cost: result.cost) }
        return result
    }

    private func data(for src: String) async -> Data? {
        let task: Task<Data?, Never>? = lock.withLock {
            if let failed = failures[src], Date().timeIntervalSince(failed) < ImageLoader.retryAfter { return nil }
            if let running = dataTasks[src] { return running }
            guard let url = URL(string: src) else { return nil }
            let fetch = fetchImpl
            let task = Task.detached(priority: .userInitiated) { await fetch(url) }
            dataTasks[src] = task
            return task
        }
        guard let task else { return nil }
        let data = await task.value
        lock.withLock {
            dataTasks[src] = nil
            if data == nil { failures[src] = Date() } else { failures[src] = nil }
        }
        return data
    }

    /// Decodes at no more than `maxPixel` wide (never upscaled). Animated images keep frames until
    /// `maxAnimationBytes` is reached; a single surviving frame shows as a still image.
    static func decode(_ data: Data, maxPixel: CGFloat, maxArea: CGFloat = maxDecodeArea) -> LoadedImage? {
        guard let source = CGImageSourceCreateWithData(data as CFData, [kCGImageSourceShouldCache: false] as CFDictionary),
              CGImageSourceGetCount(source) > 0 else { return nil }
        let props = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any]
        let width = (props?[kCGImagePropertyPixelWidth] as? CGFloat) ?? 0
        let height = (props?[kCGImagePropertyPixelHeight] as? CGFloat) ?? 0
        guard width > 0, height > 0 else { return nil }
        // Never wider than the file, and never more than maxArea pixels in all (the aspect is kept).
        var targetWidth = min(max(1, maxPixel), width)
        let area = targetWidth * targetWidth * height / width
        if area > maxArea { targetWidth *= (maxArea / area).squareRoot() }
        // Thumbnail size limits the longer side; scale it so the width lands on targetWidth.
        let maxSide = max(1, targetWidth) * max(1, height / width)
        let options = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceShouldCacheImmediately: true,
            kCGImageSourceThumbnailMaxPixelSize: min(maxSide, max(width, height)),
        ] as CFDictionary
        let natural = CGSize(width: width, height: height)

        let count = CGImageSourceGetCount(source)
        if count > 1 {
            var frames: [UIImage] = []
            var delays: [Double] = []
            var bytes = 0
            for i in 0..<count {
                guard let cg = CGImageSourceCreateThumbnailAtIndex(source, i, options) else { continue }
                let frameBytes = cg.bytesPerRow * cg.height
                if !frames.isEmpty, bytes + frameBytes > maxAnimationBytes { break }
                bytes += frameBytes
                frames.append(UIImage(cgImage: cg))
                delays.append(frameDuration(source, i))
            }
            let timed = timeSlots(frames, delays)
            if frames.count > 1, let animated = UIImage.animatedImage(with: timed.frames, duration: timed.duration) {
                return LoadedImage(image: animated, naturalSize: natural, animated: true, cost: bytes)
            }
            if let first = frames.first {
                return LoadedImage(image: first, naturalSize: natural, animated: false, cost: bytes)
            }
            return nil
        }
        guard let cg = CGImageSourceCreateThumbnailAtIndex(source, 0, options) else { return nil }
        return LoadedImage(image: UIImage(cgImage: cg), naturalSize: natural, animated: false, cost: cg.bytesPerRow * cg.height)
    }

    /// UIImage shows an animation's frames for equal times, so each frame is repeated for its own delay, in slots of
    /// the delays' greatest common divisor (whole 10 ms, as GIF counts). Past `maxSlots` slots, every frame still needs
    /// one: frames shorter than a slot of the time left get one each, and the others share the slots left by their
    /// delays, rounded down, then the rest to the largest remainders (the closest split equal slots allow). The animation always lasts its own total; with `maxSlots` frames
    /// or more, each frame is shown once over that total.
    private static func timeSlots(_ frames: [UIImage], _ delays: [Double]) -> (frames: [UIImage], duration: Double) {
        let tens = delays.map { max(1, Int(($0 * 100).rounded())) }
        let total = tens.reduce(0, +)
        let duration = Double(total) / 100
        let slot = tens.reduce(0) { gcd($0, $1) }
        guard slot > 0, frames.count < maxSlots else { return (frames, duration) }
        var counts: [Int]
        if total / slot <= maxSlots {
            counts = tens.map { $0 / slot }
        } else {
            var short = Set<Int>()
            var budget = maxSlots
            var rest = total
            while true {
                let unit = Double(rest) / Double(budget)
                let newly = tens.indices.filter { !short.contains($0) && Double(tens[$0]) < unit }
                if newly.isEmpty { break }
                for i in newly { short.insert(i); budget -= 1; rest -= tens[i] }
            }
            let unit = Double(rest) / Double(max(1, budget))
            counts = tens.indices.map { short.contains($0) ? 1 : max(1, Int(Double(tens[$0]) / unit)) }
            // the slots rounding down left go to the frames it cut most (largest remainder), so the whole budget
            // keeps frames of different lengths apart
            let left = maxSlots - counts.reduce(0, +)
            if left > 0 {
                let cut = tens.indices.filter { !short.contains($0) }
                    .sorted { a, b in
                        let ra = Double(tens[a]) / unit - Double(counts[a]), rb = Double(tens[b]) / unit - Double(counts[b])
                        return ra != rb ? ra > rb : a < b
                    }
                for i in cut.prefix(left) { counts[i] += 1 }
            }
        }
        var slots: [UIImage] = []
        for (frame, count) in zip(frames, counts) { slots.append(contentsOf: repeatElement(frame, count: count)) }
        return (slots, duration)
    }

    private static let maxSlots = 3000

    private static func gcd(_ a: Int, _ b: Int) -> Int { b == 0 ? a : gcd(b, a % b) }

    private static func frameDuration(_ source: CGImageSource, _ index: Int) -> Double {
        let props = CGImageSourceCopyPropertiesAtIndex(source, index, nil) as? [CFString: Any]
        // a GIF's frame times, or an animated WebP's (the proxy answers an animated source in WebP)
        let gif = props?[kCGImagePropertyGIFDictionary] as? [CFString: Any]
        let webp = props?[kCGImagePropertyWebPDictionary] as? [CFString: Any]
        let delay = (gif?[kCGImagePropertyGIFUnclampedDelayTime] as? Double)
            ?? (gif?[kCGImagePropertyGIFDelayTime] as? Double)
            ?? (webp?[kCGImagePropertyWebPUnclampedDelayTime] as? Double)
            ?? (webp?[kCGImagePropertyWebPDelayTime] as? Double)
            ?? 0.1
        // Browsers treat delays under 20 ms as 100 ms.
        return delay < 0.02 ? 0.1 : delay
    }
}

/// The answer to one picture's request, collected in the chunks URLSession delivers: nil unless it is a success of at
/// most `max` bytes, the size a picture can be saved at. A longer one is stopped as soon as it is known to be longer.
private final class PictureAnswer: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    private let max: Int
    private var data = Data()
    private var continuation: CheckedContinuation<Data?, Never>?

    init(max: Int) { self.max = max }

    func data(for request: URLRequest, over session: URLSession) async -> Data? {
        await withCheckedContinuation { c in
            continuation = c
            let task = session.dataTask(with: request)
            task.delegate = self
            task.resume()
        }
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse,
                    completionHandler: @escaping (URLSession.ResponseDisposition) -> Void) {
        let success = (response as? HTTPURLResponse).map { (200..<300).contains($0.statusCode) } ?? true
        completionHandler(success && response.expectedContentLength <= Int64(max) ? .allow : .cancel)
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive chunk: Data) {
        data.append(chunk)
        if data.count > max { dataTask.cancel() }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        continuation?.resume(returning: error == nil && data.count <= max ? data : nil)
        continuation = nil
    }
}
