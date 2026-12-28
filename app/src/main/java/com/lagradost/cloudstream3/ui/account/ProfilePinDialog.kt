package com.lagradost.cloudstream3.ui.account

import android.view.ViewGroup
import androidx.activity.ComponentActivity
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.desktopsync.AccountProfiles
import com.lagradost.cloudstream3.ui.settings.Keys
import com.lagradost.cloudstream3.ui.settings.Typed
import com.lagradost.cloudstream4.compose.BlackButton
import com.lagradost.cloudstream4.compose.CloudStreamThemeAppSettings
import com.lagradost.cloudstream4.compose.WhiteButton
import com.lagradost.cloudstream4.sync.PinCheck
import com.lagradost.cloudstream4.sync.SyncPin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The PINs of the computer have this many digits */
private val DIGITS = 4..8

/**
 * Asks for the PIN of one of [openers], who have it on the computer. [account] is what it opens, null for something
 * else than an account. The keys are on the screen, for a remote.
 */
@Composable
fun ProfilePinDialog(openers: List<SyncPin>, account: Int?, onDismissRequest: () -> Unit, onCorrect: () -> Unit) {
    var pin by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<PinCheck?>(null) }
    val scope = rememberCoroutineScope()

    fun check() {
        if (busy || pin.length !in DIGITS) return
        busy = true
        scope.launch {
            val answer = withContext(Dispatchers.Default) { AccountProfiles.check(pin, openers, account) }
            busy = false
            pin = ""
            result = answer
            if (answer == PinCheck.Right) onCorrect()
        }
    }

    AlertDialog(
        containerColor = MaterialTheme.colorScheme.background,
        onDismissRequest = { if (!busy) onDismissRequest() },
        title = {
            val names = openers.map { it.name }.filter { it.isNotBlank() }.distinct()
            Text(if (names.isEmpty()) stringResource(R.string.enter_pin) else stringResource(R.string.desktop_sync_pin_of_format, names.joinToString(" / ")))
        },
        text = {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                // Never the digits themselves, others are looking at a TV too
                Typed("•".repeat(pin.length).ifEmpty { "____" }, spoken = pin.length.toString(), dim = pin.isEmpty())
                val message = when (val last = result) {
                    PinCheck.Wrong -> stringResource(R.string.pin_error_incorrect)
                    PinCheck.Unreachable -> stringResource(R.string.desktop_sync_pin_unreachable)
                    is PinCheck.Wait -> stringResource(R.string.desktop_sync_pin_wait_format, ((last.ms + 999) / 1000).toInt())
                    else -> null
                }
                if (message != null && !busy) Text(
                    message, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.error, textAlign = TextAlign.Center,
                )
                if (busy) CircularProgressIndicator(Modifier.size(24.dp))
                Keys(extra = emptyList(), enabled = !busy, onDelete = { pin = pin.dropLast(1) }) { digit ->
                    if (pin.length < DIGITS.last) pin += digit
                }
            }
        },
        confirmButton = { WhiteButton(stringResource(R.string.ok), onClick = ::check) },
        dismissButton = { BlackButton(stringResource(R.string.cancel)) { if (!busy) onDismissRequest() } },
    )
}

/** The same over a screen that is made of views. [onCancel] is also called when that screen is gone before there was a PIN. */
fun ComponentActivity.askForProfilePin(openers: List<SyncPin>, onCancel: () -> Unit = {}, onCorrect: () -> Unit) {
    val root = findViewById<ViewGroup>(android.R.id.content) ?: return onCancel()
    val view = ComposeView(this)
    var done = false
    fun close(correct: Boolean) {
        if (done) return
        done = true
        root.post { root.removeView(view) }
        if (correct) onCorrect() else onCancel()
    }
    view.setContent {
        DisposableEffect(Unit) { onDispose { close(false) } }
        CloudStreamThemeAppSettings { ProfilePinDialog(openers, null, { close(false) }, { close(true) }) }
    }
    root.addView(view, ViewGroup.LayoutParams(0, 0))
}
