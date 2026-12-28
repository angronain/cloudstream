package com.lagradost.cloudstream4.desktop.downloads

import com.lagradost.cloudstream4.desktop.net.ConnectionBudget
import com.lagradost.cloudstream4.desktop.net.ContentRange
import com.lagradost.cloudstream4.desktop.net.SpeedTuner
import com.lagradost.cloudstream4.desktop.net.StreamClients
import com.lagradost.cloudstream4.desktop.net.Use
import com.lagradost.cloudstream4.desktop.net.VpnGuard
import com.lagradost.cloudstream4.desktop.net.VpnOffException
import com.lagradost.cloudstream4.desktop.net.finish
import com.lagradost.cloudstream4.desktop.net.isSameFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.Response
import java.io.IOException
import java.net.ConnectException

/**
 * Loads what is missing of [file] over several connections, beginning with the answer to a request that was already made.
 * When a further connection fails the others go on without it. It gives up when the last one breaks, just like a download
 * over a single one, and what is there is kept to go on with.
 */
internal class PartsDownload(
    private val file: PartsFile,
    private val firstCall: Call,
    private val first: Response,
    /** Where [first] starts, it goes on to the end of the video */
    private val from: Long,
    private val transfer: ConnectionBudget.Transfer,
    private val budget: ConnectionBudget,
    /** Called every now and then with how much is there, throws when the disk gets full */
    private val onProgress: (Long) -> Unit,
) {
    private inner class Run(val region: PartsPlan.Region, val goesOn: Boolean) {
        @Volatile
        var call: Call? = null

        @Volatile
        var isStopped = false
        var slot: ConnectionBudget.Slot? = null

        fun stop() {
            isStopped = true
            call?.cancel()
        }
    }

    private val lock = Any()
    private val plan = PartsPlan(file.gaps)
    private val runs = ArrayList<Run>()
    private val tuner = SpeedTuner(transfer.startWith)
    private var loaded = 0L
    private var hasRanges = true
    private var isLearned = false
    private var failures = 0
    private var notBefore = 0L
    private var failure: Exception? = null

    /** Returns when the file is complete */
    suspend fun load() = coroutineScope {
        try {
            synchronized(lock) {
                // The first gap is where the request started
                val region = plan.take() ?: return@coroutineScope
                region.isAnswered = true
                start(this, Run(region, goesOn = true).apply { call = firstCall }, first)
            }
            var savedAt = System.currentTimeMillis()
            while (true) {
                val now = System.currentTimeMillis()
                synchronized(lock) {
                    failure?.let { throw it }
                    if (runs.isEmpty() && plan.isComplete) return@coroutineScope
                    schedule(this, now)
                }
                onProgress(file.bytes)
                if (now - savedAt > SAVE_MS) {
                    file.save()
                    savedAt = now
                }
                delay(TICK_MS)
            }
        } finally {
            synchronized(lock) { runs.forEach { it.stop() } }
        }
    }

    // Under the lock

    private fun schedule(scope: CoroutineScope, now: Long) {
        while (now >= notBefore && runs.size < wanted()) {
            val region = plan.take() ?: break
            val run = Run(region, goesOn = !plan.hasFree && runs.isEmpty())
            if (runs.isNotEmpty()) run.slot = transfer.oneMore { run.stop() } ?: return plan.release(region)
            start(scope, run, null)
        }
        tuner.tick(now, loaded, runs.size, isHeldBack = budget.isStarving)
        if (tuner.isSettled != isLearned) {
            isLearned = tuner.isSettled
            if (isLearned) transfer.learn(tuner.target)
        }
    }

    private fun wanted() = if (hasRanges) minOf(tuner.target, transfer.allowed) else 1

    private fun start(scope: CoroutineScope, run: Run, answer: Response?) {
        if (run.slot == null) run.slot = transfer.first { run.stop() }
        runs += run
        // Even a run that never gets to start has to close its answer
        scope.launch(Dispatchers.IO, kotlinx.coroutines.CoroutineStart.ATOMIC) { load(run, answer) }
    }

    // On the threads of the connections

    private fun load(run: Run, given: Response?) {
        var error: Exception? = null
        var code = 0
        var retryAfter: Long? = null
        var response = given
        var isFinished = false
        try {
            if (response == null) {
                VpnGuard.require(Use.Download)
                val start = run.region.position
                val last = if (run.goesOn) "" else "${run.region.until - 1}"
                val request = first.request.newBuilder().header("Range", "bytes=$start-$last").build()
                val client = if (run.slot?.isFirst == true) StreamClients.usual(Use.Download) else StreamClients.separate(Use.Download)
                val call = client.newCall(request)
                run.call = call
                if (run.isStopped) throw IOException("stopped")
                response = call.execute()
                code = response.code
                if (code != 206) {
                    retryAfter = ConnectionBudget.retryAfterMs(response)
                    throw if (code == 200) IOException("The connection ended early") else IllegalStateException("HTTP $code")
                }
                val range = ContentRange.of(response)
                if (range == null || range.from != start || range.size != file.size || !first.isSameFile(response)) {
                    code = 200
                    throw IOException("The connection ended early")
                }
                code = 0
            }
            isFinished = read(run, response)
        } catch (e: Exception) {
            error = e
        } finally {
            response?.let { runCatching { run.call?.finish(it, isFinished) } }
            synchronized(lock) { ended(run, error, code, retryAfter) }
        }
    }

    /** True if the host sent everything it was asked for */
    private fun read(run: Run, response: Response): Boolean {
        val input = response.body.byteStream()
        val region = run.region
        val buffer = ByteArray(128 * 1024)
        while (true) {
            if (run.isStopped) return false
            if (VpnGuard.blocks(Use.Download)) throw VpnOffException()
            val left = synchronized(lock) {
                if (region.left <= 0 && run.goesOn) plan.goOn(region)?.takeIf { it !== region }?.let { other -> runs.firstOrNull { it.region === other }?.stop() }
                region.left
            }
            if (left <= 0) return region.until == file.size || !run.goesOn
            val count = input.read(buffer, 0, minOf(buffer.size.toLong(), if (run.goesOn) Long.MAX_VALUE else left).toInt())
            if (count == -1) throw IOException("The connection ended early")
            val position = region.position
            // Another connection may have taken over what comes next, a few bytes twice do no harm
            file.write(position, buffer, minOf(count.toLong(), file.size - position).toInt())
            synchronized(lock) {
                region.isAnswered = true
                region.position = position + count
                loaded += count
                failures = 0
            }
            if (budget.isStarving) Thread.sleep(TRICKLE_MS)
        }
    }

    private fun ended(run: Run, error: Exception?, code: Int, retryAfter: Long?) {
        runs -= run
        plan.release(run.region)
        val isFirst = run.slot?.isFirst != false
        run.slot?.close()
        if (error == null || run.isStopped) return
        val now = System.currentTimeMillis()
        val isAlone = runs.isEmpty()
        when {
            error is VpnOffException -> Unit
            code == 200 -> hasRanges = false
            code != 0 && ConnectionBudget.isRefusal(code) && (!isAlone || !isFirst || ConnectionBudget.isBusy(code)) -> transfer.refused("HTTP $code", retryAfter)
            error is ConnectException && !isFirst -> transfer.refused("no connection")
            !isFirst -> tuner.lostOne(now)
        }
        failures++
        notBefore = now + maxOf(500L * failures, transfer.quietMs)
        if (!isAlone) return
        // The host only wants to be left alone for a moment, or minded that there were several
        val mayWait = code != 0 && code != 200 && (ConnectionBudget.isBusy(code) || !isFirst) && failures <= MOST_REFUSALS && transfer.quietMs <= LONGEST_WAIT_MS
        if (!mayWait) failure = error
        else if (retryAfter == null) notBefore = now + 2_000L * failures
    }

    companion object {
        /** Videos smaller than this are done before a second connection is of any use */
        const val LEAST_BYTES = 16L shl 20
        const val LONGEST_WAIT_MS = 120_000L
        private const val MOST_REFUSALS = 5
        private const val SAVE_MS = 5_000L
        private const val TICK_MS = 200L
        private const val TRICKLE_MS = 1_000L
    }
}
