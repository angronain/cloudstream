package com.lagradost.cloudstream4.desktop.sync

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream4.desktop.TestHome
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.JsonFileStore
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.data.Profile
import com.lagradost.cloudstream4.desktop.data.SecretStore
import com.lagradost.cloudstream4.desktop.data.Thumb
import com.lagradost.cloudstream4.desktop.data.WatchList
import com.lagradost.cloudstream4.desktop.data.WatchProgress
import com.lagradost.cloudstream4.desktop.sync.FakePhoneStore.Companion.dataOf
import com.lagradost.cloudstream4.desktop.sync.FakePhoneStore.Companion.idOf
import com.lagradost.cloudstream4.desktop.sync.FakePhoneStore.Companion.movie
import com.lagradost.cloudstream4.desktop.sync.FakePhoneStore.Companion.show
import com.lagradost.cloudstream4.sync.PairingCode
import com.lagradost.cloudstream4.sync.SyncAddress
import com.lagradost.cloudstream4.sync.SyncException
import com.lagradost.cloudstream4.sync.SyncFailure
import com.lagradost.cloudstream4.sync.SyncList
import com.lagradost.cloudstream4.sync.SyncThumb
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import kotlin.concurrent.thread
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MemorySecrets : SecretStore {
    val values = HashMap<String, String>()
    override val name = "memory"
    override fun get(key: String) = values[key]
    override fun set(key: String, value: String) {
        values[key] = value
    }

    override fun remove(key: String) {
        values.remove(key)
    }
}

/** Passes messages on between the two, and does to them what someone on the network could */
class Middleman(private val to: Int, private val change: (fromPhone: Boolean, index: Int, frame: ByteArray) -> ByteArray?) : AutoCloseable {
    private val server = ServerSocket(0, 5, InetAddress.getLoopbackAddress())
    val address = SyncAddress("127.0.0.1", server.localPort)
    val seen = java.util.Collections.synchronizedList(ArrayList<Pair<Boolean, ByteArray>>())

    init {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val phone = runCatching { server.accept() }.getOrNull() ?: break
                val desktop = Socket(InetAddress.getLoopbackAddress(), to)
                pump(phone, desktop, true)
                pump(desktop, phone, false)
            }
        }
    }

    private fun pump(from: Socket, to: Socket, fromPhone: Boolean) = thread(isDaemon = true) {
        runCatching {
            val input = DataInputStream(from.getInputStream())
            val output = DataOutputStream(to.getOutputStream())
            var index = 0
            while (true) {
                val frame = ByteArray(input.readInt()).also(input::readFully)
                seen += fromPhone to frame
                val changed = change(fromPhone, index++, frame) ?: break
                output.write(java.nio.ByteBuffer.allocate(4 + changed.size).putInt(changed.size).put(changed).array())
                output.flush()
            }
        }
        from.close()
        to.close()
    }

    override fun close() = server.close()
}

/**
 * The desktop app's server and library, and all of the phone's part that is not Android, over the loopback address.
 * The desktop's library is the app's own, shared by the tests, so every test has urls of its own.
 */
class PhoneSyncTest {
    private lateinit var pairings: PhonePairings
    private lateinit var server: PhoneSyncServer
    private lateinit var file: File
    private val secrets = MemorySecrets()
    private val anna = Profile(Profile.MAIN, "Anna")
    private val address get() = SyncAddress("127.0.0.1", server.port)

    @Before
    fun start() {
        TestHome.use()
        file = Files.createTempFile("phones", ".json").toFile().apply { delete(); deleteOnExit() }
        pairings = PhonePairings(
            JsonFileStore(file), { secrets }, "Desktop", { anna }, { listOf(anna) },
            { AppData.syncSnapshot("Desktop", it) }, { snapshot, profile -> AppData.mergeSync(snapshot, profile) },
        )
        server = PhoneSyncServer(pairings, InetAddress.getLoopbackAddress(), 0)
    }

    @After
    fun stop() = server.close()

    private fun code(): String {
        pairings.startPairing()
        return pairings.pairing.value!!.first.code
    }

