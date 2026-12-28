@file:Suppress("unused", "UNUSED_PARAMETER")

package android.webkit

import com.lagradost.cloudstream4.desktop.web.PageCookie
import com.lagradost.cloudstream4.desktop.web.WebPages
import com.lagradost.cloudstream4.desktop.web.WebRules
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import javax.swing.SwingUtilities

/** The cookies of the pages extensions open, in memory only and apart from every real browser */
abstract class CookieManager {
    abstract fun getCookie(url: String?): String?
    abstract fun setCookie(url: String?, value: String?)
    abstract fun setCookie(url: String?, value: String?, callback: ValueCallback<Boolean?>?)
    abstract fun removeAllCookies(callback: ValueCallback<Boolean?>?)
    abstract fun removeSessionCookies(callback: ValueCallback<Boolean?>?)
    abstract fun removeAllCookie()
    abstract fun removeSessionCookie()
    abstract fun hasCookies(): Boolean
    abstract fun flush()
    open fun setAcceptCookie(accept: Boolean) = Unit
    open fun acceptCookie(): Boolean = true
    open fun setAcceptThirdPartyCookies(webview: WebView?, accept: Boolean) = Unit
    open fun acceptThirdPartyCookies(webview: WebView?): Boolean = false

    companion object {
        @JvmStatic
        fun getInstance(): CookieManager = DesktopCookies
    }
}

internal object DesktopCookies : CookieManager() {
    private val scope = CoroutineScope(Dispatchers.IO)

    /** What the UI thread is told, as it cannot wait for the browser */
    @Volatile
    private var known = emptyList<PageCookie>()

    /** After anything that may have changed them */
    fun refresh() {
        scope.launch { read() }
    }

    /** Waits for them, so never on the UI thread */
    fun readNow() {
        runBlocking { read() }
    }

    private suspend fun read(): List<PageCookie> {
        withTimeoutOrNull(WAIT_MS) { WebPages.engine()?.cookies() }?.let { known = it }
        return known
    }

    private fun all(): List<PageCookie> = if (SwingUtilities.isEventDispatchThread()) known.also { refresh() } else runBlocking { read() }

    override fun getCookie(url: String?): String? =
        url?.let { address -> WebRules.cookiesFor(address, all()).ifEmpty { null }?.joinToString("; ") { "${it.name}=${it.value}" } }

    private fun change(callback: ValueCallback<Boolean?>?, block: suspend () -> Boolean) {
        scope.launch {
            val result = runCatching { block() }.getOrDefault(false)
            read()
            callback?.let { SwingUtilities.invokeLater { it.onReceiveValue(result) } }
        }
    }

    override fun setCookie(url: String?, value: String?) = setCookie(url, value, null)

    override fun setCookie(url: String?, value: String?, callback: ValueCallback<Boolean?>?) {
        val cookie = if (url == null || value == null) null else WebRules.parseCookie(url, value)
        if (cookie == null) {
            callback?.let { SwingUtilities.invokeLater { it.onReceiveValue(false) } }
            return
        }
        fun same(other: PageCookie) = other.name == cookie.name && other.domain == cookie.domain && other.path == cookie.path
        val removes = WebRules.isRemoval(value.orEmpty())
        // Seen right away by whoever asks next
        known = known.filterNot(::same) + if (removes) emptyList() else listOf(cookie)
        change(callback) {
            if (removes) WebPages.engine()?.removeCookies(::same) else WebPages.engine()?.setCookie(cookie)
            true
        }
    }

    override fun removeAllCookies(callback: ValueCallback<Boolean?>?) {
        val had = known.isNotEmpty()
        known = emptyList()
        change(callback) {
            WebPages.engine()?.removeCookies()
            had
        }
    }

    override fun removeSessionCookies(callback: ValueCallback<Boolean?>?) = removeAllCookies(callback)
    override fun removeAllCookie() = removeAllCookies(null)
    override fun removeSessionCookie() = removeAllCookies(null)
    override fun hasCookies(): Boolean = all().isNotEmpty()
    override fun flush() = Unit

    private const val WAIT_MS = 2_000L
}

/** What pages stored themselves is gone with them, there is nothing left to delete */
open class WebStorage internal constructor() {
    open fun deleteAllData() = Unit
    open fun deleteOrigin(origin: String?) = Unit

    companion object {
        private val instance = WebStorage()

        @JvmStatic
        fun getInstance(): WebStorage = instance
    }
}
