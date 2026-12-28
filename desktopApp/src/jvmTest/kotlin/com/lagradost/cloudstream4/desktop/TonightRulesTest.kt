package com.lagradost.cloudstream4.desktop

import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream4.desktop.data.Answer
import com.lagradost.cloudstream4.desktop.data.Evening
import com.lagradost.cloudstream4.desktop.data.EveningStep
import com.lagradost.cloudstream4.desktop.data.HardNo
import com.lagradost.cloudstream4.desktop.data.Mood
import com.lagradost.cloudstream4.desktop.data.Pool
import com.lagradost.cloudstream4.desktop.data.PoolTitle
import com.lagradost.cloudstream4.desktop.data.TonightRules
import com.lagradost.cloudstream4.desktop.data.Topic
import com.lagradost.cloudstream4.desktop.data.Viewer
import com.lagradost.cloudstream4.desktop.data.Wish
import com.lagradost.cloudstream4.desktop.data.WishLength
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Made up families in front of a made up pool */
class TonightRulesTest {
    private fun viewer(name: String, wish: Wish = Wish(), never: HardNo = HardNo()) = Viewer(name, name, wish = wish, never = never)

    private fun some(from: Int, count: Int, vararg genres: Int, movie: Boolean = true, language: String = "en", minutes: Int? = 100, keywords: Set<Int> = emptySet(), year: Int? = null) =
        (from until from + count).map {
            PoolTitle(catalogTitle(it, "Number $it title", movie, year ?: (1996 + it * 7 % 28), genres.toList(), language, 6.4 + it * 7 % 10 / 5.0, 4000), minutes, keywords)
        }

    /** Comedies, horror, drama, science fiction and romance, as many of each */
    private val mixed = Pool(some(1, 10, 35) + some(21, 10, 27) + some(41, 10, 18) + some(61, 10, 878, 12) + some(81, 10, 10749, 18))

    private fun evening(vararg viewers: Viewer, pool: Pool = mixed) = TonightRules.refilled(Evening(viewers.toList(), EveningStep.Choosing), pool)

    private fun Evening.say(answer: Answer, pool: Pool = mixed, viewer: String = turn!!.id, title: String = current!!) = TonightRules.answered(this, pool, viewer, title, answer)

    private fun Evening.ranked(pool: Pool = mixed) = TonightRules.Ranking(this, pool).all.map { it.first }

    private fun PoolTitle.isOf(genre: Int) = genre in title.genres

    // Answers

    @Test
    fun `one No does not wipe out a genre, several do move it back`() {
        var evening = evening(viewer("Ann"))
        val comedies = mixed.titles.filter { it.isOf(35) }
        fun best() = evening.ranked().take(20).count { it.isOf(35) }
        val before = best()
        evening = evening.say(Answer.No, title = comedies[0].key)
        assertTrue(before >= 3, "$before")
        assertTrue(best() in 1..before, "after one No: ${best()} of $before")
        comedies.drop(1).take(3).forEach { evening = evening.say(Answer.No, title = it.key) }
        assertEquals(0, best(), "after four")
        // Still there, only later
        assertEquals(6, evening.ranked().count { it.isOf(35) })
    }

    @Test
    fun `a few answers change what comes next`() {
        val start = evening(viewer("Ann"))
        val (space, scary) = mixed.titles.filter { it.isOf(878) } to mixed.titles.filter { it.isOf(27) }
        val one = start.say(Answer.Yes, title = space[0].key)
        assertNotEquals(start.next, one.next)
        assertTrue(one.ranked().take(10).count { it.isOf(878) } > start.ranked().take(10).count { it.isOf(878) })
        val three = one.say(Answer.No, title = scary[0].key).say(Answer.Yes, title = space[1].key)
        assertTrue(three.ranked().take(8).count { it.isOf(878) } >= 6)
        assertTrue(three.ranked().take(20).count { it.isOf(27) } < start.ranked().take(20).count { it.isOf(27) })
        // Four different ones in a row are no rule, but next is not only more of the same
        assertEquals(4, three.next.toSet().size)
    }

    @Test
    fun `a Maybe says less than a Yes`() {
        val start = evening(viewer("Ann"))
        val space = mixed.titles.first { it.isOf(878) }
        fun rank(answer: Answer) = start.say(answer, title = space.key).let { TonightRules.Ranking(it, mixed).score(mixed.titles.last { title -> title.isOf(878) }) }
        assertTrue(rank(Answer.Yes) > rank(Answer.Maybe))
        assertTrue(rank(Answer.Maybe) > rank(Answer.No))
    }

