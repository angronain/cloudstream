package com.lagradost.cloudstream4.desktop.player

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.AppDirs
import com.lagradost.cloudstream4.desktop.data.AppLog
import com.lagradost.cloudstream4.desktop.data.I18n
import com.lagradost.cloudstream4.desktop.data.SUBTITLES_OFF
import com.lagradost.cloudstream4.desktop.data.subtitleText
import com.lagradost.cloudstream4.subtitles.SileroFrames
import com.lagradost.cloudstream4.subtitles.SpeechClip
import com.lagradost.cloudstream4.subtitles.SubtitleAlignment
import com.lagradost.cloudstream4.subtitles.SubtitleTimes
import com.lagradost.cloudstream4.subtitles.SubtitleTiming
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import uk.co.caprica.vlcj.player.base.MediaPlayer
import uk.co.caprica.vlcj.player.base.MediaPlayerEventAdapter
import java.io.File
import java.io.RandomAccessFile
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.util.Locale
import kotlin.math.max

/** Languages offered for subtitles, with the codes OpenSubtitles uses */
val subtitleLanguages = listOf(
    "en" to "English", "fr" to "Français", "zh-cn" to "中文", "es" to "Español", "de" to "Deutsch",
    "it" to "Italiano", "pt-br" to "Português (BR)", "ja" to "日本語", "ko" to "한국어", "ar" to "العربية", "ru" to "Русский",
    "nl" to "Nederlands", "pl" to "Polski", "tr" to "Türkçe", "sv" to "Svenska", "hi" to "हिन्दी",
)

object SubtitleLanguage {
    /** The OpenSubtitles code of the app language, English when it has no subtitles listed */
    fun ofApp(): String = when (val app = I18n.current) {
        "zh" -> "zh-cn"
        "pt" -> "pt-br"
        else -> subtitleLanguages.firstOrNull { it.first == app }?.first ?: app.ifEmpty { "en" }
    }

    /** What to turn on for the show at [mediaUrl], null when subtitles stay off */
    fun wanted(mediaUrl: String): String? {
        val settings = AppData.settings.value
        val show = AppData.subtitlePreference(mediaUrl)
        if (show == SUBTITLES_OFF) return null
        if (show != null) return show
        if (!settings.autoSubtitles) return null
        return settings.subtitleLanguage.ifEmpty { ofApp() }
    }

    /**
     * The language of the second subtitle to turn on for the show at [mediaUrl], null for none.
     * [shown] is the language of the first one, null when it is not known or there is none.
     */
    fun wantedSecond(mediaUrl: String, shown: String?): String? = AppData.settings.value.let { settings ->
        secondOf(
            setting = settings.secondSubtitleLanguage.takeIf { settings.autoSubtitles },
            ofShow = AppData.secondSubtitlePreference(mediaUrl),
            firstOfShow = AppData.subtitlePreference(mediaUrl),
            first = listOfNotNull(wanted(mediaUrl), shown),
        )
    }

    /** The show's own choice, else the setting unless the user turned subtitles off there. Never one of [first]'s. */
    fun secondOf(setting: String?, ofShow: String?, firstOfShow: String?, first: List<String>): String? {
        if (ofShow == SUBTITLES_OFF) return null
        val language = ofShow ?: setting.takeIf { firstOfShow != SUBTITLES_OFF }
        return language?.takeUnless { it.isEmpty() || first.any { other -> same(it, other) } }
    }

    /** "pt" and "pt-br" are the same to someone reading both */
    private fun same(a: String, b: String) = a.substringBefore('-').equals(b.substringBefore('-'), ignoreCase = true)

    fun name(code: String): String = subtitleLanguages.firstOrNull { it.first == code }?.second
        ?: Locale.forLanguageTag(code).let { it.getDisplayLanguage(it) }.ifEmpty { code }

