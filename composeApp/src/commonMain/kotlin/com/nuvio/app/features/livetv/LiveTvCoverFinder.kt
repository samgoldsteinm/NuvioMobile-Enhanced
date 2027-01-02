package com.nuvio.app.features.livetv

import com.nuvio.app.core.storage.AppFileCache
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Free and public: a logo for most TV channels there are, by the id of the channel, such as "ESPN.us". */
internal const val FREE_LOGOS_URL = "https://iptv-org.github.io/api/logos.json"

/** Pictures the apps can not draw everywhere. */
private val unusableFormats = setOf("SVG", "AVIF")

/** A channel without a picture of its own, and the names its sources give it. */
internal class LiveTvCoverWish(val id: String, val names: Set<String>, val epgIds: Set<String>, val country: String?)

/** The free logos by channel name and then by country. */
internal class LiveTvLogoIndex {
    private class Logo(val url: String, val worth: Int)

    private val byName = HashMap<String, HashMap<String, Logo>>()

    /** The own logos of American stations by their call letters, such as "kabc". */
    private val byStation = HashMap<String, HashMap<String, Logo>>()

    fun add(channel: String, url: String, format: String?, isInUse: Boolean, feed: String? = null, width: Int = 0) {
        if (!isInUse || format in unusableFormats || !url.startsWith("https://")) return
        val country = liveTvCountryOfEpgId(channel) ?: return
        val name = normalizeEpgChannelName(channel.substringBeforeLast('.')).takeIf { it.isNotEmpty() } ?: return
        // Wikimedia refuses an app that asks for many pictures at once. Pluto adds its own name to the logos of others. A logo with a feed is for one version only.
        val worth = minOf(width, 1000) / 100 + (if (format == "PNG") 5 else 0) - (if ("wikimedia.org/" in url) 100 else if ("images.pluto.tv/" in url) 150 else 0)
        val station = feed?.let { callLetters.find(it) }?.groupValues?.get(1)?.lowercase()
        if (country == "us" && !feed.isNullOrBlank() && name in stationNetworks) {
            // The logo of one local station. It must never stand for the whole network.
            if (station == null) return
            byStation.getOrPut(station) { HashMap(1) }.keepBest(name, Logo(url, worth))
            return
        }
        byName.getOrPut(name) { HashMap(2) }.keepBest(country, Logo(url, worth - if (feed.isNullOrBlank()) 0 else 50))
    }

    private fun HashMap<String, Logo>.keepBest(key: String, logo: Logo) {
        val known = get(key)
        if (known == null || logo.worth > known.worth) put(key, logo)
    }

    fun findStation(callLetters: String, network: String): String? = byStation[callLetters]?.get(network)?.url

    val isEmpty: Boolean get() = byName.isEmpty()

    /** [home] is the region the user chose. A channel that does not say where it is from is taken to be from there, or American. */
    fun find(name: String, country: String?, home: String): String? {
        val logos = byName[name] ?: return null
        if (country != null) return logos[country]?.url
        // "Mo" or "ID" says too little to guess.
        if (name.length < 3) return null
        return (logos[home] ?: logos["us"] ?: logos.values.singleOrNull()?.takeIf { name.length >= MIN_LENGTH_FROM_ANYWHERE })?.url
    }
}

private const val MIN_LENGTH_FROM_ANYWHERE = 7
private val callLetters = Regex("^([KW][A-Z]{2,3})(?:TV|DT|CD|LD|LP)?\\d?$")

/** Names that start with one of these belong to it: "ESPN+ 214", "NBC Sports Philadelphia". The names of its logo follow, best first. */
private val networks: Map<String, List<String>> = mapOf(
    "espn plus" to listOf("espnplus", "espn"), "espn" to listOf("espn"), "fox sports" to listOf("foxsports", "foxsports1", "fs1"), "nbc sports" to listOf("nbcsports", "nbcsn", "nbc"),
    "bally sports" to listOf("ballysports", "ballysportsdetroit", "ballysportssun"), "fanduel sports" to listOf("fanduelsportsnetwork", "fanduelsportsnetworkdetroit", "fanduelsportsnetworksun"),
    "comedy central" to listOf("comedycentral"), "local now" to listOf("localnow"), "spectrum news" to listOf("spectrumnews", "spectrumnews1"), "tennis channel" to listOf("tennischannel"),
    "hbo" to listOf("hbo"), "starz" to listOf("starz"), "showtime" to listOf("showtime"), "cinemax" to listOf("cinemax"), "dazn" to listOf("dazn", "dazn1"), "hgtv" to listOf("hgtv"),
    "nba league pass" to listOf("nbatv"), "sec network" to listOf("secnetwork"), "acc network" to listOf("accnetwork"), "big ten" to listOf("bigtennetwork"), "btn plus" to listOf("bigtennetwork"),
)

/** American networks whose local stations go by number, place or call sign, so they count anywhere in such a name. */
private val stations = mapOf(
    "abc" to listOf("abc"), "cbs" to listOf("cbs"), "nbc" to listOf("nbc"), "fox" to listOf("fox"), "pbs" to listOf("pbs"), "cw" to listOf("thecw", "cw"),
    "telemundo" to listOf("telemundo"), "univision" to listOf("univision"), "unimas" to listOf("unimas"),
)
private val stationNetworks = stations.values.flatten().toSet()
private val stationHint = Regex("\\d|[(\\[]|\\b[KkWw][A-Za-z]{2,3}\\b|,")
private val longestNetwork = networks.keys.maxOf { it.count { char -> char == ' ' } } + 1

private fun nameWords(name: String): List<String> = name.lowercase().replace("+", " plus ").split(notInWord).filter { it.isNotEmpty() }
private val notInWord = Regex("[^\\p{L}\\p{N}]+")

