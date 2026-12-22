package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream4.desktop.data.AniList
import com.lagradost.cloudstream4.desktop.data.AniListRules
import com.lagradost.cloudstream4.desktop.data.AniListState
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.tr

const val ANILIST_REDIRECT = "https://anilist.co/api/v2/oauth/pin"

/** The AniList part of Settings */
@Composable
fun AniListSettings() {
    val settings by AppData.settings.collectAsState()
    val state by AniList.state.collectAsState()
    val message by AniList.message.collectAsState()
    Text(
        tr("Keeps your progress on AniList up to date with the anime you watch, sends your lists and ratings there, and uses your AniList ratings for the recommendations."),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    (state as? AniListState.SignedIn)?.let { account ->
        Text(tr("Signed in as {0}", account.username), style = MaterialTheme.typography.bodyMedium)
        SwitchRow(tr("Update progress on AniList"), null, settings.aniListProgress) { value ->
            AppData.updateSettings { it.copy(aniListProgress = value) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            TextButton(onClick = AniList::syncLibrary) { Text(tr("Sync ratings and lists")) }
            TextButton(onClick = AniList::signOut) { Text(tr("Sign out")) }
        }
        message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        return
    }

    val authorizeUrl = AniListRules.authorizeUrl(AniList.clientId)
    if (authorizeUrl == null) {
        Text(tr("AniList needs a client ID, which is free and takes a minute:"), style = MaterialTheme.typography.bodyMedium)
        Text(
            listOf(
                tr("1. Open AniList's developer settings and create a client, with any name."),
                tr("2. Enter {0} as its redirect address.", ANILIST_REDIRECT),
                tr("3. Paste the ID of the client here. Its secret is not needed."),
            ).joinToString("\n"),
            style = MaterialTheme.typography.bodySmall,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            TextButton(onClick = { openInBrowser("https://anilist.co/settings/developer") }) { Text(tr("Open AniList's developer settings")) }
            TextButton(onClick = { copyText(ANILIST_REDIRECT) }) { Text(tr("Copy the redirect address")) }
        }
    }
    // The app has its own client, so this only shows to those who use another one
    if (authorizeUrl == null || settings.aniListClientId.isNotEmpty()) {
        OutlinedTextField(
            value = settings.aniListClientId,
            onValueChange = { value -> AppData.updateSettings { it.copy(aniListClientId = value.trim()) } },
            label = { Text(tr("AniList client ID")) },
            isError = settings.aniListClientId.isNotEmpty() && authorizeUrl == null,
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
    }
    if (authorizeUrl != null) {
        var token by remember { mutableStateOf("") }
        val busy = state == AniListState.SigningIn
        Text(tr("Open AniList, allow the client, then paste the text it shows."), style = MaterialTheme.typography.bodySmall)
        // Whoever has the token can change the account's lists, so it is not shown
        OutlinedTextField(
            token, { token = it }, label = { Text(tr("Text from AniList")) }, singleLine = true,
            visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { openInBrowser(authorizeUrl) }) { Text(tr("Open AniList")) }
            TextButton(enabled = !busy && token.isNotBlank(), onClick = {
                AniList.signIn(token)
                token = ""
            }) { Text(if (busy) tr("Signing in…") else tr("Sign in")) }
        }
    }
    (state as? AniListState.Failed)?.let { Text(it.message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
}

private fun copyText(text: String) =
    java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(java.awt.datatransfer.StringSelection(text), null)
