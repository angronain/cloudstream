package com.lagradost.cloudstream3.desktopsync

import android.content.Context
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchQuality
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.ui.APIRepository
import com.lagradost.cloudstream3.ui.home.HomeViewModel.ExpandableHomepageList
import com.lagradost.cloudstream3.ui.quicksearch.QuickSearchFragment
import com.lagradost.cloudstream3.utils.AppContextUtils.loadSearchResult
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.Coroutines.main
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.Event
import com.lagradost.cloudstream4.desktop.data.TitleMatch
import com.lagradost.cloudstream4.sync.SuggestedRow
import com.lagradost.cloudstream4.sync.SuggestedRows
import com.lagradost.cloudstream4.sync.SuggestedTitle
import com.lagradost.cloudstream4.sync.SyncTitle
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/** A title that the desktop app suggests, as a card. It is of no extension, see [SuggestedHome.open]. */
data class SuggestedCard(
    val title: SuggestedTitle,
    /** The title, and why it is there if the row does not say it */
    override val name: String,
    override val url: String = "https://www.themoviedb.org/${if (title.movie) "movie" else "tv"}/${title.id}",
    override val apiName: String = "",
    override var type: TvType? = if (title.movie) TvType.Movie else TvType.TvSeries,
    override var posterUrl: String? = title.posterUrl,
    override var posterHeaders: Map<String, String>? = null,
    override var id: Int? = null,
    override var quality: SearchQuality? = null,
    override var score: Score? = null,
) : SearchResponse

/** The titles that an account has watched, saved or given a thumb, by their names as there is nothing else to tell them by */
internal class KnownTitles(titles: List<SyncTitle>) {
    private val years = HashMap<String, MutableSet<Int?>>()

    init {
        titles.forEach { title ->
            val parts = TitleMatch.split(title.name)
            years.getOrPut(TitleMatch.key(parts.name)) { HashSet() } += title.year ?: parts.year
        }
    }

    fun has(title: SuggestedTitle): Boolean = years[TitleMatch.key(TitleMatch.split(title.name).name)]?.any { TitleMatch.yearFits(it, title.year) } == true
}

/**
 * What the desktop app suggests to the profile of the account in use, as rows of the home page. The computer worked them
 * out, here they are only kept until there are others, and shown without what is known or not allowed by now.
 */
object SuggestedHome {
    /** There are other rows for the account in use */
    val changed = Event<Boolean>()

    private const val KEY = "suggested:"
    /** A row with fewer looks like a mistake */
    private const val LEAST = 3
    private const val SEARCH_MS = 15_000L

    /** What the home page calls the rows of here, besides those of the extension */
    fun isKey(name: String) = name.startsWith(KEY)

    /** The rows by their keys, none for an account that is no profile of a computer */
    suspend fun rows(): Map<String, ExpandableHomepageList> {
        val context = CloudStreamApp.context ?: return emptyMap()
        val account = DataStoreHelper.selectedKeyIndex
        val held = DesktopSync.suggestions(account) ?: return emptyMap()
        val known = known(account)
        val titles = held.rows.flatMap { it.titles }.distinctBy { it.key }.filterNot(known::has)
        // They were checked for the limit on the computer, but the one here is what counts
        val allowed = AgeLimit.filter(titles) { LimitedTitle(it.name, it.year, it.movie, it.id) }.mapTo(HashSet()) { it.key }
        // Someone else can have come in meanwhile
        if (account != DataStoreHelper.selectedKeyIndex) return emptyMap()
        return rowsOf(held, allowed, { heading(context, it) }) { context.getString(R.string.suggested_because_format, it) }
    }

    internal fun rowsOf(held: SuggestedRows, allowed: Set<String>, heading: (SuggestedRow) -> String, because: (String) -> String): Map<String, ExpandableHomepageList> {
        val rows = LinkedHashMap<String, ExpandableHomepageList>()
        held.rows.forEach { row ->
            val saysWhy = row.kind != SuggestedRow.WATCHED && row.kind != SuggestedRow.FINISHED
            val cards = row.titles.filter { it.key in allowed }.map { title ->
                SuggestedCard(title, if (saysWhy && title.because.isNotEmpty()) "${title.name}\n${because(title.because)}" else title.name)
            }
            if (cards.size >= LEAST) heading(row).let { rows[KEY + it] = expandable(it, cards) }
        }
        return rows
    }

    private fun expandable(name: String, cards: List<SearchResponse>) = ExpandableHomepageList(HomePageList(name, CopyOnWriteArrayList(cards)), 1, false)

    /** [rows] without what was watched, saved or given a thumb since, the same ones if nothing was */
    fun withoutKnown(rows: Map<String, ExpandableHomepageList>): Map<String, ExpandableHomepageList> {
        if (rows.isEmpty()) return rows
        val known = known(DataStoreHelper.selectedKeyIndex)
        fun isKnown(card: SearchResponse) = card is SuggestedCard && known.has(card.title)
        if (rows.values.none { it.list.list.any(::isKnown) }) return rows
        return rows.mapValues { (_, row) -> expandable(row.list.name, row.list.list.filterNot(::isKnown)) }.filterValues { it.list.list.size >= LEAST }
    }

