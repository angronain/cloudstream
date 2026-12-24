package com.lagradost.cloudstream4.desktop.player.preview

import java.io.Closeable

/** What a preview picture is made from */
internal sealed interface PreviewClip {
    /** A tiny video of a single key frame. [demux] is what VLC should take it for, null lets it find out. */
    class Video(val bytes: ByteArray, val demux: String? = null) : PreviewClip

    /** An image, of which the picture is one of [columns] by [rows] tiles */
    class Tile(val bytes: ByteArray, val columns: Int, val rows: Int, val index: Int) : PreviewClip
}

/** A place in the video there can be a picture of. The same [id] is always the same picture. */
internal class PreviewSpot(val id: Long, val load: () -> PreviewClip)

/**
 * Finds key frames in one kind of video. Only what a picture needs is read: the index once, then the key frame itself,
 * so VLC never opens the stream a second time and has a single frame to decode. Everything blocks and throws when it fails.
 */
internal interface PreviewSource : Closeable {
    fun spotAt(timeMs: Long): PreviewSpot

    override fun close() = Unit
}

/** The index of the time closest to [timeMs] in the sorted [times], which are not empty */
internal fun closest(times: LongArray, timeMs: Long): Int {
    val found = times.binarySearch(timeMs)
    if (found >= 0) return found
    val after = -found - 1
    return when {
        after == 0 -> 0
        after == times.size -> times.size - 1
        timeMs - times[after - 1] <= times[after] - timeMs -> after - 1
        else -> after
    }
}

/** The source for a whole file, known by its first bytes since names and types are often wrong */
internal fun fileSource(bytes: PreviewBytes, sizeIfLocal: Long?, lengthMs: Long): PreviewSource {
    val start = bytes.read(0, 1024, ahead = 64 * 1024)
    fun isType(vararg types: String) = start.size > 8 && String(start, 4, 4, Charsets.ISO_8859_1) in types
    return when {
        start.size > 4 && start.u32(0) == 0x1A45DFA3L -> MkvFrames(bytes)
        isType("ftyp", "styp", "moov", "free", "skip", "wide", "mdat") -> Mp4Frames(bytes, local = sizeIfLocal != null)
        // Without an index the place is searched for, which takes too many requests on the network
        TsFrames.syncIn(start) != null && sizeIfLocal != null -> TsFile(bytes, sizeIfLocal, lengthMs)
        else -> throw PreviewUnsupported("no index to find pictures with")
    }
}
