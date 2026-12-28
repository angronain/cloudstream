package com.lagradost.cloudstream4.desktop.data

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

/** A title in the statistics, together with the same one from other extensions */
data class WatchedTitle(
    /** Its entries in [WatchLog.titles] */
    val ids: List<String>,
    /** From the extension it was watched on most */
    val title: LoggedTitle,
    val ms: Long,
    /** How many of its episodes were finished, each once */
    val episodes: Int,
    val movie: Boolean,
)

/** One bar of a chart. [counted] is false for a time before the app kept count, which is not the same as nothing watched */
data class WatchBar(val month: Int?, val year: Int, val ms: Long, val counted: Boolean)

/** What a [WatchLog] says about a year, or about all of it */
data class WatchStats(
    val year: Int?,
    val ms: Long,
    /** Movies and episodes that were finished, each once however often it was watched */
    val films: Int,
    val episodes: Int,
    /** How many more times one was finished on another day */
    val again: Int,
    /** The most days in a row, null when the days are not known anymore */
    val streak: Int?,
    /** Days with anything watched, null like [streak] */
    val days: Int?,
    /** By how long they were watched */
    val titles: List<WatchedTitle>,
    /** By month for one year, by year for everything */
    val bars: List<WatchBar>,
    /** The first day that was counted, null when nothing was yet */
    val since: LocalDate?,
)

object WatchStatistics {
    /** Less than this is no day of a streak, only a look at something */
    private const val STREAK_DAY_MS = 5 * 60_000L

    fun since(log: WatchLog, zone: ZoneId = ZoneId.systemDefault()): LocalDate? = log.devices.values
        .minOfOrNull { maxOf(Instant.ofEpochMilli(it.since).atZone(zone).toLocalDate(), LocalDate.ofEpochDay(it.droppedBefore)) }

    /** The years something was watched in, the latest first */
    fun years(log: WatchLog): List<Int> = log.devices.values.flatMap { it.days.keys }.map { LocalDate.ofEpochDay(it).year }.distinct().sortedDescending()

    /** [keyOf] is which title of TMDB one is, when that is known, so it is one title from any extension */
    fun of(log: WatchLog, year: Int?, today: LocalDate, zone: ZoneId = ZoneId.systemDefault(), keyOf: (String) -> String? = { null }): WatchStats {
        val byDay = HashMap<Long, Long>()
        val byTitle = HashMap<String, Long>()
        // Every time something was finished: the title, the episode and the day
        val finished = HashSet<Triple<String, String, Long>>()
        val groups = groups(log, keyOf)
        log.devices.values.forEach { device ->
            device.days.forEach day@{ (day, titles) ->
                if (year != null && LocalDate.ofEpochDay(day).year != year) return@day
                titles.forEach { (id, watched) ->
                    byDay.merge(day, watched.ms, Long::plus)
                    byTitle.merge(id, watched.ms, Long::plus)
                    val group = groups[id] ?: id
                    watched.done.forEach { finished += Triple(group, it, day) }
                }
            }
        }
        val each = finished.map { it.first to it.second }.distinct()
        val episodes = each.filter { it.second.isNotEmpty() }.groupingBy { it.first }.eachCount()
        val titles = byTitle.entries.groupBy { groups[it.key] ?: it.key }.map { (group, entries) ->
            val ids = entries.sortedByDescending { it.value }.map { it.key }
            val title = ids.firstNotNullOfOrNull { log.titles[it] } ?: LoggedTitle("", "", "")
            WatchedTitle(ids, title, entries.sumOf { it.value }, episodes[group] ?: 0, title.movie ?: (group !in episodes))
        }.filter { it.title.url.isNotEmpty() && it.ms > 0 }.sortedWith(compareByDescending<WatchedTitle> { it.ms }.thenBy { it.title.name })

        val since = since(log, zone)
        // Some of its days are only known as months by now
        val monthsBefore = log.devices.values.maxOfOrNull { it.monthsBefore } ?: 0
        val knowsDays = byDay.keys.none { it < monthsBefore }
        return WatchStats(
            year, byDay.values.sum(), each.size - episodes.values.sum(), episodes.values.sum(), finished.size - each.size,
            if (knowsDays) streak(byDay.filterValues { it >= STREAK_DAY_MS }.keys) else null,
            if (knowsDays) byDay.size else null,
            titles, bars(byDay, year, since, today), since,
        )
    }

