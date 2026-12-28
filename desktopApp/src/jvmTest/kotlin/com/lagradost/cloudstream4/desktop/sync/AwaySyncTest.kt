package com.lagradost.cloudstream4.desktop.sync

import com.lagradost.cloudstream4.desktop.TestHome
import com.lagradost.cloudstream4.desktop.data.AppStore
import com.lagradost.cloudstream4.desktop.data.JsonFileStore
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.data.Profile
import com.lagradost.cloudstream4.desktop.data.ProfileData
import com.lagradost.cloudstream4.desktop.data.TraktAccount
import com.lagradost.cloudstream4.desktop.data.WatchList
import com.lagradost.cloudstream4.desktop.data.WatchProgress
import com.lagradost.cloudstream4.desktop.sync.FakePhoneStore.Companion.dataOf
import com.lagradost.cloudstream4.desktop.sync.FakePhoneStore.Companion.show
import com.lagradost.cloudstream4.sync.StorageException
import com.lagradost.cloudstream4.sync.StorageFailure
import com.lagradost.cloudstream4.sync.StorageKey
import com.lagradost.cloudstream4.sync.StorageRoot
import com.lagradost.cloudstream4.sync.SyncAddress
import com.lagradost.cloudstream4.sync.SyncList
import com.lagradost.cloudstream4.sync.SyncThumb
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Whole computers and phones, all of them but their screens, with a storage in between */
class AwaySyncTest {
    private val storage = FakeDav()
    private val opened = ArrayList<AutoCloseable>()

    private inner class Computer(val name: String, private val dir: File = Files.createTempDirectory("away").toFile(), val secrets: MemorySecrets = MemorySecrets()) : AutoCloseable {
        val store = AppStore(dir, { secrets }, true, pinRounds = 10)
        lateinit var away: AwaySync
        /** Of the clock */
        var ahead = 0L
        val pairings = PhonePairings(
            JsonFileStore(File(dir, "phones.json")), { secrets }, name, { store.profiles.active.value }, { store.profiles.list.value },
            { id -> store.data(id)?.syncSnapshot("", name) }, { changes, id -> store.data(id)?.mergeSync(changes) },
            object : PhonePairings.PhonesAway {
                override fun grant(phone: PairedPhone) = away.grant(phone)
                override fun removed(phone: PairedPhone, storageKey: ByteArray?) = away.removed(phone, storageKey)
            },
        )
        private val server = PhoneSyncServer(pairings, InetAddress.getLoopbackAddress(), 0)
        val address = SyncAddress("127.0.0.1", server.port)
        val saved = File(dir, "away.json")
        val library: ProfileData get() = library(Profile.MAIN)

        init {
            away = AwaySync(store, JsonFileStore(saved), { secrets }, name, { pairings }, now = { System.currentTimeMillis() + ahead }, phonesUseHttp = true)
            opened += this
        }

        fun library(id: String) = assertNotNull(store.data(id))
        fun list(url: String) = library.watchList(url)
        fun set(url: String, list: WatchList) = library.setWatchList(media(url), list)
        fun turnOn(code: String? = null) = away.turnOn(where(), storage.password, code)

        /** Another start of the app, with what is on the disk */
        fun restart(): Computer {
            JsonFileStore.flushAll()
            server.close()
            return Computer(name, dir, secrets)
        }

        /** What a backup or moving to a new computer does */
        fun copy(): Computer {
            JsonFileStore.flushAll()
            val copy = Files.createTempDirectory("away-copy").toFile()
            dir.copyRecursively(copy, overwrite = true)
            return Computer("Copy", copy, MemorySecrets().also { it.values.putAll(secrets.values) })
        }

        fun pair(phone: FakePhone, profile: String = Profile.MAIN) = phone.also {
            store.profiles.switchTo(profile)
            pairings.startPairing()
            it.pair(address, pairings.pairing.value!!.first.code)
        }

        override fun close() {
            server.close()
            dir.deleteRecursively()
        }
    }

    @Before
    fun start() = TestHome.use()

    @After
    fun stop() {
        opened.forEach { it.close() }
        storage.close()
    }

