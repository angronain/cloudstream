package com.lagradost.cloudstream4.desktop.ui

import com.lagradost.cloudstream4.desktop.data.Profiles
import com.lagradost.cloudstream4.desktop.data.RatedTitle
import com.lagradost.cloudstream4.desktop.data.tr
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream4.desktop.downloads.DownloadItem
import com.lagradost.cloudstream4.desktop.downloads.DownloadManager
import com.lagradost.cloudstream4.desktop.downloads.DownloadStatus
import com.lagradost.cloudstream4.desktop.generated.resources.Res
import com.lagradost.cloudstream4.desktop.generated.resources.arrow_down
import com.lagradost.cloudstream4.desktop.generated.resources.delete
import com.lagradost.cloudstream4.desktop.generated.resources.download
import com.lagradost.cloudstream4.desktop.generated.resources.pause
import com.lagradost.cloudstream4.desktop.generated.resources.play
import org.jetbrains.compose.resources.painterResource
import java.awt.Desktop

internal fun formatBytes(bytes: Long): String = when {
    bytes >= 1L shl 30 -> "%.2f GB".format(bytes / (1L shl 30).toDouble())
    bytes >= 1L shl 20 -> "%.1f MB".format(bytes / (1L shl 20).toDouble())
    bytes >= 1L shl 10 -> "%d KB".format(bytes / (1L shl 10))
    else -> "$bytes B"
}

