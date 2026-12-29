package com.lagradost.cloudstream4.together

import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPrivateKeySpec
import java.security.spec.ECPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * How a room keeps to itself. Its code is made for this one room and forgotten with it, all keys come from it. The code
 * and the host's key of an evening that was planned are kept until a day after it, see [PlannedEvening]. Everyone
 * who joins makes a key of their own on top, so each has a channel to the host that only the two can read and write
 * (P-256, HMAC-SHA256 and AES-256-GCM, which every Android and Java has):
 *  - Without the code nobody can join, read or change anything, also not the relay that carries the messages.
 *  - Those who are in the room cannot read or write each other's messages to the host.
 *  - Nobody can pose as the host for someone who came by the link, it has a print of the host's key.
 *  - Every message has a number that only goes up, so one that is repeated, or comes late, is ignored.
 *  - What was recorded cannot be read later with the code alone.
 */
internal object RoomCrypto {
    private val random = SecureRandom()

    fun randomBytes(size: Int) = ByteArray(size).also(random::nextBytes)

    fun sha256(vararg parts: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").run {
        parts.forEach(::update)
        digest()
    }

    fun hmac(key: ByteArray, vararg parts: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256"))
        parts.forEach(::update)
        doFinal()
    }

    /** PBKDF2 (RFC 8018) of one block. Written out, as Android only has it with SHA-256 from version 8 on. */
    fun stretch(password: ByteArray, salt: ByteArray, rounds: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(password, "HmacSHA256")) }
        mac.update(salt)
        var block = mac.doFinal(byteArrayOf(0, 0, 0, 1))
        val result = block.copyOf()
        repeat(rounds - 1) {
            block = mac.doFinal(block)
            for (i in result.indices) result[i] = (result[i].toInt() xor block[i].toInt()).toByte()
        }
        return result
    }

    fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
}

/** What comes from the code of a room. Making it takes a moment on a slow TV, so not on the thread of the screen. */
class RoomSecrets(val code: String) {
    // A code is short enough to type, so trying them all is made slow
    private val master = RoomCrypto.stretch(code.toByteArray(), "CloudStream together 1".toByteArray(), ROUNDS)

    /** What the relay knows the room by. It says nothing about the code. */
    val room: String = RoomCrypto.hex(RoomCrypto.hmac(master, "relay".toByteArray()).copyOf(16))
    internal val hello = RoomCrypto.hmac(master, "hello".toByteArray())
    internal val welcome = RoomCrypto.hmac(master, "welcome".toByteArray())
    internal val home = RoomCrypto.hmac(master, "home".toByteArray())
    internal val channel = RoomCrypto.hmac(master, "channel".toByteArray())

    override fun toString() = "RoomSecrets"

    private companion object {
        const val ROUNDS = 100_000
    }
}

/** One side's key, new for each room and each time someone joins one */
@OptIn(ExperimentalEncodingApi::class)
class RoomKeyPair private constructor(private val key: ECPrivateKey, val public: ByteArray) {
    private constructor(pair: KeyPair) : this(pair.private as ECPrivateKey, (pair.public as ECPublicKey).w.let { fixed(it.affineX) + fixed(it.affineY) })
    constructor() : this(generate())

    private val params = key.params

    /** Enough of [public] that nobody can make another key with the same */
    val print: ByteArray = printOf(public)

    /** All of it, for the host of an evening that is still to come. As secret as the code. */
    internal fun saved(): String = Base64.encode(fixed(key.s) + public)

    /** What the relay knows the host of a planned evening by, so the same one can open the room again after the app was closed */
    internal fun relayToken(): String = RoomCrypto.hex(RoomCrypto.hmac(fixed(key.s), "relay token".toByteArray()).copyOf(16))

