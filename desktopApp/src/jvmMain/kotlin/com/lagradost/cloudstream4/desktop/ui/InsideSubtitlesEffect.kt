package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream4.desktop.player.VlcEngine
import com.lagradost.cloudstream4.desktop.subtitles.inside.InsideSubtitles
import com.lagradost.cloudstream4.desktop.subtitles.inside.isInside
import kotlinx.coroutines.delay
import java.io.File

/**
 * The text subtitles inside [link], which [engine] plays, null when it cannot have any. [onCutOff] when the host stopped
 * sending the video because of them, as with the preview pictures.
 */
@Composable
internal fun rememberInsideSubtitles(engine: VlcEngine, link: ExtractorLink?, isLive: Boolean, onCutOff: () -> Unit): InsideSubtitles? {
    val isHere = link != null && !isLive && engine.remote == null
    val inside = remember(link, isHere) { if (isHere) InsideSubtitles.of(link!!) else null }
    DisposableEffect(inside) { onDispose { inside?.close() } }
    LaunchedEffect(inside) { if (inside != null) snapshotFlow { engine.timeMs }.collect(inside::time) }
    LaunchedEffect(inside) { if (inside != null) snapshotFlow { engine.isBuffering }.collect(inside::buffering) }
    val currentOnCutOff by rememberUpdatedState(onCutOff)
    LaunchedEffect(inside) {
        if (inside == null || inside.isLocal) return@LaunchedEffect
        while (true) {
            delay(1_000)
            if (!engine.hasFinished && inside.cutOff(engine.lengthMs, engine.isPlaying || engine.isBuffering)) currentOnCutOff()
        }
    }
    return inside
}

/** Gives [second] the lines of a stream as they are read, when it shows a subtitle from inside of it */
@Composable
internal fun GrowingSubtitleEffect(engine: VlcEngine, inside: InsideSubtitles?, second: SecondSubtitle) {
    val active = second.active
    LaunchedEffect(inside, second, active) {
        if (inside == null || inside.isLocal || active?.isInside != true) return@LaunchedEffect
        inside.growing(active, engine.subtitleTracks).collect { second.show(it) }
    }
}

/**
 * The text of the track inside the video that is the first subtitle, as far as it is read, null while not [isWanted]. All of
 * it for a file on this computer, of a stream what is said around now.
 */
@Composable
internal fun rememberInsideFile(engine: VlcEngine, inside: InsideSubtitles?, isWanted: Boolean): File? {
    val track = engine.subtitleTrack.takeIf { it >= 0 && isWanted && engine.subtitleFile == null && engine.subtitleTracks.any { t -> t.id == it && !t.isPicture } }
    var file by remember(inside, track) { mutableStateOf<File?>(null) }
    LaunchedEffect(inside, track) {
        // Without an index that would load the stream twice, which nobody asked for here
        if (track != null) inside?.growing(track, engine.subtitleTracks, mayFollow = false)?.collect { file = it }
    }
    return file
}
