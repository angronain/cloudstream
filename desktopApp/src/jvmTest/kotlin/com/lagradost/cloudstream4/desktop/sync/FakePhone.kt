package com.lagradost.cloudstream4.desktop.sync

import com.lagradost.cloudstream4.sync.DesktopInfo
import com.lagradost.cloudstream4.sync.OfferedProfile
import com.lagradost.cloudstream4.sync.PairingKey
import com.lagradost.cloudstream4.sync.PhoneBookmark
import com.lagradost.cloudstream4.sync.PhoneEpisode
import com.lagradost.cloudstream4.sync.PhoneLibrary
import com.lagradost.cloudstream4.sync.PhonePosition
import com.lagradost.cloudstream4.sync.PhoneRemoval
import com.lagradost.cloudstream4.sync.PhoneResume
import com.lagradost.cloudstream4.sync.PhoneSession
import com.lagradost.cloudstream4.sync.PhoneStore
import com.lagradost.cloudstream4.sync.PhoneThumb
import com.lagradost.cloudstream4.sync.PhoneTitle
import com.lagradost.cloudstream4.sync.PhoneStorage
import com.lagradost.cloudstream4.sync.StorageException
import com.lagradost.cloudstream4.sync.StorageFailure
import com.lagradost.cloudstream4.sync.StorageGrant
import com.lagradost.cloudstream4.sync.StorageMemory
import com.lagradost.cloudstream4.sync.SuggestedRows
import com.lagradost.cloudstream4.sync.SyncAddress
import com.lagradost.cloudstream4.sync.SyncList
import com.lagradost.cloudstream4.sync.SyncProfile
import com.lagradost.cloudstream4.sync.SyncThumb
import com.lagradost.cloudstream4.sync.SyncTitle
import com.lagradost.cloudstream4.sync.further
import java.net.Socket

/** The library of an Android account, with the numbers the app would give */
class FakePhoneStore : PhoneStore {
    val bookmarks = LinkedHashMap<Int, PhoneBookmark>()
    val resumes = LinkedHashMap<Int, PhoneResume>()
    val positions = LinkedHashMap<Int, PhonePosition>()
    val bookmarkRemovals = HashMap<Int, PhoneRemoval>()
    val resumeRemovals = HashMap<Int, PhoneRemoval>()
    val thumbs = LinkedHashMap<Int, PhoneThumb>()
    val thumbRemovals = HashMap<Int, PhoneRemoval>()

    /** Titles whose extension is not on the phone */
    var installed = setOf("Test")
    var writes = 0

    override fun bookmarks() = bookmarks.values.toList()
    override fun bookmark(id: Int) = bookmarks[id]
    override fun bookmarkRemoval(id: Int) = bookmarkRemovals[id]
    override fun thumbs() = thumbs.values.toList()
    override fun thumb(id: Int) = thumbs[id]
    override fun thumbRemoval(id: Int) = thumbRemovals[id]
    override fun resumes() = resumes.values.toList()
    override fun resume(id: Int) = resumes[id]
    override fun resumeRemoval(id: Int) = resumeRemovals[id]
    override fun position(id: Int) = positions[id]

    override fun setBookmark(id: Int, title: SyncTitle, list: SyncList, time: Long) {
        writes++
        bookmarks[id] = PhoneBookmark(id, title, list, time)
    }

    override fun removeBookmark(id: Int, time: Long) {
        writes++
        bookmarks.remove(id)
        bookmarkRemovals[id] = PhoneRemoval(time)
    }

    override fun setThumb(id: Int, title: SyncTitle, thumb: SyncThumb, time: Long) {
        writes++
        thumbs[id] = PhoneThumb(id, title, thumb, time)
    }

    override fun removeThumb(id: Int, time: Long) {
        writes++
        thumbs.remove(id)
        thumbRemovals[id] = PhoneRemoval(time)
    }

