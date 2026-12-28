package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream4.desktop.data.Profile
import com.lagradost.cloudstream4.desktop.data.ProfileRules
import com.lagradost.cloudstream4.desktop.data.Profiles
import com.lagradost.cloudstream4.desktop.data.title
import com.lagradost.cloudstream4.desktop.data.tr

/** Which other profiles a phone or TV that several people use may have. [onChange] is only called after the PIN of a profile that has one. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PhoneProfiles(own: String, chosen: Set<String>, profiles: List<Profile>, modifier: Modifier = Modifier, onChange: (String, Boolean) -> Unit) {
    val navigator = LocalNavigator.current
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            tr("For a device that several people use: it can have these profiles as well. It asks who is watching, and offers a new one the next time it syncs at home."),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            profiles.filter { it.id != own }.forEach { profile ->
                val selected = profile.id in chosen
                FilterChip(
                    selected,
                    onClick = {
                        if (selected) onChange(profile.id, false)
                        // The same as for opening it, or a device would be a way around its PIN
                        else navigator.withPin(ProfileRules.toOpen(Profiles.active.value, profile, Profiles.list.value)) { onChange(profile.id, true) }
                    },
                    label = { Text(profile.title) },
                    leadingIcon = { ProfileAvatar(profile.avatar, 20.dp) },
                )
            }
        }
    }
}
