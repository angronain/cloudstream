package com.lagradost.cloudstream4.desktop.player.preview

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.desktop.data.AppLog
import com.lagradost.cloudstream4.desktop.player.Vlc
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Rect
import org.jetbrains.skia.SamplingMode
import uk.co.caprica.vlcj.factory.MediaPlayerFactory
import uk.co.caprica.vlcj.media.callback.seekable.SeekableCallbackMedia
import uk.co.caprica.vlcj.player.base.MediaPlayer
import uk.co.caprica.vlcj.player.base.MediaPlayerEventAdapter
import uk.co.caprica.vlcj.player.embedded.EmbeddedMediaPlayer
import uk.co.caprica.vlcj.player.embedded.videosurface.callback.BufferFormat
import uk.co.caprica.vlcj.player.embedded.videosurface.callback.BufferFormatCallback
import uk.co.caprica.vlcj.player.embedded.videosurface.callback.RenderCallback
import uk.co.caprica.vlcj.player.embedded.videosurface.callback.format.RV32BufferFormat
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Turns what a source found into a small picture. Blocks, and is only used by one thread at a time. */
internal interface PreviewDecoder {
    /** Null when it cannot be decoded */
    fun decode(clip: PreviewClip): ImageBitmap?
    fun release()
}

/** The size of a picture of a video of [width] by [height], large enough for screens with small pixels. VLC wants it even. */
internal fun pictureSize(width: Int, height: Int): Pair<Int, Int> {
    val scale = minOf(1.0, PICTURE_WIDTH.toDouble() / width.coerceAtLeast(1), PICTURE_HEIGHT.toDouble() / height.coerceAtLeast(1))
    fun scaled(value: Int) = ((value * scale).toInt() / 2 * 2).coerceAtLeast(2)
    return scaled(width) to scaled(height)
}

private const val PICTURE_WIDTH = 320
private const val PICTURE_HEIGHT = 240

/** Decodes with a second, silent VLC player that only ever gets a single frame, from memory */
internal class VlcPreviewDecoder : PreviewDecoder {
    private var player: EmbeddedMediaPlayer? = null
    /** Kept so it is not garbage collected while VLC reads it */
    private var media: ClipMedia? = null

    @Volatile
    private var picture = CompletableFuture<ImageBitmap?>()

    override fun decode(clip: PreviewClip): ImageBitmap? = when (clip) {
        is PreviewClip.Tile -> tile(clip)
        is PreviewClip.Video -> video(clip)
    }

