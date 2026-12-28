package com.lagradost.cloudstream4.desktop.ui

import java.nio.charset.Charset
import java.text.Normalizer
import kotlin.math.min

/** How well a text matches what was typed, better ones have a higher [ordinal] */
internal enum class QuickFit {
    /** Only with a typing mistake */
    Typo,
    /** The first letter of each word, in Chinese the first one of its pinyin */
    Initials,
    /** Another word for the same thing */
    OtherWord,
    WordStarts,
    WholeWords,
    /** The name starts with it */
    Start,
    Exact,
}

/** A text as it is compared: without case, accents and punctuation */
internal class QuickText(text: String) {
    private val parts = ArrayList<String>()
    /** Its words, those with punctuation in them also in one piece: spider, man and spiderman */
    val words: List<String>
    /** Everything in one piece, and the same without the article it starts with */
    private val key: String
    private val bareKey: String
    /** One letter per word or Chinese character, '?' where it is not known */
    val initials: String
    private val hanCount: Int

    init {
        val plain = simplify(text)
        val joined = ArrayList<String>()
        for (chunk in plain.split(' ', '\t', '\n', '\u00a0', '\u3000')) {
            val before = parts.size
            splitInto(chunk, parts)
            val pieces = parts.subList(before, parts.size)
            if (pieces.size > 1 && pieces.none { isCjk(it[0]) }) joined += pieces.joinToString("")
        }
        words = if (joined.isEmpty()) parts else parts + joined
        key = parts.joinToString("")
        bareKey = if (parts.size > 1 && parts[0] in ARTICLES) key.substring(parts[0].length) else key
        var han = 0
        initials = buildString {
            for (word in parts) if (isCjk(word[0])) word.forEach { c ->
                if (isHan(c)) han++
                append(if (isHan(c)) PinyinInitials.of(c) ?: '?' else c)
            } else if (word[0].isDigit()) append(word) else append(word[0])
        }
        hanCount = han
    }

    private val isOneLatinWord = parts.size == 1 && parts[0].all { it in 'a'..'z' || it in '0'..'9' }

    /** How well [this], a name, matches [typed]. [others] are more words it is found by. Null if it does not */
    fun fit(typed: QuickText, others: QuickText? = null): QuickFit? {
        if (typed.key.isEmpty()) return null
        if (key == typed.key || bareKey == typed.key) return QuickFit.Exact
        if (key.startsWith(typed.key) || bareKey.startsWith(typed.key)) return QuickFit.Start
        var fit = QuickFit.WholeWords
        for (word in typed.parts) {
            val best = best(word) ?: others?.best(word)?.takeIf { it >= QuickFit.WordStarts }?.let { QuickFit.OtherWord }
                ?: return QuickFit.Initials.takeIf { hasInitials(typed) }
            if (best < fit) fit = best
        }
        return if (fit == QuickFit.Typo && hasInitials(typed)) QuickFit.Initials else fit
    }

    private fun best(typed: String): QuickFit? {
        var best: QuickFit? = null
        for (word in words) {
            if (word == typed) return QuickFit.WholeWords
            // Chinese and Japanese have no spaces, a word can start at each character
            if (if (isCjk(typed[0])) typed in word else word.startsWith(typed)) best = QuickFit.WordStarts
        }
        if (best != null) return best
        val mistakes = mistakesIn(typed)
        return if (mistakes > 0 && words.any { startsAlmost(it, typed, mistakes) }) QuickFit.Typo else null
    }

    private fun hasInitials(typed: QuickText): Boolean {
        if (!typed.isOneLatinWord) return false
        val letters = typed.parts[0]
        // Two letters are the start of too many names made of words
        if (letters.length > initials.length || letters.length < if (hanCount >= 2) 2 else 3) return false
        var known = 0
        for (i in letters.indices) if (initials[i] == letters[i]) known++ else if (initials[i] != '?') return false
        return known >= 2
    }

