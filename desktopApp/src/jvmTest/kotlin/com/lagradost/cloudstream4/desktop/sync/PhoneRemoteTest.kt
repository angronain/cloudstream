package com.lagradost.cloudstream4.desktop.sync

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream4.desktop.TestHome
import com.lagradost.cloudstream4.desktop.data.JsonFileStore
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.data.Profile
import com.lagradost.cloudstream4.desktop.data.SyncSnapshot
import com.lagradost.cloudstream4.desktop.player.PlayerMoment
import com.lagradost.cloudstream4.desktop.player.PlayerSteering
import com.lagradost.cloudstream4.desktop.player.SkipKind
import com.lagradost.cloudstream4.desktop.player.SleepMode
import com.lagradost.cloudstream4.desktop.player.SleepTimer
import com.lagradost.cloudstream4.desktop.player.SteeredTrack
import com.lagradost.cloudstream4.sync.DesktopPairings
import com.lagradost.cloudstream4.sync.PairingKey
import com.lagradost.cloudstream4.sync.RemoteAction
import com.lagradost.cloudstream4.sync.RemoteAnswer
import com.lagradost.cloudstream4.sync.RemoteLink
import com.lagradost.cloudstream4.sync.RemotePlay
import com.lagradost.cloudstream4.sync.RemoteRefusal
import com.lagradost.cloudstream4.sync.RemoteRefused
import com.lagradost.cloudstream4.sync.RemoteState
import com.lagradost.cloudstream4.sync.SyncAddress
import com.lagradost.cloudstream4.sync.SyncException
import com.lagradost.cloudstream4.sync.SyncRecord
import com.lagradost.cloudstream4.sync.SyncTitle
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A player that only notes what is done with it */
private class FakePlayer : PlayerSteering {
    @Volatile
    override var now = PlayerMoment(
        MediaEntry("Show", "https://test/show", "Test", "https://test/show.jpg", TvType.TvSeries), "data-1-2", "Second", 1, 2, "https://test/e2.jpg",
        isPlaying = true, isLoading = false, positionMs = 60_000, lengthMs = 1_200_000, volume = 80, maxVolume = 200, hasNext = true, skip = SkipKind.Intro,
        audio = listOf(SteeredTrack("1", "English"), SteeredTrack("2", "French")), audioId = "1",
        subtitles = listOf(SteeredTrack("video:3", "English")), subtitleId = null, subtitleDelayMs = 0, asksStillWatching = false,
    )
    val done = LinkedBlockingQueue<String>()

    fun nextDone(): String? = done.poll(3, TimeUnit.SECONDS)

    override fun setPaused(paused: Boolean) { done += "paused $paused"; now = now.copy(isPlaying = !paused) }
    override fun seekTo(ms: Long) { done += "seek $ms"; now = now.copy(positionMs = ms) }
    override fun skip(ms: Long) { done += "skip $ms" }
    override fun changeVolume(volume: Int) { done += "volume $volume"; now = now.copy(volume = volume) }
    override fun next() { done += "next" }
    override fun skipPart() { done += "skip part" }
    override fun selectAudio(id: String) { done += "audio $id" }
    override fun selectSubtitle(id: String?) { done += "subtitle $id" }
    override fun changeSubtitleDelay(ms: Long) { done += "delay $ms" }
    override fun keepWatching() { done += "keep watching" }
}

/** What the phone's page is told, with when */
private class FakePage(address: SyncAddress, phone: FakePhone) : AutoCloseable {
    val told = CopyOnWriteArrayList<Pair<Long, RemoteState>>()
    val answers = LinkedBlockingQueue<RemoteAnswer>()

    @Volatile
    var failure: Throwable? = null
    val link = RemoteLink({ told += System.nanoTime() to it }, { answers += it })
    private val running = thread(isDaemon = true) { failure = runCatching { link.run(address, phone.key!!, phone.name) }.exceptionOrNull() }

    val state: RemoteState? get() = told.lastOrNull()?.second
    val isOver: Boolean get() = !running.isAlive

