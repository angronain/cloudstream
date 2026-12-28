package com.lagradost.cloudstream4.desktop.together

import com.lagradost.cloudstream4.desktop.TestHome
import com.lagradost.cloudstream4.together.MoveKind
import com.lagradost.cloudstream4.together.RoomSession
import com.lagradost.cloudstream4.together.RoomTitle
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
}
