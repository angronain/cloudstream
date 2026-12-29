package com.lagradost.cloudstream3.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.desktopsync.AccountProfiles
import com.lagradost.cloudstream3.desktopsync.DesktopFinder
import com.lagradost.cloudstream3.desktopsync.DesktopSync
import com.lagradost.cloudstream3.desktopsync.FoundDesktop
import com.lagradost.cloudstream3.desktopsync.PairedDesktop
import com.lagradost.cloudstream3.ui.account.ProfilePinDialog
import com.lagradost.cloudstream3.ui.settings.SettingsDesktopSyncScreen.message
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream4.compose.BlackButton
import com.lagradost.cloudstream4.compose.WhiteButton
import com.lagradost.cloudstream4.compose.focusOutline
import com.lagradost.cloudstream4.compose.rounded
import com.lagradost.cloudstream4.sync.PairingCode
import com.lagradost.cloudstream4.sync.SyncAddress
import com.lagradost.cloudstream4.sync.SyncFailure
import com.lagradost.cloudstream4.sync.SyncPin
import kotlinx.coroutines.launch

private enum class PairingStep { Account, Computer, Address, Code, Done }

/** Picks an account and a computer and takes its code, all with keys on the screen that work with a remote as well as by touch */
@Composable
fun DesktopPairingDialog(dismiss: () -> Unit) {
    val context = LocalContext.current
    // Somebody else's account with a PIN is not for whoever is using this one
    val accounts = remember {
        DataStoreHelper.getAccounts(context).filter { !AccountProfiles.hasLock(it) || it.keyIndex == DataStoreHelper.selectedKeyIndex }
    }
    var account by remember { mutableStateOf(accounts.firstOrNull { it.keyIndex == DataStoreHelper.selectedKeyIndex } ?: accounts.first()) }
    var step by remember { mutableStateOf(if (accounts.size > 1) PairingStep.Account else PairingStep.Computer) }
    val found = remember { mutableStateListOf<FoundDesktop>() }
    var address by remember { mutableStateOf<SyncAddress?>(null) }
    var typed by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var failure by remember { mutableStateOf<SyncFailure?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var paired by remember { mutableStateOf<PairedDesktop?>(null) }
    /** Typed once at home the PIN can be asked for without the computer */
    var pin by remember { mutableStateOf<SyncPin?>(null) }
    var profiles by remember { mutableStateOf(false) }

    pin?.let { opener -> ProfilePinDialog(listOf(opener), account.keyIndex, { pin = null }) { pin = null } }
    paired?.takeIf { profiles }?.let {
        DesktopProfilesDialog(it.id, dismiss)
        return
    }

    if (step == PairingStep.Computer) LaunchedEffect(Unit) {
        DesktopFinder.find(context).collect { desktop -> if (found.none { it.address == desktop.address }) found += desktop }
    }

    fun pair(code: String) {
        val to = address ?: return
        busy = true
        failure = null
        scope.launch {
            failure = DesktopSync.pair(to, code, account.keyIndex)
            busy = false
            if (failure == null) {
                step = PairingStep.Done
                paired = DesktopSync.computers.value.lastOrNull { it.account == account.keyIndex && it.address == to }
                pin = paired?.person?.pin
            }
        }
    }

    fun useTyped() {
        val parsed = SyncAddress.parse(typed) ?: return
        address = parsed
        step = PairingStep.Code
    }

    AlertDialog(
        containerColor = MaterialTheme.colorScheme.background,
        onDismissRequest = { if (!busy) dismiss() },
        title = {
            Text(
                stringResource(
                    when (step) {
                        PairingStep.Account -> R.string.desktop_sync_account
                        PairingStep.Computer -> R.string.desktop_sync_computer
                        PairingStep.Address -> R.string.desktop_sync_address
                        PairingStep.Code -> R.string.desktop_sync_code
                        PairingStep.Done -> R.string.desktop_sync_done
                    }
                )
            )
        },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                when (step) {
                    PairingStep.Account -> accounts.forEach { item ->
                        Choice(item.name, first = item == accounts.first()) {
                            account = item
                            step = PairingStep.Computer
                        }
                    }

                    PairingStep.Computer -> {
                        Text(stringResource(R.string.desktop_sync_computer_des), Modifier.fillMaxWidth())
                        found.forEach { desktop ->
                            Choice(desktop.name, desktop.address.toString()) {
                                address = desktop.address
                                step = PairingStep.Code
                            }
                        }
                        Choice(stringResource(R.string.desktop_sync_type_address), first = true) { step = PairingStep.Address }
                        CircularProgressIndicator(Modifier.size(24.dp))
                    }

                    PairingStep.Address -> {
                        Text(stringResource(R.string.desktop_sync_address_des), Modifier.fillMaxWidth())
                        Typed(typed.ifEmpty { "192.168." }, dim = typed.isEmpty())
                        Keys(extra = listOf('.', ':'), enabled = true, onDelete = { typed = typed.dropLast(1) }) { if (typed.length < 45) typed += it }
                    }

                    PairingStep.Code -> {
                        Typed(code.padEnd(PairingCode.DIGITS, '_').chunked(3).joinToString(" "), spoken = code.toList().joinToString(" "))
                        failure?.let {
                            Text(
                                stringResource(it.message), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                color = MaterialTheme.colorScheme.error, textAlign = TextAlign.Center,
                            )
                        }
                        if (busy) CircularProgressIndicator(Modifier.size(24.dp))
                        Keys(extra = emptyList(), enabled = !busy, onDelete = { code = code.dropLast(1) }) { digit ->
                            // After a wrong one, the next key starts again
                            if (code.length == PairingCode.DIGITS) code = ""
                            code += digit
                            if (code.length == PairingCode.DIGITS) pair(code)
                        }
                    }

                    PairingStep.Done -> {
                        Text(stringResource(R.string.desktop_sync_done_des), Modifier.fillMaxWidth())
                        val offers = paired?.let(DesktopSync::offersOf).orEmpty().map { it.profile.name }
                        if (offers.isNotEmpty()) Choice(stringResource(R.string.desktop_sync_profiles_new_format, offers.joinToString(", ")), first = true) { profiles = true }
                    }
                }
            }
        },
        confirmButton = {
            when (step) {
                PairingStep.Address -> WhiteButton(stringResource(R.string.ok), onClick = ::useTyped)
                PairingStep.Done -> WhiteButton(stringResource(R.string.ok), onClick = dismiss)
                else -> {}
            }
        },
        dismissButton = {
            if (step != PairingStep.Done) BlackButton(stringResource(R.string.cancel)) { if (!busy) dismiss() }
        }
    )
}

