package com.nuvio.app.features.livetv

private const val MAX_ELEMENT_BYTES = 1024 * 1024
private const val MAX_DESCRIPTION_LENGTH = 600
private val closeChannel = "</channel>".encodeToByteArray()
private val closeProgramme = "</programme>".encodeToByteArray()
private val channelName = "channel".encodeToByteArray()
private val programmeName = "programme".encodeToByteArray()
private const val OPEN = '<'.code.toByte()
private const val CLOSE = '>'.code.toByte()
private const val SLASH = '/'.code.toByte()

/** What the channels can be found by in a guide. The rest of a guide, often most of it, is not kept. */
internal class LiveTvWantedPrograms(channels: List<LiveTvChannel>) {
    private val ids = HashSet<String>()
    private val channelIds = HashSet<String>()
    private val names = HashSet<String>()

    init {
        channels.forEach { channel ->
            channel.epgId?.trim()?.takeIf(String::isNotBlank)?.let(::liveTvEpgKey)?.let { key ->
                ids += key
                channelIds += key.substringBefore('@')
                names += epgIdNameCandidates(key)
            }
            names += normalizeEpgChannelName(channel.name)
        }
        names -= ""
    }

    fun hasId(epgKey: String): Boolean = epgKey in ids || epgKey.substringBefore('@') in channelIds

    fun hasName(name: String): Boolean = name in names

    fun covers(other: LiveTvWantedPrograms): Boolean =
        ids.containsAll(other.ids) && names.containsAll(other.names)
}

/**
 * Reads an XMLTV guide as it arrives. Guides can be hundreds of megabytes, so the text is never
 * held as a whole. Without [wanted] the programs of every channel are kept.
 */
