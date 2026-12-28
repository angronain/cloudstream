package com.lagradost.cloudstream4.sync

/**
 * The phone's side of the sync away from home, with what the desktop app gave it. Everything it reads and writes is of
 * the one profile it is paired with, see [StorageKey].
 */
class PhoneStorage(
    /** Of the pairing, see [PairingKey] */
    private val pairing: PairingKey,
    private val name: String,
    grant: StorageGrant,
    memory: StorageMemory,
    /** When it was paired, by this phone's clock. What was removed before never carries over. */
    private val since: Long,
    private val library: PhoneLibrary,
    private val now: () -> Long = System::currentTimeMillis,
    /** Only for tests, the desktop app gives out nothing but https */
    private val allowHttp: Boolean = false,
) {
    /** Can be another one after [sync], also after one that failed. To be saved with [memory]. */
    var grant: StorageGrant = grant
        private set

    /** To be saved after the library */
    var memory: StorageMemory = memory
        private set

    /** How the profile is now, if there was news of it. To be saved also after a [sync] that failed. */
    var person: SyncProfile? = null
        private set

    /** The newest suggestions that were not read before, if there are any. To be saved before [memory]. */
    var rows: SuggestedRows? = null
        private set

    /**
     * Takes in what the others wrote and writes what is new here. [library] has to have collected the phone's changes,
     * and is to be applied after. Fails with [StorageFailure.Removed] when the desktop app removed this device.
     */
    fun sync() {
        try {
            attempt()
        } catch (e: StorageException) {
            if (e.failure != StorageFailure.Changed) throw e
            // Only this phone writes its file, so this is one whose answer was lost
            attempt()
        }
    }

    private fun attempt() {
        // Once more when there is a new grant: the files are under other names then, or in another place
        repeat(2) {
            val folder = StorageFolder(WebDav(grant.address, StorageLogin(grant.user, grant.password), allowHttp, now), memory, now)
            val newer = try {
                folder.open(create = false)
                checkBox(folder) ?: return exchange(folder)
            } finally {
                memory = folder.memory
            }
            if (newer.address != grant.address) memory = StorageMemory()
            grant = newer
        }
    }

    /** A new grant, if there is one */
    private fun checkBox(folder: StorageFolder): StorageGrant? {
        val box = StorageBox(pairing.storageKey)
        var found: StorageGrant? = null
        folder.read(box.key, listOf(box.name)) { name, file ->
            val content = decode<StoredBox>(file.body)
            val next = content.grant
            if (next == null) {
                // Nobody else looks into it, and it has done its work
                runCatching { folder.delete(name) }
                throw StorageException(StorageFailure.Removed)
            }
            content.person?.let { person = it.checked() }
            if (next.issue > grant.issue) found = next
        }
        return found
    }

    private fun exchange(folder: StorageFolder) {
        val key = StorageKey(SyncCrypto.unhex(grant.key, 32) ?: throw StorageException(StorageFailure.Broken))
        val own = key.name(pairing.id)
        folder.read(key, folder.names.filter(key::owns)) { _, file ->
            library.take(StorageRecords.read(file.body, folder.ahead, now(), since))
            StorageRecords.readRows(file.body, folder.ahead, now())?.let { if (it.replaces(rows)) rows = it }
        }
        folder.write(key, own, name, StorageRecords.write(library.records().values, folder.ahead, since))
    }

    companion object {
        /** The user removed the computer here, so what this phone left there has no use. Works or not. */
        fun leave(pairing: PairingKey, grant: StorageGrant, allowHttp: Boolean = false) {
            runCatching {
                val key = StorageKey(SyncCrypto.unhex(grant.key, 32) ?: return)
                WebDav(grant.address, StorageLogin(grant.user, grant.password), allowHttp).delete(key.name(pairing.id))
            }
        }
    }
}
