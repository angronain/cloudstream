package com.lagradost.cloudstream4.desktop

import com.lagradost.cloudstream4.desktop.data.HostRefusals
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HostRefusalsTest {
    private fun tried(files: List<String>, max: Int = 12, answer: (String) -> Int): List<String> {
        val refusals = HostRefusals()
        return refusals.worthTrying(files, max) { it }.onEach { refusals.record(it, answer(it)) }.toList()
    }

    @Test
    fun givesUpOnAHostAfterTwoRefusalsAndGoesOnWithTheOthers() {
        val files = (1..12).map { "https://a.example/$it.srt" } + "https://b.example/1.srt"
        assertEquals(
            listOf("https://a.example/1.srt", "https://a.example/2.srt", "https://b.example/1.srt"),
            tried(files) { if ("a.example" in it) 403 else 200 },
        )
    }

    @Test
    fun countsEveryKindOfRefusal() {
        val refusals = HostRefusals()
        refusals.record("https://a.example/1", 401)
        assertFalse(refusals.isGivenUp("https://a.example/3"))
        refusals.record("https://A.example/2?x=1", 429)
        assertTrue(refusals.isGivenUp("https://a.example/3"))
        assertFalse(refusals.isGivenUp("https://b.a.example/3"))
    }

    @Test
    fun missingFilesAndServerErrorsAreNotRefusals() {
        val files = (1..4).map { "https://a.example/$it.srt" }
        assertEquals(files, tried(files) { if (it.endsWith("1.srt")) 404 else 503 })
    }

    @Test
    fun localFilesAndOddUrlsAreAlwaysTried() {
        val files = listOf("file:/tmp/a.srt", "file:/tmp/b.srt", "file:/tmp/c.srt", "", "not a url")
        assertEquals(files, tried(files) { 403 })
    }

    @Test
    fun triesNoMoreThanTheLimit() = assertEquals(12, tried((1..30).map { "https://h$it.example/s.srt" }) { 403 }.size)
}