    private fun bars(byDay: Map<Long, Long>, year: Int?, since: LocalDate?, today: LocalDate): List<WatchBar> {
        if (year != null) {
            val months = byDay.entries.groupBy { LocalDate.ofEpochDay(it.key).monthValue }.mapValues { (_, days) -> days.sumOf { it.value } }
            return (1..12).map { month ->
                val first = LocalDate.of(year, month, 1)
                val ms = months[month] ?: 0
                WatchBar(month, year, ms, ms > 0 || since != null && first.plusMonths(1) > since && first <= today)
            }
        }
        val years = byDay.entries.groupBy { LocalDate.ofEpochDay(it.key).year }.mapValues { (_, days) -> days.sumOf { it.value } }
        if (years.isEmpty()) return emptyList()
        return (years.keys.min()..years.keys.max()).map { WatchBar(null, it, years[it] ?: 0, true) }
    }

    internal fun streak(days: Set<Long>): Int = days.maxOfOrNull { day ->
        if (day - 1 in days) 0 else generateSequence(day) { it + 1 }.takeWhile { it in days }.count()
    } ?: 0

    /** Which entries are the same title: the same one of TMDB, or the same name and kind when it is not known there */
    private fun groups(log: WatchLog, keyOf: (String) -> String?): Map<String, String> {
        fun name(title: LoggedTitle) = "${title.movie}|" + title.name.lowercase().filter { it.isLetterOrDigit() } + "|${title.year ?: ""}"
        // One that was not found goes with the one of its name that was
        val found = log.titles.entries.mapNotNull { (id, title) -> keyOf(id)?.let { name(title) to it } }.toMap()
        return log.titles.mapValues { (id, title) -> keyOf(id) ?: found[name(title)] ?: name(title) }
    }
}

/** Something liked, with how long it was watched and in how many titles */
data class Favourite<T>(val what: T, val ms: Long, val titles: Int)

/** Genres, languages and people of what was watched, from the titles something is known about */
class Favourites(titles: List<WatchedTitle>, facts: Map<String, TitleFacts>) {
    private val known = titles.mapNotNull { title -> title.ids.firstNotNullOfOrNull { facts[it]?.takeIf { found -> found.key != null } }?.let { title to it } }

    /** Of so many titles, the others TMDB does not have for sure */
    val found: Int = known.size

    private fun <T> count(of: (TitleFacts) -> Collection<T>): List<Favourite<T>> =
        known.flatMap { (title, facts) -> of(facts).toSet().map { it to title.ms } }.groupBy({ it.first }, { it.second }).map { (what, ms) -> Favourite(what, ms.sum(), ms.size) }

    val genres: List<Favourite<Genre>> = count { facts -> Genre.entries.filter { it.isIn(facts.genres.toSet()) } }.sortedByDescending { it.ms }

    val languages: List<Favourite<String>> = count { listOfNotNull(it.language) }.sortedByDescending { it.ms }

    /** Seen in at least two titles, everybody is in one */
    val actors: List<Favourite<String>> = people { it.actors }
    val makers: List<Favourite<String>> = people { it.makers }

    private fun people(of: (TitleFacts) -> List<String>) =
        count(of).filter { it.titles >= 2 }.sortedWith(compareByDescending<Favourite<String>> { it.titles }.thenByDescending { it.ms }.thenBy { it.what })

    companion object {
        /** "Japanese" for "ja", in the app's language */
        fun languageName(code: String, language: String = I18n.current): String {
            val shown = Locale.forLanguageTag(language)
            // TMDB's own code for Cantonese
            val name = Locale.forLanguageTag(if (code == "cn") "yue" else code).getDisplayLanguage(shown)
            return name.replaceFirstChar { it.titlecase(shown) }
        }
    }
}

/** When the year in numbers is offered on Home: in December for the year that ends, in January for the one that did */
object YearlyRecap {
    /** A handful of evenings, less makes no year worth looking back on */
    const val MIN_MS = 5 * 3_600_000L

    fun yearFor(today: LocalDate): Int? = when (today.monthValue) {
        12 -> today.year
        1 -> today.year - 1
        else -> null
    }

    /** The year to offer now, null for none. Each is offered until it was opened or put away once */
    fun toOffer(log: WatchLog, today: LocalDate, isOn: Boolean): Int? {
        val year = yearFor(today).takeIf { isOn } ?: return null
        if (log.recapSeen >= year) return null
        val ms = log.devices.values.sumOf { device -> device.days.entries.filter { LocalDate.ofEpochDay(it.key).year == year }.sumOf { (_, titles) -> titles.values.sumOf { it.ms } } }
        return year.takeIf { ms >= MIN_MS }
    }
}
