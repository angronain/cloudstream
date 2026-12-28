package com.lagradost.cloudstream4.desktop.subtitles.words

/**
 * The forms a word may come from, "went" from "go" and "chevaux" from "cheval", for looking them up in a dictionary. The rules
 * give more than one and wrong ones too, whoever asks keeps those the dictionary has. All are keys, see [WordText.key].
 */
object BaseForms {
    /**
     * @param sure forms that are known one by one. They come before the word itself: "est" is hardly ever the east
     * @param likely by rule, after the word itself
     */
    class Found(val sure: List<String>, val likely: List<String>)

    fun of(word: String, language: WordLanguage): Found = when (language) {
        WordLanguage.Chinese -> Found(emptyList(), emptyList())
        WordLanguage.English -> english(WordText.key(word))
        WordLanguage.French -> french(WordText.key(word))
    }

    private fun found(word: String, sure: List<String>, likely: List<String>): Found {
        val first = sure.distinct() - word
        return Found(first, likely.filter { it.length > 1 }.distinct() - first.toSet() - word)
    }

    // English

    /** The base form, then its other ones. Those that look like another common word say so by coming here, not by a rule */
    private const val ENGLISH = "be am is are was were been being|have has had having|do does did done|go goes went gone|say said|get got gotten|make made|know knew known|" +
        "think thought|take took taken|see saw seen|come came|give gave given|find found|tell told|become became|leave left|feel felt|bring brought|" +
        "begin began begun|keep kept|hold held|write wrote written|stand stood|hear heard|mean meant|meet met|run ran|pay paid|sit sat|speak spoke spoken|" +
        "lie lay lain lying|lead led|grow grew grown|lose lost|fall fell fallen|send sent|build built|understand understood|draw drew drawn|break broke broken|" +
        "spend spent|rise rose risen|drive drove driven|buy bought|wear wore worn|choose chose chosen|seek sought|throw threw thrown|catch caught|deal dealt|" +
        "win won|forget forgot forgotten|sell sold|fight fought|teach taught|eat ate eaten|sing sang sung|strike struck stricken|hang hung|shake shook shaken|" +
        "ride rode ridden|feed fed|shoot shot|drink drank drunk|hide hid hidden|bend bent|fly flew flown|sleep slept|steal stole stolen|swear swore sworn|" +
        "lend lent|dig dug|swim swam swum|sink sank sunk|bite bit bitten|blow blew blown|tear tore torn|wake woke woken|freeze froze frozen|ring rang rung|" +
        "bind bound|bleed bled|breed bred|burn burnt|cling clung|creep crept|dream dreamt|dwell dwelt|flee fled|fling flung|forbid forbade forbidden|" +
        "forgive forgave forgiven|grind ground|kneel knelt|lean leant|leap leapt|learn learnt|light lit|overcome overcame|shine shone|show shown|shrink shrank shrunk|" +
        "slay slew slain|slide slid|sling slung|smell smelt|speed sped|spell spelt|spill spilt|spin spun|spit spat|spoil spoilt|spring sprang sprung|stick stuck|" +
        "sting stung|stink stank stunk|stride strode|string strung|strive strove striven|sweep swept|swell swollen|swing swung|tread trod trodden|weave wove woven|" +
        "weep wept|wind wound|wring wrung|withdraw withdrew withdrawn|undo undid undone|mistake mistook mistaken|arise arose arisen|awake awoke awoken|bear bore borne|" +
        "beat beaten|foresee foresaw foreseen|undergo underwent undergone|die dying|tie tying|sew sewn|sow sown|mow mown|shave shaven|prove proven|bid bade bidden|" +
        "good better best|bad worse worst|far further furthest farther farthest|little less least|much more most|" +
        "man men|woman women|child children|foot feet|tooth teeth|goose geese|mouse mice|louse lice|ox oxen|person people|" +
        "wife wives|life lives|knife knives|wolf wolves|leaf leaves|half halves|self selves|thief thieves|shelf shelves|loaf loaves|calf calves|elf elves|" +
        "crisis crises|basis bases|analysis analyses|phenomenon phenomena|criterion criteria|datum data|bacterium bacteria|cactus cacti|fungus fungi|" +
        "i me|he him|she her|we us|they them|can can't|cannot can't|will won't|shall shan't"