    /** Null for what is no key */
    internal fun agree(other: ByteArray): ByteArray? {
        if (other.size != SIZE) return null
        val x = BigInteger(1, other.copyOf(SIZE / 2))
        val y = BigInteger(1, other.copyOfRange(SIZE / 2, SIZE))
        val p = (params.curve.field as ECFieldFp).p
        // A point that is not on the curve can give away the key, not every platform refuses it
        if (x >= p || y >= p || (y * y - (x * x * x + params.curve.a * x + params.curve.b)).mod(p).signum() != 0) return null
        return try {
            KeyAgreement.getInstance("ECDH").run {
                init(key)
                doPhase(KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), params)), true)
                generateSecret()
            }
        } catch (_: GeneralSecurityException) {
            null
        }
    }

    companion object {
        const val SIZE = 64
        const val PRINT = 16

        private fun generate(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

        private fun fixed(number: BigInteger): ByteArray = number.toByteArray().let { bytes ->
            val size = minOf(SIZE / 2, bytes.size)
            ByteArray(SIZE / 2).also { bytes.copyInto(it, SIZE / 2 - size, bytes.size - size) }
        }

        /** Null if [text] is not from [saved] */
        internal fun restore(text: String): RoomKeyPair? = try {
            val bytes = Base64.decode(text)
            // Any key has the numbers of the curve, asking for them by name does not work on every Android
            val params = (generate().public as ECPublicKey).params
            if (bytes.size != SIZE / 2 + SIZE) null else {
                val secret = BigInteger(1, bytes.copyOf(SIZE / 2))
                RoomKeyPair(KeyFactory.getInstance("EC").generatePrivate(ECPrivateKeySpec(secret, params)) as ECPrivateKey, bytes.copyOfRange(SIZE / 2, bytes.size))
            }
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: GeneralSecurityException) {
            null
        }

        fun printOf(public: ByteArray): ByteArray = RoomCrypto.sha256("CloudStream together host".toByteArray(), public).copyOf(PRINT)
    }
}

/**
 * What goes over a link, whichever one it is. Someone who joins says hello with their key, the host welcomes them with
 * the room's, both proven by the code. All the rest is sealed by a [RoomChannel].
 */
internal object RoomPacket {
    /** Goes up when apps of before and after cannot understand each other. Fields at the end of a message are no reason. */
    const val VERSION: Byte = 1
    const val HELLO: Byte = 1
    const val WELCOME: Byte = 2
    const val SEALED: Byte = 3
    private const val PROOF = 32
    private const val GREETING = 2 + RoomKeyPair.SIZE + PROOF
    /** No message is close to this, everything larger is dropped before it is looked at */
    const val MAX = 8 * 1024

    fun kindOf(packet: ByteArray): Byte? = if (packet.size in GREETING..MAX) packet[0] else null

    /** Whose it is. Null for one that is no hello and not sealed. */
    fun memberOf(packet: ByteArray): ByteArray? = if (kindOf(packet) == HELLO || kindOf(packet) == SEALED) packet.copyOfRange(2, 2 + RoomKeyPair.SIZE) else null

    fun hello(secrets: RoomSecrets, member: ByteArray): ByteArray = (byteArrayOf(HELLO, VERSION) + member).let { it + RoomCrypto.hmac(secrets.hello, it) }

    fun isHello(secrets: RoomSecrets, packet: ByteArray): Boolean = packet.size == GREETING && packet[0] == HELLO && isProven(secrets.hello, packet)

    fun welcome(secrets: RoomSecrets, host: ByteArray, member: ByteArray): ByteArray =
        (byteArrayOf(WELCOME, VERSION) + host).let { it + RoomCrypto.hmac(secrets.welcome, it, member) }

    /** The key of the host. Null if it is not from someone with the code, or not for [member]. */
    fun hostOf(secrets: RoomSecrets, packet: ByteArray, member: ByteArray): ByteArray? =
        if (packet.size == GREETING && packet[0] == WELCOME && isProven(secrets.welcome, packet, member)) packet.copyOfRange(2, 2 + RoomKeyPair.SIZE) else null

