package com.lagradost.cloudstream4.desktop

import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.LoadResponse.Companion.addAniListId
import com.lagradost.cloudstream3.LoadResponse.Companion.addImdbId
import com.lagradost.cloudstream3.LoadResponse.Companion.addMalId
import com.lagradost.cloudstream3.LoadResponse.Companion.addTMDbId
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.newAnimeLoadResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream4.desktop.data.KnownTitles
import com.lagradost.cloudstream4.desktop.data.TitleIds
import com.lagradost.cloudstream4.desktop.data.titleIds
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TitleIdsTest {
    private val api = object : MainAPI() {}

    private fun ids(vararg seasons: Int?) = runBlocking {
        api.newAnimeLoadResponse("Show", "https://example.com", TvType.Anime) {
            year = 2020
            episodes = mutableMapOf(DubStatus.Subbed to seasons.map { season -> api.newEpisode("$season") { this.season = season } })
            addMalId(5)
            addAniListId(7)
            addImdbId("tt0000001")
            addTMDbId("9")
        }.titleIds()
    }

    @Test
    fun keepsEveryIdAnExtensionGives() {
        KnownTitles.install()
        assertEquals(TitleIds(7, 5, 9, "tt0000001", 2020, 1, false), ids(1, 1))
    }

    @Test
    fun oneIdIsOnlyRightForTheFirstOfSeveralSeasons() {
        KnownTitles.install()
        assertTrue(ids(null).animeIdsFit(null))
        assertTrue(ids(2, 2).animeIdsFit(2))
        val several = ids(0, 1, 2)
        assertTrue(several.animeIdsFit(1))
        assertFalse(several.animeIdsFit(2))
        assertFalse(several.animeIdsFit(0))
    }
}
