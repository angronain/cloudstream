package com.lagradost.cloudstream4.desktop.ui

import com.lagradost.cloudstream4.desktop.data.tr
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import com.lagradost.cloudstream4.desktop.downloads.TrackForDownloads
import com.lagradost.cloudstream4.desktop.generated.resources.close
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import kotlin.math.abs
import kotlinx.coroutines.Job
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.newSubtitleFile
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.utf16CodePoint
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowState
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.HostRefusals
import com.lagradost.cloudstream4.desktop.data.SubtitleProviders
import com.lagradost.cloudstream4.desktop.data.SubtitleRanking
import com.lagradost.cloudstream4.desktop.data.TitleLookup
import com.lagradost.cloudstream4.desktop.data.AppLog
import com.lagradost.cloudstream4.desktop.data.SUBTITLES_OFF
import com.lagradost.cloudstream4.desktop.data.DiscordPresence
import com.lagradost.cloudstream4.desktop.data.Presence
import com.lagradost.cloudstream4.desktop.data.AniList
import com.lagradost.cloudstream4.desktop.data.PlayerKind
import com.lagradost.cloudstream4.desktop.data.SavedSource
import com.lagradost.cloudstream4.desktop.data.WatchProgress
import com.lagradost.cloudstream4.desktop.cast.CastController
import com.lagradost.cloudstream4.desktop.cast.CastMedia
import com.lagradost.cloudstream4.desktop.generated.resources.Res
import com.lagradost.cloudstream4.desktop.generated.resources.arrow_back
import com.lagradost.cloudstream4.desktop.generated.resources.audio
import com.lagradost.cloudstream4.desktop.generated.resources.bedtime
import com.lagradost.cloudstream4.desktop.generated.resources.forward
import com.lagradost.cloudstream4.desktop.generated.resources.fullscreen
import com.lagradost.cloudstream4.desktop.generated.resources.fullscreen_exit
import com.lagradost.cloudstream4.desktop.generated.resources.group
import com.lagradost.cloudstream4.desktop.generated.resources.pause
import com.lagradost.cloudstream4.desktop.generated.resources.pip
import com.lagradost.cloudstream4.desktop.generated.resources.play
import com.lagradost.cloudstream4.desktop.generated.resources.replay
import com.lagradost.cloudstream4.desktop.generated.resources.skip_next
import com.lagradost.cloudstream4.desktop.generated.resources.search
import com.lagradost.cloudstream4.desktop.generated.resources.sources
import com.lagradost.cloudstream4.desktop.generated.resources.speed
import com.lagradost.cloudstream4.desktop.generated.resources.subtitles
import com.lagradost.cloudstream4.desktop.generated.resources.volume_mute
import com.lagradost.cloudstream4.desktop.generated.resources.volume_up
import com.lagradost.cloudstream4.desktop.failover.OtherMatch
import com.lagradost.cloudstream4.desktop.failover.WantedTitle
import com.lagradost.cloudstream4.desktop.failover.endedEarly
import com.lagradost.cloudstream4.desktop.player.picture.rememberSharpPicture
import com.lagradost.cloudstream4.desktop.player.ActivePlayback
import com.lagradost.cloudstream4.desktop.player.AppVisibility
import com.lagradost.cloudstream4.desktop.player.ExternalPlayer
import com.lagradost.cloudstream4.desktop.player.NightMode
import com.lagradost.cloudstream4.desktop.player.LinkStatus
import com.lagradost.cloudstream4.desktop.player.ResumePlace
import com.lagradost.cloudstream4.desktop.player.SleepInhibitor
import com.lagradost.cloudstream4.desktop.player.SleepMode
import com.lagradost.cloudstream4.desktop.player.SleepPlayer
import com.lagradost.cloudstream4.desktop.player.SleepTimer
import com.lagradost.cloudstream4.desktop.player.StreamProxy
import com.lagradost.cloudstream4.desktop.player.StillWatching
import com.lagradost.cloudstream4.desktop.player.SubtitleLanguage
import com.lagradost.cloudstream4.desktop.player.SubtitleSync
import com.lagradost.cloudstream4.desktop.player.translate.TranslationSource
import com.lagradost.cloudstream4.desktop.player.NowPlaying
import com.lagradost.cloudstream4.desktop.player.NowPlayingControls
import com.lagradost.cloudstream4.desktop.player.Vlc
import com.lagradost.cloudstream4.desktop.player.VlcEngine
import com.lagradost.cloudstream4.desktop.net.Use
import com.lagradost.cloudstream4.desktop.net.VpnGuard
import com.lagradost.cloudstream4.desktop.player.preview.SeekPreviews
import com.lagradost.cloudstream4.desktop.together.Together
import com.lagradost.cloudstream4.desktop.together.roomTitleOf
import com.lagradost.cloudstream4.desktop.subtitles.SubtitleFiles
import com.lagradost.cloudstream4.desktop.subtitles.inside.isInside
import com.lagradost.cloudstream4.desktop.subtitles.words.CONTROLS
import com.lagradost.cloudstream4.desktop.subtitles.words.WordLayer
import com.lagradost.cloudstream4.desktop.subtitles.words.fileOfTrack
import com.lagradost.cloudstream4.desktop.subtitles.words.rememberWordPlayer
import java.awt.Cursor
import java.awt.Point
import java.awt.Toolkit
import java.awt.image.BufferedImage
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.DrawableResource
import org.jetbrains.compose.resources.painterResource

val LocalWindowState = compositionLocalOf<WindowState?> { null }
val LocalMainWindow = compositionLocalOf<ComposeWindow?> { null }

private val hiddenCursor by lazy {
    PointerIcon(
        Toolkit.getDefaultToolkit().createCustomCursor(
            BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB), Point(0, 0), "hidden"
        )
    )
}

/** Over a subtitle while it is moved */
private val movesUpAndDown = PointerIcon(Cursor(Cursor.N_RESIZE_CURSOR))

internal fun formatTime(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    val hours = total / 3600
    val minutes = (total % 3600) / 60
    val seconds = total % 60
    return if (hours > 0) "%d:%02d:%02d".format(hours, minutes, seconds) else "%02d:%02d".format(minutes, seconds)
}

