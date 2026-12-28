package com.lagradost.cloudstream4.desktop

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream4.desktop.data.ImportedRating
import com.lagradost.cloudstream4.desktop.data.KnownLibrary
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.data.Rating
import com.lagradost.cloudstream4.desktop.data.Taste
import com.lagradost.cloudstream4.desktop.data.TasteLibrary
import com.lagradost.cloudstream4.desktop.data.Thumb
import com.lagradost.cloudstream4.desktop.data.WatchHabit
import com.lagradost.cloudstream4.desktop.data.WatchHabits
import com.lagradost.cloudstream4.desktop.data.WatchList
import com.lagradost.cloudstream4.desktop.data.WatchProgress
import java.time.ZoneId
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class TasteTest {
    private val hour = 3_600_000L
    private val day = 24 * hour
    private val now = 20_000 * day

    private fun media(name: String, type: TvType = TvType.Movie, year: Int? = null) = MediaEntry(name, "url/$name", "site", type = type, year = year)
    private fun movie(name: String, part: Double = 0.95, days: Int = 3, year: Int? = null) =
        WatchProgress(media(name, year = year), null, "d$name", null, null, (2 * hour * part).toLong(), 2 * hour, now - days * day)
    private fun show(name: String, episode: Int, part: Double = 0.95, season: Int = 1, days: Int = 3) =
        WatchProgress(media(name, TvType.TvSeries), "Episode", "d$name", season, episode, (hour * part).toLong(), hour, now - days * day)

    private fun value(progress: WatchProgress, habit: WatchHabit? = null, count: Int? = null) = Taste.watchValue(progress, habit, count, now)

    @Test
    fun finishingSaysMoreThanStarting() {
        assertEquals(1.0, value(movie("a")))
        assertTrue(value(movie("a", 0.5)) in 0.3..0.9)
        // A few minutes: nothing at first, and little against it after some weeks
        assertEquals(0.0, value(movie("a", 0.05)))
        assertTrue(value(movie("a", 0.05, days = 60)) in -0.3..-0.05)
    }

    @Test
    fun aShowCountsMoreWithEveryEpisode() {
        val values = listOf(1, 2, 4, 8, 16).map { value(show("s", it)) }
        assertEquals(values.sorted(), values)
        assertTrue(values.first() > 0.2 && values.last() > 1.0 && values.last() < 1.6, "$values")
        assertTrue(value(show("s", 1, days = 90)) < 0.1)
        assertTrue(value(show("s", 1, part = 0.1, days = 90)) < 0)
        // Seen until the last episode, and several a day
        assertTrue(value(show("s", 8), count = 8) > value(show("s", 8), count = 80))
        assertTrue(value(show("s", 8), WatchHabit(8, days = 2)) > value(show("s", 8), WatchHabit(8, days = 8)) - 0.01)
        assertTrue(value(show("s", 3, season = 3)) > value(show("s", 3)))
    }

    @Test
    fun placeholdersAndChannelsAreNoTaste() {
        val clip = movie("clip").copy(positionMs = 15_000, durationMs = 15_000)
        val channel = movie("news").copy(media = media("news", TvType.Live))
        assertTrue(Taste.opinions(TasteLibrary(history = listOf(clip, channel)), now).isEmpty())
    }

    @Test
    fun thumbsAreClearAndStarsAreFiner() {
        fun opinion(rating: Rating) = Taste.opinions(TasteLibrary(ratings = listOf(rating), history = listOf(movie("a"))), now).single().value
        val rating = Rating(media("a"), updatedAt = now)
        val (down, up, love) = Thumb.entries.map { opinion(rating.with(it)) }
        assertTrue(down < value(movie("a", 0.05, days = 60)) * 5)
        assertTrue(up > 1.0)
        assertEquals(2.0, love / up, 0.2)
        // From before there were thumbs
        assertEquals(up, opinion(rating.copy(liked = true)))
        assertTrue(opinion(rating.with(Thumb.Love).copy(stars = 1f)) < 0)
    }

    @Test
    fun starsAreComparedWithTheUsersOwnAverage() {
        fun third(others: Float) = Taste.opinions(TasteLibrary(imported = List(40) { ImportedRating("n$it", 2000, others) } + ImportedRating("x", 2000, 3f)), now).first { it.name == "x" }.value
        assertTrue(third(4.5f) < 0)
        assertTrue(third(2f) > 0.8)
    }

    @Test
    fun aLargeImportDoesNotDrownWhatIsWatched() {
        for (imported in listOf(10, 200, 1343)) for ((watched, least) in listOf(3 to 0.25, 10 to 0.46, 30 to 0.59)) {
            val library = TasteLibrary(
                history = List(watched) { movie("w$it") }, imported = List(imported) { ImportedRating("i$it", 2000, if (it % 3 == 0) 2f else 4.5f) },
            )
            val opinions = Taste.opinions(library, now)
            val own = opinions.filter { it.own }.sumOf { abs(it.value) * it.mass }
            val all = opinions.sumOf { abs(it.value) * it.mass }
            assertTrue(own / all >= least, "$watched watched next to $imported: ${own / all}")
        }
    }

    @Test
    fun showsFollowWhatIsWatched() {
        fun share(shows: Int, movies: Int, imported: Int = 0) = Taste.showShare(Taste.opinions(TasteLibrary(
            history = List(shows) { show("s$it", 5) } + List(movies) { movie("m$it") }, imported = List(imported) { ImportedRating("i$it", 2000, 4f) },
        ), now))
        assertTrue(share(0, 1) in 0.2..0.45)
        assertTrue(share(0, 40) < 0.05)
        assertTrue(share(40, 0) > 0.95)
        assertEquals(0.5, share(10, 10), 0.01)
        // Only movies were imported, and the shows are still there
        assertTrue(share(5, 5, 1343) >= 0.25)
    }

    @Test
    fun confidenceGrowsSmoothly() {
        val values = listOf(0, 1, 3, 10, 40).map { n -> Taste.confidence(Taste.opinions(TasteLibrary(history = List(n) { movie("m$it") }), now)) }
        assertEquals(listOf(0.0, 0.25, 0.5, 0.77, 0.93), values.map { Math.round(it * 100) / 100.0 })
    }

    @Test
    fun languagesFollowWhatIsWatched() {
        fun shares(vararg counts: Pair<String, Int>, chosen: Set<String> = emptySet()): Map<String, Double> {
            val titles = counts.flatMap { (language, n) -> List(n) { catalogTitle(it, "$language$it", language = language) } }
            val opinions = Taste.opinions(TasteLibrary(history = titles.map { movie(it.title.name) }), now).associateBy { it.name }
            return Taste.languages(titles.map { opinions.getValue(it.title.name) to it }, chosen)
        }
        val mostlyChinese = shares("zh" to 32, "en" to 8)
        assertEquals(1.0, mostlyChinese.values.sum(), 1e-9)
        assertTrue(mostlyChinese.getValue("zh") + mostlyChinese.getValue("cn") > 0.75)
        // Related, not the same
        assertTrue(mostlyChinese.getValue("cn") in 0.05..0.15)
        assertTrue(mostlyChinese.getValue("en") in 0.15..0.3)
        // One title is not everything
        assertTrue(shares("ko" to 1).getValue("ko") in 0.3..0.5)
        assertTrue(shares("ko" to 1).getValue("en") > 0.4)
        val chosen = shares("en" to 30, chosen = setOf("ja", "fr"))
        assertEquals(0.85, chosen.getValue("ja") + chosen.getValue("fr"), 1e-9)
        assertTrue(shares().getValue("en") > 0.7)
    }

    @Test
    fun knowsTitlesByIdNameAndYear() {
        val library = TasteLibrary(
            history = listOf(movie("Dune", year = 1984), movie("Oldboy")), imported = listOf(ImportedRating("Spirited Away", 2001, 5f)),
            bookmarks = listOf(media("Saved", year = 2012)), dismissed = setOf("movie:99"),
        )
        val known = KnownLibrary(library, listOf(catalogTitle(7, "Crouching Tiger, Hidden Dragon", year = 2000, original = "臥虎藏龍", language = "zh")))
        assertFalse(known.has(catalogTitle(1, "Dune", year = 2021)))
        assertTrue(known.has(catalogTitle(2, "Dune", year = 1985)))
        // Watched without a year, so either could be it
        assertTrue(known.has(catalogTitle(3, "Oldboy", year = 2013)))
        assertFalse(known.has(catalogTitle(3, "Oldboy", movie = false, year = 2013)))
        assertTrue(known.has(catalogTitle(4, "Le Voyage de Chihiro", year = 2001, original = "Spirited Away")))
        assertTrue(known.has(catalogTitle(99, "Dismissed")))
        assertTrue(known.has(catalogTitle(5, "saved", year = 2012)))
        assertTrue(known.has(catalogTitle(7, "Tigre et Dragon")))
        assertTrue(known.has(catalogTitle(8, "Tigre et Dragon", year = 2000, original = "臥虎藏龍")))
        assertFalse(known.has(catalogTitle(9, "臥虎藏龍", year = 2016)))
    }

    @Test
    fun countsEpisodesAsTheyArePlayed() {
        val zone = ZoneId.of("UTC")
        fun play(habits: Map<String, WatchHabit>, episode: Int, part: Double, at: Long) =
            WatchHabits.add(habits, show("s", episode, part).copy(episodeData = "e$episode", updatedAt = at), at, zone) ?: habits
        var habits = emptyMap<String, WatchHabit>()
        listOf(0.1, 0.5, 0.85, 0.95).forEach { habits = play(habits, 1, it, now) }
        assertEquals(WatchHabit(1, now, now, 1, "e1".hashCode()), habits["url/s"])
        habits = play(habits, 2, 0.9, now + hour)
        habits = play(habits, 3, 0.9, now + 2 * day)
        assertEquals(3 to 2, habits.getValue("url/s").let { it.episodes to it.days })
        // Synced from another computer, or the history of another profile
        assertNull(WatchHabits.add(habits, show("t", 5), now, zone))
        assertNull(WatchHabits.add(habits, movie("m").copy(updatedAt = now), now, zone))
        val same = WatchHabit(1, now, now, 1, "e1".hashCode())
        assertSame(same, same.watching("e1", 0.99, now, zone))
    }

    @Test
    fun aChangeOfTasteIsNoticedButNotEverySecond() {
        fun print(vararg history: WatchProgress, ratings: List<Rating> = emptyList()) = TasteLibrary(ratings, history.toList()).fingerprint()
        assertEquals(print(movie("a", 0.2)), print(movie("a", 0.6)))
        assertNotEquals(print(movie("a", 0.6)), print(movie("a", 0.9)))
        assertEquals(print(show("s", 4, 0.1)), print(show("s", 4, 0.7)))
        assertNotEquals(print(show("s", 2)), print(show("s", 3)))
        val rating = Rating(media("a"), updatedAt = 1)
        assertNotEquals(print(ratings = listOf(rating.with(Thumb.Up))), print(ratings = listOf(rating.with(Thumb.Love))))
        // The order changes with every episode, the taste does not
        assertEquals(print(movie("a"), movie("b")), print(movie("b"), movie("a")))
    }

    @Test
    fun droppedIsHeldAgainstIt() {
        val dropped = media("d")
        val library = TasteLibrary(history = listOf(movie("d")), bookmarks = listOf(dropped), watchLists = mapOf(dropped.url to WatchList.Dropped))
        assertTrue(Taste.opinions(library, now).single().value < 0)
    }
}
