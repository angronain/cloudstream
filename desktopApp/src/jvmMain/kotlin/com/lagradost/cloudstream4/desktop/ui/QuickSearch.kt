package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.focused
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil3.compose.AsyncImage
import coil3.compose.LocalPlatformContext
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.AppDirs
import com.lagradost.cloudstream4.desktop.data.OperatingSystem
import com.lagradost.cloudstream4.desktop.data.ProfileRules
import com.lagradost.cloudstream4.desktop.data.Profiles
import com.lagradost.cloudstream4.desktop.data.Sync
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.downloads.DownloadManager
import com.lagradost.cloudstream4.desktop.generated.resources.Res
import com.lagradost.cloudstream4.desktop.generated.resources.bar_chart
import com.lagradost.cloudstream4.desktop.generated.resources.download
import com.lagradost.cloudstream4.desktop.generated.resources.edit
import com.lagradost.cloudstream4.desktop.generated.resources.extension
import com.lagradost.cloudstream4.desktop.generated.resources.library
import com.lagradost.cloudstream4.desktop.generated.resources.play
import com.lagradost.cloudstream4.desktop.generated.resources.refresh
import com.lagradost.cloudstream4.desktop.generated.resources.search
import com.lagradost.cloudstream4.desktop.generated.resources.settings
import com.lagradost.cloudstream4.desktop.generated.resources.star
import com.lagradost.cloudstream4.desktop.generated.resources.update
import com.lagradost.cloudstream4.desktop.sync.Away
import com.lagradost.cloudstream4.desktop.update.Updater
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.DrawableResource
import org.jetbrains.compose.resources.painterResource

private val isMac get() = AppDirs.os == OperatingSystem.MacOS

/** The keys that open it, as this system writes them */
internal val quickSearchKeys: String get() = if (isMac) "⌘K" else "Ctrl+K"

/** Opens the search over the page that is shown. Not over a video, which would go on behind it, and not over a question for a PIN or who is watching */
fun Navigator.openQuickSearch() {
    if (Profiles.chosen.value && current !is Route.Player && trailer == null && profilePage == null && pinRequest == null) quickSearch = true
}

/**
 * Cmd+K on a Mac and Ctrl+K elsewhere opens and closes the search. Null when [event] is not about it, otherwise if it
 * goes no further. K alone pauses in the player, so there the shortcut does nothing instead.
 */
internal fun Navigator.quickSearchKey(event: KeyEvent, mac: Boolean = isMac): Boolean? {
    val held = if (mac) event.isMetaPressed && !event.isCtrlPressed else event.isCtrlPressed && !event.isMetaPressed
    if (held && !event.isAltPressed && !event.isShiftPressed) {
        if (event.key == Key.K) {
            if (event.type == KeyEventType.KeyDown) if (quickSearch) quickSearch = false else openQuickSearch()
            return true
        }
        // The letter that comes with it is not typed into a field
        if (event.type == KeyEventType.Unknown && event.utf16CodePoint in listOf('k'.code, 'K'.code)) return true
    }
    // What goes back elsewhere, like Alt+Left, moves in the text here
    return if (quickSearch && event.key != Key.Escape) false else null
}

