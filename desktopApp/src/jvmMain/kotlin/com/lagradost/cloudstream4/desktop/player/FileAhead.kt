package com.lagradost.cloudstream4.desktop.player

import com.lagradost.cloudstream4.desktop.net.ConnectionBudget
import com.lagradost.cloudstream4.desktop.net.ContentRange
import com.lagradost.cloudstream4.desktop.net.SpeedTuner
import com.lagradost.cloudstream4.desktop.net.Use
import com.lagradost.cloudstream4.desktop.net.VpnGuard
import com.lagradost.cloudstream4.desktop.net.VpnOffException
import com.lagradost.cloudstream4.desktop.net.finish
import com.lagradost.cloudstream4.desktop.net.isSameFile
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ConnectException
import java.util.concurrent.Executors

/**
 * The rest of a video file from where the player asked for it, loaded ahead of the player over several connections and
 * given to it in order. It starts from the answer to the player's own request, [first], which goes on alone where the
 * host sends no parts of files or wants one connection only.
 *
 * What is loaded and not played yet never takes more than [WINDOW] blocks of [BLOCK] bytes, 32 MB. A seek is another
 * request and so another one of these, the connections of the one before are hung up on at once.
 */
internal class FileAhead(
    private val firstCall: Call,
    private val first: Response,
    private val from: Long,
    private val size: Long,
    private val transfer: ConnectionBudget.Transfer,
    private val usual: OkHttpClient,
    private val separate: OkHttpClient,
    private val budget: ConnectionBudget,
    private val isOver: () -> Boolean = { false },
) : AutoCloseable {
    private class Block(val bytes: ByteArray) {
        @Volatile
        var filled = 0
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
    private val total = size - from
    private val blockCount = ((total + BLOCK - 1) / BLOCK).toInt()
    private val blocks = HashMap<Int, Block>()
    private val runs = ArrayList<Run>()
    private val tuner = SpeedTuner(transfer.startWith)
    private var readIndex = 0
    private var isRead = false
    private var hasRanges = true
    private var isDemoted = false
    private var hadCompany = false
    private var isLearned = false
    private var failures = 0
    private var notBefore = 0L
    private var failure: IOException? = null
    private var loaded = 0L

    /** Bytes per second one connection gives, for requests of a few seconds */
    private var perConnection = 0.0

    @Volatile
    private var isClosed = false

    init {
        val run = Run(0, minOf(FIRST_RUN, blockCount), goesOn = true)
        run.call = firstCall
        synchronized(lock) { start(run, first) }
    }

    private fun lengthOf(index: Int) = minOf(BLOCK.toLong(), total - index.toLong() * BLOCK).toInt()

    /** Waits for every byte and writes it to the player, until the end or until the player hangs up */
    fun copyTo(out: OutputStream) {
        var index = 0
        var within = 0
        while (index < blockCount) {
            val block = await(index, within)
            val have = block.filled
            out.write(block.bytes, within, have - within)
            budget.watching()
            within = have
            if (within == lengthOf(index)) {
                synchronized(lock) {
                    blocks.remove(index)
                    index++
                    within = 0
                    readIndex = index
                    // Looking for the index of the file the player only reads a little, that is not worth more connections
                    isRead = true
                    schedule()
                    lock.notifyAll()
                }
            }
        }
        out.flush()
    }

    private fun await(index: Int, within: Int): Block {
        val since = System.currentTimeMillis()
        synchronized(lock) {
            while (true) {
                failure?.let { throw it }
                if (isClosed || isOver()) throw IOException("The player moved on")
                blocks[index]?.takeIf { it.filled > within }?.let { return it }
                val now = System.currentTimeMillis()
                if (now - since > STARVED_AFTER_MS) budget.starving()
                hurry(index, now)
                schedule()
                lock.wait(100)
            }
        }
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

    private val wanted: Int get() = if (hasRanges && isRead && !isDemoted) minOf(tuner.target, transfer.allowed) else 1

    private fun isFree(index: Int) = index < blockCount && blocks[index].let { it == null || it.owner == null && it.filled < lengthOf(index) }

    /** Starts requests for what is missing, as many as are worth it and as far as there is room */
    private fun schedule() {
        val now = System.currentTimeMillis()
        val isFull = (readIndex until minOf(readIndex + WINDOW, blockCount)).none(::isFree)
        if (isRead && !isDemoted && isLow()) budget.starving()
        fill(now, isFull)
        if (isRead && hasRanges && !isDemoted) {
            tuner.tick(now, loaded, runs.size, isHeldBack = isFull)
            if (tuner.isSettled != isLearned) {
                isLearned = tuner.isSettled
                if (isLearned) transfer.learn(tuner.target)
            }
        }
    }

    /** The player would soon have to wait, so downloads leave it the line */
    private fun isLow() = (readIndex until minOf(readIndex + LOW, blockCount)).any { index -> (blocks[index]?.filled ?: 0) < lengthOf(index) }

    private fun fill(now: Long, isFull: Boolean) {
        if (isClosed || failure != null || isFull || now < notBefore) return
        while (runs.size < wanted) {
            val start = (readIndex until minOf(readIndex + WINDOW, blockCount)).firstOrNull(::isFree) ?: return
            // A single connection goes on to the end instead of asking again and again
            val alone = wanted == 1
            var end = start + 1
            if (!alone) while (end < start + runLength() && end < readIndex + WINDOW && isFree(end) && blocks[end] == null) end++
            val run = Run(start, end, goesOn = alone)
            if (runs.isNotEmpty()) {
                run.slot = transfer.oneMore { run.stop() } ?: return
                hadCompany = true
            }
            start(run, null)
        }
    }

    private fun runLength() = (perConnection * SECONDS_PER_RUN / BLOCK).toInt().coerceIn(FIRST_RUN, LONGEST_RUN)

    private fun start(run: Run, answer: Response?) {
        if (run.slot == null) run.slot = transfer.first { run.stop() }
        for (i in run.index until run.end) blocks.getOrPut(i) { Block(ByteArray(lengthOf(i))) }.owner = run
        runs += run
        workers.execute { load(run, answer) }
    }

    /** Takes the next block for a connection that goes on, false if another one has it or nothing is left */
    private fun next(run: Run): Boolean {
        while (run.index >= run.end) {
            if (!run.goesOn) return false
            val index = run.end
            if (index >= blockCount || isClosed || run.isStopped) return false
            // As with the player connected to the host directly, the connection waits while enough is loaded
            if (index >= readIndex + WINDOW) {
                run.progressAt = System.currentTimeMillis()
                lock.wait(1_000)
                continue
            }
            val block = blocks[index]
            val owner = block?.owner
            if (block != null && (block.filled > 0 || owner?.isAnswered == true)) return false
            // The other one got no answer yet, this one works
            owner?.stop()
            (block ?: Block(ByteArray(lengthOf(index))).also { blocks[index] = it }).owner = run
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
        try {
            if (response == null) {
                VpnGuard.require(Use.Playback)
                val start = synchronized(lock) { from + run.index.toLong() * BLOCK + (blocks[run.index]?.filled ?: throw IOException("closed")) }
                val last = if (run.goesOn) "" else "${minOf(from + run.end.toLong() * BLOCK, size) - 1}"
                val request = first.request.newBuilder().header("Range", "bytes=$start-$last").build()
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
                if (range == null || range.from != start || range.size != size || !first.isSameFile(response)) {
                    code = 200
                    throw IOException("Not the same file")
                }
            }
            isFinished = read(run, response.body.byteStream())
        } catch (e: Exception) {
            error = e
        } finally {
            response?.let { runCatching { run.call?.finish(it, isFinished) } }
            synchronized(lock) { ended(run, error, code, retryAfter, isFinished) }
        }
    }

    /** True if everything it asked for came */
    private fun read(run: Run, input: InputStream): Boolean {
        val startedAt = System.nanoTime()
        var bytes = 0L
        var isFirst = true
        while (true) {
            val block = synchronized(lock) {
                if (!next(run)) return run.index >= blockCount || !run.goesOn && !run.isStopped
                blocks[run.index] ?: return false
            }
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

    private fun ended(run: Run, error: Exception?, code: Int, retryAfter: Long?, isFinished: Boolean) {
        runs -= run
        blocks.values.forEach { if (it.owner === run) it.owner = null }
        blocks.values.removeIf { it.owner == null && it.filled == 0 }
        val isFirst = run.slot?.isFirst != false
        run.slot?.close()
        val now = System.currentTimeMillis()
        // Hung up on by the app itself, or done
        if (!isClosed && !run.isStopped && !isFinished && error != null) {
            when {
                VpnGuard.blocks(Use.Playback) -> notBefore = now + 500
                code == 200 -> hasRanges = false
                code != 0 && ConnectionBudget.isRefusal(code) && (!isFirst || runs.isNotEmpty() || ConnectionBudget.isBusy(code)) -> transfer.refused("HTTP $code", retryAfter)
                !run.isAnswered && code == 0 && !isFirst && error is ConnectException -> transfer.refused("no connection")
                code == 0 && !isFirst -> tuner.lostOne(now)
            }
            if (!VpnGuard.blocks(Use.Playback)) {
                failures++
                val quiet = transfer.quietMs
                notBefore = maxOf(notBefore, now + 300L * failures, now + quiet)
                // While another connection still loads there is no reason to give up
                val isHopeless = failures > MOST_FAILURES || quiet > LONGEST_WAIT_MS || !hasRanges || code in 400..499 && !ConnectionBudget.isBusy(code) && failures > 1
                if (isHopeless && runs.isEmpty()) failure = error as? IOException ?: IOException(error)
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
        private const val MOST_FAILURES = 5
        private const val STARVED_AFTER_MS = 150L
        private const val SILENT_MS = 5_000L
        private const val LONGEST_WAIT_MS = 15_000L

        /** Less than this is not worth more than one connection */
        const val LEAST_BYTES = 4L shl 20

        val workers = Executors.newCachedThreadPool { Thread(it, "Load ahead").apply { isDaemon = true } }
    }
}
