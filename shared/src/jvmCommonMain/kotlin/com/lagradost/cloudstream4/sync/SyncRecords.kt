package com.lagradost.cloudstream4.sync

import kotlinx.serialization.Serializable
import java.security.MessageDigest
import kotlin.math.absoluteValue

/** The lists of both apps, by the names the desktop app gives them */
@Serializable
enum class SyncList { Watching, PlanToWatch, Completed, OnHold, Dropped }

/** What the user thinks of a title, stars are not a part of it and stay on the desktop */
@Serializable
enum class SyncThumb { Down, Up, Love }

/** A title as both apps know it: the same extension gives it the same url on both */
@Serializable
data class SyncTitle(
    val url: String,
    val api: String,
    val name: String,
    /** Name of the TvType */
    val type: String? = null,
    val poster: String? = null,
    val year: Int? = null,
)

/**
 * The last watched episode of a title. [hash] is of what the extension calls the episode (its data), which is the same
 * on both. [data] itself is only sent to the desktop app, which needs it to play the episode.
 */
@Serializable
data class SyncPlace(
    val movie: Boolean,
    val hash: String,
    val data: String? = null,
    val season: Int? = null,
    val episode: Int? = null,
    val name: String? = null,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
) {
    val watched: Boolean get() = SyncRecord.isWatched(positionMs, durationMs)
}

/** How far an episode or movie was watched. The title and numbers are only there when they are known for sure. */
@Serializable
data class SyncPosition(
    val positionMs: Long,
    val durationMs: Long,
    val watched: Boolean = false,
    val data: String? = null,
    val url: String? = null,
    val season: Int? = null,
    val episode: Int? = null,
)

/**
 * One thing that syncs, and when it last changed. Without a value it was removed. Whichever side changed it last wins,
 * so records can be sent twice, in any order or not at all without harm.
 */
