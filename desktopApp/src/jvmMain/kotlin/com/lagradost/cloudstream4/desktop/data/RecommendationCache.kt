package com.lagradost.cloudstream4.desktop.data

import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream3.mvvm.logError
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** What Home shows for the profile [profileId]. Home compares it with the active one, so a list is never shown to someone else */
data class RecommendationFeed(
    val profileId: String,
    val items: List<Recommendation> = emptyList(),
    val rows: List<RecommendationRow> = emptyList(),
) {
    val isEmpty: Boolean get() = items.isEmpty() && rows.isEmpty()

    /** Without some titles, and without the rows that leaves empty */
    fun filter(fits: (Recommendation) -> Boolean) = copy(
        items = items.filter(fits), rows = rows.map { it.copy(items = it.items.filter(fits)) }.filter { it.items.isNotEmpty() },
    )
}

/** The saved list of one profile, in a file of its own. Older files only have [items], without genres */
data class RecommendationCache(
    val version: Int = 0,
    /** Hashes of the library and of the preferences it was made from */
    val library: Int = 0,
    val preferences: Int = 0,
    val language: String = "",
    /** The day it was made, as days since 1970 */
    val day: Long = 0,
    /** How often another list was asked for */
    val turn: Int = 0,
    val items: List<Recommendation> = emptyList(),
    val rows: List<RecommendationRow> = emptyList(),
    val memory: CatalogMemory = CatalogMemory(),
    /** Requests the last list took, to keep an eye on them */
    val calls: Int = 0,
) {
    fun isDue(library: Int, preferences: Int, language: String, day: Long): Boolean =
        version != VERSION || library != this.library || preferences != this.preferences || language != this.language || day != this.day

    /** Whether [result] is good enough to replace this. A list that comes back nearly empty is a problem at TMDB, unless less was asked for */
    fun isReplacedBy(result: RecommendationResult, preferences: Int): Boolean =
        result.failed * 3 <= result.calls && (preferences != this.preferences || result.items.size * 4 >= items.size)

    /** What of it can be shown to [profile] now: its preferences or library can have changed since */
    fun feed(profile: Profile, library: TasteLibrary): RecommendationFeed {
        val strict = profile.maxAge != null || profile.hiddenGenres.isNotEmpty()
        if (version != VERSION && strict) return RecommendationFeed(profile.id)
        val known = KnownLibrary(library)
        return RecommendationFeed(profile.id, items, rows).filter {
            RecommendationRules.ageFits(profile.maxAge, it.age) && RecommendationRules.genresFit(profile.hiddenGenres, it.genres) && !known.has(it.title)
        }
    }

    fun write(file: File) {
        runCatching {
            val temp = File(file.path + ".tmp")
            mapper.writeValue(temp, this)
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }.onFailure { logError(it) }
    }

    companion object {
        const val VERSION = 2

        /** The main profile keeps the file from before there were profiles */
        fun file(folder: File, profileId: String): File = File(
            folder, if (profileId == Profile.MAIN) "recommendations.json" else "recommendations-${profileId.replace(Regex("[^A-Za-z0-9_-]"), "_")}.json",
        )

        fun read(file: File): RecommendationCache =
            if (!file.exists()) RecommendationCache()
            else runCatching { mapper.readValue<RecommendationCache>(file) }.onFailure { logError(it) }.getOrDefault(RecommendationCache())

        fun preferences(profile: Profile): Int =
            listOf(profile.likedGenres.sorted(), profile.hiddenGenres.sorted(), profile.likedLanguages.sorted(), profile.maxAge).hashCode()
    }
}
