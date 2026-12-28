package com.lagradost.cloudstream4.desktop.web

/** A request a page makes */
internal data class PageRequest(
    val url: String,
    val method: String,
    val headers: Map<String, String>,
    val isMainFrame: Boolean,
    val isRedirect: Boolean = false,
    val hasGesture: Boolean = false,
)

internal sealed interface PageAnswer {
    data object Load : PageAnswer
    data object Block : PageAnswer
    class Content(
        val mimeType: String?, val charset: String?, val status: Int, val reason: String?,
        val headers: Map<String, String>, val body: ByteArray,
    ) : PageAnswer
}

internal data class PageCookie(
    val name: String, val value: String, val domain: String, val path: String = "/",
    val secure: Boolean = false, val httpOnly: Boolean = false,
)

/** An object of the app the page can call by [name], with if each of its methods returns something */
internal class Bridge(val name: String, val methods: Map<String, Boolean>)

/** What happens in a page. Never called on a thread that draws, so it may block */
internal interface PageEvents {
    /**
     * Before the page loads something. macOS only tells about requests, there the answer counts for pages and frames
     * and not for what they load.
     */
    fun onRequest(request: PageRequest): PageAnswer = PageAnswer.Load

    /** The page itself wants to go to another address, false to keep it where it is */
    fun mayNavigate(request: PageRequest): Boolean = true
    fun onStarted(url: String) {}
    fun onFinished(url: String, title: String) {}
    fun onFailed(url: String, message: String) {}

    /** The page called a method of a [Bridge] */
    fun onCall(name: String, method: String, arguments: List<Any?>): Any? = null

    /** The page is gone without the app having closed it: the person closed its window, or the browser stopped */
    fun onGone() {}
}

/** How a page is opened */
internal class PageOptions(
    /** Sent instead of the browser's own when an extension asks for it */
    val userAgent: String? = null,
    /** Pictures, fonts and videos are of no use in a hidden page that is only searched for an address */
    val loadPictures: Boolean = true,
    /** Shown to the person in a window with these texts, hidden without */
    val window: WindowTexts? = null,
    /** The extension it is for, pages only see the cookies of their own, see [UserActions.ownerOf] */
    val owner: String = "",
)

internal class WindowTexts(val title: String, val explanation: String, val cancel: String)

/** A page of its own, without access to anything of the app. None of this waits for the browser unless it suspends */
internal interface WebPage {
    fun load(url: String, headers: Map<String, String> = emptyMap())
    fun loadHtml(html: String, baseUrl: String?)

    /** [onResult] gets the value as JSON, "null" if there is none */
    fun evaluate(script: String, onResult: (String) -> Unit = {})
    fun setUserAgent(userAgent: String?)

    /** For the pages loaded after this */
    fun addBridge(bridge: Bridge)
    fun stop()
    fun reload()
    fun goBack()
    fun goForward()
    suspend fun cookies(): List<PageCookie>

    /** The user agent this page sends when no other was asked for */
    suspend fun userAgent(): String
    fun close()
}

internal interface WebEngine {
    val name: String

    /** The real one, may start the browser to ask */
    fun userAgent(): String

    /** What is known of it without waiting */
    fun knownUserAgent(): String
    fun open(options: PageOptions, events: PageEvents): WebPage

    /** Cookies of every page opened for [owner] since the app started, they are never written to the disk */
    suspend fun cookies(owner: String): List<PageCookie>
    suspend fun setCookie(owner: String, cookie: PageCookie)

    /** All cookies of [owner], or those [which] is true for */
    suspend fun removeCookies(owner: String, which: (PageCookie) -> Boolean = { true })

    /** Everything pages of all owners left */
    suspend fun forgetAll()

    /** Ends every process */
    fun shutdown()
}
