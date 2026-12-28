package com.lagradost.cloudstream4.desktop.data

import com.fasterxml.jackson.annotation.JsonIgnore
import java.util.Locale

/** Titles of all of [genres] with any of [keywords], ids of TMDB. The lower [weight], the less sure it is what was meant */
data class Recipe(
    val genres: Set<Int> = emptySet(), val keywords: Set<Int> = emptySet(), val weight: Double = 1.0,
    /** All of the keywords and not any of them */
    val together: Boolean = false,
)

/**
 * What a movie or show can feel like, with where TMDB has titles like that. Genres alone say little about a mood, so most also use the
 * keywords people there give to titles, which were looked up on TMDB and not guessed. Shows have no genre for horror, thrillers and
 * romance, they only have the keywords.
 */
enum class Mood(
    private val english: String,
    val movies: List<Recipe>,
    val shows: List<Recipe>,
    /** Genres that do not go with it, unless they are asked for as well */
    val never: Set<Int> = emptySet(),
    /** What it is not to be found with when someone says "not scary" */
    val against: Recipe? = null,
    /** The genre it stands for, a profile that hides that one does not get it */
    val genre: Int? = null,
    /** Offered in a profile for children */
    val forChildren: Boolean = false,
) {
    // hilarious, amused, witty, parody, comedy
    Funny(
        "Funny",
        listOf(Recipe(setOf(35), setOf(320420, 325765, 319397, 9755, 322268)), Recipe(setOf(35), weight = 0.9)),
        listOf(Recipe(setOf(35), setOf(320420, 325765, 319397, 9755, 322268)), Recipe(setOf(35), weight = 0.9)),
        never = setOf(10752), against = Recipe(setOf(35)), genre = 35, forChildren = true,
    ),

    // joyful, cheerful, comforting, heartwarming, uplifting, inspirational, lighthearted, feel good
    FeelGood(
        "Feel good",
        listOf(Recipe(keywords = setOf(325832, 325782, 325784, 319357, 334465, 281585, 288816, 383896)), Recipe(setOf(35, 10751), weight = 0.6)),
        listOf(Recipe(keywords = setOf(325832, 325782, 325784, 319357, 334465, 281585, 288816, 383896)), Recipe(setOf(35, 10751), weight = 0.6)),
        never = setOf(27, 53, 80, 10752, 9648), forChildren = true,
    ),

    // suspenseful, tense, suspense, intense, anxious
    Tense(
        "Tense",
        listOf(Recipe(setOf(53), setOf(314730, 316832, 288394, 321464, 251667)), Recipe(setOf(53), weight = 0.8)),
        listOf(Recipe(keywords = setOf(314730, 316832, 288394, 321464, 316362), weight = 0.85), Recipe(setOf(80, 9648), weight = 0.6)),
        never = setOf(35, 10751, 16), against = Recipe(setOf(53)), genre = 53,
    ),

    // horror, frightening, horrified, creepy, ominous, slasher, haunted house
    Scary(
        "Scary",
        listOf(Recipe(setOf(27))),
        listOf(Recipe(keywords = setOf(315058, 319857, 325825, 210458, 325839, 12339, 3358), weight = 0.8)),
        never = setOf(35, 10751, 10762), against = Recipe(setOf(27), setOf(315058, 319857, 325825, 210458, 12339, 3358)), genre = 27,
    ),

    // tragic, tragedy, grief, melancholy, tearjerker, sad, heartbreaking, terminal illness
    Sad(
        "Sad",
        listOf(Recipe(setOf(18), setOf(325854, 10614, 9872, 4232, 156924, 276222, 370245, 6564)), Recipe(setOf(18, 10749), weight = 0.4)),
        listOf(Recipe(setOf(18), setOf(325854, 10614, 9872, 4232, 156924, 276222, 370245, 6564)), Recipe(setOf(18), weight = 0.3)),
        never = setOf(35, 27), against = Recipe(keywords = setOf(325854, 10614, 9872, 4232, 156924, 276222, 370245, 6564)),
    ),

    // mind-bending, plot twist, twist ending, time loop, surreal, surrealism, parallel universe, parallel world, multiverse, nonlinear timeline, existentialism, bewildered.
    // Not the parallel ones for shows, those are mostly anime about someone who wakes up in a game
    MindBending(
        "Mind bending",
        listOf(
            Recipe(keywords = setOf(362567, 275311, 326438, 10854, 3307, 9887, 243230, 33465, 336874, 157171, 181324, 325777)),
            Recipe(setOf(878, 9648), weight = 0.8),
        ),
        listOf(
            Recipe(keywords = setOf(362567, 275311, 326438, 10854, 3307, 9887, 336874, 157171, 181324, 325777)),
            Recipe(setOf(10765, 9648), weight = 0.8),
        ),
        never = setOf(10751), against = Recipe(keywords = setOf(362567, 3307, 9887, 325777)),
    ),

    // romance, romantic, falling in love, romcom, love
    Romantic(
        "Romantic",
        listOf(Recipe(setOf(10749), setOf(324429, 13072, 9799, 9840)), Recipe(setOf(10749), weight = 0.9)),
        listOf(Recipe(keywords = setOf(9840, 324429, 13072, 9799))),
        never = setOf(27), against = Recipe(setOf(10749), setOf(9840, 324429, 9799)), genre = 10749,
    ),

    // comforting, gentle, calm, relaxing, slice of life, lighthearted, whimsical
    Relaxing(
        "Relaxing",
        listOf(Recipe(keywords = setOf(325784, 325820, 209673, 305015, 9914, 288816, 324713)), Recipe(setOf(35, 10751), weight = 0.4)),
        listOf(Recipe(keywords = setOf(325784, 325820, 209673, 305015, 9914, 288816)), Recipe(setOf(35, 10751), weight = 0.4)),
        never = setOf(27, 53, 80, 10752, 9648, 28, 10759), forChildren = true,
    ),

    // epic, epic battle, awestruck, sword fight, fantasy world
    Epic(
        "Epic",
        listOf(
            Recipe(setOf(12), setOf(377433, 188270, 325775, 9725, 170362)), Recipe(setOf(12, 14), weight = 0.7), Recipe(setOf(12, 18), weight = 0.6),
            Recipe(setOf(36, 10752), weight = 0.6),
        ),
        listOf(Recipe(setOf(10759, 10765), weight = 0.8), Recipe(setOf(10759), setOf(377433, 188270, 325775, 9725, 170362, 192772)), Recipe(setOf(10759, 18), weight = 0.6)),
        never = setOf(35), forChildren = true,
    ),

    Family(
        "For the family",
        listOf(Recipe(setOf(10751))), listOf(Recipe(setOf(10751)), Recipe(setOf(10762), weight = 0.6)),
        never = setOf(27, 80, 53), against = Recipe(setOf(10751, 10762)), genre = 10751, forChildren = true,
    );

    val title: String get() = tr(english)

    fun recipes(movie: Boolean) = if (movie) movies else shows

    companion object {
        /** The ones that make sense for a profile */
        fun of(profile: Profile): List<Mood> = entries.filter { (it.forChildren || profile.maxAge == null || profile.maxAge >= 13) && !it.isHidden(profile) }
    }

    fun isHidden(profile: Profile): Boolean = genre != null && genre in RecommendationRules.related(profile.hiddenGenres)
}

