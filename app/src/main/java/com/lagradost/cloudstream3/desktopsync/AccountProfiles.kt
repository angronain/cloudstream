package com.lagradost.cloudstream3.desktopsync

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream4.compose.Avatar
import com.lagradost.cloudstream4.sync.PinCheck
import com.lagradost.cloudstream4.sync.ProfileAccess
import com.lagradost.cloudstream4.sync.SyncPin
import com.lagradost.cloudstream4.sync.SyncProfile
import java.io.File

/** What opens an account */
sealed interface AccountLock {
    data object None : AccountLock

    /** The PIN that was set here */
    data class Own(val pin: String) : AccountLock

    /** One of those from the computer, see [ProfileAccess] */
    data class Profile(val openers: List<SyncPin>) : AccountLock
}

/**
 * The accounts that are profiles of a computer: who they are, what may be seen in them and whose PIN they ask for.
 * An account that syncs with nothing is as it always was, but for one thing: from an account with an age limit it
 * takes the PIN of someone without one, as it has none itself.
 */
object AccountProfiles {
    /** Null for an account that is no profile, or when the computer has not said yet */
    fun of(account: Int): SyncProfile? {
        if (!DesktopSync.isAvailable) return null
        return ProfileAccess.strictest(DesktopSync.computers.value.filter { it.account == account }.mapNotNull { computer ->
            // Nobody is left who could look at a PIN. The limit stays, but no longer keeps anything closed.
            if (computer.forgotten) computer.person?.copy(pin = null, guardians = emptyList()) else computer.person
        })
    }

    /** The one in use, or that was before the app started */
    val current: SyncProfile? get() = of(DataStoreHelper.selectedKeyIndex)

    fun hasLock(account: DataStoreHelper.Account) = account.lockPin != null || of(account.keyIndex)?.pin != null

    /** What stands between the account in use and [account] */
    fun lockOf(account: DataStoreHelper.Account): AccountLock {
        val profile = of(account.keyIndex)
        val openers = ProfileAccess.toOpen(current, profile)
        return when {
            openers.isNotEmpty() && (account.lockPin == null || profile?.pin != null || profile?.maxAge != null) -> AccountLock.Profile(openers)
            account.lockPin != null -> AccountLock.Own(account.lockPin)
            else -> AccountLock.None
        }
    }

    /** Whose PIN it takes to change or delete [account], or to add one if it is null */
    fun toEdit(account: Int?): List<SyncPin> = ProfileAccess.toEdit(current, account?.let(::of))

    /** Whose PIN it takes for settings and extensions */
    fun toOpenSettings(): List<SyncPin> = ProfileAccess.toOpenSettings(current)

    /** Looks at a PIN typed here to get to [account], here or on the computer. Slow, not for the main thread. */
    suspend fun check(pin: String, openers: List<SyncPin>, account: Int?): PinCheck {
        val here = DesktopSync.computers.value.mapNotNull { it.person }
        val result = DesktopSync.pins.check(pin, openers, here.flatMap { listOfNotNull(it.pin) + it.guardians }.distinct(), here.mapTo(HashSet()) { it.id }) { typed ->
            DesktopSync.askAboutPin(typed, openers, listOfNotNull(DataStoreHelper.selectedKeyIndex, account).distinct())
        }
        // Nobody is locked out of the account on their own phone because they are on a journey. A TV is shared and stands
        // near the computer, there any PIN would let a child into the account that was used last.
        val isOwn = account == DataStoreHelper.selectedKeyIndex && of(account)?.maxAge == null && !isLayout(TV)
        return if (result == PinCheck.Unreachable && isOwn) PinCheck.Right else result
    }

    // Names and pictures

    private fun pictures(context: Context) = File(context.filesDir, "profile_pictures")

    private fun picture(context: Context, avatar: Int): String {
        val index = Avatar.entries.indexOf(Avatar.of(avatar))
        val file = File(pictures(context), "$index.png")
        if (!file.exists()) draw(file, index)
        return "file://${file.path}"
    }

    private fun draw(file: File, index: Int) = try {
        val image = ImageBitmap(SIZE, SIZE)
        CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(image), Size(SIZE.toFloat(), SIZE.toFloat())) { Avatar.of(index).drawOn(this) }
        file.parentFile?.mkdirs()
        file.outputStream().use { image.asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it) }
        Unit
    } catch (e: Exception) {
        logError(e)
    }

    /** After a backup was put back on another device the accounts are there, but not their pictures */
    fun drawMissing(context: Context) = DataStoreHelper.accounts.forEach { account ->
        val file = account.customImage?.removePrefix("file://")?.let(::File) ?: return@forEach
        val index = file.nameWithoutExtension.toIntOrNull()
        if (file.parentFile == pictures(context) && !file.exists() && index != null) draw(file, index)
    }

    /**
     * Whether [account] can take the name and picture of [profile] without asking: when it already has that name, or
     * when nobody ever gave it one or a picture.
     */
    fun isNamedLike(context: Context, account: DataStoreHelper.Account, profile: SyncProfile): Boolean =
        account.name.trim().equals(profile.name, ignoreCase = true) || (account.customImage == null && isUnnamed(account.name, context.getString(R.string.default_account)))

    internal fun isUnnamed(name: String, default: String) = name == default || Regex("""Account \d+""").matches(name)

    /** An account for [profile], not saved yet */
    fun accountFor(context: Context, profile: SyncProfile): DataStoreHelper.Account = DataStoreHelper.Account(
        keyIndex = DataStoreHelper.getAccounts(context).maxOf { it.keyIndex } + 1, name = profile.name.ifBlank { context.getString(R.string.desktop_sync_profile) },
        customImage = picture(context, profile.avatar), defaultImageIndex = 0,
    )

    /** Gives the account the name and picture that its profile has on the computer now */
    fun follow(account: Int, profile: SyncProfile) {
        val context = CloudStreamApp.context ?: return
        val current = DataStoreHelper.getAccounts(context).firstOrNull { it.keyIndex == account } ?: return
        save(current.copy(name = profile.name.ifBlank { current.name }, customImage = picture(context, profile.avatar)))
    }

    fun save(account: DataStoreHelper.Account) {
        val accounts = DataStoreHelper.accounts
        if (accounts.any { it == account }) return
        DataStoreHelper.accounts = if (accounts.any { it.keyIndex == account.keyIndex }) {
            accounts.map { if (it.keyIndex == account.keyIndex) account else it }.toTypedArray()
        } else (accounts.toList() + account).sortedBy { it.keyIndex }.toTypedArray()
        MainActivity.reloadAccountEvent(true)
    }

    private const val SIZE = 256
}
