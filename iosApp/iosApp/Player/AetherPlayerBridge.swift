import AVFoundation
import AVKit
import AetherEngine
import Combine
import ComposeApp
import Foundation
import UIKit

let playerSceneDidActivateNotification = Notification.Name("NuvioPlayerSceneDidActivate")
// Consumed on the Kotlin side to keep the screen brightness scoped to the inline player.
let playerPictureInPictureDidStartNotification = Notification.Name("NuvioPlayerPictureInPictureDidStart")
let playerPictureInPictureDidStopNotification = Notification.Name("NuvioPlayerPictureInPictureDidStop")

// MARK: - Thread-safe bridge snapshot (read from Kotlin polling threads)

struct AetherBridgeTrack: Equatable {
    let index: Int
    let id: Int
    let title: String
    let lang: String
    let codec: String
    let selected: Bool
    let isExternal: Bool
}

struct AetherBridgeChapter: Equatable {
    let startSeconds: Double
    let title: String
}

struct AetherBridgeStateSnapshot {
    var isLoading: Bool = true
    var isOpening: Bool = true
    var isPlaying: Bool = false
    var isEnded: Bool = false
    var durationMs: Int64 = 0
    var positionMs: Int64 = 0
    var bufferedMs: Int64 = 0
    var playbackSpeed: Float = 1.0
    var volume: Float = 1.0
    var videoWidth: Int = 0
    var videoHeight: Int = 0
    var errorMessage: String = ""
    var mediaInfoJson: String = "{}"
    var networkSpeedBytesPerSecond: Int64 = -1
    var tracksGeneration: Int64 = 0
    var audioTracks: [AetherBridgeTrack] = []
    var subtitleTracks: [AetherBridgeTrack] = []
    var chapters: [AetherBridgeChapter] = []
    var properties: [String: String] = [:]
    var keepsPlaybackInBackground: Bool = false
    var isPictureInPictureSupported: Bool = false
}

// MARK: - Player Bridge Implementation (Kotlin NuvioPlayerBridge conformance)

final class AetherPlayerBridgeImpl: NSObject, NuvioPlayerBridge {

    private let stateLock = NSLock()
    private var snapshot = AetherBridgeStateSnapshot()

    private var playerVC: AetherPlayerViewController?
    private var hostVC: PlayerHostViewController?

    private var keyboardShortcutsEnabled = true
    private var keyboardShortcutHandler: ((String) -> Void)?
    private var systemControlHandler: PlayerSystemControlHandler?
    private var subtitleTextHandler: SubtitleTextHandler?

    private func updateSnapshot(_ mutate: (inout AetherBridgeStateSnapshot) -> Void) {
        stateLock.lock()
        mutate(&snapshot)
        stateLock.unlock()
    }

    private func readSnapshot<T>(_ read: (AetherBridgeStateSnapshot) -> T) -> T {
        stateLock.lock()
        defer { stateLock.unlock() }
        return read(snapshot)
    }

    private func runOnMain(_ block: @escaping @MainActor (AetherPlayerViewController) -> Void) {
        let perform: @MainActor () -> Void = { [weak self] in
            guard let self else { return }
            let vc = self.ensurePlayerViewControllerOnMain()
            block(vc)
        }
        if Thread.isMainThread {
            MainActor.assumeIsolated { perform() }
        } else {
            DispatchQueue.main.async {
                MainActor.assumeIsolated { perform() }
            }
        }
    }

    private func runOnMainIfCreated(_ block: @escaping @MainActor (AetherPlayerViewController) -> Void) {
        let perform: @MainActor () -> Void = { [weak self] in
            guard let vc = self?.playerVC else { return }
            block(vc)
        }
        if Thread.isMainThread {
            MainActor.assumeIsolated { perform() }
        } else {
            DispatchQueue.main.async {
                MainActor.assumeIsolated { perform() }
            }
        }
    }

    @MainActor
    private func ensurePlayerViewControllerOnMain() -> AetherPlayerViewController {
        if let playerVC { return playerVC }
        let vc = AetherPlayerViewController { [weak self] updated in
            self?.updateSnapshot { $0 = updated }
        }
        vc.setKeyboardShortcutsEnabled(keyboardShortcutsEnabled)
        vc.setKeyboardShortcutHandler(keyboardShortcutHandler)
        vc.systemControlHandler = systemControlHandler
        vc.subtitleTextHandler = subtitleTextHandler
        self.playerVC = vc
        return vc
    }

    // MARK: - View Controller

    func createPlayerViewController() -> UIViewController {
        let makeHost: @MainActor () -> UIViewController = {
            if let hostVC = self.hostVC { return hostVC }
            let host = PlayerHostViewController(player: self.ensurePlayerViewControllerOnMain())
            self.hostVC = host
            return host
        }
        if Thread.isMainThread {
            return MainActor.assumeIsolated { makeHost() }
        } else {
            return DispatchQueue.main.sync {
                MainActor.assumeIsolated { makeHost() }
            }
        }
    }

    // MARK: - Loading

    func loadFile(url: String) {
        runOnMain { vc in
            vc.loadFile(url, audioUrl: nil, requestHeaders: [:], subtitles: [], lavfOptions: nil)
        }
    }

    func setDemuxerLavfOptions(options: String) {
        runOnMain { vc in
            vc.demuxerLavfOptions = options
        }
    }

    func loadFileWithAudio(
        videoUrl: String,
        audioUrl: String?,
        headersJson: String?,
        subtitlesJson: String?,
        lavfOptions: String?
    ) {
        let headers = parseRequestHeaders(headersJson)
        let subtitles = parseSubtitles(subtitlesJson)
        let lavf = lavfOptions ?? ""
        runOnMain { vc in
            vc.loadFile(
                videoUrl,
                audioUrl: audioUrl,
                requestHeaders: headers,
                subtitles: subtitles,
                lavfOptions: lavf
            )
        }
    }

    // MARK: - Transport

    func play() {
        runOnMain { $0.playPlayback() }
    }

    func pause() {
        runOnMain { $0.pausePlayback() }
    }

    func seekTo(positionMs: Int64) {
        runOnMain { $0.seekToMs(positionMs) }
    }

    func seekBy(offsetMs: Int64) {
        runOnMain { $0.seekByMs(offsetMs) }
    }

    func retry() {
        runOnMain { $0.retryPlayback() }
    }

    func setPlaybackSpeed(speed: Float) {
        runOnMain { $0.setSpeed(speed) }
    }

    func getVolume() -> Float {
        readSnapshot { $0.volume }
    }

    func setVolume(volume: Float) {
        runOnMain { $0.setVolume(volume) }
    }

    func setMuted(muted: Bool) {
        runOnMain { $0.setMuted(muted) }
    }

    // MARK: - System Controls / PiP / Now Playing

    func setSystemControlHandler(handler: PlayerSystemControlHandler?) {
        systemControlHandler = handler
        runOnMainIfCreated { $0.systemControlHandler = handler }
    }

    func getKeepsPlaybackInBackground() -> Bool {
        readSnapshot { $0.keepsPlaybackInBackground }
    }

    func isPictureInPictureSupported() -> Bool {
        readSnapshot { $0.isPictureInPictureSupported }
    }

    func startPictureInPicture() {
        runOnMainIfCreated { $0.startPictureInPicture() }
    }

    func setVideoZoom(scale: Double) {
        runOnMain { $0.setVideoZoom(scale) }
    }

    func setExperimentalSinglePrimaryPictureInPictureEnabled(enabled: Bool) {
        // Handled natively by AetherEngine's PictureInPictureSession.
    }

    func updateNowPlayingMetadata(title: String, subtitle: String?, artworkUrl: String?) {
        runOnMain { vc in
            vc.updateNowPlayingMetadata(title: title, subtitle: subtitle, artworkUrl: artworkUrl)
        }
    }

    func clearNowPlayingInfo() {
        runOnMainIfCreated { $0.clearNowPlayingInfo() }
    }

    // MARK: - Video & Audio Output Configuration

    func configureVideoOutput(
        hardwareDecoder: String,
        targetColorspaceHint: Bool,
        toneMapping: String,
        hdrComputePeak: Bool,
        targetPrimaries: String,
        targetTransfer: String,
        extendedDynamicRange: Bool,
        deband: Bool,
        interpolation: Bool,
        brightness: Int32,
        contrast: Int32,
        saturation: Int32,
        gamma: Int32
    ) {
        let config = VideoOutputConfig(
            hardwareDecoder: hardwareDecoder,
            targetColorspaceHint: targetColorspaceHint,
            toneMapping: toneMapping,
            hdrComputePeak: hdrComputePeak,
            targetPrimaries: targetPrimaries,
            targetTransfer: targetTransfer,
            extendedDynamicRange: extendedDynamicRange,
            deband: deband,
            interpolation: interpolation,
            brightness: Int(brightness),
            contrast: Int(contrast),
            saturation: Int(saturation),
            gamma: Int(gamma)
        )
        runOnMain { vc in
            vc.configureVideoOutput(config)
        }
    }

    func configureAudioOutput(audioOutput: String) {
        // AetherEngine natively manages AVPlayer E-AC-3 Dolby Atmos / multichannel Spatial Audio output.
    }

    func setAnimeShaderPaths(paths: [String]) {
        runOnMain { vc in
            vc.setAnimeShaderPaths(paths)
        }
    }

    func setMotionInterpolation(enabled: Bool) {
        runOnMain { vc in
            vc.setMotionInterpolation(enabled)
        }
    }

    func setNightMode(enabled: Bool, filter: String, label: String) {
        runOnMain { vc in
            vc.setNightMode(enabled: enabled, filter: filter)
        }
    }

    func isNightModeSupported() -> Bool {
        true
    }

    func setEmbeddedPreviewMode(enabled: Bool) {
        runOnMain { $0.setEmbeddedPreviewMode(enabled) }
    }

    func setResizeMode(mode: Int32) {
        runOnMain { $0.setResize(Int(mode)) }
    }

    func syncVideoSurfaceLayout(width: Double, height: Double) {
        runOnMainIfCreated { $0.syncVideoSurfaceLayout(size: CGSize(width: width, height: height)) }
    }

    // MARK: - Tracks

    func getTracksGeneration() -> Int64 {
        readSnapshot { $0.tracksGeneration }
    }

    func getAudioTrackCount() -> Int32 {
        readSnapshot { Int32($0.audioTracks.count) }
    }

    func getAudioTrackIndex(at: Int32) -> Int32 {
        readSnapshot { snap in
            let i = Int(at)
            guard i >= 0, i < snap.audioTracks.count else { return 0 }
            return Int32(snap.audioTracks[i].index)
        }
    }

    func getAudioTrackId(at: Int32) -> String {
        readSnapshot { snap in
            let i = Int(at)
            guard i >= 0, i < snap.audioTracks.count else { return "0" }
            return "\(snap.audioTracks[i].id)"
        }
    }

