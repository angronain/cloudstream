package com.lagradost.cloudstream4.sync

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Why a pairing or sync did not work, both apps say it in their own words */
enum class SyncFailure {
    /** The desktop app speaks an older version of the protocol */
    OldDesktop,
    /** The phone's app does */
    OldPhone,
    /** The desktop app does not know this device, or no longer */
    NotPaired,
    /** No code is being shown */
    NotPairing,
    WrongCode,
    Unreachable,
    /** Cut off, changed on the way, or not CloudStream at all */
    Broken,
}

class SyncException(val failure: SyncFailure, cause: Throwable? = null) : IOException(failure.name, cause)

/** Fields a newer version added are skipped. The ones known here have to be there and be right, nothing is guessed. */
internal val syncJson = Json {
    explicitNulls = false
    // So the version is always there
    encodeDefaults = true
    ignoreUnknownKeys = true
}

internal inline fun <reified T> decode(bytes: ByteArray): T = try {
    syncJson.decodeFromString<T>(bytes.toString(Charsets.UTF_8))
} catch (e: IllegalArgumentException) {
    throw SyncException(SyncFailure.Broken, e)
}

internal inline fun <reified T> encode(message: T): ByteArray = syncJson.encodeToString(message).toByteArray()

/** Messages over a stream, each with its length in front */
class FrameStream(input: InputStream, private val output: OutputStream) {
    private val input = DataInputStream(input)

    fun write(bytes: ByteArray) = try {
        output.write(ByteBuffer.allocate(4 + bytes.size).putInt(bytes.size).put(bytes).array())
        output.flush()
    } catch (e: IOException) {
        throw SyncException(SyncFailure.Broken, e)
    }

    fun read(limit: Int): ByteArray = try {
        val size = input.readInt()
        // Checked before anything is reserved for it
        if (size !in 0..limit) throw SyncException(SyncFailure.Broken)
        ByteArray(size).also(input::readFully)
    } catch (e: SyncException) {
        throw e
    } catch (e: EOFException) {
        throw SyncException(SyncFailure.Broken, e)
    } catch (e: IOException) {
        throw SyncException(SyncFailure.Broken, e)
    }
}

internal object SyncCrypto {
    private val random = SecureRandom()

    fun randomBytes(size: Int) = ByteArray(size).also(random::nextBytes)
    fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

    /** Null unless [text] is exactly [size] bytes */
    fun unhex(text: String, size: Int): ByteArray? =
        if (text.length != size * 2 || text.any { it !in '0'..'9' && it !in 'a'..'f' }) null
        else ByteArray(size) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    fun sha256(vararg parts: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").run {
        parts.forEach(::update)
        digest()
    }

    fun hmac(key: ByteArray, vararg parts: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256"))
        parts.forEach(::update)
        doFinal()
    }

    /** HKDF (RFC 5869) of one block, which is all that is ever needed here */
    fun extract(salt: ByteArray, input: ByteArray) = hmac(salt, input)
    fun expand(key: ByteArray, label: String, context: ByteArray = ByteArray(0)) = hmac(key, label.toByteArray(), context, byteArrayOf(1))
}

/** A fresh P-256 key for one connection */
private class EphemeralKey {
    private val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private val params = (pair.public as ECPublicKey).params

    private fun BigInteger.fixed() = toByteArray().let { bytes -> ByteArray(32).also { out ->
        val size = minOf(32, bytes.size)
        bytes.copyInto(out, 32 - size, bytes.size - size)
    } }

    val public: String = (pair.public as ECPublicKey).w.let { SyncCrypto.hex(it.affineX.fixed() + it.affineY.fixed()) }

    fun agree(other: String): ByteArray {
        val bytes = SyncCrypto.unhex(other, 64) ?: throw SyncException(SyncFailure.Broken)
        val x = BigInteger(1, bytes.copyOfRange(0, 32))
        val y = BigInteger(1, bytes.copyOfRange(32, 64))
        val p = (params.curve.field as ECFieldFp).p
        // A point that is not on the curve can give away the key, not every platform refuses it
        val onCurve = x < p && y < p && (y * y - (x * x * x + params.curve.a * x + params.curve.b)).mod(p).signum() == 0
        if (!onCurve) throw SyncException(SyncFailure.Broken)
        val key = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), params))
        return KeyAgreement.getInstance("ECDH").run {
            init(pair.private)
            doPhase(key, true)
            generateSecret()
        }
    }
}

