package com.lagradost.cloudstream4.desktop.downloads

import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.sortUrls
import com.lagradost.cloudstream3.utils.DrmExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.M3u8Helper2
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.JsonFileStore
import com.lagradost.cloudstream4.desktop.data.AppDirs
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.data.Profile
import com.lagradost.cloudstream4.desktop.data.SavedSource
import com.lagradost.cloudstream4.desktop.data.subtitleText
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.net.ConnectionBudget
import com.lagradost.cloudstream4.desktop.net.StreamClients
import com.lagradost.cloudstream4.desktop.net.Use
import com.lagradost.cloudstream4.desktop.net.VpnGuard
import com.lagradost.cloudstream4.desktop.net.VpnOffException
import com.lagradost.cloudstream4.desktop.net.connections
import com.lagradost.cloudstream4.desktop.net.finish
import com.lagradost.cloudstream4.desktop.player.ExpectedLength
import com.lagradost.cloudstream4.desktop.player.LinkPicker
import com.lagradost.cloudstream4.desktop.player.StreamProxy
import com.lagradost.cloudstream4.desktop.subtitles.languageHint
import com.lagradost.cloudstream4.desktop.ui.Playable
import com.lagradost.cloudstream4.desktop.ui.formatBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext

enum class DownloadStatus { Queued, Downloading, Paused, Completed, Failed }

data class DownloadItem(
    /** The episode/movie data string, unique per downloadable item */
    val id: String,
    val media: MediaEntry,
    val title: String,
    val season: Int? = null,
    val episode: Int? = null,
    val filePath: String,
    val status: DownloadStatus = DownloadStatus.Queued,
    val downloadedBytes: Long = 0,
    val totalBytes: Long = 0,
    /** Number of HLS segments written, used to resume */
    val segmentsDone: Int = 0,
    val segmentsTotal: Int = 0,
    val subtitlePaths: List<String> = emptyList(),
    val error: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    /** Downloaded by [AutoDownloads] and not asked for by hand, only these are deleted once watched */
    val automatic: Boolean = false,
    /** An automatic download the app closed on, it goes on by itself while one the user paused does not */
    val interrupted: Boolean = false,
    /** How often it failed since the user last started it, and when that was */
    val failures: Int = 0,
    val failedAt: Long = 0,
    /** How long the extension says the video is, tells it from a placeholder */
    val runtimeMs: Long? = null,
    /** The link the file comes from, without its url. Only that one can go on with a file that is not finished. */
    val source: SavedSource? = null,
    /** The profile it was downloaded for. The files themselves are shared */
    val profile: String = Profile.MAIN,
) {
    val progress: Float
        get() = when {
            status == DownloadStatus.Completed -> 1f
            segmentsTotal > 0 -> segmentsDone.toFloat() / segmentsTotal
            totalBytes > 0 -> downloadedBytes.toFloat() / totalBytes
            else -> 0f
        }

    val file: File get() = File(filePath)
}

/**
 * Downloads movies and episodes for offline viewing. Plain video links are downloaded directly
 * (resumable with Range requests) and HLS streams are fetched segment by segment into a .ts file.
 */
object DownloadManager {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val store = JsonFileStore(File(AppDirs.dataDir, "downloads.json"))
    private val jobs = ConcurrentHashMap<String, Job>()
    private val parallel = Semaphore(2)
    private val videoExtensions = setOf("ts", "mp4", "mkv", "webm", "avi", "mov")

    private val _downloads = MutableStateFlow(DownloadRules.afterRestart(store.get("items", emptyList<DownloadItem>())))
    val downloads: StateFlow<List<DownloadItem>> = _downloads.asStateFlow()

    /** Automatic downloads the user deleted, they are not downloaded again */
    private var declined: Set<String> = store.get("declined", emptySet<String>())

    private val _notice = MutableStateFlow<String?>(null)
    /** Why downloads stopped or were not queued, until the next one starts */
    val notice: StateFlow<String?> = _notice.asStateFlow()

