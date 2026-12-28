package com.lagradost.cloudstream4.desktop.sync

import com.lagradost.cloudstream4.desktop.TestHome
import com.lagradost.cloudstream4.desktop.data.AppStore
import com.lagradost.cloudstream4.desktop.data.JsonFileStore
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.data.Profile
import com.lagradost.cloudstream4.desktop.data.ProfileData
import com.lagradost.cloudstream4.desktop.data.ProfileRules
import com.lagradost.cloudstream4.desktop.data.SyncSnapshot
import com.lagradost.cloudstream4.desktop.data.TraktAccount
import com.lagradost.cloudstream4.desktop.data.WatchList
import com.lagradost.cloudstream4.sync.SyncAddress
import com.lagradost.cloudstream4.sync.SyncException
import com.lagradost.cloudstream4.sync.SyncFailure
import com.lagradost.cloudstream4.sync.SyncList
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A phone and a computer with several profiles, whose data is really stored as the app does */
class PhoneProfilesTest {
    private lateinit var dir: File
    private lateinit var store: AppStore
    private lateinit var pairings: PhonePairings
    private lateinit var server: PhoneSyncServer
    private lateinit var child: Profile
    private val secrets = MemorySecrets()
    private val address get() = SyncAddress("127.0.0.1", server.port)

    /** Runs once, right after the library was read during a sync */
    @Volatile
    private var duringSync: (() -> Unit)? = null

    @Before
    fun start() {
        TestHome.use()
        dir = Files.createTempDirectory("phone-profiles").toFile()
        store = AppStore(dir, { secrets }, true, pinRounds = 10)
        child = store.profiles.create(Profile("", "Child", maxAge = 7))
        runBlocking { store.profiles.setPin(Profile.MAIN, PIN) }
        library(Profile.MAIN).setWatchList(media(ADULT), WatchList.Watching)
        library(child.id).setWatchList(media(CHILD), WatchList.Watching)
        pairings = PhonePairings(
            JsonFileStore(File(dir, "phones.json")), { secrets }, "Desktop",
            { store.profiles.active.value }, { store.profiles.list.value },
            { id -> store.data(id)?.syncSnapshot("", "Desktop").also { duringSync?.let { duringSync = null; it() } } },
            { changes: SyncSnapshot, id -> store.data(id)?.mergeSync(changes) },
        )
        server = PhoneSyncServer(pairings, InetAddress.getLoopbackAddress(), 0)
    }

    @After
    fun stop() {
        server.close()
        dir.deleteRecursively()
    }

    private fun library(id: String): ProfileData = assertNotNull(store.data(id))
    private fun media(url: String) = MediaEntry("Title", url, "Test", null)
    private fun failure(block: () -> Unit) = assertFailsWith<SyncException> { block() }.failure

    private fun pairedWith(profile: String) = FakePhone().apply {
        store.profiles().switchTo(profile)
        pairings.startPairing()
        pair(this@PhoneProfilesTest.address, pairings.pairing.value!!.first.code)
    }

    private fun FakePhoneStore.profiles() = this@PhoneProfilesTest.store.profiles

    @Test
    fun anotherProfileIsInUse() {
        val phone = pairedWith(child.id)
        store.profiles.switchTo(Profile.MAIN)
        phone.bookmark(PHONE, SyncList.OnHold)
        assertEquals("Child", phone.sync(address).profile)
        assertEquals(WatchList.OnHold, library(child.id).watchList(PHONE))
        assertEquals(listOf(ADULT), library(Profile.MAIN).bookmarks.value.map { it.url })
        assertEquals(SyncList.Watching, phone.list(CHILD))
        assertNull(phone.list(ADULT))
    }

    @Test
    fun theProfileIsSwitchedDuringASync() {
        val phone = pairedWith(child.id)
        phone.bookmark(PHONE, SyncList.OnHold)
        duringSync = { store.profiles.switchTo(Profile.MAIN) }
        phone.sync(address)
        assertEquals(Profile.MAIN, store.profiles.active.value.id)
        assertEquals(WatchList.OnHold, library(child.id).watchList(PHONE))
        assertEquals(listOf(ADULT), library(Profile.MAIN).bookmarks.value.map { it.url })
        assertNull(phone.list(ADULT))
    }

    @Test
    fun theProfileIsDeletedDuringASync() {
        val phone = pairedWith(child.id)
        phone.bookmark(PHONE, SyncList.OnHold)
        val before = phone.store.bookmarks.toMap()
        duringSync = { store.profiles.delete(child.id) }
        failure { phone.sync(address) }
        // Nobody got what was for the child, and the phone keeps its library
        assertEquals(listOf(ADULT), library(Profile.MAIN).bookmarks.value.map { it.url })
        assertNull(store.data(child.id))
        assertEquals(before, phone.store.bookmarks.toMap())
        assertEquals(SyncFailure.NotPaired, failure { phone.sync(address) })
        assertEquals(before, phone.store.bookmarks.toMap())
        pairings.forgetDeletedProfiles()
        assertTrue(pairings.phones.value.isEmpty())
        assertTrue(secrets.values.keys.none { it.startsWith("phone/") })
    }

    @Test
    fun aLimitedProfileCannotPairWithAnUnlimitedOne() {
        store.profiles.switchTo(child.id)
        pairings.startPairing()
        val code = pairings.pairing.value!!
        assertEquals(child.id, code.second.id)
        // Getting to the other one takes its PIN, so does opening Settings as the child
        val all = store.profiles.list.value
        assertEquals(listOf(Profile.MAIN), ProfileRules.toOpen(child, all.first { it.id == Profile.MAIN }, all).map { it.id })
        assertEquals(listOf(Profile.MAIN), ProfileRules.toOpenSettings(child, all).map { it.id })
        // The code of one profile is no code for the next
        store.profiles.switchTo(Profile.MAIN)
        assertEquals(SyncFailure.NotPairing, failure { FakePhone().pair(address, code.first.code) })
        store.profiles.switchTo(child.id)
        assertEquals("Child", FakePhone().pair(address, code.first.code).profile)
    }

    @Test
    fun theProfileIsDeletedWhileTheCodeIsTyped() {
        store.profiles.switchTo(child.id)
        pairings.startPairing()
        val code = pairings.pairing.value!!.first.code
        store.profiles.delete(child.id)
        assertEquals(SyncFailure.NotPairing, failure { FakePhone().pair(address, code) })
        assertTrue(pairings.phones.value.isEmpty())
    }

    @Test
    fun pinsAndAccountsStayHere() {
        library(Profile.MAIN).traktAccount = TraktAccount("SECRET-TOKEN", "SECRET-REFRESH", Long.MAX_VALUE, "someone")
        val sent = DesktopLibrary.records(library(Profile.MAIN).syncSnapshot("SECRET-DEVICE", "")).toString()
        assertTrue(ADULT in sent)
        val pin = assertNotNull(store.profiles.list.value.first { it.id == Profile.MAIN }.pin)
        listOf("SECRET", "someone", pin, PIN).forEach { assertTrue(it !in sent, it) }
    }

    private companion object {
        /** Long, so no hash or time of day has it in it by chance */
        const val PIN = "99887766"
        const val ADULT = "https://test/adult"
        const val CHILD = "https://test/child"
        const val PHONE = "https://test/phone"
    }
}
