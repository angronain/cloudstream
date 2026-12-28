package com.lagradost.cloudstream4.desktop.subtitles.inside

import com.lagradost.cloudstream4.desktop.subtitles.SubtitleEncoding

/** Makes a subtitle file of the lines of a track, the kind that was put into the video once */
internal object InsideText {
    /** A line that does not say when it ends stays until the next one, but no longer than this */
    private const val LONGEST_MS = 5_000L

    fun extension(track: InsideTrack) = when (track.format) {
        TextFormat.Plain, TextFormat.WebVtt, TextFormat.None -> "srt"
        TextFormat.Ass -> "ass"
        TextFormat.Ssa -> "ssa"
    }

    fun of(track: InsideTrack, lines: Collection<InsideLine>, language: String?): String {
        val sorted = lines.sortedBy { it.startMs }
        val texts = decoded(sorted, language)
        val ends = LongArray(sorted.size)
        // The first time after that of the line, going backwards
        var next = Long.MAX_VALUE
        for (i in sorted.indices.reversed()) {
            val start = sorted[i].startMs
            if (i < sorted.lastIndex && sorted[i + 1].startMs > start) next = sorted[i + 1].startMs
            ends[i] = sorted[i].endMs?.takeIf { it > start } ?: minOf(start + LONGEST_MS, next)
        }
        return buildString {
            if (track.format == TextFormat.Ass || track.format == TextFormat.Ssa) {
                append(header(track))
                sorted.forEachIndexed { i, line -> dialogue(texts[i], line.startMs, ends[i])?.let(::appendLine) }
            } else sorted.forEachIndexed { i, line ->
                val text = texts[i].let { if (track.format == TextFormat.WebVtt) unescaped(it) else it }.lines().filter { it.isNotBlank() }.joinToString("\n")
                // An arrow could be taken for the times of another line
                if (text.isNotBlank()) append("${i + 1}\n${time(line.startMs, ',', 3)} --> ${time(ends[i], ',', 3)}\n${text.replace("-->", "->")}\n\n")
            }
        }
    }

    /** They should be in UTF-8, but not everyone who puts them into a video knows. All lines together tell what they are in. */
    private fun decoded(lines: List<InsideLine>, language: String?): List<String> {
        val all = java.io.ByteArrayOutputStream()
        lines.forEach { all.write(it.text); all.write('\n'.code) }
        val charset = SubtitleEncoding.of(all.toByteArray(), language)
        return lines.map { it.text.toString(charset).replace("\u0000", "") }
    }

    /** The styles as they are in the file. What is said about the order of the columns is about the file it was made from. */
    private fun header(track: InsideTrack): String {
        val own = SubtitleEncoding.decode(track.header, track.language).replace("\u0000", "").lines().takeWhile { !it.trim().equals("[Events]", ignoreCase = true) }
        val first = if (track.format == TextFormat.Ssa) "Marked" else "Layer"
        return own.joinToString("\n").trim().ifEmpty { "[Script Info]" } + "\n\n[Events]\nFormat: $first, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n"
    }

    /** In a video a line starts with its number, and the times are not in it. Null when it is not such a line. */
    private fun dialogue(text: String, startMs: Long, endMs: Long): String? {
        val columns = text.replace("\r", "").replace("\n", "\\N").split(',', limit = 9)
        if (columns.size < 9) return null
        return "Dialogue: ${columns[1]},${time(startMs, '.', 2)},${time(endMs, '.', 2)},${columns.drop(2).joinToString(",")}"
    }

    private fun unescaped(text: String) = text.replace("&lt;", "<").replace("&gt;", ">").replace("&nbsp;", " ").replace("&lrm;", "").replace("&rlm;", "").replace("&amp;", "&")

    private fun time(ms: Long, point: Char, digits: Int): String {
        val fraction = (ms % 1000).toString().padStart(3, '0').take(digits)
        val hours = (ms / 3_600_000).toString().let { if (digits == 3) it.padStart(2, '0') else it }
        return "%s:%02d:%02d%c%s".format(java.util.Locale.ROOT, hours, ms / 60_000 % 60, ms / 1000 % 60, point, fraction)
    }
}