    /** After the first row of the extension, which is what people know the page by and what the channel of a TV is made of */
    fun merge(page: Map<String, ExpandableHomepageList>, suggested: Map<String, ExpandableHomepageList>): Map<String, ExpandableHomepageList> {
        if (suggested.isEmpty()) return page
        val names = page.values.mapTo(HashSet()) { it.list.name }
        val all = LinkedHashMap<String, ExpandableHomepageList>()
        page.entries.take(1).forEach { all[it.key] = it.value }
        // The page tells its rows apart by their names
        all += suggested.filterValues { it.list.name !in names }
        page.entries.drop(1).forEach { all[it.key] = it.value }
        return all
    }

    private fun known(account: Int): KnownTitles = AccountLibrary("$account").run {
        KnownTitles(bookmarks().map { it.title } + thumbs().map { it.title } + resumes().mapNotNull { it.title })
    }

    // Opening one

    private val opening = AtomicBoolean()

    /** The page of the title in the extension that the home page is of. When that does not have it all are searched, as on the desktop. */
    fun open(title: SuggestedTitle) {
        if (!opening.compareAndSet(false, true)) return
        showToast(CloudStreamApp.context?.getString(R.string.suggested_search_format, title.name))
        ioSafe {
            try {
                val api = APIHolder.getApiFromNameNull(DataStoreHelper.currentHomePage)?.takeIf { AgeLimit.allows(it) }
                val found = api?.let { withTimeoutOrNull(SEARCH_MS) { APIRepository(it).search(title.name, 1) } as? Resource.Success }?.value?.items.orEmpty()
                val match = pick(found, title)
                main { if (match != null) loadSearchResult(match) else searchAll(title) }
            } finally {
                opening.set(false)
            }
        }
    }

    fun searchAll(title: SuggestedTitle) = QuickSearchFragment.pushSearch(title.name)

    internal fun pick(found: List<SearchResponse>, title: SuggestedTitle): SearchResponse? {
        val named = found.filter { TitleMatch.sameName(TitleMatch.split(it.name).name, title.name) || TitleMatch.sameName(it.name, title.name) }
        fun year(item: SearchResponse) = AgeLimit.titleOf(item).year ?: TitleMatch.split(item.name).year
        val fitting = named.filter { TitleMatch.yearFits(title.year, year(it)) && (AgeLimit.isMovie(it.type) ?: title.movie) == title.movie }
        // One that says the year is certain, one that does not is likely
        return fitting.firstOrNull { year(it) != null } ?: fitting.firstOrNull()
    }

    // What the rows are called, the same as in the desktop app

    private fun heading(context: Context, row: SuggestedRow): String = when (row.kind) {
        SuggestedRow.WATCHED -> context.getString(R.string.suggested_watched_format, row.name)
        SuggestedRow.FINISHED -> context.getString(R.string.suggested_finished_format, row.name)
        SuggestedRow.SHORT -> context.getString(R.string.suggested_short)
        SuggestedRow.GENRE -> {
            val genre = genres[row.genre]?.let(context::getString)
            val language = row.language
            when {
                genre == null -> context.getString(R.string.suggested_for_you)
                language == null -> context.getString(R.string.suggested_genre_format, genre)
                else -> context.getString(R.string.suggested_genre_language_format, languageName(language, context.resources.configuration.locales()), genre)
            }
        }
        else -> context.getString(R.string.suggested_for_you)
    }

    @Suppress("DEPRECATION") // The other one is only there from Android 7 on
    private fun android.content.res.Configuration.locales(): Locale = locale ?: Locale.getDefault()

    /** "cn" is what TMDB calls Cantonese */
    internal fun languageName(code: String, shown: Locale): String = Locale.forLanguageTag(if (code == "cn") "yue" else code).getDisplayLanguage(shown).ifEmpty { code }

    /** By the numbers of TMDB */
    private val genres = mapOf(
        28 to R.string.suggested_action, 12 to R.string.suggested_adventure, 16 to R.string.suggested_animation, 35 to R.string.suggested_comedy,
        80 to R.string.suggested_crime, 99 to R.string.suggested_documentary, 18 to R.string.suggested_drama, 10751 to R.string.suggested_family,
        14 to R.string.suggested_fantasy, 36 to R.string.suggested_history, 27 to R.string.suggested_horror, 10402 to R.string.suggested_music,
        9648 to R.string.suggested_mystery, 10749 to R.string.suggested_romance, 878 to R.string.suggested_science_fiction,
        53 to R.string.suggested_thriller, 10752 to R.string.suggested_war, 37 to R.string.suggested_western,
    )
}
