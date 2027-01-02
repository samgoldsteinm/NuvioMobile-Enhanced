package com.nuvio.app.features.livetv

import com.nuvio.app.core.storage.AppFileCache
import com.nuvio.app.features.player.PlaybackDrm
import com.nuvio.app.features.player.PlaybackDrmScheme
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private const val ChannelsCachePath = "live_tv/channels.json"
private const val EpgCachePath = "live_tv/epg2.json"
private const val EpgPartPrograms = 4_000

/** One file with every program, which could be too large to read. */
private const val OldEpgCachePath = "live_tv/epg.json"

private fun epgPartPath(part: Int) = "live_tv/epg2-$part.json"

private val liveTvCacheJson = Json {
    ignoreUnknownKeys = true
}

@Serializable
private data class CachedLiveTvChannel(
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
    val drm: CachedPlaybackDrm? = null,
    val catchup: LiveTvCatchup? = null,
    val languages: List<String> = emptyList(),
    val region: String? = null,
)

@Serializable
private data class CachedPlaybackDrm(
    val scheme: String,
    val clearKeys: Map<String, String> = emptyMap(),
    val licenseUrl: String? = null,
    val licenseHeaders: Map<String, String> = emptyMap(),
)

private fun PlaybackDrm.toCached(): CachedPlaybackDrm = CachedPlaybackDrm(
    scheme = scheme.name,
    clearKeys = clearKeys,
    licenseUrl = licenseUrl,
    licenseHeaders = licenseHeaders,
)

private fun CachedPlaybackDrm.toPlaybackDrm(): PlaybackDrm? {
    val drmScheme = PlaybackDrmScheme.entries.firstOrNull { it.name == scheme } ?: return null
    return PlaybackDrm(
        scheme = drmScheme,
        clearKeys = clearKeys,
        licenseUrl = licenseUrl,
        licenseHeaders = licenseHeaders,
    )
}

@Serializable
private data class CachedLiveTvChannelsPayload(
    val signature: String,
    val savedAtMillis: Long,
    val epgUrls: List<String> = emptyList(),
    val channels: List<CachedLiveTvChannel> = emptyList(),
)

@Serializable
private data class CachedLiveTvProgram(
    val title: String,
    val startMillis: Long,
    val endMillis: Long,
    val description: String? = null,
    val category: String? = null,
)

/** Names the list of programs of each channel; the lists are in [parts] files of their own. */
@Serializable
private data class CachedLiveTvEpgIndex(
    val signature: String,
    val savedAtMillis: Long,
    val parts: Int,
    val listOfChannel: Map<String, Int> = emptyMap(),
    val guideUses: Map<String, LiveTvGuideUse> = emptyMap(),
)

@Serializable
private data class CachedLiveTvEpgPart(
    val savedAtMillis: Long,
    val lists: List<List<CachedLiveTvProgram>>,
)

internal class LiveTvCachedChannels(
    val signature: String,
    val savedAtMillis: Long,
    val epgUrls: List<String>,
    val channels: List<LiveTvChannel>,
)

internal class LiveTvCachedEpg(
    val signature: String,
    val savedAtMillis: Long,
    val programs: Map<String, List<LiveTvEpgProgram>>,
    val guideUses: Map<String, LiveTvGuideUse> = emptyMap(),
)

internal object LiveTvCacheStore {
    fun loadChannels(): LiveTvCachedChannels? = runCatching {
        val payload = AppFileCache.read(ChannelsCachePath)?.takeIf(String::isNotBlank) ?: return null
        val decoded = liveTvCacheJson.decodeFromString<CachedLiveTvChannelsPayload>(payload)
        LiveTvCachedChannels(
            signature = decoded.signature,
            savedAtMillis = decoded.savedAtMillis,
            epgUrls = decoded.epgUrls,
            channels = decoded.channels.map { channel ->
                LiveTvChannel(
                    id = channel.id,
                    name = channel.name,
                    streamUrl = channel.streamUrl,
                    logoUrl = channel.logoUrl,
                    group = channel.group,
                    playlistId = channel.playlistId,
                    playlistName = channel.playlistName,
                    headers = channel.headers,
                    streamType = channel.streamType,
                    stalkerCommand = channel.stalkerCommand,
                    epgId = channel.epgId,
                    drm = channel.drm?.toPlaybackDrm(),
                    catchup = channel.catchup,
                    languages = channel.languages,
                    // Lists saved by an older version do not have it.
                    region = channel.region ?: guessLiveTvRegion(channel.name, channel.group, channel.epgId),
                )
            },
        )
    }.getOrNull()

