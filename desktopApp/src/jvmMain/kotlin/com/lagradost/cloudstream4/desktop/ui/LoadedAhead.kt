package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.Settings
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.player.StreamProxy
import com.lagradost.cloudstream4.desktop.player.VlcEngine
import kotlinx.coroutines.delay

/** While the user has the video paused more of it is loaded, see [StreamProxy.playerIs]. Not for what a TV plays. */
@Composable
internal fun LoadWhilePaused(engine: VlcEngine) {
    val isPaused = engine.isHeld && engine.remote == null
    val lengthMs = engine.lengthMs
    LaunchedEffect(isPaused, lengthMs) { StreamProxy.playerIs(isPaused, lengthMs) }
}

/** The parts of the video that are loaded, looked at while the seek bar is on the screen */
@Composable
internal fun rememberLoadedRanges(engine: VlcEngine): List<ClosedFloatingPointRange<Float>> {
    var ranges by remember(engine) { mutableStateOf(emptyList<ClosedFloatingPointRange<Float>>()) }
    LaunchedEffect(engine) {
        while (true) {
            val length = engine.lengthMs
            ranges = if (length > 0 && engine.remote == null) StreamProxy.loaded((engine.timeMs.toFloat() / length).coerceIn(0f, 1f)) else emptyList()
            delay(500)
        }
    }
    return ranges
}

private val DISK_CHOICES = listOf(0, 2, 5, 10, 25)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LoadWhilePausedSetting(settings: Settings) {
    SwitchRow(
        tr("Keep loading while paused"),
        tr("A paused video goes on loading, so it plays without stopping afterwards and you can jump to anything that is there. It is deleted when the player closes."),
        settings.loadWhilePaused,
    ) { on -> AppData.updateSettings { it.copy(loadWhilePaused = on) } }
    if (!settings.loadWhilePaused) return
    SettingText(tr("Disk space for paused videos"), style = MaterialTheme.typography.bodyMedium)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        DISK_CHOICES.forEach { gigabytes ->
            FilterChip(
                settings.loadedDiskGb == gigabytes, { AppData.updateSettings { it.copy(loadedDiskGb = gigabytes) } },
                label = { Text(if (gigabytes == 0) tr("Memory only") else tr("{0} GB", gigabytes)) },
            )
        }
    }
    Text(
        tr("At most half of the free space is used, and it is given back when the disk gets full. Changes count from the next video on."),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
