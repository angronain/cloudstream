package com.lagradost.cloudstream4.desktop.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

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

object Profiles {
    private val _active = MutableStateFlow(Profile(Profile.MAIN, ""))

    /** The profile that is being used */
    val active: StateFlow<Profile> = _active.asStateFlow()
}
