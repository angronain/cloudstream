package com.lagradost.cloudstream4.desktop

import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream4.desktop.data.JsonFileStore
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.downloads.DownloadItem
import com.lagradost.cloudstream4.desktop.downloads.DownloadRules
import com.lagradost.cloudstream4.desktop.downloads.DownloadStatus
import com.lagradost.cloudstream4.desktop.downloads.HlsSource
import com.lagradost.cloudstream4.desktop.downloads.NotTheVideoException
import com.lagradost.cloudstream4.desktop.downloads.ShowSeason
import com.lagradost.cloudstream4.desktop.downloads.VideoCheck
import com.lagradost.cloudstream4.desktop.player.ExpectedLength
import com.lagradost.cloudstream4.desktop.ui.Playable
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val HOUR = 3_600_000L
private const val GB = 1L shl 30

class DownloadRulesTest {
    private val show = MediaEntry("Show", "https://example.com/show", "Test", type = TvType.TvSeries)

    private fun season(number: Int?, count: Int, prefix: String = "s$number") =
        ShowSeason(number, (1..count).map { Playable("${prefix}e$it", "Show · E$it", number, it) })

    private fun item(id: String, status: DownloadStatus, automatic: Boolean = false) =
        DownloadItem(id, show, id, episode = 1, filePath = "/nowhere/$id", status = status, automatic = automatic)

    private fun next(seasons: List<ShowSeason>, after: String, count: Int = 2, watched: Set<String> = emptySet()) =
        DownloadRules.following(seasons, after, count) { it.data in watched }.map { it.data }

    @Test
    fun theNextEpisodes() {
        val seasons = listOf(season(1, 10))
        assertEquals(listOf("s1e4", "s1e5"), next(seasons, "s1e3"))
        assertEquals(listOf("s1e10"), next(seasons, "s1e9", 5))
        assertEquals(emptyList(), next(seasons, "s1e10"))
        assertEquals(emptyList(), next(seasons, "gone"))
        assertEquals(emptyList(), next(seasons, "s1e1", 0))
    }

    @Test
    fun acrossSeasons() {
        val seasons = listOf(season(1, 3), season(2, 1), season(3, 3))
        assertEquals(listOf("s1e3", "s2e1", "s3e1"), next(seasons, "s1e2", 3))
        assertEquals(emptyList(), next(seasons, "s3e3"))
    }

    @Test
    fun specialsStayApart() {
        val seasons = listOf(season(null, 2), season(0, 3), season(1, 2))
        assertEquals(listOf("s0e2", "s0e3"), next(seasons, "s0e1", 5))
        assertEquals(listOf("snulle2"), next(seasons, "snulle1", 5))
        assertEquals(emptyList(), next(seasons, "s1e2", 5))
        // A show without seasons is all one list
        assertEquals(listOf("snulle2", "snulle3"), next(listOf(season(null, 5)), "snulle1"))
    }

    @Test
    fun watchedEpisodesAreLeftOut() {
        val seasons = listOf(season(1, 4), season(2, 4))
        assertEquals(listOf("s1e4", "s2e2"), next(seasons, "s1e1", 2, setOf("s1e2", "s1e3", "s2e1")))
    }

    @Test
    fun anEpisodeListedTwiceCountsOnce() {
        val twice = ShowSeason(1, season(1, 3).episodes.flatMap { listOf(it, it) })
        assertEquals(listOf("s1e2", "s1e3"), next(listOf(twice), "s1e1"))
    }

    @Test
    fun aSeasonDownloadSkipsWhatIsThere() {
        val items = listOf(
            item("s1e1", DownloadStatus.Completed), item("s1e2", DownloadStatus.Queued), item("s1e3", DownloadStatus.Downloading),
            item("s1e4", DownloadStatus.Paused), item("s1e5", DownloadStatus.Failed),
        )
        assertEquals(listOf("s1e4", "s1e5", "s1e6"), DownloadRules.missing(season(1, 6).episodes, items).map { it.data })
    }

