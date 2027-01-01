package com.nuvio.app.features.livetv

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LiveTvRegionsTest {
    @Test
    fun playlistLabelsSayTheRegion() {
        assertEquals("us", region("CNN", id = "CNN.us@HD"))
        assertEquals("gb", region("UK: BBC One"))
        assertEquals("ca", region("CAN: TSN 1"))
        assertEquals("us", region("US \u2605 ESPN"))
        assertEquals("pk", region("Cartoon Network (Pakistan)"))
        assertEquals("us", region("ABC 10 (WPLG) Miami"))
        assertEquals("us", region("Nickelodeon USA HD"))
        assertEquals("gb", region("Sky Sports", "UK | Sports"))
        assertEquals("gb", region("Sky News", "United Kingdom News"))
        assertEquals("us", region("ESPN", "US Locals"))
        assertEquals("us", region("ESPN", "USA"))
        assertEquals("us", region("ESPN", "USA TV Channels Sports"))
        assertEquals("us", region("Telemundo", "US Latino"))
        assertEquals("ca", region("TSN", "Canadian Sports"))
        assertEquals("za", region("SABC", "South Africa"))
        assertEquals("latam", region("Claro", "Latin America"))
        assertEquals("ca", region("TSN", country = "CA;US"))
        assertEquals("ca", region("TSN", "US | Sports", country = "Canada"))
    }

    @Test
    fun otherLabelsAreNotRegions() {
        assertEquals(null, region("AR: MBC 1"))
        assertEquals(null, region("SD: ESPN"))
        assertEquals(null, region("(gt) MSG"))
        assertEquals(null, region("English News", "English"))
        assertEquals(null, region("Movies", "Watch with us"))
        assertEquals(null, region("WSB", "Georgia Locals"))
        assertEquals(null, region("KOB", "New Mexico"))
        assertEquals(null, region("ESPN", "Sports", country = "INT"))
    }

    @Test
    fun languageAndRegionApplyTogether() {
        val all = listOf(
            channel("fox", "eng", "us"), channel("bbc", "eng", "gb"), channel("uni", "spa", "us"), channel("odd", "eng", null), channel("bare", null, null),
        )
        assertEquals(listOf("fox"), all.shown("eng-", "us-"))
        assertEquals(listOf("fox", "odd"), all.shown("eng-", "us"))
        assertEquals(listOf("fox", "odd", "bare"), all.shown("eng", "us"))
        assertEquals(listOf("fox", "uni"), all.shown("", "us-"))
        assertEquals(listOf("odd", "bare"), all.shown("", "?"))
        // Both are there, but not in one channel.
        assertEquals(emptyList(), all.shown("spa-", "gb-"))
        // No channel is from there any more.
        assertEquals(listOf("fox", "bbc", "odd"), all.shown("eng-", "de-"))
    }

    @Test
    fun countsFollowTheOtherChoice() {
        val all = listOf(channel("fox", "eng", "us"), channel("bbc", "eng", "gb"), channel("uni", "spa", "us"), channel("odd", "eng", null)).mergedLiveTvChannels()
        fun counts(language: String, region: String) = all.filteredBy(language, region).let { found ->
            found.languages.associate { it.code to it.channelCount } to found.regions.associate { it.code to it.channelCount }
        }
        assertEquals(mapOf("eng" to 3, "spa" to 1) to mapOf("us" to 1, "gb" to 1, "?" to 1), counts("eng-", ""))
        assertEquals(mapOf("eng" to 1, "spa" to 1) to mapOf("us" to 2, "gb" to 1, "?" to 1), counts("", "us-"))
        assertEquals(mapOf("eng" to 1, "spa" to 0) to mapOf("us" to 1, "gb" to 0), counts("spa-", "gb-"))
    }

    @Test
    fun oneLabeledSourceIsEnough() {
        val all = listOf(
            channel("a", "eng", null, "CBS"), channel("b", null, "us", "CBS"),
        ).mergedLiveTvChannels()
        assertEquals(1, all.channels.size)
        assertEquals(2, all.filteredBy("eng-", "us-").merged.channels.single().sources.size)
    }

    @Test
    fun savedChannelsKeepTheRegionOfTheirPlaylist() {
        val channels = parseM3uPlaylist("#EXTM3U\n#EXTINF:-1 tvg-country=\"CA\" group-title=\"Sports\",TSN\nhttp://localhost/1\n#EXTINF:-1 group-title=\"UK | News\",Sky\nhttp://localhost/2")
        assertEquals(listOf<String?>("ca", "gb"), channels.map { it.region })
    }

    @Test
    fun namesAreReadable() {
        assertEquals(
            listOf("United States", "United Kingdom", "Isle of Man", "Trinidad & Tobago", "U.S. Virgin Islands", "St. Lucia", "Hong Kong", "Latin America"),
            listOf("us", "gb", "im", "tt", "vi", "lc", "hk", "latam").map(::liveTvRegionLabel),
        )
    }

    @Test
    fun aLargeListIsQuick() {
        val all = (1..30_000).map { channel("$it", if (it % 3 == 0) "eng" else "spa", if (it % 2 == 0) "us" else "mx", "C$it") }.mergedLiveTvChannels()
        val start = kotlin.time.TimeSource.Monotonic.markNow()
        assertEquals(5_000, all.filteredBy("eng-", "us-").merged.channels.size)
        assertTrue(start.elapsedNow().inWholeMilliseconds < 1_500)
    }

    private fun region(name: String, group: String? = null, id: String? = null, country: String? = null) = guessLiveTvRegion(name, group, id, country)

    private fun List<LiveTvChannel>.shown(language: String, region: String) =
        mergedLiveTvChannels().filteredBy(language, region).merged.channels.map { it.id }

    private fun channel(id: String, language: String?, region: String?, name: String = id) =
        LiveTvChannel(id = id, name = name, streamUrl = "http://localhost/$id", languages = listOfNotNull(language), region = region)
}
