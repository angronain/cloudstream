package com.lagradost.cloudstream4.desktop.subtitles.words

/** What a dictionary says about a word */
class WordMeaning(val source: DictionarySource, val entries: List<DictionaryEntry>)

/** A word that can be clicked, in a line of a subtitle */
data class LineWord(val span: WordSpan, val language: WordLanguage)

/** Finds words in the dictionaries on this computer. Reads files, so not for the UI thread */
class WordLookup(
    private val store: DictionaryStore,
    /** The language to explain in when there is a choice */
    private val preferred: () -> String,
) {
    /** The languages that something is installed for */
    fun languages(installed: Set<String> = store.installed.value): Set<WordLanguage> =
        WordLanguage.entries.filterTo(HashSet()) { language -> store.of(language, "").any { it.id in installed } }

    private fun files(language: WordLanguage) = store.of(language, preferred()).mapNotNull { source -> store.words(source.id)?.let { source to it } }

    private fun isWord(language: WordLanguage, word: String): Boolean = files(language).any { it.second.has(WordText.key(word)) }

    /** The words of [line] that can be looked up. [latin] is the language of what is written with letters */
    fun words(line: String, latin: WordLanguage?): List<LineWord> {
        val languages = languages()
        return WordText.words(line, latin?.takeIf { it in languages }, WordLanguage.Chinese in languages, ::isWord).map { LineWord(it.first, it.second) }
    }

    /** Shorter and longer words there, with [word] itself */
    fun choices(line: String, word: LineWord, words: List<LineWord>): List<WordSpan> =
        WordText.choices(line, word.span, word.language, words.filter { it.language == word.language }.map { it.span }) { isWord(word.language, it) }

    /** From the first dictionary that has it or a word it is a form of, null when none does */
    fun find(word: String, language: WordLanguage): WordMeaning? = files(language).firstNotNullOfOrNull { (source, file) ->
        entries(word, language, file).takeIf { it.isNotEmpty() }?.let { WordMeaning(source, it) }
    }

    private fun entries(word: String, language: WordLanguage, file: WordFile): List<DictionaryEntry> {
        // "« l' »" and "'Tis" are written with a sign of their own
        val key = WordText.key(word)
        val bases = BaseForms.of(word, language)
        val found = LinkedHashSet<DictionaryEntry>()
        bases.sure.forEach { found += file.find(it) }
        val before = found.size
        // A name is written like another word more often than it is meant: 王, 高
        found += file.find(key).sortedBy { it.isName }
        found += file.find(key, forms = true)
        // By rule only what the dictionary does not say itself, and next to another word just the most likely one
        val byRule = bases.likely.asSequence().map(file::find).filter { it.isNotEmpty() }
        if (found.isEmpty()) byRule.firstOrNull()?.let { found += it } else if (before == 0 && found.none { WordText.key(it.word) != key }) byRule.firstOrNull()?.let { found += it }
        return found.take(MAX_ENTRIES)
    }

    private val DictionaryEntry.isName get() = kind == "pn" || kind == null && reading?.firstOrNull()?.isUpperCase() == true

    private companion object {
        const val MAX_ENTRIES = 5
    }
}
