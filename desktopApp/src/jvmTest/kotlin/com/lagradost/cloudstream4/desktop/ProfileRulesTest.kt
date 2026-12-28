package com.lagradost.cloudstream4.desktop

import com.lagradost.cloudstream4.desktop.data.Genre
import com.lagradost.cloudstream4.desktop.data.PinHash
import com.lagradost.cloudstream4.desktop.data.PinResult
import com.lagradost.cloudstream4.desktop.data.Profile
import com.lagradost.cloudstream4.desktop.data.ProfilePins
import com.lagradost.cloudstream4.desktop.data.ProfileRules
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class ProfileRulesTest {
    private val dir = Files.createTempDirectory("pins").toFile()

    @AfterTest
    fun clean() {
        dir.deleteRecursively()
    }

    private val parent = Profile("main", "Parent", pin = "p")
    private val other = Profile("other", "Other")
    private val teen = Profile("teen", "Teen", maxAge = 13)
    private val kid = Profile("kid", "Kid", maxAge = 7)
    private val all = listOf(parent, other, teen, kid)

    @Test
    fun `leaving a limit needs the PIN of someone without one`() {
        assertEquals(listOf(parent), ProfileRules.toOpen(kid, parent, all))
        assertEquals(listOf(parent), ProfileRules.toOpen(kid, other, all), "it has no PIN of its own")
        assertEquals(listOf(parent), ProfileRules.toOpen(kid, teen, all))
        assertEquals(emptyList(), ProfileRules.toOpen(teen, kid, all), "a stricter one is always open")
        assertEquals(emptyList(), ProfileRules.toOpen(other, kid, all))
        // Its own PIN is asked from anywhere, also when the app starts with it
        assertEquals(listOf(parent), ProfileRules.toOpen(other, parent, all))
        assertEquals(listOf(parent), ProfileRules.toOpen(parent, parent, all))
        // A teen's PIN keeps the little one out, but does not let the little one out of its limit
        val locked = teen.copy(pin = "t")
        val family = listOf(parent, other, locked, kid)
        assertEquals(listOf(parent), ProfileRules.toOpen(kid, locked, family))
        assertEquals(listOf(locked, parent), ProfileRules.toOpen(other, locked, family), "a parent can always look")
    }

    @Test
    fun `without a PIN on an unlimited profile nothing is locked`() {
        val open = all.map { it.copy(pin = null) }
        open.forEach { from -> open.forEach { to -> assertEquals(emptyList(), ProfileRules.toOpen(from, to, open)) } }
        assertEquals(emptyList(), ProfileRules.toManage(kid, open))
        assertEquals(emptyList(), ProfileRules.toOpenSettings(kid, open))
    }

    @Test
    fun `editing profiles and settings`() {
        assertEquals(listOf(parent), ProfileRules.toManage(null, all), "nobody said who is watching yet")
        assertEquals(listOf(parent), ProfileRules.toManage(kid, all))
        assertEquals(listOf(parent), ProfileRules.toManage(other, all), "or it could lift a limit")
        assertEquals(emptyList(), ProfileRules.toManage(parent, all))
        assertEquals(emptyList(), ProfileRules.toEdit(parent, kid, all))
        val second = other.copy(pin = "o")
        assertEquals(listOf(second), ProfileRules.toEdit(parent, second, all + second), "nobody removes another's PIN")
        assertEquals(listOf(parent), ProfileRules.toOpenSettings(kid, all))
        assertEquals(emptyList(), ProfileRules.toOpenSettings(other, all))
    }

    @Test
    fun `a synced profile keeps the PIN and the limit that is guarded here`() {
        val local = kid.copy(pin = "k", createdAt = 1, updatedAt = 10)
        val renamed = Profile("kid", "Zoe", avatar = 5, maxAge = null, pin = "x", updatedAt = 20)
        assertEquals(local, ProfileRules.merged(local, renamed.copy(updatedAt = 10), guarded = true), "the last change wins")
        assertEquals(Profile("kid", "Zoe", 5, 7, pin = "k", createdAt = 1, updatedAt = 20), ProfileRules.merged(local, renamed, guarded = true))
        assertEquals(null, ProfileRules.merged(local, renamed, guarded = false).maxAge)
        assertEquals(0, ProfileRules.merged(local, renamed.copy(maxAge = 0), guarded = true).maxAge)
    }

    @Test
    fun `a PIN is salted and slow to check`() {
        val hash = PinHash.of("1234")
        assertFalse("1234" in hash.substringBefore('$'))
        assertNotEquals(hash, PinHash.of("1234"))
        assertEquals("600000", hash.split("$")[1])
        assertTrue(PinHash.matches("1234", hash))
        assertFalse(PinHash.matches("1235", hash))
        listOf("", "1234", "pbkdf2\$x\$y\$z", "pbkdf2\$0\$AAAA\$AAAA", "md5\$1\$AAAA\$AAAA").forEach { assertFalse(PinHash.matches("1234", it), it) }
        assertTrue(PinHash.isValid("0000") && PinHash.isValid("12345678"))
        assertFalse(PinHash.isValid("123") || PinHash.isValid("123456789") || PinHash.isValid("12a4") || PinHash.isValid("१२३४"))
    }

    @Test
    fun `wrong PINs make everybody wait, also after a restart`() {
        var now = 1_000_000L
        val file = File(dir, "pins.json")
        fun open() = ProfilePins(file, rounds = 10) { now }
        val pins = open()
        val hash = pins.hash("1234")
        assertFalse(file.exists(), "no file without a PIN")
        pins.set("main", hash)
        if ("posix" in file.toPath().fileSystem.supportedFileAttributeViews()) {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file.toPath())))
        }
        assertEquals(PinResult.Wrong, pins.check("0000", listOf(hash)))
        assertEquals(PinResult.Wrong, pins.check("0001", listOf(hash)))
        assertEquals(PinResult.Wait(10_000), pins.check("0002", listOf(hash)))
        assertEquals(PinResult.Wait(10_000), pins.check("1234", listOf(hash)), "not even the right one is looked at")
        now += 4_000
        assertEquals(6_000, open().waitMs())
        now -= 100_000
        assertEquals(10_000, open().waitMs(), "setting the clock back does not help, nor lock for longer")
        now += 200_000
        assertEquals(PinResult.Wait(30_000), open().check("0003", listOf(hash)))
        now += 30_000
        val again = open()
        assertEquals(PinResult.Right, again.check("1234", listOf("nonsense", hash)))
        assertEquals(0, again.waitMs())
        assertEquals(PinResult.Wrong, again.check("0000", listOf(hash)), "it starts over after the right one")
        assertEquals(listOf(0L, 0L, 0L, 10_000L, 30_000L, 60_000L, 60_000L, 60_000L, 300_000L, 300_000L), (0..9).map(ProfilePins::waitAfter))
    }

    @Test
    fun `no genre is in two choices`() {
        val ids = Genre.entries.flatMap { it.ids }
        assertEquals(ids.size, ids.toSet().size)
        val (age, liked, hidden) = Genre.kids()
        assertEquals(7, age)
        assertTrue(liked.intersect(hidden).isEmpty() && liked.isNotEmpty() && 27 in hidden)
    }
}
