package com.lagradost.cloudstream4.desktop.sync

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.security.MessageDigest
import java.util.Base64
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** A small WebDAV storage on the loopback address, with what goes wrong in real ones. Files are by their whole path. */
class FakeDav : AutoCloseable {
    class Stored(val bytes: ByteArray, val etag: String)

    /** What happens to a request in place of what should */
    sealed interface Trouble {
        /** Hangs up before anything was done */
        data object CutBefore : Trouble
        /** Hangs up after it was done */
        data object CutAfter : Trouble
        /** Half of a file arrives and is kept */
        data object HalfWritten : Trouble
        class Answer(val status: Int, vararg val headers: Pair<String, String>) : Trouble
    }

    class Request(val method: String, val path: String, val authorization: String?, val status: AtomicInteger = AtomicInteger())

    val files: MutableMap<String, Stored> = Collections.synchronizedMap(LinkedHashMap())
    val folders: MutableSet<String> = Collections.synchronizedSet(linkedSetOf("/dav/me"))
    val requests: MutableList<Request> = Collections.synchronizedList(ArrayList())

    var user = "me@example.org"
    var password = "app pässword"
    /** Works as well, storages have one for each app */
    var otherPassword: String? = null
    var digest: String? = null
    var quota = Long.MAX_VALUE
    var etags = "strong"
    var conditions = true
    @Volatile
    var trouble: (method: String, path: String) -> Trouble? = { _, _ -> null }

