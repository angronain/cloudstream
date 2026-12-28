package com.lagradost.cloudstream4.desktop.data

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.module.kotlin.convertValue
import com.lagradost.cloudstream3.mapper
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** A state made from others: [read] gives it right now, [changes] whenever it may be another one */
@OptIn(ExperimentalForInheritanceCoroutinesApi::class)
internal class DerivedStateFlow<T>(private val read: () -> T, private val changes: Flow<T>) : StateFlow<T> {
    override val value: T get() = read()
    override val replayCache: List<T> get() = listOf(value)
    override suspend fun collect(collector: FlowCollector<T>): Nothing {
        changes.distinctUntilChanged().collect(collector)
        awaitCancellation()
    }
}

/** What [of] is for the active profile, another one's as soon as the profile changes */
@OptIn(ExperimentalCoroutinesApi::class)
@Suppress("FunctionName")
internal fun <T> ActiveFlow(store: AppStore, of: (ProfileData) -> StateFlow<T>): StateFlow<T> =
    DerivedStateFlow({ of(store.active).value }, store.activeFlow.flatMapLatest(of))

/**
 * The app's data in [dir]: what is shared, and each profile's own. The app has one, [AppData].
 *
 * data.json holds the shared part and, where they have always been, everything of the main profile. Every other profile
 * has its own file in the folder profiles. An earlier version of the app finds all it knows, and leaves the rest alone.
 */
