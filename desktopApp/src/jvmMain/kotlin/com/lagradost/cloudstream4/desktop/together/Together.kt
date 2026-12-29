package com.lagradost.cloudstream4.desktop.together

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.AppLog
import com.lagradost.cloudstream4.desktop.data.ContentLimit
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.data.Profiles
import com.lagradost.cloudstream4.desktop.data.RatedTitle
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.failover.TitleFacts
import com.lagradost.cloudstream4.desktop.ui.Playable
import com.lagradost.cloudstream4.desktop.ui.formatTime
import com.lagradost.cloudstream4.together.Ending
import com.lagradost.cloudstream4.together.GuestRoom
import com.lagradost.cloudstream4.together.HostRoom
import com.lagradost.cloudstream4.together.Invite
import com.lagradost.cloudstream4.together.LinkTrouble
import com.lagradost.cloudstream4.together.MoveKind
import com.lagradost.cloudstream4.together.News
import com.lagradost.cloudstream4.together.NewsKind
import com.lagradost.cloudstream4.together.PersonState
import com.lagradost.cloudstream4.together.Reaction
import com.lagradost.cloudstream4.together.RelayAddress
import com.lagradost.cloudstream4.together.RoomSession
import com.lagradost.cloudstream4.together.RoomState
import com.lagradost.cloudstream4.together.RoomTitle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.awt.Desktop
import java.util.concurrent.TimeUnit

/** What there is to see of a room. The title is only in it once it is clear that this profile may see it. */
internal data class RoomView(
    val isHost: Boolean,
    /** False until the host answered for the first time */
    val hasJoined: Boolean,
    val isConnected: Boolean,
    val ownId: Int,
    val title: RoomTitle?,
    val opened: Long,
    val people: List<PersonState>,
    val isPlaying: Boolean,
    val isRunning: Boolean,
    val allFinished: Boolean,
    val trouble: LinkTrouble?,
    val hasRelay: Boolean,
) {
    val host: PersonState? get() = people.firstOrNull { it.isHost }
    val own: PersonState? get() = people.firstOrNull { it.id == ownId }
    /** Someone else whom all wait for */
    val waitedFor: List<PersonState> get() = if (isPlaying && !isRunning) people.filter { it.isWaitedFor && it.id != ownId } else emptyList()
}

/** Said for a few seconds over the video. The same text twice is still two of them. */
internal data class RoomNotice(val text: String, val number: Int, val isReaction: Boolean = false)

internal sealed interface TogetherDialog {
    /** Starting or joining a room, or the room that is open */
    data object Main : TogetherDialog
    /** Someone clicked a link. Nothing is connected to before they say so here. */
    data class Invited(val invite: Invite) : TogetherDialog
}

/** What a player shows, as the others in a room know it */
internal fun roomTitleOf(media: MediaEntry, playable: Playable?): RoomTitle {
    val facts = TitleFacts.of(media)
    return RoomTitle(
        facts.names.first(), facts.years.firstOrNull(), if (playable?.episode != null) false else facts.movie,
        media.tmdbId, facts.imdb, playable?.season ?: facts.season?.takeIf { playable?.episode != null }, playable?.episode,
    ).cleaned()
}

/**
 * The room this app is in, if any. It belongs to the app and not to a player: it is there before a video opens and stays
 * while someone looks for another source. Only used on the thread of the screen.
 */
internal object Together {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    /** Connections of its own, that a page or an extension has no part in. Only names are looked up as the rest of the app does. */
    private val client by lazy { OkHttpClient.Builder().dns(app.baseClient.dns).connectTimeout(15, TimeUnit.SECONDS).build() }

    var session by mutableStateOf<RoomSession?>(null)
        private set
    var view by mutableStateOf<RoomView?>(null)
        private set
    var dialog by mutableStateOf<TogetherDialog?>(null)
    var notice by mutableStateOf<RoomNotice?>(null)
        private set
    var isBusy by mutableStateOf(false)
        private set
    /** How the last room ended, until the dialog is opened again */
    var farewell by mutableStateOf<String?>(null)
    /** This version of the film is probably this much later than the host's, see [com.lagradost.cloudstream4.together.ShiftFinder] */
    var suggestedShiftMs by mutableStateOf<Long?>(null)

