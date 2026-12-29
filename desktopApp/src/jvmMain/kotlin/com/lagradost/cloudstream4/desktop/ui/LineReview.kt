package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.player.SubtitleCue
import com.lagradost.cloudstream4.desktop.player.SubtitleCues
import com.lagradost.cloudstream4.desktop.player.VlcEngine
import com.lagradost.cloudstream4.desktop.player.text.LinePage
import com.lagradost.cloudstream4.desktop.player.text.Reading
import com.lagradost.cloudstream4.desktop.player.text.SubtitleArea
import com.lagradost.cloudstream4.desktop.player.text.SubtitleLook
import com.lagradost.cloudstream4.desktop.player.text.Writing
import com.lagradost.cloudstream4.desktop.subtitles.SaidLine
import com.lagradost.cloudstream4.desktop.subtitles.SaidLines
import com.lagradost.cloudstream4.desktop.subtitles.inside.InsideSubtitles
import com.lagradost.cloudstream4.desktop.subtitles.words.PinyinLines
import com.lagradost.cloudstream4.desktop.subtitles.words.WordLine
import com.lagradost.cloudstream4.desktop.subtitles.words.WordLines
import com.lagradost.cloudstream4.desktop.subtitles.words.WordPlayer
import com.lagradost.cloudstream4.desktop.subtitles.words.WordTargets
import com.lagradost.cloudstream4.desktop.subtitles.words.fileOfTrack
import com.lagradost.cloudstream4.desktop.subtitles.words.pinyinLines
import com.lagradost.cloudstream4.desktop.subtitles.words.wordDictionaries
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/** The video as the last lines need it. All of it as if the person used the buttons, so a room follows. */
internal interface ReviewedVideo {
    val timeMs: Long
    val isPlaying: Boolean
    fun setPaused(paused: Boolean)
    fun seekTo(ms: Long)
}

/** Shows once more what was said, while the video stands. For whoever missed a line. */
@Stable
internal class LineReview(private val video: ReviewedVideo) {
    var isOpen by mutableStateOf(false)
        private set
    /** Null until they were read */
    var lines by mutableStateOf<List<SaidLine>?>(null)
        private set
    /** When the line that is shown starts, a stream may still bring others before it. Null for the last one that was said. */
    private var atMs by mutableStateOf<Long?>(null)
    private var openedAtMs by mutableStateOf(0L)
    private var resumes = false

    val index: Int? get() = lines?.let { SaidLines.last(it, atMs ?: (openedAtMs + LATE_MS)) ?: 0.takeIf { _ -> it.isNotEmpty() } }
    val line: SaidLine? get() = index?.let { lines?.getOrNull(it) }
    val before: SaidLine? get() = index?.let { lines?.getOrNull(it - 1) }

    fun open() {
        if (isOpen) return
        resumes = video.isPlaying
        openedAtMs = video.timeMs
        atMs = null
        lines = null
        isOpen = true
        video.setPaused(true)
    }

    fun show(found: List<SaidLine>) {
        // One that is being read stays, whatever is added around it
        if (atMs == null && lines != null) atMs = line?.startMs
        lines = found
    }

    /** Back to where the video was, it goes on if it did before */
    fun close() {
        if (!isOpen) return
        isOpen = false
        if (resumes) video.setPaused(false)
    }

    /** The video goes on or changes by itself */
    fun forget() {
        isOpen = false
    }

    fun step(by: Int) {
        val lines = lines ?: return
        atMs = lines.getOrNull((index ?: return) + by)?.startMs ?: return
    }

    fun playFromHere() {
        val start = line?.startMs ?: return
        isOpen = false
        // The first sound is a little before the text now and then
        video.seekTo((start - LEAD_MS).coerceAtLeast(0))
        video.setPaused(false)
    }

    /** If the key was for this. Only [KEY] opens it, see the player for when it can */
    fun onKey(key: Key): Boolean {
        if (!isOpen) return false
        when (key) {
            KEY, Key.Escape, Key.Spacebar, Key.K -> close()
            Key.DirectionLeft, Key.DirectionUp, Key.J -> step(-1)
            Key.DirectionRight, Key.DirectionDown, Key.L -> step(1)
            Key.Enter, Key.NumPadEnter -> playFromHere()
            else -> return false
        }
        return true
    }

