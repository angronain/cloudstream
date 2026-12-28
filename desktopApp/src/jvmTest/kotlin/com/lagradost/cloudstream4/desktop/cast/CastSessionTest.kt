package com.lagradost.cloudstream4.desktop.cast

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CastSessionTest {
    private val tv = FakeReceiver()
    private fun session(heartbeatMs: Long) = CastSession(tv.address, heartbeatMs, reconnectDelaysMs = listOf(50, 100, 200))

    // A busy computer can be late with an answer, that is no silent device
    private var session = session(heartbeatMs = 5_000)
    private val media = CastLoad("http://10.0.0.2/x/y.mp4", "video/mp4", "Title", "Show", "http://10.0.0.2/x/p.jpg", startMs = 90_000)

    @AfterTest
    fun close() {
        runBlocking { session.stop() }
        tv.close()
    }

    private suspend fun until(condition: () -> Boolean) = withTimeout(5_000) { while (!condition()) delay(10) }
    private suspend fun status(condition: (CastStatus) -> Boolean) = withTimeout(5_000) { session.status.first(condition) }

    @Test
    fun playsFromStartToStop() = runBlocking {
        session.connect()
        assertEquals("CC1AD845", tv.last("LAUNCH")!!.path("appId").asText())
        // One connection to the device, then one to the app
        until { tv.count("CONNECT") == 2 }
        assertEquals(listOf("receiver-0", "web-${tv.app}"), tv.received.filter { it.second.path("type").asText() == "CONNECT" }.map { it.first.destination })
        assertEquals(40, status { it.volume > 0 }.volume)
        assertTrue(session.localAddress!!.isLoopbackAddress)

        session.load(media)
        val load = tv.last("LOAD")!!
        assertEquals(90.0, load.path("currentTime").asDouble())
        assertEquals(tv.app, load.path("sessionId").asText())
        load.path("media").let {
            assertEquals("http://10.0.0.2/x/y.mp4", it.path("contentId").asText())
            assertEquals("video/mp4", it.path("contentType").asText())
            assertEquals("Title", it.path("metadata").path("title").asText())
            assertEquals("http://10.0.0.2/x/p.jpg", it.path("metadata").path("images").path(0).path("url").asText())
            assertTrue(it.path("tracks").isMissingNode && it.path("hlsSegmentFormat").isMissingNode)
        }
        val started = session.status.value
        assertTrue(started.playing && !started.buffering)
        assertEquals(600_000, started.durationMs)
        // The time goes on between two messages of the device
        delay(300)
        assertTrue(started.positionNow() in 90_250..92_000, "${started.positionNow()}")

        session.pause()
        assertTrue(!status { !it.playing }.playing)
        session.play()
        status { it.playing }

        session.seek(300_000)
        assertEquals(300.0, tv.last("SEEK")!!.path("currentTime").asDouble())
        assertTrue(session.status.value.positionNow() in 300_000..301_000)

        session.setVolume(70)
        until { tv.level == 0.7 }
        session.toggleMute()
        status { it.muted && it.volume == 0 }
        // Changing the volume brings the sound back
        session.setVolume(20)
        until { tv.level == 0.2 && !tv.muted }

        session.stop()
        assertNull(tv.app)
        assertNull(session.status.value.end)
    }

    @Test
    fun sendsOnlyTheLastOfManySeeks() = runBlocking {
        session.connect()
        session.load(media)
        val seeks = (1..20).map { async { session.seek(it * 10_000L) } }
        seeks.forEach { it.await() }
        assertEquals(1, tv.count("SEEK"))
        assertEquals(200.0, tv.last("SEEK")!!.path("currentTime").asDouble())
    }

    @Test
    fun sendsSubtitlesAndFormat() = runBlocking {
        session.connect()
        session.load(media.copy(contentType = CastServer.HLS, fragmentedMp4 = true, subtitleTrackUrl = "http://10.0.0.2/x/s.vtt", subtitleLanguage = "fr"))
        val load = tv.last("LOAD")!!
        assertEquals("fmp4", load.path("media").path("hlsSegmentFormat").asText())
        val track = load.path("media").path("tracks").path(0)
        assertEquals("http://10.0.0.2/x/s.vtt", track.path("trackContentId").asText())
        assertEquals("text/vtt", track.path("trackContentType").asText())
        assertEquals("TEXT", track.path("type").asText())
        assertEquals(listOf(track.path("trackId").asInt()), load.path("activeTrackIds").map { it.asInt() })
        session.showSubtitles(false)
        assertEquals(0, tv.last("EDIT_TRACKS_INFO")!!.path("activeTrackIds").size())
    }

    @Test
    fun saysWhenTheDeviceCannotPlay() = runBlocking {
        session.connect()
        tv.onLoad = FakeReceiver.OnLoad.Refuse
        assertTrue("LOAD_FAILED" in assertFailsWith<CastLoadException> { session.load(media) }.message!!)
        tv.onLoad = FakeReceiver.OnLoad.FailLater
        assertFailsWith<CastLoadException> { session.load(media) }
        // The session is still good for another video
        tv.onLoad = FakeReceiver.OnLoad.Play
        session.load(media)
        assertTrue(session.status.value.playing)
        tv.tellMedia("IDLE", "ERROR")
        status { it.failed }
        Unit
    }

    @Test
    fun loadsAnotherVideoAndNoticesTheEnd() = runBlocking {
        session.connect()
        session.load(media)
        session.load(media.copy(startMs = 5_000))
        assertNull(session.status.value.end)
        assertTrue(session.status.value.positionNow() in 5_000..6_000)
        // Ours, so not the end of casting
        session.stopMedia()
        delay(100)
        assertNull(session.status.value.end)
        session.load(media)
        tv.tellMedia("IDLE", "FINISHED")
        assertEquals(600_000, status { it.finished }.positionNow())
    }

    @Test
    fun endsWhenStoppedOnTheTv() = runBlocking {
        session.connect()
        session.load(media)
        tv.tellMedia("IDLE", "CANCELLED")
        assertEquals(CastEnd.Elsewhere, status { it.end != null }.end)
    }

    @Test
    fun endsWhenAnotherAppTakesOver() = runBlocking {
        session.connect()
        session.load(media)
        tv.leaveApp()
        assertEquals(CastEnd.Elsewhere, status { it.end != null }.end)
    }

    @Test
    fun picksUpADroppedConnection() = runBlocking {
        session.connect()
        session.load(media)
        tv.time = 200.0
        tv.drop()
        status { it.reconnecting }
        val back = status { !it.reconnecting }
        assertNull(back.end)
        assertTrue(back.playing && back.positionNow() in 200_000..202_000, "$back")
        assertEquals(2, tv.connections)
        assertEquals(1, tv.count("LAUNCH"))
        session.pause()
        assertEquals("PAUSED", tv.state)
    }

    @Test
    fun endsWhenTheDeviceDoesNotComeBack() = runBlocking {
        session.connect()
        session.load(media)
        tv.close()
        val end = status { it.end != null }
        assertEquals(CastEnd.Lost, end.end)
        // Where it was, for playback to go on here
        assertTrue(end.positionNow() in 90_000..95_000)
    }

    @Test
    fun endsWhenItWasReplacedWhileDisconnected() = runBlocking {
        session.connect()
        session.load(media)
        tv.app = "another"
        tv.drop()
        assertEquals(CastEnd.Elsewhere, status { it.end != null }.end)
    }

    @Test
    fun keepsAskingIfTheDeviceIsThere() = runBlocking {
        session = session(heartbeatMs = 500)
        session.connect()
        until { tv.pings >= 3 }
    }

    @Test
    fun noticesASilentDevice() = runBlocking {
        session = session(heartbeatMs = 100)
        session.connect()
        session.load(media)
        tv.answersPings = false
        status { it.reconnecting || it.end != null }
        Unit
    }

    @Test
    fun failsToConnectToNothing() = runBlocking {
        val free = java.net.ServerSocket(0).use { it.localPort }
        assertFailsWith<IOException> { CastSession(InetSocketAddress(InetAddress.getLoopbackAddress(), free)).connect() }
        // Refused before any packet is sent
        assertTrue("network" in assertFailsWith<IOException> { CastSession(InetSocketAddress("8.8.8.8", 8009)).connect() }.message!!)
    }

    /** Accepting the device's own certificate must not reach any other connection of the app */
    @Test
    fun everythingElseStillRefusesTheCertificate() = runBlocking {
        session.connect()
        val url = "https://127.0.0.1:${tv.address.port}/"
        assertFailsWith<SSLException> { OkHttpClient().newCall(Request.Builder().url(url).build()).execute() }
        assertFailsWith<SSLException> { (java.net.URI(url).toURL().openConnection() as HttpsURLConnection).responseCode }
        Unit
    }
}
