package com.lagradost.cloudstream4.desktop.subtitles.words

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInParent
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.generated.resources.Res
import com.lagradost.cloudstream4.desktop.generated.resources.bookmark
import com.lagradost.cloudstream4.desktop.generated.resources.bookmark_border
import com.lagradost.cloudstream4.desktop.generated.resources.close
import com.lagradost.cloudstream4.desktop.generated.resources.volume_up
import com.lagradost.cloudstream4.desktop.player.text.SubtitleStage
import com.lagradost.cloudstream4.desktop.ui.videoSize
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.DrawableResource
import org.jetbrains.compose.resources.painterResource
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Where a line of VLC can be clicked. VLC draws it into the picture at the bottom, which is where the buttons of the player
 * come up as soon as the mouse moves. So with the mouse right above those, or on the line where it is higher, the line
 * is shown once more over the buttons, and there every word can be clicked. All in pixels, down from the top.
 */
class LiftedPlace(
    /** The mouse has to be between these for the line to come up */
    val from: Float, val to: Float,
    /** The edge next to the buttons, which the copy starts from */
    val edge: Float,
    /** How high it has to be at least to hide what VLC drew */
    val height: Float,
) {
    companion object {
        /** How VLC 3 places text, measured with version 3.0.23: a line is 7.5% of the picture and the last one ends 3.5% above its edge */
        private const val LINE = 0.075f
        private const val MARGIN = 0.035f

        /**
         * @param controls how much of the window the buttons take at the edge the line is at
         * @param reach how far from there the mouse can be when the line itself is behind the buttons
         */
        fun of(window: Size, video: Size, lines: Int, scale: Int, top: Boolean, controls: Float, reach: Float): LiftedPlace {
            val picture = (window.height - video.height) / 2
            // Distances from the edge of the window
            val near = picture + video.height * MARGIN
            val far = near + video.height * LINE * lines * scale.coerceIn(10, 500) / 100
            val edge = maxOf(near, controls)
            val end = maxOf(far, edge + reach).coerceAtMost(window.height / 2)
            fun down(distance: Float) = if (top) distance else window.height - distance
            return LiftedPlace(minOf(down(edge), down(end)), maxOf(down(edge), down(end)), down(edge), (far - edge).coerceAtLeast(0f))
        }
    }
}

/** What the player shows over the video for looking up words: nothing, until the mouse is on a line or a word was clicked */
@Composable
fun WordLayer(player: WordPlayer, aspect: Float?, scale: Int, controlsVisible: Boolean, onDone: () -> Unit) {
    if (!player.isOn) return
    val card = player.card
    if (card != null) {
        val saved = player.library?.savedWords?.collectAsState()?.value.orEmpty()
        val key = remember(card) { card.toSave(null, null, 0, 0)?.key }
        Box(Modifier.fillMaxSize().padding(bottom = CONTROLS + 10.dp, top = 84.dp, start = 24.dp, end = 24.dp), contentAlignment = Alignment.BottomCenter) {
            WordCardView(card, key?.let { it in saved }, player::choose, player::choose, player::toggleSaved) {
                player.close()
                onDone()
            }
        }
        return
    }
    // What the app draws has its words where they are, see [WordTargets]
    if (!controlsVisible || player.isFirstOurs) return
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val window = Size(constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat())
        // The last one stays while the mouse is on it, until there is another
        var held by remember { mutableStateOf<WordLine?>(null) }
        var bounds by remember { mutableStateOf<Rect?>(null) }
        val now by remember(player) { derivedStateOf { player.firstLine() } }
        val line = now ?: held ?: return@BoxWithConstraints
        val place = with(density) {
            LiftedPlace.of(window, videoSize(window, aspect), line.text.count { it == '\n' } + 1, scale, line.top, (if (line.top) TITLE else CONTROLS).toPx(), 56.dp.toPx())
        }
        val pointer = player.pointer
        val margin = with(density) { 14.dp.toPx() }
        val isOver = pointer != null && (
            pointer.y in place.from..place.to && abs(pointer.x - window.width / 2) < window.width * 0.36f || bounds?.inflate(margin)?.contains(pointer) == true
        )
        LaunchedEffect(isOver, now) {
            if (!isOver) bounds = null
            held = if (!isOver) null else now ?: held
        }
        if (!isOver) return@BoxWithConstraints
        val words by produceState(emptyList<LineWord>(), line) { value = player.wordsOf(line.text, isSecond = false) }
        if (words.isEmpty()) return@BoxWithConstraints
        val size = with(density) { (videoSize(window, aspect).height / 18 * scale / 100).toSp() }.value.coerceIn(20f, 34f).sp
        Box(
            Modifier.fillMaxSize().padding(
                top = if (line.top) with(density) { place.edge.toDp() } else 0.dp,
                bottom = if (line.top) 0.dp else with(density) { (window.height - place.edge).toDp() },
            ),
            contentAlignment = if (line.top) Alignment.TopCenter else Alignment.BottomCenter,
        ) {
            Box(
                Modifier.onGloballyPositioned { box ->
                    // Its place in the window of the player
                    bounds = box.boundsInParent().let { if (line.top) it.translate(0f, place.edge) else it }
                }.widthIn(max = with(density) { (window.width * 0.86f).toDp() }).heightIn(min = with(density) { place.height.toDp() })
                    .clip(RoundedCornerShape(12.dp)).background(Color(0xF20E0E12)).padding(horizontal = 20.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                WordLineText(line.text, words, null, TextStyle(color = Color.White, fontSize = size, lineHeight = size * 1.3f), center = true) { player.open(line, words, it, isSecond = false) }
            }
        }
    }
}

