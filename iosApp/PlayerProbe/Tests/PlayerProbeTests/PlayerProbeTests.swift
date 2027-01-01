import Libmpv
import MpvMedia
import PlayerEngineKit
import XCTest

@MainActor
final class PlayerProbeTests: XCTestCase {
    private var video: URL {
        URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent()
            .appendingPathComponent("../../../../testFixtures/subtitles/video.mp4").standardizedFileURL
    }

    func testBothPlayersPlayWithTheirOwnFFmpeg() async throws {
        print("PROBE mpv FFmpeg: \(MpvFFmpeg.ffmpegVersion)")
        EngineLog.handler = { print("PROBE engine: \($0)") }
        try await playDolby()
        try await playMpv()
        try await playDolby()
    }

    func testHelpersReadVideoAndAudio() {
        let preview = FFmpegSeekPreview(url: video.absoluteString, headers: [:])
        let picture = preview.frameJpeg(positionMs: 3_000, maxWidth: 160)
        XCTAssertGreaterThan(picture?.count ?? 0, 100, preview.lastError() ?? "")
        print("PROBE picture: \(preview.describe() ?? "")")
        preview.close()
        XCTAssertTrue(MpvFFmpeg.hasAudioFilter("acompressor"))
        let result = AudioSyncSpotDecoder(url: video.path, headers: [:], audioLanguage: nil).read(
            spotsMs: [1_000], spotMs: 2_000, targetBytes: 1 << 20, maxBytes: 1 << 24, minSpotMs: 500,
            sink: AudioSyncSpotSink(isCancelled: { false }, onPcm: { _, _, _, _ in }, onSpotEnd: {})
        )
        print("PROBE audio: \(result)")
        XCTAssertEqual(result.sampled, 1, result.failure ?? "")
    }

    private func playDolby() async throws {
        let engine = try AetherEngine()
        _ = try await engine.load(url: video, startPosition: nil, options: LoadOptions())
        for _ in 0..<300 where engine.clock.currentTime < 1 {
            try await Task.sleep(nanoseconds: 50_000_000)
        }
        XCTAssertGreaterThan(engine.clock.currentTime, 0.9)
        engine.stop(resetDisplayCriteria: true, finalTeardown: true)
    }

    private func playMpv() async throws {
        let mpv = try XCTUnwrap(mpv_create())
        for (name, value) in [("vo", "null"), ("ao", "null"), ("terminal", "yes")] {
            XCTAssertGreaterThanOrEqual(mpv_set_option_string(mpv, name, value), 0, name)
        }
        XCTAssertGreaterThanOrEqual(mpv_initialize(mpv), 0)
        XCTAssertGreaterThanOrEqual(mpv_command_string(mpv, "loadfile \"\(video.path)\""), 0)
        var position = 0.0
        for _ in 0..<300 where position < 1 {
            try await Task.sleep(nanoseconds: 50_000_000)
            mpv_get_property(mpv, "time-pos", MPV_FORMAT_DOUBLE, &position)
        }
        XCTAssertGreaterThan(position, 0.9)
        mpv_terminate_destroy(mpv)
    }
}
