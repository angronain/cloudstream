package com.lagradost.cloudstream4.sync

import kotlinx.serialization.Serializable

/** What a device remembers of the files in the storage, there is nothing secret in it */
@Serializable
data class StorageMemory(val files: Map<String, File> = emptyMap(), /** How far the storage's clock is ahead */ val ahead: Long = 0) {
    @Serializable
    data class File(
        /** The highest number seen, an older version is never taken in again */
        val number: Long = 0,
        val id: String = "",
        /** Of the version that was taken in or written, see [DavFile.mark] */
        val mark: String? = null,
        /** Of what this device wrote */
        val hash: String? = null,
        /** The mark of a version that is damaged or old, and since when there is one */
        val bad: String? = null,
        val badSince: Long = 0,
    )

    fun text() = encode(this).toString(Charsets.UTF_8)

    /** Everything is read once more, only the numbers stay */
    fun forgetMarks() = copy(files = files.mapValues { it.value.copy(mark = null, bad = null) })

    /** Files that something else changed or put back, and that stayed so. A write that was cut off looks the same for a moment. */
    fun damaged(now: Long) = files.values.count { it.bad != null && now - it.badSince > DAMAGED_MS }

    companion object {
        private const val DAMAGED_MS = 30 * 60_000L

        fun read(text: String?): StorageMemory = text?.let { runCatching { decode<StorageMemory>(it.toByteArray()) }.getOrNull() } ?: StorageMemory()
    }
}

/** The folder in the storage during one sync. [memory] is to be saved after what was taken in is. */
class StorageFolder(private val dav: WebDav, var memory: StorageMemory, private val now: () -> Long = System::currentTimeMillis) {
    private val files = LinkedHashMap<String, DavFile>()

    val names: List<String> get() = files.keys.toList()
    val ahead: Long get() = memory.ahead

    /** Looks what is there, and makes the folder if [create] */
    fun open(create: Boolean) {
        val listed = dav.list() ?: if (create) {
            dav.makeFolder()
            dav.list() ?: throw StorageException(StorageFailure.NotFound)
        } else throw StorageException(StorageFailure.NotFound)
        files.clear()
        listed.filter { !it.folder && StorageKey.isName(it.name) }.forEach { files[it.name] = it }
        val ahead = StorageClock.next(memory.ahead, dav.clockAhead)
        if (kotlin.math.abs(ahead) > StorageClock.MAX_AHEAD_MS) throw StorageException(StorageFailure.Clock)
        memory = memory.copy(ahead = ahead)
    }

    private fun remember(name: String, change: (StorageMemory.File) -> StorageMemory.File) {
        memory = memory.copy(files = memory.files + (name to change(memory.files[name] ?: StorageMemory.File())))
    }

    /**
     * Hands [use] the files that changed since the last time. This device's own is one of them if something else wrote it,
     * like a copy of this device, so that nothing is lost when it is written again.
     */
    fun read(key: StorageKey, names: List<String>, use: (name: String, file: StoredFile) -> Unit) = names.forEach { name ->
        val listed = files[name] ?: return@forEach
        val known = memory.files[name]
        if (known != null && (known.mark == listed.mark || known.bad == listed.mark)) return@forEach
        val bytes = dav.get(name) ?: return@forEach
        val file = key.open(name, bytes)
        if (file == null || (known != null && file.header.number < known.number)) {
            // No hash, so this device writes its own again
            remember(name) { it.copy(bad = listed.mark, badSince = if (it.bad == null) now() else it.badSince, hash = null) }
            return@forEach
        }
        val same = known != null && file.header.number == known.number && file.header.id == known.id && known.hash != null
        if (!same) use(name, file)
        remember(name) {
            it.copy(number = file.header.number, id = file.header.id, mark = listed.mark, hash = if (same) it.hash else null, bad = null, badSince = 0)
        }
    }

