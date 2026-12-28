package com.lagradost.cloudstream4.desktop.player

import androidx.compose.ui.awt.ComposeWindow
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.AppDirs
import com.lagradost.cloudstream4.desktop.data.OperatingSystem
import java.awt.Window
import org.jetbrains.skiko.GraphicsApi

/**
 * Decoding on the video chip of a Mac. 4K HEVC in 10 bit takes three processor cores without it and still drops frames,
 * with it about a third of one.
 *
 * What the chip decodes stays in its own memory, where VLC 3 cannot draw subtitles, and it draws them before it turns the
 * picture into the pixels the app asks for. Unless the app asks for more pixels than the video has: then it draws them at
 * the end, into those pixels. So the picture is asked for two lines higher, which does not show since it is drawn in the
 * shape of the video. VLC opens its own decoders by itself for whatever the chip cannot do.
 */
internal object VideoDecoding {
    /** Everywhere else VLC picks by itself, as it always did */
    val canUseChip: Boolean get() = AppDirs.os == OperatingSystem.MacOS

    /** If the next video should use the chip */
    val wantsChip: Boolean get() = canUseChip && AppData.settings.value.hardwareDecoding

    /** The only computers the graphics chip has made the colours on yet. A driver that refuses to would leave the video black. */
    val isTriedHere: Boolean get() = canUseChip && System.getProperty("os.arch") == "aarch64"

    /**
     * If the graphics chip can turn the pictures into red, green and blue. Not when the app is drawn by the processor,
     * as in some virtual machines: VLC is faster at it then. The same setting turns it off, for a chip that draws errors.
     */
    val canShade: Boolean
        get() = isTriedHere && AppData.settings.value.hardwareDecoding && Window.getWindows().none { it is ComposeWindow && it.renderApi in setOf(GraphicsApi.SOFTWARE_FAST, GraphicsApi.SOFTWARE_COMPAT) }

    /**
     * For everything VLC opens. On a Mac without the chip, videos that may use it get [chipOptions] on top.
     * dav1d comes first since FFmpeg takes AV1 but only shows it with a chip that can do it.
     */
    val factoryOptions: List<String> get() = if (canUseChip) listOf("--codec=dav1d,avcodec,any", "--avcodec-hw=none") else emptyList()

    /** For one video. VLC is slow to turn [tenBit] into pixels, without the graphics chip for that it has to be 8. */
    fun chipOptions(tenBit: Boolean) = listOfNotNull(":codec=videotoolbox,dav1d,avcodec,any", ":videotoolbox-cvpx-chroma=420v".takeUnless { tenBit })

    /** VLC's name for it */
    const val AV1 = "av01"

    /** Codecs VLC 3 has no way to give to the chip, these videos keep the size they always had. */
    fun neverOnChip(codec: String?): Boolean = codec?.trim()?.lowercase() in setOf("vp80", "vp90", AV1)

    /** The size to ask for with a video from the chip, more pixels than it has. Even sizes keep VLC's conversion happy. */
    fun frameSize(width: Int, height: Int): Pair<Int, Int> = width to height + 2 + height % 2

    /** How much of a video played between two times its clock told, nothing for a jump to another place */
    fun played(fromMs: Long, toMs: Long): Long = (toMs - fromMs).takeIf { it in 0..1_500 } ?: 0

    /** A video that played this long without a picture will not show one */
    const val BLANK_MS = 3_000L
}
