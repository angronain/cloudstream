package com.lagradost.cloudstream4.desktop.subtitles

/** Lines as people say them in films, written for these tests, with the encodings their files come in */
internal object EncodingSamples {
    class Language(val code: String, val charsets: List<String>, lines: String) {
        val lines = lines.trimIndent().lines()
    }

    val english = """
        Where have you been all night?
        I told you not to open that door.
        We have ten minutes, maybe less.
        She said she'd call when the train got in.
        Nobody leaves until I find my keys.
        It was raining the day we met.
        Put the bag down and turn around.
        That's the best soup I've ever had.
    """.trimIndent().lines()

    val all = listOf(
        Language(
            "fr", listOf("windows-1252"), """
            Où étais-tu passé toute la nuit ?
            Je t'avais dit de ne pas ouvrir cette porte.
            Ça va être à moi de décider, d'accord ?
            Elle a créé cette société il y a dix ans.
            « Très bien, dit-il, on verra ça demain. »
            Mon frère était déjà là quand je suis arrivée.
            Tu crois vraiment qu'il a brûlé la lettre ?
            Ma sœur préfère le café sans sucre…
            C’est à cause de l’été, il fait trop chaud.
            Noël approche et la maison est vide.
            ÉTEINS LA LUMIÈRE !
            On n'a plus le temps, le bateau est parti.
            Le garçon a eu peur du tonnerre.
            Ne t'inquiète pas, je maîtrise la situation.
            À quelle heure ferme la bibliothèque ?
            """,
        ),
        Language(
            "zh-cn", listOf("GBK", "GB18030"), """
            你昨天晚上去哪儿了？
            我告诉过你不要打开那扇门。
            我们只有十分钟，也许更少。
            她说火车一到就给我们打电话。
            找到钥匙之前谁也不许走。
            我们认识的那天正在下雨。
            把包放下，慢慢转过身来。
            这是我喝过最好喝的汤。
            别担心，医生说他明天就能出院。
            你妹妹的婚礼定在什么时候？
            老板今天心情不好，小心一点。
            这座桥是我爷爷修的。
            如果下雪，飞机就不能起飞了。
            谢谢你一直陪着我。
            警察马上就到，快从后门出去！
            孩子们睡着了吗？
            我从来没有见过这么大的鱼。
            他的车停在图书馆旁边。
            """,
        ),
        Language(
            "zh-tw", listOf("Big5", "x-windows-950", "Big5-HKSCS", "GBK"), """
            你昨天晚上去哪裡了？
            我告訴過你不要打開那扇門。
            我們只有十分鐘，也許更少。
            她說火車一到就給我們打電話。
            找到鑰匙之前誰也不許走。
            我們認識的那天正在下雨。
            把包包放下，慢慢轉過身來。
            這是我喝過最好喝的湯。
            別擔心，醫生說他明天就能出院。
            妳妹妹的婚禮訂在什麼時候？
            老闆今天心情不好，小心一點。
            這座橋是我爺爺蓋的。
            如果下雪，飛機就不能起飛了。
            謝謝你一直陪著我。
            警察馬上就到，快從後門出去！
            孩子們睡著了嗎？
            我從來沒有見過這麼大的魚。
            他的車停在圖書館旁邊。
            """,
        ),
        Language(
            "ja", listOf("Shift_JIS", "windows-31j"), """
            昨日の夜はどこにいたの？
            あのドアを開けるなと言っただろう。
            あと十分しかない、急いで。
            電車が着いたら電話するって言ってた。
            鍵が見つかるまで誰も帰さない。
            出会った日は雨だったね。
            ゆっくりこっちを向け。
            こんなにおいしいスープは初めてだ。
            心配しないで、明日には退院できるって。
            ありがとう、ずっとそばにいてくれて。
            お兄ちゃん、テレビ消してよ！
            この橋は祖父が作ったんだ。
            """,
        ),
        Language(
            "ko", listOf("EUC-KR", "x-windows-949"), """
            어젯밤에 어디 있었어?
            그 문을 열지 말라고 했잖아.
            십 분밖에 안 남았어, 서둘러.
            기차가 도착하면 전화한다고 했어요.
            열쇠를 찾을 때까지 아무도 못 나가.
            우리가 만난 날 비가 왔었지.
            가방 내려놓고 천천히 돌아서.
            이렇게 맛있는 국은 처음이에요.
            걱정하지 마, 내일이면 퇴원한대.
            항상 곁에 있어 줘서 고마워.
            경찰이 곧 올 거야, 뒷문으로 나가!
            아이들은 자고 있어?
            """,
        ),
        Language(
            "ru", listOf("windows-1251", "KOI8-R"), """
            Где ты был всю ночь?
            Я же просил тебя не открывать эту дверь.
            У нас десять минут, может, меньше.
            Она сказала, что позвонит, когда придёт поезд.
            Никто не уйдёт, пока я не найду ключи.
            В тот день, когда мы встретились, шёл дождь.
            Положи сумку и медленно повернись.
            Это лучший суп, который я ел.
            Не волнуйся, завтра его выпишут.
            Спасибо, что ты всегда рядом.
            Полиция уже едет, уходи через чёрный ход!
            Дети спят?
            """,
        ),
        Language(
            "uk", listOf("windows-1251"), """
            Де ти був усю ніч?
            Я ж просила тебе не відчиняти ці двері.
            У нас десять хвилин, може, менше.
            Ніхто не піде, доки я не знайду ключі.
            Дякую, що ти завжди поруч.
            Її батько збудував цей міст.
            """,
        ),
        Language(
            "es", listOf("windows-1252"), """
            ¿Dónde has estado toda la noche?
            Te dije que no abrieras esa puerta.
            ¡Mañana será otro día, señor!
            Mi corazón no aguanta más.
            ¿Él también lo sabía?
            El niño soñó con un pingüino.
            """,
        ),
        Language(
            "de", listOf("windows-1252"), """
            Wo warst du die ganze Nacht?
            Ich habe dir gesagt, du sollst die Tür nicht öffnen.
            Das ist die größte Brücke, die ich je gesehen habe.
            „Später“, sagte er.
            Über uns wohnt niemand mehr.
            Heiße Suppe schmeckt mir am besten.
            """,
        ),
        Language(
            "pt", listOf("windows-1252"), """
            Onde você esteve a noite toda?
            Não abra essa porta, por favor.
            A situação está fora de controle.
            Minha irmã só volta amanhã de manhã.
            Eles não têm coração.
            É a última vez que peço.
            """,
        ),
        Language(
            "sv", listOf("windows-1252"), """
            Var har du varit hela natten?
            Jag sa åt dig att inte öppna dörren.
            Vi får åka båt över ån.
            Älskar du mig fortfarande?
            Gå härifrån, snälla.
            """,
        ),
        Language(
            "it", listOf("windows-1252"), """
            Dove sei stato tutta la notte?
            Perché non mi hai detto la verità?
            È così che finirà, lo sai già.
            Mia sorella non può venire più.
            Il caffè è pronto.
            """,
        ),
    )

