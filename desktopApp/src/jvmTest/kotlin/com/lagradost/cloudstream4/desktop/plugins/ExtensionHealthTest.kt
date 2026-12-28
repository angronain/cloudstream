package com.lagradost.cloudstream4.desktop.plugins

import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream4.desktop.data.JsonFileStore
import com.lagradost.cloudstream4.desktop.plugins.ExtensionUse.Links
import com.lagradost.cloudstream4.desktop.plugins.ExtensionUse.Page
import com.lagradost.cloudstream4.desktop.plugins.ExtensionUse.Playback
import com.lagradost.cloudstream4.desktop.plugins.ExtensionUse.Search
import com.lagradost.cloudstream4.desktop.plugins.UseResult.Empty
import com.lagradost.cloudstream4.desktop.plugins.UseResult.Failed
import com.lagradost.cloudstream4.desktop.plugins.UseResult.TimedOut
import com.lagradost.cloudstream4.desktop.plugins.UseResult.TooSlow
import com.lagradost.cloudstream4.desktop.plugins.UseResult.Worked
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ExtensionHealthTest {
    private val day = 24L * 60 * 60 * 1000
    private val dir = Files.createTempDirectory("health").toFile()

    @AfterTest
    fun clean() {
        dir.deleteRecursively()
    }

    private fun record(use: ExtensionUse, vararg results: UseResult, tookMs: Long = 500, sameTitle: Boolean = false) =
        results.foldIndexed(ExtensionRecord()) { i, record, result -> HealthRules.add(record, ExtensionAttempt(use, result, tookMs, 1_000L + i, if (sameTitle) 1 else i)) }

    private fun state(record: ExtensionRecord, use: ExtensionUse, now: Long = 5_000) = HealthRules.health(record, use, now).state

    @Test
    fun threeFailuresInARowMeanItStopped() {
        assertEquals(HealthState.Unknown, state(ExtensionRecord(), Page))
        assertEquals(HealthState.Works, state(record(Page, Worked, Failed, Failed), Page))
        assertEquals(HealthState.Stopped, state(record(Page, Worked, Failed, TimedOut, Failed), Page))
        assertEquals(HealthState.Works, state(record(Page, Failed, Failed, Failed, Worked), Page))
        // One title that is gone, opened again and again
        assertEquals(HealthState.Unknown, state(record(Page, Failed, Failed, Failed, Failed, sameTitle = true), Page))
        assertEquals(HealthState.Stopped, HealthRules.overall(record(Playback, Failed, Failed, Failed), 5_000))
    }

    @Test
    fun anEmptySearchIsNoFailure() {
        assertEquals(HealthState.Works, state(record(Search, Empty, Empty, Empty, Empty, Empty, Empty), Search))
        assertEquals(HealthState.Works, state(record(Search, Worked, Failed, Failed, Failed, Empty), Search))
        // Titles without links are common, five in a row are not
        assertEquals(HealthState.Works, state(record(Links, Worked, Empty, Empty, Empty, Empty), Links))
        assertEquals(HealthState.Stopped, state(record(Links, Worked, Empty, Empty, Empty, Empty, Empty), Links))
    }

    @Test
    fun slow() {
        assertEquals(HealthState.Slow, state(record(Search, Worked, Worked, Worked, tookMs = 12_000), Search))
        assertEquals(HealthState.Works, state(record(Search, Worked, Worked, tookMs = 12_000), Search))
        assertEquals(HealthState.Works, state(record(Links, Worked, Worked, Worked, tookMs = 12_000), Links))
        // Given up on early, which says no more than that
        assertEquals(HealthState.Slow, state(record(Search, TooSlow, TooSlow, TooSlow, TooSlow), Search))
    }

    @Test
    fun oldResultsFade() {
        val record = record(Page, Worked, Failed, Failed, Failed)
        assertEquals(HealthState.Stopped, state(record, Page, 13 * day))
        assertEquals(HealthState.Unknown, state(record, Page, 15 * day))
        assertEquals(1_000L, HealthRules.health(record, Page, 15 * day).lastWorked)
        assertEquals(HealthRules.KEPT_PER_USE, record(Page, *Array(40) { Worked }).attempts.size)
    }

    private class Api(file: String = "/plugins/repo/Some.jar") : MainAPI() {
        override var name = "Some"
        init {
            sourcePlugin = file
        }
    }

    private val api = Api()
    private var online = true
    private fun health(file: File = File(dir, "health.json")) = ExtensionHealth(JsonFileStore(file), { _, _ -> online }, waitMs = 50)
    private fun ExtensionHealth.attempts() = records.value["repo/Some.jar"]?.attempts.orEmpty().map { it.result }

    private fun fail(health: ExtensionHealth, error: Throwable, about: String = "x") = runBlocking {
        assertFailsWith<Throwable> { health.measure<String?>(api, Page, about) { throw error } }
        delay(120)
    }

    @Test
    fun aBrokenConnectionIsNotTheExtensions() {
        val health = health()
        online = false
        fail(health, IOException("no route to host"))
        fail(health, RuntimeException(java.net.UnknownHostException("site")))
        assertEquals(emptyList(), health.attempts())
        // Its own mistake in any case
        fail(health, NullPointerException())
        assertEquals(listOf(Failed), health.attempts())
        online = true
        fail(health, IOException("refused"))
        assertEquals(listOf(Failed, Failed), health.attempts())
    }

    @Test
    fun whatIsMeasured() = runBlocking {
        val health = health()
        assertEquals("page", health.measure(api, Page, "a") { "page" })
        assertNull(health.measure<String?>(api, Page, "b") { null })
        assertFailsWith<CancellationException> { health.measure<String?>(api, Page, "c") { withTimeout(20) { delay(1_000); "" } } }
        assertFailsWith<CancellationException> { health.measure<String?>(api, Page, "c", hurried = true) { withTimeout(20) { delay(1_000); "" } } }
        // The person left, or it cannot search at all
        assertFailsWith<CancellationException> { health.measure<String?>(api, Page, "d") { throw CancellationException("left") } }
        assertFailsWith<NotImplementedError> { health.measure<String?>(api, Search, "d") { throw NotImplementedError() } }
        delay(120)
        assertEquals(listOf(Worked, Empty, TimedOut, TooSlow), health.attempts())
    }

    @Test
    fun keptWithoutTitlesUntilAnUpdate() {
        val file = File(dir, "health.json")
        val health = health(file)
        fail(health, IOException("GET https://site.example/watch/secret-title gave HTTP 503"), about = "secret-title")
        runBlocking { health.measure(api, Page, "secret-title") { "" } }
        JsonFileStore.flushAll()
        assertFalse("secret" in file.readText(), file.readText())
        val again = health(file)
        assertEquals(listOf(Failed, Worked), again.attempts())
        assertEquals("HTTP 503", again.records.value.values.single().attempts.first().error)
        assertTrue(again.lastWorked(api) > 0)
        again.forget("/plugins/repo/Some.jar")
        JsonFileStore.flushAll()
        assertEquals(emptyList(), health(file).attempts())
    }
}
