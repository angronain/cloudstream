package com.lagradost.cloudstream4.desktop.sync

import com.lagradost.cloudstream4.desktop.TestHome
import com.lagradost.cloudstream4.desktop.data.AppStore
import com.lagradost.cloudstream4.desktop.data.JsonFileStore
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.data.Profile
import com.lagradost.cloudstream4.desktop.data.ProfileRules
import com.lagradost.cloudstream4.desktop.data.WatchList
import com.lagradost.cloudstream4.sync.KnownPins
import com.lagradost.cloudstream4.sync.PairingKey
import com.lagradost.cloudstream4.sync.PinAnswer
import com.lagradost.cloudstream4.sync.PinCheck
import com.lagradost.cloudstream4.sync.ProfileAccess
import com.lagradost.cloudstream4.sync.StorageException
import com.lagradost.cloudstream4.sync.StorageFailure
import com.lagradost.cloudstream4.sync.SyncAddress
import com.lagradost.cloudstream4.sync.SyncException
import com.lagradost.cloudstream4.sync.SyncFailure
import com.lagradost.cloudstream4.sync.SyncList
import com.lagradost.cloudstream4.sync.SyncPin
import com.lagradost.cloudstream4.sync.SyncProfile
import com.lagradost.cloudstream4.sync.further
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A TV that several people use, and what it may have of the computer's profiles */
class SharedDeviceTest {
    private lateinit var dir: File
    private lateinit var store: AppStore
    private lateinit var pairings: PhonePairings
    private lateinit var server: PhoneSyncServer
    private lateinit var away: AwaySync
    private lateinit var child: Profile
    private lateinit var other: Profile
    private val secrets = MemorySecrets()
    private val storage = FakeDav()
    private val address get() = SyncAddress("127.0.0.1", server.port)

    @Before
    fun start() {
        TestHome.use()
        dir = Files.createTempDirectory("shared-device").toFile()
        store = AppStore(dir, { secrets }, true, pinRounds = 10)
        child = store.profiles.create(Profile("", "Child", avatar = 3, maxAge = 7))
        other = store.profiles.create(Profile("", "Other"))
        store.profiles.edit(Profile.MAIN) { it.copy(name = "Parent") }
        runBlocking {
            store.profiles.setPin(Profile.MAIN, "4711")
            store.profiles.setPin(other.id, "1234")
        }
        listOf(Profile.MAIN to PARENT, child.id to CHILD, other.id to OTHER).forEach { (id, url) -> library(id).setWatchList(media(url), WatchList.Watching) }
        pairings = PhonePairings(
            JsonFileStore(File(dir, "phones.json")), { secrets }, "Desktop", { store.profiles.active.value }, { store.profiles.list.value },
            { id -> store.data(id)?.syncSnapshot("", "Desktop") }, { changes, id -> store.data(id)?.mergeSync(changes) },
            object : PhonePairings.PhonesAway {
                override fun grant(phone: PairedPhone) = away.grant(phone)
                override fun removed(phone: PairedPhone, storageKey: ByteArray?) = away.removed(phone, storageKey)
            }, "computer", store.profiles::checkPin,
        )
        away = AwaySync(store, JsonFileStore(File(dir, "away.json")), { secrets }, "Desktop", { pairings }, phonesUseHttp = true)
        server = PhoneSyncServer(pairings, InetAddress.getLoopbackAddress(), 0)
    }

    @After
    fun stop() {
        server.close()
        storage.close()
        dir.deleteRecursively()
    }

    private fun library(id: String) = assertNotNull(store.data(id))
    private fun media(url: String) = MediaEntry("Title", url, "Test", null)
    private fun failure(block: () -> Unit) = assertFailsWith<SyncException> { block() }.failure
    private fun turnOnAway() = away.turnOn(AwayStorage(StorageKind.Other, storage.address, storage.user, allowHttp = true), storage.password, null)

