package com.lagradost.cloudstream4.desktop.subtitles.words

import java.text.Normalizer

/**
 * Which reading is meant where the dictionary has more than one. Its order does not tell: entries of a word are sorted by
 * their pinyin, so dé comes before de and cháng before zhǎng. How many meanings an entry has says more, but not for the
 * small words that are in every other line. Those are listed here, with what around them decides.
 */
internal object PinyinChoices {
    /** The usual reading of a character that stands alone, in simplified characters. All others go by their entries. */
    private val alone = (
        "的de 了le 着zhe 得de 地dì 过guò 吗ma 呢ne 吧ba 啊a 呀ya 哇wa 嘛ma 啦la 么me 们men 个gè 不bù 没méi 有yǒu 是shì 说shuō 都dōu 还hái 会huì 要yào 给gěi " +
            "和hé 为wèi 行xíng 长cháng 重zhòng 只zhǐ 种zhǒng 发fā 干gàn 少shǎo 大dà 好hǎo 数shù 觉jué 乐lè 便biàn 分fēn 教jiāo 相xiāng 看kàn 假jiǎ 倒dào 空kōng " +
            "更gèng 间jiān 当dāng 背bèi 转zhuǎn 弹tán 调tiáo 系xì 参cān 藏cáng 传chuán 量liàng 落luò 应yīng 朝cháo 露lù 血xuè 薄báo 曾céng 称chēng 冲chōng " +
            "处chù 答dá 担dān 钉dīng 斗dòu 佛fó 供gōng 号hào 喝hē 哄hǒng 划huà 晃huàng 几jǐ 夹jiā 监jiān 将jiāng 角jiǎo 结jié 解jiě 尽jìn 劲jìn 禁jìn 卷juǎn 卡kǎ 壳ké " +
            "拉lā 累lèi 凉liáng 淋lín 笼lóng 率lǜ 论lùn 蒙méng 模mó 难nán 宁níng 片piàn 漂piāo 铺pū 曲qǔ 圈quān 散sàn 丧sàng 扫sǎo 色sè 扇shàn 上shàng 舍shě 什shén " +
            "胜shèng 盛shèng 石shí 似sì 宿sù 提tí 挑tiāo 通tōng 吐tǔ 吓xià 鲜xiān 巷xiàng 削xiāo 兴xìng 旋xuán 饮yǐn 晕yūn 脏zāng 扎zhā 炸zhà 占zhàn 涨zhǎng 正zhèng " +
            "中zhōng 钻zuān 作zuò 折zhé 粘zhān 挣zhèng 载zài 与yǔ 语yǔ 雨yǔ 衣yī 车chē 女nǚ 其qí 家jiā 见jiàn 把bǎ 被bèi 比bǐ 叫jiào 打dǎ 亲qīn 头tóu 里lǐ 子zǐ 万wàn 百bǎi " +
            "六liù 食shí 白bái 绿lǜ 识shí 思sī 王wáng 风fēng 切qiē 仇chóu 单dān 查chá 任rèn 盖gài 区qū 尾wěi 厦shà 剥bāo 嚼jiáo 熟shú 堡bǎo 臭chòu 恶è 否fǒu 服fú 杆gān 骨gǔ " +
            "观guān 冠guàn 龟guī 横héng 糊hú 混hùn 纤xiān 校xiào 可kě 俩liǎ 埋mái 脉mài 闷mèn 秘mì 磨mó 抹mǒ 泥ní 拧nǐng 弄nòng 胖pàng 泡pào 喷pēn 劈pī 撇piě 屏píng 迫pò " +
            "奇qí 强qiáng 悄qiāo 翘qiào 塞sāi 稍shāo 省shěng 拾shí 属shǔ 刷shuā 踏tà 体tǐ 瓦wǎ 邪xié 遗yí 予yǔ 择zé 爪zhǎo 症zhèng 轴zhóu 综zōng 谁shéi 那nà 这zhè 哪nǎ " +
            "嗯èn 哦ò 喂wèi 哎āi 唉āi 哈hā 嘿hēi 嗨hāi 噢ō 呵hē 哟yō 咳ké 他tā 她tā 它tā 你nǐ 我wǒ 您nín 在zài 就jiù 也yě 很hěn 来lái 去qù 能néng 想xiǎng 一yī 二èr 三sān 两liǎng 人rén " +
            "到dào 跟gēn 让ràng 对duì 从cóng 用yòng 做zuò 走zǒu 吃chī 听tīng 问wèn 找zhǎo 又yòu 真zhēn 最zuì 才cái 快kuài 再zài 先xiān 下xià 红hóng 泊bó 伯bó 纪jì 秋qiū 度dù 适shì 合hé 济jì " +
            "尺chǐ 楼lóu 陆lù 眯mī 南nán 呐na 啥shá 咋zǎ 咯gē 哼hēng 嘘xū 呸pēi 喔ō 唔wú 噻sāi 呗bei 喽lou 咱zán 俺ǎn " +
            "跑pǎo 别bié 差chà 挨āi 降jiàng 缝féng 炮pào 扛káng 待dài 撒sā 奔bēn 仔zǎi 压yā 咽yàn 骑qí 妻qī 台tái 娜nà 匹pǐ 攒zǎn 燕yàn 创chuàng 勒lēi 摩mó 抢qiǎng 呛qiàng 乘chéng 隔gé 华huá 令lìng"
        ).split(' ').associate { it.take(1).single() to it.drop(1) }

