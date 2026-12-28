package com.lagradost.cloudstream4.desktop.failover

import com.lagradost.cloudstream3.AnimeLoadResponse
import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.EpisodeResponse
import com.lagradost.cloudstream3.LiveStreamLoadResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.TorrentLoadResponse
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.data.TitleMatch
import com.lagradost.cloudstream4.desktop.data.isAnime
import com.lagradost.cloudstream4.desktop.data.titleIds
import com.lagradost.cloudstream4.desktop.ui.Playable

/** What sites add to a title: "Naruto (2002) (Dub)", "Attack on Titan Season 2" */
data class TitleLabel(
    val name: String,
    val year: Int? = null,
    val country: String? = null,
    /** The season the page is about, for sites with a page for each */
    val season: Int? = null,
    val dub: DubStatus? = null,
) {
    companion object {
        /** Says nothing about the title itself. A longer cut is left in the name, its minutes are not the same */
        private val quality = Regex("""\s*[(\[]\s*(?:HD|FHD|UHD|HQ|4K|\d{3,4}p|CAM|HDCAM|WEB-?DL|WEB-?RIP|BLU-?RAY|MULTI)\s*[)\]]\s*$""", RegexOption.IGNORE_CASE)
        private val dub = Regex("""(?:\s*[(\[]\s*(?:english\s+)?(dub|dubbed|sub|subbed|vf|vostfr)\s*[)\]]|\s[\s\-]*(dub|dubbed|subbed|vf|vostfr))\s*$""", RegexOption.IGNORE_CASE)
        private val seasons = listOf(
            Regex("""[\s:,\-–]*[(\[]?\b(?:season|saison|staffel|temporada|stagione)\s+(\d{1,2})\s*[)\]]?\s*$""", RegexOption.IGNORE_CASE),
            Regex("""[\s:,\-–]*[(\[]?\b(\d{1,2})(?:st|nd|rd|th)\s+season\s*[)\]]?\s*$""", RegexOption.IGNORE_CASE),
            Regex("""\s+S(\d{1,2})\s*$"""),
            Regex("""\s*第\s*(\d{1,2}|[一二三四五六七八九十])\s*[季期]\s*$"""),
        )
        private const val CHINESE = "一二三四五六七八九十"

        fun read(title: String): TitleLabel {
            var label = TitleLabel(title.trim())
            // In any order, and never down to nothing: a film can be called "2012" or "Season 4"
            repeat(6) {
                val before = label
                val parts = TitleMatch.split(label.name)
                label = label.copy(name = parts.name, year = label.year ?: parts.year, country = label.country ?: parts.country)
                quality.find(label.name)?.takeIf { it.range.first > 0 }?.let { label = label.copy(name = label.name.substring(0, it.range.first)) }
                dub.find(label.name)?.takeIf { it.range.first > 0 }?.let {
                    val word = it.groupValues.drop(1).first(String::isNotEmpty).lowercase()
                    val status = if (word.startsWith("dub") || word == "vf") DubStatus.Dubbed else DubStatus.Subbed
                    label = label.copy(name = label.name.substring(0, it.range.first), dub = label.dub ?: status)
                }
                seasons.firstNotNullOfOrNull { it.find(label.name) }?.takeIf { it.range.first > 0 && label.season == null }?.let {
                    val number = it.groupValues[1].let { n -> n.toIntOrNull() ?: (CHINESE.indexOf(n) + 1) }
                    label = label.copy(name = label.name.substring(0, it.range.first), season = number)
                }
                if (label == before) return label
            }
            return label
        }
    }
}

data class EpisodeFacts(
    val data: String,
    /** 0 is for specials, null when the site does not say */
    val season: Int? = null,
    val number: Int? = null,
    val name: String? = null,
    val date: Long? = null,
    val runtimeMs: Long? = null,
) {
    /** The name without its number, null for one that could be any episode's, like "Episode 5" */
    val realName: String?
        get() {
            val rest = name?.trim()?.replace(NUMBER_BEFORE, "")?.trim().orEmpty()
            return rest.takeIf { it.count(Char::isLetter) >= MIN_LETTERS && !ANY.matches(it) }
        }

    private companion object {
        const val MIN_LETTERS = 4
        val NUMBER_BEFORE = Regex("""^(?:S\d+\s*[:.\-]?\s*)?(?:(?:episode|épisode|ep|e|folge|cap[ií]tulo|第)\s*[.#]?\s*)?\d+\s*(?:话|集|話)?\s*(?:[:.\-–|]\s*|$)""", RegexOption.IGNORE_CASE)
        val ANY = Regex("""(?:episode|épisode|ep|folge|tba|tbd|unknown|untitled|special|ova|final|finale|pilot|dub|dubbed|sub|subbed|to be announced)[\s\d]*""", RegexOption.IGNORE_CASE)
    }
}

