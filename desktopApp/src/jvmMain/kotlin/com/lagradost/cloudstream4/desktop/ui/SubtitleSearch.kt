package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.SubtitleProviders
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.data.TitleInfo
import com.lagradost.cloudstream4.desktop.data.TitleLookup
import com.lagradost.cloudstream4.desktop.data.OnlineSubtitle
import com.lagradost.cloudstream4.desktop.data.AppDirs
import com.lagradost.cloudstream4.desktop.player.SubtitleLanguage
import com.lagradost.cloudstream4.desktop.player.subtitleLanguages
import com.lagradost.cloudstream4.desktop.data.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Search and pick a subtitle on the subtitle sites, from the player's Subtitles menu */
@Composable
fun SubtitleSearchPanel(
    media: MediaEntry,
    season: Int?,
    episode: Int?,
    onPicked: (File, String, String) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    /** Empty is the one set for subtitles */
    startLanguage: String = "",
) {
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf(media.name) }
    var language by remember { mutableStateOf(startLanguage.ifEmpty { AppData.settings.value.subtitleLanguage }.ifEmpty { SubtitleLanguage.ofApp() }) }
    var results by remember { mutableStateOf<List<OnlineSubtitle>?>(null) }
    var loading by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }

    // Looked up once, the sites find more by IMDb id than by name
    var titleInfo by remember { mutableStateOf(TitleInfo(media.name)) }
    var infoFor by remember { mutableStateOf<String?>(null) }
    fun subtitleQuery() = titleInfo.query(language, season, episode)
    fun search() {
        loading = true
        message = null
        scope.launch {
            results = try {
                if (infoFor != query) {
                    // The year and ids are those of the video, not of another title typed in
                    titleInfo = TitleLookup.find(if (query == media.name) media else MediaEntry(query, "", "", type = media.type))
                    infoFor = query
                }
                SubtitleProviders.search(subtitleQuery())
            } catch (t: Throwable) {
                logError(t)
                message = tr("Could not search: {0}", t.message)
                emptyList()
            }
            loading = false
        }
    }
    LaunchedEffect(language) { search() }

    Surface(modifier.width(560.dp), shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row {
                Text(tr("Search subtitles online"), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                TextButton(onClick = onClose) { Text(tr("Close")) }
            }
            OutlinedTextField(
                query,
                { query = it },
                singleLine = true,
                label = { Text(listOfNotNull(tr("Title"), season?.let { tr("S{0} E{1}", it, episode ?: "") }).joinToString(" · ")) },
                modifier = Modifier.fillMaxWidth().onEnter { search() },
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                subtitleLanguages.forEach { (code, name) ->
                    FilterChip(language == code, { language = code }, label = { Text(name) })
                }
            }
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            message?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            val list = results
            if (list != null && list.isEmpty() && !loading && message == null) Text(tr("No results"))
            LazyColumn(Modifier.heightIn(max = 320.dp)) {
                items(list.orEmpty(), key = { "${it.provider}:${it.id}" }) { subtitle ->
                    Column(
                        Modifier.fillMaxWidth().clickable {
                            message = null
                            loading = true
                            scope.launch {
                                try {
                                    onPicked(SubtitleProviders.download(subtitle, subtitleQuery()), language, subtitle.provider)
                                    onClose()
                                } catch (t: Throwable) {
                                    logError(t)
                                    message = t.message ?: t.javaClass.simpleName
                                }
                                loading = false
                            }
                        }.padding(vertical = 6.dp, horizontal = 4.dp)
                    ) {
                        Text(subtitle.release, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                        Text(
                            listOfNotNull(
                                subtitle.provider,
                                subtitle.language,
                                subtitle.downloads?.let { tr("{0} downloads", it) },
                                if (subtitle.hearingImpaired) tr("Hearing impaired") else null,
                            ).joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            Text(
                tr("From OpenSubtitles, SubSource, Addic7ed and SubDL. Accounts can be added in Settings, SubDL needs one."),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