    override fun setResume(id: Int, title: SyncTitle, episodeId: Int, season: Int?, episode: Int?, time: Long) {
        writes++
        resumes[id] = PhoneResume(id, title, episodeId, season, episode, time)
    }

    override fun removeResume(id: Int, time: Long) {
        writes++
        resumes.remove(id)
        resumeRemovals[id] = PhoneRemoval(time)
    }

    override fun setPosition(id: Int, position: PhonePosition) {
        writes++
        positions[id] = position
    }

    override fun titleId(title: SyncTitle) = if (title.api in installed) idOf(title.url) else null

    override fun moveTitle(from: Int, to: Int) {
        bookmarks.remove(from)?.let { bookmarks[to] = it.copy(id = to) }
        thumbs.remove(from)?.let { thumbs[to] = it.copy(id = to) }
        resumes.remove(from)?.let { resumes[to] = it.copy(id = to) }
    }

    companion object {
        fun idOf(url: String) = url.replace("https://test", "").replace("/", "").hashCode()

        fun movie(url: String, data: String, id: Int = idOf(url)) = PhoneTitle(id, listOf(url), true, listOf(PhoneEpisode(id, data, null, null)))

        fun show(url: String, vararg episodes: Pair<Int, Int>, id: Int = idOf(url)) = PhoneTitle(id, listOf(url), false,
            episodes.map { (season, episode) -> PhoneEpisode(id + season * 100_000 + episode + 1, dataOf(url, season, episode), season, episode) })

        fun dataOf(url: String, season: Int, episode: Int) = "$url/s$season/e$episode"
    }
}

/** The Android app's half, everything but Android itself */
class FakePhone(private val clock: Long = 0) {
    val store = FakePhoneStore()
    val name = "Phone"
    var account = "Me"
    var key: PairingKey? = null
    var since: Long? = null
    private var pairedAt = 0L
    private var state = PhoneLibrary.State()
    var library = PhoneLibrary(store, state, 0, ::now)

    /** The pages opened since the app started, it keeps the last ones for a library that is paired later */
    private val pages = ArrayList<PhoneTitle>()

    fun open(page: PhoneTitle): Boolean {
        pages += page
        return library.titleLoaded(page)
    }

    fun now() = System.currentTimeMillis() + clock

    fun pair(address: SyncAddress, code: String): DesktopInfo = address.connect { socket ->
        val session = PhoneSession(socket.getInputStream(), socket.getOutputStream(), ::now)
        val paired = session.pair(code)
        pairedAt = now()
        library = PhoneLibrary(store, state, pairedAt, ::now)
        pages.forEach(library::titleLoaded)
        library.collect()
        val info = session.sync(paired, name, account, null, library) { key = paired }
        socket.awaitEnd()
        finish()
        take(info)
        info
    }

    fun sync(address: SyncAddress): DesktopInfo = address.connect { socket ->
        library.collect()
        val info = PhoneSession(socket.getInputStream(), socket.getOutputStream(), ::now).sync(key!!, name, account, since, library, rows?.mark.orEmpty())
        socket.awaitEnd()
        finish()
        take(info)
        info
    }

    /** For away from home, and what the phone knows of the files there */
    var grant: StorageGrant? = null
    var memory = StorageMemory()

    /** What the computer said about the profile, at home or through the storage */
    var person: SyncProfile? = null
    var others: List<OfferedProfile> = emptyList()

    /** What the computers suggest */
    var rows: SuggestedRows? = null

    /** Another account on the same device takes a profile that is on offer */
    fun takeOver(offer: OfferedProfile, address: SyncAddress) = FakePhone(clock).also {
        it.account = offer.profile.name
        it.key = key!!.further(offer.id)
        it.pairedAt = it.now()
        it.library = PhoneLibrary(it.store, it.state, it.pairedAt, it::now)
        it.sync(address)
    }

