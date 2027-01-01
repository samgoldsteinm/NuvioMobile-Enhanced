package com.nuvio.app.features.livetv

/** Names a channel's category in the saved list of hidden ones. Empty for channels without a category. */
internal fun liveTvCategoryKey(group: String?): String = group?.lineSequence()?.joinToString(" ")?.trim()?.lowercase().orEmpty()

/** A hidden category leaves the category lists. Its channels stay in All channels, the guide and search. */
internal fun isLiveTvCategoryHidden(category: String, hidden: Set<String>, uncategorizedLabel: String): Boolean =
    hidden.isNotEmpty() && (if (category.equals(uncategorizedLabel, ignoreCase = true)) "" else liveTvCategoryKey(category)) in hidden

/** The categories a channel is listed under, one for each of its sources. Empty when all of them are hidden. */
internal fun LiveTvChannel.shownLiveTvCategories(hidden: Set<String>, uncategorizedLabel: String): List<String> =
    sources.filter { liveTvCategoryKey(it.group) !in hidden }
        .map { it.group?.trim()?.takeIf(String::isNotBlank) ?: uncategorizedLabel }
        .distinctBy { it.lowercase() }

internal data class LiveTvCategoryVisibility(val key: String, val name: String, val channelCount: Int)

/** Every category, hidden or not, add-ons first. Channels without one come last, under [uncategorizedLabel]. */
internal fun liveTvCategories(channels: List<LiveTvChannel>, uncategorizedLabel: String): List<LiveTvCategoryVisibility> {
    val categories = channels.groupingBy { it.group }.eachCount().entries
        .groupBy { liveTvCategoryKey(it.key) }
        .map { (key, groups) ->
            LiveTvCategoryVisibility(key, if (key.isEmpty()) uncategorizedLabel else groups.first().key.orEmpty().trim(), groups.sumOf { it.value })
        }
        .sortedWith(compareBy<LiveTvCategoryVisibility> { it.key.isEmpty() }.thenBy { it.key })
    val addons = liveTvAddonCategories(channels).mapTo(HashSet()) { liveTvCategoryKey(it) }
    return categories.sortedByDescending { it.key in addons }
}

/** One category for each add-on with channels. */
internal fun liveTvAddonCategories(channels: List<LiveTvChannel>): List<String> =
    channels.withEverySource().mapNotNull { it.addon?.addonName?.trim()?.takeIf(String::isNotEmpty) }
        .distinctBy { it.lowercase() }
        .sortedBy { it.lowercase() }

internal fun LiveTvChannel.isInLiveTvCategory(category: String, uncategorizedLabel: String): Boolean =
    isListedIn(category, uncategorizedLabel) || otherSources.any { it.isListedIn(category, uncategorizedLabel) }

private fun LiveTvChannel.isListedIn(category: String, uncategorizedLabel: String): Boolean =
    (group?.trim()?.takeIf(String::isNotBlank) ?: uncategorizedLabel).equals(category, ignoreCase = true) ||
        addon?.addonName?.trim().equals(category, ignoreCase = true)
