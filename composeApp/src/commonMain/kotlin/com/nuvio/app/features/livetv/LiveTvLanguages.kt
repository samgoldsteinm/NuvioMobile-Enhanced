package com.nuvio.app.features.livetv

import com.nuvio.app.features.addons.httpGetText
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Selects the channels whose language is not known. */
internal const val LIVE_TV_LANGUAGE_UNKNOWN = "?"

/** Ends a saved choice that leaves out the channels whose language is not known: "eng-". */
private const val WITHOUT_UNKNOWN = "-"

/** The saved choice: a language, or none, and whether channels without a known one come along. */
internal data class LiveTvLanguageChoice(val code: String, val withUnknown: Boolean) {
    val saved: String get() = if (withUnknown) code else code + WITHOUT_UNKNOWN
}

internal fun liveTvLanguageChoice(saved: String) =
    LiveTvLanguageChoice(saved.removeSuffix(WITHOUT_UNKNOWN), !saved.endsWith(WITHOUT_UNKNOWN))

private const val PUBLIC_LANGUAGES_URL = "https://iptv-org.github.io/api/feeds.json"

internal data class LiveTvLanguageOption(val code: String, val label: String, val channelCount: Int)

private class Language(val code: String, val label: String, countries: String, words: String) {
    val countries = countries.split(' ').filter(String::isNotEmpty)
    val words = words.split(' ').filter(String::isNotEmpty)
}

private val languages = listOf(
    Language("eng", "English", "us usa uk gb gbr en ca can au aus nz ie irl za ng gh ke jm tt", "english usa american america british britain canada canadian australia ireland zealand"),
    Language("spa", "Spanish", "es esp mx mex ar arg co col cl ve pe ec uy py bo cr cu do gt hn ni pa pr sv lat latam", "spanish espanol espana latino latinos latina mexico argentina colombia deportes telemundo univision unimas galavision latam castellano"),
    Language("fra", "French", "fr fra be sn ci cm ht mc", "french francais france quebec"),
    Language("deu", "German", "de ger deu at aut ch", "german deutsch deutschland germany austria osterreich"),
    Language("ita", "Italian", "it ita sm", "italian italiano italia italy"),
    Language("por", "Portuguese", "pt por br bra ao mz", "portuguese portugues portugal brasil brazil"),
    Language("nld", "Dutch", "nl nld sr", "dutch nederland nederlands netherlands"),
    Language("ara", "Arabic", "ae sa eg ma dz tn iq jo lb sy kw qa bh om ye ly sd ps ara", "arabic arab arabe egypt saudi maroc morocco lebanon iraq"),
    Language("tur", "Turkish", "tr tur", "turkish turkey turkiye turk"),
    Language("pol", "Polish", "pl pol", "polish poland polska"),
    Language("rus", "Russian", "ru rus by", "russian russia"),
    Language("ukr", "Ukrainian", "ua ukr", "ukrainian ukraine"),
    Language("ron", "Romanian", "ro rou md", "romanian romania"),
    Language("ell", "Greek", "gr ell cy", "greek greece"),
    Language("sqi", "Albanian", "al alb xk", "albanian albania shqip kosovo"),
    Language("hrv", "Croatian", "hr hrv", "croatian croatia hrvatska"),
    Language("srp", "Serbian", "rs srb", "serbian serbia srbija"),
    Language("bul", "Bulgarian", "bg bul", "bulgarian bulgaria"),
    Language("hun", "Hungarian", "hu hun", "hungarian hungary magyar"),
    Language("ces", "Czech", "cz cze", "czech"),
    Language("slk", "Slovak", "sk svk", "slovak slovakia"),
    Language("swe", "Swedish", "se swe", "swedish sweden sverige"),
    Language("nor", "Norwegian", "no nor", "norwegian norway norge"),
    Language("dan", "Danish", "dk dnk", "danish denmark danmark"),
    Language("fin", "Finnish", "fi fin", "finnish finland suomi"),
    Language("hin", "Hindi", "in ind", "hindi india indian"),
    Language("urd", "Urdu", "pk pak", "urdu pakistan pakistani"),
    Language("ben", "Bengali", "bd", "bengali bangla bangladesh"),
    Language("pan", "Punjabi", "", "punjabi"),
    Language("tam", "Tamil", "lk", "tamil"),
    Language("tel", "Telugu", "", "telugu"),
    Language("fas", "Persian", "ir irn", "persian farsi iran"),
    Language("heb", "Hebrew", "il isr", "hebrew israel"),
    Language("zho", "Chinese", "cn chn tw hk mo", "chinese china taiwan mandarin cantonese"),
    Language("jpn", "Japanese", "jp jpn", "japanese japan"),
    Language("kor", "Korean", "kr kor", "korean korea"),
    Language("vie", "Vietnamese", "vn vnm", "vietnamese vietnam"),
    Language("tha", "Thai", "th tha", "thai thailand"),
    Language("ind", "Indonesian", "id idn", "indonesian indonesia"),
    Language("msa", "Malay", "my mys", "malay malaysia"),
    Language("tgl", "Filipino", "ph phl", "filipino tagalog philippines pinoy"),
)

