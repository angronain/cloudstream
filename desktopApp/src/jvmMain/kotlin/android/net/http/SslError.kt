package android.net.http

/** Never made on desktop, where a page with a wrong certificate is not opened */
open class SslError internal constructor(private val url: String) {
    open fun getUrl(): String = url
    open fun getPrimaryError(): Int = 5
}
