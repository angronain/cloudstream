package com.lagradost.cloudstream4.desktop.player

import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream4.desktop.data.AppDns
import com.lagradost.cloudstream4.desktop.data.Trailer
import com.lagradost.cloudstream4.desktop.ui.audioUrls
import com.lagradost.cloudstream4.desktop.ui.playbackUrl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.stream.AudioTrackType
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.StreamInfo
import java.util.concurrent.TimeUnit

/** Something VLC can open, [audioUrl] when the sound is in a stream of its own */
data class TrailerStream(val url: String, val audioUrl: String? = null)

/** A file of a video on YouTube, with a picture or with sound */
internal data class YoutubeFile(
    val url: String,
    val codec: String,
    val height: Int = 0,
    val bitrate: Int = 0,
    /** Spoken by others than in the original */
    val isDubbed: Boolean = false,
)

/**
 * The streams of a trailer. YouTube gives two kinds: a playlist (HLS) with everything in it, that VLC reads as fast as
 * it wants, and one file for the picture and one for the sound. The files are slowed down to about twice the speed they
 * play at, so they are only second.
 */
object TrailerStreams {
    private const val TIMEOUT_MS = 25_000L
    private const val MAX_HEIGHT = 1080

    /** What to play for [trailer], the best one first. An exception when there is nothing, as for a video that was removed */
    suspend fun of(trailer: Trailer, maxQuality: Int): List<TrailerStream> = withTimeout(TIMEOUT_MS) {
        when {
            trailer.youtubeId != null -> youtube(trailer.url, maxQuality)
            trailer.isFile -> listOf(TrailerStream(proxied(trailer.url, trailer.headers, trailer.referer)))
            else -> {
                val links = ArrayList<ExtractorLink>()
                loadExtractor(trailer.url, trailer.referer, {}, { synchronized(links) { links += it } })
                synchronized(links) { links.sortedByDescending { it.quality.takeIf { quality -> quality <= MAX_HEIGHT } ?: 0 } }
                    .take(3).map { TrailerStream(it.playbackUrl(), it.audioUrls().firstOrNull()) }
            }
        }.ifEmpty { error("The trailer has no streams") }
    }

    private fun proxied(url: String, headers: Map<String, String> = emptyMap(), referer: String? = null) =
        if (headers.isEmpty() && referer.isNullOrBlank() && !AppDns.isOn) url else StreamProxy.proxy(url, headers, referer)

    private suspend fun youtube(url: String, maxQuality: Int): List<TrailerStream> {
        val info = runInterruptible(Dispatchers.IO) {
            install
            StreamInfo.getInfo(url)
        }
        val videos = info.videoOnlyStreams.orEmpty().filter { it.isUrl && it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP }
            .map { YoutubeFile(it.content, it.codec.orEmpty(), it.height, it.bitrate) }
        val sounds = info.audioStreams.orEmpty().filter { it.isUrl && it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP }
            .map { YoutubeFile(it.content, it.codec.orEmpty(), bitrate = it.averageBitrate, isDubbed = it.audioTrackType != null && it.audioTrackType != AudioTrackType.ORIGINAL) }
        return choose(info.hlsUrl, videos, sounds, maxQuality).map { TrailerStream(proxied(it.url), it.audioUrl?.let { audio -> proxied(audio) }) }
    }

    /** VLC picks the quality of a playlist by itself, so with a limit below what it may pick the files go first */
    internal fun choose(playlist: String?, videos: List<YoutubeFile>, sounds: List<YoutubeFile>, maxQuality: Int): List<TrailerStream> {
        val max = if (maxQuality in 1 until MAX_HEIGHT) maxQuality else MAX_HEIGHT
        // Without the help of the graphics card H.264 is by far the easiest to decode
        val video = videos.filter { it.height <= max }.maxWithOrNull(compareBy({ it.height }, { it.codec.startsWith("avc1") }, { !it.codec.startsWith("av01") }, { it.bitrate }))
            ?: videos.minByOrNull { it.height }
        val sound = sounds.maxWithOrNull(compareBy({ !it.isDubbed }, { it.codec.startsWith("mp4a") }, { it.bitrate }))
        val files = if (video != null && sound != null) TrailerStream(video.url, sound.url) else null
        val list = playlist?.takeIf { it.isNotBlank() }?.let { TrailerStream(it) }
        return if (max < MAX_HEIGHT) listOfNotNull(files, list) else listOfNotNull(list, files)
    }

    /** Once, before the first trailer */
    private val install by lazy { NewPipe.init(Requests) }

    /** NewPipe's requests with the app's own client, so they find the way around a blocked DNS too */
    private object Requests : Downloader() {
        private const val BROWSER = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:140.0) Gecko/20100101 Firefox/140.0"

        private val client by lazy { app.baseClient.newBuilder().callTimeout(20, TimeUnit.SECONDS).build() }

        override fun execute(request: Request): Response {
            val built = okhttp3.Request.Builder().url(request.url())
                .method(request.httpMethod(), request.dataToSend()?.toRequestBody())
                .header("User-Agent", BROWSER)
                .apply {
                    request.headers().forEach { (name, values) ->
                        removeHeader(name)
                        values.forEach { addHeader(name, it) }
                    }
                }.build()
            client.newCall(built).execute().use { response ->
                if (response.code == 429) throw ReCaptchaException("Too many requests", request.url())
                return Response(response.code, response.message, response.headers.toMultimap(), response.body.string(), response.request.url.toString())
            }
        }
    }
}
