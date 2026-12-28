package com.lagradost.cloudstream4.desktop.data

/**
 * A genre to choose, with its ids on TMDB. Movies and shows are numbered apart there, and shows have fewer and wider
 * ones, so one choice can be several ids. No id is in two of them.
 */
enum class Genre(private val english: String, val ids: Set<Int>) {
    Action("Action and adventure", setOf(28, 12, 10759)),
    Animation("Animation", setOf(16)),
    Comedy("Comedy", setOf(35)),
    Crime("Crime", setOf(80)),
    Documentary("Documentary", setOf(99)),
    Drama("Drama", setOf(18)),
    Family("Family and kids", setOf(10751, 10762)),
    Fantasy("Science fiction and fantasy", setOf(878, 14, 10765)),
    History("Historical", setOf(36)),
    Horror("Horror", setOf(27)),
    Music("Music", setOf(10402)),
    Mystery("Mystery", setOf(9648)),
    Reality("Reality TV", setOf(10764)),
    Romance("Romance", setOf(10749)),
    Soap("Soap opera", setOf(10766)),
    Talk("News and talk shows", setOf(10763, 10767)),
    Thriller("Thriller", setOf(53)),
    War("War and politics", setOf(10752, 10768)),
    Western("Western", setOf(37));

    val title: String get() = tr(english)

    fun isIn(chosen: Set<Int>) = ids.any { it in chosen }

    companion object {
        /** What a new profile for children starts with */
        fun kids() = Triple(7, (Family.ids + Animation.ids), listOf(Horror, Crime, Thriller, War, Talk, Reality, Soap).flatMapTo(HashSet()) { it.ids }.toSet())
    }
}
