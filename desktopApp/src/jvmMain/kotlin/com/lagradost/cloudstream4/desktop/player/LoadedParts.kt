package com.lagradost.cloudstream4.desktop.player

import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.desktop.data.AppLog
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.util.BitSet

/**
 * What is loaded of the video that is open, played already or not yet. What is needed soonest is in memory, and once a
 * pause loaded more than fits there the rest is in one file on the disk. Parts move between the two by themselves, and
 * whoever asks for one gets it either way.
 *
 * The file is temporary: the system deletes it when it is closed, also if the app crashes. On macOS and Linux it has no
 * name from the start.
 */
internal class LoadedParts(
    /** Where the file goes, null keeps everything in memory */
    private val folder: File?,
    /** How large it may get at most, how large it does get depends on the disk */
    private val chosenDisk: Long,
    /** For memory next to a file, and without one */
    private val memory: Long,
    private val memoryAlone: Long,
    private val freeBytes: (File) -> Long = File::getUsableSpace,
) : AutoCloseable {
    /** [bytes] from [from] until [until] are of the video */
    class Loaded(val bytes: ByteArray, val until: Int, val contentType: String?)

    class Part internal constructor(internal val reel: Reel, internal val index: Int, val from: Int, val until: Int, internal var bytes: ByteArray?, val isExtra: Boolean, val contentType: String?) {
        /** Where it is in the file, also while it is in memory as well */
        internal var slots: IntArray? = null

        /** Reads and writes that go on, the slots are only free after them */
        internal var busy = 0
        internal var isGone = false
        val size: Int get() = until
    }

    /** One file, or one playlist: numbered parts of which the player is at one */
    inner class Reel(
        /** How many parts there are in all */
        @Volatile private var count: Int,
        /** So many from the player on are never given up, they were loaded because they are needed now */
        private val window: Int,
        private val keepsPlayed: Boolean = true,
    ) : AutoCloseable {
        private var at = 0
        internal val parts = HashMap<Int, Part>()

        /** The parts that are here from their start */
        private val whole = BitSet()
        private var isClosed = false

        fun has(index: Int, within: Int = 0): Boolean = synchronized(lock) { parts[index].let { it != null && within in it.from until it.until } }

        /** The first one from [index] on that is not here */
        fun nextMissing(index: Int): Int = synchronized(lock) { whole.nextClearBit(index) }

        /** The player is at [index] now */
        fun moveTo(index: Int): Unit = synchronized(lock) {
            at = index
            if (!keepsPlayed) parts.keys.filter { it < index }.forEach { drop(parts.getValue(it)) }
            trim()
            if (diskSlots > 0) lock.notifyAll()
        }

        fun grow(count: Int) {
            this.count = count
        }

        /** Takes over [bytes]. [isExtra] ones were loaded in a pause and are worth a file, without one the others are only kept while there is memory */
        fun put(index: Int, bytes: ByteArray, from: Int, until: Int, isExtra: Boolean, contentType: String? = null): Unit = synchronized(lock) {
            if (isClosed || this@LoadedParts.isClosed || until <= from) return
            parts[index]?.let { if (it.from <= from) return else drop(it) }
            val part = Part(this, index, from, until, bytes, isExtra, contentType)
            parts[index] = part
            if (isExtra) hadExtra = true
            if (from == 0) whole.set(index)
            inMemory += part
            memoryBytes += bytes.size
            trim()
            startKeeper()
            lock.notifyAll()
        }

        /** The part [index] if it is here and has the byte [within]. May read the disk. */
        fun read(index: Int, within: Int = 0): Loaded? {
            val (part, slots) = synchronized(lock) {
                val part = parts[index]?.takeIf { within in it.from until it.until } ?: return null
                part.bytes?.let { return Loaded(it, part.until, part.contentType) }
                val slots = part.slots ?: return null
                part.busy++
                part to slots
            }
            return fetch(part, slots)?.let { Loaded(it, part.until, part.contentType) }
        }

        /**
         * If a part of [size] bytes at [index] could be kept with [onTheWay] more to come: there is room, or something that
         * matters less is in the way.
         */
        fun hasRoom(index: Int, size: Long, onTheWay: Long): Boolean = synchronized(lock) {
            if (isClosed) return false
            val cost = AheadRules.cost(index, at, count)
            val coming = memoryBytes + onTheWay + size
            if (coming <= memoryLimit) return true
            fun others(parts: Iterable<Part>) = parts.sumOf { if (costOf(it) > cost) it.size.toLong() else 0L }
            if (diskLimit <= 0) return others(inMemory) >= coming - memoryLimit
            // The disk does not keep up with the network
            if (memoryBytes > memoryLimit + BACKLOG) return false
            val free = diskLimit - (diskSlots - freeSlots.cardinality()).toLong() * SLOT
            return free >= coming - memoryLimit || others(reels.flatMap { it.parts.values }) >= coming - memoryLimit
        }

        /** The numbers of the parts that are here, without the holes */
        fun ranges(): List<IntRange> = synchronized(lock) {
            buildList {
                var from = whole.nextSetBit(0)
                while (from >= 0) {
                    val until = whole.nextClearBit(from)
                    add(from until until)
                    from = whole.nextSetBit(until)
                }
            }
        }

        fun bytes(range: IntRange): Long = synchronized(lock) { range.sumOf { parts[it]?.size?.toLong() ?: 0L } }

        val bytes: Long get() = synchronized(lock) { parts.values.sumOf { it.size.toLong() } }

        fun clear(): Unit = synchronized(lock) { parts.values.toList().forEach(::drop) }

        override fun close(): Unit = synchronized(lock) {
            clear()
            isClosed = true
            reels -= this
        }

        // Under the lock

        internal fun costOf(index: Int) = if (index in at until at + window) -1.0 else AheadRules.cost(index, at, count)
        internal fun remove(index: Int) {
            parts -= index
            whole.clear(index)
        }

        /** The next part that is only on the disk and that the player gets to soon */
        internal fun toFetch(most: Long): Part? {
            var ahead = 0L
            var index = at
            while (ahead < most) {
                val part = parts[index++] ?: return null
                if (part.bytes == null && part.busy == 0) return part
                ahead += part.size
            }
            return null
        }

        internal fun onDiskOnly(): List<Part> = parts.values.filter { it.bytes == null && it.busy == 0 }
    }

    private val lock = Object()
    private val reels = ArrayList<Reel>()
    private val inMemory = LinkedHashSet<Part>()
    private var memoryBytes = 0L
    private var isClosed = false

    private var channel: FileChannel? = null
    private var diskSlots = 0

    /** Something was loaded in a pause */
    private var hadExtra = false
    private val freeSlots = BitSet()
    private var diskLimit = 0L
    private var diskIsOver = folder == null || chosenDisk <= 0
    private var lookedAt = 0L
    private var keeper: Thread? = null

    /** Called about once a second, and when there is room again. Never under a lock of this. */
    @Volatile
    var onRoom: () -> Unit = {}

    private val memoryLimit: Long get() = if (diskLimit > 0) memory else memoryAlone

    init {
        look()
    }

    fun reel(count: Int, window: Int, keepsPlayed: Boolean = true): Reel = synchronized(lock) {
        Reel(count, window, keepsPlayed).also { if (isClosed) it.close() else reels += it }
    }

    /** Bytes in memory now, for tests and measurements */
    val inMemoryBytes: Long get() = synchronized(lock) { memoryBytes }

    /** What the file takes on the disk */
    val onDiskBytes: Long get() = synchronized(lock) { diskSlots.toLong() * SLOT }

    override fun close(): Unit = synchronized(lock) {
        if (isClosed) return
        reels.toList().forEach { it.close() }
        isClosed = true
        if (diskSlots > 0) AppLog.log("Player: ${diskSlots.toLong() * SLOT shr 20} MB that were loaded ahead are deleted")
        // Which deletes the file
        runCatching { channel?.close() }
        channel = null
        diskSlots = 0
        lock.notifyAll()
    }

    // Under the lock

    private fun costOf(part: Part) = part.reel.costOf(part.index)

    /** Without a longer pause the disk is never used, after one everything that was there stays for going back */
    private val Part.isWorthWriting: Boolean get() = diskLimit > 0 && (isExtra || hadExtra)

    private fun drop(part: Part) {
        part.isGone = true
        part.reel.remove(part.index)
        forget(part)
        if (part.busy == 0) release(part)
    }

    private fun forget(part: Part) {
        val bytes = part.bytes ?: return
        part.bytes = null
        inMemory -= part
        memoryBytes -= bytes.size
    }

    private fun release(part: Part) {
        part.slots?.forEach { if (it < diskSlots) freeSlots.set(it) }
        part.slots = null
    }

    private fun lastNeeded(parts: Iterable<Part>): Part? = parts.filter { it.busy == 0 }.maxByOrNull(::costOf)?.takeIf { costOf(it) >= 0 }

    /** Makes room in memory as far as that needs no writing, the keeper does the rest */
    private fun trim() {
        while (memoryBytes > memoryLimit) {
            val part = lastNeeded(inMemory) ?: return
            when {
                part.slots != null -> forget(part)
                part.isWorthWriting -> return
                else -> drop(part)
            }
        }
    }

    private fun startKeeper() {
        if (keeper != null || isClosed || memoryAlone <= 0) return
        keeper = Thread(::keep, "Loaded parts").apply {
            isDaemon = true
            start()
        }
    }

    /** Slots for [part], which is given up itself if everything on the disk is needed sooner */
    private fun slotsFor(part: Part): IntArray? {
        val count = (part.size + SLOT - 1) / SLOT
        while (freeSlots.cardinality() < count) {
            val more = count - freeSlots.cardinality()
            if ((diskSlots + more).toLong() * SLOT <= diskLimit) {
                freeSlots.set(diskSlots, diskSlots + more)
                diskSlots += more
                break
            }
            val other = lastNeeded(reels.flatMap { it.onDiskOnly() })
            if (other == null || costOf(other) <= costOf(part)) return null
            drop(other)
        }
        return IntArray(count) { freeSlots.nextSetBit(0).also(freeSlots::clear) }
    }

    /** Looks at the disk now and then, others use it too */
    private fun look() {
        val folder = folder ?: return
        val now = System.nanoTime() / 1_000_000
        if (diskIsOver || lookedAt != 0L && now - lookedAt < LOOK_MS) return
        lookedAt = now
        val free = runCatching { generateSequence(folder) { it.parentFile }.first { it.exists() }.let(freeBytes) }.getOrDefault(0L)
        synchronized(lock) {
            diskLimit = AheadRules.disk(chosenDisk, free, diskSlots.toLong() * SLOT)
            if (diskSlots > 0 && AheadRules.mustGiveBack(free)) leaveDisk("it is nearly full")
        }
    }

    /** Goes on with what is in memory */
    private fun leaveDisk(why: String) {
        if (diskIsOver) return
        AppLog.log("Player: nothing more is loaded ahead to the disk, $why")
        diskIsOver = true
        diskLimit = 0
        reels.toList().forEach { reel -> reel.onDiskOnly().forEach { drop(it) } }
        inMemory.forEach { it.slots = null }
        diskSlots = 0
        freeSlots.clear()
        // Whoever still reads gets an error and loads it again
        runCatching { channel?.close() }
        channel = null
        trim()
    }

    // On the thread of the keeper

    private fun keep() {
        var toldAt = 0L
        while (true) {
            var isRoomier = false
            try {
                look()
                isRoomier = move()
            } catch (e: Exception) {
                logError(e)
            }
            val now = System.nanoTime() / 1_000_000
            if (isRoomier || now - toldAt >= TELL_MS) {
                toldAt = now
                runCatching { onRoom() }.onFailure { logError(it) }
            }
            synchronized(lock) {
                if (isClosed) return
                if (!isRoomier) lock.wait(TELL_MS)
            }
        }
    }

    /** Takes one part from the disk or to it, false if everything is where it should be */
    private fun move(): Boolean {
        val coming = synchronized(lock) {
            if (diskSlots == 0 || memoryBytes > memoryLimit) null
            else reels.firstNotNullOfOrNull { it.toFetch(memoryLimit / 2) }?.let { part -> part.slots?.let { part to it } }?.also { it.first.busy++ }
        }
        if (coming != null) return fetch(coming.first, coming.second) != null
        val (going, bytes, slots) = synchronized(lock) {
            trim()
            if (memoryBytes <= memoryLimit) return false
            val part = lastNeeded(inMemory) ?: return false
            val slots = if (part.isWorthWriting) slotsFor(part) else null
            if (slots == null) {
                drop(part)
                return true
            }
            part.slots = slots
            part.busy++
            Triple(part, part.bytes!!, slots)
        }
        val error = runCatching { write(slots, bytes, going.until) }.exceptionOrNull()
        synchronized(lock) {
            going.busy--
            if (going.isGone) release(going)
            else if (error != null) {
                release(going)
                if (!isClosed) leaveDisk("writing failed: ${error.message}")
            } else trim()
        }
        return true
    }

    // Without the lock

    /** Reads [part], which was made busy for it, back into memory */
    private fun fetch(part: Part, slots: IntArray): ByteArray? {
        val bytes = ByteArray(part.until)
        val error = runCatching { read(slots, bytes) }.exceptionOrNull()
        synchronized(lock) {
            part.busy--
            if (error != null) {
                if (!part.isGone) drop(part)
                if (!isClosed && !diskIsOver) leaveDisk("reading failed: ${error.message}")
                return null
            }
            if (part.isGone) {
                if (part.busy == 0) release(part)
            } else if (part.bytes == null) {
                part.bytes = bytes
                inMemory += part
                memoryBytes += bytes.size
                trim()
            }
        }
        return bytes
    }

    private fun open(): FileChannel = synchronized(lock) {
        if (isClosed || diskIsOver) throw IOException("closed")
        channel ?: run {
            folder!!.mkdirs()
            val file = File.createTempFile(PREFIX, null, folder)
            // Written by nobody else, and gone with the app however it ends
            FileChannel.open(file.toPath(), StandardOpenOption.READ, StandardOpenOption.WRITE, StandardOpenOption.DELETE_ON_CLOSE)
        }.also { channel = it }
    }

    // A slot at a time: Java keeps a buffer as large as the largest read or write for each thread

    private fun write(slots: IntArray, bytes: ByteArray, until: Int) {
        val channel = open()
        slots.forEachIndexed { i, slot ->
            val buffer = ByteBuffer.wrap(bytes, i * SLOT, minOf(SLOT, until - i * SLOT))
            var at = slot.toLong() * SLOT
            while (buffer.hasRemaining()) at += channel.write(buffer, at)
        }
    }

    private fun read(slots: IntArray, bytes: ByteArray) {
        val channel = open()
        slots.forEachIndexed { i, slot ->
            val buffer = ByteBuffer.wrap(bytes, i * SLOT, minOf(SLOT, bytes.size - i * SLOT))
            var at = slot.toLong() * SLOT
            while (buffer.hasRemaining()) {
                val count = channel.read(buffer, at)
                if (count < 0) throw EOFException("The file is shorter")
                at += count
            }
        }
    }

    companion object {
        const val SLOT = 256 * 1024
        private const val PREFIX = "loaded"

        /** Parts that wait for the disk may take this much more memory */
        private const val BACKLOG = 32L shl 20
        private const val LOOK_MS = 2_000L
        private const val TELL_MS = 1_000L

        /** What is left when the computer itself went off, everything else the system deletes */
        fun deleteLeftovers(folder: File) {
            folder.listFiles { file -> file.name.startsWith(PREFIX) }?.forEach { it.delete() }
        }
    }
}
