package com.lagradost.cloudstream4.desktop.together

import com.lagradost.cloudstream4.desktop.TestHome
import com.lagradost.cloudstream4.together.Evening
import com.lagradost.cloudstream4.together.Invite
import com.lagradost.cloudstream4.together.MoveKind
import com.lagradost.cloudstream4.together.PlannedEvening
import com.lagradost.cloudstream4.together.RoomSession
import com.lagradost.cloudstream4.together.RoomTitle
import com.lagradost.cloudstream4.together.TitleSource
import okhttp3.OkHttpClient
import java.net.DatagramSocket
import javax.swing.SwingUtilities
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The app's own room with a second one on this computer. Nothing leaves it. */
class TogetherTest {
    private val client = OkHttpClient()
    private val port = DatagramSocket().use { it.localPort }
    private val film = RoomTitle("A Film", 2020, movie = true)

    private fun <T> ui(block: () -> T): T {
        var result: Result<T>? = null
        SwingUtilities.invokeAndWait { result = runCatching(block) }
        return result!!.getOrThrow()
    }

    private fun await(what: String, check: () -> Boolean) {
        repeat(100) {
            if (ui(check)) return
            Thread.sleep(50)
        }
        throw AssertionError("Not in time: $what")
    }

    @AfterTest
    fun leave() = ui {
        Together.leave()
        Together.dialog = null
        Together.farewell = null
        Together.testPort = null
    }

    @Test
    fun `a room is opened, somebody comes, pauses, and is sent away`() {
        TestHome.use()
        ui {
            Together.testPort = port
            Together.start(film)
        }
        await("room") { Together.session?.invite?.places?.isNotEmpty() == true }
        val guest = RoomSession.join("Sam", client, ui { Together.session!!.invite!! }, true, port)
        try {
            await("Sam") { Together.view?.people?.map { it.name }?.contains("Sam") == true }
            assertEquals(film.name, ui { Together.view!!.title }?.name)
            await("notice") { Together.notice?.text == "Sam is here" }
            guest.room.move(MoveKind.Pause, 5_000)
            guest.room.react(0)
            await("reaction") { Together.notice?.isReaction == true }
            ui { Together.remove(Together.view!!.people.first { it.name == "Sam" }.id) }
            await("alone") { Together.view?.people?.size == 1 }
        } finally {
            guest.close()
        }
    }

    @Test
    fun `a room is joined with a link after asking, and says when it is over`() {
        TestHome.use()
        val host = RoomSession.host("Alex", client, null, true, port)
        try {
            ui {
                Together.testPort = port
                Together.openLink("https://example.com/something")
                assertNull(Together.dialog)
                Together.openLink(host.invite!!.link())
                // Nothing is connected to because of a link alone
                assertNull(Together.session)
                Together.join(assertIs<TogetherDialog.Invited>(assertNotNull(Together.dialog)).invite)
                Together.dialog = null
            }
            await("joined") { Together.view?.hasJoined == true && Together.view?.people?.size == 2 }
            assertTrue(ui { !Together.view!!.isHost })
        } finally {
            host.close()
        }
        await("over") { Together.session == null && Together.farewell != null && Together.dialog == TogetherDialog.Main }
    }

    @Test
    fun `an evening is planned, opened with its own code, and worth nothing once somebody was sent away`() {
        TestHome.use()
        val evening = assertNotNull(Evenings.plan(Evening(System.currentTimeMillis() + 60_000, film), null))
        val code = evening.invite.code
        val invite = assertNotNull(Invite.read(Evenings.message(evening)))
        assertEquals(film.name, invite.evening?.title?.name)
        ui {
            Together.testPort = port
            // Their own invite does not make them a guest
            Together.openLink(evening.invite.link())
            assertEquals(TogetherDialog.Main, Together.dialog)
            Together.openEvening(evening)
        }
        await("room") { Together.view?.title?.name == film.name }
        assertEquals(code, ui { Together.session!!.invite!!.code })
        val guest = RoomSession.join("Sam", client, invite, true, port)
        try {
            await("Sam") { Together.view?.people?.size == 2 }
            assertTrue(Evenings.book.evenings.value.any { it.invite.code == code })
            ui { Together.remove(Together.view!!.people.first { it.name == "Sam" }.id) }
            assertTrue(Evenings.book.evenings.value.none { it.invite.code == code })
        } finally {
            guest.close()
        }
    }

    @Test
    fun `an invite for later is kept after asking, with a date that makes sense`() {
        TestHome.use()
        val later = PlannedEvening.plan(Evening(System.currentTimeMillis() + 3 * 24 * 60 * 60_000L), null, "").invite
        ui {
            Together.openLink(later.link())
            val dialog = assertIs<TogetherDialog.Invited>(Together.dialog)
            assertNotNull(dialog.invite.evening)
            assertTrue(Evenings.book.evenings.value.isEmpty() && Together.session == null, "not before they say so")
            assertTrue(Evenings.accept(dialog.invite))
            Evenings.book.cancel(later.code)
            Together.openLink(later.copy(evening = Evening(4_000_000_000_000)).link())
            assertNull(assertIs<TogetherDialog.Invited>(Together.dialog).invite.evening)
        }
    }

    @Test
    fun `the extension is told by the button and by nothing else`() {
        TestHome.use()
        val source = assertNotNull(TitleSource.of("An Extension", "https://repo.example/repo.json"))
        ui {
            Together.testPort = port
            Together.start(film)
        }
        await("room") { Together.session?.invite?.places?.isNotEmpty() == true }
        val guest = RoomSession.join("Sam", client, ui { Together.session!!.invite!! }, true, port)
        try {
            await("Sam") { Together.view?.people?.size == 2 }
            ui { Together.ownSource = source }
            guest.room.asksSource = true
            await("the question") { Together.view?.asking?.singleOrNull()?.name == "Sam" && Together.view?.hasTold == false }
            Thread.sleep(300)
            assertTrue(guest.room.state!!.sources.isEmpty())
            ui { Together.tellSource() }
            await("the answer") { guest.room.state!!.sources.singleOrNull()?.source == source }
        } finally {
            ui { Together.ownSource = null }
            guest.close()
        }
    }
}
