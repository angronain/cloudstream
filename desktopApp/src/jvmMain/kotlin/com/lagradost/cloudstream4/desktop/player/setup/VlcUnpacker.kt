package com.lagradost.cloudstream4.desktop.player.setup

import com.lagradost.cloudstream4.desktop.data.AppLog
import com.lagradost.cloudstream4.desktop.data.OperatingSystem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

/** Takes VLC out of a download whose checksum was right, and checks who signed it */
internal interface VlcUnpacker {
    /** The folder in [work] with the copy, not used by anyone yet */
    suspend fun unpack(archive: File, work: File): File

    /** Frees what an earlier try, also one of an app that crashed, may have left open in [work] */
    suspend fun cleanUp(work: File) = Unit

    companion object {
        fun of(os: OperatingSystem): VlcUnpacker = if (os == OperatingSystem.MacOS) MacVlcUnpacker() else WindowsVlcUnpacker()
    }
}

/** A tool of the system, stopped when the coroutine is cancelled */
internal suspend fun tool(vararg command: String, environment: Map<String, String> = emptyMap()): Pair<Int, String> = runInterruptible(Dispatchers.IO) {
    val output = File.createTempFile("vlc-setup", ".txt")
    try {
        val nothing = File(if (File("/dev/null").exists()) "/dev/null" else "NUL")
        val process = ProcessBuilder(*command).redirectErrorStream(true).redirectOutput(output).redirectInput(nothing)
            .apply { environment().putAll(environment) }.start()
        try {
            if (!process.waitFor(TOOL_MINUTES, TimeUnit.MINUTES)) error("${File(command[0]).name} did not end")
        } finally {
            process.destroyForcibly()
        }
        process.exitValue() to output.readText().trim()
    } finally {
        output.delete()
    }
}

private const val TOOL_MINUTES = 3L

/** Mounts the disk image read only and out of sight, and copies VLC.app with its signature */
internal class MacVlcUnpacker(
    /** What codesign must agree to: signed by VideoLAN's team, with a certificate Apple gave it for apps outside the App Store */
    private val requirement: String = "anchor apple generic and certificate 1[field.1.2.840.113635.100.6.2.6] exists and " +
        "certificate leaf[field.1.2.840.113635.100.6.1.13] exists and certificate leaf[subject.OU] = \"$VIDEOLAN_TEAM\"",
) : VlcUnpacker {
    override suspend fun unpack(archive: File, work: File): File {
        val mount = File(work, MOUNT).apply { mkdirs() }
        val copy = File(work, "copy").apply { mkdirs() }
        try {
            val (code, output) = tool("/usr/bin/hdiutil", "attach", "-nobrowse", "-readonly", "-noautoopen", "-mountpoint", mount.path, archive.path)
            if (code != 0) throw VlcSetupException.Failed("the disk image does not open: $output")
            val (copied, problem) = tool("/usr/bin/ditto", File(mount, "VLC.app").path, File(copy, "VLC.app").path)
            if (copied != 0) throw VlcSetupException.Failed("VLC could not be copied: $problem")
        } finally {
            cleanUp(work)
        }
        checkSignature(File(copy, "VLC.app"))
        return copy
    }

    /** Of the copy, that is what gets used: everything in it is as VideoLAN signed it */
    suspend fun checkSignature(app: File) {
        val libraries = listOf("libvlc.dylib", "libvlccore.dylib").map { File(app, "Contents/MacOS/lib/$it") }
        for (file in listOf(app) + libraries) {
            val (code, output) = tool("/usr/bin/codesign", "--verify", "--deep", "--strict", "-R=$requirement", file.path)
            if (code != 0) throw VlcSetupException.WrongFile("${file.name} is not signed by VideoLAN: $output")
        }
    }

    override suspend fun cleanUp(work: File) = withContext(NonCancellable) {
        val mount = File(work, MOUNT)
        // An empty folder is not mounted
        if (mount.list().isNullOrEmpty()) return@withContext
        if (tool("/usr/bin/hdiutil", "detach", mount.path).first != 0) tool("/usr/bin/hdiutil", "detach", mount.path, "-force")
    }

    private companion object {
        const val VIDEOLAN_TEAM = "75GAHG3SZQ"
        const val MOUNT = "mount"
    }
}

