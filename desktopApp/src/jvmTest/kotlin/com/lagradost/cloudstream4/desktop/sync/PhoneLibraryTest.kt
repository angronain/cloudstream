package com.lagradost.cloudstream4.desktop.sync

import com.lagradost.cloudstream4.desktop.sync.FakePhoneStore.Companion.dataOf
import com.lagradost.cloudstream4.desktop.sync.FakePhoneStore.Companion.idOf
import com.lagradost.cloudstream4.desktop.sync.FakePhoneStore.Companion.show
import com.lagradost.cloudstream4.sync.PhoneEpisode
import com.lagradost.cloudstream4.sync.PhoneLibrary
import com.lagradost.cloudstream4.sync.PhonePosition
import com.lagradost.cloudstream4.sync.PhoneTitle
import com.lagradost.cloudstream4.sync.SyncEntry
import com.lagradost.cloudstream4.sync.SyncList
import com.lagradost.cloudstream4.sync.SyncMerge
import com.lagradost.cloudstream4.sync.SyncPlace
import com.lagradost.cloudstream4.sync.SyncPosition
import com.lagradost.cloudstream4.sync.SyncRecord
import com.lagradost.cloudstream4.sync.SyncTitle
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What of the desktop app's library can be found on the phone, and that the rest is left alone */
class PhoneLibraryTest {
    private val store = FakePhoneStore()
    private val library = PhoneLibrary(store)
    private val url = "https://test/show"

    private fun title(type: String? = "TvSeries", url: String = this.url, api: String = "Test") = SyncTitle(url, api, "Title", type)

    private fun place(season: Int?, episode: Int?, time: Long, data: String = "?", movie: Boolean = false, type: String? = "TvSeries", percent: Int = 50) = SyncRecord(
        SyncRecord.HISTORY + url, time, title(type),
        place = SyncPlace(movie, SyncRecord.dataHash(data), null, season, episode, null, percent * 10_000L, 1_000_000),
    )

    private fun position(data: String, time: Long, season: Int? = null, episode: Int? = null, url: String? = this.url) =
        SyncRecord(SyncRecord.POSITION + SyncRecord.dataHash(data), time, position = SyncPosition(500_000, 1_000_000, url = url, season = season, episode = episode))

    private fun take(vararg records: SyncRecord) {
        library.take(records.toList())
        library.apply()
    }

    @Test
    fun episodesAreFoundByTheirData() {
        // The numbers say something else, the data is what the extension plays
        take(place(4, 9, 10, dataOf(url, 1, 2)))
        val page = show(url, 1 to 1, 1 to 2)
        library.titleLoaded(page)
        assertEquals(page.episodes[1].id, store.resumes[page.id]?.episodeId)
    }

    @Test
    fun anEpisodeCanBeMarkedAsNotWatched() {
        val page = show(url, 1 to 1, 1 to 2)
        library.titleLoaded(page)
        val key = SyncRecord.POSITION + SyncRecord.dataHash(dataOf(url, 1, 1))
        take(SyncRecord(key, 10, position = SyncPosition(1_000_000, 1_000_000, true, url = url)))
        take(SyncRecord(key, 20, position = SyncPosition(0, 0, false, url = url)))
        assertEquals(PhonePosition(0, 0, false, 20), store.positions[page.episodes[0].id])
        // But an episode nobody watched does not become one
        take(SyncRecord(SyncRecord.POSITION + SyncRecord.dataHash(dataOf(url, 1, 2)), 20, position = SyncPosition(0, 0, false, url = url)))
        assertNull(store.positions[page.episodes[1].id])
    }

    @Test
    fun orByTheirNumbersIfOnlyOneHasThem() {
        take(place(1, 2, 10, "changed since"), position("changed since", 10, 1, 2))
        val page = show(url, 1 to 1, 1 to 2)
        library.titleLoaded(page)
        assertEquals(page.episodes[1].id, store.resumes[page.id]?.episodeId)
        assertEquals(setOf(page.episodes[1].id), store.positions.keys)
    }

