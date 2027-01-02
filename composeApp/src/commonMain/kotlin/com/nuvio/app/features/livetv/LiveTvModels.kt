package com.nuvio.app.features.livetv

import com.nuvio.app.features.player.PlaybackDrm
import kotlinx.serialization.Serializable

data class LiveTvChannel(
    val id: String,
    val name: String,
    val streamUrl: String,
    val logoUrl: String? = null,
    val group: String? = null,
    val playlistId: String? = null,
    val playlistName: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val streamType: String? = null,
    val stalkerCommand: String? = null,
    val epgId: String? = null,
    val drm: PlaybackDrm? = null,
    val catchup: LiveTvCatchup? = null,
    /** Three letter codes, empty when the playlist gives no hint. */
    val languages: List<String> = emptyList(),
    /** From [guessLiveTvRegion], null when nothing says where the channel is from. */
    val region: String? = null,
    /** Set when the channel comes from an add-on. */
    val addon: LiveTvAddonVideo? = null,
    /** The same channel from other playlists and add-ons, set where lists show each channel once. */
    val otherSources: List<LiveTvChannel> = emptyList(),
) {
    /** Takes a while for a long list, so the repository reads it in the background first. */
    internal val traits: LiveTvChannelTraits by lazy(LazyThreadSafetyMode.PUBLICATION) { liveTvChannelTraits(name, epgId) }

    /** How lists show it. Add-ons write their names in many ways; a playlist is the user's own and stays as it is. */
    internal val label: LiveTvChannelLabel by lazy(LazyThreadSafetyMode.PUBLICATION) {
        if (addon != null) LiveTvChannelLabel(tidyChannelName(name), emptyList()) else liveTvChannelLabel(name)
    }

    /** The name for titles, which has no room for tags. */
    val shownName: String get() = if (addon != null) label.name else name
}

data class LiveTvEpgProgram(
    val title: String,
    val startMillis: Long,
    val endMillis: Long,
    val description: String? = null,
    val category: String? = null,
) {
    fun isAiringAt(timeMillis: Long): Boolean = timeMillis in startMillis until endMillis

    fun progressAt(timeMillis: Long): Float {
        val duration = endMillis - startMillis
        if (duration <= 0L) return 0f
        return ((timeMillis - startMillis).toFloat() / duration.toFloat()).coerceIn(0f, 1f)
    }
}

data class LiveTvEpgSource(
    val id: String,
    val name: String,
    val url: String,
    val isEnabled: Boolean = true,
) {
    /** Added by the search for free guides. Used after the guides of the playlists themselves. */
    val isFound: Boolean get() = id.startsWith("found:")

    /** Not a guide of its own: remembers that the user removed the guide of a playlist, which would otherwise come back. */
    val isRemovedPlaylistGuide: Boolean get() = id.startsWith("off:")
}

/** A guide that came with a playlist or portal. */
data class LiveTvPlaylistGuide(
    /** Its address, or a fixed word for a portal, whose address holds the login. */
    val key: String,
    val name: String,
    val isRemoved: Boolean,
)

/** What one guide is worth for the channels. */
@Serializable
data class LiveTvGuideUse(
    /** Channels it has programs for. */
    val channelCount: Int = 0,
    /** Those of them that no earlier guide covers. */
    val usedCount: Int = 0,
    /** It could not be loaded, which says nothing about its channels. */
    val isFailed: Boolean = false,
)

data class LiveTvGuideSearch(
    val isSearching: Boolean = false,
    /** The guide that is being looked at. */
    val currentGuide: String? = null,
    val result: LiveTvGuideSearchResult? = null,
)

sealed interface LiveTvGuideSearchResult {
    data class Found(val guideCount: Int, val channelCount: Int) : LiveTvGuideSearchResult
    data object NothingMissing : LiveTvGuideSearchResult
    data object NothingFound : LiveTvGuideSearchResult
    data object Failed : LiveTvGuideSearchResult
}

data class LiveTvCoverSearch(
    val isSearching: Boolean = false,
    val result: LiveTvCoverSearchResult? = null,
)

sealed interface LiveTvCoverSearchResult {
    data class Found(val coverCount: Int, val missingCount: Int) : LiveTvCoverSearchResult
    data object NothingMissing : LiveTvCoverSearchResult
    data object NothingFound : LiveTvCoverSearchResult
    data object Failed : LiveTvCoverSearchResult
}

enum class LiveTvGuideSize(val code: String, val scale: Float) {
    Small("small", 0.8f),
    Normal("normal", 1f),
    Large("large", 1.2f),
    ExtraLarge("extra_large", 1.45f),
    ;

    companion object {
        fun fromCode(code: String?): LiveTvGuideSize = entries.firstOrNull { it.code == code } ?: Normal
    }
}

data class LiveTvStalkerSettings(
    val portalUrl: String = "",
    val macAddress: String = "",
    val username: String = "",
    val password: String = "",
    val isEnabled: Boolean = true,
) {
    val isConfigured: Boolean get() = portalUrl.isNotBlank() && macAddress.isNotBlank()
}

data class LiveTvXtreamSettings(
    val serverUrl: String = "",
    val username: String = "",
    val password: String = "",
    val isEnabled: Boolean = true,
) {
    val isConfigured: Boolean get() = serverUrl.isNotBlank() && username.isNotBlank() && password.isNotBlank()
}

enum class LiveTvPlaylistType {
    Url,
    LocalFile,
}

data class LiveTvPlaylist(
    val id: String,
    val name: String,
    val type: LiveTvPlaylistType,
    val source: String,
    val isEnabled: Boolean = true,
)

data class LiveTvUiState(
    val playlistUrl: String = "",
    val playlists: List<LiveTvPlaylist> = emptyList(),
    val stalkerSettings: LiveTvStalkerSettings = LiveTvStalkerSettings(),
    val xtreamSettings: LiveTvXtreamSettings = LiveTvXtreamSettings(),
    val channels: List<LiveTvChannel> = emptyList(),
    val favoriteChannelIds: Set<String> = emptySet(),
    val lastWatchedChannelId: String? = null,
    val recentChannelIds: List<String> = emptyList(),
    val isChannelGridEnabled: Boolean = false,
    val channelLanguage: String = "",
    val channelRegion: String = "",
    val guideSize: LiveTvGuideSize = LiveTvGuideSize.Normal,
    val toggledChannelGroups: Set<String> = emptySet(),
    /** Keys from [liveTvCategoryKey]. */
    val hiddenChannelGroups: Set<String> = emptySet(),
    val isNavigationEnabled: Boolean = true,
    val isLoading: Boolean = false,
    val errorMessage: String? = null,
    val epgSources: List<LiveTvEpgSource> = emptyList(),
    val isEpgAutoDetectEnabled: Boolean = true,
    val epgPrograms: Map<String, List<LiveTvEpgProgram>> = emptyMap(),
    val isEpgLoading: Boolean = false,
    val epgErrorMessage: String? = null,
    /** True when an add-on that is turned on has TV channels. */
    val hasAddonChannels: Boolean = false,
) {
    /** Playlists and portals set up in the app, without add-ons. */
    val hasOwnSource: Boolean
        get() = playlists.isNotEmpty() || playlistUrl.isNotBlank() ||
            stalkerSettings.isConfigured || xtreamSettings.isConfigured

    val hasPlaylist: Boolean
        get() = hasOwnSource || hasAddonChannels

    val showInNavigation: Boolean
        get() = isNavigationEnabled

    val isSportsHubOnly: Boolean
        get() = !hasPlaylist
}