    /** Keeps a test on this computer */
    internal var testPort: Int? = null
    private var watching: Job? = null
    private var notices = 0

    val relay: RelayAddress? get() = RelayAddress.read(AppData.settings.value.togetherRelay)
    private val name get() = AppData.settings.value.togetherName.ifBlank { tr("Somebody") }

    private val _clickedLinks = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    /** The window comes to the front for each one that comes from another start of the app */
    val clickedLinks: SharedFlow<Unit> = _clickedLinks

    /** A link that Windows or Linux opened the app with, see [LinkHandover] */
    fun linkClicked(link: String) {
        scope.launch {
            openLink(link)
            _clickedLinks.emit(Unit)
        }
    }

    /** Links open the app that runs on macOS. For other systems see [LinkHandover] and [LinkRegistration]. */
    fun install() {
        runCatching {
            if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.APP_OPEN_URI)) {
                Desktop.getDesktop().setOpenURIHandler { event -> scope.launch { openLink(event.uri.toString()) } }
            }
        }
    }

    internal fun openLink(link: String) {
        // Whatever else is behind a link of this kind is nothing
        val invite = Invite.read(link) ?: return
        if (session?.invite?.code == invite.code) return
        dialog = TogetherDialog.Invited(invite)
    }

    /** Opens a room, for [title] if there is one yet */
    fun host(title: RoomTitle? = null) = open { RoomSession.host(name, client, relay, testPort != null, testPort).also { session -> title?.let { (session.room as HostRoom).choose(it) } } }

    /** Opens a room for [title], or takes it as the first one of the room that waits for one */
    fun start(title: RoomTitle?) {
        val room = session?.room
        if (room == null) host(title) else if (room is HostRoom && title != null) room.choose(title)
    }

    fun join(invite: Invite) = open { RoomSession.join(name, client, invite, testPort != null, testPort) }

    private fun open(create: () -> RoomSession) {
        if (isBusy) return
        leave()
        isBusy = true
        farewell = null
        scope.launch {
            try {
                val next = withContext(Dispatchers.IO) { create() }
                session = next
                AppLog.log("Together: ${if (next.room.isHost) "opened a room" else "joining a room"}, ${if (next.hasRelay) "with" else "without"} a relay")
                watching = scope.launch { watch(next) }
            } catch (e: Exception) {
                AppLog.log("Together: it did not open, ${e.javaClass.simpleName}")
                farewell = tr("That did not work")
            } finally {
                isBusy = false
            }
        }
    }

    fun leave() {
        watching?.cancel()
        watching = null
        session?.close()
        session = null
        view = null
        notice = null
        suggestedShiftMs = null
    }

    fun remove(id: Int) {
        val session = session ?: return
        scope.launch { withContext(Dispatchers.IO) { session.remove(id) } }
    }

    /** Everybody waits for someone, this goes on without them */
    fun goOn() = session?.room?.move(MoveKind.GoOn)

    /** What is open here is for all from now on, at the place where it is */
    fun offer(title: RoomTitle, positionMs: Long) = session?.room?.move(MoveKind.Open, positionMs, title)

    fun react(index: Int) {
        session?.room?.react(index)
    }

    private fun say(text: String, isReaction: Boolean = false) {
        notice = RoomNotice(text, ++notices, isReaction)
    }

    private suspend fun watch(session: RoomSession) {
        val room = session.room
        val profile = Profiles.active.value
        var checked: RoomTitle? = null
        var lastNews: Long? = null
        val reactions = HashMap<Int, Reaction>()
        while (true) {
            // Another person, or another limit: they were not the one who joined
            if (Profiles.active.value.let { it.id != profile.id || it.maxAge != profile.maxAge }) return leave()
            room.ending?.let { ending ->
                leave()
                farewell = farewellOf(ending)
                farewell?.let { dialog = TogetherDialog.Main }
                return
            }
            val state = room.state
            val title = state?.title
            if (title != null && title != checked) {
                view = view?.copy(title = null)
                // Its ids are only what somebody says, the name is what would be shown
                if (!ContentLimit.allows(RatedTitle(title.name, title.year, title.movie), profile.maxAge)) {
                    leave()
                    farewell = tr("This title is not for this profile, so you left the room")
                    dialog = TogetherDialog.Main
                    return
                }
                checked = title
            }
            view = RoomView(
                room.isHost, room.isHost || (room as? GuestRoom)?.hasJoined == true, room.isConnected, state?.ownId ?: -1, title, state?.opened ?: 0, state?.people.orEmpty(),
                state?.isPlaying == true, state?.timeline?.isRunning == true, state?.allFinished == true, session.relayTrouble, session.hasRelay,
            )
            if (state != null) {
                val own = state.people.firstOrNull { it.id == state.ownId }?.name
                val latest = state.news.maxOfOrNull { it.number }
                // What was before this person came is old
                if (lastNews != null) state.news.filter { it.number > lastNews!! && it.name != own }.forEach { say(newsText(it)) }
                if (latest != null || lastNews == null) lastNews = latest ?: 0
                state.people.forEach { person ->
                    val reaction = person.reaction ?: return@forEach
                    if (reactions.put(person.id, reaction) != reaction && person.id != state.ownId) say("${Reaction.ALL[reaction.index]}  ${person.name}", isReaction = true)
                }
            }
            delay(150)
        }
    }

    private fun farewellOf(ending: Ending): String? = when (ending) {
        Ending.Left -> null
        Ending.Closed -> tr("The room was closed")
        Ending.Removed -> tr("You were removed from the room")
        Ending.Full -> tr("The room is full")
        Ending.OtherVersion -> tr("The host has another version of CloudStream. Update it on both sides.")
    }

    internal fun newsText(news: News): String = when (news.kind) {
        NewsKind.Joined -> tr("{0} is here", news.name)
        NewsKind.Left -> tr("{0} left the room", news.name)
        NewsKind.Removed -> tr("{0} was removed", news.name)
        NewsKind.Paused -> tr("{0} paused the video", news.name)
        NewsKind.Played -> tr("{0} pressed play", news.name)
        NewsKind.Sought -> tr("{0} went to {1}", news.name, formatTime(news.positionMs))
        NewsKind.Opened -> tr("{0} chose what to watch", news.name)
        NewsKind.WentOn -> tr("{0} goes on without waiting", news.name)
    }

    fun troubleText(trouble: LinkTrouble): String = when (trouble) {
        LinkTrouble.Unreachable -> tr("The relay cannot be reached. It is tried again by itself.")
        LinkTrouble.NoRoom -> tr("The relay does not know this room. The host may be offline, or the invite is an old one.")
        LinkTrouble.WrongKey -> tr("The relay does not take the key in Settings")
        LinkTrouble.Full -> tr("The room is full")
        LinkTrouble.OtherVersion -> tr("The relay is of another version. Update CloudStream or the relay.")
        LinkTrouble.OverQuota -> tr("The relay was used up for today, it works again tomorrow")
    }

    /** The title in the person's own library, so it opens where they know it from */
    fun known(title: RoomTitle): MediaEntry? {
        val library = AppData.library
        val watched = library.history.value.map { it.media }
        return (watched + library.bookmarks.value).firstOrNull { roomTitleOf(it, null).isSameTitle(title) }
    }
}

/** "A Show, S2 E5" */
internal fun RoomTitle.text(): String {
    val number = episode?.let { e -> season?.let { tr("S{0} E{1}", it, e) } ?: tr("Episode {0}", e) }
    return listOfNotNull(name + (year?.takeIf { movie != false }?.let { " ($it)" } ?: ""), number).joinToString(", ")
}
