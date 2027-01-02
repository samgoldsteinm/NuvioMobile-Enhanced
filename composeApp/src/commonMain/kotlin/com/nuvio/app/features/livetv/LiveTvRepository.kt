package com.nuvio.app.features.livetv

import co.touchlab.kermit.Logger
import com.nuvio.app.features.addons.AddonRepository
import com.nuvio.app.features.addons.httpGetText
import com.nuvio.app.features.addons.httpRequestRaw
import com.nuvio.app.features.player.PlaybackDrm
import com.nuvio.app.features.player.PlaybackDrmRegistry
import com.nuvio.app.features.player.parseKodiDrm
import io.ktor.http.decodeURLQueryComponent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlin.random.Random
import kotlin.time.Clock

private const val FAILED_SOURCE_MILLIS = 15 * 60_000L
private const val WORKED_SOURCE_MILLIS = 3 * 24 * 60 * 60_000L
private const val MAX_WORKED_SOURCES = 200

object LiveTvRepository {
    private val log = Logger.withTag("LiveTvRepository")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val _uiState = MutableStateFlow(LiveTvUiState())
    val uiState: StateFlow<LiveTvUiState> = _uiState.asStateFlow()

    private var hasLoaded = false
    private var channelsRequested = false
    private var channelsSignature: String? = null
    private var refreshJob: Job? = null
    private var restoredEpg: LiveTvCachedEpg? = null
    private var epgJob: Job? = null
    private var detectedEpgUrls: List<String> = emptyList()
    private val epgGuideCache = mutableMapOf<String, LiveTvCachedEpgGuide>()

    private var ownChannels: List<LiveTvChannel> = emptyList()
    private var isOwnLoading = false
    private var ownError: String? = null

    private var addonChannels: List<LiveTvChannel> = emptyList()
    private var addonChannelsKey = ""
    private var addonCatalogs: List<LiveTvAddonCatalog>? = null
    private var addonSignature: String? = null
    private var addonsLoadedAtMillis = 0L
    private var isAddonsLoading = false
    private var addonError: String? = null
    private var addonRestoreJob: Job? = null
    private var addonJob: Job? = null

    private fun publishChannels(isLoading: Boolean = isOwnLoading, error: String? = null) {
        isOwnLoading = isLoading
        ownError = error
        publishAllChannels()
    }

    private fun clearOwnChannels() {
        ownChannels = emptyList()
        publishChannels(isLoading = false)
    }

    private fun publishAllChannels() {
        val channels = if (addonChannels.isEmpty()) ownChannels else ownChannels + addonChannels
        _uiState.value = _uiState.value.copy(
            channels = channels,
            isLoading = isOwnLoading || isAddonsLoading,
            errorMessage = listOfNotNull(
                ownError.takeUnless { it == NO_CHANNELS_MESSAGE && (channels.isNotEmpty() || isAddonsLoading) },
                addonError,
            ).joinToString("\n").ifBlank { null },
        )
    }

    /** Shows the add-on channels of last time at once, then follows the add-ons that are installed. */
    private fun followAddons() {
        addonRestoreJob = scope.launch {
            val saved = withContext(Dispatchers.Default) {
                LiveTvAddonChannelStore.load()?.let { it to it.channels.map(LiveTvCachedAddonChannel::toChannel) }
            } ?: return@launch
            if (saved.second.isEmpty()) return@launch
            addonSignature = saved.first.signature
            addonsLoadedAtMillis = saved.first.savedAtMillis
            setAddonChannels(prepared(saved.second))
            _uiState.value = _uiState.value.copy(hasAddonChannels = true)
            publishAllChannels()
            publishNavigationVisibility()
        }
        scope.launch {
            addonRestoreJob?.join()
            AddonRepository.uiState.collectLatest { state ->
                // Add-ons arrive one by one when the app starts, after an empty list.
                val isSettled = state.addons.isNotEmpty() && state.addons.none { it.enabled && it.manifest == null && it.isRefreshing }
                if (!isSettled) delay(ADDONS_SETTLE_MILLIS)
                val catalogs = withContext(Dispatchers.Default) { liveTvAddonCatalogs(state.addons) }
                if (catalogs == addonCatalogs) return@collectLatest
                addonCatalogs = catalogs
                _uiState.value = _uiState.value.copy(hasAddonChannels = catalogs.isNotEmpty())
                publishNavigationVisibility()
                loadAddonChannels(force = false)
            }
        }
    }

    private var covers: Map<String, String>? = null

    /** The channels with the covers that were found for them, ready to be shown. */
    private suspend fun prepared(channels: List<LiveTvChannel>): List<LiveTvChannel> = withContext(Dispatchers.Default) {
        val found = covers ?: LiveTvCoverStore.load().also { covers = it }
        val covered = if (found.isEmpty()) channels else channels.map { channel -> found[channel.id]?.let { channel.copy(logoUrl = it) } ?: channel }
        covered.forEach {
            it.traits
            it.label
        }
        covered
    }

    private suspend fun setAddonChannels(channels: List<LiveTvChannel>) {
        addonChannelsKey = withContext(Dispatchers.Default) {
            if (channels.isEmpty()) "" else "#a${channels.size}:${channels.map { it.id to it.name }.hashCode()}"
        }
        addonChannels = channels
    }

    private fun loadAddonChannels(force: Boolean) {
        val catalogs = addonCatalogs ?: return
        if (!channelsRequested && catalogs.isNotEmpty()) return
        val signature = liveTvAddonSignature(catalogs)
        val now = Clock.System.now().toEpochMilliseconds()
        addonJob?.cancel()
        if (!force && signature == addonSignature && now - addonsLoadedAtMillis in 0 until ADDON_CHANNELS_TTL_MILLIS) {
            if (isAddonsLoading) {
                isAddonsLoading = false
                publishAllChannels()
            }
            return
        }
        isAddonsLoading = catalogs.isNotEmpty()
        publishAllChannels()
        addonJob = scope.launch {
            val previous = addonChannels
            var shownAt = now
            val showArrived: suspend (List<LiveTvChannel>) -> Unit = { arrived ->
                val time = Clock.System.now().toEpochMilliseconds()
                if (arrived.size > addonChannels.size && time - shownAt >= ADDON_ARRIVED_SHOW_MILLIS) {
                    val shown = prepared(arrived.withoutSharedLogos().distinctBy { it.id })
                    withContext(Dispatchers.Main) {
                        addonChannels = shown
                        publishAllChannels()
                    }
                    shownAt = Clock.System.now().toEpochMilliseconds()
                }
            }
            val result = withContext(Dispatchers.Default) { loadLiveTvAddonChannels(catalogs, previous, showArrived, ::httpGetText) }
            val loaded = prepared(result.channels)
            setAddonChannels(loaded)
            isAddonsLoading = false
            addonError = result.failedAddonNames.takeIf { it.isNotEmpty() }
                ?.let { "Some add-ons did not send all their channels: ${it.joinToString()}" }
            // One that failed is asked again the next time.
            addonSignature = signature.takeIf { result.failedAddonNames.isEmpty() }
            addonsLoadedAtMillis = now
            publishAllChannels()
            withContext(Dispatchers.Default) {
                LiveTvAddonChannelStore.save(addonSignature.orEmpty(), now, loaded)
            }
            if (loaded != previous || !isOwnLoading && _uiState.value.epgPrograms.isEmpty()) refreshEpg(force = false)
        }
    }

