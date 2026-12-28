package com.lagradost.cloudstream4.desktop.data

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream3.mvvm.logError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** What TMDB says about a title, the part the statistics are about */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
data class TitleFacts(
    /** "movie:1" or "tv:1", null when it is not sure which title it is */
    val key: String? = null,
    /** Ids of TMDB, see [Genre] */
    val genres: List<Int> = emptyList(),
    /** The language it was made in, as "en" */
    val language: String? = null,
    val actors: List<String> = emptyList(),
    /** Who directed the movie or created the show */
    val makers: List<String> = emptyList(),
    val posterPath: String? = null,
    val at: Long = 0,
) {
    @get:JsonIgnore
    val posterUrl: String? get() = posterPath?.let { "https://image.tmdb.org/t/p/w342$it" }
}

/** Genres, languages and people of watched titles, looked up when the statistics are open and kept on disk */
object TitleFactsStore {
    private const val DAY = 24 * 60 * 60 * 1000L
    private const val FOUND_MS = 180 * DAY
    private const val NOT_FOUND_MS = 14 * DAY
    /** Long after a title was last asked for */
    private const val FORGET_MS = 500 * DAY
    private const val MAX_FAILURES = 4
    /** The most watched ones say enough about the taste of someone who watched hundreds */
    const val MAX_TITLES = 150

    private val store by lazy {
        JsonFileStore(File(AppDirs.cacheDir, "title-facts.json")).also { store ->
            val now = System.currentTimeMillis()
            store.keys().forEach { key -> if ((store.get<TitleFacts>(key)?.at ?: 0) < now - FORGET_MS) store.remove(key) }
        }
    }
    private val _facts by lazy { MutableStateFlow(store.keys().mapNotNull { key -> store.get<TitleFacts>(key)?.let { key to it } }.toMap()) }

    /** By [WatchLog.titleId] */
    val facts: StateFlow<Map<String, TitleFacts>> by lazy { _facts.asStateFlow() }

    private val limit = Semaphore(2)

    private fun isFresh(facts: TitleFacts?) = facts != null && System.currentTimeMillis() - facts.at < if (facts.key == null) NOT_FOUND_MS else FOUND_MS

    /** Looks up what is not known yet of [titles], the most important first, two at a time. Stops when TMDB does not answer */
    suspend fun load(titles: List<Pair<String, LoggedTitle>>) = coroutineScope {
        val failures = AtomicInteger()
        titles.take(MAX_TITLES).filter { (id, _) -> !isFresh(facts.value[id]) }.forEach { (id, title) ->
            launch {
                limit.withPermit {
                    if (failures.get() >= MAX_FAILURES) return@withPermit
                    try {
                        val found = find(title).copy(at = System.currentTimeMillis())
                        store.set(id, found)
                        _facts.update { it + (id to found) }
                    } catch (t: Throwable) {
                        if (t is CancellationException && t !is TimeoutCancellationException) throw t
                        // An old answer is still one
                        failures.incrementAndGet()
                        logError(t)
                    }
                }
            }
        }
    }

    private suspend fun find(title: LoggedTitle): TitleFacts {
        val rated = RatedTitle.of(title.toMedia()).let { it.copy(movie = it.movie ?: title.movie) }
        val ref = SureTitle.find(rated) ?: return TitleFacts()
        return parse(Tmdb.text(ref.path, mapOf("append_to_response" to "credits")), ref)
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Named(val id: Int = 0, val name: String = "", val job: String? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Credits(val cast: List<Named> = emptyList(), val crew: List<Named> = emptyList())

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Answer(
        val id: Int? = null,
        val genres: List<Named> = emptyList(),
        @JsonProperty("original_language") val language: String? = null,
        @JsonProperty("poster_path") val posterPath: String? = null,
        @JsonProperty("created_by") val creators: List<Named> = emptyList(),
        val credits: Credits = Credits(),
    )

    internal fun parse(text: String, ref: TmdbRef): TitleFacts {
        val answer = mapper.readValue<Answer>(text)
        check(answer.id == ref.id) { "TMDB has no title ${ref.key}" }
        val makers = if (ref.movie) answer.credits.crew.filter { it.job == "Director" } else answer.creators
        return TitleFacts(
            ref.key, answer.genres.map { it.id }, answer.language,
            // The main parts, not everyone who is seen for a moment
            answer.credits.cast.map { it.name }.filter { it.isNotBlank() }.distinct().take(8),
            makers.map { it.name }.filter { it.isNotBlank() }.distinct().take(4),
            answer.posterPath,
        )
    }
}
