package com.lagradost.cloudstream4.desktop.ui

import com.lagradost.cloudstream4.desktop.data.Profile
import com.lagradost.cloudstream4.desktop.data.ProfileRules
import com.lagradost.cloudstream4.desktop.data.Profiles

/** The screens about profiles, over the whole window */
sealed interface ProfilePage {
    /** "Who's watching?" */
    data object Choose : ProfilePage

    data object Manage : ProfilePage

    /** The editor, for a new profile when [id] is null */
    data class Edit(val id: String?) : ProfilePage
}

/** Asks for the PIN of any of [openers], then goes on with [onRight] */
class PinRequest(val openers: List<Profile>, val onRight: () -> Unit)

/** Runs [action], after one of the PINs that allow it. Right away when there is none, see [ProfileRules] */
fun Navigator.withPin(openers: List<Profile>, action: () -> Unit) {
    if (openers.isEmpty()) action() else pinRequest = PinRequest(openers, action)
}

/** Changes to [profile] once its PIN, or that of someone who may allow it, was entered */
fun Navigator.openProfile(profile: Profile) {
    val from = Profiles.active.value
    if (profile.id == from.id && Profiles.chosen.value) {
        profilePage = null
        return
    }
    withPin(ProfileRules.toOpen(from, profile, Profiles.list.value)) {
        // Nothing of the one before stays open, a video that plays saves its place while it closes
        reset()
        Profiles.switchTo(profile.id)
    }
}

/** Null as long as nobody said who is watching */
private fun currentProfile(): Profile? = Profiles.active.value.takeIf { Profiles.chosen.value }

/** Opens the editor for [target], for a new profile when it is null */
fun Navigator.editProfile(target: Profile?) {
    val all = Profiles.list.value
    val openers = if (target == null) ProfileRules.toManage(currentProfile(), all) else ProfileRules.toEdit(currentProfile(), target, all)
    withPin(openers) { profilePage = ProfilePage.Edit(target?.id) }
}