    private fun where() = AwayStorage(StorageKind.Other, storage.address, storage.user, allowHttp = true)
    private fun media(url: String) = MediaEntry("Title", url, "Test", null)
    private fun failure(block: () -> Unit) = assertFailsWith<StorageException> { block() }.failure
    private fun later() = Thread.sleep(5)

    /** Two that share a library */
    private fun two(): Pair<Computer, Computer> {
        val one = Computer("One")
        one.turnOn()
        one.away.sync()
        val two = Computer("Two")
        two.turnOn(one.away.code())
        two.away.sync()
        return one to two
    }

    @Test
    fun twoComputers() {
        val one = Computer("One")
        one.set("https://test/1", WatchList.Watching)
        one.library.saveProgress(WatchProgress(media("https://test/1"), "E1", "data", 1, 1, 300_000, 1_200_000))
        one.turnOn()
        one.away.sync()
        val two = Computer("Two")
        two.set("https://test/2", WatchList.OnHold)
        // Knows there is a library, and does not start another by accident
        assertEquals(StorageFailure.Taken, failure { two.turnOn() })
        assertEquals(StorageFailure.NoLibrary, failure { two.turnOn(StorageRoot.create().code) })
        assertEquals(StorageFailure.NoLibrary, failure { two.turnOn("nonsense") })
        assertTrue(!two.away.isOn && two.secrets.values.isEmpty())
        two.turnOn(one.away.code())
        two.away.sync()
        assertEquals(WatchList.Watching, two.list("https://test/1"))
        assertEquals(300_000, two.library.positions.value.getValue("data").positionMs)
        assertEquals(listOf("One"), two.away.status.value.computers.map { it.name })
        one.away.sync()
        assertEquals(WatchList.OnHold, one.list("https://test/2"))

        // The latest change wins, removals carry over
        later()
        one.set("https://test/2", WatchList.Completed)
        two.library.toggleBookmark(media("https://test/1"))
        later()
        two.set("https://test/2", WatchList.Dropped)
        one.away.sync()
        two.away.sync()
        one.away.sync()
        for (computer in listOf(one, two)) {
            assertEquals(WatchList.Dropped, computer.list("https://test/2"))
            assertNull(computer.list("https://test/1"))
        }
    }

    @Test
    fun onlyChangesAreSent() {
        val (one, two) = two()
        one.away.sync()
        two.away.sync()
        storage.requests.clear()
        repeat(3) {
            one.away.sync()
            two.away.sync()
        }
        assertEquals(setOf("PROPFIND"), storage.requests.map { it.method }.toSet())
        assertTrue(!one.away.hasChanges())
        one.set("https://test/x", WatchList.Watching)
        assertTrue(one.away.hasChanges())
        storage.requests.clear()
        one.away.sync()
        two.away.sync()
        assertTrue(!one.away.hasChanges() && !two.away.hasChanges())
        // Two takes it in and says so, and then it is quiet again
        assertEquals(listOf("PUT", "GET", "PUT"), storage.requests.filter { it.authorization != null && it.method != "PROPFIND" }.map { it.method })
        one.away.sync()
        two.away.sync()
        storage.requests.clear()
        one.away.sync()
        two.away.sync()
        assertEquals(setOf("PROPFIND"), storage.requests.map { it.method }.toSet())
    }

    @Test
    fun threeDevicesAndAPhoneThatIsNeverHome() {
        val (one, two) = two()
        val phone = one.pair(FakePhone())
        one.away.sync()
        // From the phone to a computer that never met it
        phone.bookmark("https://test/p", SyncList.OnHold)
        phone.play(show("https://test/q", 1 to 1, 1 to 2), 1, 600_000)
        phone.rate("https://test/q", SyncThumb.Love)
        phone.syncAway()
        two.away.sync()
        assertEquals(WatchList.OnHold, two.list("https://test/p"))
        val watched = two.library.history.value.single { it.media.url == "https://test/q" }
        assertEquals(dataOf("https://test/q", 1, 2) to 600_000L, watched.episodeData to watched.positionMs)
        // And back
        later()
        two.set("https://test/p", WatchList.Completed)
        two.library.removeHistory("https://test/q")
        two.away.sync()
        phone.syncAway()
        assertEquals(SyncList.Completed, phone.list("https://test/p"))
        assertNull(phone.resume("https://test/q"))
        // A phone of the other computer, in the same profile
        val other = two.pair(FakePhone())
        two.away.sync()
        other.bookmark("https://test/r", SyncList.Watching)
        other.syncAway()
        phone.syncAway()
        assertEquals(SyncList.Watching, phone.list("https://test/r"))
        val writes = phone.store.writes
        repeat(2) { phone.syncAway() }
        assertEquals(writes, phone.store.writes)
    }