    private fun pairedPhone(clock: Long = 0, before: FakePhone.() -> Unit = {}) = FakePhone(clock).apply {
        before()
        pair(this@PhoneSyncTest.address, code())
    }

    private fun failure(block: () -> Unit) = assertFailsWith<SyncException> { block() }.failure

    private fun media(url: String, type: TvType = TvType.TvSeries) = MediaEntry("Title", url, "Test", null, type)
    private fun history(url: String) = AppData.history.value.firstOrNull { it.media.url == url }

    private fun watch(url: String, season: Int, episode: Int, positionMs: Long, at: Long = System.currentTimeMillis()) = AppData.saveProgress(
        WatchProgress(media(url), "S$season E$episode", dataOf(url, season, episode), season, episode, positionMs, 1_200_000, at)
    )

    /** Android and the desktop app are rarely changed in the same millisecond, the tests would be */
    private fun later() = Thread.sleep(5)

    @Test
    fun pairsAndSyncsBothWays() {
        val fromDesktop = "https://test/a1"
        val fromPhone = "https://test/a2"
        AppData.setWatchList(media(fromDesktop), WatchList.Watching)
        watch(fromDesktop, 1, 2, 300_000)
        val phone = FakePhone()
        phone.bookmark(fromPhone, SyncList.OnHold)
        phone.play(show(fromPhone, 1 to 1, 1 to 2), 1, 600_000)

        val info = phone.pair(address, code())
        assertEquals("Desktop", info.name)
        assertEquals("Anna", info.profile)
        assertNull(pairings.pairing.value, "The code works once")
        val listed = pairings.phones.value.single()
        assertEquals(listOf("Phone", "Me", Profile.MAIN), listOf(listed.name, listed.account, listed.profileId))
        assertTrue(listed.lastSync > 0)

        assertEquals(WatchList.OnHold, AppData.watchList(fromPhone))
        val watched = assertNotNull(history(fromPhone))
        assertEquals(dataOf(fromPhone, 1, 2), watched.episodeData)
        assertEquals(listOf(1, 2), listOf(watched.season, watched.episode))
        assertEquals(600_000, watched.positionMs)
        assertEquals(600_000, AppData.positions.value.getValue(dataOf(fromPhone, 1, 2)).positionMs)

        assertEquals(SyncList.Watching, phone.list(fromDesktop))
        // Which number the episode has only shows on its page
        assertNull(phone.resume(fromDesktop))
        assertTrue(phone.library.waiting().any { it.url == fromDesktop })
        val page = show(fromDesktop, 1 to 1, 1 to 2, 1 to 3)
        assertTrue(phone.open(page))
        assertEquals(page.episodes[1].id, phone.resume(fromDesktop)?.episodeId)
        assertEquals(300_000, phone.store.positions.getValue(page.episodes[1].id).positionMs)
        assertTrue(phone.library.waiting().none { it.url == fromDesktop })
    }

    @Test
    fun syncingAgainChangesNothing() {
        val phone = pairedPhone {
            bookmark("https://test/b1", SyncList.Watching)
            play(show("https://test/b1", 1 to 1, 1 to 2), 0, 500_000)
        }
        phone.sync(address)
        val before = AppData.syncSnapshot("").copy(savedAt = 0)
        val records = phone.library.records()
        val writes = phone.store.writes
        repeat(2) { phone.sync(address) }
        phone.restart()
        phone.sync(address)
        assertEquals(before, AppData.syncSnapshot("").copy(savedAt = 0))
        assertEquals(records, phone.library.records())
        assertEquals(writes, phone.store.writes)
    }

    @Test
    fun theLatestChangeWins() {
        val url = "https://test/c1"
        val phone = pairedPhone { bookmark(url, SyncList.Watching) }
        later()
        AppData.setWatchList(media(url), WatchList.Completed)
        phone.sync(address)
        assertEquals(SyncList.Completed, phone.list(url))
        later()
        phone.bookmark(url, SyncList.Dropped)
        phone.sync(address)
        assertEquals(WatchList.Dropped, AppData.watchList(url))
        // Changed on both sides
        later()
        phone.bookmark(url, SyncList.OnHold)
        later()
        AppData.setWatchList(media(url), WatchList.Watching)
        phone.sync(address)
        assertEquals(SyncList.Watching, phone.list(url))
        assertEquals(WatchList.Watching, AppData.watchList(url))
    }

