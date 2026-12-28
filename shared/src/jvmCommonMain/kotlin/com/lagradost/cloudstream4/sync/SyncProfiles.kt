package com.lagradost.cloudstream4.sync

import kotlinx.serialization.Serializable

/**
 * A profile of the desktop app as its phones and TVs know it: who it is and what may be seen there.
 *
 * A PIN never leaves the computer, and neither does its hash. Four digits have ten thousand possibilities, whoever has
 * the hash tries them all in an hour, and the tablet of a child would have the hash of the parent's. So a device is only
 * told that there is a PIN and whose, and has the computer look at what was typed, see [PinAnswer]. After that it knows
 * the PIN itself and can ask for it without the computer, but only that of somebody whose profile is on it.
 */
@Serializable
data class SyncProfile(
    val id: String,
    val name: String,
    /** Which of the app's own pictures it has */
    val avatar: Int = 0,
    /** Only titles made for people this old or younger, null for no limit */
    val maxAge: Int? = null,
    /** Null if it opens without one */
    val pin: SyncPin? = null,
    /** Everybody without a limit who has a PIN. One of these opens what a limit keeps closed. */
    val guardians: List<SyncPin> = emptyList(),
    /** Whose it is: the first profile of every computer has the same id */
    val computer: String = "",
) {
    /** For certain. Two computers that share a library say the same of a profile, but have their own names here. */
    fun isSame(other: SyncProfile?) = other != null && id == other.id && computer == other.computer

    internal fun checked() = copy(
        id = id.take(MAX_ID), computer = computer.take(MAX_ID), name = with(SyncProtocol) { name.asName() }, maxAge = maxAge?.coerceIn(0, 99),
        pin = pin?.checked(), guardians = guardians.take(MAX_PROFILES).map { it.checked() },
    )

    companion object {
        internal const val MAX_PROFILES = 20
        internal const val MAX_ID = 64
    }
}

/** That someone has a PIN. [mark] is another one whenever the PIN is, and says nothing about it. */
@Serializable
data class SyncPin(val profile: String, val name: String, val mark: String) {
    internal fun checked() = copy(profile = profile.take(SyncProfile.MAX_ID), name = with(SyncProtocol) { name.asName() }, mark = mark.take(SyncProfile.MAX_ID))

    companion object {
        /** [hash] has a long random salt in it that stays on the computer, so there is nothing to try PINs on */
        fun markOf(hash: String): String = SyncCrypto.hex(SyncCrypto.sha256("CloudStream PIN mark".toByteArray(), hash.toByteArray())).take(16)
    }
}

/** A further profile that the user allowed this device on the computer, without its guardians. [id] is for [PairingKey.further]. */
@Serializable
data class OfferedProfile(val id: String, val profile: SyncProfile)

/** What the computer says about a PIN typed on the device. [checked] is there so that no other message is taken for this. */
@Serializable
data class PinAnswer(
    val version: Int = SyncProtocol.VERSION,
    val checked: Boolean,
    /** The profiles whose PIN it is, none if it is wrong */
    val profiles: List<String> = emptyList(),
    /** Too many wrong ones, it was not looked at */
    val waitMs: Long = 0,
)

/**
 * The key of a further profile on a device that is paired already. Both sides work it out from the one they have, so
 * this one is never sent either. The computer makes a new [id] each time and only answers to those it still knows.
 */
fun PairingKey.further(id: String) = PairingKey(
    id, SyncCrypto.expand(secret, "further profile ", id.toByteArray()), SyncCrypto.expand(storageKey, "further profile ", id.toByteArray()),
)

/**
 * Whose PIN a phone or TV asks for, the same as ProfileRules on the computer. Null is an account that is none of the
 * computer's profiles: it has no limit, so from a profile with one it is as closed as any other without.
 */
object ProfileAccess {
    private fun guardians(vararg profiles: SyncProfile?) = profiles.flatMap { it?.guardians.orEmpty() }.distinct()

    /** Going from [from], the last one that was used, to [to]. None means nothing is asked. */
    fun toOpen(from: SyncProfile?, to: SyncProfile?): List<SyncPin> {
        val guardians = guardians(from, to)
        val limit = from?.maxAge
        val looser = limit != null && (to?.maxAge == null || to.maxAge > limit)
        val own = to?.pin
        return when {
            own != null -> if (to.maxAge == null) listOf(own) else if (looser && guardians.isNotEmpty()) guardians else (listOf(own) + guardians)
            looser -> guardians
            else -> emptyList()
        }
    }

    /** Settings, extensions and the accounts themselves, which would all get around a limit */
    fun toOpenSettings(current: SyncProfile?): List<SyncPin> = if (current?.maxAge == null) emptyList() else guardians(current)

    /** Changing or deleting the account of [target] */
    fun toEdit(current: SyncProfile?, target: SyncProfile?): List<SyncPin> = when {
        target?.pin == null || target.isSame(current) -> toOpenSettings(current)
        else -> toOpen(current, target)
    }

    /** What holds for an account that syncs with several computers: the strictest of all */
    fun strictest(profiles: List<SyncProfile>): SyncProfile? = profiles.reduceOrNull { a, b ->
        a.copy(maxAge = listOfNotNull(a.maxAge, b.maxAge).minOrNull(), pin = a.pin ?: b.pin, guardians = (a.guardians + b.guardians).distinct())
    }
}
