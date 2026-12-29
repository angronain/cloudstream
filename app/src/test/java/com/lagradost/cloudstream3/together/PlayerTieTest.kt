package com.lagradost.cloudstream3.together

import com.lagradost.cloudstream4.together.Doing
import com.lagradost.cloudstream4.together.NewsKind
import com.lagradost.cloudstream4.together.RoomTitle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class PlayerTieTest {
    private val world = World()
    private val film = RoomTitle("A Film", 2010, movie = true)
    private val other = RoomTitle("Another Film", 2015, movie = true)
    private val show = (1..3).map { RoomTitle("A Show", 2012, movie = false, season = 1, episode = it) }

    private fun World.App.news() = room.state!!.news.map { it.kind }
    private fun World.App.person(name: String) = room.state!!.people.first { it.name == name }
    private fun assertNear(expected: Long, actual: Long, by: Long = 300) = assertTrue("$actual is not $expected", abs(expected - actual) <= by)

    /** Two people in the middle of the same film */
    private fun together(titles: List<RoomTitle> = listOf(film)): Pair<World.App, World.App> {
        val host = world.host()
        val guest = world.guest(host)
        world.run(500)
        host.open(titles)
        world.run(500)
        guest.open(titles)
        world.run(10_000)
        assertTrue(host.engine.isRunning && guest.engine.isRunning)
        assertNear(host.engine.positionMs, guest.engine.positionMs)
        return host to guest
    }

    @Test
    fun `what a person does is done by all`() {
        val (host, guest) = together()
        guest.pause()
        assertFalse(guest.engine.wantsToPlay)
        world.run(1_000)
        assertFalse(host.engine.wantsToPlay)
        assertNear(guest.engine.positionMs, host.engine.positionMs)

        host.play()
        world.run(2_000)
        assertTrue(host.engine.isRunning && guest.engine.isRunning)

        guest.seek(1_200_000)
        world.run(3_000)
        assertTrue(host.engine.isRunning && guest.engine.isRunning)
        assertNear(host.engine.positionMs, guest.engine.positionMs)
        assertTrue(host.engine.positionMs > 1_200_000)
        assertEquals(listOf(NewsKind.Joined, NewsKind.Opened, NewsKind.Paused, NewsKind.Played, NewsKind.Sought), host.news())
    }

    @Test
    fun `what the room does is not taken for a person`() {
        val (host, guest) = together()
        val before = host.news().size
        // Catches up, waits, pauses and seeks, all by itself
        guest.engine.buffer(4_000)
        world.run(10_000)
        host.seek(600_000)
        world.run(10_000)
        host.pause()
        world.run(1_000)
        host.play()
        world.run(20_000)
        assertEquals(listOf(NewsKind.Sought, NewsKind.Paused, NewsKind.Played), host.news().drop(before))
        assertTrue(host.engine.isRunning && guest.engine.isRunning)
    }

    @Test
    fun `without a room, or with another title, the player does as always`() {
        val (host, guest) = together()
        guest.tie!!.release()
        guest.engine.own = 1.5f
        assertNull(guest.engine.asked)
        assertFalse(guest.tie!!.asked(play = false, seekMs = null))
        assertFalse(guest.tie!!.waitsAtStart())
        assertFalse(guest.tie!!.waitsAtEnd())
        assertNull(guest.tie!!.startMs())
        guest.pause()
        world.run(3_000)
        assertFalse(guest.engine.wantsToPlay)
        assertTrue(host.engine.isRunning)

        // A guest who looks at something else for a moment
        val elsewhere = world.guest(host, "Kim")
        world.run(500)
        elsewhere.open(listOf(other))
        world.run(3_000)
        assertFalse(elsewhere.tie!!.isFollowing)
        assertTrue(elsewhere.engine.isRunning)
        val news = host.news()
        elsewhere.pause()
        elsewhere.seek(5_000)
        world.run(1_000)
        assertEquals(listOf(5_000L), elsewhere.engine.seeks)
        assertEquals(news, host.news())
        assertEquals(film, host.room.state!!.title)
    }

    @Test
    fun `leaving the screen stops nobody else`() {
        val (host, guest) = together()
        val news = host.news()
        guest.leaveScreen()
        world.run(5_000)
        assertFalse(guest.engine.wantsToPlay)
        assertTrue(host.engine.isRunning)
        assertEquals(Doing.Away, host.person("Sam").doing)
        assertEquals(news, host.news())
        // Back again it catches up
        guest.tie!!.returned()
        world.run(5_000)
        assertTrue(guest.engine.isRunning)
        assertNear(host.engine.positionMs, guest.engine.positionMs)
    }

    @Test
    fun `the last one to leave the screen pauses the room`() {
        val (host, guest) = together()
        host.leaveScreen()
        world.run(2_000)
        assertTrue(host.room.state!!.isPlaying)
        val at = guest.engine.positionMs
        guest.leaveScreen()
        world.run(5_000)
        assertFalse(host.room.state!!.isPlaying)
        host.tie!!.returned()
        guest.tie!!.returned()
        world.run(3_000)
        assertFalse(host.engine.wantsToPlay)
        assertNear(at, host.engine.positionMs, 500)
    }

    @Test
    fun `play in the notification brings back who is not on the screen`() {
        val (host, guest) = together()
        guest.leaveScreen()
        world.run(3_000)
        guest.play()
        world.run(3_000)
        assertTrue(guest.engine.isRunning)
        assertNear(host.engine.positionMs, guest.engine.positionMs)
    }

    @Test
    fun `a headset that is pulled out is waited for and is nobody's pause`() {
        val (host, guest) = together()
        val news = host.news()
        // ExoPlayer has paused by then
        guest.engine.pause()
        guest.tie!!.held()
        world.run(3_000)
        assertEquals(news, host.news())
        assertFalse(guest.engine.wantsToPlay)
        assertFalse(host.engine.isRunning)
        assertTrue(host.person("Sam").isWaitedFor)
        // Only this person can go on
        guest.play()
        world.run(3_000)
        assertTrue(host.engine.isRunning && guest.engine.isRunning)
        assertEquals(news, host.news())
    }

    @Test
    fun `a call holds the video until it is over`() {
        val (host, guest) = together()
        guest.engine.isSuppressed = true
        world.run(3_000)
        assertFalse(host.engine.isRunning)
        guest.engine.isSuppressed = false
        world.run(3_000)
        assertTrue(host.engine.isRunning && guest.engine.isRunning)
    }

    @Test
    fun `a room for a video that stands does not start it`() {
        val host = world.host()
        // Watched before there was a room
        host.engine.load({ 90_000 }, { false })
        world.run(2_000)
        val tie = PlayerTie(host.room, host.engine, host.screen.apply { playlist = listOf(film) }, { host.room.state?.title }, { world.ms })
        host.tie = tie
        world.run(3_000)
        assertEquals(film, host.room.state!!.title)
        assertFalse(host.room.state!!.isPlaying)
        assertFalse(host.engine.wantsToPlay)
        assertEquals(90_000, host.engine.positionMs)

        host.play()
        world.run(1_000)
        assertTrue(host.engine.isRunning)
    }

    @Test
    fun `a room for a video that plays goes on from there`() {
        val host = world.host()
        host.engine.load({ 90_000 }, { true })
        world.run(5_000)
        host.tie = PlayerTie(host.room, host.engine, host.screen.apply { playlist = listOf(film) }, { host.room.state?.title }, { world.ms })
        world.run(3_000)
        assertTrue(host.engine.isRunning)
        assertNear(90_000 + 6_500, host.engine.positionMs, 1_000)
    }

    @Test
    fun `an episode opened by one is opened by all`() {
        val (host, guest) = together(show)
        guest.screen.open(2)
        world.run(10_000)
        assertEquals(show[2], host.room.state!!.title)
        assertEquals(2, host.screen.index)
        assertTrue(host.engine.isRunning && guest.engine.isRunning)
        assertNear(host.engine.positionMs, guest.engine.positionMs)
        assertEquals(1, host.news().count { it == NewsKind.Opened } - 1)
    }

    @Test
    fun `whoever comes later starts where the others are`() {
        val host = world.host()
        world.run(200)
        host.open(show, 1)
        world.run(60_000)
        val guest = world.guest(host)
        world.run(1_000)
        // Has the first episode open, which the others are past
        guest.open(show, 0)
        world.run(10_000)
        assertEquals(1, guest.screen.index)
        assertEquals(show[1], host.room.state!!.title)
        assertNear(host.engine.positionMs, guest.engine.positionMs)
    }

    @Test
    fun `nothing is opened before the profile may see it`() {
        val host = world.host()
        world.run(200)
        host.open(show, 1)
        world.run(2_000)
        val guest = world.guest(host)
        world.run(1_000)
        guest.isAllowed = false
        guest.open(show, 0)
        world.run(5_000)
        assertEquals(listOf(0), guest.screen.opened)
        assertEquals(show[1], host.room.state!!.title)
        guest.isAllowed = true
        world.run(200)
        assertEquals(listOf(0, 1), guest.screen.opened)
    }

    @Test
    fun `the next episode waits until all are at the end`() {
        val (host, guest) = together(show)
        // This version is longer
        guest.engine.lengthMs = 3_605_000
        host.seek(3_595_000)
        // The room goes by the host's place, and by itself the next one is opened as soon as the video ended
        var waited = false
        repeat(300) {
            world.run(100)
            for (app in listOf(host, guest)) if (app.engine.stage == EngineStage.Ended) {
                if (app.tie!!.waitsAtEnd()) waited = true else app.screen.openNext()
            }
        }
        assertTrue(waited)
        assertEquals(1, host.screen.index)
        assertEquals(1, guest.screen.index)
        assertEquals(show[1], host.room.state!!.title)
        assertEquals(listOf(0, 1), host.screen.opened)
    }

    @Test
    fun `everybody watches at the same speed and gets the own one back`() {
        val host = world.host()
        val guest = world.guest(host)
        guest.engine.own = 1.5f
        world.run(200)
        host.open(listOf(film))
        guest.open(listOf(film))
        world.run(10_000)
        assertNear(1_000, (guest.engine.speed * 1_000).toLong(), 60)
        guest.tie!!.release()
        assertEquals(1.5f, guest.engine.speed)
    }

    @Test
    fun `sound that knows only one speed is put right by a jump`() {
        val (host, guest) = together()
        guest.engine.ignoresSpeed = true
        // Falls behind by a little, which others make up for with their speed
        guest.engine.isSuppressed = true
        world.run(300)
        guest.engine.isSuppressed = false
        world.run(30_000)
        assertNear(host.engine.positionMs, guest.engine.positionMs, 400)
        assertTrue(guest.engine.isRunning)
    }

    @Test
    fun `a video without jumps is not for a room`() {
        val host = world.host()
        world.run(200)
        host.engine.canSeek = false
        host.open(listOf(film))
        world.run(3_000)
        assertFalse(host.tie!!.isFollowing)
        assertTrue(host.engine.stage == EngineStage.Ready)
    }
}
