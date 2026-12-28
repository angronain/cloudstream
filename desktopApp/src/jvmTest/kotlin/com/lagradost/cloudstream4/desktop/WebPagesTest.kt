package com.lagradost.cloudstream4.desktop

import android.webkit.JavascriptInterface
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.network.WebPageSearch
import com.lagradost.cloudstream4.desktop.data.OperatingSystem
import com.lagradost.cloudstream4.desktop.web.Bridge
import com.lagradost.cloudstream4.desktop.web.CheckRules
import com.lagradost.cloudstream4.desktop.web.ChromiumFinder
import com.lagradost.cloudstream4.desktop.web.PageAnswer
import com.lagradost.cloudstream4.desktop.web.PageCookie
import com.lagradost.cloudstream4.desktop.web.PageEvents
import com.lagradost.cloudstream4.desktop.web.PageOptions
import com.lagradost.cloudstream4.desktop.web.PageRequest
import com.lagradost.cloudstream4.desktop.web.PageSearch
import com.lagradost.cloudstream4.desktop.web.UserActions
import com.lagradost.cloudstream4.desktop.web.WebEngine
import com.lagradost.cloudstream4.desktop.web.WebPage
import com.lagradost.cloudstream4.desktop.web.WebRules
import com.lagradost.cloudstream4.desktop.web.callMethod
import com.lagradost.cloudstream4.desktop.web.exposedMethods
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WebPagesTest {
    @Test
    fun onlyWebsitesAreOpened() {
        assertTrue(WebRules.isWebsite("https://a.example/x"))
        assertTrue(WebRules.isWebsite("HTTP://a.example"))
        listOf("file:///etc/hosts", "javascript:alert(1)", "chrome://settings", "vlc://x", "https:", "https:///x", "").forEach { assertFalse(WebRules.isWebsite(it), it) }
    }

    @Test
    fun findsTheRealHost() {
        assertEquals("a.example", WebRules.host("https://A.example:8080/b.example?c"))
        assertEquals("b.example", WebRules.host("https://a.example@b.example/"))
        assertEquals("b.example", WebRules.host("https://a.example:80@b.example./"))
        assertEquals("[::1]", WebRules.host("http://[::1]:80/"))
        assertNull(WebRules.host("about:blank"))
    }

    @Test
    fun knowsThisComputerAndItsNetwork() {
        listOf("localhost", "127.0.0.1", "127.1", "10.0.0.2", "192.168.1.1", "172.16.0.1", "172.31.9.9", "169.254.1.1", "0.0.0.0", "[::1]", "tv.local", "2130706433")
            .forEach { assertTrue(WebRules.isLocal(it), it) }
        listOf("a.example", "172.32.0.1", "172.15.0.1", "193.168.1.1", "8.8.8.8", "localhost.example", "1.example").forEach { assertFalse(WebRules.isLocal(it), it) }
    }

    @Test
    fun contentRulesAreWhatMacOsTakes() {
        val rules = ObjectMapper().readTree(WebRules.contentRules(local = true, pictures = true))
        // It knows no "or"
        assertTrue(rules.none { "|" in it.path("trigger").path("url-filter").asText() })
        fun blocks(url: String) = rules.any { !it.path("trigger").has("resource-type") && Regex(it.path("trigger").path("url-filter").asText()).containsMatchIn(url) }
        listOf("http://127.0.0.1:80/", "http://localhost/", "ws://localhost:1/", "https://192.168.0.1/", "http://172.20.1.1/", "http://[::1]/", "http://tv.local/").forEach { assertTrue(blocks(it), it) }
        listOf("https://a.example/127.0.0.1", "https://localhost.example/", "https://172.40.1.1/", "https://a.example/?u=http://localhost/").forEach { assertFalse(blocks(it), it) }
        assertEquals(1, rules.count { it.path("trigger").has("resource-type") })
        assertEquals(1, ObjectMapper().readTree(WebRules.contentRules(local = false, pictures = true)).size())
    }

    @Test
    fun extensionsGetTheHeadersAndroidGivesThem() = assertEquals(
        mapOf("User-Agent" to "a", "Referer" to "b", "X-Key" to "c"),
        WebRules.extensionHeaders(mapOf("User-Agent" to "a", "Referer" to "b", "X-Key" to "c", "Accept-Encoding" to "gzip", "Sec-Fetch-Mode" to "cors", "cookie" to "d", "Range" to "bytes=0-")),
    )

    @Test
    fun cookiesOnlyGoWhereTheyBelong() {
        val cookies = listOf(
            PageCookie("host", "1", "a.example"), PageCookie("all", "2", ".a.example"), PageCookie("other", "3", ".b.example"),
            PageCookie("path", "4", "a.example", "/in"), PageCookie("safe", "5", "a.example", secure = true),
        )
        fun names(url: String) = WebRules.cookiesFor(url, cookies).map { it.name }
        assertEquals(listOf("host", "all", "safe"), names("https://a.example/"))
        assertEquals(listOf("host", "all"), names("http://a.example"))
        assertEquals(listOf("all"), names("https://www.a.example/in/x"))
        assertEquals(listOf("host", "all", "path", "safe"), names("https://a.example/in/x"))
        assertEquals(listOf("host", "all", "safe"), names("https://a.example/inside"))
        assertEquals(emptyList(), names("https://nota.example/"))
    }

    @Test
    fun readsCookiesGivenAsText() {
        assertEquals(PageCookie("a", "b=c", "x.example"), WebRules.parseCookie("https://x.example/p", "a=b=c"))
        assertEquals(PageCookie("a", "", ".x.example", "/p", secure = true, httpOnly = true), WebRules.parseCookie("https://w.x.example/", "a=; Domain=x.example; path=/p; Secure; HttpOnly"))
        assertNull(WebRules.parseCookie("https://x.example/", "a=b; domain=y.example"))
        assertNull(WebRules.parseCookie("https://x.example/", "nothing"))
        assertTrue(WebRules.isRemoval("a=; Max-Age=0"))
        assertTrue(WebRules.isRemoval("a=; expires=Thu, 01 Jan 1970 00:00:00 GMT; path=/"))
        assertFalse(WebRules.isRemoval("a=1970; max-age=3600"))
    }

    @Test
    fun namesInThePageCannotEndItsScript() {
        val script = WebRules.bridgeScript("t", "send", listOf(Bridge("a\"];alert(1)//", mapOf("m" to true, "n" to false))))
        assertTrue("n=\"a\\\"];alert(1)//\";" in script)
        assertTrue("return r==null?undefined:P(r)" in script)
        assertEquals(Triple("a", "m", listOf(1, "x", null)), WebRules.parseCall("""{"n":"a","m":"m","a":[1,"x",null]}"""))
        assertNull(WebRules.parseCall("not a call"))
    }

    @Suppress("unused")
    private class Given {
        val calls = mutableListOf<String>()

        @JavascriptInterface
        fun found(url: String, count: Int) {
            calls += "$url $count"
        }

        @JavascriptInterface
        fun double(value: Double): String = "${value * 2}"

        @JavascriptInterface
        fun fails(): String = error("no")
        fun hidden(): String = "hidden"
    }

    @Test
    fun pagesOnlyCallWhatIsMarkedForThem() {
        val given = Given()
        assertEquals(mapOf("found" to false, "double" to true, "fails" to true), exposedMethods(given))
        assertNull(callMethod(given, "found", listOf("u", 3.0)))
        assertEquals(listOf("u 3"), given.calls)
        assertEquals("5.0", callMethod(given, "double", listOf(2.5)))
        assertNull(callMethod(given, "fails", emptyList()))
        assertNull(callMethod(given, "hidden", emptyList()))
        assertNull(callMethod(given, "getClass", emptyList()))
    }

    @Test
    fun checksAreOnlyShownToSomeoneWaitingForThem() {
        val rules = CheckRules(refusedMs = 100)
        assertFalse(rules.ask("a", byPerson = false, ageLimited = false, now = 0))
        assertFalse(rules.ask("a", byPerson = true, ageLimited = true, now = 0))
        assertTrue(rules.ask("a", byPerson = true, ageLimited = false, now = 0))
        // One at a time
        assertFalse(rules.ask("b", byPerson = true, ageLimited = false, now = 1))
        rules.finished("a", passed = false, now = 10)
        assertFalse(rules.ask("a", byPerson = true, ageLimited = false, now = 109))
        assertTrue(rules.ask("b", byPerson = true, ageLimited = false, now = 109))
        rules.finished("b", passed = true, now = 110)
        assertTrue(rules.ask("b", byPerson = true, ageLimited = false, now = 111))
        rules.finished("b", passed = true, now = 112)
        assertTrue(rules.ask("a", byPerson = true, ageLimited = false, now = 111))
    }

    @Test
    fun theTimeSomeoneNeedsForACheckIsNotCounted() = runBlocking {
        assertFailsWith<TimeoutCancellationException> { UserActions.withPatience(20, { 0L }) { delay(5_000) } }
        // Ten seconds of it were a window being open
        var asked = 0
        assertEquals("done", UserActions.withPatience(50, { if (asked++ == 0) 0L else 10_000L }) { delay(150).let { "done" } })
        assertFailsWith<IllegalStateException> { UserActions.withPatience(1_000, { 0L }) { error("its own") } }
        Unit
    }

    @Test
    fun whatIsDoneWhenTheTimeoutIsNoticedCounts() = runBlocking {
        /** Ends with [result] after the time ran out, on another thread. The one of the test is busy until then, so it notices both at once */
        suspend fun elsewhere(result: Result<String>): String {
            val isDone = CountDownLatch(1)
            launch { isDone.await() }
            return suspendCoroutineUninterceptedOrReturn { waiting ->
                thread { Thread.sleep(150); waiting.resumeWith(result); isDone.countDown() }
                COROUTINE_SUSPENDED
            }
        }
        assertEquals("done", UserActions.withPatience(50, { 0L }) { elsewhere(Result.success("done")) })
        assertFailsWith<IllegalStateException> { UserActions.withPatience(50, { 0L }) { elsewhere(Result.failure(IllegalStateException("its own"))) } }
        Unit
    }

    @Test
    fun findsAnInstalledBrowser() {
        val windows = mapOf("ProgramFiles(x86)" to "C:\\Program Files (x86)", "PROGRAMFILES" to "C:\\Program Files")
        val edge = "C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe"
        assertEquals(edge, ChromiumFinder.find(OperatingSystem.Windows, windows) { true })
        val chrome = "C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe"
        assertEquals(chrome, ChromiumFinder.find(OperatingSystem.Windows, windows) { it == chrome })
        assertEquals("/opt/bin/brave-browser", ChromiumFinder.find(OperatingSystem.Linux, mapOf("PATH" to "/opt/bin:relative")) { it == "/opt/bin/brave-browser" })
        assertNull(ChromiumFinder.find(OperatingSystem.Linux, emptyMap()) { false })
    }

    @Test
    fun theBrowserGetsAProfileOfItsOwnAndNoDisguise() {
        for (os in OperatingSystem.entries) for (window in listOf(true, false)) {
            val arguments = ChromiumFinder.arguments(os, "/tmp/p", window)
            assertTrue("--user-data-dir=/tmp/p" in arguments)
            assertTrue(arguments.none { "AutomationControlled" in it || "no-sandbox" in it || "user-agent" in it || "disable-web-security" in it })
            assertEquals(!window, "--headless=new" in arguments)
        }
    }

    /** A page that asks for [requests] once it is opened */
    private class FakeEngine(private val requests: List<String>) : WebEngine {
        val opened = mutableListOf<String>()
        val answers = mutableListOf<PageAnswer>()
        var closed = 0
        override val name = "Fake"
        override fun userAgent() = "Fake/1"
        override fun knownUserAgent() = "Fake/1"
        override suspend fun cookies(owner: String) = emptyList<PageCookie>()
        override suspend fun setCookie(owner: String, cookie: PageCookie) = Unit
        override suspend fun removeCookies(owner: String, which: (PageCookie) -> Boolean) = Unit
        override suspend fun forgetAll() = Unit
        override fun shutdown() = Unit
        override fun open(options: PageOptions, events: PageEvents) = object : WebPage {
            override fun load(url: String, headers: Map<String, String>) {
                opened += url
                requests.forEach { answers += events.onRequest(PageRequest(it, "GET", mapOf("Referer" to url), isMainFrame = false)) }
            }

            override fun loadHtml(html: String, baseUrl: String?) = Unit
            override fun evaluate(script: String, onResult: (String) -> Unit) = Unit
            override fun setUserAgent(userAgent: String?) = Unit
            override fun addBridge(bridge: Bridge) = Unit
            override fun stop() = Unit
            override fun reload() = Unit
            override fun goBack() = Unit
            override fun goForward() = Unit
            override suspend fun cookies() = emptyList<PageCookie>()
            override suspend fun userAgent() = "Fake/1"
            override fun close() {
                closed++
            }
        }
    }

    private fun search(engine: WebEngine, intercept: String, others: String? = null, timeout: Long = 5_000, callBack: (Request) -> Boolean = { false }) = runBlocking {
        val what = WebPageSearch(Regex(intercept), listOfNotNull(others?.let(::Regex)), null, null, null, timeout)
        PageSearch(Request.Builder().url("https://a.example/page").build(), what, callBack).run(engine)
    }

    @Test
    fun stopsAtTheAddressThatIsLookedFor() {
        val engine = FakeEngine(listOf("https://a.example/1.js", "https://b.example/v.m3u8", "https://b.example/2.js"))
        val (found, others) = search(engine, "\\.m3u8", "\\.js")
        assertEquals("https://b.example/v.m3u8", found?.url.toString())
        assertEquals("https://a.example/page", found?.header("Referer"))
        assertEquals(listOf("https://a.example/1.js"), others.map { it.url.toString() })
        // The address itself is left for the player, some only work once
        assertEquals(listOf(PageAnswer.Load, PageAnswer.Block, PageAnswer.Block), engine.answers)
        assertEquals(1, engine.closed)
    }

    @Test
    fun theCallbackCanStopItEarlier() {
        val engine = FakeEngine(listOf("https://a.example/1.js", "https://a.example/2.js", "https://a.example/3.js"))
        val (found, others) = search(engine, "nothing", ".", callBack = { "2" in it.url.toString() })
        assertNull(found)
        assertEquals(2, others.size)
    }

    @Test
    fun endsAtTheTimeout() {
        val engine = FakeEngine(listOf("https://a.example/1.js"))
        assertEquals(null to emptyList<Request>(), search(engine, "nothing", timeout = 50))
        assertEquals(1, engine.closed)
    }
}
