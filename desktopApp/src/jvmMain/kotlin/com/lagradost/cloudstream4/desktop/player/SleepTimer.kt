package com.lagradost.cloudstream4.desktop.player

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

sealed interface SleepMode {
    data object Off : SleepMode
    data class At(val endsAt: Long, val minutes: Int) : SleepMode
    data object EndOfEpisode : SleepMode
}

/** What the timer needs from the player */
interface SleepPlayer {
    val isPlaying: Boolean
    /** Between two episodes or still buffering, it plays by itself in a moment */
    val isStarting: Boolean
    val volume: Int

    /** How loud it plays, as a fraction of [volume], which stays as it is */
    fun fadeTo(fraction: Float)
    fun pause()
    fun saveProgress()
}

/**
 * Pauses the video after a while or at the end of the episode, for falling asleep to a show.
 * It counts on across episodes and when the video moves to picture-in-picture.
 */
class SleepTimer(
    private val now: () -> Long = System::currentTimeMillis,
    private val wait: suspend (Long) -> Unit = { delay(it) },
) {
    private val _mode = MutableStateFlow<SleepMode>(SleepMode.Off)
    val mode: StateFlow<SleepMode> = _mode.asStateFlow()

    fun start(minutes: Int) {
        _mode.value = SleepMode.At(now() + minutes * 60_000L, minutes)
    }

    fun startEndOfEpisode() {
        _mode.value = SleepMode.EndOfEpisode
    }

    fun cancel() {
        _mode.value = SleepMode.Off
    }

    /** Null unless it runs for a number of minutes */
    val remainingMs: Long? get() = (_mode.value as? SleepMode.At)?.let { (it.endsAt - now()).coerceAtLeast(0) }

    /** Called when an episode ends, true if the next one must not start. The timer is then over. */
    fun episodeEnded(): Boolean {
        val remaining = remainingMs
        // A minute left would only play the start of the next episode
        val stops = _mode.value == SleepMode.EndOfEpisode || remaining != null && remaining <= LAST_MINUTE_MS
        if (stops) cancel()
        return stops
    }

    private var closedAt: Long? = null

    fun playerClosed() {
        closedAt = now()
    }

    /** Forgets a timer that ran out while nothing played, or the video opened now would pause right away */
    fun playerOpened() {
        val away = closedAt?.let { now() - it } ?: return
        closedAt = null
        when (_mode.value) {
            is SleepMode.At -> if (remainingMs == 0L && away > 5_000) cancel()
            SleepMode.EndOfEpisode -> if (away > 10 * 60_000L) cancel()
            SleepMode.Off -> Unit
        }
    }

    /** Runs as long as [player] is open */
    suspend fun watch(player: SleepPlayer) {
        while (true) {
            wait(CHECK_MS)
            if (remainingMs == 0L) stop(player)
        }
    }

    private suspend fun stop(player: SleepPlayer) {
        val due = _mode.value
        if (!player.isPlaying) {
            // The next episode is about to start, it is paused as soon as it does
            var waited = 0L
            while (player.isStarting && !player.isPlaying && waited < STARTING_MS && _mode.value == due) {
                wait(STEP_MS)
                waited += STEP_MS
            }
            if (_mode.value != due) return
            if (player.isPlaying) player.pause()
            cancel()
            return
        }
        val volume = player.volume
        try {
            for (step in 1..FADE_STEPS) {
                player.fadeTo(1f - step.toFloat() / FADE_STEPS)
                wait(STEP_MS)
                // Turned off, set again or over with the episode
                if (_mode.value != due) return
                // Someone changed the volume or paused, they are awake or it is done already
                if (player.volume != volume || !player.isPlaying) {
                    cancel()
                    return
                }
            }
            player.pause()
            player.saveProgress()
            cancel()
            // VLC pauses a moment after it is told to, the sound must not come back before that
            wait(PAUSE_MS)
        } finally {
            player.fadeTo(1f)
        }
    }

    companion object {
        /** The app's timer, it outlives the player so changing episodes does not reset it */
        val shared = SleepTimer()

        val CHOICES = listOf(15, 30, 45, 60, 90)

        const val FADE_STEPS = 25
        const val STEP_MS = 200L
        private const val CHECK_MS = 500L
        private const val PAUSE_MS = 600L
        private const val LAST_MINUTE_MS = 60_000L
        private const val STARTING_MS = 120_000L
    }
}
