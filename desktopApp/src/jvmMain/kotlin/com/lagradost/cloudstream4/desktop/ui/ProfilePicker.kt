package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream4.desktop.data.Profile
import com.lagradost.cloudstream4.desktop.data.Profiles
import com.lagradost.cloudstream4.desktop.data.title
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.generated.resources.Res
import com.lagradost.cloudstream4.desktop.generated.resources.add
import com.lagradost.cloudstream4.desktop.generated.resources.bar_chart
import com.lagradost.cloudstream4.desktop.generated.resources.edit
import com.lagradost.cloudstream4.desktop.generated.resources.lock
import com.lagradost.cloudstream4.desktop.generated.resources.search
import org.jetbrains.compose.resources.painterResource

/** The profile screen that is open, or "Who's watching?" as long as nobody said who is */
@Composable
fun ProfilePages(navigator: Navigator, chosen: Boolean) {
    val page = navigator.profilePage ?: if (chosen) return else ProfilePage.Choose
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        when (page) {
            ProfilePage.Choose -> ProfilePicker(managing = false)
            ProfilePage.Manage -> ProfilePicker(managing = true)
            is ProfilePage.Edit -> ProfileEditor(page.id)
        }
    }
}

/** "Who's watching?", or the same people to edit when [managing] */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ProfilePicker(managing: Boolean) {
    val navigator = LocalNavigator.current
    val profiles by Profiles.list.collectAsState()
    val active by Profiles.active.collectAsState()
    val first = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    BoxWithConstraints(
        Modifier.fillMaxSize().onPreviewKeyEvent { event ->
            val direction = when (event.key) {
                Key.DirectionLeft -> FocusDirection.Left
                Key.DirectionRight -> FocusDirection.Right
                Key.DirectionUp -> FocusDirection.Up
                Key.DirectionDown -> FocusDirection.Down
                else -> return@onPreviewKeyEvent false
            }
            if (event.type == KeyEventType.KeyDown) focusManager.moveFocus(direction)
            true
        }
    ) {
        // Enter opens the profile that was used last
        LaunchedEffect(managing) { first.requestFocus() }
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = maxHeight).padding(horizontal = 40.dp, vertical = 48.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(44.dp, Alignment.CenterVertically),
        ) {
            Text(
                if (managing) tr("Manage profiles") else tr("Who's watching?"),
                Modifier.semantics { heading() },
                style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center,
            )
            FlowRow(
                Modifier.widthIn(max = 900.dp),
                horizontalArrangement = Arrangement.spacedBy(28.dp, Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(28.dp),
            ) {
                profiles.forEach { profile ->
                    ProfileTile(
                        profile.title,
                        spoken = listOfNotNull(
                            if (managing) tr("Edit {0}", profile.title) else profile.title,
                            tr("Has a PIN").takeIf { profile.pin != null },
                            profile.maxAge?.let(::ageLimitTitle),
                        ).joinToString(", "),
                        note = profile.maxAge?.let(::ageLimitTitle),
                        locked = profile.pin != null && !managing,
                        modifier = if (profile.id == active.id) Modifier.focusRequester(first) else Modifier,
                        onClick = { if (managing) navigator.editProfile(profile) else navigator.openProfile(profile) },
                    ) { size ->
                        ProfileAvatar(profile.avatar, size)
                        if (managing) Box(Modifier.size(size).background(Color.Black.copy(alpha = 0.5f)), contentAlignment = Alignment.Center) {
                            Icon(painterResource(Res.drawable.edit), null, Modifier.size(36.dp), tint = Color.White)
                        }
                    }
                }
                if (managing) ProfileTile(tr("Add profile"), tr("Add profile"), onClick = { navigator.editProfile(null) }) { size ->
                    Box(Modifier.size(size).background(MaterialTheme.colorScheme.onBackground.copy(alpha = 0.08f)), contentAlignment = Alignment.Center) {
                        Icon(painterResource(Res.drawable.add), null, Modifier.size(48.dp), tint = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.7f))
                    }
                }
            }
            OutlinePill(if (managing) tr("Done") else tr("Manage profiles")) {
                navigator.profilePage = if (managing) null else ProfilePage.Manage
            }
        }
    }
}

