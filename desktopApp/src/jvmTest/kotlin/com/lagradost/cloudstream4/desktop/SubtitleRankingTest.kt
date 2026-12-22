package com.lagradost.cloudstream4.desktop

import com.lagradost.cloudstream4.desktop.data.OnlineSubtitle
import com.lagradost.cloudstream4.desktop.data.SubtitleRanking
import kotlin.test.Test
import kotlin.test.assertEquals

class SubtitleRankingTest {
    private fun subtitle(site: String, release: String, downloads: Int? = null, hi: Boolean = false) =
        OnlineSubtitle(site, "$site|$release|$downloads", release, "en", downloads, hi)

    private fun playing(name: String, url: String = "https://cdn.example/master.m3u8", quality: Int = 0) = SubtitleRanking.release(name, url, quality)

    @Test
    fun keepsTheOrderOfTheSitesWhenTheReleaseIsUnknown() {
        val found = listOf(
            subtitle("Addic7ed", "a"), subtitle("OpenSubtitles", "b", 10), subtitle("OpenSubtitles", "c", 500),
            subtitle("SubSource", "d"), subtitle("SubDL", "e", hi = true), subtitle("SubDL", "f"),
        )
        assertEquals(listOf("f", "d", "c", "b", "e", "a"), SubtitleRanking.sort(found, playing("Server 1")).map { it.release })
        assertEquals(listOf("f", "d", "c", "b", "e", "a"), SubtitleRanking.sort(found, null).map { it.release })
    }

    @Test
    fun theSameSourceComesFirst() {
        val found = listOf(
            subtitle("SubDL", "Show.S01E01.720p.HDTV.x264-LOL"), subtitle("SubDL", "Show S01E01"),
            subtitle("OpenSubtitles", "Show.S01E01.1080p.BluRay.x264-ABC"), subtitle("SubSource", "Show.S01E01.WEBRip.x264-XYZ"),
        )
        assertEquals(
            listOf("Show.S01E01.WEBRip.x264-XYZ", "Show S01E01", "Show.S01E01.720p.HDTV.x264-LOL", "Show.S01E01.1080p.BluRay.x264-ABC"),
            SubtitleRanking.sort(found, playing("Some Site [WEB-DL]")).map { it.release },
        )
        assertEquals("Show.S01E01.1080p.BluRay.x264-ABC", SubtitleRanking.sort(found, playing("Blu-Ray 1080p")).first().release)
    }

    @Test
    fun theSameGroupComesBeforeTheSameSource() {
        val found = listOf(
            subtitle("SubDL", "Show.S01E01.1080p.WEB-DL.H264-OTHER"),
            subtitle("OpenSubtitles", "Show.S01E01.1080p.AMZN.WEB-DL.H264-NTb"),
        )
        val file = "https://cdn.example/Show.S01E01.1080p.AMZN.WEB-DL.DDP5.1.H.264-NTb.mkv?token=abc"
        assertEquals("OpenSubtitles", SubtitleRanking.sort(found, playing("Direct", file, 1080)).first().provider)
    }

    @Test
    fun theResolutionIsOnlyAHint() {
        val found = listOf(
            subtitle("SubDL", "A.720p.WEB"), subtitle("SubDL", "B.1080p.WEB"),
            subtitle("SubSource", "C.1080p.WEB"), subtitle("SubDL", "D.1080p.WEB", hi = true),
        )
        assertEquals(listOf("B.1080p.WEB", "A.720p.WEB", "C.1080p.WEB", "D.1080p.WEB"), SubtitleRanking.sort(found, playing("X", quality = 1080)).map { it.release })
    }

    @Test
    fun addic7edIsLastEvenWhenItFits() {
        val found = listOf(subtitle("Addic7ed", "Show · WEB-DL.NTb"), subtitle("SubDL", "Show HDTV"))
        assertEquals("SubDL", SubtitleRanking.sort(found, playing("WEB-DL-NTb")).first().provider)
    }

    @Test
    fun aSiteThatFailsTwiceIsLeftForTheNext() {
        val sorted = (1..6).map { subtitle("SubDL", "$it") } + subtitle("SubSource", "s")
        val failures = HashMap<String, Int>()
        val tried = SubtitleRanking.worthTrying(sorted, 5, failures).onEach { failures.merge(it.provider, 1, Int::plus) }.map { it.release }.toList()
        assertEquals(listOf("1", "2", "s"), tried)
    }
}
