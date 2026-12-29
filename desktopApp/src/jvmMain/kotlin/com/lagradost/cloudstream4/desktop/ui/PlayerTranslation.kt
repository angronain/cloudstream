package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.AppLog
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.data.TitleLookup
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.player.SubtitleCues
import com.lagradost.cloudstream4.desktop.player.SubtitleLanguage
import com.lagradost.cloudstream4.desktop.player.Track
import com.lagradost.cloudstream4.desktop.player.VlcEngine
import com.lagradost.cloudstream4.desktop.player.translate.LiveTranslation
import com.lagradost.cloudstream4.desktop.player.translate.TargetLanguage
import com.lagradost.cloudstream4.desktop.player.translate.TranslationSource
import com.lagradost.cloudstream4.desktop.player.translate.TranslatorSetup
import com.lagradost.cloudstream4.desktop.player.translate.TranslatorState
import com.lagradost.cloudstream4.desktop.subtitles.inside.InsideSubtitles
import com.lagradost.cloudstream4.desktop.subtitles.inside.isInside
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/** Translates subtitles of what is playing. One for a title, it remembers what was asked for when the source changes. */
internal class PlayerTranslation(private val media: MediaEntry, private val engine: VlcEngine, private val scope: CoroutineScope) {
    /** What the player does with subtitles anyway, set by it each time it is drawn */
    class Player(
        val subtitles: List<SubtitleFile>,
        val download: suspend (SubtitleFile) -> File?,
        /** Null when the title is not to be looked for on the subtitle sites */
        val findOnline: (suspend (language: String) -> SubtitleFile?)?,
        val show: (SubtitleSlot, SubtitleFile) -> Unit,
        val sync: (SubtitleSlot) -> Unit,
        val savePreference: (SubtitleSlot, language: String) -> Unit,
        val notice: (String?) -> Unit,
        /** Subtitles that take a while to read, only used when the subtitle sites have none */
        val isSlow: (SubtitleFile) -> Boolean = { false },
    )

    /** What waits for the translator to be downloaded */
    var waiting by mutableStateOf<Pair<SubtitleSlot, String>?>(null)
        private set
    var asks by mutableStateOf(false)
        private set

    private val asked = mutableSetOf<String>()
    /** The languages the subtitle sites were asked for, what they had is among the subtitles since */
    val searchedOnline = mutableSetOf<String>()

    /** The user picked it in the menu */
    fun choose(slot: SubtitleSlot, language: String, player: Player) {
        if (TranslatorSetup.isReady) return start(slot, language, player, quiet = false)
        waiting = slot to language
        asks = true
    }

    fun closeDialog() {
        asks = false
        if (TranslatorSetup.state.value !is TranslatorState.Working) waiting = null
    }

    /** The translator is here now. The video may have moved to another source meanwhile, which has slots of its own. */
    fun goOn(first: FirstSubtitle, second: SecondSubtitle, player: Player) {
        asks = false
        val (slot, language) = waiting ?: return
        waiting = null
        start(if (slot is SecondSubtitle) second else first, language, player, quiet = false)
    }

    /** When there is no real subtitle in [language], if the user wants that */
    fun instead(slot: SubtitleSlot, language: String, player: Player) {
        val wanted = AppData.settings.value.translateSubtitles || language in asked
        if (wanted && TranslatorSetup.isReady && TargetLanguage.of(language) != null) start(slot, language, player, quiet = true)
    }

    private fun start(slot: SubtitleSlot, language: String, player: Player, quiet: Boolean) {
        val target = TargetLanguage.of(language) ?: return
        slot.cancel()
        slot.loadJob = scope.launch {
            if (!quiet) player.notice(tr("Looking for subtitles to translate…"))
            val original = TranslationSource.original(TitleLookup.find(media).language, media.type)
            if (quiet && original != null && TargetLanguage.of(original) == target) {
                // What is said is in this language, a translation of a translation would not match it
                AppLog.log("Translation: not made, $language is the original language")
                return@launch
            }
            // A real one is better, if nobody looked for it yet
            if (!quiet && language !in searchedOnline) player.findOnline?.invoke(language)?.let { real ->
                player.savePreference(slot, language)
                return@launch player.show(slot, real)
            }
            val found = findSource(language, original, player)
            if (found == null) {
                AppLog.log("Translation: nothing to translate from")
                if (!quiet) player.notice(nothingToTranslate(engine.subtitleTracks))
                return@launch
            }
            show(slot, LiveTranslation(found.subtitle, language, target, found.cues), found.file, player, quiet)
        }
    }

