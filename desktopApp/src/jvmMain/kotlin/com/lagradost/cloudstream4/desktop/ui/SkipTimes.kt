package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.utils.videoskip.SkipType
import com.lagradost.cloudstream4.desktop.data.AppLog
import com.lagradost.cloudstream4.desktop.data.KnownTitles
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.data.Tmdb
import com.lagradost.cloudstream4.desktop.data.TmdbTitle
import com.lagradost.cloudstream4.desktop.data.isAnime
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.generated.resources.Res
import com.lagradost.cloudstream4.desktop.generated.resources.arrow_back
import kotlinx.coroutines.CancellationException
import java.util.concurrent.ConcurrentHashMap

/** A part of an episode that can be skipped, in milliseconds */
data class SkipStamp(val startMs: Long, val endMs: Long, val type: SkipType) {
    val label: String
        get() = when (type) {
            SkipType.Recap -> tr("Skip recap")
            SkipType.Preview -> tr("Skip preview")
            SkipType.Opening, SkipType.MixedOpening, SkipType.Intro -> tr("Skip intro")
            SkipType.Ending, SkipType.MixedEnding, SkipType.Credits -> tr("Skip credits")
        }

    val atStart: Boolean get() = type == SkipType.Recap || type == SkipType.Opening || type == SkipType.MixedOpening || type == SkipType.Intro

    /**
     * Whether nothing is missed by skipping it without asking. Mixed openings play over scenes, and the last scene
     * is often cut by the credits, so those are left to the user.
     */
    val automatic: Boolean get() = atStart && type != SkipType.MixedOpening
}

/** Skips each intro and recap once: going back into one plays it */
class AutoSkip {
    private val done = mutableListOf<SkipStamp>()

    /** What to skip at [timeMs], it is not returned again */
    fun next(stamps: List<SkipStamp>, timeMs: Long): SkipStamp? {
        val stamp = stamps.firstOrNull { it.automatic && it.contains(timeMs) } ?: return null
        // Another source of the same episode can have slightly different times
        if (done.any { it.startMs < stamp.endMs && stamp.startMs < it.endMs }) return null
        done += stamp
        return stamp
    }

    /** Skipped with the button, coming back to it is deliberate too */
    fun skippedByHand(stamp: SkipStamp) {
        done += stamp
    }
}

/** Whether the skip button shows at [timeMs], not for the last second */
fun SkipStamp.contains(timeMs: Long): Boolean = timeMs in startMs until endMs - 1_000

/**
 * Intro, recap and credits times. Anime are looked up on AniSkip, shows on TheIntroDB (theintrodb.org) and
 * IntroDB (introdb.app), which need no account.
 */
object SkipTimes {
    suspend fun find(media: MediaEntry, playable: Playable, lengthMs: Long): List<SkipStamp> {
        val episode = playable.episode ?: return emptyList()
        val ids = KnownTitles.of(media.url)
        if (playable.malId != null && ids?.animeIdsFit(playable.season) != false) {
            val stamps = usable(AniSkip.stamps(playable.malId, episode, lengthMs), lengthMs)
            if (stamps.isNotEmpty()) return stamps
        }
        val season = playable.season ?: return emptyList()
        return try {
            val title = when {
                ids?.tmdb != null -> TmdbTitle(ids.tmdb, movie = false, name = media.name, year = ids.year)
                // Anime sites count seasons and episodes their own way, a title alone could give another episode's times
                media.type.isAnime() -> null
                else -> search(media.name, ids?.year)
            }
            val imdbId = ids?.imdb ?: title?.let { Tmdb.imdbId(it.id, it.movie) }
            if (title == null && imdbId == null) return emptyList()
            val usualLengthMs = title?.let { runCatching { Tmdb.details(it).runtime }.getOrNull() }?.let { it * 60_000L }

            val id = if (title != null) "tmdb_id=${title.id}" else "imdb_id=$imdbId"
            val first = get("https://api.theintrodb.org/v4/media?$id&season=$season&episode=$episode")
                ?.let { usable(parseTheIntroDb(it, lengthMs), lengthMs, usualLengthMs) }.orEmpty()
            // One often has only the credits, the other then may have the intro
            val second = if (first.any { it.atStart } || imdbId == null) emptyList() else {
                get("https://api.introdb.app/segments?imdb_id=$imdbId&season=$season&episode=$episode")
                    ?.let { usable(parseIntroDb(it), lengthMs, usualLengthMs) }.orEmpty()
            }
            combine(first, second).also { AppLog.log("Player: ${it.size} parts to skip found for this episode") }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            logError(t)
            emptyList()
        }
    }

    /** The show on TMDB, null unless it is surely the same one: another show's times would skip real scenes */
    private suspend fun search(name: String, year: Int?): TmdbTitle? {
        val yearInName = YEAR.find(name)
        val plain = yearInName?.let { name.removeRange(it.range).trim() } ?: name
        val wanted = year ?: yearInName?.groupValues?.get(1)?.toIntOrNull()
        return Tmdb.find(plain, wanted, movie = false)?.takeIf { isSameShow(plain, wanted, it) }
    }