@Composable
fun PlayerScreen(route: Route.Player, inPip: Boolean = false) {
    val navigator = LocalNavigator.current
    val settings by AppData.settings.collectAsState()
    // Whoever started the video, what is saved while it closes is still theirs when the profile changes
    val library = remember { AppData.library }
    val playable = route.playlist[route.index]
    TrackForDownloads(route.media, playable)
    val scope = rememberCoroutineScope()
    // The next episode's links, loaded before this one ends so it starts right away
    var prefetched by remember { mutableStateOf<PlayerViewModel?>(null) }
    val expected = remember(route) { expectedLength(route.media, playable) }
    val viewModel = remember(route) {
        prefetched?.takeIf { it.data == playable.data } ?: PlayerViewModel(scope, route.media.apiName, playable.data, route.media.url, expected, WantedTitle.of(route.media, playable))
    }
    val state by viewModel.state.collectAsState()
    LaunchedEffect(viewModel) { viewModel.loadLinksOnce() }
    DisposableEffect(viewModel) { onDispose { viewModel.close() } }

    val hasNext = route.index + 1 < route.playlist.size
    val playNext = {
        val next = route.copy(index = route.index + 1)
        if (inPip) navigator.replacePip(next) else navigator.replace(next)
    }

    val vlcAvailable = rememberVlcAvailable(settings.player)
    if (settings.player == PlayerKind.Internal && vlcAvailable == null) {
        Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
            Box(Modifier.align(Alignment.TopStart).padding(horizontal = 24.dp, vertical = 20.dp)) {
                RoundControl(Res.drawable.arrow_back, tr("Back")) { navigator.back() }
            }
        }
        return
    }

    if (settings.player == PlayerKind.Internal && vlcAvailable == false && !inPip && rememberVlcSettingUp()) {
        VlcSetupScreen(playable.title) { navigator.back() }
        return
    }

    if (settings.player == PlayerKind.External || vlcAvailable == false) {
        // Picture-in-picture needs the built-in player
        if (inPip) LaunchedEffect(Unit) { navigator.closePip() }
        else ExternalPlayerScreen(route, viewModel, state, hasNext, playNext)
        return
    }

    val engine = remember { VlcEngine(Vlc.factory!!) }
    val windowState = LocalWindowState.current
    DisposableEffect(engine) {
        onDispose {
            StreamProxy.endPlayback()
            engine.release()
            if (windowState?.placement == WindowPlacement.Fullscreen) windowState.placement = WindowPlacement.Floating
        }
    }
    val waitsForVpn = rememberVpnHold(engine, isLocal = state.selectedLink?.url?.startsWith("file:") != false)
    LoadWhilePaused(engine)
    val cast = remember(engine) { CastController(engine, scope) }
    DisposableEffect(cast) { onDispose { cast.release() } }

    LaunchedEffect(engine, settings.nightMode) { engine.changeNightMode(settings.nightMode) }

    // The link and episode the engine's clock belongs to, it is kept between episodes and links
    var engineEpisode by remember { mutableStateOf<String?>(null) }
    var playing by remember { mutableStateOf<ExtractorLink?>(null) }
    // The other extension that link is from
    var playingFrom by remember { mutableStateOf<String?>(null) }
    var startedAtMs by remember { mutableStateOf(0L) }

    /** If the engine plays the movie or episode itself, and not a short clip a host shows in place of a removed video */
    fun isReal(): Boolean = engine.lengthMs > 0 && engineEpisode == playable.data &&
        playing?.let { !viewModel.isTooShort(it, engine.lengthMs) } == true

    // Where the user is, whatever the links tried on the way do. After a break it goes on a little earlier.
    val breaks = remember(playable.data) {
        val stored = library.positions.value[playable.data]?.takeIf { it.fraction < 0.95f && !expected.isTooShort(it.durationMs) }
        breaksOf(stored, settings.rewindAfterBreak, route.media.type)
    }
    val place = remember(breaks) { ResumePlace(breaks.startMs) }

    /** Streams that never say their length count once they played for longer than a placeholder lasts */
    fun followsVideo(): Boolean = isReal() ||
        (engine.lengthMs <= 0 && engineEpisode == playable.data && engine.timeMs - startedAtMs > 60_000)
    LaunchedEffect(place) {
        snapshotFlow { engine.timeMs }.collect { if (followsVideo()) place.watched(it) }
    }
    val currentOnSeek by rememberUpdatedState { ms: Long ->
        if (followsVideo()) {
            place.sought(ms)
            breaks.sought(ms, System.currentTimeMillis())
        }
    }
    DisposableEffect(engine) {
        engine.onSeek = { currentOnSeek(it) }
        onDispose { engine.onSeek = null }
    }

    CountWatching(library, route, playable, engine, ::followsVideo)

    // Intro and credits of the episode, once the length is known since the times have to fit it
    var skipStamps by remember(route) { mutableStateOf(emptyList<SkipStamp>()) }

    fun saveProgress() {
        if (!isReal() || breaks.isSeenAlready(place.positionMs)) return
        library.saveProgress(
            WatchProgress(
                media = route.media,
                episodeName = if (route.playlist.size > 1 || playable.episode != null) playable.title else null,
                episodeData = playable.data,
                season = playable.season,
                episode = playable.episode,
                positionMs = place.positionMs.coerceAtMost(engine.lengthMs),
                durationMs = engine.lengthMs,
                updatedAt = breaks.lastWatchedAt ?: System.currentTimeMillis(),
            ),
            // Downloads are found again without a source
            source = playing?.takeUnless { it.url.startsWith("file:") }?.let { SavedSource.from(it).copy(extension = playingFrom) },
            introEndMs = introEndBefore(skipStamps, place.positionMs),
        )
    }

    // Several episodes started by themselves and nobody seems to be there: the next one waits for an answer
    var asksStillWatching by remember(route) { mutableStateOf(false) }
    fun goOn() {
        asksStillWatching = false
        StillWatching.shared.sign()
        playNext()
    }
    NoticePerson(engine, StillWatching.shared)
    val currentOnControl by rememberUpdatedState { asksStillWatching.also { if (it) goOn() } }
    DisposableEffect(engine) {
        engine.onControl = { currentOnControl() }
        onDispose { engine.onControl = null }
    }

    // Up here because the player has to know of a room before it opens the video
    val currentIsOpen by rememberUpdatedState { engineEpisode == playable.data && engine.lengthMs > 0 && (isReal() || playing?.url in viewModel.state.value.trusted) }
    var currentSubtitle by remember { mutableStateOf<() -> Pair<File, Long>?>({ null }) }
    val together = rememberPlayerTogether(
        engine, route, isOpen = { currentIsOpen() }, isStuck = { state.error != null }, isHeld = { waitsForVpn }, resumeMs = { place.positionMs },
        subtitle = { currentSubtitle() },
        openIndex = { index -> route.copy(index = index).let { if (inPip) navigator.replacePip(it) else navigator.replace(it) } },
    )

    // The previous episode stops while the next one's links load, instead of playing on under them
    LaunchedEffect(viewModel) {
        if (viewModel.state.value.selectedLink == null && engineEpisode != null) engine.stop()
    }
    // What VLC has open, not always the selected link: the TV may have moved on to another one
    var linkHere by remember { mutableStateOf<ExtractorLink?>(null) }
    fun playHere(link: ExtractorLink, startMs: Long) {
        linkHere = link
        StreamProxy.endPlayback()
        engine.play(link.playbackUrl(ahead = true), startMs)
        link.audioUrls().forEach { engine.addAudioSource(it, select = false) }
    }
    fun castMedia(link: ExtractorLink) = CastMedia(
        viewModel.forTv(link), playable.title, route.media.name.takeIf { it != playable.title }, playable.posterUrl ?: route.media.posterUrl, route.media.posterHeaders.orEmpty(),
    )
    // Start (or switch) playback whenever the selected link changes, resuming where the user left off
    LaunchedEffect(state.selectedLink) {
        val link = state.selectedLink ?: return@LaunchedEffect
        if (!link.url.startsWith("file:")) VpnGuard.awaitAllowed(Use.Playback)
        engineEpisode = playable.data
        playing = link
        playingFrom = viewModel.state.value.origins[link.url]
        startedAtMs = if (route.media.type == TvType.Live) 0L else place.opened().let { together.startMs() ?: it }
        if (cast.open(castMedia(link), startedAtMs)) linkHere = null else playHere(link, startedAtMs)
    }
    // Up here because the picture-in-picture window shows a translation too, and the TV gives it back
    val first = remember(viewModel, state.selectedLink) { FirstSubtitle(engine) }
    DisposableEffect(first) { onDispose { first.cancel() } }
    SideEffect { currentSubtitle = { first.file?.let { it to first.delayMs } } }
    // Back from the TV: the video here is still open unless the TV played another one
    cast.onReturn = { positionMs, play ->
        // A TV turned off during the question leaves the episode finished
        val link = viewModel.state.value.selectedLink.takeUnless { asksStillWatching }
        if (link != null && link === linkHere) {
            engine.unsteered {
                engine.seekTo(positionMs)
                if (play) engine.setPaused(false)
            }
            // Whoever turned the TV off is done for now, and so are the others
            if (!play && together.isFollowing) engine.setPaused(true)
        } else if (link != null) {
            val subtitle = engine.subtitleFile
            val delayMs = engine.subtitleDelayMs
            playHere(link, positionMs)
            // Too early to pause before it plays
            if (!play) scope.launch {
                snapshotFlow { engine.isPlaying }.first { it }
                if (linkHere === link) engine.setPaused(true)
            }
            if (subtitle != null) scope.launch {
                snapshotFlow { engine.lengthMs > 0 }.first { it }
                if (linkHere === link && engine.addSubtitleFile(subtitle)) engine.changeSubtitleDelay(delayMs)
            } else if (first.translation != null) engine.changeSubtitleDelay(delayMs)
        }
    }

    // Switches to the audio track the user picked before (for this show, else anywhere), once per link
    var audioAppliedFor by remember { mutableStateOf<ExtractorLink?>(null) }
    LaunchedEffect(engine.audioTracks, state.selectedLink) {
        val link = state.selectedLink ?: return@LaunchedEffect
        if (audioAppliedFor === link || engine.audioTracks.count { it.id >= 0 } < 2) return@LaunchedEffect
        audioAppliedFor = link
        val preferred = library.audioPreference(route.media.url) ?: return@LaunchedEffect
        pickAudioTrack(engine.audioTracks, preferred)?.takeIf { it.id != engine.audioTrack }?.let { engine.selectAudio(it.id) }
    }
    // A source that fails moves on to the next one, saying so for a few seconds
    var sourceNotice by remember { mutableStateOf<String?>(null) }
    fun fallBack(placeholderMs: Long? = null) {
        val failed = viewModel.state.value.run { selectedLink?.let(::labelOf) } ?: return
        if (!viewModel.nextLink(placeholderMs)) return
        val next = viewModel.state.value.run { selectedLink?.let(::labelOf) }
        // Nothing replaces it yet, a placeholder or a stalled stream would go on under the loading text
        if (next == null) engine.stop()
        // The text in the middle says so, and where it goes on after that
        if (next == null && viewModel.state.value.elsewhere.isLooking) return
        sourceNotice = if (next != null) tr("{0} did not play, trying {1}", failed, next) else tr("{0} did not play, waiting for more links", failed)
        scope.launch {
            delay(6_000)
            sourceNotice = null
        }
    }
    LeaveHeavyVideo(engine, viewModel, state.selectedLink) { from, to ->
        sourceNotice = tr("{0} is too much for this computer, going on with {1}", from, to)
        scope.launch {
            delay(6_000)
            sourceNotice = null
        }
    }
    LaunchedEffect(viewModel, state.elsewhere.nothingIn) {
        sourceNotice = tr("{0} has no link that plays", state.elsewhere.nothingIn ?: return@LaunchedEffect)
        delay(6_000)
        sourceNotice = null
    }
    LaunchedEffect(engine.hasError) {
        if (engine.hasError) fallBack()
    }
    val real = isReal()
    val knowsVideo = engine.lengthMs > 0 && engineEpisode == playable.data && playing === state.selectedLink
    // Short videos the user picked, or the best there is, play too, but nothing is saved from them
    val accepted = knowsVideo && (real || playing?.url in state.trusted)
    LaunchedEffect(playing, if (knowsVideo && !accepted) engine.lengthMs else 0L) {
        if (!knowsVideo || accepted) return@LaunchedEffect
        // VLC may still correct the length it first gives
        delay(300)
        fallBack(engine.lengthMs)
    }
    LaunchedEffect(viewModel, playing, real) {
        if (real) viewModel.settled()
    }
    val continuing = rememberContinuing(viewModel, state.continuingWith, accepted)
    // Another extension takes over from the same place, the picture does not go on under the loading text
    fun goBack() {
        saveProgress()
        engine.stop()
        viewModel.goBack()
    }
    fun playFrom(match: OtherMatch) {
        saveProgress()
        engine.stop()
        viewModel.playFrom(match)
    }
    // A stalled stream never reports an error, it just buffers forever: move on when the time stops advancing
    LaunchedEffect(state.selectedLink) {
        state.selectedLink ?: return@LaunchedEffect
        var lastTimeMs = -1L
        var stalledSeconds = 0
        var started = false
        while (true) {
            delay(1_000)
            // Paused by the user, not stuck. A TV that cannot play the video says so itself.
            if (engine.remote != null || VpnGuard.blocks(Use.Playback) || !engine.isPlaying && !engine.isBuffering) {
                stalledSeconds = 0
                continue
            }
            if (engine.timeMs != lastTimeMs) {
                if (lastTimeMs >= 0) started = true
                lastTimeMs = engine.timeMs
                stalledSeconds = 0
            } else {
                stalledSeconds++
            }
            if (stalledSeconds >= if (started) STALL_MID_PLAYBACK_SECONDS else viewModel.startPatienceSeconds()) {
                fallBack()
                break
            }
        }
    }
    val nearEnd = hasNext && real && engine.lengthMs - engine.timeMs < PREFETCH_MS
    LaunchedEffect(nearEnd) {
        if (!nearEnd) return@LaunchedEffect
        val next = route.playlist[route.index + 1]
        if (prefetched?.data != next.data) {
            // Saved first, so the next episode prefers the source playing now
            saveProgress()
            prefetched = PlayerViewModel(scope, route.media.apiName, next.data, route.media.url, expectedLength(route.media, next), WantedTitle.of(route.media, next)).also { it.loadLinksOnce(byPerson = false) }
        }
    }

    LaunchedEffect(route, real) {
        if (real) skipStamps = withContext(Dispatchers.IO) { SkipTimes.find(route.media, playable, engine.lengthMs) }
    }
    RewindAfterPause(
        engine, breaks, state.selectedLink, introEnd = { introEndBefore(skipStamps, it) },
        goesBack = { settings.rewindAfterBreak && !together.isFollowing && isReal() && route.media.type != TvType.Live && viewModel.state.value.health[playing?.url]?.live != true },
    )
    LaunchedEffect(breaks, accepted) {
        if (!accepted || sourceNotice != null) return@LaunchedEffect
        val notice = rewindNotice(breaks) ?: return@LaunchedEffect
        sourceNotice = notice
        try {
            delay(4_000)
        } finally {
            if (sourceNotice == notice) sourceNotice = null
        }
    }
    val autoSkip = remember(route) { AutoSkip() }
    var skippedNotice by remember(route) { mutableStateOf<SkipStamp?>(null) }
    LaunchedEffect(skipStamps, settings.autoSkipIntros, together.isFollowing) {
        // Nobody jumps for the others without meaning to
        if (!settings.autoSkipIntros || skipStamps.isEmpty() || together.isFollowing) return@LaunchedEffect
        snapshotFlow { engine.timeMs }.collect { time ->
            val stamp = autoSkip.next(skipStamps, time) ?: return@collect
            engine.seekTo(stamp.endMs)
            skippedNotice = stamp
        }
    }
    LaunchedEffect(skippedNotice) {
        if (skippedNotice == null) return@LaunchedEffect
        delay(8_000)
        skippedNotice = null
    }

    // Cancelling the next episode card keeps the player on this episode when it ends
    var nextCancelled by remember(route) { mutableStateOf(false) }
    // Some hosts stop sending the video when a preview picture is asked for. It is opened again as after the TV, with
    // the subtitles it had, and goes on without pictures.
    fun reopen() {
        linkHere = null
        audioAppliedFor = null
        cast.onReturn(engine.timeMs, true)
    }
    val previews = rememberSeekPreviews(
        engine, state.selectedLink?.takeIf { accepted }, settings.seekPreviews,
        isLive = route.media.type == TvType.Live || state.health[state.selectedLink?.url]?.live == true, onCutOff = ::reopen,
    )
    val inside = rememberInsideSubtitles(
        engine, state.selectedLink?.takeIf { accepted },
        isLive = route.media.type == TvType.Live || state.health[state.selectedLink?.url]?.live == true, onCutOff = ::reopen,
    )
    // Where the last link that ended too early did
    var cutOffAt by remember(route) { mutableStateOf<Long?>(null) }
    LaunchedEffect(engine.hasFinished) {
        if (engine.hasFinished && previews?.cutOff(engine.timeMs, isRunning = true, hasFinished = true) == true) {
            reopen()
            return@LaunchedEffect
        }
        // To VLC a host that stops sending is the end of the video. The next link goes on from there
        val isStream = engine.remote == null && playing?.url?.startsWith("file:") == false && route.media.type != TvType.Live
        // Cut off because the VPN went off, which is no fault of the link
        if (engine.hasFinished && isStream && VpnGuard.blocks(Use.Playback) && endedEarly(engine.timeMs, engine.lengthMs)) {
            saveProgress()
            VpnGuard.awaitAllowed(Use.Playback)
            reopen()
            return@LaunchedEffect
        }
        if (engine.hasFinished && settings.otherExtensions && isStream && isReal() && endedEarly(engine.timeMs, engine.lengthMs, cutOffAt)) {
            cutOffAt = engine.timeMs
            AppLog.log("Player: the video ended at ${engine.timeMs / 1000}s of ${engine.lengthMs / 1000}s")
            saveProgress()
            fallBack()
            return@LaunchedEffect
        }
        // The end of a placeholder is not the end of the episode
        if (engine.hasFinished && (engine.lengthMs <= 0 || isReal())) {
            saveProgress()
            val asleep = SleepTimer.shared.episodeEnded()
            if (hasNext && !nextCancelled && !asleep) together.awaitAllFinished()
            if (hasNext && !nextCancelled && !asleep) {
                asksStillWatching = settings.askStillWatching && StillWatching.shared.asks(onTv = engine.remote != null)
                if (asksStillWatching) {
                    AppLog.log("Player: nobody was there for a while, the next episode waits")
                    // By the time someone answers its links may no longer work
                    prefetched?.close()
                    prefetched = null
                } else {
                    StillWatching.shared.nextStartedByItself()
                    playNext()
                }
            }
        }
    }
    // The effects below outlive episode changes, so they must save the episode playing now
    val currentSaveProgress by rememberUpdatedState { saveProgress() }
    LaunchedEffect(engine) {
        while (true) {
            delay(5_000)
            if (engine.isPlaying) currentSaveProgress()
        }
    }
    DisposableEffect(engine) {
        val save = { currentSaveProgress() }
        ActivePlayback.save = save
        onDispose {
            currentSaveProgress()
            if (ActivePlayback.save === save) ActivePlayback.save = null
        }
    }

    LaunchedEffect(engine.isPlaying) {
        // No screen dimming or sleep while the video plays, in the window or in picture-in-picture
        SleepInhibitor.setActive(engine.isPlaying)
        if (!engine.isPlaying) currentSaveProgress()
    }
    DisposableEffect(engine) { onDispose { SleepInhibitor.setActive(false) } }

    val sleepTimer = SleepTimer.shared
    val sleepMode by sleepTimer.mode.collectAsState()
    val startsSoon by rememberUpdatedState(state.error == null && (engineEpisode != playable.data || engine.isBuffering))
    LaunchedEffect(engine) {
        sleepTimer.playerOpened()
        sleepTimer.watch(object : SleepPlayer {
            override val isPlaying get() = engine.isPlaying
            override val isStarting get() = startsSoon
            override val volume get() = engine.volume
            override fun fadeTo(fraction: Float) = engine.fadeTo(fraction)
            override fun pause() {
                // Someone who sleeps does not stop the others
                Together.leave()
                engine.setPaused(true)
            }
            override fun saveProgress() = currentSaveProgress()
        })
    }
    DisposableEffect(engine) { onDispose { sleepTimer.playerClosed() } }

    // What is playing on the Discord profile, checked every few seconds so seeking moves Discord's time bar too
    val currentPresence by rememberUpdatedState {
        val start = System.currentTimeMillis() - engine.timeMs
        Presence(
            title = route.media.name,
            subtitle = if (playable.episode != null) {
                listOfNotNull(playable.season?.let { tr("S{0} E{1}", it, playable.episode) } ?: tr("Episode {0}", playable.episode), playable.title)
                    .joinToString(" · ")
            } else null,
            posterUrl = playable.posterUrl ?: route.media.posterUrl,
            playing = engine.isPlaying,
            startMs = start.takeIf { engine.lengthMs > 0 },
            endMs = (start + engine.lengthMs).takeIf { engine.lengthMs > 0 },
        )
    }
    LaunchedEffect(engine) {
        while (true) {
            DiscordPresence.update(currentPresence())
            delay(3_000)
        }
    }
    DisposableEffect(engine) { onDispose { DiscordPresence.clear() } }

    // macOS's Now Playing and the media keys
    val currentPlayNext by rememberUpdatedState(if (hasNext) playNext else null)
    LaunchedEffect(engine) {
        while (true) {
            val episode = playable.episode?.let { e -> playable.season?.let { tr("S{0} E{1}", it, e) } ?: tr("Episode {0}", e) }
            NowPlaying.update(
                title = route.media.name,
                subtitle = if (playable.episode != null) listOfNotNull(episode, playable.title.takeIf { it != route.media.name }).joinToString(" · ") else null,
                positionMs = engine.timeMs,
                durationMs = engine.lengthMs,
                playing = engine.isPlaying,
                hasNext = currentPlayNext != null,
            )
            delay(2_000)
        }
    }
    DisposableEffect(engine) {
        NowPlaying.controls = object : NowPlayingControls {
            override fun play() = engine.setPaused(false)
            override fun pause() = engine.setPaused(true)
            override fun togglePause() = engine.togglePause()
            override fun next() { currentPlayNext?.invoke() }
            override fun skip(ms: Long) = engine.skip(ms)
            override fun seekTo(ms: Long) = engine.seekTo(ms)
        }
        onDispose { NowPlaying.clear() }
    }
    // Phones and others who are not at the computer
    val steered = rememberSteeredPlayer(engine)
    val steeredNow = SteeredPlayer.Shown(route, playable, engineEpisode == playable.data, skipStamps, autoSkip, asksStillWatching, currentPlayNext, ::goOn)
    SideEffect { steered.shown = steeredNow }

    // Trakt marks the episode or movie as watched when playback stops past 80%
    fun traktProgress() = if (engine.lengthMs > 0) engine.timeMs.toFloat() / engine.lengthMs else 0f
    // Where Trakt was last told the user is, null if it heard nothing of this episode
    var scrobbledProgress by remember(playable) { mutableStateOf<Float?>(null) }
    LaunchedEffect(playable, engine.isPlaying, real) {
        if (!real) return@LaunchedEffect
        scrobbledProgress = traktProgress()
        library.trakt.scrobble(if (engine.isPlaying) "start" else "pause", route.media, playable.season, playable.episode, traktProgress())
    }
    DisposableEffect(playable) {
        onDispose {
            val progress = if (isReal()) traktProgress() else scrobbledProgress
            if (progress != null) library.trakt.scrobble("stop", route.media, playable.season, playable.episode, progress)
        }
    }
    // AniList is told near the end, or when leaving there. Not right away, the user may only be looking for a scene.
    val watched = real && traktProgress() >= AniList.WATCHED_FRACTION
    fun tellAniList() {
        if (isReal()) library.aniList.watched(route.media, playable.season, playable.episode, traktProgress())
    }
    LaunchedEffect(playable, watched) {
        if (!watched) return@LaunchedEffect
        delay(10_000)
        tellAniList()
    }
    DisposableEffect(playable) { onDispose { tellAniList() } }

    if (!inPip) {
        val visible = windowState?.isMinimized != true && !AppVisibility.isHidden
        SideEffect { engine.renderFrames = visible }
    }

    // Remembers what was translated when another source is picked
    val translation = remember(viewModel) { PlayerTranslation(route.media, engine, scope) }
    // Kept here, the picture-in-picture window shows it too
    val second = remember(viewModel, state.selectedLink) { SecondSubtitle() }
    DisposableEffect(second) { onDispose { second.cancel() } }
    // The app can only write over what it draws itself. A file on this computer is read at once, a stream would be loaded twice.
    val pinyinInside = rememberInsideFile(
        engine, inside?.takeIf { it.isLocal },
        isWanted = settings.pinyin && settings.appSubtitles && isChinese(SubtitleLanguage.codeOf(engine.subtitleTracks.firstOrNull { it.id == engine.subtitleTrack }?.name, null)),
    )
    SubtitleDrawerEffect(engine, state.subtitles, pinyinInside)
    val mover = remember(route.media.url) { SubtitleMover(library.subtitlePlaces(route.media.url)) { isSecond, place -> library.setSubtitlePlace(route.media.url, isSecond, place) } }

    val mainWindow = LocalMainWindow.current
    if (inPip) {
        SideEffect { steered.subtitles = null }
        PipWindow(
            engine = engine,
            second = second,
            first = first,
            title = playable.title,
            seekMs = settings.seekSeconds * 1000L,
            onExpand = {
                navigator.expandPip()
                mainWindow?.let {
                    if (it.isMinimized) it.isMinimized = false
                    it.toFront()
                    it.requestFocus()
                }
            },
            onClose = navigator::closePip,
            asksStillWatching = asksStillWatching,
            mover = mover,
        )
        return
    }

    fun enterPip() {
        // There is no picture here to show while the TV plays
        if (engine.remote != null) return
        // A fullscreen main window would hide the floating one
        if (windowState?.placement == WindowPlacement.Fullscreen) windowState.placement = WindowPlacement.Floating
        navigator.enterPip(route)
    }

    var lastInteraction by remember { mutableStateOf(System.currentTimeMillis()) }
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(500)
            now = System.currentTimeMillis()
        }
    }
    // A menu is a separate popup, the mouse moving or scrolling in it does not count as interacting with the player
    val openMenus = remember { mutableIntStateOf(0) }
    // Nothing in the way of a line that is moved, it may go where the buttons are
    val controlsVisible = mover.dragged == null && (!engine.isPlaying || engine.remote != null || state.selectedLink == null || openMenus.intValue > 0 || now - lastInteraction < 3_000)
    // Let go, the line is seen where it stays until the mouse moves again
    LaunchedEffect(mover) { snapshotFlow { mover.dragged != null }.drop(1).collect { if (!it) lastInteraction = 0 } }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    val words = rememberWordPlayer(engine, second, settings.wordLookup, library, route.media, playable, state.subtitles, inside)
    // The ones inside the video as files, for all but the first subtitle: VLC draws them there
    val insideFiles = remember(inside, engine.subtitleTracks, state.subtitles, inside?.unreadable) {
        val nextTo = engine.subtitleTracks.map { it.id }.filterTo(HashSet()) { fileOfTrack(engine.subtitleTracks, it, state.subtitles) != null }
        inside?.files(engine.subtitleTracks, nextTo).orEmpty()
    }
    GrowingSubtitleEffect(engine, inside, second)

    val isFullscreen = windowState?.placement == WindowPlacement.Fullscreen
    // The screens to choose from, null while nobody is asked
    var displays by remember { mutableStateOf<List<Display>?>(null) }
    fun toggleFullscreen() {
        windowState ?: return
        if (isFullscreen) scope.launch { Displays.leave(windowState) } else windowState.placement = WindowPlacement.Fullscreen
    }

    val seekMs = settings.seekSeconds * 1000L
    var showShortcuts by remember { mutableStateOf(false) }
    var searchingSubtitles by remember { mutableStateOf(false) }
    // Which of the two subtitles the search is for
    var searchingSecond by remember { mutableStateOf(false) }
    var showsOthers by remember(viewModel) { mutableStateOf(false) }
    fun lookElsewhere() {
        showsOthers = true
        viewModel.lookElsewhere()
    }

    var subtitleNotice by remember(viewModel, state.selectedLink) { mutableStateOf<String?>(null) }
    // One url for both subtitles, so the audio taken to sync one also serves the other
    val listenUrl = remember(viewModel, state.selectedLink) { lazy { state.selectedLink?.playbackUrl() } }
    // Subtitle sites that failed, one over its daily limit is not asked again for the second subtitle
    val siteFailures = remember(viewModel, state.selectedLink) { HashMap<String, Int>() }
    fun showSubtitleNotice(text: String?, forMs: Long = 4_000) {
        subtitleNotice = text
        if (text != null) scope.launch {
            delay(forMs)
            if (subtitleNotice == text) subtitleNotice = null
        }
    }
    val review = rememberLineReview(engine, playable.data, first, second, state.subtitles, inside) { showSubtitleNotice(tr("There are no subtitles with text to show")) }
    /** Moves the subtitle to the speech of the video, said only when asked or when it changed something */
    fun syncSubtitle(slot: SubtitleSlot, manual: Boolean) {
        val file = slot.file ?: return
        val url = listenUrl.value ?: return
        fun show(text: String) = showSubtitleNotice(if (slot === second) tr("Second subtitle: {0}", text) else text)
        // The second one has nothing to say over what the first one says
        fun showNothing() { if (slot === first) subtitleNotice = null }
        slot.syncJob?.cancel()
        slot.syncJob = scope.launch {
            slot.syncing = true
            if (manual) subtitleNotice = tr("Syncing subtitles…")
            val found = try {
                SubtitleSync.timingFor(url, file, engine.timeMs, engine.lengthMs)
            } finally {
                slot.syncing = false
            }
            fun seconds(ms: Long) = "${if (ms > 0) "+" else ""}${"%.1f".format(ms / 1000.0)}"
            // Back to the file as it was when a copy at another speed was shown
            suspend fun original() {
                if (slot.retimed && slot.show(file)) slot.retimed = false
            }
            when {
                found == null -> if (manual) show(tr("Could not sync these subtitles, change the delay by hand")) else showNothing()
                // VLC only delays subtitles, ones made for another frame rate are rewritten at the right speed
                found.scale != 1.0 -> {
                    val retimed = withContext(Dispatchers.IO) { SubtitleSync.retimed(file, found) }
                    if (slot.show(retimed)) {
                        slot.retimed = true
                        slot.changeDelay(0)
                        show(tr("Subtitles synced, they were made for another frame rate"))
                    } else if (manual) show(tr("Could not sync these subtitles, change the delay by hand"))
                }
                // Measured again a little ahead of the user every two minutes
                found.varies -> {
                    original()
                    show(tr("Subtitles synced, kept in sync as the video plays"))
                    while (true) {
                        while (!engine.isPlaying) delay(1_000)
                        SubtitleSync.delayAt(url, file, engine.timeMs)?.let { delay ->
                            if (kotlin.math.abs(delay - slot.delayMs) >= 150) slot.changeDelay(delay)
                        }
                        delay(120_000)
                    }
                }
                !slot.retimed && kotlin.math.abs(found.delayMs - slot.delayMs) < 150 ->
                    if (manual) show(tr("Subtitles are already in sync")) else showNothing()
                else -> {
                    original()
                    slot.changeDelay(found.delayMs)
                    show(tr("Subtitles synced ({0} s)", seconds(found.delayMs)))
                }
            }
        }
    }
    /** The file of [subtitle], for a second subtitle inside a stream only with the lines that are said now */
    suspend fun load(subtitle: SubtitleFile, refusals: HostRefusals? = null, quiet: Boolean = false): File? =
        if (subtitle.isInside) inside?.growing(subtitle, engine.subtitleTracks, mayFollow = !quiet)?.firstOrNull() else viewModel.downloadSubtitle(subtitle, refusals)
    /** With all of its lines, which a translation needs */
    suspend fun loadWhole(subtitle: SubtitleFile): File? {
        if (!subtitle.isInside) return viewModel.downloadSubtitle(subtitle)
        return inside?.whole(subtitle, engine.subtitleTracks) { showSubtitleNotice(tr("Reading the subtitles inside the video… {0}%", it)) }
    }
    /** Shows in [slot] the first of [candidates] that loads, else the one [fetch] finds online; [quiet] says nothing when none does, and goes on with [orElse] */
    fun showSubtitle(
        slot: SubtitleSlot, candidates: List<SubtitleFile>, quiet: Boolean = false, orElse: () -> Unit = {}, fetch: (suspend () -> SubtitleFile?)? = null,
    ) {
        slot.cancel()
        slot.loadJob = scope.launch {
            if (!quiet) subtitleNotice = tr("Loading subtitle…")
            val refusals = HostRefusals()
            // The online one is only looked for once the others failed, downloads there are limited
            for (next in refusals.worthTrying(candidates, 12) { it.url } + listOf(null)) {
                val subtitle = next ?: fetch?.invoke() ?: break
                val local = load(subtitle, refusals, quiet)
                if (local == null) {
                    AppLog.log("Subtitles: ${subtitle.lang} could not be downloaded")
                    continue
                }
                val translation = slot.translation
                slot.translation = null
                val added = slot.show(local)
                if (!added) slot.translation = translation
                AppLog.log("Subtitles: ${subtitle.lang} ${if (added) "shown" else "refused"}, ${SubtitleSync.cues(local).size} lines")
                if (added) {
                    slot.active = subtitle
                    slot.file = local
                    slot.retimed = false
                    slot.changeDelay(0)
                    if (!quiet || slot === first) subtitleNotice = null
                    // Those inside the video are in time with it
                    if (AppData.settings.value.autoSyncSubtitles && !subtitle.isInside) syncSubtitle(slot, manual = false)
                    return@launch
                }
            }
            if (quiet) return@launch orElse()
            showSubtitleNotice(tr("Could not load this subtitle. Try another file."), 5_000)
        }.also { job -> job.invokeOnCompletion { if (it != null) AppLog.log("Subtitles: loading stopped, ${it.message}") } }
    }
    fun savePreference(slot: SubtitleSlot, language: String) {
        if (slot === second) library.setSecondSubtitlePreference(route.media.url, language)
        else library.setSubtitlePreference(route.media.url, language)
    }
    fun applySubtitle(slot: SubtitleSlot, subtitle: SubtitleFile) {
        showSubtitle(slot, listOf(subtitle))
        if (slot === second) second.isChosen = true
        SubtitleLanguage.codeOf(subtitle.lang, subtitle.langTag)?.let { savePreference(slot, it) }
    }
    fun applyOnlineSubtitle(slot: SubtitleSlot, file: File, language: String, site: String) {
        if (slot === second) second.isChosen = true
        savePreference(slot, language)
        showSubtitle(slot, emptyList()) {
            newSubtitleFile("${SubtitleLanguage.name(language)} ($site)", file.toURI().toString()).also(viewModel::addSubtitle)
        }
    }
    fun selectNativeSubtitle(id: Int, byUser: Boolean = true) {
        first.cancel()
        subtitleNotice = null
        first.active = null
        first.translation = null
        first.file = null
        engine.selectSubtitle(id)
        if (!byUser) return
        val language = if (id < 0) SUBTITLES_OFF else SubtitleLanguage.codeOf(engine.subtitleTracks.firstOrNull { it.id == id }?.name, null)
        language?.let { library.setSubtitlePreference(route.media.url, it) }
    }

    SideEffect { steered.subtitles = SteeredSubtitles(state.subtitles, first, { selectNativeSubtitle(it) }) { applySubtitle(first, it) } }

    /** The best subtitle in [language] on the subtitle sites, added to the menu */
    suspend fun findOnline(language: String): SubtitleFile? {
        val query = TitleLookup.find(route.media).query(language, playable.season, playable.episode)
        translation.searchedOnline += language
        val found = SubtitleRanking.sort(SubtitleProviders.search(query), state.selectedLink?.let(SubtitleRanking::release))
        AppLog.log("Subtitles: ${found.size} found on subtitle sites (${found.groupingBy { it.provider }.eachCount()})")
        return SubtitleRanking.worthTrying(found, 5, siteFailures).firstNotNullOfOrNull { subtitle ->
            try {
                val file = SubtitleProviders.download(subtitle, query)
                newSubtitleFile("${SubtitleLanguage.name(language)} (${subtitle.provider})", file.toURI().toString()).also(viewModel::addSubtitle)
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                AppLog.log("Subtitles: ${subtitle.provider} download failed, ${t.message}")
                siteFailures.merge(subtitle.provider, 1, Int::plus)
                null
            }
        }
    }

    val isLocal = state.selectedLink?.url?.startsWith("file:") == true
    fun translator(byUser: Boolean) = PlayerTranslation.Player(
        state.subtitles + insideFiles, ::loadWhole, if (isLocal && !byUser) null else ::findOnline,
        show = { slot, subtitle -> showSubtitle(slot, listOf(subtitle)) }, sync = { syncSubtitle(it, manual = false) },
        savePreference = ::savePreference, notice = { showSubtitleNotice(it, 6_000) }, isSlow = { it.isInside && !isLocal },
    )
    PlayerTranslationEffects(translation, engine, first, second, translator(byUser = true))
    /** A real subtitle in [language] is better than a translation */
    fun hasSubtitle(language: String) = state.subtitles.any { SubtitleLanguage.matches(language, it.lang, it.langTag) } ||
        engine.subtitleTracks.any { it.id >= 0 && SubtitleLanguage.matches(language, it.name) }

    // Subtitles in the user's language once the video plays: the video's own, else the extension's, else the subtitle sites
    var subtitlesChosen by remember(viewModel, state.selectedLink) { mutableStateOf(false) }
    LaunchedEffect(viewModel, state.selectedLink, state.subtitles, engine.subtitleTracks, accepted, state.isLoadingLinks) {
        if (subtitlesChosen || state.selectedLink == null || !accepted) return@LaunchedEffect
        if (first.active != null || first.translation != null || first.loadJob?.isActive == true) {
            subtitlesChosen = true
            return@LaunchedEffect
        }
        val language = SubtitleLanguage.wanted(route.media.url)
        if (language == null) {
            subtitlesChosen = true
            return@LaunchedEffect
        }
        engine.subtitleTracks.firstOrNull { it.id >= 0 && SubtitleLanguage.matches(language, it.name) }?.takeIf { track ->
            // A file next to a download in an encoding VLC does not know is shown by the app's own way below
            val file = fileOfTrack(engine.subtitleTracks, track.id, state.subtitles) ?: return@takeIf true
            withContext(Dispatchers.IO) { runCatching { SubtitleFiles.isReadByAll(file, language) }.getOrDefault(true) }
        }?.let { track ->
            subtitlesChosen = true
            if (track.id != engine.subtitleTrack) selectNativeSubtitle(track.id, byUser = false)
            AppLog.log("Subtitles: picked the video's ${track.name}")
            return@LaunchedEffect
        }
        val files = state.subtitles.filter { SubtitleLanguage.matches(language, it.lang, it.langTag) }
        // The extension may still send subtitles with the links it finds
        if (files.isEmpty() && state.isLoadingLinks) return@LaunchedEffect
        subtitlesChosen = true
        AppLog.log("Subtitles: ${files.size} files in $language from the extension")
        // The files are tried, then the subtitle sites when none of them loads, and last a translation
        showSubtitle(
            first, files, quiet = true, orElse = { translation.instead(first, language, translator(byUser = false)) },
            fetch = if (isLocal) null else suspend { findOnline(language) },
        )
    }

    // Then the second one the same way, if one is wanted. The first one goes first: its language is left out here,
    // and the subtitle sites limit downloads.
    LaunchedEffect(second, state.subtitles, subtitlesChosen, accepted, state.isLoadingLinks, engine.remote == null) {
        if (second.isChosen || state.selectedLink == null || !accepted || !subtitlesChosen || engine.remote != null) return@LaunchedEffect
        while (first.loadJob?.isActive == true) first.loadJob?.join()
        if (second.isChosen) return@LaunchedEffect
        val shown = first.translation?.language ?: first.active?.let { SubtitleLanguage.codeOf(it.lang, it.langTag) }
            ?: engine.subtitleTracks.firstOrNull { it.id >= 0 && it.id == engine.subtitleTrack }?.let { SubtitleLanguage.codeOf(it.name, null) }
        val language = SubtitleLanguage.wantedSecond(route.media.url, shown)
        if (language == null) {
            second.isChosen = true
            return@LaunchedEffect
        }
        val files = (state.subtitles + insideFiles).filter { SubtitleLanguage.matches(language, it.lang, it.langTag) }
        if (files.isEmpty() && state.isLoadingLinks) return@LaunchedEffect
        second.isChosen = true
        AppLog.log("Subtitles: ${files.size} files in $language from the extension for the second one")
        showSubtitle(
            second, files, quiet = true, orElse = { translation.instead(second, language, translator(byUser = false)) },
            fetch = if (isLocal) null else suspend { findOnline(language) },
        )
    }

    // Two-finger swipes: horizontal seeks, vertical changes the volume. One direction is kept per swipe.
    val swipe = remember { SwipeGesture() }
    var swipeLabel by remember { mutableStateOf<String?>(null) }
    var seekJob by remember { mutableStateOf<Job?>(null) }
    var labelJob by remember { mutableStateOf<Job?>(null) }
    fun showSwipeLabel(text: String) {
        swipeLabel = text
        labelJob?.cancel()
        labelJob = scope.launch {
            delay(900)
            swipeLabel = null
        }
    }
    fun onSwipe(delta: Offset) {
        val now = System.currentTimeMillis()
        if (now - swipe.lastEventAt > 300) swipe.start(engine.timeMs, engine.volume)
        swipe.lastEventAt = now
        if (swipe.axis == SwipeAxis.None) {
            swipe.axis = if (abs(delta.x) > abs(delta.y)) SwipeAxis.Seek else SwipeAxis.Volume
        }
        when (swipe.axis) {
            SwipeAxis.Seek -> {
                if (engine.lengthMs <= 0) return
                swipe.amount += delta.x * SWIPE_SEEK_MS_PER_UNIT
                val target = (swipe.startTimeMs + swipe.amount.toLong()).coerceIn(0, engine.lengthMs)
                val change = (target - swipe.startTimeMs) / 1000
                showSwipeLabel("${if (change >= 0) "+" else "-"}${abs(change)}s  ${formatTime(target)}")
                // Seeking is slow on streams, only seek once the swipe settles
                seekJob?.cancel()
                seekJob = scope.launch {
                    delay(250)
                    engine.seekTo(target)
                }
            }

            SwipeAxis.Volume -> {
                swipe.amount += delta.y * SWIPE_VOLUME_PER_UNIT
                engine.changeVolume(swipe.startVolume + swipe.amount.toInt())
                showSwipeLabel(tr("Volume {0}%", engine.volume))
            }

            SwipeAxis.None -> Unit
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .focusRequester(focus)
            .focusable()
            .onPointerEvent(PointerEventType.Move) {
                lastInteraction = System.currentTimeMillis()
                words.pointer = it.changes.firstOrNull()?.position
            }
            .onPointerEvent(PointerEventType.Exit) { words.pointer = null }
            .onPointerEvent(PointerEventType.Scroll) { event ->
                event.changes.firstOrNull()?.let { onSwipe(it.scrollDelta) }
            }
            .pointerHoverIcon(if (mover.dragged != null) movesUpAndDown else if (controlsVisible || review.isOpen) PointerIcon.Default else hiddenCursor)
            .onKeyEvent { event ->
                // "?" sits on different keys depending on the keyboard layout, the typed character says it was pressed
                if (event.type == KeyEventType.Unknown && event.utf16CodePoint == '?'.code) {
                    showShortcuts = !showShortcuts
                    return@onKeyEvent true
                }
                if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
                // Typing in the subtitle search must not control playback
                if (searchingSubtitles) {
                    if (event.key != Key.Escape) return@onKeyEvent false
                    searchingSubtitles = false
                    focus.requestFocus()
                    return@onKeyEvent true
                }
                val movesSubtitle = engine.remote == null && event.isShiftPressed && (event.key == Key.DirectionUp || event.key == Key.DirectionDown)
                // The buttons would come up where it goes
                if (!movesSubtitle) lastInteraction = System.currentTimeMillis()
                if (asksStillWatching && isAnswer(event.key)) {
                    goOn()
                    return@onKeyEvent true
                }
                if (!event.isMetaPressed && !event.isCtrlPressed && (words.onKey(event.key) || review.onKey(event.key))) return@onKeyEvent true
                if (movesSubtitle) {
                    // The only one the app draws, or the first
                    mover.step(isSecond = engine.ownLines == null && first.translation == null && second.shown != null, up = event.key == Key.DirectionUp)
                    return@onKeyEvent true
                }
                when (event.key) {
                    Key.Spacebar, Key.K -> engine.togglePause()
                    Key.DirectionLeft, Key.J -> engine.skip(-seekMs)
                    Key.DirectionRight, Key.L -> engine.skip(seekMs)
                    Key.DirectionUp -> engine.changeVolume(engine.volume + 5)
                    Key.DirectionDown -> engine.changeVolume(engine.volume - 5)
                    Key.M -> engine.toggleMute()
                    Key.F -> toggleFullscreen()
                    Key.N -> if (hasNext) playNext()
                    Key.P -> enterPip()
                    LineReview.KEY -> if (event.isMetaPressed || event.isCtrlPressed) return@onKeyEvent false else if (engine.remote == null && engine.hasPicture && !engine.hasFinished) review.open()
                    Key.Escape -> when {
                        showShortcuts -> showShortcuts = false
                        isFullscreen -> toggleFullscreen()
                        else -> navigator.back()
                    }
                    else -> return@onKeyEvent false
                }
                true
            }
    ) {
        if (engine.hasPicture) {
            Box(
                Modifier.fillMaxSize().combinedClickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onDoubleClick = {
                        if (!mover.putBackPressed()) toggleFullscreen()
                        focus.requestFocus()
                    },
                ) {
                    if (!words.close()) engine.togglePause()
                    focus.requestFocus()
                },
                contentAlignment = Alignment.Center,
            ) {
                VideoFrame(engine)
                // Below the title and the messages at the top while they show
                val notices = listOfNotNull(swipeLabel, cast.notice ?: subtitleNotice ?: sourceNotice, continuing).size
                if (!review.isOpen) SubtitleLayer(
                    engine, second, if (notices > 0) (84 + 56 * notices).dp else if (controlsVisible) 92.dp else 0.dp,
                    // Above the buttons while they show
                    if (controlsVisible) CONTROLS + 6.dp else 0.dp, first, words.takeIf { controlsVisible }, hidesFirst = words.card != null, mover, canDrag = true,
                )
            }
        }
        CastPanel(cast, playable.title, isLoading = engine.isBuffering, showsText = state.selectedLink != null) {
            engine.togglePause()
            focus.requestFocus()
        }

        if (showShortcuts) {
            Surface(
                Modifier.align(Alignment.Center).clickable { showShortcuts = false },
                shape = RoundedCornerShape(20.dp),
                color = Color(0xF0101014),
            ) {
                Column(Modifier.padding(28.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(tr("Keyboard shortcuts"), color = Color.White, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(bottom = 6.dp))
                    listOfNotNull(
                        tr("Space or K") to tr("Play / pause"),
                        tr("← or J, → or L") to tr("Back / forward {0}s", settings.seekSeconds),
                        "↑ ↓" to tr("Volume"),
                        "M" to tr("Mute"),
                        tr("F or double click") to tr("Fullscreen"),
                        "N" to tr("Next episode"),
                        "P" to tr("Picture in picture"),
                        (LineReview.KEY_NAME to tr("Show the last line again")).takeIf { engine.remote == null },
                        ("W" to tr("Look up a word of the subtitles")).takeIf { words.isOn },
                        "Shift ↑ ↓" to tr("Move the subtitles"),
                        tr("Esc") to tr("Leave fullscreen, then the player"),
                        "?" to tr("Show or hide this list"),
                    ).forEach { (keys, action) ->
                        Row {
                            Text(keys, color = Color.White, fontWeight = FontWeight.SemiBold, modifier = Modifier.width(170.dp))
                            Text(action, color = Color.White.copy(alpha = 0.8f))
                        }
                    }
                }
            }
        }

        if (searchingSubtitles) {
            SubtitleSearchPanel(
                media = route.media,
                season = playable.season,
                episode = playable.episode,
                onPicked = { file, language, site -> applyOnlineSubtitle(if (searchingSecond) second else first, file, language, site) },
                onClose = {
                    searchingSubtitles = false
                    focus.requestFocus()
                },
                modifier = Modifier.align(Alignment.Center),
                startLanguage = if (searchingSecond) settings.secondSubtitleLanguage else "",
            )
        }

        if (showsOthers) {
            OtherExtensionsPanel(
                state.elsewhere,
                onPick = {
                    showsOthers = false
                    focus.requestFocus()
                    playFrom(it)
                },
                onClose = {
                    showsOthers = false
                    viewModel.stopListing()
                    focus.requestFocus()
                },
                modifier = Modifier.align(Alignment.Center),
            )
        }

        swipeLabel?.let { label ->
            Text(
                label,
                color = Color.White,
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 88.dp)
                    .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(50))
                    .padding(horizontal = 20.dp, vertical = 10.dp),
            )
        }

        (cast.notice ?: subtitleNotice ?: sourceNotice)?.let { notice ->
            Text(
                notice,
                color = Color.White,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = if (swipeLabel != null) 148.dp else 88.dp)
                    .background(Color.Black.copy(alpha = 0.7f), RoundedCornerShape(50))
                    .padding(horizontal = 18.dp, vertical = 10.dp),
            )
        }

        continuing?.let {
            val above = listOfNotNull(swipeLabel, cast.notice ?: subtitleNotice ?: sourceNotice).size
            ContinuingNotice(it, ::goBack, Modifier.align(Alignment.TopCenter).padding(top = (88 + 60 * above).dp))
        }

        if (waitsForVpn) VpnHoldCard(Modifier.align(Alignment.Center))
        else if (!showsOthers && (state.selectedLink == null || engine.isBuffering && engine.remote == null)) {
            Column(Modifier.align(Alignment.Center).widthIn(max = 520.dp).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                if (state.error == null) CircularProgressIndicator(color = Color.White, strokeWidth = 3.dp)
                Spacer(Modifier.height(16.dp))
                Text(
                    when {
                        state.error != null -> state.error!!
                        state.selectedLink == null && state.elsewhere.isLooking -> tr("Looking in other extensions…")
                        state.selectedLink == null -> tr("Loading links ({0} found)", state.links.size)
                        else -> tr("Buffering {0}", state.selectedLink?.let(state::labelOf))
                    },
                    color = Color.White.copy(alpha = 0.85f),
                    style = MaterialTheme.typography.bodyLarge,
                    textAlign = TextAlign.Center,
                )
                if (state.error != null) {
                    Spacer(Modifier.height(16.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PrimaryPill(tr("Retry"), Res.drawable.replay, false, viewModel::loadLinks)
                        if (viewModel.canLookElsewhere && state.elsewhere.candidates.isEmpty()) {
                            GhostPill(tr("Look in other extensions"), Res.drawable.search, ::lookElsewhere)
                        }
                    }
                } else if (state.selectedLink == null && state.elsewhere.isLooking) {
                    Spacer(Modifier.height(16.dp))
                    GhostPill(tr("Stop"), Res.drawable.close) {
                        focus.requestFocus()
                        viewModel.stopLooking()
                    }
                } else if (state.selectedLink == null && state.isLoadingLinks) {
                    Spacer(Modifier.height(16.dp))
                    GhostPill(tr("Skip loading"), Res.drawable.skip_next) {
                        focus.requestFocus()
                        viewModel.skipLoading()
                    }
                }
                if (state.selectedLink == null && state.elsewhere.candidates.isNotEmpty() && (state.error != null || state.elsewhere.isLooking)) {
                    Text(
                        tr("It may be one of these, pick the right one:"), color = Color.White.copy(alpha = 0.7f), style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(top = 20.dp, bottom = 10.dp),
                    )
                    OtherMatches(state.elsewhere.candidates, ::playFrom)
                }
            }
        }

        val remainingMs = engine.lengthMs - engine.timeMs
        val showNextUp = hasNext && !nextCancelled && real && sleepMode != SleepMode.EndOfEpisode && engine.lengthMs > NEXT_UP_MS * 4 && remainingMs in 1..NEXT_UP_MS
        val skipBottom = if (showNextUp) 300.dp else 140.dp
        val skippable = skipStamps.firstOrNull { it.contains(engine.timeMs) }
        skippedNotice?.takeIf { skippable == null }?.let { stamp ->
            SkippedNotice(stamp, Modifier.align(Alignment.BottomEnd).padding(end = 32.dp, bottom = skipBottom)) {
                focus.requestFocus()
                skippedNotice = null
                engine.seekTo(stamp.startMs)
            }
        }
        skippable?.let { stamp ->
            // Above the next episode card when both show
            Box(Modifier.align(Alignment.BottomEnd).padding(end = 32.dp, bottom = skipBottom)) {
                PrimaryPill(stamp.label, Res.drawable.skip_next, false) {
                    focus.requestFocus()
                    autoSkip.skippedByHand(stamp)
                    // The last second is left to play, so the episode ends the usual way and the next one can start
                    engine.seekTo(minOf(stamp.endMs, engine.lengthMs - 1_000))
                }
            }
        }

        if (showNextUp) {
            val next = route.playlist[route.index + 1]
            Row(
                Modifier.align(Alignment.BottomEnd).padding(end = 32.dp, bottom = 140.dp).widthIn(max = 460.dp)
                    .clip(RoundedCornerShape(16.dp)).background(Color(0xE6101014)).padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                (next.posterUrl ?: playable.posterUrl ?: route.media.posterUrl)?.let { thumb ->
                    RemoteImage(thumb, Modifier.width(150.dp).aspectRatio(16f / 9f).clip(RoundedCornerShape(10.dp)), route.media.posterHeaders)
                }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(tr("Next episode in {0}s", (remainingMs + 999) / 1000), color = Color.White.copy(alpha = 0.65f), style = MaterialTheme.typography.labelMedium)
                    Text(next.title, color = Color.White, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PrimaryPill(tr("Play now"), Res.drawable.play, false) {
                            // The button goes away, the keyboard shortcuts need the player focused again
                            focus.requestFocus()
                            saveProgress()
                            playNext()
                        }
                        GhostPill(tr("Cancel"), Res.drawable.close) { nextCancelled = true; focus.requestFocus() }
                    }
                }
            }
        }

        SideEffect { previews?.busy(first.syncing || second.syncing) }
        AnimatedVisibility(controlsVisible && !review.isOpen, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxSize()) {
                Row(
                    Modifier.fillMaxWidth().background(BottomFadeReversed).padding(horizontal = 24.dp, vertical = 20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    RoundControl(Res.drawable.arrow_back, tr("Back")) { navigator.back() }
                    Column(Modifier.weight(1f)) {
                        val episode = playable.episode?.let { e -> playable.season?.let { tr("S{0} E{1}", it, e) } ?: tr("Episode {0}", e) }
                        if (playable.title != route.media.name) {
                            Text(
                                listOfNotNull(route.media.name, episode).joinToString("  ·  "),
                                color = Color.White.copy(alpha = 0.7f), style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Text(playable.title, color = Color.White, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    state.selectedLink?.let {
                        Text(
                            state.labelOf(it), color = Color.White.copy(alpha = 0.8f), style = MaterialTheme.typography.labelMedium, maxLines = 1,
                            modifier = Modifier.widthIn(max = 280.dp).background(Color.White.copy(alpha = 0.12f), RoundedCornerShape(50)).padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                }

                Column(
                    Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(BottomFade).padding(start = 24.dp, end = 24.dp, top = 48.dp, bottom = 18.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    var dragging by remember { mutableStateOf<Float?>(null) }
                    val progress = if (engine.lengthMs > 0) engine.timeMs.toFloat() / engine.lengthMs else 0f
                    SeekBar(
                        fraction = dragging ?: progress,
                        lengthMs = engine.lengthMs,
                        previews = previews,
                        aspect = engine.videoAspect,
                        loaded = rememberLoadedRanges(engine),
                        onDrag = {
                            dragging = it
                            lastInteraction = System.currentTimeMillis()
                        },
                        onRelease = {
                            dragging?.let { engine.seekTo((it * engine.lengthMs).toLong()) }
                            dragging = null
                            focus.requestFocus()
                        },
                    )
                    // First the words next to the icons go, then the volume and some space, and last what the arrow keys do as well
                    val tightness = remember(hasNext, together.isFollowing, sleepMode == SleepMode.Off, engine.remote == null, settings.language) { Tightness(steps = 4) }
                    val tight = tightness.level
                    Row(Modifier.watchedBy(tightness, tight), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Box(
                            Modifier.size(48.dp).clip(RoundedCornerShape(50)).background(Color.White).focusProperties { canFocus = false }.clickable(role = Role.Button) { engine.togglePause() },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(painterResource(if (engine.isPlaying) Res.drawable.pause else Res.drawable.play), tr("Play/Pause"), tint = Color.Black, modifier = Modifier.size(28.dp))
                        }
                        Spacer(Modifier.width(6.dp))
                        if (tight < 4) ControlButton(Res.drawable.replay, tr("Back {0}s", settings.seekSeconds)) { engine.skip(-seekMs) }
                        if (tight < 4) ControlButton(Res.drawable.forward, tr("Forward {0}s", settings.seekSeconds)) { engine.skip(seekMs) }
                        if (hasNext) ControlButton(Res.drawable.skip_next, tr("Next episode")) { playNext() }
                        ControlButton(if (engine.volume == 0) Res.drawable.volume_mute else Res.drawable.volume_up, tr("Mute")) {
                            engine.toggleMute()
                        }
                        if (tight < 2) Slider(
                            value = engine.volume / engine.maxVolume.toFloat(),
                            onValueChange = { engine.changeVolume((it * engine.maxVolume).toInt()) },
                            colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = Color.White, inactiveTrackColor = Color.White.copy(alpha = 0.25f)),
                            modifier = Modifier.width(110.dp).focusProperties { canFocus = false },
                        )
                        Spacer(Modifier.width(12.dp))
                        Text(
                            "${formatTime(dragging?.let { (it * engine.lengthMs).toLong() } ?: engine.timeMs)} / ${formatTime(engine.lengthMs)}",
                            // Digits of one width, so the buttons after it do not move every second
                            color = Color.White.copy(alpha = 0.85f), style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                        )
                        Spacer(Modifier.weight(1f))

                        MenuButton(Res.drawable.sources, tr("Sources ({0})", state.links.size), openMenus, focus, tight) { close ->
                            if (state.isLoadingLinks) DropdownMenuItem(text = { Text(tr("Still loading links...")) }, onClick = {}, enabled = false)
                            state.links.forEach { link ->
                                DropdownMenuItem(
                                    text = {
                                        // Dead ones can still be picked, some hosts refuse the check and play anyway
                                        val dead = state.health[link.url]?.status == LinkStatus.Dead && link != state.selectedLink
                                        Text(
                                            state.labelOf(link), fontWeight = if (link == state.selectedLink) FontWeight.Bold else null,
                                            color = if (dead) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f) else Color.Unspecified,
                                        )
                                    },
                                    onClick = {
                                        close()
                                        viewModel.selectLink(link)
                                    },
                                )
                            }
                            if (viewModel.canLookElsewhere) {
                                OtherExtensionItems(
                                    route.media.apiName.takeIf { state.continuingWith != null },
                                    onLook = {
                                        close()
                                        lookElsewhere()
                                    },
                                    onBack = {
                                        close()
                                        goBack()
                                    },
                                )
                            }
                        }
                        MenuButton(Res.drawable.subtitles, tr("Subtitles"), openMenus, focus, tight) { close ->
                            DropdownMenuItem(text = {
                                Text(if (engine.subtitleTrack < 0 && first.file == null) "✓ ${tr("Off")}" else tr("Off"))
                            }, onClick = {
                                close()
                                selectNativeSubtitle(-1)
                            })
                            engine.subtitleTracks.filter { it.id >= 0 }.forEach { track ->
                                DropdownMenuItem(
                                    text = { Text(if (track.id == engine.subtitleTrack && first.file == null) "✓ ${track.name}" else track.name) },
                                    onClick = {
                                        close()
                                        selectNativeSubtitle(track.id)
                                    },
                                )
                            }
                            SubtitleFileItems(state.subtitles, first.active) { subtitle ->
                                close()
                                applySubtitle(first, subtitle)
                            }
                            val language = settings.subtitleLanguage.ifEmpty { SubtitleLanguage.ofApp() }
                            TranslationItems(first, TranslationSource.offered(listOf(language, library.subtitlePreference(route.media.url)), ::hasSubtitle)) {
                                close()
                                translation.choose(first, it, translator(byUser = true))
                            }
                            DropdownMenuItem(text = { Text(tr("Search online…")) }, onClick = {
                                close()
                                searchingSecond = false
                                searchingSubtitles = true
                            })
                            HorizontalDivider()
                            SubtitleTimingItems(first, sync = { syncSubtitle(first, manual = true) })
                            if (engine.remote == null) {
                                if (engine.ownLines != null || first.translation != null) SubtitlePlaceItems(mover, isSecond = false)
                                PinyinItems(chineseSubtitles(engine, first, second, settings), settings.pinyin)
                            }
                            // A TV shows one subtitle
                            if (engine.remote == null) {
                                HorizontalDivider()
                                SecondSubtitleItems(
                                    second, state.subtitles + insideFiles,
                                    hasEmbedded = engine.subtitleTracks.count { it.id >= 0 } > insideFiles.size && first.file == null,
                                    turnOff = {
                                        close()
                                        second.turnOff()
                                        second.isChosen = true
                                        subtitleNotice = null
                                        savePreference(second, SUBTITLES_OFF)
                                    },
                                    pick = { subtitle ->
                                        close()
                                        applySubtitle(second, subtitle)
                                    },
                                    searchOnline = {
                                        close()
                                        searchingSecond = true
                                        searchingSubtitles = true
                                    },
                                    sync = { syncSubtitle(second, manual = true) },
                                    offered = TranslationSource.offered(
                                        listOf(settings.secondSubtitleLanguage, library.secondSubtitlePreference(route.media.url), language).filter { it != first.translation?.language },
                                        ::hasSubtitle,
                                    ),
                                    translate = {
                                        close()
                                        second.isChosen = true
                                        translation.choose(second, it, translator(byUser = true))
                                    },
                                    mover = mover,
                                )
                            }
                        }
                        val otherSources = state.links.filter { it !== state.selectedLink && it.url != state.selectedLink?.url }
                        if (engine.remote == null && (NightMode.isSupported || engine.audioTracks.size > 2 || otherSources.isNotEmpty() || engine.audioDelayMs != 0L)) {
                            MenuButton(Res.drawable.audio, tr("Audio"), openMenus, focus, tight) { close ->
                                engine.audioTracks.filter { it.id >= 0 }.forEach { track ->
                                    DropdownMenuItem(
                                        text = { Text(track.name, fontWeight = if (track.id == engine.audioTrack) FontWeight.Bold else null) },
                                        onClick = {
                                            close()
                                            engine.selectAudio(track.id)
                                            library.setAudioPreference(route.media.url, track.name)
                                        },
                                    )
                                }
                                if (NightMode.isSupported) {
                                    if (engine.audioTracks.any { it.id >= 0 }) HorizontalDivider()
                                    DropdownMenuItem(
                                        text = { Text(if (settings.nightMode) "✓ ${tr("Night mode")}" else tr("Night mode")) },
                                        onClick = {
                                            close()
                                            AppData.updateSettings { it.copy(nightMode = !it.nightMode) }
                                        },
                                        modifier = Modifier.semantics {
                                            role = Role.Switch
                                            toggleableState = ToggleableState(settings.nightMode)
                                        },
                                    )
                                }
                                // Lines up audio taken from another source, the menu stays open while adjusting
                                DropdownMenuItem(
                                    text = { Text(tr("Audio delay {0} ms", "${if (engine.audioDelayMs > 0) "+" else ""}${engine.audioDelayMs}")) },
                                    onClick = {},
                                    enabled = false,
                                )
                                Row(Modifier.padding(horizontal = 8.dp)) {
                                    listOf(-500L, -100L, 100L, 500L).forEach { step ->
                                        TextButton(onClick = { engine.changeAudioDelay(engine.audioDelayMs + step) }) {
                                            Text(if (step > 0) "+$step" else "$step")
                                        }
                                    }
                                    TextButton(onClick = { engine.changeAudioDelay(0) }, enabled = engine.audioDelayMs != 0L) { Text(tr("Reset")) }
                                }
                                if (otherSources.isNotEmpty()) {
                                    HorizontalDivider()
                                    DropdownMenuItem(
                                        text = { Text(tr("Audio from another source (also streams its video)")) },
                                        onClick = {},
                                        enabled = false,
                                    )
                                    otherSources.forEach { link ->
                                        DropdownMenuItem(
                                            text = { Text(state.labelOf(link)) },
                                            onClick = {
                                                close()
                                                engine.addAudioSource(link.playbackUrl(ahead = true), select = true)
                                            },
                                        )
                                    }
                                }
                            }
                        }
                        if (engine.remote == null && !together.isFollowing) MenuButton(Res.drawable.speed, tr("Speed {0}x", engine.rate), openMenus, focus, tight) { close ->
                            listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f).forEach { rate ->
                                DropdownMenuItem(text = { Text("${rate}x") }, onClick = {
                                    close()
                                    engine.changeRate(rate)
                                })
                            }
                        }
                        MenuButton(
                            Res.drawable.bedtime, tr("Sleep timer"), openMenus, focus, tight,
                            // Only as wide as its icon while it is off, the row is long already
                            label = when (sleepMode) {
                                SleepMode.Off -> null
                                SleepMode.EndOfEpisode -> tr("End of episode")
                                // Read again every time the clock above ticks
                                is SleepMode.At -> now.let { tr("{0} min", sleepMinutesLeft(sleepTimer.remainingMs ?: 0)) }
                            },
                        ) { close -> SleepTimerItems(sleepTimer, sleepMode, close) }
                        if (route.media.type != TvType.Live) MenuButton(Res.drawable.group, tr("Watch together"), openMenus, focus, tight, label = Together.view?.people?.size?.takeIf { it > 1 }?.toString()) { close ->
                            TogetherMenu(together.isFollowing, offer = { Together.offer(roomTitleOf(route.media, playable), engine.timeMs) }, close)
                        }
                        CastButton(cast, openMenus, focus) { device -> state.selectedLink?.let { cast.start(device, castMedia(it), engine.timeMs) } }
                        if (engine.remote == null) ControlButton(Res.drawable.pip, tr("Picture-in-picture (P)")) { enterPip() }
                        Box {
                            DisplayMenu(displays, onPick = { display ->
                                displays = null
                                openMenus.intValue--
                                focus.requestFocus()
                                windowState?.let { state -> scope.launch { Displays.fill(display, state, mainWindow) } }
                            }) {
                                displays = null
                                openMenus.intValue--
                            }
                            ControlButton(if (isFullscreen) Res.drawable.fullscreen_exit else Res.drawable.fullscreen, tr("Fullscreen")) {
                                // A projector or TV that is connected is what the video is for, probably
                                val all = if (isFullscreen || engine.remote != null) emptyList() else Displays.around(mainWindow)
                                if (all.size > 1) {
                                    // Keeps the controls while it asks
                                    if (displays == null) openMenus.intValue++
                                    displays = all
                                } else toggleFullscreen()
                            }
                        }
                    }
                }
            }
        }

        if (engine.hasPicture) LineReviewLayer(review, words) { focus.requestFocus() }

        if (Together.view != null && words.card == null) TogetherNotices(Together.view, Together.notice, isFullscreen, controlsVisible)

        if (asksStillWatching && hasNext) {
            LaunchedEffect(Unit) { focus.requestFocus() }
            StillWatchingPanel(route.playlist[route.index + 1].title, ::goOn) { navigator.back() }
        }
        // Over the controls, which come up right where VLC draws its subtitles
        if (engine.hasPicture) WordLayer(words, engine.videoAspect, settings.subtitleScale, controlsVisible && !searchingSubtitles && !review.isOpen) { focus.requestFocus() }
    }
}

/** Draws the video at its display shape, as large as fits, which fixes non-square pixels and padded streams */
@Composable
fun VideoFrame(engine: VlcEngine) {
    val aspect = engine.videoAspect
    val sharp = rememberSharpPicture()
    // A layer of its own, so a new picture does not draw the controls over it again
    Spacer((if (aspect != null) Modifier.aspectRatio(aspect) else Modifier.fillMaxSize()).graphicsLayer().drawBehind {
        engine.picture?.draw(this, keepShape = aspect == null, sharp)
    })
}

/** Seconds without progress once playing, longer since streams can briefly rebuffer */
private const val STALL_MID_PLAYBACK_SECONDS = 30

private enum class SwipeAxis { None, Seek, Volume }

private class SwipeGesture {
    var axis = SwipeAxis.None
    var amount = 0f
    var startTimeMs = 0L
    var startVolume = 0
    var lastEventAt = 0L

    fun start(timeMs: Long, volume: Int) {
        axis = SwipeAxis.None
        amount = 0f
        startTimeMs = timeMs
        startVolume = volume
    }
}

/** A full trackpad swipe is around 20 to 40 scroll units */
private const val SWIPE_SEEK_MS_PER_UNIT = 1_000f
// Swiping up raises the volume
private const val SWIPE_VOLUME_PER_UNIT = 1f

private val BottomFadeReversed = Brush.verticalGradient(
    listOf(Color.Black.copy(alpha = 0.75f), Color.Transparent)
)

@Composable
private fun ControlButton(icon: DrawableResource, description: String, onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = Modifier.focusProperties { canFocus = false }) {
        Icon(painterResource(icon), description, tint = Color.White, modifier = Modifier.size(26.dp))
    }
}

/** A round see-through button, like the back button over the video */
@Composable
internal fun RoundControl(icon: DrawableResource, description: String, onClick: () -> Unit) {
    Box(
        Modifier.size(44.dp).clip(RoundedCornerShape(50)).background(Color.White.copy(alpha = 0.14f)).focusProperties { canFocus = false }.clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(painterResource(icon), description, tint = Color.White, modifier = Modifier.size(22.dp))
    }
}

/** A thin line across the bottom, thicker under the mouse with the time it points at */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun SeekBar(
    fraction: Float, lengthMs: Long, previews: SeekPreviews?, aspect: Float?, onDrag: (Float) -> Unit, onRelease: () -> Unit,
    /** What is loaded already, drawn a little lighter */
    loaded: List<ClosedFloatingPointRange<Float>> = emptyList(),
) {
    var widthPx by remember { mutableIntStateOf(1) }
    var hoverX by remember { mutableStateOf<Float?>(null) }
    var pressed by remember { mutableStateOf(false) }
    val active = hoverX != null || pressed
    val thickness by animateDpAsState(if (active) 6.dp else 4.dp)
    val enabled = lengthMs > 0
    fun at(x: Float) = (x / widthPx).coerceIn(0f, 1f)
    Box(
        Modifier.fillMaxWidth().height(22.dp)
            .onSizeChanged { widthPx = it.width.coerceAtLeast(1) }
            .onPointerEvent(PointerEventType.Move) { hoverX = it.changes.first().position.x }
            .onPointerEvent(PointerEventType.Exit) { hoverX = null }
            .pointerHoverIcon(if (enabled) PointerIcon.Hand else PointerIcon.Default)
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown()
                    pressed = true
                    onDrag(at(down.position.x))
                    drag(down.id) { change ->
                        hoverX = change.position.x
                        onDrag(at(change.position.x))
                    }
                    pressed = false
                    onRelease()
                }
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(Modifier.fillMaxWidth().height(thickness).clip(RoundedCornerShape(50)).background(Color.White.copy(alpha = 0.25f)).drawBehind {
            loaded.forEach { drawRect(Color.White.copy(alpha = 0.3f), Offset(it.start * size.width, 0f), Size((it.endInclusive - it.start) * size.width, size.height)) }
        }) {
            hoverX?.let { x -> Box(Modifier.fillMaxHeight().fillMaxWidth(at(x)).background(Color.White.copy(alpha = 0.2f))) }
            Box(Modifier.fillMaxHeight().fillMaxWidth(fraction.coerceIn(0f, 1f)).background(MaterialTheme.colorScheme.primary))
        }
        if (active && enabled) {
            val density = LocalDensity.current
            Box(
                Modifier.offset(x = with(density) { (fraction.coerceIn(0f, 1f) * widthPx).toDp() } - 7.dp)
                    .size(14.dp).clip(RoundedCornerShape(50)).background(Color.White)
            )
        }
        val x = hoverX
        val pointedMs = if (x != null && enabled) (at(x) * lengthMs).toLong() else null
        LaunchedEffect(previews, pointedMs) { previews?.point(pointedMs) }
        DisposableEffect(previews) { onDispose { previews?.point(null) } }
        val preview = pointedMs?.let { previews?.pictureAt(it) }
        if (x != null && preview != null) SeekPreviewPicture(preview, aspect, x.coerceIn(0f, widthPx.toFloat()), widthPx, Modifier.align(Alignment.TopStart))
        if (x != null && enabled && (!pressed || preview != null)) {
            val density = LocalDensity.current
            Text(
                formatTime((at(x) * lengthMs).toLong()),
                color = Color.White, style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.offset(x = with(density) { x.toDp() } - 24.dp, y = (-28).dp)
                    .background(Color.Black.copy(alpha = 0.75f), RoundedCornerShape(6.dp)).padding(horizontal = 8.dp, vertical = 3.dp),
            )
        }
    }
}