    fun ensureLoaded() {
        if (hasLoaded) return
        hasLoaded = true
        val playlists = loadSavedPlaylists()
        _uiState.value = LiveTvUiState(
            playlistUrl = playlists.firstEnabledUrlSource(),
            playlists = playlists,
            stalkerSettings = LiveTvStorage.loadStalkerSettings(),
            xtreamSettings = LiveTvStorage.loadXtreamSettings(),
            favoriteChannelIds = loadFavoriteChannelIds(),
            lastWatchedChannelId = LiveTvStorage.loadLastWatchedChannelId(),
            recentChannelIds = loadRecentChannelIds(),
            isChannelGridEnabled = LiveTvStorage.loadChannelViewMode() == "grid",
            channelLanguage = LiveTvStorage.loadChannelLanguage().orEmpty(),
            channelRegion = LiveTvStorage.loadChannelRegion().orEmpty(),
            guideSize = LiveTvGuideSize.fromCode(LiveTvStorage.loadGuideSize()),
            toggledChannelGroups = LiveTvStorage.loadToggledChannelGroupsBlob().orEmpty().lineSequence().filter(String::isNotBlank).toSet(),
            // Each line starts with "=", so the empty key of channels without a category is kept.
            hiddenChannelGroups = LiveTvStorage.loadHiddenChannelGroupsBlob().orEmpty().lineSequence()
                .filter { it.startsWith('=') }.map { it.drop(1) }.toSet(),
            isNavigationEnabled = LiveTvStorage.loadNavigationEnabled() ?: true,
            epgSources = decodeEpgSources(LiveTvStorage.loadEpgSourcesBlob().orEmpty()),
            isEpgAutoDetectEnabled = LiveTvStorage.loadEpgAutoDetectEnabled() ?: true,
        )
        publishNavigationVisibility()
        followAddons()
    }

    fun ensureChannelsLoaded() {
        ensureLoaded()
        if (channelsRequested) return
        channelsRequested = true
        loadAddonChannels(force = false)
        val state = _uiState.value
        if (!state.hasOwnSource) {
            scope.launch {
                addonRestoreJob?.join()
                restoredEpg = withContext(Dispatchers.Default) { LiveTvCacheStore.loadEpg() }
                refreshEpg(force = false)
            }
            return
        }
        val signature = liveTvChannelSourceSignature(state)
        publishChannels(isLoading = true)
        refreshJob = scope.launch {
            // The saved guide was matched to the add-on channels as well.
            addonRestoreJob?.join()
            val cachedChannels = withContext(Dispatchers.Default) {
                LiveTvCacheStore.loadChannels()
            }
                ?.takeIf { it.signature == signature && it.channels.isNotEmpty() }
            if (cachedChannels != null && liveTvChannelSourceSignature(_uiState.value) == signature) {
                detectedEpgUrls = cachedChannels.epgUrls
                channelsSignature = signature
                ownChannels = prepared(cachedChannels.channels)
                publishChannels(isLoading = false)
                restoredEpg = withContext(Dispatchers.Default) { LiveTvCacheStore.loadEpg() }
                refreshEpg(force = false)
                return@launch
            }
            restoredEpg = withContext(Dispatchers.Default) { LiveTvCacheStore.loadEpg() }
            refreshOwnChannels()
        }
    }

    fun savePlaylistUrl(url: String) {
        ensureLoaded()
        val normalized = url.trim()
        val playlists = if (normalized.isBlank()) {
            emptyList()
        } else {
            listOf(createUrlPlaylist(normalized))
        }
        persistPlaylists(playlists)
        _uiState.value = _uiState.value.copy(
            playlistUrl = playlists.firstEnabledUrlSource(),
            playlists = playlists,
        )
        clearOwnChannels()
        publishNavigationVisibility()
        if (playlists.isNotEmpty()) {
            refreshOwnChannels()
        }
    }

    fun addPlaylistUrl(url: String) {
        addPlaylistUrl(name = null, url = url)
    }

    fun addPlaylistUrl(name: String?, url: String) {
        ensureLoaded()
        val normalized = url.trim()
        if (normalized.isBlank()) return

        val current = _uiState.value.playlists
        if (current.any { it.type == LiveTvPlaylistType.Url && it.source.equals(normalized, ignoreCase = true) }) {
            return
        }

        val playlists = current + createUrlPlaylist(normalized, name)
        persistPlaylists(playlists)
        _uiState.value = _uiState.value.copy(
            playlistUrl = playlists.firstEnabledUrlSource(),
            playlists = playlists,
            errorMessage = null,
        )
        publishNavigationVisibility()
        refreshOwnChannels()
    }

    fun addLocalPlaylist(fileName: String?, content: String) {
        addLocalPlaylist(name = null, fileName = fileName, content = content)
    }

    fun addLocalPlaylist(name: String?, fileName: String?, content: String) {
        ensureLoaded()
        val normalizedContent = content.trim()
        if (normalizedContent.isBlank()) return

        val fallbackName = name?.trim()?.takeIf(String::isNotBlank)
            ?: fileName
                ?.let { file -> file.substringBeforeLast('.', missingDelimiterValue = file) }
                ?.trim()
                ?.takeIf(String::isNotBlank)
            ?: "Local playlist"
        val playlist = LiveTvPlaylist(
            id = stablePlaylistId("local:${fallbackName}:${normalizedContent.hashCode()}:${Random.nextInt()}", _uiState.value.playlists.size),
            name = fallbackName,
            type = LiveTvPlaylistType.LocalFile,
            source = normalizedContent,
            isEnabled = true,
        )
        val playlists = _uiState.value.playlists + playlist
        persistPlaylists(playlists)
        _uiState.value = _uiState.value.copy(
            playlistUrl = playlists.firstEnabledUrlSource(),
            playlists = playlists,
            errorMessage = null,
        )
        publishNavigationVisibility()
        refreshOwnChannels()
    }

    fun updatePlaylist(playlistId: String, name: String, source: String) {
        ensureLoaded()
        val current = _uiState.value.playlists
        val existing = current.firstOrNull { it.id == playlistId } ?: return
        val normalizedName = name.trim().ifBlank { existing.name }
        val normalizedSource = source.trim()
        if (normalizedSource.isBlank()) return
        if (existing.type == LiveTvPlaylistType.Url && current.any {
                it.id != playlistId &&
                    it.type == LiveTvPlaylistType.Url &&
                    it.source.equals(normalizedSource, ignoreCase = true)
            }
        ) {
            return
        }

        val playlists = current.map { playlist ->
            if (playlist.id == playlistId) {
                playlist.copy(
                    name = normalizedName,
                    source = normalizedSource,
                )
            } else {
                playlist
            }
        }
        persistPlaylists(playlists)
        _uiState.value = _uiState.value.copy(
            playlistUrl = playlists.firstEnabledUrlSource(),
            playlists = playlists,
            errorMessage = null,
        )
        publishNavigationVisibility()
        refreshOwnChannels()
    }

    fun removePlaylist(playlistId: String) {
        ensureLoaded()
        val playlists = _uiState.value.playlists.filterNot { it.id == playlistId }
        persistPlaylists(playlists)
        _uiState.value = _uiState.value.copy(
            playlistUrl = playlists.firstEnabledUrlSource(),
            playlists = playlists,
        )
        clearOwnChannels()
        publishNavigationVisibility()
        if (playlists.any { it.isEnabled }) {
            refreshOwnChannels()
        }
    }

    fun setPlaylistEnabled(playlistId: String, isEnabled: Boolean) {
        ensureLoaded()
        val current = _uiState.value.playlists
        if (current.none { it.id == playlistId }) return

        val playlists = current.map { playlist ->
            if (playlist.id == playlistId) {
                playlist.copy(isEnabled = isEnabled)
            } else {
                playlist
            }
        }
        persistPlaylists(playlists)
        _uiState.value = _uiState.value.copy(
            playlistUrl = playlists.firstEnabledUrlSource(),
            playlists = playlists,
        )
        clearOwnChannels()
        publishNavigationVisibility()
        if (playlists.any { it.isEnabled }) {
            refreshOwnChannels()
        }
    }

    fun setNavigationEnabled(enabled: Boolean) {
        ensureLoaded()
        if (_uiState.value.isNavigationEnabled == enabled) return

        LiveTvStorage.saveNavigationEnabled(enabled)
        _uiState.value = _uiState.value.copy(isNavigationEnabled = enabled)
        publishNavigationVisibility()
    }

