package com.lagradost.cloudstream4.desktop.ui

import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream4.desktop.downloads.DownloadManager
import com.lagradost.cloudstream4.desktop.downloads.DownloadStatus
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.sortUrls
import com.lagradost.cloudstream3.utils.DrmExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.AppDns
import com.lagradost.cloudstream4.desktop.data.AppLog
import com.lagradost.cloudstream4.desktop.data.HostRefusals
import com.lagradost.cloudstream4.desktop.data.subtitleText
import com.lagradost.cloudstream4.desktop.data.AppDirs
import com.lagradost.cloudstream4.desktop.data.SavedSource
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.player.ExpectedLength
import com.lagradost.cloudstream4.desktop.player.LinkChecker
import com.lagradost.cloudstream4.desktop.player.LinkHealth
import com.lagradost.cloudstream4.desktop.player.LinkPicker
import com.lagradost.cloudstream4.desktop.player.LinkProbes
import com.lagradost.cloudstream4.desktop.net.StreamClients
import com.lagradost.cloudstream4.desktop.net.Use
import com.lagradost.cloudstream4.desktop.player.StreamProxy
import com.lagradost.cloudstream4.desktop.player.Track
import com.lagradost.cloudstream4.desktop.web.SiteChecks
import com.lagradost.cloudstream4.desktop.web.UserActions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

data class PlayerState(
    val links: List<ExtractorLink> = emptyList(),
    val subtitles: List<SubtitleFile> = emptyList(),
    val isLoadingLinks: Boolean = true,
    val selectedLink: ExtractorLink? = null,
    val error: String? = null,
    /** What checking the links found, by url */
    val health: Map<String, LinkHealth> = emptyMap(),
    /** Urls played whatever their length: picked by hand, or the best there is */
    val trusted: Set<String> = emptySet(),
)

/** How long [playable] should be, from the extension and the last time it was watched */
fun expectedLength(media: MediaEntry, playable: Playable) = ExpectedLength(
    type = media.type,
    isEpisode = playable.episode != null,
    runtimeMs = playable.runtimeMs,
    storedMs = AppData.positions.value[playable.data]?.durationMs,
)

/** Links that a desktop player can open */
private fun ExtractorLink.isPlayable(): Boolean =
    this !is DrmExtractorLink && type in setOf(ExtractorLinkType.VIDEO, ExtractorLinkType.M3U8, ExtractorLinkType.DASH)

fun ExtractorLink.label(): String {
    val quality = when {
        quality <= 0 -> null
        quality >= 2160 -> "4K"
        else -> "${quality}p"
    }
    return listOfNotNull(name, quality, type.name.takeIf { type != ExtractorLinkType.VIDEO }).distinct().joinToString(" · ")
}

/**
 * The url the player should open, going through the header proxy when the extension needs headers, or when
 * names are looked up through DNS over HTTPS, which VLC cannot do. With [ahead] it is loaded ahead there too.
 */
fun ExtractorLink.playbackUrl(ahead: Boolean = false): String =
    StreamProxy.urlFor(url, headers, referer, canProxy = type != ExtractorLinkType.DASH, ahead = ahead, isNeeded = AppDns.isOn)

/** Separate audio files some extensions provide next to the video */
fun ExtractorLink.audioUrls(): List<String> = audioTracks.map { audio ->
    val headers = audio.headers.orEmpty()
    StreamProxy.urlFor(audio.url, headers, "", canProxy = true, ahead = true, isNeeded = AppDns.isOn)
}

/** The language part of a VLC audio track description, like "eng" in "English 5.1 - [eng]" */
private fun audioLanguage(description: String): String? {
    val bracket = description.substringAfterLast('[', "").substringBefore(']').trim()
    val language = bracket.ifBlank { description.substringBefore(" - ").trim() }.lowercase()
    // "Track 2" says nothing about the language
    return language.takeUnless { it.isBlank() || it.startsWith("track") }
}

/** The track matching the user's [preferred] description, else one in the same language */
fun pickAudioTrack(tracks: List<Track>, preferred: String): Track? {
    val real = tracks.filter { it.id >= 0 }
    return real.firstOrNull { it.name == preferred }
        ?: audioLanguage(preferred)?.let { language -> real.firstOrNull { audioLanguage(it.name) == language } }
}

