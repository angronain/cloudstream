package com.lagradost.cloudstream4.desktop.web

import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.desktop.data.AppDirs
import com.lagradost.cloudstream4.desktop.data.AppLog
import com.lagradost.cloudstream4.desktop.notify.MacNotifications.Companion.cls
import com.lagradost.cloudstream4.desktop.notify.MacNotifications.Companion.pool
import com.lagradost.cloudstream4.desktop.notify.MacNotifications.Companion.sel
import com.lagradost.cloudstream4.desktop.notify.MacNotifications.Companion.send
import com.lagradost.cloudstream4.desktop.notify.MacNotifications.Companion.string
import com.lagradost.cloudstream4.desktop.notify.MacNotifications.Companion.text
import com.sun.jna.Callback
import com.sun.jna.CallbackReference
import com.sun.jna.Function
import com.sun.jna.Memory
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import com.sun.jna.Structure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * The web view that is part of macOS. Its processes belong to the system, which ends them with the app, however the app
 * ends. Everything it does happens on the main thread of AppKit, which is not the one Compose and Swing draw on.
 *
 * An Objective-C exception ends the whole app, so nothing nil or unknown is ever passed to it.
 */
internal class MacWebEngine : WebEngine {
    override val name = "WebKit"

    @Volatile
    private var agent = DEFAULT_USER_AGENT

    init {
        NativeLibrary.getInstance("/System/Library/Frameworks/WebKit.framework/WebKit")
        MacObjects.delegateClass
    }

    /** One for each extension and only in memory. Only used on the main thread, WebKit ends an app that starts it on another */
    private val stores = HashMap<String, Pointer>()

    private fun store(owner: String): Pointer = stores.getOrPut(owner) {
        pool { send(send(cls("WKWebsiteDataStore"), "nonPersistentDataStore"), "retain") } ?: error("No website data store")
    }

    override fun userAgent() = agent
    override fun knownUserAgent() = agent

    override fun open(options: PageOptions, events: PageEvents): WebPage = MacWebPage({ store(options.owner) }, options, events) { agent = it }

    override suspend fun cookies(owner: String): List<PageCookie> {
        val result = CompletableDeferred<List<PageCookie>>()
        MacObjects.onMain {
            send(cookieStore(owner), "getAllCookies:", MacObjects.block { list, _ -> result.complete(readAll(list).map { it.first }) })
        }
        return withTimeoutOrNull(WAIT_MS) { result.await() }.orEmpty()
    }

    override suspend fun setCookie(owner: String, cookie: PageCookie) {
        val done = CompletableDeferred<Unit>()
        MacObjects.onMain {
            val properties = send(cls("NSMutableDictionary"), "dictionary")
            fun put(key: String, value: String) = send(properties, "setObject:forKey:", string(value), string(key))
            // The values of NSHTTPCookieName and the others are these words
            put("Name", cookie.name)
            put("Value", cookie.value)
            put("Domain", cookie.domain)
            put("Path", cookie.path)
            if (cookie.secure) put("Secure", "TRUE")
            val made = send(cls("NSHTTPCookie"), "cookieWithProperties:", properties)
            if (made == null) done.complete(Unit)
            else send(cookieStore(owner), "setCookie:completionHandler:", made, MacObjects.block { _, _ -> done.complete(Unit) })
        }
        withTimeoutOrNull(WAIT_MS) { done.await() }
    }

    override suspend fun removeCookies(owner: String, which: (PageCookie) -> Boolean) {
        val done = CompletableDeferred<Unit>()
        MacObjects.onMain {
            send(cookieStore(owner), "getAllCookies:", MacObjects.block { list, _ ->
                readAll(list).filter { which(it.first) }.forEach { (_, cookie) ->
                    send(cookieStore(owner), "deleteCookie:completionHandler:", cookie, MacObjects.block { _, _ -> })
                }
                done.complete(Unit)
            })
        }
        withTimeoutOrNull(WAIT_MS) { done.await() }
    }