    fun saveStalkerSettings(settings: LiveTvStalkerSettings) {
        ensureLoaded()
        val normalized = settings.copy(
            portalUrl = settings.portalUrl.trim().trimEnd('/'),
            macAddress = settings.macAddress.trim().uppercase(),
            username = settings.username.trim(),
            password = settings.password.trim(),
        )
        LiveTvStorage.saveStalkerSettings(normalized)
        _uiState.value = _uiState.value.copy(stalkerSettings = normalized, errorMessage = null)
        publishNavigationVisibility()
        refreshOwnChannels()
    }

    fun saveXtreamSettings(settings: LiveTvXtreamSettings) {
        ensureLoaded()
        val normalized = settings.copy(
            serverUrl = settings.serverUrl.trim().trimEnd('/').substringBefore("/player_api.php").trimEnd('/'),
            username = settings.username.trim(),
            password = settings.password.trim(),
        )
        LiveTvStorage.saveXtreamSettings(normalized)
        _uiState.value = _uiState.value.copy(xtreamSettings = normalized, errorMessage = null)
        publishNavigationVisibility()
        refreshOwnChannels()
    }

    fun removeStalker() = saveStalkerSettings(LiveTvStalkerSettings())
    fun removeXtream() = saveXtreamSettings(LiveTvXtreamSettings())

    fun reloadChannels() {
        refresh()
    }

    fun reloadEpg() {
        refreshEpg(force = true)
    }

    suspend fun prepareForPlayback(channel: LiveTvChannel): LiveTvChannel {
        val playable = when {
            channel.addon != null -> firstLiveTvAddonSource(channel)
            channel.stalkerCommand.isNullOrBlank() -> channel
            else -> preparePortalChannelForPlayback(channel, _uiState.value.stalkerSettings)
        }
        PlaybackDrmRegistry.register(playable.streamUrl, playable.drm)
        return playable
    }

    /**
     * The best source of a channel, under the channel's own name. The player takes the next one from
     * [LiveTvChannelSessions] when it fails. Null when no source gives an address in time.
     */
    suspend fun prepareToOpen(channel: LiveTvChannel): LiveTvChannel? {
        val session = LiveTvChannelSession(channel, workedSourceIds(), failedSourceIds(), answers = ::sourceAnswers, prepare = ::readySources)
        LiveTvChannelSessions.remember(session)
        return session.next()?.playable
    }

    private suspend fun sourceAnswers(source: LiveTvReadySource): Boolean {
        val channel = source.playable
        val isPlaylist = isPlaylistAddress(channel.streamUrl)
        if (!isPlaylist && channel.addon == null) return true
        val answer = httpRequestRaw(if (isPlaylist) "GET" else "HEAD", channel.streamUrl, channel.headers, body = "")
        return isLiveAnswer(answer.status, if (isPlaylist) answer.body else null)
    }

    private suspend fun readySources(source: LiveTvChannel): List<LiveTvReadySource> {
        val from = source.playlistName.orEmpty().ifBlank { source.name }
        val playable = if (source.addon != null) liveTvAddonSources(source) else listOf(prepareForPlayback(source))
        return playable.map { found ->
            PlaybackDrmRegistry.register(found.streamUrl, found.drm)
            LiveTvReadySource(source.id, from, found)
        }
    }

    private val failedSources = mutableMapOf<String, Long>()

    private fun failedSourceIds(): Set<String> {
        val now = Clock.System.now().toEpochMilliseconds()
        failedSources.entries.removeAll { now - it.value > FAILED_SOURCE_MILLIS }
        return failedSources.keys.toSet()
    }

    private fun workedSourceIds(): Set<String> = loadWorkedSources().keys

    private fun loadWorkedSources(): Map<String, Long> {
        val now = Clock.System.now().toEpochMilliseconds()
        return LiveTvStorage.loadWorkedSourcesBlob().orEmpty().lineSequence().mapNotNull { line ->
            val savedAt = line.substringBefore(' ').toLongOrNull() ?: return@mapNotNull null
            (line.substringAfter(' ') to savedAt).takeIf { now - savedAt in 0 until WORKED_SOURCE_MILLIS }
        }.toMap()
    }

    internal fun markSourceFailed(sourceId: String) {
        failedSources[sourceId] = Clock.System.now().toEpochMilliseconds()
        val worked = loadWorkedSources()
        if (sourceId in worked) saveWorkedSources(worked - sourceId)
    }

    /** Starts with this source for the next few days, because a better one did not play. */
    internal fun markSourceWorked(channel: LiveTvChannel, sourceId: String) {
        failedSources.remove(sourceId)
        val worked = loadWorkedSources()
        if (sourceId in worked) return
        val sameChannel = channel.sources.mapTo(HashSet()) { it.id }
        saveWorkedSources(worked.filterKeys { it !in sameChannel } + (sourceId to Clock.System.now().toEpochMilliseconds()))
    }

    private fun saveWorkedSources(sources: Map<String, Long>) {
        LiveTvStorage.saveWorkedSourcesBlob(
            sources.entries.sortedByDescending { it.value }.take(MAX_WORKED_SOURCES).joinToString("\n") { "${it.value} ${it.key}" },
        )
    }

    fun refresh() {
        ensureLoaded()
        channelsRequested = true
        loadAddonChannels(force = true)
        refreshOwnChannels()
    }

    private fun refreshOwnChannels() {
        if (!channelsRequested) {
            channelsRequested = true
            loadAddonChannels(force = false)
        }
        val currentState = _uiState.value
        val playlists = currentState.playlists
        if (!currentState.hasOwnSource) {
            refreshJob?.cancel()
            _uiState.value = _uiState.value.copy(
                playlistUrl = "",
                playlists = emptyList(),
            )
            clearOwnChannels()
            publishNavigationVisibility()
            refreshEpg(force = false)
            return
        }

        val enabledPlaylists = playlists.filter { it.isEnabled }
        val hasEnabledPortal = (currentState.xtreamSettings.isConfigured && currentState.xtreamSettings.isEnabled) ||
            (currentState.stalkerSettings.isConfigured && currentState.stalkerSettings.isEnabled)
        if (enabledPlaylists.isEmpty() && !hasEnabledPortal) {
            _uiState.value = _uiState.value.copy(
                playlistUrl = "",
                playlists = playlists,
            )
            refreshJob?.cancel()
            clearOwnChannels()
            refreshEpg(force = false)
            return
        }

        val signature = liveTvChannelSourceSignature(currentState)
        publishChannels(isLoading = true)
        refreshJob?.cancel()
        refreshJob = scope.launch {
            val loadedChannels = mutableListOf<LiveTvChannel>()
            val failedPlaylistNames = mutableListOf<String>()
            val playlistEpgUrls = mutableListOf<String>()

            val playlistResults = enabledPlaylists.map { playlist ->
                async {
                    runCatching {
                        val payload = when (playlist.type) {
                            LiveTvPlaylistType.Url -> httpGetText(playlist.source)
                            LiveTvPlaylistType.LocalFile -> playlist.source
                        }
                        withContext(Dispatchers.Default) {
                            parseM3uEpgUrls(payload) to parseM3uPlaylist(payload, playlist)
                        }
                    }
                }
            }
            val xtreamResult = if (currentState.xtreamSettings.isConfigured && currentState.xtreamSettings.isEnabled) {
                async { runCatching { withContext(Dispatchers.Default) { fetchXtreamChannels(currentState.xtreamSettings) } } }
            } else {
                null
            }
            val stalkerResult = if (currentState.stalkerSettings.isConfigured && currentState.stalkerSettings.isEnabled) {
                async { runCatching { withContext(Dispatchers.Default) { fetchStalkerChannels(currentState.stalkerSettings) } } }
            } else {
                null
            }

            enabledPlaylists.zip(playlistResults.awaitAll()).forEach { (playlist, result) ->
                result.fold(
                    onSuccess = { (epgUrls, channels) ->
                        playlistEpgUrls += epgUrls
                        loadedChannels += channels
                    },
                    onFailure = { error ->
                        if (error is CancellationException) throw error
                        failedPlaylistNames += playlist.name
                        log.w(error) { "Failed to load live TV playlist ${playlist.name}" }
                    },
                )
            }

            xtreamResult?.await()?.fold(
                onSuccess = { loadedChannels += it },
                onFailure = { error ->
                    if (error is CancellationException) throw error
                    failedPlaylistNames += "Xtream"
                    log.w(error) { "Failed to load Xtream provider" }
                },
            )
            stalkerResult?.await()?.fold(
                onSuccess = { loadedChannels += it },
                onFailure = { error ->
                    if (error is CancellationException) throw error
                    failedPlaylistNames += "Stalker Portal"
                    log.w(error) { "Failed to load Stalker provider" }
                },
            )

            val distinctChannels = withContext(Dispatchers.Default) { loadedChannels.distinctBy { it.streamUrl } }
            val fetchedChannels = runCatching {
                withContext(Dispatchers.Default) { loadPublicLiveTvLanguages(distinctChannels) }
            }.getOrElse { error ->
                if (error is CancellationException) throw error
                log.w(error) { "Failed to load channel languages" }
                distinctChannels
            }
            val previousChannels = ownChannels
            val keepPrevious = fetchedChannels.isEmpty() &&
                failedPlaylistNames.isNotEmpty() &&
                previousChannels.isNotEmpty() &&
                channelsSignature == signature
            val channels = if (keepPrevious) previousChannels else fetchedChannels
            _uiState.value = _uiState.value.copy(
                playlistUrl = playlists.firstEnabledUrlSource(),
                playlists = playlists,
            )
            ownChannels = prepared(channels)
            publishChannels(
                isLoading = false,
                error = when {
                    channels.isEmpty() && failedPlaylistNames.isNotEmpty() -> "Playlist could not be loaded."
                    channels.isEmpty() -> NO_CHANNELS_MESSAGE
                    failedPlaylistNames.isNotEmpty() -> "Some playlists could not be loaded: ${failedPlaylistNames.joinToString()}"
                    else -> null
                },
            )
            if (!keepPrevious) {
                val channelsChanged = previousChannels.isNotEmpty() &&
                    withContext(Dispatchers.Default) { previousChannels != fetchedChannels }
                if (channelsChanged) restoredEpg = null
                detectedEpgUrls = playlistEpgUrls.distinct()
                channelsSignature = signature
                if (fetchedChannels.isNotEmpty()) {
                    val epgUrls = detectedEpgUrls
                    val savedAt = Clock.System.now().toEpochMilliseconds()
                    withContext(Dispatchers.Default) {
                        LiveTvCacheStore.saveChannels(signature, savedAt, epgUrls, fetchedChannels)
                    }
                }
            }
            refreshEpg(force = false)
        }
    }

