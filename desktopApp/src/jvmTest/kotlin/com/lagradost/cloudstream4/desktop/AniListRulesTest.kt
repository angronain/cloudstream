package com.lagradost.cloudstream4.desktop

import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream4.desktop.data.AniListAccount
import com.lagradost.cloudstream4.desktop.data.AniListChange
import com.lagradost.cloudstream4.desktop.data.AniListEntry
import com.lagradost.cloudstream4.desktop.data.AniListMedia
import com.lagradost.cloudstream4.desktop.data.AniListRules
import com.lagradost.cloudstream4.desktop.data.TitleIds
import com.lagradost.cloudstream4.desktop.data.WatchList
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AniListRulesTest {
    private fun show(status: String? = null, progress: Int = 0, episodes: Int? = 12, repeat: Int = 0, score: Int = 0, finished: Boolean = true) =
        AniListMedia(1, listOf("Show"), episodes = episodes, format = "TV", finished = finished, entry = status?.let { AniListEntry(it, progress, repeat, score) })

    // Progress

    @Test
    fun aNewShowIsAddedAsWatching() = assertEquals(AniListChange("CURRENT", 1), AniListRules.afterEpisode(show(), 1))

    @Test
    fun theLastEpisodeCompletesTheShow() {
        assertEquals(AniListChange("COMPLETED", 12), AniListRules.afterEpisode(show("CURRENT", 11), 12))
        assertEquals(AniListChange("COMPLETED", 12), AniListRules.afterEpisode(show("CURRENT", 12), 12))
        assertEquals(AniListChange("COMPLETED", 1), AniListRules.afterEpisode(show(episodes = 1), null))
    }

    @Test
    fun progressIsNeverLowered() {
        assertNull(AniListRules.afterEpisode(show("CURRENT", 8), 3))
        assertNull(AniListRules.afterEpisode(show("CURRENT", 8), 8))
        assertNull(AniListRules.afterEpisode(show("PAUSED", 8), 3))
        assertNull(AniListRules.afterEpisode(show("COMPLETED", 12), 3))
        assertNull(AniListRules.afterEpisode(show("COMPLETED", 12), 12))
    }

    @Test
    fun plannedAndPausedShowsAreWatchedAgain() {
        assertEquals(AniListChange("CURRENT", 1), AniListRules.afterEpisode(show("PLANNING"), 1))
        assertEquals(AniListChange("CURRENT", 6), AniListRules.afterEpisode(show("PAUSED", 5), 6))
        assertEquals(AniListChange(progress = 6), AniListRules.afterEpisode(show("CURRENT", 5), 6))
    }

    @Test
    fun repeatingStaysRepeatingUntilTheEnd() {
        assertEquals(AniListChange(progress = 4), AniListRules.afterEpisode(show("REPEATING", 3, repeat = 1), 4))
        assertNull(AniListRules.afterEpisode(show("REPEATING", 5), 4))
        assertEquals(AniListChange("COMPLETED", 12, repeat = 2), AniListRules.afterEpisode(show("REPEATING", 11, repeat = 1), 12))
    }

    @Test
    fun aShowStillAiringIsNotCompleted() = assertEquals(AniListChange(progress = 1100), AniListRules.afterEpisode(show("CURRENT", 1099, episodes = null), 1100))

    @Test
    fun episodesCountedAcrossSeasonsAreLeftOut() {
        assertNull(AniListRules.afterEpisode(show("CURRENT", 3), 30))
        assertNull(AniListRules.afterEpisode(show(), 0))
        assertNull(AniListRules.afterEpisode(show(), null))
    }

    // Library

    @Test
    fun listsOnlyMoveForward() {
        fun change(media: AniListMedia, list: WatchList) = AniListRules.forLibrary(media, list, null)
        assertEquals(AniListChange("PLANNING"), change(show(), WatchList.PlanToWatch))
        assertNull(change(show("CURRENT", 4), WatchList.PlanToWatch))
        assertEquals(AniListChange("CURRENT"), change(show("PLANNING"), WatchList.Watching))
        assertEquals(AniListChange("COMPLETED", 12), change(show("CURRENT", 4), WatchList.Completed))
        assertNull(change(show("REPEATING", 4), WatchList.Completed))
        assertNull(change(show("CURRENT", 4, finished = false), WatchList.Completed))
        assertNull(change(show("COMPLETED", 12), WatchList.Dropped))
        assertEquals(AniListChange("PAUSED"), change(show("CURRENT", 4), WatchList.OnHold))
    }

    @Test
    fun ratingsAreSentWhenTheyDiffer() {
        assertEquals(AniListChange(score = 90), AniListRules.forLibrary(show("COMPLETED", 12), WatchList.PlanToWatch, 4.5f))
        // 88 shows as four and a half stars too
        assertNull(AniListRules.forLibrary(show("COMPLETED", 12, score = 88), null, 4.5f))
        assertEquals(AniListChange(score = 40), AniListRules.forLibrary(show("COMPLETED", 12, score = 88), null, 2f))
        // AniList cannot keep a score of a title in no list
        assertNull(AniListRules.forLibrary(show(), null, 4f))
        assertEquals(AniListChange("CURRENT", score = 80), AniListRules.forLibrary(show(), WatchList.Watching, 4f))
    }

    // Matching

    private fun media(id: Int, title: String, year: Int, format: String = "TV", vararg synonyms: String) =
        AniListMedia(id, listOf(title), synonyms.toList(), year, format = format)

    private val jujutsu = listOf(
        media(113415, "JUJUTSU KAISEN", 2020), media(131573, "JUJUTSU KAISEN 0", 2021, "MOVIE", "Jujutsu Kaisen Movie"),
        media(145064, "Jujutsu Kaisen 2nd Season", 2023), media(172463, "JUJUTSU KAISEN Season 3: The Culling Game Part 1", 2026, "TV", "Jujutsu Kaisen 3rd Season"),
    )

    @Test
    fun matchesTheSameTitleOnly() {
        assertEquals(113415, AniListRules.match(jujutsu, "Jujutsu Kaisen", null, 1, false)?.id)
        assertEquals(113415, AniListRules.match(jujutsu, "Jujutsu Kaisen", 2020, null, false)?.id)
        assertNull(AniListRules.match(jujutsu, "Jujutsu", null, null, false))
        assertNull(AniListRules.match(jujutsu, "Jujutsu Kaisen", 2010, null, false))
        assertEquals(131573, AniListRules.match(jujutsu, "Jujutsu Kaisen 0", null, null, true)?.id)
        assertNull(AniListRules.match(jujutsu, "Jujutsu Kaisen", null, null, true))
    }

    @Test
    fun findsLaterSeasonsByTheirName() {
        // The year is the show's, not the season's
        assertEquals(145064, AniListRules.match(jujutsu, "Jujutsu Kaisen", 2020, 2, false)?.id)
        assertEquals(172463, AniListRules.match(jujutsu, "Jujutsu Kaisen", null, 3, false)?.id)
        assertEquals(145064, AniListRules.match(jujutsu, "Jujutsu Kaisen 2nd Season", null, 2, false)?.id)
        assertNull(AniListRules.match(jujutsu, "Jujutsu Kaisen", null, 5, false))
        assertNull(AniListRules.match(jujutsu, "Jujutsu Kaisen", null, 0, false))
    }

    @Test
    fun remakesOfTheSameNameNeedAYear() {
        val hunters = listOf(media(136, "HUNTER×HUNTER", 1999), media(11061, "HUNTER×HUNTER (2011)", 2011))
        assertNull(AniListRules.match(hunters, "Hunter x Hunter", null, 1, false))
        assertEquals(11061, AniListRules.match(hunters, "Hunter x Hunter", 2011, 1, false)?.id)
        assertEquals(11061, AniListRules.match(hunters, "Hunter x Hunter (2011)", null, 1, false)?.id)
    }

    // Requests and answers

    @Test
    fun onlySendsWhatChanges() {
        val body = AniListRules.save(21, AniListChange(progress = 5))
        assertEquals("mutation(\$mediaId:Int,\$progress:Int){SaveMediaListEntry(mediaId:\$mediaId,progress:\$progress){id}}", body["query"])
        assertEquals(mapOf("mediaId" to 21, "progress" to 5), body["variables"])
        val all = AniListRules.save(21, AniListChange("COMPLETED", 12, 1, 90))
        assertEquals(mapOf("mediaId" to 21, "status" to "COMPLETED", "progress" to 12, "repeat" to 1, "scoreRaw" to 90), all["variables"])
    }

    @Test
    fun asksByMyAnimeListIdWithoutAnAniListOne() {
        assertTrue("Media(id:\$id" in AniListRules.media(21, 5, true)["query"].toString())
        val query = AniListRules.media(null, 5, false)["query"].toString()
        assertTrue("Media(idMal:\$id" in query)
        assertFalse("mediaListEntry" in query)
    }

    @Test
    fun readsAnswers() {
        val json = """{"id":21,"title":{"romaji":"ONE PIECE","english":null,"native":"ONE PIECE"},"synonyms":["OP"],"episodes":null,"status":"RELEASING",
            "format":"TV","startDate":{"year":1999},"mediaListEntry":{"status":"CURRENT","progress":7,"repeat":0,"score":85.0,"updatedAt":1700000000}}"""
        val expected = AniListMedia(21, listOf("ONE PIECE"), listOf("OP"), 1999, null, "TV", false, AniListEntry("CURRENT", 7, 0, 85, 1_700_000_000_000))
        assertEquals(expected, AniListRules.readMedia(mapper.readTree(json)))
        assertNull(AniListRules.readMedia(mapper.readTree("{}").path("Media")))
        val lists = """{"MediaListCollection":{"lists":[{"entries":[{"status":"PLANNING","progress":0,"media":{"id":3,"title":{"english":"A"}}}]},{"entries":[{"status":"PLANNING","media":{"id":3,"title":{"english":"A"}}}]}]}}"""
        assertEquals(mapOf(3 to "PLANNING"), AniListRules.readLists(mapper.readTree(lists)).mapValues { it.value.entry?.status })
    }

    @Test
    fun readsTheTokenHoweverItIsPasted() {
        val payload = Base64.getUrlEncoder().withoutPadding().encodeToString("""{"aud":"1","exp":1700000000.5}""".toByteArray())
        val token = "aaa.$payload.ccc"
        assertEquals(token, AniListRules.token("  $token\n"))
        assertEquals(token, AniListRules.token("https://anilist.co/api/v2/oauth/pin#access_token=$token&token_type=Bearer"))
        assertNull(AniListRules.token("12345"))
        assertEquals(1_700_000_000_500, AniListRules.expiresAt(token))
        assertNull(AniListRules.expiresAt("a.b.c"))
    }

    @Test
    fun onlyOpensAniListWithAClientId() {
        assertNull(AniListRules.authorizeUrl(""))
        assertNull(AniListRules.authorizeUrl("abc&x=1"))
        assertEquals("https://anilist.co/api/v2/oauth/authorize?client_id=123&response_type=token", AniListRules.authorizeUrl(" 123 "))
    }

    @Test
    fun knowsRefusedTokensAndHowLongToWait() {
        assertTrue(AniListRules.refusesToken(400, "Invalid token"))
        assertTrue(AniListRules.refusesToken(401, "Unauthorized."))
        assertFalse(AniListRules.refusesToken(400, "Validation"))
        assertEquals(31_000, AniListRules.retryAfterMs("30"))
        assertEquals(61_000, AniListRules.retryAfterMs(null))
        assertEquals(180_000, AniListRules.retryAfterMs("9999"))
    }

    @Test
    fun whatIsStoredCanBeReadBack() {
        val account = AniListAccount("a.b.c", 1_700_000_000_000, 7, "someone")
        assertEquals(account, mapper.readValue(mapper.writeValueAsString(account), AniListAccount::class.java))
        val ids = TitleIds(anilist = 7, mal = 5, year = 2020, severalSeasons = true)
        assertEquals(ids, mapper.readValue(mapper.writeValueAsString(ids), TitleIds::class.java))
    }
}