    func getAudioTrackLabel(at: Int32) -> String {
        readSnapshot { snap in
            let i = Int(at)
            guard i >= 0, i < snap.audioTracks.count else { return "" }
            return snap.audioTracks[i].title
        }
    }

    func getAudioTrackLang(at: Int32) -> String {
        readSnapshot { snap in
            let i = Int(at)
            guard i >= 0, i < snap.audioTracks.count else { return "" }
            return snap.audioTracks[i].lang
        }
    }

    func isAudioTrackSelected(at: Int32) -> Bool {
        readSnapshot { snap in
            let i = Int(at)
            guard i >= 0, i < snap.audioTracks.count else { return false }
            return snap.audioTracks[i].selected
        }
    }

    func getSubtitleTrackCount() -> Int32 {
        readSnapshot { Int32($0.subtitleTracks.count) }
    }

    func getSubtitleTrackIndex(at: Int32) -> Int32 {
        readSnapshot { snap in
            let i = Int(at)
            guard i >= 0, i < snap.subtitleTracks.count else { return 0 }
            return Int32(snap.subtitleTracks[i].index)
        }
    }

    func getSubtitleTrackId(at: Int32) -> String {
        readSnapshot { snap in
            let i = Int(at)
            guard i >= 0, i < snap.subtitleTracks.count else { return "0" }
            return "\(snap.subtitleTracks[i].id)"
        }
    }

    func getSubtitleTrackLabel(at: Int32) -> String {
        readSnapshot { snap in
            let i = Int(at)
            guard i >= 0, i < snap.subtitleTracks.count else { return "" }
            return snap.subtitleTracks[i].title
        }
    }

    func getSubtitleTrackLang(at: Int32) -> String {
        readSnapshot { snap in
            let i = Int(at)
            guard i >= 0, i < snap.subtitleTracks.count else { return "" }
            return snap.subtitleTracks[i].lang
        }
    }

    func isSubtitleTrackSelected(at: Int32) -> Bool {
        readSnapshot { snap in
            let i = Int(at)
            guard i >= 0, i < snap.subtitleTracks.count else { return false }
            return snap.subtitleTracks[i].selected
        }
    }

    func getSubtitleTrackCodec(at: Int32) -> String {
        readSnapshot { snap in
            let i = Int(at)
            guard i >= 0, i < snap.subtitleTracks.count else { return "" }
            return snap.subtitleTracks[i].codec
        }
    }

    func selectAudioTrack(trackId: Int32) {
        runOnMain { $0.selectAudio(Int(trackId)) }
    }

    func applyAudioLanguagePreferences(languages: [String]) {
        runOnMain { $0.applyAudioLanguagePreferences(languages) }
    }

    func selectSubtitleTrack(trackId: Int32) {
        runOnMain { $0.selectSubtitle(Int(trackId)) }
    }

    func setSubtitleUrl(url: String) {
        runOnMain { $0.addSubtitleUrl(url) }
    }

    func replaceExternalSubtitle(replacedUrl: String, path: String) {
        runOnMain { $0.replaceExternalSubtitle(replacedUrl, path: path) }
    }

    func clearExternalSubtitle() {
        runOnMain { $0.removeExternalSubtitles() }
    }

    func clearExternalSubtitleAndSelect(trackId: Int32) {
        runOnMain { $0.removeExternalSubtitlesAndSelect(Int(trackId)) }
    }

    func setSubtitleDelayMs(delayMs: Int32) {
        runOnMain { $0.setSubtitleDelayMs(Int(delayMs)) }
    }

    func setSubtitleTextHandler(handler: SubtitleTextHandler?) {
        subtitleTextHandler = handler
        runOnMain { $0.subtitleTextHandler = handler }
    }

    func applySubtitleStyle(
        textColor: String,
        backgroundColor: String,
        outlineColor: String,
        outlineSize: Float,
        bold: Bool,
        fontSize: Float,
        subPos: Int32,
        stripSdh: Bool,
        styledOverlay: Bool,
        outlineBlur: Int32,
        customizeAss: Bool,
        assScale: Double
    ) {
        runOnMain { vc in
            vc.applySubtitleStyle(
                textColor: textColor,
                backgroundColor: backgroundColor,
                outlineColor: outlineColor,
                outlineSize: outlineSize,
                bold: bold,
                fontSize: fontSize,
                subPos: Int(subPos),
                stripSdh: stripSdh,
                styledOverlay: styledOverlay,
                outlineBlur: Int(outlineBlur),
                customizeAss: customizeAss,
                assScale: assScale
            )
        }
    }

    // MARK: - Polled Playback State

    func getIsLoading() -> Bool { readSnapshot { $0.isLoading } }
    func getIsOpening() -> Bool { readSnapshot { $0.isOpening } }
    func getIsPlaying() -> Bool { readSnapshot { $0.isPlaying } }
    func getIsEnded() -> Bool { readSnapshot { $0.isEnded } }
    func getDurationMs() -> Int64 { readSnapshot { $0.durationMs } }
    func getPositionMs() -> Int64 { readSnapshot { $0.positionMs } }
    func networkSpeedBytesPerSecond() -> Int64 { readSnapshot { $0.networkSpeedBytesPerSecond } }
    func getBufferedMs() -> Int64 { readSnapshot { $0.bufferedMs } }
    func getPlaybackSpeed() -> Float { readSnapshot { $0.playbackSpeed } }
    func getVideoWidth() -> Int32 { readSnapshot { Int32($0.videoWidth) } }
    func getVideoHeight() -> Int32 { readSnapshot { Int32($0.videoHeight) } }
    func getErrorMessage() -> String { readSnapshot { $0.errorMessage } }
    func getMediaInfoJson() -> String { readSnapshot { $0.mediaInfoJson } }

    func getProperty(name: String) -> String {
        readSnapshot { snap in
            if let value = snap.properties[name] {
                return value
            }
            if name == "chapter-list/count" {
                return "\(snap.chapters.count)"
            }
            if name.hasPrefix("chapter-list/") {
                let parts = name.split(separator: "/")
                if parts.count == 3, let idx = Int(parts[1]), idx >= 0, idx < snap.chapters.count {
                    if parts[2] == "time" {
                        return "\(snap.chapters[idx].startSeconds)"
                    }
                    if parts[2] == "title" {
                        return snap.chapters[idx].title
                    }
                }
            }
            return ""
        }
    }

    // MARK: - Keyboard Shortcuts

    func setKeyboardShortcutsEnabled(enabled: Bool) {
        keyboardShortcutsEnabled = enabled
        runOnMainIfCreated { $0.setKeyboardShortcutsEnabled(enabled) }
    }

    func setKeyboardShortcutHandler(handler: ((String) -> Void)?) {
        keyboardShortcutHandler = handler
        runOnMainIfCreated { $0.setKeyboardShortcutHandler(handler) }
    }

    // MARK: - Teardown

    func releaseForExit() {
        let perform: @MainActor () -> Void = { [weak self] in
            guard let self, let playerVC = self.playerVC else { return }
            guard !playerVC.isPictureInPictureActive() else { return }
            InAppLogBridge.shared.info(tag: "Aether/iOS", message: "Releasing the player before leaving it")
            playerVC.systemControlHandler = nil
            playerVC.destroyPlayer()
        }
        if Thread.isMainThread {
            MainActor.assumeIsolated { perform() }
        } else {
            DispatchQueue.main.async {
                MainActor.assumeIsolated { perform() }
            }
        }
    }

    func destroy() {
        let perform: @MainActor () -> Void = { [weak self] in
            guard let self else { return }
            self.playerVC?.systemControlHandler = nil
            self.playerVC?.destroyPlayer()
            self.hostVC?.detachPlayer()
            self.hostVC = nil
            self.playerVC = nil
        }
        if Thread.isMainThread {
            MainActor.assumeIsolated { perform() }
        } else {
            DispatchQueue.main.async {
                MainActor.assumeIsolated { perform() }
            }
        }
    }

    // MARK: - JSON Parsing Helpers

    private func parseSubtitles(_ json: String?) -> [AetherPluginSubtitle] {
        guard
            let json,
            let data = json.data(using: .utf8),
            let raw = try? JSONSerialization.jsonObject(with: data) as? [[String: Any]]
        else {
            return []
        }
        return raw.compactMap { dict in
            guard let url = dict["url"] as? String else { return nil }
            return AetherPluginSubtitle(
                url: url,
                language: dict["language"] as? String ?? "Unknown",
                name: dict["name"] as? String,
                headers: dict["headers"] as? [String: String]
            )
        }
    }

    private func parseRequestHeaders(_ headersJson: String?) -> [String: String] {
        guard
            let headersJson,
            !headersJson.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
            let data = headersJson.data(using: .utf8),
            let raw = try? JSONSerialization.jsonObject(with: data) as? [String: Any]
        else {
            return [:]
        }
        var headers: [String: String] = [:]
        headers.reserveCapacity(raw.count)
        for (key, value) in raw {
            if let stringValue = value as? String {
                headers[key] = stringValue
            }
        }
        return headers
    }
}

struct AetherPluginSubtitle {
    let url: String
    let language: String
    let name: String?
    let headers: [String: String]?
}

struct VideoOutputConfig: Equatable {
    let hardwareDecoder: String
    let targetColorspaceHint: Bool
    let toneMapping: String
    let hdrComputePeak: Bool
    let targetPrimaries: String
    let targetTransfer: String
    let extendedDynamicRange: Bool
    let deband: Bool
    let interpolation: Bool
    let brightness: Int
    let contrast: Int
    let saturation: Int
    let gamma: Int
}

private struct EffectiveVideoOptions: Equatable {
    let preferredDecodePath: DecodePath
    let matchContentEnabled: Bool
    let dolbyVisionHandling: DolbyVisionHandling
    let hdr10PlusHandling: HDR10PlusHandling
    let targetPeakNits: Double?
    let upscalesVideo: Bool
    let lineArt: LineArtSettings?
    let deinterlaceFieldRate: DeinterlaceFieldRate
    let deinterlaceDecomb: Bool
}

// MARK: - AetherEngine Player View Controller

@MainActor
final class AetherPlayerViewController: UIViewController {

    private let onSnapshotUpdate: (AetherBridgeStateSnapshot) -> Void

    private var engine: AetherEngine?
    private let playerView = AetherPlayerView()
    private let subtitleOverlay = AetherSubtitleOverlayView()
    private let pipSubtitleRenderer = AetherPiPSubtitleRenderer()
    private var pipSession: PictureInPictureSession?
    private lazy var nowPlayingController = PlayerNowPlayingController(owner: self)

    private var cancellables: Set<AnyCancellable> = []
    private var loadTask: Task<Void, Never>?
    private var seekTask: Task<Void, Never>?
    private var optionsReloadTask: Task<Void, Never>?
    private var volumeBoostTask: Task<Void, Never>?
    private var loadGeneration: UInt64 = 0

    private var isDestroyed = false
    private var isEmbeddedPreviewMode = false
    private var isParkedInPictureInPicture = false
    private var hasOpenedAnySource = false