    fun addEpgSource(name: String?, url: String) {
        ensureLoaded()
        val normalized = url.trim()
        if (normalized.isBlank()) return
        // Adding the address of a removed playlist guide brings it back.
        val current = _uiState.value.epgSources.filterNot { it.isRemovedPlaylistGuide && it.url.equals(normalized, ignoreCase = true) }
        if (current.any { it.url.equals(normalized, ignoreCase = true) }) return
        val source = LiveTvEpgSource(
            id = stableEpgSourceId(normalized, current.size),
            name = name?.trim()?.takeIf(String::isNotBlank) ?: epgSourceNameFromUrl(normalized),
            url = normalized,
        )
        updateEpgSources(current + source)
    }

    private val _guideSearch = MutableStateFlow(LiveTvGuideSearch())
    val guideSearch: StateFlow<LiveTvGuideSearch> = _guideSearch.asStateFlow()

    /** Looks through free public guides for the shown channels that have no programs, and adds the ones that help. */
    fun findGuides() {
        ensureLoaded()
        if (_guideSearch.value.isSearching) return
        _guideSearch.value = LiveTvGuideSearch(isSearching = true)
        scope.launch {
            val result = try {
                searchGuides()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                log.w(error) { "Failed to look for guides" }
                LiveTvGuideSearchResult.Failed
            }
            _guideSearch.value = LiveTvGuideSearch(result = result)
        }
    }

    private val _coverSearch = MutableStateFlow(LiveTvCoverSearch())
    val coverSearch: StateFlow<LiveTvCoverSearch> = _coverSearch.asStateFlow()

    /** Looks in a free public list of TV logos for the channels that have no picture of their own. */
    fun findCovers() {
        ensureLoaded()
        if (_coverSearch.value.isSearching) return
        _coverSearch.value = LiveTvCoverSearch(isSearching = true)
        scope.launch {
            val result = try {
                searchCovers()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                log.w(error) { "Failed to look for covers" }
                LiveTvCoverSearchResult.Failed
            }
            _coverSearch.value = LiveTvCoverSearch(result = result)
        }
    }

    private suspend fun searchCovers(): LiveTvCoverSearchResult {
        val state = _uiState.value
        val found = withContext(Dispatchers.Default) {
            val channels = state.channels.mergedLiveTvChannels().channels
            val own = LiveTvOwnCovers(channels.withEverySource())
            if (channels.all { own.has(it.sources.first()) }) return@withContext null
            parseFreeLogos(httpGetText(FREE_LOGOS_URL)).findCovers(channels, state.channelRegion.substringBefore(','))
        } ?: return LiveTvCoverSearchResult.NothingMissing
        if (found.coveredCount == 0) return LiveTvCoverSearchResult.NothingFound
        val all = covers.orEmpty() + found.covers
        covers = all
        withContext(Dispatchers.Default) { LiveTvCoverStore.save(all) }
        ownChannels = prepared(ownChannels)
        addonChannels = prepared(addonChannels)
        publishAllChannels()
        return LiveTvCoverSearchResult.Found(found.coveredCount, found.missingCount)
    }

    private suspend fun searchGuides(): LiveTvGuideSearchResult = withContext(Dispatchers.Default) {
        val state = _uiState.value
        val missing = state.channels.mergedLiveTvChannels().filteredBy(state.channelLanguage, state.channelRegion).merged.channels
            .filter { channel -> channel.sources.all { state.epgPrograms[it.id].isNullOrEmpty() } }
        if (missing.isEmpty()) return@withContext LiveTvGuideSearchResult.NothingMissing
        val finder = LiveTvGuideFinder(
            wishes = missing.map(LiveTvChannel::guideWish),
            listed = parseFreeGuideListing(httpGetText(FREE_GUIDE_LISTING_URL), ::normalizeEpgChannelName, ::liveTvRegionLabel),
            knownUrls = state.epgSources.mapTo(HashSet()) { it.url } + detectedEpgUrls,
        )
        val wanted = LiveTvWantedPrograms(state.channels)
        val nowMillis = Clock.System.now().toEpochMilliseconds()
        val loaded = HashMap<String, LiveTvCachedEpgGuide>()
        val found = finder.find(onTry = { guide -> _guideSearch.value = LiveTvGuideSearch(isSearching = true, currentGuide = guide.name) }) { free ->
            val guide = fetchXmltvGuide(free.url, nowMillis, wanted)
            val programs = matchEpgToChannels(missing.flatMap { it.sources }, listOf(guide))
            loaded[free.url] = LiveTvCachedEpgGuide(guide, nowMillis, wanted)
            missing.filter { channel -> channel.sources.any { it.id in programs } }.mapTo(HashSet()) { it.id }
        }
        if (found.guides.isEmpty()) return@withContext if (found.allFailed) LiveTvGuideSearchResult.Failed else LiveTvGuideSearchResult.NothingFound
        withContext(Dispatchers.Main) {
            // Already downloaded, so showing them does not load them again.
            found.guides.forEach { free -> loaded[free.url]?.let { epgGuideCache["xmltv:${free.url}"] = it } }
            val current = _uiState.value.epgSources
            val added = found.guides.filter { free -> current.none { it.url == free.url } }
                .map { LiveTvEpgSource(id = "found:${it.url.hashCode().toUInt().toString(16)}", name = it.name, url = it.url) }
            updateEpgSources(current + added)
        }
        LiveTvGuideSearchResult.Found(found.guides.size, found.channelCount)
    }

