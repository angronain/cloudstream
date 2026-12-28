package com.lagradost.cloudstream4.desktop.player.translate

import java.lang.Character.UnicodeScript
import java.text.BreakIterator
import java.util.Locale
import kotlin.math.pow

/** Cuts a translation back into the subtitles its sentence was in, and long lines in two */
internal object SentenceSplit {
    private const val OPENING = "([{«‹“‘「『（【〈《¿¡"
    private const val CLOSING = ")]}»›”’」』）】〉》!?;:.,…%！？；：。，、～ー"
    private const val STOPS = ".!?…。！？"
    private const val PAUSES = ",;:，、；："

    /** Wider lines are hard to read at a glance, in letters */
    private const val LINE_WEIGHT = 46.0

    /**
     * [text] in as many pieces as there are [shares], each about as long as its share. Null when it has too few words
     * for that, a short answer is better shown as a whole all the time.
     */
    fun split(text: String, shares: List<Double>, language: Locale): List<String>? {
        val count = shares.size
        if (count <= 1) return listOf(text)
        val breaks = breaks(text, language)
        if (breaks.size < count - 1) return null
        val total = text.weight()
        // Pieces of a letter or two flash by without saying anything
        if (total < count * 5) return null
        val sum = shares.sum().takeIf { it > 0 } ?: return null
        val weights = DoubleArray(text.length + 1)
        for (i in text.indices) weights[i + 1] = weights[i] + text.substring(i, i + 1).weight()
        var share = 0.0
        val wanted = shares.dropLast(1).map { share += it; share / sum * total }
        val scale = total / count

        // The best way to have the n-th cut at each break, from the best ways for the cuts before it
        var costs = DoubleArray(breaks.size) { cost(text, breaks[it], weights[breaks[it]], wanted[0], scale) }
        val before = Array(count - 1) { IntArray(breaks.size) { -1 } }
        for (n in 1 until count - 1) {
            val next = DoubleArray(breaks.size) { Double.MAX_VALUE }
            var best = -1
            for (i in breaks.indices) {
                if (best >= 0) {
                    next[i] = costs[best] + cost(text, breaks[i], weights[breaks[i]], wanted[n], scale)
                    before[n][i] = best
                }
                if (costs[i] < Double.MAX_VALUE && (best < 0 || costs[i] < costs[best])) best = i
            }
            costs = next
        }
        var at = costs.indices.minBy { costs[it] }
        if (costs[at] == Double.MAX_VALUE) return null
        val cuts = IntArray(count - 1)
        for (n in count - 2 downTo 0) {
            cuts[n] = breaks[at]
            at = before[n][at]
        }
        val pieces = (listOf(0) + cuts.toList() + text.length).zipWithNext { a, b -> text.substring(a, b).trim() }
        return pieces.takeIf { all -> all.none { it.isEmpty() } }
    }

    /** How bad a cut is: how far from where it should be, less at the end of a sentence or after a comma */
    private fun cost(text: String, at: Int, weight: Double, wanted: Double, scale: Double): Double {
        val before = text.substring(0, at).trimEnd().lastOrNull { it !in "\"'”’»」』）)" } ?: ' '
        val bonus = when {
            before in STOPS -> 0.30
            before in PAUSES -> 0.12
            else -> 0.0
        }
        return ((weight - wanted) / scale).pow(2) - bonus + if (insideWord(text, at)) 0.25 else 0.0
    }

    /** Japanese has no spaces, but a word seldom starts in hiragana or goes on in another script */
    private fun insideWord(text: String, at: Int): Boolean {
        val a = text[at - 1]
        val b = text[at]
        if (!a.isDense() || !b.isDense() || !a.isLetter() || !b.isLetter()) return false
        val (from, to) = UnicodeScript.of(a.code) to UnicodeScript.of(b.code)
        return when (to) {
            UnicodeScript.HIRAGANA -> true
            UnicodeScript.KATAKANA -> from == UnicodeScript.KATAKANA || b == 'ー'
            // Two characters are often one word, also in Chinese, but there most cuts are between two
            else -> false
        }
    }

    /** Where [text] may be cut, by the rules for lines of its language */
    private fun breaks(text: String, language: Locale): List<Int> {
        val lines = BreakIterator.getLineInstance(language).apply { setText(text) }
        return generateSequence { lines.next().takeIf { it != BreakIterator.DONE } }.filter { it in 1 until text.length && isAllowed(text, it) }.toList()
    }

    private fun isAllowed(text: String, at: Int): Boolean {
        val before = text.substring(0, at).trimEnd().lastOrNull() ?: return false
        val after = text[at]
        return when {
            // French has a space before these, and inside its quotation marks
            after in CLOSING || before in OPENING -> false
            // 3 000 is one number, and 10 % too
            before.isDigit() && after.isDigit() -> false
            // A dash that opens what someone says
            before in "-\u2013\u2014" && text.substring(0, at).trim().length <= 1 -> false
            else -> true
        }
    }

    /** [text] on two lines of about the same length when it is too long for one, three when it is far too long */
    fun wrap(text: String, language: Locale): String {
        val count = kotlin.math.ceil(text.weight() / LINE_WEIGHT).toInt().coerceIn(1, 3)
        return split(text, List(count) { 1.0 }, language)?.joinToString("\n") ?: text
    }
}
