package com.lagradost.cloudstream4.desktop.data

import com.fasterxml.jackson.databind.JsonNode
import com.lagradost.cloudstream3.mapper
import java.util.Base64

/** Where a title is on the user's AniList, [score] is out of 100 and 0 when not rated */
data class AniListEntry(val status: String, val progress: Int = 0, val repeat: Int = 0, val score: Int = 0, val updatedAt: Long? = null)

/** An anime on AniList, which has one for each season */
data class AniListMedia(
    val id: Int,
    val titles: List<String> = emptyList(),
    val synonyms: List<String> = emptyList(),
    val year: Int? = null,
    /** Null while more are coming */
    val episodes: Int? = null,
    val format: String? = null,
    val finished: Boolean = false,
    val entry: AniListEntry? = null,
) {
    val isMovie: Boolean get() = format == "MOVIE"
}

/** What to change on the user's list, null stays as it is */
data class AniListChange(val status: String? = null, val progress: Int? = null, val repeat: Int? = null, val score: Int? = null)

/** What to send to AniList and when, without the network so it can be tested */
object AniListRules {
    private const val MEDIA = "id title{romaji english native} synonyms episodes status format startDate{year}"
    private const val ENTRY = "status progress repeat score(format:POINT_100) updatedAt"

    // Requests

    private fun body(query: String, variables: Map<String, Any?> = emptyMap()) = mapOf("query" to query, "variables" to variables)

    fun viewer() = body("query{Viewer{id name}}")

    /** By AniList or MyAnimeList id, with the user's entry when [signedIn] */
    fun media(anilist: Int?, mal: Int?, signedIn: Boolean): Map<String, Any> {
        val (argument, id) = if (anilist != null) "id" to anilist else "idMal" to requireNotNull(mal)
        return body("query(\$id:Int){Media($argument:\$id,type:ANIME){$MEDIA${entry(signedIn)}}}", mapOf("id" to id))
    }

    fun search(name: String, signedIn: Boolean) =
        body("query(\$search:String){Page(perPage:25){media(search:\$search,type:ANIME){$MEDIA${entry(signedIn)}}}}", mapOf("search" to name))

    private fun entry(signedIn: Boolean) = if (signedIn) " mediaListEntry{$ENTRY}" else ""

    fun lists(userId: Int) =
        body("query(\$user:Int){MediaListCollection(userId:\$user,type:ANIME){lists{entries{$ENTRY media{$MEDIA}}}}}", mapOf("user" to userId))

    fun save(mediaId: Int, change: AniListChange): Map<String, Any> {
        // Only what changes is in the query, a null would erase what is on AniList
        val values = listOfNotNull(
            Triple("mediaId", "Int", mediaId),
            change.status?.let { Triple("status", "MediaListStatus", it) },
            change.progress?.let { Triple("progress", "Int", it) },
            change.repeat?.let { Triple("repeat", "Int", it) },
            // Out of 100 whichever way the user shows scores
            change.score?.let { Triple("scoreRaw", "Int", it) },
        )
        val declared = values.joinToString(",") { "\$${it.first}:${it.second}" }
        val passed = values.joinToString(",") { "${it.first}:\$${it.first}" }
        return body("mutation($declared){SaveMediaListEntry($passed){id}}", values.associate { it.first to it.third })
    }

    // Answers

    fun readMedia(node: JsonNode): AniListMedia? {
        val title = node.path("title")
        return AniListMedia(
            node.path("id").takeIf { it.isInt }?.asInt() ?: return null,
            listOf("english", "romaji", "native").mapNotNull { title.path(it).textValue() }.distinct(),
            node.path("synonyms").mapNotNull { it.textValue() },
            node.path("startDate").path("year").takeIf { it.isInt }?.asInt(),
            node.path("episodes").takeIf { it.isInt }?.asInt(),
            node.path("format").textValue(),
            node.path("status").textValue() == "FINISHED",
            readEntry(node.path("mediaListEntry")),
        )
    }

    fun readEntry(node: JsonNode): AniListEntry? = AniListEntry(
        node.path("status").textValue() ?: return null,
        node.path("progress").asInt(), node.path("repeat").asInt(), node.path("score").asInt(),
        node.path("updatedAt").takeIf { it.isNumber && it.asLong() > 0 }?.let { it.asLong() * 1000 },
    )

    /** The user's lists by AniList id. A title in a custom list comes several times. */
    fun readLists(data: JsonNode): Map<Int, AniListMedia> = data.path("MediaListCollection").path("lists")
        .flatMap { it.path("entries") }
        .mapNotNull { node -> readMedia(node.path("media"))?.copy(entry = readEntry(node)) }
        .associateBy { it.id }

    // Which anime

    private val YEAR = Regex("""\s*\((\d{4})\)\s*$""")

    /** Letters and digits only, sites write the same title in many ways. Years added to tell remakes apart are left out */
    private fun plain(title: String) = title.replace(YEAR, "").lowercase().replace('×', 'x').filter { it.isLetterOrDigit() }

