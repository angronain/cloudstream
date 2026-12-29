package com.lagradost.cloudstream3.together

import android.content.Context
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.getImdbId
import com.lagradost.cloudstream3.LoadResponse.Companion.getTMDbId
import com.lagradost.cloudstream3.LoadResponse.Companion.isMovie
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.desktopsync.AgeLimit
import com.lagradost.cloudstream3.ui.player.ExtractorUri
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.utils.AppContextUtils.getShortSeasonText
import com.lagradost.cloudstream4.together.RoomTitle

/** What the videos of a playlist are called for the others in a room. Empty if there is one that nobody else could have, like a channel. */
internal fun roomTitlesOf(videos: List<*>, response: LoadResponse?): List<RoomTitle> {
    if (response?.type == TvType.Live) return emptyList()
    val titles = videos.mapNotNull { video ->
        when (video) {
            is ResultEpisode -> roomTitleOf(video, response)
            is ExtractorUri -> roomTitleOf(video)
            else -> null
        }
    }
    // Their places have to stay those of the playlist
    return if (titles.size == videos.size) titles else emptyList()
}

/** Null for a show, which begins with one of its episodes */
internal fun movieTitleOf(response: LoadResponse): RoomTitle? {
    if (!response.isMovie() || response.type == TvType.Live) return null
    return RoomTitle(response.name, response.year, true, response.getTMDbId()?.toIntOrNull(), response.getImdbId()?.takeIf { it.startsWith("tt") }).cleaned()
}

private fun roomTitleOf(video: ResultEpisode, response: LoadResponse?): RoomTitle? {
    if (video.tvType == TvType.Live) return null
    val name = response?.name ?: video.headerName
    val movie = if (response?.isMovie() == true) true else AgeLimit.isMovie(video.tvType)
    val episode = video.episode.takeIf { movie != true && it > 0 }
    return RoomTitle(
        name, response?.year, if (episode != null) false else movie,
        response?.getTMDbId()?.toIntOrNull(), response?.getImdbId()?.takeIf { it.startsWith("tt") }, video.season.takeIf { episode != null }, episode,
    ).cleaned()
}

/** A download knows what it is, any other file is only known by its name */
private fun roomTitleOf(video: ExtractorUri): RoomTitle? {
    if (video.tvType == TvType.Live) return null
    val name = video.headerName ?: return roomTitleOfFile(video.displayName ?: video.name)
    val movie = AgeLimit.isMovie(video.tvType)
    val episode = video.episode.takeIf { movie != true }
    return RoomTitle(name, null, if (episode != null) false else movie, season = video.season.takeIf { episode != null }, episode = episode).cleaned()
}

private val EXTENSION = Regex("""\.[A-Za-z0-9]{2,4}$""")
private val EPISODE = Regex("""(?i)[\s._\-\[(]+s(\d{1,2})[\s._]?e(\d{1,4})\b.*""")
private val YEAR = Regex("""[\s._\-\[(]+((?:19|20)\d{2})(?![0-9p]).*""")

/** "A.Film.2010.1080p.mkv" and "A Show S02E05.mkv", as most files are called */
internal fun roomTitleOfFile(file: String): RoomTitle {
    val text = file.replace(EXTENSION, "")
    fun plain(name: String) = name.replace('.', ' ').replace('_', ' ').trim()
    EPISODE.find(text)?.takeIf { it.range.first > 0 }?.let { found ->
        val show = text.take(found.range.first)
        val year = YEAR.find(show)?.takeIf { it.range.first > 0 }
        val name = if (year == null) show else show.take(year.range.first)
        return RoomTitle(plain(name), year?.groupValues?.get(1)?.toInt(), false, season = found.groupValues[1].toInt(), episode = found.groupValues[2].toInt()).cleaned()
    }
    val year = YEAR.find(text)?.takeIf { it.range.first > 0 } ?: return RoomTitle(plain(text)).cleaned()
    return RoomTitle(plain(text.take(year.range.first)), year.groupValues[1].toInt(), true).cleaned()
}

/** "A Show, S2:E5" */
internal fun RoomTitle.text(context: Context): String =
    listOfNotNull(name + (year?.takeIf { movie != false }?.let { " ($it)" } ?: ""), context.getShortSeasonText(episode, season)).joinToString(", ")
