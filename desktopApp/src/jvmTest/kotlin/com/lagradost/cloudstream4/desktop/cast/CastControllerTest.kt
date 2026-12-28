package com.lagradost.cloudstream4.desktop.cast

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream4.desktop.player.RemoteHost
import com.lagradost.cloudstream4.desktop.player.RemotePlayer
import com.lagradost.cloudstream4.desktop.player.RemoteState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.net.URI
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The whole way: a controller with a fake player on one side, a fake TV and a fake site on the other */
class CastControllerTest {
    private class FakePlayer : RemoteHost {
        override var subtitleFile by mutableStateOf<File?>(null)
        override var subtitleDelayMs by mutableStateOf(0L)
        var remote: RemotePlayer? = null
        var state: RemoteState? = null
        var opened = 0
        override fun startRemote(player: RemotePlayer) { remote = player }
        override fun openRemote(startMs: Long) { opened++; subtitleFile = null }
        override fun showRemote(state: RemoteState) { this.state = state }
        override fun stopRemote() { remote = null }
    }

    private val tv = FakeReceiver()
    private val site = FakeSite()
    /** One thread, like the UI's */
    private val ui = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val job = Job()
    private val player = FakePlayer()
    private val controller = CastController(player, CoroutineScope(job + ui))
    private var returned: Pair<Long, Boolean>? = null

    init {
        controller.onReturn = { position, play -> returned = position to play }
        site.add("/a.mp4", "first video", "video/mp4")
        site.add("/b.mp4", "second video", "video/mp4")
        tv.beforeLoad = { load -> read(load.path("media").path("contentId").asText()) }
    }

    @AfterTest
    fun close() {
        runBlocking { onUi { controller.release() } }
        job.cancel()
        tv.close()
        site.close()
        ui.close()
    }

    private suspend fun <T> onUi(block: () -> T): T = withContext(ui) { block().also { Snapshot.sendApplyNotifications() } }
    private suspend fun until(what: String, condition: () -> Boolean) = withTimeout(10_000) { while (!condition()) delay(10) }.also { println("Cast test: $what") }
    private fun read(url: String): String = URI(url).toURL().readText()

    private suspend fun media(path: String, type: ExtractorLinkType = ExtractorLinkType.VIDEO) =
        CastMedia(newExtractorLink("Site", "Site", site.url + path, type) { headers = mapOf("X-Key" to "1") }, "Episode")

    private suspend fun startPlaying(positionMs: Long = 60_000) {
        val media = media("/a.mp4")
        onUi { controller.start(tv.device, media, positionMs) }
        until("playing") { player.state?.playing == true }
    }

    private fun srt(text: String) = File.createTempFile("cast", ".srt").apply { deleteOnExit(); writeText("1\n00:00:01,000 --> 00:00:02,000\n$text\n") }
    private fun trackText(): String? = tv.last("LOAD")!!.path("media").path("tracks").path(0).path("trackContentId").asText().ifEmpty { null }?.let(::read)

    @Test
    fun playsAndComesBackAtTheSamePlace() = runBlocking {
        startPlaying()
        assertNotNull(player.remote)
        assertEquals("Living room", controller.device?.name)
        assertEquals("1", site.asked.last { it.first == "/a.mp4" }.second["x-key"])
        val url = tv.last("LOAD")!!.path("media").path("contentId").asText()
        assertEquals("first video", read(url))
        assertEquals(600_000, player.state!!.lengthMs)
        assertEquals(40, player.state!!.volume)

        onUi { controller.setPaused(true) }
        until("paused") { tv.state == "PAUSED" && player.state?.playing == false }
        onUi { controller.setPaused(false) }
        onUi { controller.seekTo(240_000) }
        until("moved") { tv.time == 240.0 && player.state!!.timeMs in 240_000..243_000 }
        onUi { controller.changeVolume(10) }
        until("volume") { tv.level == 0.1 }

        onUi { controller.stop() }
        assertNull(player.remote)
        assertNull(controller.device)
        assertTrue(returned!!.first in 240_000..245_000 && returned!!.second, "$returned")
        until("the TV was told") { tv.app == null }
        // Nothing is served anymore
        assertFails { read(url) }
        Unit
    }

