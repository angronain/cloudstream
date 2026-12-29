package com.lagradost.cloudstream4.desktop.subtitles.words

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.desktop.data.I18n
import com.lagradost.cloudstream4.desktop.data.LoggedTitle
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.data.ProfileData
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.player.SubtitleLanguage
import com.lagradost.cloudstream4.desktop.player.Track
import com.lagradost.cloudstream4.desktop.player.VlcEngine
import com.lagradost.cloudstream4.desktop.subtitles.inside.InsideSubtitles
import com.lagradost.cloudstream4.desktop.ui.Playable
import com.lagradost.cloudstream4.desktop.ui.SecondSubtitle
import com.lagradost.cloudstream4.desktop.ui.rememberInsideFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.URI
import java.time.LocalDate

/** A word that is being looked up, with the line it is in */
class WordCard(
    val line: WordLine,
    val isSecond: Boolean,
    val words: List<LineWord>,
    val word: LineWord,
    /** Shorter and longer words around it, with itself */
    val choices: List<WordSpan>,
    /** Null when no dictionary has it */
    val meaning: WordMeaning?,
) {
    val text: String get() = word.span.of(line.text)

    /** What is kept of it, null when there is nothing to remember */
    fun toSave(title: LoggedTitle?, episode: String?, now: Long, today: Long): SavedWord? {
        val first = meaning?.entries?.firstOrNull() ?: return null
        // 行 is xíng and háng, two entries for one word
        val same = meaning.entries.filter { WordText.key(it.word) == WordText.key(first.word) }
        return SavedWord(
            first.word, word.language.code, meaning.source.meanings,
            same.flatMap { entry -> entry.meanings.take(MAX_SAVED) }.map { it.text }.distinct().take(if (same.size > 1) MAX_SAVED * 2 else MAX_SAVED),
            same.mapNotNull { it.shownReading(word.language) }.distinct().joinToString(", ").ifEmpty { null },
            first.traditional, line.text.replace('\n', ' '), text, title, episode, savedAt = now, due = today,
        )
    }

    private companion object {
        const val MAX_SAVED = 4
    }
}

/** Looking up words of the subtitles of [engine]. Does nothing at all as long as there is no dictionary */
@Stable
class WordPlayer(private val engine: VlcEngine, private val scope: CoroutineScope, private val store: DictionaryStore = wordDictionaries) {
    private val lookup = WordLookup(store) { I18n.current }

    /** Languages with a dictionary, none while this is turned off */
    var languages by mutableStateOf(emptySet<WordLanguage>())
        internal set
    /** The first subtitle, when that is a file with text */
    var first by mutableStateOf<WordLines?>(null)
        internal set
    /** The one in the other language */
    var second by mutableStateOf<WordLines?>(null)
        internal set
    internal var secondDelayMs by mutableStateOf(0L)
    internal var origin: () -> Pair<LoggedTitle, String?>? = { null }
    internal var library: ProfileData? = null

    var card by mutableStateOf<WordCard?>(null)
        private set
    private var resumes = false
    private var job: Job? = null

    /** Where the mouse is over the player, null outside of it */
    var pointer by mutableStateOf<Offset?>(null)

    /** The line someone reads at rest, in place of the one that plays. Whoever shows it paused the video and lets it go on. */
    internal var reads by mutableStateOf<((isSecond: Boolean) -> WordLine?)?>(null)

    /** A TV shows its own subtitles, there is nothing to click here */
    val isOn: Boolean get() = languages.isNotEmpty() && engine.remote == null

    /** If the app draws the first subtitle, its words are clicked right there */
    val isFirstOurs: Boolean get() = engine.ownLines != null

    /** The line that the first subtitle shows now, if words of it can be looked up */
    fun firstLine(): WordLine? = first?.takeIf { isOn && it.canLookUp(languages) }?.at(engine.timeMs - engine.subtitleDelayMs)

    private fun linesOf(isSecond: Boolean) = (if (isSecond) second else first)?.takeIf { it.canLookUp(languages) }

    suspend fun wordsOf(text: String, isSecond: Boolean): List<LineWord> {
        val lines = linesOf(isSecond)?.takeIf { isOn } ?: return emptyList()
        return withContext(Dispatchers.IO) { runCatching { lookup.words(text, lines.latin) }.onFailure { logError(it) }.getOrDefault(emptyList()) }
    }

    /** Pauses and shows what [word] of [line] means */
    fun open(line: WordLine, words: List<LineWord>, word: LineWord, isSecond: Boolean) {
        if (card == null && job?.isActive != true) resumes = reads == null && engine.isPlaying
        // Before anything is read, the line is still there then
        engine.setPaused(true)
        job?.cancel()
        job = scope.launch {
            card = withContext(Dispatchers.IO) {
                val choices = lookup.choices(line.text, word, words)
                WordCard(line, isSecond, words, word, choices, lookup.find(word.span.of(line.text), word.language))
            }
        }
    }

    /** The line that is or was just shown, from its first word. The first subtitle comes first */
    private fun openLine(isSecond: Boolean, orOther: Boolean) {
        job?.cancel()
        val wasPlaying = if (card == null) reads == null && engine.isPlaying else resumes
        job = scope.launch {
            for (from in if (orOther) listOf(isSecond, !isSecond) else listOf(isSecond)) {
                val lines = linesOf(from) ?: continue
                val reads = reads
                val line = (if (reads != null) reads(from) else lines.atOrBefore(engine.timeMs - if (from) secondDelayMs else engine.subtitleDelayMs)) ?: continue
                val words = wordsOf(line.text, from)
                val word = words.firstOrNull() ?: continue
                job = null
                open(line, words, word, from)
                resumes = wasPlaying
                return@launch
            }
        }
    }

