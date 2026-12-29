package com.lagradost.cloudstream4.desktop.together

import com.lagradost.cloudstream4.together.Doing
import com.lagradost.cloudstream4.together.Evening
import com.lagradost.cloudstream4.together.HomePlace
import com.lagradost.cloudstream4.together.Invite
import com.lagradost.cloudstream4.together.MemberStatus
import com.lagradost.cloudstream4.together.Move
import com.lagradost.cloudstream4.together.MoveKind
import com.lagradost.cloudstream4.together.News
import com.lagradost.cloudstream4.together.NewsKind
import com.lagradost.cloudstream4.together.PersonState
import com.lagradost.cloudstream4.together.Reaction
import com.lagradost.cloudstream4.together.RoomState
import com.lagradost.cloudstream4.together.RoomTitle
import com.lagradost.cloudstream4.together.SourceWord
import com.lagradost.cloudstream4.together.Timeline
import com.lagradost.cloudstream4.together.TitleSource
import com.lagradost.cloudstream4.together.ToldSource
import java.io.DataInputStream
import java.security.MessageDigest
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Together with version 4.15, whose messages and links are in here as that version wrote them */
class RoomVersionsTest {
    private val film = RoomTitle("A Film", 2020, movie = true, tmdbId = 7, imdbId = "tt0000007")
    private val status = MemberStatus("Sam", 1_000, Doing.Playing, 60_000, 3_600_000, 2, 40, listOf(Move(3, MoveKind.Open, 0, film)), Reaction(1, 2), wantsMarks = true)
    private val state = RoomState(
        5_000, 1_000, 1_040, 1, 3, film, 1, true, Timeline(60_000, 4_000, true), 2,
        listOf(PersonState(0, "Alex", Doing.Playing, 3_600_000), PersonState(1, "Sam", Doing.Loading, 0, true, false, Reaction(1, 2))),
        listOf(News(1, NewsKind.Joined, "Sam")), false, null, "ABCDE12345", listOf(10, 400, 900),
    )
    private val oldStatus = bytes("01000353616d00000000000003e804000000000000ea60000000000036ee8000000000000000020000000000000028010000000000000003030000000000000000010006412046696c6d01000007e40101010000000701000974743030303030303700000100000001020100")
    private val oldState = bytes(
        "02000000000000138800000000000003e80000000000000410000000010000000000000003010006412046696c6d01000007e40101010000000701000974743030303030303700000000000000000001" +
            "01000000000000ea600000000000000fa001000000000000000202000004416c657804000000000036ee8000000001000353616d010000000000000000010001000000010201000000000000000100000353616d0000000000000000000001000a414243444531323334350100030aff87fff5",
    )
    private val oldLink = "https://relay.example/j#AUFCQ0RFMTIzNDUAAQIDBAUGBwgJCgsMDQ4PABVodHRwczovL3JlbGF5LmV4YW1wbGUBAAwxOTIuMTY4LjEuMjDDUHYEfHU"
    private val source = assertNotNull(TitleSource.of("An Extension", "https://repo.example/repo.json"))