    fun checkPin(address: SyncAddress, pin: String) = address.connect { socket ->
        PhoneSession(socket.getInputStream(), socket.getOutputStream(), ::now).checkPin(key!!, name, pin)
    }

    private fun take(info: DesktopInfo) {
        info.person?.let { person = it }
        others = info.others
        info.rows?.let { if (it.replaces(rows)) rows = it }
        if (info.noStorage) grant = null else info.storage?.let { grant = it }
    }

    /** As DesktopSync does when the computer is not on the network */
    fun syncAway() {
        library.collect()
        val storage = PhoneStorage(key!!, name, grant!!, memory, pairedAt, library, ::now, allowHttp = true)
        try {
            storage.sync()
            grant = storage.grant
        } catch (e: StorageException) {
            grant = storage.grant.takeIf { e.failure != StorageFailure.Removed }
            throw e
        } finally {
            storage.person?.let { person = it }
            storage.rows?.let { if (it.replaces(rows)) rows = it }
            library.apply()
            memory = storage.memory
        }
    }

    fun forget(address: SyncAddress) = address.connect { socket ->
        PhoneSession(socket.getInputStream(), socket.getOutputStream(), ::now).forget(key!!, name)
        socket.awaitEnd()
    }

    /** The desktop app notes that they synced after its last message, and only then hangs up. The tests look at what it noted. */
    private fun Socket.awaitEnd() {
        runCatching { getInputStream().read() }
    }

    private fun finish() {
        library.apply()
        since = pairedAt
    }

    /** As when Android closes the app, only what is saved is left */
    fun restart() {
        pages.clear()
        state = PhoneLibrary.State.read(library.state().text())
        library = PhoneLibrary(store, state, pairedAt, ::now)
    }

    fun play(page: PhoneTitle, index: Int, positionMs: Long, durationMs: Long = 1_200_000, time: Long = now()) {
        open(page)
        val episode = page.episodes[index]
        store.positions[episode.id] = PhonePosition(positionMs, durationMs, false, time)
        val title = SyncTitle(page.urls.first(), "Test", "Title", if (page.movie) "Movie" else "TvSeries")
        // As setViewPosAndResume does
        val next = if (positionMs * 100 / durationMs >= 90) page.episodes.getOrNull(index + 1) else episode
        if (next == null) {
            store.resumes.remove(page.id)
            store.resumeRemovals[page.id] = PhoneRemoval(time, episode.id)
        } else store.resumes[page.id] = PhoneResume(page.id, title, next.id, next.season, next.episode, time)
    }

    fun bookmark(url: String, list: SyncList, time: Long = now(), api: String = "Test") {
        val id = FakePhoneStore.idOf(url)
        store.bookmarks[id] = PhoneBookmark(id, SyncTitle(url, api, "Title", "TvSeries"), list, time)
    }

    fun removeBookmark(url: String, time: Long = now()) {
        val id = FakePhoneStore.idOf(url)
        store.bookmarks.remove(id)
        store.bookmarkRemovals[id] = PhoneRemoval(time)
    }

    fun removeResume(url: String, time: Long = now()) {
        val id = FakePhoneStore.idOf(url)
        store.resumes.remove(id)
        store.resumeRemovals[id] = PhoneRemoval(time)
    }

    /** Null takes it back */
    fun rate(url: String, thumb: SyncThumb?, time: Long = now()) {
        val id = FakePhoneStore.idOf(url)
        if (thumb != null) store.thumbs[id] = PhoneThumb(id, SyncTitle(url, "Test", "Title", "TvSeries"), thumb, time) else {
            store.thumbs.remove(id)
            store.thumbRemovals[id] = PhoneRemoval(time)
        }
    }

    fun thumb(url: String) = store.thumbs[FakePhoneStore.idOf(url)]?.thumb
    fun list(url: String) = store.bookmarks[FakePhoneStore.idOf(url)]?.list
    fun resume(url: String) = store.resumes[FakePhoneStore.idOf(url)]
}