private const val OTHER_LANGUAGE_LABELS = "amh=Amharic|aze=Azerbaijani|bel=Belarusian|bos=Bosnian|cat=Catalan|cmn=Mandarin|cym=Welsh|" +
    "est=Estonian|eus=Basque|gle=Irish|glg=Galician|guj=Gujarati|hau=Hausa|hye=Armenian|" +
    "isl=Icelandic|kan=Kannada|kat=Georgian|kaz=Kazakh|khm=Khmer|kir=Kyrgyz|kur=Kurdish|" +
    "lao=Lao|lav=Latvian|lit=Lithuanian|ltz=Luxembourgish|mal=Malayalam|mar=Marathi|mkd=Macedonian|" +
    "mlt=Maltese|mon=Mongolian|mya=Burmese|nep=Nepali|pus=Pashto|sin=Sinhala|slv=Slovenian|" +
    "som=Somali|swa=Swahili|tgk=Tajik|tuk=Turkmen|uzb=Uzbek|yor=Yoruba|yue=Cantonese|" +
    "pap=Papiamento|asm=Assamese|hat=Haitian Creole|bho=Bhojpuri|lug=Ganda|ori=Odia|prd=Dari|div=Divehi|" +
    "mai=Maithili|kin=Kinyarwanda|cnr=Montenegrin|jav=Javanese|afr=Afrikaans|lin=Lingala|wol=Wolof|" +
    "rom=Romani|sun=Sundanese|zza=Zaza|gla=Scottish Gaelic|zul=Zulu|mri=Maori|lat=Latin"

private val languageLabels = languages.associate { it.code to it.label } +
    OTHER_LANGUAGE_LABELS.split('|').associate { it.substringBefore('=') to it.substringAfter('=') }
private val languageByCountry = languages.flatMap { item -> item.countries.map { it to item.code } }.toMap()
private val languageByWord = languages.flatMap { item -> item.words.map { it to item.code } }.toMap()
private val languageByTag = mapOf(
    "en" to "eng", "es" to "spa", "fr" to "fra", "de" to "deu", "it" to "ita", "pt" to "por", "nl" to "nld", "ar" to "ara", "tr" to "tur",
    "pl" to "pol", "ru" to "rus", "uk" to "ukr", "ro" to "ron", "el" to "ell", "sq" to "sqi", "hr" to "hrv", "sr" to "srp", "bg" to "bul",
    "hu" to "hun", "cs" to "ces", "sk" to "slk", "sv" to "swe", "no" to "nor", "da" to "dan", "fi" to "fin", "hi" to "hin", "ur" to "urd",
    "bn" to "ben", "pa" to "pan", "ta" to "tam", "te" to "tel", "fa" to "fas", "he" to "heb", "zh" to "zho", "ja" to "jpn", "ko" to "kor",
    "vi" to "vie", "th" to "tha", "id" to "ind", "ms" to "msa", "tl" to "tgl",
)

/** Words that name a country more than a language: "US Latino" is Spanish and "Canada French" is French. */
private val countryWords = setOf("usa", "american", "america", "canada", "canadian", "india", "indian", "australia")

