package com.lagradost.cloudstream4.desktop.sync

import com.lagradost.cloudstream4.desktop.data.AppLog
import com.lagradost.cloudstream4.desktop.data.JsonFileStore
import com.lagradost.cloudstream4.desktop.data.Profile
import com.lagradost.cloudstream4.desktop.data.SecretStore
import com.lagradost.cloudstream4.desktop.data.SyncSnapshot
import com.lagradost.cloudstream4.sync.DesktopPairings
import com.lagradost.cloudstream4.sync.PairingCode
import com.lagradost.cloudstream4.sync.PairingKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A phone or TV that syncs with one profile, for good: the other profiles are never sent to it */
data class PairedPhone(
    val id: String,
    val name: String,
    /** The account in its app */
    val account: String,
    val profileId: String,
    val profileName: String = "",
    val pairedAt: Long = 0,
    /** 0 until a sync was finished, which can only add */
    val lastSync: Long = 0,
)

/**
 * The paired phones. Their keys are in the system's secret store, like the passwords of the accounts, and are gone when
 * the phone is removed.
 */
class PhonePairings(
    private val store: JsonFileStore,
    secretStore: () -> SecretStore,
    override val deviceName: String,
    private val profile: () -> Profile,
    private val snapshot: (String) -> SyncSnapshot,
    private val merge: (SyncSnapshot, String) -> Unit,
) : DesktopPairings {
    private val secrets by lazy(secretStore)
    private val keys = HashMap<String, ByteArray>()

    private val _phones = MutableStateFlow(store.get("phones", emptyList<PairedPhone>()))
    val phones: StateFlow<List<PairedPhone>> = _phones.asStateFlow()

    /** The code that is being shown and the profile it is for */
    private val _pairing = MutableStateFlow<Pair<PairingCode, Profile>?>(null)
    val pairing: StateFlow<Pair<PairingCode, Profile>?> = _pairing.asStateFlow()

    private fun change(transform: (List<PairedPhone>) -> List<PairedPhone>) {
        _phones.value = transform(_phones.value)
        store.set("phones", _phones.value)
    }

    /** Shows a new code, for the profile in use. The others are not offered, they can have an age limit or a PIN. */
    @Synchronized
    fun startPairing() {
        stopPairing()
        _pairing.value = PairingCode() to profile()
    }

    @Synchronized
    fun stopPairing() {
        _pairing.value?.first?.close()
        _pairing.value = null
    }

    override fun code(): PairingCode? = _pairing.value?.takeIf { it.second.id == profile().id }?.first

    @Synchronized
    override fun secret(id: String): ByteArray? {
        if (_phones.value.none { it.id == id }) return null
        return keys[id] ?: try {
            secrets.get(name(id))?.let(::unhex)?.takeIf { it.size == 64 }?.copyOf(32)?.also { keys[id] = it }
        } catch (t: Throwable) {
            AppLog.log("Phone sync: could not read a key, ${t.javaClass.simpleName}")
            null
        }
    }

    @Synchronized
    override fun paired(key: PairingKey, name: String, account: String) {
        // Pairing can have been stopped, or the profile changed, while the phone was at it
        val profile = checkNotNull(_pairing.value) { "No longer pairing" }.second
        secrets.set(name(key.id), hex(key.secret + key.storageKey))
        keys[key.id] = key.secret
        change { it + PairedPhone(key.id, name, account, profile.id, profile.name, System.currentTimeMillis()) }
        _pairing.value = null
    }

    private fun phone(id: String) = checkNotNull(_phones.value.firstOrNull { it.id == id }) { "No longer paired" }

    override fun since(id: String) = phone(id).let { if (it.lastSync == 0L) null else it.pairedAt }
    override fun profileName(id: String) = phone(id).profileName

    override fun library(id: String): DesktopLibrary {
        val profileId = phone(id).profileId
        return DesktopLibrary({ snapshot(profileId) }, { merge(it, profileId) })
    }

    @Synchronized
    override fun synced(id: String, name: String, account: String) = change { phones ->
        phones.map { if (it.id == id) it.copy(name = name, account = account, lastSync = System.currentTimeMillis()) else it }
    }

    @Synchronized
    override fun forget(id: String) {
        keys.remove(id)
        change { phones -> phones.filterNot { it.id == id } }
        runCatching { secrets.remove(name(id)) }.onFailure { AppLog.log("Phone sync: could not remove a key, ${it.javaClass.simpleName}") }
    }

    /** For when a profile is deleted, its phones have nothing left to sync with */
    fun forgetProfile(profileId: String) = _phones.value.filter { it.profileId == profileId }.forEach { forget(it.id) }

    private fun name(id: String) = "phone/$id"
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
    private fun unhex(text: String) = ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
