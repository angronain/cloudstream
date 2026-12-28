package com.lagradost.cloudstream4.desktop.data

/**
 * Whose PIN is needed for what, by the profiles whose PIN will do. None means no PIN is asked.
 *
 * A guardian is a profile without an age limit that has a PIN. Without one nothing is kept from anybody, there would
 * be no PIN to ask for and a limit is then only a preference.
 */
object ProfileRules {
    val Profile.isGuardian: Boolean get() = maxAge == null && pin != null

    fun guardians(all: List<Profile>): List<Profile> = all.filter { it.isGuardian }

    /** If [to] shows titles that [from] does not */
    private fun isLooser(from: Profile, to: Profile): Boolean = from.maxAge != null && (to.maxAge == null || to.maxAge > from.maxAge)

    /**
     * Going from [from] to [to]. [from] is the last profile used when the app just started, restarting is no way out of
     * a limit.
     */
    fun toOpen(from: Profile, to: Profile, all: List<Profile>): List<Profile> {
        val guardians = guardians(all)
        return when {
            // Its own PIN, and for a child's profile the parent's as well
            to.pin != null -> if (to.maxAge == null) listOf(to) else if (isLooser(from, to) && guardians.isNotEmpty()) guardians else (listOf(to) + guardians)
            isLooser(from, to) -> guardians
            else -> emptyList()
        }
    }

    /** Adding, changing and deleting profiles. [current] is null as long as nobody said who is watching */
    fun toManage(current: Profile?, all: List<Profile>): List<Profile> =
        if (current?.isGuardian == true) emptyList() else guardians(all)

    /** Changing or deleting [target], another person's PIN is not for a guardian to remove */
    fun toEdit(current: Profile?, target: Profile, all: List<Profile>): List<Profile> = when {
        !target.isGuardian -> toManage(current, all)
        current?.id == target.id -> emptyList()
        else -> listOf(target)
    }

    /** Settings and extensions, where backups, sync and new sources would get around a limit */
    fun toOpenSettings(current: Profile, all: List<Profile>): List<Profile> = if (current.maxAge == null) emptyList() else guardians(all)

    /**
     * The profile after another computer changed it, whichever changed it last wins. PINs stay on their computer, so
     * the other one may not have any: where a guardian has one here, a limit is only made stricter from there.
     */
    fun merged(local: Profile, remote: Profile, guarded: Boolean): Profile {
        if (remote.updatedAt <= local.updatedAt) return local
        val loosened = local.maxAge != null && (remote.maxAge == null || remote.maxAge > local.maxAge)
        return remote.copy(id = local.id, pin = local.pin, createdAt = local.createdAt, maxAge = if (guarded && loosened) local.maxAge else remote.maxAge)
    }
}
