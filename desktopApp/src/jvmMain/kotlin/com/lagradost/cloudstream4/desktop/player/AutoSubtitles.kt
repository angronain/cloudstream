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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import uk.co.caprica.vlcj.player.base.MediaPlayer
import uk.co.caprica.vlcj.player.base.MediaPlayerEventAdapter
import java.io.File
import java.io.RandomAccessFile
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.max
import kotlin.math.sqrt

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
 * What lines a subtitle up with the video: a delay, and a speed change when it was made for another frame rate.
 * [varies] when the delay changes along the video, the subtitle being for a cut with other pauses or breaks.
 */
data class SubtitleTiming(val delayMs: Long, val scale: Double = 1.0, val varies: Boolean = false) {
    /** Where a cue at [ms] in the subtitle file belongs in the video */
    fun map(ms: Long): Long = (ms * scale + delayMs).toLong()
}

/**
 * Lines up a subtitle file with the speech of the video, like ffsubsync. Three clips of the video's audio are taken
 * across the episode, the moments people start speaking are found with the Silero speech detector, and the delay
 * where the most lines start on speech wins, if the clips agree on it.
 */
object SubtitleSync {
    private const val RATE = 16_000
    private const val FRAME_MS = 10
    private const val CLIP_MS = 80_000L
    private const val MAX_SHIFT_MS = 60_000
    private const val SHIFT = MAX_SHIFT_MS / FRAME_MS

    /** Subtitles made for a PAL, film or NTSC release drift against the others by these factors */
    private val scales = listOf(1.0, 25 / 23.976, 23.976 / 25, 24 / 23.976, 23.976 / 24, 25.0 / 24, 24.0 / 25)

    private val cueTime = Regex("""((?:\d{1,3}:)?\d{1,2}:\d{2}[.,]\d{1,3})\s*-->\s*((?:\d{1,3}:)?\d{1,2}:\d{2}[.,]\d{1,3})""")
    private val assDialogue = Regex("""^Dialogue:\s*[^,]*,(\d+:\d{2}:\d{2}[.,]\d{1,3}),(\d+:\d{2}:\d{2}[.,]\d{1,3}),""", RegexOption.IGNORE_CASE)
    private val timestamp = Regex("""(?:\d{1,3}:)?\d{1,2}:\d{2}[.,]\d{1,3}""")

    private fun parseTime(text: String): Long {
        val parts = text.replace(',', '.').split(':')
        val seconds = parts.last().toDouble()
        val minutes = parts.getOrNull(parts.size - 2)?.toLong() ?: 0
        val hours = if (parts.size >= 3) parts[parts.size - 3].toLong() else 0
        return ((hours * 3600 + minutes * 60) * 1000 + seconds * 1000).toLong()
    }

    /** Start and end of every cue in milliseconds */
    fun cues(file: File): List<LongRange> = runCatching {
        file.readLines().mapNotNull { line ->
            (assDialogue.find(line) ?: cueTime.find(line))?.let { match ->
                val start = parseTime(match.groupValues[1])
                val end = parseTime(match.groupValues[2])
                if (end > start) start..end else null
            }
        }
    }.getOrDefault(emptyList())

    /** A copy of [file] with every cue moved by [timing], for the speed changes VLC cannot do itself */
    fun retimed(file: File, timing: SubtitleTiming): File {
        val ass = file.extension.equals("ass", true) || file.extension.equals("ssa", true)
        fun shift(text: String): String {
            val ms = timing.map(parseTime(text)).coerceAtLeast(0)
            val h = ms / 3_600_000
            val m = ms / 60_000 % 60
            val s = ms / 1000 % 60
            return if (ass) "%d:%02d:%02d.%02d".format(h, m, s, ms % 1000 / 10)
            else "%02d:%02d:%02d%s%03d".format(h, m, s, if (text.contains(',')) "," else ".", ms % 1000)
        }
        val lines = file.readLines().map { line ->
            when {
                ass && assDialogue.containsMatchIn(line) -> {
                    var count = 0
                    timestamp.replace(line) { if (count++ < 2) shift(it.value) else it.value }
                }
                !ass && line.contains("-->") -> timestamp.replace(line) { shift(it.value) }
                else -> line
            }
        }
        return File(file.parentFile, "${file.nameWithoutExtension}-synced.${file.extension}").apply { writeText(lines.joinToString("\n")) }
    }

