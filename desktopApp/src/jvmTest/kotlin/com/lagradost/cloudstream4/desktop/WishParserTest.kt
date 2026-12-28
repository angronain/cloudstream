package com.lagradost.cloudstream4.desktop

import com.lagradost.cloudstream4.desktop.data.Mood
import com.lagradost.cloudstream4.desktop.data.Topic
import com.lagradost.cloudstream4.desktop.data.Wish
import com.lagradost.cloudstream4.desktop.data.WishLength
import com.lagradost.cloudstream4.desktop.data.WishParser
import kotlin.test.Test
import kotlin.test.assertEquals

class WishParserTest {
    private fun check(vararg wishes: Pair<String, Wish>) {
        val wrong = wishes.mapNotNull { (text, wish) -> WishParser.parse(text, 2026).takeIf { it != wish }?.let { "$text\n  wanted $wish\n  got    $it" } }
        assertEquals(emptyList(), wrong, wrong.joinToString("\n"))
    }

    private val chinese = setOf("zh", "cn")

    @Test
    fun `english wishes`() = check(
        "a short funny film from the 90s" to Wish(movie = true, moods = setOf(Mood.Funny), length = WishLength.Short, years = 1990..1999),
        "Something scary, please" to Wish(moods = setOf(Mood.Scary)),
        "I'd like to watch a thriller tonight" to Wish(genres = setOf(53)),
        "I feel like a romantic comedy" to Wish(genres = setOf(35, 10749)),
        "a feel-good movie for the whole family" to Wish(movie = true, moods = setOf(Mood.FeelGood, Mood.Family)),
        "sad Korean TV series" to Wish(movie = false, moods = setOf(Mood.Sad), languages = setOf("ko")),
        "a Chinese thriller" to Wish(genres = setOf(53), languages = chinese),
        "epic historical war movies" to Wish(movie = true, moods = setOf(Mood.Epic), genres = setOf(36, 10752)),
        "a mind-bending sci-fi movie about time travel" to Wish(movie = true, moods = setOf(Mood.MindBending), genres = setOf(878), topics = setOf(Topic.TimeTravel)),
        "British crime series" to Wish(movie = false, genres = setOf(80), country = "GB"),
        "a zombie comedy" to Wish(genres = setOf(35), topics = setOf(Topic.Zombies)),
        "K-drama" to Wish(movie = false, languages = setOf("ko")),
        "an old western" to Wish(genres = setOf(37), years = Wish.before(1980)),
        "a recent horror movie" to Wish(movie = true, genres = setOf(27), years = 2023..2026),
        "Christmas movie" to Wish(movie = true, topics = setOf(Topic.Christmas)),
    )

    @Test
    fun `french wishes`() = check(
        "un thriller pas trop long" to Wish(genres = setOf(53), minutes = Wish.atMost(120)),
        "un film coréen" to Wish(movie = true, languages = setOf("ko")),
        "J'ai envie d'une comédie romantique" to Wish(genres = setOf(35, 10749)),
        "Je voudrais un film drôle et court pour ce soir" to Wish(movie = true, moods = setOf(Mood.Funny), length = WishLength.Short),
        "une série policière britannique" to Wish(movie = false, genres = setOf(80), country = "GB"),
        "quelque chose de léger" to Wish(moods = setOf(Mood.Relaxing)),
        "un vieux film de guerre" to Wish(movie = true, genres = setOf(10752), years = Wish.before(1980)),
        "un film d'animation pour les enfants" to Wish(movie = true, moods = setOf(Mood.Family), genres = setOf(16)),
        "film d'horreur des années 80" to Wish(movie = true, genres = setOf(27), years = 1980..1989),
        "un film qui fait pleurer" to Wish(movie = true, moods = setOf(Mood.Sad)),
        "une histoire vraie" to Wish(topics = setOf(Topic.TrueStory)),
        "film japonais triste" to Wish(movie = true, moods = setOf(Mood.Sad), languages = setOf("ja")),
    )

