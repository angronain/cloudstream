package com.lagradost.cloudstream4.desktop.net

import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.AppLog
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Response
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

enum class Use { Playback, Download }

/** The one everything in the app shares */
internal val connections = ConnectionBudget(isOn = { AppData.settings.value.severalConnections })

/**
 * How many connections videos may have open to each host. Never more than [MOST] for all of them together, what is
 * watched goes before downloads, and a host that turned one down gets a single one for a while.
 */
class ConnectionBudget(private val now: () -> Long = System::currentTimeMillis, private val isOn: () -> Boolean = { true }) {
    private class Host {
        val transfers = ArrayList<Transfer>()

        /** Small requests that never wait: playlists, preview pictures, the check of a link */
        var brief = 0
        var limitedUntil = 0L
        var quietUntil = 0L
        var refusals = 0
        var learned = 0
        var learnedAt = 0L
    }

    private val hosts = HashMap<String, Host>()
    private var watchedAt = NEVER

    @Volatile
    private var starvedAt = NEVER

    private fun nameOf(url: String) = url.toHttpUrlOrNull()?.host ?: url

    @Synchronized
    private fun hostOf(name: String) = hosts.getOrPut(name) { Host() }

    /** One video that is watched or downloaded, to be closed after it. It may always have one connection, unless [Transfer.allowed] is 0 */
    @Synchronized
    fun transfer(url: String, use: Use): Transfer = Transfer(nameOf(url), use).also {
        hostOf(it.host).transfers += it
        enforce()
    }

    /** Runs [block], a small request to [url] that counts too */
    fun <T> brief(url: String, block: () -> T): T {
        val host = nameOf(url)
        synchronized(this) {
            hostOf(host).brief++
            enforce()
        }
        try {
            return block()
        } finally {
            synchronized(this) { hostOf(host).brief-- }
        }
    }

    /** The player got something to play a moment ago, downloads stay with one connection then */
    @Synchronized
    fun watching() {
        val wasWatched = isWatched
        watchedAt = now()
        if (!wasWatched) enforce()
    }

    /** The player waits for the network, downloads nearly stop until it has enough */
    fun starving() {
        starvedAt = now()
    }

    private val isWatched get() = now() - watchedAt < WATCHED_MS

    val isStarving: Boolean get() = isOn() && now() - starvedAt < STARVED_MS

    private fun Host.isLimited() = now() < limitedUntil

    @Synchronized
    private fun allowance(transfer: Transfer): Int {
        val host = hostOf(transfer.host)
        if (!isOn()) return 1
        return share(
            transfer.use, playbacks = host.transfers.count { it.use == Use.Playback && !it.isPatient }, downloads = host.transfers.count { it.use == Use.Download },
            brief = host.brief, isLimited = host.isLimited(), isWatched = isWatched,
            patient = host.transfers.count { it.isPatient }, isPatient = transfer.isPatient,
        )
    }

    /** Hangs up on what is more than allowed, the newest first */
    private fun enforce() {
        hosts.values.forEach { host ->
            host.transfers.forEach { transfer ->
                val allowed = allowance(transfer)
                transfer.slots.asReversed().filter { !it.isFirst || allowed == 0 }.take((transfer.slots.size - allowed).coerceAtLeast(0))
                    .forEach(Slot::revoke)
            }
        }
    }

    /** What was learned about hosts, for tests */
    @Synchronized
    internal fun forgetForTests() {
        hosts.clear()
        watchedAt = NEVER
        starvedAt = NEVER
    }

