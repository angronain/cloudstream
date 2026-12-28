package com.lagradost.cloudstream4.desktop.data

import com.fasterxml.jackson.databind.JsonNode
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream3.mvvm.logError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** The signed in AniList account. Tokens last a year and cannot be renewed, the user signs in again then. */
data class AniListAccount(
    // Empty until it is loaded from the system's store
    val accessToken: String = "",
    val expiresAt: Long = 0,
    val userId: Int = 0,
    val username: String = "",
)

sealed interface AniListState {
    data object SignedOut : AniListState
    data object SigningIn : AniListState
    data class SignedIn(val username: String) : AniListState
    data class Failed(val message: String) : AniListState
}

/**
 * AniList (anilist.co): keeps the progress of the anime watched in the player there, sends lists and ratings and
 * takes AniList's ratings for the recommendations. What it changes is decided in [AniListRules].
 */
object AniList {
    /** An episode is watched from here, the rest is credits */
    const val WATCHED_FRACTION = 0.9f

    /** The app's own client on AniList, public like any client ID. One entered in Settings goes before it */
    private const val DEFAULT_CLIENT_ID = "61154"

    val clientId: String get() = AppData.settings.value.aniListClientId.trim().ifEmpty { DEFAULT_CLIENT_ID }

    /** Of the active profile, each is signed in on its own */
    val state: StateFlow<AniListState> = ActiveFlow(AppData.store) { it.aniList.state }
    val message: StateFlow<String?> = ActiveFlow(AppData.store) { it.aniList.message }

    fun signIn(pasted: String) = AppData.library.aniList.signIn(pasted)
    fun signOut() = AppData.library.aniList.signOut()
    fun syncLibrary() = AppData.library.aniList.syncLibrary()

    /** One request at a time for all profiles, AniList counts them together */
    internal val requests = Mutex()

    /** Ids the extensions gave for the user's anime, by url, since the Library only keeps names. Only while someone is signed in. */
    internal val idStore by lazy { JsonFileStore(File(AppDirs.dataDir, "anilist.json")) }

    private fun anyoneSignedIn() = AppData.store.all.any { it.aniListAccount != null }

    fun remember(url: String, ids: TitleIds) {
        if (ids.anilist == null && ids.mal == null || !anyoneSignedIn()) return
        idStore.set(url, ids)
    }

    internal fun forgetIds() {
        if (!anyoneSignedIn()) idStore.clear()
    }
}

