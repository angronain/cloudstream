package com.lagradost.cloudstream4.desktop.translate

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream4.desktop.player.SubtitleCues
import com.lagradost.cloudstream4.desktop.player.translate.LiveTranslation
import com.lagradost.cloudstream4.desktop.player.translate.Sentences
import com.lagradost.cloudstream4.desktop.player.translate.SharedEngine
import com.lagradost.cloudstream4.desktop.player.translate.SubtitleTranslator
import com.lagradost.cloudstream4.desktop.player.translate.TargetLanguage
import com.lagradost.cloudstream4.desktop.player.translate.TranslationCache
import com.lagradost.cloudstream4.desktop.player.translate.TranslationCheck
import com.lagradost.cloudstream4.desktop.player.translate.TranslationCheck.Problem
import com.lagradost.cloudstream4.desktop.player.translate.TranslationEngine
import com.lagradost.cloudstream4.desktop.player.translate.TranslationEngineException
import com.lagradost.cloudstream4.desktop.player.translate.TranslationPrompt
import com.lagradost.cloudstream4.desktop.player.translate.TranslationRequest
import com.lagradost.cloudstream4.desktop.player.translate.TranslationSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** With an engine that only puts "fr" before each word, or does what a test says */
class SubtitleTranslatorTest {
    private val temp = Files.createTempDirectory("translate").toFile()
    private val cache = TranslationCache(File(temp, "cache"))

    @AfterTest
    fun cleanUp() {
        temp.deleteRecursively()
    }

    private class Fake(val takesMs: Long = 0, val change: (sentence: String, alone: Boolean) -> String? = { text, _ -> french(text) }) : TranslationEngine {
        override val model = "fake"
        val asked = CopyOnWriteArrayList<List<String>>()
        @Volatile var closed = 0

        override suspend fun answer(request: TranslationRequest): String {
            val lines = request.prompt.substringAfter("[Source Text]\n").lines().map { it.substringAfter("| ") }
            asked += lines
            delay(takesMs)
            return lines.mapIndexedNotNull { i, line -> change(line, lines.size == 1)?.let { "${i + 1}| $it" } }.joinToString("\n")
        }

        override fun close() {
            closed++
        }
    }

    private fun sentences(count: Int) = Sentences.of(cuesOf(*Array(count) { "This is line number $it." })).all

    private fun translator(count: Int, engine: Fake, position: () -> Long = { 0 }, rests: Boolean = false, into: MutableMap<Int, String>) =
        SubtitleTranslator(sentences(count), TargetLanguage.French, engine, cache, position, rests, watchMs = 5) { into += it }

    @Test
    fun `everything is translated once and kept`() = runBlocking {
        val answers = HashMap<Int, String>()
        val engine = Fake()
        translator(3_000, engine, into = answers).run()
        assertEquals((0 until 3_000).associateWith { french("This is line number $it.") }, answers)
        assertEquals(3_000, engine.asked.sumOf { it.size })
        // The first ones come sooner in a small block
        assertEquals(3, engine.asked.first().size)
        assertEquals(8, engine.asked[1].size)
        val again = Fake()
        val kept = HashMap<Int, String>()
        translator(3_000, again, into = kept).run()
        assertEquals(answers, kept)
        assertTrue(again.asked.isEmpty())
    }

    @Test
    fun `it starts at the video and does what was before it last`() = runBlocking {
        val engine = Fake()
        translator(100, engine, position = { 50 * 2_100L + 10 }, into = HashMap()).run()
        assertEquals("This is line number 50.", engine.asked.first().first())
        assertEquals("This is line number 0.", engine.asked.first { it.any { line -> line.endsWith(" 0.") } }.first())
        assertEquals(100, engine.asked.flatten().toSet().size)
    }

    @Test
    fun `a jump stops the block and goes on there`() = runBlocking {
        var position = 0L
        val engine = Fake(takesMs = 150)
        val answers = HashMap<Int, String>()
        val job = launch(Dispatchers.Default) { translator(2_000, engine, position = { position }, into = answers).run() }
        delay(220)
        position = 1_500 * 2_100L
        withTimeout(3_000) { while (engine.asked.none { "This is line number 1500." in it }) delay(5) }
        assertTrue(engine.asked.size <= 4, "${engine.asked}")
        job.cancelAndJoin()
        // What was made stays for the next time
        assertEquals(answers, cache.read(TranslationCache.key(sentences(2_000).map { it.text }, TargetLanguage.French, "fake"), 2_000))
    }

