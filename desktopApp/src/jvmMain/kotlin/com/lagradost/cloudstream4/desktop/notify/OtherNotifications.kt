package com.lagradost.cloudstream4.desktop.notify

import com.lagradost.cloudstream3.mvvm.logError
import java.awt.EventQueue
import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.Window
import java.awt.image.BufferedImage
import java.io.File
import java.util.concurrent.TimeUnit
import javax.swing.Timer
import kotlin.concurrent.thread

/** A tray icon that is only there while its notification is, each has its own so a click says which one it was */
internal class WindowsNotifications : NotificationSystem {
    override fun show(notification: AppNotification) = EventQueue.invokeLater {
        try {
            if (!SystemTray.isSupported()) return@invokeLater
            val tray = SystemTray.getSystemTray()
            val image = Window.getWindows().firstNotNullOfOrNull { it.iconImages.firstOrNull() } ?: BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB)
            val icon = TrayIcon(image, "CloudStream").apply { isImageAutoSize = true }
            icon.addActionListener {
                tray.remove(icon)
                Notifier.onClick(notification)
            }
            tray.add(icon)
            icon.displayMessage(notification.title, notification.body, TrayIcon.MessageType.NONE)
            Timer(SHOWN_MS) { tray.remove(icon) }.apply { isRepeats = false }.start()
        } catch (t: Throwable) {
            logError(t)
        }
    }

    private companion object {
        const val SHOWN_MS = 60_000
    }
}

/** notify-send, which most desktops have and which talks to the notification service over D-Bus */
internal class LinuxNotifications(private val tool: String) : NotificationSystem {
    override fun show(notification: AppNotification) {
        thread(isDaemon = true, name = "Notification") {
            try {
                // Waits for a click, versions before 0.8 cannot and refuse the option
                if (run(command(notification, clickable = true)) { if (it == "default") Notifier.onClick(notification) } != 0) {
                    run(command(notification, clickable = false)) {}
                }
            } catch (t: Throwable) {
                logError(t)
            }
        }
    }

    private fun run(command: List<String>, onLine: (String) -> Unit): Int {
        val process = ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        // Some desktops keep notifications until they are dismissed, the click is not waited for that long
        val reader = thread(isDaemon = true, name = "Notification click") {
            runCatching { process.inputStream.bufferedReader().forEachLine { onLine(it.trim()) } }
        }
        if (!process.waitFor(CLICKABLE_HOURS, TimeUnit.HOURS)) {
            process.destroy()
            return 0
        }
        reader.join(1_000)
        return process.exitValue()
    }

    internal fun command(notification: AppNotification, clickable: Boolean): List<String> = buildList {
        add(tool)
        add("--app-name=CloudStream")
        icon?.let { add("--icon=$it") }
        if (clickable) add("--action=default=CloudStream")
        // Names can start with a dash
        add("--")
        add(notification.title)
        // The text can have markup, the title cannot
        add(notification.body.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;"))
    }

    internal companion object {
        private const val CLICKABLE_HOURS = 2L

        fun create(): LinuxNotifications? = System.getenv("PATH").orEmpty().split(File.pathSeparator)
            .map { File(it, "notify-send") }.firstOrNull { it.canExecute() }?.let { LinuxNotifications(it.path) }

        /** The icon the installer puts next to the app */
        private val icon: String? by lazy {
            System.getProperty("jpackage.app-path")?.let(::File)?.let { it.parentFile?.parentFile?.resolve("lib/${it.name}.png") }?.takeIf { it.exists() }?.path
        }
    }
}