@Composable
fun DownloadsScreen() {
    val downloads = rememberAllowed(DownloadManager.downloads.collectAsState().value, all = true) { RatedTitle.of(it.media) }.items
    val notice by DownloadManager.notice.collectAsState()

    Column(Modifier.fillMaxSize().padding(horizontal = 40.dp, vertical = 16.dp)) {
        PageHeader(tr("Downloads"), DownloadManager.directory.absolutePath) {
            val waiting = downloads.count { it.status == DownloadStatus.Queued }
            if (waiting > 0) TextButton(onClick = DownloadManager::cancelQueued) { Text(tr("Cancel waiting ({0})", waiting)) }
            if (waiting > 0 || downloads.any { it.status == DownloadStatus.Downloading }) {
                TextButton(onClick = DownloadManager::pauseAll) { Text(tr("Pause all")) }
            }
            if (downloads.any { it.status == DownloadStatus.Paused || it.status == DownloadStatus.Failed }) {
                TextButton(onClick = DownloadManager::resumeAll) { Text(tr("Resume all")) }
            }
            // The folder has everybody's
            if (Profiles.active.collectAsState().value.maxAge == null) OutlinedButton(onClick = {
                DownloadManager.directory.mkdirs()
                runCatching { Desktop.getDesktop().open(DownloadManager.directory) }
            }) { Text(tr("Open folder")) }
        }
        if (DownloadManager.waitsForVpn.collectAsState().value) VpnDownloadsRow()
        notice?.let { Text(it, Modifier.padding(bottom = 12.dp), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
        if (downloads.isEmpty()) {
            MessageBox(
                tr("Nothing downloaded yet"),
                tr("Use the download button on a movie or episode to watch it offline."),
            )
            return
        }
        // Whether the user opened or closed a show, long lists start closed
        val toggled = remember { mutableStateMapOf<String, Boolean>() }
        LazyColumn(
            verticalArrangement = Arrangement.spacedBy(16.dp),
            contentPadding = PaddingValues(bottom = 24.dp),
        ) {
            // One panel per show, newest first
            val groups = downloads.groupBy { it.media.url }
            groups.forEach { (url, items) ->
                item(key = url) {
                    val open = toggled[url] ?: (items.size <= LONG_LIST)
                    DownloadGroup(items, open, onToggle = { toggled[url] = !open })
                }
            }
        }
    }
}

/** Shows with more episodes than this start closed, with only the ones that need attention listed */
private const val LONG_LIST = 6

@Composable
internal fun DownloadGroup(items: List<DownloadItem>, open: Boolean, onToggle: () -> Unit) {
    val media = items.first().media
    val single = items.size == 1
    Column(Modifier.fillMaxWidth().softCard().padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).then(
                if (single) Modifier
                else Modifier.clickable(role = Role.Button, onClickLabel = if (open) tr("Hide episodes") else tr("Show episodes"), onClick = onToggle)
            ),
        ) {
            RemoteImage(media.posterUrl, Modifier.width(48.dp).aspectRatio(2f / 3f).clip(RoundedCornerShape(6.dp)), media.posterHeaders)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(media.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(
                    if (single) media.apiName else "${groupSummary(items)} · ${media.apiName}",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (!single) Icon(
                painterResource(Res.drawable.arrow_down), null,
                Modifier.padding(horizontal = 12.dp).size(22.dp).rotate(if (open) 180f else 0f),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        items.filter { open || single || it.status == DownloadStatus.Downloading || it.status == DownloadStatus.Failed }
            .sortedWith(compareBy({ it.season }, { it.episode })).forEach { key(it.id) { DownloadRow(it) } }
    }
}

/** "8 of 24 downloaded · 2 downloading · 14 waiting · 3.20 GB" */
private fun groupSummary(items: List<DownloadItem>): String {
    fun count(status: DownloadStatus) = items.count { it.status == status }
    return listOfNotNull(
        tr("{0} of {1} downloaded", count(DownloadStatus.Completed), items.size),
        count(DownloadStatus.Downloading).takeIf { it > 0 }?.let { tr("{0} downloading", it) },
        count(DownloadStatus.Queued).takeIf { it > 0 }?.let { tr("{0} waiting", it) },
        count(DownloadStatus.Paused).takeIf { it > 0 }?.let { tr("{0} paused", it) },
        count(DownloadStatus.Failed).takeIf { it > 0 }?.let { tr("{0} failed", it) },
        items.sumOf { it.downloadedBytes }.takeIf { it > 0 }?.let(::formatBytes),
    ).joinToString(" · ")
}

@Composable
private fun DownloadRow(item: DownloadItem) {
    val navigator = LocalNavigator.current
    val playable = Playable(item.id, item.title, item.season, item.episode)
    fun play() = navigator.push(Route.Player(item.media, listOf(playable), 0))

    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
            .clickable(enabled = item.status == DownloadStatus.Completed) { play() }
            .padding(horizontal = 6.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            // The show's name is over the list
            Text(
                item.title.removePrefix(item.media.name).removePrefix(" · ").ifBlank { item.title },
                style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            val state = when (item.status) {
                DownloadStatus.Queued -> tr("Waiting")
                DownloadStatus.Downloading -> if (item.totalBytes == 0L && item.segmentsTotal == 0) tr("Finding links...")
                else "${(item.progress * 100).toInt()}% · ${formatBytes(item.downloadedBytes)}" +
                    (if (item.totalBytes > 0) " / ${formatBytes(item.totalBytes)}" else "")

                DownloadStatus.Paused -> listOfNotNull(tr("Paused · {0}%", (item.progress * 100).toInt()), item.error).joinToString(" · ")
                DownloadStatus.Completed -> tr("Downloaded · {0}", formatBytes(item.file.length()))
                DownloadStatus.Failed -> tr("Failed: {0}", item.error)
            }
            Text(
                if (item.automatic) "$state · ${tr("Automatic")}" else state,
                style = MaterialTheme.typography.bodySmall,
                color = if (item.status == DownloadStatus.Failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (item.status == DownloadStatus.Downloading || (item.status == DownloadStatus.Paused && item.progress > 0f)) {
                LinearProgressIndicator(progress = { item.progress }, modifier = Modifier.fillMaxWidth(), drawStopIndicator = {})
            }
        }
        Spacer(Modifier.width(8.dp))
        when (item.status) {
            DownloadStatus.Completed -> IconButton(onClick = ::play) { Icon(painterResource(Res.drawable.play), tr("Play")) }
            DownloadStatus.Downloading, DownloadStatus.Queued ->
                IconButton(onClick = { DownloadManager.pause(item.id) }) { Icon(painterResource(Res.drawable.pause), tr("Pause")) }

            DownloadStatus.Paused, DownloadStatus.Failed ->
                TextButton(onClick = { DownloadManager.resume(item.id) }) { Text(if (item.status == DownloadStatus.Failed) tr("Retry") else tr("Resume")) }
        }
        IconButton(onClick = { DownloadManager.delete(item.id) }) { Icon(painterResource(Res.drawable.delete), tr("Delete")) }
    }
}

/** Small download button with live state, used on movies and episodes */
@Composable
fun DownloadButton(media: com.lagradost.cloudstream4.desktop.data.MediaEntry, playable: Playable) {
    val downloads by DownloadManager.downloads.collectAsState()
    val item = downloads.firstOrNull { it.id == playable.data }
    when (item?.status) {
        null, DownloadStatus.Failed -> IconButton(onClick = { DownloadManager.enqueue(media, playable) }) {
            Icon(painterResource(Res.drawable.download), tr("Download"))
        }

        DownloadStatus.Completed -> Text(tr("Downloaded"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        DownloadStatus.Paused -> TextButton(onClick = { DownloadManager.resume(item.id) }) { Text(tr("Resume")) }
        DownloadStatus.Queued, DownloadStatus.Downloading -> Box(contentAlignment = Alignment.Center, modifier = Modifier.size(40.dp)) {
            CircularProgressIndicator(progress = { item.progress }, modifier = Modifier.size(28.dp))
        }
    }
}