    /** One stretch of the video's audio: how likely someone speaks in each 10 ms frame */
    private class Clip(val startMs: Long, val speech: FloatArray)

    /**
     * How to line [subtitle] up with the speech of [url], null when the clips do not agree on it.
     * The audio is taken with silent VLC players, which decode faster than playback.
     */
    suspend fun timingFor(url: String, subtitle: File, positionMs: Long, lengthMs: Long): SubtitleTiming? {
        val cues = cues(subtitle)
        AppLog.log("Subtitles: syncing ${cues.size} lines")
        if (cues.size < 20) return null
        // Spread over the video, at the user's place when the length is not known
        val starts = if (lengthMs > 8 * CLIP_MS) listOf(0.15, 0.4, 0.65, 0.85).map { (lengthMs * it).toLong() - CLIP_MS / 2 }
        else listOf(0L, 300_000L, 600_000L).map { max(0, positionMs - 30_000) + it }
        val clips = coroutineScope {
            starts.mapIndexed { index, start ->
                async {
                    val wav = File(AppDirs.cacheDir, "subtitle-sync-$index.wav")
                    try {
                        val decoded = withTimeoutOrNull(120_000) { extractAudio(url, wav, start, start + CLIP_MS) } ?: false
                        if (decoded) withContext(Dispatchers.Default) { speechOf(readWav(wav))?.let { Clip(start, it) } } else null
                    } finally {
                        wav.delete()
                    }
                }
            }.awaitAll().filterNotNull()
        }
        if (clips.size < 2) return null
        return withContext(Dispatchers.Default) { bestTiming(clips, cues) }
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
        if (samples.size < RATE * 30) return null
        return SileroVad.frames(samples, RATE, FRAME_MS) ?: voiceBandLevel(samples)
    }

    /** Loudness of the voice band, 300 Hz to 3 kHz, from 0 for the quiet parts of the clip to 1 for the loud ones */
    private fun voiceBandLevel(samples: ShortArray): FloatArray? {
        val frame = RATE * FRAME_MS / 1000
        val frames = samples.size / frame
        val energy = FloatArray(frames)
        // Two band-pass biquads one after the other
        val w = 2 * PI * 949 / RATE
        val alpha = sin(w) / (2 * 0.35)
        val a0 = 1 + alpha
        val b0 = alpha / a0
        val a1 = -2 * cos(w) / a0
        val a2 = (1 - alpha) / a0
        val state = DoubleArray(8)
        fun stage(x: Double, at: Int): Double {
            val y = b0 * x - b0 * state[at + 1] - a1 * state[at + 2] - a2 * state[at + 3]
            state[at + 1] = state[at]
            state[at] = x
            state[at + 3] = state[at + 2]
            state[at + 2] = y
            return y
        }
        for (f in 0 until frames) {
            var sum = 0.0
            for (i in f * frame until (f + 1) * frame) {
                val y = stage(stage(samples[i] / 32768.0, 0), 4)
                sum += y * y
            }
            energy[f] = ln(sum / frame + 1e-10).toFloat()
        }
        val sorted = energy.sortedArray()
        val quiet = sorted[(sorted.size * 0.2).toInt()]
        val loud = sorted[(sorted.size * 0.95).toInt()]
        if (loud - quiet < 0.5f) return null
        return FloatArray(frames) { ((energy[it] - quiet) / (loud - quiet)).coerceIn(0f, 1f) }
    }

