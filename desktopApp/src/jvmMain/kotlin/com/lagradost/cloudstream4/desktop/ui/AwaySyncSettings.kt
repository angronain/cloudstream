package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.sync.Away
import com.lagradost.cloudstream4.desktop.sync.AwayStatus
import com.lagradost.cloudstream4.desktop.sync.AwayStorage
import com.lagradost.cloudstream4.desktop.sync.StorageKind
import com.lagradost.cloudstream4.sync.StorageException
import com.lagradost.cloudstream4.sync.StorageFailure
import com.lagradost.cloudstream4.sync.StorageSchedule
import com.lagradost.cloudstream4.sync.WebDav
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

/** What the part of Settings below does, all of it but [syncNow] waits for the network and gives back what went wrong */
internal interface AwayActions {
    suspend fun test(storage: AwayStorage, password: String): StorageException?
    suspend fun turnOn(storage: AwayStorage, password: String, code: String?, another: Boolean): StorageException?

    /** Opens the browser and waits until the user allowed it there. Null if they did not. */
    suspend fun signIn(address: String, allowHttp: Boolean): Pair<AwayStorage, String>?
    suspend fun code(show: (String) -> Unit): StorageException?
    suspend fun changePassword(password: String): StorageException?
    suspend fun enterCode(code: String): StorageException?
    suspend fun renewCode(): StorageException?
    suspend fun turnOff()
    fun syncNow()
}

private object RealActions : AwayActions {
    override suspend fun test(storage: AwayStorage, password: String) = Away.look { test(Away.complete(storage, password), password) }
    override suspend fun turnOn(storage: AwayStorage, password: String, code: String?, another: Boolean) =
        Away.change { turnOn(Away.complete(storage, password), password, code, another) }

    override suspend fun signIn(address: String, allowHttp: Boolean) =
        Away.signInToNextcloud(address, allowHttp, ::openInBrowser)?.let { AwayStorage(StorageKind.Nextcloud, it.address, it.user, allowHttp) to it.password }

    override suspend fun code(show: (String) -> Unit) = Away.look { show(code()) }
    override suspend fun changePassword(password: String) = Away.change { changePassword(password) }
    override suspend fun enterCode(code: String) = Away.change { enterCode(code) }
    override suspend fun renewCode() = Away.change { renewCode() }
    override suspend fun turnOff() {
        Away.change { turnOff() }
    }

    override fun syncNow() = Away.syncNow()
}

/** The part of Settings for syncing through a storage on the internet */
@Composable
fun AwaySyncSettings() {
    val status by Away.status.collectAsState()
    AwaySyncSettings(status, RealActions)
}

@Composable
internal fun AwaySyncSettings(status: AwayStatus, actions: AwayActions, now: Long = System.currentTimeMillis()) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Hint(tr("Syncs your computers, phones and TVs also when they are not in the same home network, through a WebDAV storage of your own like Koofr or Nextcloud. Everything is encrypted before it leaves your devices, the storage cannot read it."))
        val storage = status.storage
        if (storage == null) Setup(actions) else TurnedOn(status, storage, actions, now)
    }
}

@Composable
private fun Hint(text: String, error: Boolean = false) = Text(
    text, style = MaterialTheme.typography.bodySmall,
    color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
    modifier = if (error) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier,
)

@Composable
private fun Field(value: String, label: String, modifier: Modifier = Modifier, secret: Boolean = false, onChange: (String) -> Unit) = OutlinedTextField(
    value, onChange, label = { Text(label) }, singleLine = true, modifier = modifier.fillMaxWidth(),
    visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Buttons(content: @Composable () -> Unit) = FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) { content() }

/** Runs one thing at a time and keeps what came of it */
private class Work {
    var busy by mutableStateOf(false)
    var failure by mutableStateOf<StorageException?>(null)
    var done by mutableStateOf<String?>(null)

    suspend fun run(done: String? = null, work: suspend () -> StorageException?): Boolean {
        if (busy) return false
        busy = true
        failure = null
        this.done = null
        try {
            failure = work()
        } catch (e: CancellationException) {
            throw e
        } catch (e: StorageException) {
            failure = e
        } finally {
            busy = false
        }
        if (failure == null) this.done = done
        return failure == null
    }
}

