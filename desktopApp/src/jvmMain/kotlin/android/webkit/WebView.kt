@file:Suppress("unused", "UNUSED_PARAMETER")

package android.webkit

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.widget.AbsoluteLayout
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream4.desktop.web.Bridge
import com.lagradost.cloudstream4.desktop.web.PageAnswer
import com.lagradost.cloudstream4.desktop.web.PageEvents
import com.lagradost.cloudstream4.desktop.web.PageOptions
import com.lagradost.cloudstream4.desktop.web.PageRequest
import com.lagradost.cloudstream4.desktop.web.UserActions
import com.lagradost.cloudstream4.desktop.web.WebPage
import com.lagradost.cloudstream4.desktop.web.WebPages
import com.lagradost.cloudstream4.desktop.web.callMethod
import com.lagradost.cloudstream4.desktop.web.exposedMethods
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities

/**
 * Android's WebView for extensions, always hidden. Its page is opened by the first call that needs one and does everything
 * in the background, so all of this can be called from the UI thread. As on Android the clients are called there, except
 * for shouldInterceptRequest and the objects given to the page.
 *
 * On macOS shouldInterceptRequest is told about everything a page loads, but what it returns is only used to keep pages
 * and frames from loading: the system's web view takes no other answers.
 */
open class WebView(context: Context?) : AbsoluteLayout(context) {
    private var client: WebViewClient = WebViewClient()
    private var chromeClient: WebChromeClient? = null
    private val objects = ConcurrentHashMap<String, Any>()

    /** The extension that made it, its pages have the cookies of that one */
    private val owner = UserActions.ownerOf(UserActions.callingExtension())
    private var work: Channel<(WebPage) -> Unit>? = null
    private var isDestroyed = false

    @Volatile
    private var address: String? = null

    @Volatile
    private var title: String? = null

    @Volatile
    private var progress = 0

    private val settings = object : WebSettings() {
        @Volatile
        var chosen: String? = null
        override fun getUserAgentString(): String? = chosen ?: WebViewResolver.getWebViewUserAgent()
        override fun setUserAgentString(ua: String?) {
            chosen = ua?.ifBlank { null }
            val agent = chosen
            // Without a page yet it gets it when it is opened
            synchronized(this@WebView) { work }?.trySend { it.setUserAgent(agent) }
        }
    }

    open fun getSettings(): WebSettings = settings
    open fun getWebViewClient(): WebViewClient = client
    open fun setWebViewClient(client: WebViewClient) {
        this.client = client
    }

    open fun getWebChromeClient(): WebChromeClient? = chromeClient
    open fun setWebChromeClient(client: WebChromeClient?) {
        chromeClient = client
    }

    open fun getUrl(): String? = address
    open fun getOriginalUrl(): String? = address
    open fun getTitle(): String? = title
    open fun getProgress(): Int = progress

    open fun loadUrl(url: String) = loadUrl(url, mutableMapOf())

    open fun loadUrl(url: String, additionalHttpHeaders: MutableMap<String, String>) {
        if (url.startsWith("javascript:", ignoreCase = true)) return evaluateJavascript(java.net.URLDecoder.decode(url.substring(11).replace("+", "%2B"), "UTF-8"), null)
        address = url
        // A copy, the extension may go on using its own
        val headers = additionalHttpHeaders.toMap()
        withPage { it.load(url, headers) }
    }

    /** Pages are only asked for, so this opens the address without the data */
    open fun postUrl(url: String, postData: ByteArray) = loadUrl(url)

    open fun loadData(data: String, mimeType: String?, encoding: String?) {
        val html = if (encoding == "base64") runCatching { String(Base64.getMimeDecoder().decode(data)) }.getOrDefault(data) else Uri.decode(data).orEmpty()
        loadDataWithBaseURL(null, html, mimeType, encoding, null)
    }

    open fun loadDataWithBaseURL(baseUrl: String?, data: String, mimeType: String?, encoding: String?, historyUrl: String?) {
        address = historyUrl ?: baseUrl ?: "about:blank"
        withPage { it.loadHtml(data, baseUrl) }
    }

    open fun evaluateJavascript(script: String, resultCallback: ValueCallback<String?>?) = withPage { page ->
        page.evaluate(script) { result -> resultCallback?.let { ui { it.onReceiveValue(result) } } }
    }

    open fun addJavascriptInterface(obj: Any, name: String) {
        objects[name] = obj
        // Without a page yet it gets them all when it is opened
        synchronized(this) { work }?.trySend { it.addBridge(Bridge(name, exposedMethods(obj))) }
    }

    /** The page already open still has it, it only no longer answers */
    open fun removeJavascriptInterface(name: String) {
        objects -= name
    }

    open fun reload() = withPage { it.reload() }
    open fun stopLoading() {
        synchronized(this) { work }?.trySend { it.stop() }
    }

