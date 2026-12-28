package com.lagradost.cloudstream3.ui.remote

import android.os.SystemClock
import android.text.format.DateUtils
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.lagradost.cloudstream3.APIHolder.getApiFromNameNull
import com.lagradost.cloudstream3.CommonActivity.activity
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.desktopsync.ComputerRemote
import com.lagradost.cloudstream3.desktopsync.ComputerShown
import com.lagradost.cloudstream3.ui.quicksearch.QuickSearchFragment
import com.lagradost.cloudstream3.ui.result.START_ACTION_HAND_OVER
import com.lagradost.cloudstream3.utils.AppContextUtils.getNameFull
import com.lagradost.cloudstream3.utils.AppContextUtils.loadResult
import com.lagradost.cloudstream4.compose.BlackButton
import com.lagradost.cloudstream4.compose.Screen
import com.lagradost.cloudstream4.compose.SingleSelectDialog
import com.lagradost.cloudstream4.compose.WhiteButton
import com.lagradost.cloudstream4.compose.WhiteIconButton
import com.lagradost.cloudstream4.sync.RemoteAction
import com.lagradost.cloudstream4.sync.RemoteSkip
import com.lagradost.cloudstream4.sync.RemoteState
import com.lagradost.cloudstream4.sync.RemoteTrack
import com.mihon.material.AppBar
import com.mihon.material.Scaffold
import com.mihon.material.padding
import com.mihon.presentation.LocalBackPress
import com.mihon.presentation.settings.widget.TextPreferenceWidget
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToLong

/** What a paired computer plays, with everything that can be changed about it. See [ComputerRemote] for the connection. */
object ComputerRemoteScreen : Screen {
    private const val JUMP_MS = 10_000L
    private const val DELAY_STEP_MS = 100L
    private val sleepMinutes = listOf(15, 30, 45, 60, 90)

