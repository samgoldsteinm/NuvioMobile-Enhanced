package com.nuvio.app.features.livetv

import com.nuvio.app.core.logging.InAppLogger
import com.nuvio.app.features.addons.httpRequestRaw
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.time.Clock

internal class LiveTvSportsHttpException(val status: Int) : Exception("HTTP $status")

internal class LiveTvSportsPausedException : Exception("requests are paused")

internal val Throwable.isSportsLimit: Boolean
    get() = this is LiveTvSportsPausedException || (this is LiveTvSportsHttpException && status == 429)

internal object LiveTvSportsEspn {
    /** Has the scores and the pages. */
    const val PAGES_HOST = "https://site.web.api.espn.com"

    /** Has the same, but some of its servers refuse every other request, however few there are. So it only helps out. */
    private const val SPARE_HOST = "https://site.api.espn.com"
    private const val MAX_BODY_BYTES = 32 * 1024 * 1024
    private const val LONGEST_SAVED_PAUSE_MILLIS = 6L * 60L * 60L * 1000L
    private val refusedStatuses = setOf(403, 429, 503)
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val pauseState = MutableStateFlow(LiveTvSportsPause())
    private val sparePauseState = MutableStateFlow(LiveTvSportsPause())

    /** Each address is paused on its own. This is the one of the main address. */
    val pause: LiveTvSportsPause
        get() = pauseState.value

    fun isPaused(): Boolean = now().let { pause.isActive(it) && sparePauseState.value.isActive(it) }

    fun restore(saved: LiveTvSportsPause) {
        val now = now()
        // Earlier versions saved the pause of the address that is the spare one now.
        if (saved.isActive(now) && saved.untilMillis <= now + LONGEST_SAVED_PAUSE_MILLIS && !sparePauseState.value.isActive(now)) {
            sparePauseState.value = saved
        }
    }

    suspend fun get(url: String, headers: Map<String, String>): JsonObject = try {
        get(url, headers, pauseState)
    } catch (error: Exception) {
        val isRefused = error is LiveTvSportsPausedException || (error is LiveTvSportsHttpException && error.status in refusedStatuses)
        if (!isRefused || !url.startsWith("$PAGES_HOST/")) throw error
        try {
            get(SPARE_HOST + url.removePrefix(PAGES_HOST), headers, sparePauseState)
        } catch (_: LiveTvSportsPausedException) {
            throw error
        }
    }

    private suspend fun get(url: String, headers: Map<String, String>, state: MutableStateFlow<LiveTvSportsPause>): JsonObject {
        if (state.value.isActive(now())) throw LiveTvSportsPausedException()
        val response = httpRequestRaw("GET", url, headers, "", maxResponseBodyBytes = MAX_BODY_BYTES)
        val now = now()
        val retryAfter = response.headers["retry-after"]?.trim()?.toLongOrNull()
        val before = state.getAndUpdate { it.after(response.status, retryAfter, now) }
        val after = state.value
        if (!before.isActive(now) && after.isActive(now)) {
            InAppLogger.warn("LiveTvSports", "ESPN answered ${response.status}, pausing for ${(after.untilMillis - now) / 60_000L} min")
        }
        if (response.status !in 200..299) throw LiveTvSportsHttpException(response.status)
        return json.parseToJsonElement(response.body) as? JsonObject ?: error("unexpected response")
    }

    private fun now(): Long = Clock.System.now().toEpochMilliseconds()
}
