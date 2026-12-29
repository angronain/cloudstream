package com.lagradost.cloudstream4.desktop.data

import com.fasterxml.jackson.annotation.JsonIgnore
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream4.desktop.subtitles.words.SavedWord
import com.lagradost.cloudstream4.theme.CloudStreamPrimaryColor
import com.lagradost.cloudstream4.theme.CloudStreamThemeMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import java.io.File

data class RepositoryEntry(
    val name: String,
    val url: String,
    val iconUrl: String? = null,
)

data class InstalledPlugin(
    val internalName: String,
    val name: String,
    val repositoryUrl: String,
    val version: Int,
    val filePath: String,
    val iconUrl: String? = null,
    /** If the extension was converted from an Android-only .cs3 file */
    val convertedFromDex: Boolean = false,
    /** [com.lagradost.cloudstream4.desktop.plugins.DexConverter.VERSION] used for the conversion */
    val converterVersion: Int = 0,
)

/** Something the user saved or watched, enough to open the result page again. */
data class MediaEntry(
    val name: String,
    val url: String,
    val apiName: String,
    val posterUrl: String? = null,
    val type: TvType? = null,
    val posterHeaders: Map<String, String>? = null,
    /** The year a movie came out or a show started, and its ids, as the extension gives them: subtitles are searched with them */
    val year: Int? = null,
    val imdbId: String? = null,
    val tmdbId: Int? = null,
)

fun SearchResponse.toMediaEntry() = MediaEntry(name, url, apiName, posterUrl, type, posterHeaders)

data class WatchProgress(
    val media: MediaEntry,
    val episodeName: String? = null,
    val episodeData: String? = null,
    val season: Int? = null,
    val episode: Int? = null,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val updatedAt: Long = System.currentTimeMillis(),
    /** Source of the last watched episode, preferred for the next episodes of the show */
    val source: SavedSource? = null,
)

/** The link that was playing, so resuming starts on the same source without searching for links again */
data class SavedSource(
    val source: String,
    val name: String,
    val url: String,
    val referer: String = "",
    val quality: Int = 0,
    val type: ExtractorLinkType = ExtractorLinkType.VIDEO,
    val headers: Map<String, String> = emptyMap(),
    /** The extension it is from when that is not the title's own, which had no link that worked */
    val extension: String? = null,
) {
    /** If [link] is the same source and quality, possibly with a fresh url */
    fun matches(link: ExtractorLink): Boolean = link.source == source && link.name == name && link.quality == quality

    suspend fun toLink(): ExtractorLink = newExtractorLink(source, name, url, type) {
        referer = this@SavedSource.referer
        quality = this@SavedSource.quality
        headers = this@SavedSource.headers
    }

    companion object {
        fun from(link: ExtractorLink) =
            SavedSource(link.source, link.name, link.url, link.referer, link.quality, link.type, link.headers)
    }
}

data class Position(
    val positionMs: Long,
    val durationMs: Long,
    val source: SavedSource? = null,
    val updatedAt: Long = System.currentTimeMillis(),
    /** The title this is an episode of, null when it was saved before this was kept. Phones only take what they can place for sure. */
    val mediaUrl: String? = null,
    /** Where the intro ended, only when that is just before the place: going on a little earlier must not play it again */
    val introEndMs: Long? = null,
) {
    val fraction: Float get() = if (durationMs <= 0) 0f else (positionMs.toFloat() / durationMs).coerceIn(0f, 1f)

    @get:JsonIgnore
    val isFinished: Boolean get() = fraction >= 0.95f

    /** Finished or long untouched sources are dropped, their links have expired anyway and they only take up space */
    fun withoutStaleSource(now: Long = System.currentTimeMillis()): Position =
        if (source != null && (isFinished || now - updatedAt > SOURCE_MAX_AGE_MS)) copy(source = null) else this

    companion object {
        const val SOURCE_MAX_AGE_MS = 120L * 24 * 60 * 60 * 1000
    }
}

/** A quick opinion of a title: not for me, liked or loved */
enum class Thumb { Down, Up, Love }

/** The user's opinion of a title, on Letterboxd's scale so ratings carry over both ways */
data class Rating(
    val media: MediaEntry,
    /** 0.5 to 5 in half steps, null if only liked */
    val stars: Float? = null,
    val liked: Boolean = false,
    val year: Int? = null,
    val updatedAt: Long = System.currentTimeMillis(),
    val thumb: Thumb? = null,
) {
    /** The thumb, titles liked before there were thumbs have only [liked] */
    @get:JsonIgnore
    val opinion: Thumb? get() = thumb ?: if (liked) Thumb.Up else null

    /** [liked] is kept up to date for older versions of the app that sync with this one */
    fun with(thumb: Thumb?) = copy(thumb = thumb, liked = thumb == Thumb.Up || thumb == Thumb.Love)
}

