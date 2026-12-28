package com.lagradost.cloudstream4.sync

import com.lagradost.cloudstream4.sync.bouncycastle.crypto.CryptoException
import com.lagradost.cloudstream4.sync.bouncycastle.crypto.agreement.jpake.JPAKEParticipant
import com.lagradost.cloudstream4.sync.bouncycastle.crypto.agreement.jpake.JPAKERound1Payload
import com.lagradost.cloudstream4.sync.bouncycastle.crypto.agreement.jpake.JPAKERound2Payload
import com.lagradost.cloudstream4.sync.bouncycastle.crypto.agreement.jpake.JPAKERound3Payload
import kotlinx.serialization.Serializable
import java.math.BigInteger

/**
 * What a pairing leaves on both devices. None of it is ever sent, not even encrypted, nor are the keys of further
 * profiles that are made from it, see [PairingKey.further].
 *
 * [secret] is for connections, see [SecureChannel]. [storageKey] is for a library that is left somewhere for the other
 * device to pick up later, where there is no connection to make fresh keys with, see [StorageBox].
 */
class PairingKey(val id: String, val secret: ByteArray, val storageKey: ByteArray)

@Serializable
internal data class PairingRound1(val gx1: String, val gx2: String, val proof1: List<String>, val proof2: List<String>)

@Serializable
internal data class PairingRound2(val a: String, val proof: List<String>)

/**
 * Turns the short code into a strong secret with J-PAKE (RFC 8236). Whoever listens or stands in between learns nothing
 * they could try codes on: each wrong guess needs a whole pairing with a device that is waiting for one.
 */
internal class PairingExchange(phone: Boolean, code: String) {
    private val own = if (phone) PHONE else DESKTOP
    private val other = if (phone) DESKTOP else PHONE
    private val participant = JPAKEParticipant(own, code.toCharArray())
    private lateinit var material: BigInteger

    /** Shows the other side that both had the same code, without showing the code. Known after [round2Received]. */
    lateinit var confirmation: String
        private set

    fun round1(): PairingRound1 = participant.createRound1PayloadToSend().run {
        PairingRound1(gx1.text(), gx2.text(), knowledgeProofForX1.map { it.text() }, knowledgeProofForX2.map { it.text() })
    }

    fun round1Received(round: PairingRound1) = checked {
        participant.validateRound1PayloadReceived(
            JPAKERound1Payload(other, round.gx1.number(), round.gx2.number(), round.proof1.numbers(), round.proof2.numbers())
        )
    }

    fun round2(): PairingRound2 = participant.createRound2PayloadToSend().run { PairingRound2(a.text(), knowledgeProofForX2s.map { it.text() }) }

    fun round2Received(round: PairingRound2) = checked {
        participant.validateRound2PayloadReceived(JPAKERound2Payload(other, round.a.number(), round.proof.numbers()))
        material = participant.calculateKeyingMaterial()
        // Has to be made before the other side's is checked
        confirmation = participant.createRound3PayloadToSend(material).macTag.text()
    }

    fun confirmed(tag: String): Boolean = try {
        // Unlike the others this number can be negative
        val number = tag.takeIf { it.length <= 100 }?.toBigIntegerOrNull(16) ?: throw SyncException(SyncFailure.Broken)
        participant.validateRound3PayloadReceived(JPAKERound3Payload(other, number), material)
        true
    } catch (_: CryptoException) {
        false
    }

    fun key(): PairingKey {
        val master = SyncCrypto.extract("CloudStream pairing 1".toByteArray(), SyncCrypto.sha256(material.toByteArray()))
        return PairingKey(SyncCrypto.hex(SyncCrypto.expand(master, "id").copyOf(16)), SyncCrypto.expand(master, "secret"), SyncCrypto.expand(master, "storage"))
    }

    private fun checked(block: () -> Unit) = try {
        block()
    } catch (e: CryptoException) {
        throw SyncException(SyncFailure.Broken, e)
    }

    private fun BigInteger.text() = toString(16)
    private fun String.number(): BigInteger =
        if (length !in 1..800 || any { it !in '0'..'9' && it !in 'a'..'f' }) throw SyncException(SyncFailure.Broken) else BigInteger(this, 16)
    private fun List<String>.numbers() = if (size == 2) map { it.number() }.toTypedArray() else throw SyncException(SyncFailure.Broken)

    private companion object {
        const val PHONE = "CloudStream phone"
        const val DESKTOP = "CloudStream desktop"
    }
}

/**
 * The code the desktop app shows. It works once, for [LIFETIME_MS] and for [TRIES] tries, so guessing it is a matter of
 * three in a million.
 */
class PairingCode(val code: String = newCode(), private val now: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private val until = now() + LIFETIME_MS
    private var tries = TRIES

    @get:Synchronized
    val isOpen: Boolean get() = tries > 0 && now() < until

    /** Counted when a try starts, so one that is broken off after seeing the answer counts too */
    @Synchronized
    internal fun startTry(): Boolean = isOpen.also { if (it) tries-- }

    @Synchronized
    fun close() {
        tries = 0
    }

    companion object {
        const val DIGITS = 6
        const val TRIES = 3
        const val LIFETIME_MS = 5 * 60_000L

        private fun newCode() = java.security.SecureRandom().nextInt(1_000_000).toString().padStart(DIGITS, '0')
    }
}
