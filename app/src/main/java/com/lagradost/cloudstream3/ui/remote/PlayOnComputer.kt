package com.lagradost.cloudstream3.ui.remote

import android.app.Activity
import android.widget.Toast
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.desktopsync.ComputerRemote
import com.lagradost.cloudstream3.desktopsync.PairedDesktop
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.Coroutines.main
import com.lagradost.cloudstream3.utils.SingleSelectionHelper.showBottomDialog
import com.lagradost.cloudstream3.utils.UIHelper.navigate
import com.lagradost.cloudstream3.utils.txt
import com.lagradost.cloudstream4.sync.RemotePlay

/** What the phone's own screens do with [ComputerRemote] */
object PlayOnComputer {
    /** Asks which one if there are several, without a computer nothing happens */
    private fun Activity.withComputer(use: (PairedDesktop) -> Unit) {
        val computers = ComputerRemote.computers()
        if (computers.size <= 1) {
            computers.firstOrNull()?.let(use)
            return
        }
        showBottomDialog(computers.map { it.name }, -1, getString(R.string.desktop_sync_computer), false, {}) { use(computers[it]) }
    }

    fun openRemote(activity: Activity) = activity.withComputer { activity.openRemote(it.id) }

    private fun Activity.openRemote(id: String) =
        navigate(R.id.action_navigation_global_to_navigation_computer_remote, ComputerRemoteFragment.arguments(id))

    /**
     * Opens it on the computer and then the remote control for it here. [starts] when the computer is known, [done] with
     * whether it opens there, before the remote control does.
     */
    fun send(activity: Activity, request: RemotePlay?, starts: () -> Unit = {}, done: (Boolean) -> Unit = {}) {
        if (request == null) {
            showToast(R.string.computer_remote_private, Toast.LENGTH_LONG)
            return
        }
        activity.withComputer { computer ->
            starts()
            showToast(txt(R.string.computer_remote_sending_format, computer.name), Toast.LENGTH_SHORT)
            ioSafe {
                val sent = ComputerRemote.play(computer.id, request)
                main {
                    showToast(sent.text, Toast.LENGTH_LONG)
                    done(sent.opens)
                    // Posted, because the player closes itself the same way
                    if (sent.opens) main { activity.openRemote(computer.id) }
                }
            }
        }
    }
}
