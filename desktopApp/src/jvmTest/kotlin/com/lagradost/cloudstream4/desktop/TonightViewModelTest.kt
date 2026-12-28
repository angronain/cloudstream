package com.lagradost.cloudstream4.desktop

import androidx.compose.ui.input.key.Key
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream4.desktop.data.Answer
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.EveningStep
import com.lagradost.cloudstream4.desktop.data.HardNo
import com.lagradost.cloudstream4.desktop.data.Mood
import com.lagradost.cloudstream4.desktop.data.Profile
import com.lagradost.cloudstream4.desktop.data.Profiles
import com.lagradost.cloudstream4.desktop.data.Taste
import com.lagradost.cloudstream4.desktop.data.TonightSearch
import com.lagradost.cloudstream4.desktop.data.Wish
import com.lagradost.cloudstream4.desktop.ui.AfterAnswer
import com.lagradost.cloudstream4.desktop.ui.Recommendations
import com.lagradost.cloudstream4.desktop.ui.TonightState
import com.lagradost.cloudstream4.desktop.ui.TonightViewModel
import com.lagradost.cloudstream4.desktop.ui.answerFor
import com.lagradost.cloudstream4.desktop.ui.conflictText
import com.lagradost.cloudstream4.desktop.ui.suggestionReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The page with a made up TMDB, for profiles of its own in the home folder of tests */
class TonightViewModelTest {
    init {
        TestHome.use()
    }

    private val titles = (1..30).map { catalogTitle(it, "Number $it laugh", genres = listOf(35, listOf(18, 80, 12)[it % 3]), year = 1990 + it, rating = 7 + it / 40.0) } +
        (50..60).map { catalogTitle(it, "Fright $it", genres = listOf(27)) }

    /** The page of the first of [profiles], with the ids they got */
    private fun with(vararg profiles: Profile = arrayOf(Profile("", "Ann")), catalog: FakeCatalog = FakeCatalog(titles), test: (TonightViewModel, List<Profile>) -> Unit) {
        val own = profiles.map(Profiles::create)
        val scope = CoroutineScope(Dispatchers.Default)
        try {
            Profiles.switchTo(own.first().id)
            test(TonightViewModel(scope, { 1 }) { seats, memory -> TonightSearch(catalog, seats, memory, System.currentTimeMillis(), LocalDate.now()) { _, _ -> true } }, own)
        } finally {
            scope.cancel()
            Profiles.switchTo(Profile.MAIN)
            own.forEach { Profiles.delete(it.id) }
        }
    }

    private fun TonightViewModel.wait(until: (TonightState) -> Boolean) = runBlocking { withTimeout(5_000) { state.first(until) } }

    private fun TonightViewModel.look(text: String = ""): TonightState {
        type(text)
        next()
        return wait { !it.isLooking && (it.isOffline || it.evening.step == EveningStep.Choosing) }
    }

    private val TonightViewModel.now get() = state.value

    @Test
    fun `alone, from a wish to a title`() = with { page, _ ->
        val first = page.look("something funny")
        assertEquals(Wish(moods = setOf(Mood.Funny)), first.evening.viewers.single().wish)
        assertEquals("", first.text)
        assertEquals(4, first.upNext.size)
        assertEquals(Mood.Funny.title, suggestionReason(first.evening, first.card!!))
        page.answer(Answer.No)
        page.answer(Answer.Maybe)
        val maybe = page.now.after!!.title.key
        page.answer(Answer.Yes)
        val yes = page.now.after!!.title.key
        assertEquals(listOf(yes, maybe), page.now.shortlist.map { it.key })
        page.pickForUs()
        assertEquals(EveningStep.Decided, page.now.evening.step)
        assertEquals(yes, page.now.card!!.title.key)
        page.backToChoosing()
        assertEquals(EveningStep.Choosing, page.now.evening.step)
        assertEquals(4, page.now.upNext.size)
        // It says nothing about the taste of the profile
        val library = Recommendations.library(Profiles.active.value)
        assertTrue(library.ratings.isEmpty() && library.dismissed.isEmpty() && library.imported.isEmpty())
    }

