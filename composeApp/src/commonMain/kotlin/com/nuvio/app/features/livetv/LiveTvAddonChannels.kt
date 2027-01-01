package com.nuvio.app.features.livetv

import com.nuvio.app.core.logging.InAppLogger
import com.nuvio.app.core.storage.AppFileCache
import com.nuvio.app.features.addons.ManagedAddon
import com.nuvio.app.features.addons.isSearchOnlyCatalog
import com.nuvio.app.features.addons.canBeRequestedWith
import com.nuvio.app.features.addons.requiredGenreDefault
import com.nuvio.app.features.addons.requiresExtra
import com.nuvio.app.features.catalog.buildCatalogUrl
import com.nuvio.app.features.player.PlaybackDrm
import com.nuvio.app.features.player.PlaybackDrmScheme
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.YouTubeStreamResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** The add-on item behind a channel. Its address is asked for when the channel is opened. */
@Serializable
data class LiveTvAddonVideo(
    val manifestUrl: String,
    val addonName: String,
    val type: String,
    val id: String,
    val poster: String? = null,
)

/** A catalog of type "tv" of an add-on that is turned on. */
internal data class LiveTvAddonCatalog(
    val manifestUrl: String,
    val addonName: String,
    val type: String,
    val catalogId: String,
    /** What the add-on calls this list, which can name a language. Its channels' group is the add-on itself. */
    val catalogName: String,
    /** The genres to ask for; null asks without one. */
    val genres: List<String?>,
    val supportsSkip: Boolean,
)

private const val CATALOG_TIMEOUT_MILLIS = 20_000L
private const val MAX_PAGES = 300
private const val MAX_GENRES = 40

/** Bumped when channels are read differently, so saved ones are loaded again. */
private const val ADDON_CHANNELS_FORMAT = 4

private val addonChannelsJson = Json { ignoreUnknownKeys = true }

internal fun liveTvAddonCatalogs(addons: List<ManagedAddon>): List<LiveTvAddonCatalog> =
    addons.filter { it.isActive }.flatMap { addon ->
        addon.manifest?.catalogs.orEmpty().filter { it.type.equals("tv", ignoreCase = true) }.mapNotNull { catalog ->
            val genreExtra = catalog.extra.firstOrNull { it.name.trim().equals("genre", ignoreCase = true) && it.options.isNotEmpty() }
            val genres: List<String?> = when {
                catalog.isSearchOnlyCatalog() -> emptyList()
                catalog.canBeRequestedWith(null) -> listOf(null)
                !catalog.canBeRequestedWith("any") -> emptyList()
                // A catalog that must be given a genre has every channel only across all of them.
                genreExtra != null -> genreExtra.options.filter { it.isNotBlank() }.take(MAX_GENRES)
                else -> listOfNotNull(catalog.requiredGenreDefault())
            }
            if (genres.isEmpty()) return@mapNotNull null
            LiveTvAddonCatalog(
                manifestUrl = addon.manifestUrl,
                addonName = addon.displayTitle,
                type = catalog.type,
                catalogId = catalog.id,
                catalogName = catalog.name.ifBlank { catalog.id },
                genres = genres,
                supportsSkip = catalog.extra.any { it.name.trim().equals("skip", ignoreCase = true) } || catalog.requiresExtra("skip"),
            )
        }
    }

internal class LiveTvAddonChannelsResult(
    val channels: List<LiveTvChannel>,
    val failedAddonNames: List<String>,
)

/** An add-on that does not answer keeps the channels it had in [previous]. */
internal suspend fun loadLiveTvAddonChannels(
    catalogs: List<LiveTvAddonCatalog>,
    previous: List<LiveTvChannel>,
    fetch: suspend (String) -> String,
): LiveTvAddonChannelsResult = coroutineScope {
    val permits = Semaphore(4)
    val answers = catalogs.map { catalog ->
        catalog to catalog.genres.map { genre -> async { loadPages(catalog, genre, permits, fetch) } }
    }.map { (catalog, pages) -> catalog to pages.awaitAll() }
    val failed = answers.filter { (_, pages) -> pages.any { it == null } }.map { (catalog, _) -> catalog }
    val failedManifests = failed.mapTo(HashSet()) { it.manifestUrl }
    val loaded = answers.flatMap { (_, pages) -> pages.flatMap { it.orEmpty() } }
    val kept = previous.filter { it.addon?.manifestUrl in failedManifests }
    LiveTvAddonChannelsResult(
        channels = (loaded + kept).distinctBy { it.id },
        failedAddonNames = failed.map { it.addonName }.distinct(),
    )
}

