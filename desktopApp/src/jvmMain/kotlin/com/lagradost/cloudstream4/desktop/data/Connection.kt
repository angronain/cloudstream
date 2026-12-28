package com.lagradost.cloudstream4.desktop.data

import okhttp3.Interceptor
import java.net.NetworkInterface

/**
 * Whether this computer is online, as far as that shows by itself: nothing is ever asked just to find out. When a site
 * does not answer, another one that did a moment ago tells that it is the site and not the connection.
 */
object Connection {
    private const val KEPT = 64
    private val answers = ArrayDeque<Long>()

    /** Notes every answer from the internet, also one that says no */
    val watcher = Interceptor { chain ->
        chain.proceed(chain.request()).also { response ->
            // Not one from the cache, or from this computer
            if (response.networkResponse != null && chain.request().url.host !in LOCAL) answered()
        }
    }

    internal fun answered(now: Long = System.currentTimeMillis()) = synchronized(answers) {
        // Many arrive together, one per half second tells as much
        if (answers.lastOrNull()?.let { now - it in 0..500 } == true) return@synchronized
        answers += now
        if (answers.size > KEPT) answers.removeFirst()
    }

    fun answeredBetween(from: Long, to: Long): Boolean = synchronized(answers) { answers.any { it in from..to } }

    /** False when there is no network at all, as in flight mode */
    fun hasNetwork(): Boolean = runCatching {
        NetworkInterface.networkInterfaces().anyMatch { it.isUp && !it.isLoopback && it.inetAddresses().anyMatch { address -> !address.isLinkLocalAddress && !address.isLoopbackAddress } }
    }.getOrDefault(true)

    private val LOCAL = setOf("localhost", "127.0.0.1", "::1")
}
