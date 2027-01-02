package com.nuvio.app.features.livetv

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlin.math.roundToInt

data class LiveTvSportsAthlete(
    val id: String?,
    val name: String,
    val number: String? = null,
    val position: String? = null,
    val photoUrl: String? = null,
    val injury: String? = null,
)

data class LiveTvSportsStatColumn(val label: String, val description: String)

data class LiveTvSportsBoxRow(val athlete: LiveTvSportsAthlete, val values: List<String>)

data class LiveTvSportsBoxGroup(
    val title: String,
    val columns: List<LiveTvSportsStatColumn>,
    val rows: List<LiveTvSportsBoxRow>,
    val totals: List<String> = emptyList(),
)

data class LiveTvSportsBox(val isHome: Boolean, val teamId: String?, val groups: List<LiveTvSportsBoxGroup>)

data class LiveTvSportsPlay(
    val clock: String,
    val text: String,
    val score: String?,
    val isScoring: Boolean,
    val isHome: Boolean?,
)

/** A football drive, or one period of any other game. The newest play comes first. */
data class LiveTvSportsPlayGroup(
    val title: String,
    val subtitle: String?,
    val isHome: Boolean?,
    val plays: List<LiveTvSportsPlay>,
) {
    val hasScore: Boolean
        get() = plays.any { it.isScoring }
}

data class LiveTvSportsInjury(val athlete: LiveTvSportsAthlete, val isHome: Boolean?, val status: String, val detail: String?)

data class LiveTvSportsMeeting(val startMillis: Long?, val away: String, val home: String, val score: String)

data class LiveTvSportsSeries(val title: String, val summary: String, val meetings: List<LiveTvSportsMeeting>)

data class LiveTvSportsRosterGroup(val title: String?, val players: List<LiveTvSportsAthlete>)

data class LiveTvSportsFact(val kind: Kind, val value: String) {
    enum class Kind { Age, Height, Weight, Birthplace, Country, College, Draft, Experience, BatsThrows, Injury }
}

data class LiveTvSportsHeadline(val label: String, val value: String, val rank: String?)

data class LiveTvSportsStatTable(
    val title: String?,
    val columns: List<LiveTvSportsStatColumn>,
    val rows: List<LiveTvSportsStatTableRow>,
)

data class LiveTvSportsStatTableRow(
    val title: String,
    val values: List<String>,
    val result: String? = null,
    val startMillis: Long? = null,
)

data class LiveTvSportsProfile(
    val athlete: LiveTvSportsAthlete?,
    val team: String?,
    val facts: List<LiveTvSportsFact>,
    val headlineTitle: String?,
    val headlines: List<LiveTvSportsHeadline>,
    val season: LiveTvSportsStatTable?,
    val recent: List<LiveTvSportsStatTable>,
) {
    val isEmpty: Boolean
        get() = facts.isEmpty() && headlines.isEmpty() && season == null && recent.isEmpty()
}

private const val NO_VALUE = "--"
private const val ESPN_IMAGES = "https://a.espncdn.com/"

/** ESPN's photos are large. This asks for a small one from the same address. */
internal fun compactEspnPhoto(url: String?): String? {
    if (url == null || !url.startsWith(ESPN_IMAGES + "i/headshots/")) return url
    return "${ESPN_IMAGES}combiner/i?img=/${url.removePrefix(ESPN_IMAGES).substringBefore('?')}&w=350&h=254"
}

internal fun parseEspnAthlete(raw: JsonObject, number: String? = null, position: String? = null): LiveTvSportsAthlete? {
    val name = raw.text("displayName") ?: raw.text("fullName") ?: raw.text("shortName") ?: return null
    val place = raw.child("position")
    return LiveTvSportsAthlete(
        id = raw.text("id"),
        name = name,
        number = number ?: raw.text("jersey"),
        position = position ?: (place?.text("displayName") ?: place?.text("name"))?.takeIf { it != "default" },
        photoUrl = compactEspnPhoto(raw.child("headshot")?.text("href") ?: raw.text("headshot")),
        injury = raw.list("injuries").firstOrNull()?.text("status"),
    )
}

private val boxTitles = mapOf(
    "defensive" to "Defense",
    "defenses" to "Defense",
    "general" to "",
)

private val camelCase = Regex("(?<=[a-z])(?=[A-Z])")

