package com.lagradost.cloudstream4.desktop.web

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.desktop.data.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withContext
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * An installed browser made from Chromium, controlled through its DevTools protocol: Edge on Windows, whichever there is
 * on Linux. Each owner of pages has a process of its own, which is what keeps their cookies apart: with several profiles
 * in one, the browser does not reliably tell what happens in a page.
 */
internal class ChromiumEngine(private val path: String) : WebEngine {
    override val name = "Chromium"
    private val browsers = LinkedHashMap<String, ChromiumBrowser>()

    /** [isUsed] if it is about to start, then those of others that nobody needs any more end sooner than they would */
    private fun of(owner: String, isUsed: Boolean = false): ChromiumBrowser {
        val (browser, others) = synchronized(browsers) {
            // The one used last comes last
            val browser = (if (isUsed) browsers.remove(owner) else browsers[owner]) ?: ChromiumBrowser(path)
            browsers[owner] = browser
            browser to browsers.values.filter { it !== browser }
        }
        if (isUsed) others.dropLast(MOST_IDLE).forEach { it.endSoon() }
        return browser
    }

    private fun all() = synchronized(browsers) { browsers.toMap() }

    override fun userAgent(): String = knownUserAgent().ifEmpty { of("").userAgent() }
    override fun knownUserAgent(): String = all().values.firstNotNullOfOrNull { browser -> browser.knownUserAgent().ifEmpty { null } }.orEmpty()
    override fun open(options: PageOptions, events: PageEvents): WebPage = ChromiumPage(of(options.owner, isUsed = true), options, events)
    override suspend fun cookies(owner: String): List<PageCookie> = all()[owner]?.cookies().orEmpty()
    override suspend fun setCookie(owner: String, cookie: PageCookie) = of(owner).setCookie(cookie)
    override suspend fun removeCookies(owner: String, which: (PageCookie) -> Boolean) {
        all()[owner]?.removeCookies(which)
    }

    override suspend fun forgetAll() = all().values.forEach { it.forgetAll() }
    override fun shutdown() = all().values.forEach { it.shutdown() }

    private companion object {
        const val MOST_IDLE = 1
    }
}

/** The browser of one owner. One hidden process serves all hidden pages and is ended when none was open for a while */
internal class ChromiumBrowser(private val path: String) {

    /** A process and which page each of its sessions belongs to */
    internal inner class Browser(val window: Boolean) {
        val pages = ConcurrentHashMap<String, ChromiumPage>()

        /** Pages by their target, to tell them from windows a page opened */
        val targets = ConcurrentHashMap<String, ChromiumPage>()
        val process = ChromiumProcess(path, window, ::onEvent) { targets.values.toSet().forEach { it.gone() } }

        init {
            process.send("Browser.setDownloadBehavior", mapOf("behavior" to "deny"))
            process.send("Target.setDiscoverTargets", mapOf("discover" to true))
            if (cookies.isNotEmpty()) process.send("Storage.setCookies", mapOf("cookies" to cookies.map(::toProtocol)))
        }

        private fun onEvent(method: String, session: String?, params: JsonNode) {
            when (method) {
                "Target.targetCreated" -> {
                    val target = params.path("targetInfo")
                    // A pop-up, only those have a page that opened them
                    if (target.path("type").asText() == "page" && target.path("openerId").asText("").isNotEmpty()) {
                        process.send("Target.closeTarget", mapOf("targetId" to target.path("targetId").asText()))
                    }
                }

                "Target.targetDestroyed" -> targets[params.path("targetId").asText()]?.gone()
                else -> session?.let { pages[it] }?.onEvent(method, session, params)
            }
        }
    }

    private val timer = Executors.newSingleThreadScheduledExecutor { Thread(it, "Browser timer").apply { isDaemon = true } }
    private var hidden: Browser? = null
    private var users = 0
    private var ending: ScheduledFuture<*>? = null

    /** Those of processes that have ended */
    @Volatile
    private var cookies = emptyList<PageCookie>()

    @Volatile
    private var agent: String? = null