    fun versionOf(packet: ByteArray): Byte = packet[1]

    private fun isProven(key: ByteArray, packet: ByteArray, context: ByteArray = ByteArray(0)): Boolean {
        val said = packet.copyOf(packet.size - PROOF)
        // Takes the same time wherever they differ
        return MessageDigest.isEqual(packet.copyOfRange(said.size, packet.size), RoomCrypto.hmac(key, said, context))
    }
}

/** What one person and the host tell each other. [member] is the public key of the person, which names the channel. */
internal class RoomChannel private constructor(val member: ByteArray, private val sendKey: ByteArray, private val receiveKey: ByteArray, private var sent: Long = 0) {
    private var received = 0L

    private fun cipher(mode: Int, key: ByteArray, number: Long, head: ByteArray) = Cipher.getInstance("AES/GCM/NoPadding").apply {
        // Each direction has its own key and no number is used twice
        init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, ByteBuffer.allocate(12).putInt(0).putLong(number).array()))
        updateAAD(head)
    }

    @Synchronized
    fun seal(message: ByteArray): ByteArray {
        val number = ++sent
        val head = ByteBuffer.allocate(HEAD).put(RoomPacket.SEALED).put(RoomPacket.VERSION).put(member).putLong(number).array()
        // Filled up, so the size does not tell which title it is
        val size = (2 + message.size + STEP - 1) / STEP * STEP
        val plain = ByteBuffer.allocate(size).putShort(message.size.toShort()).put(message).array()
        return head + cipher(Cipher.ENCRYPT_MODE, sendKey, number, head).doFinal(plain)
    }

    /** Null if it is not from the other side, was changed, or is not newer than what was opened before */
    @Synchronized
    fun open(packet: ByteArray): ByteArray? {
        if (packet.size !in HEAD + 16..RoomPacket.MAX || packet[0] != RoomPacket.SEALED) return null
        val number = ByteBuffer.wrap(packet).getLong(HEAD - 8)
        if (number <= received) return null
        return try {
            val plain = ByteBuffer.wrap(cipher(Cipher.DECRYPT_MODE, receiveKey, number, packet.copyOf(HEAD)).doFinal(packet, HEAD, packet.size - HEAD))
            val size = plain.getShort().toInt()
            if (size !in 0..plain.remaining()) return null
            received = number
            ByteArray(size).also { plain.get(it) }
        } catch (_: GeneralSecurityException) {
            null
        }
    }

    companion object {
        private const val HEAD = 2 + RoomKeyPair.SIZE + 8
        private const val STEP = 256

        private fun keys(secrets: RoomSecrets, shared: ByteArray, host: ByteArray, member: ByteArray): Pair<ByteArray, ByteArray> {
            val master = RoomCrypto.hmac(secrets.channel, shared)
            fun of(label: String) = RoomCrypto.hmac(master, label.toByteArray(), host, member)
            return of("from the host ") to of("to the host ")
        }

        /**
         * [opening] counts how often a room was opened with the same key, which only happens with a planned evening. Somebody
         * who is still there from before has the same keys then, so the numbers go on far behind the last ones: no number is
         * used twice, and what is said is new for them. The host does not know anymore what they had sent, so whoever recorded
         * that can repeat it once: a pause or a jump of theirs, but nobody can read or change anything with it.
         */
        fun ofHost(secrets: RoomSecrets, own: RoomKeyPair, member: ByteArray, opening: Int = 0): RoomChannel? {
            val (fromHost, toHost) = keys(secrets, own.agree(member) ?: return null, own.public, member)
            return RoomChannel(member, fromHost, toHost, opening.toLong() shl 40)
        }

        fun ofGuest(secrets: RoomSecrets, own: RoomKeyPair, host: ByteArray): RoomChannel? {
            val (fromHost, toHost) = keys(secrets, own.agree(host) ?: return null, host, own.public)
            return RoomChannel(own.public, toHost, fromHost)
        }
    }
}
