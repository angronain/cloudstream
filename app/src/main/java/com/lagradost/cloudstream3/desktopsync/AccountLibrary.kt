package com.lagradost.cloudstream3.desktopsync

import com.lagradost.cloudstream3.APIHolder.getApiFromNameNull
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKeys
import com.lagradost.cloudstream3.CloudStreamApp.Companion.removeKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.ui.WatchType
import com.lagradost.cloudstream3.ui.result.VideoWatchState
import com.lagradost.cloudstream3.ui.result.getLoadResponseIdFromUrl
import com.lagradost.cloudstream3.utils.DOWNLOAD_HEADER_CACHE
import com.lagradost.cloudstream3.utils.DOWNLOAD_HEADER_CACHE_BACKUP
import com.lagradost.cloudstream3.utils.DataStoreHelper.BookmarkedData
import com.lagradost.cloudstream3.utils.DataStoreHelper.PosDur
import com.lagradost.cloudstream3.utils.RESULT_RESUME_WATCHING
import com.lagradost.cloudstream3.utils.RESULT_WATCH_STATE
import com.lagradost.cloudstream3.utils.RESULT_WATCH_STATE_DATA
import com.lagradost.cloudstream3.utils.VIDEO_POS_DUR
import com.lagradost.cloudstream3.utils.VIDEO_WATCH_STATE
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import com.lagradost.cloudstream4.sync.PhoneBookmark
import com.lagradost.cloudstream4.sync.PhonePosition
import com.lagradost.cloudstream4.sync.PhoneResume
import com.lagradost.cloudstream4.sync.PhoneStore
import com.lagradost.cloudstream4.sync.PhoneThumb
import com.lagradost.cloudstream4.sync.SyncList
import com.lagradost.cloudstream4.sync.SyncThumb
import com.lagradost.cloudstream4.sync.SyncTitle

/**
 * The stored library of the account with the key index [account], which does not have to be the one in use. Mostly the
 * same keys as DataStoreHelper, which only knows the account in use and would take each change for one by the user.
 */
class AccountLibrary(private val account: String) : PhoneStore {
    /** When the episodes in Continue watching were watched, for positions from before their time was kept */
    private var resumeTimes: Map<Int, Long> = emptyMap()

    private fun ids(kind: String): List<Int> {
        val folder = "$account/$kind"
        return getKeys(folder).orEmpty().mapNotNull { it.removePrefix("$folder/").toIntOrNull() }
    }

    override fun bookmarks() = ids(RESULT_WATCH_STATE_DATA).mapNotNull(::bookmark)

    override fun bookmark(id: Int): PhoneBookmark? {
        val list = lists[WatchType.fromInternalId(getKey<Int>("$account/$RESULT_WATCH_STATE", id.toString()))] ?: return null
        val data = getKey<BookmarkedData>("$account/$RESULT_WATCH_STATE_DATA", id.toString()) ?: return null
        val title = SyncTitle(data.url, data.apiName, data.name, data.type?.name, data.posterUrl, data.year)
        return PhoneBookmark(id, title, list, maxOf(data.latestUpdatedTime, data.bookmarkedTime))
    }

    override fun bookmarkRemoval(id: Int) = LibraryTimes.get(account, LibraryTimes.BOOKMARK_REMOVED, id)

    override fun setBookmark(id: Int, title: SyncTitle, list: SyncList, time: Long) {
        val before = getKey<BookmarkedData>("$account/$RESULT_WATCH_STATE_DATA", id.toString())
        val data = before?.copy(latestUpdatedTime = time) ?: BookmarkedData(
            bookmarkedTime = time,
            id = id,
            latestUpdatedTime = time,
            name = title.name,
            url = title.url,
            apiName = title.api,
            type = title.tvType,
            posterUrl = title.poster,
            year = title.year,
        )
        setKey("$account/$RESULT_WATCH_STATE_DATA", id.toString(), data)
        setKey("$account/$RESULT_WATCH_STATE", id.toString(), lists.entries.first { it.value == list }.key.internalId)
    }

    override fun removeBookmark(id: Int, time: Long) {
        removeKey("$account/$RESULT_WATCH_STATE", id.toString())
        removeKey("$account/$RESULT_WATCH_STATE_DATA", id.toString())
        LibraryTimes.set(account, LibraryTimes.BOOKMARK_REMOVED, id, time)
    }

    override fun thumbs() = ids(TitleThumbs.FOLDER).mapNotNull(::thumb)

    override fun thumb(id: Int): PhoneThumb? {
        val data = getKey<TitleThumb>("$account/${TitleThumbs.FOLDER}", id.toString()) ?: return null
        return PhoneThumb(id, SyncTitle(data.url, data.apiName, data.name, data.type, data.posterUrl, data.year), data.thumb, data.time)
    }

    override fun thumbRemoval(id: Int) = LibraryTimes.get(account, LibraryTimes.THUMB_REMOVED, id)

    override fun setThumb(id: Int, title: SyncTitle, thumb: SyncThumb, time: Long) = setKey(
        "$account/${TitleThumbs.FOLDER}", id.toString(),
        TitleThumb(id, title.url, title.api, title.name, title.type, title.poster, title.year, thumb, time)
    )

