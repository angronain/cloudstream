package com.lagradost.cloudstream4.desktop.web

import com.lagradost.cloudstream4.desktop.data.AppLog
import com.lagradost.cloudstream4.desktop.data.Profiles
import com.lagradost.cloudstream4.desktop.data.tr
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/** What a site gave after its check: its cookies only work together with the user agent they were given to */
internal class PassedCheck(val cookies: Map<String, String>, val userAgent: String)

/**
 * Sites behind Cloudflare first show a page that checks the visitor. Many of these pages only need a real browser and
 * go on by themselves. One that asks for a person is shown to the person, nothing here answers it for them.
 */
internal object SiteChecks {
    /** The cookie Cloudflare gives after its check */
    const val COOKIE = "cf_clearance"
    private const val HIDDEN_MS = 20_000L

    /** Shorter when the person can be asked, they are waiting */
    private const val HIDDEN_BEFORE_ASKING_MS = 10_000L
    private const val WINDOW_MS = 3 * 60_000L

    /** A site that did not let the page through is not tried again for every request */
    private const val FAILED_MS = 60_000L

    private val rules = CheckRules()
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val failedAt = ConcurrentHashMap<String, Long>()
    private val passedAt = ConcurrentHashMap<String, Long>()

    private var windowMs = 0L
    private var windowSince = 0L

    /** How long windows have been open since the app started */
    @Synchronized
    fun openMs(): Long = windowMs + if (windowSince > 0) System.currentTimeMillis() - windowSince else 0

    /** Extensions do not share cookies, so each passes the check of [host] for itself */
    private fun key(host: String, extension: ClassLoader?) = "${UserActions.ownerOf(extension)} $host"

    /** Every site is asked again */
    fun forgetAll() {
        passedWith.clear()
        passedAt.clear()
        failedAt.clear()
    }

    /** If [host] let [extension] through a moment ago, so asking again will not help */
    fun justPassed(host: String, extension: ClassLoader?): Boolean = passedAt[key(host, extension)]?.let { System.currentTimeMillis() - it < FAILED_MS } == true

    /** The site said yes to the page and still no to the app, so its check is not shown again for a while */
    fun didNotHelp(host: String) {
        failedAt[host] = System.currentTimeMillis()
        rules.finished(host, passed = false, now = System.currentTimeMillis())
    }

    /** Forgets cookies that no longer work */
    suspend fun forget(url: String, extension: ClassLoader?) {
        val owner = UserActions.ownerOf(extension)
        val old = WebRules.cookiesFor(url, WebPages.engine()?.cookies(owner).orEmpty()).filter { it.name == COOKIE }
        if (old.isNotEmpty()) WebPages.engine()?.removeCookies(owner) { it in old }
    }

    /**
     * Opens [url] in a page and waits for its check to pass, null if it does not. It is only shown if it is a check
     * ([isCheck]) and the person is waiting for [extension].
     */
    suspend fun pass(url: String, extension: ClassLoader?, isCheck: Boolean): PassedCheck? {
        val engine = WebPages.engine() ?: return null
        val host = WebRules.host(url) ?: return null
        val key = key(host, extension)
        val owner = UserActions.ownerOf(extension)
        // Others that need the same site wait here and then find its cookie
        return locks.getOrPut(host) { Mutex() }.withLock {
            result(url, engine.cookies(owner), passedWith[key])?.let { return@withLock it }
            val failed = failedAt[host]?.let { System.currentTimeMillis() - it < FAILED_MS } == true
            val passed = (if (failed) null else open(engine, url, owner, null, if (mayAsk(extension, isCheck)) HIDDEN_BEFORE_ASKING_MS else HIDDEN_MS))
                ?: if (mayAsk(extension, isCheck)) ask(engine, url, host, owner) else null
            if (passed == null) failedAt[host] = System.currentTimeMillis()
            else {
                failedAt -= host
                passedAt[key] = System.currentTimeMillis()
                passedWith[key] = passed.userAgent
            }
            AppLog.log("Web page: $host ${if (passed != null) "passed its check" else "did not pass its check"}")
            passed
        }
    }

    private val passedWith = ConcurrentHashMap<String, String>()

    private fun mayAsk(extension: ClassLoader?, isCheck: Boolean) = isCheck && UserActions.isWaitingFor(extension)

    private suspend fun ask(engine: WebEngine, url: String, host: String, owner: String): PassedCheck? {
        if (!rules.ask(host, byPerson = true, ageLimited = Profiles.active.value.maxAge != null, now = System.currentTimeMillis())) return null
        var passed: PassedCheck? = null
        synchronized(this) { windowSince = System.currentTimeMillis() }
        try {
            val texts = WindowTexts(
                tr("Check by {0}", host),
                tr("{0} wants to check that you are a person. Do what the page asks, CloudStream then goes on by itself. Close this window if you do not want to.", host),
                tr("Cancel"),
            )
            passed = open(engine, url, owner, texts, WINDOW_MS)
            return passed
        } finally {
            synchronized(this) {
                windowMs += System.currentTimeMillis() - windowSince
                windowSince = 0
            }
            rules.finished(host, passed != null, System.currentTimeMillis())
        }
    }

    private suspend fun open(engine: WebEngine, url: String, owner: String, window: WindowTexts?, timeoutMs: Long): PassedCheck? {
        val gone = CompletableDeferred<Unit>()
        val events = object : PageEvents {
            override fun onGone() {
                gone.complete(Unit)
            }
        }

        suspend fun wait(page: WebPage): PassedCheck? {
            page.load(url)
            while (!gone.isCompleted) {
                delay(POLL_MS)
                result(url, page.cookies(), null)?.let { return PassedCheck(it.cookies, page.userAgent()) }
            }
            return null
        }
        return withTimeoutOrNull(timeoutMs) {
            if (window == null) WebPages.withPage(engine, PageOptions(owner = owner), events, ::wait)
            else {
                // Not one of the hidden pages, the person does not wait for those
                val page = engine.open(PageOptions(window = window, owner = owner), events)
                try {
                    wait(page)
                } finally {
                    page.close()
                }
            }
        }
    }

    private fun result(url: String, cookies: List<PageCookie>, userAgent: String?): PassedCheck? {
        val own = WebRules.cookiesFor(url, cookies)
        if (own.none { it.name == COOKIE }) return null
        return PassedCheck(own.associate { it.name to it.value }, userAgent ?: WebPages.engine()?.knownUserAgent().orEmpty())
    }

    private const val POLL_MS = 300L
}