    @Composable
    override fun Content() {
        val shown by ComputerRemote.shown.collectAsState()
        val back = LocalBackPress.current
        Scaffold(
            // As in the settings, the fragment keeps clear of the system's bars
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            topBar = {
                AppBar(title = stringResource(R.string.computer_remote), subtitle = shown?.name, navigateUp = back, scrollBehavior = it)
            },
        ) { padding ->
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.TopCenter) {
                val now = shown ?: return@Box
                val state = now.state
                val failure = now.failure
                when {
                    !now.isConnected && failure != null -> Message(stringResource(failure), waits = true)
                    state == null -> Message(stringResource(R.string.computer_remote_connecting_format, now.name), waits = true)
                    state.locked -> Message(stringResource(R.string.computer_remote_locked))
                    !state.isOpen -> Message(stringResource(R.string.computer_remote_nothing))
                    else -> Playing(now, state)
                }
            }
        }
    }

    @Composable
    private fun Message(text: String, waits: Boolean = false) = Column(
        Modifier.fillMaxSize().padding(MaterialTheme.padding.large),
        verticalArrangement = Arrangement.spacedBy(MaterialTheme.padding.medium, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(painterResource(R.drawable.ic_baseline_computer_24), contentDescription = null, modifier = Modifier.size(48.dp))
        Text(text, textAlign = TextAlign.Center)
        if (waits) CircularProgressIndicator(Modifier.size(24.dp), color = MaterialTheme.colorScheme.onBackground, strokeWidth = 2.dp)
    }

    @Composable
    private fun Playing(shown: ComputerShown, state: RemoteState) = Column(
        Modifier.widthIn(max = 560.dp).verticalScroll(rememberScrollState()).padding(vertical = MaterialTheme.padding.small),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
    ) {
        val inside = Modifier.fillMaxWidth().padding(horizontal = MaterialTheme.padding.medium)
        (state.picture ?: state.title?.poster)?.let {
            AsyncImage(
                model = it, contentDescription = null, contentScale = ContentScale.Crop,
                modifier = inside.aspectRatio(16f / 9f).clip(RoundedCornerShape(10.dp)),
            )
        }
        Text(state.title?.name.orEmpty(), inside, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
        val context = LocalContext.current
        state.episode?.let { context.getNameFull(it.name, it.episode, it.season) }?.ifBlank { null }?.let {
            Text(it, inside, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }

        if (state.stillWatching) {
            Text(stringResource(R.string.computer_remote_still_watching), inside, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
            WhiteButton(stringResource(R.string.computer_remote_keep_watching), inside) { ComputerRemote.act(RemoteAction.KeepWatching) }
        }

        // Counts on by itself between what the computer says
        var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
        LaunchedEffect(shown) {
            while (true) {
                now = SystemClock.elapsedRealtime()
                if (!state.playing && state.sleepMs == null) break
                delay(500)
            }
        }
        Position(shown.positionMs(now), state.lengthMs, inside)
        Buttons(state)
        RemoteSkip.entries.firstOrNull { it.name == state.skip }?.let { skip ->
            WhiteButton(stringResource(R.string.skip_type_format, stringResource(skip.text)), inside) { ComputerRemote.act(RemoteAction.Skip) }
        }
        Volume(state, inside)
        Choices(state, shown.sleepMs(now))
        GoOnHere(shown, state, inside)
    }

    @get:StringRes
    private val RemoteSkip.text: Int
        get() = when (this) {
            RemoteSkip.Intro -> R.string.skip_type_intro
            RemoteSkip.Recap -> R.string.skip_type_recap
            RemoteSkip.Preview -> R.string.skip_type_preview
            RemoteSkip.Credits -> R.string.skip_type_credits
        }

    @Composable
    private fun Position(positionMs: Long, lengthMs: Long, modifier: Modifier) {
        // A live channel has no end to seek to
        if (lengthMs <= 0) return
        var dragged by remember { mutableStateOf<Float?>(null) }
        val place = dragged?.roundToLong() ?: positionMs
        val description = stringResource(R.string.computer_remote_position)
        val time = DateUtils.formatElapsedTime(place / 1000)
        val length = DateUtils.formatElapsedTime(lengthMs / 1000)
        Column(modifier) {
            Slider(
                value = place.toFloat().coerceIn(0f, lengthMs.toFloat()), valueRange = 0f..lengthMs.toFloat(),
                onValueChange = { dragged = it },
                // Only where it is let go of, the computer would load every place in between
                onValueChangeFinished = {
                    dragged?.let { ComputerRemote.act(RemoteAction.SeekTo, it.roundToLong()) }
                    dragged = null
                },
                modifier = Modifier.semantics {
                    contentDescription = description
                    stateDescription = "$time / $length"
                },
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(time, style = MaterialTheme.typography.bodySmall)
                Text(length, style = MaterialTheme.typography.bodySmall)
            }
        }
    }

    @Composable
    private fun Buttons(state: RemoteState) = Row(
        Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically,
    ) {
        val seekable = state.lengthMs > 0
        Press(R.drawable.netflix_skip_back, R.string.computer_remote_back, seekable, seconds = true) { ComputerRemote.act(RemoteAction.SeekBy, -JUMP_MS) }
        Press(
            if (state.playing) R.drawable.ic_baseline_pause_24 else R.drawable.ic_baseline_play_arrow_24,
            if (state.playing) R.string.pause else R.string.home_play, size = 56,
        ) { ComputerRemote.act(if (state.playing) RemoteAction.Pause else RemoteAction.Play) }
        Press(R.drawable.netflix_skip_forward, R.string.computer_remote_forward, seekable, seconds = true) { ComputerRemote.act(RemoteAction.SeekBy, JUMP_MS) }
        Press(R.drawable.ic_baseline_skip_next_24, R.string.next_episode, state.hasNext) { ComputerRemote.act(RemoteAction.Next) }
    }

    @Composable
    private fun Press(@DrawableRes icon: Int, @StringRes name: Int, enabled: Boolean = true, size: Int = 36, seconds: Boolean = false, onClick: () -> Unit) =
        WhiteIconButton(onClick, Modifier.size((size + 20).dp), enabled = enabled) {
            Box(contentAlignment = Alignment.Center) {
                Icon(painterResource(icon), stringResource(name), Modifier.size(size.dp))
                // The arrow is a circle with room for the number, as in the player
                if (seconds) Text("10", style = MaterialTheme.typography.labelSmall)
            }
        }

    @Composable
    private fun Volume(state: RemoteState, modifier: Modifier) = Row(
        modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
    ) {
        val name = stringResource(R.string.computer_remote_volume)
        var dragged by remember { mutableStateOf<Float?>(null) }
        val volume = dragged ?: state.volume.toFloat()
        Icon(painterResource(if (volume <= 0f) R.drawable.ic_baseline_volume_mute_24 else R.drawable.ic_baseline_volume_up_24), contentDescription = null)
        Slider(
            value = volume.coerceIn(0f, state.maxVolume.toFloat()), valueRange = 0f..state.maxVolume.toFloat(),
            onValueChange = {
                dragged = it
                ComputerRemote.act(RemoteAction.Volume, it.roundToLong())
            },
            onValueChangeFinished = { dragged = null },
            modifier = Modifier.weight(1f).semantics { contentDescription = name },
        )
        Text("${volume.roundToLong()}%", style = MaterialTheme.typography.bodySmall)
    }

    private enum class Choice { Audio, Subtitles, Sleep }

    @Composable
    private fun Choices(state: RemoteState, sleepMs: Long?) = Column(Modifier.fillMaxWidth()) {
        var open by remember { mutableStateOf<Choice?>(null) }
        val off = stringResource(R.string.none)
        if (state.audio.size > 1) TextPreferenceWidget(
            title = stringResource(R.string.audio_tracks), subtitle = state.audio.nameOf(state.audioId),
            icon = painterResource(R.drawable.ic_baseline_equalizer_24), onPreferenceClick = { open = Choice.Audio },
        )
        if (state.subtitles.isNotEmpty()) TextPreferenceWidget(
            title = stringResource(R.string.computer_remote_subtitles), subtitle = state.subtitles.nameOf(state.subtitleId) ?: off,
            icon = painterResource(R.drawable.ic_baseline_subtitles_24), onPreferenceClick = { open = Choice.Subtitles },
        )
        if (state.subtitleId != null) TextPreferenceWidget(
            title = stringResource(R.string.subtitle_offset_title), subtitle = stringResource(R.string.computer_remote_ms_format, state.subtitleDelayMs),
            icon = painterResource(R.drawable.ic_outline_subtitles_24),
            widget = {
                Row {
                    fun by(ms: Long) = ComputerRemote.act(RemoteAction.SubtitleDelay, state.subtitleDelayMs + ms)
                    Press(R.drawable.baseline_remove_24, R.string.computer_remote_subtitles_earlier, size = 24) { by(-DELAY_STEP_MS) }
                    Press(R.drawable.ic_baseline_add_24, R.string.computer_remote_subtitles_later, size = 24) { by(DELAY_STEP_MS) }
                }
            },
            // Back to where they were
            onPreferenceClick = { ComputerRemote.act(RemoteAction.SubtitleDelay, 0) },
        )
        val atEnd = stringResource(R.string.computer_remote_sleep_end)
        TextPreferenceWidget(
            title = stringResource(R.string.computer_remote_sleep),
            subtitle = when {
                state.sleepAtEnd -> atEnd
                sleepMs != null -> stringResource(R.string.computer_remote_sleep_format, ((sleepMs + 59_999) / 60_000).toInt())
                else -> off
            },
            icon = painterResource(R.drawable.hourglass_24), onPreferenceClick = { open = Choice.Sleep },
        )

        val close = { open = null }
        when (open) {
            null -> Unit
            Choice.Audio -> Select(R.string.audio_tracks, state.audio.map { it.name }, state.audio.indexOfFirst { it.id == state.audioId }, close) {
                state.audio.getOrNull(it)?.let { track -> ComputerRemote.act(RemoteAction.Audio, track = track.id) }
            }

            Choice.Subtitles -> Select(
                R.string.computer_remote_subtitles, listOf(off) + state.subtitles.map { it.name },
                state.subtitles.indexOfFirst { it.id == state.subtitleId } + 1, close,
            ) {
                // The first one is none
                val track = if (it == 0) null else state.subtitles.getOrNull(it - 1) ?: return@Select
                ComputerRemote.act(RemoteAction.Subtitle, track = track?.id)
            }

            Choice.Sleep -> Select(
                R.string.computer_remote_sleep, listOf(off, atEnd) + sleepMinutes.map { stringResource(R.string.computer_remote_sleep_format, it) },
                when {
                    state.sleepAtEnd -> 1
                    sleepMs == null -> 0
                    else -> -1
                }, close,
            ) {
                when (it) {
                    0 -> ComputerRemote.act(RemoteAction.Sleep, 0)
                    1 -> ComputerRemote.act(RemoteAction.SleepAtEnd)
                    else -> ComputerRemote.act(RemoteAction.Sleep, sleepMinutes[it - 2].toLong())
                }
            }
        }
    }

    private fun List<RemoteTrack>.nameOf(id: String?) = firstOrNull { it.id == id }?.name

    @Composable
    private fun Select(@StringRes title: Int, names: List<String>, selected: Int, close: () -> Unit, picked: (Int) -> Unit) = SingleSelectDialog(
        title = stringResource(title), entries = names, selectedIndex = selected,
        dismissText = stringResource(R.string.cancel), dismiss = close,
        confirm = {
            picked(it)
            close()
        },
    )

    /** Pauses it there and plays it here from the same place */
    @Composable
    private fun GoOnHere(shown: ComputerShown, state: RemoteState, modifier: Modifier) {
        val scope = rememberCoroutineScope()
        val title = state.title?.takeIf { it.url.isNotEmpty() } ?: return
        var leaving by remember { mutableStateOf(false) }
        BlackButton(stringResource(R.string.computer_remote_here), modifier) {
            if (leaving) return@BlackButton
            leaving = true
            val value = ComputerRemote.HandOver(
                state.episode?.hash, state.episode?.season, state.episode?.episode, shown.positionMs(), state.lengthMs,
            )
            scope.launch {
                ComputerRemote.pauseThere()
                leaving = false
                if (getApiFromNameNull(title.api) == null) {
                    showToast(R.string.computer_remote_no_extension)
                    QuickSearchFragment.pushSearch(activity, title.name)
                } else {
                    ComputerRemote.handOver(value)
                    loadResult(title.url, title.api, title.name, START_ACTION_HAND_OVER)
                }
            }
        }
    }
}