private fun boxTitle(group: JsonObject): String {
    val name = group.text("name") ?: group.text("type") ?: return ""
    return boxTitles[name] ?: name.split(camelCase).joinToString(" ") { it.lowercase().replaceFirstChar(Char::uppercase) }
}

private val firstColumns = mapOf(
    LiveTvSportsCategory.Hockey to listOf("G", "A", "SOG", "+/-", "SV", "SV%", "GA", "SA", "TOI", "HT", "BS", "PIM"),
)

/** Columns ESPN repeats under another name. */
private val repeatedColumns = mapOf(
    LiveTvSportsCategory.Baseball to setOf("H-AB", "PC"),
    LiveTvSportsCategory.Hockey to setOf("YTDG", "S"),
)

internal fun parseEspnBoxes(root: JsonObject, category: LiveTvSportsCategory, homeId: String?): List<LiveTvSportsBox> {
    val boxes = root.child("boxscore")?.list("players").orEmpty().mapNotNull { team ->
        val teamId = team.child("team")?.text("id")
        val groups = team.list("statistics").flatMap { boxGroups(it, category) }.filter { it.rows.isNotEmpty() }
        LiveTvSportsBox(isHome = teamId == homeId, teamId = teamId, groups = groups).takeIf { groups.isNotEmpty() }
    }
    return boxes.ifEmpty { if (category == LiveTvSportsCategory.Soccer) soccerBoxes(root) else emptyList() }.sortedBy { it.isHome }
}

private fun boxGroups(group: JsonObject, category: LiveTvSportsCategory): List<LiveTvSportsBoxGroup> {
    val athletes = group.list("athletes")
    if (athletes.isEmpty()) return emptyList()
    val labels = group.texts("labels")
    if (labels.isEmpty()) return listOfNotNull(namedBoxGroup(boxTitle(group), athletes))
    val descriptions = group.texts("descriptions")
    val hidden = repeatedColumns[category].orEmpty()
    val order = firstColumns[category].orEmpty().map(labels::indexOf).filter { it >= 0 }
    val shown = (order + labels.indices).distinct().filter { labels[it] !in hidden }
    val columns = shown.map { LiveTvSportsStatColumn(labels[it], descriptions.getOrNull(it)?.trimEnd('.') ?: labels[it]) }
    fun row(player: JsonObject): LiveTvSportsBoxRow? {
        val values = player.texts("stats", keepBlank = true)
        if (values.isEmpty() || values.all { it == NO_VALUE }) return null
        val athlete = parseEspnAthlete(
            raw = player.child("athlete") ?: return null,
            number = player.text("jersey"),
            position = player.child("position")?.text("displayName"),
        ) ?: return null
        return LiveTvSportsBoxRow(athlete, shown.map { values.getOrNull(it).orEmpty() })
    }
    val totals = group.texts("totals", keepBlank = true).takeIf { it.size == labels.size }?.let { all -> shown.map { all[it] } }.orEmpty()
    if (category == LiveTvSportsCategory.Basketball) {
        val (starters, bench) = athletes.partition { it.text("starter") == "true" }
        return listOf(
            LiveTvSportsBoxGroup("Starters", columns, starters.mapNotNull(::row)),
            LiveTvSportsBoxGroup("Bench", columns, bench.mapNotNull(::row), totals),
        )
    }
    return listOf(LiveTvSportsBoxGroup(boxTitle(group), columns, athletes.mapNotNull(::row), totals))
}

private val rugbyColumns = listOf(
    "points" to "PTS", "tries" to "TRY", "tryAssists" to "TA", "metres" to "M", "runs" to "RUN", "tackles" to "TKL", "missedTackles" to "MT",
    "cleanBreaks" to "LB", "offload" to "OFF", "passes" to "PAS", "kicks" to "KCK", "conversionGoals" to "CON", "penaltyGoals" to "PG",
    "penaltiesConceded" to "PC", "yellowCards" to "YC", "redCards" to "RC",
)

