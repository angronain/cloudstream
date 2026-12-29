package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream4.desktop.player.SubtitleSync
import com.lagradost.cloudstream4.desktop.player.VlcEngine
import com.lagradost.cloudstream4.desktop.together.EnginePlayer
import com.lagradost.cloudstream4.desktop.together.Together
import com.lagradost.cloudstream4.desktop.together.roomTitleOf
import com.lagradost.cloudstream4.together.HostRoom
import com.lagradost.cloudstream4.together.MoveKind
import com.lagradost.cloudstream4.together.RoomTitle
import com.lagradost.cloudstream4.together.ShiftFinder
import com.lagradost.cloudstream4.together.Steering
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.File

/** What the player screen has to know of the room it plays in. Without a room all of it is as if this was not there. */
internal class PlayerTogether {
    internal var steering: Steering? by mutableStateOf(null)
    /** The room's title is open here */
    var isFollowing by mutableStateOf(false)
        internal set
    /** Something was opened here in this room already, so what comes next is somebody's choice */
    internal var hasOpened = false

    /** Where a video opens, null for where this person was */
    fun startMs(): Long? = if (isFollowing) Together.session?.room?.goal()?.let { it.positionMs - it.startsInMs }?.coerceAtLeast(0) else null

    /** One version ends a little after another, the next episode waits for the last one */
    suspend fun awaitAllFinished() {
        snapshotFlow { !isFollowing || Together.view?.allFinished != false }.first { it }
    }
}

/** Which episode of a playlist the room watches, null for none of them */
internal fun placeOf(title: RoomTitle, playlist: List<RoomTitle>): Int? = playlist.indexOfFirst { it.isSameEpisode(title) }.takeIf { it >= 0 }

/**
 * Ties the player to the room, if there is one: the room moves [engine], and what is done with the engine is for all.
 * An episode that is opened here is opened by everybody, and one that they open is opened here with [openIndex].
 */
@Composable
internal fun rememberPlayerTogether(
    engine: VlcEngine,
    route: Route.Player,
    /** The video that is open is the right one, and not still the last episode or a placeholder */
    isOpen: () -> Boolean,
    /** No source plays */
    isStuck: () -> Boolean,
    /** Kept from playing by something only this person can solve */
    isHeld: () -> Boolean,
    /** Where this person was in it */
    resumeMs: () -> Long,
    /** The subtitle that is shown and its delay, they tell how two versions of a film differ */
    subtitle: () -> Pair<File, Long>?,
    openIndex: (Int) -> Unit,
): PlayerTogether {
    val together = remember { PlayerTogether() }
    val session = Together.session
    val open by rememberUpdatedState(isOpen)
    val stuck by rememberUpdatedState(isStuck)
    val held by rememberUpdatedState(isHeld)
    val currentOpenIndex by rememberUpdatedState(openIndex)
    val playlist = remember(route.media, route.playlist) { route.playlist.map { roomTitleOf(route.media, it) } }
    val own = playlist[route.index]
    val canFollow = session != null && route.media.type != TvType.Live

    DisposableEffect(session, engine, canFollow) {
        if (session == null || !canFollow) return@DisposableEffect onDispose { }
        val player = EnginePlayer(engine, { open() }, { stuck() }, { held() })
        val steering = Steering(session.room, player)
        together.steering = steering
        engine.onSteer = { play, seekMs ->
            // A VPN that is off holds only this player, the others see it as one that has to load
            if (player.isSteering || held()) false else steering.asked(play, seekMs)
        }
        onDispose {
            engine.onSteer = null
            together.steering = null
            together.isFollowing = false
            together.hasOpened = false
            steering.release()
            player.release()
        }
    }
    val steering = together.steering
    LaunchedEffect(together.isFollowing, route.media) {
        Together.ownSource = if (together.isFollowing) Together.sourceOf(route.media) else null
        // Found, so the others need not think about it anymore
        if (together.isFollowing) session?.room?.let { if (it.asksSource) it.asksSource = false }
    }
    DisposableEffect(Unit) { onDispose { Together.ownSource = null } }
    LaunchedEffect(steering, own) { steering?.title = own }
    LaunchedEffect(steering) {
        steering ?: return@LaunchedEffect
        while (true) {
            val follows = steering.isFollowing
            // Everybody watches at the same speed, the person's own comes back after it
            if (follows && !together.isFollowing) engine.playAt(1f)
            else if (!follows && together.isFollowing) engine.playAt(null)
            together.isFollowing = follows
            steering.tick()
            delay(100)
        }
    }

    // What the room watches has changed, or this player just opened. It goes there if it has it.
    val view = Together.view
    val theirs = view?.title
    LaunchedEffect(steering, theirs) {
        if (steering == null || theirs == null) return@LaunchedEffect
        placeOf(theirs, playlist)?.takeIf { it != route.index && (together.hasOpened || !view.isHost) }?.let(currentOpenIndex)
    }
    // Something else was opened here: the host always chooses for all, the others with the next episode of what they watch together
    LaunchedEffect(steering, own, view != null) {
        val room = session?.room ?: return@LaunchedEffect
        if (steering == null || view == null) return@LaunchedEffect
        val current = room.state?.title
        val isNext = together.hasOpened && current?.isSameTitle(own) == true
        if (current?.isSameEpisode(own) != true && (room.isHost || current == null || isNext)) {
            val at = resumeMs()
            room.move(MoveKind.Open, at, own)
            // A room that is opened from a video that stands does not start it
            if (!together.hasOpened && open() && !held() && !engine.isPlaying && !engine.isBuffering && !engine.hasFinished) room.move(MoveKind.Pause, at)
        }
        together.hasOpened = true
    }

    // The times at which something is said, compared once with the host's
    val cues by rememberUpdatedState(subtitle)
    LaunchedEffect(steering, own) {
        val room = session?.room ?: return@LaunchedEffect
        if (steering == null) return@LaunchedEffect
        Together.suggestedShiftMs = null
        // The host's file is read again only when another one is shown or it was moved
        var read: Pair<File, Long>? = null
        while (true) {
            delay(3_000)
            val shown = cues()?.takeIf { together.isFollowing } ?: continue
            if (room is HostRoom && shown == read) continue
            read = shown
            val (file, delayMs) = shown
            val marks = withContext(Dispatchers.IO) { SubtitleSync.cues(file).map { ((it.first + delayMs) / 100).toInt().coerceAtLeast(0) }.sorted() }
            if (room is HostRoom) {
                room.marks = marks
                continue
            }
            if (marks.isEmpty()) continue
            room.wantMarks()
            val hosts = room.state?.marks ?: continue
            Together.suggestedShiftMs = withContext(Dispatchers.Default) { ShiftFinder.find(marks, hosts) }
            delay(20_000)
        }
    }
    return together
}