    private val _waitsForVpn = MutableStateFlow(false)
    /** Downloads are held back until a VPN is on, as the user set it */
    val waitsForVpn: StateFlow<Boolean> = _waitsForVpn.asStateFlow()

    val defaultDirectory: File
        get() = File(System.getProperty("user.home"), "Downloads/CloudStream")

    val directory: File
        get() = AppData.settings.value.downloadDirectory.takeIf { it.isNotBlank() }?.let(::File) ?: defaultDirectory

    fun forEpisode(data: String): DownloadItem? = _downloads.value.firstOrNull { it.id == data }

    /** The disk space left for downloads, 0 when it is not known. Replaced in tests. */
    internal var freeBytes: () -> Long = {
        // What the player loaded ahead is deleted as soon as the disk is needed
        generateSequence(directory.absoluteFile) { it.parentFile }.firstOrNull { it.exists() }?.let { it.usableSpace + StreamProxy.temporaryBytes(it) } ?: 0L
    }

    /** Before a dropped connection is tried again, shorter in tests */
    internal var reconnectDelayMs = 2_000L

    private fun persist() = synchronized(store) { store.set("items", _downloads.value) }

    private fun update(id: String, persist: Boolean = false, transform: (DownloadItem) -> DownloadItem) {
        _downloads.update { list -> list.map { if (it.id == id) transform(it) else it } }
        if (persist) persist()
    }

    private fun sanitize(name: String) = name.replace(Regex("[\\\\/:*?\"<>|\\n\\r\\t]"), "").trim().take(120).ifBlank { "download" }

    private fun decline(change: (Set<String>) -> Set<String>) {
        val next = change(declined).toList().takeLast(1000).toSet()
        if (next == declined) return
        declined = next
        store.set("declined", next)
    }

    private fun newItem(media: MediaEntry, playable: Playable, automatic: Boolean, createdAt: Long, profile: String = AppData.library.id): DownloadItem {
        val folder = File(directory, sanitize(media.name))
        // The extension is picked once the link type is known
        val path = File(folder, sanitize(playable.title.removePrefix(media.name).removePrefix(" · ").ifBlank { media.name })).path
        // The dub and the sub of an episode have the same title
        val taken = _downloads.value.mapTo(HashSet()) { it.basePath.lowercase() }
        val free = generateSequence(1) { it + 1 }.map { if (it == 1) path else "$path ($it)" }.first { it.lowercase() !in taken }
        return DownloadItem(
            id = playable.data,
            media = media,
            title = playable.title,
            season = playable.season,
            episode = playable.episode,
            filePath = free,
            createdAt = createdAt,
            automatic = automatic,
            runtimeMs = playable.runtimeMs,
            profile = profile,
        )
    }

    /** [DownloadItem.filePath] without the extension of the video, which an item only gets once it started */
    private val DownloadItem.basePath: String
        get() = if (file.extension in videoExtensions) filePath.substringBeforeLast(".${file.extension}") else filePath

    /** Queues a download, links are loaded from the extension unless [link] is given */
    @Synchronized
    fun enqueue(media: MediaEntry, playable: Playable, link: ExtractorLink? = null) {
        decline { it - playable.data }
        val existing = forEpisode(playable.data)
        if (existing != null) {
            update(existing.id) { it.copy(automatic = false) }
            if (existing.status != DownloadStatus.Completed) resume(existing.id, link)
            return
        }
        val item = newItem(media, playable, automatic = false, System.currentTimeMillis())
        _downloads.update { listOf(item) + it }
        persist()
        start(item.id, link)
    }

    /**
     * Queues the ones of [episodes] that are not there yet, as many as the disk has room for, and returns how many
     * that was. Their links are loaded when it is their turn, never all at once.
     */
    @Synchronized
    fun enqueueAll(media: MediaEntry, episodes: List<Playable>): Int {
        val ids = episodes.mapTo(HashSet()) { it.data }
        // Asked for by hand now, whatever they were downloaded for first
        _downloads.update { list -> list.map { if (it.automatic && it.id in ids) it.copy(automatic = false) else it } }
        decline { it - ids }
        return queue(media, DownloadRules.missing(episodes, _downloads.value), automatic = false)
    }

