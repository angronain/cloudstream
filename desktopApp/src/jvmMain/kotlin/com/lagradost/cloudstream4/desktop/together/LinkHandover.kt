package com.lagradost.cloudstream4.desktop.together

import com.lagradost.cloudstream4.together.Invite
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import kotlin.concurrent.thread

/**
 * Windows and Linux start the app once more for every link that is clicked, with the link as an argument. That second
 * one gives it to the app that runs already, over a socket which is a [file] in the app's own folder and so only for the
 * same person, and ends. macOS does all of this by itself.
 */
internal class LinkHandover(private val file: File) {
    /** True if an app that runs has taken the link */
    fun give(link: String): Boolean {
        val text = link.toByteArray()
        if (text.size > MAX_BYTES) return false
        var isTaken = false
        attempt {
            val channel = SocketChannel.open(StandardProtocolFamily.UNIX)
            within(ANSWER_MS, channel) {
                channel.connect(UnixDomainSocketAddress.of(file.toPath()))
                channel.write(ByteBuffer.wrap(text + END))
                isTaken = channel.read(ByteBuffer.allocate(1)) == 1
            }
        }
        return isTaken
    }

    /** Takes links from now on, on a thread of its own. False if another copy of the app does so already. */
    fun listen(onLink: (String) -> Unit): Boolean {
        val server = attempt { open() } ?: return false
        thread(name = "Links", isDaemon = true) {
            while (server.isOpen) {
                val channel = attempt { server.accept() } ?: break
                within(READ_MS, channel) {
                    val link = read(channel) ?: return@within
                    onLink(link)
                    channel.write(ByteBuffer.wrap(byteArrayOf(1)))
                }
            }
        }
        return true
    }

    private fun open(): ServerSocketChannel? {
        val address = UnixDomainSocketAddress.of(file.toPath())
        val isThere = attempt { SocketChannel.open(address).close() } != null
        if (isThere) return null
        // One may be left behind by an app that ended without a word. Not asked whether it exists, Windows can say no to that for a socket.
        file.delete()
        file.deleteOnExit()
        return ServerSocketChannel.open(StandardProtocolFamily.UNIX).apply { bind(address) }
    }

    private fun read(channel: SocketChannel): String? {
        val text = ByteArrayOutputStream()
        val buffer = ByteBuffer.allocate(512)
        while (text.size() <= MAX_BYTES) {
            if (channel.read(buffer.clear()) < 0) return null
            val end = (0 until buffer.position()).firstOrNull { buffer.get(it) == END } ?: buffer.position()
            text.write(buffer.array(), 0, end)
            if (end < buffer.position()) return text.toString(Charsets.UTF_8)
        }
        return null
    }

    /** These sockets know no time limit of their own, closing one ends whatever waits for it */
    private fun within(ms: Long, channel: SocketChannel, block: () -> Unit) {
        val work = thread(isDaemon = true) { attempt(block) }
        work.join(ms)
        attempt { channel.close() }
        work.join()
    }

    private fun <T> attempt(block: () -> T): T? = try {
        block()
    } catch (_: IOException) {
        null
    } catch (_: UnsupportedOperationException) {
        // An old Windows without such sockets, or a folder with a name that is too long
        null
    }

    companion object {
        private const val END = '\n'.code.toByte()
        /** An invite has 1200 characters at most */
        private const val MAX_BYTES = 2_000
        private const val ANSWER_MS = 4_000L
        private const val READ_MS = 2_000L

        /** The invite among the arguments the app was started with. It takes no others, whatever a link is made to look like. */
        fun linkIn(args: Array<String>): String? = args.firstOrNull { it.startsWith("${Invite.SCHEME}://", ignoreCase = true) && Invite.read(it) != null }
    }
}