/** A picture with a name under it, lifted and outlined under the pointer or the keyboard's focus */
@Composable
private fun ProfileTile(
    name: String,
    spoken: String,
    note: String? = null,
    locked: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
    picture: @Composable (Dp) -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    // Not from the interactions, those are missed when it gets the focus as it appears
    var focused by remember { mutableStateOf(false) }
    val lift by animateFloatAsState(if (hovered || focused) 1.06f else 1f, tween(160))
    val content = MaterialTheme.colorScheme.onBackground
    val shape = RoundedCornerShape(TileSize * 0.22f)
    Column(
        modifier.onFocusChanged { focused = it.isFocused }.width(TileSize).hoverable(interaction)
            .clickable(interaction, indication = null, role = Role.Button, onClick = onClick)
            // One thing to VoiceOver, with all there is to know about it
            .semantics(mergeDescendants = true) { contentDescription = spoken },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(Modifier.padding(bottom = 10.dp).graphicsLayer { scaleX = lift; scaleY = lift }) {
            Box(Modifier.clip(shape)) { picture(TileSize) }
            if (hovered || focused) Box(Modifier.size(TileSize).border(3.dp, content, shape))
            if (locked) Box(
                Modifier.align(Alignment.BottomEnd).padding(8.dp).size(28.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.6f)),
                contentAlignment = Alignment.Center,
            ) { Icon(painterResource(Res.drawable.lock), null, Modifier.size(15.dp), tint = Color.White) }
        }
        Text(
            name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
            fontWeight = if (hovered || focused) FontWeight.SemiBold else FontWeight.Medium,
            color = content.copy(alpha = if (hovered || focused) 1f else 0.8f),
        )
        if (note != null) Text(note, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
    }
}

private val TileSize = 136.dp

@Composable
internal fun OutlinePill(text: String, modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.onBackground, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    Text(
        text,
        modifier.clip(RoundedCornerShape(50)).border(if (focused) 2.dp else 1.dp, color.copy(alpha = if (focused) 1f else 0.4f), RoundedCornerShape(50))
            .clickable(interaction, LocalIndication.current, role = Role.Button, onClick = onClick).padding(horizontal = 22.dp, vertical = 11.dp),
        color = color, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold,
    )
}

/** What a limit is called wherever it is shown */
internal fun ageLimitTitle(maxAge: Int): String = if (maxAge == 0) tr("For all ages only") else tr("Up to age {0}", maxAge)

/** Who is watching at the end of the top bar, with the others to change to */
@Composable
internal fun ProfileButton(navigator: Navigator) {
    val profiles by Profiles.list.collectAsState()
    val active by Profiles.active.collectAsState()
    var expanded by remember { mutableStateOf(false) }
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val focused by interaction.collectIsFocusedAsState()
    Box {
        Box(
            Modifier.clip(RoundedCornerShape(10.dp))
                .clickable(interaction, LocalIndication.current, role = Role.Button) { expanded = true }
                .semantics(mergeDescendants = true) { contentDescription = tr("Profile: {0}", active.title) }
                .then(if (hovered || focused) Modifier.border(2.dp, Color.White, RoundedCornerShape(10.dp)) else Modifier),
        ) { ProfileAvatar(active.avatar, 36.dp, corner = 10.dp) }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            profiles.forEach { profile ->
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(profile.title, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = if (profile.id == active.id) FontWeight.SemiBold else null)
                            profile.maxAge?.let { Text(ageLimitTitle(it), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        }
                    },
                    leadingIcon = { ProfileAvatar(profile.avatar, 28.dp, corner = 8.dp) },
                    trailingIcon = if (profile.pin != null && profile.id != active.id) {
                        { Icon(painterResource(Res.drawable.lock), tr("Has a PIN"), Modifier.size(16.dp)) }
                    } else null,
                    modifier = Modifier.widthIn(min = 220.dp, max = 320.dp),
                    onClick = {
                        expanded = false
                        navigator.openProfile(profile)
                    },
                )
            }
            HorizontalDivider()
            DropdownMenuItem(
                text = { Text(tr("Quick search")) },
                leadingIcon = { Icon(painterResource(Res.drawable.search), null, Modifier.size(20.dp)) },
                trailingIcon = { Text(quickSearchKeys, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) },
                onClick = {
                    expanded = false
                    navigator.openQuickSearch()
                },
            )
            DropdownMenuItem(
                text = { Text(tr("Statistics")) },
                leadingIcon = { Icon(painterResource(Res.drawable.bar_chart), null, Modifier.size(20.dp)) },
                onClick = {
                    expanded = false
                    navigator.open(Route.Statistics)
                },
            )
            // With one profile the first thing to do is to add another
            if (profiles.size == 1) DropdownMenuItem(
                text = { Text(tr("Add profile")) },
                leadingIcon = { Icon(painterResource(Res.drawable.add), null) },
                onClick = {
                    expanded = false
                    navigator.editProfile(null)
                },
            )
            DropdownMenuItem(
                text = { Text(tr("Manage profiles")) },
                leadingIcon = { Icon(painterResource(Res.drawable.edit), null, Modifier.size(20.dp)) },
                onClick = {
                    expanded = false
                    navigator.profilePage = ProfilePage.Manage
                },
            )
        }
    }
}
