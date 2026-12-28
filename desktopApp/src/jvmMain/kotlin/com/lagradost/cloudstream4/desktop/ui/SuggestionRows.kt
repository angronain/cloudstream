package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.foundation.ContextMenuItem
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.I18n
import com.lagradost.cloudstream4.desktop.data.Profiles
import com.lagradost.cloudstream4.desktop.data.RatedTitle
import com.lagradost.cloudstream4.desktop.data.Recommendation
import com.lagradost.cloudstream4.desktop.data.RecommendationFeed
import com.lagradost.cloudstream4.desktop.data.RecommendationRow
import com.lagradost.cloudstream4.desktop.data.RowKind
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.generated.resources.Res
import com.lagradost.cloudstream4.desktop.generated.resources.refresh
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.painterResource
import java.util.Locale

/** What Home shows of the recommendations, and whether the user is waiting for others */
class Suggestions(val feed: RecommendationFeed, val isRefreshing: Boolean, val refresh: () -> Unit, /** Another one for each new list */ val list: Any = feed)

/**
 * The list Home opened with. A newer one waits for the next time Home opens, so nothing moves while someone looks at it, unless there
 * was none yet and the page is still at its top ([atTop]), or the user asked for another.
 */
@Composable
fun rememberSuggestions(atTop: Boolean): Suggestions {
    val on = AppData.settings.collectAsState().value.recommendations
    val profile by Profiles.active.collectAsState()
    val newest by Recommendations.feed.collectAsState()
    val loading by Recommendations.loading.collectAsState()
    val dismissed by AppData.dismissedRecommendations.collectAsState()
    val empty = RecommendationFeed(profile.id)
    // Right after another profile was chosen the newest list can still be the one of the last
    var shown by remember(profile) { mutableStateOf(newest.takeIf { it.profileId == profile.id } ?: empty) }
    var asked by remember(profile) { mutableStateOf(false) }
    LaunchedEffect(newest, loading, asked) {
        // Asked again, what was composed can be from just before the button was pressed
        val busy = Recommendations.loading.value
        if (newest.profileId == profile.id && newest !== shown && (asked && !busy || shown.isEmpty && atTop)) shown = newest
        if (!busy) asked = false
    }
    val feed = remember(shown, dismissed, on) { if (on) shown.filter { it.title.key !in dismissed } else empty }
    // They were checked when the list was made, so this mostly knows already
    val allowed = rememberAllowed(remember(feed) { feed.items + feed.rows.flatMap { it.items } }, all = true) { RatedTitle.of(it.title) }.items
    val seen = remember(feed, allowed) { allowed.mapTo(HashSet()) { it.title.key }.let { keys -> feed.filter { it.title.key in keys } } }
    return Suggestions(seen, asked && loading, refresh = {
        Recommendations.refresh(another = true)
        asked = true
    }, list = shown)
}

/** The general row, with a button for another list, and then the ones by category */
fun LazyListScope.suggestionRows(suggestions: Suggestions) {
    val feed = suggestions.feed
    if (feed.items.isNotEmpty()) item(key = "suggested") {
        SectionTitle(tr("Recommended for you")) {
            if (suggestions.isRefreshing) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            else Icon(
                painterResource(Res.drawable.refresh), tr("Other recommendations"),
                Modifier.size(32.dp).clip(RoundedCornerShape(50)).clickable(role = Role.Button, onClick = suggestions.refresh).padding(7.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        SuggestionRow(feed.items, suggestions.list, showReason = true)
    }
    items(feed.rows, key = { "suggested " + it.key }) { row ->
        SectionTitle(row.title())
        SuggestionRow(row.items, suggestions.list, showReason = row.kind == RowKind.Genre || row.kind == RowKind.Short)
    }
}

@Composable
private fun SuggestionRow(items: List<Recommendation>, list: Any, showReason: Boolean) {
    // A new list starts at its first title, not where the last one was
    val state = remember(list) { LazyListState() }
    LazyRow(state = state, contentPadding = RowPadding, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(items, key = { it.title.key }) { RecommendationCard(it, showReason) }
    }
}

/** The genres as TMDB numbers them, in the plural of a row's title */
internal fun genreTitle(id: Int): String = when (id) {
    28 -> tr("Action movies")
    12 -> tr("Adventures")
    16 -> tr("Animation")
    35 -> tr("Comedies")
    80 -> tr("Crime stories")
    99 -> tr("Documentaries")
    18 -> tr("Dramas")
    10751 -> tr("Family titles")
    14 -> tr("Fantasy")
    36 -> tr("Historical titles")
    27 -> tr("Horror")
    10402 -> tr("Musicals")
    9648 -> tr("Mysteries")
    10749 -> tr("Romances")
    878 -> tr("Science fiction")
    53 -> tr("Thrillers")
    10752 -> tr("War stories")
    37 -> tr("Westerns")
    else -> tr("Recommended")
}

/** Chinese, chinois or 中文 for zh. TMDB has a code of its own for Cantonese */
internal fun languageName(code: String): String =
    Locale.of(if (code == "cn") "yue" else code).getDisplayLanguage(Locale.of(I18n.current)).ifEmpty { code }

internal fun RecommendationRow.title(): String = when (kind) {
    RowKind.Watched -> tr("Because you watched {0}", name)
    RowKind.Finished -> tr("Because you finished {0}", name)
    RowKind.Short -> tr("Short films for tonight")
    RowKind.Genre -> {
        val titles = genreTitle(genre ?: 0)
        val spoken = language
        if (spoken == null) tr("{0} for you", titles)
        // Chinese thrillers in English, thrillers en chinois in French
        else tr("{0} {1} for you", languageName(spoken), if (I18n.current == "fr") titles else titles.lowercase())
    }
}

/** A TMDB title, opening it goes to its page on the default source, or searches for it */
@Composable
private fun RecommendationCard(item: Recommendation, showReason: Boolean) {
    val navigator = LocalNavigator.current
    val scope = rememberCoroutineScope()
    var opening by remember { mutableStateOf(false) }
    fun open() {
        if (opening) return
        opening = true
        scope.launch {
            openOnDefaultSource(item.title.name, item.title.year, navigator)
            opening = false
        }
    }
    PosterCard(
        title = item.title.name,
        posterUrl = item.title.posterUrl,
        headers = null,
        subtitle = item.because.takeIf { showReason && it.isNotEmpty() }?.let { tr("Because of {0}", it) } ?: item.title.year?.toString(),
        isPreparing = opening,
        menu = {
            listOf(
                ContextMenuItem(tr("Open")) { open() },
                ContextMenuItem(tr("Search all extensions")) { navigator.searchFor(item.title.name) },
                ContextMenuItem(tr("Not interested")) { Recommendations.dismiss(item) },
            )
        },
        onClick = ::open,
    )
}
