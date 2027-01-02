package com.nuvio.app.features.livetv

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LiveTvSameChannelTest {

    private fun key(name: String) = liveTvChannelTraits(name, null).key

    @Test
    fun labelsDoNotMakeAnotherChannel() {
        listOf("CNN", "CNN HD", "US: CNN FHD", "USA | CNN", "US - CNN", "CNN (US)", "CNN [1080p]", "\uD83C\uDDFA\uD83C\uDDF8 CNN", "CNN USA", "CNN \u1D34\u1D30", "|EN| CNN HEVC", "CNN (backup)")
            .forEach { assertEquals("cnn", key(it), it) }
        assertEquals(key("ESPN 2"), key("ESPN2 HD"))
        assertEquals(key("A&E"), key("A & E HD"))
        assertEquals(key("The Weather Channel"), key("Weather Channel"))
        assertEquals("usanetwork", key("USA Network"))
    }

    @Test
    fun otherChannelsStayApart() {
        listOf(
            "ESPN" to "ESPN2", "ESPN" to "ESPN+", "CBS Detroit" to "CBS Miami", "CBS (WCCO) Minneapolis" to "CBS (KCNC) Denver",
            "HBO East" to "HBO West", "WWE" to "WWE Raw", "Fox News" to "Fox Sports", "Sky Sports 1" to "Sky Sports 11", "BBC One" to "BBC One Wales",
        ).forEach { (one, other) -> assertTrue(key(one) != key(other), "$one / $other") }
    }

    @Test
    fun gamesAreNeverMerged() {
        listOf("Lions vs Bears", "Detroit @ Chicago", "PPV 3", "NBA Game 12", "UFC 310 Main Card", "Boxing 21:00", "Event #4").forEach { assertNull(key(it), it) }
    }

    @Test
    fun oneCbsFromAPlaylistAndAnAddon() {
        val merged = listOf(channel("p1", "CBS"), channel("x", "NBC"), channel("a1", "US: CBS FHD", addon = true), channel("p2", "CBS SD")).mergedLiveTvChannels()
        assertEquals(listOf("p1", "x"), merged.channels.map { it.id })
        assertEquals(listOf("p1", "a1", "p2"), merged.channels.first().sources.map { it.id })
        assertEquals(listOf("a1", "p1", "p2"), merged.channels.first().sources.bestSourcesFirst().map { it.id })
        assertEquals(listOf("p2", "p1", "a1"), merged.channels.first().sources.bestSourcesFirst(worked = setOf("p2"), failed = setOf("a1")).map { it.id })
    }

    @Test
    fun aPlaylistGoesFirstWhenThePictureIsTheSame() {
        assertEquals(listOf("p", "a"), listOf(channel("a", "CBS HD", addon = true), channel("p", "CBS")).bestSourcesFirst().map { it.id })
    }

    @Test
    fun countriesAndLanguagesStayApart() {
        val merged = listOf(
            channel("us", "US: Discovery"), channel("pl", "PL: Discovery"), channel("none", "Discovery"), channel("us2", "Discovery HD", epgId = "Discovery.us"),
        ).mergedLiveTvChannels()
        assertEquals(listOf("us", "pl", "none"), merged.channels.map { it.id })
        assertEquals(listOf("us", "us2"), merged.channels.first().sources.map { it.id })
        val languages = listOf(channel("en", "Cartoon", languages = listOf("eng")), channel("es", "Cartoon", languages = listOf("spa"))).mergedLiveTvChannels()
        assertEquals(2, languages.channels.size)
    }

    @Test
    fun savedThingsCountForEverySource() {
        val merged = listOf(channel("a", "CNN"), channel("b", "CNN HD"), channel("c", "HGTV")).mergedLiveTvChannels()
        assertEquals(setOf("a", "c"), merged.favorites(setOf("b", "c")))
        assertEquals(listOf("a", "c"), merged.recents(listOf("b", "a", "c")))
        val show = listOf(LiveTvEpgProgram("News", 0, 10))
        assertEquals(show, merged.programs(mapOf("b" to show))["a"])
    }

    @Test
    fun aMergedChannelIsInTheCategoriesOfAllItsSources() {
        val merged = listOf(channel("a", "CNN", group = "News"), channel("b", "CNN HD", group = "Cable", addon = true)).mergedLiveTvChannels().channels.single()
        listOf("News", "Cable", "Add-on").forEach { assertTrue(merged.isInLiveTvCategory(it, "Other"), it) }
        assertFalse(merged.isInLiveTvCategory("Other", "Other"))
    }

    @Test
    fun nextGoesThroughEverySourceOnce() = runTest {
        val shown = listOf(channel("sd", "CBS SD"), channel("dead", "CBS 4K"), channel("slow", "CBS FHD", addon = true), channel("hd", "CBS HD", addon = true)).mergedLiveTvChannels().channels.single()
        val session = LiveTvChannelSession(shown, emptySet(), emptySet(), backgroundScope) { source ->
            when (source.id) {
                "dead" -> error("gone")
                "slow" -> { delay(10_000); listOf(ready(source, "late")) }
                "hd" -> listOf(ready(source, "one"), ready(source, "two"), ready(source, "one"))
                else -> listOf(ready(source, source.streamUrl))
            }
        }
        val played = generateSequence { Unit }.take(0).toMutableList<Any>()
        val first = session.next()
        assertEquals("one", first?.playable?.streamUrl)
        assertEquals("sd", first?.playable?.id)
        assertEquals("CBS SD", first?.playable?.name)
        assertTrue(session.hasSwitched)
        while (true) played += session.next()?.playable?.streamUrl ?: break
        assertEquals(listOf<Any>("two", "url:sd", "late"), played)
        assertFalse(session.hasNext)
        session.restart()
        assertTrue(session.hasNext)
    }

    @Test
    fun aSingleSourceIsNotOfferedAgain() = runTest {
        val session = LiveTvChannelSession(channel("only", "CBS"), emptySet(), emptySet(), backgroundScope) { listOf(ready(it, "one")) }
        assertEquals("one", session.next()?.playable?.streamUrl)
        session.restart()
        assertFalse(session.hasNext)
        assertFalse(session.hasSwitched)
    }

    @Test
    fun aSlowAddonIsAskedOnceAndASilentAddressComesLast() = runTest {
        var asked = 0
        val shown = listOf(channel("slow", "CBS FHD", addon = true), channel("sd", "CBS SD")).mergedLiveTvChannels().channels.single()
        val session = LiveTvChannelSession(shown, emptySet(), emptySet(), backgroundScope, answers = { it.playable.streamUrl != "silent" }) { source ->
            if (source.id == "sd") return@LiveTvChannelSession listOf(ready(source, "first"))
            asked++
            delay(12_000)
            listOf(ready(source, "silent"), ready(source, "second"))
        }
        assertEquals(listOf<String?>("first", "second", "silent", null), List(4) { session.next()?.playable?.streamUrl })
        assertEquals(1, asked)
    }

    private fun ready(source: LiveTvChannel, url: String) = LiveTvReadySource(source.id, "x", source.copy(streamUrl = url))

    private fun channel(
        id: String,
        name: String,
        addon: Boolean = false,
        group: String? = null,
        epgId: String? = null,
        languages: List<String> = emptyList(),
    ) = LiveTvChannel(
        id = id, name = name, streamUrl = "url:$id", group = group, epgId = epgId, languages = languages,
        addon = if (addon) LiveTvAddonVideo(manifestUrl = "m", addonName = "Add-on", type = "tv", id = id, poster = null) else null,
    )
}
