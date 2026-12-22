package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.player.SleepMode
import com.lagradost.cloudstream4.desktop.player.SleepTimer

/** Minutes left, rounded up so it never says 0 while it runs */
fun sleepMinutesLeft(remainingMs: Long): Long = (remainingMs + 59_999) / 60_000

/** The choices of the player's sleep timer menu, with the time left while it runs */
@Composable
fun SleepTimerItems(timer: SleepTimer, mode: SleepMode, close: () -> Unit) {
    @Composable
    fun item(label: String, selected: Boolean, choose: () -> Unit) = DropdownMenuItem(
        text = { Text(if (selected) "✓ $label" else label) },
        onClick = {
            close()
            choose()
        },
    )
    timer.remainingMs?.let { remaining ->
        DropdownMenuItem(text = { Text(tr("Pauses in {0} min", sleepMinutesLeft(remaining))) }, onClick = {}, enabled = false)
        HorizontalDivider()
    }
    item(tr("Off"), mode == SleepMode.Off, timer::cancel)
    SleepTimer.CHOICES.forEach { minutes ->
        item(tr("{0} minutes", minutes), (mode as? SleepMode.At)?.minutes == minutes) { timer.start(minutes) }
    }
    item(tr("End of episode"), mode == SleepMode.EndOfEpisode, timer::startEndOfEpisode)
}