    fun removeEpgSource(sourceId: String) {
        ensureLoaded()
        val current = _uiState.value.epgSources
        val removed = current.firstOrNull { it.id == sourceId } ?: return
        val rest = current - removed
        // A playlist can name the same guide, and removed has to mean gone.
        updateEpgSources(if (removed.url in detectedEpgUrls) rest + removedPlaylistGuide(removed.url, removed.name) else rest)
    }

    private val _playlistGuides = MutableStateFlow<List<LiveTvPlaylistGuide>>(emptyList())

    /** The guides that came with the playlists and portals, also the removed ones. */
    val playlistGuides: StateFlow<List<LiveTvPlaylistGuide>> = _playlistGuides.asStateFlow()

    private val _guideUses = MutableStateFlow<Map<String, LiveTvGuideUse>>(emptyMap())

    /** What each guide is worth, by its address or [LiveTvPlaylistGuide.key]. A guide that is still loading is not in it. */
    val guideUses: StateFlow<Map<String, LiveTvGuideUse>> = _guideUses.asStateFlow()

    fun setPlaylistGuideRemoved(guide: LiveTvPlaylistGuide, isRemoved: Boolean) {
        ensureLoaded()
        val rest = _uiState.value.epgSources.filterNot { it.isRemovedPlaylistGuide && it.url == guide.key }
        updateEpgSources(if (isRemoved) rest + removedPlaylistGuide(guide.key, guide.name) else rest)
    }

    private fun removedPlaylistGuide(key: String, name: String) =
        LiveTvEpgSource(id = "off:${key.hashCode().toUInt().toString(16)}", name = name, url = key, isEnabled = false)

    private fun findPlaylistGuides(state: LiveTvUiState): List<LiveTvPlaylistGuide> {
        if (!state.isEpgAutoDetectEnabled) return emptyList()
        val removed = state.epgSources.filter { it.isRemovedPlaylistGuide }.mapTo(HashSet()) { it.url }
        // One address is one guide, also when the user added it as well.
        val own = state.epgSources.filterNot { it.isRemovedPlaylistGuide }.mapTo(HashSet()) { it.url }
        return buildList {
            detectedEpgUrls.distinct().filter { it !in own }.forEach { add(LiveTvPlaylistGuide(it, epgSourceNameFromUrl(it), it in removed)) }
            if (state.xtreamSettings.isConfigured && state.xtreamSettings.isEnabled && xtreamEpgUrl(state.xtreamSettings) !in own) {
                add(LiveTvPlaylistGuide(XTREAM_GUIDE_KEY, "Xtream", XTREAM_GUIDE_KEY in removed))
            }
            if (state.stalkerSettings.isConfigured && state.stalkerSettings.isEnabled) {
                add(LiveTvPlaylistGuide(STALKER_GUIDE_KEY, "Stalker Portal", STALKER_GUIDE_KEY in removed))
            }
        }
    }

    fun setEpgSourceEnabled(sourceId: String, isEnabled: Boolean) {
        ensureLoaded()
        val current = _uiState.value.epgSources
        if (current.none { it.id == sourceId }) return
        updateEpgSources(current.map { source -> if (source.id == sourceId) source.copy(isEnabled = isEnabled) else source })
    }

    fun setEpgAutoDetectEnabled(enabled: Boolean) {
        ensureLoaded()
        if (_uiState.value.isEpgAutoDetectEnabled == enabled) return
        LiveTvStorage.saveEpgAutoDetectEnabled(enabled)
        _uiState.value = _uiState.value.copy(isEpgAutoDetectEnabled = enabled)
        refreshEpg(force = false)
    }

    fun refreshEpg(force: Boolean = true) {
        ensureLoaded()
        val state = _uiState.value
        val requests = buildEpgRequests(state)
        _playlistGuides.value = findPlaylistGuides(state)
        epgJob?.cancel()
        epgGuideCache.keys.retainAll(requests.map { it.cacheKey }.toSet())
        val keys = requests.mapTo(HashSet()) { it.guideKey }
        _guideUses.value = _guideUses.value.filterKeys(keys::contains)
        if (state.channels.isEmpty() || requests.isEmpty()) {
            _guideUses.value = emptyMap()
            _uiState.value = state.copy(
                epgPrograms = emptyMap(),
                isEpgLoading = false,
                epgErrorMessage = null,
            )
            return
        }

        if (!force && applyRestoredEpg()) return
        val epgSignature = liveTvEpgSignature(state, requests) + addonChannelsKey

        _uiState.value = state.copy(
            // The guide of last time is shown until the new one is there.
            epgPrograms = state.epgPrograms.ifEmpty { restoredEpg?.programs.orEmpty() },
            isEpgLoading = true,
            epgErrorMessage = null,
        )
        epgJob = scope.launch {
            val wanted = withContext(Dispatchers.Default) { LiveTvWantedPrograms(state.channels) }
            val turns = Semaphore(EPG_GUIDES_AT_ONCE)
            val nowMillis = Clock.System.now().toEpochMilliseconds()
            val guides = mutableListOf<Pair<String, LiveTvEpgGuide>>()
            val failedUses = mutableMapOf<String, LiveTvGuideUse>()
            val failedGuideNames = mutableListOf<String>()
            val results = requests.map { request ->
                val cached = epgGuideCache[request.cacheKey]
                    ?.takeIf { !force && nowMillis - it.loadedAtMillis < LIVE_TV_EPG_CACHE_TTL_MILLIS && it.wanted.covers(wanted) }
                if (cached != null) {
                    async { Result.success(cached.guide) }
                } else {
                    async { runCatching { turns.withPermit { withContext(Dispatchers.Default) { request.load(nowMillis, wanted) } } } }
                }
            }.awaitAll()
            requests.zip(results).forEach { (request, result) ->
                result.fold(
                    onSuccess = { guide ->
                        if (epgGuideCache[request.cacheKey]?.guide !== guide) {
                            epgGuideCache[request.cacheKey] = LiveTvCachedEpgGuide(guide, nowMillis, wanted)
                        }
                        guides += request.guideKey to guide
                    },
                    onFailure = { error ->
                        if (error is CancellationException) throw error
                        failedGuideNames += request.label
                        failedUses[request.guideKey] = LiveTvGuideUse(isFailed = true)
                        log.w(error) { "Failed to load live TV guide ${request.label}" }
                    },
                )
            }
            val channels = _uiState.value.channels
            val (programs, uses) = withContext(Dispatchers.Default) {
                val matched = matchEpgToChannels(channels, guides.map { it.second })
                matched to liveTvGuideUses(channels, guides, matched) + failedUses
            }
            _guideUses.value = uses
            _uiState.value = _uiState.value.copy(
                epgPrograms = programs,
                isEpgLoading = false,
                epgErrorMessage = if (failedGuideNames.isNotEmpty()) {
                    "Some guides could not be loaded: ${failedGuideNames.joinToString()}"
                } else {
                    null
                },
            )
            if (programs.isNotEmpty()) {
                val saved = LiveTvCachedEpg(epgSignature, nowMillis, programs, uses)
                restoredEpg = saved
                withContext(Dispatchers.Default) { LiveTvCacheStore.saveEpg(saved) }
            }
        }
    }

    private fun applyRestoredEpg(): Boolean {
        val state = _uiState.value
        val restored = restoredEpg ?: return false
        if (state.channels.isEmpty()) return false
        val requests = buildEpgRequests(state)
        if (requests.isEmpty()) return false
        if (restored.signature != liveTvEpgSignature(state, requests) + addonChannelsKey) return false
        if (Clock.System.now().toEpochMilliseconds() - restored.savedAtMillis >= LIVE_TV_EPG_CACHE_TTL_MILLIS) return false
        _guideUses.value = restored.guideUses
        _uiState.value = state.copy(
            epgPrograms = restored.programs,
            isEpgLoading = false,
            epgErrorMessage = null,
        )
        return true
    }

