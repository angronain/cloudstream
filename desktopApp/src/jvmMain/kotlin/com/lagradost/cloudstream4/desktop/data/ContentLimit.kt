package com.lagradost.cloudstream4.desktop.data

import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.TvType
import java.io.File
import java.util.Locale

/** A title whose rating is asked for */
data class RatedTitle(
    override val name: String,
    override val year: Int? = null,
    /** Null when it is not known if it is a movie or a show */
    override val movie: Boolean? = null,
    override val tmdbId: Int? = null,
    override val imdbId: String? = null,
    /** The extension it is from and the kind it calls it, null for a title of TMDB itself, whose id is then sure */
    override val apiName: String? = null,
    val type: TvType? = null,
) : TitleToRate {
    companion object {
        fun of(media: MediaEntry) = RatedTitle(
            media.name, media.year,
            when (media.type) {
                TvType.Movie, TvType.AnimeMovie -> true
                TvType.TvSeries, TvType.Anime, TvType.Cartoon, TvType.AsianDrama -> false
                // A documentary or torrent can be either
                else -> null
            },
            media.tmdbId, media.imdbId, media.apiName, media.type,
        )

        fun of(title: TmdbTitle) = RatedTitle(title.name, title.year, title.movie, title.id)
    }
}

/**
 * What a profile with an age limit may see: only titles whose rating is known and for its age. A title that is not
 * found, has no rating or could not be looked up is left out. Without a limit everything is allowed and nothing is looked up.
 */
object ContentLimit {
    private val ages by lazy { TitleAges(JsonFileStore(File(AppDirs.cacheDir, "age-ratings.json")), TmdbAges) }

    /** The limit of the active profile, null for none */
    val maxAge: Int? get() = Profiles.active.value.maxAge

    private fun limitOf(profileId: String): Int? {
        val profile = Profiles.list.value.firstOrNull { it.id == profileId }
        // Deleted meanwhile
        return if (profile == null) 0 else profile.maxAge
    }

    /** If the profile may see a title of an extension. Can take a moment the first time, see [known] */
    suspend fun allows(media: MediaEntry, profileId: String = Profiles.active.value.id): Boolean = allows(RatedTitle.of(media), limitOf(profileId))

    /** If someone of [maxAge] may see a title of TMDB */
    suspend fun allows(title: TmdbTitle, maxAge: Int? = this.maxAge): Boolean = allows(RatedTitle.of(title), maxAge)

    suspend fun allows(title: RatedTitle, maxAge: Int?): Boolean {
        if (maxAge == null) return true
        if (!isPossible(title)) return false
        return isAllowed(ages.find(title), maxAge)
    }

    /** The answer if it is known without asking TMDB, null if it is not */
    fun known(title: RatedTitle, maxAge: Int?): Boolean? = when {
        maxAge == null -> true
        !isPossible(title) -> false
        else -> ages.known(title)?.let { isAllowed(it, maxAge) }
    }

    internal fun isAllowed(ages: List<Int?>, maxAge: Int): Boolean = TitleAges.isAllowed(ages, maxAge)

    /** Channels have no rating, and what is for adults needs none */
    private fun isPossible(title: RatedTitle): Boolean =
        title.type !in NEVER && title.apiName?.let { name -> APIHolder.getApiFromNameNull(name)?.let(::isForAdults) } != true

    private val NEVER = setOf(TvType.NSFW, TvType.Live)

    private fun isForAdults(api: MainAPI) = TvType.NSFW in api.supportedTypes

    /** An extension with titles for adults is left out as a whole, its other ones may be about anything */
    fun allows(api: MainAPI, maxAge: Int? = this.maxAge): Boolean = maxAge == null || !isForAdults(api)
}

private object TmdbAges : TitleAges.Source {
    override suspend fun candidates(name: String, year: Int?, movie: Boolean?, language: String?) = Tmdb.candidates(name, year, movie, searchLanguage = language)
    override suspend fun otherNames(candidate: TitleCandidate) = Tmdb.otherNames(candidate)
    override suspend fun byImdbId(imdbId: String) = Tmdb.byImdbId(imdbId)
    override suspend fun byId(id: Int, movie: Boolean) = Tmdb.byId(id, movie).first
    override suspend fun ratings(id: Int, movie: Boolean) = Tmdb.ageRatings(id, movie)
    override fun otherLanguages(title: TitleToRate): List<String> {
        val ofExtension = title.apiName?.let { APIHolder.getApiFromNameNull(it)?.lang }?.takeIf { it.length == 2 }
        return listOfNotNull("en", ofExtension).filter { it != I18n.current }.distinct()
    }
}

/** The rules are shared with the Android app, only where they keep what was found is this app's own */
internal fun TitleAges(
    store: JsonFileStore, source: TitleAges.Source, country: () -> String = { Locale.getDefault().country }, now: () -> Long = System::currentTimeMillis,
) = TitleAges(object : TitleAges.Store {
    override fun keys() = store.keys()
    override fun lookup(key: String) = store.get<TitleAges.Lookup>(key)
    override fun ratings(key: String) = store.get<TitleAges.Ratings>(key)
    override fun set(key: String, value: TitleAges.Lookup) = store.set(key, value)
    override fun set(key: String, value: TitleAges.Ratings) = store.set(key, value)
    override fun remove(key: String) = store.remove(key)
}, source, country, now)
