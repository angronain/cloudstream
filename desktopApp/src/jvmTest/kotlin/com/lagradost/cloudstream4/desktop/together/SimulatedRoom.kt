package com.lagradost.cloudstream4.desktop.together

import com.lagradost.cloudstream4.together.Doing
import com.lagradost.cloudstream4.together.GuestRoom
import com.lagradost.cloudstream4.together.HostRoom
import com.lagradost.cloudstream4.together.PlayerLook
import com.lagradost.cloudstream4.together.Room
import com.lagradost.cloudstream4.together.RoomPeer
import com.lagradost.cloudstream4.together.RoomSecrets
import com.lagradost.cloudstream4.together.RoomTitle
import com.lagradost.cloudstream4.together.SteeredPlayer
import com.lagradost.cloudstream4.together.Steering
import java.util.PriorityQueue
import kotlin.random.Random

/** Apps and the network between them, all in one thread and in a time of their own, so hours pass in a moment */
internal class World(seed: Int = 1) {
    val random = Random(seed)
    var ms = 0L
        private set
    private class Event(val at: Long, val order: Long, val run: () -> Unit)
    private val events = PriorityQueue<Event>(compareBy({ it.at }, { it.order }))
    private var order = 0L
    val apps = mutableListOf<App>()

    fun later(delay: Long, run: () -> Unit) {
        events += Event(ms + delay, order++, run)
    }

    fun run(forMs: Long, each: () -> Unit = {}) {
        val end = ms + forMs
        while (ms < end) {
            ms += 10
            while (events.isNotEmpty() && events.peek().at <= ms) events.poll().run()
            apps.forEach { it.step() }
            each()
        }
    }

    /** How a way behaves, can change at any time */
    class Way(var delayMs: LongRange = 20L..60L, var lost: Double = 0.0, var isBroken: Boolean = false)

    /** Joins a guest with the host by a way that delays, loses and turns round */
    fun connect(host: HostRoom, guest: GuestRoom, way: Way = Way(), isDirect: Boolean = false): RoomPeer {
        lateinit var toGuest: RoomPeer
        lateinit var toHost: RoomPeer
        fun peer(deliver: (ByteArray) -> Unit) = object : RoomPeer {
            override val isDirect = isDirect
            override fun close() = Unit
            override fun send(packet: ByteArray) {
                if (way.isBroken || random.nextDouble() < way.lost) return
                later(way.delayMs.random(random)) { if (!way.isBroken) deliver(packet) }
            }
        }
        toHost = peer { host.received(toGuest, it) }
        toGuest = peer { guest.received(toHost, it) }
        guest.opened(toHost)
        return toHost
    }

    /** One app: its room, its player and a clock that is off and runs a little faster or slower */
    inner class App(name: String, val offsetMs: Long, val skew: Double, code: RoomSecrets, print: List<Byte>? = null, lengthMs: Long = 3_600_000, isTv: Boolean = false) {
        val now: () -> Long = { offsetMs + (ms * (1 + skew)).toLong() }
        val room: Room = if (print == null) HostRoom(name, code, now) else GuestRoom(name, code, print, now)
        val player = SimulatedPlayer(this@World, 1 + skew, lengthMs, isTv)
        val steering = Steering(room, player, now)

        fun step() {
            if (ms % 100 == 0L) {
                room.tick()
                steering.tick()
            }
        }

        fun play() = steering.asked(play = true, seekMs = null)
        fun pause() = steering.asked(play = false, seekMs = null)
        fun seek(ms: Long) = steering.asked(play = null, seekMs = ms)
        fun open(title: RoomTitle) {
            player.load()
            steering.title = title
        }
    }

    fun app(name: String, offsetMs: Long = 0, skew: Double = 0.0, code: RoomSecrets, print: List<Byte>? = null, lengthMs: Long = 3_600_000, isTv: Boolean = false) =
        App(name, offsetMs, skew, code, print, lengthMs, isTv).also { apps += it }
}

/** Behaves as VLC was measured: it needs a moment for everything, and a TV needs longer and says its place roughly */
internal class SimulatedPlayer(private val world: World, private val pace: Double, val lengthMs: Long, private val isTv: Boolean) : SteeredPlayer {
    var position = 0.0
    var isPlaying = false
    var isLoading = false
    var isStuck = false
    var speed = 1f
    var seeks = 0
    var pauses = 0
    private var at = 0L
    private val lag get() = if (isTv) world.random.nextLong(300, 1200) else world.random.nextLong(20, 90)
    /** What a TV said last */
    private var said = 0L
    private var saidAt = 0L

    private fun move() {
        val passed = world.ms - at
        at = world.ms
        if (isPlaying && !isLoading && !isStuck) position = (position + passed * pace * speed).coerceAtMost(lengthMs.toDouble())
    }

    val real: Double get() {
        move()
        return position
    }

    fun load(takesMs: Long = 1_500) {
        move()
        isLoading = true
        isPlaying = false
        position = 0.0
        world.later(takesMs) {
            move()
            isLoading = false
        }
    }

    override fun look(): PlayerLook {
        move()
        if (isTv && world.ms - saidAt > 800) {
            said = position.toLong() + world.random.nextLong(-300, 300)
            saidAt = world.ms
        }
        val doing = when {
            isLoading && position == 0.0 && !isPlaying -> Doing.Loading
            isLoading || isStuck -> Doing.Buffering
            position >= lengthMs -> Doing.Finished
            isPlaying -> Doing.Playing
            else -> Doing.Paused
        }
        val shown = if (!isTv) position.toLong() + world.random.nextLong(-15, 15) else said + if (doing == Doing.Playing) world.ms - saidAt else 0
        return PlayerLook(doing, shown.coerceAtLeast(0), if (doing == Doing.Loading) 0 else lengthMs)
    }

    override val canChangeSpeed get() = !isTv
    override fun pause() {
        pauses++
        world.later(lag) {
            move()
            isPlaying = false
        }
    }

    override fun resume() = world.later(lag) {
        move()
        isPlaying = true
    }

    override fun seekTo(ms: Long) {
        seeks++
        move()
        isLoading = true
        position = ms.toDouble()
        said = ms
        saidAt = world.ms
        world.later(if (isTv) world.random.nextLong(1000, 3000) else world.random.nextLong(100, 900)) {
            move()
            isLoading = false
        }
    }

    override fun playAt(speed: Float) {
        move()
        this.speed = speed
    }
}