    /** What is only read right when the language of the file is known */
    val hinted = listOf(
        Language(
            "pl", listOf("windows-1250"), """
            Gdzie byłeś całą noc?
            Mówiłam ci, żebyś nie otwierał tych drzwi.
            Mamy dziesięć minut, może mniej.
            Dziękuję, że jesteś przy mnie.
            Źle się czuję, wracajmy już.
            """,
        ),
        Language(
            "cs", listOf("windows-1250"), """
            Kde jsi byl celou noc?
            Říkal jsem ti, ať ty dveře neotvíráš.
            Máme deset minut, možná míň.
            Děkuju, že jsi pořád se mnou.
            Něco tady strašně smrdí.
            """,
        ),
        Language(
            "tr", listOf("windows-1254"), """
            Bütün gece neredeydin?
            Sana o kapıyı açma demiştim.
            On dakikamız var, belki daha az.
            Şimdi çocuklar uyuyor, yavaş konuş.
            İyi ki yanımdasın, teşekkür ederim.
            """,
        ),
        Language(
            "el", listOf("windows-1253"), """
            Πού ήσουν όλη τη νύχτα;
            Σου είπα να μην ανοίξεις την πόρτα.
            Έχουμε δέκα λεπτά, ίσως λιγότερα.
            Ευχαριστώ που είσαι εδώ.
            """,
        ),
        Language(
            "he", listOf("windows-1255"), """
            איפה היית כל הלילה?
            אמרתי לך לא לפתוח את הדלת.
            יש לנו עשר דקות, אולי פחות.
            תודה שאתה תמיד לידי.
            """,
        ),
        Language(
            "ar", listOf("windows-1256"), """
            أين كنت طوال الليل؟
            قلت لك ألا تفتح ذلك الباب.
            لدينا عشر دقائق، وربما أقل.
            شكرا لأنك معي دائما.
            """,
        ),
        Language(
            "ja", listOf("EUC-JP"), """
            昨日の夜はどこにいたの？
            あのドアを開けるなと言っただろう。
            あと十分しかない、急いで。
            こんなにおいしいスープは初めてだ。
            """,
        ),
    )

    fun srt(lines: List<String>, newLine: String = "\r\n"): String = lines.withIndex().joinToString(newLine + newLine, postfix = newLine) { (i, line) ->
        val time = "00:%02d:%02d".format(i * 4 / 60, i * 4 % 60)
        "${i + 1}$newLine$time,000 --> $time,900$newLine$line"
    }

    /** A bilingual file as fan groups make them, the original line under the Chinese one */
    fun ass(lines: List<Pair<String, String>>): String = """
        [Script Info]
        Title: test
        [V4+ Styles]
        Format: Name, Fontname, Fontsize, PrimaryColour, Alignment
        Style: Default,Arial,20,&H00FFFFFF,2
        [Events]
        Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text

    """.trimIndent() + lines.withIndex().joinToString("\n") { (i, line) ->
        "Dialogue: 0,0:%02d:%02d.00,0:%02d:%02d.90,Default,,0,0,0,,%s\\N{\\fs14}%s".format(i / 20, i % 20 * 3, i / 20, i % 20 * 3 + 1, line.first, line.second)
    }
}
