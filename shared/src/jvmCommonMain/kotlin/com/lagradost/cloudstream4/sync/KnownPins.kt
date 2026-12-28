package com.lagradost.cloudstream4.sync

import kotlinx.serialization.Serializable
import java.nio.ByteBuffer
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

sealed interface PinCheck {
    data object Right : PinCheck
    data object Wrong : PinCheck
    data class Wait(val ms: Long) : PinCheck
    /** It was never typed here, and the computer that knows it does not answer */
    data object Unreachable : PinCheck
}

/**
 * The PINs that were typed on this phone or TV and that the computer said are right, so that they can be asked for
 * without it. Only of those whose profile is here: a parent's PIN typed on the tablet of a child stays on the computer.
 * They are hashed, and [seal]ed with a key that cannot be taken off the device, as a hash alone would not keep them long.
 */
class KnownPins(
    text: String?,
    private val seal: (ByteArray) -> String,
    private val open: (String) -> ByteArray?,
    private val save: (String) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
    private val rounds: Int = ROUNDS,
) {
    @Serializable
    private data class Known(val profile: String, val rounds: Int, /** Salt and hash */ val sealed: String)

    @Serializable
    private data class State(/** By [SyncPin.mark] */ val pins: Map<String, Known> = emptyMap(), val failures: Int = 0, val failedAt: Long = 0)

    private var state = text?.let { runCatching { decode<State>(it.toByteArray()) }.getOrNull() } ?: State()
        set(value) {
            if (value == field) return
            field = value
            save(encode(value).toString(Charsets.UTF_8))
        }

    val waitMs: Long
        get() {
            val wait = waitAfter(state.failures)
            val since = now() - state.failedAt
            return if (since < 0) wait else (wait - since).coerceAtLeast(0)
        }

    private fun Known.isFor(pin: String): Boolean {
        val bytes = open(sealed)?.takeIf { it.size == SALT + 32 } ?: return false
        return MessageDigest.isEqual(hash(pin, bytes.copyOf(SALT), rounds), bytes.copyOfRange(SALT, SALT + 32))
    }

    /**
     * Whether [pin] is of one of [openers]. [here] are those whose profile is on this device, [current] all PINs there
     * are now. [ask] has the computer look at it, null if it cannot be reached. Slow on purpose.
     */
    suspend fun check(pin: String, openers: List<SyncPin>, current: List<SyncPin>, here: Set<String>, ask: suspend (String) -> PinAnswer?): PinCheck {
        waitMs.let { if (it > 0) return PinCheck.Wait(it) }
        if (openers.any { state.pins[it.mark]?.isFor(pin) == true }) return right()
        val unknown = openers.filter { it.mark !in state.pins }
        if (unknown.isEmpty()) return wrong()
        val answer = ask(pin)
        if (answer != null) {
            if (answer.waitMs > 0) return PinCheck.Wait(answer.waitMs)
            val found = openers.filter { it.profile in answer.profiles }
            if (found.isEmpty()) return wrong()
            found.filter { it.profile in here }.forEach { remember(it, pin, current) }
            return right()
        }
        // It was changed on the computer, but nobody told this device the new one yet. Better than being locked out on a journey.
        val old = unknown.associateWith { opener -> state.pins.filter { (mark, known) -> known.profile == opener.profile && current.none { it.mark == mark } }.values }
        return if (old.values.flatten().any { it.isFor(pin) }) right() else if (old.values.any { it.isEmpty() }) PinCheck.Unreachable else wrong()
    }

    private fun remember(opener: SyncPin, pin: String, current: List<SyncPin>) {
        val salt = SyncCrypto.randomBytes(SALT)
        val marks = current.mapTo(HashSet()) { it.mark }
        val others = state.pins.filter { (mark, known) -> known.profile != opener.profile || mark in marks }
        state = state.copy(pins = others + (opener.mark to Known(opener.profile, rounds, seal(salt + hash(pin, salt, rounds)))))
    }

    private fun right(): PinCheck {
        state = state.copy(failures = 0, failedAt = 0)
        return PinCheck.Right
    }

    private fun wrong(): PinCheck {
        state = state.copy(failures = state.failures + 1, failedAt = now())
        return PinCheck.Wrong
    }

    private companion object {
        /** Not as many as on the computer, a TV is slow and here the sealing is what counts */
        const val ROUNDS = 50_000
        const val SALT = 16

        /** As on the computer, see ProfilePins there */
        fun waitAfter(failures: Int): Long = when {
            failures < 3 -> 0L
            failures == 3 -> 10_000L
            failures == 4 -> 30_000L
            failures < 8 -> 60_000L
            else -> 5 * 60_000L
        }

        /** PBKDF2 with HMAC-SHA256 for one block, which Android only has since version 8 */
        fun hash(pin: String, salt: ByteArray, rounds: Int): ByteArray {
            val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(pin.toByteArray(), "HmacSHA256")) }
            var block = mac.doFinal(ByteBuffer.allocate(salt.size + 4).put(salt).putInt(1).array())
            val result = block.copyOf()
            repeat(rounds - 1) {
                block = mac.doFinal(block)
                for (i in result.indices) result[i] = (result[i].toInt() xor block[i].toInt()).toByte()
            }
            return result
        }
    }
}