    @Test
    fun `far ahead of the video it rests`() = runBlocking {
        val starts = CopyOnWriteArrayList<Long>()
        val engine = Fake(takesMs = 40)
        val timed = object : TranslationEngine by engine {
            override suspend fun answer(request: TranslationRequest): String {
                starts += System.nanoTime()
                return engine.answer(request)
            }
        }
        val job = launch(Dispatchers.Default) {
            SubtitleTranslator(sentences(2_000), TargetLanguage.French, timed, cache, { 0 }, rests = true, watchMs = 5) {}.run()
        }
        withTimeout(20_000) { while (starts.size < 30) delay(5) }
        job.cancelAndJoin()
        // Five minutes are 143 of these lines, about 19 blocks
        fun perBlock(from: Int, to: Int) = (starts[to] - starts[from]) / 1_000_000 / (to - from)
        assertTrue(perBlock(21, 28) > perBlock(2, 12) * 3 / 2, "${perBlock(2, 12)} ms and ${perBlock(21, 28)} ms")
    }

    @Test
    fun `a bad answer is asked for once more alone and then the original stays`() = runBlocking {
        val engine = Fake { text, alone ->
            when {
                text.endsWith(" 2.") -> if (alone) "Deux." else null
                text.endsWith(" 4.") -> text
                else -> french(text)
            }
        }
        val answers = HashMap<Int, String>()
        translator(6, engine, into = answers).run()
        assertEquals("Deux.", answers[2])
        assertEquals("", answers[4])
        assertEquals(6, answers.size)
        assertEquals(1, engine.asked.count { it == listOf("This is line number 4.") })
    }

    @Test
    fun `a sign that is drawn again and again is translated once`() = runBlocking {
        val engine = Fake()
        val answers = HashMap<Int, String>()
        val all = Sentences.of(cuesOf(*Array(200) { "Police station" }, every = 40, length = 40)).all
        SubtitleTranslator(all, TargetLanguage.French, engine, cache, { 0 }, false, watchMs = 5) { answers += it }.run()
        assertEquals(1, engine.asked.sumOf { it.size })
        assertEquals(200, answers.size)
    }

    @Test
    fun `answers that are no translation are found`() {
        fun problem(source: String, answer: String?, target: TargetLanguage = TargetLanguage.French) = TranslationCheck.problem(source, answer, target)
        assertNull(problem("Are you coming with us?", "Tu viens avec nous ?"))
        assertNull(problem("Are you coming with us?", "你跟我们一起去吗？", TargetLanguage.Chinese))
        assertNull(problem("Anna?", "Anna ?"))
        assertNull(problem("Call the FBI, Marcel!", "快打给FBI，Marcel！", TargetLanguage.Chinese))
        assertEquals(Problem.Empty, problem("Hello.", null))
        assertEquals(Problem.Empty, problem("Hello.", " ... "))
        assertEquals(Problem.Copied, problem("Are you coming with us?", "Are you coming with us?"))
        assertEquals(Problem.TooLong, problem("Hello.", "Bonjour ".repeat(20)))
        assertEquals(Problem.TooShort, problem("I have told you again and again that you must not go into that old house alone.", "Oui."))
        assertEquals(Problem.WrongScript, problem("Are you coming with us?", "你跟我们一起去吗？"))
        assertEquals(Problem.WrongScript, problem("Are you coming with us?", "Tu viens avec nous ?", TargetLanguage.Chinese))
        assertEquals(Problem.WrongScript, problem("今日は学校に行きます。", "今日は学校に行きます。", TargetLanguage.Chinese))
        assertEquals(Problem.NotATranslation, problem("Hello.", "[Source Text]"))
    }

    @Test
    fun `the prompt asks for as many numbered lines as there are sentences`() {
        val request = TranslationPrompt.of(listOf("One | two.", "Three\nfour."), listOf("Before."), TargetLanguage.Chinese)
        assertTrue("1| One / two.\n2| Three four." in request.prompt)
        assertTrue("Simplified Chinese" in request.prompt && "Before." in request.prompt)
        assertEquals("root ::= \"1| \" line \"\\n\" \"2| \" line\nline ::= [^\\n|]+", request.grammar)
        assertEquals(listOf("一", null, "三"), TranslationPrompt.parse("1| 一\n3｜ 三", 3))
    }