    /** Names a subtitle or track label may use for [code]: "fr", "fra", "fre", "French", "Français" */
    private fun namesOf(code: String): List<String> {
        val base = code.substringBefore('-').lowercase()
        val locale = Locale.forLanguageTag(base)
        val iso3 = runCatching { locale.isO3Language }.getOrDefault("")
        val bibliographic = mapOf("fra" to "fre", "deu" to "ger", "zho" to "chi", "nld" to "dut", "ces" to "cze", "ron" to "rum", "ell" to "gre", "fas" to "per")[iso3]
        return listOfNotNull(
            base, iso3, bibliographic,
            locale.getDisplayLanguage(Locale.ENGLISH).lowercase(),
            locale.getDisplayLanguage(locale).lowercase(),
            locale.getDisplayLanguage(Locale.getDefault()).lowercase(),
        ).filter { it.isNotEmpty() }.distinct()
    }

    /** Whether a subtitle labelled [label], with the language tag [tag] if known, is in [code] */
    fun matches(code: String, label: String?, tag: String? = null): Boolean {
        val base = code.substringBefore('-').lowercase()
        if (tag != null) return tag.substringBefore('-').lowercase() == base
        val text = label?.lowercase() ?: return false
        return namesOf(code).any { name ->
            // Short codes only as whole words, "en" is in many words
            if (name.length <= 3) Regex("""(^|[^\p{L}])${Regex.escape(name)}($|[^\p{L}])""").containsMatchIn(text)
            else text.contains(name)
        }
    }

    /** The language code of a subtitle the user picked, to remember it for the show */
    fun codeOf(label: String?, tag: String?): String? {
        tag?.substringBefore('-')?.lowercase()?.let { base -> return subtitleLanguages.firstOrNull { it.first.substringBefore('-') == base }?.first ?: base }
        return subtitleLanguages.firstOrNull { matches(it.first, label) }?.first
    }
}

/**
 * Lines up a subtitle file with the speech of the video, like ffsubsync. Three clips of the video's audio are taken
 * across the episode, the moments people start speaking are found with the Silero speech detector, and the delay
 * where the most lines start on speech wins, if the clips agree on it.
 */
object SubtitleSync {
    private const val RATE = SubtitleAlignment.RATE
    private const val CLIP_MS = SubtitleAlignment.CLIP_MS

    private val minConfidence: Double
        get() = if (SileroVad.available) SubtitleAlignment.SILERO_CONFIDENCE else SubtitleAlignment.LOUDNESS_CONFIDENCE

    /** Start and end of every cue in milliseconds */
    fun cues(file: File): List<LongRange> = runCatching { SubtitleTimes.cues(subtitleText(file.readBytes()).lines()) }.getOrDefault(emptyList())

    /** A copy of [file] with every cue moved by [timing], for the speed changes VLC cannot do itself */
    fun retimed(file: File, timing: SubtitleTiming): File {
        val ass = file.extension.equals("ass", true) || file.extension.equals("ssa", true)
        val lines = SubtitleTimes.retimed(subtitleText(file.readBytes()).lines(), timing, ass)
        return File(file.parentFile, "${file.nameWithoutExtension}-synced.${file.extension}").apply { writeText(lines.joinToString("\n")) }
    }

    /**
     * How to line [subtitle] up with the speech of [url], null when the clips do not agree on it.
     * The audio is taken with silent VLC players, which decode faster than playback.
     */
    suspend fun timingFor(url: String, subtitle: File, positionMs: Long, lengthMs: Long): SubtitleTiming? {
        val cues = cues(subtitle)
        AppLog.log("Subtitles: syncing ${cues.size} lines")
        if (cues.size < SubtitleAlignment.MIN_CUES) return null
        // Spread over the video, at the user's place when the length is not known
        val starts = if (lengthMs > 8 * CLIP_MS) listOf(0.15, 0.4, 0.65, 0.85).map { (lengthMs * it).toLong() - CLIP_MS / 2 }
        else listOf(0L, 300_000L, 600_000L).map { max(0, positionMs - 30_000) + it }
        val clips = listening.withLock { heard?.takeIf { it.url == url && it.starts == starts }?.clips ?: listen(url, starts) }
        if (clips.size < 2) return null
        return withContext(Dispatchers.Default) { SubtitleAlignment.bestTiming(clips, cues, minConfidence) { AppLog.log("Subtitles: $it") } }
    }