/** The zip has everything in one folder, vlc-3.0.24 */
internal class WindowsVlcUnpacker(private val signature: suspend (File) -> Signature? = ::readSignature) : VlcUnpacker {
    override suspend fun unpack(archive: File, work: File): File {
        val copy = File(work, "copy").apply { mkdirs() }
        ZipFile(archive).use { zip ->
            val root = zip.entries().asSequence().map { it.name.replace('\\', '/') }.firstOrNull { it.substringAfterLast('/') == "libvlc.dll" }
                ?.removeSuffix("libvlc.dll") ?: throw VlcSetupException.WrongFile("the download has no libvlc.dll")
            for (entry in zip.entries()) {
                currentCoroutineContext().ensureActive()
                val name = entry.name.replace('\\', '/')
                if (entry.isDirectory || !name.startsWith(root)) continue
                val target = File(copy, name.removePrefix(root))
                if (!target.toPath().normalize().startsWith(copy.toPath()) || ".." in name.split('/')) {
                    throw VlcSetupException.WrongFile("the download has a file outside its folder")
                }
                target.parentFile.mkdirs()
                zip.getInputStream(entry).use { input -> target.outputStream().use { input.copyTo(it) } }
                // VLC keeps a list of its plugins with their times, and reads all of them again when they differ
                entry.lastModifiedTime?.let { target.setLastModified(it.toMillis()) }
            }
        }
        for (name in listOf("libvlc.dll", "libvlccore.dll")) {
            val file = File(copy, name)
            if (!file.isFile) throw VlcSetupException.WrongFile("the download has no $name")
            val found = signature(file)
            AppLog.log("VLC setup: signature of $name, ${found?.let { "${it.status} ${it.signer}" } ?: "could not be read"}")
            if (!isAcceptable(found)) throw VlcSetupException.WrongFile("$name has a wrong signature: ${found?.status} ${found?.signer}")
        }
        return copy
    }

    data class Signature(val status: String, val signer: String)

    companion object {
        /**
         * The checksum already says it is VideoLAN's file. A signature that is there must agree, but not every library
         * in VideoLAN's zip has to have one, and PowerShell may be blocked.
         */
        fun isAcceptable(signature: Signature?): Boolean = when (signature?.status) {
            null, "NotSigned", "UnknownError", "NotSupportedFileFormat", "Incompatible" -> true
            "Valid" -> Regex("""(^|,\s*)O="?VideoLAN"?(\s*,|$)""", RegexOption.IGNORE_CASE).containsMatchIn(signature.signer)
            // HashMismatch: changed after it was signed. NotTrusted: Windows was told not to trust it.
            else -> false
        }

        /** Null when Windows does not say */
        suspend fun readSignature(file: File): Signature? {
            val powershell = File(System.getenv("SystemRoot") ?: return null, "System32\\WindowsPowerShell\\v1.0\\powershell.exe")
            if (!powershell.isFile) return null
            val script = "\$s = Get-AuthenticodeSignature -LiteralPath \$env:CLOUDSTREAM_FILE; Write-Output ('signature|' + \$s.Status + '|' + \$s.SignerCertificate.Subject)"
            val output = runCatching {
                tool(powershell.path, "-NoProfile", "-NonInteractive", "-Command", script, environment = mapOf("CLOUDSTREAM_FILE" to file.path)).second
            }.getOrNull()
            currentCoroutineContext().ensureActive()
            return parseSignature(output.orEmpty())
        }

        fun parseSignature(output: String): Signature? = output.lines().firstOrNull { it.startsWith("signature|") }?.split('|', limit = 3)
            ?.let { Signature(it[1].trim(), it[2].trim()) }?.takeIf { it.status.isNotEmpty() }
    }
}
