package com.lagradost.cloudstream3.desktopsync

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.syncproviders.SyncAPI
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.DataStoreHelper.Account
import com.lagradost.cloudstream4.desktop.data.TitleAges
import com.lagradost.cloudstream4.sync.OfferedProfile
import com.lagradost.cloudstream4.sync.SyncPin
import com.lagradost.cloudstream4.sync.SyncProfile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Date
import java.util.Locale

class AccountProfilesTest {
    private fun account(index: Int, name: String, pin: String? = null) = Account(keyIndex = index, name = name, lockPin = pin, defaultImageIndex = 0)

    private fun profile(id: String, name: String, computer: String = "mac", pin: SyncPin? = null, maxAge: Int? = null) =
        SyncProfile(id = id, name = name, computer = computer, pin = pin, maxAge = maxAge)

    private fun paired(id: String, account: Int, person: SyncProfile?) = PairedDesktop(id, "Mac", person?.name.orEmpty(), account, "192.168.1.2", 1, "", 0, person = person)

    @Test
    fun aNewPhoneHasNothingToAsk() {
        // Its only account is the profile it was paired with already
        val choices = ProfileMatch.choices(profile("b", "Lea"), listOf(account(0, "Max")), listOf(paired("1", 0, profile("a", "Max"))), 0)
        assertTrue(choices.isCertain)
    }

    @Test
    fun theSameNameIsOnlyASuggestion() {
        val choices = ProfileMatch.choices(profile("b", "Lea"), listOf(account(0, "Max"), account(1, " lea"), account(2, "Guests")), listOf(paired("1", 0, profile("a", "Max"))), 0)
        assertFalse(choices.isCertain)
        assertEquals(listOf(1), choices.names.map { it.keyIndex })
        assertEquals(listOf(2), choices.others.map { it.keyIndex })
    }

    @Test
    fun twoProfilesOfOneComputerNeverShareAnAccount() {
        val computers = listOf(paired("1", 0, profile("a", "Max")), paired("2", 1, profile("x", "Lea", computer = "office")), paired("3", 2, null))
        val choices = ProfileMatch.choices(profile("b", "Lea"), listOf(account(0, "Lea"), account(1, "Lea"), account(2, "Lea")), computers, 0)
        // The one of another computer can be the same person, one of an older app may be of this computer
        assertEquals(listOf(1), choices.names.map { it.keyIndex })
    }

    @Test
    fun lockedAccountsOfOthersAreNotOffered() {
        val accounts = listOf(account(0, "Max", "1234"), account(1, "Lea", "1234"), account(2, "Tom"))
        val computers = listOf(paired("1", 2, profile("t", "Tom", computer = "office", pin = SyncPin("t", "Tom", "x"))))
        val choices = ProfileMatch.choices(profile("b", "Lea"), accounts, computers, 0)
        assertTrue(choices.names.isEmpty())
        assertEquals(listOf(0), choices.others.map { it.keyIndex })
    }

    @Test
    fun onlyNamesNobodyChoseAreReplaced() {
        assertTrue(AccountProfiles.isUnnamed("Default", "Default"))
        assertTrue(AccountProfiles.isUnnamed("Account 2", "Default"))
        assertFalse(AccountProfiles.isUnnamed("Lea", "Default"))
        assertFalse(AccountProfiles.isUnnamed("Account of Lea", "Default"))
    }

    @Test
    fun whatIsKnownOfAComputerIsKept() {
        val before = paired("1", 0, profile("a", "Max", maxAge = 12, pin = SyncPin("a", "Max", "mark"))).copy(offers = listOf(OfferedProfile("2", profile("b", "Lea"))), follows = true)
        assertEquals(before, parseJson<PairedDesktop>(before.toJson()))
        // As the app before this saved it
        val old = parseJson<PairedDesktop>("""{"id":"1","name":"Mac","profile":"Max","account":0,"host":"192.168.1.2","port":1,"key":"","since":5}""")
        assertNull(old.person)
        assertNull(old.follows)
        assertTrue(old.offers.isEmpty())
        assertFalse(old.forgotten)
    }

    @Test
    fun ratingsAreAskedForWithWhatIsKnown() {
        val bookmark = DataStoreHelper.BookmarkedData(
            bookmarkedTime = 0, id = 1, latestUpdatedTime = 0, name = "Up", url = "https://example.org/up", apiName = "Example", type = TvType.Movie, posterUrl = null, year = 2009,
        )
        assertEquals(LimitedTitle("Up", 2009, true, apiName = "Example", type = TvType.Movie), AgeLimit.titleOf(bookmark))
        val listed = SyncAPI.LibraryItem("Up", "", "1", null, null, null, null, "List", TvType.Documentary, null, null, null, Date(1_250_000_000_000))
        assertEquals(2009, AgeLimit.titleOf(listed).year)
        assertNull(AgeLimit.titleOf(listed).movie)
        assertEquals("fr-FR", AgeLimit.language(Locale.FRANCE))
        assertEquals("zh-CN", AgeLimit.language(Locale.forLanguageTag("zh-Hans-CN")))
        assertEquals("en", AgeLimit.language(Locale.ENGLISH))
    }

    @Test
    fun ratingsAreKeptForTheNextStart() {
        val file = File.createTempFile("ages", ".json").apply { delete() }
        try {
            val scope = CoroutineScope(Dispatchers.IO)
            RatingsFile(file, scope).apply {
                set("name:up", TitleAges.Lookup(listOf("movie:1"), 5))
                set("movie:1", TitleAges.Ratings(mapOf("US" to listOf("PG")), 5))
            }
            val end = System.currentTimeMillis() + 20_000
            while (!file.exists() && System.currentTimeMillis() < end) Thread.sleep(50)
            val again = RatingsFile(file, scope)
            assertEquals(setOf("name:up", "movie:1"), again.keys().toSet())
            assertEquals(listOf("movie:1"), again.lookup("name:up")?.titles)
            assertEquals(listOf("PG"), again.ratings("movie:1")?.byCountry?.get("US"))
            file.writeText("broken")
            assertTrue(RatingsFile(file, scope).keys().isEmpty())
        } finally {
            file.delete()
        }
    }
}
