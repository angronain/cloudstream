package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.foundation.ContextMenuItem
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.Favourite
import com.lagradost.cloudstream4.desktop.data.Favourites
import com.lagradost.cloudstream4.desktop.data.I18n
import com.lagradost.cloudstream4.desktop.data.RatedTitle
import com.lagradost.cloudstream4.desktop.data.TitleFacts
import com.lagradost.cloudstream4.desktop.data.TitleFactsStore
import com.lagradost.cloudstream4.desktop.data.WatchBar
import com.lagradost.cloudstream4.desktop.data.WatchLog
import com.lagradost.cloudstream4.desktop.data.WatchStatistics
import com.lagradost.cloudstream4.desktop.data.WatchStats
import com.lagradost.cloudstream4.desktop.data.WatchedTitle
import com.lagradost.cloudstream4.desktop.data.tr
import java.time.LocalDate
import java.time.Month
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.format.TextStyle
import java.util.Locale
import kotlin.math.max

/** The statistics of a year, or of everything, as the active profile may see them */
internal class ShownStatistics(
    /** The numbers are of everything that was watched, a limit hides names and not hours */
    val stats: WatchStats,
    val titles: List<WatchedTitle>,
    val favourites: Favourites,
    val facts: Map<String, TitleFacts>,
)

private fun WatchedTitle.rated() = RatedTitle.of(title.toMedia()).let { it.copy(movie = it.movie ?: movie) }

/** Also looks up what TMDB knows about the titles, for as long as this is on screen */
@Composable
internal fun rememberStatistics(year: Int?): ShownStatistics {
    val log by AppData.watchLog.collectAsState()
    val facts by TitleFactsStore.facts.collectAsState()
    val stats = remember(log, facts, year) { WatchStatistics.of(log, year, LocalDate.now()) { facts[it]?.key } }
    val titles = rememberAllowed(stats.titles, all = true) { it.rated() }.items
    LaunchedEffect(titles.map { it.ids }) { TitleFactsStore.load(titles.flatMap { title -> title.ids.mapNotNull { id -> log.titles[id]?.let { id to it } } }) }
    return ShownStatistics(stats, titles, remember(titles, facts) { Favourites(titles, facts) }, facts)
}

/** What the profile watched, in numbers. Everything on it was counted while it was watched, nothing is guessed */
@Composable
fun StatisticsScreen() {
    val log by AppData.watchLog.collectAsState()
    val years = remember(log) { WatchStatistics.years(log) }
    if (years.isEmpty()) return MessageBox(
        tr("Nothing counted yet"),
        tr("From now on the time you spend watching in this app is counted here, with the films and episodes you finish. When you watched something before is not known."),
    )
    var chosen by rememberSaveable { mutableStateOf<Int?>(years.first()) }
    if (chosen != null && chosen !in years) chosen = years.first()
    StatisticsPage(rememberStatistics(chosen), years, log.before, onYear = { chosen = it })
}

@Composable
internal fun StatisticsPage(shown: ShownStatistics, years: List<Int>, before: Int, onYear: (Int?) -> Unit) {
    val navigator = LocalNavigator.current
    val stats = shown.stats
    Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), contentAlignment = Alignment.TopCenter) {
        BoxWithConstraints(Modifier.widthIn(max = 1180.dp).padding(horizontal = 40.dp, vertical = 24.dp)) {
            val wide = maxWidth > 860.dp
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                PageHeader(tr("Statistics")) {
                    stats.year?.let { year -> OutlinePill(tr("Recap of {0}", year)) { navigator.push(Route.Recap(year)) } }
                }
                if (years.size > 1) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    years.forEach { ChoicePill(it.toString(), it == stats.year) { onYear(it) } }
                    ChoicePill(tr("All time"), stats.year == null) { onYear(null) }
                }
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Max), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Tile(tr("Time watched"), durationText(stats.ms))
                    Tile(tr("Films finished"), stats.films.toString())
                    Tile(tr("Episodes finished"), stats.episodes.toString())
                    stats.streak?.let { Tile(tr("Longest streak"), daysText(it)) }
                }
                Column(Modifier.fillMaxWidth().softCard().padding(horizontal = 20.dp, vertical = 18.dp)) {
                    CardTitle(if (stats.year != null) tr("Time by month") else tr("Time by year"))
                    BarChart(stats.bars, Modifier.fillMaxWidth().height(190.dp))
                }
                if (shown.titles.isNotEmpty()) {
                    CardTitle(tr("Most watched"), Modifier.padding(top = 12.dp))
                    // The cards have 4dp of their own, the first poster lines up with the text over it
                    LazyRow(Modifier.offset(x = (-4).dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(shown.titles.take(12), key = { it.ids.first() }) { MostWatched(it, shown.facts) }
                    }
                }
                FavouriteCards(shown.favourites, wide) { navigator.push(Route.Person(it)) }
                Footnotes(shown, before)
            }
        }
    }
}

