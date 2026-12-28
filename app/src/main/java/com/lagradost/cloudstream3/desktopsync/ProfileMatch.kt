package com.lagradost.cloudstream3.desktopsync

import com.lagradost.cloudstream3.utils.DataStoreHelper.Account
import com.lagradost.cloudstream4.sync.SyncProfile

/**
 * Which accounts a profile of a computer can go to. Only one that syncs with the profile already is certain to be the
 * same person. The same name is a good sign, but two libraries that were put together cannot be taken apart again, so
 * that is always for the user to say, and a new account is always possible.
 */
object ProfileMatch {
    /** @property names the accounts with the profile's name, [others] the rest */
    data class Choices(val names: List<Account>, val others: List<Account>) {
        /** Without any account it could be there is nothing to ask */
        val isCertain get() = names.isEmpty() && others.isEmpty()
    }

    /**
     * @param selected the account in use. Those of others that have a PIN are not for whoever uses this one.
     */
    fun choices(profile: SyncProfile, accounts: List<Account>, computers: List<PairedDesktop>, selected: Int): Choices {
        val free = accounts.filter { account ->
            val synced = computers.filter { it.account == account.keyIndex }
            // Two profiles of one computer in one account would be mixed. One that does not say which computer it is may be the same.
            synced.none { it.person == null || it.person.computer == profile.computer } &&
                (account.keyIndex == selected || (account.lockPin == null && synced.none { it.person?.pin != null }))
        }
        val (names, others) = free.partition { it.name.trim().equals(profile.name.trim(), ignoreCase = true) }
        return Choices(names, others)
    }
}
