package com.lagradost.cloudstream3.together

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.text.format.DateUtils
import android.view.KeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lagradost.cloudstream3.CommonActivity.activity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.ui.download.DOWNLOAD_ACTION_PLAY_FILE
import com.lagradost.cloudstream3.ui.download.DownloadButtonSetup
import com.lagradost.cloudstream3.ui.download.DownloadClickEvent
import com.lagradost.cloudstream3.ui.quicksearch.QuickSearchFragment
import com.lagradost.cloudstream3.ui.settings.Choice
import com.lagradost.cloudstream3.ui.settings.Globals.EMULATOR
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.ui.settings.PadKey
import com.lagradost.cloudstream3.ui.settings.Typed
import com.lagradost.cloudstream3.utils.AppContextUtils.getShortSeasonText
import com.lagradost.cloudstream3.utils.AppContextUtils.loadSearchResult
import com.lagradost.cloudstream3.utils.UIHelper.clipboardHelper
import com.lagradost.cloudstream3.utils.txt
import com.lagradost.cloudstream4.compose.ActionDialog
import com.lagradost.cloudstream4.compose.BlackButton
import com.lagradost.cloudstream4.compose.WhiteButton
import com.lagradost.cloudstream4.together.Doing
import com.lagradost.cloudstream4.together.EveningBook
import com.lagradost.cloudstream4.together.Invite
import com.lagradost.cloudstream4.together.LinkTrouble
import com.lagradost.cloudstream4.together.PersonState
import com.lagradost.cloudstream4.together.Reaction
import com.lagradost.cloudstream4.together.RelayAddress
import com.lagradost.cloudstream4.together.RoomCode
import com.lagradost.cloudstream4.together.RoomMember
import com.lagradost.cloudstream4.together.RoomTitle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.abs

/** Everything about a room, with keys on the screen that work with a remote as well as by touch */
@Composable
internal fun TogetherDialogs(close: () -> Unit) {
    val dialog by Together.dialog.collectAsState()
    val view by Together.view.collectAsState()
    val session by Together.session.collectAsState()
    val open = dialog
    // Closed by a room that ended or by a page that opened
    if (open == null) {
        LaunchedEffect(Unit) { close() }
        return
    }
    val focus = remember { FocusRequester() }
    val evenings by Evenings.book.evenings.collectAsState()
    val choice = remember(open) { (open as? TogetherDialog.Plan)?.let { EveningChoice(it.title) } }
    val planned = (open as? TogetherDialog.Planned)?.let { evenings.firstOrNull { evening -> evening.invite.code == it.code } }
    // One for later is only kept until then
    val isLater = (open as? TogetherDialog.Invited)?.invite?.evening?.let { remember(open) { System.currentTimeMillis() < it.at - EveningBook.REMIND_BEFORE_MS } } == true
    var isFull by remember(open) { mutableStateOf(false) }
    fun join(invite: Invite) {
        // Kept as well, for someone who has to come back
        if (invite.evening != null) Evenings.accept(invite)
        Together.join(invite)
        Together.dialog.value = TogetherDialog.Main
    }
    AlertDialog(
        containerColor = MaterialTheme.colorScheme.background,
        onDismissRequest = close,
        title = { Text(stringResource(if (choice != null) R.string.together_plan else R.string.together)) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val room = view
                when {
                    open is TogetherDialog.Invited -> {
                        Invited(open.invite)
                        if (isFull) Hint(stringResource(R.string.together_plan_full_format, EveningBook.MAX), isError = true)
                        if (isLater) Choice(stringResource(R.string.together_plan_join_now)) { join(open.invite) }
                    }
                    choice != null -> PlanEvening(choice)
                    planned != null -> PlannedEveningPart(planned)
                    room != null && session != null -> RoomPanel(room, close)
                    else -> StartOrJoin()
                }
            }
        },
        confirmButton = {
            if (open is TogetherDialog.Invited) WhiteButton(stringResource(if (isLater) R.string.together_plan_remind else R.string.together_join)) {
                if (!isLater) return@WhiteButton join(open.invite)
                isFull = !Evenings.accept(open.invite)
                if (!isFull) Together.dialog.value = TogetherDialog.Planned(open.invite.code)
            }
            if (choice != null) WhiteButton(stringResource(R.string.together_plan_do)) {
                choice.plan()?.let { Together.dialog.value = TogetherDialog.Planned(it.invite.code) }
            }
        },
        dismissButton = {
            BlackButton(stringResource(if (open is TogetherDialog.Invited || choice != null) R.string.cancel else R.string.ok), Modifier.focusRequester(focus), onClick = close)
            // A remote starts here, where a press changes nothing for the others
            if (open is TogetherDialog.Invited || open == TogetherDialog.Main && view != null) LaunchedEffect(open) { runCatching { focus.requestFocus() } }
        },
    )
}

