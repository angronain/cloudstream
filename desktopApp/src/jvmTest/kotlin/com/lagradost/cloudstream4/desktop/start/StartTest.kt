package com.lagradost.cloudstream4.desktop.start

import com.lagradost.cloudstream4.desktop.data.AppStore
import com.lagradost.cloudstream4.desktop.data.SecretFile
import com.lagradost.cloudstream4.desktop.data.WatchList
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class StartTest {
    @Test
    fun `the line in the log has the steps in their order and what is missing is left out`() {
        val reached = mapOf(StartStep.Extensions to 2_900L, StartStep.Main to 1_070L, StartStep.Window to 1_800L)
        assertEquals(
            "Start: main 70 ms, window 800 ms, extensions 1900 ms, with an archive of classes",
            StartTimes.describe(1_000, reached, "mixed mode, sharing"),
        )
        assertEquals("Start: main 70 ms, without an archive of classes", StartTimes.describe(1_000, mapOf(StartStep.Main to 1_070L), "mixed mode"))
    }

    /** Else the start that is practised while packaging would be one of an empty library, with fewer classes */
    @Test
    fun `the library of the training can be read`() {
        val dir = Files.createTempDirectory("training").toFile()
        try {
            File(dir, "data.json").writeText(StartTraining.LIBRARY)
            val store = AppStore(dir, { SecretFile(File(dir, "secrets.json")) }, false)
            assertEquals(listOf("A show", "A movie"), store.active.history.value.map { it.media.name })
            assertEquals(WatchList.PlanToWatch, store.active.watchList(store.active.bookmarks.value.single().url))
            assertEquals(4f, store.active.ratings.value.values.single().stars)
            assertEquals(1, store.repositories.value.size)
            assertFalse(store.active.settings.value.checkForUpdates)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `the installed app and the tests are never in training`() = assertFalse(StartTraining.isOn)
}
