package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.net.Use
import com.lagradost.cloudstream4.desktop.net.VpnGuard
import com.lagradost.cloudstream4.desktop.player.VlcEngine
import kotlinx.coroutines.flow.flowOf

/** If videos wait for a VPN right now */
@Composable
internal fun waitsForVpn(): Boolean {
    val isOn = AppData.settings.collectAsState().value.vpnOnly
    val blocked by remember(isOn) { if (isOn) VpnGuard.blocked(Use.Playback) else flowOf(false) }.collectAsState(false)
    return isOn && blocked
}

/**
 * Pauses [engine] while videos are only to be streamed with a VPN on and none is, and goes on by itself once one is.
 * True meanwhile. A video on the disk ([isLocal]) needs no network.
 */
@Composable
internal fun rememberVpnHold(engine: VlcEngine, isLocal: Boolean): Boolean {
    DisposableEffect(Unit) { onDispose { VpnGuard.holdAgain(Use.Playback) } }
    val isHeld = waitsForVpn() && !isLocal
    var pausedIt by remember { mutableStateOf(false) }
    LaunchedEffect(isHeld) {
        if (isHeld && engine.isPlaying) {
            pausedIt = true
            engine.unsteered { engine.setPaused(true) }
        } else if (!isHeld && pausedIt) {
            pausedIt = false
            // What was on its way when the VPN went off was cut short, so it is asked for again
            engine.unsteered {
                if (engine.lengthMs > 0) engine.seekTo(engine.timeMs)
                engine.setPaused(false)
            }
        }
    }
    return isHeld
}

/** Says why nothing plays, over the video */
@Composable
internal fun VpnHoldCard(modifier: Modifier = Modifier) {
    Column(
        modifier.widthIn(max = 480.dp).background(Color.Black.copy(alpha = 0.85f), RoundedCornerShape(16.dp)).padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(tr("No VPN is on"), color = Color.White, style = MaterialTheme.typography.titleLarge)
        Text(
            tr("The video waits and goes on by itself once a VPN is on, as set in Settings."),
            color = Color.White, textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium,
        )
        Button(onClick = { VpnGuard.goOnWithout(Use.Playback) }) { Text(tr("Play without a VPN")) }
    }
}

/** The same for downloads, on their page */
@Composable
internal fun VpnDownloadsRow() {
    Row(Modifier.fillMaxWidth().padding(bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            tr("Downloads wait until a VPN is on, as set in Settings."), Modifier.weight(1f),
            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium,
        )
        TextButton(onClick = { VpnGuard.goOnWithout(Use.Download) }) { Text(tr("Download without a VPN")) }
    }
}
