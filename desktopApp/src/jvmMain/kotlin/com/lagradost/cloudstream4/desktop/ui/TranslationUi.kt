package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.player.SubtitleLanguage
import com.lagradost.cloudstream4.desktop.player.setup.DownloadException
import com.lagradost.cloudstream4.desktop.player.translate.LiveTranslation
import com.lagradost.cloudstream4.desktop.player.translate.SharedEngine
import com.lagradost.cloudstream4.desktop.player.translate.TranslationCache
import com.lagradost.cloudstream4.desktop.player.translate.TranslatorInstaller
import com.lagradost.cloudstream4.desktop.player.translate.TranslatorPackage
import com.lagradost.cloudstream4.desktop.player.translate.TranslatorSetup
import com.lagradost.cloudstream4.desktop.player.translate.TranslatorSetupRunner
import com.lagradost.cloudstream4.desktop.player.translate.TranslatorState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** What a translation is called wherever a subtitle has a name, so it is never taken for a real one */
internal fun LiveTranslation.label(): String = tr("{0} (automatic)", SubtitleLanguage.name(language))

/** The translation that is shown, and an offer for each of [offered] that has no real subtitle */
@Composable
internal fun TranslationItems(slot: SubtitleSlot, offered: List<String>, setup: TranslatorSetupRunner = TranslatorSetup, indent: Dp = 0.dp, translate: (language: String) -> Unit) {
    if (setup.pack == null) return
    val inset = PaddingValues(start = 12.dp + indent, end = 12.dp)
    val shown = slot.translation
    if (shown != null) DropdownMenuItem(
        text = {
            Column {
                Text("✓ ${shown.label()}", fontWeight = FontWeight.Bold)
                when (shown.state) {
                    LiveTranslation.State.Working -> tr("Translating, {0}% done", (shown.progress * 100).toInt())
                    LiveTranslation.State.Stopped -> tr("The translation stopped, choose it again to go on")
                    LiveTranslation.State.Done -> null
                }?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
        },
        onClick = { if (shown.state == LiveTranslation.State.Stopped) translate(shown.language) },
        contentPadding = inset,
    )
    val state by setup.state.collectAsState()
    offered.filter { it != shown?.language }.forEach { language ->
        DropdownMenuItem(
            text = {
                Column {
                    Text(tr("Translate to {0} (automatic)", SubtitleLanguage.name(language)))
                    (state as? TranslatorState.Working)?.let {
                        Text(progressText(it), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            },
            onClick = { translate(language) },
            contentPadding = inset,
        )
    }
}

/** Asks before anything is downloaded, then shows how far it is. Closing it leaves the download running. */
@Composable
internal fun TranslatorDialog(setup: TranslatorSetupRunner = TranslatorSetup, onClose: () -> Unit) {
    val state by setup.state.collectAsState()
    val pack = setup.pack ?: return
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(tr("Translate subtitles on this computer")) },
        text = { Column(Modifier.widthIn(max = 460.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) { TranslatorOffer(state, pack) } },
        confirmButton = {
            when (state) {
                is TranslatorState.Working -> TextButton(onClick = onClose) { Text(tr("Continue in the background")) }
                TranslatorState.Ready -> TextButton(onClick = onClose) { Text(tr("Close")) }
                is TranslatorState.Failed -> TextButton(onClick = setup::start) { Text(tr("Try again")) }
                TranslatorState.Missing -> TextButton(onClick = setup::start) { Text(tr("Download {0}", formatBytes(pack.bytes))) }
            }
        },
        dismissButton = {
            when (state) {
                is TranslatorState.Working -> TextButton(onClick = { setup.delete(); onClose() }) { Text(tr("Cancel the download")) }
                TranslatorState.Ready -> Unit
                else -> TextButton(onClick = { setup.dismiss(); onClose() }) { Text(tr("Not now")) }
            }
        },
    )
}

@Composable
internal fun TranslatorOffer(state: TranslatorState, pack: TranslatorPackage) {
    when (state) {
        is TranslatorState.Working -> TranslatorProgress(state)
        TranslatorState.Ready -> Text(tr("Ready to translate."))
        else -> {
            (state as? TranslatorState.Failed)?.let { Text(reason(it.reason), color = MaterialTheme.colorScheme.error) }
            Text(tr("CloudStream can translate subtitles itself when there are none in your language. This needs a language model of {0}, downloaded once.", formatBytes(pack.bytes)))
            Text(tr("It runs on this computer: nothing you watch is sent anywhere, it is free and works without internet. While it translates it uses about 1.5 GB of memory."))
            Text(
                tr("An automatic translation makes mistakes, above all with jokes, idioms and who is spoken to. The model can be deleted in the settings."),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun progressText(state: TranslatorState.Working): String =
    state.done?.let { tr("Downloading the translator, {0} of {1}", formatBytes(it), formatBytes(state.total)) } ?: tr("Checking the download…")

@Composable
private fun TranslatorProgress(state: TranslatorState.Working) {
    Text(progressText(state), Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodyMedium)
    val done = state.done
    if (done != null) LinearProgressIndicator({ done.toFloat() / state.total }, Modifier.fillMaxWidth()) else LinearProgressIndicator(Modifier.fillMaxWidth())
}

private fun reason(reason: Exception): String = when (reason) {
    is DownloadException.NoSpace -> tr("Not enough disk space, {0} are needed.", formatBytes(reason.neededBytes))
    is DownloadException.NoConnection -> tr("The download stopped. Check the internet connection, it goes on where it was.")
    is DownloadException.WrongFile -> tr("The download is not the file that was published, so it was deleted and not used.")
    is TranslatorInstaller.DoesNotRun -> tr("The translator does not run on this computer.")
    else -> tr("The translator could not be set up: {0}", reason.message)
}

/** The part of the settings about translating, nothing where the app cannot */
@Composable
internal fun TranslationSettings(setup: TranslatorSetupRunner = TranslatorSetup) {
    val pack = setup.pack ?: return
    val settings by AppData.settings.collectAsState()
    val state by setup.state.collectAsState()
    LaunchedEffect(setup) { withContext(Dispatchers.IO) { setup.resume() } }
    SwitchRow(
        tr("Translate subtitles automatically"),
        tr("When there are no subtitles in your language, they are translated on this computer from the original language or English. Without this, the Subtitles menu of the player offers it."),
        settings.translateSubtitles,
    ) { on -> AppData.updateSettings { it.copy(translateSubtitles = on) } }
    var asking by remember { mutableStateOf(false) }
    if (asking) TranslatorDialog(setup) { asking = false }
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    when (val now = state) {
        is TranslatorState.Working -> {
            TranslatorProgress(now)
            TextButton(onClick = setup::delete) { Text(tr("Cancel the download")) }
        }
        TranslatorState.Ready -> {
            val bytes by produceState(pack.bytes, setup) { value = withContext(Dispatchers.IO) { setup.folder.bytes() } }
            Text(
                tr("Translations are made on this computer with {0} by Tencent and llama.cpp, {1} on the disk.", TranslatorPackage.MODEL_NAME, formatBytes(bytes)),
                style = MaterialTheme.typography.bodySmall, color = muted,
            )
            TextButton(onClick = {
                SharedEngine.ofApp.stop()
                setup.delete()
                TranslationCache.ofApp.clear()
            }) { Text(tr("Delete the translator")) }
        }
        else -> {
            (now as? TranslatorState.Failed)?.let { Text(reason(it.reason), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            if (settings.translateSubtitles) Text(tr("The translator has to be downloaded first."), style = MaterialTheme.typography.bodySmall, color = muted)
            // Of a download that did not finish
            val left by produceState(0L, setup, now) { value = withContext(Dispatchers.IO) { setup.folder.bytes() } }
            Row {
                TextButton(onClick = { asking = true }) { Text(tr("Set up the translator ({0})", formatBytes(pack.bytes))) }
                if (left > 0) TextButton(onClick = setup::delete) { Text(tr("Delete the unfinished download ({0})", formatBytes(left))) }
            }
        }
    }
}