/** A rating from another service, only used to find recommendations */
data class ImportedRating(
    val name: String,
    val year: Int? = null,
    /** 0.5 to 5, null if only watched or liked */
    val stars: Float? = null,
    val liked: Boolean = false,
    val source: String = "Letterboxd",
    /** Letterboxd films are all movies, Trakt says which */
    val movie: Boolean? = true,
    /** When it was rated, liked or watched, null if the service did not say */
    val date: Long? = null,
) {
    @get:JsonIgnore
    val key: String get() = "${name.lowercase()}|${year ?: ""}"
}

enum class PlayerKind { Internal, External }

/** Which videos show pictures over the seek bar */
enum class SeekPreviewMode { Off, Downloads, Always }

/** When videos smaller than their place on the screen are drawn sharper, see SharpPicture */
enum class SharpMode {
    Off,
    /** Not on battery, where it takes more than half a watt, and not while pictures are late because of it */
    Automatic,
    Always;

    companion object {
        /** On for the Macs with Apple Silicon, which do it with ease. Others are not measured, their owners can turn it on. */
        val default: SharpMode get() = if (AppDirs.os == OperatingSystem.MacOS && System.getProperty("os.arch") == "aarch64") Automatic else Off
    }
}

/** The lists bookmarks are sorted into, like in the Android app */
enum class WatchList(private val english: String) {
    Watching("Watching"),
    PlanToWatch("Plan to watch"),
    Completed("Completed"),
    OnHold("On hold"),
    Dropped("Dropped");

    val title: String get() = tr(english)
}

/** A source choice meaning every extension is searched */
const val ALL_SOURCES = "*"

/** A show's subtitle preference when the user turned them off */
const val SUBTITLES_OFF = "off"

