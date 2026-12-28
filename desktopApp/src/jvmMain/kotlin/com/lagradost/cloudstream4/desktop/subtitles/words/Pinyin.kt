package com.lagradost.cloudstream4.desktop.subtitles.words

/** The pinyin of CC-CEDICT, "ni3 hao3", the way books write it: "nǐ hǎo" */
object Pinyin {
    private val syllable = Regex("""([A-Za-z\u00FC\u00DC:]+)([1-5])""")
    private val marks = mapOf(
        'a' to "āáǎà", 'e' to "ēéěè", 'i' to "īíǐì", 'o' to "ōóǒò", 'u' to "ūúǔù", 'ü' to "ǖǘǚǜ",
        'A' to "ĀÁǍÀ", 'E' to "ĒÉĚÈ", 'I' to "ĪÍǏÌ", 'O' to "ŌÓǑÒ", 'U' to "ŪÚǓÙ", 'Ü' to "ǕǗǙǛ",
    )

    fun marked(numbered: String): String = syllable.replace(numbered.replace("u:", "ü").replace("U:", "Ü")) { match ->
        val (letters, tone) = match.destructured
        mark(letters.replace('v', 'ü'), tone.toInt())
    }

    private fun mark(letters: String, tone: Int): String {
        // The neutral tone has no mark
        if (tone == 5) return letters
        val at = markedLetter(letters)
        // "m2" and "ng2" have no vowel to put it on
        if (at < 0) return letters + "\u0304\u0301\u030C\u0300"[tone - 1]
        return letters.replaceRange(at, at + 1, marks.getValue(letters[at])[tone - 1].toString())
    }

    /** a and e always have it, then the o of ou, else the last vowel */
    private fun markedLetter(letters: String): Int {
        val lower = letters.lowercase()
        lower.indexOfFirst { it == 'a' || it == 'e' }.let { if (it >= 0) return it }
        lower.indexOf("ou").let { if (it >= 0) return it }
        return lower.indexOfLast { it in "iouü" }
    }
}