    /** Where in a clip [speech] lines up best with [cues] slowed down by [scale]: the delay and how much it stands out */
    private fun align(clip: Clip, cues: List<LongRange>, scale: Double): Pair<Long, Double> {
        val n = clip.speech.size
        // Speaking or not, and the moments speech starts
        val talking = DoubleArray(n) { if (clip.speech[it] > 0.5f) 1.0 else -1.0 }
        val smooth = DoubleArray(n) { i -> (max(0, i - 2)..minOf(n - 1, i + 2)).sumOf { clip.speech[it].toDouble() } / 5 }
        val onsets = DoubleArray(n) { i -> if (i == 0) 0.0 else max(0.0, smooth[i] - smooth[i - 1]) }
        center(talking)
        center(onsets)
        // Cue coverage and cue starts around the clip, wide enough for every delay tried
        val span = n + 2 * SHIFT
        val shown = DoubleArray(span)
        val starts = DoubleArray(span)
        val firstMs = clip.startMs - MAX_SHIFT_MS
        for (cue in cues) {
            val from = ((cue.first * scale - firstMs) / FRAME_MS).toInt()
            val to = ((cue.last * scale - firstMs) / FRAME_MS).toInt()
            if (to < 0 || from >= span) continue
            for (i in max(0, from) until minOf(span, to)) shown[i] = 1.0
            for (i in max(0, from - 10) until minOf(span, from + 10)) starts[i] = 1.0
        }
        // A delay d shows the cue that starts at t at t + d, so frame i of the clip meets the cues at i - d
        val combined = standardized(correlate(shown, talking)).also { other ->
            val second = standardized(correlate(starts, onsets))
            for (k in other.indices) other[k] += second[k]
        }
        val best = combined.indices.maxBy { combined[it] }
        val confidence = standardized(combined)[best]
        return (SHIFT - best).toLong() * FRAME_MS to confidence
    }

    private fun center(values: DoubleArray) {
        val mean = values.average()
        for (i in values.indices) values[i] -= mean
    }

    private fun standardized(values: DoubleArray): DoubleArray {
        val mean = values.average()
        val deviation = sqrt(values.sumOf { (it - mean) * (it - mean) } / values.size).takeIf { it > 0 } ?: 1.0
        return DoubleArray(values.size) { (values[it] - mean) / deviation }
    }

    /** result[k] = sum of wide[k + i] * narrow[i], for every k where narrow fits in wide, through an FFT */
    private fun correlate(wide: DoubleArray, narrow: DoubleArray): DoubleArray {
        var size = 1
        while (size < wide.size) size = size shl 1
        val aRe = wide.copyOf(size)
        val aIm = DoubleArray(size)
        val bRe = narrow.copyOf(size)
        val bIm = DoubleArray(size)
        fft(aRe, aIm, false)
        fft(bRe, bIm, false)
        for (i in 0 until size) {
            // a times the conjugate of b
            val re = aRe[i] * bRe[i] + aIm[i] * bIm[i]
            val im = aIm[i] * bRe[i] - aRe[i] * bIm[i]
            aRe[i] = re
            aIm[i] = im
        }
        fft(aRe, aIm, true)
        return DoubleArray(wide.size - narrow.size + 1) { aRe[it] / size }
    }

