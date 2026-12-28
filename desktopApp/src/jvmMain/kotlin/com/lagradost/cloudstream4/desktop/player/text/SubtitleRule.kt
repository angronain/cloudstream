package com.lagradost.cloudstream4.desktop.player.text

import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.desktop.cast.WebVtt
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.subtitleText
import com.lagradost.cloudstream4.desktop.player.SubtitleCue
import com.lagradost.cloudstream4.desktop.player.SubtitleCues
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Who draws a subtitle. The app does it for all text it can read, sharp at the resolution of the screen. VLC keeps
 * what it shows better, drawn into the picture of the video:
 * - anything the app finds no lines in, like subtitles that are pictures
 * - ASS files with a look of their own: a line that is placed, moved, turned, cut out, sung along or drawn, or text in
 *   more than one colour. One such line is enough, the others are often placed around it
 * - WebVTT files with lines that run from top to bottom
 */
object SubtitleRule {
    /** Null when VLC should draw [file], or always with the setting turned off */
    suspend fun linesOf(file: File): SubtitleCues? {
        if (!AppData.settings.value.appSubtitles) return null
        return withContext(Dispatchers.IO) { runCatching { lines(subtitleText(file.readBytes())) }.onFailure { logError(it) }.getOrNull() }
    }

    /** The lines of a whole SubRip, WebVTT or ASS file, null when VLC should draw it */
    fun lines(text: String): SubtitleCues? {
        val cues = when {
            AssFile.isAss(text) -> AssFile.read(text).takeUnless { it.hasLook }?.cues() ?: return null
            verticalLine.containsMatchIn(text) -> return null
            else -> SubtitleCues.parse(WebVtt.convert(text, forApp = true)).cues
        }
        return if (cues.isEmpty()) null else SubtitleCues(withoutTouching(cues))
    }

    private val verticalLine = Regex("""-->[^\n]*\bvertical:""")

    /**
     * Many files let a line end a moment after the next one starts. Both would be shown for those few pictures, the new
     * one above the old one.
     */
    internal fun withoutTouching(cues: List<SubtitleCue>): List<SubtitleCue> {
        val sorted = cues.sortedBy { it.startMs }
        return sorted.mapIndexed { i, cue ->
            var next = i + 1
            while (next < sorted.size && sorted[next].startMs == cue.startMs) next++
            val start = sorted.getOrNull(next)?.startMs ?: return@mapIndexed cue
            if (start < cue.endMs && cue.endMs - start <= TOUCHING_MS && start > cue.startMs) cue.copy(endMs = start) else cue
        }
    }

    private const val TOUCHING_MS = 120
}

/** What the app needs of an ASS or SSA file */
internal class AssFile private constructor(private val events: List<Event>) {
    class Style(val place: Int, val color: String?, val italic: Boolean)
    class Event(val startMs: Long, val endMs: Long, val style: Style, val effect: String, val text: String)

    /** If the file says more about its lines than what they are, when they show and at which edge */
    val hasLook: Boolean
        get() = events.any { it.effect.isNotEmpty() || look.containsMatchIn(it.text) } || events.mapNotNullTo(HashSet()) { it.style.color }.size > 1

