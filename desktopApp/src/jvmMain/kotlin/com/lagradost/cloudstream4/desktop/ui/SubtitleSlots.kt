package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.desktop.player.SubtitleCues
import com.lagradost.cloudstream4.desktop.player.VlcEngine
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

    abstract val delayMs: Long
    abstract fun changeDelay(ms: Long)
    /** False when [file] cannot be shown */
    abstract suspend fun show(file: File): Boolean

    fun cancel() {
        loadJob?.cancel()
        syncJob?.cancel()
    }
}

/** The one VLC draws into the picture */
class FirstSubtitle(private val engine: VlcEngine) : SubtitleSlot() {
    override val delayMs: Long get() = engine.subtitleDelayMs
    override fun changeDelay(ms: Long) = engine.changeSubtitleDelay(ms)
    override suspend fun show(file: File): Boolean = engine.addSubtitleFile(file)
}

/** The one the app draws itself, VLC 3 shows one at a time. Only files, VLC keeps the text of the video's own to itself. */
class SecondSubtitle : SubtitleSlot() {
    override var delayMs by mutableStateOf(0L)
        private set
    var cues by mutableStateOf<SubtitleCues?>(null)
        private set
    /** Picked for this video already, by the user or automatically, also when it was to have none */
    var isChosen = false

    override fun changeDelay(ms: Long) {
        delayMs = ms
    }

    override suspend fun show(file: File): Boolean {
        val read = withContext(Dispatchers.IO) {
            runCatching { SubtitleCues.read(file) }.onFailure { logError(it) }.getOrNull()
        }?.takeIf { it.size > 0 } ?: return false
        cues = read
        return true
    }

    fun turnOff() {
        cancel()
        active = null
        file = null
        cues = null
        delayMs = 0
    }
}