/** "Croatia vs Kazakhstan", "French Open" and "F1: Mexico Grand Prix" name who plays or where, not a language. */
private val eventName = Regex(
    "\\s(?:vs?\\.?|@)\\s|\\b(?:grand prix|gp|f1|motogp|open|cup|championships?|league|tournament|qualifying|round \\d+|week \\d+)\\b",
    RegexOption.IGNORE_CASE,
)
/** "Real Madrid vs Getafe (Spanish)" */
private val bracketed = Regex("[(\\[]([^)\\]]+)[)\\]]")
/** "ABC 10 (wplg) Miami" and "CBS (krqe) Albuquerque": a United States station by its call sign. */
private val usStation = Regex("\\b(?:abc|cbs|nbc|fox|pbs|cw|mynetworktv)\\b.*\\b[kw][a-z]{2,3}\\b", RegexOption.IGNORE_CASE)
private val languagePrefix = Regex("^[^\\p{L}\\p{N}]*(\\p{L}{2,5})(?:\\s*[:|\\])]|\\s+[-\u2013]\\s|\\s*[\u2605\u25CF\u258E\u2503])")

internal fun liveTvLanguageLabel(code: String): String = languageLabels[code] ?: code.uppercase()

/** The languages of a channel as three letter codes, from the labels its playlist gives it. */
internal fun guessLiveTvLanguages(
    name: String,
    group: String?,
    epgId: String?,
    language: String? = null,
    country: String? = null,
): List<String> {
    language?.split(',', ';', '/')
        ?.mapNotNull { languageCode(it.trim().lowercase()) }
        ?.distinct()
        ?.takeIf { it.isNotEmpty() }
        ?.let { return it }
    val code = namedLanguage(group.orEmpty())
        ?: nameLanguage(name)
        ?: prefixedLanguage(name)
        ?: groupLanguage(group.orEmpty())
        ?: country?.split(',', ';')?.firstNotNullOfOrNull { languageByCountry[it.trim().lowercase()] }
        ?: scriptLanguage(name)
        ?: "eng".takeIf { usStation.containsMatchIn(name) }
        ?: liveTvCountryOfEpgId(epgId)?.let(languageByCountry::get)
    return listOfNotNull(code)
}

/** "EN", "English" and "Spanish", as lists write them next to a name. */
internal fun isLiveTvLanguageLabel(value: String): Boolean = languageByTag.containsKey(value) || languageByWord.containsKey(value)

internal fun LiveTvChannel.withGuessedLanguages(): LiveTvChannel =
    copy(languages = guessLiveTvLanguages(name = name, group = group, epgId = epgId))

private fun languageCode(value: String): String? = when {
    value in languageLabels -> value
    value in languageByWord -> languageByWord[value]
    else -> languageByTag[value]
}

private fun languageWords(value: String): List<String> {
    val words = mutableListOf<String>()
    val word = StringBuilder()
    value.lowercase().forEach { char ->
        if (char.isLetterOrDigit()) {
            word.append(withoutAccent(char))
        } else if (word.isNotEmpty()) {
            words += word.toString()
            word.clear()
        }
    }
    if (word.isNotEmpty()) words += word.toString()
    return words
}

private fun withoutAccent(char: Char): Char = when (char) {
    in "\u00E0\u00E1\u00E2\u00E3\u00E4\u00E5" -> 'a'
    '\u00E7' -> 'c'
    in "\u00E8\u00E9\u00EA\u00EB" -> 'e'
    in "\u00EC\u00ED\u00EE\u00EF" -> 'i'
    '\u00F1' -> 'n'
    in "\u00F2\u00F3\u00F4\u00F5\u00F6" -> 'o'
    in "\u00F9\u00FA\u00FB\u00FC" -> 'u'
    else -> char
}

private fun nameLanguage(name: String): String? =
    if (eventName.containsMatchIn(name)) {
        bracketed.findAll(name).firstNotNullOfOrNull { namedLanguage(it.groupValues[1]) }
    } else {
        namedLanguage(name)
    }

/** A language that is spelled out. */
private fun namedLanguage(value: String): String? =
    languageWords(value).let { words ->
        words.withIndex().firstNotNullOfOrNull { (index, word) ->
            val isNewMexico = word == "mexico" && words.getOrNull(index - 1) == "new"
            languageByWord[word]?.takeIf { word !in countryWords && !isNewMexico }
        }
    }

/** "US: ESPN", "[FR] TF1" or "UK | BBC One". */
private fun prefixedLanguage(value: String): String? =
    languagePrefix.find(value)
        // "(gt) MSG" is a mark some lists put before channels, not Guatemala.
        ?.takeUnless { it.value.trim().equals("(gt)", ignoreCase = true) || it.value.endsWith("(gt)", ignoreCase = true) }
        ?.groupValues?.get(1)?.lowercase()?.let(languageByCountry::get)

