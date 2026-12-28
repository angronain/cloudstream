package com.lagradost.cloudstream4.desktop.data

import com.fasterxml.jackson.annotation.JsonIgnore
import java.text.BreakIterator
import java.text.Collator
import java.text.Normalizer
import java.util.Locale
import java.util.UUID

/**
 * A choice and when it was made, epoch milliseconds. Of two computers' the later one counts. Clocks differ, so a new
 * choice is always later than the one it replaces, whatever the clock of this computer says.
 */
data class Stamped<T>(val value: T, val at: Long = 0) {
    fun next(value: T, now: Long): Stamped<T> = if (value == this.value) this else Stamped(value, after(at, now))

    /** The same on both computers, also when both are from the same moment */
    fun newer(other: Stamped<T>): Stamped<T> =
        if (at != other.at) { if (at > other.at) this else other } else if (value.toString() >= other.value.toString()) this else other
}

/** Now, or right after [before] when a clock was ahead */
private fun after(before: Long, now: Long): Long = if (before == Long.MAX_VALUE) before else maxOf(now, before + 1)

enum class ListSort(private val english: String) {
    Hand("By hand"), Name("A–Z"), Added("Recently added");

    val title: String get() = tr(english)
}

/** A title in an [OwnList] */
data class ListedTitle(
    val media: MediaEntry,
    /** When it was last put into the list, against when it was removed */
    val at: Long = 0,
    /** The same to sort by, taking back a removal does not change it */
    val since: Long = at,
    /** Titles are in the order of these numbers, so one that is moved changes nothing about the others */
    val place: Stamped<Double> = Stamped(0.0),
) {
    fun merge(other: ListedTitle): ListedTitle {
        val latest = when {
            at != other.at -> if (at > other.at) this else other
            // The storage away from home leaves out some posters, the one that has it is the better one
            details != other.details -> if (details > other.details) this else other
            else -> if (media.toString() >= other.media.toString()) this else other
        }
        return latest.copy(since = if (at == other.at) minOf(since, other.since) else latest.since, place = place.newer(other.place))
    }

    private val details: Int get() = with(media) { listOfNotNull(posterUrl, posterHeaders, type, year, imdbId, tmdbId).size }
}

/** A list the person made, like "Films for Sunday" */
data class OwnList(
    /** Never changes, so a renamed list stays the same one on every computer */
    val id: String,
    val name: Stamped<String>,
    val place: Stamped<Double> = Stamped(0.0),
    /** It has a row on Home */
    val onHome: Stamped<Boolean> = Stamped(false),
    val sort: Stamped<ListSort> = Stamped(ListSort.Hand),
    /** When it was made, or brought back */
    val at: Long = 0,
    /** As sorted by hand */
    val titles: List<ListedTitle> = emptyList(),
    /** When titles were removed from it, by url */
    val removed: Map<String, Long> = emptyMap(),
) {
    /** When anything in it last changed. A list that was deleted before that is wanted after all */
    @get:JsonIgnore
    val touched: Long
        get() = maxOf(
            maxOf(at, name.at, onHome.at, sort.at),
            titles.maxOfOrNull { maxOf(it.at, it.place.at) } ?: 0,
            removed.values.maxOrNull() ?: 0,
        )

    @get:JsonIgnore
    val isFull: Boolean get() = titles.size >= OwnLists.MAX_TITLES

    operator fun contains(url: String): Boolean = titles.any { it.media.url == url }

    /** In the order the person chose */
    fun shown(language: String = I18n.current): List<MediaEntry> = when (sort.value) {
        ListSort.Hand -> titles
        ListSort.Added -> titles.sortedByDescending { it.since }
        // By the rules of the language, É is next to E
        ListSort.Name -> Collator.getInstance(Locale.forLanguageTag(language)).let { collator -> titles.sortedWith { a, b -> collator.compare(a.media.name, b.media.name) } }
    }.map { it.media }

    internal fun merge(other: OwnList): OwnList {
        val gone = latest(removed, other.removed)
        val theirs = other.titles.associateBy { it.media.url }
        val mine = titles.associateBy { it.media.url }
        val all = (mine.keys + theirs.keys).map { url ->
            val here = mine[url]
            val there = theirs[url]
            if (here == null || there == null) (here ?: there)!! else here.merge(there)
        }
        return copy(
            name = name.newer(other.name), place = place.newer(other.place), onHome = onHome.newer(other.onHome), sort = sort.newer(other.sort),
            at = maxOf(at, other.at), titles = all.filter { it.at >= (gone[it.media.url] ?: 0) }, removed = gone,
        ).tidy()
    }

    /** Always written the same way, so two computers that agree also know that they do */
    internal fun tidy(): OwnList {
        val sorted = titles.sortedWith(compareBy({ it.place.value }, { it.since }, { it.media.url }))
        val urls = titles.mapTo(HashSet()) { it.media.url }
        return copy(titles = sorted, removed = removed.filterKeys { it !in urls }.newest(OwnLists.MAX_REMOVED))
    }
}