@Composable
internal fun Hint(text: String, isError: Boolean = false) = Text(
    text, if (isError) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier,
    style = MaterialTheme.typography.bodySmall, color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
)

@Composable
private fun NameChoice() {
    val name by TogetherSettings.name.collectAsState()
    var isEditing by remember { mutableStateOf(false) }
    Choice(stringResource(R.string.together_name), name.ifBlank { stringResource(R.string.together_somebody) }) { isEditing = true }
    if (isEditing) TextDialog(stringResource(R.string.together_name), name, { isEditing = false }) {
        TogetherSettings.setName(it)
        true
    }
}

@Composable
private fun ColumnScope.StartOrJoin() {
    val context = LocalContext.current
    val isBusy by Together.isBusy.collectAsState()
    val farewell by Together.farewell.collectAsState()
    val relay by TogetherSettings.relay.collectAsState()
    var isTyping by remember { mutableStateOf(false) }
    var isWrong by remember { mutableStateOf(false) }

    if (isTyping) CodeDialog { invite ->
        isTyping = false
        if (invite != null) Together.join(invite)
    }

    farewell?.let { Hint(it.asString(context), isError = true) }
    Text(stringResource(R.string.together_intro), style = MaterialTheme.typography.bodyMedium)
    if (isBusy) {
        CircularProgressIndicator(Modifier.size(24.dp).align(Alignment.CenterHorizontally))
        return
    }
    PlannedEvenings()
    Choice(stringResource(R.string.together_open), first = true) { Together.hostSuggested() }
    if (Evenings.book.evenings.collectAsState().value.size < EveningBook.MAX) Choice(stringResource(R.string.together_plan)) { Together.planSuggested() }
    Choice(stringResource(R.string.together_code)) { isTyping = true }
    Choice(stringResource(R.string.together_paste)) {
        val invite = context.copied()?.let { Invite.read(it, relay?.url) }
        isWrong = invite == null
        // One for later first says when that is
        if (invite?.evening != null) Together.ask(invite) else if (invite != null) Together.join(invite)
    }
    if (isWrong) Hint(stringResource(R.string.together_paste_wrong), isError = true)
    NameChoice()
    if (relay == null) Hint(stringResource(R.string.together_no_relay))
}

private fun Context.copied(): String? = try {
    val clip = (getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)?.primaryClip
    clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
} catch (e: RuntimeException) {
    logError(e)
    null
}

@Composable
private fun Invited(invite: Invite) {
    Text(stringResource(R.string.together_invited), style = MaterialTheme.typography.bodyMedium)
    invite.relay?.let { Hint(stringResource(R.string.together_invited_relay_format, RelayAddress(it).name)) }
    invite.evening?.let { InvitedEvening(it) }
    if (Together.session.collectAsState().value != null) Hint(stringResource(R.string.together_invited_leaves))
    NameChoice()
}

/** The letters and digits a code can have as keys on the screen. A keyboard works too. */
@Composable
private fun CodeDialog(done: (Invite?) -> Unit) {
    var code by remember { mutableStateOf("") }
    val relay by TogetherSettings.relay.collectAsState()
    val focus = remember { FocusRequester() }
    val delete = stringResource(R.string.delete)

    fun type(char: Char) {
        if (code.length < RoomCode.LENGTH) code += char
        if (code.length == RoomCode.LENGTH) Invite.read(code, relay?.url)?.let(done)
    }

    AlertDialog(
        containerColor = MaterialTheme.colorScheme.background,
        onDismissRequest = { done(null) },
        title = { Text(stringResource(R.string.together_code)) },
        text = {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    val key = event.nativeKeyEvent.keyCode
                    val char = event.utf16CodePoint.toChar().uppercaseChar()
                    if (key == KeyEvent.KEYCODE_DEL) code = code.dropLast(1)
                    else if (char in 'A'..'Z' || char in '0'..'9') type(char)
                    else return@onPreviewKeyEvent false
                    true
                },
                verticalArrangement = Arrangement.spacedBy(6.dp), horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Typed(RoomCode.shown(code.padEnd(RoomCode.LENGTH, '_')), spoken = code.toList().joinToString(" "), dim = code.isEmpty())
                // Only possible with a letter that no code has
                if (code.length == RoomCode.LENGTH) Hint(stringResource(R.string.together_code_wrong), isError = true)
                CODE_KEYS.forEach { row ->
                    Row(Modifier.widthIn(max = 420.dp).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        row.forEach { char ->
                            PadKey(char.toString(), char.toString(), Modifier.weight(1f).then(if (char == '1') Modifier.focusRequester(focus) else Modifier)) { type(char) }
                        }
                        if (row == CODE_KEYS.last()) PadKey("⌫", delete, Modifier.weight(1f)) { code = code.dropLast(1) }
                    }
                }
                LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
            }
        },
        confirmButton = {},
        dismissButton = { BlackButton(stringResource(R.string.cancel)) { done(null) } },
    )
}

