package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream4.desktop.data.HardNo
import com.lagradost.cloudstream4.desktop.data.Mood
import com.lagradost.cloudstream4.desktop.data.Profile
import com.lagradost.cloudstream4.desktop.data.Profiles
import com.lagradost.cloudstream4.desktop.data.RecommendationRules
import com.lagradost.cloudstream4.desktop.data.TonightRules
import com.lagradost.cloudstream4.desktop.data.Topic
import com.lagradost.cloudstream4.desktop.data.Viewer
import com.lagradost.cloudstream4.desktop.data.Wish
import com.lagradost.cloudstream4.desktop.data.WishLength
import com.lagradost.cloudstream4.desktop.data.title
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.generated.resources.Res
import com.lagradost.cloudstream4.desktop.generated.resources.add
import com.lagradost.cloudstream4.desktop.generated.resources.check
import com.lagradost.cloudstream4.desktop.generated.resources.close
import com.lagradost.cloudstream4.desktop.generated.resources.lock
import com.lagradost.cloudstream4.desktop.generated.resources.search
import org.jetbrains.compose.resources.DrawableResource
import org.jetbrains.compose.resources.painterResource
import java.time.LocalDate

/** What someone feels like watching tonight: moods to tap or a wish to type, and what they will not watch. One step for each viewer */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun WishStep(state: TonightState, viewModel: TonightViewModel) {
    val viewer = state.asked
    val together = state.evening.together
    val index = state.evening.viewers.indexOf(viewer)
    val following = state.evening.viewers.getOrNull(index + 1)
    val profiles by Profiles.list.collectAsState()
    // Of one with a PIN only its age limit is known
    val profile = profiles.firstOrNull { it.id == viewer.profileId && viewer.opened } ?: Profile("", viewer.name, maxAge = viewer.maxAge)
    // What is not chosen in it is no reason to show all of it
    var more by remember(viewer.id) { mutableStateOf(viewer.wish.copy(moods = emptySet(), topics = emptySet(), words = emptyList(), like = null) != Wish()) }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 40.dp).padding(top = 16.dp, bottom = 32.dp).widthIn(max = 1000.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        Text(
            if (together) tr("{0}, what do you feel like watching?", viewer.name) else tr("What do you feel like watching?"),
            Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold,
        )
        People(state, viewModel)
        val isEmpty = viewer.wish.isEmpty && viewer.never.isNothing && state.text.isBlank() && state.noText.isBlank()
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            WishField(
                state.text, viewModel::type, tr("A short funny film from the 90s, something like Amélie…"), tr("What do you feel like watching?"), viewer.id,
                Modifier.weight(1f, fill = false).widthIn(max = 720.dp).fillMaxWidth(), viewModel::next,
            )
            SolidPill(
                when {
                    following != null -> if (isEmpty) tr("Skip") else tr("Next: {0}", following.name)
                    !isEmpty -> tr("Find")
                    else -> if (together) tr("Surprise us") else tr("Surprise me")
                },
                Res.drawable.search.takeIf { following == null }, viewModel::next,
            )
        }
        // Only what cannot be seen in the choices below already
        val parts = viewer.wish.parts().filter { part -> part.title !in shownChoices(viewer.wish, profile, more) }
        if (parts.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            parts.forEach { part -> WishChip(part.title) { viewModel.wish(part.without) } }
        }
        WishChoices(viewer.wish, profile, more, { more = true }, viewModel::wish)
        NeverChoices(state, viewer, more, viewModel)
    }
}

