package com.lagradost.cloudstream4.desktop.player.translate

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.withStyle
import com.lagradost.cloudstream4.desktop.data.AppLog
import com.lagradost.cloudstream4.desktop.player.SubtitleCue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.util.Locale

/** The subtitles of a file with what is translated of them so far. Not for several threads at once. */
internal class TranslatedCues(val sentences: Sentences, private val target: TargetLanguage) {
    private val locale = Locale.forLanguageTag(target.code)

    /** What replaces each part of each subtitle, null while it is not translated */
    private val texts = sentences.parts.map { parts ->
        Array(parts.size) { i -> parts[i].takeIf { it.text.isEmpty() }?.let { fixed(it) } }
    }

    /** Notes and numbers say the same everywhere. A sound someone cannot read says nothing to them, one they can stays. */
    private fun fixed(part: CuePart): String = if (!part.isSound || target.isWritten(part.original, "")) part.original else ""

    /** Puts the translation of [sentence] into its subtitles, or its own words where [answer] is empty */
    fun put(sentence: Sentence, answer: String) {
        val parts = sentence.parts
        val pieces = if (answer.isEmpty()) null else SentenceSplit.split(answer, shares(sentence), locale) ?: List(parts.size) { answer }
        parts.forEachIndexed { i, part ->
            val all = sentences.parts[part.cue]
            texts[part.cue][all.indexOf(part)] = when {
                pieces == null -> part.original
                // Two people have their lines already
                all.size > 1 -> part.before + pieces[i] + part.after
                else -> part.before + SentenceSplit.wrap(pieces[i], locale) + part.after
            }
        }
    }

    /** How much of the sentence each of its subtitles gets, by the time they are shown and by what they had */
    private fun shares(sentence: Sentence): List<Double> {
        val times = sentence.parts.map { (sentences.cues[it.cue].endMs - sentences.cues[it.cue].startMs).coerceIn(1, 10_000).toDouble() }
        val lengths = sentence.parts.map { it.text.weight() }
        return times.indices.map { times[it] / times.sum() + lengths[it] / lengths.sum() }
    }

    /**
     * At the times of [cues], the same subtitles, maybe moved to fit the video. The ones that are not translated yet are
     * shown as they are, or left out when [hidePending]: the original is on the screen already.
     */
    fun at(cues: List<SubtitleCue>, hidePending: Boolean): List<SubtitleCue> = cues.mapIndexedNotNull { i, cue ->
        val own = texts[i]
        if (own.any { it == null }) return@mapIndexedNotNull cue.takeUnless { hidePending }
        val text = own.filterNot { it.isNullOrEmpty() }.joinToString("\n")
        if (text.isEmpty()) null else cue.copy(text = styled(text, sentences.parts[i].all { it.italic }))
    }

    private fun styled(text: String, italic: Boolean): AnnotatedString = buildAnnotatedString {
        if (italic) withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { append(text) } else append(text)
    }
}

/**
 * Translates the sentences of a subtitle, those the viewer is about to hear first. Goes on from there, starts anew where
 * they jump to, and does what is left once it reached the end.
 */