    fun cues(): List<SubtitleCue> = events.mapNotNull { event ->
        val plain = event.text.replace("\\N", "\n").replace("\\n", "\n").replace("\\h", "\u00A0")
        val tagged = buildString {
            // Not if it is bold, whole files are
            if (event.style.italic) append("<i>")
            var at = 0
            for (block in braces.findAll(plain)) {
                append(escaped(plain.substring(at, block.range.first)))
                toggle.findAll(block.value).forEach { append(if (it.groupValues[2] == "0") "</" else "<").append(it.groupValues[1]).append('>') }
                at = block.range.last + 1
            }
            append(escaped(plain.substring(at)))
        }
        val text = SubtitleCues.styled(tagged.lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n"))
        val place = numpad.find(event.text)?.groupValues?.get(1)?.toInt() ?: oldPlace.find(event.text)?.let { ofOld(it.groupValues[1].toInt()) } ?: event.style.place
        // ASS files draw the same line several times for shadows
        if (text.isBlank() || event.endMs <= event.startMs) null else SubtitleCue(event.startMs, event.endMs, text, place >= 7, place)
    }.distinct()

    companion object {
        private val braces = Regex("""\{[^}]*\}""")
        private val look = Regex("""\{[^}]*\\(?:pos|move|org|i?clip|t\(|p[1-9]|[kK]|fr|fa[xy]|1?c&)""")
        private val toggle = Regex("""\\([ibu])([01])(?!\d)""")
        private val numpad = Regex("""\{[^}]*\\an([1-9])""")
        private val oldPlace = Regex("""\{[^}]*\\a(\d{1,2})""")
        private val time = Regex("""(\d+):(\d{1,2}):(\d{1,2})[.,:](\d{1,3})""")
        private val none = Style(2, null, italic = false)

        fun isAss(text: String): Boolean =
            text.lineSequence().any { it.trim().equals("[Events]", ignoreCase = true) } && text.lineSequence().any { it.trimStart().startsWith("Dialogue:", ignoreCase = true) }

        /** The places of old SSA files: 1 to 3 at the bottom, 4 more is the top, 8 more the middle */
        private fun ofOld(place: Int): Int = when (place) {
            in 1..3 -> place
            in 5..7 -> place + 2
            in 9..11 -> place - 5
            else -> 2
        }

        private fun escaped(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

        fun read(text: String): AssFile {
            var section = ""
            var styleColumns = emptyList<String>()
            var eventColumns = listOf("layer", "start", "end", "style", "name", "marginl", "marginr", "marginv", "effect", "text")
            val styles = HashMap<String, Style>()
            val events = mutableListOf<Event>()
            for (raw in text.lineSequence()) {
                val line = raw.trimStart()
                val kind = line.substringBefore(':').lowercase()
                val rest = line.substringAfter(':', "")
                when {
                    line.startsWith("[") -> section = line.trim().lowercase()
                    kind == "format" -> rest.split(',').map { it.trim().lowercase() }.let { if ("style" in section) styleColumns = it else if (section == "[events]") eventColumns = it }
                    kind == "style" -> {
                        val values = rest.split(',').map { it.trim() }
                        fun value(name: String) = values.getOrNull(styleColumns.indexOf(name))
                        val place = value("alignment")?.toIntOrNull() ?: 2
                        styles[value("name")?.removePrefix("*") ?: continue] = Style(
                            if ("v4+" in section) place.takeIf { it in 1..9 } ?: 2 else ofOld(place),
                            // Its last six digits, before them is how much one sees through it
                            value("primarycolour")?.let(::color), value("italic").isOn(),
                        )
                    }
                    kind == "dialogue" -> {
                        val values = rest.split(',', limit = eventColumns.size)
                        fun value(name: String) = values.getOrNull(eventColumns.indexOf(name))?.trim()
                        events += Event(
                            time(value("start") ?: continue) ?: continue, time(value("end") ?: continue) ?: continue,
                            styles[value("style")?.removePrefix("*")] ?: styles["Default"] ?: none, value("effect").orEmpty(), value("text") ?: continue,
                        )
                    }
                }
            }
            return AssFile(events)
        }

        private fun String?.isOn() = this != null && this != "0"

        /** Written as &H00BBGGRR or as a number */
        private fun color(value: String): String? {
            val number = if (value.startsWith("&H", ignoreCase = true)) value.drop(2).trimEnd('&').toLongOrNull(16) else value.toLongOrNull()
            return number?.let { "%06x".format(it and 0xffffff) }
        }

        private fun time(value: String): Long? = time.matchEntire(value)?.destructured?.let { (hours, minutes, seconds, fraction) ->
            ((hours.toLong() * 60 + minutes.toLong()) * 60 + seconds.toLong()) * 1000 + fraction.padEnd(3, '0').toLong()
        }
    }
}
