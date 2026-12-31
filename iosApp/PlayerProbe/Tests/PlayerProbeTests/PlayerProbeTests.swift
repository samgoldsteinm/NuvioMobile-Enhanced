import Libavcodec
import Libmpv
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
        print("PROBE mpv FFmpeg: \(String(cString: av_version_info())) lavc \(avcodec_version() >> 16)")
        EngineLog.handler = { print("PROBE engine: \($0)") }
        try await playDolby()
        try await playMpv()
        try await playDolby()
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
