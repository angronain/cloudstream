package com.lagradost.cloudstream4.desktop.sync

import com.lagradost.cloudstream4.desktop.cast.Mdns
import com.lagradost.cloudstream4.sync.SyncAddress
import com.lagradost.cloudstream4.sync.SyncProtocol
import org.junit.Test
import java.net.Inet4Address
import java.net.InetAddress
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PhoneSyncAnnouncerTest {
    private val service = PhoneSyncService("Anna's PC é", 47218, "0a1b2c3d")

    @Test
    fun answersCanBeRead() {
        val address = InetAddress.getByName("192.168.1.20") as Inet4Address
        val records = Mdns.parse(service.answer(address))
        assertEquals(4, records.size)
        val pointer = records.filterIsInstance<Mdns.Pointer>().single()
        assertEquals("_cloudstream._tcp.local", pointer.name)
        assertEquals(service.instance, pointer.target)
        val target = records.filterIsInstance<Mdns.Service>().single()
        assertEquals(47218, target.port)
        assertEquals("Anna's PC é", records.filterIsInstance<Mdns.Text>().single().values["name"])
        assertEquals(address, records.filterIsInstance<Mdns.Address>().single { it.name == target.host }.address)
        assertTrue(Mdns.parse(service.answer(address, ttl = 0)).all { it.ttl == 0L })
    }

    @Test
    fun onlyQuestionsAboutItAreAnswered() {
        fun asked(name: String) = Mdns.query(name).let { service.isAsked(it, it.size) }
        assertTrue(asked("_cloudstream._tcp.local"))
        assertTrue(asked("_CloudStream._tcp.LOCAL"))
        assertTrue(asked(service.instance))
        assertTrue(!asked("_googlecast._tcp.local"))
        val answer = service.answer(InetAddress.getByName("192.168.1.20") as Inet4Address)
        assertTrue(!service.isAsked(answer, answer.size))
    }

    @Test
    fun brokenPacketsAreIgnored() {
        val good = Mdns.query("_cloudstream._tcp.local")
        for (length in 0 until good.size - 6) assertTrue(!service.isAsked(good, length))
        val random = Random(1)
        repeat(2_000) {
            val packet = random.nextBytes(random.nextInt(60)).also { bytes -> if (bytes.size > 2) bytes[2] = 0 }
            service.isAsked(packet, packet.size)
        }
        // A name that points at itself
        val loop = byteArrayOf(0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0xC0.toByte(), 12, 0, 12, 0, 1)
        assertTrue(!service.isAsked(loop, loop.size))
    }

    @Test
    fun typedAddresses() {
        assertEquals(SyncAddress("192.168.1.20", SyncProtocol.PORT), SyncAddress.parse(" 192.168.1.20 "))
        assertEquals(SyncAddress("192.168.1.20", 5000), SyncAddress.parse("192.168.1.20:5000"))
        assertEquals(SyncAddress("annas-pc.local"), SyncAddress.parse("annas-pc.local"))
        assertEquals(SyncAddress("fe80::1"), SyncAddress.parse("fe80::1"))
        assertEquals(SyncAddress("fe80::1", 5000), SyncAddress.parse("[fe80::1]:5000"))
        listOf("", "a b", "192.168.1.20:", "192.168.1.20:0", "192.168.1.20:99999", "x/y").forEach { assertNull(SyncAddress.parse(it), it) }
        listOf("192.168.1.20", "192.168.1.20:5000", "[fe80::1]:5000").forEach { assertEquals(it, SyncAddress.parse(it).toString()) }
    }
}