    companion object {
        val KEY = Key.R
        const val KEY_NAME = "R"
        private const val LEAD_MS = 150L
        /** The player says a few times a second where it is, so a line that just came may still be ahead of that */
        private const val LATE_MS = 200L
    }
}

/**
 * Reads the lines of both subtitles while it is open, also of a first one that VLC draws. [onNothing] when there is no text
 * to show, the video then goes on.
 */
@Composable
internal fun rememberLineReview(
    engine: VlcEngine, video: String, first: FirstSubtitle, second: SecondSubtitle, files: List<SubtitleFile>, inside: InsideSubtitles?, onNothing: () -> Unit,
): LineReview {
    val review = remember(engine) {
        LineReview(object : ReviewedVideo {
            override val timeMs get() = engine.timeMs
            override val isPlaying get() = engine.isPlaying
            override fun setPaused(paused: Boolean) = engine.setPaused(paused)
            override fun seekTo(ms: Long) = engine.seekTo(ms)
        })
    }
    val currentOnNothing by rememberUpdatedState(onNothing)
    LaunchedEffect(video, engine.remote != null) { review.forget() }
    if (!review.isOpen) return review
    val own = engine.ownLines ?: first.translation?.cues
    val others = second.shown
    LaunchedEffect(review, own, others, engine.subtitleFile, engine.subtitleTrack) {
        suspend fun show(cues: SubtitleCues?) {
            val lines = withContext(Dispatchers.Default) { SaidLines.of(cues, engine.subtitleDelayMs, others, second.delayMs) }
            if (lines.isNotEmpty()) review.show(lines)
        }
        val file = engine.subtitleFile ?: fileOfTrack(engine.subtitleTracks, engine.subtitleTrack, files)
        suspend fun read(from: File) = withContext(Dispatchers.IO) { runCatching { WordLines.read(from).cues }.onFailure { logError(it) }.getOrNull() }
        if (own != null) show(own)
        else if (file != null) show(read(file))
        else {
            val track = engine.subtitleTracks.firstOrNull { it.id == engine.subtitleTrack && it.id >= 0 && !it.isPicture }
            // What the second one says is better than nothing while the first one is read
            if (track == null) show(null)
            else withTimeoutOrNull(READ_MS) { inside?.growing(track.id, engine.subtitleTracks, mayFollow = false)?.firstOrNull() }.let { found ->
                show(found?.let { read(it) })
                if (found != null) inside?.growing(track.id, engine.subtitleTracks, mayFollow = false)?.collect { show(read(it)) }
            }
        }
        if (review.lines == null) {
            review.close()
            currentOnNothing()
        }
    }
    LaunchedEffect(review) {
        // Media keys, a phone or the others in a room go on playing too. Pausing takes a moment, and some live streams cannot.
        withTimeoutOrNull(2_000) { snapshotFlow { engine.isPlaying }.first { !it } } ?: return@LaunchedEffect
        snapshotFlow { engine.isPlaying }.first { it }
        review.forget()
    }
    return review
}

private const val READ_MS = 5_000L

/** The line in the middle over the darker picture, with the one before it. [words] are looked up as in the subtitles. */
@Composable
internal fun LineReviewLayer(review: LineReview, words: WordPlayer?, onDone: () -> Unit) {
    AnimatedVisibility(review.isOpen, Modifier.fillMaxSize(), fadeIn(), fadeOut()) {
        val settings by AppData.settings.collectAsState()
        val dictionaries by wordDictionaries.installed.collectAsState()
        val pinyin = remember(settings.pinyin, dictionaries) { pinyinLines.takeIf { settings.pinyin } }
        LineReviewPage(review, words, pinyin, settings.subtitleScale, settings.subtitleLook, onDone)
    }
}

