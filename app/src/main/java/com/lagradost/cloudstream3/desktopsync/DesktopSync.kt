package com.lagradost.cloudstream3.desktopsync

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import com.lagradost.cloudstream3.APIHolder.getApiFromNameNull
import com.lagradost.cloudstream3.BuildConfig
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.syncproviders.AccountManager
import com.lagradost.cloudstream3.ui.APIRepository
import com.lagradost.cloudstream3.ui.result.getId
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream4.sync.DesktopInfo
import com.lagradost.cloudstream4.sync.KnownPins
import com.lagradost.cloudstream4.sync.OfferedProfile
import com.lagradost.cloudstream4.sync.PairingKey
import com.lagradost.cloudstream4.sync.PhoneLibrary
import com.lagradost.cloudstream4.sync.PhoneSession
import com.lagradost.cloudstream4.sync.PhoneStorage
import com.lagradost.cloudstream4.sync.PhoneTitle
import com.lagradost.cloudstream4.sync.PinAnswer
import com.lagradost.cloudstream4.sync.StorageFailure
import com.lagradost.cloudstream4.sync.StorageGrant
import com.lagradost.cloudstream4.sync.SuggestedRows
import com.lagradost.cloudstream4.sync.SyncAddress
import com.lagradost.cloudstream4.sync.SyncException
import com.lagradost.cloudstream4.sync.SyncFailure
import com.lagradost.cloudstream4.sync.SyncPin
import com.lagradost.cloudstream4.sync.SyncProfile
import com.lagradost.cloudstream4.sync.SyncTitle
import com.lagradost.cloudstream4.sync.further
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.io.File
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/** A computer whose desktop app one of the accounts syncs with */
@Serializable
data class PairedDesktop(
    @SerialName("id") val id: String,
    @SerialName("name") val name: String,
    /** Its profile, picked there when it was paired */
    @SerialName("profile") val profile: String,
    /** Key index of the account, whatever account is in use only this one is synced with it */
    @SerialName("account") val account: Int,
    @SerialName("host") val host: String,
    @SerialName("port") val port: Int,
    /** The keys, see [KeyBox] */
    @SerialName("key") val key: String,
    /** What was removed before this never carries over */
    @SerialName("since") val since: Long,
    /** False until a sync was finished, also after a backup was put back */
    @SerialName("synced") val synced: Boolean = false,
    @SerialName("lastSync") val lastSync: Long = 0,
    /** The storage to sync with away from home, with its password and key. See [KeyBox], empty if there is none. */
    @SerialName("storage") val storage: String = "",
    /** How the profile is there: its name, picture, age limit and who has a PIN. Null from an older app. */
    @SerialName("person") val person: SyncProfile? = null,
    /** Further profiles this device may have, which no account has taken yet */
    @SerialName("offers") val offers: List<OfferedProfile> = emptyList(),
    /** Whether the account has the profile's name and picture. Null until that is clear or somebody said so. */
    @SerialName("follows") val follows: Boolean? = null,
    /** The computer said it does not know this device anymore */
    @SerialName("forgotten") val forgotten: Boolean = false,
    /** It can be steered from here, see [ComputerRemote]. False from an older app, or when it is turned off there. */
    @SerialName("remote") val remote: Boolean = false,
) {
    val address get() = SyncAddress(host, port)
}

@Serializable
private data class PairedDesktops(@SerialName("computers") val computers: List<PairedDesktop>)

/**
 * Keeps the library of an account the same as that of a profile in the desktop app, over the home network. It only runs
 * while the app is open: when it opens, a moment after the library changed, every few minutes, and once when it closes.
 * When the computer is not there the same goes through its storage on the internet, if it has one, see [DesktopStorage].
 */
object DesktopSync {
    /** The desktop app is only made by this fork */
    val isAvailable: Boolean get() = BuildConfig.UPDATE_REPOSITORY.isNotBlank()

    private const val EVERY_MS = 5 * 60_000L
    private const val AT_MOST_EVERY_MS = 45_000L
    private const val AFTER_CHANGE_MS = 15_000L