@Composable
private fun MenuButton(
    icon: DrawableResource,
    description: String,
    openMenus: MutableIntState,
    /** The player's, the keyboard shortcuts work again once the menu closes */
    playerFocus: FocusRequester,
    /** See [Tightness], from 1 on there is no room for the text next to the icon */
    tight: Int,
    /** The text next to the icon, null shows the icon alone */
    label: String? = description.takeIf { tight == 0 },
    content: @Composable (close: () -> Unit) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    // Keeps the controls, and so this menu, shown while it is open
    DisposableEffect(expanded) {
        // Read once: when the menu opens, the cleanup of the closed state runs after expanded already changed
        val open = expanded
        if (open) openMenus.intValue++
        onDispose {
            if (open) {
                openMenus.intValue--
                playerFocus.requestFocus()
            }
        }
    }
    Box(Modifier.padding(horizontal = 3.dp)) {
        Row(
            Modifier.clip(RoundedCornerShape(50)).background(Color.White.copy(alpha = if (expanded) 0.24f else 0.12f))
                .focusProperties { canFocus = false }.clickable(role = Role.Button) { expanded = true }.padding(horizontal = if (tight < 3) 14.dp else 8.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(painterResource(icon), description.takeIf { it != label }, tint = Color.White, modifier = Modifier.size(18.dp))
            label?.let { Text(it, color = Color.White, style = MaterialTheme.typography.labelLarge) }
        }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            content { expanded = false }
        }
    }
}

