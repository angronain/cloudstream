package com.lagradost.cloudstream4.sync

import kotlinx.serialization.Serializable
import okhttp3.HttpUrl

/**
 * Signing in to a Nextcloud in the browser (Login Flow v2): the user allows it there and the app gets a password of its
 * own, which can be taken back in Nextcloud's settings. Nobody has to make or type one.
 */
class NextcloudLogin private constructor(private val server: WebDav, private val endpoint: HttpUrl, private val token: String, /** To be opened in the browser */ val page: String) {
    @Serializable
    private data class Start(val poll: Poll, val login: String)

    @Serializable
    private data class Poll(val token: String, val endpoint: String)

    @Serializable
    private data class Result(val server: String, val loginName: String, val appPassword: String)

    /** [address] is of the user's files there */
    class Account(val address: String, val user: String, val password: String) {
        override fun toString() = "Account"
    }

    /** Null as long as the user did not allow it yet. Ask about once a second, for at most [LIFETIME_MS]. */
    fun poll(): Account? {
        val body = "token=" + java.net.URLEncoder.encode(token, "UTF-8")
        val result = server.request("POST", endpoint, body.toByteArray(), FORM) { response ->
            if (response.code == 404) return@request null
            WebDav.check(response)
            with(WebDav.Companion) { read<Result>(response.bytes(MAX_ANSWER)) }
        } ?: return null
        val address = WebDav.parse(result.server) ?: throw StorageException(StorageFailure.Broken)
        // The password was made by the server that was asked, another one has no business with it
        if (address.host != server.base.host) throw StorageException(StorageFailure.Elsewhere, address.host)
        val home = address.newBuilder().scheme(server.base.scheme).port(server.base.port).build().toString()
        fun files() = files(home, result.loginName, result.appPassword, !server.base.isHttps)
        // The password is only given out once, so nothing that goes wrong from here on may lose it
        val files = runCatching { files() }.recoverCatching { files() }.getOrElse { files(home, result.loginName) }
        return Account(files, result.loginName, result.appPassword)
    }

    companion object {
        const val LIFETIME_MS = 20 * 60_000L
        private const val MAX_ANSWER = 100_000L
        private val FORM = mapOf("Content-Type" to "application/x-www-form-urlencoded")

        private inline fun <reified T> read(bytes: ByteArray): T = try {
            decode<T>(bytes)
        } catch (_: SyncException) {
            throw StorageException(StorageFailure.NotStorage, "Nextcloud")
        }

        /** What people copy from the browser or from Nextcloud's settings, down to where Nextcloud itself is */
        private fun home(address: String): HttpUrl {
            val url = WebDav.parse(address) ?: throw StorageException(StorageFailure.NotFound)
            val parts = url.pathSegments.filter { it.isNotEmpty() }
            val own = parts.indexOfFirst { it in listOf("index.php", "remote.php", "apps", "login", "settings", "public.php", "ocs") }.let { if (it < 0) parts else parts.take(it) }
            return url.newBuilder().encodedPath("/").apply { own.forEach(::addPathSegment) }.build()
        }

        fun start(address: String, allowHttp: Boolean = false): NextcloudLogin {
            val home = home(address)
            val server = WebDav(home.toString(), null, allowHttp)
            val start = server.request("POST", home.newBuilder().addPathSegments("index.php/login/v2").build(), ByteArray(0)) { response ->
                if (response.code in listOf(404, 405)) throw StorageException(StorageFailure.NotStorage, "Nextcloud")
                WebDav.check(response)
                with(WebDav.Companion) { read<Start>(response.bytes(MAX_ANSWER)) }
            }
            fun own(text: String): HttpUrl {
                val url = WebDav.parse(text)
                if (url == null || url.host != home.host || (home.isHttps && !url.isHttps)) throw StorageException(StorageFailure.Elsewhere, url?.host)
                return url
            }
            own(start.login)
            return NextcloudLogin(server, own(start.poll.endpoint), start.poll.token, start.login)
        }

        /** The address of someone's files, which has their id in it. That can be another one than the name they sign in with. */
        fun files(address: String, user: String, password: String, allowHttp: Boolean = false): String {
            val dav = dav(address)
            val principal = WebDav(dav.toString(), StorageLogin(user, password), allowHttp).principal()?.let(dav::resolve)
            val id = principal?.pathSegments?.filter { it.isNotEmpty() }?.takeIf { it.size > 1 && it[it.size - 2] == "users" }?.last() ?: user
            return files(address, id)
        }

        private fun dav(address: String) = home(address).newBuilder().addPathSegments("remote.php/dav/").build()
        private fun files(address: String, id: String) = dav(address).newBuilder().addPathSegment("files").addPathSegment(id).build().toString()
    }
}