    inner class Transfer internal constructor(host: String, val use: Use) : AutoCloseable {
        var host: String = host
            private set
        internal val slots = ArrayList<Slot>()

        /** For a video that has plenty loaded already: it steps back and shares the host with downloads like one of them */
        var isPatient: Boolean = false
            set(value) = synchronized(this@ConnectionBudget) {
                if (field == value) return
                field = value
                enforce()
            }

        /** How many connections it may have right now. 0 is only said to downloads, when the host has to be left to the player, and to [isPatient] ones, when it has to be left to a download */
        val allowed: Int get() = allowance(this)
        val open: Int get() = synchronized(this@ConnectionBudget) { slots.size }

        /** The video comes from another host than the link, after a redirect */
        fun movedTo(url: String): Unit = synchronized(this@ConnectionBudget) {
            val name = nameOf(url)
            if (name == host) return
            hostOf(host).transfers -= this
            host = name
            hostOf(host).transfers += this
            enforce()
        }

        /** For the connection it cannot do without. [cancel] hangs up, it must not wait for anything. */
        fun first(cancel: () -> Unit): Slot = synchronized(this@ConnectionBudget) {
            Slot(this, true, cancel).also {
                slots += it
                enforce()
            }
        }

        /** For one more, null if there is no room */
        fun oneMore(cancel: () -> Unit): Slot? = synchronized(this@ConnectionBudget) {
            if (slots.size >= allowed) null else Slot(this, false, cancel).also { slots += it }
        }

        /** The host turned a connection down: only one from now on, and nothing new before [retryAfterMs] */
        fun refused(why: String, retryAfterMs: Long? = null): Unit = synchronized(this@ConnectionBudget) {
            val state = hostOf(host)
            if (retryAfterMs != null) state.quietUntil = maxOf(state.quietUntil, now() + retryAfterMs.coerceAtMost(LONGEST_LIMIT_MS))
            state.learned = 0
            // Several at once say the same thing
            if (state.isLimited()) return
            val forMs = maxOf(minOf(LIMITED_MS shl state.refusals.coerceAtMost(4), LONGEST_LIMIT_MS), retryAfterMs ?: 0L).coerceAtMost(LONGEST_LIMIT_MS)
            state.refusals++
            state.limitedUntil = now() + forMs
            AppLog.log("Connections: a host wants fewer ($why), one at a time for ${forMs / 60_000} minutes")
            enforce()
        }

        /** Until then the host asked to be left alone */
        val quietMs: Long get() = synchronized(this@ConnectionBudget) { (hostOf(host).quietUntil - now()).coerceAtLeast(0) }
        val isLimited: Boolean get() = synchronized(this@ConnectionBudget) { hostOf(host).isLimited() }

        /** If anything else of the app uses the host too */
        val hasCompany: Boolean get() = synchronized(this@ConnectionBudget) { hostOf(host).let { it.brief > 0 || it.transfers.size > 1 || slots.size > 1 } }

        /** What turned out best for the host lately, so the next episode or a seek does not start over */
        val startWith: Int get() = synchronized(this@ConnectionBudget) { hostOf(host).let { if (now() - it.learnedAt < LEARNED_MS) it.learned else 0 } }

        fun learn(count: Int): Unit = synchronized(this@ConnectionBudget) {
            hostOf(host).let {
                it.learned = count
                it.learnedAt = now()
            }
        }

        override fun close(): Unit = synchronized(this@ConnectionBudget) {
            hostOf(host).transfers -= this
            slots.toList().forEach(Slot::revoke)
        }

        internal fun remove(slot: Slot): Unit = synchronized(this@ConnectionBudget) { slots -= slot }
    }

    class Slot internal constructor(private val transfer: ConnectionBudget.Transfer, internal val isFirst: Boolean, private val cancel: () -> Unit) : AutoCloseable {
        /** The connection was needed elsewhere, that it broke says nothing about the host */
        @Volatile
        var isRevoked = false
            private set

        internal fun revoke() {
            isRevoked = true
            transfer.remove(this)
            cancel()
        }

        override fun close() = transfer.remove(this)
    }

    companion object {
        const val MOST = 6
        private const val NEVER = Long.MIN_VALUE / 2
        private const val WATCHED_MS = 10_000L
        private const val STARVED_MS = 2_000L
        private const val LEARNED_MS = 30 * 60_000L
        const val LIMITED_MS = 10 * 60_000L
        const val LONGEST_LIMIT_MS = 2 * 60 * 60_000L

        /**
         * The connections one of [playbacks] or [downloads] of the same host gets. [patient] is how many videos load what
         * the player needs much later, if this [isPatient] it is one of those and not of [playbacks].
         */
        fun share(
            use: Use, playbacks: Int, downloads: Int, brief: Int, isLimited: Boolean, isWatched: Boolean, patient: Int = 0, isPatient: Boolean = false,
        ): Int = when {
            isLimited -> if ((use == Use.Download || isPatient) && playbacks > 0 || isPatient && downloads > 0) 0 else 1
            isPatient -> ((MOST - brief - playbacks) / (downloads + patient).coerceAtLeast(1)).coerceAtLeast(1)
            use == Use.Playback -> ((MOST - downloads - patient - brief) / playbacks.coerceAtLeast(1)).coerceAtLeast(1)
            isWatched || playbacks > 0 -> 1
            else -> ((MOST - brief) / (downloads + patient).coerceAtLeast(1)).coerceAtLeast(1)
        }

        /** Codes hosts turn one connection too many down with. A missing file says nothing about that. */
        fun isRefusal(code: Int) = code in 400..499 && code !in setOf(404, 410, 416) || code == 503 || code == 509

        /** Codes that say to come back later, never that the video is gone */
        fun isBusy(code: Int) = code == 429 || code == 503

        fun retryAfterMs(response: Response): Long? = retryAfterMs(response.header("Retry-After"))

        /** Seconds or a date */
        fun retryAfterMs(header: String?, now: Long = System.currentTimeMillis()): Long? {
            val text = header?.trim() ?: return null
            text.toLongOrNull()?.let { return (it.coerceIn(0, LONGEST_LIMIT_MS / 1000)) * 1000 }
            return runCatching { ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() - now }.getOrNull()?.coerceAtLeast(0)
        }
    }
}
