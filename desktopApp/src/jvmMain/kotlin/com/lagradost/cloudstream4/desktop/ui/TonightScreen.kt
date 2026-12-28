package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream4.desktop.data.Answer
import com.lagradost.cloudstream4.desktop.data.Evening
import com.lagradost.cloudstream4.desktop.data.EveningStep
import com.lagradost.cloudstream4.desktop.data.PoolTitle
import com.lagradost.cloudstream4.desktop.data.Suggestion
import com.lagradost.cloudstream4.desktop.data.TmdbTitle
import com.lagradost.cloudstream4.desktop.data.TonightRules
import com.lagradost.cloudstream4.desktop.data.Viewer
import com.lagradost.cloudstream4.desktop.data.Wish
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.generated.resources.Res
import com.lagradost.cloudstream4.desktop.generated.resources.check
import com.lagradost.cloudstream4.desktop.generated.resources.close
import com.lagradost.cloudstream4.desktop.generated.resources.open_in_new
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.DrawableResource
import org.jetbrains.compose.resources.painterResource

/** Decides what to watch, alone or with others: the wishes, then one title at a time, then what it became */
@Composable
fun TonightScreen(viewModel: TonightViewModel) {
    val state by viewModel.state.collectAsState()
    LaunchedEffect(Unit) { viewModel.opened() }
    when {
        state.isLooking -> LoadingBox(tr("Looking for something…"))
        state.isOffline -> MessageBox(tr("TMDB does not answer"), tr("Check your internet connection and try again."), action = tr("Try again") to { viewModel.find() })
        else -> when (state.evening.step) {
            EveningStep.Wishes -> WishStep(state, viewModel)
            EveningStep.Choosing -> Choosing(state, viewModel)
            EveningStep.Voting -> Voting(state, viewModel)
            EveningStep.Decided -> Decided(state, viewModel)
        }
    }
}

// What is said about a title

private fun part(wish: Wish): String = wish.parts().firstOrNull()?.title.orEmpty()

/** A few names, and how many more there are */
private fun names(viewers: List<Viewer>): String =
    if (viewers.size <= 3) viewers.joinToString(", ") { it.name } else tr("{0} and {1} others", viewers.take(2).joinToString(", ") { it.name }, viewers.size - 2)

/** Why a title is suggested, in a line: for whom it fits and what each one gives up. Never what somebody watched, unless they are alone */
internal fun suggestionReason(evening: Evening, card: Suggestion): String {
    if (!evening.together) {
        val id = evening.viewers.first().id
        val gets = card.gets[id].orEmpty().joinToString(", ", transform = ::part)
        val misses = card.givesUp[id].orEmpty().joinToString(", ", transform = ::part)
        return listOfNotNull(
            gets.ifEmpty { null }, misses.ifEmpty { null }?.let { tr("without: {0}", it) }, card.because?.takeIf { it != evening.viewers.first().wish.like }?.let { tr("Because you watched {0}", it) },
        ).joinToString("  ·  ").ifEmpty { tr("Well rated by many") }
    }
    val asking = evening.viewers.filter { it.id in card.gets }
    val missing = asking.filter { !card.givesUp[it.id].isNullOrEmpty() }
    val fine = asking - missing.toSet()
    return when {
        asking.isEmpty() -> tr("Well rated by many")
        missing.isEmpty() -> if (asking.size == evening.viewers.size) tr("Fits everyone") else tr("Fits {0}", names(asking))
        else -> listOfNotNull(
            fine.takeIf { it.isNotEmpty() }?.let { tr("Fits {0}", names(it)) },
            // The one who gives up the most first
            missing.sortedByDescending { card.givesUp.getValue(it.id).size - card.gets.getValue(it.id).size }.joinToString("  ·  ") { tr("{0} goes without: {1}", it.name, card.givesUp.getValue(it.id).joinToString(", ", transform = ::part)) },
        ).joinToString("  ·  ")
    }
}

/** Not how long the episodes of a show are, TMDB often only knows it of the last one, which can be twice as long */
internal fun facts(title: TmdbTitle, minutes: Int?, rating: Double): String = listOfNotNull(
    title.year?.toString(), if (title.movie) null else tr("TV show"), minutes?.takeIf { title.movie }?.let { if (it >= 60) "${it / 60} h ${it % 60} min" else "$it min" },
    rating.takeIf { it > 0 }?.let { "★ " + String.format("%.1f", it) },
).joinToString("  ·  ")

