package com.lagradost.cloudstream4.desktop.downloads

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/** Which bytes of a file are there, as ranges from the first to behind the last */
internal class DoneRanges(ranges: List<LongRange> = emptyList()) {
    /** In order, never touching each other. The end of a [LongRange] belongs to it */
    var ranges: List<LongRange> = emptyList()
        private set
    val bytes: Long get() = ranges.sumOf { it.last - it.first + 1 }

    init {
        ranges.forEach { add(it.first, it.last + 1) }
    }

    fun add(from: Long, until: Long) {
        if (until <= from) return
        val (touching, others) = ranges.partition { it.first <= until && it.last + 1 >= from }
        val merged = minOf(from, touching.minOfOrNull { it.first } ?: from)..maxOf(until - 1, touching.maxOfOrNull { it.last } ?: 0)
        ranges = (others + listOf(merged)).sortedBy { it.first }
    }

    /** What is missing of a file of [size] bytes */
    fun gaps(size: Long): List<LongRange> {
        val starts = listOf(0L) + ranges.map { it.last + 1 }
        val ends = ranges.map { it.first } + size
        return starts.zip(ends).filter { (from, until) -> from < until }.map { (from, until) -> from until until }
    }

    /** How much is there without a hole, null if there is something behind a hole */
    fun wholeUntil(): Long? = when {
        ranges.isEmpty() -> 0L
        ranges.size == 1 && ranges[0].first == 0L -> ranges[0].last + 1
        else -> null
    }
}

/**
 * An unfinished download that several connections write to at once, so it can have holes. It is kept next to the video as
 * "name.mp4.parts", and which bytes are there in "name.mp4.parts.map". The map only ever names bytes that were on the
 * disk before it was written, so after a crash some are loaded again and none are missing. As soon as there is no hole the
 * file becomes the "name.mp4.part" it would be with one connection, only from that a video is made.
 */
internal class PartsFile private constructor(private val target: File, val size: Long, private val done: DoneRanges) : AutoCloseable {
    private val channel = FileChannel.open(dataOf(target).toPath(), StandardOpenOption.WRITE)

    val bytes: Long get() = synchronized(done) { done.bytes }
    val gaps: List<LongRange> get() = synchronized(done) { done.gaps(size) }

    fun write(position: Long, bytes: ByteArray, count: Int) {
        val buffer = ByteBuffer.wrap(bytes, 0, count)
        var at = position
        while (buffer.hasRemaining()) at += channel.write(buffer, at)
        synchronized(done) { done.add(position, position + count) }
    }

    /** Notes what is there, once it is on the disk for sure */
    fun save() {
        val ranges = synchronized(done) { done.ranges }
        channel.force(false)
        write(target, size, ranges)
    }

    /** Saves and turns into the usual kind of unfinished file where there is no hole */
    override fun close() {
        save()
        channel.close()
        val whole = done.wholeUntil() ?: return
        // Zeros can be behind it, or what came in after the last save
        FileChannel.open(dataOf(target).toPath(), StandardOpenOption.WRITE).use { if (it.size() > whole) it.truncate(whole) }
        move(dataOf(target), partOf(target))
        mapOf(target).delete()
    }

