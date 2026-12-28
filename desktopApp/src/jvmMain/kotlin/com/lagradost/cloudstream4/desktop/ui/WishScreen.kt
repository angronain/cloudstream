package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ContextMenuItem
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.desktop.data.Candidate
import com.lagradost.cloudstream4.desktop.data.Mood
import com.lagradost.cloudstream4.desktop.data.Profile
import com.lagradost.cloudstream4.desktop.data.Profiles
import com.lagradost.cloudstream4.desktop.data.RecommendationRules
import com.lagradost.cloudstream4.desktop.data.Tmdb
import com.lagradost.cloudstream4.desktop.data.TmdbDetails
import com.lagradost.cloudstream4.desktop.data.Wish
import com.lagradost.cloudstream4.desktop.data.WishLength
import com.lagradost.cloudstream4.desktop.data.WishResult
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.generated.resources.Res
import com.lagradost.cloudstream4.desktop.generated.resources.check
import com.lagradost.cloudstream4.desktop.generated.resources.close
import com.lagradost.cloudstream4.desktop.generated.resources.open_in_new
import com.lagradost.cloudstream4.desktop.generated.resources.refresh
import com.lagradost.cloudstream4.desktop.generated.resources.search
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.painterResource
import java.time.LocalDate

/** "What do you feel like watching?": moods to tap or a wish to type, and then one title instead of a list */
@Composable
fun WishScreen(viewModel: WishViewModel) {
    val state by viewModel.state.collectAsState()
    val profile by Profiles.active.collectAsState()

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val height = maxHeight
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(top = 16.dp, bottom = 32.dp)) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 40.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                if (state.isChoosing) Text(tr("What do you feel like watching?"), style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
                WishField(state, viewModel)
                Understood(state, viewModel)
                if (state.isChoosing) WishChoices(state.wish, profile, viewModel::change)
            }
            val result = state.result
            val shown = state.shown
            when {
                state.isLooking -> LoadingBox(tr("Looking for something…"), Modifier.fillMaxWidth().padding(vertical = 80.dp))
                state.isOffline -> MessageBox(
                    tr("TMDB does not answer"), tr("Check your internet connection and try again."), Modifier.fillMaxWidth(), tr("Try again") to viewModel::find,
                )
                result == null -> Unit
                shown == null -> if (result.hidden.isEmpty() || !result.wish.isEmpty) MessageBox(
                    tr("Nothing fits that"), tr("Take something out of your wish, or try something else."), Modifier.fillMaxWidth(),
                )
                else -> {
                    WishCard(shown, result, state.isOver, (height * 0.68f).coerceIn(340.dp, 620.dp), viewModel)
                    OtherTitles(state.others, viewModel)
                }
            }
        }
    }
}

@Composable
private fun WishField(state: WishState, viewModel: WishViewModel) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { if (state.result == null) focus.requestFocus() }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedTextField(
            value = state.text,
            onValueChange = viewModel::type,
            placeholder = { Text(tr("A short funny film from the 90s, something like Amélie…"), maxLines = 1, overflow = TextOverflow.Ellipsis) },
            singleLine = true,
            shape = RoundedCornerShape(50),
            textStyle = MaterialTheme.typography.titleMedium,
            colors = OutlinedTextFieldDefaults.colors(
                unfocusedContainerColor = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.06f),
                focusedContainerColor = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.08f),
                unfocusedBorderColor = Color.Transparent,
            ),
            modifier = Modifier.weight(1f, fill = false).widthIn(max = 720.dp).fillMaxWidth().focusRequester(focus)
                .semantics { contentDescription = tr("What do you feel like watching?") }.onEnter(viewModel::find),
        )
        val ready = state.text.isNotBlank() || !state.wish.isEmpty
        val content = MaterialTheme.colorScheme.onBackground
        Row(
            Modifier.height(48.dp).clip(RoundedCornerShape(50)).background(content.copy(alpha = if (ready) 1f else 0.3f))
                .clickable(ready, role = Role.Button, onClick = viewModel::find).padding(horizontal = 20.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(painterResource(Res.drawable.search), null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.background)
            Text(tr("Find"), color = MaterialTheme.colorScheme.background, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, maxLines = 1)
        }
    }
}

