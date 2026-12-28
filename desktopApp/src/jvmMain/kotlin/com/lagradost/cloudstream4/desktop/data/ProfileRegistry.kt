package com.lagradost.cloudstream4.desktop.data

import com.lagradost.cloudstream4.desktop.data.ProfileRules.isGuardian
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * Who the profiles are and which is active, saved in [store] without their PINs, which only [pins] has.
 * There always is a main one, and as long as it is the only one nothing is saved about it.
 *
 * @param onCreated called for a new profile of this computer, while it is not active yet
 * @param onDeleted called to delete what belongs to a profile
 */
internal class ProfileRegistry(
    private val store: JsonFileStore,
    private val pins: ProfilePins,
    private val onCreated: (String) -> Unit,
    private val onDeleted: (String) -> Unit,
) {
    private data class State(val profiles: List<Profile>, val active: String) {
        val current get() = profiles.firstOrNull { it.id == active } ?: profiles.first { it.id == Profile.MAIN }
    }

    private val state = MutableStateFlow(load())

    private fun load(): State {
        val hashes = pins.hashes()
        val saved = store.get("profiles", emptyList<Profile>()).filter { isValidId(it.id) }.distinctBy { it.id }
        val main = saved.firstOrNull { it.id == Profile.MAIN } ?: Profile(Profile.MAIN, "")
        val all = (listOf(main) + saved.filter { it.id != Profile.MAIN }).map { it.copy(pin = hashes[it.id]) }
        return State(all, store.get("activeProfile", Profile.MAIN))
    }

    val list: StateFlow<List<Profile>> = DerivedStateFlow({ state.value.profiles }, state.map { it.profiles })
    val active: StateFlow<Profile> = DerivedStateFlow({ state.value.current }, state.map { it.current })

    private val _chosen = MutableStateFlow(state.value.profiles.size == 1 && state.value.current.pin == null)
    val chosen: StateFlow<Boolean> = _chosen.asStateFlow()

    /** When profiles were deleted, so a computer that still has them deletes them too instead of bringing them back */
    var deleted: Map<String, Long>
        get() = store.get("deletedProfiles", emptyMap())
        private set(value) = store.set("deletedProfiles", value)

    @Synchronized
    private fun change(transform: (State) -> State) {
        val before = state.value
        val next = transform(before)
        if (next == before) return
        state.value = next
        if (next.profiles != before.profiles) store.set("profiles", next.profiles.map { it.copy(pin = null) })
        if (next.active != before.active) store.set("activeProfile", next.active)
    }

    fun switchTo(id: String) {
        if (state.value.profiles.none { it.id == id }) return
        change { it.copy(active = id) }
        _chosen.value = true
    }

    @Synchronized
    fun create(profile: Profile): Profile {
        val now = System.currentTimeMillis()
        val new = clean(profile).copy(id = UUID.randomUUID().toString(), pin = null, createdAt = now, updatedAt = now)
        change { it.copy(profiles = it.profiles + new) }
        onCreated(new.id)
        return new
    }

    fun edit(id: String, transform: (Profile) -> Profile) = change { current ->
        current.copy(profiles = current.profiles.map { old ->
            if (old.id != id) return@map old
            val new = clean(transform(old)).copy(id = old.id, pin = old.pin, createdAt = old.createdAt, updatedAt = old.updatedAt)
            if (new == old) old else new.copy(updatedAt = maxOf(System.currentTimeMillis(), old.updatedAt + 1))
        })
    }

    @Synchronized
    fun delete(id: String): Boolean {
        if (id == Profile.MAIN || state.value.profiles.none { it.id == id }) return false
        remove(id, System.currentTimeMillis())
        return true
    }

    private fun remove(id: String, at: Long) {
        // Someone has to say who goes on watching, nobody is put into the main profile without its PIN
        if (state.value.current.id == id && _chosen.value) _chosen.value = state.value.profiles.size == 2 && state.value.profiles.none { it.id != id && it.pin != null }
        // Its files last, by then nothing opens them again
        change { State(it.profiles.filterNot { profile -> profile.id == id }, if (it.active == id) Profile.MAIN else it.active) }
        deleted = deleted + (id to at)
        pins.set(id, null)
        onDeleted(id)
    }

    suspend fun setPin(id: String, pin: String?) {
        require(pin == null || PinHash.isValid(pin)) { "Not a PIN" }
        val hash = withContext(Dispatchers.Default) { pin?.let(pins::hash) }
        synchronized(this) {
            if (state.value.profiles.none { it.id == id }) return
            pins.set(id, hash)
            // Not a change to sync, so it leaves updatedAt alone
            change { current -> current.copy(profiles = current.profiles.map { if (it.id == id) it.copy(pin = hash) else it }) }
        }
    }

    suspend fun checkPin(pin: String, openers: List<Profile>): PinResult =
        withContext(Dispatchers.Default) { pins.check(pin, openers.mapNotNull { it.pin }) }

    fun pinWaitMs(): Long = pins.waitMs()

    /** Takes in the profiles of another computer, see [ProfileRules.merged]. PINs in it are ignored */
    @Synchronized
    fun merge(remote: SyncFile) {
        remote.deleted.forEach { (id, at) ->
            val local = state.value.profiles.firstOrNull { it.id == id } ?: return@forEach
            // The one in use is deleted the next time the app starts
            val inUse = _chosen.value && state.value.current.id == id
            if (id != Profile.MAIN && at > local.updatedAt && !inUse) remove(id, at)
        }
        val guarded = state.value.profiles.any { it.isGuardian }
        val gone = deleted
        val theirs = remote.profiles.map { it.profile }.filter { isValidId(it.id) && it.id != Profile.MAIN } + listOfNotNull(remote.profile?.copy(id = Profile.MAIN))
        change { current ->
            val known = current.profiles.mapTo(HashSet()) { it.id }
            val merged = current.profiles.map { local -> theirs.firstOrNull { it.id == local.id }?.let { ProfileRules.merged(local, clean(it), guarded) } ?: local }
            val new = theirs.filter { it.id !in known && it.updatedAt > (gone[it.id] ?: -1) }.distinctBy { it.id }.map { clean(it).copy(pin = null) }
            current.copy(profiles = merged + new)
        }
    }

    /** Puts the profiles of a backup back, as the latest change for the other computers too */
    @Synchronized
    fun restore(profiles: List<Profile>) {
        val now = System.currentTimeMillis()
        val restored = profiles.filter { isValidId(it.id) }.associateBy { it.id }
        change { current ->
            val known = current.profiles.map { old -> restored[old.id]?.let { clean(it).copy(pin = old.pin, updatedAt = now) } ?: old }
            current.copy(profiles = known + restored.values.filter { new -> known.none { it.id == new.id } }.map { clean(it).copy(pin = null, updatedAt = now) })
        }
        if (deleted.keys.any { it in restored }) deleted = deleted - restored.keys
    }

    companion object {
        /** Ids are file names and come from other computers too */
        fun isValidId(id: String) = Regex("[A-Za-z0-9_-]{1,64}").matches(id)

        private fun clean(profile: Profile) = profile.copy(
            name = profile.name.trim().take(40), maxAge = profile.maxAge?.coerceIn(0, 21), hiddenGenres = profile.hiddenGenres - profile.likedGenres,
        )
    }
}
