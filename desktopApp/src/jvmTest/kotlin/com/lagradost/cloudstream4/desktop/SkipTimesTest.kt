package com.lagradost.cloudstream4.desktop

import com.lagradost.cloudstream3.utils.videoskip.SkipType
import com.lagradost.cloudstream4.desktop.data.TmdbTitle
import com.lagradost.cloudstream4.desktop.ui.AniSkip
import com.lagradost.cloudstream4.desktop.ui.AutoSkip
import com.lagradost.cloudstream4.desktop.ui.SkipStamp
import com.lagradost.cloudstream4.desktop.ui.SkipTimes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SkipTimesTest {
    private val minute = 60_000L
    private val length = 48 * minute

    // Answers of the live services for Breaking Bad S1E2 and Stranger Things S1E3
    private val theIntroDb = """{"tvdb_id":81189,"type":"tv","season":1,"episode":2,"intro":[{"start_ms":314499,"end_ms":331126}],"credits":[{"start_ms":2848809,"end_ms":null}]}"""
    private val emptyRecap = """{"type":"tv","intro":[{"start_ms":121488,"end_ms":174786}],"recap":[{"start_ms":0,"end_ms":0}],"credits":[{"start_ms":2982450,"end_ms":null}]}"""
    private val introDb = """{"imdb_id":"tt0903747","intro":{"start_sec":314.5,"start_ms":314500,"end_ms":331000,"confidence":1},"recap":null,"outro":{"start_ms":2843000,"end_ms":2901000},"post_credits":null}"""

    @Test
    fun readsTheIntroDb() = assertEquals(
        listOf(SkipStamp(314_499, 331_126, SkipType.Intro), SkipStamp(2_848_809, 2_900_000, SkipType.Credits)),
        SkipTimes.parseTheIntroDb(theIntroDb, 2_900_000),
    )

    @Test
    fun anIntroWithoutStartBeginsWithTheVideoAndOneWithoutEndIsLeftOut() {
        assertEquals(listOf(SkipStamp(0, 11_301, SkipType.Intro)), SkipTimes.parseTheIntroDb("""{"intro":[{"start_ms":null,"end_ms":11301}]}""", length))
        assertEquals(emptyList(), SkipTimes.parseTheIntroDb("""{"intro":[{"start_ms":5000,"end_ms":null}]}""", length))
    }

    @Test
    fun readsIntroDb() {
        assertEquals(
            listOf(SkipStamp(314_500, 331_000, SkipType.Intro), SkipStamp(2_843_000, 2_901_000, SkipType.Credits)),
            SkipTimes.parseIntroDb(introDb),
        )
        assertEquals(emptyList(), SkipTimes.parseIntroDb("""{"intro":null,"recap":null,"outro":null}"""))
    }

    @Test
    fun readsAniSkip() = assertEquals(
        listOf(SkipStamp(90_500, 180_000, SkipType.Opening), SkipStamp(1_300_000, 1_390_000, SkipType.MixedEnding)),
        AniSkip.parse("""{"found":true,"results":[{"interval":{"startTime":90.5,"endTime":180},"skipType":"op"},{"interval":{"startTime":1300,"endTime":1390},"skipType":"mixed-ed"},{"interval":{"startTime":1,"endTime":2},"skipType":"new"}]}"""),
    )

    @Test
    fun dropsEmptyAndReversedParts() {
        val stamps = SkipTimes.usable(SkipTimes.parseTheIntroDb(emptyRecap, 3_050_000), 3_050_000)
        assertEquals(listOf(SkipType.Intro, SkipType.Credits), stamps.map { it.type })
        assertEquals(emptyList(), SkipTimes.usable(listOf(SkipStamp(60_000, 30_000, SkipType.Intro)), length))
    }

    @Test
    fun dropsPartsOfAStrangeLengthOrPlace() {
        assertEquals(emptyList(), SkipTimes.usable(listOf(SkipStamp(0, 10 * minute, SkipType.Intro)), length))
        assertEquals(emptyList(), SkipTimes.usable(listOf(SkipStamp(40 * minute, 41 * minute, SkipType.Intro)), length))
        assertEquals(emptyList(), SkipTimes.usable(listOf(SkipStamp(5 * minute, 6 * minute, SkipType.Credits)), length))
    }

    @Test
    fun givesNothingForAVideoMuchShorterThanTheEpisode() {
        val stamps = listOf(SkipStamp(30_000, minute, SkipType.Intro), SkipStamp(45 * minute, 47 * minute, SkipType.Credits))
        assertEquals(stamps, SkipTimes.usable(stamps, length))
        // The credits would start after the end
        assertEquals(emptyList(), SkipTimes.usable(stamps, 20 * minute))
        // Only the usual length says so
        assertEquals(emptyList(), SkipTimes.usable(stamps.take(1), 20 * minute, usualLengthMs = 45 * minute))
        assertEquals(stamps.take(1), SkipTimes.usable(stamps.take(1), 40 * minute, usualLengthMs = 45 * minute))
        assertEquals(emptyList(), SkipTimes.usable(stamps, 0))
    }

    @Test
    fun creditsEndingAFewSecondsLateAreCutToTheVideo() = assertEquals(
        listOf(SkipStamp(45 * minute, length, SkipType.Credits)),
        SkipTimes.usable(listOf(SkipStamp(45 * minute, length + 4_000, SkipType.Credits)), length),
    )

    @Test
    fun theSecondSourceOnlyFillsInWhatTheFirstMisses() {
        val credits = SkipStamp(45 * minute, 47 * minute, SkipType.Credits)
        val intro = SkipStamp(0, minute, SkipType.Intro)
        assertEquals(listOf(intro, credits), SkipTimes.combine(listOf(credits), listOf(intro, credits.copy(startMs = 44 * minute))))
    }

    @Test
    fun anotherShowIsNotTakenForThisOne() {
        fun show(name: String, year: Int?) = TmdbTitle(1, false, name, year)
        assertTrue(SkipTimes.isSameShow("The Office", null, show("The Office", 2005)))
        assertFalse(SkipTimes.isSameShow("The Office", null, show("The Office Tapes", 2005)))
        assertTrue(SkipTimes.isSameShow("Money Heist", 2017, show("La Casa de Papel", 2017)))
        assertFalse(SkipTimes.isSameShow("The Office", 2001, show("The Office", 2005)))
    }

    @Test
    fun skipsAnIntroOnceAndNotAgainWhenGoingBack() {
        val intro = SkipStamp(30_000, 90_000, SkipType.Intro)
        val auto = AutoSkip()
        assertNull(auto.next(listOf(intro), 10_000))
        assertEquals(intro, auto.next(listOf(intro), 30_000))
        assertNull(auto.next(listOf(intro), 30_500))
        assertNull(auto.next(listOf(intro), 45_000))
        // The same intro as seen by another source of the episode
        assertNull(auto.next(listOf(SkipStamp(31_000, 91_000, SkipType.Intro)), 45_000))
    }

    @Test
    fun skipsRecapAndIntroOneAfterTheOther() {
        val stamps = listOf(SkipStamp(0, 60_000, SkipType.Recap), SkipStamp(60_000, 90_000, SkipType.Opening))
        val auto = AutoSkip()
        assertEquals(stamps[0], auto.next(stamps, 0))
        assertEquals(stamps[1], auto.next(stamps, 60_000))
    }

    @Test
    fun leavesCreditsPreviewsAndMixedOpeningsToTheUser() = listOf(
        SkipType.Credits, SkipType.Ending, SkipType.MixedEnding, SkipType.Preview, SkipType.MixedOpening,
    ).forEach { assertNull(AutoSkip().next(listOf(SkipStamp(0, 60_000, it)), 10_000)) }

    @Test
    fun anIntroSkippedWithTheButtonIsNotSkippedAgain() {
        val intro = SkipStamp(0, 60_000, SkipType.Intro)
        assertNull(AutoSkip().apply { skippedByHand(intro) }.next(listOf(intro), 5_000))
    }
}