/** Rugby gives every player a list of named numbers instead of one shared row of labels, and its short names repeat. */
private fun namedBoxGroup(title: String, athletes: List<JsonObject>): LiveTvSportsBoxGroup? {
    val players = athletes.mapNotNull { player ->
        val athlete = player.child("athlete")?.let { parseEspnAthlete(it, number = player.text("jersey")) } ?: return@mapNotNull null
        athlete to player.list("statistics").flatMap { it.list("stats") }.associateBy { it.text("name") }
    }.filter { it.second.isNotEmpty() }
    val columns = rugbyColumns.filter { (name, _) -> players.any { (_, stats) -> stats[name]?.text("displayValue") !in setOf(null, "0") } }
    if (columns.isEmpty()) return null
    return LiveTvSportsBoxGroup(
        title = title,
        columns = columns.map { (name, label) ->
            LiveTvSportsStatColumn(label, players.firstNotNullOfOrNull { it.second[name]?.text("displayName") } ?: label)
        },
        rows = players.map { (athlete, stats) -> LiveTvSportsBoxRow(athlete, columns.map { (name, _) -> stats[name]?.text("displayValue") ?: "0" }) },
    )
}

private val soccerColumns = listOf(
    "totalGoals" to "G", "goalAssists" to "A", "totalShots" to "SH", "shotsOnTarget" to "ST",
    "foulsCommitted" to "FC", "foulsSuffered" to "FA", "offsides" to "OF", "yellowCards" to "YC", "redCards" to "RC",
)
private val goalkeeperColumns = listOf("saves" to "SV", "goalsConceded" to "GA", "shotsFaced" to "SF", "yellowCards" to "YC", "redCards" to "RC")

private fun soccerBoxes(root: JsonObject): List<LiveTvSportsBox> = root.list("rosters").mapNotNull { team ->
    val players = team.list("roster").filter { it.text("starter") == "true" || it.text("subbedIn") == "true" }
    fun group(title: String, members: List<JsonObject>, wanted: List<Pair<String, String>>): LiveTvSportsBoxGroup? {
        val stats = members.map { player -> player.list("stats").associateBy { it.text("name") } }
        val columns = wanted.filter { (name, _) -> stats.any { name in it } }
        if (columns.isEmpty()) return null
        return LiveTvSportsBoxGroup(
            title = title,
            columns = columns.map { (name, label) ->
                LiveTvSportsStatColumn(label, stats.firstNotNullOfOrNull { it[name]?.text("displayName") } ?: label)
            },
            rows = members.mapIndexedNotNull { index, player ->
                val athlete = parseEspnAthlete(
                    raw = player.child("athlete") ?: return@mapIndexedNotNull null,
                    number = player.text("jersey"),
                    position = player.child("position")?.text("displayName"),
                ) ?: return@mapIndexedNotNull null
                LiveTvSportsBoxRow(athlete, columns.map { (name, _) -> stats[index][name]?.text("displayValue") ?: "0" })
            },
        )
    }
    val (keepers, outfield) = players.partition { it.child("position")?.text("abbreviation") == "G" }
    val (starters, substitutes) = outfield.partition { it.text("starter") == "true" }
    val groups = listOfNotNull(
        group("Starters", starters, soccerColumns),
        group("Substitutes", substitutes, soccerColumns),
        group("Goalkeepers", keepers, goalkeeperColumns),
    )
    LiveTvSportsBox(isHome = team.text("homeAway") == "home", teamId = team.child("team")?.text("id"), groups = groups)
        .takeIf { groups.isNotEmpty() }
}

private val skippedHockeyPlays = setOf("Face Off", "Stoppage", "Period Start")

internal fun parseEspnPlays(root: JsonObject, category: LiveTvSportsCategory, isHome: (String?) -> Boolean?): List<LiveTvSportsPlayGroup> {
    root.child("drives")?.let { drives -> return footballDrives(drives, isHome) }
    if (category == LiveTvSportsCategory.Soccer) return soccerCommentary(root, isHome)
    val plays = root.list("plays").filter { play ->
        val type = play.child("type")?.text("text")
        when (category) {
            LiveTvSportsCategory.Baseball -> type == "Play Result" || play.text("scoringPlay") == "true"
            LiveTvSportsCategory.Hockey -> type !in skippedHockeyPlays
            else -> true
        }
    }.let { if (category == LiveTvSportsCategory.Baseball) it.withoutRepeatedRuns() else it }
    return plays.groupBy { periodTitle(it.child("period"), category) }
        .map { (title, members) ->
            LiveTvSportsPlayGroup(title, null, null, members.mapNotNull { readPlay(it, category, isHome) }.distinct().asReversed())
        }
        .filter { it.plays.isNotEmpty() }
        .asReversed()
}

