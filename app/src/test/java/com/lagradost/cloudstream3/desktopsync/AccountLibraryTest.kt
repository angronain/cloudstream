package com.lagradost.cloudstream3.desktopsync

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.ui.WatchType
import com.lagradost.cloudstream3.ui.result.VideoWatchState
import com.lagradost.cloudstream3.utils.DOWNLOAD_HEADER_CACHE
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import com.lagradost.cloudstream4.sync.PhoneEpisode
import com.lagradost.cloudstream4.sync.PhoneLibrary
import com.lagradost.cloudstream4.sync.PhonePosition
import com.lagradost.cloudstream4.sync.PhoneThumb
import com.lagradost.cloudstream4.sync.PhoneTitle
import com.lagradost.cloudstream4.sync.SyncList
import com.lagradost.cloudstream4.sync.SyncPlace
import com.lagradost.cloudstream4.sync.SyncRecord
import com.lagradost.cloudstream4.sync.SyncThumb
import com.lagradost.cloudstream4.sync.SyncTitle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.lang.ref.WeakReference

private class MemoryPreferences : SharedPreferences, SharedPreferences.Editor {
    val values = HashMap<String, Any?>()
    override fun getAll() = HashMap(values)
    override fun getString(key: String?, default: String?) = values[key] as String? ?: default
    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String?, default: MutableSet<String>?) = values[key] as MutableSet<String>? ?: default
    override fun getInt(key: String?, default: Int) = values[key] as Int? ?: default
    override fun getLong(key: String?, default: Long) = values[key] as Long? ?: default
    override fun getFloat(key: String?, default: Float) = values[key] as Float? ?: default
    override fun getBoolean(key: String?, default: Boolean) = values[key] as Boolean? ?: default
    override fun contains(key: String?) = key in values
    override fun edit() = this
    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    private fun put(key: String?, value: Any?) = apply { if (value == null) values.remove(key) else values[key!!] = value }
    override fun putString(key: String?, value: String?) = put(key, value)
    override fun putStringSet(key: String?, value: MutableSet<String>?) = put(key, value)
    override fun putInt(key: String?, value: Int) = put(key, value)
    override fun putLong(key: String?, value: Long) = put(key, value)
    override fun putFloat(key: String?, value: Float) = put(key, value)
    override fun putBoolean(key: String?, value: Boolean) = put(key, value)
    override fun remove(key: String?) = put(key, null)
    override fun clear() = apply { values.clear() }
    override fun commit() = true
    override fun apply() = Unit
}

private class MemoryContext : ContextWrapper(null) {
    private val preferences = HashMap<String?, MemoryPreferences>()
    override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = preferences.getOrPut(name) { MemoryPreferences() }
    override fun getApplicationContext(): Context = this
    override fun getPackageName() = "test"
}

/** The library as it is really stored, read back by the code that shows it */
class AccountLibraryTest {
    // The app only has a weak reference to it
    private val context = MemoryContext()
    private val library = AccountLibrary("0")
    private val title = SyncTitle("https://test/show", "Test", "Title", "TvSeries", "https://test/p.jpg", 2020)

    @Before
    fun context() {
        CloudStreamApp::class.java.getDeclaredField("_context").apply { isAccessible = true }.set(null, WeakReference<Context>(context))
    }

    @Test
    fun bookmarks() {
        library.setBookmark(5, title, SyncList.OnHold, 100)
        assertEquals(WatchType.ONHOLD, DataStoreHelper.getResultWatchState(5))
        val stored = DataStoreHelper.getBookmarkedData(5)!!
        assertEquals(listOf("https://test/show", "Test", "Title", TvType.TvSeries, 2020), listOf(stored.url, stored.apiName, stored.name, stored.type, stored.year))
        assertEquals(library.bookmark(5), library.bookmarks().single())
        assertEquals(title, library.bookmark(5)?.title)
        assertEquals(100L, library.bookmark(5)?.time)
        // Another account has nothing of it
        assertTrue(AccountLibrary("1").bookmarks().isEmpty())

        library.removeBookmark(5, 200)
        assertEquals(WatchType.NONE, DataStoreHelper.getResultWatchState(5))
        assertNull(DataStoreHelper.getBookmarkedData(5))
        assertEquals(200L, library.bookmarkRemoval(5)?.time)
    }

