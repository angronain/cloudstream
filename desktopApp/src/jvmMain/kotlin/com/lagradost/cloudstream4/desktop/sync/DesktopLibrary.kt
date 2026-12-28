package com.lagradost.cloudstream4.desktop.sync

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.data.Position
import com.lagradost.cloudstream4.desktop.data.Rating
import com.lagradost.cloudstream4.desktop.data.SyncSnapshot
import com.lagradost.cloudstream4.desktop.data.Thumb
import com.lagradost.cloudstream4.desktop.data.ThumbMerge
import com.lagradost.cloudstream4.desktop.data.WatchList
import com.lagradost.cloudstream4.desktop.data.WatchProgress
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.sync.DesktopSyncLibrary
import com.lagradost.cloudstream4.sync.SyncList
import com.lagradost.cloudstream4.sync.SyncPlace
import com.lagradost.cloudstream4.sync.SyncPosition
import com.lagradost.cloudstream4.sync.SyncRecord
import com.lagradost.cloudstream4.sync.SyncThumb
import com.lagradost.cloudstream4.sync.SyncTitle

/**
 * The library of one profile in the terms that the phone's app shares. It is read from [snapshot] and written with
 * [merge], the same two the sync between computers uses, so the same rules decide what wins.
 */
class DesktopLibrary(private val snapshot: () -> SyncSnapshot, private val merge: (SyncSnapshot) -> Unit) : DesktopSyncLibrary {
    /** What the last [records] were made of. Phones name episodes by hash, this has the data back. */
    private var current = snapshot()

    override fun records(): Map<String, SyncRecord> {
        current = snapshot()
        return records(current).associateBy { SyncRecord.hash(it.key, 16) }
    }

    override fun take(records: List<SyncRecord>) {
        val local = current
        val bookmarks = local.bookmarks.associateBy { it.url }
        val history = local.history.associateBy { it.media.url }
        val dataByHash = HashMap<String, String>()
        (local.positions.keys + local.history.mapNotNull { it.episodeData }).forEach { dataByHash[SyncRecord.dataHash(it)] = it }

        val newBookmarks = ArrayList<MediaEntry>()
        val newLists = HashMap<String, WatchList>()
        val newHistory = ArrayList<WatchProgress>()
        val newPositions = LinkedHashMap<String, Position>()
        val newRatings = HashMap<String, Rating>()
        val changes = HashMap<String, Long>()
        for (record in newestThatFit(records, history.keys, local.history, dataByHash.keys, local.positions.size)) {
            val url = record.key.substring(2)
            val list = record.list
            val place = record.place
            val position = record.position
            when {
                record.key.startsWith(SyncRecord.BOOKMARK) -> {
                    changes["bookmark:$url"] = record.time
                    if (list != null) {
                        newBookmarks += bookmarks[url] ?: record.title!!.toMedia()
                        newLists[url] = WatchList.valueOf(list.name)
                    }
                }
                record.key.startsWith(SyncRecord.THUMB) -> {
                    changes[ThumbMerge.key(url)] = record.time
                    val before = local.ratings[url]
                    // The time of the rating stays, it is that of the stars
                    val rating = before ?: record.title?.let { Rating(bookmarks[url] ?: it.toMedia(), year = it.year, updatedAt = record.time) }
                    val next = rating?.with(record.thumb?.let { Thumb.valueOf(it.name) })
                    if (next != null && (next.stars != null || next.opinion != null)) newRatings[url] = next
                    // Nothing is left of it, for computers with an older version that do not know thumbs
                    else if (before != null) changes["rating:$url"] = record.time
                }
                record.key.startsWith(SyncRecord.HISTORY) && place == null -> changes["history:$url"] = record.time
                place != null -> {
                    val before = history[url]
                    // Without its data the episode could not be played from here
                    val data = place.data ?: dataByHash[place.hash] ?: continue
                    if (record.title!!.type in notWatched) continue
                    val same = before?.episodeData == data
                    newHistory += WatchProgress(
                        media = before?.media ?: bookmarks[url] ?: record.title!!.toMedia(),
                        // Null is a movie
                        episodeName = if (place.movie) null else before?.episodeName?.takeIf { same } ?: episodeName(place),
                        episodeData = data,
                        season = place.season,
                        episode = place.episode,
                        positionMs = place.positionMs,
                        durationMs = place.durationMs,
                        updatedAt = record.time,
                        source = before?.source,
                    )
                    dataByHash[place.hash] = data
                }
                position != null -> {
                    val data = position.data ?: dataByHash[url] ?: continue
                    val before = local.positions[data]
                    val length = maxOf(position.durationMs, before?.durationMs ?: 0, 1)
                    newPositions[data] = Position(
                        if (position.watched) length else position.positionMs,
                        if (position.watched) length else position.durationMs,
                        source = before?.source,
                        updatedAt = record.time,
                        mediaUrl = position.url ?: before?.mediaUrl,
                    )
                }
            }
        }
        if (newBookmarks.isEmpty() && newHistory.isEmpty() && newPositions.isEmpty() && changes.isEmpty()) return
        merge(
            SyncSnapshot(
                device = "phone", deviceName = "", savedAt = 0, bookmarks = newBookmarks, watchLists = newLists, ratings = newRatings,
                history = newHistory, positions = newPositions, changes = changes,
            )
        )
    }