/**
 * An encrypted connection between two devices that share [a secret][clientHandshake] from pairing. Built like TLS 1.3
 * with a pre-shared key and a fresh Diffie-Hellman exchange (psk_dhe_ke), from the platform's own P-256, HMAC-SHA256 and
 * AES-256-GCM: every connection has new keys, so a recorded one cannot be played again, and one read later stays secret
 * even if the shared secret leaks. Each message is numbered, one that is changed, repeated, left out or moved ends it.
 */
class SecureChannel private constructor(private val frames: FrameStream, private val sendKey: ByteArray, private val receiveKey: ByteArray) {
    private var sent = 0L
    private var received = 0L

    private fun cipher(mode: Int, key: ByteArray, number: Long) = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, ByteBuffer.allocate(12).putInt(0).putLong(number).array()))
    }

    fun send(message: ByteArray) = frames.write(cipher(Cipher.ENCRYPT_MODE, sendKey, sent++).doFinal(message))

    fun receive(limit: Int = MAX_MESSAGE): ByteArray {
        val bytes = frames.read(limit + 16)
        return try {
            cipher(Cipher.DECRYPT_MODE, receiveKey, received++).doFinal(bytes)
        } catch (e: GeneralSecurityException) {
            throw SyncException(SyncFailure.Broken, e)
        }
    }

    @Serializable
    private data class Reply(val nonce: String, val key: String, val proof: String)

    companion object {
        const val MAX_MESSAGE = 6 * 1024 * 1024
        private const val MAX_HANDSHAKE = 1_000

        private class Keys(secret: ByteArray, shared: ByteArray, private val transcript: ByteArray) {
            private val master = SyncCrypto.extract(SyncCrypto.extract("CloudStream sync 1".toByteArray(), secret), shared)
            fun of(label: String) = SyncCrypto.expand(master, label, transcript)
        }

        private fun transcript(hello: ByteArray, nonce: String, key: String) = SyncCrypto.sha256(SyncCrypto.sha256(hello), "$nonce|$key".toByteArray())

        /** [hello] asks for this connection in the clear, with the nonce and key of this side made by [offer] */
        internal class Offer {
            private val ephemeral = EphemeralKey()
            val nonce = SyncCrypto.hex(SyncCrypto.randomBytes(32))
            val key get() = ephemeral.public

            /** The other side's half of the handshake, after [hello] was sent. Fails unless it has [secret] too. */
            fun finish(frames: FrameStream, hello: ByteArray, secret: ByteArray, reply: ByteArray): SecureChannel {
                val answer = decode<Reply>(reply)
                val keys = Keys(secret, ephemeral.agree(answer.key), transcript(hello, answer.nonce, answer.key))
                val proof = SyncCrypto.unhex(answer.proof, 32) ?: throw SyncException(SyncFailure.Broken)
                if (!MessageDigest.isEqual(proof, keys.of("desktop proof"))) throw SyncException(SyncFailure.Broken)
                frames.write(keys.of("phone proof"))
                return SecureChannel(frames, keys.of("phone to desktop"), keys.of("desktop to phone"))
            }
        }

        /** The desktop's half: answers [hello], which had [key] in it, and checks that the phone has [secret] too */
        internal fun answer(frames: FrameStream, hello: ByteArray, key: String, secret: ByteArray): SecureChannel {
            val ephemeral = EphemeralKey()
            val nonce = SyncCrypto.hex(SyncCrypto.randomBytes(32))
            val keys = Keys(secret, ephemeral.agree(key), transcript(hello, nonce, ephemeral.public))
            frames.write(encode(Reply(nonce, ephemeral.public, SyncCrypto.hex(keys.of("desktop proof")))))
            if (!MessageDigest.isEqual(frames.read(MAX_HANDSHAKE), keys.of("phone proof"))) throw SyncException(SyncFailure.Broken)
            return SecureChannel(frames, keys.of("desktop to phone"), keys.of("phone to desktop"))
        }
    }
}
