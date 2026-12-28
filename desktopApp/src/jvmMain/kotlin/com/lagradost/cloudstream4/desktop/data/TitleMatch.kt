package com.lagradost.cloudstream4.desktop.data

import java.text.Normalizer
import kotlin.math.abs

/** A title a site or TMDB answered a search with, [names] are its translated and original names */
data class TitleCandidate(
    val id: Int,
    val movie: Boolean,
    val names: List<String>,
    /** The year a movie came out or a show started */
    val year: Int? = null,
    /** Country codes like US or GB */
    val countries: List<String> = emptyList(),
    /** How many people rated it on TMDB, tells how well known it is */
    val votes: Int = 0,
    /** The language it was made in, as TMDB says it */
    val language: String? = null,
)

/** Tells titles of the same or a similar name apart by year and country */
object TitleMatch {
    /** A name without the "(2021)" or "(US)" some sites add to it */
    data class Parts(val name: String, val year: Int? = null, val country: String? = null)

    private const val COUNTRIES = "US|USA|UK|GB|AU|NZ|CA"
    private val yearAtEnd = Regex("""\s*[(\[]((?:19|20)\d{2})[)\]]\s*$""")
    private val countryAtEnd = Regex("""\s*[(\[]($COUNTRIES)[)\]]\s*$""")
    // "The Office US", but not THIS IS US
    private val bareCountryAtEnd = Regex("""(?<=\p{Ll})\s+(US|UK)\s*$""")

    fun country(code: String): String = when (val upper = code.uppercase()) {
        "UK" -> "GB"
        "USA" -> "US"
        else -> upper
    }

    fun split(title: String): Parts {
        var name = title.trim()
        var year: Int? = null
        var country: String? = null
        // Either order, "(US) (2005)" too
        repeat(2) {
            yearAtEnd.find(name)?.takeIf { it.range.first > 0 }?.let {
                year = it.groupValues[1].toInt()
                name = name.substring(0, it.range.first)
            }
            (countryAtEnd.find(name) ?: bareCountryAtEnd.find(name))?.takeIf { it.range.first > 0 }?.let {
                country = country(it.groupValues[1])
                name = name.substring(0, it.range.first)
            }
        }
        return Parts(name.trim(), year, country)
    }

    private val marks = Regex("""\p{M}+""")
    private val quotes = Regex("""['’`´]""")
    private val notWord = Regex("""[^\p{L}\p{N}]+""")
    private val article = Regex("""^(?:the|an?) (?=.)""")

    private fun words(name: String): String = Normalizer.normalize(name.lowercase(), Normalizer.Form.NFD)
        .replace(marks, "").replace(quotes, "").replace("&", " and ").replace(notWord, " ").trim().replace(article, "")

    /** Without spaces, so "S.H.I.E.L.D." is the same as "SHIELD" */
    internal fun key(name: String): String = words(name).replace(" ", "")

    fun sameName(a: String, b: String): Boolean = key(a).let { it.isNotEmpty() && it == key(b) }

    private val roman = mapOf("ii" to "2", "iii" to "3", "iv" to "4", "v" to "5", "vi" to "6", "vii" to "7", "viii" to "8", "ix" to "9")

    private fun numbers(name: String): List<String> = words(name).split(' ').mapNotNull { word ->
        roman[word] ?: word.takeIf { it.any(Char::isDigit) }
    }

    /** Spelled almost the same. "Toy Story 2" and "Toy Story 3" are not, one letter apart but different movies */
    fun nearName(a: String, b: String): Boolean {
        val x = key(a)
        val y = key(b)
        if (x.isEmpty() || y.isEmpty()) return false
        if (x == y) return true
        return numbers(a) == numbers(b) && 1 - distance(x, y).toDouble() / maxOf(x.length, y.length) >= 0.85
    }

    /** One is the beginning of the other, like "Dune" and "Dune: Part One" */
    private fun extendsName(a: String, b: String): Boolean {
        val x = words(a)
        val y = words(b)
        return x.isNotEmpty() && y.isNotEmpty() && ("$x ".startsWith("$y ") || "$y ".startsWith("$x "))
    }

    /** Levenshtein distance */
    private fun distance(a: String, b: String): Int {
        var previous = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val current = IntArray(b.length + 1)
            current[0] = i
            for (j in 1..b.length) {
                current[j] = minOf(current[j - 1] + 1, previous[j] + 1, previous[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            }
            previous = current
        }
        return previous[b.length]
    }

    /** The year can be off by one between sites */
    fun yearFits(wanted: Int?, year: Int?): Boolean = wanted == null || year == null || abs(wanted - year) <= 1

    fun fits(name: String, year: Int?, candidate: TitleCandidate): Boolean =
        candidate.names.any { nearName(name, it) } ||
            (year != null && candidate.year != null && yearFits(year, candidate.year) && candidate.names.any { extendsName(name, it) })

    /**
     * The one of [candidates], best known first, that is the title [name] of [year], or null when none clearly is.
     * No match only makes a search less precise, a wrong one gives the subtitles of something else.
     */
    fun pick(candidates: List<TitleCandidate>, name: String, year: Int? = null, country: String? = null): TitleCandidate? {
        val parts = split(name)
        val wantedYear = year ?: parts.year
        val wantedCountry = (country ?: parts.country)?.let(::country)
        val possible = candidates.filter { wantedCountry == null || it.countries.isEmpty() || wantedCountry in it.countries }
        val exact = possible.filter { it.names.any { other -> sameName(parts.name, other) || sameName(name, other) } }

        exact.filter { yearFits(wantedYear, it.year) }
            .minByOrNull { if (wantedYear == null) 0 else it.year?.let { y -> abs(y - wantedYear) } ?: 2 }?.let { return it }
        // Some extensions give the year of the latest season, fine as long as only one show has the name
        if (wantedYear != null) {
            exact.filter { !it.movie }.singleOrNull()?.takeIf { (it.year ?: 0) <= wantedYear }?.let { return it }
        }
        return possible.firstOrNull { yearFits(wantedYear, it.year) && fits(parts.name, wantedYear, it) }
    }

    /**
     * Which of the shows a site lists, named like "The Office (US)" or "The Flash (2014)", is [title].
     * Null when they are all others, or when nothing tells which of several it is.
     */
    fun pickListed(listed: List<String>, title: String, year: Int? = null, country: String? = null): String? {
        val wanted = split(title)
        val wantedYear = year ?: wanted.year
        val wantedCountry = (country ?: wanted.country)?.let(::country)
        val scored = listed.distinct().mapNotNull { name ->
            val parts = split(name)
            if (!nearName(parts.name, wanted.name)) return@mapNotNull null
            if (parts.year != null && !yearFits(wantedYear, parts.year)) return@mapNotNull null
            if (parts.country != null && wantedCountry != null && parts.country != wantedCountry) return@mapNotNull null
            name to when {
                parts.year != null && parts.year == wantedYear -> 4
                parts.year != null && wantedYear != null -> 3
                parts.country != null && wantedCountry != null -> 3
                // The show that had the name first is listed without a year or country
                parts.year == null && parts.country == null -> 2
                else -> 1
            }
        }
        val best = scored.maxOfOrNull { it.second } ?: return null
        return scored.filter { it.second == best }.let { top -> if (best >= 2) top.first().first else top.singleOrNull()?.first }
    }
}
