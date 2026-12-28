package com.lagradost.cloudstream4.desktop.sync

import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.AppDirs
import com.lagradost.cloudstream4.desktop.data.AppLog
import com.lagradost.cloudstream4.desktop.data.SecretStores
import com.lagradost.cloudstream4.sync.NextcloudLogin
import com.lagradost.cloudstream4.sync.StorageException
import com.lagradost.cloudstream4.sync.StorageFailure
import com.lagradost.cloudstream4.sync.StorageSchedule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** The app's own [AwaySync] and when it runs. While it is off nothing does, and nothing of it is loaded but one small file. */
object Away {
    private const val AFTER_START_MS = 5_000L
    private const val LOOK_EVERY_MS = 20_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val schedule = StorageSchedule()
    private var loop: Job? = null

    private val deviceName: String by lazy {
        runCatching { InetAddress.getLocalHost().hostName.removeSuffix(".local") }.getOrNull()?.takeIf { it.isNotBlank() } ?: AppDirs.os.name
    }

    internal val sync: AwaySync by lazy {
        AwaySync(
            AppData.store, AwaySync.openStore(), { SecretStores.forApp("away-secrets") }, deviceName, { PhoneSync.pairings },
            { if (AppData.settings.value.phoneSync) PhoneSync.pairings.phones.value else emptyList() },
            suggested = PhoneSuggestions.instance,
        ).also { it.onRemoved = ::soon }
    }

    /** For [PhoneSync], which this needs in turn */
    internal val phones = object : PhonePairings.PhonesAway {
        override fun grant(phone: PairedPhone) = sync.grant(phone)
        override fun removed(phone: PairedPhone, storageKey: ByteArray?) = sync.removed(phone, storageKey)
    }

    internal val status get() = sync.status

    /** With the address of the user's files, which has their id in it on a Nextcloud. Waits for the network. */
    internal fun complete(storage: AwayStorage, password: String): AwayStorage {
        if (storage.kind != StorageKind.Nextcloud || "/remote.php/" in storage.address) return storage
        return storage.copy(address = NextcloudLogin.files(storage.address, storage.user, password, storage.allowHttp))
    }

    /** Runs while it is turned on, call again after that changed */
    @Synchronized
    fun start() {
        if (loop?.isActive == true) return
        loop = scope.launch {
            // Right away if it was just set up
            withTimeoutOrNull(AFTER_START_MS) { wake.receive() }
            while (sync.isOn) {
                try {
                    if (sync.hasChanges()) schedule.changed()
                    if (schedule.isDue()) run()
                } catch (t: Throwable) {
                    // Never the end of it
                    AppLog.log("Away sync: ${t.javaClass.simpleName}")
                }
                withTimeoutOrNull(LOOK_EVERY_MS) { wake.receive() }
            }
        }
    }

    private fun run() {
        schedule.started()
        try {
            sync.sync()
            schedule.worked()
        } catch (e: StorageException) {
            schedule.failed(e)
        }
    }

    private fun soon() {
        schedule.reset()
        start()
        wake.trySend(Unit)
    }

    fun syncNow() = soon()

    /** Changes the setup with [change], which waits for the network, and syncs after. Null if it worked. */
    internal suspend fun change(change: AwaySync.() -> Unit): StorageException? = look(change).also { if (it == null) soon() }

    /** The same for what changes nothing, so a password that is known to be wrong is not sent again */
    internal suspend fun look(change: AwaySync.() -> Unit): StorageException? = withContext(Dispatchers.IO) {
        try {
            sync.change()
            null
        } catch (e: StorageException) {
            e
        } catch (t: Throwable) {
            // From the secret store, whose messages never have the secret in them
            AppLog.log("Away sync: ${t.javaClass.simpleName}: ${t.message}")
            StorageException(StorageFailure.Broken, t.message ?: t.javaClass.simpleName)
        }
    }

    /** Waits until the user allowed it in the browser, that [open]s with the page for it. Null if they did not in time. */
    suspend fun signInToNextcloud(address: String, allowHttp: Boolean, open: (String) -> Unit): NextcloudLogin.Account? = withContext(Dispatchers.IO) {
        val login = NextcloudLogin.start(address, allowHttp)
        open(login.page)
        withTimeoutOrNull(NextcloudLogin.LIFETIME_MS) {
            while (true) {
                delay(1_500)
                val account = try {
                    login.poll()
                } catch (e: StorageException) {
                    if (e.failure !in listOf(StorageFailure.Unreachable, StorageFailure.Busy)) throw e
                    null
                }
                if (account != null) return@withTimeoutOrNull account
            }
            @Suppress("UNREACHABLE_CODE") null
        }
    }

    /** The app quits: what changed since the last sync still goes out, if that takes no longer than a moment */
    fun finish() {
        if (loop?.isActive != true || schedule.isPaused) return
        val worker = thread(isDaemon = true, name = "AwaySyncLast") {
            runCatching { if (sync.hasChanges()) sync.sync() }
        }
        worker.join(TimeUnit.SECONDS.toMillis(3))
    }
}