/** What a movie or show can be about, by the keywords of TMDB */
enum class Topic(private val english: String, vararg val keywords: Int) {
    Heist("Heists", 10051, 642),
    TimeTravel("Time travel", 4379, 5455, 10854),
    Zombies("Zombies", 12377),
    Vampires("Vampires", 3133),
    Witches("Witches", 616),
    Monsters("Monsters", 1299),
    Ghosts("Ghosts", 162846, 3358),
    Space("Space", 9882, 3801, 1612),
    Aliens("Aliens", 9951),
    Robots("Robots and AI", 14544, 310),
    Dinosaurs("Dinosaurs", 12616),
    Dragons("Dragons", 12554),
    Magic("Magic", 2343),
    FairyTale("Fairy tales", 3205),
    Superheroes("Superheroes", 9715),
    Christmas("Christmas", 207317),
    Halloween("Halloween", 3335),
    TrueStory("True stories", 9672),
    Biography("Biographies", 5565),
    RoadTrip("Road trips", 7312),
    SerialKiller("Serial killers", 10714),
    Detective("Detectives", 703, 5340, 12570, 207046),
    Police("Police", 6149, 268067),
    Mafia("The mafia", 10391),
    Hitman("Hitmen", 2708, 782),
    Courtroom("Courtrooms", 33519, 10909),
    Prison("Prison", 378),
    Spies("Spies", 470),
    Revenge("Revenge", 9748),
    MartialArts("Martial arts", 779, 780, 184656),
    Samurai("Samurai", 1462),
    Ninjas("Ninjas", 10278),
    Pirates("Pirates", 12988),
    Knights("Knights", 10466),
    TreasureHunt("Treasure hunts", 6956, 1454),
    Survival("Survival", 10349),
    Disaster("Disasters", 10617),
    PostApocalypse("After the apocalypse", 4458, 12332),
    Dystopia("Dystopias", 4565),
    Cyberpunk("Cyberpunk", 12190),
    WorldWar2("The Second World War", 1956),
    Sharks("Sharks", 15097),
    Dogs("Dogs", 15162),
    Cats("Cats", 977),
    Horses("Horses", 2673),
    Cooking("Cooking", 1918, 10637, 18293),
    School("School", 6270),
    ComingOfAge("Growing up", 10683),
    Friendship("Friendship", 6054),
    Wedding("Weddings", 13027),
    Hospital("Hospitals", 11612, 13005),
    Politics("Politics", 6078),
    Sport("Sport", 6075, 13042, 209476, 6496),
    Cars("Racing cars", 830, 10039),
    DarkComedy("Dark comedy", 10123, 4553),
    Violence("Violence", 312898, 10292, 284439, 12339);

