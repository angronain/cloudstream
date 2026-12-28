package com.lagradost.cloudstream4.desktop

import com.lagradost.cloudstream4.desktop.data.Catalog
import com.lagradost.cloudstream4.desktop.data.CatalogFacts
import com.lagradost.cloudstream4.desktop.data.CatalogTitle
import com.lagradost.cloudstream4.desktop.data.Discovery
import com.lagradost.cloudstream4.desktop.data.TitleMatch
import com.lagradost.cloudstream4.desktop.data.TmdbTitle
import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/** A made up TMDB of numbered titles, that answers like the real one and keeps what it was asked */
internal class FakeCatalog(
    val titles: List<CatalogTitle>,
    override val isTranslated: Boolean = false,
    private val english: Map<String, String> = emptyMap(),
    private val others: Map<String, List<String>> = emptyMap(),
    /** Ids of keywords by title */
    private val keywords: Map<String, Set<Int>> = emptyMap(),
    private val minutes: Map<String, Int> = emptyMap(),
    private val keywordNames: Map<String, Int> = emptyMap(),
) : Catalog {
    val requests = ConcurrentLinkedQueue<String>()
    var isOffline = false
    private val running = AtomicInteger()
    @Volatile
    var mostAtOnce = 0

    private suspend fun <T> answer(request: String, answer: () -> T): T {
        requests += request
        mostAtOnce = maxOf(mostAtOnce, running.incrementAndGet())
        try {
            kotlinx.coroutines.delay(1)
            if (isOffline) throw IOException("offline")
            return answer()
        } finally {
            running.decrementAndGet()
        }
    }

    override suspend fun search(name: String, year: Int?, movie: Boolean?) = answer("search $name") {
        titles.filter { title ->
            (movie == null || title.title.movie == movie) && (year == null || title.title.movie.not() || title.title.year == year) &&
                (title.names + others[title.key].orEmpty()).any { TitleMatch.sameName(it, name) }
        }
    }

    /** The ones with the most genres in common, others for each title */
    override suspend fun recommendations(title: TmdbTitle) = answer("next to ${title.key}") {
        val own = titles.first { it.key == title.key }
        titles.filter { it.key != title.key && it.title.movie == title.movie }.sortedWith(
            compareByDescending<CatalogTitle> { it.genres.count(own.genres::contains) }.thenBy { (it.title.id * 37 + own.title.id * 11) % 101 },
        ).take(20)
    }

    override suspend fun discover(discovery: Discovery) = answer(discovery.key) {
        titles.filter { discovery.fits(it) }.sortedByDescending { if (discovery.best) it.rating else it.votes.toDouble() }.drop((discovery.page - 1) * 20).take(20)
    }

    private fun Discovery.fits(title: CatalogTitle) = title.title.movie == movie && title.genres.containsAll(genres) && title.genres.none(withoutGenres::contains) &&
        (language == null || title.language in language.split("|")) && title.votes >= leastVotes &&
        (this.keywords.isEmpty() || if (together) tags(title).containsAll(this.keywords) else tags(title).any(this.keywords::contains)) && tags(title).none(withoutKeywords::contains) &&
        (years == null || title.title.year in years) && (minMinutes ?: 0) <= length(title) && length(title) <= (maxMinutes ?: 9999)

    private fun tags(title: CatalogTitle) = keywords[title.key].orEmpty()
    private fun length(title: CatalogTitle) = minutes[title.key] ?: 110

    override suspend fun facts(title: TmdbTitle) = answer("facts of ${title.key}") { CatalogFacts(minutes[title.key], keywords[title.key].orEmpty(), overview = "About ${title.name}") }

    override suspend fun keyword(name: String) = answer("keyword $name") { keywordNames[name.lowercase()] }

    override suspend fun otherNames(title: CatalogTitle) = answer("names of ${title.key}") { others[title.key].orEmpty() }

    override suspend fun englishName(title: TmdbTitle) = answer("english ${title.key}") { english[title.key] ?: title.name }
}

internal fun catalogTitle(
    id: Int, name: String, movie: Boolean = true, year: Int? = 2010, genres: List<Int> = listOf(18), language: String = "en", rating: Double = 7.0,
    votes: Int = 2000, original: String? = null,
) = CatalogTitle(TmdbTitle(id, movie, name, year, "/p$id.jpg"), original ?: name, language, genres, rating, votes, year?.let { "$it-05-01" })
