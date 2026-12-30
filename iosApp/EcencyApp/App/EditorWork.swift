import EcencyCore
import SwiftUI
import UIKit

/// A sheet over the post editor.
enum EditorSheet: String, Identifiable {
    case link, snippets, poll, options, community, uploads, photos, addPhotos, camera, translate, aiAssist, aiImage, dictation, video
    var id: String { rawValue }
}

/// What a post editor works on: its models, the sheet that is open over it and what that sheet holds. The app keeps it
/// with the editor's place in the navigation (`AppContainer.editorWork`), not with its views: the app lock takes the
/// views away, and an upload, a recording, typed words or an AI answer that was not used yet must not go with them.
/// Android keeps the same in its `StackEntry`. It goes when the editor is left.
@MainActor
final class EditorWork: ObservableObject {
    let editor: Observed<EditorState>
    let uploads: Observed<UploadsState>
    let video: Observed<VideoUploadState>
    private let env: AppEnvironment

    /// The open sheet; what it held goes when it closes or gives way to another one.
    @Published var sheet: EditorSheet? {
        didSet { if sheet != oldValue { held = nil } }
    }
    private var held: AnyObject?

    init(args: EditorArgs, env: AppEnvironment) {
        self.env = env
        let model = env.editorModel(args: args)
        editor = Observed(model, ownsModel: true)
        uploads = Observed(env.uploadsModel(editor: model), ownsModel: true)
        video = Observed(env.videoUploadModel(editor: model), ownsModel: true)
    }

    var model: EditorModel { editor.model as! EditorModel }
    var uploader: UploadsModel { uploads.model as! UploadsModel }
    var uploadedVideo: VideoUploadModel { video.model as! VideoUploadModel }

    /// `sheet` for SwiftUI, which closes a sheet whose screen goes away: under the lock that is not the user's doing.
    var openSheet: Binding<EditorSheet?> {
        Binding(get: { self.sheet }, set: { next in
            if next == nil, self.env.appLock.current.hidesContent { return }
            self.sheet = next
        })
    }

    /// The open sheet's own object, made when the sheet is first shown.
    func hold<Kept: AnyObject>(_ make: () -> Kept) -> Kept {
        if let kept = held as? Kept { return kept }
        let kept = make()
        held = kept
        return kept
    }

    /// From the Files importer, which says itself what is wrong with a file: nothing when it was closed without one.
    func uploadFiles(_ images: [PickedImage]) {
        if !images.isEmpty { upload(images) }
    }

    /// `taken`: with the camera just now, so the picture is in no library.
    func upload(_ images: [PickedImage], insert: Bool = true, taken: Bool = false) {
        if images.isEmpty {
            env.ui.toast(text: UiCopy.shared.INVALID_IMAGE)
        } else if taken {
            uploader.uploadTaken(files: images)
        } else {
            uploader.upload(files: images, insert: insert)
        }
    }
}

/// What a form holds while it is typed in, for a sheet whose words must outlive its view (`EditorWork.hold`).
@MainActor
final class SheetForm<Value>: ObservableObject {
    @Published var value: Value
    /// As the sheet opened: what differs is the user's (`holdsSheet`).
    let start: Value

    init(_ value: Value) {
        self.value = value
        start = value
    }
}
