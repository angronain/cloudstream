package com.lagradost.cloudstream4.desktop.player

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.AppDirs
import com.lagradost.cloudstream4.desktop.data.AppLog
import com.lagradost.cloudstream4.desktop.player.setup.LinuxPlan
import com.lagradost.cloudstream4.desktop.player.setup.NativeArch
import com.lagradost.cloudstream4.desktop.player.setup.VlcFolder
import com.lagradost.cloudstream4.desktop.player.text.SubtitleRule
import uk.co.caprica.vlcj.factory.MediaPlayerFactory
import uk.co.caprica.vlcj.media.MediaSlaveType
import uk.co.caprica.vlcj.media.VideoOrientation
import uk.co.caprica.vlcj.factory.discovery.NativeDiscovery
import uk.co.caprica.vlcj.factory.discovery.strategy.LinuxNativeDiscoveryStrategy
import uk.co.caprica.vlcj.factory.discovery.strategy.NativeDiscoveryStrategy
import uk.co.caprica.vlcj.factory.discovery.strategy.OsxNativeDiscoveryStrategy
import uk.co.caprica.vlcj.factory.discovery.strategy.WindowsNativeDiscoveryStrategy
import uk.co.caprica.vlcj.log.LogLevel
import uk.co.caprica.vlcj.log.NativeLog
import uk.co.caprica.vlcj.player.base.MediaPlayer
import uk.co.caprica.vlcj.player.base.MediaPlayerEventAdapter
import uk.co.caprica.vlcj.player.embedded.EmbeddedMediaPlayer
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import java.awt.GraphicsEnvironment
import java.io.File
import java.util.Optional
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.SwingUtilities

/** [isPicture] is for subtitles that are images, like those of a DVD or Blu-ray, which have no text to read */
data class Track(val id: Int, val name: String, val isPicture: Boolean = false)

/** VLC's names for them: DVD, DVB and Blu-ray subtitles, and the ones of old discs */
private val PICTURE_SUBTITLES = setOf("spu ", "dvbs", "bdpg", "XSUB", "svcd", "cvd ")

object Vlc {
    private val systems = listOf(LinuxNativeDiscoveryStrategy(), OsxNativeDiscoveryStrategy(), WindowsNativeDiscoveryStrategy())

    /** VLC as the user installed it. One for another processor is left out: after trying to load it none loads anymore. */
    private val userStrategies = systems.map { system -> FoundVlc(system) { system.discover()?.let(::File) } } +
        FoundVlc(OsxNativeDiscoveryStrategy()) { File(System.getProperty("user.home"), "Applications/VLC.app/Contents/MacOS/lib") }

    /** Then the app's own copy, see [com.lagradost.cloudstream4.desktop.player.setup.VlcSetup] */
    private val ownStrategies = listOf(OsxNativeDiscoveryStrategy(), WindowsNativeDiscoveryStrategy()).map { system ->
        FoundVlc(system) { VlcFolder.ofApp.libraries() }
    }

    private class FoundVlc(private val system: NativeDiscoveryStrategy, private val find: () -> File?) : NativeDiscoveryStrategy by system {
        override fun discover(): String? = find()?.takeIf { dir ->
            val library = listOf("libvlc.dylib", "libvlc.dll").map { File(dir, it) }.firstOrNull { it.isFile }
            if (library != null) NativeArch.runsHere(library) else system is LinuxNativeDiscoveryStrategy && LinuxPlan.isUsableFolder(dir.path)
        }?.path
    }

    /** The folder of the VLC the user installed, null if there is none that can be used. Only looks for the files. */
    fun findSystemVlc(): String? = withoutWorkingDir {
        userStrategies.filter { it.supported() }.firstNotNullOfOrNull { strategy -> runCatching { strategy.discover() }.getOrNull() }
    }

