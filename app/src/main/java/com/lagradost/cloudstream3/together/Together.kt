package com.lagradost.cloudstream3.together

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.text.format.DateUtils
import com.lagradost.api.Log
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.desktopsync.AgeLimit
import com.lagradost.cloudstream3.desktopsync.LimitedTitle
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.UiText
import com.lagradost.cloudstream3.utils.txt
import com.lagradost.cloudstream4.together.Ending
import com.lagradost.cloudstream4.together.GuestRoom
import com.lagradost.cloudstream4.together.HostRoom
import com.lagradost.cloudstream4.together.Invite
import com.lagradost.cloudstream4.together.LinkTrouble
import com.lagradost.cloudstream4.together.MoveKind
import com.lagradost.cloudstream4.together.News
import com.lagradost.cloudstream4.together.NewsKind
import com.lagradost.cloudstream4.together.PersonState
import com.lagradost.cloudstream4.together.PlannedEvening
import com.lagradost.cloudstream4.together.Reaction
import com.lagradost.cloudstream4.together.RoomSession
import com.lagradost.cloudstream4.together.RoomTitle
import com.lagradost.cloudstream4.together.TitleSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/** What there is to see of a room. The title is only in it once it is clear that this profile may see it. */
data class RoomView(
    val isHost: Boolean,
    /** False until the host answered for the first time */
    val hasJoined: Boolean,
    val isConnected: Boolean,
    val ownId: Int,
    val title: RoomTitle?,
    val people: List<PersonState>,
    val isPlaying: Boolean,
    val isRunning: Boolean,
    val trouble: LinkTrouble?,
    val hasRelay: Boolean,
    /** Who looks for the title and does not find it. Null if the host's app is too old to pass that on. */
    val asking: List<PersonState>? = null,
    /** What was told to this person, who asked if [asks] */
    val sources: List<Pair<PersonState, TitleSource>> = emptyList(),
    val asks: Boolean = false,
    /** What this person could tell those who ask. Null if there is nothing, or if they said no. */
    val ownSource: TitleSource? = null,
    val hasTold: Boolean = false,
) {
    val host: PersonState? get() = people.firstOrNull { it.isHost }
    val own: PersonState? get() = people.firstOrNull { it.id == ownId }
    /** Others whom all wait for */
    val waitedFor: List<PersonState> get() = if (isPlaying && !isRunning) people.filter { it.isWaitedFor && it.id != ownId } else emptyList()
}

/** Said for a few seconds over the video. The same text twice is still two of them. */
data class RoomNotice(val text: UiText, val number: Int)

sealed interface TogetherDialog {
    /** Starting or joining a room, or the room that is open */
    data object Main : TogetherDialog

    /** Someone opened a link. Nothing is connected to before they say so here. */
    data class Invited(val invite: Invite) : TogetherDialog

    /** Choosing a day and a time */
    data class Plan(val title: RoomTitle?) : TogetherDialog

    /** An evening that is planned, by the code of its invite */
    data class Planned(val code: String) : TogetherDialog
}

/** The player that is on the screen while the app is in a room */
class OpenPlayer(val tie: PlayerTie, /** The extension its video is from, null for a file */ val apiName: () -> String? = { null })

/**
 * Someone looks for the room by a broadcast, which many phones drop to save power unless an app asks for them. Only the
 * host has to hear it, and only as long as somebody may still be looking.
 */
internal fun hearsBroadcasts(view: RoomView?, isDialogOpen: Boolean): Boolean =
    view != null && view.isHost && (isDialogOpen || view.people.size <= 1 || view.people.any { it.isSilent })

/**
 * The room this app is in, if any. It belongs to the app and not to a player: it is there before a video opens and stays
 * while someone looks for another source. Only used on the main thread.
 */
object Together {
    private const val TAG = "Together"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** Connections of its own, that an extension has no part in. Only names are looked up as the rest of the app does. */
    private val client by lazy { OkHttpClient.Builder().dns(app.baseClient.dns).connectTimeout(15, TimeUnit.SECONDS).build() }