@Composable
private fun Outcome(work: Work) {
    work.failure?.let { Hint(awayText(it.failure, it.detail), error = true) }
    work.done?.let { Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
}

@Composable
private fun ColumnScope.Setup(actions: AwayActions) {
    var open by remember { mutableStateOf(false) }
    if (!open) {
        TextButton(onClick = { open = true }) { Text(tr("Set up")) }
        return
    }
    val scope = rememberCoroutineScope()
    val work = remember { Work() }
    var kind by remember { mutableStateOf(StorageKind.Koofr) }
    var address by remember { mutableStateOf("") }
    var user by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var allowHttp by remember { mutableStateOf(false) }
    // From the browser, with the address of the files that nobody has to type
    var signedIn by remember { mutableStateOf<Pair<AwayStorage, String>?>(null) }
    var byHand by remember { mutableStateOf(false) }
    var waiting by remember { mutableStateOf(false) }
    val http = kind != StorageKind.Koofr && WebDav.parse(address)?.isHttps == false

    fun storage() = signedIn?.first ?: AwayStorage(kind, if (kind == StorageKind.Koofr) AwayStorage.KOOFR else address.trim(), user.trim(), allowHttp && http)
    fun secret() = signedIn?.second ?: password.trim()
    fun turnOn(another: Boolean = false) = scope.launch {
        if (work.run { actions.turnOn(storage(), secret(), code.takeIf { it.isNotBlank() && !another }, another) }) password = ""
    }

    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        StorageKind.entries.forEach { choice ->
            FilterChip(kind == choice, enabled = !work.busy, onClick = {
                kind = choice
                signedIn = null
                work.failure = null
                work.done = null
            }, label = { Text(if (choice == StorageKind.Other) tr("Other") else choice.name) })
        }
    }
    when (kind) {
        StorageKind.Koofr -> {
            Hint(tr("Koofr has a free storage. In its Preferences, under Password, make an app password for CloudStream and enter it here. Your own password does not work."))
            TextButton(onClick = { openInBrowser("https://app.koofr.net") }) { Text(tr("Open {0}", "Koofr")) }
        }

        StorageKind.Nextcloud -> Field(address, tr("Address of your Nextcloud")) { address = it; signedIn = null }
        StorageKind.Other -> Field(address, tr("WebDAV address of a folder")) { address = it }
    }
    if (http) {
        Hint(tr("This address does not use https: everyone in the same network can read the password and change the files, but not read your library. It only works in your home network, and phones and TVs do not sync with it."), error = true)
        Row(Modifier.fillMaxWidth().toggleable(allowHttp, role = Role.Checkbox) { allowHttp = it }, verticalAlignment = Alignment.CenterVertically) {
            Checkbox(allowHttp, null)
            Text(tr("Use it anyway"), style = MaterialTheme.typography.bodyMedium)
        }
    }
    val allowed = !http || allowHttp
    val browser = kind == StorageKind.Nextcloud && !byHand
    if (browser) {
        signedIn?.let { Text(tr("Signed in as {0}", it.first.user), style = MaterialTheme.typography.bodyMedium) }
        if (signedIn == null) Buttons {
            TextButton(enabled = !work.busy && allowed && address.isNotBlank(), onClick = {
                scope.launch {
                    val worked = work.run {
                        waiting = true
                        try {
                            signedIn = actions.signIn(address, allowHttp && http)
                        } finally {
                            waiting = false
                        }
                        null
                    }
                    if (worked && signedIn != null) turnOn()
                }
            }) { Text(tr("Sign in with the browser")) }
            TextButton(enabled = !work.busy, onClick = { byHand = true }) { Text(tr("Use an app password")) }
            TextButton(onClick = { open = false }) { Text(tr("Cancel")) }
        }
        if (waiting) Hint(tr("Allow it in the browser, this continues by itself."))
    } else {
        Field(user, if (kind == StorageKind.Koofr) tr("Email") else tr("Username")) { user = it }
        Field(password, if (kind == StorageKind.Other) tr("Password") else tr("App password"), secret = true) { password = it }
    }
    if (!browser || signedIn != null) {
        Field(code, tr("Code from another computer, if one syncs there already")) { code = it }
        val ready = !work.busy && allowed && (signedIn != null || (user.isNotBlank() && password.isNotBlank() && (kind == StorageKind.Koofr || address.isNotBlank())))
        Buttons {
            TextButton(enabled = ready, onClick = { turnOn() }) { Text(tr("Turn on")) }
            TextButton(enabled = ready, onClick = { scope.launch { work.run(tr("It works: files can be written, read and deleted there.")) { actions.test(storage(), secret()) } } }) { Text(tr("Test")) }
            if (work.failure?.failure == StorageFailure.Taken) TextButton(enabled = ready, onClick = { turnOn(another = true) }) { Text(tr("Start a separate library")) }
            TextButton(enabled = !work.busy, onClick = { open = false }) { Text(tr("Cancel")) }
        }
        Hint(tr("The phones and TVs you added get this password from this computer at home. It opens everything else in that storage too, so an account only for this is best. This computer keeps it in the secret store of the system."))
    }
    if (work.busy && !waiting) Hint(tr("Checking…"))
    Outcome(work)
}

