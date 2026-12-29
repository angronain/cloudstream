package com.lagradost.cloudstream4.desktop.together

import com.lagradost.cloudstream4.together.Evening
import com.lagradost.cloudstream4.together.EveningBook
import com.lagradost.cloudstream4.together.EveningPick
import com.lagradost.cloudstream4.together.PlannedEvening
import com.lagradost.cloudstream4.together.RelayAddress
import com.lagradost.cloudstream4.together.RoomTitle
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EveningTest {
    private val hour = 60 * 60_000L
    private var now = 1_800_000_000_000
    private var kept: String? = null
    private fun book() = EveningBook({ kept }, { kept = it }, { now })
    private fun plan(inHours: Long, title: RoomTitle? = null) = PlannedEvening.plan(Evening(now + inHours * hour, title), RelayAddress("https://relay.example", "the-key"), "one")
    /** As a friend gets it */
    private fun invited(evening: PlannedEvening) = PlannedEvening(evening.invite, profile = "two")

    @Test
    fun `what is planned is there again, the next one first`() {
        val film = RoomTitle("A Film", 2020, movie = true)
        val later = plan(48, film)
        val sooner = invited(plan(5))
        book().run {
            assertTrue(add(later))
            assertTrue(add(sooner))
        }
        val read = book().evenings.value
        assertEquals(listOf(sooner, later), read)
        assertEquals(film, read[1].title)
        assertTrue(read[1].isOwn && !read[0].isOwn)
        // Only the address of the relay, its key is in the settings
        assertFalse("the-key" in kept!!)
        assertFalse(read.toString().contains(later.invite.code))
        kept = "not from this app"
        assertEquals(emptyList(), book().evenings.value)
    }

    @Test
    fun `a few at most, cancelled ones leave nothing behind, and a day after they are gone`() {
        val book = book()
        val all = List(EveningBook.MAX) { plan(it + 1L) }
        assertTrue(all.all(book::add))
        assertFalse(book.add(plan(3)))
        assertTrue(book.add(all[2]), "one that is there already")
        all.drop(1).forEach { book.cancel(it.invite.code) }
        assertEquals(1, book.evenings.value.size)
        now += 24 * hour
        assertEquals(1, book().evenings.value.size)
        now += 2 * hour
        assertEquals(0, book().evenings.value.size)
        book.tidy()
        assertNull(kept)
    }

    @Test
    fun `an invite with another time takes the place of the first one, but never of an own evening`() {
        val book = book()
        val first = invited(plan(5))
        book.add(first)
        val moved = first.copy(invite = first.invite.copy(evening = Evening(now + 7 * hour)))
        book.add(moved)
        assertEquals(listOf(moved), book.evenings.value)
        val own = plan(9)
        book.add(own)
        assertTrue(book.add(invited(own)))
        assertTrue(book.evenings.value.last().isOwn)
    }

    @Test
    fun `each evening is reminded of once, shortly before`() {
        val book = book()
        val evening = invited(plan(5))
        book.add(evening)
        assertEquals(0, book.takeDue().size)
        now += 5 * hour - 31 * 60_000
        assertEquals(0, book.takeDue().size)
        now += 2 * 60_000
        assertEquals(evening.invite, book.takeDue().single().invite)
        assertEquals(0, book.takeDue().size)
        assertEquals(0, book().takeDue().size)
        // The computer was off until long after
        book.add(invited(plan(1)))
        now += 4 * hour
        assertEquals(0, book.takeDue().size)
    }

    @Test
    fun `opening is counted before anything is sent, and only for one's own`() {
        val book = book()
        val own = plan(1)
        val other = invited(plan(2))
        book.add(own)
        book.add(other)
        assertEquals(1, book.open(own.invite.code)?.openings)
        assertEquals(2, assertNotNull(book().open(own.invite.code)).openings)
        assertNull(book.open(other.invite.code))
        assertNull(book.open("ABCDE12345"))
    }

    @Test
    fun `the time is chosen in steps, in the own time zone`() {
        val zone = TimeZone.getTimeZone("Europe/Paris")
        fun at(text: String) = LocalDateTime.parse(text).atZone(zone.toZoneId()).toInstant().toEpochMilli()
        fun text(at: Long) = LocalDateTime.ofInstant(Instant.ofEpochMilli(at), zone.toZoneId()).toString()
        assertEquals("2027-03-20T20:30", text(EveningPick.first(at("2027-03-20T14:12"), zone)))
        assertEquals("2027-03-21T20:30", text(EveningPick.first(at("2027-03-20T20:00"), zone)))
        val now = at("2027-03-27T12:00")
        // The clocks change in the night to the 28th
        assertEquals("2027-03-28T20:30", text(EveningPick.moved(at("2027-03-27T20:30"), days = 1, now = now, zone = zone)))
        assertEquals("2027-03-27T20:15", text(EveningPick.moved(at("2027-03-27T20:30"), minutes = -15, now = now, zone = zone)))
        assertEquals("2027-03-27T12:15", text(EveningPick.moved(at("2027-03-27T12:15"), minutes = -15, now = now, zone = zone)), "not into the past")
        assertEquals("2027-06-30T20:30", text(EveningPick.moved(at("2027-06-30T20:30"), days = 7, now = now, zone = zone)), "not a year ahead")
        // The friend in another place reads the same moment
        assertEquals("2027-03-27T15:30", LocalDateTime.ofInstant(Instant.ofEpochMilli(at("2027-03-27T20:30")), ZoneId.of("America/New_York")).toString())
    }

    @Test
    fun `a date that makes no sense is not taken`() {
        assertTrue(Evening(now + 90 * 24 * hour).isPossible(now))
        assertTrue(Evening(now - hour).isPossible(now))
        assertFalse(Evening(now + 400 * 24 * hour).isPossible(now))
        assertFalse(Evening(now - 25 * hour).isPossible(now))
    }
}
