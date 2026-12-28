package com.lagradost.cloudstream4.desktop.player.setup

import java.io.File
import java.io.RandomAccessFile

/** The processors a library is made for, read from its header, so one for another processor is never loaded */
object NativeArch {
    /** What this Java runs as, which is the Intel build's under Rosetta too */
    val ofApp: String = System.getProperty("os.arch").lowercase().let { arch ->
        when {
            "aarch64" in arch || "arm64" in arch -> "arm64"
            "64" in arch -> "x86_64"
            else -> arch
        }
    }

    /** False only when it is known to be for another processor */
    fun runsHere(file: File, arch: String = ofApp): Boolean = of(file).let { it.isEmpty() || arch in it }

    /** Of a Mac or Windows library, empty for anything else */
    fun of(file: File): Set<String> = runCatching {
        RandomAccessFile(file, "r").use { input ->
            when (input.readInt()) {
                // Universal: big endian count, then cpu type, subtype, offset, size, align for each
                0xCAFEBABE.toInt() -> (0 until input.readInt().coerceIn(0, 16)).map { i ->
                    input.seek(8L + 20 * i)
                    macName(input.readInt())
                }.toSet()
                // Single architecture, written little endian
                0xCFFAEDFE.toInt() -> setOf(macName(Integer.reverseBytes(input.readInt())))
                else -> windows(input)
            }
        }
    }.getOrDefault(emptySet())

    private fun macName(cpuType: Int) = when (cpuType) {
        0x01000007 -> "x86_64"
        0x0100000C -> "arm64"
        else -> "other"
    }

    /** "MZ", and at 0x3c where the "PE" header is, which starts with the processor */
    private fun windows(input: RandomAccessFile): Set<String> {
        input.seek(0)
        if (input.readUnsignedShort() != 0x4D5A) return emptySet()
        input.seek(0x3c)
        input.seek(Integer.reverseBytes(input.readInt()).toLong())
        if (input.readInt() != 0x50450000) return emptySet()
        return when (java.lang.Short.reverseBytes(input.readShort()).toInt() and 0xffff) {
            0x8664 -> setOf("x86_64")
            0xAA64 -> setOf("arm64")
            else -> setOf("other")
        }
    }
}
