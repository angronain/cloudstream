package com.lagradost.cloudstream4.desktop

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream4.desktop.data.SavedSource
import com.lagradost.cloudstream4.desktop.player.ExpectedLength
import com.lagradost.cloudstream4.desktop.player.LinkHealth
import com.lagradost.cloudstream4.desktop.player.LinkPicker
import com.lagradost.cloudstream4.desktop.player.LinkStatus
import com.lagradost.cloudstream4.desktop.player.ResumePlace
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val SECOND = 1_000L
private const val MINUTE = 60_000L

class ExpectedLengthTest {
    @Test
    fun placeholderIsRefusedForMoviesAndEpisodes() {
        assertTrue(ExpectedLength(TvType.Movie).isTooShort(15 * SECOND))
        assertTrue(ExpectedLength(TvType.TvSeries, isEpisode = true).isTooShort(15 * SECOND))
        assertTrue(ExpectedLength(null, isEpisode = true).isTooShort(15 * SECOND))
        assertTrue(ExpectedLength(TvType.Movie, runtimeMs = 99 * MINUTE).isTooShort(2 * MINUTE))
    }

    @Test
    fun realVideosPass() {
        assertFalse(ExpectedLength(TvType.Movie).isTooShort(95 * MINUTE))
        // Short anime, with a rough runtime from the extension
        assertFalse(ExpectedLength(TvType.Anime, true).isTooShort(3 * MINUTE))
        assertFalse(ExpectedLength(TvType.Anime, true, runtimeMs = 24 * MINUTE).isTooShort(3 * MINUTE))
        // The runtime of the whole season
        assertFalse(ExpectedLength(TvType.Anime, true, runtimeMs = 12 * 24 * MINUTE).isTooShort(24 * MINUTE))
        assertFalse(ExpectedLength(TvType.Movie, runtimeMs = 90 * SECOND).isTooShort(80 * SECOND))
    }

    @Test
    fun unknownLengthsLiveAndClipsPass() {
        assertFalse(ExpectedLength(TvType.Movie, runtimeMs = 99 * MINUTE).isTooShort(0))
        assertFalse(ExpectedLength(TvType.Live, storedMs = 99 * MINUTE).isTooShort(15 * SECOND))
        assertFalse(ExpectedLength(TvType.Video).isTooShort(15 * SECOND))
        assertFalse(ExpectedLength(null).isTooShort(15 * SECOND))
    }

    @Test
    fun storedLengthCountsUnlessItIsThePlaceholdersOwn() {
        assertTrue(ExpectedLength(TvType.Video, storedMs = 40 * MINUTE).isTooShort(15 * SECOND))
        assertTrue(ExpectedLength(TvType.Movie, storedMs = 15 * SECOND).isTooShort(15 * SECOND))
        // A runtime given in minutes where seconds are expected
        assertTrue(ExpectedLength(TvType.TvSeries, true, runtimeMs = 24 * SECOND).isTooShort(15 * SECOND))
    }
}

class ResumePlaceTest {
    @Test
    fun failedLinksKeepTheStoredPlace() {
        val place = ResumePlace(90 * SECOND)
        // Links that fail and placeholders never call watched
        assertEquals(90 * SECOND, place.opened())
        assertEquals(90 * SECOND, place.opened())
    }

    @Test
    fun followsTheVideoOnceThere() {
        val place = ResumePlace(90 * SECOND)
        place.opened()
        place.watched(88 * SECOND)
        place.watched(100 * SECOND)
        assertEquals(100 * SECOND, place.opened())
    }

    @Test
    fun aLinkThatStartsOverDoesNotLoseThePlace() {
        val place = ResumePlace(90 * SECOND)
        place.opened()
        for (second in 0L..40L) place.watched(second * SECOND)
        assertEquals(90 * SECOND, place.opened())
    }

    @Test
    fun seeksCountBothWaysEvenWithALateClock() {
        val place = ResumePlace(600 * SECOND)
        place.opened()
        place.watched(600 * SECOND)
        place.sought(3000 * SECOND)
        place.watched(601 * SECOND)
        assertEquals(3000 * SECOND, place.positionMs)
        place.watched(3001 * SECOND)
        place.sought(20 * SECOND)
        place.watched(3002 * SECOND)
        assertEquals(20 * SECOND, place.opened())
        place.watched(21 * SECOND)
        assertEquals(21 * SECOND, place.positionMs)
    }