internal fun periodTitle(period: JsonObject?, category: LiveTvSportsCategory): String {
    val number = period?.text("number")?.toIntOrNull() ?: return period?.text("displayValue").orEmpty()
    return when (category) {
        LiveTvSportsCategory.Baseball -> "${if (period.text("type") == "Top") "Top" else "Bottom"} ${ordinal(number)}"
        LiveTvSportsCategory.Football -> if (number > 4) "OT" else "Q$number"
        else -> period.text("displayValue") ?: ordinal(number)
    }
}

internal fun ordinal(number: Int): String = number.toString() + when {
    number % 100 in 11..13 -> "th"
    number % 10 == 1 -> "st"
    number % 10 == 2 -> "nd"
    number % 10 == 3 -> "rd"
    else -> "th"
}

private fun readPlay(
    play: JsonObject,
    category: LiveTvSportsCategory,
    isHome: (String?) -> Boolean?,
    side: Boolean? = null,
    prefix: String? = null,
): LiveTvSportsPlay? {
    val text = play.text("text") ?: play.child("type")?.text("text") ?: return null
    val isScoring = play.text("scoringPlay") == "true" || (category == LiveTvSportsCategory.AustralianFootball && play.text("scoringPlay") == null)
    return LiveTvSportsPlay(
        clock = listOfNotNull(prefix, play.child("clock")?.text("displayValue")).joinToString(" "),
        text = text,
        score = listOf(play.text("awayScore"), play.text("homeScore")).takeIf { isScoring && null !in it }?.joinToString("–"),
        isScoring = isScoring,
        isHome = isHome(play.child("team")?.text("id")) ?: side,
    )
}

private fun footballDrives(drives: JsonObject, isHome: (String?) -> Boolean?): List<LiveTvSportsPlayGroup> {
    val current = drives.child("current")
    val all = drives.list("previous").filter { it.text("id") != current?.text("id") } + listOfNotNull(current)
    return all.mapNotNull { drive ->
        val team = drive.child("team")
        val side = isHome(team?.text("id"))
        val plays = drive.list("plays").mapNotNull { play ->
            readPlay(play, LiveTvSportsCategory.Football, { null }, side, periodTitle(play.child("period"), LiveTvSportsCategory.Football))
        }
        LiveTvSportsPlayGroup(
            title = listOfNotNull(team?.text("shortDisplayName") ?: team?.text("abbreviation"), drive.text("displayResult")).joinToString(" · "),
            subtitle = drive.text("description"),
            isHome = side,
            plays = plays.asReversed(),
        ).takeIf { plays.isNotEmpty() }
    }.asReversed()
}

private fun soccerCommentary(root: JsonObject, isHome: (String?) -> Boolean?): List<LiveTvSportsPlayGroup> {
    val sides = root.list("rosters").mapNotNull { it.child("team") }.associate { it.text("displayName") to isHome(it.text("id")) }
    return root.list("commentary")
        .groupBy { it.child("play")?.child("period")?.text("number")?.toIntOrNull() ?: 0 }
        .toList()
        .let { groups ->
            // Lines without a play, such as the line-ups, belong to the half that follows them.
            val loose = groups.firstOrNull { it.first == 0 }?.second.orEmpty()
            val halves = groups.filter { it.first != 0 }.sortedBy { it.first }
            if (halves.isEmpty()) listOf(1 to loose) else halves
        }
        .map { (half, lines) ->
            LiveTvSportsPlayGroup(
                title = when (half) {
                    1 -> "1st half"
                    2 -> "2nd half"
                    5 -> "Penalties"
                    else -> "Extra time"
                },
                subtitle = null,
                isHome = null,
                plays = lines.mapNotNull { line ->
                    val play = line.child("play")
                    LiveTvSportsPlay(
                        clock = line.child("time")?.text("displayValue").orEmpty(),
                        text = line.text("text") ?: return@mapNotNull null,
                        score = null,
                        isScoring = play?.child("type")?.text("type").orEmpty().let { it.startsWith("goal") || it.startsWith("penalty---scored") || it == "own-goal" },
                        isHome = sides[play?.child("team")?.text("displayName")],
                    )
                }.asReversed(),
            )
        }
        .filter { it.plays.isNotEmpty() }
        .asReversed()
}

