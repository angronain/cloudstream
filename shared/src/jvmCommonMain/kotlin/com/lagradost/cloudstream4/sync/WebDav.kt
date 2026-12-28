package com.lagradost.cloudstream4.sync

import okhttp3.Challenge
import okhttp3.ConnectionPool
import okhttp3.Credentials
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.IOException
import java.io.StringReader
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.security.MessageDigest
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLPeerUnverifiedException
import javax.xml.parsers.DocumentBuilderFactory

/** Why the storage could not be used, both apps say it in their own words */
enum class StorageFailure {
    /** No network, or the server does not answer */
    Unreachable,
    /** The server is not who it says, or something in between answers for it */
    Certificate,
    /** Not https, and not in the home network or not allowed there */
    NotSecure,
    /** The server sends on to another one, which must not get the password */
    Elsewhere,
    Password,
    /** Not allowed to do this there */
    Refused,
    NotFound,
    /** Something answers, but it is no WebDAV storage */
    NotStorage,
    /** Too many requests, locked or down for maintenance */
    Busy,
    Full,
    /** Someone else changed the file first */
    Changed,
    /** This device's clock is off by days, its changes would win or lose against all others */
    Clock,
    /** A file is from a newer version of the app */
    OldApp,
    /** The code of the library was replaced on another computer */
    Moved,
    /** No computer has a library with this code there */
    NoLibrary,
    /** There is a library already, and no code for it was given */
    Taken,
    /** This device was removed on the computer */
    Removed,
    Broken,
}

/** [detail] is a host or a status code, never anything secret */
class StorageException(val failure: StorageFailure, val detail: String? = null, val retryAfterMs: Long? = null, cause: Throwable? = null) :
    IOException(listOfNotNull(failure.name, detail).joinToString(" "), cause)

class StorageLogin(val user: String, val password: String) {
    override fun toString() = "StorageLogin"
}

/** A file in a folder of the storage. [mark] changes whenever the file does. */
class DavFile(val name: String, val folder: Boolean, val etag: String?, modified: String?, size: String?) {
    val mark: String = etag ?: "$modified|$size"

    /** Weak tags must not be used to compare before writing (RFC 9110, 13.1.1) */
    val strongEtag: String? get() = etag?.takeIf { it.startsWith('"') }
}

/**
 * As much of WebDAV (RFC 4918) as the sync needs, below [address]. The password is only ever sent to the server in the
 * address, over https, and not before that server asks for it. Plain http is for addresses in the home network, when the
 * user [allowed it][allowHttp].
 */
class WebDav(address: String, private val login: StorageLogin?, private val allowHttp: Boolean = false, private val now: () -> Long = System::currentTimeMillis) {
    val base: HttpUrl = parse(address) ?: throw StorageException(StorageFailure.NotFound)

    /** What the server's clock was ahead of this device's at the last answer, null if it did not say */
    var clockAhead: Long? = null
        private set

    private var challenge: Challenge? = null
    private var nonceCount = 0

    private fun url(name: String): HttpUrl = if (name.isEmpty()) base else base.newBuilder().addPathSegment(name).build()

    /** The files in the folder, null if there is no such folder */
    fun list(): List<DavFile>? = request("PROPFIND", base, LIST, mapOf("Depth" to "1")) { response ->
        if (response.code == 404) return@request null
        // Where a redirect led to, not where it started
        val own = response.request.url.pathSegments.filter { it.isNotEmpty() }
        multistatus(response).mapNotNull { (href, properties) ->
            val path = base.resolve(href)?.pathSegments?.filter { it.isNotEmpty() } ?: return@mapNotNull null
            if (path.size != own.size + 1) return@mapNotNull null
            DavFile(path.last(), properties["resourcetype"] == COLLECTION, properties["getetag"], properties["getlastmodified"], properties["getcontentlength"])
        }
    }

    /** Free space in bytes, null if the server does not say or there is no limit */
    fun space(): Long? = request("PROPFIND", base, SPACE, mapOf("Depth" to "0")) { response ->
        if (response.code == 404) null else multistatus(response).firstOrNull()?.second?.get("quota-available-bytes")?.toLongOrNull()?.takeIf { it >= 0 }
    }

    /** Where the server says the user is, see RFC 5397 */
    internal fun principal(): String? = request("PROPFIND", base, PRINCIPAL, mapOf("Depth" to "0")) { response ->
        if (response.code != 207) null else multistatus(response).firstOrNull()?.second?.get("current-user-principal")
    }

