package com.lagradost.cloudstream4.desktop.together

import com.lagradost.cloudstream4.together.Invite
import java.io.File
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InviteLinksTest {
    // Not in the build folder, whose name is too long for such a socket
    private val folder = Files.createTempDirectory("cs").toFile()
    private val link = Invite("ABCDE12345", List(16) { it.toByte() }).link()

    @AfterTest
    fun clean() {
        folder.deleteRecursively()
    }

    @Test
    fun `a second start gives its link to the first one`() {
        val file = File(folder, "links")
        assertFalse(LinkHandover(file).give(link), "nobody is there")
        val links = LinkedBlockingQueue<String>()
        assertTrue(LinkHandover(file).listen(links::add))
        assertTrue(LinkHandover(file).give(link))
        assertEquals(link, links.poll(5, TimeUnit.SECONDS))
        assertFalse(LinkHandover(file).listen { }, "a second copy leaves them to the first")
        assertFalse(LinkHandover(file).give("a".repeat(5_000)))
        // One that connects and says nothing does not keep the next one out for long
        SocketChannel.open(UnixDomainSocketAddress.of(file.toPath())).use {
            it.write(ByteBuffer.wrap("cloud".toByteArray()))
            assertTrue(LinkHandover(file).give(link))
        }
        assertEquals(link, links.poll(5, TimeUnit.SECONDS))
        assertNull(links.poll())
    }

    @Test
    fun `what an app that was closed by force left behind is no hindrance`() {
        val file = File(folder, "links")
        ServerSocketChannel.open(StandardProtocolFamily.UNIX).use { it.bind(UnixDomainSocketAddress.of(file.toPath())) }
        assertTrue(file.exists())
        assertFalse(LinkHandover(file).give(link))
        val links = LinkedBlockingQueue<String>()
        assertTrue(LinkHandover(file).listen(links::add))
        assertTrue(LinkHandover(file).give(link))
        assertEquals(link, links.poll(5, TimeUnit.SECONDS))
    }

    @Test
    fun `only an invite counts among the arguments`() {
        assertEquals(link, LinkHandover.linkIn(arrayOf("--something", link)))
        assertEquals(link.replace("join#", "join/#"), LinkHandover.linkIn(arrayOf(link.replace("join#", "join/#"))))
        for (other in listOf("", "ABCDE12345", "https://relay.example/j#" + link.substringAfter('#'), "cloudstreamtogether://join#abc", "cloudstreamtogether://settings", "file:///etc/passwd")) assertNull(LinkHandover.linkIn(arrayOf(other)), other)
    }

    private class FakeRegistry(var command: String? = null) : LinkRegistry {
        override fun command() = command
        override fun register(command: String) { this.command = command }
    }

    @Test
    fun `Windows is told once, and other programs keep what they have`() {
        val own = """C:\Users\Kim Lee\AppData\Local\CloudStream\CloudStream.exe"""
        val registry = FakeRegistry()
        assertTrue(WindowsLinks(registry) { it == own }.register(own))
        assertEquals("\"$own\" \"%1\"", registry.command)
        assertFalse(WindowsLinks(registry) { it == own }.register(own))
        // It was installed somewhere else before
        val now = """D:\CloudStream\CloudStream.exe"""
        assertTrue(WindowsLinks(registry) { it == now }.register(now))
        for (other in listOf("\"C:\\Other\\other.exe\" -- \"%1\"", "C:\\Program Files\\Other\\Other.exe %1", "something of another kind")) {
            val taken = FakeRegistry(other)
            assertFalse(WindowsLinks(taken) { "ther" in it }.register(own))
            assertEquals(other, taken.command)
        }
        assertFalse(WindowsLinks(FakeRegistry()) { false }.register("""C:\100%1\CloudStream.exe"""))
    }

    @Test
    fun `Linux is told once, and other programs keep what they have`() {
        val shared = File(folder, "shared")
        val home = File(folder, "home")
        val said = mutableListOf<List<String>>()
        var default = ""
        fun links(exists: (String) -> Boolean = { true }) = LinuxLinks({ command ->
            said += command
            if (command[1] == "query") "$default\n" else "".also { default = command[2] }
        }, home, listOf(shared), exists)
        assertTrue(links().register("/opt/cloudstream/bin/CloudStream"))
        assertEquals(listOf("xdg-mime", "default", "cloudstream-together.desktop", "x-scheme-handler/cloudstreamtogether"), said.last())
        val file = File(home, "applications/cloudstream-together.desktop")
        assertTrue("\nExec=\"/opt/cloudstream/bin/CloudStream\" %u\n" in file.readText())
        said.clear()
        assertFalse(links().register("/opt/cloudstream/bin/CloudStream"))
        assertEquals(0, said.size)
        assertTrue(links { "opt" !in it }.register("/usr/lib/cloudstream/bin/CloudStream"))
        // Another program has them. Once it is gone, they are free again.
        file.delete()
        default = "other.desktop"
        File(shared, "applications").mkdirs()
        val other = File(shared, "applications/other.desktop").apply { writeText("[Desktop Entry]") }
        assertFalse(links().register("/opt/cloudstream/bin/CloudStream"))
        assertFalse(file.exists())
        other.delete()
        assertTrue(links().register("/opt/cloudstream/bin/CloudStream"))
        // Without xdg-mime nothing breaks
        file.delete()
        assertFalse(LinuxLinks({ null }, home, listOf(shared)) { true }.register("/opt/cloudstream/bin/CloudStream"))
    }

    @Test
    fun `a program in a folder with an odd name is named right`() {
        // As the specification of these files wants it: quoted, and each backslash twice more
        assertEquals("Exec=\"/a b/\\\\\$x\\\\\"y\\\\`z/100%%/App\" %u", LinuxLinks.entryFor("/a b/\$x\"y`z/100%/App")!!.lines()[5])
        for (program in listOf("/opt/cloudstream/bin/CloudStream", "/a b/\$x\"y`z/100%/App", "/back\\slash/App")) assertEquals(program, LinuxLinks.programOf(LinuxLinks.entryFor(program)!!))
        assertNull(LinuxLinks.entryFor("/a\nExec=evil"))
        assertNull(LinuxLinks.programOf("[Desktop Entry]\nName=x"))
    }
}
