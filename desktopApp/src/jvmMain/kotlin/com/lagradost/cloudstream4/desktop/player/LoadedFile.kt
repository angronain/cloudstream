package com.lagradost.cloudstream4.desktop.player

import okhttp3.Request
import okhttp3.Response

/** What the player does, as far as it matters for loading ahead */
internal class PlayerPace(
    /** The user wants more than usual to be loaded in a pause */
    val isOn: Boolean,
) {
    @Volatile
    var isPaused = false

    /** 0 until the player knows it */
    @Volatile
    var lengthMs = 0L

    fun goesFurther(speed: Double, need: Double) = AheadRules.goesFurther(isOn, isPaused, speed, need)
}

/** A video file the player reads: how its host described it, and what of it is loaded */
internal class LoadedFile(
    /** The link itself. [answer] may come from somewhere else after a redirect */
    private val asked: Request,
    answer: Response,
    val size: Long,
    val parts: LoadedParts.Reel,
    val pace: PlayerPace,
) {
    private val tag = tagOf(answer)
    val contentType: String? = answer.header("Content-Type")
    val disposition: String? = answer.header("Content-Disposition")

    /** For the rest of the file, without the range */
    @Volatile
    var request: Request = answer.request
        private set

    val blockCount: Int = ((size + FileAhead.BLOCK - 1) / FileAhead.BLOCK).toInt()

    /** Where the player reads */
    @Volatile
    var readAt = 0L

    /** Bytes per second the host gave last */
    @Volatile
    var speed = 0.0

    /** Bytes per second it takes to watch it, 0 if the length is not known */
    val need: Double get() = pace.lengthMs.let { if (it > 0) size * 1000.0 / it else 0.0 }

    fun has(from: Long): Boolean = from in 0 until size && parts.has((from / FileAhead.BLOCK).toInt(), (from % FileAhead.BLOCK).toInt())

    /** If [other] is a part of the same file, as far as the host says */
    fun isSame(other: Response, size: Long): Boolean = size == this.size && tagOf(other).let { tag == null || it == null || it == tag }

    /** [request] was turned down: true if the link itself is worth asking, addresses it leads to often expire long before it does */
    fun renew(refused: Request): Boolean {
        val isRedirected = refused.url != asked.url
        if (isRedirected) request = asked
        return isRedirected
    }

    fun found(answer: Response) {
        request = answer.request
    }

    private fun tagOf(response: Response) = response.header("ETag")?.takeUnless { it.startsWith("W/") }
}
