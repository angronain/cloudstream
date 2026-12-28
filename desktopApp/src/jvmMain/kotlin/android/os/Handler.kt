@file:Suppress("unused")

package android.os

import java.util.concurrent.CopyOnWriteArrayList
import javax.swing.SwingUtilities
import javax.swing.Timer

/** Only the main thread has one, which is the thread that draws the app */
open class Looper private constructor() {
    open fun isCurrentThread(): Boolean = SwingUtilities.isEventDispatchThread()

    companion object {
        private val main = Looper()

        @JvmStatic
        fun getMainLooper(): Looper = main

        @JvmStatic
        fun myLooper(): Looper? = if (main.isCurrentThread()) main else null
    }
}

/** Runs code on the main thread, extensions use one around everything they do with a WebView */
open class Handler(private val looper: Looper) {
    constructor() : this(Looper.getMainLooper())

    private class Waiting(val code: Runnable, val token: Any?) {
        var timer: Timer? = null

        @Volatile
        var isCancelled = false
    }

    private val waiting = CopyOnWriteArrayList<Waiting>()

    open fun getLooper(): Looper = looper
    fun post(r: Runnable): Boolean = add(r, null, 0)
    fun postDelayed(r: Runnable, delayMillis: Long): Boolean = add(r, null, delayMillis)
    fun postDelayed(r: Runnable, token: Any?, delayMillis: Long): Boolean = add(r, token, delayMillis)

    private fun add(code: Runnable, token: Any?, delay: Long): Boolean {
        val item = Waiting(code, token)
        waiting += item
        fun run() {
            waiting -= item
            if (!item.isCancelled) code.run()
        }
        if (delay <= 0) SwingUtilities.invokeLater(::run)
        else item.timer = Timer(delay.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()) { run() }.apply {
            isRepeats = false
            start()
        }
        return true
    }

    private fun cancel(which: (Waiting) -> Boolean) = waiting.filter(which).forEach {
        it.isCancelled = true
        it.timer?.stop()
        waiting -= it
    }

    fun removeCallbacks(r: Runnable) = cancel { it.code === r }

    /** All of them for null */
    fun removeCallbacksAndMessages(token: Any?) = cancel { token == null || it.token === token }
}
