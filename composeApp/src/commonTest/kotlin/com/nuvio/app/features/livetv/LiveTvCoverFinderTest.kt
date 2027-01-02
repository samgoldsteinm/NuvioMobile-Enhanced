package com.nuvio.app.features.livetv

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class LiveTvCoverFinderTest {
    private val index = LiveTvLogoIndex().apply {
        listOf("ESPN.us", "ESPNPlus.us", "ABC.us", "ABC.au", "FOX.us", "TheFirst.us", "Bravo.ca", "Bravo.us", "Bravo.uk", "MTVIgman.ba", "One.de", "HBO.us", "Mo.us").forEach {
            add(it, "https://l/$it.png", "PNG", isInUse = true)
        }
        add("ABC.us", "https://l/kmgh.png", "PNG", isInUse = true, feed = "KMGHTV", width = 900)
        add("CBS.us", "https://l/keye.png", "PNG", isInUse = true, feed = "KEYETV", width = 900)
        add("CBS.us", "https://upload.wikimedia.org/cbsnet.png", "PNG", isInUse = true, width = 960)
        add("Both.us", "https://images.pluto.tv/both/pluto.png", "PNG", isInUse = true, width = 576)
        add("Both.us", "https://upload.wikimedia.org/both.png", "PNG", isInUse = true, width = 960)
        add("Wiki.us", "https://upload.wikimedia.org/w.png", "PNG", isInUse = true, width = 1000)
        add("Wiki.us", "https://l/small.png", "JPEG", isInUse = true, width = 100)
        add("Old.us", "https://l/old.png", "PNG", isInUse = false)
        add("Drawn.us", "https://l/drawn.svg", "SVG", isInUse = true)
    }

    private fun cover(name: String, country: String? = null, home: String = "", epgId: String? = null) =
        index.coverFor(LiveTvCoverWish("x", setOf(name), setOfNotNull(epgId), country), home)?.substringAfterLast("/")?.substringBefore(".png")

    @Test
    fun aFullNameGetsTheLogoOfItsCountry() {
        assertEquals("ESPN.us", cover("ESPN HD"))
        assertEquals("Bravo.us", cover("Bravo"))
        assertEquals("Bravo.ca", cover("Bravo", home = "ca"))
        assertEquals("Bravo.uk", cover("UK: Bravo", country = "gb"))
        assertNull(cover("Bravo", country = "mx"))
        assertEquals("ABC.au", cover("Channel", epgId = "ABC.au@HD"))
    }

    @Test
    fun aNameFromFarAwayMustSayEnough() {
        assertEquals("MTVIgman.ba", cover("MTV Igman"))
        assertNull(cover("One"))
        assertNull(cover("Mo"))
    }

    @Test
    fun onlyWellKnownNetworksCoverLongerNames() {
        assertEquals("ESPNPlus.us", cover("ESPN+ 214"))
        assertEquals("HBO.us", cover("Hbo Max Original 6"))
        assertEquals("FOX.us", cover("FOX 41 [yakima]"))
        assertEquals("kmgh", cover("Denver, Co Kmgh ABC 7"))
        assertEquals("kmgh", cover("ABC 7 (kmgh) Denver"))
        assertEquals("ABC.us", cover("ABC 7 (wjla) Washington"))
        assertEquals("cbsnet", cover("CBS 62 (WWJ)"))
        assertEquals("keye", cover("CBS 42 (KEYE) Austin"))
        assertEquals("FOX.us", cover("FOX 31 (kmgh)"))
        assertEquals("small", cover("Wiki"))
        assertEquals("both", cover("Both"))
        assertEquals(liveTvChannelTraits("Big Ten Network", null).key, liveTvChannelTraits("\uD83D\uDCFA Big Ten Network (btn )", null).key)
        assertNull(cover("The First 48 By A&e"))
        assertNull(cover("Fantastic Mr Fox"))
        assertNull(cover("Foxtrot 3"))
        assertNull(cover("FOX 41", country = "au"))
    }

    @Test
    fun oldAndUnusableLogosAreLeftOut() {
        assertNull(cover("Old"))
        assertNull(cover("Drawn"))
    }

    @Test
    fun aLogoOfMostChannelsIsNotTheirs() {
        assertEquals("a", sharedLogo(listOf("a", "a", "a", "a", "b", null)))
        assertNull(sharedLogo(listOf("a", "b", "c", "d", "a", "e")))
        assertNull(sharedLogo(listOf("a", "a")))
    }

    @Test
    fun drawnNameCardsAreReplacedAndRealPicturesStay() {
        fun channel(name: String, logo: String?) = LiveTvChannel(id = name, name = name, streamUrl = name, logoUrl = logo)
        val cards = (1..30).map { channel("Show $it", "https://a/card?name=$it" + if (it > 28) "&lb=https%3A%2F%2Fl%2Fbadge.png" else "") }
        val pictures = (1..30).map { channel("Passed on $it", "https://a/img?url=https%3A%2F%2Fl%2F$it.png") }
        val channels = cards + pictures + channel("ESPN", "https://a/card?name=espn") + channel("HBO", null) + channel("ABC", "https://l/own.png")
        val found = index.findCovers(channels, "")
        assertEquals(mapOf("ESPN" to "https://l/ESPN.us.png#cover", "HBO" to "https://l/HBO.us.png#cover"), found.covers)
        assertEquals(30, found.missingCount)
    }

    @Test
    fun namesOfAddonsAreTidied() {
        mapOf(
            "📺 FOX 41 [yakima]" to "FOX 41 Yakima",
            "📺 ABC 7 (kmgh) Denver" to "ABC 7 KMGH Denver",
            "📺 Big Ten Network (btn )" to "Big Ten Network",
            "📺 Heroes & Icons (h&i)" to "Heroes & Icons",
            "📺 NBC 13 (keci) Missoula (h)" to "NBC 13 KECI Missoula",
            "📺 TNT [EAST]" to "TNT East",
            "📺 HBO 2 [WEST]" to "HBO 2 West",
            "📺 Hbo Zone" to "HBO Zone",
            "📺 ABC 25 [disctrict Of Columbia]" to "ABC 25 Disctrict of Columbia",
            "🔴 LIVE: NFL 07 1pm Buccaneers At Falcons" to "LIVE: NFL 07 1pm Buccaneers At Falcons",
            "⚽️ beIN Sports 🇺🇸" to "beIN Sports",
            "Canal+ Décalé" to "Canal+ Décalé",
            "📺" to "📺",
            "24/7 Charmed" to "24/7 Charmed",
        ).forEach { (given, shown) -> assertEquals(shown, tidyChannelName(given)) }
        assertEquals("FOX 41 [yakima]", withoutPictures("📺 FOX 41 [yakima]"))
        assertEquals("US★ ESPN", withoutPictures("US★ ESPN"))
    }
}
