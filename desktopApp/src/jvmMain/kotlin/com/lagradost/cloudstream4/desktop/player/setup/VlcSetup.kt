package com.lagradost.cloudstream4.desktop.player.setup

import com.lagradost.cloudstream4.desktop.data.AppDirs
import com.lagradost.cloudstream4.desktop.data.AppLog
import com.lagradost.cloudstream4.desktop.player.Vlc
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

sealed interface VlcSetupState {
    /** Nothing was started */
    data object Idle : VlcSetupState
    /** [done] of [total] bytes while downloading, 0 of 0 for the rest */
    data class Working(val step: VlcSetupStep, val done: Long = 0, val total: Long = 0) : VlcSetupState
    /** VLC can be used now, without restarting */
    data object Ready : VlcSetupState
    data object Cancelled : VlcSetupState
    data class Failed(val reason: VlcSetupException) : VlcSetupState
}

/** Gets the app a VLC of its own when the computer has none it can use. One the user installs always comes first. */
open class VlcSetupRunner internal constructor(
    /** Null where the app cannot set VLC up */
    val pack: VlcPackage?,
    private val folder: VlcFolder,
    private val hasSystemVlc: () -> Boolean,
    private val lookAgain: () -> Unit,
    private val installer: VlcInstaller? = pack?.let { VlcInstaller(it, folder) },
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    private val _state = MutableStateFlow<VlcSetupState>(VlcSetupState.Idle)
    val state: StateFlow<VlcSetupState> = _state.asStateFlow()

    /**
     * Starts when there is no VLC, or only an older one of the app's own, unless the user cancelled it before or this
     * version failed its check. Looks for files, so not on the UI thread. The state has changed when it returns.
     */
    fun startIfNeeded() {
        val pack = pack ?: return
        if (_state.value is VlcSetupState.Working || folder.has(pack) || folder.isStopped(pack.version) || hasSystemVlc()) return
        start()
    }

    /** Because the user asks for it */
    @Synchronized
    fun start() {
        val installer = installer ?: return
        val pack = pack ?: return
        if (_state.value is VlcSetupState.Working) return
        folder.allow()
        _state.value = VlcSetupState.Working(VlcSetupStep.Download, 0, pack.bytes)
        AppLog.log("VLC setup: getting ${pack.fileName}")
        val previous = job
        job = scope.launch {
            // One that was cancelled may still be cleaning up
            previous?.join()
            try {
                installer.install { step, done, total -> report(VlcSetupState.Working(step, done, total)) }
                lookAgain()
                report(VlcSetupState.Ready)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val reason = e as? VlcSetupException ?: VlcSetupException.Failed(e.message ?: e.toString(), e)
                AppLog.log("VLC setup: ${reason.message}")
                if (reason is VlcSetupException.WrongFile) folder.stopBecauseWrong(pack.version)
                report(VlcSetupState.Failed(reason))
            }
        }
    }

    /** What was cancelled has nothing to say anymore */
    @Synchronized
    private fun report(state: VlcSetupState) {
        if (_state.value is VlcSetupState.Working) _state.value = state
    }

    /** From then on it only starts when the user asks */
    @Synchronized
    fun cancel() {
        if (_state.value !is VlcSetupState.Working) return
        AppLog.log("VLC setup: cancelled")
        folder.stopBecauseCancelled()
        _state.value = VlcSetupState.Cancelled
        val cancelled = job
        cancelled?.cancel()
        job = scope.launch {
            cancelled?.join()
            runCatching { installer?.deleteAll() }
        }
    }

    /** The user has read why it failed */
    @Synchronized
    fun dismiss() {
        if (_state.value is VlcSetupState.Failed) _state.value = VlcSetupState.Idle
    }

    /** After the user installed VLC. Loads LibVLC when it is there, so not on the UI thread. */
    fun checkAgain(isInstalled: () -> Boolean = { Vlc.isInstalled }): Boolean {
        lookAgain()
        return isInstalled().also { found -> if (found && _state.value !is VlcSetupState.Working) _state.value = VlcSetupState.Ready }
    }
}

object VlcSetup : VlcSetupRunner(
    VlcPackage.of(AppDirs.os, NativeArch.ofApp), VlcFolder.ofApp,
    hasSystemVlc = { Vlc.findSystemVlc() != null },
    lookAgain = Vlc::lookAgain,
)
