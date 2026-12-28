package com.lagradost.cloudstream4.desktop.translate

import com.lagradost.cloudstream4.desktop.player.translate.LlamaServer
import com.lagradost.cloudstream4.desktop.player.translate.Sentences
import com.lagradost.cloudstream4.desktop.player.translate.SubtitleTranslator
import com.lagradost.cloudstream4.desktop.player.translate.TargetLanguage
import com.lagradost.cloudstream4.desktop.player.translate.TranslatedCues
import com.lagradost.cloudstream4.desktop.player.translate.TranslationCache
import com.lagradost.cloudstream4.desktop.player.translate.TranslationEngine
import com.lagradost.cloudstream4.desktop.player.translate.TranslationPrompt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The real engine with a real model. Only runs when it is asked for, on files that are here already:
 *
 *     ./gradlew :desktopApp:jvmTest --tests '*TranslationModelCheck*' -i \
 *         -Dtranslate.model=/path/to/Hy-MT3-1.8B-Q4_K_M.gguf -Dtranslate.server=/path/to/llama-server
 *
 * The app keeps both in the Translation folder of its data once it downloaded them. What it says is printed, to be read.
 */
class TranslationModelCheck {
    private val model = System.getProperty("translate.model")?.let(::File)
    private val server = System.getProperty("translate.server")?.let(::File)
    private val temp = Files.createTempDirectory("translate-check").toFile()

    @AfterTest
    fun cleanUp() {
        temp.deleteRecursively()
    }

    private fun check(block: suspend (LlamaServer, model: File) -> Unit) {
        if (model == null || server == null) return
        val engine = LlamaServer(server, model, model.nameWithoutExtension, File(temp, "no-graphics.txt"))
        try {
            runBlocking { block(engine, model) }
        } finally {
            engine.close()
        }
        val end = System.nanoTime() + 3_000_000_000
        while (running(model) > 0 && System.nanoTime() < end) Thread.sleep(20)
        assertEquals(0, running(model), "a process was left behind")
    }

    /** The server and the shell that watches it. Not this test, which was given the same path. */
    private fun processes(model: File) = ProcessHandle.allProcesses()
        .filter { process -> process.info().commandLine().orElse("").let { model.path in it && "--cache-ram" in it } }.toList()

    private fun running(model: File) = processes(model).size

    private val request = TranslationPrompt.of(List(8) { "I never thought that you would come back here, number $it." }, emptyList(), TargetLanguage.French)

    @Test
    fun `an answer has every line and a cancelled one leaves the engine usable`() = check { engine, model ->
        val first = System.nanoTime()
        assertEquals(8, TranslationPrompt.parse(engine.answer(request), 8).size)
        println("The first answer took ${(System.nanoTime() - first) / 1_000_000} ms with the start")
        cancelOne(engine)
        val second = System.nanoTime()
        engine.answer(request)
        println("The next one took ${(System.nanoTime() - second) / 1_000_000} ms")
        assertTrue(running(model) >= 1)
    }

    private suspend fun cancelOne(engine: TranslationEngine) = coroutineScope {
        val started = CompletableDeferred<Unit>()
        val job = async(Dispatchers.IO) {
            started.complete(Unit)
            engine.answer(request)
        }
        started.await()
        delay(50)
        val from = System.nanoTime()
        job.cancelAndJoin()
        val ms = (System.nanoTime() - from) / 1_000_000
        println("Cancelled after $ms ms")
        assertTrue(ms < 1_000)
    }

    @Test
    fun `it starts again after a crash`() = check { engine, model ->
        engine.answer(request)
        processes(model).forEach { it.destroyForcibly() }
        delay(200)
        engine.answer(request)
        assertTrue(running(model) >= 1)
    }

    @Test
    fun `dialogue is translated into French Chinese and English`() = check { engine, _ ->
        for ((target, lines) in listOf(TargetLanguage.French to english, TargetLanguage.Chinese to english, TargetLanguage.English to french)) {
            val sentences = Sentences.of(cuesOf(*lines))
            val translated = TranslatedCues(sentences, target)
            var originals = 0
            val started = System.nanoTime()
            SubtitleTranslator(sentences.all, target, engine, TranslationCache(File(temp, target.code)), { 0 }, rests = false) { answers ->
                answers.forEach { (i, answer) -> translated.put(sentences.all[i], answer) }
                originals += answers.values.count { it.isEmpty() }
            }.run()
            println("\n${target.inPrompt}: ${sentences.all.size} sentences in ${(System.nanoTime() - started) / 1_000_000} ms, $originals could not be translated")
            sentences.cues.zip(translated.at(sentences.cues, false)).forEach { (from, to) ->
                println("  ${from.text.text.replace("\n", " / ").padEnd(48)} ${to.text.text.replace("\n", " / ")}")
            }
        }
    }

    private val english = arrayOf(
        "I never thought", "that you would\ncome back here.", "- Neither did I.\n- So why did you?", "Because of Dr. Ross.", "He told me about the letter,",
        "the one you sent in 1987.", "[door slams]", "Who's there?", "♪ And I will always love you ♪", "Stay behind me, Anna.", "It's a piece of cake,", "you'll see.",
        "Are you out of your mind?", "Sir, would you please\nleave the building?", "Break a leg tonight!", "If you had listened to me,", "none of this would have happened.",
    )
    private val french = arrayOf(
        "Je t'avais dit", "de ne pas l'appeler.", "- Tu plaisantes ?\n- Pas du tout.", "Il pleut des cordes,", "on ferait mieux de rentrer.", "Et ta sœur, elle vient ?", "Elle a raté son train.",
    )
}
