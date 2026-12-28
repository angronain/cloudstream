package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream4.compose.WhiteButton
import com.lagradost.cloudstream4.desktop.data.AppDirs
import com.lagradost.cloudstream4.desktop.data.Genre
import com.lagradost.cloudstream4.desktop.data.PinHash
import com.lagradost.cloudstream4.desktop.data.Profile
import com.lagradost.cloudstream4.desktop.data.ProfileRules
import com.lagradost.cloudstream4.desktop.data.Profiles
import com.lagradost.cloudstream4.desktop.data.languageName
import com.lagradost.cloudstream4.desktop.data.title
import com.lagradost.cloudstream4.desktop.data.tr
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The limits to choose from, null for none */
private val AgeLimits = listOf(null, 0, 7, 10, 13, 16, 18)

/** What a profile is called, looks like and may see. A new one when [id] is null */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ProfileEditor(id: String?) {
    val navigator = LocalNavigator.current
    val scope = rememberCoroutineScope()
    val all by Profiles.list.collectAsState()
    val saved = all.firstOrNull { it.id == id }
    var draft by remember(id) {
        // A picture nobody has yet
        val free = Avatar.entries.indices.firstOrNull { index -> all.none { it.avatar == index } } ?: 0
        mutableStateOf(saved ?: Profile("", "", avatar = free))
    }
    var newPin by remember(id) { mutableStateOf("") }
    var removePin by remember(id) { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    // What is missing is only pointed out once someone wants to save
    var tried by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    // Only the main profile has a name to fall back on
    val named = draft.name.isNotBlank() || id == Profile.MAIN
    val pinComplete = newPin.isEmpty() || PinHash.isValid(newPin)
    val complete = named && pinComplete

    fun close() {
        navigator.profilePage = ProfilePage.Manage
    }
    fun save() {
        tried = true
        if (!complete || saving) return
        saving = true
        scope.launch {
            val profile = if (id == null) Profiles.create(draft) else saved?.also { old ->
                Profiles.edit(old.id) {
                    it.copy(name = draft.name, avatar = draft.avatar, maxAge = draft.maxAge, likedGenres = draft.likedGenres, hiddenGenres = draft.hiddenGenres, likedLanguages = draft.likedLanguages)
                }
            }
            // Also when the editor is closed meanwhile, the profile would be without the PIN that was typed for it
            if (profile != null) withContext(NonCancellable) {
                if (newPin.isNotEmpty()) Profiles.setPin(profile.id, newPin) else if (removePin) Profiles.setPin(profile.id, null)
            }
            saving = false
            close()
        }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 40.dp, vertical = 36.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(Modifier.widthIn(max = 760.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(22.dp)) {
            Text(
                if (id == null) tr("Add profile") else tr("Edit profile"), Modifier.semantics { heading() },
                style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(24.dp), verticalAlignment = Alignment.CenterVertically) {
                ProfileAvatar(draft.avatar, 104.dp)
                OutlinedTextField(
                    draft.name, { draft = draft.copy(name = it.take(40)) },
                    Modifier.weight(1f).onEnter(::save),
                    label = { Text(tr("Name")) },
                    placeholder = if (id == Profile.MAIN) ({ Text(tr("Main profile")) }) else null,
                    isError = tried && !named,
                    supportingText = if (tried && !named) ({ Text(tr("Give the profile a name")) }) else null,
                    singleLine = true, shape = RoundedCornerShape(14.dp),
                )
            }

            Part(tr("Picture")) {
                FlowRow(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Avatar.entries.forEachIndexed { index, avatar ->
                        val selected = Avatar.of(draft.avatar) == avatar
                        val shape = RoundedCornerShape(16.dp)
                        Box(
                            Modifier.clip(shape)
                                .border(3.dp, if (selected) MaterialTheme.colorScheme.onBackground else MaterialTheme.colorScheme.background.copy(alpha = 0f), shape)
                                .selectable(selected, role = Role.RadioButton) { draft = draft.copy(avatar = index) }
                                .semantics { contentDescription = avatar.title }
                                .padding(5.dp),
                        ) { ProfileAvatar(index, 56.dp, corner = 12.dp) }
                    }
                }
            }

            Part(
                tr("Age limit"),
                tr("Only shows titles whose age rating is known and allowed. Ratings come from TMDB, those of your country first. A title without one stays hidden."),
            ) {
                FlowRow(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    (AgeLimits + draft.maxAge).distinct().sortedBy { it ?: -1 }.forEach { age ->
                        Choice(age?.let(::ageLimitTitle) ?: tr("No limit"), draft.maxAge == age, Role.RadioButton) { draft = draft.copy(maxAge = age) }
                    }
                }
                if (draft.maxAge != null && ProfileRules.guardians(all.filter { it.id != id }).isEmpty()) Hint(
                    tr("Anyone can lift this limit or open another profile until a profile without a limit has a PIN.")
                )
                OutlinePill(tr("Use the settings for children")) {
                    val (age, liked, hidden) = Genre.kids()
                    draft = draft.copy(maxAge = age, likedGenres = liked, hiddenGenres = hidden)
                }
            }

            Part(tr("Show more of"), tr("The recommendations have more of these genres.")) {
                Genres(draft.likedGenres) { genre, on ->
                    draft = draft.copy(likedGenres = if (on) draft.likedGenres + genre.ids else draft.likedGenres - genre.ids, hiddenGenres = draft.hiddenGenres - genre.ids)
                }
            }
            Part(tr("Never recommend")) {
                Genres(draft.hiddenGenres) { genre, on ->
                    draft = draft.copy(hiddenGenres = if (on) draft.hiddenGenres + genre.ids else draft.hiddenGenres - genre.ids, likedGenres = draft.likedGenres - genre.ids)
                }
            }

            Part(tr("Preferred languages"), tr("The languages movies and shows were made in. The recommendations go by what is watched unless you choose some.")) {
                Languages(draft.likedLanguages) { draft = draft.copy(likedLanguages = it) }
            }

            Part(tr("PIN"), tr("Asked before anyone opens this profile. On a profile without an age limit it also guards the limits of the others.")) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    PinField(
                        newPin, { newPin = it; removePin = false },
                        if (saved?.pin != null) tr("New PIN, 4 to 8 digits") else tr("4 to 8 digits"), Modifier.widthIn(max = 260.dp).onEnter(::save),
                        isError = tried && !pinComplete,
                    )
                    if (saved?.pin != null) Choice(tr("Remove PIN"), removePin, Role.Checkbox) {
                        removePin = !removePin
                        newPin = ""
                    }
                }
                Hint(tr("PINs stay on this computer and are not synced or backed up. If one is forgotten, deleting the file pins.json in {0} removes all of them.", AppDirs.dataDir.path))
            }

            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                WhiteButton(if (saving) tr("Saving…") else tr("Save"), onClick = ::save)
                OutlinePill(tr("Cancel"), onClick = ::close)
                Spacer(Modifier.weight(1f))
                if (saved != null && saved.id != Profile.MAIN && !deleting) {
                    OutlinePill(tr("Delete profile"), color = MaterialTheme.colorScheme.error) { deleting = true }
                }
            }
            if (deleting && saved != null) Column(
                Modifier.fillMaxWidth().softCard().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(tr("Delete {0}?", saved.title), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(
                    tr("Its history, lists, ratings, settings and accounts are gone for good, also on synced computers. Downloads stay."),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinePill(tr("Delete"), color = MaterialTheme.colorScheme.error) {
                        // Nothing of it stays open when it is the one being used
                        if (Profiles.active.value.id == saved.id) navigator.reset() else close()
                        Profiles.delete(saved.id)
                    }
                    OutlinePill(tr("Keep")) { deleting = false }
                }
            }
        }
    }
}