    private var currentSourceUrl: String?
    private var currentAudioUrl: String?
    private var currentRequestHeaders: [String: String] = [:]
    private var currentSubtitles: [AetherPluginSubtitle] = []
    var demuxerLavfOptions: String = ""

    private var desiredPlaying: Bool = true
    private var currentSpeed: Float = 1.0
    private var savedUnmutedVolume: Float = 1.0
    private var isMutedState: Bool = false
    private var currentZoomScale: CGFloat = 1.0
    private var currentResizeMode: Int = 0
    private var preferredDecodePath: DecodePath = .automatic
    private var targetColorspaceHintEnabled: Bool = true
    private var toneMappingMode: String = "auto"
    private var extendedDynamicRangeEnabled: Bool = true
    private var animeLineArtSettings: LineArtSettings? = nil
    private var motionInterpolationEnabled: Bool = false
    private var lastAppliedVideoOptions: EffectiveVideoOptions? = nil
    private var didWarnUnsupportedVideoAdjustments = false
    private var preferredAudioLanguages: [String] = ["en", "de"]
    private let preferredSubtitleLanguages: [String] = ["en", "de"]
    private var nightModeEnabled: Bool = false
    private var nightModeFilter: String = ""
    private var currentAudioShaping: AudioShaping = AudioShaping()

    private var subtitleDelaySeconds: Double = 0.0
    private var currentSubtitleStyle = AetherSubtitleStyle()
    private var lastReportedSubtitleText: String = ""
    private var lastActivePlainSubtitleText: String = ""
    private var lastReportedAssOverride: String = "no"
    private var pendingExternalSubtitleUrl: String?
    private var addedExternalTracksByUrl: [String: Int] = [:]
    private var externalTrackIds: Set<Int> = []
    private var pendingSeekSeconds: Double?

    private var tracksGeneration: Int64 = 0
    private var lastSnapshot = AetherBridgeStateSnapshot()

    var systemControlHandler: PlayerSystemControlHandler?
    var subtitleTextHandler: SubtitleTextHandler?

    private var keyboardShortcutsEnabled = true
    private var keyboardShortcutHandler: ((String) -> Void)?

    private var isVisibleForImmersiveUI = false
    private var hasInstalledLogBridge = false

    init(onSnapshotUpdate: @escaping (AetherBridgeStateSnapshot) -> Void) {
        self.onSnapshotUpdate = onSnapshotUpdate
        super.init(nibName: nil, bundle: nil)
        setupEngine()
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    deinit {
        loadTask?.cancel()
        seekTask?.cancel()
        optionsReloadTask?.cancel()
        volumeBoostTask?.cancel()
    }

    // MARK: - View Lifecycle

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .black
        view.clipsToBounds = true

        playerView.frame = view.bounds
        playerView.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        view.addSubview(playerView)

        subtitleOverlay.frame = view.bounds
        subtitleOverlay.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        view.addSubview(subtitleOverlay)

        engine?.bind(view: playerView)
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        applyVideoContainerLayout()
    }

