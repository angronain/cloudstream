package com.lagradost.cloudstream4.desktop.web

/**
 * When a site's check may be shown to the person: only for something they just did, one at a time, and not again for
 * a while once they closed it.
 */
internal class CheckRules(private val refusedMs: Long = 30 * 60_000L) {
    private val refused = HashMap<String, Long>()
    private var open: String? = null

    /**
     * If the check of [host] may be shown, [finished] has to be called after it was. [byPerson] if they are waiting for
     * it, [ageLimited] if the profile in use has an age limit.
     */
    @Synchronized
    fun ask(host: String, byPerson: Boolean, ageLimited: Boolean, now: Long): Boolean {
        if (ageLimited || !byPerson || open != null) return false
        if (refused[host]?.let { now - it < refusedMs } == true) return false
        open = host
        return true
    }

    @Synchronized
    fun finished(host: String, passed: Boolean, now: Long) {
        if (open == host) open = null
        if (passed) refused -= host else refused[host] = now
    }
}
