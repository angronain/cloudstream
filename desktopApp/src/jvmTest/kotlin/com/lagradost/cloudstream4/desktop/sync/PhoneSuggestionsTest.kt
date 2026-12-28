package com.lagradost.cloudstream4.desktop.sync

import com.lagradost.cloudstream4.desktop.TestHome
import com.lagradost.cloudstream4.desktop.data.AppStore
import com.lagradost.cloudstream4.desktop.data.CatalogMemory
import com.lagradost.cloudstream4.desktop.data.JsonFileStore
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.data.Profile
import com.lagradost.cloudstream4.desktop.data.Recommendation
import com.lagradost.cloudstream4.desktop.data.RecommendationCache
import com.lagradost.cloudstream4.desktop.data.RecommendationResult
import com.lagradost.cloudstream4.desktop.data.RecommendationRow
import com.lagradost.cloudstream4.desktop.data.RowKind
import com.lagradost.cloudstream4.desktop.data.TasteLibrary
import com.lagradost.cloudstream4.desktop.data.TmdbTitle
import com.lagradost.cloudstream4.desktop.data.WatchList
import com.lagradost.cloudstream4.sync.SuggestedRow
import com.lagradost.cloudstream4.sync.SuggestedRows
import com.lagradost.cloudstream4.sync.SuggestedTitle
import com.lagradost.cloudstream4.sync.SyncAddress
import com.lagradost.cloudstream4.sync.SyncList
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The suggestions of a profile on its way to the phones and TVs */
class PhoneSuggestionsTest {
    private lateinit var dir: File
    private lateinit var store: AppStore
    private lateinit var suggestions: PhoneSuggestions
    private lateinit var pairings: PhonePairings
    private lateinit var server: PhoneSyncServer
    private lateinit var away: AwaySync
    private val secrets = MemorySecrets()
    private val storage = FakeDav()
    private val address get() = SyncAddress("127.0.0.1", server.port)
    private var isOn = true
    private var clock = 0L
    private var builds = 0
    private var written = 0
    private var allowed = { _: Int -> true }

    @Before
    fun start() {
        TestHome.use()
        dir = Files.createTempDirectory("phone-suggestions").toFile()
        store = AppStore(dir, { secrets }, true, pinRounds = 10)
        suggestions = PhoneSuggestions(
            dir, "computer", { isOn }, { id -> store.profiles.list.value.firstOrNull { it.id == id } }, { store.profiles.active.value.id }, ::libraryOf,
            { title, _ -> allowed(title.tmdbId!!) }, { _, _, _, _ -> result(20 + builds++ * 10) }, { "en" }, { System.currentTimeMillis() + clock },
        )
        pairings = PhonePairings(
            JsonFileStore(File(dir, "phones.json")), { secrets }, "Desktop", { store.profiles.active.value }, { store.profiles.list.value },
            { id -> store.data(id)?.syncSnapshot("", "Desktop") }, { changes, id -> store.data(id)?.mergeSync(changes) },
            object : PhonePairings.PhonesAway {
                override fun grant(phone: PairedPhone) = away.grant(phone)
                override fun removed(phone: PairedPhone, storageKey: ByteArray?) = away.removed(phone, storageKey)
            }, "computer", suggested = suggestions::rows,
        )
        away = AwaySync(store, JsonFileStore(File(dir, "away.json")), { secrets }, "Desktop", { pairings }, phonesUseHttp = true, suggested = suggestions)
        server = PhoneSyncServer(pairings, InetAddress.getLoopbackAddress(), 0)
    }

    @After
    fun stop() {
        server.close()
        storage.close()
        dir.deleteRecursively()
    }

    private fun libraryOf(profile: Profile) = store.data(profile.id)!!.let { TasteLibrary(bookmarks = it.bookmarks.value, history = it.history.value, dismissed = it.dismissedRecommendations.value) }

    private fun item(id: Int, because: String = "") = Recommendation(TmdbTitle(id, true, "Title $id", 2020, "/$id.jpg"), 1.0, because)

    private fun result(from: Int) = RecommendationResult(
        (from until from + 5).map { item(it, "Alien") }, listOf(RecommendationRow(RowKind.Genre, (from + 5 until from + 9).map(::item), genre = 878, language = "ko")), CatalogMemory(), 10, 0,
    )

    /** As the app writes it for the profile in use */
    private fun write(profile: String = Profile.MAIN, from: Int = 1, maxAge: Int? = null) = with(result(from)) {
        RecommendationCache(RecommendationCache.VERSION, 0, 0, maxAge, "en", LocalDate.now().toEpochDay(), 0, items, rows, memory, calls).write(RecommendationCache.file(dir, profile))
        // Others are known by the time of the file, and two can be written within a millisecond here
        RecommendationCache.file(dir, profile).setLastModified(System.currentTimeMillis() - 60_000 + 1_000 * written++)
    }

    private fun pairedPhone() = FakePhone().apply {
        pairings.startPairing()
        pair(this@PhoneSuggestionsTest.address, pairings.pairing.value!!.first.code)
    }

    private fun FakePhone.shown() = rows?.rows.orEmpty().map { row -> row.titles.map { it.id } }

    @Test
    fun aPhoneGetsTheFinishedRows() {
        val phone = pairedPhone()
        // Not made yet, and asked for again the next time
        phone.sync(address)
        assertNull(phone.rows)
        write()
        phone.sync(address)
        assertEquals(listOf(listOf(1, 2, 3, 4, 5), listOf(6, 7, 8, 9)), phone.shown())
        val rows = phone.rows!!.rows
        assertEquals(SuggestedRow.ALL, rows[0].kind)
        assertEquals(SuggestedTitle(1, true, "Title 1", 2020, "/1.jpg", "Alien"), rows[0].titles[0])
        assertEquals(Triple(SuggestedRow.GENRE, 878, "ko"), rows[1].let { Triple(it.kind, it.genre, it.language) })
        // The same ones are not sent twice
        assertNull(phone.sync(address).rows)
    }

