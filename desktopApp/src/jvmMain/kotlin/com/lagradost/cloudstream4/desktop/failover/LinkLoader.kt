package com.lagradost.cloudstream4.desktop.failover

import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream4.desktop.plugins.ExtensionHealth
import com.lagradost.cloudstream4.desktop.plugins.ExtensionUse
import com.lagradost.cloudstream4.desktop.plugins.UseResult
import com.lagradost.cloudstream4.desktop.web.SiteChecks
import com.lagradost.cloudstream4.desktop.web.UserActions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Uses extensions without ever hanging on one: a blocking call never notices that it was cancelled, so it is not waited for */
internal object LinkLoader {
    /** Looks for the links of [data] until [api] is done, its time is up or this is cancelled. Errors are only logged */
    suspend fun load(
        api: MainAPI, data: String, byPerson: Boolean, health: ExtensionHealth = ExtensionHealth.shared, timeoutMs: Long = api.loadLinksTimeoutMs ?: 120_000L,
        /** Takes the links of a call that goes on after its time was up or it was cancelled */
        takeLate: Boolean = false,
        onSubtitle: (SubtitleFile) -> Unit, onLink: (ExtractorLink) -> Unit,
    ) {
        val start = System.currentTimeMillis()
        val checks = SiteChecks.openMs()
        fun took() = (System.currentTimeMillis() - start - (SiteChecks.openMs() - checks)).coerceAtLeast(1)
        val firstAfter = AtomicLong()
        var failure: Throwable? = null
        val stopped = AtomicBoolean()
        val job = CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                UserActions.during(api, byPerson = byPerson) {
                    api.loadLinks(data, false, { if (!stopped.get()) onSubtitle(it) }) { link ->
                        // One that was given up on may go on sending
                        if (!stopped.get()) {
                            firstAfter.compareAndSet(0, took())
                            onLink(link)
                        }
                    }
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                failure = t
                logError(t)
            }
        }
        var inTime = true
        try {
            UserActions.withPatience(timeoutMs, SiteChecks::openMs) { job.join() }
        } catch (_: TimeoutCancellationException) {
            inTime = false
        } finally {
            if (!takeLate) stopped.set(true)
            job.cancel()
            // The links count from the first one, the player does not wait for the others
            if (firstAfter.get() > 0) health.record(api, ExtensionUse.Links, UseResult.Worked, firstAfter.get(), data)
        }
        if (firstAfter.get() > 0) return
        val result = if (!inTime) UseResult.TimedOut else if (failure != null) UseResult.Failed else UseResult.Empty
        if (failure !is NotImplementedError) health.record(api, ExtensionUse.Links, result, took(), data, failure)
    }

    /** What [block] asks [api] for, an exception once [timeoutMs] is over */
    suspend fun <T> ask(api: MainAPI, timeoutMs: Long, block: suspend () -> T): T {
        val work = CoroutineScope(SupervisorJob() + Dispatchers.IO).async { UserActions.during(api, byPerson = false) { block() } }
        try {
            return UserActions.withPatience(timeoutMs, { 0L }) { work.await() }
        } finally {
            work.cancel()
        }
    }
}
