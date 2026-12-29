package com.lagradost.cloudstream4.desktop.words

import com.lagradost.cloudstream4.desktop.subtitles.words.DictionarySource
import com.lagradost.cloudstream4.desktop.subtitles.words.DictionaryStore
import com.lagradost.cloudstream4.desktop.subtitles.words.PinyinLines
import com.lagradost.cloudstream4.desktop.subtitles.words.WordLanguage
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** With entries as CC-CEDICT writes them, in its order: by their pinyin, so the usual reading is often not the first */
class PinyinLinesTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val cedict = """
        的 的 [de5] /of/~'s (possessive particle)/
        的 的 [di2] /see 的確|的确[di2 que4]/
        的 的 [di4] /aim/clear/
        了 了 [le5] /(completed action marker)/(modal particle)/
        了 了 [liao3] /to finish/to achieve/
        瞭 了 [liao3] /(of eyes) bright/
        得 得 [de2] /to obtain/to get/to gain/to catch (a disease)/proper/
        得 得 [de5] /structural particle/
        得 得 [dei3] /to have to/must/
        得了 得了 [de2 le5] /all right!/that's enough!/
        得了 得了 [de2 liao3] /(emphatically, in rhetorical questions) possible/
        不得了 不得了 [bu4 de2 liao3] /desperately serious/
        長 长 [chang2] /length/long/
        長 长 [zhang3] /chief/head/elder/to grow/to develop/to increase/to enhance/
        長大 长大 [zhang3 da4] /to grow up/
        校長 校长 [xiao4 zhang3] /principal/
        重 重 [chong2] /to repeat/repetition/again/re-/
        重 重 [zhong4] /heavy/serious/
        重要 重要 [zhong4 yao4] /important/
        重新 重新 [chong2 xin1] /again/
        行 行 [hang2] /row/line/commercial firm/line of business/profession/to rank/
        行 行 [xing2] /to walk/to go/OK!/
        銀行 银行 [yin2 hang2] /bank/
        不行 不行 [bu4 xing2] /won't do/
        還 还 [Huan2] /surname Huan/
        還 还 [hai2] /still/yet/
        還 还 [huan2] /to pay back/to return/
        都 都 [Du1] /surname Du/
        都 都 [dou1] /all/both/
        都 都 [du1] /capital city/metropolis/
        首都 首都 [shou3 du1] /capital (city)/
        不 不 [bu4] /no/not so/
        一 一 [yi1] /one/
        不是 不是 [bu4 shi5] /fault/blame/
        不是 不是 [bu4 shi4] /no/is not/
        一個 一个 [yi1 ge4] /a/an/
        個 个 [ge3] /used in 自個兒|自个儿[zi4 ge3 r5]/
        個 个 [ge4] /(classifier used before a noun)/individual/
        我 我 [wo3] /I/me/
        你 你 [ni3] /you/
        他 他 [ta1] /he/him/
        們 们 [men5] /plural marker/
        我們 我们 [wo3 men5] /we/
        去 去 [qu4] /to go/
        走 走 [zou3] /to walk/
        快 快 [kuai4] /rapid/quick/
        跑 跑 [pao2] /(of an animal) to paw (the ground)/
        跑 跑 [pao3] /to run/
        吃 吃 [chi1] /to eat/
        病 病 [bing4] /illness/
        很 很 [hen3] /very/
        高 高 [Gao1] /surname Gao/
        高 高 [gao1] /high/tall/
        好 好 [hao3] /good/
        好 好 [hao4] /to be fond of/
        做 做 [zuo4] /to do/
        錢 钱 [Qian2] /surname Qian/
        錢 钱 [qian2] /money/
        事 事 [shi4] /matter/thing/
        事兒 事儿 [shi4 r5] /one's employment/
        哪兒 哪儿 [na3 r5] /where?/
        兒 儿 [er2] /child/son/
        兒 儿 [r5] /non-syllabic diminutive suffix/
        兒子 儿子 [er2 zi5] /son/
        玩 玩 [wan2] /to play/
        王 王 [Wang2] /surname Wang/
        王 王 [wang2] /king/
        王 王 [wang4] /to rule/to reign over/
        先生 先生 [xian1 sheng5] /Mr./
        中國 中国 [Zhong1 guo2] /China/
        中國人 中国人 [Zhong1 guo2 ren2] /Chinese person/
        西安 西安 [Xi1 an1] /Xi'an/
        西安市 西安市 [Xi1 an1 Shi4] /Xi'an, sub-provincial city/
        女兒 女儿 [nu:3 er2] /daughter/
        女人 女人 [nu:3 ren2] /woman/
        女人 女人 [nu:3 ren5] /wife/
        綠 绿 [lu:4] /green/
        東西 东西 [Dong1 Xi1] /East and West/
        東西 东西 [dong1 xi1] /east and west/
        東西 东西 [dong1 xi5] /thing/stuff/
        便宜 便宜 [bian4 yi2] /convenient/
        便宜 便宜 [pian2 yi5] /cheap/
        睡 睡 [shui4] /to sleep/
        覺 觉 [jiao4] /a nap/a sleep/
        覺 觉 [jue2] /to feel/
        覺得 觉得 [jue2 de5] /to think/to feel/
        地 地 [de5] /-ly/
        地 地 [di4] /earth/ground/
        慢慢 慢慢 [man4 man4] /slowly/
        說 说 [shui4] /to persuade/
        說 说 [shuo1] /to speak/
        看 看 [kan1] /to look after/
        看 看 [kan4] /to see/
        過 过 [Guo4] /surname Guo/
        過 过 [guo4] /to cross/to go over/
        過 过 [guo5] /(experienced action marker)/
        這 这 [zhe4] /this/
        隻 只 [zhi1] /classifier for birds/
        只 只 [zhi3] /only/merely/
        三 三 [San1] /surname San/
        三 三 [san1] /three/
        貓 猫 [mao1] /cat/
        有 有 [you3] /to have/
        在 在 [zai4] /at/
        電影 电影 [dian4 ying3] /movie/
        電影院 电影院 [dian4 ying3 yuan4] /cinema/
        大學 大学 [da4 xue2] /university/
        大學生 大学生 [da4 xue2 sheng1] /university student/
        從 从 [cong2] /from/
        小 小 [xiao3] /small/
        小學 小学 [xiao3 xue2] /elementary school/
        從小 从小 [cong2 xiao3] /from childhood/
        學 学 [xue2] /to learn/
        一心一意 一心一意 [yi1 xin1 yi1 yi4] /wholeheartedly/
        二次方程 二次方程 [[er4ci4 fang1cheng2]] /quadratic equation/
        挲 挲 [sa5] /used in 摩挲[ma1 sa5]/
        挲 挲 [sha1] /to touch gently/to stroke/
    """.trimIndent()

    private val source = DictionarySource("cedict", WordLanguage.Chinese, "en", "Test", "CC", "", "", "", 1000, null, null, false, 3)

    private fun store(text: String? = cedict): DictionaryStore {
        val dir = temp.newFolder()
        if (text != null) DictionaryStore.convert(source, temp.newFile().apply { writeText(text) }, File(dir, "cedict.words"))
        return DictionaryStore(dir, listOf(source))
    }

    private val lines by lazy { PinyinLines(store()) }
    private fun read(line: String) = lines.of(line).joinToString(" ") { it.text }

    @Test
    fun `the reading of a character depends on its word`() {
        assertEquals("yínháng bùxíng", read("银行不行"))
        assertEquals("shǒudū wǒmen dōu qù", read("首都我们都去"))
        assertEquals("xiàozhǎng hěn gāo", read("校长很高"))
        assertEquals("zhòngyào chóngxīn", read("重要，重新"))
        assertEquals("juéde", read("觉得"))
    }

    @Test
    fun `alone it is the usual one or what stands around it says it`() {
        assertEquals("xíng", read("行！"))
        assertEquals("zhè háng wǒ hěn hǎo", read("这行我很好"))
        assertEquals("hěn cháng", read("很长"))
        assertEquals("tā zhǎng de hěn gāo", read("他长得很高"))
        assertEquals("hěn zhòng", read("很重"))
        assertEquals("chóng zuò", read("重做"))
        assertEquals("wǒ hái qù", read("我还去"))
        assertEquals("nǐ huán qián", read("你还钱"))
        assertEquals("shuì jiào", read("睡觉"))
        assertEquals("sān zhī māo", read("三只猫"))
        assertEquals("wǒ zhǐ yǒu qián", read("我只有钱"))
        assertEquals("wǒ qù guo", read("我去过"))
        assertEquals("mànmàn de shuō", read("慢慢地说"))
        assertEquals("zài dì", read("在地"))
    }

    @Test
    fun `de and le`() {
        assertEquals("wǒ děi zǒu le", read("我得走了"))
        assertEquals("pǎo de kuài", read("跑得快"))
        assertEquals("dé bìng", read("得病"))
        assertEquals("déle", read("得了！"))
        assertEquals("chī de liǎo", read("吃得了"))
        assertEquals("bùdéliǎo", read("不得了"))
        assertEquals("wǒ de", read("我的"))
    }

    @Test
    fun `written as in books for learners`() {
        // Not as it changes when said
        assertEquals("bùshì yīgè", read("不是一个"))
        assertEquals("yínháng", read("銀行"))
        assertEquals("Zhōngguórén", read("中国人"))
        assertEquals("Xī'ān", read("西安"))
        assertEquals("Xī'ān Shì", read("西安市"))
        assertEquals("nǚ'ér lǜ", read("女儿绿"))
        // Women, not wives
        assertEquals("nǚrén", read("女人"))
        assertEquals("yī xīn yī yì", read("一心一意"))
        assertEquals("èrcì fāngchéng", read("二次方程"))
    }

    @Test
    fun `an r at the end belongs to the word before`() {
        assertEquals("nǎr", read("哪儿"))
        assertEquals("shìr", read("事儿"))
        assertEquals("qù wánr", read("去玩儿"))
        assertEquals(listOf(1 to 3), lines.of("去玩儿").drop(1).map { it.start to it.end })
        assertEquals("wǒ érzi", read("我儿子"))
        // A child, and not the end of the word
        assertEquals("wǒ ér", read("我儿"))
    }

    @Test
    fun `names only where someone is meant`() {
        assertEquals("Wáng xiānsheng hěn gāo", read("王先生很高"))
        assertEquals("wáng", read("王"))
        assertEquals("qián", read("钱"))
    }

    @Test
    fun `things before east and west`() {
        assertEquals("dōngxi hěn piányi", read("东西很便宜"))
        // Not in any list: the one that stands for itself
        assertEquals("shā", read("挲"))
    }

    @Test
    fun `traditional characters are read the same`() {
        for ((simplified, traditional) in listOf("他长得很高" to "他長得很高", "你还钱" to "你還錢", "睡觉" to "睡覺", "三只猫" to "三隻貓", "我去过" to "我去過", "吃得了" to "吃得了", "去玩儿" to "去玩兒", "我们的东西" to "我們的東西", "慢慢地说" to "慢慢地說")) {
            assertEquals(read(simplified), read(traditional), traditional)
        }
    }

    @Test
    fun `what is not chinese is left alone`() {
        val line = "- OK，我们 3 去 KTV…\n♪ 好！"
        val found = lines.of(line)
        assertEquals(listOf("我们", "去", "好"), found.map { line.substring(it.start, it.end) })
        assertEquals(listOf("wǒmen", "qù", "hǎo"), found.map { it.text })
        assertEquals(emptyList(), lines.of("Bonjour, 42 !"))
        // Not in the dictionary, also one that takes two places in the text
        assertEquals("wǒ", read("龘我\uD840\uDC0B"))
    }

    @Test
    fun `words are cut so that nothing is left over`() {
        assertEquals("cóng xiǎoxué", read("从小学"))
        assertEquals("cóngxiǎo xué", read("从小 学"))
        assertEquals("dàxuéshēng", read("大学生"))
        assertEquals("diànyǐngyuàn", read("电影院"))
    }

    @Test
    fun `worked out once, and again with another dictionary`() {
        assertSame(lines.of("我们去"), lines.of("我们去"))
        assertEquals(emptyList(), PinyinLines(store(null)).of("我们去"))
    }

    @Test
    fun `only for chinese subtitles`() {
        assertTrue(PinyinLines.isFor(sequenceOf("你好", "OK", "我们走吧")))
        assertFalse(PinyinLines.isFor(sequenceOf("The sign says 出口", "And now?", "We go", "There")))
        assertFalse(PinyinLines.isFor(sequenceOf("明日は雨が降るでしょう", "電車")))
        assertFalse(PinyinLines.isFor(emptySequence()))
    }
}