    private fun episodeName(place: SyncPlace): String {
        val number = place.episode ?: 1
        val prefix = if (place.season != null) tr("S{0} E{1}", place.season, number) else tr("Episode {0}", number)
        return if (place.name.isNullOrBlank()) prefix else "$prefix · ${place.name}"
    }

    companion object {
        const val MAX_HISTORY = 200
        const val MAX_POSITIONS = 5_000
        /** Data at least this long, or with an address in it, does not come out the same for two titles */
        private const val UNIQUE_LENGTH = 64
        private val notWatched = setOf(TvType.Live.name, TvType.Torrent.name)

        /** The newest of [incoming] that there is room for, more would push out what is here. What is here already can always change. */
        private fun newestThatFit(
            incoming: List<SyncRecord>, titles: Set<String>, history: List<WatchProgress>, episodes: Set<String>, positions: Int,
        ): List<SyncRecord> {
            var historyRoom = MAX_HISTORY - history.size
            var positionRoom = MAX_POSITIONS - positions
            val oldest = history.minOfOrNull { it.updatedAt } ?: 0
            return incoming.sortedByDescending { it.time }.filter { record ->
                val url = record.key.substring(2)
                when {
                    record.place != null && url !in titles -> historyRoom-- > 0 || record.time > oldest
                    record.position != null && url !in episodes -> positionRoom-- > 0
                    else -> true
                }
            }
        }

        private fun SyncTitle.toMedia() = MediaEntry(name, url, api, poster, TvType.entries.firstOrNull { it.name == type }, year = year)

        private fun MediaEntry.toTitle() = SyncTitle(
            url, apiName, name.take(SyncRecord.MAX_NAME), type?.name,
            // The headers some posters need can hold cookies, so they stay here
            posterUrl?.takeIf { it.startsWith("http") && it.length <= SyncRecord.MAX_URL && SyncRecord.isClean(it) },
            year?.takeIf { it in 0..9999 },
        )

        /** Everything in [snapshot] that may leave this computer. No episode data, no sources and nothing with a secret in it. */
        fun records(snapshot: SyncSnapshot): List<SyncRecord> {
            val records = ArrayList<SyncRecord>()
            val changes = snapshot.changes
            val bookmarked = HashSet<String>()
            snapshot.bookmarks.forEach { media ->
                bookmarked += media.url
                val list = snapshot.watchLists[media.url] ?: WatchList.PlanToWatch
                records += SyncRecord(SyncRecord.BOOKMARK + media.url, changes["bookmark:" + media.url] ?: 0, media.toTitle(), list = SyncList.valueOf(list.name))
            }
            val watched = HashSet<String>()
            /** The title of an episode, if it is certain */
            val titles = HashMap<String, WatchProgress>()
            snapshot.history.forEach { progress ->
                val media = progress.media
                watched += media.url
                val data = progress.episodeData ?: return@forEach
                if (media.type?.name in notWatched) return@forEach
                titles[data] = progress
                records += SyncRecord(
                    SyncRecord.HISTORY + media.url, progress.updatedAt, media.toTitle(),
                    place = SyncPlace(
                        movie = progress.episodeName == null, hash = SyncRecord.dataHash(data), season = progress.season, episode = progress.episode,
                        positionMs = progress.positionMs.coerceAtLeast(0), durationMs = progress.durationMs.coerceAtLeast(0),
                    ),
                )
            }
            snapshot.positions.forEach { (data, position) ->
                val title = titles[data]
                val url = title?.media?.url ?: position.mediaUrl
                // Some extensions call episodes "1" and "2", which could be anything without the title
                if (url == null && "://" !in data && data.length < UNIQUE_LENGTH) return@forEach
                records += SyncRecord(
                    SyncRecord.POSITION + SyncRecord.dataHash(data), position.updatedAt,
                    position = SyncPosition(
                        position.positionMs.coerceAtLeast(0), position.durationMs.coerceAtLeast(0),
                        SyncRecord.isWatched(position.positionMs, position.durationMs),
                        url = url?.takeIf(SyncRecord::isClean), season = title?.season, episode = title?.episode,
                    ),
                )
            }
            snapshot.ratings.forEach { (url, rating) ->
                val thumb = rating.opinion ?: return@forEach
                val media = rating.media.copy(year = rating.media.year ?: rating.year)
                records += SyncRecord(SyncRecord.THUMB + url, ThumbMerge.time(rating, changes, url), media.toTitle().copy(url = url), thumb = SyncThumb.valueOf(thumb.name))
            }
            changes.forEach { (key, time) ->
                val url = key.substringAfter(':')
                when {
                    key.startsWith("bookmark:") && url !in bookmarked -> records += SyncRecord(SyncRecord.BOOKMARK + url, time)
                    key.startsWith("history:") && url !in watched -> records += SyncRecord(SyncRecord.HISTORY + url, time)
                    key.startsWith("thumb:") && snapshot.ratings[url]?.opinion == null -> records += SyncRecord(SyncRecord.THUMB + url, time)
                }
            }
            return records.filter { it.isValid() }
        }
    }
}
