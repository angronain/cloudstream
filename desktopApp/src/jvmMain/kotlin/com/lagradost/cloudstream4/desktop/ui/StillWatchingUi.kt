package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.generated.resources.Res
import com.lagradost.cloudstream4.desktop.generated.resources.arrow_back
import com.lagradost.cloudstream4.desktop.generated.resources.play
import com.lagradost.cloudstream4.desktop.player.StillWatching
import com.lagradost.cloudstream4.desktop.player.VlcEngine
import kotlinx.coroutines.delay
import java.awt.AWTEvent
import java.awt.MouseInfo
import java.awt.Toolkit
import java.awt.event.AWTEventListener
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent

/** What the TV can tell about someone using its own remote */
internal data class TvSigns(val volume: Int, val isPaused: Boolean)

/** Tells [watching] about everything a person does while [engine] is open: here, in any other app, or with the remote of a TV */
@Composable
internal fun NoticePerson(engine: VlcEngine, watching: StillWatching) {
    DisposableEffect(engine) {
        // Opening a video takes a click or a key
        watching.sign()
        val listener = AWTEventListener { event ->
            when (event.id) {
                KeyEvent.KEY_PRESSED, MouseEvent.MOUSE_PRESSED, MouseEvent.MOUSE_WHEEL -> watching.sign()
            }
        }
        // All windows of the app, also the picture-in-picture one
        runCatching { Toolkit.getDefaultToolkit().addAWTEventListener(listener, AWTEvent.KEY_EVENT_MASK or AWTEvent.MOUSE_EVENT_MASK or AWTEvent.MOUSE_WHEEL_EVENT_MASK) }
        onDispose { runCatching { Toolkit.getDefaultToolkit().removeAWTEventListener(listener) } }
    }
    // The pointer is looked at instead of waiting for it here: the video may play next to another app someone works in
    LaunchedEffect(engine) {
        while (true) {
            runCatching { MouseInfo.getPointerInfo()?.location }.getOrNull()?.let { watching.pointerAt(it.x, it.y) }
            delay(POINTER_CHECK_MS)
        }
    }
    LaunchedEffect(engine) {
        var last: TvSigns? = null
        snapshotFlow {
            if (engine.remote == null) null
            else TvSigns(engine.volume, isPaused = !engine.isPlaying && !engine.isBuffering && !engine.hasFinished)
        }.collect { signs ->
            if (last != null && signs != null && signs != last) watching.sign()
            last = signs
        }
    }
}

/** Shortcuts and the keys that only go with others are no answer, nor is Escape, which leaves as always */
internal fun isAnswer(key: Key): Boolean = key !in setOf(
    Key.Escape, Key.ShiftLeft, Key.ShiftRight, Key.CtrlLeft, Key.CtrlRight, Key.AltLeft, Key.AltRight, Key.MetaLeft, Key.MetaRight,
)

/** Covers the player at the end of an episode until someone says that they are there. A click anywhere does */
@Composable
internal fun StillWatchingPanel(next: String, onGoOn: () -> Unit, onLeave: () -> Unit) {
    Box(
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.8f)).clickable(remember { MutableInteractionSource() }, indication = null, onClick = onGoOn),
        contentAlignment = Alignment.Center,
    ) {
        Column(Modifier.widthIn(max = 560.dp).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(tr("Still watching?"), color = Color.White, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
            Text(
                tr("Next episode: {0}", next), color = Color.White.copy(alpha = 0.75f), style = MaterialTheme.typography.bodyLarge,
                textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                PrimaryPill(tr("Keep watching"), Res.drawable.play, false, onGoOn)
                GhostPill(tr("Back"), Res.drawable.arrow_back, onLeave)
            }
            Text(
                tr("Any key or click goes on"), color = Color.White.copy(alpha = 0.55f), style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(top = 6.dp),
            )
        }
    }
}

/** The same in the small window, whose play button and picture answer it */
@Composable
internal fun StillWatchingLabel(modifier: Modifier = Modifier) {
    Text(
        tr("Still watching?"), color = Color.White, style = MaterialTheme.typography.titleSmall,
        modifier = modifier.background(Color.Black.copy(alpha = 0.7f), RoundedCornerShape(50)).padding(horizontal = 14.dp, vertical = 7.dp),
    )
}

/** Often enough: it only has to notice someone within hours */
private const val POINTER_CHECK_MS = 5_000L
