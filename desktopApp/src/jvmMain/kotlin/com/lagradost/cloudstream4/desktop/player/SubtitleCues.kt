package com.lagradost.cloudstream4.desktop.player

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import com.lagradost.cloudstream4.desktop.cast.WebVtt
import java.io.File
import kotlin.math.abs

/** A line of a subtitle drawn by the app, [top] when the file asks for it at the top of the picture */
data class SubtitleCue(val startMs: Long, val endMs: Long, val text: AnnotatedString, val top: Boolean = false)

/** The lines of a subtitle file, for finding the ones to show at a time. A line is gone at the millisecond it ends. */
class SubtitleCues(cues: List<SubtitleCue>) {
    val cues: List<SubtitleCue> = cues.sortedBy { it.startMs }

    /** The last end of all lines up to each one. Lines overlap, and a long one can start well before the ones after it. */
    private val lastEnds = LongArray(this.cues.size).also { ends ->
        this.cues.forEachIndexed { i, cue -> ends[i] = maxOf(cue.endMs, if (i > 0) ends[i - 1] else Long.MIN_VALUE) }
    }

    val size: Int get() = cues.size

    /** How many lines start at or before [ms] */
    private fun startedBy(ms: Long): Int {
        var low = 0
        var high = cues.size
        while (low < high) {
            val middle = (low + high) / 2
            if (cues[middle].startMs <= ms) low = middle + 1 else high = middle
        }
        return low
    }

    /** The lines shown at [ms], in the order they appeared */
    fun at(ms: Long): List<SubtitleCue> {
        val shown = mutableListOf<SubtitleCue>()
        var i = startedBy(ms) - 1
        while (i >= 0 && lastEnds[i] > ms) {
            if (cues[i].endMs > ms) shown += cues[i]
            i--
        }
        return shown.asReversed()
    }

    /** The line that ended last before [ms], null when there was none yet */
    fun before(ms: Long): SubtitleCue? = (startedBy(ms) - 1 downTo maxOf(0, startedBy(ms) - 20)).map { cues[it] }.filter { it.endMs <= ms }.maxByOrNull { it.endMs }

    fun texts(): Sequence<String> = cues.asSequence().map { it.text.text }

    /** When the lines shown at [ms] change next, null after the last one */
    fun nextChange(ms: Long): Long? =
        listOfNotNull(cues.getOrNull(startedBy(ms))?.startMs, at(ms).minOfOrNull { it.endMs }).minOrNull()

    companion object {
        private val timing = Regex("""^(\d+):(\d{2}):(\d{2})\.(\d{3}) --> (\d+):(\d{2}):(\d{2})\.(\d{3})(.*)$""")
        private val linePosition = Regex("""\bline:(-?\d+(?:\.\d+)?)(%?)""")
        private val override = Regex("""\{\\[^}]*\}""")
        private val tag = Regex("""<(/?)([a-zA-Z]*)[^<>]*>""")
        private val entity = Regex("""&(#\d+|#[xX][0-9a-fA-F]+|[a-zA-Z]+);""")
        private val entities = mapOf("amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to "\u00A0", "lrm" to "\u200E", "rlm" to "\u200F")

        fun read(file: File): SubtitleCues = parse(WebVtt.convert(file))

        /** Reads what [WebVtt] makes of SubRip, WebVTT and ASS files, which leaves one format to understand */
        fun parse(vtt: String): SubtitleCues {
            val lines = vtt.lines()
            return SubtitleCues(lines.indices.mapNotNull { i ->
                val match = timing.find(lines[i]) ?: return@mapNotNull null
                val values = match.groupValues
                fun time(from: Int) = ((values[from].toLong() * 60 + values[from + 1].toLong()) * 60 + values[from + 2].toLong()) * 1000 + values[from + 3].toLong()
                val text = styled(lines.drop(i + 1).takeWhile { it.isNotBlank() }.joinToString("\n"))
                if (text.isBlank()) null else SubtitleCue(time(1), time(5), text, isTop(values[9]))
            })
        }

        private fun isTop(settings: String): Boolean {
            val (value, percent) = linePosition.find(settings)?.destructured ?: return false
            val line = value.toDouble()
            // Lines are counted from the top, or from the bottom when below zero
            return if (percent.isEmpty()) line in 0.0..5.0 else line < 50
        }

        /** Italics, bold and underline are kept, everything else a file can put around its text is dropped */
        fun styled(text: String): AnnotatedString = buildAnnotatedString {
            val clean = text.replace(override, "")
            val open = mutableListOf<String>()
            var at = 0
            for (match in tag.findAll(clean)) {
                append(decoded(clean.substring(at, match.range.first)))
                at = match.range.last + 1
                val name = match.groupValues[2].lowercase()
                val style = when (name) {
                    "i" -> SpanStyle(fontStyle = FontStyle.Italic)
                    "b" -> SpanStyle(fontWeight = FontWeight.Bold)
                    "u" -> SpanStyle(textDecoration = TextDecoration.Underline)
                    else -> continue
                }
                if (match.groupValues[1].isEmpty()) {
                    pushStyle(style)
                    open += name
                } else if (open.lastOrNull() == name) {
                    pop()
                    open.removeLast()
                }
            }
            append(decoded(clean.substring(at)))
        }

        private fun decoded(text: String): String = entity.replace(text) { match ->
            val name = match.groupValues[1]
            val code = when {
                name.startsWith("#x", ignoreCase = true) -> name.drop(2).toIntOrNull(16)
                name.startsWith("#") -> name.drop(1).toIntOrNull()
                else -> null
            }
            if (code != null && Character.isValidCodePoint(code)) String(Character.toChars(code)) else entities[name.lowercase()] ?: match.value
        }
    }
}

/**
 * Where the video is between two times from VLC, which come 2 to 4 times a second and are exact when they do.
 * Times to give it are System.nanoTime().
 */
class SubtitleClock {
    private var reportedMs = Long.MIN_VALUE
    private var anchorMs = 0.0
    private var anchorNanos = 0L
    private var running = false
    private var rate = 1f
    private var lastMs = Long.MIN_VALUE

    /** What the player says now: its last time from VLC, if the video moves, and how fast */
    fun update(timeMs: Long, running: Boolean, rate: Float, nowNanos: Long) {
        val expected = estimate(nowNanos)
        if (timeMs == reportedMs) {
            // Only paused, resumed or at another speed, the time is an old one
            anchorMs = expected
        } else {
            reportedMs = timeMs
            anchorMs = timeMs.toDouble()
            // A seek. Smaller steps back are corrections, a line that just appeared does not go and come back for them.
            if (!running || abs(timeMs - expected) > CORRECTION_MS) lastMs = Long.MIN_VALUE
        }
        anchorNanos = nowNanos
        this.running = running
        this.rate = rate
    }

    fun at(nowNanos: Long): Long = maxOf(estimate(nowNanos).toLong(), lastMs).also { lastMs = it }

    private fun estimate(nowNanos: Long): Double {
        if (!running) return anchorMs
        // A stream that stalled says nothing, the clock then waits as well
        return anchorMs + ((nowNanos - anchorNanos) / 1e6).coerceIn(0.0, MAX_SILENCE_MS) * rate
    }

    private companion object {
        const val CORRECTION_MS = 250
        const val MAX_SILENCE_MS = 1_500.0
    }
}