    override fun removeThumb(id: Int, time: Long) {
        removeKey("$account/${TitleThumbs.FOLDER}", id.toString())
        LibraryTimes.set(account, LibraryTimes.THUMB_REMOVED, id, time)
    }

    private fun header(id: Int) = getKey<DownloadObjects.DownloadHeaderCached>(DOWNLOAD_HEADER_CACHE, id.toString())
        ?: getKey<DownloadObjects.DownloadHeaderCached>(DOWNLOAD_HEADER_CACHE_BACKUP, id.toString())

    override fun resumes() = ids(RESULT_RESUME_WATCHING).mapNotNull(::resume).also { resumes ->
        resumeTimes = resumes.mapNotNull { resume -> resume.episodeId?.let { it to resume.time } }.toMap()
    }

    override fun resume(id: Int): PhoneResume? {
        val resume = getKey<DownloadObjects.ResumeWatching>("$account/$RESULT_RESUME_WATCHING", id.toString()) ?: return null
        val title = header(id)?.let { SyncTitle(it.url, it.apiName, it.name, it.type.name, it.poster) }
        return PhoneResume(id, title, resume.episodeId, resume.season, resume.episode, resume.updateTime)
    }

    override fun resumeRemoval(id: Int) = LibraryTimes.get(account, LibraryTimes.RESUME_REMOVED, id)

    override fun setResume(id: Int, title: SyncTitle, episodeId: Int, season: Int?, episode: Int?, time: Long) {
        // Continue watching has its names and posters from here
        if (header(id) == null) {
            setKey(
                DOWNLOAD_HEADER_CACHE, id.toString(),
                DownloadObjects.DownloadHeaderCached(
                    apiName = title.api,
                    url = title.url,
                    type = title.tvType ?: TvType.Others,
                    name = title.name,
                    poster = title.poster,
                    id = id,
                    cacheTime = System.currentTimeMillis(),
                )
            )
        }
        val before = getKey<DownloadObjects.ResumeWatching>("$account/$RESULT_RESUME_WATCHING", id.toString())
        setKey(
            "$account/$RESULT_RESUME_WATCHING", id.toString(),
            DownloadObjects.ResumeWatching(id, episodeId, episode, season, time, before?.isFromDownload == true && before.episodeId == episodeId)
        )
    }

    override fun removeResume(id: Int, time: Long) {
        removeKey("$account/$RESULT_RESUME_WATCHING", id.toString())
        LibraryTimes.set(account, LibraryTimes.RESUME_REMOVED, id, time)
    }

    override fun position(id: Int): PhonePosition? {
        val position = getKey<PosDur>("$account/$VIDEO_POS_DUR", id.toString())
        val watched = getKey<VideoWatchState>("$account/$VIDEO_WATCH_STATE", id.toString()) == VideoWatchState.Watched
        val time = LibraryTimes.get(account, LibraryTimes.POSITION, id)?.time
        if (position == null && !watched && time == null) return null
        return PhonePosition(position?.position ?: 0, position?.duration ?: 0, watched, time ?: resumeTimes[id] ?: 0)
    }

    override fun setPosition(id: Int, position: PhonePosition) {
        if (position.watched) {
            setKey("$account/$VIDEO_WATCH_STATE", id.toString(), VideoWatchState.Watched)
        } else {
            removeKey("$account/$VIDEO_WATCH_STATE", id.toString())
            if (position.durationMs > 0) setKey("$account/$VIDEO_POS_DUR", id.toString(), PosDur(position.positionMs, position.durationMs))
        }
        LibraryTimes.set(account, LibraryTimes.POSITION, id, position.time)
    }

    override fun titleId(title: SyncTitle): Int? {
        // Its address is a part of the number
        getApiFromNameNull(title.api) ?: return null
        return getLoadResponseIdFromUrl(title.url, title.api)
    }

    override fun moveTitle(from: Int, to: Int) {
        val state = "$account/$RESULT_WATCH_STATE"
        val data = "$account/$RESULT_WATCH_STATE_DATA"
        val resume = "$account/$RESULT_RESUME_WATCHING"
        getKey<BookmarkedData>(data, from.toString())?.let { bookmark ->
            if (getKey<BookmarkedData>(data, to.toString()) == null) {
                setKey(data, to.toString(), bookmark.copy(id = to))
                setKey(state, to.toString(), getKey<Int>(state, from.toString()))
            }
            removeKey(data, from.toString())
            removeKey(state, from.toString())
        }
        val thumbs = "$account/${TitleThumbs.FOLDER}"
        getKey<TitleThumb>(thumbs, from.toString())?.let { thumb ->
            if (getKey<TitleThumb>(thumbs, to.toString()) == null) setKey(thumbs, to.toString(), thumb.copy(id = to))
            removeKey(thumbs, from.toString())
        }
        // Its episode was counted from the old number, so it is written again from the page
        removeKey(resume, from.toString())
    }

    private val SyncTitle.tvType get() = TvType.entries.firstOrNull { it.name == type }

    private companion object {
        val lists = mapOf(
            WatchType.WATCHING to SyncList.Watching,
            WatchType.COMPLETED to SyncList.Completed,
            WatchType.ONHOLD to SyncList.OnHold,
            WatchType.DROPPED to SyncList.Dropped,
            WatchType.PLANTOWATCH to SyncList.PlanToWatch,
        )
    }
}