    private fun table(text: String): Map<String, List<String>> {
        val bases = HashMap<String, MutableList<String>>()
        text.split('|').forEach { line ->
            val forms = line.split(' ')
            forms.drop(1).forEach { bases.getOrPut(it) { ArrayList() }.add(forms.first()) }
        }
        return bases
    }

    private val englishTable by lazy { table(ENGLISH) }
    private val contractions = listOf("n't", "'ll", "'re", "'ve", "'s", "'d", "'m", "s'")

    private fun english(word: String): Found {
        val sure = ArrayList<String>(englishTable[word].orEmpty())
        val likely = ArrayList<String>()
        contractions.firstOrNull { word.endsWith(it) && word.length > it.length }?.let { ending ->
            // "boys'" keeps its s for the rules below
            val stem = word.dropLast(if (ending == "s'") 1 else ending.length)
            val before = english(stem)
            sure += before.sure
            // "don't" is do, whatever else the dictionary makes of it
            sure += stem
            likely += before.likely
            return found(word, sure, likely)
        }
        // "nothin'"
        if (word.endsWith("in'")) likely += word.dropLast(1) + "g"
        fun undoubled(stem: String) = stem.length > 2 && stem.last() == stem[stem.length - 2] && stem.last() !in "aeiou"
        fun verb(stem: String) {
            if (stem.length < 2 || stem.none { it in "aeiouy" }) return
            if (undoubled(stem)) likely += stem.dropLast(1)
            // "making" and "hoped" before "mak" and "hop", nearly all of them are not in a dictionary anyway
            likely += stem
            likely += stem + "e"
        }
        when {
            word.endsWith("ies") || word.endsWith("ied") || word.endsWith("ier") -> { likely += word.dropLast(3) + "y"; likely += word.dropLast(1) }
            word.endsWith("iest") -> likely += word.dropLast(4) + "y"
            word.endsWith("ing") -> verb(word.dropLast(3))
            word.endsWith("ed") -> verb(word.dropLast(2))
            word.endsWith("est") -> verb(word.dropLast(3))
            word.endsWith("er") -> verb(word.dropLast(2))
            word.endsWith("ses") || word.endsWith("xes") || word.endsWith("zes") || word.endsWith("ches") || word.endsWith("shes") || word.endsWith("oes") ->
                { likely += word.dropLast(2); likely += word.dropLast(1) }
            word.endsWith("s") && !word.endsWith("ss") && !word.endsWith("us") && !word.endsWith("is") && word.length > 3 -> likely += word.dropLast(1)
            word.endsWith("ily") -> likely += word.dropLast(3) + "y"
            word.endsWith("ly") -> { likely += word.dropLast(2); likely += word.dropLast(1) + "e" }
        }
        return found(word, sure, likely)
    }

    // French

