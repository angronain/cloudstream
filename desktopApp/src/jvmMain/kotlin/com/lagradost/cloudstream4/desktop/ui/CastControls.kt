package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.desktop.cast.CastController
import com.lagradost.cloudstream4.desktop.cast.CastDevice
import com.lagradost.cloudstream4.desktop.cast.CastDiscovery
import com.lagradost.cloudstream4.desktop.data.AppDirs
import com.lagradost.cloudstream4.desktop.data.OperatingSystem
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.generated.resources.Res
import com.lagradost.cloudstream4.desktop.generated.resources.cast
import com.lagradost.cloudstream4.desktop.generated.resources.close
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.catch
import org.jetbrains.compose.resources.painterResource

/** Opens the list of TVs on the network, which are only searched while it is open */
@Composable
fun CastButton(controller: CastController, openMenus: MutableIntState, playerFocus: FocusRequester, onPick: (CastDevice) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    // Keeps the player's controls, and so this menu, shown while it is open
    DisposableEffect(expanded) {
        val open = expanded
        if (open) openMenus.intValue++
        onDispose {
            if (open) {
                openMenus.intValue--
                playerFocus.requestFocus()
            }
        }
    }
    Box {
        IconButton(onClick = { expanded = true }, modifier = Modifier.focusProperties { canFocus = false }) {
            Icon(
                painterResource(Res.drawable.cast), tr("Play on a TV"),
                tint = if (controller.device != null) MaterialTheme.colorScheme.primary else Color.White, modifier = Modifier.size(26.dp),
            )
        }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            CastMenu(controller, onPick) { expanded = false }
        }
    }
}

@Composable
private fun CastMenu(controller: CastController, onPick: (CastDevice) -> Unit, close: () -> Unit) {
    var devices by remember { mutableStateOf(emptyList<CastDevice>()) }
    var isLate by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { CastDiscovery.devices().catch { logError(it) }.collect { devices = it } }
    LaunchedEffect(Unit) {
        delay(NO_ANSWER_MS)
        isLate = true
    }
    val current = controller.device
    if (current != null) {
        DropdownMenuItem(text = { Text(tr("Stop casting")) }, onClick = {
            close()
            controller.stop()
        })
        HorizontalDivider()
    }
    (listOfNotNull(current) + devices).distinctBy { it.id }.forEach { device ->
        DropdownMenuItem(
            text = {
                Column {
                    Text(if (device.id == current?.id) "✓ ${device.name}" else device.name)
                    device.model?.takeIf { it != device.name }?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            },
            onClick = {
                close()
                if (device.id != current?.id) onPick(device)
            },
        )
    }
    if (devices.isEmpty()) {
        Column(Modifier.widthIn(max = 320.dp).padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(tr("Searching for TVs…"), style = MaterialTheme.typography.bodyMedium)
            if (isLate) {
                Text(
                    tr("None answered yet. The TV must be on, have Google Cast and be on the same network as this computer.") +
                        // Without the permission nothing answers and nothing says why
                        if (AppDirs.os == OperatingSystem.MacOS) " " + tr("CloudStream must also be allowed in System Settings, Privacy & Security, Local Network.") else "",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** Covers the video while it plays on a TV. Without [showsText] the player has something to say in the same place. */
@Composable
fun CastPanel(controller: CastController, title: String, isLoading: Boolean, showsText: Boolean, onClick: () -> Unit) {
    val device = controller.device ?: return
    Box(
        Modifier.fillMaxSize().background(Color(0xFF101014)).clickable(remember { MutableInteractionSource() }, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (showsText) Column(
            Modifier.widthIn(max = 560.dp).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(painterResource(Res.drawable.cast), null, tint = Color.White, modifier = Modifier.size(56.dp))
            Text(
                when {
                    controller.isConnecting -> tr("Connecting to {0}…", device.name)
                    isLoading -> tr("Loading on {0}…", device.name)
                    else -> tr("Playing on {0}", device.name)
                },
                color = Color.White, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center,
            )
            Text(title, color = Color.White.copy(alpha = 0.7f), style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center)
            Box(Modifier.padding(top = 10.dp).focusProperties { canFocus = false }) {
                GhostPill(tr("Stop casting"), Res.drawable.close, controller::stop)
            }
        }
    }
}

/** TVs usually answer within a second or two */
private const val NO_ANSWER_MS = 6_000L