    @Test
    fun `answers of one count less for the group than for them`() {
        val alone = evening(viewer("Ann"))
        val group = evening(viewer("Ann"), viewer("Ben"), viewer("Cleo"))
        val space = mixed.titles.filter { it.isOf(878) }
        fun moved(evening: Evening): Double {
            val title = space[5]
            return TonightRules.Ranking(evening.say(Answer.Yes, title = space[0].key, viewer = "Ann"), mixed).score(title) - TonightRules.Ranking(evening, mixed).score(title)
        }
        assertTrue(moved(alone) > moved(group) && moved(group) > 0)
    }

    @Test
    fun `undo brings the title and the order back`() {
        val start = evening(viewer("Ann"), viewer("Ben"))
        val one = start.say(Answer.Yes)
        assertEquals(start.current, one.current)
        val two = one.say(Answer.No)
        assertNotEquals(start.current, two.current)
        val back = TonightRules.undone(two, mixed)
        assertEquals(one.current, back.current)
        assertEquals("Ben", back.turn!!.id)
        assertEquals(one.next, back.next)
        assertEquals(start.next, TonightRules.undone(back, mixed).next)
        assertEquals(Evening(emptyList()), TonightRules.undone(Evening(emptyList()), mixed))
    }

    // Groups

    @Test
    fun `everybody is asked, someone else first each time, and one No is enough`() {
        var evening = evening(viewer("Ann"), viewer("Ben"), viewer("Cleo"))
        val first = evening.current!!
        assertEquals("Ann", evening.turn!!.id)
        evening = evening.say(Answer.Yes)
        assertEquals("Ben", evening.turn!!.id)
        evening = evening.say(Answer.Maybe)
        assertEquals(listOf(), evening.shortlist, "Cleo was not asked yet")
        evening = evening.say(Answer.Yes)
        assertEquals(listOf(first), evening.shortlist)
        assertFalse(evening.isAgreed(first))
        // The next title starts with Ben, whose No spares the others the question
        val second = evening.current!!
        assertEquals("Ben", evening.turn!!.id)
        evening = evening.say(Answer.No)
        assertNotEquals(second, evening.current)
        assertTrue(evening.isOut(second))
        assertEquals("Cleo", evening.turn!!.id)
        // Ann is quicker this time
        evening = TonightRules.calledOn(evening, "Ann")
        assertEquals("Ann", evening.turn!!.id)
        evening = evening.say(Answer.Yes)
        assertEquals("Cleo", evening.turn!!.id)
        // A phone can still say No to what was on the shortlist
        assertTrue(first !in evening.say(Answer.No, viewer = "Cleo", title = first).shortlist)
    }

    @Test
    fun `the least happy one counts more than the average`() {
        val funny = Wish(moods = setOf(Mood.Funny))
        val scary = Wish(moods = setOf(Mood.Scary))
        val both = some(1, 1, 35, 27)
        val pool = Pool(some(10, 5, 35) + some(20, 5, 27) + both)
        val evening = evening(viewer("Ann", funny), viewer("Ben", funny), viewer("Cleo", funny), viewer("Dan", scary), pool = pool)
        // Three of four would like a comedy more
        assertEquals(both.single().key, evening.current)
    }

    @Test
    fun `two opposite moods are said, and something comes closest`() {
        val ann = viewer("Ann", Wish(moods = setOf(Mood.Funny)))
        val ben = viewer("Ben", Wish(moods = setOf(Mood.Sad)))
        val conflict = TonightRules.conflicts(listOf(ann, ben)).single()
        assertEquals(listOf("Ann", "Ben"), listOf(conflict.viewer, conflict.other))
        assertEquals(Wish(moods = setOf(Mood.Funny)) to Wish(moods = setOf(Mood.Sad)), conflict.wants to conflict.instead)
        val evening = evening(ann, ben)
        assertTrue(TonightRules.isCompromise(conflict, mixed.title(evening.current)!!, emptyMap()))
        assertFalse(TonightRules.isCompromise(TonightRules.conflicts(listOf(ann, viewer("Ben", Wish(moods = setOf(Mood.Scary))))).single(), some(1, 1, 35, 27).single(), emptyMap()))
        assertNotNull(evening.current)
        assertEquals(4, evening.next.size)
        // What one gives up is told
        val shown = TonightRules.suggestion(evening, mixed, evening.current)!!
        assertTrue(shown.givesUp.values.any { it.isNotEmpty() })
        assertEquals(setOf("Ann", "Ben"), shown.gets.keys)
        val war = TonightRules.conflicts(listOf(viewer("Ann", Wish(genres = setOf(10752))), viewer("Ben", Wish(moods = setOf(Mood.Relaxing))))).single()
        assertEquals(Wish(genres = setOf(10752)) to Wish(moods = setOf(Mood.Relaxing)), war.wants to war.instead)
        // Wishes that go together are no conflict
        assertEquals(emptyList(), TonightRules.conflicts(listOf(ann, viewer("Cleo", Wish(moods = setOf(Mood.Romantic))))))
    }

