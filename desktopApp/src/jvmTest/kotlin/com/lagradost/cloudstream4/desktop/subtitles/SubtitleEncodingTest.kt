package com.lagradost.cloudstream4.desktop.subtitles

import com.lagradost.cloudstream4.desktop.TestHome
import com.lagradost.cloudstream4.desktop.cast.WebVtt
import com.lagradost.cloudstream4.desktop.data.SubtitleProviders
import com.lagradost.cloudstream4.desktop.data.subtitleText
import com.lagradost.cloudstream4.desktop.player.SubtitleCues
import com.lagradost.cloudstream4.desktop.player.SubtitleSync
import com.lagradost.cloudstream4.desktop.subtitles.words.WordLines
import com.lagradost.cloudstream4.desktop.subtitles.EncodingSamples.srt
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.Charset
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SubtitleEncodingTest {
    private val temp = Files.createTempDirectory("encodings").toFile()

    @AfterTest
    fun cleanUp() {
        temp.deleteRecursively()
    }

    private val unicode = listOf("UTF-8", "UTF-16LE", "UTF-16BE")
    private fun String.of(charset: String) = toByteArray(Charset.forName(charset))
    private fun samples(code: String) = EncodingSamples.all.first { it.code == code }.lines

    /** What of [texts] in [charset] is read as something else */
    private fun misread(texts: List<String>, charset: String, hint: String? = null) =
        texts.filter { text -> text.any { it.code >= 0x80 } && SubtitleEncoding.decode(text.of(charset), hint) != text }

    private val hints = listOf(null, "en", "fr", "zh-cn", "ja", "ko", "ru", "pl", "tr", "ar", "he", "th")

    @Test
    fun `every language is recognised in all of its encodings, whatever the file is labelled`() {
        for (language in EncodingSamples.all) for (charset in language.charsets + unicode) for (hint in hints + language.code) {
            val texts = listOf(srt(language.lines), srt(language.lines, "\n")) + language.lines.windowed(3).map { srt(it) }
            assertEquals(emptyList(), misread(texts, charset, hint), "${language.code} in $charset as $hint")
        }
    }

    @Test
    fun `a file of a single line is enough`() {
        for (language in EncodingSamples.all) for (charset in language.charsets + unicode)
            assertEquals(emptyList(), misread(language.lines.map { srt(listOf(it)) }, charset), "${language.code} in $charset")
    }

    @Test
    fun `a few lines in a file of another language are enough`() {
        for (language in EncodingSamples.all) for (charset in language.charsets) {
            val files = language.lines.windowed(2).map { srt(EncodingSamples.english + it + EncodingSamples.english) }
            assertEquals(emptyList(), misread(files, charset), "${language.code} in $charset")
        }
    }

    @Test
    fun `smaller languages are read right when the file is labelled`() {
        for (language in EncodingSamples.hinted) for (charset in language.charsets)
            assertEquals(emptyList(), misread(listOf(srt(language.lines)), charset, language.code), "${language.code} in $charset")
    }

    @Test
    fun `files of two languages`() {
        val chinese = samples("zh-cn")
        assertEquals(emptyList(), misread(listOf(EncodingSamples.ass(chinese.zip(EncodingSamples.english))), "GBK"))
        assertEquals(emptyList(), misread(listOf(EncodingSamples.ass(samples("zh-tw").zip(EncodingSamples.english))), "Big5"))
        // Fan groups keep the Japanese line, GBK has kana too
        assertEquals(emptyList(), misread(listOf(EncodingSamples.ass(chinese.zip(samples("ja")))), "GB18030"))
    }

    @Test
    fun `very short ones`() {
        for ((charset, texts) in mapOf(
            "GBK" to listOf("是", "你好", "快跑！", "李小龙", "“别动！”", "北京 2008"),
            "Big5" to listOf("好", "謝謝", "「走吧。」"),
            "Big5-HKSCS" to listOf("唔係啊，我哋聽日先去。", "佢冇食飯咩？"),
            "Shift_JIS" to listOf("はい", "♪ 月の光 ♪"),
            "EUC-KR" to listOf("네", "아니요"),
            "windows-1251" to listOf("Нет!", "ПРИВЕТ", "СТОЙ, СТРЕЛЯТЬ БУДУ!"),
            "windows-1252" to listOf(
                "À l’aide !", "Été", "é", "L’île", "“Hello”", "I don’t…", "OÙ ÇA ?", "DÉJÀ VU", "¿Qué?", "¿Eliminar?", "«\u00A0À\u00A0»", "Cos’è?", "1,5×",
                "– À moi ?\u00A0– Oui.", "30 °C à l’ombre", "Þú ert góð, það er satt.", "© 2009 «Studio»",
            ),
        )) assertEquals(emptyList(), misread(texts.map { srt(listOf(it)) }, charset), charset)
    }

    @Test
    fun `valid UTF-8 always stays that`() {
        for (language in EncodingSamples.all + EncodingSamples.hinted) for (hint in hints)
            assertEquals(Charsets.UTF_8, SubtitleEncoding.of(srt(language.lines).toByteArray(), hint))
        // Two characters of GBK are the bytes of one in UTF-8
        assertEquals(Charsets.UTF_8, SubtitleEncoding.of("é".toByteArray(), "zh-cn"))
        assertEquals(Charsets.UTF_8, SubtitleEncoding.of(ByteArray(0)))
        assertEquals("", SubtitleEncoding.decode(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())))
    }

    @Test
    fun `marks at the start are read and dropped`() {
        val text = srt(samples("zh-cn"))
        for (charset in unicode) assertEquals(text, SubtitleEncoding.decode("\uFEFF$text".of(charset), "fr"))
    }

    @Test
    fun `one damaged character does not cost the others`() {
        val text = srt(samples("zh-cn"))
        val bytes = text.toByteArray()
        bytes[bytes.indexOfFirst { it < 0 }] = 'x'.code.toByte()
        assertEquals(text.lines().drop(3), SubtitleEncoding.decode(bytes).lines().drop(3))
        // Cut off in the middle of the last one
        val cut = srt(samples("zh-cn"), "\n").trimEnd('\n').of("GBK")
        val read = SubtitleEncoding.decode(cut.copyOf(cut.size - 1))
        assertEquals(srt(samples("zh-cn"), "\n").lines().dropLast(2), read.lines().dropLast(1))
    }

    @Test
    fun `a line someone added in another encoding`() {
        val added = "\nTraduit par Léo\n"
        val chinese = srt(samples("zh-cn"), "\n")
        assertEquals(chinese + added, SubtitleEncoding.decode(chinese.toByteArray() + added.of("windows-1252")))
    }

    @Test
    fun `random bytes are no trouble`() {
        val random = java.util.Random(7)
        repeat(200) { SubtitleEncoding.decode(ByteArray(random.nextInt(600)).also(random::nextBytes), hints[it % hints.size]) }
        assertFalse(SubtitleEncoding.decode(ByteArray(50)).isEmpty())
    }

    private fun zip(files: List<Pair<String, ByteArray>>, names: String): ByteArray = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out, Charset.forName(names)).use { zip ->
            files.forEach { (name, bytes) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
    }.toByteArray()

    @Test
    fun `a zip with Chinese names and files`() {
        val lines = samples("zh-cn")
        for (names in listOf("GBK", "UTF-8")) {
            val files = List(12) { i -> "小镇 第${i + 1}集.srt" to srt(lines.drop(i)).of("GBK") }
            assertEquals(srt(lines.drop(4)), SubtitleProviders.fromZip(zip(files, names), 1, 5, "zh-cn"), names)
        }
    }

    @Test
    fun `everything that reads a file gets the same text`() {
        TestHome.use()
        val lines = samples("zh-tw")
        val file = File(temp, "Film.zh.srt").apply { writeBytes(srt(lines).of("Big5")) }
        assertFalse(SubtitleFiles.isReadByAll(file, "zh-cn"))
        val copy = SubtitleFiles.readable(file, "zh-cn")
        assertEquals(srt(lines), copy.readText())
        assertEquals(copy, SubtitleFiles.readable(copy, "zh-cn"), "a file in UTF-8 is used as it is")
        for (read in listOf(file, copy)) {
            assertEquals(lines, SubtitleCues.read(read).texts().toList())
            assertTrue(WordLines.read(read).chinese)
            assertTrue(lines.all { it in WebVtt.convert(read) })
            assertEquals(lines.size, SubtitleSync.cues(read).size)
        }
        val wide = File(temp, "wide.srt").apply { writeBytes(srt(lines).of("UTF-16LE")) }
        assertEquals(lines.size, SubtitleSync.cues(wide).size)
        assertEquals("Ça va ?", subtitleText("Ça va ?".of("windows-1252"), "zh-cn"))
    }

    @Test
    fun `finds what is next to a download`() {
        for (name in listOf("Film.mkv", "Film.zh.srt", "Film.srt", "Film.txt", "Filmed.srt", "Other.srt")) File(temp, name).writeText("x")
        assertEquals(listOf("Film.srt" to "Film.srt", "zh" to "Film.zh.srt"), SubtitleFiles.nextTo(File(temp, "Film.mkv")).map { it.first to it.second.name })
    }
}
