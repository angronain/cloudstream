package com.lagradost.cloudstream4.desktop.player.text

import org.jetbrains.skia.BreakIterator
import org.jetbrains.skia.impl.use

/** Where a subtitle that is too wide goes on in the next line */
internal object LineBreaks {
    /** A piece of text that stays together. [bonus] is how good a place its end is to go on in the next line, below zero for a bad one. */
    class Piece(val start: Int, val end: Int, val bonus: Float)

    /** What subtitle guides ask for: the lines are about as long, and what belongs together stays together */
    private const val AUTHOR = 0.14f
    private const val PAUSE = 0.09f
    private const val INSIDE_WORD = -0.12f
    private const val AFTER_SMALL_WORD = -0.07f

    private const val PAUSES = ",.;:!?…，。；：！？、"
    private const val OPENING = "«“‘(（《「『【¿¡"
    private const val CLOSING = "»)）》」』】"

    /** [text] in the pieces it may be broken into, but never at the places of [together] */
    fun pieces(text: String, locale: String, together: Set<Int> = emptySet()): List<Piece> {
        if (text.isEmpty()) return emptyList()
        val words = if (text.any(::isHan)) boundaries(BreakIterator.makeWordInstance(locale), text).toSet() else null
        val ends = boundaries(BreakIterator.makeLineInstance(locale), text).filter { it > 0 && (it == text.length || it !in together && isAllowed(text, it)) }
        var start = 0
        return ends.map { end -> Piece(start, end, bonus(text, end, words)).also { start = end } }
    }

    private fun boundaries(iterator: BreakIterator, text: String): List<Int> = iterator.use {
        it.setText(text)
        generateSequence(it.first()) { _ -> it.next() }.takeWhile { at -> at != BreakIterator.DONE }.toList()
    }

    /** French has spaces inside its quotes and before some marks */
    private fun isAllowed(text: String, at: Int): Boolean {
        val before = text.substring(0, at).trimEnd().lastOrNull() ?: return false
        val after = text.substring(at).trimStart().firstOrNull() ?: return false
        return before !in OPENING && after !in CLOSING && after !in PAUSES
    }

    private fun bonus(text: String, at: Int, words: Set<Int>?): Float {
        val before = text.substring(0, at)
        val last = before.trimEnd()
        return when {
            before.length > last.length && '\n' in before.substring(last.length) -> AUTHOR
            last.isEmpty() -> 0f
            last.last() in PAUSES -> PAUSE
            // Chinese files often have spaces in place of commas
            isHan(last.last()) && before.length > last.length -> PAUSE
            words != null && at !in words -> INSIDE_WORD
            // "the", "de la", "of": they go with what follows
            last.last().isLetter() && !isEastAsian(last.last()) && last.takeLastWhile { it.isLetter() || it == '\'' || it == '’' }.length <= 3 -> AFTER_SMALL_WORD
            else -> 0f
        }
    }

    /**
     * The last piece of each line, for pieces that are [widths] wide and [spaces] of it only when something follows.
     * As few lines as fit in [max], and the best of those. A piece that is too wide alone gets a line of its own.
     */
    fun choose(widths: FloatArray, spaces: FloatArray, bonus: FloatArray, max: Float): List<Int> {
        val count = widths.size
        if (count == 0) return emptyList()
        val sums = FloatArray(count + 1).also { for (i in 0 until count) it[i + 1] = it[i] + widths[i] }
        fun width(from: Int, to: Int) = sums[to + 1] - sums[from] - spaces[to]
        fun fits(from: Int, to: Int) = from == to || width(from, to) <= max
        var lines = 0
        var at = 0
        while (at < count) {
            var to = at
            while (to + 1 < count && fits(at, to + 1)) to++
            at = to + 1
            lines++
        }
        if (lines == 1) return listOf(count - 1)
        val ideal = sums[count] / lines
        // The cheapest way to put the pieces up to each one in a number of lines
        val cost = Array(lines + 1) { FloatArray(count) { Float.POSITIVE_INFINITY } }
        val from = Array(lines + 1) { IntArray(count) }
        for (line in 1..lines) for (to in 0 until count) for (start in 0..to) {
            if (!fits(start, to) || (line == 1) != (start == 0)) continue
            val before = if (start == 0) 0f else cost[line - 1][start - 1] - bonus[start - 1]
            val off = (width(start, to) - ideal) / max
            if (before + off * off < cost[line][to]) {
                cost[line][to] = before + off * off
                from[line][to] = start
            }
        }
        val ends = ArrayDeque<Int>()
        var end = count - 1
        for (line in lines downTo 1) {
            ends.addFirst(end)
            end = from[line][end] - 1
        }
        return ends
    }
}