    private class Heard(val url: String, val starts: List<Long>, val clips: List<SpeechClip>)

    /** Two subtitles can be shown at once. They are lined up one after the other, with the same clips, downloaded once. */
    private val listening = Mutex()
    private var heard: Heard? = null
    private var heardAhead: Heard? = null

    private suspend fun listen(url: String, starts: List<Long>): List<SpeechClip> {
        val clips = coroutineScope {
            starts.mapIndexed { index, start ->
                async {
                    val wav = File(AppDirs.cacheDir, "subtitle-sync-$index.wav")
                    try {
                        val decoded = withTimeoutOrNull(120_000) { extractAudio(url, wav, start, start + CLIP_MS) } ?: false
                        if (decoded) withContext(Dispatchers.Default) { speechOf(readWav(wav))?.let { SpeechClip(start, it) } } else null
                    } finally {
                        wav.delete()
                    }
                }
            }.awaitAll().filterNotNull()
        }
        // Taken again next time if one of them failed
        if (clips.size == starts.size) heard = Heard(url, starts, clips)
        return clips
    }

    private suspend fun extractAudio(url: String, out: File, startMs: Long, endMs: Long): Boolean {
        val factory = Vlc.factory ?: return false
        out.delete()
        val player = withContext(Dispatchers.IO) { factory.mediaPlayers().newMediaPlayer() }
        try {
            val ended = CompletableDeferred<Boolean>()
            player.events().addMediaPlayerEventListener(object : MediaPlayerEventAdapter() {
                override fun finished(mediaPlayer: MediaPlayer) { ended.complete(true) }
                override fun stopped(mediaPlayer: MediaPlayer) { ended.complete(true) }
                override fun error(mediaPlayer: MediaPlayer) { ended.complete(false) }
            })
            val dst = out.absolutePath.replace("\\", "/")
            // VLC ignores a stop time on some streams, the clip is cut once long enough instead
            val started = player.media().play(
                url,
                ":start-time=${startMs / 1000.0}",
                ":no-sout-video",
                ":no-sout-spu",
                ":sout=#transcode{vcodec=none,scodec=none,acodec=s16l,channels=1,samplerate=$RATE}:std{access=file,mux=wav,dst=\"$dst\"}",
            )
            if (!started) return false
            val wanted = 44 + (endMs - startMs) * RATE * 2 / 1000
            while (!ended.isCompleted && out.length() < wanted) delay(250)
            AppLog.log("Subtitles: took ${out.length() / (RATE * 2)}s of audio")
            return out.length() > RATE * 2 * 30L
        } catch (t: Throwable) {
            if (t !is CancellationException) logError(t)
            throw t
        } finally {
            // Releasing blocks until LibVLC is done
            Thread {
                player.controls().stop()
                player.release()
            }.start()
        }
    }

    /** 16 bit mono samples, the wav header skipped */
    private fun readWav(file: File): ShortArray {
        RandomAccessFile(file, "r").use { input ->
            val bytes = ByteArray(input.length().toInt())
            input.readFully(bytes)
            var offset = 12
            while (offset + 8 <= bytes.size) {
                val id = String(bytes, offset, 4, Charsets.US_ASCII)
                val size = (bytes[offset + 4].toInt() and 0xff) or ((bytes[offset + 5].toInt() and 0xff) shl 8) or
                    ((bytes[offset + 6].toInt() and 0xff) shl 16) or ((bytes[offset + 7].toInt() and 0xff) shl 24)
                if (id == "data") {
                    // The size is not filled in when VLC stops early
                    val length = if (size <= 0 || offset + 8 + size > bytes.size) bytes.size - offset - 8 else size
                    return ShortArray(length / 2) { i ->
                        val at = offset + 8 + i * 2
                        ((bytes[at].toInt() and 0xff) or (bytes[at + 1].toInt() shl 8)).toShort()
                    }
                }
                offset += 8 + size + (size and 1)
            }
        }
        return ShortArray(0)
    }

