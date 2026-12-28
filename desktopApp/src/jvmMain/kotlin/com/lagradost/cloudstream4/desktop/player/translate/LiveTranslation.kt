package com.lagradost.cloudstream4.desktop.player.translate

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.desktop.cast.WebVtt
import com.lagradost.cloudstream4.desktop.data.AppDirs
import com.lagradost.cloudstream4.desktop.data.AppLog
import com.lagradost.cloudstream4.desktop.player.SubtitleCue
import com.lagradost.cloudstream4.desktop.player.SubtitleCues
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** A subtitle that is translated while it is shown. The app draws it, VLC reads a file only once. */
internal class LiveTranslation(
    /** The subtitle it is made from */
    val source: SubtitleFile,
    /** The language it is translated to, as in the settings */
    val language: String,
    private val target: TargetLanguage,
    original: SubtitleCues,
    private val engine: SharedEngine = SharedEngine.ofApp,
    private val cache: TranslationCache = TranslationCache.ofApp,
) {
    enum class State { Working, Done, Stopped }

    var state by mutableStateOf(State.Working)
        private set
    /** Between 0 and 1 */
    var progress by mutableStateOf(0f)
        private set
    /** What to show now, with the original where there is no translation yet */
    var cues by mutableStateOf(original)
        private set
    /** Leaves lines out until they are translated, for when the original is on the screen as well */
    var hidesPending = false
        set(value) {
            if (field == value) return
            field = value
            show()
        }

    private val sentences = Sentences.of(original.cues)
    private val translated = TranslatedCues(sentences, target)
    private val before = original.cues
    private var times: List<SubtitleCue> = before
    private var count = 0

    @Synchronized
    private fun show() {
        cues = SubtitleCues(translated.at(times, hidesPending))
    }

    /** The same subtitle at other times, for another frame rate. False when it is not the same. */
    fun move(moved: SubtitleCues): Boolean {
        if (moved.cues.size != times.size) return false
        synchronized(this) { times = moved.cues }
        show()
        return true
    }

    /** Where [ms] of the subtitle as it is shown is in the file it was read from */
    private fun inFile(ms: Long): Long {
        val shown = times
        if (shown === before) return ms
        val next = shown.indexOfFirst { it.endMs > ms }
        return if (next < 0) before.last().endMs else before[next].startMs + (ms - shown[next].startMs)
    }

    /**
     * Ends when everything is translated. [positionMs] is where the video is, in the times of the subtitle that is
     * shown. What was translated before shows at once, the rest starts after [beforeWork].
     */
    suspend fun run(positionMs: () -> Long, beforeWork: suspend () -> Unit = {}) = withContext(Dispatchers.Default) {
        try {
            val all = sentences.all
            AppLog.log("Translation: ${all.size} sentences in ${sentences.cues.size} lines to ${target.code}")
            val done = engine.use { engine ->
                SubtitleTranslator(all, target, engine, cache, { inFile(positionMs()) }, beforeWork = beforeWork) { answers ->
                    synchronized(this@LiveTranslation) { answers.forEach { (i, answer) -> translated.put(all[i], answer) } }
                    count += answers.size
                    progress = count.toFloat() / all.size
                    show()
                }.run()
            }
            state = if (done != null) State.Done else State.Stopped
        } catch (e: CancellationException) {
            state = State.Stopped
            throw e
        } catch (e: Exception) {
            if (e !is TranslationEngineException) logError(e)
            AppLog.log("Translation: ended, ${e.message}")
            state = State.Stopped
        }
    }

    /** A file of what is translated so far, for a TV */
    suspend fun file(): File = withContext(Dispatchers.IO) {
        val dir = File(AppDirs.cacheDir, "subtitles").apply { mkdirs() }
        File(dir, "translated-${target.code}-${Integer.toHexString(source.url.hashCode())}.vtt").apply { writeText(WebVtt.write(cues.cues)) }
    }
}