    override suspend fun forgetAll() {
        val owners = CompletableDeferred<Set<String>>()
        MacObjects.onMain { owners.complete(stores.keys.toSet()) }
        // Pages that are still open keep their store, so the cookies in it go too
        withTimeoutOrNull(WAIT_MS) { owners.await() }?.forEach { removeCookies(it) }
        MacObjects.onMain {
            stores.values.forEach { send(it, "release") }
            stores.clear()
        }
    }

    private fun cookieStore(owner: String) = send(store(owner), "httpCookieStore")

    private fun readAll(list: Pointer?): List<Pair<PageCookie, Pointer>> {
        val count = send(list, "count")?.let(Pointer::nativeValue) ?: 0
        return (0 until count).mapNotNull { i ->
            val cookie = send(list, "objectAtIndex:", i) ?: return@mapNotNull null
            PageCookie(
                text(send(cookie, "name")).orEmpty(), text(send(cookie, "value")).orEmpty(), text(send(cookie, "domain")).orEmpty(),
                text(send(cookie, "path")) ?: "/", MacObjects.bool(send(cookie, "isSecure")), MacObjects.bool(send(cookie, "isHTTPOnly")),
            ) to cookie
        }
    }

    /** The system ends the processes of the web view with the app */
    override fun shutdown() = Unit

    companion object {
        /** What it sends on every Mac, whatever the version of macOS or the processor */
        const val DEFAULT_USER_AGENT = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko)"
        const val WAIT_MS = 5_000L
    }
}

/** What the pages share: running code on the main thread, blocks, and the class that is told what happens in a page */
internal object MacObjects {
    @Suppress("unused")
    @Structure.FieldOrder("x", "y", "width", "height")
    open class Rect(@JvmField var x: Double, @JvmField var y: Double, @JvmField var width: Double, @JvmField var height: Double) :
        Structure(), Structure.ByValue {
        constructor() : this(0.0, 0.0, 0.0, 0.0)
    }

    private fun interface MainWork : Callback {
        fun invoke(context: Pointer?)
    }

    private fun interface BlockCode : Callback {
        fun invoke(block: Pointer?, first: Pointer?, second: Pointer?)
    }

    private fun interface Method : Callback {
        /** Methods with fewer arguments leave the last ones undefined, they are never looked at then */
        fun invoke(self: Pointer?, cmd: Pointer?, a: Pointer?, b: Pointer?, c: Pointer?, d: Pointer?, e: Pointer?): Pointer?
    }

    private val system = NativeLibrary.getInstance("System")
    private val objc = NativeLibrary.getInstance("objc")
    private val ids = AtomicLong(1)
    private val work = ConcurrentHashMap<Long, () -> Unit>()
    private val blocks = ConcurrentHashMap<Long, Pair<Memory, (Pointer?, Pointer?) -> Unit>>()
    private val pages = ConcurrentHashMap<Pointer, MacWebPage>()

    // Fields, so the JVM does not free what the system calls
    private val runWork = MainWork { context ->
        work.remove(Pointer.nativeValue(context))?.let { code -> guarded { pool { code() } } }
    }
    private val runBlock = BlockCode { block, first, second ->
        val id = block?.getLong(32) ?: return@BlockCode
        val (memory, code) = blocks.remove(id) ?: return@BlockCode
        guarded { code(first, second) }
        // The caller still looks at the block after this returns
        cleaner.schedule({ memory.size() }, 60, TimeUnit.SECONDS)
    }
    private val cleaner = Executors.newSingleThreadScheduledExecutor { Thread(it, "Web page cleaner").apply { isDaemon = true } }
    private val methods = mutableListOf<Method>()

    private val blockDescriptor = Memory(16).apply {
        setLong(0, 0)
        setLong(8, 40)
    }

    fun onMain(code: () -> Unit) {
        val id = ids.getAndIncrement()
        work[id] = code
        system.getFunction("dispatch_async_f").invokeVoid(arrayOf(system.getGlobalVariableAddress("_dispatch_main_q"), Pointer(id), runWork))
    }

