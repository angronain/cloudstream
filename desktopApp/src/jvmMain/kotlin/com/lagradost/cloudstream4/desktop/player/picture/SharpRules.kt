package com.lagradost.cloudstream4.desktop.player.picture

/** The decisions of [SharpPicture] */
internal object SharpRules {
    /** Only a picture with fewer pixels than its place on the screen has anything to gain */
    fun enlarges(width: Int, height: Int, shownWidth: Float, shownHeight: Float): Boolean =
        width > 0 && height > 0 && shownWidth >= width * MIN_ENLARGED && shownHeight >= height * MIN_ENLARGED

    /** Two lines are missing in a picture of the video chip, that alone is no enlarging */
    private const val MIN_ENLARGED = 1.02f
}

/** Work that was too much for the graphics chip, remembered for all videos so not each one stutters before it is noticed */
internal class TooMuch {
    private var pixelsPerSecond = Double.MAX_VALUE
    private var untilMs = 0L

    fun isKnown(work: Double, nowMs: Long): Boolean = nowMs < untilMs && work >= pixelsPerSecond * 0.9

    fun remember(work: Double, nowMs: Long) {
        pixelsPerSecond = if (nowMs < untilMs) minOf(work, pixelsPerSecond) else work
        untilMs = nowMs + REMEMBERED_MS
    }

    private companion object {
        /** Not forever, something else may have kept the computer busy */
        const val REMEMBERED_MS = 30 * 60_000L
    }
}

/**
 * Tells if the graphics chip keeps up. It cannot be asked, but when it does not, fewer pictures of the video are drawn. So a
 * video starts without sharpening to see how many there are, and when there are fewer with it, a second without it tells
 * whether the sharpening is to blame and not a slow connection.
 */
internal class PictureWatch(private val tooMuch: TooMuch) {
    private enum class Step { Learning, Sharp, Checking }

    private var step = Step.Learning
    /** Pictures per second the video has, as far as known */
    private var usual = 0.0
    private var slow = 0.0
    private var noCheckUntilMs = 0L

    private var pixels = 0L
    private var lastMs: Long? = null
    private var startMs = 0L
    private var count = 0

    /** If a picture of this many [shownPixels] should be sharpened. Called for each new picture as it is drawn. */
    fun next(nowMs: Long, shownPixels: Long): Boolean {
        val last = lastMs
        lastMs = nowMs
        if (last == null || nowMs - last !in 0..MAX_GAP_MS || shownPixels != pixels) {
            // Paused, moved to another place or resized
            pixels = shownPixels
            begin(nowMs)
        } else {
            count++
            val measured = nowMs - startMs
            // What comes right after a change still belongs to what was before
            if (count == 0) startMs = nowMs
            else if (count > 0 && measured >= (if (step == Step.Sharp) SHARP_MS else PLAIN_MS)) finish(nowMs, count * 1000.0 / measured)
        }
        return step == Step.Sharp && !tooMuch.isKnown(pixels * usual, nowMs)
    }

    private fun begin(nowMs: Long) {
        startMs = nowMs
        count = -SETTLE_PICTURES
    }

    private fun finish(nowMs: Long, rate: Double) {
        when (step) {
            Step.Learning -> {
                usual = rate
                step = Step.Sharp
            }
            Step.Sharp -> when {
                tooMuch.isKnown(pixels * usual, nowMs) -> usual = rate
                rate < usual * 0.95 && nowMs >= noCheckUntilMs -> {
                    slow = rate
                    step = Step.Checking
                }
                else -> usual = maxOf(usual, rate)
            }
            Step.Checking -> {
                if (rate > slow * 1.04) tooMuch.remember(pixels * rate, nowMs) else noCheckUntilMs = nowMs + QUIET_MS
                usual = rate
                step = Step.Sharp
            }
        }
        begin(nowMs)
    }

    private companion object {
        const val MAX_GAP_MS = 400L
        const val SETTLE_PICTURES = 6
        const val PLAIN_MS = 1_000L
        const val SHARP_MS = 2_000L
        /** After the video itself turned out to be slow */
        const val QUIET_MS = 30_000L
    }
}
