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
 * The name the others see and the person's own relay, both empty until somebody types them. Its address has a key in it,
 * so it is encrypted, and in a file of its own that no backup takes along.
 */
object TogetherSettings {
    private const val NAME = "name"
    private const val RELAY = "relay"
    private const val EVENINGS = "evenings"

    private val prefs: SharedPreferences? by lazy { CloudStreamApp.context?.getSharedPreferences("together", Context.MODE_PRIVATE) }
    private val _name by lazy { MutableStateFlow(prefs?.getString(NAME, null).orEmpty()) }
    private val _relay by lazy { MutableStateFlow(RelayAddress.chosen(prefs?.getString(RELAY, null)?.let(KeyBox::open)?.let { String(it) }.orEmpty())) }

    val name: StateFlow<String> get() = _name
    /** The app's own unless somebody typed another one. Null if they turned it off, a room is only for the home network then. */
    val relay: StateFlow<RelayAddress?> get() = _relay

    fun setName(text: String) {
        val name = cleanNickname(text)
        _name.value = name
        prefs?.edit { putString(NAME, name) }
    }

    /** What was typed for it, empty for the app's own */
    fun typedRelay(): String = when (val relay = _relay.value) {
        null -> RelayAddress.OFF
        RelayAddress.BUILT_IN -> ""
        else -> relay.text()
    }

    /** False if [text] is no address of a relay, nothing changes then. Empty for the app's own, or [RelayAddress.OFF]. */
    fun setRelay(text: String): Boolean {
        val relay = RelayAddress.chosen(text)
        if (relay == null && !RelayAddress.isOff(text)) return false
        _relay.value = relay
        val typed = typedRelay()
        prefs?.edit { if (typed.isEmpty()) remove(RELAY) else putString(RELAY, KeyBox.seal(typed.toByteArray())) }
        return true
    }

    /** For [Evenings], whose codes and keys open rooms */
    internal fun evenings(): String? = prefs?.getString(EVENINGS, null)?.let(KeyBox::open)?.let { String(it) }

    internal fun setEvenings(text: String?) {
        prefs?.edit { if (text == null) remove(EVENINGS) else putString(EVENINGS, KeyBox.seal(text.toByteArray())) }
    }
}