    @Suppress("DEPRECATION_ERROR")
    @Test
    fun thumbs() {
        library.setThumb(5, title, SyncThumb.Love, 100)
        assertEquals(SyncThumb.Love, TitleThumbs.get(5))
        assertEquals(PhoneThumb(5, title, SyncThumb.Love, 100), library.thumbs().single())
        library.moveTitle(5, 6)
        assertNull(library.thumb(5))
        assertEquals(SyncThumb.Love, library.thumb(6)?.thumb)
        library.removeThumb(6, 200)
        assertNull(TitleThumbs.get(6))
        assertEquals(200L, library.thumbRemoval(6)?.time)

        val page = MovieLoadResponse("Title", title.url, "Test", TvType.Movie, "data")
        val start = System.currentTimeMillis()
        TitleThumbs.set(5, page, SyncThumb.Down)
        assertTrue(library.thumb(5)!!.let { it.thumb == SyncThumb.Down && it.time >= start && it.title.url == title.url })
        TitleThumbs.set(5, page, null)
        assertNull(library.thumb(5))
        assumeTrue(DesktopSync.isAvailable)
        assertTrue(library.thumbRemoval(5)!!.time >= start)
    }

    @Test
    fun placesAndPositions() {
        library.setResume(5, title, 100_007, 1, 1, 100)
        val resume = DataStoreHelper.getLastWatched(5)!!
        assertEquals(listOf(5, 100_007, 1, 1, 100L, false), listOf(resume.parentId, resume.episodeId, resume.episode, resume.season, resume.updateTime, resume.isFromDownload))
        // Continue watching shows nothing without this
        assertEquals("Title", getKey<DownloadObjects.DownloadHeaderCached>(DOWNLOAD_HEADER_CACHE, "5")?.name)
        assertEquals(title.copy(year = null), library.resumes().single().title)

        library.setPosition(100_007, PhonePosition(60_000, 1_200_000, false, 100))
        assertEquals(60_000L, DataStoreHelper.getViewPos(100_007)?.position)
        library.setPosition(100_007, PhonePosition(1_200_000, 1_200_000, true, 110))
        assertEquals(VideoWatchState.Watched, DataStoreHelper.getVideoWatchState(100_007))
        assertEquals(PhonePosition(60_000, 1_200_000, true, 110), library.position(100_007))
        library.setPosition(100_007, PhonePosition(0, 0, false, 120))
        assertNull(DataStoreHelper.getVideoWatchState(100_007))
        library.removeResume(5, 200)
        assertNull(DataStoreHelper.getLastWatched(5))
        assertNull(library.position(1))
    }

    @Test
    fun positionsFromBeforeTheirTimeWasKept() {
        setKey("0/video_pos_dur", "9", DataStoreHelper.PosDur(60_000, 1_200_000))
        assertEquals(0L, library.position(9)?.time)
        library.setResume(5, title, 9, 1, 1, 100)
        library.resumes()
        assertEquals(100L, library.position(9)?.time)
    }

    @Test
    fun whatTheUserDoesHasATime() {
        assumeTrue("Only this fork keeps them", DesktopSync.isAvailable)
        val start = System.currentTimeMillis()
        DataStoreHelper.setViewPos(7, 60_000, 1_200_000)
        assertTrue(library.position(7)!!.time >= start)
        DataStoreHelper.setVideoWatchState(8, VideoWatchState.Watched)
        assertTrue(library.position(8)!!.let { it.watched && it.time >= start })
        DataStoreHelper.setVideoWatchState(8, VideoWatchState.None)
        assertEquals(false, library.position(8)?.watched)
        library.setBookmark(5, title, SyncList.OnHold, 100)
        DataStoreHelper.deleteBookmarkedData(5)
        assertTrue(library.bookmarkRemoval(5)!!.time >= start)
        library.setResume(5, title, 7, 1, 1, 100)
        DataStoreHelper.removeLastWatched(5)
        assertNull(library.resumeRemoval(5)!!.finished)
        library.setResume(5, title, 7, 1, 1, 100)
        DataStoreHelper.deleteAllResumeStateIds()
        assertTrue(library.resumeRemoval(5)!!.time >= start)
    }

    @Test
    fun aPlaceFromTheComputerIsShown() {
        val sync = PhoneLibrary(library)
        val page = PhoneTitle(5, listOf(title.url), false, listOf(PhoneEpisode(100_007, "one", 1, 1), PhoneEpisode(100_008, "two", 1, 2)))
        val place = SyncPlace(false, SyncRecord.dataHash("two"), season = 1, episode = 2, positionMs = 60_000, durationMs = 1_200_000)
        sync.take(listOf(SyncRecord(SyncRecord.HISTORY + title.url, 100, title, place = place)))
        assertTrue(sync.titleLoaded(page))
        assertEquals(100_008, DataStoreHelper.getLastWatched(5)?.episodeId)
        // Nothing left to do the second time
        sync.collect()
        assertEquals(false, sync.apply())
        assertNotNull(sync.records().values.single().place)
    }
}
