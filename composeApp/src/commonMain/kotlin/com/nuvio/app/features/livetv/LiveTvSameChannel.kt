package com.nuvio.app.features.livetv

/** What tells whether two entries are the same channel, and which of them to play first. */
internal class LiveTvChannelTraits(val key: String?, val country: String?, val quality: Int)

private val quoted = Regex("[(\\[{]([^)\\]}]*)[)\\]}]")
private val prefix = Regex("^[^\\p{L}\\p{N}]*(\\p{L}{2,5})(?:\\s*[:|\\])\u2605\u25CF\u258E\u2503]|\\s+[-\u2013]\\s)\\s*(?=\\S)")
private val raisedLetters = Regex("[\u1D2C-\u1D6A\u02B0-\u02B8\u2070-\u209C\u00B2\u00B3\u00B9]+")

/** Single games, and numbered slots that show something else in every list. */
private val notAChannel = Regex(
    "\\s(?:vs?\\.?|@)\\s|\\b\\d{1,2}:\\d{2}\\b|\\b\\d{1,2}[/.]\\d{1,2}[/.]\\d{2,4}\\b|" +
        "\\b(?:ppv|event|events|game|match|fight|race|stream|feed|court|channel event|backup)\\s*#?\\d+\\b|\\b(?:grand prix|main card|prelims)\\b",
    RegexOption.IGNORE_CASE,
)
private val uhd = setOf("uhd", "4k", "8k", "2160p", "3840p")
private val fullHd = setOf("fhd", "1080p", "1080i", "1080")
private val hd = setOf("hd", "hq", "720p", "720")
private val low = setOf("sd", "lq", "576p", "540p", "480p", "360p")
private val labels = uhd + fullHd + hd + low +
    setOf("hevc", "h264", "h265", "x264", "x265", "avc", "50fps", "60fps", "25fps", "30fps", "hdr", "hdr10", "vip", "backup", "live")
private val countryTails = mapOf("usa" to "us", "us" to "us", "uk" to "gb")

/** A name that is the same for every source of a channel. "CBS Detroit" and "CBS Miami" stay two, and so do "ESPN" and "ESPN2". */
internal fun liveTvChannelTraits(name: String, epgId: String?): LiveTvChannelTraits {
    val lower = name.lowercase()
    var country = liveTvChannelCountry(name, epgId)
    val quality = mutableSetOf<String>()
    if (raisedLetters.containsMatchIn(name)) quality += if ('\u2074' in name) "4k" else "hd"

    var text = raisedLetters.replace(lower, " ")
    text = quoted.replace(text) { match ->
        val words = match.groupValues[1].split(' ', ',', '/', '-').filter(String::isNotBlank)
        when {
            words.all { it in labels } -> { quality += words; " " }
            isCountryOrLanguageLabel(match.groupValues[1]) -> " "
            // "Big Ten Network (btn)" is the Big Ten Network.
            match.groupValues[1].isShortFor(quoted.replace(text, " ")) -> " "
            else -> " ${match.groupValues[1]} "
        }
    }
    text = prefix.replace(text) { match -> if (isCountryOrLanguageLabel(match.groupValues[1])) " " else match.value }

    val words = mutableListOf<String>()
    val word = StringBuilder()
    fun endWord() {
        if (word.isNotEmpty()) words += word.toString()
        word.clear()
    }
    text.forEachIndexed { index, char ->
        when {
            char.isLetterOrDigit() -> word.append(char)
            char == '\'' || char == '\u2019' -> Unit
            else -> {
                endWord()
                // "ESPN+" is not ESPN.
                if (char == '+' && text.getOrNull(index + 1)?.isLetterOrDigit() != true) words += "plus"
            }
        }
    }
    endWord()
    quality += words.filter { it in labels }
    var kept = words.filterNot { it in labels }
    if (kept.size > 1) {
        countryTails[kept.last()]?.let { tail ->
            if (country == null) country = tail
            kept = kept.dropLast(1)
        }
    }
    if (kept.size > 1 && kept.first() == "the") kept = kept.drop(1)
    val key = kept.filterNot { it == "and" }.joinToString("").takeIf { it.isNotEmpty() && !notAChannel.containsMatchIn(lower) }
    return LiveTvChannelTraits(
        key = key,
        country = country,
        quality = when {
            quality.any { it in uhd } -> 4
            quality.any { it in fullHd } -> 3
            quality.any { it in low } -> 1
            else -> 2
        },
    )
}

private fun isCountryOrLanguageLabel(value: String): Boolean {
    val label = value.trim()
    return liveTvChannelCountry("$label:", null) != null || liveTvChannelCountry("($label)", null) != null || isLiveTvLanguageLabel(label)
}

/** Every source of the channel, this one included. */
internal val LiveTvChannel.sources: List<LiveTvChannel>
    get() = if (otherSources.isEmpty()) listOf(this) else listOf(copy(otherSources = emptyList())) + otherSources

