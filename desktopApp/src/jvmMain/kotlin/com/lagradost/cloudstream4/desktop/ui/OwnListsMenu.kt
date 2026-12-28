package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.foundation.ContextMenuItem
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.lagradost.cloudstream4.compose.WhiteButton
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.data.OwnList
import com.lagradost.cloudstream4.desktop.data.OwnListPicks
import com.lagradost.cloudstream4.desktop.data.OwnLists
import com.lagradost.cloudstream4.desktop.data.RatedTitle
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.generated.resources.Res
import com.lagradost.cloudstream4.desktop.generated.resources.add
import org.jetbrains.compose.resources.painterResource

/** What is asked about the person's own lists, over the screen it was opened on. See [Navigator.ownListDialog] */
sealed interface OwnListDialog {
    /** Which lists [media] is in */
    data class Choose(val media: MediaEntry) : OwnListDialog

    /** The name of a new list, that starts with [media] in it */
    data class New(val media: MediaEntry? = null) : OwnListDialog

    data class Rename(val id: String) : OwnListDialog

    /** One title of the list to watch */
    data class Pick(val id: String) : OwnListDialog
}

/** Said at the bottom of the screen, with a way back if there is one */
class OwnListNotice(val message: String, val undo: (() -> Unit)? = null)

fun Navigator.deleteOwnList(list: OwnList) {
    val library = AppData.library
    library.updateOwnLists { now -> without(list.id, now) }
    ownListNotice = OwnListNotice(tr("{0} deleted", list.name.value)) { library.updateOwnLists { now -> restored(list, now) } }
}

fun Navigator.removeFromOwnList(list: OwnList, media: MediaEntry) {
    val library = AppData.library
    val title = list.titles.firstOrNull { it.media.url == media.url } ?: return
    library.updateOwnLists { now -> withoutTitle(list.id, media.url, now) }
    ownListNotice = OwnListNotice(tr("Removed from {0}", list.name.value)) { library.updateOwnLists { now -> titleRestored(list.id, title, now) } }
}

/** The one entry about own lists in a card's right-click menu, there can be too many for an entry each */
fun ownListItem(media: MediaEntry, navigator: Navigator) = ContextMenuItem(tr("Add to a list…")) {
    navigator.ownListDialog = if (AppData.ownLists.value.lists.isEmpty()) OwnListDialog.New(media) else OwnListDialog.Choose(media)
}