/** Who watches along, and whose wish this is. Alone it is only a button for the others */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun People(state: TonightState, viewModel: TonightViewModel) {
    val navigator = LocalNavigator.current
    val viewers = state.evening.viewers
    val profiles by Profiles.list.collectAsState()
    var adding by remember { mutableStateOf(false) }
    var guest by remember { mutableStateOf("") }
    val content = MaterialTheme.colorScheme.onBackground
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
        val initials = remember(viewers) { TonightRules.initials(viewers) }
        if (state.evening.together) viewers.forEachIndexed { index, viewer ->
            val selected = viewer.id == state.asking
            Row(
                Modifier.clip(RoundedCornerShape(50)).background(content.copy(alpha = if (selected) 0.14f else 0.05f))
                    .selectable(selected, role = Role.Tab) { viewModel.ask(viewer.id) }.padding(start = 4.dp, end = if (index == 0) 14.dp else 6.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Initial(initials.getValue(viewer.id), index, 28.dp)
                Text(viewer.name, style = MaterialTheme.typography.labelLarge, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1)
                if (index > 0) Icon(
                    painterResource(Res.drawable.close), tr("Remove {0}", viewer.name),
                    Modifier.clip(RoundedCornerShape(50)).clickable(role = Role.Button) { viewModel.remove(viewer.id) }.padding(6.dp).size(12.dp), tint = content.copy(alpha = 0.6f),
                )
            }
        }
        if (!adding && viewers.size < TonightRules.MOST_VIEWERS) OutlineChip(if (state.evening.together) tr("Add someone") else tr("Watch with others"), Res.drawable.add) { adding = true }
        if (adding) {
            // Their age limit counts right away, the taste of one with a PIN only after that
            profiles.filter { profile -> viewers.none { it.id == profile.id } }.forEach { profile ->
                OutlineChip(profile.title, if (profile.pin != null) Res.drawable.lock else Res.drawable.add) {
                    viewModel.add(profile)
                    if (profile.pin != null) navigator.withPin(listOf(profile)) { viewModel.open(profile.id) }
                }
            }
            fun addGuest() {
                if (guest.isBlank()) adding = false else viewModel.addGuest(guest)
                guest = ""
            }
            WishField(guest, { guest = it }, tr("Name of a guest"), tr("Name of a guest"), null, Modifier.width(200.dp), ::addGuest, small = true)
            OutlineChip(if (guest.isBlank()) tr("Done") else tr("Add"), if (guest.isBlank()) Res.drawable.check else Res.drawable.add, ::addGuest)
        }
    }
    viewers.firstOrNull { it.id == state.asking && it.profileId != null && !it.opened }?.let { locked ->
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Note(tr("The taste of {0} is not used without the PIN.", locked.name))
            OutlineChip(tr("Enter PIN"), Res.drawable.lock) {
                profiles.firstOrNull { it.id == locked.profileId }?.let { profile -> navigator.withPin(listOf(profile)) { viewModel.open(profile.id) } }
            }
        }
    }
}

private val ViewerColors = listOf(0xFF4F6BED, 0xFFC2497E, 0xFF2E8B6F, 0xFFB5651D, 0xFF7E57C2, 0xFF00838F, 0xFFAD3E3E, 0xFF5D7A1F).map { Color(it) }

/** Someone who watches along, in the color they keep for the evening */
@Composable
internal fun Initial(text: String, index: Int, size: Dp, modifier: Modifier = Modifier, faded: Boolean = false) = Box(
    modifier.size(size).clip(CircleShape).background(ViewerColors[index % ViewerColors.size].copy(alpha = if (faded) 0.45f else 1f)), contentAlignment = Alignment.Center,
) { Text(text, color = Color.White, style = if (size < 30.dp) MaterialTheme.typography.labelMedium else MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, maxLines = 1) }

/** Takes the focus when [focusOn] changes, unless it is null */
@Composable
private fun WishField(text: String, onChange: (String) -> Unit, hint: String, spoken: String, focusOn: Any?, modifier: Modifier, onDone: () -> Unit, small: Boolean = false) {
    val focus = remember { FocusRequester() }
    if (focusOn != null) LaunchedEffect(focusOn) { focus.requestFocus() }
    val content = MaterialTheme.colorScheme.onBackground
    val style = (if (small) MaterialTheme.typography.labelLarge else MaterialTheme.typography.titleMedium).copy(color = content)
    BasicTextField(
        text, onChange, modifier.focusRequester(focus).semantics { contentDescription = spoken }.onEnter(onDone), textStyle = style, singleLine = true, cursorBrush = SolidColor(content),
        decorationBox = { field ->
            Box(
                Modifier.fillMaxWidth().height(if (small) 36.dp else 52.dp).clip(RoundedCornerShape(50)).background(content.copy(alpha = 0.07f)).padding(horizontal = if (small) 16.dp else 22.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (text.isEmpty()) Text(hint, color = content.copy(alpha = 0.5f), style = style, maxLines = 1, overflow = TextOverflow.Ellipsis)
                field()
            }
        },
    )
}

/** The one thing to do next, in the color of the text */
@Composable
internal fun SolidPill(text: String, icon: DrawableResource? = null, onClick: () -> Unit) = Row(
    Modifier.height(44.dp).clip(RoundedCornerShape(50)).background(MaterialTheme.colorScheme.onBackground).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 20.dp),
    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
) {
    if (icon != null) Icon(painterResource(icon), null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.background)
    Text(text, color = MaterialTheme.colorScheme.background, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, maxLines = 1)
}

/** A part of a wish that can be taken out */
@Composable
internal fun WishChip(text: String, onRemove: () -> Unit) {
    val content = MaterialTheme.colorScheme.onBackground
    Row(
        Modifier.clip(RoundedCornerShape(50)).background(content.copy(alpha = 0.1f)).clickable(onClickLabel = tr("Remove"), role = Role.Button, onClick = onRemove)
            .padding(start = 12.dp, end = 9.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(text, style = MaterialTheme.typography.labelLarge, maxLines = 1)
        Icon(painterResource(Res.drawable.close), null, Modifier.size(12.dp), tint = content.copy(alpha = 0.6f))
    }
}

@Composable
internal fun Note(text: String, modifier: Modifier = Modifier) = Text(text, modifier, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)

@Composable
internal fun OutlineChip(text: String, icon: DrawableResource? = null, onClick: () -> Unit) {
    val content = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        Modifier.clip(RoundedCornerShape(50)).border(1.dp, content.copy(alpha = 0.35f), RoundedCornerShape(50)).clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (icon != null) Icon(painterResource(icon), null, Modifier.size(14.dp), tint = content)
        Text(text, color = content, style = MaterialTheme.typography.labelLarge, maxLines = 1)
    }
}