    private class Source(val subtitle: SubtitleFile, val file: File, val cues: SubtitleCues)

    private suspend fun findSource(language: String, original: String?, player: Player): Source? {
        var short: Source? = null
        suspend fun read(subtitle: SubtitleFile): Source? {
            val file = player.download(subtitle) ?: return null
            val source = Source(subtitle, file, readCues(file) ?: return null)
            if (source.cues.size >= TranslationSource.MIN_LINES) return source
            // Only the signs, or a very short video
            if (short == null) short = source
            return null
        }
        val (good, others) = TranslationSource.order(player.subtitles, language, original).partition { TranslationSource.isGood(it, original) && !player.isSlow(it) }
        good.take(MAX_TRIES).firstNotNullOfOrNull { read(it) }?.let { return it }
        player.findOnline?.let { find ->
            for (code in TranslationSource.languagesToSearch(language, original)) {
                if (code in searchedOnline) continue
                find(code)?.let { read(it) }?.let { return it }
            }
        }
        return others.take(MAX_TRIES).firstNotNullOfOrNull { read(it) } ?: short
    }

    private fun show(slot: SubtitleSlot, translation: LiveTranslation, file: File, player: Player, quiet: Boolean) {
        AppLog.log("Translation: from ${translation.source.lang} to ${translation.language}")
        asked += translation.language
        // VLC has nothing to show in the first slot, the app draws the translation
        if (slot is FirstSubtitle) engine.selectSubtitle(-1)
        slot.active = null
        slot.translation = translation
        slot.file = file
        slot.retimed = false
        slot.changeDelay(0)
        if (!quiet) player.savePreference(slot, translation.language)
        player.notice(tr("Subtitles are translated by this computer, automatic translations can be wrong"))
        // Those inside the video are in time with it
        val syncs = AppData.settings.value.autoSyncSubtitles && !translation.source.isInside
        if (syncs) player.sync(slot)
        slot.translateJob = scope.launch {
            translation.run({ engine.timeMs - slot.delayMs }) {
                // Where the video is in the subtitle is only sure after it
                if (syncs) withTimeoutOrNull(MAX_SYNC_WAIT_MS) { snapshotFlow { slot.syncing }.first { !it } }
            }
            if (translation.state == LiveTranslation.State.Stopped) player.notice(tr("The translation stopped, choose it again to go on"))
        }
    }

    private fun nothingToTranslate(tracks: List<Track>): String {
        val own = tracks.filter { it.id >= 0 }
        return when {
            own.isEmpty() -> tr("Found no subtitles to translate")
            own.all { it.isPicture } -> tr("The subtitles of this video are pictures, those cannot be translated")
            else -> tr("The subtitles inside this video could not be read, only ones in a file can be translated")
        }
    }

    private companion object {
        const val MAX_TRIES = 4
        const val MAX_SYNC_WAIT_MS = 30_000L
    }
}

/** What translating needs besides the menu: the question before the download, and the subtitle for a TV */
@Composable
internal fun PlayerTranslationEffects(translation: PlayerTranslation, engine: VlcEngine, first: FirstSubtitle, second: SecondSubtitle, player: PlayerTranslation.Player) {
    val setup by TranslatorSetup.state.collectAsState()
    LaunchedEffect(setup, translation.waiting) { if (setup == TranslatorState.Ready && translation.waiting != null) translation.goOn(first, second, player) }
    if (translation.asks) TranslatorDialog(onClose = translation::closeDialog)

    // The same words are not shown twice while they wait to be translated
    val top = first.translation
    val other = second.translation
    LaunchedEffect(top, other, first.active, second.active, engine.subtitleTrack) {
        top?.hidesPending = second.active?.url == top?.source?.url
        other?.hidesPending = other?.source?.url in listOfNotNull(first.active?.url, top?.source?.url) || other != null && InsideSubtitles.isTrack(other.source, engine.subtitleTrack)
    }

    // A TV gets a whole file, not one that grows
    val casting = engine.remote != null
    LaunchedEffect(casting, top, top?.state) {
        if (!casting || top == null || engine.subtitleFile != null) return@LaunchedEffect
        if (top.state == LiveTranslation.State.Done) engine.addSubtitleFile(top.file())
        else if (top.state == LiveTranslation.State.Working) player.notice(tr("The TV shows the translation once it is finished"))
    }
}
