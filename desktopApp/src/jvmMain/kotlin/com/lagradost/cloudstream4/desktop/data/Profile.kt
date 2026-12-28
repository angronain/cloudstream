package com.lagradost.cloudstream4.desktop.data

import kotlinx.coroutines.flow.StateFlow

/** One person using the app, with a library, history and taste of their own */
data class Profile(
    val id: String,
    val name: String,
    /** Which of the app's own pictures it has */
    val avatar: Int = 0,
    /** Only titles made for people this old or younger, null for no limit. Titles without a known rating are then left out too. */
    val maxAge: Int? = null,
    /** TMDB genre ids to see more of */
    val likedGenres: Set<Int> = emptySet(),
    /** TMDB genre ids that are never suggested */
    val hiddenGenres: Set<Int> = emptySet(),
    /** Languages to suggest titles in, as ISO 639-1 codes. Empty to go by what is watched */
    val likedLanguages: Set<String> = emptySet(),
    /** Salted hash of the PIN that opens this profile, null without one */
    val pin: String? = null,
    val createdAt: Long = 0,
    val updatedAt: Long = 0,
) {
    companion object {
        /** The profile that has everything from before there were profiles */
        const val MAIN = "main"
    }
}

/** What to call the profile, the main one has no name until the user gives it one */
val Profile.title: String get() = name.ifBlank { if (id == Profile.MAIN) tr("Main profile") else tr("Profile") }

/** The people using the app. Who may do what is decided in [ProfileRules], the screens ask for a PIN where that says so. */
object Profiles {
    private val registry get() = AppData.store.profiles

    val list: StateFlow<List<Profile>> get() = registry.list

    /** The profile that is being used */
    val active: StateFlow<Profile> get() = registry.active

    /**
     * Whether someone said who is watching since the app started. Until then [active] is the last one that was used,
     * nothing of it is shown and nothing is checked for it. With a single profile there is nothing to say.
     */
    val chosen: StateFlow<Boolean> get() = registry.chosen

    /** Changes to [id]. What still goes on for the profile before it, like saving a position, stays with that one */
    fun switchTo(id: String) = registry.switchTo(id)

    /** Adds [profile] under a new id, its PIN is set with [setPin] */
    fun create(profile: Profile): Profile = registry.create(profile)

    /** Changes what the user chose about a profile, not its id or PIN */
    fun edit(id: String, change: (Profile) -> Profile) = registry.edit(id, change)

    /** Deletes a profile and everything in it, on synced computers too. False for the main and the last one */
    fun delete(id: String): Boolean = registry.delete(id)

    /** Sets or removes the PIN of a profile, on this computer only. Slow on purpose, see [PinHash] */
    suspend fun setPin(id: String, pin: String?) = registry.setPin(id, pin)

    /** Whether [pin] is the one of any of [openers]. Slow on purpose, and refused for a while after several wrong ones */
    suspend fun checkPin(pin: String, openers: List<Profile>): PinResult = registry.checkPin(pin, openers)

    /** How long until a PIN is looked at again after wrong ones, 0 when it is now */
    fun pinWaitMs(): Long = registry.pinWaitMs()
}
