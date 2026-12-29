package com.lagradost.cloudstream4.desktop.together

import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.downloads.DownloadItem
import com.lagradost.cloudstream4.desktop.downloads.DownloadStatus
import com.lagradost.cloudstream4.desktop.ui.displaysOf
import com.lagradost.cloudstream4.desktop.ui.noticeSize
import com.lagradost.cloudstream4.desktop.ui.placeOf
import com.lagradost.cloudstream4.desktop.ui.placeOn
import com.lagradost.cloudstream4.together.Evening
import com.lagradost.cloudstream4.together.PlannedEvening
import com.lagradost.cloudstream4.together.RoomTitle
import com.lagradost.cloudstream4.together.ShiftFinder
import androidx.compose.ui.unit.dp
import java.awt.Rectangle
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TogetherPartsTest {
    /** Lines every few seconds, in tenths of a second */
    private fun film(random: Random, lines: Int = 900) = ArrayList<Int>().apply {
        var at = 300
        repeat(lines) { add(at); at += 12 + random.nextInt(90) }
    }

    @Test
    fun `finds how much later a version is, also with the subtitles of another language`() {
        val random = Random(4)
        val theirs = film(random)
        // A logo of 7.4 seconds first, a third of the lines are split otherwise and none begins at the same moment
        val own = theirs.map { it + 74 + random.nextInt(-2, 3) + if (random.nextInt(3) == 0) random.nextInt(-40, 40) else 0 }.filter { random.nextInt(8) != 0 }.sorted()
        val found = assertNotNull(ShiftFinder.find(own, theirs))
        assertTrue(abs(found - 7_400) <= 200, "$found")
        assertEquals(0L, ShiftFinder.find(theirs, theirs))
    }

    @Test
    fun `says nothing about another film or another cut`() {
        repeat(20) { assertNull(ShiftFinder.find(film(Random(it)), film(Random(it + 100)))) }
        val theirs = film(Random(1))
        // A scene of a minute more in the middle, no single time is right
        assertNull(ShiftFinder.find(theirs.mapIndexed { i, at -> if (i > 450) at + 600 else at }, theirs))
        assertNull(ShiftFinder.find(theirs.take(10), theirs.take(10)))
        assertNull(ShiftFinder.find(emptyList(), theirs))
    }

    @Test
    fun `only the named screen has the window`() {
        val laptop = Rectangle(0, 0, 1512, 982)
        val projector = Rectangle(1512, -98, 1920, 1080)
        assertEquals(listOf(true, false), displaysOf(listOf(laptop, projector), Rectangle(100, 100, 1200, 800)).map { it.hasWindow })
        assertEquals(listOf(false, true), displaysOf(listOf(laptop, projector), Rectangle(1300, 100, 1200, 800)).map { it.hasWindow })
        assertEquals(1, displaysOf(listOf(laptop), Rectangle()).size)
    }

    @Test
    fun `a window fits on the screen it goes to`() {
        val small = Rectangle(-1280, 200, 1280, 720)
        val place = placeOn(small, 1600, 1000)
        assertTrue(small.contains(place), "$place")
        assertEquals(small.centerX, place.centerX, 1.0)
        assertEquals(Rectangle(1812, 142, 1320, 600), placeOn(Rectangle(1512, -98, 1920, 1080), 1320, 600))
    }

    @Test
    fun `notices are larger only on a screen that is watched from afar`() {
        assertEquals(14f, noticeSize(1080.dp, isLarge = false).value)
        assertTrue(noticeSize(1080.dp, isLarge = true).value > 28)
        assertEquals(60f, noticeSize(4320.dp, isLarge = true).value)
    }

    @Test
    fun `the room's episode is found in a playlist`() {
        val playlist = (1..5).map { RoomTitle("A Show", 2020, movie = false, season = 2, episode = it) }
        assertEquals(3, placeOf(RoomTitle("A Show", 2020, movie = false, season = 2, episode = 4), playlist))
        assertNull(placeOf(RoomTitle("A Show", 2020, movie = false, season = 3, episode = 4), playlist))
        assertNull(placeOf(RoomTitle("Another", 1990, movie = false, season = 2, episode = 4), playlist))
    }

    @Test
    fun `only what the room needs is said of a title`() {
        val title = roomTitleOf(MediaEntry(name = "A Film", url = "https://site.example/secret", apiName = "Site"), null)
        assertEquals("A Film", title.name)
        assertTrue("example" !in title.toString() && "Site" !in title.toString())
    }

    @Test
    fun `the room's title is found among the downloads, with the other episodes that are there`() {
        val file = File.createTempFile("episode", ".mp4").apply { deleteOnExit() }
        val show = MediaEntry(name = "A Show", url = "https://site.example/show", apiName = "Site")
        fun item(episode: Int, status: DownloadStatus = DownloadStatus.Completed, media: MediaEntry = show, path: String = file.path) =
            DownloadItem("$episode", media, "Episode $episode", 1, episode, path, status)
        val items = listOf(item(3), item(1), item(2, DownloadStatus.Downloading), item(4, path = "/gone"), item(9, media = show.copy(name = "Another Show", url = "https://site.example/other")))
        fun wanted(episode: Int) = RoomTitle("A Show", null, movie = false, season = 1, episode = episode)
        val found = assertNotNull(Together.downloaded(wanted(3), items))
        assertEquals(listOf(1, 3, 4), found.playlist.map { it.episode })
        assertEquals(1, found.index)
        for (episode in listOf(2, 4, 9)) assertNull(Together.downloaded(wanted(episode), items))
    }

    @Test
    fun `today's evening is on Home until it is long under way`() {
        val at = LocalDate.now().atTime(20, 30).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val evening = PlannedEvening.plan(Evening(at), null, "")
        val hour = 60 * 60_000L
        assertEquals(evening, Evenings.today(listOf(evening), at - 8 * hour))
        assertEquals(evening, Evenings.today(listOf(evening), at + 3 * hour))
        assertNull(Evenings.today(listOf(evening), at + 5 * hour))
        assertNull(Evenings.today(listOf(evening), at - 24 * hour))
        val words = Evenings.message(evening).substringBefore("\n")
        assertTrue("(" in words && "20" in words || "8:30" in words, words)
    }
}
