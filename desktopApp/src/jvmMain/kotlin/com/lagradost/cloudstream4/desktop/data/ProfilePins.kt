package com.lagradost.cloudstream4.desktop.data

import com.lagradost.cloudstream3.mvvm.logError
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/** A PIN has few digits, so each guess is made to take a moment: PBKDF2 with a salt of its own, as "pbkdf2$rounds$salt$hash" */
object PinHash {
    val DIGITS = 4..8
    private const val ROUNDS = 600_000

    fun isValid(pin: String) = pin.length in DIGITS && pin.all { it in '0'..'9' }

    fun of(pin: String, rounds: Int = ROUNDS): String {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val encoder = Base64.getEncoder().withoutPadding()
        return listOf("pbkdf2", rounds, encoder.encodeToString(salt), encoder.encodeToString(derive(pin, salt, rounds))).joinToString("$")
    }

    /** False for a hash that cannot be read, never an exception */
    fun matches(pin: String, hash: String): Boolean = try {
        val (kind, rounds, salt, expected) = hash.split("$")
        kind == "pbkdf2" && MessageDigest.isEqual(Base64.getDecoder().decode(expected), derive(pin, Base64.getDecoder().decode(salt), rounds.toInt()))
    } catch (t: Throwable) {
        logError(t)
        false
    }

    private fun derive(pin: String, salt: ByteArray, rounds: Int): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, rounds, 256)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }
}

sealed interface PinResult {
    data object Right : PinResult
    data object Wrong : PinResult
    /** Too many wrong ones, the PIN was not looked at */
    data class Wait(val ms: Long) : PinResult
}

/**
 * The PINs of this computer, in a file of their own that is never synced or backed up. Four digits are guessed quickly
 * by whoever has the hash, and a PIN set on another computer could lock someone out here. The wrong tries are in it
 * too, so restarting the app does not start them over.
 */
internal class ProfilePins(private val file: File, private val rounds: Int? = null, private val now: () -> Long = System::currentTimeMillis) {
    private val store = JsonFileStore(file)

    fun hashes(): Map<String, String> = store.get("pins", emptyMap())

    @Synchronized
    fun set(id: String, hash: String?) {
        val next = if (hash == null) hashes() - id else hashes() + (id to hash)
        // Without any PIN there is no file
        if (next == hashes()) return
        store.set("pins", next)
        save()
    }

    private fun save() {
        store.flush()
        // Other people using this computer have no business with it
        runCatching { Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("rw-------")) }
    }

    fun hash(pin: String): String = if (rounds == null) PinHash.of(pin) else PinHash.of(pin, rounds)

    private var failures: Int
        get() = store.get("failures", 0)
        set(value) = store.set("failures", value)

    fun waitMs(): Long {
        val wait = waitAfter(failures)
        val since = now() - store.get("failedAt", 0L)
        // A clock that was set back does not make it longer than it is
        return if (since < 0) wait else (wait - since).coerceAtLeast(0)
    }

    @Synchronized
    fun check(pin: String, hashes: List<String>): PinResult {
        waitMs().let { if (it > 0) return PinResult.Wait(it) }
        if (hashes.any { PinHash.matches(pin, it) }) {
            if (failures != 0) {
                failures = 0
                save()
            }
            return PinResult.Right
        }
        failures += 1
        store.set("failedAt", now())
        save()
        return waitMs().let { if (it > 0) PinResult.Wait(it) else PinResult.Wrong }
    }

    companion object {
        /** Everybody mistypes, trying all of them would take days */
        fun waitAfter(failures: Int): Long = when {
            failures < 3 -> 0L
            failures == 3 -> 10_000L
            failures == 4 -> 30_000L
            failures < 8 -> 60_000L
            else -> 5 * 60_000L
        }
    }
}