    @Test
    fun wrongClocks() {
        for (hour in listOf(3_600_000L, -3_600_000L)) {
            val one = Computer("One")
            one.away.turnOn(where(), storage.password, null, another = true)
            val phone = one.pair(FakePhone(hour))
            one.away.sync()
            val url = "https://test/clock$hour"
            phone.bookmark(url, SyncList.Watching)
            phone.syncAway()
            one.away.sync()
            assertEquals(WatchList.Watching, one.list(url))
            // Longer than a clock that says whole seconds is off
            Thread.sleep(1_500)
            one.set(url, WatchList.Completed)
            one.away.sync()
            phone.syncAway()
            assertEquals(SyncList.Completed, phone.list(url), "$hour")
        }
        // Nobody's clock is off by a week
        val one = opened.filterIsInstance<Computer>().last()
        one.ahead = 7 * 24 * 3_600_000L
        assertEquals(StorageFailure.Clock, failure { one.away.sync() })
    }

    @Test
    fun aCutAtEveryStep() {
        val (one, two) = two()
        val phone = one.pair(FakePhone())
        one.away.sync()
        phone.syncAway()
        var round = 0
        for (trouble in listOf(FakeDav.Trouble.CutBefore, FakeDav.Trouble.CutAfter, FakeDav.Trouble.HalfWritten, FakeDav.Trouble.Answer(500), FakeDav.Trouble.Answer(412), FakeDav.Trouble.Answer(423))) {
            for (step in 0..7) {
                round++
                val urls = List(3) { "https://test/cut$round/$it" }
                one.set(urls[0], WatchList.Watching)
                two.set(urls[1], WatchList.Watching)
                phone.bookmark(urls[2], SyncList.Watching)
                for (sync in listOf<() -> Unit>({ one.away.sync() }, { phone.syncAway() }, { two.away.sync() })) {
                    var count = 0
                    storage.trouble = { method, _ -> trouble.takeIf { count++ == step && (it != FakeDav.Trouble.HalfWritten || method == "PUT") } }
                    try {
                        sync()
                    } catch (e: StorageException) {
                        assertTrue(e.failure in listOf(StorageFailure.Unreachable, StorageFailure.Broken, StorageFailure.Busy, StorageFailure.Changed, StorageFailure.Refused), "$e")
                    }
                }
                storage.trouble = { _, _ -> null }
                // Nothing is lost, and all of it arrives as soon as it works
                one.away.sync()
                phone.syncAway()
                two.away.sync()
                one.away.sync()
                phone.syncAway()
                urls.forEach { url ->
                    assertEquals(WatchList.Watching, one.list(url), "$trouble $step")
                    assertEquals(WatchList.Watching, two.list(url), "$trouble $step")
                    assertEquals(SyncList.Watching, phone.list(url), "$trouble $step")
                }
            }
        }
        assertEquals(0, one.away.status.value.damaged)
    }