/** The buttons under the video, with the seek bar, and the title over it */
internal val CONTROLS = 104.dp
private val TITLE = 88.dp

/** Makes the words of the subtitles clickable right where the app draws them */
@Composable
internal fun WordTargets(
    player: WordPlayer, items: List<SubtitleStage.Item>,
    /** What a double click does besides, only asked for where it does something: a click has to wait for a second one then */
    onDoubleClick: (isSecond: Boolean) -> (() -> Unit)? = { null },
) {
    if (!player.isOn || player.card != null) return
    val density = LocalDensity.current
    items.forEach { item ->
        val text = item.block.text.text
        val words by produceState(emptyList<LineWord>(), text, if (item.isSecond) player.second else player.first) { value = player.wordsOf(text, item.isSecond) }
        words.forEach { word ->
            if (word.span.end > text.length) return@forEach
            item.block.boxes(word.span.start, word.span.end).forEach { box ->
                WordBox(
                    word.span.of(text), Modifier.offset { IntOffset((item.at.x + box.left).roundToInt(), (item.at.y + box.top).roundToInt()) }
                        .size(with(density) { box.width.toDp() }, with(density) { box.height.toDp() }),
                    0.22f, onDoubleClick = onDoubleClick(item.isSecond),
                ) { player.open(WordLine(text, item.cue.startMs), words, word, item.isSecond) }
            }
        }
    }
}

@Composable
private fun WordBox(word: String, modifier: Modifier, highlight: Float, content: @Composable () -> Unit = {}, onDoubleClick: (() -> Unit)? = null, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    Box(
        modifier.clip(RoundedCornerShape(5.dp)).background(if (hovered) Color.White.copy(alpha = highlight) else Color.Transparent)
            .hoverable(interaction).pointerHoverIcon(PointerIcon.Hand)
            .focusProperties { canFocus = false }
            .combinedClickable(interaction, indication = null, onClickLabel = tr("Look up"), role = Role.Button, onDoubleClick = onDoubleClick, onClick = onClick)
            .semantics { contentDescription = word },
    ) { content() }
}

/** [text] with its [words] to click on, the [chosen] one stands out */
@Composable
fun WordLineText(text: String, words: List<LineWord>, chosen: WordSpan?, style: TextStyle, center: Boolean = false, onWord: (LineWord) -> Unit) {
    var start = 0
    val lines = text.split('\n').map { line -> WordSpan(start, start + line.length).also { start = it.end + 1 } }
    Column(horizontalAlignment = if (center) Alignment.CenterHorizontally else Alignment.Start) {
        lines.forEach { line ->
            FlowRow(horizontalArrangement = if (center) Arrangement.Center else Arrangement.Start) {
                var at = line.start
                var before: LineWord? = null
                words.filter { it.span.start >= line.start && it.span.end <= line.end }.forEach { word ->
                    // A click between two words is for the one before, and does not go on to the video
                    if (word.span.start > at) Between(text.substring(at, word.span.start), style, before ?: word, onWord)
                    val isChosen = chosen != null && word.span.start < chosen.end && word.span.end > chosen.start
                    WordBox(word.span.of(text), Modifier, 0.18f, { Text(word.span.of(text), style = style, fontWeight = if (isChosen) FontWeight.Bold else null, color = if (isChosen) Color.White else Color.Unspecified) }) { onWord(word) }
                    at = word.span.end
                    before = word
                }
                if (at < line.end) Between(text.substring(at, line.end), style, before, onWord)
            }
        }
    }
}

/** One piece per space, so the line can break there */
@Composable
private fun Between(text: String, style: TextStyle, word: LineWord?, onWord: (LineWord) -> Unit) {
    val current by rememberUpdatedState(onWord)
    val click = if (word == null) Modifier else Modifier.pointerInput(word) { detectTapGestures { current(word) } }
    text.split(Regex("(?<= )")).filter { it.isNotEmpty() }.forEach { Text(it, click, style = style, softWrap = false) }
}

