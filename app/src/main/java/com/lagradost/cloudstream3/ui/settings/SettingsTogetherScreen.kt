package com.lagradost.cloudstream3.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.together.TextDialog
import com.lagradost.cloudstream3.together.TogetherHost
import com.lagradost.cloudstream3.together.TogetherSettings
import com.lagradost.cloudstream4.together.RelayAddress
import com.mihon.presentation.settings.Preference
import com.mihon.presentation.settings.SearchableSettings
import kotlinx.collections.immutable.persistentListOf

/** Watching the same as others at the same time, see [com.lagradost.cloudstream3.together.Together] */
object SettingsTogetherScreen : SearchableSettings {
    @Composable
    override fun getTitleRes(): String = stringResource(R.string.together)

    @Composable
    override fun getPreferences(): List<Preference> {
        val name by TogetherSettings.name.collectAsState()
        val relay by TogetherSettings.relay.collectAsState()
        var isNaming by remember { mutableStateOf(false) }
        var isAddressing by remember { mutableStateOf(false) }

        if (isNaming) TextDialog(stringResource(R.string.together_name), name, { isNaming = false }) {
            TogetherSettings.setName(it)
            true
        }
        // Only whoever types it sees the key, the page itself shows where the relay is
        if (isAddressing) TextDialog(
            stringResource(R.string.together_relay), TogetherSettings.typedRelay(), { isAddressing = false }, stringResource(R.string.together_relay_wrong), TogetherSettings::setRelay,
        )

        val address = relay
        return persistentListOf(
            Preference.PreferenceGroup(
                title = stringResource(R.string.together),
                preferenceItems = persistentListOf(
                    Preference.PreferenceItem.TextPreference(
                        title = stringResource(R.string.together),
                        subtitle = stringResource(R.string.together_des),
                        icon = painterResource(R.drawable.ic_baseline_group_24),
                        onClick = { TogetherHost.show() }
                    ),
                    Preference.PreferenceItem.TextPreference(
                        title = stringResource(R.string.together_name),
                        subtitle = name.ifBlank { stringResource(R.string.together_somebody) },
                        icon = painterResource(R.drawable.ic_outline_account_circle_24),
                        onClick = { isNaming = true }
                    ),
                    Preference.PreferenceItem.TextPreference(
                        title = stringResource(R.string.together_relay),
                        subtitle = when {
                            address == null -> stringResource(R.string.together_relay_none)
                            address == RelayAddress.BUILT_IN -> stringResource(R.string.together_relay_built_in)
                            address.key.isEmpty() -> address.name + "\n" + stringResource(R.string.together_relay_no_key)
                            else -> address.name + "\n" + stringResource(R.string.together_relay_key)
                        },
                        icon = painterResource(R.drawable.ic_baseline_public_24),
                        onClick = { isAddressing = true }
                    ),
                    Preference.PreferenceItem.InfoPreference(stringResource(R.string.together_relay_info)),
                )
            )
        )
    }
}
