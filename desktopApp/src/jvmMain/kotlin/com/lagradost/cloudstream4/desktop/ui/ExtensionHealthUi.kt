package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream4.desktop.data.InstalledPlugin
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.plugins.ExtensionHealth
import com.lagradost.cloudstream4.desktop.plugins.ExtensionRecord
import com.lagradost.cloudstream4.desktop.plugins.ExtensionUse
import com.lagradost.cloudstream4.desktop.plugins.HealthRules
import com.lagradost.cloudstream4.desktop.plugins.HealthState
import java.text.DateFormat
import java.util.Date

/** What is known about the extension in [filePath] */
internal fun Map<String, ExtensionRecord>.of(filePath: String): ExtensionRecord = this[ExtensionHealth.key(filePath)] ?: ExtensionRecord()

internal fun Map<String, ExtensionRecord>.hasStopped(filePath: String): Boolean =
    HealthRules.overall(of(filePath), System.currentTimeMillis()) == HealthState.Stopped

/** One dot and a word, nothing for an extension that was not used lately */
@Composable
internal fun HealthMark(record: ExtensionRecord, modifier: Modifier = Modifier) {
    val (color, text) = when (HealthRules.overall(record, System.currentTimeMillis())) {
        HealthState.Unknown -> return
        HealthState.Works -> Color(0xFF4CAF7A) to tr("Works")
        HealthState.Slow -> Color(0xFFE0A33C) to tr("Slow")
        HealthState.Stopped -> MaterialTheme.colorScheme.error to tr("Stopped working")
    }
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        Box(Modifier.size(7.dp).background(color, CircleShape))
        Text(text, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** How each part of the extension did, for a row that was opened */
@Composable
internal fun HealthDetails(record: ExtensionRecord, modifier: Modifier = Modifier) {
    val now = System.currentTimeMillis()
    val small = MaterialTheme.typography.bodySmall
    val faint = MaterialTheme.colorScheme.onSurfaceVariant
    Column(modifier, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        val parts = ExtensionUse.entries.map { it to HealthRules.health(record, it, now) }.filter { (_, health) -> health.state != HealthState.Unknown || health.lastWorked != null }
        if (parts.isEmpty()) Text(tr("Not used lately, so nothing is known about it"), style = small, color = faint)
        parts.forEach { (use, health) ->
            Row {
                val name = when (use) {
                    ExtensionUse.Search -> tr("Search")
                    ExtensionUse.Page -> tr("Title pages")
                    ExtensionUse.Links -> tr("Links")
                    ExtensionUse.Playback -> tr("Playback")
                }
                Text(name, style = small, modifier = Modifier.width(110.dp))
                Text(
                    listOfNotNull(
                        when (health.state) {
                            HealthState.Unknown -> null
                            HealthState.Works -> tr("Works")
                            HealthState.Slow -> tr("Slow")
                            HealthState.Stopped -> listOfNotNull(tr("Stopped working"), health.error?.let { "($it)" }).joinToString(" ")
                        },
                        health.typicalMs?.takeIf { it > 0 && use != ExtensionUse.Playback }?.let { tr("usually {0} s", "%.1f".format(it / 1000.0)) },
                        health.lastWorked?.let { tr("last worked {0}", DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(it))) },
                    ).joinToString(" · "),
                    style = small, color = faint,
                )
            }
        }
    }
}

/** One line for when some extensions stopped working, [onToggle] shows only those or all again */
@Composable
internal fun StoppedLine(count: Int, showsOnly: Boolean, onToggle: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(role = Role.Button, onClick = onToggle).softCard().padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(Modifier.size(7.dp).background(MaterialTheme.colorScheme.error, CircleShape))
        Text(if (count == 1) tr("1 extension stopped working") else tr("{0} extensions stopped working", count), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Text(if (showsOnly) tr("Show all") else tr("Show"), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
    }
}

/** An installed extension that stopped working, with what is known and the way to its repository, where it is updated or removed */
@Composable
internal fun StoppedRow(plugin: InstalledPlugin, record: ExtensionRecord, onOpenRepository: (() -> Unit)?) {
    var isOpen by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp).softCard().clickable(role = Role.Button) { isOpen = !isOpen }.padding(16.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        RemoteImage(plugin.iconUrl, Modifier.size(44.dp).clip(RoundedCornerShape(10.dp)))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(plugin.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            HealthMark(record)
            if (isOpen) HealthDetails(record, Modifier.padding(top = 4.dp))
        }
        if (onOpenRepository != null) TextButton(onClick = onOpenRepository) { Text(tr("Open repository")) }
    }
}