    /** Starts the browser if it is not running, so never on the UI thread. [leave] has to follow */
    @Synchronized
    fun enter(): Browser {
        ending?.cancel(false)
        val browser = hidden?.takeIf { it.process.isAlive } ?: Browser(false).also {
            hidden = it
            users = 0
            agent = it.process.userAgent
        }
        users++
        return browser
    }

    @Synchronized
    fun leave(browser: Browser) {
        if (browser !== hidden || --users > 0) return
        ending = timer.schedule({ endHidden() }, IDLE_SECONDS, TimeUnit.SECONDS)
    }

    fun endSoon() = runCatching { timer.execute { endHidden() } }

    @Synchronized
    private fun endHidden(keeps: Boolean = true) {
        if (users > 0) return
        val browser = hidden ?: return
        hidden = null
        if (keeps) keepCookies(browser)
        browser.process.end()
    }

    /** A browser of its own for one window, as the hidden one cannot show anything. It ends with the page */
    fun openWindow(): Browser {
        running()?.let(::keepCookies)
        return Browser(true)
    }

    fun closeWindow(browser: Browser) {
        keepCookies(browser)
        running()?.process?.send("Storage.setCookies", mapOf("cookies" to cookies.map(::toProtocol)))
        browser.process.end()
    }

    @Synchronized
    private fun running(): Browser? = hidden?.takeIf { it.process.isAlive }

    private fun keepCookies(browser: Browser) {
        runCatching { cookies = read(browser.process.send("Storage.getCookies").get(2, TimeUnit.SECONDS)) }
    }

    fun userAgent(): String = agent ?: enter().let { browser ->
        leave(browser)
        browser.process.userAgent
    }

    fun knownUserAgent(): String = agent.orEmpty()

    suspend fun cookies(): List<PageCookie> = running()?.let { of(it) } ?: cookies

    suspend fun of(browser: Browser): List<PageCookie>? = runCatching { read(browser.process.send("Storage.getCookies").await()) }.getOrNull()

    suspend fun setCookie(cookie: PageCookie) {
        cookies = cookies.filterNot { it.name == cookie.name && it.domain == cookie.domain && it.path == cookie.path } + cookie
        running()?.let { browser -> runCatching { browser.process.send("Storage.setCookies", mapOf("cookies" to listOf(toProtocol(cookie)))).await() } }
    }

    suspend fun removeCookies(which: (PageCookie) -> Boolean = { true }) {
        val browser = running()
        val all = browser?.let { of(it) } ?: cookies
        val kept = all.filterNot(which)
        cookies = kept
        if (browser == null || kept.size == all.size) return
        runCatching {
            browser.process.send("Storage.clearCookies").await()
            if (kept.isNotEmpty()) browser.process.send("Storage.setCookies", mapOf("cookies" to kept.map(::toProtocol))).await()
        }
    }

    suspend fun forgetAll() {
        removeCookies()
        windows.forEach { runCatching { it.process.send("Storage.clearCookies") } }
        // What pages stored in other ways goes with the process, if no page needs it
        withContext(Dispatchers.IO) { endHidden(keeps = false) }
    }

    fun shutdown() {
        val browser = synchronized(this) { hidden.also { hidden = null } }
        browser?.process?.end()
        windows.forEach { it.process.end() }
    }

    /** Open windows, for [shutdown] */
    val windows: MutableSet<Browser> = ConcurrentHashMap.newKeySet()

    private fun toProtocol(cookie: PageCookie): Map<String, Any> = mapOf(
        "name" to cookie.name, "value" to cookie.value, "domain" to cookie.domain, "path" to cookie.path,
        "secure" to cookie.secure, "httpOnly" to cookie.httpOnly,
    )

    private fun read(result: JsonNode): List<PageCookie> = result.path("cookies").map {
        PageCookie(
            it.path("name").asText(), it.path("value").asText(), it.path("domain").asText(), it.path("path").asText("/"),
            it.path("secure").asBoolean(), it.path("httpOnly").asBoolean(),
        )
    }

    private companion object {
        const val IDLE_SECONDS = 30L
    }
}