    private fun buildEpgRequests(state: LiveTvUiState): List<LiveTvEpgRequest> {
        val urls = linkedMapOf<String, String>()
        var xtreamUrl: String? = null
        val (found, own) = state.epgSources.filter { it.isEnabled }.partition { it.isFound }
        own.forEach { source -> urls.getOrPut(source.url) { source.name } }
        // Turned off is off, also for a playlist that names the same guide.
        val off = state.epgSources.filterNot { it.isEnabled }.mapTo(HashSet()) { it.url }
        if (state.isEpgAutoDetectEnabled) {
            detectedEpgUrls.filter { it !in off }.forEach { url -> urls.getOrPut(url) { epgSourceNameFromUrl(url) } }
            if (state.xtreamSettings.isConfigured && state.xtreamSettings.isEnabled && XTREAM_GUIDE_KEY !in off) {
                xtreamUrl = xtreamEpgUrl(state.xtreamSettings).takeIf { it !in off && it !in urls }
                xtreamUrl?.let { urls[it] = "Xtream" }
            }
        }
        found.forEach { source -> urls.getOrPut(source.url) { source.name } }
        return buildList {
            urls.forEach { (url, label) ->
                val guideKey = if (url == xtreamUrl) XTREAM_GUIDE_KEY else url
                add(LiveTvEpgRequest(cacheKey = "xmltv:$url", guideKey = guideKey, label = label) { nowMillis, wanted -> fetchXmltvGuide(url, nowMillis, wanted) })
            }
            val stalkerSettings = state.stalkerSettings
            if (state.isEpgAutoDetectEnabled && stalkerSettings.isConfigured && stalkerSettings.isEnabled && STALKER_GUIDE_KEY !in off) {
                add(
                    LiveTvEpgRequest(
                        cacheKey = "stalker:${stalkerSettings.portalUrl}:${stalkerSettings.macAddress}",
                        guideKey = STALKER_GUIDE_KEY,
                        label = "Stalker Portal",
                    ) { nowMillis, _ ->
                        fetchStalkerEpgGuide(
                            settings = stalkerSettings,
                            windowStartMillis = nowMillis - LIVE_TV_EPG_PAST_WINDOW_MILLIS,
                            windowEndMillis = nowMillis + LIVE_TV_EPG_FUTURE_WINDOW_MILLIS,
                        )
                    },
                )
            }
        }
    }

    private fun updateEpgSources(sources: List<LiveTvEpgSource>) {
        LiveTvStorage.saveEpgSourcesBlob(encodeEpgSources(sources))
        _uiState.value = _uiState.value.copy(epgSources = sources)
        refreshEpg(force = false)
    }

    fun toggleFavoriteChannel(channel: LiveTvChannel) {
        ensureLoaded()
        val ids = channel.sources.mapTo(HashSet()) { it.id }
        val favorites = _uiState.value.favoriteChannelIds
            .let { current -> if (current.any { it in ids }) current - ids else current + channel.id }
        persistFavoriteChannelIds(favorites)
        _uiState.value = _uiState.value.copy(favoriteChannelIds = favorites)
    }

    fun markChannelWatched(channel: LiveTvChannel) {
        ensureLoaded()
        LiveTvStorage.saveLastWatchedChannelId(channel.id)
        val recents = (listOf(channel.id) + _uiState.value.recentChannelIds.filterNot { it == channel.id })
            .take(LIVE_TV_MAX_RECENT_CHANNELS)
        LiveTvStorage.saveRecentChannelIdsBlob(recents.joinToString("\n"))
        _uiState.value = _uiState.value.copy(
            lastWatchedChannelId = channel.id,
            recentChannelIds = recents,
        )
    }

    fun setChannelGridEnabled(enabled: Boolean) {
        ensureLoaded()
        LiveTvStorage.saveChannelViewMode(if (enabled) "grid" else "list")
        _uiState.value = _uiState.value.copy(isChannelGridEnabled = enabled)
    }

    fun setChannelLanguage(language: String) {
        ensureLoaded()
        LiveTvStorage.saveChannelLanguage(language)
        _uiState.value = _uiState.value.copy(channelLanguage = language)
    }

    fun setChannelRegion(region: String) {
        ensureLoaded()
        LiveTvStorage.saveChannelRegion(region)
        _uiState.value = _uiState.value.copy(channelRegion = region)
    }

    fun setGuideSize(size: LiveTvGuideSize) {
        ensureLoaded()
        LiveTvStorage.saveGuideSize(size.code)
        _uiState.value = _uiState.value.copy(guideSize = size)
    }

    fun setHiddenChannelGroups(hidden: Set<String>) {
        ensureLoaded()
        LiveTvStorage.saveHiddenChannelGroupsBlob(hidden.joinToString("\n") { "=$it" })
        _uiState.value = _uiState.value.copy(hiddenChannelGroups = hidden)
    }

    fun toggleChannelGroup(key: String) {
        ensureLoaded()
        val toggled = _uiState.value.toggledChannelGroups.let { if (key in it) it - key else it + key }
        LiveTvStorage.saveToggledChannelGroupsBlob(toggled.joinToString("\n"))
        _uiState.value = _uiState.value.copy(toggledChannelGroups = toggled)
    }

    fun clearRecentChannels() {
        ensureLoaded()
        LiveTvStorage.saveRecentChannelIdsBlob("")
        _uiState.value = _uiState.value.copy(recentChannelIds = emptyList())
    }

    private fun loadRecentChannelIds(): List<String> =
        LiveTvStorage.loadRecentChannelIdsBlob()
            .orEmpty()
            .lineSequence()
            .map(String::trim)
            .filter(String::isNotBlank)
            .distinct()
            .take(LIVE_TV_MAX_RECENT_CHANNELS)
            .toList()

    private fun publishNavigationVisibility() {
        val state = _uiState.value
        LiveTvStorage.publishNavigationVisibility(
            visible = state.showInNavigation,
            sportsHubOnly = state.isSportsHubOnly,
        )
    }

    private fun loadSavedPlaylists(): List<LiveTvPlaylist> {
        val saved = decodePlaylists(LiveTvStorage.loadPlaylistsBlob().orEmpty())
        if (saved.isNotEmpty()) return saved

        val legacyUrl = LiveTvStorage.loadPlaylistUrl()?.trim().orEmpty()
        return if (legacyUrl.isBlank()) emptyList() else listOf(createUrlPlaylist(legacyUrl))
    }

    private fun persistPlaylists(playlists: List<LiveTvPlaylist>) {
        LiveTvStorage.savePlaylistsBlob(encodePlaylists(playlists))
        LiveTvStorage.savePlaylistUrl(playlists.firstUrlSource())
    }

    private fun loadFavoriteChannelIds(): Set<String> =
        LiveTvStorage.loadFavoriteChannelIdsBlob()
            .orEmpty()
            .lineSequence()
            .map(String::trim)
            .filter(String::isNotBlank)
            .toSet()

    private fun persistFavoriteChannelIds(channelIds: Set<String>) {
        LiveTvStorage.saveFavoriteChannelIdsBlob(channelIds.sorted().joinToString("\n"))
    }
}

private const val LIVE_TV_MAX_RECENT_CHANNELS = 30
private const val NO_CHANNELS_MESSAGE = "No channels found in these playlists."
private const val ADDON_ARRIVED_SHOW_MILLIS = 4_000L
private const val ADDONS_SETTLE_MILLIS = 8_000L
private const val ADDON_CHANNELS_TTL_MILLIS = 12L * 60L * 60L * 1000L

private fun LiveTvChannel.guideWish() = LiveTvGuideWish(
    id = id,
    names = sources.flatMapTo(HashSet()) { source ->
        source.epgId?.takeIf(String::isNotBlank)?.let(::epgIdNameCandidates).orEmpty() + normalizeEpgChannelName(source.name)
    } - "",
    country = sources.firstNotNullOfOrNull { liveTvChannelCountry(it.name, it.epgId) },
)

private const val EPG_GUIDES_AT_ONCE = 2
private const val XTREAM_GUIDE_KEY = "xtream:"
private const val STALKER_GUIDE_KEY = "stalker:"
private const val LIVE_TV_EPG_CACHE_TTL_MILLIS = 24L * 60L * 60L * 1000L