class PlayerViewModel(
    private val scope: CoroutineScope,
    private val apiName: String,
    val data: String,
    /** The show or movie, its last used source is preferred for episodes without one of their own */
    private val mediaUrl: String,
    private val expected: ExpectedLength = ExpectedLength(),
) {
    private val library = AppData.library
    private val _state = MutableStateFlow(PlayerState())
    val state: StateFlow<PlayerState> = _state.asStateFlow()

    /** Plays the downloaded copy if there is one, so offline viewing needs no extension or network */
    private suspend fun loadDownloaded(): Boolean {
        val item = DownloadManager.forEpisode(data)?.takeIf { it.status == DownloadStatus.Completed && it.file.exists() }
            ?: return false
        val link = newExtractorLink("Downloaded", "Downloaded", item.file.toPath().toUri().toString(), ExtractorLinkType.VIDEO)
        val subtitles = item.subtitlePaths.map { File(it) }.filter { it.exists() }.map { file ->
            // Files are named video.lang.ext
            newSubtitleFile(file.name.removeSuffix(".${file.extension}").substringAfterLast('.'), file.toPath().toUri().toString())
        }
        _state.value = PlayerState(links = listOf(link), subtitles = subtitles, isLoadingLinks = false, selectedLink = link)
        return true
    }

    /**
     * Source used last time for this episode, or else for the show's previous episode.
     * Preferred among the new links, so the same source keeps playing from one episode to the next.
     */
    private var remembered: SavedSource? = null

    /**
     * Play the remembered source as soon as the extension finds it, without waiting for every link.
     * Set when the episode's own remembered link failed, or when only the show's source is known.
     */
    private var waitingForRemembered = false

    private var started = false

    @Volatile
    private var isByPerson = true

    /** Loads the links unless that already started, the next episode's links are loaded ahead of time */
    /** [byPerson] if someone waits for them, not when the next episode is prepared */
    fun loadLinksOnce(byPerson: Boolean = true) {
        if (started) return
        started = true
        isByPerson = byPerson
        loadLinks()
    }

    fun loadLinks() {
        scope.launch {
            if (loadDownloaded()) return@launch
            val own = library.positions.value[data]?.source
            remembered = own ?: library.showSource(mediaUrl)
            waitingForRemembered = own == null && remembered != null
            synchronized(lock) {
                failed = emptySet()
                placeholders = emptyMap()
                isSettled = false
                probes?.cancel()
                probes = LinkProbes(scope, check = LinkChecker(StreamClients.usual(Use.Playback))::check, onResult = ::checked)
            }
            // The episode's own link starts right away, the links are still loaded in case it no longer works
            val link = own?.takeIf { withinLimit(it.quality) }?.let { runCatching { it.toLink() }.getOrNull() }
            loadOnlineLinks(PlayerState(selectedLink = link))
        }
    }

    // Links are checked while others are found and played, all of it on different threads
    private val lock = Any()
    private var failed = emptySet<String>()
    private var placeholders = emptyMap<String, Long>()
    private var probes: LinkProbes? = null

    /** The video plays, checking more links would only use them up */
    private var isSettled = false

    /** Until then the links before one known to work get a moment to answer */
    private var patientUntil = 0L

    /** Until then a better link may still be found, some extensions go on looking for a minute */
    private var waitForBetterUntil = 0L

    private fun picker(s: PlayerState = _state.value) =
        LinkPicker(s.links, expected, remembered, AppData.settings.value.maxQuality, s.health, failed, placeholders)

    private fun withinLimit(quality: Int) = LinkPicker(emptyList(), maxQuality = AppData.settings.value.maxQuality).withinLimit(quality)

    /** The link to play when only one can be tried, as in an external player */
    fun bestLink(): ExtractorLink? = synchronized(lock) { picker().ranked.firstOrNull() ?: picker().bestPlaceholder }

    private fun checked(link: ExtractorLink, health: LinkHealth) {
        _state.update { it.copy(health = it.health + (link.url to health)) }
        advance()
    }

    private fun bePatient() {
        patientUntil = System.currentTimeMillis() + PATIENCE_MS
        scope.launch {
            delay(PATIENCE_MS + 50)
            advance()
        }
    }

    /** Plays a link if none does and enough is known to pick one, and goes on checking the others */
    private fun advance() = synchronized(lock) {
        val s = _state.value
        if (s.selectedLink == null && s.error == null) {
            val picker = picker(s)
            val patient = System.currentTimeMillis() < patientUntil
            val waited = System.currentTimeMillis() > waitForBetterUntil
            val next = picker.choose(s.isLoadingLinks, patient, waited)
            if (next != null) play(next)
            else if (!s.isLoadingLinks && picker.ranked.isEmpty()) playPlaceholder(picker)
        }
        if (!isSettled) probes?.start(picker().toCheck(_state.value.selectedLink?.url))
    }

    private fun play(link: ExtractorLink) {
        probes?.playing(link.url)
        waitingForRemembered = false
        AppLog.log("Links: playing ${link.source} ${link.quality}p, ${_state.value.health[link.url]?.status?.name?.lowercase() ?: "not checked"}")
        _state.update { it.copy(selectedLink = link, error = null) }
    }

    /** Nothing is left but videos that look too short, one of them plays rather than nothing */
    private fun playPlaceholder(picker: LinkPicker) {
        val link = picker.bestPlaceholder
        if (link == null) {
            _state.update { it.copy(error = tr("None of the links could be played")) }
            return
        }
        AppLog.log("Links: every video is too short, playing the best one")
        _state.update { it.copy(trusted = it.trusted + link.url) }
        play(link)
    }

    /** If the video of [link] cannot be the movie or episode, going by its length */
    fun isTooShort(link: ExtractorLink, lengthMs: Long): Boolean =
        !link.url.startsWith("file:") && _state.value.health[link.url]?.live != true && expected.isTooShort(lengthMs)

    /** The real video plays, the other links are left alone unless it fails */
    fun settled() = synchronized(lock) { isSettled = true }

    /** Seconds the current link may take to start before the next one is tried */
    fun startPatienceSeconds(): Int = synchronized(lock) { picker().startPatienceSeconds(_state.value.selectedLink) }

    /** The extension looking for links, until it is done, gives up or the user skips the rest */
    private var loading: Job? = null

    private fun loadOnlineLinks(initial: PlayerState = PlayerState()) {
        val api = APIHolder.getApiFromNameNull(apiName)
        if (api == null) {
            _state.value = PlayerState(isLoadingLinks = false, error = tr("The extension {0} is not loaded", apiName))
            return
        }
        _state.value = initial
        loading?.cancel()
        waitForBetterUntil = System.currentTimeMillis() + WAIT_FOR_BETTER_MS
        scope.launch {
            delay(WAIT_FOR_BETTER_MS + 50)
            advance()
        }
        val job = scope.launch(Dispatchers.IO) {
            try {
                UserActions.during(api, byPerson = isByPerson) { api.loadLinks(
                    data,
                    false,
                    subtitleCallback = { subtitle ->
                        _state.update { s ->
                            if (s.subtitles.any { it.url == subtitle.url }) s else s.copy(subtitles = s.subtitles + subtitle)
                        }
                    },
                    callback = { link ->
                        if (link.isPlayable()) {
                            _state.update { s ->
                                if (s.links.any { it.url == link.url }) s
                                else {
                                    val found = waitingForRemembered && remembered?.matches(link) == true && withinLimit(link.quality) &&
                                        link.url !in failed && link.url !in placeholders
                                    if (found) waitingForRemembered = false
                                    s.copy(
                                        links = sortUrls((s.links + link).toSet()),
                                        selectedLink = if (found) link else s.selectedLink,
                                    )
                                }
                            }
                            advance()
                        }
                    },
                ) }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                logError(t)
            }
        }
        loading = job
        scope.launch {
            // An extension stuck in a blocking call never notices it was cancelled, so it is not waited for
            try {
                UserActions.withPatience(api.loadLinksTimeoutMs ?: 120_000L, SiteChecks::openMs) { job.join() }
            } catch (_: TimeoutCancellationException) {
            }
            if (loading === job) skipLoading()
        }
    }

    /** Stops waiting for more links and plays the best one found so far, like Skip loading on Android */
    fun skipLoading() {
        loading?.cancel()
        loading = null
        waitingForRemembered = false
        _state.update { s ->
            if (!s.isLoadingLinks) s
            else s.also { AppLog.log("Player: ${it.links.size} playable links found") }.copy(
                isLoadingLinks = false,
                error = if (s.links.isEmpty()) tr("No playable links found") else null,
            )
        }
        bePatient()
        advance()
    }

    fun selectLink(link: ExtractorLink) {
        waitingForRemembered = false
        synchronized(lock) {
            isSettled = false
            probes?.playing(link.url)
            // Picked by hand, so it plays even if it is short
            _state.update { it.copy(selectedLink = link, error = null, trusted = it.trusted + link.url) }
        }
    }

    /**
     * Called when the current link fails, or plays a video of [placeholderMs] that is too short to be the real one.
     * Moves on to the next link, false if there is none. No link is selected while the next one is being checked or looked for.
     */
    fun nextLink(placeholderMs: Long? = null): Boolean = synchronized(lock) {
        val current = _state.value.selectedLink ?: return false
        isSettled = false
        if (placeholderMs != null) placeholders = placeholders + (current.url to placeholderMs)
        // One that played something short at first and then failed is not worth going back to either
        else failed = failed + current.url
        AppLog.log(
            "Links: ${current.source} ${current.quality}p " +
                if (placeholderMs != null) "plays a video of ${placeholderMs / 1000}s, too short to be the real one" else "failed"
        )
        val picker = picker()
        if (picker.ranked.isEmpty() && !_state.value.isLoadingLinks) {
            playPlaceholder(picker)
            return _state.value.selectedLink !== current
        }
        waitingForRemembered = _state.value.isLoadingLinks && remembered != null
        _state.update { it.copy(selectedLink = null, error = null) }
        bePatient()
        advance()
        true
    }

    /** A subtitle found elsewhere (OpenSubtitles) is listed in the menu with the extension's */
    fun addSubtitle(subtitle: SubtitleFile) = _state.update { s ->
        if (s.subtitles.any { it.url == subtitle.url }) s else s.copy(subtitles = s.subtitles + subtitle)
    }

    /** VLC handles local files far better than remote ones, so subtitles are downloaded first. [refusals] counts hosts saying no */
    suspend fun downloadSubtitle(subtitle: SubtitleFile, refusals: HostRefusals? = null): File? = withContext(Dispatchers.IO) {
        try {
            if (subtitle.url.startsWith("file:")) {
                return@withContext File(java.net.URI(subtitle.url)).takeIf { it.isFile && it.length() > 0 }
            }
            var response = app.get(subtitle.url, headers = subtitle.headers.orEmpty())
            // Some sites only give subtitles to the page that plays the video, like the link's own requests
            val link = _state.value.selectedLink
            if (!response.isSuccessful && link != null && (link.headers.isNotEmpty() || link.referer.isNotBlank())) {
                val headers = link.headers + subtitle.headers.orEmpty() +
                    listOfNotNull(link.referer.takeIf { it.isNotBlank() }?.let { "Referer" to it }).toMap()
                response = app.get(subtitle.url, headers = headers)
            }
            if (!response.isSuccessful) {
                refusals?.record(subtitle.url, response.code)
                AppLog.log("Subtitles: download failed with HTTP ${response.code}")
                return@withContext null
            }
            val text = subtitleText(response.okhttpResponse.body.bytes()).removePrefix("\uFEFF")
            // Providers sometimes return a successful HTTP status with an error page instead of cues.
            // Detect the format from the contents, since the URL may not have a meaningful extension.
            val extension = when {
                text.trimStart().startsWith("WEBVTT") &&
                    subtitleTimestamp.containsMatchIn(text) -> "vtt"
                text.contains("[Script Info]", ignoreCase = true) &&
                    text.lineSequence().any { it.startsWith("Dialogue:", ignoreCase = true) } -> "ass"
                !text.trimStart().startsWith("<") && subtitleTimestamp.containsMatchIn(text) -> "srt"
                else -> {
                    AppLog.log("Subtitles: the file has no cues, ${text.length} characters")
                    return@withContext null
                }
            }
            val dir = File(AppDirs.cacheDir, "subtitles").also { it.mkdirs() }
            File(dir, "${subtitle.url.hashCode()}.$extension").apply { writeText(text) }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            logError(t)
            null
        }
    }

    private companion object {
        /** How long links the user would prefer may delay one that is known to work */
        const val PATIENCE_MS = 2_500L

        /** How long the search for links may delay the best one known to work so far */
        const val WAIT_FOR_BETTER_MS = 10_000L

        val subtitleTimestamp = Regex("""(?m)^\s*(?:\d{1,3}:)?\d{2}:\d{2}[.,]\d{3}\s+-->\s+(?:\d{1,3}:)?\d{2}:\d{2}[.,]\d{3}""")
    }
}
