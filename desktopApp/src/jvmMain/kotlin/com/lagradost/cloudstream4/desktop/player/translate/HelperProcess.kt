package com.lagradost.cloudstream4.desktop.player.translate

import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.desktop.data.AppDirs
import com.lagradost.cloudstream4.desktop.data.OperatingSystem
import com.lagradost.cloudstream4.desktop.web.ProcessGroup
import java.io.File
import java.util.concurrent.TimeUnit

/** A program that works for the app and never outlives it, however the app ends */
internal class HelperProcess(command: List<String>, environment: Map<String, String> = emptyMap(), private val onLine: (String) -> Unit = {}) {
    private val isWindows = AppDirs.os == OperatingSystem.Windows
    private val process: Process
    private val group: ProcessGroup?
    private val lastLines = ArrayDeque<String>()

    init {
        // The program gets no input of its own. The shell next to it waits for the end of its own input, which comes when
        // the app is gone, and then ends the program.
        val whole = if (isWindows) command else listOf("/bin/sh", "-c", WATCHED, "sh") + command
        process = ProcessBuilder(whole).redirectErrorStream(true).apply {
            environment().putAll(environment)
            // Where it looks for its libraries on Windows
            File(command.first()).parentFile?.takeIf { it.isDirectory }?.let { directory(it) }
        }.start()
        group = if (isWindows) runCatching { ProcessGroup(process.pid()) }.onFailure { logError(it) }.getOrNull() else null
        Thread({ read() }, "Helper output").apply { isDaemon = true }.start()
    }

    val isAlive: Boolean get() = process.isAlive

    /** What it said last, for the log when it ended by itself */
    val output: String get() = synchronized(lastLines) { lastLines.joinToString("\n") }

    private fun read() {
        // Also keeps the program from waiting for someone to read
        runCatching {
            process.inputStream.bufferedReader().forEachLine { line ->
                synchronized(lastLines) {
                    if (lastLines.size >= KEPT_LINES) lastLines.removeFirst()
                    lastLines.addLast(line)
                }
                onLine(line)
            }
        }
    }

    /** At once, there is nothing it has to save */
    fun kill() {
        val children = runCatching { process.descendants().toList() }.getOrDefault(emptyList())
        children.forEach { runCatching { it.destroyForcibly() } }
        process.destroyForcibly()
        runCatching { process.outputStream.close() }
        group?.close()
    }

    /** False when it still runs after [ms] */
    fun waitFor(ms: Long): Boolean = process.waitFor(ms, TimeUnit.MILLISECONDS)

    private companion object {
        const val KEPT_LINES = 12

        val WATCHED = """
            exec 3<&0
            "${'$'}@" </dev/null 3<&- &
            program=${'$'}!
            (cat <&3; kill -9 ${'$'}program) >/dev/null 2>&1 &
            watcher=${'$'}!
            exec 3<&-
            wait ${'$'}program
            code=${'$'}?
            kill ${'$'}watcher 2>/dev/null
            exit ${'$'}code
        """.trimIndent()
    }
}
