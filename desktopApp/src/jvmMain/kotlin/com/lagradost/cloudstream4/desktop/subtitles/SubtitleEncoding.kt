package com.lagradost.cloudstream4.desktop.subtitles

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset

/**
 * Tells what encoding the bytes of a subtitle file are in, none of the formats says so. What is valid UTF-8 always is that.
 * Anything else is read in each encoding old subtitles use, and the one whose characters are the ones people write most
 * wins: read the wrong way, Chinese or Russian turns into signs and characters hardly anyone has ever seen. Western text
 * stays Windows-1252 whenever it makes sense as that.
 */
internal object SubtitleEncoding {
    /** The text of [bytes]. [language] is a code like "zh-cn" when it is known, a hint that only helps where the bytes leave a doubt. */
    fun decode(bytes: ByteArray, language: String? = null): String {
        val charset = of(bytes, language)
        if (charset != Charsets.UTF_8 && charset !in UNICODE && isMostlyUtf8(bytes)) return byLine(bytes, language)
        return String(bytes, charset).removePrefix("\uFEFF")
    }

    fun of(bytes: ByteArray, language: String? = null): Charset {
        marked(bytes)?.let { return it }
        wide(bytes)?.let { return it }
        if (isUtf8(bytes)) return Charsets.UTF_8
        return legacy(sample(bytes), language?.substringBefore('-')?.lowercase())
    }

    /** The languages a hint helps with */
    val languages: Set<String> get() = (RELATED + OTHERS).flatMapTo(LinkedHashSet()) { it.languages }

    private val UNICODE = setOf(Charsets.UTF_16LE, Charsets.UTF_16BE)

    private fun marked(bytes: ByteArray): Charset? {
        fun starts(vararg mark: Int) = bytes.size >= mark.size && mark.indices.all { bytes[it] == mark[it].toByte() }
        return when {
            starts(0xEF, 0xBB, 0xBF) && isUtf8(bytes) -> Charsets.UTF_8
            starts(0xFF, 0xFE) -> Charsets.UTF_16LE
            starts(0xFE, 0xFF) -> Charsets.UTF_16BE
            else -> null
        }
    }

    /** UTF-16 without a mark: every other byte of the times and numbers in the file is zero. No other text has zeros. */
    private fun wide(bytes: ByteArray): Charset? {
        val pairs = minOf(bytes.size, SAMPLE) / 2
        if (pairs < 4) return null
        val zeros = IntArray(2)
        for (i in 0 until pairs * 2) if (bytes[i] == 0.toByte()) zeros[i % 2]++
        val charset = if (zeros[1] > zeros[0]) Charsets.UTF_16LE else Charsets.UTF_16BE
        // 一 and a few more characters have a zero in the other place
        return charset.takeIf { zeros.max() > pairs / 8 && zeros.min() < zeros.max() / 3 }
    }

