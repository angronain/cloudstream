package com.lagradost.cloudstream3.ui.settings

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import com.lagradost.cloudstream3.CommonActivity.activity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.desktopsync.ComputerRemote
import com.lagradost.cloudstream3.desktopsync.DesktopSync
import com.lagradost.cloudstream3.desktopsync.PairedDesktop
import com.lagradost.cloudstream3.ui.remote.ComputerRemoteFragment
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.UIHelper.navigate
import com.lagradost.cloudstream4.compose.ActionDialog
import com.lagradost.cloudstream4.sync.StorageFailure
import com.lagradost.cloudstream4.sync.SyncFailure
import com.mihon.presentation.settings.Preference
import com.mihon.presentation.settings.SearchableSettings
import kotlinx.collections.immutable.persistentListOf
import java.text.DateFormat
import java.util.Date

/** Syncing with the fork's desktop app, see [DesktopSync] */
object SettingsDesktopSyncScreen : SearchableSettings {
    @Composable
    override fun getTitleRes(): String = stringResource(R.string.desktop_sync)

    @get:StringRes
    val SyncFailure.message: Int
        get() = when (this) {
            SyncFailure.OldDesktop -> R.string.desktop_sync_old_desktop
            SyncFailure.OldPhone -> R.string.desktop_sync_old_phone
            SyncFailure.NotPaired -> R.string.desktop_sync_not_paired
            SyncFailure.NotPairing -> R.string.desktop_sync_not_pairing
            SyncFailure.WrongCode -> R.string.desktop_sync_wrong_code
            SyncFailure.Unreachable -> R.string.desktop_sync_unreachable
            SyncFailure.Broken -> R.string.desktop_sync_broken
        }

    @get:StringRes
    private val StorageFailure.message: Int
        get() = when (this) {
            StorageFailure.Password -> R.string.desktop_sync_away_password
            StorageFailure.Full -> R.string.desktop_sync_away_full
            StorageFailure.Clock -> R.string.desktop_sync_away_clock
            StorageFailure.OldApp -> R.string.desktop_sync_old_phone
            else -> R.string.desktop_sync_away_failed
        }

    @Composable
    private fun status(computer: PairedDesktop, failure: SyncFailure?, storageFailure: StorageFailure?, syncing: Boolean): String {
        val state = when {
            syncing -> stringResource(R.string.desktop_sync_syncing)
            failure != null -> stringResource(failure.message)
            storageFailure != null -> stringResource(storageFailure.message)
            computer.storage.isNotEmpty() -> stringResource(R.string.desktop_sync_away)
            else -> null
        }
        val last = if (computer.lastSync == 0L) null else stringResource(
            R.string.desktop_sync_last_format, DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(computer.lastSync))
        )
        return listOfNotNull(state, last).joinToString("\n")
    }

    @Composable
    override fun getPreferences(): List<Preference> {
        val computers by DesktopSync.computers.collectAsState()
        val failures by DesktopSync.failures.collectAsState()
        val storageFailures by DesktopSync.storageFailures.collectAsState()
        val syncing by DesktopSync.syncing.collectAsState()
        val context = LocalContext.current
        val accounts = remember(computers) { DataStoreHelper.getAccounts(context) }

        var pairing by remember { mutableStateOf(false) }
        if (pairing) DesktopPairingDialog { pairing = false }

        var removing by remember { mutableStateOf<PairedDesktop?>(null) }
        removing?.let { computer ->
            ActionDialog(
                title = stringResource(R.string.desktop_sync_remove),
                text = stringResource(R.string.desktop_sync_remove_format, computer.name),
                confirmText = stringResource(R.string.delete),
                dismissText = stringResource(R.string.cancel),
                dismiss = { removing = null },
                confirm = {
                    DesktopSync.remove(computer)
                    removing = null
                }
            )
        }

        var profilesOf by remember { mutableStateOf<String?>(null) }
        profilesOf?.let { id -> DesktopProfilesDialog(id) { profilesOf = null } }

        // Those that further profiles come from, and the ones that were not taken yet
        val profiles = computers.filter { computer -> computer.person != null && (computer.offers.isNotEmpty() || computer.follows != true) }.map { computer ->
            val offers = DesktopSync.offersOf(computer).map { it.profile.name }
            Preference.PreferenceItem.TextPreference(
                title = stringResource(R.string.desktop_sync_profiles_of_format, computer.name),
                subtitle = if (offers.isEmpty()) null else stringResource(R.string.desktop_sync_profiles_new_format, offers.joinToString(", ")),
                icon = painterResource(R.drawable.ic_outline_account_circle_24),
                onClick = { profilesOf = computer.id }
            )
        }

        val remotes = ComputerRemote.computers().map { computer ->
            Preference.PreferenceItem.TextPreference(
                title = stringResource(R.string.computer_remote) + ", " + computer.name,
                subtitle = stringResource(R.string.computer_remote_des),
                icon = painterResource(R.drawable.ic_baseline_computer_24),
                onClick = {
                    activity?.navigate(R.id.action_navigation_global_to_navigation_computer_remote, ComputerRemoteFragment.arguments(computer.id))
                }
            )
        }

        val paired = Preference.PreferenceGroup(
            title = stringResource(R.string.desktop_sync_computers),
            enabled = computers.isNotEmpty(),
            preferenceItems = computers.map { computer ->
                val account = accounts.firstOrNull { it.keyIndex == computer.account }?.name.orEmpty()
                // Which library goes where is what matters when a family shares both
                val names = listOf(computer.name, computer.profile).filter { it.isNotBlank() }.joinToString(", ")
                Preference.PreferenceItem.TextPreference(
                    title = "$account ↔ $names",
                    subtitle = status(computer, failures[computer.id], storageFailures[computer.id], syncing),
                    icon = painterResource(R.drawable.baseline_sync_24),
                    onClick = { removing = computer }
                )
            } + remotes + profiles + Preference.PreferenceItem.TextPreference(
                title = stringResource(R.string.desktop_sync_now),
                enabled = !syncing,
                icon = painterResource(R.drawable.baseline_sync_24),
                onClick = { DesktopSync.syncNow() }
            )
        )
        return persistentListOf(
            paired,
            Preference.PreferenceGroup(
                title = stringResource(R.string.desktop_sync),
                preferenceItems = persistentListOf(
                    Preference.PreferenceItem.TextPreference(
                        title = stringResource(R.string.desktop_sync_add),
                        subtitle = stringResource(R.string.desktop_sync_add_des),
                        icon = painterResource(R.drawable.ic_baseline_add_24),
                        onClick = { pairing = true }
                    ),
                    Preference.PreferenceItem.InfoPreference(stringResource(R.string.desktop_sync_info)),
                )
            )
        )
    }
}
