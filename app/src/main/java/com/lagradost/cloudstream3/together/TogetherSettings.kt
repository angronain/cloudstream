package com.lagradost.cloudstream3.together

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.desktopsync.KeyBox
import com.lagradost.cloudstream4.together.RelayAddress
import com.lagradost.cloudstream4.together.cleanNickname
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The name the others see and the person's own relay, both empty until somebody types them. The address has a key in it,
 * so it is encrypted, and in a file of its own that no backup takes along.
 */
object TogetherSettings {
    private const val NAME = "name"
    private const val RELAY = "relay"
    private const val EVENINGS = "evenings"

    private val prefs: SharedPreferences? by lazy { CloudStreamApp.context?.getSharedPreferences("together", Context.MODE_PRIVATE) }
    private val _name by lazy { MutableStateFlow(prefs?.getString(NAME, null).orEmpty()) }
    private val _relay by lazy { MutableStateFlow(prefs?.getString(RELAY, null)?.let(KeyBox::open)?.let { RelayAddress.read(String(it)) }) }

    val name: StateFlow<String> get() = _name
    /** Null without one, a room is only for the home network then */
    val relay: StateFlow<RelayAddress?> get() = _relay

    fun setName(text: String) {
        val name = cleanNickname(text)
        _name.value = name
        prefs?.edit { putString(NAME, name) }
    }

    /** False if [text] is no address of a relay, nothing changes then. Empty for none. */
    fun setRelay(text: String): Boolean {
        val relay = if (text.isBlank()) null else RelayAddress.read(text) ?: return false
        _relay.value = relay
        prefs?.edit { if (relay == null) remove(RELAY) else putString(RELAY, KeyBox.seal(relay.text().toByteArray())) }
        return true
    }

    /** For [Evenings], whose codes and keys open rooms */
    internal fun evenings(): String? = prefs?.getString(EVENINGS, null)?.let(KeyBox::open)?.let { String(it) }

    internal fun setEvenings(text: String?) {
        prefs?.edit { if (text == null) remove(EVENINGS) else putString(EVENINGS, KeyBox.seal(text.toByteArray())) }
    }
}
