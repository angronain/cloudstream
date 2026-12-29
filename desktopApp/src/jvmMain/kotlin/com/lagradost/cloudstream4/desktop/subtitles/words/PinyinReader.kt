package com.lagradost.cloudstream4.desktop.subtitles.words

import com.lagradost.cloudstream4.desktop.player.text.Reading
import java.text.Normalizer

/**
 * Writes the pinyin of a Chinese line, word by word as books for learners do: yínháng, Zhōngguó, nǎr. The tones are those of
 * the dictionary, 不 and 一 stay bù and yī before every word. What is not Chinese has no reading. Asks the dictionary for
 * files, so not for the UI thread.
 */
class PinyinReader(private val isWord: (String) -> Boolean, private val find: (String) -> List<DictionaryEntry>) {
    /** [simple] is the word in simplified characters, for the rules */
    private class Part(val start: Int, val end: Int, val simple: String, val entries: List<DictionaryEntry>)

    fun read(line: String): List<Reading> {
        val parts = WordText.words(line, null, true) { _, word -> isWord(word) }.map { (span) -> part(line, span.start, span.end) }
        val simple = StringBuilder(line)
        parts.forEach { if (it.simple.length == it.end - it.start) simple.replace(it.start, it.end, it.simple) }
        val split = parts.flatMap { part ->
            if (part.simple == "得了" && PinyinChoices.isAbility(simple.substring(0, part.start))) listOf(part(line, part.start, part.start + 1), part(line, part.start + 1, part.end)) else listOf(part)
        }
        val found = ArrayList<Reading>()
        split.forEachIndexed { i, part ->
            val left = simple.substring(0, part.start)
            val before = found.lastOrNull()?.takeIf { it.end == part.start }
            if (part.simple == "儿" && before != null && !PinyinChoices.isChild(left)) {
                // Not a syllable of its own, 事儿 is shìr
                found[found.lastIndex] = Reading(before.start, part.end, before.text.removeSuffix("r") + "r")
                return@forEachIndexed
            }
            val next = split.getOrNull(i + 1)?.takeIf { it.start == part.end }
            val isName = part.end - part.start == 1 && PinyinChoices.isTitle(next?.simple)
            val reading = PinyinChoices.choose(part.simple, part.entries, left, simple.substring(part.end), isName) ?: return@forEachIndexed
            found += Reading(part.start, part.end, joined(reading, part.end - part.start))
        }
        return found
    }

    private fun part(line: String, start: Int, end: Int): Part {
        val written = line.substring(start, end)
        val entries = find(written)
        return Part(start, end, (entries.firstOrNull { it.word == written } ?: entries.firstOrNull())?.word ?: written, entries)
    }

    /**
     * The syllables of one word together, "xī'ān" with the sign that keeps them apart. A part of a name that has a capital
     * starts a new word, and sayings and other long words stay apart to be readable. [characters] is how long the word is,
     * a reading with another number of parts is written in words already.
     */
    private fun joined(reading: String, characters: Int): String {
        val parts = reading.trim().split(' ').filter { it.isNotEmpty() }
        if (parts.size != characters) return parts.joinToString(" ")
        return buildString {
            parts.forEachIndexed { i, part ->
                when {
                    i == 0 || part == "r" -> Unit
                    parts.size > LONGEST_TOGETHER || part[0].isUpperCase() -> append(' ')
                    Normalizer.normalize(part, Normalizer.Form.NFD)[0] in "aeo" -> append('\'')
                }
                append(part)
            }
        }
    }

    private companion object {
        const val LONGEST_TOGETHER = 3
    }
}

/** The pinyin of the lines of subtitles, worked out once for each of them */
class PinyinLines(private val store: DictionaryStore) {
    private var dictionaries = emptyList<String>()
    private val lines = object : LinkedHashMap<String, List<Reading>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<String, List<Reading>>) = size > 1_000
    }

    /** Reads files. One line at a time, two asking for the same one get the same */
    @Synchronized
    fun of(line: String): List<Reading> {
        // The one in English says more on what is rare, whatever the app's language is
        val sources = store.of(WordLanguage.Chinese, "en").map { it.id }
        if (sources != dictionaries) {
            dictionaries = sources
            lines.clear()
        }
        lines[line]?.let { return it }
        val files = sources.mapNotNull(store::words)
        if (files.isEmpty()) return emptyList()
        val reader = PinyinReader({ word -> files.any { it.has(word) } }) { word -> files.firstNotNullOfOrNull { file -> file.find(word).ifEmpty { null } }.orEmpty() }
        return reader.read(line).also { lines[line] = it }
    }

    companion object {
        /** If [texts] are Chinese as a whole, and not only a name or a sign in them */
        fun isFor(texts: Sequence<String>): Boolean {
            val some = texts.take(400).toList()
            return some.count { line -> line.any(WordText::isHan) } * 3 >= some.size && WordText.isChinese(some.asSequence())
        }
    }
}

/** Of the app's dictionaries */
val pinyinLines: PinyinLines by lazy { PinyinLines(wordDictionaries) }
