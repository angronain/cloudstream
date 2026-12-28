package com.lagradost.cloudstream4.sync

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * What the storage of the sync away from home holds: one folder of files whose names and content are only noise to it.
 *
 * Who can read what:
 *  - The computers share a [root][StorageRoot], which is the code that a further computer is given. Everything below comes
 *    from it, so they can read all files but those of [StorageBox].
 *  - Each profile has a [key][StorageRoot.profile] of its own. A phone or TV gets the one of the profile it is paired
 *    with and nothing that leads to another. It has a number, and removing a device goes on with the next one: under new
 *    names, encrypted with a key that the removed device does not have and cannot work out.
 *  - Each phone has a [box][StorageBox] that only it and the computer it is paired with can open, where it finds new
 *    keys and passwords while it is away, and the name, picture and age limit of its profile.
 *  - A device with several profiles is paired once for each, with keys, a box and files of their own, and each only
 *    after the user allowed it on the computer, see [PairingKey.further]. One that is only paired with a profile with an
 *    age limit has nothing that leads to another. PINs are in none of the files that phones can read, see [SyncProfile].
 *
 * Each device only writes files of its own and reads those of the others, so nothing is ever written by two.
 *
 * What the storage can do, and whoever gets into it:
 *  - It sees how many files there are, about how large, when they change and from which address. The files of one profile
 *    have the same start of their name.
 *  - It cannot read, change or make up a file, nor pass one off as another: the content is authenticated with its name.
 *  - It can put back an older version of a file. Each has a number that only goes up, so whoever saw a newer one ignores
 *    it. A device that is new there, or reads the file for the first time, cannot tell. Then too nothing is lost: every
 *    change has its time and older ones lose against newer ones.
 *  - It can hold files back or delete them. That looks the same as a device that is turned off, and cannot be prevented.
 *    Each device writes its own again when it is gone.
 *  - It says what time it is, which decides between two changes made on different devices. How much that can be off is
 *    limited, see [StorageClock].
 *
 * What a removed device had until then it can keep. It can no longer read what is written from then on. As long as it has
 * the password of the storage it can still see that there are files, and delete or damage them, which the other devices
 * mend, and read old versions the storage may keep. Only a new password ends that.
 */
class StorageKey(secret: ByteArray) {
    private val names = SyncCrypto.expand(secret, "storage names")
    private val files = SyncCrypto.expand(secret, "storage files")
    private val tag = SyncCrypto.hex(SyncCrypto.expand(names, "group")).take(TAG)

    /** Where the file of [device] is */
    fun name(device: String) = tag + SyncCrypto.hex(SyncCrypto.expand(names, "file ", device.toByteArray())).take(NAME - TAG)

    fun owns(name: String) = name.startsWith(tag)

    private fun cipher(mode: Int, name: String, nonce: ByteArray) = Cipher.getInstance("AES/GCM/NoPadding").apply {
        // A key per file, so the random nonces of one device never meet those of another
        init(mode, SecretKeySpec(SyncCrypto.expand(files, "content ", name.toByteArray()), "AES"), GCMParameterSpec(128, nonce))
        updateAAD("CloudStream storage $FORMAT $name".toByteArray())
    }

    fun seal(name: String, header: StoredHeader, body: ByteArray): ByteArray {
        val head = encode(header)
        val packed = ByteArrayOutputStream().also { out ->
            GZIPOutputStream(out).use { zip ->
                zip.write(ByteBuffer.allocate(4).putInt(head.size).array())
                zip.write(head)
                zip.write(body)
            }
        }.toByteArray()
        val padded = ByteBuffer.allocate(padded(4 + packed.size)).putInt(packed.size).put(packed).array()
        val nonce = SyncCrypto.randomBytes(NONCE)
        return byteArrayOf(FORMAT) + nonce + cipher(Cipher.ENCRYPT_MODE, name, nonce).doFinal(padded)
    }

    /** Null if it is damaged, belongs under another name or is not one of these at all */
    fun open(name: String, bytes: ByteArray): StoredFile? {
        if (bytes.size < 1 + NONCE + 16 || bytes[0] != FORMAT) return null
        return try {
            val plain = ByteBuffer.wrap(cipher(Cipher.DECRYPT_MODE, name, bytes.copyOfRange(1, 1 + NONCE)).doFinal(bytes, 1 + NONCE, bytes.size - 1 - NONCE))
            val packed = ByteArray(plain.getInt().also { if (it !in 0..plain.remaining()) return null }).also(plain::get)
            val content = ByteBuffer.wrap(unpack(packed) ?: return null)
            val head = ByteArray(content.getInt().also { if (it !in 0..content.remaining()) return null }).also(content::get)
            val header = decode<StoredHeader>(head)
            if (header.oldest > StoredHeader.VERSION) throw StorageException(StorageFailure.OldApp)
            StoredFile(header, ByteArray(content.remaining()).also(content::get))
        } catch (_: GeneralSecurityException) {
            null
        } catch (e: StorageException) {
            throw e
        } catch (_: IOException) {
            null
        } catch (_: java.nio.BufferUnderflowException) {
            null
        }
    }

