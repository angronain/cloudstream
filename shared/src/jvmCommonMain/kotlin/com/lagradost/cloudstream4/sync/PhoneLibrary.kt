package com.lagradost.cloudstream4.sync

import kotlinx.serialization.Serializable

/** An episode as the Android app sees it, or a movie. [data] is what the extension calls it, the same text as on desktop. */
data class PhoneEpisode(
    /** The number Android keeps its progress under */
    val id: Int,
    val data: String,
    val season: Int?,
    val episode: Int?,
    /** The season as it is shown, some extensions number them differently */
    val shownSeason: Int? = season,
    /** Episodes in another dub have other numbers and other data */
    val dub: Int = 0,
    val name: String? = null,
)

/** A title page the Android app loaded, the only place where its own numbers and the extension's names are side by side */
class PhoneTitle(
    val id: Int,
    /** What was asked for, and what the extension calls the page itself. Either can be how the desktop app knows it. */
    val urls: List<String>,
    val movie: Boolean,
    /** In the order they are played */
    val episodes: List<PhoneEpisode>,
)

/** What Android has under one of its numbers, [time] is 0 for what is older than the change times */
data class PhoneBookmark(val id: Int, val title: SyncTitle, val list: SyncList, val time: Long)
data class PhoneThumb(val id: Int, val title: SyncTitle, val thumb: SyncThumb, val time: Long)
data class PhoneResume(val id: Int, val title: SyncTitle?, val episodeId: Int?, val season: Int?, val episode: Int?, val time: Long)
data class PhonePosition(val positionMs: Long, val durationMs: Long, val watched: Boolean, val time: Long)

/** [finished] is the last episode when a show or movie left the list because it was watched to its end */
data class PhoneRemoval(val time: Long, val finished: Int? = null)

/** The library of one account in the Android app. Writing here is not a change by the user, so the given time is kept. */
interface PhoneStore {
    fun bookmarks(): List<PhoneBookmark>
    fun bookmark(id: Int): PhoneBookmark?
    fun bookmarkRemoval(id: Int): PhoneRemoval?
    fun thumbs(): List<PhoneThumb>
    fun thumb(id: Int): PhoneThumb?
    fun thumbRemoval(id: Int): PhoneRemoval?
    fun resumes(): List<PhoneResume>
    fun resume(id: Int): PhoneResume?
    fun resumeRemoval(id: Int): PhoneRemoval?
    fun position(id: Int): PhonePosition?

    fun setBookmark(id: Int, title: SyncTitle, list: SyncList, time: Long)
    fun removeBookmark(id: Int, time: Long)
    fun setThumb(id: Int, title: SyncTitle, thumb: SyncThumb, time: Long)
    fun removeThumb(id: Int, time: Long)
    fun setResume(id: Int, title: SyncTitle, episodeId: Int, season: Int?, episode: Int?, time: Long)
    fun removeResume(id: Int, time: Long)
    fun setPosition(id: Int, position: PhonePosition)

    /** The number Android gives a title it has not loaded yet, null if its extension is not installed */
    fun titleId(title: SyncTitle): Int?

    /** A title turned out to have another number than [titleId] said, everything set under the old one moves */
    fun moveTitle(from: Int, to: Int)
}

/**
 * Keeps what syncs of one Android account. Android files everything under numbers of its own and does not know what the
 * extension calls an episode, except while a title's page is loaded. So this has a copy of the synced library in terms
 * both apps share, takes in what changed on the phone ([collect]), and writes what came from the desktop app to the phone
 * once it is certain where it belongs ([apply]). Until then it waits here, it is never filed under a guess.
 */