    private fun isUtf8(bytes: ByteArray, from: Int = 0, to: Int = bytes.size): Boolean = try {
        Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes, from, to - from))
        true
    } catch (_: CharacterCodingException) {
        false
    }

    /** UTF-8 with a damaged character or a few lines someone added in another encoding, which would cost all the others */
    private fun isMostlyUtf8(bytes: ByteArray): Boolean {
        val (good, bad) = lines(bytes).partition { isUtf8(bytes, it.first, it.last + 1) }
        return good.sumOf { special(bytes, it) } > 3 * bad.sumOf { special(bytes, it) }
    }

    private fun byLine(bytes: ByteArray, language: String?): String {
        val rest = lines(bytes).filterNot { isUtf8(bytes, it.first, it.last + 1) }
        val charset = legacy(rest.map { bytes.copyOfRange(it.first, it.last + 1) }.reduce(ByteArray::plus), language?.substringBefore('-')?.lowercase())
        return lines(bytes).joinToString("") { line ->
            val text = String(bytes, line.first, line.last + 1 - line.first, Charsets.UTF_8)
            // One broken character among whole ones is damage, not another encoding
            if (text.count { it == '\uFFFD' } * 2 <= text.count { it.code >= 0x80 && it != '\uFFFD' }) text
            else String(bytes, line.first, line.last + 1 - line.first, charset)
        }.removePrefix("\uFEFF")
    }

    /** With the end of the line, which is the same byte in all of these encodings */
    private fun lines(bytes: ByteArray): List<IntRange> = buildList {
        var start = 0
        for (i in bytes.indices) if (bytes[i] == '\n'.code.toByte() || i == bytes.lastIndex) {
            add(start..i)
            start = i + 1
        }
    }

    private fun special(bytes: ByteArray, line: IntRange) = line.count { bytes[it] < 0 }

    /** The lines that are not plain ASCII, all others are the same in every encoding */
    private fun sample(bytes: ByteArray): ByteArray {
        val kept = java.io.ByteArrayOutputStream()
        for (line in lines(bytes)) {
            if (kept.size() > SAMPLE) break
            if (special(bytes, line) > 0) kept.write(bytes, line.first, minOf(line.last + 1 - line.first, SAMPLE))
        }
        return kept.toByteArray()
    }

    /** [language] is one without a country here */
    private fun legacy(sample: ByteArray, language: String?): Charset {
        fun scoreOf(reading: Reading) = reading.score(String(sample, reading.charset))
        val western = scoreOf(WESTERN)
        // Hardly told from Western text without knowing the language: è is č there. French has à and ê too, which Czech has not.
        RELATED.firstOrNull { language in it.languages }?.let { related ->
            val score = scoreOf(related)
            val differs = sample.count { it < 0 && String(byteArrayOf(it), related.charset) != String(byteArrayOf(it), WESTERN.charset) }
            if (score >= SURE && (score > western + 0.3 || score >= western && differs >= 3)) return related.charset
        }
        if (western >= SURE) return WESTERN.charset
        return (OTHERS + RELATED).map { it to scoreOf(it) + if (language in it.languages) HINT else if (it.isRare) -DOUBT else 0.0 }
            .filter { (_, score) -> score > maxOf(western, 0.0) }
            .maxByOrNull { (_, score) -> score }?.first?.charset ?: WESTERN.charset
    }

    /** How text looks when it is read in the right encoding */
    private abstract class Reading(name: String, val languages: Set<String>, val isRare: Boolean = false) {
        val charset: Charset = Charset.forName(name)

        /** How usual the character at [i] is, from 3 to -8 */
        protected abstract fun usual(text: String, i: Int): Int

        fun score(text: String): Double {
            var sum = 0L
            var count = 0
            for (i in text.indices) if (text[i].code >= 0x80) {
                sum += usual(text, i)
                count++
            }
            return if (count == 0) 0.0 else sum.toDouble() / count
        }
    }

    /** Text of characters that take two bytes. [ordinary] is what the ones that everyone knows start with. */
    private class Characters(
        name: String, languages: Set<String>, common: String, ordinary: IntRange, kana: Int, known: Int = 1, isRare: Boolean = false,
    ) : Reading(name, languages, isRare) {
        private val scores by lazy {
            ByteArray(0x10000) { RARE }.also { scores ->
                fun set(chars: Iterable<Char>, score: Int) = chars.forEach { scores[it.code] = score.toByte() }
                // A new line after each, or one that does not exist would take a byte of the next
                val all = ordinary.flatMap { first -> (0x40..0xFE).flatMap { listOf(first.toByte(), it.toByte(), '\n'.code.toByte()) } }
                set(String(all.toByteArray(), charset).asIterable(), known)
                // Notes, stars and arrows, then the marks of a sentence, also the wide ones
                set('\u2000'..'\u27BF', 0)
                set('\u3000'..'\u301F', 1)
                set('\uFF01'..'\uFF5E', 1)
                set("·—–‘’“”…「」『』、。《》".asIterable(), 1)
                set('\u3041'..'\u30FE', kana)
                set('\uFF61'..'\uFF9F', -3)
                set(common.asIterable(), 3)
                set('\u0080'..'\u009F', BROKEN)
                set('\uE000'..'\uF8FF', BROKEN)
                set(listOf('\uFFFD'), BROKEN)
            }
        }

        override fun usual(text: String, i: Int): Int = scores[text[i].code].toInt()
    }

    /**
     * Text of [letters], where each takes one byte. The [frequent] ones are most of any text in words of nothing but these
     * letters. Without them they stand among the plain ones, like é.
     */
    private class Letters(name: String, languages: Set<String>, private val letters: String, private val frequent: String? = null, isRare: Boolean = false) :
        Reading(name, languages, isRare) {
        override fun usual(text: String, i: Int): Int {
            val char = text[i]
            val before = text.getOrElse(i - 1) { ' ' }
            val after = text.getOrElse(i + 1) { ' ' }
            fun isPlain(other: Char) = other in 'a'..'z' || other in 'A'..'Z'
            if (char == '\u2019' && isPlain(before) && isPlain(after)) return 3
            // In words of other letters these prove nothing, "…" alone is in every encoding
            if (char in MARKS) return if (frequent != null) 0 else if (before.code < 0x80 || after.code < 0x80) 2 else 0
            if (char.lowercaseChar() !in letters) return if (frequent == null && char in "ðþýÐÞÝ") 1 else if (char.isLetter()) -2 else -4
            // "éÉ" is not written, and in the wrong encoding it is everywhere
            if (char.isUpperCase() && before.isLowerCase()) return -4
            if (frequent != null) return if (isPlain(before) || isPlain(after)) -4 else if (char.lowercaseChar() in frequent) 3 else 1
            val around = listOf(before, after)
            // Two as in "créée" and "ação", never three
            return when (around.count { it.code >= 0x80 && it !in MARKS }) {
                0 -> if (around.any(::isPlain)) 3 else if (around.all { it in MARKS }) 1 else 2
                1 -> 1
                else -> -4
            }
        }
    }

    private const val SAMPLE = 64 * 1024
    private const val RARE: Byte = -2
    private const val BROKEN = -8

    /** Text that is Western for certain reaches this, nothing else comes close to it */
    private const val SURE = 1.5
    private const val HINT = 0.7
    private const val DOUBT = 1.2

    /** What stands between words in all of the Windows encodings */
    private const val MARKS = "\u2018\u2019\u201A\u201C\u201D\u201E«»‹›–—…°ºª¿¡·•©®™€£×µ\u00A0\u00AD№"

    /** The characters most often said, in both ways of writing them. A third of a percent of all there are is most of any text. */
    private const val CHINESE =
        "的一是了我不人在他有上到大地中你生年那要她出也得里自以可下而天去能小多心都好看起成只如事把用第想作美面最女前所同日手又行意方期它老因名法知世什次使身者被高已其此正明力理定本公特做外孩相西果走月十三工物每真打太新比才便夫再部水像眼加主界利海受德少克先口由死安性白或住望命花更拉神母父直字平友放至接告入笑内英民何往度山男解叫任金快原吃立象四失士音目呢病始完今求王空思切怎非找元曾言干流即指反交林晚球早量苦火布近坐星五司巴奇且婚台夜青北久越落形影百令吧步留市半送容首根式取照石古似足双妻客南站黑福城故脸包持千志阿消算酒需幸念功官待究跟穿室易居突皮哪倒具永味引食注某沉默土料底座八除跑亮假掉京初香停李助激帝忘支春木班睡六波皇急弟店否草止州朝封睛板角忙哥呼若雨姐充案冷露搞吗啊嗨嘿哦喔噢嗯唉哎呀吓哈啦咱俩妈爸您丢妙喂聊杀救坏" +
            "这们来时为说国着后会过对么发当没还样种开总从无现动头经长儿爱给间两亲进话与见问尔点几实声车机气并别书体却电门听许写马难结乐东记处让应场报关张认军岁觉路带万边风师变数满战远轻条达业罗钱语离飞欢约题该论终请医决传画读运则产视连类队观尽红识术热兴谈极随讲办强华计装转诉称丽领节统断历惊选紧争维绝树系伤愿谁准联妇纪买静诗独复确单举仅费图刚脑响礼细专黄块脚灵据众笔备习务须试怀调广显梦错线温虽养际阳纸验够严证饭忘顾谢帮对样钟怕件份枪伙计划确实赶紧抓抱歉必须" +
            "這們來時為說國著後會過對麼發當沒還樣種開總從無現動頭經長兒愛給間兩親進話與見問爾點幾實聲車機氣並別書體卻電門聽許寫馬難結樂東記處讓應場報關張認軍歲覺路帶萬邊風師變數滿戰遠輕條達業羅錢嗎語離飛歡約題該論終請醫決傳畫讀運則產視連類隊觀盡紅識術熱興談極隨講辦強華計裝轉訴稱麗領節統斷歷驚選緊爭維絕樹係傷願誰準聯婦紀買靜詩獨復確單舉僅費圖剛腦響禮細專黃塊腳靈據眾筆備習務須試懷調廣顯夢錯線溫雖養際陽紙驗夠嚴證飯顧謝幫鐘媽妳甚裡嘛槍夥趕殺壞臉雙歲唔嘅咗喺佢哋啲嘢咁冇"
    private const val JAPANESE = "私何人今大行見事言思出来気手知時日分一子上中下本前生会方間入先待帰俺君彼女僕誰話聞食死殺父母兄姉家友達名国年月火水金土自体心声目口足車学校仕神様愛信助戦早長高小新良悪好楽必要当然絶対違無全少多々"
    private const val KOREAN =
        "이다는을에가고지하한의은어해나아도리로그사있자기니들서보요대게만내거네야를면시주여없일안정말무우마수저었인라왜뭐건것까았오예됐했할줄좀제너당신우린습겠세상좋알았죠잖데군부려버렸난널날전화처럼러미모두무슨뭘생각람때진짜그래더구원장소식살죽싶을걸겁렇떻게국천비스트성공계속찾잘못같음아빠엄마친싸움집돈차번해돼되된될연락위험전부언제어디누와과연방문조심바로적실간동경찰선밤늘잊잡놈밖른"

    private val WESTERN = Letters("windows-1252", emptySet(), "àâäçèéêëîïôöùûüÿñáíóúãõåæøœßìòšž")
    private val RELATED = listOf(
        "windows-1250" to mapOf("pl" to "ąćęłńóśźż", "cs" to "áčďéěíňóřšťúůýž", "sk" to "áäčďéíľĺňóôŕšťúýž", "hu" to "áéíóöőúüű", "ro" to "ăâîşţ", "hr" to "čćđšž", "sr" to "čćđšž", "bs" to "čćđšž", "sl" to "čšž"),
        "windows-1254" to mapOf("tr" to "çğıöşüâîû"),
    ).flatMap { (charset, alphabets) -> alphabets.map { (language, letters) -> Letters(charset, setOf(language), letters, isRare = true) } }

    /** All of these also need their module of the Java runtime, jdk.charsets, which is packaged with the app */
    private val OTHERS = listOf(
        // Everything a GBK or GB2312 file can have in it, and more
        Characters("GB18030", setOf("zh"), CHINESE, 0xB0..0xD7, kana = 2),
        Characters("Big5-HKSCS", setOf("zh"), CHINESE, 0xA4..0xC6, kana = -1),
        // Its characters alone prove nothing, Japanese lines always have kana
        Characters("windows-31j", setOf("ja"), JAPANESE, 0x88..0x97, kana = 3, known = 0),
        Characters("EUC-JP", setOf("ja"), JAPANESE, 0xB0..0xCF, kana = 3, known = 0, isRare = true),
        Characters("x-windows-949", setOf("ko"), KOREAN, 0xB0..0xC8, kana = -1),
        Letters("windows-1251", setOf("ru", "uk", "bg", "sr", "mk", "be"), "абвгдежзийклмнопрстуфхцчшщъыьэюяёіїєґўјљњћђџѓќѕ", "оеаинтсрвл"),
        Letters("KOI8-R", setOf("ru", "uk", "bg"), "абвгдежзийклмнопрстуфхцчшщъыьэюяё", "оеаинтсрвл"),
        Letters("windows-1253", setOf("el"), "αβγδεζηθικλμνξοπρσςτυφχψωάέήίόύώϊϋΐΰ", "αοιετσνηυρ", isRare = true),
        Letters("windows-1255", setOf("he", "iw"), "אבגדהוזחטיךכלםמןנסעףפץצקרשתְֱֲֳִֵֶַָֹֻּׁׂ", "יוהלאמרתבש", isRare = true),
        Letters("windows-1256", setOf("ar", "fa", "ur"), "ءآأؤإئابةتثجحخدذرزسشصضطظعغفقكلمنهوىيپچژگًٌٍَُِّْـ،؟؛", "اليمونرتبه", isRare = true),
        Letters("x-windows-874", setOf("th"), ('\u0E01'..'\u0E5B').joinToString(""), "านรอกเงยลม่้", isRare = true),
    )
}