    private fun unpack(packed: ByteArray): ByteArray? = GZIPInputStream(ByteArrayInputStream(packed)).use { zip ->
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        var count = zip.read(buffer)
        while (count >= 0 && out.size() <= MAX_CONTENT) {
            out.write(buffer, 0, count)
            count = zip.read(buffer)
        }
        if (count < 0) out.toByteArray() else null
    }

    companion object {
        private const val FORMAT: Byte = 1
        private const val TAG = 16
        private const val NAME = 48
        private const val NONCE = 12
        private const val MAX_CONTENT = 64 * 1024 * 1024
        private const val SMALLEST = 4096

        private val nameFormat = Regex("[0-9a-f]{$NAME}")
        fun isName(text: String) = nameFormat.matches(text)

        /** Rounds a size up so that it says little about the content, by at most an eighth (Padmé, from the PURBs paper) */
        fun padded(size: Int): Int {
            if (size <= SMALLEST) return SMALLEST
            val exponent = 31 - Integer.numberOfLeadingZeros(size)
            val kept = 32 - Integer.numberOfLeadingZeros(exponent)
            val mask = (1 shl (exponent - kept)) - 1
            return (size + mask) and mask.inv()
        }
    }
}

/** In front of what a file holds, encrypted like the rest */
@Serializable
data class StoredHeader(
    val version: Int = VERSION,
    val oldest: Int = OLDEST,
    /** Goes up with every write of this file */
    val number: Long,
    /** Of this write, so two with the same number are not taken for one */
    val id: String,
    /** When it was written, by the storage's clock. The times in the file are in that too, see [StorageClock]. */
    val time: Long,
    /** The device, as the user knows it */
    val device: String,
) {
    companion object {
        /** The same rules as for [SyncProtocol.VERSION] */
        const val VERSION = 1
        const val OLDEST = 1
    }
}

class StoredFile(val header: StoredHeader, val body: ByteArray)

/** What the computers share, see [StorageKey] */
class StorageRoot(val secret: ByteArray) {
    private val master = SyncCrypto.extract("CloudStream storage 1".toByteArray(), secret)

    /** For the files only computers read, with the libraries of all profiles */
    val computers = StorageKey(SyncCrypto.expand(master, "computers"))

    /** There when the computers went on with another root */
    val moved = computers.name("moved")

    /** What the phones of a profile get. [number] goes up when one of them is removed. */
    fun profile(id: String, number: Int): ByteArray = SyncCrypto.expand(master, "profile ", "$number $id".toByteArray())

    /** Given to another computer by hand: 128 bits and a few to notice a typing mistake, in letters that are hard to mix up */
    val code: String
        get() {
            val bits = java.math.BigInteger(1, secret).shiftLeft(CHECK_BITS).or(check(secret))
            return (LENGTH - 1 downTo 0).map { ALPHABET[bits.shiftRight(it * 5).and(java.math.BigInteger.valueOf(31)).toInt()] }
                .joinToString("").chunked(4).joinToString("-")
        }

    companion object {
        private const val SIZE = 16
        private const val CHECK_BITS = 12
        private const val LENGTH = (SIZE * 8 + CHECK_BITS) / 5
        private const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

        fun create() = StorageRoot(SyncCrypto.randomBytes(SIZE))

        private fun check(secret: ByteArray) = java.math.BigInteger(1, SyncCrypto.sha256("CloudStream code".toByteArray(), secret).copyOf(2)).shiftRight(16 - CHECK_BITS)

        /** Null if it is no such code, mostly because of a typing mistake */
        fun read(code: String): StorageRoot? {
            val digits = code.uppercase().filterNot { it == '-' || it.isWhitespace() }.replace('O', '0').replace('I', '1').replace('L', '1').map(ALPHABET::indexOf)
            if (digits.size != LENGTH || -1 in digits) return null
            val bits = digits.fold(java.math.BigInteger.ZERO) { sum, digit -> sum.shiftLeft(5).or(java.math.BigInteger.valueOf(digit.toLong())) }
            val number = bits.shiftRight(CHECK_BITS).toByteArray().let { if (it.size > SIZE) it.copyOfRange(it.size - SIZE, it.size) else it }
            val secret = ByteArray(SIZE).also { number.copyInto(it, SIZE - number.size) }
            val check = bits.and(java.math.BigInteger.ONE.shiftLeft(CHECK_BITS).subtract(java.math.BigInteger.ONE))
            return if (check == check(secret)) StorageRoot(secret) else null
        }
    }
}

