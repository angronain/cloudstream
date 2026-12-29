package com.lagradost.cloudstream4.desktop.sync

import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.AppDirs
import com.lagradost.cloudstream4.desktop.data.JsonFileStore
import com.lagradost.cloudstream4.desktop.data.Profiles
import com.lagradost.cloudstream4.desktop.data.SecretStores
import com.lagradost.cloudstream4.sync.SyncAddress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

sealed interface PhoneSyncState {
    data object Off : PhoneSyncState
    /** [addresses] are what can be typed on the phone when it does not find this computer */
    data class Listening(val addresses: List<String>) : PhoneSyncState
    data class Failed(val message: String) : PhoneSyncState
}

/**
 * Syncs the library with the fork's Android app on phones and TVs, straight over the home network. The phone asks and
 * this computer answers, so nothing runs here while it is turned off.
 */
object PhoneSync {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private var server: PhoneSyncServer? = null
    private var announcer: PhoneSyncAnnouncer? = null
    private var networks: Set<String> = emptySet()
    private var watch: Job? = null
    private var profiles: Job? = null

    private val deviceName: String by lazy {
        runCatching { InetAddress.getLocalHost().hostName.removeSuffix(".local") }.getOrNull()?.takeIf { it.isNotBlank() } ?: AppDirs.os.name
    }

    val pairings by lazy {
        PhonePairings(
            JsonFileStore(File(AppDirs.dataDir, "phones.json")),
            { SecretStores.forApp("phone-secrets") },
            deviceName,
            { Profiles.active.value.takeIf { Profiles.chosen.value } },
            { Profiles.list.value },
            { profileId -> if (Profiles.list.value.any { it.id == profileId }) AppData.syncSnapshot(deviceName, profileId) else null },
            { remote, profileId -> AppData.mergeSync(remote, profileId) },
            Away.phones,
            AppData.store.deviceId,
            Profiles::checkPin,
            { PhoneSuggestions.instance.rows(it) },
            PhoneSuggestions::refreshSoon,
            PhoneRemotes::of,
        )
    }

    private val _state = MutableStateFlow<PhoneSyncState>(PhoneSyncState.Off)
    val state: StateFlow<PhoneSyncState> = _state.asStateFlow()

    /** Starts or stops listening, as the setting says. Call again after changing it. */
    fun start() {
        scope.launch {
            mutex.withLock {
                val on = AppData.settings.value.phoneSync
                if (!on) stop() else if (server == null) listen()
            }
        }
    }

    private fun stop() {
        pairings.stopPairing()
        watch?.cancel()
        profiles?.cancel()
        announcer?.close()
        announcer = null
        server?.close()
        server = null
        _state.value = PhoneSyncState.Off
    }

    private fun listen() = try {
        server = PhoneSyncServer(pairings)
        announce()
        profiles = scope.launch { Profiles.list.collect { pairings.forgetDeletedProfiles() } }
        // A laptop changes networks, and is often opened before it has one
        watch = scope.launch {
            while (true) {
                delay(20_000)
                mutex.withLock { if (server != null && PhoneSyncAnnouncer.networks().names() != networks) announce() }
            }
        }
    } catch (t: Throwable) {
        logError(t)
        _state.value = PhoneSyncState.Failed(t.message ?: t.javaClass.simpleName)
    }

    private fun List<Pair<NetworkInterface, Inet4Address>>.names() = mapNotNullTo(HashSet()) { it.second.hostAddress }

    private fun announce() {
        val port = server?.port ?: return
        networks = PhoneSyncAnnouncer.networks().names()
        announcer?.close()
        // Without it the address can still be typed
        announcer = runCatching { PhoneSyncAnnouncer(deviceName, port) }.onFailure { logError(it) }.getOrNull()
        _state.value = PhoneSyncState.Listening(networks.map { SyncAddress(it, port).toString() })
    }
}
