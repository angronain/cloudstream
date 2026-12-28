package com.lagradost.cloudstream4.desktop

import com.lagradost.cloudstream4.desktop.data.Answer
import com.lagradost.cloudstream4.desktop.data.Closeness
import com.lagradost.cloudstream4.desktop.data.Evening
import com.lagradost.cloudstream4.desktop.data.EveningStep
import com.lagradost.cloudstream4.desktop.data.HardNo
import com.lagradost.cloudstream4.desktop.data.Mood
import com.lagradost.cloudstream4.desktop.data.Pool
import com.lagradost.cloudstream4.desktop.data.PoolTitle
import com.lagradost.cloudstream4.desktop.data.TonightRules
import com.lagradost.cloudstream4.desktop.data.Viewer
import com.lagradost.cloudstream4.desktop.data.Wish
import com.lagradost.cloudstream4.desktop.data.WishLength
import com.lagradost.cloudstream4.desktop.data.WishRules
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Wishes that do not go together, in front of made up titles */
class TonightClashTest {
    private fun title(id: Int, vararg genres: Int, language: String = "en", minutes: Int? = 100, keywords: Set<Int> = emptySet(), year: Int = 2010, rating: Double = 7.0, countries: Set<String> = emptySet()) =
        PoolTitle(catalogTitle(id, "Number $id title", true, year, genres.toList(), language, rating, 4000), minutes, keywords, countries)

    private fun viewer(name: String, wish: Wish) = Viewer(name, name, wish = wish)

    private fun evening(pool: Pool, vararg viewers: Viewer) = TonightRules.refilled(Evening(viewers.toList(), EveningStep.Choosing), pool)

    private fun order(evening: Evening, pool: Pool) = TonightRules.Ranking(evening, pool).all.map { it.first.title.title.id }

    private val relaxing = Wish(moods = setOf(Mood.Relaxing))
    private val war = Wish(true, genres = setOf(10752), length = WishLength.Long)
    private val comforting = setOf(325784)

    @Test
    fun `a mood is met by degrees`() {
        fun relaxing(vararg genres: Int, keywords: Set<Int> = emptySet(), asked: Set<Int> = emptySet()) = Closeness.of(Mood.Relaxing, title(1, *genres).title, keywords, asked)
        assertEquals(1.0, relaxing(16, 18, keywords = comforting))
        val (comedy, warComedy, warFilm) = listOf(relaxing(35, 12), relaxing(35, 10752), relaxing(18, 10752))
        assertTrue(comedy > warComedy && warComedy > warFilm, "$comedy $warComedy $warFilm")
        assertEquals(0.0, warFilm)
        // Each one that spoils it takes some away
        assertTrue(relaxing(35, 10752, 80) < warComedy)
        // Somebody found a dark thriller comforting
        assertTrue(relaxing(18, 53, keywords = comforting) < relaxing(35, 53, keywords = comforting) / 3)
        // That is about what people say of it. A horror comedy is a little less scary for being one, and still scary
        assertEquals(0.75, Closeness.of(Mood.Scary, title(1, 35, 27).title, emptySet()))
        // Who wants a relaxing thriller expects a crime in it
        assertTrue(relaxing(35, 53, 80, asked = setOf(53)) > relaxing(35, 53, 80))
    }

    @Test
    fun `what lies between two wishes comes before what is only for one`() {
        val pool = Pool(
            listOf(title(1, 35, 12, 10752, minutes = 140)) + (10..15).map { title(it, 16, 10749, minutes = 140, keywords = comforting, rating = 7.0) } + (20..25).map { title(it, 18, 10752, minutes = 140, rating = 7.0) },
        )
        assertEquals(1, order(evening(pool, viewer("Ann", relaxing), viewer("Ben", war)), pool).first())
    }

    @Test
    fun `a length and a year are no use without what a wish is about`() {
        val wish = Wish(true, genres = setOf(35), minutes = Wish.atMost(100), years = 1990..1999)
        val pool = Pool(listOf(title(1, 18, minutes = 90, year = 1995, rating = 8.5), title(2, 35, minutes = 170, year = 2015)))
        assertEquals(listOf(2, 1), order(evening(pool, viewer("Ann", wish)), pool))
        // With it they decide
        val more = Pool(pool.titles + title(3, 35, minutes = 90, year = 1995))
        assertEquals(listOf(3, 2, 1), order(evening(more, viewer("Ann", wish)), more))
    }

    @Test
    fun `a wish for two things is for some of both`() {
        val pool = Pool(listOf(title(1, 35, rating = 8.5), title(2, 18, 35, keywords = setOf(10614)), title(3, 18, keywords = setOf(10614), rating = 8.5)))
        assertEquals(2, order(evening(pool, viewer("Ann", Wish(moods = setOf(Mood.Funny, Mood.Sad)))), pool).first())
    }

