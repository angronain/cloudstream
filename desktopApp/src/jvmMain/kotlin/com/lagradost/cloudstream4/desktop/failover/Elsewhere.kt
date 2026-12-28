package com.lagradost.cloudstream4.desktop.failover

/**
 * If a video that ended at [timeMs] was cut off by its host. Not close to the end, lengths are not always exact, and not
 * where another link ended as well, at [lastCutMs]: then the video really is that short.
 */
fun endedEarly(timeMs: Long, lengthMs: Long, lastCutMs: Long? = null): Boolean =
    lengthMs - timeMs > maxOf(2 * 60_000L, lengthMs / 10) && (lastCutMs == null || kotlin.math.abs(lastCutMs - timeMs) > 30_000)

/** What the player shows of the search in other extensions */
data class Elsewhere(
    /** Nothing plays, the other extensions are searched for the title */
    val isLooking: Boolean = false,
    /** The ones that are asked right now */
    val asking: List<String> = emptyList(),
    /** Pages that may have the title, for the person to pick from */
    val candidates: List<OtherMatch> = emptyList(),
    /** The person asked for the list, and it is still being made */
    val isListing: Boolean = false,
    /** The extension they picked had no link that plays */
    val nothingIn: String? = null,
)
