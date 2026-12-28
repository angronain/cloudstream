package com.lagradost.cloudstream4.desktop.player

import com.lagradost.cloudstream3.mvvm.logError
import com.sun.jna.Callback
import com.sun.jna.CallbackThreadInitializer
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import uk.co.caprica.vlcj.binding.internal.libvlc_display_callback_t
import uk.co.caprica.vlcj.binding.internal.libvlc_lock_callback_t
import uk.co.caprica.vlcj.binding.internal.libvlc_unlock_callback_t
import uk.co.caprica.vlcj.binding.internal.libvlc_video_cleanup_cb
import uk.co.caprica.vlcj.binding.internal.libvlc_video_format_cb
import uk.co.caprica.vlcj.binding.lib.LibVlc
import uk.co.caprica.vlcj.player.base.MediaPlayer
import uk.co.caprica.vlcj.player.embedded.videosurface.VideoSurface

/**
 * Has VLC write its pictures right where they are drawn from. vlcj's own surface has one place for them, so each one
 * has to be copied before the next comes, and it does not tell how VLC decoded them.
 *
 * Everything here runs on VLC's video thread, which must never wait for the UI thread.
 */
internal class PictureSurface(
    /** The pictures to ask for, from the chroma, the size with the decoder's padding and all that is known about the source */
    private val choose: (chroma: String, width: Int, height: Int, source: SourceFormat?) -> PictureFormat,
    /** Called with each picture that is due, false gives it back to be written over */
    private val show: (VideoPicture) -> Boolean,
) : VideoSurface(null) {
    private var format: PictureFormat? = null

    /** The one VLC writes to, or wrote last and nobody wanted */
    private var picture: VideoPicture? = null

    private val setup = libvlc_video_format_cb { _, chroma, width, height, pitches, lines ->
        try {
            val name = String(chroma.pointer.getByteArray(0, 4), Charsets.ISO_8859_1)
            val wanted = choose(name, width.value, height.value, source(name, width, height))
            if (format != wanted) drop()
            format = wanted
            chroma.pointer.write(0, wanted.chroma.toByteArray(Charsets.ISO_8859_1), 0, 4)
            width.value = wanted.width
            height.value = wanted.height
            pitches.pointer.write(0, IntArray(wanted.planes.size) { wanted.planes[it].pitch }, 0, wanted.planes.size)
            lines.pointer.write(0, IntArray(wanted.planes.size) { wanted.planes[it].height }, 0, wanted.planes.size)
            1
        } catch (t: Throwable) {
            logError(t)
            0
        }
    }

    private fun source(chroma: String, width: IntByReference, height: IntByReference): SourceFormat? {
        if (!VideoDecoding.isTriedHere) return null
        // Both point into VLC's description of the source, where the height follows the width
        val start = Pointer.nativeValue(width.pointer)
        if (Pointer.nativeValue(height.pointer) != start + 4) return null
        return SourceFormat.read(chroma, Pointer(start - 4).getIntArray(0, SourceFormat.INTS))
    }

    private val lock = libvlc_lock_callback_t { _, planes ->
        val picture = picture ?: VideoPicture(format!!).also { picture = it }
        picture.addresses.forEachIndexed { i, address -> planes.pointer.setPointer(i * Native.POINTER_SIZE.toLong(), Pointer(address)) }
        null
    }

    private val unlock = libvlc_unlock_callback_t { _, _, _ -> }

    private val display = libvlc_display_callback_t { _, _ ->
        try {
            if (picture?.let(show) == true) picture = null
        } catch (t: Throwable) {
            logError(t)
        }
    }

    private val cleanup = libvlc_video_cleanup_cb { drop() }

    private fun drop() {
        picture?.close()
        picture = null
    }

    init {
        // Else VLC's thread is made known to Java and forgotten again for every one of these calls
        val thread = CallbackThreadInitializer(true, false, "vlc-pictures")
        listOf<Callback>(setup, lock, unlock, display, cleanup).forEach { Native.setCallbackThreadInitializer(it, thread) }
    }

    override fun attach(mediaPlayer: MediaPlayer) {
        LibVlc.libvlc_video_set_format_callbacks(mediaPlayer.mediaPlayerInstance(), setup, cleanup)
        LibVlc.libvlc_video_set_callbacks(mediaPlayer.mediaPlayerInstance(), lock, unlock, display, Pointer.NULL)
    }
}
