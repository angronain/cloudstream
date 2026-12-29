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
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream4.together.RoomTitle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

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