    @Test
    fun removalsCarryOver() {
        val one = "https://test/d1"
        val two = "https://test/d2"
        val phone = pairedPhone {
            listOf(one, two).forEach {
                bookmark(it, SyncList.Watching)
                play(show(it, 1 to 1, 1 to 2), 0, 500_000)
            }
        }
        later()
        phone.removeBookmark(one)
        phone.removeResume(one)
        AppData.toggleBookmark(media(two))
        AppData.removeHistory(two)
        phone.sync(address)
        assertNull(AppData.watchList(one))
        assertNull(history(one))
        assertNull(phone.list(two))
        assertNull(phone.resume(two))
        // Added again
        later()
        phone.bookmark(two, SyncList.Completed)
        AppData.toggleBookmark(media(one))
        phone.sync(address)
        assertEquals(WatchList.Completed, AppData.watchList(two))
        assertEquals(SyncList.PlanToWatch, phone.list(one))
    }

    @Test
    fun pairingOnlyAdds() {
        val removedHere = "https://test/e1"
        val removedThere = "https://test/e2"
        val unopened = "https://test/e3"
        val old = System.currentTimeMillis() - 100_000
        // Removed on desktop after the phone last changed it
        AppData.toggleBookmark(media(removedHere))
        AppData.toggleBookmark(media(removedHere))
        AppData.removeHistory(removedHere)
        AppData.removeHistory(unopened)
        AppData.setWatchList(media(removedThere), WatchList.Watching)
        later()
        val phone = FakePhone()
        phone.bookmark(removedHere, SyncList.Watching, old)
        phone.play(show(removedHere, 1 to 1, 1 to 2), 0, 500_000, time = old)
        phone.play(show(unopened, 1 to 1, 1 to 2), 0, 500_000, time = old)
        // Its page was not opened since the app started
        phone.restart()
        phone.open(show(removedHere, 1 to 1, 1 to 2))
        phone.removeBookmark(removedThere)
        phone.pair(address, code())
        repeat(2) { phone.sync(address) }

        assertEquals(SyncList.Watching, phone.list(removedHere))
        assertEquals(WatchList.Watching, AppData.watchList(removedHere))
        assertNotNull(phone.resume(removedHere))
        assertNotNull(history(removedHere))
        assertEquals(SyncList.Watching, phone.list(removedThere))
        assertEquals(WatchList.Watching, AppData.watchList(removedThere))
        assertNotNull(phone.resume(unopened))
        phone.open(show(unopened, 1 to 1, 1 to 2))
        phone.sync(address)
        assertNotNull(phone.resume(unopened))
        assertNotNull(history(unopened))
    }

    @Test
    fun clocksAnHourApart() {
        for (hour in listOf(3_600_000L, -3_600_000L)) {
            val url = "https://test/f$hour"
            val other = "https://test/g$hour"
            val phone = pairedPhone(hour) {
                bookmark(url, SyncList.Watching)
                play(show(other, 1 to 1, 1 to 2), 0, 500_000)
            }
            assertTrue(history(other)!!.updatedAt <= System.currentTimeMillis())
            Thread.sleep(60)
            AppData.setWatchList(media(url), WatchList.Completed)
            watch(other, 1, 2, 100_000)
            phone.sync(address)
            assertEquals(SyncList.Completed, phone.list(url), "clock off by $hour")
            assertEquals(2, phone.resume(other)?.episode)
            Thread.sleep(60)
            phone.bookmark(url, SyncList.OnHold)
            phone.sync(address)
            assertEquals(WatchList.OnHold, AppData.watchList(url), "clock off by $hour")
        }
    }