    @Test
    fun `a wish for what another never watches is said`() {
        val conflicts = TonightRules.conflicts(listOf(viewer("Ann", Wish(moods = setOf(Mood.Scary))), viewer("Ben", never = HardNo(moods = setOf(Mood.Scary)))))
        assertEquals("Ann", conflicts.single().viewer)
        assertNull(conflicts.single().instead)
        val both = listOf(viewer("Ann", Wish(moods = setOf(Mood.Scary))), viewer("Ben", never = HardNo(moods = setOf(Mood.Scary))))
        assertTrue(evening(*both.toTypedArray()).ranked().none { it.isOf(27) })
        assertEquals(1, TonightRules.conflicts(listOf(viewer("A", Wish(length = WishLength.Long)), viewer("B", never = HardNo(overMinutes = 120)))).size)
        assertEquals(1, TonightRules.conflicts(listOf(viewer("A", Wish(years = 1980..1989)), viewer("B", never = HardNo(beforeYear = 1990)))).size)
    }

    @Test
    fun `hard no's hold whatever is answered`() {
        val pool = Pool(
            mixed.titles + some(101, 10, 35, minutes = 150) + some(121, 10, 35, minutes = null) + some(141, 10, 35, language = "fr") + some(161, 10, 35, keywords = setOf(Topic.Zombies.keywords.first())) +
                some(181, 10, 35, year = 1975) + some(201, 5, 35, movie = false, minutes = null),
        )
        val viewers = arrayOf(
            viewer("Ann", Wish(moods = setOf(Mood.Scary)), HardNo(overMinutes = 120)), viewer("Ben", never = HardNo(moods = setOf(Mood.Scary), languages = setOf("fr"))),
            viewer("Cleo", Wish(languages = setOf("fr")), HardNo(topics = setOf(Topic.Zombies), beforeYear = 1990)), viewer("Dan", never = HardNo(genres = setOf(10749))), viewer("Eve"),
        )
        repeat(20) { round ->
            val random = Random(round)
            var evening = evening(*viewers, pool = pool)
            while (evening.current != null) {
                (listOf(evening.current!!) + evening.next).map { pool.title(it)!! }.forEach { title ->
                    assertTrue(!title.isOf(27) && !title.isOf(10749) && title.title.language != "fr" && title.keywords.isEmpty() && title.title.title.year!! >= 1990, "$title")
                    // Of a show it is not known how long an episode is, which matters less
                    assertTrue(title.minutes?.let { it <= 120 } ?: !title.title.title.movie)
                }
                evening = evening.say(Answer.entries[random.nextInt(3)], pool)
            }
        }
    }

    @Test
    fun `five people find something, and each gets a turn to be first`() {
        val pool = Pool(mixed.titles + some(101, 6, 35, 878, 12) + some(111, 3, 35, 27))
        val wishes = listOf(Wish(moods = setOf(Mood.Funny)), Wish(genres = setOf(878)), Wish(moods = setOf(Mood.Funny), length = WishLength.Normal), Wish(), Wish(years = 2000..2009))
        var evening = evening(*wishes.mapIndexed { index, wish -> viewer("V$index", wish) }.toTypedArray(), pool = pool)
        // Funny and in space is most of what they asked for
        assertTrue(pool.title(evening.current)!!.let { it.isOf(35) && it.isOf(878) })
        val first = ArrayList<String>()
        repeat(10) {
            first += evening.turn!!.id
            val title = evening.current
            while (evening.current == title) evening = evening.say(Answer.Yes, pool)
        }
        assertEquals((0..9).map { "V${it % 5}" }, first)
        assertEquals(10, evening.shortlist.size)
        assertTrue(evening.shortlist.all(evening::isAgreed))
        assertEquals(TonightRules.MOST_VOTED, TonightRules.ballot(evening).size)
    }

    @Test
    fun `someone who says No to everything is noticed, and there still is an answer`() {
        var evening = evening(viewer("Ann"), viewer("Ben"))
        var count = 0
        while (evening.current != null) {
            if (count == 4) assertNull(TonightRules.refuses(evening))
            if (count == 5) assertEquals("Ben", TonightRules.refuses(evening)!!.id)
            val title = evening.current
            while (evening.current == title && title != null) evening = evening.say(if (evening.turn!!.id == "Ben") Answer.No else Answer.Yes)
            count++
        }
        assertEquals(mixed.titles.size, count)
        assertEquals(emptyList(), evening.shortlist)
        assertNull(evening.turn)
        // Nothing is left to pick
        assertEquals(evening, TonightRules.decided(evening, mixed))
        // Before that, the best of what was not refused is
        val early = evening(viewer("Ann"), viewer("Ben")).say(Answer.No)
        val picked = TonightRules.decided(early, mixed)
        assertEquals(EveningStep.Decided, picked.step)
        assertFalse(early.isOut(picked.chosen!!))
    }

