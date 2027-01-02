package com.nuvio.app.features.livetv

internal const val LIVE_TV_EPG_PAST_WINDOW_MILLIS = 3L * 60L * 60L * 1000L
internal const val LIVE_TV_EPG_FUTURE_WINDOW_MILLIS = 48L * 60L * 60L * 1000L
private const val LIVE_TV_EPG_DEFAULT_DURATION_MILLIS = 60L * 60L * 1000L
private const val LIVE_TV_EPG_MAX_XML_BYTES = 512L * 1024L * 1024L

private val epgRequestHeaders = mapOf(
    "Accept" to "application/xml, text/xml, application/gzip, application/octet-stream, */*",
    "User-Agent" to "Nuvio/1.0",
)

internal data class LiveTvEpgGuide(
    val programsByEpgKey: Map<String, List<LiveTvEpgProgram>> = emptyMap(),
    val epgKeysByName: Map<String, List<String>> = emptyMap(),
    val programsByChannelId: Map<String, List<LiveTvEpgProgram>> = emptyMap(),
    /** Empty when the guide is for several countries; null when it has to be read from the programs. */
    val guideCountry: String? = null,
) {
    /** "cnn.us@hd" and "cnn.us@sd" are feeds of one channel. */
    private val epgKeysByChannel: Map<String, List<String>> by lazy {
        programsByEpgKey.keys.groupBy { it.substringBefore('@') }.mapValues { (_, keys) -> keys.sortedBy(::epgFeedOrder) }
    }

    private val usualCountry: String? by lazy { (guideCountry ?: usualEpgCountry(programsByEpgKey.keys))?.takeIf(String::isNotEmpty) }

    fun programsOfChannel(epgKey: String, country: String?): List<LiveTvEpgProgram>? =
        epgKeysByChannel[epgKey.substringBefore('@')]?.firstOrNull { isFrom(country, it) }?.let(programsByEpgKey::get)

    /** The same name in another country is another channel, with other programs. */
    fun programsNamed(name: String, country: String?): List<LiveTvEpgProgram>? =
        epgKeysByName[name]?.firstOrNull { isFrom(country, it) }?.let(programsByEpgKey::get)

    private fun isFrom(country: String?, epgKey: String): Boolean {
        val guideCountry = liveTvCountryOfEpgId(epgKey) ?: usualCountry
        return country == null || guideCountry == null || guideCountry == country
    }
}

/** A guide is mostly for one country, so its channels that do not name one are taken to be from there. */
internal fun usualEpgCountry(epgKeys: Set<String>): String? {
    val countries = epgKeys.mapNotNull(::liveTvCountryOfEpgId)
    return countries.groupingBy { it }.eachCount().maxByOrNull { it.value }?.takeIf { it.value * 5 >= countries.size * 4 }?.key
}

/** "Bravo (Pacific)" has the name of Bravo, with every show three hours later. */
internal fun isWestCoastEpgKey(key: String): Boolean = "pacific" in key || ".west" in key || "(west" in key

private fun epgFeedOrder(key: String): Int = when (key.substringAfter('@', "")) {
    "", "sd", "hd" -> 0
    "east" -> 1
    else -> 2
}

/** Downloads a guide, unpacks it if it is gzipped, and hands it over piece by piece. */
internal expect suspend fun liveTvDownloadGuide(
    url: String,
    headers: Map<String, String>,
    onBytes: (bytes: ByteArray, length: Int) -> Unit,
)

internal suspend fun fetchXmltvGuide(url: String, nowMillis: Long, wanted: LiveTvWantedPrograms): LiveTvEpgGuide {
    val reader = LiveTvXmltvReader(
        windowStartMillis = nowMillis - LIVE_TV_EPG_PAST_WINDOW_MILLIS,
        windowEndMillis = nowMillis + LIVE_TV_EPG_FUTURE_WINDOW_MILLIS,
        wanted = wanted,
    )
    var total = 0L
    liveTvDownloadGuide(url, epgRequestHeaders) { bytes, length ->
        total += length
        require(total <= LIVE_TV_EPG_MAX_XML_BYTES) { "Guide is too large" }
        reader.read(bytes, length)
    }
    return reader.finish()
}

