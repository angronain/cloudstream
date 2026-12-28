package com.lagradost.cloudstream4.desktop.data

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.TrailerData
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream3.mvvm.logError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.ConcurrentHashMap

/** A trailer that was found, nothing of it is loaded before someone wants to see it */
data class Trailer(
    /** The page of the video, or the video itself when it is [isFile] */
    val url: String,
    val youtubeId: String? = null,
    val isFile: Boolean = false,
    val referer: String? = null,
    val headers: Map<String, String> = emptyMap(),
) {
    /** What a browser can open, null when only a player can */
    val pageUrl: String? get() = youtubeId?.let { "https://www.youtube.com/watch?v=$it" } ?: url.takeIf { !isFile && headers.isEmpty() }

    companion object {
        fun youtube(id: String) = Trailer("https://www.youtube.com/watch?v=$id", id)
    }
}

/** A video TMDB lists for a title */
data class TmdbVideo(
    val key: String,
    val site: String,
    /** Trailer, Teaser, Clip... */
    val type: String,
    val official: Boolean,
    val language: String?,
    val size: Int = 0,
    val publishedAt: String = "",
)

/** Finds trailers: the extension's own when it gives any, else those TMDB lists for exactly that title */
object Trailers {
    private const val MAX = 3
    private val limit = Semaphore(2)
    private val found = ConcurrentHashMap<String, List<Trailer>>()

    /** Nothing of these has a trailer to look for */
    private val without = setOf(TvType.Live, TvType.NSFW, TvType.Music, TvType.AudioBook, TvType.Audio, TvType.Podcast, TvType.CustomMedia)

    /**
     * The trailers of [title], the best one first and others for when that does not play. Empty when there is none, when
     * it is not sure which title it is, when TMDB cannot be reached, or when it is not for someone of [maxAge].
     */
    suspend fun find(title: RatedTitle, own: List<TrailerData> = emptyList(), maxAge: Int? = ContentLimit.maxAge): List<Trailer> {
        if (!ContentLimit.allows(title, maxAge)) return emptyList()
        ofExtension(own).let { if (it.isNotEmpty()) return it }
        if (title.type in without) return emptyList()
        val key = listOf(title.name, title.year, title.movie, title.tmdbId, title.imdbId, I18n.current, maxAge).joinToString("|")
        return try {
            found[key] ?: limit.withPermit {
                val ref = SureTitle.find(title)
                // With an age limit the very title the trailer is of has to be allowed too
                when {
                    ref == null -> emptyList()
                    !ContentLimit.allows(RatedTitle(title.name, title.year, ref.movie, ref.id), maxAge) -> return emptyList()
                    else -> ofTmdb(ref)
                }
            }.also { found[key] = it }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            logError(t)
            emptyList()
        }
    }

    private val youtube = Regex("""(?:youtu\.be/|youtube(?:-nocookie)?\.com/(?:watch\?(?:[^#]*&)?v=|v/|embed/|shorts/|live/))([\w-]{11})(?![\w-])""")

    internal fun youtubeId(url: String): String? = youtube.find(url)?.groupValues?.get(1)

    internal fun ofExtension(trailers: List<TrailerData>): List<Trailer> = trailers.mapNotNull { trailer ->
        val url = trailer.extractorUrl.trim()
        val id = youtubeId(url)
        when {
            id != null -> Trailer.youtube(id)
            !url.startsWith("https://") && !url.startsWith("http://") -> null
            else -> Trailer(url, isFile = trailer.raw, referer = trailer.referer, headers = trailer.headers)
        }
    }.distinctBy { it.url }.take(MAX)

    /** All of these in one request, the original language of a title is only known from its answer */
    private const val LANGUAGES = "en,fr,zh,cn,ja,ko,es,de,it,pt,hi,ta,te,ml,ru,uk,pl,cs,hu,ro,el,tr,ar,fa,he,th,id,vi,sv,da,no,fi,nl,null"

    private suspend fun ofTmdb(ref: TmdbRef): List<Trailer> {
        val (original, videos) = parse(Tmdb.text(ref.path, mapOf("append_to_response" to "videos", "include_video_language" to LANGUAGES)), ref.id)
        return choose(videos, I18n.current, original).map { Trailer.youtube(it.key) }
    }

    /**
     * Official trailers first, then others, then official teasers. Each in the app's language, else the original one, else
     * English, never in another. The first one that came out: a later one of a show gives away what happened before.
     */
    internal fun choose(videos: List<TmdbVideo>, language: String, original: String?): List<TmdbVideo> {
        val languages = listOfNotNull(language, original, "en").distinct()
        fun kind(video: TmdbVideo) = when {
            video.type == "Trailer" -> if (video.official) 0 else 1
            video.type == "Teaser" && video.official -> 2
            else -> -1
        }
        return videos.filter { it.site == "YouTube" && Regex("""[\w-]{11}""").matches(it.key) && it.language in languages && kind(it) >= 0 }
            .distinctBy { it.key }
            .sortedWith(compareBy({ kind(it) }, { languages.indexOf(it.language) }, { it.size < 720 }, { it.publishedAt }))
            .take(MAX)
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Video(
        val key: String? = null,
        val site: String? = null,
        val type: String? = null,
        val official: Boolean = false,
        val size: Int = 0,
        @JsonProperty("iso_639_1") val language: String? = null,
        @JsonProperty("published_at") val publishedAt: String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Videos(val results: List<Video> = emptyList())

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Answer(val id: Int? = null, @JsonProperty("original_language") val language: String? = null, val videos: Videos = Videos())

    /** The original language of the title [id] and its videos */
    internal fun parse(text: String, id: Int): Pair<String?, List<TmdbVideo>> {
        val answer = mapper.readValue<Answer>(text)
        check(answer.id == id) { "TMDB has no title $id" }
        return answer.language to answer.videos.results.mapNotNull {
            TmdbVideo(it.key ?: return@mapNotNull null, it.site.orEmpty(), it.type.orEmpty(), it.official, it.language, it.size, it.publishedAt.orEmpty())
        }
    }
}