    private fun bytes(hex: String) = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    /** It is not for other parts of the app, only what gets on the way is */
    private val wire = Class.forName("com.lagradost.cloudstream4.together.RoomWire")
    private fun call(name: String, argument: Any): Any? {
        val own = wire.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)
        return wire.getMethod(name, argument.javaClass).apply { isAccessible = true }.invoke(own, argument)
    }

    private fun write(message: Any) = call("write", message) as ByteArray

    @Test
    fun `messages of 4_15 are read, and say nothing of sources`() {
        assertEquals(status, call("readStatus", oldStatus))
        assertEquals(state, call("readState", oldState))
        assertNull((call("readState", oldState) as RoomState).asking, "so nobody is offered to ask")
    }

    @Test
    fun `4_15 finds all it knows at the same place, and what is new only behind it`() {
        for (new in listOf(write(status), write(status.copy(word = SourceWord(4, asks = true, source = source))))) assertTrue(new.size > oldStatus.size && new.copyOf(oldStatus.size).contentEquals(oldStatus))
        for (new in listOf(write(state), write(state.copy(asking = listOf(1), sources = listOf(ToldSource(0, source)))))) assertTrue(new.size > oldState.size && new.copyOf(oldState.size).contentEquals(oldState))
    }

    @Test
    fun `what is new arrives, and fits however much there is`() {
        val asks = status.copy(word = SourceWord(4, asks = true, source = source))
        assertEquals(asks, call("readStatus", write(asks)))
        val long = TitleSource("字".repeat(40), "https://repo.example/" + "a".repeat(179))
        val full = state.copy(
            title = film.copy(name = "字".repeat(200)), people = List(8) { PersonState(it, "字".repeat(24), Doing.Playing) }, news = List(6) { News(1, NewsKind.Joined, "字".repeat(24)) },
            marks = List(1_500) { it * 20 }, asking = List(8) { it }, sources = List(7) { ToldSource(it + 1, long) },
        )
        val bytes = write(full)
        assertEquals(full, call("readState", bytes))
        // What is sealed may be 8 KB with all around it
        assertTrue(bytes.size < 7_500, "${bytes.size}")
    }

    @Test
    fun `an address that leads somewhere else is not even shown`() {
        for (address in listOf("http://repo.example/a", "https://me:pw@repo.example/a", "https://repo.example/a?key=1", "https://repo.example/a#b", "https://192.168.1.1/a", "https://[::1]/a", "https://localhost/a", "https://nas.local/a",
            "https://nas/a", "https://repo.example/\u202Ea", "https://repo.example/" + "a".repeat(200), "file:///etc/passwd", "cloudstreamrepo://repo.example/a", "")) {
            assertNull(TitleSource.of("An Extension", address), address)
            val sent = status.copy(word = SourceWord(1, source = TitleSource("An Extension", address)))
            assertNull((call("readStatus", write(sent)) as MemberStatus?)?.word?.source, address)
        }
        assertEquals("A B", TitleSource.of(" A\u202E\nB ", "https://repo.example/a")?.name)
        assertNull(TitleSource.of("\u200B", "https://repo.example/a"))
    }

    @Test
    fun `a link of 4_15 is read, and one without a date is as it was`() {
        val invite = assertNotNull(Invite.read(oldLink))
        assertEquals(Invite("ABCDE12345", List(16) { it.toByte() }, "https://relay.example", listOf(HomePlace("192.168.1.20", 50_000))), invite)
        assertEquals(oldLink, invite.link())
    }

    /** As 4.15 does it: the sum at the end is over everything, and it stops to read after the places */
    private fun readAs415(link: String): List<Any> {
        val bytes = Base64.getUrlDecoder().decode(Regex("""(?:/j|cloudstreamtogether://join/?)#([A-Za-z0-9_-]{40,1200})""").find(link)!!.groupValues[1])
        val content = bytes.copyOf(bytes.size - 4)
        val sum = MessageDigest.getInstance("SHA-256").apply { update("CloudStream together invite".toByteArray()) }.digest(content).copyOf(4)
        assertTrue(sum.contentEquals(bytes.copyOfRange(content.size, bytes.size)))
        return DataInputStream(content.inputStream()).run {
            listOf(readUnsignedByte(), String(ByteArray(10).also(::readFully)), ByteArray(16).also(::readFully).toList(), readUTF(), List(readUnsignedByte()) { readUTF() to readUnsignedShort() })
        }
    }

    @Test
    fun `4_15 reads a link with a date as an ordinary one`() {
        val evening = Evening(1_800_000_000_000, RoomTitle("字".repeat(200), 2020, movie = true))
        val invite = Invite("ABCDE12345", List(16) { it.toByte() }, "https://relay.example", evening = evening)
        assertEquals(listOf(1, "ABCDE12345", List(16) { it.toByte() }, "https://relay.example", emptyList<Any>()), readAs415(invite.link()))
        val read = assertNotNull(Invite.read(invite.link())?.evening)
        assertEquals(evening.at, read.at)
        assertEquals(RoomTitle("字".repeat(80), 2020, movie = true), read.title)
        assertEquals(Evening(evening.at), Invite.read(invite.copy(relay = null, evening = Evening(evening.at)).link())?.evening)
    }
}
