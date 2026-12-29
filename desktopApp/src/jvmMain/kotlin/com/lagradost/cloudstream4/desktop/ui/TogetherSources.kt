package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.plugins.PluginManager
import com.lagradost.cloudstream4.desktop.together.RoomView
import com.lagradost.cloudstream4.desktop.together.Together
import com.lagradost.cloudstream4.desktop.together.TogetherDialog
import com.lagradost.cloudstream4.together.TitleSource
import kotlinx.coroutines.launch

/** The source [source] is on this computer already, by the name searches know it by. Null if it is not installed. */
private fun installedName(source: TitleSource): String? {
    val plugin = AppData.plugins.value.firstOrNull { it.repositoryUrl == source.repository && (it.name == source.name || it.internalName == source.name) } ?: return null
    return PluginManager.providers().firstOrNull { it.sourcePlugin == plugin.filePath }?.name
}

/**
 * For someone whose extensions do not have the title. They ask, the others see what they would tell and agree or not,
 * and the answer leads to the page where a repository is added, which asks as always.
 */
@Composable
internal fun SourcesPart(view: RoomView, isFollowing: Boolean) {
    val title = view.title ?: return
    val navigator = LocalNavigator.current
    val scope = rememberCoroutineScope()
    val own = Together.ownSource
    val asking = view.asking.orEmpty().filter { it.id != view.ownId }
    if (own != null && asking.isNotEmpty() && Together.declined != view.opened) {
        HorizontalDivider()
        if (view.hasTold) {
            TogetherHint(tr("You told {0} which extension you use.", asking.joinToString(", ") { it.name }))
            return
        }
        Text(tr("{0} does not find it. Tell them which extension you use?", asking.joinToString(", ") { it.name }), color = MaterialTheme.colorScheme.onSurface)
        TogetherHint(tr("They see this and nothing else: {0}, {1}", own.name, own.repository))
        Row {
            TextButton(onClick = Together::tellSource) { Text(tr("Tell them")) }
            TextButton(onClick = { Together.declined = view.opened }) { Text(tr("No")) }
        }
        return
    }
    // The host's app is older than 4.16 and would not pass it on, or there is nobody to ask
    if (isFollowing || view.asking == null || view.people.size < 2) return
    HorizontalDivider()
    if (!view.asks) {
        Text(tr("Your extensions do not have it?"), color = MaterialTheme.colorScheme.onSurface)
        TextButton(onClick = Together::askSource) { Text(tr("Ask the others where they have it from")) }
        return
    }
    if (view.sources.isEmpty()) TogetherHint(tr("You asked the others. Each of them decides whether to answer."))
    view.sources.forEach { (person, source) ->
        Column {
            Text(tr("{0} watches it with {1}", person.name, source.name), color = MaterialTheme.colorScheme.onSurface)
            // All of it, so it is clear where it leads
            SelectionContainer { TogetherHint(source.repository) }
            val installed = installedName(source)
            if (installed != null) TextButton(onClick = {
                Together.dialog = null
                scope.launch { openOnDefaultSource(title.name, title.year, navigator, installed) }
            }) { Text(tr("You have it, look there")) }
            else TextButton(onClick = {
                Together.dialog = null
                navigator.showRepository(source.repository)
            }) { Text(tr("Look at its repository")) }
        }
    }
    if (view.sources.any { installedName(it.second) == null }) TogetherHint(tr("An extension is a program. Only add a repository you trust, whoever recommends it."))
}

/** Opens [view]'s questions from the small card, where there is no room for them */
internal fun openSources(view: RoomView) {
    if (!view.asks) Together.askSource()
    Together.dialog = TogetherDialog.Main
}
