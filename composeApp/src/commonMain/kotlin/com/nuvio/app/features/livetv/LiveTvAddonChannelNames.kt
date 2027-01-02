package com.nuvio.app.features.livetv

/** [name] without emojis and other pictures. Brackets stay, because they tell channels apart. */
internal fun withoutPictures(name: String): String {
    val plain = StringBuilder(name.length)
    var index = 0
    while (index < name.length) {
        val char = name[index]
        if (char.isHighSurrogate() && name.getOrNull(index + 1)?.isLowSurrogate() == true) {
            val code = 0x10000 + ((char.code - 0xD800) shl 10) + (name[index + 1].code - 0xDC00)
            if (code in 0x1F000..0x1FAFF || code >= 0xE0000) plain.append(' ') else plain.append(char).append(name[index + 1])
            index += 2
            continue
        }
        when (char.code) {
            // Invisible: they join emojis or ask for the colored form.
            0x200B, 0x200C, 0x200D, 0x20E3, 0xFE0E, 0xFE0F, 0xFEFF -> Unit
            in 0x2300..0x23FF, in 0x2600..0x2604, in 0x2606..0x27BF, in 0x2B00..0x2BFF -> plain.append(' ')
            else -> plain.append(char)
        }
        index++
    }
    return plain.toString().replace(spaces, " ").trim().ifEmpty { name.trim() }
}

private val spaces = Regex("\\s+")
private val bracketed = Regex("\\s*[(\\[{]([^()\\[\\]{}]*)[)\\]}]\\s*")
private val quality = setOf("hd", "fhd", "uhd", "sd", "hq", "4k", "8k", "hevc", "1080p", "1080i", "720p", "576p", "480p", "50fps", "60fps", "geo-blocked", "not 24/7")
private val station = Regex("[kw][a-z]{2,3}", RegexOption.IGNORE_CASE)
private val notAStation = setOf("west", "kids", "king", "wild", "wine", "war", "web")

/** Written in capitals however the add-on writes them. None of them is also a common word. */
private val capitals = setOf(
    "abc", "amc", "atp", "bbc", "bbn", "btn", "cbs", "cbc", "cnbc", "cnn", "cspan", "csi", "ctv", "cw", "dazn", "espn", "espn2", "espnu", "espnews", "ewtn",
    "fbi", "fifa", "fs1", "fs2", "fx", "fxm", "fxx", "hbo", "hgtv", "hln", "hsn", "ifc", "itv", "mgm", "mlb", "mls", "msg", "msnbc", "mtv", "nba", "nbc",
    "ncaa", "ncis", "nfl", "nhl", "pbs", "pga", "ppv", "qvc", "sny", "tbn", "tbs", "tcm", "tlc", "tmz", "tnt", "tsn", "tv", "tv2", "tv3", "tv4", "uefa", "ufc",
    "uk", "usa", "vh1", "wnba", "wta", "wwe", "3abn",
)
private val smallWords = setOf("a", "an", "and", "at", "by", "de", "for", "in", "of", "on", "or", "the", "to", "vs", "with")

/** How an add-on's channel is shown: "FOX 41 [yakima]" is "FOX 41 Yakima" and "ABC 7 (kmgh) Denver" is "ABC 7 KMGH Denver". */
internal fun tidyChannelName(name: String): String {
    val plain = withoutPictures(name)
    val outside = bracketed.replace(plain, " ")
    val opened = bracketed.replace(plain) { match ->
        val inside = match.groupValues[1].trim()
        when {
            inside.count(Char::isLetterOrDigit) < 2 || inside.lowercase() in quality || inside.isShortFor(outside) -> " "
            station.matches(inside) && inside.lowercase() !in notAStation -> " ${inside.uppercase()} "
            else -> " ${inside.split(' ').joinToString(" ") { it.asNameWord() }} "
        }
    }.replace(spaces, " ").trim().trimEnd('-', '|', ':', ',').trim()
    val words = opened.split(' ').filter { it.isNotEmpty() }
    return words.mapIndexed { index, word ->
        val bare = word.trim { !it.isLetterOrDigit() }.lowercase()
        when {
            bare in capitals -> word.uppercase()
            index == 0 && word.first().isLowerCase() && word.drop(1).none(Char::isUpperCase) -> word.replaceFirstChar(Char::uppercase)
            else -> word
        }
    }.joinToString(" ").ifEmpty { plain }
}

/** "btn" after "Big Ten Network", or "h&i" after "Heroes & Icons". */
internal fun String.isShortFor(name: String): Boolean {
    val letters = lowercase().filter(Char::isLetterOrDigit)
    val initials = name.lowercase().split(' ').mapNotNull { it.firstOrNull(Char::isLetterOrDigit) }.joinToString("")
    return letters.length >= 2 && letters == initials
}

private fun String.asNameWord(): String {
    val lower = lowercase()
    return when {
        lower in capitals -> uppercase()
        lower in smallWords -> lower
        // "EAST" is a word here, and "Geo" or "McAllen" is written as it should be.
        length > 1 && (this == lower || length > 3 && this == uppercase()) -> lower.replaceFirstChar(Char::uppercase)
        else -> this
    }
}
