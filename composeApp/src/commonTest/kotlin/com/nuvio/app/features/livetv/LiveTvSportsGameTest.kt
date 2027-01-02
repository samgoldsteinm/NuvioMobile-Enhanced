package com.nuvio.app.features.livetv

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LiveTvSportsGameTest {
    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject
    private val isHome: (String?) -> Boolean? = { id -> mapOf("1" to true, "2" to false)[id] }

    @Test
    fun hockeyShowsTheScoringNumbersFirst() {
        val root = json("""{"boxscore":{"players":[{"team":{"id":"1"},"statistics":[
            {"name":"defenses","labels":["BS","G","YTDG","A"],"descriptions":["Shots blocked.","Goals.","Season goals.","Assists."],
             "athletes":[{"athlete":{"id":"7","displayName":"Ray Bourque","jersey":"77"},"stats":["3","1","20","2"]}]},
            {"name":"skaters","labels":[],"athletes":[]}]}]}}""")
        val group = parseEspnBoxes(root, LiveTvSportsCategory.Hockey, "1").single().groups.single()
        assertEquals("Defense", group.title)
        assertEquals(listOf("G", "A", "BS"), group.columns.map { it.label })
        assertEquals(listOf("1", "2", "3"), group.rows.single().values)
    }

    @Test
    fun basketballLeavesOutPlayersWhoStayedOnTheBench() {
        val root = json("""{"boxscore":{"players":[{"team":{"id":"2"},"statistics":[{"labels":["MIN","PTS"],"totals":["","97"],"athletes":[
            {"starter":true,"athlete":{"id":"1","displayName":"A"},"stats":["30","20"]},
            {"starter":false,"athlete":{"id":"2","displayName":"B"},"stats":["8","4"]},
            {"starter":false,"didNotPlay":true,"athlete":{"id":"3","displayName":"C"},"stats":[]}]}]}]}}""")
        val box = parseEspnBoxes(root, LiveTvSportsCategory.Basketball, "1").single()
        assertEquals(false, box.isHome)
        assertEquals(listOf("Starters", "Bench"), box.groups.map { it.title })
        assertEquals(listOf("B"), box.groups[1].rows.map { it.athlete.name })
        assertEquals(listOf("", "97"), box.groups[1].totals)
    }

    @Test
    fun footballDrivesAreNewestFirstAndCountTheCurrentDriveOnce() {
        fun drive(id: String, team: String, play: String) = """{"id":"$id","description":"3 plays","displayResult":"Punt","team":{"id":"$team","shortDisplayName":"T$team"},
            "plays":[{"text":"$play 1","period":{"number":5},"clock":{"displayValue":"9:00"}},
            {"text":"$play 2","period":{"number":5},"clock":{"displayValue":"8:00"},"scoringPlay":true,"awayScore":3,"homeScore":7}]}"""
        val root = json("""{"drives":{"previous":[${drive("a", "1", "x")},${drive("b", "2", "y")}],"current":${drive("b", "2", "y")}}}""")
        val groups = parseEspnPlays(root, LiveTvSportsCategory.Football, isHome)
        assertEquals(listOf("T2 · Punt", "T1 · Punt"), groups.map { it.title })
        assertEquals(LiveTvSportsPlay("OT 8:00", "y 2", "3–7", isScoring = true, isHome = false), groups.first().plays.first())
    }

    @Test
    fun baseballKeepsOneLineForEachBatter() {
        val root = json("""{"plays":[
            {"type":{"text":"Ball"},"text":"Ball 1","period":{"type":"Top","number":1}},
            {"type":{"text":"Play Result"},"text":"Heim flied out.","period":{"type":"Top","number":1},"team":{"id":"2"}},
            {"type":{"text":"Play Result"},"text":"Lowe singled.","period":{"type":"Bottom","number":1},"team":{"id":"1"}}]}""")
        val groups = parseEspnPlays(root, LiveTvSportsCategory.Baseball, isHome)
        assertEquals(listOf("Bottom 1st", "Top 1st"), groups.map { it.title })
        assertEquals(listOf("Heim flied out."), groups.last().plays.map { it.text })
    }

    @Test
    fun aRunOnAWildPitchIsListedOnce() {
        fun run(type: String, text: String, away: Int) =
            """{"type":{"text":"$type"},"text":"$text","scoringPlay":true,"awayScore":$away,"homeScore":1,"period":{"type":"Top","number":6}}"""
        val root = json("""{"plays":[${run("Wild Pitch", "Bolte scored on wild pitch.", 1)},${run("Play Result", "Bolte scored.", 1)},${run("Play Result", "Heim homered.", 2)}]}""")
        val plays = parseEspnPlays(root, LiveTvSportsCategory.Baseball, isHome).single().plays
        assertEquals(listOf("Heim homered.", "Bolte scored on wild pitch."), plays.map { it.text })
    }

    @Test
    fun rosterIsGroupedAndSortedByNumber() {
        val grouped = parseEspnRoster(json("""{"athletes":[{"position":"specialTeam","items":[{"id":"1","displayName":"B","jersey":"9"},{"id":"2","displayName":"A","jersey":"4"}]},
            {"position":"offense","items":[]}]}"""))
        assertEquals("Special teams", grouped.single().title)
        assertEquals(listOf("4", "9"), grouped.single().players.map { it.number })
        val flat = parseEspnRoster(json("""{"athletes":[{"id":"1","displayName":"F","position":{"displayName":"Forward"}},{"id":"2","displayName":"G","position":{"displayName":"Goalkeeper"}}]}"""))
        assertEquals(listOf("Goalkeeper", "Forward"), flat.map { it.title })
    }

    @Test
    fun profileWorksWithOnlyOneOfItsTwoAnswers() {
        val overview = json("""{"gameLog":{"statistics":[{"displayName":"totals","labels":["PTS"],"displayNames":["Points"],"events":[{"eventId":"5","stats":["12"]},{"eventId":"6","stats":["30"]}]}],
            "events":{"5":{"atVs":"@","opponent":{"abbreviation":"DET"},"gameResult":"L","score":"90-97","gameDate":"2026-12-01T01:15:00.000+00:00"},
            "6":{"atVs":"vs","opponent":{"abbreviation":"BOS"},"gameDate":"2026-12-03T01:15:00.000+00:00"}}}}""")
        val profile = parseEspnProfile(null, overview)
        assertNull(profile.athlete)
        assertEquals(listOf("vs BOS", "@ DET"), profile.recent.single().rows.map { it.title })
        assertEquals("L 90-97", profile.recent.single().rows.last().result)
        assertNull(profile.recent.single().title)
        assertTrue(parseEspnProfile(json("{}"), json("{}")).isEmpty)
    }

    @Test
    fun liveCardKnowsWhoHasTheBall() {
        fun event(state: String, situation: String) = json("""{"id":"1","name":"g","date":"2026-12-01T01:15Z","competitions":[{"situation":$situation,
            "competitors":[{"homeAway":"home","team":{"id":"1","displayName":"H","color":"ba0c2f"},"curatedRank":{"current":8},"records":[{"summary":"12-1"}]},
            {"homeAway":"away","team":{"id":"2","displayName":"A"},"curatedRank":{"current":99}}],"status":{"type":{"state":"$state"}}}],"status":{"type":{"state":"$state"}}}""")
        val nfl = liveTvSportsLeagues.first { it.id == "nfl" }
        val football = """{"shortDownDistanceText":"2nd & 10","possessionText":"UGA 29","possession":"2","isRedZone":false}"""
        val live = parseEspnScoreboard(json("""{"events":[${event("in", football)}]}"""), nfl).single()
        assertEquals(LiveTvSportsSituation("2", "2nd & 10 at UGA 29", false), live.situation)
        assertEquals(listOf(null, 8), live.competitors.map { it.rank })
        assertEquals("12-1", live.competitors.last().record)
        assertEquals(0xFFBA0C2F, live.competitors.last().color)
        assertNull(parseEspnScoreboard(json("""{"events":[${event("post", football)}]}"""), nfl).single().situation)
        val baseball = """{"outs":1,"onFirst":true,"onSecond":false,"onThird":true}"""
        assertEquals("1 out, on 1st & 3rd", parseEspnScoreboard(json("""{"events":[${event("in", baseball)}]}"""), nfl).single().situation?.text)
    }

    @Test
    fun logosForDarkScreensAreUsedWhereTheyExist() {
        val host = "https://a.espncdn.com/"
        assertEquals("${host}combiner/i?img=/i/teamlogos/ncaa/500-dark/2294.png&w=96&h=96", compactEspnLogo("${host}i/teamlogos/ncaa/500/2294.png"))
        assertEquals("${host}combiner/i?img=/i/teamlogos/soccer/500/368.png&w=96&h=96", compactEspnLogo("${host}i/teamlogos/soccer/500/368.png"))
        assertEquals("https://other.example/logo.png", compactEspnLogo("https://other.example/logo.png"))
    }
}
