package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.ui.awt.ComposeWindow
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.LiveStreamLoadResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.TorrentLoadResponse
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.ContentLimit
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.data.Profiles
import com.lagradost.cloudstream4.desktop.data.WatchProgress
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.player.ActivePlayer
import com.lagradost.cloudstream4.desktop.sync.PhoneRequest
import com.lagradost.cloudstream4.sync.RemotePlay
import com.lagradost.cloudstream4.sync.SyncRecord

/** Opens what someone pressed on a phone, and says whose phone it was */
suspend fun openFromPhone(request: PhoneRequest, navigator: Navigator, window: ComposeWindow?, notify: (String) -> Unit) {
    bringToFront(window)
    notify(tr("{0} opens {1}", request.phone.name, request.media.name))
    val profile = Profiles.active.value.id
    if (APIHolder.getApiFromNameNull(request.media.apiName) == null) return navigator.searchFor(request.media.name)
    val response = loadPage(request.media)
    val media = response?.let { request.media.copy(name = it.name, type = it.type, posterUrl = it.posterUrl ?: request.media.posterUrl).withDetails(it) } ?: request.media
    // What the page says can be something else than what the phone said
    val allowed = ContentLimit.allows(media, request.phone.profileId)
    // Someone else sat down meanwhile
    if (Profiles.active.value.id != profile || !Profiles.chosen.value) return
    if (!allowed) return notify(tr("{0} is not for the profile of this phone", media.name))
    val page = Route.Result(media)
    val route = response?.let { episodeRoute(it, media, request.play) }
    val playable = route?.let { it.playlist[it.index] }
    val play = request.play
    val position = play.positionMs?.takeIf { it > 0 }
    if (playable != null && ActivePlayer.now?.data == playable.data) {
        // It is open already, only at another place
        ActivePlayer.steer {
            position?.let(::seekTo)
            setPaused(false)
        }
        return
    }
    val duration = play.durationMs?.takeIf { it > 0 }
    if (playable != null && position != null && duration != null) AppData.library.saveProgress(
        WatchProgress(
            media, if (route.playlist.size > 1 || playable.episode != null) playable.title else null, playable.data, playable.season, playable.episode,
            position.coerceAtMost(duration), duration,
        )
    )
    // The page is behind the player, for when it is closed
    if (navigator.current is Route.Player) navigator.replace(page) else if (navigator.current != page) navigator.push(page)
    if (route != null) navigator.push(route)
}

/** The player for the episode or movie that [play] names, null if the page of the computer's extension does not have it */
internal fun episodeRoute(response: LoadResponse, media: MediaEntry, play: RemotePlay): Route.Player? {
    val hash = play.hash ?: return null
    val movie = when (response) {
        is MovieLoadResponse -> response.dataUrl
        is LiveStreamLoadResponse -> response.dataUrl
        is TorrentLoadResponse -> response.torrent ?: response.magnet
        else -> null
    }
    // There is only one it can be, whatever a newer or older extension on the phone calls it
    if (movie != null) return Route.Player(media, listOf(Playable(movie, media.name, posterUrl = media.posterUrl)), 0)
    val seasons = response.allSeasons() ?: return null
    fun find(matches: (Episode) -> Boolean) =
        seasons.firstNotNullOfOrNull { episodes -> episodes.indexOfFirst(matches).takeIf { it >= 0 }?.let { episodes to it } }
    val (episodes, index) = find { SyncRecord.dataHash(it.data) == hash }
        // The number alone could be of another season
        ?: play.episode?.let { number -> find { it.episode == number && (it.season ?: 1) == (play.season ?: 1) } }
        ?: return null
    return Route.Player(media, response.playlist(episodes), index)
}
