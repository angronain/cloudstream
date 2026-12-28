package com.lagradost.cloudstream4.desktop.sync

import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.data.Position
import com.lagradost.cloudstream4.desktop.data.SavedSource
import com.lagradost.cloudstream4.desktop.data.SyncFile
import com.lagradost.cloudstream4.desktop.data.SyncSnapshot
import com.lagradost.cloudstream4.desktop.data.WatchList
import com.lagradost.cloudstream4.desktop.data.WatchProgress
import com.lagradost.cloudstream4.sync.StorageBox
import com.lagradost.cloudstream4.sync.StorageClock
import com.lagradost.cloudstream4.sync.StorageException
import com.lagradost.cloudstream4.sync.StorageFailure
import com.lagradost.cloudstream4.sync.StorageGrant
import com.lagradost.cloudstream4.sync.StorageKey
import com.lagradost.cloudstream4.sync.StorageRoot
import com.lagradost.cloudstream4.sync.StorageSchedule
import com.lagradost.cloudstream4.sync.StoredHeader
import org.junit.Test
import kotlin.random.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StorageFilesTest {
    private val header = StoredHeader(number = 3, id = "x", time = 5, device = "Laptop")
    private val key = StorageKey(ByteArray(32) { 1 })

    @Test
    fun onlyTheRightKeyAndNameOpenAFile() {
        val name = key.name("a")
        val body = "content".toByteArray()
        val sealed = key.seal(name, header, body)
        val opened = assertNotNull(key.open(name, sealed))
        assertEquals(header, opened.header)
        assertContentEquals(body, opened.body)
        assertNull(key.open(key.name("b"), sealed))
        assertNull(StorageKey(ByteArray(32) { 2 }).open(name, sealed))
        // Every byte counts
        for (at in listOf(0, 1, 12, 13, sealed.size / 2, sealed.size - 1)) {
            assertNull(key.open(name, sealed.copyOf().also { it[at] = (it[at].toInt() xor 1).toByte() }), "$at")
        }
        for (size in listOf(0, 1, 28, 29, sealed.size / 2, sealed.size - 1)) assertNull(key.open(name, sealed.copyOf(size)), "$size")
        assertNull(key.open(name, sealed + 0))
        // A fresh nonce each time
        assertTrue(!sealed.contentEquals(key.seal(name, header, body)))
        assertEquals(StorageFailure.OldApp, assertFailsWith<StorageException> { key.open(name, key.seal(name, header.copy(version = 9, oldest = 9), body)) }.failure)
    }

    @Test
    fun namesAndSizesSayLittle() {
        assertTrue(StorageKey.isName(key.name("phone")) && !StorageKey.isName("notes.txt"))
        assertNotEquals(key.name("a"), key.name("b"))
        val sizes = listOf(0, 10, 500, 3000).map { key.seal(key.name("a"), header, Random(1).nextBytes(it)).size }
        assertEquals(1, sizes.distinct().size)
        for (size in listOf(1, 4096, 4097, 100_000, 123_456, 1_000_000, 16_000_000)) {
            val padded = StorageKey.padded(size)
            assertTrue(padded >= size && (size <= 4096 || padded <= size * 1.12), "$size $padded")
            assertEquals(padded, StorageKey.padded(padded))
        }
        assertTrue((4097..200_000).map(StorageKey::padded).distinct().size < 200)
    }

    @Test
    fun keysOfProfilesLeadNowhereElse() {
        val root = StorageRoot(ByteArray(16) { 7 })
        val all = listOf(root.profile("main", 1), root.profile("main", 2), root.profile("child", 1), root.profile("main 1", 1))
        assertEquals(all.size, all.map { it.toList() }.distinct().size)
        val names = all.map { StorageKey(it).name("device").take(16) } + root.computers.name("device").take(16) + StorageBox(ByteArray(32)).name.take(16)
        assertEquals(names.size, names.distinct().size)
        assertContentEquals(root.profile("main", 1), StorageRoot(ByteArray(16) { 7 }).profile("main", 1))
    }

    @Test
    fun codesSurviveBeingTyped() {
        repeat(200) {
            val root = StorageRoot.create()
            val code = root.code
            assertTrue(Regex("([0-9A-HJKMNP-TV-Z]{4}-){6}[0-9A-HJKMNP-TV-Z]{4}").matches(code), code)
            assertContentEquals(root.secret, StorageRoot.read(code)?.secret)
            assertContentEquals(root.secret, StorageRoot.read(" " + code.lowercase().replace("-", " ").replace('0', 'o').replace('1', 'l'))?.secret)
        }
        assertContentEquals(ByteArray(16), StorageRoot.read(StorageRoot(ByteArray(16)).code)?.secret)
        val code = StorageRoot(ByteArray(16) { it.toByte() }).code
        // One wrong letter, all but one in 4096 of them are noticed
        val wrong = code.indices.filter { code[it] != '-' }.count { at -> StorageRoot.read(code.replaceRange(at, at + 1, if (code[at] == 'A') "B" else "A")) != null }
        assertEquals(0, wrong)
        listOf("", "1234", code.dropLast(1), code + "0", code.replace('0', 'U')).forEach { assertNull(StorageRoot.read(it), it) }
    }

    @Test
    fun clocksAreOnlyCorrectedWhenTheyAreOff() {
        assertEquals(0, StorageClock.next(0, 4_000))
        assertEquals(0, StorageClock.next(0, null))
        assertEquals(3_600_000, StorageClock.next(0, 3_600_000))
        // The network's few seconds do not move everything each time
        assertEquals(3_600_000, StorageClock.next(3_600_000, 3_604_000))
        assertEquals(0, StorageClock.next(3_600_000, 900))
        for (ahead in listOf(0L, 3_600_000L, -3_600_000L)) assertEquals(1_000_000_000, StorageClock.fromStorage(StorageClock.toStorage(1_000_000_000, ahead), ahead, 2_000_000_000))
        assertEquals(0, StorageClock.toStorage(0, 5_000))
        assertTrue(StorageClock.fromStorage(9_000_000, 0, 1_000_000) < 1_100_000)
    }

    @Test
    fun whenToSync() {
        var time = 1_000_000_000L
        val schedule = StorageSchedule({ time })
        assertTrue(schedule.isDue(), "On start")
        fun run() = schedule.run { started(); worked() }
        run()
        time += 4 * 60_000
        assertTrue(!schedule.isDue())
        time += 60_000
        assertTrue(schedule.isDue(), "Every few minutes")
        run()
        time += 4 * 60_000
        schedule.changed()
        assertTrue(!schedule.isDue())
        time += StorageSchedule.AFTER_CHANGE_MS
        assertTrue(schedule.isDue(), "After a change")
        run()
        // While something plays there always is one
        schedule.changed()
        time += StorageSchedule.AFTER_CHANGE_MS
        assertTrue(!schedule.isDue())
        // Longer and longer
        fun pause(failure: StorageFailure, retryAfter: Long? = null): Long {
            schedule.started()
            schedule.failed(StorageException(failure, retryAfterMs = retryAfter))
            val from = time
            while (!schedule.isDue()) time += 30_000
            return (time - from) / 60_000
        }
        assertEquals(listOf(3L, 3L, 4L, 8L, 10L, 10L), List(6) { pause(StorageFailure.Unreachable) })
        assertEquals(60, pause(StorageFailure.Broken))
        assertEquals(120, pause(StorageFailure.Busy, 2 * 3_600_000L))
        assertEquals(12 * 60, pause(StorageFailure.Password))
        schedule.started()
        schedule.failed(StorageException(StorageFailure.Password))
        schedule.reset()
        assertTrue(schedule.isDue(), "The user asked")
        run()
        assertNull(schedule.failingSince)
        // The clock was set back
        time -= 10_000_000
        assertTrue(schedule.isDue())
        assertTrue(!StorageSchedule.isWorthSaying(StorageFailure.Unreachable, 3_600_000))
        assertTrue(StorageSchedule.isWorthSaying(StorageFailure.Unreachable, 3 * 24 * 3_600_000L))
        assertTrue(StorageSchedule.isWorthSaying(StorageFailure.Password, 0))
    }

    @Test
    fun nothingWithASecretInItIsWritten() {
        fun media(url: String) = MediaEntry("T", url, "Test", posterHeaders = mapOf("Cookie" to "session"))
        val source = SavedSource("s", "n", "https://cdn/x.m3u8", headers = mapOf("Authorization" to "Bearer hunter2"))
        val unclean = "https://user:hunter2@test/a"
        val snapshot = SyncSnapshot(
            "d", "n", 5,
            bookmarks = listOf(media("https://test/a"), media(unclean)),
            watchLists = mapOf("https://test/a" to WatchList.Watching, unclean to WatchList.Watching),
            history = listOf(WatchProgress(media("https://test/a"), "E", "data", source = source, updatedAt = 1), WatchProgress(media("https://test/b"), "E", """{"token":"hunter2"}""", updatedAt = 1)),
            positions = mapOf("data" to Position(1, 2, source, 1, "https://test/a"), """{"token":"hunter2"}""" to Position(1, 2, null, 1)),
            // Without the bookmark this alone would remove it on the other computer
            changes = mapOf("bookmark:https://test/a" to 1, "bookmark:$unclean" to 1),
        )
        val file = AwayFile(SyncFile(snapshot).cleaned(), mapOf("main" to 2), setOf("main"))
        val text = file.write().toString(Charsets.UTF_8)
        assertTrue("hunter2" !in text && "session" !in text, text)
        assertEquals(file, AwayFile.read(file.write()))
        assertEquals(listOf("https://test/a"), file.file.main.bookmarks.map { it.url })
        assertEquals(setOf("bookmark:https://test/a"), file.file.main.changes.keys)
        assertEquals(1, file.file.main.history.size)
        assertEquals(file.file, file.file.toStorage(5_000).fromStorage(5_000, Long.MAX_VALUE / 2))
        assertTrue("secret" !in StorageGrant("https://x", "me", "secret", "secret", 1).toString())
    }
}
