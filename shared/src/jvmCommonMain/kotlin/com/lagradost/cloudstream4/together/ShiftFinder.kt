package com.lagradost.cloudstream4.together

import kotlin.math.abs

/**
 * Tells how much later one version of a film is than another, from when something is said in both. Subtitles of two
 * languages rarely begin at the very same moment, but most lines are apart by the same time, which is what is looked for.
 */
object ShiftFinder {
    /** How much later [own] is than [theirs], both in tenths of a second. Null when they do not tell for sure. In milliseconds. */
    fun find(own: List<Int>, theirs: List<Int>): Long? {
        if (own.size < MIN_LINES || theirs.size < MIN_LINES) return null
        val whole = peak(own, theirs) ?: return null
        // Another cut has scenes more or less, so it is only right for a part of the film
        val start = peak(own.take(own.size / 2), theirs) ?: return null
        val end = peak(own.drop(own.size / 2), theirs) ?: return null
        return if (abs(start - end) <= SAME) whole * 100L else null
    }

    private fun peak(own: List<Int>, theirs: List<Int>): Int? {
        val counts = IntArray(2 * WIDEST + 1)
        var from = 0
        own.sorted().let { sorted ->
            val others = theirs.sorted()
            for (mark in sorted) {
                while (from < others.size && others[from] < mark - WIDEST) from++
                var i = from
                while (i < others.size && others[i] <= mark + WIDEST) counts[mark - others[i++] + WIDEST]++
            }
        }
        // Three tenths around each count together
        fun near(at: Int, width: Int) = (maxOf(0, at - width)..minOf(counts.lastIndex, at + width)).sumOf { counts[it] }
        val best = counts.indices.maxBy { near(it, 3) }
        val hits = near(best, 3)
        val second = counts.indices.filter { abs(it - best) > 8 }.maxOf { near(it, 3) }
        if (hits < minOf(own.size, theirs.size) * MIN_SHARE || hits < second * 1.6) return null
        // The middle of them
        return ((best - 3)..(best + 3)).filter { it in counts.indices }.let { all -> all.sumOf { it.toLong() * counts[it] }.toDouble() / all.sumOf { counts[it] } }.let { Math.round(it).toInt() - WIDEST }
    }

    private const val MIN_LINES = 40
    /** Ten minutes */
    private const val WIDEST = 6_000
    private const val MIN_SHARE = 0.4
    private const val SAME = 4
}
