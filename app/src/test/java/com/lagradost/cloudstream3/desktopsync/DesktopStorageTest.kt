package com.lagradost.cloudstream3.desktopsync

import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream4.sync.PairingKey
import com.lagradost.cloudstream4.sync.PhoneLibrary
import com.lagradost.cloudstream4.sync.StorageFailure
import com.lagradost.cloudstream4.sync.StorageGrant
import com.lagradost.cloudstream4.sync.StorageMemory
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import java.nio.file.Files

/** What the storage itself does is tested with the desktop app, which has a server for it */
class DesktopStorageTest {
    private val folder = Files.createTempDirectory("storage").toFile()
    private var time = 1_000_000_000_000L
    private val storage = DesktopStorage({ folder }, { time }, allowHttp = true)
    private val key = PairingKey("phone", ByteArray(32), ByteArray(32) { 1 })
    private val library = PhoneLibrary(AccountLibrary("0"), PhoneLibrary.State.read(""), 0)

    @After
    fun clean() {
        folder.deleteRecursively()
    }

    @Test
    fun aLostConnectionIsQuietAndTriedLessOften() {
        val port = ServerSocket(0).use { it.localPort }
        val grant = StorageGrant("http://127.0.0.1:$port/dav/", "me", "password", "00".repeat(32), 1)
        assertTrue(storage.isDue(key.id, closing = false))
        var finished = 0
        val result = storage.sync(key, "Phone", grant, 0, library) { finished++ }
        assertEquals(StorageFailure.Unreachable, result.failure)
        assertFalse(result.isWorthSaying)
        // Nothing is taken from the phone for it, and what was done until then is kept
        assertEquals(grant, result.grant)
        assertEquals(1, finished)
        storage.changed(key.id)
        assertFalse(storage.isDue(key.id, closing = true))
        // The user asked
        storage.reset(key.id)
        assertTrue(storage.isDue(key.id, closing = false))
        // Still not after two days
        time += 2 * 24 * 3_600_000L
        assertTrue(storage.sync(key, "Phone", grant, 0, library) {}.isWorthSaying)
        // Nothing but https without the test's permission
        assertEquals(StorageFailure.NotSecure, DesktopStorage({ folder }).sync(key, "Phone", grant, 0, library) {}.failure)
    }

    @Test
    fun onlyTheMarksAreForgotten() {
        val file = folder.resolve("storage_phone.json")
        file.writeText(StorageMemory(mapOf("a" to StorageMemory.File(number = 7, mark = "x"))).text())
        storage.forgetMarks("phone")
        assertEquals(StorageMemory.File(number = 7), StorageMemory.read(file.readText()).files["a"])
        storage.forget("phone")
        assertFalse(file.exists())
    }

    @Test
    fun computersOfEarlierVersionsAreKept() {
        val computer = PairedDesktop("id", "Laptop", "", 0, "192.168.1.2", 1234, "key", 5, true, 6)
        val old = computer.toJson().replace(Regex(""","storage":"[^"]*""""), "")
        assertFalse("storage" in old)
        assertEquals(computer, parseJson<PairedDesktop>(old))
    }
}
