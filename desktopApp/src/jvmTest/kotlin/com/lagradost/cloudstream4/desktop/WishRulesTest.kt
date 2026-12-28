package com.lagradost.cloudstream4.desktop

import com.lagradost.cloudstream4.desktop.data.Mood
import com.lagradost.cloudstream4.desktop.data.TmdbCatalog
import com.lagradost.cloudstream4.desktop.data.Topic
import com.lagradost.cloudstream4.desktop.data.Wish
import com.lagradost.cloudstream4.desktop.data.WishLength
import com.lagradost.cloudstream4.desktop.data.WishRules
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WishRulesTest {
    @Test
    fun `each mood asks for what it means`() {
        Mood.entries.forEach { mood ->
            for (movie in listOf(true, false)) {
                val searches = WishRules.searches(Wish(movie = movie, moods = setOf(mood)))
                assertTrue(searches.size in 2..WishRules.MOST_SEARCHES, "$mood")
                searches.forEach { (discovery, _) ->
                    assertEquals(movie, discovery.movie)
                    assertTrue(discovery.genres.isNotEmpty() || discovery.keywords.isNotEmpty(), "$mood finds anything")
                    assertTrue(discovery.genres.none(discovery.withoutGenres::contains), "$mood excludes what it wants")
                    // Shows have no horror, thriller, romance, history and music, a search for one finds nothing
                    if (!movie) assertTrue(discovery.genres.none { it in setOf(27, 53, 10749, 36, 10402, 28, 12, 14, 878, 10752) }, "$mood ${discovery.genres}")
                }
            }
        }
    }

    @Test
    fun `a wish becomes a search`() {
        val wish = Wish(true, setOf(Mood.Funny), setOf(Mood.Scary), length = WishLength.Short, years = 1990..1999, languages = setOf("zh", "cn"), country = "HK")
        val discovery = WishRules.searches(wish).first().discovery
        val params = TmdbCatalog.discoverParams(discovery)
        assertEquals("35", params["with_genres"])
        assertTrue("320420" in params.getValue("with_keywords").split("|"))
        assertTrue("27" in params.getValue("without_genres").split(","))
        assertTrue("315058" in params.getValue("without_keywords").split(","))
        assertEquals("cn|zh", params["with_original_language"])
        assertEquals("HK", params["with_origin_country"])
        assertEquals(listOf("60", "95"), listOf(params["with_runtime.gte"], params["with_runtime.lte"]))
        assertEquals(listOf("1990-01-01", "1999-12-31"), listOf(params["primary_release_date.gte"], params["primary_release_date.lte"]))
        // Without an end there is none
        val since = TmdbCatalog.discoverParams(WishRules.searches(Wish(false, setOf(Mood.Funny), years = Wish.since(2015))).first().discovery)
        assertEquals("2015-01-01", since["first_air_date.gte"])
        assertNull(since["first_air_date.lte"])
    }

    @Test
    fun `two subjects at once come before either`() {
        val searches = WishRules.searches(Wish(movie = true, topics = setOf(Topic.Zombies, Topic.Christmas)))
        assertEquals("12377,207317", TmdbCatalog.discoverParams(searches.first().discovery)["with_keywords"])
    }

    @Test
    fun `what is given up, in order, and what never is`() {
        val start = Wish(true, setOf(Mood.Funny, Mood.Romantic), setOf(Mood.Scary), topics = setOf(Topic.Space), length = WishLength.Short, years = 1990..1999, languages = setOf("fr"))
        val steps = generateSequence(start to false) { WishRules.loosen(it.first, it.second, 2026) }.toList()
        // First only titles that few people know
        assertEquals(start to true, steps[1])
        assertEquals(null, steps[2].first.length)
        assertEquals(1985..2004, steps[3].first.years)
        assertEquals(null, steps[4].first.years)
        assertEquals(emptySet(), steps[5].first.topics)
        assertEquals(setOf(Mood.Funny), steps[6].first.moods)
        assertEquals(Wish(moods = setOf(Mood.Funny), withoutMoods = setOf(Mood.Scary), languages = setOf("fr")), steps.last().first)
        assertEquals(8, steps.size)
    }

    @Test
    fun `a later part`() {
        for (name in listOf("Weddings 3", "Rocky II", "Rocky III: The Fight", "Naked Gun 2½: Fear")) assertTrue(WishRules.isLaterPart(catalogTitle(1, name)), name)
        for (name in listOf("Weddings", "Blade Runner 2049", "Apollo 13", "Malcolm X", "2 Days in Paris", "Area 51")) assertTrue(!WishRules.isLaterPart(catalogTitle(1, name)), name)
    }
}