    @Test
    fun aWrongCodeGetsThreeTries() {
        val right = code()
        val wrong = if (right == "123456") "654321" else "123456"
        val phone = FakePhone()
        repeat(PairingCode.TRIES) { assertEquals(SyncFailure.WrongCode, failure { phone.pair(address, wrong) }) }
        assertEquals(SyncFailure.NotPairing, failure { phone.pair(address, right) })
        assertTrue(pairings.phones.value.isEmpty() && secrets.values.isEmpty())
        // Typed right the second time
        val again = code()
        assertEquals(SyncFailure.WrongCode, failure { phone.pair(address, if (again == "123456") "654321" else "123456") })
        phone.pair(address, again.chunked(3).joinToString(" "))
        assertEquals(1, pairings.phones.value.size)
    }

    @Test
    fun aCodeIsNeeded() {
        assertEquals(SyncFailure.NotPairing, failure { FakePhone().pair(address, "123456") })
        val code = code()
        pairings.stopPairing()
        assertEquals(SyncFailure.NotPairing, failure { FakePhone().pair(address, code) })
        var now = 0L
        val old = PairingCode("123456") { now }
        assertTrue(old.isOpen)
        now = PairingCode.LIFETIME_MS
        assertTrue(!old.isOpen)
    }

    @Test
    fun aBrokenOffTryCounts() {
        val code = code()
        // Hangs up when the desktop app has answered, before it finds out whether the code was right
        Middleman(server.port) { fromPhone, index, frame -> frame.takeUnless { fromPhone && index == 1 } }.use { middle ->
            repeat(PairingCode.TRIES) { assertEquals(SyncFailure.Broken, failure { FakePhone().pair(middle.address, code) }) }
        }
        assertEquals(SyncFailure.NotPairing, failure { FakePhone().pair(address, code) })
    }

    @Test
    fun aReplayedConnectionIsRefused() {
        val url = "https://test/h1"
        val phone = pairedPhone { bookmark(url, SyncList.Watching) }
        val recorded = Middleman(server.port) { _, _, frame -> frame }.use { middle ->
            later()
            phone.bookmark(url, SyncList.Completed)
            phone.sync(middle.address)
            middle.seen.filter { it.first }.map { it.second }
        }
        assertEquals(WatchList.Completed, AppData.watchList(url))
        assertTrue(recorded.size >= 4)
        AppData.setWatchList(media(url), WatchList.Dropped)
        val last = pairings.phones.value.single().lastSync
        Socket(InetAddress.getLoopbackAddress(), server.port).use { socket ->
            socket.soTimeout = 5_000
            val output = DataOutputStream(socket.getOutputStream())
            val input = DataInputStream(socket.getInputStream())
            output.writeInt(recorded[0].size)
            output.write(recorded[0])
            ByteArray(input.readInt()).also(input::readFully)
            runCatching {
                recorded.drop(1).forEach {
                    output.writeInt(it.size)
                    output.write(it)
                }
            }
            // Nothing but the end
            assertTrue(runCatching { input.readInt() }.isFailure)
        }
        assertEquals(WatchList.Dropped, AppData.watchList(url))
        assertEquals(last, pairings.phones.value.single().lastSync)
    }

    @Test
    fun aRepeatedMessageIsRefused() {
        val phone = pairedPhone()
        var previous = ByteArray(0)
        // The index is sent in place of the records, both came from the phone moments ago
        Middleman(server.port) { fromPhone, index, frame ->
            if (!fromPhone) frame else (if (index == 4) previous else frame).also { if (index == 3) previous = frame }
        }.use { middle -> assertEquals(SyncFailure.Broken, failure { phone.sync(middle.address) }) }
        phone.sync(address)
    }

    @Test
    fun aChangedMessageIsRefused() {
        val url = "https://test/i1"
        val phone = pairedPhone()
        later()
        phone.bookmark(url, SyncList.Watching)
        // Every message in turn, in both directions
        for (fromPhone in listOf(true, false)) for (changed in 0..(if (fromPhone) 4 else 3)) {
            var reached = false
            Middleman(server.port) { direction, index, frame ->
                if (direction == fromPhone && index == changed) {
                    reached = true
                    frame.copyOf().also { it[it.size / 2] = (it[it.size / 2].toInt() xor 1).toByte() }
                } else frame
            }.use { middle ->
                val failure = failure { phone.sync(middle.address) }
                assertTrue(failure == SyncFailure.Broken || failure == SyncFailure.NotPaired, "$fromPhone $changed $failure")
            }
            assertTrue(reached, "$fromPhone $changed")
        }
        phone.sync(address)
        assertEquals(WatchList.Watching, AppData.watchList(url))
    }