    companion object {
        fun partOf(target: File) = File(target.path + ".part")
        private fun dataOf(target: File) = File(target.path + ".parts")
        private fun mapOf(target: File) = File(target.path + ".parts.map")
        private fun newMapOf(target: File) = File(target.path + ".parts.map.new")

        /** The one an earlier download of [size] bytes left, null if there is none that can be trusted */
        fun open(target: File, size: Long): PartsFile? = read(target)?.takeIf { it.first == size }?.let { PartsFile(target, size, it.second) }

        /** How much is there of an unfinished download, of either kind */
        fun bytesOf(target: File): Long = read(target)?.second?.bytes ?: partOf(target).length()

        /** Goes on with the first [have] bytes of the usual unfinished file, none for a new one */
        fun create(target: File, size: Long, have: Long): PartsFile {
            val data = dataOf(target)
            data.delete()
            val done = DoneRanges().apply { add(0, have) }
            // The map first: without its data it is ignored, data without a map would be lost
            write(target, size, done.ranges)
            if (have > 0) move(partOf(target), data) else {
                partOf(target).delete()
                // Windows fills holes with zeros at once unless it is told that there are going to be some
                FileChannel.open(data.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, StandardOpenOption.SPARSE).close()
            }
            return PartsFile(target, size, done)
        }

        fun delete(target: File) {
            mapOf(target).delete()
            newMapOf(target).delete()
            dataOf(target).delete()
        }

        private fun write(target: File, size: Long, ranges: List<LongRange>) {
            val text = (listOf("$size") + ranges.map { "${it.first} ${it.last}" } + END).joinToString("\n")
            val new = newMapOf(target)
            FileChannel.open(new.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use {
                val buffer = ByteBuffer.wrap(text.toByteArray())
                while (buffer.hasRemaining()) it.write(buffer)
                it.force(true)
            }
            move(new, mapOf(target))
        }

        private fun read(target: File): Pair<Long, DoneRanges>? {
            val data = dataOf(target)
            if (!data.exists()) return null
            return try {
                val lines = mapOf(target).readLines()
                val size = lines.first().toLong()
                if (lines.last() != END) return null
                val ranges = lines.drop(1).dropLast(1).map { line -> line.split(' ').let { it[0].toLong()..it[1].toLong() } }
                if (ranges.any { it.isEmpty() || it.first < 0 || it.last >= size || it.last >= data.length() }) null else size to DoneRanges(ranges)
            } catch (_: IOException) {
                null
            } catch (_: RuntimeException) {
                null
            }
        }

        private fun move(from: File, to: File) {
            try {
                Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        }

        private const val END = "end"
    }
}

/** Shares what is missing of a file out among connections. Not safe for several threads by itself */
internal class PartsPlan(gaps: List<LongRange>) {
    /** What one connection loads, from [position] on. [until] comes closer when another one takes the rest over */
    class Region(@Volatile var position: Long, @Volatile var until: Long) {
        /** The host sends it, so nobody else needs to try */
        @Volatile
        var isAnswered = false
        val left: Long get() = until - position
    }

    private val free = gaps.map { Region(it.first, it.last + 1) }.toMutableList()
    private val taken = ArrayList<Region>()

    val isComplete: Boolean get() = free.isEmpty() && taken.isEmpty()
    val hasFree: Boolean get() = free.isNotEmpty()

    /** Something nobody loads yet, or the second half of what has the most left. Null if that is not worth a connection */
    fun take(): Region? {
        free.sortBy { it.position }
        val region = free.removeFirstOrNull() ?: run {
            val largest = taken.filter { it.isAnswered }.maxByOrNull { it.left }?.takeIf { it.left >= 2 * LEAST_BYTES } ?: return null
            val middle = largest.position + largest.left / 2
            Region(middle, largest.until).also { largest.until = middle }
        }
        return region.also { taken += it }
    }

    /** The connection of [region] is done or broke, what it did not load is there for another one */
    fun release(region: Region) {
        if (!taken.remove(region) || region.left <= 0) return
        free += Region(region.position, region.until)
    }

    /**
     * A connection that is sent the whole rest came to the end of [region]: it goes on right behind it if nobody else is
     * getting that yet. Returns whose place it took, or itself if nobody's, null if it is over.
     */
    fun goOn(region: Region): Region? {
        val next = free.firstOrNull { it.position == region.until } ?: taken.firstOrNull { it.position == region.until && !it.isAnswered && it !== region } ?: return null
        val wasTaken = taken.remove(next)
        free -= next
        region.until = next.until
        return if (wasTaken) next else region
    }

    companion object {
        /** Below that the time to connect is more than what is won */
        const val LEAST_BYTES = 4L shl 20
    }
}
