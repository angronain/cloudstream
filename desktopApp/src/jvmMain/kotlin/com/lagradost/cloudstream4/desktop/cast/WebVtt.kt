package com.lagradost.cloudstream4.desktop.cast

import androidx.compose.ui.text.font.FontStyle
import com.lagradost.cloudstream4.desktop.data.subtitleText
import com.lagradost.cloudstream4.desktop.player.SubtitleCue
import java.io.File
import java.util.Locale

/** Turns subtitle files into WebVTT, the only format Cast devices show */
object WebVtt {
    private data class Cue(val startMs: Long, val endMs: Long, val settings: String, val text: String)

    private const val TIME = """(?:\d{1,3}:)?\d{1,2}:\d{2}[.,]\d{1,3}"""
    private val timing = Regex("""^\s*($TIME)\s*-->\s*($TIME)(.*)$""")
    private val assOverride = Regex("""\{[^}]*\}""")
    /** A tag WebVTT has too. Everything else (font colors) is dropped. */
    private val keptTag = Regex("""</?[ibu]>""", RegexOption.IGNORE_CASE)
    private val colorTag = Regex("""</?font\b[^<>]*>""", RegexOption.IGNORE_CASE)
    private val anyTag = Regex("""</?[a-zA-Z][^<>]*>""")
    private val assPlace = Regex("""\{[^}]*\\an([1-9])""")
    private val timeTag = Regex("""<$TIME>""")

    fun convert(file: File, delayMs: Long = 0): String = convert(subtitleText(file.readBytes()), delayMs)

    /**
     * [text] is SubRip, WebVTT or ASS, told apart by its contents. Lines are shown [delayMs] later.
     * [forApp] keeps what only the app shows: colours, and where exactly a line goes.
     */
    fun convert(text: String, delayMs: Long = 0, forApp: Boolean = false): String {
        val lines = text.removePrefix("\uFEFF").lines()
        val cues = when {
            lines.any { it.trimStart().startsWith("Dialogue:", ignoreCase = true) } && lines.none { timing.matches(it) } -> assCues(lines)
            else -> timedCues(lines, forApp, isVtt = lines.firstOrNull { it.isNotBlank() }?.trimStart()?.startsWith("WEBVTT") == true)
        }
        return buildString {
            append("WEBVTT\n")
            // Players expect them in order, and ASS files draw the same line several times for shadows
            cues.sortedBy { it.startMs }.distinct().forEach { cue ->
                val end = cue.endMs + delayMs
                if (end <= 0 || cue.text.isBlank()) return@forEach
                append('\n').append(time((cue.startMs + delayMs).coerceAtLeast(0))).append(" --> ").append(time(end))
                if (cue.settings.isNotEmpty()) append(' ').append(cue.settings)
                append('\n').append(cue.text).append('\n')
            }
        }
    }

    /** A file of lines the app made itself. They are plain text, only whole lines in italics are kept so. */
    fun write(cues: List<SubtitleCue>): String = buildString {
        append("WEBVTT\n")
        for (cue in cues) {
            val text = escaped(cue.text.text.lines().cueText())
            if (text.isEmpty()) continue
            val italic = cue.text.spanStyles.any { it.item.fontStyle == FontStyle.Italic && it.start == 0 && it.end == cue.text.length }
            append('\n').append(time(cue.startMs)).append(" --> ").append(time(cue.endMs)).append(if (cue.top) " line:0" else "").append('\n')
            append(if (italic) "<i>$text</i>" else text).append('\n')
        }
    }

    private fun parseTime(text: String): Long {
        val (clock, fraction) = text.replace(',', '.').split('.')
        val seconds = clock.split(':').fold(0L) { total, part -> total * 60 + part.toLong() }
        return seconds * 1000 + fraction.padEnd(3, '0').toLong()
    }

    private fun time(ms: Long): String =
        String.format(Locale.ROOT, "%02d:%02d:%02d.%03d", ms / 3_600_000, ms / 60_000 % 60, ms / 1000 % 60, ms % 1000)

