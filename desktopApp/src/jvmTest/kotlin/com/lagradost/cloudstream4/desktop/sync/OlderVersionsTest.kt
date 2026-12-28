package com.lagradost.cloudstream4.desktop.sync

import com.lagradost.cloudstream4.desktop.TestHome
import com.lagradost.cloudstream4.desktop.data.AppStore
import com.lagradost.cloudstream4.desktop.data.JsonFileStore
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.data.Profile
import com.lagradost.cloudstream4.desktop.data.WatchList
import com.lagradost.cloudstream4.sync.DesktopPairings
import com.lagradost.cloudstream4.sync.OfferedProfile
import com.lagradost.cloudstream4.sync.StorageRecords
import com.lagradost.cloudstream4.sync.SuggestedRows
import com.lagradost.cloudstream4.sync.SyncAddress
import com.lagradost.cloudstream4.sync.SyncList
import com.lagradost.cloudstream4.sync.SyncProfile
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What came before profiles and suggestions were synced: apps that do not know them, and what they saved */
class OlderVersionsTest {
    @Before
    fun start() = TestHome.use()

    @Test
    fun aComputerThatKnowsNoProfiles() {
        val dir = Files.createTempDirectory("older").toFile()
        val secrets = MemorySecrets()
        val store = AppStore(dir, { secrets }, true, pinRounds = 10)
        val pairings = PhonePairings(
            JsonFileStore(File(dir, "phones.json")), { secrets }, "Desktop", { store.profiles.active.value }, { store.profiles.list.value },
            { id -> store.data(id)?.syncSnapshot("", "Desktop") }, { changes, id -> store.data(id)?.mergeSync(changes) },
        )
        val before = object : DesktopPairings by pairings {
            override fun person(id: String): SyncProfile? = null
            override fun others(id: String): List<OfferedProfile> = emptyList()
            override val hasSuggestions get() = false
            override fun suggestions(id: String): SuggestedRows? = error("Never asked for")
            override fun checkPin(id: String, pin: String) = null
        }
        val library = store.data(Profile.MAIN)!!
        val server = PhoneSyncServer(before, InetAddress.getLoopbackAddress(), 0)
        try {
            val address = SyncAddress("127.0.0.1", server.port)
            library.setWatchList(MediaEntry("Title", "https://test/a", "Test", null), WatchList.Watching)
            val phone = FakePhone()
            pairings.startPairing()
            phone.pair(address, pairings.pairing.value!!.first.code)
            phone.bookmark("https://test/b", SyncList.Completed)
            phone.sync(address)
            assertEquals(SyncList.Watching, phone.list("https://test/a"))
            assertEquals(WatchList.Completed, library.watchList("https://test/b"))
            assertNull(phone.person)
            assertNull(phone.rows)
            assertTrue(phone.others.isEmpty())
            assertFails { phone.checkPin(address, "1234") }
            phone.sync(address)
        } finally {
            server.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun whatAnOlderAppSaved() {
        val file = File.createTempFile("phones", ".json")
        file.writeText("""{"phones":[{"id":"1","name":"Phone","account":"Me","profileId":"main","pairedAt":5,"lastSync":6}]}""")
        val phone = JsonFileStore(file).get("phones", emptyList<PairedPhone>()).single()
        assertNull(phone.device)
        assertTrue(!phone.isOffer)
        file.delete()
    }

    @Test
    fun filesOfBothInOneStorage() {
        val record = """{"key":"b|x","time":5,"title":{"url":"https://test/a","api":"Test","name":"A"},"list":"Watching"}"""
        val old = """{"records":[$record]}""".toByteArray()
        assertNull(StorageRecords.readRows(old, 0, 10))
        // And one of a later app, with more than this one knows
        val new = """{"records":[$record],"rows":{"time":3,"computer":"a","rows":[{"kind":"later","titles":[{"id":1,"movie":true,"name":"B","later":1}]}]},"later":{}}""".toByteArray()
        assertEquals(StorageRecords.read(old, 0, 10, 0), StorageRecords.read(new, 0, 10, 0))
        assertEquals(listOf("B"), StorageRecords.readRows(new, 0, 10)!!.rows.single().titles.map { it.name })
        // Broken suggestions do not keep the library from syncing
        val broken = """{"records":[$record],"rows":{"time":"soon"}}""".toByteArray()
        assertNull(StorageRecords.readRows(broken, 0, 10))
        assertEquals(StorageRecords.read(old, 0, 10, 0), StorageRecords.read(broken, 0, 10, 0))
    }
}
