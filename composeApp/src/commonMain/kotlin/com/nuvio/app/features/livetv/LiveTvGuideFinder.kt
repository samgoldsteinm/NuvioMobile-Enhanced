package com.nuvio.app.features.livetv

private const val FREE_GUIDES = "https://epgshare01.online/epgshare01/"

/** One small file that names the channels of every guide on that site, so no guide is downloaded just to look inside. */
internal const val FREE_GUIDE_LISTING_URL = FREE_GUIDES + "epg_ripper_ALL_SOURCES1.txt"

private const val STREAMING_GUIDES = "https://i.mjh.nz/"
internal const val MAX_FOUND_GUIDES = 6
private const val MAX_GUIDES_TRIED = 10

/** Downloaded for a few local stations these would cost more than they give. */
private val largeGuides = mapOf("US_LOCALS1" to 25)

/** Everything at once, made-up programs, and Plex, which has its own guide for each country. */
private val skippedGuides = setOf("ALL_SOURCES1", "DUMMY_CHANNELS", "PLEX1")
private val listingHeader = Regex("^-- epg_ripper_(\\S+) --$")
private val countryGuide = Regex("^([A-Z]{2})(?:\\d+|_.+)$")

private val streamingServices = listOf(
    Triple("Pluto TV", "PlutoTV", setOf("us", "gb", "ca", "ar", "br", "cl", "de", "dk", "es", "fr", "it", "mx", "no", "se")),
    Triple("Samsung TV Plus", "SamsungTVPlus", setOf("us", "gb", "ca", "au", "at", "be", "br", "ch", "de", "dk", "es", "fi", "fr", "ie", "in", "it", "mx", "nl", "no", "nz", "pt", "se")),
    Triple("Plex", "Plex", setOf("us", "gb", "ca", "au", "es", "fr", "mx", "nz")),
    Triple("Roku Channel", "Roku", setOf("us")),
)

/** A channel without programs, and what a guide may call it. */
internal data class LiveTvGuideWish(val id: String, val names: Set<String>, val country: String?)

internal data class LiveTvFreeGuide(
    val name: String,
    val url: String,
    val country: String? = null,
    /** Names of its channels. Null when only loading it can tell. */
    val channelNames: Set<String>? = null,
    val minimumGain: Int = 1,
)

/** Reads [FREE_GUIDE_LISTING_URL]: a line for each guide, followed by the ids of its channels. */
internal fun parseFreeGuideListing(
    text: String,
    nameKey: (String) -> String,
    countryLabel: (String) -> String,
): List<LiveTvFreeGuide> {
    val guides = LinkedHashMap<String, MutableSet<String>>()
    var names: MutableSet<String>? = null
    text.lineSequence().map(String::trim).filter(String::isNotEmpty).forEach { line ->
        val code = listingHeader.find(line)?.groupValues?.get(1)
        when {
            code != null -> names = if (code in skippedGuides) null else guides.getOrPut(code, ::LinkedHashSet)
            // "Comedy.Central.HD.us2": the last part names the guide.
            else -> names?.add(nameKey(line.substringBeforeLast('.').replace('.', ' ')))
        }
    }
    return guides.map { (code, channelNames) ->
        val country = countryGuide.find(code)?.groupValues?.get(1)?.lowercase()?.let { if (it == "uk") "gb" else it }
        LiveTvFreeGuide(
            name = country?.let { "${countryLabel(it)} ($code)" } ?: code.dropLastWhile(Char::isDigit).lowercase().replace('_', ' ').replaceFirstChar(Char::uppercase),
            url = "${FREE_GUIDES}epg_ripper_$code.xml.gz",
            country = country,
            channelNames = channelNames - "",
            minimumGain = largeGuides[code] ?: 1,
        )
    }
}

/**
 * Picks the guides that give the most channels their programs. Each pick is loaded for real with
 * [load], which returns the channels it has programs for, and only kept when it does.
 */
internal class LiveTvGuideFinder(
    private val wishes: List<LiveTvGuideWish>,
    listed: List<LiveTvFreeGuide>,
    knownUrls: Set<String>,
) {
    /** In a long list, a guide for two or three channels is not worth a download every day. */
    private val worthwhile = (wishes.size / 200).coerceIn(1, 10)
    private val candidates = (listed + streamingGuides()).filter { it.url !in knownUrls }

    private fun streamingGuides(): List<LiveTvFreeGuide> {
        val counts = wishes.groupingBy { it.country ?: "us" }.eachCount()
        val country = counts.maxByOrNull { it.value }?.key ?: return emptyList()
        return streamingServices.filter { country in it.third }.map { (name, folder, _) ->
            LiveTvFreeGuide("$name (${country.uppercase()})", "$STREAMING_GUIDES$folder/${if (folder == "Roku") "all" else country}.xml.gz", country)
        }
    }

    private fun expectedGain(guide: LiveTvFreeGuide, left: Collection<LiveTvGuideWish>): Int {
        val names = guide.channelNames ?: return 0
        return left.count { wish ->
            (guide.country == null || wish.country == null || wish.country == guide.country) && wish.names.any(names::contains)
        }
    }

    suspend fun find(onTry: (LiveTvFreeGuide) -> Unit, load: suspend (LiveTvFreeGuide) -> Set<String>): LiveTvFoundGuides {
        val left = wishes.associateByTo(LinkedHashMap()) { it.id }
        val listed = candidates.filterTo(ArrayList()) { it.channelNames != null }
        val unlisted = candidates.filterTo(ArrayList()) { it.channelNames == null }
        val kept = ArrayList<LiveTvFreeGuide>()
        var tried = 0
        var failed = 0
        while (kept.size < MAX_FOUND_GUIDES && tried < MAX_GUIDES_TRIED && left.isNotEmpty()) {
            val best = listed.map { it to expectedGain(it, left.values) }
                .filter { (guide, gain) -> gain >= maxOf(guide.minimumGain, worthwhile) }
                .maxByOrNull { it.second }
            // The services are tried in between, once no listed guide has many more channels.
            val guide = if (best != null && (unlisted.isEmpty() || best.second >= left.size / 20)) best.first else unlisted.firstOrNull() ?: break
            listed -= guide
            unlisted -= guide
            tried++
            onTry(guide)
            val covered = try {
                load(guide).filter(left::containsKey)
            } catch (error: kotlinx.coroutines.CancellationException) {
                throw error
            } catch (_: Exception) {
                failed++
                continue
            }
            if (covered.size < worthwhile) continue
            covered.forEach(left::remove)
            kept += guide
        }
        return LiveTvFoundGuides(kept, channelCount = wishes.size - left.size, allFailed = tried > 0 && failed == tried)
    }
}

internal class LiveTvFoundGuides(val guides: List<LiveTvFreeGuide>, val channelCount: Int, val allFailed: Boolean)
