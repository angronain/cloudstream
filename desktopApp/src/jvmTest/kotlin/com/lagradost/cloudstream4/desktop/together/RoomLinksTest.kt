package com.lagradost.cloudstream4.desktop.together

import com.lagradost.cloudstream4.together.Ending
import com.lagradost.cloudstream4.together.Evening
import com.lagradost.cloudstream4.together.GuestRoom
import com.lagradost.cloudstream4.together.HomePlace
import com.lagradost.cloudstream4.together.Invite
import com.lagradost.cloudstream4.together.LinkTrouble
import com.lagradost.cloudstream4.together.MoveKind
import com.lagradost.cloudstream4.together.PlannedEvening
import com.lagradost.cloudstream4.together.RelayAddress
import com.lagradost.cloudstream4.together.RoomSession
import com.lagradost.cloudstream4.together.RoomTitle
import okhttp3.OkHttpClient
import org.junit.Assume.assumeTrue
import java.io.File
import java.net.DatagramSocket
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Real connections, all of them on 127.0.0.1 */
class RoomLinksTest {
    private val client = OkHttpClient()
    private val film = RoomTitle("A Film", 2020, movie = true)
    private val sessions = mutableListOf<RoomSession>()
    private var relay: Process? = null
    /** Another one than the app's, which could be running on this computer */
    private val searchPort = DatagramSocket().use { it.localPort }

    @AfterTest
    fun close() {
        sessions.forEach { it.close() }
        relay?.destroy()
        client.dispatcher.executorService.shutdown()
    }

    /** The relay as it would run at Cloudflare, with a stand-in for what is around it. Left out where there is no Node. */
    private fun startRelay(port: Int = 0, isOpen: Boolean = false): RelayAddress {
        val script = File("../relay/test/local.js").canonicalFile
        val node = (System.getenv("PATH").orEmpty().split(File.pathSeparator) + "/opt/homebrew/bin" + "/usr/local/bin").map { File(it, "node") }.firstOrNull { it.canExecute() }
        assumeTrue("Needs Node", node != null && script.exists())
        val process = ProcessBuilder(node!!.path, script.path).apply { environment() += mapOf("PORT" to "$port", "ROOM_KEY" to "the-key", "OPEN_ROOMS" to if (isOpen) "yes" else "no") }.redirectError(ProcessBuilder.Redirect.INHERIT).start()
        relay = process
        val chosen = process.inputReader().readLine().toInt()
        return assertNotNull(RelayAddress.read("http://127.0.0.1:$chosen/#the-key", allowPlain = true))
    }

    private fun host(relay: RelayAddress? = null) = RoomSession.host("Alex", client, relay, onlyHere = true, searchPort).also { sessions += it }
    private fun join(invite: Invite, port: Int = searchPort) = RoomSession.join("Sam", client, invite, onlyHere = true, port).also { sessions += it }

    private fun waitFor(what: String, seconds: Int = 10, check: () -> Boolean) {
        val end = System.nanoTime() + seconds * 1_000_000_000L
        while (!check()) {
            assertTrue(System.nanoTime() < end, "Waited in vain for: $what")
            Thread.sleep(10)
        }
    }

    private val RoomSession.guest get() = room as GuestRoom

    /** How long a move of the guest takes until the host has it, and back until the guest knows */
    private fun delays(host: RoomSession, guest: RoomSession): List<Double> = List(8) { i ->
        val before = host.room.state!!.jump
        val start = System.nanoTime()
        guest.room.move(MoveKind.Seek, (i + 1) * 60_000L)
        waitFor("the jump") { guest.room.state!!.jump > before }
        val took = (System.nanoTime() - start) / 1e6
        // Two jumps at the same time count as one
        Thread.sleep(5)
        took
    }.sorted()

    @Test
    fun `at home the code alone is enough`() {
        val host = host()
        assertNull(host.invite!!.relay)
        val guest = join(assertNotNull(Invite.read(host.invite!!.code)))
        waitFor("joining") { guest.guest.hasJoined }
        assertTrue(guest.guest.isDirect)
        host.room.move(MoveKind.Open, title = film)
        waitFor("the title") { guest.room.state?.title == film }
        println("at home and back: ${delays(host, guest).let { "%.1f ms, at most %.1f".format(it[4], it.last()) }}")
        host.close()
        waitFor("the end") { guest.room.ending == Ending.Closed }
    }

    @Test
    fun `an evening that was planned is found at home without a relay`() {
        val plan = PlannedEvening.plan(Evening(System.currentTimeMillis()), null, "")
        val guest = join(assertNotNull(Invite.read(plan.invite.link())))
        RoomSession.host("Alex", client, null, onlyHere = true, searchPort, plan.copy(openings = 1)).also { sessions += it }
        waitFor("joining", 20) { guest.guest.hasJoined }
    }