    private val tags = AtomicInteger()
    private val nonce = "bm9uY2U="
    private val pool = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        executor = pool
        createContext("/") { exchange -> exchange.use { runCatching { handle(it) } } }
        start()
    }
    val port: Int get() = server.address.port
    val origin get() = "http://127.0.0.1:$port"
    val address get() = "$origin/dav/me"

    fun put(path: String, bytes: ByteArray) {
        files[path] = Stored(bytes, "\"${tags.incrementAndGet()}\"")
    }

    /** What the sync put there, by name */
    fun synced(): Map<String, ByteArray> = synchronized(files) { files.filterKeys { "/sync-data/" in it }.entries.associate { it.key.substringAfterLast('/') to it.value.bytes } }
    fun path(name: String) = "/dav/me/sync-data/$name"

    private fun HttpExchange.answer(status: Int, body: ByteArray = ByteArray(0), vararg headers: Pair<String, String>) {
        headers.forEach { (name, value) -> responseHeaders.add(name, value) }
        requests.lastOrNull { it.path == requestURI.path && it.method == requestMethod }?.status?.set(status)
        sendResponseHeaders(status, if (body.isEmpty()) -1 else body.size.toLong())
        if (body.isNotEmpty()) responseBody.write(body)
    }

    private fun handle(exchange: HttpExchange) {
        val method = exchange.requestMethod
        val path = exchange.requestURI.path.trimEnd('/')
        val body = exchange.requestBody.readBytes()
        val authorization = exchange.requestHeaders.getFirst("Authorization")
        requests += Request(method, path, authorization)
        if (!isAllowed(method, exchange.requestURI, authorization)) {
            val challenge = digest?.let { """Digest realm="files", nonce="$nonce", qop="auth", algorithm=$it, opaque="x"""" } ?: """Basic realm="files", charset="UTF-8""""
            return exchange.answer(401, headers = arrayOf("WWW-Authenticate" to challenge))
        }
        when (val trouble = trouble(method, path)) {
            null -> {}
            Trouble.CutBefore -> return
            Trouble.CutAfter -> {
                act(method, path, body, exchange) { _, _, _ -> }
                return
            }
            Trouble.HalfWritten -> {
                put(path, body.copyOf(body.size / 2))
                return
            }
            is Trouble.Answer -> return exchange.answer(trouble.status, headers = trouble.headers.toList().toTypedArray())
        }
        act(method, path, body, exchange) { status, bytes, headers -> exchange.answer(status, bytes, *headers) }
    }

    private fun act(method: String, path: String, body: ByteArray, exchange: HttpExchange, answer: (Int, ByteArray, Array<Pair<String, String>>) -> Unit) {
        fun answer(status: Int, bytes: ByteArray = ByteArray(0), vararg headers: Pair<String, String>) = answer(status, bytes, arrayOf(*headers))
        val parent = path.substringBeforeLast('/')
        val file = files[path]
        when (method) {
            "PROPFIND" -> {
                if (path !in folders) return answer(404)
                val inside = if (exchange.requestHeaders.getFirst("Depth") == "0") emptyList() else synchronized(files) { files.keys.filter { it.substringBeforeLast('/') == path } } + folders.filter { it != path && it.substringBeforeLast('/') == path }
                answer(207, listing(listOf(path) + inside).toByteArray(), "Content-Type" to "application/xml")
            }
            "MKCOL" -> when {
                path in folders -> answer(405)
                parent !in folders -> answer(409)
                else -> answer(201).also { folders += path }
            }
            "GET" -> if (file == null) answer(404) else answer(200, file.bytes)
            "DELETE" -> if (files.remove(path) == null) answer(404) else answer(204)
            "PUT" -> {
                val match = exchange.requestHeaders.getFirst("If-Match")
                val none = exchange.requestHeaders.getFirst("If-None-Match")
                val used = synchronized(files) { files.filterKeys { it != path }.values.sumOf { it.bytes.size.toLong() } }
                when {
                    parent !in folders -> answer(409)
                    conditions && ((match != null && match != file?.etag) || (none == "*" && file != null)) -> answer(412)
                    used + body.size > quota -> answer(507)
                    else -> {
                        put(path, body)
                        if (etags == "strong") answer(if (file == null) 201 else 204, headers = arrayOf("ETag" to files.getValue(path).etag)) else answer(204)
                    }
                }
            }
            else -> answer(501)
        }
    }

    private fun listing(paths: List<String>) = buildString {
        append("""<?xml version="1.0"?><d:multistatus xmlns:d="DAV:" xmlns:s="http://sabredav.org/ns">""")
        paths.forEach { path ->
            val file = files[path]
            append("<d:response><d:href>${URI(null, null, path + if (file == null) "/" else "", null).rawPath}</d:href><d:propstat><d:prop>")
            if (file == null) append("<d:resourcetype><d:collection/></d:resourcetype>") else {
                append("<d:resourcetype/><d:getcontentlength>${file.bytes.size}</d:getcontentlength><d:getlastmodified>${file.etag.trim('"')}</d:getlastmodified>")
                if (etags != "none") append("<d:getetag>${if (etags == "weak") "W/" else ""}${file.etag.replace("\"", "&quot;")}</d:getetag>")
            }
            if (quota != Long.MAX_VALUE) append("<d:quota-available-bytes>${quota - synchronized(files) { files.values.sumOf { it.bytes.size } }}</d:quota-available-bytes>")
            append("</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>")
            append("<d:propstat><d:prop><s:other/><d:getetag/></d:prop><d:status>HTTP/1.1 404 Not Found</d:status></d:propstat></d:response>")
        }
        append("</d:multistatus>")
    }

    private fun isAllowed(method: String, uri: URI, authorization: String?): Boolean {
        val algorithm = digest ?: return listOfNotNull(password, otherPassword).any { authorization == "Basic " + Base64.getEncoder().encodeToString("$user:$it".toByteArray()) }
        if (authorization?.startsWith("Digest ") != true) return false
        val given = Regex("""(\w+)=(?:"((?:[^"\\]|\\.)*)"|([^,\s]+))""").findAll(authorization).associate { it.groupValues[1] to it.groupValues[2].ifEmpty { it.groupValues[3] } }
        fun hash(text: String) = MessageDigest.getInstance(if (algorithm == "MD5") "MD5" else "SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
        val expected = hash("${hash("$user:files:$password")}:$nonce:${given["nc"]}:${given["cnonce"]}:auth:${hash("$method:${uri.rawPath}")}")
        return given["uri"] == uri.rawPath && given["nonce"] == nonce && given["username"] == user && given["response"] == expected
    }

    override fun close() {
        server.stop(0)
        pool.shutdownNow()
    }
}
