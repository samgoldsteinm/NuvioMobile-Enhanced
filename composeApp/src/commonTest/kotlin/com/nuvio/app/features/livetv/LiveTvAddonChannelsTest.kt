package com.nuvio.app.features.livetv

import com.nuvio.app.features.addons.AddonManifestParser
import com.nuvio.app.features.addons.ManagedAddon
import com.nuvio.app.features.streams.StreamBehaviorHints
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.StreamProxyHeaders
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LiveTvAddonChannelsTest {
    private fun addon(catalogs: String, enabled: Boolean = true) = ManagedAddon(
        manifestUrl = URL,
        manifest = AddonManifestParser.parse(
            URL,
            """{"id":"tv","name":"My TV","version":"1","description":"","resources":["catalog","stream"],"types":["tv"],"catalogs":[$catalogs]}""",
        ),
        enabled = enabled,
    )

    private val plain = """{"type":"tv","id":"all","name":"All"}"""

    @Test
    fun readsOnlyTvCatalogsThatCanBeListed() {
        val catalogs = liveTvAddonCatalogs(
            listOf(
                addon(
                    plain + """,{"type":"movie","id":"films","name":"Films"},
                    {"type":"tv","id":"find","name":"Find","extra":[{"name":"search","isRequired":true}]},
                    {"type":"tv","id":"by-country","name":"Countries","extra":[{"name":"genre","isRequired":true,"options":["US","UK"]},{"name":"skip"}]}""",
                ),
            ),
        )
        assertEquals(listOf("all", "by-country"), catalogs.map { it.catalogId })
        assertEquals(listOf(null), catalogs[0].genres)
        assertEquals(listOf<String?>("US", "UK"), catalogs[1].genres)
        assertEquals("Countries", catalogs[1].catalogName)
        assertTrue(catalogs[1].supportsSkip)
        assertEquals("My TV", liveTvAddonCatalogs(listOf(addon(plain))).single().addonName)
        assertTrue(liveTvAddonCatalogs(listOf(addon(plain, enabled = false))).isEmpty())
    }

    @Test
    fun channelsKeepGuideIdLanguageAndLogo() {
        val catalog = liveTvAddonCatalogs(listOf(addon(plain))).single()
        val channels = parseLiveTvAddonChannels(
            """{"metas":[{"id":"iptv:CNN.us@HD","type":"tv","name":"CNN","logo":"http://l/cnn.png","poster":"http://l/p.png"},
            {"id":"ch:12","name":"Canal 12","language":"Spanish"},{"id":"broken"}]}""",
            catalog,
        )
        assertEquals(listOf("CNN", "Canal 12"), channels.map { it.name })
        assertEquals(setOf<String?>("My TV"), channels.mapTo(HashSet()) { it.group })
        assertEquals("CNN.us@HD", channels[0].epgId)
        assertEquals(listOf("eng"), channels[0].languages)
        assertEquals("http://l/cnn.png", channels[0].logoUrl)
        assertEquals(null, channels[1].epgId)
        assertEquals(listOf("spa"), channels[1].languages)
        assertEquals("ch:12", channels[1].addon?.id)
        assertEquals("tv", channels[1].addon?.type)
        assertEquals(channels, channels.map { assertNotNull(it.toCachedAddonChannel()).toChannel() })
    }

    @Test
    fun guideListingsReachAddonChannels() {
        val catalog = liveTvAddonCatalogs(listOf(addon(plain))).single()
        val channel = parseLiveTvAddonChannels("""{"metas":[{"id":"x:1","name":"CNN HD"}]}""", catalog).single()
        val news = LiveTvEpgProgram("News", 0, 10)
        val guide = LiveTvEpgGuide(
            programsByEpgKey = mapOf("cnn.us" to listOf(news)),
            epgKeysByName = mapOf("cnn" to listOf("cnn.us")),
        )
        assertEquals(listOf(news), matchEpgToChannels(listOf(channel), listOf(guide))[channel.id])
    }

    @Test
    fun readsEveryPageAndStopsWhenOneRepeats() = runTest {
        val catalog = liveTvAddonCatalogs(
            listOf(addon("""{"type":"tv","id":"all","name":"All","extra":[{"name":"skip"}]}""")),
        )
        val asked = mutableListOf<String>()
        val result = loadLiveTvAddonChannels(catalog, emptyList()) { url ->
            asked += url
            when {
                "skip=2" in url -> """{"metas":[{"id":"c","name":"C"}]}"""
                "skip=3" in url -> """{"metas":[{"id":"c","name":"C"}]}"""
                else -> """{"metas":[{"id":"a","name":"A"},{"id":"b","name":"B"}]}"""
            }
        }
        assertEquals(listOf("A", "B", "C"), result.channels.map { it.name })
        // One page, then two, then four at once.
        assertEquals(7, asked.size)
        assertTrue(result.failedAddonNames.isEmpty())
    }

    @Test
    fun aLongListLoadsSeveralPagesAtOnceAndKeepsWhatArrived() = runTest {
        val catalog = liveTvAddonCatalogs(
            listOf(addon("""{"type":"tv","id":"all","name":"All","extra":[{"name":"skip"}]}""")),
        )
        var running = 0
        var most = 0
        val sizes = mutableListOf<Int>()
        fun page(url: String): String {
            val skip = Regex("skip=(\\d+)").find(url)?.groupValues?.get(1)?.toInt() ?: 0
            return (skip until minOf(skip + 100, 1_250)).joinToString(",", """{"metas":[""", "]}") { """{"id":"c$it","name":"📺 C $it","logo":"l","poster":"p$it"}""" }
        }
        val all = loadLiveTvAddonChannels(catalog, emptyList(), { sizes += it.size }) { url ->
            running++
            most = maxOf(most, running)
            delay(200)
            running--
            page(url)
        }
        assertEquals(1_250, all.channels.size)
        assertEquals((0 until 1_250).map { "C $it" }, all.channels.map { it.name })
        assertEquals("p7", all.channels[7].logoUrl)
        assertEquals(4, most)
        assertEquals(1_250, sizes.last())

        val part = loadLiveTvAddonChannels(catalog, all.channels.takeLast(1)) { url -> if ("skip=700" in url) error("busy") else page(url) }
        assertEquals(701, part.channels.size)
        assertEquals(listOf("My TV"), part.failedAddonNames)
    }

    @Test
    fun anAddonThatFailsKeepsItsChannels() = runTest {
        val catalogs = liveTvAddonCatalogs(listOf(addon(plain)))
        val before = loadLiveTvAddonChannels(catalogs, emptyList()) { """{"metas":[{"id":"a","name":"A"}]}""" }.channels
        val after = loadLiveTvAddonChannels(catalogs, before) { error("offline") }
        assertEquals(before, after.channels)
        assertEquals(listOf("My TV"), after.failedAddonNames)
    }

    @Test
    fun playsWithTheAddressAndHeadersOfTheStream() {
        val catalog = liveTvAddonCatalogs(listOf(addon(plain))).single()
        val channel = parseLiveTvAddonChannels("""{"metas":[{"id":"a","name":"A"}]}""", catalog).single()
        val playable = channel.playing(
            StreamItem(
                url = "http://host/live.m3u8", addonName = "My TV", addonId = "tv",
                behaviorHints = StreamBehaviorHints(
                    proxyHeaders = StreamProxyHeaders(request = mapOf("Referer" to "http://r/")),
                    clearKeys = "aa:bb",
                ),
            ),
        )
        assertEquals("http://host/live.m3u8", playable?.streamUrl)
        assertEquals(channel.id, playable?.id)
        assertEquals(mapOf("Referer" to "http://r/"), playable?.headers)
        assertEquals(mapOf("aa" to "bb"), playable?.drm?.clearKeys)
        assertEquals(null, channel.playing(StreamItem(infoHash = "0", addonName = "My TV", addonId = "tv")))
    }

    private companion object {
        const val URL = "https://tv.example/manifest.json"
    }
}
