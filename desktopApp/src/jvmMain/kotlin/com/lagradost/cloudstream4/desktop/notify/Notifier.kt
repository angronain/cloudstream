package com.lagradost.cloudstream4.desktop.notify

import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.desktop.data.AppDirs
import com.lagradost.cloudstream4.desktop.data.OperatingSystem
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow

/** [id] replaces an earlier notification with the same one where the system can, [url] is the title a click opens */
data class AppNotification(val id: String, val title: String, val body: String, val url: String? = null)

/** What a system shows notifications with */
internal interface NotificationSystem {
    /** Asks the user to allow notifications, on systems where that is needed */
    fun requestPermission() {}
    fun show(notification: AppNotification)
}

/** Notifications of the system. Where they are not available nothing happens. */
object Notifier {
    private val system: NotificationSystem? by lazy {
        try {
            when (AppDirs.os) {
                OperatingSystem.MacOS -> if (MacNotifications.isAvailable()) MacNotifications() else null
                OperatingSystem.Windows -> WindowsNotifications()
                OperatingSystem.Linux -> LinuxNotifications.create()
            }
        } catch (t: Throwable) {
            logError(t)
            null
        }
    }

    private val _denied = MutableStateFlow(false)
    /** The user or the system refused notifications, known once one was to be shown */
    val denied: StateFlow<Boolean> = _denied.asStateFlow()

    private val clicked = Channel<AppNotification>(Channel.CONFLATED)
    /** The notifications the user clicked */
    val clicks: Flow<AppNotification> = clicked.receiveAsFlow()

    /** Listens for clicks on notifications that are still there from before, asks the user nothing */
    fun start() {
        system
    }

    fun requestPermission() = quietly { it.requestPermission() }

    fun show(notification: AppNotification) = quietly { it.show(notification) }

    private fun quietly(block: (NotificationSystem) -> Unit) {
        try {
            system?.let(block)
        } catch (t: Throwable) {
            logError(t)
        }
    }

    internal fun onClick(notification: AppNotification) {
        clicked.trySend(notification)
    }

    internal fun onPermission(granted: Boolean) {
        _denied.value = !granted
    }
}
