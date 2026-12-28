package com.lagradost.cloudstream4.desktop.player

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream4.desktop.data.SavedSource

/**
 * How long the movie or episode should be. Some links answer with a clip of a few seconds saying the video was
 * removed, which must not be taken for the video.
 */
data class ExpectedLength(
    val type: TvType? = null,
    val isEpisode: Boolean = false,
    /** What the extension says, null if it does not */
    val runtimeMs: Long? = null,
    /** The length of the video that played last time, null if it never did */
    val storedMs: Long? = null,
) {
    /** Videos shorter than this are not the real one, 0 accepts any length */
    val minimumMs: Long
        get() {
            if (type == TvType.Live) return 0
            val hasFloor = if (type == null) isEpisode else type in longTypes
            // A minute or less for a movie or episode is a placeholder stored earlier, or a runtime in the wrong unit
            val known = listOfNotNull(runtimeMs, storedMs).filter { it >= if (hasFloor) FLOOR_MS else 1_000 }.maxOrNull()
                ?: return if (hasFloor) FLOOR_MS else 0
            // Runtimes are often rough (a whole season's, a TV slot with its ads), so only far shorter videos are refused
            return maxOf(known / 10, minOf(FLOOR_MS, known / 2)).coerceAtMost(HIGHEST_MINIMUM_MS)
        }

    /** False when the length is not known, as for live streams */
    fun isTooShort(lengthMs: Long): Boolean = lengthMs in 1 until minimumMs

    private companion object {
        const val FLOOR_MS = 60_000L
        const val HIGHEST_MINIMUM_MS = 5 * 60_000L
        val longTypes = setOf(
            TvType.Movie, TvType.AnimeMovie, TvType.TvSeries, TvType.Cartoon, TvType.Anime, TvType.OVA,
            TvType.AsianDrama, TvType.Documentary,
        )
    }
}

/**
 * Where the user is in the movie or episode, kept while links are tried one after another. Failed links and
 * placeholders have clocks of their own, which say nothing about it.
 */
class ResumePlace(storedMs: Long) {
    var positionMs: Long = storedMs.coerceAtLeast(0)
        private set

    /** The current link got to the place, its clock is followed from then on */
    private var arrived = false

    /** Where the clock was when it first showed a time well past the place, null if it does not */
    private var pastSinceMs: Long? = null

    /** Another link opens, returns where it should start */
    fun opened(): Long {
        arrived = false
        pastSinceMs = null
        return positionMs
    }

    /**
     * The real video is at [timeMs]. A link that starts over from 0 instead of the place does not lose it, nor does
     * the clock right after a seek, which still shows the time before it.
     */
    fun watched(timeMs: Long) {
        if (!arrived) {
            val isPast = timeMs > positionMs + PAST_MS
            if (!isPast) pastSinceMs = null
            else if (pastSinceMs == null) pastSinceMs = timeMs
            // A video that goes on playing there really is further
            val staysPast = pastSinceMs?.let { timeMs - it > 5_000 } == true
            arrived = staysPast || (!isPast && timeMs >= positionMs - BEFORE_MS)
        }
        if (arrived) positionMs = timeMs
    }

    /** The user moved to [timeMs] in the real video */
    fun sought(timeMs: Long) {
        positionMs = timeMs.coerceAtLeast(0)
        opened()
    }

    private companion object {
        /** Videos start at the picture they can start from, a little before the time asked for */
        const val BEFORE_MS = 10_000L
        const val PAST_MS = 30_000L
    }
}

/**
 * Decides which link plays. The preference order is the source used last time, then [links] as they are sorted.
 * What is known about each link only moves it between groups, the order within a group stays.
 */
