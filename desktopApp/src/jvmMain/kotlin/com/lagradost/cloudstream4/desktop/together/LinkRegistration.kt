package com.lagradost.cloudstream4.desktop.together

import com.lagradost.cloudstream4.desktop.data.AppDirs
import com.lagradost.cloudstream4.desktop.data.AppLog
import com.lagradost.cloudstream4.desktop.data.OperatingSystem
import com.lagradost.cloudstream4.together.Invite
import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.WinReg
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Tells Windows or Linux that links of invites open this app, for this person only and without any rights. Only the
 * installed app does so, and only while nothing else has these links: another program that is there keeps them. On macOS
 * the app's own Info.plist says it.
 */
internal object LinkRegistration {
    fun install() {
        val program = System.getProperty("jpackage.app-path")?.takeIf { it.isNotBlank() } ?: return
        if (AppDirs.os == OperatingSystem.MacOS) return
        thread(name = "Link registration", isDaemon = true) {
            try {
                val isNew = if (AppDirs.os == OperatingSystem.Windows) WindowsLinks(SystemRegistry).register(program) else LinuxLinks(::run).register(program)
                if (isNew) AppLog.log("Together: links of invites open this app from now on")
            } catch (t: Throwable) {
                // A link can still be pasted
                AppLog.log("Together: links of invites could not be registered, ${t.javaClass.simpleName}")
            }
        }
    }

    /** What it printed, null if it is missing or did not work */
    private fun run(command: List<String>): String? {
        val process = ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        process.outputStream.close()
        val output = process.inputReader().readText()
        if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly()
        return output.takeIf { !process.isAlive && process.exitValue() == 0 }
    }
}

/** The part of the registry about these links */
internal interface LinkRegistry {
    /** What opens them now, of this person or of the whole computer. Null if nothing does. */
    fun command(): String?
    fun register(command: String)
}

private object SystemRegistry : LinkRegistry {
    private const val KEY = "Software\\Classes\\${Invite.SCHEME}"
    private const val COMMAND = "shell\\open\\command"

    override fun command(): String? {
        val key = "${Invite.SCHEME}\\$COMMAND"
        return if (Advapi32Util.registryValueExists(WinReg.HKEY_CLASSES_ROOT, key, "")) Advapi32Util.registryGetStringValue(WinReg.HKEY_CLASSES_ROOT, key, "") else null
    }

    override fun register(command: String) {
        Advapi32Util.registryCreateKey(WinReg.HKEY_CURRENT_USER, "$KEY\\$COMMAND")
        Advapi32Util.registrySetStringValue(WinReg.HKEY_CURRENT_USER, KEY, "", "URL:CloudStream")
        // Its name is what counts
        Advapi32Util.registrySetStringValue(WinReg.HKEY_CURRENT_USER, KEY, "URL Protocol", "")
        Advapi32Util.registrySetStringValue(WinReg.HKEY_CURRENT_USER, "$KEY\\$COMMAND", "", command)
    }
}

internal class WindowsLinks(private val registry: LinkRegistry, private val exists: (String) -> Boolean = { File(it).exists() }) {
    /** True if it was not registered before */
    fun register(program: String): Boolean {
        val known = registry.command()
        if (known != null) {
            // Nothing is known of a command that reads otherwise, so it stays
            val other = programOf(known) ?: return false
            if (exists(other)) return false
        }
        registry.register(commandFor(program) ?: return false)
        return true
    }

    companion object {
        /** Both in quotes: a folder can have a space in its name, and a link stays one argument. A percent sign would be taken for a place to fill in. */
        fun commandFor(program: String): String? = if ('"' in program || '%' in program) null else "\"$program\" \"%1\""

        fun programOf(command: String): String? {
            val text = command.trim()
            return if (text.startsWith('"')) text.drop(1).substringBefore('"', "").ifEmpty { null }
            else Regex("""^.+?\.exe(?=\s|$)""", RegexOption.IGNORE_CASE).find(text)?.value
        }
    }
}

internal class LinuxLinks(
    private val run: (List<String>) -> String?,
    private val own: File = File(System.getenv("XDG_DATA_HOME")?.takeIf { it.isNotBlank() } ?: "${System.getProperty("user.home")}/.local/share"),
    private val shared: List<File> = (System.getenv("XDG_DATA_DIRS")?.takeIf { it.isNotBlank() } ?: "/usr/local/share:/usr/share").split(':').map(::File),
    private val exists: (String) -> Boolean = { File(it).exists() },
) {
    /** True if it was not registered before */
    fun register(program: String): Boolean {
        val file = File(own, "applications/$NAME")
        // Said once is enough: if these links open something else since then, the person wanted that
        if (file.isFile && programOf(file.readText())?.let(exists) == true) return false
        val known = run(listOf("xdg-mime", "query", "default", TYPE))?.trim().orEmpty()
        if (known.isNotEmpty() && known != NAME && (shared + own).any { File(it, "applications/$known").isFile }) return false
        val entry = entryFor(program) ?: return false
        file.parentFile.mkdirs()
        file.writeText(entry)
        return run(listOf("xdg-mime", "default", NAME, TYPE)) != null
    }

    companion object {
        const val NAME = "cloudstream-together.desktop"
        private const val TYPE = "x-scheme-handler/${Invite.SCHEME}"

        /** Not shown among the apps, the installer brings an entry for that. Null for a place no such file can name. */
        fun entryFor(program: String): String? {
            if (program.any { it.isISOControl() }) return null
            // In quotes, where these four have a meaning. A percent sign has one everywhere, and the file itself reads backslashes once more.
            val quoted = program.replace(Regex("""["`$\\]""")) { "\\" + it.value }.replace("%", "%%").replace("\\", "\\\\")
            return "[Desktop Entry]\nType=Application\nName=CloudStream\nNoDisplay=true\nTerminal=false\nExec=\"$quoted\" %u\nMimeType=$TYPE;\n"
        }

        /** Out of an entry of this app's own */
        fun programOf(entry: String): String? {
            val command = entry.lineSequence().firstOrNull { it.startsWith("Exec=") }?.removePrefix("Exec=")?.replace("\\\\", "\\") ?: return null
            val quoted = Regex(""""((?:[^"\\]|\\.)*)"""").matchAt(command, 0)?.groupValues?.get(1) ?: return null
            return quoted.replace(Regex("""\\(.)""")) { it.groupValues[1] }.replace("%%", "%")
        }
    }
}
