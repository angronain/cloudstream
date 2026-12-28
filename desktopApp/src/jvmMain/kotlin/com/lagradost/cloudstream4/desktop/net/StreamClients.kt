package com.lagradost.cloudstream4.desktop.net

import com.lagradost.cloudstream3.app
import com.lagradost.nicehttp.ignoreAllSSLErrors
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** The clients videos are loaded with. All of them only connect where [VpnGuard] lets them. */
internal object StreamClients {
    private val clients = ConcurrentHashMap<String, OkHttpClient>()

    @Volatile
    private var base: OkHttpClient? = null

    private fun get(name: String, use: Use, build: OkHttpClient.Builder.() -> Unit): OkHttpClient {
        // Replaced when the app starts, with one that looks names up as set
        val base = app.baseClient
        if (this.base !== base) {
            clients.clear()
            this.base = base
        }
        return clients.computeIfAbsent("$name $use") { base.newBuilder().socketFactory(VpnGuard.sockets(use)).followRedirects(true).apply(build).build() }
    }

    /** For the first connection, the same as everything else in the app uses */
    fun usual(use: Use): OkHttpClient = get("usual", use) {
        // A player that is paused leaves its connection waiting
        if (use == Use.Playback) readTimeout(60, TimeUnit.SECONDS)
    }

    /**
     * For all further ones. HTTP/2 puts requests to one host on a single connection, where they share the speed a host
     * gives each connection, so these speak HTTP/1.1.
     */
    fun separate(use: Use): OkHttpClient = get("separate", use) { separate() }

    /** The same for the segments of HLS downloads, which were always loaded whatever the certificate of the host */
    fun separateLenient(use: Use): OkHttpClient = get("lenient", use) {
        separate()
        ignoreAllSSLErrors()
    }

    private fun OkHttpClient.Builder.separate() {
        protocols(listOf(Protocol.HTTP_1_1))
        connectionPool(ConnectionPool(ConnectionBudget.MOST, 20, TimeUnit.SECONDS))
        readTimeout(10, TimeUnit.SECONDS)
        // One more attempt behind its back would be one more connection
        retryOnConnectionFailure(false)
    }

    /** Closes connections that are open for later, after the VPN went off */
    fun forgetConnections() = clients.values.forEach { it.connectionPool.evictAll() }
}

/** What "bytes 100-199/1000" says, null if it is not that */
internal class ContentRange(val from: Long, val size: Long) {
    companion object {
        private val format = Regex("""bytes\s+(\d+)-(\d+)/(\d+)""")

        fun of(response: Response): ContentRange? =
            format.find(response.header("Content-Range").orEmpty())?.destructured?.let { (from, _, size) -> ContentRange(from.toLong(), size.toLong()) }
    }
}

/** If [other] is a part of the same file as this, as far as the host says */
internal fun Response.isSameFile(other: Response): Boolean {
    val tag = header("ETag")?.takeUnless { it.startsWith("W/") } ?: return true
    return other.header("ETag")?.takeUnless { it.startsWith("W/") }?.equals(tag) != false
}

/** Ends the answer of [this]. Closing reads on for a moment to keep the connection, cancelling hangs up when much is left. */
internal fun Call.finish(response: Response, isDone: Boolean) {
    if (!isDone) cancel()
    runCatching { response.close() }
}
