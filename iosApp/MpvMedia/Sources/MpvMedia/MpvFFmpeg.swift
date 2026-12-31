import Foundation
internal import Libavcodec
internal import Libavfilter
internal import Libavutil

public enum MpvFFmpeg {
    /// Where messages go; the app points these at its own log before the first use.
    nonisolated(unsafe) public static var logInfo: (_ tag: String, _ message: String) -> Void = { _, _ in }
    nonisolated(unsafe) public static var logWarning: (_ tag: String, _ message: String) -> Void = { _, _ in }

    public static func hasAudioFilter(_ name: String) -> Bool { avfilter_get_by_name(name) != nil }

    public static var ffmpegVersion: String {
        "\(String(cString: av_version_info())), libavcodec \(avcodec_version() >> 16)"
    }
}