data class LinkPicker(
    /** Best quality first */
    val links: List<ExtractorLink>,
    val expected: ExpectedLength = ExpectedLength(),
    val remembered: SavedSource? = null,
    /** Links above this height are only used when nothing else works, 0 is no limit */
    val maxQuality: Int = 0,
    /** What the checks found, by url */
    val health: Map<String, LinkHealth> = emptyMap(),
    /** Urls that did not play */
    val failed: Set<String> = emptySet(),
    /** Urls that played something too short to be the video, with its length */
    val placeholders: Map<String, Long> = emptyMap(),
    /** If an AV1 link goes before others of its resolution, and not after those the chip decodes, see [ChipFormats] */
    val av1First: Boolean = false,
    /** Urls whose video is too much for this computer, for when nothing else works */
    val heavy: Set<String> = emptySet(),
) {
    fun withinLimit(quality: Int): Boolean = maxQuality <= 0 || quality <= maxQuality

    /** The links not tried yet, in the order the user would want them, whether they work or not */
    val candidates: List<ExtractorLink> by lazy {
        ChipFormats.first(links, av1First = av1First).filter { it.url !in failed && it.url !in placeholders }.sortedWith(
            compareBy({ !withinLimit(it.quality) }, { it.url in heavy }, {
                when {
                    remembered == null -> 0
                    remembered.matches(it) -> 0
                    it.source == remembered.source && it.name == remembered.name -> 1
                    else -> 2
                }
            }),
        )
    }

    /** How long the video of [link] is when that is too short, null if it is not or nobody knows */
    private fun placeholderLength(link: ExtractorLink): Long? = placeholders[link.url]
        ?: health[link.url]?.takeIf { !it.live }?.durationMs?.takeIf(expected::isTooShort)

    fun works(link: ExtractorLink): Boolean =
        health[link.url]?.status == LinkStatus.Works && placeholderLength(link) == null

    private fun isPending(link: ExtractorLink) = health[link.url] == null

    /**
     * [candidates] with the ones known to work first and the dead ones last. Dead ones are kept, some hosts refuse
     * the check and play anyway. Placeholders are left out.
     */
    val ranked: List<ExtractorLink> by lazy {
        candidates.filter { placeholderLength(it) == null }.sortedBy {
            val limit = if (withinLimit(it.quality)) 0 else 2
            when {
                health[it.url]?.status == LinkStatus.Dead -> 4
                // One that plays badly is no reason not to try the others first
                health[it.url]?.status == LinkStatus.Works && it.url !in heavy -> limit
                else -> limit + 1
            }
        }
    }

    /**
     * What to go on with when AV1 of [link] is too much: the best resolution up to its own, there one the chip decodes before
     * one that does not say what it is. Null if there is none.
     */
    fun easierThan(link: ExtractorLink): ExtractorLink? = ranked.filter {
        val easy = ChipFormats.onChip(it.name, it.url)
        it.url != link.url && it.url !in heavy && health[it.url]?.status != LinkStatus.Dead && easy != false &&
            if (link.isSized()) it.isSized() && it.quality <= link.quality else easy == true
    }.minWithOrNull(compareBy({ -it.quality }, { ChipFormats.onChip(it.name, it.url) != true }, { !works(it) }))

    private fun ExtractorLink.isSized() = quality > 0 && quality != Qualities.Unknown.value

    /** For when nothing else is left: the longest of the placeholders, the preferred one when they are about as long */
    val bestPlaceholder: ExtractorLink? by lazy {
        val short = copy(placeholders = emptyMap()).candidates.mapNotNull { link -> placeholderLength(link)?.let { link to it } }
        val longest = short.maxOfOrNull { it.second } ?: 0
        short.firstOrNull { it.second >= longest * 0.8 }?.first
    }

    /**
     * The link to play now, null to wait for more links or checks (or when [ranked] is empty).
     * While [loading], only a link that later ones cannot beat. While [patient], links that come before the one
     * known to work are given a moment to answer. Once it [waited] long enough for better ones, any link known to work.
     */
    fun choose(loading: Boolean, patient: Boolean, waited: Boolean = false): ExtractorLink? {
        val best = ranked.firstOrNull() ?: return null
        if (loading && waited && works(best) && withinLimit(best.quality)) return best
        if (loading) {
            if (remembered != null && withinLimit(remembered.quality)) {
                return best.takeIf {
                    remembered.matches(it) && health[it.url]?.status != LinkStatus.Dead && !(patient && isPending(it))
                }
            }
            val highest = if (maxQuality > 0) maxQuality else HIGHEST_QUALITY
            if (!works(best) || best.quality < highest || !withinLimit(best.quality)) return null
        } else if (!patient) return best
        val before = if (works(best)) candidates.takeWhile { it !== best } else candidates
        return best.takeIf { before.none(::isPending) }
    }

    /**
     * The links worth checking: from the start of [candidates] until [WANTED] of them work. Checks can use up links
     * that only work once, so the rest is left alone.
     */
    fun toCheck(playing: String?): List<ExtractorLink> {
        var working = 0
        return candidates.takeWhile { link ->
            (working < WANTED).also { if (works(link) && link.url != playing) working++ }
        }.filter { isPending(it) && it.url != playing && !it.url.startsWith("file:") }
    }

    /** How long [playing] may take to start: less when another link is known to work */
    fun startPatienceSeconds(playing: ExtractorLink?): Int = when {
        ranked.none { it.url != playing?.url && works(it) } -> 20
        playing != null && works(playing) -> 12
        else -> 8
    }

    private companion object {
        const val WANTED = 3
        const val HIGHEST_QUALITY = 2160
    }
}