    @Test
    fun `the cache stays small and a broken file is no reason to fail`() {
        val small = TranslationCache(File(temp, "small"), maxBytes = 3_000)
        repeat(20) { n -> small.write("key$n", 40, (0 until 40).associateWith { "$n ${it * 7919 * (n + 1)}" }) }
        assertTrue(File(temp, "small").listFiles()!!.sumOf { it.length() } <= 3_000)
        assertEquals(40, small.read("key19", 40).size)
        assertTrue(small.read("key19", 41).isEmpty())
        File(temp, "small/key19.json.gz").writeText("broken")
        assertTrue(small.read("key19", 40).isEmpty())
    }

    @Test
    fun `the original shows until the translation is there and it follows a moved subtitle`() = runBlocking {
        val engine = Fake()
        val shared = SharedEngine { engine }
        val cues = cuesOf(*Array(30) { "This is line number $it." })
        val live = LiveTranslation(source(), "fr", TargetLanguage.French, SubtitleCues(cues), shared, cache)
        assertEquals("This is line number 0.", live.cues.at(100).single().text.text)
        live.hidesPending = true
        assertTrue(live.cues.at(100).isEmpty())
        live.move(SubtitleCues(cues.map { it.copy(startMs = it.startMs * 2, endMs = it.endMs * 2) }))
        // Line 10 of the moved subtitle
        live.run({ 10 * 4_200L + 10 })
        assertEquals("This is line number 10.", engine.asked.first().first())
        assertEquals(LiveTranslation.State.Done, live.state)
        assertEquals(1f, live.progress)
        assertEquals(french("This is line number 10."), live.cues.at(10 * 4_200L + 10).single().text.text.replace('\n', ' '))
        assertEquals(1, engine.closed)
        val again = SubtitleCues.read(live.file())
        assertEquals(live.cues.cues, again.cues)
    }

    @Test
    fun `an engine that does not work leaves the original`() = runBlocking {
        val broken = object : TranslationEngine {
            override val model = "broken"
            override suspend fun answer(request: TranslationRequest): String = throw TranslationEngineException("no")
            override fun close() = Unit
        }
        for (engine in listOf(SharedEngine { broken }, SharedEngine { null })) {
            val live = LiveTranslation(source(), "fr", TargetLanguage.French, SubtitleCues(cuesOf("Hello there.")), engine, cache)
            live.run({ 0 })
            assertEquals(LiveTranslation.State.Stopped, live.state)
            assertEquals("Hello there.", live.cues.at(100).single().text.text)
        }
    }

    @Test
    fun `two translations share the engine and the last one ends it`() = runBlocking {
        val engines = CopyOnWriteArrayList<Fake>()
        val shared = SharedEngine { Fake().also { engines += it } }
        val jobs = List(2) { launch { shared.use { delay(50) } } }
        jobs.forEach { it.join() }
        assertEquals(listOf(1), engines.map { it.closed })
        shared.use { }
        assertEquals(2, engines.size)
    }

    @Test
    fun `the source is the original language then English and never the target`() {
        val files = listOf("Deutsch", "English SDH", "English", "日本語", "Français", "English (Forced)").map { source(it) }
        assertEquals(listOf("日本語", "English", "English SDH", "Deutsch", "English (Forced)"), TranslationSource.order(files, "fr", "ja").map { it.lang })
        assertEquals(listOf("English", "English SDH"), TranslationSource.order(files, "zh-cn", null).take(2).map { it.lang })
        assertEquals(listOf("ja", "en"), TranslationSource.languagesToSearch("fr", "ja"))
        assertEquals(listOf("en"), TranslationSource.languagesToSearch("zh-cn", "zh"))
        assertEquals("zh-cn", TranslationSource.original("cn", null))
        assertEquals("ja", TranslationSource.original(null, TvType.Anime))
        assertNull(TranslationSource.original(null, TvType.Movie))
        assertEquals(listOf("zh-cn"), TranslationSource.offered(listOf("fr", "", null, "off", "zh-cn", "zh")) { it == "fr" })
    }

    private companion object {
        fun french(text: String) = text.trimEnd('.').split(' ').joinToString(" ") { "fr$it" } + "."

        @Suppress("DEPRECATION")
        fun source(name: String = "English") = SubtitleFile(name, "https://example.com/$name.srt")
    }
}
