package com.lagradost.cloudstream4.desktop.data

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Hosts that turn downloads away. An extension often lists a dozen subtitle files from one host that answers 403 to
 * each of them, trying them all only delays the files that work.
 */
class HostRefusals(private val limit: Int = 2) {
    private val counts = HashMap<String, Int>()

    /** Local files and odd urls have no host and are never given up on */
    private fun host(url: String): String? = url.toHttpUrlOrNull()?.host

    /** Counts the answer [code] to [url] if it is a refusal, a missing file (404) says nothing about the others */
    fun record(url: String, code: Int) {
        if (code !in REFUSALS) return
        val host = host(url) ?: return
        counts[host] = (counts[host] ?: 0) + 1
    }

    fun isGivenUp(url: String): Boolean = (counts[host(url)] ?: 0) >= limit

    /**
     * Up to [max] of [items], leaving out the ones whose host was given up on by the time their turn comes.
     * Lazy, so refusals recorded while going through it count.
     */
    fun <T> worthTrying(items: List<T>, max: Int, url: (T) -> String): Sequence<T> =
        items.asSequence().filterNot { isGivenUp(url(it)) }.take(max)

    private companion object {
        val REFUSALS = setOf(401, 403, 429)
    }
}