    @Test
    fun aSeekThatLandsFarPastIsFollowed() {
        val place = ResumePlace(0)
        place.sought(100 * SECOND)
        for (second in 140L..150L) place.watched(second * SECOND)
        assertEquals(150 * SECOND, place.positionMs)
    }
}

class LinkPickerTest {
    private fun link(name: String, quality: Int): ExtractorLink = runBlocking {
        newExtractorLink("Source $name", name, "https://example.com/$name", ExtractorLinkType.VIDEO) { this.quality = quality }
    }

    private val a = link("a", 2160)
    private val b = link("b", 1080)
    private val c = link("c", 1080)
    private val d = link("d", 720)
    private val movie = ExpectedLength(TvType.Movie)
    private val works = LinkHealth(LinkStatus.Works)
    private val dead = LinkHealth(LinkStatus.Dead)
    private val slow = LinkHealth(LinkStatus.Unknown)
    private val dummy = LinkHealth(LinkStatus.Works, durationMs = 15 * SECOND)
    private val picker = LinkPicker(listOf(a, b, c, d), movie)

    private fun health(vararg results: Pair<ExtractorLink, LinkHealth>) = results.associate { it.first.url to it.second }

    @Test
    fun workingFirstDeadLast() {
        val ranked = picker.copy(health = health(a to dead, b to slow, c to works, d to works)).ranked
        assertEquals(listOf(c, d, b, a), ranked)
    }

    @Test
    fun rememberedSourceFirst() {
        val saved = SavedSource.from(c)
        assertEquals(listOf(c, a, b, d), picker.copy(remembered = saved).ranked)
        assertEquals(c, picker.copy(remembered = saved, maxQuality = 1080).ranked.first())
        // Above the limit it does not win
        assertEquals(listOf(b, c, d, a), picker.copy(remembered = SavedSource.from(a), maxQuality = 1080).ranked)
    }

    @Test
    fun qualityLimit() {
        val limited = picker.copy(maxQuality = 720)
        assertEquals(listOf(d, a, b, c), limited.ranked)
        // Above the limit only once nothing within it may work
        assertEquals(listOf(d, b, a, c), limited.copy(health = health(d to slow, b to works)).ranked)
        assertEquals(b, limited.copy(health = health(d to dead, b to works)).ranked.first())
        val unknown = link("unknown", 0)
        assertTrue(LinkPicker(listOf(a, unknown), movie, maxQuality = 480).ranked.first() === unknown)
    }

    @Test
    fun failedAndPlaceholdersAreSkipped() {
        val tried = picker.copy(failed = setOf(a.url), placeholders = mapOf(b.url to 15 * SECOND), health = health(c to dummy))
        assertEquals(listOf(d), tried.ranked)
    }

    @Test
    fun bestPlaceholderIsTheLongest() {
        val short = picker.copy(placeholders = mapOf(a.url to 15 * SECOND, b.url to 50 * SECOND, c.url to 51 * SECOND), failed = setOf(d.url))
        assertTrue(short.ranked.isEmpty())
        assertEquals(b, short.bestPlaceholder)
        assertNull(picker.bestPlaceholder)
    }

    @Test
    fun aLiveStreamIsNeverAPlaceholder() {
        assertEquals(a, picker.copy(health = health(a to dummy.copy(live = true))).ranked.first())
    }

    @Test
    fun startsAsSoonAsThePreferredWorkingLinkIsKnown() {
        // c and d are not answered yet, they come after b anyway
        assertEquals(b, picker.copy(health = health(a to dead, b to works)).choose(loading = false, patient = true))
        // a may still turn out to work
        val waiting = picker.copy(health = health(b to works))
        assertNull(waiting.choose(loading = false, patient = true))
        assertEquals(b, waiting.choose(loading = false, patient = false))
        // Nothing is known, the first link is tried once the wait is over
        assertNull(picker.choose(loading = false, patient = true))
        assertEquals(a, picker.choose(loading = false, patient = false))
    }