@Composable
internal fun Typed(text: String, spoken: String = text, dim: Boolean = false) = Text(
    text,
    Modifier.semantics {
        contentDescription = spoken
        liveRegion = LiveRegionMode.Polite
    },
    style = MaterialTheme.typography.headlineMedium,
    color = if (dim) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onBackground,
)

@Composable
internal fun Choice(text: String, details: String? = null, first: Boolean = false, onClick: () -> Unit) {
    val focus = remember { FocusRequester() }
    Column(
        Modifier.fillMaxWidth().focusRequester(focus).focusOutline().rounded().clickable(role = Role.Button, onClick = onClick).padding(12.dp)
    ) {
        Text(text, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onBackground)
        if (details != null) Text(details, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    // Something has to have the focus for a remote to start from
    if (first) LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
}

/** Number keys on the screen. A remote reaches them all with its arrows, and one with number keys can use those. */
@Composable
internal fun Keys(extra: List<Char>, enabled: Boolean, onDelete: () -> Unit, onKey: (Char) -> Unit) {
    val focus = remember { FocusRequester() }
    val delete = stringResource(R.string.delete)
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    Column(
        Modifier.widthIn(max = 280.dp).onPreviewKeyEvent { event ->
            val char = event.utf16CodePoint.toChar()
            if (event.type != KeyEventType.KeyDown || !(char in '0'..'9' || char in extra)) return@onPreviewKeyEvent false
            if (enabled) onKey(char)
            true
        },
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        val rows = listOf("123", "456", "789").map { it.toList() } + listOf(listOfNotNull(extra.getOrNull(0), '0', extra.getOrNull(1)))
        rows.forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                row.forEach { char ->
                    PadKey(char.toString(), char.toString(), Modifier.weight(1f).then(if (char == '5') Modifier.focusRequester(focus) else Modifier)) { if (enabled) onKey(char) }
                }
                if (row == rows.last()) PadKey("⌫", delete, Modifier.weight(1f)) { if (enabled) onDelete() }
            }
        }
    }
}

@Composable
internal fun PadKey(text: String, description: String, modifier: Modifier, onClick: () -> Unit) = Box(
    modifier.height(48.dp).focusOutline().rounded().clickable(role = Role.Button, onClick = onClick).semantics { contentDescription = description },
    contentAlignment = Alignment.Center,
) {
    Text(text, style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onBackground)
}
