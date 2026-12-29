package com.lagradost.cloudstream4.desktop.ui

import com.lagradost.cloudstream4.desktop.data.tr
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.lagradost.cloudstream4.desktop.data.MediaEntry

enum class Tab(private val english: String) {
    Home("Home"),
    Search("Search"),
    Library("Library"),
    Downloads("Downloads"),
    Extensions("Extensions"),
    Settings("Settings");

    val title: String get() = tr(english)
}

/** A single episode or movie that can be played */
data class Playable(
    val data: String,
    val title: String,
    val season: Int? = null,
    val episode: Int? = null,
    val posterUrl: String? = null,
    /** MyAnimeList id of the anime, used to find its intro and credits */
    val malId: Int? = null,
    /** How long the extension says it is, tells the real video from a placeholder */
    val runtimeMs: Long? = null,
)

sealed interface Route {
    data class Result(val media: MediaEntry) : Route

    /** An actor's page, found on TMDB by [name] when the [id] is not known, as in an extension's cast list */
    data class Person(val name: String, val id: Int? = null, val photoUrl: String? = null) : Route

    /** What to watch, by mood */
    data object Wish : Route

    /** [index] is the item in [playlist] to start with, so next/previous episode works */
    data class Player(val media: MediaEntry, val playlist: List<Playable>, val index: Int) : Route

    /** One of the person's own lists */
    data class OwnList(val id: String) : Route

    /** What the profile watched, in numbers */
    data object Statistics : Route

    /** The same for one year, as a picture to keep */
    data class Recap(val year: Int) : Route

    /** The words the profile saved while watching */
    data object Words : Route
}

class Navigator {
    var tab by mutableStateOf(Tab.Home)
        private set
    val stack = mutableStateListOf<Route>()

    val current: Route? get() = stack.lastOrNull()

    fun select(tab: Tab) {
        this.tab = tab
        trailer = null
        quickSearch = false
        settingTarget = null
        stack.clear()
    }

    /** Home is scrolled past its top, the navigation bar is then solid instead of see-through */
    var heroScrolled by mutableStateOf(false)

    /** A search the Search tab runs when it opens, set by [searchFor] */
    var pendingSearch by mutableStateOf<String?>(null)

    /** Opens the Search tab and searches all extensions for [query] */
    fun searchFor(query: String) {
        pendingSearch = query
        select(Tab.Search)
    }

    /** The address of a repository somebody in a room told of. It is only filled in on the Extensions tab, adding it is up to the person. */
    var pendingRepository by mutableStateOf<String?>(null)

    fun showRepository(url: String) {
        pendingRepository = url
        select(Tab.Extensions)
    }

    /** The search over whatever is on screen is open, see [openQuickSearch] */
    var quickSearch by mutableStateOf(false)

    /** What Settings scroll to when they open, null for nothing */
    var settingTarget by mutableStateOf<SettingTarget?>(null)

    /** Playback shown in the floating picture-in-picture window while the user browses */
    var pip by mutableStateOf<Route.Player?>(null)
        private set

    /** The trailer that plays over the screen it was opened on, null for none */
    var trailer by mutableStateOf<TrailerRequest?>(null)

    /** What is asked about the person's own lists, null for nothing */
    var ownListDialog by mutableStateOf<OwnListDialog?>(null)

    /** What was just done with them, null for nothing */
    var ownListNotice by mutableStateOf<OwnListNotice?>(null)

    fun push(route: Route) {
        trailer = null
        quickSearch = false
        // Playing something else replaces the picture-in-picture playback
        if (route is Route.Player) pip = null
        stack.add(route)
    }

    /** Opens [route] from outside the app's own screens. What is playing is not interrupted, the page is there when it is left */
    fun open(route: Route) {
        if (current is Route.Player) {
            if (stack.getOrNull(stack.lastIndex - 1) != route) stack.add(stack.lastIndex, route)
        } else if (current != route) push(route)
    }

    /** Moves the open player into the picture-in-picture window and goes back to the previous screen */
    fun enterPip(route: Route.Player) {
        pip = route
        if (current == route) back()
    }

    /** Brings the picture-in-picture playback back into the main window */
    fun expandPip() {
        val route = pip ?: return
        trailer = null
        stack.add(route)
        pip = null
    }

    fun closePip() {
        pip = null
    }

    /** Switches episodes in picture-in-picture, where the player is not on the stack */
    fun replacePip(route: Route.Player) {
        if (pip != null) pip = route
    }

    /** Replace the top of the stack, used when switching episodes in the player */
    fun replace(route: Route) {
        if (stack.isNotEmpty()) stack.removeAt(stack.lastIndex)
        stack.add(route)
    }

    /** The screen about profiles that is open over everything else, null for none */
    var profilePage by mutableStateOf<ProfilePage?>(null)

    /** The PIN that is being asked for, over that */
    var pinRequest by mutableStateOf<PinRequest?>(null)

    /** Back to how the app starts, when someone else is watching */
    fun reset() {
        select(Tab.Home)
        pip = null
        pendingSearch = null
        pendingRepository = null
        heroScrolled = false
        profilePage = null
        pinRequest = null
        ownListDialog = null
        ownListNotice = null
    }

    fun back(): Boolean {
        if (pinRequest != null) {
            pinRequest = null
            return true
        }
        if (quickSearch) {
            quickSearch = false
            return true
        }
        profilePage?.let {
            profilePage = if (it is ProfilePage.Edit) ProfilePage.Manage else null
            return true
        }
        if (ownListDialog != null) {
            ownListDialog = null
            return true
        }
        if (trailer != null) {
            trailer = null
            return true
        }
        if (stack.isEmpty()) return false
        stack.removeAt(stack.lastIndex)
        return true
    }
}

val LocalNavigator = compositionLocalOf<Navigator> { error("No navigator") }