/** The AniList account of one profile. What it still sends when the profile changes goes to that same account */
class AniListSession internal constructor(private val data: ProfileData) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var signInJob: Job? = null
    private var syncJob: Job? = null

    private val _state = MutableStateFlow(
        data.aniListAccount?.let { if (it.expiresAt > System.currentTimeMillis()) AniListState.SignedIn(it.username) else expired() } ?: AniListState.SignedOut
    )
    val state: StateFlow<AniListState> = _state.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    private fun expired() = AniListState.Failed(tr("AniList no longer accepts the sign in, sign in again"))

    /** Signs in with the token AniList showed after the user allowed the app */
    fun signIn(pasted: String) {
        signInJob?.cancel()
        val token = AniListRules.token(pasted)
        if (token == null) {
            _state.value = AniListState.Failed(tr("This is not an AniList token, copy all of the text AniList shows"))
            return
        }
        _state.value = AniListState.SigningIn
        signInJob = scope.launch {
            try {
                val viewer = request(AniListRules.viewer(), token).path("Viewer")
                val name = viewer.path("name").asText()
                val expiresAt = AniListRules.expiresAt(token) ?: (System.currentTimeMillis() + 365L * 24 * 60 * 60 * 1000)
                data.aniListAccount = AniListAccount(token, expiresAt, viewer.path("id").asInt(), name)
                _message.value = null
                _state.value = AniListState.SignedIn(name)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                logError(t)
                _state.value = AniListState.Failed(if (t is TokenRefused) tr("AniList did not accept this token") else tr("Could not sign in"))
            }
        }
    }

    fun signOut() {
        signInJob?.cancel()
        syncJob?.cancel()
        data.aniListAccount = null
        AniList.forgetIds()
        _message.value = null
        _state.value = AniListState.SignedOut
    }

    private class TokenRefused : Exception("AniList refused the token")

    /** The account, null if there is none or its token ran out */
    private suspend fun account(): AniListAccount? {
        data.accountsReady()
        val account = data.aniListAccount
        // The system's store did not give the token, Settings then offers to sign in again
        if (account == null && _state.value is AniListState.SignedIn) _state.value = AniListState.SignedOut
        if (account == null || account.accessToken.isEmpty()) return null
        if (account.expiresAt > System.currentTimeMillis()) return account
        dropAccount()
        return null
    }

    private fun dropAccount() {
        data.aniListAccount = null
        _state.value = expired()
    }

    /** One request at a time: AniList allows few a minute, and when it says to wait the others have to wait too */
    private suspend fun request(body: Map<String, Any>, token: String?): JsonNode = AniList.requests.withLock {
        repeat(MAX_TRIES) {
            val response = app.post(
                HOST, json = body,
                headers = mapOf("Accept" to "application/json") + (token?.let { mapOf("Authorization" to "Bearer $it") } ?: emptyMap()),
            )
            if (response.code == 429) {
                delay(AniListRules.retryAfterMs(response.headers["Retry-After"]))
                return@repeat
            }
            delay(PAUSE_MS)
            val root = runCatching { mapper.readTree(response.text) }.getOrNull()
            val error = root?.path("errors")?.firstOrNull()?.path("message")?.textValue()
            if (token != null && AniListRules.refusesToken(response.code, error)) throw TokenRefused()
            // A title AniList does not have
            if (response.code == 404) return@withLock mapper.createObjectNode()
            if (!response.isSuccessful || error != null) error("AniList: ${response.code} ${error.orEmpty()}")
            return@withLock root?.path("data") ?: mapper.createObjectNode()
        }
        error("AniList: too many requests")
    }

    /** A request for the signed in user, who has to sign in again once AniList refuses the token */
    private suspend fun request(body: Map<String, Any>, account: AniListAccount): JsonNode = try {
        request(body, account.accessToken)
    } catch (t: TokenRefused) {
        // Not if they signed in again meanwhile
        if (data.aniListAccount?.accessToken == account.accessToken) dropAccount()
        throw t
    }

    // Which anime a page is

    private fun idsOf(url: String): TitleIds? = KnownTitles.of(url) ?: AniList.idStore.get<TitleIds>(url)

    private fun TitleIds?.known() = this?.anilist != null || this?.mal != null

    private fun isAnime(media: MediaEntry) = media.type.isAnime() || idsOf(media.url).known()

    /** Titles found by name, by url and season, so each is only searched once */
    private val found = ConcurrentHashMap<String, Int>()

    /** The anime with what the user has on AniList now, null when it is not sure which one it is */
    private suspend fun find(media: MediaEntry, season: Int?, year: Int?, account: AniListAccount): AniListMedia? {
        val ids = idsOf(media.url)
        val key = "${media.url}|$season"
        val id = ids?.anilist?.takeIf { ids.animeIdsFit(season) } ?: found[key]
        val mal = ids?.mal?.takeIf { ids.animeIdsFit(season) }
        if (id != null || mal != null) {
            return AniListRules.readMedia(request(AniListRules.media(id, mal, signedIn = true), account).path("Media"))
        }
        val results = request(AniListRules.search(media.name, signedIn = true), account).path("Page").path("media").mapNotNull(AniListRules::readMedia)
        return AniListRules.match(results, media.name, ids?.year ?: year, season, media.type == TvType.AnimeMovie)?.also { found[key] = it.id }
    }

    private suspend fun save(media: AniListMedia, change: AniListChange, account: AniListAccount) {
        request(AniListRules.save(media.id, change), account)
    }

    // Progress

    /** Reading an entry and changing it has to happen in one go */
    private val updates = Mutex()
    private var lastWatched: String? = null

    /** Called when an episode or movie was played up to [fraction], updates AniList once it was watched */
    fun watched(media: MediaEntry, season: Int?, episode: Int?, fraction: Float) {
        if (fraction < AniList.WATCHED_FRACTION || data.aniListAccount == null || !data.settings.value.aniListProgress) return
        if (!isAnime(media)) return
        val key = "${media.url}|$season|$episode"
        // Said both when the end is near and when the player closes
        if (key == lastWatched) return
        lastWatched = key
        scope.launch {
            try {
                val account = account() ?: return@launch
                updates.withLock {
                    val title = find(media, season, null, account)
                    val change = title?.let { AniListRules.afterEpisode(it, episode) }
                    if (change != null) save(title, change, account)
                    AppLog.log("AniList: ${if (title == null) "title not found" else if (change == null) "nothing to update" else "progress updated"}")
                }
            } catch (t: Throwable) {
                // Tried again when the episode is played to its end again
                if (lastWatched == key) lastWatched = null
                logError(t)
            }
        }
    }

    // Library

    /** Sends the lists and ratings of the anime in the app and takes AniList's ratings for the recommendations */
    fun syncLibrary() {
        if (syncJob?.isActive == true) return
        syncJob = scope.launch {
            try {
                val account = account() ?: return@launch
                _message.value = tr("Syncing with AniList…")
                val theirs = AniListRules.readLists(request(AniListRules.lists(account.userId), account))

                val ratings = data.ratings.value
                val titles = (data.bookmarks.value + ratings.values.filter { it.stars != null }.map { it.media })
                    .distinctBy { it.url }.filter(::isAnime)
                    // A page with several seasons is several titles on AniList, a list or rating does not say for which
                    .filter { idsOf(it.url)?.severalSeasons != true }
                var sent = 0
                var unknown = 0
                titles.forEachIndexed { index, media ->
                    _message.value = tr("Syncing with AniList, {0} of {1}…", index + 1, titles.size)
                    updates.withLock {
                        val rating = ratings[media.url]
                        val title = idsOf(media.url)?.anilist?.let(theirs::get) ?: find(media, null, rating?.year, account)
                        if (title == null) {
                            unknown++
                            return@withLock
                        }
                        val change = AniListRules.forLibrary(title, data.watchList(media.url), rating?.stars) ?: return@withLock
                        save(title, change, account)
                        sent++
                    }
                }

                val rated = theirs.values.mapNotNull { title ->
                    val entry = title.entry?.takeIf { it.score > 0 } ?: return@mapNotNull null
                    ImportedRating(
                        title.titles.firstOrNull() ?: return@mapNotNull null, title.year, AniListRules.stars(entry.score),
                        source = "AniList", movie = title.isMovie, date = entry.updatedAt,
                    )
                }
                data.clearImportedRatings("AniList")
                data.importRatings(rated)
                _message.value = tr("Updated {0} titles on AniList, got {1} ratings. {2} titles were not found for sure and left out.", sent, rated.size, unknown)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                logError(t)
                _message.value = if (t is TokenRefused) null else tr("Could not sync with AniList: {0}", t.message)
            }
        }
    }

    private companion object {
        const val HOST = "https://graphql.anilist.co"
        const val MAX_TRIES = 4
        const val PAUSE_MS = 700L
    }
}