internal fun finalizeEpgPrograms(
    programs: List<LiveTvEpgProgram>,
    windowStartMillis: Long,
): List<LiveTvEpgProgram> {
    val sorted = programs.sortedBy { it.startMillis }.distinctBy { it.startMillis }
    return sorted.mapIndexed { index, program ->
        if (program.endMillis > program.startMillis) {
            program
        } else {
            val nextStart = sorted.getOrNull(index + 1)?.startMillis
            program.copy(endMillis = nextStart ?: (program.startMillis + LIVE_TV_EPG_DEFAULT_DURATION_MILLIS))
        }
    }.filter { it.endMillis >= windowStartMillis }
}

internal fun matchEpgToChannels(
    channels: List<LiveTvChannel>,
    guides: List<LiveTvEpgGuide>,
): Map<String, List<LiveTvEpgProgram>> {
    if (guides.isEmpty() || channels.isEmpty()) return emptyMap()
    val result = HashMap<String, List<LiveTvEpgProgram>>()
    channels.forEach { channel ->
        val epgKey = channel.epgId?.trim()?.takeIf(String::isNotBlank)?.let(::liveTvEpgKey)
        val nameKey = normalizeEpgChannelName(channel.name)
        val country = liveTvChannelCountry(channel.name, channel.epgId)
        val programs = guides.firstNotNullOfOrNull { guide ->
            guide.programsByChannelId[channel.id]?.takeIf { it.isNotEmpty() }
        } ?: epgKey?.let { key ->
            guides.firstNotNullOfOrNull { guide -> guide.programsByEpgKey[key] }
        } ?: epgKey?.let { key ->
            guides.firstNotNullOfOrNull { guide -> guide.programsOfChannel(key, country) }
        } ?: epgKey?.let { key ->
            epgIdNameCandidates(key).firstNotNullOfOrNull { candidate ->
                guides.firstNotNullOfOrNull { guide -> guide.programsNamed(candidate, country) }
            }
        } ?: nameKey.takeIf(String::isNotBlank)?.let { name ->
            guides.firstNotNullOfOrNull { guide -> guide.programsNamed(name, country) }
        }
        if (!programs.isNullOrEmpty()) {
            result[channel.id] = programs
        }
    }
    return result
}

/** What each guide is worth, best first as in [matchEpgToChannels]. [programs] is what the channels ended up with. */
internal fun liveTvGuideUses(
    channels: List<LiveTvChannel>,
    guides: List<Pair<String, LiveTvEpgGuide>>,
    programs: Map<String, List<LiveTvEpgProgram>>,
): Map<String, LiveTvGuideUse> = guides.associate { (key, guide) ->
    val own = matchEpgToChannels(channels, listOf(guide))
    key to LiveTvGuideUse(channelCount = own.size, usedCount = own.count { (id, list) -> programs[id] === list })
}

internal fun List<LiveTvEpgProgram>.currentProgram(nowMillis: Long): LiveTvEpgProgram? =
    firstOrNull { it.isAiringAt(nowMillis) }

internal fun List<LiveTvEpgProgram>.nextProgram(nowMillis: Long): LiveTvEpgProgram? =
    firstOrNull { it.startMillis >= nowMillis }

internal fun List<LiveTvEpgProgram>.upcomingPrograms(nowMillis: Long): List<LiveTvEpgProgram> =
    filter { it.endMillis > nowMillis }

internal fun liveTvEpgKey(value: String): String = value.trim().lowercase()

