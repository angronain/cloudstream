package com.lagradost.cloudstream4.desktop.failover

import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream4.desktop.data.TitleMatch
import kotlin.math.abs

enum class Sameness {
    /** The same id, or the same name and something only the same title has */
    Proved,

    /** The same name, kind and year. Enough as long as the site has only one of them */
    Named,

    /** Could be, a person has to say */
    Unsure,
    Other,
}

/**
 * If a page of another site is about the same title. A wrong film is worse than none, so anything that does not add up
 * makes it [Sameness.Unsure].
 */
object SameTitle {
    fun compare(wanted: TitleFacts, found: TitleFacts): Sameness {
        if (wanted.movie != null && found.movie != null && wanted.movie != found.movie) return Sameness.Other
        if (wanted.country != null && found.country != null && wanted.country != found.country) return Sameness.Other
        val kindKnown = wanted.movie != null && found.movie != null
        val named = wanted.names.any { a -> found.names.any { b -> TitleMatch.sameName(a, b) } }

        // Movies and shows are numbered apart on TMDB. AniList and MyAnimeList have one entry per season, so another id
        // there can still be the same show
        val ids = listOfNotNull(
            same(wanted.imdb, found.imdb), same(wanted.tmdb, found.tmdb).takeIf { kindKnown },
            same(wanted.anilist, found.anilist).takeIf { it == true || wanted.movie == true }, same(wanted.mal, found.mal).takeIf { it == true || wanted.movie == true },
        )
        if (ids.isNotEmpty()) {
            if (ids.none { it }) return Sameness.Other
            // One of them is wrong, or the id is of something else entirely
            if (!ids.all { it } || !named && yearGap(wanted, found).let { it != null && it > 1 }) return Sameness.Unsure
            return Sameness.Proved
        }

        val gap = yearGap(wanted, found)
        if (!named) {
            val similar = wanted.names.any { a -> found.names.any { b -> TitleMatch.nearName(a, b) || startsAlike(a, b) } }
            return if (similar && gap == 0 && kindKnown) Sameness.Unsure else Sameness.Other
        }
        val cast = sharedCast(wanted, found)
        val length = sameLength(wanted, found)
        // A new version of an anime has the same characters, and often the same names for its episodes
        val isRemake = gap != null && gap > 1 && !seasonYearsFit(wanted, found)
        val proved = cast == true && !(isRemake && (wanted.anime || found.anime)) || !isRemake && sharedEpisodes(wanted, found) >= PROVING_EPISODES
        if (wanted.movie == true && found.movie == true) return when {
            gap != null && gap > 1 -> Sameness.Other
            length == false -> Sameness.Unsure
            proved -> Sameness.Proved
            cast == false -> Sameness.Unsure
            gap == 0 -> Sameness.Named
            // Festival and cinema years differ by one, so do some remakes
            gap == 1 && length == true -> Sameness.Named
            else -> Sameness.Unsure
        }
        if (!kindKnown) return Sameness.Unsure
        return when {
            proved -> Sameness.Proved
            cast == false -> Sameness.Unsure
            gap == 0 || seasonYearsFit(wanted, found) -> Sameness.Named
            else -> Sameness.Unsure
        }
    }

    private fun <T> same(a: T?, b: T?): Boolean? = if (a == null || b == null) null else a == b

    /** Null when one of them has no year */
    private fun yearGap(a: TitleFacts, b: TitleFacts): Int? = a.years.flatMap { x -> b.years.map { y -> abs(x - y) } }.minOrNull()

    /** The page of a later season has that season's year, which is after the show began and not decades after */
    private fun seasonYearsFit(a: TitleFacts, b: TitleFacts): Boolean {
        val seasonA = a.season ?: 1
        val seasonB = b.season ?: 1
        if (seasonA == seasonB) return false
        val (first, later) = if (seasonA < seasonB) a to b else b to a
        val apart = (later.years.minOrNull() ?: return false) - (first.years.minOrNull() ?: return false)
        return apart in 0..YEARS_PER_SEASON * abs(seasonA - seasonB)
    }

    /** "Dune" and "Dune: Part One", but not "Toy Story" and "Toy Story 3" */
    private fun startsAlike(a: String, b: String): Boolean {
        val (short, long) = listOf(a, b).map { it.lowercase().trim() }.sortedBy { it.length }
        return short.length >= 3 && long.startsWith(short) && long.drop(short.length).firstOrNull()?.let { it == ':' || it == '-' || it == ' ' } == true &&
            long.drop(short.length).none(Char::isDigit)
    }

    private fun latin(names: List<String>) = names.filter { name -> name.any(Char::isLetter) && name.all { !it.isLetter() || it.code < 0x250 } }

    /** True with two of the same people, which a remake does not have. False when both list several and none is in both */
    private fun sharedCast(a: TitleFacts, b: TitleFacts): Boolean? {
        val x = latin(a.cast)
        val y = latin(b.cast)
        val shared = x.count { person -> y.any { TitleMatch.sameName(person, it) } }
        return when {
            shared >= 2 -> true
            shared == 0 && x.size >= 4 && y.size >= 4 -> false
            else -> null
        }
    }

    private fun sameLength(a: TitleFacts, b: TitleFacts): Boolean? {
        val x = a.runtimeMs?.takeIf { it >= MIN_FILM_MS } ?: return null
        val y = b.runtimeMs?.takeIf { it >= MIN_FILM_MS } ?: return null
        val apart = abs(x - y).toDouble() / maxOf(x, y)
        return if (apart <= 0.05) true else if (apart > 0.25) false else null
    }

    /** How many episodes have the same name in the same place */
    private fun sharedEpisodes(a: TitleFacts, b: TitleFacts): Int {
        val names = a.episodes.values.flatten().mapNotNull { episode -> episode.realName?.let { it to episode.number } }.distinct()
        if (names.isEmpty()) return 0
        val others = b.episodes.values.flatten().mapNotNull { episode -> episode.realName?.let { it to episode.number } }.distinct().groupBy { it.second }
        return names.count { (name, number) -> others[number].orEmpty().any { TitleMatch.sameName(it.first, name) } }
    }

    /**
     * Which of the [found] lists of episodes keep the audio of [wanted], best first, with whether that is sure. A list
     * that says nothing has the original audio. [page] is what the name of the found page says about all of them.
     */
    fun audio(wanted: DubStatus?, page: DubStatus?, found: Set<DubStatus>): List<Pair<DubStatus, Boolean>> {
        val dubbed = wanted == DubStatus.Dubbed
        return found.map { status ->
            val isDubbed = (if (status == DubStatus.None) page else status) == DubStatus.Dubbed
            status to (isDubbed == dubbed)
        }.sortedWith(compareBy({ !it.second }, { it.first == DubStatus.None }))
    }

    private const val PROVING_EPISODES = 3
    private const val YEARS_PER_SEASON = 4
    private const val MIN_FILM_MS = 40 * 60_000L
}
