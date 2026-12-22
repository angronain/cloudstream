package com.lagradost.cloudstream4.desktop.cast

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedTrustManager
import kotlin.concurrent.thread

/** The TLS socket to a Cast device: writes messages, and gives the ones received to [onMessage] until [onClosed] */
class CastChannel private constructor(
    private val raw: Socket,
    private val socket: SSLSocket,
    private val onMessage: (CastMessage) -> Unit,
    private val onClosed: (CastChannel) -> Unit,
) {
    private val closed = AtomicBoolean(false)

    /** This computer's address on the network of the device, the one the device can reach it at */
    val localAddress: InetAddress get() = raw.localAddress

    /** When something last arrived, devices answer the heartbeat every few seconds */
    @Volatile
    var lastHeardAt: Long = System.nanoTime()
        private set

    private fun listen() = thread(name = "CastChannel", isDaemon = true) {
        try {
            val input = socket.inputStream.buffered()
            while (true) {
                val message = CastMessage.read(input) ?: break
                lastHeardAt = System.nanoTime()
                onMessage(message)
            }
        } catch (_: IOException) {
            // Closed, by us or because the device went away
        } finally {
            close()
            onClosed(this)
        }
    }

    @Synchronized
    fun send(message: CastMessage) {
        socket.outputStream.write(message.frame())
        socket.outputStream.flush()
    }

    fun close() {
        // The plain socket under the TLS one: closing that one first says goodbye, which waits on a device that is gone
        if (closed.compareAndSet(false, true)) runCatching { raw.close() }
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 6_000

        /**
         * Accepts any certificate. Cast devices sign their own, new ones every day, so there is nothing to check them
         * against. Only this file uses it, for the socket to the device: everything else keeps the normal checks.
         */
        private object DeviceCertificates : X509ExtendedTrustManager() {
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = throw UnsupportedOperationException()
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = throw UnsupportedOperationException()
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = throw UnsupportedOperationException()
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }

        private val sockets by lazy { SSLContext.getInstance("TLS").apply { init(null, arrayOf(DeviceCertificates), null) }.socketFactory }

        fun open(address: InetSocketAddress, onMessage: (CastMessage) -> Unit, onClosed: (CastChannel) -> Unit): CastChannel {
            if (!address.address.isPrivate) throw IOException("Not a device on this network")
            val raw = Socket()
            try {
                raw.connect(address, CONNECT_TIMEOUT_MS)
                raw.tcpNoDelay = true
                raw.soTimeout = CONNECT_TIMEOUT_MS
                val socket = sockets.createSocket(raw, address.hostString, address.port, true) as SSLSocket
                socket.startHandshake()
                // From here on the heartbeat notices a device that went away
                raw.soTimeout = 0
                return CastChannel(raw, socket, onMessage, onClosed).also { it.listen() }
            } catch (t: Throwable) {
                runCatching { raw.close() }
                throw t
            }
        }
    }
}