internal fun normalizeEpgChannelName(value: String): String {
    val withoutBrackets = StringBuilder(value.length)
    var depth = 0
    value.lowercase().forEach { char ->
        when (char) {
            '(', '[', '{' -> depth++
            ')', ']', '}' -> if (depth > 0) depth--
            else -> if (depth == 0) withoutBrackets.append(char)
        }
    }
    var name = withoutBrackets.toString().trim()
    val prefixSeparator = name.indexOfFirst { it == ':' || it == '|' }
    if (prefixSeparator in 1..5 && prefixSeparator < name.length - 1) {
        name = name.substring(prefixSeparator + 1)
    }
    val tokens = mutableListOf<String>()
    val token = StringBuilder()
    name.forEachIndexed { index, char ->
        if (char.isLetterOrDigit()) {
            token.append(char)
        } else if (token.isNotEmpty()) {
            tokens += token.toString()
            token.clear()
            // "ESPN+" is not ESPN.
            if (char == '+' && name.getOrNull(index + 1)?.isLetterOrDigit() != true) tokens += "plus"
        }
    }
    if (token.isNotEmpty()) tokens += token.toString()
    val filtered = tokens.filterNot { it in epgQualityTokens }
    return (filtered.ifEmpty { tokens }).joinToString("")
}

private val epgQualityTokens = setOf(
    "hd", "fhd", "uhd", "sd", "hq", "lq", "4k", "8k", "hevc", "h264", "h265",
    "2160p", "1080p", "1080i", "720p", "576p", "480p", "50fps", "60fps", "backup", "raw",
)

internal fun epgIdNameCandidates(id: String): List<String> {
    val trimmed = id.trim().substringBefore('@')
    val suffix = trimmed.substringAfterLast('.', missingDelimiterValue = "")
    val withoutCountry = if (suffix.length in 2..3 && suffix.all(Char::isLetter) || liveTvNumberedCountry(suffix.lowercase()) != null) {
        trimmed.substringBeforeLast('.')
    } else {
        trimmed
    }
    return listOf(normalizeEpgChannelName(withoutCountry), normalizeEpgChannelName(trimmed))
        .filter(String::isNotBlank)
        .distinct()
}

internal fun parseXmltvTime(value: String): Long? {
    val trimmed = value.trim()
    val digits = trimmed.takeWhile(Char::isDigit)
    if (digits.length < 12) return null
    val year = digits.substring(0, 4).toIntOrNull() ?: return null
    val month = digits.substring(4, 6).toIntOrNull()?.takeIf { it in 1..12 } ?: return null
    val day = digits.substring(6, 8).toIntOrNull()?.takeIf { it in 1..31 } ?: return null
    val hour = digits.substring(8, 10).toIntOrNull()?.takeIf { it in 0..23 } ?: return null
    val minute = digits.substring(10, 12).toIntOrNull()?.takeIf { it in 0..59 } ?: return null
    val second = if (digits.length >= 14) digits.substring(12, 14).toIntOrNull()?.coerceIn(0, 59) ?: 0 else 0
    val rest = trimmed.substring(digits.length).trim()
    var offsetMinutes = 0
    if (rest.length >= 5 && (rest[0] == '+' || rest[0] == '-')) {
        val offsetDigits = rest.substring(1).filter(Char::isDigit)
        val offsetHours = offsetDigits.take(2).toIntOrNull()
        val offsetMins = offsetDigits.drop(2).take(2).toIntOrNull() ?: 0
        if (offsetHours != null) {
            offsetMinutes = (offsetHours * 60 + offsetMins) * if (rest[0] == '-') -1 else 1
        }
    }
    val epochDays = epgDaysFromCivil(year, month, day)
    val epochSeconds = epochDays * 86_400L + hour * 3_600L + minute * 60L + second - offsetMinutes * 60L
    return epochSeconds * 1000L
}

private fun epgDaysFromCivil(year: Int, month: Int, day: Int): Long {
    val y = if (month <= 2) year - 1 else year
    val era = (if (y >= 0) y else y - 399) / 400
    val yearOfEra = y - era * 400
    val dayOfYear = (153 * (if (month > 2) month - 3 else month + 9) + 2) / 5 + day - 1
    val dayOfEra = yearOfEra * 365 + yearOfEra / 4 - yearOfEra / 100 + dayOfYear
    return era.toLong() * 146_097L + dayOfEra - 719_468L
}

internal fun isXmlTagBoundary(char: Char?): Boolean =
    char == null || char == '>' || char == '/' || char.isWhitespace()