    @Test
    fun aChangedPairingIsRefused() {
        for (changed in 0..1) {
            Middleman(server.port) { fromPhone, index, frame ->
                // A digit of one of the numbers
                if (fromPhone && index == changed) frame.toString(Charsets.UTF_8).let { text ->
                    val at = text.indexOf("\"proof") + 12
                    text.replaceRange(at, at + 1, if (text[at] == '1') "2" else "1").toByteArray()
                } else frame
            }.use { middle -> assertEquals(SyncFailure.Broken, failure { FakePhone().pair(middle.address, code()) }) }
        }
        assertTrue(pairings.phones.value.isEmpty())
    }

    @Test
    fun aCutConnectionLeavesBothWhole() {
        val here = "https://test/j1"
        val there = "https://test/j2"
        val phone = pairedPhone()
        later()
        AppData.setWatchList(media(here), WatchList.Watching)
        phone.bookmark(there, SyncList.Completed)
        for (last in 0..4) {
            Middleman(server.port) { fromPhone, index, frame -> frame.takeIf { !fromPhone || index < last } }.use { middle ->
                assertEquals(SyncFailure.Broken, failure { phone.sync(middle.address) })
            }
            assertNull(phone.list(here))
            assertNull(AppData.watchList(there))
        }
        // Cut after the desktop app took the phone's part, the phone does not know that
        Middleman(server.port) { fromPhone, index, frame -> frame.takeIf { fromPhone || index < 3 } }.use { middle ->
            assertEquals(SyncFailure.Broken, failure { phone.sync(middle.address) })
        }
        assertNull(phone.list(here))
        phone.sync(address)
        assertEquals(SyncList.Watching, phone.list(here))
        assertEquals(WatchList.Completed, AppData.watchList(there))
    }

    @Test
    fun otherVersions() {
        val phone = pairedPhone()
        fun version(fromPhone: Boolean, version: Int) = Middleman(server.port) { direction, index, frame ->
            if (direction != fromPhone || index != 0) frame
            else frame.toString(Charsets.UTF_8).replace("\"version\":1,\"oldest\":1", "\"version\":$version,\"oldest\":$version").toByteArray()
        }
        fun answer(version: Int): SyncFailure {
            // A desktop app of that version, which does not know this one
            val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
            thread(isDaemon = true) {
                server.accept().use { socket ->
                    val input = DataInputStream(socket.getInputStream())
                    ByteArray(input.readInt()).also(input::readFully)
                    val text = """{"version":$version,"oldest":$version,"refused":"version"}""".toByteArray()
                    DataOutputStream(socket.getOutputStream()).run {
                        writeInt(text.size)
                        write(text)
                    }
                }
            }
            return failure { phone.sync(SyncAddress("127.0.0.1", server.localPort)) }.also { server.close() }
        }
        assertEquals(SyncFailure.OldDesktop, answer(0))
        assertEquals(SyncFailure.OldPhone, answer(2))
        // The desktop app refuses versions it cannot speak with, in both cases without looking at the rest
        version(true, 0).use { assertNotEquals(SyncFailure.Unreachable, failure { phone.sync(it.address) }) }
        version(true, 2).use { assertNotEquals(SyncFailure.Unreachable, failure { phone.sync(it.address) }) }
        phone.sync(address)
    }

    @Test
    fun removedDevicesStaySo() {
        val phone = pairedPhone()
        pairings.forget(phone.key!!.id)
        assertTrue(secrets.values.isEmpty())
        assertEquals(SyncFailure.NotPaired, failure { phone.sync(address) })

        val other = pairedPhone()
        other.forget(address)
        assertTrue(pairings.phones.value.isEmpty() && secrets.values.isEmpty())
        assertEquals(SyncFailure.NotPaired, failure { other.sync(address) })
    }

