@file:Suppress("unused", "UNUSED_PARAMETER", "PropertyName")

package android.webkit

/**
 * Only the user agent changes anything. Scripts and page storage are always on, and access to files and other windows
 * is always off, whatever is set here.
 */
abstract class WebSettings {
    abstract fun getUserAgentString(): String?
    abstract fun setUserAgentString(ua: String?)

    private var javaScript = false
    private var domStorage = false
    private var database = false
    private var cache = LOAD_DEFAULT
    private var mixedContent = MIXED_CONTENT_NEVER_ALLOW
    private var loadsImages = true
    private var blocksImages = false
    private var blocksNetwork = false
    private var needsGesture = true
    private var overview = false
    private var wide = false
    private var zoom = true
    private var builtInZoom = false
    private var zoomControls = true
    private var textZoom = 100
    private var encoding: String? = "UTF-8"

    open fun getJavaScriptEnabled(): Boolean = javaScript
    open fun setJavaScriptEnabled(flag: Boolean) {
        javaScript = flag
    }

    open fun getDomStorageEnabled(): Boolean = domStorage
    open fun setDomStorageEnabled(flag: Boolean) {
        domStorage = flag
    }

    open fun getDatabaseEnabled(): Boolean = database
    open fun setDatabaseEnabled(flag: Boolean) {
        database = flag
    }

    open fun getCacheMode(): Int = cache
    open fun setCacheMode(mode: Int) {
        cache = mode
    }

    open fun getMixedContentMode(): Int = mixedContent
    open fun setMixedContentMode(mode: Int) {
        mixedContent = mode
    }

    open fun getLoadsImagesAutomatically(): Boolean = loadsImages
    open fun setLoadsImagesAutomatically(flag: Boolean) {
        loadsImages = flag
    }

    open fun getBlockNetworkImage(): Boolean = blocksImages
    open fun setBlockNetworkImage(flag: Boolean) {
        blocksImages = flag
    }

    open fun getBlockNetworkLoads(): Boolean = blocksNetwork
    open fun setBlockNetworkLoads(flag: Boolean) {
        blocksNetwork = flag
    }

    open fun getMediaPlaybackRequiresUserGesture(): Boolean = needsGesture
    open fun setMediaPlaybackRequiresUserGesture(require: Boolean) {
        needsGesture = require
    }

    open fun getLoadWithOverviewMode(): Boolean = overview
    open fun setLoadWithOverviewMode(overview: Boolean) {
        this.overview = overview
    }

    open fun getUseWideViewPort(): Boolean = wide
    open fun setUseWideViewPort(use: Boolean) {
        wide = use
    }

    open fun supportZoom(): Boolean = zoom
    open fun setSupportZoom(support: Boolean) {
        zoom = support
    }

    open fun getBuiltInZoomControls(): Boolean = builtInZoom
    open fun setBuiltInZoomControls(enabled: Boolean) {
        builtInZoom = enabled
    }

    open fun getDisplayZoomControls(): Boolean = zoomControls
    open fun setDisplayZoomControls(enabled: Boolean) {
        zoomControls = enabled
    }

    open fun getTextZoom(): Int = textZoom
    open fun setTextZoom(textZoom: Int) {
        this.textZoom = textZoom
    }

    open fun getDefaultTextEncodingName(): String? = encoding
    open fun setDefaultTextEncodingName(encoding: String?) {
        this.encoding = encoding
    }

    open fun getJavaScriptCanOpenWindowsAutomatically(): Boolean = false
    open fun setJavaScriptCanOpenWindowsAutomatically(flag: Boolean) = Unit
    open fun supportMultipleWindows(): Boolean = false
    open fun setSupportMultipleWindows(support: Boolean) = Unit
    open fun getAllowFileAccess(): Boolean = false
    open fun setAllowFileAccess(allow: Boolean) = Unit
    open fun getAllowContentAccess(): Boolean = false
    open fun setAllowContentAccess(allow: Boolean) = Unit
    open fun getAllowFileAccessFromFileURLs(): Boolean = false
    open fun setAllowFileAccessFromFileURLs(flag: Boolean) = Unit
    open fun getAllowUniversalAccessFromFileURLs(): Boolean = false
    open fun setAllowUniversalAccessFromFileURLs(flag: Boolean) = Unit
    open fun setGeolocationEnabled(flag: Boolean) = Unit
    open fun getSafeBrowsingEnabled(): Boolean = true
    open fun setSafeBrowsingEnabled(enabled: Boolean) = Unit
    open fun setNeedInitialFocus(flag: Boolean) = Unit
    open fun setSaveFormData(save: Boolean) = Unit
    open fun setSavePassword(save: Boolean) = Unit
    open fun setOffscreenPreRaster(enabled: Boolean) = Unit
    open fun setRenderPriority(priority: RenderPriority?) = Unit
    open fun setLayoutAlgorithm(l: LayoutAlgorithm?) = Unit

    enum class RenderPriority { NORMAL, HIGH, LOW }
    enum class LayoutAlgorithm { NORMAL, SINGLE_COLUMN, NARROW_COLUMNS, TEXT_AUTOSIZING }

    companion object {
        const val LOAD_DEFAULT = -1
        const val LOAD_CACHE_ELSE_NETWORK = 1
        const val LOAD_NO_CACHE = 2
        const val LOAD_CACHE_ONLY = 3
        const val MIXED_CONTENT_ALWAYS_ALLOW = 0
        const val MIXED_CONTENT_NEVER_ALLOW = 1
        const val MIXED_CONTENT_COMPATIBILITY_MODE = 2

        /** The browser's own, empty as long as that is not known */
        @JvmStatic
        fun getDefaultUserAgent(context: android.content.Context?): String = com.lagradost.cloudstream3.network.WebViewResolver.getWebViewUserAgent().orEmpty()
    }
}