    /** The same for words, where the dictionary has another one that is said less in a film */
    private val words = (
        "便宜piányi 朝阳zhāoyáng 教授jiàoshòu 大夫dàifu 倒车dàochē 得了déle 空地kòngdì 出差chūchāi 当年dāngnián 当天dāngtiān 当时dāngshí 当日dāngrì 好事hǎoshì 好好hǎohǎo 正当zhèngdāng 琢磨zuómo " +
            "过去guòqù 实在shízài 自然zìrán 精神jīngshén 兄弟xiōngdì 花费huāfèi 大气dàqì 冷战lěngzhàn 过年guònián 来往láiwǎng 教会jiàohuì 恶心ěxin 地下dìxià 重重chóngchóng 长发chángfà 不了bùliǎo 一行yīxíng " +
            "生长shēngzhǎng 分子fēnzǐ 对象duìxiàng 行人xíngrén 一共yīgòng 中间zhōngjiān 结实jiēshi 几个jǐge 朝向cháoxiàng 上来shànglái 下来xiàlái 开头kāitóu 结果jiéguǒ 东家dōngjiā 开关kāiguān 上下shàngxià 左右zuǒyòu " +
            "没事méishì 反正fǎnzhèng 调配diàopèi 露头lùtóu 会长huìzhǎng 行长hángzhǎng 数数shǔshù 不是bùshì 女人nǚrén 男人nánrén 火烧huǒshāo 拉手lāshǒu 自在zìzài 种地zhòngdì 重来chónglái"
        ).split(' ').associate { it.takeWhile(WordText::isHan) to it.dropWhile(WordText::isHan) }

    /** Who does something, or how. After them 得 is "have to" */
    private const val SUBJECTS = "我你您他她它们咱谁就都也还可只总又先真必非人"
    private const val NUMBERS = "一二两三四五六七八九十百千半几每0123456789"

    private fun String.last(within: String) = lastOrNull()?.let { it in within } == true
    private fun String.starts(with: String) = firstOrNull()?.let { it in with } == true

    /** [text] stands between [left] and [right], all in simplified characters. Null when nothing there decides it. */
    fun byContext(text: String, left: String, right: String): String? = when (text) {
        // To get, to have to, or between a verb and how it is done
        "得" -> if (right.starts("第奖病癌冠的过分")) "dé" else if (!left.endsWithHan() || left.last(SUBJECTS)) (if (right.startsWithHan()) "děi" else "dé") else "de"
        // 吃得了: to be able to
        "了" -> "liǎo".takeIf { left.last("得不") }
        "长" -> "zhǎng".takeIf { right.starts("得大高出胖满成着了") || left.last("越") && right.starts("越") }
        "重" -> "chóng".takeIf { right.starts("做写看拍来开启建说试选算装玩复获返") }
        "行" -> "háng".takeIf { left.last("两几每本第三四五六七八九十") || left.last("这那哪") && right.startsWithHan() && !right.starts("吗吧不呢啊了的") }
        "一行" -> "yīháng".takeIf { !right.starts("人") }
        // To give back, not still
        "还" -> "huán".takeIf { left.last("没不") || right.starts("给钱债清贷") || right.starts("你我他她") && right.drop(1).removePrefix("们").let { !it.startsWithHan() || it.starts("的钱一清个公自") } }
        "地" -> "de".takeIf { right.startsWithHan() && left.takeLastWhile(WordText::isHan).length >= 2 && !left.last("的这那块片份寸哪种扫拖一") }
        "只" -> "zhī".takeIf { left.last(NUMBERS) || left.last("这那哪") }
        "种" -> "zhòng".takeIf { right.starts("树花菜地田草瓜豆粮果稻在了") }
        "觉" -> "jiào".takeIf { "睡" in left.takeLast(4) }
        "假" -> "jià".takeIf { left.takeLast(4).any { it in "请放休" } }
        "倒" -> "dǎo".takeIf { left.last("跌摔晕昏推撞绊打吓病累") }
        "空" -> "kòng".takeIf { left.last("有没抽") }
        "干" -> "gān".takeIf { left.last("擦吹晾喝烘晒") }
        // Something that was done once
        "过" -> "guo".takeIf { left.endsWithHan() && !right.starts("得日年节生桥河街马夜冬期") && !left.last("我你您他她它们咱谁不没要会能想就都也再快刚经可以得难好日生的先") }
        // To fall asleep, not to find
        "着" -> "zháo".takeIf { left.last("不得睡") }
        // To stay somewhere
        "待" -> "dāi".takeIf { right.starts("在着会一") }
        "弹" -> "dàn".takeIf { left.last("颗枚") }
        "系" -> "jì".takeIf { right.starts("上好着紧") }
        "盛" -> "chéng".takeIf { right.starts("饭汤") }
        "数" -> "shǔ".takeIf { right.starts("数一到钱") }
        "为" -> "wéi".takeIf { left.last("成作视称") }
        "中" -> "zhòng".takeIf { left.last("打射猜") }
        "背" -> "bēi".takeIf { right.starts("着包") }
        "吐" -> "tù".takeIf { right.starts("了") || left.last("要") }
        "量" -> "liáng".takeIf { right.starts("一体了") }
        "啊" -> "ā".takeIf { !left.endsWithHan() }
        "呀" -> "yā".takeIf { !left.endsWithHan() }
        "哇" -> "wā".takeIf { !left.endsWithHan() }
        "教会" -> "jiāohuì".takeIf { right.starts("我你您他她") }
        else -> null
    }