    @Test
    fun `strangers on the network get nowhere`() {
        val host = host()
        val place = host.invite!!.places.single()
        Socket(place.host, place.port).use { socket ->
            repeat(3) { socket.getOutputStream().write(byteArrayOf(1, 0) + ByteArray(256) { 1 }) }
            socket.soTimeout = 5_000
            assertEquals(-1, runCatching { socket.getInputStream().read() }.getOrDefault(-1))
        }
        val guest = join(Invite(host.invite!!.code.reversed(), places = listOf(place)))
        Thread.sleep(1_500)
        assertTrue(!guest.guest.hasJoined)
        assertEquals(1, host.room.state!!.people.size)
    }

    @Test
    fun `over the relay, with a link, and again after it was away`() {
        val address = startRelay()
        val host = host(address)
        waitFor("the relay") { host.relayTrouble == null && client.dispatcher.runningCallsCount() > 0 }
        val link = host.invite!!.link()
        assertTrue(link.startsWith("${address.url}/j#"))
        val read = assertNotNull(Invite.read("Come and watch! $link see you", allowPlain = true))
        // From somewhere else, where the places at home lead nowhere
        val guest = join(read.copy(places = emptyList()), DatagramSocket().use { it.localPort })
        waitFor("joining") { guest.guest.hasJoined }
        assertTrue(!guest.guest.isDirect)
        host.room.move(MoveKind.Open, title = film)
        waitFor("the title") { guest.room.state?.title == film }
        println("over the relay on this computer and back: ${delays(host, guest).let { "%.1f ms, at most %.1f".format(it[4], it.last()) }}")

        relay!!.destroyForcibly().waitFor()
        waitFor("noticing", 25) { guest.relayTrouble == LinkTrouble.Unreachable && host.relayTrouble == LinkTrouble.Unreachable }
        // It forgot the room, the host opens it again
        startRelay(address.url.substringAfterLast(':').toInt())
        waitFor("coming back", 40) { guest.relayTrouble == null && host.relayTrouble == null }
        val before = host.room.state!!.jump
        guest.room.move(MoveKind.Seek, 5_000_000)
        waitFor("a move after it", 15) { host.room.state!!.jump > before }
    }

    @Test
    fun `who is removed over the relay stays out and the others change to the new code`() {
        val host = host(startRelay())
        val invite = host.invite!!.copy(places = emptyList())
        waitFor("the relay") { host.relayTrouble == null }
        val away = DatagramSocket().use { it.localPort }
        val sam = join(invite, away)
        waitFor("Sam") { sam.guest.hasJoined }
        val kim = join(invite, away)
        waitFor("Kim") { kim.guest.hasJoined }
        val id = host.room.state!!.people.first { it.name == "Sam" }.id
        thread { host.remove(id) }.join()
        waitFor("being removed") { sam.room.ending == Ending.Removed }
        assertNotEquals(invite.code, host.invite!!.code)
        waitFor("the new code") { kim.guest.secrets.code == host.invite!!.code && kim.relayTrouble == null }
        kim.room.move(MoveKind.Open, title = film)
        waitFor("a move after it") { host.room.state!!.title == film }
        val again = join(invite, away)
        val friend = join(host.invite!!.copy(places = emptyList()), away)
        waitFor("a friend with the new code") { friend.guest.hasJoined }
        assertTrue(!again.guest.hasJoined)
    }

    @Test
    fun `an evening that was planned is opened with the code of its invite, also twice`() {
        val address = startRelay()
        // Made days before, and kept in a file since then
        val plan = PlannedEvening.plan(Evening(System.currentTimeMillis() + 60_000, film), address, "")
        val invite = assertNotNull(Invite.read(plan.invite.link(), allowPlain = true))
        assertEquals(film, invite.evening?.title)
        val away = DatagramSocket().use { it.localPort }
        // Somebody is early
        val sam = join(invite, away)
        waitFor("no room yet") { sam.relayTrouble == LinkTrouble.NoRoom }
        val first = RoomSession.host("Alex", client, address, onlyHere = true, searchPort, plan.copy(openings = 1)).also { sessions += it }
        assertEquals(plan.invite.code, first.invite!!.code)
        assertEquals(plan.invite.hostPrint, first.invite!!.hostPrint)
        waitFor("Sam", 20) { sam.guest.hasJoined }
        repeat(5) { first.room.move(MoveKind.Seek, it * 60_000L) }
        first.room.move(MoveKind.Open, title = film)
        waitFor("the title") { sam.room.state?.title == film }

        // The host's app was closed by force: the relay still knows the room, and Sam is still in it
        val lost = first.javaClass.getDeclaredField("isClosed").apply { isAccessible = true }
        lost.set(first, true)
        first.javaClass.getDeclaredField("relayLink").apply { isAccessible = true }.get(first).let { it.javaClass.getMethod("close", Boolean::class.java).invoke(it, false) }
        val second = RoomSession.host("Alex", client, address, onlyHere = true, DatagramSocket().use { it.localPort }, plan.copy(openings = 2)).also { sessions += it }
        waitFor("Sam again", 20) { second.room.state!!.people.any { it.name == "Sam" } }
        val next = film.copy(name = "Another Film")
        second.room.move(MoveKind.Open, title = next)
        waitFor("the next title", 20) { sam.room.state?.title == next }
    }

