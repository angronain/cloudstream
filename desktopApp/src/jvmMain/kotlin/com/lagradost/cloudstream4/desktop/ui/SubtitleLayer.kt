package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.Settings
import com.lagradost.cloudstream4.desktop.player.SubtitleClock
import com.lagradost.cloudstream4.desktop.player.SubtitleCue
import com.lagradost.cloudstream4.desktop.player.SubtitleCues
import com.lagradost.cloudstream4.desktop.player.VlcEngine
import com.lagradost.cloudstream4.desktop.player.text.SubtitleArea
import com.lagradost.cloudstream4.desktop.player.text.SubtitleLook
import com.lagradost.cloudstream4.desktop.player.text.SubtitleRule
import com.lagradost.cloudstream4.desktop.player.text.SubtitleScene
import com.lagradost.cloudstream4.desktop.player.text.SubtitleSetting
import com.lagradost.cloudstream4.desktop.player.text.SubtitleStage
import com.lagradost.cloudstream4.desktop.player.text.Writing
import com.lagradost.cloudstream4.desktop.subtitles.words.WordPlayer
import com.lagradost.cloudstream4.desktop.subtitles.words.WordTargets
import com.lagradost.cloudstream4.desktop.subtitles.words.fileOfTrack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext
import java.io.File

/** Where the second subtitle goes, away from what the first one shows at the moment. [key] is the place on the number keys. */
enum class SecondPlace(internal val key: Int) { Top(8), Bottom(2), Middle(5) }

/** The first subtitle is at the bottom but for lines a file puts at the top, for signs or over text in the picture */
fun secondPlace(first: List<SubtitleCue>): SecondPlace = when {
    first.none { it.top } -> SecondPlace.Top
    first.all { it.top } -> SecondPlace.Bottom
    else -> SecondPlace.Middle
}

/** What decides which lines show, they are only looked up again when it changes or a line comes or goes */
private data class Moment(
    val timeMs: Long, val running: Boolean, val rate: Float, val cues: SubtitleCues?, val delayMs: Long,
    val first: SubtitleCues?, val firstDelayMs: Long,
)

val Settings.subtitleLook: SubtitleLook
    get() = if (subtitleBackground) SubtitleLook.Box else if (subtitleShadow) SubtitleLook.Shadow else SubtitleLook.Outline

/**
 * Draws the subtitles over the video of [engine], in the same box as its [VideoFrame]: the second one, and the first one
 * unless VLC does that, see [SubtitleRule].
 */
@Composable
fun SubtitleLayer(
    engine: VlcEngine,
    second: SecondSubtitle,
    /** Taken by the controls at the top and the bottom of the window */
    topInset: Dp = 0.dp,
    bottomInset: Dp = 0.dp,
    first: FirstSubtitle? = null,
    /** Whose words can be clicked, null while the mouse is not in use */
    words: WordPlayer? = null,
    /** A word of the first one is being looked up, right where it is */
    hidesFirst: Boolean = false,
) {
    // The TV had it as a file, which is shown here as well
    val own = engine.ownLines ?: first?.translation?.takeIf { engine.subtitleFile == null }?.cues
    // The TV shows one subtitle, and there is no picture here
    if (second.shown == null && own == null || engine.remote != null) return
    val settings by AppData.settings.collectAsState()
    // Where the lines of VLC are, null for the video's own subtitles: that is only known to VLC
    val fileOfVlc = engine.subtitleFile.takeIf { own == null }
    val linesOfVlc by produceState<SubtitleCues?>(null, fileOfVlc) {
        value = null
        value = fileOfVlc?.let { file -> withContext(Dispatchers.IO) { runCatching { SubtitleCues.read(file) }.getOrNull() } }
    }
    val firstWriting = remember(own) { Writing.of(own?.texts().orEmpty()) }
    val secondCues = second.shown
    val secondWriting = remember(secondCues) { Writing.of(secondCues?.texts().orEmpty()) }
    val clock = remember(engine) { SubtitleClock() }
    var shown by remember(second) { mutableStateOf(SubtitleScene()) }
    var next by remember(second) { mutableStateOf(SubtitleScene()) }
    LaunchedEffect(engine, second, own, linesOfVlc) {
        snapshotFlow {
            Moment(engine.timeMs, engine.isPlaying && !engine.isBuffering, engine.rate, second.shown, second.delayMs, own ?: linesOfVlc, engine.subtitleDelayMs)
        }.collectLatest { moment ->
            clock.update(moment.timeMs, moment.running, moment.rate, System.nanoTime())
            val cues = moment.cues
            fun at(ms: Long): SubtitleScene {
                val firstNow = moment.first?.at(ms - moment.firstDelayMs).orEmpty()
                return SubtitleScene(if (own != null) firstNow else emptyList(), cues?.at(ms - moment.delayMs).orEmpty(), secondPlace(firstNow).key, firstWriting, secondWriting)
            }
            fun changeAfter(ms: Long) = listOfNotNull(
                cues?.nextChange(ms - moment.delayMs)?.plus(moment.delayMs), moment.first?.nextChange(ms - moment.firstDelayMs)?.plus(moment.firstDelayMs),
            ).minOrNull()
            // Sleeps until the next line comes or goes, or VLC gives another time
            while (true) {
                val now = clock.at(System.nanoTime())
                shown = at(now)
                val change = changeAfter(now)
                // When nothing is shown for a while the line after that is the one to paint
                next = change?.let { ms -> at(ms).takeUnless { it.isEmpty } ?: changeAfter(ms)?.let(::at) } ?: SubtitleScene()
                if (!moment.running || change == null) awaitCancellation()
                delay(((change - now) / moment.rate).toLong().coerceAtLeast(5))
            }
        }
    }
    SubtitleLines(
        if (hidesFirst) shown.copy(first = shown.first.filter { it.top }) else shown, next, engine.videoAspect,
        settings.subtitleScale, settings.subtitleLook, settings.subtitlesInBar, topInset, bottomInset, words,
    )
}