/**
 * The person's own lists. A title can be in several, and none says anything about whether it was watched, that is what
 * a [WatchList] does. Every change is a new value, [ProfileData.updateOwnLists] saves it.
 *
 * Computers take in each other's with [merge]. The limits only stop someone from adding more: what two computers have
 * together is kept, whatever it adds up to.
 */
data class OwnLists(
    /** In the person's order */
    val lists: List<OwnList> = emptyList(),
    /** When lists were deleted, by id */
    val deleted: Map<String, Long> = emptyMap(),
) {
    @get:JsonIgnore
    val isFull: Boolean get() = lists.size >= MAX_LISTS

    fun list(id: String): OwnList? = lists.firstOrNull { it.id == id }

    /** The list called [name], however it is capitalized */
    fun named(name: String): OwnList? = key(name).let { wanted -> lists.firstOrNull { key(it.name.value) == wanted } }

    /** Adds a list at the end. Nothing happens without a name, or when there are too many */
    fun created(id: String, name: String, now: Long): OwnLists {
        val clean = cleanName(name)
        if (clean.isEmpty() || isFull || list(id) != null) return this
        val at = after(deleted[id] ?: 0, now)
        return copy(lists = lists + OwnList(id, Stamped(clean, at), Stamped(end(lists.map { it.place.value }), at), at = at)).tidy()
    }

    private fun change(id: String, transform: (OwnList) -> OwnList): OwnLists = copy(lists = lists.map { if (it.id == id) transform(it).tidy() else it })

    fun renamed(id: String, name: String, now: Long): OwnLists =
        cleanName(name).let { clean -> if (clean.isEmpty()) this else change(id) { it.copy(name = it.name.next(clean, now)) } }

    fun onHome(id: String, on: Boolean, now: Long): OwnLists = change(id) { it.copy(onHome = it.onHome.next(on, now)) }

    fun sorted(id: String, sort: ListSort, now: Long): OwnLists = change(id) { it.copy(sort = it.sort.next(sort, now)) }

    fun without(id: String, now: Long): OwnLists {
        val list = list(id) ?: return this
        return copy(lists = lists - list, deleted = deleted + (id to after(list.touched, now))).tidy()
    }

    /** Brings back [list] as it was when it was deleted */
    fun restored(list: OwnList, now: Long): OwnLists = merge(OwnLists(listOf(list.copy(at = after(maxOf(deleted[list.id] ?: 0, list.touched), now)))))

    /** Puts [media] at the end of the list. Nothing happens when it is in it or the list is full */
    fun withTitle(id: String, media: MediaEntry, now: Long): OwnLists = change(id) { list ->
        if (media.url in list || list.isFull) return@change list
        val at = after(list.removed[media.url] ?: 0, now)
        list.copy(titles = list.titles + ListedTitle(media, at, at, Stamped(end(list.titles.map { it.place.value }), at)))
    }

    fun withoutTitle(id: String, url: String, now: Long): OwnLists = change(id) { list ->
        val title = list.titles.firstOrNull { it.media.url == url } ?: return@change list
        list.copy(titles = list.titles - title, removed = list.removed + (url to after(title.at, now)))
    }

    /** Puts back [title] where it was before it was removed */
    fun titleRestored(id: String, title: ListedTitle, now: Long): OwnLists = change(id) { list ->
        if (title.media.url in list) return@change list
        list.copy(titles = list.titles + title.copy(at = after(maxOf(title.at, list.removed[title.media.url] ?: 0), now)))
    }

    /** Moves the title at [url] to be before the one at [before], or to the end when that is null */
    fun moved(id: String, url: String, before: String?, now: Long): OwnLists = change(id) { list ->
        val places = placed(list.titles.map { it.media.url to it.place }, url, before, now) ?: return@change list
        list.copy(titles = list.titles.map { it.copy(place = places.getValue(it.media.url)) })
    }

    /** The same with the lists themselves */
    fun listMoved(id: String, before: String?, now: Long): OwnLists {
        val places = placed(lists.map { it.id to it.place }, id, before, now) ?: return this
        return copy(lists = lists.map { it.copy(place = places.getValue(it.id)) }).tidy()
    }

    /**
     * Both together, the same in either order and however often it is done. Titles added on either side are in it, one
     * that was removed after it was last added is not. A list deleted on one computer stays when the other one changed it after that.
     */
    fun merge(other: OwnLists): OwnLists {
        if (other == this || other == OwnLists()) return this
        val gone = latest(deleted, other.deleted)
        val theirs = other.lists.associateBy { it.id }
        val mine = lists.associateBy { it.id }
        val all = (mine.keys + theirs.keys).map { id ->
            val here = mine[id]
            val there = theirs[id]
            if (here == null || there == null) (here ?: there)!!.tidy() else here.merge(there)
        }
        return OwnLists(all.filter { it.touched >= (gone[it.id] ?: 0) }, gone).tidy()
    }

    /**
     * These from a backup in place of [current]: what was deleted or changed since the backup would otherwise be so again
     * after the next sync, as that is newer. What is not in the backup is not deleted, other computers still have it.
     */
    fun restoredOver(current: OwnLists): OwnLists {
        fun <T> Stamped<T>.over(now: Stamped<T>?) = if (now == null || now.at < at || now.value == value) this else Stamped(value, after(now.at, 0))
        val restored = lists.map { list ->
            val now = current.list(list.id)
            val gone = latest(list.removed, now?.removed.orEmpty())
            list.copy(
                name = list.name.over(now?.name), place = list.place.over(now?.place), onHome = list.onHome.over(now?.onHome), sort = list.sort.over(now?.sort),
                at = current.deleted[list.id]?.let { after(maxOf(it, list.at), 0) } ?: list.at,
                titles = list.titles.map { title ->
                    val removedAt = gone[title.media.url]
                    title.copy(
                        at = if (removedAt != null && removedAt >= title.at) after(removedAt, 0) else title.at,
                        place = title.place.over(now?.titles?.firstOrNull { it.media.url == title.media.url }?.place),
                    )
                },
                removed = gone,
            ).tidy()
        }
        return OwnLists(restored, latest(deleted, current.deleted)).tidy()
    }

    private fun tidy(): OwnLists {
        val ids = lists.mapTo(HashSet()) { it.id }
        return OwnLists(
            lists.sortedWith(compareBy({ it.place.value }, { it.place.at }, { it.id })),
            deleted.filterKeys { it !in ids }.newest(MAX_DELETED),
        )
    }

    /** With all times changed by [time] */
    internal fun atTime(time: (Long) -> Long): OwnLists {
        fun <T> Stamped<T>.moved() = copy(at = time(at))
        return OwnLists(
            lists.map { list ->
                list.copy(
                    name = list.name.moved(), place = list.place.moved(), onHome = list.onHome.moved(), sort = list.sort.moved(), at = time(list.at),
                    titles = list.titles.map { it.copy(at = time(it.at), since = time(it.since), place = it.place.moved()) },
                    removed = list.removed.mapValues { time(it.value) },
                )
            },
            deleted.mapValues { time(it.value) },
        )
    }

    companion object {
        const val MAX_LISTS = 50
        /** Per list. All of it is written each time something changes */
        const val MAX_TITLES = 500
        /** As the person counts them, an emoji is one */
        const val MAX_NAME = 60
        internal const val MAX_REMOVED = 500
        internal const val MAX_DELETED = 200

        fun newId(): String = UUID.randomUUID().toString()

        /** Room for one more place between two needs numbers that are apart */
        private const val LEAST_GAP = 1e-6

        private val space = Regex("""[\s\p{Cc}\p{Zs}\p{Zl}\p{Zp}]+""")

        /** On one line and not too long, in any script */
        fun cleanName(text: String): String = cutName(text.replace(space, " ").trim()).trim()

        /** Not longer than a name can be, and never through the middle of a letter with its accents or an emoji */
        fun cutName(text: String): String {
            val letters = BreakIterator.getCharacterInstance(Locale.ROOT).apply { setText(text) }
            val end = letters.next(MAX_NAME)
            // Accents without end are still one letter
            return (if (end == BreakIterator.DONE) text else text.substring(0, end)).take(MAX_NAME * 12)
        }

        private fun key(name: String) = Normalizer.normalize(cleanName(name), Normalizer.Form.NFKC).lowercase()

        private fun end(places: List<Double>): Double = (places.maxOrNull() ?: 0.0) + 1

        /** The places after [moving] was put in front of [before], null when it is there already */
        private fun placed(items: List<Pair<String, Stamped<Double>>>, moving: String, before: String?, now: Long): Map<String, Stamped<Double>>? {
            val index = items.indexOfFirst { it.first == moving }
            if (index < 0 || before == moving || items.getOrNull(index + 1)?.first == before) return null
            val others = items.filter { it.first != moving }.ifEmpty { return null }
            val to = others.indexOfFirst { it.first == before }.let { if (it < 0) others.size else it }
            val low = others.getOrNull(to - 1)?.second?.value
            val high = others.getOrNull(to)?.second?.value
            val place = when {
                low == null -> high!! - 1
                high == null -> low + 1
                else -> (low + high) / 2
            }
            val old = items[index].second
            if (low == null || high == null || high - low > LEAST_GAP) return items.toMap() + (moving to Stamped(place, after(old.at, now)))
            // No room left, or two that were added at the same place on two computers: all get a new one
            val order = others.map { it.first }.toMutableList().apply { add(to, moving) }
            val current = items.toMap()
            return order.withIndex().associate { (i, key) -> key to current.getValue(key).next(i + 1.0, now) }
        }
    }
}

private fun latest(a: Map<String, Long>, b: Map<String, Long>): Map<String, Long> =
    if (b.isEmpty()) a else if (a.isEmpty()) b else (a.keys + b.keys).associateWith { maxOf(a[it] ?: 0, b[it] ?: 0) }

private fun Map<String, Long>.newest(count: Int): Map<String, Long> =
    if (size <= count) this else entries.sortedWith(compareByDescending<Map.Entry<String, Long>> { it.value }.thenBy { it.key }).take(count).associate { it.toPair() }