    /** How long it took, fails when it does not come */
    fun await(what: String = "", maxMs: Long = 3_000, until: FakePage.() -> Boolean): Long {
        val start = System.nanoTime()
        while (!until()) {
            check((System.nanoTime() - start) / 1_000_000 < maxMs) { "$what did not come, last was $state, ended with $failure" }
            Thread.sleep(2)
        }
        return (System.nanoTime() - start) / 1_000_000
    }

    override fun close() = link.close()
}

class PhoneRemoteTest {
    private lateinit var pairings: PhonePairings
    private lateinit var server: PhoneSyncServer
    private val secrets = MemorySecrets()
    private val anna = Profile(Profile.MAIN, "Anna", pin = "a pin")
    private val child = Profile("child", "Child", maxAge = 7)
    private val teen = Profile("teen", "Teen", maxAge = 14)

    @Volatile
    private var active: Profile? = anna

    @Volatile
    private var isOn = true

    @Volatile
    private var player: FakePlayer? = FakePlayer()
    private val sleep = SleepTimer()
    private val opened = LinkedBlockingQueue<PhoneRequest>()

    /** The rating of a title, by its name */
    private val ages = mapOf("Cartoon" to 6, "Thriller" to 16)
    private val address get() = SyncAddress("127.0.0.1", server.port)

    @Before
    fun start() {
        TestHome.use()
        val file = Files.createTempFile("phones", ".json").toFile().apply { delete(); deleteOnExit() }
        val profiles = listOf(anna, child, teen)
        pairings = PhonePairings(
            JsonFileStore(file), { secrets }, "Desktop", { active }, { profiles }, { SyncSnapshot("", "Desktop", 0) }, { _, _ -> },
            steered = { id ->
                SteeredComputer(
                    phone = { pairings.phones.value.firstOrNull { it.id == id }?.takeIf { pairings.secret(id) != null } },
                    isOn = { isOn }, active = { active }, profiles = { profiles }, player = { player?.now }, steer = { block -> player?.block() }, sleep = sleep,
                    allows = { media, profile -> profiles.first { it.id == profile }.maxAge?.let { max -> ages[media.name]?.let { it <= max } ?: false } ?: true },
                    hasExtension = { it == "Test" }, open = opened::add,
                ).takeIf { it.isOpen }
            },
        )
        server = PhoneSyncServer(pairings, InetAddress.getLoopbackAddress(), 0)
    }

    @After
    fun stop() = server.close()

    private fun phoneOf(profile: Profile): FakePhone {
        active = profile
        pairings.startPairing()
        return FakePhone().apply { pair(this@PhoneRemoteTest.address, pairings.pairing.value!!.first.code) }.also { active = anna }
    }

    private fun page(phone: FakePhone, address: SyncAddress = this.address) = FakePage(address, phone).apply { await("The first state") { told.isNotEmpty() || isOver } }

    private val movie = RemotePlay(SyncTitle("https://test/movie", "Test", "Cartoon", "Movie"), movie = true, hash = SyncRecord.dataHash("movie"), positionMs = 300_000, durationMs = 5_400_000)

    @Test
    fun thePageShowsWhatPlays() = page(phoneOf(anna)).use { page ->
        val state = page.state!!
        assertEquals("Show", state.title?.name)
        assertEquals("https://test/show", state.title?.url)
        assertEquals(listOf<Any?>("Second", 1, 2, SyncRecord.dataHash("data-1-2")), state.episode!!.run { listOf(name, season, episode, hash) })
        assertEquals(listOf<Any?>(true, 60_000L, 1_200_000L, 80, 200, true, "Intro"), state.run { listOf(playing, positionMs, lengthMs, volume, maxVolume, hasNext, skip) })
        assertEquals("https://test/e2.jpg", state.picture)
        assertEquals(listOf("English", "French"), state.audio.map { it.name })
        assertFalse(state.locked)
        player = null
        page.await("Nothing playing") { state()?.isOpen == false }
        Unit
    }

