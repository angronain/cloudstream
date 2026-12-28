package com.lagradost.cloudstream4.desktop.player.translate

/** What the model is asked for, and what of its answer can be used */
internal data class TranslationRequest(val prompt: String, val grammar: String, val maxTokens: Int)

/**
 * Tried on dialogue in five languages before: whole sentences, a number in front of each, eight at a time with the four
 * before them, and a grammar that leaves the model no way to skip or merge one. Without these it did both.
 */
internal object TranslationPrompt {
    const val SENTENCES = 8
    const val CONTEXT = 4
    /** Part of the names of kept translations, to be raised with every change that translates differently */
    const val VERSION = 1

    /** A bar ends the number, and a line break the sentence */
    private fun clean(text: String) = text.replace('|', '/').replace(Regex("\\s+"), " ").trim()

    fun of(sentences: List<String>, before: List<String>, target: TargetLanguage): TranslationRequest {
        val text = sentences.withIndex().joinToString("\n") { (i, sentence) -> "${i + 1}| ${clean(sentence)}" }
        val context = if (before.isEmpty()) "" else " The lines just before were: ${before.joinToString(" ", transform = ::clean)}"
        val prompt = "[Background Information]\n" +
            "These are consecutive subtitles of a film. A sentence can go on in the next line.$context\n\n" +
            "Please translate the following text into ${target.inPrompt}, taking the provided background information into consideration. " +
            "Keep one line per line, each with its number and | in front. Only output the translation.\n\n[Source Text]\n$text"
        val grammar = "root ::= " + sentences.indices.joinToString(" \"\\n\" ") { "\"${it + 1}| \" line" } + "\nline ::= [^\\n|]+"
        // An answer that never ends is cut off here. A token is about half a character of Chinese or three letters.
        val tokens = sentences.sumOf { it.weight() } * 1.6 + sentences.size * 24
        return TranslationRequest(prompt, grammar, tokens.toInt().coerceIn(48, 1_500))
    }

    private val LINE = Regex("""(?m)^\s*(\d+)\s*[|｜]\s*(.+)$""")

    /** The answer to each of [count] sentences, null for one that is missing */
    fun parse(answer: String, count: Int): List<String?> {
        val found = LINE.findAll(answer).associate { it.groupValues[1].toIntOrNull() to it.groupValues[2].trim() }
        return List(count) { found[it + 1] }
    }
}

internal object TranslationCheck {
    enum class Problem { Empty, Copied, TooLong, TooShort, WrongScript, NotATranslation }

    private val PROMPT_WORDS = Regex("""\[(?:Source Text|Background Information|Translation)]|^(?:Translation|Traduction|译文|翻译)\s*[:：]""", RegexOption.IGNORE_CASE)

    private fun bare(text: String) = text.lowercase().filter { it.isLetterOrDigit() }

    /** Why [answer] cannot be shown for [source], null when it looks like a translation */
    fun problem(source: String, answer: String?, target: TargetLanguage): Problem? {
        if (answer.isNullOrBlank() || answer.none { it.isLetterOrDigit() } && source.any { it.isLetterOrDigit() }) return Problem.Empty
        if (PROMPT_WORDS.containsMatchIn(answer)) return Problem.NotATranslation
        val from = source.weight()
        val to = answer.weight()
        if (to > from * 3 + 40) return Problem.TooLong
        if (from > 60 && to < from * 0.2) return Problem.TooShort
        if (!target.isWritten(answer, source)) return Problem.WrongScript
        // "Anna?" and "OK, Marcel." are the same in many languages, a sentence is not
        val words = source.split(Regex("\\s+")).count { word -> word.any { it.isLetter() } }
        if (bare(source) == bare(answer) && (words > 3 || source.count { it.isDense() } > 4)) return Problem.Copied
        return null
    }
}
