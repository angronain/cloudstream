package com.lagradost.cloudstream4.desktop.translate

import com.lagradost.cloudstream4.desktop.player.SubtitleCue
import com.lagradost.cloudstream4.desktop.player.SubtitleCues
import com.lagradost.cloudstream4.desktop.player.translate.SentenceSplit
import com.lagradost.cloudstream4.desktop.player.translate.Sentences
import com.lagradost.cloudstream4.desktop.player.translate.TargetLanguage
import com.lagradost.cloudstream4.desktop.player.translate.TranslatedCues
import com.lagradost.cloudstream4.desktop.player.translate.weight
import java.util.Locale
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Cues two seconds long, one right after the other */
internal fun cuesOf(vararg texts: String, every: Long = 2_100, length: Long = 2_000): List<SubtitleCue> =
    texts.mapIndexed { i, text -> SubtitleCue(i * every, i * every + length, SubtitleCues.styled(text)) }

class SentencesTest {
    private fun joined(vararg texts: String) = Sentences.of(cuesOf(*texts)).all.map { it.text }

    @Test
    fun `sentences are joined over their subtitles in every script`() {
        assertEquals(listOf("I never thought that you would come back here.", "Really?"), joined("I never thought", "that you would\ncome back here.", "Really?"))
        assertEquals(listOf("Je ne pensais pas que tu reviendrais, Élodie !", "Vraiment ?"), joined("Je ne pensais pas", "que tu reviendrais, Élodie !", "Vraiment ?"))
        assertEquals(listOf("我从来没有想过，你会回来。", "真的吗？"), joined("我从来没有想过，", "你会回来。", "真的吗？"))
        assertEquals(listOf("君が戻ってくるとは思わなかった。", "本当？"), joined("君が戻ってくるとは", "思わなかった。", "本当？"))
        assertEquals(listOf("네가 돌아올 줄은 몰랐어.", "정말?"), joined("네가 돌아올 줄은", "몰랐어.", "정말?"))
    }

    @Test
    fun `without any full stops each subtitle is a sentence unless a small letter goes on`() {
        assertEquals(listOf("你从来没有想过", "他会回来", "真的吗"), joined("你从来没有想过", "他会回来", "真的吗"))
        assertEquals(listOf("I never thought that you would", "Come here"), joined("I never thought", "that you would", "Come here"))
        // One endless sentence would be the other way to read it
        assertTrue(Sentences.of(cuesOf(*Array(50) { "word number $it" })).all.all { it.parts.size <= 5 })
    }

    @Test
    fun `short forms and numbers end no sentence and dots at the end may go on`() {
        assertEquals(listOf("I told Dr. Ross that 3.5 is enough."), joined("I told Dr.", "Ross that 3.5", "is enough."))
        assertEquals(listOf("I thought... that you knew.", "No... I didn't."), joined("I thought...", "that you knew.", "No... I didn't."))
        assertEquals(listOf("Wait...", "Where is he?"), joined("Wait...", "Where is he?"))
        assertEquals(listOf("If you ever,", "Get out!"), Sentences.of(listOf(cuesOf("If you ever,")[0], cuesOf("Get out!")[0].copy(startMs = 9_000, endMs = 10_000))).all.map { it.text })
    }

    @Test
    fun `two people sounds notes and names keep their place`() {
        val sentences = Sentences.of(cuesOf("- Are you coming?\n- No, I", "have to work.", "[door slams]", "♪ And I will always love you ♪", "JOHN: Hello there.", "(sighs) Fine.", "2024"))
        assertEquals(listOf("Are you coming?", "No, I have to work.", "And I will always love you", "Hello there.", "Fine."), sentences.all.map { it.text })
        val french = TranslatedCues(sentences, TargetLanguage.French)
        listOf("Tu viens ?", "Non, je dois travailler.", "Et je t'aimerai toujours", "Bonjour.", "Bien.").forEachIndexed { i, text -> french.put(sentences.all[i], text) }
        val shown = french.at(sentences.cues, hidePending = false).map { it.text.text }
        assertEquals("- Tu viens ?\n- Non,", shown[0])
        assertEquals("je dois travailler.", shown[1])
        assertEquals(listOf("[door slams]", "♪ Et je t'aimerai toujours ♪", "JOHN: Bonjour.", "Bien.", "2024"), shown.drop(2))
        // Someone who reads Chinese gets nothing from an English sound
        val chinese = TranslatedCues(sentences, TargetLanguage.Chinese)
        sentences.all.forEach { chinese.put(it, "好的好的好的好的") }
        assertTrue(chinese.at(sentences.cues, hidePending = false).none { "door" in it.text.text })
    }

    @Test
    fun `italics stay and tags never reach the model`() {
        val sentences = Sentences.of(cuesOf("<i>He was <b>gone</b>.</i>", "<font color=\"#fff\">{\\an8}Stay.</font>"))
        assertEquals(listOf("He was gone.", "Stay."), sentences.all.map { it.text })
        val french = TranslatedCues(sentences, TargetLanguage.French)
        french.put(sentences.all[0], "Il était parti.")
        french.put(sentences.all[1], "Reste.")
        val (first, second) = french.at(sentences.cues, false)
        assertEquals(1, first.text.spanStyles.size)
        assertEquals(0, second.text.spanStyles.size)
    }

