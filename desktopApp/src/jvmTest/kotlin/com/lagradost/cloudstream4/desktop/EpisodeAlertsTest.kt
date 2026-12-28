package com.lagradost.cloudstream4.desktop

import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.EpisodeCheck
import com.lagradost.cloudstream4.desktop.notify.AppNotification
import com.lagradost.cloudstream4.desktop.notify.EpisodeAlert
import com.lagradost.cloudstream4.desktop.notify.EpisodeAlerts
import com.lagradost.cloudstream4.desktop.notify.LinuxNotifications
import com.lagradost.cloudstream4.desktop.notify.MacNotifications
import com.lagradost.cloudstream4.desktop.notify.SeenEpisodes
import com.lagradost.cloudstream4.desktop.ui.NewEpisodes
import com.lagradost.cloudstream4.desktop.data.AppDirs
import com.lagradost.cloudstream4.desktop.data.OperatingSystem
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EpisodeAlertsTest {
    private var language = ""

    @BeforeTest
    fun english() {
        language = AppData.settings.value.language
        AppData.updateSettings { it.copy(language = "en") }
    }

    @AfterTest
    fun restore() = AppData.updateSettings { it.copy(language = language) }

    /** What each check of a show in turn notifies about, saved in between like the app does */
    private fun checks(vararg seen: SeenEpisodes, first: EpisodeCheck? = null, watchedAt: Long = 0): List<Int> {
        var saved = first
        return seen.map {
            EpisodeAlerts.newEpisodes(saved, it, watchedAt).also { _ ->
                saved = EpisodeCheck(it.count, alertedCount = EpisodeAlerts.alertedCount(saved, it), dub = it.dub ?: saved?.dub)
            }
        }
    }

    private fun counts(vararg counts: Int) = checks(*counts.map { SeenEpisodes(it) }.toTypedArray())

    @Test
    fun theFirstCheckOfAShowIsSilent() = assertEquals(listOf(0, 0), counts(24, 24))

    @Test
    fun eachEpisodeIsAnnouncedOnce() = assertEquals(listOf(0, 2, 0, 1, 0), counts(10, 12, 12, 13, 13))

    @Test
    fun episodesThatDisappearForADayAreNotNewAgain() {
        assertEquals(listOf(0, 0, 0, 0, 1), counts(10, 8, 10, 10, 11))
        // A site that answers with an empty list, even the first time
        assertEquals(listOf(0, 0, 0), counts(10, 0, 10))
        assertEquals(listOf(0, 0, 1), counts(0, 10, 11))
    }

    @Test
    fun anotherDubStartsOver() {
        val sub = SeenEpisodes(12, "Subbed")
        val dub = SeenEpisodes(8, "Dubbed")
        assertEquals(listOf(0, 0, 1, 0, 1), checks(sub, dub, dub.copy(count = 9), sub, sub.copy(count = 13)))
        // Watching the dub with fewer episodes, then the other again
        assertEquals(listOf(0, 0), checks(dub, sub))
    }

    @Test
    fun checksOfEarlierVersionsAreComparedWith() {
        val saved = mapper.readValue<EpisodeCheck>("""{"count":10,"newCount":2,"checkedAt":5}""")
        assertEquals(EpisodeCheck(10, 2, 5), saved)
        assertEquals(listOf(1), checks(SeenEpisodes(11, "None"), first = saved))
        assertEquals(listOf(0), checks(SeenEpisodes(10, "None"), first = saved))
    }

    @Test
    fun episodesWatchedSinceTheLastCheckAreNotAnnounced() {
        val saved = EpisodeCheck(10, checkedAt = 1_000, alertedCount = 10)
        assertEquals(0, EpisodeAlerts.newEpisodes(saved, SeenEpisodes(11, afterLastWatched = 0), 2_000))
        assertEquals(1, EpisodeAlerts.newEpisodes(saved, SeenEpisodes(12, afterLastWatched = 1), 2_000))
        // Far behind, or watched before the check
        assertEquals(2, EpisodeAlerts.newEpisodes(saved, SeenEpisodes(12, afterLastWatched = 7), 2_000))
        assertEquals(1, EpisodeAlerts.newEpisodes(saved, SeenEpisodes(11, afterLastWatched = 0), 500))
        assertEquals(1, EpisodeAlerts.newEpisodes(saved, SeenEpisodes(11), 2_000))
    }

    @Test
    fun theSavedCheckKeepsHomesCountAsItWas() {
        val url = "https://example.com/alerts-test"
        AppData.library.recordEpisodeCount(url, SeenEpisodes(10, "None"))
        AppData.library.recordEpisodeCount(url, SeenEpisodes(12, "None"))
        AppData.library.recordEpisodeCount(url, SeenEpisodes(11, "None"))
        val saved = AppData.episodeChecks.value.getValue(url)
        assertEquals(listOf(11, 2, 12), listOf(saved.count, saved.newCount, saved.alertedCount))
        AppData.clearNewEpisodes(url)
        assertEquals(12, AppData.episodeChecks.value.getValue(url).alertedCount)
    }

    private fun alert(name: String, count: Int = 1) = EpisodeAlert("url/$name", name, count)

    @Test
    fun aFewShowsGetOneNotificationEach() {
        assertEquals(emptyList(), EpisodeAlerts.notifications(listOf(alert("A", 0))))
        assertEquals(
            listOf(AppNotification("episodes:url/A", "A", "2 new episodes", "url/A"), AppNotification("episodes:url/B", "B", "1 new episode", "url/B")),
            EpisodeAlerts.notifications(listOf(alert("A", 2), alert("Quiet", 0), alert("B"))),
        )
        assertEquals(3, EpisodeAlerts.notifications(listOf(alert("A"), alert("B"), alert("C"))).size)
    }

    @Test
    fun manyShowsShareOne() {
        assertEquals(
            listOf(AppNotification("episodes", "5 shows have new episodes", "A, B, C and 2 more")),
            EpisodeAlerts.notifications(listOf("A", "B", "C", "D", "E").map { alert(it) }),
        )
        AppData.updateSettings { it.copy(language = "fr") }
        assertEquals("4 séries ont de nouveaux épisodes", EpisodeAlerts.notifications(listOf("A", "B", "C", "D").map { alert(it) }).single().title)
    }

    @Test
    fun aShowWatchedOnTwoExtensionsIsAnnouncedOnce() {
        val same = listOf(EpisodeAlert("one", "Show", 1), EpisodeAlert("two", "show ", 2))
        assertEquals(listOf(AppNotification("episodes:one", "Show", "2 new episodes", "one")), EpisodeAlerts.notifications(same))
    }

    @Test
    fun checksAreDueByTheClock() {
        val hour = 60L * 60 * 1000
        val now = 1_000 * hour
        assertTrue(NewEpisodes.isDue(now, 0, 0))
        assertFalse(NewEpisodes.isDue(now, now - 19 * hour, 0))
        assertTrue(NewEpisodes.isDue(now, now - 20 * hour, 0))
        // Nothing loaded a moment ago, as without internet
        assertFalse(NewEpisodes.isDue(now, now - 30 * hour, now - hour / 2))
        assertTrue(NewEpisodes.isDue(now, now - 30 * hour, now - hour))
        // The clock was set back since
        assertTrue(NewEpisodes.isDue(now, now + 500 * hour, 0))
    }

    @Test
    fun notificationsNeedTheInstalledAppOnMacOS() {
        if (AppDirs.os == OperatingSystem.MacOS) assertFalse(MacNotifications.isAvailable())
    }

    @Test
    fun linuxGetsNamesAsTheyAre() {
        val command = LinuxNotifications("notify-send").command(AppNotification("id", "-Show & Co", "<b>1 & 2"), clickable = true)
        assertEquals(listOf("--action=default=CloudStream", "--", "-Show & Co", "&lt;b&gt;1 &amp; 2"), command.takeLast(4))
        assertFalse(LinuxNotifications("notify-send").command(AppNotification("id", "a", "b"), clickable = false).any { "--action" in it })
    }
}
