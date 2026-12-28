package com.lagradost.cloudstream4.desktop.sync

import com.lagradost.cloudstream4.sync.NextcloudLogin
import com.lagradost.cloudstream4.sync.StorageException
import com.lagradost.cloudstream4.sync.StorageFailure
import com.lagradost.cloudstream4.sync.StorageLogin
import com.lagradost.cloudstream4.sync.WebDav
import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WebDavTest {
    private val server = FakeDav()

    @After
    fun stop() = server.close()

    private fun dav(address: String = server.address, password: String = server.password, http: Boolean = true) = WebDav(address, StorageLogin(server.user, password), http)
    private fun failure(block: () -> Unit) = assertFailsWith<StorageException> { block() }

    @Test
    fun filesComeBackAsTheyWere() {
        for (digest in listOf(null, "MD5", "SHA-256")) {
            server.digest = digest
            val dav = dav("${server.address}/a folder $digest")
            assertNull(dav.list())
            dav.makeFolder()
            dav.makeFolder()
            assertEquals(emptyList(), dav.list())
            val first = assertNotNull(dav.put("one", byteArrayOf(1, 2), null))
            assertContentEquals(byteArrayOf(1, 2), dav.get("one"))
            assertEquals(listOf("one" to first), dav.list()!!.map { it.name to it.mark })
            // Written by someone else meanwhile, or not there anymore
            val second = assertNotNull(dav.put("one", byteArrayOf(3), first))
            assertEquals(StorageFailure.Changed, failure { dav.put("one", byteArrayOf(4), first) }.failure)
            assertEquals(StorageFailure.Changed, failure { dav.put("one", byteArrayOf(4), null) }.failure)
            assertContentEquals(byteArrayOf(3), dav.get("one"))
            dav.delete("one")
            dav.delete("one")
            assertNull(dav.get("one"))
            assertEquals(StorageFailure.Changed, failure { dav.put("one", byteArrayOf(4), second) }.failure)
        }
    }

    @Test
    fun thePasswordIsOnlySentWhenAsked() {
        dav().list()
        assertEquals(listOf(null, "Basic"), server.requests.map { it.authorization?.substringBefore(' ') })
        server.requests.clear()
        server.digest = "SHA-256"
        dav().list()
        assertTrue(server.requests.none { it.authorization?.startsWith("Basic") == true })
    }

    @Test
    fun aWrongPasswordIsTriedOnce() {
        for (digest in listOf(null, "MD5")) {
            server.digest = digest
            server.requests.clear()
            val dav = dav(password = "wrong")
            assertEquals(StorageFailure.Password, failure { dav.list() }.failure)
            assertEquals(1, server.requests.count { it.authorization != null })
        }
        // It worked and was taken back
        server.digest = null
        val dav = dav()
        dav.list()
        server.password = "another"
        server.requests.clear()
        assertEquals(StorageFailure.Password, failure { dav.list() }.failure)
        assertEquals(1, server.requests.size)
    }

    @Test
    fun whatServersSay() {
        fun answer(status: Int, vararg headers: Pair<String, String>): StorageException {
            server.trouble = { _, _ -> FakeDav.Trouble.Answer(status, *headers) }
            return failure { dav().list() }
        }
        assertEquals(StorageFailure.Busy, answer(423).failure)
        assertEquals(StorageFailure.Busy to 120_000L, answer(429, "Retry-After" to "120").let { it.failure to it.retryAfterMs })
        val later = java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME.format(java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC).plusSeconds(300))
        assertEquals(StorageFailure.Busy, answer(503, "Retry-After" to later).also { assertTrue(it.retryAfterMs!! in 290_000..310_000, "${it.retryAfterMs}") }.failure)
        // Nobody waits for a year
        assertEquals(24 * 3_600_000L, answer(429, "Retry-After" to "99999999999").retryAfterMs)
        assertEquals(StorageFailure.Full, answer(507).failure)
        assertEquals(StorageFailure.Refused, answer(403).failure)
        assertEquals(StorageFailure.NotStorage, answer(405).failure)
        assertEquals(StorageFailure.NotStorage, answer(200).failure)
        assertEquals(StorageFailure.Broken, answer(500).failure)
        server.trouble = { _, _ -> FakeDav.Trouble.CutBefore }
        assertEquals(StorageFailure.Unreachable, failure { dav().list() }.failure)
        server.trouble = { _, _ -> null }
        assertEquals(StorageFailure.NotFound, failure { dav("${server.address}/no/such").makeFolder() }.failure)
        val closed = ServerSocket(0).use { it.localPort }
        assertEquals(StorageFailure.Unreachable, failure { dav("http://127.0.0.1:$closed/").list() }.failure)
    }

    @Test
    fun redirectsStayOnTheServer() {
        FakeDav().use { other ->
            other.user = server.user
            other.password = server.password
            server.trouble = { _, path -> if (path == "/old") FakeDav.Trouble.Answer(301, "Location" to "/dav/me/") else null }
            assertEquals(emptyList(), dav("${server.origin}/old").list())
            for (status in listOf(301, 302, 307, 308)) {
                server.trouble = { _, _ -> FakeDav.Trouble.Answer(status, "Location" to other.address) }
                val e = failure { dav().list() }
                assertEquals(StorageFailure.Elsewhere to other.origin, e.failure to e.detail)
                assertEquals(StorageFailure.Elsewhere, failure { dav().put("x", byteArrayOf(1), null) }.failure)
            }
            assertEquals(emptyList(), other.requests.toList())
            server.trouble = { _, path -> FakeDav.Trouble.Answer(302, "Location" to path) }
            assertEquals(StorageFailure.Broken, failure { dav().list() }.failure)
        }
    }

    @Test
    fun plainHttpIsOnlyForHome() {
        assertEquals(StorageFailure.NotSecure, failure { dav(http = false).list() }.failure)
        // Addresses of others, none of them is connected to
        for (address in listOf("http://203.0.113.5/dav", "http://[2001:db8::1]/dav")) assertEquals(StorageFailure.NotSecure, failure { dav(address).list() }.failure, address)
        assertTrue(server.requests.isEmpty())
        assertEquals("https://cloud.example.org/dav", WebDav.parse(" cloud.example.org/dav ").toString())
        assertEquals("https://cloud.example.org/x", WebDav.parse("davs://me:secret@cloud.example.org/x?y#z").toString())
        assertNull(WebDav.parse("ftp://x"))
    }

    @Test
    fun strangeAnswersAreRefused() {
        val http = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        var body = ""
        http.createContext("/") { exchange ->
            exchange.requestBody.readBytes()
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(207, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        http.start()
        try {
            val dav = dav("http://127.0.0.1:${http.address.port}/dav")
            for (text in listOf("", "hello", "<a", """<!DOCTYPE x [<!ENTITY e SYSTEM "file:///etc/passwd">]><multistatus xmlns="DAV:"/>""")) {
                body = text
                assertEquals(StorageFailure.NotStorage, failure { dav.list() }.failure, text)
            }
            // Only what is right in the folder, by whole addresses too
            body = """<D:multistatus xmlns:D="DAV:"><D:response><D:href>http://127.0.0.1:${http.address.port}/dav/</D:href></D:response>
                <D:response><D:href>http://127.0.0.1:${http.address.port}/dav/a%20b</D:href><D:propstat><D:prop><D:getetag>"1"</D:getetag></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>
                <D:response><D:href>/dav/x/y</D:href></D:response><D:response><D:href>/other</D:href></D:response></D:multistatus>"""
            assertEquals(listOf("a b" to "\"1\""), dav.list()!!.map { it.name to it.etag })
        } finally {
            http.stop(0)
        }
    }

    @Test
    fun certificatesAreChecked() {
        val file = java.nio.file.Files.createTempDirectory("dav-keys").resolve("keys.p12").toFile()
        val tool = java.io.File(System.getProperty("java.home"), "bin/keytool")
        org.junit.Assume.assumeTrue(tool.exists())
        ProcessBuilder(tool.path, "-genkeypair", "-alias", "a", "-keyalg", "EC", "-storetype", "PKCS12", "-storepass", "changeit", "-dname", "CN=localhost", "-ext", "SAN=dns:localhost", "-keystore", file.path)
            .redirectErrorStream(true).start().also { it.inputStream.readBytes() }.waitFor()
        val keys = java.security.KeyStore.getInstance("PKCS12").apply { file.inputStream().use { load(it, "changeit".toCharArray()) } }
        val managers = javax.net.ssl.KeyManagerFactory.getInstance(javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, "changeit".toCharArray()) }
        val context = javax.net.ssl.SSLContext.getInstance("TLS").apply { init(managers.keyManagers, null, null) }
        val https = com.sun.net.httpserver.HttpsServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        https.httpsConfigurator = com.sun.net.httpserver.HttpsConfigurator(context)
        var requests = 0
        https.createContext("/") { requests++; it.sendResponseHeaders(500, -1) }
        https.start()
        try {
            assertEquals(StorageFailure.Certificate, failure { dav("https://localhost:${https.address.port}/dav").list() }.failure)
            assertEquals(0, requests)
        } finally {
            https.stop(0)
            file.parentFile.deleteRecursively()
        }
    }

    /** A Nextcloud as far as signing in goes, in front of the files */
    private class FakeNextcloud(val server: FakeDav) : AutoCloseable {
        var allowed = false
        var given = 0
        var elsewhere: String? = null
        val http = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        val origin get() = "http://127.0.0.1:${http.address.port}"

        init {
            http.createContext("/") { exchange ->
                val body = exchange.requestBody.readBytes().toString(Charsets.UTF_8)
                val path = exchange.requestURI.path
                val (status, text) = when {
                    path == "/cloud/index.php/login/v2" && exchange.requestMethod == "POST" ->
                        200 to """{"poll":{"token":"to+ken","endpoint":"${elsewhere ?: origin}/cloud/login/v2/poll"},"login":"$origin/cloud/login/v2/flow/abc"}"""
                    path == "/cloud/login/v2/poll" -> if (!allowed || body != "token=to%2Bken" || given > 0) 404 to "[]" else {
                        given++
                        200 to """{"server":"$origin/cloud","loginName":"me@example.org","appPassword":"${server.password}"}"""
                    }
                    path == "/cloud/remote.php/dav/" -> 207 to """<d:multistatus xmlns:d="DAV:"><d:response><d:href>/cloud/remote.php/dav/</d:href><d:propstat><d:prop>
                        <d:current-user-principal><d:href>/cloud/remote.php/dav/principals/users/user%20id/</d:href></d:current-user-principal></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>"""
                    else -> 404 to "{}"
                }
                val bytes = text.toByteArray()
                exchange.sendResponseHeaders(status, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            http.start()
        }

        override fun close() = http.stop(0)
    }

    @Test
    fun signsInToNextcloudInTheBrowser() = FakeNextcloud(server).use { cloud ->
        val login = NextcloudLogin.start("${cloud.origin}/cloud/index.php/apps/files", allowHttp = true)
        assertEquals("${cloud.origin}/cloud/login/v2/flow/abc", login.page)
        assertNull(login.poll())
        cloud.allowed = true
        val account = assertNotNull(login.poll())
        assertEquals("${cloud.origin}/cloud/remote.php/dav/files/user%20id", account.address)
        assertEquals("me@example.org" to server.password, account.user to account.password)
        // The one who gives out the password has to be who was asked
        cloud.elsewhere = "http://127.0.0.2:1"
        assertEquals(StorageFailure.Elsewhere, failure { NextcloudLogin.start("${cloud.origin}/cloud", allowHttp = true) }.failure)
        assertEquals(StorageFailure.NotStorage, failure { NextcloudLogin.start("${cloud.origin}/other", allowHttp = true) }.failure)
        assertEquals(StorageFailure.NotSecure, failure { NextcloudLogin.start("${cloud.origin}/cloud") }.failure)
    }
}
