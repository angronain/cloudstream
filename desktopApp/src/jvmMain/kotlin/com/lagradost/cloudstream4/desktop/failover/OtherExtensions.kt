package com.lagradost.cloudstream4.desktop.failover

import com.lagradost.cloudstream3.AnimeSearchResponse
import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.LiveStreamLoadResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TorrentLoadResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.syncproviders.SyncIdName
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream4.desktop.data.AgeRating
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.AppLog
import com.lagradost.cloudstream4.desktop.data.Connection
import com.lagradost.cloudstream4.desktop.data.ContentLimit
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.data.ProfileData
import com.lagradost.cloudstream4.desktop.data.Profiles
import com.lagradost.cloudstream4.desktop.data.TitleLookup
import com.lagradost.cloudstream4.desktop.data.TitleMatch
import com.lagradost.cloudstream4.desktop.plugins.ExtensionHealth
import com.lagradost.cloudstream4.desktop.plugins.ExtensionUse
import com.lagradost.cloudstream4.desktop.plugins.HealthState
import com.lagradost.cloudstream4.desktop.plugins.PluginManager
import com.lagradost.cloudstream4.desktop.ui.Playable
import com.lagradost.cloudstream4.desktop.ui.year
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentLinkedQueue

/** The movie or episode in another extension */
data class OtherMatch(
    val extension: String,
    /** Its page there */
    val url: String,
    val name: String,
    /** What the extension loads the links with */
    val data: String,
    val year: Int? = null,
    val movie: Boolean? = null,
    val season: Int? = null,
    val episode: Int? = null,
    val dub: DubStatus? = null,
    /** The extension's language when that is not the one of the title's own */
    val language: String? = null,
    /** Without a doubt the same, otherwise a person has to say */
    val sure: Boolean = true,
)

/** The links of a movie or episode in another extension */
class OtherLinks(val match: OtherMatch, val links: List<ExtractorLink>, val subtitles: List<SubtitleFile>)

