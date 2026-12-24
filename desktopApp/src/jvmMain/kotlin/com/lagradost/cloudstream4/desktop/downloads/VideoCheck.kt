package com.lagradost.cloudstream4.desktop.downloads

import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.player.ExpectedLength
import com.lagradost.cloudstream4.desktop.player.mp4DurationMs
import java.io.File
import java.io.RandomAccessFile

/** What a link gave is not the movie or episode, the next one is tried */
class NotTheVideoException(message: String) : Exception(message)

/**
 * Tells the movie or episode from what some hosts answer in its place: a clip of a few seconds saying it was removed,
 * a web page or nothing at all.
 */
object VideoCheck {
    /** No video starts like this: web pages, JSON and playlists */
    fun isText(start: ByteArray): Boolean {
        // Encrypted segments can come out with a few wrong bytes at the start, which are any character. Text has no others
        if (start.asSequence().take(512).any { it in 0..8 || it in 14..31 }) return false
        val text = String(start, 0, minOf(start.size, 512), Charsets.UTF_8).removePrefix("\uFEFF").trimStart()
        return text.startsWith("<") || text.startsWith("{") || text.startsWith("[") || text.startsWith("#EXTM3U")
    }

    /** Throws if [durationMs] is known and too short for the video */
    fun checkLength(durationMs: Long?, expected: ExpectedLength) {
        if (durationMs != null && expected.isTooShort(durationMs)) {
            throw NotTheVideoException(tr("Only a video of {0} seconds, too short to be the real one", durationMs / 1000))
        }
    }

    /** Throws if [file] cannot be the video. [durationMs] is its length if a playlist told it. */
    fun check(file: File, expected: ExpectedLength, durationMs: Long? = null) {
        if (file.length() == 0L) throw NotTheVideoException(tr("The file is empty"))
        val start = file.inputStream().use { it.readNBytes(512) }
        if (isText(start)) throw NotTheVideoException(tr("A web page instead of a video"))
        val length = durationMs ?: mp4FileDurationMs(file)
        checkLength(length, expected)
        // Without a length only the size is left: this is less than the poorest picture takes
        if (length == null && file.length() < expected.minimumMs / 1000 * LEAST_BYTES_PER_SECOND) {
            throw NotTheVideoException(tr("The file is too small to be the real video"))
        }
    }

    /** The length of an MP4 file, whose index is at its start or its end. Null for anything else. */
    fun mp4FileDurationMs(file: File): Long? = try {
        RandomAccessFile(file, "r").use { input ->
            var type: ByteArray? = null
            var position = 0L
            var duration: Long? = null
            while (duration == null && position + 8 <= input.length()) {
                input.seek(position)
                val small = input.readInt().toLong() and 0xFFFFFFFFL
                val name = ByteArray(4).also(input::readFully).toString(Charsets.ISO_8859_1)
                val size = when (small) {
                    0L -> input.length() - position
                    1L -> input.readLong()
                    else -> small
                }
                if (size < 8 || (position == 0L && name != "ftyp")) break
                if (name == "ftyp" || name == "moov") {
                    if (small == 1L || size > MAX_INDEX_BYTES || position + size > input.length()) break
                    input.seek(position)
                    val box = ByteArray(size.toInt()).also(input::readFully)
                    if (name == "ftyp") type = box else {
                        duration = mp4DurationMs((type ?: break) + box)
                        break
                    }
                }
                position += size
            }
            duration
        }
    } catch (e: java.io.IOException) {
        null
    }

    private const val LEAST_BYTES_PER_SECOND = 32_000L
    private const val MAX_INDEX_BYTES = 64L shl 20
}
