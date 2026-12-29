package com.lagradost.cloudstream4.desktop.subtitles

import androidx.compose.ui.text.font.FontStyle
import com.lagradost.cloudstream4.desktop.player.StreamProxy
import com.lagradost.cloudstream4.desktop.player.SubtitleCues
import com.lagradost.cloudstream4.desktop.player.Track
import com.lagradost.cloudstream4.desktop.player.preview.PreviewBytes
import com.lagradost.cloudstream4.desktop.player.preview.PreviewGuard
import com.lagradost.cloudstream4.desktop.player.preview.PreviewUnsupported
import com.lagradost.cloudstream4.desktop.subtitles.inside.InsideReader
import com.lagradost.cloudstream4.desktop.subtitles.inside.InsideSubtitles
import com.lagradost.cloudstream4.desktop.subtitles.inside.TextFormat
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InsideSubtitlesTest {
    private val dir: File = Files.createTempDirectory("inside").toFile()
    private val servers = mutableListOf<HttpServer>()

    @AfterTest
    fun cleanUp() {
        servers.forEach { it.stop(0) }
        dir.deleteRecursively()
    }

    /** What reads the film, and ends a reader that would never end by itself */
    private class Film(private val data: ByteArray) : PreviewBytes {
        var reads = 0
        override fun read(position: Long, length: Int, ahead: Int): ByteArray {
            check(++reads < 300_000) { "It reads without an end" }
            check(length in 0..64 * 1024 * 1024) { "It asks for $length bytes" }
            val from = position.coerceIn(0, data.size.toLong()).toInt()
            return data.copyOfRange(from, minOf(from.toLong() + length, data.size.toLong()).toInt())
        }
    }

    private val talk = listOf(
        FilmLine(1_000, 2_500, "Where have you been?"), FilmLine(4_200, 6_000, "Out.\n<i>All night.</i>"),
        FilmLine(12_000, 13_000, "Then -> you know."), FilmLine(61_500, 64_000, "Nobody leaves."),
    )
    private val chinese = listOf("你昨天晚上去哪儿了？", "我告诉过你不要打开那扇门。", "我们只有十分钟，也许更少。", "找到钥匙之前谁也不许走。").mapIndexed { i, it -> FilmLine(1_500L + i * 4_000, 4_000L + i * 4_000, it) }

    private fun tracks(vararg names: Pair<Int, String>) = names.map { (id, name) -> Track(id, name) }

    private fun local(film: ByteArray) = InsideSubtitles(true, "test", PreviewGuard(isLocal = true), dir) { Film(film) }

    private fun cues(film: ByteArray, id: Int = 3, name: String = "Track 1 - [English]"): SubtitleCues? =
        runBlocking { local(film).whole(id, tracks(id to name)) }?.let(SubtitleCues::read)

    private fun assertTalk(found: SubtitleCues?) {
        assertEquals(listOf("Where have you been?", "Out.\nAll night.", "Then -> you know.", "Nobody leaves."), assertNotNull(found).texts().toList())
        assertEquals(talk.map { it.startMs to it.endMs }, found.cues.map { it.startMs to it.endMs as Long? })
        assertTrue(found.cues[1].text.spanStyles.any { it.item.fontStyle == FontStyle.Italic })
    }

    @Test
    fun `the lines of a Matroska file are where its index says`() {
        for (sizeLength in 3..8) assertTalk(cues(SmallMkv.film(listOf(SmallMkv.Track(3, "S_TEXT/UTF8", talk)), sizeLength = sizeLength)))
    }

    @Test
    fun `a Matroska file without places or lines in its index is read from start to end`() {
        val track = listOf(SmallMkv.Track(3, "S_TEXT/UTF8", talk))
        assertTalk(cues(SmallMkv.film(track, indexed = false)))
        assertTalk(cues(SmallMkv.film(track, exact = false)))
    }

    @Test
    fun `packed lines are unpacked`() {
        assertTalk(cues(SmallMkv.film(listOf(SmallMkv.Track(3, "S_TEXT/UTF8", talk, packing = SmallMkv.zlibPacking, pack = SmallMkv::zlib)))))
        val prefix = "Say: ".toByteArray()
        val found = cues(SmallMkv.film(listOf(SmallMkv.Track(3, "S_TEXT/UTF8", talk, packing = SmallMkv.prefixPacking(prefix)))))
        assertEquals("Say: Where have you been?", found?.texts()?.first())
    }

    @Test
    fun `a line without an end stays until the next one, but not forever`() {
        val lines = listOf(FilmLine(1_000, null, "One"), FilmLine(3_000, null, "Two"), FilmLine(30_000, null, "Three"))
        val found = assertNotNull(cues(SmallMkv.film(listOf(SmallMkv.Track(3, "S_TEXT/UTF8", lines)))))
        assertEquals(listOf(3_000L, 8_000L, 35_000L), found.cues.map { it.endMs })
    }

    @Test
    fun `ASS keeps its styles and the text its commas`() = runBlocking {
        val header = "[Script Info]\nScriptType: v4.00+\n\n[V4+ Styles]\nFormat: Name, Alignment\nStyle: Sign,8\n\n[Events]\nFormat: Layer, Start, End, Style, Text\n"
        val lines = listOf(FilmLine(1_000, 2_500, "0,0,Default,,0,0,0,,Où, quand, comment ?"), FilmLine(1_000, 3_000, "1,2,Sign,,0,0,0,,{\\pos(10,10)}PANNEAU"), FilmLine(9_000, 9_500, "nothing"))
        val file = assertNotNull(local(SmallMkv.film(listOf(SmallMkv.Track(5, "S_TEXT/ASS", lines, "fre", header)))).whole(5, tracks(5 to "Track 1 - [French]")))
        assertEquals("ass", file.extension)
        val text = file.readText()
        assertTrue("Style: Sign,8" in text)
        assertEquals(1, Regex("""\[Events]""").findAll(text).count())
        assertTrue("Dialogue: 0,0:00:01.00,0:00:02.50,Default,,0,0,0,,Où, quand, comment ?" in text)
        assertTrue("Dialogue: 2,0:00:01.00,0:00:03.00,Sign,,0,0,0,,{\\pos(10,10)}PANNEAU" in text)
        assertEquals(setOf("Où, quand, comment ?", "PANNEAU"), SubtitleCues.read(file).texts().toSet())
    }

    @Test
    fun `lines in an old encoding are recognised`() {
        val lines = chinese.map { FilmLine(it.startMs, it.endMs, it.text.toString(Charsets.UTF_8).toByteArray(charset("GB18030"))) }
        val found = cues(SmallMkv.film(listOf(SmallMkv.Track(3, "S_TEXT/UTF8", lines, "chi"))), name = "Track 1 - [Chinese]")
        assertEquals(chinese.map { it.text.toString(Charsets.UTF_8) }, found?.texts()?.toList())
    }

    @Test
    fun `pictures and encrypted tracks are left to VLC`() {
        val encrypted = SmallMkv.el(0x6D80, SmallMkv.el(0x6240, SmallMkv.el(0x5033, byteArrayOf(1), 1), 1), 1)
        val film = SmallMkv.film(listOf(SmallMkv.Track(3, "S_HDMV/PGS", talk), SmallMkv.Track(4, "S_TEXT/UTF8", talk, packing = encrypted), SmallMkv.Track(5, "S_TEXT/UTF8", talk)))
        assertEquals(listOf(5L), InsideReader.of(Film(film)).tracks.map { it.number })
        val inside = local(film)
        val names = listOf(Track(-1, "Disable"), Track(3, "Pictures", isPicture = true), Track(4, "Track 2 - [English]"), Track(5, "Track 3 - [English]"), Track(6, "Track 4 - [French]"))
        // One that came as a file is there as such already
        assertEquals(listOf("Track 2 - [English]", "Track 3 - [English]"), inside.files(names, setOf(6)).map { it.lang })
        assertNull(runBlocking { inside.whole(4, names) })
        assertEquals(listOf("Track 3 - [English]"), inside.files(names, setOf(6)).map { it.lang })
    }

    @Test
    fun `the lines of an MP4 file are where its tables say`() {
        // The tags are text there, the styles come after it
        val lines = talk.mapIndexed { i, line -> if (i == 1) FilmLine(line.startMs, line.endMs, "Out.\nAll night.") else line }
        val styles = mapOf(1 to listOf(SmallMp4.Style(5, 15, 2)))
        for (perChunk in 1..4) for (isLong in listOf(false, true)) assertTalk(cues(SmallMp4.film(lines, styles, perChunk = perChunk, isLong = isLong)))
        assertEquals(TextFormat.Plain to "eng", InsideReader.of(Film(SmallMp4.film(lines))).tracks.single().let { it.format to it.language })
        // The track waits for the video
        assertEquals(1_500L, cues(SmallMp4.film(lines, delayMs = 500))?.cues?.first()?.startMs)
    }

    @Test
    fun `VLC's tracks are found by their order, when all languages agree`() {
        val tracks = listOf(SmallMkv.Track(3, "S_TEXT/UTF8", talk), SmallMkv.Track(4, "S_HDMV/PGS", talk, "fre"), SmallMkv.Track(5, "S_TEXT/UTF8", chinese, "chi"))
        val film = InsideReader.of(Film(SmallMkv.film(tracks))).all
        fun match(id: Int, vararg names: Track) = InsideSubtitles.match(id, names.toList(), film)?.number
        val english = Track(2, "Track 1 - [English]")
        val french = Track(3, "Track 2 - [French]", isPicture = true)
        val named = Track(4, "简体 - [Chinese]")
        val file = Track(5, "Track 4")
        // As VLC 3.0 numbers them, with a file it opened next to the video
        assertEquals(3L, match(2, Track(-1, "Disable"), english, french, named, file))
        assertEquals(5L, match(4, Track(-1, "Disable"), english, french, named, file))
        assertNull(match(3, english, french, named))
        assertNull(match(5, english, french, named, file))
        assertNull(match(4, english, named), "One is missing")
        assertNull(match(2, english, Track(3, "Track 2 - [German]"), named), "They are others")
        assertNull(match(2, english, french, Track(4, "Track 3 - [Chinese]", isPicture = true)))
    }

    /** All that can be read of a film, as the app does it */
    private fun readAll(film: ByteArray) {
        val bytes = Film(film)
        val reader = InsideReader.of(bytes)
        for (track in reader.tracks) {
            val places = reader.index(track)
            places?.forEach { reader.lineAt(track, it, bytes) }
            if (places == null) reader.startFor(0)?.let { start -> reader.follow(track, start, bytes, { true }) {} }
        }
    }

    @Test
    fun `damaged files end in an exception at most`() {
        val tracks = listOf(SmallMkv.Track(3, "S_TEXT/UTF8", talk, packing = SmallMkv.zlibPacking, pack = SmallMkv::zlib), SmallMkv.Track(4, "S_TEXT/ASS", chinese, "chi", "[Script Info]"))
        val films = listOf(
            SmallMkv.film(tracks, padding = 20), SmallMkv.film(tracks, padding = 20, indexed = false), SmallMp4.film(talk, mapOf(1 to listOf(SmallMp4.Style(0, 4, 3)))),
        )
        val random = Random(4)
        var failed = 0
        for (film in films) repeat(4_000) { round ->
            val broken = if (round % 8 == 0) film.copyOf(random.nextInt(film.size)) else film.copyOf()
            // Where the zeros of the video are nothing would happen
            repeat(1 + random.nextInt(6)) { if (broken.isNotEmpty()) broken[random.nextInt(broken.size)] = listOf(0, 1, 0x7f, 0x80, 0xff, random.nextInt(256)).random(random).toByte() }
            try {
                readAll(broken)
            } catch (e: IllegalStateException) {
                throw e
            } catch (_: Exception) {
                failed++
            }
        }
        assertTrue(failed in 100..11_000, "$failed")
    }

    @Test
    fun `sizes and counts are not believed`() {
        // A few bytes that unpack to a hundred megabytes
        val bomb = SmallMkv.zlib(ByteArray(100_000_000))
        val lines = talk + FilmLine(20_000, 21_000, bomb)
        val packed = SmallMkv.Track(3, "S_TEXT/UTF8", lines, packing = SmallMkv.zlibPacking) { if (it === bomb) bomb else SmallMkv.zlib(it) }
        assertTalk(cues(SmallMkv.film(listOf(packed))))
        // Two thousand million lines in a table of four
        val film = SmallMp4.film(talk)
        val at = film.toString(Charsets.ISO_8859_1).indexOf("stsz") + 12
        for (i in 0..3) film[at + i] = 0x7f
        assertNull(cues(film))
    }

    // A stream

    private class Asked(val from: Long, val length: Long, val key: String?)

    private fun serve(film: ByteArray, asked: MutableList<Asked>, answer: Int = 206): String {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).also(servers::add)
        server.executor = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
        server.createContext("/") { exchange ->
            val (from, to) = exchange.requestHeaders.getFirst("Range").removePrefix("bytes=").split('-').map { it.toLong() }
            val part = if (answer != 206) film else film.copyOfRange(from.toInt().coerceAtMost(film.size), (to + 1).coerceIn(from.coerceAtMost(film.size.toLong()), film.size.toLong()).toInt())
            asked += Asked(from, part.size.toLong(), exchange.requestHeaders.getFirst("X-Key"))
            if (answer == 206) exchange.responseHeaders.add("Content-Range", "bytes $from-${from + part.size - 1}/${film.size}")
            exchange.sendResponseHeaders(answer, part.size.toLong())
            runCatching { exchange.responseBody.use { it.write(part) } }
        }
        server.start()
        return "http://127.0.0.1:${server.address.port}/film"
    }

    /** One that has played well for a while */
    private fun playing(atMs: Long, now: () -> Long = { 1_000_000 }): PreviewGuard {
        var time = 0L
        return PreviewGuard(isLocal = false) { now() + time }.apply {
            buffering(false)
            for (i in 0..6) time(atMs - 6_000 + i * 1_000)
            time = 10_000
        }
    }

    private val longTalk = List(200) { FilmLine(it * 4_000L, it * 4_000L + 2_000, "Line $it of the film") }

    @Test
    fun `of a stream only the lines around where it plays are read`() = runBlocking {
        val film = SmallMkv.film(listOf(SmallMkv.Track(3, "S_TEXT/UTF8", longTalk)), padding = 60_000, clusterMs = 4_000)
        val asked = CopyOnWriteArrayList<Asked>()
        val url = serve(film, asked)
        val inside = InsideSubtitles.ofStream("test", null, playing(400_000), dir) { StreamProxy.proxy(url, mapOf("X-Key" to "secret"), "") }
        inside.time(400_000)
        val names = tracks(3 to "Track 1 - [English]")
        val subtitle = inside.files(names).single()
        val file = withTimeout(20_000) { inside.growing(subtitle, names).firstOrNull() }
        val times = SubtitleCues.read(assertNotNull(file)).cues.map { it.startMs }
        assertTrue(400_000L in times && times.all { it in 385_000..450_000 }, "$times")
        // Its head and index, then one small request for each line
        assertTrue(asked.size <= times.size + 5 && asked.sumOf { it.length } < film.size / 20, "${asked.size} requests, ${asked.sumOf { it.length }} of ${film.size} bytes")
        assertTrue(asked.all { it.key == "secret" })

        val percents = mutableListOf<Int>()
        val whole = SubtitleCues.read(assertNotNull(withTimeout(20_000) { inside.whole(subtitle, names, percents::add) }))
        assertEquals(longTalk.map { it.startMs }, whole.cues.map { it.startMs })
        assertTrue(percents == percents.sorted() && percents.last() == 100)
        assertTrue(asked.size <= longTalk.size + 5, "Nothing is read twice: ${asked.size}")
        inside.close()
        assertTrue(inside.files(names).isEmpty())
    }

    @Test
    fun `a file is still there for somebody who is slow to read it`() = runBlocking {
        val film = SmallMkv.film(listOf(SmallMkv.Track(3, "S_TEXT/UTF8", longTalk)), padding = 1_000, clusterMs = 4_000)
        val url = serve(film, CopyOnWriteArrayList())
        val inside = InsideSubtitles.ofStream("test", null, playing(400_000), dir) { url }
        inside.time(400_000)
        val names = tracks(3 to "Track 1 - [English]")
        var files = 0
        withTimeout(20_000) {
            inside.growing(inside.files(names).single(), names).take(3).collect { file ->
                files++
                delay(400)
                assertTrue(file.isFile, "file $files is gone")
            }
        }
        assertEquals(3, files)
        inside.close()
    }

    @Test
    fun `a stream without an index is only read along when that was asked for`() = runBlocking {
        val film = SmallMkv.film(listOf(SmallMkv.Track(3, "S_TEXT/UTF8", longTalk)), indexed = false, padding = 100_000, clusterMs = 4_000)
        val asked = CopyOnWriteArrayList<Asked>()
        val url = serve(film, asked)
        val inside = InsideSubtitles.ofStream("test", null, playing(400_000), dir) { url }
        inside.time(400_000)
        val names = tracks(3 to "Track 1 - [English]")
        val subtitle = inside.files(names).single()
        assertNull(withTimeout(20_000) { inside.growing(subtitle, names, mayFollow = false).firstOrNull() })
        assertNull(withTimeout(20_000) { inside.whole(subtitle, names) })
        assertEquals(listOf(subtitle), inside.files(names))
        val file = withTimeout(20_000) { inside.growing(subtitle, names).firstOrNull() }
        assertTrue(400_000L in SubtitleCues.read(assertNotNull(file)).cues.map { it.startMs })
        assertTrue(asked.sumOf { it.length } < film.size, "${asked.sumOf { it.length }} of ${film.size}")
        inside.close()
    }

    @Test
    fun `a host that says no is not asked again`() = runBlocking {
        val film = SmallMkv.film(listOf(SmallMkv.Track(3, "S_TEXT/UTF8", talk)))
        val names = tracks(3 to "Track 1 - [English]")
        // One that refuses, and one that would send all of the film
        for (answer in listOf(403, 200)) {
            val asked = CopyOnWriteArrayList<Asked>()
            val url = serve(film, asked, answer)
            val inside = InsideSubtitles.ofStream("test", null, playing(20_000), dir) { url }
            val subtitle = inside.files(names).single()
            assertNull(withTimeout(20_000) { inside.whole(subtitle, names) })
            assertNull(withTimeout(20_000) { inside.growing(subtitle, names).firstOrNull() })
            assertEquals(1, asked.size)
            assertTrue(inside.files(names).isEmpty())
            inside.close()
        }
    }

    @Test
    fun `nothing is asked for while the player waits for the video`() {
        val guard = playing(20_000)
        guard.buffering(true)
        val asked = CopyOnWriteArrayList<Asked>()
        val url = serve(SmallMkv.film(listOf(SmallMkv.Track(3, "S_TEXT/UTF8", talk))), asked)
        val inside = InsideSubtitles.ofStream("test", null, guard, dir) { url }
        val names = tracks(3 to "Track 1 - [English]")
        assertNull(runBlocking { kotlinx.coroutines.withTimeoutOrNull(1_000) { inside.whole(3, names) } })
        assertTrue(asked.isEmpty())
        assertFalse(inside.files(names).isEmpty())
        inside.close()
    }

    @Test
    fun `other files are no video with subtitles`() {
        for (start in listOf("#EXTM3U\n", "G".repeat(400), "", "RIFF    AVI ")) {
            assertTrue(runCatching { InsideReader.of(Film(start.toByteArray())) }.exceptionOrNull() is PreviewUnsupported)
        }
    }
}