private fun liveTvEpgSignature(state: LiveTvUiState, requests: List<LiveTvEpgRequest>): String =
    // m3: a channel no longer gets the programs of its namesake in another country or of its west coast feed.
    liveTvChannelSourceSignature(state) + "#m3#" + requests.joinToString("|") { it.cacheKey }.let { "${it.length}:${it.hashCode()}" }

internal data class LiveTvCachedEpgGuide(
    val guide: LiveTvEpgGuide,
    val loadedAtMillis: Long,
    val wanted: LiveTvWantedPrograms,
)

internal class LiveTvEpgRequest(
    val cacheKey: String,
    /** The key in [LiveTvRepository.guideUses]. */
    val guideKey: String,
    val label: String,
    val load: suspend (Long, LiveTvWantedPrograms) -> LiveTvEpgGuide,
)

internal fun parseM3uEpgUrls(payload: String): List<String> {
    val header = payload.lineSequence()
        .map(String::trim)
        .firstOrNull(String::isNotBlank)
        ?: return emptyList()
    if (!header.startsWith("#EXTM3U", ignoreCase = true)) return emptyList()
    return listOf("url-tvg", "x-tvg-url", "tvg-url")
        .mapNotNull { key -> readM3uAttribute(header, key) }
        .flatMap { value -> value.split(',') }
        .map(String::trim)
        .filter { it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true) }
        .distinct()
}

internal fun parseM3uPlaylist(
    payload: String,
    playlist: LiveTvPlaylist? = null,
): List<LiveTvChannel> {
    val channels = mutableListOf<LiveTvChannel>()
    var pendingInfo: M3uInfo? = null
    val pendingHeaders = LinkedHashMap<String, String>()
    var pendingStreamType: String? = null
    val pendingDrm = PendingKodiDrm()

    payload.lineSequence()
        .map(String::trim)
        .filter(String::isNotBlank)
        .forEach { line ->
            when {
                line.startsWith("#EXTINF", ignoreCase = true) -> {
                    val info = parseExtInf(line)
                    pendingInfo = info
                    info.headers.forEach { (key, value) -> pendingHeaders.putM3uHeader(key, value) }
                }
                line.startsWith("#EXTVLCOPT", ignoreCase = true) -> {
                    parseVlcOption(line.substringAfter(':', missingDelimiterValue = ""))
                        ?.let { (key, value) -> pendingHeaders.putM3uHeader(key, value) }
                }
                line.startsWith("#EXTHTTP", ignoreCase = true) -> {
                    parseExtHttp(line.substringAfter(':', missingDelimiterValue = ""))
                        .forEach { (key, value) -> pendingHeaders.putM3uHeader(key, value) }
                }
                line.startsWith("#KODIPROP", ignoreCase = true) -> {
                    parseKodiProp(line.substringAfter(':', missingDelimiterValue = ""), pendingHeaders, pendingDrm)
                        ?.let { pendingStreamType = it }
                }
                line.startsWith("#") -> Unit
                else -> {
                    val (streamUrl, urlHeaders) = splitM3uStreamUrl(line)
                    if (streamUrl.isBlank()) return@forEach
                    urlHeaders.forEach { (key, value) -> pendingHeaders.putM3uHeader(key, value) }
                    val info = pendingInfo
                    val name = info?.name?.takeIf(String::isNotBlank)
                        ?: streamUrl.substringAfterLast('/').substringBefore('?').ifBlank { "Channel" }
                    channels += LiveTvChannel(
                        id = stableChannelId(streamUrl, channels.size),
                        name = name,
                        streamUrl = streamUrl,
                        logoUrl = info?.logoUrl?.takeIf(String::isNotBlank),
                        group = info?.group?.takeIf(String::isNotBlank),
                        playlistId = playlist?.id,
                        playlistName = playlist?.name,
                        // The playlist's own headers win; otherwise the channel opens as VLC does.
                        headers = defaultLiveTvStreamHeaders(streamUrl) + pendingHeaders,
                        streamType = pendingStreamType,
                        epgId = info?.epgId?.takeIf(String::isNotBlank),
                        drm = pendingDrm.build(),
                        catchup = info?.catchup,
                        languages = guessLiveTvLanguages(
                            name = name,
                            group = info?.group,
                            epgId = info?.epgId,
                            language = info?.language,
                            country = info?.country,
                        ),
                        region = guessLiveTvRegion(name = name, group = info?.group, epgId = info?.epgId, country = info?.country),
                    )
                    pendingInfo = null
                    pendingHeaders.clear()
                    pendingStreamType = null
                    pendingDrm.clear()
                }
            }
        }

    return channels.distinctBy { it.streamUrl }
}

private data class M3uInfo(
    val name: String,
    val logoUrl: String?,
    val group: String?,
    val epgId: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val catchup: LiveTvCatchup? = null,
    val language: String? = null,
    val country: String? = null,
)

private fun parseExtInf(line: String): M3uInfo {
    val name = line.substring(extInfNameDelimiterIndex(line) + 1)
        .trim()
        .ifBlank {
            readM3uAttribute(line, "tvg-name").orEmpty()
        }
    val headers = buildMap {
        (readM3uAttribute(line, "http-user-agent") ?: readM3uAttribute(line, "user-agent"))
            ?.let { put("User-Agent", it) }
        (
            readM3uAttribute(line, "http-referrer")
                ?: readM3uAttribute(line, "http-referer")
                ?: readM3uAttribute(line, "referrer")
                ?: readM3uAttribute(line, "referer")
            )?.let { put("Referer", it) }
    }
    return M3uInfo(
        name = name,
        logoUrl = readM3uAttribute(line, "tvg-logo"),
        group = readM3uAttribute(line, "group-title"),
        epgId = readM3uAttribute(line, "tvg-id"),
        headers = headers,
        catchup = parseM3uCatchup { key -> readM3uAttribute(line, key) },
        language = readM3uAttribute(line, "tvg-language"),
        country = readM3uAttribute(line, "tvg-country"),
    )
}

private fun extInfNameDelimiterIndex(line: String): Int {
    var inQuotes = false
    line.forEachIndexed { index, char ->
        when {
            char == '"' -> inQuotes = !inQuotes
            char == ',' && !inQuotes -> return index
        }
    }
    return line.lastIndex
}

private fun parseVlcOption(option: String): Pair<String, String>? {
    val key = option.substringBefore('=', missingDelimiterValue = "").trim().lowercase()
    val value = option.substringAfter('=', missingDelimiterValue = "").trim().trim('"')
    if (value.isBlank()) return null
    return when (key) {
        "http-user-agent" -> "User-Agent" to value
        "http-referrer", "http-referer" -> "Referer" to value
        "http-origin" -> "Origin" to value
        "http-cookie" -> "Cookie" to value
        else -> null
    }
}

private fun parseExtHttp(json: String): Map<String, String> = runCatching {
    val element = m3uJson.parseToJsonElement(json.trim()) as? JsonObject ?: return emptyMap()
    element.mapNotNull { (key, value) ->
        val content = (value as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotBlank)
        content?.let { key.trim() to it }
    }.toMap()
}.getOrDefault(emptyMap())

private class PendingKodiDrm {
    var licenseType: String? = null
    var licenseKey: String? = null

    fun build(): PlaybackDrm? = parseKodiDrm(licenseType, licenseKey, ::parseM3uHeaderQuery)

    fun clear() {
        licenseType = null
        licenseKey = null
    }
}

private fun parseKodiProp(
    property: String,
    headers: MutableMap<String, String>,
    drm: PendingKodiDrm,
): String? {
    val key = property.substringBefore('=', missingDelimiterValue = "").trim().lowercase()
    val value = property.substringAfter('=', missingDelimiterValue = "").trim()
    if (value.isBlank()) return null
    return when (key) {
        "inputstream.adaptive.manifest_type" -> when (value.lowercase()) {
            "mpd", "dash" -> "dash"
            "hls", "m3u8" -> "hls"
            "ism", "isml", "smoothstreaming" -> "ss"
            else -> null
        }
        "mimetype" -> when {
            value.contains("mpegurl", ignoreCase = true) -> "hls"
            value.contains("dash", ignoreCase = true) -> "dash"
            else -> null
        }
        "inputstream.adaptive.stream_headers",
        "inputstream.adaptive.common_headers",
        "inputstream.adaptive.manifest_headers" -> {
            parseM3uHeaderQuery(value).forEach { (headerKey, headerValue) -> headers.putM3uHeader(headerKey, headerValue) }
            null
        }
        "inputstream.adaptive.license_type" -> {
            drm.licenseType = value
            null
        }
        "inputstream.adaptive.license_key" -> {
            drm.licenseKey = value
            null
        }
        "inputstream.adaptive.drm_legacy" -> {
            val parts = value.split('|', limit = 2)
            drm.licenseType = parts.first()
            drm.licenseKey = parts.getOrNull(1)
            null
        }
        else -> null
    }
}