    /** Extensions take a moment to load, without them no title has a number yet */
    private const val AFTER_START_MS = 8_000L
    private const val PAGES_PER_SYNC = 15

    /** Computers in one home that a lost one is looked for among */
    private const val MAX_TRIED = 5
    private const val PAGE_AGAIN_MS = 60 * 60_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private var loop: Job? = null
    private val wake = Channel<Unit>(Channel.CONFLATED)

    @Volatile
    private var changed = false

    private val libraries = HashMap<Int, PhoneLibrary>()
    private val saved = HashMap<Int, String>()

    /** The last pages that were opened, for a library that is paired or read later */
    private val pages = ArrayDeque<PhoneTitle>()
    private val pageTries = HashMap<String, Long>()

    // Not a part of Android's backups: the keys are only for this device, and another one would sync as if it was this one
    private val folder: File? get() = CloudStreamApp.context?.let { File(it.noBackupFilesDir, "desktop_sync").apply { mkdirs() } }

    private val _computers by lazy { MutableStateFlow(readComputers()) }
    val computers: StateFlow<List<PairedDesktop>> get() = _computers.asStateFlow()

    /** What went wrong the last time, by computer */
    private val _failures = MutableStateFlow<Map<String, SyncFailure>>(emptyMap())
    val failures: StateFlow<Map<String, SyncFailure>> = _failures.asStateFlow()

    private val storage = DesktopStorage({ folder })

    /** What is wrong with the storage of a computer, only what is worth saying */
    private val _storageFailures = MutableStateFlow<Map<String, StorageFailure>>(emptyMap())
    val storageFailures: StateFlow<Map<String, StorageFailure>> = _storageFailures.asStateFlow()