/** Finds what the person watches in the other installed extensions, for when its own has no link that works */
class OtherExtensions(
    /** The ones that are installed, loaded and allowed in the active profile */
    private val providers: () -> List<MainAPI> = PluginManager::providers,
    private val lookup: TitleLookup.Source = TitleLookup.TmdbSource,
    private val health: ExtensionHealth = ExtensionHealth.shared,
    /** If a profile may see a title whose page says it is rated so */
    private val allows: suspend (MediaEntry, String?, String) -> Boolean = ::isAllowed,
    private val limits: Limits = Limits(),
) {
    data class Limits(
        val atOnce: Int = 3,
        /** For one answer of an extension */
        val answerMs: Long = 12_000,
        /** For everything one is asked */
        val extensionMs: Long = 30_000,
        /** For all of them together, not counting while a link is tried */
        val totalMs: Long = 60_000,
        val linksMs: Long = 60_000,
    )

    private fun isThere(api: MainAPI) = providers().any { it === api }

    fun isAvailable(extension: String): Boolean = providers().any { it.name == extension }

    /**
     * Which extensions can have [title], those that worked before first. Only the ones in the same language, as the
     * audio and subtitles would change, unless a person chooses [byHand].
     */
    fun candidates(title: WantedTitle, skip: Set<String> = emptySet(), byHand: Boolean = false): List<MainAPI> {
        val all = providers()
        val own = languageOf(all.firstOrNull { it.name == title.extension })
        val types = when (title.facts.movie) {
            true -> MOVIES
            false -> SHOWS
            null -> MOVIES + SHOWS
        }
        return all.asSequence()
            .filter { it.name != title.extension && it.name !in skip }
            .filter { TvType.NSFW !in it.supportedTypes && it.supportedTypes.any { type -> type in types } }
            .filter { byHand || own == null || languageOf(it) == own }
            .distinctBy { it.name }
            .sortedWith(
                compareBy(
                    { languageOf(it) != own },
                    {
                        when (health.overall(it)) {
                            HealthState.Works -> 0
                            HealthState.Unknown -> 1
                            HealthState.Slow -> 2
                            HealthState.Stopped -> 3
                        }
                    },
                    { title.facts.anime && it.supportedTypes.none { type -> type in ANIME } },
                    { -health.lastWorked(it) },
                ),
            ).toList()
    }

    private fun languageOf(api: MainAPI?): String? = api?.lang?.substringBefore('-')?.lowercase()?.takeIf { it.isNotBlank() }

    /** [title] with what TMDB says about it when the extension gave an id: the other id, the year and more names */
    internal suspend fun enriched(title: WantedTitle): WantedTitle {
        val facts = title.facts
        if (facts.imdb == null && facts.tmdb == null) return title.copy(hasDouble = hasDouble(facts))
        val more = withTimeoutOrNull(LOOKUP_MS) {
            try {
                val movie = facts.movie
                val byTmdb = if (facts.tmdb != null && movie != null) lookup.byId(facts.tmdb, movie).takeIf { (match, _) -> fits(facts, match.names, match.year) } else null
                val (match, imdb) = byTmdb ?: facts.imdb?.let { id -> lookup.byImdbId(id)?.let { it to id } } ?: return@withTimeoutOrNull null
                if (movie != null && match.movie != movie || !fits(facts, match.names, match.year)) return@withTimeoutOrNull null
                facts.copy(
                    names = (facts.names + match.names).distinct(), years = facts.years + listOfNotNull(match.year),
                    movie = match.movie, imdb = facts.imdb ?: imdb, tmdb = match.id,
                )
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                logError(t)
                null
            }
        }
        return title.copy(facts = more ?: facts, hasDouble = hasDouble(more ?: facts))
    }

    private suspend fun hasDouble(facts: TitleFacts): Boolean {
        val movie = facts.movie ?: return false
        val year = facts.years.minOrNull() ?: return false
        return withTimeoutOrNull(LOOKUP_MS) {
            try {
                lookup.candidates(facts.names.first(), year, movie, false).distinctBy { it.id }.count { other ->
                    other.movie == movie && other.year == year && other.votes >= KNOWN_VOTES && other.names.any { TitleMatch.sameName(it, facts.names.first()) }
                } > 1
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                logError(t)
                false
            }
        } ?: false
    }

    /** The id can be wrong. A title in another language has other names, but not another year */
    private fun fits(facts: TitleFacts, names: List<String>, year: Int?) =
        facts.names.any { a -> names.any { TitleMatch.nearName(a, it) } } || year != null && facts.years.any { TitleMatch.yearFits(it, year) }

    /** Asks the extensions a few at a time, in [scope]. Nothing is asked before [next] */
    fun search(scope: CoroutineScope, title: WantedTitle, profile: ProfileData, skip: Set<String> = emptySet(), byHand: Boolean = false) =
        Search(scope, title, profile, skip, byHand)

    inner class Search internal constructor(scope: CoroutineScope, title: WantedTitle, profile: ProfileData, skip: Set<String>, private val byHand: Boolean) {
        private val _asking = MutableStateFlow<List<String>>(emptyList())

        /** The extensions that are asked right now */
        val asking: StateFlow<List<String>> = _asking.asStateFlow()

        private val found = Channel<OtherMatch>(Channel.UNLIMITED)
        private val isPaused = MutableStateFlow(true)
        private var leftMs = limits.totalMs

        private val job = scope.launch(Dispatchers.IO) {
            isPaused.first { !it }
            if (!title.canBeFound) return@launch
            val queue = ConcurrentLinkedQueue(candidates(title, skip, byHand))
            if (queue.isEmpty()) return@launch
            AppLog.log("Other extensions: looking in ${queue.size}")
            val full = enriched(title)
            coroutineScope {
                repeat(limits.atOnce) {
                    launch {
                        while (true) {
                            // Once there is a match the others are left alone until it turns out not to play
                            isPaused.first { !it }
                            val api = queue.poll() ?: break
                            _asking.update { it + api.name }
                            try {
                                val matches = find(api, full, profile)
                                if (!byHand && matches.any { it.sure }) isPaused.value = true
                                matches.forEach { found.send(it) }
                            } finally {
                                _asking.update { it - api.name }
                            }
                        }
                    }
                }
            }
        }.also { it.invokeOnCompletion { found.close() } }

        /** The next match, sure or not. Null when every extension was asked or the time is up */
        suspend fun next(): OtherMatch? {
            isPaused.value = false
            val start = System.currentTimeMillis()
            val match = withTimeoutOrNull(leftMs.coerceAtLeast(1)) { found.receiveCatching().getOrNull() }
            leftMs -= System.currentTimeMillis() - start
            // Also for one that was found while the last one was tried
            if (match == null) stop() else if (match.sure && !byHand) isPaused.value = true
            return match
        }

        fun stop() = job.cancel()
    }

    /** The page that worked for the show before, without searching for it. Null when it is gone or not sure anymore */
    suspend fun open(source: OtherSource, title: WantedTitle, profile: ProfileData): OtherMatch? {
        val api = candidates(title, byHand = source.byHand).firstOrNull { it.name == source.extension } ?: return null
        return guarded(api, limits.extensionMs) {
            val page = page(api, source.url) ?: return@guarded null
            // It was the right one then, by its id or because the person said so. A page can still become another title's
            val facts = TitleFacts.of(page)
            if (facts.names.none { name -> TitleMatch.sameName(name, source.name) || title.facts.names.any { TitleMatch.sameName(name, it) } }) return@guarded null
            match(api, title, source.url, page, facts, Sameness.Proved, profile, picked = source.takeIf { it.byHand })
        }
    }

    /** What [api] has for [title]: the one that is sure, else up to a few that may be it */
    internal suspend fun find(api: MainAPI, title: WantedTitle, profile: ProfileData): List<OtherMatch> = guarded(api, limits.extensionMs) {
        val urls = LinkedHashSet<String>()
        // Straight to the page with the id, for the sites that can
        val imdb = title.facts.imdb
        if (imdb != null && SyncIdName.Imdb in api.supportedSyncNames && isThere(api)) {
            guarded(api, limits.answerMs) { LinkLoader.ask(api, limits.answerMs) { api.getLoadUrl(SyncIdName.Imdb, imdb) } }?.let(urls::add)
        }
        if (urls.isEmpty()) urls += listed(api, title)
        val matches = ArrayList<Pair<Sameness, OtherMatch>>()
        for (url in urls.take(MAX_PAGES)) {
            val page = page(api, url) ?: continue
            val facts = TitleFacts.of(page)
            val sameness = SameTitle.compare(title.facts, facts).let { if (it == Sameness.Named && title.hasDouble) Sameness.Unsure else it }
            if (sameness == Sameness.Other) continue
            val refused = profile.otherSources.isRefused(title.url, api.name, url)
            val match = match(api, title, url, page, facts, if (refused) Sameness.Unsure else sameness, profile) ?: continue
            matches += (if (match.sure) sameness else Sameness.Unsure) to match
            if (match.sure && sameness == Sameness.Proved) break
        }
        AppLog.log("Other extensions: ${api.name} has ${if (matches.isEmpty()) "nothing" else matches.groupingBy { it.first }.eachCount()} of ${urls.size} listed")
        matches.firstOrNull { it.first == Sameness.Proved }?.let { return@guarded listOf(it.second) }
        // Two films of the same name and year: nothing says which one it is
        val named = matches.filter { it.first == Sameness.Named }
        if (named.size == 1) listOf(named.single().second) else matches.map { it.second.copy(sure = false) }
    }.orEmpty()

    /** The pages whose cards can be [title], the likeliest first */
    private suspend fun listed(api: MainAPI, title: WantedTitle): List<String> {
        val wanted = title.facts
        for (name in wanted.names.take(MAX_NAMES)) {
            if (!isThere(api)) return emptyList()
            val cards = guarded(api, limits.answerMs) {
                health.measure(api, ExtensionUse.Search, name, { it.isNullOrEmpty() }, hurried = true) {
                    LinkLoader.ask(api, limits.answerMs) { api.search(name, 1) }?.items
                }
            }.orEmpty()
            val likely = cards.mapNotNull { card -> likelihood(wanted, card)?.let { card.url to it } }.sortedByDescending { it.second }.map { it.first }.distinct()
            if (likely.isNotEmpty()) return likely
        }
        return emptyList()
    }

    /** Null for a card that cannot be the title. Cards say little and their type is often made up, the page decides */
    internal fun likelihood(wanted: TitleFacts, card: SearchResponse): Int? {
        val label = TitleLabel.read(card.name)
        val names = listOfNotNull(label.name, (card as? AnimeSearchResponse)?.otherName?.let { TitleLabel.read(it).name })
        val named = wanted.names.any { a -> names.any { TitleMatch.sameName(a, it) } }
        val year = card.year ?: label.year
        val gap = year?.let { y -> wanted.years.minOfOrNull { kotlin.math.abs(it - y) } }
        if (!named && !(gap == 0 && wanted.names.any { a -> names.any { TitleMatch.nearName(a, it) || it.startsWith(a, ignoreCase = true) || a.startsWith(it, ignoreCase = true) } })) return null
        if (label.country != null && wanted.country != null && label.country != wanted.country) return null
        if (wanted.movie == true && gap != null && gap > 1) return null
        var score = if (named) 10 else 0
        score += when (gap) {
            null -> 0
            0 -> 6
            1 -> 2
            else -> -2
        }
        val movie = TitleFacts.isMovie(card.type)
        if (movie != null && wanted.movie != null) score += if (movie == wanted.movie) 3 else -3
        if ((label.season ?: 1) == (wanted.season ?: 1)) score += 1
        if ((label.dub == DubStatus.Dubbed) == (wanted.dub == DubStatus.Dubbed)) score += 1
        return score
    }

    private suspend fun page(api: MainAPI, url: String): LoadResponse? {
        if (!isThere(api)) return null
        return guarded(api, limits.answerMs) {
            health.measure(api, ExtensionUse.Page, url, hurried = true) { LinkLoader.ask(api, limits.answerMs) { api.load(url) } }
        }
    }

    /** The movie or episode on [page], null when it does not have it or the profile may not see it */
    private suspend fun match(
        api: MainAPI, title: WantedTitle, url: String, page: LoadResponse, facts: TitleFacts, sameness: Sameness, profile: ProfileData,
        /** What the person picked for the title before, its language and audio are fine then */
        picked: OtherSource? = null,
    ): OtherMatch? {
        if (page is LiveStreamLoadResponse || page is TorrentLoadResponse) return null
        val media = MediaEntry(page.name, url, api.name, type = page.type, year = page.year, imdbId = facts.imdb, tmdbId = facts.tmdb)
        val wantedDub = if (picked != null) picked.dub else title.dub?.takeIf { it != DubStatus.None } ?: title.facts.dub
        val knowsAudio = picked != null || title.audioIsKnown
        val own = languageOf(providers().firstOrNull { it.name == title.extension })
        val language = api.lang.takeIf { own != null && languageOf(api) != own }
        val found: OtherMatch = if (page is MovieLoadResponse) {
            if (title.episode != null || page.dataUrl.isBlank()) return null
            val sameAudio = (facts.dub == DubStatus.Dubbed) == (wantedDub == DubStatus.Dubbed)
            OtherMatch(api.name, url, page.name, page.dataUrl, page.year, true, dub = facts.dub, language = language, sure = sameness != Sameness.Unsure && sameAudio && knowsAudio)
        } else {
            val lists = SameTitle.audio(wantedDub, facts.dub, facts.episodes.keys)
            lists.firstNotNullOfOrNull { (dub, sameAudio) ->
                val list = facts.episodes.getValue(dub)
                val episode = if (title.episode != null) EpisodeMatch.find(title.episode, title.episodes, title.facts.season, list, facts.season, title.facts.anime || facts.anime)
                // A film listed as a show with one episode
                else list.singleOrNull()?.let { EpisodeMatch.Found(it, sure = facts.movie == true) }
                episode?.let {
                    OtherMatch(
                        api.name, url, page.name, it.episode.data, page.year, facts.movie, it.episode.season, it.episode.number,
                        dub.takeIf { status -> status != DubStatus.None } ?: facts.dub, language, sure = it.sure && sameAudio && knowsAudio && sameness != Sameness.Unsure,
                    )
                }
            } ?: return null
        }
        return found.copy(sure = found.sure && (language == null || picked != null)).takeIf { allows(media, page.contentRating, profile.id) }
    }

    /** Loads the links of [match]. False when its extension is gone */
    suspend fun loadLinks(match: OtherMatch, byPerson: Boolean, onSubtitle: (SubtitleFile) -> Unit, onLink: (ExtractorLink) -> Unit): Boolean {
        val api = providers().firstOrNull { it.name == match.extension } ?: return false
        LinkLoader.load(api, match.data, byPerson, health, minOf(api.loadLinksTimeoutMs ?: limits.linksMs, limits.linksMs), onSubtitle = onSubtitle, onLink = onLink)
        return true
    }

    /**
     * For a download whose own links all failed: gives [use] the links of other extensions one after another, those
     * that are surely of the same movie or episode, until it returns something. Null when none did.
     */
    suspend fun <T : Any> tryEach(media: MediaEntry, playable: Playable, profile: ProfileData, use: suspend (OtherLinks) -> T?): T? = coroutineScope {
        if (!AppData.settings.value.otherExtensions || !Connection.hasNetwork()) return@coroutineScope null
        val search = search(this, WantedTitle.of(media, playable), profile)
        try {
            while (true) {
                val match = search.next() ?: return@coroutineScope null
                if (!match.sure) continue
                val links = ArrayList<ExtractorLink>()
                val subtitles = ArrayList<SubtitleFile>()
                loadLinks(match, byPerson = false, { synchronized(subtitles) { subtitles += it } }) { synchronized(links) { links += it } }
                val found = OtherLinks(match, synchronized(links) { links.toList() }, synchronized(subtitles) { subtitles.toList() })
                if (found.links.isNotEmpty()) use(found)?.let { return@coroutineScope it }
            }
            @Suppress("UNREACHABLE_CODE")
            null
        } finally {
            search.stop()
        }
    }

    /** Null when [api] fails or takes longer, whatever it throws */
    private suspend fun <T> guarded(api: MainAPI, timeoutMs: Long, block: suspend () -> T): T? = try {
        withTimeoutOrNull(timeoutMs + GRACE_MS) { block() }
    } catch (t: Throwable) {
        if (t is CancellationException && t !is TimeoutCancellationException) throw t
        AppLog.log("Other extensions: ${api.name} failed, ${t.javaClass.simpleName}")
        null
    }

    companion object {
        val shared by lazy { OtherExtensions() }

        private val MOVIES = setOf(TvType.Movie, TvType.AnimeMovie, TvType.Documentary)
        private val SHOWS = setOf(TvType.TvSeries, TvType.Anime, TvType.OVA, TvType.Cartoon, TvType.AsianDrama, TvType.Documentary)
        private val ANIME = setOf(TvType.Anime, TvType.OVA, TvType.AnimeMovie)
        private const val MAX_PAGES = 3
        private const val MAX_NAMES = 2
        private const val LOOKUP_MS = 5_000L

        /** Hardly anyone rated the many student films on TMDB, no site has those */
        private const val KNOWN_VOTES = 10

        /** So the time given to an answer runs out first and is noted */
        private const val GRACE_MS = 500L

        internal suspend fun isAllowed(media: MediaEntry, rating: String?, profileId: String): Boolean {
            val profile = Profiles.list.value.firstOrNull { it.id == profileId } ?: return false
            val maxAge = profile.maxAge ?: return true
            // Never enough to allow it, extensions can say anything
            if (rating?.let(AgeRating::atLeast)?.let { it > maxAge } == true) return false
            return ContentLimit.allows(media, profileId)
        }
    }
}