    @Test
    fun anotherKeyIsRefused() {
        val phone = pairedPhone()
        val key = phone.key!!
        phone.key = com.lagradost.cloudstream4.sync.PairingKey(key.id, ByteArray(32), key.storageKey)
        assertEquals(SyncFailure.Broken, failure { phone.sync(address) })
    }

    @Test
    fun keysAreAgreedOnAndNeverSent() {
        val phone = FakePhone()
        val seen = Middleman(server.port) { _, _, frame -> frame }.use { middle ->
            phone.pair(middle.address, code())
            middle.seen.map { it.second.toString(Charsets.ISO_8859_1) }
        }
        val key = phone.key!!
        val hex = { bytes: ByteArray -> bytes.joinToString("") { "%02x".format(it) } }
        assertEquals(hex(key.secret) + hex(key.storageKey), secrets.values.getValue("phone/${key.id}"))
        assertTrue(!key.secret.contentEquals(key.storageKey))
        assertTrue(seen.none { hex(key.secret) in it || hex(key.storageKey) in it })
        // The names are already encrypted
        assertTrue(seen.none { "Anna" in it || "Phone" in it })
        // Still there after a restart, and none of it in the list of phones
        JsonFileStore.flushAll()
        assertTrue(hex(key.secret) !in file.readText())
        val restarted = PhonePairings(JsonFileStore(file), { secrets }, "Desktop", { anna }, { listOf(anna) }, { error("") }, { _, _ -> })
        assertContentEquals(key.secret, restarted.secret(key.id))
    }

    @Test
    fun aFinishedEpisodeGoesOnToTheNext() {
        val url = "https://test/l1"
        val page = show(url, 1 to 1, 1 to 2, 2 to 1)
        val phone = pairedPhone { play(page, 0, 500_000) }
        later()
        watch(url, 1, 2, 1_190_000)
        phone.sync(address)
        // Android has the next one in its list, and the finished one is watched
        assertEquals(page.episodes[2].id, phone.resume(url)?.episodeId)
        assertTrue(phone.store.positions.getValue(page.episodes[1].id).watched)
        phone.sync(address)
        assertEquals(2, history(url)?.episode)
        // Watched to its end on the phone, which takes it off its list
        later()
        phone.play(page, 2, 1_190_000)
        assertNull(phone.resume(url))
        phone.sync(address)
        val last = assertNotNull(history(url))
        assertEquals(listOf(2, 1), listOf(last.season, last.episode))
        assertTrue(last.positionMs >= last.durationMs * 0.95)
        phone.sync(address)
        assertNull(phone.resume(url))
    }

    @Test
    fun moviesNeedNoPage() {
        val url = "https://test/m1"
        AppData.saveProgress(WatchProgress(media(url, TvType.Movie), null, "movie-data-1", null, null, 600_000, 6_000_000))
        val phone = pairedPhone()
        assertEquals(idOf(url), phone.resume(url)?.episodeId)
        assertEquals(600_000, phone.store.positions.getValue(idOf(url)).positionMs)
        later()
        phone.play(movie(url, "movie-data-1"), 0, 900_000, 6_000_000)
        phone.sync(address)
        val watched = assertNotNull(history(url))
        assertNull(watched.episodeName)
        assertEquals(900_000, watched.positionMs)
        assertEquals("movie-data-1", watched.episodeData)
    }

    @Test
    fun nothingWithASecretInItIsSent() {
        val url = "https://user:hunter2@test/n1"
        AppData.setWatchList(media(url), WatchList.Watching)
        // No hash can have this in it by chance, there are some of random addresses from other tests in the library
        watch("https://test/n2?token=opensesame", 1, 1, 100_000)
        val phone = pairedPhone { bookmark("https://test/n3/?password=x", SyncList.Watching) }
        assertNull(phone.list(url))
        assertTrue(phone.library.records().values.none { "hunter2" in it.toString() || "opensesame" in it.toString() })
        assertNull(AppData.watchList("https://test/n3/?password=x"))
    }

    private fun rating(url: String) = AppData.ratings.value[url]