class PhoneLibrary(private val store: PhoneStore, state: State = State(), private val since: Long = 0, private val now: () -> Long = System::currentTimeMillis) :
    PhoneSyncLibrary {
    @Serializable
    data class State(val records: List<SyncRecord> = emptyList(), val titles: Map<String, Title> = emptyMap()) {
        fun text() = encode(this).toString(Charsets.UTF_8)

        companion object {
            /** Empty if [text] is broken, the next sync fills it again */
            fun read(text: String): State = runCatching { decode<State>(text.toByteArray()) }.getOrDefault(State())
        }
    }

    /** [certain] once its page was loaded or the user has it in the library, until then the number is what Android would make of its url */
    @Serializable
    data class Title(val id: Int, val certain: Boolean, val movie: Boolean? = null, val episodes: List<Episode> = emptyList())

    /** [key] is the start of the hash of its data, enough to find it among the user's own */
    @Serializable
    data class Episode(val id: Int, val key: String, val season: Int? = null, val episode: Int? = null, val shown: Int? = null, val dub: Int = 0)

    private val records = LinkedHashMap<String, SyncRecord>().apply { state.records.forEach { put(it.key, it) } }
    private val titles = LinkedHashMap(state.titles)

    /** The pages loaded since the app started, the only ones whose episode data is known */
    private val loaded = object : LinkedHashMap<Int, PhoneTitle>() {
        override fun removeEldestEntry(eldest: Map.Entry<Int, PhoneTitle>) = size > 40
    }

    /** Titles that need their page before their place can be synced */
    private val waiting = LinkedHashMap<String, SyncTitle>()

    @Synchronized
    fun state(): State {
        // A phone holds as many positions as the desktop app does
        val positions = records.values.filter { it.position != null }
        val dropped = if (positions.size <= MAX_POSITIONS) emptySet() else positions.sortedBy { it.time }.take(positions.size - MAX_POSITIONS).toSet()
        val kept = records.values.filter { it !in dropped }
        val used = kept.mapNotNullTo(HashSet()) { it.title?.url }
        // A page's episodes can be loaded again, so only the latest are kept
        val recent = titles.filter { it.value.episodes.isNotEmpty() }.keys.toList().takeLast(MAX_TITLES).toSet()
        return State(kept, titles.filterKeys { it in used }.mapValues { (url, title) -> if (url in recent) title else title.copy(episodes = emptyList()) })
    }

    @Synchronized
    override fun records(): Map<String, SyncRecord> = records.values.associateBy { SyncRecord.hash(it.key, 16) }

    @Synchronized
    override fun take(records: List<SyncRecord>) = records.forEach { record ->
        val mine = this.records[record.key]
        // Both sides already agree on what is newer during a sync, this is for records that took another way
        val current = mine?.let { it.copy(time = it.time.coerceAtMost(now())).entry() }
        if (SyncMerge.winner(current, record.entry(), since = 0) != SyncMerge.Winner.Theirs) return@forEach
        // What the phone knows of the episode data is not sent back by the desktop app
        this.records[record.key] = when {
            record.place != null && mine?.place?.hash == record.place.hash -> record.copy(place = record.place.copy(data = mine.place.data))
            record.position != null && mine?.position != null -> record.copy(position = record.position.copy(data = mine.position.data))
            else -> record
        }
    }

    /** The titles whose page has to be loaded to sync their place, the latest first */
    @Synchronized
    fun waiting(): List<SyncTitle> = waiting.values.toList()

    private fun put(record: SyncRecord) {
        if (record.isValid()) records[record.key] = record
    }

    /** What was removed before this phone was paired says nothing about the desktop app's library */
    private fun removal(removal: PhoneRemoval?) = removal?.takeIf { it.time > since }

    private fun syncs(title: SyncTitle) = title.type !in notWatched

    private fun urlOf(id: Int, own: String): String = titles.entries.firstOrNull { it.value.id == id }?.key ?: own

    private fun SyncTitle.cleaned() = copy(
        name = name.take(SyncRecord.MAX_NAME),
        poster = poster?.takeIf { it.startsWith("http") && it.length <= SyncRecord.MAX_URL && SyncRecord.isClean(it) },
        year = year?.takeIf { it in 0..9999 },
    )

    private class Known(val id: Int, val hash: String, val data: String?, val season: Int?, val episode: Int?, val url: String?)

    /** Everything known for sure about the episodes with these numbers */
    private fun knownEpisodes(): Map<Int, Known> {
        val known = HashMap<Int, Known>()
        val byKey = HashMap<String, SyncRecord>()
        records.values.forEach { if (it.position != null) byKey[it.key.substring(2, 2 + SHORT)] = it }
        titles.forEach { (url, title) ->
            title.episodes.forEach { episode ->
                val record = byKey[episode.key] ?: return@forEach
                known[episode.id] = Known(episode.id, record.key.substring(2), record.position?.data, episode.season, episode.episode, url)
            }
        }
        loaded.values.forEach { title ->
            val url = title.urls.firstOrNull { it in titles } ?: title.urls.first()
            title.episodes.forEach { known[it.id] = Known(it.id, SyncRecord.dataHash(it.data), it.data, it.season, it.episode, url) }
        }
        return known
    }

    private fun String.sendable() = takeIf { it.length <= SyncRecord.MAX_DATA && SyncRecord.isClean(it) }

    /** Takes in what the user changed on the phone since the last time */
    @Synchronized
    fun collect() {
        waiting.clear()
        val bookmarks = store.bookmarks()
        for (bookmark in bookmarks) {
            val url = urlOf(bookmark.id, bookmark.title.url)
            val record = records[SyncRecord.BOOKMARK + url]
            if (url !in titles) titles[url] = Title(bookmark.id, true)
            if (record != null && (bookmark.time <= record.time || bookmark.list == record.list)) continue
            put(SyncRecord(SyncRecord.BOOKMARK + url, bookmark.time.coerceAtLeast(1), bookmark.title.cleaned().copy(url = url), list = bookmark.list))
        }
        val bookmarked = bookmarks.mapTo(HashSet()) { it.id }
        records.values.filter { it.list != null }.forEach { record ->
            val id = titles[record.title!!.url]?.id ?: return@forEach
            if (id in bookmarked) return@forEach
            val removal = removal(store.bookmarkRemoval(id)) ?: return@forEach
            if (removal.time > record.time) put(SyncRecord(record.key, removal.time))
        }

        val thumbs = store.thumbs()
        for (thumb in thumbs) {
            val url = urlOf(thumb.id, thumb.title.url)
            val record = records[SyncRecord.THUMB + url]
            if (url !in titles) titles[url] = Title(thumb.id, true)
            if (record != null && (thumb.time <= record.time || thumb.thumb == record.thumb)) continue
            put(SyncRecord(SyncRecord.THUMB + url, thumb.time.coerceAtLeast(1), thumb.title.cleaned().copy(url = url), thumb = thumb.thumb))
        }
        val rated = thumbs.mapTo(HashSet()) { it.id }
        records.values.filter { it.thumb != null }.forEach { record ->
            val id = titles[record.title!!.url]?.id ?: return@forEach
            if (id in rated) return@forEach
            val removal = removal(store.thumbRemoval(id)) ?: return@forEach
            if (removal.time > record.time) put(SyncRecord(record.key, removal.time))
        }

        // Pages that were loaded before their title was in the library
        loaded.values.forEach { page ->
            val url = page.urls.firstOrNull { it in titles } ?: return@forEach
            if (titles.getValue(url).let { it.id == page.id && it.episodes.isEmpty() }) titles[url] = page.toTitle()
        }
        val episodes = knownEpisodes()
        fun place(url: String, id: Int, episodeId: Int): SyncPlace? {
            val known = episodes[episodeId] ?: return null
            val position = store.position(episodeId)
            val page = loaded[id]
            return SyncPlace(
                movie = page?.movie ?: titles[url]?.movie ?: (episodeId == id),
                hash = known.hash,
                data = known.data?.sendable(),
                season = known.season,
                episode = known.episode,
                name = page?.episodes?.firstOrNull { it.id == episodeId }?.name?.take(SyncRecord.MAX_NAME),
                positionMs = position?.let { if (it.watched) it.durationMs else it.positionMs.coerceAtLeast(0) } ?: 0,
                durationMs = position?.durationMs?.coerceAtLeast(0) ?: 0,
            )
        }

        val resumes = store.resumes()
        for (resume in resumes.sortedByDescending { it.time }) {
            val title = resume.title ?: continue
            val url = urlOf(resume.id, title.url)
            if (!syncs(title) || !SyncRecord.isClean(url)) continue
            val record = records[SyncRecord.HISTORY + url]
            if (record != null && resume.time <= record.time) continue
            if (url !in titles) titles[url] = loaded[resume.id]?.toTitle() ?: Title(resume.id, true)
            val place = resume.episodeId?.let { place(url, resume.id, it) }
            if (place == null) {
                waiting[url] = title.copy(url = url)
                continue
            }
            put(SyncRecord(SyncRecord.HISTORY + url, resume.time.coerceAtLeast(1), title.cleaned().copy(url = url), place = place))
        }
        val resumed = resumes.mapTo(HashSet()) { it.id }
        records.values.filter { it.place != null }.forEach { record ->
            val url = record.title!!.url
            val id = titles[url]?.id ?: return@forEach
            if (id in resumed) return@forEach
            val removal = removal(store.resumeRemoval(id)) ?: return@forEach
            if (removal.time <= record.time) return@forEach
            val finished = removal.finished
            if (finished == null) return@forEach put(SyncRecord(record.key, removal.time))
            // Watched to its end: on desktop it stays in the history, as finished
            val place = place(url, id, finished) ?: return@forEach
            put(record.copy(time = removal.time, place = place))
        }

        for (known in episodes.values) {
            val position = store.position(known.id) ?: continue
            val key = SyncRecord.POSITION + known.hash
            val record = records[key]
            if (record != null && position.time <= record.time) continue
            val watched = position.watched || SyncRecord.isWatched(position.positionMs, position.durationMs)
            val value = SyncPosition(
                position.positionMs.coerceAtLeast(0), position.durationMs.coerceAtLeast(0), watched, known.data?.sendable(),
                known.url?.takeIf(SyncRecord::isClean), known.season, known.episode,
            )
            val next = SyncRecord(key, position.time.coerceAtLeast(1), position = value)
            if (record?.valueHash != next.valueHash) put(next)
        }
    }

    /** Writes what the desktop app changed to the phone, as far as it is certain where it goes. Returns if anything changed. */
    @Synchronized
    fun apply(): Boolean = apply(records.values.toList())

    private fun apply(which: List<SyncRecord>): Boolean {
        var changed = false
        which.forEach { record ->
            val done = when (record.key.take(2)) {
                SyncRecord.BOOKMARK -> applyBookmark(record)
                SyncRecord.HISTORY -> applyPlace(record)
                SyncRecord.THUMB -> applyThumb(record)
                else -> false
            }
            changed = changed || done
        }
        // After the places, which say what the data of a movie is
        val byKey = HashMap<String, MutableList<Pair<String, Episode>>>()
        titles.forEach { (url, title) -> title.episodes.forEach { byKey.getOrPut(it.key) { ArrayList(1) } += url to it } }
        which.forEach { if (it.position != null) changed = applyPosition(it, byKey) || changed }
        return changed
    }

    private fun titleOf(title: SyncTitle): Title? = titles[title.url]
        ?: store.titleId(title)?.let { Title(it, false).also { known -> titles[title.url] = known } }

    private fun applyBookmark(record: SyncRecord): Boolean {
        val url = record.key.substring(2)
        val list = record.list
        if (list == null) {
            val id = titles[url]?.id ?: return false
            val local = store.bookmark(id) ?: return false
            if (local.time > record.time) return false
            store.removeBookmark(id, record.time)
            return true
        }
        val id = titleOf(record.title!!)?.id ?: return false
        val local = store.bookmark(id)
        if (local != null && (local.list == list || local.time > record.time)) return false
        if (local == null && (removal(store.bookmarkRemoval(id))?.time ?: 0) > record.time) return false
        store.setBookmark(id, record.title, list, record.time)
        return true
    }

    private fun applyThumb(record: SyncRecord): Boolean {
        val thumb = record.thumb
        if (thumb == null) {
            val id = titles[record.key.substring(2)]?.id ?: return false
            val local = store.thumb(id) ?: return false
            if (local.time > record.time) return false
            store.removeThumb(id, record.time)
            return true
        }
        val id = titleOf(record.title!!)?.id ?: return false
        val local = store.thumb(id)
        if (local != null && (local.thumb == thumb || local.time > record.time)) return false
        if (local == null && (removal(store.thumbRemoval(id))?.time ?: 0) > record.time) return false
        store.setThumb(id, record.title, thumb, record.time)
        return true
    }

    /** The episode of [title] that [hash] names. By its numbers when the extension changed the data, if only one has them. */
    private fun find(title: Title, hash: String, season: Int?, episode: Int?): Episode? {
        title.episodes.firstOrNull { it.key == hash.take(SHORT) }?.let { return it }
        if (episode == null) return null
        return title.episodes.filter { it.episode == episode && it.season == season }.singleOrNull()
    }

    private fun applyPlace(record: SyncRecord): Boolean {
        val url = record.key.substring(2)
        val place = record.place
        if (place == null) {
            val id = titles[url]?.id ?: return false
            val local = store.resume(id) ?: return false
            if (local.time > record.time) return false
            store.removeResume(id, record.time)
            return true
        }
        val about = record.title!!
        if (!syncs(about)) return false
        var title = titleOf(about) ?: return false
        val local = store.resume(title.id)
        if (local != null && local.time > record.time) return false
        if (local == null && (removal(store.resumeRemoval(title.id))?.time ?: 0) > record.time) return false

        // Android goes on to the next episode from here
        val finished = (place.durationMs > 0 && place.positionMs * 100 / place.durationMs >= 90) ||
            // Marked as watched by hand later
            records[SyncRecord.POSITION + place.hash]?.let { it.position?.watched == true && it.time >= record.time } == true
        val target: Episode? = if (place.movie) {
            // The page says it is a show now, so this is about something else
            if (title.movie == false) return false
            if (title.episodes.none { it.key == place.hash.take(SHORT) }) {
                title = title.copy(episodes = title.episodes.filter { it.id != title.id } + Episode(title.id, place.hash.take(SHORT)))
                titles[url] = title
            }
            Episode(title.id, place.hash.take(SHORT), episode = 0).takeUnless { finished }
        } else {
            if (title.movie == true) return false
            val current = find(title, place.hash, place.season, place.episode)
            if (current == null) {
                if (title.episodes.isEmpty()) waiting[url] = about
                return false
            }
            if (!finished) current else {
                val dub = title.episodes.filter { it.dub == current.dub }
                dub.getOrNull(dub.indexOf(current) + 1)
            }
        }
        if (target == null) {
            // Nothing left to watch, Android takes those off the list too
            if (local == null) return false
            store.removeResume(title.id, record.time)
            return true
        }
        if (local != null && local.time == record.time && local.episodeId == target.id) return false
        store.setResume(title.id, about.copy(type = about.type ?: if (place.movie) "Movie" else "TvSeries"), target.id, target.shown ?: target.season, target.episode, record.time)
        return true
    }

    private fun applyPosition(record: SyncRecord, byKey: Map<String, List<Pair<String, Episode>>>): Boolean {
        val value = record.position ?: return false
        val hash = record.key.substring(2)
        val candidates = byKey[hash.take(SHORT)].orEmpty()
        val url = value.url
        val id = if (url != null) {
            // Its page can have been open before anything of it was in the library
            val title = titles[url] ?: loaded.values.firstOrNull { url in it.urls }?.toTitle()?.also { titles[url] = it }
            title?.let { find(it, hash, value.season, value.episode) }?.id
        } else {
            // Without a title, the same data in two titles is not certain
            candidates.map { it.second.id }.distinct().singleOrNull()
        } ?: return false
        val local = store.position(id)
        if (local != null) {
            if (local.time >= record.time) return false
            val watched = local.watched || SyncRecord.isWatched(local.positionMs, local.durationMs)
            if (watched == value.watched && (watched || (local.positionMs == value.positionMs && local.durationMs == value.durationMs))) return false
        }
        // Android keeps no place in videos under half a minute. No length at all is an episode that was marked as not watched.
        if (!value.watched && value.durationMs < 30_000 && !(value.durationMs == 0L && local?.watched == true)) return false
        store.setPosition(id, PhonePosition(value.positionMs, value.durationMs, value.watched, record.time))
        return true
    }

    /** A title's page was loaded, now its numbers are certain. Writes what waited for it, returns if that changed anything. */
    @Synchronized
    fun titleLoaded(page: PhoneTitle): Boolean {
        loaded.remove(page.id)
        loaded[page.id] = page
        val hashes = page.episodes.associateBy { SyncRecord.dataHash(it.data) }
        val urls = page.urls.filter { url -> url in titles || byTitle.any { it + url in records } }
        val url = urls.firstOrNull() ?: page.urls.first()
        val positions = hashes.keys.mapNotNull { records[SyncRecord.POSITION + it] } +
            records.values.filter { it.position?.url == url && it.key.substring(2) !in hashes }
        if (urls.isEmpty() && positions.isEmpty()) return false
        waiting.remove(url)

        val before = titles.remove(url)
        if (before != null && !before.certain && before.id != page.id) store.moveTitle(before.id, page.id)
        titles[url] = page.toTitle()
        return apply(byTitle.mapNotNull { records[it + url] } + positions)
    }

    private fun PhoneTitle.toTitle() = Title(
        id, true, movie,
        episodes.take(MAX_EPISODES).map { episode ->
            Episode(
                episode.id, SyncRecord.dataHash(episode.data).take(SHORT), episode.season, episode.episode,
                episode.shownSeason.takeIf { it != episode.season }, episode.dub,
            )
        },
    )

    private companion object {
        /** Characters of a hash that are kept per episode */
        const val SHORT = 16
        const val MAX_POSITIONS = 5_000
        const val MAX_TITLES = 300
        const val MAX_EPISODES = 3_000

        /** Bookmarks of these sync, but a place in them means nothing or Android's and the desktop's are not the same thing */
        val notWatched = setOf("Live", "Torrent")
        val byTitle = listOf(SyncRecord.BOOKMARK, SyncRecord.HISTORY, SyncRecord.THUMB)
    }
}
