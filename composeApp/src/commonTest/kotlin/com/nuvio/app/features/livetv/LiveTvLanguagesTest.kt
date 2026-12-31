package com.nuvio.app.features.livetv

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LiveTvLanguagesTest {

    @Test
    fun playlistLabelsAreUnderstood() {
        assertEquals("eng", guess("US: ESPN HD"))
        assertEquals("eng", guess("UK | BBC One"))
        assertEquals("fra", guess("[FR] TF1"))
        assertEquals("deu", guess("DE - RTL"))
        assertEquals("eng", guess("ESPN", "USA Sports"))
        assertEquals("eng", guess("ESPN", "US| SPORTS"))
        assertEquals("spa", guess("US: Telemundo", "US Latino"))
        assertEquals("spa", guess("CNN en Espa\u00f1ol", "News", "CNNenEspanol.us@SD"))
        assertEquals("fra", guess("TVA", "Canada French"))
        assertEquals("eng", guess("CNN (720p)", "News", "CNN.us@SD"))
        assertEquals("fra", guess("Any", language = "fr"))
        assertEquals("ita", guess("Any", language = "Italian;English"))
        assertEquals("ara", guess("\u0627\u0644\u062c\u0632\u064a\u0631\u0629"))
        assertEquals(null, guess("Movie Channel", "Movies"))
        assertEquals(null, guess("IT Crowd", "Comedy"))
    }

    @Test
    fun playlistsSayTheLanguage() {
        val channels = parseM3uPlaylist(
            "#EXTM3U\n#EXTINF:-1 tvg-language=\"German\",Eins\nhttp://localhost/1\n#EXTINF:-1,Zwei\nhttp://localhost/2",
        )

        assertEquals(listOf(listOf("deu"), emptyList()), channels.map { it.languages })
    }

    @Test
    fun publicLanguagesReplaceGuesses() {
        val channels = listOf("CNN.us@SD", "Cinco.us@HD", "Odd.xx@SD").map { channel(it, it) }
        assertTrue(usesPublicLiveTvIds(channels))
        assertFalse(usesPublicLiveTvIds(listOf(channel("a", "espn.us"))))

        val known = parsePublicLiveTvLanguages(
            """[{"channel":"CNN.us","id":"SD","is_main":true,"languages":["eng"],"alt_names":[]},
                {"channel":"Cinco.us","id":"SD","is_main":true,"languages":["spa","eng"]}]""",
        )
        val all = channels.withPublicLanguages(known)

        assertEquals(listOf("CNN.us@SD", "Cinco.us@HD"), all.inLiveTvLanguage("eng").map { it.id })
        assertEquals(listOf("Odd.xx@SD"), all.inLiveTvLanguage(LIVE_TV_LANGUAGE_UNKNOWN).map { it.id })
        assertEquals(3, all.inLiveTvLanguage("").size)
        // A language that went away with its playlist does not leave the screen empty.
        assertEquals(3, all.inLiveTvLanguage("kor").size)
        assertEquals(
            listOf(LiveTvLanguageOption("eng", "English", 2), LiveTvLanguageOption("spa", "Spanish", 1), LiveTvLanguageOption("?", "Other", 1)),
            liveTvLanguageOptions(all, "Other"),
        )
    }

    private fun guess(name: String, group: String = "", id: String? = null, language: String? = null, country: String? = null) =
        guessLiveTvLanguages(name, group, id, language, country).firstOrNull()

    private fun channel(id: String, epgId: String) =
        LiveTvChannel(id = id, name = id, streamUrl = "http://localhost/$id", epgId = epgId)
}