    @Test
    fun `never again and already seen, and both undone`() = with { page, _ ->
        page.look("something funny")
        page.answer(Answer.No)
        val first = page.now.after!!.title
        page.neverSuggest()
        fun library() = Recommendations.library(Profiles.active.value)
        assertEquals(setOf(first.key), library().dismissed)
        assertTrue(library().ratings.isEmpty(), "nobody watched it")
        page.undo()
        assertTrue(library().dismissed.isEmpty())
        assertEquals(AfterAnswer.Step.Offered, page.now.after!!.step)
        page.undo()
        assertEquals(first.key, page.now.card!!.title.key)
        assertTrue(page.now.evening.answers.isEmpty())

        page.answer(Answer.Yes)
        page.seenIt()
        assertEquals(AfterAnswer.Step.Again, page.now.after!!.step)
        page.seenAndAgain(true)
        // Counts as watched, a little in its favour, and has no stars
        val opinion = Taste.opinions(library(), System.currentTimeMillis()).single()
        assertEquals(first.title.title.name, opinion.name)
        assertTrue(opinion.watched && opinion.value > 0 && opinion.value < 0.5)
        val data = AppData.store.data(Profiles.active.value.id)!!
        assertEquals(setOf(first.key), data.watchAgain.value)
        assertEquals(listOf(first.key), page.now.shortlist.map { it.key })
        page.undo()
        assertTrue(library().imported.isEmpty() && data.watchAgain.value.isEmpty())
        // Seen, and not again: that is a No
        page.seenIt()
        page.seenAndAgain(false)
        assertTrue(page.now.evening.isOut(first.key) && page.now.shortlist.isEmpty())
        assertEquals(1, library().imported.size)
        page.undo()
        assertFalse(page.now.evening.isOut(first.key))
        assertTrue(library().imported.isEmpty())
    }

    @Test
    fun `a family passes the computer along`() = with(Profile("", "Ann"), Profile("", "Ben", maxAge = 7)) { page, own ->
        page.add(own[1])
        page.addGuest(" Cleo ")
        page.addGuest("  ")
        page.add(own[1])
        assertEquals(listOf("Ann", "Ben", "Cleo"), page.now.evening.viewers.map { it.name })
        assertEquals(7, page.now.evening.maxAge)
        page.type("something funny")
        page.next()
        assertEquals("Ben", page.now.asked.name)
        page.typeNo("horror")
        page.next()
        assertEquals("Cleo", page.now.asked.name)
        assertEquals(HardNo(setOf(27)), page.now.evening.viewers[1].never)
        val state = page.look()
        assertEquals("Ann", state.evening.turn!!.name)
        assertTrue(state.pool.titles.none { 27 in it.title.genres })
        repeat(3) { page.answer(Answer.Yes) }
        assertEquals(1, page.now.shortlist.size)
        assertEquals("Ben", page.now.evening.turn!!.name)
        // Ben's profile gets nothing of what Ann says, and Cleo has none
        page.callOn("guest:1")
        page.answer(Answer.No)
        assertFalse(page.now.after!!.canLast)
        page.neverSuggest()
        assertTrue(own.all { AppData.store.data(it.id)!!.dismissedRecommendations.value.isEmpty() })
        page.startVote()
        repeat(3) { page.vote(page.now.shortlist.single().key) }
        assertEquals(EveningStep.Decided, page.now.evening.step)
        // The one it belongs to stays, everything starts anew without the others
        page.changeWishes()
        page.remove(own[0].id)
        page.remove(own[1].id)
        assertEquals(listOf("Ann", "Cleo"), page.now.evening.viewers.map { it.name })
        assertTrue(page.now.evening.answers.isEmpty())
    }

