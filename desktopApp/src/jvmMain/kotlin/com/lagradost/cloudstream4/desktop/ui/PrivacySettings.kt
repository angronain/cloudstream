package com.lagradost.cloudstream4.desktop.ui

import android.webkit.DesktopCookies
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun PrivacySettings() {
    val settings by AppData.settings.collectAsState()
    SwitchRow(
        tr("Only stream with a VPN on"),
        tr("Videos and downloads wait while the internet is not reached through a VPN, and go on once it is. Searching and extensions still work without one."),
        settings.vpnOnly,
    ) { on -> AppData.updateSettings { it.copy(vpnOnly = on) } }

    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf<Boolean?>(null) }
    TextButton(
        enabled = state != false,
        onClick = {
            state = false
            scope.launch {
                try {
                    withContext(Dispatchers.IO) { DesktopCookies.forgetAll() }
                    state = true
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    logError(e)
                    state = null
                }
            }
        },
    ) { Text(if (state == true) tr("Cookies cleared") else tr("Clear cookies")) }
    Text(
        tr("Each extension only sees the cookies of its own web pages, and they are gone when CloudStream closes. This clears all of them now. Accounts that extensions keep in their own settings stay."),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