    @Test
    fun thumbsGoBothWaysAndCanBeTakenBack() {
        val here = "https://test/q1"
        val there = "https://test/q2"
        AppData.setThumb(media(here), Thumb.Love)
        val phone = pairedPhone { rate(there, SyncThumb.Down) }
        assertEquals(SyncThumb.Love, phone.thumb(here))
        assertEquals(Thumb.Down, rating(there)?.opinion)
        val writes = phone.store.writes
        phone.sync(address)
        assertEquals(writes, phone.store.writes)
        later()
        AppData.setThumb(media(here), null)
        phone.rate(there, null)
        later()
        phone.sync(address)
        assertNull(phone.thumb(here))
        assertNull(rating(there))
        later()
        // And given again
        phone.rate(here, SyncThumb.Up)
        AppData.setThumb(media(there), Thumb.Up)
        phone.sync(address)
        assertEquals(Thumb.Up, rating(here)?.opinion)
        assertEquals(SyncThumb.Up, phone.thumb(there))
        // Not a favourite, a bookmark or a place in the history
        assertNull(AppData.watchList(there))
        assertNull(history(there))
        assertNull(phone.list(here))
    }

    @Test
    fun aThumbLeavesTheStarsAlone() {
        val url = "https://test/r1"
        AppData.rate(media(url), 3.5f)
        val phone = pairedPhone()
        assertNull(phone.thumb(url), "Stars alone are no thumb")
        phone.rate(url, SyncThumb.Love)
        later()
        // Newer than the thumb, and no reason to lose it
        AppData.rate(media(url), 4f)
        phone.sync(address)
        assertEquals(4f to Thumb.Love, rating(url)?.let { it.stars to it.opinion })
        later()
        phone.rate(url, null)
        phone.sync(address)
        assertEquals(4f to null, rating(url)?.let { it.stars to it.opinion })
        assertNull(phone.thumb(url))
        later()
        // Stars that are changed or removed do not bring back or take the thumb
        phone.rate(url, SyncThumb.Down)
        phone.sync(address)
        later()
        AppData.rate(media(url), null)
        phone.sync(address)
        assertEquals(null to Thumb.Down, rating(url)?.let { it.stars to it.opinion })
        assertEquals(SyncThumb.Down, phone.thumb(url))
    }

    @Test
    fun theLastThumbWins() {
        val one = "https://test/s1"
        val two = "https://test/s2"
        val phone = pairedPhone {
            rate(one, SyncThumb.Up)
            rate(two, SyncThumb.Up)
        }
        later()
        phone.rate(one, SyncThumb.Down)
        AppData.setThumb(media(two), Thumb.Down)
        later()
        AppData.setThumb(media(one), Thumb.Love)
        phone.rate(two, null)
        later()
        // Only the stars are newer than what the phone did
        AppData.rate(media(two), 2f)
        phone.sync(address)
        assertEquals(SyncThumb.Love, phone.thumb(one))
        assertEquals(Thumb.Love, rating(one)?.opinion)
        assertNull(phone.thumb(two))
        assertEquals(2f to null, rating(two)?.let { it.stars to it.opinion })
    }

    @Test
    fun strangersAreCutOff() {
        val quick = PhoneSyncServer(pairings, InetAddress.getLoopbackAddress(), 0, strangerMs = 200)
        try {
            Socket(InetAddress.getLoopbackAddress(), quick.port).use { socket ->
                socket.soTimeout = 5_000
                assertEquals(-1, socket.getInputStream().read())
            }
            // A message that says it is huge
            Socket(InetAddress.getLoopbackAddress(), quick.port).use { socket ->
                socket.soTimeout = 5_000
                DataOutputStream(socket.getOutputStream()).writeInt(Int.MAX_VALUE)
                assertTrue(runCatching { socket.getInputStream().read() }.getOrDefault(-1) == -1)
            }
        } finally {
            quick.close()
        }
        assertEquals(SyncFailure.Unreachable, failure { pairedPhone().sync(SyncAddress("127.0.0.1", quick.port)) })
    }
}

private fun <R> PhoneSyncServer.use(block: (PhoneSyncServer) -> R): R = try {
    block(this)
} finally {
    close()
}
