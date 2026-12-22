package com.lagradost.cloudstream3.ui.player

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import androidx.annotation.MainThread
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.subtitles.ClipRecorder
import com.lagradost.cloudstream4.subtitles.SpeechClip
import com.lagradost.cloudstream4.subtitles.SubtitleAlignment
import com.lagradost.cloudstream4.subtitles.SubtitleFollower
import com.lagradost.cloudstream4.subtitles.SubtitleTiming
import java.util.concurrent.CancellationException
import kotlin.concurrent.thread

/**
 * Lines up external subtitles with the speech of the video while it plays. The audio on its way to the speakers is
 * listened to for a bit over a minute, measured in the background, and listened to again a while later, as the delay
 * can change along the video. Stops for the video once the user sets the delay.
 */
@MainThread
class AutoSubtitleSync(private val host: Host) {
    interface Host {
        /** The cues of the subtitle shown, with the times they have in its file */
        fun cues(): List<SubtitleCue>
        var timing: SubtitleTiming

        /** False for live streams, whose time does not start at the start of the video */
        fun canSync(): Boolean

        /** Called the first time a subtitle is moved */
        fun onSynced(timing: SubtitleTiming)
    }

    private val handler = Handler(Looper.getMainLooper())
    private var context: Context? = null
    @Volatile
    private var tap: SubtitleAudioTap? = null

    /** The user set the delay of this video */
    private var byHand = false

    @Volatile
    private var subtitleId: String? = null
    @Volatile
    private var listening = false
    @Volatile
    private var follower: SubtitleFollower? = null

    /** Whether the timing of the current subtitle comes from here */
    private var applied = false

    private val startTap = Runnable { if (listening) tap?.start() }

    /** Another video, nothing found out about the last one counts. To be called without a player */
    fun newVideo() {
        releaseTap()
        byHand = false
        subtitleId = null
        applied = false
        host.timing = SubtitleTiming(0)
    }

    /** What listens to the audio of a new player, null to leave its audio alone */
    fun newTap(context: Context, enabled: Boolean): SubtitleAudioTap? {
        releaseTap()
        if (!enabled || byHand) return null
        this.context = context.applicationContext
        var created: SubtitleAudioTap? = null
        created = SubtitleAudioTap { clip -> handler.post { created?.let { onClip(it, clip) } } }
        tap = created
        return created
    }

    /** The player is gone */
    fun releaseTap() {
        stopListening()
        tap = null
        // The same subtitle can need another delay with another source
        follower = null
    }

    fun setByHand() {
        byHand = true
        applied = false
        stopListening()
    }

    /** The subtitle [id] is shown now, null for none. Only [external] ones, not from the video itself, are synced */
    fun onSubtitle(id: String?, external: Boolean) {
        if (id == null) return stopListening()
        if (id != subtitleId) {
            stopListening()
            follower = null
            if (applied) {
                applied = false
                host.timing = SubtitleTiming(0)
            }
            subtitleId = id
        }
        if (!external || byHand || tap == null) return stopListening()
        if (listening) return
        listening = true
        startTap.run()
    }

    private fun stopListening() {
        listening = false
        handler.removeCallbacks(startTap)
        tap?.stop()
    }

    private fun listenAgain(waitMs: Long) {
        handler.removeCallbacks(startTap)
        handler.postDelayed(startTap, waitMs)
    }

    private fun onClip(from: SubtitleAudioTap, clip: ClipRecorder) {
        if (from !== tap || !listening) return
        val context = context ?: return
        if (!host.canSync()) return stopListening()
        val cues = try {
            host.cues().mapNotNull { cue ->
                (cue.startTimeMs..cue.endTimeMs).takeIf { cue.durationMs in 1..MAX_CUE_MS }
            }
        } catch (_: Exception) {
            // The list changes while a subtitle is parsed on its own thread
            emptyList()
        }
        if (cues.size < SubtitleAlignment.MIN_CUES) return listenAgain(60_000)
        val follower = follower?.takeIf { it.lines == cues.size } ?: SubtitleFollower(cues, host.timing).also { follower = it }
        val id = subtitleId
        fun isStale() = from !== tap || !listening || id != subtitleId || follower !== this.follower

        // The clip is not written to until listening starts again
        thread(name = "SubtitleSync", isDaemon = true) {
            var found: SubtitleTiming? = null
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                val speech = SpeechDetector.detect(context, clip.samples) { isStale() }
                if (speech != null) found = follower.next(SpeechClip(clip.startMs, speech.frames), speech.minConfidence)
                Log.i(TAG, "Listened to ${clip.startMs / 1000}s, moved to $found")
            } catch (_: CancellationException) {
                return@thread
            } catch (t: Throwable) {
                logError(t)
            }
            handler.post {
                if (isStale()) return@post
                found?.let {
                    host.timing = it
                    if (!applied) host.onSynced(it)
                    applied = true
                }
                listenAgain(follower.waitMs)
            }
        }
    }

    private companion object {
        const val TAG = "AutoSubtitleSync"

        /** Longer ones are watermarks and the like */
        const val MAX_CUE_MS = 20_000L
    }
}