internal class AppStore(
    private val dir: File,
    secretStore: () -> SecretStore,
    private val migrateSecrets: Boolean,
    pinRounds: Int? = null,
) {
    private val store = JsonFileStore(File(dir, "data.json"))

    // Settings, the shared ones and in the same place those of the main profile

    private val settingsLock = Any()
    private val _settings = MutableStateFlow(store.get("settings", Settings()))

    private fun saveSettings(value: Settings) {
        if (value == _settings.value) return
        _settings.value = value
        store.set("settings", value)
    }

    // Repositories and extensions

    private val _repositories = MutableStateFlow(store.get("repositories", emptyList<RepositoryEntry>()))
    val repositories: StateFlow<List<RepositoryEntry>> = _repositories.asStateFlow()

    private val _plugins = MutableStateFlow(store.get("plugins", emptyList<InstalledPlugin>()))
    val plugins: StateFlow<List<InstalledPlugin>> = _plugins.asStateFlow()

    private fun <T> MutableStateFlow<T>.persist(key: String, transform: (T) -> T) = synchronized(this) {
        value = transform(value)
        store.set(key, value)
    }

    fun addRepository(repo: RepositoryEntry) = _repositories.persist("repositories") { list ->
        val index = list.indexOfFirst { it.url == repo.url }
        if (index == -1) list + repo else list.toMutableList().also { it[index] = repo }
    }

    fun removeRepository(url: String) = _repositories.persist("repositories") { list ->
        list.filterNot { it.url == url }
    }

    fun putPlugin(plugin: InstalledPlugin) = _plugins.persist("plugins") { list ->
        list.filterNot { it.filePath == plugin.filePath } + plugin
    }

    fun removePlugin(filePath: String) = _plugins.persist("plugins") { list ->
        list.filterNot { it.filePath == filePath }
    }

    // Accounts

    /** One for all profiles, it may be a single file */
    private val secrets by lazy(secretStore)

    private val _subtitleAccountsChanged = MutableStateFlow(0)
    val subtitleAccountsChanged: StateFlow<Int> = _subtitleAccountsChanged.asStateFlow()

    /** The main profile's Trakt and AniList, and the subtitle sites, which are shared. Their passwords and tokens are in the system's store */
    private val accounts = AccountVault(store, { secrets }, migrateSecrets) { _subtitleAccountsChanged.update { it + 1 } }

    suspend fun accountsReady() = accounts.awaitLoaded()

    fun finishAccountWrites() {
        accounts.flush()
        libraries.values.forEach { it.finishAccountWrites() }
    }

    val subtitleAccounts: Map<String, SubtitleAccount>
        get() = accounts.all("subtitleAccounts").mapValues { mapper.convertValue(it.value, SubtitleAccount::class.java) }

    fun setSubtitleAccount(site: String, account: SubtitleAccount?) {
        accounts.set("subtitleAccounts/$site", account?.let { mapper.valueToTree(it) })
        _subtitleAccountsChanged.update { it + 1 }
    }

    val deviceId: String by lazy {
        store.get<String>("deviceId") ?: UUID.randomUUID().toString().also { store.set("deviceId", it) }
    }

    // Profiles

    private val libraries = ConcurrentHashMap<String, ProfileData>()

    val profiles: ProfileRegistry = ProfileRegistry(store, ProfilePins(File(dir, "pins.json"), pinRounds), onCreated = { id ->
        // A new one starts with the tastes it was made next to, but not with anybody's accounts
        open(id).updateSettings { active.settings.value.copy(nightMode = false, discordPresence = false) }
    }) { id ->
        val library = open(id)
        libraries.remove(id)
        library.delete()
    }

    /** A profile's library, null when there is no such profile. Never another one's */
    fun data(id: String): ProfileData? = if (profiles.list.value.any { it.id == id }) open(id) else null

    private fun open(id: String): ProfileData = libraries.computeIfAbsent(id) { if (id == Profile.MAIN) mainProfile() else otherProfile(id) }

    val active: ProfileData get() = open(profiles.active.value.id)

    val activeFlow: Flow<ProfileData> = profiles.active.map { it.id }.distinctUntilChanged().map(::open)

    val all: List<ProfileData> get() = profiles.list.value.map { open(it.id) }

    private fun mainProfile() = ProfileData(
        Profile.MAIN, store, accounts, JsonFileStore(File(dir, "auto-downloads.json")), _settings.asStateFlow(),
    ) { transform -> synchronized(settingsLock) { saveSettings(transform(_settings.value)) } }

    private fun otherProfile(id: String): ProfileData {
        val own = JsonFileStore(File(dir, "profiles/$id.json"))
        val ownSettings = MutableStateFlow(own.get("settings", ProfileSettings()))
        val settings = DerivedStateFlow({ _settings.value.with(ownSettings.value) }, combine(_settings, ownSettings) { shared, mine -> shared.with(mine) })
        return ProfileData(id, own, AccountVault(own, { PrefixedSecretStore(secrets, "profile/$id/") }, migrateSecrets), own, settings) { transform ->
            synchronized(settingsLock) {
                val next = transform(settings.value)
                saveSettings(next.with(_settings.value.ofProfile()))
                ownSettings.value = next.ofProfile()
                own.set("settings", ownSettings.value)
            }
        }
    }

    // Sync

    /** What this computer writes to the sync folder, see [SyncFile] */
    fun syncFile(deviceName: String): SyncFile {
        fun snapshot(id: String) = data(id)?.syncSnapshot(deviceId, deviceName)
        val all = profiles.list.value
        return SyncFile(
            open(Profile.MAIN).syncSnapshot(deviceId, deviceName),
            all.first { it.id == Profile.MAIN }.copy(pin = null),
            all.filter { it.id != Profile.MAIN }.mapNotNull { profile -> snapshot(profile.id)?.let { SyncedProfile(profile.copy(pin = null), it) } },
            profiles.deleted,
        )
    }

    /** Takes in another computer's file. One of an earlier version only has a library, that is the main profile's */
    fun merge(remote: SyncFile) {
        open(Profile.MAIN).mergeSync(remote.main)
        profiles.merge(remote)
        remote.profiles.forEach { data(it.profile.id)?.takeIf { data -> data.id != Profile.MAIN }?.mergeSync(it.library) }
    }

    // Backups: the libraries and settings, not the installed extensions, whose files are not in it, nor accounts and PINs

    fun exportBackup(file: File) {
        val backup = mapper.createObjectNode()
        backup.put("app", BACKUP_APP)
        backup.put("version", 1)
        backup.set<JsonNode>("settings", mapper.valueToTree(_settings.value))
        backup.set<JsonNode>("repositories", mapper.valueToTree(_repositories.value))
        // The main profile is where earlier versions have, and look for, everything
        open(Profile.MAIN).writeBackup(backup)
        val (main, others) = profiles.list.value.map { it.copy(pin = null) }.partition { it.id == Profile.MAIN }
        backup.set<JsonNode>("profile", mapper.valueToTree(main.single()))
        val list = backup.putArray("profiles")
        others.forEach { profile ->
            val node: ObjectNode = list.addObject()
            node.set<JsonNode>("profile", mapper.valueToTree(profile))
            data(profile.id)?.let { data ->
                node.set<JsonNode>("settings", mapper.valueToTree(data.settings.value.ofProfile()))
                data.writeBackup(node)
            }
        }
        mapper.writerWithDefaultPrettyPrinter().writeValue(file, backup)
    }

    private class RestoredProfile(val profile: Profile, val settings: ProfileSettings?, val parts: Map<String, Any>)

    /**
     * Replaces the libraries and settings with the ones in a backup, returns how many parts were restored. Profiles that
     * are not in it stay as they are, PINs too.
     */
    fun restoreBackup(file: File): Int {
        val backup = mapper.readTree(file)
        require(backup.path("app").asText() == BACKUP_APP) { tr("Not a CloudStream desktop backup") }
        // Everything is read before anything changes, so a broken backup changes nothing
        val settings = backup.get("settings")?.let { mapper.convertValue<Settings>(it) }
        val repositories = backup.get("repositories")?.let { mapper.convertValue<List<RepositoryEntry>>(it) }
        val main = ProfileData.readBackup(backup)
        val mainProfile = backup.get("profile")?.let { mapper.convertValue<Profile>(it) }
        val others = backup.path("profiles").map { node ->
            RestoredProfile(mapper.convertValue(node.get("profile")), node.get("settings")?.let { mapper.convertValue(it) }, ProfileData.readBackup(node))
        }.filter { ProfileRegistry.isValidId(it.profile.id) && it.profile.id != Profile.MAIN }

        settings?.let { synchronized(settingsLock) { saveSettings(it) } }
        repositories?.let { list -> _repositories.persist("repositories") { list } }
        open(Profile.MAIN).restore(main)
        profiles.restore(listOfNotNull(mainProfile?.copy(id = Profile.MAIN)) + others.map { it.profile })
        others.forEach { other ->
            val data = data(other.profile.id) ?: return@forEach
            other.settings?.let { own -> data.updateSettings { it.with(own) } }
            data.restore(other.parts)
        }
        return listOfNotNull(settings, repositories).size + main.size + others.sumOf { it.parts.size }
    }

    private companion object {
        const val BACKUP_APP = "CloudStream desktop"
    }
}
