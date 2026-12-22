package com.lagradost.cloudstream4.desktop

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream4.desktop.data.AccountVault
import com.lagradost.cloudstream4.desktop.data.FallbackSecretStore
import com.lagradost.cloudstream4.desktop.data.JsonFileStore
import com.lagradost.cloudstream4.desktop.data.LinuxSecretService
import com.lagradost.cloudstream4.desktop.data.MacKeychain
import com.lagradost.cloudstream4.desktop.data.SecretFile
import com.lagradost.cloudstream4.desktop.data.SecretStore
import com.lagradost.cloudstream4.desktop.data.SecretStores
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CountDownLatch
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AccountVaultTest {
    private val dir = Files.createTempDirectory("vault").toFile()
    private val data = File(dir, "data.json")
    private val secretFile = File(dir, "secrets.json")

    @AfterTest
    fun clean() {
        dir.deleteRecursively()
    }

    private class FakeStore(var refuses: Boolean = false, var forgets: Boolean = false) : SecretStore {
        val saved = HashMap<String, String>()
        var calls = 0
        override val name = "a fake store"
        private fun use() {
            calls++
            if (refuses) error("denied")
        }
        override fun get(key: String): String? { use(); return saved[key] }
        override fun set(key: String, value: String) { use(); if (!forgets) saved[key] = value }
        override fun remove(key: String) { use(); saved.remove(key) }
    }

    private val plain = """{"settings":{"seekSeconds":5},"trakt":{"accessToken":"AAA","refreshToken":"RRR","expiresAt":7,"username":"me"},
        "subtitleAccounts":{"OpenSubtitles":{"username":"u","password":"PPP","token":"TTT","expiresAt":9},"SubDL":{"username":"s","password":null,"token":"KKK","expiresAt":0}}}"""
    private val secretValues = listOf("AAA", "RRR", "PPP", "TTT", "KKK")

    private class Opened(val vault: AccountVault, val store: JsonFileStore, var lost: Int = 0)

    private fun open(secrets: SecretStore, migrate: Boolean = true): Opened {
        val store = JsonFileStore(data)
        lateinit var opened: Opened
        val vault = AccountVault(store, { secrets }, migrate) { opened.lost++ }
        opened = Opened(vault, store)
        runBlocking { vault.awaitLoaded() }
        settle(opened)
        return opened
    }

    private fun settle(opened: Opened) {
        opened.vault.flush()
        opened.store.flush()
    }

    private fun Opened.text(id: String, field: String) = vault[id]?.get(field)?.asText()
    private fun account(json: String) = mapper.readTree(json) as ObjectNode

    private fun assertAllSignedIn(opened: Opened) {
        assertEquals("AAA", opened.text("trakt", "accessToken"))
        assertEquals("RRR", opened.text("trakt", "refreshToken"))
        assertEquals("me", opened.text("trakt", "username"))
        assertEquals("PPP", opened.text("subtitleAccounts/OpenSubtitles", "password"))
        assertEquals("TTT", opened.text("subtitleAccounts/OpenSubtitles", "token"))
        assertEquals("KKK", opened.text("subtitleAccounts/SubDL", "token"))
        assertEquals(setOf("OpenSubtitles", "SubDL"), opened.vault.all("subtitleAccounts").keys)
    }

    private fun assertNoSecretIn(file: File) = secretValues.forEach { assertFalse(it in file.readText(), "$it is still in ${file.name}") }

    @Test
    fun movesPlainTextAccountsOnce() {
        data.writeText(plain)
        val system = FakeStore()
        val secrets = FallbackSecretStore(system, SecretFile(secretFile))
        assertAllSignedIn(open(secrets))
        assertNoSecretIn(data)
        assertFalse(secretFile.exists())
        val json: JsonNode = mapper.readTree(data)
        assertEquals("me", json.path("trakt").path("username").asText())
        assertEquals(7, json.path("trakt").path("expiresAt").asInt())
        assertEquals("u", json.path("subtitleAccounts").path("OpenSubtitles").path("username").asText())
        assertEquals(5, json.path("settings").path("seekSeconds").asInt())

        // The next launch only reads
        val before = data.readText()
        system.calls = 0
        assertAllSignedIn(open(secrets))
        assertEquals(3, system.calls)
        assertEquals(before, data.readText())
    }

    @Test
    fun aRefusingStoreFallsBackToAPrivateFile() {
        data.writeText(plain)
        val system = FakeStore(refuses = true)
        val secrets = FallbackSecretStore(system, SecretFile(secretFile))
        assertAllSignedIn(open(secrets))
        assertNoSecretIn(data)
        assumeTrue("posix" in secretFile.toPath().fileSystem.supportedFileAttributeViews())
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(secretFile.toPath())))

        assertAllSignedIn(open(secrets))
        // Moved to the system's store once it works
        system.refuses = false
        assertAllSignedIn(open(secrets))
        assertFalse(secretFile.exists())
        assertEquals(3, system.saved.size)
        assertAllSignedIn(open(secrets))
    }

    @Test
    fun aStoreThatForgetsIsNotTrusted() {
        data.writeText(plain)
        assertAllSignedIn(open(FallbackSecretStore(FakeStore(forgets = true), SecretFile(secretFile))))
        assertTrue(secretFile.exists())
    }

    @Test
    fun nothingIsRemovedWhenNoStoreWorks() {
        data.writeText(plain)
        listOf(FakeStore(refuses = true), FallbackSecretStore(FakeStore(refuses = true), FakeStore(forgets = true))).forEach { broken ->
            val opened = open(broken)
            assertAllSignedIn(opened)
            assertEquals(0, opened.lost)
            assertEquals(mapper.readTree(plain), mapper.readTree(data))
        }
        // And it is moved the next time
        assertAllSignedIn(open(FakeStore()))
        assertNoSecretIn(data)
    }

    @Test
    fun aDevelopmentBuildLeavesTheAppsAccountsAlone() {
        data.writeText(plain)
        val system = FakeStore()
        assertAllSignedIn(open(system, migrate = false))
        assertEquals(0, system.calls)
        assertEquals(mapper.readTree(plain), mapper.readTree(data))
        assertFalse(SecretStores.isInstalledApp)
    }

    @Test
    fun anUnreadableAccountIsHiddenAndComesBack() {
        data.writeText(plain)
        val system = FakeStore()
        open(system)
        system.refuses = true
        val opened = open(system)
        assertNull(opened.vault["trakt"])
        assertTrue(opened.vault.all("subtitleAccounts").isEmpty())
        assertEquals(3, opened.lost)
        // Another account signing in meanwhile does not drop the hidden ones
        opened.vault.set("subtitleAccounts/Other", account("""{"username":"o","token":"OOO"}"""))
        settle(opened)
        system.refuses = false
        assertAllSignedInWith(open(system), "Other")
    }

    private fun assertAllSignedInWith(opened: Opened, other: String) {
        assertEquals("AAA", opened.text("trakt", "accessToken"))
        assertEquals("OOO", opened.text("subtitleAccounts/$other", "token"))
        assertEquals("KKK", opened.text("subtitleAccounts/SubDL", "token"))
    }

    @Test
    fun signingInAndOut() {
        val system = FakeStore()
        val opened = open(system)
        assertEquals(0, system.calls)
        opened.vault.set("subtitleAccounts/SubDL", account("""{"username":"new","password":null,"token":"KKK","expiresAt":0}"""))
        assertEquals("KKK", opened.text("subtitleAccounts/SubDL", "token"))
        settle(opened)
        assertNoSecretIn(data)
        assertEquals("KKK", open(system).text("subtitleAccounts/SubDL", "token"))

        opened.vault.set("subtitleAccounts/SubDL", null)
        assertNull(opened.vault["subtitleAccounts/SubDL"])
        settle(opened)
        assertTrue(system.saved.isEmpty())
        assertNull(open(system).vault["subtitleAccounts/SubDL"])
    }

    @Test
    fun signingInWhileTheOldAccountLoadsWins() {
        data.writeText("""{"trakt":{"username":"old","expiresAt":1}}""")
        val gate = CountDownLatch(1)
        val system = FakeStore().apply { saved["trakt"] = """{"accessToken":"AAA","refreshToken":"RRR"}""" }
        val slow = object : SecretStore by system {
            override fun get(key: String): String? { gate.await(); return system.get(key) }
        }
        val store = JsonFileStore(data)
        val vault = AccountVault(store, { slow }, true)
        // Its name shows at once, without waiting for the store
        assertEquals("old", vault["trakt"]?.get("username")?.asText())
        assertNull(vault["trakt"]?.get("accessToken"))
        vault.set("trakt", account("""{"username":"new","accessToken":"NNN","refreshToken":"MMM","expiresAt":2}"""))
        gate.countDown()
        vault.flush()
        store.flush()
        assertEquals("NNN", vault["trakt"]?.get("accessToken")?.asText())
        assertEquals("new", mapper.readTree(data).path("trakt").path("username").asText())
        assertTrue("NNN" in system.saved.getValue("trakt"))
    }

    @Test
    fun secretFileRoundTrip() {
        val file = SecretFile(secretFile)
        assertNull(file.get("a"))
        file.set("a", "é\n\"1\"")
        file.set("b", "2")
        file.set("a", "3")
        assertEquals("3", SecretFile(secretFile).get("a"))
        file.remove("a")
        file.remove("a")
        assertEquals("2", file.get("b"))
        file.remove("b")
        assertFalse(secretFile.exists())
    }

    @Test
    fun aSecretFileCanBeEncrypted() {
        val reversed = object : SecretFile.Protection {
            override val name = "reversed"
            override fun protect(bytes: ByteArray) = bytes.reversedArray()
            override fun unprotect(bytes: ByteArray) = bytes.reversedArray()
        }
        SecretFile(secretFile, reversed).set("a", "secret")
        assertEquals("secret", SecretFile(secretFile, reversed).get("a"))
        assertEquals("terces", SecretFile(secretFile).get("a"))
    }

    private fun isMac() = "mac" in System.getProperty("os.name").lowercase()

    /** Uses the real keychain under a name of its own, and removes what it saved. Asked for, so builds never do */
    @Test
    fun macKeychainRoundTrip() {
        assumeTrue(isMac() && System.getenv("TEST_KEYCHAIN") == "1")
        val keychain = MacKeychain("CloudStream test")
        try {
            assertNull(keychain.get("account"))
            keychain.set("account", "pässword \"1\"")
            assertEquals("pässword \"1\"", keychain.get("account"))
            keychain.set("account", "second")
            assertEquals("second", MacKeychain("CloudStream test").get("account"))
            assertNull(keychain.get("other"))
        } finally {
            keychain.remove("account")
        }
        assertNull(keychain.get("account"))
        keychain.remove("account")
    }

    /** An item saved by another program is refused without macOS asking the user, the file is used instead */
    @Test
    fun macKeychainNeverAsks() {
        assumeTrue(isMac() && System.getenv("TEST_KEYCHAIN") == "1")
        val add = listOf("/usr/bin/security", "add-generic-password", "-s", "CloudStream test", "-a", "foreign", "-w", "dummy")
        assertEquals(0, ProcessBuilder(add).start().waitFor())
        val keychain = MacKeychain("CloudStream test")
        try {
            assertFails { keychain.get("foreign") }.also { println("Refused: ${it.message}") }
            val secrets = FallbackSecretStore(keychain, SecretFile(secretFile))
            secrets.set("foreign", "mine")
            assertEquals("mine", secrets.get("foreign"))
            assertEquals("mine", SecretFile(secretFile).get("foreign"))
        } finally {
            ProcessBuilder("/usr/bin/security", "delete-generic-password", "-s", "CloudStream test", "-a", "foreign").start().waitFor()
        }
    }

    @Test
    fun aMissingLibraryIsAnError() {
        assumeTrue(isMac())
        assertFails { LinuxSecretService("CloudStream test") }
    }
}
