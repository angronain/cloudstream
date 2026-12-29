package com.lagradost.cloudstream4.desktop.subtitles.words

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.I18n
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.ui.LocalNavigator
import com.lagradost.cloudstream4.desktop.ui.Route
import com.lagradost.cloudstream4.desktop.ui.SwitchRow
import com.lagradost.cloudstream4.desktop.ui.formatBytes
import com.lagradost.cloudstream4.desktop.ui.openInBrowser
import java.net.URI

/** The part of Settings for looking up words */
@Composable
fun WordSettings() {
    val settings by AppData.settings.collectAsState()
    val installed by wordDictionaries.installed.collectAsState()
    val states by wordDictionaries.states.collectAsState()
    val saved by AppData.savedWords.collectAsState()
    val navigator = LocalNavigator.current
    WordSettings(
        settings.wordLookup, settings.pinyin, installed, states, wordDictionaries::bytes, saved.size,
        { AppData.updateSettings { settings -> settings.copy(wordLookup = it) } },
        { AppData.updateSettings { settings -> settings.copy(pinyin = it) } },
        wordDictionaries::download, wordDictionaries::cancel, wordDictionaries::delete, ::openInBrowser,
    ) { navigator.push(Route.Words) }
}

@Composable
internal fun WordSettings(
    on: Boolean,
    pinyin: Boolean,
    installed: Set<String>,
    states: Map<String, DictionaryState>,
    bytes: (String) -> Long,
    savedWords: Int,
    onChange: (Boolean) -> Unit,
    onPinyin: (Boolean) -> Unit,
    onDownload: (DictionarySource) -> Unit,
    onCancel: (String) -> Unit,
    onDelete: (String) -> Unit,
    onOpen: (String) -> Unit,
    onWords: () -> Unit,
) {
    SwitchRow(
        tr("Look up words"),
        tr("Click a word in a subtitle, or press W, to see what it means and save it to a list. It needs a dictionary and works for subtitles that are files, not for those inside the video."),
        on, onChange,
    )
    SwitchRow(
        tr("Pinyin over Chinese subtitles"),
        tr("How each word is said, small above it. It needs a dictionary for Chinese, and is also in the Subtitles menu of the player."),
        pinyin, onPinyin,
    )
    if (savedWords > 0) TextButton(onClick = onWords) { Text(tr("Your words: {0}", savedWords)) }
    if (!on && !pinyin) return
    // Those that explain in the language of the app are what is wanted most
    val sources = remember { DictionarySources.all.sortedByDescending { it.meanings == I18n.current } }
    sources.filter { on || it.language == WordLanguage.Chinese }.forEach { source -> DictionaryRow(source, source.id in installed, states[source.id], bytes, onDownload, onCancel, onDelete, onOpen) }
}

/** The first dictionary for [language] to download, with how that goes, as long as none is there */
@Composable
internal fun DictionaryOffer(language: WordLanguage) {
    val installed by wordDictionaries.installed.collectAsState()
    val states by wordDictionaries.states.collectAsState()
    if (DictionarySources.all.any { it.language == language && it.id in installed }) return
    val source = DictionarySources.all.firstOrNull { it.language == language } ?: return
    DictionaryRow(source, false, states[source.id], wordDictionaries::bytes, wordDictionaries::download, wordDictionaries::cancel, wordDictionaries::delete, ::openInBrowser)
}

@Composable
private fun DictionaryRow(
    source: DictionarySource, isInstalled: Boolean, state: DictionaryState?, bytes: (String) -> Long,
    onDownload: (DictionarySource) -> Unit, onCancel: (String) -> Unit, onDelete: (String) -> Unit, onOpen: (String) -> Unit,
) {
    val small = MaterialTheme.typography.bodySmall
    val gray = MaterialTheme.colorScheme.onSurfaceVariant
    val name = tr("{0} to {1}", languageName(source.language.code), languageName(source.meanings))
    var asks by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(name, style = MaterialTheme.typography.bodyMedium)
                Text("${source.name}, ${source.licence} · " + formatBytes(if (isInstalled) bytes(source.id) else source.bytes), style = small, color = gray)
            }
            @Composable
            fun button(text: String, onClick: () -> Unit) = TextButton(onClick, Modifier.semantics { contentDescription = "$text, $name" }) { Text(text) }
            when {
                state is DictionaryState.Downloading || state == DictionaryState.Preparing -> button(tr("Cancel")) { onCancel(source.id) }
                isInstalled -> button(tr("Delete")) { onDelete(source.id) }
                !asks -> button(tr("Download")) { asks = true }
            }
        }
        when (state) {
            is DictionaryState.Downloading -> {
                LinearProgressIndicator({ (state.done.toFloat() / state.total).coerceIn(0f, 1f) }, Modifier.fillMaxWidth())
                Text(tr("{0} of {1}", formatBytes(state.done), formatBytes(state.total)), style = small, color = gray)
            }
            DictionaryState.Preparing -> {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(tr("Getting it ready"), style = small, color = gray)
            }
            is DictionaryState.Failed -> Text(
                when (state.reason) {
                    DictionaryState.Reason.NoConnection -> tr("The download did not work. Check the connection and try again.")
                    DictionaryState.Reason.WrongFile -> tr("What was downloaded is not the dictionary that was expected, so it was thrown away.")
                    DictionaryState.Reason.Other -> tr("The dictionary could not be saved. Is there enough space on the disk?")
                },
                style = small, color = MaterialTheme.colorScheme.error,
            )
            null -> Unit
        }
        if (asks && !isInstalled && (state == null || state is DictionaryState.Failed)) {
            Text(tr("Download {0} from {1}? It then stays on this computer and works offline.", formatBytes(source.bytes), URI(source.url).host), style = MaterialTheme.typography.bodyMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = {
                    asks = false
                    onDownload(source)
                }) { Text(tr("Download")) }
                TextButton(onClick = { asks = false }) { Text(tr("Cancel")) }
                TextButton(onClick = { onOpen(source.page) }) { Text(tr("About it")) }
                TextButton(onClick = { onOpen(source.licenceUrl) }) { Text(tr("Licence")) }
            }
        }
        if (source.isTei && isInstalled) Text(tr("Made from Wiktionary by WikDict."), style = small, color = gray)
    }
}