    val title: String get() = tr(english)
}

enum class WishLength { Short, Normal, Long }

/** What someone feels like watching. Everything in it is something they said or tapped, each can be taken out again as one of [parts] */
data class Wish(
    /** Null for either */
    val movie: Boolean? = null,
    /** In the order they were asked for, the first ones matter the most */
    val moods: Set<Mood> = emptySet(),
    val withoutMoods: Set<Mood> = emptySet(),
    /** Ids of the genres of movies on TMDB */
    val genres: Set<Int> = emptySet(),
    val withoutGenres: Set<Int> = emptySet(),
    val topics: Set<Topic> = emptySet(),
    val withoutTopics: Set<Topic> = emptySet(),
    val length: WishLength? = null,
    /** Minutes that were said, instead of a [length] */
    val minutes: IntRange? = null,
    val years: IntRange? = null,
    /** ISO 639-1, any of them */
    val languages: Set<String> = emptySet(),
    val withoutLanguages: Set<String> = emptySet(),
    /** ISO 3166-1, for the countries that share a language */
    val country: String? = null,
    /** The name of a title it should be like */
    val like: String? = null,
    /** What was not understood. It is tried as a keyword of TMDB */
    val words: List<String> = emptyList(),
    /** What was not wanted, where TMDB has no way to leave it out. Only to say so */
    val ignored: List<String> = emptyList(),
) {
    @get:JsonIgnore
    val isEmpty: Boolean get() = this == Wish(ignored = ignored)

    /** Only what is wanted, what is not is a [HardNo] */
    fun wanted() = copy(withoutMoods = emptySet(), withoutGenres = emptySet(), withoutTopics = emptySet(), withoutLanguages = emptySet())

    /** With what [other] adds, which also replaces what there can only be one of */
    operator fun plus(other: Wish) = Wish(
        other.movie ?: movie, moods - other.withoutMoods + other.moods, withoutMoods - other.moods + other.withoutMoods,
        genres - other.withoutGenres + other.genres, withoutGenres - other.genres + other.withoutGenres,
        topics - other.withoutTopics + other.topics, withoutTopics - other.topics + other.withoutTopics,
        if (other.minutes != null) null else other.length ?: length, if (other.length != null) null else other.minutes ?: minutes,
        other.years ?: years, other.languages.ifEmpty { if (other.country != null) emptySet() else languages }, withoutLanguages + other.withoutLanguages,
        other.country ?: country.takeIf { other.languages.isEmpty() }, other.like ?: like, (words + other.words).distinct(), (ignored + other.ignored).distinct(),
    )

    /** One thing that was understood, to show, and what is left [without] it */
    data class Part(val title: String, val without: Wish)

    fun parts(): List<Part> = buildList {
        movie?.let { add(Part(if (it) tr("Movie") else tr("TV show"), copy(movie = null))) }
        moods.forEach { add(Part(it.title, copy(moods = moods - it))) }
        genres.forEach { add(Part(genreName(it), copy(genres = genres - it))) }
        topics.forEach { add(Part(it.title, copy(topics = topics - it))) }
        like?.let { add(Part(tr("Like {0}", it), copy(like = null))) }
        words.forEach { add(Part("“$it”", copy(words = words - it))) }
        length?.let { add(Part(lengthName(it), copy(length = null))) }
        minutes?.let { add(Part(minutesName(it), copy(minutes = null))) }
        years?.let { add(Part(yearsName(it), copy(years = null))) }
        if (languages.isNotEmpty()) add(Part(languages.joinToString(", ") { languageName(it) }, copy(languages = emptySet())))
        country?.let { add(Part(Locale.of("", it).getDisplayCountry(Locale.of(I18n.current)), copy(country = null))) }
        withoutMoods.forEach { add(Part(tr("Not: {0}", it.title), copy(withoutMoods = withoutMoods - it))) }
        withoutGenres.forEach { add(Part(tr("Not: {0}", genreName(it)), copy(withoutGenres = withoutGenres - it))) }
        withoutTopics.forEach { add(Part(tr("Not: {0}", it.title), copy(withoutTopics = withoutTopics - it))) }
        if (withoutLanguages.isNotEmpty()) add(Part(tr("Not: {0}", withoutLanguages.joinToString(", ") { languageName(it) }), copy(withoutLanguages = emptySet())))
    }

    companion object {
        private const val ANY = 0
        private const val EVER = 9999

        fun atMost(minutes: Int) = ANY..minutes
        fun atLeast(minutes: Int) = minutes..EVER
        fun before(year: Int) = ANY until year
        fun since(year: Int) = year..EVER

        fun genreName(id: Int): String = when (id) {
            28 -> tr("Action")
            12 -> tr("Adventure")
            14 -> tr("Fantasy")
            878 -> tr("Science fiction")
            10752 -> tr("War")
            10402 -> tr("Musical")
            else -> Genre.entries.firstOrNull { id in it.ids }?.title ?: id.toString()
        }

        fun lengthName(length: WishLength): String = when (length) {
            WishLength.Short -> tr("Short")
            WishLength.Normal -> tr("Normal length")
            WishLength.Long -> tr("Long")
        }

        private fun minutesName(range: IntRange): String = when {
            range.first == ANY -> tr("At most {0} min", range.last)
            range.last == EVER -> tr("At least {0} min", range.first)
            else -> tr("{0} to {1} min", range.first, range.last)
        }

        fun yearsName(range: IntRange): String = when {
            range.first == ANY -> tr("Before {0}", (range.last + 1).toString())
            range.last == EVER -> tr("Since {0}", range.first.toString())
            range.first == range.last -> range.first.toString()
            range.first % 10 == 0 && range.last == range.first + 9 -> tr("The {0}s", range.first.toString())
            else -> "${range.first} - ${range.last}"
        }
    }
}

/** Chinese, chinois or 中文 for zh. TMDB has a code of its own for Cantonese */
internal fun languageName(code: String): String =
    Locale.of(if (code == "cn") "yue" else code).getDisplayLanguage(Locale.of(I18n.current)).ifEmpty { code }
