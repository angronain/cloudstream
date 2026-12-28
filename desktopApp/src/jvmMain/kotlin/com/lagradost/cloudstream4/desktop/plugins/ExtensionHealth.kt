package com.lagradost.cloudstream4.desktop.plugins

import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream4.desktop.data.AppDirs
import com.lagradost.cloudstream4.desktop.data.Connection
import com.lagradost.cloudstream4.desktop.data.JsonFileStore
import com.lagradost.cloudstream4.desktop.web.SiteChecks
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException

/** What the app asks an extension for */
enum class ExtensionUse { Search, Page, Links, Playback }

enum class UseResult {
    Worked,

    /** An answer with nothing in it: a search for something the site does not have, a title without links */
    Empty,

    /** No answer within the usual time */
    TimedOut,

    /** No answer within a short time, when others were asked as well. It may only be slow */
    TooSlow,
    Failed,
}

data class ExtensionAttempt(
    val use: ExtensionUse,
    val result: UseResult,
    val tookMs: Long,
    val at: Long,
    /** Tells attempts for different titles or searches apart, and nothing else about them */
    val about: Int = 0,
    val error: String? = null,
)

/** What is known about an extension, newest attempts last */
data class ExtensionRecord(val attempts: List<ExtensionAttempt> = emptyList(), val lastWorked: Map<ExtensionUse, Long> = emptyMap())

enum class HealthState { Unknown, Works, Slow, Stopped }

data class UseHealth(val state: HealthState, val typicalMs: Long? = null, val lastWorked: Long? = null, val error: String? = null)

/** What the attempts say about an extension */
object HealthRules {
    const val KEPT_PER_USE = 12

    /** Older attempts say nothing about today */
    private const val FADES_MS = 14L * 24 * 60 * 60 * 1000

    /** A failure can be the title's or a bad moment, this many in a row for more than one title are the extension's */
    private const val FAILURES = 3

    /** Titles without links are common, they take more */
    private const val EMPTY_LINKS = 5
    private const val SLOW_SAMPLES = 3

    private fun slowMs(use: ExtensionUse) = when (use) {
        ExtensionUse.Search, ExtensionUse.Page -> 8_000L
        ExtensionUse.Links -> 20_000L
        // Mostly the host's and the connection's
        ExtensionUse.Playback -> Long.MAX_VALUE
    }

    fun add(record: ExtensionRecord, attempt: ExtensionAttempt): ExtensionRecord {
        val (same, others) = (record.attempts + attempt).partition { it.use == attempt.use }
        return ExtensionRecord(
            (others + same.takeLast(KEPT_PER_USE)).sortedBy { it.at },
            if (attempt.result == UseResult.Worked) record.lastWorked + (attempt.use to attempt.at) else record.lastWorked,
        )
    }

    fun health(record: ExtensionRecord, use: ExtensionUse, now: Long): UseHealth {
        val recent = record.attempts.filter { it.use == use && now - it.at in 0 until FADES_MS }
        val worked = recent.filter { it.result == UseResult.Worked }
        val typical = worked.takeLast(6).map { it.tookMs }.sorted().let { times -> times.getOrNull(times.size / 2) }
        val sinceWorked = recent.takeLastWhile { it.result != UseResult.Worked }
        // Something led to the page, so there should be one
        val failures = sinceWorked.filter { it.result == UseResult.Failed || it.result == UseResult.TimedOut || use == ExtensionUse.Page && it.result == UseResult.Empty }
        val empty = sinceWorked.filter { it.result == UseResult.Empty }
        fun several(attempts: List<ExtensionAttempt>, needed: Int) = attempts.size >= needed && attempts.map { it.about }.distinct().size > 1
        // An empty search is an answer: what was looked for is not there
        val answers = use == ExtensionUse.Search && sinceWorked.lastOrNull()?.result == UseResult.Empty
        val stopped = !answers && several(failures, FAILURES) || use == ExtensionUse.Links && several(failures + empty, EMPTY_LINKS)
        val late = recent.takeLast(6).count { it.result == UseResult.TooSlow || it.result == UseResult.TimedOut }
        val state = when {
            stopped -> HealthState.Stopped
            recent.isEmpty() -> HealthState.Unknown
            worked.size >= SLOW_SAMPLES && typical != null && typical > slowMs(use) || late >= SLOW_SAMPLES -> HealthState.Slow
            worked.isNotEmpty() || use == ExtensionUse.Search && empty.isNotEmpty() -> HealthState.Works
            else -> HealthState.Unknown
        }
        return UseHealth(state, typical, record.lastWorked[use], failures.lastOrNull()?.error.takeIf { state == HealthState.Stopped })
    }

    /** In one word. One part that stopped is enough, nothing plays without all of them */
    fun overall(record: ExtensionRecord, now: Long): HealthState {
        val states = ExtensionUse.entries.map { health(record, it, now).state }
        return listOf(HealthState.Stopped, HealthState.Slow, HealthState.Works).firstOrNull { it in states } ?: HealthState.Unknown
    }
}

