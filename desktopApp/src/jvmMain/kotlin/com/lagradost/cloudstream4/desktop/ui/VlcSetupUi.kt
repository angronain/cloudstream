package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.AppDirs
import com.lagradost.cloudstream4.desktop.data.OperatingSystem
import com.lagradost.cloudstream4.desktop.data.PlayerKind
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.generated.resources.Res
import com.lagradost.cloudstream4.desktop.generated.resources.arrow_back
import com.lagradost.cloudstream4.desktop.player.Vlc
import com.lagradost.cloudstream4.desktop.player.setup.LinuxInstall
import com.lagradost.cloudstream4.desktop.player.setup.LinuxInstallState
import com.lagradost.cloudstream4.desktop.player.setup.LinuxInstaller
import com.lagradost.cloudstream4.desktop.player.setup.LinuxPlan
import com.lagradost.cloudstream4.desktop.player.setup.LinuxProblem
import com.lagradost.cloudstream4.desktop.player.setup.VlcPackage
import com.lagradost.cloudstream4.desktop.player.setup.VlcSetup
import com.lagradost.cloudstream4.desktop.player.setup.VlcSetupException
import com.lagradost.cloudstream4.desktop.player.setup.VlcSetupState
import com.lagradost.cloudstream4.desktop.player.setup.VlcSetupStep
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.painterResource
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection

/**
 * If the built-in player can be used, null while that is not known. Starts setting VLC up when there is none, before
 * it says so, and looks again once that is done.
 */
@Composable
fun rememberVlcAvailable(player: PlayerKind): Boolean? {
    val ready = VlcSetup.state.collectAsState().value == VlcSetupState.Ready
    var known by remember { mutableStateOf(if (Vlc.isStarted) ready to Vlc.isAvailable else null) }
    // Starting VLC takes a moment the first time, do it off the UI thread
    LaunchedEffect(ready, player) {
        if (known?.second == true) return@LaunchedEffect
        known = ready to withContext(Dispatchers.IO) {
            Vlc.lookAgain()
            Vlc.isAvailable.also { available -> if (!available && player == PlayerKind.Internal) VlcSetup.startIfNeeded() }
        }
    }
    return known?.takeIf { it.second || it.first == ready }?.second
}

/** If VLC is being set up or installed right now */
@Composable
fun rememberVlcSettingUp(): Boolean {
    val setup by VlcSetup.state.collectAsState()
    if (AppDirs.os != OperatingSystem.Linux) return setup is VlcSetupState.Working
    val install by LinuxInstaller.ofApp.state.collectAsState()
    return install is LinuxInstallState.Asking || install is LinuxInstallState.Installing
}

/** In place of the player while VLC is being set up, the video starts after it */
@Composable
fun VlcSetupScreen(title: String, onBack: () -> Unit) {
    val setup by VlcSetup.state.collectAsState()
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        IconButton(onClick = onBack, modifier = Modifier.padding(horizontal = 24.dp, vertical = 20.dp)) {
            Icon(painterResource(Res.drawable.arrow_back), tr("Back"), tint = Color.White)
        }
        Column(
            Modifier.align(Alignment.Center).widthIn(max = 460.dp).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(title, style = MaterialTheme.typography.titleLarge, color = Color.White, textAlign = TextAlign.Center)
            if (AppDirs.os == OperatingSystem.Linux) {
                val install by LinuxInstaller.ofApp.state.collectAsState()
                LinuxProgress(install, LinuxInstaller.ofApp::cancel, Color.White)
            }
            (setup as? VlcSetupState.Working)?.let { working ->
                Text(
                    tr("CloudStream plays videos with VLC and is getting its own copy of it. This happens once, the video starts right after."),
                    style = MaterialTheme.typography.bodyMedium, color = Color.White.copy(alpha = 0.7f), textAlign = TextAlign.Center,
                )
                VlcProgress(working, Color.White)
                TextButton(onClick = VlcSetup::cancel) { Text(tr("Cancel")) }
            }
        }
    }
}

