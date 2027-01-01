package com.nuvio.app.features.livetv

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private class ShownChannelsRequest(
    val channels: List<LiveTvChannel>,
    val language: String,
    val region: String,
    val unknownLanguageLabel: String,
    val unknownRegionLabel: String,
) {
    /** The lists are compared by identity; comparing thousands of channels takes as long as preparing them. */
    fun isSameAs(other: ShownChannelsRequest): Boolean = hasSameChannels(other) && language == other.language &&
        region == other.region && unknownLanguageLabel == other.unknownLanguageLabel && unknownRegionLabel == other.unknownRegionLabel

    fun hasSameChannels(other: ShownChannelsRequest): Boolean = channels === other.channels
}

private class ShownChannels(val request: ShownChannelsRequest, val merged: LiveTvMergedChannels, val filtered: LiveTvFilteredChannels)

/** The last one, so a screen that is opened again has its channels at once. Only used on the main thread. */
private var lastShownChannels: ShownChannels? = null

/**
 * Each channel once, limited to the chosen language and region. Lists can have tens of thousands of
 * channels, so this is done in the background: null until the first list is ready, then the
 * previous one until the next is.
 */
@Composable
internal fun rememberShownLiveTvChannels(
    state: LiveTvUiState,
    channels: List<LiveTvChannel> = state.channels,
    unknownLanguageLabel: String = "",
    unknownRegionLabel: String = "",
): LiveTvFilteredChannels? {
    val request = ShownChannelsRequest(channels, state.channelLanguage, state.channelRegion, unknownLanguageLabel, unknownRegionLabel)
    val shown by produceState(
        initialValue = lastShownChannels?.takeIf { it.request.isSameAs(request) }?.filtered,
        // Not the list itself: as a key it would be compared channel by channel.
        LiveTvListKey(channels), request.language, request.region, unknownLanguageLabel, unknownRegionLabel,
    ) {
        val last = lastShownChannels
        if (last != null && last.request.isSameAs(request)) {
            value = last.filtered
            return@produceState
        }
        val next = withContext(Dispatchers.Default) {
            val merged = last?.takeIf { it.request.hasSameChannels(request) }?.merged ?: channels.mergedLiveTvChannels()
            ShownChannels(request, merged, merged.filteredBy(request.language, request.region, unknownLanguageLabel, unknownRegionLabel))
        }
        lastShownChannels = next
        value = next.filtered
    }
    return shown
}

private class LiveTvListKey(private val list: List<*>) {
    override fun equals(other: Any?): Boolean = other is LiveTvListKey && other.list === list

    override fun hashCode(): Int = list.size
}
