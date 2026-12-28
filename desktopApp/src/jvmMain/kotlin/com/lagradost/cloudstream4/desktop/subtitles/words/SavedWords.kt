package com.lagradost.cloudstream4.desktop.subtitles.words

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonInclude
import com.lagradost.cloudstream4.desktop.data.LoggedTitle

/** A word someone wants to remember, with the line they met it in */
@JsonInclude(JsonInclude.Include.NON_NULL)
data class SavedWord(
    val word: String,
    /** [WordLanguage.code] of the word, and of its meanings */
    val language: String,
    val meaningLanguage: String,
    val meanings: List<String> = emptyList(),
    val reading: String? = null,
    val traditional: String? = null,
    /** The line, and the word as it is in there */
    val line: String = "",
    val inLine: String = "",
    val title: LoggedTitle? = null,
    /** "S1 E3", null for a movie */
    val episode: String? = null,
    val savedAt: Long = 0,
    /** How often in a row it was known, see [Leitner] */
    val box: Int = 0,
    /** The day it is asked again, counted from 1970 */
    val due: Long = 0,
    /** When it was saved or asked last, the newer one wins when computers sync */
    val updatedAt: Long = savedAt,
) {
    @get:JsonIgnore
    val key: String get() = SavedWords.key(language, word)
}

/**
 * When a word is asked again, by the system of Sebastian Leitner: a known word goes one box further and waits twice as long
 * there, a forgotten one goes back to the first box.
 */
object Leitner {
    /** Days until it is asked again, by box */
    val DAYS = listOf(0, 1, 2, 4, 8, 16, 32, 64, 128)

    fun answered(word: SavedWord, knewIt: Boolean, today: Long, now: Long): SavedWord {
        val box = if (knewIt) (word.box + 1).coerceIn(1, DAYS.lastIndex) else 0
        return word.copy(box = box, due = today + DAYS[box], updatedAt = maxOf(now, word.updatedAt + 1))
    }

    /** What to ask today, what waited longest first */
    fun due(words: Collection<SavedWord>, today: Long): List<SavedWord> = words.filter { it.due <= today }.sortedWith(compareBy({ it.due }, { it.savedAt }))
}

/** The words of a profile, by [SavedWord.key] */
object SavedWords {
    /** A lifetime of them. The ones known best go first */
    const val MAX = 5_000

    fun key(language: String, word: String) = "$language:${WordText.key(word)}"

    /** When a word was deleted is kept with the other changes of a profile under this */
    fun changeKey(key: String) = "word:$key"

    fun add(words: Map<String, SavedWord>, word: SavedWord): Map<String, SavedWord> = trimmed(words + (word.key to word))

    private fun trimmed(words: Map<String, SavedWord>): Map<String, SavedWord> =
        if (words.size <= MAX) words else words.values.sortedWith(compareBy({ it.box }, { -it.savedAt })).take(MAX).associateBy { it.key }

    /** Both together: for each word the newer side wins, also when that deleted it. [removedAt] is the later of both */
    fun merge(mine: Map<String, SavedWord>, theirs: Map<String, SavedWord>, removedAt: (String) -> Long): Map<String, SavedWord> {
        val merged = LinkedHashMap<String, SavedWord>()
        (theirs.values + mine.values).forEach { word ->
            val before = merged[word.key]
            if (word.updatedAt > removedAt(changeKey(word.key)) && (before == null || word.updatedAt >= before.updatedAt)) merged[word.key] = word
        }
        return trimmed(merged).let { if (it == mine) mine else it }
    }

    /** Text that Anki reads: the first lines tell it how, then word, reading, meaning, line and title */
    fun csv(words: Collection<SavedWord>, showsTitle: (SavedWord) -> Boolean): String = buildString {
        append("#separator:Comma\n#html:false\n#tags column:6\n#columns:Word,Reading,Meaning,Line,Title,Tags\n")
        words.sortedBy { it.savedAt }.forEach { word ->
            val open = showsTitle(word)
            val written = if (word.traditional != null) "${word.word} (${word.traditional})" else word.word
            val title = listOfNotNull(word.title?.name, word.episode).joinToString(" ")
            listOf(written, word.reading.orEmpty(), word.meanings.joinToString("; "), if (open) word.line else "", if (open) title else "", "cloudstream ${word.language}")
                .joinTo(this, ",") { "\"" + it.replace("\"", "\"\"") + "\"" }
            append('\n')
        }
    }

    /** The words with [query] in them or in what they mean, newest first. Pinyin can be typed without its marks */
    fun search(words: Collection<SavedWord>, query: String): List<SavedWord> {
        val wanted = plain(query.trim())
        return words.filter { word ->
            wanted.isEmpty() || (listOfNotNull(word.word, word.traditional, word.reading, word.reading?.replace(" ", "")) + word.meanings).any { wanted in plain(it) }
        }.sortedByDescending { it.savedAt }
    }

    private val marks = Regex("""\p{M}+""")
    private fun plain(text: String) = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFD).replace(marks, "").lowercase()
}