/** What the wish was read as, each part can be taken out, and what nothing could be done with */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Understood(state: WishState, viewModel: WishViewModel) {
    val parts = state.wish.parts()
    val content = MaterialTheme.colorScheme.onBackground
    if (parts.isNotEmpty() && (!state.isChoosing || state.result != null || parts.size > tappable(state.wish))) FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        parts.forEach { part ->
            Row(
                Modifier.clip(RoundedCornerShape(50)).background(content.copy(alpha = 0.12f))
                    .clickable(onClickLabel = tr("Remove"), role = Role.Button) { viewModel.change(part.without, find = true) }
                    .padding(start = 14.dp, end = 10.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(part.title, style = MaterialTheme.typography.labelLarge, maxLines = 1)
                Icon(painterResource(Res.drawable.close), null, Modifier.size(14.dp), tint = content.copy(alpha = 0.7f))
            }
        }
        if (!state.isChoosing) OutlineChip(tr("Change")) { viewModel.choose() }
    }
    val result = state.result ?: return
    if (result.unused.isNotEmpty()) Note(tr("Not used, as nothing is known about it: {0}", result.unused.joinToString(", ")))
    if (result.hidden.isNotEmpty()) Note(tr("Hidden in this profile: {0}", result.hidden.joinToString(", ")))
}

/** How many parts of [wish] can be seen in the choices already */
private fun tappable(wish: Wish): Int = wish.copy(
    genres = wish.genres.filter { it in Genres }.toSet(), years = wish.years.takeIf { it in periods() }, minutes = null, languages = emptySet(), withoutLanguages = emptySet(),
    withoutMoods = emptySet(), withoutGenres = emptySet(), topics = emptySet(), withoutTopics = emptySet(), country = null, like = null, words = emptyList(),
).parts().size

@Composable
private fun Note(text: String) = Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)

@Composable
private fun OutlineChip(text: String, onClick: () -> Unit) = Text(
    text, Modifier.clip(RoundedCornerShape(50)).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 14.dp, vertical = 8.dp),
    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelLarge, maxLines = 1,
)

/** The genres of movies on TMDB, without those that are a mood here already */
private val Genres = listOf(28, 12, 16, 35, 80, 99, 18, 14, 36, 27, 10402, 9648, 10749, 878, 53, 10752, 37)

private fun periods(): List<IntRange> = LocalDate.now().year.let { year -> listOf(year - 3..year, 2010..2019, 2000..2009, 1990..1999, 1980..1989, Wish.before(1980)) }

