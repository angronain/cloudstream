package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.TrailerData
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.ContentLimit
import com.lagradost.cloudstream4.desktop.data.RatedTitle
import com.lagradost.cloudstream4.desktop.data.Trailer
import com.lagradost.cloudstream4.desktop.data.Trailers
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.generated.resources.Res
import com.lagradost.cloudstream4.desktop.generated.resources.close
import com.lagradost.cloudstream4.desktop.generated.resources.open_in_new
import com.lagradost.cloudstream4.desktop.generated.resources.pause
import com.lagradost.cloudstream4.desktop.generated.resources.play
import com.lagradost.cloudstream4.desktop.generated.resources.replay
import com.lagradost.cloudstream4.desktop.generated.resources.volume_mute
import com.lagradost.cloudstream4.desktop.generated.resources.volume_up
import com.lagradost.cloudstream4.desktop.net.Use
import com.lagradost.cloudstream4.desktop.net.VpnGuard
import com.lagradost.cloudstream4.desktop.player.NowPlaying
import com.lagradost.cloudstream4.desktop.player.SleepInhibitor
import com.lagradost.cloudstream4.desktop.player.TrailerStreams
import com.lagradost.cloudstream4.desktop.player.Vlc
import com.lagradost.cloudstream4.desktop.player.VlcEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.painterResource

/** The trailers of the title [name], the next one is tried when one does not play */
data class TrailerRequest(val name: String, val trailers: List<Trailer>)

/**
 * The trailers of [title], with the ones its extension gave as [own]. None until they are found, null for [title] looks
 * for nothing. Set [Navigator.trailer] to play them.
 */
@Composable
fun rememberTrailers(title: RatedTitle?, own: List<TrailerData> = emptyList()): List<Trailer> {
    val trailers by produceState(emptyList<Trailer>(), title, own) {
        value = emptyList()
        // Going quickly through titles looks nothing up
        delay(300)
        if (title != null) value = Trailers.find(title, own)
    }
    return trailers
}

/**
 * The line under a title's name, its year, genre and so on, with the trailer button at its end. The button has its place
 * from the start and shows once there is a trailer, so nothing moves then.
 */
