package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.player.SubtitleClock
import com.lagradost.cloudstream4.desktop.player.SubtitleCue
import com.lagradost.cloudstream4.desktop.player.SubtitleCues
import com.lagradost.cloudstream4.desktop.player.VlcEngine
import com.lagradost.cloudstream4.desktop.subtitles.words.WordPlayer
import com.lagradost.cloudstream4.desktop.subtitles.words.WordTargets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext

/** Where the second subtitle goes, away from what the first one shows at the moment */
enum class SecondPlace { Top, Bottom, Middle }

/** The first subtitle is at the bottom but for lines a file puts at the top, for signs or over text in the picture */
fun secondPlace(first: List<SubtitleCue>): SecondPlace = when {
    first.none { it.top } -> SecondPlace.Top
    first.all { it.top } -> SecondPlace.Bottom
    else -> SecondPlace.Middle
}

private data class Moment(
    val timeMs: Long, val running: Boolean, val rate: Float, val cues: SubtitleCues?, val delayMs: Long,
    val first: SubtitleCues?, val firstDelayMs: Long,
)

/**
 * Draws the second subtitle over the video of [engine], in the same box as its [VideoFrame]. Also the first one while it
 * is a translation that is still being made, VLC reads a file only once.
 */
@Composable
fun SecondSubtitleLayer(
    engine: VlcEngine,
    second: SecondSubtitle,
    /** Taken by the controls at the top of the window */
    topInset: Dp = 0.dp,
    first: FirstSubtitle? = null,
    /** Whose words can be clicked, null while the mouse is not in use */
    words: WordPlayer? = null,
) {
    // The TV had it as a file, which VLC shows here as well
    val translated = first?.translation?.takeIf { engine.subtitleFile == null }
    // The TV shows one subtitle, and there is no picture here
    if (second.shown == null && translated == null || engine.remote != null) return
    val settings by AppData.settings.collectAsState()
    // Null for the video's own subtitles, where their lines are is only known to VLC
    val fileCues by produceState<SubtitleCues?>(null, engine.subtitleFile) {
        value = null
        value = engine.subtitleFile?.let { file -> withContext(Dispatchers.IO) { runCatching { SubtitleCues.read(file) }.getOrNull() } }
    }
    val clock = remember(engine) { SubtitleClock() }
    var shown by remember(second) { mutableStateOf(emptyList<SubtitleCue>()) }
    var shownFirst by remember(translated) { mutableStateOf(emptyList<SubtitleCue>()) }
    var place by remember(second) { mutableStateOf(SecondPlace.Top) }
    LaunchedEffect(engine, second, fileCues, translated) {
        snapshotFlow {
            Moment(
                engine.timeMs, engine.isPlaying && !engine.isBuffering, engine.rate, second.shown, second.delayMs,
                translated?.cues ?: fileCues, engine.subtitleDelayMs,
            )
        }.collectLatest { moment ->
            clock.update(moment.timeMs, moment.running, moment.rate, System.nanoTime())
            val cues = moment.cues
            // Sleeps until the next line comes or goes, or VLC gives another time
            while (true) {
                val now = clock.at(System.nanoTime())
                shown = cues?.at(now - moment.delayMs).orEmpty()
                val firstNow = moment.first?.at(now - moment.firstDelayMs).orEmpty()
                shownFirst = if (translated != null) firstNow else emptyList()
                place = secondPlace(firstNow)
                if (!moment.running) awaitCancellation()
                val next = listOfNotNull(
                    cues?.nextChange(now - moment.delayMs)?.plus(moment.delayMs),
                    moment.first?.nextChange(now - moment.firstDelayMs)?.plus(moment.firstDelayMs),
                ).minOrNull() ?: awaitCancellation()
                delay(((next - now) / moment.rate).toLong().coerceAtLeast(5))
            }
        }
    }
    @Composable
    fun Lines(cues: List<SubtitleCue>, at: SecondPlace, words: WordPlayer? = null) =
        SecondSubtitleText(cues.map { it.text }.distinct(), at, engine.videoAspect, settings.subtitleScale, settings.subtitleBackground, topInset, words)
    Lines(shownFirst.filterNot { it.top }, SecondPlace.Bottom)
    Lines(shownFirst.filter { it.top }, SecondPlace.Top)
    Lines(shown, place, words)
}

