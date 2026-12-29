package com.lagradost.cloudstream3.together

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import com.lagradost.cloudstream4.together.Evening
import com.lagradost.cloudstream4.together.PlannedEvening
import com.lagradost.cloudstream4.together.RoomTitle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EveningsTest {
    private val hour = 60 * 60_000L

    @Test
    fun `the reminder waits for the next evening that was not reminded of yet`() {
        val now = 1_800_000_000_000
        fun evening(at: Long, isReminded: Boolean = false) = PlannedEvening.plan(Evening(at), null, "0").copy(isReminded = isReminded)
        assertNull(Evenings.nextIn(emptyList(), now))
        assertEquals(4 * hour + hour / 2, Evenings.nextIn(listOf(evening(now + 30 * hour), evening(now + 5 * hour), evening(now + 2 * hour, isReminded = true)), now))
        // Planned for in a few minutes, and one that has begun
        assertEquals(0L, Evenings.nextIn(listOf(evening(now + 60_000)), now))
        assertNull(Evenings.nextIn(listOf(evening(now - hour)), now))
    }

    @Test
    fun `the room's title is found among the downloads`() {
        fun header(id: Int, name: String, type: TvType) = DownloadObjects.DownloadHeaderCached("Site", "https://site.example/$id", type, name, null, 0, id)
        fun episode(id: Int, parent: Int, episode: Int, season: Int?) = DownloadObjects.DownloadEpisodeCached(null, null, episode, season, parent, description = null, cacheTime = 0, id = id)
        val headers = listOf(header(1, "A Show", TvType.TvSeries), header(2, "A Film", TvType.Movie))
        val episodes = listOf(episode(11, 1, 4, 2), episode(12, 1, 5, 2), episode(2, 2, 0, null), episode(99, 98, 5, 2))
        fun found(title: RoomTitle) = TitleFinder.pickDownloads(title, headers, episodes).map { it.episode.id }
        assertEquals(listOf(12), found(RoomTitle("A Show", 2012, false, season = 2, episode = 5)))
        assertEquals(emptyList<Int>(), found(RoomTitle("A Show", 2012, false, season = 1, episode = 5)))
        assertEquals(listOf(2), found(RoomTitle("A Film", 2010, true)))
        assertEquals(emptyList<Int>(), found(RoomTitle("Another Film", 2010, true)))
    }

    @Test
    fun `only the address of the repository an extension is from is told`() {
        val urls = listOf("https://one.example/repo.json", "https://two.example/builds/repo.json")
        fun folderOf(url: String) = url.filter(Char::isLetterOrDigit)
        val path = "/data/files/Extensions/${folderOf(urls[1])}/Extension.123.cs3"
        assertEquals(urls[1], Sources.repositoryOf(path, urls, ::folderOf))
        assertNull(Sources.repositoryOf(path, urls.take(1), ::folderOf))
        assertNull(Sources.repositoryOf("/storage/Cloudstream3/plugins/Own.cs3", urls, ::folderOf))
    }
}
