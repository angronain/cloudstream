package com.lagradost.cloudstream4.desktop.data

import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream3.mvvm.logError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** What is known about the next episode of one of the user's shows, saved between launches */
data class UpcomingEntry(
    /** Its id on TMDB, null when none is surely the same show */
    val showId: Int? = null,
    val lookedUpAt: Long = 0,
    /** How well the title was known when it was looked up, see [Upcoming.knowledge] */
    val knowledge: Int = 0,
    val checkedAt: Long = 0,
    val next: NextEpisode? = null,
    val ended: Boolean = false,
    val country: String? = null,
    val posterPath: String? = null,
)

/** A show of the user, with what was last watched of it if anything was */
data class FollowedShow(val media: MediaEntry, val progress: WatchProgress? = null)

data class UpcomingEpisode(
    val media: MediaEntry,
    val season: Int,
    val episode: Int,
    val date: LocalDate,
    /** The day it is now where the show is made */
    val today: LocalDate,
)

/**
 * When the next episodes of the shows in the history and bookmarks come out, from TMDB. Asked for the shows of the
 * active profile, what is known about a show is the same for all of them.
 */
object Upcoming {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val file = File(AppDirs.cacheDir, "upcoming.json")

    private const val HOUR_MS = 60L * 60 * 1000
    private const val DAY_MS = 24 * HOUR_MS
    private const val MAX_AGE_MS = 20 * HOUR_MS
    /** Ended shows rarely come back, and a title TMDB does not have rarely gets there */
    private const val ENDED_MAX_AGE_MS = 7 * DAY_MS
    private const val NOT_FOUND_MAX_AGE_MS = 3 * DAY_MS
    private const val MAX_SHOWS = 150
    private const val MAX_SHOWN = 20
    private const val PARALLEL = 2
    private const val MAX_FAILURES = 5

    private val _entries = MutableStateFlow<Map<String, UpcomingEntry>>(emptyMap())
    /** By url of the user's show */
    val entries: StateFlow<Map<String, UpcomingEntry>> = _entries.asStateFlow()

    private val _now = MutableStateFlow(System.currentTimeMillis())
    /** Moves on now and then, so "Tomorrow" becomes "Today" while the app stays open */
    val now: StateFlow<Long> = _now.asStateFlow()

    @Volatile
    private var started = false
    private val refreshing = AtomicBoolean(false)
    @Volatile
    private var failedAt = 0L

    init {
        if (file.exists()) _entries.value = read(file)
    }

    internal fun read(file: File): Map<String, UpcomingEntry> =
        runCatching { mapper.readValue<Map<String, UpcomingEntry>>(file) }.onFailure { logError(it) }.getOrDefault(emptyMap())

    /** Nothing is requested before this, the app has enough to do when it starts */
    fun start() {
        started = true
        refreshIfDue()
    }

    /** Asks TMDB about the shows whose answer is missing or about a day old */
    fun refreshIfDue() {
        _now.value = System.currentTimeMillis()
        if (!started || !AppData.settings.value.upcomingEpisodes) return
        if (_now.value - failedAt in 0 until HOUR_MS || !refreshing.compareAndSet(false, true)) return
        val library = AppData.library
        fun showsOf(data: ProfileData) = followed(data.history.value, data.bookmarks.value, data.watchLists.value)
        scope.launch {
            try {
                val shows = showsOf(library).map { it.copy(media = withKnownIds(it.media)) }
                if (shows.none { isStale(_entries.value[it.media.url], it.media, _now.value) }) return@launch
                val worked = refresh(shows, _entries.value, _now.value, ShowLookup::find, Tmdb::schedule) { url, entry -> _entries.update { it + (url to entry) } }
                if (!worked) failedAt = System.currentTimeMillis()
                val urls = AppData.store.all.flatMapTo(HashSet()) { data -> showsOf(data).map { it.media.url } }
                _entries.update { entries -> entries.filterKeys { it in urls } }
                mapper.writeValue(file, _entries.value)
            } catch (t: Throwable) {
                logError(t)
            } finally {
                refreshing.set(false)
                if (AppData.library !== library) refreshIfDue()
            }
        }
    }