    @Test
    fun `the taste of a profile with a PIN waits for it`() = with(Profile("", "Ann"), Profile("", "Ben", maxAge = 12)) { page, own ->
        val data = AppData.store.data(own[1].id)!!
        data.dismissRecommendation("movie:3")
        runBlocking { Profiles.setPin(own[1].id, "1234") }
        page.add(Profiles.list.value.first { it.id == own[1].id })
        assertFalse(page.now.evening.viewers[1].opened)
        assertEquals(12, page.now.evening.maxAge)
        page.type("something funny")
        page.next()
        // What Ben hid is not known, and so not told either
        fun plenty(): TonightState {
            page.look()
            page.wait { !it.isFilling && !it.isLooking }
            // What was found meanwhile comes with the next answer
            page.answer(Answer.Maybe)
            return page.wait { it.pool.titles.size >= 25 }
        }
        assertTrue(plenty().pool.title("movie:3") != null)
        page.open(own[1].id)
        assertTrue(page.now.evening.viewers[1].opened)
        page.changeWishes()
        page.next()
        assertNull(plenty().pool.title("movie:3"))
        assertTrue("movie:3" !in mapper.writeValueAsString(page.now.evening))
    }

    @Test
    fun `opposite wishes are said until a few were answered`() = with { page, _ ->
        page.addGuest("Ben")
        page.type("something funny")
        page.next()
        val state = page.look("horror")
        assertTrue(state.conflict == null || conflictText(state)!!.contains("Ben"))
        page.changeWishes("guest:1")
        page.wish(Wish())
        page.typeNo("funny, zorgblatt")
        page.next()
        // What is no use is said
        assertTrue(page.now.unclear.contains("zorgblatt"))
    }

    @Test
    fun `parts are taken out while titles are shown`() = with { page, _ ->
        val state = page.look("something funny, no crime")
        assertEquals(HardNo(setOf(80)), state.evening.viewers.single().never)
        assertTrue(state.pool.titles.none { 80 in it.title.genres })
        page.answer(Answer.Yes)
        page.withdraw(state.evening.viewers.single().id, never = HardNo())
        page.wait { it.pool.titles.any { title -> 80 in title.title.genres } || it.evening.next.isEmpty() || it.evening.answers.size > 5 || run { if (it.upNext.isNotEmpty()) page.answer(Answer.Yes); false } }
        assertTrue(page.now.shortlist.isNotEmpty(), "what was answered stays")
    }

    @Test
    fun `without internet it can be tried again`() {
        val catalog = FakeCatalog(titles).also { it.isOffline = true }
        with(catalog = catalog) { page, _ ->
            assertTrue(page.look("something funny").isOffline)
            catalog.isOffline = false
            page.find()
            assertTrue(page.wait { !it.isLooking && !it.isOffline }.card != null)
        }
    }

    @Test
    fun `it runs through everything without breaking, and starts anew another evening`() = with { page, _ ->
        page.look("something funny")
        val seen = HashSet<String>()
        while (seen.size < 100) {
            val card = page.wait { it.card != null || !it.isFilling }.card ?: break
            assertTrue(seen.add(card.title.key))
            page.answer(Answer.No)
        }
        assertEquals(titles.filter { 35 in it.genres }.map { it.key }.toSet(), seen)
        page.answer(Answer.Yes)
        page.opened(System.currentTimeMillis() + 60_000)
        assertNotEquals(0, page.now.evening.answers.size)
        page.opened(System.currentTimeMillis() + 7 * 3_600_000)
        assertEquals(0, page.now.evening.answers.size)
        assertEquals(EveningStep.Wishes, page.now.evening.step)
    }

    @Test
    fun `the keys of the answers`() {
        assertEquals(listOf(Answer.No, Answer.Maybe, Answer.Yes), listOf(Key.One, Key.Two, Key.Three).map(::answerFor))
        assertEquals(listOf(Answer.No, Answer.Maybe, Answer.Yes), listOf(Key.DirectionLeft, Key.DirectionDown, Key.DirectionRight).map(::answerFor))
        assertNull(answerFor(Key.Four))
    }
}