/** Wishes that do not go together, and what was done about it */
internal fun conflictText(state: TonightState): String? = state.conflict?.let { conflict ->
    val viewer = state.evening.viewer(conflict.viewer)?.name.orEmpty()
    val other = state.evening.viewer(conflict.other)?.name.orEmpty()
    val instead = conflict.instead
    if (instead == null) tr("{0} wants: {1}. It is a hard no for {2}, so it is left out.", viewer, part(conflict.wants), other)
    // It can start with a language, which French writes small
    else (
        state.turnOf?.let { tr("{0} for {1} and {2} for {3} hardly go together, so you take turns. This one is for {4}.", part(conflict.wants), viewer, part(instead), other, it.name) }
            ?: tr("{0} for {1} and {2} for {3} hardly go together. These come closest.", part(conflict.wants), viewer, part(instead), other)
        ).replaceFirstChar { it.uppercase() }
}

// One title at a time

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Choosing(state: TonightState, viewModel: TonightViewModel) {
    val evening = state.evening
    val focus = remember { FocusRequester() }
    // A link that was clicked can be gone after it, and the focus with it. Whoever went elsewhere with Tab stays there
    var hasFocus by remember { mutableStateOf(false) }
    LaunchedEffect(state) {
        // It is only gone once this was drawn
        repeat(2) { withFrameNanos { } }
        if (!hasFocus) focus.requestFocus()
    }
    BoxWithConstraints(Modifier.fillMaxSize().onFocusChanged { hasFocus = it.hasFocus }.onPreviewKeyEvent { onKey(it, viewModel) }.focusRequester(focus).focusable()) {
        // All of it fits in the smallest window
        val compact = maxHeight < 560.dp
        val posterHeight = if (compact) 200.dp else (maxHeight * 0.46f).coerceIn(230.dp, 420.dp)
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 40.dp).padding(top = if (compact) 4.dp else 12.dp, bottom = if (compact) 8.dp else 24.dp).widthIn(max = 1000.dp),
            verticalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 16.dp),
        ) {
            if (evening.together) Turns(evening, viewModel)
            Wishes(state, viewModel)
            val card = state.card
            if (card == null && state.isFilling) Box(Modifier.fillMaxWidth().height(posterHeight)) { LoadingBox(tr("Looking for something…")) }
            else if (card == null) NothingLeft(state, viewModel)
            else {
                Row(horizontalArrangement = Arrangement.spacedBy(28.dp)) {
                    OpenablePoster(card.title, posterHeight)
                    Column(Modifier.weight(1f).heightIn(min = posterHeight), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        About(card, suggestionReason(evening, card))
                        Spacer(Modifier.weight(1f))
                        Answers(viewModel::answer)
                        AfterLine(state, viewModel)
                    }
                }
                if (state.upNext.isNotEmpty()) UpNext(state.upNext, if (compact) 46.dp else 64.dp)
            }
            if (card != null || state.shortlist.isNotEmpty()) Shortlist(state, viewModel, if (compact) 36.dp else 44.dp)
        }
    }
}

/** 1, 2, 3 or the arrows for No, Maybe and Yes, and Cmd or Ctrl with Z to take one back */
private fun onKey(event: KeyEvent, viewModel: TonightViewModel): Boolean {
    if (event.key == Key.Z && (event.isMetaPressed || event.isCtrlPressed)) {
        if (event.type == KeyEventType.KeyDown) viewModel.undo()
        return true
    }
    val answer = answerFor(event.key) ?: return false
    if (event.isMetaPressed || event.isCtrlPressed) return false
    if (event.type == KeyEventType.KeyDown) viewModel.answer(answer)
    return true
}

internal fun answerFor(key: Key): Answer? = when (key) {
    Key.One, Key.NumPad1, Key.DirectionLeft -> Answer.No
    Key.Two, Key.NumPad2, Key.DirectionDown -> Answer.Maybe
    Key.Three, Key.NumPad3, Key.DirectionRight -> Answer.Yes
    else -> null
}

