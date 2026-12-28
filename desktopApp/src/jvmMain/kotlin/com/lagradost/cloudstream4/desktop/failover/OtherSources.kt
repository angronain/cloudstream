package com.lagradost.cloudstream4.desktop.failover

import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream4.desktop.data.JsonFileStore

/** The page of a title in another extension, from which it played */
data class OtherSource(
    val extension: String,
    val url: String,
    val name: String,
    val workedAt: Long,
    /** When the title's own extension last had nothing that works, null once it did again */
    val ownFailedAt: Long? = null,
    /** The person picked it, so its language and audio are what they want */
    val byHand: Boolean = false,
    val dub: DubStatus? = null,
) {
    /** The own extension failed a short while ago: the next episode does not wait for it to fail again */
    fun isNeeded(now: Long = System.currentTimeMillis()): Boolean = ownFailedAt != null && now - ownFailedAt in 0 until OWN_RETRY_MS

    private companion object {
        /** Long enough for an evening of episodes, the own extension gets its chance again the next day */
        const val OWN_RETRY_MS = 12L * 60 * 60 * 1000
    }
}

/** Which other extension worked for the titles of a profile, by the url of the title the person opened */
class OtherSources(private val store: JsonFileStore, private val now: () -> Long = System::currentTimeMillis) {
    private data class Saved(val source: OtherSource? = null, val refused: List<String> = emptyList(), val at: Long = 0)

    private val lock = Any()
    private val saved = LinkedHashMap(store.get(KEY, emptyMap<String, Saved>()))

    private fun change(title: String, change: (Saved) -> Saved) = synchronized(lock) {
        val next = change(saved.remove(title) ?: Saved()).copy(at = now())
        if (next.source != null || next.refused.isNotEmpty()) saved[title] = next
        // The oldest are first
        while (saved.size > KEPT) saved.remove(saved.keys.first())
        store.set(KEY, saved)
    }

    fun of(title: String): OtherSource? = synchronized(lock) { saved[title]?.source }

    /** The person went back from this page, it is not opened by itself again */
    fun isRefused(title: String, extension: String, url: String): Boolean = synchronized(lock) { key(extension, url) in saved[title]?.refused.orEmpty() }

    /** [match] plays instead of the title's own extension, [byHand] if the person picked it */
    fun worked(title: String, match: OtherMatch, byHand: Boolean = false) = change(title) {
        val again = it.source?.takeIf { source -> source.extension == match.extension && source.url == match.url }
        it.copy(
            source = OtherSource(match.extension, match.url, match.name, now(), now(), byHand || again?.byHand == true, match.dub),
            refused = it.refused - key(match.extension, match.url),
        )
    }

    /** The other page is kept, the own extension may fail again */
    fun ownWorked(title: String) {
        if (of(title)?.ownFailedAt != null) change(title) { it.copy(source = it.source?.copy(ownFailedAt = null)) }
    }

    fun refuse(title: String, extension: String, url: String) = change(title) {
        it.copy(source = it.source?.takeUnless { source -> source.extension == extension && source.url == url }, refused = (it.refused + key(extension, url)).distinct().takeLast(20))
    }

    private fun key(extension: String, url: String) = "$extension|$url"

    private companion object {
        const val KEY = "otherSources"
        const val KEPT = 500
    }
}
