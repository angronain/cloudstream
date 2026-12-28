package com.lagradost.cloudstream4.desktop

import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.module.kotlin.convertValue
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream4.desktop.data.AniListAccount
import com.lagradost.cloudstream4.desktop.data.AppStore
import com.lagradost.cloudstream4.desktop.data.JsonFileStore
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.data.PinResult
import com.lagradost.cloudstream4.desktop.data.Profile
import com.lagradost.cloudstream4.desktop.data.ProfileData
import com.lagradost.cloudstream4.desktop.data.RepositoryEntry
import com.lagradost.cloudstream4.desktop.data.SecretStore
import com.lagradost.cloudstream4.desktop.data.Settings
import com.lagradost.cloudstream4.desktop.data.SyncFile
import com.lagradost.cloudstream4.desktop.data.SyncSnapshot
import com.lagradost.cloudstream4.desktop.data.TraktAccount
import com.lagradost.cloudstream4.desktop.data.WatchList
import com.lagradost.cloudstream4.desktop.data.WatchProgress
import com.lagradost.cloudstream4.desktop.data.ActiveFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Several computers, each an [AppStore] in a folder of its own. Opening one again is restarting the app */
class ProfileStoreTest {
    init {
        TestHome.use()
    }

    private val dir = Files.createTempDirectory("profiles").toFile()

    @AfterTest
    fun clean() {
        dir.deleteRecursively()
    }

    private class Secrets : SecretStore {
        val saved = java.util.concurrent.ConcurrentHashMap<String, String>()
        override val name = "a fake store"
        override fun get(key: String): String? = saved[key]
        override fun set(key: String, value: String) { saved[key] = value }
        override fun remove(key: String) { saved.remove(key) }
    }

    private inner class Computer(name: String, val secrets: Secrets = Secrets()) {
        val folder = File(dir, name).apply { mkdirs() }
        val dataFile = File(folder, "data.json")
        fun start() = AppStore(folder, { secrets }, true, pinRounds = 10)
        fun json(): ObjectNode = mapper.readTree(dataFile) as ObjectNode
    }

    private fun movie(name: String) = MediaEntry(name, "https://example.com/$name", "Site")
    private fun watched(name: String, at: Long = 1_000, ms: Long = 60_000) = WatchProgress(movie(name), null, "data:$name", positionMs = ms, durationMs = 100_000, updatedAt = at)
    private fun ProfileData.titles() = history.value.map { it.media.name }

    /** As the version before profiles wrote it */
    private val before = """{
        "settings":{"seekSeconds":5,"subtitleLanguage":"fr","nightMode":true,"dns":"Quad9","syncFolder":"/old"},
        "repositories":[{"name":"Repo","url":"https://example.com/repo.json"}],
        "bookmarks":[{"name":"Saved","url":"https://example.com/Saved","apiName":"Site"}],
        "watchLists":{"https://example.com/Saved":"Watching"},
        "history":[{"media":{"name":"Seen","url":"https://example.com/Seen","apiName":"Site"},"episodeData":"data:Seen","positionMs":5000,"durationMs":9000,"updatedAt":77}],
        "positions":{"data:Seen":{"positionMs":5000,"durationMs":9000,"updatedAt":77}},
        "ratings":{"https://example.com/Saved":{"media":{"name":"Saved","url":"https://example.com/Saved","apiName":"Site"},"stars":4.5,"liked":true,"updatedAt":70}},
        "importedRatings":{"old|1999":{"name":"Old","year":1999,"stars":3.0}},
        "dismissedRecommendations":["movie:1"],
        "episodeChecks":{"https://example.com/Seen":{"count":4,"newCount":1}},
        "subtitlePreferences":{"https://example.com/Seen":"off"},
        "audioPreferences":{"":"Japanese"},
        "changes":{"bookmark:https://example.com/Saved":60},
        "episodesCheckedAt":55,"deviceId":"device-1","somethingNewer":{"kept":true}
    }"""

