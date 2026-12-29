package com.lagradost.cloudstream3.together

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.ui.settings.Choice
import com.lagradost.cloudstream3.ui.settings.Globals.EMULATOR
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.ui.settings.PadKey
import com.lagradost.cloudstream3.ui.settings.Typed
import com.lagradost.cloudstream3.utils.UIHelper.clipboardHelper
import com.lagradost.cloudstream3.utils.txt
import com.lagradost.cloudstream4.compose.ActionDialog
import com.lagradost.cloudstream4.together.Evening
import com.lagradost.cloudstream4.together.EveningBook
import com.lagradost.cloudstream4.together.EveningPick
import com.lagradost.cloudstream4.together.PlannedEvening
import com.lagradost.cloudstream4.together.RoomCode
import com.lagradost.cloudstream4.together.RoomTitle

/** What was chosen so far in the dialog that plans an evening */
internal class EveningChoice(val title: RoomTitle?) {
    var at by mutableStateOf(EveningPick.first(System.currentTimeMillis()))
        private set
    var saysTitle by mutableStateOf(true)
    var isFull by mutableStateOf(false)
        private set

    fun move(days: Int = 0, minutes: Int = 0) {
        at = EveningPick.moved(at, days, minutes, System.currentTimeMillis())
    }

    fun plan(): PlannedEvening? = Evenings.plan(Evening(at, title?.takeIf { saysTitle })).also { isFull = it == null }
}

@Composable
private fun Moment(at: Long) {
    val context = LocalContext.current
    Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
        Text(Evenings.dayText(at), style = MaterialTheme.typography.titleMedium)
        Text(Evenings.timeText(context, at), style = MaterialTheme.typography.headlineMedium)
    }
}

/** Only steps, so it works the same by touch and with a remote */
@Composable
internal fun PlanEvening(choice: EveningChoice) {
    val context = LocalContext.current
    val relay by TogetherSettings.relay.collectAsState()
    val focus = remember { FocusRequester() }
    Text(stringResource(R.string.together_plan_des), style = MaterialTheme.typography.bodyMedium)
    // Up here, as a remote only gets to the end of what has buttons
    if (relay == null) Hint(stringResource(R.string.together_plan_home))
    if (choice.isFull) Hint(stringResource(R.string.together_plan_full_format, EveningBook.MAX), isError = true)
    Moment(choice.at)
    Steps(stringResource(R.string.together_plan_day), listOf(-7, -1, 1, 7), focus) { choice.move(days = it) }
    Steps(stringResource(R.string.together_plan_minutes), listOf(-60, -15, 15, 60)) { choice.move(minutes = it) }
    choice.title?.let { title ->
        Choice(stringResource(R.string.together_plan_title_format, title.text(context)), stringResource(if (choice.saysTitle) R.string.yes else R.string.no)) { choice.saysTitle = !choice.saysTitle }
    }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
}

@Composable
private fun Steps(name: String, steps: List<Int>, focus: FocusRequester? = null, step: (Int) -> Unit) {
    Text(name, style = MaterialTheme.typography.bodyLarge)
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        steps.forEach { by ->
            val text = if (by > 0) "+$by" else "$by"
            // The remote starts at one day later
            PadKey(text, "$name $text", Modifier.weight(1f).then(if (focus != null && by == 1) Modifier.focusRequester(focus) else Modifier)) { step(by) }
        }
    }
}

/** Those that are planned, each of them opens [PlannedEveningPart] */
@Composable
internal fun PlannedEvenings() {
    val context = LocalContext.current
    val evenings by Evenings.book.evenings.collectAsState()
    evenings.forEach { evening ->
        Choice(Evenings.fullText(context, evening.at), detailsOf(evening)) { Together.dialog.value = TogetherDialog.Planned(evening.invite.code) }
    }
}

@Composable
private fun detailsOf(evening: PlannedEvening): String {
    val context = LocalContext.current
    val title by produceState<RoomTitle?>(null, evening) { value = Evenings.titleOf(evening) }
    return listOfNotNull(stringResource(if (evening.isOwn) R.string.together_plan_own else R.string.together_plan_invited), title?.text(context)).joinToString(" · ")
}

@Composable
internal fun PlannedEveningPart(evening: PlannedEvening) {
    val context = LocalContext.current
    val relay by TogetherSettings.relay.collectAsState()
    var isCancelling by remember { mutableStateOf(false) }
    if (isCancelling) ActionDialog(
        title = stringResource(R.string.together_plan_cancel), text = stringResource(R.string.together_plan_cancel_info), confirmText = stringResource(R.string.ok), dismissText = stringResource(R.string.cancel),
        dismiss = { isCancelling = false },
        confirm = {
            Evenings.cancel(evening)
            Together.dialog.value = TogetherDialog.Main
        },
    )
    Moment(evening.at)
    Hint(detailsOf(evening))
    if (evening.isOwn && evening.invite.relay != relay?.url) Hint(stringResource(R.string.together_plan_relay), isError = true)
    Choice(stringResource(if (evening.isOwn) R.string.together_plan_open else R.string.together_join), first = true) {
        Together.openEvening(evening)
        Together.dialog.value = TogetherDialog.Main
    }
    if (evening.isOwn) {
        // Nothing to send it with on a TV, there the code is read out
        if (isLayout(TV or EMULATOR)) {
            Typed(RoomCode.shown(evening.invite.code), spoken = evening.invite.code.toList().joinToString(" "))
            Hint(stringResource(if (evening.invite.relay != null) R.string.together_invite_relay else R.string.together_invite_home))
        } else {
            Choice(stringResource(R.string.together_share)) { context.share(Evenings.message(context, evening)) }
            Choice(stringResource(R.string.together_copy)) { clipboardHelper(txt(R.string.together), Evenings.message(context, evening)) }
        }
    }
    Choice(stringResource(if (evening.isOwn) R.string.together_plan_cancel else R.string.together_plan_decline)) {
        if (evening.isOwn) isCancelling = true else {
            Evenings.cancel(evening)
            Together.dialog.value = TogetherDialog.Main
        }
    }
}

/** The part of an invite that says when */
@Composable
internal fun InvitedEvening(evening: Evening) {
    val context = LocalContext.current
    val title by produceState<RoomTitle?>(null, evening) { value = evening.title?.takeIf { Evenings.isAllowed(it) } }
    Moment(evening.at)
    Hint(listOfNotNull(stringResource(R.string.together_plan_zone), title?.text(context)).joinToString(" · "))
}