    @Test
    fun wrongPasswordAndFullStorage() {
        val one = Computer("One")
        assertEquals(StorageFailure.Password, failure { one.away.turnOn(where(), "wrong", null) })
        storage.quota = 1_000
        assertEquals(StorageFailure.Full, failure { one.turnOn() })
        storage.quota = Long.MAX_VALUE
        one.turnOn()
        val phone = one.pair(FakePhone())
        one.away.sync()

        // What is there can still be read
        phone.bookmark("https://test/full", SyncList.Watching)
        phone.syncAway()
        one.set("https://test/full2", WatchList.Watching)
        storage.quota = 1
        assertEquals(StorageFailure.Full, failure { one.away.sync() })
        assertEquals(StorageFailure.Full, one.away.status.value.failure)
        assertEquals(WatchList.Watching, one.list("https://test/full"))
        storage.quota = Long.MAX_VALUE
        one.away.sync()
        assertNull(one.away.status.value.failure)
        phone.syncAway()
        assertEquals(SyncList.Watching, phone.list("https://test/full2"))

        // The phone is told of a new one while the old one still works
        assertEquals(StorageFailure.Password, failure { one.away.changePassword("new") })
        storage.otherPassword = "new"
        one.away.changePassword("new")
        one.away.sync()
        phone.syncAway()
        assertEquals("new", phone.grant?.password)
        storage.password = "gone"
        phone.syncAway()
        // Without that it keeps what it has until it is home again
        storage.otherPassword = null
        assertEquals(StorageFailure.Password, failure { phone.syncAway() })
        assertNotNull(phone.grant)
        assertEquals(StorageFailure.Password, failure { one.away.sync() })
        one.away.changePassword("gone")
        phone.sync(one.address)
        phone.syncAway()
    }

    @Test
    fun tamperedSwappedAndOldFiles() {
        val (one, two) = two()
        one.set("https://test/old", WatchList.Watching)
        one.away.sync()
        two.away.sync()
        val before = storage.synced()
        later()
        one.set("https://test/old", WatchList.Completed)
        one.away.sync()
        two.away.sync()
        assertEquals(WatchList.Completed, two.list("https://test/old"))
        val now = storage.synced()
        val own = now.keys.single { name -> !now.getValue(name).contentEquals(before[name] ?: ByteArray(0)) && StorageRoot.read(one.away.code())!!.computers.name(one.store.deviceId) == name }
        val other = now.keys.single { it != own }

        fun attack(change: () -> Unit) {
            val library = two.store.syncFile("").contentHash()
            change()
            two.away.sync()
            assertEquals(library, two.store.syncFile("").contentHash())
            // Its owner mends it
            one.away.sync()
            assertTrue(StorageRoot.read(one.away.code())!!.computers.open(own, storage.synced().getValue(own)) != null)
            two.away.sync()
            assertEquals(WatchList.Completed, one.list("https://test/old"))
            assertEquals(0, two.away.status.value.damaged)
        }
        attack { storage.put(storage.path(own), now.getValue(own).copyOf().also { it[100] = (it[100] + 1).toByte() }) }
        attack { storage.put(storage.path(own), ByteArray(0)) }
        attack { storage.put(storage.path(own), now.getValue(other)) }
        attack { storage.put(storage.path(own), before.getValue(own)) }
        attack { storage.files.remove(storage.path(own)) }
        // A new number, so the old one is still too old after a restart
        val restarted = two.restart()
        val library = restarted.store.syncFile("").contentHash()
        storage.put(storage.path(own), before.getValue(own))
        restarted.away.sync()
        assertEquals(library, restarted.store.syncFile("").contentHash())
        // What is not from here is left alone
        storage.put(storage.path("notes.txt"), byteArrayOf(1))
        restarted.away.sync()
        assertTrue(storage.path("notes.txt") in storage.files)
        // All of it gone
        storage.files.clear()
        storage.folders.remove("/dav/me/sync-data")
        one.away.sync()
        restarted.away.sync()
        assertEquals(2, storage.synced().size)
    }