/** At the bottom of the window on a start without VLC, which is also what begins setting it up */
@Composable
fun VlcSetupBanner(modifier: Modifier = Modifier) {
    val settings by AppData.settings.collectAsState()
    val state by VlcSetup.state.collectAsState()
    LaunchedEffect(settings.player) {
        if (settings.player != PlayerKind.Internal) return@LaunchedEffect
        // After the rest of the app
        delay(2_000)
        withContext(Dispatchers.IO) { VlcSetup.startIfNeeded() }
    }
    // How it ended is only worth saying to someone who saw it start
    var sawWorking by remember { mutableStateOf(false) }
    LaunchedEffect(state is VlcSetupState.Working) {
        if (state is VlcSetupState.Working) sawWorking = true
        else {
            delay(6_000)
            sawWorking = false
        }
    }
    val shown = state is VlcSetupState.Working || state is VlcSetupState.Failed || sawWorking && state != VlcSetupState.Idle
    if (!shown) return
    Surface(modifier.padding(16.dp).width(400.dp), shape = RoundedCornerShape(12.dp), tonalElevation = 6.dp, shadowElevation = 6.dp) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            when (val now = state) {
                is VlcSetupState.Working -> {
                    VlcProgress(now)
                    Text(
                        tr("For the built-in player, from VideoLAN. It is only for CloudStream and changes nothing else."),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TextButton(onClick = VlcSetup::cancel, modifier = Modifier.align(Alignment.End)) { Text(tr("Cancel")) }
                }
                is VlcSetupState.Failed -> {
                    Text(reason(now.reason), style = MaterialTheme.typography.bodyMedium)
                    Row(Modifier.align(Alignment.End)) {
                        TextButton(onClick = VlcSetup::dismiss) { Text(tr("Close")) }
                        TextButton(onClick = VlcSetup::start) { Text(tr("Try again")) }
                    }
                }
                VlcSetupState.Cancelled -> Text(tr("VLC was not set up. You can do it later in the settings."), style = MaterialTheme.typography.bodyMedium)
                VlcSetupState.Ready -> Text(tr("VLC is ready."), style = MaterialTheme.typography.bodyMedium)
                VlcSetupState.Idle -> Unit
            }
        }
    }
}

/** The part of the settings about VLC */
@Composable
fun VlcStatus() {
    val state by VlcSetup.state.collectAsState()
    (state as? VlcSetupState.Working)?.let { working ->
        VlcProgress(working)
        TextButton(onClick = VlcSetup::cancel) { Text(tr("Cancel")) }
        return
    }
    // Looked up off the UI thread, null until known
    var installed by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(state) {
        installed = withContext(Dispatchers.IO) {
            Vlc.lookAgain()
            Vlc.isInstalled
        }
    }
    when (installed) {
        true -> Text(
            tr("VLC found, the built-in player is available."),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        false -> VlcMissing()
        null -> Unit
    }
}

/** Why the built-in player cannot be used, and what to do about it */
@Composable
fun VlcMissing() {
    val state by VlcSetup.state.collectAsState()
    val scope = rememberCoroutineScope()
    val error = MaterialTheme.colorScheme.error
    val pack = VlcSetup.pack
    Vlc.problem?.let { Text(it, color = error, style = MaterialTheme.typography.bodySmall) }
    when {
        AppDirs.os == OperatingSystem.Linux -> LinuxVlcInstall(LinuxPlan.ofThisComputer, LinuxInstaller.ofApp) { scope.launch(Dispatchers.IO) { VlcSetup.checkAgain() } }
        // Its own copy is there and still does not play, another one would not either
        pack == null || state == VlcSetupState.Ready -> {
            Text(
                tr("The built-in player needs VLC installed. Install it from videolan.org to play inside CloudStream."),
                color = error, style = MaterialTheme.typography.bodySmall,
            )
            TextButton(onClick = { openInBrowser(VIDEOLAN) }) { Text(tr("Download VLC")) }
        }
        else -> {
            val failed = (state as? VlcSetupState.Failed)?.reason
            Text(failed?.let { reason(it) } ?: offer(pack), color = error, style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = VlcSetup::start) { Text(if (failed != null) tr("Try again") else tr("Set up VLC")) }
                TextButton(onClick = { openInBrowser(VIDEOLAN) }) { Text(tr("Download VLC myself")) }
            }
        }
    }
}

/** Installs the distribution's VLC on a click, or shows the command where the app cannot */
@Composable
internal fun LinuxVlcInstall(plan: LinuxPlan, installer: LinuxInstaller, onCheckAgain: () -> Unit) {
    val state by installer.state.collectAsState()
    if (state is LinuxInstallState.Asking || state is LinuxInstallState.Installing) return LinuxProgress(state, installer::cancel)
    val failed = state as? LinuxInstallState.Failed
    val small = MaterialTheme.typography.bodySmall
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    // Without a password window the command is for a terminal
    val command = plan.commands?.last()?.joinToString(" ")?.takeIf { failed?.problem != LinuxProblem.NoPasswordWindow }
    val shown = command ?: plan.install?.text
    Text(
        when {
            failed != null -> linuxProblem(failed.problem, plan.install)
            command != null -> tr("The built-in player needs VLC. CloudStream can install it from the packages of your system, which asks for your password:")
            shown != null -> tr("The built-in player needs VLC. Install it with this command, then check again:")
            else -> tr("The built-in player needs VLC. Install it from the packages of your system, then check again.")
        },
        color = MaterialTheme.colorScheme.error, style = small,
    )
    if (!failed?.output.isNullOrEmpty()) CodeText(failed.output)
    if (shown != null) CodeText(shown)
    if (plan.install?.needsRestart == true) Text(tr("It can be used after restarting the computer."), style = small, color = muted)
    when (plan.install) {
        LinuxInstall.Dnf, LinuxInstall.RpmOstree -> Text(
            tr("Fedora leaves some formats like HEVC out of its packages. If videos do not play, the RPM Fusion repository has them, adding it is up to you."),
            style = small, color = muted,
        )
        LinuxInstall.Zypper, LinuxInstall.TransactionalUpdate -> Text(
            tr("openSUSE leaves some formats like HEVC out of its packages. If videos do not play, the Packman repository has them, adding it is up to you."),
            style = small, color = muted,
        )
        else -> Unit
    }
    Text(tr("VLC from Snap or Flatpak cannot be used by other apps."), style = small, color = muted)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (command != null) {
            val newLists = failed?.problem == LinuxProblem.OldLists && plan.install == LinuxInstall.Apt
            TextButton(onClick = { installer.start(newLists) }) {
                Text(if (newLists) tr("Update the package list and try again") else if (failed != null) tr("Try again") else tr("Install VLC"))
            }
        }
        if (shown != null) TextButton(onClick = { copyText(shown) }) { Text(tr("Copy the command")) }
        TextButton(onClick = {
            installer.dismiss()
            onCheckAgain()
        }) { Text(tr("Check again")) }
    }
}