    private val _session = MutableStateFlow<RoomSession?>(null)
    val session: StateFlow<RoomSession?> = _session
    private val _view = MutableStateFlow<RoomView?>(null)
    val view: StateFlow<RoomView?> = _view
    private val _notice = MutableStateFlow<RoomNotice?>(null)
    val notice: StateFlow<RoomNotice?> = _notice
    private val _isBusy = MutableStateFlow(false)
    val isBusy: StateFlow<Boolean> = _isBusy

    val dialog = MutableStateFlow<TogetherDialog?>(null)
    /** How the last room ended, until the dialog is closed */
    val farewell = MutableStateFlow<UiText?>(null)
    val player = MutableStateFlow<OpenPlayer?>(null)
    /** This version of the film is probably this much later than the host's */
    val suggestedShiftMs = MutableStateFlow<Long?>(null)

    private var watching: Job? = null
    private var notices = 0
    /** The code this app joined with, so the same link does not ask again */
    private var joinedCode: String? = null
    /** What was chosen here, the person does not have to be told to find it */
    private var ownTitle: RoomTitle? = null
    /** The evening whose room this is, if it was planned */
    val evening = MutableStateFlow<PlannedEvening?>(null)
    /** The title, see [com.lagradost.cloudstream4.together.RoomState.opened], for which this person does not want to tell where they have it from */
    private var declined: Long? = null

    fun openLink(link: String) {
        if (link == Evenings.LINK) {
            dialog.value = TogetherDialog.Main
            return
        }
        // Whatever else is behind a link of this kind is nothing
        ask(Invite.read(link) ?: return)
    }

    /** Shows what [invite] is for. Nothing happens before the person says so. */
    fun ask(invite: Invite) {
        val session = _session.value
        if (session != null && (invite.code == joinedCode || (session.room as? HostRoom)?.secrets?.code == invite.code)) return
        // The host opened their own one
        val isOwn = Evenings.book.evenings.value.any { it.isOwn && it.invite.code == invite.code }
        val isPlanned = invite.evening?.isPossible(System.currentTimeMillis()) == true
        dialog.value = if (isOwn) TogetherDialog.Planned(invite.code) else TogetherDialog.Invited(if (isPlanned) invite else invite.copy(evening = null))
    }

    /** Chooses when to watch what was suggested */
    fun planSuggested() {
        dialog.value = TogetherDialog.Plan(ownTitle)
    }

    /** Opens a room, for [title] if there is one yet */
    fun host(title: RoomTitle? = null) = open(null) { name ->
        RoomSession.host(name, client, TogetherSettings.relay.value).also { session -> title?.let { (session.room as HostRoom).choose(it) } }
    }.also { ownTitle = title }

    /** For the page of a title: the room that waits for one takes it, otherwise it is the one that a new room begins with */
    fun suggest(title: RoomTitle?) {
        ownTitle = title
        if (title != null) (_session.value?.room as? HostRoom)?.choose(title)
    }

    /** Opens a room for what was suggested */
    fun hostSuggested() = host(ownTitle)

    fun join(invite: Invite) = open(invite.code, Evenings.book.evenings.value.firstOrNull { it.invite.code == invite.code }) { name -> RoomSession.join(name, client, invite) }

    /** Opens the room of an evening of one's own, with the code that is in its invites, or joins the one of somebody else */
    fun openEvening(evening: PlannedEvening) {
        if (!evening.isOwn) return join(evening.invite)
        open(null, evening) { name ->
            val counted = checkNotNull(Evenings.book.open(evening.invite.code)) { "It was cancelled" }
            RoomSession.host(name, client, TogetherSettings.relay.value, evening = counted).also { session -> counted.title?.let { (session.room as HostRoom).choose(it) } }
        }
        ownTitle = evening.title
    }