internal fun parseEspnInjuries(root: JsonObject, isHome: (String?) -> Boolean?): List<LiveTvSportsInjury> =
    root.list("injuries").flatMap { team ->
        val side = isHome(team.child("team")?.text("id"))
        team.list("injuries").mapNotNull { injury ->
            val details = injury.child("details")
            LiveTvSportsInjury(
                athlete = injury.child("athlete")?.let { parseEspnAthlete(it) } ?: return@mapNotNull null,
                isHome = side,
                status = injury.text("status") ?: return@mapNotNull null,
                detail = listOfNotNull(details?.text("side")?.takeIf { it != "Not Specified" }, details?.text("type")).joinToString(" ")
                    .takeIf { it.isNotBlank() },
            )
        }
    }.sortedBy { it.isHome }

internal fun parseEspnSeries(root: JsonObject): LiveTvSportsSeries? {
    val all = root.list("seasonseries")
    val series = all.firstOrNull { it.text("type") == "season" } ?: all.firstOrNull() ?: return null
    return LiveTvSportsSeries(
        title = series.text("title") ?: return null,
        summary = series.text("summary") ?: return null,
        meetings = series.list("events").mapNotNull { game ->
            val sides = game.list("competitors")
            val home = sides.firstOrNull { it.text("homeAway") == "home" } ?: return@mapNotNull null
            val away = sides.firstOrNull { it.text("homeAway") == "away" } ?: return@mapNotNull null
            LiveTvSportsMeeting(
                startMillis = game.text("date")?.let(::parseEspnDate),
                away = away.child("team")?.let { it.text("abbreviation") ?: it.text("displayName") } ?: return@mapNotNull null,
                home = home.child("team")?.let { it.text("abbreviation") ?: it.text("displayName") } ?: return@mapNotNull null,
                score = listOf(away.text("score"), home.text("score")).takeIf { null !in it && game.text("status") == "post" }?.joinToString("–").orEmpty(),
            )
        }.sortedByDescending { it.startMillis }.filter { it.score.isNotEmpty() }.take(MAX_MEETINGS),
    )
}

private const val MAX_MEETINGS = 6

/** How likely the home team is to win, from 0 to 100. */
internal fun parseEspnWinChance(root: JsonObject): Int? {
    root.list("winprobability").lastOrNull()?.text("homeWinPercentage")?.toDoubleOrNull()?.let { return (it * 100).roundToInt().coerceIn(0, 100) }
    return root.child("predictor")?.child("homeTeam")?.text("gameProjection")?.toDoubleOrNull()?.roundToInt()?.coerceIn(0, 100)
}

internal fun parseEspnRoster(root: JsonObject): List<LiveTvSportsRosterGroup> {
    val entries = root.list("athletes")
    if (entries.any { it["items"] != null }) {
        return entries.mapNotNull { group ->
            val players = group.list("items").mapNotNull { parseEspnAthlete(it) }.sortedByNumber()
            LiveTvSportsRosterGroup(group.text("position")?.let(::rosterTitle), players).takeIf { players.isNotEmpty() }
        }
    }
    val places = listOf("Goalkeeper", "Defender", "Midfielder", "Forward", "Guard", "Center")
    return entries.mapNotNull { parseEspnAthlete(it) }
        .groupBy { it.position }
        .toList()
        .sortedBy { (place, _) -> places.indexOf(place).takeIf { it >= 0 } ?: places.size }
        .map { (place, players) -> LiveTvSportsRosterGroup(place, players.sortedByNumber()) }
}

private fun rosterTitle(raw: String): String = when (raw) {
    "specialTeam" -> "Special teams"
    "injuredReserveOrOut" -> "Injured reserve or out"
    "practiceSquad" -> "Practice squad"
    else -> raw.split(camelCase).joinToString(" ").lowercase().replaceFirstChar(Char::uppercase)
}

private fun List<LiveTvSportsAthlete>.sortedByNumber() = sortedWith(compareBy({ it.number?.toIntOrNull() ?: Int.MAX_VALUE }, { it.name }))

internal fun parseEspnProfile(bio: JsonObject?, overview: JsonObject?): LiveTvSportsProfile {
    val raw = bio?.child("athlete")
    val summary = raw?.child("statsSummary")
    return LiveTvSportsProfile(
        athlete = raw?.let { parseEspnAthlete(it) },
        team = raw?.child("team")?.let { it.text("displayName") ?: it.text("name") },
        facts = raw?.let(::profileFacts).orEmpty(),
        headlineTitle = summary?.text("displayName"),
        headlines = summary?.list("statistics").orEmpty().mapNotNull { stat ->
            LiveTvSportsHeadline(
                label = stat.text("displayName") ?: return@mapNotNull null,
                value = stat.text("displayValue") ?: return@mapNotNull null,
                rank = stat.text("rankDisplayValue"),
            )
        },
        season = overview?.child("statistics")?.let(::seasonTable),
        recent = overview?.child("gameLog")?.let(::recentTables).orEmpty(),
    )
}

