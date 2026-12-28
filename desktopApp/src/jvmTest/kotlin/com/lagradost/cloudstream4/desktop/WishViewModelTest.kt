package com.lagradost.cloudstream4.desktop

import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.Mood
import com.lagradost.cloudstream4.desktop.data.Profile
import com.lagradost.cloudstream4.desktop.data.Profiles
import com.lagradost.cloudstream4.desktop.data.Taste
import com.lagradost.cloudstream4.desktop.data.Topic
import com.lagradost.cloudstream4.desktop.data.Wish
import com.lagradost.cloudstream4.desktop.data.WishEngine
import com.lagradost.cloudstream4.desktop.ui.Recommendations
import com.lagradost.cloudstream4.desktop.ui.WishState
import com.lagradost.cloudstream4.desktop.ui.WishViewModel
import com.lagradost.cloudstream4.desktop.ui.wishReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The wish page with a made up TMDB, for a profile of its own in the home folder of tests */
class WishViewModelTest {
    init {
        TestHome.use()
    }

    private val titles = (1..12).map { catalogTitle(it, "Number $it laugh", genres = listOf(35), rating = 7 + it / 20.0) } + catalogTitle(50, "A Fright", genres = listOf(27))

    private fun with(profile: Profile = Profile("", "Wishes"), catalog: FakeCatalog = FakeCatalog(titles), test: (WishViewModel) -> Unit) {
        val own = Profiles.create(profile)
        val scope = CoroutineScope(Dispatchers.Default)
        try {
            Profiles.switchTo(own.id)
            test(WishViewModel(scope, WishEngine(catalog) { _, _ -> true }, seed = 1))
        } finally {
            scope.cancel()
            Profiles.switchTo(Profile.MAIN)
            Profiles.delete(own.id)
        }
    }

    private fun WishViewModel.look(text: String): WishState {
        type(text)
        find()
        return runBlocking { withTimeout(5_000) { state.first { !it.isLooking && (it.isOffline || it.result != null && (it.shown != null || it.result!!.candidates.isEmpty())) } } }
    }

    @Test
    fun `one title, then others, until there are none`() = with { page ->
        val first = page.look("something funny")
        assertEquals(Wish(moods = setOf(Mood.Funny)), first.wish)
        assertEquals("", first.text)
        assertFalse(first.isChoosing)
        assertEquals(8, first.others.size)
        assertTrue(first.others.none { it.title.key == first.shown!!.title.key })
        val shown = mutableListOf(first.shown!!.title.key)
        while (!page.state.value.isOver) {
            page.another()
            page.state.value.shown!!.title.key.let { if (!page.state.value.isOver) shown += it }
        }
        assertEquals(12, shown.toSet().size)
        assertEquals(12, shown.size)
        // Asked again, it starts over instead of having nothing
        assertTrue(page.look("").shown != null)
    }

    @Test
    fun `seen it and not for me`() = with { page ->
        val first = page.look("something funny").shown!!.title
        page.seenIt(first)
        val second = page.state.value.shown!!.title
        assertTrue(second.key != first.key)
        page.notForMe(second)
        assertTrue(page.state.value.shown!!.title.key !in setOf(first.key, second.key))

        val library = Recommendations.library(Profiles.active.value)
        // Counts as watched, a little in its favour, and has no stars
        val opinion = Taste.opinions(library, System.currentTimeMillis()).single()
        assertEquals(first.title.name, opinion.name)
        assertTrue(opinion.watched && opinion.value > 0 && opinion.value < 0.5)
        assertNull(library.imported.single().stars)
        // Not a thumb down: nobody watched it
        assertEquals(setOf(second.key), library.dismissed)
        assertTrue(library.ratings.isEmpty())
        // Neither comes back
        val again = page.look("")
        assertTrue(again.result!!.candidates.none { it.title.key == first.key || it.title.key == second.key })
        assertTrue(AppData.store.data(Profile.MAIN)!!.importedRatings.value.values.none { it.name == first.title.name })
    }

    @Test
    fun `parts can be taken out, and what is no use is not kept`() = with { page ->
        val state = page.look("a funny film with zorgblatt")
        assertEquals(listOf("zorgblatt"), state.result!!.unused)
        assertEquals(Wish(movie = true, moods = setOf(Mood.Funny)), state.wish)
        page.change(state.wish.parts().first().without, find = true)
        assertEquals(Wish(moods = setOf(Mood.Funny)), page.state.value.wish)
        page.change(Wish(), find = true)
        assertEquals(WishState(), page.state.value)
    }

    @Test
    fun `a hidden genre is said and not shown`() = with(Profile("", "Hides", hiddenGenres = setOf(27))) { page ->
        val state = page.look("horror")
        assertEquals(1, state.result!!.hidden.size)
        assertNull(state.shown)
        assertTrue(state.wish.isEmpty)
        assertTrue(state.isChoosing)
    }

    @Test
    fun `without internet it can be tried again`() {
        val catalog = FakeCatalog(titles).also { it.isOffline = true }
        with(catalog = catalog) { page ->
            assertTrue(page.look("something funny").isOffline)
            catalog.isOffline = false
            assertTrue(page.look("").shown != null)
        }
    }

    @Test
    fun `the reason names what was asked and nothing that was given up`() {
        val heists = titles.take(2)
        val catalog = FakeCatalog(titles, keywords = heists.associate { it.key to setOf(10051) })
        with(catalog = catalog) { page ->
            val state = page.look("a funny heist film")
            assertEquals("${Mood.Funny.title}, ${Topic.Heist.title}", wishReason(state.shown!!, state.result!!))
            page.another()
            page.another()
            val third = page.state.value
            assertTrue(third.result!!.loosenedFor(third.shown!!.title) > 0)
            assertEquals(Mood.Funny.title, wishReason(third.shown!!, third.result!!))
        }
    }
}
