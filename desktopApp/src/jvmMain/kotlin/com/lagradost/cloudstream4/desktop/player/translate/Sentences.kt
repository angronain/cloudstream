package com.lagradost.cloudstream4.desktop.player.translate

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontStyle
import com.lagradost.cloudstream4.desktop.player.SubtitleCue

/** What one person says in one subtitle. A subtitle has several when two people talk in it, each with a dash. */
internal class CuePart(
    val cue: Int,
    /** What is translated, on one line. Empty when there is nothing to: only notes or a sound. */
    val text: String,
    /** Goes back around the translation: a dash, a note, the name of who speaks */
    val before: String = "",
    val after: String = "",
    val italic: Boolean = false,
    /** Shown in place of a translation where [text] is empty */
    val original: String = "",
    /** [original] is a sound in brackets, like [door slams] */
    val isSound: Boolean = false,
)

/** A sentence, or a few short ones, with every part of a subtitle it goes on over. This is what the model translates. */
internal class Sentence(val parts: List<CuePart>, val text: String, val startMs: Long, val endMs: Long)

/**
 * Subtitles are cut to fit on the screen, in the middle of sentences. The parts are put together again before they are
 * translated: a model that gets half a sentence translates something else, or moves words to the line where they belong.
 */
internal class Sentences private constructor(val cues: List<SubtitleCue>, val parts: List<List<CuePart>>, val all: List<Sentence>) {

    /** One that is still open, the next subtitle may go on with it */
    private class Open(val parts: MutableList<CuePart>, val startMs: Long, var endMs: Long, val top: Boolean, val music: Boolean)

