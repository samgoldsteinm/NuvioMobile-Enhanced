package com.nuvio.app.features.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.nuvio.app.core.logging.InAppLogger
import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.features.livetv.LiveTvChannelSession
import com.nuvio.app.features.livetv.LiveTvChannelSessions
import com.nuvio.app.features.livetv.LiveTvRepository
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.live_tv_channel_next_source
import nuvio.composeapp.generated.resources.player_error_stream_ended_early
import org.jetbrains.compose.resources.getString

private const val CHANNEL_START_MS = 15_000L
private const val CHANNEL_STALL_MS = 20_000L
private const val CHANNEL_STABLE_MS = 30_000L

/** Games keep their own list of sources, so this is null for them. */
internal val PlayerScreenRuntime.liveChannelSession: LiveTvChannelSession?
    get() = if (isLiveTvPlayback && sportsSession == null) LiveTvChannelSessions.find(activeVideoId) else null

@Composable
internal fun PlayerScreenRuntime.BindLiveChannelFallbackEffects(isLoading: Boolean) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(activeSourceUrl, isLoading, initialLoadCompleted, errorMessage) {
        val session = liveChannelSession ?: return@LaunchedEffect
        if (errorMessage != null) return@LaunchedEffect
        if (initialLoadCompleted && !isLoading) {
            delay(CHANNEL_STABLE_MS)
            if (playbackSnapshot.isPlaying) {
                session.current?.let { if (session.hasSwitched) LiveTvRepository.markSourceWorked(session.channel, it.sourceId) }
                session.restart()
            }
        } else {
            delay(if (initialLoadCompleted) CHANNEL_STALL_MS else CHANNEL_START_MS)
            if (shouldPlay && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) tryNextLiveChannelSource(message = null, hasFailed = false)
        }
    }
}

/**
 * Plays the next source of the channel. A source that is only slow keeps loading when there is no
 * other one. Returns `true` when the error must not be shown yet.
 */
internal fun PlayerScreenRuntime.tryNextLiveChannelSource(message: String?, hasFailed: Boolean = true): Boolean {
    if (liveChannelFallbackJob?.isActive == true) return true
    val session = liveChannelSession ?: return false
    if (!session.hasNext || isPartyControlLocked || isNetworkOffline()) return false
    val failedUrl = activeSourceUrl
    val failedSource = session.current
    if (hasFailed) errorMessage = null
    liveChannelFallbackJob = scope.launch {
        val next = session.next(waitForSlow = true)
        // The user picked another channel meanwhile.
        if (activeSourceUrl != failedUrl || liveChannelSession !== session) return@launch
        if (next == null) {
            if (hasFailed) {
                errorMessage = message ?: getString(Res.string.player_error_stream_ended_early)
                controlsVisible = !playerControlsLocked
            }
            return@launch
        }
        failedSource?.let { if (it.sourceId != next.sourceId) LiveTvRepository.markSourceFailed(it.sourceId) }
        InAppLogger.info("Player/LiveTV", "source failed, switching channel=${session.channel.name} to=${next.from}")
        NuvioToastController.show(getString(Res.string.live_tv_channel_next_source, next.from))
        switchToPreparedLiveChannel(next.playable)
    }
    return true
}

internal fun PlayerScreenRuntime.resetLiveChannelFallback() {
    liveChannelFallbackJob?.cancel()
    liveChannelFallbackJob = null
}
