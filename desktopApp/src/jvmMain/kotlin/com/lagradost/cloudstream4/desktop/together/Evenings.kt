package com.lagradost.cloudstream4.desktop.together

import com.lagradost.cloudstream4.desktop.data.AppDirs
import com.lagradost.cloudstream4.desktop.data.AppLog
import com.lagradost.cloudstream4.desktop.data.ContentLimit
import com.lagradost.cloudstream4.desktop.data.I18n
import com.lagradost.cloudstream4.desktop.data.OperatingSystem
import com.lagradost.cloudstream4.desktop.data.Profiles
import com.lagradost.cloudstream4.desktop.data.RatedTitle
import com.lagradost.cloudstream4.desktop.data.SecretFile
import com.lagradost.cloudstream4.desktop.data.SecretStores
import com.lagradost.cloudstream4.desktop.data.Upcoming
import com.lagradost.cloudstream4.desktop.data.WindowsProtection
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.notify.AppNotification
import com.lagradost.cloudstream4.desktop.notify.Notifier
import com.lagradost.cloudstream4.together.Evening
import com.lagradost.cloudstream4.together.EveningBook
import com.lagradost.cloudstream4.together.Invite
import com.lagradost.cloudstream4.together.PlannedEvening
import com.lagradost.cloudstream4.together.RelayAddress
import com.lagradost.cloudstream4.together.RoomTitle
import kotlinx.coroutines.delay
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/**
 * The evenings to watch together that are planned on this computer. Whoever has their codes and keys can open the rooms,
 * so they are in a file of their own that only this person can read, and in no backup and no sync.
 */
internal object Evenings {
    /** What a click on the reminder comes back with */
    const val NOTIFICATION = "together-evening"
    private const val KEY = "evenings"
    private val store = SecretFile(File(AppDirs.dataDir, "evenings.json"), WindowsProtection.takeIf { SecretStores.isInstalledApp && AppDirs.os == OperatingSystem.Windows })

    val book by lazy { EveningBook({ runCatching { store.get(KEY) }.getOrNull() }, { if (it == null) store.remove(KEY) else store.set(KEY, it) }) }

    fun plan(evening: Evening, relay: RelayAddress?): PlannedEvening? = PlannedEvening.plan(evening, relay, Profiles.active.value.id).takeIf(::keep)

    /** False if there are too many */
    fun accept(invite: Invite): Boolean = keep(PlannedEvening(invite, profile = Profiles.active.value.id))

    private fun keep(evening: PlannedEvening): Boolean {
        val isKept = try {
            book.add(evening)
        } catch (e: Exception) {
            AppLog.log("Together: an evening could not be kept, ${e.javaClass.simpleName}")
            false
        }
        if (isKept) Notifier.requestPermission()
        return isKept
    }

    /** What will be watched, if it was said and is for the eyes of the profile that is active */
    suspend fun titleOf(evening: PlannedEvening): RoomTitle? = evening.title?.takeIf { evening.profile == Profiles.active.value.id && isAllowed(it) }

    suspend fun isAllowed(title: RoomTitle) = ContentLimit.allows(RatedTitle(title.name, title.year, title.movie), Profiles.active.value.maxAge)

    /** Tells of each one shortly before, as long as the app runs */
    suspend fun remind() {
        while (true) {
            try {
                book.takeDue().forEach { evening ->
                    val time = timeText(evening.at)
                    Notifier.show(
                        AppNotification(
                            NOTIFICATION, tr("Watching together at {0}", time),
                            titleOf(evening)?.text() ?: if (evening.isOwn) tr("Your friends can come in once you open the room.") else tr("Click to join. The room opens when the host is there."),
                        ),
                    )
                }
                book.tidy()
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                AppLog.log("Together: an evening could not be reminded of, ${e.javaClass.simpleName}")
            }
            delay(30_000)
        }
    }

    /** Today's, until it is long under way */
    fun today(evenings: List<PlannedEvening>, now: Long): PlannedEvening? = evenings.firstOrNull { evening -> dateOf(evening.at) == dateOf(now) && now < evening.at + 4 * 60 * 60_000L }

    private fun timeOf(at: Long): ZonedDateTime = Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault())
    private fun dateOf(at: Long): LocalDate = timeOf(at).toLocalDate()
    // The languages the app is in, as in Upcoming
    private val locale: Locale get() = when (I18n.current) {
        "fr" -> Locale.FRENCH
        "zh" -> Locale.SIMPLIFIED_CHINESE
        else -> Locale.ENGLISH
    }

    /** All in the time zone of this computer. With AM and PM where the system has it. */
    fun timeText(at: Long): String = timeOf(at).format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT))

    /** "Tomorrow, 20:30" */
    fun shortText(at: Long): String = "${Upcoming.dateLabel(dateOf(at), dateOf(System.currentTimeMillis()))}, ${timeText(at)}"

    fun dayText(at: Long): String = timeOf(at).format(DateTimeFormatter.ofLocalizedDate(FormatStyle.FULL).withLocale(locale)).replaceFirstChar { it.titlecase(locale) }

    fun fullText(at: Long): String = "${dayText(at)}, ${timeText(at)}"

    /** To send to friends. The app only needs the link, the words are for the people: they say in which time zone they are. */
    fun message(evening: PlannedEvening): String {
        val zone = DateTimeFormatter.ofPattern("zzz", Locale.ENGLISH).format(timeOf(evening.at))
        val offset = DateTimeFormatter.ofPattern("O", Locale.ENGLISH).format(timeOf(evening.at))
        return tr("We watch together: {0} ({1})", fullText(evening.at), if (zone.startsWith("GMT") || zone == offset) offset else "$zone, $offset") + "\n" + evening.invite.link()
    }
}