    /** Null if there is no such file */
    fun get(name: String): ByteArray? = request("GET", url(name)) { response ->
        if (response.code == 404) return@request null
        check(response)
        response.bytes(MAX_FILE)
    }

    /**
     * Writes a file, only if it still is the one with [etag], or if there is none when that is null. Fails with
     * [StorageFailure.Changed] otherwise. [always] is for servers that have no tags to compare.
     */
    fun put(name: String, bytes: ByteArray, etag: String?, always: Boolean = false): String? {
        val condition = when {
            etag != null -> mapOf("If-Match" to etag)
            always -> emptyMap()
            else -> mapOf("If-None-Match" to "*")
        }
        return request("PUT", url(name), bytes, condition) { response ->
            check(response)
            response.header("ETag") ?: response.header("OC-ETag")
        }
    }

    fun delete(name: String) = request("DELETE", url(name)) { response -> if (response.code != 404) check(response) }

    /** Makes the folder itself, the one it is in has to be there */
    fun makeFolder() = request("MKCOL", base) { response ->
        when (response.code) {
            // It is there already
            405 -> Unit
            404, 409 -> throw StorageException(StorageFailure.NotFound)
            else -> check(response)
        }
    }

    /** Sends a request, again with the password if the server wants one, and follows it to other places on the same server */
    internal fun <T> request(method: String, to: HttpUrl, body: ByteArray? = null, headers: Map<String, String> = emptyMap(), use: (Response) -> T): T {
        var url = to
        var asked = 0
        var moved = 0
        while (true) {
            val response = send(method, url, body, headers)
            response.use {
                when (response.code) {
                    401 -> {
                        val next = challengeOf(response, url)
                        val known = challenge
                        // A Digest number that is too old is not a wrong password
                        val stale = next?.authParams?.get("stale").equals("true", ignoreCase = true)
                        // Wrong ones are not tried twice, some storages lock the account after a few
                        val sent = known != null && (asked > 0 || known.scheme.equals("Basic", ignoreCase = true))
                        if (login == null || (sent && !(stale && asked == 1))) throw StorageException(StorageFailure.Password)
                        challenge = next ?: throw StorageException(StorageFailure.Refused, "HTTP 401")
                        nonceCount = 0
                        asked++
                    }

                    301, 302, 303, 307, 308 -> {
                        val target = response.header("Location")?.let(url::resolve) ?: throw StorageException(StorageFailure.Broken, "HTTP ${response.code}")
                        if (++moved > MAX_REDIRECTS) throw StorageException(StorageFailure.Broken, "HTTP ${response.code}")
                        val upgrade = !url.isHttps && target.isHttps && url.port == 80 && target.port == 443
                        val same = target.host == url.host && ((target.port == url.port && target.isHttps == url.isHttps) || upgrade)
                        if (!same) throw StorageException(StorageFailure.Elsewhere, target.origin)
                        url = target
                    }

                    else -> return use(response)
                }
            }
        }
    }

    private fun send(method: String, url: HttpUrl, body: ByteArray?, headers: Map<String, String>): Response {
        val client = if (url.isHttps) https else {
            if (!allowHttp || url.isElsewhere()) throw StorageException(StorageFailure.NotSecure)
            http
        }
        val request = Request.Builder().url(url).apply {
            headers.forEach { (name, value) -> header(name, value) }
            header("User-Agent", USER_AGENT)
            // Some servers change the tag of what they compress
            header("Accept-Encoding", "identity")
            authorization(method, url)?.let { header("Authorization", it) }
            method(method, body?.toRequestBody() ?: if (method == "POST" || method == "PUT") ByteArray(0).toRequestBody() else null)
            if (method == "PROPFIND") header("Content-Type", "application/xml; charset=utf-8")
        }.build()
        val sent = now()
        try {
            val response = client.newCall(request).execute()
            // In whole seconds, so half of one is right on average
            clockAhead = response.headers.getDate("Date")?.let { it.time + 500 - (sent + now()) / 2 }
            return response
        } catch (e: IOException) {
            throw failure(e)
        }
    }

    /** What to answer the server with. Over https the password itself is fine, elsewhere it is rather not sent. */
    private fun challengeOf(response: Response, url: HttpUrl): Challenge? {
        val all = response.challenges()
        val basic = all.firstOrNull { it.scheme.equals("Basic", ignoreCase = true) }
        val digest = all.filter { it.scheme.equals("Digest", ignoreCase = true) && DigestLogin.isKnown(it) }
            .maxByOrNull { it.authParams["algorithm"]?.startsWith("SHA-256", ignoreCase = true) == true }
        return if (url.isHttps) basic ?: digest else digest ?: basic
    }