    @Test
    fun `chinese wishes`() = check(
        "国产喜剧" to Wish(genres = setOf(35), languages = chinese),
        "我想看一部搞笑的电影" to Wish(movie = true, moods = setOf(Mood.Funny)),
        "九十年代的香港动作片" to Wish(movie = true, genres = setOf(28), languages = setOf("cn"), years = 1990..1999),
        "90年代的爱情片" to Wish(movie = true, genres = setOf(10749), years = 1990..1999),
        "韩剧" to Wish(movie = false, languages = setOf("ko")),
        "短一点的科幻电影" to Wish(movie = true, genres = setOf(878), length = WishLength.Short),
        "烧脑悬疑片" to Wish(movie = true, moods = setOf(Mood.MindBending), genres = setOf(9648)),
        "适合全家看的动画片" to Wish(moods = setOf(Mood.Family), genres = setOf(16)),
        "今晚想看点轻松的" to Wish(moods = setOf(Mood.Relaxing)),
        "2010年以后的战争片" to Wish(movie = true, genres = setOf(10752), years = Wish.since(2010)),
        "美剧" to Wish(movie = false, country = "US"),
    )

    @Test
    fun `what is not wanted`() = check(
        "a thriller but not scary" to Wish(genres = setOf(53), withoutMoods = setOf(Mood.Scary)),
        "not scary, funny" to Wish(moods = setOf(Mood.Funny), withoutMoods = setOf(Mood.Scary)),
        "something tense without violence or horror" to Wish(moods = setOf(Mood.Tense), withoutGenres = setOf(27), withoutTopics = setOf(Topic.Violence)),
        "no horror and no war" to Wish(withoutGenres = setOf(27, 10752)),
        "not sad but romantic" to Wish(moods = setOf(Mood.Romantic), withoutMoods = setOf(Mood.Sad)),
        "a film that is not too long and funny" to Wish(movie = true, moods = setOf(Mood.Funny), minutes = Wish.atMost(120)),
        "pas d'horreur" to Wish(withoutGenres = setOf(27)),
        "un film sans violence ni horreur" to Wish(movie = true, withoutGenres = setOf(27), withoutTopics = setOf(Topic.Violence)),
        "une comédie, pas romantique" to Wish(genres = setOf(35), withoutMoods = setOf(Mood.Romantic)),
        "quelque chose qui ne fait pas peur" to Wish(withoutMoods = setOf(Mood.Scary)),
        "pas triste mais intelligent" to Wish(moods = setOf(Mood.MindBending), withoutMoods = setOf(Mood.Sad)),
        "un film pas américain" to Wish(movie = true, ignored = listOf("pas américain")),
        "a comedy without clowns or sharks" to Wish(genres = setOf(35), withoutTopics = setOf(Topic.Sharks), ignored = listOf("without clowns")),
        "un vieux western pas américain ni triste" to Wish(genres = setOf(37), years = Wish.before(1980), withoutMoods = setOf(Mood.Sad), ignored = listOf("pas américain")),
        "不要小丑的喜剧" to Wish(genres = setOf(35), ignored = listOf("不要小丑")),
        "un film pas français" to Wish(movie = true, withoutLanguages = setOf("fr")),
        "不要恐怖片" to Wish(withoutGenres = setOf(27)),
        "不恐怖的悬疑片" to Wish(movie = true, genres = setOf(9648), withoutMoods = setOf(Mood.Scary)),
        "没有暴力的动作片" to Wish(movie = true, genres = setOf(28), withoutTopics = setOf(Topic.Violence)),
        "不太长的喜剧" to Wish(genres = setOf(35), minutes = Wish.atMost(120)),
        "not a movie" to Wish(movie = false),
    )

    @Test
    fun `lengths in numbers`() = check(
        "less than 90 minutes" to Wish(minutes = 0..90),
        "a comedy under two hours" to Wish(genres = setOf(35), minutes = 0..120),
        "no longer than 1h30" to Wish(minutes = 0..90),
        "at least 3 hours" to Wish(minutes = Wish.atLeast(180)),
        "about 100 min" to Wish(minutes = 85..115),
        "an hour and a half or less" to Wish(minutes = 0..90),
        "moins de 2 heures" to Wish(minutes = 0..120),
        "un drame de moins d'1h45" to Wish(genres = setOf(18), minutes = 0..105),
        "une heure et demie maximum" to Wish(minutes = 0..90),
        "plus de deux heures" to Wish(minutes = Wish.atLeast(120)),
        "90分钟以内" to Wish(minutes = 0..90),
        "不超过两个小时的电影" to Wish(movie = true, minutes = 0..120),
        "一个半小时左右" to Wish(minutes = 75..105),
        "少于100分钟的喜剧" to Wish(genres = setOf(35), minutes = 0..100),
    )

