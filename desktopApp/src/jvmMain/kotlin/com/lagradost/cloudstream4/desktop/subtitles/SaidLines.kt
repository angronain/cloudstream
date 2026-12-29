package com.lagradost.cloudstream4.desktop.subtitles

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.buildAnnotatedString
import com.lagradost.cloudstream4.desktop.player.SubtitleCue
import com.lagradost.cloudstream4.desktop.player.SubtitleCues

/** What was said from [startMs] on, by the time of the video, in the first and the second subtitle. One of them may be missing. */
data class SaidLine(val startMs: Long, val endMs: Long, val first: AnnotatedString?, val second: AnnotatedString?)

/** The lines of both subtitles as one goes through them, one after the other */
object SaidLines {
    /** Lines that start this close together are one, two people who speak at once are often two lines in a file */
    private const val TOGETHER_MS = 60
    /** The same text again after so little is the same line, files write one letter by letter or draw it anew */
    private const val AGAIN_MS = 200

    /** The first subtitle says which lines there are, or the second one if there is no text of the first */
    fun of(first: SubtitleCues?, firstDelayMs: Long, second: SubtitleCues?, secondDelayMs: Long): List<SaidLine> {
        val own = first?.let { lines(it, firstDelayMs) }.orEmpty()
        val other = second?.let { lines(it, secondDelayMs) }.orEmpty()
        if (own.isEmpty()) return other.map { SaidLine(it.startMs, it.endMs, null, it.text) }
        var from = 0
        return own.map { line ->
            // A long one may still go on, so only those that ended well before are left behind
            while (from < other.size && other[from].endMs < line.startMs - 30_000) from++
            val with = ArrayList<SubtitleCue>()
            for (i in from until other.size) {
                val cue = other[i]
                if (cue.startMs >= line.endMs) break
                val shared = minOf(cue.endMs, line.endMs) - maxOf(cue.startMs, line.startMs)
                // Two files rarely start and end their lines at the same moment
                if (shared * 5 >= minOf(cue.endMs - cue.startMs, line.endMs - line.startMs) * 2) with += cue
            }
            SaidLine(line.startMs, line.endMs, line.text, with.takeIf { it.isNotEmpty() }?.let { joined(it.map(SubtitleCue::text)) })
        }
    }

    /** The one said at [ms], or the last one before it. Null before the first. */
    fun last(lines: List<SaidLine>, ms: Long): Int? = lines.indexOfLast { it.startMs <= ms }.takeIf { it >= 0 }

    private fun lines(cues: SubtitleCues, delayMs: Long): List<SubtitleCue> {
        // A line at the top is mostly a sign. If all are there, they are what is said.
        val said = cues.cues.filterNot { it.top }.ifEmpty { cues.cues }
        val found = ArrayList<SubtitleCue>()
        for (cue in said) {
            val last = found.lastOrNull()
            val start = cue.startMs + delayMs
            val end = cue.endMs + delayMs
            when {
                last != null && start - last.startMs <= TOGETHER_MS -> {
                    val text = if (cue.text.text in last.text.text.split('\n') || cue.text == last.text) last.text else joined(listOf(last.text, cue.text))
                    found[found.lastIndex] = last.copy(endMs = maxOf(last.endMs, end), text = text)
                }
                last != null && cue.text == last.text && start - last.endMs <= AGAIN_MS -> found[found.lastIndex] = last.copy(endMs = maxOf(last.endMs, end))
                else -> found += cue.copy(startMs = start, endMs = end)
            }
        }
        return found
    }

    private fun joined(texts: List<AnnotatedString>): AnnotatedString = texts.singleOrNull() ?: buildAnnotatedString {
        texts.distinct().forEachIndexed { i, text ->
            if (i > 0) append('\n')
            append(text)
        }
    }
}
