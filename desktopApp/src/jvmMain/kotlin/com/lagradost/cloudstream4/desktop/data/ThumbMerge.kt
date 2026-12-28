package com.lagradost.cloudstream4.desktop.data

/**
 * Thumbs sync on their own time, "thumb:url" in the changes: a [Rating] holds stars as well, so whichever side rated
 * last would otherwise take the other's thumb or stars with it.
 */
object ThumbMerge {
    fun key(url: String) = "thumb:$url"

    /** When the thumb of [rating] was given or taken back, 0 for never. Likes from before this was kept are as old as their rating. */
    fun time(rating: Rating?, changes: Map<String, Long>, url: String): Long =
        changes[key(url)] ?: rating?.takeIf { it.opinion != null }?.updatedAt ?: 0

    /** [winner] is the newer of [mine] and [theirs], this gives it the newer thumb. Null when nothing is left of it. */
    fun merged(winner: Rating?, mine: Rating?, theirs: Rating?, myTime: Long, theirTime: Long): Rating? {
        if (myTime == theirTime) return winner
        val newer = if (myTime > theirTime) mine else theirs
        if (winner?.opinion == newer?.opinion) return winner
        // The stars were removed and the thumb was not
        val base = winner ?: newer?.copy(stars = null)
        return base?.with(newer?.opinion)?.takeIf { it.stars != null || it.opinion != null }
    }
}
