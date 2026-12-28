package com.lagradost.cloudstream4.desktop

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream4.desktop.data.AppStore
import com.lagradost.cloudstream4.desktop.data.ImportedRating
import com.lagradost.cloudstream4.desktop.data.JsonFileStore
import com.lagradost.cloudstream4.desktop.data.ListSort
import com.lagradost.cloudstream4.desktop.data.LoggedTitle
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.data.OwnListPicks
import com.lagradost.cloudstream4.desktop.data.OwnLists
import com.lagradost.cloudstream4.desktop.data.Position
import com.lagradost.cloudstream4.desktop.data.Profile
import com.lagradost.cloudstream4.desktop.data.Rating
import com.lagradost.cloudstream4.desktop.data.SecretStore
import com.lagradost.cloudstream4.desktop.data.SyncFile
import com.lagradost.cloudstream4.desktop.data.WatchList
import com.lagradost.cloudstream4.desktop.data.WatchLog
import com.lagradost.cloudstream4.desktop.data.WatchProgress
import com.lagradost.cloudstream4.desktop.data.WatchedTitles
import com.lagradost.cloudstream4.desktop.sync.AwayFile
import com.lagradost.cloudstream4.desktop.sync.cleaned
import com.lagradost.cloudstream4.desktop.sync.fromStorage
import com.lagradost.cloudstream4.desktop.sync.toStorage
import com.lagradost.cloudstream4.desktop.ui.DropPlace
import com.lagradost.cloudstream4.desktop.ui.Navigator
import com.lagradost.cloudstream4.desktop.ui.OwnListDialog
import com.lagradost.cloudstream4.desktop.ui.Route
import java.io.File
import java.nio.file.Files
import java.time.LocalDate
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OwnListsTest {
    init {
        TestHome.use()
    }

    private val dir = Files.createTempDirectory("lists").toFile()

    @AfterTest
    fun clean() {
        dir.deleteRecursively()
    }

    private fun film(name: String) = MediaEntry(name, "https://example.com/$name", "Site", type = TvType.Movie)
    private fun url(name: String) = film(name).url
    private fun OwnLists.with(vararg names: String, now: Long, id: String = "a") = names.fold(this) { lists, name -> lists.withTitle(id, film(name), now) }
    private fun OwnLists.titles(id: String = "a") = list(id)?.titles?.map { it.media.name }
    private fun OwnLists.names() = lists.map { it.name.value }

    /** What two computers have after each took in the other's lists, which has to be the same on both and stay so */
    private fun merged(one: OwnLists, two: OwnLists): OwnLists {
        val result = one.merge(two)
        assertEquals(result, two.merge(one), "the same on both")
        assertEquals(result, result.merge(one))
        assertEquals(result, result.merge(two), "again changes nothing")
        assertEquals(result, mapper.readValue(mapper.writeValueAsString(result)), "the same after it was saved")
        return result
    }

    private val base = OwnLists().created("a", "Sunday", 100).with("One", "Two", "Three", now = 110)

    @Test
    fun `titles added on both computers stay`() {
        val both = merged(base.with("Four", now = 200), base.with("Five", "Six", now = 150))
        assertEquals(listOf("One", "Two", "Three", "Five", "Four", "Six"), both.titles())
        // The same one on both is there once
        assertEquals(listOf("One", "Two", "Three", "Four"), merged(base.with("Four", now = 200), base.with("Four", now = 150)).titles())
    }

    @Test
    fun `a removal carries over, and so does adding it again`() {
        val without = base.withoutTitle("a", url("Two"), 200)
        assertEquals(listOf("One", "Three", "Four"), merged(without, base.with("Four", now = 190)).titles())
        val again = without.with("Two", now = 300)
        assertEquals(listOf("One", "Three", "Two"), merged(again, without).titles())
        assertEquals(listOf("One", "Three", "Two"), merged(again, base).titles())
        assertEquals(300, merged(again, base).list("a")!!.titles.last().since)
        assertTrue(again.list("a")!!.removed.isEmpty())
    }

    @Test
    fun `a renamed list stays one list`() {
        val both = merged(base.renamed("a", "Dimanche", 200), base.with("Four", now = 210).sorted("a", ListSort.Name, 211).onHome("a", true, 212))
        assertEquals(listOf("Dimanche"), both.names())
        assertEquals(4, both.titles()!!.size)
        assertEquals(ListSort.Name, both.lists.single().sort.value)
        assertTrue(both.lists.single().onHome.value)
        // On both, the later name counts, and for the same moment both choose the same one
        assertEquals(listOf("B"), merged(base.renamed("a", "A", 200), base.renamed("a", "B", 201)).names())
        assertEquals(1, merged(base.renamed("a", "A", 200), base.renamed("a", "B", 200)).lists.size)
    }

    @Test
    fun `what is done after seeing the other's change counts, whatever the clocks say`() {
        // The first clock is a day ahead
        val ahead = base.with("Four", now = 1_000_000)
        val seen = base.merge(ahead)
        val removed = seen.withoutTitle("a", url("Four"), 200)
        assertEquals(listOf("One", "Two", "Three"), merged(removed, ahead).titles())
        assertEquals(listOf("One", "Two", "Three", "Four"), merged(removed.with("Four", now = 210), ahead).titles())

        val named = base.renamed("a", "Ahead", 1_000_000)
        assertEquals(listOf("Behind"), merged(base.merge(named).renamed("a", "Behind", 200), named).names())
        val moved = base.moved("a", url("Three"), url("One"), 1_000_000)
        assertEquals(listOf("One", "Two", "Three"), merged(base.merge(moved).moved("a", url("Three"), null, 200), moved).titles())
        assertTrue(merged(base.merge(ahead).without("a", 200), ahead).lists.isEmpty())
    }

    @Test
    fun `sorted by hand on both computers`() {
        val one = base.moved("a", url("Three"), url("One"), 200)
        assertEquals(listOf("Three", "One", "Two"), one.titles())
        assertEquals(listOf("Three", "Two", "One"), merged(one, base.moved("a", url("One"), null, 210)).titles())
        // A title added meanwhile has its place at the end
        assertEquals(listOf("Three", "One", "Two", "Four"), merged(one, base.with("Four", now = 150)).titles())
        // The later one counts for the same title
        assertEquals(listOf("One", "Three", "Two"), merged(one, base.moved("a", url("Three"), url("Two"), 210)).titles())
        assertEquals(base, base.moved("a", url("One"), url("Two"), 200), "it is there already")
        assertEquals(base, base.moved("a", url("Three"), null, 200))
        assertEquals(base, base.moved("a", url("One"), url("One"), 200))
        assertEquals(base, base.moved("a", "unknown", null, 200))
        val alone = OwnLists().created("a", "A", 1).with("One", now = 2)
        assertEquals(alone, alone.moved("a", url("One"), "unknown", 3))
    }

    @Test
    fun `there is always room between two titles`() {
        var lists = base
        // Back and forth into the same gap, far more often than a number can be halved
        repeat(200) { i ->
            val last = lists.titles()!!.last()
            val second = lists.titles()!![1]
            lists = lists.moved("a", url(last), url(second), 200L + i)
            assertEquals(last, lists.titles()!![1])
        }
        // Added at the same place on two computers, and then something in between
        val both = merged(base.with("Four", now = 150), base.with("Five", now = 200))
        assertEquals(listOf("One", "Three", "Four", "Two", "Five"), both.moved("a", url("Two"), url("Five"), 300).titles())
    }

    @Test
    fun `the order of the lists`() {
        val three = base.created("b", "B", 120).created("c", "C", 130)
        val moved = three.listMoved("c", "a", 200)
        assertEquals(listOf("C", "Sunday", "B"), moved.names())
        assertEquals(listOf("C", "Sunday", "B", "D"), merged(moved, three.created("d", "D", 140)).names())
        assertEquals(listOf("C", "B", "Sunday"), merged(moved, three.listMoved("a", null, 210)).names())
    }

    @Test
    fun `deleted and made again`() {
        val gone = base.without("a", 200)
        assertTrue(merged(gone, base).lists.isEmpty())
        // A new one of the same name is another list
        val again = gone.created("b", "Sunday", 300).with("New", now = 301, id = "b")
        val both = merged(again, base)
        assertEquals(listOf("Sunday"), both.names())
        assertEquals(listOf("New"), both.titles("b"))
    }

    @Test
    fun `deleted on one computer and changed on the other`() {
        val gone = base.without("a", 200)
        // After it was deleted, so somebody wants it. With all that was in it
        assertEquals(listOf("One", "Two", "Three", "Four"), merged(gone, base.with("Four", now = 210)).titles())
        assertTrue(merged(gone, base.with("Four", now = 190)).lists.isEmpty())
    }

    @Test
    fun `taking it back`() {
        val list = base.list("a")!!
        val back = base.without("a", 200).restored(list, 210)
        assertEquals(base.titles(), back.titles())
        // The other computer already heard that it was deleted
        assertEquals(base.titles(), merged(back, base.merge(base.without("a", 200))).titles())
        // Back while its clock is behind
        assertEquals(base.titles(), base.without("a", 200).restored(list, 5).titles())

        val title = list.titles[1]
        val without = base.withoutTitle("a", title.media.url, 200)
        val restored = without.titleRestored("a", title, 210)
        assertEquals(base.titles(), restored.titles())
        assertEquals(title.since, restored.list("a")!!.titles[1].since)
        assertEquals(base.titles(), merged(restored, without).titles())
    }

    @Test
    fun `three computers agree in the end`() {
        repeat(60) { seed ->
            val random = Random(seed)
            val computers = MutableList(3) { base }
            var now = 1_000L
            // Clocks that are up to an hour apart
            val clocks = List(3) { random.nextLong(-3_600_000, 3_600_000) }
            repeat(40) {
                now += random.nextLong(1, 100_000)
                val index = random.nextInt(3)
                val time = now + clocks[index] + 10_000_000
                val lists = computers[index]
                val id = listOf("a", "b", "c").random(random)
                val name = "T" + random.nextInt(6)
                computers[index] = when (random.nextInt(9)) {
                    0 -> lists.created(id, "List $id", time)
                    1 -> lists.renamed(id, "Name " + random.nextInt(9), time)
                    2 -> lists.withoutTitle(id, url(name), time)
                    3 -> lists.moved(id, url(name), url("T" + random.nextInt(6)), time)
                    4 -> lists.listMoved(id, null, time)
                    5 -> if (random.nextInt(4) == 0) lists.without(id, time) else lists
                    6 -> lists.merge(computers.random(random))
                    else -> lists.withTitle(id, film(name), time)
                }
            }
            // Each has heard of everybody
            repeat(2) { for (i in 0..2) for (j in 0..2) computers[i] = computers[i].merge(computers[j]) }
            assertEquals(1, computers.distinct().size, "seed $seed")
            assertEquals(1, computers.map { it.hashCode() }.distinct().size)
        }
    }

    @Test
    fun `names in any script, on one line and not too long`() {
        assertEquals("Films du dimanche", OwnLists.cleanName("  Films\n du\t dimanche "))
        assertEquals("", OwnLists.cleanName(" \n "))
        val family = "\uD83D\uDC4D\uD83C\uDFFD"
        assertEquals("周日看的电影 $family", OwnLists.cleanName("周日看的电影　$family"))
        assertEquals("أفلام الجمعة", OwnLists.cleanName("أفلام الجمعة"))
        // Never half an emoji, or a letter without its accent
        val long = OwnLists.cleanName("🍿".repeat(100))
        assertEquals("🍿".repeat(OwnLists.MAX_NAME), long)
        assertEquals("e\u0301".repeat(OwnLists.MAX_NAME), OwnLists.cleanName("e\u0301".repeat(100)))
        assertEquals("x".repeat(OwnLists.MAX_NAME), OwnLists.cutName("x".repeat(OwnLists.MAX_NAME)))

        assertEquals("a", base.named(" sunday ")?.id)
        assertEquals("b", base.created("b", "Été", 200).named("E\u0301TE\u0301")?.id)
        assertNull(base.named("Monday"))
        assertEquals(base, base.created("b", "  ", 200))
        assertEquals(base, base.renamed("a", "", 200))
    }

    @Test
    fun `the limits stop adding and never drop anything`() {
        val names = (1..OwnLists.MAX_TITLES + 5).map { "T$it" }.toTypedArray()
        val full = OwnLists().created("a", "A", 1).with(*names, now = 2)
        assertEquals(OwnLists.MAX_TITLES, full.titles()!!.size)
        assertTrue(full.list("a")!!.isFull)
        assertEquals(OwnLists.MAX_TITLES + 1, full.merge(OwnLists().created("a", "A", 1).with("Other", now = 2)).titles()!!.size)

        val lists = (1..60).fold(OwnLists()) { all, i -> all.created("l$i", "L$i", i.toLong()) }
        assertEquals(OwnLists.MAX_LISTS, lists.lists.size)
        assertEquals(OwnLists.MAX_LISTS + 3, merged(lists, base.created("b", "B", 5).created("c", "C", 5)).lists.size)
        // What was removed is not remembered forever
        val emptied = names.fold(full) { all, name -> all.withoutTitle("a", url(name), 10) }
        assertEquals(OwnLists.MAX_REMOVED, emptied.list("a")!!.removed.size)
    }

    @Test
    fun `the three ways to sort`() {
        val lists = OwnLists().created("a", "A", 1).with("Zoo", now = 5).with("Été", now = 9).with("eau", now = 7).with("Fin", now = 6)
        fun shown(sort: ListSort) = lists.sorted("a", sort, 20).list("a")!!.shown("fr").map { it.name }
        assertEquals(listOf("Zoo", "Été", "eau", "Fin"), shown(ListSort.Hand))
        assertEquals(listOf("Été", "eau", "Fin", "Zoo"), shown(ListSort.Added))
        assertEquals(listOf("eau", "Été", "Fin", "Zoo"), shown(ListSort.Name))
    }

    @Test
    fun `where a dragged card goes`() {
        // Two rows, the first one with a taller card
        val cards = mapOf("a" to Rect(0f, 0f, 100f, 200f), "b" to Rect(100f, 0f, 200f, 230f), "c" to Rect(0f, 230f, 100f, 430f))
        val keys = listOf("a", "b", "c", "below")
        fun before(x: Float, y: Float) = DropPlace.at(Offset(x, y), cards)!!.before(keys)
        assertEquals("a", before(10f, 100f))
        assertEquals("b", before(60f, 100f))
        assertEquals("b", before(140f, 10f))
        assertEquals("c", before(900f, 100f), "right of the first row")
        assertEquals("c", before(-50f, 250f))
        assertEquals("below", before(90f, 900f), "under all that is on screen")
        assertNull(DropPlace.at(Offset(90f, 900f), cards)!!.before(listOf("a", "b", "c")), "the end")
        assertNull(DropPlace.at(Offset.Zero, emptyMap()))
    }

    @Test
    fun `back closes what is asked before it leaves the page`() {
        val navigator = Navigator()
        navigator.push(Route.OwnList("a"))
        navigator.ownListDialog = OwnListDialog.Pick("a")
        assertTrue(navigator.back())
        assertNull(navigator.ownListDialog)
        assertEquals<Route?>(Route.OwnList("a"), navigator.current)
        assertTrue(navigator.back())
        assertNull(navigator.current)
    }

    // With the rest of the app

    private object NoSecrets : SecretStore {
        override val name = "none"
        override fun get(key: String): String? = null
        override fun set(key: String, value: String) = Unit
        override fun remove(key: String) = Unit
    }

    private fun store(name: String) = AppStore(File(dir, name).apply { mkdirs() }, { NoSecrets }, true, pinRounds = 10)

    /** As an earlier version writes it, that ignores what it does not know */
    private fun SyncFile.fromOlderVersion(): SyncFile {
        val root = toJson()
        root.remove("ownLists")
        root["profiles"].forEach { (it["library"] as ObjectNode).remove("ownLists") }
        return SyncFile.read(root)
    }

    @Test
    fun `lists sync with the profile they are in, and an older version does not delete them`() {
        val one = store("one")
        val kid = one.profiles.create(Profile("", "Kid"))
        one.active.updateOwnLists { created("a", "Sunday", it).withTitle("a", film("One"), it) }
        one.data(kid.id)!!.updateOwnLists { created("k", "Cartoons", it) }

        val two = store("two")
        two.merge(SyncFile.read(mapper.readTree(one.syncFile("One").toJson().toString())))
        assertEquals(one.active.ownLists.value, two.active.ownLists.value)
        assertEquals(listOf("Cartoons"), two.data(kid.id)!!.ownLists.value.names())

        one.merge(two.syncFile("Two").fromOlderVersion())
        two.merge(one.syncFile("One").fromOlderVersion())
        assertEquals(listOf("One"), one.active.ownLists.value.titles())
        assertEquals(listOf("One"), two.active.ownLists.value.titles())

        // A changed list has to be written for the others
        val before = one.syncFile("One").contentHash()
        assertEquals(before, one.syncFile("One").contentHash())
        one.active.updateOwnLists { renamed("a", "Monday", it) }
        assertFalse(before == one.syncFile("One").contentHash())

        // They are there after a restart
        JsonFileStore.flushAll()
        assertEquals(one.active.ownLists.value, store("one").active.ownLists.value)
    }

    @Test
    fun `through the storage away from home`() {
        val one = store("one")
        val secret = MediaEntry("Private", "https://user:pass@example.com/film", "Site")
        val withPoster = film("One").copy(posterUrl = "https://example.com/p.jpg?token=abc")
        one.active.updateOwnLists { created("a", "Sunday", it).withTitle("a", withPoster, it).withTitle("a", secret, it).withTitle("a", film("Two"), it) }
        // The storage's clock is an hour ahead
        val hour = 3_600_000L
        val bytes = AwayFile(one.syncFile("One").cleaned().toStorage(hour)).write()
        assertFalse("pass" in String(bytes) || "token" in String(bytes))
        val arrived = AwayFile.read(bytes).file
        assertEquals(one.active.ownLists.value.list("a")!!.at + hour, arrived.main.ownLists.list("a")!!.at)

        val two = store("two")
        two.merge(arrived.fromStorage(hour, System.currentTimeMillis()))
        assertEquals(listOf("One", "Two"), two.active.ownLists.value.titles())
        two.active.updateOwnLists { withoutTitle("a", url("Two"), it) }
        one.merge(AwayFile.read(AwayFile(two.syncFile("Two").cleaned().toStorage(hour)).write()).file.fromStorage(hour, System.currentTimeMillis()))
        // The one that could not travel is still here, and so is the poster
        assertEquals(listOf("One", "Private"), one.active.ownLists.value.titles())
        assertEquals(withPoster, one.active.ownLists.value.list("a")!!.titles.first().media)
    }

    @Test
    fun `a backup brings them back for good`() {
        val one = store("one")
        val two = store("two")
        one.active.updateOwnLists { created("a", "Sunday", it).withTitle("a", film("One"), it).withTitle("a", film("Two"), it).created("b", "B", it) }
        val backup = File(dir, "backup.json").also(one::exportBackup)
        one.active.updateOwnLists { withoutTitle("a", url("One"), it).renamed("a", "Changed", it).without("b", it).created("c", "Later", it) }
        two.merge(one.syncFile("One"))

        one.restoreBackup(backup)
        assertEquals(listOf("Sunday", "B"), one.active.ownLists.value.names())
        assertEquals(listOf("One", "Two"), one.active.ownLists.value.titles())
        // Nor does the other computer delete them again
        one.merge(two.syncFile("Two"))
        two.merge(one.syncFile("One"))
        assertEquals(one.active.ownLists.value, two.active.ownLists.value)
        assertEquals(listOf("One", "Two"), two.active.ownLists.value.titles())
        assertEquals(setOf("Sunday", "B", "Later"), two.active.ownLists.value.names().toSet())

        // One from before there were lists leaves them as they are
        val old = (mapper.readTree(backup) as ObjectNode).apply { remove("ownLists") }
        mapper.writeValue(backup, old)
        one.restoreBackup(backup)
        assertEquals(3, one.active.ownLists.value.lists.size)
    }

    // Picking

    @Test
    fun `what was watched is not picked`() {
        val names = listOf("New", "Seen", "Half", "Logged", "Rated", "Elsewhere", "Done", "Dropped", "Show", "Finished show")
        val titles = names.map { name -> film(name).let { if ("how" in name) it.copy(type = TvType.TvSeries) else it } }
        fun progress(name: String, episode: String? = null) = WatchProgress(titles.first { it.name == name }, episode, "data:$name")
        fun LoggedTitle(name: String) = LoggedTitle.of(titles.first { it.name == name }, "how" !in name)
        val today = LocalDate.of(2026, 5, 1)
        val log = WatchLog().add("d", today, LoggedTitle("Logged"), 5, "", 1).add("d", today, LoggedTitle("Show"), 5, "1x1", 1)
            .add("d", today, LoggedTitle("Finished show"), 5, "1x1", 1).add("e", today, LoggedTitle("Finished show"), 5, "1x2", 1)
        val watched = WatchedTitles(
            history = listOf(progress("Seen"), progress("Half"), progress("Show", "Episode 1")),
            positions = mapOf("data:Seen" to Position(95, 100), "data:Half" to Position(50, 100), "data:Show" to Position(100, 100)),
            watchLists = mapOf(url("Done") to WatchList.Completed, url("Dropped") to WatchList.Dropped),
            log = log,
            ratings = listOf(Rating(film("Rated"), 4f)),
            imported = listOf(ImportedRating("Elsewhere")),
            episodeCounts = mapOf(url("Show") to 8, url("Finished show") to 2),
        )
        assertEquals(listOf("New", "Half", "Show"), watched.toWatch(titles).map { it.name })
        // The same film from another extension
        assertTrue(watched.has(MediaEntry("Seen", "https://other.example/1", "Other", type = TvType.Movie)))
    }

    @Test
    fun `each title has its turn`() {
        val titles = listOf("A", "B", "C").map(::film)
        val random = Random(1)
        val picked = ArrayList<String>()
        repeat(3) { picked += assertNotNull(OwnListPicks.pick(titles, picked, random)).url }
        assertEquals(3, picked.toSet().size)
        repeat(20) {
            val next = OwnListPicks.pick(titles, picked, random)!!.url
            assertFalse(next == picked.last(), "not the same one twice in a row")
            picked += next
        }
        assertNull(OwnListPicks.pick(emptyList()))
        assertEquals(titles[0], OwnListPicks.pick(titles.take(1), listOf(titles[0].url)))
    }

    @Test
    fun `the titles of a list for whatever else chooses`() {
        val library = store("one").active
        library.updateOwnLists { created("a", "Sunday", it).withTitle("a", film("One"), it).withTitle("a", film("Two"), it) }
        library.setWatchList(film("One"), WatchList.Completed)
        assertEquals(listOf("Two"), OwnListPicks.toWatch(library, "a").map { it.name })
        assertEquals(emptyList(), OwnListPicks.toWatch(library, "gone"))
    }
}
