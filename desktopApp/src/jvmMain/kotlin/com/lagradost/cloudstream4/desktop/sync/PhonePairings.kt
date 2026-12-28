package com.lagradost.cloudstream4.desktop.sync

import com.fasterxml.jackson.annotation.JsonIgnore
import com.lagradost.cloudstream4.desktop.data.AppLog
import com.lagradost.cloudstream4.desktop.data.JsonFileStore
import com.lagradost.cloudstream4.desktop.data.PinHash
import com.lagradost.cloudstream4.desktop.data.PinResult
import com.lagradost.cloudstream4.desktop.data.Profile
import com.lagradost.cloudstream4.desktop.data.ProfileRules
import com.lagradost.cloudstream4.desktop.data.SecretStore
import com.lagradost.cloudstream4.desktop.data.SyncSnapshot
import com.lagradost.cloudstream4.desktop.data.title
import com.lagradost.cloudstream4.sync.DesktopPairings
import com.lagradost.cloudstream4.sync.DesktopRemote
import com.lagradost.cloudstream4.sync.OfferedProfile
import com.lagradost.cloudstream4.sync.PairingCode
import com.lagradost.cloudstream4.sync.PairingKey
import com.lagradost.cloudstream4.sync.PinAnswer
import com.lagradost.cloudstream4.sync.StorageGrant
import com.lagradost.cloudstream4.sync.SuggestedRows
import com.lagradost.cloudstream4.sync.SyncException
import com.lagradost.cloudstream4.sync.SyncFailure
import com.lagradost.cloudstream4.sync.SyncPin
import com.lagradost.cloudstream4.sync.SyncProfile
import com.lagradost.cloudstream4.sync.further
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import java.util.UUID

/**
 * A phone or TV that syncs with one profile, for good: the other profiles are never sent to it. One that several people
 * use has one of these for each of their profiles, and is only given a further one here, by who may open it.
 */
