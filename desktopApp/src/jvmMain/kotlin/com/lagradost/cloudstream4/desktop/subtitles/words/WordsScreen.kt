package com.lagradost.cloudstream4.desktop.subtitles.words

import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.compose.WhiteButton
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.Profiles
import com.lagradost.cloudstream4.desktop.data.RatedTitle
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.generated.resources.Res
import com.lagradost.cloudstream4.desktop.generated.resources.delete
import com.lagradost.cloudstream4.desktop.ui.ChoicePill
import com.lagradost.cloudstream4.desktop.ui.LocalMainWindow
import com.lagradost.cloudstream4.desktop.ui.MessageBox
import com.lagradost.cloudstream4.desktop.ui.PageHeader
import com.lagradost.cloudstream4.desktop.ui.rememberAllowed
import com.lagradost.cloudstream4.desktop.ui.softCard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.painterResource
import java.awt.FileDialog
import java.io.File
import java.time.LocalDate

internal fun languageName(code: String): String = when (code) {
    "zh" -> tr("Chinese")
    "en" -> tr("English")
    "fr" -> tr("French")
    else -> code
}

/** The words the profile saved, to look through and to review */
@Composable
fun WordsScreen() {
    val profile by Profiles.active.collectAsState()
    val library = remember(profile.id) { AppData.library }
    val saved by library.savedWords.collectAsState()
    val titles = remember(saved) { saved.values.mapNotNull { it.title }.distinct() }
    // With an age limit the words stay, but not what they were in unless it is known to be for the profile
    val allowed = rememberAllowed(titles, all = true) { RatedTitle.of(it.toMedia()) }.items.toSet()
    val showsTitle = { word: SavedWord -> profile.maxAge == null || word.title in allowed }

    var reviewing by remember(profile.id) { mutableStateOf(false) }
    if (reviewing) WordReview(saved, showsTitle, library::saveWord) { reviewing = false }
    else WordList(saved.values, showsTitle, library::removeWord) { reviewing = true }
}

@Composable
internal fun WordList(words: Collection<SavedWord>, showsTitle: (SavedWord) -> Boolean, onDelete: (String) -> Unit, onReview: () -> Unit) {
    val window = LocalMainWindow.current
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var language by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    val languages = remember(words) { words.map { it.language }.distinct().sorted() }
    val shown = remember(words, query, language) { SavedWords.search(words.filter { language !in languages || it.language == language }, query) }
    val due = remember(words) { Leitner.due(words, LocalDate.now().toEpochDay()).size }

    Column(Modifier.fillMaxSize().padding(horizontal = 40.dp).padding(top = 16.dp)) {
        PageHeader(tr("Words"), message ?: if (words.isEmpty()) null else if (due > 0) tr("{0} to review today", due) else tr("Nothing to review today")) {
            if (words.isNotEmpty()) TextButton(onClick = {
                val dialog = FileDialog(window, tr("Export for Anki"), FileDialog.SAVE).apply {
                    file = "CloudStream words.csv"
                    isVisible = true
                }
                val name = dialog.file ?: return@TextButton
                val file = File(dialog.directory, if (name.endsWith(".csv", ignoreCase = true)) name else "$name.csv")
                scope.launch {
                    message = runCatching {
                        withContext(Dispatchers.IO) { file.writeText(SavedWords.csv(words, showsTitle)) }
                        tr("Saved to {0}", file.name)
                    }.getOrElse {
                        logError(it)
                        tr("Could not save: {0}", it.message)
                    }
                }
            }) { Text(tr("Export for Anki")) }
            if (due > 0) WhiteButton(tr("Review"), onClick = onReview)
        }
        if (words.isEmpty()) {
            MessageBox(tr("No words yet"), tr("Click a word in a subtitle while you watch, and save it from the card that opens. The dictionaries for it are in the settings, under Words."))
            return@Column
        }
        Row(Modifier.padding(bottom = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(query, { query = it }, Modifier.widthIn(max = 340.dp).weight(1f, fill = false), singleLine = true, label = { Text(tr("Search")) })
            if (languages.size > 1) {
                Spacer(Modifier.size(8.dp))
                ChoicePill(tr("All"), language !in languages) { language = null }
                languages.forEach { code -> ChoicePill(languageName(code), language == code) { language = code } }
            }
        }
        if (shown.isEmpty()) MessageBox(tr("No results"))
        else LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 32.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(shown, key = { it.key }) { word -> WordRow(word, showsTitle(word)) { onDelete(word.key) } }
        }
    }
}