    /** With what the extension said about the title, if its page was loaded since the app started */
    private fun withKnownIds(media: MediaEntry): MediaEntry {
        val ids = KnownTitles.of(media.url) ?: return media
        return media.copy(year = media.year ?: ids.year, imdbId = media.imdbId ?: ids.imdb, tmdbId = media.tmdbId ?: ids.tmdb)
    }

    private val SHOWS = setOf(TvType.TvSeries, TvType.Anime, TvType.OVA, TvType.Cartoon, TvType.AsianDrama)

    /** The shows to look for: the ones watched, latest first, then the bookmarked ones. Not what the user dropped */
    fun followed(history: List<WatchProgress>, bookmarks: List<MediaEntry>, lists: Map<String, WatchList>): List<FollowedShow> {
        val (dropped, kept) = bookmarks.partition { lists[it.url] == WatchList.Dropped }
        val watched = history.filter { it.episodeName != null && (it.media.type == null || it.media.type in SHOWS) }.map { FollowedShow(it.media, it) }
        return (watched + kept.filter { it.type in SHOWS }.map { FollowedShow(it) })
            .distinctBy { it.media.url }
            // Dropped on one extension, watched on another
            .filter { show -> dropped.none { it.url == show.media.url || TitleMatch.sameName(it.name, show.media.name) } }
            .take(MAX_SHOWS)
    }

    /** 2 with an id on another site, 1 with a year, 0 with only the name */
    internal fun knowledge(media: MediaEntry): Int = when {
        media.imdbId != null || media.tmdbId != null -> 2
        media.year != null -> 1
        else -> 0
    }

    private fun olderThan(time: Long, age: Long, now: Long) = now - time !in 0 until age

    private fun needsLookup(entry: UpcomingEntry?, media: MediaEntry, now: Long): Boolean =
        entry == null || knowledge(media) > entry.knowledge || (entry.showId == null && olderThan(entry.lookedUpAt, NOT_FOUND_MAX_AGE_MS, now))

    internal fun isStale(entry: UpcomingEntry?, media: MediaEntry, now: Long): Boolean = when {
        entry == null || needsLookup(entry, media, now) -> true
        entry.showId == null -> false
        else -> olderThan(entry.checkedAt, if (entry.ended && entry.next == null) ENDED_MAX_AGE_MS else MAX_AGE_MS, now)
    }

    /**
     * Updates what is stale in [entries], a few requests at a time. A show that fails keeps what was known.
     * False when something failed, it stops early when nothing works.
     */
    internal suspend fun refresh(
        shows: List<FollowedShow>,
        entries: Map<String, UpcomingEntry>,
        now: Long,
        lookup: suspend (MediaEntry) -> Int?,
        schedule: suspend (Int) -> ShowSchedule,
        save: (String, UpcomingEntry) -> Unit,
    ): Boolean = coroutineScope {
        val limit = Semaphore(PARALLEL)
        val failures = AtomicInteger()
        // The same show from two extensions is only asked for once
        val schedules = ConcurrentHashMap<Int, ShowSchedule>()
        shows.filter { isStale(entries[it.media.url], it.media, now) }.map { show ->
            launch {
                limit.withPermit {
                    if (failures.get() >= MAX_FAILURES) return@withPermit
                    val media = show.media
                    var entry = entries[media.url]
                    try {
                        if (entry == null || needsLookup(entry, media, now)) entry = UpcomingEntry(lookup(media), now, knowledge(media))
                        val id = entry.showId
                        if (id != null) {
                            val found = schedules[id] ?: schedule(id).also { schedules[id] = it }
                            entry = entry.copy(checkedAt = now, next = found.next, ended = found.ended, country = found.country, posterPath = found.posterPath)
                        }
                        save(media.url, entry)
                    } catch (t: Throwable) {
                        if (t is CancellationException) throw t
                        failures.incrementAndGet()
                        logError(t)
                    }
                }
            }
        }.forEach { it.join() }
        failures.get() == 0
    }