    private fun String.endsWithHan() = lastOrNull()?.let(WordText::isHan) == true
    private fun String.startsWithHan() = firstOrNull()?.let(WordText::isHan) == true

    /** After one of these 儿 is a child or a son, else only the r at the end of a word */
    fun isChild(left: String) = !left.endsWithHan() || left.last("我你他她吾孩皇生的婴幼女男一个")

    /** 吃得了 is 吃 and 得了, but said like 得 and 了 */
    fun isAbility(left: String) = left.endsWithHan() && !left.last(SUBJECTS)

    private val titles = setOf("先生", "小姐", "太太", "女士", "老师", "医生", "总", "经理", "警官", "队长", "局长", "校长", "教授", "律师", "师傅", "夫人", "老板", "主任", "部长", "将军", "大人", "公子", "姑娘", "阿姨", "叔叔", "哥", "姐")

    /** Someone's name comes before it: 王先生 */
    fun isTitle(text: String?) = text in titles

    private fun plain(reading: String) = reading.replace(" ", "")
    private val DictionaryEntry.isName get() = reading?.firstOrNull()?.isUpperCase() == true

    /** The reading of [text], one of those of [entries]. [name] when it is someone's. */
    fun choose(text: String, entries: List<DictionaryEntry>, left: String, right: String, name: Boolean): String? {
        val all = entries.filter { !it.reading.isNullOrBlank() }
        if (name) all.firstOrNull { it.isName }?.let { return it.reading }
        val candidates = all.filterNot { it.isName }.ifEmpty { all }
        val readings = candidates.map { it.reading!! }.distinct()
        if (readings.size < 2) return readings.firstOrNull()
        fun find(wanted: String?) = readings.firstOrNull { plain(it) == wanted }
        find(byContext(text, left, right))?.let { return it }
        find(if (text.length == 1) alone[text.single()] else words[text])?.let { return it }
        // 东西 is a thing far more often than east and west: where only the tone is lost at the end, that is how people say it
        if (text.length > 1 && text.last() !in "来去") {
            val light = readings.filter { it.split(' ').drop(1).any(::isLight) }
            light.firstOrNull { said -> readings.all { withoutTones(it) == withoutTones(said) } }?.let { return it }
        }
        return readings.maxBy { reading -> candidates.filter { it.reading == reading }.sumOf(::weight) }
    }

    private fun decomposed(reading: String) = Normalizer.normalize(reading, Normalizer.Form.NFD)
    /** Not the two dots of ü, that is another letter */
    private fun withoutTones(reading: String) = decomposed(reading).filterNot { it in TONES }.replace(" ", "")
    private fun isLight(syllable: String) = decomposed(syllable).none { it in TONES }
    private const val TONES = "\u0304\u0301\u030C\u0300"

    private val rare = Regex("""\bvariant of\b|^surname |^used in |^see |^see also |^abbr\. |\(archaic\)|\(old\)|\(literary\)|\(dialect\)|\bdialect\b|\bJapanese\b|^\(Tw\)|\bin classical\b""", RegexOption.IGNORE_CASE)

    /** How much there is to say about it */
    private fun weight(entry: DictionaryEntry): Int = entry.meanings.sumOf { (if (rare.containsMatchIn(it.text)) 1 else 4).toInt() }
}
