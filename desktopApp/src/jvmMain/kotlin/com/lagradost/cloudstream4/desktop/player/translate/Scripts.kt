package com.lagradost.cloudstream4.desktop.player.translate

import java.lang.Character.UnicodeScript

/** Written without spaces between words: Chinese and Japanese, but not Korean */
internal fun Char.isDense(): Boolean = when (UnicodeScript.of(code)) {
    UnicodeScript.HAN, UnicodeScript.HIRAGANA, UnicodeScript.KATAKANA -> true
    // Their punctuation, and letters as wide as a character
    else -> this in '\u3000'..'\u303F' || this in '\uFF00'..'\uFF60' || this == 'ー'
}

/** How much room a text takes and how much it says, a Chinese character counts for about two and a half letters */
internal fun CharSequence.weight(): Double = sumOf {
    when {
        it.isDense() || UnicodeScript.of(it.code) == UnicodeScript.HANGUL -> 2.5
        it.isWhitespace() -> 0.5
        else -> 1.0
    }
}

/** What the model has to know about a language: its name in a prompt, and how to tell that an answer is written in it */
internal enum class TargetLanguage(val code: String, val inPrompt: String, private vararg val scripts: UnicodeScript) {
    English("en", "English", UnicodeScript.LATIN),
    French("fr", "French", UnicodeScript.LATIN),
    Chinese("zh", "Simplified Chinese", UnicodeScript.HAN),
    Spanish("es", "Spanish", UnicodeScript.LATIN),
    German("de", "German", UnicodeScript.LATIN),
    Italian("it", "Italian", UnicodeScript.LATIN),
    Portuguese("pt", "Brazilian Portuguese", UnicodeScript.LATIN),
    Japanese("ja", "Japanese", UnicodeScript.HAN, UnicodeScript.HIRAGANA, UnicodeScript.KATAKANA),
    Korean("ko", "Korean", UnicodeScript.HANGUL),
    Arabic("ar", "Arabic", UnicodeScript.ARABIC),
    Russian("ru", "Russian", UnicodeScript.CYRILLIC),
    Dutch("nl", "Dutch", UnicodeScript.LATIN),
    Polish("pl", "Polish", UnicodeScript.LATIN),
    Turkish("tr", "Turkish", UnicodeScript.LATIN),
    Swedish("sv", "Swedish", UnicodeScript.LATIN),
    Hindi("hi", "Hindi", UnicodeScript.DEVANAGARI);

    val isDense: Boolean get() = this == Chinese || this == Japanese

    fun writes(char: Char): Boolean = UnicodeScript.of(char.code) in scripts

    /**
     * If [text] is written the way this language is. Names may stay as they are in another alphabet, so Latin letters
     * are let through where the source had some.
     */
    fun isWritten(text: String, source: String): Boolean {
        val letters = text.filter { it.isLetter() }
        if (letters.isEmpty()) return true
        val own = letters.count(::writes)
        if (UnicodeScript.LATIN in scripts) {
            // A word left in Chinese or Cyrillic is an answer that was not finished
            return own == letters.length || own >= letters.length * 0.9 && letters.none { it.isDense() || UnicodeScript.of(it.code) == UnicodeScript.HANGUL }
        }
        // Kana in a Chinese answer is Japanese that was copied
        if (this == Chinese && letters.any { UnicodeScript.of(it.code) == UnicodeScript.HIRAGANA }) return false
        val latin = letters.count { UnicodeScript.of(it.code) == UnicodeScript.LATIN }
        if (letters.length - own - latin > letters.length * 0.1) return false
        // "OK", or a name on its own
        if (own == 0) return text.trim().trimEnd('。', '？', '！', '.', '?', '!') == source.trim().trimEnd('.', '?', '!') && source.trim().count { it == ' ' } < 3
        // A character says as much as two and a half letters
        if (own * 2.5 >= latin) return true
        val known = source.lowercase()
        return own * 2.5 >= latin * 0.3 && LATIN_WORD.findAll(text).all { it.value.lowercase() in known }
    }

    companion object {
        private val LATIN_WORD = Regex("""\p{IsLatin}+""")

        /** For a code of the subtitle languages like "zh-cn", null for one the app does not translate to */
        fun of(code: String): TargetLanguage? = entries.firstOrNull { it.code == code.substringBefore('-').lowercase() }
    }
}
