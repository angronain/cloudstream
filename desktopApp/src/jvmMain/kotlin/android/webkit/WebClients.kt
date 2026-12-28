@file:Suppress("unused", "UNUSED_PARAMETER")

package android.webkit

import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.os.Handler
import java.io.InputStream

/** The methods of an object given to a page that the page may call */
@Retention(AnnotationRetention.RUNTIME)
@Target(AnnotationTarget.FUNCTION)
annotation class JavascriptInterface

interface ValueCallback<T> {
    fun onReceiveValue(value: T)
}

interface WebResourceRequest {
    fun getUrl(): Uri?
    fun isForMainFrame(): Boolean
    fun isRedirect(): Boolean
    fun hasGesture(): Boolean
    fun getMethod(): String?
    fun getRequestHeaders(): MutableMap<String, String>?
}

open class WebResourceResponse(private var mimeType: String?, private var encoding: String?, private var data: InputStream?) {
    private var status = 200
    private var reason: String? = "OK"
    private var headers: MutableMap<String, String>? = null

    constructor(
        mimeType: String?, encoding: String?, statusCode: Int, reasonPhrase: String, responseHeaders: MutableMap<String, String>?, data: InputStream?,
    ) : this(mimeType, encoding, data) {
        setStatusCodeAndReasonPhrase(statusCode, reasonPhrase)
        headers = responseHeaders
    }

    open fun getMimeType(): String? = mimeType
    open fun setMimeType(mimeType: String?) {
        this.mimeType = mimeType
    }

    open fun getEncoding(): String? = encoding
    open fun setEncoding(encoding: String?) {
        this.encoding = encoding
    }

    open fun getData(): InputStream? = data
    open fun setData(data: InputStream?) {
        this.data = data
    }

    open fun getStatusCode(): Int = status
    open fun getReasonPhrase(): String? = reason
    open fun setStatusCodeAndReasonPhrase(statusCode: Int, reasonPhrase: String) {
        status = statusCode
        reason = reasonPhrase
    }

    open fun getResponseHeaders(): MutableMap<String, String>? = headers
    open fun setResponseHeaders(headers: MutableMap<String, String>?) {
        this.headers = headers
    }
}

abstract class WebResourceError internal constructor() {
    abstract fun getErrorCode(): Int
    abstract fun getDescription(): CharSequence?
}

open class SslErrorHandler internal constructor() : Handler() {
    open fun proceed() = Unit
    open fun cancel() = Unit
}

open class ConsoleMessage(private val message: String?, private val sourceId: String?, private val lineNumber: Int, private val level: MessageLevel?) {
    enum class MessageLevel { TIP, LOG, WARNING, ERROR, DEBUG }

    open fun message(): String? = message
    open fun sourceId(): String? = sourceId
    open fun lineNumber(): Int = lineNumber
    open fun messageLevel(): MessageLevel? = level
}

open class JsResult internal constructor() {
    fun confirm() = Unit
    fun cancel() = Unit
}

open class JsPromptResult internal constructor() : JsResult() {
    open fun confirm(result: String?) = Unit
}

abstract class PermissionRequest {
    abstract fun getOrigin(): Uri?
    abstract fun getResources(): Array<String>?
    abstract fun grant(resources: Array<String>?)
    abstract fun deny()
}

/** Extensions extend this one. Certificate errors, log-ins and changes of size are never reported on desktop */
open class WebViewClient {
    @Deprecated("The one with a request is called first")
    open fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean = false

    @Suppress("DEPRECATION")
    open fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean =
        shouldOverrideUrlLoading(view, request?.getUrl()?.toString())

    open fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) = Unit
    open fun onPageFinished(view: WebView?, url: String?) = Unit
    open fun onLoadResource(view: WebView?, url: String?) = Unit
    open fun onPageCommitVisible(view: WebView?, url: String?) = Unit
    open fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) = Unit

    @Deprecated("The one with a request is called first")
    open fun shouldInterceptRequest(view: WebView?, url: String?): WebResourceResponse? = null

    @Suppress("DEPRECATION")
    open fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? =
        shouldInterceptRequest(view, request?.getUrl()?.toString())

    @Deprecated("The one with a request is called first")
    open fun onReceivedError(view: WebView?, errorCode: Int, description: String?, failingUrl: String?) = Unit

    @Suppress("DEPRECATION")
    open fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
        if (request?.isForMainFrame() == true) {
            onReceivedError(view, error?.getErrorCode() ?: ERROR_UNKNOWN, error?.getDescription()?.toString(), request.getUrl()?.toString())
        }
    }

    open fun onReceivedHttpError(view: WebView?, request: WebResourceRequest?, errorResponse: WebResourceResponse?) = Unit
    open fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
        handler?.cancel()
    }

    open fun onScaleChanged(view: WebView?, oldScale: Float, newScale: Float) = Unit

    companion object {
        const val ERROR_UNKNOWN = -1
        const val ERROR_HOST_LOOKUP = -2
        const val ERROR_CONNECT = -6
        const val ERROR_TIMEOUT = -8
    }
}

/** Only the progress and the title are reported. A page's questions are answered with no, and it opens no windows */
open class WebChromeClient {
    open fun onProgressChanged(view: WebView?, newProgress: Int) = Unit
    open fun onReceivedTitle(view: WebView?, title: String?) = Unit
    open fun onReceivedIcon(view: WebView?, icon: Bitmap?) = Unit
    open fun onCloseWindow(window: WebView?) = Unit
    open fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean = false
    open fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean = false
    open fun onJsPrompt(view: WebView?, url: String?, message: String?, defaultValue: String?, result: JsPromptResult?): Boolean = false
    open fun onJsBeforeUnload(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean = false
    open fun onPermissionRequest(request: PermissionRequest?) {
        request?.deny()
    }

    open fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean = false
    open fun onHideCustomView() = Unit
}
