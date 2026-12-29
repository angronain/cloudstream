package com.lagradost.cloudstream4.desktop.data

import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream4.desktop.downloads.FollowedShows
import com.lagradost.cloudstream4.desktop.failover.OtherSources
import com.lagradost.cloudstream4.desktop.notify.EpisodeAlerts
import com.lagradost.cloudstream4.desktop.notify.SeenEpisodes
import com.lagradost.cloudstream4.desktop.player.text.SubtitlePlace
import com.lagradost.cloudstream4.desktop.player.text.SubtitlePlaces
import com.lagradost.cloudstream4.desktop.subtitles.words.SavedWord
import com.lagradost.cloudstream4.desktop.subtitles.words.SavedWords
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * What one profile watched, rated and prefers, and its accounts. Whoever holds on to it goes on writing to the same
 * profile, whichever one is active meanwhile.
 *
 * @param store its file. The main profile's is data.json, where everything was before there were profiles
 * @param downloadStore its shows with automatic downloads, the main profile has them in a file of their own
 * @param settings the shared settings together with this profile's own
 */
class ProfileData internal constructor(
    val id: String,
    internal val store: JsonFileStore,
    private val accounts: AccountVault,
    private val downloadStore: JsonFileStore,
    val settings: StateFlow<Settings>,
    val updateSettings: ((Settings) -> Settings) -> Unit,
) {
    /** Taking in another computer's changes reads and writes several collections, nothing may be saved in between */
    private val lock = Any()

    private val _bookmarks = MutableStateFlow(store.get("bookmarks", emptyList<MediaEntry>()))
    val bookmarks: StateFlow<List<MediaEntry>> = _bookmarks.asStateFlow()

    private val _history = MutableStateFlow(store.get("history", emptyList<WatchProgress>()))
    val history: StateFlow<List<WatchProgress>> = _history.asStateFlow()

    @Volatile
    private var isDeleted = false

    /** Signs out and removes its files. What still holds on to it can go on, nothing is written anymore */
    internal fun delete() {
        traktAccount = null
        aniListAccount = null
        isDeleted = true
        accounts.flush()
        store.delete()
        downloadStore.delete()
    }

    private fun <T> MutableStateFlow<T>.persist(key: String, transform: (T) -> T) = synchronized(lock) {
        value = transform(value)
        store.set(key, value)
    }

    fun isBookmarked(url: String) = _bookmarks.value.any { it.url == url }

    fun toggleBookmark(entry: MediaEntry) {
        val removing = isBookmarked(entry.url)
        changed("bookmark:" + entry.url)
        _bookmarks.persist("bookmarks") { list ->
            if (removing) list.filterNot { it.url == entry.url } else listOf(entry) + list
        }
        if (removing && entry.url in _watchLists.value) _watchLists.persist("watchLists") { it - entry.url }
    }

    /** The list of each bookmark, by url, bookmarks without one are in [WatchList.PlanToWatch] */
    private val _watchLists = MutableStateFlow(store.get("watchLists", emptyMap<String, WatchList>()))
    val watchLists: StateFlow<Map<String, WatchList>> = _watchLists.asStateFlow()

    fun watchList(url: String): WatchList? = if (isBookmarked(url)) _watchLists.value[url] ?: WatchList.PlanToWatch else null

    /** Bookmarks [entry] if needed and moves it to [list] */
    fun setWatchList(entry: MediaEntry, list: WatchList) {
        changed("bookmark:" + entry.url)
        if (!isBookmarked(entry.url)) _bookmarks.persist("bookmarks") { listOf(entry) + it }
        _watchLists.persist("watchLists") { it + (entry.url to list) }
    }

    /** The lists the person made, apart from [watchLists] */
    private val _ownLists = MutableStateFlow(store.get("ownLists", OwnLists()))
    val ownLists: StateFlow<OwnLists> = _ownLists.asStateFlow()

    /** [change] gets the time to stamp with */
    fun updateOwnLists(change: OwnLists.(now: Long) -> OwnLists) = synchronized(lock) {
        val next = _ownLists.value.change(System.currentTimeMillis())
        if (next != _ownLists.value) _ownLists.persist("ownLists") { next }
    }

    /** Playback position per episode/movie data string, used to resume and show watched bars */
    private val _positions = MutableStateFlow(store.get("positions", emptyMap<String, Position>()))
    val positions: StateFlow<Map<String, Position>> = _positions.asStateFlow()

    init {
        // Clean up the remembered sources on every launch
        val pruned = _positions.value.mapValues { it.value.withoutStaleSource() }
        if (pruned != _positions.value) _positions.persist("positions") { LinkedHashMap(pruned) }
        val now = System.currentTimeMillis()
        val history = _history.value.map {
            if (it.source != null && now - it.updatedAt > Position.SOURCE_MAX_AGE_MS) it.copy(source = null) else it
        }
        if (history != _history.value) _history.persist("history") { history }
    }

    /** How the shows of the history are watched, by url. For the recommendations */
    private val _watchHabits = MutableStateFlow(store.get("watchHabits", emptyMap<String, WatchHabit>()))
    val watchHabits: StateFlow<Map<String, WatchHabit>> = _watchHabits.asStateFlow()

    /** Source last used for any episode of the show at [mediaUrl] */
    fun showSource(mediaUrl: String): SavedSource? = _history.value.firstOrNull { it.media.url == mediaUrl }?.source

    /** Keeps one history entry per show, the most recently watched episode, newest first */
    fun saveProgress(progress: WatchProgress, source: SavedSource? = null, introEndMs: Long? = null) {
        WatchHabits.add(_watchHabits.value, progress)?.let { habits -> _watchHabits.persist("watchHabits") { habits } }
        // Watching the show again means its new episodes were seen
        clearNewEpisodes(progress.media.url)
        _history.persist("history") { list ->
            val showSource = source ?: list.firstOrNull { it.media.url == progress.media.url }?.source
            listOf(progress.copy(source = showSource)) + list.filterNot { it.media.url == progress.media.url }.take(200)
        }
        val key = progress.episodeData ?: return
        _positions.persist("positions") { map ->
            // LinkedHashMap keeps insertion order, so the oldest entries are dropped first
            val next = LinkedHashMap(map)
            val previous = next.remove(key)
            next[key] = Position(progress.positionMs, progress.durationMs, source ?: previous?.source, progress.updatedAt, progress.media.url, introEndMs).withoutStaleSource()
            if (next.size > 5000) next.keys.take(next.size - 5000).forEach { next.remove(it) }
            next
        }
    }

    /** Marks an episode or movie as finished without changing the history order */
    fun markWatched(episodeData: String, durationMs: Long, mediaUrl: String? = null) = _positions.persist("positions") { map ->
        val duration = durationMs.takeIf { it > 0 } ?: 1
        LinkedHashMap(map).apply { this[episodeData] = Position(duration, duration, mediaUrl = mediaUrl) }
    }

    /** Subtitle language the user picked per show, [SUBTITLES_OFF] when they turned them off */
    private val _subtitlePreferences = MutableStateFlow(store.get("subtitlePreferences", emptyMap<String, String>()))

    fun subtitlePreference(mediaUrl: String): String? = _subtitlePreferences.value[mediaUrl]

    /** The same for the second subtitle, kept in the same map so it is backed up and limited with the others */
    fun secondSubtitlePreference(mediaUrl: String): String? = subtitlePreference("second:$mediaUrl")

    fun setSecondSubtitlePreference(mediaUrl: String, language: String) = setSubtitlePreference("second:$mediaUrl", language)

    fun setSubtitlePreference(mediaUrl: String, language: String) = _subtitlePreferences.persist("subtitlePreferences") { map ->
        val next = LinkedHashMap(map)
        next.remove(mediaUrl)
        next[mediaUrl] = language
        if (next.size > 1000) next.keys.take(next.size - 1000).forEach { next.remove(it) }
        next
    }

    /** Where the subtitles of a show were moved to, by its url, with "second:" before it for the second one */
    private val _subtitlePlaces = MutableStateFlow(store.get("subtitlePlaces", emptyMap<String, SubtitlePlace>()))

    fun subtitlePlaces(mediaUrl: String) = SubtitlePlaces(_subtitlePlaces.value[mediaUrl], _subtitlePlaces.value["second:$mediaUrl"])

    /** Null puts it back to its normal place */
    fun setSubtitlePlace(mediaUrl: String, isSecond: Boolean, place: SubtitlePlace?) = _subtitlePlaces.persist("subtitlePlaces") { map ->
        val key = if (isSecond) "second:$mediaUrl" else mediaUrl
        val next = LinkedHashMap(map)
        next.remove(key)
        if (place != null) next[key] = place
        if (next.size > 1000) next.keys.take(next.size - 1000).forEach { next.remove(it) }
        next
    }

    /** Audio track descriptions the user picked, per show url, "" holds the last one picked anywhere */
    private val _audioPreferences = MutableStateFlow(store.get("audioPreferences", emptyMap<String, String>()))

    /** The audio track to prefer for the show at [mediaUrl], the show's own choice first */
    fun audioPreference(mediaUrl: String): String? = _audioPreferences.value.let { it[mediaUrl] ?: it[""] }

    fun setAudioPreference(mediaUrl: String, description: String) = _audioPreferences.persist("audioPreferences") { map ->
        // LinkedHashMap keeps insertion order, so the oldest shows are dropped first
        val next = LinkedHashMap(map)
        next.remove(mediaUrl)
        next[mediaUrl] = description
        next[""] = description
        if (next.size > 1000) next.keys.filter { it.isNotEmpty() }.take(next.size - 1000).forEach { next.remove(it) }
        next
    }

    /** Episode counts per show url, filled by the new episode checks */
    private val _episodeChecks = MutableStateFlow(store.get("episodeChecks", emptyMap<String, EpisodeCheck>()))
    val episodeChecks: StateFlow<Map<String, EpisodeCheck>> = _episodeChecks.asStateFlow()

    /** When the shows were last checked for new episodes */
    var episodesCheckedAt: Long
        get() = store.get("episodesCheckedAt", 0L)
        set(value) = store.set("episodesCheckedAt", value)

    /** Saves the episode count of a show, more episodes than at the last check are new */
    fun recordEpisodeCount(url: String, seen: SeenEpisodes) = _episodeChecks.persist("episodeChecks") { map ->
        val previous = map[url]
        val added = if (previous != null && seen.count > previous.count) seen.count - previous.count else 0
        map + (url to EpisodeCheck(
            seen.count, (previous?.newCount ?: 0) + added, alertedCount = EpisodeAlerts.alertedCount(previous, seen), dub = seen.dub ?: previous?.dub,
        ))
    }

    fun clearNewEpisodes(url: String) {
        if ((_episodeChecks.value[url]?.newCount ?: 0) == 0) return
        _episodeChecks.persist("episodeChecks") { map -> map[url]?.let { map + (url to it.copy(newCount = 0)) } ?: map }
    }

    /** Ratings and likes by url */
    private val _ratings = MutableStateFlow(store.get("ratings", emptyMap<String, Rating>()))
    val ratings: StateFlow<Map<String, Rating>> = _ratings.asStateFlow()

    private fun updateRating(entry: MediaEntry, year: Int?, change: (Rating) -> Rating) = _ratings.persist("ratings") { map ->
        val next = change(map[entry.url] ?: Rating(entry, year = year)).copy(media = entry, year = year ?: map[entry.url]?.year, updatedAt = System.currentTimeMillis())
        if (next.stars == null && next.opinion == null) map.also { changed("rating:" + entry.url) } - entry.url else map + (entry.url to next)
    }

    fun rate(entry: MediaEntry, stars: Float?, year: Int? = null) = updateRating(entry, year) { it.copy(stars = stars) }

    /** Null takes the opinion back, stars stay */
    fun setThumb(entry: MediaEntry, thumb: Thumb?, year: Int? = null) {
        changed(ThumbMerge.key(entry.url))
        updateRating(entry, year) { it.with(thumb) }
    }

    /** Ratings imported from Letterboxd or Trakt, by [ImportedRating.key] */
    private val _importedRatings = MutableStateFlow(store.get("importedRatings", emptyMap<String, ImportedRating>()))
    val importedRatings: StateFlow<Map<String, ImportedRating>> = _importedRatings.asStateFlow()

    /** Adds [ratings], replacing the earlier import of the same titles */
    fun importRatings(ratings: List<ImportedRating>) = _importedRatings.persist("importedRatings") { map ->
        map + ratings.associateBy { it.key }
    }

    fun removeImportedRating(key: String) = _importedRatings.persist("importedRatings") { it - key }

    fun clearImportedRatings(source: String) = _importedRatings.persist("importedRatings") { map ->
        map.filterValues { it.source != source }
    }

    /** TMDB ids of recommendations the user is not interested in, "movie:1" or "tv:1" */
    private val _dismissedRecommendations = MutableStateFlow(store.get("dismissedRecommendations", emptySet<String>()))
    val dismissedRecommendations: StateFlow<Set<String>> = _dismissedRecommendations.asStateFlow()

    fun dismissRecommendation(id: String) = _dismissedRecommendations.persist("dismissedRecommendations") { it + id }

    /** What was watched when, for the statistics. Clearing the history, as to tidy up Home, leaves it as it is */
    private val _watchLog = MutableStateFlow(store.get("watchLog", WatchLog()))
    val watchLog: StateFlow<WatchLog> = _watchLog.asStateFlow()

    internal fun updateWatchLog(change: (WatchLog) -> WatchLog) = _watchLog.persist("watchLog") { log ->
        // From here on it counts, of everything before only the number is known
        val known = if (log == WatchLog()) log.copy(before = _positions.value.values.count { it.isFinished }) else log
        change(known)
    }

    /** Takes [dismissRecommendation] back */
    fun allowRecommendation(id: String) = _dismissedRecommendations.persist("dismissedRecommendations") { it - id }

    /** Titles they saw and would watch again, by the same ids. They can come up when choosing what to watch tonight */
    private val _watchAgain = MutableStateFlow(store.get("watchAgain", emptySet<String>()))
    val watchAgain: StateFlow<Set<String>> = _watchAgain.asStateFlow()

    fun setWatchAgain(id: String, again: Boolean) = _watchAgain.persist("watchAgain") { if (again) it + id else it - id }
    /** Words to remember, by [SavedWord.key] */
    private val _savedWords = MutableStateFlow(store.get("savedWords", emptyMap<String, SavedWord>()))
    val savedWords: StateFlow<Map<String, SavedWord>> = _savedWords.asStateFlow()

    /** Adds [word], or puts it in place of what was known of it */
    fun saveWord(word: SavedWord) = _savedWords.persist("savedWords") { SavedWords.add(it, word) }

    fun removeWord(key: String) {
        changed(SavedWords.changeKey(key))
        _savedWords.persist("savedWords") { it - key }
    }

    fun removeHistory(url: String) {
        changed("history:$url")
        _history.persist("history") { list -> list.filterNot { it.media.url == url } }
    }

    fun clearHistory() {
        _history.value.forEach { changed("history:" + it.media.url) }
        _history.persist("history") { emptyList() }
    }

    /**
     * When each bookmark last changed or thumb last changed and when ratings and history entries were removed,
     * by "bookmark:url", "thumb:url", "rating:url", "history:url" and "word:key" for deleted words. Syncing needs them to tell a removal on one computer from an addition on another.
     */
    private val _changes = MutableStateFlow(store.get("changes", emptyMap<String, Long>()))

    private fun changed(key: String) = _changes.persist("changes") { it + (key to System.currentTimeMillis()) }

    /** The signed in Trakt account, kept out of backups and sync */
    var traktAccount: TraktAccount?
        get() = accounts["trakt"]?.let { mapper.convertValue(it, TraktAccount::class.java) }
        set(value) { if (!isDeleted) accounts.set("trakt", value?.let { mapper.valueToTree(it) }) }

    /** The signed in AniList account, kept out of backups and sync */
    var aniListAccount: AniListAccount?
        get() = accounts["anilist"]?.let { mapper.convertValue(it, AniListAccount::class.java) }
        set(value) { if (!isDeleted) accounts.set("anilist", value?.let { mapper.valueToTree(it) }) }

    suspend fun accountsReady() = accounts.awaitLoaded()

    internal fun finishAccountWrites() = accounts.flush()

    /** The shows whose next episodes are downloaded by themselves */
    internal val followedShows = FollowedShows(downloadStore)

    /** Where else its shows play when their own extension fails */
    internal val otherSources = OtherSources(store)

    /** What was opened from the quick search and when */
    internal val quickUses = QuickUses(store)

    /** Its sign in to Trakt and AniList, with what is sent there */
    val trakt: TraktSession by lazy { TraktSession(this) }
    val aniList: AniListSession by lazy { AniListSession(this) }

    /** The library, to send to another device */
    internal fun syncSnapshot(deviceId: String, deviceName: String) = SyncSnapshot(
        deviceId, deviceName, System.currentTimeMillis(), _bookmarks.value, _watchLists.value, _ratings.value, _history.value,
        _positions.value, _importedRatings.value, _dismissedRecommendations.value, _changes.value, _watchLog.value,
        _ownLists.value, _savedWords.value,
    )

    /** Takes what changed on another computer: for each title, whichever side changed it last wins */
    internal fun mergeSync(remote: SyncSnapshot): Unit = synchronized(lock) {
        val changes = HashMap(_changes.value)
        val remoteChanges = remote.changes
        fun time(key: String) = changes[key] ?: 0L
        fun remoteTime(key: String) = remoteChanges[key] ?: 0L

        // Bookmarks and their lists
        val local = _bookmarks.value.associateBy { it.url }
        val theirs = remote.bookmarks.associateBy { it.url }
        val lists = HashMap(_watchLists.value)
        val bookmarks = LinkedHashMap<String, MediaEntry>()
        val urls = (theirs.keys + local.keys + remoteChanges.keys.filter { it.startsWith("bookmark:") }.map { it.removePrefix("bookmark:") })
        urls.forEach { url ->
            val key = "bookmark:$url"
            when {
                remoteTime(key) > time(key) -> {
                    theirs[url]?.let { bookmarks[url] = it }
                    remote.watchLists[url]?.let { lists[url] = it } ?: lists.remove(url)
                    changes[key] = remoteTime(key)
                }
                // Neither knows when, as for bookmarks from before syncing: keep it if either has it
                remoteTime(key) == time(key) -> {
                    (local[url] ?: theirs[url])?.let { bookmarks[url] = it }
                    if (url !in lists) remote.watchLists[url]?.let { lists[url] = it }
                }
                else -> local[url]?.let { bookmarks[url] = it }
            }
        }
        // Keep this computer's order, with what came from the other one in front
        val ordered = bookmarks.values.filter { it.url !in local } + _bookmarks.value.filter { it.url in bookmarks }.map { bookmarks.getValue(it.url) }
        val keptLists = lists.filterKeys { it in bookmarks }

        // Ratings, a removal counts from when it happened
        val ratings = HashMap<String, Rating>()
        (_ratings.value.keys + remote.ratings.keys + (changes.keys + remoteChanges.keys).filter { it.startsWith("rating:") || it.startsWith("thumb:") }.map { it.substringAfter(':') }).forEach { url ->
            val key = "rating:$url"
            val mine = maxOf(_ratings.value[url]?.updatedAt ?: 0L, time(key))
            val other = maxOf(remote.ratings[url]?.updatedAt ?: 0L, remoteTime(key))
            val winner = if (other > mine) remote.ratings[url] else _ratings.value[url] ?: remote.ratings[url].takeIf { other == mine }
            if (other > mine && remoteTime(key) > time(key)) changes[key] = remoteTime(key)
            ThumbMerge.merged(
                winner, _ratings.value[url], remote.ratings[url],
                ThumbMerge.time(_ratings.value[url], _changes.value, url), ThumbMerge.time(remote.ratings[url], remoteChanges, url),
            )?.let { ratings[url] = it }
        }

        // History, one entry per show
        val history = HashMap<String, WatchProgress>()
        (_history.value + remote.history).forEach { progress ->
            val url = progress.media.url
            val removed = maxOf(time("history:$url"), remoteTime("history:$url"))
            if (progress.updatedAt <= removed) return@forEach
            if ((history[url]?.updatedAt ?: -1) < progress.updatedAt) history[url] = progress
        }
        remoteChanges.filterKeys { it.startsWith("history:") }.forEach { (key, at) -> if (at > time(key)) changes[key] = at }
        val mergedHistory = history.values.sortedByDescending { it.updatedAt }.take(200)

        // Positions, the latest per episode
        val positions = LinkedHashMap(_positions.value)
        remote.positions.forEach { (key, position) ->
            if ((positions[key]?.updatedAt ?: -1) < position.updatedAt) positions[key] = position.withoutStaleSource()
        }
        if (positions.size > 5000) positions.keys.take(positions.size - 5000).forEach { positions.remove(it) }

        val imported = remote.importedRatings + _importedRatings.value
        val dismissed = _dismissedRecommendations.value + remote.dismissedRecommendations
        val watchLog = _watchLog.value.merge(remote.watchLog)
        val ownLists = _ownLists.value.merge(remote.ownLists)
        val savedWords = SavedWords.merge(_savedWords.value, remote.savedWords) { maxOf(time(it), remoteTime(it)) }

        if (ordered != _bookmarks.value) _bookmarks.persist("bookmarks") { ordered }
        if (keptLists != _watchLists.value) _watchLists.persist("watchLists") { keptLists }
        if (ratings != _ratings.value) _ratings.persist("ratings") { ratings }
        if (mergedHistory != _history.value) _history.persist("history") { mergedHistory }
        if (positions != _positions.value) _positions.persist("positions") { positions }
        if (imported != _importedRatings.value) _importedRatings.persist("importedRatings") { imported }
        if (dismissed != _dismissedRecommendations.value) _dismissedRecommendations.persist("dismissedRecommendations") { dismissed }
        if (watchLog != _watchLog.value) _watchLog.persist("watchLog") { watchLog }
        if (ownLists != _ownLists.value) _ownLists.persist("ownLists") { ownLists }
        if (savedWords != _savedWords.value) _savedWords.persist("savedWords") { savedWords }
        remoteChanges.forEach { (key, at) -> if (at > time(key)) changes[key] = at }
        if (changes != _changes.value) _changes.persist("changes") { changes }
    }

    /** What a backup holds of a profile, by the name it is saved under */
    private val backupFlows: Map<String, MutableStateFlow<*>> by lazy {
        mapOf(
            "bookmarks" to _bookmarks,
            "watchLists" to _watchLists,
            "ratings" to _ratings,
            "history" to _history,
            "positions" to _positions,
            "audioPreferences" to _audioPreferences,
            "subtitlePreferences" to _subtitlePreferences,
            "subtitlePlaces" to _subtitlePlaces,
            "episodeChecks" to _episodeChecks,
            "importedRatings" to _importedRatings,
            "dismissedRecommendations" to _dismissedRecommendations,
            "watchLog" to _watchLog,
            "watchAgain" to _watchAgain,
            "watchHabits" to _watchHabits,
            "ownLists" to _ownLists,
            "savedWords" to _savedWords,
        )
    }

    internal fun writeBackup(to: ObjectNode) = backupFlows.forEach { (key, flow) -> to.set<JsonNode>(key, mapper.valueToTree(flow.value)) }

    /** Replaces what is in the backup, already read by [readBackup] */
    internal fun restore(values: Map<String, Any>): Unit = synchronized(lock) {
        values.forEach { (key, saved) ->
            val value = if (saved is OwnLists) saved.restoredOver(_ownLists.value) else saved
            @Suppress("UNCHECKED_CAST")
            (backupFlows.getValue(key) as MutableStateFlow<Any?>).value = value
            store.set(key, value)
        }
    }

    internal companion object {
        /** The parts of a backup, throws when one cannot be read */
        fun readBackup(backup: JsonNode): Map<String, Any> = backupTypes.mapNotNull { (key, type) ->
            val node = backup.get(key) ?: return@mapNotNull null
            key to mapper.convertValue<Any>(node, mapper.typeFactory.constructType(type))
        }.toMap()

        private val backupTypes: Map<String, TypeReference<*>> = mapOf(
            "bookmarks" to object : TypeReference<List<MediaEntry>>() {},
            "watchLists" to object : TypeReference<Map<String, WatchList>>() {},
            "ratings" to object : TypeReference<Map<String, Rating>>() {},
            "history" to object : TypeReference<List<WatchProgress>>() {},
            "positions" to object : TypeReference<LinkedHashMap<String, Position>>() {},
            "audioPreferences" to object : TypeReference<LinkedHashMap<String, String>>() {},
            "subtitlePreferences" to object : TypeReference<LinkedHashMap<String, String>>() {},
            "subtitlePlaces" to object : TypeReference<LinkedHashMap<String, SubtitlePlace>>() {},
            "episodeChecks" to object : TypeReference<Map<String, EpisodeCheck>>() {},
            "importedRatings" to object : TypeReference<Map<String, ImportedRating>>() {},
            "dismissedRecommendations" to object : TypeReference<Set<String>>() {},
            "watchLog" to object : TypeReference<WatchLog>() {},
            "watchAgain" to object : TypeReference<Set<String>>() {},
            "watchHabits" to object : TypeReference<Map<String, WatchHabit>>() {},
            "ownLists" to object : TypeReference<OwnLists>() {},
            "savedWords" to object : TypeReference<Map<String, SavedWord>>() {},
        )
    }
}
