package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.foundation.ContextMenuArea
import androidx.compose.foundation.ContextMenuItem
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream4.compose.WhiteButton
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.ListSort
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.data.OwnList
import com.lagradost.cloudstream4.desktop.data.RatedTitle
import com.lagradost.cloudstream4.desktop.data.WatchedTitles
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.generated.resources.Res
import com.lagradost.cloudstream4.desktop.generated.resources.check
import com.lagradost.cloudstream4.desktop.generated.resources.library
import com.lagradost.cloudstream4.desktop.generated.resources.more
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import org.jetbrains.compose.resources.painterResource

private fun count(titles: Int) = when (titles) {
    0 -> tr("Empty")
    1 -> tr("1 title")
    else -> tr("{0} titles", titles)
}

/** What of the list the profile may see, in its order */
@Composable
private fun rememberTitles(list: OwnList?, all: Boolean = true): Allowed<MediaEntry> =
    rememberAllowed(remember(list) { list?.shown().orEmpty() }, all = all) { RatedTitle.of(it) }

/** What the profile watched, null until that is put together */
@Composable
internal fun rememberWatchedTitles(): WatchedTitles? {
    val library = AppData.library
    return produceState<WatchedTitles?>(null, library) {
        combine(library.history, library.positions, library.watchLists, library.watchLog, library.ratings) { _, _, _, _, _ -> }
            .combine(library.importedRatings) { _, _ -> }.conflate().map { WatchedTitles.of(library) }.flowOn(Dispatchers.Default).collect { value = it }
    }.value
}

/** The person's own lists in the library, next to the bookmarks */
@Composable
internal fun OwnListsTab() {
    val navigator = LocalNavigator.current
    val lists = AppData.ownLists.collectAsState().value.lists
    if (lists.isEmpty()) return MessageBox(
        tr("No lists yet"), tr("Make lists of your own, such as films for Sunday. A title can be in several."),
        action = tr("New list") to { navigator.ownListDialog = OwnListDialog.New() },
    )
    val grid = rememberLazyGridState()
    val reordering = remember { Reordering() }
    val library = AppData.library
    val keys = lists.map { it.id }
    ReorderBox(
        reordering, grid, keys, enabled = lists.size > 1,
        onMove = { id, before -> library.updateOwnLists { now -> listMoved(id, before, now) } },
        ghost = { id -> lists.firstOrNull { it.id == id }?.let { ListCover(it, rememberTitles(it).items, Modifier.fillMaxWidth()) } },
    ) {
        LazyVerticalGrid(
            GridCells.Adaptive(210.dp), Modifier.fillMaxSize(), grid, PaddingValues(horizontal = 36.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(lists, key = { it.id }) { list -> ListCard(list, keys, Modifier.reorderable(reordering, list.id)) }
        }
    }
}

/** To another place without dragging. [keys] is the order now, [move] is told what it then comes before */
private fun moveItems(key: String, keys: List<String>, move: (before: String?) -> Unit): List<ContextMenuItem> {
    val index = keys.indexOf(key)
    return listOfNotNull(
        ContextMenuItem(tr("Move to the start")) { move(keys.first()) }.takeIf { index > 1 },
        ContextMenuItem(tr("Move forward")) { move(keys[index - 1]) }.takeIf { index > 0 },
        ContextMenuItem(tr("Move back")) { move(keys.getOrNull(index + 2)) }.takeIf { index in 0 until keys.lastIndex },
    )
}

@Composable
private fun ListCard(list: OwnList, keys: List<String>, modifier: Modifier = Modifier) {
    val navigator = LocalNavigator.current
    val titles = rememberTitles(list)
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val focused by interaction.collectIsFocusedAsState()
    fun open() = navigator.push(Route.OwnList(list.id))
    ContextMenuArea({
        val library = AppData.library
        listOf(
            ContextMenuItem(tr("Open"), ::open),
            ContextMenuItem(tr("Rename")) { navigator.ownListDialog = OwnListDialog.Rename(list.id) },
            ContextMenuItem(if (list.onHome.value) tr("Hide from Home") else tr("Show on Home")) { library.updateOwnLists { now -> onHome(list.id, !list.onHome.value, now) } },
        ) + moveItems(list.id, keys) { before -> library.updateOwnLists { now -> listMoved(list.id, before, now) } } +
            ContextMenuItem(tr("Delete list")) { navigator.deleteOwnList(list) }
    }) {
        Column(modifier.hoverable(interaction).clickable(interaction, null, role = Role.Button, onClick = ::open).padding(4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val outline = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.85f)
            ListCover(list, titles.items, Modifier.fillMaxWidth().then(if (hovered || focused) Modifier.border(2.dp, outline, CoverShape) else Modifier))
            Column {
                Text(list.name.value, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    listOfNotNull(count(titles.items.size), tr("On Home").takeIf { list.onHome.value }).joinToString(" · "),
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1,
                )
            }
        }
    }
}

private val CoverShape = RoundedCornerShape(14.dp)

/** The first posters of a list next to each other */
@Composable
private fun ListCover(list: OwnList, titles: List<MediaEntry>, modifier: Modifier = Modifier) {
    Row(
        modifier.aspectRatio(16f / 9f).clip(CoverShape).background(MaterialTheme.colorScheme.onBackground.copy(alpha = 0.06f)),
        horizontalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically,
    ) {
        if (titles.isEmpty()) return@Row Icon(painterResource(Res.drawable.library), null, Modifier.size(32.dp), tint = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.3f))
        // Three fit. Fewer keep that size in the middle, stretched ones would show little of the picture
        val shown = titles.take(3)
        val beside = (3 - shown.size) / 2f
        if (beside > 0) Spacer(Modifier.weight(beside))
        shown.forEach { RemoteImage(it.posterUrl, Modifier.weight(1f).fillMaxHeight(), it.posterHeaders) }
        if (beside > 0) Spacer(Modifier.weight(beside))
    }
}