/** Everybody by their initial, with what they said to this title. The one whose turn it is has their name next to it */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Turns(evening: Evening, viewModel: TonightViewModel) {
    val initials = remember(evening.viewers) { TonightRules.initials(evening.viewers) }
    val turn = evening.turn
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp), itemVerticalAlignment = Alignment.CenterVertically) {
        evening.viewers.forEachIndexed { index, viewer ->
            val isTurn = viewer.id == turn?.id
            val answer = if (evening.step == EveningStep.Voting) null else evening.current?.let { evening.answer(viewer.id, it) }
            val isDone = answer != null || viewer.id in evening.votes
            val content = MaterialTheme.colorScheme.onBackground
            Row(
                Modifier.clip(RoundedCornerShape(50)).background(if (isTurn) content.copy(alpha = 0.12f) else Color.Transparent)
                    .clickable(!isDone && !isTurn, role = Role.Button) { viewModel.callOn(viewer.id) }.padding(4.dp)
                    .semantics(mergeDescendants = true) { contentDescription = if (isTurn) tr("{0}, your turn", viewer.name) else viewer.name },
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box {
                    Initial(initials.getValue(viewer.id), index, 32.dp, faded = !isTurn && !isDone)
                    if (isDone) Mark(answer, Modifier.align(Alignment.BottomEnd))
                }
                if (isTurn) Text(tr("{0}, your turn", viewer.name), Modifier.padding(end = 12.dp).clearAndSetSemantics {}, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1)
            }
        }
    }
}

@Composable
private fun Mark(answer: Answer?, modifier: Modifier) = Box(
    modifier.size(14.dp).clip(CircleShape).background(MaterialTheme.colorScheme.onBackground), contentAlignment = Alignment.Center,
) {
    val color = MaterialTheme.colorScheme.background
    if (answer == Answer.Maybe) Box(Modifier.size(6.dp, 2.dp).background(color)) else Icon(painterResource(if (answer == Answer.No) Res.drawable.close else Res.drawable.check), null, Modifier.size(9.dp), tint = color)
}

/** What was asked for: alone all of it, in a group only that of whose turn it is, five wishes at once are a wall of words */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Wishes(state: TonightState, viewModel: TonightViewModel) {
    val viewer = state.evening.turn ?: state.evening.viewers.first()
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
            viewer.wish.parts().forEach { part -> WishChip(part.title) { viewModel.withdraw(viewer.id, wish = part.without) } }
            viewer.never.parts().forEach { part -> WishChip(part.title) { viewModel.withdraw(viewer.id, never = part.without) } }
            val isEmpty = viewer.wish.isEmpty && viewer.never.isNothing
            QuietLink(if (isEmpty) tr("Say what you feel like") else tr("Change"), Modifier.offset(x = if (isEmpty) (-8).dp else 0.dp)) { viewModel.changeWishes(viewer.id) }
        }
        // One line at most, the most important one
        val note = when {
            state.hidden.isNotEmpty() -> if (state.evening.together) tr("Left out, someone here never wants it: {0}", state.hidden.joinToString(", ")) else tr("Hidden in this profile: {0}", state.hidden.joinToString(", "))
            state.conflict != null -> conflictText(state)
            state.unused.isNotEmpty() -> tr("Not used, as nothing is known about it: {0}", state.unused.joinToString(", "))
            else -> null
        }
        note?.let { Note(it) }
    }
}

@Composable
internal fun QuietLink(text: String, modifier: Modifier = Modifier, onClick: () -> Unit) = Text(
    text, modifier.clip(RoundedCornerShape(50)).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 8.dp, vertical = 6.dp),
    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, maxLines = 1,
)

/** Opens the page of the title, to know more before deciding or to simply watch it */
@Composable
private fun OpenablePoster(title: TmdbTitle, height: Dp) {
    val open = rememberOpen(title)
    AnimatedContent(title, transitionSpec = { fadeIn(tween(220)) togetherWith fadeOut(tween(160)) }, contentKey = { it.key }) { shown ->
        Box(Modifier.height(height).aspectRatio(2f / 3f).clip(RoundedCornerShape(16.dp)).clickable(onClickLabel = tr("Open page"), role = Role.Button) { open.run() }) {
            RemoteImage(shown.posterUrl, Modifier.fillMaxSize(), contentDescription = shown.name)
            if (open.busy) Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.5f)), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = Color.White) }
        }
    }
}

private class Open(val busy: Boolean, val run: () -> Unit)

@Composable
private fun rememberOpen(title: TmdbTitle): Open {
    val navigator = LocalNavigator.current
    val scope = rememberCoroutineScope()
    var busy by remember(title.key) { mutableStateOf(false) }
    return Open(busy) {
        if (!busy) {
            busy = true
            scope.launch {
                openOnDefaultSource(title.name, title.year, navigator)
                busy = false
            }
        }
    }
}

