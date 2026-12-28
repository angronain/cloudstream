package com.lagradost.cloudstream4.desktop.player

import com.lagradost.cloudstream3.mvvm.logError
import javax.swing.SwingUtilities

/** The player that is open, in the window or in picture-in-picture. There is never more than one. */
object ActivePlayer {
    @Volatile
    var steering: PlayerSteering? = null

    /** Null while nothing is open, or if it was closed just now */
    val now: PlayerMoment? get() = steering?.let { runCatching { it.now }.getOrNull() }

    /** Does something with the player as if someone in front of it did */
    fun steer(block: PlayerSteering.() -> Unit) = SwingUtilities.invokeLater {
        val player = steering ?: return@invokeLater
        try {
            StillWatching.shared.sign()
            player.block()
        } catch (t: Throwable) {
            logError(t)
        }
    }
}