/** I, L, O and U are in no code */
private val CODE_KEYS = listOf("1234567", "890ABCD", "EFGHJKM", "NPQRSTV", "WXYZ").map { it.toList() }

/** Takes one line of text. Up and down leave the field, which would keep the focus of a remote otherwise. [save] returns if it can be used. */
@Composable
internal fun TextDialog(title: String, value: String, dismiss: () -> Unit, wrong: String? = null, save: (String) -> Boolean) {
    var text by remember { mutableStateOf(value) }
    var isWrong by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    val manager = LocalFocusManager.current
    fun done() {
        isWrong = !save(text)
        if (!isWrong) dismiss()
    }
    AlertDialog(
        containerColor = MaterialTheme.colorScheme.background,
        onDismissRequest = dismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                text, { text = it.take(400); isWrong = false }, Modifier.fillMaxWidth().focusRequester(focus).onPreviewKeyEvent { event ->
                    val direction = when (event.nativeKeyEvent.keyCode) {
                        KeyEvent.KEYCODE_DPAD_DOWN -> FocusDirection.Down
                        KeyEvent.KEYCODE_DPAD_UP -> FocusDirection.Up
                        else -> return@onPreviewKeyEvent false
                    }
                    if (event.type == KeyEventType.KeyDown) manager.moveFocus(direction)
                    true
                },
                singleLine = true, isError = isWrong, supportingText = wrong?.takeIf { isWrong }?.let { { Text(it) } },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { done() }),
            )
            LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
        },
        confirmButton = { WhiteButton(stringResource(R.string.ok), onClick = ::done) },
        dismissButton = { BlackButton(stringResource(R.string.cancel), onClick = dismiss) },
    )
}

@Composable
private fun doingText(person: PersonState): String = stringResource(
    when {
        person.isSilent -> R.string.together_silent
        person.doing == Doing.Away -> R.string.together_away
        person.doing == Doing.Loading -> R.string.together_loading
        person.doing == Doing.Buffering -> R.string.together_buffering
        person.isWaitedFor -> R.string.together_ready
        person.doing == Doing.Paused -> R.string.together_paused
        person.doing == Doing.Playing -> R.string.together_playing
        else -> R.string.together_finished
    }
)

private val LinkTrouble.message: Int
    get() = when (this) {
        LinkTrouble.Unreachable -> R.string.together_trouble_unreachable
        LinkTrouble.NoRoom -> R.string.together_trouble_no_room
        LinkTrouble.WrongKey -> R.string.together_trouble_key
        LinkTrouble.Full -> R.string.together_ended_full
        LinkTrouble.OtherVersion -> R.string.together_trouble_version
        LinkTrouble.OverQuota -> R.string.together_trouble_quota
    }

