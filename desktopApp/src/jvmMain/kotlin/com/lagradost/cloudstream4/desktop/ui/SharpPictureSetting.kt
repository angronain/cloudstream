package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.SharpMode
import com.lagradost.cloudstream4.desktop.data.tr

@Composable
internal fun SharpPictureSetting(mode: SharpMode) {
    Text(tr("Sharper picture"), style = MaterialTheme.typography.bodyMedium)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SharpMode.entries.forEach { choice ->
            FilterChip(mode == choice, { AppData.updateSettings { it.copy(sharpPicture = choice) } }, label = {
                Text(
                    when (choice) {
                        SharpMode.Off -> tr("Off")
                        SharpMode.Automatic -> tr("Automatic")
                        SharpMode.Always -> tr("Always")
                    }
                )
            })
        }
    }
    Text(
        tr("For videos smaller than the screen, like 720p and 1080p, above all anime. Automatic stops on battery and when the video stutters."),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