    @Test
    fun aRemovedDeviceIsLockedOut() {
        val (one, two) = two()
        val removed = one.pair(FakePhone())
        val stays = one.pair(FakePhone())
        val elsewhere = two.pair(FakePhone())
        listOf(one, two, one).forEach { it.away.sync() }
        listOf(removed, stays, elsewhere).forEach { it.syncAway() }
        val key = assertNotNull(removed.grant).key
        val knownNames = storage.synced().keys

        one.pairings.forget(removed.key!!.id)
        one.away.sync()
        one.set("https://test/secret", WatchList.Watching)
        two.away.sync()
        one.away.sync()
        // Nothing in the storage can be read with what it had
        fun readable() = storage.synced().filter { (name, bytes) -> StorageKey(key.chunked(2).map { it.toInt(16).toByte() }.toByteArray()).open(name, bytes) != null }
        assertTrue(readable().isEmpty())
        assertTrue(storage.synced().keys != knownNames)
        assertTrue(one.secrets.values.keys.none { it.startsWith("away/box") || removed.key!!.id in it })
        // The others find the new key in their boxes, wherever they are
        for (phone in listOf(stays, elsewhere)) {
            phone.syncAway()
            assertEquals(SyncList.Watching, phone.list("https://test/secret"))
            assertNotEquals(key, phone.grant?.key)
        }
        // It learns that it was removed and forgets the password
        assertEquals(StorageFailure.Removed, failure { removed.syncAway() })
        assertNull(removed.grant)
        assertNull(removed.list("https://test/secret"))

        // One that is kept from that goes on writing under the old names, which are removed
        removed.grant = stays.grant!!.copy(key = key)
        removed.memory = com.lagradost.cloudstream4.sync.StorageMemory()
        removed.bookmark("https://test/unwanted", SyncList.Watching)
        removed.syncAway()
        assertEquals(1, readable().size)
        one.away.sync()
        two.away.sync()
        assertTrue(readable().isEmpty())
        assertNull(one.list("https://test/unwanted"))
        assertNull(two.list("https://test/unwanted"))
    }

    @Test
    fun removedWhileTheStorageCannotBeReached() {
        val one = Computer("One")
        one.turnOn()
        val phone = one.pair(FakePhone())
        one.away.sync()
        storage.trouble = { _, _ -> FakeDav.Trouble.CutBefore }
        one.pairings.forget(phone.key!!.id)
        assertEquals(StorageFailure.Unreachable, failure { one.away.sync() })
        storage.trouble = { _, _ -> null }
        val restarted = one.restart()
        restarted.away.sync()
        assertEquals(StorageFailure.Removed, failure { phone.syncAway() })
    }

    @Test
    fun aLimitedProfileOnlyGetsItsOwn() {
        val one = Computer("One")
        val child = one.store.profiles.create(Profile("", "Child", maxAge = 7))
        runBlocking { one.store.profiles.setPin(Profile.MAIN, PIN) }
        one.library.traktAccount = TraktAccount("SECRET-TOKEN", "SECRET-REFRESH", Long.MAX_VALUE, "someone")
        one.set("https://test/adult", WatchList.Watching)
        one.library(child.id).setWatchList(media("https://test/child"), WatchList.Watching)
        one.turnOn()
        val phone = one.pair(FakePhone(), child.id)
        val parent = one.pair(FakePhone())
        one.away.sync()
        phone.syncAway()
        parent.syncAway()
        one.away.sync()

        // Everything the child's phone could open with all it has
        val grant = assertNotNull(phone.grant)
        val keys = listOf(StorageKey(grant.key.chunked(2).map { it.toInt(16).toByte() }.toByteArray()), com.lagradost.cloudstream4.sync.StorageBox(phone.key!!.storageKey).key)
        val readable = storage.synced().flatMap { (name, bytes) -> keys.mapNotNull { it.open(name, bytes) } }.map { it.body.toString(Charsets.UTF_8) }
        assertEquals(3, readable.size)
        assertTrue(readable.any { "https://test/child" in it } && readable.none { "https://test/adult" in it })
        assertNull(phone.list("https://test/adult"))
        // What the computers read has no PINs or accounts in it either, and the storage sees nothing at all
        val root = StorageRoot.read(one.away.code())!!
        val full = storage.synced().mapNotNull { (name, bytes) -> root.computers.open(name, bytes) }.single().body.toString(Charsets.UTF_8)
        val pin = assertNotNull(one.store.profiles.list.value.first { it.id == Profile.MAIN }.pin)
        listOf("SECRET", "someone", PIN, pin, storage.password).forEach { assertTrue(it !in full, it) }
        storage.synced().forEach { (name, bytes) ->
            val text = bytes.toString(Charsets.ISO_8859_1)
            assertTrue("test/" !in text && "Child" !in text && "One" !in text && StorageKey.isName(name))
        }
    }

