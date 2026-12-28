package com.lagradost.cloudstream4.desktop.web

import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream4.desktop.plugins.ExtensionClassLoader
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import java.awt.AWTEvent
import java.awt.Toolkit
import java.awt.event.InputEvent
import java.util.concurrent.CopyOnWriteArrayList

/**
 * What the person is waiting for right now. A window with a site's check may only open for the extension they just
 * used, never for a home page, a download or another source loading in the background.
 */
internal object UserActions {
    /** Opening something is right after a click or key, a next episode that starts by itself is not */
    private const val RECENT_MS = 10_000L

    private val waitingFor = CopyOnWriteArrayList<ClassLoader>()

    @Volatile
    private var lastInput = 0L

    fun install() {
        Toolkit.getDefaultToolkit().addAWTEventListener({ event ->
            if (event is InputEvent) lastInput = System.currentTimeMillis()
        }, AWTEvent.MOUSE_EVENT_MASK or AWTEvent.KEY_EVENT_MASK)
    }

    fun isWaitingFor(extension: ClassLoader?): Boolean = extension != null && extension in waitingFor

    /** The extension whose code is running, however deep in the app's own */
    fun callingExtension(): ClassLoader? = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE).walk { frames ->
        frames.map { it.declaringClass.classLoader }.filter { it is ExtensionClassLoader }.findFirst().orElse(null)
    }

    /** Whose cookies [extension] uses. Everything that belongs to no extension shares the ones of "" */
    fun ownerOf(extension: ClassLoader?): String = (extension as? ExtensionClassLoader)?.owner.orEmpty()

    /**
     * Runs [block], which uses [api] because of something the person did if [byPerson]. The time a check is open does
     * not count towards [timeoutMs], they may need longer than the source.
     */
    suspend fun <T> during(api: MainAPI, timeoutMs: Long? = null, byPerson: Boolean = true, block: suspend () -> T): T {
        val extension = api.javaClass.classLoader
        val counts = byPerson && System.currentTimeMillis() - lastInput < RECENT_MS
        if (counts) waitingFor += extension
        try {
            return if (timeoutMs == null) block() else withPatience(timeoutMs, SiteChecks::openMs, block)
        } finally {
            if (counts) waitingFor -= extension
        }
    }

    /** Like withTimeout, but as much longer as [pausedMs] went up meanwhile */
    internal suspend fun <T> withPatience(timeoutMs: Long, pausedMs: () -> Long, block: suspend () -> T): T = coroutineScope {
        val work = async { block() }
        var counted = pausedMs()
        var budget = timeoutMs
        while (true) {
            try {
                return@coroutineScope withTimeout(budget) { work.await() }
            } catch (e: TimeoutCancellationException) {
                // Done just now after all, or its own time ran out
                if (work.isCompleted) return@coroutineScope work.await()
                val now = pausedMs()
                budget = now - counted
                counted = now
                if (budget <= 0) {
                    work.cancel()
                    throw e
                }
            }
        }
        @Suppress("UNREACHABLE_CODE")
        error("Never here")
    }
}
