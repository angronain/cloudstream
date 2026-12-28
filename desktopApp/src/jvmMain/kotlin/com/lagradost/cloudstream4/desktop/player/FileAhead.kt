package com.lagradost.cloudstream4.desktop.player

import com.lagradost.cloudstream4.desktop.net.ConnectionBudget
import com.lagradost.cloudstream4.desktop.net.ContentRange
import com.lagradost.cloudstream4.desktop.net.SpeedTuner
import com.lagradost.cloudstream4.desktop.net.Use
import com.lagradost.cloudstream4.desktop.net.VpnGuard
import com.lagradost.cloudstream4.desktop.net.VpnOffException
import com.lagradost.cloudstream4.desktop.net.finish
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ConnectException
import java.util.concurrent.Executors
import kotlin.math.max

/**
 * The rest of a video file from where the player asked for it, loaded ahead of the player over several connections and
 * given to it in order. It starts from the answer to the player's own request, [first], which goes on alone where the
 * host sends no parts of files or wants one connection only. Without one it starts from what is loaded of [file] already.
 *
 * Usually it stops [WINDOW] blocks of [BLOCK] bytes ahead of the player, 32 MB. In a pause it goes on as long as there is
 * room in the [LoadedParts]. A seek is another request and so another one of these, the connections of the one before are
 * hung up on at once.
 */
