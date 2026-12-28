package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream4.desktop.data.AppLog
import com.lagradost.cloudstream4.desktop.player.HeavyVideos
import com.lagradost.cloudstream4.desktop.player.LateWatch
import com.lagradost.cloudstream4.desktop.player.VideoDecoding
import com.lagradost.cloudstream4.desktop.player.VlcEngine
import com.lagradost.cloudstream4.desktop.player.picture.PowerSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext
import java.lang.management.ManagementFactory

/** Goes on with an easier link when [link] is AV1 and this computer turns out to be too slow for it. [onLeft] gets the names of both. */
@Composable
internal fun LeaveHeavyVideo(engine: VlcEngine, viewModel: PlayerViewModel, link: ExtractorLink?, onLeft: (from: String, to: String) -> Unit) {
    val currentOnLeft by rememberUpdatedState(onLeft)
    LaunchedEffect(engine, viewModel, link) {
        if (link == null) return@LaunchedEffect
        // What VLC decodes, links do not always say it or say something else
        snapshotFlow { engine.videoCodec }.collectLatest { codec ->
            if (codec != VideoDecoding.AV1) return@collectLatest
            val watch = LateWatch()
            val busy = ArrayDeque<Double>()
            while (true) {
                delay(1_000)
                val count = engine.countPictures()
                busy += loadOfOthers()
                if (busy.size > 10) busy.removeFirst()
                val plays = engine.isPlaying && !engine.isBuffering && engine.renderFrames && engine.remote == null
                if (!watch.next(System.nanoTime() / 1_000_000, engine.timeMs, count, plays, engine.rate) || count == null) continue
                val others = busy.average()
                val rate = maxOf(count.perSecond, if (count.perSecond > 0) 0.0 else watch.perSecond) * engine.rate
                AppLog.log("Player: too slow for AV1 in ${count.width}x${count.height}${if (count.tenBit) " 10 bit" else ""}, ${count.late} pictures late, other programs use ${(others * 100).toInt()}% of the processor")
                // Slow for now only, with the charger or once the others are done it may well be fast enough
                if (others < BUSY && !withContext(Dispatchers.IO) { PowerSource.isBattery() }) HeavyVideos.shared.add(count.width, count.height, count.tenBit, rate)
                val from = viewModel.state.value.labelOf(link)
                viewModel.leaveHeavy(link)?.let { currentOnLeft(from, viewModel.state.value.labelOf(it)) }
                return@collectLatest
            }
        }
    }
}

/** How much of the processor other programs use, from 0 to 1. 0 if it cannot be told. */
private fun loadOfOthers(): Double = try {
    val system = ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean
    (system.cpuLoad - system.processCpuLoad).takeIf { it in 0.0..1.0 } ?: 0.0
} catch (_: Throwable) {
    // Not every Java has it
    0.0
}

private const val BUSY = 0.3
