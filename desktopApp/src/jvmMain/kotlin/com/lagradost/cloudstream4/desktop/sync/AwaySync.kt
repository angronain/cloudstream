package com.lagradost.cloudstream4.desktop.sync

import com.lagradost.cloudstream4.desktop.data.AppDirs
import com.lagradost.cloudstream4.desktop.data.AppLog
import com.lagradost.cloudstream4.desktop.data.AppStore
import com.lagradost.cloudstream4.desktop.data.JsonFileStore
import com.lagradost.cloudstream4.desktop.data.SecretStore
import com.lagradost.cloudstream4.desktop.data.SyncDevice
import com.lagradost.cloudstream4.desktop.data.SyncFile
import com.lagradost.cloudstream4.sync.StorageBox
import com.lagradost.cloudstream4.sync.StorageClock
import com.lagradost.cloudstream4.sync.StorageException
import com.lagradost.cloudstream4.sync.StorageFailure
import com.lagradost.cloudstream4.sync.StorageFolder
import com.lagradost.cloudstream4.sync.StorageGrant
import com.lagradost.cloudstream4.sync.StorageKey
import com.lagradost.cloudstream4.sync.StorageLogin
import com.lagradost.cloudstream4.sync.StorageMemory
import com.lagradost.cloudstream4.sync.StorageRecords
import com.lagradost.cloudstream4.sync.StorageRoot
import com.lagradost.cloudstream4.sync.SyncProfile
import com.lagradost.cloudstream4.sync.WebDav
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class StorageKind { Koofr, Nextcloud, Other }

/** Where the storage is and who signs in there. The password is in the system's secret store. */
data class AwayStorage(
    val kind: StorageKind,
    /** The user's own folder there, the sync makes one of its own in it */
    val address: String,
    val user: String,
    /** The user was told what plain http means and wants it in the home network */
    val allowHttp: Boolean = false,
) {
    internal val folder: String get() = (WebDav.parse(address) ?: throw StorageException(StorageFailure.NotFound)).newBuilder().addPathSegment(StorageFolder.NAME).build().toString()
    internal val isHttps: Boolean get() = WebDav.parse(address)?.isHttps == true

    companion object {
        const val KOOFR = "https://app.koofr.net/dav/Koofr"
    }
}

data class AwayStatus(
    /** Null when it is off */
    val storage: AwayStorage? = null,
    val lastSync: Long = 0,
    val busy: Boolean = false,
    /** Why the last try failed, and since when it does not work */
    val failure: StorageFailure? = null,
    val detail: String? = null,
    val failingSince: Long = 0,
    val computers: List<SyncDevice> = emptyList(),
    /** Files that were changed or put back by something else, they are ignored */
    val damaged: Int = 0,
)

/**
 * Syncs the libraries of all profiles with the other computers, and with the phones and TVs that are paired, through a
 * storage on the internet that only ever holds encrypted files. What is in it and who can read that is described at
 * [StorageKey]. Everything here waits for the network, so it is only called in the background. [Away] decides when.
 */
