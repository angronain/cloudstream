package com.lagradost.cloudstream4.desktop.player.translate

import com.lagradost.cloudstream4.desktop.data.AppDirs
import com.lagradost.cloudstream4.desktop.data.OperatingSystem
import com.lagradost.cloudstream4.desktop.player.setup.NativeArch
import com.lagradost.cloudstream4.desktop.player.setup.deleteTree
import java.io.File
import java.lang.management.ManagementFactory

/** A file to download, only used when it is exactly this one */
internal data class PublishedFile(val url: String, val bytes: Long, val sha256: String) {
    val name: String get() = url.substringAfterLast('/')
}

/**
 * What translating takes: llama.cpp built for this system by its makers, and the model it runs. Too large for the
 * installers, and most people never need it, so it is downloaded when someone asks for it.
 *
 * The llama.cpp version is the one the model was tried with, its "hunyuan-dense" architecture is in there. For another
 * one take the sizes and checksums GitHub shows on the release page.
 */
internal data class TranslatorPackage(val program: PublishedFile, val model: PublishedFile, val folderName: String, val executable: String, val unpackedBytes: Long) {
    val bytes: Long get() = program.bytes + model.bytes

    companion object {
        const val LLAMA_VERSION = "b11960"
        const val MODEL_NAME = "Hy-MT3-1.8B"
        private const val LLAMA = "https://github.com/ggml-org/llama.cpp/releases/download/$LLAMA_VERSION/llama-$LLAMA_VERSION-bin"
        private const val MB = 1024L * 1024

        /** At the commit it was looked at, so the file behind the address stays the same */
        val MODEL = PublishedFile(
            "https://huggingface.co/tencent/Hy-MT3-1.8B-GGUF/resolve/02969629feae5b30a9c084179517a5de188f8862/Hy-MT3-1.8B-Q4_K_M.gguf",
            1_348_432_160, "bae6e591103654ff43ef0de7d1492f6e6df1f955505f6bb2cc52e86fc399a942",
        )

        /** Null where the app does not translate. The ones with Vulkan also run where there is no graphics chip for it. */
        fun of(os: OperatingSystem, arch: String): TranslatorPackage? = when {
            os == OperatingSystem.MacOS && arch == "arm64" -> of(
                "macos-arm64.tar.gz", 16_465_074, "58e5a5e1d7c2bf66cedd9c29e0323f3e570660a70a1e2156d32eed08f4cc1e3c", arch,
            )
            os == OperatingSystem.Windows && arch == "x86_64" -> of(
                "win-vulkan-x64.zip", 37_345_851, "bac6914b5e83523eb008c6789eaa12669f93fbc196c3b9e8237b6672323b33e9", arch, "llama-server.exe",
            )
            os == OperatingSystem.Linux && arch == "x86_64" -> of(
                "ubuntu-vulkan-x64.tar.gz", 35_474_467, "164199e978304bb32a8a6c24b8efa015528ddf286821596eab676c90b375feac", arch,
            )
            os == OperatingSystem.Linux && arch == "arm64" -> of(
                "ubuntu-vulkan-arm64.tar.gz", 28_828_107, "22d1f852055a95a5c969b90326a2b68b4618eca6c54638bae27b4ee603031d53", arch,
            )
            // An Intel Mac has no chip for it and is slow without
            else -> null
        }

        private fun of(file: String, bytes: Long, sha256: String, arch: String, executable: String = "llama-server") =
            TranslatorPackage(PublishedFile("$LLAMA-$file", bytes, sha256), MODEL, "llama-$LLAMA_VERSION-$arch", executable, 250 * MB)

        /** Null where it cannot run, the feature is not offered there */
        val ofThisComputer: TranslatorPackage? by lazy {
            of(AppDirs.os, NativeArch.ofApp)?.takeIf {
                runsOn(AppDirs.os, System.getProperty("os.version").orEmpty(), totalMemory(), Runtime.getRuntime().availableProcessors())
            }
        }

        /** The model takes 1.5 GB while it works, next to the app, the video and whatever else is open */
        fun runsOn(os: OperatingSystem, version: String, memory: Long, processors: Int): Boolean {
            // Computers with 8 GB say a little less
            if (memory < 7_000 * MB || processors < 4) return false
            if (os != OperatingSystem.MacOS) return true
            // What llama.cpp's build for Macs asks for
            val (major, minor) = version.split('.').map { it.toIntOrNull() ?: 0 }.let { it.getOrElse(0) { 0 } to it.getOrElse(1) { 0 } }
            return major > 13 || major == 13 && minor >= 3
        }

        private fun totalMemory(): Long =
            (ManagementFactory.getOperatingSystemMXBean() as? com.sun.management.OperatingSystemMXBean)?.totalMemorySize ?: 0
    }
}

/** Where they are kept. Nothing has its final name before it was checked. */
internal class TranslatorFolder(val dir: File) {
    fun program(pack: TranslatorPackage) = File(dir, "${pack.folderName}/${pack.executable}")
    fun model(pack: TranslatorPackage) = File(dir, pack.model.name)
    val noGraphics = File(dir, "no-graphics.txt")
    /** There while someone who agreed waits for the download, so it goes on after the app was closed */
    val wanted = File(dir, "wanted.txt")

    fun hasProgram(pack: TranslatorPackage) = program(pack).isFile
    fun hasModel(pack: TranslatorPackage) = model(pack).length() == pack.model.bytes
    fun has(pack: TranslatorPackage) = hasProgram(pack) && hasModel(pack)

    /** On the disk right now, also what is only half there */
    fun bytes(): Long = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    fun deleteAll() = dir.listFiles { file -> file.name != "setup.lock" }.orEmpty().forEach { it.deleteTree() }

    companion object {
        val ofApp: TranslatorFolder by lazy {
            // Like VLC's: the data folder of Windows may be copied between computers
            val parent = System.getenv("LOCALAPPDATA")?.takeIf { AppDirs.os == OperatingSystem.Windows && it.isNotBlank() }
                ?.let { File(it, "CloudStream") } ?: AppDirs.dataDir
            TranslatorFolder(File(parent, "Translation"))
        }
    }
}
