package com.lagradost.cloudstream3.desktopsync

import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.utils.DataStoreHelper.currentAccount
import com.lagradost.cloudstream3.utils.Editor
import com.lagradost.cloudstream4.sync.PhoneRemoval

/**
 * When things in an account's library changed, as far as the app does not keep that itself: positions and what was
 * marked as watched, and everything that was removed. The sync with the desktop app needs it to know which side is newer.
 * These are keys of their own, so backups stay the same for apps that do not know them.
 */
object LibraryTimes {
    const val FOLDER = "library_times"
    const val POSITION = "position"
    const val BOOKMARK_REMOVED = "bookmark_removed"
    const val RESUME_REMOVED = "resume_removed"
    const val THUMB_REMOVED = "thumb_removed"

    fun path(account: String, kind: String) = "$account/$FOLDER/$kind"

    /** The user changed something in the account in use. [finished] is the last episode, when a title was watched to its end. */
    fun changed(kind: String, id: Int, finished: Int? = null) {
        if (!DesktopSync.isAvailable) return
        val now = System.currentTimeMillis()
        setKey(path(currentAccount, kind), id.toString(), if (finished == null) "$now" else "$now:$finished")
        DesktopSync.libraryChanged()
    }

    /** The same as a part of [editor]'s changes */
    fun changed(editor: Editor, kind: String, id: String) {
        if (!DesktopSync.isAvailable) return
        editor.setKeyRaw("${path(currentAccount, kind)}/$id", "\"${System.currentTimeMillis()}\"")
        DesktopSync.libraryChanged()
    }

    fun set(account: String, kind: String, id: Int, time: Long) = setKey(path(account, kind), id.toString(), "$time")

    fun get(account: String, kind: String, id: Int): PhoneRemoval? {
        val parts = getKey<String>(path(account, kind), id.toString())?.split(':') ?: return null
        return PhoneRemoval(parts[0].toLongOrNull() ?: return null, parts.getOrNull(1)?.toIntOrNull())
    }
}