    /**
     * A block that runs [code] once, with up to two arguments. All of them share one piece of native code, which finds
     * [code] by the number after the usual fields. Kept until it was called.
     */
    fun block(code: (Pointer?, Pointer?) -> Unit): Memory {
        val id = ids.getAndIncrement()
        val memory = Memory(40).apply {
            setPointer(0, system.getGlobalVariableAddress("_NSConcreteGlobalBlock"))
            // BLOCK_IS_GLOBAL, never copied or freed
            setInt(8, 1 shl 28)
            setInt(12, 0)
            setPointer(16, CallbackReference.getFunctionPointer(runBlock))
            setPointer(24, blockDescriptor)
            setLong(32, id)
        }
        blocks[id] = memory to code
        return memory
    }

    /** Calls a block the system gave, its code is the third field */
    fun call(block: Pointer?, vararg arguments: Any?) {
        block ?: return
        Function.getFunction(block.getPointer(16)).invokeVoid(arrayOf(block, *arguments))
    }

    /** A block the system gave, to call after the method that got it returned. [call] it once and then [release] it */
    fun keep(block: Pointer?): Pointer? = block?.let { system.getFunction("_Block_copy").invokePointer(arrayOf(it)) }
    fun release(block: Pointer?) {
        block?.let { system.getFunction("_Block_release").invokeVoid(arrayOf(it)) }
    }

    /** BOOL is one byte, the rest of what comes back is undefined */
    fun bool(value: Pointer?): Boolean = value != null && Pointer.nativeValue(value) and 0xff != 0L

    fun responds(target: Pointer?, selector: String) = bool(send(target, "respondsToSelector:", sel(selector)))

    /** Any value a page gives as JSON, null for what JSON has no word for */
    fun json(value: Pointer?): String? {
        value ?: return null
        val array = send(cls("NSArray"), "arrayWithObject:", value)
        // Asked first, an exception ends the app
        if (!bool(send(cls("NSJSONSerialization"), "isValidJSONObject:", array))) return null
        val data = send(cls("NSJSONSerialization"), "dataWithJSONObject:options:error:", array, 0L, null) ?: return null
        val length = Pointer.nativeValue(send(data, "length") ?: return null).toInt()
        return send(data, "bytes")?.getByteArray(0, length)?.toString(Charsets.UTF_8)?.removeSurrounding("[", "]")
    }

    fun register(delegate: Pointer, page: MacWebPage) {
        pages[delegate] = page
    }

    fun unregister(delegate: Pointer) {
        pages -= delegate
    }

    inline fun guarded(code: () -> Unit) {
        try {
            code()
        } catch (t: Throwable) {
            logError(t)
        }
    }