    @Test
    fun `overlapping subtitles and signs at the top are not mixed into what is said`() {
        val cues = listOf(
            SubtitleCue(0, 2_000, SubtitleCues.styled("I told you that")),
            SubtitleCue(500, 6_000, SubtitleCues.styled("Central Station"), top = true),
            SubtitleCue(2_100, 4_000, SubtitleCues.styled("he is dead.")),
            SubtitleCue(3_000, 5_000, SubtitleCues.styled("What do you mean?")),
        )
        assertEquals(setOf("I told you that he is dead.", "Central Station", "What do you mean?"), Sentences.of(cues).all.map { it.text }.toSet())
    }

    @Test
    fun `a sentence is cut at words by the length of its subtitles`() {
        assertEquals(
            listOf("Je n'aurais jamais pensé", "que tu reviendrais ici un jour."),
            SentenceSplit.split("Je n'aurais jamais pensé que tu reviendrais ici un jour.", listOf(1.0, 1.2), Locale.FRENCH),
        )
        // At the comma, and never before a mark
        assertEquals(listOf("我从来没有想过，", "你会回到这里来。"), SentenceSplit.split("我从来没有想过，你会回到这里来。", listOf(1.0, 1.0), Locale.CHINESE))
        assertEquals(listOf("네가 여기로", "돌아올 줄은 몰랐어."), SentenceSplit.split("네가 여기로 돌아올 줄은 몰랐어.", listOf(1.0, 1.6), Locale.KOREAN))
        val french = SentenceSplit.split("Il y en a 3 000 000 dans la ville, tu sais ? Vraiment !", listOf(1.0, 1.0, 1.0), Locale.FRENCH)!!
        assertTrue(french.none { it.startsWith("?") || it.startsWith("!") || it.startsWith("000") }, "$french")
        // Too little to cut, it is shown all the time
        assertNull(SentenceSplit.split("Oui.", listOf(1.0, 1.0), Locale.FRENCH))
    }

    @Test
    fun `cutting loses nothing whatever the text and the shares are`() {
        val random = Random(4)
        val texts = listOf(
            Locale.FRENCH to "Écoute, je t'ai dit « non » à 10 h 30 ! Qu'est-ce que tu veux de plus, hein ?", Locale.ENGLISH to "Well-known people, e.g. Mr. Smith, don't always say \"yes\" to 1,500 offers...",
            Locale.CHINESE to "他说：“我不知道，也许明天。”然后就走了，再也没有回来过。", Locale.JAPANESE to "「コーヒーを飲みながら、昨日のことを考えていました」と彼女は言った。",
            Locale.KOREAN to "그 사람은 어제 서울에서 돌아왔는데, 아무 말도 하지 않았어요.",
        )
        repeat(400) {
            val (language, text) = texts.random(random)
            val pieces = SentenceSplit.split(text, List(random.nextInt(2, 6)) { random.nextDouble(0.05, 3.0) }, language) ?: return@repeat
            assertEquals(text.filterNot { it.isWhitespace() }, pieces.joinToString("").filterNot { it.isWhitespace() })
            assertTrue(pieces.none { it.first() in "，。？！、,.!?”」" }, "$pieces")
        }
    }

    @Test
    fun `long lines are wrapped in two of about the same length`() {
        val wrapped = SentenceSplit.wrap("Je t'ai déjà dit que je ne voulais pas partir en vacances avec ta mère.", Locale.FRENCH).lines()
        assertEquals(2, wrapped.size)
        assertTrue(kotlin.math.abs(wrapped[0].weight() - wrapped[1].weight()) < 12, "$wrapped")
        assertEquals("Oui, bien sûr.", SentenceSplit.wrap("Oui, bien sûr.", Locale.FRENCH))
    }

    @Test
    fun `three thousand fast subtitles are joined and put back quickly`() {
        val random = Random(1)
        val words = "the of and you that was for are with his they this have from one had word but not what all were when your can said there use".split(' ')
        val texts = List(3_000) { i -> List(random.nextInt(1, 9)) { words.random(random) }.joinToString(" ").replaceFirstChar { if (i % 2 == 0) it.uppercase() else it.toString() } + if (i % 2 == 1) "." else "" }
        val started = System.nanoTime()
        val sentences = Sentences.of(cuesOf(*texts.toTypedArray(), every = 700, length = 690))
        val shown = TranslatedCues(sentences, TargetLanguage.French)
        sentences.all.forEach { shown.put(it, it.text) }
        val all = shown.at(sentences.cues, false)
        val ms = (System.nanoTime() - started) / 1_000_000
        assertEquals(1_500, sentences.all.size)
        assertEquals(3_000, all.size)
        assertEquals(sentences.cues.map { it.startMs to it.endMs }, all.map { it.startMs to it.endMs })
        assertTrue(ms < 5_000, "$ms ms")
    }
}
