package com.lagradost.cloudstream3.together

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.text.format.DateFormat
import androidx.annotation.VisibleForTesting
import androidx.core.app.NotificationCompat
import androidx.core.app.PendingIntentCompat
import androidx.core.net.toUri
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.lagradost.api.Log
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.desktopsync.AgeLimit
import com.lagradost.cloudstream3.desktopsync.LimitedTitle
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.utils.AppContextUtils.createNotificationChannel
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream4.together.Evening
import com.lagradost.cloudstream4.together.EveningBook
import com.lagradost.cloudstream4.together.Invite
import com.lagradost.cloudstream4.together.PlannedEvening
import com.lagradost.cloudstream4.together.RoomTitle
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/** The evenings to watch together that are planned on this device. They are kept where the relay is, see [TogetherSettings]. */
object Evenings {
    private const val WORK = "work_together_evening"
    /** Opens the dialog of rooms from the reminder. Links of this kind come to [Together.openLink] anyway. */
    const val LINK = "${Invite.SCHEME}://evenings"

    val book by lazy { EveningBook(TogetherSettings::evenings, TogetherSettings::setEvenings) }

    private val profile get() = DataStoreHelper.selectedKeyIndex.toString()

    fun plan(evening: Evening): PlannedEvening? = PlannedEvening.plan(evening, TogetherSettings.relay.value, profile).takeIf(::keep)

    /** False if there are too many */
    fun accept(invite: Invite): Boolean = keep(PlannedEvening(invite, profile = profile))

    private fun keep(evening: PlannedEvening): Boolean = book.add(evening).also { if (it) remind() }

    fun cancel(evening: PlannedEvening) {
        book.cancel(evening.invite.code)
        remind()
    }

    /** What will be watched, if it was said and is for the eyes of the person who is there now */
    suspend fun titleOf(evening: PlannedEvening): RoomTitle? = evening.title?.takeIf { evening.profile == profile && isAllowed(it) }

    suspend fun isAllowed(title: RoomTitle): Boolean = AgeLimit.filter(listOf(title)) { LimitedTitle(it.name, it.year, it.movie) }.isNotEmpty()

    /** How long until the next one has to be reminded of. Null if there is none. */
    @VisibleForTesting
    internal fun nextIn(evenings: List<PlannedEvening>, now: Long): Long? =
        evenings.filter { !it.isReminded && it.at > now }.minOfOrNull { (it.at - EveningBook.REMIND_BEFORE_MS - now).coerceAtLeast(0) }

    /** Android does the work around that time. It is not to the minute, which would need a permission of its own. */
    fun remind(policy: ExistingWorkPolicy = ExistingWorkPolicy.REPLACE) {
        val context = CloudStreamApp.context ?: return
        try {
            val manager = WorkManager.getInstance(context)
            val delay = nextIn(book.evenings.value, System.currentTimeMillis())
            if (delay == null) {
                if (policy == ExistingWorkPolicy.REPLACE) manager.cancelUniqueWork(WORK)
                return
            }
            manager.enqueueUniqueWork(WORK, policy, OneTimeWorkRequest.Builder(EveningReminder::class.java).setInitialDelay(delay, TimeUnit.MILLISECONDS).build())
        } catch (e: IllegalStateException) {
            logError(e)
        }
    }

    private fun format(pattern: String, at: Long): String = Locale.getDefault().let { locale -> SimpleDateFormat(DateFormat.getBestDateTimePattern(locale, pattern), locale).format(Date(at)) }

    /** All in the time zone of this device. With AM and PM where the person has it. */
    fun timeText(context: Context, at: Long): String = DateFormat.getTimeFormat(context).format(Date(at))

    fun dayText(at: Long): String = format("EEEEdMMMM", at).replaceFirstChar { it.titlecase(Locale.getDefault()) }

    fun fullText(context: Context, at: Long): String = "${dayText(at)}, ${timeText(context, at)}"

    /** To send to friends. The app only needs the link, the words are for the people: they say in which time zone they are. */
    fun message(context: Context, evening: PlannedEvening): String {
        val zone = TimeZone.getDefault()
        val name = zone.getDisplayName(zone.inDaylightTime(Date(evening.at)), TimeZone.SHORT, Locale.ENGLISH)
        return context.getString(R.string.together_plan_message_format, fullText(context, evening.at), name) + "\n" + evening.invite.link()
    }
}

/** Tells of an evening shortly before it. Works without the app being open, as for new episodes. */
class EveningReminder(private val context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        try {
            Evenings.book.takeDue().forEach { show(it) }
            Evenings.book.tidy()
        } catch (e: RuntimeException) {
            // Not its message, there could be something of the evening in it
            Log.e("Together", "An evening could not be reminded of, ${e.javaClass.simpleName}")
        }
        // The next one waits behind this work, as it would end itself otherwise
        Evenings.remind(ExistingWorkPolicy.APPEND_OR_REPLACE)
        return Result.success()
    }

    // Asked for below
    @SuppressLint("MissingPermission")
    private suspend fun show(evening: PlannedEvening) {
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        context.createNotificationChannel(CHANNEL, context.getString(R.string.together_plan_channel), context.getString(R.string.together_plan_channel_des))
        val intent = Intent(context, MainActivity::class.java).setData(Evenings.LINK.toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val text = Evenings.titleOf(evening)?.text(context) ?: context.getString(if (evening.isOwn) R.string.together_plan_soon_own else R.string.together_plan_soon_other)
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_cloudstream_monochrome_big)
            .setContentTitle(context.getString(R.string.together_plan_soon_format, Evenings.timeText(context, evening.at)))
            .setContentText(text)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(PendingIntentCompat.getActivity(context, 0, intent, 0, false))
            .build()
        (context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)?.notify(evening.invite.code.hashCode(), notification)
    }

    private companion object {
        const val CHANNEL = "cloudstream3.together"
    }
}