    /** Queues the ones of [episodes] that should be downloaded without asking, returns how many that was */
    @Synchronized
    fun enqueueAutomatic(media: MediaEntry, episodes: List<Playable>, profile: String = AppData.library.id): Int =
        queue(media, DownloadRules.automatic(episodes, _downloads.value, declined, System.currentTimeMillis()), automatic = true, profile)

    private fun queue(media: MediaEntry, episodes: List<Playable>, automatic: Boolean, profile: String = AppData.library.id): Int {
        val items = _downloads.value
        val free = freeBytes()
        val fitting = episodes.take(DownloadRules.fitting(episodes.size, DownloadRules.expectedBytes(items, media.url), free, items))
        val now = System.currentTimeMillis()
        // Created one after the other, so they are resumed in the same order
        val added = fitting.filter { forEpisode(it.data) == null }.mapIndexed { i, playable -> newItem(media, playable, automatic, now + i, profile) }
        _downloads.update { added.reversed() + it }
        persist()
        fitting.forEach { playable -> if (added.any { it.id == playable.data }) start(playable.data, null) else restart(playable.data, null) }
        if (fitting.size < episodes.size) {
            _notice.value = tr("Not enough disk space: {0} of {1} episodes were added, {2} are left", fitting.size, episodes.size, formatBytes(free))
        } else if (fitting.isNotEmpty()) _notice.value = null
        return fitting.size
    }

    @Synchronized
    fun resume(id: String, link: ExtractorLink? = null) {
        if (jobs[id]?.isActive == true) return
        _notice.value = null
        update(id) { it.copy(failures = 0) }
        restart(id, link)
    }

    private fun restart(id: String, link: ExtractorLink?) {
        if (jobs[id]?.isActive == true) return
        update(id, persist = true) { it.copy(status = DownloadStatus.Queued, error = null, interrupted = false) }
        start(id, link)
    }

    @Synchronized
    fun pause(id: String) {
        jobs[id]?.cancel()
        update(id, persist = true) {
            if (it.status == DownloadStatus.Queued || it.status == DownloadStatus.Downloading) it.copy(status = DownloadStatus.Paused, interrupted = false) else it
        }
    }

    @Synchronized
    fun pauseAll() = _downloads.value.filter { it.status == DownloadStatus.Queued || it.status == DownloadStatus.Downloading }
        // The running ones last, or the next in line would start
        .sortedBy { it.status == DownloadStatus.Downloading }.forEach { pause(it.id) }

    /** Goes on with everything that is paused or failed, in the order it was added */
    @Synchronized
    fun resumeAll() = _downloads.value.filter { it.status == DownloadStatus.Paused || it.status == DownloadStatus.Failed }
        .sortedBy { it.createdAt }.forEach { resume(it.id) }

    /** Takes back what has not started. What has is only paused, so nothing already downloaded is lost. */
    @Synchronized
    fun cancelQueued() = _downloads.value.filter { it.status == DownloadStatus.Queued }
        .forEach { if (it.downloadedBytes > 0) pause(it.id) else delete(it.id) }

    /**
     * Goes on with the automatic downloads the app closed on, and tries the failed ones of shows that are
     * still [followed] again when that is due. Called once extensions are loaded.
     */
    @Synchronized
    fun resumeAutomatic(followed: Set<String>) {
        val now = System.currentTimeMillis()
        _downloads.value.filter {
            (it.interrupted && it.status == DownloadStatus.Paused) || (it.media.url in followed && DownloadRules.retryIsDue(it, now))
        }.sortedBy { it.createdAt }.forEach { restart(it.id, null) }
    }

    @Synchronized
    fun delete(id: String) {
        val item = forEpisode(id) ?: return
        if (item.automatic) decline { it + id }
        remove(item)
    }

    /** Deletes a watched download, false if its file is still in use */
    @Synchronized
    internal fun deleteWatched(id: String): Boolean {
        val item = forEpisode(id) ?: return true
        if (item.file.exists() && !item.file.delete()) return false
        remove(item)
        return true
    }

