package com.nuvio.app.features.livetv

private const val COUNTRY_TABLE = "ad=andorra|ae=united arab emirates|af=afghanistan|ag=antigua & barbuda|ai=anguilla|al=albania|" +
    "am=armenia|ao=angola|aq=antarctica|ar=argentina|as=american samoa|at=austria|au=australia|" +
    "aw=aruba|ax=åland islands|az=azerbaijan|ba=bosnia & herzegovina|bb=barbados|bd=bangladesh|" +
    "be=belgium|bf=burkina faso|bg=bulgaria|bh=bahrain|bi=burundi|bj=benin|bl=st. barthélemy|" +
    "bm=bermuda|bn=brunei|bo=bolivia|bq=caribbean netherlands|br=brazil|bs=bahamas|bt=bhutan|" +
    "bv=bouvet island|bw=botswana|by=belarus|bz=belize|ca=canada|cc=cocos (keeling) islands|" +
    "cd=congo - kinshasa|cf=central african republic|cg=congo - brazzaville|ch=switzerland|" +
    "ci=côte d’ivoire|ck=cook islands|cl=chile|cm=cameroon|cn=china|co=colombia|cr=costa rica|cu=cuba|" +
    "cv=cape verde|cw=curaçao|cx=christmas island|cy=cyprus|cz=czechia|de=germany|dj=djibouti|" +
    "dk=denmark|dm=dominica|do=dominican republic|dz=algeria|ec=ecuador|ee=estonia|eg=egypt|" +
    "eh=western sahara|er=eritrea|es=spain|et=ethiopia|fi=finland|fj=fiji|fk=falkland islands|" +
    "fm=micronesia|fo=faroe islands|fr=france|ga=gabon|gb=united kingdom|gd=grenada|ge=georgia|" +
    "gf=french guiana|gg=guernsey|gh=ghana|gi=gibraltar|gl=greenland|gm=gambia|gn=guinea|" +
    "gp=guadeloupe|gq=equatorial guinea|gr=greece|gs=south georgia & south sandwich islands|" +
    "gt=guatemala|gu=guam|gw=guinea-bissau|gy=guyana|hk=hong kong sar china|" +
    "hm=heard & mcdonald islands|hn=honduras|hr=croatia|ht=haiti|hu=hungary|id=indonesia|ie=ireland|" +
    "il=israel|im=isle of man|in=india|io=british indian ocean territory|iq=iraq|ir=iran|is=iceland|" +
    "it=italy|je=jersey|jm=jamaica|jo=jordan|jp=japan|ke=kenya|kg=kyrgyzstan|kh=cambodia|ki=kiribati|" +
    "km=comoros|kn=st. kitts & nevis|kp=north korea|kr=south korea|kw=kuwait|ky=cayman islands|" +
    "kz=kazakhstan|la=laos|lb=lebanon|lc=st. lucia|li=liechtenstein|lk=sri lanka|lr=liberia|" +
    "ls=lesotho|lt=lithuania|lu=luxembourg|lv=latvia|ly=libya|ma=morocco|mc=monaco|md=moldova|" +
    "me=montenegro|mf=st. martin|mg=madagascar|mh=marshall islands|mk=north macedonia|ml=mali|" +
    "mm=myanmar (burma)|mn=mongolia|mo=macao sar china|mp=northern mariana islands|mq=martinique|" +
    "mr=mauritania|ms=montserrat|mt=malta|mu=mauritius|mv=maldives|mw=malawi|mx=mexico|my=malaysia|" +
    "mz=mozambique|na=namibia|nc=new caledonia|ne=niger|nf=norfolk island|ng=nigeria|ni=nicaragua|" +
    "nl=netherlands|no=norway|np=nepal|nr=nauru|nu=niue|nz=new zealand|om=oman|pa=panama|pe=peru|" +
    "pf=french polynesia|pg=papua new guinea|ph=philippines|pk=pakistan|pl=poland|" +
    "pm=st. pierre & miquelon|pn=pitcairn islands|pr=puerto rico|ps=palestinian territories|" +
    "pt=portugal|pw=palau|py=paraguay|qa=qatar|re=réunion|ro=romania|rs=serbia|ru=russia|rw=rwanda|" +
    "sa=saudi arabia|sb=solomon islands|sc=seychelles|sd=sudan|se=sweden|sg=singapore|sh=st. helena|" +
    "si=slovenia|sj=svalbard & jan mayen|sk=slovakia|sl=sierra leone|sm=san marino|sn=senegal|" +
    "so=somalia|sr=suriname|ss=south sudan|st=são tomé & príncipe|sv=el salvador|sx=sint maarten|" +
    "sy=syria|sz=eswatini|tc=turks & caicos islands|td=chad|tf=french southern territories|tg=togo|" +
    "th=thailand|tj=tajikistan|tk=tokelau|tl=timor-leste|tm=turkmenistan|tn=tunisia|to=tonga|" +
    "tr=turkey|tt=trinidad & tobago|tv=tuvalu|tw=taiwan|tz=tanzania|ua=ukraine|ug=uganda|" +
    "um=u.s. outlying islands|us=united states|uy=uruguay|uz=uzbekistan|va=vatican city|" +
    "vc=st. vincent & grenadines|ve=venezuela|vg=british virgin islands|vi=u.s. virgin islands|" +
    "vn=vietnam|vu=vanuatu|wf=wallis & futuna|ws=samoa|ye=yemen|yt=mayotte|za=south africa|zm=zambia|" +
    "zw=zimbabwe"