    private fun video(clip: PreviewClip.Video): ImageBitmap? {
        val player = player ?: newPlayer()?.also { player = it } ?: return null
        val result = CompletableFuture<ImageBitmap?>()
        picture = result
        val source = ClipMedia(clip.bytes)
        media = source
        try {
            val options = listOfNotNull(clip.demux?.let { ":demux=$it" }).toTypedArray()
            if (!player.media().play(source, *options)) return null
            return result.get(DECODE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            return null
        } finally {
            player.controls().stop()
        }
    }

    private fun newPlayer(): EmbeddedMediaPlayer? {
        val factory = factory ?: return null
        val player = factory.mediaPlayers().newEmbeddedMediaPlayer()
        var info: ImageInfo? = null
        val format = object : BufferFormatCallback {
            override fun getBufferFormat(sourceWidth: Int, sourceHeight: Int): BufferFormat {
                val (width, height) = pictureSize(sourceWidth, sourceHeight)
                info = ImageInfo.makeN32(width, height, ColorAlphaType.OPAQUE)
                return RV32BufferFormat(width, height)
            }

            override fun newFormatSize(bufferWidth: Int, bufferHeight: Int, displayWidth: Int, displayHeight: Int) = Unit
            override fun allocatedBuffers(buffers: Array<out ByteBuffer>) = Unit
        }
        val render = object : RenderCallback {
            override fun lock(mediaPlayer: MediaPlayer) = Unit
            override fun unlock(mediaPlayer: MediaPlayer) = Unit

            override fun display(mediaPlayer: MediaPlayer, nativeBuffers: Array<out ByteBuffer>, bufferFormat: BufferFormat, displayWidth: Int, displayHeight: Int) {
                val size = info ?: return
                if (picture.isDone) return
                val buffer = nativeBuffers[0].apply { rewind() }
                val bytes = ByteArray(size.width * size.height * 4)
                if (buffer.remaining() < bytes.size) return
                buffer.get(bytes)
                val bitmap = Bitmap().apply {
                    allocPixels(size)
                    installPixels(bytes)
                    setImmutable()
                }
                picture.complete(bitmap.asComposeImageBitmap())
            }
        }
        player.videoSurface().set(factory.videoSurfaces().newVideoSurface(format, render, true))
        player.events().addMediaPlayerEventListener(object : MediaPlayerEventAdapter() {
            // The end is told before the frame is shown, it is the only one there is
            override fun finished(mediaPlayer: MediaPlayer) = endSoon()
            override fun error(mediaPlayer: MediaPlayer) {
                picture.complete(null)
            }

            private fun endSoon() {
                picture.completeOnTimeout(null, AFTER_END_MS, TimeUnit.MILLISECONDS)
            }
        })
        return player
    }

    private fun tile(clip: PreviewClip.Tile): ImageBitmap? = Image.makeFromEncoded(clip.bytes).use { image ->
        val width = image.width / clip.columns
        val height = image.height / clip.rows
        if (width <= 0 || height <= 0) return null
        val (outWidth, outHeight) = pictureSize(width, height)
        val from = Rect.makeXYWH(clip.index % clip.columns * width.toFloat(), clip.index / clip.columns * height.toFloat(), width.toFloat(), height.toFloat())
        val bitmap = Bitmap().apply { allocPixels(ImageInfo.makeN32(outWidth, outHeight, ColorAlphaType.OPAQUE)) }
        Canvas(bitmap).use { it.drawImageRect(image, from, Rect.makeWH(outWidth.toFloat(), outHeight.toFloat()), SamplingMode.LINEAR, null, true) }
        bitmap.setImmutable()
        bitmap.asComposeImageBitmap()
    }

    override fun release() {
        player?.release()
        player = null
        media = null
    }

    private class ClipMedia(private val bytes: ByteArray) : SeekableCallbackMedia(64 * 1024) {
        private var position = 0
        override fun onGetSize(): Long = bytes.size.toLong()
        override fun onOpen(): Boolean {
            position = 0
            return true
        }

        override fun onRead(buffer: ByteArray, bufferSize: Int): Int {
            val count = minOf(bufferSize, buffer.size, bytes.size - position)
            bytes.copyInto(buffer, 0, position, position + count)
            position += count
            return count
        }

        override fun onSeek(offset: Long): Boolean {
            if (offset !in 0..bytes.size) return false
            position = offset.toInt()
            return true
        }

        override fun onClose() = Unit
    }

    private companion object {
        const val DECODE_TIMEOUT_MS = 4_000L
        const val AFTER_END_MS = 500L

        /** Apart from the player's own: no sound, one thread and no waiting. Like that one it is kept until the app quits. */
        val factory: MediaPlayerFactory? by lazy {
            try {
                if (!Vlc.isInstalled) return@lazy null
                MediaPlayerFactory(
                    "--quiet", "--no-audio", "--no-spu", "--no-osd", "--no-sub-autodetect-file", "--no-video-title-show", "--no-stats",
                    "--no-metadata-network-access", "--codec=dav1d,avcodec,any", "--avcodec-hw=none", "--avcodec-threads=1",
                    "--file-caching=0", "--network-caching=0", "--live-caching=0",
                )
            } catch (t: Throwable) {
                AppLog.log("Previews: VLC could not start")
                logError(t)
                null
            }
        }
    }
}