    // The end

    private fun Evening.agree(title: String, vararg answers: Answer): Evening = viewers.zip(answers).fold(this) { evening, (viewer, answer) -> evening.say(answer, viewer = viewer.id, title = title) }

    @Test
    fun `the shortlist starts with what nobody has to put up with`() {
        val evening = evening(viewer("Ann"), viewer("Ben"), viewer("Cleo")).agree("movie:1", Answer.Yes, Answer.Yes, Answer.Maybe).agree("movie:2", Answer.Maybe, Answer.Maybe, Answer.Maybe)
            .agree("movie:3", Answer.Yes, Answer.Yes, Answer.Yes).agree("movie:4", Answer.Yes, Answer.Yes, Answer.No)
        assertEquals(listOf("movie:3", "movie:1", "movie:2"), evening.shortlist.filter { it != evening.current })
        assertEquals("movie:3", TonightRules.decided(evening, mixed).chosen)
    }

    @Test
    fun `a vote, a tie and none at all`() {
        val start = TonightRules.voting(evening(viewer("Ann"), viewer("Ben"), viewer("Cleo")).agree("movie:1", Answer.Yes, Answer.Yes, Answer.Yes).agree("movie:2", Answer.Maybe, Answer.Yes, Answer.Yes))
        assertEquals("Ann", start.turn!!.id)
        val one = TonightRules.voted(start, mixed, "Ann", "movie:2")
        assertEquals(EveningStep.Voting, one.step)
        assertEquals("Ben", one.turn!!.id)
        assertEquals("movie:2", TonightRules.voted(TonightRules.voted(one, mixed, "Ben", "movie:2"), mixed, "Cleo", "movie:1").chosen)
        // One each: what everybody said Yes to
        assertEquals("movie:1", TonightRules.voted(TonightRules.voted(one, mixed, "Ben", "movie:1"), mixed, "Cleo", null).chosen)
        val none = listOf("Ann", "Ben", "Cleo").fold(start) { evening, viewer -> TonightRules.voted(evening, mixed, viewer, null) }
        assertEquals("movie:1" to EveningStep.Decided, none.chosen to none.step)
    }

    // Data

    @Test
    fun `an evening survives being sent, and says nothing about what was watched`() {
        val pool = Pool(mixed.titles.map { it.copy(liking = mapOf("Ann" to 0.93), because = "A Secret Film") })
        val evening = evening(
            viewer("Ann", Wish(true, setOf(Mood.Funny), minutes = 0..100, years = 1990..1999, languages = setOf("fr"), words = listOf("bees"), like = "Amélie"), HardNo(setOf(27), setOf(Mood.Scary), setOf(Topic.Violence), setOf("de"), 120, 1990)),
            viewer("Ben", Wish(length = WishLength.Short)), pool = pool,
        ).say(Answer.Maybe, pool)
        val text = mapper.writeValueAsString(evening)
        assertEquals(evening, mapper.readValue<Evening>(text))
        val shown = mapper.writeValueAsString(TonightRules.suggestion(evening, pool, evening.current))
        for (sent in listOf(text, shown)) assertTrue("Secret" !in sent && "0.93" !in sent, sent)
        // Alone there is nobody to keep it from
        assertEquals("A Secret Film", TonightRules.suggestion(evening(viewer("Ann"), pool = pool), pool, "movie:1")!!.because)
    }

    @Test
    fun `what is typed as not wanted is read`() {
        fun read(text: String) = HardNo.read(text, 2026)
        assertEquals(setOf("fr"), read("French").first.languages)
        assertEquals(setOf(Topic.Zombies), read("zombies").first.topics)
        assertEquals(HardNo.LONG, read("too long").first.overMinutes)
        assertEquals(120, read("over 2 hours").first.overMinutes)
        assertEquals(HardNo.OLD, read("too old").first.beforeYear)
        assertEquals(2000, read("before 2000").first.beforeYear)
        assertTrue(Mood.Scary in read("scary").first.moods || 27 in read("scary").first.genres)
        assertEquals(HardNo() to listOf("zorgblatt"), read("zorgblatt"))
        assertEquals(HardNo(overMinutes = 90, beforeYear = 2000), HardNo(overMinutes = 90, beforeYear = 1990) + HardNo(overMinutes = 120, beforeYear = 2000))
    }

    @Test
    fun `initials tell everybody apart`() {
        assertEquals(mapOf("Ann" to "A", "Max" to "Ma", "mia" to "Mi", "小明" to "小"), TonightRules.initials(listOf("Ann", "Max", "mia", "小明").map { viewer(it) }))
    }
}