    private fun FakePage.state() = state

    @Test
    fun itFollowsWithinHalfASecond() = page(phoneOf(anna)).use { page ->
        val player = player!!
        val times = (1..20).map { round ->
            Thread.sleep(37L * (round % 5))
            player.now = player.now.copy(isPlaying = round % 2 == 0, volume = round)
            page.await("Volume $round") { state?.volume == round }
        }
        println("PhoneRemoteTest: a change is on the phone after ${times.average().toInt()} ms, ${times.max()} at most")
        assertTrue(times.max() < 500, "$times")
        // From a press on the phone over the player and back
        val back = (101..110).map { volume ->
            page.link.act(RemoteAction.Volume, volume.toLong())
            page.await("Volume $volume") { state?.volume == volume }
        }
        println("PhoneRemoteTest: a press shows after ${back.average().toInt()} ms, ${back.max()} at most")
        assertTrue(back.max() < 500, "$back")
    }

    @Test
    fun playingOnIsNotSaidOverAndOver() = page(phoneOf(anna)).use { page ->
        val player = player!!
        val before = page.told.size
        val start = System.nanoTime()
        repeat(30) {
            Thread.sleep(100)
            player.now = player.now.copy(positionMs = 60_000 + (System.nanoTime() - start) / 1_000_000)
        }
        assertTrue(page.told.size - before <= 1, "${page.told.size - before} messages in three seconds")
        player.now = player.now.copy(positionMs = 600_000)
        page.await("The jump") { state?.positionMs == 600_000L }
        Unit
    }

    @Test
    fun everyButtonReachesThePlayer() = page(phoneOf(anna)).use { page ->
        val player = player!!
        fun press(action: RemoteAction, value: Long? = null, track: String? = null): String? {
            page.link.act(action, value, track)
            return player.nextDone()
        }
        assertEquals("paused true", press(RemoteAction.Pause))
        assertEquals("paused false", press(RemoteAction.Play))
        assertEquals("seek 500000", press(RemoteAction.SeekTo, 500_000))
        assertEquals("skip -10000", press(RemoteAction.SeekBy, -10_000))
        assertEquals("volume 120", press(RemoteAction.Volume, 120))
        assertEquals("next", press(RemoteAction.Next))
        assertEquals("skip part", press(RemoteAction.Skip))
        assertEquals("audio 2", press(RemoteAction.Audio, track = "2"))
        assertEquals("subtitle video:3", press(RemoteAction.Subtitle, track = "video:3"))
        assertEquals("subtitle null", press(RemoteAction.Subtitle))
        assertEquals("delay -500", press(RemoteAction.SubtitleDelay, -500))
        assertEquals("keep watching", press(RemoteAction.KeepWatching))
        page.link.act(RemoteAction.Sleep, 30)
        page.await("The sleep timer") { (state?.sleepMs ?: 0) > 29 * 60_000 }
        page.link.act(RemoteAction.SleepAtEnd)
        page.await("The end of the episode") { state?.run { sleepAtEnd && sleepMs == null } == true }
        page.link.act(RemoteAction.Sleep, 0)
        page.await("No sleep timer") { state?.sleepAtEnd == false }
        assertEquals(SleepMode.Off, sleep.mode.value)
        player.now = player.now.copy(asksStillWatching = true, isPlaying = false)
        page.await("Still watching?") { state?.stillWatching == true }
        Unit
    }

    @Test
    fun removingThePhoneEndsItAtOnce() {
        val phone = phoneOf(anna)
        page(phone).use { page ->
            pairings.remove(pairings.phones.value.single().id)
            val ms = page.await("The end") { isOver }
            println("PhoneRemoteTest: a removed phone is cut off after $ms ms")
            assertTrue(ms < 1_000)
            page.link.act(RemoteAction.Pause)
        }
        assertIs<SyncException>(page(phone).failure)
        assertTrue(player!!.done.isEmpty())
    }