    @Test
    fun `it says what is wrong with the relay`() {
        val address = startRelay()
        val wrong = host(address.copy(key = "guessed"))
        waitFor("the wrong key") { wrong.relayTrouble == LinkTrouble.WrongKey }
        val nowhere = join(Invite("ABCDE12345", relay = address.url), DatagramSocket().use { it.localPort })
        waitFor("no room") { nowhere.relayTrouble == LinkTrouble.NoRoom }
        // Somebody else's server that answers like Cloudflare does when the day's share is used up
        ServerSocket(0, 5, java.net.InetAddress.getLoopbackAddress()).use { server ->
            thread(isDaemon = true) {
                runCatching {
                    while (true) server.accept().use { socket ->
                        val input = socket.getInputStream().bufferedReader()
                        while (!input.readLine().isNullOrEmpty()) Unit
                        socket.getOutputStream().write("HTTP/1.1 429 Too Many Requests\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    }
                }
            }
            val spent = host(RelayAddress("http://127.0.0.1:${server.localPort}", "the-key"))
            waitFor("the quota") { spent.relayTrouble == LinkTrouble.OverQuota }
            // At home it goes on without
            val guest = join(Invite.read(spent.invite!!.code)!!)
            waitFor("joining at home") { guest.guest.hasJoined }
        }
    }

    @Test
    fun `an invite only leads into the home network`() {
        val invite = host().invite!!
        val link = invite.link()
        assertTrue(link.startsWith("cloudstreamtogether://join#"))
        assertEquals(1, Invite.read(link, allowPlain = true)!!.places.size)
        assertEquals(emptyList(), Invite.read(link)!!.places, "not to this computer itself")
        fun places(host: String, port: Int) = Invite.read(invite.copy(places = listOf(HomePlace(host, port))).link())!!.places.size
        assertEquals(1, places("192.168.1.20", 50_000))
        assertEquals(0, places("192.168.1.1", 80))
        assertEquals(0, places("8.8.8.8", 50_000))
        assertEquals(0, places("example.com", 50_000))
        assertNull(Invite.read(link.dropLast(1)))
        assertNull(Invite.read(link.replace('A', 'B').replace('a', 'c')))
        assertNull(Invite.read("https://example.com/j"))
        assertEquals("ABC0E12145", Invite.read(" abcoe-12i45 ")!!.code)
        assertEquals("https://own.example", Invite.read("ABCDE12345", relay = "https://own.example")!!.relay)
        assertNull(Invite.read(invite.copy(relay = "http://example.com").link()))
    }

    @Test
    fun `nobody needs a key for a relay that is for everybody`() {
        val relay = startRelay(isOpen = true).copy(key = "")
        val host = host(relay)
        waitFor("the relay") { host.relayTrouble == null }
        // Only over the relay, and with nothing but the code
        val guest = join(assertNotNull(Invite.read(host.invite!!.code, relay.url, allowPlain = true)), DatagramSocket().use { it.localPort })
        waitFor("joining") { guest.guest.hasJoined }
        assertEquals(false, guest.guest.isDirect)
        this.relay?.destroy()
        val closed = host(startRelay().copy(key = ""))
        waitFor("the refusal") { closed.relayTrouble == LinkTrouble.WrongKey }
    }

    @Test
    fun `what the setting of the relay means`() {
        assertEquals(RelayAddress.BUILT_IN, RelayAddress.chosen(" "))
        assertEquals(RelayAddress.BUILT_IN, RelayAddress.read(RelayAddress.BUILT_IN.text()))
        assertNull(RelayAddress.chosen(" Off"))
        assertEquals(RelayAddress("https://a.example", "k"), RelayAddress.chosen("a.example/#k"))
    }

    @Test
    fun `the address of a relay`() {
        assertEquals(RelayAddress("https://together.me.workers.dev", "s3cret"), RelayAddress.read(" together.me.workers.dev/#s3cret "))
        assertEquals(RelayAddress("https://a.example:8443"), RelayAddress.read("https://a.example:8443/"))
        listOf("", "http://a.example", "https://me@a.example", "https://a.example/path", "https://a.example/?q=1", "file:///etc", "a b").forEach { assertNull(RelayAddress.read(it), it) }
        assertNull(RelayAddress.read("http://127.0.0.1:80"))
    }
}
