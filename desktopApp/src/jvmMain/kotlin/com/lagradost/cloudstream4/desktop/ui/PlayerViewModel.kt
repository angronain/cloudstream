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
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.AppDns
import com.lagradost.cloudstream4.desktop.data.AppLog
import com.lagradost.cloudstream4.desktop.data.Connection
import com.lagradost.cloudstream4.desktop.data.HostRefusals
import com.lagradost.cloudstream4.desktop.data.subtitleText
import com.lagradost.cloudstream4.desktop.data.AppDirs
import com.lagradost.cloudstream4.desktop.data.SavedSource
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.failover.Elsewhere
import com.lagradost.cloudstream4.desktop.failover.LinkLoader
import com.lagradost.cloudstream4.desktop.failover.OtherExtensions
import com.lagradost.cloudstream4.desktop.failover.OtherMatch
import com.lagradost.cloudstream4.desktop.failover.OtherSource
import com.lagradost.cloudstream4.desktop.failover.WantedTitle
import com.lagradost.cloudstream4.desktop.player.Av1First
import com.lagradost.cloudstream4.desktop.player.ChipFormats
import com.lagradost.cloudstream4.desktop.player.ExpectedLength
import com.lagradost.cloudstream4.desktop.player.HeavyVideos
import com.lagradost.cloudstream4.desktop.player.LinkChecker
import com.lagradost.cloudstream4.desktop.player.LinkHealth
import com.lagradost.cloudstream4.desktop.player.LinkPicker
import com.lagradost.cloudstream4.desktop.player.LinkProbes
import com.lagradost.cloudstream4.desktop.player.LinkStatus
import com.lagradost.cloudstream4.desktop.net.StreamClients
import com.lagradost.cloudstream4.desktop.net.Use
import com.lagradost.cloudstream4.desktop.player.StreamProxy
import com.lagradost.cloudstream4.desktop.player.Track
import com.lagradost.cloudstream4.desktop.plugins.ExtensionHealth
import com.lagradost.cloudstream4.desktop.plugins.ExtensionUse
import com.lagradost.cloudstream4.desktop.plugins.UseResult
import com.lagradost.cloudstream4.desktop.subtitles.SubtitleFiles
import com.lagradost.cloudstream4.desktop.subtitles.languageHint
import com.lagradost.cloudstream4.desktop.web.SiteChecks
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs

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
    /** The extension of the links that are not from the title's own, by url */
    val origins: Map<String, String> = emptyMap(),
    /** The search in other extensions, for when no link of the title's own plays */
    val elsewhere: Elsewhere = Elsewhere(),
) {
    /** The other extension that plays, null while it is the title's own */
    val continuingWith: String? get() = selectedLink?.let { origins[it.url] }

    /** With the extension when it is not the title's own */
    fun labelOf(link: ExtractorLink): String = listOfNotNull(origins[link.url], link.label()).joinToString(" · ")
}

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
        // What extensions and downloads give when they do not know is a number as well
        quality <= 0 || quality == Qualities.Unknown.value -> null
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
    /** What to look for in other extensions when no link plays, null to stay with this one */
    private val title: WantedTitle? = null,
    private val others: OtherExtensions = OtherExtensions.shared,
    private val extensionHealth: ExtensionHealth = ExtensionHealth.shared,
    /** An extension without a single link for this long is not waited for alone */
    private val silentMs: Long = 30_000,
) {
    private val library = AppData.library
    private val _state = MutableStateFlow(PlayerState())
    val state: StateFlow<PlayerState> = _state.asStateFlow()

    /** Plays the downloaded copy if there is one, so offline viewing needs no extension or network */
    private suspend fun loadDownloaded(): Boolean {
        val item = DownloadManager.forEpisode(data)?.takeIf { it.status == DownloadStatus.Completed && it.file.exists() }
            ?: return false
        staysHere = true
        val link = newExtractorLink("Downloaded", "Downloaded", item.file.toPath().toUri().toString(), ExtractorLinkType.VIDEO)
        val subtitles = item.subtitlePaths.map { File(it) }.filter { it.exists() }.map { file ->
            // Files are named video.lang.ext
            newSubtitleFile(file.name.removeSuffix(".${file.extension}").substringAfterLast('.'), file.toPath().toUri().toString())
        } + SubtitleFiles.nextTo(item.file).filter { (_, file) -> file.path !in item.subtitlePaths }.map { (name, file) -> newSubtitleFile(name, file.toPath().toUri().toString()) }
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

    fun loadLinks() = load(staysHere = false)

    /** From the start, with [staysHere] only from the title's own extension */
    private fun load(staysHere: Boolean) {
        scope.launch {
            this@PlayerViewModel.staysHere = staysHere
            if (loadDownloaded()) return@launch
            scope.launch(Dispatchers.IO) { Av1First.lookAtPower() }
            val known = if (mayGoElsewhere()) library.otherSources.of(mediaUrl) else null
            // The link of another extension is only for the page that is remembered with it
            fun fits(source: SavedSource) = source.extension == null || source.extension == known?.extension && others.isAvailable(source.extension)
            val own = library.positions.value[data]?.source?.takeIf(::fits)
            remembered = own ?: library.showSource(mediaUrl)?.takeIf { fits(it) && (it.extension == null || known?.isNeeded() == true) }
            waitingForRemembered = own == null && remembered != null
            synchronized(lock) {
                failed = emptySet()
                placeholders = emptyMap()
                heavy = emptySet()
                isSettled = false
                probes?.cancel()
                probes = LinkProbes(scope, check = LinkChecker(StreamClients.usual(Use.Playback))::check, onResult = ::checked)
                forgetElsewhere()
            }
            // The episode's own link starts right away, the links are still loaded in case it no longer works
            val link = own?.takeIf { withinLimit(it.quality) }?.let { runCatching { it.toLink() }.getOrNull() }
            loadOnlineLinks(PlayerState(selectedLink = link, origins = listOfNotNull(own?.extension?.let { ext -> link?.let { it.url to ext } }).toMap()))
            // Both at once while the own extension fails, so the next episode does not start with a long wait
            if ((own == null || own.extension != null) && known?.isNeeded() == true) synchronized(lock) {
                if (elsewhere != null) return@launch
                ownIsLate = true
                goElsewhere(known, waits = false)
            }
        }
    }

    // Links are checked while others are found and played, all of it on different threads
    private val lock = Any()
    private var failed = emptySet<String>()
    private var placeholders = emptyMap<String, Long>()
    /** AV1 that this computer was too slow for */
    private var heavy = emptySet<String>()
    private var probes: LinkProbes? = null

    /** The video plays, checking more links would only use them up */
    private var isSettled = false

    /** Until then the links before one known to work get a moment to answer */
    private var patientUntil = 0L

    /** Until then a better link may still be found, some extensions go on looking for a minute */
    private var waitForBetterUntil = 0L

    /** Also those that nothing was tried of yet, but for the one the title was watched with */
    private fun heavy(links: List<ExtractorLink>) =
        heavy + links.filter { remembered?.matches(it) != true && HeavyVideos.shared.isTooMuch(it) }.map { it.url }

    private fun picker(s: PlayerState = _state.value) =
        LinkPicker(s.links.filter { chosen == null || s.origins[it.url] == chosen?.extension }, expected, remembered, AppData.settings.value.maxQuality, s.health, failed, placeholders, Av1First.isWanted, heavy(s.links))

    private fun withinLimit(quality: Int) = LinkPicker(emptyList(), maxQuality = AppData.settings.value.maxQuality).withinLimit(quality)

    /** The link to play when only one can be tried, as in an external player */
    fun bestLink(): ExtractorLink? = synchronized(lock) { picker().ranked.firstOrNull() ?: picker().bestPlaceholder }

    private fun checked(link: ExtractorLink, health: LinkHealth) {
        _state.update { it.copy(health = it.health + (link.url to health)) }
        if (health.durationMs != null && !health.live && isAnotherVideo(link, health.durationMs)) synchronized(lock) { failed = failed + link.url }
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
        if (isClosed) return@synchronized
        val s = _state.value
        if (s.selectedLink == null && s.error == null) {
            val picker = picker(s)
            val patient = System.currentTimeMillis() < patientUntil
            val waited = System.currentTimeMillis() > waitForBetterUntil
            // Links that did not answer are tried while others are searched for, some hosts only refuse the check
            val more = isLoadingOwn && !ownIsLate || isLoadingOther && picker.ranked.any { it.url in s.origins }
            val next = picker.choose(more, patient, waited)
            if (next != null) play(next)
            else if (!s.isLoadingLinks && picker.ranked.isEmpty()) runOut(picker)
        }
        val left = picker().ranked
        val allDead = left.isNotEmpty() && left.all { _state.value.health[it.url]?.status == LinkStatus.Dead }
        if (allDead && !isSettled && !isLoadingOwn && chosen == null && elsewhere == null && !isExhausted && mayGoElsewhere()) goElsewhere()
        if (!isSettled) probes?.start(picker().toCheck(_state.value.selectedLink?.url))
    }

    private fun play(link: ExtractorLink) {
        probes?.playing(link.url)
        waitingForRemembered = false
        AppLog.log("Links: playing ${link.source} ${link.quality}p${_state.value.origins[link.url]?.let { " of $it" }.orEmpty()}, ${_state.value.health[link.url]?.status?.name?.lowercase() ?: "not checked"}")
        _state.update { it.copy(selectedLink = link, error = null) }
    }

    /** Nothing is left but videos that look too short, one of them plays rather than nothing */
    private fun playPlaceholder(picker: LinkPicker) {
        val link = picker.bestPlaceholder
        if (link == null) {
            _state.update { it.copy(error = ownError ?: if (it.links.isEmpty()) tr("No playable links found") else tr("None of the links could be played")) }
            return
        }
        AppLog.log("Links: every video is too short, playing the best one")
        _state.update { it.copy(trusted = it.trusted + link.url) }
        play(link)
    }

    /** If the video of [link] cannot be the movie or episode, going by its length */
    fun isTooShort(link: ExtractorLink, lengthMs: Long): Boolean =
        !link.url.startsWith("file:") && _state.value.health[link.url]?.live != true && (expected.isTooShort(lengthMs) || isAnotherVideo(link, lengthMs))

    /** If a link of another extension is far from as long as the video was that played before. Not if the person picked it */
    private fun isAnotherVideo(link: ExtractorLink, lengthMs: Long): Boolean {
        val origin = _state.value.origins[link.url] ?: return false
        if (lengthMs <= 0 || link.url in _state.value.trusted || used[origin]?.byHand == true) return false
        val known = library.positions.value[data]?.durationMs?.takeIf { it > 0 && !expected.isTooShort(it) } ?: return false
        return abs(known - lengthMs) > known * OTHER_LENGTH
    }

    /** The real video plays, the other links are left alone unless it fails. [proven] if the app itself sees it play */
    fun settled(proven: Boolean = true) = synchronized(lock) {
        isSettled = true
        val link = _state.value.selectedLink ?: return@synchronized
        val origin = _state.value.origins[link.url]
        if (origin == null && chosen == null) endSearch()
        if (!proven || link.url.startsWith("file:")) return@synchronized
        if (link.url == provenUrl) return@synchronized
        provenUrl = link.url
        APIHolder.getApiFromNameNull(origin ?: apiName)?.let { extensionHealth.record(it, ExtensionUse.Playback, UseResult.Worked, 0, data) }
        val use = used[origin]
        if (origin == null) {
            ownPlayed = true
            library.otherSources.ownWorked(mediaUrl)
        } else if (use != null) {
            use.played = true
            library.otherSources.worked(mediaUrl, use.match, use.byHand)
        }
    }

    /** Seconds the current link may take to start before the next one is tried */
    fun startPatienceSeconds(): Int = synchronized(lock) { picker().startPatienceSeconds(_state.value.selectedLink) }

    /** The extension looking for links, until it is done, gives up or the user skips the rest */
    private var loading: Job? = null
    private val isLoadingOwn get() = loading != null
    private var ownError: String? = null
    private var loadedAt = 0L

    private fun loadOnlineLinks(initial: PlayerState = PlayerState()) {
        val api = APIHolder.getApiFromNameNull(apiName)
        ownError = if (api == null) tr("The extension {0} is not loaded", apiName) else null
        ownPlayed = false
        ownIsCounted = false
        ownIsLate = false
        loadedAt = System.currentTimeMillis()
        if (api == null) {
            val other = initial.selectedLink?.takeIf { it.url in initial.origins }
            _state.value = initial.copy(isLoadingLinks = false, selectedLink = other)
            if (other == null) synchronized(lock) { runOut(picker()) }
            return
        }
        _state.value = initial
        loading?.cancel()
        waitForBetter()
        val job = scope.launch(start = CoroutineStart.LAZY) {
            LinkLoader.load(api, data, isByPerson, extensionHealth, takeLate = true, onSubtitle = ::addSubtitle, onLink = ::addLink)
        }
        loading = job
        scope.launch {
            job.join()
            if (loading === job) ownIsDone()
        }
        job.start()
        startElsewhereWhenSilent(job)
    }

    private fun waitForBetter() {
        waitForBetterUntil = System.currentTimeMillis() + WAIT_FOR_BETTER_MS
        scope.launch {
            delay(WAIT_FOR_BETTER_MS + 50)
            advance()
        }
    }

    private fun addLink(link: ExtractorLink) {
        if (!link.isPlayable()) return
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

    private fun ownIsDone() {
        loading = null
        waitingForRemembered = false
        AppLog.log("Player: ${_state.value.links.size} playable links found")
        showLoading()
        bePatient()
        advance()
    }

    private fun showLoading() = _state.update { it.copy(isLoadingLinks = isLoadingOwn || isLoadingOther || it.elsewhere.isLooking) }

    /** Stops waiting for more links and plays the best one found so far, like Skip loading on Android */
    fun skipLoading() {
        val own = loading
        if (own != null) {
            loading = null
            own.cancel()
            ownIsDone()
        } else otherLoading?.cancel()
    }

    // The same title in other extensions, once no link of its own plays

    /** An other extension's page whose links were used */
    private class Used(val match: OtherMatch, val byHand: Boolean) {
        var played = false
        var loadedAt = 0L
    }

    /** By extension */
    private val used = HashMap<String?, Used>()

    /** Not looking elsewhere by itself: it is a downloaded file, or the person wants to stay with the title's extension */
    @Volatile
    private var staysHere = false
    private var ownPlayed = false

    /** That nothing of it plays was noted */
    private var ownIsCounted = false

    /** It is slow or failed lately, so a link of another extension that works is not kept waiting for its links */
    private var ownIsLate = false
    private var provenUrl: String? = null

    /** Goes through the other extensions, waiting while one of them plays */
    private var elsewhere: Job? = null
    private var search: OtherExtensions.Search? = null

    /** Every other extension was asked */
    private var isExhausted = false

    /** Loads the links of another extension */
    private var otherLoading: Job? = null
    private var isLoadingOther = false

    /** True while nothing plays and another extension is needed */
    private val needsOther = MutableStateFlow(false)

    /** The page the person picked, only its links count until none is left */
    private var chosen: OtherMatch? = null
    private var beforeChoice: ExtractorLink? = null
    private var handSearch: Job? = null

    @Volatile
    private var isClosed = false

    private fun mayGoElsewhere(): Boolean =
        title != null && title.canBeFound && !staysHere && AppData.settings.value.otherExtensions && Connection.hasNetwork()

    /** No link is left to try. Goes on in another extension if there is one, else says so */
    private fun runOut(picker: LinkPicker) {
        val s = _state.value
        val now = System.currentTimeMillis()
        val current = used.values.firstOrNull { it.match == currentMatch }
        val picked = chosen
        if (picked != null && !(current?.played == true && now - current.loadedAt > LINKS_LAST_MS)) {
            chosen = null
            hasFailed(picked)
            endSearch()
            _state.update { it.copy(selectedLink = null, elsewhere = it.elsewhere.copy(nothingIn = picked.extension)) }
            val before = beforeChoice?.takeUnless(::isOver)
            beforeChoice = null
            if (before != null) return play(before)
            // The other links count again
            if (picker().ranked.isEmpty()) return runOut(picker())
            bePatient()
            return advance()
        }
        if (current == null && s.links.any { it.url !in s.origins } && !ownPlayed && !ownIsCounted) {
            ownIsCounted = true
            APIHolder.getApiFromNameNull(apiName)?.let { extensionHealth.record(it, ExtensionUse.Playback, UseResult.Failed, 0, data) }
        }
        if (picked == null && (!mayGoElsewhere() || isExhausted)) return playPlaceholder(picker)
        // Links stop working after a while, that does not make another extension better
        if (current == null && ownPlayed && now - loadedAt > LINKS_LAST_MS) {
            AppLog.log("Links: they are old, loading new ones")
            failed = emptySet()
            remembered = null
            return loadOnlineLinks(PlayerState(subtitles = s.subtitles))
        }
        goElsewhere()
    }

    private var currentMatch: OtherMatch? = null

    /** Looks in the other extensions, at [known] first. Unless it [waits] for a link, that one is only made ready */
    private fun goElsewhere(known: OtherSource? = library.otherSources.of(mediaUrl), waits: Boolean = true) {
        val title = title ?: return
        needsOther.value = waits
        _state.update { it.copy(selectedLink = if (waits && isOver(it.selectedLink)) null else it.selectedLink, error = null, elsewhere = it.elsewhere.copy(isLooking = waits)) }
        showLoading()
        if (elsewhere != null) return
        AppLog.log(if (waits) "Links: none of $apiName is left, looking in other extensions" else "Links: $apiName failed lately, opening ${known?.extension} as well")
        elsewhere = scope.launch(Dispatchers.Default) {
            val again = known?.takeIf { it.extension !in used }?.let { others.open(it, title, library) }
            if (again?.sure == true) useLinks(again) else if (again != null) suggest(again)
            needsOther.first { it }
            val search = others.search(this, title, library, skip = used.keys.filterNotNull().toSet())
            this@PlayerViewModel.search = search
            val asking = launch { search.asking.collect { names -> _state.update { it.copy(elsewhere = it.elsewhere.copy(asking = names)) } } }
            while (true) {
                val match = search.next() ?: break
                if (match.extension in used) continue
                if (match.sure) useLinks(match) else suggest(match)
            }
            asking.cancel()
            synchronized(lock) {
                isExhausted = true
                needsOther.value = false
                _state.update { it.copy(elsewhere = it.elsewhere.copy(isLooking = false, asking = emptyList())) }
                showLoading()
            }
            AppLog.log("Links: no other extension is left")
            advance()
        }
    }

    private fun isOver(link: ExtractorLink?) = link == null || link.url in failed || link.url in placeholders

    private fun suggest(match: OtherMatch) = _state.update { s ->
        val known = s.elsewhere.candidates
        if (known.any { it.extension == match.extension && it.data == match.data }) s else s.copy(elsewhere = s.elsewhere.copy(candidates = known + match))
    }

    /** Adds the links of [match] and returns once none of them is left */
    private suspend fun useLinks(match: OtherMatch, byHand: Boolean = false) = coroutineScope {
        val use = Used(match, byHand)
        while (true) {
            synchronized(lock) {
                used[match.extension] = use
                use.played = false
                use.loadedAt = System.currentTimeMillis()
                currentMatch = match
                isLoadingOther = true
                needsOther.value = false
                remembered = (library.positions.value[data]?.source ?: library.showSource(mediaUrl))?.takeIf { it.extension == match.extension }
                _state.update { it.copy(elsewhere = it.elsewhere.copy(isLooking = false, asking = emptyList())) }
                showLoading()
            }
            waitForBetter()
            var subtitles = 0
            val job = launch {
                others.loadLinks(match, byPerson = byHand, onSubtitle = { subtitle ->
                    // Before the ones of the extension that does not play, they fit this video better
                    _state.update { s ->
                        if (s.subtitles.any { it.url == subtitle.url }) s
                        else s.copy(subtitles = s.subtitles.toMutableList().apply { add(subtitles.coerceAtMost(size), subtitle) })
                    }
                    subtitles++
                }) { link ->
                    _state.update { s -> if (s.links.any { it.url == link.url }) s else s.copy(origins = s.origins + (link.url to match.extension)) }
                    addLink(link)
                }
            }
            otherLoading = job
            job.join()
            synchronized(lock) {
                isLoadingOther = false
                showLoading()
            }
            bePatient()
            advance()
            needsOther.first { it }
            // As with the own extension's links
            if (!use.played || System.currentTimeMillis() - use.loadedAt < LINKS_LAST_MS) break
            synchronized(lock) {
                val old = _state.value.origins.filterValues { it == match.extension }.keys
                failed = failed - old
                _state.update { s -> s.copy(links = s.links.filter { it.url !in old }, health = s.health - old) }
            }
        }
        hasFailed(match)
    }

    private fun hasFailed(match: OtherMatch) {
        currentMatch = null
        val s = _state.value
        if (used[match.extension]?.played == false && s.links.any { s.origins[it.url] == match.extension }) {
            APIHolder.getApiFromNameNull(match.extension)?.let { extensionHealth.record(it, ExtensionUse.Playback, UseResult.Failed, 0, match.data) }
        }
        _state.update { it.copy(elsewhere = it.elsewhere.copy(candidates = it.elsewhere.candidates.filter { other -> other.extension != match.extension || other.data != match.data })) }
    }

    /** The extension still loads, but gave nothing for a long time: the others are asked meanwhile */
    private fun startElsewhereWhenSilent(own: Job) {
        if (title == null) return
        scope.launch {
            var waitedMs = 0L
            var checks = SiteChecks.openMs()
            while (waitedMs < silentMs) {
                delay(1_000)
                // The person may be busy with a check of the site
                val now = SiteChecks.openMs()
                if (now == checks) waitedMs += 1_000
                checks = now
                if (loading !== own || _state.value.links.isNotEmpty() || _state.value.selectedLink != null) return@launch
            }
            synchronized(lock) {
                if (elsewhere != null || !mayGoElsewhere()) return@launch
                ownIsLate = true
                goElsewhere()
            }
        }
    }

    /** Ends the automatic search, it starts anew when it is needed again */
    private fun endSearch() {
        elsewhere?.cancel()
        elsewhere = null
        search?.stop()
        search = null
        otherLoading = null
        isLoadingOther = false
        needsOther.value = false
        currentMatch = null
        _state.update { it.copy(elsewhere = it.elsewhere.copy(isLooking = false, asking = emptyList())) }
        showLoading()
    }

    private fun forgetElsewhere() {
        handSearch?.cancel()
        endSearch()
        used.clear()
        isExhausted = false
        chosen = null
        beforeChoice = null
        provenUrl = null
    }

    /** The person does not want another extension */
    fun stopLooking() = synchronized(lock) {
        staysHere = true
        endSearch()
        val picker = picker()
        if (_state.value.selectedLink == null && !_state.value.isLoadingLinks && picker.ranked.isEmpty()) runOut(picker) else advance()
    }

    /** Back to the title's own extension. What played instead is not used again by itself */
    fun goBack() {
        synchronized(lock) {
            val match = _state.value.continuingWith?.let { used[it]?.match }
            val known = library.otherSources.of(mediaUrl)
            if (match != null) library.otherSources.refuse(mediaUrl, match.extension, match.url)
            if (known != null) library.otherSources.refuse(mediaUrl, known.extension, known.url)
        }
        load(staysHere = true)
    }

    /** If there is anything to look for, also when the app does not do it by itself */
    val canLookElsewhere: Boolean get() = title?.canBeFound == true && _state.value.selectedLink?.url?.startsWith("file:") != true

    /** Lists where else the title is, while the video goes on */
    fun lookElsewhere() {
        val title = title ?: return
        if (handSearch?.isActive == true) return
        _state.update { it.copy(elsewhere = it.elsewhere.copy(isListing = true, nothingIn = null)) }
        handSearch = scope.launch(Dispatchers.Default) {
            try {
                val search = others.search(this, title, library, skip = setOfNotNull(_state.value.continuingWith), byHand = true)
                while (true) suggest(search.next() ?: break)
            } finally {
                _state.update { it.copy(elsewhere = it.elsewhere.copy(isListing = false)) }
            }
        }
    }

    fun stopListing() {
        handSearch?.cancel()
    }

    /** Plays [match], which the person picked. If none of its links plays, what played before does again */
    fun playFrom(match: OtherMatch) = synchronized(lock) {
        handSearch?.cancel()
        loading?.cancel()
        loading = null
        endSearch()
        waitingForRemembered = false
        isSettled = false
        beforeChoice = _state.value.selectedLink?.takeUnless(::isOver) ?: beforeChoice
        chosen = match
        val old = _state.value.origins.filterValues { it == match.extension }.keys
        failed = failed - old
        _state.update { s ->
            s.copy(
                links = s.links.filter { it.url !in old }, health = s.health - old, origins = s.origins - old,
                selectedLink = null, error = null, elsewhere = s.elsewhere.copy(nothingIn = null),
            )
        }
        isLoadingOther = true
        showLoading()
        elsewhere = scope.launch(Dispatchers.Default) { useLinks(match, byHand = true) }
        bePatient()
    }

    /** The player is gone or shows something else */
    fun close() = synchronized(lock) {
        isClosed = true
        loading?.cancel()
        handSearch?.cancel()
        elsewhere?.cancel()
        search?.stop()
        probes?.cancel()
    }

    fun selectLink(link: ExtractorLink) {
        waitingForRemembered = false
        synchronized(lock) {
            isSettled = false
            if (chosen != null && _state.value.origins[link.url] != chosen?.extension) chosen = null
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
        // The video of something else is never better than nothing
        if (placeholderMs != null && !isAnotherVideo(current, placeholderMs)) placeholders = placeholders + (current.url to placeholderMs)
        // One that played something short at first and then failed is not worth going back to either
        else failed = failed + current.url
        AppLog.log(
            "Links: ${current.source} ${current.quality}p " +
                if (placeholderMs != null) "plays a video of ${placeholderMs / 1000}s, too short to be the real one" else "failed"
        )
        val picker = picker()
        if (picker.ranked.isEmpty() && !_state.value.isLoadingLinks) {
            runOut(picker)
            return _state.value.selectedLink !== current
        }
        waitingForRemembered = _state.value.isLoadingLinks && remembered != null
        _state.update { it.copy(selectedLink = null, error = null) }
        bePatient()
        advance()
        true
    }

    /**
     * Goes on with an easier link than [link], which this computer is too slow for. The new one, null to stay: there is
     * none, or the person picked this one.
     */
    fun leaveHeavy(link: ExtractorLink): ExtractorLink? = synchronized(lock) {
        val s = _state.value
        if (isClosed || s.selectedLink?.url != link.url || link.url in s.trusted || link.url in heavy) return null
        val next = picker(s).easierThan(link) ?: return null
        heavy = heavy + link.url
        isSettled = false
        play(next)
        next
    }

    /** What to send to a TV in place of [link]. Few of them play AV1, and unlike here nothing else is tried. */
    fun forTv(link: ExtractorLink): ExtractorLink = synchronized(lock) {
        if (link.url in _state.value.trusted || ChipFormats.onChip(link.name, link.url) != false) return link
        picker().easierThan(link)?.takeIf { it.quality == link.quality && ChipFormats.onChip(it.name, it.url) == true } ?: link
    }

    /** A subtitle found elsewhere (OpenSubtitles) is listed in the menu with the extension's */
    fun addSubtitle(subtitle: SubtitleFile) = _state.update { s ->
        if (s.subtitles.any { it.url == subtitle.url }) s else s.copy(subtitles = s.subtitles + subtitle)
    }

    /** VLC handles local files far better than remote ones, so subtitles are downloaded first. [refusals] counts hosts saying no */
    suspend fun downloadSubtitle(subtitle: SubtitleFile, refusals: HostRefusals? = null): File? = withContext(Dispatchers.IO) {
        try {
            if (subtitle.url.startsWith("file:")) {
                return@withContext File(java.net.URI(subtitle.url)).takeIf { it.isFile && it.length() > 0 }?.let { SubtitleFiles.readable(it, subtitle.languageHint()) }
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
            val text = subtitleText(response.okhttpResponse.body.bytes(), subtitle.languageHint())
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

        /** Older links that played may just have run out */
        const val LINKS_LAST_MS = 10 * 60_000L

        /** How much the length of the same video differs between sites at most, as a part of it */
        const val OTHER_LENGTH = 0.25

        val subtitleTimestamp = Regex("""(?m)^\s*(?:\d{1,3}:)?\d{2}:\d{2}[.,]\d{3}\s+-->\s+(?:\d{1,3}:)?\d{2}:\d{2}[.,]\d{3}""")
    }
}
