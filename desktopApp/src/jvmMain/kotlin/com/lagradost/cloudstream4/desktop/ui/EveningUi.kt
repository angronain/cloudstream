package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.generated.resources.Res
import com.lagradost.cloudstream4.desktop.generated.resources.group
import com.lagradost.cloudstream4.desktop.together.Evenings
import com.lagradost.cloudstream4.desktop.together.Together
import com.lagradost.cloudstream4.desktop.together.TogetherDialog
import com.lagradost.cloudstream4.desktop.together.text
import com.lagradost.cloudstream4.together.Evening
import com.lagradost.cloudstream4.together.EveningBook
import com.lagradost.cloudstream4.together.EveningPick
import com.lagradost.cloudstream4.together.Invite
import com.lagradost.cloudstream4.together.PlannedEvening
import com.lagradost.cloudstream4.together.RoomTitle
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.painterResource

/** Null while it is looked up, and for good if it is not for this profile */
@Composable
private fun rememberTitle(evening: PlannedEvening): RoomTitle? = produceState<RoomTitle?>(null, evening) { value = Evenings.titleOf(evening) }.value

/** Chooses a day and a time. Only steps, so it works the same with the mouse, the keyboard and a screen reader. */
@Composable
internal fun PlanEvening(title: RoomTitle?, close: () -> Unit) {
    var at by remember { mutableStateOf(EveningPick.first(System.currentTimeMillis())) }
    var saysTitle by remember { mutableStateOf(true) }
    var isWrong by remember { mutableStateOf(false) }
    fun move(days: Int = 0, minutes: Int = 0) {
        at = EveningPick.moved(at, days, minutes, System.currentTimeMillis())
    }
    Text(tr("Your friends get an invite for later and are reminded shortly before. You open the room when it is time."), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
    Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
        Text(Evenings.dayText(at), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
        Text(Evenings.timeText(at), style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.onSurface)
    }
    StepRow(tr("Day"), listOf("-7" to { move(days = -7) }, "-1" to { move(days = -1) }, "+1" to { move(days = 1) }, "+7" to { move(days = 7) }))
    StepRow(tr("Time"), listOf("-1 h" to { move(minutes = -60) }, "-15 min" to { move(minutes = -15) }, "+15 min" to { move(minutes = 15) }, "+1 h" to { move(minutes = 60) }))
    title?.let {
        Row(Modifier.fillMaxWidth().toggleable(saysTitle, role = Role.Checkbox) { value -> saysTitle = value }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Checkbox(saysTitle, onCheckedChange = null)
            Column {
                Text(it.text(), color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                TogetherHint(tr("Say in the invite what you will watch"))
            }
        }
    }
    if (Together.relay == null) TogetherHint(tr("Works on your home network only. For friends elsewhere set up a relay in Settings before you plan."))
    if (isWrong) TogetherHint(tr("There are {0} evenings already. Cancel one first.", EveningBook.MAX), isError = true)
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Button(onClick = {
            isWrong = Evenings.plan(Evening(at, title?.takeIf { saysTitle }), Together.relay) == null
            if (!isWrong) Together.dialog = TogetherDialog.Main
        }) { Text(tr("Plan it")) }
        TextButton(onClick = close) { Text(tr("Cancel")) }
    }
}

@Composable
private fun StepRow(name: String, steps: List<Pair<String, () -> Unit>>) = Row(verticalAlignment = Alignment.CenterVertically) {
    Text(name, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurface)
    steps.forEach { (text, step) -> TextButton(onClick = step) { Text(text) } }
}

/** All that are planned, in the dialog of rooms */
@Composable
internal fun PlannedEvenings() {
    val evenings by Evenings.book.evenings.collectAsState()
    evenings.forEach { evening -> PlannedEveningPart(evening) }
    if (evenings.isNotEmpty()) HorizontalDivider()
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PlannedEveningPart(evening: PlannedEvening) {
    var isCopied by remember(evening.invite.code) { mutableStateOf(false) }
    var isCancelling by remember(evening.invite.code) { mutableStateOf(false) }
    LaunchedEffect(isCopied) {
        if (isCopied) {
            delay(2_000)
            isCopied = false
        }
    }
    Column {
        Text(Evenings.shortText(evening.at), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
        TogetherHint(listOfNotNull(if (evening.isOwn) tr("Planned by you") else tr("You are invited"), rememberTitle(evening)?.text()).joinToString(" · "))
        if (evening.isOwn && evening.invite.relay != Together.relay?.url) TogetherHint(tr("Your relay is another one since then, so this invite leads nowhere. Plan it again and send the new one."), isError = true)
        if (isCancelling) {
            if (evening.isOwn) TogetherHint(tr("Your friends are not told, their app still reminds them. Tell them yourself."))
            Row {
                TextButton(onClick = { Evenings.book.cancel(evening.invite.code) }) { Text(tr("Cancel it")) }
                TextButton(onClick = { isCancelling = false }) { Text(tr("Keep it")) }
            }
        } else FlowRow {
            TextButton(onClick = { Together.openEvening(evening) }, enabled = !Together.isBusy) { Text(if (evening.isOwn) tr("Open the room") else tr("Join")) }
            if (evening.isOwn) TextButton(onClick = {
                copy(Evenings.message(evening))
                isCopied = true
            }) { Text(if (isCopied) tr("Copied") else tr("Copy invite")) }
            TextButton(onClick = { isCancelling = true }) { Text(if (evening.isOwn) tr("Cancel the evening") else tr("Not coming")) }
        }
    }
}

/** The part of an invite that says when. True once it is near enough to join. */
@Composable
internal fun InvitedEvening(invite: Invite, evening: Evening): Boolean {
    val title by produceState<RoomTitle?>(null, evening) { value = evening.title?.takeIf { Evenings.isAllowed(it) } }
    Column {
        Text(Evenings.dayText(evening.at), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
        Text(Evenings.timeText(evening.at), style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.onSurface)
        TogetherHint(listOfNotNull(tr("In your time zone"), title?.text()).joinToString(" · "))
    }
    return remember(invite) { System.currentTimeMillis() > evening.at - EveningBook.REMIND_BEFORE_MS }
}

/** Today's evening, null while a room is open already */
@Composable
internal fun rememberEveningToday(): PlannedEvening? {
    val evenings by Evenings.book.evenings.collectAsState()
    if (evenings.isEmpty() || Together.session != null) return null
    val now by produceState(System.currentTimeMillis()) {
        while (true) {
            delay(60_000)
            value = System.currentTimeMillis()
        }
    }
    return Evenings.today(evenings, now)
}

/** One quiet line on Home, on that day only */
@Composable
internal fun EveningCard(evening: PlannedEvening) {
    Row(
        Modifier.padding(start = 40.dp, end = 40.dp, top = 20.dp).fillMaxWidth().softCard().clickable(role = Role.Button) { Together.dialog = TogetherDialog.Main }
            .padding(start = 20.dp, end = 12.dp).height(56.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Icon(painterResource(Res.drawable.group), null, Modifier.size(22.dp))
        val title = rememberTitle(evening)?.text()
        Text(
            listOfNotNull(tr("Watching together today at {0}", Evenings.timeText(evening.at)), title).joinToString(" · "),
            Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        TextButton(onClick = {
            Together.openEvening(evening)
            Together.dialog = TogetherDialog.Main
        }, enabled = !Together.isBusy) { Text(if (evening.isOwn) tr("Open the room") else tr("Join")) }
    }
}
