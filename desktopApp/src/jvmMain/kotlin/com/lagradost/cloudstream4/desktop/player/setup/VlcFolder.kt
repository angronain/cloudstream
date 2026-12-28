package com.lagradost.cloudstream4.desktop.player.setup

import com.lagradost.cloudstream4.desktop.data.AppDirs
import com.lagradost.cloudstream4.desktop.data.OperatingSystem
import java.io.File
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively

/**
 * Where the app keeps its own VLC. A copy only gets its final name, like 3.0.24-arm64, once it was checked, so
 * whatever has such a name is complete.
 */
class VlcFolder(val dir: File, private val os: OperatingSystem = AppDirs.os, private val arch: String = NativeArch.ofApp) {
    /** Says that the user cancelled, or which version failed its check. Here and not in the settings, it is about this computer. */
    private val stopped = File(dir, "stopped.txt")

    fun of(pack: VlcPackage) = File(dir, pack.folderName)

    fun has(pack: VlcPackage): Boolean = libraries(of(pack)).let { it != null && NativeArch.runsHere(File(it, libraryName), arch) }

    /** The folder of LibVLC in the newest copy, null without one that runs here */
    fun libraries(): File? = copies().firstNotNullOfOrNull { copy ->
        libraries(copy)?.takeIf { NativeArch.runsHere(File(it, libraryName), arch) }
    }

    private fun libraries(copy: File): File? =
        (if (os == OperatingSystem.MacOS) File(copy, "VLC.app/Contents/MacOS/lib") else copy).takeIf { File(it, libraryName).isFile }

    private val libraryName get() = if (os == OperatingSystem.MacOS) "libvlc.dylib" else "libvlc.dll"

    /** Newest first */
    private fun copies(): List<File> = dir.listFiles { file -> file.isDirectory && COPY.matches(file.name) }.orEmpty()
        .filter { it.name.endsWith("-$arch") }
        .sortedWith { a, b -> compare(numbers(b), numbers(a)) }

    private fun numbers(copy: File) = copy.name.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }

    private fun compare(a: List<Int>, b: List<Int>): Int =
        (0 until maxOf(a.size, b.size)).firstNotNullOfOrNull { i -> a.getOrElse(i) { 0 }.compareTo(b.getOrElse(i) { 0 }).takeIf { it != 0 } } ?: 0

    /** Only before VLC is loaded, it reads its plugins from the copy while it runs */
    fun deleteOldCopies() {
        val used = libraries() ?: return
        dir.listFiles { file -> file.isDirectory && COPY.matches(file.name) }.orEmpty()
            .filter { !used.startsWith(it) }.forEach { it.deleteTree() }
    }

    /** If a download of [version] may only start because the user asks for it */
    fun isStopped(version: String): Boolean =
        runCatching { stopped.readText().trim() }.getOrNull()?.let { it == CANCELLED || it == version } == true

    fun stopBecauseCancelled() = stop(CANCELLED)
    fun stopBecauseWrong(version: String) = stop(version)
    fun allow() {
        stopped.delete()
    }

    private fun stop(reason: String) {
        runCatching {
            dir.mkdirs()
            stopped.writeText(reason)
        }
    }

    companion object {
        private const val CANCELLED = "cancelled"
        private val COPY = Regex("""\d+(\.\d+)+-[a-z0-9_]+""")

        val ofApp: VlcFolder by lazy {
            // The data folder of Windows is copied between the computers of a company, which is no place for this
            val parent = System.getenv("LOCALAPPDATA")?.takeIf { AppDirs.os == OperatingSystem.Windows && it.isNotBlank() }
                ?.let { File(it, "CloudStream") } ?: AppDirs.dataDir
            VlcFolder(File(parent, "VLC"))
        }
    }
}

/** Without following links out of it. What cannot be deleted stays. */
@OptIn(ExperimentalPathApi::class)
internal fun File.deleteTree() {
    runCatching { toPath().deleteRecursively() }
}
