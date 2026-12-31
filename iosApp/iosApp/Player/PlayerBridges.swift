import ComposeApp
import Foundation
import UIKit

/// What both players, mpv and AetherEngine, offer to Now Playing and picture-in-picture.
@MainActor
protocol NuvioPlayerController: UIViewController {
    var isPlayerPlaying: Bool { get }
    func requestSystemPlaying(_ playing: Bool)
    func requestSystemSeekTo(_ positionMs: Int64)
    func requestSystemSeekBy(_ offsetMs: Int64, exact: Bool)
    func pausePlayback()
    func setParkedInPictureInPicture(_ parked: Bool)
    func endPictureInPictureSession()
    func hostDidLeaveParent()
}

extension MPVPlayerViewController: NuvioPlayerController {}
extension AetherPlayerViewController: NuvioPlayerController {}

// MARK: - Host (what Compose holds)

final class PlayerHostViewController: UIViewController {
    private var player: (any NuvioPlayerController)?

    init(player: any NuvioPlayerController) {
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

final class IosPlayerBridgeCreator: NSObject, NuvioPlayerBridgeCreator {
    func createBridge() -> any NuvioPlayerBridge {
        return MPVPlayerBridgeImpl()
    }

    func createDolbyBridge() -> any NuvioPlayerBridge {
        return AetherPlayerBridgeImpl()
    }

    func closeParkedPictureInPicture() {
        DispatchQueue.main.async {
            guard PlayerPictureInPictureParking.shared.hasParkedPlayer else { return }
            PlayerPictureInPictureParking.shared.closeParked()
        }
    }
}

// MARK: - Registration (called from Swift app startup)

enum NuvioPlayerRegistration {
    static func register() {
        NuvioPlayerBridgeFactory.shared.registerFactory(creator: IosPlayerBridgeCreator())
        NuvioSeekPreviewRegistry.shared.registerCreator(creator: FFmpegSeekPreviewGeneratorCreator())
    }
}
