package com.lagradost.cloudstream3.network

import com.lagradost.cloudstream3.InternalAPI
import okhttp3.Request

/** What a [WebViewResolver] looks for in the page it opens, see its parameters */
@InternalAPI
class WebPageSearch(
    val interceptUrl: Regex,
    val additionalUrls: List<Regex>,
    val userAgent: String?,
    val script: String?,
    val scriptCallback: ((String) -> Unit)?,
    val timeout: Long,
)

/** Opens web pages for [WebViewResolver]. The library has no browser of its own, the desktop app fills this in. */
@InternalAPI
interface WebPageHook {
    /** The user agent the browser sends by itself, null if there is no browser. May take a moment the first time. */
    fun userAgent(): String?

    /** If the calling thread draws the app and must not wait */
    fun isUiThread(): Boolean

    /** Same result as [WebViewResolver.resolveUsingWebView], nothing found if there is no browser */
    suspend fun search(request: Request, search: WebPageSearch, requestCallBack: (Request) -> Boolean): Pair<Request?, List<Request>>

    @InternalAPI
    companion object {
        @Volatile
        var current: WebPageHook? = null
    }
}