internal class AwaySync(
    private val store: AppStore,
    /** Has no password or key in it, and is not a part of backups */
    private val saved: JsonFileStore,
    secretStore: () -> SecretStore,
    private val deviceName: String,
    private val pairings: () -> PhonePairings,
    /** The phones to sync with, none when that is turned off */
    private val allPhones: () -> List<PairedPhone> = { pairings().phones.value },
    private val now: () -> Long = System::currentTimeMillis,
    /** Only for tests, a phone away from home must not send its password over plain http to whatever answers there */
    private val phonesUseHttp: Boolean = false,
    /** For the phones of a profile */
    private val suggested: PhoneSuggestions? = null,
) : PhonePairings.PhonesAway {
    private val secrets by lazy(secretStore)

    /** Not those a profile is only on offer to, they get it at home */
    private fun phones() = allPhones().filterNot { it.isOffer }

    /** One sync or change of the setup at a time */
    private val running = Any()

    /** For what is saved, never held while waiting for anything else */
    private val state = Any()
    private var cachedPassword: String? = null
    private var cachedRoot: StorageRoot? = null

    /** What the other computers' files said, by name */
    private val computers = LinkedHashMap<String, Computer>()

    private class Computer(val id: String, val shown: SyncDevice, val phones: Set<String>)

    // All that was written before is read again once after each start, so a library that was put back or lost is mended
    private var memory: StorageMemory = StorageMemory.read(saved.get<String>("memory")).forgetMarks()

    private val _status = MutableStateFlow(AwayStatus(saved.get<AwayStorage>("storage"), saved.get("lastSync", 0L)))
    val status: StateFlow<AwayStatus> = _status.asStateFlow()

    val isOn: Boolean get() = _status.value.storage != null

    private fun password(): String = synchronized(state) { cachedPassword ?: secrets.get(PASSWORD)?.also { cachedPassword = it } } ?: throw StorageException(StorageFailure.Password)

    private fun root(): StorageRoot = synchronized(state) {
        cachedRoot ?: secrets.get(ROOT)?.let(StorageRoot::read)?.also { cachedRoot = it }
    } ?: throw StorageException(StorageFailure.NoLibrary)

    private var keys: Map<String, Int>
        get() = saved.get("keys", emptyMap())
        set(value) = saved.set("keys", value)

    /** Changes whenever what phones get does */
    private var issue: Long
        get() = saved.get("issue", 0L)
        set(value) = saved.set("issue", value)

    /** Removed phones that have yet to find that in their box */
    private var leaving: Set<String>
        get() = saved.get("leaving", emptySet())
        set(value) = saved.set("leaving", value)

    /** Codes that were replaced, until nothing is left of them in the storage */
    private fun oldRoots(): List<StorageRoot> = secrets.get(OLD_ROOTS).orEmpty().split(' ').mapNotNull(StorageRoot::read)

    private fun dav(storage: AwayStorage, password: String) = WebDav(storage.folder, StorageLogin(storage.user, password), storage.allowHttp, now)

    // Setting it up

    /** Whether files can be written, read and deleted there. Fails with what is wrong. */
    fun test(storage: AwayStorage, password: String) {
        val dav = dav(storage, password)
        val folder = StorageFolder(dav, StorageMemory(), now).apply { open(create = true) }
        val key = StorageRoot.create().computers
        val name = key.name("test")
        // Not every storage says it
        if ((runCatching { dav.space() }.getOrNull() ?: Long.MAX_VALUE) < LEAST_SPACE) throw StorageException(StorageFailure.Full)
        try {
            folder.write(key, name, deviceName, ByteArray(100))
            val written = dav.get(name)?.let { key.open(name, it) }
            if (written?.body?.size != 100) throw StorageException(StorageFailure.NotStorage, "GET")
        } catch (t: Throwable) {
            runCatching { dav.delete(name) }
            throw t
        }
        dav.delete(name)
    }

    /**
     * Turns it on, after [test]ing it. [code] is from a computer that uses this storage already, null to start a library
     * there. When there is one it has to be [another] on purpose.
     */
    fun turnOn(storage: AwayStorage, password: String, code: String?, another: Boolean = false) = synchronized(running) {
        test(storage, password)
        val folder = StorageFolder(dav(storage, password), StorageMemory(), now).apply { open(create = true) }
        val root = if (code != null) find(folder, code) else {
            if (!another && folder.names.isNotEmpty()) throw StorageException(StorageFailure.Taken)
            StorageRoot.create()
        }
        secrets.set(PASSWORD, password)
        secrets.set(ROOT, root.code)
        synchronized(state) {
            cachedPassword = password
            cachedRoot = root
            issue++
        }
        computers.clear()
        remember(StorageMemory())
        saved.set("storage", storage)
        saved.set("lastSync", 0L)
        _status.value = AwayStatus(storage)
    }

    private fun find(folder: StorageFolder, code: String): StorageRoot {
        val root = StorageRoot.read(code) ?: throw StorageException(StorageFailure.NoLibrary)
        if (root.moved in folder.names) throw StorageException(StorageFailure.Moved)
        if (folder.names.none(root.computers::owns)) throw StorageException(StorageFailure.NoLibrary)
        return root
    }

    /** What another computer has to be given */
    fun code(): String = root().code

    /** Goes on with a new password for the same storage, the phones find it in their box as long as the old one still works */
    fun changePassword(password: String): Unit = synchronized(running) {
        val storage = _status.value.storage ?: return
        test(storage, password)
        secrets.set(PASSWORD, password)
        synchronized(state) {
            cachedPassword = password
            issue += 1
        }
    }

    /** Goes on with the code that another computer made */
    fun enterCode(code: String): Unit = synchronized(running) {
        val storage = _status.value.storage ?: return
        val folder = StorageFolder(dav(storage, password()), StorageMemory(), now).apply { open(create = true) }
        replace(find(folder, code))
    }

    /** Locks out the computers that have the old code, for one that was lost. The others need the new one. */
    fun renewCode(): Unit = synchronized(running) { replace(StorageRoot.create()) }

    private fun replace(root: StorageRoot) {
        // First, so whatever happens after this the old files are removed
        secrets.set(OLD_ROOTS, (oldRoots() + root()).map { it.code }.distinct().joinToString(" "))
        saved.set("replaced", true)
        secrets.set(ROOT, root.code)
        synchronized(state) {
            cachedRoot = root
            issue++
        }
        computers.clear()
        remember(memory.forgetMarks())
    }

    /** Stops here, and takes this computer's files out of the storage if it can be reached. False if it could not. */
    fun turnOff(): Boolean = synchronized(running) {
        val storage = _status.value.storage ?: return true
        val left = runCatching { leave(storage) }.isSuccess
        listOf(PASSWORD, ROOT, OLD_ROOTS).forEach { name -> runCatching { secrets.remove(name) } }
        leaving.forEach { id -> runCatching { secrets.remove(BOX + id) } }
        synchronized(state) {
            cachedPassword = null
            cachedRoot = null
            leaving = emptySet()
            issue++
        }
        saved.set("storage", null)
        computers.clear()
        remember(StorageMemory())
        _status.value = AwayStatus()
        left
    }

    private fun leave(storage: AwayStorage) {
        val folder = StorageFolder(dav(storage, password()), memory, now).apply { open(create = false) }
        val root = root()
        phones().forEach { phone -> pairings().storageKey(phone.id)?.let { tell(folder, StorageBox(it), null) } }
        folder.delete(root.computers.name(store.deviceId))
        val alone = folder.names.none { root.computers.owns(it) && it != root.moved }
        (store.profiles.list.value.map { it.id } + keys.keys).distinct().forEach { profile ->
            val key = StorageKey(root.profile(profile, keys[profile] ?: 1))
            // The phones only knew the storage from this computer, so their files go as well
            val own = phones().filter { it.profileId == profile }.map { key.name(it.id) } + key.name(store.deviceId)
            folder.names.filter { if (alone) key.owns(it) else it in own }.forEach(folder::delete)
        }
    }

    // Phones

    override fun grant(phone: PairedPhone): StorageGrant? {
        val storage = _status.value.storage ?: return null
        if (!storage.isHttps && !phonesUseHttp) return null
        val number = synchronized(state) { keys[phone.profileId] ?: 1.also { keys = keys + (phone.profileId to 1) } }
        // Fails while the system's secret store is locked, the phone keeps what it has then
        return StorageGrant(storage.folder, storage.user, password(), root().profile(phone.profileId, number).hex(), issue)
    }

    override fun removed(phone: PairedPhone, storageKey: ByteArray?) {
        // What it was only offered it never had a key of
        if (!isOn || phone.isOffer) return
        // Only noted here, the next sync writes everything under the new key and removes the old files
        synchronized(state) {
            keys = keys + (phone.profileId to (keys[phone.profileId] ?: 1) + 1)
            issue++
        }
        if (storageKey != null) {
            secrets.set(BOX + phone.id, storageKey.hex())
            synchronized(state) { leaving = leaving + phone.id }
        }
        onRemoved()
    }

    /** Called when a phone was removed, the sooner the storage knows the better */
    var onRemoved: () -> Unit = {}

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
    private fun String.unhex() = ByteArray(length / 2) { substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    // Syncing

    private fun remember(value: StorageMemory) {
        if (value == memory) return
        memory = value
        saved.set("memory", value.text())
    }

    /** Of what was written last, null until something was since the start */
    @Volatile
    private var written: Int? = null

    private fun contentHash(file: SyncFile) = (file.contentHash() * 31 + issue.toInt()) * 31 + phones().map { Triple(it.id, pairings().person(it.id), suggested?.state(it.profileId)) }.hashCode()

    /** Tells if something here changed since the last sync */
    fun hasChanges(): Boolean = written.let { it != null && it != contentHash(store.syncFile(deviceName)) }

    /** Fails with what went wrong, everything that was done until then counts */
    fun sync(): Unit = synchronized(running) {
        val storage = _status.value.storage ?: return
        _status.value = _status.value.copy(busy = true)
        try {
            try {
                attempt(storage)
            } catch (e: StorageException) {
                // An answer was lost before, or this computer's data was copied to another one. Its file is read then.
                if (e.failure != StorageFailure.Changed) throw e
                attempt(storage)
            }
            val time = now()
            saved.set("lastSync", time)
            _status.value = AwayStatus(storage, time, computers = computers.values.map { it.shown }.sortedByDescending { it.savedAt }, damaged = memory.damaged(time))
        } catch (t: Throwable) {
            val e = t as? StorageException ?: StorageException(StorageFailure.Broken, t.javaClass.simpleName, cause = t)
            val before = _status.value
            // Without the address, it is someone's own server
            if (before.failure != e.failure) AppLog.log("Away sync: ${e.message}")
            _status.value = before.copy(busy = false, failure = e.failure, detail = e.detail, failingSince = before.failingSince.takeIf { before.failure != null } ?: now())
            throw e
        }
    }

    private fun attempt(storage: AwayStorage) {
        val root = root()
        val folder = StorageFolder(dav(storage, password()), memory, now)
        try {
            folder.open(create = true)
            if (root.moved in folder.names) throw StorageException(StorageFailure.Moved)
            readComputers(folder, root)
            pairings().forgetDeletedProfiles()
            // First of all what a removed device must no longer find, that also makes room
            tellRemoved(folder)
            cleanUp(folder, root)

            val phones = phones().filter { storage.isHttps || phonesUseHttp }
            val grants = phones.mapNotNull { phone -> grant(phone)?.let { phone to it } }
            val active = (phones.map { it.profileId } + computers.values.flatMap { it.phones }).toSet().filter { store.data(it) != null }
            val shared = active.associateWith { StorageKey(root.profile(it, keys[it] ?: 1)) }
            shared.forEach { (profile, key) -> readPhones(folder, key, profile) }
            grants.forEach { (phone, grant) -> pairings().storageKey(phone.id)?.let { tell(folder, StorageBox(it), grant, pairings().person(phone.id)) } }

            val current = store.syncFile(deviceName)
            val content = contentHash(current)
            val own = AwayFile(current.cleaned().toStorage(folder.ahead), keys, phones.mapTo(sortedSetOf()) { it.profileId })
            folder.write(root.computers, root.computers.name(store.deviceId), deviceName, own.write())
            shared.forEach { (profile, key) ->
                val library = store.data(profile)?.syncSnapshot("", "") ?: return@forEach
                folder.write(key, key.name(store.deviceId), deviceName, StorageRecords.write(DesktopLibrary.records(library), folder.ahead, rows = suggested?.rows(profile)))
            }
            written = content
        } finally {
            remember(folder.memory)
        }
    }

    private fun readComputers(folder: StorageFolder, root: StorageRoot) {
        val names = folder.names.filter(root.computers::owns)
        computers.keys.retainAll(names.toSet())
        val own = root.computers.name(store.deviceId)
        folder.read(root.computers, names) { name, file ->
            val theirs = try {
                AwayFile.read(file.body)
            } catch (e: Exception) {
                // Written by a computer that has the code, so this is a mistake of some version of the app
                AppLog.log("Away sync: could not read a computer's file, ${e.javaClass.simpleName}")
                return@read
            }
            store.merge(theirs.file.fromStorage(folder.ahead, now()))
            synchronized(state) {
                val newer = theirs.keys.filter { (profile, number) -> number > (keys[profile] ?: 0) }
                if (newer.isNotEmpty()) {
                    keys = keys + newer
                    // This computer's phones need the new key as well
                    issue++
                }
            }
            if (name != own) computers[name] = Computer(
                theirs.file.main.device, SyncDevice(file.header.device, StorageClock.fromStorage(file.header.time, folder.ahead, now())), theirs.phones,
            )
        }
    }

    private fun readPhones(folder: StorageFolder, key: StorageKey, profile: String) {
        // Those of computers have nothing that is not in their other file
        val skipped = computers.values.mapTo(HashSet()) { key.name(it.id) }
        folder.read(key, folder.names.filter { key.owns(it) && it !in skipped }) { _, file ->
            if (store.data(profile) == null) return@read
            val library = DesktopLibrary({ store.data(profile)?.syncSnapshot("", "") ?: error("Deleted") }) { store.data(profile)?.mergeSync(it) }
            library.take(StorageRecords.newer(library.records(), StorageRecords.read(file.body, folder.ahead, now()), now()))
        }
    }

    private fun tell(folder: StorageFolder, box: StorageBox, grant: StorageGrant?, person: SyncProfile? = null) {
        folder.read(box.key, listOf(box.name)) { _, _ -> }
        folder.write(box.key, box.name, deviceName, box.body(grant, person))
    }

    private fun tellRemoved(folder: StorageFolder) = leaving.forEach { id ->
        secrets.get(BOX + id)?.let { tell(folder, StorageBox(it.unhex()), null) }
        secrets.remove(BOX + id)
        synchronized(state) { leaving = leaving - id }
    }

    /** Removes what was written under earlier keys, by whichever device, and all of deleted profiles */
    private fun cleanUp(folder: StorageFolder, root: StorageRoot) {
        val deleted = store.profiles.deleted.keys.filter { store.data(it) == null }
        keys.forEach { (profile, number) ->
            (1..if (profile in deleted) number else number - 1).forEach { old -> removeAll(folder, StorageKey(root.profile(profile, old))) }
        }
        if (!saved.get("replaced", false)) return
        oldRoots().filter { it.code != root.code }.forEach { old ->
            // The computers that still have the old code find this and stop
            if (old.moved !in folder.names) folder.write(old.computers, old.moved, deviceName, ByteArray(0))
            removeAll(folder, old.computers, except = old.moved)
            keys.forEach { (profile, number) -> (1..number).forEach { removeAll(folder, StorageKey(old.profile(profile, it))) } }
        }
        secrets.remove(OLD_ROOTS)
        saved.set("replaced", false)
    }

    private fun removeAll(folder: StorageFolder, key: StorageKey, except: String? = null) =
        folder.names.filter { key.owns(it) && it != except }.forEach(folder::delete)

    companion object {
        private const val PASSWORD = "away/password"
        private const val ROOT = "away/code"
        private const val OLD_ROOTS = "away/old-codes"
        private const val BOX = "away/box/"
        private const val LEAST_SPACE = 5_000_000L

        fun openStore() = JsonFileStore(java.io.File(AppDirs.dataDir, "away.json"))
    }
}