/** A tick for each list [media] is in, and a new list. Goes into a menu, which stays open for more than one */
@Composable
fun ColumnScope.OwnListTicks(media: MediaEntry, onNew: () -> Unit) {
    val all by AppData.ownLists.collectAsState()
    all.lists.forEach { list ->
        val inIt = media.url in list
        val enabled = inIt || !list.isFull
        Row(
            Modifier.fillMaxWidth().widthIn(min = 200.dp, max = 360.dp).toggleable(inIt, enabled, Role.Checkbox) { on ->
                AppData.library.updateOwnLists { now -> if (on) withTitle(list.id, media, now) else withoutTitle(list.id, media.url, now) }
            }.heightIn(min = 44.dp).padding(start = 12.dp, end = 16.dp).alpha(if (enabled) 1f else 0.5f),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // The row is what is clicked
            Checkbox(inIt, null, enabled = enabled)
            Text(list.name.value, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (!enabled) Text(tr("Full"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onNew).heightIn(min = 44.dp).padding(start = 12.dp, end = 16.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // As wide as the boxes above it
        Icon(painterResource(Res.drawable.add), null, Modifier.size(24.dp).padding(2.dp))
        Text(tr("New list"), style = MaterialTheme.typography.labelLarge)
    }
}

/** The same at the end of the menu of a title's page, under the lists there have always been */
@Composable
fun ColumnScope.OwnListMenuPart(media: MediaEntry, onNew: () -> Unit) {
    HorizontalDivider(Modifier.padding(vertical = 4.dp))
    Text(
        tr("Your lists"), Modifier.padding(horizontal = 12.dp, vertical = 4.dp).semantics { heading() },
        style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    OwnListTicks(media, onNew)
}

/** Shows what [Navigator.ownListDialog] asks and [Navigator.ownListNotice] says */
@Composable
internal fun OwnListsHost(navigator: Navigator) {
    // Its own, the app's can hold the offer of an update for hours and the way back would wait behind it
    val snackbar = remember { SnackbarHostState() }
    val notice = navigator.ownListNotice
    LaunchedEffect(notice) {
        if (notice == null) return@LaunchedEffect
        try {
            val label = if (notice.undo != null) tr("Undo") else null
            if (snackbar.showSnackbar(notice.message, label, duration = SnackbarDuration.Long.takeIf { label != null } ?: SnackbarDuration.Short) == SnackbarResult.ActionPerformed) notice.undo?.invoke()
        } finally {
            if (navigator.ownListNotice === notice) navigator.ownListNotice = null
        }
    }

    val above = if (LocalSnackbar.current.currentSnackbarData != null) 64.dp else 0.dp
    Box(Modifier.fillMaxSize().padding(bottom = above)) { SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter)) }

    val dialog = navigator.ownListDialog ?: return
    fun close() {
        navigator.ownListDialog = null
    }
    Dialog(onDismissRequest = ::close) {
        Column(
            Modifier.widthIn(max = 400.dp).fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            when (dialog) {
                is OwnListDialog.Choose -> ChooseLists(dialog.media, onNew = { navigator.ownListDialog = OwnListDialog.New(dialog.media) }, onClose = ::close)
                is OwnListDialog.New -> ListName(null, tr("New list"), tr("Create"), onCancel = ::close) { name ->
                    val media = dialog.media
                    AppData.library.updateOwnLists { now ->
                        val id = OwnLists.newId()
                        created(id, name, now).let { if (media != null) it.withTitle(id, media, now) else it }
                    }
                    if (media != null) navigator.ownListNotice = OwnListNotice(tr("Added to {0}", OwnLists.cleanName(name)))
                    close()
                }
                is OwnListDialog.Rename -> ListName(AppData.ownLists.collectAsState().value.list(dialog.id), tr("Rename list"), tr("Save"), onCancel = ::close) { name ->
                    AppData.library.updateOwnLists { now -> renamed(dialog.id, name, now) }
                    close()
                }
                is OwnListDialog.Pick -> PickedTitle(dialog.id, onClose = ::close) { media ->
                    close()
                    navigator.push(Route.Result(media))
                }
            }
        }
    }
}

@Composable
private fun DialogTitle(text: String) = Text(
    text, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
    color = MaterialTheme.colorScheme.onSurface, maxLines = 2, overflow = TextOverflow.Ellipsis,
)

@Composable
private fun ColumnScope.ChooseLists(media: MediaEntry, onNew: () -> Unit, onClose: () -> Unit) {
    DialogTitle(media.name)
    Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) { OwnListTicks(media, onNew) }
    TextButton(onClick = onClose, Modifier.align(Alignment.End)) { Text(tr("Done")) }
}

/** Asks for a name, [list] is the one that has it now */
@Composable
private fun ListName(list: OwnList?, title: String, action: String, onCancel: () -> Unit, onDone: (String) -> Unit) {
    val all by AppData.ownLists.collectAsState()
    val focus = remember { FocusRequester() }
    // Selected, so typing replaces it
    var name by remember { mutableStateOf(list?.name?.value.orEmpty().let { TextFieldValue(it, TextRange(0, it.length)) }) }
    val taken = all.named(name.text)?.let { it.id != list?.id } == true
    val full = list == null && all.isFull
    val valid = name.text.isNotBlank() && !taken && !full
    LaunchedEffect(Unit) { focus.requestFocus() }

    DialogTitle(title)
    OutlinedTextField(
        name, { typed -> name = OwnLists.cutName(typed.text).let { if (it == typed.text) typed else typed.copy(it, TextRange(it.length)) } },
        Modifier.fillMaxWidth().focusRequester(focus).onEnter { if (valid) onDone(name.text) },
        label = { Text(tr("Name")) },
        isError = taken || full,
        supportingText = when {
            full -> ({ Text(tr("You can have {0} lists at most", OwnLists.MAX_LISTS)) })
            taken -> ({ Text(tr("You already have a list with this name")) })
            else -> null
        },
        singleLine = true, shape = RoundedCornerShape(14.dp),
    )
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
        TextButton(onClick = onCancel) { Text(tr("Cancel")) }
        TextButton(onClick = { onDone(name.text) }, enabled = valid) { Text(action) }
    }
}

/** One title of the list that was not watched yet, and another one for who does not like it */
@Composable
private fun ColumnScope.PickedTitle(id: String, onClose: () -> Unit, onOpen: (MediaEntry) -> Unit) {
    val list = AppData.ownLists.collectAsState().value.list(id)
    val allowed = rememberAllowed(remember(list) { list?.shown().orEmpty() }, all = true) { RatedTitle.of(it) }
    val watched = rememberWatchedTitles()
    val titles = if (allowed.checking || watched == null) null else watched.toWatch(allowed.items)
    var picked by remember { mutableStateOf(emptyList<String>()) }
    fun pick() {
        OwnListPicks.pick(titles.orEmpty(), picked)?.let { picked = picked + it.url }
    }
    // The first one, or when the one on screen was watched or removed meanwhile
    LaunchedEffect(titles) { if (titles != null && titles.none { it.url == picked.lastOrNull() }) pick() }

    val media = titles?.firstOrNull { it.url == picked.lastOrNull() }
    when {
        media != null -> {
            RemoteImage(media.posterUrl, Modifier.align(Alignment.CenterHorizontally).size(160.dp, 240.dp).clip(RoundedCornerShape(12.dp)), media.posterHeaders)
            Text(
                media.name, Modifier.fillMaxWidth(), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            Text(
                listOfNotNull(media.year?.toString(), media.apiName).joinToString(" · "), Modifier.fillMaxWidth(),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center,
            )
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onClose) { Text(tr("Close")) }
                Spacer(Modifier.weight(1f))
                if (titles.size > 1) TextButton(onClick = ::pick) { Text(tr("Another one")) }
                Spacer(Modifier.width(8.dp))
                WhiteButton(tr("Open page")) { onOpen(media) }
            }
        }
        titles == null || titles.isNotEmpty() -> CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally).padding(24.dp))
        else -> {
            DialogTitle(if (allowed.items.isEmpty()) tr("Nothing in this list yet") else tr("You watched everything in this list"))
            TextButton(onClick = onClose, Modifier.align(Alignment.End)) { Text(tr("Close")) }
        }
    }
}
