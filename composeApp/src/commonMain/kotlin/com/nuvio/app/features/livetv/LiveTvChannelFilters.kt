package com.nuvio.app.features.livetv

/** What the language and region choices leave over, and what each of them can still be set to. */
internal class LiveTvFilteredChannels(
    val merged: LiveTvMergedChannels,
    val languages: List<LiveTvLanguageOption>,
    val regions: List<LiveTvLanguageOption>,
)

/** One choice, read for every channel. A channel has the values of all its sources, so an unlabeled source never hides it. */
private class LiveTvFilter(channels: List<LiveTvChannel>, saved: String, valuesOf: (LiveTvChannel) -> List<String>) {
    val values: List<List<String>> = channels.map { channel ->
        if (channel.otherSources.isEmpty()) valuesOf(channel) else channel.sources.flatMap(valuesOf).distinct()
    }
    private val choice = liveTvLanguageChoice(saved)
    private val onlyUnknown = choice.code == LIVE_TV_LANGUAGE_UNKNOWN

    /** A choice that no channel has any more, such as after a playlist is removed, is left out. */
    val isActive = choice.code.isNotEmpty() && values.any { if (onlyUnknown) it.isEmpty() else choice.code in it }

    fun accepts(index: Int): Boolean = !isActive || values[index].let { found ->
        if (found.isEmpty()) onlyUnknown || choice.withUnknown else choice.code in found
    }

    /** Counts the channels at [indices], which are those the other choice lets through. */
    fun options(indices: List<Int>, unknownLabel: String, labelOf: (String) -> String): List<LiveTvLanguageOption> {
        val counts = HashMap<String, Int>()
        var unknown = 0
        indices.forEach { index ->
            if (values[index].isEmpty()) unknown++
            values[index].forEach { counts[it] = (counts[it] ?: 0) + 1 }
        }
        // The chosen one stays, so it can be seen and changed when the two together match nothing.
        if (isActive && !onlyUnknown && choice.code !in counts) counts[choice.code] = 0
        val known = counts.map { (code, count) -> LiveTvLanguageOption(code, labelOf(code), count) }
            .sortedWith(compareByDescending<LiveTvLanguageOption> { it.channelCount }.thenBy { it.label })
        val showsUnknown = unknown > 0 && known.isNotEmpty() || isActive && onlyUnknown
        return if (showsUnknown) known + LiveTvLanguageOption(LIVE_TV_LANGUAGE_UNKNOWN, unknownLabel, unknown) else known
    }
}

/** [language] and [region] are each a [LiveTvLanguageChoice.saved]; an empty one shows every channel. Both apply at once. */
internal fun LiveTvMergedChannels.filteredBy(
    language: String,
    region: String,
    unknownLanguageLabel: String = "",
    unknownRegionLabel: String = "",
): LiveTvFilteredChannels {
    val languages = LiveTvFilter(channels, language) { it.languages.distinct() }
    val regions = LiveTvFilter(channels, region) { listOfNotNull(it.region) }
    val inLanguage = channels.indices.filter(languages::accepts)
    val inRegion = channels.indices.filter(regions::accepts)
    return LiveTvFilteredChannels(
        merged = if (!languages.isActive && !regions.isActive) this else LiveTvMergedChannels(inLanguage.filter(regions::accepts).map(channels::get)),
        languages = languages.options(inRegion, unknownLanguageLabel, ::liveTvLanguageLabel),
        regions = regions.options(inLanguage, unknownRegionLabel, ::liveTvRegionLabel),
    )
}
