package com.lagradost.cloudstream4.desktop.ui

import com.lagradost.cloudstream4.desktop.data.RatedTitle
import com.lagradost.cloudstream4.desktop.data.tr
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.ContextMenuArea
import androidx.compose.foundation.ContextMenuItem
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.compose.LocalPlatformContext
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.ImageRequest
import coil3.request.crossfade
import androidx.compose.material3.Icon
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream4.compose.WhiteButton
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.data.WatchList
import com.lagradost.cloudstream4.desktop.data.WatchProgress
import com.lagradost.cloudstream4.desktop.data.toMediaEntry
import com.lagradost.cloudstream4.desktop.generated.resources.Res
import com.lagradost.cloudstream4.desktop.generated.resources.play
import com.lagradost.cloudstream4.desktop.generated.resources.star
import com.lagradost.cloudstream4.desktop.generated.resources.star_border
import com.lagradost.cloudstream4.desktop.generated.resources.star_half
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.painterResource

@Composable
fun RemoteImage(
    url: String?,
    modifier: Modifier = Modifier,
    headers: Map<String, String>? = null,
    contentScale: ContentScale = ContentScale.Crop,
    contentDescription: String? = null,
) {
    val context = LocalPlatformContext.current
    val request = remember(url, headers) {
        ImageRequest.Builder(context)
            .data(url)
            .crossfade(true)
            .apply {
                if (!headers.isNullOrEmpty()) {
                    httpHeaders(NetworkHeaders.Builder().apply { headers.forEach { (k, v) -> set(k, v) } }.build())
                }
            }
            .build()
    }
    AsyncImage(
        model = request,
        contentDescription = contentDescription,
        contentScale = contentScale,
        modifier = modifier.background(MaterialTheme.colorScheme.surfaceVariant),
    )
}

