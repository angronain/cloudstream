package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.LoggedTitle
import com.lagradost.cloudstream4.desktop.data.ProfileData
import com.lagradost.cloudstream4.desktop.data.WatchLog
import com.lagradost.cloudstream4.desktop.data.WatchSession
import com.lagradost.cloudstream4.desktop.player.VlcEngine
import kotlinx.coroutines.delay
import java.time.LocalDate

/** Counted this long before it is saved */
private const val SAVE_SECONDS = 30

/**
 * Counts what is watched of [playable] for the statistics of [library], here or on a TV. [counts] says if what plays is
 * the video itself, and not what a host shows in its place.
 */
@Composable
internal fun CountWatching(library: ProfileData, route: Route.Player, playable: Playable, engine: VlcEngine, counts: () -> Boolean) {
    val currentCounts by rememberUpdatedState(counts)
    LaunchedEffect(library, engine, playable.data) {
        val movie = route.media.type.isMovie() ?: (route.playlist.size == 1 && playable.episode == null)
        val session = WatchSession(
            LoggedTitle.of(route.media, movie), WatchLog.episodeKey(playable.data, playable.season, playable.episode, movie),
            isLive = route.media.type == TvType.Live,
        )
        fun save() {
            if (session.isEmpty) return
            // Statistics never get in the way of what is playing
            runCatching { library.updateWatchLog { session.save(it, AppData.deviceId, System.currentTimeMillis()) } }.onFailure { logError(it) }
        }
        try {
            var seconds = 0
            while (true) {
                delay(1000)
                if (currentCounts()) session.tick(System.nanoTime() / 1_000_000, LocalDate.now(), engine.timeMs, engine.lengthMs, engine.isPlaying, engine.rate)
                if (++seconds >= SAVE_SECONDS || session.hasFinished || !engine.isPlaying) {
                    seconds = 0
                    save()
                }
            }
        } finally {
            save()
        }
    }
}
