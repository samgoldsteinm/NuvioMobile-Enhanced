package com.nuvio.app.features.livetv

import com.nuvio.app.core.logging.InAppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlin.time.Clock

object LiveTvSportsDetailsRepository {
    private class Kept<T>(val value: T, val fetchedAtMillis: Long)

    private const val LOG_TAG = "LiveTvSports"
    // Not the address of the scores: that one starts to refuse after many requests, and took the game pages down with it.
    private const val DETAILS_BASE = "${LiveTvSportsEspn.PAGES_HOST}/apis/site/v2/sports"
    private const val TABLE_BASE = "${LiveTvSportsEspn.PAGES_HOST}/apis/v2/sports"
    private const val ATHLETE_BASE = "${LiveTvSportsEspn.PAGES_HOST}/apis/common/v3/sports"
    private const val ROSTER_MAX_AGE_MILLIS = 6L * 60L * 60L * 1000L
    private const val LIVE_MAX_AGE_MILLIS = 45_000L
    private const val MAX_AGE_MILLIS = 15L * 60L * 1000L
    private const val MAX_KEPT = 16

    private val headers = mapOf("Accept" to "application/json")
    private val gate = Mutex()
    private val locks = mutableMapOf<String, Mutex>()
    private val details = LinkedHashMap<String, Kept<LiveTvSportsDetails>>()
    private val tables = LinkedHashMap<String, Kept<LiveTvSportsTable?>>()
    private val rosters = LinkedHashMap<String, Kept<List<LiveTvSportsRosterGroup>>>()
    private val profiles = LinkedHashMap<String, Kept<LiveTvSportsProfile>>()

    suspend fun details(event: LiveTvSportsEvent): Result<LiveTvSportsDetails> {
        val key = "${event.key}:${event.state}"
        val maxAge = if (event.state == LiveTvSportsState.Live) LIVE_MAX_AGE_MILLIS else MAX_AGE_MILLIS
        return load(details, key, maxAge, "details of ${event.key}") {
            parseEspnDetails(fetch("$DETAILS_BASE/${event.league.path}/summary?event=${event.id}"), event.league)
        }
    }

    suspend fun table(league: LiveTvSportsLeague): Result<LiveTvSportsTable?> =
        load(tables, league.id, MAX_AGE_MILLIS, "table of ${league.id}") {
            parseEspnTable(fetch("$TABLE_BASE/${league.path}/standings"), league)
        }

    suspend fun roster(league: LiveTvSportsLeague, teamId: String): Result<List<LiveTvSportsRosterGroup>> =
        load(rosters, "${league.path}:$teamId", ROSTER_MAX_AGE_MILLIS, "roster of ${league.id}:$teamId") {
            parseEspnRoster(fetch("$DETAILS_BASE/${league.path}/teams/$teamId/roster"))
        }

    /** The facts and the numbers come from two addresses. Either one alone is still worth showing. */
    suspend fun profile(league: LiveTvSportsLeague, athleteId: String): Result<LiveTvSportsProfile> =
        load(profiles, "${league.path}:$athleteId", MAX_AGE_MILLIS, "player ${league.id}:$athleteId") {
            coroutineScope {
                val address = "$ATHLETE_BASE/${league.path}/athletes/$athleteId"
                val bio = async { attempt { fetch(address) } }
                val overview = async { attempt { fetch("$address/overview") } }
                val results = listOf(bio.await(), overview.await())
                if (results.all { it.isFailure }) throw results.first().exceptionOrNull()!!
                parseEspnProfile(results[0].getOrNull(), results[1].getOrNull())
            }
        }

    private suspend fun <T> attempt(read: suspend () -> T): Result<T> = try {
        Result.success(read())
    } catch (error: CancellationException) {
        throw error
    } catch (error: Throwable) {
        Result.failure(error)
    }

    private suspend fun <T> load(
        kept: LinkedHashMap<String, Kept<T>>,
        key: String,
        maxAgeMillis: Long,
        label: String,
        read: suspend () -> T,
    ): Result<T> = gate.withLock { locks.getOrPut(label) { Mutex() } }.withLock {
        val now = Clock.System.now().toEpochMilliseconds()
        val previous = gate.withLock { kept[key] }
        if (previous != null && now - previous.fetchedAtMillis < maxAgeMillis) return@withLock Result.success(previous.value)
        try {
            val value = withContext(Dispatchers.Default) { read() }
            gate.withLock {
                kept.remove(key)
                kept[key] = Kept(value, now)
                while (kept.size > MAX_KEPT) kept.remove(kept.keys.first())
            }
            Result.success(value)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            if (!error.isSportsLimit) InAppLogger.warn(LOG_TAG, "$label failed: ${error.message ?: error::class.simpleName}")
            if (previous != null) Result.success(previous.value) else Result.failure(error)
        }
    }

    private suspend fun fetch(url: String): JsonObject = LiveTvSportsEspn.get(url, headers)
}
