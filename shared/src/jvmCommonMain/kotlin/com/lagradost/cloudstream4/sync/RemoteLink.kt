package com.lagradost.cloudstream4.sync

import java.io.Closeable
import java.net.Socket
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * One connection to steer the computer with, from [run] until [close] or until it is lost. Everything pressed is sent
 * by a thread of its own, so that [act] can be called from the screen.
 */
class RemoteLink(private val told: (RemoteState) -> Unit, private val answered: (RemoteAnswer) -> Unit = {}) : Closeable {
    private class Pressed(val action: RemoteAction?, val value: Long?, val track: String?, val play: RemotePlay?)

    private val pressed = LinkedBlockingDeque<Pressed>()

    @Volatile
    private var socket: Socket? = null

    @Volatile
    private var closed = false

    /** Does not return before the connection is over. Normally after [close], else with why: a [SyncException] or a [RemoteRefused] */
    fun run(address: SyncAddress, key: PairingKey, name: String) {
        try {
            address.connect { open ->
                socket = open
                if (closed) return@connect
                val (remote, first) = PhoneSession(open.getInputStream(), open.getOutputStream()).remote(key, name)
                told(first)
                val sender = thread(name = "ComputerRemote", isDaemon = true) {
                    try {
                        while (!closed) send(remote)
                    } catch (_: Exception) {
                        // The other thread says why
                        runCatching { open.close() }
                    }
                }
                try {
                    while (!closed) remote.receive().run {
                        state?.let(told)
                        answer?.let(answered)
                    }
                } finally {
                    remote.close()
                    sender.interrupt()
                }
            }
        } catch (e: Exception) {
            if (!closed) throw e
        } finally {
            closed = true
        }
    }

    private fun send(remote: PhoneRemote) {
        val next = pressed.poll(RemoteProtocol.BEAT_MS, TimeUnit.MILLISECONDS) ?: return remote.stillThere()
        when {
            next.play != null -> remote.play(next.play)
            next.action != null -> remote.act(next.action, next.value, next.track)
        }
    }

    fun act(action: RemoteAction, value: Long? = null, track: String? = null) {
        if (closed) return
        // Of a slider that is being moved only the last place counts
        if (action in LAST_COUNTS) pressed.removeIf { it.action == action }
        pressed.add(Pressed(action, value, track, null))
    }

    fun play(request: RemotePlay) {
        pressed.add(Pressed(null, null, null, request))
    }

    override fun close() {
        closed = true
        runCatching { socket?.close() }
    }

    companion object {
        private val LAST_COUNTS = setOf(RemoteAction.SeekTo, RemoteAction.Volume, RemoteAction.SubtitleDelay)

        /** Only to open something on the computer, without staying connected. Fails like [run]. */
        fun play(address: SyncAddress, key: PairingKey, name: String, request: RemotePlay): RemoteAnswer = address.connect { socket ->
            val (remote, _) = PhoneSession(socket.getInputStream(), socket.getOutputStream()).remote(key, name)
            remote.play(request)
            var answer: RemoteAnswer? = null
            while (answer == null) answer = remote.receive().answer
            answer
        }
    }
}
