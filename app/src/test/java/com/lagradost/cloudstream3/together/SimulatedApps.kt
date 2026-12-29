package com.lagradost.cloudstream3.together

import com.lagradost.cloudstream4.together.GuestRoom
import com.lagradost.cloudstream4.together.HostRoom
import com.lagradost.cloudstream4.together.Room
import com.lagradost.cloudstream4.together.RoomPeer
import com.lagradost.cloudstream4.together.RoomSecrets
import com.lagradost.cloudstream4.together.RoomTitle
import java.util.PriorityQueue

/** Apps and the network between them, all in one thread and in a time of their own, so minutes pass in a moment */
internal class World {
    var ms = 0L
        private set

    private class Event(val at: Long, val order: Long, val run: () -> Unit)

    private val events = PriorityQueue<Event>(compareBy({ it.at }, { it.order }))
    private var order = 0L
    private val apps = mutableListOf<App>()
    private val secrets = RoomSecrets("ABCDE12345")

    fun later(delay: Long, run: () -> Unit) {
        events += Event(ms + delay, order++, run)
    }

    fun run(forMs: Long) {
        val end = ms + forMs
        while (ms < end) {
            ms += 10
            while (events.isNotEmpty() && events.peek()!!.at <= ms) events.poll()!!.run()
            if (ms % 100 == 0L) apps.forEach { it.tick() }
        }
    }

    fun host(name: String = "Alex") = App(HostRoom(name, secrets) { ms }).also { apps += it }

    fun guest(host: App, name: String = "Sam"): App {
        val hostRoom = host.room as HostRoom
        val room = GuestRoom(name, secrets, hostRoom.print) { ms }
        lateinit var toGuest: RoomPeer
        lateinit var toHost: RoomPeer
        fun peer(deliver: (ByteArray) -> Unit) = object : RoomPeer {
            override val isDirect = true
            override fun close() = Unit
            override fun send(packet: ByteArray) = later(30) { deliver(packet) }
        }
        toHost = peer { hostRoom.received(toGuest, it) }
        toGuest = peer { room.received(toHost, it) }
        room.opened(toHost)
        return App(room).also { apps += it }
    }

    /** One app: its room, and a player with its tie when it has one open */
    inner class App(val room: Room) {
        val engine = SimulatedEngine(this@World)
        val screen = SimulatedScreen(engine)
        var tie: PlayerTie? = null
        /** Null while the title is still looked up for a profile with an age limit */
        var isAllowed = true

        fun open(playlist: List<RoomTitle>, index: Int = 0): PlayerTie {
            val tie = PlayerTie(room, engine, screen, { if (isAllowed) room.state?.title else null }, { ms })
            this.tie = tie
            screen.tie = tie
            screen.playlist = playlist
            screen.open(index)
            return tie
        }

        fun tick() {
            room.tick()
            tie?.tick()
        }

        /** What [com.lagradost.cloudstream3.ui.player.CS3IPlayer] does with the wish of a person */
        fun pause() {
            if (tie?.asked(play = false, seekMs = null) != true) engine.pause()
        }

        fun play() {
            if (tie?.asked(play = true, seekMs = null) != true) engine.play()
        }

        fun seek(ms: Long) {
            if (tie?.asked(play = null, seekMs = ms) != true) engine.seekTo(ms)
        }

        /** Home was pressed, as onStop does it */
        fun leaveScreen() {
            tie?.left()
            engine.pause()
        }
    }
}

internal class SimulatedScreen(private val engine: SimulatedEngine) : PlayerScreen {
    var tie: PlayerTie? = null
    val opened = mutableListOf<Int>()
    override var playlist = emptyList<RoomTitle>()
    override var index = 0
    override var resumeMs = 0L

    override fun open(index: Int) {
        opened += index
        this.index = index
        engine.release()
        engine.load(startMs = { tie?.startMs() ?: resumeMs }, plays = { tie?.waitsAtStart() != true })
    }

    override fun openNext() {
        if (index < playlist.lastIndex) open(index + 1)
    }
}

/** Does what ExoPlayer does, as far as a room can tell */
internal class SimulatedEngine(private val world: World) : PlayerEngine {
    override var load = 0
    override var stage = EngineStage.None
    override var wantsToPlay = false
    override var isSuppressed = false
    override var lengthMs = 0L
    override var canSeek = true
    /** Sound that goes to a receiver as it is stays at the normal speed */
    var ignoresSpeed = false
    var own = 1f
    var asked: Float? = null
    override val speed get() = if (ignoresSpeed) 1f else asked ?: own
    val seeks = mutableListOf<Long>()
    var pauses = 0
    private var position = 0.0
    private var at = 0L

    override val positionMs: Long
        get() {
            val passed = world.ms - at
            at = world.ms
            if (stage == EngineStage.Ready && wantsToPlay && !isSuppressed) position += passed * speed
            if (lengthMs > 0 && position >= lengthMs) {
                position = lengthMs.toDouble()
                stage = EngineStage.Ended
            }
            return position.toLong()
        }

    val isRunning get() = stage == EngineStage.Ready && wantsToPlay && !isSuppressed

    fun release() {
        stage = EngineStage.None
        lengthMs = 0
        wantsToPlay = false
    }

    /** The links are looked for first, as an extension does it */
    fun load(startMs: () -> Long, plays: () -> Boolean) = world.later(1_000) {
        positionMs
        position = startMs().toDouble()
        wantsToPlay = plays()
        load++
        lengthMs = 3_600_000
        buffer(500)
    }

    fun buffer(forMs: Long) {
        positionMs
        stage = EngineStage.Buffering
        world.later(forMs) {
            positionMs
            if (stage == EngineStage.Buffering) stage = EngineStage.Ready
        }
    }

    override fun play() {
        positionMs
        wantsToPlay = true
    }

    override fun pause() {
        positionMs
        pauses++
        wantsToPlay = false
    }

    override fun seekTo(ms: Long) {
        positionMs
        seeks += ms
        position = ms.toDouble()
        buffer(200)
    }

    override fun playAt(speed: Float?) {
        positionMs
        asked = speed
    }
}