    /** With a year TMDB's own search is trusted, which knows translated names. Without one the name has to be the same. */
    fun isSameShow(name: String, year: Int?, found: TmdbTitle): Boolean {
        fun plain(text: String) = text.lowercase().filter { it.isLetterOrDigit() }
        if (year != null && found.year != null) return kotlin.math.abs(found.year - year) <= 1
        return plain(name).isNotEmpty() && plain(name) == plain(found.name)
    }

    private val YEAR = Regex("""\s*\((\d{4})\)\s*$""")

    /** Answers by url, asked again when the user switches to another source of the same episode */
    private val answers = ConcurrentHashMap<String, String>()

    private suspend fun get(url: String): String? {
        answers[url]?.let { return it }
        val response = app.get(url)
        // Episodes TheIntroDB does not know end in an error too
        return if (response.isSuccessful) response.text.also { answers[url] = it } else null
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Part(@JsonProperty("start_ms") val startMs: Long? = null, @JsonProperty("end_ms") val endMs: Long? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class TheIntroDb(
        val intro: List<Part>? = null,
        val recap: List<Part>? = null,
        val credits: List<Part>? = null,
        val preview: List<Part>? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class IntroDb(val intro: Part? = null, val recap: Part? = null, val outro: Part? = null)

    fun parseTheIntroDb(text: String, lengthMs: Long): List<SkipStamp> {
        val root = mapper.readValue<TheIntroDb>(text)
        // No start is the start of the video, no end its end, which only makes sense for what comes last
        fun List<Part>?.stamps(type: SkipType, last: Boolean) = orEmpty().mapNotNull { part ->
            SkipStamp(part.startMs ?: if (last) return@mapNotNull null else 0, part.endMs ?: if (last) lengthMs else return@mapNotNull null, type)
        }
        return root.intro.stamps(SkipType.Intro, false) + root.recap.stamps(SkipType.Recap, false) +
            root.credits.stamps(SkipType.Credits, true) + root.preview.stamps(SkipType.Preview, true)
    }

    fun parseIntroDb(text: String): List<SkipStamp> {
        val root = mapper.readValue<IntroDb>(text)
        return listOf(root.intro to SkipType.Intro, root.recap to SkipType.Recap, root.outro to SkipType.Credits).mapNotNull { (part, type) ->
            SkipStamp(part?.startMs ?: return@mapNotNull null, part.endMs ?: return@mapNotNull null, type)
        }
    }

    /**
     * The [stamps] that make sense for a video of [lengthMs], in order and without overlaps. None at all when the video
     * is much shorter than the episode they were made for: it is a clip or another cut, and every time in it is off.
     */
    fun usable(stamps: List<SkipStamp>, lengthMs: Long, usualLengthMs: Long? = null): List<SkipStamp> {
        if (lengthMs <= 0 || usualLengthMs != null && lengthMs < usualLengthMs * 0.7) return emptyList()
        if (stamps.any { it.startMs >= lengthMs || it.endMs > lengthMs + LENGTH_TOLERANCE_MS }) return emptyList()
        val kept = mutableListOf<SkipStamp>()
        stamps.map { it.copy(endMs = minOf(it.endMs, lengthMs)) }.filter { stamp ->
            val length = stamp.endMs - stamp.startMs
            val longest = when (stamp.type) {
                SkipType.Recap -> 6
                SkipType.Ending, SkipType.MixedEnding, SkipType.Credits -> 12
                else -> 4
            } * 60_000L
            stamp.startMs >= 0 && length in SHORTEST_MS..longest && if (stamp.atStart) stamp.endMs <= lengthMs / 2 else stamp.startMs >= lengthMs / 2
        }.sortedBy { it.startMs }.forEach { stamp -> if (kept.none { it.endMs > stamp.startMs }) kept += stamp }
        return kept
    }

    /** [first], with what only [second] has */
    fun combine(first: List<SkipStamp>, second: List<SkipStamp>): List<SkipStamp> =
        (first + second.filter { other -> first.none { it.startMs < other.endMs && other.startMs < it.endMs || it.atStart == other.atStart } })
            .sortedBy { it.startMs }

    /** Releases of the same episode differ by a few seconds */
    private const val LENGTH_TOLERANCE_MS = 15_000L
    private const val SHORTEST_MS = 5_000L
}

/** Says what was just skipped automatically, with the way back */
@Composable
fun SkippedNotice(stamp: SkipStamp, modifier: Modifier = Modifier, onBack: () -> Unit) {
    Row(
        modifier.clip(RoundedCornerShape(50)).background(Color(0xE6101014)).padding(start = 20.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(if (stamp.type == SkipType.Recap) tr("Recap skipped") else tr("Intro skipped"), color = Color.White, style = MaterialTheme.typography.labelLarge)
        GhostPill(tr("Go back"), Res.drawable.arrow_back, onBack)
    }
}