@Composable
private fun CardTitle(text: String, modifier: Modifier = Modifier) =
    Text(text, modifier, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)

@Composable
private fun RowScope.Tile(label: String, value: String) {
    Column(Modifier.weight(1f).fillMaxHeight().softCard().padding(horizontal = 18.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(value, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun MostWatched(watched: WatchedTitle, facts: Map<String, TitleFacts>) {
    val navigator = LocalNavigator.current
    val media = watched.title.toMedia()
    PosterCard(
        title = media.name,
        posterUrl = media.posterUrl ?: watched.ids.firstNotNullOfOrNull { facts[it]?.posterUrl },
        headers = null,
        subtitle = durationText(watched.ms),
        menu = {
            listOf(
                ContextMenuItem(tr("Open page")) { navigator.push(Route.Result(media)) },
                ContextMenuItem(tr("Remove from the statistics")) { AppData.library.updateWatchLog { it.remove(watched.ids, System.currentTimeMillis()) } },
            )
        },
        onClick = { navigator.push(Route.Result(media)) },
    )
}

@Composable
private fun FavouriteCards(favourites: Favourites, wide: Boolean, onPerson: (String) -> Unit) {
    val cards = listOfNotNull<@Composable (Modifier) -> Unit>(
        favourites.genres.takeIf { it.isNotEmpty() }?.let { list -> { TimeCard(tr("Genres"), list, it) { genre -> genre.title } } },
        favourites.languages.takeIf { it.isNotEmpty() }?.let { list -> { TimeCard(tr("Original languages"), list, it) { code -> Favourites.languageName(code) } } },
        favourites.actors.takeIf { it.isNotEmpty() }?.let { list -> { PeopleCard(tr("Actors"), list, onPerson, it) } },
        favourites.makers.takeIf { it.isNotEmpty() }?.let { list -> { PeopleCard(tr("Directors and creators"), list, onPerson, it) } },
    )
    cards.chunked(if (wide) 2 else 1).forEach { row ->
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Max), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            row.forEach { it(Modifier.weight(1f).fillMaxHeight()) }
        }
    }
}

/** How many lines of a list are shown */
private const val MAX_LINES = 5

@Composable
private fun <T> TimeCard(title: String, list: List<Favourite<T>>, modifier: Modifier, name: (T) -> String) {
    Column(modifier.softCard().padding(horizontal = 20.dp, vertical = 18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        CardTitle(title)
        list.take(MAX_LINES).forEach { favourite ->
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                NameAndValue(name(favourite.what), durationText(favourite.ms))
                Box(
                    Modifier.fillMaxWidth(max(0.01f, favourite.ms.toFloat() / list.first().ms)).height(6.dp)
                        .clip(RoundedCornerShape(topEnd = 3.dp, bottomEnd = 3.dp)).background(chartColor())
                )
            }
        }
    }
}

@Composable
private fun PeopleCard(title: String, list: List<Favourite<String>>, onPerson: (String) -> Unit, modifier: Modifier) {
    Column(modifier.softCard().padding(horizontal = 20.dp, vertical = 18.dp)) {
        CardTitle(title, Modifier.padding(bottom = 6.dp))
        list.take(MAX_LINES).forEach { person ->
            Box(Modifier.clip(RoundedCornerShape(6.dp)).clickable(role = Role.Button) { onPerson(person.what) }.padding(vertical = 6.dp)) {
                NameAndValue(person.what, tr("{0} titles", person.titles))
            }
        }
    }
}

@Composable
private fun NameAndValue(name: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(name, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(value, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
    }
}

/** From when on it counts, what does not count and how much of it is known. With the way to delete it */
@Composable
private fun Footnotes(shown: ShownStatistics, before: Int) {
    val stats = shown.stats
    Column(Modifier.widthIn(max = 760.dp).padding(top = 8.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        @Composable
        fun note(text: String) = Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        stats.since?.let { note(tr("Counted since {0}, while something really plays in this app or on a TV it casts to. Pausing, skipping ahead and other players do not count.", dateText(it))) }
        if (before > 0) note(tr("{0} films and episodes were already watched by then. When is not known, so they are not in these numbers.", before))
        if (stats.again > 0) note(tr("Each film and episode counts once, however often you watch it. You finished one again {0} times.", stats.again))
        if (shown.favourites.found > 0) note(tr("Genres, languages and people are from TMDB, for {0} of {1} titles. A title can have several genres.", shown.favourites.found, stats.titles.size))
        var asking by remember { mutableStateOf(false) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (asking) {
                Text(tr("Delete everything counted so far?"), style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.width(8.dp))
                TextButton(onClick = { asking = false; AppData.library.updateWatchLog { it.clear(System.currentTimeMillis()) } }) {
                    Text(tr("Delete"), color = MaterialTheme.colorScheme.error)
                }
                TextButton(onClick = { asking = false }) { Text(tr("Cancel"), color = MaterialTheme.colorScheme.onBackground) }
            } else TextButton(onClick = { asking = true }, contentPadding = PaddingValues(0.dp)) { Text(tr("Delete statistics"), color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
}

// The chart

/** One bar per month or year. The longest one says its time, the others when the mouse is over them */
@Composable
internal fun BarChart(bars: List<WatchBar>, modifier: Modifier) {
    val longest = bars.maxOfOrNull { it.ms } ?: 0
    val (stepMinutes, steps) = axis(longest)
    val top = stepMinutes * steps * 60_000L
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    val label = MaterialTheme.typography.labelSmall
    Row(modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        // Room for the number over the highest bar and for the months under all of them
        Box(Modifier.width(44.dp).fillMaxHeight().padding(top = 18.dp, bottom = 24.dp)) {
            for (step in 0..steps) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomEnd) {
                Box(Modifier.fillMaxHeight(step.toFloat() / steps), contentAlignment = Alignment.TopEnd) {
                    Text(axisText(stepMinutes * step), Modifier.floating(Alignment.CenterVertically), style = label, color = quiet, maxLines = 1)
                }
            }
        }
        Box(Modifier.weight(1f).fillMaxHeight()) {
            Box(Modifier.fillMaxSize().padding(top = 18.dp, bottom = 24.dp)) {
                for (step in 0..steps) Box(Modifier.fillMaxWidth().fillMaxHeight(step.toFloat() / steps).align(Alignment.BottomStart)) {
                    Box(Modifier.fillMaxWidth().height(1.dp).background(MaterialTheme.colorScheme.onBackground.copy(alpha = if (step == 0) 0.25f else 0.08f)))
                }
            }
            var pointed by remember { mutableStateOf<WatchBar?>(null) }
            Row(Modifier.fillMaxSize()) {
                bars.forEach { bar ->
                    val interaction = remember { MutableInteractionSource() }
                    val hovered by interaction.collectIsHoveredAsState()
                    LaunchedEffect(hovered) { if (hovered) pointed = bar else if (pointed == bar) pointed = null }
                    val name = bar.month?.let { monthName(it, TextStyle.FULL_STANDALONE) } ?: bar.year.toString()
                    val value = if (bar.counted) durationText(bar.ms) else tr("Not counted yet")
                    Column(
                        Modifier.weight(1f).fillMaxHeight().hoverable(interaction).clearAndSetSemantics { contentDescription = "$name: $value" },
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Box(Modifier.weight(1f).fillMaxWidth().padding(top = 18.dp), contentAlignment = Alignment.BottomCenter) {
                            val height = if (top > 0) bar.ms.toFloat() / top else 0f
                            Box(Modifier.fillMaxWidth().fillMaxHeight(height.coerceIn(0f, 1f)), contentAlignment = Alignment.TopCenter) {
                                if (bar.ms > 0) Box(
                                    Modifier.fillMaxHeight().fillMaxWidth(0.55f).wrapContentWidth().width(24.dp).clip(RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp))
                                        .background(chartColor().copy(alpha = if (pointed == null || hovered) 1f else 0.55f))
                                )
                                if (hovered || pointed == null && bar.ms == longest && bar.ms > 0) {
                                    Text(value, Modifier.floating(Alignment.Bottom).padding(bottom = 3.dp), style = label, color = MaterialTheme.colorScheme.onBackground, maxLines = 1, softWrap = false)
                                }
                            }
                        }
                        Text(
                            bar.month?.let { monthName(it, TextStyle.SHORT_STANDALONE) } ?: bar.year.toString(),
                            Modifier.height(24.dp).padding(top = 6.dp), style = label, maxLines = 1, softWrap = false,
                            color = if (bar.counted) quiet else quiet.copy(alpha = 0.4f),
                        )
                    }
                }
            }
        }
    }
}

/** Takes no room, and is drawn around or over where it is */
private fun Modifier.floating(vertical: Alignment.Vertical) = height(0.dp).wrapContentHeight(vertical, unbounded = true).wrapContentWidth(unbounded = true)

/** The step between two lines in minutes and how many there are, so the highest bar fits under the last one */
internal fun axis(longestMs: Long): Pair<Int, Int> {
    val minutes = (longestMs + 59_999) / 60_000
    val step = sequenceOf(10, 20, 30, 60, 120, 300, 600, 1200, 1800, 3000, 6000, 12000, 30000, 60000).firstOrNull { it * 4L >= minutes } ?: 120000
    return step to max(2, ((minutes + step - 1) / step).toInt())
}

private fun axisText(minutes: Int) = if (minutes % 60 == 0) tr("{0} h", minutes / 60) else tr("{0} min", minutes)

/** The app's accent color where it can be told from the page, some of them are nearly white or black */
@Composable
internal fun chartColor(): Color {
    val colors = MaterialTheme.colorScheme
    val surface = colors.onBackground.copy(alpha = 0.05f).compositeOver(colors.background)
    fun contrast(a: Color, b: Color) = (max(a.luminance(), b.luminance()) + 0.05f) / (minOf(a.luminance(), b.luminance()) + 0.05f)
    return if (contrast(colors.primary, surface) >= 3f) colors.primary else colors.onBackground.copy(alpha = 0.75f).compositeOver(surface)
}

// Words

private val locale: Locale get() = Locale.forLanguageTag(I18n.current)

internal fun monthName(month: Int, style: TextStyle): String = Month.of(month).getDisplayName(style, locale).replaceFirstChar { it.titlecase(locale) }

internal fun dateText(date: LocalDate): String = date.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.LONG).withLocale(locale))

/** "3 h 20 min", from a hundred hours on without the minutes */
internal fun durationText(ms: Long): String {
    val minutes = ms / 60_000
    return when {
        minutes < 60 -> tr("{0} min", minutes)
        minutes >= 6000 || minutes % 60 == 0L -> tr("{0} h", minutes / 60)
        else -> tr("{0} h {1} min", minutes / 60, minutes % 60)
    }
}

internal fun daysText(days: Int): String = if (days == 1) tr("1 day") else tr("{0} days", days)