internal class SubtitleTranslator(
    private val sentences: List<Sentence>,
    private val target: TargetLanguage,
    private val engine: TranslationEngine,
    private val cache: TranslationCache,
    /** Where the video is, in the times of the subtitle */
    private val positionMs: () -> Long,
    /** Lets the computer rest while it is far ahead of the video */
    private val rests: Boolean = true,
    private val watchMs: Long = 400,
    private val beforeWork: suspend () -> Unit = {},
    /** New answers by the number of the sentence, empty for one that could not be translated */
    private val onAnswers: suspend (Map<Int, String>) -> Unit,
) {
    private val answers = HashMap<Int, String>()
    private val key = TranslationCache.key(sentences.map { it.text }, target, engine.model)

    /** Signs that move are the same text again and again, those are translated once: the number of the first of them */
    private val firstOf = IntArray(sentences.size).also { first ->
        val last = HashMap<String, Int>()
        sentences.forEachIndexed { i, sentence ->
            val same = last.put(sentence.text, i)
            first[i] = if (same != null && sentence.startMs - sentences[same].endMs < REPEAT_MS) first[same] else i
        }
    }
    private val repeats: Map<Int, List<Int>> = firstOf.indices.filter { firstOf[it] != it }.groupBy { firstOf[it] }

    private fun isPending(i: Int) = firstOf[i] == i && i !in answers

    suspend fun run() {
        take(cache.read(key, sentences.size))
        var savedAt = answers.size
        if (savedAt < sentences.size) beforeWork()
        try {
            while (true) {
                val block = next(positionMs()) ?: break
                val started = System.nanoTime()
                translate(block)
                if (answers.size - savedAt >= SAVE_EVERY) savedAt = save()
                if (rests) rest(block, (System.nanoTime() - started) / 1_000_000)
            }
        } finally {
            if (answers.size > savedAt) save()
        }
    }

    private fun save(): Int {
        cache.write(key, sentences.size, answers)
        return answers.size
    }

    private suspend fun take(found: Map<Int, String>) {
        if (found.isEmpty()) return
        val all = found + found.flatMap { (i, answer) -> repeats[i].orEmpty().map { it to answer } }
        answers += all
        onAnswers(all)
    }

    /** The first sentence that is missing from [ms] on, null when there is none before the end */
    private fun missingFrom(ms: Long): Int? = sentences.indices.firstOrNull { sentences[it].endMs > ms && isPending(it) }

    /** The sentence after the last block */
    private var following = -1

    /** What to translate next, null when everything is */
    private fun next(ms: Long): List<Int>? {
        val ahead = missingFrom(ms)
        val from = ahead ?: sentences.indices.firstOrNull(::isPending) ?: return null
        // Someone waits for the first ones, a few come sooner than many
        val waits = from != following && ahead != null && sentences[from].startMs < ms + URGENT_MS
        val size = if (waits) FIRST_SENTENCES else TranslationPrompt.SENTENCES
        val block = mutableListOf<Int>()
        var weight = 0.0
        for (i in from until sentences.size) {
            if (firstOf[i] != i) continue
            weight += sentences[i].text.weight()
            if (!isPending(i) || block.size >= size || block.isNotEmpty() && weight > MAX_WEIGHT) break
            block += i
        }
        following = block.last() + 1
        return block
    }

    /** The viewer jumped to a place where nothing is translated, which [block] does nothing for */
    private fun isNeededElsewhere(block: List<Int>): Boolean {
        val ms = positionMs()
        val missing = missingFrom(ms) ?: return false
        return missing !in block && sentences[missing].startMs < ms + URGENT_MS && block.none { sentences[it].endMs > ms && sentences[it].startMs < ms + URGENT_MS }
    }

    private suspend fun translate(block: List<Int>) {
        val found = ask(block) ?: return
        val good = HashMap<Int, String>()
        val bad = mutableListOf<Int>()
        block.forEachIndexed { n, i ->
            val problem = TranslationCheck.problem(sentences[i].text, found[n], target)
            if (problem == null) good[i] = found[n]!! else bad += i
        }
        take(good)
        for (i in bad) {
            val again = ask(listOf(i)) ?: return
            val problem = TranslationCheck.problem(sentences[i].text, again.single(), target)
            // Never the text itself, the log may be sent to someone
            if (problem != null) AppLog.log("Translation: sentence $i stays as it is, $problem")
            take(mapOf(i to if (problem == null) again.single()!! else ""))
        }
    }

    /** The answers to [block], null when the viewer jumped somewhere else meanwhile */
    private suspend fun ask(block: List<Int>): List<String?>? {
        val first = sentences[block.first()]
        val before = (block.first() - TranslationPrompt.CONTEXT until block.first()).filter { it >= 0 && first.startMs - sentences[it].endMs < CONTEXT_MS }
        val request = TranslationPrompt.of(block.map { sentences[it].text }, before.map { sentences[it].text.take(200) }.distinct(), target)
        return coroutineScope {
            val answer = async { engine.answer(request) }
            val watch = launch {
                while (!isNeededElsewhere(block)) delay(watchMs)
                answer.cancel()
            }
            try {
                TranslationPrompt.parse(answer.await(), block.size)
            } catch (e: CancellationException) {
                currentCoroutineContext().ensureActive()
                null
            } finally {
                watch.cancel()
            }
        }
    }

    /** Works half of the time once there is enough for a while */
    private suspend fun rest(block: List<Int>, workedMs: Long) {
        val end = System.nanoTime() + workedMs.coerceAtMost(MAX_REST_MS) * 1_000_000
        while (System.nanoTime() < end) {
            val ms = positionMs()
            val missing = missingFrom(ms)
            if (missing != null && sentences[missing].startMs < ms + AHEAD_MS || isNeededElsewhere(block)) return
            delay(100)
        }
    }

    private companion object {
        const val FIRST_SENTENCES = 3
        const val MAX_WEIGHT = 1_000.0
        const val URGENT_MS = 15_000L
        const val CONTEXT_MS = 30_000L
        const val REPEAT_MS = 5_000L
        const val AHEAD_MS = 5 * 60_000L
        const val MAX_REST_MS = 20_000L
        const val SAVE_EVERY = 100
    }
}
