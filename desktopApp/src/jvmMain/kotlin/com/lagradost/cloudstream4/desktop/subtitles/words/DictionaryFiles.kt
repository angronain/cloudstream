package com.lagradost.cloudstream4.desktop.subtitles.words

import java.io.InputStream
import javax.xml.stream.XMLInputFactory
import javax.xml.stream.XMLStreamConstants
import javax.xml.stream.XMLStreamReader

/** One meaning, [note] says in the word's own language which sense of it that is */
data class Meaning(val text: String, val note: String? = null)

/** A word as a dictionary has it */
data class DictionaryEntry(
    val word: String,
    val meanings: List<Meaning>,
    /** Pinyin with marks, or how it is spoken in phonetic letters */
    val reading: String? = null,
    /** The traditional characters where they are others */
    val traditional: String? = null,
    /** "n", "v" and so on, as the dictionary shortens it */
    val kind: String? = null,
    /** "masc" or "fem" */
    val gender: String? = null,
) {
    /** Phonetic letters are put between slashes, pinyin is not */
    fun shownReading(language: WordLanguage): String? = reading?.let { if (language == WordLanguage.Chinese) it else "/$it/" }
}

/** Reads the formats dictionaries are published in. What cannot be read is left out, how much that may be is checked by the caller */
object DictionaryFiles {
    /**
     * @param declared how many entries the file says it has, null when it does not
     * @param read how many there were, also those left out on purpose
     */
    class Read(val declared: Int?, val read: Int)

    // CC-CEDICT and CFDICT, one entry per line: 漢字 汉字 [han4 zi4] /meaning/meaning/
    // The second version of the syntax has the reading in two brackets and its words written together: [[er4ci4 fang1cheng2]]

    private val cedictLine = Regex("""^(\S+) (\S+) \[\[?([^\]]*)\]?\] ?/(.*)/\s*$""")
    private val cedictCount = Regex("""^#! entries=(\d+)""")
    /** 漢字|汉字[han4 zi4], or without the first or the last part */
    private val reference = Regex("""(?:([\p{IsHan}\u30FB\uFF0C]+)\|)?([\p{IsHan}\u30FB\uFF0C]+)\[([^\]]+)\]""")

    fun cedict(input: InputStream, add: (entry: DictionaryEntry, forms: List<String>) -> Unit): Read {
        var declared: Int? = null
        var read = 0
        input.bufferedReader().forEachLine { raw ->
            val line = raw.removePrefix("\uFEFF")
            if (line.startsWith("#")) {
                cedictCount.find(line)?.let { declared = it.groupValues[1].toIntOrNull() }
                return@forEachLine
            }
            val (traditional, simplified, pinyin, text) = cedictLine.find(line)?.destructured ?: return@forEachLine
            read++
            val meanings = text.split('/').map { it.trim() }
                // Words to count it with, and how it is spoken in Taiwan
                .filterNot { it.isEmpty() || it.startsWith("CL:") || it.startsWith("Taiwan pr.") }
                .map { meaning -> Meaning(reference.replace(meaning) { "${it.groupValues[2]} (${Pinyin.marked(it.groupValues[3])})" }) }
            if (meanings.isEmpty()) return@forEachLine
            add(DictionaryEntry(simplified, meanings, Pinyin.marked(pinyin), traditional.takeIf { it != simplified }), emptyList())
        }
        return Read(declared, read)
    }

    // WikDict, in the XML of the Text Encoding Initiative that FreeDict uses

    private val extent = Regex("""(\d+)\s+headwords""")
    /** Parts of words, written without the hyphen that would tell */
    private val parts = setOf("suffix", "prefix", "affix", "interfix", "infix")

    fun tei(input: InputStream, add: (entry: DictionaryEntry, forms: List<String>) -> Unit): Read {
        val factory = XMLInputFactory.newInstance()
        // Nothing outside the file is ever read
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false)
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false)
        factory.setProperty(XMLInputFactory.IS_COALESCING, true)
        val xml = factory.createXMLStreamReader(input)
        var declared: Int? = null
        var read = 0
        try {
            while (xml.hasNext()) {
                if (xml.next() != XMLStreamConstants.START_ELEMENT) continue
                when (xml.localName) {
                    "extent" -> declared = extent.find(xml.elementText)?.groupValues?.get(1)?.toIntOrNull()
                    "entry" -> {
                        read++
                        entry(xml)?.let { (entry, forms) -> add(entry, forms) }
                    }
                }
            }
        } finally {
            xml.close()
        }
        return Read(declared, read)
    }

    private fun entry(xml: XMLStreamReader): Pair<DictionaryEntry, List<String>>? {
        var word: String? = null
        val forms = ArrayList<String>()
        var reading: String? = null
        var kind: String? = null
        var gender: String? = null
        val meanings = ArrayList<Meaning>()
        val quotes = ArrayList<String>()
        val notes = ArrayList<String>()
        var senses = 0
        while (true) {
            when (xml.next()) {
                XMLStreamConstants.START_ELEMENT -> when (xml.localName) {
                    // The first one is the word, those after it are its other forms
                    "orth" -> text(xml)?.let { if (word == null) word = it else forms += it }
                    "pron" -> text(xml)?.let { if (reading == null) reading = it }
                    "pos" -> kind = text(xml)
                    "gen" -> gender = text(xml)
                    "sense" -> senses++
                    "quote" -> text(xml)?.let { quotes += it }
                    "def" -> text(xml)?.let { notes += it }
                }
                XMLStreamConstants.END_ELEMENT -> when (xml.localName) {
                    // Senses that are translated the same are inside of one
                    "sense" -> if (--senses == 0) {
                        if (quotes.isNotEmpty()) meanings += Meaning(quotes.distinct().joinToString(", "), notes.firstOrNull())
                        quotes.clear()
                        notes.clear()
                    }
                    "entry" -> break
                }
            }
        }
        val name = word ?: return null
        if (meanings.isEmpty() || kind in parts) return null
        return DictionaryEntry(name, meanings, reading, kind = kind, gender = gender) to forms
    }

    private fun text(xml: XMLStreamReader): String? = xml.elementText.trim().takeIf { it.isNotEmpty() }
}