@Composable
private fun CodeText(text: String) = SelectionContainer {
    Text(
        text, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(8.dp)).padding(12.dp),
    )
}

@Composable
private fun LinuxProgress(state: LinuxInstallState, onCancel: () -> Unit, color: Color = MaterialTheme.colorScheme.onSurface) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        val asking = state is LinuxInstallState.Asking
        Text(
            if (asking) tr("Waiting for your password in the window of your system…") else tr("Installing VLC…"),
            color = color, style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        LinearProgressIndicator(Modifier.fillMaxWidth())
        if (asking) TextButton(onClick = onCancel) { Text(tr("Cancel")) }
        (state as? LinuxInstallState.Installing)?.let {
            Text(it.line, color = color.copy(alpha = 0.7f), style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(tr("It cannot be stopped now, that could damage the packages of your system."), color = color.copy(alpha = 0.7f), style = MaterialTheme.typography.bodySmall)
        }
    }
}

private fun linuxProblem(problem: LinuxProblem, install: LinuxInstall?): String = when (problem) {
    LinuxProblem.Dismissed -> tr("VLC was not installed, the password window was closed.")
    LinuxProblem.NotAllowed -> tr("VLC was not installed, the system did not accept the password or this account may not install packages.")
    LinuxProblem.NoPasswordWindow -> tr("The system has no window to ask for the password. Install VLC with this command, then check again:")
    LinuxProblem.Locked -> tr("Another program is installing packages right now. Try again when it is done.")
    LinuxProblem.OldLists ->
        if (install == LinuxInstall.Pacman) tr("The servers no longer have the version your system knows. Update your system first, then try again.")
        else tr("VLC was not found in the package list of your system, which may be old.")
    LinuxProblem.NoConnection -> tr("VLC could not be downloaded. Check the internet connection and try again.")
    LinuxProblem.NotFound -> tr("The repositories of your system have no VLC.")
    LinuxProblem.StillMissing -> tr("The package is installed, but the built-in player still finds no VLC it can use.")
    LinuxProblem.Other -> tr("VLC could not be installed, the system said:")
}

private const val VIDEOLAN = "https://www.videolan.org/vlc/"

@Composable
private fun VlcProgress(state: VlcSetupState.Working, color: Color = MaterialTheme.colorScheme.onSurface) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(
                when (state.step) {
                    VlcSetupStep.Download -> tr("Downloading VLC {0}", VlcPackage.VERSION)
                    VlcSetupStep.Check -> tr("Checking VLC…")
                    VlcSetupStep.Unpack -> tr("Setting up VLC…")
                },
                color = color, style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            if (state.total > 0) Text(
                tr("{0} of {1}", formatBytes(state.done), formatBytes(state.total)),
                color = color.copy(alpha = 0.7f), style = MaterialTheme.typography.bodyMedium,
            )
        }
        if (state.total > 0) LinearProgressIndicator({ state.done.toFloat() / state.total }, Modifier.fillMaxWidth())
        else LinearProgressIndicator(Modifier.fillMaxWidth())
    }
}

private fun offer(pack: VlcPackage) =
    tr("The built-in player needs VLC. CloudStream can get its own copy from VideoLAN ({0}), which changes nothing else on this computer.", formatBytes(pack.bytes))

private fun reason(reason: VlcSetupException): String = when (reason) {
    is VlcSetupException.NoSpace -> tr("Not enough disk space to set up VLC, {0} are needed.", formatBytes(reason.neededBytes))
    is VlcSetupException.NoConnection -> tr("VLC could not be downloaded. Check the internet connection, it goes on where it stopped.")
    is VlcSetupException.WrongFile -> tr("The VLC that was downloaded is not the one VideoLAN published, so it was deleted and not used.")
    is VlcSetupException.Failed -> tr("VLC could not be set up: {0}", reason.message)
}

private fun copyText(text: String) = Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)