internal class FileAhead(
    private val file: LoadedFile,
    firstCall: Call?,
    first: Response?,
    private val from: Long,
    private val transfer: ConnectionBudget.Transfer,
    private val usual: OkHttpClient,
    private val separate: OkHttpClient,
    private val budget: ConnectionBudget,
    private val isOver: () -> Boolean = { false },
) : AutoCloseable {
    /** One of [length] bytes that comes in, [filled] from the byte [from] on. A complete one goes to the parts of the file */
    private class Block(length: Int, val from: Int) {
        /** Only once something comes, a request may be for many */
        val bytes by lazy { ByteArray(length) }

        @Volatile
        var filled = from
        var owner: Run? = null
    }

    /** One request: the blocks from [index] up to [end], and on from there while they are free if it [goesOn] */
    private inner class Run(var index: Int, var end: Int, val goesOn: Boolean) {
        @Volatile
        var call: Call? = null

        @Volatile
        var isStopped = false

        /** It sent something, so the host accepts it */
        var isAnswered = false
        var slot: ConnectionBudget.Slot? = null

        @Volatile
        var progressAt = System.currentTimeMillis()

        fun stop() {
            isStopped = true
            call?.cancel()
        }
    }

    private val lock = Object()
    private val size = file.size
    private val blockCount = file.blockCount
    private val firstIndex = (from / BLOCK).toInt()
    private val firstByte = (from % BLOCK).toInt()
    private val blocks = HashMap<Int, Block>()
    private val runs = ArrayList<Run>()
    private val tuner = SpeedTuner(transfer.startWith)
    private var readIndex = firstIndex
    private var isRead = false
    private var hasRanges = true
    private var isDemoted = false
    private var hadCompany = false
    private var isLearned = false
    private var failures = 0
    private var notBefore = 0L
    private var failure: IOException? = null
    private var loaded = 0L

    /** The player waits for something that is not here */
    private var isWaitedFor = false

    /** How often in a row the host was left alone for a while because nothing came of it, see [AheadRules.restMs] */
    private var rests = 0

    /** Bytes per second one connection gives, for requests of a few seconds */
    private var perConnection = 0.0

    @Volatile
    private var isClosed = false

    init {
        file.parts.moveTo(firstIndex)
        file.readAt = from
        if (first != null) {
            var end = firstIndex + 1
            while (end < minOf(firstIndex + FIRST_RUN, blockCount) && !file.parts.has(end)) end++
            val run = Run(firstIndex, end, goesOn = true)
            run.call = firstCall
            synchronized(lock) { start(run, first) }
        }
    }

    private fun lengthOf(index: Int) = minOf(BLOCK.toLong(), size - index.toLong() * BLOCK).toInt()
    private fun startOf(index: Int) = if (index == firstIndex) firstByte else 0

    /** Waits for every byte and writes it to the player, until the end or until the player hangs up */
    fun copyTo(out: OutputStream) {
        var index = firstIndex
        var within = firstByte
        while (index < blockCount) {
            val (bytes, have) = await(index, within)
            out.write(bytes, within, have - within)
            budget.watching()
            within = have
            file.readAt = index.toLong() * BLOCK + within
            if (within == lengthOf(index)) {
                synchronized(lock) {
                    blocks.remove(index)
                    index++
                    within = 0
                    readIndex = index
                    if (!isDemoted) file.parts.moveTo(index)
                    // Looking for the index of the file the player only reads a little, that is not worth more connections
                    isRead = true
                    schedule()
                    lock.notifyAll()
                }
            }
        }
        out.flush()
    }

    /** The bytes of the block [index] and how many of them there are, more than [within] */
    private fun await(index: Int, within: Int): Pair<ByteArray, Int> {
        val since = System.currentTimeMillis()
        try {
            while (true) {
                synchronized(lock) {
                    if (isClosed || isOver()) throw IOException("The player moved on")
                    blocks[index]?.takeIf { it.filled > within && it.from <= within }?.let { return it.bytes to it.filled }
                }
                // Not under the lock, it may come from the disk
                file.parts.read(index, within)?.let { return it.bytes to it.until }
                synchronized(lock) {
                    // Unless it came in meanwhile
                    if (!file.parts.has(index, within)) {
                        isWaitedFor = true
                        failure?.let { throw it }
                        val now = System.currentTimeMillis()
                        if (now - since > STARVED_AFTER_MS) budget.starving()
                        // The host was left alone because nobody waited
                        if (rests > 0) {
                            rests = 0
                            failures = 0
                            notBefore = now + transfer.quietMs
                        }
                        hurry(index, now)
                        schedule()
                        lock.wait(100)
                    }
                }
            }
        } finally {
            synchronized(lock) { isWaitedFor = false }
        }
    }

    /** The player was paused or goes on, or there may be room for more */
    fun look() = synchronized(lock) {
        schedule()
        lock.notifyAll()
    }

    /** The player waits for a block whose connection went silent while others are open: some hosts stop the first one when there is a second */
    private fun hurry(index: Int, now: Long) {
        val run = blocks[index]?.owner ?: return
        if (!hadCompany || run.isStopped || now - run.progressAt < SILENT_MS) return
        // When all of them are silent it is the network
        if (runs.any { it !== run && it.progressAt - run.progressAt > SILENT_MS / 2 }) transfer.refused("one went silent")
        run.stop()
    }

    /** Only one connection goes on, for a player that asked for another place and may still read here */
    fun demote() = synchronized(lock) {
        isDemoted = true
        runs.sortedBy { it.index }.drop(1).forEach { it.stop() }
        blocks.entries.removeIf { (index, block) -> index > readIndex + 1 && block.owner == null }
    }

    override fun close() {
        synchronized(lock) {
            isClosed = true
            runs.forEach { it.stop() }
            blocks.clear()
            lock.notifyAll()
        }
        transfer.close()
    }

    // Everything from here to the loading runs under the lock

    private val isBusy: Boolean get() = hasRanges && !isDemoted && (isRead || goesFurther)
    private val wanted: Int get() = minOf(if (isBusy) tuner.target else 1, transfer.allowed)

    /** Bytes per second the host gives, 0 before that is known */
    private val speed: Double get() = max(tuner.speed, perConnection).let { if (it > 0) it.also { file.speed = it } else file.speed }

    /** If it goes on where it usually stops */
    private val goesFurther: Boolean get() = !isDemoted && file.pace.goesFurther(speed, file.need)

    /** Where it usually stops */
    private val near: Int get() = minOf(readIndex + WINDOW, blockCount)

    private fun isFree(index: Int) = index < blockCount && !file.parts.has(index, startOf(index)) &&
        blocks[index].let { it == null || it.owner == null && it.filled < lengthOf(index) }

    /** The first block from [index] on that nobody loads and that is not here */
    private fun nextFree(index: Int): Int {
        var next = index
        while (next < blockCount && !isFree(next)) next = max(next + 1, file.parts.nextMissing(next))
        return next
    }

    /** With [more] blocks before it that are about to be loaded too */
    private fun mayLoad(index: Int, more: Int = 0) = index < near ||
        index < blockCount && goesFurther && file.parts.hasRoom(index, BLOCK.toLong(), (blocks.size + more).toLong() * BLOCK)

    /** The next block to load, null while enough is here */
    private fun missing(): Int? = nextFree(readIndex).takeIf(::mayLoad)

    /** Starts requests for what is missing, as many as are worth it and as far as there is room */
    private fun schedule() {
        val now = System.currentTimeMillis()
        // Up to there it is needed soon, what comes after that is not worth keeping anyone waiting
        transfer.isPatient = !isWaitedFor && !isDemoted && isDone(near) && goesFurther
        val isFull = missing() == null
        if (isRead && !isDemoted && isLow()) budget.starving()
        fill(now, isFull)
        if (isBusy) {
            tuner.tick(now, loaded, runs.size, isHeldBack = isFull)
            if (tuner.isSettled != isLearned) {
                isLearned = tuner.isSettled
                if (isLearned) transfer.learn(tuner.target)
            }
        }
    }

    /** The player would soon have to wait, so downloads leave it the line */
    private fun isLow() = !isDone(minOf(readIndex + LOW, blockCount))

    /** If everything from the player until [index] is here */
    private fun isDone(index: Int): Boolean {
        val first = if (file.parts.has(readIndex, startOf(readIndex))) readIndex + 1 else readIndex
        return file.parts.nextMissing(first) >= index
    }

    private fun fill(now: Long, isFull: Boolean) {
        // Without a VPN nothing may load, so it is not even tried
        if (isClosed || failure != null || isFull || now < notBefore || rests > AheadRules.MOST_RESTS || VpnGuard.blocks(Use.Playback)) return
        while (runs.size < wanted) {
            val start = missing() ?: return
            // A single connection goes on to the end instead of asking again and again
            val alone = wanted == 1
            var end = start + 1
            if (!alone) while (end < start + runLength(isLater = start >= near) && (end < near || start >= near && mayLoad(end, end - start)) && isFree(end) && blocks[end] == null) end++
            val run = Run(start, end, goesOn = alone)
            if (runs.isNotEmpty()) {
                run.slot = transfer.oneMore { run.stop() } ?: return
                hadCompany = true
            }
            start(run, null)
        }
    }

    /** What is not needed soon is asked for in larger pieces, the host gets fewer requests that way */
    private fun runLength(isLater: Boolean) =
        if (isLater) (perConnection * SECONDS_PER_LATER_RUN / BLOCK).toInt().coerceIn(FIRST_RUN, LONGEST_LATER_RUN)
        else (perConnection * SECONDS_PER_RUN / BLOCK).toInt().coerceIn(FIRST_RUN, LONGEST_RUN)

    private fun start(run: Run, answer: Response?) {
        if (run.slot == null) run.slot = transfer.first { run.stop() }
        for (i in run.index until run.end) blocks.getOrPut(i) { newBlock(i) }.owner = run
        runs += run
        workers.execute { load(run, answer) }
    }

    private fun newBlock(index: Int) = Block(lengthOf(index), startOf(index))

    /** Takes the next block for a connection that goes on, false if another one has it or nothing is left */
    private fun next(run: Run): Boolean {
        while (run.index >= run.end) {
            if (!run.goesOn) return false
            val index = run.end
            if (index >= blockCount || isClosed || run.isStopped) return false
            // From here on it is loaded already
            if (file.parts.has(index)) return false
            // As with the player connected to the host directly, the connection waits while enough is loaded
            if (!mayLoad(index)) {
                run.progressAt = System.currentTimeMillis()
                lock.wait(1_000)
                continue
            }
            val block = blocks[index]
            val owner = block?.owner
            if (block != null && (block.filled > block.from || owner?.isAnswered == true)) return false
            // The other one got no answer yet, this one works
            owner?.stop()
            (block ?: newBlock(index).also { blocks[index] = it }).owner = run
            run.end++
        }
        return true
    }

    // On the threads of the workers

    private fun load(run: Run, given: Response?) {
        var error: Exception? = null
        var code = 0
        var retryAfter: Long? = null
        var isFinished = false
        var response = given
        var asked = given?.request
        try {
            if (response == null) {
                VpnGuard.require(Use.Playback)
                val start = synchronized(lock) { run.index.toLong() * BLOCK + (blocks[run.index]?.filled ?: throw IOException("closed")) }
                val last = if (run.goesOn) "" else "${minOf(run.end.toLong() * BLOCK, size) - 1}"
                val base = file.request.also { asked = it }
                val request = base.newBuilder().header("Range", "bytes=$start-$last").build()
                val call = (if (run.slot?.isFirst == true) usual else separate).newCall(request)
                run.call = call
                if (run.isStopped) throw IOException("stopped")
                response = call.execute()
                if (response.code != 206) {
                    code = response.code
                    retryAfter = ConnectionBudget.retryAfterMs(response)
                    throw IOException("HTTP $code")
                }
                val range = ContentRange.of(response)
                if (range == null || range.from != start || !file.isSame(response, range.size)) {
                    code = 200
                    throw IOException("Not the same file")
                }
                file.found(response)
            }
            isFinished = read(run, response.body.byteStream())
        } catch (e: Exception) {
            error = e
        } finally {
            response?.let { runCatching { run.call?.finish(it, isFinished) } }
            synchronized(lock) { ended(run, asked, error, code, retryAfter, isFinished) }
        }
    }

    /** True if everything it asked for came */
    private fun read(run: Run, input: InputStream): Boolean {
        var startedAt = System.nanoTime()
        var bytes = 0L
        var isFirst = true
        while (true) {
            val before = System.nanoTime()
            val block = synchronized(lock) {
                if (!next(run)) return run.index >= blockCount || !run.goesOn && !run.isStopped
                blocks[run.index] ?: return false
            }
            // It may have waited until more was wanted, which says nothing about the host
            startedAt += System.nanoTime() - before
            val length = lengthOf(run.index)
            while (block.filled < length) {
                if (run.isStopped || isClosed) return false
                if (VpnGuard.blocks(Use.Playback)) throw VpnOffException()
                val count = input.read(block.bytes, block.filled, minOf(length - block.filled, READ))
                if (count == -1) throw IOException("The connection ended early")
                bytes += count
                synchronized(lock) {
                    // Another connection took it over
                    if (block.owner !== run) return false
                    block.filled += count
                    loaded += count
                    failures = 0
                    rests = 0
                    if (block.filled == length) keep(run.index, block)
                    run.progressAt = System.currentTimeMillis()
                    if (isFirst) run.isAnswered = true
                    isFirst = false
                    val seconds = (System.nanoTime() - startedAt) / 1e9
                    if (seconds > 0.3) perConnection = bytes / seconds
                    lock.notifyAll()
                }
            }
            run.index++
        }
    }

    /** Under the lock: [block] is complete. Who reads somewhere else than the player does has to keep it here */
    private fun keep(index: Int, block: Block) {
        if (isClosed || isDemoted) return
        file.parts.put(index, block.bytes, block.from, block.filled, isExtra = file.pace.isPaused || index >= readIndex + WINDOW)
        blocks.remove(index)
    }

    private fun ended(run: Run, asked: Request?, error: Exception?, code: Int, retryAfter: Long?, isFinished: Boolean) {
        runs -= run
        blocks.values.forEach { if (it.owner === run) it.owner = null }
        blocks.values.removeIf { it.owner == null && it.filled == it.from }
        val isFirst = run.slot?.isFirst != false
        run.slot?.close()
        val now = System.currentTimeMillis()
        // Hung up on by the app itself, or done
        if (!isClosed && !run.isStopped && !isFinished && error != null) {
            val isRenewed = code in EXPIRED && asked != null && file.renew(asked)
            when {
                VpnGuard.blocks(Use.Playback) -> notBefore = now + 500
                code == 200 -> hasRanges = false
                isRenewed -> notBefore = maxOf(notBefore, now + 300)
                code != 0 && ConnectionBudget.isRefusal(code) && (!isFirst || runs.isNotEmpty() || ConnectionBudget.isBusy(code)) -> transfer.refused("HTTP $code", retryAfter)
                !run.isAnswered && code == 0 && !isFirst && error is ConnectException -> transfer.refused("no connection")
                code == 0 && !isFirst -> tuner.lostOne(now)
            }
            if (!isRenewed && !VpnGuard.blocks(Use.Playback)) {
                failures++
                val quiet = transfer.quietMs
                notBefore = maxOf(notBefore, now + 300L * failures, now + quiet)
                // While another connection still loads there is no reason to give up
                val isHopeless = failures > MOST_FAILURES || quiet > LONGEST_WAIT_MS || !hasRanges || code in 400..499 && !ConnectionBudget.isBusy(code) && failures > 1
                if (isHopeless && runs.isEmpty()) {
                    if (isWaitedFor || !hasRanges) failure = error as? IOException ?: IOException(error)
                    // The network may be gone for a while, as when the computer sleeps, and there is enough to play until then
                    else {
                        notBefore = maxOf(notBefore, now + AheadRules.restMs(rests++))
                        failures = 0
                    }
                }
            }
        }
        schedule()
        lock.notifyAll()
    }

    companion object {
        const val BLOCK = 256 * 1024
        const val WINDOW = 128

        /** 4 MB, about five seconds of a good picture */
        private const val LOW = 16
        private const val READ = 32 * 1024
        private const val FIRST_RUN = 2
        private const val LONGEST_RUN = 24
        private const val SECONDS_PER_RUN = 3.0
        private const val LONGEST_LATER_RUN = 128
        private const val SECONDS_PER_LATER_RUN = 20.0
        private const val MOST_FAILURES = 5
        private const val STARVED_AFTER_MS = 150L
        private const val SILENT_MS = 5_000L
        private const val LONGEST_WAIT_MS = 15_000L

        /** What hosts say about an address that is too old */
        private val EXPIRED = setOf(401, 403, 404, 410)

        /** Less than this is not worth more than one connection */
        const val LEAST_BYTES = 4L shl 20

        val workers = Executors.newCachedThreadPool { Thread(it, "Load ahead").apply { isDaemon = true } }
    }
}
