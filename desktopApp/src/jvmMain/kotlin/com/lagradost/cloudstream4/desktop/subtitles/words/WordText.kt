package com.lagradost.cloudstream4.desktop.subtitles.words

import java.text.Normalizer

/** Where a word is in its line, [end] is after its last character */
data class WordSpan(val start: Int, val end: Int) {
    operator fun contains(at: Int) = at in start until end
    fun of(line: String): String = line.substring(start, end)
}

/** The languages words can be looked up in */
enum class WordLanguage(val code: String) {
    Chinese("zh"), English("en"), French("fr");

    companion object {
        fun of(code: String) = entries.firstOrNull { it.code == code }
    }
}

/**
 * Finds the words of a subtitle line. What is in a dictionary is asked with a function, so nothing here reads files.
 */
object WordText {
    /** How words are kept in a dictionary: small letters, one kind of apostrophe, accents as one character */
    fun key(word: String): String {
        val plain = if (word.all { it.code < 128 }) word else Normalizer.normalize(word, Normalizer.Form.NFC).replace('\u2019', '\'').replace('\u02BC', '\'').replace('\u2011', '-')
        return plain.lowercase()
    }

    fun isHan(char: Char): Boolean = Character.isIdeographic(char.code) || char == '\u3005' || char == '\u3007'

    /** A character of [text], also one that takes two places. Rare Chinese characters do. */
    private fun isHanAt(text: String, at: Int): Boolean =
        Character.isIdeographic(text.codePointAt(at)) || isHan(text[at]) || at > 0 && text[at].isLowSurrogate() && Character.isIdeographic(text.codePointAt(at - 1))

    private fun isLetter(char: Char) = char.isLetter() && !isHan(char) || Character.getType(char) == Character.NON_SPACING_MARK.toInt()
    private fun isApostrophe(char: Char) = char == '\'' || char == '\u2019' || char == '\u02BC'
    private fun isHyphen(char: Char) = char == '-' || char == '\u2010' || char == '\u2011'

    /**
     * The words of [line] in reading order. [latin] is the language of what is not written in Chinese characters, null
     * when it is not one there is a dictionary for. Many files for Chinese viewers have both in one line.
     */
    fun words(line: String, latin: WordLanguage?, chinese: Boolean, isWord: (WordLanguage, String) -> Boolean): List<Pair<WordSpan, WordLanguage>> {
        val found = ArrayList<Pair<WordSpan, WordLanguage>>()
        var at = 0
        while (at < line.length) {
            var end = at
            if (isHanAt(line, at)) {
                while (end < line.length && isHanAt(line, end)) end++
                if (chinese) chinese(line, at, end) { isWord(WordLanguage.Chinese, it) }.mapTo(found) { it to WordLanguage.Chinese }
            } else if (isLetter(line[at])) {
                while (end < line.length && (isLetter(line[end]) || end + 1 < line.length && isLetter(line[end + 1]) && (isApostrophe(line[end]) || isHyphen(line[end])))) end++
                if (latin != null) latin(line, at, end, latin) { isWord(latin, it) }.mapTo(found) { it to latin }
            } else end++
            at = end
        }
        return found
    }

    /** Longer than any word and most sayings, a comma ends them here */
    const val MAX_CHINESE = 12

    private fun next(line: String, at: Int) = at + Character.charCount(line.codePointAt(at))

    /** Characters that are often a word of their own */
    private const val SMALL = "的了是我你您他她它们們在就都也还還很这這那谁誰没沒吗嗎吧呢啊呀嘛啦个個人来來去要会會能想说說看好到和跟给給让讓把被对對从從向为為用做走吃喝买買听聽问問找叫打又太真最更只才快再先不有得着著过過地一二两兩三四五六七八九十几幾"
    private const val WORD = 20
    private const val SMALL_ALONE = 19
    private const val OTHER_ALONE = 22

    /**
     * As few words of the dictionary as possible, and rather without a rare character left over: 从|小学 and not 从小|学. If
     * that is the same the longer word goes first. A character the dictionary does not have stands alone.
     */
    internal fun chinese(line: String, start: Int, end: Int, isWord: (String) -> Boolean): List<WordSpan> {
        // What the rest of the line costs from each place on, and where the word there ends. None starts inside a character of two halves.
        val costs = IntArray(end - start + 1) { if (it == end - start) 0 else Int.MAX_VALUE }
        val stops = IntArray(end - start)
        for (at in end - 1 downTo start) {
            if (at > start && line[at].isLowSurrogate() && line[at - 1].isHighSurrogate()) continue
            val one = minOf(next(line, at), end)
            for (stop in minOf(end, at + MAX_CHINESE) downTo one) {
                if (costs[stop - start] == Int.MAX_VALUE || stop > one && !isWord(line.substring(at, stop))) continue
                val cost = costs[stop - start] + if (stop > one) WORD else if (line[at] in SMALL) SMALL_ALONE else OTHER_ALONE
                if (cost < costs[at - start]) {
                    costs[at - start] = cost
                    stops[at - start] = stop
                }
            }
        }
        return generateSequence(start) { stops[it - start] }.takeWhile { it < end }.map { WordSpan(it, stops[it - start]) }.toList()
    }

    private val elided = setOf("l", "d", "j", "m", "t", "s", "c", "n", "qu", "jusqu", "lorsqu", "puisqu", "quoiqu", "quelqu", "presqu")

