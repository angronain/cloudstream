package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.downloads.AutoDownloads
import com.lagradost.cloudstream4.desktop.downloads.DownloadManager
import com.lagradost.cloudstream4.desktop.downloads.DownloadRules
import com.lagradost.cloudstream4.desktop.generated.resources.Res
import com.lagradost.cloudstream4.desktop.generated.resources.download
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.painterResource

/** Over a show's episode list: downloads the listed [episodes] together, and keeps the next ones downloaded */
@Composable
fun SeasonDownloads(media: MediaEntry, episodes: List<Playable>, wholeSeason: Boolean) {
    val downloads by DownloadManager.downloads.collectAsState()
    val positions by AppData.positions.collectAsState()
    val followed by AutoDownloads.followed.collectAsState()
    val settings by AppData.settings.collectAsState()
    val snackbar = LocalSnackbar.current
    val scope = rememberCoroutineScope()

    val missing = DownloadRules.missing(episodes, downloads)
    val unwatched = missing.filter { (positions[it.data]?.fraction ?: 0f) < WATCHED_FRACTION }
    fun download(chosen: List<Playable>) {
        val added = DownloadManager.enqueueAll(media, chosen)
        val message = if (added < chosen.size) DownloadManager.notice.value else tr("{0} episodes added to the downloads", added)
        scope.launch { message?.let { snackbar.showSnackbar(it) } }
    }

    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(24.dp)) {
        Box {
            var menu by remember { mutableStateOf(false) }
            OutlinedButton(onClick = { menu = true }, enabled = missing.isNotEmpty()) {
                Icon(painterResource(Res.drawable.download), null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(if (missing.isNotEmpty()) tr("Download episodes") else tr("All added to the downloads"))
            }
            DropdownMenu(menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(
                    text = { Text(if (wholeSeason) tr("Whole season ({0} episodes)", missing.size) else tr("All listed ({0} episodes)", missing.size)) },
                    onClick = {
                        menu = false
                        download(missing)
                    },
                )
                DropdownMenuItem(
                    text = { Text(tr("Unwatched only ({0})", unwatched.size)) },
                    enabled = unwatched.isNotEmpty(),
                    onClick = {
                        menu = false
                        download(unwatched)
                    },
                )
            }
        }
        Box(Modifier.weight(1f)) {
            SwitchRow(
                tr("Keep the next episodes downloaded"),
                tr("When you watch an episode, the next {0} are downloaded by themselves", settings.autoDownloadCount),
                media.url in followed,
            ) { on -> AutoDownloads.setFollowed(media, on) }
        }
    }
}