/** Used when VLC is not installed or the user prefers their own player */
@Composable
private fun ExternalPlayerScreen(
    route: Route.Player,
    viewModel: PlayerViewModel,
    state: PlayerState,
    hasNext: Boolean,
    playNext: () -> Unit,
) {
    val navigator = LocalNavigator.current
    val scope = rememberCoroutineScope()
    val playable = route.playlist[route.index]
    var launched by remember { mutableStateOf<String?>(null) }

    fun launch(link: ExtractorLink) {
        scope.launch {
            VpnGuard.awaitAllowed(Use.Playback)
            val subtitle: File? = state.subtitles.firstOrNull { it.langTag?.startsWith("en") == true }
                ?.let { viewModel.downloadSubtitle(it) }
            launched = if (ExternalPlayer.launch(link.playbackUrl(), playable.title, listOfNotNull(subtitle))) {
                tr("Playing {0} in {1}", state.labelOf(link), ExternalPlayer.detect()?.let { File(it).nameWithoutExtension })
            } else {
                tr("No external player found, install VLC or mpv, or set one in Settings")
            }
        }
    }

    // The link remembered from last time may have expired, which another app would not tell, so only a new one is opened
    val newLink = state.selectedLink?.takeIf { selected -> state.links.any { it.url == selected.url } }
    var opening by remember { mutableStateOf(false) }
    LaunchedEffect(state.isLoadingLinks, newLink) {
        if (launched != null || opening) return@LaunchedEffect
        val link = newLink ?: if (state.isLoadingLinks || state.selectedLink == null) null else viewModel.bestLink()
        if (link != null) {
            opening = true
            // Nobody knows if it plays there
            viewModel.settled(proven = false)
            launch(link)
        }
    }

    Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { navigator.back() }) { Icon(painterResource(Res.drawable.arrow_back), tr("Back")) }
            Text(playable.title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
            if (hasNext) TextButton(onClick = playNext) { Text(tr("Next episode")) }
        }
        if (AppData.settings.value.player == PlayerKind.Internal) VlcMissing()
        if (waitsForVpn()) VpnHoldCard()
        launched?.let { Text(it) }
        if (state.isLoadingLinks) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(tr("Loading links ({0} found)...", state.links.size))
                TextButton(onClick = viewModel::skipLoading) { Text(tr("Skip loading")) }
            }
        }
        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            items(state.links, key = { it.url }) { link ->
                Row(
                    Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(8.dp))
                        .clickable { launch(link) }.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(painterResource(Res.drawable.play), null)
                    Spacer(Modifier.width(12.dp))
                    Text(state.labelOf(link))
                }
            }
        }
    }
}

/** The next episode card shows this long before the end */
private const val NEXT_UP_MS = 30_000L

/** The next episode's links start loading this long before the end */
private const val PREFETCH_MS = 120_000L
