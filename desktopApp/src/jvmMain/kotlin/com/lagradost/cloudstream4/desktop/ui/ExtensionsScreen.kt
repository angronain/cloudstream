package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.runtime.LaunchedEffect
import com.lagradost.cloudstream4.desktop.data.tr
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.RepositoryEntry
import com.lagradost.cloudstream4.desktop.generated.resources.Res
import com.lagradost.cloudstream4.desktop.generated.resources.arrow_back
import com.lagradost.cloudstream4.desktop.generated.resources.delete
import com.lagradost.cloudstream4.desktop.generated.resources.update
import com.lagradost.cloudstream4.desktop.plugins.ExtensionHealth
import com.lagradost.cloudstream4.desktop.plugins.ExtensionRecord
import com.lagradost.cloudstream4.desktop.plugins.PluginManager
import com.lagradost.cloudstream4.desktop.plugins.RemotePlugin
import com.lagradost.cloudstream4.desktop.plugins.Repository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.painterResource

val LocalSnackbar = compositionLocalOf { SnackbarHostState() }

data class RepositoryPlugins(
    val repository: Repository? = null,
    val plugins: List<RemotePlugin> = emptyList(),
    val isLoading: Boolean = true,
    val error: String? = null,
)

data class ExtensionsState(
    val openRepository: RepositoryEntry? = null,
    val repositoryPlugins: Map<String, RepositoryPlugins> = emptyMap(),
    /** Internal names of extensions being installed or removed */
    val busy: Set<String> = emptySet(),
    val isAddingRepository: Boolean = false,
    val isUpdating: Boolean = false,
    val showSettings: Boolean = false,
    /** What [openRepository] opens filtered by */
    val filter: String = "",
)

class ExtensionsViewModel(private val scope: CoroutineScope, private val notify: (String) -> Unit) {
    private val _state = MutableStateFlow(ExtensionsState())
    val state: StateFlow<ExtensionsState> = _state.asStateFlow()

    fun addRepository(input: String) {
        if (input.isBlank()) return
        _state.update { it.copy(isAddingRepository = true) }
        scope.launch {
            val repo = PluginManager.addRepository(input)
            _state.update { it.copy(isAddingRepository = false) }
            if (repo == null) notify(tr("Not a valid repository: {0}", input)) else {
                notify(tr("Added {0}", repo.name))
                open(repo)
            }
        }
    }

    fun removeRepository(repo: RepositoryEntry) = scope.launch {
        PluginManager.removeRepository(repo.url)
        _state.update { it.copy(openRepository = null, repositoryPlugins = it.repositoryPlugins - repo.url) }
        notify(tr("Removed {0}", repo.name))
    }

    fun showSettings(show: Boolean) = _state.update { it.copy(showSettings = show) }

    fun open(repo: RepositoryEntry?, filter: String = "") {
        _state.update { it.copy(openRepository = repo, filter = filter, showSettings = false) }
        if (repo != null && _state.value.repositoryPlugins[repo.url]?.error == null &&
            _state.value.repositoryPlugins[repo.url]?.plugins.isNullOrEmpty()
        ) refresh(repo)
    }

    fun refresh(repo: RepositoryEntry) {
        _state.update { it.copy(repositoryPlugins = it.repositoryPlugins + (repo.url to RepositoryPlugins())) }
        scope.launch {
            val repository = PluginManager.fetchRepository(repo.url)
            val result = if (repository == null) {
                RepositoryPlugins(isLoading = false, error = tr("Could not load the repository"))
            } else {
                RepositoryPlugins(repository, PluginManager.fetchRepositoryPlugins(repository).sortedBy { it.name.lowercase() }, false)
            }
            _state.update { it.copy(repositoryPlugins = it.repositoryPlugins + (repo.url to result)) }
        }
    }

    private fun busy(name: String, isBusy: Boolean) =
        _state.update { it.copy(busy = if (isBusy) it.busy + name else it.busy - name) }

    fun install(repo: RepositoryEntry, plugin: RemotePlugin) {
        busy(plugin.internalName, true)
        scope.launch {
            PluginManager.install(repo.url, plugin)
                .onSuccess { notify(tr("Installed {0}", plugin.name)) }
                .onFailure { notify(tr("Failed to install {0}: {1}", plugin.name, it.message)) }
            busy(plugin.internalName, false)
        }
    }

    fun uninstall(repo: RepositoryEntry, plugin: RemotePlugin) {
        val installed = PluginManager.installedFor(repo.url, plugin.internalName) ?: return
        busy(plugin.internalName, true)
        scope.launch {
            PluginManager.uninstall(installed)
            busy(plugin.internalName, false)
            notify(tr("Removed {0}", plugin.name))
        }
    }

    fun installAll(repo: RepositoryEntry) {
        val plugins = _state.value.repositoryPlugins[repo.url]?.plugins.orEmpty()
            .filter { it.status != 0 && PluginManager.installedFor(repo.url, it.internalName) == null }
        plugins.forEach { install(repo, it) }
    }