    companion object {
        /** Longer ones are cut, a file without full stops would be one sentence otherwise */
        private const val MAX_PARTS = 5
        private const val MAX_WEIGHT = 260.0
        /** A sentence does not go on after a pause this long */
        private const val MAX_PAUSE_MS = 3_000L
        /** After one this long only when the next word says so by its small letter */
        private const val PAUSE_MS = 1_200L
        /** Files from other frame rates have subtitles that end a moment after the next one started */
        private const val OVERLAP_MS = 250L
        /** Below this many of ten subtitles with an end, the file has none and each subtitle is a sentence */
        private const val PUNCTUATED = 0.4

        private val END = Regex("""[.?!。？！…‥؟।~～]["'”’»」』）)\]]*$""")
        private val ELLIPSIS = Regex("""(\.\.\.?|…|‥)["'”’»」』]*$""")
        /** Someone who is cut off, or goes on after a while */
        private val CUT_OFF = Regex("""[\u2014\u2013‐-]["'”’»」』]*$""")
        private val GOES_ON = Regex("""[,，、;；:：]$""")
        /** A dot that ends no sentence */
        private val SHORT_FORM = Regex("""(?:^|[\s(])(?:Mr|Mrs|Ms|Dr|Prof|St|Sgt|Lt|Capt|Col|Gen|Rev|Jr|vs|M|MM|Mme|Mlle|Sr|Sra)\.$""")
        private val DASH = Regex("""^\s*[-‐‑\u2013\u2014−]\s*(?=[^\s\d-])""")
        private val DASH_WITH_SPACE = Regex("""^\s*[-‐‑\u2013\u2014−]\s+(?=\d)""")
        private val NOTES = Regex("""[♪♫♬♩#]+""")
        private val NOTES_BEFORE = Regex("""^[♪♫♬♩]+\s*|^#+\s+""")
        private val NOTES_AFTER = Regex("""\s*[♪♫♬♩]+$|\s+#+$""")
        /** "JOHN: ", also "MAN 2: ". Names stay as they are. */
        private val SPEAKER = Regex("""^(?:\p{Lu}[\p{Lu}\d.'’ -]{1,24}):\s+(?=\S)""")
        private val BRACKETS = Regex("""^(?:\[[^\[\]]*]|\([^()]*\)|（[^（）]*）|【[^【】]*】|［[^［］]*］|\*[^*]+\*)$""")
        private val SOUND_BEFORE = Regex("""^(?:\[[^\[\]]*]|\([^()]*\)|（[^（）]*）|【[^【】]*】|［[^［］]*］)\s*(?=\S)""")

        private fun ends(text: String) = END.containsMatchIn(text) && !SHORT_FORM.containsMatchIn(text)

        fun of(cues: List<SubtitleCue>): Sentences {
            val parts = cues.mapIndexed { i, cue -> partsOf(i, cue.text) }
            return Sentences(cues, parts, join(cues, parts))
        }

        private fun String.oneLine() = lines().map { it.trim() }.filter { it.isNotEmpty() }.fold("") { text, line -> glue(text, line) }

        /** Puts two pieces of a text together, with a space where the writing has them */
        fun glue(a: String, b: String): String = when {
            a.isEmpty() -> b
            b.isEmpty() -> a
            a.last().isDense() && b.first().isDense() -> a + b
            else -> "$a $b"
        }

        fun partsOf(cue: Int, text: AnnotatedString): List<CuePart> {
            val italic = isItalic(text)
            val lines = text.text.lines().map { it.trim() }.filter { it.isNotEmpty() }
            val speakers = mutableListOf<MutableList<String>>()
            // A dash at the start of any line but the first means that someone else speaks from there
            val several = lines.drop(1).any { DASH.containsMatchIn(it) }
            for (line in lines) {
                if (speakers.isEmpty() || several && DASH.containsMatchIn(line)) speakers += mutableListOf(line) else speakers.last() += line
            }
            return speakers.map { part(cue, it.joinToString("\n"), italic) }
        }

        private fun part(cue: Int, original: String, italic: Boolean): CuePart {
            var text = original.oneLine()
            val before = StringBuilder()
            val after = StringBuilder()
            fun take(pattern: Regex): Boolean {
                val found = pattern.find(text)?.takeIf { it.value.isNotEmpty() } ?: return false
                before.append(found.value)
                text = text.substring(found.range.last + 1)
                return true
            }
            if (!take(DASH)) take(DASH_WITH_SPACE)
            if (isSound(text)) return CuePart(cue, "", original = original, italic = italic, isSound = true)
            take(NOTES_BEFORE)
            NOTES_AFTER.find(text)?.let {
                after.insert(0, it.value)
                text = text.substring(0, it.range.first)
            }
            // What is left of "(sighs) Fine." is "Fine.", the sound does not go into the sentence
            val sound = SOUND_BEFORE.find(text)
            if (sound != null && isSound(sound.value.trim()) && sound.value.length < text.length) text = text.substring(sound.range.last + 1)
            take(SPEAKER)
            text = text.trim()
            if (text.none { it.isLetterOrDigit() } || text.none { it.isLetter() }) return CuePart(cue, "", original = original, italic = italic)
            return CuePart(cue, text, before.toString(), after.toString(), italic, original)
        }

        /** Only a sound or who speaks, in brackets. Whole sentences in brackets are thoughts or signs, those are translated. */
        fun isSound(text: String): Boolean {
            if (!BRACKETS.matches(text)) return false
            val inside = text.substring(1, text.length - 1).trim()
            return !END.containsMatchIn(inside) && inside.weight() <= 45 && NOTES.replace(inside, "").none { it in "，、。" }
        }

        /** All of it, a single word in italics would be somewhere else in the translation */
        private fun isItalic(text: AnnotatedString): Boolean {
            val italics = text.spanStyles.filter { it.item.fontStyle == FontStyle.Italic }
            return italics.isNotEmpty() && text.text.indices.all { i -> !text.text[i].isLetterOrDigit() || italics.any { i in it.start until it.end } }
        }

        private fun join(cues: List<SubtitleCue>, parts: List<List<CuePart>>): List<Sentence> {
            val spoken = parts.flatten().filter { it.text.isNotEmpty() && it.after.isEmpty() }
            val punctuated = spoken.count { ends(it.text) } >= spoken.size * PUNCTUATED
            val open = mutableListOf<Open>()
            val done = mutableListOf<Open>()
            for ((i, cue) in cues.withIndex()) {
                // A sentence can only go on in the first part, and only the last one goes on in the next subtitle
                for ((n, part) in parts[i].withIndex()) {
                    if (part.text.isEmpty()) continue
                    val music = part.before.any { it in "♪♫♬♩" } || part.after.isNotEmpty()
                    val last = if (n == 0) open.lastOrNull { it.goesOnWith(part, cue, punctuated) } else null
                    val sentence = last?.also {
                        it.parts += part
                        it.endMs = maxOf(it.endMs, cue.endMs)
                    } ?: Open(mutableListOf(part), cue.startMs, cue.endMs, cue.top, music).also { open += it; done += it }
                    val ends = part.after.isNotEmpty() || n < parts[i].lastIndex || sentence.parts.size >= MAX_PARTS ||
                        ends(part.text) && !ELLIPSIS.containsMatchIn(part.text)
                    if (ends) open -= sentence
                }
                open.removeAll { cue.startMs - it.endMs > MAX_PAUSE_MS }
            }
            return done.map { sentence ->
                Sentence(sentence.parts, sentence.parts.fold("") { text, part -> glue(text, part.text) }, sentence.startMs, sentence.endMs)
            }
        }

        private fun Open.goesOnWith(part: CuePart, cue: SubtitleCue, punctuated: Boolean): Boolean {
            // Signs at the top and what is said at the bottom are two texts, and so are two subtitles shown together
            if (cue.top != top || cue.startMs < endMs - OVERLAP_MS) return false
            if (part.before.isNotEmpty() || sentenceWeight() + part.text.weight() > MAX_WEIGHT) return false
            val before = parts.last().text
            val pause = cue.startMs - endMs
            val small = part.text.first().isLowerCase()
            return when {
                pause > MAX_PAUSE_MS -> false
                // The same sign again, some files draw one anew for every step it moves
                part.text == before -> false
                ELLIPSIS.containsMatchIn(before) || CUT_OFF.containsMatchIn(before) -> small || part.text.startsWith("...") || part.text.startsWith("…")
                GOES_ON.containsMatchIn(before) || SHORT_FORM.containsMatchIn(before) -> true
                pause > PAUSE_MS && !small -> false
                music -> small
                else -> punctuated || small
            }
        }

        private fun Open.sentenceWeight() = parts.sumOf { it.text.weight() }
    }
}