internal fun readXmlAttribute(tag: String, name: String): String? {
    var from = 0
    while (true) {
        val index = tag.indexOf(name, from)
        if (index < 0) return null
        var cursor = index + name.length
        val before = tag.getOrNull(index - 1)
        if (before == null || !before.isWhitespace()) {
            from = cursor
            continue
        }
        while (cursor < tag.length && tag[cursor].isWhitespace()) cursor++
        if (tag.getOrNull(cursor) != '=') {
            from = index + name.length
            continue
        }
        cursor++
        while (cursor < tag.length && tag[cursor].isWhitespace()) cursor++
        val quote = tag.getOrNull(cursor)
        if (quote != '"' && quote != '\'') {
            from = cursor
            continue
        }
        val end = tag.indexOf(quote, cursor + 1)
        if (end < 0) return null
        return tag.substring(cursor + 1, end)
    }
}

internal fun readXmlElementTexts(
    body: String,
    name: String,
    limit: Int = Int.MAX_VALUE,
): List<String> {
    val results = mutableListOf<String>()
    val open = "<$name"
    val close = "</$name>"
    var index = 0
    while (results.size < limit) {
        val start = body.indexOf(open, index)
        if (start < 0) break
        if (!isXmlTagBoundary(body.getOrNull(start + open.length))) {
            index = start + open.length
            continue
        }
        val tagEnd = body.indexOf('>', start)
        if (tagEnd < 0) break
        if (body[tagEnd - 1] == '/') {
            index = tagEnd + 1
            continue
        }
        val end = body.indexOf(close, tagEnd)
        if (end < 0) break
        val text = decodeXmlText(body.substring(tagEnd + 1, end)).trim()
        if (text.isNotEmpty()) results += text
        index = end + close.length
    }
    return results
}

private fun decodeXmlText(raw: String): String {
    if (!raw.contains("<![CDATA[")) return decodeXmlEntities(raw)
    val builder = StringBuilder(raw.length)
    var index = 0
    while (index < raw.length) {
        val cdataStart = raw.indexOf("<![CDATA[", index)
        if (cdataStart < 0) {
            builder.append(decodeXmlEntities(raw.substring(index)))
            break
        }
        builder.append(decodeXmlEntities(raw.substring(index, cdataStart)))
        val contentStart = cdataStart + 9
        val cdataEnd = raw.indexOf("]]>", contentStart)
        if (cdataEnd < 0) {
            builder.append(raw.substring(contentStart))
            break
        }
        builder.appendRange(raw, contentStart, cdataEnd)
        index = cdataEnd + 3
    }
    return builder.toString()
}

internal fun decodeXmlEntities(value: String): String {
    if ('&' !in value) return value
    val builder = StringBuilder(value.length)
    var index = 0
    while (index < value.length) {
        val char = value[index]
        if (char == '&') {
            val semicolon = value.indexOf(';', index + 1)
            if (semicolon > index && semicolon - index <= 10) {
                val entity = value.substring(index + 1, semicolon)
                val decoded = when {
                    entity == "amp" -> "&"
                    entity == "lt" -> "<"
                    entity == "gt" -> ">"
                    entity == "quot" -> "\""
                    entity == "apos" -> "'"
                    entity.startsWith("#x") || entity.startsWith("#X") ->
                        entity.substring(2).toIntOrNull(16)?.let(::xmlCodePointToString)
                    entity.startsWith("#") -> entity.substring(1).toIntOrNull()?.let(::xmlCodePointToString)
                    else -> null
                }
                if (decoded != null) {
                    builder.append(decoded)
                    index = semicolon + 1
                    continue
                }
            }
        }
        builder.append(char)
        index++
    }
    return builder.toString()
}

private fun xmlCodePointToString(codePoint: Int): String? = when (codePoint) {
    in 0..0xFFFF -> codePoint.toChar().toString()
    in 0x10000..0x10FFFF -> {
        val value = codePoint - 0x10000
        charArrayOf(((value shr 10) + 0xD800).toChar(), ((value and 0x3FF) + 0xDC00).toChar()).concatToString()
    }
    else -> null
}
