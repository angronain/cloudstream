package com.lagradost.cloudstream3.network

import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.desktop.web.PassedCheck
import com.lagradost.cloudstream4.desktop.web.SiteChecks
import com.lagradost.cloudstream4.desktop.web.UserActions
import com.lagradost.cloudstream4.desktop.web.WebPages
import kotlinx.coroutines.runBlocking
import okhttp3.Headers
import okhttp3.Headers.Companion.toHeaders
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import java.net.URI
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import javax.swing.SwingUtilities

/**
 * Same as on Android: a site that answers with Cloudflare's check is opened in a web page, and its cookies are used from
 * then on. A check that needs a person is done by the person, see [SiteChecks]. Without a browser on this computer, or
 * if the site still says no, its answer is passed on as it is.
 */
class CloudflareKiller : Interceptor {
    companion object {
        private val all: MutableSet<CloudflareKiller> = Collections.newSetFromMap(WeakHashMap())

        /** The cookies of every extension */
        internal fun forgetAll() = synchronized(all) { all.toList() }.forEach {
            it.savedCookies.clear()
            it.userAgents.clear()
        }

        const val TAG = "CloudflareKiller"
        private val ERROR_CODES = listOf(403, 503)
        private val CLOUDFLARE_SERVERS = listOf("cloudflare-nginx", "cloudflare")

        fun parseCookieMap(cookie: String): Map<String, String> = cookie.split(";").associate {
            it.substringBefore("=", "").trim() to it.substringAfter("=", "").trim()
        }.filter { it.key.isNotBlank() && it.value.isNotBlank() }
    }

    val savedCookies: MutableMap<String, Map<String, String>> = ConcurrentHashMap()

    /** The browser each host gave its cookies to, they do not work with another user agent */
    private val userAgents = ConcurrentHashMap<String, String>()

    /** The extension this belongs to, a check is only shown for the one the person is using */
    private val extension = UserActions.callingExtension()

    init {
        synchronized(all) { all += this }
    }

    /** Gets the headers with cookies, webview user agent included! */
    fun getCookieHeaders(url: String): Headers {
        val host = URI(url).host.orEmpty()
        val cookies = savedCookies[host].orEmpty()
        return listOfNotNull(
            (userAgents[host] ?: WebViewResolver.webViewUserAgent)?.let { "user-agent" to it },
            cookies.takeIf { it.isNotEmpty() }?.let { "cookie" to it.text() },
        ).toMap().toHeaders()
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val host = request.url.host
        val saved = savedCookies[host]
        val response = chain.proceed(if (saved != null) request.with(saved, userAgents[host]) else request)
        if (!response.isRefused()) return response
        // A page takes a while, the thread that draws the app cannot wait for it
        if (SwingUtilities.isEventDispatchThread() || WebPages.engine() == null) return response
        // The site gave its cookie and still says no, another one will not change that
        if (saved != null && SiteChecks.justPassed(host, extension)) return response

        val passed = try {
            runBlocking { pass(request, saved, isCheck = response.header("cf-mitigated") == "challenge") }
        } catch (e: Exception) {
            logError(e)
            null
        } ?: return response
        response.close()
        savedCookies[host] = passed.cookies
        userAgents[host] = passed.userAgent
        WebViewResolver.webViewUserAgent = passed.userAgent
        return chain.proceed(request.with(passed.cookies, passed.userAgent)).also { if (it.isRefused()) SiteChecks.didNotHelp(host) }
    }

    private fun Response.isRefused() = header("Server") in CLOUDFLARE_SERVERS && code in ERROR_CODES

    private suspend fun pass(request: Request, saved: Map<String, String>?, isCheck: Boolean): PassedCheck? {
        val host = request.url.host
        // They have run out, unless another request got new ones meanwhile
        if (saved != null && savedCookies[host] == saved) {
            savedCookies -= host
            SiteChecks.forget(request.url.toString(), extension)
        }
        return SiteChecks.pass(request.url.toString(), extension, isCheck)
    }

    private fun Request.with(cookies: Map<String, String>, userAgent: String?): Request {
        val own = header("cookie")?.let(::parseCookieMap).orEmpty()
        return newBuilder().header("cookie", (cookies + own).text()).apply { userAgent?.let { header("user-agent", it) } }.build()
    }

    private fun Map<String, String>.text() = entries.joinToString("; ") { "${it.key}=${it.value}" }
}
