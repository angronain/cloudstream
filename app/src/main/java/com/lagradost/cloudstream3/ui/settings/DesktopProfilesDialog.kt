package com.lagradost.cloudstream3.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.desktopsync.DesktopSync
import com.lagradost.cloudstream3.desktopsync.PairedDesktop
import com.lagradost.cloudstream3.desktopsync.ProfileMatch
import com.lagradost.cloudstream3.ui.account.ProfilePinDialog
import com.lagradost.cloudstream3.ui.settings.SettingsDesktopSyncScreen.message
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream4.compose.BlackButton
import com.lagradost.cloudstream4.compose.WhiteButton
import com.lagradost.cloudstream4.sync.OfferedProfile
import com.lagradost.cloudstream4.sync.SyncFailure
import com.lagradost.cloudstream4.sync.SyncPin
import kotlinx.coroutines.launch

/** The profiles of the computer that [id] is paired with: which account each is here, and those that have none yet */
@Composable
fun DesktopProfilesDialog(id: String, dismiss: () -> Unit) {
    val context = LocalContext.current
    val computers by DesktopSync.computers.collectAsState()
    val computer = computers.firstOrNull { it.id == id }
    if (computer == null) {
        LaunchedEffect(Unit) { dismiss() }
        return
    }
    val accounts = remember(computers) { DataStoreHelper.getAccounts(context) }
    var choosing by remember { mutableStateOf<OfferedProfile?>(null) }
    var busy by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<SyncFailure?>(null) }
    /** Typed once at home the PIN can be asked for without the computer */
    var pin by remember { mutableStateOf<Pair<SyncPin, Int>?>(null) }
    val scope = rememberCoroutineScope()

    pin?.let { (opener, account) -> ProfilePinDialog(listOf(opener), account, { pin = null }) { pin = null } }

    fun take(offer: OfferedProfile, account: Int?) {
        busy = true
        failure = null
        scope.launch {
            failure = DesktopSync.take(computer, offer, account)
            busy = false
            choosing = null
            val taken = DesktopSync.computers.value.firstOrNull { it.id == offer.id }
            if (failure == null && taken != null) pin = taken.person?.pin?.let { it to taken.account }
        }
    }

    val offers = DesktopSync.offersOf(computer)
    AlertDialog(
        containerColor = MaterialTheme.colorScheme.background,
        onDismissRequest = { if (!busy) dismiss() },
        title = { Text(choosing?.let { stringResource(R.string.desktop_sync_profile_where_format, it.profile.name) } ?: stringResource(R.string.desktop_sync_profiles)) },
        text = {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                val offer = choosing
                when {
                    busy -> CircularProgressIndicator(Modifier.size(24.dp))

                    offer != null -> {
                        val choices = ProfileMatch.choices(offer.profile, accounts, computers, DataStoreHelper.selectedKeyIndex)
                        Text(stringResource(R.string.desktop_sync_profile_where_des), Modifier.fillMaxWidth())
                        choices.names.forEachIndexed { index, account ->
                            Choice(account.name, stringResource(R.string.desktop_sync_profile_same_name), first = index == 0) { take(offer, account.keyIndex) }
                        }
                        Choice(stringResource(R.string.desktop_sync_profile_new), offer.profile.name, first = choices.names.isEmpty()) { take(offer, null) }
                        choices.others.forEach { account -> Choice(account.name, stringResource(R.string.desktop_sync_profile_existing)) { take(offer, account.keyIndex) } }
                    }

                    else -> {
                        failure?.let {
                            Text(stringResource(it.message), Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.error)
                        }
                        Text(stringResource(if (offers.isEmpty()) R.string.desktop_sync_profiles_none else R.string.desktop_sync_profiles_des), Modifier.fillMaxWidth())
                        offers.forEachIndexed { index, item ->
                            key(item.id) {
                                val limit = item.profile.maxAge?.let { stringResource(R.string.desktop_sync_profile_limit_format, it) }
                                Choice(stringResource(R.string.desktop_sync_profile_add_format, item.profile.name), limit, first = index == 0) {
                                    if (ProfileMatch.choices(item.profile, accounts, computers, DataStoreHelper.selectedKeyIndex).isCertain) take(item, null) else choosing = item
                                }
                            }
                        }
                        here(computer, computers).forEach { taken ->
                            val account = accounts.firstOrNull { it.keyIndex == taken.account }?.name.orEmpty()
                            Text("$account ↔ ${taken.person?.name.orEmpty()}", Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (taken.follows != true && !taken.person?.name.isNullOrBlank()) {
                                Choice(stringResource(R.string.desktop_sync_profile_follow_format, taken.person?.name.orEmpty())) { DesktopSync.setFollows(taken.id, true) }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { if (choosing == null && !busy) WhiteButton(stringResource(R.string.ok), onClick = dismiss) },
        dismissButton = { if (choosing != null && !busy) BlackButton(stringResource(R.string.cancel)) { choosing = null } },
    )
}

private fun here(computer: PairedDesktop, all: List<PairedDesktop>) = all.filter { it.person != null && it.person.computer == computer.person?.computer }
