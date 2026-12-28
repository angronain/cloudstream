package com.lagradost.cloudstream4.sync

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement

/**
 * What the desktop app suggests to one profile, finished: phones and TVs only show it. Working it out takes a hundred
 * requests to TMDB and the whole library, once a day, which the computer does anyway.
 */
@Serializable
data class SuggestedRows(
    /** When they were made. What is watched since is not in the time, both sides leave it out when they show or send them. */
    val time: Long = 0,
    /** The computer that made them, by the same name as [SyncProfile.computer] */
    val computer: String = "",
    val rows: List<SuggestedRow> = emptyList(),
) {
    /** Other rows have another one, so the same ones are not sent again. Not of the time, they can be the same on another day. */
    val mark: String get() = SyncCrypto.hex(SyncCrypto.sha256(encode(copy(time = 0)))).take(16)

    /**
     * Whether they replace [held]. Every computer that has the profile makes its own, and the newest are shown. One that has
     * none, as they are turned off there, only says so for its own.
     */
    fun replaces(held: SuggestedRows?) = when {
        held == null -> true
        // The time is not exact when they once came at home and once through the storage
        computer == held.computer -> time > held.time - SAME_MS
        else -> rows.isNotEmpty() && (time > held.time || held.rows.isEmpty())
    }

    /** Only what is right in every way, a wrong poster could be any address on the internet */
    fun checked() = SuggestedRows(time.coerceAtLeast(0), computer.take(SyncProfile.MAX_ID), rows.take(MAX_ROWS).mapNotNull { row ->
        row.copy(name = row.name.short(), language = row.language?.take(8), titles = row.titles.take(MAX_TITLES).filter { it.name.isNotBlank() }.map { title ->
            title.copy(name = title.name.short(), because = title.because.short(), poster = title.poster?.takeIf(posterPath::matches))
        }).takeIf { it.titles.isNotEmpty() }
    })

    fun text() = encode(this).toString(Charsets.UTF_8)
    internal fun element(): JsonElement = syncJson.encodeToJsonElement(this)

    companion object {
        private const val MAX_ROWS = 12
        private const val MAX_TITLES = 40
        private const val MAX_NAME = 200
        private const val SAME_MS = 60_000L
        private val posterPath = Regex("""/[A-Za-z0-9_-]{1,80}\.(?:jpg|png|svg|webp)""")

        private fun String.short() = filterNot { it.isISOControl() }.trim().take(MAX_NAME)

        fun read(text: String): SuggestedRows? = runCatching { decode<SuggestedRows>(text.toByteArray()).checked() }.getOrNull()
        internal fun read(element: JsonElement): SuggestedRows? = runCatching { syncJson.decodeFromJsonElement<SuggestedRows>(element).checked() }.getOrNull()
    }
}

/** A row of titles with something in common. Its heading is made on the device, in the language of that. */
@Serializable
data class SuggestedRow(
    /** One of [ALL], [WATCHED], [FINISHED], [GENRE] and [SHORT]. A newer app can have others, which are shown like [ALL]. */
    val kind: String,
    /** The title it is like */
    val name: String = "",
    /** By the numbers of TMDB */
    val genre: Int? = null,
    /** Of its titles, null for any */
    val language: String? = null,
    val titles: List<SuggestedTitle> = emptyList(),
) {
    companion object {
        const val ALL = "all"
        const val WATCHED = "watched"
        const val FINISHED = "finished"
        const val GENRE = "genre"
        const val SHORT = "short"
    }
}

@Serializable
data class SuggestedTitle(
    /** Of TMDB, which numbers movies and shows apart */
    val id: Int,
    val movie: Boolean,
    val name: String,
    val year: Int? = null,
    /** Where TMDB has it, without the address of its server */
    val poster: String? = null,
    /** The title that led to it the most */
    val because: String = "",
) {
    /** By the same name as in the desktop app */
    val key: String get() = (if (movie) "movie:" else "tv:") + id
    val posterUrl: String? get() = poster?.let { "https://image.tmdb.org/t/p/w342$it" }
}

/** What the desktop app sends after a sync, null if the device has the same already */
@Serializable
internal data class Suggested(val version: Int = SyncProtocol.VERSION, val rows: SuggestedRows? = null)