    @Test
    fun `what was there before profiles is the main profile, and stays where it is`() {
        val computer = Computer("a")
        computer.dataFile.writeText(before)
        val original = computer.json()

        val store = computer.start()
        assertEquals(listOf(Profile.MAIN), store.profiles.list.value.map { it.id })
        assertTrue(store.profiles.chosen.value, "one profile opens without asking")
        val main = store.active
        assertEquals(listOf("Seen"), main.titles())
        assertEquals(WatchList.Watching, main.watchList("https://example.com/Saved"))
        assertEquals(5000, main.positions.value.getValue("data:Seen").positionMs)
        assertEquals(4.5f, main.ratings.value.values.single().stars)
        assertEquals(1, main.importedRatings.value.size)
        assertEquals(setOf("movie:1"), main.dismissedRecommendations.value)
        assertEquals(1, main.episodeChecks.value.values.single().newCount)
        assertEquals("off", main.subtitlePreference("https://example.com/Seen"))
        assertEquals("Japanese", main.audioPreference("anything"))
        assertEquals(55, main.episodesCheckedAt)
        assertEquals("fr", main.settings.value.subtitleLanguage)
        assertEquals("device-1", store.deviceId)
        JsonFileStore.flushAll()
        assertEquals(original, computer.json(), "opening it changes nothing")

        // A second profile and a change to the first: an older version still finds all of it under the same keys
        val kid = store.profiles.create(Profile("", "Kid"))
        store.data(kid.id)!!.saveProgress(watched("Cartoon"))
        store.data(kid.id)!!.updateSettings { it.copy(subtitleLanguage = "de") }
        main.saveProgress(watched("Film"))
        JsonFileStore.flushAll()
        val now = computer.json()
        assertEquals(setOf("profiles"), now.fieldNames().asSequence().toSet() - original.fieldNames().asSequence().toSet())
        listOf("bookmarks", "watchLists", "ratings", "importedRatings", "repositories", "somethingNewer", "episodeChecks").forEach { assertEquals(original[it].size(), now[it].size(), it) }
        assertEquals("fr", mapper.convertValue<Settings>(now["settings"]).subtitleLanguage)
        assertEquals(listOf("Film", "Seen"), mapper.convertValue<List<WatchProgress>>(now["history"]).map { it.media.name })
        assertFalse("Cartoon" in computer.dataFile.readText())
        assertTrue(File(computer.folder, "profiles/${kid.id}.json").readText().contains("Cartoon"))
    }

    @Test
    fun `each profile has its own library after a restart`() {
        val computer = Computer("a")
        val store = computer.start()
        val kid = store.profiles.create(Profile("", " Kid ", avatar = 3, maxAge = 7, likedGenres = setOf(16), hiddenGenres = setOf(27)))
        store.active.saveProgress(watched("Film"))
        store.profiles.switchTo(kid.id)
        assertEquals(kid.id, store.active.id)
        assertEquals(emptyList(), store.active.titles())
        store.active.saveProgress(watched("Cartoon"))
        store.active.setWatchList(movie("Later"), WatchList.OnHold)
        store.active.rate(movie("Cartoon"), 5f)
        JsonFileStore.flushAll()

        val again = computer.start()
        assertFalse(again.profiles.chosen.value, "with two profiles someone has to say who is watching")
        assertEquals(kid.id, again.active.id, "the last one is the one a limit is judged from")
        assertEquals(kid, again.profiles.active.value)
        assertEquals("Kid", again.profiles.active.value.name)
        assertEquals(listOf("Cartoon"), again.active.titles())
        assertEquals(WatchList.OnHold, again.active.watchList(movie("Later").url))
        val main = again.data(Profile.MAIN)!!
        assertEquals(listOf("Film"), main.titles())
        assertTrue(main.bookmarks.value.isEmpty() && main.ratings.value.isEmpty())
        assertNull(again.data("nobody"), "never another profile's data")
    }