@Composable
private fun About(card: Suggestion, reason: String) {
    var about by remember(card.title.key) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            card.title.name, Modifier.semantics { heading(); liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis,
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Note(facts(card.title, card.minutes, card.rating))
            // Even the first lines of an overview can give something away
            if (card.overview != null && !about) QuietLink(tr("What is it about?")) { about = true }
        }
        Text(reason, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (about) Note(card.overview.orEmpty())
    }
}

@Composable
private fun Answers(onAnswer: (Answer) -> Unit) = Row(Modifier.widthIn(max = 460.dp).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
    val content = MaterialTheme.colorScheme.onBackground
    AnswerPill(tr("No"), Res.drawable.close, content.copy(alpha = 0.08f), content, Modifier.weight(1f)) { onAnswer(Answer.No) }
    AnswerPill(tr("Maybe"), null, content.copy(alpha = 0.08f), content, Modifier.weight(1f)) { onAnswer(Answer.Maybe) }
    AnswerPill(tr("Yes"), Res.drawable.check, content, MaterialTheme.colorScheme.background, Modifier.weight(1f)) { onAnswer(Answer.Yes) }
}

@Composable
private fun AnswerPill(text: String, icon: DrawableResource?, background: Color, color: Color, modifier: Modifier, onClick: () -> Unit) = Row(
    modifier.height(52.dp).clip(RoundedCornerShape(50)).background(background).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 12.dp),
    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
) {
    if (icon != null) Icon(painterResource(icon), null, Modifier.size(18.dp), tint = color)
    Text(text, color = color, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1)
}

/** What can be done about the last answer. Its place is always kept, so the buttons above it do not move */
@Composable
private fun AfterLine(state: TonightState, viewModel: TonightViewModel) = Row(
    Modifier.height(32.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
) {
    val after = state.after ?: return@Row if (state.evening.answers.isEmpty()) Note(tr("The keys 1, 2 and 3 work too")) else Unit
    val said = when (after.answer) {
        Answer.No -> tr("No")
        Answer.Maybe -> tr("Maybe")
        Answer.Yes -> tr("Yes")
    }
    val text = when (after.step) {
        AfterAnswer.Step.Offered -> "${after.title.title.title.name}: $said"
        AfterAnswer.Step.Again -> if (state.evening.together) tr("{0}, would you watch it again?", after.viewer.name) else tr("Would you watch it again?")
        AfterAnswer.Step.NeverAgain -> tr("It will not be suggested again")
        AfterAnswer.Step.Seen -> tr("Marked as seen")
    }
    Text(
        text, Modifier.weight(1f, fill = false).semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
    )
    when (after.step) {
        AfterAnswer.Step.Offered -> {
            if (after.canLast && after.answer == Answer.No) QuietLink(tr("Never suggest it")) { viewModel.neverSuggest() }
            // A guest has nothing to save it in, it only matters when they would have watched it
            if (after.canLast || after.answer != Answer.No) QuietLink(tr("Already seen")) { viewModel.seenIt() }
        }
        AfterAnswer.Step.Again -> {
            QuietLink(tr("Yes")) { viewModel.seenAndAgain(true) }
            QuietLink(tr("No")) { viewModel.seenAndAgain(false) }
        }
        else -> Unit
    }
    QuietLink(tr("Undo")) { viewModel.undo() }
}

/** The next titles, which move to their new place with each answer */
@Composable
private fun UpNext(titles: List<PoolTitle>, width: Dp) = Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
    Text(tr("Up next"), Modifier.width(96.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelLarge)
    LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp), userScrollEnabled = false) {
        items(titles, key = { it.key }) { title -> SmallPoster(title.title.title, width, Modifier.animateItem()) }
    }
}

@Composable
private fun SmallPoster(title: TmdbTitle, width: Dp, modifier: Modifier = Modifier) =
    RemoteImage(title.posterUrl, modifier.width(width).aspectRatio(2f / 3f).clip(RoundedCornerShape(8.dp)), contentDescription = title.name)

