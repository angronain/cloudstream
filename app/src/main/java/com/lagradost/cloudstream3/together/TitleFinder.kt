package com.lagradost.cloudstream3.together

import android.content.Context
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.desktopsync.AgeLimit
import com.lagradost.cloudstream3.desktopsync.LimitedTitle
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.ui.APIRepository
import com.lagradost.cloudstream3.ui.home.HomeViewModel
import com.lagradost.cloudstream3.utils.AppContextUtils.filterProviderByPreferredMedia
import com.lagradost.cloudstream3.utils.DOWNLOAD_EPISODE_CACHE
import com.lagradost.cloudstream3.utils.DOWNLOAD_HEADER_CACHE
import com.lagradost.cloudstream3.utils.DataStore.getKey
import com.lagradost.cloudstream3.utils.DataStore.getKeys
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager
import com.lagradost.cloudstream4.together.RoomTitle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** A video on this device that is what the room watches */
data class FoundDownload(val name: String, val episode: DownloadObjects.DownloadEpisodeCached)

/** One of the person's own pages that can be what the room watches */
data class FoundTitle(val card: SearchResponse, val isInLibrary: Boolean, val isSure: Boolean)

/**
 * Looks for what a room watches among what this person has themselves. It only ever lists, nothing opens before somebody
 * chose it.
 */
object TitleFinder {
    private const val MOST = 12

    private fun LimitedTitle.toRoomTitle() = RoomTitle(name, year, movie, tmdbId, imdbId)

    /** Null if [found] is something else. True if it is this one for sure, false if only its name says so. */
    internal fun matches(title: RoomTitle, found: RoomTitle): Boolean? {
        if (!title.isSameTitle(found)) return null
        // Titles of the same name are told apart by the year or the id, which the comparison has looked at if both have them
        val byId = title.imdbId != null && found.imdbId != null || title.tmdbId != null && found.tmdbId != null && title.movie != null && found.movie != null
        return byId || title.year != null && found.year != null
    }

    /** The cards that match, sure ones first and otherwise in the order they came in */
    internal fun <T : SearchResponse> pick(title: RoomTitle, cards: List<T>, isInLibrary: Boolean, titleOf: (T) -> LimitedTitle = AgeLimit::titleOf): List<FoundTitle> =
        cards.distinctBy { it.apiName to it.url }
            .mapNotNull { card -> matches(title, titleOf(card).toRoomTitle())?.let { FoundTitle(card, isInLibrary, it) } }
            .sortedByDescending { it.isSure }.take(MOST)

    /** The episode among [episodes] that the room watches, or the movie. [headers] say what each of them belongs to. */
    internal fun pickDownloads(title: RoomTitle, headers: List<DownloadObjects.DownloadHeaderCached>, episodes: List<DownloadObjects.DownloadEpisodeCached>): List<FoundDownload> {
        val names = headers.associateBy { it.id }
        return episodes.mapNotNull { episode ->
            val header = names[episode.parentId] ?: return@mapNotNull null
            val movie = AgeLimit.isMovie(header.type)
            val number = episode.episode.takeIf { movie != true && it > 0 }
            val found = RoomTitle(header.name, null, if (number != null) false else movie, season = episode.season.takeIf { number != null }, episode = number)
            if (title.isSameEpisode(found)) FoundDownload(header.name, episode) else null
        }
    }

    suspend fun inDownloads(context: Context, title: RoomTitle): List<FoundDownload> = withContext(Dispatchers.IO) {
        val headers = context.getKeys(DOWNLOAD_HEADER_CACHE).mapNotNull { context.getKey<DownloadObjects.DownloadHeaderCached>(it) }
        val episodes = context.getKeys(DOWNLOAD_EPISODE_CACHE).mapNotNull { context.getKey<DownloadObjects.DownloadEpisodeCached>(it) }
        val found = pickDownloads(title, headers, episodes).filter { download ->
            // All of it, as the list of downloads has it
            VideoDownloadManager.getDownloadFileInfo(context, download.episode.id)?.let { it.fileLength > 1024 && it.fileLength + 1024 >= it.totalBytes } == true
        }
        AgeLimit.filter(found) { LimitedTitle(it.name, title.year, title.movie) }
    }

    suspend fun inLibrary(title: RoomTitle): List<FoundTitle> = withContext(Dispatchers.IO) {
        val cards: List<SearchResponse> = HomeViewModel.getResumeWatching().orEmpty().filter { !it.isFromDownload } +
                DataStoreHelper.getAllBookmarkedData() + DataStoreHelper.getAllFavorites() + DataStoreHelper.getAllSubscriptions()
        val found = pick(title, cards, isInLibrary = true)
        val allowed = AgeLimit.filter(found.map { it.card }).toSet()
        found.filter { it.card in allowed }
    }

    /** Asks the installed extensions, those that the person's own search asks too. They leave out what the age limit does not allow. */
    suspend fun inExtensions(context: Context, title: RoomTitle): List<FoundTitle> = withContext(Dispatchers.IO) {
        val cards = context.filterProviderByPreferredMedia(hasHomePageIsRequired = false).filter { AgeLimit.allows(it) }.amap { api ->
            (APIRepository(api).search(title.name, 1) as? Resource.Success)?.value?.items.orEmpty()
        }
        pick(title, cards.flatten(), isInLibrary = false)
    }
}
