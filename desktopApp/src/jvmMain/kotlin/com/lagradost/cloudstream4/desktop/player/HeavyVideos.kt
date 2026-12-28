package com.lagradost.cloudstream4.desktop.player

import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream4.desktop.data.AppDirs
import com.lagradost.cloudstream4.desktop.data.JsonFileStore
import com.lagradost.cloudstream4.desktop.player.picture.PowerSource
import java.io.File

/** What was found out about this computer. A file of its own: it is not true for another one, so it is not in backups. */
internal val computerStore by lazy { JsonFileStore(File(AppDirs.dataDir, "computer.json")) }

/** An AV1 video that this computer could not decode in time */
internal data class HeavyVideo(val pixels: Long, val tenBit: Boolean, val perSecond: Double, val foundAt: Long)

/** The AV1 videos that were too much for this computer, so the same is not tried again with each title */
internal class HeavyVideos(private val store: JsonFileStore, private val now: () -> Long = System::currentTimeMillis) {
    private val lock = Any()

    private var known: List<HeavyVideo>? = null

    private fun all(): List<HeavyVideo> = (known ?: store.get(KEY, emptyList<HeavyVideo>()).also { known = it }).filter { now() - it.foundAt in 0..REMEMBERED_MS }

    fun add(width: Int, height: Int, tenBit: Boolean, perSecond: Double) = synchronized(lock) {
        val video = HeavyVideo(width.toLong() * height, tenBit, perSecond.coerceAtLeast(USUAL_RATE), now())
        // Anything the new one says too is not needed anymore
        val all = all().filterNot { it.pixels >= video.pixels && (it.tenBit || !video.tenBit) && it.perSecond >= video.perSecond } + video
        known = all
        store.set(KEY, all)
    }

    fun isTooMuch(pixels: Long, tenBit: Boolean, perSecond: Double): Boolean = synchronized(lock) { all() }.any {
        pixels >= it.pixels * 0.98 && (tenBit || !it.tenBit) && perSecond >= it.perSecond * 0.95
    }

    /** From what the name says. AV1 that does not say its bits is mostly in 10, and nearly all films have 24 pictures a second. */
    fun isTooMuch(link: ExtractorLink): Boolean {
        if (ChipFormats.onChip(link.name, link.url) != false) return false
        val height = link.quality.takeIf { it > 0 && it != Qualities.Unknown.value } ?: return false
        val rate = rate.find(link.name)?.groupValues?.drop(1)?.firstOrNull { it.isNotEmpty() }?.toDouble() ?: USUAL_RATE
        return isTooMuch(height.toLong() * height * 16 / 9, tenBit = !eightBit.containsMatchIn(link.name), rate)
    }

    companion object {
        val shared by lazy { HeavyVideos(computerStore) }

        private const val KEY = "heavyAv1"
        const val USUAL_RATE = 24.0
        /** VLC gets faster decoders, and something may have been wrong that day */
        private const val REMEMBERED_MS = 90 * 24 * 3600_000L
        private val eightBit = Regex("(?<![0-9])8[ .-]?bits?(?![a-z0-9])", RegexOption.IGNORE_CASE)
        private val rate = Regex("(?<![0-9])(?:([1-9][0-9]{1,2})[ .-]?fps|[0-9]{3,4}p([1-9][0-9]{1,2}))(?![a-z0-9])", RegexOption.IGNORE_CASE)
    }
}

/**
 * If an AV1 link is tried before others of its resolution. It has the better picture for its size, but where the chip does
 * not decode it, VLC needs the processor. That is fine with the charger: when a computer cannot keep up, the player
 * notices and goes on with another link, see [LateWatch]. On battery it is not even when it plays well: 4K takes one and
 * a half to two processor cores in place of a third of one, which a full charge lasts hours less with. So there, AV1 is
 * for when nothing else has the resolution.
 */
internal object Av1First {
    @Volatile
    private var isOnBattery = false

    /** Not for the UI thread. Once for each video, a film is not changed in the middle for a cable that was pulled. */
    fun lookAtPower() {
        isOnBattery = PowerSource.isBattery()
    }

    val isWanted: Boolean get() = !isOnBattery
}