@Serializable
data class SyncRecord(
    val key: String,
    val time: Long,
    val title: SyncTitle? = null,
    val list: SyncList? = null,
    val place: SyncPlace? = null,
    val position: SyncPosition? = null,
    val thumb: SyncThumb? = null,
) {
    val removed: Boolean get() = list == null && place == null && position == null && thumb == null

    /** What the two sides compare. Names and posters are left out, they are not worth a change. */
    val valueHash: String
        get() = when {
            list != null -> "b|$list"
            place != null -> "h|${place.movie}|${place.hash}|${place.positionMs}|${place.durationMs}"
            position != null -> if (position.watched) "p|watched" else "p|${position.positionMs}|${position.durationMs}"
            thumb != null -> "t|$thumb"
            else -> "removed"
        }.let { hash(it, 8) }

    /** Only what a real library can hold. Everything received is checked with this before it is used. */
    fun isValid(): Boolean {
        if (time < 0 || listOfNotNull(list, place, position, thumb).size > 1) return false
        if (key.length !in 3..MAX_URL + 2) return false
        val url = key.substring(2)
        return when (key.take(2)) {
            BOOKMARK, HISTORY, THUMB -> {
                if (!isClean(url)) return false
                if (removed) return title == null
                val value: Any? = when (key.take(2)) {
                    BOOKMARK -> list
                    HISTORY -> place
                    else -> thumb
                }
                if (value == null) return false
                title != null && title.url == url && title.isValid() && place?.isValid() != false
            }
            POSITION -> isHash(url) && title == null && position != null && position.isValid(url)
            else -> false
        }
    }

    private fun SyncTitle.isValid() = api.length in 1..200 && name.length in 1..MAX_NAME && (type?.length ?: 0) <= 40 &&
        (poster == null || (poster.length <= MAX_URL && isClean(poster))) && (year == null || year in 0..9999)

    private fun SyncPlace.isValid() = isHash(hash) && isData(data, hash) && isNumber(season) && isNumber(episode) &&
        (name?.length ?: 0) <= MAX_NAME && isTime(positionMs, durationMs)

    private fun SyncPosition.isValid(hash: String) = isData(data, hash) && isNumber(season) && isNumber(episode) &&
        (url == null || (url.length <= MAX_URL && isClean(url))) && isTime(positionMs, durationMs)

    private fun isData(data: String?, hash: String) =
        data == null || (data.length <= MAX_DATA && isClean(data) && dataHash(data) == hash)

    private fun isNumber(number: Int?) = number == null || number.absoluteValue <= 10_000_000
    private fun isTime(position: Long, duration: Long) = position in 0..MAX_LENGTH_MS && duration in 0..MAX_LENGTH_MS

    companion object {
        const val BOOKMARK = "b:"
        const val HISTORY = "h:"
        const val POSITION = "p:"
        const val THUMB = "t:"
        const val MAX_URL = 4_000
        const val MAX_NAME = 500
        const val MAX_DATA = 16_000
        private const val MAX_LENGTH_MS = 100L * 60 * 60 * 1000

        fun hash(text: String, bytes: Int): String =
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).take(bytes).joinToString("") { "%02x".format(it) }

        /** An episode's name on the wire */
        fun dataHash(data: String): String = hash(data, 16)

        private val hashFormat = Regex("[0-9a-f]{32}")
        fun isHash(text: String) = hashFormat.matches(text)

        fun isWatched(positionMs: Long, durationMs: Long) = durationMs > 0 && positionMs * 100 >= durationMs * 95

        /**
         * Some extensions, mostly for private servers, put passwords, tokens or request headers into the urls and episode
         * data they make. Those never leave the device: a title with one is left out, an episode is only named by its hash.
         */
        fun isClean(text: String): Boolean = !secrets.containsMatchIn(text)

        private val secrets = listOf(
            // https://user:password@host
            """://[^/?#\s]*@""",
            // password=..., "accessToken": "..." and the like, but not "token": null
            """(password|passwd|authorization|cookies?|username|token|jwt|signature|secret|api[_-]?key|session[_-]?id|(?<![a-z])(auth|sig|pass|pwd|headers))""" +
                """[\\"']*\s*[=:]\s*(?!null|\\*"\\*"|''|\{\s*\}|\[\s*\]|&|$)""",
            """bearer\s""",
            // The addresses of Xtream servers: /movie/user/password/123.mkv
            """/(live|movie|series)/[^/]+/[^/]+/[^/]+\.(m3u8|ts|mkv|mp4|avi)""",
        ).joinToString("|").toRegex(RegexOption.IGNORE_CASE)
    }
}

/** What one side has, without sending all of it */
@Serializable
data class SyncEntry(
    /** Hash of the record's key */
    val key: String,
    val time: Long,
    val value: String,
    val removed: Boolean = false,
)

fun SyncRecord.entry() = SyncEntry(SyncRecord.hash(key, 16), time, valueHash, removed)

/**
 * Who changed something last. It only looks at the records themselves, not at how or when they arrived: a library that
 * comes late, twice or after a newer one gives the same result.
 */
object SyncMerge {
    enum class Winner { Mine, Theirs, Same }

    /**
     * Whose version of something counts. A removal from before [since], when the two were paired, is none of the other
     * side's business: pairing can only add. Later ones carry over like any change.
     */
    fun winner(mine: SyncEntry?, theirs: SyncEntry?, since: Long): Winner {
        val my = mine?.takeIf { it.counts(since) }
        val their = theirs?.takeIf { it.counts(since) }
        return when {
            my == null && their == null -> Winner.Same
            my == null -> Winner.Theirs
            their == null -> Winner.Mine
            my.value == their.value -> Winner.Same
            my.time != their.time -> if (my.time > their.time) Winner.Mine else Winner.Theirs
            // The same moment: any rule will do, as long as both sides have the same one
            else -> if (my.value > their.value) Winner.Mine else Winner.Theirs
        }
    }

    private fun SyncEntry.counts(since: Long) = !removed || time > since
}