/** What nobody said No to, and how to come to an end */
@Composable
private fun Shortlist(state: TonightState, viewModel: TonightViewModel, width: Dp) = Row(
    Modifier.heightIn(min = width * 1.5f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp),
) {
    val evening = state.evening
    val shortlist = state.shortlist
    Text(tr("Shortlist"), Modifier.width(96.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelLarge)
    val refuses = if (evening.together) TonightRules.refuses(evening) else null
    if (shortlist.isEmpty()) Note(
        if (refuses != null) tr("{0} said No to the last five.", refuses.name) else if (evening.together) tr("What nobody says No to ends up here.") else tr("What you do not say No to ends up here."),
        Modifier.weight(1f, fill = false),
    )
    else Row(Modifier.weight(1f, fill = false), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        shortlist.take(TonightRules.MOST_VOTED).forEach { title ->
            Box(Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClickLabel = tr("Watch this"), role = Role.Button) { viewModel.take(title.key) }) {
                SmallPoster(title.title.title, width)
                if (evening.together && evening.isAgreed(title.key)) Mark(Answer.Yes, Modifier.align(Alignment.BottomEnd).padding(2.dp))
            }
        }
    }
    if (refuses != null && shortlist.isEmpty()) QuietLink(tr("Change what {0} wants", refuses.name)) { viewModel.changeWishes(refuses.id) }
    if (evening.together && shortlist.size > 1) SolidPill(tr("Vote")) { viewModel.startVote() }
    if (state.card != null || shortlist.isNotEmpty()) QuietLink(if (evening.together) tr("Pick for us") else tr("Pick for me")) { viewModel.pickForUs() }
}

@Composable
private fun NothingLeft(state: TonightState, viewModel: TonightViewModel) {
    val isEmpty = state.pool.titles.isEmpty()
    MessageBox(
        if (isEmpty) tr("Nothing fits that") else tr("That was everything that fits"),
        if (isEmpty) tr("Take something out of your wish, or try something else.") else tr("Choose from the shortlist, or change what you want."),
        Modifier.fillMaxWidth().padding(vertical = 32.dp), tr("Change") to { viewModel.changeWishes() },
    )
}

// The end

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Voting(state: TonightState, viewModel: TonightViewModel) {
    val evening = state.evening
    val ballot = remember(evening.answers) { TonightRules.ballot(evening) }.mapNotNull(state.pool::title)
    val initials = remember(evening.viewers) { TonightRules.initials(evening.viewers) }
    BoxWithConstraints(Modifier.fillMaxSize()) { Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 40.dp).padding(top = 12.dp, bottom = 32.dp).widthIn(max = 1000.dp),
        verticalArrangement = Arrangement.spacedBy(if (this@BoxWithConstraints.maxHeight < 560.dp) 12.dp else 20.dp),
    ) {
        val posterWidth = if (this@BoxWithConstraints.maxHeight < 560.dp) 108.dp else 140.dp
        Turns(evening, viewModel)
        Text(tr("Which one would you like the most?"), Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            ballot.forEach { title ->
                Column(Modifier.width(posterWidth)) {
                    PosterCard(title.title.title.name, title.title.title.posterUrl, null, subtitle = facts(title.title.title, title.minutes, 0.0)) { viewModel.vote(title.key) }
                    Row(Modifier.height(26.dp).padding(start = 4.dp, top = 4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        evening.viewers.forEachIndexed { index, viewer -> if (evening.votes[viewer.id] == title.key) Initial(initials.getValue(viewer.id), index, 22.dp) }
                    }
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlineChip(tr("Skip")) { viewModel.vote(null) }
            OutlineChip(tr("Pick for us")) { viewModel.pickForUs() }
            QuietLink(tr("Back to the titles")) { viewModel.backToChoosing() }
        }
    } }
}

@Composable
private fun Decided(state: TonightState, viewModel: TonightViewModel) {
    val card = state.card ?: return NothingLeft(state, viewModel)
    val evening = state.evening
    val open = rememberOpen(card.title)
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val posterHeight = (maxHeight * 0.6f).coerceIn(260.dp, 480.dp)
        Row(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 40.dp, vertical = 24.dp).widthIn(max = 1000.dp),
            horizontalArrangement = Arrangement.spacedBy(32.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            RemoteImage(card.title.posterUrl, Modifier.height(posterHeight).aspectRatio(2f / 3f).clip(RoundedCornerShape(16.dp)), contentDescription = card.title.name)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text(tr("Tonight"), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.titleMedium)
                About(card, suggestionReason(evening, card))
                Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (open.busy) CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 3.dp) else SolidPill(tr("Open"), Res.drawable.open_in_new, open.run)
                    QuietLink(tr("Something else")) { viewModel.backToChoosing() }
                    QuietLink(tr("Start over")) { viewModel.restart() }
                }
            }
        }
    }
}
