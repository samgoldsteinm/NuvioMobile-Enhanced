package com.nuvio.app.features.livetv

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

private const val ANSWER_MILLIS = 30_000L
private const val HEAD_START_MILLIS = 1_500L
private const val CHECK_MILLIS = 3_000L
private const val REQUEST_GAP_MILLIS = 700L
private const val ASKED_AT_ONCE = 4

/** Lookups go on here when the next source is already needed, so a slow add-on is never asked twice. */
private val lookups = CoroutineScope(SupervisorJob() + Dispatchers.Default)

/** A source that is ready to play, under the name, logo and id of its channel. */
internal class LiveTvReadySource(val sourceId: String, val from: String, val playable: LiveTvChannel)

/** The sources of the channel that is playing, best first. Each is handed out once. */
internal class LiveTvChannelSession(
    val channel: LiveTvChannel,
    private val worked: Set<String>,
    private val failed: Set<String>,
    private val scope: CoroutineScope = lookups,
    /** False when an address does not answer. It is then only tried after all others. */
    private val answers: suspend (LiveTvReadySource) -> Boolean = { true },
    private val prepare: suspend (LiveTvChannel) -> List<LiveTvReadySource>,
) {
    private val waiting = ArrayDeque<LiveTvChannel>()
    private val asked = LinkedHashMap<LiveTvChannel, Deferred<Found>>()
    private val ready = ArrayDeque<LiveTvReadySource>()
    private val silent = ArrayDeque<LiveTvReadySource>()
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

    val hasNext: Boolean get() = ready.isNotEmpty() || waiting.isNotEmpty() || asked.isNotEmpty() || silent.isNotEmpty()

    /** Offers every source again except the one that plays, after it has played well for a while. */
    fun restart() {
        waiting.clear()
        asked.values.forEach { it.cancel() }
        asked.clear()
        ready.clear()
        silent.clear()
        playedUrls.clear()
        current?.let { playedUrls += it.playable.streamUrl }
        val onlyAddressOf = current?.sourceId?.takeIf { (addressCounts[it] ?: 0) <= 1 }
        waiting += channel.sources.bestSourcesFirst(worked, failed).filter { it.id != onlyAddressOf }
    }

    /** Asks several sources at once. The best one gets a short head start, then the first answer counts. */
    suspend fun next(): LiveTvReadySource? {
        while (true) {
            val found = ready.removeFirstOrNull()
            if (found != null) {
                if (found.playable.streamUrl.isBlank() || !playedUrls.add(found.playable.streamUrl)) continue
                if (current != null || found.sourceId != channel.sources.bestSourcesFirst().first().id) hasSwitched = true
                current = found
                return found
            }
            while (asked.size < ASKED_AT_ONCE) {
                val source = waiting.removeFirstOrNull() ?: break
                // Not all in the same moment: an add-on that gets many requests may refuse them.
                val pause = asked.size * REQUEST_GAP_MILLIS
                asked[source] = scope.async { delay(pause); withTimeoutOrNull(ANSWER_MILLIS) { find(source) } ?: Found() }
            }
            val best = asked.values.firstOrNull()
            if (best == null) {
                ready += silent.removeFirstOrNull() ?: return null
                continue
            }
            withTimeoutOrNull(HEAD_START_MILLIS) { best.join() }
            select { asked.values.forEach { lookup -> lookup.onJoin { } } }
            val (source, lookup) = asked.entries.first { it.value.isCompleted }
            asked.remove(source)
            val answer = lookup.await()
            addressCounts[source.id] = answer.ready.size + answer.silent.size
            ready += answer.ready
            silent += answer.silent
        }
    }

    private class Found(val ready: List<LiveTvReadySource> = emptyList(), val silent: List<LiveTvReadySource> = emptyList())

    private suspend fun find(source: LiveTvChannel): Found = try {
        val found = prepare(source)
        // With one address there is nothing to choose.
        val good = if (found.size + channel.sources.size <= 2) found.map { true } else coroutineScope {
            found.take(ASKED_AT_ONCE).map { address ->
                // Not a child, because a web request under way may not stop when time runs out.
                val check = scope.async { runCatching { answers(address) }.getOrDefault(false) }
                async { withTimeoutOrNull(CHECK_MILLIS) { check.await() } ?: false }
            }.awaitAll()
        }
        val (ready, silent) = found.withIndex().partition { good.getOrElse(it.index) { true } }
        fun List<IndexedValue<LiveTvReadySource>>.shown() = map { (_, it) -> LiveTvReadySource(it.sourceId, it.from, it.playable.shownAs(channel)) }
        Found(ready.shown(), silent.shown())
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        Found()
    }
}

/** What a playlist or server says about an address. Nothing is known when [code] is null. */
internal fun isLiveAnswer(code: Int?, playlist: String?): Boolean = when {
    code == null -> false
    playlist != null -> code in 200..299 && playlist.trimStart('\uFEFF', ' ', '\r', '\n').startsWith("#EXTM3U")
    else -> code !in setOf(401, 403, 404, 410, 500, 502, 503, 504)
}

internal fun isPlaylistAddress(url: String): Boolean = url.substringBefore('?').substringBefore('#').endsWith(".m3u8", ignoreCase = true)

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
