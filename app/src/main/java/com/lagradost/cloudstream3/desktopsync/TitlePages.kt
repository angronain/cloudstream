package com.lagradost.cloudstream3.desktopsync

import com.lagradost.cloudstream3.AnimeLoadResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream4.sync.PhoneEpisode
import com.lagradost.cloudstream4.sync.PhoneTitle

/**
 * The numbers the app keeps the episodes of [response] under, next to what the extension calls them. These have to be the
 * same numbers as in ResultViewModel2.postEpisodes, which the page is shown with.
 */
fun phoneTitle(response: LoadResponse, requestedUrl: String, mainId: Int): PhoneTitle {
    val seasonNames = (response as? com.lagradost.cloudstream3.EpisodeResponse)?.seasonNames.orEmpty()
    fun shown(season: Int?) = seasonNames.firstOrNull { it.season == season }.let { if (it != null) it.displaySeason else season }
    val episodes = when (response) {
        is AnimeLoadResponse -> response.episodes.flatMap { (dub, episodes) ->
            episodes.mapIndexed { index, episode ->
                val number = episode.episode ?: (index + 1)
                val id = mainId + number + dub.id * 1_000_000 + (episode.season?.times(10_000) ?: 0)
                PhoneEpisode(id, episode.data, episode.season, number, shown(episode.season), dub.id, episode.name)
            }
        }

        is TvSeriesLoadResponse -> response.episodes.sortedBy { (it.season?.times(10_000) ?: 0) + (it.episode ?: 0) }.mapIndexed { index, episode ->
            val number = episode.episode ?: (index + 1)
            val id = mainId + (episode.season?.times(100_000) ?: 0) + number + 1
            PhoneEpisode(id, episode.data, episode.season, number, shown(episode.season), name = episode.name)
        }

        is MovieLoadResponse -> listOf(PhoneEpisode(mainId, response.dataUrl, null, null))
        // A live stream has no place to go back to, and a torrent is not the same thing on both
        else -> emptyList()
    }
    return PhoneTitle(
        mainId,
        listOf(response.url, requestedUrl).distinct(),
        response !is AnimeLoadResponse && response !is TvSeriesLoadResponse,
        // The first one keeps a number that two would have. Played by season, as the player does.
        episodes.distinctBy { it.id }.sortedBy { it.season ?: 0 },
    )
}