private enum class Panel { Code, NewCode, Password, Off }

@Composable
private fun ColumnScope.TurnedOn(status: AwayStatus, storage: AwayStorage, actions: AwayActions, now: Long) {
    val scope = rememberCoroutineScope()
    val work = remember { Work() }
    var panel by remember { mutableStateOf<Panel?>(null) }
    var shownCode by remember { mutableStateOf<String?>(null) }
    var typed by remember(panel, status.failure) { mutableStateOf("") }
    val address = WebDav.parse(storage.address)

    Text(tr("{0} at {1}", storage.user, address?.host ?: storage.address), style = MaterialTheme.typography.bodyMedium)
    val worked = if (status.lastSync == 0L) tr("Not synced yet") else
        tr("Last synced {0}", DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(status.lastSync)))
    Hint(if (status.busy) tr("Syncing…") else worked)
    // A lost connection passes, and the line above says when it last worked
    val failure = status.failure?.takeIf { StorageSchedule.isWorthSaying(it, now - status.failingSince) }
    if (failure != null) Hint(awayText(failure, status.detail), error = true)
    if (status.damaged > 0) Hint(tr("Some files in the storage were changed or put back by something else, and are ignored."))
    if (status.computers.isNotEmpty()) Hint(tr("Other computers: {0}", status.computers.joinToString { it.name }))
    if (address?.isHttps == false) Hint(tr("Only for computers in the home network, phones and TVs need an address with https."))

    if (failure == StorageFailure.Moved) {
        Field(typed, tr("New code from the other computer")) { typed = it }
        TextButton(enabled = !work.busy && typed.isNotBlank(), onClick = { scope.launch { work.run { actions.enterCode(typed) } } }) { Text(tr("Continue")) }
    }
    val askPassword = failure == StorageFailure.Password || panel == Panel.Password
    if (askPassword) {
        Hint(tr("Make a new app password at the storage, enter it here, and then remove the old one there. Phones and TVs get the new one by themselves if the old one still works for a day or two, otherwise at home."))
        Field(typed, tr("New app password"), secret = true) { typed = it }
        Buttons {
            TextButton(enabled = !work.busy && typed.isNotBlank(), onClick = {
                scope.launch { if (work.run(tr("The new password works.")) { actions.changePassword(typed.trim()) }) panel = null }
            }) { Text(tr("Save")) }
            if (panel == Panel.Password) TextButton(onClick = { panel = null }) { Text(tr("Cancel")) }
            else if (panel == null) TextButton(onClick = { panel = Panel.Off }) { Text(tr("Turn off")) }
        }
    }
    when (panel) {
        Panel.Code -> shownCode?.let { code ->
            Text(tr("On the other computer, set up the same storage and enter this code:"), style = MaterialTheme.typography.bodyMedium)
            SelectionContainer {
                Text(code, style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { contentDescription = code.toList().joinToString(" ") })
            }
            Hint(tr("Whoever has this code and the password can read the library of every profile. Keep it like a password: without it and without a computer that is still signed in, nobody can read what is in the storage."))
            TextButton(onClick = { panel = null; shownCode = null }) { Text(tr("Hide")) }
        }

        Panel.NewCode -> {
            Hint(tr("For a computer that was lost or sold. It can no longer read anything new, your other computers ask for the new code and phones and TVs go on by themselves. Change the app password as well."))
            Buttons {
                TextButton(enabled = !work.busy, onClick = {
                    scope.launch {
                        if (work.run { actions.renewCode() ?: actions.code { shownCode = it } }) panel = Panel.Code
                    }
                }) { Text(tr("Make a new code")) }
                TextButton(onClick = { panel = null }) { Text(tr("Cancel")) }
            }
        }

        Panel.Off -> {
            Hint(tr("Your library stays on this computer. Its files are removed from the storage, and its phones and TVs stop using it."))
            Buttons {
                TextButton(enabled = !work.busy, onClick = { scope.launch { work.run { actions.turnOff(); null } } }) { Text(tr("Turn off")) }
                TextButton(onClick = { panel = null }) { Text(tr("Cancel")) }
            }
        }

        else -> if (!askPassword) {
            Buttons {
                TextButton(enabled = !status.busy, onClick = actions::syncNow) { Text(tr("Sync now")) }
                TextButton(enabled = !work.busy, onClick = { scope.launch { if (work.run { actions.code { shownCode = it } }) panel = Panel.Code } }) { Text(tr("Add a computer")) }
                TextButton(onClick = { panel = Panel.Password }) { Text(tr("New password")) }
                TextButton(onClick = { panel = Panel.NewCode }) { Text(tr("New code")) }
                TextButton(onClick = { panel = Panel.Off }) { Text(tr("Turn off")) }
            }
            Hint(tr("Phones and TVs you add below get what they need at home. One that you remove can no longer read anything new, but it still knows the app password: set a new one to lock it out for good."))
        }
    }
    if (work.busy) Hint(tr("Checking…"))
    Outcome(work)
}

