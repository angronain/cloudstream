package com.lagradost.cloudstream4.desktop

import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream4.desktop.data.AppStore
import com.lagradost.cloudstream4.desktop.data.Favourites
import com.lagradost.cloudstream4.desktop.data.Genre
import com.lagradost.cloudstream4.desktop.data.JsonFileStore
import com.lagradost.cloudstream4.desktop.data.LoggedTitle
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.data.Profile
import com.lagradost.cloudstream4.desktop.data.SecretStore
import com.lagradost.cloudstream4.desktop.data.SyncFile
import com.lagradost.cloudstream4.desktop.data.SyncSnapshot
import com.lagradost.cloudstream4.desktop.data.TitleFacts
import com.lagradost.cloudstream4.desktop.data.WatchCounter
import com.lagradost.cloudstream4.desktop.data.WatchLog
import com.lagradost.cloudstream4.desktop.data.WatchSession
import com.lagradost.cloudstream4.desktop.data.WatchStatistics
import com.lagradost.cloudstream4.desktop.data.WatchStats
import com.lagradost.cloudstream4.desktop.data.YearlyRecap
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WatchLogTest {
    init {
        TestHome.use()
    }

    private val minute = 60_000L
    private val hour = 60 * minute
    private val utc = ZoneId.of("UTC")
    private fun day(text: String) = LocalDate.parse(text)
    private fun millis(text: String) = Instant.parse(text).toEpochMilli()

    private fun film(name: String, year: Int? = null, site: String = "site") = LoggedTitle(name, "https://$site.example/$name", site, TvType.Movie, true, year = year)
    private fun show(name: String, site: String = "site") = LoggedTitle(name, "https://$site.example/$name", site, TvType.TvSeries, false)

    private fun WatchLog.watch(title: LoggedTitle, on: String, ms: Long, done: String? = null, device: String = "a", now: Long = millis("${on}T12:00:00Z")) =
        add(device, day(on), title, ms, done, now)

    private fun WatchLog.stats(year: Int? = null, today: String = "2027-12-31", keyOf: (String) -> String? = { null }): WatchStats =
        WatchStatistics.of(this, year, day(today), utc, keyOf)

    /** A player whose clock is looked at once a second */
    private inner class Playing(val lengthMs: Long, var positionMs: Long = 0, val zone: ZoneId = utc, var clock: Long = millis("2027-03-10T20:00:00Z")) {
        val counter = WatchCounter()
        var ticks = 5_000_000L
        var counted = 0L
        var finished = 0
        val session = WatchSession(film("Film"), "")

        fun look(playing: Boolean = true, rate: Float = 1f) {
            val tick = counter.tick(ticks, positionMs, lengthMs, playing, rate)
            counted += tick.watchedMs
            if (tick.finished) finished++
            session.tick(ticks, Instant.ofEpochMilli(clock).atZone(zone).toLocalDate(), positionMs, lengthMs, playing, rate)
        }

        init {
            look()
        }

        fun play(ms: Long, rate: Float = 1f) = repeat((ms / 1000).toInt()) {
            ticks += 1000
            clock += 1000
            positionMs += (1000 * rate).toLong()
            look(rate = rate)
        }

        fun wait(ms: Long, playing: Boolean) = repeat((ms / 1000).toInt()) {
            ticks += 1000
            clock += 1000
            look(playing)
        }
    }

    // Counting

    @Test
    fun `playing counts, pausing and loading do not`() {
        val player = Playing(2 * hour)
        player.play(10 * minute)
        player.wait(30 * minute, playing = false)
        player.play(5 * minute)
        // VLC goes on saying it plays while a stream hangs
        player.wait(5 * minute, playing = true)
        player.play(5 * minute)
        assertEquals(20.0, player.counted / 60_000.0, 0.2)
        assertEquals(0, player.finished)
    }

    @Test
    fun `seeking is not watching`() {
        val player = Playing(2 * hour)
        player.play(minute)
        repeat(30) {
            player.positionMs += 3 * minute
            player.play(2000)
        }
        // The second a jump is in is left out with it
        assertEquals(1.5, player.counted / 60_000.0, 0.1)
        // Jumped through to the end credits
        player.positionMs = 2 * hour - minute
        player.play(minute)
        assertEquals(0, player.finished)
        // And back to the start to really watch it
        player.positionMs = 0
        player.play(2 * hour - 5 * minute)
        assertEquals(1, player.finished)
    }

    @Test
    fun `at double speed half the time was spent, and it was watched to its end`() {
        val player = Playing(40 * minute)
        player.play(20 * minute, rate = 2f)
        assertEquals(20 * minute, player.counted)
        assertEquals(1, player.finished)
    }

    @Test
    fun `a TV that tells its place every few seconds counts the same`() {
        val player = Playing(hour)
        repeat(120) {
            repeat(4) { player.ticks += 1000; player.look() }
            player.ticks += 1000
            player.positionMs += 5000
            player.look()
        }
        assertEquals(10 * minute, player.counted)
    }

    @Test
    fun `an episode resumed near its end is finished, its credits alone do not finish it again`() {
        val rest = Playing(hour, positionMs = 45 * minute)
        rest.play(12 * minute)
        assertEquals(1, rest.finished)
        val credits = Playing(hour, positionMs = 56 * minute)
        credits.play(4 * minute)
        assertEquals(0, credits.finished)
        assertEquals(4 * minute, credits.counted)
    }

    @Test
    fun `a live stream without a length counts its time and never ends`() {
        val player = Playing(0)
        player.play(hour)
        assertEquals(hour, player.counted)
        assertEquals(0, player.finished)
    }

    @Test
    fun `midnight splits a film between two days, by the calendar of where it is watched`() {
        // 23:30 in Paris is still the afternoon in New York
        val start = millis("2027-03-10T22:30:00Z")
        val paris = Playing(2 * hour, zone = ZoneId.of("Europe/Paris"), clock = start).apply { play(2 * hour) }
        val log = paris.session.save(WatchLog(), "a", start)
        val days = log.devices.getValue("a").days
        assertEquals(setOf(day("2027-03-10").toEpochDay(), day("2027-03-11").toEpochDay()), days.keys)
        assertEquals(30.0, days.getValue(day("2027-03-10").toEpochDay()).values.single().ms / 60_000.0, 0.1)
        assertEquals(90.0, days.getValue(day("2027-03-11").toEpochDay()).values.single().ms / 60_000.0, 0.1)
        // Finished once, on the day it ended
        assertEquals(1, log.stats().films)
        assertEquals(emptySet(), days.getValue(day("2027-03-10").toEpochDay()).values.single().done)

        val newYork = Playing(2 * hour, zone = ZoneId.of("America/New_York"), clock = start).apply { play(2 * hour) }
        assertEquals(setOf(day("2027-03-10").toEpochDay()), newYork.session.save(WatchLog(), "a", start).devices.getValue("a").days.keys)
    }

    @Test
    fun `new year's eve counts for both years`() {
        val eve = Playing(2 * hour, clock = millis("2027-12-31T23:00:00Z")).apply { play(2 * hour) }
        val log = eve.session.save(WatchLog(), "a", eve.clock)
        assertEquals(1.0, log.stats(2027).ms / 3_600_000.0, 0.01)
        assertEquals(1.0, log.stats(2028, "2028-01-02").ms / 3_600_000.0, 0.01)
        assertEquals(0 to 1, log.stats(2027).films to log.stats(2028, "2028-01-02").films)
        assertEquals(listOf(2028, 2027), WatchStatistics.years(log))
    }

    @Test
    fun `a clock that is set back or forward moves the day and never the time watched`() {
        val player = Playing(3 * hour)
        player.play(hour)
        player.clock -= 40L * 24 * hour
        player.play(hour)
        player.clock += 80L * 24 * hour
        player.play(30 * minute)
        val log = player.session.save(WatchLog(), "a", player.clock)
        assertEquals(150.0, log.stats().ms / 60_000.0, 0.1)
        assertEquals(3, log.devices.getValue("a").days.size)
        assertTrue(log.devices.getValue("a").days.values.all { titles -> titles.values.all { it.ms > 0 } })
    }

    @Test
    fun `after a clock was set back, what was deleted stays so and what is watched counts`() {
        val log = WatchLog().watch(film("Film"), "2027-05-02", hour).clear(millis("2027-05-02T13:00:00Z"))
            .watch(film("Film"), "2027-05-01", 10 * minute)
        assertEquals(10 * minute, log.merge(log.copy(recapSeen = 1)).stats().ms)
    }

    @Test
    fun `what was saved is not saved again`() {
        val player = Playing(hour)
        player.play(10 * minute)
        var log = player.session.save(WatchLog(), "a", player.clock)
        assertTrue(player.session.isEmpty)
        assertEquals(log, player.session.save(log, "a", player.clock))
        player.play(50 * minute)
        log = player.session.save(log, "a", player.clock)
        assertEquals(hour, log.stats().ms)
        assertEquals(1, log.stats().films)
    }

    // Adding up

    @Test
    fun `watching something again shows apart from what is new`() {
        val log = WatchLog()
            .watch(show("Show"), "2027-01-01", hour, "1x1").watch(show("Show"), "2027-01-01", hour, "1x2")
            .watch(show("Show"), "2027-06-01", hour, "1x1")
            .watch(film("Film"), "2027-02-01", 2 * hour, "").watch(film("Film"), "2027-09-01", 2 * hour, "").watch(film("Film"), "2027-09-02", 2 * hour, "")
        val stats = log.stats(2027)
        assertEquals(listOf(1, 2, 3), listOf(stats.films, stats.episodes, stats.again))
        assertEquals(9 * hour, stats.ms)
        assertEquals(listOf("Film" to 6 * hour, "Show" to 3 * hour), stats.titles.map { it.title.name to it.ms })
        assertEquals(2, stats.titles.last().episodes)
    }

    @Test
    fun `the same title from two extensions is one, another of its name is not`() {
        val one = film("Dune", 2021, "one")
        val two = film("Dune: Part One", 2021, "two")
        val old = film("Dune", 1984, "one").copy(url = "https://one.example/old")
        val log = WatchLog().watch(one, "2027-01-01", hour, "").watch(two, "2027-01-02", hour, "").watch(old, "2027-01-03", hour, "")
        assertEquals(3, log.stats().films)
        val keys = mapOf(WatchLog.titleId(one.url) to "movie:438631", WatchLog.titleId(two.url) to "movie:438631")
        val stats = log.stats(keyOf = keys::get)
        assertEquals(2 to 1, stats.films to stats.again)
        assertEquals(listOf(2 * hour, hour), stats.titles.map { it.ms })
        // By name when TMDB knows neither
        val shows = WatchLog().watch(show("Some Show", "one"), "2027-01-01", hour, "1x1").watch(show("Some show!", "two"), "2027-01-02", hour, "1x2")
        assertEquals(2, shows.stats().titles.single().episodes)
    }

    @Test
    fun `months before it began to count are not months without watching`() {
        val log = WatchLog().watch(film("Film"), "2027-03-20", hour).watch(film("Film"), "2027-05-01", 2 * hour)
        val stats = log.stats(2027, "2027-06-10")
        assertEquals(day("2027-03-20"), stats.since)
        assertEquals(listOf(false, false, true, true, true, true, false), stats.bars.take(7).map { it.counted })
        assertEquals(listOf(hour, 0L, 2 * hour), stats.bars.subList(2, 5).map { it.ms })
        assertEquals(listOf(2027 to 3 * hour), log.stats().bars.map { it.year to it.ms })
        assertNull(WatchLog().stats().since)
    }

    @Test
    fun `a streak is days in a row, a short look at something is none`() {
        var log = WatchLog()
        listOf("2027-02-27", "2027-02-28", "2027-03-01", "2027-03-02", "2027-03-04", "2027-03-05").forEach { log = log.watch(film("Film"), it, hour) }
        assertEquals(4 to 6, log.stats().let { it.streak to it.days })
        log = log.watch(film("Film"), "2027-03-03", 2 * minute)
        assertEquals(4, log.stats().streak)
        // On the other computer that day
        log = log.watch(film("Film"), "2027-03-03", 4 * minute, device = "b")
        assertEquals(7, log.stats().streak)
        assertEquals(0, WatchLog().stats().streak)
    }

    @Test
    fun `favourites come from the titles something is known about`() {
        val log = WatchLog().watch(film("A"), "2027-01-01", 3 * hour).watch(film("B"), "2027-01-01", hour).watch(show("C"), "2027-01-01", 2 * hour).watch(show("D"), "2027-01-01", 9 * hour)
        fun id(title: LoggedTitle) = WatchLog.titleId(title.url)
        val favourites = Favourites(log.stats().titles, mapOf(
            id(film("A")) to TitleFacts("movie:1", listOf(28, 12, 18), "en", listOf("Ann", "Bob"), listOf("Dora")),
            id(film("B")) to TitleFacts("movie:2", listOf(18), "ja", listOf("Ann"), listOf("Dora")),
            id(show("C")) to TitleFacts("tv:1", listOf(18), "ja", listOf("Bob", "Cid"), emptyList()),
            id(show("D")) to TitleFacts(null),
        ))
        assertEquals(3, favourites.found)
        // Two of its ids are the same genre, that is not twice the time
        assertEquals(listOf(Genre.Drama to 6 * hour, Genre.Action to 3 * hour), favourites.genres.map { it.what to it.ms })
        assertEquals(setOf("en" to 3 * hour, "ja" to 3 * hour), favourites.languages.map { it.what to it.ms }.toSet())
        assertEquals(listOf("Bob", "Ann"), favourites.actors.map { it.what })
        assertEquals(listOf("Dora"), favourites.makers.map { it.what })
        assertEquals(listOf("Japonais", "日语", "Cantonese"), listOf(Favourites.languageName("ja", "fr"), Favourites.languageName("ja", "zh"), Favourites.languageName("cn", "en")))
    }

    // Two computers

    @Test
    fun `what two computers watched adds up, however often they sync`() {
        val a = WatchLog().watch(film("Film"), "2027-01-01", hour, device = "a").watch(show("Show"), "2027-01-02", hour, "1x1", "a")
        val b = WatchLog().watch(film("Film"), "2027-01-01", 30 * minute, "", "b").watch(show("Show"), "2027-01-02", hour, "1x1", "b")
        val both = a.merge(b)
        assertEquals(both, b.merge(a))
        assertEquals(both, both.merge(a).merge(b).merge(both))
        assertEquals(3 * hour + 30 * minute, both.stats().ms)
        assertEquals(1 to 1, both.stats().let { it.films to it.episodes })
        // An old copy of its own log comes back from the other one, and more was watched meanwhile
        val more = both.watch(film("Film"), "2027-01-01", 5 * minute, device = "a")
        assertEquals(more, more.merge(both))
        assertEquals(more, both.merge(more))
    }

    @Test
    fun `what is deleted on one computer is deleted on the other, and can be watched again`() {
        val both = WatchLog().watch(film("Film"), "2027-01-01", hour, "", "a").watch(film("Other"), "2027-01-01", hour, "", "b")
        val without = both.remove(listOf(WatchLog.titleId(film("Film").url)), millis("2027-01-03T00:00:00Z"))
        assertEquals(listOf("Other"), both.merge(without).stats().titles.map { it.title.name })
        assertEquals(both.merge(without), without.merge(both))
        val again = without.watch(film("Film"), "2027-01-04", 10 * minute, device = "a")
        assertEquals(70 * minute, both.merge(again).stats().ms)
        // Later on the very same day
        val sameDay = both.remove(listOf(WatchLog.titleId(film("Film").url)), millis("2027-01-01T13:00:00Z"))
            .watch(film("Film"), "2027-01-01", 5 * minute, device = "a", now = millis("2027-01-01T14:00:00Z"))
        assertEquals(65 * minute, both.merge(sameDay).stats().ms)

        val cleared = both.copy(before = 12).clear(millis("2027-01-05T00:00:00Z"))
        val merged = both.copy(before = 12).merge(cleared)
        assertEquals(0L to 0, merged.stats().ms to merged.before)
        assertEquals(day("2027-01-05"), merged.stats().since)
        assertEquals(emptyMap(), merged.titles)
    }

    @Test
    fun `years of watching stay small, and merging an old copy changes nothing`() {
        var log = WatchLog()
        val old = ArrayList<WatchLog>()
        val first = day("2020-01-01")
        for (i in 0 until 365 * 5) {
            val on = first.plusDays(i.toLong())
            repeat(4) { log = log.watch(show("Show ${i / 20 * 4 + it}"), on.toString(), hour, "1x$i") }
            if (i == 700 || i == 1500) old += log
        }
        val total = 365L * 5 * 4 * hour
        val a = log.devices.getValue("a")
        assertTrue(a.size <= WatchLog.MAX_ENTRIES, "${a.size} entries")
        assertEquals(total, log.stats().ms)
        assertEquals(365 * hour * 4, log.stats(2021).ms)
        assertEquals(365 * 5, log.stats().titles.sumOf { it.episodes } / 4)
        // The last year still has its days, the first only its months
        assertEquals(null to 364, log.stats(2020).streak to log.stats(2024).streak)
        val bytes = mapper.writeValueAsBytes(log).size
        assertTrue(bytes < 1_000_000, "$bytes bytes")
        assertEquals(log, mapper.readValue<WatchLog>(mapper.writeValueAsString(log)))
        old.forEach {
            assertEquals(total, log.merge(it).stats().ms)
            assertEquals(total, it.merge(log).stats().ms)
        }
    }

    // In a profile

    private class NoSecrets : SecretStore {
        override val name = "none"
        override fun get(key: String): String? = null
        override fun set(key: String, value: String) = Unit
        override fun remove(key: String) = Unit
    }

    @Test
    fun `each profile has its own, saved, synced and backed up like the rest`() {
        val dir = Files.createTempDirectory("watchlog").toFile()
        try {
            fun computer(name: String) = AppStore(File(dir, name).apply { mkdirs() }, { NoSecrets() }, true, pinRounds = 10)
            val a = computer("a")
            val b = computer("b")
            fun watch(store: AppStore, title: LoggedTitle, done: String?) = store.active.updateWatchLog { it.watch(title, "2027-01-01", hour, done, store.deviceId) }
            // Finished long ago, nobody knows when
            a.active.markWatched("old", 1000)
            watch(a, film("Film"), "")
            watch(b, show("Show"), "1x1")
            val kid = a.profiles.create(Profile("", "Kid"))
            assertEquals(WatchLog(), a.data(kid.id)!!.watchLog.value)

            a.merge(b.syncFile("B"))
            b.merge(a.syncFile("A"))
            a.merge(b.syncFile("B"))
            listOf(a, b).forEach {
                val stats = it.data(Profile.MAIN)!!.watchLog.value.stats()
                assertEquals(Triple(2 * hour, 1, 1), Triple(stats.ms, stats.films, stats.episodes))
            }
            assertEquals(1, b.active.watchLog.value.before)
            JsonFileStore.flushAll()
            assertEquals(a.active.watchLog.value, computer("a").active.watchLog.value)

            val backup = File(dir, "backup.json")
            a.exportBackup(backup)
            val c = computer("c")
            c.restoreBackup(backup)
            assertEquals(a.active.watchLog.value, c.active.watchLog.value)

            // A version before the statistics leaves them alone, and reads the new files
            a.merge(SyncFile(SyncSnapshot("old", "Old", 1)))
            assertEquals(2 * hour, a.active.watchLog.value.stats().ms)
            // Clearing the history tidies up Home, what was watched stays watched
            a.active.clearHistory()
            assertEquals(2 * hour, a.active.watchLog.value.stats().ms)
        } finally {
            dir.deleteRecursively()
        }
    }

    // The recap

    @Test
    fun `the recap is offered in December and January, once and only for a year with something in it`() {
        val log = WatchLog().watch(film("Film"), "2027-04-01", 6 * hour).watch(film("Film"), "2026-04-01", hour)
        fun offered(on: String, log: WatchLog, isOn: Boolean = true) = YearlyRecap.toOffer(log, day(on), isOn)
        assertNull(offered("2027-11-30", log))
        assertEquals(2027, offered("2027-12-01", log))
        assertEquals(2027, offered("2028-01-31", log))
        assertNull(offered("2028-02-01", log))
        assertNull(offered("2027-01-15", log), "one hour is no year")
        assertNull(offered("2027-12-01", log, isOn = false))
        // Put away on the other computer
        assertNull(offered("2028-01-02", log.merge(WatchLog(recapSeen = 2027))))
        assertFalse(YearlyRecap.toOffer(log.copy(recapSeen = 2026), day("2027-12-24"), true) == null)
    }

    @Test
    fun `episodes are the same ones from any extension`() {
        assertEquals("2x5", WatchLog.episodeKey("one", 2, 5, false))
        assertEquals("1x5", WatchLog.episodeKey("two", null, 5, false))
        assertEquals("", WatchLog.episodeKey("film", null, null, true))
        assertEquals(8, WatchLog.episodeKey("special", null, null, false).length)
        val media = MediaEntry("Film", "u", "s", "p".repeat(900))
        assertNull(LoggedTitle.of(media, true).posterUrl)
    }
}