/** Everything known about a title that helps to tell it from another */
data class TitleFacts(
    /** The page's own name first, then its other ones */
    val names: List<String>,
    /** More than one when the page and TMDB do not agree, a show's can be the one of its latest season */
    val years: Set<Int> = emptySet(),
    val movie: Boolean? = null,
    val anime: Boolean = false,
    val country: String? = null,
    /** The season the whole page is about, null when it is about the show */
    val season: Int? = null,
    val dub: DubStatus? = null,
    val imdb: String? = null,
    val tmdb: Int? = null,
    val anilist: Int? = null,
    val mal: Int? = null,
    val cast: List<String> = emptyList(),
    /** Of a movie */
    val runtimeMs: Long? = null,
    val episodes: Map<DubStatus, List<EpisodeFacts>> = emptyMap(),
) {
    companion object {
        /** Null when only the page can tell: sites use these for anything */
        fun isMovie(type: TvType?): Boolean? = when (type) {
            TvType.Movie, TvType.AnimeMovie -> true
            TvType.TvSeries, TvType.Anime, TvType.Cartoon, TvType.AsianDrama -> false
            else -> null
        }

        fun of(media: MediaEntry): TitleFacts {
            val label = TitleLabel.read(media.name)
            return TitleFacts(
                listOf(label.name), listOfNotNull(media.year, label.year).toSet(), isMovie(media.type), media.type.isAnime(), label.country, label.season, label.dub,
                media.imdbId?.takeIf(IMDB::matches), media.tmdbId,
            )
        }

        fun of(page: LoadResponse): TitleFacts {
            val label = TitleLabel.read(page.name)
            val ids = page.titleIds()
            val others = (page as? AnimeLoadResponse)?.let { listOfNotNull(it.engName, it.japName) + it.synonyms.orEmpty() }.orEmpty()
            val episodes = page.episodeFacts()
            val movie = when (page) {
                is MovieLoadResponse -> true
                is LiveStreamLoadResponse, is TorrentLoadResponse -> null
                // Some sites list a film as a show with one episode
                else -> page.type.let { it == TvType.AnimeMovie || it == TvType.Movie } && episodes.values.all { it.size <= 1 }
            }
            return TitleFacts(
                names = (listOf(label.name) + others.map { TitleLabel.read(it).name }).filter { it.isNotBlank() }.distinct(),
                years = listOfNotNull(ids.year, label.year).toSet(),
                movie, page.type.isAnime(), label.country, label.season, label.dub,
                ids.imdb?.takeIf(IMDB::matches), ids.tmdb, ids.anilist, ids.mal,
                cast = page.actors.orEmpty().map { it.actor.name }.filter { it.isNotBlank() },
                runtimeMs = page.duration?.takeIf { it > 0 && movie == true }?.let { it * 60_000L },
                episodes,
            )
        }

        private val IMDB = Regex("""tt\d{5,}""")
    }
}

private fun LoadResponse.episodeFacts(): Map<DubStatus, List<EpisodeFacts>> {
    val lists: Map<DubStatus, List<Episode>> = when (this) {
        is TvSeriesLoadResponse -> mapOf(DubStatus.None to episodes)
        is AnimeLoadResponse -> episodes
        else -> return emptyMap()
    }
    // Some sites number their seasons in a way of their own and say which one to show
    val shown = (this as? EpisodeResponse)?.seasonNames.orEmpty().mapNotNull { season -> season.displaySeason?.let { season.season to it } }.toMap()
    return lists.filterValues { it.isNotEmpty() }.mapValues { (_, list) ->
        list.map { EpisodeFacts(it.data, it.season?.let { season -> shown[season] ?: season }, it.episode, it.name, it.date, it.runTime?.let { s -> s * 1000L }) }
    }
}

/** The pages opened since the app started, a show's page is always loaded before its episodes play */
object KnownPages {
    private const val KEPT = 60
    private val pages = object : LinkedHashMap<String, TitleFacts>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<String, TitleFacts>) = size > KEPT
    }

    fun remember(url: String, page: LoadResponse) {
        val facts = TitleFacts.of(page)
        synchronized(pages) { pages[url] = facts }
    }

    fun of(url: String): TitleFacts? = synchronized(pages) { pages[url] }
}

/** What the person is watching, to find the very same elsewhere */
data class WantedTitle(
    /** The extension it is from */
    val extension: String,
    val url: String,
    val type: TvType?,
    val facts: TitleFacts,
    /** Null for a movie */
    val episode: EpisodeFacts? = null,
    val dub: DubStatus? = null,
    /** False when the site has the same link for its dubbed and subbed episodes, so nothing says which one plays */
    val audioIsKnown: Boolean = true,
    /** Another well known one has the same name and year, those alone do not tell which one a page is about */
    val hasDouble: Boolean = false,
) {
    /** The page's episodes in the dub that is watched */
    val episodes: List<EpisodeFacts> get() = facts.episodes[dub].orEmpty()

    /** If it makes sense to look for it: a channel is not a title, and what is for adults stays where it is */
    val canBeFound: Boolean get() = type !in NEVER

    companion object {
        private val NEVER = setOf(
            TvType.Live, TvType.NSFW, TvType.Music, TvType.AudioBook, TvType.Audio, TvType.Podcast, TvType.CustomMedia, TvType.Video,
        )

        fun of(media: MediaEntry, playable: Playable, page: TitleFacts? = KnownPages.of(media.url)): WantedTitle {
            val card = TitleFacts.of(media)
            val dubs = page?.episodes.orEmpty().filterValues { list -> list.any { it.data == playable.data } }.keys
            val dub = dubs.firstOrNull()
            val listed = dub?.let { page?.episodes?.get(it) }?.firstOrNull { it.data == playable.data }
            val episode = listed ?: EpisodeFacts(playable.data, playable.season, playable.episode, runtimeMs = playable.runtimeMs)
                .takeIf { playable.season != null || playable.episode != null }
            val facts = (page ?: card).let { facts ->
                facts.copy(
                    names = (facts.names + card.names).distinct(), years = facts.years.ifEmpty { card.years },
                    // Its type can be missing or wrong, that it has a number is not
                    movie = facts.movie ?: if (episode != null) false else card.movie,
                    anime = facts.anime || card.anime,
                    imdb = facts.imdb ?: card.imdb, tmdb = facts.tmdb ?: card.tmdb,
                    runtimeMs = facts.runtimeMs ?: playable.runtimeMs.takeIf { episode == null },
                )
            }
            return WantedTitle(media.apiName, media.url, media.type, facts, episode.takeIf { facts.movie != true }, dub, audioIsKnown = dubs.size <= 1)
        }
    }
}