    /** Computers that did not answer the last time */
    private val away: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())

    private val _syncing = MutableStateFlow(false)
    val syncing: StateFlow<Boolean> = _syncing.asStateFlow()

    val deviceName: String
        get() {
            val name = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
            return if (Build.MODEL.startsWith(Build.MANUFACTURER, ignoreCase = true)) Build.MODEL else name
        }

    /** The PINs that were typed here, see [AccountProfiles.check] */
    internal val pins by lazy {
        KnownPins(
            folder?.let { File(it, "pins.json") }?.takeIf { it.exists() }?.let { runCatching { it.readText() }.getOrNull() },
            KeyBox::seal, KeyBox::open, { write("pins.json", it) },
        )
    }

    private fun readComputers(): List<PairedDesktop> = try {
        folder?.let { File(it, "computers.json") }?.takeIf { it.exists() }?.let { parseJson<PairedDesktops>(it.readText()).computers }.orEmpty()
    } catch (e: Exception) {
        logError(e)
        emptyList()
    }

    private fun write(name: String, text: String) {
        val folder = folder ?: return
        val next = File(folder, "$name.new")
        next.writeText(text)
        // In one step, so a phone that turns off leaves the old one
        if (!next.renameTo(File(folder, name))) logError(Exception("Could not save $name"))
    }

    private fun change(transform: (List<PairedDesktop>) -> List<PairedDesktop>) {
        val limit = AgeLimit.maxAge
        _computers.update(transform)
        write("computers.json", PairedDesktops(_computers.value).toJson())
        // What is on the screen was chosen for another age
        if (AgeLimit.maxAge != limit) {
            MainActivity.reloadHomeEvent(true)
            MainActivity.bookmarksUpdatedEvent(true)
            MainActivity.reloadLibraryEvent(true)
        }
    }

    // What the computers suggest

    private fun rowsFile(account: Int) = "rows_$account.json"
    private val suggestions = HashMap<Int, SuggestedRows?>()

    /** For the profile of an account, null for one that syncs with nothing or has none yet */
    fun suggestions(account: Int): SuggestedRows? {
        if (!isAvailable || _computers.value.none { it.account == account && !it.forgotten }) return null
        return synchronized(suggestions) {
            suggestions.getOrPut(account) { folder?.let { File(it, rowsFile(account)) }?.takeIf { it.exists() }?.let { file -> runCatching { file.readText() }.getOrNull() }?.let(SuggestedRows::read) }
        }
    }

    private fun suggested(account: Int, rows: SuggestedRows) {
        synchronized(suggestions) {
            if (!rows.replaces(suggestions(account))) return
            suggestions[account] = rows
            write(rowsFile(account), rows.text())
        }
        if (account == DataStoreHelper.selectedKeyIndex) SuggestedHome.changed(true)
    }

    // Libraries

    private fun libraryFile(account: Int) = "library_$account.json"

    private fun library(account: Int): PhoneLibrary = synchronized(libraries) {
        libraries.getOrPut(account) {
            val text = folder?.let { File(it, libraryFile(account)) }?.takeIf { it.exists() }?.let { runCatching { it.readText() }.getOrNull() }.orEmpty()
            val since = _computers.value.filter { it.account == account }.minOfOrNull { it.since } ?: System.currentTimeMillis()
            PhoneLibrary(AccountLibrary("$account"), PhoneLibrary.State.read(text), since).also { library -> pages.forEach(library::titleLoaded) }
        }
    }

    private fun save(account: Int) {
        val text = library(account).state().text()
        if (saved.put(account, text) != text) write(libraryFile(account), text)
    }

    private fun forgetLibrary(account: Int) = synchronized(libraries) {
        libraries.remove(account)
        saved.remove(account)
        folder?.let { File(it, libraryFile(account)).delete() }
        synchronized(suggestions) { suggestions.remove(account) }
        folder?.let { File(it, rowsFile(account)).delete() }
    }

    /** Shows what the sync changed, if it was in the account in use */
    private fun show(account: Int) {
        if (account != DataStoreHelper.selectedKeyIndex) return
        AccountManager.localListApi.requireLibraryRefresh = true
        MainActivity.bookmarksUpdatedEvent(true)
        MainActivity.reloadLibraryEvent(true)
    }

    /**
     * The page of a title was loaded: the only moment that shows which episode has which number here. Called before the
     * page is shown, so that it has what came from the desktop app.
     */
    fun titleLoaded(response: LoadResponse, requestedUrl: String, id: Int) {
        if (!isAvailable) return
        try {
            val page = phoneTitle(response, requestedUrl, id)
            val accounts = _computers.value.map { it.account }.distinct()
            synchronized(libraries) {
                pages.removeAll { it.id == id }
                pages.addLast(page)
                while (pages.size > 20) pages.removeFirst()
            }
            accounts.forEach { account -> if (library(account).titleLoaded(page)) show(account) }
        } catch (t: Throwable) {
            // Never in the way of the page
            logError(t)
        }
    }

    // When to sync

    /** The user changed something */
    fun libraryChanged() {
        if (!isAvailable || _computers.value.isEmpty()) return
        changed = true
        _computers.value.forEach { storage.changed(it.id) }
        wake.trySend(Unit)
    }

    fun onResume() {
        if (!isAvailable) return
        loop?.cancel()
        loop = scope.launch {
            CloudStreamApp.context?.let { context -> runCatching { AccountProfiles.drawMissing(context) }.onFailure { logError(it) } }
            delay(AFTER_START_MS)
            while (true) {
                if (_computers.value.isNotEmpty()) syncAll()
                // Nobody answered: the computer is off, a change is no reason to look for it again right away
                if (away.isNotEmpty()) {
                    delay(EVERY_MS)
                    continue
                }
                // The place in a video changes all the time while it plays
                delay(AT_MOST_EVERY_MS)
                withTimeoutOrNull(EVERY_MS) {
                    wake.receive()
                    delay(AFTER_CHANGE_MS)
                }
            }
        }
    }

    fun onPause() {
        loop?.cancel()
        loop = null
        // Android gives a closed app a moment, if that is too short the next start syncs it
        if (changed && _computers.value.isNotEmpty()) scope.launch { syncAll(closing = true) }
    }

    fun syncNow() = scope.launch {
        _computers.value.forEach { storage.reset(it.id) }
        syncAll()
    }

    private fun isHomeNetwork(context: Context): Boolean {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val network = manager.getNetworkCapabilities(manager.activeNetwork ?: return false) ?: return false
        return network.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || network.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    private suspend fun syncAll(closing: Boolean = false) = mutex.withLock {
        val context = CloudStreamApp.context ?: return@withLock
        _syncing.value = true
        try {
            _computers.value.forEach { computer ->
                // There is no time to look for a computer that was not there before, when there is another way
                val home = when {
                    !isHomeNetwork(context) || (closing && computer.id in away && computer.storage.isNotEmpty()) -> SyncFailure.Unreachable
                    else -> sync(context, computer)
                }
                if (home == null) away -= computer.id else away += computer.id
                var answered = home == null
                val failure = if (home == null) null else syncStorage(computer.id, home, closing) { answered = true }
                // Pages are only loaded when something answered, so nothing is looked up without a use
                if (answered && !closing && loadPages(computer.account, if (home == null) PAGES_PER_SYNC else pagesAway(context))) {
                    val current = _computers.value.firstOrNull { it.id == computer.id } ?: return@forEach
                    if (home == null) sync(context, current) else {
                        // What was found out by that is for the others as well
                        storage.changed(computer.id)
                        syncStorage(computer.id, home, closing = true)
                    }
                }
                _failures.update { if (failure == null) it - computer.id else it + (computer.id to failure) }
            }
        } finally {
            _syncing.value = false
        }
    }

    /** They are loaded over someone's data plan */
    private fun pagesAway(context: Context): Int =
        if ((context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager)?.isActiveNetworkMetered != false) PAGES_PER_SYNC / 5 else PAGES_PER_SYNC

    /** Syncs through the storage that the computer uses as well. Gives back what to say about it, [home] if there is none. */
    private suspend fun syncStorage(id: String, home: SyncFailure, closing: Boolean, worked: () -> Unit = {}): SyncFailure? = withContext(Dispatchers.IO) {
        val computer = _computers.value.firstOrNull { it.id == id } ?: return@withContext home
        if (home == SyncFailure.OldDesktop || home == SyncFailure.OldPhone) return@withContext home
        val grant = computer.grant() ?: return@withContext home
        // Not the time for it, which is no failure
        if (!storage.isDue(id, closing)) return@withContext null
        val key = computer.pairingKey() ?: return@withContext SyncFailure.NotPaired
        try {
            changed = false
            val result = storage.sync(key, deviceName, grant, computer.since, library(computer.account), { suggested(computer.account, it) }) {
                val different = library(computer.account).apply()
                save(computer.account)
                if (different) show(computer.account)
            }
            if (result.failure == null) worked() else changed = true
            val now = System.currentTimeMillis()
            change { list ->
                list.map {
                    if (it.id != id) it else it.with(result.person).copy(
                        storage = if (result.grant == grant) it.storage else result.grant.sealed(),
                        lastSync = if (result.failure == null) now else it.lastSync,
                    )
                }
            }
            _storageFailures.update { if (result.isWorthSaying && result.failure != null) it + (id to result.failure) else it - id }
            if (result.grant == null) home else null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logError(e)
            changed = true
            null
        }
    }

    private fun PairedDesktop.grant(): StorageGrant? = storage.takeIf { it.isNotEmpty() }?.let(KeyBox::open)?.let { StorageGrant.read(it.toString(Charsets.UTF_8)) }
    private fun StorageGrant?.sealed(): String = if (this == null) "" else KeyBox.seal(text().toByteArray())

    /** With the storage the computer told about. It decides, so without one an earlier one is gone. */
    private fun PairedDesktop.with(info: DesktopInfo): PairedDesktop {
        val given = info.storage
        val next = if (info.noStorage) "" else if (given == null || given == grant()) storage else given.sealed()
        if (next != this.storage) {
            DesktopSync.storage.reset(id)
            _storageFailures.update { it - id }
        }
        return copy(name = info.name, profile = info.profile, storage = next, offers = info.others, forgotten = false, remote = info.remote).with(info.person)
    }

    /** With what is new about its profile, null if nothing is. The account gets the name and picture if it has them from there. */
    private fun PairedDesktop.with(news: SyncProfile?): PairedDesktop {
        if (news == null) return this
        val context = CloudStreamApp.context ?: return copy(person = news)
        val follows = follows ?: DataStoreHelper.getAccounts(context).firstOrNull { it.keyIndex == account }?.let { AccountProfiles.isNamedLike(context, it, news) }?.takeIf { it }
        // One account can have several computers, which may each call it something else
        val first = _computers.value.firstOrNull { it.account == account && it.follows == true }?.id
        if (follows == true && (first == null || first == id)) runCatching { AccountProfiles.follow(account, news) }.onFailure { logError(it) }
        return copy(person = news, follows = follows)
    }

    /** What is really on offer: not a profile that an account here has already */
    fun offersOf(computer: PairedDesktop): List<OfferedProfile> = computer.offers.filter { offer -> _computers.value.none { it.id == offer.id || offer.profile.isSame(it.person) } }

    /** Gives an account the name and picture of its profile from now on, or leaves it its own */
    fun setFollows(id: String, follows: Boolean) {
        change { list -> list.map { if (it.id == id) it.copy(follows = follows) else it } }
        if (follows) _computers.value.firstOrNull { it.id == id }?.let { computer -> computer.person?.let { AccountProfiles.follow(computer.account, it) } }
    }

    /** Somebody changed the account here, which then keeps what they chose */
    fun accountEdited(account: Int) {
        if (isAvailable && _computers.value.any { it.account == account && it.follows != false }) change { list -> list.map { if (it.account == account) it.copy(follows = false) else it } }
    }

    /** Has a computer that one of [accounts] syncs with look at a PIN, if [openers] are known there. Null if none can be reached. */
    internal suspend fun askAboutPin(pin: String, openers: List<SyncPin>, accounts: List<Int>): PinAnswer? = withContext(Dispatchers.IO) {
        val context = CloudStreamApp.context ?: return@withContext null
        if (!isHomeNetwork(context)) return@withContext null
        // Each computer once, or one mistake would count as two there
        val computers = _computers.value.filter { computer ->
            val person = computer.person
            computer.account in accounts && person != null && openers.any { it == person.pin || (person.maxAge != null && it in person.guardians) }
        }.distinctBy { it.person?.computer }
        val answers = computers.mapNotNull { computer ->
            val key = computer.pairingKey() ?: return@mapNotNull null
            fun ask(address: SyncAddress) = try {
                address.connect { PhoneSession(it.getInputStream(), it.getOutputStream()).checkPin(key, deviceName, pin) }
            } catch (e: Exception) {
                logError(e)
                null
            }
            ask(computer.address) ?: withTimeoutOrNull(6_000) {
                DesktopFinder.find(context).mapNotNull { desktop -> desktop.address.takeIf { it != computer.address }?.let(::ask) }.firstOrNull()
            }
        }
        answers.firstOrNull { it.profiles.isNotEmpty() } ?: answers.maxByOrNull { it.waitMs }
    }

    /**
     * Does something with the computer [id] where it was the last time, or where it is now. [use] fails with a
     * [SyncException] if it is not there, only then it is looked for.
     */
    internal suspend fun <T> reach(id: String, use: suspend (SyncAddress, PairingKey) -> T): T = withContext(Dispatchers.IO) {
        val computer = _computers.value.firstOrNull { it.id == id } ?: throw SyncException(SyncFailure.NotPaired)
        val key = computer.pairingKey() ?: throw SyncException(SyncFailure.NotPaired)
        val context = CloudStreamApp.context?.takeIf(::isHomeNetwork) ?: throw SyncException(SyncFailure.Unreachable)
        val first = try {
            return@withContext use(computer.address, key)
        } catch (e: SyncException) {
            if (e.failure == SyncFailure.OldDesktop || e.failure == SyncFailure.OldPhone) throw e
            e
        }
        val tried = hashSetOf(computer.address)
        repeat(MAX_TRIED) {
            val address = withTimeoutOrNull(6_000) { DesktopFinder.find(context).firstOrNull { it.address !in tried } }?.address ?: throw first
            tried += address
            try {
                val result = use(address, key)
                change { list -> list.map { if (it.id == id) it.copy(host = address.host, port = address.port) else it } }
                return@withContext result
            } catch (_: SyncException) {
                // Another computer, only the right one has the key
            }
        }
        throw first
    }

    /** Null if it worked */
    private suspend fun sync(context: Context, computer: PairedDesktop): SyncFailure? {
        val key = computer.pairingKey() ?: return SyncFailure.NotPaired
        val first = trySync(computer, key, computer.address)
        if (first == null || first == SyncFailure.OldDesktop || first == SyncFailure.OldPhone) return first
        // It can have another address by now
        val found = withTimeoutOrNull(6_000) {
            DesktopFinder.find(context).mapNotNull { desktop ->
                desktop.address.takeIf { it != computer.address && trySync(computer, key, it) == null }
            }.firstOrNull()
        }
        return if (found != null) null else first
    }

    private suspend fun trySync(computer: PairedDesktop, key: PairingKey, address: SyncAddress): SyncFailure? = withContext(Dispatchers.IO) {
        try {
            changed = false
            val library = library(computer.account)
            val info = address.connect { socket ->
                library.collect()
                PhoneSession(socket.getInputStream(), socket.getOutputStream())
                    .sync(key, deviceName, accountName(computer.account), computer.since.takeIf { computer.synced }, library, suggestions(computer.account)?.mark.orEmpty())
            }
            finished(computer.with(info).copy(host = address.host, port = address.port))
            info.rows?.let { suggested(computer.account, it) }
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: SyncException) {
            changed = true
            // Anybody on the network could say that, but whoever can do so also gets around a limit in easier ways
            if (e.failure == SyncFailure.NotPaired && computer.person != null && !computer.forgotten) change { list -> list.map { if (it.id == computer.id) it.copy(forgotten = true) else it } }
            e.failure
        } catch (e: Exception) {
            logError(e)
            changed = true
            SyncFailure.Broken
        }
    }

    private fun finished(computer: PairedDesktop) {
        // It can have been removed meanwhile, also because the account was deleted
        if (_computers.value.none { it.id == computer.id }) return
        val different = library(computer.account).apply()
        change { list ->
            list.map {
                // Not synced yet if a backup was put back meanwhile
                if (it.id == computer.id) computer.copy(since = it.since, follows = it.follows ?: computer.follows, synced = it.since == computer.since, lastSync = System.currentTimeMillis()) else it
            }
        }
        save(computer.account)
        if (different) show(computer.account)
    }

    /** Loads the pages of titles whose episode cannot be placed without them, a few at a time. True if it found any. */
    private suspend fun loadPages(account: Int, most: Int): Boolean {
        val now = System.currentTimeMillis()
        val library = library(account)
        val titles = library.waiting().filter { (pageTries[it.url] ?: 0) < now - PAGE_AGAIN_MS }.take(most)
        var found = false
        var different = false
        for (title in titles) {
            val page = loadPage(title) ?: continue
            found = true
            different = library.titleLoaded(page) || different
        }
        if (found) save(account)
        if (different) show(account)
        return found
    }

    private suspend fun loadPage(title: SyncTitle): PhoneTitle? {
        val api = getApiFromNameNull(title.api) ?: return null
        pageTries[title.url] = System.currentTimeMillis()
        return try {
            val response = (APIRepository(api).load(title.url) as? Resource.Success)?.value ?: return null
            phoneTitle(response, title.url, response.getId())
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            logError(t)
            null
        }
    }

    // Pairing

    private fun PairedDesktop.pairingKey(): PairingKey? =
        KeyBox.open(key)?.takeIf { it.size == 64 }?.let { PairingKey(id, it.copyOf(32), it.copyOfRange(32, 64)) }

    private fun accountName(account: Int): String =
        CloudStreamApp.context?.let { context -> DataStoreHelper.getAccounts(context).firstOrNull { it.keyIndex == account }?.name }.orEmpty()

    /** Pairs [account] with the computer at [address] and syncs for the first time. Null if it worked. */
    suspend fun pair(address: SyncAddress, code: String, account: Int): SyncFailure? = withContext(Dispatchers.IO) {
        mutex.withLock {
            val now = System.currentTimeMillis()
            var paired: PairedDesktop? = null
            try {
                address.connect { socket ->
                    val session = PhoneSession(socket.getInputStream(), socket.getOutputStream())
                    val key = session.pair(code)
                    // What was removed until now is not removed there
                    if (_computers.value.none { it.account == account }) forgetLibrary(account)
                    val library = library(account)
                    library.collect()
                    session.sync(key, deviceName, accountName(account), null, library) { info ->
                        // The desktop app knows this device from here on, so it is kept even if the rest fails
                        val computer = PairedDesktop(key.id, info.name, info.profile, account, address.host, address.port, KeyBox.seal(key.secret + key.storageKey), now).with(info)
                        change { it + computer }
                        paired = computer
                    }
                }
                paired?.let(::finished)
                wake.trySend(Unit)
                null
            } catch (e: SyncException) {
                if (paired != null) null else e.failure
            } catch (e: Exception) {
                logError(e)
                SyncFailure.Broken
            }
        }
    }

    /**
     * Takes a profile that [computer] has on offer: from now on [account] syncs with it, which keeps all it has. Null
     * makes a new account for it. Null if it worked, otherwise nothing changed.
     */
    suspend fun take(computer: PairedDesktop, offer: OfferedProfile, account: Int?): SyncFailure? = withContext(Dispatchers.IO) {
        val context = CloudStreamApp.context ?: return@withContext SyncFailure.Broken
        val key = computer.pairingKey()?.further(offer.id) ?: return@withContext SyncFailure.NotPaired
        mutex.withLock {
            // Two profiles of one computer in one account would be mixed for good
            if (_computers.value.any { it.id == offer.id || (account != null && it.account == account && it.person?.computer == offer.profile.computer) }) return@withLock SyncFailure.Broken
            val new = if (account == null) AccountProfiles.accountFor(context, offer.profile) else null
            val index = account ?: new!!.keyIndex
            if (_computers.value.none { it.account == index }) forgetLibrary(index)
            new?.let(AccountProfiles::save)
            val taken = PairedDesktop(
                key.id, computer.name, offer.profile.name, index, computer.host, computer.port, KeyBox.seal(key.secret + key.storageKey), System.currentTimeMillis(),
                person = offer.profile, follows = if (new != null) true else null,
            )
            change { it + taken }
            val failure = sync(context, taken)
            if (failure != null) {
                change { list -> list.filterNot { it.id == taken.id } }
                if (_computers.value.none { it.account == index }) forgetLibrary(index)
                if (new != null) {
                    DataStoreHelper.accounts = DataStoreHelper.accounts.filterNot { it.keyIndex == index }.toTypedArray()
                    MainActivity.reloadAccountEvent(true)
                }
            }
            wake.trySend(Unit)
            failure
        }
    }

    /** Also tells the computer, if it can be reached */
    fun remove(computer: PairedDesktop) {
        change { list -> list.filterNot { it.id == computer.id } }
        _failures.update { it - computer.id }
        _storageFailures.update { it - computer.id }
        away -= computer.id
        storage.forget(computer.id)
        if (_computers.value.none { it.account == computer.account }) forgetLibrary(computer.account)
        scope.launch {
            val key = computer.pairingKey() ?: return@launch
            runCatching { computer.address.connect { PhoneSession(it.getInputStream(), it.getOutputStream()).forget(key, deviceName) } }
            computer.grant()?.let { PhoneStorage.leave(key, it) }
        }
    }

    /** The number of a deleted account can be given to a new one, which must not get its library */
    fun accountDeleted(account: Int) {
        if (!isAvailable) return
        _computers.value.filter { it.account == account }.forEach(::remove)
        forgetLibrary(account)
    }

    /** A backup was put back. What it does not have was not removed by the user, so the next sync only adds again. */
    fun restored() {
        if (!isAvailable || _computers.value.isEmpty()) return
        val now = System.currentTimeMillis()
        _computers.value.map { it.account }.distinct().forEach(::forgetLibrary)
        change { list -> list.map { it.copy(since = now, synced = false) } }
        _computers.value.forEach { storage.forgetMarks(it.id) }
        libraryChanged()
    }
}
