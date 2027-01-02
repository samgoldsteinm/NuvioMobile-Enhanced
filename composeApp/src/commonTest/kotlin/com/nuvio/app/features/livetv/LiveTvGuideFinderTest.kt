package com.nuvio.app.features.livetv

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LiveTvGuideFinderTest {
    private val listing = """
        202701011735


        -- epg_ripper_US2 --

        Bravo.HD.us2
        Comedy.Central.HD.(Pacific).us2
        Comedy.Central.us2

        -- epg_ripper_UK1 --

        Comedy.Central.uk
        BBC.One.uk

        -- epg_ripper_DUMMY_CHANNELS --

        Anything.dummy

        -- epg_ripper_RAKUTEN1 --

        Mystery.TV.rakuten
    """.trimIndent()
    private val guides = parseFreeGuideListing(listing, ::normalizeEpgChannelName, ::liveTvRegionLabel)

    private fun wish(name: String, country: String? = null) = LiveTvGuideWish("$name$country", setOf(normalizeEpgChannelName(name)), country)

    @Test
    fun theListingNamesTheGuidesAndTheirChannels() {
        assertEquals(listOf("United States (US2)", "United Kingdom (UK1)", "Rakuten"), guides.map { it.name })
        assertEquals(listOf("us", "gb", null), guides.map { it.country })
        assertEquals(setOf("bravo", "comedycentral"), guides[0].channelNames)
        assertTrue(guides[0].url.endsWith("/epg_ripper_US2.xml.gz"))
    }

    @Test
    fun theBestGuidesAreTriedFirstAndOnlyUsefulOnesAreKept() = runTest {
        val wishes = listOf(wish("Bravo", "us"), wish("Comedy Central", "us"), wish("Mystery TV"), wish("Comedy Central", "gb"), wish("Nowhere"))
        val tried = mutableListOf<String>()
        val found = LiveTvGuideFinder(wishes, guides, emptySet()).find({ tried += it.name }) { guide ->
            when (guide.name) {
                "United States (US2)" -> setOf("Bravous", "Comedy Centralus")
                "United Kingdom (UK1)" -> setOf("Comedy Centralgb")
                "Rakuten" -> emptySet()
                else -> error("unreachable")
            }
        }
        assertEquals("United States (US2)", tried.first())
        assertEquals(listOf("United States (US2)", "United Kingdom (UK1)"), found.guides.map { it.name })
        assertEquals(3, found.channelCount)
        assertEquals(false, found.allFailed)
        assertTrue("Pluto TV (US)" in tried)
    }

    @Test
    fun aGuideThatIsAlreadyThereIsNotTriedAgain() = runTest {
        val tried = mutableListOf<String>()
        val found = LiveTvGuideFinder(listOf(wish("Bravo", "us")), guides, setOf(guides[0].url)).find({ tried += it.name }) { error("offline") }
        assertTrue("United States (US2)" !in tried)
        assertTrue(found.guides.isEmpty() && found.allFailed)
    }

    @Test
    fun numberedCountriesAndWestCoastFeedsAreKnown() {
        assertEquals("us", liveTvCountryOfEpgId("CNN.us2"))
        assertEquals("us", liveTvCountryOfEpgId("WABC.us_locals1"))
        assertEquals("gb", liveTvCountryOfEpgId("Dave.uk1"))
        assertEquals(null, liveTvCountryOfEpgId("Kanal.tv2"))
        val reader = LiveTvXmltvReader(0, Long.MAX_VALUE)
        reader.read(
            ("<tv>" + listOf("Bravo.(Pacific).us2" to "Late", "Bravo.HD.us2" to "Right").joinToString("") { (id, title) ->
                "<channel id=\"$id\"><display-name>Bravo</display-name></channel>" +
                    "<programme start=\"20270101100000 +0000\" stop=\"20270101110000 +0000\" channel=\"$id\"><title>$title</title></programme>"
            } + "</tv>").encodeToByteArray(),
        )
        val channel = LiveTvChannel(id = "1", name = "US: Bravo HD", streamUrl = "http://x")
        assertEquals("Right", matchEpgToChannels(listOf(channel), listOf(reader.finish())).getValue("1").single().title)
    }
}
