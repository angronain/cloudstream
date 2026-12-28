package com.lagradost.cloudstream4.desktop.player.picture

import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.desktop.data.AppDirs
import com.lagradost.cloudstream4.desktop.data.OperatingSystem
import com.sun.jna.Function
import com.sun.jna.Memory
import java.io.File

/** Whether the computer runs on its battery */
internal object PowerSource {
    /** Not for the UI thread. False if it cannot be told. */
    fun isBattery(): Boolean = try {
        when (AppDirs.os) {
            OperatingSystem.MacOS -> ofPmset(ProcessBuilder("/usr/bin/pmset", "-g", "batt").start().inputStream.bufferedReader().use { it.readText() })
            OperatingSystem.Windows -> Memory(12).let { status ->
                // The first byte is 0 without the charger, 1 with it and 255 if Windows does not know
                Function.getFunction("kernel32", "GetSystemPowerStatus").invokeInt(arrayOf(status)) != 0 && status.getByte(0).toInt() == 0
            }
            else -> ofFolder(File("/sys/class/power_supply"))
        }
    } catch (t: Throwable) {
        logError(t)
        false
    }

    fun ofPmset(text: String): Boolean = "'Battery Power'" in text.lineSequence().first()

    /** Linux has a folder for each battery and power supply. Those of a mouse or keyboard say that they are for a device. */
    fun ofFolder(folder: File): Boolean {
        val supplies = folder.listFiles().orEmpty().map { supply ->
            { name: String -> File(supply, name).takeIf { it.isFile }?.readText()?.trim() }
        }.filter { it("scope") != "Device" }
        return supplies.none { it("online") == "1" } && supplies.any { it("type") == "Battery" && it("status") == "Discharging" }
    }
}