private val countryCodeByName: Map<String, String> by lazy {
    COUNTRY_TABLE.split('|').associate { it.substringAfter('=') to it.substringBefore('=') } +
        mapOf("usa" to "us", "uk" to "gb", "turkey" to "tr", "turkiye" to "tr")
}
private val countryCodeByFeed: Map<String, String> by lazy { countryCodeByName.mapKeys { (name, _) -> name.replace(" ", "") } }
private val countryCodes: Set<String> by lazy {
    // ".tv" at the end of a guide id is a web address far more often than it is Tuvalu.
    COUNTRY_TABLE.split('|').mapTo(HashSet()) { it.substringBefore('=') }.apply { remove("tv") }
}

/** Prefixes that lists use for a language or a region rather than the country with that code. */
private val ambiguousPrefixes = setOf("ar", "la", "sd")
private val countryPrefix = Regex("^[^\\p{L}\\p{N}]*([a-z]{2,3})\\s*[:|\\])]")
private val bracketed = Regex("[(\\[]([^)\\]]+)[)\\]]")

private fun countryCode(value: String): String? = when (value) {
    "uk" -> "gb"
    in countryCodes -> value
    else -> null
}

/** "CNN.us@HD" is "us" and "FailArmy.us@Poland", a feed made for another country, is "pl". */
internal fun liveTvCountryOfEpgId(id: String?): String? {
    val lower = id?.trim()?.lowercase() ?: return null
    val ending = lower.substringBefore('@').substringAfterLast('.', "")
    return feedCountry(lower.substringAfter('@', "")) ?: countryCode(ending) ?: liveTvNumberedCountry(ending)
}

/** Some guides number their countries: "CNN.us2" or "WABC.us_locals1". */
internal fun liveTvNumberedCountry(ending: String): String? =
    numberedCountry.find(ending)?.groupValues?.get(1)?.takeIf { it != "la" }?.let(::countryCode)

private val numberedCountry = Regex("^([a-z]{2})(?:\\d|_[a-z]+\\d?)$")

private fun feedCountry(feed: String): String? = when (feed) {
    // Standard definition, not Sudan.
    "", "sd" -> null
    "latam", "latinamerica" -> "latam"
    else -> countryCode(feed) ?: countryCodeByFeed[feed]
}

/**
 * The country a channel says it is from: in its guide id, a "UK:" prefix or "(Pakistan)". Null when
 * it does not say.
 */
internal fun liveTvChannelCountry(name: String, epgId: String?): String? {
    liveTvCountryOfEpgId(epgId)?.let { return it }
    val lower = name.lowercase()
    countryPrefix.find(lower)
        // "(gt) MSG" is a mark some lists put before channels, not Guatemala.
        ?.takeUnless { it.value.trim() == "(gt)" }
        ?.groupValues?.get(1)
        ?.takeIf { it !in ambiguousPrefixes }
        ?.let { countryCode(it) ?: countryCodeByName[it] }
        ?.let { return it }
    return bracketed.findAll(lower).firstNotNullOfOrNull { countryCodeByName[it.groupValues[1].trim()] }
}