/** The room that is open: who is there, how others get in, and what is different about this person's version */
@Composable
private fun RoomPanel(view: RoomView, close: () -> Unit) {
    val context = LocalContext.current
    if (!view.hasJoined) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(24.dp))
            Text(stringResource(R.string.together_looking))
        }
        val evening by Together.evening.collectAsState()
        val planned = evening?.takeIf { view.trouble == null || view.trouble == LinkTrouble.NoRoom }
        if (planned != null) Hint(stringResource(R.string.together_plan_waits_format, Evenings.fullText(context, planned.at)))
        else if (view.trouble != null) Hint(stringResource(view.trouble.message), isError = true)
        else if (!view.hasRelay) Hint(stringResource(R.string.together_looking_home))
        Choice(stringResource(R.string.together_leave)) { Together.leave() }
        return
    }
    val player by Together.player.collectAsState()
    // Asked for again and again, as it changes with the room and with the player
    val isFollowing by produceState(player?.tie?.isFollowing == true, player) {
        while (true) {
            value = player?.tie?.isFollowing == true
            delay(300)
        }
    }
    var removing by remember { mutableStateOf<PersonState?>(null) }
    removing?.let { person ->
        val question = stringResource(R.string.together_remove_format, person.name)
        ActionDialog(
            title = stringResource(R.string.together), text = question, confirmText = stringResource(R.string.ok), dismissText = stringResource(R.string.cancel),
            dismiss = { removing = null }, confirm = {
                Together.remove(person.id)
                removing = null
            },
        )
    }

    val title = view.title
    Text(
        title?.text(context) ?: stringResource(if (view.isHost) R.string.together_host_chooses else R.string.together_nothing_chosen),
        style = MaterialTheme.typography.titleMedium,
    )
    if (!view.isConnected) Hint(stringResource(R.string.together_broken), isError = true)
    if (title != null && player == null) FindPart(title, view, close)
    TellPart(view)
    if (player != null && !isFollowing && view.isConnected) {
        Hint(stringResource(R.string.together_elsewhere))
        Choice(stringResource(R.string.together_offer)) {
            player?.tie?.offer()
            close()
        }
    }
    if (view.waitedFor.isNotEmpty()) Choice(
        stringResource(R.string.together_go_on), stringResource(R.string.together_waiting_format, view.waitedFor.joinToString(", ") { it.name }),
    ) { Together.goOn() }

    view.people.forEach { person ->
        val name = if (person.id == view.ownId) stringResource(R.string.together_you_format, person.name) else person.name
        if (view.isHost && !person.isHost) Choice(name, doingText(person) + ". " + stringResource(R.string.together_remove_format, person.name)) { removing = person }
        else Column(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
            Text(name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Hint(doingText(person))
        }
    }

    if (view.isHost) InvitePart(view)
    view.trouble?.let { Hint(stringResource(it.message), isError = true) }
    if (isFollowing && !view.isHost) ShiftPart(view)
    if (view.people.size > 1) Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        Reaction.ALL.forEachIndexed { i, emoji -> PadKey(emoji, emoji, Modifier.weight(1f)) { Together.react(i) } }
    }
    Choice(stringResource(if (view.isHost) R.string.together_close else R.string.together_leave)) { Together.leave() }
}

@Composable
private fun InvitePart(view: RoomView) {
    val context = LocalContext.current
    val session by Together.session.collectAsState()
    // Looks through the networks of this device, and has another code after someone was removed
    val invite by produceState<Invite?>(null, session) {
        while (true) {
            value = withContext(Dispatchers.IO) { session?.invite }
            delay(3_000)
        }
    }
    val current = invite ?: return
    Typed(RoomCode.shown(current.code), spoken = current.code.toList().joinToString(" "))
    // Nothing to send it with on a TV, there the code is read out
    if (!isLayout(TV or EMULATOR)) {
        Choice(stringResource(R.string.together_share)) { context.share(current.link()) }
        Choice(stringResource(R.string.together_copy)) { clipboardHelper(txt(R.string.together), current.link()) }
    }
    Hint(stringResource(if (view.hasRelay) R.string.together_invite_relay else R.string.together_invite_home))
}

internal fun Context.share(text: String) = try {
    val intent = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
    startActivity(Intent.createChooser(intent, getString(R.string.together_share)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
} catch (e: RuntimeException) {
    logError(e)
}

/** What the person has themselves of what the room watches. They choose, nothing opens on its own. */
@Composable
private fun FindPart(title: RoomTitle, view: RoomView, close: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var library by remember(title) { mutableStateOf<List<FoundTitle>?>(null) }
    var others by remember(title) { mutableStateOf<List<FoundTitle>?>(null) }
    var isLooking by remember(title) { mutableStateOf(false) }
    var downloads by remember(title) { mutableStateOf<List<FoundDownload>>(emptyList()) }
    LaunchedEffect(title) {
        downloads = try {
            TitleFinder.inDownloads(context, title)
        } catch (e: RuntimeException) {
            logError(e)
            emptyList()
        }
        library = try {
            TitleFinder.inLibrary(title)
        } catch (e: RuntimeException) {
            logError(e)
            emptyList()
        }
    }
    downloads.forEach { found ->
        Choice(found.name, listOfNotNull(stringResource(R.string.together_find_downloaded), context.getShortSeasonText(found.episode.episode.takeIf { title.episode != null }, found.episode.season)).joinToString(", ")) {
            close()
            DownloadButtonSetup.handleDownloadClick(DownloadClickEvent(DOWNLOAD_ACTION_PLAY_FILE, found.episode))
        }
    }
    (library.orEmpty() + others.orEmpty()).distinctBy { it.card.apiName to it.card.url }.forEach { found ->
        val details = listOfNotNull(
            found.card.apiName, if (found.isInLibrary) stringResource(R.string.together_find_library) else null,
            if (found.isSure) null else stringResource(R.string.together_find_unsure),
        ).joinToString(", ")
        Choice(found.card.name, details) {
            close()
            activity?.loadSearchResult(found.card)
        }
    }
    if (library == null || isLooking) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(20.dp))
            Hint(stringResource(R.string.together_finding))
        }
        return
    }
    if (others == null) Choice(stringResource(R.string.together_find), first = library.isNullOrEmpty()) {
        isLooking = true
        scope.launch {
            try {
                others = TitleFinder.inExtensions(context, title)
            } finally {
                isLooking = false
            }
        }
    } else {
        if (library.isNullOrEmpty() && others.isNullOrEmpty() && downloads.isEmpty()) Hint(stringResource(R.string.together_find_none))
        Choice(stringResource(R.string.together_find_search), first = true) {
            close()
            QuickSearchFragment.pushSearch(activity, title.name)
        }
    }
    AskPart(view, title.name, hasLooked = others != null, close)
}