    private fun remove(item: DownloadItem) {
        val job = jobs[item.id]
        job?.cancel()
        _downloads.update { list -> list.filterNot { it.id == item.id } }
        persist()
        deleteFiles(item)
        // It may still have been writing
        if (job != null) scope.launch {
            job.join()
            if (_downloads.value.any { it.basePath == item.basePath }) return@launch
            deleteFiles(item)
            videoExtensions.map { File("${item.basePath}.$it") }.forEach {
                PartsFile.partOf(it).delete()
                PartsFile.delete(it)
            }
        }
    }

    private fun deleteFiles(item: DownloadItem) {
        item.file.delete()
        PartsFile.partOf(item.file).delete()
        PartsFile.delete(item.file)
        item.subtitlePaths.forEach { File(it).delete() }
        item.file.parentFile?.takeIf { it.listFiles()?.isEmpty() == true }?.delete()
    }

    private fun start(id: String, link: ExtractorLink?) {
        val previous = jobs[id]
        // Runs right here until it waits for its turn, so downloads get theirs in the order they were started
        jobs[id] = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                // Paused just before, it may still be writing to the same file
                previous?.join()
                parallel.withPermit {
                    // The rest runs in the background
                    yield()
                    run(id, link)
                }
            } catch (t: Throwable) {
                // Being paused shows up as all kinds of errors
                coroutineContext.ensureActive()
                logError(t)
                if (t is NoSpaceException) outOfSpace(id, t)
                else update(id, persist = true) {
                    it.copy(
                        status = DownloadStatus.Failed, error = t.message ?: t.javaClass.simpleName,
                        failures = it.failures + 1, failedAt = System.currentTimeMillis(),
                    )
                }
            } finally {
                jobs.remove(id, coroutineContext.job)
            }
        }
    }

    private class NoSpaceException(free: Long) : Exception(tr("Not enough disk space, {0} are left", formatBytes(free)))

    /** Throws when [coming] more bytes would fill the disk */
    private fun needSpace(coming: Long = 0) {
        val free = freeBytes()
        if (free > 0 && free - coming < DownloadRules.KEPT_FREE_BYTES) throw NoSpaceException(free)
    }

    /** The disk is full for the ones waiting too. They are paused instead of failing one by one. */
    @Synchronized
    private fun outOfSpace(id: String, reason: NoSpaceException) {
        _notice.value = reason.message
        _downloads.value.filter { it.id == id || it.status == DownloadStatus.Queued }.forEach { item ->
            if (item.id != id) jobs[item.id]?.cancel()
            update(item.id) { it.copy(status = DownloadStatus.Paused, error = reason.message, interrupted = it.automatic) }
        }
        persist()
    }

    private suspend fun loadLinks(item: DownloadItem): Pair<List<ExtractorLink>, List<SubtitleFile>> {
        val api = APIHolder.getApiFromNameNull(item.media.apiName)
            ?: throw IllegalStateException(tr("The extension {0} is not loaded", item.media.apiName))
        val links = mutableSetOf<ExtractorLink>()
        val subtitles = mutableListOf<SubtitleFile>()
        val job = scope.launch {
            try {
                api.loadLinks(item.id, false, { synchronized(subtitles) { subtitles += it } }) { link ->
                    if (link !is DrmExtractorLink && (link.type == ExtractorLinkType.VIDEO || link.type == ExtractorLinkType.M3U8)) {
                        synchronized(links) { links += link }
                    }
                }
            } catch (t: Throwable) {
                if (t !is CancellationException) logError(t)
            }
        }
        // An extension stuck in a blocking call never notices it was cancelled, so it is not waited for
        try {
            withTimeoutOrNull(api.loadLinksTimeoutMs ?: 120_000L) { job.join() }
        } finally {
            job.cancel()
        }
        return synchronized(links) { sortUrls(links.toSet()) } to synchronized(subtitles) { subtitles.toList() }
    }

    private fun expectedLength(item: DownloadItem) = ExpectedLength(
        type = item.media.type,
        isEpisode = item.episode != null,
        runtimeMs = item.runtimeMs,
        storedMs = AppData.store.data(item.profile)?.positions?.value?.get(item.id)?.durationMs,
    )

    /**
     * The order links are tried in, as in the player: within the quality limit first, then the source this file, the
     * show's last download or the last episode watched came from, which is known to work.
     */
    private fun inOrder(item: DownloadItem, links: List<ExtractorLink>): List<ExtractorLink> {
        val known = item.source
            ?: _downloads.value.filter { it.status == DownloadStatus.Completed && it.media.url == item.media.url && it.source != null }
                .maxByOrNull { it.createdAt }?.source
            ?: AppData.store.data(item.profile)?.showSource(item.media.url)
        return LinkPicker(links, remembered = known, maxQuality = AppData.settings.value.maxQuality).candidates
    }

    private suspend fun run(id: String, preferred: ExtractorLink?) {
        coroutineContext.ensureActive()
        // Before asking the extension for links nothing can be done with
        needSpace()
        // Not if it was paused this very moment
        update(id) { if (it.status == DownloadStatus.Queued) it.copy(status = DownloadStatus.Downloading) else it }
        val item = forEpisode(id) ?: return
        // Links may have run out by the time the VPN is on
        awaitVpn()
        val (found, subtitles) = if (preferred != null) listOf(preferred) to emptyList() else loadLinks(item)
        if (found.isEmpty()) throw IllegalStateException(tr("No downloadable links found"))
        val expected = expectedLength(item)

        var lastError: Throwable? = null
        for (link in inOrder(item, found)) {
            coroutineContext.ensureActive()
            try {
                val target = if (link.type == ExtractorLinkType.M3U8) downloadHls(id, link, item.basePath, expected)
                else downloadFile(id, link, item.basePath, expected)
                val subtitleFiles = downloadSubtitles(target, subtitles)
                update(id, persist = true) {
                    it.copy(status = DownloadStatus.Completed, subtitlePaths = subtitleFiles.map { f -> f.path }, error = null, failures = 0)
                }
                return
            } catch (t: Throwable) {
                coroutineContext.ensureActive()
                if (t is NoSpaceException) throw t
                logError(t)
                // Of all the reasons, that the video is gone says the most
                if (lastError !is NotTheVideoException) lastError = t
            }
        }
        throw lastError ?: IllegalStateException("Download failed")
    }

    /** Waits until downloads may run if they are only to with a VPN on */
    private suspend fun awaitVpn() {
        if (!VpnGuard.blocks(Use.Download)) return
        _waitsForVpn.value = true
        try {
            VpnGuard.awaitAllowed(Use.Download)
        } finally {
            _waitsForVpn.value = false
        }
    }

    private fun headersFor(link: ExtractorLink): Map<String, String> = buildMap {
        put("User-Agent", USER_AGENT)
        if (link.referer.isNotBlank()) put("Referer", link.referer)
        putAll(link.headers)
    }

    /** If the unfinished file of [this] is [link]'s, one from before sources were remembered may be */
    private fun DownloadItem.goesOnWith(link: ExtractorLink, target: File) =
        filePath == target.path && (source == null || source.matches(link))

    /**
     * [link] answers, so its file is started. Only now is what another link left deleted: when nothing answers, as
     * without a connection, it is still there to go on with later.
     */
    private suspend fun begin(id: String, link: ExtractorLink, target: File, bytes: Long = 0, segments: Int = 0) {
        coroutineContext.ensureActive()
        val old = forEpisode(id)?.filePath
        if (old != null && old != target.path) {
            File("$old.part").delete()
            PartsFile.delete(File(old))
        }
        update(id, persist = true) {
            it.copy(
                filePath = target.path, downloadedBytes = 0, totalBytes = bytes, segmentsDone = 0, segmentsTotal = segments,
                source = SavedSource(link.source, link.name, url = "", quality = link.quality, type = link.type),
            )
        }
    }

    /** [part] is complete: checks that it is the video and gives it its name */
    private fun finish(id: String, part: File, target: File, expected: ExpectedLength, durationMs: Long? = null) {
        try {
            VideoCheck.check(part, expected, durationMs)
        } catch (e: NotTheVideoException) {
            part.delete()
            update(id, persist = true) { it.copy(downloadedBytes = 0, totalBytes = 0, segmentsDone = 0, segmentsTotal = 0, source = null) }
            throw e
        }
        if (!part.renameTo(target)) {
            part.copyTo(target, overwrite = true)
            part.delete()
        }
    }

    private suspend fun downloadFile(id: String, link: ExtractorLink, base: String, expected: ExpectedLength): File {
        val extension = link.url.substringBefore('?').substringAfterLast('.', "mp4").lowercase().takeIf { it in videoExtensions && it != "ts" } ?: "mp4"
        val target = File("$base.$extension")
        val part = File(target.path + ".part")
        target.parentFile.mkdirs()
        var failed = 0
        var drops = 0
        while (true) {
            val before = PartsFile.bytesOf(target)
            try {
                awaitVpn()
                if (fetch(id, link, target, part)) break
            } catch (e: IOException) {
                coroutineContext.ensureActive()
                if (e is VpnOffException && VpnGuard.blocks(Use.Download)) continue
                val have = PartsFile.bytesOf(target)
                // A connection that drops is picked up where it was, as long as the download gets anywhere
                failed = if (have > before) 1 else failed + 1
                val item = forEpisode(id)
                val goesOn = item != null && item.totalBytes > 0 && have > 0 && item.goesOnWith(link, target)
                if (!goesOn || failed > RECONNECTS || ++drops > MOST_DROPS) throw e
                delay(reconnectDelayMs * failed)
            }
        }
        finish(id, part, target, expected)
        return target
    }

    /** Downloads the rest of [part]. False when it turned out to be another file's and was deleted, to start over. */
    private suspend fun fetch(id: String, link: ExtractorLink, target: File, part: File): Boolean =
        connections.transfer(link.url, Use.Download).use { transfer ->
            // The host only takes one connection at the moment and what is watched has it
            while (transfer.allowed == 0) delay(1_000)
            fetch(id, link, target, part, transfer)
        }

    private suspend fun fetch(id: String, link: ExtractorLink, target: File, part: File, transfer: ConnectionBudget.Transfer): Boolean {
        val item = forEpisode(id) ?: throw CancellationException("deleted")
        val known = item.totalBytes
        var parts = if (item.goesOnWith(link, target) && known > 0) PartsFile.open(target, known) else null
        try {
            val offset = when {
                parts != null -> parts.gaps.firstOrNull()?.first ?: return true
                else -> part.length().takeIf { item.goesOnWith(link, target) && known > 0 && it in 1..known } ?: 0L
            }
            // The app closed right before the file got its name
            if (offset > 0 && offset == known) return true
            val goesOn = parts != null || offset > 0
            val request = Request.Builder().url(link.url).apply {
                headersFor(link).forEach { (k, v) -> header(k, v) }
                if (goesOn) header("Range", "bytes=$offset-")
            }.build()

            val call = StreamClients.usual(Use.Download).newCall(request)
            // Only what can be picked up again is hung up on for the player
            val slot = transfer.first { if ((forEpisode(id)?.totalBytes ?: 0) > 0) call.cancel() }
            val response = call.execute()
            var isFinished = false
            try {
                transfer.movedTo(response.request.url.toString())
                val resumed = goesOn && response.code == 206
                if (goesOn) {
                    // "bytes 100-199/200", the same size is what tells it is the same file
                    val range = response.header("Content-Range").orEmpty().substringAfter("bytes ")
                    val from = range.substringBefore('-').toLongOrNull() ?: offset
                    val size = range.substringAfter('/', "").toLongOrNull() ?: (offset + response.body.contentLength())
                    if (response.code == 416 || resumed && (from != offset || size != known)) {
                        part.delete()
                        parts?.close()
                        parts = null
                        PartsFile.partOf(target).delete()
                        PartsFile.delete(target)
                        return false
                    }
                }
                if (!response.isSuccessful) {
                    // The app's own other connections may have been too many
                    if (ConnectionBudget.isRefusal(response.code) && transfer.hasCompany) {
                        transfer.refused("HTTP ${response.code}", ConnectionBudget.retryAfterMs(response))
                        delay(transfer.quietMs.coerceAtMost(PartsDownload.LONGEST_WAIT_MS))
                        throw IOException("HTTP ${response.code}")
                    }
                    throw IllegalStateException("HTTP ${response.code}")
                }
                val length = response.body.contentLength().coerceAtLeast(0)
                needSpace(coming = parts?.let { known - it.bytes } ?: length)
                if (!resumed) {
                    parts?.close()
                    parts = null
                    PartsFile.delete(target)
                    begin(id, link, target, bytes = length)
                }
                val total = if (resumed) known else length
                if (parts == null && AppData.settings.value.severalConnections && total - offset >= PartsDownload.LEAST_BYTES) {
                    parts = PartsFile.create(target, total, have = if (resumed) offset else 0L)
                }
                val shared = parts
                if (shared != null) {
                    slot.close()
                    loadParts(id, shared, PartsDownload(shared, call, response, if (resumed) offset else 0L, transfer, connections, progressOf(id, shared.bytes)))
                    return true
                }
                var written = if (resumed) offset else 0L
                update(id) { it.copy(downloadedBytes = written) }

                FileOutputStream(part, resumed).use { out ->
                    val input = response.body.byteStream()
                    val buffer = ByteArray(256 * 1024)
                    val progress = progressOf(id, written)
                    while (true) {
                        coroutineContext.ensureActive()
                        if (VpnGuard.blocks(Use.Download)) throw VpnOffException()
                        val read = input.read(buffer)
                        if (read == -1) break
                        out.write(buffer, 0, read)
                        written += read
                        progress(written)
                        // Just enough that the host does not hang up, until the player has what it needs
                        if (connections.isStarving) delay(1_000)
                    }
                }
                isFinished = true
                if (written < total) throw IOException("The connection ended early")
                update(id) { it.copy(downloadedBytes = written, totalBytes = written) }
            } finally {
                call.finish(response, isFinished)
            }
            return true
        } finally {
            // Without holes in it, it becomes the usual unfinished file
            parts?.close()
        }
    }

    private suspend fun loadParts(id: String, parts: PartsFile, download: PartsDownload) {
        update(id) { it.copy(downloadedBytes = parts.bytes) }
        download.load()
        update(id) { it.copy(downloadedBytes = parts.size, totalBytes = parts.size) }
    }

    /** Shows how much is there and looks after the disk, for a download that had [start] bytes */
    private fun progressOf(id: String, start: Long): (Long) -> Unit {
        var lastUpdate = 0L
        var spaceCheckedAt = start
        return { bytes ->
            if (bytes - spaceCheckedAt > SPACE_CHECK_BYTES) {
                spaceCheckedAt = bytes
                needSpace()
            }
            val now = System.currentTimeMillis()
            if (now - lastUpdate > 300) {
                lastUpdate = now
                update(id) { it.copy(downloadedBytes = bytes) }
            }
        }
    }

    private suspend fun downloadHls(id: String, link: ExtractorLink, base: String, expected: ExpectedLength): File {
        val headers = headersFor(link)
        awaitVpn()
        val source = HlsSource.find(link.url, headers, AppData.settings.value.maxQuality)
        // Known before anything is downloaded
        VideoCheck.checkLength(source.durationMs, expected)
        val data = M3u8Helper2.hslLazy(M3u8Helper.M3u8Stream(source.url, link.quality, headers), selectBest = true, requireAudio = true)
        val target = File(base + if (source.initUrl != null) ".mp4" else ".ts")
        val part = File(target.path + ".part")
        target.parentFile.mkdirs()

        val item = forEpisode(id) ?: throw CancellationException("deleted")
        val goesOn = item.goesOnWith(link, target) && item.segmentsTotal == data.size && item.segmentsDone in 1..data.size &&
            item.downloadedBytes > 0 && part.length() >= item.downloadedBytes
        val start = if (goesOn) item.segmentsDone else 0
        var written = if (goesOn) item.downloadedBytes else 0L
        if (!goesOn) {
            // The first segment is asked for before the file of another link is given up
            needSpace()
            val first = segment(data, 0, source)
            val init = source.initUrl?.let { app.get(it, headers = headers, verify = false).body.bytes() } ?: ByteArray(0)
            begin(id, link, target, segments = data.size)
            part.writeBytes(init + first)
            written = part.length()
            update(id, persist = true) { it.copy(segmentsDone = 1, downloadedBytes = written) }
        } else {
            // Segments written after the count was last saved would be there twice
            java.io.RandomAccessFile(part, "rw").use { it.setLength(written) }
        }
        FileOutputStream(part, true).use { out ->
            segmentsAhead(data, source, headers) { ahead ->
                for (index in start.coerceAtLeast(1) until data.size) {
                    coroutineContext.ensureActive()
                    if (index % 25 == 0) needSpace()
                    awaitVpn()
                    val bytes = ahead?.take(index)?.let { if (source.initUrl != null) HlsSource.withoutIndex(it) else it } ?: segment(data, index, source)
                    out.write(bytes)
                    out.flush()
                    written += bytes.size
                    update(id, persist = index % 25 == 0) { it.copy(segmentsDone = index + 1, downloadedBytes = written) }
                }
            }
        }
        finish(id, part, target, expected, source.durationMs)
        return target
    }

    /** Runs [block] with what loads several segments at once, null where that does not work and they are loaded one by one */
    private suspend fun segmentsAhead(
        data: M3u8Helper2.LazyHlsDownloadData, source: HlsSource, headers: Map<String, String>, block: suspend (SegmentsAhead?) -> Unit,
    ) {
        if (!AppData.settings.value.severalConnections || data.isEncrypted || source.hasByteRanges || data.size < 3) return block(null)
        val urls = data.allTsLinks.map { it.url }
        connections.transfer(urls.first(), Use.Download).use { transfer ->
            coroutineScope {
                SegmentsAhead(this, urls, headers, transfer, connections).use { block(it) }
            }
        }
    }

    private suspend fun segment(data: M3u8Helper2.LazyHlsDownloadData, index: Int, source: HlsSource): ByteArray {
        repeat(SEGMENT_TRIES) { attempt ->
            coroutineContext.ensureActive()
            awaitVpn()
            val bytes = data.resolveLinkSafe(index) ?: throw IllegalStateException("Failed to download segment $index")
            // Hosts that are asked too often answer with a page, which would end up in the video
            if (!VideoCheck.isText(bytes)) return if (source.initUrl != null) HlsSource.withoutIndex(bytes) else bytes
            if (attempt < SEGMENT_TRIES - 1) delay(reconnectDelayMs)
        }
        throw NotTheVideoException(tr("A web page instead of a video"))
    }

    /** Saves subtitles next to the video with the same name, so VLC and other players pick them up */
    private suspend fun downloadSubtitles(video: File, subtitles: List<SubtitleFile>): List<File> =
        subtitles.distinctBy { it.lang }.take(10).mapNotNull { subtitle ->
            try {
                val text = subtitleText(app.get(subtitle.url, headers = subtitle.headers.orEmpty()).okhttpResponse.body.bytes(), subtitle.languageHint())
                val extension = when {
                    text.trimStart().startsWith("WEBVTT") -> "vtt"
                    text.contains("[Script Info]") -> "ass"
                    else -> "srt"
                }
                File(video.parentFile, "${video.nameWithoutExtension}.${sanitize(subtitle.lang)}.$extension").apply { writeText(text) }
            } catch (t: Throwable) {
                logError(t)
                null
            }
        }

    private const val SEGMENT_TRIES = 2
    private const val RECONNECTS = 3
    private const val MOST_DROPS = 50
    private const val SPACE_CHECK_BYTES = 64L shl 20
}
