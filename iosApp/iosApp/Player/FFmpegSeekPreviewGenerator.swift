import ComposeApp
import Foundation
import MpvMedia

/// Seek-bar pictures. The work is done in MpvMedia, next to the FFmpeg that mpv uses.
final class FFmpegSeekPreviewGenerator: NSObject, NuvioSeekPreviewGenerator {
    private let preview: FFmpegSeekPreview

    init(url: String, headers: [String: String]) {
        preview = FFmpegSeekPreview(url: url, headers: headers)
        super.init()
    }

    func frameJpeg(positionMs: Int64, maxWidth: Int32) -> Data? {
        preview.frameJpeg(positionMs: positionMs, maxWidth: maxWidth)
    }

    func lastTimings() -> String? { preview.lastTimings() }
    func describe() -> String? { preview.describe() }
    func lastError() -> String? { preview.lastError() }
    func cancel() { preview.cancel() }
    func close() { preview.close() }
}

final class FFmpegSeekPreviewGeneratorCreator: NSObject, NuvioSeekPreviewGeneratorCreator {
    override init() {
        super.init()
        MpvFFmpeg.logInfo = { InAppLogBridge.shared.info(tag: $0, message: $1) }
        MpvFFmpeg.logWarning = { InAppLogBridge.shared.warn(tag: $0, message: $1) }
    }

    func createGenerator(url: String, headers: [String: String]) -> (any NuvioSeekPreviewGenerator)? {
        FFmpegSeekPreviewGenerator(url: url, headers: headers)
    }
}
