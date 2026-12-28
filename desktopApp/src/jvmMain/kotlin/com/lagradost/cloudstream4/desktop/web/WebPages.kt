package com.lagradost.cloudstream4.desktop.web

import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.network.WebPageHook
import com.lagradost.cloudstream3.network.WebPageSearch
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream4.desktop.data.AppDirs
import com.lagradost.cloudstream4.desktop.data.AppLog
import com.lagradost.cloudstream4.desktop.data.OperatingSystem
import com.lagradost.nicehttp.requestCreator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import java.util.concurrent.CopyOnWriteArrayList
import javax.swing.SwingUtilities

/** Web pages for extensions, in the browser that comes with the system or is installed on it. Nothing is downloaded for it. */
internal object WebPages {
    /** Each page is a process of its own that may need some 100 MB, the next ones wait */
    val slots = Semaphore(3)

    private val picked = lazy {
        runCatching { pick() }.onFailure { logError(it) }.getOrNull().also { AppLog.log("Web page: ${it?.name ?: "no browser was found"}") }
    }

    /** Null if this computer has no browser the app can use */
    fun engine(): WebEngine? = picked.value

    private fun pick(): WebEngine? {
        val chosen = System.getProperty("cloudstream.web")
        if (chosen == "none") return null
        if (AppDirs.os == OperatingSystem.MacOS && chosen != "chromium") return MacWebEngine()
        return ChromiumFinder.find(AppDirs.os)?.let(::ChromiumEngine)
    }

    /** Before any extension loads */
    fun install() {
        WebPageHook.current = Hook
        runCatching { UserActions.install() }.onFailure { logError(it) }
    }

    fun shutdown() {
        if (picked.isInitialized()) picked.value?.shutdown()
    }

    /** Opens a hidden page as soon as there is room for one and closes it after [block] */
    suspend fun <T> withPage(engine: WebEngine, options: PageOptions, events: PageEvents, block: suspend (WebPage) -> T): T = slots.withPermit {
        val page = engine.open(options, events)
        try {
            block(page)
        } finally {
            page.close()
        }
    }

    private object Hook : WebPageHook {
        override fun userAgent(): String? =
            engine()?.let { engine -> if (isUiThread()) engine.knownUserAgent().ifEmpty { null } else runCatching { engine.userAgent() }.getOrNull() }

        override fun isUiThread() = SwingUtilities.isEventDispatchThread()

        override fun owner(): Any = UserActions.ownerOf(UserActions.callingExtension())

        override suspend fun search(request: Request, search: WebPageSearch, requestCallBack: (Request) -> Boolean): Pair<Request?, List<Request>> {
            val engine = engine() ?: return null to emptyList()
            return PageSearch(request, search, requestCallBack).run(engine)
        }
    }
}

/** Opens the page of a WebViewResolver and waits until it asks for the address that is looked for */
internal class PageSearch(private val request: Request, private val search: WebPageSearch, private val requestCallBack: (Request) -> Boolean) : PageEvents {
    private val done = CompletableDeferred<Unit>()
    private val others = CopyOnWriteArrayList<Request>()

    @Volatile
    private var found: Request? = null

    @Volatile
    private var page: WebPage? = null

    suspend fun run(engine: WebEngine): Pair<Request?, List<Request>> {
        val url = request.url.toString()
        val finished = withTimeoutOrNull(search.timeout) {
            WebPages.withPage(engine, PageOptions(search.userAgent, loadPictures = false, owner = search.owner as? String ?: ""), this@PageSearch) {
                page = it
                it.load(url, request.headers.toMap())
                done.await()
            }
        }
        AppLog.log("Web page: ${request.url.host} ${if (found != null) "gave the address" else if (finished == null) "timed out" else "gave ${others.size} addresses"}")
        engine.knownUserAgent().ifEmpty { null }?.let { WebViewResolver.webViewUserAgent = it }
        return found to others.toList()
    }

    override fun onRequest(request: PageRequest): PageAnswer {
        if (done.isCompleted) return PageAnswer.Block
        runScript()
        if (search.interceptUrl.containsMatchIn(request.url)) {
            val result = toRequest(request) ?: return PageAnswer.Block
            call(result)
            found = result
            done.complete(Unit)
            return PageAnswer.Block
        }
        if (search.additionalUrls.any { it.containsMatchIn(request.url) }) {
            toRequest(request)?.let {
                others += it
                if (call(it)) done.complete(Unit)
            }
        }
        return PageAnswer.Load
    }

    // A page that asks for nothing after it is there gives the script a chance too
    override fun onFinished(url: String, title: String) = runScript()

    override fun onGone() {
        done.complete(Unit)
    }

    private fun runScript() {
        val script = search.script ?: return
        page?.evaluate(script) { result ->
            // On the UI thread, like on Android
            SwingUtilities.invokeLater { runCatching { search.scriptCallback?.invoke(result) }.onFailure { logError(it) } }
        }
    }

    private fun call(request: Request): Boolean = runCatching { requestCallBack(request) }.onFailure { logError(it) }.getOrDefault(false)

    private fun toRequest(request: PageRequest): Request? =
        runCatching { requestCreator(request.method, request.url, request.headers) }.onFailure { logError(it) }.getOrNull()
}