    override func viewWillAppear(_ animated: Bool) {
        super.viewWillAppear(animated)
        updateImmersiveVisibility(visible: !isEmbeddedPreviewMode)
    }

    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        updateImmersiveVisibility(visible: !isEmbeddedPreviewMode)
    }

    override func viewWillDisappear(_ animated: Bool) {
        super.viewWillDisappear(animated)
        if !isParkedInPictureInPicture {
            updateImmersiveVisibility(visible: false)
        }
    }

    override var prefersStatusBarHidden: Bool { !isEmbeddedPreviewMode }
    override var preferredStatusBarStyle: UIStatusBarStyle { .lightContent }
    override var prefersHomeIndicatorAutoHidden: Bool { !isEmbeddedPreviewMode }
    override var preferredScreenEdgesDeferringSystemGestures: UIRectEdge {
        isEmbeddedPreviewMode ? [] : .all
    }

    private func updateImmersiveVisibility(visible: Bool) {
        guard isVisibleForImmersiveUI != visible else { return }
        isVisibleForImmersiveUI = visible
        if visible {
            SystemUI.shared.playerDidBecomeVisible(self)
        } else {
            SystemUI.shared.playerDidBecomeHidden(self)
        }
        NotificationCenter.default.post(
            name: nuvioPlayerImmersiveSystemUIVisibilityDidChange,
            object: nil,
            userInfo: [nuvioPlayerImmersiveSystemUIVisibleKey: visible]
        )
    }

    func hostDidLeaveParent() {
        if !isParkedInPictureInPicture {
            updateImmersiveVisibility(visible: false)
        }
    }

    // MARK: - Engine Setup & Observations

    private func setupEngine() {
        if !hasInstalledLogBridge {
            hasInstalledLogBridge = true
            if EngineLog.handler == nil {
                EngineLog.handler = { line in
                    if line.contains("ERROR:") || line.contains("error") {
                        InAppLogBridge.shared.warn(tag: "Aether/iOS", message: line)
                    } else if line.contains("[FFmpeg]") || line.contains("[AetherEngine]") {
                        InAppLogBridge.shared.info(tag: "Aether/iOS", message: line)
                    }
                }
            }
        }

        do {
            let instance = try AetherEngine()
            // Bare AetherPlayerView (no AVPlayerViewController): let AetherEngine activate
            // AVAudioSession at play() so E-AC-3 Dolby Atmos / Spatial Audio negotiates cleanly.
            instance.nativeAudioSessionActivationEnabled = true
            instance.deactivatesAudioSessionOnStop = true
            instance.videoGravity = .resizeAspect
            let renderer = self.pipSubtitleRenderer
            instance.subtitleFrameOverlayProvider = { @Sendable ptsSeconds, frameSize, hasCachedOverlay in
                renderer.renderOverlay(
                    ptsSeconds: ptsSeconds,
                    frameSize: frameSize,
                    hasCachedOverlay: hasCachedOverlay
                )
            }
            self.engine = instance

            if PictureInPictureSession.isSupported {
                let session = PictureInPictureSession(engine: instance)
                session.canStartAutomaticallyFromInline = true
                session.onRestoreUserInterface = { [weak self] completion in
                    guard let self else {
                        completion(false)
                        return
                    }
                    if PlayerPictureInPictureParking.shared.restore(player: self, completion: completion) {
                        return
                    }
                    completion(true)
                }
                self.pipSession = session
                observePictureInPicture(session)
            }

            observeEngine(instance)
            publishSnapshot()
        } catch {
            let message = "Failed to initialize AetherEngine: \(error.localizedDescription)"
            InAppLogBridge.shared.error(tag: "Aether/iOS", message: message)
            lastSnapshot.errorMessage = message
            lastSnapshot.isLoading = false
            lastSnapshot.isOpening = false
            onSnapshotUpdate(lastSnapshot)
        }
    }

    private func observeEngine(_ engine: AetherEngine) {
        cancellables.removeAll()

        engine.$playbackPhase
            .receive(on: RunLoop.main)
            .sink { [weak self] _ in
                self?.publishSnapshot()
            }
            .store(in: &cancellables)

        engine.$state
            .receive(on: RunLoop.main)
            .sink { [weak self] _ in
                self?.publishSnapshot()
            }
            .store(in: &cancellables)

        engine.$errorInfo
            .receive(on: RunLoop.main)
            .sink { [weak self] _ in
                self?.publishSnapshot()
            }
            .store(in: &cancellables)

        engine.$duration
            .receive(on: RunLoop.main)
            .sink { [weak self] _ in
                self?.publishSnapshot()
            }
            .store(in: &cancellables)

        // Throttle playback clock to ~250 ms for Compose snapshot and Now Playing sync.
        engine.clock.$currentTime
            .throttle(for: .milliseconds(250), scheduler: RunLoop.main, latest: true)
            .sink { [weak self] _ in
                self?.publishSnapshot()
            }
            .store(in: &cancellables)

        engine.clock.$bufferedPosition
            .throttle(for: .milliseconds(250), scheduler: RunLoop.main, latest: true)
            .sink { [weak self] _ in
                self?.publishSnapshot()
            }
            .store(in: &cancellables)

        // Drive subtitle cue updates smoothly from sourceTime and subtitleCues.
        engine.clock.$sourceTime
            .receive(on: RunLoop.main)
            .sink { [weak self] _ in
                self?.refreshSubtitles()
            }
            .store(in: &cancellables)

        engine.$subtitleCues
            .receive(on: RunLoop.main)
            .sink { [weak self] _ in
                self?.syncPiPSubtitleRenderer(invalidate: true)
                self?.refreshSubtitles()
            }
            .store(in: &cancellables)

        Publishers.CombineLatest4(
            engine.$audioTracks,
            engine.$activeAudioTrackIndex,
            engine.$subtitleTracks,
            engine.$activeSubtitleTrackIndex
        )
        .receive(on: RunLoop.main)
        .sink { [weak self] _, _, _, _ in
            guard let self else { return }
            self.tracksGeneration &+= 1
            self.publishSnapshot()
        }
        .store(in: &cancellables)

        Publishers.CombineLatest4(
            engine.$sourceVideoWidth,
            engine.$sourceVideoHeight,
            engine.$videoFormat,
            engine.$sourceDVProfile
        )
        .receive(on: RunLoop.main)
        .sink { [weak self] _, _, _, _ in
            self?.refreshSubtitles()
            self?.publishSnapshot()
        }
        .store(in: &cancellables)

        Publishers.CombineLatest4(
            engine.$sourceVideoCodecName,
            engine.$activeVideoDecoder,
            engine.$activeAudioDecoder,
            engine.$mediaChapters
        )
        .receive(on: RunLoop.main)
        .sink { [weak self] _, _, _, _ in
            self?.publishSnapshot()
        }
        .store(in: &cancellables)

        engine.$discChapters
            .receive(on: RunLoop.main)
            .sink { [weak self] _ in
                self?.publishSnapshot()
            }
            .store(in: &cancellables)

        engine.diagnostics.$liveTelemetry
            .receive(on: RunLoop.main)
            .sink { [weak self] _ in
                self?.publishSnapshot()
            }
            .store(in: &cancellables)

        // Forward live source reset cleanly when playing live streams.
        engine.liveSourceReset
            .receive(on: RunLoop.main)
            .sink { [weak self] in
                guard let self, let engine = self.engine, !self.isDestroyed else { return }
                if !engine.retryLiveSourceRecovery() {
                    self.retryPlayback()
                }
            }
            .store(in: &cancellables)
    }

    private func observePictureInPicture(_ session: PictureInPictureSession) {
        session.events
            .receive(on: RunLoop.main)
            .sink { [weak self] event in
                guard let self else { return }
                switch event {
                case .willStart:
                    self.syncPiPSubtitleRenderer(invalidate: true)
                    SystemUI.shared.setPictureInPicturePlaceholder(self, visible: true)
                    self.publishSnapshot()
                case .didStart:
                    self.syncPiPSubtitleRenderer(invalidate: true)
                    NotificationCenter.default.post(name: playerPictureInPictureDidStartNotification, object: nil)
                    if !self.isEmbeddedPreviewMode {
                        PlayerPictureInPictureParking.shared.park(player: self)
                    }
                    self.publishSnapshot()
                case .willStop:
                    self.publishSnapshot()
                case .didStop:
                    SystemUI.shared.setPictureInPicturePlaceholder(self, visible: false)
                    NotificationCenter.default.post(name: playerPictureInPictureDidStopNotification, object: nil)
                    self.publishSnapshot()
                case .failedToStart(let reason):
                    SystemUI.shared.setPictureInPicturePlaceholder(self, visible: false)
                    InAppLogBridge.shared.warn(tag: "Aether/PiP", message: "PiP failed to start: \(reason)")
                    self.publishSnapshot()
                default:
                    break
                }
            }
            .store(in: &cancellables)
    }

    // MARK: - Loading

    func loadFile(
        _ urlString: String,
        audioUrl: String?,
        requestHeaders: [String: String],
        subtitles: [AetherPluginSubtitle],
        lavfOptions: String?
    ) {
        guard !isDestroyed, engine != nil else { return }

        currentSourceUrl = urlString
        currentAudioUrl = audioUrl
        currentRequestHeaders = requestHeaders
        currentSubtitles = subtitles
        if let lavfOptions {
            demuxerLavfOptions = lavfOptions
        }

        if let audioUrl, !audioUrl.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            InAppLogBridge.shared.warn(
                tag: "Aether/iOS",
                message: "Separate external audio URL requested, but AetherEngine does not support split external audio tracks; playing primary stream audio."
            )
        }

        guard let mediaURL = resolveURL(urlString) else {
            lastSnapshot.errorMessage = "Invalid media URL"
            lastSnapshot.isLoading = false
            lastSnapshot.isOpening = false
            onSnapshotUpdate(lastSnapshot)
            return
        }

        loadTask?.cancel()
        seekTask?.cancel()
        optionsReloadTask?.cancel()
        volumeBoostTask?.cancel()
        loadGeneration &+= 1
        let generation = loadGeneration

        hasOpenedAnySource = false
        addedExternalTracksByUrl.removeAll()
        externalTrackIds.removeAll()
        subtitleOverlay.clear()
        pipSubtitleRenderer.clear()
        engine?.invalidateSubtitleFrameOverlay()
        lastActivePlainSubtitleText = ""
        reportSubtitleTextIfChanged("")

        let initialSubtitles = buildInitialExternalSubtitles(subtitles, fallbackHeaders: requestHeaders)

        var options = LoadOptions()
        options.httpHeaders = requestHeaders
        options.preferredAudioLanguages = preferredAudioLanguages.isEmpty ? ["en", "de"] : preferredAudioLanguages
        options.preferredSubtitleLanguages = preferredSubtitleLanguages
        options.autoplay = desiredPlaying
        options.prepareNativeSubtitles = true
        applyVideoLoadOptions(&options)
        lastAppliedVideoOptions = currentVideoOptionsSnapshot()
        currentAudioShaping = buildCombinedAudioShaping()
        options.audioShaping = currentAudioShaping
        options.externalSubtitles = initialSubtitles.map(\.track)

        let effectiveLavf = demuxerLavfOptions
        if let decryption = parseClearKeyDecryption(from: effectiveLavf) {
            options.decryption = decryption
        }

        let startPosition = pendingSeekSeconds
        pendingSeekSeconds = nil

        lastSnapshot.isLoading = true
        lastSnapshot.isOpening = true
        lastSnapshot.isEnded = false
        lastSnapshot.errorMessage = ""
        onSnapshotUpdate(lastSnapshot)

        InAppLogBridge.shared.info(
            tag: "Aether/iOS",
            message: "Loading URL via AetherEngine (subtitles=\(options.externalSubtitles.count), audioLangs=\(options.preferredAudioLanguages.joined(separator: ",")), lineArt=\(animeLineArtSettings.map { "\($0.mode.rawValue)/\($0.size)" } ?? "off"), startPos=\(startPosition.map { String(format: "%.1fs", $0) } ?? "nil"))"
        )

        loadTask = Task { @MainActor [weak self] in
            guard let self, let engine = self.engine else { return }
            do {
                _ = try await engine.load(
                    url: mediaURL,
                    startPosition: startPosition,
                    options: options
                )
                guard !self.isDestroyed, self.loadGeneration == generation else { return }
                self.hasOpenedAnySource = true

                // Track engine-assigned IDs for initial external subtitles in registration order
                // and run Hebrew RTL punctuation fixes asynchronously.
                let engineExternalTracks = engine.subtitleTracks.filter(\.isExternal)
                for (entry, track) in zip(initialSubtitles, engineExternalTracks) {
                    self.addedExternalTracksByUrl[entry.raw.url] = track.id
                    self.externalTrackIds.insert(track.id)
                }
                for entry in initialSubtitles {
                    let subUrl = entry.raw.url
                    let subHeaders = entry.raw.headers ?? requestHeaders
                    MPVSubtitleRtlFix.prepare(url: subUrl, headers: subHeaders) { [weak self] localPath, _ in
                        guard let localPath else { return }
                        DispatchQueue.main.async {
                            MainActor.assumeIsolated {
                                guard let self, !self.isDestroyed, self.loadGeneration == generation else { return }
                                self.replaceExternalSubtitle(subUrl, path: localPath, preserveSelection: true)
                            }
                        }
                    }
                }

                if self.currentSpeed != 1.0 {
                    engine.setRate(self.currentSpeed)
                }
                if self.isMutedState {
                    engine.volume = 0.0
                } else {
                    engine.volume = min(max(self.savedUnmutedVolume, 0.0), 1.0)
                }
                engine.setAudioShaping(self.buildCombinedAudioShaping())

                if !self.desiredPlaying {
                    engine.pause()
                }

                if let queuedSeek = self.pendingSeekSeconds {
                    self.pendingSeekSeconds = nil
                    await engine.seek(to: max(0.0, queuedSeek))
                }

                if let pendingSubUrl = self.pendingExternalSubtitleUrl {
                    self.pendingExternalSubtitleUrl = nil
                    self.addSubtitleUrl(pendingSubUrl)
                }

                self.syncPiPSubtitleRenderer(invalidate: true)
                self.refreshSubtitles()
                self.publishSnapshot()
            } catch is CancellationError {
                // Expected when switching episodes/sources rapidly or tearing down.
            } catch {
                guard !self.isDestroyed, self.loadGeneration == generation else { return }
                let message = engine.errorInfo?.message ?? error.localizedDescription
                InAppLogBridge.shared.error(tag: "Aether/iOS", message: "AetherEngine load failed: \(message)")
                self.lastSnapshot.errorMessage = message
                self.lastSnapshot.isLoading = false
                self.lastSnapshot.isOpening = false
                self.onSnapshotUpdate(self.lastSnapshot)
            }
        }
    }

    private func buildInitialExternalSubtitles(
        _ subtitles: [AetherPluginSubtitle],
        fallbackHeaders: [String: String]
    ) -> [(raw: AetherPluginSubtitle, track: ExternalSubtitleTrack)] {
        subtitles.compactMap { sub in
            guard let url = resolveURL(sub.url) else { return nil }
            let lang = sub.language.trimmingCharacters(in: .whitespacesAndNewlines)
            let normalizedLang = (lang.isEmpty || lang.caseInsensitiveCompare("unknown") == .orderedSame) ? nil : lang
            let track = ExternalSubtitleTrack(
                url: url,
                name: sub.name,
                language: normalizedLang,
                httpHeaders: sub.headers ?? (fallbackHeaders.isEmpty ? nil : fallbackHeaders)
            )
            return (raw: sub, track: track)
        }
    }

    // MARK: - Transport Controls

    var isPlayerPlaying: Bool {
        lastSnapshot.isPlaying
    }

    func playPlayback() {
        desiredPlaying = true
        guard !isDestroyed, let engine else { return }
        if engine.state == .ended {
            retryPlayback()
            return
        }
        engine.play()
        publishSnapshot()
    }

    func pausePlayback() {
        desiredPlaying = false
        guard !isDestroyed, let engine else { return }
        engine.pause()
        publishSnapshot()
    }

    func togglePlayPause() {
        guard !isDestroyed, let engine else { return }
        engine.togglePlayPause()
        desiredPlaying = engine.state == .playing
        publishSnapshot()
    }

    func seekToMs(_ positionMs: Int64, exact: Bool = false) {
        let targetSeconds = max(0.0, Double(positionMs) / 1000.0)
        guard !isDestroyed, let engine else { return }
        if !hasOpenedAnySource || engine.state == .idle || engine.state == .loading {
            pendingSeekSeconds = targetSeconds
            return
        }
        seekTask?.cancel()
        seekTask = Task { @MainActor [weak self] in
            guard let self, !self.isDestroyed, let engine = self.engine else { return }
            if exact {
                await engine.seek(to: targetSeconds, exact: true)
            } else {
                await engine.seek(to: targetSeconds)
            }
            self.refreshSubtitles()
            self.publishSnapshot()
        }
    }

    func seekByMs(_ offsetMs: Int64, exact: Bool = false) {
        guard let engine else { return }
        let baseSeconds = pendingSeekSeconds ?? engine.clock.currentTime
        let targetSeconds = max(0.0, baseSeconds + Double(offsetMs) / 1000.0)
        seekToMs(Int64((targetSeconds * 1000.0).rounded()), exact: exact)
    }

    func retryPlayback() {
        guard let url = currentSourceUrl else { return }
        let resumeSec = engine?.clock.currentTime ?? 0
        if resumeSec > 1.0 && (engine?.state != .ended) {
            pendingSeekSeconds = resumeSec
        }
        loadFile(
            url,
            audioUrl: currentAudioUrl,
            requestHeaders: currentRequestHeaders,
            subtitles: currentSubtitles,
            lavfOptions: demuxerLavfOptions
        )
    }

    func setSpeed(_ speed: Float) {
        let clamped = max(0.25, min(3.0, speed))
        currentSpeed = clamped
        engine?.setRate(clamped)
        publishSnapshot()
    }

    func setVolume(_ volume: Float) {
        let clamped = max(0.0, min(2.0, volume))
        savedUnmutedVolume = clamped
        isMutedState = clamped <= 0.001
        engine?.volume = min(clamped, 1.0)
        scheduleVolumeBoostShaping()
        publishSnapshot()
    }

    func setMuted(_ muted: Bool) {
        isMutedState = muted
        let unmuted = max(0.05, savedUnmutedVolume)
        engine?.volume = muted ? 0.0 : min(unmuted, 1.0)
        volumeBoostTask?.cancel()
        volumeBoostTask = nil
        applyCombinedAudioShaping()
        publishSnapshot()
    }

    // MARK: - System Controls (Now Playing & PiP)

    func requestSystemPlaying(_ playing: Bool) {
        if let handler = systemControlHandler, handler.handleSetPlaying(playing: playing) {
            return
        }
        if playing {
            playPlayback()
        } else {
            pausePlayback()
        }
    }

    func requestSystemSeekTo(_ positionMs: Int64) {
        if let handler = systemControlHandler, handler.handleSeekTo(positionMs: positionMs) {
            return
        }
        seekToMs(positionMs, exact: true)
    }

    func requestSystemSeekBy(_ offsetMs: Int64, exact: Bool) {
        if let handler = systemControlHandler, handler.handleSeekBy(offsetMs: offsetMs) {
            return
        }
        seekByMs(offsetMs, exact: exact)
    }

    func updateNowPlayingMetadata(title: String, subtitle: String?, artworkUrl: String?) {
        nowPlayingController.updateMetadata(title: title, subtitle: subtitle, artworkUrl: artworkUrl)
        syncNowPlaying(force: true)
    }

    func clearNowPlayingInfo() {
        nowPlayingController.clear()
    }

    private func syncNowPlaying(force: Bool = false) {
        guard !isEmbeddedPreviewMode else { return }
        nowPlayingController.syncPlayback(
            positionMs: lastSnapshot.positionMs,
            durationMs: lastSnapshot.durationMs,
            isPlaying: lastSnapshot.isPlaying,
            playbackSpeed: lastSnapshot.playbackSpeed,
            force: force
        )
    }

    // MARK: - Picture in Picture

    func isPictureInPictureSupported() -> Bool {
        PictureInPictureSession.isSupported && pipSession != nil
    }

    func isPictureInPictureActive() -> Bool {
        pipSession?.isActive ?? false
    }

    func startPictureInPicture() {
        pipSession?.start()
    }

    func setParkedInPictureInPicture(_ parked: Bool) {
        isParkedInPictureInPicture = parked
        publishSnapshot()
    }

    func endPictureInPictureSession() {
        pipSession?.stop()
    }

    // MARK: - Video Layout / Resize / Zoom / Output

    func configureVideoOutput(_ config: VideoOutputConfig) {
        let lowerHw = config.hardwareDecoder.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        preferredDecodePath = (lowerHw == "no" || lowerHw == "sw" || lowerHw == "software") ? .software : .automatic
        targetColorspaceHintEnabled = config.targetColorspaceHint
        toneMappingMode = config.toneMapping.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        extendedDynamicRangeEnabled = config.extendedDynamicRange
        motionInterpolationEnabled = config.interpolation

        if !didWarnUnsupportedVideoAdjustments &&
            (config.deband || config.brightness != 0 || config.contrast != 0 || config.saturation != 0 || config.gamma != 0) {
            didWarnUnsupportedVideoAdjustments = true
            InAppLogBridge.shared.warn(
                tag: "Aether/iOS",
                message: "AetherEngine does not expose mpv deband or brightness/contrast/saturation/gamma filters; ignoring those adjustments."
            )
        }

        if hasOpenedAnySource && currentVideoOptionsSnapshot() != lastAppliedVideoOptions {
            scheduleVideoOptionsReload()
        }
    }

    func setAnimeShaderPaths(_ paths: [String]) {
        let next = Self.mapAnimeLineArt(paths: paths)
        let previous = animeLineArtSettings
        guard next != previous else { return }
        animeLineArtSettings = next

        guard hasOpenedAnySource, let engine else { return }
        if let next, previous != nil, engine.setLineArt(next) {
            lastAppliedVideoOptions = currentVideoOptionsSnapshot()
            InAppLogBridge.shared.info(
                tag: "Aether/iOS",
                message: "Switched Anime4K line-art live to \(next.mode.rawValue)/\(next.size)"
            )
            return
        }
        scheduleVideoOptionsReload()
    }

    func setMotionInterpolation(_ enabled: Bool) {
        guard motionInterpolationEnabled != enabled else { return }
        motionInterpolationEnabled = enabled
        if hasOpenedAnySource && currentVideoOptionsSnapshot() != lastAppliedVideoOptions {
            scheduleVideoOptionsReload()
        }
    }

    private static func mapAnimeLineArt(paths: [String]) -> LineArtSettings? {
        guard !paths.isEmpty else { return nil }
        let names = paths.map { URL(fileURLWithPath: $0).lastPathComponent }
        let hasRestoreM = names.contains { $0.contains("Restore_CNN_M") }
        let hasRestoreS = names.contains { $0.contains("Restore_CNN_S") }
        let hasSharpen = names.contains { $0.contains("Nuvio_Line_Sharpen") }
        if hasRestoreM && (hasSharpen || hasRestoreS) {
            return LineArtSettings(mode: .restore, size: .large)
        }
        if hasRestoreM {
            return LineArtSettings(mode: .restoreSoft, size: .medium)
        }
        return LineArtSettings(mode: .restore, size: .small)
    }

    private func currentVideoOptionsSnapshot() -> EffectiveVideoOptions {
        let targetPeakNits: Double?
        let dvHandling: DolbyVisionHandling
        let hdr10PlusHandling: HDR10PlusHandling
        if !extendedDynamicRangeEnabled {
            dvHandling = .baseLayerOnly
            hdr10PlusHandling = .strip
            targetPeakNits = 100.0
        } else if !toneMappingMode.isEmpty && toneMappingMode != "auto" {
            dvHandling = .automatic
            hdr10PlusHandling = .keep
            targetPeakNits = 600.0
        } else {
            dvHandling = .automatic
            hdr10PlusHandling = .keep
            targetPeakNits = nil
        }

        return EffectiveVideoOptions(
            preferredDecodePath: preferredDecodePath,
            matchContentEnabled: extendedDynamicRangeEnabled && targetColorspaceHintEnabled,
            dolbyVisionHandling: dvHandling,
            hdr10PlusHandling: hdr10PlusHandling,
            targetPeakNits: targetPeakNits,
            upscalesVideo: animeLineArtSettings != nil,
            lineArt: animeLineArtSettings,
            deinterlaceFieldRate: motionInterpolationEnabled ? .field : .frame,
            deinterlaceDecomb: motionInterpolationEnabled
        )
    }

    private func applyVideoLoadOptions(_ options: inout LoadOptions) {
        let effective = currentVideoOptionsSnapshot()
        options.preferredDecodePath = effective.preferredDecodePath
        options.matchContentEnabled = effective.matchContentEnabled
        options.dolbyVisionHandling = effective.dolbyVisionHandling
        options.hdr10PlusHandling = effective.hdr10PlusHandling
        options.videoProcessing = effective.targetPeakNits.map { VideoProcessingOptions(targetPeakNits: $0) }
        if let lineArt = effective.lineArt {
            options.upscalesLowResolutionVideo = true
            options.upscalesFullHDVideo = true
            options.upscaleScaler = .lineArt
            options.lineArt = lineArt
        } else {
            options.upscalesLowResolutionVideo = false
            options.upscalesFullHDVideo = false
            options.upscaleScaler = .automatic
        }
        options.deinterlaceMode = .auto
        options.deinterlaceFieldRate = effective.deinterlaceFieldRate
        options.deinterlaceDecomb = effective.deinterlaceDecomb
    }

    private func scheduleVideoOptionsReload() {
        guard hasOpenedAnySource, !isDestroyed, let engine else { return }
        let targetSnapshot = currentVideoOptionsSnapshot()
        let generation = loadGeneration
        optionsReloadTask?.cancel()
        optionsReloadTask = Task { @MainActor [weak self] in
            guard let self, !self.isDestroyed, self.loadGeneration == generation else { return }
            do {
                _ = try await engine.reloadAtCurrentPosition(applying: { proposed in
                    self.applyVideoLoadOptions(&proposed)
                })
                guard !self.isDestroyed, self.loadGeneration == generation else { return }
                self.lastAppliedVideoOptions = targetSnapshot
                self.syncPiPSubtitleRenderer(invalidate: true)
                self.refreshSubtitles()
                self.publishSnapshot()
            } catch is CancellationError {
                // Superseded by another option change or teardown.
            } catch {
                guard !self.isDestroyed, self.loadGeneration == generation else { return }
                InAppLogBridge.shared.warn(
                    tag: "Aether/iOS",
                    message: "In-place reload for video options failed (\(error.localizedDescription)); reloading stream."
                )
                self.retryPlayback()
            }
        }
    }

    func setNightMode(enabled: Bool, filter: String) {
        nightModeEnabled = enabled
        nightModeFilter = filter
        volumeBoostTask?.cancel()
        volumeBoostTask = nil
        applyCombinedAudioShaping()
    }

    private func buildCombinedAudioShaping() -> AudioShaping {
        let effectiveVolume = isMutedState ? 0.0 : savedUnmutedVolume
        let boostDB: Double = effectiveVolume > 1.01
            ? min(12.0, 20.0 * log10(Double(effectiveVolume)))
            : 0.0

        if nightModeEnabled {
            let threshold: Double
            let ratio: Double
            let baseMakeup: Double
            if nightModeFilter.contains("makeup=2.0") {
                threshold = -24; ratio = 3; baseMakeup = 6
            } else if nightModeFilter.contains("makeup=5.62") {
                threshold = -34; ratio = 6; baseMakeup = 15
            } else {
                threshold = -30; ratio = 4; baseMakeup = 10
            }
            return AudioShaping(
                compressor: .init(
                    thresholdDB: threshold,
                    ratio: ratio,
                    makeupGainDB: min(24.0, baseMakeup + boostDB),
                    attackMilliseconds: 5,
                    releaseMilliseconds: 250,
                    kneeDB: 6
                )
            )
        } else if boostDB > 0.05 {
            return AudioShaping(
                compressor: .init(
                    thresholdDB: -1,
                    ratio: 2,
                    makeupGainDB: boostDB,
                    attackMilliseconds: 5,
                    releaseMilliseconds: 200,
                    kneeDB: 6
                )
            )
        } else {
            // Keep shaping completely inactive so E-AC-3 Dolby Atmos bitstream passthrough is preserved.
            return AudioShaping()
        }
    }

    private func applyCombinedAudioShaping() {
        let shaping = buildCombinedAudioShaping()
        guard shaping != currentAudioShaping else { return }
        currentAudioShaping = shaping
        engine?.setAudioShaping(shaping)
    }

    private func scheduleVolumeBoostShaping() {
        let next = buildCombinedAudioShaping()
        guard next != currentAudioShaping else {
            volumeBoostTask?.cancel()
            volumeBoostTask = nil
            return
        }
        volumeBoostTask?.cancel()
        volumeBoostTask = Task { @MainActor [weak self] in
            try? await Task.sleep(nanoseconds: 200_000_000)
            guard let self, !Task.isCancelled, !self.isDestroyed else { return }
            self.applyCombinedAudioShaping()
        }
    }

    func setEmbeddedPreviewMode(_ enabled: Bool) {
        isEmbeddedPreviewMode = enabled
        updateImmersiveVisibility(visible: !enabled && viewIfLoaded?.window != nil)
    }

    func setResize(_ mode: Int) {
        currentResizeMode = mode
        switch mode {
        case 1:
            engine?.videoGravity = .resize
        case 2:
            engine?.videoGravity = .resizeAspectFill
        default:
            engine?.videoGravity = .resizeAspect
        }
        refreshSubtitles()
    }

    func setVideoZoom(_ scale: Double) {
        let clamped = CGFloat(max(1.0, min(3.0, scale)))
        guard abs(clamped - currentZoomScale) > 0.001 else { return }
        currentZoomScale = clamped
        playerView.transform = clamped > 1.001
            ? CGAffineTransform(scaleX: clamped, y: clamped)
            : .identity
    }

    func syncVideoSurfaceLayout(size: CGSize) {
        guard size.width > 1, size.height > 1 else { return }
        applyVideoContainerLayout()
    }

    private func applyVideoContainerLayout() {
        guard isViewLoaded else { return }
        if currentZoomScale <= 1.001 {
            playerView.frame = view.bounds
        } else {
            playerView.transform = .identity
            playerView.frame = view.bounds
            playerView.transform = CGAffineTransform(scaleX: currentZoomScale, y: currentZoomScale)
        }
        subtitleOverlay.frame = view.bounds
    }

    // MARK: - Tracks & Subtitles

    func applyAudioLanguagePreferences(_ languages: [String]) {
        let cleaned = languages
            .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
            .filter { !$0.isEmpty }
        preferredAudioLanguages = cleaned.isEmpty ? ["en", "de"] : cleaned

        guard hasOpenedAnySource, let engine, !engine.audioTracks.isEmpty else { return }
        if let matched = matchPreferredAudioTrack(in: engine.audioTracks, preferred: preferredAudioLanguages),
           matched.id != engine.activeAudioTrackIndex {
            selectAudio(matched.id)
        }
    }

    private func matchPreferredAudioTrack(in tracks: [TrackInfo], preferred: [String]) -> TrackInfo? {
        for rawLang in preferred {
            guard let target = canonicalLanguageCode(rawLang) else { continue }
            if let primary = tracks.first(where: {
                canonicalLanguageCode($0.language) == target && !$0.isCommentary && !$0.isVisualImpaired
            }) {
                return primary
            }
            if let any = tracks.first(where: { canonicalLanguageCode($0.language) == target }) {
                return any
            }
        }
        return nil
    }

    private func canonicalLanguageCode(_ raw: String?) -> String? {
        guard let value = raw?.trimmingCharacters(in: .whitespacesAndNewlines).lowercased(),
              !value.isEmpty,
              !["und", "mul", "zxx", "mis", "unknown"].contains(value) else {
            return nil
        }
        let primary = value.split(whereSeparator: { $0 == "-" || $0 == "_" }).first.map(String.init) ?? value
        switch primary {
        case "en", "eng": return "en"
        case "de", "deu", "ger": return "de"
        case "es", "spa": return "es"
        case "fr", "fra", "fre": return "fr"
        case "ja", "jpn": return "ja"
        case "ko", "kor": return "ko"
        case "zh", "zho", "chi": return "zh"
        case "it", "ita": return "it"
        case "pt", "por": return "pt"
        case "ru", "rus": return "ru"
        case "ar", "ara": return "ar"
        case "hi", "hin": return "hi"
        case "tr", "tur": return "tr"
        case "pl", "pol": return "pl"
        case "nl", "nld", "dut": return "nl"
        case "he", "heb", "iw": return "he"
        case "uk", "ukr": return "uk"
        case "sv", "swe": return "sv"
        case "da", "dan": return "da"
        case "no", "nor", "nb", "nn": return "no"
        case "fi", "fin": return "fi"
        case "cs", "ces", "cze": return "cs"
        case "el", "ell", "gre": return "el"
        case "th", "tha": return "th"
        case "vi", "vie": return "vi"
        case "id", "ind", "in": return "id"
        default: return primary
        }
    }

    func selectAudio(_ trackId: Int) {
        guard let engine else { return }
        engine.selectAudioTrack(index: trackId)
        tracksGeneration &+= 1
        publishSnapshot()
    }

    func selectSubtitle(_ trackId: Int) {
        guard let engine else { return }
        if trackId < 0 {
            engine.clearSubtitle()
            subtitleOverlay.clear()
            pipSubtitleRenderer.clear()
            engine.invalidateSubtitleFrameOverlay()
            lastActivePlainSubtitleText = ""
            reportSubtitleTextIfChanged("")
        } else {
            engine.selectSubtitleTrack(index: trackId)
        }
        tracksGeneration &+= 1
        syncPiPSubtitleRenderer(invalidate: true)
        refreshSubtitles()
        publishSnapshot()
    }

    func addSubtitleUrl(_ urlString: String) {
        guard let engine else { return }
        if !hasOpenedAnySource || engine.state == .idle || engine.state == .loading {
            pendingExternalSubtitleUrl = urlString
            return
        }
        guard let url = resolveURL(urlString) else { return }

        if let existingId = addedExternalTracksByUrl[urlString] {
            engine.selectSubtitleTrack(index: existingId)
            tracksGeneration &+= 1
            syncPiPSubtitleRenderer(invalidate: true)
            refreshSubtitles()
            publishSnapshot()
            return
        }

        let title = MPVSubtitleRtlFix.displayName(for: urlString)
        let extTrack = ExternalSubtitleTrack(
            url: url,
            name: title.isEmpty ? nil : title,
            language: nil,
            httpHeaders: currentRequestHeaders.isEmpty ? nil : currentRequestHeaders
        )
        let added = engine.addExternalSubtitleTrack(extTrack)
        addedExternalTracksByUrl[urlString] = added.id
        externalTrackIds.insert(added.id)
        engine.selectSubtitleTrack(index: added.id)
        tracksGeneration &+= 1
        syncPiPSubtitleRenderer(invalidate: true)
        refreshSubtitles()
        publishSnapshot()

        // Run Hebrew RTL punctuation fix asynchronously for remote SRT/VTT files.
        let generation = loadGeneration
        MPVSubtitleRtlFix.prepare(url: urlString, headers: currentRequestHeaders) { [weak self] localPath, _ in
            guard let localPath else { return }
            DispatchQueue.main.async {
                MainActor.assumeIsolated {
                    guard let self, !self.isDestroyed, self.loadGeneration == generation else { return }
                    self.replaceExternalSubtitle(urlString, path: localPath, preserveSelection: true)
                }
            }
        }
    }

    func replaceExternalSubtitle(_ replacedUrl: String, path: String, preserveSelection: Bool = false) {
        guard let engine, !isDestroyed else { return }
        let fileURL = URL(fileURLWithPath: path)
        var preservedName: String? = MPVSubtitleRtlFix.displayName(for: replacedUrl)
        var preservedLang: String? = nil
        var wasSelected = !preserveSelection

        if let oldId = addedExternalTracksByUrl[replacedUrl] {
            if engine.activeSubtitleTrackIndex == oldId {
                wasSelected = true
            }
            if let existing = engine.subtitleTracks.first(where: { $0.id == oldId }) {
                preservedName = existing.name
                preservedLang = existing.language
            }
            engine.removeExternalSubtitleTrack(id: oldId)
            externalTrackIds.remove(oldId)
            addedExternalTracksByUrl.removeValue(forKey: replacedUrl)
        }

        let replacement = ExternalSubtitleTrack(
            url: fileURL,
            name: preservedName,
            language: preservedLang
        )
        let added = engine.addExternalSubtitleTrack(replacement)
        addedExternalTracksByUrl[replacedUrl] = added.id
        externalTrackIds.insert(added.id)
        if wasSelected {
            engine.selectSubtitleTrack(index: added.id)
        }
        tracksGeneration &+= 1
        syncPiPSubtitleRenderer(invalidate: true)
        refreshSubtitles()
        publishSnapshot()
    }

    func removeExternalSubtitles() {
        guard let engine else { return }
        pendingExternalSubtitleUrl = nil
        for id in externalTrackIds {
            engine.removeExternalSubtitleTrack(id: id)
        }
        externalTrackIds.removeAll()
        addedExternalTracksByUrl.removeAll()
        engine.clearSubtitle()
        subtitleOverlay.clear()
        pipSubtitleRenderer.clear()
        engine.invalidateSubtitleFrameOverlay()
        lastActivePlainSubtitleText = ""
        reportSubtitleTextIfChanged("")
        tracksGeneration &+= 1
        publishSnapshot()
    }

    func removeExternalSubtitlesAndSelect(_ trackId: Int) {
        removeExternalSubtitles()
        if trackId >= 0 {
            selectSubtitle(trackId)
        }
    }

    func setSubtitleDelayMs(_ delayMs: Int) {
        let seconds = Double(delayMs) / 1000.0
        subtitleDelaySeconds = seconds
        engine?.maximumSubtitleOffsetSeconds = max(15.0, abs(seconds) + 5.0)
        engine?.setSoftwareSubtitleDelay(seconds)
        syncPiPSubtitleRenderer(invalidate: true)
        refreshSubtitles()
        publishSnapshot()
    }

    func applySubtitleStyle(
        textColor: String,
        backgroundColor: String,
        outlineColor: String,
        outlineSize: Float,
        bold: Bool,
        fontSize: Float,
        subPos: Int,
        stripSdh: Bool,
        styledOverlay: Bool,
        outlineBlur: Int,
        customizeAss: Bool,
        assScale: Double
    ) {
        let style = AetherSubtitleStyle(
            textColor: AetherSubtitleStyle.parseColor(textColor, fallback: .white),
            backgroundColor: AetherSubtitleStyle.parseColor(backgroundColor, fallback: .clear),
            outlineColor: AetherSubtitleStyle.parseColor(outlineColor, fallback: .black),
            outlineSize: CGFloat(max(0, outlineSize)),
            bold: bold,
            fontSize: CGFloat(max(18, fontSize)),
            subPos: subPos,
            stripSdh: stripSdh,
            styledOverlay: styledOverlay,
            outlineBlur: max(0, outlineBlur),
            customizeAss: customizeAss,
            assScale: assScale,
            isAssTrack: false
        )
        currentSubtitleStyle = style
        syncPiPSubtitleRenderer(invalidate: true)
        refreshSubtitles()
        publishSnapshot()
    }

    private func effectiveSubtitleStyle(for engine: AetherEngine) -> (style: AetherSubtitleStyle, assOverride: String) {
        let selectedCodec = engine.subtitleTracks.first(where: { $0.id == engine.activeSubtitleTrackIndex })?.codec ?? ""
        let assOverride = SubtitleRendering.shared.assOverride(
            codec: selectedCodec,
            customizeAss: currentSubtitleStyle.customizeAss,
            assScale: currentSubtitleStyle.assScale
        )
        let styled = currentSubtitleStyle.styledOverlay
            && SubtitleRendering.shared.supportsTextOverlay(codec: selectedCodec)
        let isAss = selectedCodec.caseInsensitiveCompare("ass") == .orderedSame
            || selectedCodec.caseInsensitiveCompare("ssa") == .orderedSame
        var effective = currentSubtitleStyle
        effective.styledOverlay = styled
        effective.isAssTrack = isAss
        return (effective, assOverride)
    }

    private func syncPiPSubtitleRenderer(invalidate: Bool) {
        guard let engine else { return }
        let (effective, _) = effectiveSubtitleStyle(for: engine)
        pipSubtitleRenderer.updateState(
            cues: engine.subtitleCues,
            style: effective,
            delaySeconds: subtitleDelaySeconds
        )
        if invalidate {
            engine.invalidateSubtitleFrameOverlay()
        }
    }

    private func refreshSubtitles() {
        guard let engine else { return }
        let (effective, assOverride) = effectiveSubtitleStyle(for: engine)
        lastReportedAssOverride = assOverride
        subtitleOverlay.applyStyle(effective)
        let videoSize = CGSize(
            width: CGFloat(max(0, engine.sourceVideoWidth)),
            height: CGFloat(max(0, engine.sourceVideoHeight))
        )
        let update = subtitleOverlay.update(
            cues: engine.subtitleCues,
            currentTime: engine.clock.sourceTime,
            delaySeconds: subtitleDelaySeconds,
            videoSize: videoSize,
            videoGravity: engine.videoGravity
        )
        lastActivePlainSubtitleText = update.plainText
        reportSubtitleTextIfChanged(effective.styledOverlay ? update.assText : "")
    }

    private func reportSubtitleTextIfChanged(_ text: String) {
        guard text != lastReportedSubtitleText else { return }
        lastReportedSubtitleText = text
        subtitleTextHandler?.onTextChanged(text: text)
    }

    // MARK: - Snapshot Publishing

    private func publishSnapshot() {
        guard let engine else { return }

        let phase = engine.playbackPhase
        let isLoading: Bool
        let isPlaying: Bool
        let isEnded: Bool
        switch phase {
        case .loading, .rebuffering, .stalled, .seeking:
            isLoading = true
            isPlaying = false
            isEnded = false
        case .playing:
            isLoading = false
            isPlaying = true
            isEnded = false
        case .paused:
            isLoading = false
            isPlaying = false
            isEnded = false
        case .ended:
            isLoading = false
            isPlaying = false
            isEnded = true
        case .idle:
            isLoading = !hasOpenedAnySource && currentSourceUrl != nil
            isPlaying = false
            isEnded = false
        case .error:
            isLoading = false
            isPlaying = false
            isEnded = false
        }

        let errorText: String
        if case .error(let msg) = engine.state {
            errorText = engine.errorInfo?.message ?? msg
        } else if !lastSnapshot.errorMessage.isEmpty && !hasOpenedAnySource && engine.state == .idle {
            errorText = lastSnapshot.errorMessage
        } else {
            errorText = ""
        }

        let durationMs = engine.duration.isFinite && engine.duration > 0
            ? Int64((engine.duration * 1000.0).rounded())
            : 0
        let positionMs = engine.clock.currentTime.isFinite && engine.clock.currentTime > 0
            ? Int64((engine.clock.currentTime * 1000.0).rounded())
            : 0
        let bufferedMs = engine.clock.bufferedPosition.isFinite && engine.clock.bufferedPosition > 0
            ? Int64((engine.clock.bufferedPosition * 1000.0).rounded())
            : 0

        let speedBytesPerSec: Int64
        if let mbps = engine.liveTelemetry?.networkThroughputMbps, mbps.isFinite, mbps >= 0 {
            speedBytesPerSec = Int64((mbps * 1_000_000.0 / 8.0).rounded())
        } else {
            speedBytesPerSec = -1
        }

        let activeAudioId = engine.activeAudioTrackIndex
        let audioTracks = engine.audioTracks.enumerated().map { idx, track in
            AetherBridgeTrack(
                index: idx,
                id: track.id,
                title: formattedAudioLabel(track),
                lang: track.language ?? "",
                codec: track.codec,
                selected: activeAudioId == track.id,
                isExternal: track.isExternal
            )
        }

        let activeSubId = engine.activeSubtitleTrackIndex
        let subtitleTracks = engine.subtitleTracks.enumerated().map { idx, track in
            AetherBridgeTrack(
                index: idx,
                id: track.id,
                title: track.name,
                lang: track.language ?? "",
                codec: track.codec,
                selected: activeSubId == track.id,
                isExternal: track.isExternal
            )
        }

        let rawChapters = !engine.mediaChapters.isEmpty ? engine.mediaChapters : engine.discChapters
        let chapters = rawChapters.map { chapter in
            AetherBridgeChapter(startSeconds: chapter.startSeconds, title: chapter.name)
        }

        let selectedAudio = engine.audioTracks.first(where: { $0.id == activeAudioId })
        let selectedSub = engine.subtitleTracks.first(where: { $0.id == activeSubId })

        let mediaInfoJson = buildMediaInfoJson(engine: engine, selectedAudio: selectedAudio)
        let properties = buildPropertiesMap(
            engine: engine,
            selectedAudio: selectedAudio,
            selectedSub: selectedSub
        )

        let isOpening = !hasOpenedAnySource && (engine.state == .loading || engine.state == .idle)

        var snap = AetherBridgeStateSnapshot()
        snap.isLoading = isLoading
        snap.isOpening = isOpening
        snap.isPlaying = isPlaying
        snap.isEnded = isEnded
        snap.durationMs = durationMs
        snap.positionMs = positionMs
        snap.bufferedMs = bufferedMs
        snap.playbackSpeed = currentSpeed
        snap.volume = isMutedState ? 0.0 : savedUnmutedVolume
        snap.videoWidth = Int(max(0, engine.sourceVideoWidth))
        snap.videoHeight = Int(max(0, engine.sourceVideoHeight))
        snap.errorMessage = errorText
        snap.mediaInfoJson = mediaInfoJson
        snap.networkSpeedBytesPerSecond = speedBytesPerSec
        snap.tracksGeneration = tracksGeneration
        snap.audioTracks = audioTracks
        snap.subtitleTracks = subtitleTracks
        snap.chapters = chapters
        snap.properties = properties
        snap.keepsPlaybackInBackground = isPictureInPictureActive() || isParkedInPictureInPicture
        snap.isPictureInPictureSupported = isPictureInPictureSupported()

        lastSnapshot = snap
        onSnapshotUpdate(snap)
        syncNowPlaying()
    }

    private func formattedAudioLabel(_ track: TrackInfo) -> String {
        var label = track.name
        if track.isAtmos && !label.localizedCaseInsensitiveContains("atmos") {
            label += " (Dolby Atmos)"
        }
        return label
    }

    private func buildMediaInfoJson(
        engine: AetherEngine,
        selectedAudio: TrackInfo?
    ) -> String {
        let videoCodec = engine.sourceVideoCodecName ?? ""
        let videoDecoder = engine.activeVideoDecoder ?? ""
        let dvProfile = engine.sourceDVProfile.map { "\($0)" } ?? ""
        let streamFmt = engine.sourceVideoStreamFormat
        let codecProfile = streamFmt?.profile ?? ""
        let pixelFormat = streamFmt?.pixelFormat ?? ""
        let primaries = streamFmt?.colorPrimaries ?? ""
        let colorLevels = streamFmt?.range ?? ""

        let hdrFormat: String
        let gamma: String
        switch engine.sourceVideoFormat {
        case .dolbyVision:
            hdrFormat = "dolby_vision"
            gamma = "pq"
        case .hdr10:
            hdrFormat = "hdr"
            gamma = "pq"
        case .hdr10Plus:
            hdrFormat = "hdr10_plus"
            gamma = "pq"
        case .hlg:
            hdrFormat = "hlg"
            gamma = "hlg"
        case .sdr:
            hdrFormat = "sdr"
            gamma = "sdr"
        }

        let audioCodec = selectedAudio?.codec ?? ""
        let audioDecoder = engine.activeAudioDecoder ?? ""
        let audioChannels = (selectedAudio?.channels ?? 0) > 0 ? "\(selectedAudio!.channels)" : ""
        let audioSampleRate = (selectedAudio?.sampleRate ?? 0) > 0 ? "\(selectedAudio!.sampleRate)" : ""
        let audioLang = selectedAudio?.language ?? ""
        let videoBitrateKbps = engine.sourceVideoBitrate > 0 ? Int(engine.sourceVideoBitrate / 1000) : 0
        let audioBitrateKbps = (selectedAudio?.bitrate ?? 0) > 0 ? Int(selectedAudio!.bitrate / 1000) : 0

        let payload: [String: Any] = [
            "engine": "aether",
            "filename": currentSourceUrl ?? "",
            "videoCodec": videoCodec,
            "videoDecoder": videoDecoder,
            "dvProfile": dvProfile,
            "codecProfile": codecProfile,
            "hdrFormat": hdrFormat,
            "gamma": gamma,
            "primaries": primaries,
            "colorLevels": colorLevels,
            "pixelFormat": pixelFormat,
            "videoWidth": Int(max(0, engine.sourceVideoWidth)),
            "videoHeight": Int(max(0, engine.sourceVideoHeight)),
            "fps": engine.sourceVideoFrameRate ?? 0.0,
            "hwdecCurrent": engine.videoRoute == .software ? "software" : "videotoolbox",
            "audioCodec": audioCodec,
            "audioDecoder": audioDecoder,
            "audioChannels": audioChannels,
            "audioSampleRate": audioSampleRate,
            "audioLang": audioLang,
            "videoBitrateKbps": videoBitrateKbps,
            "audioBitrateKbps": audioBitrateKbps,
        ]

        guard let data = try? JSONSerialization.data(withJSONObject: payload, options: []),
              let json = String(data: data, encoding: .utf8) else {
            return "{}"
        }
        return json
    }

    private func buildPropertiesMap(
        engine: AetherEngine,
        selectedAudio: TrackInfo?,
        selectedSub: TrackInfo?
    ) -> [String: String] {
        var props: [String: String] = [:]
        if let codec = engine.sourceVideoCodecName {
            props["current-tracks/video/codec"] = codec
        }
        if engine.sourceVideoWidth > 0 {
            props["video-params/w"] = "\(engine.sourceVideoWidth)"
        }
        if engine.sourceVideoHeight > 0 {
            props["video-params/h"] = "\(engine.sourceVideoHeight)"
        }
        if let fps = engine.sourceVideoFrameRate, fps > 0 {
            props["container-fps"] = "\(fps)"
        }
        if engine.sourceVideoBitrate > 0 {
            props["video-bitrate"] = "\(engine.sourceVideoBitrate)"
        }
        if let dv = engine.sourceDVProfile {
            props["current-tracks/video/dolby-vision-profile"] = "\(dv)"
        }
        switch engine.sourceVideoFormat {
        case .dolbyVision, .hdr10, .hdr10Plus:
            props["video-params/gamma"] = "pq"
        case .hlg:
            props["video-params/gamma"] = "hlg"
        case .sdr:
            props["video-params/gamma"] = "sdr"
        }
        if let pixFmt = engine.sourceVideoStreamFormat?.pixelFormat {
            props["video-params/pixelformat"] = pixFmt
        } else if let depth = engine.sourceVideoStreamFormat?.bitDepth {
            props["video-params/pixelformat"] = "p\(depth)"
        }

        if let audio = selectedAudio {
            props["current-tracks/audio/codec"] = audio.codec
            if audio.channels > 0 {
                props["audio-params/channel-count"] = "\(audio.channels)"
            }
            if audio.sampleRate > 0 {
                props["audio-params/samplerate"] = "\(audio.sampleRate)"
            }
            if audio.isAtmos {
                props["current-tracks/audio/codec-profile"] = "Dolby Digital Plus + Dolby Atmos"
            } else if let profile = audio.profile {
                props["current-tracks/audio/codec-profile"] = profile
            }
        }

        props["time-pos"] = "\(engine.clock.currentTime)"
        props["duration"] = "\(engine.duration)"
        props["sid"] = engine.activeSubtitleTrackIndex.map { "\($0)" } ?? "no"
        props["sub-text"] = lastActivePlainSubtitleText
        let selectedCodec = selectedSub?.codec ?? ""
        let styledOverlayActive = currentSubtitleStyle.styledOverlay
            && SubtitleRendering.shared.supportsTextOverlay(codec: selectedCodec)
        props["sub-visibility"] = styledOverlayActive ? "no" : "yes"
        props["sub-outline-size"] = "\(currentSubtitleStyle.outlineSize)"
        props["sub-blur"] = "\(currentSubtitleStyle.outlineBlur)"
        props["sub-ass-override"] = lastReportedAssOverride
        if let sub = selectedSub {
            props["current-tracks/sub/codec"] = sub.codec
        }

        return props
    }

    // MARK: - Helpers

    private func resolveURL(_ raw: String) -> URL? {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return nil }
        if trimmed.hasPrefix("/") {
            return URL(fileURLWithPath: trimmed)
        }
        if let url = URL(string: trimmed), url.scheme != nil {
            return url
        }
        if let encoded = trimmed.addingPercentEncoding(withAllowedCharacters: .urlFragmentAllowed),
           let url = URL(string: encoded), url.scheme != nil {
            return url
        }
        return URL(fileURLWithPath: trimmed)
    }

    private func parseClearKeyDecryption(from lavfOptions: String) -> ClearKeyDecryption? {
        guard !lavfOptions.isEmpty else { return nil }
        let entries = parseMpvLavfOptionEntries(lavfOptions)
        var defaultKey: Data?
        var keysByKeyID: [Data: Data] = [:]

        for (keyName, rawValue) in entries {
            switch keyName {
            case "decryption_key", "cenc_decryption_key":
                if let keyData = dataFromHex(rawValue.trimmingCharacters(in: .whitespacesAndNewlines)),
                   keyData.count == 16 {
                    defaultKey = keyData
                }
            case "decryption_keys", "cenc_decryption_keys":
                let unescaped = rawValue
                    .replacingOccurrences(of: "\\=", with: "=")
                    .replacingOccurrences(of: "\\:", with: ":")
                for item in unescaped.split(separator: ":") {
                    let pair = item.split(separator: "=", maxSplits: 1)
                    guard pair.count == 2 else { continue }
                    let kidHex = pair[0].trimmingCharacters(in: .whitespacesAndNewlines)
                    let keyHex = pair[1].trimmingCharacters(in: .whitespacesAndNewlines)
                    if let kidData = dataFromHex(kidHex), kidData.count == 16,
                       let keyData = dataFromHex(keyHex), keyData.count == 16 {
                        keysByKeyID[kidData] = keyData
                    }
                }
            default:
                break
            }
        }

        guard defaultKey != nil || !keysByKeyID.isEmpty else { return nil }
        return ClearKeyDecryption(defaultKey: defaultKey, keysByKeyID: keysByKeyID)
    }

    /// Parses comma-separated `key=value` entries supporting mpv's `%N%` length-prefixed quoting.
    private func parseMpvLavfOptionEntries(_ raw: String) -> [(String, String)] {
        var result: [(String, String)] = []
        var index = raw.startIndex
        while index < raw.endIndex {
            while index < raw.endIndex && (raw[index] == "," || raw[index].isWhitespace) {
                index = raw.index(after: index)
            }
            guard index < raw.endIndex else { break }
            guard let eq = raw[index...].firstIndex(of: "=") else { break }
            let key = raw[index..<eq].trimmingCharacters(in: .whitespacesAndNewlines)
            index = raw.index(after: eq)

            let value: String
            if index < raw.endIndex, raw[index] == "%" {
                let lenStart = raw.index(after: index)
                if let lenEnd = raw[lenStart...].firstIndex(of: "%"),
                   let length = Int(raw[lenStart..<lenEnd]), length >= 0 {
                    let valStart = raw.index(after: lenEnd)
                    let valEnd = raw.index(valStart, offsetBy: length, limitedBy: raw.endIndex) ?? raw.endIndex
                    value = String(raw[valStart..<valEnd])
                    index = valEnd
                } else {
                    let comma = raw[index...].firstIndex(of: ",") ?? raw.endIndex
                    value = String(raw[index..<comma])
                    index = comma
                }
            } else {
                let comma = raw[index...].firstIndex(of: ",") ?? raw.endIndex
                value = String(raw[index..<comma])
                index = comma
            }
            if !key.isEmpty {
                result.append((key, value))
            }
            if index < raw.endIndex && raw[index] == "," {
                index = raw.index(after: index)
            }
        }
        return result
    }

    private func dataFromHex(_ hex: String) -> Data? {
        let cleaned = hex.replacingOccurrences(of: "-", with: "")
        guard cleaned.count % 2 == 0 else { return nil }
        var data = Data(capacity: cleaned.count / 2)
        var index = cleaned.startIndex
        while index < cleaned.endIndex {
            let nextIndex = cleaned.index(index, offsetBy: 2)
            guard let byte = UInt8(cleaned[index..<nextIndex], radix: 16) else { return nil }
            data.append(byte)
            index = nextIndex
        }
        return data
    }

    // MARK: - Teardown

    func destroyPlayer() {
        guard !isDestroyed else { return }
        isDestroyed = true
        loadGeneration &+= 1
        loadTask?.cancel()
        loadTask = nil
        seekTask?.cancel()
        seekTask = nil
        optionsReloadTask?.cancel()
        optionsReloadTask = nil
        volumeBoostTask?.cancel()
        volumeBoostTask = nil
        cancellables.removeAll()

        pipSession?.stop()
        pipSession = nil
        nowPlayingController.invalidate()
        subtitleOverlay.clear()
        pipSubtitleRenderer.clear()
        lastActivePlainSubtitleText = ""
        reportSubtitleTextIfChanged("")

        if let engine {
            engine.subtitleFrameOverlayProvider = nil
            engine.unbind(view: playerView)
            engine.stop(resetDisplayCriteria: true, finalTeardown: true)
        }
        engine = nil
        updateImmersiveVisibility(visible: false)
    }

    // MARK: - Hardware Keyboard Shortcuts

    private enum KeyboardShortcut: String {
        case togglePlayback = "toggle_playback"
        case seekBackward = "seek_backward"
        case seekForward = "seek_forward"
        case volumeUp = "volume_up"
        case volumeDown = "volume_down"
        case exit

        @MainActor init?(key: UIKey) {
            switch key.charactersIgnoringModifiers {
            case UIKeyCommand.inputEscape: self = .exit
            case UIKeyCommand.inputLeftArrow: self = .seekBackward
            case UIKeyCommand.inputRightArrow: self = .seekForward
            case UIKeyCommand.inputUpArrow: self = .volumeUp
            case UIKeyCommand.inputDownArrow: self = .volumeDown
            case " ": self = .togglePlayback
            default: return nil
            }
        }
    }

    func setKeyboardShortcutsEnabled(_ enabled: Bool) {
        keyboardShortcutsEnabled = enabled
    }

    func setKeyboardShortcutHandler(_ handler: ((String) -> Void)?) {
        keyboardShortcutHandler = handler
    }

    override func pressesBegan(_ presses: Set<UIPress>, with event: UIPressesEvent?) {
        guard keyboardShortcutsEnabled, let handler = keyboardShortcutHandler else {
            super.pressesBegan(presses, with: event)
            return
        }

        var unhandled: Set<UIPress> = []
        for press in presses {
            guard let key = press.key, let shortcut = KeyboardShortcut(key: key) else {
                unhandled.insert(press)
                continue
            }
            handler(shortcut.rawValue)
        }

        if !unhandled.isEmpty {
            super.pressesBegan(unhandled, with: event)
        }
    }
}