@Composable
internal fun TitleMeta(meta: List<String>, name: String, trailers: List<Trailer>) {
    val navigator = LocalNavigator.current
    Row(Modifier.height(28.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (meta.isNotEmpty()) Text(
            meta.joinToString("  ·  "), color = Color.White.copy(alpha = 0.7f), style = MaterialTheme.typography.bodyMedium,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
        )
        val found = trailers.isNotEmpty()
        val alpha by animateFloatAsState(if (found) 1f else 0f, tween(if (found) 300 else 0))
        Row(
            Modifier.alpha(alpha).clip(RoundedCornerShape(50)).background(Color.White.copy(alpha = 0.12f))
                .then(if (found) Modifier.clickable(role = Role.Button) { navigator.trailer = TrailerRequest(name, trailers) } else Modifier)
                .padding(start = 8.dp, end = 12.dp).height(28.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (found || meta.isNotEmpty()) {
                Icon(painterResource(Res.drawable.play), null, tint = Color.White, modifier = Modifier.size(16.dp))
                Text(tr("Trailer"), color = Color.White, style = MaterialTheme.typography.labelMedium, maxLines = 1)
            }
        }
    }
}

private enum class TrailerState { Loading, Playing, Failed, NoVlc }

/** Seconds a trailer gets to start before the next one is tried, and to go on when it stops loading */
private const val START_SECONDS = 15
private const val STALL_SECONDS = 20
/** The sound comes in this slowly, nobody is startled by a loud one */
private const val FADE_IN_MS = 1500

/**
 * Plays a trailer over the app, closed again by Escape or a click next to it. It is not something that was watched: it
 * does not touch the history, the statistics, the trackers or what other apps are told is playing.
 */
@Composable
fun TrailerPlayer(request: TrailerRequest, onClose: () -> Unit) {
    var state by remember(request) { mutableStateOf(TrailerState.Loading) }
    val vlcAvailable by produceState(if (Vlc.isStarted) Vlc.isAvailable else null) {
        if (value == null) value = withContext(Dispatchers.IO) { Vlc.isAvailable }
    }
    // Not together with something playing in picture-in-picture
    val navigator = LocalNavigator.current
    LaunchedEffect(request) { if (navigator.pip != null) NowPlaying.controls?.pause() }

    val engine = remember(request, vlcAvailable) { if (vlcAvailable == true) Vlc.factory?.let { VlcEngine(it, keepsSettings = false) } else null }
    DisposableEffect(engine) { onDispose { engine?.release() } }
    val waitsForVpn = if (engine != null) rememberVpnHold(engine, isLocal = false) else false
    LaunchedEffect(engine?.isPlaying) { SleepInhibitor.setActive(engine?.isPlaying == true) }
    DisposableEffect(Unit) { onDispose { SleepInhibitor.setActive(false) } }

    /** The one that plays, or the first one when none did */
    var shown by remember(request) { mutableStateOf(request.trailers.first()) }
    LaunchedEffect(engine, vlcAvailable, request) {
        if (vlcAvailable == false) state = TrailerState.NoVlc
        val player = engine ?: return@LaunchedEffect
        for (trailer in request.trailers) {
            // Not even looked up without the VPN the user wants for videos
            VpnGuard.awaitAllowed(Use.Playback)
            if (!player.start(trailer)) continue
            shown = trailer
            state = TrailerState.Playing
            for (step in 1..FADE_IN_MS / 50) {
                player.fadeTo(step * 50f / FADE_IN_MS)
                delay(50)
            }
            player.untilStalled()
            break
        }
        player.setPaused(true)
        state = TrailerState.Failed
    }

    TrailerFrame(request.name, onClose, onKey = { key ->
        when (key) {
            Key.Spacebar -> engine?.togglePause()
            Key.M -> engine?.toggleMute()
            Key.DirectionLeft -> engine?.skip(-5000)
            Key.DirectionRight -> engine?.skip(5000)
            else -> return@TrailerFrame false
        }
        true
    }, controls = {
        // A browser goes anywhere, so not with an age limit
        val page = shown.pageUrl.takeIf { ContentLimit.maxAge == null }
        TrailerControls(engine.takeIf { state == TrailerState.Playing }, page?.let { { openInBrowser(it); onClose() } })
    }) {
        val frame = engine?.frame
        if (state == TrailerState.Playing && frame != null) Box(
            Modifier.fillMaxSize().clickable(remember { MutableInteractionSource() }, null, onClickLabel = tr("Pause"), role = Role.Button) { engine.togglePause() },
            contentAlignment = Alignment.Center,
        ) { VideoFrame(frame, engine.videoAspect) }
        when {
            waitsForVpn -> VpnHoldCard()
            state == TrailerState.Failed -> TrailerProblem(tr("The trailer could not be played"))
            state == TrailerState.NoVlc -> TrailerProblem(tr("Trailers play with VLC, which is not installed"))
            state == TrailerState.Loading || engine?.isBuffering == true && !engine.hasFinished -> CircularProgressIndicator(color = Color.White)
        }
    }
}

/** True once [trailer] really plays, silent so far. False if none of its streams does */
private suspend fun VlcEngine.start(trailer: Trailer): Boolean {
    val streams = try {
        withContext(Dispatchers.IO) { TrailerStreams.of(trailer, AppData.settings.value.maxQuality) }
    } catch (t: Throwable) {
        // Its own timeout is a failure like any other, only being closed is not
        if (t is CancellationException && t !is TimeoutCancellationException) throw t
        logError(t)
        return false
    }
    for (stream in streams) {
        play(stream.url)
        stream.audioUrl?.let { addAudioSource(it, select = true) }
        fadeTo(0f)
        val started = withTimeoutOrNull(START_SECONDS * 1000L) { snapshotFlow { hasError || hasFinished || (isPlaying && timeMs > 0 && frame != null) }.first { it } }
        if (started != null && !hasError && !hasFinished) return true
    }
    return false
}

/** Returns when nothing comes anymore, an end or a pause is not that */
private suspend fun VlcEngine.untilStalled() {
    var last = -1L
    var stalled = 0
    while (stalled < STALL_SECONDS && !hasError) {
        delay(1000)
        val waits = (isPlaying || isBuffering) && !hasFinished && timeMs == last && !VpnGuard.blocks(Use.Playback)
        stalled = if (waits) stalled + 1 else 0
        last = timeMs
    }
}

@Composable
private fun TrailerProblem(text: String) {
    Text(text, color = Color.White, style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center, modifier = Modifier.padding(32.dp))
}

/** The dimmed app with the video, as large as fits, its name above and [controls] below */
@Composable
internal fun TrailerFrame(name: String, onClose: () -> Unit, onKey: (Key) -> Boolean, controls: @Composable () -> Unit, video: @Composable () -> Unit) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    BoxWithConstraints(
        Modifier.fillMaxSize().focusRequester(focus).focusable()
            .onPreviewKeyEvent { it.type == KeyEventType.KeyDown && onKey(it.key) }
            .background(Color.Black.copy(alpha = 0.88f))
            .clickable(remember { MutableInteractionSource() }, null, onClickLabel = tr("Close"), onClick = onClose),
        contentAlignment = Alignment.Center,
    ) {
        // The name and the controls need room too
        val width = minOf(maxWidth - 80.dp, (maxHeight - 160.dp) * (16f / 9f), 1280.dp)
        // A click between the parts does not close it
        Column(
            Modifier.width(width).clickable(remember { MutableInteractionSource() }, null) {},
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    name, color = Color.White, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                )
                RoundControl(Res.drawable.close, tr("Close"), onClose)
            }
            Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(12.dp)).background(Color.Black), contentAlignment = Alignment.Center) { video() }
            Row(Modifier.fillMaxWidth().height(44.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) { controls() }
        }
    }
}