/** The names of what [WishChoices] shows as chosen */
private fun shownChoices(wish: Wish, profile: Profile, more: Boolean): Set<String> =
    (wish.copy(genres = emptySet(), topics = emptySet(), languages = emptySet(), country = null, like = null, words = emptyList(), minutes = null, movie = null, length = null, years = null, moods = wish.moods.filter { it in Mood.of(profile) }.toSet()) +
        if (!more) Wish() else Wish(movie = wish.movie, genres = wish.genres.filter { it in Genres }.toSet(), length = wish.length, years = wish.years.takeIf { it in periods() }))
        .parts().map { it.title }.toSet()

/** What can be kept out with a tap, everything else can be typed */
private val NeverMoods = listOf(Mood.Scary, Mood.Sad)
private val NeverGenres = listOf(16)
private val MoreNeverGenres = listOf(10749, 99, 10402, 10752)

/** What this viewer will not watch, whatever the others want */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NeverChoices(state: TonightState, viewer: Viewer, more: Boolean, viewModel: TonightViewModel) {
    val genres = NeverGenres + if (more) MoreNeverGenres else emptyList()
    val never = viewer.never
    fun <T> Set<T>.toggled(item: T) = if (item in this) this - item else this + item
    val tapped = HardNo(moods = NeverMoods.toSet(), genres = genres.toSet(), topics = setOf(Topic.Violence), overMinutes = HardNo.LONG, beforeYear = HardNo.OLD).parts().map { it.title }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        ChoiceGroup(tr("Hard no")) {
            NeverMoods.forEach { mood -> WishPill(mood.title, mood in never.moods) { viewModel.never(never.copy(moods = never.moods.toggled(mood))) } }
            WishPill(Topic.Violence.title, Topic.Violence in never.topics) { viewModel.never(never.copy(topics = never.topics.toggled(Topic.Violence))) }
            genres.forEach { genre -> WishPill(Wish.genreName(genre), genre in never.genres) { viewModel.never(never.copy(genres = never.genres.toggled(genre))) } }
            WishPill(tr("Over 2 hours"), never.overMinutes == HardNo.LONG) { viewModel.never(never.copy(overMinutes = HardNo.LONG.takeIf { never.overMinutes != it })) }
            WishPill(tr("Before {0}", HardNo.OLD.toString()), never.beforeYear == HardNo.OLD) { viewModel.never(never.copy(beforeYear = HardNo.OLD.takeIf { never.beforeYear != it })) }
            never.parts().filter { it.title !in tapped }.forEach { part -> WishChip(part.title) { viewModel.never(part.without) } }
            WishField(state.noText, viewModel::typeNo, tr("Or type it: French, sharks…"), tr("Hard no"), null, Modifier.width(230.dp), viewModel::readNo, small = true)
        }
        if (state.unclear.isNotEmpty()) Note(tr("This cannot be kept out: {0}", state.unclear.joinToString(", ")), Modifier.padding(start = 92.dp))
    }
}

/** The genres of movies on TMDB, without those that are a mood here already */
private val Genres = listOf(28, 12, 16, 35, 80, 99, 18, 14, 36, 27, 10402, 9648, 10749, 878, 53, 10752, 37)

private fun periods(): List<IntRange> = LocalDate.now().year.let { year -> listOf(year - 3..year, 2010..2019, 2000..2009, 1990..1999, 1980..1989, Wish.before(1980)) }

/** The moods, and with [more] everything else there is to choose */
@Composable
private fun WishChoices(wish: Wish, profile: Profile, more: Boolean, onMore: () -> Unit, change: (Wish) -> Unit) {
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
                    if (!hidden) change(wish.copy(moods = wish.moods.toggled(mood)))
                }
            }
            if (!more) OutlineChip(tr("More choices"), onClick = onMore)
        }
        if (more) ChoiceGroup(tr("Genre")) {
            Genres.filter { !isChild || it !in hiddenGenres }.forEach { genre ->
                val hidden = genre in hiddenGenres
                WishPill(Wish.genreName(genre), genre in wish.genres, hidden) {
                    refused = Wish.genreName(genre).takeIf { hidden }
                    if (!hidden) change(wish.copy(genres = wish.genres.toggled(genre)))
                }
            }
        }
        refused?.let { Note(tr("Hidden in this profile: {0}", it)) }
        if (!more) return@Column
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
        FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) { choices() }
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