    private fun pairedWith(profile: String, also: List<String> = emptyList()) = FakePhone().apply {
        this@SharedDeviceTest.store.profiles.switchTo(profile)
        pairings.startPairing()
        also.forEach { pairings.allowNext(it, true) }
        pair(this@SharedDeviceTest.address, pairings.pairing.value!!.first.code)
    }

    private fun first() = pairings.phones.value.first { it.device == null }

    @Test
    fun eachAccountGetsItsOwnProfile() {
        val parent = pairedWith(Profile.MAIN, listOf(child.id))
        assertEquals("Parent", parent.person?.name)
        val offer = parent.others.single()
        assertEquals(listOf("Child", 3, 7), offer.profile.let { listOf(it.name, it.avatar, it.maxAge) })
        val kid = parent.takeOver(offer, address)
        assertEquals("Child", kid.person?.name)
        assertEquals(setOf(Profile.MAIN, other.id), kid.person?.guardians?.map { it.profile }?.toSet())
        // Neither has anything of the other
        assertEquals(SyncList.Watching, kid.list(CHILD))
        assertNull(kid.list(PARENT))
        assertNull(parent.list(CHILD))
        kid.bookmark(PHONE, SyncList.OnHold)
        kid.sync(address)
        parent.sync(address)
        assertEquals(WatchList.OnHold, library(child.id).watchList(PHONE))
        assertNull(library(Profile.MAIN).watchList(PHONE))
        assertNull(parent.list(PHONE))
        // The one it got leads to no other
        assertEquals(emptyList(), kid.others)
    }

    @Test
    fun onlyWhatTheComputerAllowed() {
        val tv = pairedWith(Profile.MAIN)
        assertEquals(emptyList(), tv.others)
        // A device can make up ids, but the computer knows only those it gave out
        val guess = FakePhone().apply { key = tv.key!!.further("0".repeat(32)) }
        assertEquals(SyncFailure.NotPaired, failure { guess.sync(address) })
        pairings.allow(first().id, child.id)
        pairings.allow(first().id, child.id)
        tv.sync(address)
        val offer = tv.others.single()
        // The id alone, which anybody on the network can see, is not enough
        val stranger = FakePhone().apply { key = PairingKey(offer.id, ByteArray(32), ByteArray(32)) }
        assertFails { stranger.sync(address) }
        val kid = tv.takeOver(offer, address)
        assertNotEquals(tv.key!!.storageKey.toList(), kid.key!!.storageKey.toList())
    }

    @Test
    fun aDeviceOfALimitedProfileCannotHaveAnother() {
        val tablet = pairedWith(child.id, listOf(Profile.MAIN, other.id))
        assertEquals(emptyList(), tablet.others)
        assertEquals(1, pairings.phones.value.size)
        assertFails { pairings.allow(first().id, Profile.MAIN) }
        store.profiles.switchTo(Profile.MAIN)
        assertFails { pairings.allow(first().id, other.id) }
        // Nor can someone in a limited profile hand out others
        val tv = pairedWith(Profile.MAIN)
        store.profiles.switchTo(child.id)
        assertFails { pairings.allow(pairings.phones.value.first { it.profileId == Profile.MAIN }.id, other.id) }
        store.profiles.switchTo(Profile.MAIN)
        // One that is limited later: what was not taken yet is withdrawn, also if the device remembers it
        pairings.allow(pairings.phones.value.first { it.profileId == Profile.MAIN }.id, other.id)
        tv.sync(address)
        val offer = tv.others.single()
        store.profiles.edit(Profile.MAIN) { it.copy(maxAge = 12) }
        tv.sync(address)
        assertEquals(emptyList(), tv.others)
        assertEquals(SyncFailure.NotPaired, failure { tv.takeOver(offer, address) })
    }

