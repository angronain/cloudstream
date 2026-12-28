package com.lagradost.cloudstream4.desktop

import com.lagradost.cloudstream4.desktop.downloads.DownloadRules
import com.lagradost.cloudstream4.desktop.player.AheadRules
import com.lagradost.cloudstream4.desktop.player.LoadedParts
import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LoadedPartsTest {
    private val folder = Files.createTempDirectory("cloudstream-loaded").toFile()
    private val all = ArrayList<LoadedParts>()
    private var free = 100L shl 30

    @AfterTest
    fun clean() {
        all.forEach { it.close() }
        folder.deleteRecursively()
    }

    private fun parts(memory: Int, disk: Long = 1L shl 30, alone: Int = memory, folder: File? = this.folder) =
        LoadedParts(folder, disk, memory * MB, alone * MB) { free }.also { all += it }

    private fun block(index: Int, size: Int = LoadedParts.SLOT) = Random(index).nextBytes(size)
    private fun LoadedParts.Reel.add(index: Int, size: Int = LoadedParts.SLOT) = put(index, block(index, size), 0, size, isExtra = true)
    private fun until(what: String, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!condition()) if (System.currentTimeMillis() > end) error("Never $what") else Thread.sleep(5)
    }

    @Test
    fun whatDoesNotFitInMemoryIsOnTheDisk() {
        val parts = parts(memory = 4)
        val reel = parts.reel(200, window = 8)
        repeat(100) { reel.add(it) }
        until("written") { parts.inMemoryBytes <= 4 * MB }
        assertTrue(parts.onDiskBytes in 21 * MB..25 * MB, "${parts.onDiskBytes}")
        assertEquals(100, reel.nextMissing(0))
        // Read in any order, and it is the same
        (0 until 100).shuffled(Random(1)).forEach { assertContentEquals(block(it), reel.read(it)!!.bytes) }
        assertTrue(parts.inMemoryBytes <= 5 * MB)
        parts.close()
        assertEquals(0, parts.inMemoryBytes)
        assertEquals(emptyList(), folder.list()!!.toList())
    }

    @Test
    fun whatComesNextIsBackInMemory() {
        val parts = parts(memory = 8)
        val reel = parts.reel(400, window = 8)
        repeat(200) { reel.add(it) }
        until("written") { parts.inMemoryBytes <= 8 * MB }
        val before = parts.onDiskBytes
        reel.moveTo(150)
        Thread.sleep(300)
        // Nobody may read it from the disk anymore
        for (i in 150 until 160) assertContentEquals(block(i), reel.read(i)!!.bytes)
        assertTrue(parts.inMemoryBytes <= 9 * MB, "${parts.inMemoryBytes}")
        // What was in memory only had to be written once
        assertTrue(parts.onDiskBytes <= before + 8 * MB)
    }

    @Test
    fun partsOfAnySizeAreGivenBackAsTheyWere() {
        val parts = parts(memory = 0, alone = 0)
        val reel = parts.reel(50, window = 0)
        val sizes = listOf(1, 100, LoadedParts.SLOT, LoadedParts.SLOT + 1, 3_000_000)
        val other = parts(memory = 1)
        val kept = other.reel(50, window = 0)
        sizes.forEachIndexed { i, size ->
            reel.add(i, size)
            kept.add(i, size)
        }
        until("written") { other.inMemoryBytes <= MB }
        sizes.forEachIndexed { i, size -> assertContentEquals(block(i, size), kept.read(i)!!.bytes) }
    }

    @Test
    fun whatIsNeededLastGoesFirst() {
        // No disk, room for 40
        val parts = parts(memory = 10, folder = null)
        val reel = parts.reel(400, window = 8)
        reel.moveTo(100)
        for (i in 100 downTo 80) reel.add(i)
        var next = 101
        while (reel.hasRoom(next, LoadedParts.SLOT.toLong(), 0)) reel.add(next++)
        assertEquals(40 * LoadedParts.SLOT.toLong(), parts.inMemoryBytes)
        // Three quarters are ahead
        assertTrue(next - 101 in 29..31, "$next")
        assertTrue(reel.has(93) && !reel.has(85))
        // The place of the player itself stays whatever else there is
        assertTrue((101..107).all { reel.has(it) })
        assertEquals(next, reel.nextMissing(100))
    }

    @Test
    fun theDiskIsNeverFilled() {
        val parts = parts(memory = 1, disk = 128 * MB)
        val reel = parts.reel(2000, window = 4)
        var next = 0
        while (next < 1000) if (reel.hasRoom(next, LoadedParts.SLOT.toLong(), 0)) reel.add(next++) else if (parts.inMemoryBytes <= MB) break else Thread.sleep(1)
        assertTrue(parts.onDiskBytes <= 128 * MB)
        assertTrue(next in 500..530, "$next")

        // Something else needs it now
        free = DownloadRules.KEPT_FREE_BYTES - 1
        until("given back") { parts.onDiskBytes == 0L }
        assertTrue(reel.has(0) && !reel.has(400))
        assertFalse(reel.hasRoom(400, LoadedParts.SLOT.toLong(), 0))
        assertTrue(parts.inMemoryBytes <= MB)
        assertContentEquals(block(0), reel.read(0)!!.bytes)
    }

    @Test
    fun aDiskThatFailsLeavesTheMemory() {
        val notAFolder = File(folder, "file").apply { writeText("") }
        val parts = parts(memory = 1, folder = File(notAFolder, "x"))
        val reel = parts.reel(100, window = 4)
        repeat(20) { reel.add(it) }
        until("given up") { !reel.has(19) }
        assertEquals(0, parts.onDiskBytes)
        assertContentEquals(block(0), reel.read(0)!!.bytes)
        assertNull(reel.read(19))
    }

    @Test
    fun beginningsAreNotTakenForWholeParts() {
        val reel = parts(memory = 4).reel(10, window = 4)
        reel.put(2, block(2), 1000, LoadedParts.SLOT, isExtra = false)
        assertFalse(reel.has(2))
        assertTrue(reel.has(2, 1000))
        assertNull(reel.read(2, 999))
        assertEquals(2, reel.nextMissing(2))
        reel.add(2)
        assertEquals(3, reel.nextMissing(2))
        assertEquals(listOf(2..2), reel.ranges())
    }

    @Test
    fun manyMovesLeaveNothingBehind() {
        val parts = parts(memory = 2, disk = 128 * MB)
        repeat(20) { round ->
            val reel = parts.reel(1000, window = 4)
            reel.moveTo(round * 10)
            repeat(60) { reel.add(round * 10 + it) }
            repeat(5) {
                reel.moveTo(Random(it).nextInt(900))
                reel.read(round * 10 + it * 3)
            }
            reel.close()
        }
        assertEquals(0, parts.inMemoryBytes)
        // The room of the earlier ones is used again
        assertTrue(parts.onDiskBytes <= 20 * MB, "${parts.onDiskBytes shr 20}")
    }

    @Test
    fun crashesLeaveNothing() {
        File(folder, "loaded123.tmp").writeText("x")
        File(folder, "other").writeText("x")
        LoadedParts.deleteLeftovers(folder)
        LoadedParts.deleteLeftovers(File(folder, "missing"))
        assertEquals(listOf("other"), folder.list()!!.toList())
    }

    @Test
    fun sizesFollowTheComputer() {
        val heap = 4096 * MB
        assertEquals(128 * MB, AheadRules.memory(16384 * MB, heap, isAlone = false))
        assertEquals(64 * MB, AheadRules.memory(8192 * MB, heap, isAlone = false))
        assertEquals(192 * MB, AheadRules.memory(65536 * MB, heap, isAlone = false))
        assertEquals(512 * MB, AheadRules.memory(16384 * MB, heap, isAlone = true))
        assertEquals(64 * MB, AheadRules.memory(0, 512 * MB, isAlone = true))

        val gb = 1L shl 30
        assertEquals(5 * gb, AheadRules.disk(5 * gb, free = 100 * gb, used = 0))
        assertEquals(gb, AheadRules.disk(5 * gb, free = 5 * gb, used = 0))
        // The same while it grows
        assertEquals(gb, AheadRules.disk(5 * gb, free = 4 * gb + gb / 2, used = gb / 2))
        assertEquals(0, AheadRules.disk(5 * gb, free = 3 * gb, used = 0))
        assertEquals(0, AheadRules.disk(5 * gb, free = 0, used = 0))
        assertEquals(0, AheadRules.disk(0, free = 100 * gb, used = 0))
        assertTrue(AheadRules.mustGiveBack(2 * gb) && !AheadRules.mustGiveBack(3 * gb) && !AheadRules.mustGiveBack(0))
    }

    @Test
    fun onlySlowHostsAreFollowedFurtherWhileItPlays() {
        assertTrue(AheadRules.goesFurther(isOn = true, isPaused = true, speed = 0.0, need = 0.0))
        assertFalse(AheadRules.goesFurther(isOn = false, isPaused = true, speed = 1.0, need = 2.0))
        assertTrue(AheadRules.goesFurther(isOn = true, isPaused = false, speed = 1.5, need = 1.0))
        assertFalse(AheadRules.goesFurther(isOn = true, isPaused = false, speed = 3.0, need = 1.0))
        assertFalse(AheadRules.goesFurther(isOn = true, isPaused = false, speed = 0.0, need = 1.0))
    }

    @Test
    fun thePlayerStaysWithTheQualityThatIsLoaded() {
        assertNull(AheadRules.pace(100.0, null))
        assertEquals(400.0, AheadRules.pace(100.0, 500.0))
        assertEquals(900.0, AheadRules.pace(900.0, 500.0))
        assertNull(AheadRules.pace(0.0, 500.0))
    }

    @Test
    fun theBarShowsWhatIsLoadedFromWhereThePlayerIs() {
        val bar = AheadRules.onBar(listOf(0L..99L, 200L..999L), size = 1000, playedBytes = 200, played = 0.5f)
        assertEquals(listOf(0f..0.25f, 0.5f..1f), bar)
        assertEquals(listOf(0f..0.5f), AheadRules.onBar(listOf(0L..499L), size = 1000, playedBytes = 0, played = 0f))
        assertEquals(emptyList(), AheadRules.onBar(listOf(0L..1L), size = 0, playedBytes = 0, played = 0f))
    }

    private companion object {
        const val MB = 1L shl 20
    }
}
