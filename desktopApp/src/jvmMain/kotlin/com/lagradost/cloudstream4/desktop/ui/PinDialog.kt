package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.lagradost.cloudstream4.compose.WhiteButton
import com.lagradost.cloudstream4.desktop.data.PinHash
import com.lagradost.cloudstream4.desktop.data.PinResult
import com.lagradost.cloudstream4.desktop.data.Profile
import com.lagradost.cloudstream4.desktop.data.Profiles
import com.lagradost.cloudstream4.desktop.data.title
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.generated.resources.Res
import com.lagradost.cloudstream4.desktop.generated.resources.lock
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.painterResource

/** Asks for the PIN [Navigator.pinRequest] wants, nothing when it wants none */
@Composable
fun PinDialog(navigator: Navigator) {
    val request = navigator.pinRequest ?: return
    Dialog(onDismissRequest = { navigator.pinRequest = null }) {
        PinCard(request, onCancel = { navigator.pinRequest = null }) {
            navigator.pinRequest = null
            request.onRight()
        }
    }
}

@Composable
internal fun PinCard(request: PinRequest, onCancel: () -> Unit, onRight: () -> Unit) {
    val scope = rememberCoroutineScope()
    val focus = remember { FocusRequester() }
    var pin by remember { mutableStateOf("") }
    var checking by remember { mutableStateOf(false) }
    var wrong by remember { mutableStateOf(false) }
    var waitMs by remember { mutableLongStateOf(Profiles.pinWaitMs()) }
    LaunchedEffect(Unit) { focus.requestFocus() }
    LaunchedEffect(waitMs > 0) {
        while (waitMs > 0) {
            delay(250)
            waitMs = Profiles.pinWaitMs()
        }
    }
    fun check() {
        if (checking || waitMs > 0 || !PinHash.isValid(pin)) return
        checking = true
        scope.launch {
            val result = Profiles.checkPin(pin, request.openers)
            checking = false
            if (result == PinResult.Right) return@launch onRight()
            pin = ""
            wrong = true
            waitMs = (result as? PinResult.Wait)?.ms ?: 0
        }
    }

    Column(
        Modifier.widthIn(max = 380.dp).clip(RoundedCornerShape(24.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh).padding(28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (request.openers.size == 1) ProfileAvatar(request.openers.single().avatar, 64.dp)
        else Icon(painterResource(Res.drawable.lock), null, Modifier.size(32.dp), tint = MaterialTheme.colorScheme.onSurface)
        Text(
            tr("Enter the PIN of {0}", request.openers.map { it.title }.distinct().joinToString(tr(" or "))),
            style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurface,
        )
        PinField(pin, { pin = it; wrong = false }, tr("PIN"), Modifier.fillMaxWidth().focusRequester(focus).onEnter(::check))
        Box(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
            val message = when {
                waitMs > 0 -> tr("Too many wrong PINs. Try again in {0} s", (waitMs + 999) / 1000)
                checking -> tr("Checking…")
                wrong -> tr("Wrong PIN")
                else -> ""
            }
            Text(
                message, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center,
                color = if (checking) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
            )
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
            TextButton(onClick = onCancel) { Text(tr("Cancel")) }
            TextButton(onClick = ::check, enabled = !checking && waitMs <= 0 && PinHash.isValid(pin)) { Text(tr("Continue")) }
        }
    }
}

/** Takes only digits, and shows dots */
@Composable
internal fun PinField(value: String, onChange: (String) -> Unit, label: String, modifier: Modifier = Modifier, isError: Boolean = false) {
    OutlinedTextField(
        value = value,
        onValueChange = { text -> onChange(text.filter { it in '0'..'9' }.take(PinHash.DIGITS.last)) },
        label = { Text(label) },
        singleLine = true,
        isError = isError,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
        shape = RoundedCornerShape(14.dp),
        modifier = modifier,
    )
}

/**
 * Shows [content] only after one of the [openers]' PINs, as long as it stays open. Right away when there are none.
 */
@Composable
fun PinGate(openers: List<Profile>, title: String, content: @Composable () -> Unit) {
    val navigator = LocalNavigator.current
    var open by remember { mutableStateOf(false) }
    if (open || openers.isEmpty()) return content()
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
    ) {
        Icon(painterResource(Res.drawable.lock), null, Modifier.size(40.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        Text(
            tr("This profile has an age limit, so this needs the PIN of a profile without one."),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center,
        )
        WhiteButton(tr("Enter PIN")) { navigator.withPin(openers) { open = true } }
    }
}