/** A list with its titles */
@Composable
internal fun OwnListScreen(id: String) {
    val navigator = LocalNavigator.current
    val list = AppData.ownLists.collectAsState().value.list(id)
        // On another computer, on this one its page is closed then
        ?: return MessageBox(tr("This list was deleted"), action = tr("Back") to { navigator.back() })
    val titles = rememberTitles(list)
    val watched = rememberWatchedTitles()
    val byHand = list.sort.value == ListSort.Hand
    val library = AppData.library

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 40.dp, end = 28.dp, top = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    list.name.value, Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
                Text(
                    listOfNotNull(count(titles.items.size), tr("Drag the posters to sort them").takeIf { byHand && titles.items.size > 1 }).joinToString(" · "),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (titles.items.isNotEmpty()) {
                WhiteButton(tr("Pick for me")) { navigator.ownListDialog = OwnListDialog.Pick(id) }
                SortMenu(list)
            }
            ListMenu(list)
        }

        if (titles.items.isEmpty()) {
            if (titles.checking && list.titles.isNotEmpty()) LoadingBox(tr("Checking…"))
            else MessageBox(tr("Nothing in this list yet"), tr("Add titles from their page, or with a right-click on their poster."))
            return
        }
        val grid = rememberLazyGridState()
        val reordering = remember { Reordering() }
        val keys = titles.items.map { it.url }
        fun move(url: String, before: String?) = library.updateOwnLists { now -> moved(id, url, before, now) }
        ReorderBox(
            reordering, grid, keys, enabled = byHand && keys.size > 1, onMove = ::move,
            ghost = { url ->
                titles.items.firstOrNull { it.url == url }?.let {
                    RemoteImage(it.posterUrl, Modifier.padding(4.dp).fillMaxWidth().aspectRatio(2f / 3f).clip(RoundedCornerShape(12.dp)), it.posterHeaders)
                }
            },
        ) {
            LazyVerticalGrid(GridCells.Adaptive(150.dp), Modifier.fillMaxSize(), grid, PaddingValues(horizontal = 36.dp, vertical = 12.dp)) {
                items(titles.items, key = { it.url }) { media ->
                    PosterCard(
                        media.name, media.posterUrl, media.posterHeaders, Modifier.reorderable(reordering, media.url),
                        subtitle = listOfNotNull(tr("Watched").takeIf { watched?.has(media) == true }, media.year?.toString(), media.apiName).joinToString(" · "),
                        menu = {
                            mediaMenu(media, navigator) + ContextMenuItem(tr("Remove from this list")) { navigator.removeFromOwnList(list, media) } +
                                if (byHand) moveItems(media.url, keys) { move(media.url, it) } else emptyList()
                        },
                    ) { navigator.push(Route.Result(media)) }
                }
            }
        }
    }
}

@Composable
private fun SortMenu(list: OwnList) = Box {
    var open by remember { mutableStateOf(false) }
    TextButton(onClick = { open = true }) { Text(tr("Sort: {0}", list.sort.value.title)) }
    DropdownMenu(open, onDismissRequest = { open = false }) {
        ListSort.entries.forEach { sort ->
            DropdownMenuItem(text = { Text(sort.title) }, onClick = {
                open = false
                AppData.library.updateOwnLists { now -> sorted(list.id, sort, now) }
            })
        }
    }
}

@Composable
private fun ListMenu(list: OwnList) = Box {
    val navigator = LocalNavigator.current
    var open by remember { mutableStateOf(false) }
    IconButton(onClick = { open = true }) { Icon(painterResource(Res.drawable.more), tr("More")) }
    DropdownMenu(open, onDismissRequest = { open = false }) {
        DropdownMenuItem(text = { Text(tr("Rename")) }, onClick = {
            open = false
            navigator.ownListDialog = OwnListDialog.Rename(list.id)
        })
        DropdownMenuItem(
            text = { Text(tr("Show on Home")) },
            modifier = Modifier.semantics { toggleableState = ToggleableState(list.onHome.value) },
            trailingIcon = if (list.onHome.value) ({ Icon(painterResource(Res.drawable.check), null, Modifier.size(18.dp)) }) else null,
            onClick = {
                open = false
                AppData.library.updateOwnLists { now -> onHome(list.id, !list.onHome.value, now) }
            },
        )
        DropdownMenuItem(text = { Text(tr("Delete list"), color = MaterialTheme.colorScheme.error) }, onClick = {
            open = false
            navigator.back()
            navigator.deleteOwnList(list)
        })
    }
}

/** A row on Home for each list the person wants there */
fun LazyListScope.ownListRows(lists: List<OwnList>) = items(lists.filter { it.onHome.value && it.titles.isNotEmpty() }, key = { "own list " + it.id }) { list ->
    val navigator = LocalNavigator.current
    val titles = rememberTitles(list, all = false)
    if (titles.items.isEmpty()) return@items AllowedPlaceholder(titles)
    SectionTitle(list.name.value) { TitleLink(tr("See all")) { navigator.push(Route.OwnList(list.id)) } }
    LazyRow(contentPadding = RowPadding, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(titles.items.take(20), key = { it.url }) { MediaEntryCard(it) }
    }
}