data class Settings(
    val theme: CloudStreamThemeMode = CloudStreamThemeMode.Dark,
    val primaryColor: CloudStreamPrimaryColor = CloudStreamPrimaryColor.NORMAL,
    val player: PlayerKind = PlayerKind.Internal,
    /** Full path or command of the external player, empty means auto detect VLC/mpv */
    val externalPlayer: String = "",
    /** Route raw.githubusercontent.com through jsDelivr, useful where GitHub is blocked */
    val jsdelivrProxy: Boolean = false,
    /** Where the app looks up site names, a DNS over HTTPS service gets around sites blocked by the internet provider */
    val dns: DnsProvider = DnsProvider.System,
    /** Holds videos and downloads back while the internet is not reached through a VPN */
    val vpnOnly: Boolean = false,
    /** The provider shown on the home page */
    val homeProvider: String? = null,
    val seekSeconds: Int = 10,
    /** Small pictures of the video over the seek bar. A stream sends its index once and then one frame per picture. */
    val seekPreviews: SeekPreviewMode = SeekPreviewMode.Always,
    /** Sources above this height are only played when nothing else works, 0 is no limit */
    val maxQuality: Int = 0,
    /** Goes on a few seconds earlier after a break, more after a longer one */
    val rewindAfterBreak: Boolean = true,
    /** Asks before the next episode when several started by themselves and nobody seems to be there */
    val askStillWatching: Boolean = true,
    /** When no link of an extension works, goes on with the same title from another one */
    val otherExtensions: Boolean = true,
    /** Loads videos and downloads over a few connections at once, for hosts that give each one only so much speed */
    val severalConnections: Boolean = true,
    /** Goes on loading a paused video, see LoadedParts */
    val loadWhilePaused: Boolean = true,
    /** How many gigabytes of the disk that may take for as long as the video is open, 0 only uses memory */
    val loadedDiskGb: Int = 5,
    /** Empty means ~/Downloads/CloudStream */
    val downloadDirectory: String = "",
    /** How many of the next episodes are kept downloaded, for the shows where that is turned on */
    val autoDownloadCount: Int = 2,
    /** Deletes automatic downloads once they were watched */
    val deleteWatchedDownloads: Boolean = false,
    val checkForUpdates: Boolean = true,
    /** Download updates in the background and install them on restart or quit */
    val autoUpdate: Boolean = true,
    /** Language code of the app, empty follows the system */
    val language: String = "",
    /** Player volume and speed, kept between episodes and launches */
    val playerVolume: Int = 100,
    val playerRate: Float = 1f,
    /** Loud scenes quieter and voices easier to hear */
    val nightMode: Boolean = false,
    /** Decodes on the video chip of a Mac, see VideoDecoding. Other systems let VLC pick. */
    val hardwareDecoding: Boolean = true,
    /** Draws 720p and 1080p sharper on a larger screen, on the graphics chip */
    val sharpPicture: SharpMode = SharpMode.default,
    /** Subtitle text size in percent */
    val subtitleScale: Int = 100,
    /** A dark box behind subtitles, easier to read on bright scenes */
    val subtitleBackground: Boolean = false,
    /** A soft shadow around subtitles in place of a line, without the box. Only where the app draws them */
    val subtitleShadow: Boolean = false,
    /** Below the picture of a wide film where the screen is black, if there is room */
    val subtitlesInBar: Boolean = false,
    /** Draws subtitles at the resolution of the screen, off leaves all of them to VLC. See SubtitleRule. */
    val appSubtitles: Boolean = true,
    /** Turns on subtitles in [subtitleLanguage] when a video starts */
    val autoSubtitles: Boolean = true,
    /** Language code of the subtitles picked automatically, empty follows the app language */
    val subtitleLanguage: String = "",
    /** Language code of a second subtitle shown at the same time, for learning a language, empty is off */
    val secondSubtitleLanguage: String = "",
    /** Translates subtitles on this computer when there are none in the wanted language */
    val translateSubtitles: Boolean = false,
    /** A click on a word of a subtitle shows what it means, once a dictionary was downloaded */
    val wordLookup: Boolean = true,
    /** Writes over Chinese subtitles how they are said, once a dictionary was downloaded */
    val pinyin: Boolean = false,
    /** Lines up subtitles from another release with the video's speech */
    val autoSyncSubtitles: Boolean = true,
    /** Checks the shows in the history for new episodes once a day */
    val newEpisodeChecks: Boolean = true,
    /** A system notification when a check finds new episodes */
    val episodeAlerts: Boolean = true,
    /** A home row of when the next episodes of the user's shows come out, from TMDB */
    val upcomingEpisodes: Boolean = true,
    /** A home row of titles like the ones the user rated, liked or watched, found on TMDB */
    val recommendations: Boolean = true,
    /** The extension recommendations open on, null is the Home source */
    val recommendationProvider: String? = null,
    /** Shows the year in numbers on Home, once, in December and January */
    val yearlyRecap: Boolean = true,
    /** The extension actor pages open titles on, null is the same as recommendations, [ALL_SOURCES] searches them all */
    val personProvider: String? = null,
    /** A folder shared between computers (iCloud Drive, Dropbox...) to sync the library through, empty is off */
    val syncFolder: String = "",
    /** Listens on the home network for the phones and TVs that were paired, to sync the library with their CloudStream app */
    val phoneSync: Boolean = false,
    /** What others are shown when watching together, empty is "Somebody" */
    val togetherName: String = "",
    /** The user's own relay for watching together with people elsewhere, with its key, see the folder relay. Empty is at home only. */
    val togetherRelay: String = "",
    /** Those phones can see and steer what plays here, and open titles, while they are at home. Only with [phoneSync] */
    val phoneRemote: Boolean = true,
    /** Shows what is playing on the Discord profile */
    val discordPresence: Boolean = false,
    /** Another Discord application to show instead of CloudStream's, from discord.com/developers/applications */
    val discordApplicationId: String = "",
    /** Marks what is watched in the player as watched on Trakt */
    val traktScrobble: Boolean = true,
    /** Skips intros and recaps without asking, once each */
    val autoSkipIntros: Boolean = false,
    /** The user's client on AniList, from anilist.co/settings/developer, signing in needs one */
    val aniListClientId: String = "",
    /** Updates the progress on AniList when an episode was watched */
    val aniListProgress: Boolean = true,
)

/** The settings that are a matter of taste or belong to someone's accounts, each profile has its own. All others are shared */
data class ProfileSettings(
    val homeProvider: String? = null,
    val recommendationProvider: String? = null,
    val personProvider: String? = null,
    val nightMode: Boolean = false,
    val autoSubtitles: Boolean = true,
    val subtitleLanguage: String = "",
    val secondSubtitleLanguage: String = "",
    val translateSubtitles: Boolean = false,
    val wordLookup: Boolean = true,
    val autoSkipIntros: Boolean = false,
    val newEpisodeChecks: Boolean = true,
    val episodeAlerts: Boolean = true,
    val upcomingEpisodes: Boolean = true,
    val recommendations: Boolean = true,
    val yearlyRecap: Boolean = true,
    val discordPresence: Boolean = false,
    val traktScrobble: Boolean = true,
    val aniListProgress: Boolean = true,
    val pinyin: Boolean = false,
)