    fun updateAll() {
        _state.update { it.copy(isUpdating = true) }
        scope.launch {
            val count = PluginManager.updateAll()
            _state.update { it.copy(isUpdating = false) }
            notify(if (count == 0) tr("All extensions are up to date") else tr("Updated {0} extensions", count))
        }
    }
}

@Composable
fun ExtensionsScreen(viewModel: ExtensionsViewModel) {
    val state by viewModel.state.collectAsState()
    val open = state.openRepository
    val navigator = LocalNavigator.current
    // One that is there already is opened, another one has to be added by hand in the list
    LaunchedEffect(navigator.pendingRepository) {
        val url = navigator.pendingRepository ?: return@LaunchedEffect
        val known = AppData.repositories.value.firstOrNull { it.url == url }
        viewModel.open(known)
        if (known != null) navigator.pendingRepository = null
    }
    when {
        state.showSettings -> ExtensionSettingsScreen(onBack = { viewModel.showSettings(false) })
        open == null -> RepositoryList(viewModel, state)
        else -> RepositoryDetails(viewModel, state, open)
    }
}

@Composable
private fun RepositoryList(viewModel: ExtensionsViewModel, state: ExtensionsState) {
    val repositories by AppData.repositories.collectAsState()
    val plugins by AppData.plugins.collectAsState()
    val errors by PluginManager.errors.collectAsState()
    var input by remember { mutableStateOf("") }
    val navigator = LocalNavigator.current
    var isFromRoom by remember { mutableStateOf(false) }
    LaunchedEffect(navigator.pendingRepository) {
        input = navigator.pendingRepository ?: return@LaunchedEffect
        isFromRoom = true
        navigator.pendingRepository = null
    }
    val health by ExtensionHealth.shared.records.collectAsState()
    val stopped = plugins.filter { health.hasStopped(it.filePath) }
    var onlyStopped by remember { mutableStateOf(false) }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 40.dp, vertical = 16.dp)) {
        item {
            PageHeader(tr("Extensions"), tr("{0} installed · {1} providers loaded", plugins.size, PluginManager.providers().size)) {
                OutlinedButton(onClick = { viewModel.showSettings(true) }) { Text(tr("Extension settings")) }
                OutlinedButton(onClick = viewModel::updateAll, enabled = !state.isUpdating && plugins.isNotEmpty()) {
                    Icon(painterResource(Res.drawable.update), null)
                    Spacer(Modifier.width(6.dp))
                    Text(if (state.isUpdating) tr("Updating...") else tr("Update all"))
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    placeholder = { Text(tr("Repository URL or shortcode")) },
                    singleLine = true,
                    shape = RoundedCornerShape(50),
                    modifier = Modifier.weight(1f).onEnter { viewModel.addRepository(input).also { input = "" } },
                )
                Spacer(Modifier.width(12.dp))
                Button(
                    onClick = {
                        viewModel.addRepository(input)
                        input = ""
                    },
                    enabled = !state.isAddingRepository && input.isNotBlank(),
                ) { Text(if (state.isAddingRepository) tr("Adding...") else tr("Add repository")) }
            }
            if (isFromRoom && input.isNotBlank()) Text(
                tr("This address is from somebody in your room. An extension is a program, so only add it if you trust it."),
                Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(16.dp))
        }

        if (errors.isNotEmpty()) {
            item {
                Column(
                    Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.errorContainer, RoundedCornerShape(10.dp)).padding(12.dp)
                ) {
                    Text(tr("Some extensions failed to load"), fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onErrorContainer)
                    errors.forEach { Text("${it.name}: ${it.message}", color = MaterialTheme.colorScheme.onErrorContainer) }
                }
                Spacer(Modifier.height(16.dp))
            }
        }

        if (stopped.isNotEmpty()) {
            item { StoppedLine(stopped.size, onlyStopped, { onlyStopped = !onlyStopped }, Modifier.padding(bottom = 12.dp)) }
            if (onlyStopped) {
                items(stopped, key = { it.filePath }) { plugin ->
                    val repo = repositories.firstOrNull { it.url == plugin.repositoryUrl }
                    StoppedRow(plugin, health.of(plugin.filePath), repo?.let { { viewModel.open(it) } })
                }
                return@LazyColumn
            }
        }

        if (repositories.isEmpty()) {
            item {
                MessageBox(
                    tr("No repositories added"),
                    tr("Paste a repository link above. Repositories are published by the community, CloudStream does not provide any."),
                    Modifier.fillMaxWidth(),
                )
            }
        }

        items(repositories, key = { it.url }) { repo ->
            val count = plugins.count { it.repositoryUrl == repo.url }
            Row(
                Modifier.fillMaxWidth().padding(vertical = 4.dp).softCard()
                    .clickable { viewModel.open(repo) }
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RemoteImage(repo.iconUrl, Modifier.size(44.dp).clip(RoundedCornerShape(10.dp)))
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(repo.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(repo.url, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text(tr("{0} installed", count), color = MaterialTheme.colorScheme.onSurfaceVariant)
                IconButton(onClick = { viewModel.removeRepository(repo) }) {
                    Icon(painterResource(Res.drawable.delete), tr("Remove repository"))
                }
            }
        }
    }
}

