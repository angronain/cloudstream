package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.ui.focus.focusProperties
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream4.desktop.player.SubtitleLanguage
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.failover.Elsewhere
import com.lagradost.cloudstream4.desktop.failover.OtherMatch
import kotlinx.coroutines.delay

/** The extension the player went on with, for as long as that is news. [plays] once its video does */
@Composable
internal fun rememberContinuing(viewModel: PlayerViewModel, extension: String?, plays: Boolean): String? {
    var shown by remember(viewModel, extension) { mutableStateOf<String?>(null) }
    LaunchedEffect(viewModel, extension, plays) {
        if (extension == null || !plays) return@LaunchedEffect
        shown = extension
        delay(10_000)
        shown = null
    }
    return shown
}

/** Says where the video goes on, with the way back */
@Composable
internal fun ContinuingNotice(extension: String, onBack: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier.clip(RoundedCornerShape(50)).background(Color.Black.copy(alpha = 0.7f)).padding(start = 18.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(tr("Continuing with {0}", extension), color = Color.White, style = MaterialTheme.typography.bodyMedium)
        Text(
            tr("Go back"), color = Color.White, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(start = 10.dp).clip(RoundedCornerShape(50)).focusProperties { canFocus = false }
                .clickable(role = Role.Button, onClick = onBack).padding(horizontal = 12.dp, vertical = 6.dp),
        )
    }
}

private fun OtherMatch.details(): String = listOfNotNull(
    extension,
    year?.toString(),
    episode?.let { e -> season?.let { tr("S{0} E{1}", it, e) } ?: tr("Episode {0}", e) },
    when (dub) {
        DubStatus.Dubbed -> tr("Dubbed")
        DubStatus.Subbed -> tr("Subbed")
        else -> null
    },
    language?.let { SubtitleLanguage.name(it) },
).joinToString(" · ")

/** Pages that may be the title, for the person to tell */
@Composable
internal fun OtherMatches(matches: List<OtherMatch>, onPick: (OtherMatch) -> Unit, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth().heightIn(max = 260.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        matches.forEach { match ->
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Color.White.copy(alpha = 0.1f)).focusProperties { canFocus = false }
                    .clickable(role = Role.Button) { onPick(match) }.padding(horizontal = 14.dp, vertical = 9.dp),
            ) {
                Text(match.name, color = Color.White, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(match.details(), color = Color.White.copy(alpha = 0.65f), style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** What is asked for the person with "Look in other extensions", over the video that goes on */
@Composable
internal fun OtherExtensionsPanel(elsewhere: Elsewhere, onPick: (OtherMatch) -> Unit, onClose: () -> Unit, modifier: Modifier = Modifier) {
    Surface(modifier.width(520.dp), shape = RoundedCornerShape(20.dp), color = Color(0xF0101014)) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(tr("Other extensions"), color = Color.White, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                TextButton(onClick = onClose) { Text(tr("Close")) }
            }
            if (elsewhere.isListing) LinearProgressIndicator(Modifier.fillMaxWidth())
            when {
                elsewhere.candidates.isNotEmpty() -> OtherMatches(elsewhere.candidates, onPick)
                elsewhere.isListing -> Text(tr("Looking in other extensions…"), color = Color.White.copy(alpha = 0.8f))
                else -> Text(tr("No other extension has this title"), color = Color.White.copy(alpha = 0.8f))
            }
        }
    }
}

/** The end of the source menu. [back] is the title's own extension while another one plays */
@Composable
internal fun OtherExtensionItems(back: String?, onLook: () -> Unit, onBack: () -> Unit) {
    HorizontalDivider()
    if (back != null) DropdownMenuItem(text = { Text(tr("Back to {0}", back)) }, onClick = onBack)
    DropdownMenuItem(text = { Text(tr("Look in other extensions")) }, onClick = onLook)
}