    companion object {
        private val ARTICLES = setOf("the", "a", "an", "le", "la", "les", "l", "un", "une")
        private val MARKS = Regex("""\p{M}+""")

        private fun simplify(text: String): String {
            val lower = text.lowercase()
            if (lower.all { it.code < 0x80 }) return lower
            // Letters that are not a plain one with a mark on it
            val letters = if (lower.none { it in "œæßøłđı" }) lower else lower.replace("œ", "oe").replace("æ", "ae").replace("ß", "ss")
                .replace('ø', 'o').replace('ł', 'l').replace('đ', 'd').replace('ı', 'i')
            return Normalizer.normalize(letters, Normalizer.Form.NFKD).replace(MARKS, "")
        }

        /** The runs of letters and digits of [chunk], also apart where Chinese or Japanese meets something else */
        private fun splitInto(chunk: String, words: MutableList<String>) {
            var start = -1
            for (i in 0..chunk.length) {
                val c = if (i < chunk.length) chunk[i] else ' '
                val inWord = c.isLetterOrDigit() || c.isSurrogate()
                if (start >= 0 && (!inWord || isCjk(c) != isCjk(chunk[start]))) {
                    words += chunk.substring(start, i)
                    start = -1
                }
                if (inWord && start < 0) start = i
            }
        }

        private fun isHan(c: Char) = c in '\u3400'..'\u9fff'
        private fun isCjk(c: Char) = c in '\u3040'..'\u30ff' || isHan(c)

        /** How many typing mistakes are forgiven. A wrong digit is another part or year, and short words are all alike */
        private fun mistakesIn(typed: String): Int = when {
            typed.length < 5 || typed.any { it.isDigit() || isCjk(it) } -> 0
            typed.length < 9 -> 1
            else -> 2
        }

        /**
         * If [word] starts with [typed] but for [mistakes] letters that are wrong, missing, too many or swapped with the
         * next one.
         */
        internal fun startsAlmost(word: String, typed: String, mistakes: Int): Boolean {
            if (word.length < typed.length - mistakes) return false
            val width = min(word.length, typed.length + mistakes)
            var beforeLast = IntArray(width + 1)
            var last = IntArray(width + 1) { it }
            var row = IntArray(width + 1)
            for (i in 1..typed.length) {
                row[0] = i
                var least = i
                for (j in 1..width) {
                    val same = typed[i - 1] == word[j - 1]
                    var cost = min(min(row[j - 1], last[j]) + 1, last[j - 1] + if (same) 0 else 1)
                    if (i > 1 && j > 1 && typed[i - 1] == word[j - 2] && typed[i - 2] == word[j - 1]) cost = min(cost, beforeLast[j - 2] + 1)
                    row[j] = cost
                    if (cost < least) least = cost
                }
                if (least > mistakes) return false
                val spare = beforeLast
                beforeLast = last
                last = row
                row = spare
            }
            return last.any { it <= mistakes }
        }
    }
}

/**
 * The first letter of a Chinese character's pinyin. GB 2312 sorts its 3755 common characters by it, so where each letter
 * starts is all there is to know. Rarer characters are not known, and one read in several ways has only its usual one.
 */
internal object PinyinInitials {
    private const val LETTERS = "abcdefghjklmnopqrstwxyz"
    private val starts = intArrayOf(
        0xB0A1, 0xB0C5, 0xB2C1, 0xB4EE, 0xB6EA, 0xB7A2, 0xB8C1, 0xB9FE, 0xBBF7, 0xBFA6, 0xC0AC, 0xC2E8,
        0xC4C3, 0xC5B6, 0xC5BE, 0xC6DA, 0xC8BB, 0xC8F6, 0xCBFA, 0xCDDA, 0xCEF4, 0xD1B9, 0xD4D1,
    )
    private const val END = 0xD7F9

    private val letters: Map<Char, Char> by lazy {
        runCatching {
            val charset = Charset.forName("GB2312")
            buildMap {
                for (code in starts.first()..END) {
                    if (code and 0xFF !in 0xA1..0xFE) continue
                    val char = String(byteArrayOf((code shr 8).toByte(), code.toByte()), charset).singleOrNull() ?: continue
                    put(char, LETTERS[starts.indexOfLast { it <= code }])
                }
            }
        }.getOrDefault(emptyMap())
    }

    fun of(char: Char): Char? = letters[char]
}