    private fun fft(re: DoubleArray, im: DoubleArray, inverse: Boolean) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                re[i] = re[j].also { re[j] = re[i] }
                im[i] = im[j].also { im[j] = im[i] }
            }
        }
        var length = 2
        while (length <= n) {
            val angle = 2 * PI / length * if (inverse) 1 else -1
            val wRe = cos(angle)
            val wIm = sin(angle)
            for (i in 0 until n step length) {
                var curRe = 1.0
                var curIm = 0.0
                for (k in 0 until length / 2) {
                    val uRe = re[i + k]
                    val uIm = im[i + k]
                    val vRe = re[i + k + length / 2] * curRe - im[i + k + length / 2] * curIm
                    val vIm = re[i + k + length / 2] * curIm + im[i + k + length / 2] * curRe
                    re[i + k] = uRe + vRe
                    im[i + k] = uIm + vIm
                    re[i + k + length / 2] = uRe - vRe
                    im[i + k + length / 2] = uIm - vIm
                    val next = curRe * wRe - curIm * wIm
                    curIm = curRe * wIm + curIm * wRe
                    curRe = next
                }
            }
            length = length shl 1
        }
    }

    /** The delay where a clip lines up, null unless it stands out and the clip's two halves find it on their own */
    private fun checked(clip: Clip, cues: List<LongRange>, scale: Double): Pair<Long, Double>? {
        val found = align(clip, cues, scale)
        // Silero stands out far more than loudness does when it is right
        if (found.second < if (SileroVad.available) 5.0 else 4.0) return null
        val half = clip.speech.size / 2
        val halves = listOf(
            Clip(clip.startMs, clip.speech.copyOfRange(0, half)),
            Clip(clip.startMs + half * FRAME_MS.toLong(), clip.speech.copyOfRange(half, clip.speech.size)),
        )
        return found.takeIf { halves.all { abs(align(it, cues, scale).first - found.first) <= 300 } }
    }

    /** One delay when the clips agree on it, else a frame rate that makes them agree, else a delay that varies */
    private fun bestTiming(clips: List<Clip>, cues: List<LongRange>): SubtitleTiming? {
        fun measure(scale: Double) = clips.mapNotNull { clip -> checked(clip, cues, scale)?.let { clip to it } }
        fun median(values: List<Long>) = values.sorted()[values.size / 2]
        fun agree(found: List<Pair<Clip, Pair<Long, Double>>>): Boolean {
            val middle = median(found.map { it.second.first })
            return found.all { abs(it.second.first - middle) <= 300 }
        }
        val same = measure(1.0)
        AppLog.log("Subtitles: clips say ${same.joinToString { "${it.second.first}ms at ${it.first.startMs / 1000}s (${"%.1f".format(it.second.second)})" }}")
        if (same.isEmpty()) return null
        if (same.size >= 2 && agree(same)) return SubtitleTiming(median(same.map { it.second.first }))
        scales.drop(1).firstNotNullOfOrNull { scale ->
            measure(scale).takeIf { it.size >= 3 && agree(it) }?.let { SubtitleTiming(median(it.map { m -> m.second.first }), scale) }
        }?.let {
            AppLog.log("Subtitles: made for another frame rate, speed ${"%.4f".format(it.scale)}")
            return it
        }
        AppLog.log("Subtitles: the delay changes along the video, following it")
        return SubtitleTiming(median(same.map { it.second.first }), varies = true)
    }

    /** The delay just ahead of [positionMs], for subtitles whose delay changes along the video */
    suspend fun delayAt(url: String, subtitle: File, positionMs: Long): Long? {
        val cues = cues(subtitle)
        val wav = File(AppDirs.cacheDir, "subtitle-follow.wav")
        try {
            val decoded = withTimeoutOrNull(120_000) { extractAudio(url, wav, positionMs, positionMs + CLIP_MS) } ?: false
            if (!decoded) return null
            return withContext(Dispatchers.Default) {
                val speech = speechOf(readWav(wav)) ?: return@withContext null
                checked(Clip(positionMs, speech), cues, 1.0)?.first.also { AppLog.log("Subtitles: ${it ?: "no"} delay at ${positionMs / 1000}s") }
            }
        } finally {
            wav.delete()
        }
    }
}

/** Silero VAD, a small speech detection model run with ONNX Runtime. Not available where ONNX Runtime has no library (Intel Macs) */
object SileroVad {
    private const val CHUNK = 512
    private const val CONTEXT = 64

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

    /** How likely someone speaks in each frame of [frameMs], null when Silero cannot run */
    fun frames(samples: ShortArray, rate: Int, frameMs: Int): FloatArray? {
        val session = session ?: return null
        val env = OrtEnvironment.getEnvironment()
        return try {
            val chunks = samples.size / CHUNK
            val probabilities = FloatArray(chunks)
            val state = FloatArray(2 * 128)
            val input = FloatArray(CONTEXT + CHUNK)
            OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(rate.toLong())), longArrayOf()).use { sr ->
                for (c in 0 until chunks) {
                    // The model looks at the end of the previous chunk too
                    System.arraycopy(input, CHUNK, input, 0, CONTEXT)
                    for (i in 0 until CHUNK) input[CONTEXT + i] = samples[c * CHUNK + i] / 32768f
                    OnnxTensor.createTensor(env, FloatBuffer.wrap(input), longArrayOf(1, (CONTEXT + CHUNK).toLong())).use { audio ->
                        OnnxTensor.createTensor(env, FloatBuffer.wrap(state), longArrayOf(2, 1, 128)).use { stateIn ->
                            session.run(mapOf("input" to audio, "state" to stateIn, "sr" to sr)).use { result ->
                                probabilities[c] = (result[0] as OnnxTensor).floatBuffer.get(0)
                                (result[1] as OnnxTensor).floatBuffer.get(state)
                            }
                        }
                    }
                }
            }
            // One value per frame, from the chunk the frame falls in
            val frame = rate * frameMs / 1000
            FloatArray(samples.size / frame) { probabilities[minOf(chunks - 1, it * frame / CHUNK)] }
        } catch (t: Throwable) {
            logError(t)
            null
        }
    }
}
