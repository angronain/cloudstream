package com.lagradost.cloudstream3.desktopsync

import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.AnimeSearchResponse
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.getImdbId
import com.lagradost.cloudstream3.LoadResponse.Companion.getTMDbId
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MovieSearchResponse
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvSeriesSearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.syncproviders.SyncAPI
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream4.desktop.data.AgeRating
import com.lagradost.cloudstream4.desktop.data.TitleAges
import com.lagradost.cloudstream4.desktop.data.TitleToRate
import com.lagradost.cloudstream4.desktop.data.TmdbRatings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.io.File
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** What is asked for the rating of a title here. The kind tells what never has one. */
data class LimitedTitle(
    override val name: String,
    override val year: Int? = null,
    override val movie: Boolean? = null,
    override val tmdbId: Int? = null,
    override val imdbId: String? = null,
    override val apiName: String? = null,
    val type: TvType? = null,
) : TitleToRate

/**
 * What an account with an age limit of the desktop app may see, by the same rules as there: only titles whose rating is
 * known and for its age, no channels and nothing of extensions for adults. Without a limit, which is every account that
 * syncs with no such profile, nothing is looked up or left out.
 */
object AgeLimit {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val ages by lazy {
        TitleAges(
            RatingsFile(CloudStreamApp.context?.cacheDir?.let { File(it, "age-ratings.json") }, scope),
            TmdbRatings({ language(Locale.getDefault()) }, { APIHolder.getApiFromNameNull(it)?.lang }),
        )
    }

    /** As TMDB wants it, not with the script that a Chinese one can have */
    internal fun language(locale: Locale) = locale.language.ifBlank { "en" } + if (locale.country.length == 2) "-${locale.country}" else ""

    /** The limit of the account in use, null for none */
    val maxAge: Int? get() = AccountProfiles.current?.maxAge

    /** An extension with titles for adults is left out as a whole, its other ones may be about anything */
    fun allows(api: MainAPI, maxAge: Int? = this.maxAge): Boolean = maxAge == null || TvType.NSFW !in api.supportedTypes

    private fun isPossible(title: LimitedTitle, maxAge: Int): Boolean =
        title.type !in NEVER && title.apiName?.let(APIHolder::getApiFromNameNull)?.let { allows(it, maxAge) } != false

    private suspend fun allows(title: LimitedTitle, maxAge: Int): Boolean = isPossible(title, maxAge) && TitleAges.isAllowed(ages.find(title), maxAge)

    /** If the page of a title can be opened. What the extension itself says about its age counts when it is stricter. */
    suspend fun allows(response: LoadResponse): Boolean {
        val maxAge = maxAge ?: return true
        if (response.contentRating?.let(AgeRating::atLeast)?.let { it > maxAge } == true) return false
        return allows(
            LimitedTitle(
                response.name, response.year, isMovie(response.type), response.getTMDbId()?.toIntOrNull(), response.getImdbId()?.takeIf { it.startsWith("tt") },
                response.apiName, response.type,
            ), maxAge,
        )
    }

    suspend fun <T : SearchResponse> filter(list: List<T>): List<T> = filter(list, ::titleOf)

    /**
     * Those of [list] that may be seen. Titles never seen before take a moment to look up. After [WAIT_MS] those that are
     * not known yet are left out, the search for them goes on for the next time.
     */
    suspend fun <T> filter(list: List<T>, titleOf: (T) -> LimitedTitle): List<T> {
        val maxAge = maxAge ?: return list
        val answers = list.map { item ->
            val title = titleOf(item)
            val known = if (isPossible(title, maxAge)) ages.known(title) else emptyList()
            if (known != null) null to TitleAges.isAllowed(known, maxAge) else scope.async { runCatching { allows(title, maxAge) }.getOrDefault(false) } to false
        }
        withTimeoutOrNull(WAIT_MS) { answers.forEach { it.first?.await() } }
        return list.filterIndexed { index, _ ->
            val (running, known) = answers[index]
            if (running == null) known else running.isCompleted && running.await()
        }
    }

    suspend fun filterHome(pages: List<HomePageResponse?>): List<HomePageResponse?> {
        if (maxAge == null) return pages
        // All at once, or every row would wait on its own
        val allowed = HashSet<String>()
        filter(pages.flatMap { page -> page?.items.orEmpty().flatMap { it.list } }.distinctBy { it.url }).mapTo(allowed) { it.url }
        return pages.map { page -> page?.copy(items = page.items.map { row -> row.copy(list = row.list.filter { it.url in allowed }) }.filter { it.list.isNotEmpty() }) }
    }

    internal fun isMovie(type: TvType?): Boolean? = when (type) {
        TvType.Movie, TvType.AnimeMovie -> true
        TvType.TvSeries, TvType.Anime, TvType.Cartoon, TvType.AsianDrama -> false
        // A documentary or torrent can be either
        else -> null
    }

    internal fun titleOf(item: SearchResponse): LimitedTitle {
        val year = when (item) {
            is MovieSearchResponse -> item.year
            is TvSeriesSearchResponse -> item.year
            is AnimeSearchResponse -> item.year
            is DataStoreHelper.LibrarySearchResponse -> item.year
            is SyncAPI.LibraryItem -> item.releaseDate?.let { date -> Calendar.getInstance().apply { time = date }.get(Calendar.YEAR) }
            else -> null
        }
        return LimitedTitle(item.name, year, isMovie(item.type), apiName = item.apiName, type = item.type)
    }

    private val NEVER = setOf(TvType.NSFW, TvType.Live)
    private const val WAIT_MS = 8_000L
}

/** Keeps the ages that were looked up. In the cache folder, as all of it can be asked for again. */
internal class RatingsFile(private val file: File?, private val scope: CoroutineScope) : TitleAges.Store {
    @Serializable
    private data class Saved(
        @SerialName("lookups") val lookups: Map<String, TitleAges.Lookup> = emptyMap(),
        @SerialName("ratings") val ratings: Map<String, TitleAges.Ratings> = emptyMap(),
    )

    private val lookups = ConcurrentHashMap<String, TitleAges.Lookup>()
    private val ratings = ConcurrentHashMap<String, TitleAges.Ratings>()
    private val waiting = AtomicBoolean()

    init {
        try {
            file?.takeIf { it.exists() }?.let { parseJson<Saved>(it.readText()) }?.let {
                lookups.putAll(it.lookups)
                ratings.putAll(it.ratings)
            }
        } catch (e: Exception) {
            logError(e)
        }
    }

    override fun keys(): Collection<String> = lookups.keys + ratings.keys
    override fun lookup(key: String) = lookups[key]
    override fun ratings(key: String) = ratings[key]

    override fun set(key: String, value: TitleAges.Lookup) {
        lookups[key] = value
        save()
    }

    override fun set(key: String, value: TitleAges.Ratings) {
        ratings[key] = value
        save()
    }

    override fun remove(key: String) {
        lookups.remove(key)
        ratings.remove(key)
        save()
    }

    /** A page brings many at once, which are written together */
    private fun save() {
        if (file == null || !waiting.compareAndSet(false, true)) return
        scope.launch {
            delay(2_000)
            waiting.set(false)
            try {
                val new = File(file.path + ".new")
                new.writeText(Saved(lookups.toMap(), ratings.toMap()).toJson())
                if (!new.renameTo(file)) new.delete()
            } catch (e: Exception) {
                logError(e)
            }
        }
    }
}
