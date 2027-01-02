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
    const val PAGES_HOST = "https://site.web.api.espn.com"
    private const val MAX_BODY_BYTES = 32 * 1024 * 1024
    private const val LONGEST_SAVED_PAUSE_MILLIS = 6L * 60L * 60L * 1000L
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val pauseState = MutableStateFlow(LiveTvSportsPause())
    private val pagesPauseState = MutableStateFlow(LiveTvSportsPause())

    /** The pause of the scores. Each address is paused on its own. */
    val pause: LiveTvSportsPause
        get() = pauseState.value

    fun isPaused(): Boolean = pause.isActive(now())

    fun restore(saved: LiveTvSportsPause) {
        val now = now()
        if (saved.isActive(now) && saved.untilMillis <= now + LONGEST_SAVED_PAUSE_MILLIS && !pause.isActive(now)) {
            pauseState.value = saved
        }
    }

    suspend fun get(url: String, headers: Map<String, String>): JsonObject {
        val state = if (url.startsWith("$PAGES_HOST/")) pagesPauseState else pauseState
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
