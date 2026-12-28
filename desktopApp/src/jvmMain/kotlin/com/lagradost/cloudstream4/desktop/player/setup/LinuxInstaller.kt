package com.lagradost.cloudstream4.desktop.player.setup

import com.lagradost.cloudstream4.desktop.data.AppLog
import com.lagradost.cloudstream4.desktop.player.Vlc
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File

internal sealed interface LinuxInstallState {
    data object Idle : LinuxInstallState
    /** The system's password window is open, or about to be. Only until then it can be cancelled. */
    data object Asking : LinuxInstallState
    /** [line] is the last thing the package manager said */
    data class Installing(val line: String) : LinuxInstallState
    data class Failed(val problem: LinuxProblem, val output: String) : LinuxInstallState
}

internal enum class LinuxProblem { Dismissed, NotAllowed, NoPasswordWindow, Locked, OldLists, NoConnection, NotFound, StillMissing, Other }

/**
 * Installs the distribution's VLC when the user clicks on it, never by itself. pkexec starts the package manager, and
 * the system asks for the password in a window of its own: the app never sees it.
 */
internal class LinuxInstaller(
    private val plan: () -> LinuxPlan,
    private val temp: File = File(System.getProperty("java.io.tmpdir")),
    /** Looks for VLC again */
    private val isInstalled: () -> Boolean,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow<LinuxInstallState>(LinuxInstallState.Idle)
    val state: StateFlow<LinuxInstallState> = _state.asStateFlow()

    @Volatile
    private var process: Process? = null
    @Volatile
    private var isCancelled = false

    val isBusy: Boolean get() = state.value.let { it is LinuxInstallState.Asking || it is LinuxInstallState.Installing }

    /** [newLists] lets apt read what its servers have first, for when its own lists are missing or old */
    @Synchronized
    fun start(newLists: Boolean = false) {
        if (isBusy) return
        isCancelled = false
        _state.value = LinuxInstallState.Asking
        scope.launch {
            _state.value = try {
                install(newLists)
            } catch (e: Exception) {
                AppLog.log("VLC setup: ${e.message}")
                LinuxInstallState.Failed(LinuxProblem.Other, e.message.orEmpty())
            }
        }
    }

    private suspend fun install(newLists: Boolean): LinuxInstallState {
        val plan = plan()
        val commands = (if (newLists) plan.install?.commands(plan.find, newLists = true) else plan.commands)
            ?: return LinuxInstallState.Failed(LinuxProblem.NoPasswordWindow, "")
        for (command in commands) {
            _state.value = LinuxInstallState.Asking
            val (code, output) = run(command)
            if (code == 0) continue
            if (isCancelled) return LinuxInstallState.Idle
            val problem = problemOf(code, output)
            AppLog.log("VLC setup: ${command.drop(2).joinToString(" ")} ended with $code, $problem\n${lastLines(output)}")
            return LinuxInstallState.Failed(problem, if (problem == LinuxProblem.Dismissed) "" else lastLines(output))
        }
        return if (isInstalled()) LinuxInstallState.Idle else LinuxInstallState.Failed(LinuxProblem.StillMissing, "")
    }

    private suspend fun run(command: List<String>): Pair<Int, String> {
        AppLog.log("VLC setup: running ${command.joinToString(" ")}")
        // Into a file: a package manager writing to an app that was closed would be stopped in the middle of its work
        val log = File.createTempFile("vlc-install", ".txt", temp)
        try {
            val started = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log).redirectInput(File("/dev/null"))
                // The answers are read below, so they have to be in English
                .apply { environment()["LC_ALL"] = "C" }.start()
            process = started
            // No timeout, it ends when it ends
            while (started.isAlive) {
                delay(200)
                val line = lines(log.readText()).lastOrNull()
                if (line != null) _state.value = LinuxInstallState.Installing(line)
                else if (!isAsking(started)) _state.value = LinuxInstallState.Installing("")
            }
            return started.exitValue() to log.readText()
        } finally {
            process = null
            log.delete()
        }
    }

    /** pkexec turns into the package manager once the password was right */
    private fun isAsking(process: Process): Boolean =
        runCatching { File("/proc/${process.pid()}/comm").readText().trim() == "pkexec" }.getOrDefault(true)

    /**
     * Closes the password window. Once the package manager runs nothing is stopped anymore, that could leave the system
     * with half a package. It also belongs to root by then, so the system would refuse it.
     */
    fun cancel() {
        val process = process ?: return
        if (state.value != LinuxInstallState.Asking || !isAsking(process)) return
        isCancelled = true
        process.destroy()
    }

    fun dismiss() {
        if (!isBusy) _state.value = LinuxInstallState.Idle
    }

    companion object {
        val ofApp by lazy { LinuxInstaller({ LinuxPlan.ofThisComputer }, isInstalled = { VlcSetup.checkAgain { Vlc.isInstalled } }) }

        private const val SHOWN_LINES = 8
        private val colours = Regex("\u001B\\[[0-9;?]*[A-Za-z]")

        private fun lines(output: String) = output.replace(colours, "").split('\n', '\r').map { it.trim() }.filter { it.isNotEmpty() }

        fun lastLines(output: String): String = lines(output).takeLast(SHOWN_LINES).joinToString("\n")

        /** From what pkexec and the package managers answer, with [code] what they ended with */
        fun problemOf(code: Int, output: String): LinuxProblem {
            fun says(vararg texts: String) = texts.any { output.contains(it, ignoreCase = true) }
            // pkexec's own, 126 and 127 can also come from what it started
            if (code == 126 || code == 127) when {
                says("No authentication agent found") -> return LinuxProblem.NoPasswordWindow
                says("Request dismissed") -> return LinuxProblem.Dismissed
                says("Not authorized") -> return LinuxProblem.NotAllowed
            }
            return when {
                says(
                    "could not get lock", "unable to acquire the dpkg", "unable to lock database", "is locked by", "failed to lock",
                    "management is locked", "database is locked",
                ) -> LinuxProblem.Locked
                // Before the connection, apt says both when its lists name a version the server no longer has
                says("404  not found", "404 not found", "error: 404", "status code: 404", "unable to locate package", "has no installation candidate") -> LinuxProblem.OldLists
                says(
                    "temporary failure resolving", "could not resolve", "couldn't resolve", "could not connect", "network is unreachable",
                    "connection timed out", "failed to download metadata", "failed retrieving file", "no route to host", "cannot download",
                ) -> LinuxProblem.NoConnection
                says("no match for argument", "unable to find a match", "target not found", "not found in package names", "not found in repository") -> LinuxProblem.NotFound
                else -> LinuxProblem.Other
            }
        }
    }
}