    @Test
    fun `years and decades`() = check(
        "from the eighties" to Wish(years = 1980..1989),
        "2000s comedy" to Wish(genres = setOf(35), years = 2000..2009),
        "the 20s" to Wish(years = 2020..2029),
        "1970s" to Wish(years = 1970..1979),
        "from 1994" to Wish(years = 1994..1994),
        "before 1960" to Wish(years = Wish.before(1960)),
        "after 2015" to Wish(years = Wish.since(2016)),
        "since 2015" to Wish(years = Wish.since(2015)),
        "between 1990 and 2005" to Wish(years = 1990..2005),
        "not older than 2010" to Wish(years = Wish.since(2010)),
        "une comédie des années 2010" to Wish(genres = setOf(35), years = 2010..2019),
        "des années quatre-vingt-dix" to Wish(years = 1990..1999),
        "avant 1980" to Wish(years = Wish.before(1980)),
        "depuis 2020" to Wish(years = Wish.since(2020)),
        "entre 1990 et 2000" to Wish(years = 1990..2000),
        "八十年代" to Wish(years = 1980..1989),
        "2000年以前的电影" to Wish(movie = true, years = Wish.before(2000)),
        "从1990年到2000年" to Wish(years = 1990..2000),
    )

    @Test
    fun `titles to be like`() = check(
        "something like Inception" to Wish(like = "Inception"),
        "Similar to The Lord of the Rings" to Wish(like = "The Lord of the Rings"),
        "a comedy like Paddington 2" to Wish(genres = setOf(35), like = "Paddington 2"),
        "like Alien from the 80s" to Wish(like = "Alien", years = 1980..1989),
        "something like Heat but shorter" to Wish(like = "Heat", length = WishLength.Short),
        "like Se7en but not scary" to Wish(like = "Se7en", withoutMoods = setOf(Mood.Scary)),
        "something like a comedy" to Wish(genres = setOf(35)),
        "like \"No Country for Old Men\", recent" to Wish(like = "No Country for Old Men", years = 2023..2026),
        "un film comme Amélie" to Wish(movie = true, like = "Amélie"),
        "dans le style de La Haine mais plus drôle" to Wish(like = "La Haine", moods = setOf(Mood.Funny)),
        "un truc comme Intouchables des années 2010" to Wish(like = "Intouchables", years = 2010..2019),
        "像《盗梦空间》一样的科幻片" to Wish(movie = true, genres = setOf(878), like = "盗梦空间"),
        "类似霸王别姬的电影" to Wish(movie = true, like = "霸王别姬"),
        "和《活着》差不多的" to Wish(like = "活着"),
        "像泰坦尼克号那样的爱情片" to Wish(movie = true, genres = setOf(10749), like = "泰坦尼克号"),
    )

    @Test
    fun `words nobody knows are kept as they are`() = check(
        "a film about beekeeping" to Wish(movie = true, words = listOf("beekeeping")),
        "bounty hunters in space" to Wish(topics = setOf(Topic.Space), words = listOf("bounty hunters")),
        "un film sur l'apiculture" to Wish(movie = true, words = listOf("apiculture")),
        "关于围棋的电影" to Wish(movie = true, words = listOf("围棋")),
        "" to Wish(),
        "???" to Wish(),
    )

    @Test
    fun `typed words add to what was tapped`() {
        val tapped = Wish(movie = true, moods = setOf(Mood.Funny), length = WishLength.Short, years = 1990..1999)
        assertEquals(
            Wish(movie = true, moods = setOf(Mood.Romantic), withoutMoods = setOf(Mood.Funny), minutes = 0..100, years = 1990..1999),
            tapped + WishParser.parse("romantic, not funny, less than 100 minutes", 2026),
        )
        // Each part can be taken out again
        assertEquals(tapped.parts().map { it.title }, listOf("Movie", "Funny", "Short", "The 1990s"))
        assertEquals(Wish(movie = true, length = WishLength.Short, years = 1990..1999), tapped.parts()[1].without)
        assertEquals(Wish(), tapped.parts().indices.fold(tapped) { wish, _ -> wish.parts().first().without })
    }
}
