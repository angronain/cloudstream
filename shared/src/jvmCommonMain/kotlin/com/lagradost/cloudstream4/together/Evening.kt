package com.lagradost.cloudstream4.together

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.util.Calendar
import java.util.TimeZone

/** When a room will be open, as an invite says it. [at] is a moment and no time of day, so everybody reads it in their own time zone. */
data class Evening(val at: Long, val title: RoomTitle? = null) {
    /** Not over for long, and not from someone who only plays with the numbers */
    fun isPossible(now: Long) = at in now - EveningBook.KEPT_MS..now + EveningPick.MAX_AHEAD_MS

    companion object {
        /** Shorter than elsewhere, a link has to fit into a message */
        const val MAX_NAME = 80
    }
}

/** A day and a time that are chosen in steps, which a remote and a keyboard can do as well as a mouse */
object EveningPick {
    const val MAX_AHEAD_MS = 100L * 24 * 60 * 60_000

    /** Half past eight, today if there is still some time until then */
    fun first(now: Long, zone: TimeZone = TimeZone.getDefault()): Long {
        val evening = Calendar.getInstance(zone).apply {
            timeInMillis = now
            set(Calendar.HOUR_OF_DAY, 20)
            set(Calendar.MINUTE, 30)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        if (evening.timeInMillis - now < 60 * 60_000) evening.add(Calendar.DAY_OF_MONTH, 1)
        return evening.timeInMillis
    }

    /** [at] stays as it is if the step would lead into the past or too far ahead. A day later is at the same time of day, also when the clocks change. */
    fun moved(at: Long, days: Int = 0, minutes: Int = 0, now: Long, zone: TimeZone = TimeZone.getDefault()): Long {
        val next = Calendar.getInstance(zone).apply {
            timeInMillis = at
            add(Calendar.DAY_OF_MONTH, days)
            add(Calendar.MINUTE, minutes)
        }.timeInMillis
        return if (next > now && next < now + MAX_AHEAD_MS) next else at
    }
}

/** An evening this app keeps, of its own person or one they were invited to */
data class PlannedEvening(
    val invite: Invite,
    /** The key the room will be opened with, see [RoomKeyPair.saved]. Null for somebody else's evening. */
    internal val key: String? = null,
    /** How often the room was opened with that key */
    val openings: Int = 0,
    /** Whose it is on this device */
    val profile: String = "",
    val isReminded: Boolean = false,
) {
    // Its code and key end up in no log by accident
    override fun toString() = "PlannedEvening"

    val at: Long get() = invite.evening?.at ?: 0
    val title: RoomTitle? get() = invite.evening?.title
    val isOwn: Boolean get() = key != null

    companion object {
        /** Makes the code and the key now, as the invite has to have them. The room itself is opened when it is time. */
        fun plan(evening: Evening, relay: RelayAddress?, profile: String): PlannedEvening {
            val key = RoomKeyPair()
            return PlannedEvening(Invite(RoomCode.create(), key.print.toList(), relay?.url, evening = evening), key.saved(), profile = profile)
        }
    }
}

/**
 * The evenings of this app, a few at most and each only until a day after it. Where they are kept is up to the app: with
 * [save] it gets a text that is as secret as the codes and keys in it, and that [load] gives back.
 */
class EveningBook(private val load: () -> String?, private val save: (String?) -> Unit, private val now: () -> Long = System::currentTimeMillis) {
    @Serializable
    private class Kept(val link: String, val key: String? = null, val openings: Int = 0, val profile: String = "", val reminded: Boolean = false)

    private val _evenings = MutableStateFlow(read())

    /** The next one first */
    val evenings: StateFlow<List<PlannedEvening>> = _evenings

    private fun read(): List<PlannedEvening> {
        val kept = try {
            load()?.let { json.decodeFromString<List<Kept>>(it) }
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
        return kept.orEmpty().mapNotNull { one ->
            Invite.read(one.link)?.takeIf { it.evening != null }?.let { PlannedEvening(it, one.key, one.openings, one.profile, one.reminded) }
        }.filter(::isCurrent).sortedBy { it.at }
    }

    private fun isCurrent(evening: PlannedEvening) = evening.at > now() - KEPT_MS

    @Synchronized
    private fun change(transform: (List<PlannedEvening>) -> List<PlannedEvening>) {
        val next = transform(_evenings.value).filter(::isCurrent).sortedBy { it.at }
        if (next == _evenings.value) return
        save(if (next.isEmpty()) null else json.encodeToString(next.map { Kept(it.invite.link(), it.key, it.openings, it.profile, it.isReminded) }))
        _evenings.value = next
    }

    /** False if there are too many already. The same invite again only brings its time up to date. */
    @Synchronized
    fun add(evening: PlannedEvening): Boolean {
        tidy()
        val known = _evenings.value.firstOrNull { it.invite.code == evening.invite.code }
        // The host clicked on their own invite
        if (known?.isOwn == true) return true
        if (known == null && _evenings.value.size >= MAX) return false
        change { all -> all.filter { it !== known } + evening }
        return true
    }

    fun cancel(code: String) = change { all -> all.filter { it.invite.code != code } }

    /**
     * The person's own evening [code], to open its room with. Each time is counted and kept before anything is sent, see
     * [RoomChannel.ofHost] for why. Null if there is none.
     */
    @Synchronized
    fun open(code: String): PlannedEvening? {
        if (_evenings.value.none { it.invite.code == code && it.isOwn }) return null
        change { all -> all.map { if (it.invite.code == code) it.copy(openings = it.openings + 1) else it } }
        return _evenings.value.firstOrNull { it.invite.code == code }
    }

    /** Those to remind of now, each only once. One that is long past is not worth it anymore. */
    @Synchronized
    fun takeDue(): List<PlannedEvening> {
        val now = now()
        val due = _evenings.value.filter { !it.isReminded && now >= it.at - REMIND_BEFORE_MS && now < it.at + REMIND_UNTIL_MS }
        if (due.isNotEmpty()) change { all -> all.map { if (it in due) it.copy(isReminded = true) else it } }
        return due
    }

    /** Forgets what is over */
    fun tidy() = change { it }

    companion object {
        const val MAX = 5
        const val KEPT_MS = 24 * 60 * 60_000L
        const val REMIND_BEFORE_MS = 30 * 60_000L
        private const val REMIND_UNTIL_MS = 2 * 60 * 60_000L
        private val json = Json { ignoreUnknownKeys = true }
    }
}
