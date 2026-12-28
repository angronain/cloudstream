package com.lagradost.cloudstream4.desktop.subtitles.words

import com.lagradost.cloudstream4.desktop.cast.WebVtt
import com.lagradost.cloudstream4.desktop.data.subtitleText
import com.lagradost.cloudstream4.desktop.player.SubtitleCue
import com.lagradost.cloudstream4.desktop.player.SubtitleCues
import java.io.File

/** A line of a subtitle with words to look up */
data class WordLine(val text: String, val startMs: Long, val top: Boolean = false)

/** The lines of one subtitle and the language they are written in */
class WordLines(val cues: SubtitleCues, val latin: WordLanguage?, val chinese: Boolean) {
    /** If there is anything to look up with dictionaries of [installed] languages */
    fun canLookUp(installed: Set<WordLanguage>) = latin in installed || chinese && WordLanguage.Chinese in installed

    /** What is shown at [ms] as one text, files show a dialogue as two lines now and then */
    fun at(ms: Long): WordLine? = line(cues.at(ms))

    /** The same, or what was shown last before it: whoever wonders about a word is often a moment late */
    fun atOrBefore(ms: Long): WordLine? = at(ms) ?: cues.before(ms)?.takeIf { ms - it.endMs < LATE_MS }?.let { last -> line(cues.at(last.endMs - 1)) }

    private fun line(shown: List<SubtitleCue>): WordLine? {
        // A line at the top is mostly a sign, what is said comes first
        val spoken = shown.filterNot { it.top }.ifEmpty { shown }
        val text = spoken.map { it.text.text.trim() }.distinct().joinToString("\n")
        return if (text.isBlank()) null else WordLine(text, spoken.minOf { it.startMs }, spoken.all { it.top })
    }

    companion object {
        private const val LATE_MS = 8_000

        fun of(cues: SubtitleCues): WordLines {
            val lines = cues.texts()
            val chinese = WordText.isChinese(lines)
            return WordLines(cues, WordText.latinLanguage(lines), chinese)
        }

        /** A file that VLC shows. Its signs and everything else with a place or a look of its own is left out */
        fun read(file: File): WordLines = of(SubtitleCues.parse(WebVtt.convert(AssDialogue.only(subtitleText(file.readBytes())))))
    }
}

/** Tells what is said in an ASS file from its signs and songs */
internal object AssDialogue {
    /** Placed, moved, turned, cut out, drawn or sung along */
    private val styled = Regex("""\\(?:pos|move|org|clip|iclip|t\(|p[1-9]|k|K|fr|fax|fay|an[4-9]|a[5-9]|a1[01])""")

    /** [text] without those lines, the same when it is no ASS file */
    fun only(text: String): String {
        val lines = text.lines()
        if (lines.none { it.trimStart().startsWith("Dialogue:", ignoreCase = true) } || lines.none { it.trim().startsWith("[Events]", ignoreCase = true) }) return text
        var section = ""
        var styleColumns = emptyList<String>()
        var eventColumns = emptyList<String>()
        val placedStyles = HashSet<String>()
        fun columns(line: String) = line.substringAfter(':').split(',').map { it.trim().lowercase() }
        return lines.filter { line ->
            val start = line.trimStart()
            when {
                start.startsWith("[") -> section = start.trim().lowercase()
                start.startsWith("Format:", ignoreCase = true) -> if ("style" in section) styleColumns = columns(line) else if (section == "[events]") eventColumns = columns(line)
                start.startsWith("Style:", ignoreCase = true) -> {
                    val values = line.substringAfter(':').split(',').map { it.trim() }
                    val alignment = values.getOrNull(styleColumns.indexOf("alignment"))?.toIntOrNull() ?: 2
                    if (alignment !in 1..3) values.getOrNull(styleColumns.indexOf("name"))?.let { placedStyles += it }
                }
                start.startsWith("Dialogue:", ignoreCase = true) -> {
                    val values = line.substringAfter(':').split(',', limit = maxOf(eventColumns.size, 1))
                    val style = values.getOrNull(eventColumns.indexOf("style"))?.trim()?.removePrefix("*")
                    return@filter style !in placedStyles && !styled.containsMatchIn(values.last())
                }
            }
            true
        }.joinToString("\n")
    }
}
