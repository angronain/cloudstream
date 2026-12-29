package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.Upcoming
import com.lagradost.cloudstream4.desktop.data.UpcomingEpisode
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.notify.AppNotification
import com.lagradost.cloudstream4.desktop.together.Evenings
import com.lagradost.cloudstream4.desktop.together.Together
import com.lagradost.cloudstream4.desktop.together.TogetherDialog
import java.awt.Desktop
import java.time.Instant

/** The next episodes to show on Home, empty when the user turned them off */
@Composable
fun rememberUpcoming(): List<UpcomingEpisode> {
    val on = AppData.settings.collectAsState().value.upcomingEpisodes
    val history by AppData.history.collectAsState()
    val bookmarks by AppData.bookmarks.collectAsState()
    val lists by AppData.watchLists.collectAsState()
    val entries by Upcoming.entries.collectAsState()
    val now by Upcoming.now.collectAsState()
    val shows = remember(history, bookmarks, lists) { Upcoming.followed(history, bookmarks, lists) }
    // A show just bookmarked or started is looked up right away
    LaunchedEffect(shows.map { it.media.url }) { Upcoming.refreshIfDue() }
    return remember(on, shows, entries, now) { if (on) Upcoming.episodes(shows, entries, Instant.ofEpochMilli(now)) else emptyList() }
}

/** Only when and which episode, its name, picture or story would give something away */
@Composable
fun UpcomingRow(episodes: List<UpcomingEpisode>) {
    SectionTitle(tr("Upcoming"))
    LazyRow(contentPadding = RowPadding, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(episodes, key = { it.media.url }) {
            MediaEntryCard(it.media, subtitle = Upcoming.dateLabel(it.date, it.today) + " · " + tr("S{0} E{1}", it.season, it.episode))
        }
    }
}

/** Brings the app forward and opens the show a clicked notification is about, Home for several */
fun openNotification(notification: AppNotification, navigator: Navigator, window: ComposeWindow?) {
    bringToFront(window)
    if (notification.id == Evenings.NOTIFICATION) {
        Together.dialog = TogetherDialog.Main
        return
    }
    val media = notification.url?.let { url ->
        AppData.history.value.firstOrNull { it.media.url == url }?.media ?: AppData.bookmarks.value.firstOrNull { it.url == url }
    }
    when {
        media != null -> navigator.open(Route.Result(media))
        navigator.current !is Route.Player -> navigator.select(Tab.Home)
    }
}

internal fun bringToFront(window: ComposeWindow?) {
    try {
        val desktop = if (Desktop.isDesktopSupported()) Desktop.getDesktop() else null
        if (desktop?.isSupported(Desktop.Action.APP_REQUEST_FOREGROUND) == true) desktop.requestForeground(true)
        window?.let {
            if (it.isMinimized) it.isMinimized = false
            it.toFront()
            it.requestFocus()
        }
    } catch (t: Throwable) {
        logError(t)
    }
}
