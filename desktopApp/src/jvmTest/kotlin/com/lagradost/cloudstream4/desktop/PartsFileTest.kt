package com.lagradost.cloudstream4.desktop

import com.lagradost.cloudstream4.desktop.downloads.DoneRanges
import com.lagradost.cloudstream4.desktop.downloads.PartsFile
import com.lagradost.cloudstream4.desktop.downloads.PartsPlan
import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PartsFileTest {
    private val folder = Files.createTempDirectory("cloudstream-parts").toFile()
    private val target = File(folder, "v.mp4")
    private val part = File(folder, "v.mp4.part")
    private val parts = File(folder, "v.mp4.parts")
    private val map = File(folder, "v.mp4.parts.map")
    private val video = Random(1).nextBytes(1000)

    @AfterTest
    fun clean() {
        folder.deleteRecursively()
    }

    private fun PartsFile.put(from: Int, until: Int) = write(from.toLong(), video.copyOfRange(from, until), until - from)

    @Test
    fun rangesGrowTogether() {
        val done = DoneRanges()
        assertEquals(listOf(0L..99L), done.gaps(100))
        done.add(10, 20)
        done.add(30, 40)
        assertEquals(listOf(0L..9L, 20L..29L, 40L..99L), done.gaps(100))
        assertNull(done.wholeUntil())
        done.add(20, 30)
        assertEquals(listOf(10L..39L), done.ranges)
        done.add(0, 15)
        assertEquals(40, done.wholeUntil())
        done.add(35, 100)
        assertEquals(emptyList(), done.gaps(100))
        assertEquals(100, done.bytes)
        assertEquals(0, DoneRanges().wholeUntil())
    }

    @Test
    fun aFileWithAHoleIsNeverTheUsualOne() {
        PartsFile.create(target, 1000, have = 0).use {
            it.put(0, 100)
            it.put(500, 600)
        }
        assertFalse(part.exists())
        assertEquals(200, PartsFile.bytesOf(target))
        // Another file, by its size
        assertNull(PartsFile.open(target, 999))
        PartsFile.open(target, 1000)!!.use {
            assertEquals(listOf(100L..499L, 600L..999L), it.gaps)
            it.put(100, 500)
            it.put(600, 1000)
        }
        assertContentEquals(video, part.readBytes())
        assertEquals(listOf("v.mp4.part"), folder.list()!!.toList())
    }

    @Test
    fun onlyWhatWasSavedCountsAfterACrash() {
        val file = PartsFile.create(target, 1000, have = 0)
        file.put(0, 100)
        file.save()
        file.put(300, 1000)
        // The app is gone here, the file looks complete by its size
        assertEquals(1000, parts.length())
        PartsFile.open(target, 1000)!!.use { assertEquals(listOf(100L..999L), it.gaps) }
        assertEquals(100, part.length())
        assertContentEquals(video.copyOf(100), part.readBytes())
    }

    @Test
    fun aFileOfTheOldKindGoesOn() {
        part.writeBytes(video.copyOf(400))
        PartsFile.create(target, 1000, have = 400).use {
            assertFalse(part.exists())
            it.put(700, 1000)
        }
        PartsFile.open(target, 1000)!!.use {
            assertEquals(listOf(400L..699L), it.gaps)
            it.put(400, 700)
        }
        assertContentEquals(video, part.readBytes())
    }

    @Test
    fun whatCannotBeTrustedIsNotUsed() {
        fun left(text: String?) {
            parts.writeBytes(video.copyOf(500))
            if (text == null) map.delete() else map.writeText(text)
        }
        for (text in listOf(null, "", "1000", "1000\n0 99", "x\nend", "1000\n0 abc\nend", "1000\n0 500\nend", "1000\n9 3\nend", "1000\n-5 3\nend")) {
            left(text)
            assertNull(PartsFile.open(target, 1000), text)
        }
        left("1000\n0 99\nend")
        assertNotNull(PartsFile.open(target, 1000)).close()
        // Its data went missing, the usual file is still there
        map.writeText("1000\n0 99\nend")
        part.writeBytes(video.copyOf(300))
        assertNull(PartsFile.open(target, 1000))
        assertEquals(300, PartsFile.bytesOf(target))
    }

    @Test
    fun theLargestPartIsShared() {
        val mb = 1L shl 20
        val plan = PartsPlan(listOf(0L until 100 * mb))
        val first = plan.take()!!
        // Not before the host answered
        assertNull(plan.take())
        first.isAnswered = true
        first.position = 20 * mb
        val second = plan.take()!!
        assertEquals(60 * mb, first.until)
        assertEquals(60 * mb to 100 * mb, second.position to second.until)
        // It broke before it answered, so the first goes on through its place
        first.position = 60 * mb
        assertSame(second, plan.goOn(first))
        assertEquals(100 * mb, first.until)
        assertNull(plan.goOn(first))
        plan.release(second)
        assertFalse(plan.isComplete)
        first.position = 97 * mb
        assertNull(plan.take())
        plan.release(first)
        val rest = plan.take()!!
        assertEquals(97 * mb to 100 * mb, rest.position to rest.until)
        rest.position = rest.until
        plan.release(rest)
        assertTrue(plan.isComplete)
    }
}
