package com.lagradost.cloudstream4.subtitles

/**
 * What lines a subtitle up with the video: a delay, and a speed change when it was made for another frame rate.
 * [varies] when the delay changes along the video, the subtitle being for a cut with other pauses or breaks.
 */
data class SubtitleTiming(val delayMs: Long, val scale: Double = 1.0, val varies: Boolean = false) {
    /** Where a cue at [ms] in the subtitle file belongs in the video */
    fun map(ms: Long): Long = (ms * scale + delayMs).toLong()
}

/** Reads and moves the times in the text of SRT, WebVTT and ASS subtitles */
object SubtitleTimes {
    private val cueTime = Regex("""((?:\d{1,3}:)?\d{1,2}:\d{2}[.,]\d{1,3})\s*-->\s*((?:\d{1,3}:)?\d{1,2}:\d{2}[.,]\d{1,3})""")
    private val assDialogue = Regex("""^Dialogue:\s*[^,]*,(\d+:\d{2}:\d{2}[.,]\d{1,3}),(\d+:\d{2}:\d{2}[.,]\d{1,3}),""", RegexOption.IGNORE_CASE)
    private val timestamp = Regex("""(?:\d{1,3}:)?\d{1,2}:\d{2}[.,]\d{1,3}""")

    private fun parse(text: String): Long {
        val parts = text.replace(',', '.').split(':')
        val seconds = parts.last().toDouble()
        val minutes = parts.getOrNull(parts.size - 2)?.toLong() ?: 0
        val hours = if (parts.size >= 3) parts[parts.size - 3].toLong() else 0
        return ((hours * 3600 + minutes * 60) * 1000 + seconds * 1000).toLong()
    }

    /** Start and end of every cue in milliseconds */
    fun cues(lines: List<String>): List<LongRange> = lines.mapNotNull { line ->
        (assDialogue.find(line) ?: cueTime.find(line))?.let { match ->
            val start = parse(match.groupValues[1])
            val end = parse(match.groupValues[2])
            if (end > start) start..end else null
        }
    }

    private fun Long.padded(length: Int) = toString().padStart(length, '0')

    /** [lines] with every cue moved by [timing], [ass] for ASS and SSA files */
    fun retimed(lines: List<String>, timing: SubtitleTiming, ass: Boolean): List<String> {
        fun shift(text: String): String {
            val ms = timing.map(parse(text)).coerceAtLeast(0)
            val h = ms / 3_600_000
            val m = (ms / 60_000 % 60).padded(2)
            val s = (ms / 1000 % 60).padded(2)
            return if (ass) "$h:$m:$s.${(ms % 1000 / 10).padded(2)}"
            else "${h.padded(2)}:$m:$s${if (text.contains(',')) "," else "."}${(ms % 1000).padded(3)}"
        }
        return lines.map { line ->
            when {
                ass && assDialogue.containsMatchIn(line) -> {
                    var count = 0
                    timestamp.replace(line) { if (count++ < 2) shift(it.value) else it.value }
                }
                !ass && line.contains("-->") -> timestamp.replace(line) { shift(it.value) }
                else -> line
            }
        }
    }
}