    @Test
    fun removingAndDeleting() {
        val tv = pairedWith(Profile.MAIN, listOf(child.id, other.id))
        val kid = tv.takeOver(tv.others.first { it.profile.name == "Child" }, address)
        val second = tv.takeOver(tv.others.first { it.profile.name == "Other" }, address)
        store.profiles.delete(child.id)
        pairings.forgetDeletedProfiles()
        assertEquals(SyncFailure.NotPaired, failure { kid.sync(address) })
        second.sync(address)
        tv.sync(address)
        assertEquals(listOf("Other"), tv.others.map { it.profile.name })
        // The whole device
        pairings.remove(first().id)
        assertEquals(SyncFailure.NotPaired, failure { tv.sync(address) })
        assertEquals(SyncFailure.NotPaired, failure { second.sync(address) })
        assertTrue(secrets.values.keys.none { it.startsWith("phone/") })
    }

    @Test
    fun pinsAreLookedAtOnTheComputer() {
        val tv = pairedWith(Profile.MAIN, listOf(child.id))
        val kid = tv.takeOver(tv.others.single(), address)
        assertEquals(listOf(Profile.MAIN), tv.checkPin(address, "4711").profiles)
        assertEquals(emptyList(), tv.checkPin(address, "0000").profiles)
        // Both guardians open what the child cannot, but nothing tells the parent's device about the PIN of the other one
        assertEquals(listOf(other.id), kid.checkPin(address, "1234").profiles)
        assertEquals(emptyList(), tv.checkPin(address, "1234").profiles)
        repeat(3) { kid.checkPin(address, "0000") }
        assertTrue(kid.checkPin(address, "4711").waitMs > 0)
        assertTrue(store.profiles.pinWaitMs() > 0)
        // It is told that there is a PIN, never what it could be tried on
        val hashes = store.profiles.list.value.mapNotNull { it.pin }
        val told = listOf(tv.person, kid.person).toString()
        hashes.flatMap { it.split("$").drop(2) + it }.forEach { assertTrue(it !in told) }
        val before = tv.person!!.pin!!.mark
        runBlocking { store.profiles.setPin(Profile.MAIN, "4711") }
        tv.sync(address)
        assertNotEquals(before, tv.person!!.pin!!.mark)
    }

    @Test
    fun awayFromHome() {
        turnOnAway()
        val tv = pairedWith(Profile.MAIN, listOf(child.id, other.id))
        val kid = tv.takeOver(tv.others.first { it.profile.name == "Child" }, address)
        away.sync()
        // Nothing is left for the one that was not taken
        val files = storage.files.size
        assertEquals(1 + 2 * 2, files)
        kid.bookmark(PHONE, SyncList.OnHold)
        kid.syncAway()
        tv.syncAway()
        away.sync()
        assertEquals(WatchList.OnHold, library(child.id).watchList(PHONE))
        assertNull(library(Profile.MAIN).watchList(PHONE))
        assertNull(tv.list(PHONE))
        assertTrue(!away.hasChanges())
        // A limit, a name and a PIN that change arrive there too
        store.profiles.edit(child.id) { it.copy(name = "Kid", maxAge = 3) }
        runBlocking { store.profiles.setPin(child.id, "5555") }
        assertTrue(away.hasChanges())
        away.sync()
        kid.syncAway()
        assertEquals(listOf<Any?>("Kid", 3, child.id), kid.person!!.let { listOf(it.name, it.maxAge, it.pin?.profile) })
        // Removing the device removes all of it
        pairings.remove(first().id)
        away.sync()
        listOf(tv, kid).forEach { assertEquals(StorageFailure.Removed, assertFailsWith<StorageException> { it.syncAway() }.failure) }
    }

    /** The device decides without the computer whose PIN it asks for, by the same rules */
    @Test
    fun theSameRulesAsHere() {
        val limits = listOf(null, 7, 12)
        val all = limits.flatMap { limit -> listOf(null, "hash$limit").map { Profile("$limit$it", "$limit$it", maxAge = limit, pin = it) } }
        val some = listOf(all, all.filterNot { it.maxAge == null && it.pin != null })
        for (profiles in some) {
            fun shown(profile: Profile) = SyncProfile(profile.id, profile.name, 0, profile.maxAge, profile.pin?.let { SyncPin(profile.id, profile.name, it) },
                ProfileRules.guardians(profiles).map { SyncPin(it.id, it.name, it.pin!!) })
            for (from in profiles) {
                assertEquals(ProfileRules.toOpenSettings(from, profiles).map { it.id }, ProfileAccess.toOpenSettings(shown(from)).map { it.profile })
                for (to in profiles) assertEquals(
                    ProfileRules.toOpen(from, to, profiles).map { it.id }.toSet(), ProfileAccess.toOpen(shown(from), shown(to)).map { it.profile }.toSet(), "$from to $to",
                )
            }
            // An account that is nobody's profile is as open as one without a limit
            val limited = profiles.first { it.maxAge == 7 }
            assertEquals(ProfileRules.guardians(profiles).map { it.id }, ProfileAccess.toOpen(shown(limited), null).map { it.profile })
            assertEquals(emptyList(), ProfileAccess.toOpen(null, shown(limited)))
        }
    }