internal class LiveTvXmltvReader(
    private val windowStartMillis: Long,
    private val windowEndMillis: Long,
    private val wanted: LiveTvWantedPrograms? = null,
) {
    private var buffer = ByteArray(128 * 1024)
    private var size = 0
    private var isLatin: Boolean? = null

    private val keysByName = HashMap<String, LinkedHashSet<String>>()
    private val idKeysByName = HashMap<String, LinkedHashSet<String>>()
    private val keysOfWantedNames = HashSet<String>()
    private val keysWithPrograms = HashSet<String>()
    private val programs = HashMap<String, MutableList<LiveTvEpgProgram>>()
    private val texts = HashMap<String, String>()

    fun read(bytes: ByteArray, length: Int = bytes.size) {
        if (size + length > buffer.size) buffer = buffer.copyOf(maxOf(buffer.size * 2, size + length))
        bytes.copyInto(buffer, size, 0, length)
        size += length
        if (isLatin == null) {
            val head = buffer.decodeToString(0, minOf(size, 200)).lowercase()
            val declaration = head.substringBefore("?>")
            // The first piece can end inside the declaration; nothing is read before it is complete.
            if (size < 200 && declaration == head) return
            isLatin = "iso-8859-1" in declaration || "windows-1252" in declaration
        }
        readBuffer()
    }

    private fun readBuffer() {
        val done = readElements()
        buffer.copyInto(buffer, 0, done, size)
        size -= done
    }

    /** Returns how far the buffer was read; an element that has not fully arrived stays. */
    private fun readElements(): Int {
        var index = 0
        while (true) {
            val start = indexOf(OPEN, index)
            if (start < 0) return size
            // The longest name and the character after it.
            if (size - start <= programmeName.size + 1) return start
            val isChannel = isNamed(start, channelName)
            if (!isChannel && !isNamed(start, programmeName)) {
                index = start + 1
                continue
            }
            val tagEnd = indexOf(CLOSE, start)
            val isSelfClosing = tagEnd > 0 && buffer[tagEnd - 1] == SLASH
            val end = when {
                tagEnd < 0 -> -1
                isSelfClosing -> tagEnd
                else -> indexOf(if (isChannel) closeChannel else closeProgramme, tagEnd)
            }
            if (end < 0) {
                if (size - start < MAX_ELEMENT_BYTES) return start
                index = start + 1
                continue
            }
            val openTag = text(start, tagEnd)
            if (isChannel) {
                readChannel(openTag, tagEnd + 1, if (isSelfClosing) tagEnd + 1 else end)
            } else if (!isSelfClosing) {
                readProgramme(openTag, tagEnd + 1, end)
            }
            index = end + 1
        }
    }

    private fun readChannel(openTag: String, bodyStart: Int, bodyEnd: Int) {
        val id = readXmlAttribute(openTag, "id")?.let(::decodeXmlEntities)?.trim()?.takeIf(String::isNotBlank) ?: return
        val key = liveTvEpgKey(id)
        if (bodyEnd > bodyStart) {
            readXmlElementTexts(text(bodyStart, bodyEnd), "display-name").forEach { addName(keysByName, normalizeEpgChannelName(it), key) }
        }
        epgIdNameCandidates(id).forEach { addName(idKeysByName, it, key) }
    }

    private fun addName(names: HashMap<String, LinkedHashSet<String>>, name: String, key: String) {
        if (name.isBlank() || wanted?.hasName(name) == false) return
        names.getOrPut(name, ::LinkedHashSet) += key
        keysOfWantedNames += key
    }

    private fun readProgramme(openTag: String, bodyStart: Int, bodyEnd: Int) {
        val startMillis = readXmlAttribute(openTag, "start")?.let(::parseXmltvTime) ?: return
        if (startMillis > windowEndMillis) return
        val stopMillis = readXmlAttribute(openTag, "stop")?.let(::parseXmltvTime)
        if (stopMillis != null && stopMillis < windowStartMillis) return
        val channel = readXmlAttribute(openTag, "channel")?.let(::decodeXmlEntities)?.trim()?.takeIf(String::isNotBlank) ?: return
        val key = liveTvEpgKey(channel)
        keysWithPrograms += key
        if (wanted != null && !wanted.hasId(key) && key !in keysOfWantedNames) return
        val body = text(bodyStart, bodyEnd)
        val title = readXmlElementTexts(body, "title", limit = 1).firstOrNull() ?: return
        programs.getOrPut(key) { mutableListOf() } += LiveTvEpgProgram(
            title = shared(title),
            startMillis = startMillis,
            endMillis = stopMillis ?: -1L,
            description = readXmlElementTexts(body, "desc", limit = 1).firstOrNull()?.take(MAX_DESCRIPTION_LENGTH)?.let(::shared),
            category = readXmlElementTexts(body, "category", limit = 1).firstOrNull()?.let(::shared),
        )
    }

    /** The same show is listed many times, so its text is kept once. */
    private fun shared(text: String): String = texts.getOrPut(text) { text }

    fun finish(): LiveTvEpgGuide {
        if (isLatin == null) readBuffer()
        val finalized = programs
            .mapValues { (_, list) -> finalizeEpgPrograms(list, windowStartMillis) }
            .filterValues { it.isNotEmpty() }
        idKeysByName.forEach { (name, keys) -> keysByName.getOrPut(name, ::LinkedHashSet) += keys }
        return LiveTvEpgGuide(
            programsByEpgKey = finalized,
            epgKeysByName = keysByName.mapValues { (_, keys) -> keys.filter { it in finalized }.sortedBy(::isWestCoastEpgKey) }.filterValues { it.isNotEmpty() },
            guideCountry = usualEpgCountry(keysWithPrograms).orEmpty(),
        )
    }

    private fun isNamed(start: Int, name: ByteArray): Boolean {
        for (offset in name.indices) if (buffer[start + 1 + offset] != name[offset]) return false
        return isXmlTagBoundary(buffer[start + 1 + name.size].toInt().toChar())
    }

    private fun indexOf(value: Byte, from: Int): Int {
        for (index in from until size) if (buffer[index] == value) return index
        return -1
    }

    private fun indexOf(value: ByteArray, from: Int): Int {
        var index = indexOf(OPEN, from)
        while (index >= 0 && index + value.size <= size) {
            if (value.indices.all { buffer[index + it] == value[it] }) return index
            index = indexOf(OPEN, index + 1)
        }
        return -1
    }

    private fun text(start: Int, end: Int): String =
        if (isLatin == true) CharArray(end - start) { (buffer[start + it].toInt() and 0xFF).toChar() }.concatToString()
        else buffer.decodeToString(start, end)
}