@Composable
private fun WishChoices(wish: Wish, profile: Profile, change: (Wish) -> Unit) {
    val hiddenGenres = RecommendationRules.related(profile.hiddenGenres)
    val isChild = profile.maxAge != null && profile.maxAge < 13
    // Says why it cannot be chosen, instead of only leaving it out. A child does not need to know what there is
    var refused by remember { mutableStateOf<String?>(null) }
    fun <T> Set<T>.toggled(item: T) = if (item in this) this - item else this + item

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        ChoiceGroup(tr("Mood")) {
            Mood.entries.filter { it in Mood.of(profile) || !isChild && it.isHidden(profile) }.forEach { mood ->
                val hidden = mood.isHidden(profile)
                WishPill(mood.title, mood in wish.moods, hidden) {
                    refused = mood.title.takeIf { hidden }
                    if (!hidden) change(wish.copy(moods = wish.moods.toggled(mood), withoutMoods = wish.withoutMoods - mood))
                }
            }
        }
        ChoiceGroup(tr("Genre")) {
            Genres.filter { !isChild || it !in hiddenGenres }.forEach { genre ->
                val hidden = genre in hiddenGenres
                WishPill(Wish.genreName(genre), genre in wish.genres, hidden) {
                    refused = Wish.genreName(genre).takeIf { hidden }
                    if (!hidden) change(wish.copy(genres = wish.genres.toggled(genre), withoutGenres = wish.withoutGenres - genre))
                }
            }
        }
        refused?.let { Note(tr("Hidden in this profile: {0}", it)) }
        ChoiceGroup(tr("Kind")) {
            WishPill(tr("Movie"), wish.movie == true) { change(wish.copy(movie = if (wish.movie == true) null else true)) }
            WishPill(tr("TV show"), wish.movie == false) { change(wish.copy(movie = if (wish.movie == false) null else false)) }
        }
        ChoiceGroup(tr("Length")) {
            WishLength.entries.forEach { length ->
                WishPill(Wish.lengthName(length), wish.length == length) { change(wish.copy(length = length.takeIf { wish.length != it }, minutes = null)) }
            }
        }
        ChoiceGroup(tr("Period")) {
            val periods = remember { periods() }
            periods.forEachIndexed { index, years ->
                WishPill(if (index == 0) tr("Recent") else Wish.yearsName(years), wish.years == years) { change(wish.copy(years = years.takeIf { wish.years != it })) }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChoiceGroup(title: String, choices: @Composable () -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(title, Modifier.width(76.dp).padding(top = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelLarge)
        FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { choices() }
    }
}

/** Looks like [ChoicePill], and says whether it is on */
@Composable
private fun WishPill(text: String, on: Boolean, isHidden: Boolean = false, onClick: () -> Unit) {
    val content = MaterialTheme.colorScheme.onBackground
    Text(
        text,
        Modifier.clip(RoundedCornerShape(50)).background(if (on) content else content.copy(alpha = if (isHidden) 0.03f else 0.08f))
            .toggleable(on, role = Role.Checkbox) { onClick() }.padding(horizontal = 16.dp, vertical = 8.dp),
        color = if (on) MaterialTheme.colorScheme.background else content.copy(alpha = if (isHidden) 0.45f else 0.85f),
        style = MaterialTheme.typography.labelLarge,
        fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
        maxLines = 1,
    )
}

/** Why a title was chosen, without a word about its story */
internal fun wishReason(candidate: Candidate, result: WishResult): String {
    val wish = result.stages.getOrNull(result.loosenedFor(candidate.title)) ?: result.wish
    val asked = wish.moods.map { it.title } + wish.genres.map(Wish::genreName) + wish.topics.map { it.title } + 
        listOfNotNull(wish.like?.takeIf { candidate.title.key in result.alike }?.let { tr("Like {0}", it) })
    val because = candidate.seeds.firstOrNull()?.first?.name?.takeIf { it != wish.like }
    return listOfNotNull(asked.distinct().joinToString(", ").ifEmpty { null }, because?.let { tr("Because you watched {0}", it) }).joinToString("  ·  ")
}

/** The one title, large, with what to do about it */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WishCard(candidate: Candidate, result: WishResult, isOver: Boolean, height: Dp, viewModel: WishViewModel) {
    val navigator = LocalNavigator.current
    val scope = rememberCoroutineScope()
    val title = candidate.title.title
    val details by produceState<TmdbDetails?>(null, title.key) {
        value = null
        value = runCatching { Tmdb.details(title) }.onFailure { logError(it) }.getOrNull()
    }
    // The state is of the last title until the new one's details are in
    val info = details?.takeIf { it.title.key == title.key }
    var ambient by remember { mutableStateOf(DefaultAmbient) }
    val background by animateColorAsState(ambient, tween(600))
    var busy by remember(title.key) { mutableStateOf(false) }
    var about by remember(title.key) { mutableStateOf(false) }

    val given = result.loosened.take(result.loosenedFor(candidate.title))
    if (given.isNotEmpty()) Box(Modifier.padding(start = 40.dp, end = 40.dp, top = 16.dp)) {
        Note(tr("Nothing else fits all of it, so the search was widened: {0}", given.joinToString(", ") { it.title.replaceFirstChar(Char::lowercase) }))
    }
    BoxWithConstraints(
        Modifier.fillMaxWidth().padding(horizontal = 40.dp, vertical = 16.dp).heightIn(min = height).clip(RoundedCornerShape(20.dp)).background(background),
    ) {
        val wide = maxWidth > 860.dp
        Box(Modifier.matchParentSize()) { AmbientArtwork(info?.title?.backdropUrl ?: title.posterUrl, null, background, wide) { ambient = it } }
        Column(
            Modifier.align(Alignment.CenterStart).padding(horizontal = 32.dp, vertical = 28.dp).widthIn(max = 520.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val soft = Color.White.copy(alpha = 0.8f)
            wishReason(candidate, result).takeIf { it.isNotEmpty() }?.let { Text(it, color = soft, style = MaterialTheme.typography.labelLarge) }
            Text(title.name, color = Color.White, style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.SemiBold, maxLines = 3, overflow = TextOverflow.Ellipsis)
            val runtime = info?.runtime?.takeIf { it > 0 }
            val facts = listOfNotNull(
                title.year?.toString(), if (title.movie) null else tr("TV show"),
                runtime?.let { if (it >= 60) "${it / 60} h ${it % 60} min" else "$it min" },
                candidate.title.rating.takeIf { it > 0 }?.let { "★ " + String.format("%.1f", it) },
            )
            Text(facts.joinToString("  ·  "), color = Color.White.copy(alpha = 0.7f), style = MaterialTheme.typography.bodyMedium)

            FlowRow(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PrimaryPill(tr("Open"), Res.drawable.open_in_new, busy) {
                    if (busy) return@PrimaryPill
                    busy = true
                    scope.launch {
                        openOnDefaultSource(title.name, title.year, navigator)
                        busy = false
                    }
                }
                if (!isOver) GhostPill(tr("Another one"), Res.drawable.refresh, viewModel::another)
                GhostPill(tr("Seen it"), Res.drawable.check) { viewModel.seenIt(candidate.title) }
                GhostPill(tr("Not for me"), Res.drawable.close) { viewModel.notForMe(candidate.title) }
            }
            if (isOver) Text(tr("That was everything that fits. Change your wish for more."), color = soft, style = MaterialTheme.typography.bodyMedium)
            // Even the first lines of an overview can give something away
            val overview = info?.overview
            if (about && overview != null) Text(overview, color = soft, style = MaterialTheme.typography.bodyMedium, maxLines = 7, overflow = TextOverflow.Ellipsis)
            else if (overview != null) Text(
                tr("What is it about?"),
                Modifier.clip(RoundedCornerShape(50)).clickable(role = Role.Button) { about = true }.padding(vertical = 6.dp),
                color = Color.White.copy(alpha = 0.7f), style = MaterialTheme.typography.labelLarge,
            )
        }
    }
}

@Composable
private fun OtherTitles(others: List<Candidate>, viewModel: WishViewModel) {
    if (others.isEmpty()) return
    val navigator = LocalNavigator.current
    SectionTitle(tr("Or one of these"))
    LazyRow(state = remember(others) { LazyListState() }, contentPadding = RowPadding, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(others, key = { it.title.key }) { other ->
            PosterCard(
                other.title.title.name, other.title.title.posterUrl, null, subtitle = other.title.title.year?.toString(),
                menu = { listOf(ContextMenuItem(tr("Search all extensions")) { navigator.searchFor(other.title.title.name) }) },
            ) { viewModel.show(other) }
        }
    }
}

/** Opens the page, on Home and on the search page */
@Composable
fun WishLink() {
    val navigator = LocalNavigator.current
    Text(
        tr("What do you feel like watching?"),
        Modifier.clip(RoundedCornerShape(50)).background(MaterialTheme.colorScheme.onBackground.copy(alpha = 0.08f))
            .clickable(role = Role.Button) { navigator.push(Route.Wish) }.padding(horizontal = 16.dp, vertical = 8.dp),
        style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
    )
}
