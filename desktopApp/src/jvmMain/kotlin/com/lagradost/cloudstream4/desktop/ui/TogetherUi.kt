package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.generated.resources.Res
import com.lagradost.cloudstream4.desktop.generated.resources.close
import com.lagradost.cloudstream4.desktop.generated.resources.group
import com.lagradost.cloudstream4.desktop.together.Evenings
import com.lagradost.cloudstream4.desktop.together.RoomNotice
import com.lagradost.cloudstream4.desktop.together.RoomView
import com.lagradost.cloudstream4.desktop.together.Together
import com.lagradost.cloudstream4.desktop.together.TogetherDialog
import com.lagradost.cloudstream4.desktop.together.roomTitleOf
import com.lagradost.cloudstream4.desktop.together.text
import com.lagradost.cloudstream4.together.Doing
import com.lagradost.cloudstream4.together.EveningBook
import com.lagradost.cloudstream4.together.Invite
import com.lagradost.cloudstream4.together.LinkTrouble
import com.lagradost.cloudstream4.together.PersonState
import com.lagradost.cloudstream4.together.Reaction
import com.lagradost.cloudstream4.together.RelayAddress
import com.lagradost.cloudstream4.together.RoomCode
import com.lagradost.cloudstream4.together.RoomMember
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.painterResource
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import kotlin.math.abs

@Composable
internal fun TogetherHint(text: String, isError: Boolean = false) = Text(
    text, style = MaterialTheme.typography.bodySmall, color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
    modifier = if (isError) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier,
)

internal fun copy(text: String) = Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)

/** Everything of a room that shows outside of the player: the dialog, and a small card while others watch something */
@Composable
internal fun TogetherHost(navigator: Navigator) {
    val inPlayer = navigator.current is Route.Player
    val view = Together.view
    if (!inPlayer && view != null && Together.dialog == null) Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.BottomEnd) { RoomCard(view, navigator) }
    val dialog = Together.dialog ?: return
    fun close() {
        Together.dialog = null
        Together.farewell = null
    }
    Box(
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.6f)).clickable(remember { MutableInteractionSource() }, indication = null, onClick = ::close).padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            // A click in it is not one next to it
            Modifier.widthIn(max = 460.dp).clip(RoundedCornerShape(24.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .clickable(remember { MutableInteractionSource() }, indication = null) {}.verticalScroll(rememberScrollState()).padding(28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(tr("Watch together"), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
                IconButton(onClick = ::close) { Icon(painterResource(Res.drawable.close), tr("Close"), tint = MaterialTheme.colorScheme.onSurface) }
            }
            when (dialog) {
                is TogetherDialog.Invited -> Invited(dialog.invite, ::close)
                is TogetherDialog.Plan -> PlanEvening(dialog.title) { Together.dialog = TogetherDialog.Main }
                TogetherDialog.Main -> if (view != null) RoomPanel(view) else StartOrJoin()
            }
        }
    }
}

