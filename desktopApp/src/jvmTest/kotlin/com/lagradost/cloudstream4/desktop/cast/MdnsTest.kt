package com.lagradost.cloudstream4.desktop.cast

import java.net.InetAddress
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalStdlibApi::class)
class MdnsTest {
    /** Laid out like a Chromecast's answer: PTR, then TXT, SRV and A, with names pointing back into the packet */
    private val answer = (
        "0000840000000001000000030b5f676f6f676c6563617374045f746370056c6f63616c00000c000100000078002e2b4368726f6d65636173742d3031323334353637383961626364656630313233343536373839616263646566c00cc02e001080010000119400922369643d30313233343536373839616263646566303132333435363738396162636465660963643d41424344454603726d3d0576653d3035136d643d4368726f6d656361737420556c7472611269633d2f73657475702f69636f6e2e706e6712666e3d54c3a96cc3a92064752073616c6f6e0963613d3230313232310473743d300762733d46413846046e663d310372733dc02e0021800100000078002d000000001f492430313233343536372d383961622d636465662d303132332d343536373839616263646566c01dc10c00018001000000780004c0a8012a"
    ).hexToByteArray()

    private fun devices(vararg packets: ByteArray, sender: String? = null) = CastDeviceList().apply {
        packets.forEach { add(Mdns.parse(it), sender?.let(InetAddress::getByName)) }
    }.devices

    private fun record(name: String, type: Int, ttl: Long, data: ByteArray): ByteArray =
        name(name) + byteArrayOf(0, type.toByte(), 0, 1) + ByteArray(4) { (ttl shr (24 - 8 * it)).toByte() } +
            byteArrayOf((data.size shr 8).toByte(), data.size.toByte()) + data

    private fun name(name: String) = name.split('.').fold(ByteArray(0)) { all, label -> all + label.length.toByte() + label.toByteArray() } + 0

    private fun packet(vararg records: ByteArray) =
        byteArrayOf(0, 0, 0x84.toByte(), 0, 0, 0, 0, records.size.toByte(), 0, 0, 0, 0) + records.fold(ByteArray(0), ByteArray::plus)

    private fun text(vararg values: String) = values.fold(ByteArray(0)) { all, value -> all + value.toByteArray().size.toByte() + value.toByteArray() }
    private fun service(host: String, port: Int = 8009) = byteArrayOf(0, 0, 0, 0, (port shr 8).toByte(), port.toByte()) + name(host)

    private val instance = "Tv-1.${CastDiscovery.SERVICE}"

    @Test
    fun writesTheQuestion() = assertContentEquals(
        ("000000000001000000000000" + "0b5f676f6f676c6563617374" + "045f746370" + "056c6f63616c" + "00" + "000c" + "8001").hexToByteArray(),
        Mdns.query(CastDiscovery.SERVICE),
    )

    @Test
    fun findsTheDeviceInACompressedAnswer() = assertEquals(
        listOf(CastDevice("0123456789abcdef0123456789abcdef", "Télé du salon", "Chromecast Ultra", InetAddress.getByName("192.168.1.42"), 8009)),
        devices(answer),
    )

    @Test
    fun putsRecordsOfSeveralPacketsTogether() {
        val found = devices(
            packet(record("tv-1.local", Mdns.A, 120, byteArrayOf(10, 0, 0, 5))),
            packet(record(instance, Mdns.SRV, 120, service("TV-1.local", 9000))),
            packet(record(CastDiscovery.SERVICE, Mdns.PTR, 120, name(instance))),
        )
        assertEquals(listOf(CastDevice(instance.lowercase(), "tv-1", null, InetAddress.getByName("10.0.0.5"), 9000)), found)
    }

    @Test
    fun usesTheSenderWhenTheAddressIsLeftOut() {
        val packet = packet(record(CastDiscovery.SERVICE, Mdns.PTR, 120, name(instance)), record(instance, Mdns.SRV, 120, service("tv-1.local")))
        assertEquals("192.168.1.7", devices(packet, sender = "192.168.1.7").single().address.hostAddress)
        assertEquals(emptyList(), devices(packet))
    }

    @Test
    fun leavesOutSpeakersPublicAddressesAndOtherServices() {
        fun found(service: String = CastDiscovery.SERVICE, capabilities: Int = 5, address: ByteArray = byteArrayOf(192.toByte(), 168.toByte(), 1, 9)) = devices(
            packet(
                record(service, Mdns.PTR, 120, name("Tv-1.$service")),
                record("Tv-1.$service", Mdns.SRV, 120, service("tv-1.local")),
                record("Tv-1.$service", Mdns.TXT, 120, text("fn=TV", "ca=$capabilities")),
                record("tv-1.local", Mdns.A, 120, address),
            )
        ).size
        assertEquals(1, found())
        assertEquals(0, found(capabilities = 4))
        assertEquals(0, found(address = byteArrayOf(8, 8, 8, 8)))
        assertEquals(0, found(service = "_airplay._tcp.local"))
    }

    @Test
    fun forgetsDevicesThatSayGoodbye() =
        assertEquals(emptyList(), devices(answer, packet(record(CastDiscovery.SERVICE, Mdns.PTR, 0, name("Chromecast-0123456789abcdef0123456789abcdef.${CastDiscovery.SERVICE}")))))

    @Test
    fun survivesBrokenPackets() {
        // A name pointing at itself, two pointing at each other, one longer than the packet
        val header = "000084000000000100000000"
        listOf("c00c", "0161c00c", "c00ec00c", "3f61", "80", "", "c0ff").forEach { assertEquals(emptyList(), Mdns.parse((header + it + "000c00010000007800020000").hexToByteArray())) }
        // Cut anywhere, and with random bytes changed
        for (length in 0..answer.size) Mdns.parse(answer.copyOf(length))
        assertTrue(Mdns.parse(answer.copyOf(answer.size - 1)).size == 3)
        val random = Random(1)
        repeat(20_000) {
            val broken = answer.copyOf()
            repeat(random.nextInt(1, 6)) { broken[random.nextInt(broken.size)] = random.nextInt().toByte() }
            devices(broken)
        }
        // Someone else's question
        assertEquals(emptyList(), Mdns.parse(Mdns.query(CastDiscovery.SERVICE)))
    }
}
