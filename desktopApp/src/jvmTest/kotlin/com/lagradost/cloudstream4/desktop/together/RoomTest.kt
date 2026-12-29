package com.lagradost.cloudstream4.desktop.together

import androidx.compose.ui.text.AnnotatedString
import com.lagradost.cloudstream4.desktop.subtitles.SaidLine
import com.lagradost.cloudstream4.desktop.ui.LineReview
import com.lagradost.cloudstream4.desktop.ui.ReviewedVideo
import com.lagradost.cloudstream4.together.Doing
import com.lagradost.cloudstream4.together.Ending
import com.lagradost.cloudstream4.together.GuestRoom
import com.lagradost.cloudstream4.together.HostRoom
import com.lagradost.cloudstream4.together.MoveKind
import com.lagradost.cloudstream4.together.NewsKind
import com.lagradost.cloudstream4.together.PersonState
import com.lagradost.cloudstream4.together.RoomCode
import com.lagradost.cloudstream4.together.RoomPeer
import com.lagradost.cloudstream4.together.RoomSecrets
import com.lagradost.cloudstream4.together.RoomTitle
import com.lagradost.cloudstream4.together.TitleSource
import com.lagradost.cloudstream4.together.ToldSource
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RoomTest {
    private val film = RoomTitle("A Film", 2020, movie = true)
    private val secrets = RoomSecrets("ABCDE12345")

    /** Clocks that are minutes apart, one of them running a little fast */
    private class Party(val world: World, val host: World.App, val guests: List<World.App>, val ways: List<World.Way>) {
        val all = listOf(host) + guests
        val hostRoom = host.room as HostRoom
        fun spread() = all.map { it.player.real - it.room.shiftMs }.let { it.max() - it.min() }
        fun arePlaying() = all.all { it.player.isPlaying && !it.player.isLoading }
        /** The most they were apart while time passes */
        fun worst(ms: Long): Double {
            var worst = 0.0
            world.run(ms) { worst = maxOf(worst, spread()) }
            return worst
        }
    }

    private fun party(guests: Int = 2, delay: LongRange = 20L..80L, lost: Double = 0.0, seed: Int = 1, tvs: Set<Int> = emptySet(), hostIsTv: Boolean = false): Party {
        val world = World(seed)
        val host = world.app("Alex", offsetMs = 5_000_000, code = secrets, isTv = hostIsTv)
        val room = host.room as HostRoom
        val ways = List(guests) { World.Way(delay, lost) }
        val others = List(guests) { i ->
            world.app("Guest $i", offsetMs = -(i + 1) * 420_000L, skew = if (i == 0) 0.00005 else -0.00003, code = secrets, print = room.print, isTv = i in tvs)
                .also { world.connect(room, it.room as GuestRoom, ways[i]) }
        }
        host.open(film)
        host.room.move(MoveKind.Open, title = film)
        world.run(2_000)
        others.forEach { it.open(film) }
        world.run(8_000)
        return Party(world, host, others, ways)
    }

    @Test
    fun `a room for a video that stands does not start it`() {
        val world = World(1)
        val host = world.app("Alex", offsetMs = 0, code = secrets)
        // As the player does it, one right after the other
        host.room.move(MoveKind.Open, 90_000, film)
        host.room.move(MoveKind.Pause, 90_000)
        world.run(3_000) {
            assertEquals(false, host.room.state?.isPlaying)
            assertTrue(host.room.goal()?.isRunning != true)
        }
        assertEquals(90_000, host.room.goal()?.positionMs)
    }

    @Test
    fun `everybody plays the same moment`() {
        val party = party()
        assertTrue(party.arePlaying())
        assertTrue(party.spread() < 500)
        party.world.run(10_000)
        val worst = party.worst(600_000)
        println("in ten minutes at most ${worst.toInt()} ms apart")
        assertTrue(worst < 100, "$worst")
        assertTrue(party.all.all { it.player.seeks <= 1 })
    }

    @Test
    fun `a pause, a jump and going on happen for all`() {
        val party = party()
        party.guests[1].pause()
        party.world.run(700)
        assertTrue(party.all.none { it.player.isPlaying })
        assertTrue(party.spread() < 1_000)
        assertEquals("Guest 1" to NewsKind.Paused, party.host.room.state!!.news.last().let { it.name to it.kind })
        party.guests[0].play()
        party.world.run(8_000)
        assertTrue(party.arePlaying())
        assertTrue(party.worst(5_000) < 120)

        party.guests[0].seek(1_800_000)
        party.world.run(6_000)
        assertTrue(party.arePlaying())
        assertTrue(party.all.all { it.player.real > 1_800_000 })
        assertTrue(party.worst(5_000) < 150)
    }

    @Test
    fun `showing the last line again pauses for all and goes on for all`() {
        val party = party()
        party.world.run(30_000)
        val guest = party.guests[0]
        // What the engine does with it while someone is in a room
        val review = LineReview(object : ReviewedVideo {
            override val timeMs get() = guest.player.real.toLong()
            override val isPlaying get() = guest.player.isPlaying
            override fun setPaused(paused: Boolean) = check(value = guest.steering.asked(!paused, null))
            override fun seekTo(ms: Long) = check(value = guest.steering.asked(null, ms))
        })
        fun line(ms: Long) = SaidLine(ms, ms + 1_000, AnnotatedString("$ms"), null)
        review.open()
        review.show(listOf(line(5_000), line(20_000)))
        party.world.run(1_000)
        assertTrue(party.all.none { it.player.isPlaying })
        val paused = guest.player.real
        review.close()
        party.world.run(8_000)
        assertTrue(party.arePlaying() && party.all.all { it.player.real > paused })
        assertTrue(party.worst(3_000) < 150)

        review.open()
        review.show(listOf(line(5_000), line(20_000)))
        party.world.run(1_000)
        review.playFromHere()
        party.world.run(8_000)
        assertTrue(party.arePlaying())
        assertTrue(party.all.all { it.player.real in 19_850.0..29_000.0 }, "${party.all.map { it.player.real }}")
        // Up to 170 ms apart right after the jump, they catch up by playing a little faster or slower
        party.world.run(5_000)
        assertTrue(party.worst(5_000) < 100)
    }

    @Test
    fun `half of all messages can get lost`() {
        val party = party(delay = 50L..900L, lost = 0.5, seed = 3)
        party.world.run(20_000)
        party.guests[0].seek(1_000_000)
        party.world.run(30_000)
        assertTrue(party.arePlaying())
        assertTrue(party.all.all { it.player.real > 1_000_000 })
        party.guests[1].pause()
        party.world.run(10_000)
        assertTrue(party.all.none { it.player.isPlaying })
        party.host.play()
        party.world.run(30_000)
        assertTrue(party.arePlaying())
        val worst = party.worst(60_000)
        println("with half of it lost and up to 900 ms on the way at most ${worst.toInt()} ms apart")
        assertTrue(worst < 600, "$worst")
    }

    @Test
    fun `all wait for someone who has to load, or go on without them`() {
        val party = party()
        val slow = party.guests[0]
        slow.player.real
        slow.player.isStuck = true
        party.world.run(3_000)
        assertTrue(party.host.room.state!!.people.first { it.name == "Guest 0" }.isWaitedFor)
        assertFalse(party.host.player.isPlaying)
        slow.player.real
        slow.player.isStuck = false
        party.world.run(4_000)
        assertTrue(party.arePlaying())
        assertTrue(party.worst(3_000) < 200)
        assertEquals(0, party.host.player.seeks)

        slow.player.isStuck = true
        party.world.run(3_000)
        party.host.room.move(MoveKind.GoOn)
        party.world.run(10_000)
        assertTrue(party.host.player.isPlaying && party.guests[1].player.isPlaying)
        slow.player.real
        slow.player.isStuck = false
        party.world.run(8_000)
        assertTrue(party.worst(3_000) < 200, "comes after by itself")
    }

    @Test
    fun `nobody waits for someone whose connection broke, and they come back`() {
        val party = party()
        party.ways[0].isBroken = true
        party.world.run(30_000)
        assertTrue(party.host.player.isPlaying)
        assertNull(party.guests[0].room.goal(), "it plays as it likes")
        assertFalse(party.guests[0].steering.asked(play = false, seekMs = null))
        party.host.seek(2_000_000)
        party.world.run(20_000)
        party.ways[0].isBroken = false
        party.world.run(15_000)
        assertTrue(party.guests[0].player.real > 2_000_000)
        assertTrue(party.worst(3_000) < 200)
    }

    @Test
    fun `someone whose phone slept for minutes comes back as well`() {
        val party = party(guests = 1)
        party.world.run(120_000)
        party.ways[0].isBroken = true
        party.world.run(150_000)
        assertEquals(1, party.host.room.state!!.people.size)
        party.ways[0].isBroken = false
        party.world.run(20_000)
        assertEquals(2, party.host.room.state!!.people.size)
        assertTrue(party.guests[0].room.isConnected)
        assertTrue(party.worst(3_000) < 200)
    }

    @Test
    fun `another beginning is made up for`() {
        val party = party(guests = 1)
        party.guests[0].room.shiftMs = 12_000
        party.world.run(10_000)
        assertTrue(abs(party.guests[0].player.real - party.host.player.real - 12_000) < 150)
        party.guests[0].seek(1_012_000)
        party.world.run(8_000)
        assertTrue(abs(party.guests[0].player.real - party.host.player.real - 12_000) < 150)
        assertTrue(party.host.player.real in 1_000_000.0..1_012_000.0)
    }

    @Test
    fun `a TV is only moved by jumps, and its own remote counts`() {
        val party = party(guests = 2, tvs = setOf(1), seed = 5)
        val tv = party.guests[1]
        party.world.run(20_000)
        val seeks = tv.player.seeks
        val worst = party.worst(600_000)
        println("a TV and two computers at most ${worst.toInt()} ms apart, ${tv.player.seeks - seeks} jumps in ten minutes")
        assertTrue(worst < 2_500, "$worst")
        assertTrue(tv.player.seeks - seeks <= 2)
        assertEquals(1f, tv.player.speed)
        // Somebody presses pause on the TV's remote
        tv.player.real
        tv.player.isPlaying = false
        party.world.run(4_000)
        assertFalse(party.host.player.isPlaying)
        assertEquals(NewsKind.Paused, party.host.room.state!!.news.last().kind)
        party.world.run(8_000)
        tv.player.real
        tv.player.isPlaying = true
        party.world.run(10_000)
        assertTrue(party.arePlaying())
    }

    @Test
    fun `the host can cast as well`() {
        val party = party(guests = 1, hostIsTv = true, seed = 2)
        party.world.run(20_000)
        assertTrue(party.arePlaying())
        assertTrue(party.worst(120_000) < 2_500)
    }

    @Test
    fun `who is removed is out, and the old code with them`() {
        val party = party()
        val next = RoomSecrets(RoomCode.create())
        party.hostRoom.remove(1, next)
        party.world.run(2_000)
        assertEquals(Ending.Removed, party.guests[0].room.ending)
        assertNull(party.guests[0].room.goal())
        assertEquals(next.code, (party.guests[1].room as GuestRoom).nextCode)
        assertTrue(party.guests[1].room.isConnected)
        // Once more, as somebody new, with the old code
        val again = party.world.app("Somebody", code = secrets, print = party.hostRoom.print)
        party.world.connect(party.hostRoom, again.room as GuestRoom)
        party.world.run(5_000)
        assertFalse((again.room as GuestRoom).hasJoined)
        val invited = party.world.app("Friend", code = next, print = party.hostRoom.print)
        party.world.connect(party.hostRoom, invited.room as GuestRoom)
        party.world.run(3_000)
        assertTrue((invited.room as GuestRoom).hasJoined)
    }

    @Test
    fun `closing the room ends it for all`() {
        val party = party()
        party.hostRoom.leave()
        party.world.run(1_000)
        assertTrue(party.guests.all { it.room.ending == Ending.Closed })
        assertTrue(party.guests.all { it.player.isPlaying }, "their film goes on")
    }

    @Test
    fun `leaving is said at once and a full room says so`() {
        val party = party(guests = 7)
        val late = party.world.app("Late", code = secrets, print = party.hostRoom.print)
        party.world.connect(party.hostRoom, late.room as GuestRoom)
        party.world.run(3_000)
        assertEquals(Ending.Full, late.room.ending)
        party.guests[3].room.leave()
        party.world.run(500)
        assertTrue(party.host.room.state!!.people.none { it.name == "Guest 3" })
    }

    @Test
    fun `nothing works without the code, twice or changed`() {
        val world = World()
        val host = HostRoom("Alex", secrets) { world.ms }
        val guest = GuestRoom("Sam", secrets, host.print) { world.ms }
        val toHost = mutableListOf<ByteArray>()
        val toGuest = mutableListOf<ByteArray>()
        fun peer(into: MutableList<ByteArray>) = object : RoomPeer {
            override val isDirect = false
            override fun send(packet: ByteArray) { into += packet }
            override fun close() = Unit
        }
        val hostSide = peer(toGuest)
        val guestSide = peer(toHost)
        fun exchange() {
            repeat(3) {
                toHost.toList().also { toHost.clear() }.forEach { host.received(hostSide, it) }
                toGuest.toList().also { toGuest.clear() }.forEach { guest.received(guestSide, it) }
            }
        }
        guest.opened(guestSide)
        exchange()
        assertTrue(guest.hasJoined)
        host.choose(film)

        guest.move(MoveKind.Open, title = film)
        val sent = toHost.last()
        for (at in listOf(0, 1, 5, 70, 75, sent.size - 1)) {
            val changed = sent.copyOf().also { it[at] = (it[at].toInt() xor 1).toByte() }
            host.received(hostSide, changed)
        }
        assertNull(host.state!!.news.lastOrNull { it.kind == NewsKind.Opened || it.kind == NewsKind.Paused })
        guest.move(MoveKind.Play)
        exchange()
        assertTrue(host.state!!.isPlaying)
        host.move(MoveKind.Pause)
        assertTrue(host.received(hostSide, sent), "it is known, but does nothing")
        assertFalse(host.state!!.isPlaying)
        // What is recorded of one is worth nothing to another
        assertFalse(host.received(hostSide, ByteArray(500) { it.toByte() }))
        assertFalse(host.received(hostSide, ByteArray(0)))

        val stranger = GuestRoom("Sam", RoomSecrets("ABCDE12346"), null) { world.ms }
        stranger.opened(guestSide)
        toGuest.clear()
        exchange()
        assertFalse(stranger.hasJoined)
        assertEquals(1, host.state!!.people.count { it.name == "Sam" })
        // Another host with the same code is not the one of the link
        val fake = HostRoom("Alex", secrets) { world.ms }
        val careful = GuestRoom("Kim", secrets, host.print) { world.ms }
        toHost.clear()
        careful.opened(guestSide)
        toGuest.clear()
        toHost.toList().forEach { fake.received(hostSide, it) }
        assertFalse(careful.received(guestSide, toGuest.last()))
        assertNotNull(host.state)
    }

    @Test
    fun `where the title is from is only told to those who ask, and only for this title`() {
        val party = party()
        val (sam, kim) = party.guests
        val source = assertNotNull(TitleSource.of("An Extension", "https://repo.example/repo.json"))
        assertEquals(emptyList(), sam.room.state!!.asking)
        sam.room.asksSource = true
        party.world.run(1_000)
        val id = sam.room.state!!.ownId
        assertTrue(party.all.all { it.room.state!!.asking == listOf(id) })
        party.host.room.toldSource = source
        party.world.run(1_000)
        assertEquals(listOf(ToldSource(PersonState.HOST_ID, source)), sam.room.state!!.sources)
        assertEquals(emptyList(), kim.room.state!!.sources, "Kim did not ask")
        kim.room.toldSource = source
        party.world.run(1_000)
        assertEquals(2, sam.room.state!!.sources.size)
        kim.room.move(MoveKind.Open, title = film.copy(name = "Another Film"))
        party.world.run(2_000)
        assertTrue(party.all.all { it.room.state!!.asking!!.isEmpty() && it.room.state!!.sources.isEmpty() && it.room.toldSource == null && !it.room.asksSource })
    }

    @Test
    fun `the end is only the end for all`() {
        val party = party(guests = 1)
        party.host.seek(3_590_000)
        party.world.run(20_000)
        assertTrue(party.all.all { it.player.look().doing == Doing.Finished })
        assertTrue(party.host.room.state!!.allFinished)
        val next = RoomTitle("A Show", 2021, movie = false, season = 1, episode = 2)
        party.host.open(next)
        party.host.room.move(MoveKind.Open, title = next)
        party.world.run(2_000)
        assertEquals(2, party.guests[0].room.state!!.title!!.episode)
        party.guests[0].open(next)
        party.world.run(8_000)
        assertTrue(party.arePlaying())
        assertTrue(party.worst(3_000) < 200)
    }
}