@Composable
fun PosterCard(
    title: String,
    posterUrl: String?,
    headers: Map<String, String>?,
    modifier: Modifier = Modifier,
    width: Dp = 140.dp,
    horizontal: Boolean = false,
    subtitle: String? = null,
    progress: Float? = null,
    /** Shows a play button over the poster on hover */
    onPlay: (() -> Unit)? = null,
    /** Shows a spinner over the poster, while [onPlay] prepares playback */
    isPreparing: Boolean = false,
    /** Right-click menu, built when it opens so it shows the current state */
    menu: () -> List<ContextMenuItem> = { emptyList() },
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val lift by animateFloatAsState(if (hovered) 1.04f else 1f, tween(160))
    ContextMenuArea(items = menu) {
        Column(
            modifier = modifier
                .width(if (horizontal) width * 1.6f else width)
                .hoverable(interaction)
                .clickable(interactionSource = interaction, indication = null, onClick = onClick)
                .padding(4.dp)
        ) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .aspectRatio(if (horizontal) 16f / 9f else 2f / 3f)
                    .graphicsLayer { scaleX = lift; scaleY = lift }
                    .clip(RoundedCornerShape(12.dp))
                    .then(if (hovered) Modifier.border(2.dp, MaterialTheme.colorScheme.onBackground.copy(alpha = 0.85f), RoundedCornerShape(12.dp)) else Modifier)
            ) {
                RemoteImage(posterUrl, Modifier.fillMaxSize(), headers, contentDescription = title)
                if (isPreparing) {
                    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.5f)), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(color = Color.White)
                    }
                } else if (hovered && onPlay != null) {
                    Icon(
                        painterResource(Res.drawable.play),
                        tr("Play"),
                        Modifier.align(Alignment.Center).size(48.dp)
                            .clip(RoundedCornerShape(50))
                            .background(Color.Black.copy(alpha = 0.6f))
                            .clickable(onClick = onPlay)
                            .padding(10.dp),
                        tint = Color.White,
                    )
                }
                if (progress != null && progress > 0f) {
                    Box(Modifier.fillMaxWidth().height(40.dp).align(Alignment.BottomCenter).background(BottomFade))
                    Box(
                        Modifier.align(Alignment.BottomCenter).padding(10.dp).fillMaxWidth().height(3.dp)
                            .clip(RoundedCornerShape(2.dp)).background(Color.White.copy(alpha = 0.3f))
                    ) {
                        Box(Modifier.fillMaxHeight().fillMaxWidth(progress.coerceIn(0f, 1f)).background(Color.White))
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                title,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                fontWeight = FontWeight.Medium,
            )
            if (subtitle != null) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** Opening the page and bookmarking, the right-click menu of every card */
fun mediaMenu(entry: MediaEntry, navigator: Navigator): List<ContextMenuItem> {
    val current = AppData.watchList(entry.url)
    return listOf(ContextMenuItem(tr("Open page")) { navigator.push(Route.Result(entry)) }) +
        WatchList.entries.filter { it != current }.map { list ->
            ContextMenuItem(if (current == null) tr("Add to {0}", list.title) else tr("Move to {0}", list.title)) { AppData.setWatchList(entry, list) }
        } +
        listOfNotNull(current?.let { ContextMenuItem(tr("Remove bookmark")) { AppData.toggleBookmark(entry) } }) +
        ownListItem(entry, navigator)
}

@Composable
fun SearchResponseCard(item: SearchResponse, horizontal: Boolean = false, width: Dp = 140.dp) {
    val navigator = LocalNavigator.current
    PosterCard(
        title = item.name,
        posterUrl = item.posterUrl,
        headers = item.posterHeaders,
        horizontal = horizontal,
        width = width,
        subtitle = listOfNotNull(item.type?.name, item.quality?.name).joinToString(" • ").ifBlank { null },
        menu = { mediaMenu(item.toMediaEntry(), navigator) },
        onClick = { navigator.push(Route.Result(item.toMediaEntry())) },
    )
}

@Composable
fun MediaEntryCard(entry: MediaEntry, subtitle: String? = null, progress: Float? = null, horizontal: Boolean = false) {
    val navigator = LocalNavigator.current
    PosterCard(
        title = entry.name,
        posterUrl = entry.posterUrl,
        headers = entry.posterHeaders,
        horizontal = horizontal,
        subtitle = subtitle ?: entry.apiName,
        progress = progress,
        menu = { mediaMenu(entry, navigator) },
        onClick = { navigator.push(Route.Result(entry)) },
    )
}

/** A show or movie being watched: plays from where it stopped without opening its page */
@Composable
fun ContinueWatchingCard(
    progress: WatchProgress,
    fraction: Float?,
    subtitle: String? = null,
    extraMenu: () -> List<ContextMenuItem> = { emptyList() },
) {
    val navigator = LocalNavigator.current
    val scope = rememberCoroutineScope()
    var isPreparing by remember { mutableStateOf(false) }
    fun play() {
        if (isPreparing) return
        isPreparing = true
        scope.launch {
            // Nothing left to play or the show failed to load, its page shows why
            val route = continueRoute(progress)
            isPreparing = false
            navigator.push(route ?: Route.Result(progress.media))
        }
    }
    PosterCard(
        title = progress.media.name,
        posterUrl = progress.media.posterUrl,
        headers = progress.media.posterHeaders,
        subtitle = subtitle ?: progress.episodeName ?: progress.media.apiName,
        progress = fraction,
        onPlay = ::play,
        isPreparing = isPreparing,
        menu = {
            listOf(ContextMenuItem(tr("Play"), ::play)) + mediaMenu(progress.media, navigator) + listOfNotNull(
                progress.episodeData?.let { data ->
                    ContextMenuItem(if (progress.episodeName != null) tr("Mark episode as watched") else tr("Mark as watched")) {
                        AppData.markWatched(data, progress.durationMs, progress.media.url)
                    }
                },
                ContextMenuItem(tr("Remove from history")) { AppData.removeHistory(progress.media.url) },
            ) + extraMenu()
        },
        onClick = { navigator.push(Route.Result(progress.media)) },
    )
}

/** Five stars rated in half steps: the left half of a star gives half of it. Clicking the current rating clears it */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun RatingBar(stars: Float?, onRate: (Float?) -> Unit, starSize: Dp = 28.dp) {
    var hover by remember { mutableStateOf<Float?>(null) }
    var widthPx by remember { mutableStateOf(1) }
    fun valueAt(x: Float) = (kotlin.math.ceil(x / widthPx * 10) / 2).toFloat().coerceIn(0.5f, 5f)
    Row(
        Modifier
            .onSizeChanged { widthPx = it.width.coerceAtLeast(1) }
            .onPointerEvent(PointerEventType.Move) { event -> hover = valueAt(event.changes.first().position.x) }
            .onPointerEvent(PointerEventType.Exit) { hover = null }
            .pointerInput(stars) { detectTapGestures { offset -> valueAt(offset.x).let { onRate(if (it == stars) null else it) } } }
    ) {
        val shown = hover ?: stars ?: 0f
        for (i in 1..5) {
            Icon(
                painterResource(
                    when {
                        shown >= i -> Res.drawable.star
                        shown >= i - 0.5f -> Res.drawable.star_half
                        else -> Res.drawable.star_border
                    }
                ),
                null,
                Modifier.size(starSize),
                tint = if (hover != null || stars != null) Color(0xFF00C030) else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** "3.5 ★" style text for a rating */
fun formatStars(stars: Float): String = (if (stars % 1f == 0f) stars.toInt().toString() else stars.toString()) + " ★"

@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier, trailing: @Composable () -> Unit = {}) {
    Row(
        modifier.fillMaxWidth().padding(start = 40.dp, end = 32.dp, top = 28.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(text, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f, fill = false))
        trailing()
    }
}

/** Rows of cards start on the same 40dp edge as the titles above them, the cards having 4dp of their own */
val RowPadding = PaddingValues(horizontal = 36.dp)

/** A small "See all" style link beside a section title */
@Composable
fun TitleLink(text: String, onClick: () -> Unit) {
    Text(
        text,
        Modifier.clip(RoundedCornerShape(50)).clickable(onClick = onClick).padding(horizontal = 10.dp, vertical = 4.dp),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.labelLarge,
    )
}

/** Grey cards pulsing where a row is still loading */
@Composable
fun PlaceholderRow(cards: Int = 9, horizontal: Boolean = false) {
    val pulse by rememberInfiniteTransition().animateFloat(0.04f, 0.1f, infiniteRepeatable(tween(900), RepeatMode.Reverse))
    Column {
        Box(Modifier.padding(start = 40.dp, top = 32.dp, bottom = 14.dp).width(180.dp).height(20.dp).clip(RoundedCornerShape(6.dp))
            .background(MaterialTheme.colorScheme.onBackground.copy(alpha = pulse)))
        Row(Modifier.padding(RowPadding), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            repeat(cards) {
                Box(Modifier.padding(4.dp).width(if (horizontal) 224.dp else 140.dp).aspectRatio(if (horizontal) 16f / 9f else 2f / 3f)
                    .clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.onBackground.copy(alpha = pulse)))
            }
        }
    }
}

@Composable
fun SearchResponseRow(title: String, items: List<SearchResponse>, horizontal: Boolean = false) {
    val allowed = rememberAllowed(items) { RatedTitle.of(it) }
    if (allowed.items.isEmpty() && items.isNotEmpty()) return AllowedPlaceholder(allowed, horizontal)
    Column {
        SectionTitle(title)
        LazyRow(
            contentPadding = RowPadding,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(allowed.items, key = { it.url + it.apiName }) { SearchResponseCard(it, horizontal) }
        }
    }
}

@Composable
fun LoadingBox(text: String? = null, modifier: Modifier = Modifier.fillMaxSize()) {
    Box(modifier, contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator()
            if (text != null) {
                Spacer(Modifier.height(12.dp))
                Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
fun MessageBox(
    title: String,
    message: String? = null,
    modifier: Modifier = Modifier.fillMaxSize(),
    action: Pair<String, () -> Unit>? = null,
) {
    Box(modifier.padding(32.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
            if (message != null) {
                Text(
                    message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
            if (action != null) {
                Spacer(Modifier.height(4.dp))
                WhiteButton(action.first, onClick = action.second)
            }
        }
    }
}

@Composable
fun Pill(text: String, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(50),
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
    ) {
        Text(text, style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp))
    }
}

val BottomFade = Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.85f)))

/** Desktop text fields do not reliably fire IME actions, so handle Enter directly */
fun Modifier.onEnter(action: () -> Unit): Modifier = onPreviewKeyEvent { event ->
    if (event.type == KeyEventType.KeyDown && (event.key == Key.Enter || event.key == Key.NumPadEnter)) {
        action()
        true
    } else false
}

/** A rounded choice among others, filled when [selected] */
@Composable
fun ChoicePill(text: String, selected: Boolean, onClick: () -> Unit) {
    val content = MaterialTheme.colorScheme.onBackground
    Text(
        text,
        Modifier.clip(RoundedCornerShape(50))
            .background(if (selected) content else content.copy(alpha = 0.08f))
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        color = if (selected) MaterialTheme.colorScheme.background else content.copy(alpha = 0.85f),
        style = MaterialTheme.typography.labelLarge,
        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
        maxLines = 1,
    )
}

/** The faint rounded panel the pages group their content in */
@Composable
fun Modifier.softCard(): Modifier =
    clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.onBackground.copy(alpha = 0.05f))

/** A page's title, with what it shows under it and its buttons on the right */
@Composable
fun PageHeader(title: String, subtitle: String? = null, actions: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(bottom = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
            subtitle?.let {
                Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) { actions() }
    }
}
