package com.lagradost.cloudstream4.desktop.preview

import androidx.compose.ui.graphics.ImageBitmap
import com.lagradost.cloudstream4.desktop.player.preview.PreviewClip
import com.lagradost.cloudstream4.desktop.player.preview.PreviewDecoder
import com.lagradost.cloudstream4.desktop.player.preview.PreviewFetcher
import com.lagradost.cloudstream4.desktop.player.preview.PreviewGuard
import com.lagradost.cloudstream4.desktop.player.preview.PreviewSource
import com.lagradost.cloudstream4.desktop.player.preview.PreviewSpot
import com.lagradost.cloudstream4.desktop.player.preview.HlsPart
import com.lagradost.cloudstream4.desktop.player.preview.SeekPreviews
import com.lagradost.cloudstream4.desktop.ui.previewSize
import com.lagradost.cloudstream4.desktop.ui.previewStart
import com.sun.net.httpserver.HttpServer
import okhttp3.OkHttpClient
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SeekPreviewsTest {
    private val length = 3_600_000L
    private val loaded = CopyOnWriteArrayList<Long>()
    private val released = AtomicInteger()
    private val running = AtomicInteger()
    private val together = AtomicInteger()
    private val executor = Executors.newCachedThreadPool()

    /** Never answers until the request is hung up on */
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        executor = this@SeekPreviewsTest.executor
        createContext("/ok") { it.sendResponseHeaders(200, 2); it.responseBody.use { out -> out.write(ByteArray(2)) } }
        createContext("/silent") { runCatching { Thread.sleep(20_000) } }
        createContext("/refused") { it.sendResponseHeaders(403, -1); it.close() }
        start()
    }

    @AfterTest
    fun stop() {
        server.stop(0)
        executor.shutdownNow()
    }

    private val decoder = object : PreviewDecoder {
        override fun decode(clip: PreviewClip) = ImageBitmap(2, 2)
        override fun release() {
            released.incrementAndGet()
        }
    }

    private fun previews(guard: PreviewGuard = PreviewGuard(isLocal = true), path: (Long) -> String = { "ok" }): SeekPreviews {
        val net = PreviewFetcher(OkHttpClient(), emptyMap())
        return SeekPreviews(true, length, guard, decoder, net) {
            object : PreviewSource {
                override fun spotAt(timeMs: Long) = PreviewSpot(timeMs) {
                    if (running.incrementAndGet() > 1) together.incrementAndGet()
                    try {
                        loaded += timeMs
                        PreviewClip.Video(net.get(HlsPart("http://127.0.0.1:${server.address.port}/${path(timeMs)}"), 100).second)
                    } finally {
                        running.decrementAndGet()
                    }
                }
            }
        }
    }

    private fun waitFor(what: String, check: () -> Boolean) {
        val end = System.currentTimeMillis() + 5_000
        while (!check()) {
            assertTrue(System.currentTimeMillis() < end, "$what did not happen")
            Thread.sleep(5)
        }
    }

    @Test
    fun aPictureIsLoadedOnceAndANearbyOneStandsInForAnother() {
        val previews = previews()
        previews.point(600_000)
        waitFor("the picture") { previews.pictureAt(601_000)?.isExact == true }
        assertEquals(false, previews.pictureAt(630_000)?.isExact)
        assertNull(previews.pictureAt(1_200_000))
        previews.point(null)
        previews.point(602_000)
        Thread.sleep(100)
        assertEquals(listOf(600_000L), loaded.toList())
        previews.close()
        waitFor("the release") { released.get() == 1 }
    }

    @Test
    fun theNewestPlaceWinsAndAnOldRequestIsHungUpOn() {
        val previews = previews { if (it == 100_000L) "silent" else "ok" }
        previews.point(100_000)
        waitFor("the first request") { loaded.size == 1 }
        val start = System.currentTimeMillis()
        // Only the last of these is stayed at
        listOf(200_000L, 300_000L, 400_000L).forEach(previews::point)
        waitFor("the picture") { previews.pictureAt(400_000)?.isExact == true }
        assertTrue(System.currentTimeMillis() - start < 2_000)
        assertEquals(listOf(100_000L, 400_000L), loaded.toList())
        assertEquals(0, together.get())
        previews.close()
    }

    @Test
    fun closingWhileAPictureLoadsReleasesEverythingSoon() {
        val previews = previews { "silent" }
        previews.point(100_000)
        waitFor("the request") { loaded.size == 1 }
        val start = System.currentTimeMillis()
        previews.close()
        waitFor("the release") { released.get() == 1 }
        assertTrue(System.currentTimeMillis() - start < 2_000)
    }

    @Test
    fun aRefusalEndsThemButKeepsThePicturesThereAre() {
        val guard = PreviewGuard(isLocal = true)
        val previews = previews(guard) { if (it == 100_000L) "ok" else "refused" }
        previews.point(100_000)
        waitFor("the picture") { previews.pictureAt(100_000) != null }
        previews.point(110_000)
        waitFor("the end") { guard.stopped != null }
        previews.point(120_000)
        Thread.sleep(150)
        assertEquals(2, loaded.size)
        assertNotNull(previews.pictureAt(100_000))
        // Nothing better comes any more, so nothing stands in for it
        assertNull(previews.pictureAt(110_000))
        previews.close()
    }

    @Test
    fun thePictureStaysInsideAtBothEnds() {
        fun start(center: Float) = previewStart(center, width = 240, min = -12, max = 1012)
        assertEquals(-12, start(0f))
        assertEquals(-12, start(108f))
        assertEquals(380, start(500f))
        assertEquals(772, start(892f))
        assertEquals(772, start(1000f))
        // A bar narrower than the picture
        assertEquals(-12, previewStart(50f, width = 240, min = -12, max = 112))
    }

    @Test
    fun thePictureHasTheShapeOfTheVideo() {
        fun size(aspect: Float?) = previewSize(aspect).let { Math.round(it.width.value) to Math.round(it.height.value) }
        assertEquals(240 to 135, size(16f / 9f))
        assertEquals(240 to 135, size(null))
        assertEquals(240 to 100, size(2.4f))
        assertEquals(200 to 150, size(4f / 3f))
        assertEquals(75 to 150, size(0.5f))
        assertEquals(240 to 135, size(Float.NaN))
    }
}