    @Test
    fun aDeletedProfileIsGoneEverywhere() {
        val (one, two) = two()
        val child = one.store.profiles.create(Profile("", "Child"))
        one.library(child.id).setWatchList(media("https://test/child"), WatchList.Watching)
        one.store.profiles.switchTo(Profile.MAIN)
        val phone = one.pair(FakePhone(), child.id)
        one.store.profiles.switchTo(Profile.MAIN)
        one.away.sync()
        two.away.sync()
        phone.syncAway()
        one.away.sync()
        assertEquals(WatchList.Watching, two.library(child.id).watchList("https://test/child"))
        val key = StorageKey(phone.grant!!.key.chunked(2).map { it.toInt(16).toByte() }.toByteArray())
        assertTrue(storage.synced().keys.count(key::owns) >= 2)

        one.store.profiles.delete(child.id)
        one.away.sync()
        two.away.sync()
        one.away.sync()
        assertNull(two.store.data(child.id))
        assertTrue(storage.synced().keys.none(key::owns))
        assertTrue(one.pairings.phones.value.isEmpty())
        assertEquals(StorageFailure.Removed, failure { phone.syncAway() })
        // The phone keeps its own library
        assertEquals(SyncList.Watching, phone.list("https://test/child"))
    }

    @Test
    fun aNewCodeLocksOutTheOtherComputers() {
        val (one, two) = two()
        val phone = one.pair(FakePhone())
        one.away.sync()
        phone.syncAway()
        val old = one.away.code()
        val before = storage.synced().keys
        one.away.renewCode()
        val restarted = one.restart()
        restarted.away.sync()
        val oldRoot = StorageRoot.read(old)!!
        assertEquals(setOf(oldRoot.moved), storage.synced().keys.filter { it in before || oldRoot.computers.owns(it) }.toSet() - com.lagradost.cloudstream4.sync.StorageBox(phone.key!!.storageKey).name)
        assertEquals(StorageFailure.Moved, failure { two.away.sync() })
        restarted.set("https://test/new", WatchList.Watching)
        restarted.away.sync()
        phone.syncAway()
        assertEquals(SyncList.Watching, phone.list("https://test/new"))
        assertEquals(StorageFailure.Moved, failure { two.away.enterCode(old) })
        two.away.enterCode(restarted.away.code())
        two.away.sync()
        assertEquals(WatchList.Watching, two.list("https://test/new"))
        assertEquals(StorageFailure.Moved, failure { Computer("Three").turnOn(old) })
    }

    @Test
    fun aCopiedComputerOverwritesNothing() {
        val one = Computer("One")
        one.turnOn()
        one.away.sync()
        // The same id, so both write the same file
        val copy = one.copy()
        one.set("https://test/here", WatchList.Watching)
        copy.set("https://test/there", WatchList.Watching)
        one.away.sync()
        copy.away.sync()
        one.away.sync()
        for (computer in listOf(one, copy)) for (url in listOf("https://test/here", "https://test/there")) assertEquals(WatchList.Watching, computer.list(url), url)
        // At the same moment
        one.set("https://test/here2", WatchList.Watching)
        copy.set("https://test/there2", WatchList.Watching)
        var once = true
        storage.trouble = { method, _ -> if (method == "PUT" && once) { once = false; copy.away.sync() }; null }
        one.away.sync()
        copy.away.sync()
        for (computer in listOf(one, copy)) for (url in listOf("https://test/here2", "https://test/there2")) assertEquals(WatchList.Watching, computer.list(url), url)
    }

