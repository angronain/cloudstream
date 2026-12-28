package com.lagradost.cloudstream4.desktop.web

import com.fasterxml.jackson.databind.ObjectMapper
import java.net.URI

/** The decisions about web pages that need no browser */
internal object WebRules {
    private val json = ObjectMapper()

    fun host(url: String): String? =
        Regex("""^[a-zA-Z][a-zA-Z0-9+.-]*://(?:[^/?#@]*@)?(\[[^\]]*]|[^/?#:]*)""").find(url)?.groupValues?.get(1)?.lowercase()?.trimEnd('.')?.ifEmpty { null }

    /** Only websites: no files, no other apps, nothing of the browser itself */
    fun isWebsite(url: String): Boolean {
        val scheme = url.substringBefore(':', "").lowercase()
        return (scheme == "http" || scheme == "https") && host(url) != null
    }

    /** What a page may show inside itself without asking a server */
    fun isInline(url: String): Boolean =
        url.isEmpty() || url.startsWith("about:blank") || url.startsWith("about:srcdoc") || url.startsWith("data:") || url.startsWith("blob:")

    /** This computer and the devices around it, which a website has no business with */
    fun isLocal(host: String): Boolean {
        val name = host.trim('[', ']').lowercase().trimEnd('.')
        if (name == "localhost" || name.endsWith(".localhost") || name.endsWith(".local")) return true
        // An address with colons is IPv6, no website is linked to by one
        if (':' in name) return true
        val parts = name.split('.').map { it.toIntOrNull() ?: return false }
        if (parts.size != 4) return true
        return when (parts[0]) {
            0, 10, 127 -> true
            169 -> parts[1] == 254
            172 -> parts[1] in 16..31
            192 -> parts[1] == 168
            else -> false
        }
    }

    /** The same as [isLocal] for macOS, whose rules only know simple patterns. [pictures] also leaves out what a hidden page does not need */
    fun contentRules(local: Boolean, pictures: Boolean): String {
        val rules = mutableListOf<Map<String, Any>>()
        fun block(filter: String, vararg types: String) {
            val trigger = mutableMapOf<String, Any>("url-filter" to filter)
            if (types.isNotEmpty()) trigger["resource-type"] = types.toList()
            rules += mapOf("trigger" to trigger, "action" to mapOf("type" to "block"))
        }
        if (local) {
            val start = "^[a-z]+://"
            listOf(
                "127\\.", "10\\.", "0\\.", "192\\.168\\.", "169\\.254\\.", "172\\.1[6-9]\\.", "172\\.2[0-9]\\.", "172\\.3[01]\\.", "\\[",
                "localhost[:/]", "[^/]*\\.localhost[:/]", "[^/]*\\.local[:/]",
            ).forEach { block(start + it) }
        }
        if (pictures) block(".*", "image", "font", "media")
        return json.writeValueAsString(rules)
    }

    /**
     * What Android tells extensions about a request. Browsers add headers about themselves that only fit their own
     * requests, and with an Accept-Encoding of its own a request made from this gives packed bytes.
     */
    fun extensionHeaders(headers: Map<String, String>): Map<String, String> = headers.filterKeys { name ->
        val key = name.lowercase()
        key !in setOf("accept-encoding", "cookie", "host", "connection", "content-length", "range", "priority", "upgrade-insecure-requests") &&
            !key.startsWith("sec-fetch-") && !key.startsWith(":")
    }

    /** Cookies a browser would send to [url] */
    fun cookiesFor(url: String, cookies: List<PageCookie>): List<PageCookie> {
        val host = host(url) ?: return emptyList()
        val path = runCatching { URI(url).rawPath }.getOrNull()?.ifEmpty { null } ?: "/"
        return cookies.filter { cookie ->
            val domain = cookie.domain.lowercase()
            val hostMatches = if (domain.startsWith(".")) host == domain.drop(1) || host.endsWith(domain) else host == domain
            val pathMatches = path == cookie.path || path.startsWith(cookie.path.trimEnd('/') + "/")
            hostMatches && pathMatches && (!cookie.secure || url.startsWith("https:", ignoreCase = true))
        }
    }

    /** A Set-Cookie text as given to CookieManager, null if it has no name */
    fun parseCookie(url: String, text: String): PageCookie? {
        val host = host(url) ?: return null
        val parts = text.split(';').map { it.trim() }
        val name = parts[0].substringBefore('=', "").trim().ifEmpty { return null }
        val rest = parts.drop(1).associate { it.substringBefore('=').trim().lowercase() to it.substringAfter('=', "").trim() }
        val domain = rest["domain"]?.trimStart('.')?.lowercase()?.ifEmpty { null }
        // Not for a site the address does not belong to
        if (domain != null && host != domain && !host.endsWith(".$domain")) return null
        return PageCookie(
            name, parts[0].substringAfter('=').trim(), domain?.let { ".$it" } ?: host,
            rest["path"]?.takeIf { it.startsWith("/") } ?: "/", "secure" in rest, "httponly" in rest,
        )
    }

    /** If a Set-Cookie text removes the cookie, the way to do that without a method for it */
    fun isRemoval(text: String): Boolean = Regex(""";\s*max-age\s*=\s*(0|-\d+)\s*(;|$)""", RegexOption.IGNORE_CASE).containsMatchIn(text) ||
        Regex(""";\s*expires\s*=[^;]*\b(19\d\d|200\d)\b""", RegexOption.IGNORE_CASE).containsMatchIn(text)

    /**
     * Puts objects with the methods of [bridges] in the page. A method with a result asks with a prompt, the only thing
     * a page waits for, and the others tell [post] and go on. [token] tells these prompts from the page's own.
     */
    fun bridgeScript(token: String, post: String, bridges: Collection<Bridge>): String = buildString {
        append("(function(){var J=JSON.stringify,P=JSON.parse,ask=window.prompt?window.prompt.bind(window):function(){return null};")
        append("function L(a){return [].slice.call(a)}")
        bridges.forEach { bridge ->
            append("(function(){var o={},n=").append(quote(bridge.name)).append(";")
            bridge.methods.forEach { (method, returns) ->
                val call = "J({n:n,m:${quote(method)},a:L(arguments)})"
                append("o[").append(quote(method)).append("]=function(){")
                if (returns) append("var r=ask(").append(quote(token)).append("+").append(call).append(");return r==null?undefined:P(r)};")
                else append(post).append("(").append(call).append(")};")
            }
            append("window[n]=o})();")
        }
        append("})()")
    }

    /** A call made by [bridgeScript]: the object, the method and what it was given */
    fun parseCall(text: String): Triple<String, String, List<Any?>>? = runCatching {
        val call = json.readTree(text)
        val arguments = call.path("a").map { json.convertValue(it, Any::class.java) }
        Triple(call.path("n").asText(), call.path("m").asText(), arguments)
    }.getOrNull()

    fun quote(text: String): String = json.writeValueAsString(text)
    fun toJson(value: Any?): String = json.writeValueAsString(value)
}
