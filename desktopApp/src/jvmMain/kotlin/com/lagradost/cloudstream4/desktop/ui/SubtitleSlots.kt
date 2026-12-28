package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.desktop.player.SubtitleCues
import com.lagradost.cloudstream4.desktop.player.VlcEngine
import com.lagradost.cloudstream4.desktop.player.translate.LiveTranslation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import java.io.File

/** One of the two subtitles shown over a video. Loading and syncing are the same for both, showing them is not. */
abstract class SubtitleSlot {
    /** What the user or the app picked, null when it is off or one of the video's own */
    var active by mutableStateOf<SubtitleFile?>(null)
    /** The file of the subtitle shown, what syncing lines up */
    var file by mutableStateOf<File?>(null)
    var syncing by mutableStateOf(false)
    /** A copy at another speed is shown in place of the subtitle file */
    var retimed = false
    var loadJob: Job? = null
    var syncJob: Job? = null
    /** Shown in place of a real subtitle, [file] is then what it is made from. The app draws it in both slots. */
    internal var translation by mutableStateOf<LiveTranslation?>(null)
    var translateJob: Job? = null

    abstract val delayMs: Long
    abstract fun changeDelay(ms: Long)
    /** False when [file] cannot be shown */
    abstract suspend fun show(file: File): Boolean

    fun cancel() {
        loadJob?.cancel()
        syncJob?.cancel()
        translateJob?.cancel()
    }
}

/** The one at the bottom. The app draws it if it can, else VLC draws it into the picture. */
class FirstSubtitle(private val engine: VlcEngine) : SubtitleSlot() {
    override val delayMs: Long get() = engine.subtitleDelayMs
    override fun changeDelay(ms: Long) = engine.changeSubtitleDelay(ms)
    override suspend fun show(file: File): Boolean {
        val translated = translation ?: return engine.addSubtitleFile(file)
        val moved = readCues(file)?.let(translated::move) ?: false
        // The TV has a file of it
        return moved && (engine.subtitleFile == null || engine.addSubtitleFile(translated.file()))
    }
}

internal suspend fun readCues(file: File): SubtitleCues? = withContext(Dispatchers.IO) {
    runCatching { SubtitleCues.read(file) }.onFailure { logError(it) }.getOrNull()
}?.takeIf { it.size > 0 }

/** The one the app draws itself, VLC 3 shows one at a time. Only files, VLC keeps the text of the video's own to itself. */
class SecondSubtitle : SubtitleSlot() {
    override var delayMs by mutableStateOf(0L)
        private set
    var cues by mutableStateOf<SubtitleCues?>(null)
        private set
    /** What to draw, translated or not */
    val shown: SubtitleCues? get() = translation?.cues ?: cues
    /** Picked for this video already, by the user or automatically, also when it was to have none */
    var isChosen = false

    override fun changeDelay(ms: Long) {
        delayMs = ms
    }

    override suspend fun show(file: File): Boolean {
        val read = readCues(file) ?: return false
        translation?.let { return it.move(read) }
        cues = read
        return true
    }

    fun turnOff() {
        cancel()
        active = null
        translation = null
        file = null
        cues = null
        delayMs = 0
    }
}