    val delegateClass: Pointer by lazy {
        val made = objc.getFunction("objc_allocateClassPair").invokePointer(arrayOf(cls("NSObject"), "CloudStreamWebPage", 0L))
            ?: error("No web page class")
        fun method(selector: String, types: String, code: MacWebPage.(a: Pointer?, b: Pointer?, c: Pointer?, d: Pointer?, e: Pointer?) -> Unit) {
            val method = Method { self, _, a, b, c, d, e ->
                pages[self]?.let { page -> guarded { page.code(a, b, c, d, e) } }
                null
            }
            methods += method
            objc.getFunction("class_addMethod").invokeInt(arrayOf(made, sel(selector), method, types))
        }
        method("webView:decidePolicyForNavigationAction:decisionHandler:", "v@:@@@?") { _, action, decide, _, _ -> onNavigation(action, decide) }
        method("webView:decidePolicyForNavigationResponse:decisionHandler:", "v@:@@@?") { _, response, decide, _, _ ->
            // What it cannot show would become a download. Allow is 1, cancel is 0
            call(decide, if (bool(send(response, "canShowMIMEType"))) 1L else 0L)
        }
        method("webView:didStartProvisionalNavigation:", "v@:@@") { _, _, _, _, _ -> onStarted() }
        method("webView:didCommitNavigation:", "v@:@@") { _, _, _, _, _ -> onCommitted() }
        method("webView:didFinishNavigation:", "v@:@@") { _, _, _, _, _ -> onFinished() }
        method("webView:didFailProvisionalNavigation:withError:", "v@:@@@") { _, _, error, _, _ -> onFailed(error) }
        method("webView:didFailNavigation:withError:", "v@:@@@") { _, _, error, _, _ -> onFailed(error) }
        method("webViewWebContentProcessDidTerminate:", "v@:@") { _, _, _, _, _ -> onGone() }
        // No page opens another window
        method("webView:createWebViewWithConfiguration:forNavigationAction:windowFeatures:", "@@:@@@@") { _, _, _, _, _ -> }
        method("webView:runJavaScriptTextInputPanelWithPrompt:defaultText:initiatedByFrame:completionHandler:", "v@:@@@@@?") { _, prompt, _, _, done ->
            onPrompt(text(prompt).orEmpty(), done)
        }
        // The camera and the microphone, deny is 2
        method("webView:requestMediaCapturePermissionForOrigin:initiatedByFrame:type:decisionHandler:", "v@:@@@q@?") { _, _, _, _, decide -> call(decide, 2L) }
        method("userContentController:didReceiveScriptMessage:", "v@:@@") { _, message, _, _, _ ->
            onMessage(text(send(message, "name")).orEmpty(), send(message, "body"))
        }
        method("webView:resourceLoad:didSendRequest:", "v@:@@@") { _, _, request, _, _ -> onResource(request, false) }
        method("webView:resourceLoad:didPerformHTTPRedirection:newRequest:", "v@:@@@@") { _, _, _, request, _ -> onResource(request, true) }
        method("windowWillClose:", "v@:@") { _, _, _, _, _ -> onGone() }
        objc.getFunction("objc_registerClassPair").invokeVoid(arrayOf(made))
        made
    }

    /**
     * Compiles the rules for what pages may not load, null if macOS refuses them. It keeps them in a file, so that is
     * only work once.
     */
    fun rules(name: String, json: String, done: (Pointer?) -> Unit) {
        val folder = File(AppDirs.cacheDir, "web-rules").apply { mkdirs() }
        val store = send(cls("WKContentRuleListStore"), "storeWithURL:", send(cls("NSURL"), "fileURLWithPath:", string(folder.path)))
        send(store, "compileContentRuleListForIdentifier:encodedContentRuleList:completionHandler:", string(name), string(json), block { list, error ->
            if (list == null) AppLog.log("Web page: macOS refused the rules, ${text(send(error, "localizedDescription"))}")
            done(list)
        })
    }
}