    private fun open(code: String?, planned: PlannedEvening? = null, create: (String) -> RoomSession) {
        if (_isBusy.value) return
        leave()
        evening.value = planned
        _isBusy.value = true
        farewell.value = null
        val name = TogetherSettings.name.value.ifBlank { CloudStreamApp.context?.getString(R.string.together_somebody) ?: "?" }
        scope.launch {
            try {
                val next = withContext(Dispatchers.IO) { create(name) }
                joinedCode = code
                _session.value = next
                Log.i(TAG, if (next.room.isHost) "Opened a room" else "Joining a room")
                watching = scope.launch { watch(next) }
                Network.watch()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Not its message, which can have an address in it
                Log.e(TAG, "It did not open, ${e.javaClass.simpleName}")
                farewell.value = txt(R.string.together_failed)
            } finally {
                _isBusy.value = false
            }
        }
    }

    fun leave() {
        watching?.cancel()
        watching = null
        _session.value?.close()
        _session.value = null
        _view.value = null
        _notice.value = null
        suggestedShiftMs.value = null
        joinedCode = null
        evening.value = null
        declined = null
        Network.forget()
    }

    fun askSource() {
        _session.value?.room?.asksSource = true
    }

    /** Only ever because the person pressed the button for it */
    fun tellSource(source: TitleSource) {
        _session.value?.room?.toldSource = source
    }

    fun declineSource() {
        declined = _session.value?.room?.state?.opened
    }

    fun remove(id: Int) {
        val session = _session.value ?: return
        // The room has another code from now on, the invites to this evening are worth nothing anymore
        evening.value?.takeIf { it.isOwn }?.let(Evenings::cancel)
        evening.value = null
        scope.launch(Dispatchers.IO) { session.remove(id) }
    }

    /** Everybody waits for someone, this goes on without them */
    fun goOn() {
        _session.value?.room?.move(MoveKind.GoOn)
    }

    fun react(index: Int) {
        _session.value?.room?.react(index)
    }

    /** The network changed, or the app is in front again. Connections that broke meanwhile are made again at once. */
    fun hurry() {
        val session = _session.value ?: return
        scope.launch(Dispatchers.IO) { session.hurry() }
    }

    private fun say(text: UiText) {
        _notice.value = RoomNotice(text, ++notices)
    }

    private fun end(text: UiText?) {
        leave()
        farewell.value = text
        if (text != null) dialog.value = TogetherDialog.Main
    }

    private suspend fun watch(session: RoomSession) {
        val room = session.room
        val account = DataStoreHelper.selectedKeyIndex
        val maxAge = AgeLimit.maxAge
        var checked: RoomTitle? = null
        var lastNews: Long? = null
        val reactions = HashMap<Int, Reaction>()
        var asked = emptySet<Int>()
        var answered = emptySet<Int>()
        // What this person could tell of the title with this number
        var own: Pair<Long, TitleSource?>? = null
        while (true) {
            // Another person, or another limit: they were not the one who joined
            if (DataStoreHelper.selectedKeyIndex != account || AgeLimit.maxAge != maxAge) return leave()
            room.ending?.let { return end(farewellOf(it)) }
            val state = room.state
            val title = state?.title
            if (title != null && title != checked) {
                _view.value = _view.value?.copy(title = null)
                // Its ids are only what somebody says, the name is what would be shown
                val allowed = AgeLimit.filter(listOf(title)) { LimitedTitle(it.name, it.year, it.movie) }
                if (allowed.isEmpty()) return end(txt(R.string.together_not_allowed))
                val isNew = checked?.isSameTitle(title) != true && !(room.isHost && ownTitle?.isSameTitle(title) == true)
                checked = title
                // The next episode is opened by a player, but one of something else has to be found first
                if (isNew && player.value == null) dialog.value = dialog.value ?: TogetherDialog.Main
                // The room may have changed while that was looked up
                continue
            }
            val asking = state?.asking.orEmpty().toSet() - (state?.ownId ?: -1)
            val open = player.value?.takeIf { it.tie.isFollowing }
            // Found, so the others need not think about it anymore
            if (open != null && room.asksSource) room.asksSource = false
            if (asking.isEmpty() || open == null || state == null || declined == state.opened) own = null
            else if (own?.first != state.opened) {
                val name = open.apiName()
                own = state.opened to name?.let { withContext(Dispatchers.IO) { Sources.of(it) } }
            }
            _view.value = RoomView(
                room.isHost, room.isHost || (room as? GuestRoom)?.hasJoined == true, room.isConnected, state?.ownId ?: -1, title, state?.people.orEmpty(),
                state?.isPlaying == true, state?.timeline?.isRunning == true, session.relayTrouble, session.hasRelay,
                state?.asking?.let { ids -> state.people.filter { it.id in ids } }, state?.sources.orEmpty().mapNotNull { told -> state?.people?.firstOrNull { it.id == told.id }?.let { it to told.source } },
                room.asksSource, own?.second, room.toldSource != null,
            )
            Network.hear(hearsBroadcasts(_view.value, dialog.value != null))
            if (state != null) {
                val ownName = state.people.firstOrNull { it.id == state.ownId }?.name
                val latest = state.news.maxOfOrNull { it.number }
                // What was before this person came is old
                val seen = lastNews
                if (seen != null) state.news.filter { it.number > seen && it.name != ownName }.forEach { say(newsText(it)) }
                if (latest != null || seen == null) lastNews = latest ?: 0
                state.people.forEach { person ->
                    val reaction = person.reaction ?: return@forEach
                    if (reactions.put(person.id, reaction) != reaction && person.id != state.ownId) say(txt("${Reaction.ALL[reaction.index]}  ${person.name}"))
                }
                if (own?.second != null) state.people.firstOrNull { it.id in asking - asked }?.let { say(txt(R.string.together_news_asks_format, it.name)) }
                asked = asking
                val answers = state.sources.map { it.id }.toSet()
                state.people.firstOrNull { it.id in answers - answered }?.let { say(txt(R.string.together_news_told_format, it.name)) }
                answered = answers
            }
            delay(150)
        }
    }