/** The search while [Navigator.quickSearch] is set. Everything it lists is on this computer, no extension or website is asked */
@Composable
internal fun QuickSearchDialog(home: HomeViewModel, extensions: ExtensionsViewModel, notify: (String) -> Unit) {
    val navigator = LocalNavigator.current
    if (!navigator.quickSearch) return
    // Ends with the search, closing it calls off a video that is still prepared
    val scope = rememberCoroutineScope()
    val library = remember { AppData.library }
    var entries by remember { mutableStateOf<List<QuickEntry>?>(null) }
    var preparing by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { entries = withContext(Dispatchers.Default) { quickEntries() } }

    fun open(entry: QuickEntry, asPage: Boolean) {
        if (preparing != null) return
        if (entry.media == null && entry.target !is QuickTarget.SearchEverywhere) library.quickUses.used(entry.id)
        val target = entry.target
        if (target is QuickTarget.Continue && !asPage) {
            preparing = entry.id
            scope.launch {
                // Nothing left to play or the show failed to load, its page shows why
                val route = continueRoute(target.progress) ?: Route.Result(target.progress.media)
                navigator.quickSearch = false
                navigator.open(route)
            }
            return
        }
        navigator.quickSearch = false
        val media = entry.media
        if (asPage && media != null) return navigator.open(Route.Result(media))
        when (target) {
            is QuickTarget.Continue -> Unit
            is QuickTarget.Title -> navigator.open(Route.Result(target.media))
            is QuickTarget.PlayDownload -> navigator.open(Route.Player(target.item.media, listOf(Playable(target.item.id, target.item.title, target.item.season, target.item.episode)), 0))
            is QuickTarget.OpenTab -> navigator.select(target.tab)
            is QuickTarget.OpenRoute -> navigator.open(target.route)
            is QuickTarget.Setting -> navigator.openSetting(target.setting)
            is QuickTarget.Extension -> {
                AppData.repositories.value.firstOrNull { it.url == target.plugin.repositoryUrl }?.let { extensions.open(it, target.plugin.name) }
                navigator.select(Tab.Extensions)
            }
            is QuickTarget.SwitchProfile -> navigator.openProfile(target.profile)
            is QuickTarget.SearchEverywhere -> navigator.searchFor(target.query)
            is QuickTarget.Do -> when (target.action) {
                QuickAction.ManageProfiles -> navigator.profilePage = ProfilePage.Manage
                QuickAction.ExtensionSettings -> {
                    extensions.showSettings(true)
                    navigator.select(Tab.Extensions)
                }
                QuickAction.RefreshHome -> {
                    navigator.select(Tab.Home)
                    home.load()
                }
                QuickAction.CheckEpisodes -> {
                    NewEpisodes.check()
                    notify(tr("Checking…"))
                }
                QuickAction.UpdateRecommendations -> {
                    Recommendations.refresh()
                    notify(tr("Updating…"))
                }
                QuickAction.SyncNow -> {
                    Sync.syncNow()
                    Away.syncNow()
                    notify(tr("Syncing…"))
                }
                QuickAction.CheckUpdates -> {
                    Updater.check(userInitiated = true)
                    // What it finds is said there
                    navigator.openSetting(quickSettings.first { it.section == "Updates" })
                }
            }
        }
    }

    Dialog(onDismissRequest = { navigator.quickSearch = false }, DialogProperties(usePlatformDefaultWidth = false)) {
        QuickSearchPanel(entries, preparing, onClose = { navigator.quickSearch = false }, onOpen = ::open)
    }
}

/** Opens Settings, after their PIN if they ask for one, scrolled to [setting] */
internal fun Navigator.openSetting(setting: QuickSetting) {
    select(Tab.Settings)
    settingTarget = SettingTarget(setting.places(AppData.settings.value))
}

/** What the active profile can find */
private fun quickEntries(): List<QuickEntry> {
    val library = AppData.library
    val profile = Profiles.list.value.firstOrNull { it.id == library.id } ?: return emptyList()
    val settings = library.settings.value
    val uses = library.quickUses.all()
    val titles = QuickSearch.titles(
        QuickLibrary(
            library.history.value, library.positions.value, library.bookmarks.value, library.watchLists.value,
            DownloadManager.downloads.value.filter { it.profile == profile.id },
        ),
    ) { QuickSearch.isAllowed(it, profile.maxAge) }
    return titles + QuickSearch.pages(uses) + QuickSearch.settings(settings, uses) +
        QuickSearch.extensions(AppData.plugins.value, APIHolder.allProviders.withLock { APIHolder.allProviders.toList() }, profile.maxAge, uses) +
        QuickSearch.actions(
            Profiles.list.value, profile, settings, guarded = ProfileRules.toOpenSettings(profile, Profiles.list.value).isNotEmpty(),
            syncs = settings.syncFolder.isNotBlank() || Away.status.value.storage != null, uses,
        )
}