internal class ChromiumPage(private val engine: ChromiumBrowser, private val options: PageOptions, private val events: PageEvents) : WebPage {
    /** What the app asks for, in order. The first thing it does is wait for the browser */
    private val commands = Executors.newSingleThreadExecutor { Thread(it, "Web page").apply { isDaemon = true } }

    /** What happened, in order */
    private val teller = Executors.newSingleThreadExecutor { Thread(it, "Web page events").apply { isDaemon = true } }

    /** The page waits for the answers of these, several at a time */
    private val answerer = Executors.newCachedThreadPool { Thread(it, "Web page call").apply { isDaemon = true } }
    private val token = "cs" + UUID.randomUUID().toString().replace("-", "")
    private val bridges = LinkedHashMap<String, Bridge>()
    private val sessions: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val started = CompletableFuture<ChromiumBrowser.Browser>()
    private var note: PersonNote? = null

    @Volatile
    private var target = ""

    @Volatile
    private var session = ""

    @Volatile
    private var isClosed = false

    @Volatile
    private var isGone = false

    @Volatile
    private var isLocal = false

    /** The address the app opened, with the headers and the text it gave for it */
    private class Asked(val url: String, val headers: Map<String, String>, val html: String?)

    @Volatile
    private var asked: Asked? = null

    @Volatile
    private var customUserAgent = options.userAgent

    // What was told about the page that is loading. Only used on the thread that reads the browser's messages
    private var isToldStarted = false
    private var isToldFinished = false

    init {
        commands.execute {
            try {
                val browser = if (options.window == null) engine.enter() else engine.openWindow().also { engine.windows += it }
                started.complete(browser)
                attach(browser)
            } catch (t: Throwable) {
                logError(t)
                started.completeExceptionally(t)
                tell { events.onFailed("", t.message ?: "No browser") }
                tell { events.onGone() }
            }
        }
    }

    private fun attach(browser: ChromiumBrowser.Browser) {
        fun ask(method: String, parameters: Map<String, Any?> = emptyMap()) = browser.process.send(method, parameters).get(COMMAND_SECONDS, TimeUnit.SECONDS)
        target = if (options.window == null) ask("Target.createTarget", mapOf("url" to "about:blank")).path("targetId").asText()
        // The window it was started with
        else (1..50).firstNotNullOf {
            ask("Target.getTargets").path("targetInfos").firstOrNull { it.path("type").asText() == "page" }?.path("targetId")?.asText()
                ?: null.also { Thread.sleep(100) }
        }
        browser.targets[target] = this
        session = ask("Target.attachToTarget", mapOf("targetId" to target, "flatten" to true)).path("sessionId").asText()
        await(prepare(browser, session))
        options.window?.let { texts -> if (!ChromiumFinder.isInvisible) note = PersonNote(texts) { gone() } }
    }

    /**
     * Waits until the page took over what it was told. The browser carries that over to the process of the next address,
     * but only what it knows of by then: events and bridges would be missing there.
     */
    private fun await(answers: List<CompletableFuture<JsonNode>>) {
        runCatching { CompletableFuture.allOf(*answers.toTypedArray()).get(2, TimeUnit.SECONDS) }
    }

    private fun prepare(browser: ChromiumBrowser.Browser, session: String): List<CompletableFuture<JsonNode>> {
        val answers = ArrayList<CompletableFuture<JsonNode>>()
        browser.pages[session] = this
        sessions += session
        fun send(method: String, parameters: Map<String, Any?> = emptyMap()) = answers.add(browser.process.send(method, parameters, session))
        send("Page.enable")
        // Requests a service worker makes would not be seen
        send("Network.enable", mapOf("maxTotalBufferSize" to 0))
        send("Network.setBypassServiceWorker", mapOf("bypass" to true))
        send("Page.setInterceptFileChooserDialog", mapOf("enabled" to true))
        send("Fetch.enable", mapOf("patterns" to listOf(mapOf("urlPattern" to "*"))))
        customUserAgent?.let { send("Emulation.setUserAgentOverride", mapOf("userAgent" to it)) }
        synchronized(bridges) { bridges.values.toList() }.forEach { answers += connect(browser, session, it) }
        // Frames of other sites are apart and wait until they are prepared too
        send("Target.setAutoAttach", mapOf("autoAttach" to true, "waitForDebuggerOnStart" to true, "flatten" to true))
        return answers
    }