    open fun goBack() = withPage { it.goBack() }
    open fun goForward() = withPage { it.goForward() }
    open fun canGoBack(): Boolean = false
    open fun canGoForward(): Boolean = false
    open fun onPause() = Unit
    open fun onResume() = Unit
    open fun pauseTimers() = Unit
    open fun resumeTimers() = Unit
    open fun clearCache(includeDiskFiles: Boolean) = Unit
    open fun clearHistory() = Unit
    open fun clearFormData() = Unit
    open fun clearSslPreferences() = Unit
    open fun setInitialScale(scaleInPercent: Int) = Unit
    open fun setNetworkAvailable(networkUp: Boolean) = Unit

    open fun destroy() = synchronized(this) {
        isDestroyed = true
        work?.close()
        work = null
    }

    private fun ui(block: () -> Unit) = SwingUtilities.invokeLater { runCatching(block).onFailure { logError(it) } }

    @Synchronized
    private fun withPage(code: (WebPage) -> Unit) {
        if (isDestroyed) return
        // Closed by itself after a while without anything to do, then there is a new one
        if (work?.trySend(code)?.isSuccess == true) return
        val queue = Channel<(WebPage) -> Unit>(Channel.UNLIMITED)
        work = queue
        queue.trySend(code)
        scope.launch { serve(queue) }
    }

    private suspend fun serve(queue: Channel<(WebPage) -> Unit>) {
        val engine = WebPages.engine()
        val events = Events()
        if (engine == null || withTimeoutOrNull(WAIT_MS) { WebPages.slots.acquire() } == null) {
            queue.close()
            events.onFailed(address.orEmpty(), if (engine == null) "No browser" else "Too many pages")
            return
        }
        try {
            val page = engine.open(PageOptions(settings.chosen, owner = owner), events)
            try {
                objects.forEach { (name, target) -> page.addBridge(Bridge(name, exposedMethods(target))) }
                // Extensions do not always destroy it, so it does not outlive its last call for long
                while (!events.isGone) {
                    val next = withTimeoutOrNull(IDLE_MS) { queue.receiveCatching().getOrNull() } ?: break
                    runCatching { next(page) }.onFailure { logError(it) }
                }
            } finally {
                queue.close()
                page.close()
            }
        } finally {
            WebPages.slots.release()
        }
    }

    private inner class Events : PageEvents {
        @Volatile
        var isGone = false

        override fun onRequest(request: PageRequest): PageAnswer {
            DesktopCookies.of(owner).refresh()
            ui { client.onLoadResource(this@WebView, request.url) }
            val response = client.shouldInterceptRequest(this@WebView, Asked(request)) ?: return PageAnswer.Load
            return PageAnswer.Content(
                response.getMimeType(), response.getEncoding(), response.getStatusCode(), response.getReasonPhrase(),
                response.getResponseHeaders().orEmpty().toMap(), response.getData()?.use { it.readBytes() } ?: ByteArray(0),
            )
        }

        override fun mayNavigate(request: PageRequest): Boolean {
            val stays = CompletableFuture<Boolean>()
            ui { stays.complete(runCatching { client.shouldOverrideUrlLoading(this@WebView, Asked(request)) }.onFailure { logError(it) }.getOrDefault(false)) }
            return !runCatching { stays.get(5, TimeUnit.SECONDS) }.getOrDefault(false)
        }

        override fun onStarted(url: String) {
            address = url
            progress = 10
            ui {
                client.onPageStarted(this@WebView, url, null)
                chromeClient?.onProgressChanged(this@WebView, 10)
            }
        }

        override fun onFinished(url: String, title: String) {
            address = url
            this@WebView.title = title
            progress = 100
            // Extensions read the cookies in onPageFinished, on the UI thread where nothing can wait for them
            DesktopCookies.of(owner).readNow()
            ui {
                chromeClient?.onReceivedTitle(this@WebView, title)
                chromeClient?.onProgressChanged(this@WebView, 100)
                client.onPageFinished(this@WebView, url)
            }
        }

        override fun onFailed(url: String, message: String) = ui {
            val request = Asked(PageRequest(url.ifEmpty { address.orEmpty() }, "GET", emptyMap(), isMainFrame = true))
            client.onReceivedError(this@WebView, request, object : WebResourceError() {
                override fun getErrorCode() = WebViewClient.ERROR_UNKNOWN
                override fun getDescription(): CharSequence = message
            })
        }

        override fun onCall(name: String, method: String, arguments: List<Any?>): Any? =
            objects[name]?.let { callMethod(it, method, arguments) }

        override fun onGone() {
            isGone = true
            synchronized(this@WebView) { work }?.close()
        }
    }

    private class Asked(private val request: PageRequest) : WebResourceRequest {
        override fun getUrl(): Uri = Uri.parse(request.url)
        override fun isForMainFrame() = request.isMainFrame
        override fun isRedirect() = request.isRedirect
        override fun hasGesture() = request.hasGesture
        override fun getMethod() = request.method
        override fun getRequestHeaders(): MutableMap<String, String> = request.headers.toMutableMap()
    }

    companion object {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        /** For room for another page */
        private const val WAIT_MS = 60_000L
        private const val IDLE_MS = 3 * 60_000L

        @JvmStatic
        fun setWebContentsDebuggingEnabled(enabled: Boolean) = Unit
    }
}