    @Test
    fun aDubIsNotGuessed() {
        val id = idOf(url)
        val page = PhoneTitle(id, listOf(url), false, listOf(
            PhoneEpisode(id + 1, "sub1", null, 1, dub = 0), PhoneEpisode(id + 2, "sub2", null, 2, dub = 0),
            PhoneEpisode(id + 1_000_001, "dub1", null, 1, dub = 1), PhoneEpisode(id + 1_000_002, "dub2", null, 2, dub = 1),
        ))
        take(place(null, 1, 10, "neither"), position("neither", 10, null, 1))
        library.titleLoaded(page)
        assertNull(store.resumes[id])
        assertTrue(store.positions.isEmpty())
        // Named by its data, and the next one is of the same dub
        take(place(null, 1, 20, "dub1", percent = 95))
        assertEquals(id + 1_000_002, store.resumes[id]?.episodeId)
    }

    @Test
    fun whatIsNotThereIsSkipped() {
        take(place(3, 1, 10, "season three"))
        val page = show(url, 1 to 1, 1 to 2)
        library.titleLoaded(page)
        assertTrue(store.resumes.isEmpty())
        // A movie here, a show there
        take(place(null, null, 20, "movie", movie = true))
        assertTrue(store.resumes.isEmpty())
        // No extension for it
        library.take(listOf(SyncRecord(SyncRecord.BOOKMARK + "https://other/x", 10, title(url = "https://other/x", api = "Other"), list = SyncList.Watching)))
        library.apply()
        assertTrue(store.bookmarks.isEmpty())
        // It is not lost, it is written once the extension is there
        store.installed += "Other"
        library.apply()
        assertEquals(SyncList.Watching, store.bookmarks.values.single().list)
    }

    @Test
    fun liveHasNoPlace() {
        take(place(null, null, 10, "live", movie = true, type = "Live"))
        assertTrue(store.resumes.isEmpty())
        store.resumes[5] = com.lagradost.cloudstream4.sync.PhoneResume(5, title("Live"), 5, null, null, 10)
        library.collect()
        assertNull(library.records().values.firstOrNull { it.place?.season == null && it.place?.movie == false })
    }

    @Test
    fun aTitleMovesToItsRealNumber() {
        take(SyncRecord(SyncRecord.BOOKMARK + url, 10, title(), list = SyncList.Watching))
        assertEquals(setOf(idOf(url)), store.bookmarks.keys)
        // Some extensions give a page another address than the one it was asked for
        library.titleLoaded(PhoneTitle(77, listOf(url, "https://test/other"), false, emptyList()))
        assertEquals(setOf(77), store.bookmarks.keys)
        library.collect()
        assertEquals(listOf(SyncRecord.BOOKMARK + url), library.records().values.map { it.key })
    }

    @Test
    fun positionsWithoutATitleNeedTheirData() {
        val page = show(url, 1 to 1)
        val data = page.episodes[0].data
        take(position(data, 10, url = null))
        assertTrue(store.positions.isEmpty())
        library.titleLoaded(page)
        assertEquals(500_000, store.positions.getValue(page.episodes[0].id).positionMs)
    }

    @Test
    fun lateTwiceAndOutOfOrder() {
        val page = show(url, 1 to 1, 1 to 2, 1 to 3)
        library.titleLoaded(page)
        val old = listOf(place(1, 1, 10, dataOf(url, 1, 1)), SyncRecord(SyncRecord.BOOKMARK + url, 10, title(), list = SyncList.Watching))
        val new = listOf(place(1, 3, 30, dataOf(url, 1, 3)), SyncRecord(SyncRecord.BOOKMARK + url, 30))
        // The first place of a title also needs its page
        fun check() {
            library.titleLoaded(page)
            assertEquals(3, store.resumes[page.id]?.episode)
            assertTrue(store.bookmarks.isEmpty())
        }
        take(*new.toTypedArray())
        check()
        take(*old.toTypedArray())
        check()
        take(*(old + new + old).toTypedArray())
        check()
    }