    @Test
    fun whatWasWatchedOnThePhoneIsLeftOutAtOnce() {
        write()
        val phone = pairedPhone()
        phone.sync(address)
        // The library of the test calls every title the same
        store.data(Profile.MAIN)!!.setWatchList(MediaEntry("Title 2", "https://test/2", "Test", null, year = 2020), WatchList.Completed)
        store.data(Profile.MAIN)!!.dismissRecommendation("movie:3")
        phone.sync(address)
        assertEquals(listOf(1, 4, 5), phone.shown().first())
        assertEquals(SyncList.Completed, phone.list("https://test/2"))
    }

    @Test
    fun turnedOffThereMeansNoneHere() {
        write()
        val phone = pairedPhone()
        phone.sync(address)
        assertTrue(phone.shown().isNotEmpty())
        isOn = false
        phone.sync(address)
        assertTrue(phone.shown().isEmpty())
        assertNull(phone.sync(address).rows)
        isOn = true
        phone.sync(address)
        assertTrue(phone.shown().isNotEmpty())
    }

    @Test
    fun aLimitHolds() {
        val child = store.profiles.create(Profile("", "Child", maxAge = 7))
        // Made for someone else's age
        write(child.id)
        assertEquals(0, suggestions.rows(child.id)!!.rows.size)
        write(child.id, maxAge = 7)
        allowed = { it % 2 == 1 }
        assertEquals(listOf(listOf(1, 3, 5), listOf(7, 9)), suggestions.rows(child.id)!!.rows.map { row -> row.titles.map { it.id } })
        store.profiles.edit(child.id) { it.copy(maxAge = 3) }
        assertEquals(0, suggestions.rows(child.id)!!.rows.size)
    }

    @Test
    fun theyAlsoComeThroughTheStorage() {
        write()
        away.turnOn(AwayStorage(StorageKind.Other, storage.address, storage.user, allowHttp = true), storage.password, null)
        val phone = pairedPhone()
        assertNull(phone.rows)
        away.sync()
        assertTrue(!away.hasChanges())
        server.close()
        phone.syncAway()
        assertEquals(listOf(1, 2, 3, 4, 5), phone.shown().first())
        // Others are a reason to write them there
        write(from = 40)
        RecommendationCache.file(dir, Profile.MAIN).setLastModified(System.currentTimeMillis() + 5_000)
        assertTrue(away.hasChanges())
        away.sync()
        phone.syncAway()
        assertEquals(listOf(40, 41, 42, 43, 44), phone.shown().first())
    }

    @Test
    fun aProfileThatIsNotInUseHereGetsItsOwn() = runBlocking {
        val other = store.profiles.create(Profile("", "Other"))
        assertNull(suggestions.rows(other.id))
        // The one in use makes them itself
        suggestions.refresh(Profile.MAIN)
        assertEquals(0, builds)
        suggestions.refresh(other.id)
        assertEquals(1, builds)
        assertEquals(20, suggestions.rows(other.id)!!.rows.first().titles.first().id)
        // Nothing new to know
        clock += 24 * 60 * 60_000L
        suggestions.refresh(other.id)
        assertEquals(1, builds)
        store.data(other.id)!!.setWatchList(MediaEntry("Something", "https://test/x", "Test", null), WatchList.Completed)
        suggestions.refresh(other.id)
        assertEquals(2, builds)
        // But not with every episode
        store.data(other.id)!!.setWatchList(MediaEntry("Something else", "https://test/y", "Test", null), WatchList.Completed)
        suggestions.refresh(other.id)
        assertEquals(2, builds)
        assertNull(suggestions.rows("deleted"))
        assertNotNull(suggestions.rows(other.id))
        Unit
    }

    @Test
    fun onlyWhatIsRightIsTaken() {
        fun row(vararg titles: SuggestedTitle) = SuggestedRows(5, "a", listOf(SuggestedRow("new kind", "Name", titles = titles.toList())))
        assertNull(row(SuggestedTitle(1, true, "A", poster = "https://example.org/track.jpg")).checked().rows[0].titles[0].poster)
        assertNull(row(SuggestedTitle(1, true, "A", poster = "/../x.jpg")).checked().rows[0].titles[0].poster)
        assertEquals(0, row(SuggestedTitle(1, true, " ")).checked().rows.size)
        assertEquals(40, row(*Array(500) { SuggestedTitle(it, true, "A") }).checked().rows[0].titles.size)
        assertNull(SuggestedRows.read("{"))
        val rows = row(SuggestedTitle(1, true, "A"))
        assertEquals(rows, SuggestedRows.read(rows.text()))
        assertEquals(rows.mark, rows.copy(time = 9).mark)
        assertNotEquals(rows.mark, row(SuggestedTitle(2, true, "A")).mark)
        // The newest of several computers, and always the word of the one they are from
        assertTrue(rows.replaces(null) && rows.replaces(rows) && rows.copy(time = 6, computer = "b").replaces(rows))
        assertTrue(!rows.replaces(rows.copy(time = 100_000)) && !rows.copy(computer = "b").replaces(rows))
        // One without any only speaks for itself
        val none = SuggestedRows(5, "a")
        assertTrue(none.replaces(rows) && !none.copy(time = 6, computer = "b").replaces(rows) && rows.copy(time = 1, computer = "b").replaces(none))
    }
}