    private fun connect(browser: ChromiumBrowser.Browser, session: String, bridge: Bridge) = listOf(
        browser.process.send("Runtime.enable", emptyMap(), session),
        browser.process.send("Runtime.addBinding", mapOf("name" to token), session),
        browser.process.send(
            "Page.addScriptToEvaluateOnNewDocument", mapOf("source" to WebRules.bridgeScript(token, "window.$token", listOf(bridge))), session,
        ),
    )

    private fun tell(block: () -> Unit) {
        runCatching { teller.execute { runCatching(block).onFailure { logError(it) } } }
    }

    /** Runs [code] once the page is there, never if the browser did not start */
    private fun command(code: (ChromiumBrowser.Browser) -> Unit) {
        runCatching {
            commands.execute {
                if (!isClosed && session.isNotEmpty()) runCatching { code(started.get()) }.onFailure { logError(it) }
            }
        }
    }

    private fun ChromiumBrowser.Browser.page(method: String, parameters: Map<String, Any?> = emptyMap(), session: String = this@ChromiumPage.session) =
        process.send(method, parameters, session)

    override fun load(url: String, headers: Map<String, String>) = command { browser ->
        if (!WebRules.isWebsite(url) && url != "about:blank") {
            tell { events.onFailed(url, "Not a website") }
            return@command
        }
        isLocal = WebRules.host(url)?.let(WebRules::isLocal) == true
        val referer = headers.entries.firstOrNull { it.key.equals("referer", ignoreCase = true) }?.value
        asked = Asked(url, headers.filterKeys { !it.equals("referer", ignoreCase = true) }, null)
        note?.setAddress(url)
        navigate(browser, url, referer)
    }

    private fun navigate(browser: ChromiumBrowser.Browser, url: String, referer: String?) {
        browser.page("Page.navigate", mapOf("url" to url) + (if (referer != null) mapOf("referrer" to referer, "referrerPolicy" to "unsafeUrl") else emptyMap()))
            .whenComplete { result, error ->
                val message = error?.message ?: result.path("errorText").asText("")
                // Stopped by the app or by another address the page went to
                if (message.isNotEmpty() && message != "net::ERR_ABORTED" && !isClosed) tell { events.onFailed(url, message) }
            }
    }

    override fun loadHtml(html: String, baseUrl: String?) = command { browser ->
        val base = baseUrl?.takeIf(WebRules::isWebsite)
        isLocal = base?.let(WebRules::host)?.let(WebRules::isLocal) == true
        if (base != null) {
            asked = Asked(base, emptyMap(), html)
            navigate(browser, base, null)
        } else {
            asked = null
            browser.page("Page.setDocumentContent", mapOf("frameId" to target, "html" to html)).whenComplete { _, _ ->
                tell { events.onStarted("about:blank") }
                tell { events.onFinished("about:blank", "") }
            }
        }
    }

    override fun evaluate(script: String, onResult: (String) -> Unit) = command { browser ->
        browser.page("Runtime.evaluate", mapOf("expression" to script, "returnByValue" to true)).whenComplete { result, error ->
            val value = if (error != null || result.has("exceptionDetails")) null else result.path("result").get("value")
            tell { onResult(value?.toString() ?: "null") }
        }
    }

    override fun setUserAgent(userAgent: String?) {
        customUserAgent = userAgent
        command { browser ->
            sessions.forEach { browser.page("Emulation.setUserAgentOverride", mapOf("userAgent" to (userAgent ?: browser.process.userAgent)), it) }
        }
    }

    override fun addBridge(bridge: Bridge) = command { browser ->
        synchronized(bridges) { bridges[bridge.name] = bridge }
        await(sessions.flatMap { connect(browser, it, bridge) })
    }

    override fun stop() = command { it.page("Page.stopLoading") }
    override fun reload() = command { it.page("Page.reload") }
    override fun goBack() = command { it.page("Runtime.evaluate", mapOf("expression" to "history.back()")) }
    override fun goForward() = command { it.page("Runtime.evaluate", mapOf("expression" to "history.forward()")) }

