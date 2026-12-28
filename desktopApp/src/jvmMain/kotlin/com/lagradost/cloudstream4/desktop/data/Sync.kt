package com.lagradost.cloudstream4.desktop.data

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.module.kotlin.convertValue
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.desktop.sync.Away
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.net.InetAddress

/** A profile and its library, as another computer has them. Its PIN is never in it */
data class SyncedProfile(val profile: Profile, val library: SyncSnapshot)

/**
 * A computer's file in the sync folder. The library of the main profile is the file itself, that is all versions from
 * before there were profiles write and look for. The others are next to it, where those versions ignore them.
 */
data class SyncFile(
    val main: SyncSnapshot,
    /** Name, picture and tastes of the main profile */
    val profile: Profile? = null,
    val profiles: List<SyncedProfile> = emptyList(),
    /** When profiles were deleted, by id */
    val deleted: Map<String, Long> = emptyMap(),
) {
    /** Tells if anything changed, whenever it was saved */
    fun contentHash(): Int = copy(main = main.copy(savedAt = 0), profiles = profiles.map { it.copy(library = it.library.copy(savedAt = 0)) }).hashCode()

    fun write(file: File) = mapper.writeValue(file, toJson())

    fun toJson(): ObjectNode {
        val root = mapper.valueToTree<ObjectNode>(main)
        root.set<JsonNode>("profile", mapper.valueToTree(profile))
        root.set<JsonNode>("profiles", mapper.valueToTree(profiles))
        root.set<JsonNode>("deletedProfiles", mapper.valueToTree(deleted))
        return root
    }

    companion object {
        fun read(file: File): SyncFile = read(mapper.readTree(file))

        fun read(root: JsonNode): SyncFile {
            return SyncFile(
                mapper.convertValue(root),
                // A profile that cannot be read does not keep the others from syncing
                root.get("profile")?.let { node -> runCatching { mapper.convertValue<Profile?>(node) }.onFailure { logError(it) }.getOrNull() },
                root.path("profiles").mapNotNull { node -> runCatching { mapper.convertValue<SyncedProfile>(node) }.onFailure { logError(it) }.getOrNull() },
                root.get("deletedProfiles")?.let { mapper.convertValue<Map<String, Long>?>(it) }.orEmpty(),
            )
        }
    }
}

/** Another computer seen in the sync folder */
data class SyncDevice(val name: String, val savedAt: Long)

data class SyncStatus(
    val lastSync: Long = 0,
    val devices: List<SyncDevice> = emptyList(),
    val error: String? = null,
)

/**
 * Syncs the libraries of all profiles between computers through a folder that a cloud drive keeps in sync (iCloud Drive, Dropbox,
 * Google Drive, OneDrive, Syncthing...). Each computer writes its own file and reads the others', so two
 * computers never write the same file and the cloud drive never has conflicting copies.
 */
object Sync {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private const val INTERVAL_MS = 30_000L
    private var job: Job? = null
    private val seen = HashMap<String, Long>()
    private var lastWritten: Int? = null

    private val _status = MutableStateFlow(SyncStatus())
    val status: StateFlow<SyncStatus> = _status.asStateFlow()

    private val deviceName: String by lazy {
        runCatching { InetAddress.getLocalHost().hostName.removeSuffix(".local") }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: System.getProperty("user.name") ?: AppDirs.os.name
    }

    private fun folder(): File? = AppData.settings.value.syncFolder.takeIf { it.isNotBlank() }?.let { File(it, "CloudStream sync") }

    /** Starts syncing in the background if a folder is set, call again after changing the folder */
    fun start() {
        // The other way between computers, which starts and stops by itself
        Away.start()
        job?.cancel()
        seen.clear()
        lastWritten = null
        _status.value = SyncStatus()
        if (folder() == null) return
        job = scope.launch {
            while (isActive) {
                syncOnce()
                delay(INTERVAL_MS)
            }
        }
    }

    fun syncNow() {
        scope.launch {
            seen.clear()
            lastWritten = null
            syncOnce()
        }
    }

    private suspend fun syncOnce() = mutex.withLock {
        val dir = folder() ?: return@withLock
        try {
            dir.mkdirs()
            require(dir.isDirectory) { "Cannot use ${dir.absolutePath}" }
            val own = File(dir, "${AppData.deviceId}.json")
            val devices = mutableListOf<SyncDevice>()
            dir.listFiles { file -> file.extension == "json" && file != own }.orEmpty().forEach { file ->
                val modified = file.lastModified()
                val remote = runCatching { SyncFile.read(file) }.onFailure { logError(it) }.getOrNull()
                    ?: return@forEach
                devices += SyncDevice(remote.main.deviceName, remote.main.savedAt)
                if (seen[file.name] == modified) return@forEach
                AppData.store.merge(remote)
                seen[file.name] = modified
            }
            // Written after merging, so the others get what this computer just took in too
            val snapshot = AppData.store.syncFile(deviceName)
            val content = snapshot.contentHash()
            if (content != lastWritten || !own.exists()) {
                // A hidden temporary file first, so the cloud drive never uploads half a file
                val temp = File(dir, ".${own.name}.tmp")
                snapshot.write(temp)
                if (!temp.renameTo(own)) {
                    own.delete()
                    temp.renameTo(own)
                }
                lastWritten = content
            }
            _status.value = SyncStatus(System.currentTimeMillis(), devices.sortedByDescending { it.savedAt })
        } catch (t: Throwable) {
            logError(t)
            _status.value = _status.value.copy(error = t.message ?: t.javaClass.simpleName)
        }
    }
}
