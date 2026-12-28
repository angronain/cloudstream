package com.lagradost.cloudstream4.desktop.failover

import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.failover.EpisodeMatch.find
import com.lagradost.cloudstream4.desktop.ui.Playable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SameTitleTest {
    private fun movie(name: String, year: Int? = null, minutes: Int? = null, cast: List<String> = emptyList(), imdb: String? = null, tmdb: Int? = null) =
        TitleLabel.read(name).let { TitleFacts(listOf(it.name), listOfNotNull(year, it.year).toSet(), true, country = it.country, imdb = imdb, tmdb = tmdb, cast = cast, runtimeMs = minutes?.let { m -> m * 60_000L }) }

    private fun show(name: String, year: Int? = null, episodes: List<String> = emptyList(), anime: Boolean = false, imdb: String? = null) = TitleLabel.read(name).let {
        TitleFacts(
            listOf(it.name), listOfNotNull(year, it.year).toSet(), false, anime, it.country, it.season, it.dub, imdb,
            episodes = if (episodes.isEmpty()) emptyMap() else mapOf(DubStatus.None to episodes.mapIndexed { i, n -> EpisodeFacts("$i", 1, i + 1, n) }),
        )
    }

    private fun check(expected: Sameness, a: TitleFacts, b: TitleFacts) {
        assertEquals(expected, SameTitle.compare(a, b))
        assertEquals(expected, SameTitle.compare(b, a), "the other way round")
    }

    @Test
    fun labels() {
        assertEquals(TitleLabel("Naruto", 2002, dub = DubStatus.Dubbed), TitleLabel.read("Naruto (2002) (Dub)"))
        assertEquals(TitleLabel("Attack on Titan", season = 2), TitleLabel.read("Attack on Titan Season 2"))
        assertEquals(TitleLabel("Attack on Titan", season = 3, dub = DubStatus.Subbed), TitleLabel.read("Attack on Titan 3rd Season [Sub]"))
        assertEquals(TitleLabel("Le Bureau", season = 4, dub = DubStatus.Subbed), TitleLabel.read("Le Bureau Saison 4 VOSTFR"))
        assertEquals(TitleLabel("进击的巨人", season = 2), TitleLabel.read("进击的巨人 第二季"))
        assertEquals(TitleLabel("Heat", 1995), TitleLabel.read("Heat (1995) [1080p]"))
        // These are the names
        listOf("2012", "1917", "Season 4", "Blade Runner 2049", "Dub", "Apollo 13").forEach { assertEquals(TitleLabel(it), TitleLabel.read(it)) }
    }

    @Test
    fun theSameNameOfAnotherYearIsAnotherMovie() {
        check(Sameness.Named, movie("Heat", 1995), movie("Heat (1995)"))
        check(Sameness.Other, movie("Heat", 1995), movie("Heat", 1986))
        check(Sameness.Other, movie("The Mummy", 1999), movie("The Mummy", 2017))
        // Nothing tells
        check(Sameness.Unsure, movie("Heat", 1995), movie("Heat"))
    }

    @Test
    fun aRemakeAYearApartNeedsMoreThanTheName() {
        check(Sameness.Unsure, movie("Let the Right One In", 2008), movie("Let the Right One In", 2009))
        check(Sameness.Named, movie("Let the Right One In", 2008, 114), movie("Let the Right One In", 2009, 115))
        // The same people, or none of them
        val cast = listOf("Al Pacino", "Robert De Niro", "Val Kilmer", "Jon Voight")
        check(Sameness.Proved, movie("Heat", 1995, cast = cast), movie("Heat", 1995, cast = cast.reversed()))
        check(Sameness.Unsure, movie("Heat", 1995, cast = cast), movie("Heat", 1995, cast = listOf("Ann A", "Bob B", "Cy C", "Dee D")))
        // Not the length of it at all
        check(Sameness.Unsure, movie("Heat", 1995, 170), movie("Heat", 1995, 90))
    }

    @Test
    fun aMovieIsNotAShow() {
        check(Sameness.Other, movie("Fargo", 2014), show("Fargo", 2014))
        check(Sameness.Unsure, movie("Fargo", 2014), show("Fargo", 2014).copy(movie = null))
    }

    @Test
    fun idsDecideWhenThereAreAny() {
        check(Sameness.Proved, movie("La Haine", 1995, imdb = "tt0113247"), movie("Hate", 1995, imdb = "tt0113247"))
        check(Sameness.Other, movie("Heat", 1995, imdb = "tt0113277"), movie("Heat", 1995, imdb = "tt0093164"))
        // One of the two is wrong
        check(Sameness.Unsure, movie("Heat", 1995, imdb = "tt0113277", tmdb = 949), movie("Heat", 1995, imdb = "tt0113277", tmdb = 1))
        check(Sameness.Unsure, movie("Heat", 1995, imdb = "tt0113277"), movie("Cinderella", 2015, imdb = "tt0113277"))
        // AniList has one for each season, so it does not prove a difference
        check(Sameness.Named, show("Naruto", 2002).copy(anilist = 20), show("Naruto", 2002).copy(anilist = 21))
    }

    @Test
    fun similarNamesAreOnlyOffered() {
        check(Sameness.Unsure, movie("Dune", 2021), movie("Dune: Part One", 2021))
        check(Sameness.Other, movie("Toy Story", 1995), movie("Toy Story 2", 1995))
        check(Sameness.Other, movie("Dune", 2021), movie("Tenet", 2021))
    }

    @Test
    fun showsOfTheSameName() {
        check(Sameness.Other, show("The Office (US)", 2005), show("The Office (UK)", 2001))
        check(Sameness.Unsure, show("The Office", 2005), show("The Office", 2001))
        check(Sameness.Named, show("The Office", 2005), show("The Office", 2005))
        val names = listOf("Pilot", "Diversity Day", "Health Care", "The Alliance", "Basketball")
        check(Sameness.Proved, show("The Office", 2005, names), show("The Office", null, names))
        // The new version of an anime has episodes of the same names
        check(Sameness.Unsure, show("Fruits Basket", 2001, names, anime = true), show("Fruits Basket", 2019, names, anime = true))
        // The page of a later season has that season's year
        check(Sameness.Named, show("Attack on Titan", 2013), show("Attack on Titan Season 2", 2017))
        check(Sameness.Unsure, show("Attack on Titan", 2013), show("Attack on Titan Season 2", 2033))
    }

    @Test
    fun audio() {
        assertEquals(DubStatus.Dubbed to true, SameTitle.audio(DubStatus.Dubbed, null, setOf(DubStatus.Subbed, DubStatus.Dubbed)).first())
        assertEquals(DubStatus.Subbed to true, SameTitle.audio(null, null, setOf(DubStatus.Subbed, DubStatus.Dubbed)).first())
        assertEquals(DubStatus.Dubbed to false, SameTitle.audio(DubStatus.Subbed, null, setOf(DubStatus.Dubbed)).first())
        // A page for the dub alone
        assertEquals(DubStatus.None to true, SameTitle.audio(DubStatus.Dubbed, DubStatus.Dubbed, setOf(DubStatus.None)).first())
        assertEquals(DubStatus.None to false, SameTitle.audio(DubStatus.Subbed, DubStatus.Dubbed, setOf(DubStatus.None)).first())
    }

    // Episodes

    private fun season(season: Int?, numbers: IntRange, name: (Int) -> String? = { null }) = numbers.map { EpisodeFacts("$season/$it", season, it, name(it)) }

    @Test
    fun theSameNumberInAnotherOrder() {
        val seasons = season(1, 1..25) + season(2, 1..12) + season(3, 1..22)
        val counted = season(null, 1..59)
        val wanted = seasons.first { it.season == 2 && it.number == 5 }
        find(wanted, seasons, null, counted, null, anime = true).let {
            assertEquals("null/30", it?.episode?.data)
            assertTrue(it!!.sure)
        }
        // And back
        assertEquals("2/5", find(counted[29], counted, null, seasons, null, anime = true)?.episode?.data)
        // A site that lacks episodes, so counting through goes wrong
        assertFalse(find(wanted, seasons, null, season(null, 1..40), null, anime = true)!!.sure)
        assertNull(find(seasons.last(), seasons, null, season(null, 1..40), null, anime = true))
    }

    @Test
    fun animeCutIntoOtherSeasons() {
        val two = season(1, 1..12) + season(2, 1..12)
        val one = season(1, 1..24)
        assertEquals("1/15", find(two[14], two, null, one, null, anime = true)?.episode?.data)
        // Episode 15 of the only season is the third of the second
        assertEquals("2/3", find(one[14], one, null, two, null, anime = true)?.episode?.data)
        // The second season starts at 13
        val goesOn = season(1, 1..12) + season(2, 13..24)
        assertEquals("2/15", find(two[14], two, null, goesOn, null, anime = true)?.episode?.data)
    }

    @Test
    fun aPageForEachSeason() {
        val all = season(1, 1..25) + season(2, 1..12)
        val second = season(null, 1..12)
        find(all[27], all, null, second, 2, anime = true).let {
            assertEquals("null/3", it?.episode?.data)
            assertTrue(it!!.sure)
        }
        assertNull(find(all[27], all, null, season(null, 1..25), 1, anime = true))
        // It calls it its first
        assertEquals("1/3", find(all[27], all, null, season(1, 1..12), 2, anime = true)?.episode?.data)
    }

    @Test
    fun namesAndDatesHaveToAgree() {
        val names = listOf("The Storm", "A Long Way Home", "Night Train", "The Lighthouse")
        val own = season(1, 1..4) { names[it - 1] }
        assertTrue(find(own[2], own, null, own, null, false)!!.sure)
        // An episode more at the start: the number is another one
        val shifted = season(1, 1..5) { (listOf("Unaired Beginning") + names)[it - 1] }
        assertFalse(find(own[2], own, null, shifted, null, false)!!.sure)
        val day = 24L * 60 * 60 * 1000
        fun dated(date: Long) = listOf(EpisodeFacts("x", 1, 3, date = date))
        assertTrue(find(EpisodeFacts("a", 1, 3, date = 0), emptyList(), null, dated(day), null, false)!!.sure)
        assertFalse(find(EpisodeFacts("a", 1, 3, date = 0), emptyList(), null, dated(400 * day), null, false)!!.sure)
        // Twice in the list, as two versions of it
        assertFalse(find(own[0].copy(name = null), own, null, listOf(EpisodeFacts("x", 1, 1), EpisodeFacts("y", 1, 1)), null, false)!!.sure)
    }

    @Test
    fun specialsAreFoundByNameOnly() {
        val christmas = EpisodeFacts("s", 0, 2, "The Christmas Party")
        val other = listOf(EpisodeFacts("a", 0, 2, "Behind the Scenes"), EpisodeFacts("b", 0, 5, "The Christmas Party"))
        assertEquals("b", find(christmas, listOf(christmas), null, other, null, false)?.episode?.data)
        assertNull(find(christmas.copy(name = "Special 2"), emptyList(), null, other, null, false))
    }

    @Test
    fun realNames() {
        listOf("Episode 5", "Ep. 12", "5", "E5", "第5集", "Special 2", "TBA", null, "").forEach { assertNull(EpisodeFacts("", name = it).realName, "$it") }
        assertEquals("The Storm", EpisodeFacts("", name = "Episode 5 - The Storm").realName)
        assertEquals("The Storm", EpisodeFacts("", name = "5. The Storm").realName)
    }

    @Test
    fun whatIsWatched() {
        val media = MediaEntry("Naruto (Dub)", "u", "A", type = TvType.Anime, year = 2002)
        val list = listOf(EpisodeFacts("same", 1, 1), EpisodeFacts("two", 1, 2))
        val page = TitleFacts.of(media).copy(episodes = mapOf(DubStatus.Subbed to list, DubStatus.Dubbed to list.map { it.copy(data = if (it.data == "same") "same" else "d") }))
        WantedTitle.of(media, Playable("d", "x", 1, 2), page).let {
            assertEquals(DubStatus.Dubbed, it.dub)
            assertTrue(it.audioIsKnown)
            assertEquals("d", assertNotNull(it.episode).data)
        }
        assertFalse(WantedTitle.of(media, Playable("same", "x", 1, 1), page).audioIsKnown)
        assertFalse(WantedTitle.of(media.copy(type = TvType.Live), Playable("d", "x"), null).canBeFound)
        assertNull(WantedTitle.of(MediaEntry("Heat", "u", "A", type = TvType.Movie), Playable("d", "Heat"), null).episode)
    }
}