    @Test
    fun `answers say which part of a wish can be done without, until they are taken back`() {
        val wish = Wish(true, genres = setOf(10752), minutes = Wish.atLeast(140))
        val pool = Pool((1..6).map { title(it, 10752, 18, minutes = 90) } + (11..16).map { title(it, 18, minutes = 150) })
        val start = evening(pool, viewer("Ann", wish))
        fun gap(evening: Evening) = TonightRules.Ranking(evening, pool).let { it.happiness(evening.viewers[0], pool.titles[3]) - it.happiness(evening.viewers[0], pool.titles[9]) }
        fun Evening.say(answer: Answer, id: Int) = TonightRules.answered(this, pool, "Ann", pool.titles.first { it.title.title.id == id }.key, answer)
        // Short war films are fine, long ones without a war are not
        val answered = start.say(Answer.Yes, 1).say(Answer.No, 11)
        assertTrue(gap(answered) > gap(start))
        assertEquals(order(start, pool), order(TonightRules.undone(TonightRules.undone(answered, pool), pool), pool))
        // A No to something with all they asked for says nothing about the parts
        val all = Pool(pool.titles + title(30, 10752, minutes = 150))
        val no = TonightRules.answered(TonightRules.refilled(start, all), all, "Ann", all.titles.last().key, Answer.No)
        assertFalse(all.titles.last().key in no.next)
    }

    private fun language(code: String) = Wish(true, languages = setOf(code))

    @Test
    fun `with nothing in between they take turns`() {
        // The French ones are better, by average nobody would see a Chinese one for a while
        val pool = Pool((1..8).map { title(it, 18, language = "fr", rating = 8.5) } + (11..18).map { title(it, 35, language = "zh", rating = 6.5) } + (21..24).map { title(it, 12, rating = 8.5) })
        val evening = evening(pool, viewer("Ann", language("fr")), viewer("Ben", language("zh")))
        fun language(key: String?) = pool.title(key)!!.title.language
        val shown = listOf(evening.current) + evening.next
        assertEquals(listOf("fr", "zh", "fr", "zh", "fr"), shown.map(::language).take(5))
        assertEquals("Ann", TonightRules.turnOf(evening, pool, pool.title(evening.current)!!)?.id)
        assertEquals("Ben", TonightRules.turnOf(evening, pool, pool.title(evening.next[0])!!)?.id)
        // It goes on after an answer
        val next = TonightRules.answered(evening, pool, evening.turn!!.id, evening.current!!, Answer.No)
        assertEquals(listOf("zh", "fr", "zh"), (listOf(next.current) + next.next).map(::language).take(3))
        assertFalse(evening.current in next.next)
    }

    @Test
    fun `no turns as long as something is for both, or without a clash`() {
        val pool = Pool((1..5).map { title(it, 35, 16, keywords = comforting) } + (11..15).map { title(it, 18, 10752, minutes = 140) } + title(20, 35, 10751, 12, 10752, minutes = 140))
        val evening = evening(pool, viewer("Ann", relaxing), viewer("Ben", war))
        assertEquals(20, order(evening, pool).first())
        assertNull(TonightRules.turnOf(evening, pool, pool.titles[0]))
        // Everybody said No to it
        val after = TonightRules.answered(evening, pool, evening.turn!!.id, pool.titles.last().key, Answer.No)
        assertNotNull(TonightRules.turnOf(after, pool, pool.titles[0]))
        val fine = evening(pool, viewer("Ann", relaxing), viewer("Ben", Wish(genres = setOf(35))))
        assertNull(TonightRules.turnOf(fine, pool, pool.titles[0]))
    }

    @Test
    fun `what lies in between is searched for, and never a hard no`() {
        val between = TonightRules.bridges(listOf(relaxing, war), HardNo())
        assertTrue(between.size in 1..6 && between.all { it.movie && 10752 in it.genres })
        assertTrue(between.any { it.genres.toSet() == setOf(10752, 35) })
        assertTrue(TonightRules.bridges(listOf(relaxing, war), HardNo(genres = setOf(35))).all { 35 in it.withoutGenres || 35 !in it.genres })
        val countries = TonightRules.bridges(listOf(language("fr"), language("zh")), HardNo())
        assertEquals(setOf("fr" to "CN", "zh" to "FR"), countries.map { it.language to it.country }.toSet())
        assertTrue(countries.all { it.lessKnown })
        assertEquals(emptyList(), TonightRules.bridges(listOf(Wish(genres = setOf(35)), Wish(genres = setOf(878))), HardNo()))
        // Two countries made it together, a little of what who wants French asked for
        assertTrue(Closeness.ofLanguages(setOf("fr"), title(1, 18, language = "zh", countries = setOf("FR", "CN"))) in 0.1..0.5)
        assertEquals(0.0, Closeness.ofLanguages(setOf("fr"), title(1, 18, language = "zh", countries = setOf("CN"))))
    }

    @Test
    fun `what comes with a genre is not left out for a mood`() {
        val without = WishRules.unwanted(Wish(genres = setOf(10752), moods = setOf(Mood.Relaxing)))
        assertTrue(28 !in without && 27 in without)
        assertTrue(28 in WishRules.unwanted(relaxing))
        // Unless somebody does not want it
        assertTrue(28 in WishRules.unwanted(Wish(genres = setOf(10752), moods = setOf(Mood.Relaxing), withoutGenres = setOf(28))))
    }
}