internal fun List<LiveTvChannel>.withEverySource(): List<LiveTvChannel> =
    if (all { it.otherSources.isEmpty() }) this else flatMap { it.sources }

/** Best first: one that worked when a better one did not, then the sharper picture, then a playlist because it starts faster. */
internal fun List<LiveTvChannel>.bestSourcesFirst(worked: Set<String> = emptySet(), failed: Set<String> = emptySet()): List<LiveTvChannel> =
    sortedWith(
        compareBy<LiveTvChannel> { it.id in failed }
            .thenByDescending { it.id in worked }
            .thenByDescending { it.traits.quality }
            .thenBy { it.addon != null },
    )

/** A list with each channel once. Everything saved by the id of one of its sources counts for the whole channel. */
internal class LiveTvMergedChannels(val channels: List<LiveTvChannel>) {
    private val merged = channels.filter { it.otherSources.isNotEmpty() }
    private val shownIds = HashMap<String, String>().apply {
        merged.forEach { channel -> channel.otherSources.forEach { put(it.id, channel.id) } }
    }

    fun shownId(id: String): String = shownIds[id] ?: id

    fun favorites(ids: Set<String>): Set<String> = if (shownIds.isEmpty()) ids else ids.mapTo(HashSet(), ::shownId)

    fun recents(ids: List<String>): List<String> = if (shownIds.isEmpty()) ids else ids.map(::shownId).distinct()

    fun programs(all: Map<String, List<LiveTvEpgProgram>>): Map<String, List<LiveTvEpgProgram>> {
        if (merged.isEmpty() || all.isEmpty()) return all
        val found = HashMap<String, List<LiveTvEpgProgram>>()
        merged.forEach { channel ->
            if (all[channel.id].isNullOrEmpty()) {
                channel.otherSources.firstNotNullOfOrNull { source -> all[source.id]?.takeIf { it.isNotEmpty() } }?.let { found[channel.id] = it }
            }
        }
        return if (found.isEmpty()) all else all + found
    }
}

private class SameChannel(val channels: MutableList<LiveTvChannel>, var country: String?, var languages: Set<String>) {
    fun accepts(country: String?, languages: List<String>): Boolean =
        (country == null || this.country == null || country == this.country) &&
            (languages.isEmpty() || this.languages.isEmpty() || languages.any { it in this.languages })

    fun add(channel: LiveTvChannel) {
        channels += channel
        if (country == null) country = channel.traits.country
        if (languages.isEmpty()) languages = channel.languages.toSet()
    }
}

/** Puts the sources of the same channel together, at the place of the first one. */
internal fun List<LiveTvChannel>.mergedLiveTvChannels(): LiveTvMergedChannels {
    val byKey = HashMap<String, MutableList<LiveTvChannel>>(size)
    forEach { channel -> channel.traits.key?.let { byKey.getOrPut(it) { mutableListOf() } += channel } }
    val others = HashMap<String, List<LiveTvChannel>>()
    val absorbed = HashSet<String>()
    byKey.values.forEach { sameName ->
        val named = sameName.distinctBy { it.id }
        if (named.size < 2) return@forEach
        sameChannels(named).forEach { same ->
            if (same.channels.size < 2) return@forEach
            others[same.channels.first().id] = same.channels.drop(1)
            same.channels.drop(1).forEach { absorbed += it.id }
        }
    }
    if (others.isEmpty()) return LiveTvMergedChannels(this)
    return LiveTvMergedChannels(
        mapNotNull { channel ->
            val rest = others[channel.id]
            when {
                channel.id in absorbed -> null
                rest == null -> channel
                else -> channel.copy(
                    logoUrl = channel.logoUrl?.takeIf(String::isNotBlank) ?: rest.firstNotNullOfOrNull { it.logoUrl?.takeIf(String::isNotBlank) },
                    otherSources = rest,
                )
            }
        },
    )
}

/** Channels with the same name, split by country and language. One that names neither joins the others only when they agree. */
private fun sameChannels(named: List<LiveTvChannel>): List<SameChannel> {
    val found = mutableListOf<SameChannel>()
    val order = named.withIndex().associate { (index, channel) -> channel.id to index }
    named.sortedBy { if (it.traits.country != null) 0 else if (it.languages.isNotEmpty()) 1 else 2 }.forEach { channel ->
        val fitting = found.filter { it.accepts(channel.traits.country, channel.languages) }
        val same = fitting.singleOrNull()
            ?: fitting.firstOrNull { it.country == channel.traits.country && it.languages == channel.languages.toSet() }
        if (same != null) {
            same.add(channel)
        } else {
            found += SameChannel(mutableListOf(channel), channel.traits.country, channel.languages.toSet())
        }
    }
    found.forEach { same -> same.channels.sortBy { order.getValue(it.id) } }
    return found
}