internal class MacWebPage(
    private val store: () -> Pointer,
    private val options: PageOptions,
    private val events: PageEvents,
    private val onUserAgent: (String) -> Unit,
) : WebPage {
    /** Tells the app in the order things happened, without holding up the main thread */
    private val teller: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "Web page").apply { isDaemon = true } }

    /** The page waits for the answers of these, so they do not queue behind what it is only told about */
    private val answerer: ExecutorService = Executors.newCachedThreadPool { Thread(it, "Web page call").apply { isDaemon = true } }
    private val token = "cs" + UUID.randomUUID().toString().replace("-", "")
    private val bridges = LinkedHashMap<String, Bridge>()

    // Only used on the main thread
    private var view: Pointer? = null
    private var delegate: Pointer? = null
    private var window: Pointer? = null
    private var addressLabel: Pointer? = null
    private var isClosed = false
    private var asked: String? = null

    /** [asked] is only the address the app's own text is shown under */
    private var askedText = false

    /** The rules depend on the first address, it waits for them */
    private var waiting: (() -> Unit)? = null
    private var hasRules = false
    private var isLocal = false

    @Volatile
    private var customUserAgent = options.userAgent

    init {
        MacObjects.onMain(::create)
    }

    private fun tell(block: () -> Unit) {
        runCatching { teller.execute { MacObjects.guarded(block) } }
    }

    private fun create() {
        val delegate = send(send(MacObjects.delegateClass, "alloc"), "init") ?: return
        this.delegate = delegate
        MacObjects.register(delegate, this)
        val configuration = send(send(send(cls("WKWebViewConfiguration"), "alloc"), "init"), "autorelease") ?: return
        send(configuration, "setWebsiteDataStore:", store())
        // Nothing plays by itself, hidden pages would be heard
        send(configuration, "setMediaTypesRequiringUserActionForPlayback:", -1L)
        val preferences = send(configuration, "preferences")
        send(preferences, "setJavaScriptCanOpenWindowsAutomatically:", 0)
        // A page that is not in a window is put to sleep otherwise. None is 2, since macOS 14
        if (MacObjects.responds(preferences, "setInactiveSchedulingPolicy:")) send(preferences, "setInactiveSchedulingPolicy:", 2L)

        val controller = send(configuration, "userContentController")
        if (options.window == null) {
            // What the media player of macOS loads is not reported as a request, so the address is read from the page.
            // This runs apart from the page's own scripts, which do not see it
            val world = send(cls("WKContentWorld"), "worldWithName:", string("CloudStream"))
            send(controller, "addScriptMessageHandler:contentWorld:name:", delegate, world, string(MEDIA))
            val script = send(
                send(cls("WKUserScript"), "alloc"), "initWithSource:injectionTime:forMainFrameOnly:inContentWorld:",
                string(MEDIA_SCRIPT), 0L, 0, world,
            )
            send(controller, "addUserScript:", script)
            send(script, "release")
        }
        val view = send(send(cls("WKWebView"), "alloc"), "initWithFrame:configuration:", MacObjects.Rect(0.0, 0.0, WIDTH, HEIGHT), configuration) ?: return
        this.view = view
        send(view, "setNavigationDelegate:", delegate)
        send(view, "setUIDelegate:", delegate)
        // Not a public method, without it only pages and media are seen
        if (MacObjects.responds(view, "_setResourceLoadDelegate:")) send(view, "_setResourceLoadDelegate:", delegate)
        else AppLog.log("Web page: this macOS does not tell what pages load")
        customUserAgent?.let { send(view, "setCustomUserAgent:", string(it)) }
        options.window?.let { show(it, view, delegate) }
    }

    /** Puts the page in a window under a line saying what it is for and the address it is really at */
    private fun show(texts: WindowTexts, view: Pointer, delegate: Pointer) {
        // Titled, closable and resizable
        val window = send(
            send(cls("NSWindow"), "alloc"), "initWithContentRect:styleMask:backing:defer:",
            MacObjects.Rect(0.0, 0.0, WINDOW_WIDTH, WINDOW_HEIGHT), 1L or 2L or 8L, 2L, 0,
        ) ?: return
        this.window = window
        send(window, "setReleasedWhenClosed:", 0)
        send(window, "setTitle:", string(texts.title))
        send(window, "setDelegate:", delegate)
        val content = send(window, "contentView")
        fun label(text: String, y: Double, height: Double, address: Boolean): Pointer? {
            // Can be selected but not changed
            val label = send(cls("NSTextField"), if (address) "labelWithString:" else "wrappingLabelWithString:", string(text))
            send(label, "setFrame:", MacObjects.Rect(PADDING, y, WINDOW_WIDTH - 2 * PADDING, height))
            // Wider with the window, and stays at its top
            send(label, "setAutoresizingMask:", 2L or 8L)
            if (address) {
                send(label, "setTextColor:", send(cls("NSColor"), "secondaryLabelColor"))
                // The start of an address says whose it is, so the end is cut
                send(label, "setLineBreakMode:", 4L)
            }
            send(content, "addSubview:", label)
            return label
        }
        label(texts.explanation, WINDOW_HEIGHT - 50, 40.0, false)
        addressLabel = label("", WINDOW_HEIGHT - HEADER + 6, 18.0, true)
        send(view, "setFrame:", MacObjects.Rect(0.0, 0.0, WINDOW_WIDTH, WINDOW_HEIGHT - HEADER))
        send(view, "setAutoresizingMask:", 2L or 16L)
        send(content, "addSubview:", view)
        send(window, "center")
        if (ChromiumFinder.isInvisible) {
            // In the list of windows but not to be seen
            send(window, "setAlphaValue:", 0.0)
            send(window, "setIgnoresMouseEvents:", 1)
            send(window, "orderBack:", null)
        } else {
            send(window, "makeKeyAndOrderFront:", null)
        }
    }

    /** Runs [code] once the rules for pages like [url] are in place, nothing is loaded without them */
    private fun ready(url: String?, code: () -> Unit) {
        if (isClosed) return
        val local = url?.let(WebRules::host)?.let(WebRules::isLocal) == true
        if (hasRules && local == isLocal) return code()
        waiting = code
        isLocal = local
        val pictures = !options.loadPictures
        if (local && !pictures) {
            useRules(null)
            return
        }
        // The version is part of the name, so changed rules are compiled again
        MacObjects.rules("cloudstream-1-${if (local) "local" else "web"}-${if (pictures) "text" else "all"}", WebRules.contentRules(!local, pictures)) { list ->
            if (list == null) tell { events.onFailed(url.orEmpty(), "No rules") } else useRules(list)
        }
    }

    private fun useRules(list: Pointer?) {
        val controller = send(send(view ?: return, "configuration"), "userContentController")
        send(controller, "removeAllContentRuleLists")
        list?.let { send(controller, "addContentRuleList:", it) }
        hasRules = true
        waiting?.also { waiting = null }?.invoke()
    }

    private fun withView(code: (Pointer) -> Unit) = MacObjects.onMain { if (!isClosed) view?.let(code) }

    override fun load(url: String, headers: Map<String, String>) = withView { view ->
        fun address() = if (WebRules.isWebsite(url) || url == "about:blank") send(cls("NSURL"), "URLWithString:", string(url)) else null
        if (address() == null) {
            tell { events.onFailed(url, "Not a website") }
            return@withView
        }
        ready(url) {
            // Made here, what was made before may be gone by the time the rules are ready
            val address = address()
            val request = send(cls("NSMutableURLRequest"), "requestWithURL:", address)
            headers.forEach { (name, value) -> send(request, "setValue:forHTTPHeaderField:", string(value), string(name)) }
            asked = text(send(address, "absoluteString"))
            askedText = false
            send(view, "loadRequest:", request)
        }
    }

    override fun loadHtml(html: String, baseUrl: String?) = withView { view ->
        val base = baseUrl?.takeIf(WebRules::isWebsite)
        ready(base) {
            asked = base?.let { text(send(send(cls("NSURL"), "URLWithString:", string(it)), "absoluteString")) }
            askedText = true
            send(view, "loadHTMLString:baseURL:", string(html), base?.let { send(cls("NSURL"), "URLWithString:", string(it)) })
        }
    }

    override fun evaluate(script: String, onResult: (String) -> Unit) = withView { view ->
        send(view, "evaluateJavaScript:completionHandler:", string(script), MacObjects.block { result, _ ->
            val json = MacObjects.json(result) ?: "null"
            tell { onResult(json) }
        })
    }

    override fun setUserAgent(userAgent: String?) {
        customUserAgent = userAgent
        withView { send(it, "setCustomUserAgent:", userAgent?.let(::string)) }
    }

    override fun addBridge(bridge: Bridge) = withView { view ->
        val controller = send(send(view, "configuration"), "userContentController")
        if (bridges.isEmpty()) send(controller, "addScriptMessageHandler:name:", delegate, string(token))
        bridges[bridge.name] = bridge
        val source = WebRules.bridgeScript(token, "window.webkit.messageHandlers.$token.postMessage", listOf(bridge))
        val script = send(send(cls("WKUserScript"), "alloc"), "initWithSource:injectionTime:forMainFrameOnly:", string(source), 0L, 0)
        send(controller, "addUserScript:", script)
        send(script, "release")
    }

    override fun stop() = withView { send(it, "stopLoading") }
    override fun reload() = withView { send(it, "reload") }
    override fun goBack() = withView { send(it, "goBack") }
    override fun goForward() = withView { send(it, "goForward") }

    override suspend fun cookies(): List<PageCookie> = WebPages.engine()?.cookies(options.owner).orEmpty()
    override suspend fun userAgent(): String = WebPages.engine()?.userAgent() ?: MacWebEngine.DEFAULT_USER_AGENT

    override fun close() = MacObjects.onMain {
        if (isClosed) return@onMain
        isClosed = true
        waiting = null
        view?.let { view ->
            send(view, "stopLoading")
            send(view, "setNavigationDelegate:", null)
            send(view, "setUIDelegate:", null)
            if (MacObjects.responds(view, "_setResourceLoadDelegate:")) send(view, "_setResourceLoadDelegate:", null)
            val controller = send(send(view, "configuration"), "userContentController")
            send(controller, "removeAllUserScripts")
            // It would keep the delegate, and with it everything
            send(controller, "removeAllScriptMessageHandlers")
            send(view, "removeFromSuperview")
            send(view, "release")
        }
        view = null
        window?.let {
            send(it, "setDelegate:", null)
            send(it, "close")
            send(it, "autorelease")
        }
        window = null
        // The delegate itself, 16 bytes, is left: something on its way to it would end the app
        delegate?.let(MacObjects::unregister)
        teller.shutdown()
        answerer.shutdown()
    }

    // Everything below is called on the main thread

    private fun address(): String = text(send(send(view, "URL"), "absoluteString")).orEmpty()

    fun onNavigation(action: Pointer?, decide: Pointer?) {
        val request = send(action, "request")
        val url = text(send(send(request, "URL"), "absoluteString")).orEmpty()
        val frame = send(action, "targetFrame")
        val isMain = frame != null && MacObjects.bool(send(frame, "isMainFrame"))
        // Without a frame it is for a new window
        if (frame == null || MacObjects.bool(send(action, "shouldPerformDownload")) || !(WebRules.isWebsite(url) || WebRules.isInline(url))) {
            MacObjects.call(decide, 0L)
            return
        }
        val byApp = isMain && url == asked
        if (isMain) asked = null
        if (WebRules.isInline(url) || byApp && askedText) {
            MacObjects.call(decide, 1L)
            return
        }
        val navigation = page(request, isMain).copy(hasGesture = Pointer.nativeValue(send(action, "navigationType")) in 0L..1L)
        // The app decides on another thread, the page waits for it without holding up this one
        val kept = MacObjects.keep(decide)
        fun answer(allow: Boolean) = MacObjects.onMain {
            MacObjects.call(kept, if (allow) 1L else 0L)
            MacObjects.release(kept)
        }
        runCatching {
            answerer.execute {
                var allow = false
                try {
                    allow = (byApp || !isMain || events.mayNavigate(navigation)) && events.onRequest(navigation) != PageAnswer.Block
                } catch (t: Throwable) {
                    logError(t)
                } finally {
                    answer(allow)
                }
            }
        }.onFailure { answer(false) }
    }

    private fun page(request: Pointer?, isMain: Boolean, isRedirect: Boolean = false): PageRequest {
        val headers = MacObjects.json(send(request, "allHTTPHeaderFields"))?.let { json.readTree(it) }
            ?.fields()?.asSequence()?.associate { it.key to it.value.asText() }.orEmpty()
        if (customUserAgent == null) headers["User-Agent"]?.let(onUserAgent)
        val agent = customUserAgent ?: headers["User-Agent"] ?: MacWebEngine.DEFAULT_USER_AGENT
        return PageRequest(
            text(send(send(request, "URL"), "absoluteString")).orEmpty(), text(send(request, "HTTPMethod")) ?: "GET",
            WebRules.extensionHeaders(headers + ("User-Agent" to agent)), isMain, isRedirect,
        )
    }

    fun onResource(request: Pointer?, isRedirect: Boolean) {
        val seen = page(request, isMain = false, isRedirect = isRedirect)
        // Pages and frames were asked about before they were loaded
        val destination = MacObjects.json(send(request, "allHTTPHeaderFields"))?.let { json.readTree(it) }?.path("Sec-Fetch-Dest")?.asText()
        if (destination == "document" || destination == "iframe") return
        if (WebRules.isWebsite(seen.url)) tell { events.onRequest(seen) }
    }

    fun onStarted() {
        val url = address()
        tell { events.onStarted(url) }
    }

    fun onCommitted() {
        addressLabel?.let { send(it, "setStringValue:", string(address())) }
    }

    fun onFinished() {
        val url = address()
        // The view itself hears of the title a little later
        send(view, "evaluateJavaScript:completionHandler:", string("document.title"), MacObjects.block { result, _ ->
            val title = MacObjects.json(result)?.let { json.readTree(it).asText() }.orEmpty()
            tell { events.onFinished(url, title) }
        })
    }

    fun onFailed(error: Pointer?) {
        val message = text(send(error, "localizedDescription")).orEmpty()
        val url = address()
        tell { events.onFailed(url, message) }
    }

    fun onGone() {
        tell { events.onGone() }
    }

    fun onPrompt(text: String, done: Pointer?) {
        val call = if (text.startsWith(token)) WebRules.parseCall(text.removePrefix(token)) else null
        if (call == null) {
            MacObjects.call(done, null)
            return
        }
        val kept = MacObjects.keep(done)
        fun answer(result: String?) = MacObjects.onMain {
            MacObjects.call(kept, result?.let(::string))
            MacObjects.release(kept)
        }
        runCatching {
            answerer.execute {
                val result = runCatching { WebRules.toJson(events.onCall(call.first, call.second, call.third)) }.onFailure { logError(it) }
                answer(result.getOrNull())
            }
        }.onFailure { answer(null) }
    }

    fun onMessage(name: String, body: Pointer?) {
        // Asked for its class first: a page may send anything
        val content = body?.takeIf { MacObjects.bool(send(it, "isKindOfClass:", cls("NSString"))) }?.let(::text) ?: return
        if (name == token) {
            val call = WebRules.parseCall(content) ?: return
            tell { events.onCall(call.first, call.second, call.third) }
        } else if (name == MEDIA && WebRules.isWebsite(content)) {
            val headers = mapOf("User-Agent" to (customUserAgent ?: MacWebEngine.DEFAULT_USER_AGENT), "Referer" to address())
            tell { events.onRequest(PageRequest(content, "GET", headers, isMainFrame = false)) }
        }
    }

    companion object {
        private val json = ObjectMapper()
        private const val MEDIA = "cloudstreamMedia"
        private const val WIDTH = 1280.0
        private const val HEIGHT = 800.0
        private const val WINDOW_WIDTH = 900.0
        private const val WINDOW_HEIGHT = 720.0
        private const val HEADER = 78.0
        private const val PADDING = 14.0
        private val MEDIA_SCRIPT = """
            (function(){
                var seen = {};
                function tell(t) {
                    if (!t || !t.tagName) return;
                    var player = t.tagName == 'SOURCE' ? t.parentNode : t;
                    if (!player || !/^(VIDEO|AUDIO)$/.test(player.tagName)) return;
                    var all = [player.currentSrc, player.src].concat([].map.call(player.querySelectorAll('source'), function(s){ return s.src }));
                    all.forEach(function(url) {
                        if (!url || seen[url]) return;
                        seen[url] = true;
                        window.webkit.messageHandlers.$MEDIA.postMessage(url);
                    });
                }
                // A player in a hidden page may never start to load, its address is there before that
                new MutationObserver(function(changes) {
                    changes.forEach(function(change) {
                        tell(change.target);
                        [].forEach.call(change.addedNodes, function(node) {
                            tell(node);
                            if (node.querySelectorAll) [].forEach.call(node.querySelectorAll('video,audio'), tell);
                        });
                    });
                }).observe(document, { childList: true, subtree: true, attributes: true, attributeFilter: ['src'] });
                document.addEventListener('loadstart', function(e) { tell(e.target) }, true);
            })()
        """.trimIndent()
    }
}