private fun profileFacts(raw: JsonObject): List<LiveTvSportsFact> = listOfNotNull(
    raw.text("age")?.let { LiveTvSportsFact(LiveTvSportsFact.Kind.Age, it) },
    raw.text("displayHeight")?.let { LiveTvSportsFact(LiveTvSportsFact.Kind.Height, it) },
    raw.text("displayWeight")?.let { LiveTvSportsFact(LiveTvSportsFact.Kind.Weight, it) },
    raw.text("displayBirthPlace")?.let { LiveTvSportsFact(LiveTvSportsFact.Kind.Birthplace, it) },
    raw.text("citizenship")?.let { LiveTvSportsFact(LiveTvSportsFact.Kind.Country, it) },
    raw.child("college")?.text("name")?.let { LiveTvSportsFact(LiveTvSportsFact.Kind.College, it) },
    raw.text("displayExperience")?.let { LiveTvSportsFact(LiveTvSportsFact.Kind.Experience, it) },
    raw.text("displayDraft")?.let { LiveTvSportsFact(LiveTvSportsFact.Kind.Draft, it) },
    raw.text("displayBatsThrows")?.let { LiveTvSportsFact(LiveTvSportsFact.Kind.BatsThrows, it) },
    raw.list("injuries").firstOrNull()?.text("status")?.let { LiveTvSportsFact(LiveTvSportsFact.Kind.Injury, it) },
)

private fun statColumns(table: JsonObject): List<LiveTvSportsStatColumn> {
    val names = table.texts("displayNames")
    return table.texts("labels").mapIndexed { index, label -> LiveTvSportsStatColumn(label, names.getOrNull(index) ?: label) }
}

private fun seasonTable(table: JsonObject): LiveTvSportsStatTable? {
    val columns = statColumns(table)
    val rows = table.list("splits").mapNotNull { split ->
        val values = split.texts("stats", keepBlank = true)
        LiveTvSportsStatTableRow(split.text("displayName") ?: return@mapNotNull null, values).takeIf { values.size == columns.size }
    }
    return LiveTvSportsStatTable(null, columns, rows).takeIf { columns.isNotEmpty() && rows.isNotEmpty() }
}

private fun recentTables(log: JsonObject): List<LiveTvSportsStatTable> {
    val games = log.child("events") ?: return emptyList()
    return log.list("statistics").mapNotNull { table ->
        val columns = statColumns(table)
        val rows = table.list("events").mapNotNull { entry ->
            val values = entry.texts("stats", keepBlank = true)
            val game = games.child(entry.text("eventId") ?: return@mapNotNull null) ?: return@mapNotNull null
            val opponent = game.child("opponent")
            LiveTvSportsStatTableRow(
                title = listOfNotNull(game.text("atVs"), opponent?.text("abbreviation") ?: opponent?.text("displayName")).joinToString(" "),
                values = values,
                result = listOfNotNull(game.text("gameResult"), game.text("score")).joinToString(" ").takeIf { it.isNotBlank() },
                startMillis = game.text("gameDate")?.let(::parseEspnDate),
            ).takeIf { values.size == columns.size }
        }.sortedByDescending { it.startMillis }
        LiveTvSportsStatTable(
            title = table.text("displayName")?.takeIf { it.first().isUpperCase() },
            columns = columns,
            rows = rows,
        ).takeIf { columns.isNotEmpty() && rows.isNotEmpty() }
    }
}

private fun JsonObject.child(key: String): JsonObject? = this[key] as? JsonObject

private fun JsonObject.list(key: String): List<JsonObject> = (this[key] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }

private fun JsonObject.text(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotBlank)

private fun JsonObject.texts(key: String, keepBlank: Boolean = false): List<String> =
    (this[key] as? JsonArray).orEmpty().map { (it as? JsonPrimitive)?.contentOrNull?.trim().orEmpty() }.filter { keepBlank || it.isNotEmpty() }
