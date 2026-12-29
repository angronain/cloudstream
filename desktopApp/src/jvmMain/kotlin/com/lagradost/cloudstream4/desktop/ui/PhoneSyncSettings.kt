package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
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
import com.lagradost.cloudstream4.desktop.data.Profile
import com.lagradost.cloudstream4.desktop.data.Profiles
import com.lagradost.cloudstream4.desktop.data.title
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.sync.PairedPhone
import com.lagradost.cloudstream4.desktop.sync.PhoneSync
import com.lagradost.cloudstream4.desktop.sync.PhoneSyncState
import com.lagradost.cloudstream4.sync.PairingCode
import kotlinx.coroutines.delay
import java.text.DateFormat
import java.util.Date

/** The part of Settings for syncing with the Android app */
@Composable
fun PhoneSyncSettings() {
    val settings by AppData.settings.collectAsState()
    val state by PhoneSync.state.collectAsState()
    val phones by PhoneSync.pairings.phones.collectAsState()
    val pairing by PhoneSync.pairings.pairing.collectAsState()
    val profile by Profiles.active.collectAsState()
    // A code nobody is looking at anymore should not work either
    DisposableEffect(Unit) { onDispose { PhoneSync.pairings.stopPairing() } }

    PhoneSyncSettings(settings.phoneSync, state, phones.filter { it.profileId == profile.id }, pairing?.takeIf { it.second.id == profile.id }, {
        AppData.updateSettings { settings -> settings.copy(phoneSync = it) }
        PhoneSync.start()
    }, PhoneSync.pairings::startPairing, PhoneSync.pairings::stopPairing, PhoneSync.pairings::remove)
}

@Composable
internal fun PhoneSyncSettings(
    on: Boolean,
    state: PhoneSyncState,
    phones: List<PairedPhone>,
    pairing: Pair<PairingCode, Profile>?,
    onChange: (Boolean) -> Unit,
    onPair: () -> Unit,
    onStop: () -> Unit,
    onRemove: (String) -> Unit,
) {
    SwitchRow(
        tr("Sync with phones and TVs"),
        tr("Keeps lists, history and watched progress the same in the CloudStream app on your Android phone or TV, over your home network and without an account. Both apps have to be open."),
        on, onChange,
    )
    if (on) {
        val small = MaterialTheme.typography.bodySmall
        val gray = MaterialTheme.colorScheme.onSurfaceVariant
        val settings by AppData.settings.collectAsState()
        SwitchRow(
            tr("Remote control from phones"),
            tr("At home, the phones added here can show and control what plays on this computer, and open titles on it. Never past the PIN of a profile."),
            settings.phoneRemote,
        ) { on -> AppData.updateSettings { it.copy(phoneRemote = on) } }
        (state as? PhoneSyncState.Failed)?.let { Text(tr("Could not start: {0}", it.message), style = small, color = MaterialTheme.colorScheme.error) }
        val profiles by Profiles.list.collectAsState()
        val all by PhoneSync.pairings.phones.collectAsState()
        // The device whose profiles are shown
        var shared by remember { mutableStateOf<String?>(null) }
        phones.forEach { phone ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(if (phone.account.isBlank()) phone.name else "${phone.name} (${phone.account})", style = MaterialTheme.typography.bodyMedium)
                    val last = if (phone.lastSync == 0L) tr("Not synced yet") else
                        tr("Last synced {0}", DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(phone.lastSync)))
                    Text(last, style = small, color = gray)
                }
                if (PhoneSync.pairings.canHaveMore(phone) && profiles.size > 1) {
                    TextButton(onClick = { shared = if (shared == phone.id) null else phone.id }) { Text(tr("Profiles")) }
                }
                TextButton(onClick = { onRemove(phone.id) }, Modifier.semantics { contentDescription = tr("Remove {0}", phone.name) }) { Text(tr("Remove")) }
            }
            if (shared == phone.id) {
                val further = all.filter { it.device == phone.id }
                PhoneProfiles(phone.profileId, further.mapTo(HashSet()) { it.profileId }, profiles) { profile, allowed ->
                    if (allowed) PhoneSync.pairings.allow(phone.id, profile) else further.filter { it.profileId == profile }.forEach { onRemove(it.id) }
                }
            }
        }
        if (pairing == null) {
            TextButton(onClick = onPair, enabled = state is PhoneSyncState.Listening) { Text(tr("Add a phone or TV")) }
        } else {
            val (code, profile) = pairing
            var open by remember(code) { mutableStateOf(code.isOpen) }
            LaunchedEffect(code) {
                while (code.isOpen) delay(500)
                open = false
            }
            if (open) {
                Text(tr("On the phone or TV, open Settings, Sync with a computer, and enter this code:"), style = MaterialTheme.typography.bodyMedium)
                Text(
                    code.code.chunked(3).joinToString(" "), style = MaterialTheme.typography.headlineMedium,
                    // Read as digits, not as a number
                    modifier = Modifier.semantics { contentDescription = code.code.toList().joinToString(" ") },
                )
                val also by PhoneSync.pairings.also.collectAsState()
                // The main profile has no name of its own until there are others
                if (also.isEmpty() && (profile.name.isNotBlank() || profiles.size > 1)) {
                    Text(tr("It will sync with the profile {0} only.", profile.title), style = small, color = gray)
                }
                if (profiles.size > 1 && profile.maxAge == null) {
                    PhoneProfiles(profile.id, also, profiles, onChange = PhoneSync.pairings::allowNext)
                }
                (state as? PhoneSyncState.Listening)?.addresses?.takeIf { it.isNotEmpty() }?.let { addresses ->
                    SelectionContainer {
                        Text(tr("If it does not find this computer, enter this address there: {0}", addresses.joinToString(tr(" or "))), style = small, color = gray)
                    }
                }
            } else {
                Text(tr("The code no longer works, it is only for three tries and five minutes."), style = small, color = gray)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (!open) TextButton(onClick = onPair) { Text(tr("New code")) }
                TextButton(onClick = onStop) { Text(tr("Cancel")) }
            }
        }
    }
}
