package com.lagradost.cloudstream4.desktop

import com.lagradost.cloudstream4.desktop.data.SubtitleProviders
import com.lagradost.cloudstream4.desktop.data.SubtitleZip
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails

class SubtitleZipTest {
    private fun pick(season: Int?, episode: Int?, vararg names: String, sizes: List<Int> = names.map { 100 }) =
        SubtitleZip.pick(names.toList(), sizes, season, episode)?.let(names::get)

    @Test
    fun episodeOneIsNotEpisodeTen() {
        val names = arrayOf("Show.S01E10.srt", "Show.S01E11.srt", "Show.S01E1.srt", "Show.S11E01.srt")
        assertEquals("Show.S01E1.srt", pick(1, 1, *names))
        assertEquals("Show.S01E10.srt", pick(1, 10, *names))
        assertEquals("Show.S11E01.srt", pick(11, 1, *names))
        assertEquals(null, pick(1, 2, *names))
    }

    @Test
    fun crossedNumbers() {
        val names = arrayOf("Show 1x10 1920x1080.srt", "Show - 1x01 - The 2 of us.srt", "Show 11x01.srt", "Show 1x02 x264.srt")
        assertEquals("Show - 1x01 - The 2 of us.srt", pick(1, 1, *names))
        assertEquals("Show 1x02 x264.srt", pick(1, 2, *names))
        assertEquals("Show 1x10 1920x1080.srt", pick(1, 10, *names))
    }

    @Test
    fun dottedNumbers() {
        val names = arrayOf("The Office [1.06] Hot Girl English.srt", "The Office [1.01] Pilot English.srt", "The Office [1.02] Diversity Day English.srt")
        assertEquals(names[2], pick(1, 2, *names))
        assertEquals(null, pick(1, 5, *names))
        assertEquals("1.02 Two.srt", pick(1, 2, "1.01 One.srt", "1.02 Two.srt"))
    }

    @Test
    fun separatorsBetweenSeasonAndEpisode() {
        listOf("Show.S01.E05.srt", "Show S01 - E05.srt", "show_s1_ep05.srt", "S01E05v2.srt").forEach { name ->
            assertEquals(name, pick(1, 5, "Show.S01.E04.srt", name))
        }
    }

    @Test
    fun anotherSeasonIsNeverPicked() {
        assertEquals("S02E03.srt", pick(2, 3, "S01E03.srt", "S02E03.srt"))
        assertEquals(null, pick(3, 3, "S01E03.srt", "S02E03.srt"))
        assertEquals(null, pick(2, 3, "Season 1/Episode 3.srt", "Season 1/Episode 4.srt"))
    }

    @Test
    fun seasonsInFolders() {
        val names = arrayOf("Show/Season 1/03 - Pilot.srt", "Show/Season 2/03 - Return.srt", "Show/Season 2/04 - More.srt")
        assertEquals("Show/Season 1/03 - Pilot.srt", pick(1, 3, *names))
        assertEquals("Show/Season 2/03 - Return.srt", pick(2, 3, *names))
        assertEquals("Show.S02E05/English.srt", pick(2, 5, "Show.S02E04/English.srt", "Show.S02E05/English.srt"))
        assertEquals("Saison 1/\u00C9pisode 5.srt", pick(1, 5, "Saison 1/\u00C9pisode 4.srt", "Saison 1/\u00C9pisode 5.srt"))
        assertEquals("Saison 1/E\u0301pisode 5.srt", pick(1, 5, "Saison 1/E\u0301pisode 4.srt", "Saison 1/E\u0301pisode 5.srt"))
    }

    @Test
    fun absoluteNumbers() {
        val anime = arrayOf("[Group] Mob 100 - 04 [1080p].ass", "[Group] Mob 100 - 05 [1080p][A1B2C3D4].ass", "[Group] Mob 100 - 15v2 (720p).ass")
        assertEquals(anime[1], pick(1, 5, *anime))
        assertEquals(anime[1], pick(null, 5, *anime))
        assertEquals(anime[2], pick(1, 15, *anime))
        assertEquals(null, pick(1, 100, *anime))
        assertEquals("05.srt", pick(1, 5, "15.srt", "05.srt", "25.srt"))
        assertEquals("Show 105.srt", pick(1, 5, "Show 104.srt", "Show 105.srt"))
        assertEquals("第05集.srt", pick(1, 5, "第04集.srt", "第05集.srt"))
        assertEquals(null, pick(1, 5, "Show - 05.5 [1080p].ass", "Show - 06 [1080p].ass"))
    }

    @Test
    fun numbersOfTheReleaseAreNotEpisodes() {
        assertEquals(null, pick(1, 5, "Show.04.DDP5.1.H.264.srt", "Show.06.DDP5.1.H.264.srt"))
        assertEquals(null, pick(1, 10, "Show 04 10bit.srt", "Show 06 10bit.srt"))
        // The old pattern found an episode in any word ending with an e
        assertEquals(null, pick(1, 1, "The Gate 1 - 07.srt", "The Gate 1 - 08.srt"))
    }

    @Test
    fun filesWithSeveralEpisodes() {
        val names = arrayOf("Show.S01E01E02.srt", "Show.S01E02.srt", "Show.S01E03-E05.srt", "Show.S01E06-07.srt", "Show.S01E08-720p.srt")
        assertEquals("Show.S01E01E02.srt", pick(1, 1, *names))
        assertEquals("Show.S01E02.srt", pick(1, 2, *names))
        assertEquals("Show.S01E03-E05.srt", pick(1, 4, *names))
        assertEquals("Show.S01E06-07.srt", pick(1, 7, *names))
        assertEquals(null, pick(1, 9, *names))
    }

    @Test
    fun plainFilesBeforeForcedAndHearingImpairedOnes() {
        assertEquals(
            "S01E01.srt",
            pick(1, 1, "S01E01.forced.srt", "S01E01.sdh.srt", "S01E01.srt", "__MACOSX/._S01E01.srt", sizes = listOf(10, 300, 200, 900)),
        )
        assertEquals("Show 05.srt", pick(1, 5, "Show 05 forced.srt", "Show 05.srt"))
        assertEquals("Movie.srt", pick(null, null, "Movie.forced.srt", "Movie.srt", "__MACOSX/._Movie.srt", sizes = listOf(1, 5, 9)))
    }

    @Test
    fun aFileOnItsOwn() {
        assertEquals("English.srt", pick(1, 5, "English.srt"))
        assertEquals("Dune 2.srt", pick(1, 5, "Dune 2.srt"))
        assertEquals(null, pick(1, 5, "Show.S01E06.srt"))
        assertEquals(null, pick(1, 5, "Season 2/sub.srt"))
    }

    private fun zip(vararg files: Pair<String, String>): ByteArray = ByteArrayOutputStream().also { bytes ->
        ZipOutputStream(bytes).use { zip ->
            files.forEach { (name, text) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray())
                zip.closeEntry()
            }
        }
    }.toByteArray()

    @Test
    fun readsTheEpisodeFromAZip() {
        val pack = zip("Pack/readme.txt" to "no", "Pack/第10集.srt" to "ten", "Pack/第1集.srt" to "one")
        assertEquals("one", SubtitleProviders.fromZip(pack, 1, 1))
        assertFails { SubtitleProviders.fromZip(pack, 1, 2) }
        assertFails { SubtitleProviders.fromZip(zip("readme.txt" to "no"), 1, 1) }
    }
}