private const val LATIN_AMERICA = "latam"
private val countryCodeByLongCode = mapOf(
    "usa" to "us", "gbr" to "gb", "can" to "ca", "aus" to "au", "nzl" to "nz", "irl" to "ie", "mex" to "mx", "fra" to "fr", "deu" to "de",
    "ger" to "de", "esp" to "es", "ita" to "it", "bra" to "br", "ind" to "in", "pak" to "pk", "tur" to "tr", "nld" to "nl", "pol" to "pl",
)
private val countryCodeByOtherName = mapOf(
    "america" to "us", "american" to "us", "british" to "gb", "britain" to "gb", "england" to "gb", "scotland" to "gb", "canadian" to "ca",
    "australian" to "au", "irish" to "ie", "mexican" to "mx", "indian" to "in", "pakistani" to "pk", "german" to "de", "italian" to "it",
    "brazilian" to "br", "brasil" to "br", "deutschland" to "de", "espana" to "es", "uae" to "ae", "korea" to "kr", "hong kong" to "hk",
    "palestine" to "ps", "czech" to "cz", "bosnia" to "ba", "latin america" to LATIN_AMERICA, "latin american" to LATIN_AMERICA, "latam" to LATIN_AMERICA,
)
/** Also a state, or part of the name of one. */
private val notOnlyCountries = setOf("georgia", "jersey", "new jersey", "new mexico", "chad")
private val groupPrefix = Regex("^[^\\p{L}\\p{N}]*([a-z]{2,3})(?:\\s*[:|\\])]|\\s+[-\u2013]\\s|\\s*[\u2605\u25CF\u258E\u2503])")
private val countryTail = Regex("\\b(USA|US|UK)(?:\\s+(?:UHD|FHD|HD|SD|4K|HEVC))*\\s*$")
private val notWord = Regex("[^\\p{L}\\p{N}]+")

/** Where a channel is from, from what its playlist or add-on says: a two letter code, or null. A language alone is no answer. */
internal fun guessLiveTvRegion(name: String, group: String?, epgId: String?, country: String? = null): String? =
    country?.split(',', ';', '/')?.firstNotNullOfOrNull { regionCode(it.trim().lowercase()) }
        ?: liveTvChannelCountry(name, epgId)
        ?: prefixRegion(name)
        ?: countryTail.find(name)?.groupValues?.get(1)?.lowercase()?.let(::regionCode)
        ?: group?.let(::groupRegion)
        ?: "us".takeIf { isUsStation(name) }

private fun regionCode(value: String): String? =
    countryCode(value) ?: countryCodeByLongCode[value] ?: countryCodeByName[value] ?: countryCodeByOtherName[value]

/** "US ★ ESPN", "CAN: TSN" or "UK - News". */
private fun prefixRegion(value: String): String? =
    groupPrefix.find(value.lowercase())
        ?.takeUnless { it.value.trim() == "(gt)" }
        ?.groupValues?.get(1)
        ?.takeIf { it !in ambiguousPrefixes }
        ?.let { countryCode(it) ?: countryCodeByLongCode[it] }

/** "UK | Sports", "US Locals", "United Kingdom News" or "CA". */
private fun groupRegion(group: String): String? {
    val lower = group.trim().lowercase()
    prefixRegion(group)?.let { return it }
    if (lower !in ambiguousPrefixes) (countryCode(lower) ?: countryCodeByLongCode[lower])?.let { return it }
    val words = group.split(notWord).filter(String::isNotEmpty)
    var index = 0
    while (index < words.size) {
        // "us" and "uk" are only countries in capitals: "Watch with us".
        when (words[index]) {
            "US", "USA" -> return "us"
            "UK" -> return "gb"
        }
        var length = minOf(3, words.size - index)
        while (length > 0) {
            val phrase = words.subList(index, index + length).joinToString(" ").lowercase()
            if (phrase in notOnlyCountries) break
            (countryCodeByName[phrase] ?: countryCodeByOtherName[phrase])?.let { return it }
            length--
        }
        index += maxOf(length, 1)
    }
    return null
}

private val smallWords = setOf("and", "of", "the")

internal fun liveTvRegionLabel(code: String): String = when (code) {
    LATIN_AMERICA -> "Latin America"
    "hk" -> "Hong Kong"
    "mo" -> "Macao"
    else -> countryNameByCode[code]?.split(' ')?.joinToString(" ") { word ->
        when {
            word in smallWords -> word
            '.' in word && word != "st." -> word.uppercase()
            else -> word.replaceFirstChar(Char::uppercase)
        }
    } ?: code.uppercase()
}

private val countryNameByCode: Map<String, String> by lazy {
    COUNTRY_TABLE.split('|').associate { it.substringBefore('=') to it.substringAfter('=') }
}