    private fun authorization(method: String, url: HttpUrl): String? {
        val login = login ?: return null
        val challenge = challenge ?: return null
        if (challenge.scheme.equals("Basic", ignoreCase = true)) return Credentials.basic(login.user, login.password, Charsets.UTF_8)
        val path = url.encodedPath + (url.encodedQuery?.let { "?$it" } ?: "")
        return DigestLogin.answer(challenge, login, method, path, ++nonceCount)
    }

    companion object {
        private const val USER_AGENT = "CloudStream"
        private const val MAX_REDIRECTS = 4
        private const val MAX_FILE = 16 * 1024 * 1024L
        private const val MAX_LISTING = 8 * 1024 * 1024L
        private const val COLLECTION = "collection"

        private fun propfind(vararg names: String) =
            ("""<?xml version="1.0" encoding="utf-8"?><propfind xmlns="DAV:"><prop>""" + names.joinToString("") { "<$it/>" } + "</prop></propfind>").toByteArray()

        private val LIST = propfind("resourcetype", "getetag", "getlastmodified", "getcontentlength")
        private val SPACE = propfind("quota-available-bytes")
        private val PRINCIPAL = propfind("current-user-principal")

        /** On its own: the app's other client accepts any certificate, keeps cookies and may look up names elsewhere */
        private val https: OkHttpClient by lazy {
            OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
                .connectTimeout(10, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).writeTimeout(30, TimeUnit.SECONDS).callTimeout(2, TimeUnit.MINUTES)
                .connectionPool(ConnectionPool(2, 20, TimeUnit.SECONDS))
                .build()
        }

        /** Only connects within the home network, whatever a name leads to */
        private val http: OkHttpClient by lazy {
            https.newBuilder().proxy(Proxy.NO_PROXY).dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    Dns.SYSTEM.lookup(hostname).filter { it.isHome }.ifEmpty { throw StorageException(StorageFailure.NotSecure) }
            }).build()
        }

        /** An address written as numbers is not looked up, so it is checked here */
        private fun HttpUrl.isElsewhere() = (':' in host || host.all { it.isDigit() || it == '.' }) && !InetAddress.getByName(host).isHome

        private val HttpUrl.origin: String get() = "$scheme://$host" + if (port == HttpUrl.defaultPort(scheme)) "" else ":$port"

        /** An address as people type it, https unless it says otherwise. Null if it is none. */
        fun parse(text: String): HttpUrl? {
            val trimmed = text.trim()
            val url = (if ("://" in trimmed) trimmed.replaceFirst(Regex("^dav(s?)://", RegexOption.IGNORE_CASE), "http$1://") else "https://$trimmed").toHttpUrlOrNull() ?: return null
            // A password in the address would end up wherever that is shown or saved
            return url.newBuilder().username("").password("").query(null).fragment(null).build()
        }

        private fun failure(e: IOException): StorageException {
            // With several addresses the first failure has those of the others in it
            val causes = (listOf<Throwable>(e) + e.suppressed).flatMap { one -> generateSequence(one) { it.cause }.take(10) }
            causes.filterIsInstance<StorageException>().firstOrNull()?.let { return it }
            val certificate = causes.any { it is CertificateException || it is CertPathValidatorException || it is SSLPeerUnverifiedException }
            return StorageException(if (certificate) StorageFailure.Certificate else StorageFailure.Unreachable, causes.firstOrNull { it is UnknownHostException }?.let { "DNS" }, cause = e)
        }

        internal fun check(response: Response) {
            val code = response.code
            if (code in 200..299) return
            val failure = when (code) {
                401 -> StorageFailure.Password
                404, 409, 410 -> StorageFailure.NotFound
                412 -> StorageFailure.Changed
                413, 507 -> StorageFailure.Full
                423, 429, 503 -> StorageFailure.Busy
                in 400..499, 501 -> StorageFailure.Refused
                else -> StorageFailure.Broken
            }
            throw StorageException(failure, "HTTP $code", retryAfter(response))
        }

        /** In seconds or as a date */
        private fun retryAfter(response: Response): Long? {
            val text = response.header("Retry-After") ?: return null
            text.trim().toLongOrNull()?.let { return it.coerceIn(0, MAX_WAIT_S) * 1000 }
            val until = response.headers.getDate("Retry-After")?.time ?: return null
            val from = response.headers.getDate("Date")?.time ?: return null
            return (until - from).coerceIn(0, MAX_WAIT_S * 1000)
        }

        private const val MAX_WAIT_S = 24 * 60 * 60L

        internal fun Response.bytes(limit: Long): ByteArray = try {
            val source = body.source()
            if (source.request(limit + 1)) throw StorageException(StorageFailure.Broken, "size")
            source.readByteArray()
        } catch (e: IOException) {
            throw failure(e)
        }

        /** The address of everything in the answer with the properties that were found */
        private fun multistatus(response: Response): List<Pair<String, Map<String, String>>> {
            if (response.code != 207) {
                if (response.code in listOf(405, 501) || response.isSuccessful) throw StorageException(StorageFailure.NotStorage, "HTTP ${response.code}")
                check(response)
            }
            val text = response.bytes(MAX_LISTING).toString(Charsets.UTF_8).removePrefix("\uFEFF")
            // Never in an answer of a storage, and the way to make a parser read other files
            if ("<!DOCTYPE" in text || "<!ENTITY" in text) throw StorageException(StorageFailure.NotStorage, "XML")
            val root = try {
                DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().run {
                    setErrorHandler(null)
                    parse(InputSource(StringReader(text)))
                }.documentElement
            } catch (e: Exception) {
                throw StorageException(StorageFailure.NotStorage, "XML", cause = e)
            }
            return root.children("response").mapNotNull { item ->
                val href = item.children("href").firstOrNull()?.textContent?.trim() ?: return@mapNotNull null
                val properties = HashMap<String, String>()
                item.children("propstat").filter { found -> found.children("status").firstOrNull()?.textContent.orEmpty().let { " 200" in it } }
                    .flatMap { it.children("prop") }.flatMap { it.children() }.forEach { property ->
                        properties[property.localName] = if (property.children(COLLECTION).isNotEmpty()) COLLECTION else property.textContent.trim()
                    }
                href to properties
            }
        }

        private fun Element.children(name: String? = null): List<Element> = (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }
            .filter { it.namespaceURI == "DAV:" && (name == null || it.localName == name) }
    }
}

