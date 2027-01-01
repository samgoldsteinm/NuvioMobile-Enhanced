package com.nuvio.app.features.livetv

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class LiveTvXmltvReaderTest {

    private val guide = """
        <?xml version="1.0" encoding="UTF-8"?><!DOCTYPE tv SYSTEM "xmltv.dtd">
        <tv generator="test">
        <channel id="CNN.us"><display-name>CNN</display-name><display-name>CNN é HD</display-name></channel>
        <channel id="77"><display-name lang="en">Fox &amp; Friends</display-name></channel>
        <channel id="Other.us"><display-name>Other</display-name></channel>
        <channel id="Empty.us"/>
        <programme start="20270101100000 +0000" stop="20270101110000 +0000" channel="CNN.us"><title>Caf${'\u00e9'} <![CDATA[<News>]]></title><desc>A &lt;b&gt;</desc><category>News</category></programme>
        <programme start="20270101110000 +0000" stop="20270101120000 +0000" channel="77"><title lang="en">Second</title></programme>
        <programme start="20270101100000 +0000" stop="20270101110000 +0000" channel="Other.us"><title>Third</title></programme>
        <programme start="20270101110000 +0000" stop="20270101120000 +0000" channel="Empty.us"/>
        <programme start="20280101110000 +0000" stop="20280101120000 +0000" channel="CNN.us"><title>Next year</title></programme>
        </tv>
    """.trimIndent()

    @Test
    fun theSizeOfThePiecesDoesNotMatter() {
        val whole = read(guide.encodeToByteArray(), pieceSize = Int.MAX_VALUE)
        assertEquals(setOf("cnn.us", "77", "other.us"), whole.programsByEpgKey.keys)
        val program = whole.programsByEpgKey.getValue("cnn.us").single()
        assertEquals("Caf\u00e9 <News>", program.title)
        assertEquals("A <b>", program.description)
        assertEquals("News", program.category)
        listOf(1, 2, 7, 100).forEach { assertEquals(whole, read(guide.encodeToByteArray(), it)) }
    }

    @Test
    fun onlyProgramsOfOwnChannelsAreKept() {
        val channels = listOf(channel("News", "CNN.us@HD"), channel("US: Fox & Friends"))
        val wanted = LiveTvWantedPrograms(channels)
        val read = read(guide.encodeToByteArray(), 50, wanted)

        assertEquals(setOf("cnn.us", "77"), read.programsByEpgKey.keys)
        assertEquals(
            mapOf("News" to "Caf\u00e9 <News>", "US: Fox & Friends" to "Second"),
            matchEpgToChannels(channels, listOf(read)).mapValues { (_, programs) -> programs.single().title },
        )
        assertEquals(true, wanted.covers(LiveTvWantedPrograms(channels.take(1))))
        assertEquals(false, wanted.covers(LiveTvWantedPrograms(listOf(channel("Other")))))
    }

    @Test
    fun aDamagedPartIsSkipped() {
        val damaged = "<tv><programme start=\"20270101100000 +0000\" channel=\"a\"><title>Never closed" + " ".repeat(2_000_000) +
            "<programme start=\"20270101110000 +0000\" stop=\"20270101120000 +0000\" channel=\"b\"><title>Good</title></programme></tv>"
        assertEquals("Good", read(damaged.encodeToByteArray(), 65_536).programsByEpgKey.values.flatten().single { it.title == "Good" }.title)
    }

    @Test
    fun olderTextEncodingsAreRead() {
        val text = "<?xml version=\"1.0\" encoding=\"ISO-8859-1\"?><tv><programme start=\"20270101100000 +0000\" channel=\"a\"><title>Caf\u00e9</title></programme></tv>"
        val bytes = ByteArray(text.length) { text[it].code.toByte() }
        assertEquals("Caf\u00e9", read(bytes, 10).programsByEpgKey.getValue("a").single().title)
        assertNull(read(ByteArray(0), 10).programsByEpgKey["a"])
    }

    private fun read(bytes: ByteArray, pieceSize: Int, wanted: LiveTvWantedPrograms? = null): LiveTvEpgGuide {
        val start = parseXmltvTime("20270101090000 +0000")!!
        val reader = LiveTvXmltvReader(start, start + 48 * 3_600_000L, wanted)
        var from = 0
        while (from < bytes.size) {
            val to = minOf(bytes.size.toLong(), from.toLong() + pieceSize).toInt()
            reader.read(bytes.copyOfRange(from, to))
            from = to
        }
        return reader.finish()
    }

    private fun channel(name: String, epgId: String? = null) =
        LiveTvChannel(id = name, name = name, streamUrl = "http://localhost/", epgId = epgId)
}