/** What a phone or TV needs to sync away from home, for the profile it is paired with. Kept as safe as the pairing's own keys. */
@Serializable
data class StorageGrant(
    /** Of the folder with the files, always https */
    val address: String,
    val user: String,
    val password: String,
    /** The profile's, see [StorageRoot.profile] */
    val key: String,
    /** Goes up whenever anything in it changes */
    val issue: Long,
) {
    // Never ends up in a log by accident
    override fun toString() = "StorageGrant($issue)"

    fun text() = encode(this).toString(Charsets.UTF_8)

    companion object {
        fun read(text: String): StorageGrant? = runCatching { decode<StorageGrant>(text.toByteArray()) }.getOrNull()
    }
}

/** What a phone finds in its box. No [grant] means it was removed. [person] is how its profile is now, so that a changed limit arrives here too. */
@Serializable
internal data class StoredBox(val grant: StorageGrant? = null, val person: SyncProfile? = null)

/** The place where a phone looks for a new [StorageGrant], made from the key that pairing left for this */
class StorageBox(storageKey: ByteArray) {
    val key = StorageKey(SyncCrypto.expand(storageKey, "storage box"))
    val name = key.name("box")

    fun body(grant: StorageGrant?, person: SyncProfile? = null): ByteArray = encode(StoredBox(grant, person?.checked()))
}

/** What phones and computers tell each other about one profile */
@Serializable
private data class StoredRecords(
    val records: List<SyncRecord>,
    /** From computers, what they suggest to the profile. [SuggestedRows], read apart so that the library never depends on them. */
    val rows: JsonElement? = null,
)

object StorageRecords {
    /** Changes in the storage's time, what was removed before [since] is not the others' business. */
    fun write(records: Collection<SyncRecord>, ahead: Long, since: Long = 0, rows: SuggestedRows? = null): ByteArray = encode(
        StoredRecords(
            records.filter { !it.removed || it.time > since }.sortedBy { it.key }.map { it.copy(time = StorageClock.toStorage(it.time, ahead)) },
            rows?.let { it.copy(time = StorageClock.toStorage(it.time, ahead)).element() },
        )
    )

    /** Only what is right in every way, in this device's time */
    fun read(body: ByteArray, ahead: Long, now: Long, since: Long = 0): List<SyncRecord> = try {
        decode<StoredRecords>(body).records.filter(SyncRecord::isValid)
            .map { it.copy(time = StorageClock.fromStorage(it.time, ahead, now)) }.filter { !it.removed || it.time > since }
    } catch (_: SyncException) {
        emptyList()
    }

    /** What a computer suggests, null from a phone or an older app */
    fun readRows(body: ByteArray, ahead: Long, now: Long): SuggestedRows? = try {
        decode<StoredRecords>(body).rows?.let(SuggestedRows::read)?.let { it.copy(time = StorageClock.fromStorage(it.time, ahead, now)) }
    } catch (_: SyncException) {
        null
    }

    /** What of [theirs] is newer than [mine], which is by the hash of its key as everywhere else */
    fun newer(mine: Map<String, SyncRecord>, theirs: List<SyncRecord>, now: Long): List<SyncRecord> = theirs.mapNotNull { record ->
        val entry = record.entry()
        val own = mine[entry.key]
        // A clock that was once wrong must not win forever
        val current = own?.entry()?.let { it.copy(time = it.time.coerceIn(0, now)) }
        if (SyncMerge.winner(current, entry, since = 0) != SyncMerge.Winner.Theirs) null else record.copy(time = maxOf(record.time, (own?.time ?: -1) + 1))
    }
}

/**
 * Files wait in the storage while the devices' clocks may be anything, so times in them are by the storage's own clock,
 * which every answer has. A device with a wrong clock would otherwise win or lose against all others.
 */
object StorageClock {
    /** Differences this small are only the network's, and are no reason to change times */
    private const val STEADY_MS = 10_000L

    /** A wrong time zone is still fine. Beyond it either clock is broken, and the storage does not get to move changes by more. */
    const val MAX_AHEAD_MS = 36 * 60 * 60_000L

    /** Other devices' changes can seem to be from a moment ahead */
    private const val AHEAD_MS = 60_000L

    /** What to reckon with, after [current] and now that the storage's clock seems [measured] ahead. It stays the same as long as it can. */
    fun next(current: Long, measured: Long?): Long = when {
        measured == null || kotlin.math.abs(measured - current) < STEADY_MS -> current
        kotlin.math.abs(measured) < STEADY_MS -> 0
        else -> measured
    }

    /** 0 stands for a time that is not known */
    fun toStorage(time: Long, ahead: Long): Long = if (time <= 0) time.coerceAtLeast(0) else (time + ahead).coerceAtLeast(1)
    fun fromStorage(time: Long, ahead: Long, now: Long): Long = if (time <= 0) 0 else (time - ahead).coerceIn(1, now + AHEAD_MS)
}