    @Test
    fun whatTheUserDidSinceStays() {
        val page = show(url, 1 to 1, 1 to 2)
        library.titleLoaded(page)
        store.positions[page.episodes[0].id] = PhonePosition(900_000, 1_000_000, false, 50)
        store.bookmarks[page.id] = com.lagradost.cloudstream4.sync.PhoneBookmark(page.id, title(), SyncList.Completed, 50)
        take(
            position(page.episodes[0].data, 40, 1, 1),
            SyncRecord(SyncRecord.BOOKMARK + url, 40, title(), list = SyncList.Watching),
        )
        library.titleLoaded(page)
        assertEquals(900_000, store.positions.getValue(page.episodes[0].id).positionMs)
        assertEquals(SyncList.Completed, store.bookmarks[page.id]?.list)
    }

    @Test
    fun theStateIsKept() {
        library.titleLoaded(show(url, 1 to 1))
        take(place(1, 1, 10, dataOf(url, 1, 1)))
        library.titleLoaded(show(url, 1 to 1))
        val read = PhoneLibrary.State.read(library.state().text())
        assertEquals(library.state(), read)
        assertTrue(read.titles.getValue(url).episodes.isNotEmpty())
        assertEquals(PhoneLibrary.State(), PhoneLibrary.State.read("{\"records\":[{\"key\":3"))
        // From a later version
        assertNotNull(PhoneLibrary.State.read(library.state().text().replaceFirst("{", "{\"new\":[1],")).records.singleOrNull())
    }

    @Test
    fun winners() {
        fun entry(time: Long, value: String = "v$time", removed: Boolean = false) = SyncEntry("k", time, value, removed)
        assertEquals(SyncMerge.Winner.Mine, SyncMerge.winner(entry(2), entry(1), 0))
        assertEquals(SyncMerge.Winner.Theirs, SyncMerge.winner(entry(1), entry(2), 0))
        assertEquals(SyncMerge.Winner.Same, SyncMerge.winner(entry(1, "same"), entry(2, "same"), 0))
        assertEquals(SyncMerge.Winner.Theirs, SyncMerge.winner(entry(1), entry(2, removed = true), 0))
        // From before pairing
        assertEquals(SyncMerge.Winner.Mine, SyncMerge.winner(entry(1), entry(2, removed = true), 2))
        assertEquals(SyncMerge.Winner.Same, SyncMerge.winner(null, entry(2, removed = true), 2))
        // The same moment, both sides agree
        assertEquals(SyncMerge.Winner.Mine, SyncMerge.winner(entry(1, "b"), entry(1, "a"), 0))
        assertEquals(SyncMerge.Winner.Theirs, SyncMerge.winner(entry(1, "a"), entry(1, "b"), 0))
    }

    @Test
    fun secrets() {
        listOf(
            "https://me:pw@host/x", "https://host/x?token=1", "https://host/x?a=1&api_key=2", """{"url":"x","headers":{"Cookie":"a"}}""",
            """{"password":"x"}""", """{\"accessToken\":\"x\"}""", "http://host:80/movie/user/pw/1.mkv", "Authorization: Bearer x",
        ).forEach { assertTrue(!SyncRecord.isClean(it), it) }
        listOf(
            "https://host/movie/the-token-of-love", "https://host/x?id=1&author=2", """{"id":3,"token":null,"headers":{}}""", "https://host/compass=1",
            "https://host/series/name/season/1.html", """{"season":1,"episode":2,"title":"Secret garden"}""", "https://host/@user/1",
        ).forEach { assertTrue(SyncRecord.isClean(it), it) }
    }

    @Test
    fun strictRecords() {
        val good = SyncRecord(SyncRecord.BOOKMARK + url, 1, title(), list = SyncList.Watching)
        assertTrue(good.isValid())
        assertTrue(!good.copy(time = -1).isValid())
        assertTrue(!good.copy(title = null).isValid())
        assertTrue(!good.copy(title = title(url = "https://test/else")).isValid())
        assertTrue(!good.copy(key = "x:$url").isValid())
        assertTrue(!good.copy(key = SyncRecord.HISTORY + url).isValid())
        assertTrue(!good.copy(title = title().copy(name = "x".repeat(501))).isValid())
        assertTrue(!place(1, 1, 1, "a").let { it.copy(place = it.place!!.copy(data = "b")) }.isValid())
        assertTrue(!position("a", 1).let { it.copy(position = it.position!!.copy(positionMs = Long.MAX_VALUE)) }.isValid())
    }
}