fun Settings.ofProfile() = ProfileSettings(
    homeProvider, recommendationProvider, personProvider, nightMode, autoSubtitles, subtitleLanguage, secondSubtitleLanguage, translateSubtitles, wordLookup, autoSkipIntros,
    newEpisodeChecks, episodeAlerts, upcomingEpisodes, recommendations, yearlyRecap, discordPresence, traktScrobble, aniListProgress, pinyin,
)

/** The shared settings of [this] with those of a profile */
fun Settings.with(own: ProfileSettings) = copy(
    homeProvider = own.homeProvider, recommendationProvider = own.recommendationProvider, personProvider = own.personProvider,
    nightMode = own.nightMode, autoSubtitles = own.autoSubtitles, subtitleLanguage = own.subtitleLanguage,
    secondSubtitleLanguage = own.secondSubtitleLanguage, translateSubtitles = own.translateSubtitles, autoSkipIntros = own.autoSkipIntros, newEpisodeChecks = own.newEpisodeChecks,
    episodeAlerts = own.episodeAlerts, upcomingEpisodes = own.upcomingEpisodes, recommendations = own.recommendations, yearlyRecap = own.yearlyRecap,
    discordPresence = own.discordPresence, traktScrobble = own.traktScrobble, aniListProgress = own.aniListProgress,
    wordLookup = own.wordLookup, pinyin = own.pinyin,
)

/** Episodes of a show at the last check, and how many appeared since the user last watched it */
data class EpisodeCheck(
    val count: Int,
    val newCount: Int = 0,
    val checkedAt: Long = System.currentTimeMillis(),
    /** The highest count seen, up to which the user was notified. Null in checks from before there were notifications */
    val alertedCount: Int? = null,
    /** The dub the episodes were counted in */
    val dub: String? = null,
)

/** What one computer writes to the sync folder */
data class SyncSnapshot(
    val device: String,
    val deviceName: String,
    val savedAt: Long,
    val bookmarks: List<MediaEntry> = emptyList(),
    val watchLists: Map<String, WatchList> = emptyMap(),
    val ratings: Map<String, Rating> = emptyMap(),
    val history: List<WatchProgress> = emptyList(),
    val positions: Map<String, Position> = emptyMap(),
    val importedRatings: Map<String, ImportedRating> = emptyMap(),
    val dismissedRecommendations: Set<String> = emptySet(),
    val changes: Map<String, Long> = emptyMap(),
    val watchLog: WatchLog = WatchLog(),
    val ownLists: OwnLists = OwnLists(),
    val savedWords: Map<String, SavedWord> = emptyMap(),
)

/**
 * Persistent app state for the desktop app. Each collection is exposed as a [StateFlow]
 * so the UI updates as soon as anything changes.
 *
 * Settings, repositories and extensions are shared, everything else is the active profile's and changes when that does.
 * Work that goes on for a while takes [library] once and uses that, so it stays with the profile it was started for.
 */
object AppData {
    internal val store = AppStore(AppDirs.dataDir, SecretStores::forApp, SecretStores.isInstalledApp)

    /** Everything of the active profile */
    val library: ProfileData get() = store.active

    /** The same as it changes */
    val libraries: Flow<ProfileData> get() = store.activeFlow

    private fun <T> ofActive(flow: (ProfileData) -> StateFlow<T>): StateFlow<T> = ActiveFlow(store, flow)

    val settings: StateFlow<Settings> = ofActive { it.settings }
    val repositories: StateFlow<List<RepositoryEntry>> get() = store.repositories
    val plugins: StateFlow<List<InstalledPlugin>> get() = store.plugins
    val bookmarks: StateFlow<List<MediaEntry>> = ofActive { it.bookmarks }
    val history: StateFlow<List<WatchProgress>> = ofActive { it.history }
    /** The list of each bookmark, by url, bookmarks without one are in [WatchList.PlanToWatch] */
    val watchLists: StateFlow<Map<String, WatchList>> = ofActive { it.watchLists }
    /** The lists the person made */
    val ownLists: StateFlow<OwnLists> = ofActive { it.ownLists }
    /** Playback position per episode/movie data string, used to resume and show watched bars */
    val positions: StateFlow<Map<String, Position>> = ofActive { it.positions }
    /** Episode counts per show url, filled by the new episode checks */
    val episodeChecks: StateFlow<Map<String, EpisodeCheck>> = ofActive { it.episodeChecks }
    /** Ratings and likes by url */
    val ratings: StateFlow<Map<String, Rating>> = ofActive { it.ratings }
    /** Ratings imported from Letterboxd or Trakt, by [ImportedRating.key] */
    val importedRatings: StateFlow<Map<String, ImportedRating>> = ofActive { it.importedRatings }
    /** TMDB ids of recommendations the user is not interested in, "movie:1" or "tv:1" */
    val dismissedRecommendations: StateFlow<Set<String>> = ofActive { it.dismissedRecommendations }
    /** What was watched when, for the statistics */
    val watchLog: StateFlow<WatchLog> = ofActive { it.watchLog }
    /** Words to remember, by [SavedWord.key] */
    val savedWords: StateFlow<Map<String, SavedWord>> = ofActive { it.savedWords }

