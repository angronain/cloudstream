package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.SeekPreviewMode
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.player.VlcEngine
import com.lagradost.cloudstream4.desktop.player.preview.SeekPreview
import com.lagradost.cloudstream4.desktop.player.preview.SeekPreviews
import com.lagradost.cloudstream4.desktop.player.preview.isDownload
import com.lagradost.cloudstream4.desktop.player.preview.previewsAllowed
import kotlinx.coroutines.delay
import kotlin.math.abs

/**
 * The preview pictures of [link], which [engine] plays, null when there are none. [onCutOff] when the host stopped sending
 * the video because of them, it then has to be opened again.
 */
@Composable
fun rememberSeekPreviews(engine: VlcEngine, link: ExtractorLink?, mode: SeekPreviewMode, isLive: Boolean, onCutOff: () -> Unit): SeekPreviews? {
    // VLC corrects the length of some streams as it plays, by too little to start over for
    var lengthMs by remember(link) { mutableStateOf(0L) }
    LaunchedEffect(link) {
        snapshotFlow { engine.lengthMs }.collect { if (abs(it - lengthMs) > it / 50) lengthMs = it }
    }
    val allowed = link != null && previewsAllowed(mode, link.isDownload(), isLive, engine.remote != null, lengthMs)
    val previews = remember(link, allowed, lengthMs) { if (allowed) SeekPreviews.of(link!!, lengthMs) else null }
    DisposableEffect(previews) { onDispose { previews?.close() } }
    LaunchedEffect(previews) {
        previews ?: return@LaunchedEffect
        snapshotFlow { engine.timeMs }.collect(previews::time)
    }
    LaunchedEffect(previews) {
        previews ?: return@LaunchedEffect
        snapshotFlow { engine.isBuffering }.collect(previews::buffering)
    }
    val currentOnCutOff by rememberUpdatedState(onCutOff)
    LaunchedEffect(previews) {
        previews ?: return@LaunchedEffect
        while (true) {
            delay(1_000)
            // The end is looked at by the player, which would go on to the next episode
            if (!engine.hasFinished && previews.cutOff(engine.timeMs, engine.isPlaying || engine.isBuffering, false)) currentOnCutOff()
        }
    }
    return previews
}

private val PREVIEW_WIDTH = 240.dp
private val PREVIEW_HEIGHT = 150.dp

/** As large as fits in the space for it, in the shape of the video */
internal fun previewSize(aspect: Float?): DpSize {
    val shape = aspect?.takeIf { it.isFinite() && it > 0 } ?: (16f / 9f)
    val width = minOf(PREVIEW_WIDTH, PREVIEW_HEIGHT * shape)
    return DpSize(width, width / shape)
}

/**
 * Where something [width] wide starts so that it is centred on [center], but stays between [min] and [max]. All from the
 * start of the bar, in pixels.
 */
internal fun previewStart(center: Float, width: Int, min: Int, max: Int): Int =
    (center - width / 2f).toInt().coerceAtMost(max - width).coerceAtLeast(min)

/**
 * The picture over the seek bar, above the time label. It takes no room itself, so nothing moves when it comes and goes.
 * [centerX] and [barWidth] are in pixels, the picture may reach [overhang] past the ends of the bar. Its lower edge is
 * [above] the place [modifier] gives it.
 */
@Composable
internal fun SeekPreviewPicture(preview: SeekPreview, aspect: Float?, centerX: Float, barWidth: Int, modifier: Modifier = Modifier, overhang: Dp = 12.dp, above: Dp = 34.dp) {
    val size = previewSize(aspect)
    val shape = RoundedCornerShape(10.dp)
    Image(
        preview.image,
        contentDescription = null,
        contentScale = ContentScale.FillBounds,
        // Another time than the one pointed at, shown until the right one is here
        alpha = if (preview.isExact) 1f else 0.45f,
        modifier = modifier
            .layout { measurable, _ ->
                val width = size.width.roundToPx()
                val height = size.height.roundToPx()
                val placeable = measurable.measure(Constraints.fixed(width, height))
                layout(0, 0) {
                    val beyond = overhang.roundToPx()
                    placeable.place(previewStart(centerX, width, -beyond, barWidth + beyond), -above.roundToPx() - height)
                }
            }
            .fillMaxSize().clip(shape).background(Color(0xFF202024)).border(1.dp, Color.White.copy(alpha = 0.35f), shape),
    )
}

@Composable
internal fun SeekPreviewSetting(mode: SeekPreviewMode) {
    SettingText(tr("Preview pictures on the seek bar"), style = MaterialTheme.typography.bodyMedium)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SeekPreviewMode.entries.forEach { choice ->
            FilterChip(mode == choice, { AppData.updateSettings { it.copy(seekPreviews = choice) } }, label = {
                Text(
                    when (choice) {
                        SeekPreviewMode.Off -> tr("Off")
                        SeekPreviewMode.Downloads -> tr("Downloads only")
                        SeekPreviewMode.Always -> tr("Always")
                    }
                )
            })
        }
    }
    Text(
        tr("Streams send a little more data for each picture. Pictures stop by themselves for a video whose host minds it."),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
