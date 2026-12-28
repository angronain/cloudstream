package com.lagradost.cloudstream3.desktopsync

import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.sync.PairingKey
import com.lagradost.cloudstream4.sync.PhoneLibrary
import com.lagradost.cloudstream4.sync.PhoneStorage
import com.lagradost.cloudstream4.sync.StorageException
import com.lagradost.cloudstream4.sync.StorageFailure
import com.lagradost.cloudstream4.sync.StorageGrant
import com.lagradost.cloudstream4.sync.StorageMemory
import com.lagradost.cloudstream4.sync.StorageSchedule
import com.lagradost.cloudstream4.sync.SuggestedRows
import com.lagradost.cloudstream4.sync.SyncProfile
import java.io.File

/**
 * The storage on the internet that a computer told this device about, for when that computer is not in the same network.
 * It is only asked while the app is open, and not more often than [StorageSchedule] allows.
 */
internal class DesktopStorage(
    /** Null if there is no place for it, everything is read each time then */
    private val folder: () -> File?,
    private val now: () -> Long = System::currentTimeMillis,
    /** Only for tests */
    private val allowHttp: Boolean = false,
) {
    class Result(
        /** To be used from now on, null if the computer took it back */
        val grant: StorageGrant?,
        /** Null if it worked */
        val failure: StorageFailure?,
        /** Only what the user can do something about, or what has not worked for a day */
        val isWorthSaying: Boolean,
        /** How the profile is now, null if there is no news of it */
        val person: SyncProfile? = null,
    )

    private val schedules = HashMap<String, StorageSchedule>()

    private fun schedule(id: String) = synchronized(schedules) { schedules.getOrPut(id) { StorageSchedule(now) } }
    private fun file(id: String) = folder()?.let { File(it, "storage_$id.json") }

    /** Something here changed, so the next sync can be sooner */
    fun changed(id: String) = schedule(id).changed()

    /** Whether it is time for a sync, also right before the app closes if [closing] */
    fun isDue(id: String, closing: Boolean): Boolean = schedule(id).run { isDue() || (closing && hasChanges && !isPaused) }

    /** The user asked, or the computer gave out something new */
    fun reset(id: String) = schedule(id).reset()

    /** Everything is read again the next time, for a library that is not the one it was */
    fun forgetMarks(id: String) = write(id, read(id).forgetMarks())

    fun forget(id: String) {
        synchronized(schedules) { schedules.remove(id) }
        file(id)?.delete()
    }

    private fun read(id: String): StorageMemory = StorageMemory.read(file(id)?.takeIf { it.exists() }?.let { runCatching { it.readText() }.getOrNull() })

    private fun write(id: String, memory: StorageMemory) {
        val file = file(id) ?: return
        val next = File(file.path + ".new")
        next.writeText(memory.text())
        next.renameTo(file)
    }

    /** Waits for the network. [finished] has to apply and save [library], which happens even if only a part of it worked. */
    fun sync(key: PairingKey, name: String, grant: StorageGrant, since: Long, library: PhoneLibrary, suggested: (SuggestedRows) -> Unit = {}, finished: () -> Unit): Result {
        val schedule = schedule(key.id)
        val before = read(key.id)
        val storage = PhoneStorage(key, name, grant, before, since, library, now, allowHttp)
        schedule.started()
        val failure = try {
            library.collect()
            storage.sync()
            schedule.worked()
            null
        } catch (e: StorageException) {
            schedule.failed(e)
            e.failure
        } catch (e: Exception) {
            logError(e)
            schedule.failed(StorageException(StorageFailure.Broken))
            StorageFailure.Broken
        }
        // The other way around a phone that turns off in between would never take in what it only remembers to have read
        finished()
        storage.rows?.let(suggested)
        if (storage.memory != before) write(key.id, storage.memory)
        val failing = schedule.failingSince?.let { now() - it } ?: 0
        return Result(
            storage.grant.takeIf { failure != StorageFailure.Removed }, failure,
            failure != null && failure != StorageFailure.Removed && StorageSchedule.isWorthSaying(failure, failing),
            storage.person,
        )
    }
}
