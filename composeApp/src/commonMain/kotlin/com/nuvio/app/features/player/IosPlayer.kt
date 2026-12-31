package com.nuvio.app.features.player

import androidx.compose.runtime.Composable
import com.nuvio.app.features.streams.SmartAudio
import com.nuvio.app.features.streams.SmartHdr
import com.nuvio.app.features.streams.SmartStreamQuality
import com.nuvio.app.isIos
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.player_ios_player_automatic
import nuvio.composeapp.generated.resources.player_ios_player_automatic_desc
import nuvio.composeapp.generated.resources.player_ios_player_dolby
import nuvio.composeapp.generated.resources.player_ios_player_dolby_desc
import nuvio.composeapp.generated.resources.player_ios_player_mpv
import nuvio.composeapp.generated.resources.player_ios_player_mpv_desc
import org.jetbrains.compose.resources.stringResource

/**
 * Which of the two iOS players to use. AetherEngine plays Dolby Atmos and Dolby Vision through
 * Apple's own player, mpv has the picture controls and motion smoothing.
 */
enum class IosPlayer {
    Automatic,
    Dolby,
    Mpv;

    companion object {
        fun fromStoredName(name: String?): IosPlayer = entries.firstOrNull { it.name == name } ?: Automatic
    }
}

@Composable
internal fun IosPlayer.localizedLabel(): String = stringResource(
    when (this) {
        IosPlayer.Automatic -> Res.string.player_ios_player_automatic
        IosPlayer.Dolby -> Res.string.player_ios_player_dolby
        IosPlayer.Mpv -> Res.string.player_ios_player_mpv
    },
)

@Composable
internal fun IosPlayer.localizedDescription(): String = stringResource(
    when (this) {
        IosPlayer.Automatic -> Res.string.player_ios_player_automatic_desc
        IosPlayer.Dolby -> Res.string.player_ios_player_dolby_desc
        IosPlayer.Mpv -> Res.string.player_ios_player_mpv_desc
    },
)

/** On iOS, [AndroidPlaybackEngine.ExoPlayer] stands for the Dolby player. */
internal val AndroidPlaybackEngine.displayLabel: String
    get() = when {
        !isIos -> label
        this == AndroidPlaybackEngine.ExoPlayer -> "Dolby"
        else -> "mpv"
    }

/** Settings that only mpv can apply. */
internal fun PlayerSettingsUiState.needsMpvPictureControls(animeContent: Boolean): Boolean =
    iosBrightness != 0 || iosContrast != 0 || iosSaturation != 0 || iosGamma != 0 || iosDebandEnabled ||
        (iosInterpolationEnabled && (iosInterpolationAllMedia || animeContent))

internal fun resolveIosPlaybackEngine(
    settings: PlayerSettingsUiState,
    dolbyStream: Boolean,
    animeContent: Boolean,
    needsMpv: Boolean,
): AndroidPlaybackEngine {
    val dolby = !needsMpv && when (settings.iosPlayer) {
        IosPlayer.Automatic -> dolbyStream && !settings.needsMpvPictureControls(animeContent)
        IosPlayer.Dolby -> true
        IosPlayer.Mpv -> false
    }
    return if (dolby) AndroidPlaybackEngine.ExoPlayer else AndroidPlaybackEngine.Libmpv
}

internal fun PlayerScreenRuntime.resolveIosPlaybackEngine(settings: PlayerSettingsUiState): AndroidPlaybackEngine {
    val quality = activeStream?.let(SmartStreamQuality::cached)
    val texts = listOfNotNull(activeTorrentFilename, activeStreamFilename, activeStreamTitle, activeStreamSubtitle)
    return resolveIosPlaybackEngine(
        settings = settings,
        dolbyStream = quality?.hdr == SmartHdr.DOLBY_VISION || SmartAudio.ATMOS in quality?.audio.orEmpty() ||
            SmartStreamQuality.isDolby(texts.joinToString(" ")),
        animeContent = isAnimePlayback,
        // Separate audio files, ClearKey channels and live TV stay on the player that is proven with them.
        needsMpv = !activeSourceAudioUrl.isNullOrBlank() || isLiveSource ||
            !activeStream?.behaviorHints?.clearKeys.isNullOrBlank() || PlaybackDrmRegistry.forUrl(activeSourceUrl) != null,
    )
}

/** Moves the running video to the other player when a changed video setting asks for it. */
internal fun PlayerScreenRuntime.applyIosPlayerSettings(settings: PlayerSettingsUiState) {
    val current = playerController?.playbackEngine ?: return
    val target = resolveIosPlaybackEngine(settings)
    if (target == resolveIosPlaybackEngine(playerSettingsUiState) || target == current) return
    switchPlaybackEngine(target)
}