/** Only a full name or a well-known network counts: a wrong logo is worse than none. */
internal fun LiveTvLogoIndex.coverFor(wish: LiveTvCoverWish, home: String): String? {
    wish.epgIds.forEach { id -> epgIdNameCandidates(id).forEach { name -> find(name, liveTvCountryOfEpgId(id), home)?.let { return it } } }
    wish.names.forEach { name -> find(normalizeEpgChannelName(name), wish.country, home)?.let { return it } }
    if (wish.country != null && wish.country != "us") return null
    wish.names.forEach { name ->
        val words = nameWords(name)
        val network = words.firstNotNullOfOrNull(stations::get).orEmpty()
        words.forEach { word -> network.firstNotNullOfOrNull { findStation(word, it) }?.let { return it } }
        for (count in minOf(longestNetwork, words.size) downTo 1) {
            networks[words.take(count).joinToString(" ")]?.firstNotNullOfOrNull { find(it, "us", home) }?.let { return it }
        }
        if (stationHint.containsMatchIn(name)) {
            network.firstNotNullOfOrNull { find(it, "us", home) }?.let { return it }
        }
    }
    return null
}

/** True for a picture that most channels of an add-on share: it is the logo of the add-on, not of the channel. */
internal fun sharedLogo(logos: List<String?>): String? {
    if (logos.size < 5) return null
    val (logo, count) = logos.filterNotNull().groupingBy { it }.eachCount().maxByOrNull { it.value } ?: return null
    return logo.takeIf { count > logos.size / 2 }
}

/** Addresses that many channels share up to their question mark draw a card with the name of the channel. */
private const val DRAWN_CARDS_FROM = 20

/** What follows the question mark when an address only passes on the picture of another one. A card can have such an address further on, for a badge. */
private val passedOnPicture = Regex("^\\w+=https?(?:://|%3A%2F%2F)", RegexOption.IGNORE_CASE)

/** The part an address shares with other drawn cards. Null for a file, and for one that passes on the picture of another address. */
private fun cardAddress(url: String): String? =
    url.substringBefore('?').takeIf { '?' in url && !passedOnPicture.containsMatchIn(url.substringAfter('?')) }

/** At the end of the address of a found cover. Servers never see it; the apps put a light plate behind such a logo, as many are black. */
private const val FOUND_MARK = "#cover"

internal fun foundCover(url: String): String = if (url.endsWith(FOUND_MARK)) url else url + FOUND_MARK

internal fun isFoundCover(url: String?): Boolean = url?.endsWith(FOUND_MARK) == true

/** Whether a picture shows the channel itself, not the add-on or playlist and not only its name. */
internal class LiveTvOwnCovers(channels: List<LiveTvChannel>) {
    private val drawn = channels.mapNotNull { it.logoUrl?.let(::cardAddress) }
        .groupingBy { it }.eachCount().filterValues { it >= DRAWN_CARDS_FROM }.keys
    private val shared = channels.groupBy { it.playlistId }.mapNotNullTo(HashSet()) { (_, own) -> sharedLogo(own.map { it.logoUrl }) }

    fun has(channel: LiveTvChannel): Boolean {
        val logo = channel.logoUrl
        return !logo.isNullOrBlank() && logo !in shared && cardAddress(logo) !in drawn
    }
}

internal class LiveTvFoundCovers(val covers: Map<String, String>, val coveredCount: Int, val missingCount: Int)

/** [channels] has every channel once. A cover counts for each source of the channel that has none of its own. */
internal fun LiveTvLogoIndex.findCovers(channels: List<LiveTvChannel>, home: String): LiveTvFoundCovers {
    val own = LiveTvOwnCovers(channels.withEverySource())
    val covers = HashMap<String, String>()
    var covered = 0
    var missing = 0
    channels.forEach { channel ->
        val sources = channel.sources
        // The name of the channel is what its first source says.
        if (own.has(sources.first())) return@forEach
        missing++
        val cover = sources.firstOrNull(own::has)?.logoUrl ?: coverFor(
            LiveTvCoverWish(
                id = channel.id,
                names = sources.mapTo(LinkedHashSet()) { it.name },
                epgIds = sources.mapNotNullTo(LinkedHashSet()) { it.epgId?.takeIf(String::isNotBlank) },
                country = sources.firstNotNullOfOrNull { liveTvChannelCountry(it.name, it.epgId) },
            ),
            home,
        )?.let(::foundCover) ?: return@forEach
        covered++
        sources.filterNot(own::has).forEach { covers[it.id] = cover }
    }
    return LiveTvFoundCovers(covers, covered, missing - covered)
}

@Serializable
private class FreeLogo(
    val channel: String = "",
    @SerialName("in_use") val isInUse: Boolean = true,
    val format: String? = null,
    val url: String = "",
    val feed: String? = null,
    val width: Double? = null,
)

private val coversJson = Json { ignoreUnknownKeys = true; coerceInputValues = true }

internal fun parseFreeLogos(payload: String): LiveTvLogoIndex = LiveTvLogoIndex().apply {
    coversJson.decodeFromString<List<FreeLogo>>(payload).forEach { add(it.channel, it.url, it.format, it.isInUse, it.feed, it.width?.toInt() ?: 0) }
}

/** The covers that were found, by channel id. */
internal object LiveTvCoverStore {
    private const val PATH = "live_tv/covers.json"

    fun load(): Map<String, String> = runCatching {
        AppFileCache.read(PATH)?.takeIf(String::isNotBlank)?.let { coversJson.decodeFromString<Map<String, String>>(it) }
    }.getOrNull().orEmpty()

    fun save(covers: Map<String, String>) {
        runCatching { AppFileCache.write(PATH, coversJson.encodeToString(covers)) }
    }
}
