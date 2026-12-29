package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.subtitles.inside.isInside

private fun SubtitleFile.languageGroup(): String =
    langTag?.substringBefore('-')?.lowercase() ?: lang.trim().lowercase()

internal fun inset(start: Dp) = PaddingValues(start = 12.dp + start, end = 12.dp)

/** One row per language like on Android, its files listed under it once opened */
@Composable
fun SubtitleFileItems(subtitles: List<SubtitleFile>, active: SubtitleFile?, indent: Dp = 0.dp, pick: (SubtitleFile) -> Unit) {
    var openLanguage by remember(active) { mutableStateOf(active?.languageGroup()) }
    subtitles.groupBy { it.languageGroup() }
        .forEach { (language, files) ->
            val selected = active in files
            val name = files.minBy { it.lang.length }.lang
            if (files.size == 1) {
                DropdownMenuItem(
                    text = { Text(if (selected) "✓ $name" else name) },
                    onClick = { pick(files.first()) },
                    contentPadding = inset(indent),
                )
                return@forEach
            }
            DropdownMenuItem(
                text = { Text("${if (selected) "✓ " else ""}$name (${files.size})", fontWeight = if (selected) FontWeight.Bold else null) },
                trailingIcon = { Text(if (openLanguage == language) "−" else "+", color = MaterialTheme.colorScheme.onSurfaceVariant) },
                onClick = { openLanguage = if (openLanguage == language) null else language },
                contentPadding = inset(indent),
            )
            if (openLanguage == language) {
                files.forEachIndexed { index, subtitle ->
                    DropdownMenuItem(
                        text = {
                            Text(
                                (if (subtitle == active) "✓ " else "") +
                                    if (subtitle.lang == name) tr("{0} {1}", name, index + 1) else subtitle.lang,
                                fontWeight = if (subtitle == active) FontWeight.Bold else null,
                            )
                        },
                        onClick = { pick(subtitle) },
                        contentPadding = inset(indent + 20.dp),
                    )
                }
            }
        }
}

/** Lines up subtitles made for another release, the menu stays open while adjusting */
@Composable
fun SubtitleTimingItems(slot: SubtitleSlot, sync: () -> Unit, indent: Dp = 0.dp) {
    if (slot.file != null) {
        DropdownMenuItem(
            text = { Text(if (slot.syncing) tr("Syncing subtitles…") else tr("Sync with the audio")) },
            onClick = sync,
            enabled = !slot.syncing,
            contentPadding = inset(indent),
        )
    }
    DropdownMenuItem(
        text = { Text(tr("Subtitle delay {0} ms", "${if (slot.delayMs > 0) "+" else ""}${slot.delayMs}")) },
        onClick = {},
        enabled = false,
        contentPadding = inset(indent),
    )
    Row(Modifier.padding(start = 8.dp + indent, end = 8.dp)) {
        listOf(-500L, -100L, 100L, 500L).forEach { step ->
            TextButton(onClick = { slot.changeDelay(slot.delayMs + step) }) {
                Text(if (step > 0) "+$step" else "$step")
            }
        }
        TextButton(onClick = { slot.changeDelay(0) }, enabled = slot.delayMs != 0L) { Text(tr("Reset")) }
    }
}

/** One row for the second subtitle, its choices under it once opened: the menu is long already */
@Composable
fun SecondSubtitleItems(
    second: SecondSubtitle,
    subtitles: List<SubtitleFile>,
    /** The video has subtitles of its own which are missing from the choices here, because they are pictures or cannot be read */
    hasEmbedded: Boolean,
    turnOff: () -> Unit,
    pick: (SubtitleFile) -> Unit,
    searchOnline: () -> Unit,
    sync: () -> Unit,
    /** The languages it can be translated to */
    offered: List<String> = emptyList(),
    translate: (language: String) -> Unit = {},
    mover: SubtitleMover? = null,
) {
    var open by remember { mutableStateOf(false) }
    DropdownMenuItem(
        text = { Text(tr("Second subtitle: {0}", second.translation?.label() ?: second.active?.lang ?: tr("Off")), fontWeight = if (second.file != null) FontWeight.Bold else null) },
        trailingIcon = { Text(if (open) "−" else "+", color = MaterialTheme.colorScheme.onSurfaceVariant) },
        onClick = { open = !open },
    )
    if (!open) return
    val indent = 20.dp
    if (hasEmbedded) DropdownMenuItem(
        text = { Text(tr(if (subtitles.any { it.isInside }) "Subtitles that are pictures can only be the first one" else "Subtitles inside the video can only be the first one"), style = MaterialTheme.typography.bodySmall) },
        onClick = {},
        enabled = false,
        contentPadding = inset(indent),
    )
    DropdownMenuItem(
        text = { Text(if (second.file == null) "✓ ${tr("Off")}" else tr("Off")) },
        onClick = turnOff,
        contentPadding = inset(indent),
    )
    SubtitleFileItems(subtitles, second.active, indent, pick)
    TranslationItems(second, offered, indent = indent, translate = translate)
    DropdownMenuItem(text = { Text(tr("Search online…")) }, onClick = searchOnline, contentPadding = inset(indent))
    if (second.file != null) SubtitleTimingItems(second, sync, indent)
    if (second.shown != null && mover != null) SubtitlePlaceItems(mover, isSecond = true, indent)
}
