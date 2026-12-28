package com.lagradost.cloudstream4.desktop.quick

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream4.desktop.TestHome
import com.lagradost.cloudstream4.desktop.data.InstalledPlugin
import com.lagradost.cloudstream4.desktop.data.JsonFileStore
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.data.Position
import com.lagradost.cloudstream4.desktop.data.Profile
import com.lagradost.cloudstream4.desktop.data.QuickUses
import com.lagradost.cloudstream4.desktop.data.Settings
import com.lagradost.cloudstream4.desktop.data.WatchList
import com.lagradost.cloudstream4.desktop.data.WatchProgress
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.downloads.DownloadItem
import com.lagradost.cloudstream4.desktop.downloads.DownloadStatus
import com.lagradost.cloudstream4.desktop.ui.QuickAction
import com.lagradost.cloudstream4.desktop.ui.QuickEntry
import com.lagradost.cloudstream4.desktop.ui.QuickLibrary
import com.lagradost.cloudstream4.desktop.ui.QuickSearch
import com.lagradost.cloudstream4.desktop.ui.QuickTarget
import com.lagradost.cloudstream4.desktop.ui.Tab
import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlin.system.measureNanoTime
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class QuickSearchTest {
    @BeforeTest
    fun home() = TestHome.use()

    private fun media(name: String, type: TvType = TvType.Movie) = MediaEntry(name, "https://example.org/$name", "Example", type = type)
    private fun entry(name: String, usedAt: Long = 0) = QuickEntry(name, name, QuickTarget.Title(media(name)), usedAt = usedAt)
    private fun find(entries: List<QuickEntry>, text: String) = QuickSearch.find(entries, text).map { it.title }

    @Test
    fun theBestMatchIsFirstThenWhatWasUsedLast() {
        val entries = listOf(entry("Paradise Lost", 9), entry("Lost in Space", 1), entry("Lost Highway", 5), entry("Lost"), entry("Lostalgia"), entry("Last"))
        assertEquals(listOf("Lost", "Lost Highway", "Lost in Space", "Lostalgia", "Paradise Lost"), find(entries, "lost"))
    }

    @Test
    fun aTypingMistakeOnlyCountsWhenNothingElseMatches() {
        val entries = listOf(entry("Stranger Things"), entry("Strange New Worlds"))
        assertEquals(listOf("Strange New Worlds", "Stranger Things"), find(entries, "strange").sorted())
        assertEquals(listOf("Stranger Things"), find(entries, "stranger"))
        assertEquals(listOf("Stranger Things"), find(entries, "strnager things"))
    }

    @Test
    fun withoutATextItListsTheLastUsed() {
        assertEquals(listOf("B", "A"), find(listOf(entry("A", 1), entry("B", 2), entry("C")), " "))
        // Nothing was used yet
        assertEquals(Tab.entries.map { it.title }, find(listOf(entry("A")) + QuickSearch.pages(emptyMap()), ""))
    }

    @Test
    fun eachTitleIsThereOnceAsWhatIsMostUseful() {
        val show = media("Show", TvType.TvSeries)
        val seen = media("Seen movie")
        val started = media("Started movie")
        val listed = media("Listed")
        val file = media("One file")
        val episodes = media("Several files", TvType.TvSeries)
        fun download(media: MediaEntry, id: String) = DownloadItem(id, media, media.name, filePath = "/tmp/$id", status = DownloadStatus.Completed)
        val entries = QuickSearch.titles(
            QuickLibrary(
                history = listOf(
                    WatchProgress(show, "Show · S1 E4", "e4", 1, 4, updatedAt = 30),
                    WatchProgress(seen, null, "seen", updatedAt = 20), WatchProgress(started, null, "started", updatedAt = 10),
                ),
                positions = mapOf("e4" to Position(99, 100), "seen" to Position(99, 100), "started" to Position(10, 100)),
                bookmarks = listOf(show, seen, listed),
                watchLists = mapOf(listed.url to WatchList.OnHold),
                downloads = listOf(download(show, "e4"), download(file, "f"), download(episodes, "a"), download(episodes, "b")),
            ),
        ) { true }.associateBy { it.title }
        assertEquals(setOf("Show", "Seen movie", "Started movie", "Listed", "One file", "Several files"), entries.keys)
        assertIs<QuickTarget.Continue>(entries.getValue("Show").target)
        assertTrue(tr("S{0} E{1}", 1, 4) in entries.getValue("Show").detail!!)
        assertIs<QuickTarget.Title>(entries.getValue("Seen movie").target)
        assertIs<QuickTarget.Continue>(entries.getValue("Started movie").target)
        assertTrue(tr("On hold") in entries.getValue("Listed").detail!!)
        assertIs<QuickTarget.PlayDownload>(entries.getValue("One file").target)
        assertEquals(QuickTarget.OpenTab(Tab.Downloads, episodes), entries.getValue("Several files").target)
        assertEquals(30, entries.getValue("Show").usedAt)
    }

    @Test
    fun titlesThatAreNotAllowedAreNotThere() {
        val library = QuickLibrary(
            history = listOf(WatchProgress(media("Scary"), null, "a")), bookmarks = listOf(media("Scary"), media("Nice")),
            downloads = listOf(DownloadItem("a", media("Scary"), "Scary", filePath = "/tmp/a", status = DownloadStatus.Completed)),
        )
        assertEquals(listOf("Nice"), QuickSearch.titles(library) { it.name == "Nice" }.map { it.title })
        // Nothing is known about these, and channels never have a rating
        assertFalse(QuickSearch.isAllowed(media("Nobody looked this up"), 12))
        assertFalse(QuickSearch.isAllowed(media("Channel", TvType.Live), 18))
        assertTrue(QuickSearch.isAllowed(media("Channel", TvType.Live), null))
    }

    @Test
    fun anAgeLimitLeavesOutExtensionsNothingIsKnownAbout() {
        val plugins = listOf(InstalledPlugin("Helper", "Helper", "https://example.org", 1, "/tmp/helper.jar"))
        assertEquals(listOf("Helper"), QuickSearch.extensions(plugins, emptyList(), null, emptyMap()).map { it.title })
        assertEquals(emptyList(), QuickSearch.extensions(plugins, emptyList(), 12, emptyMap()))
    }

    @Test
    fun actionsFitTheProfile() {
        val parent = Profile("main", "Ada")
        val child = Profile("child", "Kim", maxAge = 7)
        fun actions(guarded: Boolean, syncs: Boolean) = QuickSearch.actions(listOf(parent, child), child, Settings(recommendations = false), guarded, syncs, emptyMap())
        val guarded = actions(guarded = true, syncs = false)
        assertEquals(listOf<QuickTarget>(QuickTarget.SwitchProfile(parent), QuickTarget.Do(QuickAction.RefreshHome), QuickTarget.Do(QuickAction.CheckEpisodes)), guarded.map { it.target })
        assertEquals(tr("Switch to {0}", "Ada"), find(guarded, "ada").single())
        assertEquals(tr("Switch to {0}", "Ada"), find(guarded, "switch").single())
        assertEquals(5, actions(guarded = false, syncs = true).size)
    }

    @Test
    fun usesAreKeptAndLimited() {
        val file = File(Files.createTempDirectory("quick").toFile(), "data.json")
        var now = 0L
        val uses = QuickUses(JsonFileStore(file)) { ++now }
        repeat(100) { uses.used("page:$it") }
        uses.used("page:60")
        assertEquals(60, uses.all().size)
        assertEquals(101, uses.all()["page:60"])
        assertEquals(null, uses.all()["page:20"])
    }

    /** Typing must not wait for it. It took 1 to 6 ms per letter on an M-series Mac, the limit is only there to notice when that changes a lot */
    @Test
    fun thousandsOfTitlesAreSearchedWhileTyping() {
        val random = Random(1)
        val words = listOf("star", "night", "return", "secret", "garden", "dragon", "étoile", "maison", "summer", "winter", "king", "queen", "lost", "city", "战争", "流浪地球", "Ghost", "runner", "of", "the")
        val medias = List(5000) { i -> media(List(1 + random.nextInt(5)) { words[random.nextInt(words.size)] }.joinToString(" ") + " $i") }
        lateinit var entries: List<QuickEntry>
        val read = measureNanoTime { entries = QuickSearch.titles(QuickLibrary(bookmarks = medias)) { true } }
        val typed = "secret garden".indices.map { "secret garden".take(it + 1) } + listOf("dargon", "wintre maison", "lldq", "流浪")
        repeat(3) { typed.forEach { QuickSearch.find(entries, it) } }
        val times = typed.map { text -> text to measureNanoTime { assertTrue(QuickSearch.find(entries, text).isNotEmpty(), text) } / 1_000_000.0 }
        println("5,000 titles read in %.0f ms, searched in %s".format(read / 1e6, times.joinToString { (text, ms) -> "'$text' %.1f ms".format(ms) }))
        assertTrue(times.all { it.second < 200 }, times.toString())
    }
}
