package com.lagradost.cloudstream4.desktop.player

import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.AppDirs
import com.lagradost.cloudstream4.desktop.data.AppLog
import com.lagradost.cloudstream4.desktop.data.I18n
import com.lagradost.cloudstream4.desktop.data.SUBTITLES_OFF
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import uk.co.caprica.vlcj.player.base.MediaPlayer
import uk.co.caprica.vlcj.player.base.MediaPlayerEventAdapter
import java.io.File
import java.io.RandomAccessFile
import java.util.Locale
import kotlin.math.PI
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

/** Lines up a subtitle file with the speech of the video, like ffsubsync: the moments people speak are matched to the cues */
object SubtitleSync {
    private const val RATE = 16_000
    private const val FRAME_MS = 10
    private const val SAMPLE_MS = 300_000L
    private const val MAX_SHIFT_MS = 60_000

    private val cueTime = Regex("""((?:\d{1,3}:)?\d{1,2}:\d{2}[.,]\d{1,3})\s*-->\s*((?:\d{1,3}:)?\d{1,2}:\d{2}[.,]\d{1,3})""")
    private val assDialogue = Regex("""^Dialogue:\s*[^,]*,(\d+:\d{2}:\d{2}[.,]\d{1,3}),(\d+:\d{2}:\d{2}[.,]\d{1,3}),""", RegexOption.IGNORE_CASE)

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

    /**
     * The delay to give [subtitle] so it follows the speech of [url], null when it cannot tell.
     * A few minutes of audio are taken with a second, silent VLC player; it decodes faster than playback.
     */
    suspend fun delayFor(url: String, subtitle: File, positionMs: Long, lengthMs: Long): Long? {
        val cues = cues(subtitle)
        AppLog.log("Subtitles: syncing ${cues.size} lines")
        if (cues.size < 10) return null
        // Where the user is, unless no lines are said there yet
        var start = max(0, positionMs - 30_000)
        if (cues.count { it.first in start..start + SAMPLE_MS } < 15) start = max(0, cues.first().first - 30_000)
        val end = if (lengthMs > 0) minOf(start + SAMPLE_MS, lengthMs) else start + SAMPLE_MS
        if (end - start < 60_000) return null
        val wav = File(AppDirs.cacheDir, "subtitle-sync.wav")
        try {
            val decoded = withTimeoutOrNull(150_000) { extractAudio(url, wav, start, end) } ?: false
            if (!decoded || !wav.isFile) return null
            return withContext(Dispatchers.Default) {
                val speech = speech(readWav(wav))
                if (speech.size < 6_000) return@withContext null
                // Both halves of the clip must agree, one peak alone can be music or noise lining up by chance
                val whole = bestDelay(speech, cues, start) ?: return@withContext null
                val half = speech.size / 2
                val first = bestDelay(speech.copyOfRange(0, half), cues, start)
                val second = bestDelay(speech.copyOfRange(half, speech.size), cues, start + half * FRAME_MS.toLong())
                AppLog.log("Subtitles: sync halves say $first and $second ms")
                // Under a second is within what the speech detection gets wrong, subtitles that close are left alone
                whole.takeIf {
                    first != null && second != null && kotlin.math.abs(first - whole) <= 500 && kotlin.math.abs(second - whole) <= 500 &&
                        kotlin.math.abs(whole) >= 1_200
                } ?: 0L
            }
        } finally {
            wav.delete()
        }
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
            return out.length() > RATE * 2 * 60L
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

    /**
     * How likely someone speaks in each 10 ms frame, centred on zero.
     * Energy in the voice band, low rumble and music bass taken out first, compared with the quiet and loud parts of the clip.
     */
    private fun speech(samples: ShortArray): FloatArray {
        val frame = RATE * FRAME_MS / 1000
        val frames = samples.size / frame
        val energy = FloatArray(frames)
        // The voice band, 300 Hz to 3 kHz: two band-pass biquads one after the other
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
        if (loud - quiet < 0.5f) return FloatArray(0)
        val score = FloatArray(frames) { ((energy[it] - quiet) / (loud - quiet)).coerceIn(0f, 1f) }
        val mean = score.average().toFloat()
        for (i in score.indices) score[i] -= mean
        return score
    }

    /** Tries every delay up to a minute either way and keeps the one where cues fall on speech the most */
    private fun bestDelay(speech: FloatArray, cues: List<LongRange>, startMs: Long): Long? {
        val frames = speech.size
        val shift = MAX_SHIFT_MS / FRAME_MS
        // Cue coverage around the clip, wide enough for every delay tried
        val span = frames + 2 * shift
        val shown = FloatArray(span)
        val firstMs = startMs - MAX_SHIFT_MS
        for (cue in cues) {
            val from = ((cue.first - firstMs) / FRAME_MS).toInt().coerceIn(0, span)
            val to = ((cue.last - firstMs) / FRAME_MS).toInt().coerceIn(0, span)
            for (i in from until to) shown[i] = 1f
        }
        if (shown.count { it > 0 } < 300) return null
        val scores = FloatArray(2 * shift + 1)
        // A delay d shows the cue that starts at t at t + d, so frame i of the clip shows coverage at i - d
        for (k in scores.indices) {
            val d = k - shift
            var sum = 0f
            val base = shift - d
            for (i in 0 until frames) sum += speech[i] * shown[base + i]
            scores[k] = sum
        }
        val best = scores.indices.maxBy { scores[it] }
        val mean = scores.average()
        val deviation = sqrt(scores.sumOf { (it - mean) * (it - mean) } / scores.size)
        val confidence = if (deviation > 0) (scores[best] - mean) / deviation else 0.0
        val delay = (best - shift).toLong() * FRAME_MS
        AppLog.log("Subtitles: sync found ${delay}ms, confidence ${"%.1f".format(confidence)}")
        // A peak that barely stands out is a guess, the subtitle is left as it is
        return if (confidence >= 3.5) delay else null
    }
}