/** Draws [shown] once for each change, not with every picture of the video. [next] is painted ahead. */
@Composable
internal fun SubtitleLines(
    shown: SubtitleScene, next: SubtitleScene, aspect: Float?, scale: Int, look: SubtitleLook, inBar: Boolean, topInset: Dp = 0.dp, bottomInset: Dp = 0.dp, words: WordPlayer? = null,
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val window = Size(constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat())
        val setting = with(density) {
            SubtitleSetting(SubtitleArea(window, videoSize(window, aspect), topInset.toPx(), bottomInset.toPx(), inBar), scale, 13.dp.toPx(), look)
        }
        val stage = remember { SubtitleStage() }
        DisposableEffect(stage) { onDispose { stage.close() } }
        LaunchedEffect(stage, next, setting) { withContext(Dispatchers.Default) { stage.prepare(next, setting) } }
        val items = remember(stage, shown, setting) {
            stage.show(shown, setting)
            stage.items
        }
        // A layer of its own, a new picture of the video does not paint it again
        if (items.isNotEmpty()) Canvas(Modifier.fillMaxSize().graphicsLayer()) {
            if (items === stage.items) drawIntoCanvas { stage.draw(it.nativeCanvas) }
        }
        if (words != null) WordTargets(words, items)
    }
}

/** The largest size of shape [aspect] that fits, like [VideoFrame] */
internal fun videoSize(window: Size, aspect: Float?): Size = when {
    aspect == null || aspect <= 0 || window.height <= 0 -> window
    window.width / window.height > aspect -> Size(window.height * aspect, window.height)
    else -> Size(window.width, window.width / aspect)
}

/**
 * Hands the first subtitle from VLC to the app or back when the setting changes, also while the video is in its small
 * window. VLC opens [files] next to a downloaded video by itself, the app draws those too. And [inside], the text of the
 * track that is on: only with all of its lines, VLC has the ones that are not read yet.
 */
@Composable
internal fun SubtitleDrawerEffect(engine: VlcEngine, files: List<SubtitleFile>, inside: File? = null) {
    val settings by AppData.settings.collectAsState()
    val wanted = settings.appSubtitles
    val drawn = remember(engine) { mutableStateOf(wanted) }
    LaunchedEffect(engine, wanted) {
        if (drawn.value == wanted) return@LaunchedEffect
        drawn.value = wanted
        val file = engine.subtitleFile
        if (file != null) engine.addSubtitleFile(file) else if (!wanted && engine.ownLines != null) engine.selectSubtitle(engine.subtitleTrack)
    }
    val file = if (engine.ownLines != null || engine.subtitleFile != null) null
    else remember(files, engine.subtitleTracks, engine.subtitleTrack) { fileOfTrack(engine.subtitleTracks, engine.subtitleTrack, files) } ?: inside
    LaunchedEffect(engine, wanted, file, engine.subtitleTrack) {
        val track = engine.subtitleTrack
        val lines = SubtitleRule.linesOf(file ?: return@LaunchedEffect) ?: return@LaunchedEffect
        engine.showLines(track, lines)
    }
}
