package com.lagradost.cloudstream3.together

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.CommonActivity.activity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.plugins.PluginManager.getPluginSanitizedFileName
import com.lagradost.cloudstream3.plugins.RepositoryManager
import com.lagradost.cloudstream3.ui.quicksearch.QuickSearchFragment
import com.lagradost.cloudstream3.ui.settings.Choice
import com.lagradost.cloudstream3.utils.AppContextUtils.loadRepository
import com.lagradost.cloudstream4.compose.ActionDialog
import com.lagradost.cloudstream4.together.PersonState
import com.lagradost.cloudstream4.together.TitleSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** Which extension a title is from, and which one somebody told of */
internal object Sources {
    /** An extension is kept in a folder that is called like the address of its repository, only the list of repositories has the address itself */
    fun repositoryOf(pluginPath: String, repositories: List<String>, folderOf: (String) -> String = { getPluginSanitizedFileName(it) }): String? {
        val folder = File(pluginPath).parentFile?.name ?: return null
        return repositories.firstOrNull { folderOf(it) == folder }
    }

    /** What to tell of an extension, null if there is nothing that would help others */
    fun of(apiName: String): TitleSource? {
        val path = APIHolder.getApiFromNameNull(apiName)?.sourcePlugin ?: return null
        val plugin = PluginManager.getPluginsOnline().firstOrNull { it.filePath == path } ?: return null
        val repositories = RepositoryManager.getRepositories() + RepositoryManager.PREBUILT_REPOSITORIES
        return TitleSource.of(plugin.internalName, repositoryOf(path, repositories.map { it.url }) ?: return null)
    }

    /** The name searches know [source] by, null if it is not installed here */
    fun installed(source: TitleSource): String? {
        val plugin = PluginManager.getPluginsOnline().firstOrNull { it.internalName == source.name && repositoryOf(it.filePath, listOf(source.repository)) != null } ?: return null
        return APIHolder.apis.firstOrNull { it.sourcePlugin == plugin.filePath }?.name
    }
}

/** Somebody does not find the title, and this person has it open from an extension. Nothing is told before they say so. */
@Composable
internal fun TellPart(view: RoomView) {
    val source = view.ownSource ?: return
    val names = view.asking.orEmpty().filter { it.id != view.ownId }.joinToString(", ") { it.name }
    if (names.isEmpty()) return
    if (view.hasTold) return Hint(stringResource(R.string.together_told_format, names))
    Text(stringResource(R.string.together_asks_format, names), style = MaterialTheme.typography.bodyMedium)
    Hint(stringResource(R.string.together_tells_format, source.name, source.repository))
    Choice(stringResource(R.string.together_tell)) { Together.tellSource(source) }
    Choice(stringResource(R.string.together_tell_not)) { Together.declineSource() }
}

/** For somebody who does not find it: the question, and what the others answered. [hasLooked] is true once their own extensions were asked. */
@Composable
internal fun AskPart(view: RoomView, name: String, hasLooked: Boolean, close: () -> Unit) {
    // The host's app is older than 4.16 and would not pass it on, or there is nobody to ask
    if (view.asking == null || view.people.size < 2) return
    if (!view.asks) {
        if (hasLooked) Choice(stringResource(R.string.together_ask)) { Together.askSource() }
        return
    }
    if (view.sources.isEmpty()) Hint(stringResource(R.string.together_asked))
    view.sources.forEach { (person, source) -> ToldPart(person, source, name, close) }
}

@Composable
private fun ToldPart(person: PersonState, source: TitleSource, name: String, close: () -> Unit) {
    var isAdding by remember(source) { mutableStateOf(false) }
    val installed by produceState<String?>(null, source) { value = withContext(Dispatchers.IO) { Sources.installed(source) } }
    if (isAdding) ActionDialog(
        title = source.name, text = stringResource(R.string.together_source_warning_format, person.name, source.repository),
        confirmText = stringResource(R.string.add_repository), dismissText = stringResource(R.string.cancel), dismiss = { isAdding = false },
        confirm = {
            isAdding = false
            close()
            // Asks for the PIN where one is needed, and then shows what is in it. Nothing is installed by this.
            activity?.loadRepository(source.repository)
        },
    )
    Text(stringResource(R.string.together_source_format, person.name, source.name), style = MaterialTheme.typography.bodyMedium)
    Hint(source.repository)
    val known = installed
    if (known != null) Choice(stringResource(R.string.together_source_have)) {
        close()
        QuickSearchFragment.pushSearch(activity, name, arrayOf(known))
    } else Choice(stringResource(R.string.together_source_add)) { isAdding = true }
}