/**
 * How the installed extensions did when the app used them for the person. Nothing is asked just to test one. Kept on
 * this computer only and without any titles, an extension that is updated starts from nothing.
 */
class ExtensionHealth(
    private val store: JsonFileStore,
    private val answeredBetween: (Long, Long) -> Boolean = Connection::answeredBetween,
    private val now: () -> Long = System::currentTimeMillis,
    /** How long another site has to answer after one that did not */
    private val waitMs: Long = 5_000,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lock = Any()
    private val _records = MutableStateFlow(store.keys().mapNotNull { key -> store.get<ExtensionRecord>(key)?.let { key to it } }.toMap())

    /** By [key] */
    val records: StateFlow<Map<String, ExtensionRecord>> = _records.asStateFlow()

    /** Another one each time the app starts, so what is saved cannot be traced back to a title */
    private val salt = kotlin.random.Random.nextInt()

    fun overall(api: MainAPI): HealthState = records.value[key(api)]?.let { HealthRules.overall(it, now()) } ?: HealthState.Unknown

    fun lastWorked(api: MainAPI): Long = records.value[key(api)]?.lastWorked?.values?.maxOrNull() ?: 0

    fun record(api: MainAPI, use: ExtensionUse, result: UseResult, tookMs: Long, about: String, error: Throwable? = null) {
        val at = now()
        val attempt = ExtensionAttempt(use, result, tookMs, at, (about.hashCode() * 31) xor salt, error?.let(::describe))
        val key = key(api)
        if (!mayBeConnection(use, result, error)) return save(key, attempt)
        // Only the extension's fault if other sites did answer around then
        val from = at - tookMs - waitMs * 4
        if (answeredBetween(from, at)) return save(key, attempt)
        val known = _records.value[key]
        scope.launch {
            delay(waitMs)
            // Not if it was updated meanwhile
            if (answeredBetween(at, at + waitMs) && (known == null || key in _records.value)) save(key, attempt)
        }
    }

    /**
     * Notes how [block] does, which asks [api] for something about [about]. [isEmpty] says if the answer has nothing in
     * it, [hurried] that it is given less time than usual.
     */
    suspend fun <T> measure(
        api: MainAPI, use: ExtensionUse, about: String, isEmpty: (T) -> Boolean = { it == null }, hurried: Boolean = false, block: suspend () -> T,
    ): T {
        val start = now()
        val checks = SiteChecks.openMs()
        fun took() = (now() - start - (SiteChecks.openMs() - checks)).coerceAtLeast(0)
        try {
            val answer = block()
            record(api, use, if (isEmpty(answer)) UseResult.Empty else UseResult.Worked, took(), about)
            return answer
        } catch (t: Throwable) {
            when {
                t is TimeoutCancellationException -> record(api, use, if (hurried) UseResult.TooSlow else UseResult.TimedOut, took(), about, t)
                // The person went on to something else
                t is CancellationException -> Unit
                // It cannot do that at all, like one without a search
                t is NotImplementedError -> Unit
                else -> record(api, use, UseResult.Failed, took(), about, t)
            }
            throw t
        }
    }

    private fun save(key: String, attempt: ExtensionAttempt) = synchronized(lock) {
        val next = HealthRules.add(_records.value[key] ?: ExtensionRecord(), attempt)
        _records.value += key to next
        store.set(key, next)
    }

    /** An updated or removed extension starts fresh */
    fun forget(filePath: String) = synchronized(lock) {
        val key = key(filePath)
        if (key !in _records.value) return@synchronized
        _records.value -= key
        store.remove(key)
    }

    companion object {
        val shared by lazy { ExtensionHealth(JsonFileStore(File(AppDirs.dataDir, "extension-health.json"))) }

        /** The extension's file, one can have several providers */
        fun key(filePath: String): String = File(filePath).let { "${it.parentFile?.name.orEmpty()}/${it.name}" }

        private fun key(api: MainAPI): String = api.sourcePlugin?.let(::key) ?: api.name

        private fun mayBeConnection(use: ExtensionUse, result: UseResult, error: Throwable?): Boolean =
            result == UseResult.TimedOut || result == UseResult.TooSlow || result == UseResult.Failed && (use == ExtensionUse.Playback || error.isFromNetwork())

        private fun Throwable?.isFromNetwork(): Boolean = generateSequence(this) { it.cause }.take(5).any { it is IOException }

        /** Only the kind of error, its text can name a title */
        private fun describe(error: Throwable): String? = if (error is TimeoutCancellationException) null else
            Regex("""\b(?:HTTP|status|code)\D{0,3}([45]\d\d)\b""", RegexOption.IGNORE_CASE).find(error.message.orEmpty())?.let { "HTTP ${it.groupValues[1]}" }
                ?: error.javaClass.simpleName
    }
}