    /** Writes this device's file if [body] is not what is there already. Call [read] for it before. */
    fun write(key: StorageKey, name: String, device: String, body: ByteArray, hash: String = hash(body)): Boolean {
        val listed = files[name]
        val known = memory.files[name]
        if (listed != null && known != null && known.hash == hash && known.mark == listed.mark) return false
        val time = StorageClock.toStorage(now(), ahead)
        // From the time, so it goes up even if this device forgot what it wrote before
        val header = StoredHeader(number = maxOf((known?.number ?: 0) + 1, time), id = SyncCrypto.hex(SyncCrypto.randomBytes(8)), time = time, device = device)
        val etag = dav.put(name, key.seal(name, header, body), listed?.strongEtag, always = listed != null)
        remember(name) { StorageMemory.File(header.number, header.id, etag, hash) }
        files[name] = DavFile(name, false, etag, null, null)
        return true
    }

    fun delete(name: String) {
        dav.delete(name)
        files.remove(name)
        memory = memory.copy(files = memory.files - name)
    }

    companion object {
        /** The folder's name in the storage, neutral but not a riddle to whoever finds it there */
        const val NAME = "sync-data"

        fun hash(body: ByteArray) = SyncCrypto.hex(SyncCrypto.sha256(body))
    }
}

/**
 * When to look at the storage: a moment after a change, every few minutes for those of others, and after failures with
 * longer and longer pauses. Nothing runs here, the apps ask it.
 */
class StorageSchedule(private val now: () -> Long = System::currentTimeMillis, private val everyMs: Long = 5 * 60_000L) {
    private var changedAt: Long? = null
    private var lastRun: Long? = null
    private var failures = 0
    private var pausedUntil = 0L

    /** Since when it does not work, null if it does */
    var failingSince: Long? = null
        private set

    val hasChanges: Boolean @Synchronized get() = changedAt != null
    val isPaused: Boolean @Synchronized get() = pausedUntil > now()

    @Synchronized
    fun changed() {
        if (changedAt == null) changedAt = now()
    }

    @Synchronized
    fun isDue(): Boolean {
        val now = now()
        val last = lastRun ?: return now >= pausedUntil
        // The clock was set back
        if (last > now) return true
        if (now < pausedUntil) return false
        val changed = changedAt
        return now - last >= everyMs || (changed != null && now - changed >= AFTER_CHANGE_MS && now - last >= AT_MOST_EVERY_MS)
    }

    /** What changes from here on is for the next time */
    @Synchronized
    fun started() {
        changedAt = null
        lastRun = now()
    }

    @Synchronized
    fun worked() {
        failures = 0
        pausedUntil = 0
        failingSince = null
    }

    @Synchronized
    fun failed(e: StorageException) {
        failures++
        if (failingSince == null) failingSince = now()
        changedAt = changedAt ?: now()
        pausedUntil = now() + pause(e, failures)
    }

    /** The user asked, or something was set that can make it work */
    @Synchronized
    fun reset() {
        failures = 0
        pausedUntil = 0
        lastRun = null
    }

    companion object {
        const val AFTER_CHANGE_MS = 30_000L
        /** The place in a video changes all the time while it plays */
        const val AT_MOST_EVERY_MS = 3 * 60_000L
        private const val HOUR = 60 * 60_000L
        private const val SAID_AFTER_MS = 24 * HOUR

        fun pause(e: StorageException, failures: Int): Long {
            val longer = 60_000L shl (failures - 1).coerceIn(0, 10)
            return when (e.failure) {
                // Asking again changes nothing, and storages lock accounts after a few wrong ones
                StorageFailure.Password, StorageFailure.Removed, StorageFailure.Moved, StorageFailure.OldApp -> 12 * HOUR
                StorageFailure.Unreachable -> longer.coerceAtMost(10 * 60_000L)
                StorageFailure.Changed -> 5_000L * failures.coerceAtMost(60)
                else -> maxOf(longer.coerceAtMost(HOUR), e.retryAfterMs ?: 0)
            }
        }

        /** Whether the user has to know: right away if only they can do something about it, otherwise when it does not pass */
        fun isWorthSaying(failure: StorageFailure, failingForMs: Long): Boolean = when (failure) {
            StorageFailure.Password, StorageFailure.Full, StorageFailure.Moved, StorageFailure.OldApp, StorageFailure.Clock, StorageFailure.Removed, StorageFailure.NotSecure -> true
            else -> failingForMs > SAID_AFTER_MS
        }
    }
}
