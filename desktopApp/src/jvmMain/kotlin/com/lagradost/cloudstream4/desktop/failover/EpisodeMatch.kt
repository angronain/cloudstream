package com.lagradost.cloudstream4.desktop.failover

import com.lagradost.cloudstream4.desktop.data.TitleMatch
import java.util.IdentityHashMap
import kotlin.math.abs

/**
 * Finds an episode in another site's list of the same show. Sites cut long shows into seasons differently, or count
 * through all of them, so the same number can be another episode.
 */
object EpisodeMatch {
    class Found(val episode: EpisodeFacts, val sure: Boolean)

    /** Where the episodes of one page are, by season and counted from the start of the show */
    private class Numbering(episodes: List<EpisodeFacts>, pageSeason: Int?) {
        class Place(val season: Int, val number: Int, val overall: Int?)

        private val places = IdentityHashMap<EpisodeFacts, Place>()
        private val sizes = HashMap<Int, Int>()
        private val before = HashMap<Int, Int>()

        /** All episodes together, null when seasons are missing */
        val total: Int?

        init {
            val numbered = episodes.filter { it.number != null && it.season != 0 }
            val seasons = numbered.mapNotNull { it.season }.distinct()
            // A page about one season, which may call it its first
            val only = pageSeason?.takeIf { seasons.isEmpty() || seasons.singleOrNull().let { it == 1 || it == pageSeason } }
            var past: Int? = 0
            var expected = 1
            numbered.groupBy { only ?: it.season ?: 1 }.toSortedMap().forEach { (season, list) ->
                if (season != expected) past = null
                val first = list.minOf { it.number!! }
                // The second season starts at 13 after a first one of 12
                val shift = past?.takeIf { it > 0 && first == it + 1 } ?: 0
                past?.let { before[season] = it }
                list.forEach { places[it] = Place(season, it.number!! - shift, past?.plus(it.number - shift)) }
                sizes[season] = list.maxOf { it.number!! } - shift
                past = past?.plus(sizes.getValue(season))
                expected = season + 1
            }
            total = past
        }

        fun place(episode: EpisodeFacts): Place? = places[episode]
        fun at(season: Int, number: Int) = places.entries.filter { it.value.season == season && it.value.number == number }.map { it.key }
        fun overall(number: Int) = places.entries.filter { it.value.overall == number }.map { it.key }
        fun before(season: Int): Int? = before[season]
        fun size(season: Int): Int? = sizes[season]
    }

    /**
     * [own] is the list [wanted] is from, [ownSeason] and [foundSeason] the season each whole page is about. Null when
     * the other site does not have the episode.
     */
    fun find(
        wanted: EpisodeFacts, own: List<EpisodeFacts>, ownSeason: Int?, found: List<EpisodeFacts>, foundSeason: Int?, anime: Boolean,
    ): Found? {
        val named = wanted.realName?.let { name -> found.filter { other -> other.realName?.let { TitleMatch.sameName(it, name) } == true } }?.singleOrNull()
        // Specials are in another order everywhere, only their name says which is which
        if (wanted.number == null || wanted.season == 0) return named?.let { Found(it, sure = isTelling(it)) }

        val list = own.firstOrNull { it == wanted }?.let { own } ?: listOf(wanted)
        val from = Numbering(list, ownSeason)
        val to = Numbering(found, foundSeason)
        val place = from.place(list.first { it == wanted }) ?: return null
        val direct = to.at(place.season, place.number)
        val overall = place.overall?.let(to::overall).orEmpty()

        val pick: List<EpisodeFacts>
        var sure: Boolean
        when {
            direct.isNotEmpty() && seasonsAlike(from, to, place.season, anime) -> {
                pick = direct
                sure = true
            }
            // Cut into other seasons, but the same episodes all in all
            overall.isNotEmpty() -> {
                pick = overall
                val a = from.total
                val b = to.total
                sure = a != null && b != null && abs(a - b) <= 2 || named != null && named in overall
            }
            direct.isNotEmpty() -> {
                pick = direct
                sure = named != null && named in direct
            }
            else -> return named?.let { Found(it, sure = isTelling(it)) }
        }
        // The same episode twice, as in two versions
        val best = named?.takeIf { it in pick } ?: pick.first()
        if (best !== named && pick.distinctBy { it.data }.size > 1) sure = false
        if (named != null && named !== best) sure = false
        if (wanted.date != null && best.date != null && abs(wanted.date - best.date) > MOST_APART_MS) sure = false
        return Found(best, sure)
    }

    /** If the [season] of both starts at the same episode of the show, as far as they tell */
    private fun seasonsAlike(from: Numbering, to: Numbering, season: Int, anime: Boolean): Boolean {
        val a = from.before(season)
        val b = to.before(season)
        if (a != null && b != null) return abs(a - b) <= if (anime) 1 else maxOf(2, a / 10)
        if (!anime) return true
        // Only anime is cut differently often, a season of the same size is most likely the same
        val sizeA = from.size(season) ?: return false
        val sizeB = to.size(season) ?: return false
        return abs(sizeA - sizeB) <= 1
    }

    private fun isTelling(episode: EpisodeFacts) = episode.realName.orEmpty().let { name -> name.count(Char::isLetter) >= 8 || name.trim().contains(' ') }

    private const val MOST_APART_MS = 60L * 24 * 60 * 60 * 1000
}