    @Test
    fun automaticDownloadsLeaveTheUsersChoicesAlone() {
        val now = 1_000 * HOUR
        val items = listOf(
            item("s1e1", DownloadStatus.Completed, true), item("s1e2", DownloadStatus.Paused, true),
            item("s1e3", DownloadStatus.Failed), // started by hand
            item("s1e4", DownloadStatus.Failed, true).copy(failures = 1, failedAt = now - HOUR),
            item("s1e5", DownloadStatus.Failed, true).copy(failures = 1, failedAt = now - HOUR + 1),
        )
        assertEquals(listOf("s1e4", "s1e7"), DownloadRules.automatic(season(1, 7).episodes, items, setOf("s1e6"), now).map { it.data })
    }

    @Test
    fun failuresWaitLongerAndEnd() {
        val now = 1_000 * HOUR
        fun due(failures: Int, hoursAgo: Int) =
            DownloadRules.retryIsDue(item("a", DownloadStatus.Failed, true).copy(failures = failures, failedAt = now - hoursAgo * HOUR), now)
        assertFalse(due(1, 0))
        assertTrue(due(1, 1))
        assertFalse(due(2, 5))
        assertTrue(due(2, 6))
        assertTrue(due(4, 72))
        assertFalse(due(5, 900))
    }

    @Test
    fun watchedDownloadsToDelete() {
        val items = listOf(
            item("watched", DownloadStatus.Completed, true),
            item("open", DownloadStatus.Completed, true),
            item("by hand", DownloadStatus.Completed, false),
            item("half", DownloadStatus.Completed, true),
            item("unseen", DownloadStatus.Completed, true),
            item("not finished", DownloadStatus.Paused, true),
        )
        val seen = mapOf("watched" to 0.9f, "open" to 1f, "by hand" to 1f, "half" to 0.89f, "not finished" to 1f)
        assertEquals(listOf("watched"), DownloadRules.watched(items, { seen[it] ?: 0f }, setOf("open")).map { it.id })
        // The player has closed
        assertEquals(listOf("watched", "open"), DownloadRules.watched(items, { seen[it] ?: 0f }, emptySet()).map { it.id })
    }

    @Test
    fun onlyAutomaticDownloadsGoOnByThemselves() {
        val after = DownloadRules.afterRestart(
            listOf(
                item("running", DownloadStatus.Downloading, true), item("waiting", DownloadStatus.Queued, true),
                item("by hand", DownloadStatus.Downloading), item("paused", DownloadStatus.Paused, true),
                item("done", DownloadStatus.Completed, true),
                // The app closed again before it got to them
                item("still waiting", DownloadStatus.Paused, true).copy(interrupted = true),
            )
        )
        assertEquals(listOf("running", "waiting", "still waiting"), after.filter { it.interrupted }.map { it.id })
        assertEquals(listOf("done"), after.filter { it.status != DownloadStatus.Paused }.map { it.id })
    }

    @Test
    fun roomOnTheDisk() {
        fun fitting(wanted: Int, free: Long, items: List<DownloadItem> = emptyList()) = DownloadRules.fitting(wanted, GB, free, items)
        assertEquals(24, fitting(24, 100 * GB))
        assertEquals(7, fitting(24, 10 * GB))
        assertEquals(0, fitting(24, 3 * GB))
        assertEquals(0, fitting(24, GB))
        // Not known
        assertEquals(24, fitting(24, 0))
        // What is on its way counts too, as far as it is still to come
        val coming = listOf(
            item("a", DownloadStatus.Queued), item("b", DownloadStatus.Downloading).copy(totalBytes = 4 * GB, downloadedBytes = 2 * GB),
            item("c", DownloadStatus.Paused), item("d", DownloadStatus.Completed),
        )
        assertEquals(4, fitting(24, 10 * GB, coming))
    }