/** What went wrong and what to do about it */
internal fun awayText(failure: StorageFailure, detail: String?): String = when (failure) {
    StorageFailure.Unreachable -> tr("The storage does not answer. Check the address and the internet connection.")
    StorageFailure.Certificate -> tr("The certificate of the server is not valid, so nothing was sent there.")
    StorageFailure.NotSecure -> tr("Without https only an address in your home network can be used.")
    StorageFailure.Elsewhere -> tr("The server sends on to {0}. If that is yours, enter that address.", detail.orEmpty())
    StorageFailure.Password -> tr("The name or password is wrong. Use an app password, and wait an hour if you tried often, some storages block after a few wrong ones.")
    StorageFailure.Refused -> tr("The storage does not allow this ({0}). Check that you may write in this folder.", detail.orEmpty())
    StorageFailure.NotFound -> tr("There is no such folder. Check the address.")
    StorageFailure.NotStorage -> tr("There is no WebDAV storage at this address.")
    StorageFailure.Busy -> tr("The storage is busy or takes no more requests for now, it is tried again later.")
    StorageFailure.Full -> tr("The storage is full, so changes from here do not arrive. Make some room there.")
    StorageFailure.Changed -> tr("Another device wrote at the same moment, it is tried again.")
    StorageFailure.Clock -> tr("The clock of this computer or of the storage is wrong by days. Set it right first.")
    StorageFailure.OldApp -> tr("Another device has a newer version of the app. Update this one.")
    StorageFailure.Moved -> tr("Another computer made a new code. Enter it here to go on.")
    StorageFailure.NoLibrary -> tr("This code is wrong, or it belongs to another storage.")
    StorageFailure.Taken -> tr("A computer syncs there already. Enter its code, it is in Settings there under Add a computer.")
    StorageFailure.Removed -> tr("This device was removed.")
    StorageFailure.Broken -> tr("The storage did not work: {0}", detail.orEmpty())
}
