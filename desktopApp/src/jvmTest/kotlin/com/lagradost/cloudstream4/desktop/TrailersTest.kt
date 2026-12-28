package com.lagradost.cloudstream4.desktop

import com.lagradost.cloudstream3.TrailerData
import com.lagradost.cloudstream4.desktop.data.RatedTitle
import com.lagradost.cloudstream4.desktop.data.SureTitle
import com.lagradost.cloudstream4.desktop.data.TitleCandidate
import com.lagradost.cloudstream4.desktop.data.TitleFactsStore
import com.lagradost.cloudstream4.desktop.data.TitleLookup
import com.lagradost.cloudstream4.desktop.data.TmdbRef
import com.lagradost.cloudstream4.desktop.data.TmdbVideo
import com.lagradost.cloudstream4.desktop.data.Trailers
import com.lagradost.cloudstream4.desktop.player.TrailerStream
import com.lagradost.cloudstream4.desktop.player.TrailerStreams
import com.lagradost.cloudstream4.desktop.player.YoutubeFile
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class TrailersTest {
    init {
        TestHome.use()
    }

    private fun video(name: String, type: String = "Trailer", official: Boolean = true, language: String? = "en", site: String = "YouTube", size: Int = 1080, at: String = "2010") =
        TmdbVideo(name.padEnd(11, '_'), site, type, official, language, size, at)

    private fun chosen(videos: List<TmdbVideo>, language: String, original: String) = Trailers.choose(videos, language, original).map { it.key.trimEnd('_') }

    @Test
    fun `official trailers first, in the app's language, then the original one, then English`() {
        val videos = listOf(
            video("en"), video("ja", language = "ja"), video("fr", language = "fr"), video("es", language = "es"), video("none", language = null),
            video("fan", official = false, language = "fr"), video("teaser", "Teaser", language = "fr"), video("clip", "Clip", language = "fr"),
            video("vimeo", site = "Vimeo", language = "fr"),
        )
        assertEquals(listOf("fr", "ja", "en"), chosen(videos, "fr", "ja"))
        assertEquals(listOf("en", "ja", "fan"), chosen(videos.filter { it.key != "fr".padEnd(11, '_') }, "fr", "ja").sortedBy { listOf("en", "ja", "fan").indexOf(it) })
        assertEquals("ja", chosen(videos, "zh", "ja").first())
        // A Spanish one helps nobody here
        assertEquals(emptyList(), chosen(listOf(video("es", language = "es"), video("clip", "Clip")), "fr", "en"))
        assertEquals(listOf("teaser"), chosen(listOf(video("teaser", "Teaser"), video("fan teaser", "Teaser", official = false)), "fr", "en"))
    }

    @Test
    fun `the first trailer of a show gives nothing away, a blurry one comes after`() {
        assertEquals(listOf("first", "second", "blurry"), chosen(listOf(video("second", at = "2015"), video("blurry", size = 360, at = "2009"), video("first", at = "2011")), "en", "en"))
    }

    @Test
    fun `the extension's own trailers are used as they are`() {
        fun data(url: String, raw: Boolean = false) = TrailerData(url, "https://site.example/", raw, mapOf("X" to "1"))
        val found = Trailers.ofExtension(listOf(
            data("https://youtu.be/dQw4w9WgXcQ?t=3"), data("https://www.youtube.com/embed/dQw4w9WgXcQ"), data("https://site.example/a.mp4", raw = true),
            data("not a link"), data("https://player.example/v/1"),
        ))
        assertEquals(listOf("dQw4w9WgXcQ", null, null), found.map { it.youtubeId })
        assertEquals(listOf(false, true, false), found.map { it.isFile })
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", found.first().pageUrl)
        assertNull(found[1].pageUrl)
        listOf("https://www.youtube.com/watch?app=desktop&v=dQw4w9WgXcQ&x=1", "https://m.youtube.com/watch?v=dQw4w9WgXcQ", "https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ", "https://www.youtube.com/shorts/dQw4w9WgXcQ")
            .forEach { assertEquals("dQw4w9WgXcQ", Trailers.youtubeId(it), it) }
        assertNull(Trailers.youtubeId("https://www.youtube.com/@channel"))
    }

    private class Fake(val all: List<TitleCandidate>, val others: Map<Int, List<String>> = emptyMap(), val offline: Boolean = false) : TitleLookup.Source {
        override suspend fun candidates(name: String, year: Int?, movie: Boolean?, english: Boolean) =
            if (offline) error("offline") else all.filter { (year == null || it.year == year) && (movie == null || it.movie == movie) }
        override suspend fun otherNames(candidate: TitleCandidate) = others[candidate.id].orEmpty()
        override suspend fun byImdbId(imdbId: String) = all.firstOrNull { "tt00000${it.id}" == imdbId }
        override suspend fun byId(id: Int, movie: Boolean) = all.first { it.id == id && it.movie == movie } to null
        override suspend fun imdbId(candidate: TitleCandidate): String? = null
        override val isTranslated = false
    }

    private fun film(id: Int, name: String, year: Int?, votes: Int = 100) = TitleCandidate(id, true, listOf(name), year, votes = votes)

    private fun find(title: RatedTitle, vararg all: TitleCandidate, others: Map<Int, List<String>> = emptyMap()) = runBlocking { SureTitle.find(title, Fake(all.toList(), others)) }

    @Test
    fun `only a title that is surely the same one`() {
        val dunes = arrayOf(film(1, "Dune", 1984, 3000), film(2, "Dune", 2021, 12000), film(3, "Dune World", 2021, 5))
        fun dune(year: Int?, name: String = "Dune") = RatedTitle(name, year, true, apiName = "Site")
        assertEquals(TmdbRef(2, true), find(dune(2021), *dunes))
        assertEquals(TmdbRef(1, true), find(dune(1985), *dunes))
        assertNull(find(dune(null), *dunes), "two of that name")
        assertNull(find(dune(2010), *dunes))
        assertNull(find(dune(2021, "Dune Part"), *dunes))
        assertEquals(TmdbRef(2, true), find(dune(null, "Dune (2021)"), *dunes))
        // A short nobody saw of the same name and year, and two that are as well known as each other
        assertEquals(TmdbRef(2, true), find(dune(2021), *dunes, film(4, "Dune", 2021, 3)))
        assertNull(find(dune(2021), *dunes, film(4, "Dune", 2021, 900)))
        // By another of its names, only when the year says the same
        val spirited = film(5, "Le Voyage de Chihiro", 2001)
        val names = mapOf(5 to listOf("Sen to Chihiro no Kamikakushi"))
        assertEquals(TmdbRef(5, true), find(dune(2001, "Sen to Chihiro no Kamikakushi"), spirited, others = names))
        assertNull(find(dune(null, "Sen to Chihiro no Kamikakushi"), spirited, others = names))
    }

    @Test
    fun `ids are used when they fit, and no answer is not the same as no title`() {
        val four = film(5, "Four Rooms", 1995)
        val dune = film(1, "Dune", 1984)
        assertEquals(TmdbRef(1, true), find(RatedTitle("Anything", null, true, imdbId = "tt000001", apiName = "Site"), four, dune))
        // The id of a show, that is a film in TMDB's other numbering
        assertEquals(TmdbRef(1, true), find(RatedTitle("Dune", 1984, true, tmdbId = 5, apiName = "Site"), four, dune))
        assertEquals(TmdbRef(9, false), find(RatedTitle("Known", null, false, tmdbId = 9)))
        assertFailsWith<IllegalStateException> { runBlocking { SureTitle.find(RatedTitle("Dune", 1984, true, apiName = "Site"), Fake(emptyList(), offline = true)) } }
    }

    @Test
    fun `reads TMDB's answers`() {
        val text = """{"id":7,"original_language":"ja","genres":[{"id":16,"name":"Animation"}],"poster_path":"/p.jpg","adult":false,
            "created_by":[{"name":"Creator"}],"credits":{"cast":[{"name":"Ann"},{"name":"Ann"},{"name":"Bob"}],"crew":[{"name":"Dora","job":"Director"},{"name":"Eve","job":"Editor"}]},
            "videos":{"results":[{"key":"abcdefghijk","site":"YouTube","type":"Trailer","official":true,"iso_639_1":"ja","size":1080,"published_at":"2020"},{"name":"no key"}]}}"""
        val (original, videos) = Trailers.parse(text, 7)
        assertEquals("ja" to listOf(TmdbVideo("abcdefghijk", "YouTube", "Trailer", true, "ja", 1080, "2020")), original to videos)
        val movie = TitleFactsStore.parse(text, TmdbRef(7, true))
        assertEquals(listOf("movie:7", listOf(16), "ja", listOf("Ann", "Bob"), listOf("Dora")), listOf(movie.key, movie.genres, movie.language, movie.actors, movie.makers))
        assertEquals(listOf("Creator"), TitleFactsStore.parse(text, TmdbRef(7, false)).makers)
        // Another answer, or an error, is no title without genres
        assertFailsWith<IllegalStateException> { TitleFactsStore.parse("""{"success":false,"status_code":34}""", TmdbRef(7, true)) }
        assertFailsWith<IllegalStateException> { Trailers.parse("""{"id":8}""", 7) }
    }

    @Test
    fun `streams that are easy to decode, in the original language and not above the quality limit`() {
        val videos = listOf(
            YoutubeFile("1080 vp9", "vp9", 1080), YoutubeFile("1080", "avc1.640028", 1080), YoutubeFile("2160", "av01.0", 2160), YoutubeFile("720", "avc1.4D401F", 720), YoutubeFile("360", "avc1", 360),
        )
        val sounds = listOf(YoutubeFile("dubbed", "mp4a.40.2", bitrate = 128, isDubbed = true), YoutubeFile("low", "mp4a.40.5", bitrate = 48), YoutubeFile("sound", "mp4a.40.2", bitrate = 128), YoutubeFile("opus", "opus", bitrate = 160))
        assertEquals(listOf(TrailerStream("list"), TrailerStream("1080", "sound")), TrailerStreams.choose("list", videos, sounds, 0))
        assertEquals(listOf(TrailerStream("720", "sound"), TrailerStream("list")), TrailerStreams.choose("list", videos, sounds, 720))
        assertEquals(listOf(TrailerStream("360", "sound")), TrailerStreams.choose("", videos, sounds, 240))
        assertEquals(emptyList(), TrailerStreams.choose(null, videos, emptyList(), 0))
    }
}