private fun splitM3uStreamUrl(line: String): Pair<String, Map<String, String>> {
    val separator = line.indexOf('|')
    if (separator < 0) return line.trim() to emptyMap()
    return line.substring(0, separator).trim() to parseM3uHeaderQuery(line.substring(separator + 1))
}

private fun parseM3uHeaderQuery(query: String): Map<String, String> =
    query.split('&')
        .mapNotNull { parameter ->
            val key = parameter.substringBefore('=', missingDelimiterValue = "").trim().decodeM3uComponent()
            val value = parameter.substringAfter('=', missingDelimiterValue = "").trim().trim('"').decodeM3uComponent()
            if (key.isBlank() || value.isBlank()) null else key to value
        }
        .toMap()

private fun String.decodeM3uComponent(): String =
    if ('%' in this) runCatching { decodeURLQueryComponent() }.getOrDefault(this) else this

private fun MutableMap<String, String>.putM3uHeader(rawKey: String, value: String) {
    val trimmedValue = value.trim()
    if (trimmedValue.isBlank()) return
    val key = when (rawKey.trim().lowercase()) {
        "user-agent", "useragent", "http-user-agent" -> "User-Agent"
        "referer", "referrer", "http-referer", "http-referrer" -> "Referer"
        "origin", "http-origin" -> "Origin"
        "cookie", "http-cookie" -> "Cookie"
        else -> rawKey.trim()
    }
    if (key.isBlank() || key.any { it.isWhitespace() || it == ':' }) return
    keys.firstOrNull { it.equals(key, ignoreCase = true) }?.let(::remove)
    put(key, trimmedValue)
}

private val m3uJson = Json { ignoreUnknownKeys = true; isLenient = true }

private fun readM3uAttribute(line: String, key: String): String? {
    val marker = "$key=\""
    val start = line.indexOf(marker, ignoreCase = true)
    if (start < 0) return null
    val valueStart = start + marker.length
    val valueEnd = line.indexOf('"', startIndex = valueStart).takeIf { it >= 0 } ?: return null
    return line.substring(valueStart, valueEnd).trim()
}

private fun createUrlPlaylist(url: String, customName: String? = null): LiveTvPlaylist =
    LiveTvPlaylist(
        id = stablePlaylistId(url, 0),
        name = customName?.trim()?.takeIf(String::isNotBlank) ?: playlistNameFromUrl(url),
        type = LiveTvPlaylistType.Url,
        source = url,
    )

private fun playlistNameFromUrl(url: String): String {
    val trimmed = url.trim()
    val fileName = trimmed
        .substringBefore('?')
        .substringAfterLast('/')
        .substringBeforeLast('.', missingDelimiterValue = "")
        .trim()
    if (fileName.isNotBlank()) return fileName

    return trimmed
        .substringAfter("://", missingDelimiterValue = trimmed)
        .substringBefore('/')
        .trim()
        .ifBlank { "M3U playlist" }
}

private fun List<LiveTvPlaylist>.firstUrlSource(): String =
    firstOrNull { it.type == LiveTvPlaylistType.Url }?.source.orEmpty()

private fun List<LiveTvPlaylist>.firstEnabledUrlSource(): String =
    firstOrNull { it.isEnabled && it.type == LiveTvPlaylistType.Url }?.source.orEmpty()

private fun decodePlaylistEnabled(value: String?): Boolean =
    value?.equals("false", ignoreCase = true) != true

private const val playlistRecordSeparator = "\u001E"
private const val playlistFieldSeparator = "\u001F"

private fun encodePlaylists(playlists: List<LiveTvPlaylist>): String =
    playlists.joinToString(playlistRecordSeparator) { playlist ->
        listOf(
            playlist.id,
            playlist.name,
            playlist.type.name,
            playlist.source,
            playlist.isEnabled.toString(),
        ).joinToString(playlistFieldSeparator) { escapePlaylistField(it) }
    }

private fun decodePlaylists(blob: String): List<LiveTvPlaylist> =
    blob
        .split(playlistRecordSeparator)
        .mapNotNull { record ->
            if (record.isBlank()) return@mapNotNull null
            val fields = record.split(playlistFieldSeparator).map(::unescapePlaylistField)
            val type = fields.getOrNull(2)?.let { raw ->
                runCatching { LiveTvPlaylistType.valueOf(raw) }.getOrNull()
            } ?: return@mapNotNull null
            LiveTvPlaylist(
                id = fields.getOrNull(0)?.takeIf(String::isNotBlank) ?: return@mapNotNull null,
                name = fields.getOrNull(1)?.takeIf(String::isNotBlank) ?: "M3U playlist",
                type = type,
                source = fields.getOrNull(3)?.takeIf(String::isNotBlank) ?: return@mapNotNull null,
                isEnabled = decodePlaylistEnabled(fields.getOrNull(4)),
            )
        }

private fun escapePlaylistField(value: String): String =
    value
        .replace("%", "%25")
        .replace(playlistRecordSeparator, "%1E")
        .replace(playlistFieldSeparator, "%1F")

private fun unescapePlaylistField(value: String): String =
    value
        .replace("%1F", playlistFieldSeparator)
        .replace("%1E", playlistRecordSeparator)
        .replace("%25", "%")

private fun encodeEpgSources(sources: List<LiveTvEpgSource>): String =
    sources.joinToString(playlistRecordSeparator) { source ->
        listOf(
            source.id,
            source.name,
            source.url,
            source.isEnabled.toString(),
        ).joinToString(playlistFieldSeparator) { escapePlaylistField(it) }
    }

private fun decodeEpgSources(blob: String): List<LiveTvEpgSource> =
    blob
        .split(playlistRecordSeparator)
        .mapNotNull { record ->
            if (record.isBlank()) return@mapNotNull null
            val fields = record.split(playlistFieldSeparator).map(::unescapePlaylistField)
            val url = fields.getOrNull(2)?.takeIf(String::isNotBlank) ?: return@mapNotNull null
            LiveTvEpgSource(
                id = fields.getOrNull(0)?.takeIf(String::isNotBlank) ?: return@mapNotNull null,
                name = fields.getOrNull(1)?.takeIf(String::isNotBlank) ?: epgSourceNameFromUrl(url),
                url = url,
                isEnabled = decodePlaylistEnabled(fields.getOrNull(3)),
            )
        }

private fun epgSourceNameFromUrl(url: String): String {
    val trimmed = url.trim()
    val fileName = trimmed
        .substringBefore('?')
        .substringAfterLast('/')
        .removeSuffix(".gz")
        .removeSuffix(".GZ")
        .substringBeforeLast('.', missingDelimiterValue = "")
        .trim()
    if (fileName.isNotBlank() && !fileName.equals("xmltv", ignoreCase = true)) return fileName

    return trimmed
        .substringAfter("://", missingDelimiterValue = trimmed)
        .substringBefore('/')
        .trim()
        .ifBlank { "EPG" }
}

private fun stableEpgSourceId(source: String, index: Int): String =
    "epg:${source.hashCode().toUInt().toString(16)}:$index"

private fun stableChannelId(streamUrl: String, index: Int): String =
    "live:${streamUrl.hashCode().toUInt().toString(16)}:$index"

private fun stablePlaylistId(source: String, index: Int): String =
    "playlist:${source.hashCode().toUInt().toString(16)}:$index"
