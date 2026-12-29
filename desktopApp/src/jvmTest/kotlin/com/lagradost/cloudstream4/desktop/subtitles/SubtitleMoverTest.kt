package com.lagradost.cloudstream4.desktop.subtitles

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream4.desktop.TestHome
import com.lagradost.cloudstream4.desktop.player.SubtitleCue
import com.lagradost.cloudstream4.desktop.player.text.SubtitleLook
import com.lagradost.cloudstream4.desktop.player.text.SubtitlePlace
import com.lagradost.cloudstream4.desktop.player.text.SubtitlePlaces
import com.lagradost.cloudstream4.desktop.player.text.SubtitleScene
import com.lagradost.cloudstream4.desktop.ui.SubtitleLines
import com.lagradost.cloudstream4.desktop.ui.SubtitleMover
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** With the mouse on a subtitle in a window of 800 to 450, over a video that a click pauses */
@OptIn(ExperimentalFoundationApi::class)
class SubtitleMoverTest {
    init {
        TestHome.use()
    }

    private val saved = ArrayList<Pair<Boolean, SubtitlePlace?>>()
    private val mover = SubtitleMover(SubtitlePlaces()) { isSecond, place -> saved += isSecond to place }
    private var clicks = 0
    private var doubleClicks = 0
    private var controls by mutableStateOf(0)
    private val shown = SubtitleScene(listOf(SubtitleCue(0, 1, AnnotatedString("The lantern is still lit"))), listOf(SubtitleCue(0, 1, AnnotatedString("La lanterne est encore allumée"))))
    private val scene = ImageComposeScene(800, 450, Density(1f)) {
        Box(Modifier.fillMaxSize().combinedClickable(onDoubleClick = { if (!mover.putBackPressed()) doubleClicks++ }) { clicks++ }) {
            SubtitleLines(shown, SubtitleScene(), null, 100, SubtitleLook.Outline, inBar = false, bottomInset = controls.dp, mover = mover, canDrag = true)
        }
    }
    private var now = 0L

    @AfterTest
    fun close() = scene.close()

    private fun pass(ms: Long = 20) {
        now += ms
        scene.render(now * 1_000_000)
    }

    /** Long enough for a click to be no double click any more, that goes by the real time */
    private fun rest() = repeat(12) {
        Thread.sleep(50)
        pass(50)
    }

    private fun mouse(type: PointerEventType, x: Float, y: Float, down: Boolean) {
        scene.sendPointerEvent(
            type, Offset(x, y), timeMillis = now, buttons = PointerButtons(isPrimaryPressed = down),
            button = PointerButton.Primary.takeIf { type != PointerEventType.Move },
        )
        pass()
    }

    private fun drag(from: Float, vararg to: Float) {
        mouse(PointerEventType.Move, 400f, from, false)
        mouse(PointerEventType.Press, 400f, from, true)
        to.forEach { mouse(PointerEventType.Move, 400f, it, true) }
    }

    private fun release(y: Float) = mouse(PointerEventType.Release, 400f, y, false)
    private fun click(y: Float) {
        drag(y)
        release(y)
    }

    /** The first one ends at 434 and the second one starts at 16 */
    private val first = 420f
    private val second = 30f

    @Test
    fun `a line follows the mouse and stays where it is let go`() {
        pass()
        drag(first, 410f, 300f, 220f)
        assertEquals(false, mover.dragged)
        assertTrue(saved.isEmpty())
        release(220f)
        assertNull(mover.dragged)
        // It went up by 200 of 450, a little less or more for whole pixels
        val place = assertNotNull(mover.places.first)
        assertEquals(1 - 0.035f - 200 / 450f, if (place.fromBottom) place.y else place.y + 34 / 450f, 0.01f)
        assertEquals(listOf<Pair<Boolean, SubtitlePlace?>>(false to place), saved)
        assertNull(mover.places.second)
        // That was no click
        rest()
        assertEquals(0 to 0, clicks to doubleClicks)
    }

    @Test
    fun `a click on it is still a click`() {
        pass()
        // A hand is never quite still
        drag(first, 421f, 420f)
        release(420f)
        rest()
        assertEquals(1, clicks)
        assertEquals(SubtitlePlaces(), mover.places)
        // And next to it the picture is not dragged
        drag(200f, 250f, 300f)
        release(300f)
        assertEquals(SubtitlePlaces(), mover.places)
        assertTrue(saved.isEmpty())
    }

    @Test
    fun `each is moved alone and a double click puts it back`() {
        pass()
        drag(second, 60f, 150f)
        release(150f)
        drag(first, 380f, 340f)
        release(340f)
        val moved = mover.places
        assertNotNull(moved.first)
        assertNotNull(moved.second)
        rest()
        click(150f)
        click(150f)
        rest()
        assertEquals(moved.copy(second = null), mover.places)
        assertEquals(true to null, saved.last())
        assertEquals(0 to 0, clicks to doubleClicks)
        // On the picture it still does what it did
        click(230f)
        click(230f)
        rest()
        assertEquals(0 to 1, clicks to doubleClicks)
        assertNotNull(mover.places.first)
    }

    @Test
    fun `near its normal place it goes there`() {
        pass()
        drag(first, 380f, 300f)
        assertNotNull(mover.places.first)
        mouse(PointerEventType.Move, 400f, 414f, true)
        assertNull(mover.places.first)
        release(414f)
        assertEquals(listOf<Pair<Boolean, SubtitlePlace?>>(false to null), saved)
    }

    @Test
    fun `never out of the window`() {
        pass()
        drag(first, 300f, -500f)
        release(-500f)
        assertTrue(assertNotNull(mover.places.first).y >= 0)
        drag(second + 5, 200f, 900f)
        release(900f)
        listOfNotNull(mover.places.first, mover.places.second).forEach { assertTrue(it.y in 0f..1f, "$it") }
    }

    @Test
    fun `with the buttons there it goes from where it is seen and may cover them`() {
        controls = 110
        pass()
        // Held up at 340 by them
        drag(330f, 320f, 400f)
        release(400f)
        assertEquals((400f + 10) / 450f, assertNotNull(mover.places.first).y, 0.03f)
    }

    @Test
    fun `in steps from the keyboard`() {
        pass()
        repeat(3) { mover.step(isSecond = false, up = true) }
        pass()
        val place = assertNotNull(mover.places.first)
        assertTrue(place.fromBottom)
        assertEquals(1 - 0.035f - 0.075f, place.y, 0.004f)
        // Not further down than the window, else it would take as many steps until it comes back
        repeat(30) { mover.step(isSecond = false, up = false) }
        assertEquals(1f, assertNotNull(mover.places.first).y, 0.001f)
        mover.step(isSecond = false, up = true)
        assertEquals(0.975f, assertNotNull(mover.places.first).y, 0.004f)
        assertTrue(mover.putBack(isSecond = false))
        assertEquals(false to null, saved.last())
        assertEquals(false, mover.putBack(isSecond = true))
    }
}
