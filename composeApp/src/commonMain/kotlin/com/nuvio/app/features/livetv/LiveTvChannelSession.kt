package com.nuvio.app.features.livetv

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

private const val FIRST_ANSWER_MILLIS = 6_000L
private const val SLOW_ANSWER_MILLIS = 20_000L

/** A source that is ready to play, under the name, logo and id of its channel. */
internal class LiveTvReadySource(val sourceId: String, val from: String, val playable: LiveTvChannel)

/** The sources of the channel that is playing, best first. Each is handed out once. */
internal class LiveTvChannelSession(
    val channel: LiveTvChannel,
    private val worked: Set<String>,
    private val failed: Set<String>,
    private val prepare: suspend (LiveTvChannel) -> List<LiveTvReadySource>,
) {
    private val waiting = ArrayDeque<LiveTvChannel>()
    private val slow = ArrayDeque<LiveTvChannel>()
    private val ready = ArrayDeque<LiveTvReadySource>()
    private val playedUrls = mutableSetOf<String>()
    private val addressCounts = mutableMapOf<String, Int>()

    var current: LiveTvReadySource? = null
        private set

    /** True once a source was skipped or stopped, so the one that plays is worth remembering. */
    var hasSwitched = false
        private set

    init {
        restart()
    }

    val hasNext: Boolean get() = ready.isNotEmpty() || waiting.isNotEmpty() || slow.isNotEmpty()

    /** Offers every source again except the one that plays, after it has played well for a while. */
    fun restart() {
        waiting.clear()
        slow.clear()
        ready.clear()
        playedUrls.clear()
        current?.let { playedUrls += it.playable.streamUrl }
        val onlyAddressOf = current?.sourceId?.takeIf { (addressCounts[it] ?: 0) <= 1 }
        waiting += channel.sources.bestSourcesFirst(worked, failed).filter { it.id != onlyAddressOf }
    }

    /** [waitForSlow] also waits for add-ons that did not answer in a few seconds. */
    suspend fun next(waitForSlow: Boolean): LiveTvReadySource? {
        while (true) {
            val found = ready.removeFirstOrNull()
            if (found != null) {
                if (found.playable.streamUrl.isBlank() || !playedUrls.add(found.playable.streamUrl)) continue
                if (current != null || found.sourceId != channel.sources.bestSourcesFirst().first().id) hasSwitched = true
                current = found
                return found
            }
            val source = waiting.removeFirstOrNull()
            if (source != null) {
                val answer = withTimeoutOrNull(FIRST_ANSWER_MILLIS) { sourcesOf(source) }
                if (answer == null) slow += source else ready += answer
                continue
            }
            if (!waitForSlow) return null
            val late = slow.removeFirstOrNull() ?: return null
            ready += withTimeoutOrNull(SLOW_ANSWER_MILLIS) { sourcesOf(late) }.orEmpty()
        }
    }

    private suspend fun sourcesOf(source: LiveTvChannel): List<LiveTvReadySource> = try {
        prepare(source).map { LiveTvReadySource(it.sourceId, it.from, it.playable.shownAs(channel)) }
            .also { addressCounts[source.id] = it.size }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        emptyList()
    }
}

private fun LiveTvChannel.shownAs(shown: LiveTvChannel): LiveTvChannel =
    copy(id = shown.id, name = shown.name, logoUrl = shown.logoUrl ?: logoUrl, group = shown.group, otherSources = emptyList())

/** Keeps the last few channels, because the player finds its channel again by id. */
internal object LiveTvChannelSessions {
    private const val MAX_KEPT = 4
    private val sessions = LinkedHashMap<String, LiveTvChannelSession>()

    fun remember(session: LiveTvChannelSession) {
        sessions.remove(session.channel.id)
        sessions[session.channel.id] = session
        while (sessions.size > MAX_KEPT) sessions.remove(sessions.keys.first())
    }

    fun find(channelId: String?): LiveTvChannelSession? = channelId?.let(sessions::get)
}
