package com.lagradost.cloudstream4.desktop.sync

import com.lagradost.cloudstream4.desktop.data.AppLog
import com.lagradost.cloudstream4.desktop.data.JsonFileStore
import com.lagradost.cloudstream4.desktop.data.Profile
import com.lagradost.cloudstream4.desktop.data.SecretStore
import com.lagradost.cloudstream4.desktop.data.SyncSnapshot
import com.lagradost.cloudstream4.desktop.data.title
import com.lagradost.cloudstream4.sync.DesktopPairings
import com.lagradost.cloudstream4.sync.PairingCode
import com.lagradost.cloudstream4.sync.PairingKey
import com.lagradost.cloudstream4.sync.StorageGrant
import com.lagradost.cloudstream4.sync.SyncException
import com.lagradost.cloudstream4.sync.SyncFailure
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
    /** The profile in use, null until someone said who is watching */
    private val profile: () -> Profile?,
    private val profiles: () -> List<Profile>,
    /** Null for a profile that was deleted */
    private val snapshot: (String) -> SyncSnapshot?,
    private val merge: (SyncSnapshot, String) -> Unit,
    /** The sync away from home, null without it */
    private val away: PhonesAway? = null,
) : DesktopPairings {
    /** Told about the phones, so that they also sync away from home and stop when they are removed */
    interface PhonesAway {
        fun grant(phone: PairedPhone): StorageGrant?

        /** [storageKey] is null if it could not be read. Called while [phone] is being removed, so nothing slow. */
        fun removed(phone: PairedPhone, storageKey: ByteArray?)
    }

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

    /**
     * Shows a new code, only ever for the profile in use: whoever may use it got past its PIN, see ProfileRules.toOpen,
     * and from a profile with an age limit there is no way to pair with one that has none.
     */
    @Synchronized
    fun startPairing() {
        stopPairing()
        _pairing.value = PairingCode() to (profile() ?: return)
    }

    @Synchronized
    fun stopPairing() {
        _pairing.value?.first?.close()
        _pairing.value = null
    }

    override fun code(): PairingCode? = _pairing.value?.takeIf { it.second.id == profile()?.id }?.first

    @Synchronized
    override fun secret(id: String): ByteArray? {
        val phone = _phones.value.firstOrNull { it.id == id } ?: return null
        if (profileOf(phone) == null) return null
        return keys[id] ?: both(id)?.copyOf(32)?.also { keys[id] = it }
    }

    private fun both(id: String): ByteArray? = try {
        secrets.get(name(id))?.let(::unhex)?.takeIf { it.size == 64 }
    } catch (t: Throwable) {
        AppLog.log("Phone sync: could not read a key, ${t.javaClass.simpleName}")
        null
    }

    /** For what is left for the phone in a storage, see [com.lagradost.cloudstream4.sync.StorageBox] */
    @Synchronized
    fun storageKey(id: String): ByteArray? = both(id)?.copyOfRange(32, 64)

    override fun storage(id: String): StorageGrant? = _phones.value.firstOrNull { it.id == id }?.takeIf { profileOf(it) != null }?.let { away?.grant(it) }

    @Synchronized
    override fun paired(key: PairingKey, name: String, account: String) {
        // Pairing can have been stopped, or the profile changed, while the phone was at it
        val profile = checkNotNull(_pairing.value) { "No longer pairing" }.second
        check(profiles().any { it.id == profile.id }) { "The profile was deleted" }
        secrets.set(name(key.id), hex(key.secret + key.storageKey))
        keys[key.id] = key.secret
        change { it + PairedPhone(key.id, name, account, profile.id, System.currentTimeMillis()) }
        _pairing.value = null
    }

    private fun phone(id: String) = checkNotNull(_phones.value.firstOrNull { it.id == id }) { "No longer paired" }

    override fun since(id: String) = phone(id).let { if (it.lastSync == 0L) null else it.pairedAt }
    private fun profileOf(phone: PairedPhone) = profiles().firstOrNull { it.id == phone.profileId }

    /** With a single profile there is nothing to tell apart */
    override fun profileName(id: String) = profileOf(phone(id))?.let { if (profiles().size > 1) it.title else it.name }.orEmpty()

    /** Always of the profile it was paired with, whichever one is in use. When that is deleted meanwhile the sync ends there. */
    override fun library(id: String): DesktopLibrary {
        val profileId = phone(id).profileId
        fun current() = snapshot(profileId) ?: throw SyncException(SyncFailure.NotPaired)
        return DesktopLibrary(::current) { changes ->
            current()
            merge(changes, profileId)
        }
    }

    @Synchronized
    override fun synced(id: String, name: String, account: String) = change { phones ->
        phones.map { if (it.id == id) it.copy(name = name, account = account, lastSync = System.currentTimeMillis()) else it }
    }

    @Synchronized
    override fun forget(id: String) {
        val phone = _phones.value.firstOrNull { it.id == id }
        if (phone != null) runCatching { away?.removed(phone, storageKey(id)) }.onFailure { AppLog.log("Phone sync: could not lock out a device, ${it.javaClass.simpleName}") }
        keys.remove(id)
        change { phones -> phones.filterNot { it.id == id } }
        runCatching { secrets.remove(name(id)) }.onFailure { AppLog.log("Phone sync: could not remove a key, ${it.javaClass.simpleName}") }
    }

    /** The phones of deleted profiles have nothing left to sync with */
    fun forgetDeletedProfiles() = _phones.value.filter { profileOf(it) == null }.forEach { forget(it.id) }

    private fun name(id: String) = "phone/$id"
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
    private fun unhex(text: String) = ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
