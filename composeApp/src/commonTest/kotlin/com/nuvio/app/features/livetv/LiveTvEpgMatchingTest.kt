package com.nuvio.app.features.livetv

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class LiveTvEpgMatchingTest {

    @Test
    fun aFeedGetsTheProgramsOfAnotherFeedOfItsChannel() {
        val guide = guide("A.us@West" to "A", "A.us@East" to "A")
        val programs = match(guide, channel("A one", "A.us@HD"), channel("A two", "A.us@West"))

        assertEquals("A.us@East", programs["A one"])
        assertEquals("A.us@West", programs["A two"])
    }

    @Test
    fun aFeedForAnotherCountryGetsNoPrograms() {
        val guide = guide("FailArmy.us@SD" to "FailArmy")
        val programs = match(guide, channel("FailArmy Poland", "FailArmy.us@Poland"), channel("FailArmy", "FailArmy.us@HD"))

        assertEquals(setOf("FailArmy"), programs.keys)
    }

    @Test
    fun theSameNameInAnotherCountryGetsNoPrograms() {
        val guide = guide("CN.us@East" to "Cartoon Network", "65ab" to "Fun")
        val programs = match(
            guide,
            channel("Cartoon Network (Pakistan)", "CartoonNetwork.pk@SD"),
            channel("Cartoon Network (United States)", "CartoonNetwork.us@SD"),
            channel("Cartoon Network"),
            channel("FR: Fun"),
            channel("Fun"),
        )

        assertEquals(setOf("Cartoon Network (United States)", "Cartoon Network", "Fun"), programs.keys)
    }

    @Test
    fun theNamesakeOfTheRightCountryIsFound() {
        val guide = guide("Sky.it" to "Sky News", "Sky.uk" to "Sky News")

        assertEquals("Sky.uk", match(guide, channel("UK: Sky News HD")).values.single())
    }

    @Test
    fun aGuideIsWorthTheChannelsThatNoOtherGuideHas() {
        val channels = listOf(channel("CBS"), channel("Golf"), channel("Fox"))
        val guides = listOf("first" to guide("1" to "CBS"), "same" to guide("2" to "CBS"), "more" to guide("3" to "CBS", "4" to "Golf"), "other" to guide("5" to "Polo"))
        val uses = liveTvGuideUses(channels, guides, matchEpgToChannels(channels, guides.map { it.second }))

        assertEquals(LiveTvGuideUse(channelCount = 1, usedCount = 1), uses["first"])
        assertEquals(LiveTvGuideUse(channelCount = 1, usedCount = 0), uses["same"])
        assertEquals(LiveTvGuideUse(channelCount = 2, usedCount = 1), uses["more"])
        assertEquals(LiveTvGuideUse(), uses["other"])
    }

    @Test
    fun plusIsPartOfTheName() {
        assertNotEquals(normalizeEpgChannelName("ESPN"), normalizeEpgChannelName("US: ESPN+ HD"))
        assertEquals(normalizeEpgChannelName("Canal Plus"), normalizeEpgChannelName("Canal+"))
        assertEquals("ae", normalizeEpgChannelName("A+E"))
    }

    @Test
    fun countriesAreRead() {
        assertEquals("us", liveTvCountryOfEpgId("CNN.us@HD"))
        assertEquals("us", liveTvCountryOfEpgId("CNN.us@SD"))
        assertEquals("gb", liveTvCountryOfEpgId("Nosey.us@UK"))
        assertEquals("gb", liveTvChannelCountry("UK: Sky News", null))
        assertEquals("pk", liveTvChannelCountry("Cartoon Network (Pakistan) (720p)", null))
        assertNull(liveTvChannelCountry("MTV (720p) [Not 24/7]", null))
        assertNull(liveTvChannelCountry("AR: MBC 1", null))
        assertNull(liveTvCountryOfEpgId("bbc.tv"))
    }

    @Test
    fun theGuideShowsEveryChannelWithListingsFirst() {
        val channels = listOf("none", "listed", "favorite").map { channel(it) }
        val programs = mapOf("listed" to listOf(LiveTvEpgProgram("Show", 0L, 3_600_000L)))

        assertEquals(
            listOf("favorite", "listed", "none"),
            liveTvGuideChannels(channels, programs, 0L, setOf("favorite")).map { it.id },
        )
        assertEquals(emptyList(), liveTvGuideChannels(channels, emptyMap(), 0L, emptySet()))
    }

    private fun match(guide: LiveTvEpgGuide, vararg channels: LiveTvChannel): Map<String, String> =
        matchEpgToChannels(channels.toList(), listOf(guide)).mapValues { (_, programs) -> programs.single().title }

    /** Every program is titled after its guide channel. */
    private fun guide(vararg channels: Pair<String, String>): LiveTvEpgGuide {
        val xml = buildString {
            append("<tv>")
            channels.forEach { (id, name) -> append("<channel id=\"$id\"><display-name>$name</display-name></channel>") }
            channels.forEach { (id, _) ->
                append("<programme start=\"20261231100000 +0000\" stop=\"20261231110000 +0000\" channel=\"$id\"><title>$id</title></programme>")
            }
            append("</tv>")
        }
        return LiveTvXmltvReader(windowStartMillis = 0L, windowEndMillis = Long.MAX_VALUE).apply { read(xml.encodeToByteArray()) }.finish()
    }

    private fun channel(name: String, epgId: String? = null) =
        LiveTvChannel(id = name, name = name, streamUrl = "http://localhost/$name", epgId = epgId)
}