    @Test
    fun whileLoadingOnlyALinkThatCannotBeBeaten() {
        assertEquals(a, picker.copy(health = health(a to works)).choose(loading = true, patient = false))
        assertNull(picker.copy(health = health(a to dead, b to works)).choose(loading = true, patient = false))
        assertEquals(b, picker.copy(health = health(b to works), maxQuality = 1080).choose(loading = true, patient = false))
        // The source from last time may still come
        val other = SavedSource("Other", "Other", "", quality = 1080)
        assertNull(picker.copy(health = health(a to works), remembered = other).choose(loading = true, patient = false))
        // It came, but its check has a moment to answer
        val same = picker.copy(remembered = SavedSource.from(c))
        assertNull(same.choose(loading = true, patient = true))
        assertEquals(c, same.choose(loading = true, patient = false))
        assertEquals(c, same.copy(health = health(c to works)).choose(loading = true, patient = true))
        assertNull(same.copy(health = health(c to dead)).choose(loading = true, patient = false))
    }

    @Test
    fun aLongSearchDoesNotDelayALinkThatWorks() {
        val lower = picker.copy(health = health(a to dead, b to works))
        assertNull(lower.choose(loading = true, patient = false, waited = false))
        assertEquals(b, lower.choose(loading = true, patient = false, waited = true))
        // Also when the source from last time did not come
        val other = SavedSource("Other", "Other", "", quality = 1080)
        assertEquals(b, lower.copy(remembered = other).choose(loading = true, patient = false, waited = true))
        // Nothing is known to work yet, or only above the quality limit
        assertNull(picker.choose(loading = true, patient = false, waited = true))
        assertNull(picker.copy(health = health(a to works, b to dead, c to dead), maxQuality = 1080).choose(loading = true, patient = false, waited = true))
    }

    @Test
    fun checksOnlyAsManyAsNeeded() {
        val links = (1..10).map { link("$it", 1080) }
        val many = LinkPicker(links, movie)
        assertEquals(links, many.toCheck(null))
        val known = health(links[0] to works, links[1] to dead, links[2] to works, links[4] to works)
        assertEquals(listOf(links[3]), many.copy(health = known).toCheck(null))
        // The one playing is neither checked nor counted
        assertFalse(links[0] in many.toCheck(links[0].url))
    }

    @Test
    fun waitsLessWhenAnotherLinkWorks() {
        assertEquals(20, picker.startPatienceSeconds(a))
        assertEquals(20, picker.copy(health = health(a to works)).startPatienceSeconds(a))
        assertEquals(8, picker.copy(health = health(b to works)).startPatienceSeconds(a))
        assertEquals(12, picker.copy(health = health(a to works, b to works)).startPatienceSeconds(a))
        assertEquals(20, picker.copy(health = health(b to dummy)).startPatienceSeconds(a))
    }

    private val av1 = link("AV1", 2160)
    private val hevc = link("x265", 2160)
    private val lower = link("x264", 1080)

    @Test
    fun whatWasPickedGoesBeforeAv1() {
        val links = LinkPicker(listOf(hevc, av1, lower), movie, av1First = true)
        assertEquals(listOf(av1, hevc, lower), links.ranked)
        assertEquals(hevc, links.copy(remembered = SavedSource.from(hevc)).ranked.first())
        assertEquals(lower, links.copy(maxQuality = 1080).ranked.first())
    }

    @Test
    fun anEasierLinkInPlaceOfAv1() {
        val links = LinkPicker(listOf(av1, a, hevc, lower), movie, av1First = true)
        assertEquals(hevc, links.easierThan(av1))
        // One that does not say what it is may be easier too
        assertEquals(a, links.copy(health = health(hevc to dead)).easierThan(av1))
        assertEquals(lower, links.copy(failed = setOf(hevc.url, a.url)).easierThan(av1))
        // Never more than it was, never another AV1
        assertNull(LinkPicker(listOf(av1, link("AV1 2", 1080)), movie).easierThan(av1))
        assertNull(LinkPicker(listOf(link("AV1 3", 1080), hevc), movie).let { it.easierThan(it.links[0]) })
        // Goes last then, but is still there
        assertEquals(av1, links.copy(heavy = setOf(av1.url)).ranked.last())
        // Also when it is the only one known to work, or the only one in its resolution
        assertEquals(av1, links.copy(heavy = setOf(av1.url), health = health(av1 to works)).ranked.last())
        assertEquals(lower, LinkPicker(listOf(av1, lower), movie, av1First = true, heavy = setOf(av1.url)).choose(loading = false, patient = false))
    }
}