    /** The most common verbs follow no rule, all the forms people say in films are here. Then the words that change as a whole */
    private const val FRENCH = "être suis es est sommes êtes sont étais était étions étiez étaient serai seras sera serons serez seront serais serait serions seriez seraient sois soit soyons soyez soient été étant fut furent fus fût|" +
        "avoir ai as a avons avez ont avais avait avions aviez avaient aurai auras aura aurons aurez auront aurais aurait aurions auriez auraient aie aies ait ayons ayez aient eu eue eus eues ayant eut eurent|" +
        "aller vais vas va vont irai iras ira irons irez iront irais irait irions iriez iraient aille ailles aillent|" +
        "faire fais fait faites font faisons faisais faisait faisions faisiez faisaient ferai feras fera ferons ferez feront ferais ferait ferions feriez feraient fasse fasses fassions fassiez fassent faite faits fit firent faisant|" +
        "pouvoir peux peut peuvent pouvons pouvez pouvais pouvait pouvions pouviez pouvaient pourrai pourras pourra pourrons pourrez pourront pourrais pourrait pourrions pourriez pourraient puisse puisses puissions puissiez puissent pu put puis|" +
        "vouloir veux veut veulent voulons voulez voulais voulait voulions vouliez voulaient voudrai voudras voudra voudrons voudrez voudront voudrais voudrait voudrions voudriez voudraient veuille veuilles veuillez veuillent voulu voulue|" +
        "devoir dois doit doivent devons devez devais devait devions deviez devaient devrai devras devra devrons devrez devront devrais devrait devrions devriez devraient doive doives dû due dus|" +
        "savoir sais sait savent savons savez savais savait savions saviez savaient saurai sauras saura saurons saurez sauront saurais saurait saurions sauriez sauraient sache saches sachent sachez sachant su sue|" +
        "venir viens vient viennent venons venez venais venait venions veniez venaient viendrai viendras viendra viendrons viendrez viendront viendrais viendrait viendraient vienne viennes venu venue venus venues vint|" +
        "tenir tiens tient tiennent tenons tenez tenais tenait tenaient tiendrai tiendra tiendrais tiendrait tienne tenu tenue|" +
        "prendre prends prend prennent prenons prenez prenais prenait prenaient prenne prennes pris prise prises prit|" +
        "mettre mets met mettent mettons mettez mettais mettait mettaient mette mettes mis mise mises mit|" +
        "voir vois voit voient voyons voyez voyais voyait voyaient verrai verras verra verrons verrez verront verrais verrait verraient voie vu vue vus vues vit|" +
        "dire dis dit disent disons dites disais disait disaient dise dises dite dits|" +
        "croire crois croit croient croyons croyez croyais croyait croyaient croie cru crue|boire bois boit boivent buvons buvez buvais buvait boive bu bue|" +
        "devenir deviens devient deviennent devenons devenez devenait deviendra devienne devenu devenue|revenir reviens revient reviennent revenez revenons reviendrai reviendra revienne revenu revenue|" +
        "partir pars part partent parti partie partis|sortir sors sort sortent sorti sortie|dormir dors dort dorment|servir sers sert servent|sentir sens sent sentent|mentir mens ment mentent|" +
        "mourir meurs meurt meurent mourra meure mort morte morts mortes|courir cours court courent couru courra|" +
        "ouvrir ouvre ouvres ouvrent ouvrez ouvert ouverte|offrir offre offres offrent offert offerte|souffrir souffre souffres souffrent souffert|découvrir découvre découvert découverte|couvrir couvre couvert couverte|" +
        "vivre vis vit vivent vécu|suivre suis suit suivent suivi suivie|écrire écris écrit écrivent écrivez écrite|lire lis lit lisent lisez lu lue|rire ris rit rient ri|" +
        "connaître connais connaît connaissent connaissez connu connue|naître naît né née nés nées|plaire plais plaît plaisent plu|taire tais tait taisez tu|" +
        "conduire conduis conduit conduite|recevoir reçois reçoit reçoivent reçu reçue|falloir faut fallait faudra faudrait faille fallu|valoir vaut valent valait vaudrait vaille valu|pleuvoir pleut pleuvait pleuvra plu|" +
        "asseoir assieds assied asseyez assis assise assois assoit|envoyer envoie envoies enverrai enverra|appeler appelle appelles appellent appellerai appellera|jeter jette jettes jettent|" +
        "œil yeux|ciel cieux|monsieur messieurs|madame mesdames|mademoiselle mesdemoiselles|travail travaux|vitrail vitraux|corail coraux|bail baux|" +
        "beau bel belle belles beaux|nouveau nouvel nouvelle nouvelles nouveaux|vieux vieil vieille vieilles|fou fol folle folles|blanc blanche blanches|doux douce douces|" +
        "faux fausse fausses|long longue longues|sec sèche sèches|frais fraîche fraîches|public publique publiques|roux rousse|gentil gentille gentilles|" +
        "le l la les|de d des du|que qu|je j|me m|te t|se s|ce c cet cette ces|ne n|mon ma mes|ton ta tes|son sa ses|tout tous toute toutes|leur leurs|jusque jusqu|lorsque lorsqu|puisque puisqu|quoique quoiqu|quelque quelqu"

