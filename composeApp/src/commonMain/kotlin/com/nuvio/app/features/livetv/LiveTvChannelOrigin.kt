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
private val ambiguousPrefixes = setOf("ar", "la")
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
    return feedCountry(lower.substringAfter('@', ""))
        ?: countryCode(lower.substringBefore('@').substringAfterLast('.', ""))
}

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
    countryPrefix.find(lower)?.groupValues?.get(1)
        ?.takeIf { it !in ambiguousPrefixes }
        ?.let { countryCode(it) ?: countryCodeByName[it] }
        ?.let { return it }
    return bracketed.findAll(lower).firstNotNullOfOrNull { countryCodeByName[it.groupValues[1].trim()] }
}