private suspend fun loadPages(
    catalog: LiveTvAddonCatalog,
    genre: String?,
    permits: Semaphore,
    fetch: suspend (String) -> String,
): List<LiveTvChannel>? {
    val channels = LinkedHashMap<String, LiveTvChannel>()
    var skip = 0
    repeat(MAX_PAGES) {
        val page = try {
            permits.withPermit {
                withTimeoutOrNull(CATALOG_TIMEOUT_MILLIS) {
                    parseLiveTvAddonChannels(
                        fetch(buildCatalogUrl(catalog.manifestUrl, catalog.type, catalog.catalogId, genre, null, skip)),
                        catalog,
                    )
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            InAppLogger.warn("LiveTvAddons", "catalog ${catalog.addonName}/${catalog.catalogId} failed: ${error::class.simpleName}")
            null
        } ?: return channels.values.toList().takeIf { it.isNotEmpty() }
        val before = channels.size
        page.forEach { channel -> if (channel.id !in channels) channels[channel.id] = channel }
        if (!catalog.supportsSkip || channels.size == before) return channels.values.toList()
        skip += page.size
    }
    return channels.values.toList()
}

/** "iptv:CNN.us@HD" carries the id TV guides use; "tmdb:123" does not. */
private val guideId = Regex("[A-Za-z0-9+&-]+\\.[A-Za-z]{2}(?:@[A-Za-z0-9]+)?")

internal fun parseLiveTvAddonChannels(payload: String, catalog: LiveTvAddonCatalog): List<LiveTvChannel> {
    val metas = (addonChannelsJson.parseToJsonElement(payload) as? JsonObject)?.get("metas") as? JsonArray ?: return emptyList()
    return metas.mapNotNull { element ->
        val item = element as? JsonObject ?: return@mapNotNull null
        val id = item.text("id") ?: return@mapNotNull null
        val name = item.text("name") ?: item.text("title") ?: return@mapNotNull null
        val type = item.text("type") ?: catalog.type
        val key = "${catalog.manifestUrl.hashCode().toUInt().toString(16)}:$type:$id".lineSequence().joinToString(" ")
        val genres = item.texts("genres") + item.texts("genre")
        val epgId = (item.text("tvgId") ?: item.text("epgId")) ?: id.substringAfterLast(':').takeIf(guideId::matches)
        val labels = (listOf(catalog.addonName, catalog.catalogName) + genres).joinToString(" ")
        LiveTvChannel(
            id = "addon:$key",
            name = name,
            // Never opened: [firstLiveTvAddonSource] replaces it.
            streamUrl = "nuvio-addon-channel://$key",
            logoUrl = item.text("logo") ?: item.text("poster"),
            group = catalog.addonName.trim(),
            playlistId = catalog.manifestUrl,
            playlistName = catalog.addonName,
            epgId = epgId,
            languages = guessLiveTvLanguages(
                name = name,
                group = labels,
                epgId = epgId,
                language = item.text("language"),
                country = item.text("country"),
            ),
            region = guessLiveTvRegion(name = name, group = labels, epgId = epgId, country = item.text("country")),
            addon = LiveTvAddonVideo(
                manifestUrl = catalog.manifestUrl,
                addonName = catalog.addonName,
                type = type,
                id = id,
                poster = item.text("poster") ?: item.text("background"),
            ),
        )
    }
}

private fun JsonObject.text(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotBlank)

private fun JsonObject.texts(key: String): List<String> = when (val value = this[key]) {
    is JsonArray -> value.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
    is JsonPrimitive -> listOfNotNull(value.contentOrNull)
    else -> emptyList()
}

/** The same item as the app's stream list takes it. */
internal fun LiveTvChannel.asAddonEvent(): LiveTvSportsAddonEvent? = addon?.let { video ->
    LiveTvSportsAddonEvent(
        addonName = video.addonName,
        type = video.type,
        id = video.id,
        name = name,
        poster = video.poster ?: logoUrl,
        landscape = false,
        teams = emptyList(),
        opensDetails = false,
        manifestUrl = video.manifestUrl,
    )
}

private suspend fun LiveTvChannel.playableStreams(): List<StreamItem> =
    asAddonEvent()?.let { LiveTvSportsStreamRepository.streams(it).streams }.orEmpty().filter { it.playsFromSportsHub }

/** The channel with each address its add-on gives, the sharpest first. */
internal suspend fun liveTvAddonSources(channel: LiveTvChannel): List<LiveTvChannel> =
    channel.playableStreams()
        .sortedByDescending { stream -> liveTvChannelTraits("${stream.name.orEmpty()} ${stream.description.orEmpty()}", null).quality }
        .mapNotNull { channel.resolvedTo(it) }

/** The channel with the first address that works out. */
internal suspend fun firstLiveTvAddonSource(channel: LiveTvChannel): LiveTvChannel {
    channel.playableStreams().forEach { stream -> channel.resolvedTo(stream)?.let { return it } }
    error("No playable source")
}

private suspend fun LiveTvChannel.resolvedTo(stream: StreamItem): LiveTvChannel? =
    YouTubeStreamResolver.Default.resolve(stream)?.let(::playing)

internal fun LiveTvChannel.playing(stream: StreamItem): LiveTvChannel? {
    val address = stream.playableDirectUrl ?: return null
    return copy(
        streamUrl = address,
        headers = stream.behaviorHints.proxyHeaders?.request.orEmpty(),
        streamType = stream.streamType,
        drm = stream.behaviorHints.clearKeys?.let(::clearKeyDrm),
    )
}

/** [value] is "kid:key,kid:key". */
private fun clearKeyDrm(value: String): PlaybackDrm? = value.split(',')
    .mapNotNull { pair -> pair.split(':').takeIf { it.size == 2 }?.let { it[0].trim() to it[1].trim() } }
    .toMap()
    .takeIf { it.isNotEmpty() }
    ?.let { PlaybackDrm(scheme = PlaybackDrmScheme.ClearKey, clearKeys = it) }

internal fun liveTvAddonSignature(catalogs: List<LiveTvAddonCatalog>): String =
    catalogs.joinToString("\n").let { "$ADDON_CHANNELS_FORMAT:${it.length}:${it.hashCode()}" }

@Serializable
internal data class LiveTvCachedAddonChannels(
    val signature: String,
    val savedAtMillis: Long,
    val channels: List<LiveTvCachedAddonChannel>,
)

@Serializable
internal data class LiveTvCachedAddonChannel(
    val id: String,
    val name: String,
    val streamUrl: String,
    val logoUrl: String? = null,
    val group: String? = null,
    val epgId: String? = null,
    val languages: List<String> = emptyList(),
    val region: String? = null,
    val addon: LiveTvAddonVideo,
)

internal object LiveTvAddonChannelStore {
    private const val PATH = "live_tv/addon_channels.json"

    fun load(): LiveTvCachedAddonChannels? = runCatching {
        AppFileCache.read(PATH)?.takeIf(String::isNotBlank)?.let { addonChannelsJson.decodeFromString<LiveTvCachedAddonChannels>(it) }
    }.getOrNull()

    fun save(signature: String, savedAtMillis: Long, channels: List<LiveTvChannel>) {
        runCatching {
            val saved = LiveTvCachedAddonChannels(signature, savedAtMillis, channels.mapNotNull { it.toCachedAddonChannel() })
            AppFileCache.write(PATH, addonChannelsJson.encodeToString(LiveTvCachedAddonChannels.serializer(), saved))
        }
    }
}

internal fun LiveTvChannel.toCachedAddonChannel(): LiveTvCachedAddonChannel? = addon?.let {
    LiveTvCachedAddonChannel(id, name, streamUrl, logoUrl, group, epgId, languages, region, it)
}

internal fun LiveTvCachedAddonChannel.toChannel(): LiveTvChannel = LiveTvChannel(
    id = id,
    name = name,
    streamUrl = streamUrl,
    logoUrl = logoUrl,
    group = group,
    playlistId = addon.manifestUrl,
    playlistName = addon.addonName,
    epgId = epgId,
    languages = languages,
    region = region,
    addon = addon,
)