    fun choose(span: WordSpan) {
        val card = card ?: return
        open(card.line, card.words, LineWord(span, card.word.language), card.isSecond)
    }

    fun choose(word: LineWord) {
        val card = card ?: return
        open(card.line, card.words, word, card.isSecond)
    }

    /** False when nothing was open. The video goes on if it was playing before */
    fun close(): Boolean {
        if (card == null) return false
        forget()
        if (resumes) engine.setPaused(false)
        return true
    }

    /** The video goes on or changes by itself */
    internal fun forget() {
        job?.cancel()
        card = null
    }

    fun toggleSaved() {
        val library = library ?: return
        val (title, episode) = origin() ?: return
        val word = card?.toSave(title, episode, System.currentTimeMillis(), LocalDate.now().toEpochDay()) ?: return
        if (word.key in library.savedWords.value) library.removeWord(word.key) else library.saveWord(word)
    }

    /** If the key was for this. Without a card that is only W */
    fun onKey(key: Key): Boolean {
        if (!isOn) return false
        val card = card
        if (card == null) {
            if (key != Key.W) return false
            openLine(isSecond = false, orOther = true)
            return true
        }
        fun step(by: Int) {
            // From the word that was split or joined, on to the next one after it
            val at = card.words.indexOfFirst { it.span.start >= card.word.span.start }
            val same = card.words.getOrNull(at) == card.word
            card.words.getOrNull(if (same || by < 0) at + by else at)?.let(::choose)
        }
        fun size(by: Int) = card.choices.getOrNull(card.choices.indexOf(card.word.span) + by)?.let(::choose)
        when (key) {
            Key.Escape, Key.W, Key.Spacebar, Key.K -> close()
            Key.DirectionLeft -> step(-1)
            Key.DirectionRight -> step(1)
            // The longest is first
            Key.DirectionUp -> size(-1)
            Key.DirectionDown -> size(1)
            Key.Tab -> openLine(!card.isSecond, orOther = false)
            Key.Enter, Key.NumPadEnter -> toggleSaved()
            else -> return false
        }
        return true
    }
}

/**
 * The file behind track [id], null when that is one of the video's own. VLC opens the subtitles next to a downloaded video by
 * itself and only tells their language, so with two tracks in one language there is no knowing which of them it is.
 */
internal fun fileOfTrack(tracks: List<Track>, id: Int, files: List<SubtitleFile>): File? {
    val language = tracks.firstOrNull { it.id == id && id >= 0 }?.let { SubtitleLanguage.codeOf(it.name, null) } ?: return null
    if (tracks.count { it.id >= 0 && SubtitleLanguage.codeOf(it.name, null) == language } > 1) return null
    val local = files.filter { it.url.startsWith("file:") && SubtitleLanguage.codeOf(it.lang, it.langTag) == language }
    return runCatching { local.singleOrNull()?.let { File(URI(it.url)) } }.getOrNull()
}

/** [WordPlayer] for what plays in the player, only reads the subtitle files while a dictionary for them is there */
@Composable
fun rememberWordPlayer(engine: VlcEngine, second: SecondSubtitle, isOn: Boolean, library: ProfileData, media: MediaEntry, playable: Playable, files: List<SubtitleFile>, inside: InsideSubtitles? = null): WordPlayer {
    val scope = rememberCoroutineScope()
    val player = remember(engine) { WordPlayer(engine, scope) }
    if (!isOn) {
        SideEffect {
            player.languages = emptySet()
            player.forget()
        }
        return player
    }
    val installed by wordDictionaries.installed.collectAsState()
    SideEffect {
        player.languages = DictionarySources.all.filter { it.id in installed }.mapTo(HashSet()) { it.language }
        player.library = library
        player.secondDelayMs = second.delayMs
        player.origin = {
            val episode = playable.episode?.let { number -> playable.season?.let { tr("S{0} E{1}", it, number) } ?: tr("Episode {0}", number) }
            LoggedTitle.of(media, if (playable.episode != null) false else null).copy(posterUrl = null) to episode
        }
    }
    val nextTo = remember(files, engine.subtitleTracks, engine.subtitleTrack) { fileOfTrack(engine.subtitleTracks, engine.subtitleTrack, files) }
    // One inside the video is only read when a dictionary has its words
    val shown = engine.subtitleTracks.firstOrNull { it.id == engine.subtitleTrack }?.name.orEmpty()
    val insideFile = rememberInsideFile(engine, inside, isWanted = nextTo == null && engine.remote == null && player.languages.any { SubtitleLanguage.matches(it.code, shown) })
    val file = engine.subtitleFile ?: nextTo ?: insideFile
    LaunchedEffect(file, installed.isEmpty()) {
        player.first = null
        if (file != null && installed.isNotEmpty()) player.first = withContext(Dispatchers.IO) { runCatching { WordLines.read(file) }.onFailure { logError(it) }.getOrNull() }
    }
    // What a machine translated is no example to learn from, and in another language than the file
    val cues = second.cues.takeIf { second.translation == null }
    LaunchedEffect(cues, installed.isEmpty()) {
        player.second = null
        if (cues != null && installed.isNotEmpty()) player.second = withContext(Dispatchers.Default) { WordLines.of(cues) }
    }
    LaunchedEffect(playable.data, engine.remote != null) { player.forget() }
    // Media keys and the button go on playing too
    LaunchedEffect(player.card != null) {
        if (player.card == null) return@LaunchedEffect
        // Pausing takes a moment, and some live streams cannot
        withTimeoutOrNull(2_000) { snapshotFlow { engine.isPlaying }.first { !it } } ?: return@LaunchedEffect
        snapshotFlow { engine.isPlaying }.first { it }
        player.forget()
    }
    return player
}