    private fun farewellOf(ending: Ending): UiText? = when (ending) {
        Ending.Left -> null
        Ending.Closed -> txt(R.string.together_ended_closed)
        Ending.Removed -> txt(R.string.together_ended_removed)
        Ending.Full -> txt(R.string.together_ended_full)
        Ending.OtherVersion -> txt(R.string.together_ended_version)
    }

    private fun newsText(news: News): UiText = when (news.kind) {
        NewsKind.Joined -> txt(R.string.together_news_joined_format, news.name)
        NewsKind.Left -> txt(R.string.together_news_left_format, news.name)
        NewsKind.Removed -> txt(R.string.together_news_removed_format, news.name)
        NewsKind.Paused -> txt(R.string.together_news_paused_format, news.name)
        NewsKind.Played -> txt(R.string.together_news_played_format, news.name)
        NewsKind.Sought -> txt(R.string.together_news_sought_format, news.name, DateUtils.formatElapsedTime(news.positionMs / 1000))
        NewsKind.Opened -> txt(R.string.together_news_opened_format, news.name)
        NewsKind.WentOn -> txt(R.string.together_news_went_on_format, news.name)
    }

    /** What Android has to do for the room, only while there is one */
    private object Network {
        private var callback: ConnectivityManager.NetworkCallback? = null
        private var lock: WifiManager.MulticastLock? = null

        fun watch() {
            val manager = CloudStreamApp.context?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            val next = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: android.net.Network) {
                    scope.launch { hurry() }
                }
            }
            try {
                manager.registerNetworkCallback(NetworkRequest.Builder().build(), next)
                callback = next
            } catch (e: RuntimeException) {
                logError(e)
            }
        }

        fun hear(isNeeded: Boolean) {
            if (isNeeded == (lock != null)) return
            try {
                if (isNeeded) {
                    val manager = CloudStreamApp.context?.applicationContext?.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
                    lock = manager.createMulticastLock("together").apply {
                        setReferenceCounted(false)
                        acquire()
                    }
                } else {
                    lock?.release()
                    lock = null
                }
            } catch (e: RuntimeException) {
                logError(e)
            }
        }

        fun forget() {
            hear(false)
            val manager = CloudStreamApp.context?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            callback?.let { runCatching { manager?.unregisterNetworkCallback(it) } }
            callback = null
        }
    }
}
