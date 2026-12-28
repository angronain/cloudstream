package com.lagradost.cloudstream4.desktop.sync

import com.lagradost.cloudstream4.desktop.data.AppLog
import com.lagradost.cloudstream4.sync.DesktopPairings
import com.lagradost.cloudstream4.sync.DesktopSession
import com.lagradost.cloudstream4.sync.SyncAddress
import com.lagradost.cloudstream4.sync.SyncException
import com.lagradost.cloudstream4.sync.SyncProtocol
import com.lagradost.cloudstream4.sync.isHome
import java.net.BindException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Waits for phones, only while syncing with them is turned on. Everything it says and believes is up to [DesktopSession]. */
class PhoneSyncServer(
    private val pairings: DesktopPairings,
    /** Null is every network of this computer */
    address: InetAddress? = null,
    preferredPort: Int = SyncProtocol.PORT,
    /** How long a connection may take to show it belongs to a paired phone, typing the code comes before that */
    private val strangerMs: Long = 20_000,
) {
    private val server: ServerSocket = try {
        open(address, preferredPort)
    } catch (_: BindException) {
        open(address, 0)
    }
    val port: Int get() = server.localPort

    private val places = Semaphore(MAX_CONNECTIONS)
    private val sockets = java.util.concurrent.ConcurrentHashMap.newKeySet<Socket>()

    /** The connections that stay open to steer the player, by the pairing. They take none of the places for syncing. */
    private val remotes = HashMap<String, Socket>()
    private val timer = Executors.newSingleThreadScheduledExecutor { Thread(it, "PhoneSyncTimer").apply { isDaemon = true } }

    init {
        thread(name = "PhoneSync", isDaemon = true) {
            while (!server.isClosed) {
                val socket = try {
                    server.accept()
                } catch (_: Exception) {
                    if (server.isClosed) break
                    // Out of file handles or the like, no reason to spin
                    Thread.sleep(500)
                    continue
                }
                if (!socket.inetAddress.isHome || !places.tryAcquire()) {
                    runCatching { socket.close() }
                    continue
                }
                sockets += socket
                thread(name = "PhoneSyncConnection", isDaemon = true) {
                    val place = AtomicBoolean(true)
                    fun leave() {
                        if (place.compareAndSet(true, false)) places.release()
                    }
                    try {
                        serve(socket, ::leave)
                    } finally {
                        runCatching { socket.close() }
                        sockets -= socket
                        synchronized(remotes) { remotes.values.remove(socket) }
                        leave()
                    }
                }
            }
        }
    }

    private fun open(address: InetAddress?, port: Int) = ServerSocket().apply {
        reuseAddress = true
        try {
            bind(if (address == null) InetSocketAddress(port) else InetSocketAddress(address, port), 8)
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    private fun closeLater(socket: Socket, ms: Long): ScheduledFuture<*>? =
        runCatching { timer.schedule(Runnable { runCatching { socket.close() } }, ms, TimeUnit.MILLISECONDS) }.getOrNull()

    /** False if there are too many. One phone has one at a time, what it left behind when it lost the network is closed. */
    private fun stay(id: String, socket: Socket): Boolean = synchronized(remotes) {
        if (id !in remotes && remotes.size >= MAX_REMOTES) return false
        remotes.put(id, socket)?.let { runCatching { it.close() } }
        true
    }

    private fun serve(socket: Socket, leave: () -> Unit) {
        var limit = closeLater(socket, strangerMs)
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = SyncAddress.READ_TIMEOUT_MS
            DesktopSession(pairings).serve(
                socket.getInputStream(), socket.getOutputStream(),
                lasting = { id ->
                    stay(id, socket).also { stays ->
                        if (stays) {
                            // As long as the phone wants, a phone that is gone is noticed by the time limit for reading
                            limit?.cancel(false)
                            leave()
                        }
                    }
                },
            ) {
                limit?.cancel(false)
                limit = closeLater(socket, PHONE_MS)
            }
        } catch (_: SyncException) {
            // Cut off or not a phone, anything on the network can cause these
        } catch (t: Throwable) {
            AppLog.log("Phone sync: ${t.javaClass.simpleName}")
        } finally {
            limit?.cancel(false)
        }
    }

    fun close() {
        runCatching { server.close() }
        sockets.forEach { runCatching { it.close() } }
        timer.shutdownNow()
    }

    private companion object {
        const val MAX_CONNECTIONS = 6
        const val MAX_REMOTES = 6
        const val PHONE_MS = 120_000L
    }
}