    @Test
    fun turningItOffEndsItAndSyncingGoesOn() {
        val phone = phoneOf(anna)
        assertTrue(phone.sync(address).remote)
        page(phone).use { page ->
            isOn = false
            assertTrue(page.await("The end") { isOver } < 1_000)
        }
        assertEquals(RemoteRefusal.Off, assertIs<RemoteRefused>(page(phone).failure).refusal)
        assertFalse(phone.sync(address).remote)
        isOn = true
        assertTrue(phone.sync(address).remote)
    }

    @Test
    fun closingThePageEndsIt() {
        val phone = phoneOf(anna)
        val page = page(phone)
        page.close()
        page.await("The end") { isOver }
        assertNull(page.failure)
    }

    @Test
    fun openPagesDoNotKeepAnyoneFromSyncing() {
        val phones = (1..8).map { phoneOf(anna) }
        val pages = phones.map(::page)
        try {
            // Six at once, the others are told so
            assertEquals(2, pages.count { (it.failure as? RemoteRefused)?.refusal == RemoteRefusal.Busy })
            phones.forEach { it.sync(address) }
            // The one that was there before is closed, like after losing the network
            val open = pages.indexOfFirst { it.failure == null }
            page(phones[open]).use { again ->
                pages[open].await("The end of the first") { isOver }
                assertNotNull(again.state)
                assertFalse(again.isOver)
            }
        } finally {
            pages.forEach { it.close() }
        }
    }

    @Test
    fun whatNeedsAPinOnTheComputerNeedsItHere() {
        val phone = phoneOf(child)
        // Anna has a PIN and no limit
        page(phone).use { page ->
            assertEquals(RemoteState(locked = true), page.state)
            page.link.act(RemoteAction.Pause)
            page.link.play(movie)
            assertEquals(RemoteAnswer.Locked, page.answers.poll(3, TimeUnit.SECONDS))
            assertTrue(player!!.done.isEmpty())
            assertTrue(opened.isEmpty())
            // Someone opens the child's own profile there
            active = child
            page.await("What plays") { state?.title != null }
            page.link.act(RemoteAction.Pause)
            assertEquals("paused true", player!!.nextDone())
            // Of someone who is older
            active = teen
            page.await("Locked again") { state?.locked == true }
            // Nobody said yet who is watching
            active = child
            page.await("What plays") { state?.title != null }
            active = null
            page.await("Locked while nobody is chosen") { state?.locked == true }
        }
        // The other way round no PIN is asked there either
        page(phoneOf(teen)).use { page ->
            active = child
            page.await("What plays") { state?.title != null }
        }
        assertTrue(opened.isEmpty())
    }

    @Test
    fun aLimitedPhoneOpensNothingAboveItsLimit() {
        val phone = phoneOf(teen)
        active = teen
        page(phone).use { page ->
            fun open(play: RemotePlay): RemoteAnswer? {
                page.link.play(play)
                return page.answers.poll(3, TimeUnit.SECONDS)
            }
            assertEquals(RemoteAnswer.NotAllowed, open(movie.copy(title = movie.title.copy(name = "Thriller"))))
            // Nobody knows for whom it is
            assertEquals(RemoteAnswer.NotAllowed, open(movie.copy(title = movie.title.copy(name = "Unknown"))))
            assertTrue(opened.isEmpty())
            assertEquals(RemoteAnswer.Opened, open(movie))
            assertEquals(pairings.phones.value.single().id, opened.poll()!!.phone.id)
            // Nor what the one in use there may not see
            active = child
            assertEquals(RemoteAnswer.NotAllowed, open(movie.copy(title = movie.title.copy(name = "Thriller"))))
        }
    }