    /** An empty line would end the cue */
    private fun List<String>.cueText() = map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n")

    private fun timedCues(lines: List<String>, forApp: Boolean, isVtt: Boolean): List<Cue> {
        val starts = lines.indices.filter { timing.matches(lines[it]) }
        return starts.mapIndexedNotNull { i, at ->
            val (start, end, settings) = timing.find(lines[at])!!.destructured
            var body = lines.subList(at + 1, starts.getOrNull(i + 1) ?: lines.size)
            if (isVtt) {
                body = body.takeWhile { it.isNotBlank() }
            } else if (i + 1 < starts.size) {
                // SubRip lines can have empty lines in them, only the number of the next one is cut off
                body = body.dropLastWhile { it.isBlank() }
                if (body.lastOrNull()?.trim()?.toIntOrNull() != null && (body.size == 1 || body[body.size - 2].isBlank())) body = body.dropLast(1)
            }
            val text = body.cueText()
            cue(
                parseTime(start), parseTime(end),
                // Regions are defined in a header that is not kept
                if (isVtt) settings.trim().split(Regex("\\s+")).filterNot { it.startsWith("region:") }.joinToString(" ") else "",
                if (isVtt) text.replace(timeTag, "") else text,
                escape = !isVtt, forApp,
            )
        }
    }

    private fun assCues(lines: List<String>): List<Cue> {
        var columns = listOf("layer", "start", "end", "style", "name", "marginl", "marginr", "marginv", "effect", "text")
        var inEvents = false
        return lines.mapNotNull { line ->
            when {
                line.trimStart().startsWith("[") -> { inEvents = line.trim().equals("[Events]", ignoreCase = true); null }
                inEvents && line.startsWith("Format:", ignoreCase = true) -> {
                    columns = line.substringAfter(':').split(',').map { it.trim().lowercase() }
                    null
                }
                line.startsWith("Dialogue:", ignoreCase = true) -> {
                    // The text comes last and has commas of its own
                    val values = line.substringAfter(':').split(',', limit = columns.size)
                    fun value(name: String) = values.getOrNull(columns.indexOf(name))?.trim()
                    val start = value("start")?.takeIf { Regex(TIME).matches(it) } ?: return@mapNotNull null
                    val end = value("end")?.takeIf { Regex(TIME).matches(it) } ?: return@mapNotNull null
                    val text = value("text") ?: return@mapNotNull null
                    // Shapes, drawn with text made of coordinates
                    if (Regex("""\\p[1-9]""").containsMatchIn(text)) return@mapNotNull null
                    cue(parseTime(start), parseTime(end), "", text.replace("\\N", "\n").replace("\\n", "\n").replace("\\h", " "), escape = true)
                }
                else -> null
            }
        }
    }

    private fun cue(startMs: Long, endMs: Long, settings: String, text: String, escape: Boolean, forApp: Boolean = false): Cue? {
        if (endMs <= startMs) return null
        if (!escape) return Cue(startMs, endMs, settings, text)
        // {\an7} to {\an9} put a line at the top, SubRip files use them too
        val top = Regex("""\{[^}]*\\an[789]""").containsMatchIn(text)
        val plain = text.replace(assOverride, "").lines().cueText()
        val kept = StringBuilder()
        var position = 0
        for (tag in anyTag.findAll(plain)) {
            kept.append(escaped(plain.substring(position, tag.range.first)))
            if (keptTag.matches(tag.value) || forApp && colorTag.matches(tag.value)) kept.append(tag.value.lowercase())
            position = tag.range.last + 1
        }
        kept.append(escaped(plain.substring(position)))
        val place = if (forApp) assPlace.find(text)?.groupValues?.get(1) else null
        return Cue(startMs, endMs, if (place != null) "place:$place" else if (top) "line:0" else settings, kept.toString())
    }

    private fun escaped(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
}