@Composable
private fun seconds(ms: Long) = stringResource(R.string.together_seconds_format, (if (ms > 0) "+" else "") + String.format(Locale.getDefault(), "%.1f", ms / 1000.0))

/** For a version of the film with another beginning */
@Composable
private fun ShiftPart(view: RoomView) {
    val room = Together.session.collectAsState().value?.room ?: return
    val suggested by Together.suggestedShiftMs.collectAsState()
    var shiftMs by remember(room) { mutableStateOf(room.shiftMs) }
    fun move(to: Long) {
        room.shiftMs = to
        shiftMs = room.shiftMs
    }

    val own = view.own?.lengthMs ?: 0
    val theirs = view.host?.lengthMs ?: 0
    if (RoomMember.isOtherSpeed(own, theirs)) Hint(stringResource(R.string.together_other_speed), isError = true)
    else if (RoomMember.isOtherCut(own, theirs)) Hint(
        stringResource(if (own > theirs) R.string.together_longer_format else R.string.together_shorter_format, DateUtils.formatElapsedTime(abs(own - theirs) / 1000))
    )
    suggested?.takeIf { abs(it - shiftMs) >= 500 }?.let { shift ->
        Choice(stringResource(R.string.together_match), stringResource(R.string.together_suggested_format, seconds(shift))) { move(shift) }
    }
    Text(stringResource(R.string.together_version), style = MaterialTheme.typography.bodyLarge)
    Hint(if (shiftMs == 0L) stringResource(R.string.together_same_beginning) else seconds(shiftMs))
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf(-5_000L to "-5", -500L to "-0.5", 500L to "+0.5", 5_000L to "+5").forEach { (step, text) -> PadKey(text, text, Modifier.weight(1f)) { move(shiftMs + step) } }
    }
}

/** Over the video, at the side where neither its title nor the subtitles are */
@Composable
internal fun RoomNotices() {
    val context = LocalContext.current
    val view = Together.view.collectAsState().value ?: return
    val notice by Together.notice.collectAsState()
    // One that is there when the player opens is old
    var seen by remember { mutableStateOf(notice?.number) }
    LaunchedEffect(notice) {
        if (notice == null || notice?.number == seen) return@LaunchedEffect
        delay(4_000)
        seen = notice?.number
    }
    // A short wait is over before anybody could read why
    var isLong by remember { mutableStateOf(false) }
    val waitedFor = view.waitedFor
    LaunchedEffect(waitedFor.isNotEmpty()) {
        isLong = false
        if (waitedFor.isNotEmpty()) {
            delay(1_200)
            isLong = true
        }
    }
    Column(Modifier.fillMaxWidth().padding(top = 64.dp, end = 24.dp), horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (isLong && waitedFor.isNotEmpty()) Bubble(stringResource(R.string.together_waiting_format, waitedFor.joinToString(", ") { it.name }))
        if (!view.isConnected && view.hasJoined) Bubble(stringResource(R.string.together_lost))
        notice?.takeIf { it.number != seen }?.let { Bubble(it.text.asString(context)) }
    }
}

@Composable
private fun Bubble(text: String) = Text(
    text, Modifier.semantics { liveRegion = LiveRegionMode.Polite }.background(Color.Black.copy(alpha = 0.7f), RoundedCornerShape(50)).padding(horizontal = 14.dp, vertical = 7.dp),
    color = Color.White, fontSize = if (isLayout(TV)) 18.sp else 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
)