    // vlcj also searches the working folder and every folder under it, which is the whole disk when the app
    // is opened from the Finder (it starts in /), so the player never opened. It gets one that does not exist.
    @Synchronized
    private fun <T> withoutWorkingDir(block: () -> T): T {
        val workingDir = System.getProperty("user.dir")
        System.setProperty("user.dir", File(AppDirs.dataDir, "no-folder").path)
        try {
            return block()
        } finally {
            System.setProperty("user.dir", workingDir)
        }
    }

    @Volatile
    private var found: Boolean? = null

    /** Only finds the LibVLC libraries, without starting VLC itself, so screens can check it cheaply */
    val isInstalled: Boolean get() = found ?: synchronized(this) { found ?: discover().also { found = it } }

    private fun discover(): Boolean = withoutWorkingDir {
        runCatching {
            VlcFolder.ofApp.deleteOldCopies()
            val discovery = NativeDiscovery(*(userStrategies + ownStrategies).toTypedArray())
            discovery.discover().also { found ->
                AppLog.log("VLC: ${if (found) "found at ${discovery.discoveredPath()}" else "not found"}")
            }
        }.onFailure { logError(it) }.getOrDefault(false).also { found ->
            problem = if (found) null else MacArch.vlcProblem()?.also { AppLog.log("VLC: $it") }
        }
    }

    /** Forgets that there was no VLC, for when it was installed since. One that was found stays the one in use. */
    @Synchronized
    fun lookAgain() {
        if (found == false) found = null
    }

    /** Why the VLC that is installed cannot be used, null if it is not installed or works. Known after [isInstalled]. */
    @Volatile
    var problem: String? = null
        private set

    // Kept so it is not garbage collected while VLC still calls it
    private var nativeLog: NativeLog? = null

    /** Null if LibVLC does not start. Starting it loads every VLC plugin, so only the player uses it */
    private fun start(): MediaPlayerFactory? =
        try {
            AppLog.log("VLC: starting")
            val settings = AppData.settings.value
            val playerOptions = buildList {
                addAll(VideoDecoding.factoryOptions)
                add("--sub-text-scale=${settings.subtitleScale.coerceIn(10, 500)}")
                if (settings.subtitleBackground) addAll(listOf("--freetype-background-opacity=160", "--freetype-background-color=0"))
            }
            MediaPlayerFactory("--no-video-title-show", "--network-caching=3000", "--no-metadata-network-access", *playerOptions.toTypedArray()).also { factory ->
                AppLog.log("VLC: started, version ${factory.application().version()}")
                // VLC's own warnings and errors end up in the log next to the app's
                nativeLog = factory.application().newLog().apply {
                    level = LogLevel.WARNING
                    // Warnings are frequent, after the first few only errors are kept so long sessions stay readable
                    var warnings = 0
                    addLogListener { level, module, _, _, _, _, _, message ->
                        if (level == LogLevel.ERROR || warnings++ < MAX_VLC_WARNINGS) AppLog.log("VLC $level [$module] $message")
                    }
                }
            }
        } catch (t: Throwable) {
            AppLog.log("VLC: could not start")
            logError(t)
            null
        }

    @Volatile
    private var started: Optional<MediaPlayerFactory>? = null

    /** Tried once with the VLC that was found, and again as long as there is none */
    val factory: MediaPlayerFactory?
        get() = (started ?: synchronized(this) {
            started ?: if (isInstalled) Optional.ofNullable(start()).also { started = it } else null
        })?.orElse(null)

    /** If [factory] was already created, reading it is then instant */
    val isStarted: Boolean get() = started != null

    val isAvailable: Boolean get() = factory != null

    private const val MAX_VLC_WARNINGS = 300
}

/**
 * Wraps a LibVLC media player that gives its pictures to Compose, so the video
 * can be drawn with regular Compose UI layered on top, on every desktop platform.
 */
