import ImageIO
import UIKit
import UniformTypeIdentifiers

/// A picture another app hands to the share extension, saved as a file in the share's folder. Compiled into the
/// extension and into the app (for its tests).
enum SharedPicture {
    /// Saves [provider]'s picture into [folder] and answers with its file name, nil when there is none. The file is
    /// copied when there is one. An app that holds the picture in memory (RN eshare: "e.g. the system screenshot
    /// sheet") hands over an archive of the object instead, which no app reads as a picture: then the picture itself is
    /// asked for and written, as RN did. The answer comes once, on a queue of the provider's.
    static func save(from provider: NSItemProvider, into folder: URL, done: @escaping (String?) -> Void) {
        let type = UTType.image.identifier
        provider.loadFileRepresentation(forTypeIdentifier: type) { url, _ in
            // the file is gone once this returns
            if let url, let name = copy(url, into: folder) { return done(name) }
            provider.loadItem(forTypeIdentifier: type, options: nil) { item, _ in done(write(item, into: folder)) }
        }
    }

    private static func write(_ item: NSSecureCoding?, into folder: URL) -> String? {
        if let url = item as? URL { return url.isFileURL ? copy(url, into: folder) : nil }
        if let data = item as? Data {
            guard isPicture(CGImageSourceCreateWithData(data as CFData, nil)) else { return nil }
            return write(data, extension: "img", into: folder)
        }
        guard let image = item as? UIImage else { return nil }
        // a PNG keeps every pixel of a screenshot, but not which way up a photo is held
        if image.imageOrientation == .up { return image.pngData().flatMap { write($0, extension: "png", into: folder) } }
        return image.jpegData(compressionQuality: 0.95).flatMap { write($0, extension: "jpg", into: folder) }
    }

    private static func copy(_ url: URL, into folder: URL) -> String? {
        guard isPicture(CGImageSourceCreateWithURL(url as CFURL, nil)) else { return nil }
        let name = fileName(url.pathExtension)
        return (try? FileManager.default.copyItem(at: url, to: folder.appendingPathComponent(name))) != nil ? name : nil
    }

    private static func write(_ data: Data, extension ext: String, into folder: URL) -> String? {
        let name = fileName(ext)
        return (try? data.write(to: folder.appendingPathComponent(name))) != nil ? name : nil
    }

    private static func fileName(_ ext: String) -> String { "image-\(UUID().uuidString).\(ext.isEmpty ? "img" : ext.lowercased())" }

    /// The header names a picture with a size, the first thing the app asks of it too (EditorImages.prepare). Nothing is decoded.
    private static func isPicture(_ source: CGImageSource?) -> Bool {
        guard let source, let props = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any] else { return false }
        return props[kCGImagePropertyPixelWidth] != nil && props[kCGImagePropertyPixelHeight] != nil
    }
}