@Composable
internal fun LineReviewPage(review: LineReview, words: WordPlayer?, pinyin: PinyinLines?, scale: Int, look: SubtitleLook, onDone: () -> Unit) {
    // While it fades out it still shows what it did
    val line = review.line
    val before = review.before
    val kinds = remember(review.lines) {
        fun of(text: (SaidLine) -> AnnotatedString?) = review.lines.orEmpty().let { lines ->
            fun texts() = lines.asSequence().mapNotNull { text(it)?.text }
            Writing.of(texts()) to PinyinLines.isFor(texts())
        }
        of { it.first } to of { it.second }
    }
    if (words != null && review.isOpen) DisposableEffect(words) {
        words.reads = { isSecond -> review.line?.let { line -> (if (isSecond) line.second else line.first)?.let { WordLine(it.text, line.startMs) } } }
        onDispose { words.reads = null }
    }
    BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.72f)).clickable(remember { MutableInteractionSource() }, null, onClickLabel = tr("Close")) {
        if (words?.close() != true) review.close()
        onDone()
    }) {
        val window = Size(constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat())
        val smallest = with(LocalDensity.current) { 18.dp.toPx() }
        // Kept until the next one is painted
        var shown by remember { mutableStateOf<LinePage?>(null) }
        DisposableEffect(Unit) { onDispose { shown?.close() } }
        LaunchedEffect(line, before, window, scale, look, pinyin, kinds) {
            line ?: return@LaunchedEffect
            // Nobody else closes what is made here
            val made = withContext(Dispatchers.IO + NonCancellable) {
                fun part(text: AnnotatedString, startMs: Long, isSecond: Boolean, scale: Float, strength: Float = 1f, space: Float = 0.5f): LinePage.Line {
                    val (writing, isChinese) = if (isSecond) kinds.second else kinds.first
                    val readings = if (pinyin != null && isChinese) runCatching { pinyin.of(text.text) }.onFailure { logError(it) }.getOrDefault(emptyList()) else emptyList<Reading>()
                    return LinePage.Line(SubtitleCue(startMs, line.endMs, text), isSecond, writing, readings, scale, strength, space)
                }
                val parts = listOfNotNull(
                    before?.let { it.first ?: it.second }?.let { part(it, before.startMs, before.first == null, 0.55f, 0.6f) },
                    line.first?.let { part(it, line.startMs, false, 1f, space = 0.7f) },
                    line.second?.let { part(it, line.startMs, true, if (line.first == null) 1f else 0.7f, space = if (line.first == null) 0.7f else 0.35f) },
                )
                LinePage(parts, window, SubtitleArea.textSize(window, (scale * LARGER).toInt().coerceIn(120, 220), smallest), look)
            }
            val last = shown
            shown = made
            last?.close()
        }
        // The card with a word is at the bottom
        val middle by animateFloatAsState(if (words?.card != null) 0.27f else 0.47f)
        shown?.let { page ->
            val top = (window.height * middle - page.height / 2).coerceAtLeast(window.height * 0.04f)
            Canvas(Modifier.fillMaxSize()) { drawIntoCanvas { page.draw(it.nativeCanvas, top) } }
            if (words != null) WordTargets(words, remember(page, top) { page.itemsAt(top) })
        }
        if (line != null && words?.card == null) Row(Modifier.align(Alignment.BottomCenter).padding(bottom = 34.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
            Text(formatTime(line.startMs), Modifier.padding(end = 8.dp), color = Color.White.copy(alpha = 0.6f), style = MaterialTheme.typography.labelLarge)
            KeyPill("←", tr("Earlier"), before != null) { review.step(-1) }
            KeyPill("→", tr("Later"), review.index != review.lines?.lastIndex) { review.step(1) }
            KeyPill("↵", tr("Play from here")) {
                review.playFromHere()
                onDone()
            }
            KeyPill(tr("Esc"), tr("Back")) {
                review.close()
                onDone()
            }
        }
    }
}

/** A button that says its key */
@Composable
private fun KeyPill(key: String, text: String, enabled: Boolean = true, onClick: () -> Unit) {
    val strength = if (enabled) 1f else 0.35f
    Row(
        Modifier.clip(RoundedCornerShape(50)).background(Color.White.copy(alpha = 0.12f * strength)).focusProperties { canFocus = false }
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick).padding(horizontal = 14.dp, vertical = 9.dp),
        Arrangement.spacedBy(7.dp), Alignment.CenterVertically,
    ) {
        Text(key, color = Color.White.copy(alpha = 0.6f * strength), style = MaterialTheme.typography.labelLarge)
        Text(text, color = Color.White.copy(alpha = strength), style = MaterialTheme.typography.labelLarge)
    }
}

/** Larger than the subtitles are, someone reads it with care */
private const val LARGER = 1.45f