@Composable
private fun TrailerControls(engine: VlcEngine?, onBrowser: (() -> Unit)?) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        if (engine != null) {
            val (icon, label) = when {
                engine.hasFinished -> Res.drawable.replay to tr("Play again")
                engine.isPlaying -> Res.drawable.pause to tr("Pause")
                else -> Res.drawable.play to tr("Play")
            }
            RoundControl(icon, label) { engine.togglePause() }
            var dragged by remember { mutableStateOf<Float?>(null) }
            Box(Modifier.weight(1f)) {
                SeekBar(
                    dragged ?: if (engine.lengthMs > 0) engine.timeMs.toFloat() / engine.lengthMs else 0f, engine.lengthMs, null, null,
                    onDrag = { dragged = it },
                    onRelease = { dragged?.let { engine.seekTo((it * engine.lengthMs).toLong()) }; dragged = null },
                )
            }
            Text(formatTime(engine.lengthMs - engine.timeMs.coerceAtMost(engine.lengthMs)), color = Color.White.copy(alpha = 0.8f), style = MaterialTheme.typography.labelLarge)
            val muted = engine.volume == 0
            RoundControl(if (muted) Res.drawable.volume_mute else Res.drawable.volume_up, if (muted) tr("Unmute") else tr("Mute")) { engine.toggleMute() }
        } else Box(Modifier.weight(1f))
        if (onBrowser != null) {
            // In words when it is the only way left
            if (engine != null) RoundControl(Res.drawable.open_in_new, tr("Open in browser"), onBrowser)
            else TextButton(onBrowser) { Text(tr("Open in browser"), color = Color.White) }
        }
    }
}
