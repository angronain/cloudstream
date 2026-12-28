package com.lagradost.cloudstream3.desktopsync

import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.ui.home.HomeViewModel.ExpandableHomepageList
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream4.sync.SuggestedRow
import com.lagradost.cloudstream4.sync.SuggestedRows
import com.lagradost.cloudstream4.sync.SuggestedTitle
import com.lagradost.cloudstream4.sync.SyncTitle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class SuggestedHomeTest {
    private fun title(id: Int, name: String = "Title $id", year: Int? = 2020, because: String = "", movie: Boolean = true) =
        SuggestedTitle(id, movie, name, year, "/$id.jpg", because)

    private fun known(vararg titles: Pair<String, Int?>) = KnownTitles(titles.map { (name, year) -> SyncTitle("https://example.org", "Example", name, year = year) })

    private fun page(vararg names: String) = names.associateWith { ExpandableHomepageList(HomePageList(it, emptyList()), 1, true) }

    private fun found(name: String, year: Int?, type: TvType = TvType.Movie): SearchResponse = DataStoreHelper.BookmarkedData(
        bookmarkedTime = 0, id = 1, latestUpdatedTime = 0, name = name, url = "https://example.org/$name/$year", apiName = "Example", type = type, posterUrl = null, year = year,
    )

    @Test
    fun whatIsKnownHereIsNotSuggested() {
        assertTrue(known("Dune" to 2021).has(title(1, "Dune", 2021)))
        // The year can be off by one, or not be known
        assertTrue(known("Dune" to 2020).has(title(1, "Dune", 2021)))
        assertTrue(known("Dune (2021)" to null).has(title(1, "Dune", 2021)))
        assertTrue(known("dune" to null).has(title(1, "Dune", 2021)))
        assertFalse(known("Dune" to 1984).has(title(1, "Dune", 2021)))
        assertFalse(known("Dune: Part Two" to 2024).has(title(1, "Dune", 2021)))
    }

    @Test
    fun rowsSayWhyAndLeaveOutWhatIsNotAllowed() {
        val rows = SuggestedRows(5, "mac", listOf(
            SuggestedRow(SuggestedRow.ALL, titles = listOf(title(1, because = "Alien"), title(2), title(3), title(4))),
            SuggestedRow(SuggestedRow.WATCHED, "Alien", titles = listOf(title(5, because = "Alien"), title(6), title(7))),
            // Nearly nothing left
            SuggestedRow(SuggestedRow.SHORT, titles = listOf(title(8), title(9), title(10))),
        ))
        val shown = SuggestedHome.rowsOf(rows, (1..8).filter { it != 2 }.mapTo(HashSet()) { "movie:$it" }, { "${it.kind} ${it.name}".trim() }) { "Because of $it" }
        assertEquals(listOf("all", "watched Alien"), shown.values.map { it.list.name })
        assertTrue(shown.keys.all(SuggestedHome::isKey))
        assertEquals(listOf("Title 1\nBecause of Alien", "Title 3", "Title 4"), shown.values.first().list.list.map { it.name })
        // The heading says it already
        assertEquals("Title 5", shown.values.last().list.list.first().name)
        assertFalse(shown.values.any { it.hasNext })
        assertEquals("https://image.tmdb.org/t/p/w342/1.jpg", shown.values.first().list.list.first().posterUrl)
    }

    @Test
    fun theFirstRowStaysTheOneOfTheExtension() {
        val own = page("Latest", "Popular")
        val suggested = page("For you", "Popular").mapKeys { "suggested:${it.key}" }
        assertEquals(listOf("Latest", "For you", "Popular"), SuggestedHome.merge(own, suggested).values.map { it.list.name })
        assertEquals(listOf("For you", "Popular"), SuggestedHome.merge(emptyMap(), suggested).values.map { it.list.name })
        assertTrue(SuggestedHome.merge(own, emptyMap()) === own)
    }

    @Test
    fun theRightTitleIsOpened() {
        val dune = title(1, "Dune", 2021)
        assertEquals(2021, (SuggestedHome.pick(listOf(found("Dune", 1984), found("Dune", null), found("Dune", 2021)), dune) as DataStoreHelper.BookmarkedData).year)
        assertNull((SuggestedHome.pick(listOf(found("Dune", 1984), found("Dune", null)), dune) as DataStoreHelper.BookmarkedData).year)
        // Better to search than to open something else
        assertNull(SuggestedHome.pick(listOf(found("Dune", 1984), found("Dune: Prophecy", 2021), found("Dune", 2021, TvType.TvSeries)), dune))
    }

    @Test
    fun languagesHaveNames() {
        assertEquals("Korean", SuggestedHome.languageName("ko", Locale.ENGLISH))
        assertEquals("coréen", SuggestedHome.languageName("ko", Locale.FRENCH))
    }
}