    @Test
    fun storagesWithoutProperTags() {
        for (kind in listOf("weak", "none")) {
            storage.etags = kind
            storage.conditions = false
            val one = Computer("One")
            one.away.turnOn(where(), storage.password, null, another = true)
            val phone = one.pair(FakePhone())
            repeat(3) {
                one.set("https://test/$kind$it", WatchList.Watching)
                phone.bookmark("https://test/phone$kind$it", SyncList.Watching)
                one.away.sync()
                phone.syncAway()
                one.away.sync()
                assertEquals(SyncList.Watching, phone.list("https://test/$kind$it"))
                assertEquals(WatchList.Watching, one.list("https://test/phone$kind$it"))
            }
            repeat(2) { one.away.sync() }
            storage.requests.clear()
            one.away.sync()
            assertTrue(storage.requests.none { it.method == "PUT" }, kind)
        }
    }

    @Test
    fun turningItOffLeavesNothing() {
        val (one, two) = two()
        val phone = one.pair(FakePhone())
        one.away.sync()
        phone.syncAway()
        assertTrue(one.away.turnOff())
        assertTrue(one.secrets.values.keys.none { it.startsWith("away/") })
        JsonFileStore.flushAll()
        assertTrue(storage.password !in one.saved.readText())
        assertEquals(StorageFailure.Removed, failure { phone.syncAway() })
        val name = StorageRoot.read(two.away.code())!!.computers.name(one.store.deviceId)
        assertTrue(name !in storage.synced())
        // At home the phone hears of it too, and gets it again when it is turned on
        one.turnOn(two.away.code())
        phone.sync(one.address)
        assertNotNull(phone.grant)
        one.away.turnOff()
        phone.sync(one.address)
        assertNull(phone.grant)
        // The last one takes all with it
        two.away.sync()
        assertTrue(two.away.turnOff())
        assertTrue(storage.synced().size <= 1, "Only the note for a phone that is gone")
        // Without a network it is off all the same
        val three = Computer("Three")
        three.away.turnOn(where(), storage.password, null, another = true)
        storage.trouble = { _, _ -> FakeDav.Trouble.CutBefore }
        assertTrue(!three.away.turnOff() && !three.away.isOn)
    }

    @Test
    fun passwordsStayInTheSecretStore() {
        val one = Computer("One")
        one.turnOn()
        val phone = one.pair(FakePhone())
        one.away.sync()
        JsonFileStore.flushAll()
        val backup = Files.createTempFile("backup", ".json").toFile()
        one.store.exportBackup(backup)
        val code = one.away.code()
        val files = one.saved.parentFile.walkTopDown().filter { it.isFile } + backup
        files.forEach { file ->
            val text = file.readText()
            listOf(storage.password, code, phone.grant!!.key).forEach { assertTrue(it !in text, file.name) }
        }
        assertTrue(storage.user !in backup.readText())
        backup.delete()
        // Locked for a moment, which is no reason for the phone to lose what it has
        val restarted = one.restart()
        val kept = one.secrets.values.remove("away/password")!!
        phone.sync(restarted.address)
        assertNotNull(phone.grant)
        one.secrets.values["away/password"] = kept
        phone.sync(restarted.address)
        assertEquals(storage.password, phone.grant?.password)
    }

    @Test
    fun aLargeLibraryIsQuick() {
        val (one, two) = two()
        val phone = one.pair(FakePhone())
        val url = "https://test/large"
        val changes = one.library.syncSnapshot("", "").copy(
            positions = (1..5_000).associate { "https://test/large/$it/" + "x".repeat(200) to com.lagradost.cloudstream4.desktop.data.Position(1_000L * it, 6_000_000, null, 1_000L + it, url) },
            bookmarks = (1..1_000).map { media("$url/$it") },
        )
        one.library.mergeSync(changes)
        val started = System.nanoTime()
        one.away.sync()
        two.away.sync()
        phone.syncAway()
        val took = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        println("AwaySync: 5000 positions and 1000 bookmarks through three devices in $took ms, files of ${storage.synced().values.map { it.size }.sorted()} bytes")
        assertEquals(5_000, two.library.positions.value.size)
        assertEquals(1_000, phone.store.bookmarks.size)
    }

    private companion object {
        /** Long, so no hash or time of day has it in it by chance */
        const val PIN = "99887766"
    }
}