    @Test
    fun aTitleIsOpenedWithTheComputersExtension() {
        val phone = phoneOf(anna)
        fun open(play: RemotePlay) = RemoteLink.play(address, phone.key!!, phone.name, play)
        assertEquals(RemoteAnswer.Opened, open(movie))
        opened.poll()!!.let { request ->
            assertEquals(phone.name, request.phone.name)
            assertEquals(MediaEntry("Cartoon", "https://test/movie", "Test", null, TvType.Movie), request.media)
            assertEquals(300_000, request.play.positionMs)
        }
        assertEquals(RemoteAnswer.Searches, open(movie.copy(title = movie.title.copy(api = "Other"))))
        assertEquals("Other", opened.poll()!!.media.apiName)
        // Not something a real phone sends
        assertEquals(RemoteAnswer.Failed, open(movie.copy(title = movie.title.copy(url = "https://me:password@test/movie"))))
        assertEquals(RemoteAnswer.Failed, open(movie.copy(positionMs = -1)))
        assertTrue(opened.isEmpty())
    }

    @Test
    fun passwordsInAddressesStayOnTheComputer() {
        player!!.apply { now = now.copy(media = now.media.copy(url = "https://me:password@test/show"), pictureUrl = "https://test/e.jpg?token=abc", data = "https://me:password@test/e2") }
        val phone = phoneOf(anna)
        page(phone).use { page ->
            assertEquals("", page.state!!.title!!.url)
            assertNull(page.state!!.picture)
            assertFalse("password" in page.state.toString() || "abc" in page.state.toString())
        }
    }

    @Test
    fun whatIsChangedRepeatedOrReplayedOnTheWayDoesNothing() {
        val phone = phoneOf(anna)
        val player = player!!
        fun pressThrough(middle: Middleman) = page(phone, middle.address).use { page ->
            repeat(3) { page.link.act(RemoteAction.SeekBy, 10_000) }
            page.await("The end") { isOver }
            player.done.size.also { player.done.clear() }
        }
        // From the phone: the knock, the proof, the hello, then what is pressed
        Middleman(server.port) { fromPhone, index, frame ->
            if (fromPhone && index == 4) frame.copyOf().also { it[it.size / 2] = (it[it.size / 2].toInt() xor 1).toByte() } else frame
        }.use { assertEquals(1, pressThrough(it)) }
        var before = ByteArray(0)
        Middleman(server.port) { fromPhone, index, frame ->
            if (!fromPhone) frame else (if (index == 4) before else frame).also { if (index == 3) before = frame }
        }.use { assertEquals(1, pressThrough(it)) }
        // A whole connection that was recorded, to a computer with the same key
        val recorded = Middleman(server.port) { _, _, frame -> frame }.use { middle ->
            page(phone, middle.address).use { page ->
                page.link.act(RemoteAction.Pause)
                assertEquals("paused true", player.nextDone())
            }
            middle.seen.filter { it.first }.map { it.second }
        }
        assertTrue(recorded.size >= 4)
        assertTrue(recorded.none { "Pause" in it.toString(Charsets.UTF_8) }, "Readable on the way")
        java.net.Socket(InetAddress.getLoopbackAddress(), server.port).use { socket ->
            socket.soTimeout = 5_000
            val output = java.io.DataOutputStream(socket.getOutputStream())
            runCatching {
                recorded.forEach { output.writeInt(it.size); output.write(it) }
                while (socket.getInputStream().read() >= 0) Unit
            }
        }
        Thread.sleep(300)
        assertTrue(player.done.isEmpty())
    }

    @Test
    fun aComputerWithoutItIsNotAsked() {
        val phone = phoneOf(anna)
        val before = object : DesktopPairings by pairings {
            override fun remote(id: String) = null
        }
        val old = PhoneSyncServer(before, InetAddress.getLoopbackAddress(), 0)
        try {
            assertFalse(phone.sync(SyncAddress("127.0.0.1", old.port)).remote)
        } finally {
            old.close()
        }
    }

    @Test
    fun strangersAreRefused() {
        val phone = phoneOf(anna)
        phone.key = phone.key!!.run { PairingKey(id, ByteArray(32), storageKey) }
        assertFailsWith<SyncException> { RemoteLink.play(address, phone.key!!, phone.name, movie) }
        assertTrue(opened.isEmpty())
    }
}