/** Looks as large as VLC's own text, but still readable in a small picture-in-picture window */
private fun textSize(videoHeight: Float, scale: Int, density: Density): Float =
    maxOf(videoHeight / 18 * scale.coerceIn(10, 500) / 100, with(density) { 13.dp.toPx() })

private fun TextMeasurer.fit(texts: List<AnnotatedString>, video: Size, scale: Int, density: Density): List<TextLayoutResult> {
    var size = textSize(video.height, scale, density)
    val constraints = Constraints(maxWidth = (video.width * 0.9f).toInt().coerceAtLeast(1))
    while (true) {
        val style = TextStyle(
            color = Color.White,
            fontSize = with(density) { size.toSp() },
            lineHeight = with(density) { (size * 1.25f).toSp() },
            textAlign = TextAlign.Center,
            // Arabic and Hebrew lines start at the right, whatever the app's language is
            textDirection = TextDirection.Content,
        )
        val lines = texts.map { measure(it, style, constraints = constraints, density = density) }
        // Stays out of the lower half, which is the first subtitle's
        if (lines.sumOf { it.size.height } <= video.height * 0.42f || size < 6f) return lines
        size *= 0.88f
    }
}

@Composable
fun SecondSubtitleText(texts: List<AnnotatedString>, place: SecondPlace, aspect: Float?, scale: Int, background: Boolean, topInset: Dp, words: WordPlayer? = null) {
    if (texts.isEmpty()) return
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val measurer = rememberTextMeasurer()
        val window = Size(constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat())
        val video = videoSize(window, aspect)
        val lines = remember(texts, video, scale, density) { measurer.fit(texts, video, scale, density) }
        val placed = remember(lines, place, window, topInset) {
            var y = textTop(place, window, video, lines.sumOf { it.size.height }.toFloat(), with(density) { topInset.toPx() })
            lines.map { line -> line to Offset((window.width - line.size.width) / 2, y).also { y += line.size.height } }
        }
        Canvas(Modifier.fillMaxSize()) { placed.forEach { (line, at) -> drawSubtitle(line, at, background) } }
        if (words != null) WordTargets(words, placed)
    }
}

/** The largest size of shape [aspect] that fits, like [VideoFrame] */
internal fun videoSize(window: Size, aspect: Float?): Size = when {
    aspect == null || aspect <= 0 || window.height <= 0 -> window
    window.width / window.height > aspect -> Size(window.height * aspect, window.height)
    else -> Size(window.width, window.width / aspect)
}

/** Where the text of [height] starts in the window, inside the picture */
internal fun textTop(place: SecondPlace, window: Size, video: Size, height: Float, topInset: Float): Float {
    val top = (window.height - video.height) / 2
    val margin = video.height * 0.04f
    return when (place) {
        // Below the controls while they show, but never as low as the first subtitle
        SecondPlace.Top -> maxOf(top + margin, topInset).coerceAtMost(maxOf(top + margin, top + video.height * 0.55f - height))
        SecondPlace.Middle -> top + (video.height - height) / 2
        SecondPlace.Bottom -> top + video.height - margin - height
    }
}

private fun DrawScope.drawSubtitle(line: TextLayoutResult, at: Offset, background: Boolean) {
    val size = line.layoutInput.style.fontSize.toPx()
    if (background) {
        val pad = size * 0.25f
        for (i in 0 until line.lineCount) {
            drawRoundRect(
                Color.Black.copy(alpha = 160 / 255f),
                Offset(at.x + line.getLineLeft(i) - pad, at.y + line.getLineTop(i)),
                Size(line.getLineRight(i) - line.getLineLeft(i) + 2 * pad, line.getLineBottom(i) - line.getLineTop(i)),
                CornerRadius(size * 0.1f),
            )
        }
    }
    drawText(line, Color.Black, at, drawStyle = Stroke(size * 0.14f, join = StrokeJoin.Round))
    drawText(line, Color.White, at, drawStyle = Fill)
}
