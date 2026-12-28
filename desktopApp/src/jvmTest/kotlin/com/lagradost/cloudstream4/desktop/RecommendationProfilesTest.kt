package com.lagradost.cloudstream4.desktop

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.AppDirs
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.data.Profile
import com.lagradost.cloudstream4.desktop.data.Profiles
import com.lagradost.cloudstream4.desktop.data.Recommendation
import com.lagradost.cloudstream4.desktop.data.RecommendationCache
import com.lagradost.cloudstream4.desktop.data.RecommendationFeed
import com.lagradost.cloudstream4.desktop.data.TmdbTitle
import com.lagradost.cloudstream4.desktop.data.WatchProgress
import com.lagradost.cloudstream4.desktop.ui.Recommendations
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** With the app's own profiles, in the home folder of tests. Nothing is asked from TMDB, the lists are only read */
class RecommendationProfilesTest {
    init {
        TestHome.use()
    }

    private fun save(profileId: String, name: String) = RecommendationCache(
        RecommendationCache.VERSION, items = listOf(Recommendation(TmdbTitle(name.hashCode(), true, name, 2000, "/p.jpg"), 1.0)),
    ).write(RecommendationCache.file(AppDirs.cacheDir, profileId))

    @Test
    fun aListIsNeverShownToSomeoneElse() = runBlocking {
        val other = Profiles.create(Profile("", "Other"))
        val feeds = ConcurrentLinkedQueue<RecommendationFeed>()
        val watching = launch(Dispatchers.Default) { Recommendations.feed.collect { feeds += it } }
        try {
            save(Profile.MAIN, "for main")
            save(other.id, "for other")
            repeat(5) {
                for ((id, name) in listOf(other.id to "for other", Profile.MAIN to "for main")) {
                    Profiles.switchTo(id)
                    val feed = withTimeout(5_000) { Recommendations.feed.first { it.profileId == id && !it.isEmpty } }
                    assertEquals(listOf(name), feed.items.map { it.title.name })
                }
            }
            assertTrue(feeds.all { feed -> feed.items.all { it.title.name == if (feed.profileId == Profile.MAIN) "for main" else "for other" } })
            Profiles.delete(other.id)
            val file = RecommendationCache.file(AppDirs.cacheDir, other.id)
            withTimeout(5_000) { while (file.exists()) kotlinx.coroutines.delay(20) }
            assertFalse(file.exists())
            assertTrue(RecommendationCache.file(AppDirs.cacheDir, Profile.MAIN).exists())
        } finally {
            watching.cancel()
            Profiles.switchTo(Profile.MAIN)
            Profiles.delete(other.id)
            RecommendationCache.file(AppDirs.cacheDir, Profile.MAIN).delete()
        }
    }

    @Test
    fun episodesAreCountedForWhoWatchesThem() {
        val other = Profiles.create(Profile("", "Other"))
        val url = "https://example.com/counted"
        try {
            val library = AppData.store.data(other.id)!!
            val show = MediaEntry("Counted", url, "Site", type = TvType.TvSeries)
            for (episode in 1..3) library.saveProgress(WatchProgress(show, "Episode", "counted$episode", 1, episode, 3_500_000, 3_600_000, 1_000L * episode))
            assertEquals(3, library.watchHabits.value[url]?.episodes)
            assertFalse(url in AppData.store.data(Profile.MAIN)!!.watchHabits.value)
        } finally {
            Profiles.delete(other.id)
        }
    }
}