    @Test
    fun aDeviceKnowsAPinOnceItWasTypedThere() = runBlocking {
        val parent = SyncPin("main", "Parent", "mark1")
        val guardian = SyncPin("other", "Other", "mark2")
        var saved: String? = null
        var time = 1_000_000L
        var asked = 0
        /** What the computer would say, null when it is off */
        var right: Map<String, List<String>>? = mapOf("4711" to listOf("main"), "1234" to listOf("other"))
        suspend fun check(pin: String, openers: List<SyncPin>, current: List<SyncPin> = listOf(parent)): PinCheck =
            KnownPins(saved, { "sealed" + it.toString(Charsets.ISO_8859_1) }, { it.removePrefix("sealed").toByteArray(Charsets.ISO_8859_1) }, { saved = it }, { time }, rounds = 10)
                .check(pin, openers, current, setOf("main")) { typed -> asked++; right?.let { PinAnswer(checked = true, profiles = it[typed].orEmpty()) } }

        right = null
        assertEquals(PinCheck.Unreachable, check("4711", listOf(parent)))
        right = mapOf("4711" to listOf("main"), "1234" to listOf("other"))
        assertEquals(PinCheck.Wrong, check("0000", listOf(parent)))
        assertEquals(PinCheck.Right, check("4711", listOf(parent)))
        // From now on the computer is not needed, for the right one and the wrong ones
        asked = 0
        right = null
        assertEquals(PinCheck.Right, check("4711", listOf(parent)))
        assertEquals(PinCheck.Wrong, check("0000", listOf(parent)))
        assertEquals(PinCheck.Right, check("4711", listOf(parent, guardian)))
        assertEquals(0, asked)
        // Somebody whose profile is not here is not remembered
        right = mapOf("1234" to listOf("other"))
        assertEquals(PinCheck.Right, check("1234", listOf(guardian)))
        right = null
        assertEquals(PinCheck.Unreachable, check("1234", listOf(guardian)))
        assertTrue("4711" !in saved!! && "1234" !in saved!!)

        // Changed on the computer: that is asked first, and the old one only does while nobody can be asked
        val changed = parent.copy(mark = "mark3")
        assertEquals(PinCheck.Right, check("4711", listOf(changed), listOf(changed)))
        right = mapOf("9999" to listOf("main"))
        assertEquals(PinCheck.Wrong, check("4711", listOf(changed), listOf(changed)))
        assertEquals(PinCheck.Right, check("9999", listOf(changed), listOf(changed)))
        right = null
        assertEquals(PinCheck.Wrong, check("4711", listOf(changed), listOf(changed)))
        assertEquals(PinCheck.Right, check("9999", listOf(changed), listOf(changed)))

        // Trying them all takes days, also when the app is started again in between
        repeat(3) { assertTrue(check("0000", listOf(changed), listOf(changed)) != PinCheck.Right) }
        assertTrue(check("9999", listOf(changed), listOf(changed)) is PinCheck.Wait)
        time += 60_000
        assertEquals(PinCheck.Right, check("9999", listOf(changed), listOf(changed)))
    }

    private companion object {
        const val PARENT = "https://test/parent"
        const val CHILD = "https://test/child"
        const val OTHER = "https://test/other"
        const val PHONE = "https://test/phone"
    }
}