data class PairedPhone(
    val id: String,
    val name: String,
    /** The account in its app */
    val account: String,
    val profileId: String,
    val pairedAt: Long = 0,
    /** 0 until a sync was finished, which can only add */
    val lastSync: Long = 0,
    /** For a further profile, the [id] of the device's first one. Its keys come from those of that one, see [further] */
    val device: String? = null,
) {
    /** Until the device takes a further profile it is only on offer, and has nothing of it */
    val isOffer: Boolean @JsonIgnore get() = device != null && lastSync == 0L
}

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
    /** Which computer this is, for a device that has profiles of several */
    private val computer: String = "",
    /** Looks at a PIN and counts the wrong ones, together with those typed here */
    private val pins: (suspend (String, List<Profile>) -> PinResult)? = null,
    /** What to suggest to the profile with an id, null without it */
    private val suggested: ((String) -> SuggestedRows?)? = null,
    /** Called after a device of the profile synced */
    private val onSynced: (String) -> Unit = {},
    /** What a device can steer here, null without it or while it is turned off */
    private val steered: ((String) -> DesktopRemote?)? = null,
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

    /** The other profiles that whoever pairs next gets as well, until that is stopped */
    private val _also = MutableStateFlow(emptySet<String>())
    val also: StateFlow<Set<String>> = _also.asStateFlow()

    @Synchronized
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
        _also.value = emptySet()
    }

    override fun code(): PairingCode? = _pairing.value?.takeIf { it.second.id == profile()?.id }?.first

    @Synchronized
    override fun secret(id: String): ByteArray? {
        val phone = _phones.value.firstOrNull { it.id == id } ?: return null
        if (profileOf(phone) == null || isWithdrawn(phone)) return null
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
        _also.value.also { _also.value = emptySet() }.forEach { runCatching { allow(key.id, it) } }
    }

    /** Whether the device of [phone] can be given further profiles: not one that belongs to a profile with an age limit. */
    fun canHaveMore(phone: PairedPhone) = phone.device == null && profileOf(phone)?.let { it.maxAge == null } == true

    /** The one in use can hand out others at all, whose PIN was entered is for the screen to know as when one is opened */
    private fun mayAllow() = profile()?.let { it.maxAge == null } == true

    /** Chosen while the code is shown */
    @Synchronized
    fun allowNext(profileId: String, allowed: Boolean) {
        val pairing = _pairing.value ?: return
        if (!mayAllow() || pairing.second.maxAge != null || pairing.second.id == profileId) return
        _also.value = if (allowed) _also.value + profileId else _also.value - profileId
    }

    /**
     * Lets the device [id] have the profile [profileId] too, for good like the first one. The device finds that the next
     * time it is at home. Called after the PIN that opening the profile takes, see ProfileRules.toOpen.
     */
    @Synchronized
    fun allow(id: String, profileId: String) {
        val phone = phone(id)
        check(mayAllow() && canHaveMore(phone)) { "Not from a profile with an age limit" }
        check(profiles().any { it.id == profileId }) { "The profile was deleted" }
        if (phone.profileId == profileId || furtherOf(id).any { it.profileId == profileId }) return
        val first = checkNotNull(both(id)) { "Its key could not be read" }
        val key = PairingKey(id, first.copyOf(32), first.copyOfRange(32, 64)).further(UUID.randomUUID().toString().replace("-", ""))
        secrets.set(name(key.id), hex(key.secret + key.storageKey))
        change { it + PairedPhone(key.id, phone.name, "", profileId, System.currentTimeMillis(), device = id) }
    }

    /** The further profiles of the device [id], taken or only on offer */
    fun furtherOf(id: String): List<PairedPhone> = _phones.value.filter { it.device == id }

    /** Removes the device [id] with all the profiles it was given, or only the one if it is a further one */
    @Synchronized
    fun remove(id: String) = (furtherOf(id).map { it.id } + id).forEach(::forget)

    /** When the first profile got an age limit since, what the device did not take yet is no longer on offer */
    private fun isWithdrawn(phone: PairedPhone) = phone.isOffer && _phones.value.firstOrNull { it.id == phone.device }?.let(::canHaveMore) != true

    override fun others(id: String): List<OfferedProfile> = phone(id).takeIf(::canHaveMore)?.let { _ ->
        furtherOf(id).mapNotNull { further -> profileOf(further)?.let { OfferedProfile(further.id, shown(it)) } }
    }.orEmpty()

    override fun person(id: String): SyncProfile? = _phones.value.firstOrNull { it.id == id }?.let(::profileOf)?.let(::shown)

    private fun shown(profile: Profile) = SyncProfile(
        profile.id, if (profiles().size > 1) profile.title else profile.name, profile.avatar, profile.maxAge,
        pinOf(profile), ProfileRules.guardians(profiles()).mapNotNull(::pinOf), computer,
    )

    private fun pinOf(profile: Profile) = profile.pin?.let { SyncPin(profile.id, profile.title, SyncPin.markOf(it)) }

    override fun remote(id: String): DesktopRemote? = steered?.invoke(id)

    override val hasSuggestions get() = suggested != null
    override fun suggestions(id: String): SuggestedRows? = phone(id).takeIf { profileOf(it) != null }?.let { suggested?.invoke(it.profileId) }

    /** Only of those who may open the profile: its own, and for one with a limit those of the guardians */
    override fun checkPin(id: String, pin: String): PinAnswer? {
        val profile = profileOf(phone(id)) ?: return null
        val asked = (listOf(profile) + if (profile.maxAge == null) emptyList() else ProfileRules.guardians(profiles())).filter { it.pin != null }.distinctBy { it.id }
        val check = pins ?: return null
        if (asked.isEmpty() || !PinHash.isValid(pin)) return PinAnswer(checked = true)
        return when (val result = runBlocking { check(pin, asked) }) {
            PinResult.Right -> PinAnswer(checked = true, profiles = asked.filter { PinHash.matches(pin, it.pin!!) }.map { it.id })
            PinResult.Wrong -> PinAnswer(checked = true)
            is PinResult.Wait -> PinAnswer(checked = true, waitMs = result.ms)
        }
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
    override fun synced(id: String, name: String, account: String) {
        change { phones -> phones.map { if (it.id == id) it.copy(name = name, account = account, lastSync = System.currentTimeMillis()) else it } }
        _phones.value.firstOrNull { it.id == id }?.let { onSynced(it.profileId) }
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