@Composable
private fun Part(title: String, about: String? = null, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Column {
            Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            if (about != null) Hint(about)
        }
        content()
    }
}

@Composable
private fun Hint(text: String) = Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Genres(chosen: Set<Int>, onChange: (Genre, Boolean) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Genre.entries.forEach { genre ->
            val on = genre.isIn(chosen)
            Choice(genre.title, on, Role.Checkbox) { onChange(genre, !on) }
        }
    }
}

/** As ISO 639-1 codes, except TMDB's own one for Cantonese */
private val Languages = listOf("en", "zh", "cn", "ja", "ko", "fr", "es", "it", "de", "hi", "tr", "pt", "ru", "ar", "th")

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Languages(chosen: Set<String>, onChange: (Set<String>) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Choice(tr("Learn from what I watch"), chosen.isEmpty(), Role.Checkbox) { onChange(emptySet()) }
        (Languages + chosen).distinct().forEach { code ->
            val on = code in chosen
            Choice(languageName(code).replaceFirstChar(Char::uppercase), on, Role.Checkbox) { onChange(if (on) chosen - code else chosen + code) }
        }
    }
}

/** Looks like [ChoicePill], and says what it is and if it is on */
@Composable
private fun Choice(text: String, on: Boolean, role: Role, onClick: () -> Unit) {
    val content = MaterialTheme.colorScheme.onBackground
    Text(
        text,
        Modifier.clip(RoundedCornerShape(50)).background(if (on) content else content.copy(alpha = 0.08f))
            .then(if (role == Role.RadioButton) Modifier.selectable(on, role = role, onClick = onClick) else Modifier.toggleable(on, role = role) { onClick() })
            .padding(horizontal = 16.dp, vertical = 8.dp),
        color = if (on) MaterialTheme.colorScheme.background else content.copy(alpha = 0.85f),
        style = MaterialTheme.typography.labelLarge,
        fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
        maxLines = 1,
    )
}