/** The field and the list below it. [entries] are null for the moment until they are read, [preparing] is the one that is about to play */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun QuickSearchPanel(
    entries: List<QuickEntry>?,
    preparing: String?,
    onClose: () -> Unit,
    onOpen: (entry: QuickEntry, asPage: Boolean) -> Unit,
    initialText: String = "",
) {
    var field by remember { mutableStateOf(TextFieldValue(initialText)) }
    val text = field.text.trim()
    val found = remember(entries, text) { entries?.let { QuickSearch.find(it, text) }.orEmpty() }
    // Always there and always last, it is the only one that leaves this computer
    val everywhere = remember(text) {
        if (text.isEmpty()) null else QuickEntry("search", tr("Search for “{0}” in all extensions", text), QuickTarget.SearchEverywhere(text))
    }
    val all = found + listOfNotNull(everywhere)
    var selected by remember(text) { mutableIntStateOf(0) }
    // While the arrows are used VoiceOver is told that the entry has the focus, which stays in the field for typing on
    var browsing by remember(text) { mutableStateOf(false) }
    var openWhenRead by remember(text) { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(entries != null) { if (entries != null && openWhenRead) all.firstOrNull()?.let { onOpen(it, false) } }

    fun onKey(event: KeyEvent): Boolean {
        // Those keys choose a character while Chinese or Japanese is typed
        if (event.type != KeyEventType.KeyDown || field.composition != null) return false
        when (event.key) {
            Key.DirectionDown, Key.DirectionUp -> if (all.isNotEmpty()) {
                selected = (selected + if (event.key == Key.DirectionDown) 1 else all.size - 1) % all.size
                browsing = true
            }
            Key.Enter, Key.NumPadEnter -> if (entries == null) openWhenRead = true else all.getOrNull(selected)?.let { onOpen(it, event.isShiftPressed) }
            else -> return false
        }
        return true
    }

    BoxWithConstraints(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { onClose() } }, contentAlignment = Alignment.TopCenter) {
        val top = (maxHeight * 0.12f).coerceAtMost(110.dp)
        Column(
            Modifier.padding(start = 24.dp, end = 24.dp, top = top, bottom = 24.dp).widthIn(max = 620.dp).fillMaxWidth()
                .clip(RoundedCornerShape(20.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .pointerInput(Unit) { detectTapGestures { } }
                .onPreviewKeyEvent(::onKey),
        ) {
            // Here, the field is only there once the size of the window is known
            LaunchedEffect(Unit) { focus.requestFocus() }
            TextField(
                value = field,
                onValueChange = { field = it },
                placeholder = { Text(tr("Titles, settings, extensions…"), style = MaterialTheme.typography.titleMedium) },
                leadingIcon = { Icon(painterResource(Res.drawable.search), null) },
                singleLine = true,
                textStyle = MaterialTheme.typography.titleMedium,
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent,
                    focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
                ),
                modifier = Modifier.fillMaxWidth().focusRequester(focus).semantics {
                    contentDescription = tr("Quick search")
                    if (browsing) focused = false
                },
            )
            if (all.isNotEmpty()) HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f))
            if (found.isNotEmpty()) Column(
                Modifier.weight(1f, fill = false).heightIn(max = this@BoxWithConstraints.maxHeight).verticalScroll(rememberScrollState()).padding(8.dp),
            ) {
                found.forEachIndexed { i, entry ->
                    key(entry.id) {
                        QuickRow(entry, selected == i, browsing && selected == i, preparing == entry.id, onSelect = { selected = i }, onOpen = { onOpen(entry, it) })
                    }
                }
            }
            everywhere?.let { entry ->
                if (found.isNotEmpty()) HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f))
                Box(Modifier.padding(8.dp)) {
                    val i = all.lastIndex
                    QuickRow(entry, selected == i, browsing && selected == i, false, onSelect = { selected = i }, onOpen = { onOpen(entry, it) })
                }
            }
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun QuickRow(entry: QuickEntry, selected: Boolean, spoken: Boolean, preparing: Boolean, onSelect: () -> Unit, onOpen: (asPage: Boolean) -> Unit) {
    val content = MaterialTheme.colorScheme.onSurface
    val view = remember { BringIntoViewRequester() }
    LaunchedEffect(selected) { if (selected) view.bringIntoView() }
    Row(
        Modifier.fillMaxWidth().bringIntoViewRequester(view).height(52.dp).clip(RoundedCornerShape(12.dp))
            .background(if (selected) content.copy(alpha = 0.1f) else Color.Transparent)
            // Only when it is moved, the list also scrolls under a pointer that rests
            .onPointerEvent(PointerEventType.Move) { if (!selected) onSelect() }
            // The focus stays in the field
            .focusProperties { canFocus = false }
            // Before the click, which says itself that the row has no focus
            .semantics(mergeDescendants = true) {
                contentDescription = listOfNotNull(entry.title, entry.detail, tr("Play").takeIf { entry.plays }).joinToString(", ")
                this.selected = selected
                if (spoken) focused = true
            }
            .clickable(role = Role.Button) { onOpen(false) }
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(Modifier.size(30.dp, 42.dp), contentAlignment = Alignment.Center) { QuickPicture(entry) }
        Column(Modifier.weight(1f)) {
            Text(entry.title, color = content, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            entry.detail?.let {
                Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (selected && entry.plays && !preparing) Text(
            tr("Open page") + if (isMac) "  ⇧↵" else "  Shift+Enter",
            Modifier.clip(RoundedCornerShape(8.dp)).focusProperties { canFocus = false }.clickable(role = Role.Button) { onOpen(true) }.padding(horizontal = 8.dp, vertical = 6.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium, maxLines = 1,
        )
        when {
            preparing -> CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = content)
            entry.plays -> Icon(painterResource(Res.drawable.play), null, Modifier.size(20.dp), tint = content.copy(alpha = 0.7f))
        }
    }
}

private val QuickTarget.icon: DrawableResource
    get() = when (this) {
        is QuickTarget.Continue, is QuickTarget.Title, is QuickTarget.PlayDownload -> Res.drawable.library
        is QuickTarget.OpenTab -> tab.icon
        is QuickTarget.OpenRoute -> if (route is Route.Statistics) Res.drawable.bar_chart else Res.drawable.star
        is QuickTarget.Setting -> Res.drawable.settings
        is QuickTarget.Extension -> Res.drawable.extension
        is QuickTarget.SwitchProfile -> Res.drawable.edit
        is QuickTarget.SearchEverywhere -> Res.drawable.search
        is QuickTarget.Do -> when (action) {
            QuickAction.ManageProfiles -> Res.drawable.edit
            QuickAction.ExtensionSettings -> Res.drawable.extension
            QuickAction.CheckUpdates -> Res.drawable.update
            else -> Res.drawable.refresh
        }
    }

/** The poster if this computer has it already, a site would learn what is typed from the ones that are loaded */
@Composable
private fun QuickPicture(entry: QuickEntry) {
    val target = entry.target
    if (target is QuickTarget.SwitchProfile) return ProfileAvatar(target.profile.avatar, 28.dp, corner = 8.dp)
    val content = MaterialTheme.colorScheme.onSurface
    val media = entry.media
    val url = media?.posterUrl ?: (target as? QuickTarget.Extension)?.plugin?.iconUrl
    Box(
        (if (media != null) Modifier.fillMaxSize() else Modifier.size(30.dp)).clip(RoundedCornerShape(if (media != null) 5.dp else 8.dp)).background(content.copy(alpha = 0.08f)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(painterResource(target.icon), null, Modifier.size(18.dp), tint = content.copy(alpha = 0.8f))
        if (url != null) {
            val context = LocalPlatformContext.current
            val request = remember(url) {
                ImageRequest.Builder(context).data(url).networkCachePolicy(CachePolicy.DISABLED).apply {
                    media?.posterHeaders?.takeIf { it.isNotEmpty() }?.let { headers ->
                        httpHeaders(NetworkHeaders.Builder().apply { headers.forEach { (name, value) -> set(name, value) } }.build())
                    }
                }.build()
            }
            AsyncImage(request, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        }
    }
}

/** Tells about the shortcut on the Search page, for who looks for something there */
@Composable
internal fun QuickSearchHint() {
    val navigator = LocalNavigator.current
    Text(
        tr("Press {0} on any page to jump to a title, an extension or a setting", quickSearchKeys),
        Modifier.clip(RoundedCornerShape(50)).clickable(role = Role.Button) { navigator.openQuickSearch() }.padding(horizontal = 16.dp, vertical = 8.dp),
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
