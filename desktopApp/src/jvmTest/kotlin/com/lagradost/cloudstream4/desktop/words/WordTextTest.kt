package com.lagradost.cloudstream4.desktop.words

import com.lagradost.cloudstream4.desktop.subtitles.words.BaseForms
import com.lagradost.cloudstream4.desktop.subtitles.words.Pinyin
import com.lagradost.cloudstream4.desktop.subtitles.words.WordLanguage
import com.lagradost.cloudstream4.desktop.subtitles.words.WordLanguage.Chinese
import com.lagradost.cloudstream4.desktop.subtitles.words.WordLanguage.English
import com.lagradost.cloudstream4.desktop.subtitles.words.WordLanguage.French
import com.lagradost.cloudstream4.desktop.subtitles.words.WordSpan
import com.lagradost.cloudstream4.desktop.subtitles.words.WordText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WordTextTest {
    private val dictionary = setOf(
        "我", "们", "我们", "今天", "今", "天", "去", "电影", "电影院", "院", "看", "中国", "国人", "中国人", "人",
        "aujourd'hui", "peut-être", "pomme", "pomme de terre", "terre", "de", "homme",
    )

    private fun words(line: String, latin: WordLanguage? = null, chinese: Boolean = false) =
        WordText.words(line, latin, chinese) { _, word -> word in dictionary }.map { it.first.of(line) }

    @Test
    fun `chinese is split by the longest word`() {
        assertEquals(listOf("我们", "今天", "去", "电影院", "看", "电影"), words("我们今天去电影院看电影。", chinese = true))
        // What the dictionary does not have is one character
        assertEquals(listOf("我们", "爱", "中国人"), words("我们爱中国人", chinese = true))
        // Also one that takes two places in the text
        assertEquals(listOf("\uD840\uDC0B", "我们"), words("\uD840\uDC0B我们", chinese = true))
        // Without a dictionary for it there is nothing to click
        assertEquals(emptyList(), words("我们今天"))
    }

    @Test
    fun `shorter and longer words can be chosen`() {
        val line = "他是中国人"
        fun choices(start: Int, end: Int) = WordText.choices(line, WordSpan(start, end), Chinese, emptyList()) { it in dictionary }.map { it.of(line) }
        assertEquals(listOf("中国人", "中国", "国人", "人"), choices(2, 5))
        assertEquals(listOf("中国人", "中国"), choices(2, 4))

        val french = "Une pomme de terre, s'il vous plaît"
        val spans = WordText.words(french, French, false) { _, word -> word in dictionary }.map { it.first }
        assertEquals(listOf("pomme de terre", "pomme"), WordText.choices(french, spans[1], French, spans) { it in dictionary }.map { it.of(french) })
    }

    @Test
    fun `french words are taken apart where they are two`() {
        assertEquals(listOf("L'", "homme", "a", "peut-être", "vu", "aujourd'hui"), words("L'homme a peut-être vu aujourd'hui...", French))
        assertEquals(listOf("Va", "il", "là"), words("Va-t-il là ?", French))
        assertEquals(listOf("j\u2019", "ai"), words("j\u2019ai", French))
        assertEquals(listOf("Qu'", "est", "ce", "qu'", "il", "dit"), words("Qu'est-ce qu'il dit ?", French))
    }

    @Test
    fun `english contractions stay together and lines can have two languages`() {
        assertEquals(listOf("I", "don't", "know", "twenty", "two"), words("I don't know - twenty-two!", English))
        assertEquals(listOf("我们", "Let's", "go"), words("我们\nLet's go", English, chinese = true))
    }

    @Test
    fun `the language is told by the text`() {
        assertEquals(English, WordText.latinLanguage(sequenceOf("What are you doing here?", "I don't know, he told me to come.")))
        assertEquals(French, WordText.latinLanguage(sequenceOf("Qu'est-ce que tu fais là ?", "Je ne sais pas, il m'a dit de venir.")))
        assertNull(WordText.latinLanguage(sequenceOf("¿Qué estás haciendo aquí?", "No lo sé, me dijo que viniera con él.")))
        assertNull(WordText.latinLanguage(sequenceOf("Ich weiß es nicht, er hat mir das gesagt und ist gegangen.")))
        assertTrue(WordText.isChinese(sequenceOf("我不知道，他叫我来的。")))
        assertFalse(WordText.isChinese(sequenceOf("知りません、彼が来いと言った。")))
        assertFalse(WordText.isChinese(sequenceOf("Hello")))
    }

    private fun bases(word: String, language: WordLanguage) = BaseForms.of(word, language).let { it.sure + it.likely }

    @Test
    fun `english forms lead to their base`() {
        mapOf(
            "went" to "go", "was" to "be", "children" to "child", "better" to "good", "making" to "make", "running" to "run", "hoped" to "hope", "stopped" to "stop",
            "cities" to "city", "carried" to "carry", "boxes" to "box", "watches" to "watch", "houses" to "house", "happier" to "happy", "bigger" to "big",
            "happily" to "happy", "dying" to "die", "don't" to "do", "won't" to "will", "he's" to "he", "nothin'" to "nothing", "Thought" to "think", "falling" to "fall",
        ).forEach { (form, base) -> assertTrue(base in bases(form, English), "$form: ${bases(form, English)}") }
        assertEquals("go", BaseForms.of("went", English).sure.first())
        // These are no plurals
        assertEquals(emptyList(), bases("this", English))
        assertEquals(emptyList(), bases("glass", English))
    }

    @Test
    fun `french forms lead to their base`() {
        mapOf(
            "chevaux" to "cheval", "mangeait" to "manger", "mangeons" to "manger", "journaux" to "journal", "gâteaux" to "gâteau", "yeux" to "œil", "est" to "être", "vais" to "aller",
            "commençait" to "commencer", "achète" to "acheter", "préfère" to "préférer", "nettoie" to "nettoyer", "appelle" to "appeler", "finissons" to "finir", "attendait" to "attendre",
            "parlerai" to "parler", "petites" to "petit", "heureuse" to "heureux", "active" to "actif", "première" to "premier", "bonne" to "bon", "lentement" to "lent", "évidemment" to "évident",
            "regardé" to "regarder", "choisie" to "choisir", "l'" to "le", "qu\u2019" to "que", "actrice" to "acteur", "belles" to "beau",
        ).forEach { (form, base) -> assertTrue(base in bases(form, French), "$form: ${bases(form, French)}") }
    }

    @Test
    fun `pinyin has its marks on the right letters`() {
        assertEquals("nǐ hǎo", Pinyin.marked("ni3 hao3"))
        assertEquals("lǜ", Pinyin.marked("lu:4"))
        assertEquals("liú xué shēng", Pinyin.marked("liu2 xue2 sheng1"))
        assertEquals("guì zhōu dōu", Pinyin.marked("gui4 zhou1 dou1"))
        assertEquals("ma", Pinyin.marked("ma5"))
        assertEquals("Zhōng guó", Pinyin.marked("Zhong1 guo2"))
        assertEquals("yī diǎnr", Pinyin.marked("yi1 dian3 r5").replace(" r", "r"))
        assertEquals("èrcì fāngchéng", Pinyin.marked("er4ci4 fang1cheng2"))
    }
}