    /** Speech likelihood per 10 ms frame, from Silero, else from the loudness of the voice band */
    private fun speechOf(samples: ShortArray): FloatArray? {
        if (!SubtitleAlignment.isLongEnough(samples)) return null
        return SileroVad.frames(samples) ?: SubtitleAlignment.voiceBandLevel(samples)
    }

    /** The delay just ahead of [positionMs], for subtitles whose delay changes along the video */
    suspend fun delayAt(url: String, subtitle: File, positionMs: Long): Long? {
        val cues = cues(subtitle)
        val clip = listening.withLock {
            // The other subtitle may have asked a moment ago
            heardAhead?.takeIf { it.url == url && positionMs - it.starts.first() in 0..FOLLOW_REUSE_MS }?.clips?.first() ?: listenAhead(url, positionMs)
        } ?: return null
        return withContext(Dispatchers.Default) {
            SubtitleAlignment.checked(clip, cues, 1.0, minConfidence)?.first.also { AppLog.log("Subtitles: ${it ?: "no"} delay at ${clip.startMs / 1000}s") }
        }
    }

    private suspend fun listenAhead(url: String, positionMs: Long): SpeechClip? {
        val wav = File(AppDirs.cacheDir, "subtitle-follow.wav")
        try {
            val decoded = withTimeoutOrNull(120_000) { extractAudio(url, wav, positionMs, positionMs + CLIP_MS) } ?: false
            if (!decoded) return null
            val speech = withContext(Dispatchers.Default) { speechOf(readWav(wav)) } ?: return null
            return SpeechClip(positionMs, speech).also { heardAhead = Heard(url, listOf(positionMs), listOf(it)) }
        } finally {
            wav.delete()
        }
    }

    private const val FOLLOW_REUSE_MS = 20_000L
}

/** Silero VAD, a small speech detection model run with ONNX Runtime. Not available where ONNX Runtime has no library (Intel Macs) */
object SileroVad {
    private val session: OrtSession? by lazy {
        try {
            val model = SileroVad::class.java.getResourceAsStream("/silero/silero_vad.onnx")?.use { it.readBytes() } ?: return@lazy null
            OrtEnvironment.getEnvironment().createSession(model, OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(1)
                setInterOpNumThreads(1)
            })
        } catch (t: Throwable) {
            AppLog.log("Subtitles: Silero is not available, ${t.message}")
            null
        }
    }

    val available: Boolean get() = session != null

    /** How likely someone speaks in each 10 ms frame, null when Silero cannot run */
    fun frames(samples: ShortArray): FloatArray? {
        val session = session ?: return null
        val env = OrtEnvironment.getEnvironment()
        return try {
            val state = FloatArray(SileroFrames.STATE_SIZE)
            OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(SubtitleAlignment.RATE.toLong())), longArrayOf()).use { sr ->
                SileroFrames.of(samples) { input ->
                    OnnxTensor.createTensor(env, FloatBuffer.wrap(input), longArrayOf(1, input.size.toLong())).use { audio ->
                        OnnxTensor.createTensor(env, FloatBuffer.wrap(state), longArrayOf(2, 1, 128)).use { stateIn ->
                            session.run(mapOf("input" to audio, "state" to stateIn, "sr" to sr)).use { result ->
                                (result[1] as OnnxTensor).floatBuffer.get(state)
                                (result[0] as OnnxTensor).floatBuffer.get(0)
                            }
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            logError(t)
            null
        }
    }
}