private val soft = Color.White.copy(alpha = 0.65f)

/** The word and what it means. [isSaved] is null when there is nothing to save */
@Composable
fun WordCardView(card: WordCard, isSaved: Boolean?, onChoice: (WordSpan) -> Unit, onWord: (LineWord) -> Unit, onSave: () -> Unit, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    val canSay by produceState(false, card.word.language) { value = Speech.canSay(card.word.language) }
    val entries = card.meaning?.entries.orEmpty()
    val first = entries.firstOrNull()
    Column(
        Modifier.widthIn(min = 340.dp, max = 500.dp).clip(RoundedCornerShape(18.dp)).background(Color(0xF5101014)).clickable(remember { MutableInteractionSource() }, null, enabled = false) {}
            .padding(start = 22.dp, end = 14.dp, top = 14.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(card.text, Modifier.alignByBaseline(), color = Color.White, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                // With one entry its reading is next to the word, with more each has its own
                if (first != null && entries.size == 1 && isItself(card, first)) Reading(first, card.word.language, card.text, Modifier.alignByBaseline())
            }
            if (canSay) CardButton(Res.drawable.volume_up, tr("Say it")) { scope.launch { Speech.say(card.text, card.word.language) } }
            if (isSaved != null) CardButton(if (isSaved) Res.drawable.bookmark else Res.drawable.bookmark_border, if (isSaved) tr("Remove from your words") else tr("Save to your words"), onSave)
            CardButton(Res.drawable.close, tr("Close"), onClose)
        }
        Column(Modifier.heightIn(max = 260.dp).verticalScroll(rememberScrollState()).padding(end = 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (entries.isEmpty()) Text(tr("Not in the dictionary"), color = soft, style = MaterialTheme.typography.bodyMedium)
            entries.forEach { entry ->
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    if (entries.size > 1 || !isItself(card, entry)) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (!isItself(card, entry)) Text(entry.word, Modifier.alignByBaseline(), color = Color.White, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Reading(entry, card.word.language, card.text, Modifier.alignByBaseline())
                    }
                    entry.meanings.take(if (entries.size > 1) 3 else 5).forEach { meaning ->
                        Text(
                            meaning.text, color = Color.White.copy(alpha = 0.92f), style = MaterialTheme.typography.bodyLarge, maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (meaning.note != null && entry.meanings.size > 1) Text(
                            meaning.note, color = soft, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
        if (card.choices.size > 1) FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            card.choices.take(MAX_CHOICES).forEach { span ->
                val selected = span == card.word.span
                Text(
                    span.of(card.line.text).replace('\n', ' '),
                    Modifier.clip(RoundedCornerShape(50)).background(Color.White.copy(alpha = if (selected) 0.28f else 0.1f)).focusProperties { canFocus = false }
                        .clickable(role = Role.Button) { onChoice(span) }.padding(horizontal = 12.dp, vertical = 5.dp),
                    color = Color.White, style = MaterialTheme.typography.labelLarge,
                )
            }
        }
        WordLineText(card.line.text, card.words, card.word.span, MaterialTheme.typography.bodyMedium.copy(color = soft)) { onWord(it) }
        card.meaning?.source?.let { Text("${it.name}, ${it.licence}", color = Color.White.copy(alpha = 0.4f), style = MaterialTheme.typography.labelSmall) }
    }
}

private const val MAX_CHOICES = 8

private fun isItself(card: WordCard, entry: DictionaryEntry) = WordText.key(card.text).let { it == WordText.key(entry.word) || it == entry.traditional }

/** How it is said, the other characters it is written with, and what kind of word it is */
@Composable
private fun Reading(entry: DictionaryEntry, language: WordLanguage, asWritten: String, modifier: Modifier) {
    val other = entry.traditional?.let { if (asWritten == it) entry.word else it }
    val text = listOfNotNull(entry.shownReading(language), other, kindText(entry)).joinToString("  ")
    if (text.isNotEmpty()) Text(text, modifier, color = soft, style = MaterialTheme.typography.bodyMedium)
}

private fun kindText(entry: DictionaryEntry): String? = when (entry.kind) {
    "n" -> when (entry.gender) {
        "masc" -> tr("masculine noun")
        "fem" -> tr("feminine noun")
        else -> tr("noun")
    }
    "v" -> tr("verb")
    "adj" -> tr("adjective")
    "adv" -> tr("adverb")
    "pn" -> tr("proper name")
    else -> null
}

@Composable
private fun CardButton(icon: DrawableResource, description: String, onClick: () -> Unit) {
    Box(
        Modifier.size(38.dp).clip(RoundedCornerShape(50)).focusProperties { canFocus = false }.clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Icon(painterResource(icon), description, tint = Color.White, modifier = Modifier.size(21.dp)) }
}