    fun saveChannels(signature: String, savedAtMillis: Long, epgUrls: List<String>, channels: List<LiveTvChannel>) {
        runCatching {
            val payload = CachedLiveTvChannelsPayload(
                signature = signature,
                savedAtMillis = savedAtMillis,
                epgUrls = epgUrls,
                channels = channels.map { channel ->
                    CachedLiveTvChannel(
                        id = channel.id,
                        name = channel.name,
                        streamUrl = channel.streamUrl,
                        logoUrl = channel.logoUrl,
                        group = channel.group,
                        playlistId = channel.playlistId,
                        playlistName = channel.playlistName,
                        headers = channel.headers,
                        streamType = channel.streamType,
                        stalkerCommand = channel.stalkerCommand,
                        epgId = channel.epgId,
                        drm = channel.drm?.toCached(),
                        catchup = channel.catchup,
                        languages = channel.languages,
                        region = channel.region,
                    )
                },
            )
            AppFileCache.write(ChannelsCachePath, liveTvCacheJson.encodeToString(payload))
        }
    }

    fun loadEpg(): LiveTvCachedEpg? = runCatching {
        val index = AppFileCache.read(EpgCachePath)?.takeIf(String::isNotBlank)
            ?.let { liveTvCacheJson.decodeFromString<CachedLiveTvEpgIndex>(it) } ?: return null
        val lists = ArrayList<List<LiveTvEpgProgram>>()
        // The same show is listed many times, so its text is kept once.
        val texts = HashMap<String, String>()
        fun shared(text: String): String = texts.getOrPut(text) { text }
        repeat(index.parts) { number ->
            val part = liveTvCacheJson.decodeFromString<CachedLiveTvEpgPart>(AppFileCache.read(epgPartPath(number)) ?: return null)
            if (part.savedAtMillis != index.savedAtMillis) return null
            part.lists.mapTo(lists) { programs ->
                programs.map { program ->
                    LiveTvEpgProgram(
                        title = shared(program.title),
                        startMillis = program.startMillis,
                        endMillis = program.endMillis,
                        description = program.description?.let(::shared),
                        category = program.category?.let(::shared),
                    )
                }
            }
        }
        LiveTvCachedEpg(index.signature, index.savedAtMillis, index.listOfChannel.mapValues { (_, list) -> lists[list] }, index.guideUses)
    }.getOrNull()

    fun saveEpg(epg: LiveTvCachedEpg) {
        val (signature, savedAtMillis, programs) = Triple(epg.signature, epg.savedAtMillis, epg.programs)
        runCatching {
            AppFileCache.write(OldEpgCachePath, "")
            // Several channels can have the same programs, which are saved once.
            val numbers = LinkedHashMap<List<LiveTvEpgProgram>, Int>()
            val listOfChannel = programs.mapValues { (_, list) -> numbers.getOrPut(list) { numbers.size } }
            var parts = 0
            var waiting = ArrayList<List<CachedLiveTvProgram>>()
            fun writePart() {
                AppFileCache.write(epgPartPath(parts++), liveTvCacheJson.encodeToString(CachedLiveTvEpgPart(savedAtMillis, waiting)))
                waiting = ArrayList()
            }
            numbers.keys.forEach { list ->
                waiting += list.map { program ->
                    CachedLiveTvProgram(
                        title = program.title,
                        startMillis = program.startMillis,
                        endMillis = program.endMillis,
                        description = program.description,
                        category = program.category,
                    )
                }
                if (waiting.sumOf { it.size } >= EpgPartPrograms) writePart()
            }
            if (waiting.isNotEmpty()) writePart()
            AppFileCache.write(EpgCachePath, liveTvCacheJson.encodeToString(CachedLiveTvEpgIndex(signature, savedAtMillis, parts, listOfChannel, epg.guideUses)))
        }
    }
}

/**
 * Bumped when the channel list is read differently, so lists saved by an older version are
 * loaded again (3: VLC's user agent by default, Xtream panel links in the account's format,
 * 6: languages, 7: event names say no language).
 */
private const val ChannelsCacheFormat = 7

internal fun liveTvChannelSourceSignature(state: LiveTvUiState): String = buildString {
    append("v").append(ChannelsCacheFormat).append(';')
    state.playlists.filter { it.isEnabled }.forEach { playlist ->
        append(playlist.id).append('|').append(playlist.type.name).append('|')
        append(playlist.source.length).append(':').append(playlist.source.hashCode()).append(';')
    }
    val xtream = state.xtreamSettings
    if (xtream.isConfigured && xtream.isEnabled) {
        append("x|").append(xtream.serverUrl).append('|').append(xtream.username).append('|')
        append(xtream.password.hashCode()).append(';')
    }
    val stalker = state.stalkerSettings
    if (stalker.isConfigured && stalker.isEnabled) {
        append("s|").append(stalker.portalUrl).append('|').append(stalker.macAddress).append('|')
        append(stalker.username).append(';')
    }
}.let { raw -> "${raw.length}:${raw.hashCode()}" }
