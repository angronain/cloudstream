package com.lagradost.cloudstream3.together

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.desktopsync.LimitedTitle
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream4.together.Doing
import com.lagradost.cloudstream4.together.PersonState
import com.lagradost.cloudstream4.together.RoomTitle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RoomTitlesTest {
    @Test
    fun `a file says what it is by its name`() {
        assertEquals(RoomTitle("A Film", 2010, true), roomTitleOfFile("A.Film.2010.1080p.BluRay.x264.mkv"))
        assertEquals(RoomTitle("A Film", 2010, true), roomTitleOfFile("A Film (2010).mp4"))
        assertEquals(RoomTitle("A Show", null, false, season = 2, episode = 5), roomTitleOfFile("A.Show.S02E05.720p.mkv"))
        assertEquals(RoomTitle("A Show", 2012, false, season = 1, episode = 10), roomTitleOfFile("A Show (2012) s1e10 - Something.mkv"))
        // A film that is called like a year, and one with a number
        assertEquals(RoomTitle("2012", 2009, true), roomTitleOfFile("2012.2009.mkv"))
        assertEquals(RoomTitle("Some video"), roomTitleOfFile("Some_video.mp4"))
        assertEquals(RoomTitle("A Film"), RoomTitle(roomTitleOfFile("A Film 1080p.mkv").name.removeSuffix(" 1080p")))
    }

    @Test
    fun `only what is told apart by its year or id is sure`() {
        val title = RoomTitle("A Film", 2010, true, tmdbId = 5, imdbId = "tt1234567")
        assertEquals(true, TitleFinder.matches(title, RoomTitle("a film!", 2010)))
        assertEquals(true, TitleFinder.matches(title, RoomTitle("Ein Film", imdbId = "tt1234567")))
        assertEquals(false, TitleFinder.matches(title, RoomTitle("A Film")))
        assertNull(TitleFinder.matches(title, RoomTitle("A Film", 1994)))
        assertNull(TitleFinder.matches(title, RoomTitle("A Film", 2010, false)))
        assertNull(TitleFinder.matches(title, RoomTitle("A Film 2", 2010)))
    }

    @Test
    fun `sure ones are listed first and nothing twice`() {
        fun card(name: String, url: String) = DataStoreHelper.ResumeWatchingResult(name, url, "Site", TvType.Movie, null, null, 1, 1, null, null, false)
        val years = mapOf("1" to null, "2" to 2010, "3" to 1990)
        val found = TitleFinder.pick(
            RoomTitle("A Film", 2010, true), listOf(card("A Film", "1"), card("A Film", "2"), card("A Film", "2"), card("A Film", "3"), card("Something", "4")), true,
        ) { LimitedTitle(it.name, years[it.url], true) }
        assertEquals(listOf("2" to true, "1" to false), found.map { it.card.url to it.isSure })
    }

    @Test
    fun `only a host whom somebody may still look for listens to broadcasts`() {
        fun person(id: Int, isSilent: Boolean = false) = PersonState(id, "P$id", Doing.Playing, isSilent = isSilent)
        fun view(isHost: Boolean, vararg people: PersonState) = RoomView(isHost, true, true, 0, null, people.toList(), true, true, null, false)
        assertTrue(hearsBroadcasts(view(true, person(0)), false))
        assertFalse(hearsBroadcasts(view(true, person(0), person(1)), false))
        assertTrue(hearsBroadcasts(view(true, person(0), person(1)), true))
        assertTrue(hearsBroadcasts(view(true, person(0), person(1, isSilent = true)), false))
        assertFalse(hearsBroadcasts(view(false, person(0)), true))
        assertFalse(hearsBroadcasts(null, true))
    }
}
