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
import com.lagradost.cloudstream4.desktop.data.AppDirs
import com.lagradost.cloudstream4.desktop.data.SavedSource
import com.lagradost.cloudstream4.desktop.player.StreamProxy
import com.lagradost.cloudstream4.desktop.player.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

data class PlayerState(
    val links: List<ExtractorLink> = emptyList(),
    val subtitles: List<SubtitleFile> = emptyList(),
    val isLoadingLinks: Boolean = true,
    val selectedLink: ExtractorLink? = null,
    val error: String? = null,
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
 * names are looked up through DNS over HTTPS, which VLC cannot do
 */
fun ExtractorLink.playbackUrl(): String =
    if (headers.isEmpty() && referer.isBlank() && !AppDns.isOn) url else StreamProxy.proxy(url, headers, referer)

/** Separate audio files some extensions provide next to the video */
fun ExtractorLink.audioUrls(): List<String> = audioTracks.map { audio ->
    val headers = audio.headers.orEmpty()
    if (headers.isEmpty() && !AppDns.isOn) audio.url else StreamProxy.proxy(audio.url, headers, "")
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
) {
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

    /** Loads the links unless that already started, the next episode's links are loaded ahead of time */
    fun loadLinksOnce() {
        if (started) return
        started = true
        loadLinks()
    }

    fun loadLinks() {
        scope.launch {
            if (loadDownloaded()) return@launch
            val own = AppData.positions.value[data]?.source
            remembered = own ?: AppData.showSource(mediaUrl)
            waitingForRemembered = own == null && remembered != null
            // The episode's own link starts right away, the links are still loaded in case it no longer works
            val link = own?.let { runCatching { it.toLink() }.getOrNull() }
            loadOnlineLinks(PlayerState(selectedLink = link))
        }
    }

    /** Same source and quality, else the same source in another quality, else the best link */
    private fun preferredLink(links: List<ExtractorLink>): ExtractorLink? = remembered?.let { saved ->
        links.firstOrNull(saved::matches) ?: links.firstOrNull { it.source == saved.source && it.name == saved.name }
    } ?: links.firstOrNull()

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
        val job = scope.launch(Dispatchers.IO) {
            try {
                api.loadLinks(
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
                                    val found = waitingForRemembered && remembered?.matches(link) == true
                                    if (found) waitingForRemembered = false
                                    s.copy(
                                        links = sortUrls((s.links + link).toSet()),
                                        selectedLink = if (found) link else s.selectedLink,
                                    )
                                }
                            }
                        }
                    },
                )
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                logError(t)
            }
        }
        loading = job
        scope.launch {
            // An extension stuck in a blocking call never notices it was cancelled, so it is not waited for
            withTimeoutOrNull(api.loadLinksTimeoutMs ?: 120_000L) { job.join() }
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
                selectedLink = s.selectedLink ?: preferredLink(s.links),
                error = if (s.links.isEmpty()) tr("No playable links found") else null,
            )
        }
    }

    fun selectLink(link: ExtractorLink) {
        waitingForRemembered = false
        _state.update { it.copy(selectedLink = link, error = null) }
    }

    /** Called when the current link fails, moves on to the next one */
    fun nextLink(): Boolean {
        val s = _state.value
        if (s.selectedLink != null && s.selectedLink !in s.links) {
            // The remembered link failed, probably expired: use the same source from the new links
            val next = remembered?.let { saved -> s.links.firstOrNull(saved::matches) }
                ?: if (s.isLoadingLinks) null else s.links.firstOrNull()
            waitingForRemembered = next == null && s.isLoadingLinks
            _state.update {
                it.copy(
                    selectedLink = next,
                    error = if (next == null && !it.isLoadingLinks) tr("None of the links could be played") else null,
                )
            }
            return next != null || s.isLoadingLinks
        }
        val index = s.links.indexOf(s.selectedLink)
        val next = s.links.getOrNull(index + 1)
        _state.update {
            if (next != null) it.copy(selectedLink = next)
            else it.copy(error = if (it.isLoadingLinks) null else tr("None of the links could be played"))
        }
        return next != null
    }

    /** A subtitle found elsewhere (OpenSubtitles) is listed in the menu with the extension's */
    fun addSubtitle(subtitle: SubtitleFile) = _state.update { s ->
        if (s.subtitles.any { it.url == subtitle.url }) s else s.copy(subtitles = s.subtitles + subtitle)
    }

    /** VLC handles local files far better than remote ones, so subtitles are downloaded first. */
    suspend fun downloadSubtitle(subtitle: SubtitleFile): File? = withContext(Dispatchers.IO) {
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
                AppLog.log("Subtitles: download failed with HTTP ${response.code}")
                return@withContext null
            }
            val text = repairMojibake(decodeSubtitle(response.okhttpResponse.body.bytes())).removePrefix("\uFEFF")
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
        /** UTF-8 when the bytes are valid UTF-8, servers often say Latin-1 for it, else the Windows encoding old subtitles use */
        fun decodeSubtitle(bytes: ByteArray): String = try {
            Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
        } catch (_: java.nio.charset.CharacterCodingException) {
            String(bytes, charset("windows-1252"))
        }

        private val mojibake = Regex("[ÂÃâ][\u0080-\u00BF\u0152\u0153\u0160\u0161\u0178\u017D\u017E\u0192\u02C6\u02DC\u2013-\u203A\u20AC\u2122]")
        private val cp1252 = charset("windows-1252")

        /**
         * Text that was UTF-8 read as Windows-1252 and saved again, "â™ª" for "♪" and "Ã©" for "é", is turned back.
         * Line by line, files often mix both.
         */
        fun repairMojibake(text: String): String {
            if (!mojibake.containsMatchIn(text)) return text
            return text.lines().joinToString("\n") { line ->
                if (!mojibake.containsMatchIn(line)) return@joinToString line
                val bytes = java.io.ByteArrayOutputStream()
                for (char in line) {
                    val encoded = char.toString().toByteArray(cp1252)
                    // A character Windows-1252 cannot hold means the line was not mojibake
                    if (encoded.size != 1 || (encoded[0] == '?'.code.toByte() && char != '?')) {
                        if (char.code in 0x80..0xFF) bytes.write(char.code) else return@joinToString line
                    } else bytes.write(encoded[0].toInt())
                }
                try {
                    Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes.toByteArray())).toString()
                } catch (_: java.nio.charset.CharacterCodingException) {
                    line
                }
            }
        }

        val subtitleTimestamp = Regex("""(?m)^\s*(?:\d{1,3}:)?\d{2}:\d{2}[.,]\d{3}\s+-->\s+(?:\d{1,3}:)?\d{2}:\d{2}[.,]\d{3}""")
    }
}