@Composable
private fun WordRow(word: SavedWord, showsTitle: Boolean, onDelete: () -> Unit) {
    val gray = MaterialTheme.colorScheme.onSurfaceVariant
    Row(Modifier.fillMaxWidth().softCard().padding(start = 20.dp, end = 10.dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(word.word, Modifier.alignByBaseline(), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(listOfNotNull(word.reading, word.traditional).joinToString("  "), Modifier.alignByBaseline(), color = gray, style = MaterialTheme.typography.bodyMedium)
            }
            Text(word.meanings.joinToString("; "), style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (showsTitle) {
                if (word.line.isNotEmpty()) Text(marked(word), color = gray, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                titleText(word)?.let { Text(it, color = gray.copy(alpha = 0.7f), style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            }
        }
        Box(Modifier.size(38.dp).clip(RoundedCornerShape(50)).clickable(role = Role.Button, onClick = onDelete), contentAlignment = Alignment.Center) {
            Icon(painterResource(Res.drawable.delete), tr("Remove {0}", word.word), Modifier.size(20.dp), tint = gray)
        }
    }
}

private fun titleText(word: SavedWord) = listOfNotNull(word.title?.name, word.episode).joinToString(" · ").ifEmpty { null }

/** The line with the word in it standing out */
private fun marked(word: SavedWord) = buildAnnotatedString {
    append(word.line)
    val at = word.line.indexOf(word.inLine)
    if (at >= 0 && word.inLine.isNotEmpty()) addStyle(SpanStyle(fontWeight = FontWeight.Bold), at, at + word.inLine.length)
}

/** Asks what is due, one after the other. A word that was forgotten comes again at the end */
@Composable
internal fun WordReview(words: Map<String, SavedWord>, showsTitle: (SavedWord) -> Boolean, onAnswer: (SavedWord) -> Unit, onDone: () -> Unit) {
    var queue by remember { mutableStateOf(Leitner.due(words.values, LocalDate.now().toEpochDay()).map { it.key }) }
    var showsMeaning by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    // One that was deleted on another computer meanwhile is left out
    val word = queue.firstNotNullOfOrNull { words[it] }

    fun answer(knewIt: Boolean) {
        word ?: return
        onAnswer(Leitner.answered(word, knewIt, LocalDate.now().toEpochDay(), System.currentTimeMillis()))
        val rest = queue.dropWhile { it != word.key }.drop(1)
        queue = if (knewIt) rest else rest + word.key
        showsMeaning = false
    }

    LaunchedEffect(Unit) { focus.requestFocus() }
    Column(
        Modifier.fillMaxSize().focusRequester(focus).onKeyEvent { event ->
            if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
            when (event.key) {
                Key.Spacebar, Key.Enter, Key.NumPadEnter -> if (word == null) onDone() else if (!showsMeaning) showsMeaning = true else return@onKeyEvent false
                Key.One, Key.NumPad1 -> if (showsMeaning) answer(false)
                Key.Two, Key.NumPad2 -> if (showsMeaning) answer(true)
                Key.Escape -> onDone()
                else -> return@onKeyEvent false
            }
            true
        }.focusable().padding(horizontal = 40.dp).padding(top = 16.dp, bottom = 32.dp),
    ) {
        PageHeader(tr("Review"), if (word == null) null else tr("{0} left", queue.count { it in words })) { TextButton(onClick = onDone, Modifier.focusProperties { canFocus = false }) { Text(tr("Close")) } }
        if (word == null) {
            MessageBox(tr("Done for today"), tr("A word you knew comes back after a day, then after 2, 4, 8 days and so on. One you forgot starts over."), action = tr("Back") to onDone)
            return@Column
        }
        Column(Modifier.weight(1f).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Column(
                Modifier.widthIn(max = 620.dp).fillMaxWidth().heightIn(min = 300.dp).softCard().padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
            ) {
                Text(word.word, style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
                if (showsMeaning) {
                    val reading = listOfNotNull(word.reading, word.traditional).joinToString("  ")
                    if (reading.isNotEmpty()) Text(reading, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.titleMedium)
                    Text(word.meanings.joinToString("\n"), style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center)
                }
                // The line helps to remember and does not give the meaning away
                if (showsTitle(word) && word.line.isNotEmpty()) {
                    Spacer(Modifier.height(4.dp))
                    Text(marked(word), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
                    if (showsMeaning) titleText(word)?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f), style = MaterialTheme.typography.labelSmall) }
                }
            }
            Spacer(Modifier.height(20.dp))
            FlowRow(Modifier.focusProperties { canFocus = false }, horizontalArrangement = Arrangement.spacedBy(12.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                if (!showsMeaning) WhiteButton(tr("Show meaning"), onClick = { showsMeaning = true })
                else {
                    TextButton(onClick = { answer(false) }) { Text(tr("Again")) }
                    WhiteButton(tr("Knew it"), onClick = { answer(true) })
                }
            }
            Text(
                if (showsMeaning) tr("Keys: 1 again, 2 knew it") else tr("Key: Space"),
                Modifier.padding(top = 10.dp), color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f), style = MaterialTheme.typography.labelSmall,
            )
        }
    }
}