    /** One written word, taken apart where the dictionary does not have it as a whole: "l'homme", "dit-il", "twenty-two" */
    internal fun latin(line: String, start: Int, end: Int, language: WordLanguage, isWord: (String) -> Boolean): List<WordSpan> {
        val whole = WordSpan(start, end)
        val text = line.substring(start, end)
        val apostrophe = text.indexOfFirst(::isApostrophe)
        val hyphen = text.indexOfFirst(::isHyphen)
        if (apostrophe < 0 && hyphen < 0 || isWord(key(text))) return listOf(whole)
        // The first word may end at either of them, "aujourd'hui-même"
        if (hyphen >= 0) {
            val last = text.indexOfLast(::isHyphen)
            // As much of it as is a word: "peut-être-là"
            if (last != hyphen && isWord(key(text.take(last)))) return listOf(WordSpan(start, start + last)) + latin(line, start + last + 1, end, language, isWord)
            val rest = latin(line, start + hyphen + 1, end, language, isWord)
            val first = latin(line, start, start + hyphen, language, isWord)
            // The t of "va-t-il" is only there to be spoken
            return first + if (language == WordLanguage.French && key(rest.first().of(line)) == "t" && rest.size > 1) rest.drop(1) else rest
        }
        if (language == WordLanguage.French && key(text.take(apostrophe)) in elided && apostrophe + 1 < text.length) {
            return listOf(WordSpan(start, start + apostrophe + 1)) + latin(line, start + apostrophe + 1, end, language, isWord)
        }
        // "don't" and "he's" stay one word, their base form is looked up
        return listOf(whole)
    }

    /**
     * What else could be meant at [word]: the shorter and longer words of the dictionary that have it in them or are a part
     * of it, longest first. For English and French those are expressions like "pomme de terre".
     */
    fun choices(line: String, word: WordSpan, language: WordLanguage, words: List<WordSpan>, isWord: (String) -> Boolean): List<WordSpan> {
        val found = LinkedHashSet<WordSpan>()
        if (language == WordLanguage.Chinese) {
            var from = word.start
            while (from > 0 && word.end - from < MAX_CHINESE && isHanAt(line, from - 1)) from--
            var to = word.end
            while (to < line.length && to - word.start < MAX_CHINESE && isHanAt(line, to)) to++
            for (start in from until word.end) for (end in start + 1..to) {
                // Has something of the word in it. A character of two halves is never cut.
                if (end <= word.start || end - start > MAX_CHINESE || line[start].isLowSurrogate() || end < line.length && line[end].isLowSurrogate()) continue
                val span = WordSpan(start, end)
                val within = start >= word.start && end <= word.end
                val around = start <= word.start && end >= word.end
                if (span != word && (within || around) && isWord(span.of(line))) found += span
            }
        } else {
            val at = words.indexOf(word)
            if (at < 0) return listOf(word)
            for (first in maxOf(0, at - MAX_WORDS + 1)..at) for (last in at..minOf(words.lastIndex, first + MAX_WORDS - 1)) {
                val span = WordSpan(words[first].start, words[last].end)
                if (span != word && isWord(key(span.of(line)).replace(space, " "))) found += span
            }
        }
        return (found + word).sortedWith(compareByDescending<WordSpan> { it.end - it.start }.thenBy { it.start })
    }

    /** The words in an expression, at most */
    private const val MAX_WORDS = 5
    private val space = Regex("""\s+""")

    private val common = mapOf(
        "en" to "the and you that is it to of what in was this for my have not are with your don't i'm we he she they be do me",
        "fr" to "le la les et vous est je tu que qui pas un une des du ce il elle dans pour c'est j'ai on nous ne mais avec",
        // Not to take these for one of the two above, they share a few words with them
        "es" to "el los las que y es no un una por con para lo se te mi qué está como pero más su yo muy",
        "it" to "il che di non è un una per sono mi ti si ma cosa con lo ci questo ho hai della anche",
        "pt" to "o os que e é não um uma para com você eu isso do da em se mas está meu ele muito",
        "de" to "der die das und ich du ist nicht es sie wir ein eine zu mit was auf den ja war für dem",
        "nl" to "de het een en ik je is niet dat van wat we hij ze op te zijn voor met maar",
    ).mapValues { it.value.split(' ').toSet() }

    /** The language of what is written with letters in [lines], told by its most common words. Files often say a wrong one */
    fun latinLanguage(lines: Sequence<String>): WordLanguage? {
        val counts = HashMap<String, Int>()
        var total = 0
        for (line in lines) {
            for (word in line.split(notWord)) if (word.isNotEmpty() && word[0].isLetter() && !isHan(word[0])) {
                total++
                val key = key(word)
                common.forEach { (language, words) -> if (key in words) counts.merge(language, 1, Int::plus) }
            }
            if (total > 3_000) break
        }
        val best = counts.maxByOrNull { it.value } ?: return null
        val second = counts.filterKeys { it != best.key }.values.maxOrNull() ?: 0
        return WordLanguage.of(best.key).takeIf { best.value >= maxOf(1, total / 10) && best.value > second }
    }

    private val notWord = Regex("""[^\p{L}\p{M}'\u2019]+""")

    /** If [lines] are Chinese and not Japanese, which has the same characters */
    fun isChinese(lines: Sequence<String>): Boolean {
        var han = 0
        var kana = 0
        for (line in lines) {
            line.forEach { if (isHan(it)) han++ else if (it in '\u3041'..'\u30FA') kana++ }
            if (han + kana > 5_000) break
        }
        // A Japanese name now and then
        return han > 0 && kana * 20 < han
    }
}