class VlcEngine(
    factory: MediaPlayerFactory,
    /** Off for a trailer: it starts at normal speed and never louder than recorded, and what is changed is not kept */
    private val keepsSettings: Boolean = true,
) : RemoteHost {
    init {
        AppLog.log("Player: opening")
    }

    /** Only to be read while drawing: it changes with every picture, and what else reads it is made again each time */
    internal var picture by mutableStateOf<VideoPicture?>(null)
        private set
    /** If there is anything to show of the video yet */
    var hasPicture by mutableStateOf(false)
        private set
    var isPlaying by mutableStateOf(false)
        private set

    /** Stopped by the user or the app to go on later. Not while it opens, after it ended or while a TV plays */
    var isHeld by mutableStateOf(false)
        private set
    var isBuffering by mutableStateOf(true)
        private set
    var timeMs by mutableStateOf(0L)
        private set
    var lengthMs by mutableStateOf(0L)
        private set
    var volume by mutableStateOf(AppData.settings.value.playerVolume.let { if (keepsSettings) it else it.coerceIn(0, 100) })
        private set
    var rate by mutableStateOf(if (keepsSettings) AppData.settings.value.playerRate else 1f)
        private set
    var audioTracks by mutableStateOf(emptyList<Track>())
        private set
    var audioTrack by mutableStateOf(-1)
        private set
    var subtitleTracks by mutableStateOf(emptyList<Track>())
        private set
    var subtitleTrack by mutableStateOf(-1)
        private set
    var hasError by mutableStateOf(false)
        private set
    /**
     * Width divided by height of the picture as it should be shown, null until VLC knows it.
     * Not the stored pixel size: anamorphic videos have non-square pixels and streams are often padded (1920x1088).
     */
    var videoAspect by mutableStateOf<Float?>(null)
        private set
    /** VLC's name for the format of the picture, null until it is known */
    var videoCodec by mutableStateOf<String?>(null)
        private set
    /** Positive plays the audio later, used to line up audio taken from another source */
    var audioDelayMs by mutableStateOf(0L)
        private set
    /** Positive shows subtitles later */
    override var subtitleDelayMs by mutableStateOf(0L)
        private set
    var hasFinished by mutableStateOf(false)
        private set
    override var subtitleFile by mutableStateOf<File?>(null)
        private set
    /** The lines of the first subtitle while the app draws it, VLC then shows none. See [SubtitleRule] for when that is. */
    var ownLines by mutableStateOf<SubtitleCues?>(null)
        private set
    /** The track of the video [ownLines] are from, which stays the selected one, -1 when they are from a file */
    private var ownTrack = -1

    /** The TV that plays the video in place of this computer. Controls go to it, and the state above is its state. */
    var remote by mutableStateOf<RemotePlayer?>(null)
        private set
    /** VLC can go above the recorded volume, a TV has its own scale */
    val maxVolume: Int get() = if (remote != null) 100 else 200
    private var volumeHere = 100

    private val framePending = AtomicBoolean(false)
    @Volatile
    private var released = false

    /** If the colours of the open video may be made on the graphics chip, see [PictureShader] */
    @Volatile
    private var shades = false
    /** If the open video may come from the video chip, see [VideoDecoding] */
    @Volatile
    private var onChip = false
    /** Only counted by VLC's video thread, also the ones that are not drawn */
    @Volatile
    private var framesOfVideo = 0

    /** If the open video has more than 8 bits per colour, once a picture was decoded */
    @Volatile
    private var tenBit = false

    /** What was opened, only touched on the UI thread */
    private var url = ""
    private val audioSources = mutableListOf<Pair<String, Boolean>>()
    /** How long the video played, by its clock, without ever showing a picture */
    private var blankMs = 0L

    /**
     * Off while nothing shows the video (window minimized or app hidden). Every frame is uploaded to the GPU
     * and drawn, skipping that saves CPU and battery, audio keeps playing.
     */
    @Volatile
    var renderFrames = true

    /**
     * Counts the videos played. What VLC still says about the previous one while it is being replaced must not
     * reach the new one: its clock, its length, or the error that made the app move on.
     */
    private var requestedVideo = 0
    @Volatile
    private var openedVideo = 0

    /** Called when the user moves to another place in the video */
    var onSeek: ((Long) -> Unit)? = null

    /** When the player last said where it is, by [System.nanoTime]. It only does a few times a second. */
    var timeSeenAt = 0L
        private set

    /** Hears what is done with the video while it is watched together with others: if it should play, or the place to go to. True if they decide when. */
    var onSteer: ((play: Boolean?, seekMs: Long?) -> Boolean)? = null

    /** Does something that nobody asked for, like taking the video back from a TV, so it is not for the others */
    fun unsteered(block: () -> Unit) {
        val steer = onSteer
        onSteer = null
        try {
            block()
        } finally {
            onSteer = steer
        }
    }

    /** Asked first when someone plays or seeks, true if that was meant for something else, like a question over the video */
    var onControl: (() -> Boolean)? = null

    private val player: EmbeddedMediaPlayer = factory.mediaPlayers().newEmbeddedMediaPlayer()

    init {
        player.videoSurface().set(PictureSurface(::pictureFormat, ::show))
        AppLog.log("Player: video output ready")
        player.events().addMediaPlayerEventListener(object : MediaPlayerEventAdapter() {
            override fun playing(mediaPlayer: MediaPlayer) {
                ofVideo {
                    isPlaying = true
                    isHeld = false
                    isBuffering = false
                }
                // Opened after the TV took over, it was too early to pause it then
                if (remote != null) vlc { player.controls().setPause(true) }
                if (!aspectFromTrack) refreshAspect()
            }

            override fun paused(mediaPlayer: MediaPlayer) = ofVideo {
                isPlaying = false
                isHeld = true
            }

            override fun stopped(mediaPlayer: MediaPlayer) = ofVideo {
                isPlaying = false
                isHeld = false
            }

            override fun finished(mediaPlayer: MediaPlayer) = ofVideo {
                isPlaying = false
                isHeld = false
                hasFinished = true
            }

            override fun error(mediaPlayer: MediaPlayer) {
                AppLog.log("Player: VLC could not play this link")
                ofVideo { hasError = true }
            }
            override fun videoOutput(mediaPlayer: MediaPlayer, newCount: Int) = refreshAspect()
            override fun buffering(mediaPlayer: MediaPlayer, newCache: Float) = ofVideo { isBuffering = newCache < 100f }
            override fun timeChanged(mediaPlayer: MediaPlayer, newTime: Long) {
                val seenAt = System.nanoTime()
                ofVideo {
                    if (onChip && framesOfVideo == 0) {
                        blankMs += VideoDecoding.played(timeMs, newTime)
                        if (blankMs >= VideoDecoding.BLANK_MS) leaveChip()
                    }
                    timeMs = newTime
                    timeSeenAt = seenAt
                }
            }
            override fun lengthChanged(mediaPlayer: MediaPlayer, newLength: Long) = ofVideo { lengthMs = newLength }
            override fun elementaryStreamAdded(
                mediaPlayer: MediaPlayer,
                type: uk.co.caprica.vlcj.media.TrackType,
                id: Int,
            ) = refreshTracks()

            override fun elementaryStreamSelected(
                mediaPlayer: MediaPlayer,
                type: uk.co.caprica.vlcj.media.TrackType,
                id: Int,
            ) = refreshTracks()
        })
    }

    /** Never blocks on the UI thread, release() on the UI thread waits for VLC threads. The same goes for [show]. */
    private fun pictureFormat(chroma: String, codedWidth: Int, codedHeight: Int, source: SourceFormat?): PictureFormat {
        tenBit = (PlaneKind.of(chroma)?.bits ?: 8) > 8
        val planes = if (shades) source?.let { PictureFormat.planes(it) ?: PictureFormat.chipPlanes(it) }?.takeIf(PictureShader::takes) else null
        val format = planes ?: run {
            // Without the padding decoders add, VLC would stretch the picture over it. What it decoded on a chip it handles itself.
            val inMemory = source?.takeIf { PlaneKind.of(it.chroma) != null }
            val (width, height) = when {
                onChip -> VideoDecoding.frameSize(codedWidth, codedHeight)
                inMemory != null -> frameSize(inMemory.width, inMemory.height)
                else -> frameSize(codedWidth, codedHeight)
            }
            PictureFormat.rgb(width, height)
        }
        val (width, height) = source?.let { it.width to it.height } ?: (codedWidth to codedHeight)
        AppLog.log("Player: video is ${width}x$height ${source?.chroma.orEmpty()}, drawn from ${format.width}x${format.height} ${format.chroma}")
        // A first guess until the track info arrives
        if (height > 0) ui { if (videoAspect == null) videoAspect = width.toFloat() / height }
        return format
    }

    /** The last picture shown while paused, null while playing. Only used on VLC's video thread. */
    private var lastStill: Pair<PictureFormat, Long>? = null

    private fun show(next: VideoPicture): Boolean {
        framesOfVideo++
        // Drop frames instead of queueing them if the UI thread falls behind
        if (!renderFrames || framePending.get()) return false
        // A paused video comes again and again, a dozen times a second. Only what changed is drawn, like its subtitles
        val still = if (isPlaying) null else next.format to next.checksum()
        if (still != null && still == lastStill && hasPicture) return false
        lastStill = still
        framePending.set(true)
        next.finish()
        SwingUtilities.invokeLater {
            framePending.set(false)
            if (released) return@invokeLater next.close()
            val last = picture
            picture = next
            hasPicture = true
            last?.close()
        }
        return true
    }

    private fun ui(block: () -> Unit) = SwingUtilities.invokeLater(block)

    /** [ui] for what VLC says about a video, dropped if another one was asked for since, or while a TV plays it */
    private fun ofVideo(block: () -> Unit) {
        val video = openedVideo
        ui { if (remote == null && video == requestedVideo) block() }
    }

    /**
     * Runs a LibVLC call on vlcj's own thread, in order. Calls like play() or setTime() can wait until a
     * stalled stream's network read gives up, which froze the whole UI when made on the UI thread.
     */
    private fun vlc(block: () -> Unit) {
        if (released) return
        player.submit {
            if (released) return@submit
            try {
                block()
            } catch (t: Throwable) {
                logError(t)
            }
        }
    }

    /**
     * Frames are never shown larger than the biggest screen, so bigger videos (4K on a laptop) are scaled
     * down by VLC while it converts them anyway. Fewer pixels to copy and upload for every frame.
     */
    private fun frameSize(sourceWidth: Int, sourceHeight: Int): Pair<Int, Int> {
        val screen = runCatching {
            GraphicsEnvironment.getLocalGraphicsEnvironment().screenDevices.map { device ->
                val config = device.defaultConfiguration
                val bounds = config.bounds
                (bounds.width * config.defaultTransform.scaleX).toInt() to (bounds.height * config.defaultTransform.scaleY).toInt()
            }.maxByOrNull { (w, h) -> w.toLong() * h }?.let { (w, h) -> maxOf(w, h) to minOf(w, h) }
        }.getOrNull() ?: return sourceWidth to sourceHeight
        val scale = minOf(1.0, screen.first.toDouble() / sourceWidth, screen.second.toDouble() / sourceHeight)
        if (scale >= 1.0) return sourceWidth to sourceHeight
        // Even sizes keep VLC's chroma conversion happy
        fun scaled(value: Int) = ((value * scale).toInt() / 2 * 2).coerceAtLeast(2)
        return scaled(sourceWidth) to scaled(sourceHeight)
    }

    @Volatile
    private var aspectFromTrack = false

    /** The real display shape: pixel size corrected by the sample aspect ratio of the video track */
    private fun refreshAspect() {
        player.submit {
            val track = player.media().info()?.videoTracks()?.firstOrNull { it.width() > 0 && it.height() > 0 } ?: return@submit
            val sar = if (track.sampleAspectRatio() > 0 && track.sampleAspectRatioBase() > 0) {
                track.sampleAspectRatio().toFloat() / track.sampleAspectRatioBase()
            } else 1f
            val aspect = track.width() * sar / track.height()
            aspectFromTrack = true
            // VLC cannot turn a picture of the chip, no need to wait for one that never comes
            val turned = track.orientation() != VideoOrientation.TOP_LEFT
            // Known before the size of the picture is asked for
            if (VideoDecoding.neverOnChip(track.codecName())) onChip = false
            ofVideo {
                videoAspect = aspect
                videoCodec = track.codecName()?.trim()?.lowercase()
                if (turned && onChip) leaveChip()
            }
        }
    }

    /** How the decoding goes, null if nothing plays */
    internal suspend fun countPictures(): PictureCount? = suspendCancellableCoroutine { result ->
        if (released) return@suspendCancellableCoroutine result.resume(null)
        player.submit {
            if (!result.isActive) return@submit
            val count = if (released) null else runCatching {
                val info = player.media().info()
                val track = info?.videoTracks()?.firstOrNull { it.width() > 0 && it.height() > 0 }
                val counts = info?.statistics()
                if (track == null || counts == null) null else PictureCount(
                    track.width(), track.height(), tenBit, if (track.frameRateBase() > 0) track.frameRate().toDouble() / track.frameRateBase() else 0.0,
                    counts.picturesDisplayed(), counts.picturesLost(),
                )
            }.onFailure { logError(it) }.getOrNull()
            result.resume(count)
        }
    }

    private fun refreshTracks() {
        // Track queries are not allowed from the native callback thread
        player.submit {
            val audio = player.audio().trackDescriptions().map { Track(it.id(), it.description()) }
            val selectedAudio = player.audio().track()
            val pictures = player.media().info()?.textTracks().orEmpty().filter { it.codecName() in PICTURE_SUBTITLES }.map { it.id() }
            val subs = player.subpictures().trackDescriptions().map { Track(it.id(), it.description(), it.id() in pictures) }
            val selectedSub = player.subpictures().track()
            // VLC picks one by itself when it opens a video
            if (ownLines != null && selectedSub >= 0) player.subpictures().setTrack(-1)
            ui {
                audioTracks = audio
                audioTrack = selectedAudio
                subtitleTracks = subs
                subtitleTrack = if (ownLines != null) ownTrack else selectedSub
            }
        }
    }

    private fun reset(startMs: Long) {
        hasError = false
        hasFinished = false
        isPlaying = false
        isHeld = false
        isBuffering = true
        timeMs = startMs
        lengthMs = 0
        audioDelayMs = 0
        subtitleDelayMs = 0
        subtitleFile = null
        ownLines = null
        videoAspect = null
        videoCodec = null
        aspectFromTrack = false
        audioTracks = emptyList()
        subtitleTracks = emptyList()
        subtitleTrack = -1
    }

    override fun startRemote(player: RemotePlayer) {
        volumeHere = volume
        remote = player
        vlc { this.player.controls().setPause(true) }
        isPlaying = false
        isBuffering = true
    }

    override fun openRemote(startMs: Long) {
        // What VLC still says about the video it had open no longer counts, also once it plays here again
        requestedVideo++
        vlc { player.controls().stop() }
        reset(startMs)
    }

    override fun showRemote(state: RemoteState) {
        if (remote == null) return
        isPlaying = state.playing
        isBuffering = state.buffering
        timeMs = state.timeMs
        timeSeenAt = System.nanoTime()
        if (state.lengthMs > 0) lengthMs = state.lengthMs
        volume = state.volume
        hasFinished = state.finished
    }

    override fun stopRemote() {
        if (remote == null) return
        remote = null
        volume = volumeHere
        isPlaying = false
        isBuffering = false
    }

    fun play(url: String, startMs: Long = 0) {
        // Only the kind of link and its host, links often carry personal tokens
        AppLog.log("Player: playing ${runCatching { java.net.URI(url).let { "${it.scheme}://${it.host ?: ""}" } }.getOrDefault("?")} from ${startMs / 1000}s")
        val video = ++requestedVideo
        reset(startMs)
        this.url = url
        audioSources.clear()
        open(url, startMs, video, chip = VideoDecoding.wantsChip)
    }

    private fun open(url: String, startMs: Long, video: Int, chip: Boolean, tracks: List<String> = emptyList()) {
        val options = (if (chip) tracks + VideoDecoding.chipOptions(tenBit = VideoDecoding.canShade) else tracks).toMutableList()
        if (startMs > 0) options += ":start-time=${startMs / 1000.0}"
        blankMs = 0
        val volume = volume
        val rate = rateForNow ?: rate
        val shade = VideoDecoding.canShade
        vlc {
            onChip = chip
            shades = shade
            // Preparing closes the previous video, everything VLC says from then on is about this one
            player.media().prepare(url, *options.toTypedArray())
            framesOfVideo = 0
            openedVideo = video
            player.controls().play()
            player.audio().setVolume(volume)
            if (rate != 1f) player.controls().setRate(rate)
        }
    }

    /** The chip took the video but no picture came: the same video goes on from here without it */
    private fun leaveChip() {
        onChip = false
        val video = requestedVideo
        vlc {
            // Only sound, nothing is missing
            if (player.video().trackCount() <= 0) return@vlc
            ui {
                if (video != requestedVideo || remote != null || released) return@ui
                AppLog.log("Player: no picture from the video chip, decoding without it")
                val subtitle = subtitleFile
                val tracks = buildList {
                    if (audioTrack >= 0) add(":audio-track-id=$audioTrack")
                    if (subtitleTrack >= 0 && subtitle == null && ownLines == null) add(":sub-track-id=$subtitleTrack")
                }
                open(url, timeMs, ++requestedVideo, chip = false, tracks)
                audioSources.toList().forEach { (source, select) -> vlc { player.media().addSlave(MediaSlaveType.AUDIO, source, select) } }
                if (subtitle != null && ownLines == null) vlc { player.subpictures().setSubTitleFile(subtitle) }
                if (audioDelayMs != 0L) changeAudioDelay(audioDelayMs)
                if (subtitleDelayMs != 0L) changeSubtitleDelay(subtitleDelayMs)
                refreshTracks()
            }
        }
    }

    fun togglePause() {
        if (onControl?.invoke() == true) return
        if (onSteer?.invoke(!isPlaying, null) == true) return
        remote?.let { return it.setPaused(isPlaying) }
        if (hasFinished) {
            hasFinished = false
            onSeek?.invoke(0)
            vlc {
                player.controls().setTime(0)
                player.controls().play()
            }
        } else {
            vlc { player.controls().pause() }
        }
    }

    fun setPaused(paused: Boolean) {
        if (!paused && onControl?.invoke() == true) return
        if (onSteer?.invoke(!paused, null) == true) return
        remote?.let { return it.setPaused(paused) }
        vlc { player.controls().setPause(paused) }
    }

    fun seekTo(ms: Long) {
        if (onControl?.invoke() == true) return
        val clamped = if (lengthMs > 0) ms.coerceIn(0, lengthMs) else ms.coerceAtLeast(0)
        if (onSteer?.invoke(null, clamped) == true) return
        timeMs = clamped
        timeSeenAt = System.nanoTime()
        onSeek?.invoke(clamped)
        remote?.let { return it.seekTo(clamped) }
        vlc { player.controls().setTime(clamped) }
    }

    fun skip(ms: Long) = seekTo(timeMs + ms)

    fun changeVolume(value: Int) {
        remote?.let {
            volume = value.coerceIn(0, maxVolume)
            return it.changeVolume(volume)
        }
        volume = value.coerceIn(0, 200)
        val volume = volume
        vlc { player.audio().setVolume(volume) }
        // Muting is for now, the next launch starts with sound
        if (volume > 0 && keepsSettings) AppData.updateSettings { it.copy(playerVolume = volume) }
    }

    /** Plays at a [fraction] of the volume for now, the volume itself and the saved one stay */
    fun fadeTo(fraction: Float) {
        // A TV gets no fade, its volume is its own and would stay low
        if (remote != null) return
        val faded = (volume * fraction).toInt()
        vlc { player.audio().setVolume(faded) }
    }

    private var nightMode = false

    /** Evens out loud and quiet sound, see [NightMode]. VLC does it here, a TV plays the sound as it is. */
    fun changeNightMode(on: Boolean) {
        if (on == nightMode) return
        nightMode = on
        vlc { NightMode.set(player, on) }
    }

    fun toggleMute() {
        remote?.let { return it.toggleMute() }
        changeVolume(if (volume == 0) 100 else 0)
    }

    fun changeRate(value: Float) {
        rate = value
        vlc { player.controls().setRate(value) }
        AppData.updateSettings { it.copy(playerRate = value) }
    }

    private var rateForNow: Float? = null

    /** Plays at [speed] for now, to stay together with others. Null goes back to the chosen one, which stays what it is. */
    fun playAt(speed: Float?) {
        rateForNow = speed
        if (remote != null) return
        val now = speed ?: rate
        vlc { player.controls().setRate(now) }
    }

    fun selectAudio(id: Int) {
        vlc { player.audio().setTrack(id) }
        refreshTracks()
    }

    /**
     * Adds the audio of another stream or file to the current video, VLC reads it next to the video.
     * The other stream is downloaded in full, only its audio is used.
     */
    fun addAudioSource(url: String, select: Boolean) {
        audioSources += url to select
        vlc { player.media().addSlave(MediaSlaveType.AUDIO, url, select) }
        refreshTracks()
    }

    fun changeAudioDelay(ms: Long) {
        audioDelayMs = ms
        vlc { player.audio().setDelay(ms * 1000) }
    }

    fun changeSubtitleDelay(ms: Long) {
        subtitleDelayMs = ms
        vlc { player.subpictures().setDelay(ms * 1000) }
    }

    fun selectSubtitle(id: Int) {
        subtitleFile = null
        ownLines = null
        vlc { player.subpictures().setTrack(id) }
        refreshTracks()
    }

    /** The app draws [lines] in place of [track] of the video, which has the same text. Nothing if another one was picked since. */
    fun showLines(track: Int, lines: SubtitleCues) {
        if (released || track < 0 || subtitleFile != null || subtitleTrack != track) return
        ownTrack = track
        ownLines = lines
        refreshTracks()
    }

    suspend fun addSubtitleFile(file: File): Boolean {
        val lines = SubtitleRule.linesOf(file)
        if (lines != null) {
            if (released) return false
            ownTrack = -1
            ownLines = lines
            subtitleFile = file
            refreshTracks()
            return true
        }
        val before = ownLines
        ownLines = null
        // The TV gets it from the file, VLC may have no video open to add it to
        val added = addSubtitleHere(file) || remote != null
        if (added) subtitleFile = file else ownLines = before
        return added
    }

    private suspend fun addSubtitleHere(file: File): Boolean = suspendCancellableCoroutine { result ->
        if (released) {
            result.resume(false)
            return@suspendCancellableCoroutine
        }
        player.submit {
            if (!result.isActive) return@submit
            val added = !released && runCatching { player.subpictures().setSubTitleFile(file) }
                .onFailure { logError(it) }.getOrDefault(false)
            if (added) refreshTracks()
            result.resume(added)
        }
    }

    fun stop() {
        remote?.let {
            it.stopMedia()
            return openRemote(0)
        }
        vlc { player.controls().stop() }
    }

    fun release() {
        if (released) return
        released = true
        hasPicture = false
        picture?.close()
        picture = null
        // Releasing blocks until LibVLC is done, keep that off the UI thread
        Thread {
            player.controls().stop()
            player.release()
        }.start()
    }
}