    override suspend fun cookies(): List<PageCookie> = runCatching { engine.of(started.await()) }.getOrNull().orEmpty()
    override suspend fun userAgent(): String = withContext(Dispatchers.IO) {
        runCatching { started.await().process.userAgent }.getOrElse { engine.knownUserAgent() }
    }

    override fun close() {
        if (isClosed) return
        isClosed = true
        note?.close()
        runCatching {
            commands.execute {
                started.whenComplete { browser, _ ->
                    browser ?: return@whenComplete
                    sessions.forEach { browser.pages -= it }
                    browser.targets -= target
                    if (options.window == null) {
                        if (target.isNotEmpty()) browser.process.send("Target.closeTarget", mapOf("targetId" to target))
                        engine.leave(browser)
                    } else {
                        engine.windows -= browser
                        engine.closeWindow(browser)
                    }
                }
            }
        }
        commands.shutdown()
        teller.shutdown()
        answerer.shutdown()
    }

    /** Its window was closed, or the browser is gone */
    fun gone() {
        if (isClosed || isGone) return
        isGone = true
        tell { events.onGone() }
    }

    /** Called on the thread that reads the browser's messages, which nothing here may hold up */
    fun onEvent(method: String, session: String, params: JsonNode) {
        val browser = started.getNow(null) ?: return
        when (method) {
            "Fetch.requestPaused" -> answer { onRequest(browser, session, params) }
            "Page.frameNavigated" -> params.path("frame").let { frame ->
                val url = frame.path("url").asText()
                if (session == this.session && !frame.has("parentId") && isPage(url)) {
                    note?.setAddress(url)
                    isToldStarted = true
                    tell { events.onStarted(url) }
                }
            }

            "Page.frameStartedLoading" -> if (session == this.session && params.path("frameId").asText() == target) {
                isToldStarted = false
                isToldFinished = false
            }

            "Page.loadEventFired" -> if (session == this.session) onLoaded(browser)
            // The browser can leave the ones above out when the page got a new process, this one always comes
            "Page.frameStoppedLoading" -> if (session == this.session && params.path("frameId").asText() == target) onLoaded(browser)

            "Page.javascriptDialogOpening" -> onDialog(browser, session, params)
            "Runtime.bindingCalled" -> if (params.path("name").asText() == token) {
                WebRules.parseCall(params.path("payload").asText())?.let { call -> tell { events.onCall(call.first, call.second, call.third) } }
            }

            "Target.attachedToTarget" -> {
                val child = params.path("sessionId").asText()
                if (params.path("targetInfo").path("type").asText() == "iframe") prepare(browser, child)
                browser.process.send("Runtime.runIfWaitingForDebugger", emptyMap(), child)
            }

            "Target.detachedFromTarget" -> params.path("sessionId").asText().let {
                sessions -= it
                browser.pages -= it
            }

            "Inspector.targetCrashed" -> gone()
        }
    }

    private fun onLoaded(browser: ChromiumBrowser.Browser) {
        if (isToldFinished) return
        isToldFinished = true
        val isStartMissing = !isToldStarted
        browser.page("Runtime.evaluate", mapOf("expression" to "[location.href,document.title]", "returnByValue" to true)).whenComplete { result, _ ->
            val value = result?.path("result")?.path("value") ?: return@whenComplete
            val url = value.path(0).asText()
            if (!isPage(url)) return@whenComplete
            if (isStartMissing) tell { events.onStarted(url) }
            tell { events.onFinished(url, value.path(1).asText()) }
        }
    }

    private fun answer(block: () -> Unit) {
        runCatching { answerer.execute { runCatching(block).onFailure { logError(it) } } }
    }

    private fun onDialog(browser: ChromiumBrowser.Browser, session: String, params: JsonNode) {
        val message = params.path("message").asText()
        val call = if (message.startsWith(token)) WebRules.parseCall(message.removePrefix(token)) else null
        if (call == null) {
            // Closed as if by the person: an alert is read, a question is answered with no, and leaving is allowed
            val accept = params.path("type").asText() in setOf("alert", "beforeunload")
            browser.page("Page.handleJavaScriptDialog", mapOf("accept" to accept), session)
            return
        }
        answer {
            val result = runCatching { WebRules.toJson(events.onCall(call.first, call.second, call.third)) }.onFailure { logError(it) }.getOrNull()
            browser.page("Page.handleJavaScriptDialog", mapOf("accept" to (result != null), "promptText" to result.orEmpty()), session)
        }
    }

