package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.SingletonImageLoader
import coil3.compose.LocalPlatformContext
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.toBitmap
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.compose.WhiteButton
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.YearlyRecap
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.generated.resources.Res
import com.lagradost.cloudstream4.desktop.generated.resources.close
import com.lagradost.cloudstream4.theme.CloudStreamTheme
import com.lagradost.cloudstream4.theme.CloudStreamThemeMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.painterResource
import java.awt.FileDialog
import java.io.File
import java.time.LocalDate

/** What the picture of a year shows. All of it is counted, the names are only those the profile may see */
internal class Recap(
    val year: Int,
    val ms: Long,
    val films: Int,
    val episodes: Int,
    val streak: Int?,
    val days: Int?,
    /** The names and times of the most watched titles, with the key of their poster */
    val titles: List<Triple<String, Long, String>>,
    val genre: String?,
    val actor: String?,
    /** What it counted from and up to */
    val from: LocalDate,
    val to: LocalDate,
) {
    companion object {
        const val TITLES = 3

        fun of(year: Int, shown: ShownStatistics, today: LocalDate): Recap {
            val stats = shown.stats
            val start = LocalDate.of(year, 1, 1)
            return Recap(
                year, stats.ms, stats.films, stats.episodes, stats.streak, stats.days,
                shown.pictured().map { Triple(it.title.name, it.ms, it.ids.first()) },
                shown.favourites.genres.firstOrNull()?.what?.title, shown.favourites.actors.firstOrNull()?.what,
                maxOf(start, stats.since ?: start), minOf(today, LocalDate.of(year, 12, 31)),
            )
        }
    }
}

/** Nothing for adults, this is made to be shown to others */
private fun ShownStatistics.pictured() = titles.filter { it.title.type != TvType.NSFW }.take(Recap.TITLES)

/** The year as a picture, to look at and to keep on this computer. Nothing is sent anywhere */
@Composable
fun RecapScreen(year: Int) {
    val shown = rememberStatistics(year)
    if (shown.stats.ms == 0L) return MessageBox(tr("Nothing was counted in {0}", year))
    val context = LocalPlatformContext.current
    val posters = remember { mutableStateMapOf<String, ImageBitmap>() }
    // The extension's poster can need its headers, TMDB's never does
    val wanted = shown.pictured().associate { title -> title.ids.first() to listOfNotNull(title.ids.firstNotNullOfOrNull { shown.facts[it]?.posterUrl }, title.title.posterUrl) }
    LaunchedEffect(wanted) {
        wanted.forEach { (id, urls) ->
            launch {
                for (url in urls) {
                    // Drawn into a picture later, where one from the graphics card's memory cannot be
                    val result = SingletonImageLoader.get(context).execute(ImageRequest.Builder(context).data(url).build()) as? SuccessResult ?: continue
                    posters[id] = result.image.toBitmap().asComposeImageBitmap()
                    break
                }
            }
        }
    }
    RecapPage(Recap.of(year, shown, LocalDate.now()), posters)
}

private const val CARD_WIDTH = 540
private const val CARD_HEIGHT = 675