private fun groupLanguage(group: String): String? = prefixedLanguage(group)
    ?: languageByCountry[group.trim().lowercase()]
    ?: languageWords(group).firstNotNullOfOrNull(languageByWord::get)

private fun scriptLanguage(value: String): String? = value.firstNotNullOfOrNull { char ->
    when (char) {
        in '\u0370'..'\u03FF' -> "ell"
        in '\u0400'..'\u04FF' -> "rus"
        in '\u0590'..'\u05FF' -> "heb"
        in '\u0600'..'\u06FF' -> "ara"
        in '\u0900'..'\u097F' -> "hin"
        in '\u0E00'..'\u0E7F' -> "tha"
        in '\u3040'..'\u30FF' -> "jpn"
        in '\u4E00'..'\u9FFF' -> "zho"
        in '\uAC00'..'\uD7AF' -> "kor"
        else -> null
    }
}

@Serializable
private data class PublicFeed(
    val channel: String = "",
    val id: String = "",
    @SerialName("is_main") val isMain: Boolean = false,
    val languages: List<String> = emptyList(),
)

private val publicFeedJson = Json { ignoreUnknownKeys = true }

/**
 * Whether ids look like "CNN.us@SD", the style of the public iptv-org lists. Those do not say
 * languages themselves, but iptv-org publishes the languages of every channel next to them.
 */
internal fun usesPublicLiveTvIds(channels: List<LiveTvChannel>): Boolean =
    channels.isNotEmpty() && channels.count { channel ->
        val id = channel.epgId
        id != null && '@' in id && liveTvCountryOfEpgId(id) != null
    } * 2 > channels.size

internal fun parsePublicLiveTvLanguages(json: String): Map<String, List<String>> {
    val result = HashMap<String, List<String>>()
    publicFeedJson.decodeFromString<List<PublicFeed>>(json).forEach { feed ->
        if (feed.languages.isEmpty()) return@forEach
        val channel = feed.channel.lowercase()
        result["$channel@${feed.id.lowercase()}"] = feed.languages
        if (feed.isMain || channel !in result) result[channel] = feed.languages
    }
    return result
}

internal fun List<LiveTvChannel>.withPublicLanguages(known: Map<String, List<String>>): List<LiveTvChannel> = map { channel ->
    val id = channel.epgId?.trim()?.lowercase() ?: return@map channel
    val found = known[id] ?: known[id.substringBefore('@')] ?: return@map channel
    channel.copy(languages = found)
}

internal suspend fun loadPublicLiveTvLanguages(channels: List<LiveTvChannel>): List<LiveTvChannel> =
    if (usesPublicLiveTvIds(channels)) {
        channels.withPublicLanguages(parsePublicLiveTvLanguages(httpGetText(PUBLIC_LANGUAGES_URL)))
    } else {
        channels
    }

/** Most common first. Channels without a known language come last, under [LIVE_TV_LANGUAGE_UNKNOWN]. */
internal fun liveTvLanguageOptions(channels: List<LiveTvChannel>, unknownLabel: String): List<LiveTvLanguageOption> {
    val known = channels.flatMap { it.languages.distinct() }
        .groupingBy { it }
        .eachCount()
        .map { (code, count) -> LiveTvLanguageOption(code, liveTvLanguageLabel(code), count) }
        .sortedWith(compareByDescending<LiveTvLanguageOption> { it.channelCount }.thenBy { it.label })
    val unknown = channels.count { it.languages.isEmpty() }
    return if (unknown == 0 || known.isEmpty()) known else known + LiveTvLanguageOption(LIVE_TV_LANGUAGE_UNKNOWN, unknownLabel, unknown)
}

/** [language] is a [LiveTvLanguageChoice.saved]. An empty one, or one no channel has, shows every channel. */
internal fun List<LiveTvChannel>.inLiveTvLanguage(language: String): List<LiveTvChannel> {
    val (code, withUnknown) = liveTvLanguageChoice(language)
    if (code.isEmpty()) return this
    val matches = filter { channel ->
        if (code == LIVE_TV_LANGUAGE_UNKNOWN) channel.languages.isEmpty() else code in channel.languages
    }
    return when {
        matches.isEmpty() -> this
        withUnknown && code != LIVE_TV_LANGUAGE_UNKNOWN -> filter { it.languages.isEmpty() || code in it.languages }
        else -> matches
    }
}