    private val ZONES = mapOf(
        "US" to "America/New_York", "CA" to "America/Toronto", "MX" to "America/Mexico_City", "BR" to "America/Sao_Paulo", "AR" to "America/Argentina/Buenos_Aires",
        "GB" to "Europe/London", "IE" to "Europe/Dublin", "FR" to "Europe/Paris", "BE" to "Europe/Brussels", "DE" to "Europe/Berlin", "ES" to "Europe/Madrid",
        "IT" to "Europe/Rome", "NL" to "Europe/Amsterdam", "SE" to "Europe/Stockholm", "NO" to "Europe/Oslo", "DK" to "Europe/Copenhagen", "PL" to "Europe/Warsaw",
        "TR" to "Europe/Istanbul", "JP" to "Asia/Tokyo", "KR" to "Asia/Seoul", "CN" to "Asia/Shanghai", "TW" to "Asia/Taipei", "HK" to "Asia/Hong_Kong",
        "TH" to "Asia/Bangkok", "IN" to "Asia/Kolkata", "AU" to "Australia/Sydney", "NZ" to "Pacific/Auckland",
    )

    /**
     * What to show, the soonest first. TMDB only gives a day, the one where the show is made, so it is compared with the
     * day it is there: an American episode of tonight is still to come when it is already tomorrow in Europe.
     */
    fun episodes(shows: List<FollowedShow>, entries: Map<String, UpcomingEntry>, now: Instant, zone: ZoneId = ZoneId.systemDefault()): List<UpcomingEpisode> {
        val known = shows.mapNotNull { show -> entries[show.media.url]?.takeIf { it.showId != null && it.next != null }?.let { show to it } }
        // Numbers that do not follow what was watched mean another show, or an episode the user has already seen
        val doubtful = known.filter { (show, entry) -> !follows(entry.next!!, show.progress) }.mapTo(HashSet()) { it.second.showId }
        return known.filter { it.second.showId !in doubtful }.distinctBy { it.second.showId }.mapNotNull { (show, entry) ->
            val next = entry.next!!
            val date = runCatching { LocalDate.parse(next.airDate) }.getOrNull() ?: return@mapNotNull null
            val today = now.atZone(ZONES[entry.country]?.let { ZoneId.of(it) } ?: zone).toLocalDate()
            if (date < today) return@mapNotNull null
            val poster = show.media.posterUrl ?: entry.posterPath?.let { "https://image.tmdb.org/t/p/w342$it" }
            UpcomingEpisode(show.media.copy(posterUrl = poster), next.season, next.number, date, today)
        }.sortedBy { it.date }.take(MAX_SHOWN)
    }

    private fun follows(next: NextEpisode, progress: WatchProgress?): Boolean {
        val season = progress?.season ?: return true
        return next.season > season || (next.season == season && next.number > (progress.episode ?: 0))
    }

    /** "Today", "Tomorrow", the day of the week within a week, then the date, in [language] */
    fun dateLabel(date: LocalDate, today: LocalDate, language: String = I18n.current): String {
        fun word(text: String) = Translations.byLanguage[language]?.get(text) ?: text
        val days = ChronoUnit.DAYS.between(today, date)
        // With the month shortened, so it fits under a poster
        val otherYear = date.year != today.year && days > 180
        // The languages the app is translated to, it is in English for all others
        val locale = when (language) {
            "fr" -> Locale.FRENCH
            "zh" -> Locale.SIMPLIFIED_CHINESE
            else -> Locale.ENGLISH
        }
        return when {
            days == 0L -> word("Today")
            days == 1L -> word("Tomorrow")
            days in 2..6 -> date.dayOfWeek.getDisplayName(TextStyle.FULL_STANDALONE, locale).replaceFirstChar { it.titlecase(locale) }
            language == "fr" -> {
                val day = if (date.dayOfMonth == 1) "1er" else "${date.dayOfMonth}"
                "$day " + date.format(DateTimeFormatter.ofPattern(if (otherYear) "MMM yyyy" else "MMMM", locale))
            }
            language == "zh" -> date.format(DateTimeFormatter.ofPattern(if (otherYear) "yyyy年M月d日" else "M月d日", locale))
            else -> date.format(DateTimeFormatter.ofPattern(if (otherYear) "MMM d, yyyy" else "MMMM d", locale))
        }
    }
}