    @Test
    fun episodeSizes() {
        val other = show.copy(url = "https://example.com/other")
        val items = listOf(
            item("a", DownloadStatus.Completed).copy(downloadedBytes = 2 * GB), item("b", DownloadStatus.Completed).copy(downloadedBytes = 4 * GB),
            item("c", DownloadStatus.Paused).copy(downloadedBytes = 1), item("d", DownloadStatus.Completed).copy(media = other, downloadedBytes = GB),
        )
        assertEquals(3 * GB, DownloadRules.expectedBytes(items, show.url))
        assertEquals(GB, DownloadRules.expectedBytes(items, other.url))
        assertEquals(300L shl 20, DownloadRules.expectedBytes(emptyList(), show.url))
    }

    /** Written by 4.10, from before automatic downloads */
    @Test
    fun downloadsOfEarlierVersions() {
        val file = File.createTempFile("downloads", ".json").apply { deleteOnExit() }
        file.writeText(
            """{"items":[{"id":"https://example.com/1","media":{"name":"Show","url":"https://example.com/show","apiName":"Test","posterUrl":null,
            "type":"TvSeries","posterHeaders":null,"year":2020,"imdbId":null,"tmdbId":null},"title":"Show · S1 E1","season":1,"episode":1,
            "filePath":"/tmp/Show/S1 E1.ts","status":"Downloading","downloadedBytes":1000,"totalBytes":0,"segmentsDone":26,"segmentsTotal":300,
            "subtitlePaths":[],"error":null,"createdAt":1700000000000,"progress":0.08,"file":"/tmp/Show/S1 E1.ts"},
            {"id":"https://example.com/2","media":{"name":"Film","url":"https://example.com/film","apiName":"Test"},"title":"Film",
            "filePath":"/tmp/Film/Film.mp4","status":"Completed","downloadedBytes":5000,"totalBytes":5000,"subtitlePaths":["/tmp/Film/Film.English.srt"],
            "createdAt":1700000000001,"progress":1.0,"file":"/tmp/Film/Film.mp4"}]}"""
        )
        val items = JsonFileStore(file).get("items", emptyList<DownloadItem>())
        assertEquals(2, items.size)
        assertEquals(listOf(DownloadStatus.Downloading, DownloadStatus.Completed), items.map { it.status })
        assertTrue(items.none { it.automatic || it.interrupted })
        assertEquals(26, items[0].segmentsDone)
        assertEquals(listOf("/tmp/Film/Film.English.srt"), items[1].subtitlePaths)
        assertNull(items[0].source)
        // Paused as before, and not resumed by itself
        assertEquals(DownloadStatus.Paused, DownloadRules.afterRestart(items)[0].status)
        assertFalse(DownloadRules.afterRestart(items)[0].interrupted)
        // And there and back with the new fields
        val now = items.map { it.copy(automatic = true, interrupted = true, failures = 2, failedAt = 5, runtimeMs = 7) }
        assertEquals(now, mapper.readValue<List<DownloadItem>>(mapper.writeValueAsString(now)))
    }
}

class VideoCheckTest {
    private val episode = ExpectedLength(TvType.TvSeries, isEpisode = true, runtimeMs = 24 * 60_000L)

    private fun file(vararg content: ByteArray) = File.createTempFile("video", ".part").apply {
        deleteOnExit()
        outputStream().use { out -> content.forEach(out::write) }
    }

    private fun refuses(file: File, expected: ExpectedLength = episode, durationMs: Long? = null) {
        assertFailsWith<NotTheVideoException> { VideoCheck.check(file, expected, durationMs) }
    }

    @Test
    fun lengthsOfFiles() {
        val real = fakeMp4(1440, 5_000)
        assertEquals(1_440_000L, VideoCheck.mp4FileDurationMs(file(real)))
        // The index at the end, as most encoders leave it
        assertEquals(1_440_000L, VideoCheck.mp4FileDurationMs(file(fakeMp4(1440, 5_000, indexLast = true))))
        assertNull(VideoCheck.mp4FileDurationMs(file(ByteArray(5_000) { 0x47 })))
        assertNull(VideoCheck.mp4FileDurationMs(file(real.copyOf(40))))
        assertNull(VideoCheck.mp4FileDurationMs(file(ByteArray(3))))
    }

