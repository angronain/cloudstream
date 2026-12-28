package com.lagradost.cloudstream4.desktop

import android.webkit.CookieManager
import android.webkit.DesktopCookies
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.network.WebPageHook
import com.lagradost.cloudstream3.network.WebPageSearch
import com.lagradost.cloudstream4.desktop.plugins.ExtensionClassLoader
import com.lagradost.cloudstream4.desktop.web.WebPages
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import java.io.File
import java.nio.file.Files
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame

/** What an extension does with cookies, loaded as one here */
class CookieUser : (String, String) -> Any? {
    private val killer = CloudflareKiller()

    override fun invoke(what: String, value: String): Any? = when (what) {
        "manager" -> CookieManager.getInstance()
        "read" -> CookieManager.getInstance().getCookie(value)
        "log in" -> CookieManager.getInstance().setCookie(value, "session=$value; Path=/")
        "killer" -> killer
        "search" -> WebPageSearch(Regex(value), emptyList(), null, null, null, 1_000)
        else -> null
    }
}

class ExtensionCookiesTest {
    private val folder = Files.createTempDirectory("cloudstream-extensions").toFile()

    init {
        TestHome.use()
        // Without a browser, what one was told is still there
        System.setProperty("cloudstream.web", "none")
        assumeTrue("Another test started a browser", WebPages.engine() == null)
    }

    @AfterTest
    fun clean() {
        runBlocking { DesktopCookies.forgetAll() }
        System.clearProperty("cloudstream.web")
        folder.deleteRecursively()
    }

    companion object {
        /** [CookieUser] as the code of an extension of its own */
        @Suppress("UNCHECKED_CAST")
        fun extension(folder: File, name: String): (String, String) -> Any? {
            val code = CookieUser::class.java.name
            val jar = File(folder, "$name.jar")
            JarOutputStream(jar.outputStream()).use {
                it.putNextEntry(JarEntry(code.replace('.', '/') + ".class"))
                it.write(CookieUser::class.java.getResourceAsStream("CookieUser.class")!!.readBytes())
            }
            // The one of the tests would be found first
            val parent = object : ClassLoader(CookieUser::class.java.classLoader) {
                override fun loadClass(name: String, resolve: Boolean): Class<*> = if (name == code) throw ClassNotFoundException(name) else super.loadClass(name, resolve)
            }
            return ExtensionClassLoader(jar, parent).loadClass(code).getDeclaredConstructor().newInstance() as (String, String) -> Any?
        }
    }

    @Test
    fun extensionsDoNotSeeEachOthersCookies() {
        val site = "https://site.example/"
        val a = extension(folder, "A")
        val b = extension(folder, "B")
        a("log in", site)
        assertEquals("session=$site", a("read", site))
        assertNull(b("read", site))
        assertNull(CookieManager.getInstance().getCookie(site))
        assertSame(a("manager", ""), a("manager", ""))
        assertNotEquals(a("manager", ""), b("manager", ""))
        // Still logged in after it was loaded again
        assertEquals("session=$site", extension(folder, "A")("read", site))
    }

    @Test
    fun aResolverRemembersWhoMadeIt() {
        val before = WebPageHook.current
        WebPages.install()
        try {
            val owner = (extension(folder, "A")("search", "x") as WebPageSearch).owner
            assertNotNull(owner)
            assertEquals(File(folder, "A.jar").path, owner)
        } finally {
            WebPageHook.current = before
        }
    }

    @Test
    fun allOfThemAreCleared() {
        val site = "https://site.example/"
        val a = extension(folder, "A")
        a("log in", site)
        val killer = a("killer", "") as CloudflareKiller
        killer.savedCookies["site.example"] = mapOf("cf_clearance" to "x")
        runBlocking { DesktopCookies.forgetAll() }
        assertNull(a("read", site))
        assertEquals(emptyMap(), killer.savedCookies)
    }
}