    @Test
    fun followsTheSubtitle() = runBlocking {
        player.subtitleFile = srt("One")
        startPlaying()
        assertTrue("00:00:01.000 --> 00:00:02.000\nOne" in trackText()!!)
        assertEquals(1, tv.count("LOAD"))

        // Two quick steps of the delay load it again once, at the place it was at
        val began = System.nanoTime()
        onUi { player.subtitleDelayMs = 100 }
        onUi { player.subtitleDelayMs = 600 }
        val stepsMs = (System.nanoTime() - began) / 1_000_000
        // The last one is gone for a moment before the TV is given the next
        until("another delay") { "00:00:01.600 --> 00:00:02.600\nOne" in runCatching { trackText() }.getOrNull().orEmpty() && player.state?.playing == true }
        val loads = tv.count("LOAD")
        // They were not quick when the computer had something else to do in between
        if (stepsMs < 600) assertEquals(2, loads)
        assertTrue(tv.last("LOAD")!!.path("currentTime").asDouble() in 60.0..70.0)

        // Off and on again needs no loading
        val file = player.subtitleFile
        onUi { player.subtitleFile = null }
        until("hidden") { tv.last("EDIT_TRACKS_INFO")?.path("activeTrackIds")?.size() == 0 }
        onUi { player.subtitleFile = file }
        until("shown") { tv.last("EDIT_TRACKS_INFO")?.path("activeTrackIds")?.size() == 1 }
        assertEquals(loads, tv.count("LOAD"))
    }

    @Test
    fun playsTheNextVideoOnTheTv() = runBlocking {
        assertFalse(onUi { runBlocking { controller.open(media("/b.mp4"), 0) } })
        startPlaying()
        val first = tv.last("LOAD")!!.path("media").path("contentId").asText()
        // The links of the next episode are still loading
        onUi { controller.stopMedia() }
        until("stopped") { tv.state == "IDLE" }
        val next = media("/b.mp4")
        assertTrue(onUi { controller.open(next, 5_000) })
        assertEquals(1, player.opened)
        until("next video") { tv.count("LOAD") == 2 && player.state?.playing == true && player.state!!.timeMs in 5_000..8_000 }
        assertEquals("second video", read(tv.last("LOAD")!!.path("media").path("contentId").asText()))
        assertFails { read(first) }
        tv.tellMedia("IDLE", "FINISHED")
        until("finished") { player.state?.finished == true }
        assertNotNull(controller.device)
        Unit
    }

    @Test
    fun comesBackWhenTheTvCannotPlay() = runBlocking {
        tv.onLoad = FakeReceiver.OnLoad.Refuse
        val media = media("/a.mp4")
        onUi { controller.start(tv.device, media, 60_000) }
        until("back here") { returned != null }
        assertEquals(60_000L to true, returned)
        assertNull(controller.device)
        assertNull(player.remote)
        assertTrue("Living room" in controller.notice!! && "format" in controller.notice!!, controller.notice)
    }

    @Test
    fun saysWhenTheTvNeverCameForTheVideo() = runBlocking {
        tv.beforeLoad = {}
        tv.onLoad = FakeReceiver.OnLoad.Refuse
        val media = media("/a.mp4")
        onUi { controller.start(tv.device, media, 0) }
        until("back here") { returned != null }
        assertTrue("CloudStream" in controller.notice!!, controller.notice)
    }

    @Test
    fun doesNotSendDash() = runBlocking {
        val media = media("/a.mpd", ExtractorLinkType.DASH)
        onUi { controller.start(tv.device, media, 1_000) }
        until("back here") { returned != null }
        assertEquals(1_000L to true, returned)
        assertEquals(0, tv.count("LOAD"))
    }

    @Test
    fun waitsPausedWhenStoppedOnTheTv() = runBlocking {
        startPlaying()
        tv.leaveApp()
        until("back here") { returned != null }
        assertTrue(returned!!.first in 60_000..63_000 && !returned!!.second, "$returned")
    }

    @Test
    fun saysWhenTheTvCannotBeReached() = runBlocking {
        val device = tv.device
        tv.close()
        val media = media("/a.mp4")
        onUi { controller.start(device, media, 2_000) }
        until("back here") { returned != null }
        assertEquals(2_000L to true, returned)
        assertNotNull(controller.notice)
        Unit
    }
}