    /** The browser holds each request until it is told what to do with it */
    private fun onRequest(browser: ChromiumBrowser.Browser, session: String, params: JsonNode) {
        val id = params.path("requestId").asText()
        val request = params.path("request")
        val url = request.path("url").asText()
        val type = params.path("resourceType").asText()
        // Aborted leaves the page where it is, the other one shows an error in its place
        fun block() = browser.page("Fetch.failRequest", mapOf("requestId" to id, "errorReason" to if (type == "Document") "Aborted" else "BlockedByClient"), session)
        fun respond(content: PageAnswer.Content) {
            val headers = content.headers.filterKeys { !it.equals("content-type", ignoreCase = true) && !it.equals("content-encoding", ignoreCase = true) }.toMutableMap()
            headers["Content-Type"] = (content.mimeType ?: "application/octet-stream") + content.charset?.let { "; charset=$it" }.orEmpty()
            browser.page(
                "Fetch.fulfillRequest",
                mapOf(
                    "requestId" to id, "responseCode" to content.status.coerceIn(200, 599),
                    "responseHeaders" to headers.map { mapOf("name" to it.key, "value" to it.value) },
                    "body" to Base64.getEncoder().encodeToString(content.body),
                ),
                session,
            )
        }

        val isMain = type == "Document" && params.path("frameId").asText() == target
        val mine = asked?.takeIf { isMain && sameAddress(it.url, url) }
        if (isMain) asked = null
        val host = WebRules.host(url)
        if (!WebRules.isWebsite(url) && !WebRules.isInline(url) || host != null && WebRules.isLocal(host) && !isLocal) {
            AppLog.log("Web page: did not let a page load ${url.substringBefore(':')} from ${host?.takeIf(WebRules::isLocal) ?: "elsewhere"}")
            block()
            return
        }
        mine?.html?.let {
            respond(PageAnswer.Content("text/html", "utf-8", 200, null, emptyMap(), it.toByteArray()))
            return
        }
        val headers = request.path("headers").fields().asSequence().associate { it.key to it.value.asText() }
        val own = mine?.headers.orEmpty()
        val asked = PageRequest(
            url, request.path("method").asText("GET"), WebRules.extensionHeaders(headers + own), isMain,
            isRedirect = params.has("redirectedRequestId"),
        )
        var result: PageAnswer = PageAnswer.Block
        try {
            // Asked about like a click on a link, except for what the app opened itself
            if (mine != null || !isMain || events.mayNavigate(asked)) result = events.onRequest(asked)
        } catch (t: Throwable) {
            logError(t)
        }
        when (val answer = result) {
            PageAnswer.Block -> block()
            is PageAnswer.Content -> respond(answer)
            PageAnswer.Load -> if (!options.loadPictures && type in setOf("Image", "Font", "Media")) block()
            else {
                val changed = if (own.isEmpty()) emptyMap()
                else mapOf("headers" to (headers.filterKeys { name -> own.keys.none { it.equals(name, ignoreCase = true) } } + own).map { mapOf("name" to it.key, "value" to it.value) })
                browser.page("Fetch.continueRequest", mapOf("requestId" to id) + changed, session)
            }
        }
    }

    private companion object {
        const val COMMAND_SECONDS = 10L

        /** Not the empty page it starts with or the browser's own errors, those are reported as failed */
        fun isPage(url: String) = url != "about:blank" && !url.startsWith("chrome-error:")

        /** Browsers add the slash after the host and drop what follows a # */
        fun sameAddress(first: String, second: String): Boolean {
            fun clean(url: String) = url.substringBefore('#').let { if (it.count { c -> c == '/' } == 2) "$it/" else it }
            return clean(first).equals(clean(second), ignoreCase = true)
        }
    }
}