    fun updateSettings(transform: (Settings) -> Settings) = library.updateSettings(transform)

    fun addRepository(repo: RepositoryEntry) = store.addRepository(repo)
    fun removeRepository(url: String) = store.removeRepository(url)
    fun putPlugin(plugin: InstalledPlugin) = store.putPlugin(plugin)
    fun removePlugin(filePath: String) = store.removePlugin(filePath)

    fun isBookmarked(url: String) = library.isBookmarked(url)
    fun toggleBookmark(entry: MediaEntry) = library.toggleBookmark(entry)
    fun watchList(url: String): WatchList? = library.watchList(url)
    fun setWatchList(entry: MediaEntry, list: WatchList) = library.setWatchList(entry, list)

    fun showSource(mediaUrl: String): SavedSource? = library.showSource(mediaUrl)
    fun saveProgress(progress: WatchProgress, source: SavedSource? = null) = library.saveProgress(progress, source)
    fun markWatched(episodeData: String, durationMs: Long, mediaUrl: String? = null) = library.markWatched(episodeData, durationMs, mediaUrl)
    fun removeHistory(url: String) = library.removeHistory(url)
    fun clearHistory() = library.clearHistory()

    fun subtitlePreference(mediaUrl: String): String? = library.subtitlePreference(mediaUrl)
    fun secondSubtitlePreference(mediaUrl: String): String? = library.secondSubtitlePreference(mediaUrl)
    fun setSecondSubtitlePreference(mediaUrl: String, language: String) = library.setSecondSubtitlePreference(mediaUrl, language)
    fun setSubtitlePreference(mediaUrl: String, language: String) = library.setSubtitlePreference(mediaUrl, language)
    fun audioPreference(mediaUrl: String): String? = library.audioPreference(mediaUrl)
    fun setAudioPreference(mediaUrl: String, description: String) = library.setAudioPreference(mediaUrl, description)

    fun clearNewEpisodes(url: String) = library.clearNewEpisodes(url)

    fun rate(entry: MediaEntry, stars: Float?, year: Int? = null) = library.rate(entry, stars, year)
    fun setThumb(entry: MediaEntry, thumb: Thumb?, year: Int? = null) = library.setThumb(entry, thumb, year)
    fun importRatings(ratings: List<ImportedRating>) = library.importRatings(ratings)
    fun clearImportedRatings(source: String) = library.clearImportedRatings(source)
    fun dismissRecommendation(id: String) = library.dismissRecommendation(id)

    fun exportBackup(file: File) = store.exportBackup(file)
    fun restoreBackup(file: File): Int = store.restoreBackup(file)

    /** Changes whenever a subtitle site account is added or removed, for the settings screen */
    val subtitleAccountsChanged: StateFlow<Int> get() = store.subtitleAccountsChanged

    /** Waits until the passwords and tokens are loaded, which starts with the app */
    suspend fun accountsReady() = store.accountsReady()

    /** Finishes saving accounts, called when the app quits, before the files are written */
    fun finishAccountWrites() = store.finishAccountWrites()

    /** Signed in subtitle site accounts by site name, shared by all profiles, kept out of backups and sync */
    val subtitleAccounts: Map<String, SubtitleAccount> get() = store.subtitleAccounts
    fun setSubtitleAccount(site: String, account: SubtitleAccount?) = store.setSubtitleAccount(site, account)

    /** This computer, so it can tell its own sync file from the others' */
    val deviceId: String get() = store.deviceId

    /** The library of the profile [profileId], to send to another device. Empty for a profile that does not exist */
    fun syncSnapshot(deviceName: String, profileId: String = Profiles.active.value.id): SyncSnapshot =
        store.data(profileId)?.syncSnapshot(deviceId, deviceName) ?: SyncSnapshot(deviceId, deviceName, System.currentTimeMillis())

    /** Takes what changed on another computer: for each title, whichever side changed it last wins. Nothing happens for a profile that does not exist */
    fun mergeSync(remote: SyncSnapshot, profileId: String = Profiles.active.value.id) {
        store.data(profileId)?.mergeSync(remote)
    }
}