    private val frenchTable by lazy { table(FRENCH) }

    /** The endings of regular verbs, longest first, so the stem is what is left */
    private val verbEndings = listOf(
        "eraient", "assions", "issaient", "eriez", "erions", "issions", "issiez", "issant", "issais", "issait", "issons", "issez", "issent", "aient", "erais", "erait", "erons", "erez", "eront", "irais", "irait", "irons", "irez",
        "iront", "iraient", "èrent", "irent", "ions", "iez", "ais", "ait", "ant", "ons", "ez", "ent", "erai", "eras", "era", "irai", "iras", "ira", "isse", "isses", "ées", "ée", "és", "é", "es", "e", "as", "a", "ai", "is", "it", "ie", "ies", "i", "s", "us", "ue", "u", "t",
    ).sortedByDescending { it.length }

    private fun french(word: String): Found {
        val bare = word.removeSuffix("'")
        val sure = ArrayList<String>(frenchTable[bare].orEmpty())
        if (word.endsWith("'")) return found(word, sure.ifEmpty { listOf(bare + "e") }, emptyList())
        val likely = ArrayList<String>()
        // Several nouns and adjectives first, a plural is more likely than a verb nobody uses
        if (word.length > 3) when {
            word.endsWith("eaux") -> likely += word.dropLast(1)
            word.endsWith("aux") -> { likely += word.dropLast(3) + "al"; likely += word.dropLast(1) }
            word.endsWith("eux") -> likely += word.dropLast(1)
            word.endsWith("oux") -> likely += word.dropLast(1)
        }
        val single = if (word.endsWith("s") && word.length > 3) word.dropLast(1) else word
        if (single != word) likely += single
        if (single.length > 3 && single.endsWith("e")) {
            val stem = single.dropLast(1)
            when {
                stem.endsWith("euse") -> Unit
                stem.endsWith("eus") -> { likely += stem.dropLast(1) + "x"; likely += stem.dropLast(1) + "r" }
                stem.endsWith("iv") -> likely += stem.dropLast(1) + "f"
                stem.endsWith("èr") -> likely += stem.dropLast(2) + "er"
                stem.endsWith("tric") -> likely += stem.dropLast(4) + "teur"
                stem.length > 3 && stem.last() == stem[stem.length - 2] && stem.last() in "lnts" -> likely += stem.dropLast(1)
            }
            likely += stem
        }
        if (word.endsWith("ment") && word.length > 6) {
            val stem = word.dropLast(4)
            likely += stem
            likely += stem.removeSuffix("e")
            if (stem.endsWith("am") || stem.endsWith("em")) likely += stem.dropLast(1) + "nt"
        }
        for (ending in verbEndings) {
            if (!word.endsWith(ending) || word.length - ending.length < 2) continue
            val stem = word.dropLast(ending.length)
            likely += verbs(stem)
        }
        return found(word, sure, likely)
    }

    /** The verbs a stem can be of: "mange" and "mang" are manger, "commenç" is commencer, "achèt" is acheter, "nettoi" is nettoyer */
    private fun verbs(stem: String): List<String> {
        val stems = LinkedHashSet<String>()
        stems += stem
        when {
            stem.endsWith("ge") -> stems += stem.dropLast(1)
            stem.endsWith("ç") -> stems += stem.dropLast(1) + "c"
            stem.endsWith("i") -> stems += stem.dropLast(1) + "y"
        }
        val grave = stem.lastIndexOf('è')
        if (grave >= 0 && grave >= stem.length - 3) {
            stems += stem.replaceRange(grave, grave + 1, "e")
            stems += stem.replaceRange(grave, grave + 1, "é")
        }
        if (stem.length > 3 && stem.last() == stem[stem.length - 2] && stem.last() in "lt") stems += stem.dropLast(1)
        return stems.flatMap { listOf(it + "er", it + "ir", it + "re") }
    }
}