    /**
     * The one of [found] that is [name], null when none or several could be: writing on the wrong title of someone's
     * list is worse than leaving it out. [year] is when the show started, the later seasons are found by their name.
     */
    fun match(found: List<AniListMedia>, name: String, year: Int?, season: Int?, movie: Boolean): AniListMedia? {
        if (season == 0) return null
        val wantedYear = year ?: YEAR.find(name)?.groupValues?.get(1)?.toInt()
        val candidates = found.filter { it.isMovie == movie && it.format != "MUSIC" }
        val base = plain(name)
        if (base.isEmpty()) return null
        val later = season != null && season > 1
        // Some extensions have a page for each season, whose name says which one it is
        val names = if (later && !SEASON_IN_NAME.containsMatchIn(name)) {
            setOf("${base}season$season", "$base${ordinal(season!!)}season", "$base$season")
        } else setOf(base)
        val checksYear = names == setOf(base) && !later && wantedYear != null
        fun fits(media: AniListMedia) = !checksYear || media.year != null && kotlin.math.abs(media.year - wantedYear!!) <= 1
        val byTitle = candidates.filter { media -> media.titles.any { plain(it) in names } }
        val matches = byTitle.ifEmpty { candidates.filter { media -> media.synonyms.any { plain(it) in names } } }
        return matches.filter(::fits).distinctBy { it.id }.singleOrNull()
    }

    private val SEASON_IN_NAME = Regex("""(?i)\bseason\s*\d|\b\d+(st|nd|rd|th) season""")

    private fun ordinal(n: Int) = when {
        n % 100 in 11..13 -> "${n}th"
        n % 10 == 1 -> "${n}st"
        n % 10 == 2 -> "${n}nd"
        n % 10 == 3 -> "${n}rd"
        else -> "${n}th"
    }

    // What changes

    /** After [episode] was watched to the end, null when there is nothing to change. Progress never goes down. */
    fun afterEpisode(media: AniListMedia, episode: Int?): AniListChange? {
        val number = episode ?: if (media.isMovie || media.episodes == 1) 1 else return null
        // More episodes than the season has means they are counted across seasons, so which one it was is not known
        if (number < 1 || media.episodes != null && number > media.episodes) return null
        val last = number == media.episodes
        val entry = media.entry ?: return AniListChange(if (last) "COMPLETED" else "CURRENT", number)
        return when (entry.status) {
            // Watched again without the user saying so on AniList, that is theirs to decide
            "COMPLETED" -> null
            "REPEATING" -> when {
                last -> AniListChange("COMPLETED", number, entry.repeat + 1)
                number > entry.progress -> AniListChange(progress = number)
                else -> null
            }
            else -> when {
                last -> AniListChange("COMPLETED", number)
                number > entry.progress -> AniListChange("CURRENT".takeIf { it != entry.status }, number)
                else -> null
            }
        }
    }

    /**
     * To send the app's [list] and [stars] (out of 5) for a title. AniList may know more than the app, so a list only
     * moves a title forward: nothing leaves Completed, and Plan to watch only adds titles that are in no list.
     */
    fun forLibrary(media: AniListMedia, list: WatchList?, stars: Float?): AniListChange? {
        val entry = media.entry
        val status = when (list) {
            WatchList.PlanToWatch -> "PLANNING".takeIf { entry == null }
            WatchList.Watching -> "CURRENT".takeIf { entry == null || entry.status == "PLANNING" }
            WatchList.Completed -> "COMPLETED".takeIf { media.finished && entry?.status != "COMPLETED" && entry?.status != "REPEATING" }
            WatchList.OnHold -> "PAUSED".takeIf { entry == null || entry.status == "PLANNING" || entry.status == "CURRENT" }
            WatchList.Dropped -> "DROPPED".takeIf { entry == null || entry.status in setOf("PLANNING", "CURRENT", "PAUSED") }
            null -> null
        }
        // AniList only keeps scores of titles in a list
        val inList = entry != null || status != null
        // Scores there can be finer than half stars, one that comes to the same stays
        val score = stars?.let { (it * 20).toInt().coerceIn(1, 100) }?.takeIf { inList && (entry == null || entry.score == 0 || stars(entry.score) != stars) }
        if (status == null && score == null) return null
        return AniListChange(status, media.episodes.takeIf { status == "COMPLETED" }, score = score)
    }

    /** A score out of 100 as half stars out of 5 */
    fun stars(score: Int): Float = (Math.round(score / 10f) / 2f).coerceIn(0.5f, 5f)

    // Signing in

    /** The token in what the user pasted, which can be the whole address of the page. Null if it is not one. */
    fun token(pasted: String): String? {
        val text = pasted.trim().removePrefix("Bearer ").trim()
        val token = Regex("""access_token=([^&\s]+)""").find(text)?.groupValues?.get(1) ?: text
        return token.takeIf { Regex("""[\w-]+\.[\w-]+\.[\w-]+""").matches(it) }
    }

    /** When [token] stops working, it says so itself. Null if it cannot be read. */
    fun expiresAt(token: String): Long? = runCatching {
        mapper.readTree(Base64.getUrlDecoder().decode(token.split('.')[1])).path("exp").takeIf { it.isNumber }?.let { (it.asDouble() * 1000).toLong() }
    }.getOrNull()

    /** The page where the user allows the app, null when [clientId] is not one */
    fun authorizeUrl(clientId: String): String? = clientId.trim().takeIf { id -> id.isNotEmpty() && id.all { it in '0'..'9' } }
        ?.let { "https://anilist.co/api/v2/oauth/authorize?client_id=$it&response_type=token" }

    /** AniList answers 400 or 401 when it does not accept the token */
    fun refusesToken(code: Int, message: String?): Boolean =
        code == 401 || code == 400 && message?.contains("invalid token", ignoreCase = true) == true

    /** How long to wait when AniList says there were too many requests, a minute when it does not say */
    fun retryAfterMs(header: String?): Long = ((header?.trim()?.toLongOrNull() ?: 60) + 1).coerceIn(1, 180) * 1000
}