@Composable
private fun RepositoryDetails(viewModel: ExtensionsViewModel, state: ExtensionsState, repo: RepositoryEntry) {
    val plugins by AppData.plugins.collectAsState()
    val data = state.repositoryPlugins[repo.url] ?: RepositoryPlugins()
    var query by remember(state.filter) { mutableStateOf(state.filter) }
    var language by remember { mutableStateOf<String?>(null) }
    val languages = remember(data.plugins) { data.plugins.mapNotNull { it.language }.distinct().sorted() }
    val health by ExtensionHealth.shared.records.collectAsState()
    fun file(plugin: RemotePlugin) = PluginManager.pluginFile(repo.url, plugin.internalName).absolutePath
    val stopped = data.plugins.filter { plugin -> health.hasStopped(file(plugin)) && plugins.any { it.filePath == file(plugin) } }
    var onlyStopped by remember { mutableStateOf(false) }
    val shown = (if (onlyStopped && stopped.isNotEmpty()) stopped else data.plugins).filter {
        (language == null || it.language == language) &&
            (query.isBlank() || it.name.contains(query, ignoreCase = true) || it.description?.contains(query, true) == true)
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 40.dp, vertical = 16.dp)) {
        Row(verticalAlignment = Alignment.Top) {
            IconButton(onClick = { viewModel.open(null) }, modifier = Modifier.padding(end = 8.dp)) { Icon(painterResource(Res.drawable.arrow_back), tr("Back")) }
            Box(Modifier.weight(1f)) {
                PageHeader(repo.name, data.repository?.description) {
                    OutlinedButton(onClick = { viewModel.installAll(repo) }, enabled = !data.isLoading) { Text(tr("Install all")) }
                }
            }
        }
        OutlinedTextField(
            query, { query = it }, placeholder = { Text(tr("Filter")) }, singleLine = true,
            shape = RoundedCornerShape(50), modifier = Modifier.fillMaxWidth(),
        )
        if (languages.size > 1) {
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.padding(vertical = 12.dp),
            ) {
                item { ChoicePill(tr("All"), language == null) { language = null } }
                items(languages) { lang -> ChoicePill(lang, language == lang) { language = lang } }
            }
        } else {
            Spacer(Modifier.height(12.dp))
        }

        when {
            data.isLoading -> LoadingBox(tr("Loading extensions"))
            data.error != null -> MessageBox(data.error, action = tr("Retry") to { viewModel.refresh(repo) })
            else -> LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(bottom = 24.dp)) {
                if (stopped.isNotEmpty()) item { StoppedLine(stopped.size, onlyStopped, { onlyStopped = !onlyStopped }) }
                items(shown, key = { it.internalName }) { plugin ->
                    val installed = plugins.firstOrNull {
                        it.filePath == file(plugin)
                    }
                    PluginRow(
                        plugin = plugin,
                        installedVersion = installed?.version,
                        record = installed?.let { health.of(it.filePath) },
                        isBusy = plugin.internalName in state.busy,
                        onInstall = { viewModel.install(repo, plugin) },
                        onUninstall = { viewModel.uninstall(repo, plugin) },
                    )
                }
            }
        }
    }
}

@Composable
private fun PluginRow(
    plugin: RemotePlugin,
    installedVersion: Int?,
    /** How it did lately, null when it is not installed */
    record: ExtensionRecord?,
    isBusy: Boolean,
    onInstall: () -> Unit,
    onUninstall: () -> Unit,
) {
    var isOpen by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().softCard().then(if (record != null) Modifier.clickable(role = Role.Button) { isOpen = !isOpen } else Modifier).padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RemoteImage(plugin.icon(), Modifier.size(44.dp).clip(RoundedCornerShape(10.dp)))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(plugin.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text("v${plugin.version}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                plugin.language?.let { Pill(it) }
                when (plugin.status) {
                    0 -> Pill(tr("Down"))
                    2 -> Pill(tr("Slow"))
                    3 -> Pill(tr("Beta"))
                }
                if (plugin.jarUrl == null) Pill(tr("Android build"))
                if (record != null) HealthMark(record, Modifier.padding(start = 4.dp))
            }
            plugin.description?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            val details = listOfNotNull(
                plugin.authors.takeIf { it.isNotEmpty() }?.joinToString().let { tr("By {0}", it) },
                plugin.tvTypes?.takeIf { it.isNotEmpty() }?.joinToString(),
            )
            if (details.isNotEmpty()) {
                Text(details.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (isOpen && record != null) HealthDetails(record, Modifier.padding(top = 6.dp))
        }
        Spacer(Modifier.width(12.dp))
        Box(Modifier.width(120.dp), contentAlignment = Alignment.CenterEnd) {
            when {
                isBusy -> CircularProgressIndicator(Modifier.size(24.dp))
                installedVersion == null -> Button(onClick = onInstall, enabled = plugin.status != 0) { Text(tr("Install")) }
                installedVersion < plugin.version -> Button(onClick = onInstall) { Text(tr("Update")) }
                else -> OutlinedButton(onClick = onUninstall) { Text(tr("Remove")) }
            }
        }
    }
}
