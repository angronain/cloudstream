package com.lagradost.cloudstream4.desktop.subtitles.inside

import com.lagradost.cloudstream4.desktop.player.preview.PreviewBytes
import com.lagradost.cloudstream4.desktop.player.preview.PreviewUnsupported
import com.lagradost.cloudstream4.desktop.player.preview.u32

/** [None] is for pictures, and what the app cannot read */
internal enum class TextFormat { Plain, WebVtt, Ass, Ssa, None }

/** A subtitle inside a video. [number] is what the file calls it, VLC counts them in its own way. */
internal class InsideTrack(
    val number: Long,
    val format: TextFormat,
    /** As the file has it, mostly three letters */
    val language: String?,
    val name: String?,
    val isForced: Boolean = false,
    /** The styles of an ASS subtitle */
    val header: ByteArray = ByteArray(0),
)

/** What is shown from [startMs]. The [text] is as it is in the file, its encoding is only told from all lines together. */
internal class InsideLine(val startMs: Long, val endMs: Long?, val text: ByteArray)

/** Where a line is in the file, for [length] bytes at most as far as it is known */
internal class LinePlace(val startMs: Long, val position: Long, val length: Int, val endMs: Long? = null)

/**
 * Reads the text subtitles out of one kind of video, and nothing else of it. The file may be damaged or made to do harm:
 * nothing it says about sizes, counts and places is taken for granted, whatever makes no sense ends in an exception.
 */
internal interface InsideReader {
    /** Every subtitle in the order of the file, also the ones that are no text: VLC has them in this order */
    val all: List<InsideTrack>
    val tracks: List<InsideTrack> get() = all.filter { it.format != TextFormat.None }

    /** Where every line of [track] is, by time. Null when the file has no index of them. */
    fun index(track: InsideTrack): List<LinePlace>?

    /** The line at [place], null when there is none */
    fun lineAt(track: InsideTrack, place: LinePlace, bytes: PreviewBytes): InsideLine?

    /** Where to start to read along from [timeMs] in a file without an index, null when that is not possible */
    fun startFor(timeMs: Long): Long? = null

    /**
     * Reads all there is from [position], a place from [startFor] or from here. [onLine] gets the lines of [track], [goesOn] is
     * asked with the time reached now and then. Returns where to go on, null at the end.
     */
    fun follow(track: InsideTrack, position: Long, bytes: PreviewBytes, goesOn: (timeMs: Long) -> Boolean, onLine: (InsideLine) -> Unit): Long? = null

    companion object {
        /** No line is longer, not even one that draws a picture with letters */
        const val MAX_LINE = 512 * 1024
        const val MAX_LINES = 100_000
        const val MAX_TRACKS = 200

        /** Longer than any video, for places that are nonsense */
        const val MAX_POSITION = 1L shl 50
        const val MAX_TIME_MS = 1_000L * 3_600_000

        /** The reader for a video, known by its first bytes since names and types are often wrong */
        fun of(bytes: PreviewBytes): InsideReader {
            val start = bytes.read(0, 16, ahead = 64 * 1024)
            return when {
                start.size > 4 && start.u32(0) == 0x1A45DFA3L -> MkvSubtitles(bytes)
                start.size > 8 && String(start, 4, 4, Charsets.ISO_8859_1) in setOf("ftyp", "moov", "free", "skip", "wide", "mdat") -> Mp4Subtitles(bytes)
                else -> throw PreviewUnsupported("no kind of video with subtitles inside")
            }
        }
    }
}
