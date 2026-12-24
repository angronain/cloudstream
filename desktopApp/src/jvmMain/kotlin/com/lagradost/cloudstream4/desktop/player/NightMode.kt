package com.lagradost.cloudstream4.desktop.player

import com.lagradost.cloudstream4.desktop.data.AppLog
import com.sun.jna.Function
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import uk.co.caprica.vlcj.binding.support.runtime.RuntimeUtil
import uk.co.caprica.vlcj.player.base.MediaPlayer

/**
 * Loud scenes quieter and voices easier to hear, with VLC's own compressor.
 *
 * LibVLC only offers its equalizer. VLC 3 ignores "audio-filter" given to the factory or to a video: every player has
 * a variable of that name of its own, empty, which hides the others. Setting that variable is how LibVLC turns its
 * equalizer on, so the same is done here for the compressor. VLC then rebuilds its filters while it plays, without
 * opening the video again.
 */
object NightMode {
    /**
     * From trying it on quiet speech (-32 dB), loud noise (-12 dB) and explosions: 20 dB between the first two become 6,
     * and nothing clips. The threshold is the lowest VLC has, the short attack is what keeps explosions from clipping.
     */
    private val options = mapOf(
        "compressor-rms-peak" to 0f,
        "compressor-attack" to 1.5f,
        "compressor-release" to 400f,
        "compressor-threshold" to -30f,
        "compressor-ratio" to 8f,
        "compressor-knee" to 8f,
        "compressor-makeup-gain" to 14f,
    )

    private const val FILTER = "compressor"
    private const val VARIABLE = "audio-filter"
    // From VLC 3's vlc_variables.h
    private const val TYPE_STRING = 0x40
    private const val TYPE_FLOAT = 0x50

    /** The functions of VLC's core used here, null if this VLC has them nowhere to be found or is not a VLC 3 */
    private val core: Core? by lazy {
        try {
            val factory = Vlc.factory ?: return@lazy null
            val version = factory.application().version()
            when {
                !version.startsWith("3.") -> null.also { AppLog.log("Night mode: not made for VLC $version") }
                factory.application().audioFilters().none { it.name() == FILTER } -> null.also { AppLog.log("Night mode: this VLC has no compressor") }
                else -> Core()
            }
        } catch (t: Throwable) {
            AppLog.log("Night mode: not available, ${t.message}")
            null
        }
    }

    /** Starts VLC the first time it is read, so only the player asks */
    val isSupported: Boolean get() = core != null

    /** Turns it on or off for [player], playing or not. Called on vlcj's thread like everything that talks to VLC. */
    fun set(player: MediaPlayer, on: Boolean) {
        val core = core ?: return
        val self = player.mediaPlayerInstance().pointer
        // The compressor finds them here, its parent's parent
        if (on) options.forEach { (name, value) ->
            core.create(self, name, TYPE_FLOAT)
            core.setFloat(self, name, value)
        }
        val filter = if (on) FILTER else ""
        // For the audio output VLC may open later
        val kept = core.setString(self, VARIABLE, filter)
        // And for the one it has, which is none after a video that could not be played
        var changed = 0
        core.forEachChild(self) { child ->
            if (core.type(child, VARIABLE) != 0 && core.setString(child, VARIABLE, filter)) changed++
        }
        AppLog.log("Night mode: ${if (on) "on" else "off"}, $changed audio output${if (kept) "" else ", VLC refused it"}")
    }

    /** VLC's variables, in libvlccore. The calls are the ones of VLC 3's vlc_variables.h and vlc_objects.h. */
    private class Core {
        private val libraries = listOf(RuntimeUtil.getLibVlcCoreLibraryName(), RuntimeUtil.getLibVlcLibraryName())
            .mapNotNull { runCatching { NativeLibrary.getInstance(it) }.getOrNull() }

        // Linux often only has the core as a dependency of LibVLC, where its functions are found as well
        private fun function(name: String): Function =
            libraries.firstNotNullOfOrNull { runCatching { it.getFunction(name) }.getOrNull() } ?: error("no $name in VLC")

        private val varCreate = function("var_Create")
        private val varType = function("var_Type")
        private val varSet = function("var_SetChecked")
        private val listChildren = function("vlc_list_children")
        private val listRelease = function("vlc_list_release")

        fun create(target: Pointer, name: String, type: Int) {
            varCreate.invokeInt(arrayOf(target, name, type))
        }

        /** 0 when [target] has no such variable */
        fun type(target: Pointer, name: String): Int = varType.invokeInt(arrayOf(target, name))

        /** The value is a union of 8 bytes, passed like a pointer on every 64 bit system */
        private fun set(target: Pointer, name: String, type: Int, value: Pointer?): Boolean =
            varSet.invokeInt(arrayOf(target, name, type, value)) == 0

        fun setFloat(target: Pointer, name: String, value: Float): Boolean =
            set(target, name, TYPE_FLOAT, Pointer.createConstant(value.toRawBits().toLong() and 0xffffffffL))

        /** VLC keeps a copy of [value] */
        fun setString(target: Pointer, name: String, value: String): Boolean =
            Memory(value.length + 1L).use { text ->
                text.setString(0, value)
                set(target, name, TYPE_STRING, text)
            }

        /** The objects under [target], the audio output is one of them */
        fun forEachChild(target: Pointer, action: (Pointer) -> Unit) {
            // { int type; int count; value *values }, holding on to the objects until it is released
            val list = listChildren.invokePointer(arrayOf(target)) ?: return
            try {
                val values = list.getPointer(8) ?: return
                for (i in 0 until list.getInt(4)) action(values.getPointer(i.toLong() * Native.POINTER_SIZE))
            } finally {
                listRelease.invokeVoid(arrayOf(list))
            }
        }
    }
}