@Composable
private fun NameField() {
    val settings by AppData.settings.collectAsState()
    OutlinedTextField(
        settings.togetherName, { value -> AppData.updateSettings { it.copy(togetherName = value.take(24)) } },
        label = { Text(tr("Your name, as the others see it")) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun StartOrJoin() {
    var text by remember { mutableStateOf("") }
    var isWrong by remember { mutableStateOf(false) }
    fun join(typed: String) {
        val invite = Invite.read(typed, Together.relay?.url)
        isWrong = invite == null
        // One for later first says when that is
        if (invite?.evening != null) Together.ask(invite) else if (invite != null) Together.join(invite)
    }
    Together.farewell?.let { TogetherHint(it, isError = true) }
    PlannedEvenings()
    Text(
        tr("Everybody plays the film from their own sources. Pausing, jumping and the next episode happen for all."),
        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface,
    )
    NameField()
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Button(onClick = { Together.host() }, enabled = !Together.isBusy) { Text(tr("Open a room")) }
        TextButton(onClick = { Together.dialog = TogetherDialog.Plan(null) }) { Text(tr("Plan an evening")) }
        if (Together.isBusy) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
    }
    if (Together.relay == null) TogetherHint(tr("This only works on your home network, as the relay is off in Settings."))
    HorizontalDivider()
    OutlinedTextField(
        text, { text = it; isWrong = false }, label = { Text(tr("Invite link or code")) }, singleLine = true, isError = isWrong,
        modifier = Modifier.fillMaxWidth().onEnter { join(text) },
    )
    if (isWrong) TogetherHint(tr("This is no complete invite. Copy the whole link, or type the ten letters and digits."), isError = true)
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Button(onClick = { join(text) }, enabled = text.isNotBlank() && !Together.isBusy) { Text(tr("Join")) }
        TextButton(onClick = {
            val copied = runCatching { Toolkit.getDefaultToolkit().systemClipboard.getData(DataFlavor.stringFlavor) as? String }.getOrNull().orEmpty().trim()
            text = copied.take(2_000)
            isWrong = false
        }) { Text(tr("Paste")) }
    }
}

@Composable
private fun Invited(invite: Invite, close: () -> Unit) {
    Text(tr("You are invited to watch something together. The others see your name, what your player does and where in the video it is."),
        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
    invite.relay?.let { TogetherHint(tr("It goes over {0}, encrypted so that only the room can read it.", RelayAddress(it).name)) }
    var isFull by remember { mutableStateOf(false) }
    val isTime = invite.evening?.let { InvitedEvening(invite, it) } ?: true
    if (isTime && Together.session != null) TogetherHint(tr("You leave the room you are in now."))
    NameField()
    if (isFull) TogetherHint(tr("There are {0} evenings already. Cancel one first.", EveningBook.MAX), isError = true)
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        fun join() {
            // Kept as well, for someone who has to come back
            if (invite.evening != null) Evenings.accept(invite)
            Together.join(invite)
            Together.dialog = TogetherDialog.Main
        }
        if (isTime) Button(onClick = ::join, enabled = !Together.isBusy) { Text(tr("Join")) }
        else {
            Button(onClick = {
                isFull = !Evenings.accept(invite)
                if (!isFull) Together.dialog = TogetherDialog.Main
            }) { Text(tr("Remind me")) }
            TextButton(onClick = ::join, enabled = !Together.isBusy) { Text(tr("Join now")) }
        }
        TextButton(onClick = close) { Text(tr("Cancel")) }
    }
}

private fun doingText(person: PersonState): String = when {
    person.isSilent -> tr("No answer")
    person.doing == Doing.Away -> tr("Not in the video")
    person.doing == Doing.Loading -> tr("Looking for a source")
    person.doing == Doing.Buffering -> tr("Loading")
    person.isWaitedFor -> tr("Getting ready")
    person.doing == Doing.Paused -> tr("Paused")
    person.doing == Doing.Playing -> tr("Playing")
    else -> tr("At the end")
}

private fun colorOf(person: PersonState): Color = when {
    person.isSilent || person.doing == Doing.Away -> Color(0xFF8A8D99)
    person.doing == Doing.Playing -> Color(0xFF4CC38A)
    person.doing == Doing.Loading || person.doing == Doing.Buffering -> Color(0xFFF5A623)
    else -> Color(0xFF8AB4F8)
}

/** The room that is open: who is there, how others get in, and what is different about this person's version */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RoomPanel(view: RoomView, isFollowing: Boolean = false) {
    val scope = rememberCoroutineScope()
    if (!view.hasJoined) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
            Text(tr("Looking for the room…"), color = MaterialTheme.colorScheme.onSurface)
        }
        val evening = Together.evening
        if (evening != null && (view.trouble == null || view.trouble == LinkTrouble.NoRoom)) TogetherHint(tr("The host opens it, planned for {0}. You are let in as soon as they do.", Evenings.shortText(evening.at)))
        else if (view.trouble != null) TogetherHint(Together.troubleText(view.trouble), isError = true)
        else if (!view.hasRelay) TogetherHint(tr("Without a relay only a room on the same home network is found."))
        TextButton(onClick = Together::leave) { Text(tr("Cancel")) }
        return
    }
    view.title?.let { Text(it.text(), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface, maxLines = 2, overflow = TextOverflow.Ellipsis) }
    if (!view.isConnected) TogetherHint(tr("The connection to the room is broken. Your player goes on alone until it is back."), isError = true)
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        view.people.forEach { person ->
            Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(Modifier.size(9.dp).background(colorOf(person), CircleShape))
                Column(Modifier.weight(1f)) {
                    Text(if (person.id == view.ownId) tr("{0} (you)", person.name) else person.name, color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    TogetherHint(doingText(person))
                }
                if (view.isHost && !person.isHost) {
                    IconButton(onClick = { Together.remove(person.id) }, modifier = Modifier.size(36.dp)) {
                        Icon(painterResource(Res.drawable.close), tr("Remove {0}", person.name), Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
    if (view.waitedFor.isNotEmpty()) TextButton(onClick = Together::goOn) { Text(tr("Go on without waiting")) }
    if (view.isHost) {
        val invite = Together.session?.invite
        if (invite != null) {
            var copied by remember { mutableStateOf(false) }
            HorizontalDivider()
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                SelectionContainer(Modifier.weight(1f)) {
                    Text(
                        RoomCode.shown(invite.code), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.semantics { contentDescription = invite.code.toList().joinToString(" ") },
                    )
                }
                Button(onClick = {
                    copy(invite.link())
                    copied = true
                    scope.launch {
                        delay(2_000)
                        copied = false
                    }
                }) { Text(if (copied) tr("Copied") else tr("Copy invite")) }
            }
            TogetherHint(
                if (view.hasRelay) tr("Send the invite to your friends. On the same relay or at home the code is enough.")
                else tr("Works on your home network only, as the relay is off in Settings. The code is enough there."),
            )
        }
    }
    view.trouble?.let { TogetherHint(Together.troubleText(it), isError = true) }
    SourcesPart(view, isFollowing)
    if (isFollowing && !view.isHost) ShiftPart(view)
    if (view.people.size > 1) FlowRow(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        Reaction.ALL.forEachIndexed { i, emoji ->
            Text(emoji, fontSize = 20.sp, modifier = Modifier.clip(CircleShape).clickable(role = Role.Button) { Together.react(i) }.padding(8.dp))
        }
    }
    Row {
        TextButton(onClick = Together::leave) { Text(if (view.isHost) tr("Close the room") else tr("Leave the room")) }
        // From the page of a title a room opens at once, so the way to another day is here
        if (view.isHost && view.people.size == 1 && Together.evening == null && !isFollowing) TextButton(onClick = {
            Together.leave()
            Together.dialog = TogetherDialog.Plan(view.title)
        }) { Text(tr("Plan it for later")) }
    }
}

private fun seconds(ms: Long) = "${if (ms > 0) "+" else ""}${"%.1f".format(ms / 1000.0)} s"

/** For a version of the film with another beginning */
@Composable
private fun ShiftPart(view: RoomView) {
    val room = Together.session?.room ?: return
    var shiftMs by remember(room) { mutableStateOf(room.shiftMs) }
    fun move(to: Long) {
        room.shiftMs = to
        shiftMs = room.shiftMs
    }
    val own = view.own?.lengthMs ?: 0
    val theirs = view.host?.lengthMs ?: 0
    HorizontalDivider()
    if (RoomMember.isOtherSpeed(own, theirs)) TogetherHint(tr("Your version runs at another speed than the host's, so it drifts away. Another source fits better."), isError = true)
    else if (RoomMember.isOtherCut(own, theirs)) {
        val difference = formatTime(abs(own - theirs))
        TogetherHint(if (own > theirs) tr("Your version is {0} longer than the host's. If the scenes do not match, move yours.", difference)
        else tr("Your version is {0} shorter than the host's. If the scenes do not match, move yours.", difference))
    }
    val suggested = Together.suggestedShiftMs
    if (suggested != null && abs(suggested - shiftMs) >= 500) {
        TogetherHint(tr("By the subtitles, your version is {0} off.", seconds(suggested)))
        TextButton(onClick = { move(suggested) }) { Text(tr("Match it")) }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(tr("My version"), color = MaterialTheme.colorScheme.onSurface)
            TogetherHint(if (shiftMs == 0L) tr("Same beginning") else seconds(shiftMs))
        }
        listOf(-5_000L to "-5", -500L to "-0.5", 500L to "+0.5", 5_000L to "+5").forEach { (step, text) -> TextButton(onClick = { move(shiftMs + step) }) { Text(text) } }
    }
}

/** The same in the player, where the video of this person can be offered to all */
@Composable
internal fun TogetherMenu(isFollowing: Boolean, offer: () -> Unit, close: () -> Unit) {
    Column(Modifier.widthIn(min = 300.dp, max = 360.dp).padding(horizontal = 18.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        val view = Together.view
        if (view != null) {
            RoomPanel(view, isFollowing)
            if (view.hasJoined && !isFollowing && view.isConnected) {
                TogetherHint(tr("Your player is not where the room is."))
                TextButton(onClick = {
                    offer()
                    close()
                }) { Text(tr("Show this to everybody")) }
            }
            return@Column
        }
        Text(tr("Watch together"), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
        TogetherHint(tr("Friends watch the same from their own sources, and stay with you when you pause or jump."))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { Together.host() }, enabled = !Together.isBusy) { Text(tr("Open a room")) }
            TextButton(onClick = {
                close()
                Together.dialog = TogetherDialog.Main
            }) { Text(tr("Join")) }
        }
    }
}

/** On the page of a title: opens a room for it, or shows it to the one that is open */
@Composable
internal fun TogetherPill(media: MediaEntry) {
    GhostPill(tr("Watch together"), Res.drawable.group) {
        // A show is chosen by playing one of its episodes
        Together.start(roomTitleOf(media, null).takeIf { it.movie == true })
        Together.dialog = TogetherDialog.Main
    }
}

/** At the edge of the other screens while a room is open. Says what the others watch and opens it from this person's own sources. */
@Composable
private fun RoomCard(view: RoomView, navigator: Navigator) {
    val scope = rememberCoroutineScope()
    var isLooking by remember { mutableStateOf(false) }
    var lookedFor by rememberSaveable { mutableStateOf<Long?>(null) }
    Row(
        Modifier.widthIn(max = 460.dp).clip(RoundedCornerShape(18.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest).clickable(role = Role.Button) { Together.dialog = TogetherDialog.Main }
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(painterResource(Res.drawable.group), null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurface)
        val names = view.people.filter { it.id != view.ownId }.joinToString(", ") { it.name }
        Column(Modifier.weight(1f, fill = false)) {
            Text(
                when {
                    !view.hasJoined -> tr("Looking for the room…")
                    names.isEmpty() -> tr("Nobody else is in the room yet")
                    else -> tr("Together with {0}", names)
                },
                color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            TogetherHint(view.title?.text() ?: if (view.isHost) tr("Play something, the others get it too") else tr("Nothing is chosen yet"))
        }
        val title = view.title
        if (title != null && navigator.pip == null) TextButton(enabled = !isLooking, onClick = {
            isLooking = true
            scope.launch {
                try {
                    val here = withContext(Dispatchers.IO) { Together.downloaded(title) }
                    val known = Together.known(title)
                    if (here != null) navigator.push(here) else if (known != null) navigator.push(Route.Result(known)) else openOnDefaultSource(title.name, title.year, navigator)
                } finally {
                    isLooking = false
                    lookedFor = view.opened
                }
            }
        }) { Text(if (isLooking) tr("Looking…") else tr("Find it")) }
        // Offered once they looked. It is told at the end of the dialog what the others answered.
        if (title != null && view.asking != null && names.isNotEmpty() && (lookedFor == view.opened || view.asks)) TextButton(onClick = { openSources(view) }) {
            Text(if (view.sources.isNotEmpty()) tr("See the answers") else if (view.asks) tr("Asked") else tr("Ask the others"))
        }
    }
}

/** What happens in the room, over the video. Larger on a screen that is watched from across the room. */
@Composable
internal fun TogetherNotices(view: RoomView?, notice: RoomNotice?, isLarge: Boolean, controlsVisible: Boolean, modifier: Modifier = Modifier) {
    view ?: return
    var shown by remember { mutableStateOf<RoomNotice?>(null) }
    LaunchedEffect(notice) {
        // One that is there when the player opens is old
        shown = notice ?: return@LaunchedEffect
        delay(if (notice.isReaction) 3_000 else 4_000)
        shown = null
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
    BoxWithConstraints(modifier.fillMaxSize()) {
        val text = noticeSize(maxHeight, isLarge)
        Column(
            // Below the title while that shows, and never where subtitles are
            Modifier.align(Alignment.TopEnd).padding(top = if (controlsVisible) 84.dp else (text.value * 1.4f).dp, end = (text.value * 1.7f).dp),
            horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy((text.value / 2).dp),
        ) {
            if (isLong && waitedFor.isNotEmpty()) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (controlsVisible) TextButton(onClick = Together::goOn, modifier = Modifier.background(Color.Black.copy(alpha = 0.7f), RoundedCornerShape(50))) {
                    Text(tr("Go on without waiting"), color = Color.White)
                }
                Bubble(tr("Waiting for {0}", waitedFor.joinToString(", ") { it.name }), text)
            }
            if (!view.isConnected && view.hasJoined) Bubble(tr("Lost the others, looking for them again"), text)
            var last by remember { mutableStateOf(shown) }
            if (shown != null) last = shown
            AnimatedVisibility(shown != null, enter = fadeIn(), exit = fadeOut()) { last?.let { Bubble(it.text, text) } }
        }
    }
}

/** The letters are as high as a part of the screen, so they can be read from as far away as the subtitles */
internal fun noticeSize(height: Dp, isLarge: Boolean): TextUnit = if (isLarge) (height.value * 0.028f).coerceIn(16f, 60f).sp else 14.sp

@Composable
private fun Bubble(text: String, size: TextUnit) = Text(
    text, color = Color.White, fontSize = size, lineHeight = size * 1.3f, maxLines = 1, overflow = TextOverflow.Ellipsis,
    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.background(Color.Black.copy(alpha = 0.7f), RoundedCornerShape(50))
        .padding(horizontal = (size.value * 1.1f).dp, vertical = (size.value * 0.55f).dp),
)

/** The part of Settings about it */
@Composable
internal fun TogetherSettings() {
    val settings by AppData.settings.collectAsState()
    var address by remember { mutableStateOf(settings.togetherRelay) }
    val isOff = RelayAddress.isOff(address)
    val read = RelayAddress.read(address)
    TogetherHint(tr("Friends in other places are reached over CloudStream's relay. It cannot read anything, but it sees the internet addresses that connect. You can enter the address of your own instead, the folder relay of the source code tells how to set one up. Write off to only watch together on your home network."))
    NameField()
    OutlinedTextField(
        address, { value ->
            address = value.take(300)
            // Half an address is not kept, an empty one stands for the app's own relay
            if (address.isBlank() || RelayAddress.isOff(address)) AppData.updateSettings { it.copy(togetherRelay = address.trim().lowercase()) }
            else RelayAddress.read(address)?.let { relay -> AppData.updateSettings { it.copy(togetherRelay = relay.text()) } }
        },
        label = { Text(tr("Address of your relay")) }, placeholder = { Text("https://together.name.workers.dev/#key") }, singleLine = true,
        isError = address.isNotBlank() && !isOff && read == null, modifier = Modifier.fillMaxWidth(),
    )
    when {
        address.isBlank() -> Unit
        isOff -> TogetherHint(tr("Only your home network"))
        read == null -> TogetherHint(tr("This is no address of a relay"), isError = true)
        read.key.isEmpty() -> TogetherHint(tr("There is no key after the #, so you can only open rooms there if the relay is for everybody."), isError = true)
        else -> TogetherHint(tr("Your invites have the address, but not the key."))
    }
}