    @Test
    fun `what is still going on when the profile changes stays with its own profile`() {
        val computer = Computer("a")
        val store = computer.start()
        val kid = store.profiles.create(Profile("", "Kid"))
        // A player and an episode check hold on to the library they started with
        val owner = store.active
        owner.saveProgress(watched("Film", ms = 10_000))
        store.profiles.switchTo(kid.id)
        owner.saveProgress(watched("Film", ms = 20_000))
        owner.setSubtitlePreference(movie("Film").url, "en")
        owner.updateSettings { it.copy(nightMode = true) }
        assertTrue(store.active.history.value.isEmpty() && store.active.positions.value.isEmpty())
        assertNull(store.active.subtitlePreference(movie("Film").url))
        assertFalse(store.active.settings.value.nightMode)
        // The saves were not written yet when it changed
        JsonFileStore.flushAll()
        val again = computer.start()
        assertEquals(20_000, again.data(Profile.MAIN)!!.positions.value.getValue("data:Film").positionMs)
        assertTrue(again.data(kid.id)!!.history.value.isEmpty())
    }

    @Test
    fun `the screens see another library as soon as the profile changes`() = runBlocking {
        val store = Computer("a").start()
        val kid = store.profiles.create(Profile("", "Kid"))
        store.data(kid.id)!!.saveProgress(watched("Cartoon"))
        store.active.saveProgress(watched("Film"))
        val history = ActiveFlow(store) { it.history }
        val shown = ArrayList<List<String>>()
        val scope = CoroutineScope(Dispatchers.Default)
        val main = store.active
        try {
            scope.launch { history.collect { list -> synchronized(shown) { shown += list.map { it.media.name } } } }
            withTimeout(5_000) {
                while (synchronized(shown) { shown.lastOrNull() } != listOf("Film")) kotlinx.coroutines.delay(5)
                store.profiles.switchTo(kid.id)
                assertEquals(listOf("Cartoon"), history.value.map { it.media.name })
                while (synchronized(shown) { shown.last() } != listOf("Cartoon")) kotlinx.coroutines.delay(5)
                // The one before goes on unseen
                main.saveProgress(watched("Film 2"))
                store.active.saveProgress(watched("Cartoon 2"))
                history.first { it.size == 2 }
                while (synchronized(shown) { shown.last() } != listOf("Cartoon 2", "Cartoon")) kotlinx.coroutines.delay(5)
            }
            assertFalse(synchronized(shown) { shown.any { "Film 2" in it } })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `tastes are each one's own and everything else is shared`() {
        val computer = Computer("a")
        val store = computer.start()
        store.active.updateSettings { it.copy(subtitleLanguage = "fr", nightMode = true, discordPresence = true, seekSeconds = 5) }
        val kid = store.data(store.profiles.create(Profile("", "Kid")).id)!!
        // It starts like the one it was made in, but tells nobody what is watched
        assertEquals("fr", kid.settings.value.subtitleLanguage)
        assertFalse(kid.settings.value.nightMode || kid.settings.value.discordPresence)

        kid.updateSettings { it.copy(subtitleLanguage = "de", recommendations = false, seekSeconds = 30, downloadDirectory = "/films") }
        val main = store.active.settings.value
        assertEquals("fr", main.subtitleLanguage)
        assertTrue(main.recommendations && main.nightMode)
        assertEquals(30, main.seekSeconds)
        store.active.updateSettings { it.copy(subtitleLanguage = "it", seekSeconds = 15) }
        assertEquals("de", kid.settings.value.subtitleLanguage)
        assertEquals(15, kid.settings.value.seekSeconds)
        runBlocking { withTimeout(5_000) { assertEquals(15, kid.settings.first().seekSeconds) } }
        JsonFileStore.flushAll()
        val again = computer.start().data(kid.id)!!.settings.value
        assertEquals("de" to "/films", again.subtitleLanguage to again.downloadDirectory)
    }

    @Test
    fun `accounts are not shared and go with their profile`() = runBlocking {
        val computer = Computer("a")
        val store = computer.start()
        val kid = store.data(store.profiles.create(Profile("", "Kid")).id)!!
        store.active.traktAccount = TraktAccount("MAIN-TOKEN", "r", 9, "parent")
        assertNull(kid.traktAccount, "a child's watching is never sent to the parent's account")
        kid.traktAccount = TraktAccount("KID-TOKEN", "r", 9, "child")
        kid.aniListAccount = AniListAccount("KID-ANILIST", 9, 1, "child")
        store.finishAccountWrites()
        JsonFileStore.flushAll()
        computer.folder.walk().filter { it.isFile }.forEach { file -> assertFalse("TOKEN" in file.readText(), file.path) }

        val again = computer.start()
        val kidAgain = again.data(kid.id)!!
        again.active.accountsReady()
        kidAgain.accountsReady()
        assertEquals("MAIN-TOKEN", again.active.traktAccount?.accessToken)
        assertEquals("KID-TOKEN", kidAgain.traktAccount?.accessToken)
        assertTrue(again.profiles.delete(kid.id))
        assertEquals(1, computer.secrets.saved.size, "only the parent's is left: ${computer.secrets.saved.keys}")
        assertEquals("MAIN-TOKEN", again.active.traktAccount?.accessToken)
    }

    @Test
    fun `a deleted profile does not come back with a late save`() {
        val computer = Computer("a")
        val store = computer.start()
        val kid = store.profiles.create(Profile("", "Kid"))
        val library = store.data(kid.id)!!
        store.profiles.switchTo(kid.id)
        library.saveProgress(watched("Cartoon"))
        JsonFileStore.flushAll()
        val file = File(computer.folder, "profiles/${kid.id}.json")
        assertTrue(file.exists())
        library.saveProgress(watched("Cartoon 2"))
        assertTrue(store.profiles.delete(kid.id))
        library.saveProgress(watched("Cartoon 3"))
        library.traktAccount = TraktAccount("LATE", "r", 9, "child")
        JsonFileStore.flushAll()
        Thread.sleep(1_300)
        assertFalse(file.exists())
        assertTrue(computer.secrets.saved.isEmpty())
        assertEquals(Profile.MAIN, store.active.id)
        assertTrue(store.active.history.value.isEmpty())
        assertFalse(store.profiles.delete(Profile.MAIN), "the main profile always stays")
        assertEquals(1, computer.start().profiles.list.value.size)
    }

    @Test
    fun `deleting the profile in use asks who is watching when the others have a PIN`() = runBlocking {
        val store = Computer("a").start()
        store.profiles.setPin(Profile.MAIN, "1234")
        val kid = store.profiles.create(Profile("", "Kid"))
        store.profiles.switchTo(kid.id)
        assertTrue(store.profiles.chosen.value)
        store.profiles.delete(kid.id)
        assertFalse(store.profiles.chosen.value, "the main profile is not opened without its PIN")
    }

    // Sync

    private fun sync(from: AppStore, to: AppStore) {
        val file = File(dir, "sync.json")
        from.syncFile("From").write(file)
        to.merge(SyncFile.read(file))
    }

    @Test
    fun `all profiles are synced without their PINs`() = runBlocking {
        val (a, b) = Computer("a").start() to Computer("b").start()
        a.active.saveProgress(watched("Film"))
        val kid = a.profiles.create(Profile("", "Kid", maxAge = 7))
        a.profiles.setPin(kid.id, "1234")
        a.profiles.setPin(Profile.MAIN, "9876")
        a.data(kid.id)!!.saveProgress(watched("Cartoon"))
        a.profiles.edit(Profile.MAIN) { it.copy(name = "Parent", avatar = 4) }
        val hash = a.profiles.list.value.first().pin!!
        sync(a, b)
        assertFalse(hash in File(dir, "sync.json").readText())
        assertFalse("pbkdf2" in File(dir, "sync.json").readText())

        assertEquals(listOf("Parent", "Kid"), b.profiles.list.value.map { it.name })
        assertEquals(7, b.profiles.list.value.last().maxAge)
        assertTrue(b.profiles.list.value.all { it.pin == null })
        assertEquals(Profile.MAIN, b.active.id)
        assertEquals(listOf("Film"), b.active.titles())
        assertEquals(listOf("Cartoon"), b.data(kid.id)!!.titles())

        // And back, without touching the PINs here
        b.data(kid.id)!!.saveProgress(watched("Cartoon 2", at = 2_000))
        sync(b, a)
        assertEquals(listOf("Cartoon 2", "Cartoon"), a.data(kid.id)!!.titles())
        assertEquals(listOf("Film"), a.active.titles())
        assertEquals(hash, a.profiles.list.value.first().pin)
        assertEquals(a.syncFile("x").contentHash() , a.syncFile("x").contentHash())

        // A computer that is behind does not bring a deleted profile back
        a.profiles.delete(kid.id)
        sync(b, a)
        assertEquals(1, a.profiles.list.value.size)
        sync(a, b)
        assertEquals(1, b.profiles.list.value.size)
        assertNull(b.data(kid.id))
    }

    @Test
    fun `a profile being used is not deleted by another computer until the app starts again`() {
        val computer = Computer("b")
        val (a, b) = Computer("a").start() to computer.start()
        val kid = a.profiles.create(Profile("", "Kid"))
        sync(a, b)
        b.profiles.switchTo(kid.id)
        a.profiles.delete(kid.id)
        sync(a, b)
        assertEquals(kid.id, b.active.id)
        JsonFileStore.flushAll()
        val again = computer.start()
        sync(a, again)
        assertEquals(listOf(Profile.MAIN), again.profiles.list.value.map { it.id })
    }

    @Test
    fun `a version without profiles and this one read each other's sync files`() {
        val store = Computer("a").start()
        store.active.saveProgress(watched("Film"))
        store.active.toggleBookmark(movie("Saved"))
        val kid = store.profiles.create(Profile("", "Kid"))
        store.data(kid.id)!!.saveProgress(watched("Cartoon"))
        val file = File(dir, "new.json")
        store.syncFile("New").write(file)
        // This is how it reads one
        val asOld = mapper.readValue<SyncSnapshot>(file)
        assertEquals(store.deviceId to "New", asOld.device to asOld.deviceName)
        assertEquals(listOf("Film"), asOld.history.map { it.media.name })
        assertEquals(listOf("Saved"), asOld.bookmarks.map { it.name })

        // And this is how it writes one
        val old = File(dir, "old.json")
        mapper.writeValue(old, SyncSnapshot("old", "Old", 5, listOf(movie("Theirs")), history = listOf(watched("Theirs", at = 9_000))))
        store.profiles.switchTo(kid.id)
        store.merge(SyncFile.read(old))
        assertEquals(listOf("Theirs", "Film"), store.data(Profile.MAIN)!!.titles())
        assertEquals(listOf("Cartoon"), store.active.titles(), "not into the profile that happens to be active")
        assertEquals(2, store.profiles.list.value.size)
    }

    @Test
    fun `a sync file cannot name a file outside the folder`() {
        val computer = Computer("a")
        val store = computer.start()
        store.merge(SyncFile(SyncSnapshot("x", "x", 1), profiles = listOf(com.lagradost.cloudstream4.desktop.data.SyncedProfile(Profile("../../evil", "Evil", updatedAt = 5), SyncSnapshot("x", "x", 1)))))
        assertEquals(1, store.profiles.list.value.size)
    }

    // Backups

    @Test
    fun `a backup has every profile and never a PIN`() = runBlocking {
        val computer = Computer("a")
        val a = computer.start()
        a.addRepository(RepositoryEntry("Repo", "https://example.com/repo.json"))
        a.active.saveProgress(watched("Film"))
        val kid = a.profiles.create(Profile("", "Kid", avatar = 2, maxAge = 10))
        a.data(kid.id)!!.apply {
            saveProgress(watched("Cartoon"))
            updateSettings { it.copy(subtitleLanguage = "de") }
        }
        a.profiles.setPin(Profile.MAIN, "1234")
        val backup = File(dir, "backup.json")
        a.exportBackup(backup)
        assertFalse("pbkdf2" in backup.readText())

        // On another computer
        val b = Computer("b").start()
        val own = b.profiles.create(Profile("", "Guest"))
        b.data(own.id)!!.saveProgress(watched("Theirs"))
        b.restoreBackup(backup)
        assertEquals(setOf("", "Guest", "Kid"), b.profiles.list.value.map { it.name }.toSet())
        assertEquals(listOf("Film"), b.active.titles())
        assertEquals(listOf("Cartoon"), b.data(kid.id)!!.titles())
        assertEquals("de", b.data(kid.id)!!.settings.value.subtitleLanguage)
        assertEquals(10, b.profiles.list.value.first { it.id == kid.id }.maxAge)
        assertEquals(listOf("Theirs"), b.data(own.id)!!.titles(), "not in the backup, so left alone")
        assertEquals(1, b.repositories.value.size)

        // On the same one: a deleted profile is back, and the PIN still is what it was
        a.profiles.delete(kid.id)
        a.restoreBackup(backup)
        assertEquals(listOf("Cartoon"), a.data(kid.id)!!.titles())
        assertEquals(PinResult.Right, a.profiles.checkPin("1234", a.profiles.list.value))
        assertTrue(kid.id !in a.profiles.deleted, "or the next sync would delete it again")
    }

    @Test
    fun `backups go both ways between a version without profiles and this one`() {
        val store = Computer("a").start()
        val kid = store.profiles.create(Profile("", "Kid"))
        store.data(kid.id)!!.saveProgress(watched("Cartoon"))
        store.profiles.switchTo(kid.id)
        // What the version before profiles saved
        val old = File(dir, "old.json")
        old.writeText("""{"app":"CloudStream desktop","version":1,""" + before.trim().removePrefix("{"))
        store.restoreBackup(old)
        val main = store.data(Profile.MAIN)!!
        assertEquals(listOf("Seen"), main.titles())
        assertEquals("fr", main.settings.value.subtitleLanguage)
        assertEquals(listOf("Cartoon"), store.active.titles(), "an old backup only is the main profile's")
        assertNotEquals("fr", store.active.settings.value.subtitleLanguage)
        assertEquals(5, store.active.settings.value.seekSeconds, "shared settings are restored for everybody")

        // What it finds in one of ours: the same names at the top
        val new = File(dir, "new.json")
        store.exportBackup(new)
        val json = mapper.readTree(new)
        assertEquals("CloudStream desktop" to 1, json["app"].asText() to json["version"].asInt())
        assertEquals("fr", mapper.convertValue<Settings>(json["settings"]).subtitleLanguage)
        assertEquals(listOf("Seen"), mapper.convertValue<List<WatchProgress>>(json["history"]).map { it.media.name })
        listOf("repositories", "bookmarks", "watchLists", "ratings", "positions", "audioPreferences", "subtitlePreferences", "episodeChecks", "importedRatings", "dismissedRecommendations")
            .forEach { assertNotNull(json[it], it) }
    }

    @Test
    fun `a broken backup changes nothing`() {
        val store = Computer("a").start()
        store.active.saveProgress(watched("Film"))
        val broken = File(dir, "broken.json")
        broken.writeText("""{"app":"CloudStream desktop","version":1,"history":[],"settings":{"seekSeconds":99},"profiles":[{"profile":{"id":"x","name":"X"},"history":"nonsense"}]}""")
        assertTrue(runCatching { store.restoreBackup(broken) }.isFailure)
        assertEquals(listOf("Film"), store.active.titles())
        assertNotEquals(99, store.active.settings.value.seekSeconds)
        assertEquals(1, store.profiles.list.value.size)
    }
}
