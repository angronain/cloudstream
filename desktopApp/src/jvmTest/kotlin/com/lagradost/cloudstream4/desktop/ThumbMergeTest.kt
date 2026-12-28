package com.lagradost.cloudstream4.desktop

import com.lagradost.cloudstream4.desktop.data.AppStore
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.data.Rating
import com.lagradost.cloudstream4.desktop.data.SecretStore
import com.lagradost.cloudstream4.desktop.data.SyncSnapshot
import com.lagradost.cloudstream4.desktop.data.Thumb
import com.lagradost.cloudstream4.desktop.data.ThumbMerge
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Two computers that both changed what they think of a film */
class ThumbMergeTest {
    init {
        TestHome.use()
    }

    private val dir = Files.createTempDirectory("thumbs").toFile()
    private val film = MediaEntry("Film", "https://example.com/film", "Example")

    @AfterTest
    fun clean() {
        dir.deleteRecursively()
    }

    private fun side(stars: Float?, thumb: Thumb?, at: Long, vararg changes: Pair<String, Long>) = SyncSnapshot(
        "", "", 0, ratings = if (stars == null && thumb == null) emptyMap() else mapOf(film.url to Rating(film, stars, updatedAt = at).with(thumb)),
        changes = changes.associate { (kind, time) -> "$kind:${film.url}" to time },
    )

    /** What is left after each side took in the other's file, which has to be the same on both */
    private fun merged(one: SyncSnapshot, two: SyncSnapshot): Rating? {
        val results = listOf(listOf(one, two), listOf(two, one)).mapIndexed { index, order ->
            val library = AppStore(dir.resolve("${System.nanoTime()}-$index").apply { mkdirs() }, { NoSecrets }, true, pinRounds = 10).active
            order.forEach(library::mergeSync)
            val once = library.ratings.value
            order.forEach(library::mergeSync)
            assertEquals(once, library.ratings.value, "Again changes nothing")
            once[film.url]
        }
        assertEquals(results[0], results[1])
        return results[0]
    }

    private fun Rating?.both() = this?.let { it.stars to it.opinion }

    @Test
    fun starsAndThumbsDoNotReplaceEachOther() {
        assertEquals(4f to Thumb.Love, merged(side(4f, null, 20), side(null, Thumb.Love, 10, "thumb" to 10)).both())
        assertEquals(4f to Thumb.Love, merged(side(4f, null, 10), side(4f, Thumb.Love, 20, "thumb" to 20)).both())
    }

    @Test
    fun theLastThumbWinsWhateverHappenedToTheStars() {
        assertEquals(3f to Thumb.Down, merged(side(3f, Thumb.Up, 30, "thumb" to 5), side(null, Thumb.Down, 10, "thumb" to 10)).both())
    }

    @Test
    fun takenBackOnOneSide() {
        assertEquals(4f to null, merged(side(4f, Thumb.Up, 10, "thumb" to 10), side(4f, null, 20, "thumb" to 20)).both())
        assertNull(merged(side(null, Thumb.Up, 10, "thumb" to 10), side(null, null, 0, "thumb" to 20, "rating" to 20)))
        // Only the stars were removed, by someone who never saw the thumb
        assertEquals(null to Thumb.Up, merged(side(4f, Thumb.Up, 10, "thumb" to 10), side(null, null, 0, "rating" to 20)).both())
    }

    @Test
    fun likesFromOlderVersionsAreAsOldAsTheirRating() {
        val old = side(null, null, 0).copy(ratings = mapOf(film.url to Rating(film, liked = true, updatedAt = 15)))
        assertEquals(15, ThumbMerge.time(old.ratings[film.url], old.changes, film.url))
        assertEquals(Thumb.Up, merged(old, side(null, Thumb.Down, 10, "thumb" to 10))?.opinion)
        assertEquals(Thumb.Down, merged(old, side(null, Thumb.Down, 20, "thumb" to 20))?.opinion)
    }

    private object NoSecrets : SecretStore {
        override val name = "none"
        override fun get(key: String): String? = null
        override fun set(key: String, value: String) = Unit
        override fun remove(key: String) = Unit
    }
}