/** Digest access authentication (RFC 7616): shows that the password is known without sending it */
internal object DigestLogin {
    fun isKnown(challenge: Challenge): Boolean {
        val qop = challenge.authParams["qop"]
        return algorithm(challenge) != null && challenge.authParams["nonce"] != null && (qop == null || qop.split(',').any { it.trim() == "auth" })
    }

    private fun algorithm(challenge: Challenge): String? = when ((challenge.authParams["algorithm"] ?: "MD5").uppercase().removeSuffix("-SESS")) {
        "MD5" -> "MD5"
        "SHA-256" -> "SHA-256"
        else -> null
    }

    fun answer(
        challenge: Challenge, login: StorageLogin, method: String, path: String, count: Int,
        clientNonce: String = SyncCrypto.hex(SyncCrypto.randomBytes(16)),
    ): String {
        val params = challenge.authParams
        val digest = algorithm(challenge) ?: throw StorageException(StorageFailure.Refused)
        fun hash(text: String) = SyncCrypto.hex(MessageDigest.getInstance(digest).digest(text.toByteArray()))
        val realm = params["realm"].orEmpty()
        val nonce = params["nonce"].orEmpty()
        val number = "%08x".format(count)
        var user = hash("${login.user}:$realm:${login.password}")
        if (params["algorithm"]?.endsWith("-sess", ignoreCase = true) == true) user = hash("$user:$nonce:$clientNonce")
        val request = hash("$method:$path")
        val qop = params["qop"] != null
        val response = if (qop) hash("$user:$nonce:$number:$clientNonce:auth:$request") else hash("$user:$nonce:$request")
        fun quoted(text: String) = "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        return "Digest " + listOfNotNull(
            "username=" + quoted(login.user), "realm=" + quoted(realm), "nonce=" + quoted(nonce), "uri=" + quoted(path), "response=\"$response\"",
            params["algorithm"]?.let { "algorithm=$it" }, params["opaque"]?.let { "opaque=" + quoted(it) },
            "qop=auth".takeIf { qop }, "nc=$number".takeIf { qop }, ("cnonce=\"$clientNonce\"").takeIf { qop || params["algorithm"]?.endsWith("-sess", ignoreCase = true) == true },
        ).joinToString(", ")
    }
}
