package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream4.desktop.data.toMediaEntry
import com.lagradost.cloudstream4.desktop.data.AgeRating
import com.lagradost.cloudstream4.desktop.data.ContentLimit
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.data.Profiles
import com.lagradost.cloudstream4.desktop.data.RatedTitle
import com.lagradost.cloudstream4.desktop.data.tr
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll

/** With the year when the extension says it, there are many titles of the same name */
fun RatedTitle.Companion.of(item: SearchResponse): RatedTitle = of(item.toMediaEntry().copy(year = item.year))

/** The part of a list the profile may see, [checking] while more may still be found */
class Allowed<T>(val items: List<T>, val checking: Boolean = false)

/** Of a row this many titles are looked up at most, and no more once enough of them can be shown */
private const val MAX_CHECKED = 40
private const val ENOUGH = 20
/** A few at a time, so a row stops soon after it has enough */
private const val AT_ONCE = 6

/**
 * The ones of [items] the active profile may see, in their order. Without an age limit that is the list itself and
 * nothing is looked up. With one, only titles whose rating is known are in it, and they appear as they are found.
 * What is not on screen anymore is not looked up. [all] checks a list of the user's own to its end.
 */
@Composable
fun <T> rememberAllowed(items: List<T>, all: Boolean = false, title: (T) -> RatedTitle): Allowed<T> {
    val maxAge = Profiles.active.collectAsState().value.maxAge ?: return Allowed(items)
    val answers = remember(maxAge) { mutableStateMapOf<RatedTitle, Boolean>() }
    val titles = remember(items) { items.map(title) }
    var checked by remember(maxAge, titles) { mutableStateOf(false) }
    LaunchedEffect(maxAge, titles) {
        val open = titles.distinct().filter { it !in answers }.let { if (all) it else it.take(MAX_CHECKED) }
        for (some in open.chunked(AT_ONCE)) {
            if (!all && answers.values.count { it } >= ENOUGH) break
            some.map { async { it to ContentLimit.allows(it, maxAge) } }.awaitAll().forEach { (title, allowed) -> answers[title] = allowed }
        }
        checked = true
    }
    // Known ones are there at once, so a list does not flicker each time it is opened
    return Allowed(items.filterIndexed { i, _ -> (answers[titles[i]] ?: ContentLimit.known(titles[i], maxAge)) == true }, !checked)
}

/** In place of a row of which nothing can be shown, or not yet. It keeps its height meanwhile, so the rows under it wait their turn */
@Composable
fun AllowedPlaceholder(allowed: Allowed<*>, horizontal: Boolean = false) {
    if (allowed.checking) PlaceholderRow(horizontal = horizontal)
}

/**
 * If the active profile may see [media], whose page says it is rated [rating]. True at once without an age limit, null
 * while it is looked up.
 */
@Composable
fun isAllowed(media: MediaEntry, rating: String? = null): Boolean? {
    val maxAge = Profiles.active.collectAsState().value.maxAge ?: return true
    val title = remember(media) { RatedTitle.of(media) }
    var allowed by remember(title, maxAge) { mutableStateOf(ContentLimit.known(title, maxAge)) }
    LaunchedEffect(title, maxAge) { allowed = ContentLimit.allows(title, maxAge) }
    // Never enough to allow it, extensions can say anything
    return if (rating?.let(AgeRating::atLeast)?.let { it > maxAge } == true) false else allowed
}

/** In place of a title that is not for the profile, or that nobody knows the rating of */
@Composable
fun LockedTitle(media: MediaEntry) {
    val navigator = LocalNavigator.current
    // No artwork under the navigation bar
    LaunchedEffect(Unit) { navigator.heroScrolled = true }
    MessageBox(
        tr("{0} is not available in this profile", media.name),
        tr("Its age rating is above the limit of the profile, or could not be found."),
        Modifier.fillMaxSize().padding(top = 64.dp),
        action = tr("Back") to { navigator.back() },
    )
}
