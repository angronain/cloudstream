package com.lagradost.cloudstream3.ui.account

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.navigation.NavController
import androidx.navigation.NavDestination
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.desktopsync.AccountProfiles
import com.lagradost.cloudstream3.utils.DataStoreHelper

/**
 * Keeps settings and extensions closed in an account with an age limit, as the desktop app does: backups, syncing and
 * removing a computer would all get around it. The PIN of someone without a limit opens them until they are left.
 */
object SettingsLock {
    private val locked = setOf(
        R.id.navigation_settings, R.id.navigation_settings_player, R.id.navigation_settings_ui, R.id.navigation_settings_general,
        R.id.navigation_settings_extensions, R.id.navigation_settings_plugins, R.id.navigation_settings_providers, R.id.navigation_settings_updates,
        R.id.navigation_settings_desktop_sync, R.id.navigation_settings_account, R.id.navigation_test_providers,
    )

    /** Reached from the settings, and from the player too */
    private val either = setOf(R.id.navigation_subtitles, R.id.navigation_chrome_subtitles)

    /** The account whose settings are open */
    private var openFor: Int? = null
    private var asking = false

    /** Called for every screen that is opened, whichever way it was */
    fun opened(activity: ComponentActivity, navController: NavController, destination: NavDestination, arguments: Bundle?) {
        if (asking || destination.id in either) return
        if (destination.id !in locked) {
            openFor = null
            return
        }
        val account = DataStoreHelper.selectedKeyIndex
        val openers = AccountProfiles.toOpenSettings()
        if (openers.isEmpty() || openFor == account) return
        asking = true
        // Not while the controller is still opening it
        activity.window.decorView.post {
            leave(navController)
            activity.askForProfilePin(openers, onCancel = {
                asking = false
                // Something else than the user can have opened them meanwhile, like a link
                leave(navController)
            }) {
                asking = false
                openFor = account
                navController.navigate(destination.id, arguments)
            }
        }
    }

    private fun leave(navController: NavController) {
        while (navController.currentDestination?.id.let { it in locked || it in either } && navController.popBackStack()) Unit
    }
}
