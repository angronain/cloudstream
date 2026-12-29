package com.lagradost.cloudstream3.together

import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.lagradost.cloudstream3.ui.player.AskingPlayer
import com.lagradost.cloudstream3.ui.player.CS3IPlayer
import com.lagradost.cloudstream3.ui.player.CSPlayerEvent
import com.lagradost.cloudstream3.ui.player.PlayerCompany
import com.lagradost.cloudstream3.ui.player.PlayerEventSource
import com.lagradost.cloudstream3.ui.player.exo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

class AskingPlayerTest {
    /** What reached ExoPlayer that changes something */
    private val calls = mutableListOf<String>()
    private val asked = mutableListOf<String>()

    private val exoPlayer = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ExoPlayer::class.java)) { _, method, args ->
        when (method.name) {
            "getCurrentPosition" -> 60_000L
            "getSeekBackIncrement", "getSeekForwardIncrement" -> 10_000L
            "getDuration", "getContentDuration" -> 100_000L
            "isCommandAvailable", "isCurrentMediaItemSeekable" -> true
            "isPlaying" -> isPlaying
            "getPlaybackState" -> Player.STATE_READY
            "hashCode" -> 1
            "equals" -> false
            "toString" -> "exo"
            else -> {
                if (method.returnType == Void.TYPE) calls += method.name + args.orEmpty().joinToString(",", "(", ")")
                when (method.returnType) {
                    java.lang.Boolean.TYPE -> false
                    Integer.TYPE -> 0
                    java.lang.Long.TYPE -> 0L
                    java.lang.Float.TYPE -> 1f
                    else -> null
                }
            }
        }
    } as ExoPlayer
    private var isPlaying = true

    private val company = object : PlayerCompany {
        override var isFollowing = true
        override fun asked(play: Boolean?, seekMs: Long?): Boolean {
            asked += "$play $seekMs"
            return isFollowing
        }

        override fun waitsAtStart() = isFollowing
        override fun waitsAtEnd(): Boolean {
            asked += "end"
            return isFollowing
        }

        override fun held() = Unit
        override fun left() = Unit
        override fun returned() = Unit
    }

    private fun Player.doEverything() {
        play()
        pause()
        playWhenReady = true
        stop()
        seekTo(5_000)
        seekTo(0, 6_000)
        seekToDefaultPosition()
        seekBack()
        seekForward()
        seekToPrevious()
        setPlaybackSpeed(2f)
        playbackParameters = PlaybackParameters.DEFAULT
    }

    @Test
    fun `a headset, the notification and the time bar ask the room first`() {
        AskingPlayer(exoPlayer) { company }.doEverything()
        assertEquals(
            listOf("true null", "false null", "true null", "false null", "null 5000", "null 6000", "null 0", "null 50000", "null 70000", "null 0"), asked,
        )
        assertEquals(emptyList<String>(), calls)
    }

    @Test
    fun `without a room they reach the player as they always did`() {
        exoPlayer.doEverything()
        val before = calls.toList()
        calls.clear()
        AskingPlayer(exoPlayer) { null }.doEverything()
        assertEquals(before, calls)
        assertTrue(before.size >= 11)

        // Neither does a room that is somewhere else
        calls.clear()
        company.isFollowing = false
        AskingPlayer(exoPlayer) { company }.doEverything()
        assertEquals(before, calls)
    }

    @Test
    fun `the player inside is found again`() {
        val asking: Player = AskingPlayer(exoPlayer) { null }
        assertSame(exoPlayer, asking.exo)
        assertSame(exoPlayer, (exoPlayer as Player).exo)
    }

    private fun appPlayer() = CS3IPlayer().also { player ->
        CS3IPlayer::class.java.getDeclaredField("exoPlayer").apply { isAccessible = true }.set(player, exoPlayer)
        player.company = company
    }

    @Test
    fun `buttons, keys and gestures ask the room first`() {
        val player = appPlayer()
        player.handleEvent(CSPlayerEvent.Pause, PlayerEventSource.UI)
        player.handleEvent(CSPlayerEvent.Play, PlayerEventSource.UI)
        player.handleEvent(CSPlayerEvent.PlayPauseToggle, PlayerEventSource.UI)
        isPlaying = false
        player.handleEvent(CSPlayerEvent.PlayPauseToggle, PlayerEventSource.UI)
        player.handleEvent(CSPlayerEvent.SeekForward, PlayerEventSource.UI)
        player.handleEvent(CSPlayerEvent.SeekBack, PlayerEventSource.UI)
        player.handleEvent(CSPlayerEvent.Restart, PlayerEventSource.UI)
        player.seekTime(85_000)
        player.seekTo(7_000)
        assertEquals(
            listOf("false null", "true null", "false null", "true null", "null 90000", "null 30000", "null 0", "null 145000", "null 7000"), asked,
        )
        assertEquals(emptyList<String>(), calls)
    }

    @Test
    fun `what the app and the room do is not asked for`() {
        val player = appPlayer()
        for (source in listOf(PlayerEventSource.Player, PlayerEventSource.Sync)) {
            // Telling the screen of it fails outside of Android, which comes after the question
            runCatching { player.handleEvent(CSPlayerEvent.Pause, source) }
            runCatching { player.handleEvent(CSPlayerEvent.Play, source) }
            // Drawing the subtitles again
            runCatching { player.seekTime(-1, source) }
            runCatching { player.seekTo(7_000, source) }
        }
        runCatching { player.engine.pause() }
        runCatching { player.engine.play() }
        runCatching { player.engine.seekTo(5_000) }
        assertEquals(emptyList<String>(), asked)
        // Only the end of a video is, as the next one is for all
        player.handleEvent(CSPlayerEvent.NextEpisode, PlayerEventSource.Player)
        assertEquals(listOf("end"), asked)
    }
}