@Composable
internal fun RecapPage(recap: Recap, posters: Map<String, ImageBitmap>) {
    val window = LocalMainWindow.current
    val scope = rememberCoroutineScope()
    var message by remember { mutableStateOf<String?>(null) }
    BoxWithConstraints(Modifier.fillMaxSize().padding(horizontal = 40.dp, vertical = 24.dp), contentAlignment = Alignment.Center) {
        val height = minOf(maxHeight, CARD_HEIGHT.dp, (maxWidth - 260.dp) * CARD_HEIGHT / CARD_WIDTH)
        Row(horizontalArrangement = Arrangement.spacedBy(40.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(height * CARD_WIDTH / CARD_HEIGHT, height).clip(RoundedCornerShape(20.dp))) {
                // The same picture as the saved one, only smaller
                val density = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density * (height / CARD_HEIGHT.dp), 1f)) { RecapCard(recap, posters) }
            }
            Column(Modifier.widthIn(max = 300.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text(tr("Your year {0} in numbers", recap.year), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                Text(
                    tr("Save it as a picture to keep it or to show it to someone. It stays on this computer."),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                WhiteButton(tr("Save picture"), onClick = {
                    val dialog = FileDialog(window, tr("Save picture"), FileDialog.SAVE).apply {
                        file = "CloudStream-${recap.year}.png"
                        isVisible = true
                    }
                    val name = dialog.file ?: return@WhiteButton
                    val file = File(dialog.directory, if (name.endsWith(".png", ignoreCase = true)) name else "$name.png")
                    scope.launch {
                        message = runCatching {
                            val png = recapPicture(recap, posters.toMap())
                            withContext(Dispatchers.IO) { file.writeBytes(png) }
                            tr("Saved to {0}", file.name)
                        }.getOrElse {
                            logError(it)
                            tr("Could not save: {0}", it.message)
                        }
                    }
                })
                message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
        }
    }
}

/** The picture as a PNG file, twice as fine as it is on screen */
internal suspend fun recapPicture(recap: Recap, posters: Map<String, ImageBitmap>): ByteArray {
    val scene = ImageComposeScene(CARD_WIDTH * 2, CARD_HEIGHT * 2, Density(2f, 1f)) {
        CloudStreamTheme(CloudStreamThemeMode.Dark) { RecapCard(recap, posters) }
    }
    try {
        // The font is there a moment after the first time it is asked for
        repeat(8) {
            scene.render(it * 16_000_000L).close()
            delay(40)
        }
        return scene.render(200_000_000L).use { image -> checkNotNull(image.encodeToData()) { "no PNG" }.use { it.bytes } }
    } finally {
        scene.close()
    }
}

private val Soft = Color.White.copy(alpha = 0.7f)

@Composable
internal fun RecapCard(recap: Recap, posters: Map<String, ImageBitmap>) {
    val type = MaterialTheme.typography
    Column(
        Modifier.size(CARD_WIDTH.dp, CARD_HEIGHT.dp)
            .background(Brush.linearGradient(listOf(Color(0xFF3B2A7A), Color(0xFF1B1638), Color(0xFF100E1E)), Offset.Zero, Offset.Infinite))
            .padding(horizontal = 40.dp, vertical = 34.dp),
    ) {
        Text(tr("My year {0}", recap.year), color = Soft, style = type.titleLarge, fontWeight = FontWeight.Medium)
        Text(durationText(recap.ms), color = Color.White, style = type.displayLarge.copy(fontSize = 68.sp), fontWeight = FontWeight.Bold, maxLines = 1)
        Text(recap.days?.let { if (it == 1) tr("watched on 1 day") else tr("watched on {0} days", it) } ?: tr("watched"), color = Soft, style = type.titleMedium)
        Row(Modifier.fillMaxWidth().padding(top = 22.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            RecapNumber(recap.films.toString(), tr("Films"))
            RecapNumber(recap.episodes.toString(), tr("Episodes"))
            recap.streak?.let { RecapNumber(daysText(it), tr("in a row")) }
        }
        if (recap.titles.isNotEmpty()) Row(Modifier.fillMaxWidth().padding(top = 24.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            recap.titles.forEach { (name, ms, id) ->
                Column(Modifier.weight(1f)) {
                    Box(Modifier.fillMaxWidth().height(213.dp).clip(RoundedCornerShape(10.dp)).background(Color.White.copy(alpha = 0.08f)), contentAlignment = Alignment.Center) {
                        val poster = posters[id]
                        if (poster != null) Image(poster, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                        else Text(name.take(1).uppercase(), color = Color.White.copy(alpha = 0.3f), style = type.displayMedium)
                    }
                    Text(name, Modifier.padding(top = 8.dp), color = Color.White, style = type.bodyMedium, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(durationText(ms), color = Soft, style = type.bodySmall, maxLines = 1)
                }
            }
            // One title is not as large as three
            repeat(Recap.TITLES - recap.titles.size) { Spacer(Modifier.weight(1f)) }
        }
        Spacer(Modifier.weight(1f))
        listOfNotNull(recap.genre, recap.actor).takeIf { it.isNotEmpty() }?.let {
            Text(tr("Mostly {0}", it.joinToString("  ·  ")), color = Color.White, style = type.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("CloudStream", color = Soft, style = type.bodySmall, fontWeight = FontWeight.Bold)
            Text(tr("Counted from {0} to {1}", dateText(recap.from), dateText(recap.to)), color = Color.White.copy(alpha = 0.5f), style = type.bodySmall, maxLines = 1)
        }
    }
}

@Composable
private fun RowScope.RecapNumber(value: String, label: String) {
    Column(Modifier.weight(1f)) {
        Text(value, color = Color.White, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold, maxLines = 1)
        Text(label, color = Soft, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** The year whose recap is to be offered on Home now, null for none */
@Composable
internal fun rememberRecapOffer(): Int? {
    val log by AppData.watchLog.collectAsState()
    val isOn = AppData.settings.collectAsState().value.yearlyRecap
    return remember(log, isOn) { YearlyRecap.toOffer(log, LocalDate.now(), isOn) }
}

/** One quiet line on Home. Opened or put away, it does not come back, on the person's other computers either */
@Composable
internal fun RecapOffer(year: Int) {
    val navigator = LocalNavigator.current
    fun seen() = AppData.library.updateWatchLog { it.copy(recapSeen = maxOf(it.recapSeen, year)) }
    Row(
        Modifier.padding(start = 40.dp, end = 40.dp, top = 20.dp).fillMaxWidth().softCard()
            .clickable(role = Role.Button) {
                seen()
                navigator.push(Route.Recap(year))
            }
            .padding(start = 20.dp, end = 8.dp).height(56.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(tr("Your year {0} in numbers", year), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(tr("Have a look"), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        IconButton(onClick = ::seen) { Icon(painterResource(Res.drawable.close), tr("Dismiss"), Modifier.size(18.dp)) }
    }
}
