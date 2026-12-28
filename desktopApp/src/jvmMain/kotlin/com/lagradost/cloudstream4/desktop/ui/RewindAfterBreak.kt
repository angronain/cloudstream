package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream4.desktop.data.Position
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.player.Breaks
import com.lagradost.cloudstream4.desktop.player.GentleRewind
import com.lagradost.cloudstream4.desktop.player.VlcEngine

/** Where to go on in a video that was left at [stored], which is null for one that starts from the beginning */
internal fun breaksOf(stored: Position?, isOn: Boolean, type: TvType?, now: Long = System.currentTimeMillis()): Breaks {
    if (stored == null) return Breaks(0, 0)
    val goesBack = isOn && type != TvType.Live
    return Breaks(stored.positionMs, if (goesBack) GentleRewind.after(now - stored.updatedAt) else 0, stored.introEndMs)
}

/** The end of the intro or recap just before [positionMs] */
internal fun introEndBefore(stamps: List<SkipStamp>, positionMs: Long): Long? =
    GentleRewind.introEndNear(stamps.filter { it.atStart }.map { it.endMs }, positionMs)

/** Said once for a moment, when it is far enough back to wonder about */
internal fun rewindNotice(breaks: Breaks): String? {
    if (breaks.isTold || breaks.rewoundMs < 10_000) return null
    breaks.isTold = true
    return tr("Resumed {0} s earlier", breaks.rewoundMs / 1000)
}

/** Goes back a few seconds when [engine] plays again after a long pause, and tells [breaks] when it was last watched */
@Composable
internal fun RewindAfterPause(engine: VlcEngine, breaks: Breaks, link: ExtractorLink?, goesBack: () -> Boolean, introEnd: (Long) -> Long?) {
    val currentGoesBack by rememberUpdatedState(goesBack)
    val currentIntroEnd by rememberUpdatedState(introEnd)
    LaunchedEffect(engine, breaks, link) {
        // Another source goes on at the same place
        breaks.forgetPause()
        var played = false
        snapshotFlow { engine.isPlaying }.collect { playing ->
            val now = System.currentTimeMillis()
            if (playing) {
                if (!currentGoesBack()) breaks.forgetPause()
                breaks.resumed(now, engine.timeMs, currentIntroEnd(engine.timeMs))?.let(engine::seekTo)
            } else if (played) breaks.paused(now)
            played = playing
        }
    }
}