    @Test
    fun placeholders() {
        VideoCheck.check(file(fakeMp4(1440, 5_000)), episode)
        refuses(file(fakeMp4(15, 5_000_000)))
        refuses(file(fakeMp4(15, 5_000_000, indexLast = true)))
        // A clip is fine for something that has no usual length
        VideoCheck.check(file(fakeMp4(15, 5_000)), ExpectedLength(TvType.Others))
    }

    @Test
    fun notVideos() {
        refuses(file())
        refuses(file("\n <!DOCTYPE html><html>".toByteArray()), ExpectedLength())
        refuses(file("{\"error\":\"gone\"}".toByteArray()), ExpectedLength())
        refuses(file("#EXTM3U\n#EXTINF:5,\na.ts".toByteArray()), ExpectedLength())
    }

    @Test
    fun withoutALengthTheSizeCounts() {
        val stream = ByteArray(188) { if (it == 0) 0x47 else 1 }
        refuses(file(*Array(1_000) { stream }))
        VideoCheck.check(file(*Array(30_000) { stream }), episode)
        // The playlist told the length
        VideoCheck.check(file(stream), episode, durationMs = 1_440_000)
        refuses(file(*Array(30_000) { stream }), durationMs = 15_000)
    }

    @Test
    fun segmentsLoseTheirOwnIndex() {
        fun box(type: String, size: Int) = byteArrayOf(0, 0, 0, size.toByte()) + type.toByteArray() + ByteArray(size - 8) { 5 }
        val pictures = box("moof", 40) + box("mdat", 100)
        assertContentEquals(pictures, HlsSource.withoutIndex(box("styp", 24) + box("sidx", 52) + box("sidx", 52) + pictures))
        assertContentEquals(pictures, HlsSource.withoutIndex(pictures))
        // Not made of boxes
        val stream = ByteArray(376) { 0x47 }
        assertContentEquals(stream, HlsSource.withoutIndex(stream))
        assertContentEquals(ByteArray(3), HlsSource.withoutIndex(ByteArray(3)))
    }

    @Test
    fun playlists() {
        val url = "https://example.com/a/index.m3u8?t=1"
        val source = HlsSource.of(url, "#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:5.0,\n1.m4s\n#EXTINF:4.5,\n2.m4s\n#EXT-X-ENDLIST\n")
        assertEquals(9_500L, source.durationMs)
        assertEquals("https://example.com/a/init.mp4", source.initUrl)
        assertNull(HlsSource.variant(url, "#EXTM3U\n#EXTINF:5.0,\n1.ts\n", 0))
        val master = "#EXTM3U\n" + listOf(2160 to 3840, 1080 to 1920, 480 to 854).joinToString("") { (height, width) ->
            "#EXT-X-STREAM-INF:BANDWIDTH=${height * 1000},RESOLUTION=${width}x$height,CODECS=\"avc1.64001f,mp4a.40.2\"\n$height.m3u8\n"
        }
        fun pick(limit: Int) = HlsSource.variant(url, master, limit)
        assertEquals("https://example.com/a/2160.m3u8", pick(0))
        assertEquals("https://example.com/a/1080.m3u8", pick(1080))
        assertEquals("https://example.com/a/480.m3u8", pick(720))
        assertEquals("https://example.com/a/480.m3u8", pick(360))
    }

    @Test
    fun aVideoIsNotTakenForAPageBecauseOfItsFirstByte() {
        // What an encrypted segment can look like: 16 wrong bytes, then the video
        val video = ByteArray(16) { 'x'.code.toByte() } + ByteArray(400) { (it * 7).toByte() }
        for (start in "<{[") assertFalse(VideoCheck.isText(video.copyOf().also { it[0] = start.code.toByte() }))
        for (page in listOf("<html><body>Gone</body></html>", "\r\n\t{\"error\": \"trop de requ\u00eates\"}", "#EXTM3U\n#EXTINF:4,")) {
            assertTrue(VideoCheck.isText(page.toByteArray()))
        }
    }
}