// MARK: - Host (what Compose holds)

@MainActor
final class PlayerHostViewController: UIViewController {
    private var player: AetherPlayerViewController?

    init(player: AetherPlayerViewController) {
        self.player = player
        super.init(nibName: nil, bundle: nil)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .black
        guard let player else { return }
        addChild(player)
        player.view.autoresizingMask = []
        player.view.frame = view.bounds
        view.addSubview(player.view)
        player.didMove(toParent: self)
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        guard let playerView = player?.viewIfLoaded, playerView.superview === view else { return }
        if playerView.frame != view.bounds {
            playerView.frame = view.bounds
        }
    }

    func detachPlayer() {
        guard let player else { return }
        player.willMove(toParent: nil)
        player.view.removeFromSuperview()
        player.removeFromParent()
        self.player = nil
        setNeedsStatusBarAppearanceUpdate()
        setNeedsUpdateOfHomeIndicatorAutoHidden()
        setNeedsUpdateOfScreenEdgesDeferringSystemGestures()
    }

    override func didMove(toParent parent: UIViewController?) {
        super.didMove(toParent: parent)
        if parent == nil { player?.hostDidLeaveParent() }
    }

    override var childForStatusBarHidden: UIViewController? { player }
    override var childForStatusBarStyle: UIViewController? { player }
    override var childForHomeIndicatorAutoHidden: UIViewController? { player }
    override var childForScreenEdgesDeferringSystemGestures: UIViewController? { player }
}

// MARK: - Bridge Creator (implements Kotlin protocol)

final class AetherPlayerBridgeCreator: NSObject, NuvioPlayerBridgeCreator {
    func createBridge() -> any NuvioPlayerBridge {
        return AetherPlayerBridgeImpl()
    }

    func closeParkedPictureInPicture() {
        DispatchQueue.main.async {
            MainActor.assumeIsolated {
                guard PlayerPictureInPictureParking.shared.hasParkedPlayer else { return }
                PlayerPictureInPictureParking.shared.closeParked()
            }
        }
    }
}

// MARK: - Registration (called from Swift app startup)

enum NuvioPlayerRegistration {
    static func register() {
        NuvioPlayerBridgeFactory.shared.registerFactory(creator: AetherPlayerBridgeCreator())
        NuvioSeekPreviewRegistry.shared.registerCreator(creator: FFmpegSeekPreviewGeneratorCreator())
    }
}
