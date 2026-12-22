package com.lagradost.cloudstream4.desktop.cast

import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

@OptIn(ExperimentalStdlibApi::class)
class CastMessageTest {
    private val connect = CastMessage("sender-0", "receiver-0", "urn:x-cast:com.google.cast.tp.connection", """{"type":"CONNECT"}""")

    /** Built by hand from cast_channel.proto, not with the code under test */
    private val connectFrame = ("000000580800120873656e6465722d301a0a72656365697665722d30222875726e3a782d636173743a636f6d2e676f6f676c652e636173742e74702e636f6e6e656374696f6e280032127b2274797065223a22434f4e4e454354227d").hexToByteArray()

    @Test
    fun writesTheKnownBytes() = assertContentEquals(connectFrame, connect.frame())

    @Test
    fun readsTheKnownBytes() = assertEquals(connect, CastMessage.read(connectFrame.inputStream()))

    @Test
    fun readsMessagesOneAfterTheOther() {
        // Long enough for its length to take more than one byte
        val long = connect.copy(payload = """{"title":"${"é".repeat(20_000)}"}""")
        val input = (long.frame() + connect.frame()).inputStream()
        assertEquals(long, CastMessage.read(input))
        assertEquals(connect, CastMessage.read(input))
        assertNull(CastMessage.read(input))
    }

    @Test
    fun skipsFieldsItDoesNotKnow() {
        // payload_binary (7), a number (8), a 64 bit (9) and a 32 bit value (10)
        val extra = "3a020102" + "40ac02" + "490102030405060708" + "5501020304"
        assertEquals(connect, CastMessage.decode(connectFrame.drop(4).toByteArray() + extra.hexToByteArray()))
    }

    @Test
    fun refusesBrokenMessages() {
        val body = connectFrame.drop(4).toByteArray()
        assertFailsWith<IOException> { CastMessage.decode(body.copyOf(body.size - 3)) }
        assertFailsWith<IOException> { CastMessage.read(connectFrame.copyOf(20).inputStream()) }
        // A length of 2 GB, a negative one, a number without an end and a field type that does not exist
        assertFailsWith<IOException> { CastMessage.read("7fffffff00".hexToByteArray().inputStream()) }
        assertFailsWith<IOException> { CastMessage.read("ffffffff00".hexToByteArray().inputStream()) }
        assertFailsWith<IOException> { CastMessage.decode(ByteArray(12) { 0xFF.toByte() }) }
        assertFailsWith<IOException> { CastMessage.decode("0f".hexToByteArray()) }
        assertFailsWith<IOException> { CastMessage.decode("12ffffffff0f00".hexToByteArray()) }
    }
}
