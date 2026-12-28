package com.lagradost.cloudstream4.desktop.data

import com.lagradost.cloudstream3.AnimeLoadResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.getAniListId
import com.lagradost.cloudstream3.LoadResponse.Companion.getImdbId
import com.lagradost.cloudstream3.LoadResponse.Companion.getMalId
import com.lagradost.cloudstream3.LoadResponse.Companion.getTMDbId
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream4.desktop.failover.KnownPages
import java.util.concurrent.ConcurrentHashMap

/** What an extension says about a title besides its name: its year and its ids on other sites */
data class TitleIds(
    val anilist: Int? = null,
    val mal: Int? = null,
    val tmdb: Int? = null,
    val imdb: String? = null,
    val year: Int? = null,
    /** The first numbered season, and whether there are more */
    val firstSeason: Int? = null,
    val severalSeasons: Boolean = false,
) {
    /**
     * AniList and MyAnimeList have one entry per season, so when a page lists several seasons
     * its one id is only right for the first.
     */
    fun animeIdsFit(season: Int?): Boolean = season != 0 && (!severalSeasons || season == null || season == firstSeason)
}

fun TvType?.isAnime(): Boolean = this == TvType.Anime || this == TvType.OVA || this == TvType.AnimeMovie

fun LoadResponse.titleIds(): TitleIds {
    val seasons = when (this) {
        is TvSeriesLoadResponse -> episodes.mapNotNull { it.season }
        is AnimeLoadResponse -> episodes.values.flatten().mapNotNull { it.season }
        else -> emptyList()
    }.filter { it > 0 }.distinct()
    return TitleIds(
        getAniListId()?.toIntOrNull(), getMalId()?.toIntOrNull(), getTMDbId()?.toIntOrNull(),
        getImdbId()?.takeIf { it.startsWith("tt") }, year, seasons.minOrNull(), seasons.size > 1,
    )
}

/** The ids of the pages opened since the app started, by url. A page is always loaded before its episodes play. */
object KnownTitles {
    private val titles = ConcurrentHashMap<String, TitleIds>()

    /**
     * Extensions store every id under a name the app chooses. The names are all empty until they are set, each id
     * then replaces the one before it and none can be read back.
     */
    fun install() {
        LoadResponse.malIdPrefix = "mal"
        LoadResponse.kitsuIdPrefix = "kitsu"
        LoadResponse.aniListIdPrefix = "anilist"
        LoadResponse.simklIdPrefix = "simkl"
    }

    fun remember(url: String, response: LoadResponse) {
        val ids = response.titleIds()
        titles[url] = ids
        AniList.remember(url, ids)
        KnownPages.remember(url, response)
    }

    fun of(url: String): TitleIds? = titles[url]
}
